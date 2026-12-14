import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

/// One HTTP request to the Hub.
public struct HubRequest: Sendable {
    public var method: String
    public var url: URL
    public var headers: [String: String]
    public var body: Data?
    /// How long the answer may take; nil leaves the transport's own limit.
    public var timeout: TimeInterval?

    public init(method: String, url: URL, headers: [String: String] = [:], body: Data? = nil, timeout: TimeInterval? = nil) {
        self.method = method
        self.url = url
        self.headers = headers
        self.body = body
        self.timeout = timeout
    }
}

extension HubRequest: CustomStringConvertible {
    /// The Authorization header carries the token, so only its name is shown.
    public var description: String {
        let shown = headers.sorted { $0.key < $1.key }
            .map { name, value in name.lowercased() == "authorization" ? name : "\(name): \(value)" }
        return "HubRequest(\(method) \(url), headers: [\(shown.joined(separator: ", "))], body: \(body?.count ?? 0) bytes)"
    }
}

/// What came back to one request. Header names are kept lowercased, as HTTP compares them.
public struct HubResponse: Sendable {
    public var status: Int
    public var headers: [String: String]
    public var body: Data

    public init(status: Int, headers: [String: String] = [:], body: Data = Data()) {
        self.status = status
        self.headers = Dictionary(headers.map { ($0.key.lowercased(), $0.value) }, uniquingKeysWith: { _, last in last })
        self.body = body
    }

    public func header(_ name: String) -> String? {
        headers[name.lowercased()]
    }
}

/// The body of an answer as it comes: each read waits for the next bytes.
public protocol BodyReader: AnyObject {
    /// Up to max next bytes, at least one; empty once the body ended. Throws when the connection was lost on the way.
    func read(max: Int) throws -> Data
}

/// A body already whole in memory.
public final class DataReader: BodyReader {
    private var rest: Data

    public init(_ data: Data) {
        rest = data
    }

    public func read(max: Int) throws -> Data {
        let taken = rest.prefix(max)
        rest = rest.dropFirst(taken.count)
        return Data(taken)
    }
}

/// Carries requests to the Hub and back. A sync pass runs on a thread of its own, so a call waits for its answer.
public protocol HubTransport: Sendable {
    /// Throws when no answer came back: no connection, or one cut before the answer.
    func send(_ request: HubRequest) throws -> HubResponse

    /// Sends request and gives take the answer's status and headers, its body empty, with the body to read as it comes
    /// while the answer is open; the answer is closed once take returns, read to its end or not. Throws as send does
    /// when no answer came back, and lets out what take throws.
    func stream<T>(_ request: HubRequest, _ take: (HubResponse, any BodyReader) throws -> T) throws -> T
}

extension HubTransport {
    /// A transport that only answers whole gives the body it read.
    public func stream<T>(_ request: HubRequest, _ take: (HubResponse, any BodyReader) throws -> T) throws -> T {
        let response = try send(request)
        return try take(HubResponse(status: response.status, headers: response.headers), DataReader(response.body))
    }
}

/// URLSession without cookies, caches or redirects: a redirect would carry the token to wherever it points.
public final class URLSessionTransport: HubTransport, @unchecked Sendable {
    private let session: URLSession

    public init(configuration: URLSessionConfiguration = .ephemeral) {
        configuration.httpCookieStorage = nil
        configuration.urlCache = nil
        session = URLSession(configuration: configuration, delegate: NoRedirects(), delegateQueue: nil)
    }

    deinit {
        session.invalidateAndCancel()
    }

    public func send(_ request: HubRequest) throws -> HubResponse {
        let answered = Answered()
        session.dataTask(with: Self.call(request)) { data, response, error in
            answered.finish(data, response, error)
        }.resume()
        return try answered.wait()
    }

    /// The answer comes on a session of its own whose delegate hands the bytes over as they arrive; the session is
    /// cancelled once take returns.
    public func stream<T>(_ request: HubRequest, _ take: (HubResponse, any BodyReader) throws -> T) throws -> T {
        let incoming = Incoming()
        let streaming = URLSession(configuration: session.configuration, delegate: incoming, delegateQueue: nil)
        defer { streaming.invalidateAndCancel() }
        let task = streaming.dataTask(with: Self.call(request))
        incoming.task = task
        task.resume()
        return try take(try incoming.head(), incoming)
    }

    private static func call(_ request: HubRequest) -> URLRequest {
        var call = URLRequest(url: request.url)
        call.httpMethod = request.method
        for (name, value) in request.headers {
            call.setValue(value, forHTTPHeaderField: name)
        }
        call.httpBody = request.body
        if let timeout = request.timeout {
            call.timeoutInterval = timeout
        }
        return call
    }

    static func head(_ http: HTTPURLResponse) -> HubResponse {
        var headers: [String: String] = [:]
        for (name, value) in http.allHeaderFields {
            if let name = name as? String, let value = value as? String {
                headers[name] = value
            }
        }
        return HubResponse(status: http.statusCode, headers: headers)
    }

    /// The bytes of one answer as the session delivers them, held until read. Past highWater bytes held, the task is
    /// suspended until reads bring them under lowWater, so a slow disk does not fill the memory.
    private final class Incoming: NSObject, URLSessionDataDelegate, BodyReader, @unchecked Sendable {
        static let highWater = 8 << 20
        static let lowWater = 1 << 20

        private let condition = NSCondition()
        private var response: HTTPURLResponse?
        private var held: [Data] = []
        private var heldBytes = 0
        private var ended = false
        private var failure: (any Error)?
        private var suspended = false
        var task: URLSessionDataTask?

        func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
            condition.lock()
            if response == nil {
                response = dataTask.response as? HTTPURLResponse
            }
            if !data.isEmpty {
                held.append(data)
                heldBytes += data.count
            }
            if heldBytes > Self.highWater, !suspended {
                suspended = true
                dataTask.suspend()
            }
            condition.broadcast()
            condition.unlock()
        }

        func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: (any Error)?) {
            condition.lock()
            if response == nil {
                response = task.response as? HTTPURLResponse
            }
            ended = true
            failure = error
            condition.broadcast()
            condition.unlock()
        }

        func urlSession(
            _ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
            newRequest request: URLRequest, completionHandler: @escaping @Sendable (URLRequest?) -> Void
        ) {
            completionHandler(request)
        }

        /// The answer's status and headers, once its first bytes or its end came.
        func head() throws -> HubResponse {
            condition.lock()
            defer { condition.unlock() }
            while response == nil, !ended {
                condition.wait()
            }
            guard let response else { throw failure ?? URLError(.badServerResponse) }
            return URLSessionTransport.head(response)
        }

        func read(max: Int) throws -> Data {
            condition.lock()
            defer { condition.unlock() }
            while held.isEmpty, !ended {
                condition.wait()
            }
            if held.isEmpty {
                if let failure { throw failure }
                return Data()
            }
            let first = held[0]
            let taken: Data
            if first.count <= max {
                taken = first
                held.removeFirst()
            } else {
                taken = Data(first.prefix(max))
                held[0] = Data(first.dropFirst(max))
            }
            heldBytes -= taken.count
            if suspended, heldBytes < Self.lowWater {
                suspended = false
                task?.resume()
            }
            return taken
        }
    }

    private final class Answered: @unchecked Sendable {
        private let done = DispatchSemaphore(value: 0)
        private var outcome: Result<HubResponse, any Error>?

        func finish(_ data: Data?, _ response: URLResponse?, _ error: (any Error)?) {
            if let error {
                outcome = .failure(error)
            } else if let http = response as? HTTPURLResponse {
                let head = URLSessionTransport.head(http)
                outcome = .success(HubResponse(status: head.status, headers: head.headers, body: data ?? Data()))
            } else {
                outcome = .failure(URLError(.badServerResponse))
            }
            done.signal()
        }

        func wait() throws -> HubResponse {
            done.wait()
            guard let outcome else { throw URLError(.unknown) }
            return try outcome.get()
        }
    }

    private final class NoRedirects: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
        func urlSession(
            _ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
            newRequest request: URLRequest, completionHandler: @escaping @Sendable (URLRequest?) -> Void
        ) {
            completionHandler(nil)
        }
    }
}

/// For POST /v1/pair, as Android's HubHttp.pairingClient: each request goes on a session of its own, so no connection
/// is reused and nothing sends it again after a connection fails. The Hub takes a second pair with the same secret as
/// a reused secret and revokes the Device it paired (D23).
public final class PairingTransport: HubTransport {
    public init() {}

    public func send(_ request: HubRequest) throws -> HubResponse {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.httpMaximumConnectionsPerHost = 1
        return try URLSessionTransport(configuration: configuration).send(request)
    }
}

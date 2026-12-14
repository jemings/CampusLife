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
        var call = URLRequest(url: request.url)
        call.httpMethod = request.method
        for (name, value) in request.headers {
            call.setValue(value, forHTTPHeaderField: name)
        }
        call.httpBody = request.body
        if let timeout = request.timeout {
            call.timeoutInterval = timeout
        }
        let answered = Answered()
        session.dataTask(with: call) { data, response, error in
            answered.finish(data, response, error)
        }.resume()
        return try answered.wait()
    }

    private final class Answered: @unchecked Sendable {
        private let done = DispatchSemaphore(value: 0)
        private var outcome: Result<HubResponse, any Error>?

        func finish(_ data: Data?, _ response: URLResponse?, _ error: (any Error)?) {
            if let error {
                outcome = .failure(error)
            } else if let http = response as? HTTPURLResponse {
                var headers: [String: String] = [:]
                for (name, value) in http.allHeaderFields {
                    if let name = name as? String, let value = value as? String {
                        headers[name] = value
                    }
                }
                outcome = .success(HubResponse(status: http.statusCode, headers: headers, body: data ?? Data()))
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

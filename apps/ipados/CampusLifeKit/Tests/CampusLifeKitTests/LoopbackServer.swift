import Foundation
#if canImport(Glibc)
import Glibc
#else
import Darwin
#endif

/// An HTTP/1.1 server on 127.0.0.1 for what only a real connection shows: reply says, by a request's number among all
/// the requests it read, whether it gets an answer that keeps the connection open or has its connection closed with
/// no answer. It counts the connections it took and keeps the head and the body of each request.
final class LoopbackServer: @unchecked Sendable {
    enum Reply: Sendable {
        case answer(status: Int, headers: [String: String], body: String)
        case cut
        /// An answer whose Content-Length says length, its connection closed once body, shorter, is written.
        case cutAfter(status: Int, headers: [String: String], body: String, length: Int)
        /// An answer of length bytes of "a", written each bytes at a time with pause seconds between, so they arrive
        /// over time rather than all at once.
        case trickle(status: Int, headers: [String: String], length: Int, each: Int, pause: TimeInterval)
    }

    struct Failure: Error {
        let call: String
        let code: Int32
    }

    let port: UInt16
    private let listener: Int32
    private let reply: @Sendable (Int) -> Reply
    private let lock = NSLock()
    private var bodies: [String] = []
    private var heads: [String] = []
    private var accepted = 0
    private let stopping = Stopping()

    /// Set as the server goes; the thread that takes connections sees it and closes the socket.
    final class Stopping: @unchecked Sendable {
        private let lock = NSLock()
        private var done = false

        var stopped: Bool {
            lock.lock()
            defer { lock.unlock() }
            return done
        }

        func stop() {
            lock.lock()
            done = true
            lock.unlock()
        }
    }

    init(reply: @escaping @Sendable (Int) -> Reply) throws {
        // A write to a connection the client closed must fail, not end the test process.
        signal(SIGPIPE, SIG_IGN)
        #if canImport(Glibc)
        let listener = socket(AF_INET, Int32(SOCK_STREAM.rawValue), 0)
        #else
        let listener = socket(AF_INET, SOCK_STREAM, 0)
        #endif
        guard listener >= 0 else { throw Failure(call: "socket", code: errno) }
        var address = sockaddr_in()
        #if canImport(Darwin)
        address.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        #endif
        address.sin_family = sa_family_t(AF_INET)
        address.sin_port = 0
        address.sin_addr.s_addr = inet_addr("127.0.0.1")
        let size = socklen_t(MemoryLayout<sockaddr_in>.size)
        let bound = withUnsafePointer(to: &address) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { bind(listener, $0, size) }
        }
        guard bound == 0 else { throw Failure(call: "bind", code: errno) }
        guard listen(listener, 16) == 0 else { throw Failure(call: "listen", code: errno) }
        var named = sockaddr_in()
        var length = size
        let found = withUnsafeMutablePointer(to: &named) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { getsockname(listener, $0, &length) }
        }
        guard found == 0 else { throw Failure(call: "getsockname", code: errno) }
        self.listener = listener
        port = UInt16(bigEndian: named.sin_port)
        self.reply = reply
        let stopping = stopping
        Thread { [weak self, listener] in
            Self.acceptConnections(listener, stopping) { self?.took($0) ?? false }
        }.start()
    }

    deinit {
        stopping.stop()
    }

    var url: URL { URL(string: "http://127.0.0.1:\(port)")! }

    /// The connections taken so far.
    var connections: Int {
        lock.lock()
        defer { lock.unlock() }
        return accepted
    }

    /// The body of every request read so far, in the order they came.
    var requests: [String] {
        lock.lock()
        defer { lock.unlock() }
        return bodies
    }

    /// The request line and headers of every request read so far, in the order they came.
    var requestHeads: [String] {
        lock.lock()
        defer { lock.unlock() }
        return heads
    }

    /// Takes connections until the server is stopped, then closes the socket it listened on; took says whether the
    /// server still serves one.
    private static func acceptConnections(_ listener: Int32, _ stopping: Stopping, took: (Int32) -> Bool) {
        defer { close(listener) }
        var waiting = pollfd(fd: listener, events: Int16(POLLIN), revents: 0)
        while !stopping.stopped {
            let ready = poll(&waiting, 1, 50)
            if ready < 0 && errno != EINTR { return }
            if ready <= 0 { continue }
            let connection = accept(listener, nil, nil)
            if connection < 0 {
                if errno == EINTR { continue }
                return
            }
            if !took(connection) {
                close(connection)
                return
            }
        }
    }

    private func took(_ connection: Int32) -> Bool {
        lock.lock()
        accepted += 1
        lock.unlock()
        Thread { [self] in serve(connection) }.start()
        return true
    }

    private func serve(_ connection: Int32) {
        defer { close(connection) }
        var buffer: [UInt8] = []
        while let (head, body) = readRequest(connection, &buffer) {
            lock.lock()
            let number = bodies.count
            bodies.append(body)
            heads.append(head)
            lock.unlock()
            switch reply(number) {
            case .cut:
                return
            case .answer(let status, let headers, let body):
                let content = Array(body.utf8)
                guard writeAll(connection, Self.head(status, headers, length: content.count) + content) else { return }
            case .cutAfter(let status, let headers, let body, let length):
                _ = writeAll(connection, Self.head(status, headers, length: length) + Array(body.utf8))
                return
            case .trickle(let status, let headers, let length, let each, let pause):
                guard writeAll(connection, Self.head(status, headers, length: length)) else { return }
                var left = length
                while left > 0 {
                    let now = min(each, left)
                    guard writeAll(connection, [UInt8](repeating: 97, count: now)) else { return }
                    left -= now
                    Thread.sleep(forTimeInterval: pause)
                }
            }
        }
    }

    private static func head(_ status: Int, _ headers: [String: String], length: Int) -> [UInt8] {
        var head = "HTTP/1.1 \(status) Answer\r\nContent-Length: \(length)\r\n"
        for (name, value) in headers {
            head += "\(name): \(value)\r\n"
        }
        return Array((head + "\r\n").utf8)
    }

    /// The head and the body of the next request on connection, nil once the client closes it.
    private func readRequest(_ connection: Int32, _ buffer: inout [UInt8]) -> (String, String)? {
        let end = Array("\r\n\r\n".utf8)
        var headEnd: Int?
        while true {
            if headEnd == nil, let at = Self.find(end, in: buffer) {
                headEnd = at + end.count
            }
            if let headEnd {
                let raw = String(decoding: buffer[..<headEnd], as: UTF8.self)
                let head = raw.lowercased()
                let length = head.split(separator: "\r\n")
                    .first { $0.hasPrefix("content-length:") }
                    .flatMap { Int($0.dropFirst("content-length:".count).trimmingCharacters(in: .whitespaces)) } ?? 0
                if buffer.count >= headEnd + length {
                    let body = String(decoding: buffer[headEnd..<(headEnd + length)], as: UTF8.self)
                    buffer.removeFirst(headEnd + length)
                    return (raw, body)
                }
            }
            var chunk = [UInt8](repeating: 0, count: 4096)
            let count = chunk.withUnsafeMutableBytes { recv(connection, $0.baseAddress, $0.count, 0) }
            if count <= 0 { return nil }
            buffer += chunk[..<count]
        }
    }

    private func writeAll(_ connection: Int32, _ bytes: [UInt8]) -> Bool {
        var sent = 0
        while sent < bytes.count {
            let count = bytes[sent...].withUnsafeBytes { send(connection, $0.baseAddress, $0.count, 0) }
            if count <= 0 { return false }
            sent += count
        }
        return true
    }

    private static func find(_ needle: [UInt8], in haystack: [UInt8]) -> Int? {
        guard haystack.count >= needle.count else { return nil }
        return (0...(haystack.count - needle.count)).first { Array(haystack[$0..<($0 + needle.count)]) == needle }
    }
}

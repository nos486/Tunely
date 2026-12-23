import Foundation
import KeyhanKit
import Virtualization

/// Takes connections on 127.0.0.1 and passes each on to the SOCKS5 proxy inside the machine.
final class Proxy {
    /// The running machine once Keyhan is connected, else nil. Used on the main queue only.
    var machine: Machine?

    private var sent: Int64 = 0
    private var received: Int64 = 0
    private let counting = NSLock()

    /// Bytes to and from Keyhan so far.
    var traffic: (sent: Int64, received: Int64) {
        counting.lock()
        defer { counting.unlock() }
        return (sent, received)
    }

    private func count(_ n: Int, out: Bool) {
        counting.lock()
        if out { sent += Int64(n) } else { received += Int64(n) }
        counting.unlock()
    }

    init(port: UInt16) throws {
        let fd = socket(AF_INET, SOCK_STREAM, 0)
        var on: Int32 = 1
        setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &on, socklen_t(MemoryLayout<Int32>.size))
        var address = sockaddr_in()
        address.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        address.sin_family = sa_family_t(AF_INET)
        address.sin_port = port.bigEndian
        address.sin_addr.s_addr = inet_addr("127.0.0.1")
        let bound = withUnsafePointer(to: &address) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size)) }
        }
        guard fd >= 0, bound == 0, listen(fd, 128) == 0 else {
            throw KeyhanError("Port \(port) on this Mac is in use. Choose another with --port")
        }
        Thread.detachNewThread { [weak self] in
            while true {
                let client = accept(fd, nil, nil)
                if client < 0 {
                    usleep(10_000)
                    continue
                }
                DispatchQueue.main.async { self?.pass(client) }
            }
        }
    }

    private func pass(_ client: Int32) {
        guard let machine else {
            close(client)
            return
        }
        machine.openProxy { connection in
            guard let connection else {
                close(client)
                return
            }
            let inside = connection.fileDescriptor
            let both = DispatchGroup()
            for (from, to, out) in [(client, inside, true), (inside, client, false)] {
                both.enter()
                Thread.detachNewThread {
                    self.copy(from, to, out: out)
                    both.leave()
                }
            }
            both.notify(queue: .main) {
                close(client)
                connection.close()
            }
        }
    }

    private func copy(_ from: Int32, _ to: Int32, out: Bool) {
        let buffer = UnsafeMutableRawPointer.allocate(byteCount: 65_536, alignment: 16)
        defer { buffer.deallocate() }
        while true {
            let n = read(from, buffer, 65_536)
            if n < 0 && errno == EINTR { continue }
            if n > 0 && writeAll(to, buffer, n) {
                count(n, out: out)
                continue
            }
            // The end of one direction; after an error the other one has to stop as well.
            shutdown(to, SHUT_WR)
            if n != 0 { shutdown(from, SHUT_RD) }
            return
        }
    }
}

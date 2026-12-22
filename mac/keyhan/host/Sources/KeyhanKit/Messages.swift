import Foundation

/// What the small Linux says. The other direction is written by `Machine`. See ../../guest/agent.c.
public enum Message: Equatable {
    case ready
    case log(String)
    case up
    case address(String)
    case server(KeyhanServer)
    case random(Bool)
    case wantText(title: String, hint: String)
    case wantCode(phone: String)
    case wantMethod(Int)
    case push
    case register(String)
    case failed(again: Bool, String)

    public init?(line: String) {
        let f = line.split(separator: " ").map(String.init)
        func text(_ i: Int) -> String { f.count > i ? Self.decode(f[i]) : "" }
        switch f.first {
        case "ready": self = .ready
        case "log": self = .log(text(1))
        case "up": self = .up
        case "address" where f.count > 1: self = .address(f[1])
        case "server" where f.count > 2:
            guard let id = Int64(f[2]) else { return nil }
            self = .server(KeyhanServer(address: f[1], id: UInt32(truncatingIfNeeded: id), name: text(3)))
        case "random" where f.count > 1: self = .random(f[1] == "1")
        case "want-text": self = .wantText(title: text(1), hint: text(2))
        case "want-code": self = .wantCode(phone: text(1))
        case "want-method" where f.count > 1: self = .wantMethod(Int(f[1]) ?? 0)
        case "push": self = .push
        case "register": self = .register(text(1))
        case "failed" where f.count > 1: self = .failed(again: f[1] == "1", text(2))
        default: return nil
        }
    }

    public static func encode(_ s: String) -> String {
        s.isEmpty ? "-" : Data(s.utf8).base64EncodedString()
    }

    static func decode(_ s: String) -> String {
        s == "-" ? "" : String(decoding: Data(base64Encoded: s) ?? Data(), as: UTF8.self)
    }
}

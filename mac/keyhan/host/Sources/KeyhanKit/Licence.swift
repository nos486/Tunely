import CryptoKit
import Foundation

/// A problem only the user can fix: trying again by itself won't help.
public struct KeyhanError: Error, CustomStringConvertible {
    public let description: String
    public init(_ description: String) { self.description = description }
}

public struct KeyhanServer: Codable, Equatable {
    public var address: String
    public var id: UInt32
    public var name: String

    public init(address: String, id: UInt32, name: String) {
        self.address = address
        self.id = id
        self.name = name
    }
}

/// A Keyhan licence file (.usf, version 5): the part the library signs in with, and the servers.
/// The same as app/keyhan/java/app/tunely/keyhan/UsfReader.kt, until both programs share that code.
public struct Licence {
    public let params: Data
    public let user: UInt32
    public let servers: [KeyhanServer]
    public let random: Bool
    public let clientPort: Int
    /// Set when the file carries its own password.
    public let password: String

    private static let size = 65_536
    private static let headerSize = 512
    private static let checksum = 492
    private static let zoneAt = 8
    private static let serversAt = 248
    private static let serverSize = 80

    public init(_ data: Data) throws {
        let bytes = [UInt8](data)
        guard bytes.count != 948 else { throw KeyhanError("This is an old licence file (version 4), which can't be read. Ask your company for a new one") }
        guard bytes.count == Self.size else { throw KeyhanError("This is not a Keyhan licence file") }

        var header = Array(bytes[..<Self.headerSize])
        guard Array(Insecure.SHA1.hash(data: header[..<Self.checksum])) == Array(header[Self.checksum...]) else {
            throw KeyhanError("This licence file is damaged, or not a Keyhan one")
        }
        let seed = Int(Int8(bitPattern: header[0]))
        Self.unmask(&header, from: 1, key: seed)
        guard header[1] == UInt8(ascii: "V"), header[2] == UInt8(ascii: "T"), header[3] == 1 else {
            throw KeyhanError("This is not a Keyhan licence file")
        }
        let auto = header[124]
        let pin = auto == 1 ? Array(header[126..<min(126 + Int(header[125]), Self.headerSize)]) : []
        let key = bytes[(Self.headerSize + 32)..<(Self.headerSize + 64)]

        let at = Self.headerSize + 64 + 43_200
        var free = Array(bytes[at..<(at + 1308)])
        Self.unmask(&free, from: 0, key: seed + 43_776)
        let count = min(Int(free[1] & 0x78) >> 3, 12)
        let zone = free[Self.zoneAt] & 0x70

        params = Data(header[52..<116]) + Data(key) + Data(header[36..<52]) + Data([auto])
        user = Self.uint(free, Self.zoneAt + 33)
        servers = (0..<count).compactMap { Self.server(free, Self.serversAt + $0 * Self.serverSize, zone) }
        random = free[Self.zoneAt] & 0x80 == 0
        let port = Int(free[1209]) | Int(free[1210]) << 8
        clientPort = port == 0 ? 999 : port
        password = String(decoding: pin, as: UTF8.self)
    }

    private static func server(_ b: [UInt8], _ at: Int, _ zone: UInt8) -> KeyhanServer? {
        guard b[at] & 0x80 != 0, b[at] & 0x70 == zone else { return nil }
        let address = b[at + 40] == 0 ? b[(at + 41)...(at + 44)].map(String.init).joined(separator: ".") : text(b, at + 41, 32)
        return address.isEmpty ? nil : KeyhanServer(address: address, id: uint(b, at + 4), name: text(b, at + 8, 32))
    }

    private static func unmask(_ b: inout [UInt8], from: Int, key: Int) {
        for i in from..<b.count { b[i] ^= UInt8(truncatingIfNeeded: key + i) }
    }

    private static func text(_ b: [UInt8], _ at: Int, _ max: Int) -> String {
        String(decoding: b[at..<(at + max)].prefix { $0 != 0 }, as: UTF8.self).trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private static func uint(_ b: [UInt8], _ at: Int) -> UInt32 {
        (0..<4).reduce(0) { $0 | UInt32(b[at + $1]) << (8 * UInt32($1)) }
    }
}

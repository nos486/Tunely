import CryptoKit
import Foundation
import KeyhanKit

/// What has to stay the same, or is learned, from one connection to the next. No password.
struct Saved: Codable {
    /// Tells the server one computer from another.
    var machine = Int64.random(in: .min ... .max)
    /// The network card of the small Linux.
    var mac = "02:" + (0..<5).map { _ in String(format: "%02x", UInt8.random(in: 0...255)) }.joined(separator: ":")
    /// This computer's address in the tunnel, given by the server on the last connection.
    var address: String?
    var servers: [KeyhanServer]?
    var random: Bool?

    static let folder = FileManager.default.homeDirectoryForCurrentUser.appendingPathComponent("Library/Application Support/Tunely/Keyhan sample")

    private static func file(_ licence: Licence) -> URL {
        let name = SHA256.hash(data: licence.params).prefix(8).map { String(format: "%02x", $0) }.joined()
        return folder.appendingPathComponent("\(name).json")
    }

    static func load(_ licence: Licence) throws -> Saved {
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true, attributes: [.posixPermissions: 0o700])
        if let data = try? Data(contentsOf: file(licence)), let saved = try? JSONDecoder().decode(Saved.self, from: data) { return saved }
        let new = Saved()
        new.save(licence)
        return new
    }

    func save(_ licence: Licence) {
        try? JSONEncoder().encode(self).write(to: Self.file(licence), options: .atomic)
    }
}

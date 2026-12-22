import CryptoKit
import XCTest
@testable import KeyhanKit

final class KeyhanKitTests: XCTestCase {
    /// A made-up licence with two servers, one of them turned off.
    private func file(seed: UInt8 = 0xC3) -> [UInt8] {
        var b = [UInt8](repeating: 0, count: 65_536)
        let key = Int(Int8(bitPattern: seed))
        var h = [UInt8](repeating: 0, count: 512)
        h[1] = UInt8(ascii: "V"); h[2] = UInt8(ascii: "T"); h[3] = 1
        for i in 36..<116 { h[i] = UInt8(i) }
        h[124] = 1; h[125] = 4
        h.replaceSubrange(126..<130, with: Array("1234".utf8))
        for i in 1..<512 { h[i] ^= UInt8(truncatingIfNeeded: key + i) }
        h[0] = seed
        h.replaceSubrange(492..., with: Array(Insecure.SHA1.hash(data: h[..<492])))
        b.replaceSubrange(..<512, with: h)
        for i in 544..<576 { b[i] = 0xAB }

        var f = [UInt8](repeating: 0, count: 1308)
        f[1] = 2 << 3
        f[8] = 0x80 | 0x10
        f.replaceSubrange(41..<45, with: [0x78, 0x56, 0x34, 0x92])
        f[248] = 0x80 | 0x10
        f[252] = 7
        f.replaceSubrange(256..<260, with: Array("Main".utf8))
        f.replaceSubrange(289..<293, with: [192, 0, 2, 9])
        f[328] = 0x10
        f[1209] = 0xB8; f[1210] = 0x0B
        for i in f.indices { f[i] ^= UInt8(truncatingIfNeeded: key + 43_776 + i) }
        b.replaceSubrange(43_776..<(43_776 + 1308), with: f)
        return b
    }

    func testReadsALicence() throws {
        for seed: UInt8 in [0, 0x21, 0xC3] {
            let l = try Licence(Data(file(seed: seed)))
            XCTAssertEqual(l.servers, [KeyhanServer(address: "192.0.2.9", id: 7, name: "Main")])
            XCTAssertEqual(l.user, 0x9234_5678)
            XCTAssertEqual(l.clientPort, 3000)
            XCTAssertEqual(l.password, "1234")
            XCTAssertFalse(l.random)
            XCTAssertEqual(l.params.count, 113)
            var params = [UInt8](52..<116)
            params += [UInt8](repeating: 0xAB, count: 32)
            params += [UInt8](36..<52)
            params.append(1)
            XCTAssertEqual([UInt8](l.params), params)
        }
    }

    func testRefusesOtherFiles() {
        var damaged = file()
        damaged[60] ^= 1
        XCTAssertThrowsError(try Licence(Data(damaged)))
        XCTAssertThrowsError(try Licence(Data("hello".utf8)))
    }

    func testReadsMessages() {
        XCTAssertEqual(Message(line: "failed 0 " + Message.encode("Wrong password")), .failed(again: false, "Wrong password"))
        XCTAssertEqual(Message(line: "server vpn.example.com 7 -"), .server(KeyhanServer(address: "vpn.example.com", id: 7, name: "")))
        XCTAssertEqual(Message(line: "want-text \(Message.encode("کد")) -"), .wantText(title: "کد", hint: ""))
        XCTAssertNil(Message(line: "something else"))
    }
}

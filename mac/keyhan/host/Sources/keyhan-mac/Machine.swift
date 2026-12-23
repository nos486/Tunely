import Foundation
import KeyhanKit
import Virtualization

/// The small Linux that runs Keyhan's library. Everything here runs on the main queue, as
/// Virtualization wants, except reading.
final class Machine: NSObject, VZVirtualMachineDelegate {
    private static let controlPort: UInt32 = 5000
    private static let proxyPort: UInt32 = 5001

    private let vm: VZVirtualMachine
    private var control: VZVirtioSocketConnection?
    private var ended = false
    private let onMessage: (Message) -> Void
    private let onEnd: () -> Void

    init(folder: URL, mac: String, console: URL, onMessage: @escaping (Message) -> Void, onEnd: @escaping () -> Void) throws {
        let boot = VZLinuxBootLoader(kernelURL: folder.appendingPathComponent("kernel"))
        boot.initialRamdiskURL = folder.appendingPathComponent("initrd.gz")
        boot.commandLine = "console=hvc0 ip=dhcp panic=-1"

        let network = VZVirtioNetworkDeviceConfiguration()
        network.attachment = VZNATNetworkDeviceAttachment()
        if let address = VZMACAddress(string: mac) { network.macAddress = address }

        _ = FileManager.default.createFile(atPath: console.path, contents: nil)
        let serial = VZVirtioConsoleDeviceSerialPortConfiguration()
        serial.attachment = VZFileHandleSerialPortAttachment(fileHandleForReading: nil, fileHandleForWriting: try FileHandle(forWritingTo: console))

        let config = VZVirtualMachineConfiguration()
        config.bootLoader = boot
        config.cpuCount = max(VZVirtualMachineConfiguration.minimumAllowedCPUCount, min(2, VZVirtualMachineConfiguration.maximumAllowedCPUCount))
        config.memorySize = max(VZVirtualMachineConfiguration.minimumAllowedMemorySize, 192 << 20)
        config.networkDevices = [network]
        config.socketDevices = [VZVirtioSocketDeviceConfiguration()]
        config.serialPorts = [serial]
        config.entropyDevices = [VZVirtioEntropyDeviceConfiguration()]
        try config.validate()

        vm = VZVirtualMachine(configuration: config)
        self.onMessage = onMessage
        self.onEnd = onEnd
        super.init()
        vm.delegate = self
    }

    func start() {
        vm.start { result in
            switch result {
            case .success: self.connectControl(triesLeft: 150)
            case .failure(let error): self.end("The small Linux did not start: \(error.localizedDescription)")
            }
        }
    }

    /// Linux takes a moment before it listens.
    private func connectControl(triesLeft: Int) {
        guard !ended else { return }
        socket?.connect(toPort: Self.controlPort) { result in
            switch result {
            case .success(let connection):
                self.control = connection
                self.read(connection)
            case .failure where triesLeft > 0:
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.1) { self.connectControl(triesLeft: triesLeft - 1) }
            case .failure(let error):
                self.end("The small Linux does not answer: \(error.localizedDescription)")
            }
        }
    }

    private var socket: VZVirtioSocketDevice? { vm.socketDevices.first as? VZVirtioSocketDevice }

    private func read(_ connection: VZVirtioSocketConnection) {
        let fd = connection.fileDescriptor
        Thread.detachNewThread {
            var pending = [UInt8]()
            var chunk = [UInt8](repeating: 0, count: 4096)
            while true {
                let n = Darwin.read(fd, &chunk, chunk.count)
                if n < 0 && errno == EINTR { continue }
                if n <= 0 { break }
                pending += chunk[..<n]
                while let end = pending.firstIndex(of: 10) {
                    let line = String(decoding: pending[..<end], as: UTF8.self)
                    pending.removeSubrange(...end)
                    if let message = Message(line: line) { DispatchQueue.main.async { self.onMessage(message) } }
                }
            }
        }
    }

    func send(_ line: String) {
        guard let fd = control?.fileDescriptor, fd >= 0 else { return }
        _ = writeAll(fd, Array((line + "\n").utf8))
    }

    /// Opens a connection to Keyhan's proxy.
    func openProxy(_ done: @escaping (VZVirtioSocketConnection?) -> Void) {
        guard !ended, let socket else { return done(nil) }
        socket.connect(toPort: Self.proxyPort) { done(try? $0.get()) }
    }

    /// Signs out of Keyhan and switches the machine off.
    func quit() {
        send("quit")
        DispatchQueue.main.asyncAfter(deadline: .now() + 8) {
            guard !self.ended else { return }
            if self.vm.canStop { self.vm.stop { _ in self.end(nil) } } else { self.end(nil) }
        }
    }

    private func end(_ problem: String?) {
        guard !ended else { return }
        ended = true
        control?.close()
        control = nil
        if let problem { onMessage(.failed(again: false, problem)) }
        onEnd()
    }

    func guestDidStop(_ virtualMachine: VZVirtualMachine) { end(nil) }

    func virtualMachine(_ virtualMachine: VZVirtualMachine, didStopWithError error: Error) {
        end("The small Linux stopped: \(error.localizedDescription)")
    }
}

func writeAll(_ fd: Int32, _ bytes: [UInt8]) -> Bool {
    bytes.withUnsafeBytes { writeAll(fd, $0.baseAddress!, bytes.count) }
}

func writeAll(_ fd: Int32, _ start: UnsafeRawPointer, _ count: Int) -> Bool {
    var done = 0
    while done < count {
        let n = Darwin.write(fd, start + done, count - done)
        if n < 0 && errno == EINTR { continue }
        if n <= 0 { return false }
        done += n
    }
    return true
}

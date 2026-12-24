import Foundation
import KeyhanKit

/// How Tunely itself runs Keyhan (../../../../app, KeyhanLink.kt):
///
///   keyhan-mac --bridge <proxy port> <network card address> <console log>
///
/// Lines on the input go to the small Linux and its lines come out, as ../../../guest/agent.c lists
/// them, plus "traffic <sent> <received>" now and then. It signs out when the input ends, so it never
/// outlives Tunely.
func runBridge(_ arguments: [String]) -> Never {
    func tell(_ line: String) {
        if !writeAll(STDOUT_FILENO, Array((line + "\n").utf8)) { exit(1) }
    }
    func fail(_ text: String) -> Never {
        tell("failed 0 \(Message.encode(text))")
        exit(1)
    }
    // Control-C in a Terminal that started Tunely goes to this program too; Tunely ends it.
    signal(SIGINT, SIG_IGN)

    guard let port = UInt16(arguments[0]), port > 0 else { fail("Bad port") }
    let folder = (Bundle.main.executableURL ?? URL(fileURLWithPath: CommandLine.arguments[0])).resolvingSymlinksInPath()
        .deletingLastPathComponent().appendingPathComponent("linux")
    let proxy: Proxy
    do {
        proxy = try Proxy(port: port)
    } catch {
        fail("Port \(port) on this Mac is in use")
    }

    var machine: Machine?
    do {
        machine = try Machine(folder: folder, mac: arguments[1], console: URL(fileURLWithPath: arguments[2]), onLine: { line in
            if line == "up" { proxy.machine = machine }
            if line.hasPrefix("failed ") { proxy.machine = nil }
            tell(line)
        }, onEnd: { exit(0) })
    } catch {
        fail("Keyhan's small Linux can't run on this Mac: \(error.localizedDescription)")
    }
    machine?.start()

    Thread.detachNewThread {
        while let line = readLine() {
            DispatchQueue.main.async { machine?.send(line) }
        }
        DispatchQueue.main.async {
            proxy.machine = nil
            machine?.quit()
        }
    }
    var last: (sent: Int64, received: Int64) = (0, 0)
    let timer = DispatchSource.makeTimerSource(queue: .main)
    timer.schedule(deadline: .now() + 1, repeating: 1)
    timer.setEventHandler {
        let now = proxy.traffic
        if now != last { tell("traffic \(now.sent) \(now.received)") }
        last = now
    }
    timer.resume()
    withExtendedLifetime(timer) { dispatchMain() }
}

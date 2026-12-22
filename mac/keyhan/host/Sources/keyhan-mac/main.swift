import Foundation
import KeyhanKit

// Connects to Keyhan and offers it as a SOCKS5 proxy on this Mac. A sample, to find out whether
// Keyhan works this way before it becomes a part of Tunely for the Mac.

func say(_ text: String) {
    FileHandle.standardError.write(Data((text + "\n").utf8))
}

func stop(_ text: String) -> Never {
    say(text)
    exit(1)
}

func resolve(_ host: String) -> String? {
    var hints = addrinfo()
    hints.ai_family = AF_INET
    var found: UnsafeMutablePointer<addrinfo>?
    guard getaddrinfo(host, nil, &hints, &found) == 0, let found else { return nil }
    defer { freeaddrinfo(found) }
    var name = [CChar](repeating: 0, count: Int(NI_MAXHOST))
    guard getnameinfo(found.pointee.ai_addr, found.pointee.ai_addrlen, &name, socklen_t(name.count), nil, 0, NI_NUMERICHOST) == 0 else { return nil }
    return String(cString: name)
}

func askPassword() -> String {
    guard let typed = getpass("Keyhan password: ") else { stop("No password") }
    return String(cString: typed)
}

/// One run of the program: connects, asks what the server asks, and connects again when it drops.
final class Session {
    private let licence: Licence
    private let password: String
    private let folder: URL
    private let port: UInt16
    private let proxy: Proxy
    private var saved: Saved
    private var machine: Machine?
    private var wasUp = false
    private var again = false
    private var stopping = false
    private var attempts = 0
    private var newServers: [KeyhanServer] = []

    init(licence: Licence, password: String, folder: URL, port: UInt16) throws {
        self.licence = licence
        self.password = password
        self.folder = folder
        self.port = port
        saved = try Saved.load(licence)
        proxy = try Proxy(port: port)
    }

    func connect() {
        again = false
        newServers = []
        say("Starting the small Linux…")
        do {
            machine = try Machine(folder: folder, mac: saved.mac, console: Saved.folder.appendingPathComponent("console.log"),
                                  onMessage: { [weak self] in self?.handle($0) }, onEnd: { [weak self] in self?.ended() })
            machine?.start()
        } catch {
            stop("The small Linux can't run on this Mac: \(error.localizedDescription)")
        }
    }

    func quit() {
        if stopping { exit(1) }
        stopping = true
        guard let machine else { exit(0) }
        say("Signing out…")
        proxy.machine = nil
        machine.quit()
    }

    private func signIn() {
        var servers = saved.servers ?? licence.servers
        if saved.random ?? licence.random { servers.shuffle() }
        DispatchQueue.global().async { [servers] in // looking names up can take a while
            let found = servers.compactMap { s in resolve(s.address).map { (s, $0) } }
            DispatchQueue.main.async { self.signIn(found) }
        }
    }

    private func signIn(_ servers: [(KeyhanServer, String)]) {
        guard let machine, !stopping else { return }
        guard !servers.isEmpty else { return handle(.failed(again: true, "Could not find the address of the Keyhan server")) }
        machine.send("time \(Int(Date().timeIntervalSince1970))")
        machine.send("module 5 \(licence.params.base64EncodedString())")
        machine.send("password \(Message.encode(password))")
        machine.send("user \(licence.user)")
        machine.send("client \(licence.clientPort) \(saved.machine)")
        machine.send("address \(saved.address ?? "10.2.0.\(Int.random(in: 1...254))")")
        for (s, ip) in servers { machine.send("server \(ip) \(s.id) \(Message.encode(s.name))") }
        machine.send("connect")
    }

    private func handle(_ message: Message) {
        switch message {
        case .ready: signIn()
        case .log(let text): say("  \(text.trimmingCharacters(in: .whitespacesAndNewlines))")
        case .address(let ip): saved.address = ip
        case .server(let s): newServers.append(s)
        case .random(let on): saved.random = on
        case .up:
            if !newServers.isEmpty { saved.servers = newServers }
            saved.save(licence)
            wasUp = true
            attempts = 0
            proxy.machine = machine
            say("""

            Connected. Keyhan's SOCKS5 proxy is on 127.0.0.1:\(port). To try it, in another Terminal window:
              curl -v --socks5-hostname 127.0.0.1:\(port) http://<an address inside your company>
            Press Control-C here to disconnect.

            """)
        case .wantText(let title, let hint): ask([title, hint].filter { !$0.isEmpty }.joined(separator: ": ")) { "text \(Message.encode($0))" }
        case .wantCode(let phone): ask(phone.isEmpty ? "Enter the code" : "Enter the code sent to \(phone)") { "code \(Message.encode($0))" }
        case .wantMethod(let bits):
            let methods = [(2, "password"), (4, "code"), (8, "approve in the authenticator app"), (16, "certificate")].filter { bits & $0.0 != 0 }
            ask("Sign in with: " + methods.enumerated().map { "\($0.offset + 1) \($0.element.1)" }.joined(separator: ", ")) { answer in
                guard let n = Int(answer), methods.indices.contains(n - 1) else { return "cancel" }
                return "method \(methods[n - 1].0)"
            }
        case .push: say("Approve the sign-in in your authenticator app.")
        case .register(let code): say("Add this code to your authenticator app, then enter the code it shows: \(code)")
        case .failed(let again, let text):
            say(text)
            self.again = again
            proxy.machine = nil
            machine?.quit()
        }
    }

    /// An empty answer cancels the sign-in.
    private func ask(_ question: String, _ line: @escaping (String) -> String) {
        let asking = machine
        Thread.detachNewThread {
            FileHandle.standardError.write(Data("\(question): ".utf8))
            let answer = (readLine() ?? "").trimmingCharacters(in: .whitespaces)
            DispatchQueue.main.async { asking?.send(answer.isEmpty ? "cancel" : line(answer)) }
        }
    }

    private func ended() {
        proxy.machine = nil
        machine = nil
        if stopping { exit(0) }
        // The first sign-in is tried once: what is wrong then is for the user to see.
        guard again, wasUp else { exit(1) }
        attempts += 1
        let wait = min(60, 1 << min(attempts, 6))
        say("Connecting again in \(wait) s")
        DispatchQueue.main.asyncAfter(deadline: .now() + .seconds(wait)) { if !self.stopping { self.connect() } }
    }
}

setbuf(stdout, nil)
signal(SIGPIPE, SIG_IGN)

var path: String?
var port: UInt16 = 1085
var arguments = CommandLine.arguments.dropFirst()
while let a = arguments.popFirst() {
    if a == "--port", let p = arguments.popFirst().flatMap({ UInt16($0) }), p > 0 {
        port = p
    } else if !a.hasPrefix("-"), path == nil {
        path = a
    } else {
        path = nil
        break
    }
}
guard let path else { stop("usage: keyhan-mac [--port 1085] <licence.usf>") }

let folder = (Bundle.main.executableURL ?? URL(fileURLWithPath: CommandLine.arguments[0])).resolvingSymlinksInPath().deletingLastPathComponent().appendingPathComponent("linux")
let session: Session
do {
    guard let data = FileManager.default.contents(atPath: path) else { stop("Can't read \(path)") }
    let licence = try Licence(data)
    guard !licence.servers.isEmpty else { stop("The licence file names no server") }
    session = try Session(licence: licence, password: licence.password.isEmpty ? askPassword() : licence.password, folder: folder, port: port)
} catch {
    stop("\(error)")
}

signal(SIGINT, SIG_IGN)
let interrupt = DispatchSource.makeSignalSource(signal: SIGINT, queue: .main)
interrupt.setEventHandler { session.quit() }
interrupt.resume()
session.connect()
dispatchMain()

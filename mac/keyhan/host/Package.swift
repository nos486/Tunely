// swift-tools-version:5.9
import PackageDescription

let package = Package(
    name: "keyhan-mac",
    platforms: [.macOS(.v13)],
    targets: [
        .target(name: "KeyhanKit"),
        .executableTarget(name: "keyhan-mac", dependencies: ["KeyhanKit"]),
        .testTarget(name: "KeyhanKitTests", dependencies: ["KeyhanKit"]),
    ]
)

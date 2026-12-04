// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "CampusLifeKit",
    platforms: [.iOS(.v18), .macOS(.v15)],
    products: [
        .library(name: "CampusLifeKit", targets: ["CampusLifeKit", "Wire"]),
    ],
    targets: [
        .target(name: "CampusLifeKit"),
        .target(name: "Wire"),
        .target(name: "Harness", dependencies: ["Wire"]),
        .executableTarget(name: "contract-harness", dependencies: ["Harness"]),
        .testTarget(name: "CampusLifeKitTests", dependencies: ["CampusLifeKit"]),
        .testTarget(name: "WireTests", dependencies: ["Wire"]),
        .testTarget(name: "HarnessTests", dependencies: ["Harness"]),
    ]
)

// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "CampusLifeKit",
    platforms: [.iOS(.v18), .macOS(.v15)],
    products: [
        .library(name: "CampusLifeKit", targets: ["CampusLifeKit", "Wire"]),
    ],
    targets: [
        .systemLibrary(name: "CSQLite", providers: [.apt(["libsqlite3-dev"])]),
        .target(
            name: "CampusLifeKit",
            dependencies: ["Wire", .target(name: "CSQLite", condition: .when(platforms: [.linux]))],
            resources: [.copy("client.sql")]
        ),
        .target(name: "Wire"),
        .target(name: "Harness", dependencies: ["Wire"]),
        .executableTarget(name: "contract-harness", dependencies: ["Harness"]),
        .testTarget(name: "CampusLifeKitTests", dependencies: ["CampusLifeKit", "Wire"]),
        .testTarget(name: "WireTests", dependencies: ["Wire"]),
        .testTarget(name: "HarnessTests", dependencies: ["Harness"]),
    ]
)

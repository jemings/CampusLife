// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "CampusLifeKit",
    platforms: [.iOS(.v18)],
    products: [
        .library(name: "CampusLifeKit", targets: ["CampusLifeKit"]),
    ],
    targets: [
        .target(name: "CampusLifeKit"),
        .testTarget(name: "CampusLifeKitTests", dependencies: ["CampusLifeKit"]),
    ]
)

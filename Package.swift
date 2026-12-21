// swift-tools-version: 5.9

import PackageDescription

let package = Package(
    name: "SpecKit",
    platforms: [.iOS(.v14), .macOS(.v11)],
    products: [
        .library(name: "SpecKit", targets: ["SpecKit"]),
        .library(name: "SpecKitSwiftUI", targets: ["SpecKitSwiftUI"]),
        .library(name: "SpecKitTesting", targets: ["SpecKitTesting"]),
    ],
    targets: [
        .target(name: "SpecKit"),
        .target(
            name: "SpecKitSwiftUI",
            dependencies: ["SpecKit"],
            swiftSettings: [.enableExperimentalFeature("StrictConcurrency")]
        ),
        .target(
            name: "SpecKitTesting",
            dependencies: ["SpecKit"],
            swiftSettings: [.enableExperimentalFeature("StrictConcurrency")]
        ),
        .testTarget(
            name: "SpecKitTests",
            dependencies: ["SpecKit", "SpecKitSwiftUI", "SpecKitTesting"]
        ),
    ],
    swiftLanguageVersions: [.v5]
)

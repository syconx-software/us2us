// swift-tools-version:5.9
// The Swift smoke test's package (scripts/build.sh test-swift copies it next to the built XCFramework, the generated
// PqKit.swift and the Drive vectors, under the Cargo target directory, and runs `swift test` there).
import PackageDescription

let package = Package(
    name: "PqKitSmoke",
    platforms: [.macOS(.v14), .iOS(.v17)],
    targets: [
        .binaryTarget(name: "PqKitFFI", path: "PqKitFFI.xcframework"),
        .target(name: "PqKit", dependencies: ["PqKitFFI"], path: "Sources/PqKit"),
        .testTarget(
            name: "PqKitTests",
            dependencies: ["PqKit"],
            path: "Tests/PqKitTests",
            resources: [.copy("drive-interop.txt")]
        ),
    ]
)

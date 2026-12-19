// swift-tools-version: 6.0
// Wraps only Sentry's static XCFramework so SwiftPM does not fetch the other six binary variants (~2.65 GB) from getsentry/sentry-cocoa.
import PackageDescription

let package = Package(
    name: "Sentry",
    platforms: [.iOS(.v18)],
    products: [
        .library(name: "Sentry", targets: ["Sentry", "SentryCppHelper"]),
    ],
    targets: [
        .binaryTarget(
            name: "Sentry",
            url: "https://github.com/getsentry/sentry-cocoa/releases/download/9.29.0/Sentry.xcframework.zip",
            checksum: "63fe5a7258097fded9ef485bbb1d8e80e1e91d419ee6d8a6ad405454b5b50fef"),
        .target(
            name: "SentryCppHelper",
            path: "Sources/SentryCppHelper",
            linkerSettings: [.linkedLibrary("c++")]),
    ])

// swift-tools-version: 5.10
import PackageDescription

let package = Package(
    name: "ParakeetBridge",
    platforms: [.macOS(.v14)],
    dependencies: [.package(url: "https://github.com/FluidInference/FluidAudio.git", exact: "0.18.5")],
    targets: [.executableTarget(name: "parakeet", dependencies: [
        .product(name: "FluidAudio", package: "FluidAudio")
    ])]
)

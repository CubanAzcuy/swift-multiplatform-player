// swift-tools-version:6.0
import PackageDescription

// The neighbours come from GitHub, or from the folder SWIFT_MULTIPLATFORM_LOCAL, where each has its repo's name.
func library(_ repo: String) -> Package.Dependency {
    Context.environment["SWIFT_MULTIPLATFORM_LOCAL"].map { .package(path: "\($0)/\(repo)") } ?? .package(url: "https://github.com/CubanAzcuy/\(repo).git", branch: "main")
}
let core: (String) -> Target.Dependency = { .product(name: $0, package: "swift-multiplatform") }
// Foundation brings 36 MB of data on Android and Linux; this has the few types that are needed.
let foundation = Target.Dependency.product(name: "SwiftMultiplatformFoundation", package: "swift-multiplatform", condition: .when(platforms: [.android, .linux]))


let package = Package(
    name: "swift-multiplatform-player",
    platforms: [.iOS(.v17), .tvOS(.v17), .macOS(.v14)],
    products: [.library(name: "SwiftMultiplatformPlayer", targets: ["SwiftMultiplatformPlayer"])],
    dependencies: [library("swift-multiplatform")],
    targets: [
        // Video with the system's players: AVPlayer on Apple, Media3 on Android (its Kotlin half is in Android/).
        .target(name: "SwiftMultiplatformPlayer", dependencies: [core("SwiftMultiplatform"), core("SwiftMultiplatformRuntime"), foundation,
            // Its controls: Material 3's on Android and Linux, Cupertino's on Apple.
            .product(name: "SwiftMultiplatformMaterial3", package: "swift-multiplatform", condition: .when(platforms: [.android, .linux])),
            .product(name: "SwiftMultiplatformCupertino", package: "swift-multiplatform", condition: .when(platforms: [.iOS, .tvOS, .macOS, .macCatalyst, .visionOS]))]),
        .testTarget(name: "SwiftMultiplatformPlayerTests", dependencies: ["SwiftMultiplatformPlayer", core("SwiftMultiplatform"), core("SwiftMultiplatformRuntime")]),
    ],
    swiftLanguageModes: [.v5]
)

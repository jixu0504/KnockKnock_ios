// swift-tools-version: 5.9
import PackageDescription

// KnockDev —— 敲敲 iOS 的 macOS 辅助 App（SwiftUI + devicectl）
// 零第三方依赖；产出可执行文件，再由 build_app.sh 组装成 .app。
let package = Package(
    name: "KnockDev",
    platforms: [
        .macOS(.v14)
    ],
    products: [
        .executable(name: "KnockDev", targets: ["KnockDev"])
    ],
    targets: [
        .executableTarget(
            name: "KnockDev",
            path: "Sources/KnockDev"
        )
    ]
)

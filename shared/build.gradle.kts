// shared/build.gradle.kts — 【本地 iOS 构建脚手架】
// 上游原文件已备份为 build.gradle.kts.upstream（含 Android target / Compose Multiplatform / AGP 配置）。
// 本机无 Android SDK，且 shared 源码 0 处 androidx.compose import，
// 因此这里仅保留 iOS 两个 target（iosArm64 + iosSimulatorArm64），用于链接 Shared.framework 供 Xcode 工程使用。
// 恢复上游配置：`cp shared/build.gradle.kts.upstream shared/build.gradle.kts`
plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.sqldelight)
}

sqldelight {
    databases {
        create("RhodesDatabase") {
            packageName.set("com.rhodes.privatechat.shared.db")
        }
    }
}

kotlin {
    // iOS-port：真机 + Apple Silicon 模拟器两个 target，导出静态 framework 供 Xcode 集成
    // Mac-port：追加 macosArm64，与 iOS 共用 appleMain（Foundation-only 的 51 个文件）
    val iosArm64Target = iosArm64()
    val iosSimulatorTarget = iosSimulatorArm64()
    val macosArm64Target = macosArm64()
    listOf(iosArm64Target, iosSimulatorTarget, macosArm64Target).forEach { appleTarget ->
        appleTarget.binaries.framework {
            baseName = "Shared"
            isStatic = true
        }
    }

    sourceSets {
        commonMain.dependencies {
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.kotlinx.datetime)
            implementation(libs.ktor.client.core)
            implementation(libs.ktor.client.content.negotiation)
            implementation(libs.ktor.serialization.kotlinx.json)
            implementation(libs.sqldelight.runtime)
            implementation(libs.sqldelight.coroutines)
            implementation(libs.multiplatform.settings)
            implementation(libs.multiplatform.settings.coroutines)
            implementation(libs.koin.core)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
        // appleMain：由 Kotlin 默认层级模板（apple 组）自动创建，iosMain/macosMain 均 dependsOn 它；
        // SQLDelight native-driver 与 Ktor Darwin 引擎在 iOS/macOS 两端通用，放 appleMain 供共享代码使用。
        appleMain.dependencies {
            implementation(libs.sqldelight.native)
            implementation(libs.ktor.client.darwin)
        }
        iosMain.dependencies {
            implementation(libs.sqldelight.native)
            implementation(libs.ktor.client.darwin)
        }
        // Reuse only the Foundation/SQLDelight cold-start fixture. No simulator or device.
        val coldRestoreFixture = tasks.register<Sync>("syncMacColdRestoreFixture") {
            from("src/iosTest/kotlin") { include("**/BackupColdRestoreIosTest.kt") }
            into(layout.buildDirectory.dir("generated/testFixtures/coldRestore"))
        }
        macosTest.get().kotlin.srcDir(coldRestoreFixture)
        macosMain.dependencies {
            implementation(libs.sqldelight.native)
            implementation(libs.ktor.client.darwin)
        }
    }
}
// iOS 测试资源：KGP 不会把 commonTest resources 拷入 debugTest bundle 目录，
// 资源型测试（golden 金样等 35 件）依赖此 copy task（clean build 后自动补齐）。
val copyIosTestResources = tasks.register<Copy>("copyIosTestResources") {
    from("../ios/KnockKnock/Resources/PartnerGlossary.tsv")
    from("src/commonTest/resources")
    into(layout.buildDirectory.dir("bin/iosSimulatorArm64/debugTest"))
}
tasks.matching { it.name == "linkDebugTestIosSimulatorArm64" }.configureEach {
    finalizedBy(copyIosTestResources)
}
tasks.matching { it.name == "iosSimulatorArm64Test" }.configureEach {
    dependsOn(copyIosTestResources)
}
// macOS 测试资源：同 iOS 口径，把 commonTest resources 拷进 macos debugTest bundle 目录。
val copyMacosTestResources = tasks.register<Copy>("copyMacosTestResources") {
    from("src/commonTest/resources")
    into(layout.buildDirectory.dir("bin/macosArm64/debugTest"))
}
tasks.matching { it.name == "linkDebugTestMacosArm64" }.configureEach {
    finalizedBy(copyMacosTestResources)
}
tasks.matching { it.name == "macosArm64Test" }.configureEach {
    dependsOn(copyMacosTestResources)
}

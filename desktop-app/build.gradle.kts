import dev.nucleusframework.desktop.application.dsl.AppImageCategory
import dev.nucleusframework.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.5.0"
    kotlin("plugin.compose") version "2.5.0"
    id("org.jetbrains.compose") version "1.13.0"
    id("dev.nucleusframework") version "3.0.9"
}

group = "dev.nucleusframework"
// Same version source of truth as the library, Gradle plugin, and IntelliJ plugin.
version =
    file("../VERSION").readText().trim().also { v ->
        val tag = providers.environmentVariable("GITHUB_REF").orNull
            ?.takeIf { it.startsWith("refs/tags/v") }
            ?.removePrefix("refs/tags/v")
        require(tag == null || tag == v) { "Tag v$tag doesn't match VERSION ($v)" }
    }

val desktopVersion = version.toString()
val nativePackageVersion = desktopVersion.substringBefore("-")

val jvm25 =
    javaToolchains
        .launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) }
        .map { it.metadata.installationPath.asFile.absolutePath }

kotlin {
    jvmToolchain(25)
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_25)
    }
    sourceSets.main {
        // Preview analysis (component tree, UI checks, image comparison), shared with the Gradle & IntelliJ plugins.
        kotlin.srcDir("../gradle-plugin/src/shared/kotlin")
    }
}

// Native macOS simulator helpers (simstream.m, simbutton.swift, CoreDevice.swiftinterface), shared with intellij-plugin.
tasks.named<ProcessResources>("processResources") {
    from("../intellij-plugin/src/main/resources") {
        include("dev/nucleusframework/composeswiftui/remote/**")
    }
    // The simulator of Compose SwiftUI, built on the Mac from its sources.
    from("../gradle-plugin/src/main/resources") {
        include("dev/nucleusframework/composeswiftui/simulator/**")
    }
}

dependencies {
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation("org.jetbrains.compose.material:material-icons-extended:1.7.3")

    // Nucleus 3.0 desktop runtime (Tao window backend, no AWT window loop)
    implementation("dev.nucleusframework:nucleus.nucleus-application:3.0.9")
    implementation("dev.nucleusframework:nucleus.window-material3:3.0.9")
    implementation("dev.nucleusframework:nucleus.darkmode-detector:3.0.9")
    implementation("dev.nucleusframework:nucleus.graalvm-runtime:3.0.9")

    // Async, JSON & logging
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("com.google.code.gson:gson:2.13.1")

    testImplementation("junit:junit:4.13.2")
}

tasks.test {
    useJUnit()
}

nucleus.application {
    mainClass = "dev.nucleusframework.composeswiftui.desktop.MainKt"
    javaHome = jvm25.get()
    jvmArgs(
        "--enable-native-access=ALL-UNNAMED",
    )

    additionalLaunchers {
        create("compose-swiftui-mcp") {
            mainClass = "dev.nucleusframework.composeswiftui.desktop.McpCliKt"
            winConsole = true
        }
    }

    graalvm {
        isEnabled = true
        javaLanguageVersion = 25
        imageName = "compose-swiftui-studio"
    }

    nativeDistributions {
        targetFormats(
            TargetFormat.Dmg,
            TargetFormat.Msi,
            TargetFormat.Nsis,
            TargetFormat.Deb,
            TargetFormat.Rpm,
            TargetFormat.AppImage,
        )
        appName = "Compose SwiftUI Studio"
        packageName = "ComposeSwiftUIStudio"
        packageVersion = nativePackageVersion
        description = "Standalone desktop previews, iOS simulator, Apple builds, and MCP server for Compose SwiftUI"
        homepage = "https://github.com/NucleusFramework/ComposeSwiftUI"
        artifactName = $$"${name}-${version}-${os}-${arch}.${ext}"
        modules("java.desktop", "java.logging", "jdk.httpserver")
        cleanupNativeLibs = true

        macOS {
            iconFile.set(project.file("packaging/icons/icon.icns"))
            bundleID = "dev.nucleusframework.composeswiftui.studio"
            appCategory = "public.app-category.developer-tools"
            dockName = "Compose SwiftUI Studio"
        }
        linux {
            iconFile.set(project.file("packaging/icons/icon.png"))
            debMaintainer = "Nucleus Framework <dev@nucleusframework.dev>"
            debDepends = listOf("libgtk-3-0")
            rpmRequires = listOf("gtk3", "libX11")
            appImage {
                category = AppImageCategory.Development
                genericName = "Compose SwiftUI Studio"
                synopsis = "Desktop previews, iOS simulator, and MCP server for Compose SwiftUI"
            }
        }
        windows {
            iconFile.set(project.file("packaging/icons/icon.ico"))
            menuGroup = "Compose SwiftUI Studio"
            upgradeUuid = "9e7b13f8-842d-4a51-b9e4-37c6d0a81b52"
        }
    }
}

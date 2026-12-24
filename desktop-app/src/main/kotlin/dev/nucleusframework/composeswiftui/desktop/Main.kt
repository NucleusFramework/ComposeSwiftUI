package dev.nucleusframework.composeswiftui.desktop

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.rememberWindowState
import dev.nucleusframework.application.nucleusApplication
import dev.nucleusframework.composeswiftui.desktop.core.DesktopState
import dev.nucleusframework.composeswiftui.desktop.ui.StudioApp
import dev.nucleusframework.composeswiftui.desktop.ui.StudioTheme
import dev.nucleusframework.darkmodedetector.isSystemInDarkMode
import dev.nucleusframework.window.material.MaterialDecoratedWindow
import dev.nucleusframework.window.material.rememberMaterialTitleBarStyle
import java.io.File

/**
 * Entry point for Compose SwiftUI Studio (Nucleus Desktop, Tao backend, no AWT window loop).
 * Also supports headless MCP flags:
 *   --mcp-stdio [--project <dir>]
 *   --mcp-http  [--project <dir>] [--port <n>]
 */
fun main(args: Array<String>) {
    if ("--mcp-stdio" in args || "--mcp-http" in args || "--mcp" in args) {
        runMcpCli(args)
        return
    }

    val initialProject = args.firstOrNull { !it.startsWith("-") }?.let(::File)?.takeIf(File::isDirectory)

    nucleusApplication(args) {
        val state = remember {
            DesktopState().also { s ->
                if (initialProject != null) s.openProject(initialProject)
            }
        }
        DisposableEffect(Unit) {
            onDispose { state.close() }
        }
        val dark = isSystemInDarkMode()
        val colors = StudioTheme.colorScheme(dark)
        MaterialTheme(colorScheme = colors) {
            val titleBarStyle = rememberMaterialTitleBarStyle(colors)
            MaterialDecoratedWindow(
                onCloseRequest = {
                    state.close()
                    exitApplication()
                },
                state = rememberWindowState(size = DpSize(1280.dp, 820.dp)),
                title = "Compose SwiftUI Studio",
                titleBarStyle = titleBarStyle,
            ) {
                MaterialTheme(colorScheme = colors) {
                    StudioApp(state = state)
                }
            }
        }
    }
}

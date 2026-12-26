package dev.nucleusframework.composeswiftui.desktop

import dev.nucleusframework.composeswiftui.desktop.core.PreviewRenderer
import dev.nucleusframework.composeswiftui.desktop.core.SettingsStore
import dev.nucleusframework.composeswiftui.desktop.mcp.HttpMcpServer
import dev.nucleusframework.composeswiftui.desktop.mcp.McpDispatcher
import java.io.File

/**
 * Headless MCP launcher (`compose-swiftui-mcp` additional launcher bundled by Nucleus).
 * Defaults to stdio JSON-RPC 2.0 so coding agents (Claude Code, Codex, Cursor, etc.) can invoke it directly;
 * pass `--http [--port <n>]` to expose the Streamable HTTP server instead.
 */
fun main(args: Array<String>) {
    runMcpCli(args)
}

fun runMcpCli(args: Array<String>) {
    val projectArg = argValue(args, "--project")?.let(::File)
    val portArg = argValue(args, "--port")?.toIntOrNull()
    val useHttp = "--http" in args || "--mcp-http" in args
    val dispatcher = McpDispatcher(
        renderer = PreviewRenderer(),
        defaultProjectProvider = {
            projectArg ?: SettingsStore.current.lastProject.takeIf(String::isNotBlank)?.let(::File)
        },
        serverVersion = "dev",
        onActivity = { if (useHttp) System.err.println(it) },
    )
    if (useHttp) {
        val server = HttpMcpServer(dispatcher)
        val url = server.start(portArg ?: SettingsStore.current.mcpPort)
        if (url == null) {
            System.err.println("Failed to bind MCP HTTP server.")
            kotlin.system.exitProcess(1)
        }
        System.err.println("Compose SwiftUI MCP HTTP server listening at $url")
        Runtime.getRuntime().addShutdownHook(Thread { server.close() })
        Thread.currentThread().join()
    } else {
        dispatcher.runStdio()
    }
}

private fun argValue(args: Array<String>, flag: String): String? {
    val idx = args.indexOf(flag)
    return if (idx >= 0 && idx + 1 < args.size) args[idx + 1] else null
}

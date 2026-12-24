package dev.nucleusframework.composeswiftui.desktop.mcp

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.nucleusframework.composeswiftui.desktop.core.DesktopLog
import dev.nucleusframework.composeswiftui.desktop.core.PreviewAgent
import dev.nucleusframework.composeswiftui.desktop.core.PreviewAgentException
import dev.nucleusframework.composeswiftui.desktop.core.PreviewRenderer
import dev.nucleusframework.composeswiftui.desktop.core.SettingsStore
import kotlinx.coroutines.runBlocking
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.Executors

/**
 * Shared JSON-RPC 2.0 MCP handler for Compose SwiftUI Studio.
 * Serves the 9 [McpTools] over both Streamable HTTP ([HttpMcpServer]) and stdio ([runStdio]).
 */
class McpDispatcher(
    private val renderer: PreviewRenderer,
    private val defaultProjectProvider: () -> File?,
    private val serverVersion: String = "dev",
    private val onActivity: (String) -> Unit = {},
) {
    val gson = GsonBuilder().disableHtmlEscaping().create()

    fun handleJsonRpc(message: JsonObject): JsonObject? {
        val id = message.get("id") ?: return null
        val params = message.getAsJsonObject("params") ?: JsonObject()
        return when (message.get("method")?.asString) {
            "initialize" -> result(id, initialize(params))
            "ping" -> result(id, JsonObject())
            "tools/list" -> result(id, JsonObject().apply {
                add("tools", JsonArray().apply { McpTools.all.forEach { add(schema(it)) } })
            })
            "tools/call" -> result(id, call(params))
            else -> error(id, -32601, "Method not found")
        }
    }

    private fun initialize(params: JsonObject): JsonObject = JsonObject().apply {
        val requested = params.get("protocolVersion")?.asString
        addProperty("protocolVersion", requested?.takeIf { it in PROTOCOL_VERSIONS } ?: PROTOCOL_VERSIONS.first())
        add("capabilities", JsonObject().apply {
            add("tools", JsonObject().apply { addProperty("listChanged", false) })
        })
        add("serverInfo", JsonObject().apply {
            addProperty("name", "compose-swiftui")
            addProperty("title", "Compose SwiftUI Studio (iOS & macOS builds and previews)")
            addProperty("version", serverVersion)
        })
        addProperty(
            "instructions",
            "You CAN compile, test, and build for iOS and macOS through this MCP server — both directly on macOS and from " +
                "Linux or Windows via the configured Remote Mac over SSH (sources are synced automatically and errors come " +
                "back with local paths). Use run_apple_gradle for Kotlin Multiplatform / Compose SwiftUI Gradle tasks " +
                "(e.g. :shared:compileKotlinIosSimulatorArm64, :shared:compileKotlinMacosArm64) and build_xcode_project " +
                "to compile or test .xcodeproj/.xcworkspace projects. Also render Compose SwiftUI @Preview composables with " +
                "real SwiftUI, inspect the PNG, component tree and UI checks, edit, and render again. Pass projectPath " +
                "when no project is open in Studio or when targeting a specific project.",
        )
    }

    private fun schema(tool: McpTools.Tool): JsonObject = JsonObject().apply {
        addProperty("name", tool.name)
        addProperty("description", tool.description)
        add("inputSchema", JsonObject().apply {
            addProperty("type", "object")
            val properties = JsonObject()
            for (param in tool.params + PROJECT_PARAM) {
                properties.add(param.name, JsonObject().apply {
                    addProperty("type", param.type)
                    addProperty("description", param.description)
                    if (param.type == "array") add("items", JsonObject().apply { addProperty("type", "string") })
                    param.default?.let { add("default", gson.toJsonTree(it)) }
                })
            }
            add("properties", properties)
            add("required", JsonArray().apply { tool.params.filter { it.default == null }.forEach { add(it.name) } })
        })
    }

    private fun call(params: JsonObject): JsonObject {
        val toolName = params.get("name")?.asString
        val tool = McpTools.all.firstOrNull { it.name == toolName }
            ?: return toolResult("Unknown tool $toolName", isError = true)
        @Suppress("UNCHECKED_CAST")
        val given = params.getAsJsonObject("arguments")?.let { gson.fromJson(it, Map::class.java) as Map<String, Any?> }.orEmpty()
        val missing = tool.params.filter { param ->
            param.default == null && when (val value = given[param.name]) {
                null -> true
                is Collection<*> -> value.isEmpty()
                else -> value.toString().isEmpty()
            }
        }
        if (missing.isNotEmpty()) return toolResult("Missing ${missing.joinToString { it.name }}", isError = true)
        val args = tool.params.associate { it.name to (given[it.name] ?: it.default) }
        onActivity("MCP call: ${tool.name}")
        return try {
            val root = resolveProject(given["projectPath"]?.toString().orEmpty(), tool.params.filter { it.isPath }.map { args[it.name].toString() })
            toolResult(runBlocking { PreviewAgent(root, renderer).(tool.run)(McpTools.Args(args)) })
        } catch (e: PreviewAgentException) {
            toolResult(e.message ?: "Failed", isError = true)
        } catch (e: Throwable) {
            DesktopLog.warn("MCP tool ${tool.name} failed", e)
            toolResult("${e::class.simpleName}: ${e.message}", isError = true)
        }
    }

    private fun resolveProject(projectPath: String, paths: List<String>): File {
        if (projectPath.isNotBlank()) {
            val dir = File(projectPath).canonicalFile
            if (!dir.isDirectory) throw PreviewAgentException("No project directory at $dir")
            return dir
        }
        defaultProjectProvider()?.takeIf { it.isDirectory }?.let { return it.canonicalFile }
        val abs = paths.firstOrNull { File(it).isAbsolute }?.let(::File)
        if (abs != null) {
            val guess = generateSequence(if (abs.isDirectory) abs else abs.parentFile) { it.parentFile }
                .firstOrNull { File(it, "settings.gradle.kts").isFile || File(it, "settings.gradle").isFile || File(it, ".git").exists() }
            if (guess != null) return guess.canonicalFile
        }
        throw PreviewAgentException("No project is open in Compose SwiftUI Studio. Open one or pass projectPath.")
    }

    fun toolResult(text: String, isError: Boolean = false): JsonObject = JsonObject().apply {
        add("content", JsonArray().apply { add(JsonObject().apply { addProperty("type", "text"); addProperty("text", text) }) })
        addProperty("isError", isError)
    }

    fun result(id: JsonElement, result: JsonObject): JsonObject = JsonObject().apply {
        addProperty("jsonrpc", "2.0")
        add("id", id)
        add("result", result)
    }

    fun error(id: JsonElement, code: Int, message: String): JsonObject = JsonObject().apply {
        addProperty("jsonrpc", "2.0")
        add("id", id)
        add("error", JsonObject().apply { addProperty("code", code); addProperty("message", message) })
    }

    /** Runs MCP over stdin/stdout (newline-delimited JSON-RPC 2.0) for CLI coding agents. */
    fun runStdio() {
        val reader = BufferedReader(InputStreamReader(System.`in`, Charsets.UTF_8))
        val writer = PrintWriter(System.out, true, Charsets.UTF_8)
        while (true) {
            val line = reader.readLine() ?: break
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val parsed = runCatching { JsonParser.parseString(trimmed) }.getOrNull()
            if (parsed == null) {
                writer.println(gson.toJson(error(JsonNull.INSTANCE, -32700, "Parse error")))
                continue
            }
            val messages = if (parsed.isJsonArray) parsed.asJsonArray.toList() else listOf(parsed)
            val responses = messages.mapNotNull { it.takeIf(JsonElement::isJsonObject)?.asJsonObject?.let(::handleJsonRpc) }
            when {
                responses.isEmpty() -> Unit
                parsed.isJsonArray -> writer.println(gson.toJson(JsonArray().apply { responses.forEach(::add) }))
                else -> writer.println(gson.toJson(responses.single()))
            }
        }
    }

    companion object {
        private val PROTOCOL_VERSIONS = listOf("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05")
        private val PROJECT_PARAM = McpTools.Param(
            "projectPath", "string", "Root of the project to target. Empty: uses the project open in Studio", "",
        )
    }
}

/** Streamable HTTP MCP server bound to loopback (`http://127.0.0.1:<port>/mcp`). */
class HttpMcpServer(private val dispatcher: McpDispatcher) : AutoCloseable {
    private var server: HttpServer? = null

    val url: String? get() = server?.let { "http://127.0.0.1:${it.address.port}$PATH" }
    val port: Int? get() = server?.address?.port

    @Synchronized
    fun applySettings(enabled: Boolean = SettingsStore.current.mcpEnabled, desiredPort: Int = SettingsStore.current.mcpPort) {
        val current = server
        if (current != null && (!enabled || current.address.port !in desiredPort until desiredPort + PORT_ATTEMPTS)) {
            stop()
        }
        if (enabled && server == null) {
            start(desiredPort)
        }
    }

    @Synchronized
    fun start(port: Int = SettingsStore.current.mcpPort): String? {
        if (server != null) return url
        for (candidate in port until port + PORT_ATTEMPTS) {
            val created = try {
                HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), candidate), 0)
            } catch (_: BindException) {
                continue
            }
            created.createContext(PATH) { exchange ->
                exchange.use {
                    try {
                        handle(it)
                    } catch (e: Throwable) {
                        DesktopLog.warn("MCP HTTP request failed", e)
                        runCatching {
                            it.reply(500, dispatcher.gson.toJson(dispatcher.error(JsonNull.INSTANCE, -32603, "${e::class.simpleName}: ${e.message}")))
                        }
                    }
                }
            }
            created.executor = Executors.newCachedThreadPool { Thread(it, "CSUI-MCP").apply { isDaemon = true } }
            created.start()
            server = created
            DesktopLog.info("Compose SwiftUI MCP server listening at $url")
            return url
        }
        DesktopLog.warn("Ports $port to ${port + PORT_ATTEMPTS - 1} are already in use")
        return null
    }

    @Synchronized
    fun stop() {
        server?.stop(0)
        server = null
    }

    override fun close() = stop()

    private fun handle(exchange: HttpExchange) {
        if (!localOrigin(exchange.requestHeaders.getFirst("Origin"))) return exchange.reply(403, "")
        when (exchange.requestMethod) {
            "GET", "DELETE" -> {
                exchange.responseHeaders.add("Allow", "POST")
                exchange.reply(405, "")
            }
            "POST" -> {
                val body = runCatching { JsonParser.parseString(exchange.requestBody.bufferedReader().readText()) }.getOrNull()
                    ?: return exchange.reply(400, dispatcher.gson.toJson(dispatcher.error(JsonNull.INSTANCE, -32700, "Parse error")))
                val messages = if (body.isJsonArray) body.asJsonArray.toList() else listOf(body)
                val responses = messages.mapNotNull { it.takeIf(JsonElement::isJsonObject)?.asJsonObject?.let(dispatcher::handleJsonRpc) }
                when {
                    responses.isEmpty() -> exchange.reply(202, "")
                    body.isJsonArray -> exchange.reply(200, dispatcher.gson.toJson(JsonArray().apply { responses.forEach(::add) }))
                    else -> exchange.reply(200, dispatcher.gson.toJson(responses.single()))
                }
            }
            else -> exchange.reply(405, "")
        }
    }

    private fun HttpExchange.reply(status: Int, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        if (bytes.isNotEmpty()) responseHeaders.add("Content-Type", "application/json")
        sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        if (bytes.isNotEmpty()) responseBody.use { it.write(bytes) }
    }

    companion object {
        const val PATH = "/mcp"
        const val DEFAULT_PORT = 64360
        private const val PORT_ATTEMPTS = 10

        internal fun localOrigin(origin: String?): Boolean {
            if (origin == null || origin == "null") return origin == null
            val host = runCatching { URI(origin).host }.getOrNull() ?: return false
            return host == "localhost" || host == "127.0.0.1" || host == "[::1]" || host == "::1"
        }
    }
}

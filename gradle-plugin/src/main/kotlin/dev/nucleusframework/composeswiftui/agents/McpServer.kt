package dev.nucleusframework.composeswiftui.agents

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.nucleusframework.composeswiftui.devices.json
import dev.nucleusframework.composeswiftui.gradle.BuildConfig
import dev.nucleusframework.composeswiftui.mac.Mac
import java.io.File
import java.io.InputStream
import java.io.PrintStream
import java.util.concurrent.Executors

/**
 * The tools of [McpTools] for a coding agent, over the [Model Context Protocol](https://modelcontextprotocol.io): JSON-RPC, a
 * message a line, on the input and output of the task the agent starts. [project] is used when a call names no other.
 */
internal class McpServer(private val project: File, private val mac: Mac?, private val output: PrintStream) : AutoCloseable {
    private val gson = GsonBuilder().disableHtmlEscaping().create()
    private val builds = mac?.let(::AppleBuilds)
    private val calls = Executors.newCachedThreadPool { Thread(it, "compose-swiftui-mcp").apply { isDaemon = true } }

    /** Answers until the agent leaves. */
    fun serve(input: InputStream) {
        input.bufferedReader().forEachLine { line ->
            if (line.isBlank()) return@forEachLine
            val message = runCatching { JsonParser.parseString(line).asJsonObject }.getOrNull()
                ?: return@forEachLine send(answer(JsonNull.INSTANCE, "error", json("code" to -32700, "message" to "Parse error")))
            // A render takes long: other messages are answered meanwhile.
            if (message["method"]?.asString == "tools/call") calls.execute { answer(message)?.let(::send) } else answer(message)?.let(::send)
        }
    }

    private fun send(message: JsonObject) = synchronized(output) { output.println(gson.toJson(message)); output.flush() }

    private fun answer(id: JsonElement, kind: String, value: JsonObject) = JsonObject().apply { addProperty("jsonrpc", "2.0"); add("id", id); add(kind, value) }

    /** The answer to [message], null for a notification. */
    fun answer(message: JsonObject): JsonObject? {
        val id = message["id"] ?: return null
        val params = message["params"] as? JsonObject ?: JsonObject()
        val result = when (message["method"]?.asString) {
            "initialize" -> json(
                "protocolVersion" to (params["protocolVersion"]?.asString?.takeIf { it in VERSIONS } ?: VERSIONS.first()),
                "capabilities" to json("tools" to json("listChanged" to false)),
                "serverInfo" to json("name" to "compose-swiftui", "title" to "Compose SwiftUI (iOS and macOS builds and previews)", "version" to BuildConfig.LIBRARY_VERSION),
                "instructions" to INSTRUCTIONS,
            )
            "ping" -> JsonObject()
            "tools/list" -> json("tools" to JsonArray().apply { McpTools.all.forEach { add(schema(it)) } })
            "tools/call" -> call(params)
            else -> return answer(id, "error", json("code" to -32601, "message" to "Method not found"))
        }
        return answer(id, "result", result)
    }

    private fun schema(tool: McpTools.Tool): JsonObject {
        val properties = JsonObject()
        for (param in tool.params + PROJECT) {
            properties.add(param.name, json("type" to param.type, "description" to param.description).apply {
                if (param.type == "array") add("items", json("type" to "string"))
                param.default?.let { add("default", gson.toJsonTree(it)) }
            })
        }
        val required = JsonArray().apply { tool.params.filter { it.default == null }.forEach { add(it.name) } }
        return json(
            "name" to tool.name, "description" to tool.description,
            "inputSchema" to json("type" to "object", "properties" to properties, "required" to required),
        )
    }

    private fun call(params: JsonObject): JsonObject {
        val name = params["name"]?.asString
        val tool = McpTools.all.firstOrNull { it.name == name } ?: return text("Unknown tool $name", true)
        @Suppress("UNCHECKED_CAST")
        val given = (params["arguments"] as? JsonObject)?.let { gson.fromJson(it, Map::class.java) as Map<String, Any?> }.orEmpty()
        val missing = tool.params.filter { it.default == null && given[it.name].let { value -> value == null || value == "" || value == emptyList<Any>() } }
        if (missing.isNotEmpty()) return text("Missing ${missing.joinToString { it.name }}", true)
        val token = (params["_meta"] as? JsonObject)?.get("progressToken")
        var step = 0
        val progress = { what: String ->
            // Also keeps the agent from giving up on a long build.
            if (token != null) send(json("jsonrpc" to "2.0", "method" to "notifications/progress", "params" to json("progressToken" to token, "progress" to ++step, "message" to what)))
        }
        return try {
            val root = root(given[PROJECT.name]?.toString().orEmpty(), tool.params.filter { it.isPath }.mapNotNull { given[it.name]?.toString() })
            text(tool.run(AgentTools(root, mac, builds, progress), McpTools.Args(tool.params.associate { it.name to (given[it.name] ?: it.default) })))
        } catch (e: AgentException) {
            text(e.message.orEmpty(), true)
        } catch (e: Exception) {
            text("${e::class.simpleName}: ${e.message}", true)
        }
    }

    private fun text(text: String, error: Boolean = false) = json("content" to JsonArray().apply { add(json("type" to "text", "text" to text)) }, "isError" to error)

    /** The project named, else [project], unless the files given are in another. */
    private fun root(named: String, paths: List<String>): File {
        if (named.isNotBlank()) return File(named).canonicalFile.takeIf(File::isDirectory) ?: throw AgentException("No project at $named")
        val file = paths.map(::File).firstOrNull(File::isAbsolute)?.canonicalFile ?: return project
        if (file.startsWith(project)) return project
        return generateSequence(file.parentFile) { it.parentFile }.firstOrNull(PreviewModule::isBuild) ?: project
    }

    override fun close() {
        calls.shutdownNow()
        builds?.close()
    }

    private companion object {
        val VERSIONS = listOf("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05")
        val PROJECT = McpTools.Param("projectPath", "string", "Folder of another project than the one this server was started in", "")
        const val INSTRUCTIONS = "You CAN compile, test and build for iOS and macOS with these tools, on a Mac and from Linux or Windows with a remote Mac: the " +
            "sources are sent there and the errors come back with the paths of this computer. Use run_apple_gradle for Gradle tasks (e.g. " +
            ":shared:compileKotlinIosSimulatorArm64) and build_xcode_project for .xcodeproj and .xcworkspace projects. Also render the @Preview " +
            "composables of Compose SwiftUI with real SwiftUI: look at the PNG, the component tree and the UI checks, edit, and render again."
    }
}

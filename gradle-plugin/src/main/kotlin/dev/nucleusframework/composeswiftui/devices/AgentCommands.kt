package dev.nucleusframework.composeswiftui.devices

import com.google.gson.JsonArray
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import dev.nucleusframework.composeswiftui.devices.Elements.center
import dev.nucleusframework.composeswiftui.devices.Elements.flag
import dev.nucleusframework.composeswiftui.devices.Elements.line
import dev.nucleusframework.composeswiftui.devices.Elements.says
import dev.nucleusframework.composeswiftui.devices.Elements.text
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * The commands of [agent-device](https://agent-device.dev), as its client sends them to a daemon on another machine
 * (`connect proxy`): open the app, read the screen, tap, type, scroll, take a screenshot.
 */
internal class AgentCommands(private val gateway: DeviceGateway) {
    private val artifacts = ConcurrentHashMap<String, ByteArray>()

    fun artifact(id: String): ByteArray? = artifacts.remove(id)

    fun answer(message: JsonObject): JsonObject {
        val params = message.getAsJsonObject("params") ?: JsonObject()
        val answer = json("jsonrpc" to "2.0").apply { add("id", message["id"] ?: JsonNull.INSTANCE) }
        return try {
            answer.add("result", json("ok" to true, "data" to run(message.text("method"), params)))
            answer
        } catch (e: Exception) {
            if (e !is DeviceException) deviceLog.warn("Device command failed", e)
            val code = (e as? DeviceException)?.code ?: "COMMAND_FAILED"
            answer.add("error", json("code" to -32000, "message" to e.message.orEmpty(), "data" to json("code" to code, "message" to (e.message ?: e.toString()), "hint" to (e as? DeviceException)?.hint)))
            answer
        }
    }

    private fun run(method: String, params: JsonObject): JsonObject = when (method) {
        "agent_device.lease.allocate" -> {
            if (params.text("platform").let { it.isNotEmpty() && it != "ios" && it != "apple" }) throw DeviceException("DEVICE_NOT_FOUND", "Only iOS devices here")
            val id = params.text("leaseId").takeIf { it.matches(Regex("[A-Za-z0-9_-]{16,128}")) } ?: UUID.randomUUID().toString().replace("-", "")
            val created = gateway.session(id) == null
            lease(gateway.open(id, params.text("device")), params).apply { addProperty("created", created) }
        }
        "agent_device.lease.heartbeat" -> lease(held(params.text("leaseId")), params)
        "agent_device.lease.release" -> gateway.session(params.text("leaseId")).let { if (it != null) gateway.end(it, "released"); json("released" to (it != null)) }
        "agent_device.command" -> command(params)
        else -> throw DeviceException("UNSUPPORTED_OPERATION", "$method isn't supported by the simulator of Compose SwiftUI")
    }

    private fun held(id: String) = gateway.session(id) ?: throw DeviceException("SESSION_NOT_FOUND", "The device was closed", "Open it again.")

    private fun lease(session: DeviceSession, params: JsonObject): JsonObject {
        val now = System.currentTimeMillis()
        session.expires = maxOf(session.expires.takeIf { it != Long.MAX_VALUE } ?: 0, now + maxOf(DeviceGateway.LEASE, params["ttlMs"]?.asLong ?: 0))
        return json("lease" to json(
            "leaseId" to session.id, "tenantId" to params.text("tenantId"), "runId" to params.text("runId"), "clientId" to params.text("clientId"),
            "backend" to "ios-instance", "leaseProvider" to params.text("leaseProvider").ifEmpty { "proxy" },
            "createdAt" to now, "heartbeatAt" to now, "expiresAt" to session.expires, "deviceKey" to "ios:mobile:${session.id}",
            "device" to json("model" to session.model, "osVersion" to gateway.catalog().version, "physical" to false),
        ))
    }

    private fun command(params: JsonObject): JsonObject {
        val meta = params.getAsJsonObject("meta") ?: JsonObject()
        val flags = params.getAsJsonObject("flags") ?: JsonObject()
        val name = params.text("command")
        if (name == "devices") return json("devices" to JsonArray().apply {
            gateway.catalog().devices.forEach { add(json("platform" to "ios", "id" to it, "name" to it, "kind" to "simulator", "target" to "mobile", "booted" to false)) }
        })
        val id = meta.text("leaseId").ifEmpty { flags.text("leaseId") }
        val session = held(id)
        session.expires = maxOf(session.expires, System.currentTimeMillis() + DeviceGateway.LEASE)
        val words = params.getAsJsonArray("positionals")?.map { it.asString }.orEmpty()
        return Command(session, words, flags, params.getAsJsonObject("input") ?: JsonObject(), meta).run(name)
    }

    private inner class Command(val session: DeviceSession, val words: List<String>, val flags: JsonObject, val input: JsonObject, val meta: JsonObject) {
        fun run(name: String): JsonObject = when (name) {
            "open" -> open()
            "close" -> {
                gateway.end(session, "closed")
                json("session" to meta.text("session"), "endedLeases" to JsonArray().apply { add(json("leaseId" to session.id, "outcome" to "released")) })
            }
            "snapshot" -> snapshot()
            "press", "click", "tap" -> acting { target(words).let { (x, y, node) -> tap(x, y); said("Tapped", x, y, node) } }
            "longpress" -> acting {
                val time = words.lastOrNull()?.takeIf { words.size > 1 && it.toIntOrNull() != null && words.size != 2 || words.firstOrNull()?.startsWith("@") == true && words.size == 2 }?.toLongOrNull() ?: 800
                target(words).let { (x, y, node) -> hold(x, y, time); said("Pressed", x, y, node) }
            }
            "fill" -> acting {
                val (x, y, node) = target(words.dropLast(1))
                tap(x, y)
                Thread.sleep(400)
                replace(node, words.last())
                said("Filled", x, y, node)
            }
            "type" -> acting { type(words.joinToString(" ")); json("text" to words.joinToString(" "), "message" to "Typed ${words.joinToString(" ").length} chars") }
            "scroll" -> acting { scroll(words.firstOrNull() ?: "down", words.getOrNull(1)?.toDoubleOrNull()) }
            "swipe" -> acting {
                val from = input.getAsJsonObject("from")
                val to = input.getAsJsonObject("to")
                if (from == null || to == null) throw DeviceException("INVALID_ARGS", "swipe needs two points: swipe x1 y1 x2 y2")
                drag(from["x"].asDouble, from["y"].asDouble, to["x"].asDouble, to["y"].asDouble, input["durationMs"]?.asLong ?: 300)
                json("message" to "Swiped")
            }
            "back" -> acting { back() }
            "home" -> { session.awaitApp(WAIT); session.send("button", "name" to "home"); json("message" to "Home") }
            "wait" -> waitFor()
            "find" -> find()
            "is" -> check()
            "get" -> read()
            "screenshot" -> {
                val id = UUID.randomUUID().toString()
                if (artifacts.size > 20) artifacts.clear()
                artifacts[id] = session.screenshot()
                val path = words.firstOrNull() ?: "screenshot.png"
                json("path" to path, "artifacts" to JsonArray().apply {
                    add(json("field" to "path", "artifactId" to id, "fileName" to path.substringAfterLast('/'), "localPath" to meta.getAsJsonObject("clientArtifactPaths")?.text("path")))
                })
            }
            "appstate" -> session.tree().let {
                json("platform" to "ios", "appName" to it.text("app"), "appBundleId" to it.text("bundle"), "state" to if (it.flag("active")) "foreground" else "background", "source" to "session")
            }
            "apps" -> session.tree().let { t -> json("apps" to JsonArray().apply { add("${t.text("app")} (${t.text("bundle")})") }) }
            "settings" -> settings()
            "orientation" -> { session.awaitApp(WAIT); session.command("rotate " + if (words.firstOrNull().orEmpty().startsWith("landscape")) "landscape" else "portrait"); json("orientation" to words.firstOrNull()) }
            "keyboard" -> acting { if (words.firstOrNull() in setOf("enter", "return")) type("\n") else throw unsupported("keyboard ${words.joinToString(" ")}"); json("message" to "Return") }
            "logs" -> throw DeviceException("UNSUPPORTED_OPERATION", "The last lines of the build and of the app:\n" + session.output().takeLast(60).joinToString("\n"))
            else -> throw unsupported(name)
        }

        private fun unsupported(what: String) = DeviceException(
            "UNSUPPORTED_OPERATION", "`$what` isn't supported by the simulator of Compose SwiftUI",
            "It has: open, close, snapshot, press, longpress, fill, type, scroll, swipe, back, home, wait, find, is, get, screenshot, appstate, settings appearance, orientation.",
        )

        /** Without a name, or with that of an app: the app of the project. With an address: the app opens it. */
        private fun open(): JsonObject {
            val url = words.firstOrNull { Regex("^[A-Za-z][A-Za-z0-9+.-]*:.+").matches(it) }
            val first = session.project == null && session.output().isEmpty()
            when {
                first || flags.flag("relaunch") || session.state == DeviceSession.State.ENDED -> gateway.launch(session, meta.text("cwd"))
                url == null -> session.command("back") // from the home screen
            }
            // Who watches sees the build on the screen. Who names the app wants to use it.
            if (words.isNotEmpty()) session.awaitApp(OPEN)
            if (url != null) session.command("open $url")
            return json("session" to meta.text("session"), "platform" to "ios", "device" to session.model, "id" to session.id, "appName" to session.project?.name)
        }

        private fun look(): List<JsonObject> = Elements.of(session.tree()).also { session.elements = it }

        private fun snapshot(): JsonObject {
            val tree = session.tree()
            val all = Elements.of(tree).also { session.elements = it }
            val only = flags.flag("snapshotInteractiveOnly")
            val scope = flags.text("snapshotScope")
            var shown = if (only) all.filter { it.says().isNotEmpty() || it.text("type") !in setOf("Other", "Toolbar") } else all
            if (scope.isNotEmpty()) {
                val roots = Elements.find(all, null, scope).map { it["index"].asInt }.toSet()
                val inside = HashSet(roots)
                all.forEach { if (it["parentIndex"]?.asInt in inside) inside += it["index"].asInt }
                shown = all.filter { it["index"].asInt in inside }
            }
            return json(
                "nodes" to JsonArray().apply { shown.forEach(::add) }, "truncated" to false,
                "appName" to tree.text("app"), "appBundleId" to tree.text("bundle"),
            )
        }

        /** Where to put the finger: `@e3`, `120 300`, or a selector. */
        private fun target(words: List<String>): Triple<Double, Double, JsonObject?> {
            val first = words.firstOrNull() ?: throw DeviceException("INVALID_ARGS", "Which element? Give a @ref, a selector or a point")
            if (words.size >= 2 && first.toDoubleOrNull() != null && words[1].toDoubleOrNull() != null) return Triple(first.toDouble(), words[1].toDouble(), null)
            val node = if (first.startsWith("@")) known(first) else single(Elements.select(look().drop(1), first), first)
            return node.center().let { (x, y) -> Triple(x, y, node) }
        }

        private fun known(ref: String): JsonObject {
            val name = ref.removePrefix("@").substringBefore('~')
            return session.elements.firstOrNull { it.text("ref") == name }
                ?: throw DeviceException("COMMAND_FAILED", "$ref isn't in the last snapshot", "Run `snapshot -i` for the current refs.")
        }

        /** The element as it is now, or null when it has left. Its reference stays that of the last snapshot, like the others. */
        private fun now(ref: String): JsonObject? {
            val before = known(ref)
            return Elements.again(before, Elements.of(session.tree()))?.apply { addProperty("ref", before.text("ref")) }
        }

        private fun single(found: List<JsonObject>, what: String): JsonObject {
            if (found.isEmpty()) throw DeviceException("ELEMENT_NOT_FOUND", "Nothing on the screen matches $what", "Run `snapshot -i` to see the screen.")
            if (flags.flag("findFirst")) return found.first()
            if (flags.flag("findLast")) return found.last()
            // A field and its text can both match: the one that does something counts.
            val active = found.filter { it.text("type") !in setOf("StaticText", "Image", "Other") }
            return found.singleOrNull() ?: active.singleOrNull()
                ?: throw DeviceException("AMBIGUOUS_MATCH", "${found.size} elements match $what:\n" + found.take(8).joinToString("\n") { "@${it.text("ref")} ${it.line()}" }, "Use one of these refs.")
        }

        private fun said(what: String, x: Double, y: Double, node: JsonObject?) = json(
            "x" to Math.round(x), "y" to Math.round(y), "ref" to node?.text("ref"), "refLabel" to node?.says(),
            "message" to "$what ${node?.let { "@${it.text("ref")} " }.orEmpty()}(${Math.round(x)}, ${Math.round(y)})",
        )

        /** Acts on the app once it is there. With `--settle`, waits for the screen to be still, and tells what changed. */
        private fun acting(act: () -> JsonObject): JsonObject {
            session.awaitApp(WAIT)
            if (!flags.flag("settle")) return act()
            val before = Elements.of(session.tree())
            val result = act()
            val started = System.currentTimeMillis()
            val limit = flags["timeoutMs"]?.asLong ?: 10_000
            var last = emptyList<JsonObject>()
            var still = 0
            var looks = 0
            while (still < 2 && System.currentTimeMillis() - started < limit) {
                Thread.sleep(200)
                val now = look()
                looks++
                still = if (now == last) still + 1 else 0
                last = now
            }
            result.add("settle", json(
                "settled" to (still >= 2), "waitedMs" to System.currentTimeMillis() - started, "captures" to looks, "quietMs" to 400, "timeoutMs" to limit,
                "diff" to Elements.difference(before, last).takeIf { still >= 2 },
            ))
            return result
        }

        private fun tap(x: Double, y: Double) = hold(x, y, 60)

        private fun hold(x: Double, y: Double, time: Long) {
            session.send("down", "x" to x, "y" to y)
            Thread.sleep(time)
            session.send("up", "x" to x, "y" to y)
        }

        private fun drag(x1: Double, y1: Double, x2: Double, y2: Double, time: Long) {
            val steps = (time / 16).toInt().coerceIn(4, 300)
            session.send("down", "x" to x1, "y" to y1)
            for (i in 1..steps) { Thread.sleep(16); session.send("move", "x" to x1 + (x2 - x1) * i / steps, "y" to y1 + (y2 - y1) * i / steps) }
            session.send("up", "x" to x2, "y" to y2)
        }

        private fun type(text: String) = session.send("text", "s" to text)

        /** Puts [text] in the field that was tapped, in place of what it has. */
        private fun replace(field: JsonObject?, text: String) {
            val old = look().firstOrNull { it.flag("focused") } ?: field
            val length = old?.text("value").orEmpty().takeIf { it != old?.text("placeholder") }.orEmpty().length
            repeat(length) { session.send("backspace") }
            type(text)
        }

        private fun scroll(direction: String, amount: Double?): JsonObject {
            val screen = session.screen
            val (w, h) = screen.width to screen.height
            // By default most of what is seen; a number up to 1 is a part of the screen, another one points.
            val part = amount?.let { if (it <= 1) it else it / if (direction in setOf("up", "down")) h else w } ?: 0.5
            val far = part.coerceIn(0.05, 0.7) / 2
            when (direction) {
                "down" -> drag(w / 2, h * (0.5 + far), w / 2, h * (0.5 - far), 350)
                "up" -> drag(w / 2, h * (0.5 - far), w / 2, h * (0.5 + far), 350)
                "right" -> drag(w * (0.5 + far), h / 2, w * (0.5 - far), h / 2, 350)
                "left" -> drag(w * (0.5 - far), h / 2, w * (0.5 + far), h / 2, 350)
                "top", "bottom" -> repeat(12) { drag(w / 2, h * if (direction == "top") 0.25 else 0.75, w / 2, h * if (direction == "top") 0.75 else 0.25, 120) }
                else -> throw DeviceException("INVALID_ARGS", "scroll up, down, left, right, top or bottom")
            }
            return json("direction" to direction, "message" to "Scrolled $direction")
        }

        private fun back(): JsonObject {
            val button = look().firstOrNull { it.text("identifier") == "BackButton" }
            if (button != null) button.center().let { (x, y) -> tap(x, y) }
            else session.screen.let { drag(1.0, it.height / 2, it.width * 0.8, it.height / 2, 250) }
            return json("message" to "Back")
        }

        private fun until(limit: Long, met: (List<JsonObject>) -> Boolean): Long? {
            val started = System.currentTimeMillis()
            while (true) {
                if (met(look())) return System.currentTimeMillis() - started
                if (System.currentTimeMillis() - started > limit) return null
                Thread.sleep(250)
            }
        }

        private fun waitFor(): JsonObject {
            session.awaitApp(WAIT)
            words.singleOrNull()?.toLongOrNull()?.let { Thread.sleep(it.coerceIn(0, 60_000)); return json("waitedMs" to it) }
            val limit = words.last().toLongOrNull()?.takeIf { words.size > 1 }
            val rest = if (limit != null) words.dropLast(1) else words
            val what = (if (rest.first() == "text" && rest.size > 1) rest.drop(1) else rest).joinToString(" ")
            if (what == "stable") {
                var last = emptyList<JsonObject>()
                val time = until(limit ?: 10_000) { now -> (now == last).also { last = now } }
                return json("waitedMs" to (time ?: throw DeviceException("COMMAND_FAILED", "The screen didn't become still")))
            }
            val time = until(limit ?: 10_000) { now ->
                if (what.startsWith("@")) now.any { it.text("ref") == what.drop(1) }
                else Elements.select(now, what).isNotEmpty() || rest.first() == "text" && now.any { it.says().contains(what, ignoreCase = true) }
            } ?: throw DeviceException("COMMAND_FAILED", "$what didn't appear")
            return json("text" to what, "waitedMs" to time)
        }

        private fun find(): JsonObject {
            val located = words.size > 1 && words[0] in setOf("text", "label", "value", "role", "id")
            val query = words.getOrNull(if (located) 1 else 0) ?: throw DeviceException("INVALID_ARGS", "find what?")
            val action = words.drop(if (located) 2 else 1)
            session.awaitApp(WAIT)
            fun found() = Elements.find(look(), words[0].takeIf { located && it != "text" }, query)
            val verb = action.firstOrNull() ?: "click"
            return when (verb) {
                "list" -> json("matches" to JsonArray().apply { found().forEach(::add) })
                "exists" -> if (found().isNotEmpty()) json("found" to true) else single(emptyList(), query)
                "wait" -> json("found" to true, "waitedMs" to (until(action.getOrNull(1)?.toLongOrNull() ?: 10_000) {
                    Elements.find(it, words[0].takeIf { located && it != "text" }, query).isNotEmpty()
                } ?: throw DeviceException("COMMAND_FAILED", "$query didn't appear")))
                "click", "press", "tap", "focus" -> acting { single(found(), query).let { n -> n.center().let { (x, y) -> tap(x, y); said("Tapped", x, y, n) } } }
                "fill", "type" -> acting {
                    val node = single(found(), query)
                    val (x, y) = node.center()
                    tap(x, y)
                    Thread.sleep(400)
                    action.drop(1).joinToString(" ").let { if (verb == "fill") replace(node, it) else type(it) }
                    said("Filled", x, y, node)
                }
                "get" -> single(found(), query).let { json("ref" to "@${it.text("ref")}", "text" to it.says(), "node" to it) }
                else -> throw DeviceException("INVALID_ARGS", "find … $verb isn't known", "click, list, focus, fill, type, exists, wait, get text, get attrs")
            }
        }

        private fun check(): JsonObject {
            val predicate = words.firstOrNull().orEmpty()
            val rest = words.drop(1)
            val selector = if (predicate == "text") rest.dropLast(1).joinToString(" ") else rest.joinToString(" ")
            val found = if (selector.startsWith("@")) listOfNotNull(now(selector)) else Elements.select(look(), selector)
            val pass = when (predicate) {
                "visible", "exists" -> found.isNotEmpty()
                "hidden" -> found.isEmpty()
                "text" -> found.any { it.says() == rest.last() }
                "editable", "selected", "checked", "focused", "enabled" -> found.any { it.flag(predicate) }
                else -> throw DeviceException("INVALID_ARGS", "is $predicate isn't known", "visible, hidden, exists, editable, selected, checked, focused, enabled, text")
            }
            if (!pass) throw DeviceException("COMMAND_FAILED", "is $predicate failed for $selector: " + (found.firstOrNull()?.line() ?: "nothing matches"))
            return json("predicate" to predicate, "pass" to true, "selector" to selector)
        }

        private fun read(): JsonObject {
            val what = words.drop(1).joinToString(" ")
            val node = if (what.startsWith("@")) now(what) ?: throw DeviceException("ELEMENT_NOT_FOUND", "$what isn't on the screen any more", "Run `snapshot -i` to see the screen.") else single(Elements.select(look(), what), what)
            return if (words.firstOrNull() == "attrs") json("ref" to "@${node.text("ref")}", "node" to node) else json("ref" to "@${node.text("ref")}", "text" to node.says())
        }

        private fun settings(): JsonObject {
            session.awaitApp(WAIT)
            val (setting, value) = words.firstOrNull().orEmpty() to words.getOrNull(1).orEmpty()
            if (setting != "appearance") throw unsupported("settings $setting")
            val dark = if (value == "toggle") !session.screen.dark else value == "dark"
            session.command("style " + if (dark) "dark" else "light")
            return json("setting" to setting, "state" to if (dark) "dark" else "light", "message" to "Appearance: ${if (dark) "dark" else "light"}")
        }
    }

    private companion object {
        /** Seconds a command waits for an app that is being built. */
        const val WAIT = 60L
        const val OPEN = 80L
    }
}

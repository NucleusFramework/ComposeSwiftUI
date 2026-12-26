package dev.nucleusframework.composeswiftui.devices

import com.google.gson.JsonObject

/** The elements of a screen, as agent-device names and finds them. */
internal object Elements {
    /** Numbers the elements of [tree]: `e1` is the first one. */
    fun of(tree: JsonObject): List<JsonObject> = tree.getAsJsonArray("nodes").map { it.asJsonObject }.onEachIndexed { i, node ->
        node.addProperty("ref", "e${i + 1}")
        node.addProperty("kind", role(node.text("type")))
        tree["app"]?.let { node.add("appName", it) }
        tree["bundle"]?.let { node.add("bundleId", it) }
    }

    fun role(type: String): String = when (type) {
        "StaticText" -> "text"
        "Other" -> "element"
        else -> type.replace(Regex("(?<=[a-z])(?=[A-Z])"), "-").lowercase()
    }

    fun JsonObject.text(key: String): String = get(key)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()

    fun JsonObject.flag(key: String): Boolean = get(key)?.takeIf { it.isJsonPrimitive }?.asString == "true"

    /** What the element says: its label, else its value, else its identifier. */
    fun JsonObject.says(): String = text("label").ifEmpty { text("value").ifEmpty { text("identifier") } }

    fun JsonObject.center(): Pair<Double, Double> = getAsJsonObject("rect").let {
        it["x"].asDouble + it["width"].asDouble / 2 to it["y"].asDouble + it["height"].asDouble / 2
    }

    /** One line about an element, without its reference. */
    fun JsonObject.line(): String = buildString {
        append('[').append(role(text("type"))).append(']')
        val says = says()
        if (says.isNotEmpty()) append(" \"").append(says).append('"')
        if (text("label").isNotEmpty() && text("value").isNotEmpty()) append(" value=\"").append(text("value")).append('"')
        for (state in listOf("selected", "checked", "focused")) if (flag(state)) append(" [").append(state).append(']')
        if (has("enabled") && !flag("enabled")) append(" [disabled]")
    }

    private val TERM = Regex("""\s*(\w+)(?:=("(?:[^"\\]|\\.)*"|'[^']*'|\S+))?""")
    private val TEXTS = setOf("id", "label", "value", "text", "role", "appname", "windowtitle")
    private val FLAGS = setOf("visible", "hidden", "editable", "selected", "checked", "focused", "enabled", "hittable")

    /**
     * The elements a selector is about: `role=button label="Save" || id=save`, or the plain text of an element. The first
     * alternative that finds something counts.
     */
    fun select(all: List<JsonObject>, selector: String): List<JsonObject> {
        for (alternative in alternatives(selector)) {
            val terms = terms(alternative.trim()) ?: listOf("text" to alternative.trim().trim('"'))
            val found = all.filter { node -> terms.all { (key, value) -> matches(node, key, value) } }
            if (found.isNotEmpty()) return found
        }
        return emptyList()
    }

    /** Splits at `||`, except in a quoted value. */
    private fun alternatives(selector: String): List<String> {
        val found = ArrayList<String>()
        var from = 0
        var at = 0
        while (at < selector.length) {
            val quoted = if (selector[at] in "\"'" && (at == 0 || selector[at - 1] == '=' || selector.substring(from, at).isBlank())) QUOTED.matchAt(selector, at) else null
            when {
                quoted != null -> at = quoted.range.last + 1
                selector.startsWith("||", at) -> { found += selector.substring(from, at); at += 2; from = at }
                else -> at++
            }
        }
        return found + selector.substring(from)
    }

    private val QUOTED = Regex(""""(?:[^"\\]|\\.)*"|'[^']*'""")

    /**
     * [node], of an earlier screen, among the elements of this one: the one with its identifier, else its label, else its
     * place; the nearest when there are several. Null when it has left.
     */
    fun again(node: JsonObject, all: List<JsonObject>): JsonObject? {
        fun JsonObject.corner() = getAsJsonObject("rect").let { it["x"].asDouble to it["y"].asDouble }
        val (x, y) = node.corner()
        fun distance(other: JsonObject) = other.corner().let { (a, b) -> Math.hypot(a - x, b - y) }
        val alike = all.filter { it.text("type") == node.text("type") }
        val key = listOf("identifier", "label").firstOrNull { node.text(it).isNotEmpty() }
        val named = if (key == null) emptyList() else alike.filter { it.text(key) == node.text(key) }
        return named.minByOrNull(::distance) ?: if (key == "identifier") null else alike.filter { it.text("identifier").isEmpty() && distance(it) < 2 }.minByOrNull(::distance)
    }

    private fun terms(text: String): List<Pair<String, String>>? {
        val found = ArrayList<Pair<String, String>>()
        var at = 0
        while (at < text.length) {
            val term = TERM.matchAt(text, at) ?: return null
            val key = term.groupValues[1].lowercase()
            val value = term.groupValues[2]
            if (value.isEmpty() && key !in FLAGS || key !in FLAGS && key !in TEXTS) return null
            found += key to when {
                value.isEmpty() -> "true"
                value.length > 1 && value.first() == value.last() && value.first() in "\"'" -> value.drop(1).dropLast(1).replace(Regex("""\\(.)"""), "$1")
                else -> value
            }
            at = term.range.last + 1
            if (text.substring(at).isBlank()) break
        }
        return found.takeIf { it.isNotEmpty() }
    }

    private fun same(a: String, b: String) = a.trim().replace(Regex("\\s+"), " ").equals(b.trim().replace(Regex("\\s+"), " "), ignoreCase = true)

    private fun matches(node: JsonObject, key: String, value: String): Boolean = when (key) {
        "id" -> same(node.text("identifier"), value)
        "label" -> same(node.text("label"), value)
        "value" -> same(node.text("value"), value)
        "text" -> same(node.says(), value)
        "role" -> same(role(node.text("type")), value) || same(node.text("type"), value)
        "appname" -> same(node.text("appName"), value)
        "windowtitle" -> false
        // Only what is on the screen is listed.
        "visible" -> value != "false"
        "hidden" -> value == "false"
        else -> node.flag(key) == (value != "false")
    }

    /** `find`: the elements whose [locator] has [query] in it; those that are exactly it first. */
    fun find(all: List<JsonObject>, locator: String?, query: String): List<JsonObject> {
        fun fields(node: JsonObject) = when (locator) {
            "label" -> listOf(node.text("label"))
            "value" -> listOf(node.text("value"))
            "id" -> listOf(node.text("identifier"))
            "role" -> listOf(role(node.text("type")))
            else -> listOf(node.text("label"), node.text("value"), node.text("identifier"))
        }
        val nodes = all.drop(1)
        if (locator == null && Regex("^\\w+=").containsMatchIn(query)) return select(nodes, query)
        return nodes.filter { n -> fields(n).any { same(it, query) } }
            .ifEmpty { nodes.filter { n -> locator != "role" && fields(n).any { it.contains(query.trim(), ignoreCase = true) } } }
    }

    /** What changed between two screens, as the lines that came and those that left. */
    fun difference(before: List<JsonObject>, after: List<JsonObject>): JsonObject {
        fun JsonObject.key() = line()
        val old = before.groupingBy { it.key() }.eachCount().toMutableMap()
        val lines = com.google.gson.JsonArray()
        var same = 0
        val added = after.filter { node -> val n = old[node.key()] ?: 0; if (n > 0) { old[node.key()] = n - 1; same++; false } else true }
        var removed = 0
        for ((text, count) in old) repeat(count) { removed++; if (removed <= 60) lines.add(json("kind" to "removed", "text" to text)) }
        added.take(120).forEach { lines.add(json("kind" to "added", "text" to it.line(), "ref" to it.text("ref"))) }
        return json("summary" to json("additions" to added.size, "removals" to removed, "unchanged" to same), "lines" to lines)
            .apply { if (added.size > 120 || removed > 60) addProperty("truncated", true) }
    }
}

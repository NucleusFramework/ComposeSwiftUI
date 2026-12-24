package dev.nucleusframework.composeswiftui.desktop.core

import java.io.File

/** A top-level Kotlin function discovered in a source file without needing IntelliJ PSI. */
data class ScannedFunction(
    val packageName: String,
    val name: String,
    val fqName: String,
    val line: Int,
    val isPreview: Boolean,
    val isComposable: Boolean,
    val hasRequiredParameters: Boolean,
    val annotations: List<String>,
)

/**
 * Pure-Kotlin source scanner for Compose SwiftUI previews, package/imports, and top-level functions.
 * Matches the Gradle plugin's `@Preview` rules without requiring IntelliJ or the Kotlin compiler.
 */
object SourceScanner {
    private val packageRegex = Regex("""^\s*package\s+([\w.`]+)""", RegexOption.MULTILINE)
    private val importRegex = Regex("""^\s*import\s+[^\r\n]+""", RegexOption.MULTILINE)
    private val annotationRegex = Regex("""@([A-Za-z_]\w*)(?:\s*\((?:[^()]|\([^()]*\))*\))?""")
    private val funHeaderRegex = Regex("""^((?:(?:public|internal|protected|private|expect|actual|suspend|abstract|override|inline|infix|operator|tailrec|external)\s+)*)fun\s+(?:<[^>]+>\s*)?(?:[\w.<>?*,\s]+\.)?(`[^`]+`|[A-Za-z_]\w*)\s*\(([^)]*)\)""")
    private val previewAnnotationNames = setOf(
        "Preview",
        "PreviewLightDark",
        "PreviewDynamicTypeSizes",
        "PreviewScreenSizes",
        "PreviewLayoutDirections",
    )

    fun packageName(text: String): String =
        packageRegex.find(text)?.groupValues?.get(1)?.trim()?.replace("`", "").orEmpty()

    fun imports(text: String): List<String> =
        importRegex.findAll(text).map { it.value.trim() }.toList()

    /** Returns all top-level functions in [text] with their annotations and preview status. */
    fun functions(text: String, customMultipreviews: Set<String> = emptySet()): List<ScannedFunction> {
        val pkg = packageName(text)
        val lines = text.lines()
        val result = ArrayList<ScannedFunction>()
        val pendingAnnotations = ArrayList<String>()
        val previewNames = previewAnnotationNames + customMultipreviews

        var braceDepth = 0
        var inBlockComment = false
        var lineIndex = 0
        while (lineIndex < lines.size) {
            val raw = lines[lineIndex]
            val trimmed = raw.trim()

            // Track block comments crudely so commented-out annotations/functions are ignored.
            if (inBlockComment) {
                if ("*/" in trimmed) inBlockComment = false
                lineIndex++
                continue
            }
            if (trimmed.startsWith("/*")) {
                if ("*/" !in trimmed) inBlockComment = true
                lineIndex++
                continue
            }
            if (trimmed.startsWith("//") || trimmed.isEmpty()) {
                lineIndex++
                continue
            }

            if (braceDepth == 0 && raw.startsWith("@")) {
                var combined = raw
                var openParens = countChar(combined, '(') - countChar(combined, ')')
                while (openParens > 0 && lineIndex + 1 < lines.size) {
                    lineIndex++
                    combined += "\n" + lines[lineIndex]
                    openParens = countChar(combined, '(') - countChar(combined, ')')
                }
                annotationRegex.findAll(combined).forEach { pendingAnnotations += it.groupValues[1] }
                val remainder = annotationRegex.replace(combined, "").trim()
                if (remainder.isNotEmpty() && remainder.contains("fun ")) {
                    parseFunction(remainder, lineIndex + 1, pkg, pendingAnnotations, previewNames)?.let(result::add)
                    pendingAnnotations.clear()
                }
            } else if (braceDepth == 0 && funHeaderRegex.containsMatchIn(raw)) {
                var header = raw
                var openParens = countChar(header, '(') - countChar(header, ')')
                val startLine = lineIndex + 1
                while (openParens > 0 && lineIndex + 1 < lines.size) {
                    lineIndex++
                    header += " " + lines[lineIndex].trim()
                    openParens = countChar(header, '(') - countChar(header, ')')
                }
                parseFunction(header, startLine, pkg, pendingAnnotations, previewNames)?.let(result::add)
                pendingAnnotations.clear()
            } else if (braceDepth == 0) {
                pendingAnnotations.clear()
            }

            braceDepth = (braceDepth + braceDelta(raw)).coerceAtLeast(0)
            lineIndex++
        }
        return result
    }

    /** Returns top-level `@Preview @Composable` functions declared in [file]. */
    fun previews(file: File, customMultipreviews: Set<String> = emptySet()): List<ScannedFunction> =
        if (file.isFile) functions(file.readText(), customMultipreviews).filter { it.isPreview } else emptyList()

    /** Finds all `.kt` files under [projectRoot] that appear to declare a preview annotation. */
    fun findPreviewFiles(projectRoot: File): List<File> {
        if (!projectRoot.isDirectory) return emptyList()
        val ignored = setOf("build", ".gradle", ".git", ".idea", ".kotlin", "node_modules", "DerivedData", "Pods", ".swiftpm")
        return projectRoot.walkTopDown()
            .onEnter { it.name !in ignored }
            .filter { it.isFile && it.extension == "kt" }
            .filter { file ->
                runCatching {
                    val content = file.readText()
                    "@Preview" in content || previewAnnotationNames.any { "@$it" in content }
                }.getOrDefault(false)
            }
            .sortedBy { it.path }
            .toList()
    }

    /** Returns the name of the top-level function containing [offset] (0-based char offset) in [text], if any. */
    fun functionAtOffset(text: String, offset: Int): String? {
        val prefix = text.substring(0, offset.coerceIn(0, text.length))
        val matches = Regex("""^fun\s+(?:<[^>]+>\s*)?(?:[\w.<>?*,\s]+\.)?(`[^`]+`|[A-Za-z_]\w*)\s*\(""", RegexOption.MULTILINE)
            .findAll(prefix)
        return matches.lastOrNull()?.groupValues?.get(1)?.removeSurrounding("`")
    }

    /** Discovers custom multipreview annotations declared anywhere in [text] (annotations annotated with `@Preview`). */
    fun multipreviews(text: String): Set<String> {
        val regex = Regex("""@Preview\b[\s\S]{0,400}?\bannotation\s+class\s+([A-Za-z_]\w*)""")
        return regex.findAll(text).map { it.groupValues[1] }.toSet()
    }

    private fun parseFunction(
        line: String,
        lineNumber: Int,
        pkg: String,
        annotations: List<String>,
        previewNames: Set<String>,
    ): ScannedFunction? {
        val match = funHeaderRegex.find(line) ?: return null
        val modifiers = match.groupValues[1].split(Regex("""\s+""")).filter { it.isNotEmpty() }.toSet()
        val rawName = match.groupValues[2]
        val name = rawName.removeSurrounding("`")
        val params = match.groupValues[3].trim()
        val fqName = if (pkg.isEmpty()) name else "$pkg.$name"
        val isComposable = "Composable" in annotations
        val disallowed = modifiers.any { it in setOf("private", "expect", "suspend", "abstract", "override") }
        val hasPreviewAnnotation = annotations.any { it in previewNames }
        val paramCount = if (params.isEmpty()) 0 else splitTopLevelCommas(params).size
        val hasPreviewParam = "@PreviewParameter" in params
        val isPreview = isComposable && hasPreviewAnnotation && !disallowed && (paramCount == 0 || (paramCount == 1 && hasPreviewParam))
        val hasRequiredParameters = params.isNotEmpty() && splitTopLevelCommas(params).any { '=' !in it }
        return ScannedFunction(
            packageName = pkg,
            name = name,
            fqName = fqName,
            line = lineNumber,
            isPreview = isPreview,
            isComposable = isComposable,
            hasRequiredParameters = hasRequiredParameters,
            annotations = annotations.toList(),
        )
    }

    private fun splitTopLevelCommas(text: String): List<String> {
        val parts = ArrayList<String>()
        var depth = 0
        var start = 0
        for (i in text.indices) {
            when (text[i]) {
                '(', '<', '[' -> depth++
                ')', '>', ']' -> depth = (depth - 1).coerceAtLeast(0)
                ',' -> if (depth == 0) {
                    parts += text.substring(start, i).trim()
                    start = i + 1
                }
            }
        }
        val tail = text.substring(start).trim()
        if (tail.isNotEmpty()) parts += tail
        return parts
    }

    private fun countChar(text: String, ch: Char): Int = text.count { it == ch }

    private fun braceDelta(line: String): Int {
        var delta = 0
        var inString = false
        var escape = false
        for (i in line.indices) {
            val c = line[i]
            if (escape) {
                escape = false
                continue
            }
            if (c == '\\' && inString) {
                escape = true
                continue
            }
            if (c == '"') {
                inString = !inString
                continue
            }
            if (inString) continue
            if (c == '/' && i + 1 < line.length && line[i + 1] == '/') break
            if (c == '{') delta++
            else if (c == '}') delta--
        }
        return delta
    }
}

/**
 * Pure-Kotlin live-literal differ (strings, numbers, booleans) — zero IntelliJ dependency.
 * Returns null if any non-literal token changed (meaning a Gradle build is required).
 */
object LiteralDiff {
    private enum class TokenKind { STRING, NUMBER, BOOLEAN, OTHER }
    private data class Token(val kind: TokenKind, val start: Int, val text: String)

    fun edits(fileName: String, compiled: String, current: String, functionAt: (Int) -> String?): List<LiteralEdit>? {
        val before = tokenize(compiled) ?: return null
        val after = tokenize(current) ?: return null
        if (before.size != after.size) return null
        val edits = ArrayList<LiteralEdit>()
        for (i in before.indices) {
            val old = before[i]
            val new = after[i]
            if (old.kind != new.kind) return null
            if (old.text == new.text) continue
            val kind = when (old.kind) {
                TokenKind.STRING -> "string"
                TokenKind.NUMBER -> "number"
                TokenKind.BOOLEAN -> "boolean"
                TokenKind.OTHER -> return null
            }
            val oldVal = normalizeValue(kind, old.text) ?: return null
            val newVal = normalizeValue(kind, new.text) ?: return null
            edits += LiteralEdit(fileName, old.start, functionAt(new.start), kind, oldVal, newVal)
        }
        return edits
    }

    private fun tokenize(text: String): List<Token>? {
        val tokens = ArrayList<Token>()
        var i = 0
        val n = text.length
        while (i < n) {
            val c = text[i]
            when {
                c.isWhitespace() -> i++
                c == '/' && i + 1 < n && text[i + 1] == '/' -> {
                    while (i < n && text[i] != '\n') i++
                }
                c == '/' && i + 1 < n && text[i + 1] == '*' -> {
                    i += 2
                    var depth = 1
                    while (i + 1 < n && depth > 0) {
                        if (text[i] == '/' && text[i + 1] == '*') { depth++; i += 2 }
                        else if (text[i] == '*' && text[i + 1] == '/') { depth--; i += 2 }
                        else i++
                    }
                    if (depth > 0) return null
                }
                c == '"' -> {
                    // Triple-quoted strings aren't patched live.
                    if (i + 2 < n && text[i + 1] == '"' && text[i + 2] == '"') return null
                    tokens += Token(TokenKind.OTHER, i, "\"")
                    i++
                    val partStart = i
                    while (i < n && text[i] != '"') {
                        if (text[i] == '\\' && i + 1 < n) {
                            i += 2
                        } else if (text[i] == '$') {
                            // Interpolated strings fall back to rebuild if structure changes; keep tokens exact.
                            if (i > partStart) tokens += Token(TokenKind.STRING, partStart, text.substring(partStart, i))
                            return null
                        } else {
                            i++
                        }
                    }
                    if (i >= n) return null
                    if (i > partStart) tokens += Token(TokenKind.STRING, partStart, text.substring(partStart, i))
                    tokens += Token(TokenKind.OTHER, i, "\"")
                    i++
                }
                c == '\'' -> {
                    val start = i++
                    if (i < n && text[i] == '\\') i += 2 else i++
                    if (i >= n || text[i] != '\'') return null
                    i++
                    tokens += Token(TokenKind.OTHER, start, text.substring(start, i))
                }
                c.isDigit() -> {
                    val start = i
                    if (c == '0' && i + 1 < n && (text[i + 1] == 'x' || text[i + 1] == 'X' || text[i + 1] == 'b' || text[i + 1] == 'B')) {
                        i += 2
                        while (i < n && (text[i].isLetterOrDigit() || text[i] == '_')) i++
                    } else {
                        while (i < n && (text[i].isDigit() || text[i] == '_')) i++
                        if (i + 1 < n && text[i] == '.' && text[i + 1].isDigit()) {
                            i++
                            while (i < n && (text[i].isDigit() || text[i] == '_')) i++
                        }
                        if (i < n && (text[i] == 'e' || text[i] == 'E')) {
                            i++
                            if (i < n && (text[i] == '+' || text[i] == '-')) i++
                            while (i < n && text[i].isDigit()) i++
                        }
                        while (i < n && text[i] in charArrayOf('f', 'F', 'l', 'L', 'u', 'U')) i++
                    }
                    tokens += Token(TokenKind.NUMBER, start, text.substring(start, i))
                }
                c.isLetter() || c == '_' -> {
                    val start = i
                    while (i < n && (text[i].isLetterOrDigit() || text[i] == '_')) i++
                    val word = text.substring(start, i)
                    val kind = if (word == "true" || word == "false") TokenKind.BOOLEAN else TokenKind.OTHER
                    tokens += Token(kind, start, word)
                }
                else -> {
                    tokens += Token(TokenKind.OTHER, i, c.toString())
                    i++
                }
            }
        }
        return tokens
    }

    private fun normalizeValue(kind: String, text: String): String? = when (kind) {
        "number" -> parseNumber(text)?.toString()
        else -> text
    }

    private fun parseNumber(text: String): Number? {
        val clean = text.replace("_", "").lowercase().removeSuffix("ul").removeSuffix("u").removeSuffix("l")
        return when {
            clean.startsWith("0x") -> clean.substring(2).toLongOrNull(16)
            clean.startsWith("0b") -> clean.substring(2).toLongOrNull(2)
            clean.endsWith("f") -> clean.removeSuffix("f").toDoubleOrNull()
            else -> clean.toLongOrNull() ?: clean.toDoubleOrNull()
        }
    }
}

package dev.nucleusframework.composeswiftui.desktop.core

import com.google.gson.GsonBuilder
import java.io.File

/** When previews render automatically. */
enum class AutoRender(val label: String) {
    MANUAL("Only when asked"),
    ON_SAVE("When a Kotlin file is saved"),
    WHILE_TYPING("While typing (literals at once, then rebuild)"),
}

/** Preview pane layout mode. */
enum class PreviewLayout(val label: String) {
    LIST("List"),
    GRID("Grid"),
    GALLERY("Gallery"),
}

/** Supported external editors for click-to-code navigation. */
enum class ExternalEditor(val label: String, val command: String) {
    AUTO("Auto-detect", ""),
    VSCODE("VS Code", "code"),
    CURSOR("Cursor", "cursor"),
    ZED("Zed", "zed"),
    INTELLIJ("IntelliJ IDEA", "idea"),
    SYSTEM("System default", ""),
}

/** Persisted application settings stored in `~/.compose-swiftui/desktop.json`. */
data class AppSettings(
    val autoRender: AutoRender = AutoRender.ON_SAVE,
    val typingDelayMs: Int = 1000,
    val settleMs: Int = 1500,
    val incrementalNative: Boolean = true,
    val configurationCache: Boolean = true,
    val layout: PreviewLayout = PreviewLayout.LIST,
    val mcpEnabled: Boolean = true,
    val mcpPort: Int = 64360,
    val devicesEnabled: Boolean = false,
    val devicesPort: Int = 64390,
    val devicesToken: String = "",
    val remoteMac: String = "",
    val remoteMacOnMac: Boolean = false,
    val externalEditor: ExternalEditor = ExternalEditor.AUTO,
    val customEditorCommand: String = "",
    val recentProjects: List<String> = emptyList(),
    val lastProject: String = "",
)

/** Loads and saves [AppSettings] atomically to `~/.compose-swiftui/desktop.json`. */
object SettingsStore {
    private val gson = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()
    val file: File = File(System.getProperty("user.home"), ".compose-swiftui/desktop.json")

    @Volatile
    var current: AppSettings = load()
        private set

    fun load(): AppSettings {
        val loaded = if (file.isFile) {
            runCatching { gson.fromJson(file.readText(), AppSettings::class.java) }.getOrNull()
        } else {
            null
        }
        return (loaded ?: AppSettings()).normalize()
    }

    @Synchronized
    fun update(transform: (AppSettings) -> AppSettings): AppSettings {
        val next = transform(current).normalize()
        current = next
        save(next)
        return next
    }

    @Synchronized
    fun save(settings: AppSettings) {
        current = settings.normalize()
        runCatching {
            file.parentFile.mkdirs()
            file.writeText(gson.toJson(current))
        }.onFailure { DesktopLog.warn("Failed to save settings to $file", it) }
    }

    @Synchronized
    fun rememberProject(path: String): AppSettings {
        val canonical = runCatching { File(path).canonicalPath }.getOrDefault(path)
        return update { s ->
            val recents = (listOf(canonical) + s.recentProjects.filterNot { it == canonical }).take(12)
            s.copy(lastProject = canonical, recentProjects = recents)
        }
    }

    private fun AppSettings.normalize(): AppSettings = copy(
        typingDelayMs = typingDelayMs.coerceIn(200, 10_000),
        settleMs = settleMs.coerceIn(100, 10_000),
        mcpPort = mcpPort.coerceIn(1024, 65_535),
        devicesPort = devicesPort.coerceIn(1024, 65_535),
        devicesToken = devicesToken.ifEmpty { if (devicesEnabled) newToken() else "" },
        remoteMac = remoteMac.trim(),
        customEditorCommand = customEditorCommand.trim(),
    )

    private fun newToken() = ByteArray(24).also(java.security.SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
}

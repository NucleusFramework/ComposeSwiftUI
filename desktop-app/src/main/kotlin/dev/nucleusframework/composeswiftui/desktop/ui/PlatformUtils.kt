package dev.nucleusframework.composeswiftui.desktop.ui

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import dev.nucleusframework.composeswiftui.desktop.core.DesktopLog
import dev.nucleusframework.composeswiftui.desktop.core.HostOs
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.ImageIO

/**
 * Image conversion, clipboard, and native OS file dialogs without initializing AWT windows
 * (keeps Nucleus's Tao event loop completely AWT-free).
 */
object PlatformUtils {
    fun BufferedImage.toImageBitmap(): ImageBitmap {
        val bytes = ByteArrayOutputStream()
        ImageIO.write(this, "png", bytes)
        return org.jetbrains.skia.Image.makeFromEncoded(bytes.toByteArray()).toComposeImageBitmap()
    }

    fun copyText(text: String): Boolean = runCatching {
        val command = when {
            HostOs.isMac -> listOf("pbcopy")
            HostOs.isWindows -> listOf("cmd", "/c", "clip")
            else -> if (hasExe("wl-copy")) listOf("wl-copy") else listOf("xclip", "-selection", "clipboard")
        }
        val p = ProcessBuilder(command).start()
        p.outputStream.use { it.write(text.toByteArray(Charsets.UTF_8)) }
        p.waitFor() == 0
    }.getOrDefault(false)

    fun copyImageFile(file: File): Boolean = runCatching {
        when {
            HostOs.isMac -> {
                val script = "set the clipboard to (read (POSIX file \"${file.absolutePath.replace("\"", "\\\"")}\") as «class PNGf»)"
                ProcessBuilder("osascript", "-e", script).start().waitFor() == 0
            }
            HostOs.isLinux -> {
                val cmd = if (hasExe("wl-copy")) {
                    listOf("wl-copy", "--type", "image/png")
                } else {
                    listOf("xclip", "-selection", "clipboard", "-t", "image/png", "-i", file.absolutePath)
                }
                val p = ProcessBuilder(cmd).start()
                if (cmd.first() == "wl-copy") p.outputStream.use { it.write(file.readBytes()) }
                p.waitFor() == 0
            }
            HostOs.isWindows -> {
                val escaped = file.absolutePath.replace("'", "''")
                val ps = "Add-Type -AssemblyName System.Windows.Forms; [System.Windows.Forms.Clipboard]::SetImage([System.Drawing.Image]::FromFile('$escaped'))"
                ProcessBuilder("powershell", "-NoProfile", "-Command", ps).start().waitFor() == 0
            }
            else -> false
        }
    }.onFailure { DesktopLog.warn("Failed to copy image ${file.path}", it) }.getOrDefault(false)

    fun pickFolder(title: String = "Open Project Folder"): File? = runCatching {
        val path = when {
            HostOs.isMac -> {
                val out = ProcessBuilder("osascript", "-e", "POSIX path of (choose folder with prompt \"${title.replace("\"", "\\\"")}\")")
                    .start().inputStream.bufferedReader().readText().trim()
                out.takeIf { it.isNotEmpty() }
            }
            HostOs.isWindows -> {
                val ps = "Add-Type -AssemblyName System.Windows.Forms; \$d = New-Object System.Windows.Forms.FolderBrowserDialog; \$d.Description = '$title'; if (\$d.ShowDialog() -eq 'OK') { \$d.SelectedPath }"
                ProcessBuilder("powershell", "-NoProfile", "-Command", ps)
                    .start().inputStream.bufferedReader().readText().trim().takeIf { it.isNotEmpty() }
            }
            else -> {
                val cmd = when {
                    hasExe("zenity") -> listOf("zenity", "--file-selection", "--directory", "--title=$title")
                    hasExe("kdialog") -> listOf("kdialog", "--getexistingdirectory", System.getProperty("user.home"), "--title", title)
                    else -> null
                }
                cmd?.let { ProcessBuilder(it).start().inputStream.bufferedReader().readText().trim().takeIf(String::isNotEmpty) }
            }
        }
        path?.let(::File)?.takeIf(File::isDirectory)
    }.getOrNull()

    fun pickSavePng(defaultName: String): File? = runCatching {
        val path = when {
            HostOs.isMac -> {
                val script = "POSIX path of (choose file name with prompt \"Save PNG\" default name \"${defaultName.replace("\"", "\\\"")}\")"
                ProcessBuilder("osascript", "-e", script).start().inputStream.bufferedReader().readText().trim().takeIf { it.isNotEmpty() }
            }
            HostOs.isWindows -> {
                val ps = "Add-Type -AssemblyName System.Windows.Forms; \$d = New-Object System.Windows.Forms.SaveFileDialog; \$d.Filter = 'PNG Image (*.png)|*.png'; \$d.FileName = '$defaultName'; if (\$d.ShowDialog() -eq 'OK') { \$d.FileName }"
                ProcessBuilder("powershell", "-NoProfile", "-Command", ps)
                    .start().inputStream.bufferedReader().readText().trim().takeIf { it.isNotEmpty() }
            }
            else -> {
                val cmd = when {
                    hasExe("zenity") -> listOf("zenity", "--file-selection", "--save", "--confirm-overwrite", "--filename=$defaultName")
                    hasExe("kdialog") -> listOf("kdialog", "--getsavefilename", defaultName, "*.png")
                    else -> null
                }
                cmd?.let { ProcessBuilder(it).start().inputStream.bufferedReader().readText().trim().takeIf(String::isNotEmpty) }
            }
        }
        path?.let { File(if (it.endsWith(".png", ignoreCase = true)) it else "$it.png") }
    }.getOrNull()

    private fun hasExe(name: String): Boolean {
        val pathEnv = System.getenv("PATH").orEmpty()
        return pathEnv.split(File.pathSeparator).any { dir ->
            File(dir, name).let { it.isFile && it.canExecute() }
        }
    }
}

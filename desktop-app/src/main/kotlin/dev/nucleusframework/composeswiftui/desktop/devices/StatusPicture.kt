package dev.nucleusframework.composeswiftui.desktop.devices

import org.jetbrains.skia.Color
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Font
import org.jetbrains.skia.FontMgr
import org.jetbrains.skia.FontStyle
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Surface

/** What a device shows while no app is on it. */
internal object StatusPicture {
    private const val SCALE = 2f

    private fun font(size: Float, style: FontStyle = FontStyle.NORMAL): Font {
        val fonts = FontMgr.default
        val face = listOf("SF Pro Text", "Inter", "Ubuntu", "Segoe UI", "DejaVu Sans", null).firstNotNullOfOrNull { runCatching { fonts.matchFamilyStyle(it, style) }.getOrNull() }
        return Font(face, size)
    }

    fun draw(width: Int, height: Int, title: String, lines: List<String>, foot: String): ByteArray =
        Surface.makeRasterN32Premul((width * SCALE).toInt(), (height * SCALE).toInt()).use { surface ->
            val canvas = surface.canvas
            canvas.scale(SCALE, SCALE)
            canvas.clear(Color.makeRGB(28, 28, 30))
            val white = Paint().apply { color = Color.WHITE }
            val gray = Paint().apply { color = Color.makeRGB(152, 152, 157) }
            val large = font(22f, FontStyle.BOLD)
            val small = font(12f)
            fun fit(text: String, font: Font): String {
                val room = width - 48f
                if (font.measureTextWidth(text) <= room) return text
                var end = text.length
                while (end > 1 && font.measureTextWidth(text.take(end) + "…") > room) end--
                return text.take(end) + "…"
            }
            var y = height * 0.3f
            canvas.drawString(fit(title, large), 24f, y, large, white)
            y += 34f
            for (line in lines) { canvas.drawString(fit(line.replace('\t', ' '), small), 24f, y, small, gray); y += 19f }
            canvas.drawString(fit(foot, small), 24f, height - 60f, small, gray)
            surface.makeImageSnapshot().use { it.encodeToData(EncodedImageFormat.JPEG, 85)!!.bytes }
        }
}

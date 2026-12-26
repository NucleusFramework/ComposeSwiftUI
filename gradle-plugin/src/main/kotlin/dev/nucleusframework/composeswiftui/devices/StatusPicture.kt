package dev.nucleusframework.composeswiftui.devices

import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO

/** What a device shows while no app is on it. */
internal object StatusPicture {
    private const val SCALE = 2

    fun draw(width: Int, height: Int, title: String, lines: List<String>, foot: String): ByteArray {
        val image = BufferedImage(width * SCALE, height * SCALE, BufferedImage.TYPE_INT_RGB)
        val canvas = image.createGraphics()
        canvas.scale(SCALE.toDouble(), SCALE.toDouble())
        canvas.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        canvas.color = Color(28, 28, 30)
        canvas.fillRect(0, 0, width, height)
        fun write(text: String, y: Int) {
            val metrics = canvas.fontMetrics
            val room = width - 48
            // No more than could fit: a line can be very long.
            val clean = text.take(width).replace('\t', ' ')
            var end = clean.length
            while (end > 1 && metrics.stringWidth(clean.take(end) + "…") > room) end--
            canvas.drawString(if (metrics.stringWidth(clean) <= room) clean else clean.take(end) + "…", 24, y)
        }
        var y = height * 3 / 10
        canvas.font = Font(Font.SANS_SERIF, Font.BOLD, 22)
        canvas.color = Color.WHITE
        write(title, y)
        canvas.font = Font(Font.SANS_SERIF, Font.PLAIN, 12)
        canvas.color = Color(152, 152, 157)
        y += 34
        for (line in lines) { write(line, y); y += 19 }
        write(foot, height - 60)
        canvas.dispose()
        return ByteArrayOutputStream().also { ImageIO.write(image, "jpg", it) }.toByteArray()
    }
}

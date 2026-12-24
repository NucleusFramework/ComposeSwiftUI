package dev.nucleusframework.composeswiftui.desktop.core

import java.util.logging.Level
import java.util.logging.Logger

/** Lightweight JVM logger (no IntelliJ dependency). */
object DesktopLog {
    private val logger = Logger.getLogger("ComposeSwiftUIStudio")

    fun info(message: String) {
        logger.info(message)
    }

    fun warn(message: String, error: Throwable? = null) {
        if (error != null) logger.log(Level.WARNING, message, error) else logger.warning(message)
    }
}

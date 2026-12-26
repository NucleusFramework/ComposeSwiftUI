package dev.nucleusframework.composeswiftui.gradle

import org.gradle.api.GradleException
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SimulatorTest {
    @Test
    fun takesTheNewestAvailableIosRuntime() {
        fun runtime(platform: String, version: String, available: Boolean = true) =
            """{"platform":"$platform","version":"$version","isAvailable":$available,"runtimeRoot":"/$platform/$version"}"""
        val json = listOf(runtime("iOS", "9.3"), runtime("iOS", "27.2"), runtime("iOS", "27.10"), runtime("iOS", "28.0", false), runtime("watchOS", "30.0"))
        assertEquals("/iOS/27.10", runtimeRoot("a warning\n{\"runtimes\":[${json.joinToString()}]}"))
        assertNull(runtimeRoot("""{"runtimes":[]}"""))
    }

    @Test
    fun choosesTheSchemeOfTheApp() {
        assertEquals("App", chooseScheme("""{"project":{"schemes":["App"]}}""", "iosApp"))
        assertEquals("iosApp", chooseScheme("""{"workspace":{"schemes":["Pods","iosApp"]}}""", "iosApp"))
        val error = assertFailsWith<GradleException> { chooseScheme("""{"project":{"schemes":["One","Two"]}}""", "iosApp") }
        assertTrue("One, Two" in error.message!!)
    }

    @Test
    fun findsTheWorkspaceBeforeTheProject() {
        val root = Files.createTempDirectory("ios").toFile()
        try {
            assertNull(findXcodeProject(root))
            File(root, "app/iosApp.xcodeproj").mkdirs()
            assertEquals("iosApp.xcodeproj", findXcodeProject(root)?.name)
            File(root, "app/iosApp.xcworkspace").mkdirs()
            assertEquals("iosApp.xcworkspace", findXcodeProject(root)?.name)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun hidesTheNoiseOfTheFrameworks() {
        assertFalse(isWorthShowing("objc[1]: Class A is implemented in both /a and /b."))
        assertTrue(isWorthShowing("The app crashed: Segmentation fault: 11"))
    }

    @Test
    fun forgetsTheSettingsOfAnXcodeBuild() {
        val mine = mapOf("HOME" to "/h", "SYMROOT" to "mine")
        assertEquals(mine, mine.toMutableMap().also(::forgetXcodeBuild))
        val xcode = mutableMapOf("HOME" to "/h", "XCODE_VERSION_ACTUAL" to "2720", "SYMROOT" to "/x", "ORG_GRADLE_PROJECT_a" to "b")
        forgetXcodeBuild(xcode)
        assertEquals(mapOf("HOME" to "/h", "ORG_GRADLE_PROJECT_a" to "b"), xcode)
    }
}

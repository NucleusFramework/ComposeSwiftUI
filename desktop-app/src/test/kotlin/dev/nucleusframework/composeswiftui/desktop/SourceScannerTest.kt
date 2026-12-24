package dev.nucleusframework.composeswiftui.desktop

import dev.nucleusframework.composeswiftui.desktop.core.SourceScanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceScannerTest {
    @Test
    fun findsValidTopLevelPreviewsAndIgnoresInvalidOnes() {
        val code = """
            package sample.ui

            import androidx.compose.runtime.Composable
            import dev.nucleusframework.composeswiftui.Preview

            @Preview(name = "Valid")
            @Composable
            fun ValidPreview() {
                Text("Hello")
            }

            @PreviewLightDark
            @Composable
            fun LightDarkPreview() {}

            @Preview
            @Composable
            private fun PrivatePreview() {}

            @Preview
            @Composable
            fun WithRequiredParam(name: String) {}

            @Preview
            @Composable
            fun WithProvider(@PreviewParameter(UserProvider::class) user: User) {}

            @Composable
            fun PlainNoArg() {}
        """.trimIndent()

        assertEquals("sample.ui", SourceScanner.packageName(code))
        assertEquals(2, SourceScanner.imports(code).size)

        val previews = SourceScanner.functions(code).filter { it.isPreview }.map { it.fqName }
        assertEquals(
            listOf("sample.ui.ValidPreview", "sample.ui.LightDarkPreview", "sample.ui.WithProvider"),
            previews,
        )
        val plain = SourceScanner.functions(code).first { it.name == "PlainNoArg" }
        assertTrue(plain.isComposable)
        assertFalse(plain.isPreview)
        assertFalse(plain.hasRequiredParameters)
    }

    @Test
    fun findsCustomMultipreviews() {
        val code = """
            package sample
            @Preview(name = "Phone")
            @Preview(name = "Tablet")
            annotation class DevicePreviews

            @DevicePreviews
            @Composable
            fun AdaptivePreview() {}
        """.trimIndent()
        val multi = SourceScanner.multipreviews(code)
        assertEquals(setOf("DevicePreviews"), multi)
        assertEquals(listOf("sample.AdaptivePreview"), SourceScanner.functions(code, multi).filter { it.isPreview }.map { it.fqName })
    }

    @Test
    fun resolvesFunctionAtOffset() {
        val code = """
            fun First() {
                val x = 1
            }

            fun Second() {
                val y = "hi"
            }
        """.trimIndent()
        assertEquals("First", SourceScanner.functionAtOffset(code, code.indexOf("val x")))
        assertEquals("Second", SourceScanner.functionAtOffset(code, code.indexOf("val y")))
    }
}

package dev.nucleusframework.composeswiftui.desktop

import dev.nucleusframework.composeswiftui.desktop.core.LiteralDiff
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class LiteralDiffTest {
    @Test
    fun detectsStringNumberAndBooleanEdits() {
        val before = """
            @Composable fun Card() {
                Text("Hello", maxLines = 2, enabled = true)
            }
        """.trimIndent()
        val after = """
            @Composable fun Card() {
                Text("Bonjour", maxLines = 3, enabled = false)
            }
        """.trimIndent()
        val edits = LiteralDiff.edits("Card.kt", before, after) { "Card" }
        assertNotNull(edits)
        assertEquals(3, edits!!.size)
        assertEquals("string", edits[0].kind)
        assertEquals("Hello", edits[0].old)
        assertEquals("Bonjour", edits[0].new)
        assertEquals("number", edits[1].kind)
        assertEquals("2", edits[1].old)
        assertEquals("3", edits[1].new)
        assertEquals("boolean", edits[2].kind)
        assertEquals("true", edits[2].old)
        assertEquals("false", edits[2].new)
    }

    @Test
    fun returnsNullWhenStructureChanges() {
        val before = """fun A() { val x = 1 }"""
        val after = """fun A() { val y = 1 }"""
        assertNull(LiteralDiff.edits("A.kt", before, after) { "A" })
    }
}

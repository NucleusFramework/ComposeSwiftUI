package dev.nucleusframework.composeswiftui.desktop

import dev.nucleusframework.composeswiftui.desktop.core.PreviewAgent
import dev.nucleusframework.composeswiftui.desktop.core.PreviewRenderer
import org.junit.Assert.assertEquals
import org.junit.Test

class BuildProblemsTest {
    @Test
    fun parsesKotlinAndXcodeErrors() {
        val gradleOut = """
            > Task :shared:compileKotlinIosSimulatorArm64 FAILED
            e: file:///repo/shared/src/App.kt:12:5: Unresolved reference: foo
        """.trimIndent()
        val problems = PreviewRenderer.problems(gradleOut)
        assertEquals(1, problems.size)
        assertEquals("/repo/shared/src/App.kt", problems[0].path)
        assertEquals(12, problems[0].line)
        assertEquals(5, problems[0].column)

        val xcodeOut = """
            /repo/iosApp/App.swift:44:10: error: cannot find 'Bar' in scope
        """.trimIndent()
        val xcodeProblems = PreviewAgent.xcodeProblems(xcodeOut)
        assertEquals(1, xcodeProblems.size)
        assertEquals("/repo/iosApp/App.swift", xcodeProblems[0].path)
        assertEquals(44, xcodeProblems[0].line)
    }
}

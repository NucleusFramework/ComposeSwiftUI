@file:OptIn(ExperimentalComposeSwiftUIApi::class)

package dev.nucleusframework.composeswiftui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import dev.nucleusframework.composeswiftui.testing.runComposeSwiftUITest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class RuntimeTest {
    private val errors = ArrayList<String>()

    @BeforeTest
    fun installErrorHook() {
        ComposeSwiftUI.onError = { source, e -> errors += "$source:${e.message}" }
    }

    @AfterTest
    fun removeErrorHook() {
        ComposeSwiftUI.onError = null
    }

    @Test
    fun theInspectorFindsTheCallsOfTheNodes() {
        val host = ComposeSwiftUIHost { InspectedText() }
        host.inspectable = true
        host.start()
        val tree = host.inspect()
        assertTrue("InspectedText" in tree && "RuntimeTest.kt" in tree && "\"inspected\"" in tree, tree)
        // The content of the host recomposes, as it does when SwiftUI's environment changes.
        host.updateInput("changed")
        assertEquals(tree, host.inspect())
        host.dispose()
    }

    @Test
    fun aScrollAskedBeforeTheReaderIsShownIsMadeWhenItIs() {
        val scrolls = mutableListOf<Any>()
        val handle =
            object : ScrollProxyHandle {
                override fun scrollTo(id: Any, anchor: Any?) {
                    scrolls += id
                }
            }
        val proxy = ScrollProxy()
        proxy.scrollTo(1L)
        proxy.scrollTo(2L)
        assertTrue(scrolls.isEmpty())
        proxy.attach(handle)
        assertEquals(listOf<Any>(2L), scrolls)
        proxy.attach(handle)
        proxy.scrollTo(3L)
        assertEquals(listOf<Any>(2L, 3L), scrolls)
    }

    @Test
    fun clickRecomposes() = runComposeSwiftUITest {
        setContent {
            var count by remember { mutableIntStateOf(0) }
            VStack {
                Button("Increment", action = { count++ })
                Text("count=$count")
            }
        }
        onNodeWithText("count=0").assertExists()
        onNodeWithText("Increment").performClick()
        onNodeWithText("count=1").assertExists()
        onNodeWithText("count=0").assertDoesNotExist()
    }

    @Test
    fun findsByAccessibilityIdentifierAndWritesBindings() = runComposeSwiftUITest {
        setContent {
            var name by remember { mutableStateOf("") }
            VStack {
                TextField("Name", text = name, onTextChange = { name = it }, modifier = Modifier.accessibilityIdentifier("name"))
                Text("hello $name")
            }
        }
        onNodeWithAccessibilityIdentifier("name").performTextInput("Ada")
        onNodeWithText("hello Ada").assertExists()
    }

    @Test
    fun applierInsertsMovesAndRemovesChildren() = runComposeSwiftUITest {
        val items = mutableStateListOf("a", "b", "c")
        setContent {
            VStack { for (item in items) key(item) { Text(item) } }
        }
        val stack = host.root.children.single()
        fun texts() = stack.children.map { it.args.first() }
        assertEquals(listOf("a", "b", "c"), texts())
        val removed = stack.children[1]
        removed.observer = RecordingObserver()
        items.removeAt(1)
        waitForIdle()
        assertEquals(listOf("a", "c"), texts())
        assertNull(removed.observer, "a removed node lets go of its Swift model")
        items.add(0, items.removeAt(1))
        waitForIdle()
        assertEquals(listOf("c", "a"), texts())
        assertSame(stack.children, stack.children, "children are filtered once per change, not per read")
    }

    @Test
    fun recompositionKeepsCallbackHandlesAndSwapsTheirTarget() = runComposeSwiftUITest {
        var label by mutableStateOf("first")
        val clicks = ArrayList<String>()
        setContent {
            val current = label
            Button("Tap", action = { clicks += current })
        }
        val node = onNodeWithText("Tap").node
        val observer = RecordingObserver().also { node.observer = it }
        val action = node.args.filterIsInstance<SAction>().single()
        label = "second"
        waitForIdle()
        assertSame(action, node.args.filterIsInstance<SAction>().single(), "Swift keeps calling the same handle")
        assertEquals(0, observer.changes, "a new closure alone doesn't re-render the view")
        action.invoke()
        assertEquals(listOf("second"), clicks)
    }

    @Test
    fun argumentChangeNotifiesTheNode() = runComposeSwiftUITest {
        var text by mutableStateOf("a")
        setContent { Text(text) }
        val node = host.root.children.single()
        val observer = RecordingObserver().also { node.observer = it }
        val before = node.args
        text = "b"
        waitForIdle()
        assertNotSame(before, node.args)
        assertEquals("b", node.args.first())
        assertEquals(1, observer.changes)
    }

    @Test
    fun silentBindingWriteIsResyncedWithComposition() = runComposeSwiftUITest {
        setContent {
            // A controlled field that refuses edits
            TextField("Name", text = "fixed", onTextChange = { })
        }
        val node = host.root.children.single()
        val index = node.args.indexOf("fixed")
        node.setArgSilently(index, "typed")
        assertEquals("typed", node.args[index])
        node.args.filterIsInstance<SValueCallback>().single().invoke("typed")
        host.root.children.single().updateArgs(node.args.toMutableList().also { it[index] = "fixed" })
        assertEquals("fixed", node.args[index])
    }

    @Test
    fun callbackExceptionIsReportedNotThrown() = runComposeSwiftUITest {
        setContent { Button("Boom", action = { error("boom") }) }
        onNodeWithText("Boom").performClick()
        assertEquals(listOf("Callback:boom"), errors)
    }

    @Test
    fun compositionExceptionFailsOnlyThatHost() {
        var broken by mutableStateOf(false)
        val failing = ComposeSwiftUIHost { if (broken) error("render boom") else Text("ok") }
        val healthy = ComposeSwiftUIHost { Text("healthy") }
        failing.start()
        healthy.start()
        broken = true
        flushCompose()
        assertNotNull(failing.failure)
        assertTrue(failing.root.children.isEmpty())
        assertEquals(listOf("Composition:render boom"), errors)
        assertNull(healthy.failure)
        failing.dispose()
        healthy.dispose()
    }

    @Test
    fun effectExceptionIsReported() = runComposeSwiftUITest {
        setContent { LaunchedEffect(Unit) { error("effect boom") } }
        waitUntil { errors.isNotEmpty() }
        assertEquals("Composition:effect boom", errors.single())
        assertNotNull(host.failure)
    }

    @Test
    fun lifecycleFollowsVisibilityAndScenePhase() {
        val host = ComposeSwiftUIHost { }
        assertEquals(Lifecycle.State.INITIALIZED, host.lifecycle.currentState)
        host.start()
        assertEquals(Lifecycle.State.CREATED, host.lifecycle.currentState)
        host.setVisible(true)
        assertEquals(Lifecycle.State.RESUMED, host.lifecycle.currentState)
        host.setScenePhase("inactive")
        assertEquals(Lifecycle.State.STARTED, host.lifecycle.currentState)
        host.setScenePhase("background")
        assertEquals(Lifecycle.State.CREATED, host.lifecycle.currentState)
        host.dispose()
        assertEquals(Lifecycle.State.DESTROYED, host.lifecycle.currentState)
    }

    @Test
    fun rememberSaveableSurvivesSaveAndRestore() {
        val content = @androidx.compose.runtime.Composable {
            var count by rememberSaveable { mutableIntStateOf(0) }
            Button("count=$count", action = { count++ })
        }
        val first = ComposeSwiftUIHost(content).apply { start() }
        first.root.children.single().args.filterIsInstance<SAction>().single().invoke()
        flushCompose()
        val saved = first.saveState()
        first.dispose()
        val second = ComposeSwiftUIHost(content).apply {
            restoreState(saved)
            start()
        }
        assertEquals("count=1", second.root.children.single().args.first())
        second.dispose()
    }

    @Test
    fun aLazyRowComposedTwiceAtOnceDoesNotClashOnItsSavedState() {
        val host =
            ComposeSwiftUIHost {
                LazyForEach(listOf("a", "b"), key = { it }) { item ->
                    var count by rememberSaveable { mutableIntStateOf(0) }
                    Text("$item=$count")
                }
            }.apply { start() }
        val items = host.root.children.single().args.first() as LazyItems
        val id = items.ids.first()
        // SwiftUI composes a row again before disposing the previous one (a new page, a transition)
        val first = items.compose(id)
        val second = items.compose(id)
        flushCompose()
        assertTrue(errors.isEmpty(), "errors: $errors")
        assertEquals("a=0", second.children.single().args.first())
        items.dispose(first)
        items.dispose(second)
        // Its key free again, the row takes the saved state as before
        val third = items.compose(id)
        flushCompose()
        assertEquals("a=0", third.children.single().args.first())
        assertTrue(errors.isEmpty(), "errors: $errors")
        host.dispose()
    }

    @Test
    fun aLazyRowOfARemovedItemKeepsItsItemUntilDisposed() {
        var list by mutableStateOf(listOf("a", "b"))
        val host = ComposeSwiftUIHost { LazyForEach(list, key = { it }) { item -> Text("$item") } }.apply { start() }
        val items = host.root.children.single().args.first() as LazyItems
        val row = items.compose(items.ids.first())
        flushCompose()
        // The item removed (a swipe to delete), its row recomposes before SwiftUI disposes it
        list = listOf("b")
        flushCompose()
        assertEquals("a", row.children.single().args.first())
        assertTrue(errors.isEmpty(), "errors: $errors")
        items.dispose(row)
        host.dispose()
    }

    @Test
    fun aLazyRowAskedAfterItsItemWasRemovedComposesNothing() {
        var list by mutableStateOf(listOf("a", "b"))
        val host = ComposeSwiftUIHost { LazyForEach(list, key = { it }) { item -> Text(item.length.toString()) } }.apply { start() }
        val items = host.root.children.single().args.first() as LazyItems
        val removedId = items.ids.first()
        // A new page of items replaced the list before SwiftUI asked for a row of the old one
        list = listOf("c")
        flushCompose()
        val row = items.compose(removedId)
        flushCompose()
        assertTrue(row.children.isEmpty())
        assertTrue(errors.isEmpty(), "errors: $errors")
        items.dispose(row)
        host.dispose()
    }

    private data class Line(val id: Int, val text: String)

    private fun lazyLines(lines: () -> List<Line?>) =
        ComposeSwiftUIHost { LazyForEach(lines(), key = { it?.id ?: -1 }) { line -> Text("$line") } }.apply { start() }

    private fun ComposeSwiftUIHost.lazyItems() = root.children.single().args.first() as LazyItems

    private fun SNode.text() = children.single().args.first()

    /**
     * Runs [change], and [ask] as SwiftUI may do it: as soon as the `LazyForEach` node changes, so after the new list
     * was composed and before the side effects of that composition ran.
     */
    private fun ComposeSwiftUIHost.askWhileApplying(change: () -> Unit, ask: (LazyItems) -> Unit) {
        val node = root.children.single()
        var asked = false
        node.observer = object : SNodeObserver {
            override fun nodeDidChange() {
                if (asked) return
                asked = true
                ask(lazyItems())
            }
        }
        change()
        flushCompose()
        node.observer = null
        assertTrue(asked, "the list's node didn't change")
        assertTrue(errors.isEmpty(), "errors: $errors")
    }

    /** The texts of the rows of the new list, composed while it is being applied, then once it is. */
    private fun textsAskedWhileApplying(old: List<Line?>, new: List<Line?>): Pair<List<Any?>, List<Any?>> {
        var list by mutableStateOf(old)
        val host = lazyLines { list }
        var rows = emptyList<SNode>()
        var texts = emptyList<Any?>()
        host.askWhileApplying({ list = new }) { items ->
            rows = items.ids.map(items::compose)
            texts = rows.map { it.text() }
        }
        val settled = rows.map { it.text() }
        host.dispose()
        return texts to settled
    }

    @Test
    fun aLazyRowAskedWhileItsListGrowsHasItsItem() {
        val new = listOf(Line(1, "a"), Line(2, "b"))
        val expected = new.map { "$it" }
        assertEquals(expected to expected, textsAskedWhileApplying(emptyList(), new))
        assertEquals(expected to expected, textsAskedWhileApplying(new.take(1), new))
    }

    @Test
    fun aLazyRowAskedWhileItsListChangesHasNoOtherRowsItem() {
        val (a, b, c) = listOf(Line(1, "a"), Line(2, "b"), Line(3, "c"))
        for (new in listOf(listOf(c, a, b), listOf(b, c), listOf(Line(4, "d"), Line(5, "e"), c))) {
            val expected = new.map { "$it" }
            assertEquals(expected to expected, textsAskedWhileApplying(listOf(a, b, c), new))
        }
    }

    @Test
    fun aNullItemOfALazyListIsComposedAsNull() {
        val new = listOf(Line(1, "a"), null)
        val expected = new.map { "$it" }
        assertEquals(expected to expected, textsAskedWhileApplying(emptyList(), new))
    }

    @Test
    fun aLazyRowRemovedWhileItIsAskedHasItsOwnItem() {
        var list by mutableStateOf(listOf(Line(1, "a"), Line(2, "b")))
        val host = lazyLines { list }
        val removedId = host.lazyItems().ids.first()
        var row: SNode? = null
        host.askWhileApplying({ list = listOf(Line(2, "b")) }) { row = it.compose(removedId) }
        assertEquals("${Line(1, "a")}", row!!.text())
        host.dispose()
    }

    @Test
    fun lazyRowsFollowAListChangedInPlace() {
        val (a, b, c) = listOf(Line(1, "a"), Line(2, "b"), Line(3, "c"))
        val list = mutableStateListOf(a, b)
        val host = lazyLines { list }
        val items = host.lazyItems()
        val (idA, idB) = items.ids.toList()
        val rowA = items.compose(idA)
        list[0] = b
        list[1] = a
        // The list already moved its items, and wasn't composed again yet
        val rowB = items.compose(idB)
        assertEquals("$b", rowB.text())
        flushCompose()
        assertEquals(listOf(idB, idA), items.ids.toList())
        assertEquals(listOf<Any>(2, 1), items.keyList)
        assertEquals("$a", rowA.text())
        assertEquals("$b", rowB.text())
        list[0] = c
        flushCompose()
        assertEquals(listOf<Any>(3, 1), items.keyList)
        assertEquals("$c", items.compose(items.ids.first()).text())
        assertTrue(errors.isEmpty(), "errors: $errors")
        host.dispose()
    }

    @Test
    fun aLazyRowStillShownFollowsItsItemRemovedThenAddedAgain() {
        var list by mutableStateOf(listOf(Line(1, "a")))
        val host = lazyLines { list }
        val items = host.lazyItems()
        val row = items.compose(items.ids.first())
        list = emptyList()
        flushCompose()
        list = listOf(Line(1, "changed"))
        flushCompose()
        assertEquals("${Line(1, "changed")}", row.text())
        assertTrue(errors.isEmpty(), "errors: $errors")
        host.dispose()
    }

    @Test
    fun aLazyListComposedButNeverAppliedLosesNoRow() {
        val (a, b) = listOf(Line(1, "a"), Line(2, "b"))
        var list by mutableStateOf(listOf(a, b))
        val host =
            ComposeSwiftUIHost {
                LazyForEach(list, key = { it.id }) { line ->
                    var count by rememberSaveable { mutableIntStateOf(0) }
                    Button("$line=$count", action = { count++ })
                }
            }.apply { start() }
        val items = host.lazyItems()
        val (idA, idB) = items.ids.toList()
        val row = items.compose(idA)
        row.children.single().args.filterIsInstance<SAction>().single().invoke()
        flushCompose()
        assertEquals("$a=1", row.text())
        items.dispose(row)
        // An abandoned composition: prepared, never committed
        items.prepare(listOf(Line(3, "c"), Line(4, "d"))) { it.id }
        // The rows SwiftUI still shows keep their item, and their saved state
        assertEquals("$b=0", items.compose(idB).text())
        val again = items.compose(idA)
        assertEquals("$a=1", again.text())
        // The next composition gives the same instances as the last applied one
        list = listOf(a, b).toMutableList().apply { add(Line(5, "e")) }
        flushCompose()
        assertEquals(listOf<Any>(1, 2, 5), items.keyList)
        list = listOf(Line(1, "changed"), b)
        flushCompose()
        assertEquals("${Line(1, "changed")}=1", again.text())
        assertTrue(errors.isEmpty(), "errors: $errors")
        host.dispose()
    }

    @Test
    fun aLazyListKeysOnlyItsNewInstances() {
        val lines = List(100) { Line(it, "$it") }
        var list by mutableStateOf(lines)
        var keyed = 0
        val host =
            ComposeSwiftUIHost {
                LazyForEach(list, key = { keyed++; it.id }) { line -> Text("$line") }
            }.apply { start() }
        val items = host.lazyItems()
        val ids = items.ids
        assertEquals(100, keyed)
        list = lines.toMutableList().apply { this[50] = Line(50, "changed") }
        flushCompose()
        assertEquals(101, keyed)
        assertSame(ids, items.ids, "the same keys keep the same ids")
        assertEquals("${Line(50, "changed")}", items.compose(ids[50]).text())
        host.dispose()
    }

    @Test
    fun flushRunsOnlyTheHostsWithPendingWork() {
        var a by mutableIntStateOf(0)
        val hostA = ComposeSwiftUIHost { Text("a=$a") }.apply { start() }
        val hostB = ComposeSwiftUIHost { Text("b") }.apply { start() }
        val framesB = hostB.frameCount
        a = 1
        flushCompose()
        assertEquals("a=1", hostA.root.children.single().args.first())
        assertEquals(framesB, hostB.frameCount, "an untouched host runs no frame")
        hostA.dispose()
        hostB.dispose()
    }

    @Test
    fun stateCodecRoundTrips() {
        val value = mapOf(
            "int" to 1, "long" to 9_007_199_254_740_993L, "double" to Double.NaN, "float" to 1.5f, "string" to "a\"b\n",
            "bool" to true, "null" to null, "list" to listOf(1, "x", listOf(2L)), "ints" to intArrayOf(1, 2),
            "state" to mutableIntStateOf(3), "boxed" to mutableStateOf("s"),
        )
        @Suppress("UNCHECKED_CAST")
        val decoded = StateCodec.decode(StateCodec.encode(value)) as Map<String, Any?>
        assertEquals(1, decoded["int"])
        assertEquals(9_007_199_254_740_993L, decoded["long"])
        assertTrue((decoded["double"] as Double).isNaN())
        assertEquals(1.5f, decoded["float"])
        assertEquals("a\"b\n", decoded["string"])
        assertEquals(true, decoded["bool"])
        assertTrue("null" in decoded && decoded["null"] == null)
        assertEquals(listOf(1, "x", listOf(2L)), decoded["list"])
        assertEquals(listOf(1, 2), (decoded["ints"] as IntArray).toList())
        assertEquals(3, (decoded["state"] as androidx.compose.runtime.MutableIntState).intValue)
        assertEquals("s", (decoded["boxed"] as androidx.compose.runtime.MutableState<*>).value)
    }

    private class RecordingObserver : SNodeObserver {
        var changes = 0
        override fun nodeDidChange() {
            changes++
        }
    }
}

@Composable
private fun InspectedText() {
    Text("inspected")
}

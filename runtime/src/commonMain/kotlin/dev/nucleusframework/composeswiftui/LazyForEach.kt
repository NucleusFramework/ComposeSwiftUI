package dev.nucleusframework.composeswiftui

import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.CompositionContext
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCompositionContext
import kotlin.experimental.ExperimentalObjCRefinement
import kotlin.native.HiddenFromObjC

/**
 * SwiftUI `ForEach(items, id:)` whose rows are composed only while SwiftUI shows them. Inside a `List`, SwiftUI
 * creates rows as they scroll into view: each row then gets its own small composition, disposed when the row leaves
 * the screen. Use it for long lists; a plain Kotlin loop composes every row up front. Each row should be one view.
 *
 * A row recomposes when its item changes (by `equals`), so prefer immutable items such as data classes. A row's
 * SwiftUI identity is its [key]: `Modifier.scrollPosition(id = key)` and `ScrollProxy.scrollTo(key)` scroll to it, even
 * while it isn't composed.
 *
 * Inside a `List`, [onDelete] enables swipe-to-delete and edit-mode deletion (`ForEach.onDelete`) with the item
 * indices, and [onMove] row reordering in edit mode (`ForEach.onMove`) with the moved indices and the destination
 * index, as SwiftUI gives them (apply them like `MutableList.move`).
 *
 * [reorderable] marks the rows for the drag-to-reorder of the enclosing container (`ForEach.reorderable()`, iOS 27,
 * macOS 27, watchOS 27, visionOS 27; ignored before): a stack, a grid or a list given `Modifier.reorderContainer`
 * receives the moved rows by [key].
 */
@OptIn(ExperimentalObjCRefinement::class)
@HiddenFromObjC
@Composable
public fun <T> LazyForEach(
    items: List<T>,
    key: (T) -> Any,
    onDelete: ((indices: List<Int>) -> Unit)? = null,
    onMove: ((indices: List<Int>, destination: Int) -> Unit)? = null,
    reorderable: Boolean = false,
    content: @Composable (T) -> Unit,
) {
    val parent = rememberCompositionContext()
    val lazyItems = remember { LazyItems() }
    lazyItems.parent = parent
    // `rememberSaveable` state of a row survives the row scrolling off screen, as in a Compose `LazyColumn`.
    lazyItems.saveable = rememberSaveableStateHolder()
    @Suppress("UNCHECKED_CAST")
    lazyItems.content = content as @Composable (Any?) -> Unit
    // The identity version only changes when keys are added, removed or moved: SwiftUI then re-reads the ids.
    val version = lazyItems.prepare(items, key)
    SideEffect { lazyItems.update(items) }
    DisposableEffect(lazyItems) { onDispose { lazyItems.disposeAll() } }
    SwiftView(SNodeKinds.LAZY_FOR_EACH, listOf(
        lazyItems, version,
        onDelete?.let { f -> SValueCallback { v -> f((v as List<*>).map { (it as Number).toInt() }) } },
        onMove?.let { f -> SValueCallback { v -> (v as List<*>).let { f((it[0] as List<*>).map { i -> (i as Number).toInt() }, (it[1] as Number).toInt()) } } },
        reorderable,
    ))
}

/** The rows of a [LazyForEach], composed on demand by the Swift renderer. */
public class LazyItems internal constructor() {
    internal var parent: CompositionContext? = null
    internal var content: @Composable (Any?) -> Unit = {}
    internal var saveable: SaveableStateHolder? = null
    private var keys: List<Any> = emptyList()
    private var items: List<Any?> = emptyList()
    private var indexByKey: Map<Any, Int> = emptyMap()
    private var idByKey: Map<Any, Long> = emptyMap()
    private var keyById: Map<Long, Any> = emptyMap()
    private var nextId = 0L
    private var version = 0
    private val rows = HashMap<SNode, Row>()

    // The keys of the rows composed now, with how many: SwiftUI may compose a row again before disposing the previous
    // one (a new page of items, a transition), and a SaveableStateHolder takes a key only once at a time
    private val liveKeys = HashMap<Any, Int>()

    /** One stable id per item, in order: the rows' handle in Kotlin, read by the Swift renderer. */
    public var ids: LongArray = LongArray(0)
        private set

    /**
     * The items' keys, in order: SwiftUI's `ForEach` identity, read by the Swift renderer. A row is identified by its
     * key, so `scrollPosition(id = key)` and `ScrollViewReader.scrollTo(key)` reach rows SwiftUI hasn't shown yet.
     */
    public val keyList: List<Any>
        get() = keys

    private class Row(val id: Long, val key: Any?, val item: MutableState<Any?>, val composition: Composition)

    /** Composes the row with [id] and returns the root of its node tree (called when SwiftUI shows the row). */
    public fun compose(id: Long): SNode {
        val root = SNode(SNodeKinds.ROOT)
        val parent = parent ?: return root
        val key = keyById[id]
        // A row of an item already removed (a new page of items came first): SwiftUI disposes it next, drawn empty,
        // its content never handed an item it doesn't have
        val index = key?.let { indexByKey[it] } ?: return root
        val item = mutableStateOf(items.getOrNull(index))
        val composition = Composition(SNodeApplier(root), parent)
        // A second row of a key still composed goes without the saved state: only the first holds it
        val holder = saveable?.takeIf { key != null && liveKeys[key] == null }
        if (key != null) liveKeys[key] = (liveKeys[key] ?: 0) + 1
        composition.setContent {
            if (holder != null && key != null) holder.SaveableStateProvider(key) { content(item.value) } else content(item.value)
        }
        rows[root] = Row(id, key, item, composition)
        return root
    }

    /** Disposes a row composed by [compose] (called when SwiftUI hides the row). */
    public fun dispose(root: SNode) {
        val row = rows.remove(root) ?: return
        row.composition.dispose()
        row.key?.let { key -> liveKeys[key]?.let { if (it > 1) liveKeys[key] = it - 1 else liveKeys.remove(key) } }
    }

    /** Recomputes the ids if the keys changed; returns the identity version. */
    internal fun <T> prepare(newItems: List<T>, key: (T) -> Any): Int {
        // An item that is the same instance as before keeps its key: only the others are keyed again.
        val old = items
        val same = newItems.size == keys.size &&
            newItems.indices.all { newItems[it] === old.getOrNull(it) || key(newItems[it]) == keys[it] }
        if (same) return version
        val newKeys = newItems.map(key)
        val newIdByKey = HashMap<Any, Long>(newKeys.size * 2)
        val newIds = LongArray(newKeys.size)
        newKeys.forEachIndexed { i, k ->
            val id = idByKey[k] ?: nextId++
            newIdByKey[k] = id
            newIds[i] = id
        }
        // Saved row state of removed items goes away with them.
        saveable?.let { holder -> keys.filter { it !in newIdByKey }.forEach(holder::removeState) }
        keys = newKeys
        idByKey = newIdByKey
        keyById = newIdByKey.entries.associate { (k, id) -> id to k }
        indexByKey = HashMap<Any, Int>(newKeys.size * 2).apply { newKeys.forEachIndexed { i, k -> put(k, i) } }
        ids = newIds
        return ++version
    }

    internal fun update(newItems: List<Any?>) {
        items = newItems
        // Only rows whose item changed recompose (structural equality). A removed item's row keeps it: SwiftUI
        // disposes that row after this recomposition, which must not hand it an item it doesn't have (null).
        for (row in rows.values) {
            val index = keyById[row.id]?.let { indexByKey[it] } ?: continue
            row.item.value = items.getOrNull(index)
        }
    }

    internal fun disposeAll() {
        rows.values.forEach { it.composition.dispose() }
        rows.clear()
        liveKeys.clear()
    }

}

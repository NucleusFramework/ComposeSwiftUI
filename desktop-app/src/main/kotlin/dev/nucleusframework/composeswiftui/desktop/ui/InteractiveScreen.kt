package dev.nucleusframework.composeswiftui.desktop.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.FiberManualRecord
import androidx.compose.material.icons.outlined.MyLocation
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.SlowMotionVideo
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.nucleusframework.composeswiftui.desktop.core.DesktopState
import dev.nucleusframework.composeswiftui.desktop.core.LayoutNode
import dev.nucleusframework.composeswiftui.desktop.core.MacHosts
import dev.nucleusframework.composeswiftui.desktop.core.PreviewHostClient
import dev.nucleusframework.composeswiftui.desktop.core.PreviewLayoutData
import dev.nucleusframework.composeswiftui.desktop.core.ResolvedCall
import dev.nucleusframework.composeswiftui.desktop.ui.PlatformUtils.toImageBitmap
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import javax.imageio.ImageIO

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun InteractiveScreen(state: DesktopState) {
    val target = state.interactiveTarget
    if (target == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("No live preview selected", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Open the Previews tab and click Interactive on any preview card to run it live with touch, keyboard, inspection, slow animations, and frame recording.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        return
    }

    var status by remember(target) { mutableStateOf("Starting live preview…") }
    var frame by remember(target) { mutableStateOf<ImageBitmap?>(null) }
    var pointsWidth by remember(target) { mutableStateOf(393.0) }
    var pointsHeight by remember(target) { mutableStateOf(852.0) }
    var selecting by remember(target) { mutableStateOf(false) }
    var slowMotion by remember(target) { mutableStateOf(false) }
    var recording by remember(target) { mutableStateOf(false) }
    val recorded = remember(target) { mutableStateListOf<ImageBitmap>() }
    var timelinePos by remember(target) { mutableStateOf(0f) }
    var viewLayout by remember(target) { mutableStateOf<PreviewLayoutData?>(null) }
    var hovered by remember(target) { mutableStateOf<Pair<LayoutNode, ResolvedCall>?>(null) }
    var output by remember(target) { mutableStateOf<OutputStream?>(null) }
    var screenSize by remember { mutableStateOf(IntSize.Zero) }
    var dragging by remember { mutableStateOf(false) }
    val focusRequester = remember { FocusRequester() }
    val sender = remember { Executors.newSingleThreadExecutor { Thread(it, "CSUI-InteractiveSend").apply { isDaemon = true } } }

    fun send(cmd: JsonObject) {
        val out = output ?: return
        sender.execute {
            runCatching {
                synchronized(out) {
                    out.write((cmd.toString() + "\n").toByteArray())
                    out.flush()
                }
            }
        }
    }

    DisposableEffect(target) {
        var alive = true
        var socket: Socket? = null
        var forward: AutoCloseable? = null
        val thread = Thread({
            val port = ServerSocket(0).use { it.localPort }
            val shell = MacHosts.shell()
            val client = PreviewHostClient(target.module)
            if (shell != null) {
                forward = runCatching { shell.forward(port) }.getOrNull()
            }
            val started = client.startInteractive(target.key, port, emptyList())
            if (!started) {
                status = "Host not running — render the preview once first."
                return@Thread
            }
            val sock = (0 until 100).firstNotNullOfOrNull {
                if (!alive) return@firstNotNullOfOrNull null
                runCatching { Socket("127.0.0.1", port) }.getOrElse { Thread.sleep(100); null }
            }
            if (sock == null) {
                status = "Could not connect to live preview stream."
                return@Thread
            }
            socket = sock
            sock.tcpNoDelay = true
            output = sock.getOutputStream()
            status = "Live"
            try {
                val input = DataInputStream(sock.getInputStream().buffered())
                while (alive) {
                    val type = input.readUnsignedByte()
                    val payload = ByteArray(input.readInt()).also(input::readFully)
                    when (type) {
                        1 -> ImageIO.read(ByteArrayInputStream(payload))?.toImageBitmap()?.let { bmp ->
                            frame = bmp
                            if (recording && recorded.size < 300) recorded.add(bmp)
                        }
                        2 -> {
                            val json = JsonParser.parseString(String(payload)).asJsonObject
                            when (json.get("t")?.asString) {
                                "info" -> {
                                    pointsWidth = json.get("width").asDouble
                                    pointsHeight = json.get("height").asDouble
                                    if (json.get("touches")?.asBoolean == false) status = "Live (view only)"
                                }
                                "layout" -> {
                                    val parsed = PreviewLayoutData.parse(json.getAsJsonObject("layout"))
                                    state.navigator?.prefetch(listOf(parsed))
                                    viewLayout = parsed
                                }
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                if (alive) status = "Disconnected"
            }
        }, "CSUI-InteractiveRead").apply { isDaemon = true; start() }

        onDispose {
            alive = false
            send(JsonObject().apply { addProperty("t", "stop") })
            runCatching { socket?.close() }
            runCatching { forward?.close() }
            thread.interrupt()
            sender.shutdownNow()
        }
    }

    fun toPoints(pos: Offset): Pair<Double, Double>? {
        if (screenSize.width <= 0 || screenSize.height <= 0) return null
        return (pos.x / screenSize.width * pointsWidth) to (pos.y / screenSize.height * pointsHeight)
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(target.title, style = MaterialTheme.typography.titleSmall)
            Text(status, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.weight(1f))
            FilterChip(
                selected = selecting,
                onClick = {
                    selecting = !selecting
                    hovered = null
                    if (selecting) send(JsonObject().apply { addProperty("t", "inspect") })
                },
                label = { Text("Select component") },
                leadingIcon = { Icon(Icons.Outlined.MyLocation, null, modifier = Modifier.size(16.dp)) },
            )
            FilterChip(
                selected = slowMotion,
                onClick = {
                    slowMotion = !slowMotion
                    send(JsonObject().apply {
                        addProperty("t", "slow")
                        addProperty("on", slowMotion)
                    })
                },
                label = { Text("Slow animations") },
                leadingIcon = { Icon(Icons.Outlined.SlowMotionVideo, null, modifier = Modifier.size(16.dp)) },
            )
            FilterChip(
                selected = recording,
                onClick = {
                    if (!recording) {
                        recorded.clear()
                        timelinePos = 0f
                    }
                    recording = !recording
                },
                label = { Text(if (recording) "Stop recording (${recorded.size})" else "Record") },
                leadingIcon = { Icon(Icons.Outlined.FiberManualRecord, null, modifier = Modifier.size(16.dp), tint = if (recording) StudioTheme.Danger else MaterialTheme.colorScheme.onSurfaceVariant) },
            )
            Button(onClick = { state.interactiveTarget = null }) {
                Icon(Icons.Outlined.Stop, null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Stop")
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        Box(Modifier.weight(1f).fillMaxWidth().padding(20.dp), contentAlignment = Alignment.Center) {
            val shown = if (!recording && recorded.isNotEmpty() && timelinePos > 0f) {
                recorded[timelinePos.toInt().coerceIn(0, recorded.lastIndex)]
            } else {
                frame
            }
            if (shown != null) {
                val aspect = (pointsWidth / pointsHeight).toFloat().coerceIn(0.3f, 3.0f)
                Box(
                    Modifier
                        .height(600.dp)
                        .width((600f * aspect).dp)
                        .focusRequester(focusRequester)
                        .focusable()
                        .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(12.dp))
                        .onSizeChanged { screenSize = it }
                        .onPointerEvent(PointerEventType.Press) { event ->
                            focusRequester.requestFocus()
                            val pos = event.changes.firstOrNull()?.position ?: return@onPointerEvent
                            if (selecting) {
                                hovered?.let { (_, resolved) -> state.navigator?.open(resolved) }
                                send(JsonObject().apply { addProperty("t", "inspect") })
                            } else {
                                toPoints(pos)?.let { (x, y) ->
                                    dragging = true
                                    send(JsonObject().apply { addProperty("t", "down"); addProperty("x", x); addProperty("y", y) })
                                }
                            }
                        }
                        .onPointerEvent(PointerEventType.Move) { event ->
                            val pos = event.changes.firstOrNull()?.position ?: return@onPointerEvent
                            val pt = toPoints(pos) ?: return@onPointerEvent
                            if (selecting) {
                                val nav = state.navigator
                                if (nav != null) hovered = viewLayout?.nodeAt(pt.first, pt.second, nav)
                            } else if (dragging) {
                                send(JsonObject().apply { addProperty("t", "move"); addProperty("x", pt.first); addProperty("y", pt.second) })
                            }
                        }
                        .onPointerEvent(PointerEventType.Release) { event ->
                            if (dragging) {
                                dragging = false
                                val pos = event.changes.firstOrNull()?.position ?: return@onPointerEvent
                                toPoints(pos)?.let { (x, y) ->
                                    send(JsonObject().apply { addProperty("t", "up"); addProperty("x", x); addProperty("y", y) })
                                }
                            }
                        }
                        .onPointerEvent(PointerEventType.Scroll) { event ->
                            val change = event.changes.firstOrNull() ?: return@onPointerEvent
                            val pt = toPoints(change.position) ?: return@onPointerEvent
                            val delta = change.scrollDelta.y * 24.0
                            send(JsonObject().apply {
                                addProperty("t", "scroll")
                                addProperty("x", pt.first)
                                addProperty("y", pt.second)
                                addProperty("dx", if (event.keyboardModifiers.isShiftPressed) delta else 0.0)
                                addProperty("dy", if (event.keyboardModifiers.isShiftPressed) 0.0 else delta)
                            })
                        }
                        .onKeyEvent { event ->
                            if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                            when (event.key) {
                                Key.Backspace -> { send(JsonObject().apply { addProperty("t", "backspace") }); true }
                                Key.Enter -> { send(JsonObject().apply { addProperty("t", "text"); addProperty("s", "\n") }); true }
                                else -> {
                                    val cp = event.utf16CodePoint
                                    if (cp in 32..0x10FFFF) {
                                        send(JsonObject().apply { addProperty("t", "text"); addProperty("s", String(Character.toChars(cp))) })
                                        true
                                    } else false
                                }
                            }
                        },
                ) {
                    Image(shown, contentDescription = target.title, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
                    val h = hovered
                    if (selecting && h != null && screenSize.width > 0 && screenSize.height > 0) {
                        val sx = screenSize.width / pointsWidth.toFloat()
                        val sy = screenSize.height / pointsHeight.toFloat()
                        Canvas(Modifier.fillMaxSize()) {
                            drawRect(
                                color = StudioTheme.Accent.copy(alpha = 0.14f),
                                topLeft = Offset(h.first.x.toFloat() * sx, h.first.y.toFloat() * sy),
                                size = Size(h.first.width.toFloat() * sx, h.first.height.toFloat() * sy),
                            )
                            drawRect(
                                color = StudioTheme.Accent,
                                topLeft = Offset(h.first.x.toFloat() * sx, h.first.y.toFloat() * sy),
                                size = Size(h.first.width.toFloat() * sx, h.first.height.toFloat() * sy),
                                style = Stroke(width = 2f),
                            )
                        }
                        Surface(modifier = Modifier.align(Alignment.TopStart).padding(6.dp), shape = RoundedCornerShape(4.dp), color = StudioTheme.Accent) {
                            Text(h.second.label, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp), fontSize = 10.sp, color = Color.White)
                        }
                    }
                }
            } else {
                Text(status, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        if (!recording && recorded.size > 1) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Row(
                Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                IconButton(onClick = { timelinePos = 0f }) { Icon(Icons.Outlined.PlayArrow, "Live") }
                Text("Frame ${timelinePos.toInt() + 1} / ${recorded.size}", style = MaterialTheme.typography.labelSmall)
                Slider(
                    value = timelinePos,
                    onValueChange = { timelinePos = it },
                    valueRange = 0f..recorded.lastIndex.toFloat(),
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

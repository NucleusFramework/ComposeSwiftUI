package dev.nucleusframework.composeswiftui.desktop.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.DarkMode
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.LightMode
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.RotateLeft
import androidx.compose.material.icons.outlined.RotateRight
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.Vibration
import androidx.compose.material.icons.outlined.ViewCarousel
import androidx.compose.material.icons.outlined.VolumeDown
import androidx.compose.material.icons.outlined.VolumeUp
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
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
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.nucleusframework.composeswiftui.desktop.core.DesktopState
import dev.nucleusframework.composeswiftui.desktop.core.MacHosts
import dev.nucleusframework.composeswiftui.desktop.core.Simulator
import dev.nucleusframework.composeswiftui.desktop.core.SimulatorStream
import dev.nucleusframework.composeswiftui.desktop.core.Simulators
import dev.nucleusframework.composeswiftui.desktop.ui.PlatformUtils.toImageBitmap
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.Executors
import javax.imageio.ImageIO

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun SimulatorScreen(state: DesktopState) {
    val devices = remember { mutableStateListOf<Simulator>() }
    var selected by remember { mutableStateOf<Simulator?>(null) }
    var menuExpanded by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var frame by remember { mutableStateOf<ImageBitmap?>(null) }
    var pointsWidth by remember { mutableStateOf(393.0) }
    var pointsHeight by remember { mutableStateOf(852.0) }
    var display by remember { mutableStateOf<Int?>(null) }
    var dark by remember { mutableStateOf(false) }
    var stream by remember { mutableStateOf<SimulatorStream?>(null) }
    var socket by remember { mutableStateOf<Socket?>(null) }
    var output by remember { mutableStateOf<OutputStream?>(null) }
    var screenSize by remember { mutableStateOf(IntSize.Zero) }
    var dragging by remember { mutableStateOf(false) }
    val focusRequester = remember { FocusRequester() }
    val pool = remember { Executors.newCachedThreadPool { Thread(it, "CSUI-Sim").apply { isDaemon = true } } }

    fun send(cmd: JsonObject) {
        val out = output ?: return
        pool.execute {
            runCatching {
                synchronized(out) {
                    out.write((cmd.toString() + "\n").toByteArray())
                    out.flush()
                }
            }
        }
    }

    fun disconnect(message: String? = null) {
        val oldSock = socket
        val oldStream = stream
        socket = null
        stream = null
        output = null
        frame = null
        if (message != null) status = message
        pool.execute {
            runCatching { oldSock?.close() }
            runCatching { oldStream?.close() }
        }
    }

    fun refresh() {
        val shell = MacHosts.shell()
        if (shell == null) {
            status = MacHosts.NO_MAC
            return
        }
        status = "Listing simulators…"
        pool.execute {
            runCatching { Simulators(shell).list() }
                .onSuccess { list ->
                    devices.clear()
                    devices.addAll(list)
                    if (selected == null || list.none { it.udid == selected?.udid }) {
                        selected = list.firstOrNull()
                    }
                    status = if (list.isEmpty()) "No iOS simulators available" else ""
                }
                .onFailure { status = it.message ?: it.toString() }
        }
    }

    fun connect() {
        val device = selected ?: return
        val shell = MacHosts.shell() ?: run { status = MacHosts.NO_MAC; return }
        disconnect()
        status = "Starting ${device.name}…"
        pool.execute {
            try {
                if (!device.booted) {
                    val boot = Simulators(shell).boot(device.udid)
                    if (!boot.success) {
                        status = "Boot failed: ${boot.output.trim().lines().lastOrNull()}"
                        return@execute
                    }
                }
                status = "Connecting to ${device.name}…"
                val s = SimulatorStream.start(shell, device.udid)
                stream = s
                val sock = (0 until 100).firstNotNullOfOrNull {
                    if (!s.isAlive) return@firstNotNullOfOrNull null
                    runCatching { Socket("127.0.0.1", s.port) }.getOrElse { Thread.sleep(100); null }
                }
                if (sock == null) {
                    s.close()
                    stream = null
                    status = "Could not connect to simulator stream"
                    return@execute
                }
                sock.tcpNoDelay = true
                socket = sock
                output = sock.getOutputStream()
                dark = runCatching { Simulators(shell).isDark(device.udid) }.getOrDefault(false)
                status = device.name
                val input = DataInputStream(sock.getInputStream().buffered())
                while (socket === sock) {
                    val type = input.readUnsignedByte()
                    val payload = ByteArray(input.readInt()).also(input::readFully)
                    when (type) {
                        1 -> ImageIO.read(ByteArrayInputStream(payload))?.toImageBitmap()?.let { frame = it }
                        2 -> {
                            val json = JsonParser.parseString(String(payload)).asJsonObject
                            if (json.get("t")?.asString == "info") {
                                display = json.get("screen")?.asInt
                                pointsWidth = json.get("width").asDouble
                                pointsHeight = json.get("height").asDouble
                                if (json.get("touches")?.asBoolean == false) {
                                    status = "${device.name} (view only)"
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                if (socket != null) disconnect("Disconnected") else status = e.message ?: e.toString()
            }
        }
    }

    fun onDevice(label: String, work: (Simulators, String) -> Unit) {
        val shell = MacHosts.shell() ?: return
        val udid = selected?.udid ?: return
        pool.execute {
            runCatching { work(Simulators(shell), udid) }
                .onSuccess { status = label }
                .onFailure { status = it.message ?: it.toString() }
        }
    }

    LaunchedEffect(Unit) { refresh() }
    DisposableEffect(Unit) {
        onDispose {
            disconnect()
            pool.shutdownNow()
        }
    }

    fun toPoints(pos: Offset): Pair<Double, Double>? {
        if (screenSize.width <= 0 || screenSize.height <= 0) return null
        val x = (pos.x / screenSize.width * pointsWidth).coerceIn(0.0, pointsWidth)
        val y = (pos.y / screenSize.height * pointsHeight).coerceIn(0.0, pointsHeight)
        return x to y
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box {
                OutlinedButton(onClick = { menuExpanded = true }) {
                    Text(selected?.toString() ?: "Select simulator")
                }
                DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                    for (dev in devices) {
                        DropdownMenuItem(
                            text = { Text(dev.toString()) },
                            onClick = {
                                selected = dev
                                menuExpanded = false
                            },
                        )
                    }
                }
            }
            IconButton(onClick = { refresh() }) { Icon(Icons.Outlined.Refresh, "Refresh") }
            if (stream == null) {
                Button(onClick = { connect() }, enabled = selected != null) {
                    Icon(Icons.Outlined.PlayArrow, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Connect")
                }
            } else {
                OutlinedButton(onClick = { disconnect("Disconnected") }) {
                    Icon(Icons.Outlined.Stop, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Disconnect")
                }
            }
            IconButton(
                onClick = {
                    val dev = selected ?: return@IconButton
                    val shell = MacHosts.shell() ?: return@IconButton
                    disconnect("Shutting down…")
                    pool.execute {
                        Simulators(shell).shutdown(dev.udid)
                        refresh()
                    }
                },
                enabled = selected?.booted == true,
            ) { Icon(Icons.Outlined.PowerSettingsNew, "Shutdown") }
            Spacer(Modifier.weight(1f))
            Text(status, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        Row(Modifier.weight(1f).fillMaxWidth()) {
            Box(Modifier.weight(1f).fillMaxHeight().padding(20.dp), contentAlignment = Alignment.Center) {
                val bmp = frame
                if (bmp != null) {
                    val aspect = (pointsWidth / pointsHeight).toFloat().coerceIn(0.3f, 3.0f)
                    Box(
                        Modifier
                            .height(640.dp)
                            .width((640f * aspect).dp)
                            .clip(RoundedCornerShape(28.dp))
                            .border(2.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(28.dp))
                            .focusRequester(focusRequester)
                            .focusable()
                            .onSizeChanged { screenSize = it }
                            .onPointerEvent(PointerEventType.Press) { event ->
                                focusRequester.requestFocus()
                                val pos = event.changes.firstOrNull()?.position ?: return@onPointerEvent
                                toPoints(pos)?.let { (x, y) ->
                                    dragging = true
                                    send(JsonObject().apply { addProperty("t", "down"); addProperty("x", x); addProperty("y", y) })
                                }
                            }
                            .onPointerEvent(PointerEventType.Move) { event ->
                                if (!dragging) return@onPointerEvent
                                val pos = event.changes.firstOrNull()?.position ?: return@onPointerEvent
                                toPoints(pos)?.let { (x, y) ->
                                    send(JsonObject().apply { addProperty("t", "move"); addProperty("x", x); addProperty("y", y) })
                                }
                            }
                            .onPointerEvent(PointerEventType.Release) { event ->
                                if (!dragging) return@onPointerEvent
                                dragging = false
                                val pos = event.changes.firstOrNull()?.position ?: return@onPointerEvent
                                toPoints(pos)?.let { (x, y) ->
                                    send(JsonObject().apply { addProperty("t", "up"); addProperty("x", x); addProperty("y", y) })
                                }
                            }
                            .onPointerEvent(PointerEventType.Scroll) { event ->
                                val change = event.changes.firstOrNull() ?: return@onPointerEvent
                                val pt = toPoints(change.position) ?: return@onPointerEvent
                                val delta = change.scrollDelta.y * 40.0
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
                        Image(bmp, contentDescription = "iOS Simulator", modifier = Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
                    }
                } else {
                    Text(
                        status.ifEmpty { "Select a simulator and click Connect." },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            // Hardware controls column
            Column(
                Modifier.width(56.dp).fillMaxHeight().background(MaterialTheme.colorScheme.surface).padding(vertical = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                IconButton(onClick = { send(JsonObject().apply { addProperty("t", "button"); addProperty("name", "home") }) }, enabled = stream != null) {
                    Icon(Icons.Outlined.Home, "Home")
                }
                IconButton(onClick = { send(JsonObject().apply { addProperty("t", "button"); addProperty("name", "switcher") }) }, enabled = stream != null) {
                    Icon(Icons.Outlined.ViewCarousel, "App Switcher")
                }
                IconButton(onClick = { onDevice("Lock") { s, u -> s.press(u, Simulators.Button.LOCK) } }, enabled = selected != null) {
                    Icon(Icons.Outlined.Lock, "Lock")
                }
                IconButton(onClick = { onDevice("Volume +") { s, u -> s.press(u, Simulators.Button.VOLUME_UP) } }, enabled = selected != null) {
                    Icon(Icons.Outlined.VolumeUp, "Volume Up")
                }
                IconButton(onClick = { onDevice("Volume -") { s, u -> s.press(u, Simulators.Button.VOLUME_DOWN) } }, enabled = selected != null) {
                    Icon(Icons.Outlined.VolumeDown, "Volume Down")
                }
                IconButton(onClick = { onDevice("Rotated left") { s, u -> s.rotate(u, left = true) } }, enabled = selected != null) {
                    Icon(Icons.Outlined.RotateLeft, "Rotate Left")
                }
                IconButton(onClick = { onDevice("Rotated right") { s, u -> s.rotate(u, left = false) } }, enabled = selected != null) {
                    Icon(Icons.Outlined.RotateRight, "Rotate Right")
                }
                IconButton(onClick = { onDevice("Shake") { s, u -> s.shake(u) } }, enabled = selected != null) {
                    Icon(Icons.Outlined.Vibration, "Shake")
                }
                IconButton(
                    onClick = {
                        val next = !dark
                        dark = next
                        onDevice(if (next) "Dark mode" else "Light mode") { s, u -> s.setDark(u, next) }
                    },
                    enabled = selected != null,
                ) {
                    Icon(if (dark) Icons.Outlined.LightMode else Icons.Outlined.DarkMode, "Toggle Appearance")
                }
                IconButton(
                    onClick = {
                        val dev = selected ?: return@IconButton
                        val shell = MacHosts.shell() ?: return@IconButton
                        pool.execute {
                            runCatching { Simulators(shell).screenshot(dev.udid, display) }
                                .onSuccess { png ->
                                    val target = PlatformUtils.pickSavePng("${dev.name}.png")
                                    if (target != null) {
                                        target.writeBytes(png)
                                        state.notify("Saved ${target.name}")
                                    }
                                }
                                .onFailure { state.notify(it.message ?: "Screenshot failed") }
                        }
                    },
                    enabled = selected != null,
                ) {
                    Icon(Icons.Outlined.CameraAlt, "Screenshot")
                }
            }
        }
    }
}

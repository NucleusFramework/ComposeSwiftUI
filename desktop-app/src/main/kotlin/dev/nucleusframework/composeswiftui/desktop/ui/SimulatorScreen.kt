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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.material.icons.outlined.SlowMotionVideo
import androidx.compose.material.icons.outlined.TextDecrease
import androidx.compose.material.icons.outlined.TextIncrease
import androidx.compose.material.icons.outlined.UnfoldMore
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
import androidx.compose.material3.LocalContentColor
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
import dev.nucleusframework.composeswiftui.desktop.core.MacShell
import dev.nucleusframework.composeswiftui.desktop.core.Simulator
import dev.nucleusframework.composeswiftui.desktop.core.SimulatorStream
import dev.nucleusframework.composeswiftui.desktop.core.Simulators
import dev.nucleusframework.composeswiftui.simulator.LatestFrame
import dev.nucleusframework.composeswiftui.simulator.OwnSimulator
import java.io.DataInputStream
import java.io.OutputStream
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** The devices to choose from: the simulator of Compose SwiftUI and Xcode's, each under its name. */
@Composable
fun SimulatorItems(devices: List<Simulator>, onChoose: (Simulator) -> Unit) {
    for ((title, group) in listOf(
        "Compose SwiftUI: starts at once, nothing to boot" to devices.filter { it.own },
        "Xcode: all of iOS (notifications, camera, web views…)" to devices.filter { !it.own },
    )) {
        if (group.isEmpty()) continue
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Text(title, Modifier.padding(horizontal = 12.dp, vertical = 6.dp), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        for (device in group) DropdownMenuItem(text = { Text(device.toString()) }, onClick = { onChoose(device) })
    }
}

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
    // What the device of the simulator of Compose SwiftUI says of itself.
    var info by remember { mutableStateOf<JsonObject?>(null) }
    var dragging by remember { mutableStateOf(false) }
    // The connections asked for: one still on its way gives up when another is asked for.
    val turn = remember { AtomicInteger() }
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

    fun command(text: String) = send(JsonObject().apply { addProperty("t", "command"); addProperty("s", text) })

    fun resizeText(by: Int) {
        val now = OwnSimulator.TEXT_SIZES.indexOf(info?.get("textSize")?.asString)
        OwnSimulator.TEXT_SIZES.getOrNull(now + by)?.let { command("textsize $it") }
    }

    fun saveScreenshot(png: ByteArray) {
        val target = PlatformUtils.pickSavePng("${selected?.name}.png") ?: return
        target.writeBytes(png)
        state.notify("Saved ${target.name}")
    }

    fun disconnect(message: String? = null) {
        val oldSock = socket
        val oldStream = stream
        socket = null
        stream = null
        output = null
        frame = null
        info = null
        if (message != null) status = message
        pool.execute {
            runCatching { oldSock?.close() }
            runCatching { oldStream?.close() }
        }
    }

    val frames = remember { LatestFrame("simulator-frames", PlatformUtils::decodeFrame) { if (stream != null) frame = it } }
    DisposableEffect(Unit) { onDispose(frames::close) }

    /** One message of the screen shown. */
    fun receive(input: DataInputStream, device: Simulator) {
        val type = input.readUnsignedByte()
        val payload = ByteArray(input.readInt()).also(input::readFully)
        when (type) {
            1 -> frames.offer(payload)
            2 -> {
                val json = JsonParser.parseString(String(payload)).asJsonObject
                if (json.get("t")?.asString == "info") {
                    display = json.get("screen")?.asInt
                    pointsWidth = json.get("width").asDouble
                    pointsHeight = json.get("height").asDouble
                    if (device.own) {
                        info = json
                        dark = json.get("dark").asBoolean
                    }
                    if (json.get("touches")?.asBoolean == false) status = "${device.name} (view only)"
                }
            }
            3 -> pool.execute { saveScreenshot(payload) }
        }
    }

    /**
     * Shows the app that runs on the simulator of Compose SwiftUI, moved to [device] when it is on another one. The app
     * starts again then, and its screen comes back over a new connection.
     */
    fun showOwn(shell: MacShell, device: Simulator) {
        val app = OwnSimulator.running
        if (app == null) {
            status = "Run the app from Build & Run, with ${device.name} (${device.runtime}) as its simulator."
            return
        }
        val s = SimulatorStream.attach(shell, app)
        stream = s
        status = "Connecting to ${device.name}…"
        var move = app.device != device.name
        // How long there has been no connection: a still screen sends nothing.
        var last = System.currentTimeMillis()
        while (stream === s && OwnSimulator.running === app && System.currentTimeMillis() - last < 20_000) {
            var connected = false
            runCatching {
                Socket("127.0.0.1", app.port).use { sock ->
                    sock.tcpNoDelay = true
                    val input = DataInputStream(sock.getInputStream().buffered())
                    output = sock.getOutputStream()
                    socket = sock
                    while (true) {
                        receive(input, device)
                        status = device.name
                        connected = true
                        if (move) command("device ${device.name}") else info?.get("device")?.asString?.let { app.device = it }
                        move = false
                    }
                }
            }
            if (connected) last = System.currentTimeMillis()
            Thread.sleep(100)
        }
        if (stream === s) disconnect(if (OwnSimulator.running === app) "Disconnected" else "The app ended")
    }

    fun refresh(then: () -> Unit = {}) {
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
                    // An app of this window runs on the simulator of Compose SwiftUI: its device.
                    selected = list.firstOrNull { it.own && it.booted } ?: list.firstOrNull { it.udid == selected?.udid } ?: list.firstOrNull()
                    if (stream == null) status = if (list.isEmpty()) "No iOS simulators available" else ""
                    then()
                }
                .onFailure { status = it.message ?: it.toString() }
        }
    }

    fun connect() {
        val device = selected ?: return
        val shell = MacHosts.shell() ?: run { status = MacHosts.NO_MAC; return }
        disconnect()
        val mine = turn.incrementAndGet()
        status = "Starting ${device.name}…"
        pool.execute {
            try {
                if (device.own) {
                    showOwn(shell, device)
                    return@execute
                }
                if (!device.booted) {
                    val boot = Simulators(shell).boot(device.udid)
                    if (!boot.success) {
                        status = "Boot failed: ${boot.output.trim().lines().lastOrNull()}"
                        return@execute
                    }
                }
                status = "Connecting to ${device.name}…"
                if (turn.get() != mine) return@execute
                val s = SimulatorStream.start(shell, device.udid)
                if (turn.get() != mine) {
                    s.close()
                    return@execute
                }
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
                while (socket === sock) receive(input, device)
            } catch (e: Exception) {
                if (socket != null) disconnect("Disconnected") else status = e.message ?: e.toString()
            }
        }
    }

    fun onDevice(label: String, own: String? = null, work: (Simulators, String) -> Unit) {
        if (selected?.own == true) {
            own?.let(::command)
            return
        }
        val shell = MacHosts.shell() ?: return
        val udid = selected?.udid ?: return
        pool.execute {
            runCatching { work(Simulators(shell), udid) }
                .onSuccess { status = label }
                .onFailure { status = it.message ?: it.toString() }
        }
    }

    fun showRunning() = refresh { if (selected?.own == true && selected?.booted == true && stream == null) connect() }

    LaunchedEffect(Unit) { showRunning() }
    DisposableEffect(Unit) {
        val listener = { showRunning() }
        OwnSimulator.listeners += listener
        onDispose {
            OwnSimulator.listeners -= listener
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
                    SimulatorItems(devices) { device ->
                        selected = device
                        menuExpanded = false
                        // The app that is shown moves to the device chosen.
                        if (device.own && stream != null) connect()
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
                    if (dev.own) {
                        OwnSimulator.running?.stop?.invoke()
                        return@IconButton
                    }
                    pool.execute {
                        Simulators(shell).shutdown(dev.udid)
                        refresh()
                    }
                },
                enabled = selected?.let { if (it.own) stream != null else it.booted } == true,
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
                    // Within 640 points: a device on its side, or unfolded, is wider than high.
                    val screenHeight = if (aspect > 1.2f) 800f / aspect else 640f
                    val corner = info?.get("corner")?.asDouble?.let { (it * screenHeight / pointsHeight).dp } ?: 28.dp
                    Box(
                        Modifier
                            .height(screenHeight.dp)
                            .width((screenHeight * aspect).dp)
                            .clip(RoundedCornerShape(corner))
                            .border(2.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(corner))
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
                Modifier.width(56.dp).fillMaxHeight().background(MaterialTheme.colorScheme.surface).verticalScroll(rememberScrollState()).padding(vertical = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                IconButton(onClick = { send(JsonObject().apply { addProperty("t", "button"); addProperty("name", "home") }) }, enabled = stream != null) {
                    Icon(Icons.Outlined.Home, "Home")
                }
                IconButton(onClick = { send(JsonObject().apply { addProperty("t", "button"); addProperty("name", "switcher") }) }, enabled = stream != null && selected?.own == false) {
                    Icon(Icons.Outlined.ViewCarousel, "App Switcher")
                }
                IconButton(onClick = { onDevice("Lock", "lock") { s, u -> s.press(u, Simulators.Button.LOCK) } }, enabled = selected != null) {
                    Icon(Icons.Outlined.Lock, "Lock")
                }
                IconButton(onClick = { onDevice("Volume +") { s, u -> s.press(u, Simulators.Button.VOLUME_UP) } }, enabled = selected?.own == false) {
                    Icon(Icons.Outlined.VolumeUp, "Volume Up")
                }
                IconButton(onClick = { onDevice("Volume -") { s, u -> s.press(u, Simulators.Button.VOLUME_DOWN) } }, enabled = selected?.own == false) {
                    Icon(Icons.Outlined.VolumeDown, "Volume Down")
                }
                IconButton(onClick = { onDevice("Rotated left", "rotate left") { s, u -> s.rotate(u, left = true) } }, enabled = selected != null) {
                    Icon(Icons.Outlined.RotateLeft, "Rotate Left")
                }
                IconButton(onClick = { onDevice("Rotated right", "rotate right") { s, u -> s.rotate(u, left = false) } }, enabled = selected != null) {
                    Icon(Icons.Outlined.RotateRight, "Rotate Right")
                }
                IconButton(onClick = { onDevice("Shake", "shake") { s, u -> s.shake(u) } }, enabled = selected != null) {
                    Icon(Icons.Outlined.Vibration, "Shake")
                }
                IconButton(
                    onClick = {
                        val next = !dark
                        dark = next
                        onDevice(if (next) "Dark mode" else "Light mode", if (next) "style dark" else "style light") { s, u -> s.setDark(u, next) }
                    },
                    enabled = selected != null,
                ) {
                    Icon(if (dark) Icons.Outlined.LightMode else Icons.Outlined.DarkMode, "Toggle Appearance")
                }
                IconButton(
                    onClick = {
                        val dev = selected ?: return@IconButton
                        if (dev.own) {
                            send(JsonObject().apply { addProperty("t", "screenshot") })
                            return@IconButton
                        }
                        val shell = MacHosts.shell() ?: return@IconButton
                        pool.execute {
                            runCatching { Simulators(shell).screenshot(dev.udid, display) }
                                .onSuccess(::saveScreenshot)
                                .onFailure { state.notify(it.message ?: "Screenshot failed") }
                        }
                    },
                    enabled = selected != null,
                ) {
                    Icon(Icons.Outlined.CameraAlt, "Screenshot")
                }
                if (selected?.own == true) {
                    val slow = info?.get("slow")?.asBoolean == true
                    IconButton(onClick = { command("fold") }, enabled = info?.get("folds")?.asBoolean == true) {
                        Icon(Icons.Outlined.UnfoldMore, "Fold or Unfold")
                    }
                    IconButton(onClick = { resizeText(1) }, enabled = info != null) { Icon(Icons.Outlined.TextIncrease, "Larger Text") }
                    IconButton(onClick = { resizeText(-1) }, enabled = info != null) { Icon(Icons.Outlined.TextDecrease, "Smaller Text") }
                    IconButton(onClick = { command(if (slow) "slow off" else "slow on") }, enabled = info != null) {
                        Icon(Icons.Outlined.SlowMotionVideo, "Slow Animations", tint = if (slow) MaterialTheme.colorScheme.primary else LocalContentColor.current)
                    }
                }
            }
        }
    }
}

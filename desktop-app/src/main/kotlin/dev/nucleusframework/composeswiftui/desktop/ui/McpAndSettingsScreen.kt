package dev.nucleusframework.composeswiftui.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nucleusframework.composeswiftui.desktop.core.AutoRender
import dev.nucleusframework.composeswiftui.desktop.core.DesktopState
import dev.nucleusframework.composeswiftui.desktop.core.ExternalEditor
import dev.nucleusframework.composeswiftui.desktop.core.SshMacShell
import dev.nucleusframework.composeswiftui.desktop.mcp.McpTools
import java.util.concurrent.Executors

@Composable
fun McpScreen(state: DesktopState) {
    val url = state.mcpUrl ?: "http://127.0.0.1:${state.settings.mcpPort}/mcp"
    var portText by remember(state.settings.mcpPort) { mutableStateOf(state.settings.mcpPort.toString()) }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text("MCP Server for AI Agents", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        Text(
            "Exposes all ${McpTools.all.size} Compose SwiftUI tools over Streamable HTTP (and stdio via the bundled compose-swiftui-mcp CLI launcher) — no IntelliJ required.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Surface(
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.fillMaxWidth().border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(10.dp)),
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                    Column {
                        Text(
                            if (state.mcpUrl != null) "Running at ${state.mcpUrl}" else "Stopped",
                            style = MaterialTheme.typography.titleSmall,
                            color = if (state.mcpUrl != null) StudioTheme.Success else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text("Loopback only (127.0.0.1) with Origin validation.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(
                        checked = state.settings.mcpEnabled,
                        onCheckedChange = { enabled -> state.updateSettings { it.copy(mcpEnabled = enabled) } },
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = portText,
                        onValueChange = { portText = it.filter(Char::isDigit) },
                        label = { Text("Port") },
                        singleLine = true,
                        modifier = Modifier.width(140.dp),
                    )
                    OutlinedButton(onClick = {
                        portText.toIntOrNull()?.let { p -> state.updateSettings { it.copy(mcpPort = p) } }
                    }) { Text("Apply") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        val cmd = "claude mcp add --transport http compose-swiftui $url"
                        state.notify(if (PlatformUtils.copyText(cmd)) "Copied Claude Code HTTP command" else "Copy failed")
                    }) { Text("Copy Claude Code (HTTP)") }
                    OutlinedButton(onClick = {
                        val json = "{\n  \"mcpServers\": {\n    \"compose-swiftui\": {\n      \"httpUrl\": \"$url\"\n    }\n  }\n}"
                        state.notify(if (PlatformUtils.copyText(json)) "Copied mcp.json" else "Copy failed")
                    }) { Text("Copy mcp.json") }
                    OutlinedButton(onClick = {
                        val cmd = "claude mcp add compose-swiftui -- compose-swiftui-mcp"
                        state.notify(if (PlatformUtils.copyText(cmd)) "Copied stdio command" else "Copy failed")
                    }) { Text("Copy stdio CLI") }
                }
            }
        }

        Text("Available tools (${McpTools.all.size})", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.fillMaxWidth().border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(10.dp)),
        ) {
            Column {
                McpTools.all.forEachIndexed { idx, tool ->
                    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp)) {
                        Text(tool.name, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold))
                        Text(
                            tool.description.substringBefore('.').trim() + ".",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (idx < McpTools.all.lastIndex) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            }
        }

        if (state.mcpLogs.isNotEmpty()) {
            Text("Recent activity", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surface,
                contentColor = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.fillMaxWidth().border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(10.dp)),
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    state.mcpLogs.take(20).forEach { entry ->
                        Text(entry, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp))
                    }
                }
            }
        }
    }
}

@Composable
fun SettingsScreen(state: DesktopState) {
    val s = state.settings
    var remoteMac by remember(s.remoteMac) { mutableStateOf(s.remoteMac) }
    var testStatus by remember { mutableStateOf("") }
    var settleText by remember(s.settleMs) { mutableStateOf(s.settleMs.toString()) }
    var typingText by remember(s.typingDelayMs) { mutableStateOf(s.typingDelayMs.toString()) }
    var customEditor by remember(s.customEditorCommand) { mutableStateOf(s.customEditorCommand) }
    var autoRenderMenu by remember { mutableStateOf(false) }
    var editorMenu by remember { mutableStateOf(false) }
    val pool = remember { Executors.newSingleThreadExecutor { Thread(it, "CSUI-SettingsTest").apply { isDaemon = true } } }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text("Settings", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)

        SettingsSection("Simulators in T3 Code") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Switch(checked = s.devicesEnabled, onCheckedChange = { on -> state.updateSettings { it.copy(devicesEnabled = on) } })
                Text(
                    "Shows the simulators of Compose SwiftUI in the Device panel of T3 Code, with the iOS app of the thread's project on them. " +
                        "In T3 Code: Settings › Devices › Add source › Simlock pool, with this address and this token. Studio has to stay open.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (s.devicesEnabled) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(state.devicesUrl ?: "No free port", style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
                OutlinedButton(onClick = { state.notify(if (PlatformUtils.copyText(state.devicesUrl.orEmpty())) "Copied the address" else "Copy failed") }) { Text("Copy address") }
                OutlinedButton(onClick = { state.notify(if (PlatformUtils.copyText(state.settings.devicesToken)) "Copied the token" else "Copy failed") }) { Text("Copy token") }
            }
        }

        // Rendering
        SettingsSection("Rendering") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Auto-render:", style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = { autoRenderMenu = true }) { Text(s.autoRender.label) }
                DropdownMenu(expanded = autoRenderMenu, onDismissRequest = { autoRenderMenu = false }) {
                    AutoRender.entries.forEach { mode ->
                        DropdownMenuItem(text = { Text(mode.label) }, onClick = {
                            state.updateSettings { it.copy(autoRender = mode) }
                            autoRenderMenu = false
                        })
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = settleText,
                    onValueChange = { settleText = it.filter(Char::isDigit) },
                    label = { Text("Settle limit (ms)") },
                    singleLine = true,
                    modifier = Modifier.width(160.dp),
                )
                OutlinedTextField(
                    value = typingText,
                    onValueChange = { typingText = it.filter(Char::isDigit) },
                    label = { Text("Typing delay (ms)") },
                    singleLine = true,
                    modifier = Modifier.width(160.dp),
                )
                OutlinedButton(onClick = {
                    state.updateSettings {
                        it.copy(
                            settleMs = settleText.toIntOrNull() ?: it.settleMs,
                            typingDelayMs = typingText.toIntOrNull() ?: it.typingDelayMs,
                        )
                    }
                    state.notify("Rendering settings saved")
                }) { Text("Save") }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = s.incrementalNative,
                    onCheckedChange = { checked -> state.updateSettings { it.copy(incrementalNative = checked) } },
                )
                Text("Kotlin/Native incremental compilation (faster framework links)", style = MaterialTheme.typography.bodySmall)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = s.configurationCache,
                    onCheckedChange = { checked -> state.updateSettings { it.copy(configurationCache = checked) } },
                )
                Text("Gradle configuration cache", style = MaterialTheme.typography.bodySmall)
            }
        }

        // Remote Mac
        SettingsSection("Remote Mac (SSH + rsync)") {
            Text(
                "Required on Linux and Windows (optional on macOS to offload builds). Use an ~/.ssh/config alias or user@host with key authentication.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = remoteMac,
                onValueChange = { remoteMac = it },
                label = { Text("SSH destination") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = s.remoteMacOnMac,
                    onCheckedChange = { checked -> state.updateSettings { it.copy(remoteMacOnMac = checked) } },
                )
                Text("Use remote Mac even when running on macOS", style = MaterialTheme.typography.bodySmall)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = {
                    state.updateSettings { it.copy(remoteMac = remoteMac) }
                    state.notify("Remote Mac saved")
                }) { Text("Save") }
                OutlinedButton(onClick = {
                    val dest = remoteMac.trim()
                    if (dest.isEmpty()) {
                        testStatus = "Enter an SSH destination first."
                        return@OutlinedButton
                    }
                    testStatus = "Testing $dest…"
                    pool.execute {
                        val res = SshMacShell(dest).check()
                        testStatus = if (res.success) "Connected: macOS ${res.output.trim().replace("\n", ", ")}" else "Failed: ${res.output.trim()}"
                    }
                }) { Text("Test Connection") }
                if (testStatus.isNotBlank()) {
                    Text(testStatus, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }

        // External Editor
        SettingsSection("External Editor (click-to-code)") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Editor:", style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = { editorMenu = true }) { Text(s.externalEditor.label) }
                DropdownMenu(expanded = editorMenu, onDismissRequest = { editorMenu = false }) {
                    ExternalEditor.entries.forEach { ed ->
                        DropdownMenuItem(text = { Text(ed.label) }, onClick = {
                            state.updateSettings { it.copy(externalEditor = ed) }
                            editorMenu = false
                        })
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = customEditor,
                    onValueChange = { customEditor = it },
                    label = { Text("Custom command (optional, e.g. code --goto {file}:{line}:{column})") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(onClick = {
                    state.updateSettings { it.copy(customEditorCommand = customEditor) }
                    state.notify("Editor saved")
                }) { Text("Save") }
            }
        }
    }
}

@Composable
private fun SettingsSection(title: String, content: @Composable () -> Unit) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.fillMaxWidth().border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(10.dp)),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            content()
        }
    }
}

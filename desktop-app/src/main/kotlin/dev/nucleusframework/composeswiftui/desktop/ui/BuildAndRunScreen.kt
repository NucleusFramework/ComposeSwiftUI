package dev.nucleusframework.composeswiftui.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import dev.nucleusframework.composeswiftui.desktop.core.DesktopState
import dev.nucleusframework.composeswiftui.desktop.core.MacHosts
import dev.nucleusframework.composeswiftui.desktop.core.Simulator
import dev.nucleusframework.composeswiftui.desktop.core.Simulators
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun BuildAndRunScreen(state: DesktopState) {
    val root = state.projectRoot
    val firstXcode = state.xcodeProjects.firstOrNull()
    var xcodeProject by remember(firstXcode) {
        mutableStateOf(
            if (firstXcode != null && root != null) firstXcode.relativeToOrNull(root)?.invariantSeparatorsPath ?: firstXcode.path else "",
        )
    }
    var scheme by remember(firstXcode) { mutableStateOf(firstXcode?.nameWithoutExtension.orEmpty()) }
    var config by remember { mutableStateOf("Debug") }
    var simulator by remember { mutableStateOf<Simulator?>(null) }
    var simulators by remember { mutableStateOf(emptyList<Simulator>()) }
    var choosing by remember { mutableStateOf(false) }
    var gradleTasks by remember { mutableStateOf(":shared:compileKotlinIosSimulatorArm64") }
    var gradleArgs by remember { mutableStateOf("") }
    val logState = rememberLazyListState()

    LaunchedEffect(Unit) {
        val shell = MacHosts.shell() ?: return@LaunchedEffect
        simulators = withContext(Dispatchers.IO) { runCatching { Simulators(shell).list() }.getOrDefault(emptyList()) }
    }
    LaunchedEffect(state.buildLogs.size) {
        if (state.buildLogs.isNotEmpty()) logState.animateScrollToItem(state.buildLogs.lastIndex)
    }

    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            // Run iOS App card
            Surface(
                modifier = Modifier.weight(1f).border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(10.dp)),
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surface,
                contentColor = MaterialTheme.colorScheme.onSurface,
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Run iOS App (Xcode)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    OutlinedTextField(
                        value = xcodeProject,
                        onValueChange = { xcodeProject = it },
                        label = { Text(".xcodeproj / .xcworkspace") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(value = scheme, onValueChange = { scheme = it }, label = { Text("Scheme") }, singleLine = true, modifier = Modifier.weight(1f))
                        OutlinedTextField(value = config, onValueChange = { config = it }, label = { Text("Config") }, singleLine = true, modifier = Modifier.width(110.dp))
                    }
                    Box {
                        OutlinedButton(onClick = { choosing = true }, modifier = Modifier.fillMaxWidth()) {
                            Text("Simulator: ${simulator ?: "Xcode's booted one, or its first iPhone"}")
                        }
                        DropdownMenu(expanded = choosing, onDismissRequest = { choosing = false }) {
                            DropdownMenuItem(text = { Text("Xcode's booted one, or its first iPhone") }, onClick = { simulator = null; choosing = false })
                            SimulatorItems(simulators) { simulator = it; choosing = false }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!state.isRunningIosApp) {
                            Button(
                                onClick = { state.runIosApp(xcodeProject, scheme, config, simulator?.udid.orEmpty()) },
                                enabled = root != null && xcodeProject.isNotBlank(),
                            ) {
                                Icon(Icons.Outlined.PlayArrow, null)
                                Spacer(Modifier.width(4.dp))
                                Text("Build & Run")
                            }
                        } else {
                            OutlinedButton(onClick = { state.stopIosApp() }) {
                                Icon(Icons.Outlined.Stop, null)
                                Spacer(Modifier.width(4.dp))
                                Text("Stop")
                            }
                        }
                    }
                }
            }

            // Apple Gradle card
            Surface(
                modifier = Modifier.weight(1f).border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(10.dp)),
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surface,
                contentColor = MaterialTheme.colorScheme.onSurface,
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Apple Gradle Tasks", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    OutlinedTextField(
                        value = gradleTasks,
                        onValueChange = { gradleTasks = it },
                        label = { Text("Task(s), space-separated") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = gradleArgs,
                        onValueChange = { gradleArgs = it },
                        label = { Text("Extra arguments (optional)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        ActionChipButton("iOS Compile") { gradleTasks = ":shared:compileKotlinIosSimulatorArm64" }
                        ActionChipButton("macOS Compile") { gradleTasks = ":shared:compileKotlinMacosArm64" }
                        ActionChipButton("iOS Test") { gradleTasks = ":shared:iosSimulatorArm64Test" }
                    }
                    Button(
                        onClick = {
                            val tasks = gradleTasks.split(Regex("""\s+""")).filter { it.isNotBlank() }
                            val args = gradleArgs.split(Regex("""\s+""")).filter { it.isNotBlank() }
                            state.runAppleGradle(tasks, args)
                        },
                        enabled = root != null && gradleTasks.isNotBlank(),
                    ) {
                        Icon(Icons.Outlined.PlayArrow, null)
                        Spacer(Modifier.width(4.dp))
                        Text("Run Gradle")
                    }
                }
            }
        }

        // Log output
        Surface(
            modifier = Modifier.weight(1f).fillMaxWidth().border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(10.dp)),
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
        ) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("Output", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                    IconButton(onClick = { state.buildLogs.clear() }) {
                        Icon(Icons.Outlined.DeleteOutline, "Clear logs")
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                LazyColumn(
                    state = logState,
                    modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainerLowest).padding(10.dp),
                ) {
                    items(state.buildLogs) { line ->
                        Text(
                            line,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp),
                            color = if ("error:" in line.lowercase() || line.startsWith("ERROR:")) StudioTheme.Danger else MaterialTheme.colorScheme.onBackground,
                        )
                    }
                }
            }
        }
    }
}

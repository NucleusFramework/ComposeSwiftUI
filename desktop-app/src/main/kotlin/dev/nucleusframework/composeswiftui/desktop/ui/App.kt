package dev.nucleusframework.composeswiftui.desktop.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.PhoneIphone
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.TouchApp
import androidx.compose.material.icons.outlined.ViewCarousel
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nucleusframework.composeswiftui.desktop.core.DesktopState
import dev.nucleusframework.composeswiftui.desktop.core.StudioTab
import dev.nucleusframework.window.DecoratedWindowScope
import dev.nucleusframework.window.TitleBarLayoutPolicy
import dev.nucleusframework.window.material.MaterialTitleBar
import kotlinx.coroutines.delay

@Composable
fun DecoratedWindowScope.StudioApp(state: DesktopState) {
    val toast = state.toastMessage
    LaunchedEffect(toast) {
        if (toast != null) {
            delay(3500)
            if (state.toastMessage == toast) state.toastMessage = null
        }
    }

    // Root Surface ensures LocalContentColor matches the active dark/light scheme everywhere (never defaults to black).
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
        contentColor = MaterialTheme.colorScheme.onBackground,
    ) {
        Column(Modifier.fillMaxSize()) {
        MaterialTitleBar(
            layoutPolicy = TitleBarLayoutPolicy.FillCenter,
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "Compose SwiftUI Studio",
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    maxLines = 1,
                )
                state.projectRoot?.let { root ->
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    ) {
                        Text(
                            root.name,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Spacer(Modifier.weight(1f))
                if (state.isRendering) {
                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                    Text(
                        state.renderStep.ifEmpty { "Rendering…" },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                // Live MCP badge
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = if (state.mcpUrl != null) StudioTheme.Success.copy(alpha = 0.2f) else MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.clip(RoundedCornerShape(999.dp)).clickable { state.activeTab = StudioTab.MCP },
                ) {
                    Row(
                        Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Box(
                            Modifier.size(7.dp).clip(CircleShape)
                                .background(if (state.mcpUrl != null) StudioTheme.Success else MaterialTheme.colorScheme.onSurfaceVariant),
                        )
                        Text(
                            if (state.mcpUrl != null) "MCP :${state.mcpServer.port}" else "MCP off",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
                IconButton(
                    onClick = { PlatformUtils.pickFolder()?.let(state::openProject) },
                    modifier = Modifier.size(28.dp),
                ) {
                    Icon(Icons.Outlined.FolderOpen, contentDescription = "Open project", modifier = Modifier.size(16.dp))
                }
                IconButton(
                    onClick = { state.rescanProject() },
                    modifier = Modifier.size(28.dp),
                ) {
                    Icon(Icons.Outlined.Refresh, contentDescription = "Rescan project", modifier = Modifier.size(16.dp))
                }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        Row(Modifier.weight(1f).fillMaxWidth()) {
            NavRail(state)
            VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Box(Modifier.weight(1f).fillMaxHeight()) {
                when (state.activeTab) {
                    StudioTab.PREVIEWS -> PreviewsScreen(state)
                    StudioTab.INTERACTIVE -> InteractiveScreen(state)
                    StudioTab.SIMULATOR -> SimulatorScreen(state)
                    StudioTab.BUILDS -> BuildAndRunScreen(state)
                    StudioTab.MCP -> McpScreen(state)
                    StudioTab.SETTINGS -> SettingsScreen(state)
                }
                if (toast != null) {
                    Surface(
                        modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                        tonalElevation = 6.dp,
                        shadowElevation = 6.dp,
                    ) {
                        Text(
                            toast,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }
        }
    }
    }
}

@Composable
private fun NavRail(state: DesktopState) {
    Column(
        Modifier.width(72.dp).fillMaxHeight().background(MaterialTheme.colorScheme.surface).padding(vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        RailItem(StudioTab.PREVIEWS, Icons.Outlined.ViewCarousel, state)
        RailItem(StudioTab.INTERACTIVE, Icons.Outlined.TouchApp, state)
        RailItem(StudioTab.SIMULATOR, Icons.Outlined.PhoneIphone, state)
        RailItem(StudioTab.BUILDS, Icons.Outlined.Build, state)
        Spacer(Modifier.weight(1f))
        RailItem(StudioTab.MCP, Icons.Outlined.Hub, state)
        RailItem(StudioTab.SETTINGS, Icons.Outlined.Settings, state)
    }
}

@Composable
private fun RailItem(tab: StudioTab, icon: ImageVector, state: DesktopState) {
    val selected = state.activeTab == tab
    val bg = if (selected) MaterialTheme.colorScheme.primaryContainer else androidx.compose.ui.graphics.Color.Transparent
    val fg = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
    Column(
        modifier = Modifier
            .width(60.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(bg)
            .clickable { state.activeTab = tab }
            .padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Icon(icon, contentDescription = tab.label, tint = fg, modifier = Modifier.size(20.dp))
        Text(
            tab.label.substringBefore(" "),
            fontSize = 10.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = fg,
            maxLines = 1,
        )
    }
}

@Composable
internal fun ActionChipButton(label: String, icon: ImageVector = Icons.Outlined.PlayArrow, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .clickable(onClick = onClick),
    ) {
        Row(
            Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(14.dp))
            Text(label, style = MaterialTheme.typography.labelSmall, maxLines = 1)
        }
    }
}

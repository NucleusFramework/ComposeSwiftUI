package dev.nucleusframework.composeswiftui.desktop.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChevronLeft
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material.icons.outlined.TouchApp
import androidx.compose.material.icons.outlined.ViewAgenda
import androidx.compose.material.icons.outlined.ViewCarousel
import androidx.compose.material.icons.outlined.ZoomIn
import androidx.compose.material.icons.outlined.ZoomOut
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nucleusframework.composeswiftui.analysis.PreviewReport
import dev.nucleusframework.composeswiftui.desktop.core.DesktopState
import dev.nucleusframework.composeswiftui.desktop.core.LayoutNode
import dev.nucleusframework.composeswiftui.desktop.core.PreviewAgent
import dev.nucleusframework.composeswiftui.desktop.core.PreviewFiles
import dev.nucleusframework.composeswiftui.desktop.core.PreviewLayout
import dev.nucleusframework.composeswiftui.desktop.core.PreviewLayoutData
import dev.nucleusframework.composeswiftui.desktop.core.RenderedPreview
import dev.nucleusframework.composeswiftui.desktop.core.ResolvedCall
import dev.nucleusframework.composeswiftui.desktop.core.SourceNavigator
import dev.nucleusframework.composeswiftui.desktop.ui.PlatformUtils.toImageBitmap
import java.io.File

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PreviewsScreen(state: DesktopState) {
    val root = state.projectRoot
    if (root == null) {
        EmptyProjectState(state)
        return
    }

    Row(Modifier.fillMaxSize()) {
        // File sidebar
        Column(Modifier.width(248.dp).fillMaxHeight().background(MaterialTheme.colorScheme.surface)) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("Preview files", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(
                    "${state.previewFiles.size}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            if (state.previewFiles.isEmpty()) {
                Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.Center) {
                    Text(
                        "No @Preview files found yet in ${root.name}.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                LazyColumn(Modifier.fillMaxSize().padding(6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    items(state.previewFiles) { file ->
                        val selected = state.selectedFile?.canonicalPath == file.canonicalPath
                        val rel = file.relativeToOrNull(root)?.invariantSeparatorsPath ?: file.name
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(6.dp))
                                .background(if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
                                .clickable { state.selectFile(file) }
                                .padding(horizontal = 10.dp, vertical = 7.dp),
                        ) {
                                Text(
                                    file.name,
                                    style = MaterialTheme.typography.bodySmall.copy(fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal),
                                    color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    rel.substringBeforeLast('/', ""),
                                    fontSize = 10.sp,
                                    color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f) else MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                        }
                    }
                }
            }
        }
        VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        // Main preview canvas
        Column(Modifier.weight(1f).fillMaxHeight()) {
            val previews = state.renderedPreviews.filter { p ->
                val groupOk = state.selectedGroup == null || p.group == state.selectedGroup
                val queryOk = state.searchQuery.isBlank() ||
                    p.title.contains(state.searchQuery, ignoreCase = true) ||
                    p.id.contains(state.searchQuery, ignoreCase = true)
                groupOk && queryOk
            }
            val groups = state.renderedPreviews.map { it.group }.filter { it.isNotBlank() }.distinct().sorted()

            // Toolbar
            Row(
                Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = { state.renderSelectedFile() },
                    enabled = !state.isRendering && state.selectedFile != null,
                ) {
                    Icon(Icons.Outlined.Refresh, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Render file")
                }
                OutlinedButton(
                    onClick = { state.renderAllInModule() },
                    enabled = !state.isRendering && state.selectedModule != null,
                ) {
                    Text("Render module")
                }
                if (state.isOutOfDate) {
                    Surface(shape = RoundedCornerShape(6.dp), color = StudioTheme.Warning.copy(alpha = 0.2f)) {
                        Text(
                            "Out of date",
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = StudioTheme.Warning,
                        )
                    }
                } else if (state.lastRenderSummary.isNotBlank()) {
                    Text(state.lastRenderSummary, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(Modifier.weight(1f))
                Box(
                    modifier = Modifier
                        .width(160.dp)
                        .height(32.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerLowest)
                        .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(6.dp))
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (state.searchQuery.isEmpty()) {
                        Text("Filter…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    BasicTextField(
                        value = state.searchQuery,
                        onValueChange = { state.searchQuery = it },
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodySmall.copy(color = MaterialTheme.colorScheme.onSurface),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                IconButton(onClick = { state.zoom = (state.zoom - 0.1f).coerceAtLeast(0.25f) }, modifier = Modifier.size(30.dp)) {
                    Icon(Icons.Outlined.ZoomOut, "Zoom out", modifier = Modifier.size(18.dp))
                }
                Text("${(state.zoom * 100).toInt()}%", style = MaterialTheme.typography.labelSmall)
                IconButton(onClick = { state.zoom = (state.zoom + 0.1f).coerceAtMost(2.0f) }, modifier = Modifier.size(30.dp)) {
                    Icon(Icons.Outlined.ZoomIn, "Zoom in", modifier = Modifier.size(18.dp))
                }
                LayoutIconButton(PreviewLayout.LIST, Icons.Outlined.ViewAgenda, state)
                LayoutIconButton(PreviewLayout.GRID, Icons.Outlined.GridView, state)
                LayoutIconButton(PreviewLayout.GALLERY, Icons.Outlined.ViewCarousel, state)
            }
            if (groups.isNotEmpty()) {
                Row(
                    Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface)
                        .horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    FilterChip(
                        selected = state.selectedGroup == null,
                        onClick = { state.selectedGroup = null },
                        label = { Text("All") },
                    )
                    for (group in groups) {
                        FilterChip(
                            selected = state.selectedGroup == group,
                            onClick = { state.selectedGroup = if (state.selectedGroup == group) null else group },
                            label = { Text(group) },
                        )
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            // Compiler errors banner
            if (state.problems.isNotEmpty()) {
                Column(
                    Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.errorContainer).padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        "Build errors (${state.problems.size})",
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                    for (problem in state.problems.take(10)) {
                        val loc = problem.path?.let { "$it:${problem.line}" }
                        Text(
                            if (loc != null) "$loc — ${problem.message}" else problem.message,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = if (problem.path != null) {
                                Modifier.clickable { SourceNavigator.openInEditor(File(problem.path), problem.line.coerceAtLeast(1), problem.column.coerceAtLeast(1)) }
                            } else {
                                Modifier
                            },
                        )
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }

            // Content area
            val module = state.selectedModule
            if (previews.isEmpty() || module == null) {
                Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            if (state.selectedFile != null) "No rendered previews for ${state.selectedFile!!.name} yet." else "Select a preview file.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (state.selectedFile != null) {
                            Button(onClick = { state.renderSelectedFile() }, enabled = !state.isRendering) {
                                Text("Render now")
                            }
                        }
                    }
                }
            } else {
                val layout = state.settings.layout
                when (layout) {
                    PreviewLayout.GALLERY -> {
                        val safeIdx = state.galleryIndex.coerceIn(0, previews.lastIndex)
                        Column(Modifier.fillMaxSize()) {
                            Row(
                                Modifier.fillMaxWidth().padding(8.dp),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                IconButton(onClick = { state.galleryIndex = (safeIdx - 1).coerceAtLeast(0) }, enabled = safeIdx > 0) {
                                    Icon(Icons.Outlined.ChevronLeft, "Previous")
                                }
                                Text("${safeIdx + 1} / ${previews.size} — ${previews[safeIdx].title}", style = MaterialTheme.typography.bodySmall)
                                IconButton(onClick = { state.galleryIndex = (safeIdx + 1).coerceAtMost(previews.lastIndex) }, enabled = safeIdx < previews.lastIndex) {
                                    Icon(Icons.Outlined.ChevronRight, "Next")
                                }
                            }
                            Box(
                                Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
                                contentAlignment = Alignment.TopCenter,
                            ) {
                                PreviewCard(previews[safeIdx], module.previewsDir, state)
                            }
                        }
                    }
                    PreviewLayout.GRID -> {
                        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(16.dp),
                                verticalArrangement = Arrangement.spacedBy(16.dp),
                            ) {
                                for (preview in previews) {
                                    PreviewCard(preview, module.previewsDir, state)
                                }
                            }
                        }
                    }
                    PreviewLayout.LIST -> {
                        LazyColumn(
                            Modifier.fillMaxSize().padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            items(previews, key = { it.key }) { preview ->
                                PreviewCard(preview, module.previewsDir, state)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyProjectState(state: DesktopState) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.width(460.dp),
        ) {
            Text("Compose SwiftUI Studio", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
            Text(
                "Open a Kotlin Multiplatform / Compose SwiftUI project to render real SwiftUI @Preview composables, run the iOS simulator, build Apple targets, and expose all 9 MCP tools to coding agents.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(onClick = { PlatformUtils.pickFolder()?.let(state::openProject) }) {
                Icon(Icons.Outlined.FolderOpen, null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Open project folder…")
            }
            if (state.settings.recentProjects.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text("Recent projects", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (path in state.settings.recentProjects.take(6)) {
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = MaterialTheme.colorScheme.surface,
                            contentColor = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.fillMaxWidth().border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(6.dp)).clip(RoundedCornerShape(6.dp)).clickable {
                                state.openProject(File(path))
                            },
                        ) {
                            Text(path, modifier = Modifier.padding(10.dp), style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LayoutIconButton(target: PreviewLayout, icon: androidx.compose.ui.graphics.vector.ImageVector, state: DesktopState) {
    val active = state.settings.layout == target
    IconButton(
        onClick = { state.updateSettings { it.copy(layout = target) } },
        modifier = Modifier.size(30.dp)
            .clip(RoundedCornerShape(6.dp))
            .background(if (active) MaterialTheme.colorScheme.primaryContainer else Color.Transparent),
    ) {
        Icon(icon, target.label, modifier = Modifier.size(18.dp), tint = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun PreviewCard(preview: RenderedPreview, previewsDir: File, state: DesktopState) {
    val imageFile = preview.file?.let { File(previewsDir, it) }?.takeIf(File::isFile)
    val buffered = remember(imageFile?.path, imageFile?.lastModified(), imageFile?.length()) {
        imageFile?.let(PreviewFiles::image)
    }
    val bitmap = remember(buffered) { buffered?.toImageBitmap() }
    val layoutFile = File(previewsDir, "${preview.key}.layout.json")
    val layoutData = remember(layoutFile.path, layoutFile.lastModified()) { PreviewLayoutData.read(layoutFile) }
    var hovered by remember { mutableStateOf<Pair<LayoutNode, ResolvedCall>?>(null) }
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    val showInspector = state.showInspectorForKey == preview.key

    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier.border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(10.dp)),
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(preview.title, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Medium), maxLines = 1)
                if (preview.width > 0 && preview.height > 0) {
                    Text(
                        "${preview.width}×${preview.height} pt",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (preview.device.isNotBlank()) {
                    Text(preview.device, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (preview.milliseconds > 0) {
                    Text("${preview.milliseconds} ms", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

            if (preview.error != null) {
                Surface(shape = RoundedCornerShape(6.dp), color = MaterialTheme.colorScheme.errorContainer) {
                    Text(
                        preview.error,
                        modifier = Modifier.padding(10.dp),
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
            } else if (bitmap != null) {
                val targetWidth = (preview.width.takeIf { it > 0 } ?: (bitmap.width / 2)).toFloat() * state.zoom
                val targetHeight = (preview.height.takeIf { it > 0 } ?: (bitmap.height / 2)).toFloat() * state.zoom
                Box(
                    Modifier
                        .width(targetWidth.dp)
                        .height(targetHeight.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(6.dp))
                        .onSizeChanged { canvasSize = it }
                        .onPointerEvent(PointerEventType.Move) { event ->
                            val pos = event.changes.firstOrNull()?.position ?: return@onPointerEvent
                            val nav = state.navigator
                            if (layoutData != null && nav != null && canvasSize.width > 0 && canvasSize.height > 0) {
                                val px = pos.x / canvasSize.width * layoutData.width
                                val py = pos.y / canvasSize.height * layoutData.height
                                hovered = layoutData.nodeAt(px, py, nav)
                            }
                        }
                        .onPointerEvent(PointerEventType.Exit) { hovered = null }
                        .onPointerEvent(PointerEventType.Press) {
                            hovered?.let { (_, resolved) ->
                                state.navigator?.open(resolved)
                            }
                        },
                ) {
                    Image(bitmap, contentDescription = preview.title, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
                    val h = hovered
                    if (h != null && layoutData != null && canvasSize.width > 0 && canvasSize.height > 0) {
                        val sx = canvasSize.width / layoutData.width.toFloat()
                        val sy = canvasSize.height / layoutData.height.toFloat()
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
                        Surface(
                            modifier = Modifier.align(Alignment.TopStart).padding(6.dp),
                            shape = RoundedCornerShape(4.dp),
                            color = StudioTheme.Accent,
                        ) {
                            Text(
                                h.second.label,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                fontSize = 10.sp,
                                color = Color.White,
                            )
                        }
                    }
                }
            }

            // Action row
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                ActionChipButton("Interactive", Icons.Outlined.TouchApp) { state.startInteractive(preview) }
                ActionChipButton("Run", Icons.Outlined.PlayArrow) { state.runPreviewOnDevice(preview) }
                ActionChipButton("Re-render", Icons.Outlined.Refresh) { state.renderSingle(preview) }
                if (preview.source.isNotBlank()) {
                    ActionChipButton("Code", Icons.Outlined.Code) {
                        SourceNavigator.openInEditor(File(preview.source), 1, 1)
                    }
                }
                if (imageFile != null) {
                    ActionChipButton("Copy", Icons.Outlined.ContentCopy) {
                        state.notify(if (PlatformUtils.copyImageFile(imageFile)) "Image copied" else "Copy failed")
                    }
                    ActionChipButton("Save", Icons.Outlined.Save) {
                        val dest = PlatformUtils.pickSavePng("${preview.key}.png")
                        if (dest != null) {
                            imageFile.copyTo(dest, overwrite = true)
                            state.notify("Saved ${dest.name}")
                        }
                    }
                }
                if (imageFile != null || layoutData != null) {
                    ActionChipButton("Inspect", Icons.Outlined.Info) {
                        state.showInspectorForKey = if (showInspector) null else preview.key
                    }
                }
            }

            if (showInspector && imageFile != null) {
                val reportText = remember(imageFile.path, imageFile.lastModified(), layoutFile.lastModified()) {
                    val tree = PreviewAgent.layoutTree(layoutFile)
                    val analysis = PreviewReport.analyze(imageFile, tree, expected = null, comparisonImage = null)
                    PreviewReport.markdown(preview.title, preview.key, imageFile, preview.error, analysis, includeTree = true)
                }
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLowest,
                    contentColor = MaterialTheme.colorScheme.onSurface,
                ) {
                    Text(
                        reportText,
                        modifier = Modifier.padding(10.dp).fillMaxWidth(),
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 11.sp),
                    )
                }
            }
        }
    }
}

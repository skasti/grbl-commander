package no.grblcommander.desktop.ui.components.dialogs

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.time.toJavaInstant
import no.grblcommander.filesystem.File
import no.grblcommander.filesystem.FileSystemEntry
import no.grblcommander.filesystem.Folder

@Composable
internal fun FileExplorerContent(
    source: String?,
    path: List<String>,
    root: ExplorerFolder?,
    current: ExplorerFolder?,
    treeScroll: LazyListState?,
    showEntries: Boolean,
    status: String,
    notice: String?,
    onVisit: (ExplorerFolder) -> Unit,
    onToggle: (ExplorerFolder) -> Unit,
    onSelect: (File) -> Unit,
) {
    Surface(modifier = Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("File Explorer", style = MaterialTheme.typography.titleLarge)
            Text(
                text = (listOfNotNull(source) + path).joinToString(" › ").ifEmpty { "File sources" },
                style = MaterialTheme.typography.titleSmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            HorizontalDivider()
            Row(Modifier.weight(1f).fillMaxWidth()) {
                Column(Modifier.weight(0.32f).fillMaxHeight().padding(end = 8.dp)) {
                    Text("Folders", Modifier.padding(8.dp), style = MaterialTheme.typography.labelLarge)
                    HorizontalDivider()
                    if (root != null && treeScroll != null) {
                        key(root) {
                            FolderTree(root, source.orEmpty(), current, treeScroll, onVisit, onToggle)
                        }
                    }
                }
                VerticalDivider()
                Column(Modifier.weight(0.68f).fillMaxHeight().padding(start = 8.dp)) {
                    DetailColumns("Name", "Type", "Bytes", "Modified", heading = true)
                    HorizontalDivider()
                    if (current != null && showEntries) {
                        key(current) {
                            EntryList(current, onVisit, onSelect)
                        }
                    }
                }
            }
            HorizontalDivider()
            Text(
                status, style = MaterialTheme.typography.bodyMedium,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            if (!notice.isNullOrBlank()) {
                Text(notice, color = MaterialTheme.colorScheme.error, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

private data class TreeRow(val node: ExplorerFolder, val depth: Int)

private fun visibleTree(root: ExplorerFolder): List<TreeRow> = buildList {
    val pending = ArrayDeque<TreeRow>()
    pending.addLast(TreeRow(root, 0))
    while (pending.isNotEmpty()) {
        val row = pending.removeLast()
        add(row)
        if (row.node.expanded) {
            row.node.children.asReversed().forEach { child -> pending.addLast(TreeRow(child, row.depth + 1)) }
        }
    }
}

@Composable
private fun FolderTree(
    root: ExplorerFolder,
    label: String,
    current: ExplorerFolder?,
    scroll: LazyListState,
    onVisit: (ExplorerFolder) -> Unit,
    onToggle: (ExplorerFolder) -> Unit,
) {
    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            Modifier.fillMaxSize().padding(end = 12.dp).testTag("folder-tree").withLookupDiagnostics("folder tree"),
            state = scroll,
        ) {
            items(visibleTree(root), key = { it.node }) { row ->
                val node = row.node
                val name = if (node === root) label else node.folder.name
                val canExpand = node.entries == null || node.children.isNotEmpty()
                val selected = current === node
                Row(
                    Modifier.fillMaxWidth().background(rowColor(selected))
                        .padding(start = (row.depth.coerceAtMost(6) * 12).dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier.size(40.dp).then(
                            if (canExpand) Modifier.clickable(role = Role.Button) { onToggle(node) }.semantics {
                                contentDescription = if (node.expanded) "Collapse $name" else "Expand $name"
                            } else Modifier,
                        ),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (canExpand) Text(if (node.expanded) "▾" else "▸")
                    }
                    Row(
                        Modifier.weight(1f).heightIn(min = 44.dp).selectable(selected) { onVisit(node) }
                            .padding(end = 4.dp).testTag("tree-$name"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        EntryIcon(folder = true)
                        Cell(name, Modifier.weight(1f))
                    }
                }
            }
        }
        VerticalScrollbar(rememberScrollbarAdapter(scroll), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
    }
}

@Composable
private fun EntryList(
    current: ExplorerFolder,
    onVisit: (ExplorerFolder) -> Unit,
    onSelect: (File) -> Unit,
) {
    val entries = current.entries.orEmpty()
    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            Modifier.fillMaxSize().padding(end = 12.dp).testTag("folder-entries").withLookupDiagnostics("folder entries"),
            state = current.scroll,
        ) {
            items(entries, key = { Pair(it is Folder, it.name) }) { entry ->
                val isFolder = entry is Folder
                val selected = entry is File && current.selectedFile === entry
                DetailColumns(
                    name = entry.name,
                    type = entry.kind(),
                    size = (entry as? File)?.size?.toString().orEmpty(),
                    modified = entry.modifiedAt?.let { dateFormat.format(it.toJavaInstant()) }.orEmpty(),
                    folder = isFolder,
                    modifier = Modifier.background(rowColor(selected)).selectable(selected, role = Role.Button) {
                        when (entry) {
                            is File -> onSelect(entry)
                            is Folder -> current.children.firstOrNull { it.folder.name == entry.name }?.let(onVisit)
                        }
                    }.testTag("entry-${entry.name}"),
                )
            }
        }
        VerticalScrollbar(rememberScrollbarAdapter(current.scroll), Modifier.align(Alignment.CenterEnd).fillMaxHeight())
    }
}

// LazyColumn resolves item indices during measurement, before calling item content.
private fun Modifier.withLookupDiagnostics(listName: String): Modifier = layout { measurable, constraints ->
    val list = try {
        measurable.measure(constraints)
    } catch (failure: IndexOutOfBoundsException) {
        throw IllegalStateException(
            "Looking up an item in the File Explorer $listName failed: ${failure.message}",
            failure,
        )
    }
    layout(list.width, list.height) { list.placeRelative(0, 0) }
}

@Composable
private fun DetailColumns(
    name: String,
    type: String,
    size: String,
    modified: String,
    modifier: Modifier = Modifier,
    heading: Boolean = false,
    folder: Boolean = false,
) {
    Row(
        modifier.fillMaxWidth().heightIn(min = 44.dp)
            .padding(start = 8.dp, end = if (heading) 20.dp else 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!heading) EntryIcon(folder)
            Cell(name, Modifier.weight(1f), heading)
        }
        Cell(type, Modifier.width(64.dp), heading)
        Cell(size, Modifier.width(76.dp), heading, TextAlign.End)
        Cell(modified, Modifier.width(160.dp), heading)
    }
}

@Composable
private fun Cell(text: String, modifier: Modifier, heading: Boolean = false, align: TextAlign = TextAlign.Start) {
    Text(
        text, modifier,
        style = if (heading) MaterialTheme.typography.labelLarge else MaterialTheme.typography.bodyMedium,
        textAlign = align,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun rowColor(selected: Boolean) = if (selected) MaterialTheme.colorScheme.secondaryContainer
    else MaterialTheme.colorScheme.surface

@Composable
private fun EntryIcon(folder: Boolean) {
    val color = if (folder) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    Canvas(Modifier.size(16.dp)) {
        val unit = size.width / 16
        if (folder) {
            drawRect(color, Offset(unit, 3 * unit), Size(6 * unit, 3 * unit))
            drawRect(color, Offset(unit, 5 * unit), Size(14 * unit, 8 * unit))
        } else {
            drawRect(color, Offset(3 * unit, unit), Size(10 * unit, 14 * unit), style = Stroke(unit))
            drawLine(color, Offset(5 * unit, 6 * unit), Offset(11 * unit, 6 * unit), unit)
            drawLine(color, Offset(5 * unit, 9 * unit), Offset(11 * unit, 9 * unit), unit)
        }
    }
}

private fun FileSystemEntry.kind(): String = when (this) {
    is Folder -> "Folder"
    is File -> extension.value.takeIf(String::isNotEmpty)?.uppercase() ?: "File"
}

private val dateFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault())

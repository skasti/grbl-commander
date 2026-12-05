package no.grblcommander.desktop.ui.components.dialogs

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateSetOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import no.grblcommander.core.filesystem.NativeRootConfiguration
import no.grblcommander.desktop.ui.navigation.BottomSoftKeySlot
import no.grblcommander.desktop.ui.navigation.RightSoftKeySlot
import no.grblcommander.desktop.ui.navigation.Screen
import no.grblcommander.desktop.ui.navigation.SoftKeyDefinition
import no.grblcommander.filesystem.File
import no.grblcommander.filesystem.FileSystemEntry
import no.grblcommander.filesystem.Folder

/** A workspace dialog that lets its caller choose a readable file. */
class FileExplorer(
    private val loadNativeRoots: suspend () -> List<NativeRootConfiguration>,
    private val controllerRoot: StateFlow<Folder?> = MutableStateFlow(null),
) : Screen<File?>(null) {
    private data class Source(val label: String, val resolve: suspend () -> Folder)

    private val sources = arrayOfNulls<Source>(4)
    private val browsers = arrayOfNulls<Browser>(4)
    private val unavailableNativeSlots = mutableStateSetOf<Int>()
    private var rightDefinitions by mutableStateOf(sourceKeys())
    override val rightKeys get() = rightDefinitions

    private var slot by mutableStateOf<Int?>(null)
    private var browser by mutableStateOf<Browser?>(null)
    private var loadingSettings by mutableStateOf(true)
    private var settingsError by mutableStateOf<String?>(null)
    private var settingsAttempt by mutableStateOf(0)
    private var request by mutableStateOf(0)
    private var loading by mutableStateOf(false)
    private var error by mutableStateOf<String?>(null)
    private var sourceNotice by mutableStateOf<String?>(null)

    override val bottomKeys = mapOf(
        BottomSoftKeySlot.F1 to SoftKeyDefinition(
            "Open", enabled = { selectedFile() != null }, action = { selectedFile()?.let { finish(it) } },
            repeatable = false,
        ),
        BottomSoftKeySlot.F5 to SoftKeyDefinition(
            "Refresh",
            enabled = { !loadingSettings && (slot != null || settingsError != null || unavailableNativeSlots.isNotEmpty()) },
            action = ::refresh,
            repeatable = false,
        ),
        BottomSoftKeySlot.F8 to SoftKeyDefinition("Cancel", action = { finish(null) }, repeatable = false),
    )

    private fun sourceKeys() = RightSoftKeySlot.entries.take(4).mapIndexed { index, key ->
        key to SoftKeyDefinition(
            sources[index]?.label ?: if (index == 0) "Controller SD" else "Native $index",
            enabled = { sourceAvailable(index) },
            active = { slot == index },
            action = { if (slot != index) activate(index) },
        )
    }.toMap()

    private fun activate(index: Int?) {
        slot = index
        browser = index?.let { browsers[it] }
        startListing()
    }

    private fun startListing() {
        request++
        loading = slot != null
        error = null
    }

    private fun selectFolder(node: ExplorerFolder) {
        val current = browser ?: return
        if (current.current === node && error == null) return
        generateSequence(node) { it.parent }.forEach { it.expanded = true }
        current.current = node
        startListing()
    }

    private fun refresh() {
        if (settingsError != null) settingsAttempt++
        unavailableNativeSlots.clear()
        val index = slot
        if (index == null) {
            activate(firstSource())
            return
        }
        val current = browser
        if (error != null && current != null && current.current === current.root) {
            browsers[index] = null
            browser = null
        }
        startListing()
    }

    private fun selectedFile(): File? {
        if (loading || error != null || (slot == 0 && controllerRoot.value !== browser?.root?.folder)) return null
        return browser?.current?.selectedFile?.takeIf { it.permissions.read }
    }

    private fun updateController(folder: Folder?) {
        sources[0] = folder?.let { Source("Controller SD") { it } }
        if (folder != null) sourceNotice = null
        browsers[0] = null
        rightDefinitions = sourceKeys()
        if (slot == 0) {
            sourceNotice = if (folder == null) "Controller storage is unavailable." else null
            activate(if (folder == null) firstSource() else 0)
        } else if (slot == null && !loadingSettings && folder != null) {
            activate(0)
        }
    }

    private fun sourceAvailable(index: Int): Boolean =
        sources[index] != null && if (index == 0) controllerRoot.value != null else index !in unavailableNativeSlots

    private fun firstSource(): Int? = sources.indices.firstOrNull(::sourceAvailable)

    @Composable
    override fun Content() {
        val controller by controllerRoot.collectAsState()
        LaunchedEffect(controller) { updateController(controller) }
        LaunchedEffect(settingsAttempt) {
            loadingSettings = true
            settingsError = null
            try {
                loadNativeRoots().forEach { configuration ->
                    sources[configuration.slot] = Source(configuration.label, configuration::folder)
                }
                rightDefinitions = sourceKeys()
            } catch (failure: Exception) {
                ensureActive()
                settingsError = "Could not load native roots. ${failure.detail()}"
            } finally {
                loadingSettings = false
            }
            if (slot == null) activate(firstSource())
        }
        val listingRequest = request
        LaunchedEffect(listingRequest) {
            val index = slot ?: return@LaunchedEffect
            val source = sources[index] ?: return@LaunchedEffect
            try {
                val currentBrowser = browser ?: Browser(ExplorerFolder(source.resolve()))
                ensureActive()
                if (listingRequest != request || !isCurrentSource(index, currentBrowser)) return@LaunchedEffect
                browser = currentBrowser
                browsers[index] = currentBrowser
                val current = currentBrowser.current
                val folder = current.folder
                val entries = withContext(Dispatchers.Default) {
                    check(folder.permissions.read) { "Permission denied." }
                    folder.list().sortedWith(entryOrder)
                }
                if (listingRequest != request || !isCurrentSource(index, currentBrowser)) return@LaunchedEffect
                current.update(entries)
                loading = false
            } catch (failure: Exception) {
                ensureActive()
                if (listingRequest != request || source !== sources[index]) return@LaunchedEffect
                val failedChild = browser?.current?.takeIf { it.parent != null }
                if (index != 0 && failedChild == null) unavailableNativeSlots.add(index)
                error = "Could not open ${failedChild?.folder?.name ?: source.label}. ${failure.detail()}"
                loading = false
            }
        }

        val current = browser
        val currentFolder = current?.current
        val path = currentFolder?.let { node ->
            generateSequence(node) { it.parent }.toList().asReversed().drop(1).map { it.folder.name }
        }.orEmpty()
        val count = currentFolder?.entries.orEmpty().size
        val itemCount = if (count == 1) "1 item" else "$count items"
        val selected = currentFolder?.selectedFile
        val status = when {
            loadingSettings && slot == null -> "Loading root settings…"
            loading -> "Loading folder…"
            error != null -> error
            slot == null -> settingsError ?: sourceNotice ?: "No file sources available."
            selected != null && !selected.permissions.read -> "Cannot open ${selected.name}. Permission denied."
            selected != null -> "$itemCount · Selected ${selected.name}"
            count == 0 -> "Folder is empty."
            else -> itemCount
        }
        FileExplorerContent(
            source = slot?.let { sources[it]?.label },
            path = path,
            root = current?.root,
            current = currentFolder,
            treeScroll = current?.treeScroll,
            showEntries = error == null,
            status = status.orEmpty(),
            notice = if (slot == null) null else listOfNotNull(sourceNotice, settingsError).joinToString(" "),
            onVisit = ::selectFolder,
            onToggle = { node ->
                node.expanded = !node.expanded
                if (node.expanded && node.entries == null) selectFolder(node)
            },
            onSelect = {
                if (!loading && browser?.current === currentFolder) currentFolder?.selectedFile = it
            },
        )
    }

    private fun isCurrentSource(index: Int, current: Browser): Boolean =
        index != 0 || controllerRoot.value === current.root.folder

    private class Browser(val root: ExplorerFolder) {
        var current by mutableStateOf(root)
        val treeScroll = LazyListState()
    }
}

private val entryOrder = compareBy<FileSystemEntry> { it is File }
    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
    .thenBy { it.name }

private fun Exception.detail(): String = localizedMessage?.takeIf(String::isNotBlank) ?: javaClass.simpleName

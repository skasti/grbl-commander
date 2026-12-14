package no.grblcommander.desktop.ui.components.dialogs

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateSetOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.withContext
import no.grblcommander.desktop.ui.navigation.BottomSoftKeySlot
import no.grblcommander.desktop.ui.navigation.RightSoftKeySlot
import no.grblcommander.desktop.ui.navigation.Screen
import no.grblcommander.desktop.ui.navigation.SoftKeyDefinition
import no.grblcommander.filesystem.File
import no.grblcommander.filesystem.FileSystemEntry
import no.grblcommander.filesystem.Folder

/** A workspace dialog that lets its caller choose a readable file or the current writable folder. Null roots leave their slot empty. */
class FileExplorer(
    private val roots: Flow<List<Folder?>> = flowOf(emptyList()),
    private val chooseFolder: Boolean = false,
    private val autoSelect: (Int) -> Boolean = { true },
    private val loadRoots: suspend () -> Unit = {},
) : Screen<FileSystemEntry?>(null) {
    private val sources = arrayOfNulls<Folder>(4)
    private val browsers = arrayOfNulls<Browser>(4)
    private val unavailableSlots = mutableStateSetOf<Int>()
    private var rightDefinitions by mutableStateOf(sourceKeys())
    override val rightKeys get() = rightDefinitions

    private var slot by mutableStateOf<Int?>(null)
    private var browser by mutableStateOf<Browser?>(null)
    private var loadingRoots by mutableStateOf(true)
    private var rootLoadError by mutableStateOf<String?>(null)
    private var rootsAttempt by mutableStateOf(0)
    private var request by mutableStateOf(0)
    private var loading by mutableStateOf(false)
    private var error by mutableStateOf<String?>(null)
    private var sourceNotice by mutableStateOf<String?>(null)

    override val bottomKeys = mapOf(
        BottomSoftKeySlot.F1 to SoftKeyDefinition(
            if (chooseFolder) "Use folder" else "Open",
            enabled = { selection() != null }, action = { selection()?.let { finish(it) } },
            repeatable = false,
        ),
        BottomSoftKeySlot.F5 to SoftKeyDefinition(
            "Refresh",
            enabled = { !loadingRoots && (slot != null || rootLoadError != null || unavailableSlots.isNotEmpty()) },
            action = ::refresh,
            repeatable = false,
        ),
        BottomSoftKeySlot.F8 to SoftKeyDefinition("Cancel", action = { finish(null) }, repeatable = false),
    )

    private fun sourceKeys() = RightSoftKeySlot.entries.take(4).mapIndexed { index, key ->
        key to SoftKeyDefinition(
            sources[index]?.name ?: "Source ${index + 1}",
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
        if (rootLoadError != null) rootsAttempt++
        unavailableSlots.clear()
        val index = slot
        if (index == null) {
            activate(firstSource())
            return
        }
        val current = browser
        if (error != null && current != null && current.current === current.root) {
            if (!current.root.handle.permissions.read) rootsAttempt++
            browsers[index] = null
            browser = null
        }
        startListing()
    }

    private fun selection(): FileSystemEntry? {
        if (loading || error != null) return null
        if (chooseFolder) return browser?.current?.handle?.takeIf { it.permissions.write }
        return browser?.current?.selectedFile?.takeIf { it.permissions.read }
    }

    private fun updateRoots(roots: List<Folder?>) {
        val index = slot
        val previous = index?.let { sources[it] }
        for (slotIndex in sources.indices) {
            val root = roots.getOrNull(slotIndex)
            if (sources[slotIndex] !== root) {
                if (sources[slotIndex] == null && root != null) sourceNotice = null
                sources[slotIndex] = root
                browsers[slotIndex] = null
                unavailableSlots.remove(slotIndex)
            }
        }
        rightDefinitions = sourceKeys()
        if (index != null && previous !== sources[index]) {
            val replacement = sources[index]
            sourceNotice = previous?.takeIf { replacement == null }?.let { "${it.name} is unavailable." }
            activate(if (replacement == null) firstSource() else index)
        } else if (index == null) {
            firstSource()?.let(::activate)
        }
    }

    private fun sourceAvailable(index: Int): Boolean = sources[index] != null && index !in unavailableSlots

    private fun firstSource(): Int? = sources.indices.firstOrNull {
        sourceAvailable(it) && autoSelect(it) && sources[it]?.permissions?.read == true
    }

    @Composable
    override fun Content() {
        LaunchedEffect(roots) { roots.collect(::updateRoots) }
        LaunchedEffect(rootsAttempt) {
            loadingRoots = true
            rootLoadError = null
            try {
                loadRoots()
            } catch (failure: Exception) {
                ensureActive()
                rootLoadError = "Could not load file sources. ${failure.detail()}"
            } finally {
                loadingRoots = false
            }
            if (slot == null) activate(firstSource())
        }
        val listingRequest = request
        LaunchedEffect(listingRequest) {
            val index = slot ?: return@LaunchedEffect
            val source = sources[index] ?: return@LaunchedEffect
            try {
                val currentBrowser = browser ?: Browser(ExplorerFolder(source))
                browser = currentBrowser
                browsers[index] = currentBrowser
                val current = currentBrowser.current
                val entries = withContext(Dispatchers.Default) { current.list().sortedWith(entryOrder) }
                if (listingRequest != request || sources[index] !== source) return@LaunchedEffect
                current.update(entries)
                loading = false
            } catch (failure: Exception) {
                ensureActive()
                if (listingRequest != request || source !== sources[index]) return@LaunchedEffect
                val failedChild = browser?.current?.takeIf { it.parent != null }
                if (failedChild == null) unavailableSlots.add(index)
                error = "Could not open ${failedChild?.name ?: source.name}. ${failure.detail()}"
                loading = false
            }
        }

        val current = browser
        val currentFolder = current?.current
        val path = currentFolder?.let { node ->
            generateSequence(node) { it.parent }.toList().asReversed().drop(1).map { it.name }
        }.orEmpty()
        val count = currentFolder?.entries.orEmpty().size
        val itemCount = if (count == 1) "1 item" else "$count items"
        val selected = currentFolder?.selectedFile
        val status = when {
            loadingRoots && slot == null -> "Loading file sources…"
            loading -> "Loading folder…"
            error != null -> error
            slot == null && sources.any { it != null } -> rootLoadError ?: "Choose a file source."
            slot == null -> rootLoadError ?: sourceNotice ?: "No file sources available."
            chooseFolder && selection() == null -> "Choose a writable folder."
            chooseFolder -> "Use this folder to save the program."
            selected != null && !selected.permissions.read -> "Cannot open ${selected.name}. Permission denied."
            selected != null -> "$itemCount · Selected ${selected.name}"
            count == 0 -> "Folder is empty."
            else -> itemCount
        }
        FileExplorerContent(
            source = slot?.let { sources[it]?.name },
            path = path,
            root = current?.root,
            current = currentFolder,
            treeScroll = current?.treeScroll,
            showEntries = error == null,
            status = status.orEmpty(),
            notice = if (slot == null) null else listOfNotNull(sourceNotice, rootLoadError).joinToString(" "),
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

    private class Browser(val root: ExplorerFolder) {
        var current by mutableStateOf(root)
        val treeScroll = LazyListState()
    }
}

private val entryOrder = compareBy<FileSystemEntry> { it is File }
    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
    .thenBy { it.name }

private fun Exception.detail(): String = localizedMessage?.takeIf(String::isNotBlank) ?: javaClass.simpleName

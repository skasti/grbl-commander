package no.grblcommander.desktop.ui.components.dialogs

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.setValue
import no.grblcommander.filesystem.File
import no.grblcommander.filesystem.FileSystemEntry
import no.grblcommander.filesystem.Folder

internal class ExplorerFolder(private var folder: Folder, val parent: ExplorerFolder? = null) {
    val handle: Folder get() = folder
    val name: String get() = folder.name

    suspend fun list(): List<FileSystemEntry> {
        val current = folder
        check(current.permissions.read) { "Permission denied." }
        return current.list()
    }

    var entries by mutableStateOf<List<FileSystemEntry>?>(null, referentialEqualityPolicy())
        private set
    var children by mutableStateOf<List<ExplorerFolder>>(emptyList())
        private set
    var expanded by mutableStateOf(parent == null)
    var selectedFile by mutableStateOf<File?>(null, referentialEqualityPolicy())
    val scroll by lazy { LazyListState() }

    fun update(listing: List<FileSystemEntry>) {
        val existing = children.associateBy { it.name }
        children = listing.filterIsInstance<Folder>().map { handle ->
            existing[handle.name]?.also { it.folder = handle } ?: ExplorerFolder(handle, this)
        }
        entries = listing
        selectedFile = selectedFile?.let { selected ->
            listing.firstNotNullOfOrNull { (it as? File)?.takeIf { file -> file.name == selected.name } }
        }
    }
}

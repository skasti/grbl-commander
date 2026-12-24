package no.grblcommander.desktop.mode.program

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import no.grblcommander.desktop.ui.layout.AppShell
import no.grblcommander.desktop.ui.layout.ShellState
import no.grblcommander.desktop.ui.navigation.ScreenStack
import no.grblcommander.desktop.ui.navigation.ScreenStackHost
import no.grblcommander.filesystem.*
import java.io.IOException
import kotlin.time.Instant

@Composable
internal fun ProgramTestShell(
    active: ScreenStack,
    stacks: List<ScreenStack> = listOf(active),
    shell: ShellState = ShellState.startup().copy(title = "Program"),
) {
    MaterialTheme(colorScheme = darkColorScheme()) {
        AppShell(shell, currentStack = { active }) {
            ScreenStackHost(stacks, active, Modifier.testTag("workspace"))
        }
    }
}

internal class TestFolder(
    override val name: String,
    override val folder: Folder? = null,
    readable: Boolean = true,
    writable: Boolean = false,
) : Folder {
    override val permissions = Permissions(readable, writable, false)
    override val modifiedAt: Instant? = null
    var entries: List<FileSystemEntry> = emptyList()
    var beforeList: suspend () -> Unit = {}
    var listings = 0
        private set

    override suspend fun list(): List<FileSystemEntry> {
        listings++
        beforeList()
        return entries
    }

    override suspend fun createFile(name: String, content: ByteArray): File = error("Read only")
    override suspend fun createFolder(name: String): Folder = error("Read only")
}

internal class TestFile(
    override val name: String,
    override val folder: Folder,
    var contents: String = "",
    readable: Boolean = true,
    writable: Boolean = false,
    private val readError: IOException? = null,
) : File {
    override val permissions = Permissions(readable, writable, false)
    override val modifiedAt: Instant? = null
    override val extension = FileExtension(name.substringAfterLast('.'))
    override val size = contents.encodeToByteArray().size.toLong()
    var reads = 0
        private set

    override suspend fun load(): ByteArray {
        reads++
        readError?.let { throw it }
        return contents.encodeToByteArray()
    }

    var saveError: IOException? = null

    override suspend fun save(content: ByteArray) {
        check(permissions.write && folder.permissions.write)
        saveError?.let { throw it }
        contents = content.decodeToString()
    }

    override suspend fun delete(): Unit = error("Read only")
}

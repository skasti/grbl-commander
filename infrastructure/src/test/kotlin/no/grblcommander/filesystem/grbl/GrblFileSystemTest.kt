package no.grblcommander.filesystem.grbl

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.grblcommander.filesystem.assertProgramListing
import no.grblcommander.machine.session.GrblMachineSession
import no.grblcommander.machine.session.InMemoryTransport
import no.grblcommander.machine.session.SESSION_TEST_TIMEOUT
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GrblFileSystemTest {
    @Test
    fun legacyBrowsing() = browse("SDCARD v1.14", "SD", writable = false)

    @Test
    fun flexiHalBrowsingWithYModem() = browse("SDCARD v1.13", "SD,YM", writable = true)

    @Test
    fun flexiHalBrowsingWithoutYModem() = browse("SDCARD v1.13", "SD", writable = false)

    @Test
    fun unknownSdVersionAllowsBrowsingOnly() = browse("SDCARD v1.99", "SD,YM", writable = false)

    private fun browse(plugin: String, options: String, writable: Boolean) =
        scenario("[NEWOPT:$options]\n[PLUGIN:$plugin]\n") { filesystem ->
            val root = filesystem.discoverRoots().single()
            val file = assertProgramListing(root, 42)
            assertFalse(file.permissions.read)
            assertEquals(writable, root.permissions.write)
            assertEquals(writable, file.permissions.write)
        }

    @Test
    fun missingPluginInformation() = scenario("[NEWOPT:SD,YM]\n") {
        val error = assertFailsWith<GrblStorageException> { it.discoverRoots() }
        assertTrue(error.message.orEmpty().contains("No plugin information"))
    }

    @Test
    fun unrelatedPluginDoesNotSelectStorage() = scenario("[NEWOPT:SD,YM]\n[PLUGIN:FS macro plugin v0.08]\n") {
        val error = assertFailsWith<GrblStorageException> { it.discoverRoots() }
        assertTrue(error.message.orEmpty().contains("FS macro plugin"))
    }

    @Test
    fun rejectedListingPreservesCommandAndCode() = scenario("[PLUGIN:SDCARD v1.13]\n", "error:3\n") {
        val error = assertFailsWith<GrblStorageException> { it.discoverRoots() }
        assertEquals(3, error.errorCode)
        assertTrue(error.message.orEmpty().contains("\$F+"))
    }

    private fun scenario(
        report: String,
        listing: String = "[FILE:/jobs/P200.NC|SIZE:42]\nok\n",
        check: suspend (GrblFileSystem) -> Unit,
    ) = runBlocking {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport()
            transport.onWrite = { command ->
                when (command) {
                    "?" -> transport.emit(report)
                    "\$F+\n" -> transport.emit(listing)
                    else -> error("Unexpected command: $command")
                }
            }
            val session = GrblMachineSession(transport, this)
            try {
                session.connect()
                check(GrblFileSystem(session))
            } finally {
                session.close()
                session.awaitClosed()
            }
        }
    }
}

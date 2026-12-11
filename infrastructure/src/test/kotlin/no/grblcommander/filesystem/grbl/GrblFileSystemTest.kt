package no.grblcommander.filesystem.grbl

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.grblcommander.filesystem.assertProgramListing
import no.grblcommander.machine.session.GrblMachineSession
import no.grblcommander.machine.session.InMemoryTransport
import no.grblcommander.machine.session.SESSION_TEST_TIMEOUT
import kotlin.test.Test
import kotlin.test.assertFalse

class GrblFileSystemTest {
    @Test
    fun `legacy grblHAL implements the shared browsing contract`() = runBlocking {
        withTimeout(SESSION_TEST_TIMEOUT) {
            val transport = InMemoryTransport()
            transport.onWrite = { command ->
                when (command) {
                    "?" -> transport.emit("[NEWOPT:SD]\n[PLUGIN:SDCARD v1.14]\n")
                    "\$F+\n" -> transport.emit("[FILE:/jobs/P200.NC|SIZE:42]\nok\n")
                    else -> error("Unexpected command: $command")
                }
            }
            val session = GrblMachineSession(transport, this)
            try {
                session.connect()
                val root = discoverGrblRoots(session, session.normalCommandEpoch) { list ->
                    list(session.normalCommandEpoch)
                }.single()
                val file = assertProgramListing(root, 42)
                assertFalse(file.permissions.read)
            } finally {
                session.close()
                session.awaitClosed()
            }
        }
    }
}

package no.grblcommander.core.controller

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.grblcommander.core.CONTROLLER_SCENARIO_TIMEOUT
import no.grblcommander.core.connection.ConnectionTestTransport
import no.grblcommander.filesystem.File
import no.grblcommander.filesystem.FileExtension
import no.grblcommander.filesystem.Folder
import no.grblcommander.filesystem.Permissions
import no.grblcommander.filesystem.grbl.GrblStorageException
import no.grblcommander.filesystem.grbl.GrblStorageException.Kind
import no.grblcommander.machine.protocol.Axis
import no.grblcommander.machine.session.GrblMachineSession
import no.grblcommander.machine.session.MachineSnapshot

class ControllerStorageTest {
    private suspend fun Controller.awaitMachineX(expected: Double) {
        state.first { snapshot ->
            val status = snapshot.status ?: return@first false
            status.machinePosition[Axis.X] == expected
        }
    }

    private fun scenario(
        firmwareReports: String,
        block: suspend CoroutineScope.(DefaultController, ConnectionTestTransport) -> Unit,
    ) = runBlocking {
        withTimeout(CONTROLLER_SCENARIO_TIMEOUT) {
            val controller = DefaultController(this)
            val transport = ConnectionTestTransport()
            val session = GrblMachineSession(transport, this)
            try {
                transport.emit("[AXS:3:XYZ]\n")
                if (firmwareReports.isNotEmpty()) transport.emit(firmwareReports)
                controller.connect(session)
                block(controller, transport)
            } finally {
                controller.close()
            }
        }
    }

    @Test
    fun browsesHierarchicalRecordsAndReportsObservedMetadata() = scenario(currentPlugin.replace(",YM", "")) { controller, transport ->
        val root = discoverCurrent(controller, transport, "[FS:fatfs@/ size 7.45 GB, free 5.03 GB]")
        assertNull(root.folder)
        assertEquals(Permissions(read = true, write = false, delete = false), root.permissions)

        val rootList = async { root.list() }
        transport.reply("\$PWD", "[CWD:/]")
        transport.reply("\$F+", "[FILE:/jobs|SIZE:-1]", "[FILE:/Work offset.TXT|SIZE:4294967295|UNUSABLE]")
        val (jobs, readme) = rootList.await()
        assertIs<Folder>(jobs)
        assertIs<File>(readme)
        assertSame(root, jobs.folder)
        assertSame(root, readme.folder)
        assertEquals("Work offset.TXT", readme.name)
        assertEquals(FileExtension("txt"), readme.extension)
        assertEquals(4_294_967_295L, readme.size)
        assertNull(readme.modifiedAt)
        assertEquals(Permissions(read = true, write = false, delete = false), readme.permissions)

        val nested = async { jobs.list() }
        transport.reply("\$PWD", "[CWD:/]")
        transport.reply("\$CWD=/jobs")
        transport.reply("\$PWD", "[CWD:/jobs]")
        transport.reply("\$F+", "[FILE:..|SIZE:-1]", "[FILE:empty|SIZE:-1]", "[FILE:part.NC|SIZE:20]")
        transport.reply("\$CWD=/")
        val (empty, part) = nested.await()
        assertIs<Folder>(empty)
        assertSame(jobs, empty.folder)
        assertSame(jobs, part.folder)
        assertEquals(Permissions(read = true, write = false, delete = false), part.permissions)
        assertEquals("empty", empty.name)

        val emptyList = async { empty.list() }
        transport.reply("\$PWD", "[CWD:/]")
        transport.reply("\$CWD=/jobs/empty")
        transport.reply("\$PWD", "[CWD:/jobs/empty]")
        transport.reply("\$F+", "[FILE:..|SIZE:-1]")
        transport.reply("\$CWD=/")
        assertTrue(emptyList.await().isEmpty())

        assertFailsWith<NotImplementedError> { root.createFolder("unused") }
        assertEquals(Kind.UNSUPPORTED, assertFailsWith<GrblStorageException> { root.createFile("unused") }.kind)
        assertEquals(Kind.UNSUPPORTED, assertFailsWith<GrblStorageException> { readme.save(byteArrayOf()) }.kind)
        assertFailsWith<NotImplementedError> { readme.delete() }
        assertTrue(transport.drainWrites().all { it == "?" })
    }

    @Test
    fun legacyListsAllTypesAndInfersOnlyDirectoriesWithReportedDescendants() = scenario(legacyPlugin) { controller, transport ->
        val controllerRoot = checkNotNull(controller.storageRoot(checkNotNull(controller.sessionIdentity.value)))
        val discover = async { controllerRoot.list() }
        transport.reply("\$F+")
        val root = assertIs<Folder>(discover.await().single())
        assertSame(controllerRoot, root.folder)

        val empty = async { root.list() }
        transport.reply("\$F+")
        assertTrue(empty.await().isEmpty())

        val rootList = async { root.list() }
        transport.reply("\$F+", "[FILE:/jobs/deep/part.NC|SIZE:20]", "[FILE:/notes.md|SIZE:12]")
        val (jobs, notes) = rootList.await()
        assertIs<Folder>(jobs)
        assertEquals("jobs", jobs.name)
        assertSame(root, jobs.folder)
        assertIs<File>(notes)
        assertEquals("notes.md", notes.name)

        val jobsList = async { jobs.list() }
        transport.reply("\$F+", "[FILE:/jobs/deep/part.NC|SIZE:20]", "[FILE:/jobs-old/other.nc|SIZE:14]")
        val deep = assertIs<Folder>(jobsList.await().single())
        assertSame(jobs, deep.folder)

        val deepList = async { deep.list() }
        transport.reply("\$F+", "[FILE:/jobs/deep/part.NC|SIZE:20]")
        val file = assertIs<File>(deepList.await().single())
        assertSame(deep, file.folder)
        assertEquals(FileExtension.NC, file.extension)
        assertEquals(20L, file.size)
        assertTrue(transport.drainWrites().all { it == "?" })
    }

    @Test
    fun longRecursiveListingKeepsPolling() = scenario(currentPlugin) { controller, transport ->
        val root = discoverCurrent(controller, transport, "[FS:LittleFS@/littlefs]", "[FS:fatfs@/]")
        val listing = async { root.list() }
        transport.reply("\$PWD", "[CWD:/]")
        assertEquals("\$CWD=/littlefs\n", transport.nextNonStatusWrite())
        assertNull(controller.activeOperation.value)
        transport.emit("ok\n")
        transport.reply("\$PWD", "[CWD:/littlefs]")
        assertEquals("\$F+\n", transport.nextNonStatusWrite())

        transport.drainWrites()
        transport.statusReport = "<Idle|MPos:23,0,0>"
        assertEquals("?", transport.writes.receive())
        controller.awaitMachineX(23.0)
        val reports = (1..300).joinToString("\n") { "[FILE:/littlefs/parts/p$it.nc|SIZE:$it]" }
        transport.emit("$reports\n[FILE:/littlefs/tool-table.txt|SIZE:8]\nok\n")

        assertEquals("\$CWD=/\n", transport.nextNonStatusWrite())
        assertNull(controller.activeOperation.value)
        transport.emit("ok\n")
        assertEquals(listOf("parts", "tool-table.txt"), listing.await().map { it.name })

        val rootList = async { root.list() }
        transport.reply("\$PWD", "[CWD:/littlefs]")
        assertEquals("\$F+\n", transport.nextNonStatusWrite())
        transport.emit("$reports\nok\n")
        val parts = assertIs<Folder>(rootList.await().single())
        val allFiles = async { parts.list() }
        transport.reply("\$PWD", "[CWD:/littlefs/parts]")
        assertEquals("\$F+\n", transport.nextNonStatusWrite())
        transport.emit("$reports\nok\n")
        assertEquals((1L..300L).toList(), allFiles.await().map { assertIs<File>(it).size })
    }

    @Test
    fun listingsFromSeparateDiscoveriesShareDirectoryCoordination() = scenario(currentPlugin) { controller, transport ->
        val firstRoot = discoverCurrent(controller, transport, "[FS:LittleFS@/littlefs]", "[FS:fatfs@/]")
        val secondRoot = discoverCurrent(controller, transport, "[FS:fatfs@/]")
        val first = async { firstRoot.list() }
        transport.reply("\$PWD", "[CWD:/]")
        transport.reply("\$CWD=/littlefs")
        transport.reply("\$PWD", "[CWD:/littlefs]")
        assertEquals("\$F+\n", transport.nextNonStatusWrite())

        val second = async(start = CoroutineStart.UNDISPATCHED) { secondRoot.list() }
        transport.emit("ok\n")
        transport.reply("\$CWD=/")
        assertTrue(first.await().isEmpty())

        transport.reply("\$PWD", "[CWD:/]")
        transport.reply("\$F+")
        assertTrue(second.await().isEmpty())
    }

    @Test
    fun discoveryUsesSessionAdmissionWhileApplicationWorkIsActive() = scenario(currentPlugin) { controller, transport ->
        val terminal = async { controller.executeLine("\$G") }
        assertEquals("\$G\n", transport.nextNonStatusWrite())
        transport.statusReport = "<Run>"
        transport.emit("<Run>\n")
        controller.state.first { it.status?.executionState == "Run" }

        val discovery = async(start = CoroutineStart.UNDISPATCHED) { controller.discoverStorage() }
        transport.emit("ok\n")
        transport.reply("\$FI", "[FS:fatfs@/]")
        assertTrue(terminal.await().accepted)
        assertEquals("/", discovery.await().single().name)
    }

    @Test
    fun callerCancellationSettlesListingAndRestoresBeforeNextListing() = scenario(currentPlugin) { controller, transport ->
        val root = discoverCurrent(controller, transport, "[FS:fatfs@/]")
        val listing = launch { root.list() }
        transport.reply("\$PWD", "[CWD:/other]")
        transport.reply("\$CWD=/")
        transport.reply("\$PWD", "[CWD:/]")
        assertEquals("\$F+\n", transport.nextNonStatusWrite())
        listing.cancel()
        val next = async(start = CoroutineStart.UNDISPATCHED) { root.list() }
        transport.emit("ok\n")
        transport.reply("\$CWD=/other")
        listing.cancelAndJoin()

        transport.reply("\$PWD", "[CWD:/other]")
        transport.reply("\$CWD=/")
        transport.reply("\$PWD", "[CWD:/]")
        transport.reply("\$F+")
        transport.reply("\$CWD=/other")
        assertTrue(next.await().isEmpty())
    }

    @Test
    fun replacedSessionRejectsOldHandlesBeforeSendingAnything() = scenario(currentPlugin) { controller, transport ->
        val originalSession = checkNotNull(controller.sessionIdentity.value)
        val root = discoverCurrent(controller, transport, "[FS:fatfs@/]")
        val files = async { root.list() }
        transport.reply("\$PWD", "[CWD:/]")
        transport.reply("\$F+", "[FILE:/part.nc|SIZE:1]")
        val file = assertIs<File>(files.await().single())
        assertTrue(file.permissions.read)
        assertTrue(file.permissions.write)

        val listing = async { runCatching { root.list() } }
        transport.reply("\$PWD", "[CWD:/jobs]")
        transport.reply("\$CWD=/")
        transport.reply("\$PWD", "[CWD:/]")
        assertEquals("\$F+\n", transport.nextNonStatusWrite())
        val replacement = ConnectionTestTransport()
        replacement.onWrite = { command ->
            if (command == "?") replacement.emit(currentPlugin)
        }
        controller.connect(GrblMachineSession(replacement, this))
        assertTrue(listing.await().isFailure)
        assertNull(controller.storageRoot(originalSession))
        assertEquals("/", discoverCurrent(controller, replacement, "[FS:fatfs@/]").name)
        assertFailsWith<IOException> { root.list() }
        assertFailsWith<IOException> { file.load() }
        assertFailsWith<IOException> { file.save(byteArrayOf(1)) }
        assertFailsWith<IOException> { root.createFile("new.nc", byteArrayOf(1)) }
        assertTrue(transport.drainWrites().all { it == "?" })
        assertTrue(replacement.drainWrites().all { it == "?" })
    }

    @Test
    fun sharedProvidersRespectEachMount() = scenario(currentPlugin) { controller, transport ->
        val discovery = async { controller.discoverStorage() }
        transport.reply("\$FI", "[FS:FatFs@/]", "[FS:littlefs@/littlefs]")
        val (sd, flash) = discovery.await()
        assertTrue(sd.permissions.write)
        assertEquals(Permissions(read = true, write = false, delete = false), flash.permissions)

        val listing = async { flash.list() }
        transport.reply("\$PWD", "[CWD:/littlefs]")
        transport.reply("\$F+", "[FILE:part.nc|SIZE:3]")
        val file = assertIs<File>(listing.await().single())
        assertEquals(Permissions(read = true, write = false, delete = false), file.permissions)
        assertEquals(Kind.UNSUPPORTED, assertFailsWith<GrblStorageException> { file.save(byteArrayOf()) }.kind)
        assertTrue(transport.drainWrites().all { it == "?" })
    }

    @Test
    fun lateFirmwareInformationDoesNotExposeStorageUntilReconnect() = scenario("") { controller, transport ->
        val identity = checkNotNull(controller.sessionIdentity.value)
        assertEquals(MachineSnapshot.Connection.CONNECTED, controller.state.value.connection)
        assertNull(controller.storageRoot(identity))
        transport.emit(currentPlugin + "<Idle|MPos:7,0,0>\n")
        controller.awaitMachineX(7.0)
        assertTrue(controller.firmwareInfo.plugins.orEmpty().isNotEmpty())
        assertNull(controller.storageRoot(identity))
        assertTrue(transport.drainWrites().all { it == "?" })
    }

    @Test
    fun laterReportsDoNotReplaceProviders() = scenario(legacyPlugin) { controller, transport ->
        transport.emit(currentPlugin + "<Idle|MPos:7,0,0>\n")
        controller.awaitMachineX(7.0)
        val discovery = async { controller.discoverStorage() }
        transport.reply("\$F+", "[FILE:/part.nc|SIZE:1]")
        assertEquals(Permissions(read = true, write = false, delete = false), discovery.await().single().permissions)
    }

    @Test
    fun missingPluginObservationDoesNotProbeFirmware() = scenario("[NEWOPT:SD,FS,YM]\n") { controller, transport ->
        assertEquals(Kind.UNSUPPORTED, assertFailsWith<GrblStorageException> { controller.discoverStorage() }.kind)
        assertTrue(transport.drainWrites().all { it == "?" })
    }

    @Test
    fun discoveryDistinguishesUnsupportedCommandsAndNoMounts() = scenario(currentPlugin) { controller, transport ->
        val unsupported = async { runCatching { controller.discoverStorage() } }
        assertEquals("\$FI\n", transport.nextNonStatusWrite())
        transport.emit("error:3\n")
        assertEquals(Kind.UNSUPPORTED, assertIs<GrblStorageException>(unsupported.await().exceptionOrNull()).kind)

        val noMounts = async { controller.discoverStorage() }
        transport.reply("\$FI")
        assertTrue(noMounts.await().isEmpty())
    }

    @Test
    fun failedNavigationNeverListsAndErrorKeepsFirmwareCode() = scenario(currentPlugin) { controller, transport ->
        val root = discoverCurrent(controller, transport, "[FS:fatfs@/]")
        val result = async { runCatching { root.list() } }
        transport.reply("\$PWD", "[CWD:/jobs]")
        assertEquals("\$CWD=/\n", transport.nextNonStatusWrite())
        transport.emit("error:63\n")
        transport.reply("\$CWD=/jobs")
        val failure = assertIs<GrblStorageException>(result.await().exceptionOrNull())
        assertEquals(Kind.DIRECTORY_UNAVAILABLE, failure.kind)
        assertEquals(63, failure.errorCode)
        assertTrue(transport.drainWrites().all { it == "?" })
    }

    @Test
    fun refusesToLeaveTheVfsPlaceholderWhenItCannotRestoreIt() = scenario(currentPlugin) { controller, transport ->
        val root = discoverCurrent(controller, transport, "[FS:LittleFS@/littlefs]")
        val result = async { runCatching { root.list() } }
        transport.reply("\$PWD", "[CWD:/]")
        assertEquals("\$CWD=/\n", transport.nextNonStatusWrite())
        transport.emit("error:63\n")
        assertEquals(Kind.DIRECTORY_UNAVAILABLE, assertIs<GrblStorageException>(result.await().exceptionOrNull()).kind)
        assertTrue(transport.drainWrites().all { it == "?" })
    }

    @Test
    fun deniedListingStillRestoresOriginalDirectory() = scenario(currentPlugin) { controller, transport ->
        val root = discoverCurrent(controller, transport, "[FS:fatfs@/]")
        val result = async { runCatching { root.list() } }
        transport.reply("\$PWD", "[CWD:/jobs]")
        transport.reply("\$CWD=/")
        transport.reply("\$PWD", "[CWD:/]")
        assertEquals("\$F+\n", transport.nextNonStatusWrite())
        transport.emit("error:78\n")
        transport.reply("\$CWD=/jobs")
        assertEquals(Kind.ACCESS_DENIED, assertIs<GrblStorageException>(result.await().exceptionOrNull()).kind)
    }

    @Test
    fun legacyMediaErrorDoesNotProduceAnEmptyRoot() = scenario(legacyPlugin) { controller, transport ->
        val result = async { runCatching { controller.discoverStorage() } }
        assertEquals("\$F+\n", transport.nextNonStatusWrite())
        transport.emit("error:62\n")
        assertEquals(Kind.MEDIA_ERROR, assertIs<GrblStorageException>(result.await().exceptionOrNull()).kind)
    }

    private suspend fun CoroutineScope.discoverCurrent(
        controller: Controller,
        transport: ConnectionTestTransport,
        vararg reports: String,
    ): Folder {
        val discovery = async { controller.discoverStorage() }
        transport.reply("\$FI", *reports)
        return discovery.await().first()
    }

    private suspend fun ConnectionTestTransport.reply(command: String, vararg reports: String) {
        assertEquals("$command\n", nextNonStatusWrite())
        emit((reports.toList() + "ok").joinToString("\n", postfix = "\n"))
    }

    private companion object {
        const val currentPlugin = "[NEWOPT:FS,YM]\n[PLUGIN:FS stream v1.17]\n"
        const val legacyPlugin = "[NEWOPT:SD]\n[PLUGIN:SDCARD v1.14]\n"
    }
}

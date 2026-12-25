package no.grblcommander.desktop.mode.program

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import no.grblcommander.desktop.filesystem.TestFile
import no.grblcommander.desktop.filesystem.TestFolder
import no.grblcommander.desktop.mode.ControllerFixture
import no.grblcommander.desktop.ui.*
import no.grblcommander.desktop.ui.navigation.ScreenStack
import java.io.IOException
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class WelcomeTest {
    @Test
    fun browsesLiveControllerVolumesFromProgram() = runAtScreenshotSizes { screenshot ->
        ControllerFixture().use { fixture ->
            setContent { CommanderApp(fixture.owner, fixture.settings, fixture.toolChanges) { emptyList() } }
            onNodeWithTag("softkey-R1").performClick()
            awaitText("File Explorer")
            onNodeWithTag("softkey-R4").assertIsNotEnabled()

            var directory = "/"
            fixture.transport.onWrite = { command ->
                val reply = when (command) {
                    "?" -> "[NEWOPT:FS]\n[PLUGIN:FS stream v1.17]\n"
                    "\$FI\n" -> "[FS:fatfs@/]\n[FS:LittleFS@/littlefs]\nok\n"
                    "\$PWD\n" -> "[CWD:$directory]\nok\n"
                    "\$CWD=/littlefs\n", "\$CWD=/\n" -> {
                        directory = command.substringAfter('=').trimEnd()
                        "ok\n"
                    }
                    "\$F+\n" -> {
                        check(directory == "/littlefs")
                        "[FILE:..|SIZE:-1]\n[FILE:jobs|SIZE:-1]\n[FILE:part.nc|SIZE:42]\nok\n"
                    }
                    else -> error("Unexpected controller command: $command")
                }
                fixture.transport.emit(reply)
            }
            fixture.connect()

            waitUntil(timeoutMillis = 5_000) {
                onAllNodes(hasTestTag("softkey-R4") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithTag("softkey-R4").assert(hasText("Controller")).performClick()
            awaitTag("entry-/")
            awaitTag("entry-/littlefs")
            onNodeWithTag("entry-/littlefs").performClick()
            awaitTag("entry-part.nc")
            onNodeWithTag("entry-jobs").assertExists()
            onNodeWithTag("entry-part.nc").performClick().assertIsSelected()
            onNodeWithTag("softkey-F1").assertIsEnabled()
            screenshot("program-explorer-controller-storage")

            runBlocking { fixture.owner.disconnect() }
            awaitText("Controller is unavailable.", substring = true)
            onNodeWithTag("softkey-R4").assertIsNotEnabled()
            onNodeWithTag("entry-part.nc").assertDoesNotExist()
        }
    }

    @Test
    fun welcomeOnlyEnablesOpenAndWaitsForSuccessfulRead() = runComposeUiTest {
        val root = TestFolder("Jobs")
        root.entries = listOf(TestFile("broken.nc", root, readError = IOException("Missing.")), TestFile("ok.nc", root))
        ControllerFixture().use { fixture ->
            fixture.connect()
            val stack = ScreenStack(Welcome({ emptyList() }, MutableStateFlow(root), fixture.controller))
            setContent { CompositionLocalProvider(LocalController provides fixture.controller) { ProgramTestShell(stack) } }
            val splash = onNodeWithContentDescription("GRBL Commander splash screen")
            for (slot in (1..8).map { "F$it" } + (2..8).map { "R$it" }) {
                onNodeWithTag("softkey-$slot").assertIsNotEnabled()
            }
            onNodeWithTag("softkey-R1").performTouchInput { click() }
            awaitText("File Explorer")
            onNodeWithTag("softkey-F8").performClick()
            splash.assertIsDisplayed()
            openProgram("broken.nc")
            awaitText("Could not read broken.nc. Missing.")
            splash.assertIsDisplayed()
            openProgram("ok.nc")
            awaitText("ok.nc")
            onNodeWithTag("gcode-input").assertDoesNotExist()
            val tools = onNodeWithTag("softkey-F8").assert(hasText("Edit tools"))
            tools.performClick().assertIsSelected()
            onNodeWithTag("softkey-F1").assert(hasText("Select lines"))
            tools.performClick().assertIsNotSelected()
            awaitText("ok.nc")
            splash.assertDoesNotExist()
        }
    }
}

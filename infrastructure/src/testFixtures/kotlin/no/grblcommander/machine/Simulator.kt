package no.grblcommander.machine

import java.net.ConnectException
import java.net.ServerSocket
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout

class Simulator(directory: Path, storage: Path? = null) : AutoCloseable {
    val port = ServerSocket(0).use { it.localPort }
    val log = directory.resolve("simulator.log")
    val process: Process = ProcessBuilder(buildList {
        addAll(listOf(System.getProperty("grblhal.simulator"), "-p", port.toString(), "-n"))
        if (storage != null) addAll(listOf("-d", storage.toString()))
    }).directory(directory.toFile())
        .redirectErrorStream(true)
        .redirectOutput(log.toFile())
        .start()

    suspend fun <T> connectWhenReady(connect: suspend () -> T): T = withTimeout(10.seconds) {
        while (true) {
            check(process.isAlive) { "Simulator exited with ${process.exitValue()}" }
            try {
                return@withTimeout connect()
            } catch (_: ConnectException) {
                delay(25.milliseconds)
            }
        }
        @Suppress("UNREACHABLE_CODE") error("Unreachable")
    }

    override fun close() {
        // Upstream may not exit on SIGTERM; forced termination is bounded too.
        try {
            process.destroy()
            if (!process.waitFor(1, TimeUnit.SECONDS)) process.destroyForcibly()
            check(process.waitFor(3, TimeUnit.SECONDS)) { "Simulator did not terminate" }
        } finally {
            process.outputStream.close()
            process.inputStream.close()
            process.errorStream.close()
        }
    }
}

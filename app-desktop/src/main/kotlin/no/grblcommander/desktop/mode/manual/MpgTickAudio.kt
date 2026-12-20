package no.grblcommander.desktop.mode.manual

import java.awt.GraphicsEnvironment
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.sin
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val sampleRate = 48_000
private val tickDuration = 6.milliseconds
private val blockDuration = 2.milliseconds
private const val peakLimit = 12_000

private fun generateMpgTick(): IntArray {
    val frames = (sampleRate * tickDuration.inWholeMilliseconds / 1000).toInt()
    return IntArray(frames) { frame ->
        val time = frame.toDouble() / sampleRate
        val tone = sin(2 * PI * 1650 * time) + 0.45 * sin(2 * PI * 3400 * time)
        (6000 * tone * exp(-1200 * time)).toInt()
    }
}

internal class MpgTickAudio {
    private val playback = Mutex()
    private val tick = generateMpgTick()
    private val mix = IntArray(tick.size)
    private val blockFrames = (sampleRate * blockDuration.inWholeMilliseconds / 1000).toInt()
    private val output = ByteBuffer.allocate(blockFrames * Short.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)

    // Overlay each pulse at the next writable frame, including any tail still sounding.
    @Synchronized
    fun pulse() {
        for (i in tick.indices) mix[i] += tick[i]
    }

    @Synchronized
    fun clear() {
        mix.fill(0)
    }

    // Only the audio thread uses the returned buffer. Never hold the lock during device I/O.
    @Synchronized
    fun nextBlock(): ByteArray {
        output.clear()
        repeat(blockFrames) { i ->
            output.putShort(mix[i].coerceIn(-peakLimit, peakLimit).toShort())
        }
        mix.copyInto(mix, startIndex = blockFrames)
        mix.fill(0, fromIndex = mix.size - blockFrames)
        return output.array()
    }

    // A rapid return to Manual must wait for the previous device write and close.
    suspend fun play() = playback.withLock { streamAudio() }

    private suspend fun streamAudio() = withContext(Dispatchers.IO) {
        if (GraphicsEnvironment.isHeadless()) return@withContext
        val format = AudioFormat(sampleRate.toFloat(), 16, 1, true, false)
        try {
            AudioSystem.getSourceDataLine(format).use { line ->
                line.open(format, output.capacity() * 6)
                line.start()
                // Keep the mixer fed between pulses instead of repeatedly underrunning it.
                while (isActive) {
                    val block = nextBlock()
                    if (line.write(block, 0, block.size) != block.size) break
                }
            }
        } catch (_: Exception) {
            // Optional feedback must not interrupt Manual if the mixer is unavailable.
            ensureActive()
        }
    }
}

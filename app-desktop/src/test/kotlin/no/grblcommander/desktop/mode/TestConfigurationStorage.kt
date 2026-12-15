package no.grblcommander.desktop.mode

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import no.grblcommander.configuration.ConfigurationStorage

internal class TestConfigurationStorage(private val failRead: Boolean = false) : ConfigurationStorage {
    @Volatile private var value: String? = null
    @Volatile var blockSave = false
    val saveEntered = CountDownLatch(1)
    val releaseSave = CountDownLatch(1)
    val saves = AtomicInteger()

    override fun load(): String? {
        if (failRead) throw IOException("Cannot read connection settings")
        return value
    }

    override fun createIfMissing(record: String) {
        if (value == null) value = record
    }

    override fun save(record: String) {
        saves.incrementAndGet()
        if (blockSave) {
            saveEntered.countDown()
            check(releaseSave.await(10, TimeUnit.SECONDS)) { "Test did not release save" }
        }
        value = record
    }
}

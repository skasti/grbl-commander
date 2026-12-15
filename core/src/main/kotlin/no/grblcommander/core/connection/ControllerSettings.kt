package no.grblcommander.core.connection

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import no.grblcommander.configuration.ConfigurationFile
import no.grblcommander.configuration.ConfigurationStorage
import no.grblcommander.machine.transport.serial.SerialPortDiscovery

class ControllerSettings(private val storage: ConfigurationStorage = ConfigurationFile("connection.json")) {
    private val configurationLock = Mutex()
    private val mutableConfiguration = MutableStateFlow<ControllerEndpoint?>(null)
    /** Saved configuration, independent of the endpoint of an active session and the UI's draft. */
    val configuration = mutableConfiguration.asStateFlow()
    private val mutableSavedDraft = MutableStateFlow(ControllerEndpointDraft())
    val savedDraft = mutableSavedDraft.asStateFlow()
    private val serialPorts = SerialPortDiscovery()

    suspend fun load(): ControllerEndpointDraft = configurationLock.withLock {
        val draft = withContext(Dispatchers.IO) {
            val record = storage.load()
            if (record == null) storage.createIfMissing(ControllerEndpointRecord.encode(ControllerEndpointDraft()))
            ControllerEndpointRecord.decodeDraft(record)
        }
        mutableConfiguration.value = draft?.endpoint()
        mutableSavedDraft.value = draft ?: ControllerEndpointDraft()
        mutableSavedDraft.value
    }

    suspend fun save(draft: ControllerEndpointDraft) {
        val endpoint = draft.endpoint()
        persist(endpoint, draft)
    }

    private suspend fun persist(endpoint: ControllerEndpoint, draft: ControllerEndpointDraft) = configurationLock.withLock {
        withContext(Dispatchers.IO) { storage.save(ControllerEndpointRecord.encode(draft)) }
        mutableConfiguration.value = endpoint
        mutableSavedDraft.value = draft
    }

    suspend fun discoverSerialPorts() = serialPorts.discover()
}

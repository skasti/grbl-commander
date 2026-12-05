package no.grblcommander.core.connection

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import no.grblcommander.configuration.ControllerEndpointPreferences
import no.grblcommander.machine.transport.serial.SerialPortDiscovery

class ControllerSettings(private val preferences: ControllerEndpointPreferences = ControllerEndpointPreferences()) {
    private val configurationLock = Mutex()
    private val mutableConfiguration = MutableStateFlow<ControllerEndpoint?>(null)
    /** Saved configuration, independent of the endpoint of an active session and the UI's draft. */
    val configuration = mutableConfiguration.asStateFlow()
    private val mutableSavedDraft = MutableStateFlow(ControllerEndpointDraft())
    val savedDraft = mutableSavedDraft.asStateFlow()
    private val serialPorts = SerialPortDiscovery()

    suspend fun load(): ControllerEndpointDraft = configurationLock.withLock {
        val draft = withContext(Dispatchers.IO) { ControllerEndpointRecord.decodeDraft(preferences.load()) }
        mutableConfiguration.value = draft?.endpoint()
        mutableSavedDraft.value = draft ?: ControllerEndpointDraft()
        mutableSavedDraft.value
    }

    suspend fun save(draft: ControllerEndpointDraft) {
        val endpoint = draft.endpoint()
        persist(endpoint, draft)
    }

    private suspend fun persist(endpoint: ControllerEndpoint, draft: ControllerEndpointDraft) = configurationLock.withLock {
        withContext(Dispatchers.IO) { preferences.save(ControllerEndpointRecord.encode(endpoint, draft)) }
        mutableConfiguration.value = endpoint
        mutableSavedDraft.value = draft
    }

    suspend fun discoverSerialPorts() = serialPorts.discover()
}

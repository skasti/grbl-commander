package no.grblcommander.core.connection

import kotlinx.serialization.Required
import kotlinx.serialization.Serializable

/** Shared serial/TCP preferences. Reset always requires consent for this connection attempt. */
@Serializable
data class PostConnectActions(
    @Required val resetController: Boolean = false,
    @Required val firmwareInfo: FirmwareInfo = FirmwareInfo.BASIC,
    @Required val parameters: Boolean = true,
    @Required val parserState: Boolean = true,
) {
    enum class FirmwareInfo(val command: String?) { OFF(null), BASIC("\$I"), EXTENDED("\$I+") }
    fun queries(): List<String> = buildList {
        firmwareInfo.command?.let(::add)
        if (parameters) add("$#")
        if (parserState) add("\$G")
    }
}

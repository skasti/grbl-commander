package no.grblcommander.core.connection

import java.net.URI
import no.grblcommander.machine.transport.serial.SerialConfiguration

internal val TCP_PORT_RANGE = 1..65_535

sealed interface ControllerEndpoint {
    val postConnect: PostConnectActions
    data class Tcp(val host: String, val port: Int, override val postConnect: PostConnectActions = PostConnectActions()) : ControllerEndpoint {
        init {
            require(host.isNotBlank() && host.none { it.isWhitespace() || it.isISOControl() } &&
                host.none { it in "/\\?#@" }) { "Enter a hostname or IP address without a URL scheme or path" }
            require(port in TCP_PORT_RANGE) { "TCP port must be between ${TCP_PORT_RANGE.first} and ${TCP_PORT_RANGE.last}" }
            require(runCatching {
                URI("tcp", null, host, port, null, null, null).parseServerAuthority().host != null
            }.getOrDefault(false)) { "Enter a valid hostname or IP address" }
        }
    }
    data class Serial(val configuration: SerialConfiguration, override val postConnect: PostConnectActions = PostConnectActions()) : ControllerEndpoint
}

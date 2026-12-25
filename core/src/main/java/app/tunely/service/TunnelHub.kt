package app.tunely.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

enum class Phase { OFF, CONNECTING, CONNECTED, RECONNECTING, ERROR }

data class ForwardStatus(val ok: Boolean, val message: String)

data class TunnelStatus(
    val phase: Phase = Phase.OFF,
    val message: String = "",
    val since: Long = 0,
    val reconnects: Int = 0,
    val nextRetryAt: Long = 0,
    val forwards: Map<String, ForwardStatus> = emptyMap(),
    val hops: List<String> = emptyList(),
    val hopsOk: Int = 0,
    val lastError: String = "",
    /** Bytes sent and received on the current connection, kept up only while [app.tunely.Attention.watched]. Reset on every reconnect. */
    val sent: Long = 0,
    val received: Long = 0,
    /** When these two last changed. */
    val countedAt: Long = 0,
    /** Last real delay through a V2Ray connection in ms; -1 if unknown or the server didn't answer. */
    val latencyMs: Long = -1,
    /** The SOCKS5 proxy this connection offers on 127.0.0.1 while it runs (0 if not running). */
    val proxyPort: Int = 0,
    /** Keyhan: the DNS servers inside its network, once connected. */
    val dns: List<String> = emptyList(),
)

data class HostKeyAlert(
    val profileId: String,
    val profileName: String,
    val alias: String,
    val keyId: String,
    val oldFingerprint: String,
    val newFingerprint: String,
    val newKeyBase64: String,
)

/** Live state shared between the service and the UI. */
object TunnelHub {
    private val _status = MutableStateFlow<Map<String, TunnelStatus>>(emptyMap())
    val status: StateFlow<Map<String, TunnelStatus>> = _status

    private val _hostKeyAlerts = MutableStateFlow<List<HostKeyAlert>>(emptyList())
    val hostKeyAlerts: StateFlow<List<HostKeyAlert>> = _hostKeyAlerts

    fun update(id: String, f: (TunnelStatus) -> TunnelStatus) {
        _status.update { m -> m + (id to f(m[id] ?: TunnelStatus())) }
    }

    fun get(id: String): TunnelStatus? = _status.value[id]

    fun reportHostKeyChange(alert: HostKeyAlert) {
        _hostKeyAlerts.update { list -> if (list.any { it.keyId == alert.keyId }) list else list + alert }
    }

    fun dismissHostKey(alert: HostKeyAlert) {
        _hostKeyAlerts.update { list -> list.filterNot { it.keyId == alert.keyId } }
    }
}

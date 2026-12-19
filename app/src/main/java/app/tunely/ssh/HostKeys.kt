package app.tunely.ssh

import app.tunely.data.LogBus
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.service.HostKeyAlert
import app.tunely.service.TunnelHub
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.UserInfo
import java.util.Base64

/**
 * Trust on first use: an unknown server key is saved, a known one must match exactly.
 * A changed key returns CHANGED, which makes JSch refuse the connection.
 */
class TofuHostKeyRepository(
    private val alias: String,
    private val owner: Profile,
) : HostKeyRepository {

    override fun check(host: String?, key: ByteArray?): Int {
        if (key == null) return HostKeyRepository.NOT_INCLUDED
        val type = KeyTools.blobType(key)
        val id = "$alias|$type"
        val b64 = Base64.getEncoder().encodeToString(key)
        val stored = Store.knownHost(id)
        return when {
            stored == null -> {
                Store.putKnownHost(id, b64)
                LogBus.i(owner, "Trusted $alias on first use: $type ${KeyTools.fingerprint(key)}")
                HostKeyRepository.OK
            }
            stored == b64 -> HostKeyRepository.OK
            else -> {
                TunnelHub.reportHostKeyChange(
                    HostKeyAlert(
                        profileId = owner.id,
                        profileName = owner.displayName,
                        alias = alias,
                        keyId = id,
                        oldFingerprint = KeyTools.fingerprintOfBase64(stored),
                        newFingerprint = KeyTools.fingerprint(key),
                        newKeyBase64 = b64,
                    )
                )
                LogBus.e(owner, "Host key for $alias changed. Connection blocked.")
                HostKeyRepository.CHANGED
            }
        }
    }

    override fun add(hostkey: HostKey?, ui: UserInfo?) {}
    override fun remove(host: String?, type: String?) {}
    override fun remove(host: String?, type: String?, key: ByteArray?) {}
    override fun getKnownHostsRepositoryID(): String = "tunely"
    override fun getHostKey(): Array<HostKey> = emptyArray()
    override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
}

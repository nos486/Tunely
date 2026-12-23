package app.tunely

import android.content.Context
import app.tunely.data.Profile
import app.tunely.data.SecretBox
import app.tunely.keyhan.KeyhanLink
import app.tunely.keyhan.KeyhanPrompt
import app.tunely.keyhan.KeyhanPrompts
import app.tunely.service.Link
import app.tunely.service.Notifier
import app.tunely.tunnel.VpnConfigException
import app.tunely.vpn.VpnBridge
import app.tunely.vpn.VpnUpstream
import app.tunely.xray.XrayEngine
import java.io.File
import java.io.InputStream
import java.util.Optional
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** What the shared part of Tunely (core) gets from Android. [ctx] is the application. */
class AndroidHost(private val ctx: Context) : Host {
    private val prefs = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)

    override val files: File get() = ctx.filesDir

    override fun encrypt(plain: ByteArray): ByteArray = SecretBox.encrypt(plain)
    override fun decrypt(data: ByteArray): ByteArray = SecretBox.decrypt(data)

    override fun setting(name: String, default: Int): Int = prefs.getInt(name, default)
    override fun setSetting(name: String, value: Int) = prefs.edit().putInt(name, value).apply()

    override fun asset(name: String): InputStream = ctx.assets.open(name)

    override fun alert(id: Int, title: String, text: String) = Notifier.alert(ctx, id, title, text)

    /** Shown over whatever screen is open. */
    override fun ask(profile: Profile, title: String, hint: String): String? {
        val answer = ArrayBlockingQueue<Optional<String>>(1)
        try {
            KeyhanPrompts.show(ctx, profile, KeyhanPrompt.Text(profile.id, title, hint) { answer.offer(Optional.ofNullable(it)) })
            val given = answer.poll(ANSWER_MINUTES, TimeUnit.MINUTES) ?: throw VpnConfigException("The server asked for \"$title\" and got no answer")
            return given.orElse(null)
        } finally {
            KeyhanPrompts.clear(profile.id)
        }
    }

    override fun xray(onMessage: (String) -> Unit): XrayCore = XrayEngine.create(ctx, onMessage)

    override fun keyhan(profile: Profile, socksPort: Int, onDns: (List<String>) -> Unit): Link = KeyhanLink(ctx, profile, socksPort, onDns)

    override fun vpnUp(profile: Profile, socksPort: Int) = VpnBridge.attach(ctx, profile, VpnUpstream.Socks(socksPort))
    override fun vpnWait(profileId: String) = VpnBridge.detach(profileId)
    override fun vpnDown(profileId: String) = VpnBridge.release(profileId)

    private companion object {
        const val ANSWER_MINUTES = 5L
    }
}

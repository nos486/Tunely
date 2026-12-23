package app.tunely.xray

import android.content.Context
import app.tunely.XrayCore
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray

/** Loads Xray-core (libv2ray, built with gomobile) once per process. */
object XrayEngine {
    @Volatile private var ready = false
    @Volatile private var loadError: Throwable? = null

    @Synchronized
    private fun init(ctx: Context): Boolean {
        if (ready) return true
        return try {
            go.Seq.setContext(ctx.applicationContext)
            Libv2ray.initCoreEnv(ctx.filesDir.absolutePath, "")
            ready = true
            true
        } catch (e: Throwable) {
            loadError = e
            false
        }
    }

    fun create(ctx: Context, onMessage: (String) -> Unit): XrayCore {
        if (!init(ctx)) throw XrayConfigException("Xray could not load on this phone (${loadError?.javaClass?.simpleName})")
        return LibraryXray(onMessage)
    }
}

private class LibraryXray(onMessage: (String) -> Unit) : XrayCore {
    private val controller: CoreController = Libv2ray.newCoreController(object : CoreCallbackHandler {
        override fun startup(): Long = 0
        override fun shutdown(): Long = 0
        override fun onEmitStatus(code: Long, message: String?): Long {
            if (!message.isNullOrBlank()) onMessage(message)
            return 0
        }
    })

    override val version: String get() = runCatching { Libv2ray.checkVersionX() }.getOrDefault("?")
    override val running: Boolean get() = controller.isRunning

    override fun start(config: String) {
        try {
            controller.startLoop(config, 0)
        } catch (e: Exception) {
            val msg = e.message.orEmpty()
            // Config problems come back as "config error" / "core init failed"; they won't fix themselves.
            if (msg.contains("config", ignoreCase = true) || msg.contains("init failed", ignoreCase = true)) {
                throw XrayConfigException("Xray rejected this config: ${msg.take(300)}")
            }
            throw e
        }
    }

    override fun measure(url: String): Long = controller.measureDelay(url)

    override fun traffic(): Pair<Long, Long> =
        XrayLinks.parseStats(runCatching { controller.queryAllOutboundTrafficStats() }.getOrDefault(""))

    override fun stop() = controller.stopLoop()
}

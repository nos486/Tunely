package app.tunely.mac

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException

/**
 * The SOCKS proxy in macOS's network settings, which Safari, Chrome and most other apps follow.
 * What was set before is kept in [saved] and put back, also after a crash.
 */
class SystemProxy(private val saved: File, private val networksetup: (List<String>) -> Finished = ::networksetup) {
    /** One network service, such as Wi-Fi, and its SOCKS setting. */
    @Serializable
    data class Setting(val service: String, val on: Boolean, val server: String, val port: Int)

    /** Sends the Mac's traffic to the proxy on 127.0.0.1:[port]. */
    @Synchronized
    fun set(port: Int) {
        val services = services()
        if (services.isEmpty()) throw IOException("This Mac has no network service")
        if (!saved.exists()) {
            saved.parentFile.mkdirs()
            saved.writeText(Json.encodeToString(ListSerializer(Setting.serializer()), services.map(::read)))
        }
        try {
            services.forEach { write(Setting(it, true, HOST, port)) }
        } catch (e: IOException) {
            runCatching { restore() }
            throw e
        }
    }

    /** Puts back what was there before [set]. Does nothing if it was not called. */
    @Synchronized
    fun restore() {
        if (!saved.exists()) return
        val before = runCatching { Json.decodeFromString(ListSerializer(Setting.serializer()), saved.readText()) }.getOrDefault(emptyList())
        val there = services()
        for (s in there) {
            // Changed by someone else meanwhile: that is what the user wants now.
            val now = read(s)
            if (now.server != HOST || !now.on) continue
            // A setting that points at Tunely is one it left behind, or the service is new.
            write(before.firstOrNull { it.service == s && it.server != HOST } ?: Setting(s, false, "", 0))
        }
        saved.delete()
    }

    private fun services(): List<String> = ask("-listallnetworkservices").lines().drop(1) // a line that explains the *
        .map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("*") }

    private fun read(service: String): Setting {
        val lines = ask("-getsocksfirewallproxy", service).lines().associate { it.substringBefore(':').trim() to it.substringAfter(':', "").trim() }
        return Setting(service, lines["Enabled"] == "Yes", lines["Server"].orEmpty(), lines["Port"]?.toIntOrNull() ?: 0)
    }

    private fun write(s: Setting) {
        if (s.server.isNotEmpty()) ask("-setsocksfirewallproxy", s.service, s.server, s.port.toString())
        ask("-setsocksfirewallproxystate", s.service, if (s.on) "on" else "off")
    }

    private fun ask(vararg args: String): String {
        val r = networksetup(args.toList())
        // It has errors that end with code 0.
        if (r.code != 0 || "** Error" in r.output) throw IOException("macOS did not change its proxy settings: ${r.output.take(200)}")
        return r.output
    }

    private companion object {
        const val HOST = "127.0.0.1"
        fun networksetup(args: List<String>): Finished = run("/usr/sbin/networksetup", *args.toTypedArray())
    }
}

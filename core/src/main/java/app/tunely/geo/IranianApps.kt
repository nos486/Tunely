package app.tunely.geo

import app.tunely.Host
import app.tunely.data.LogBus
import app.tunely.data.SiteRules
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Tells which Android apps are Iranian, to suggest that they go direct: many refuse an address from
 * abroad. Nothing goes direct because of this alone; the user is asked first.
 *
 * An app is known by its package name, in one of these ways:
 *  - it starts with "ir.", or is in [KNOWN];
 *  - it is an Iranian domain backwards (com.digikala is digikala.com), by the list that the rule for
 *    Iran uses, which ships with the app;
 *  - it is in arman-org/android-direct-apps, which is downloaded weekly and not part of the app.
 */
object IranianApps {
    private const val STALE_MS = 7L * 24 * 3600 * 1000
    private const val RETRY_MS = 10L * 60 * 1000
    private const val FILE = "ir-apps.txt"
    private val SOURCE = listOf(
        "https://raw.githubusercontent.com/arman-org/android-direct-apps/main/dist/ir.json",
        "https://cdn.jsdelivr.net/gh/arman-org/android-direct-apps@main/dist/ir.json",
    )

    /** Well-known apps, or all of one maker's, whose package name alone doesn't show it. */
    private val KNOWN = listOf(
        // Banks and payment
        "mob.banking.android", "com.tosan.dara", "com.tosan.mobile.otpapp", "com.ada.mbank", "com.samanpr", "com.pmb.mobile",
        "com.dotin.wepod", "com.isc.bsinew", "com.sadadpsp.eva", "com.bpm.sekeh", "com.bmelat.mobile", "com.parsmobapp",
        "digital.neobank", "com.refahbank.dpi.android", "com.bki.mobilebanking.android", "com.sibche.aspardproject.app",
        // Exchanges
        "app.nobitex", "market.nobitex", "io.bitpin.app", "com.tabdeal", "cash.bit24",
        // The state and the operators
        "com.pdpsoft.android.saapa", "com.nrdc.android.pyh", "com.tamin.taminhamrah", "com.mytehran", "com.myirancell", "com.mtni.myirancell",
        // Messengers and stores
        "app.rbmain.a", "mobi.mmdt.ottplus", "com.gapafzar.messenger", "com.farsitel.bazaar",
        // Getting around, food, shopping
        "cab.snapp", "taxi.tap30", "com.snappbox.bikerapp", "com.snappmarket", "com.zoodfood.android", "com.jabamaguest",
        "org.rajman.neshan.traffic.tehran.navigator", "com.sheypoor.mobile", "com.bama.consumer", "com.nar.bimito",
        // Video, news, calendars
        "com.shatelland.namava.mobile", "com.gapfilm.app", "com.piccolo.footballi.server", "com.mobiliha.badesaba",
    )

    /** Made in Iran, but of no use without the VPN: other apps for Telegram, VPNs, browsers. */
    private val NEEDS_VPN = listOf("telegra", "telegram", "instagram", "whatsapp", "watsapp", "youtube", "vpn", "v2ray", "proxy", "browser")

    private val PACKAGE = Regex("[A-Za-z]\\w*(\\.\\w+)+")

    private val _version = MutableStateFlow(0)

    /** Changes when a new list was downloaded, so that [among] may say something else. */
    val version: StateFlow<Int> = _version

    private val file: File get() = File(Host.current.files, "geo/$FILE")

    /** The Iranian ones of [packages]. Reads files: not on the main thread. */
    fun among(packages: Collection<String>): Set<String> {
        if (packages.isEmpty()) return emptySet()
        val listed = runCatching { file.takeIf { it.isFile }?.readLines() }.getOrNull().orEmpty().toHashSet()
        val sites = runCatching { GeoRules.read(GeoRules.siteFile(SiteRules.IRAN)) }.getOrNull().orEmpty()
        return among(packages, listed, sites)
    }

    /** [sites] as in [SiteList]: "domain:digikala.com". */
    internal fun among(packages: Collection<String>, listed: Set<String>, sites: Collection<String>): Set<String> {
        val domains = sites.mapNotNullTo(HashSet()) { s -> s.substringAfter(':').takeIf { s.startsWith("domain:") || s.startsWith("full:") } }
        return packages.filterTo(LinkedHashSet()) { p ->
            val name = p.lowercase()
            NEEDS_VPN.none { it in name } && (name.startsWith("ir.") || KNOWN.any { p == it || p.startsWith("$it.") } || p in listed || domainOf(name) in domains)
        }
    }

    /** "com.digikala.app" → "digikala.com". */
    private fun domainOf(name: String): String = name.split('.').let { if (it.size < 2) "" else "${it[1]}.${it[0]}" }

    private val updating = AtomicBoolean()
    @Volatile private var triedAt = 0L

    /** Downloads the list in the background when there is none yet or it is over a week old. */
    fun sync() {
        val now = System.currentTimeMillis()
        if (now - file.lastModified() < STALE_MS || now - triedAt < RETRY_MS || !updating.compareAndSet(false, true)) return
        triedAt = now
        thread(isDaemon = true, name = "iranian-apps") {
            try {
                val apps = parse(GeoRules.fetch(SOURCE).decodeToString())
                file.parentFile?.mkdirs()
                GeoRules.writeAtomic(file, apps.joinToString("\n", postfix = "\n"))
                _version.value++
                LogBus.ok(null, "List of Iranian apps updated: ${apps.size} apps")
            } catch (e: Exception) {
                LogBus.w(null, "List of Iranian apps not updated: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                updating.set(false)
            }
        }
    }

    /** The package names in the downloaded file: {"country": "ir", "apps": ["cab.snapp.passenger", ...]}. */
    internal fun parse(text: String): List<String> {
        val apps = Json.parseToJsonElement(text).jsonObject["apps"]?.jsonArray.orEmpty().map { it.jsonPrimitive.content }.filter { PACKAGE.matches(it) }
        if (apps.size < 100) throw IOException("The downloaded list looks too small")
        return apps
    }
}

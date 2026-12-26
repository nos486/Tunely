package app.tunely

import app.tunely.data.AppRoutes
import app.tunely.data.Vault
import app.tunely.geo.IranianApps
import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class IranianAppsTest {
    private val sites = listOf(File("../app/src/main/assets/geo"), File("app/src/main/assets/geo")).first { it.isDirectory }.resolve("ir-site.txt").readLines()

    private fun among(vararg packages: String, listed: Set<String> = emptySet()) = IranianApps.among(packages.toList(), listed, sites)

    @Test fun knowsIranianAppsByTheirPackage() {
        val iranian = arrayOf("ir.divar", "com.digikala", "cab.snapp.passenger.play", "mob.banking.android.sepah", "com.aparat.filimo", "com.farsitel.bazaar")
        assertEquals(iranian.toSet(), among(*iranian))
    }

    @Test fun leavesOtherAppsAlone() {
        assertEquals(
            emptySet<String>(),
            among(
                "org.telegram.messenger", "com.whatsapp", "com.instagram.android", "com.google.android.youtube", "com.android.chrome", "com.google.android.gm",
                "com.twitter.android", "com.spotify.music", "com.openai.chatgpt", "com.sec.android.app.camera", "com.samsung.android.messaging", "com.android.settings",
                "com.microsoft.office.outlook", "com.discord", "org.mozilla.firefox", "com.netflix.mediaclient", "irc.client", "android",
            ),
        )
    }

    @Test fun iranianAppsThatNeedTheVpnStayInIt() {
        assertEquals(emptySet<String>(), among("ir.ilmili.telegraph", "ir.some.vpn", "com.zarebin.browser", listed = setOf("com.zarebin.browser")))
    }

    @Test fun theDownloadedListCountsToo() {
        assertEquals(setOf("com.example.bill"), among("com.example.bill", "com.example.other", listed = setOf("com.example.bill")))
    }

    @Test fun readsTheDownloadedList() {
        fun file(names: List<String>) = names.joinToString(",", "{\"country\":\"ir\",\"apps\":[", "]}") { "\"$it\"" }
        val names = (1..120).map { "com.app.n$it" }
        assertEquals(names, IranianApps.parse(file(names + "not a package")))
        assertThrows(IOException::class.java) { IranianApps.parse(file(names.take(5))) }
    }

    @Test fun suggestsOnlyWhatTheUserHasNotDecided() {
        val apps = setOf("ir.a", "ir.b", "ir.c", "ir.d")
        val v = Vault(appRoutes = AppRoutes(mapOf("ir.a" to AppRoutes.DIRECT, "ir.b" to "own")), directAsked = setOf("ir.c"))
        assertEquals(setOf("ir.d"), v.directToSuggest(apps))
        // The others go direct already.
        assertEquals(emptySet<String>(), v.copy(appRoutes = v.appRoutes.copy(othersDirect = true)).directToSuggest(apps))
    }
}

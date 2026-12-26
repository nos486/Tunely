package app.tunely

import app.tunely.data.ExitIp
import app.tunely.data.Kind
import app.tunely.data.Profile
import app.tunely.data.Vault
import app.tunely.service.IpChecks
import app.tunely.service.Phase
import app.tunely.service.TunnelStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ExitIpTest {
    @Test
    fun readsCloudflareTrace() {
        val r = ExitIp.parse("fl=1f1\nh=1.1.1.1\nip=203.0.113.7\nts=1.2\nvisit_scheme=https\ncolo=FRA\nloc=DE\ntls=TLSv1.3\n", 5)
        assertEquals(ExitIp("203.0.113.7", "DE", 5), r)
        assertEquals("\uD83C\uDDE9\uD83C\uDDEA", r!!.flag)
        assertEquals("Germany", r.countryName)
    }

    @Test
    fun readsJsonAnswers() {
        assertEquals(ExitIp("203.0.113.7", "NL"), ExitIp.parse("""{"ip":"203.0.113.7","country":"NL"}""", 0))
        assertEquals(
            ExitIp("2001:db8::1", "FR"),
            ExitIp.parse("""{"ip": "2001:db8::1", "success": true, "country": "France", "country_code": "FR"}""", 0),
        )
    }

    @Test
    fun unknownCountryHasNoFlag() {
        for (loc in listOf("XX", "T1", "")) {
            val r = ExitIp.parse("ip=203.0.113.7\nloc=$loc\n", 0)!!
            assertEquals("", r.country)
            assertEquals("", r.flag)
            assertEquals("", r.countryName)
        }
    }

    @Test
    fun rejectsAnswersWithoutAnAddress() {
        assertNull(ExitIp.parse("<html>blocked</html>", 0))
        assertNull(ExitIp.parse("""{"ip":"nope","country":"DE"}""", 0))
        assertNull(ExitIp.parse("", 0))
    }

    @Test
    fun exitKeyFollowsTheServerNotTheName() {
        val a = Profile(kind = Kind.XRAY, xrayLink = "vless://id@a.example:443?x=1#One")
        assertEquals(a.exitKey, a.copy(name = "New", xrayLink = "vless://id@a.example:443?x=1#Two").exitKey)
        assertNotEquals(a.exitKey, a.copy(xrayLink = "vless://id@b.example:443?x=1#One").exitKey)
    }

    @Test
    fun everyConnectionThatIsUpGetsItsFlagNotOnlyTheVpnsOne() {
        val now = 100 * 60_000L
        fun v2(id: String) = Profile(id = id, kind = Kind.XRAY, xrayLink = "vless://id@$id.example:443")
        val top = v2("top")
        val beside = v2("beside")
        val ssh = Profile(id = "ssh", host = "ssh.example")
        val off = v2("off")
        val vault = Vault(profiles = listOf(top, beside, ssh, off), exitIps = mapOf("top" to ExitIp("203.0.113.7", "DE", now - 1_000)))
        val up = TunnelStatus(phase = Phase.CONNECTED, since = now - 5_000, proxyPort = 1080)
        fun due(v: Vault, s: Map<String, TunnelStatus>, tries: Map<String, Int> = emptyMap()) = IpChecks.due(v, s, now, tries).map { it.id }

        assertEquals(listOf("beside", "off"), due(vault, mapOf("top" to up, "beside" to up)))
        // One that isn't V2Ray is asked only once it is up.
        assertEquals(listOf("ssh"), due(vault, mapOf("top" to up, "beside" to up.copy(phase = Phase.CONNECTING), "ssh" to up), mapOf(beside.exitKey to 2, off.exitKey to 2)))
        // After a reconnect: an old answer, or one without a country, is asked for again.
        fun with(e: ExitIp) = Vault(profiles = listOf(top), exitIps = mapOf("top" to e))
        assertEquals(emptyList<String>(), due(with(ExitIp("203.0.113.7", "DE", now - 60_000)), mapOf("top" to up)))
        assertEquals(listOf("top"), due(with(ExitIp("203.0.113.7", "DE", now - 11 * 60_000)), mapOf("top" to up)))
        assertEquals(listOf("top"), due(with(ExitIp("203.0.113.7", "", now - 60_000)), mapOf("top" to up)))
    }
}

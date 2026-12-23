package app.tunely

import app.tunely.data.ExitIp
import app.tunely.data.Kind
import app.tunely.data.Profile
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
}

package app.tunely

import app.tunely.data.AuthType
import app.tunely.data.Forward
import app.tunely.data.Kind
import app.tunely.data.Profile
import app.tunely.data.ShareLinks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class ShareLinksTest {
    private val ssh = Profile(
        id = "abc", name = "Germany SSH", host = "1.2.3.4", port = 2222, username = "root",
        authType = AuthType.KEY, privateKey = "-----BEGIN KEY-----\nxyz\n-----END KEY-----\n", passphrase = "pp",
        jumpIds = listOf("other"), forwards = listOf(Forward(bindPort = 9000)), active = true, proxyPort = 10900,
    )

    @Test
    fun sshRoundTripKeepsSecretsAndDropsLocalState() {
        val link = ShareLinks.encode(ssh)
        assertTrue(link.startsWith("tunely://"))
        assertTrue(link.endsWith("#Germany%20SSH"))
        val back = ShareLinks.decode(link)
        assertNotEquals("abc", back.id)
        assertFalse(back.active)
        assertTrue(back.jumpIds.isEmpty())
        assertEquals(ssh.privateKey, back.privateKey)
        assertEquals("pp", back.passphrase)
        assertEquals(2222, back.port)
        assertEquals(9000, back.forwards.single().bindPort)
        assertEquals(10900, back.proxyPort)
    }

    @Test
    fun v2rayRoundTripAndPlainLinks() {
        val v = Profile(kind = Kind.XRAY, name = "NL", host = "h.com", port = 443, xrayLink = "vless://u@h.com:443?security=tls#NL")
        val back = ShareLinks.decode(ShareLinks.encode(v))
        assertEquals(Kind.XRAY, back.kind)
        assertEquals(v.xrayLink, back.xrayLink)

        val plain = ShareLinks.decode("trojan://pw@t.example:443#Trojan%20one")
        assertEquals(Kind.XRAY, plain.kind)
        assertEquals("Trojan one", plain.name)
        assertEquals("t.example", plain.host)
    }

    @Test
    fun manyLinksSubscriptionsAndJunk() {
        val text = ShareLinks.encodeAll(listOf(ssh)) + "\n\nhello\nvless://u@h.com:443#x\n"
        val (list, bad) = ShareLinks.decodeAll(text)
        assertEquals(2, list.size)
        assertEquals(1, bad)
        val sub = Base64.getEncoder().encodeToString("vless://u@a.com:443#a\nss://YWVzLTI1Ni1nY206cHc@b.com:8388#b".toByteArray())
        assertEquals(2, ShareLinks.decodeAll(sub).first.size)
    }
}

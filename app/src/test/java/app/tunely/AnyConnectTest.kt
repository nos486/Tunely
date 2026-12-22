package app.tunely

import app.tunely.anyconnect.AnyConnectServer
import app.tunely.anyconnect.AuthForm
import app.tunely.tunnel.ServerTrust
import app.tunely.tunnel.VpnConfigException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

class AnyConnectTest {
    @Test
    fun readsAddressesTheWayPeopleWriteThem() {
        fun check(text: String, host: String, port: Int, path: String, back: String) {
            val s = AnyConnectServer.parse(text)
            assertEquals(AnyConnectServer(host, port, path), s)
            assertEquals(back, s.toString())
            assertEquals(s, AnyConnectServer.parse(back))
        }
        check(" vpn.example.com ", "vpn.example.com", 443, "/", "vpn.example.com")
        check("vpn.example.com:4443", "vpn.example.com", 4443, "/", "vpn.example.com:4443")
        check("https://vpn.example.com/", "vpn.example.com", 443, "/", "vpn.example.com")
        check("https://vpn.example.com:444/?secret", "vpn.example.com", 444, "/?secret", "vpn.example.com:444/?secret")
        check("vpn.example.com/staff", "vpn.example.com", 443, "/staff", "vpn.example.com/staff")
        check("https://192.0.2.7:8443", "192.0.2.7", 8443, "/", "192.0.2.7:8443")
        check("[2001:db8::7]:8443", "2001:db8::7", 8443, "/", "[2001:db8::7]:8443")
        for (bad in listOf("", "http://vpn.example.com", "vpn example com", "https://")) {
            assertThrows(bad, VpnConfigException::class.java) { AnyConnectServer.parse(bad) }
        }
    }

    @Test
    fun readsTheFormsOfOcserv() {
        val first = AuthForm.parse(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <config-auth client="vpn" type="auth-request">
            <version who="sg">0.1(1)</version>
            <auth id="main">
            <message>Please enter your username.</message>
            <form method="post" action="/auth">
            <input type="text" name="username" label="Username:" />
            <select name="group_list" label="GROUP:"><option value="Staff">Staff</option><option selected="true">R & D</option></select>
            </form></auth>
            </config-auth>
            """.trimIndent(),
        )
        assertFalse(first.complete)
        assertFalse(first.refused)
        assertEquals("/auth", first.action)
        assertEquals(listOf("username"), first.fields.map { it.name })
        assertEquals(listOf("Staff" to "Staff", "R & D" to "R & D"), first.groups)
        assertEquals("R & D", first.suggestedGroup)

        val again = AuthForm.parse(
            """<config-auth client="vpn" type="auth-request"><auth id="main"><message>Login failed.
            Please enter your password.</message><form method="post" action="/auth"><input type="password" name="password" label="Password:"/></form></auth></config-auth>""",
        )
        assertTrue(again.refused)
        assertEquals("Login failed. Please enter your password.", again.message)
    }

    @Test
    fun readsTheFormsOfCisco() {
        val opaque = """<opaque is-for="sg"><tunnel-group>Staff</tunnel-group><config-hash>1580000000000</config-hash></opaque>"""
        val form = AuthForm.parse(
            """<?xml version="1.0" encoding="UTF-8"?>
            <config-auth client="vpn" type="auth-request" aggregate-auth-version="2">$opaque
            <auth id="main"><title>Login</title><message>Please enter your username and password.</message><banner></banner>
            <error id="13" param1="" param2="">Login denied. %s</error>
            <form><input type="text" name="username" label="Username:"></input><input type="password" name="password" label="Password:"></input>
            <input type="hidden" name="csrf" value="a&amp;b"/></form></auth></config-auth>""",
        )
        assertEquals(opaque, form.opaque)
        assertEquals("", form.action)
        assertEquals("Login denied.", form.error)
        assertTrue(form.refused)
        assertEquals("a&b", form.fields.last().value)
        assertFalse(form.wantsHostScan)

        val done = AuthForm.parse("""<config-auth type="complete"><session-id>1</session-id><session-token>AB@12@34</session-token></config-auth>""")
        assertTrue(done.complete)
        assertEquals("AB@12@34", done.token)
    }

    @Test
    fun refusesWhatIsNoForm() {
        val attack = """<?xml version="1.0"?><!DOCTYPE a [<!ENTITY x SYSTEM "file:///etc/passwd">]><config-auth type="complete"><session-token>&x;</session-token></config-auth>"""
        for (bad in listOf("", "<html><body>Hello</body></html>", "<config-auth", attack)) {
            assertThrows(IOException::class.java) { AuthForm.parse(bad) }
        }
    }

    @Test
    fun knowsWhichServersACertificateIsFor() {
        val pem = """
        -----BEGIN CERTIFICATE-----
        MIIB2TCCAX+gAwIBAgIUdOfrQnQKxFqR7st6hHx6/tutm2gwCgYIKoZIzj0EAwIw
        HDEaMBgGA1UEAwwRb3RoZXIuZXhhbXBsZS5vcmcwIBcNMjYxMjIyMTQwMTQyWhgP
        MjEyNjExMjgxNDAxNDJaMBwxGjAYBgNVBAMMEW90aGVyLmV4YW1wbGUub3JnMFkw
        EwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEny6AajxtujOUTWR5q/V98pWhw/URGtGx
        uzgDaLPVwYjzSPvmPoYWQnkHN/yiEve/fjl8XFQ72FlmOYmnt9NshKOBnDCBmTAd
        BgNVHQ4EFgQUcjKCLFiAQWE86LuhCEfd7QG8GLgwHwYDVR0jBBgwFoAUcjKCLFiA
        QWE86LuhCEfd7QG8GLgwDwYDVR0TAQH/BAUwAwEB/zBGBgNVHREEPzA9gg92cG4u
        ZXhhbXBsZS5jb22CEiouY29ycC5leGFtcGxlLmNvbYcEwAACB4cQIAENuAAAAAAA
        AAAAAAAABzAKBggqhkjOPQQDAgNIADBFAiEAzhK8K+pi8EF4d4LWg+jcOmpPHhU7
        kzMO9J0pqbGoZA0CIF2y2ao5mKSQ2KonKEOmKw1FqPf+YTAv5UL9Y036ktyg
        -----END CERTIFICATE-----
        """.trimIndent()
        val cert = CertificateFactory.getInstance("X.509").generateCertificate(pem.byteInputStream()) as X509Certificate
        for (yes in listOf("vpn.example.com", "VPN.example.com.", "a.corp.example.com", "192.0.2.7", "2001:db8:0::7")) {
            assertTrue(yes, ServerTrust.names(cert, yes))
        }
        // The common name doesn't count: nothing has relied on it for years.
        for (no in listOf("example.com", "other.example.org", "a.b.corp.example.com", "corp.example.com", "192.0.2.8", "xvpn.example.com")) {
            assertFalse(no, ServerTrust.names(cert, no))
        }
    }
}

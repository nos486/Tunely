package app.tunely.mac

import app.tunely.Host
import app.tunely.data.KeyhanLogin
import app.tunely.data.KeyhanServer
import app.tunely.data.Kind
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.keyhan.KeyhanException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

/** Tunely's side of Keyhan, against a script that answers like the small Linux. */
class KeyhanTest {
    private val dir: File = Files.createTempDirectory("tunely").toFile()
    private val heard = File(dir, "heard")
    private val asked = mutableListOf<String>()
    private var beside = emptyList<String>()

    private val help = object : KeyhanHelp {
        override fun lookup(name: String) = if (name == "gone.example.com") null else "192.0.2.${name.length}"
        override fun reachBeside(servers: List<String>) { beside = servers }
        override fun ask(profile: Profile, title: String, hint: String, choices: List<String>): String? {
            asked += listOf(title, hint, choices.joinToString("/")).joinToString("|")
            return choices.firstOrNull() ?: "12 34"
        }
        override fun tell(profile: Profile, title: String, text: String, copy: String) { asked += "$title|$copy" }
        override fun enough(profile: Profile) = Unit
    }

    private val profile = Profile(
        kind = Kind.KEYHAN, password = "secret",
        keyhan = KeyhanLogin(
            module = 5, params = "AAEC", userId = 7, machineId = -2, localIp = "10.2.0.9", dnsServers = listOf("10.0.0.53"),
            servers = listOf(KeyhanServer("gone.example.com", 1), KeyhanServer("vpn.example.com", 2, "Main")),
        ),
    )

    private fun link(script: String): KeyhanLink {
        val f = File(dir, "small-linux")
        f.writeText("#!/bin/bash\necho \"args $*\" > $heard\nhear() { IFS= read -r l && echo \"\$l\" >> $heard; }\n$script")
        f.setExecutable(true)
        return KeyhanLink(listOf(f.path), File(dir, "console"), profile, 1085, help)
    }

    private fun b64(s: String) = KeyhanLink.encode(s)

    @Test fun signsInAsksAndRemembers() {
        Host.current = MacHost(dir, File(dir, "none/xray"), { ByteArray(32) })
        Store.init()
        Store.setKeyhanOn(true)
        Store.upsert(profile)
        val k = link(
            """
            echo ready
            while hear && [ "${'$'}l" != connect ]; do :; done
            echo "log ${b64("Signing in")}"; echo "want-method 12"; hear
            echo "want-code ${b64("0912")}"; hear
            echo "register ${b64("ABCD")}"
            echo "address 10.2.0.77"; echo "server 198.51.100.1 3 ${b64("Second")}"; echo "random 1"
            echo up; echo "traffic 10 2000"
            hear || echo bye >> $heard
            """.trimIndent(),
        )
        k.connect()
        val lines = heard.readLines()
        assertEquals("args --bridge 1085 ${KeyhanLink.card(-2)} $dir/console", lines[0])
        assertTrue(lines[1].startsWith("time "))
        assertEquals(
            listOf("module 5 AAEC", "password ${b64("secret")}", "user 7", "client 999 -2", "address 10.2.0.9", "version 6 11 1 44903"),
            lines.subList(2, 8),
        )
        assertEquals(listOf("dns 10.0.0.53", "server 192.0.2.15 2 ${b64("Main")}", "connect", "method 4", "code ${b64("12 34")}"), lines.subList(9, 14))
        assertEquals(listOf("Sign in to Keyhan with||One-time code/Approve in the authenticator app", "Keyhan code|Enter the code sent to 0912|", "Register this Mac|ABCD"), asked)
        assertEquals(listOf("192.0.2.15"), beside)
        val now = Store.keyhan!!.keyhan!!
        assertEquals("10.2.0.77", now.localIp)
        assertEquals(listOf(KeyhanServer("198.51.100.1", 3, "Second")), now.servers)
        assertTrue(now.random && k.isAlive())
        while (k.received == 0L) Thread.sleep(10)
        assertEquals(10L to 2000L, k.sent to k.received)
        k.close()
        assertFalse(k.isAlive())
        assertEquals("bye", heard.readLines().last())
    }

    @Test fun saysWhatWentWrong() {
        val wrong = link("echo ready; while hear && [ \"\$l\" != connect ]; do :; done; echo 'failed 0 ${b64("Wrong Keyhan password")}'; cat > /dev/null")
        assertEquals("Wrong Keyhan password", assertThrows(KeyhanException::class.java) { wrong.connect() }.message)
        wrong.close()
        // The one before has let go, or this would wait for it.
        val stops = link("exit 0")
        assertEquals("Keyhan's small Linux stopped", assertThrows(IOException::class.java) { stops.connect() }.message)
        stops.close()
        val ends = link("echo ready; while hear && [ \"\$l\" != connect ]; do :; done; echo up; sleep 0.3; echo 'failed 0 ${b64("Ended")}'; cat > /dev/null")
        ends.connect()
        while (ends.isAlive()) Thread.sleep(10)
        assertEquals("Ended", ends.endReason)
        ends.close()
    }
}

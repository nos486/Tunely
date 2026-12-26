package app.tunely

import app.tunely.data.Profile
import app.tunely.data.Usage
import app.tunely.data.UsageHistory
import app.tunely.data.Used
import app.tunely.service.Link
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.InputStream
import java.nio.file.Files as Paths

class UsageTest {
    private val dir: File = Paths.createTempDirectory("tunely").toFile()
    private val file = File(dir, "usage.json")

    private class Files(override val files: File) : Host {
        override fun encrypt(plain: ByteArray) = plain
        override fun decrypt(data: ByteArray) = data
        override fun setting(name: String, default: Int) = default
        override fun setSetting(name: String, value: Int) = Unit
        override fun asset(name: String): InputStream = throw UnsupportedOperationException()
        override fun alert(id: Int, title: String, text: String) = Unit
        override fun ask(profile: Profile, title: String, hint: String): String? = null
        override fun xray(onMessage: (String) -> Unit): XrayCore = throw UnsupportedOperationException()
        override fun keyhan(profile: Profile, socksPort: Int, onDns: (List<String>) -> Unit): Link = throw UnsupportedOperationException()
        override fun vpnUp(profile: Profile, socksPort: Int) = Unit
        override fun vpnWait(profileId: String) = Unit
        override fun vpnDown(profileId: String) = Unit
    }

    /** Usage is one for the whole program, so what it has seen goes on from test to test. */
    private var t = System.currentTimeMillis()

    @Before fun start() {
        Host.current = Files(dir)
        Usage.init()
        Usage.report(emptyMap(), now = t)
    }

    @After fun end() {
        Usage.stopped()
        dir.deleteRecursively()
    }

    @Test fun sumsBecomeSpeedsAndDays() {
        Usage.report(mapOf("a" to Used(1_000, 5_000)), now = t + 1_000, today = 100)
        assertEquals(listOf("a" to Used(1_000, 5_000)), Usage.speeds.value)
        Usage.report(mapOf("a" to Used(1_500, 9_000), "b" to Used(1, 0)), now = t + 3_000, today = 100)
        assertEquals(listOf("a" to Used(250, 2_000), "b" to Used(0, 0)), Usage.speeds.value)
        // Nobody looked for a while, and it is the next day.
        Usage.report(mapOf("a" to Used(1_500, 9_000), "b" to Used(1, 700)), now = t + 60_000, today = 101)
        assertTrue(Usage.speeds.value.isEmpty())
        val h = Usage.history.value
        assertEquals(listOf("a" to Used(1_500, 9_000), "b" to Used(1, 700)), h.apps(2, 101))
        assertEquals(listOf("b" to Used(0, 700)), h.apps(1, 101))
        assertEquals(listOf(Used(), Used(1_501, 9_000), Used(0, 700)), h.daily(3, 101))
        assertEquals(listOf(Used(1, 0), Used(0, 700)), h.daily(2, 101, "b"))
        assertEquals(mapOf("a" to t + 3_000, "b" to t + 60_000), h.last)
    }

    @Test fun isWrittenNowAndThenAndRead() {
        Usage.report(mapOf("a" to Used(10, 20)), now = t + 1_000, today = 100)
        assertFalse(file.exists())
        Usage.report(mapOf("a" to Used(11, 20)), now = t + 11 * 60_000, today = 100)
        assertTrue(file.exists())
        Usage.report(mapOf("a" to Used(12, 20)), now = t + 12 * 60_000, today = 100)
        Usage.stopped()
        val before = Usage.history.value
        Usage.init()
        assertEquals(before, Usage.history.value)
        assertEquals(Used(12, 20), before.days[100]!!["a"])
        // A file that can't be read is an empty one.
        file.writeText("{")
        Usage.init()
        assertEquals(UsageHistory(), Usage.history.value)
    }

    @Test fun orderOfSpeedsStaysCalm() {
        Usage.started(null)
        assertTrue(Usage.counting.value)
        Usage.report(mapOf("a" to Used(0, 90_000), "b" to Used(0, 1_000)), now = t + 1_000)
        // One quiet second changes nothing, and an app that has stopped goes after a while.
        Usage.report(mapOf("a" to Used(0, 90_000), "b" to Used(0, 2_000)), now = t + 2_000)
        assertEquals(listOf("a" to Used(), "b" to Used(0, 1_000)), Usage.speeds.value)
        for (s in 3..12) Usage.report(mapOf("a" to Used(0, 90_000), "b" to Used(0, s * 1_000L)), now = t + s * 1_000)
        assertEquals(listOf("b" to Used(0, 1_000)), Usage.speeds.value)
        Usage.stopped()
        assertFalse(Usage.counting.value)
        assertTrue(Usage.speeds.value.isEmpty())
    }

    @Test fun aSignOfLifeIsNoUse() {
        Usage.report(mapOf("a" to Used(0, 9_000), "b" to Used(0, 50)), mapOf("a" to t - 60_000, "b" to 0), t + 1_000, today = 100)
        assertEquals(mapOf("a" to t - 60_000), Usage.history.value.last)
        assertEquals(setOf("a", "b"), Usage.speeds.value.map { it.first }.toSet())
        // It stays what it was, and is never later than now.
        Usage.report(mapOf("a" to Used(0, 9_050), "b" to Used(0, 9_000)), mapOf("a" to 0, "b" to t + 99_000), t + 2_000, today = 100)
        assertEquals(mapOf("a" to t - 60_000, "b" to t + 2_000), Usage.history.value.last)
    }

    @Test fun oldDaysGo() {
        Usage.report(mapOf("a" to Used(1, 1)), now = t + 1_000, today = 100)
        Usage.report(mapOf("a" to Used(1, 1), "b" to Used(1, 1)), now = t + 2_000, today = 100L + Usage.KEEP_DAYS)
        assertEquals(setOf(100L + Usage.KEEP_DAYS), Usage.history.value.days.keys)
        assertEquals(setOf("b"), Usage.history.value.last.keys)
        Usage.clear()
        assertEquals(UsageHistory(), Usage.history.value)
    }
}

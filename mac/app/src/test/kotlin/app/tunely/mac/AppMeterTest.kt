package app.tunely.mac

import app.tunely.Host
import app.tunely.data.Usage
import app.tunely.data.Used
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AppMeterTest {
    private val dir: File = Files.createTempDirectory("tunely").toFile()

    private fun waitFor(what: String, ok: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!ok()) {
            if (System.currentTimeMillis() > end) throw AssertionError("$what: ${Usage.history.value}")
            Thread.sleep(20)
        }
    }

    @Test fun nettopBecomesApps() {
        Host.current = MacHost(dir, File(dir, "xray"), { ByteArray(32) })
        Usage.init()
        // Says one sample after another, whenever the test wants the next.
        val samples = File(dir, "samples").apply { mkdirs() }
        fun say(n: Int, vararg lines: String) = File(samples, "$n.tmp").run {
            writeText(",bytes_in,bytes_out,\n" + lines.joinToString("") { "$it,\n" })
            renameTo(File(samples, "$n"))
        }
        val asked = mutableListOf<Int>()
        var looks = 0
        val meter = AppMeter(
            own = listOf("/Applications/Tunely.app/"),
            nettop = { sec ->
                synchronized(asked) { asked += sec }
                ProcessBuilder("/bin/bash", "-c", "n=1; while :; do if [ -f $samples/\$n ]; then cat $samples/\$n; n=\$((n+1)); else sleep 0.02; fi; done").start()
            },
            paths = { pids ->
                if (++looks > 1) emptyMap() else mapOf(
                    10 to "/Applications/Google Chrome.app/Contents/Frameworks/Google Chrome Framework.framework/Helpers/Google Chrome Helper.app/Contents/MacOS/Google Chrome Helper",
                    11 to "/usr/libexec/trustd", 12 to "/Applications/Tunely.app/Contents/app/resources/xray", 13 to "/opt/homebrew/bin/git",
                ).filterKeys { it in pids }
            },
        )
        meter.start()
        assertTrue(Usage.counting.value)
        // What was used before is not counted, and neither is Tunely.
        say(1, "Google Chrome H.10,1000,10", "trustd.11,5,5", "xray.12,900,900")
        say(2, "Google Chrome H.10,51000,2010", "trustd.11,6,7", "xray.12,99900,99900", "git.13,300,30")
        // Process 13 is another program now, one that ended at once.
        say(3, "Google Chrome H.10,51000,2010", "trustd.11,6,7", "curl.13,40,4")
        say(4)
        waitFor("four samples") { Usage.history.value.last.size == 4 }
        meter.stop()
        assertFalse(Usage.counting.value)
        val apps = Usage.history.value.days.values.single()
        assertEquals(
            mapOf(
                "/Applications/Google Chrome.app" to Used(2_000, 50_000), AppMeter.SYSTEM to Used(2, 1),
                "/opt/homebrew/bin/git" to Used(30, 300), "curl" to Used(4, 40),
            ),
            apps,
        )
        assertEquals(listOf("Google Chrome", "macOS", "git", "curl"), apps.keys.map(AppMeter::name).sortedBy { listOf("Google Chrome", "macOS", "git", "curl").indexOf(it) })

        // Once somebody looks, it says something every second.
        meter.start()
        val looking = CoroutineScope(Dispatchers.Default).also { it.launch { Usage.watch() } }
        waitFor("a look") { synchronized(asked) { asked.last() == 1 } }
        looking.cancel()
        waitFor("nobody looks") { synchronized(asked) { asked.last() == 10 } }
        meter.stop()
    }
}

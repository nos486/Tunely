package app.tunely.mac

import app.tunely.Host
import app.tunely.data.Store
import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.MessageDigest

class UpdatesTest {
    private val dir: File = Files.createTempDirectory("tunely").toFile()
    private val app = File(dir, "Applications/Tunely.app").apply { mkdirs() }
    private val files = File(dir, "files").apply { mkdirs() }

    /** What GitHub has, by path. */
    private val served = HashMap<String, ByteArray>()
    private val ranges = mutableListOf<String?>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { x ->
            val body = served[x.requestURI.path]
            val range = x.requestHeaders.getFirst("Range")
            if (x.requestURI.path.endsWith(".dmg")) ranges += range
            when {
                body == null -> x.sendResponseHeaders(404, -1)
                range != null -> {
                    val rest = body.drop(range.removePrefix("bytes=").removeSuffix("-").toInt()).toByteArray()
                    x.sendResponseHeaders(206, rest.size.toLong())
                    x.responseBody.write(rest)
                }
                else -> {
                    x.sendResponseHeaders(200, body.size.toLong())
                    x.responseBody.write(body)
                }
            }
            x.close()
        }
        start()
    }
    private val base = "http://127.0.0.1:${server.address.port}"

    /** Stands for Tunely, which has to end before it is replaced. */
    private val running: Process = ProcessBuilder("sleep", "60").start()

    @Before fun start() {
        val host = MacHost(files, File(dir, "xray"), { ByteArray(32) }, SystemProxy(File(dir, "p.json")) { Finished(0, "") })
        Host.current = host
        Store.init()
    }

    @After fun end() {
        running.destroyForcibly()
        server.stop(0)
    }

    private fun publish(version: String, image: ByteArray, sha: String = sha(image)) {
        served["/debug/mac.json"] = """{"version":"$version","sha256":"$sha","size":${image.size},"later":1}""".toByteArray()
        served["/v$version/tunely-v$version-mac.dmg"] = image
    }

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    /** Copies instead of mounting: the "app" that comes out holds the image's bytes. */
    private fun fakeMac(c: List<String>): Finished {
        if (c[0].endsWith("hdiutil") && c[1] == "attach") {
            File(c[c.indexOf("-mountpoint") + 1], "Tunely.app").apply { mkdirs() }.resolve("content").writeBytes(File(c.last()).readBytes())
        }
        if (c[0].endsWith("hdiutil") && c[1] == "detach") File(c.last(), "Tunely.app").deleteRecursively()
        if (c[0].endsWith("ditto")) File(c[1]).copyRecursively(File(c[2]))
        return Finished(0, "")
    }

    private fun updates(version: String, command: (List<String>) -> Finished = ::fakeMac) =
        Updates(files, version, app, base, running.pid(), command) { running.destroy() }

    private fun waitFor(what: String, ok: () -> Boolean) {
        repeat(300) {
            if (ok()) return
            Thread.sleep(100)
        }
        throw AssertionError(what)
    }

    @Test fun comparesVersions() {
        assertTrue(Updates.isNewer("0.11.0", "0.10.9"))
        assertTrue(Updates.isNewer("1.0.0", "0.99.99"))
        assertFalse(Updates.isNewer("0.11.0", "0.11.0"))
        assertFalse(Updates.isNewer("0.9.0", "0.11.0"))
        // A test build can always go to a release.
        assertTrue(Updates.isNewer("0.11.0", "test-31"))
        assertFalse(Updates.isNewer("../x", "0.1.0"))
    }

    @Test fun looksForNewerOnes() {
        val u = updates("0.11.0")
        u.look(quiet = true)
        assertEquals(UpdateState.Idle, u.state.value)
        u.look(quiet = false)
        assertEquals("There is no Mac version on GitHub yet", (u.state.value as UpdateState.Failed).message)
        publish("0.11.0", ByteArray(10))
        u.look(quiet = false)
        assertTrue(u.state.value is UpdateState.UpToDate)
        publish("0.12.0", ByteArray(10))
        u.look(quiet = false)
        assertEquals("0.12.0", (u.state.value as UpdateState.Available).release.version)
        publish("0.12/../../evil", ByteArray(10))
        u.look(quiet = false)
        assertTrue(u.state.value is UpdateState.Failed)
    }

    @Test fun replacesTheAppAfterItEnded() {
        assumeTrue(!System.getProperty("os.name").startsWith("Mac"))
        File(app, "content").writeText("old")
        val image = ByteArray(300_000) { (it % 251).toByte() }
        publish("0.12.0", image)
        // A download that was cut off before.
        File(files, "update").mkdirs()
        File(files, "update/tunely-v0.12.0-mac.dmg").writeBytes(image.copyOf(100_000))
        val u = updates("0.11.0")
        u.look(quiet = false)
        u.installNow((u.state.value as UpdateState.Available).release)
        assertEquals(listOf<String?>("bytes=100000-"), ranges)
        waitFor("the app was not replaced") { File(app, "content").readBytes().contentEquals(image) }
        waitFor("something was left") { app.parentFile.list()!!.toList() == listOf("Tunely.app") }
        assertFalse(File(files, "update/failed").exists())
    }

    @Test fun keepsTheAppWhenSomethingIsWrong() {
        File(app, "content").writeText("old")
        publish("0.12.0", ByteArray(1000), sha = sha(ByteArray(3)))
        val u = updates("0.11.0")
        u.look(quiet = false)
        val r = (u.state.value as UpdateState.Available).release
        u.installNow(r)
        assertEquals("The download was damaged. Try again", (u.state.value as UpdateState.Failed).message)

        publish("0.12.0", ByteArray(1000))
        val unsigned = updates("0.11.0") { c -> if (c[0].endsWith("codesign")) Finished(1, "bad signature") else fakeMac(c) }
        unsigned.look(quiet = false)
        unsigned.installNow((unsigned.state.value as UpdateState.Available).release)
        assertTrue((unsigned.state.value as UpdateState.Failed).message.contains("bad signature"))
        assertTrue(running.isAlive)
        assertEquals("old", File(app, "content").readText())
        assertEquals(listOf("Tunely.app"), app.parentFile.list()!!.toList())
    }

    /** With macOS's own programs, and an app that is really opened afterwards. */
    @Test fun replacesARealApp() {
        assumeTrue(System.getProperty("os.name").startsWith("Mac"))
        val opened = File(dir, "opened")
        fun make(at: File, says: String) {
            val program = File(at, "Contents/MacOS/Tunely").apply { parentFile.mkdirs() }
            program.writeText("#!/bin/bash\necho $says > '${opened.path}'\n")
            program.setExecutable(true)
            File(at, "Contents/Info.plist").writeText(
                """<?xml version="1.0" encoding="UTF-8"?><plist version="1.0"><dict><key>CFBundleExecutable</key><string>Tunely</string>""" +
                    """<key>CFBundleIdentifier</key><string>app.tunely.mac.test</string><key>CFBundlePackageType</key><string>APPL</string></dict></plist>""",
            )
            assertEquals(0, run("/usr/bin/codesign", "--force", "--sign", "-", at.path).code)
        }
        make(app, "old")
        val content = File(dir, "content")
        make(File(content, "Tunely.app"), "new")
        val image = File(dir, "new.dmg")
        val made = run("/usr/bin/hdiutil", "create", "-ov", "-volname", "Tunely", "-srcfolder", content.path, "-format", "UDZO", image.path, timeoutSec = 120)
        assertEquals(made.output, 0, made.code)
        publish("0.12.0", image.readBytes())
        val u = updates("0.11.0") { run(*it.toTypedArray(), timeoutSec = 120) }
        u.look(quiet = false)
        u.installNow((u.state.value as UpdateState.Available).release)
        assertFalse("${u.state.value}", u.state.value is UpdateState.Failed)
        waitFor("the new app was not opened. ${File(files, "update/failed").takeIf { it.exists() }?.readText()}") { opened.exists() && opened.readText().trim() == "new" }
        assertEquals(listOf("Tunely.app"), app.parentFile.list()!!.toList())
    }
}

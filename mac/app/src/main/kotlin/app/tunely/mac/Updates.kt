package app.tunely.mac

import app.tunely.data.LogBus
import app.tunely.data.Store
import app.tunely.service.TunnelHub
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.nio.file.Files
import java.security.MessageDigest

/** The newest Mac app, as the release says it in mac.json. */
@Serializable
data class Release(val version: String, val sha256: String, val size: Long = 0)

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data class UpToDate(val release: Release) : UpdateState
    data class Available(val release: Release) : UpdateState
    /** [part] is 0..1. */
    data class Downloading(val release: Release, val part: Float) : UpdateState
    data class Installing(val release: Release) : UpdateState
    data class Failed(val message: String, val release: Release? = null) : UpdateState
}

/**
 * Updates Tunely from its GitHub releases (.github/workflows/android.yml makes them). The new app is
 * put next to this one while Tunely runs; update.sh swaps the two after Tunely has ended, and opens it.
 */
class Updates(
    files: File,
    /** This app's version, like 0.11.0, or something else for a build that is not a release. */
    val version: String,
    /** Tunely.app, or null when Gradle runs the program. */
    private val app: File?,
    private val base: String = "https://github.com/nos486/tunely/releases/download",
    private val pid: Long = ProcessHandle.current().pid(),
    private val command: (List<String>) -> Finished = { run(*it.toTypedArray(), timeoutSec = 300) },
    private val quit: () -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val folder = File(files, "update")
    private val failure = File(folder, "failed")

    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state

    val supported: Boolean get() = app != null

    /** A test build is told about releases in Settings only: it may be newer than all of them. */
    val isRelease: Boolean get() = numbers(version) != null

    private val busy get() = _state.value.let { it is UpdateState.Checking || it is UpdateState.Downloading || it is UpdateState.Installing }

    /** Looks for a newer version now and then, for as long as Tunely runs. [found] is called once for each. */
    fun watch(found: (Release) -> Unit) {
        if (!supported) return
        val problem = runCatching { failure.readText().trim() }.getOrNull()
        failure.delete()
        if (problem != null) {
            val text = "The update was not installed. $problem"
            LogBus.e(null, text)
            _state.value = UpdateState.Failed(text)
        }
        if (!isRelease) return
        scope.launch {
            var told: String? = null
            // Connections of the last time start first: GitHub may be out of reach without them.
            delay(FIRST_MS)
            while (true) {
                // Not over a failure that the user has not seen yet, and a failed look is no news.
                if (_state.value.let { it is UpdateState.Idle || it is UpdateState.UpToDate }) {
                    look(quiet = true)
                    (_state.value as? UpdateState.Available)?.release?.takeIf { it.version != told }?.let {
                        told = it.version
                        found(it)
                    }
                }
                delay(if (_state.value is UpdateState.Idle) RETRY_MS else AGAIN_MS)
            }
        }
    }

    fun check() {
        scope.launch { look(quiet = false) }
    }

    internal fun look(quiet: Boolean) {
        synchronized(this) {
            if (busy) return
            _state.value = UpdateState.Checking
        }
        _state.value = try {
            val r = latest()
            if (isNewer(r.version, version)) UpdateState.Available(r) else UpdateState.UpToDate(r)
        } catch (e: Exception) {
            if (quiet) UpdateState.Idle else UpdateState.Failed(e.message ?: "GitHub could not be reached")
        }
    }

    /** Downloads [r], puts it next to this app, and ends Tunely so that it can take its place. */
    fun install(r: Release) {
        scope.launch { installNow(r) }
    }

    internal fun installNow(r: Release) {
        synchronized(this) {
            if (busy) return
            _state.value = UpdateState.Downloading(r, 0f)
        }
        try {
            val old = app ?: throw IOException("Only Tunely.app can update itself")
            if (!Files.isWritable(old.parentFile.toPath())) throw IOException("Tunely can't replace itself in ${old.parent}. Move it to Applications, open it from there and try again")
            val image = download(r) { _state.value = UpdateState.Downloading(r, it) }
            _state.value = UpdateState.Installing(r)
            val new = File(old.parentFile, ".Tunely-update.app")
            unpack(image, new)
            image.delete()
            swapAfterEnd(old, new)
        } catch (e: Exception) {
            LogBus.e(null, "Update: ${e.message}")
            _state.value = UpdateState.Failed(e.message ?: "The update failed", r)
            return
        }
        quit()
    }

    private fun latest(): Release {
        // The query keeps caches on the way from answering.
        val text = through { port ->
            val c = open("$base/debug/mac.json?t=${System.currentTimeMillis()}", port, 0)
            try {
                if (c.responseCode == 404) throw NotThere()
                if (c.responseCode != 200) throw IOException("GitHub answered ${c.responseCode}")
                c.inputStream.use { it.readBytes().decodeToString() }
            } finally {
                c.disconnect()
            }
        }
        val r = json.decodeFromString(Release.serializer(), text)
        // It becomes a part of an address and of a file's name.
        if (numbers(r.version) == null) throw IOException("GitHub gave a version that Tunely does not know: ${r.version.take(40)}")
        return r
    }

    /** A download that was cut off goes on where it stopped, also the next time. */
    private fun download(r: Release, onPart: (Float) -> Unit): File {
        folder.mkdirs()
        val file = File(folder, "tunely-v${r.version}-mac.dmg")
        folder.listFiles()?.filter { it != file }?.forEach { it.delete() }
        if (!file.exists() || sha256(file) != r.sha256) {
            through { port ->
                val had = file.length().takeIf { r.size == 0L || it < r.size } ?: 0
                val c = open("$base/v${r.version}/${file.name}", port, had)
                try {
                    val more = c.responseCode == 206
                    if (!more && c.responseCode != 200) {
                        // What is there can't be continued.
                        if (c.responseCode == 416) file.delete()
                        throw IOException("GitHub answered ${c.responseCode}")
                    }
                    var done = if (more) had else 0
                    val total = done + c.contentLengthLong
                    c.inputStream.use { input ->
                        FileOutputStream(file, more).use { out ->
                            val buf = ByteArray(128 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                done += n
                                if (total > 0) onPart((done.toFloat() / total).coerceIn(0f, 1f))
                            }
                        }
                    }
                    if (c.contentLengthLong > 0 && done != total) throw IOException("The download was cut off")
                } finally {
                    c.disconnect()
                }
            }
            if (sha256(file) != r.sha256) {
                file.delete()
                throw IOException("The download was damaged. Try again")
            }
        }
        return file
    }

    /** Copies the app in the disk image [image] to [to]. */
    private fun unpack(image: File, to: File) {
        fun must(what: String, vararg args: String) {
            val r = command(args.toList())
            if (r.code != 0) throw IOException("$what: ${r.output.take(300)}")
        }
        val mount = Files.createTempDirectory("tunely-update").toFile()
        to.deleteRecursively()
        try {
            must("The download could not be opened", "/usr/bin/hdiutil", "attach", "-nobrowse", "-readonly", "-noautoopen", "-mountpoint", mount.path, image.path)
            try {
                must("The new version could not be copied", "/usr/bin/ditto", File(mount, "Tunely.app").path, to.path)
            } finally {
                command(listOf("/usr/bin/hdiutil", "detach", "-force", mount.path))
            }
            must("The new version is damaged", "/usr/bin/codesign", "--verify", "--deep", "--strict", to.path)
        } catch (e: Exception) {
            to.deleteRecursively()
            throw e
        } finally {
            // Only the empty folder: if the image is still there, its files are not ours to delete.
            mount.delete()
        }
    }

    private fun swapAfterEnd(old: File, new: File) {
        val script = Updates::class.java.getResource("/update.sh")?.readText() ?: throw IOException("update.sh is missing from this build")
        val nothing = File("/dev/null")
        ProcessBuilder("/bin/bash", "-c", script, "tunely-update", "$pid", old.path, new.path, failure.path)
            .redirectInput(nothing).redirectOutput(nothing).redirectError(nothing).start()
    }

    /** Tries [get] through the running connection, if there is one, and then without it. */
    private fun <T> through(get: (port: Int) -> T): T {
        val top = Store.vault.value.let { it.chain.lastOrNull()?.id ?: it.proxies.firstOrNull()?.id }?.let { TunnelHub.get(it)?.proxyPort } ?: 0
        if (top > 0) {
            try {
                return get(top)
            } catch (e: NotThere) {
                throw e
            } catch (_: IOException) {
            }
        }
        return get(0)
    }

    private fun open(url: String, port: Int, from: Long): HttpURLConnection {
        val u = URI(url).toURL()
        val c = (if (port > 0) u.openConnection(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port))) else u.openConnection()) as HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 30_000
        c.setRequestProperty("User-Agent", "Tunely")
        if (from > 0) c.setRequestProperty("Range", "bytes=$from-")
        return c
    }

    private class NotThere : IOException("There is no Mac version on GitHub yet")

    companion object {
        private const val FIRST_MS = 60_000L
        private const val RETRY_MS = 30 * 60_000L
        private const val AGAIN_MS = 12 * 3_600_000L
        private val json = Json { ignoreUnknownKeys = true }

        /** The Tunely.app that runs, or null when it is not one. */
        fun runningApp(): File? =
            System.getProperty("jpackage.app-path")?.let { File(it).parentFile?.parentFile?.parentFile }?.takeIf { it.name.endsWith(".app") }

        private fun numbers(version: String): List<Int>? =
            Regex("""(\d{1,6})\.(\d{1,6})\.(\d{1,6})""").matchEntire(version)?.groupValues?.drop(1)?.map { it.toInt() }

        /** A release is newer than any [current] that is not one. */
        fun isNewer(release: String, current: String): Boolean {
            val new = numbers(release) ?: return false
            val now = numbers(current) ?: return true
            return new.zip(now).firstOrNull { (a, b) -> a != b }?.let { (a, b) -> a > b } ?: false
        }

        private fun sha256(f: File): String {
            val d = MessageDigest.getInstance("SHA-256")
            f.inputStream().use { input ->
                val buf = ByteArray(128 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    d.update(buf, 0, n)
                }
            }
            return d.digest().joinToString("") { "%02x".format(it) }
        }
    }
}

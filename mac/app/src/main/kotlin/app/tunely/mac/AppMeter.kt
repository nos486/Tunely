package app.tunely.mac

import app.tunely.data.LogBus
import app.tunely.data.Usage
import app.tunely.data.Used
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlin.concurrent.thread

/**
 * Tells [Usage] what each app uses while this Mac's traffic goes through a connection.
 *
 * macOS counts by itself, and its own nettop reads the counters: one nettop for as long as the
 * connection holds, which says something every second while somebody looks, and rarely otherwise.
 * Nothing here is in the way of the traffic.
 */
class AppMeter(
    /** Tunely's own programs carry what the others use, which would count twice. */
    private val own: List<String>,
    private val nettop: (seconds: Int) -> Process = ::start,
    private val paths: (Collection<Int>) -> Map<Int, String> = ::pathsOf,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    @Volatile private var process: Process? = null
    private var reader: Thread? = null

    @Synchronized
    fun start() {
        if (job != null) return
        Usage.started(null)
        job = scope.launch {
            Usage.watchers.map { it > 0 }.distinctUntilChanged().collect { watched -> read(if (watched) WATCHED_SEC else ALONE_SEC) }
        }
    }

    @Synchronized
    fun stop() {
        val j = job ?: return
        job = null
        j.cancel()
        end()
        Usage.stopped()
    }

    @Synchronized
    private fun read(seconds: Int) {
        if (job == null) return
        end()
        val p = try {
            nettop(seconds)
        } catch (e: Exception) {
            LogBus.w(null, "What each app uses can't be counted: ${e.message}")
            return
        }
        process = p
        // The counts of another nettop are others. Its first ones are what the next are compared to.
        last = null
        reader = thread(isDaemon = true, name = "app-meter") {
            val samples = Samples(::counted)
            runCatching { p.inputStream.bufferedReader().forEachLine(samples::line) }
            samples.end()
            if (process === p) LogBus.w(null, "What each app uses is no longer counted: nettop has ended")
        }
    }

    /** Ends nettop, and waits until the last it said is counted. */
    private fun end() {
        process?.destroy()
        process = null
        reader?.join(2_000)
        reader = null
    }

    // From here on, all is for the one thread that reads.

    /** What each app has used since Tunely started. */
    private val sums = HashMap<String, Used>()

    /** The last counts, by process. */
    @Volatile private var last: Map<Int, Count>? = null

    /** The app of each process seen, with the name that nettop gives it: numbers are used again. */
    private val apps = HashMap<Int, Pair<String, String>>()

    /** Apps by the names of their processes, for a process that has ended before anybody could look where it is. */
    private val byName = HashMap<String, String>()

    private fun appFor(name: String, path: String?): String = path?.let { p -> appOf(p).also { byName[name] = it } } ?: byName[name] ?: name

    private fun counted(now: Map<Int, Count>) {
        val before = last
        last = now
        if (before != null) {
            val new = now.mapNotNull { (pid, c) ->
                val old = before[pid]?.takeIf { it.name == c.name }?.used ?: Used()
                val u = Used((c.used.up - old.up).coerceAtLeast(0), (c.used.down - old.down).coerceAtLeast(0))
                if (u.total > 0) pid to u else null
            }
            val strangers = new.map { it.first }.filter { apps[it]?.first != now.getValue(it).name }
            if (strangers.isNotEmpty()) {
                val found = runCatching { paths(strangers) }.getOrDefault(emptyMap())
                strangers.forEach { apps[it] = now.getValue(it).name to appFor(now.getValue(it).name, found[it]) }
            }
            for ((pid, u) in new) {
                val app = apps.getValue(pid).second
                if (app != OWN) sums[app] = (sums[app] ?: Used()) + u
            }
            apps.keys.retainAll(now.keys)
        }
        Usage.report(HashMap(sums))
    }

    /** What the user would call the program at [path]: its outermost app, or else the program. */
    private fun appOf(path: String): String = when {
        own.any { path.startsWith(it) } -> OWN
        // It loads Safari's pages, and those that other apps show.
        "com.apple.WebKit.Networking" in path -> SAFARI
        ".app/" in path -> path.substringBefore(".app/") + ".app"
        SYSTEM_FOLDERS.any { path.startsWith(it) } -> SYSTEM
        else -> path
    }

    class Count(val name: String, val used: Used)

    /** Puts nettop's lines together: a header with the names of the columns, then a line for each process. */
    class Samples(private val onSample: (Map<Int, Count>) -> Unit) {
        private var columns: List<String> = emptyList()
        private var sample = HashMap<Int, Count>()

        fun line(text: String) {
            val parts = text.split(',')
            if ("bytes_in" in parts) {
                // The next sample starts, so this one is whole.
                end()
                columns = parts
                return
            }
            val m = parts.firstNotNullOfOrNull { process.matchEntire(it.trim()) } ?: return
            fun of(column: String) = parts.getOrNull(columns.indexOf(column))?.trim()?.toLongOrNull() ?: 0
            sample[m.groupValues[2].toInt()] = Count(m.groupValues[1], Used(up = of("bytes_out"), down = of("bytes_in")))
        }

        fun end() {
            if (sample.isNotEmpty()) onSample(sample)
            sample = HashMap()
        }

        private companion object {
            val process = Regex("""(.*\D.*)\.(\d+)""")
        }
    }

    companion object {
        /** macOS's own programs in the background. */
        const val SYSTEM = "/System"
        private const val SAFARI = "/Applications/Safari.app"
        private const val OWN = ""
        private const val WATCHED_SEC = 1
        private const val ALONE_SEC = 10
        val SYSTEM_FOLDERS = listOf("/System/", "/usr/libexec/", "/usr/sbin/", "/sbin/", "/Library/Apple/")

        /** The name of an app in [Usage]. */
        fun name(app: String): String = if (app == SYSTEM) "macOS" else if (app == MacApps.OTHERS) "Other programs" else MacApps.name(app)

        /**
         * nettop looks for keys on its input even here, and never rests when that has ended: with
         * /dev/null it takes a whole core. So its input is a pipe, which stays open and silent.
         * Without the variable, macOS holds back what it says until there are 4 KB of it.
         */
        private fun start(seconds: Int): Process =
            ProcessBuilder("/usr/bin/nettop", "-P", "-L", "0", "-s", "$seconds", "-x", "-n", "-t", "external", "-t", "undefined", "-J", "bytes_in,bytes_out")
                .redirectErrorStream(true).apply { environment()["NSUnbufferedIO"] = "YES" }.start()

        private fun pathsOf(pids: Collection<Int>): Map<Int, String> =
            run("/bin/ps", "-p", pids.joinToString(","), "-o", "pid=,comm=").output.lineSequence().mapNotNull { l ->
                val (pid, path) = l.trim().split(' ', limit = 2).takeIf { it.size == 2 } ?: return@mapNotNull null
                pid.toIntOrNull()?.let { it to path.trim() }
            }.toMap()
    }
}

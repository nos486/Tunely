package app.tunely.mac

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** What a finished program said. [output] has its errors in it too. */
data class Finished(val code: Int, val output: String)

/** Runs a program of the system to its end. [input] is what it reads; secrets go there, since arguments can be seen by others. */
fun run(vararg command: String, input: String = "", timeoutSec: Long = 15): Finished {
    val p = ProcessBuilder(*command).redirectErrorStream(true).start()
    val watch = thread(isDaemon = true, name = "command-timeout") {
        if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) p.destroyForcibly()
    }
    runCatching { p.outputStream.use { it.write(input.toByteArray()) } }
    val out = p.inputStream.readBytes().decodeToString().trim()
    watch.join()
    if (!p.waitFor(5, TimeUnit.SECONDS)) throw IOException("${command[0]} does not stop")
    return Finished(p.exitValue(), out)
}

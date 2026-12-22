package app.tunely.service

import android.content.Context
import app.tunely.data.Profile
import app.tunely.data.Store
import app.tunely.openvpn.openVpnLink
import app.tunely.ssh.TunnelSession
import app.tunely.vpn.Socks5Client
import app.tunely.xray.XrayEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

sealed interface TestResult {
    data object Running : TestResult
    /** V2Ray: real delay through the server. SSH and OpenVPN: time to connect and sign in. */
    data class Ok(val ms: Long) : TestResult
    data class Failed(val message: String) : TestResult
}

/**
 * "Test all": checks every saved connection on its own, directly from the phone (not through the
 * running chain), a few at a time. V2Ray links get a real request through the server; SSH servers
 * are signed in to (through their jump hosts) and closed again, and so are OpenVPN ones.
 */
object ConnectionTests {
    private const val PARALLEL = 4

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _results = MutableStateFlow<Map<String, TestResult>>(emptyMap())
    val results: StateFlow<Map<String, TestResult>> = _results

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running

    fun runAll(ctx: Context) {
        if (_running.value) return
        val app = ctx.applicationContext
        // Keyhan has no test: signing in may need a code from the user.
        val list = Store.profiles.filterNot { it.isKeyhan }
        if (list.isEmpty()) return
        _running.value = true
        _results.value = list.associate { it.id to TestResult.Running }
        scope.launch {
            val gate = Semaphore(PARALLEL)
            val jobs = list.map { p ->
                launch {
                    gate.withPermit {
                        val r = test(app, p)
                        _results.update { it + (p.id to r) }
                    }
                }
            }
            jobs.forEach { it.join() }
            _running.value = false
        }
    }

    /**
     * Tests [list] (connections that need not be saved, such as a subscription's servers) and adds
     * the results under their ids, next to the others. Skipped while another run is going.
     */
    fun runFor(ctx: Context, list: List<Profile>) {
        if (_running.value || list.isEmpty()) return
        val app = ctx.applicationContext
        _running.value = true
        _results.update { it + list.associate { p -> p.id to TestResult.Running } }
        scope.launch {
            val gate = Semaphore(PARALLEL)
            list.map { p ->
                launch {
                    gate.withPermit {
                        val r = test(app, p)
                        _results.update { it + (p.id to r) }
                    }
                }
            }.forEach { it.join() }
            _running.value = false
        }
    }

    fun clear() {
        if (!_running.value) _results.value = emptyMap()
    }

    private fun test(ctx: Context, p: Profile): TestResult = try {
        when {
            p.isXray -> testXray(ctx, p)
            p.isOpenVpn -> testOpenVpn(p)
            else -> testSsh(p)
        }
    } catch (e: Throwable) {
        TestResult.Failed(TunnelRunner.friendly(e))
    }

    private fun testXray(ctx: Context, p: Profile): TestResult {
        val link = XrayLink(ctx, p, XrayEngine.freePort())
        return try {
            link.connect()
            if (link.latencyMs >= 0) TestResult.Ok(link.latencyMs)
            else TestResult.Failed(link.lastProbeError?.take(160) ?: "No answer through the server")
        } finally {
            link.close()
        }
    }

    private fun testOpenVpn(p: Profile): TestResult {
        val start = System.currentTimeMillis()
        // Many servers allow one session per user, so a second sign-in would end the one that runs.
        val st = TunnelHub.get(p.id)
        if (st?.phase == Phase.CONNECTED && st.proxyPort > 0) {
            Socks5Client.connect(st.proxyPort, "1.1.1.1", 443, 15_000).close()
            return TestResult.Ok(System.currentTimeMillis() - start)
        }
        val link = openVpnLink(p, XrayEngine.freePort())
        return try {
            link.connect()
            TestResult.Ok(System.currentTimeMillis() - start)
        } finally {
            link.close()
        }
    }

    private fun testSsh(p: Profile): TestResult {
        val chain = Store.chainFor(p) ?: return TestResult.Failed("A jump host was deleted")
        val start = System.currentTimeMillis()
        val session = TunnelSession(p, chain) { }
        return try {
            session.connect()
            TestResult.Ok(System.currentTimeMillis() - start)
        } finally {
            session.close()
        }
    }
}

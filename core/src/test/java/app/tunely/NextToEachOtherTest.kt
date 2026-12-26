package app.tunely

import app.tunely.data.ChainEntry
import app.tunely.data.Kind
import app.tunely.data.Profile
import app.tunely.data.ProxyEntry
import app.tunely.data.Vault
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Connections that run next to each other, as on the Mac. */
class NextToEachOtherTest {
    private val empty = Vault(profiles = listOf("a", "b", "c", "d").map { Profile(id = it, kind = Kind.SSH) })

    @Test fun proxiesGoDirectlyOrThroughAnother() {
        val v = empty.withProxy("a", "")!!.withProxy("b", "")!!.withProxy("c", "a")!!
        assertEquals(listOf("a", "b", "c"), v.running)
        assertEquals(listOf("b"), v.pathOf("b"))
        assertEquals(listOf("a", "c"), v.pathOf("c"))
        assertEquals(listOf("c", "a"), v.above("a"))
        assertEquals(listOf("b"), v.without("a").running)
        assertNull("runs already", v.withProxy("a", "b"))
        assertNull("does not run", v.withProxy("d", "nothing"))
    }

    @Test fun theVpnTakesOnlyItsOwnWay() {
        val v = empty.withProxy("a", "")!!.withProxy("b", "")!!.withProxy("c", "a")!!
        val direct = v.withVpn("d", "")!!
        assertEquals(listOf(ChainEntry("d", true)), direct.chain)
        assertEquals(v.proxies, direct.proxies)
        val through = v.withVpn("d", "a")!!
        assertEquals(listOf(ChainEntry("a"), ChainEntry("d", true)), through.chain)
        // c still goes through a, which is part of the VPN's way now.
        assertEquals(listOf("a", "c"), through.pathOf("c"))
        assertNull("one VPN at a time", through.withVpn("b", ""))
        // Without the VPN, a is a proxy again and comes before c.
        val after = through.without("d").settled()
        assertEquals(emptyList<ChainEntry>(), after.chain)
        assertEquals(listOf(ProxyEntry("a"), ProxyEntry("b"), ProxyEntry("c", "a")), after.proxies)
        assertEquals(listOf("b"), through.without("a").running)
    }

    @Test fun aRunningProxyBecomesTheVpnOnTheWayItHas() {
        val v = empty.withProxy("a", "")!!.withProxy("b", "a")!!.withProxy("c", "b")!!.withVpn("b", "")!!
        assertEquals(listOf(ChainEntry("a"), ChainEntry("b", true)), v.chain)
        assertEquals(listOf("a", "b", "c"), v.pathOf("c"))
        assertEquals(listOf("c", "b", "a"), v.above("a"))
    }

    @Test fun aStackOfProxiesFromBeforeStaysOne() {
        val v = empty.copy(chain = listOf(ChainEntry("a"), ChainEntry("b"))).settled()
        assertEquals(listOf(ProxyEntry("a"), ProxyEntry("b", "a")), v.proxies)
    }

    @Test
    fun theOrderOfTheConnectionsCanChange() {
        fun plan(vararg ids: String) = ids.map { ChainEntry(it) }
        val v = empty.withProxy("d", "")!!.withPlan(plan("a", "b"))
        assertEquals(listOf(ChainEntry("a"), ChainEntry("b", vpn = true)), v.chain)
        assertEquals(listOf("d"), v.proxies.map { it.id })

        val turned = v.withPlan(plan("b", "a"))
        assertEquals(listOf("b", "a"), turned.pathOf("a"))
        assertEquals(listOf("d"), turned.proxies.map { it.id })

        assertEquals("A was only there for B", listOf("c", "d"), v.withPlan(plan("c")).running)
        assertEquals("something else goes through A", listOf("d", "a", "c"), v.withProxy("c", "a")!!.withPlan(plan("d")).running)
        assertEquals(listOf("d"), v.withoutVpn().running)

        // One that runs as a proxy already gets a place in the order.
        assertEquals(listOf(listOf("d", "b"), emptyList<String>()), v.withPlan(plan("d", "b")).let { w -> listOf(w.chain.map { it.id }, w.proxies.map { it.id }) })
    }
}

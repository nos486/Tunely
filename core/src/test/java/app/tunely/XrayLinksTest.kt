package app.tunely

import app.tunely.xray.BadLinkException
import app.tunely.xray.XrayLinks
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class XrayLinksTest {
    private fun obj(s: String): JsonObject = Json.parseToJsonElement(s).jsonObject
    private fun JsonObject.o(k: String) = this[k]!!.jsonObject
    private fun JsonObject.s(k: String) = this[k]!!.jsonPrimitive.content

    @Test
    fun vlessRealityVision() {
        val link = "vless://11111111-2222-3333-4444-555555555555@example.com:443" +
            "?encryption=none&flow=xtls-rprx-vision&security=reality&sni=www.speedtest.net&fp=chrome" +
            "&pbk=AbCdEf123&sid=6ba85179e30d4fc2&spx=%2F&type=tcp&headerType=none#%F0%9F%87%A9%F0%9F%87%AA%20Germany"
        val n = XrayLinks.parse(link)
        assertEquals("vless", n.protocol)
        assertEquals("example.com", n.host)
        assertEquals(443, n.port)
        assertEquals("xtls-rprx-vision", n.flow)
        assertEquals("reality", n.security)
        assertEquals("🇩🇪 Germany", n.name)

        val out = XrayLinks.outbound(n)
        val user = out.o("settings")["vnext"]!!.jsonArray[0].jsonObject["users"]!!.jsonArray[0].jsonObject
        assertEquals("11111111-2222-3333-4444-555555555555", user.s("id"))
        assertEquals("none", user.s("encryption"))
        assertEquals("xtls-rprx-vision", user.s("flow"))
        val reality = out.o("streamSettings").o("realitySettings")
        assertEquals("AbCdEf123", reality.s("publicKey"))
        assertEquals("www.speedtest.net", reality.s("serverName"))
        assertEquals("6ba85179e30d4fc2", reality.s("shortId"))
        assertEquals("/", reality.s("spiderX"))
        assertFalse(out.o("streamSettings").containsKey("tcpSettings"))
    }

    @Test
    fun vlessWsTlsWithIpv6AndUnescapedName() {
        val n = XrayLinks.parse("vless://uuid-1@[2001:db8::1]:8443?type=ws&security=tls&path=%2Fray%3Fed%3D2048&host=cdn.example.org&alpn=h2,http/1.1#My server")
        assertEquals("2001:db8::1", n.host)
        assertEquals(8443, n.port)
        assertEquals("My server", n.name)
        val st = XrayLinks.outbound(n).o("streamSettings")
        assertEquals("ws", st.s("network"))
        assertEquals("/ray?ed=2048", st.o("wsSettings").s("path"))
        assertEquals("cdn.example.org", st.o("wsSettings").s("host"))
        // No sni in the link: the Host header is used as the TLS server name.
        assertEquals("cdn.example.org", st.o("tlsSettings").s("serverName"))
        assertEquals(2, st.o("tlsSettings")["alpn"]!!.jsonArray.size)
    }

    @Test
    fun vlessXhttpAndGrpc() {
        val x = XrayLinks.outbound(XrayLinks.parse("vless://u@h.com:443?type=xhttp&security=tls&path=%2Fx&mode=packet-up"))
        assertEquals("packet-up", x.o("streamSettings").o("xhttpSettings").s("mode"))
        val g = XrayLinks.outbound(XrayLinks.parse("vless://u@h.com:443?type=grpc&security=tls&serviceName=svc&mode=multi"))
        assertEquals("svc", g.o("streamSettings").o("grpcSettings").s("serviceName"))
        assertEquals("true", g.o("streamSettings").o("grpcSettings").s("multiMode"))
    }

    @Test
    fun vmessBase64Json() {
        val body = """{"v":"2","ps":"vm test","add":"1.2.3.4","port":"8080","id":"abc-def","aid":"0","scy":"auto","net":"tcp","type":"http","host":"bing.com","path":"/a","tls":""}"""
        val link = "vmess://" + Base64.getEncoder().encodeToString(body.toByteArray())
        val n = XrayLinks.parse(link)
        assertEquals("vmess", n.protocol)
        assertEquals("1.2.3.4", n.host)
        assertEquals(8080, n.port)
        assertEquals("vm test", n.name)
        assertEquals("none", n.security)
        val st = XrayLinks.outbound(n).o("streamSettings")
        val header = st.o("tcpSettings").o("header")
        assertEquals("http", header.s("type"))
        assertEquals("bing.com", header.o("request").o("headers")["Host"]!!.jsonArray[0].jsonPrimitive.content)
    }

    @Test
    fun trojanDefaultsToTls() {
        val n = XrayLinks.parse("trojan://p%40ss@t.example.com:443?sni=t.example.com#tr")
        assertEquals("p@ss", n.secret)
        assertEquals("tls", n.security)
        val out = XrayLinks.outbound(n)
        assertEquals("p@ss", out.o("settings")["servers"]!!.jsonArray[0].jsonObject.s("password"))
    }

    @Test
    fun shadowsocksBothForms() {
        val sip002 = "ss://" + Base64.getUrlEncoder().withoutPadding().encodeToString("aes-256-gcm:secret".toByteArray()) + "@5.6.7.8:8388#ss1"
        val a = XrayLinks.parse(sip002)
        assertEquals("aes-256-gcm", a.flow)
        assertEquals("secret", a.secret)
        assertEquals(8388, a.port)

        val legacy = "ss://" + Base64.getEncoder().encodeToString("chacha20-ietf-poly1305:pw@9.9.9.9:443".toByteArray()) + "#old"
        val b = XrayLinks.parse(legacy)
        assertEquals("9.9.9.9", b.host)
        assertEquals("pw", b.secret)

        val plain = XrayLinks.parse("ss://2022-blake3-aes-128-gcm:a2V5%3D@1.1.1.1:443#p")
        assertEquals("2022-blake3-aes-128-gcm", plain.flow)
        assertEquals("a2V5=", plain.secret)
        assertFalse(XrayLinks.outbound(plain).containsKey("streamSettings"))
    }

    @Test
    fun badLinksExplainWhy() {
        listOf("hello", "vless://@host:443", "vless://id@host", "foo://x").forEach { bad ->
            try {
                XrayLinks.parse(bad)
                throw AssertionError("should fail: $bad")
            } catch (e: BadLinkException) {
                assertTrue(e.message!!.isNotBlank())
            }
        }
        assertTrue(XrayLinks.looksLikeLink("  VLESS://x"))
        assertFalse(XrayLinks.looksLikeLink("ssh://x"))
    }

    @Test
    fun fullConfigHasSocksWithUdpAndStats() {
        val cfg = obj(XrayLinks.config(XrayLinks.parse("vless://u@h.com:443?security=tls"), 10808))
        val inbound = cfg["inbounds"]!!.jsonArray[0].jsonObject
        assertEquals("127.0.0.1", inbound.s("listen"))
        assertEquals("10808", inbound.s("port"))
        assertEquals("true", inbound.o("settings").s("udp"))
        assertEquals("proxy", cfg["outbounds"]!!.jsonArray[0].jsonObject.s("tag"))
        assertEquals("true", cfg.o("policy").o("system").s("statsOutboundUplink"))
        assertTrue(obj(XrayLinks.probeConfig(XrayLinks.parse("vless://u@h.com:443")))["inbounds"]!!.jsonArray.isEmpty())
    }

    @Test
    fun routeOverSshAndV2Ray() {
        val first = XrayLinks.parse("trojan://pw@first.example:443#a")
        val last = XrayLinks.parse("ss://aes-256-gcm:pw@10.0.0.5:8388#b")
        val cfg = obj(XrayLinks.config(listOf(first, last), 10808, viaSocksPort = 40000))
        val outs = cfg["outbounds"]!!.jsonArray.map { it.jsonObject }
        // The last hop is first: it is Xray's default route.
        assertEquals(listOf("proxy", "hop1", "ssh", "direct"), outs.map { it.s("tag") })
        assertEquals("hop1", outs[0].o("streamSettings").o("sockopt").s("dialerProxy"))
        assertEquals("ssh", outs[1].o("streamSettings").o("sockopt").s("dialerProxy"))
        val ssh = outs[2]
        assertEquals("socks", ssh.s("protocol"))
        assertEquals("40000", ssh.o("settings")["servers"]!!.jsonArray[0].jsonObject.s("port"))

        // Direct, single hop: no dialer proxy and no ssh outbound.
        val direct = obj(XrayLinks.config(XrayLinks.parse("vless://u@h.com:443?security=tls"), 1080))
        val douts = direct["outbounds"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("proxy", "direct"), douts.map { it.s("tag") })
        assertFalse(douts[0].o("streamSettings").containsKey("sockopt"))
        // Probe config keeps the route.
        val probe = obj(XrayLinks.probeConfig(listOf(last), 40000))
        assertTrue(probe["inbounds"]!!.jsonArray.isEmpty())
        assertEquals("ssh", probe["outbounds"]!!.jsonArray[0].jsonObject.o("streamSettings").o("sockopt").s("dialerProxy"))
    }

    @Test
    fun ipv6OffDialsIpv4AndDropsIpv6() {
        val ss = XrayLinks.parse("ss://aes-256-gcm:pw@ss.example:8388#b")
        val cfg = obj(XrayLinks.config(listOf(XrayLinks.parse("vless://u@h.com:443?security=tls"), ss), 1080, 0, ipv6 = false))
        val outs = cfg["outbounds"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("proxy", "hop1", "direct", "block"), outs.map { it.s("tag") })
        // The first hop dials the server itself, on IPv4; the next goes through it and keeps the name.
        assertEquals("UseIPv4", outs[1].o("streamSettings").o("sockopt").s("domainStrategy"))
        assertFalse(outs[0].o("streamSettings").o("sockopt").containsKey("domainStrategy"))
        val rule = cfg.o("routing")["rules"]!!.jsonArray[0].jsonObject
        assertEquals("::/0", rule["ip"]!!.jsonArray[0].jsonPrimitive.content)
        assertEquals("block", rule.s("outboundTag"))
        // A single shadowsocks hop gets the IPv4 sockopt too.
        val single = obj(XrayLinks.config(listOf(ss), 1080, 0, ipv6 = false))
        assertEquals("UseIPv4", single["outbounds"]!!.jsonArray[0].jsonObject.o("streamSettings").o("sockopt").s("domainStrategy"))
        // On: unchanged.
        assertFalse(obj(XrayLinks.config(listOf(ss), 1080, 0)).containsKey("routing"))
    }

    @Test
    fun statsTextIsSummed() {
        val (up, down) = XrayLinks.parseStats("proxy,uplink,100;direct,uplink,5;proxy,downlink,2000;proxy,uplink,1;")
        assertEquals(101L, up)
        assertEquals(2000L, down)
        assertEquals(0L to 0L, XrayLinks.parseStats(""))
    }

    @Test
    fun udpTransportsAreNamed() {
        assertEquals("mKCP", XrayLinks.parse("vless://u@h.com:443?type=kcp").udpTransport())
        assertEquals("QUIC", XrayLinks.parse("vless://u@h.com:443?type=quic&security=tls").udpTransport())
        assertEquals("XHTTP over HTTP/3", XrayLinks.parse("vless://u@h.com:443?type=xhttp&security=tls&alpn=h3").udpTransport())
        assertEquals(null, XrayLinks.parse("vless://u@h.com:443?type=xhttp&security=tls&alpn=h2").udpTransport())
        assertEquals(null, XrayLinks.parse("vless://u@h.com:443?type=ws&security=tls").udpTransport())
        assertEquals(null, XrayLinks.parse("vless://u@h.com:443").udpTransport())
    }

    @Test
    fun dialingAnAddressKeepsTheName() {
        val n = XrayLinks.parse("vless://u@s.example.com:443?type=xhttp&security=tls&path=%2Fx").dialing("203.0.113.7")
        assertEquals("203.0.113.7", n.host)
        assertEquals("s.example.com", n.sni)
        assertEquals("s.example.com", n.hostHeader)
        val out = obj(XrayLinks.config(listOf(n), 1080, 2000))["outbounds"]!!.jsonArray[0].jsonObject
        assertEquals("s.example.com", out.o("streamSettings").o("tlsSettings").s("serverName"))
        // A name the link already sets is kept.
        val set = XrayLinks.parse("vless://u@s.example.com:443?type=ws&security=tls&sni=a.com&host=b.com").dialing("203.0.113.7")
        assertEquals("a.com", set.sni)
        assertEquals("b.com", set.hostHeader)
        // Plain TCP without TLS has nothing to carry the name.
        val plain = XrayLinks.parse("vless://u@s.example.com:443").dialing("203.0.113.7")
        assertEquals("", plain.sni)
        assertEquals("", plain.hostHeader)
    }

    @Test
    fun programsShareConnectionsOnlyWhereTheServerCan() {
        val ws = XrayLinks.parse("vless://b831381d-6324-4d53-ad4f-8cda48b30811@a.example:443?type=ws&security=tls#A")
        assertTrue(ws.canShare)
        assertFalse(ws.copy(network = "tcp", flow = "xtls-rprx-vision").canShare)
        assertFalse(ws.copy(network = "xhttp").canShare)
        assertFalse(ws.copy(network = "grpc").canShare)
        // In a chain only the last server gets the programs' traffic.
        val config = XrayLinks.config(listOf(ws, ws), 1080, 0, share = true)
        assertEquals(1, Regex("\"mux\"").findAll(config).count())
        assertFalse("\"mux\"" in XrayLinks.config(listOf(ws), 1080, 0))
    }
}

package app.tunely.data

import app.tunely.tunnel.wireGuardProfile
import app.tunely.wireguard.WgConfig
import app.tunely.xray.BadLinkException
import app.tunely.xray.XrayLinks
import kotlinx.serialization.json.Json
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Base64

/**
 * One link format for every connection, SSH, V2Ray or OpenVPN:
 *
 *     tunely://<base64url of the connection as JSON>#<name>
 *
 * The JSON is the saved connection without what only makes sense on this phone (its id, whether it
 * runs, its jump hosts, which point at other saved connections). Passwords, keys, V2Ray links
 * and OpenVPN files are included, so the link alone is enough to add the connection on another phone.
 *
 * Import also takes plain V2Ray share links (vless://, vmess://, trojan://, ss://), wireguard:// links, and any number
 * of links, one per line.
 */
object ShareLinks {
    const val SCHEME = "tunely://"

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    fun encode(p: Profile): String {
        val clean = p.copy(id = "", active = false, jumpIds = emptyList(), subId = "")
        val body = json.encodeToString(Profile.serializer(), clean)
        val b64 = Base64.getUrlEncoder().withoutPadding().encodeToString(body.toByteArray())
        val name = URLEncoder.encode(p.displayName, "UTF-8").replace("+", "%20")
        return "$SCHEME$b64#$name"
    }

    /** All the given connections, one link per line. Keyhan licences are personal, so they are left out. */
    fun encodeAll(list: List<Profile>): String = list.filterNot { it.isKeyhan }.joinToString("\n") { encode(it) }

    /** Reads one link into a new connection (new id, not running). Throws [BadLinkException]. */
    fun decode(link: String): Profile {
        val t = link.trim()
        return when {
            t.startsWith(SCHEME, ignoreCase = true) -> {
                val b64 = t.substring(SCHEME.length).substringBefore('#').trim()
                val text = try {
                    val padded = b64 + "=".repeat((4 - b64.length % 4) % 4)
                    Base64.getUrlDecoder().decode(padded).decodeToString()
                } catch (_: Exception) {
                    throw BadLinkException("This Tunely link is damaged")
                }
                val p = try {
                    json.decodeFromString(Profile.serializer(), text)
                } catch (_: Exception) {
                    throw BadLinkException("This Tunely link is damaged or from a newer version")
                }
                val name = t.substringAfter('#', "").let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
                p.copy(id = newId(), active = false, jumpIds = emptyList(), subId = "", name = p.name.ifBlank { name })
            }
            XrayLinks.looksLikeLink(t) -> {
                val node = XrayLinks.parse(t)
                Profile(
                    kind = Kind.XRAY,
                    name = node.name.ifBlank { node.host }.take(60),
                    host = node.host,
                    port = node.port,
                    xrayLink = t,
                )
            }
            WgConfig.looksLikeLink(t) -> {
                val (text, name) = WgConfig.fromLink(t)
                wireGuardProfile(text, name)
            }
            else -> throw BadLinkException("Not a link that Tunely knows")
        }
    }

    /** Every link found in [text], one per line. Lines that are not links are skipped and counted. */
    fun decodeAll(text: String): Pair<List<Profile>, Int> {
        val ok = mutableListOf<Profile>()
        var bad = 0
        // Subscription files are often the same list of links, base64-encoded as a whole.
        val plain = if ("://" in text) text else runCatching {
            val t = text.trim().replace("\n", "").replace("\r", "")
            val padded = t + "=".repeat((4 - t.length % 4) % 4)
            val bytes = if ('-' in t || '_' in t) Base64.getUrlDecoder().decode(padded) else Base64.getDecoder().decode(padded)
            bytes.decodeToString()
        }.getOrDefault(text)
        plain.lines().map { it.trim() }.filter { it.isNotEmpty() }.forEach { line ->
            try {
                ok += decode(line)
            } catch (_: Exception) {
                bad++
            }
        }
        return ok to bad
    }
}

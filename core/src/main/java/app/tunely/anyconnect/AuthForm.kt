package app.tunely.anyconnect

import org.w3c.dom.Element
import java.io.IOException
import javax.xml.parsers.DocumentBuilderFactory

/** One question of the server's sign-in, or its last word. AnyConnect calls this "config-auth". */
internal class AuthForm(
    /** The sign-in is done. */
    val complete: Boolean,
    val token: String,
    /** What the server says above the form. */
    val message: String,
    /** The server says so itself: the last answer was wrong. */
    val error: String,
    val action: String,
    val fields: List<Field>,
    /** The groups to choose from, as value and name, with the one the server suggests. */
    val groups: List<Pair<String, String>>,
    val suggestedGroup: String,
    /** Has to be sent back as it came. */
    val opaque: String,
    /** The server wants a program of its own to check this device first. */
    val wantsHostScan: Boolean,
) {
    class Field(val type: String, val name: String, val label: String, val value: String)

    /** Whether the server refused what was sent last. ocserv says so only in the message. */
    val refused: Boolean get() = error.isNotEmpty() || REFUSED.containsMatchIn(message)

    companion object {
        private val REFUSED = Regex("fail|invalid|incorrect|wrong|denied|not valid", RegexOption.IGNORE_CASE)

        private val BARE_AMPERSAND = Regex("&(?!(#[0-9]+|#x[0-9a-fA-F]+|[a-zA-Z]+);)")

        fun parse(xml: String): AuthForm {
            // Nothing of the kind belongs here, and it is what attacks on XML readers are made of.
            if ("<!DOCTYPE" in xml || "<!ENTITY" in xml) throw IOException("The server sent a sign-in page that can't be read")
            // ocserv writes a group called "A & B" just like that, which isn't XML.
            val repaired = xml.trim().replace(BARE_AMPERSAND, "&amp;")
            val root = try {
                DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(repaired.byteInputStream()).documentElement
            } catch (e: Exception) {
                throw IOException("This doesn't look like an AnyConnect or ocserv server", e)
            }
            if (root.tagName != "config-auth") throw IOException("This doesn't look like an AnyConnect or ocserv server")
            fun all(name: String, of: Element = root): List<Element> =
                of.getElementsByTagName(name).let { l -> List(l.length) { l.item(it) as Element } }
            fun text(name: String): String = all(name).firstOrNull()?.textContent?.trim().orEmpty()
            val form = all("form").firstOrNull()
            val select = form?.let { all("select", it).firstOrNull { s -> s.getAttribute("name") == "group_list" } }
            val options = select?.let { all("option", it) }.orEmpty()
            fun value(o: Element) = o.getAttribute("value").ifEmpty { o.textContent.trim() }
            return AuthForm(
                complete = root.getAttribute("type") == "complete",
                token = text("session-token"),
                message = text("message").replace(Regex("\\s*\n\\s*"), " "),
                error = text("error").replace("%s", "").trim(),
                action = form?.getAttribute("action").orEmpty(),
                fields = form?.let { all("input", it) }.orEmpty().map {
                    Field(it.getAttribute("type").lowercase(), it.getAttribute("name"), it.getAttribute("label").trim(), it.getAttribute("value"))
                },
                groups = options.map { value(it) to it.textContent.trim() },
                suggestedGroup = (options.firstOrNull { it.getAttribute("selected") == "true" } ?: options.firstOrNull())?.let(::value).orEmpty(),
                opaque = Regex("<opaque.*?</opaque>", RegexOption.DOT_MATCHES_ALL).find(xml)?.value.orEmpty(),
                wantsHostScan = all("host-scan-ticket").isNotEmpty(),
            )
        }

        fun escape(s: String): String =
            s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
    }
}

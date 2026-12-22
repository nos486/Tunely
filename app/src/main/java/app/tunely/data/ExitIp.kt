package app.tunely.data

import kotlinx.serialization.Serializable
import java.util.Locale

/** The address a connection's traffic comes out of, as last seen by a "what is my IP" service. */
@Serializable
data class ExitIp(
    val ip: String,
    /** ISO 3166 two-letter code in capitals, or empty when the service didn't know. */
    val country: String = "",
    /** When it was checked (ms). */
    val at: Long = 0,
) {
    /** The flag as an emoji, or empty when the country is not known. */
    val flag: String
        get() = if (!isCountry(country)) "" else country.map { String(Character.toChars(0x1F1E6 + (it - 'A'))) }.joinToString("")

    val countryName: String
        get() = if (!isCountry(country)) "" else Locale("", country).getDisplayCountry(Locale.ENGLISH)

    companion object {
        private val ipv4 = Regex("""\d{1,3}(\.\d{1,3}){3}""")
        private val ipv6 = Regex("""[0-9A-Fa-f:.]*:[0-9A-Fa-f:.]*""")

        /** XX is Cloudflare's "unknown". */
        private fun isCountry(c: String) = c.length == 2 && c.all { it in 'A'..'Z' } && c != "XX"

        /**
         * Reads a service's answer: Cloudflare's trace (`ip=…` and `loc=…` lines) or JSON with
         * `ip` and `country` or `country_code`. Null if there is no address in it.
         */
        fun parse(body: String, at: Long): ExitIp? {
            fun field(name: String): String? =
                Regex(""""$name"\s*:\s*"([^"]*)"""").find(body)?.groupValues?.get(1)
                    ?: Regex("""(?m)^$name=(.*)$""").find(body)?.groupValues?.get(1)?.trim()
            val ip = field("ip")?.takeIf { it.length <= 45 && (ipv4.matches(it) || ipv6.matches(it)) } ?: return null
            val country = listOf("country_code", "country", "loc").firstNotNullOfOrNull { field(it) }.orEmpty().uppercase(Locale.ROOT)
            return ExitIp(ip, if (isCountry(country)) country else "", at)
        }
    }
}

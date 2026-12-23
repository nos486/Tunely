package app.tunely.data

import java.util.Locale

/**
 * What a rule can be about ("Rules for sites"): a country, whose key is its two-letter code in lower
 * case, or one of [SERVICES]. [Vault.rules] says where the traffic of each goes.
 */
object SiteRules {
    /** A rule's target: the VPN's own connection. Useful for a service whose country has another rule. */
    const val VPN = "vpn"

    const val IRAN = "ir"

    /** What holds until the user changes the rules. */
    val DEFAULT = mapOf(IRAN to AppRoutes.DIRECT)

    /**
     * A service people know by name. [list] is its name in v2fly/domain-list-community, and [ips] its
     * name in Loyalsoldier/geoip, for the few that have addresses of their own.
     */
    data class Service(val key: String, val name: String, val list: String, val ips: String? = null)

    val SERVICES = listOf(
        Service("s-google", "Google", "google", "google"),
        Service("s-youtube", "YouTube", "youtube"),
        Service("s-meta", "Meta: Facebook, Instagram, WhatsApp", "meta", "facebook"),
        Service("s-facebook", "Facebook", "facebook"),
        Service("s-instagram", "Instagram", "instagram"),
        Service("s-whatsapp", "WhatsApp", "whatsapp"),
        Service("s-telegram", "Telegram", "telegram", "telegram"),
        Service("s-x", "X (Twitter)", "x", "twitter"),
        Service("s-tiktok", "TikTok", "tiktok"),
        Service("s-ai", "AI: ChatGPT, Claude, Gemini and others", "category-ai-!cn"),
        Service("s-openai", "ChatGPT (OpenAI)", "openai"),
        Service("s-claude", "Claude (Anthropic)", "anthropic"),
        Service("s-netflix", "Netflix", "netflix", "netflix"),
        Service("s-spotify", "Spotify", "spotify"),
        Service("s-twitch", "Twitch", "twitch"),
        Service("s-games", "Games: Steam, PlayStation, Xbox and others", "category-games"),
        Service("s-steam", "Steam", "steam"),
        Service("s-discord", "Discord", "discord"),
        Service("s-microsoft", "Microsoft", "microsoft"),
        Service("s-apple", "Apple", "apple"),
        Service("s-amazon", "Amazon", "amazon"),
        Service("s-github", "GitHub", "github"),
        Service("s-linkedin", "LinkedIn", "linkedin"),
        Service("s-reddit", "Reddit", "reddit"),
        Service("s-pinterest", "Pinterest", "pinterest"),
        Service("s-signal", "Signal", "signal"),
        Service("s-zoom", "Zoom", "zoom"),
        Service("s-paypal", "PayPal", "paypal"),
        Service("s-binance", "Binance", "binance"),
    )

    fun service(key: String): Service? = SERVICES.firstOrNull { it.key == key }

    fun isCountry(key: String): Boolean = key.length == 2

    /** Every country's key, by name. */
    val countries: List<String> by lazy { Locale.getISOCountries().map { it.lowercase(Locale.ROOT) }.sortedBy { name(it) } }

    fun name(key: String): String = service(key)?.name ?: Locale("", key).getDisplayCountry(Locale.ENGLISH).ifEmpty { key }

    /** Country domains that sites all over the world use, so they say nothing about the country. */
    private val GENERIC_TLDS = setOf(
        "ac", "ag", "ai", "am", "as", "bz", "cc", "cd", "cf", "co", "cx", "dj", "fm", "ga", "gg", "gl", "gq", "gs", "im", "io", "la",
        "li", "ly", "me", "ml", "ms", "mu", "nu", "pw", "sc", "sh", "so", "st", "tc", "tk", "to", "tv", "vc", "vg", "ws",
    )

    /** The domain ending that marks a site as [country]'s, or null if it has none or it means nothing. */
    fun tld(country: String): String? = when (country) {
        "gb" -> "uk"
        in GENERIC_TLDS -> null
        else -> country.takeIf { isCountry(it) }
    }
}

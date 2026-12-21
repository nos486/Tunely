package app.tunely.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * Profiles, secrets and known host keys live in one file encrypted with [SecretBox].
 * Small UI settings live in plain SharedPreferences.
 */
object Store {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = false }
    private val exportJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = true }

    private lateinit var file: File
    private lateinit var prefs: SharedPreferences

    private val _vault = MutableStateFlow(Vault())
    val vault: StateFlow<Vault> = _vault

    /** 0 = follow system, 1 = light, 2 = dark */
    val theme = MutableStateFlow(0)

    val profiles: List<Profile> get() = _vault.value.profiles

    fun init(ctx: Context) {
        if (::file.isInitialized) return
        file = File(ctx.filesDir, "vault.bin")
        prefs = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
        theme.value = prefs.getInt("theme", 0)
        load()
    }

    @Synchronized
    private fun load() {
        if (!file.exists()) return
        try {
            val text = SecretBox.decrypt(file.readBytes()).decodeToString()
            _vault.value = json.decodeFromString(Vault.serializer(), text)
        } catch (e: Exception) {
            LogBus.e(null, "Could not read saved profiles: ${e.javaClass.simpleName}")
        }
    }

    @Synchronized
    private fun save(v: Vault) {
        _vault.value = v
        val bytes = SecretBox.encrypt(json.encodeToString(Vault.serializer(), v).encodeToByteArray())
        val tmp = File(file.path + ".tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(file)) {
            file.writeBytes(bytes)
            tmp.delete()
        }
    }

    fun profile(id: String?): Profile? = id?.let { pid -> profiles.firstOrNull { it.id == pid } }

    /**
     * Every connection on the way, in order, ending with the profile itself. Null if a hop was
     * deleted or the route loops back on itself.
     *
     * SSH: its jump hosts, then itself. V2Ray: the route of its [Profile.viaId] (if any), then itself,
     * so V2Ray over SSH is [jumps…, ssh, v2ray] and V2Ray over V2Ray is [v2ray1, v2ray2].
     */
    fun chainFor(p: Profile): List<Profile>? = chainFor(p, emptySet())

    private fun chainFor(p: Profile, seen: Set<String>): List<Profile>? {
        if (p.id in seen) return null
        if (p.isXray) {
            val viaId = p.viaId ?: return listOf(p)
            val via = profile(viaId) ?: return null
            return chainFor(via, seen + p.id)?.plus(p)
        }
        val hops = p.jumpIds.map { id -> profile(id) ?: return null }
        return hops + p
    }

    @Synchronized
    fun upsert(p: Profile) {
        val v = _vault.value
        val list = v.profiles.toMutableList()
        val i = list.indexOfFirst { it.id == p.id }
        if (i >= 0) list[i] = p else list.add(p)
        save(v.copy(profiles = list))
    }

    @Synchronized
    fun delete(id: String) {
        val v = _vault.value
        val list = v.profiles.filterNot { it.id == id }.map { it.copy(jumpIds = it.jumpIds - id) }
        save(v.copy(profiles = list))
    }

    @Synchronized
    fun setActive(id: String, active: Boolean) {
        val p = profile(id) ?: return
        if (p.active != active) upsert(p.copy(active = active))
    }

    fun knownHost(key: String): String? = _vault.value.knownHosts[key]

    fun knownHostsFor(alias: String): Map<String, String> =
        _vault.value.knownHosts.filterKeys { it.startsWith("$alias|") }

    @Synchronized
    fun putKnownHost(key: String, value: String) {
        val v = _vault.value
        save(v.copy(knownHosts = v.knownHosts + (key to value)))
    }

    @Synchronized
    fun forgetHost(alias: String) {
        val v = _vault.value
        save(v.copy(knownHosts = v.knownHosts.filterKeys { !it.startsWith("$alias|") }))
    }

    fun setTheme(mode: Int) {
        theme.value = mode
        prefs.edit().putInt("theme", mode).apply()
    }

    /** Profiles as JSON with passwords, keys, passphrases and V2Ray links removed. */
    fun exportJson(): String = exportJson.encodeToString(
        ListSerializer(Profile.serializer()),
        profiles.map { it.copy(password = "", privateKey = "", passphrase = "", xrayLink = "", active = false) },
    )

    @Synchronized
    fun importJson(text: String): Int {
        val list = json.decodeFromString(ListSerializer(Profile.serializer()), text)
        val existing = profiles.map { it.id }.toSet()
        list.forEach { p ->
            val fixed = if (p.id in existing) p.copy(id = newId()) else p
            upsert(fixed.copy(active = false))
        }
        return list.size
    }
}

package app.tunely.keyhan

import app.tunely.data.Vault

/** How Keyhan stands next to the other connections, which decides what its Connect button does. */
enum class KeyhanMode {
    /** Nothing runs: connecting starts Keyhan for the whole phone. */
    READY,
    /** It is in the running chain, as VPN or proxy. */
    RUNNING,
    /** Another connection is the VPN, and Keyhan runs next to it for the apps given to it. */
    FOR_APPS,
    /** Same, but the user disconnected it. */
    PAUSED,
    /** Another connection is the VPN and no app was given to Keyhan yet. */
    NEEDS_APPS,
    /** Only proxies run. Keyhan can't go through them, and there is no VPN whose apps it could take. */
    BLOCKED;

    companion object {
        fun of(v: Vault, id: String): KeyhanMode = when {
            v.chain.any { it.id == id } -> RUNNING
            v.chain.isEmpty() -> READY
            !v.chain.last().vpn -> BLOCKED
            v.appRoutes.appsOf(id).isEmpty() -> NEEDS_APPS
            id in v.paused -> PAUSED
            else -> FOR_APPS
        }
    }
}

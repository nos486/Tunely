package com.ppnetsec.corejni

// What libcore-api.so creates and fills in for the get…Policies functions of [CoreJniWrapper].
// It finds the constructors and setters by name, so they stay plain methods.

class ClientPolicies {
    /** This client's address inside the tunnel, for the next connection. */
    var localIp: String = ""
        private set
    /** DNS servers to use inside the tunnel; empty when the server sets none. */
    var dns: List<String> = emptyList()
        private set

    fun setVip(vip: String?) {
        localIp = vip.orEmpty()
    }

    fun setClientDns(set: Boolean, first: String?, second: String?) {
        dns = if (set) listOfNotNull(first, second).filter { it.isNotBlank() } else emptyList()
    }

    @Suppress("UNUSED_PARAMETER")
    fun setPasswordRules(changeForced: Boolean, complex: Boolean, minLength: Int) = Unit
}

class ClientUpdateInfo {
    fun setNotifyUpdate(@Suppress("UNUSED_PARAMETER") notify: Boolean) = Unit
    fun setUpdateAvailable(@Suppress("UNUSED_PARAMETER") available: Boolean) = Unit
    fun setUrl(@Suppress("UNUSED_PARAMETER") url: String?) = Unit
}

class KipsPolicies(val simplePolicies: ByteArray?) {
    var pat: LongArray? = null
        private set

    fun setPatAddresses(addresses: LongArray?) {
        pat = addresses
    }
}

class ServerNeighborInfo(val id: Long, val name: String?, val address: String?, val port: Int, val weight: Int)

class ServerNeighborPolicies(val servers: Array<ServerNeighborInfo?>?) {
    var random: Boolean = false
        private set

    fun setRandomServerOrder(on: Boolean) {
        random = on
    }
}

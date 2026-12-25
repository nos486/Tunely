package app.tunely.service

/** Decides at each look, every half a minute, whether asking the server for a sign of life is worth it. */
class ProbeRule {
    private var sent = 0L
    private var received = 0L
    private var probedAt: Long? = null

    /**
     * [sent] and [received] are the bytes so far. [must]: someone wants to know, or it failed just now.
     * Bytes that came in since the last look prove as much as a probe does. When some only went out, the
     * server may be gone. When there were none, programs may still be failing to connect at all, so
     * that is looked into as well, but seldom while the screen is off.
     */
    fun due(now: Long, sent: Long, received: Long, must: Boolean, screenOn: Boolean): Boolean {
        val out = sent > this.sent
        val back = received > this.received
        this.sent = sent
        this.received = received
        val last = probedAt ?: now.also { probedAt = it }
        val probe = must || !back && (out || screenOn || now - last >= SELDOM_MS)
        if (probe) probedAt = now
        return probe
    }

    companion object {
        const val SELDOM_MS = 5 * 60_000L
    }
}

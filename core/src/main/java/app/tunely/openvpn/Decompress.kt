package app.tunely.openvpn

/**
 * Decompression for servers that compress what they send even though Tunely doesn't. Both work on
 * data from the network, so every length is checked.
 */
internal object Decompress {
    /** An LZ4 block. Returns its length in [out], or -1 if it is damaged. */
    fun lz4(src: ByteArray, from: Int, to: Int, out: ByteArray, outAt: Int): Int {
        var i = from
        var o = outAt
        while (i < to) {
            val token = src[i++].toInt() and 0xFF
            var n = token shr 4
            if (n == 15) while (true) {
                if (i >= to) return -1
                val b = src[i++].toInt() and 0xFF
                n += b
                if (b != 255) break
            }
            if (n > to - i || n > out.size - o) return -1
            src.copyInto(out, o, i, i + n)
            i += n
            o += n
            if (i == to) return o - outAt // the last one has no match
            if (i + 2 > to) return -1
            val distance = (src[i].toInt() and 0xFF) or (src[i + 1].toInt() and 0xFF shl 8)
            i += 2
            n = (token and 15) + 4
            if (token and 15 == 15) while (true) {
                if (i >= to) return -1
                val b = src[i++].toInt() and 0xFF
                n += b
                if (b != 255) break
            }
            if (distance == 0 || distance > o - outAt || n > out.size - o) return -1
            repeat(n) { out[o] = out[o - distance]; o++ }
        }
        return -1
    }

    private class Damaged : Exception() {
        override fun fillInStackTrace(): Throwable = this
    }

    /** An LZO1X block. Returns its length in [out], or -1 if it is damaged. */
    fun lzo1x(src: ByteArray, from: Int, to: Int, out: ByteArray, outAt: Int): Int = try {
        Lzo(src, from, to, out, outAt).run()
    } catch (_: Damaged) {
        -1
    }

    private class Lzo(val src: ByteArray, var i: Int, val to: Int, val out: ByteArray, val start: Int) {
        var o = start

        fun byte(): Int = if (i < to) src[i++].toInt() and 0xFF else throw Damaged()

        /** A length that didn't fit in its [bits]: zeros count 255 each, then the rest. */
        fun long(bits: Int): Int {
            var n = bits
            while (true) {
                val b = byte()
                if (b != 0) return n + b
                n += 255
                if (n > out.size) throw Damaged()
            }
        }

        fun literals(n: Int) {
            if (n > to - i || n > out.size - o) throw Damaged()
            src.copyInto(out, o, i, i + n)
            i += n
            o += n
        }

        fun match(distance: Int, n: Int) {
            if (distance > o - start || n > out.size - o) throw Damaged()
            repeat(n) { out[o] = out[o - distance]; o++ }
        }

        fun run(): Int {
            /** Literals just copied: 0, 1 to 3 after a match, or 4 for a run of its own. */
            var state = 0
            val first = src.getOrNull(i)?.toInt()?.and(0xFF) ?: throw Damaged()
            if (i < to && first > 17) {
                i++
                literals(first - 17)
                state = if (first - 17 < 4) first - 17 else 4
            }
            while (true) {
                val t = byte()
                var tail: Int
                when {
                    t >= 64 -> {
                        val distance = 1 + (t shr 2 and 7) + (byte() shl 3)
                        tail = t and 3
                        match(distance, (t shr 5) + 1)
                    }
                    t >= 32 -> {
                        val n = (if (t and 31 == 0) long(31) else t and 31) + 2
                        val low = byte()
                        tail = low and 3
                        match(1 + (low shr 2) + (byte() shl 6), n)
                    }
                    t >= 16 -> {
                        val n = (if (t and 7 == 0) long(7) else t and 7) + 2
                        val low = byte()
                        tail = low and 3
                        val distance = (t and 8 shl 11) + (low shr 2) + (byte() shl 6)
                        if (distance == 0) { // the end mark
                            if (i != to) throw Damaged()
                            return o - start
                        }
                        match(distance + 0x4000, n)
                    }
                    state == 0 -> {
                        literals((if (t == 0) long(15) else t) + 3)
                        state = 4
                        continue
                    }
                    state == 4 -> {
                        tail = t and 3
                        match(0x801 + (t shr 2) + (byte() shl 2), 3)
                    }
                    else -> {
                        tail = t and 3
                        match(1 + (t shr 2) + (byte() shl 2), 2)
                    }
                }
                literals(tail)
                state = tail
            }
        }
    }
}

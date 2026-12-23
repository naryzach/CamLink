package com.naryzach.camlink.raw

/** Reads [data] as a string of bits, from the top of each byte. Past the end it gives zeros for a little while, then it gives up. */
internal class BitReader(private val data: ByteArray, private var at: Int, private val end: Int) {
    private var window = 0L // the next bits, starting at the top
    private var ready = 0
    private var missing = 0

    private fun refill() {
        if (at + 4 <= end) {
            window = window or ((data.i32be(at).toLong() and 0xFFFFFFFFL) shl (32 - ready))
            at += 4
            ready += 32
            return
        }
        while (ready <= 32) {
            if (at < end) window = window or (data.u8(at++).toLong() shl (56 - ready)) else if (++missing > 16) throw RawException("The RAW picture is damaged.")
            ready += 8
        }
    }

    /** The next [count] bits, 1 to 32 of them. */
    fun take(count: Int): Int {
        if (ready < count) refill()
        val v = (window ushr (64 - count)).toInt()
        window = window shl count
        ready -= count
        return v
    }

    /** The next [count] bits, which stay where they are. */
    fun peek(count: Int): Int {
        if (ready < count) refill()
        return (window ushr (64 - count)).toInt()
    }

    /** Steps over bits that [peek] has shown. */
    fun skip(count: Int) {
        window = window shl count
        ready -= count
    }

    /** How many zeros come before the next one; the one is used up too. */
    fun zeros(): Int {
        var total = 0
        while (true) {
            val n = java.lang.Long.numberOfLeadingZeros(window)
            if (n < ready) {
                window = (window shl n) shl 1
                ready -= n + 1
                return total + n
            }
            total += ready
            window = 0L
            ready = 0
            refill()
        }
    }
}

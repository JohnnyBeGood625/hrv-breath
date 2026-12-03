package io.github.hrvbreath

import kotlin.math.abs
import kotlin.math.sqrt

/** Beat-to-beat processing: artifact rejection and rolling RMSSD. */
class Metrics {
    private val recent = ArrayDeque<Int>()
    private var prevAccepted: Int? = null
    private var rejectRun = 0
    private val diffs = ArrayDeque<Pair<Long, Double>>()

    /** Squared successive difference produced by the last accepted beat, if any. */
    var lastDiffSq: Double? = null
        private set

    fun add(rr: Int, t: Long): Boolean {
        var ok = rr in 300..2000
        if (ok && recent.size >= 5) {
            val med = recent.sorted()[recent.size / 2]
            if (abs(rr - med) > 0.25 * med) ok = false
        }
        lastDiffSq = null
        if (ok) {
            rejectRun = 0
            val p = prevAccepted
            if (p != null) {
                val d = (rr - p).toDouble()
                lastDiffSq = d * d
                diffs.addLast(Pair(t, d * d))
            }
            prevAccepted = rr
            recent.addLast(rr)
            if (recent.size > 7) recent.removeFirst()
        } else {
            prevAccepted = null
            rejectRun++
            // Heart rate may really have changed fast (standing up, a sprint): re-learn.
            if (rejectRun >= 5) {
                recent.clear()
                rejectRun = 0
            }
        }
        while (diffs.isNotEmpty() && t - diffs.first().first > 60_000L) diffs.removeFirst()
        return ok
    }

    fun rmssd(): Double? =
        if (diffs.size < 10) null else sqrt(diffs.sumOf { it.second } / diffs.size)

    fun reset() {
        recent.clear()
        prevAccepted = null
        rejectRun = 0
        diffs.clear()
        lastDiffSq = null
    }
}

/** Parser for Polar Measurement Data (PMD) accelerometer frames. */
object AccParser {
    fun parse(v: ByteArray): List<IntArray>? {
        if (v.size < 11) return null
        val frameType = v[9].toInt() and 0xFF
        val body = v.copyOfRange(10, v.size)
        val compressed = (frameType and 0x80) != 0
        val bytesPer = when (frameType and 0x7F) {
            0 -> 1
            1 -> 2
            2 -> 3
            else -> return null
        }
        return if (compressed) delta(body, bytesPer) else raw(body, bytesPer)
    }

    private fun signed(b: ByteArray, off: Int, n: Int): Int {
        var x = 0
        for (k in 0 until n) x = x or ((b[off + k].toInt() and 0xFF) shl (8 * k))
        val bits = 8 * n
        return if ((x and (1 shl (bits - 1))) != 0) x - (1 shl bits) else x
    }

    private fun raw(b: ByteArray, n: Int): List<IntArray> {
        val out = ArrayList<IntArray>()
        var o = 0
        while (o + 3 * n <= b.size) {
            out.add(intArrayOf(signed(b, o, n), signed(b, o + n, n), signed(b, o + 2 * n, n)))
            o += 3 * n
        }
        return out
    }

    private fun delta(b: ByteArray, n: Int): List<IntArray> {
        if (b.size < 3 * n) return emptyList()
        var last = intArrayOf(signed(b, 0, n), signed(b, n, n), signed(b, 2 * n, n))
        val out = arrayListOf(last)
        var o = 3 * n
        while (o + 2 <= b.size) {
            val size = b[o].toInt() and 0xFF
            val count = b[o + 1].toInt() and 0xFF
            o += 2
            if (size == 0 || size > 24) break
            val byteLen = (size * count * 3 + 7) / 8
            if (o + byteLen > b.size) break
            var bitPos = 0
            for (s in 0 until count) {
                val next = IntArray(3)
                for (ch in 0 until 3) {
                    var d = 0
                    for (k in 0 until size) {
                        val p = bitPos + k
                        val bit = ((b[o + p / 8].toInt() and 0xFF) shr (p % 8)) and 1
                        d = d or (bit shl k)
                    }
                    bitPos += size
                    if ((d and (1 shl (size - 1))) != 0) d -= (1 shl size)
                    next[ch] = last[ch] + d
                }
                out.add(next)
                last = next
            }
            o += byteLen
        }
        return out
    }
}

/**
 * Breathing from chest movement (accelerometer at 25 Hz).
 * Band-limits each axis (1 s average minus 15 s average), picks the axis that moves most,
 * and counts breaths with a hysteresis threshold. Accurate at rest, approximate while walking.
 */
class BreathEstimator {
    private val shortN = 25
    private val longN = 375
    private val shortBuf = Array(3) { ArrayDeque<Int>() }
    private val longBuf = Array(3) { ArrayDeque<Int>() }
    private val shortSum = LongArray(3)
    private val longSum = LongArray(3)
    private var n = 0L
    private val win = Array(3) { ArrayDeque<Double>() }   // 5 Hz, 30 s
    private var axis = 0
    private var tick = 0L
    private var lastAxisPick = -1000L
    private var armedLow = false
    private val crossings = ArrayDeque<Long>()

    /** Feed one sample. Every 5th sample returns the normalized breathing wave (about -3..3). */
    fun add(x: Int, y: Int, z: Int): Double? {
        val s = intArrayOf(x, y, z)
        for (a in 0..2) {
            shortBuf[a].addLast(s[a]); shortSum[a] += s[a]
            if (shortBuf[a].size > shortN) shortSum[a] -= shortBuf[a].removeFirst()
            longBuf[a].addLast(s[a]); longSum[a] += s[a]
            if (longBuf[a].size > longN) longSum[a] -= longBuf[a].removeFirst()
        }
        n++
        if (n % 5L != 0L || longBuf[0].size < 125) return null

        tick++
        for (a in 0..2) {
            val r = shortSum[a].toDouble() / shortBuf[a].size - longSum[a].toDouble() / longBuf[a].size
            win[a].addLast(r)
            if (win[a].size > 150) win[a].removeFirst()
        }
        if (tick - lastAxisPick >= 50) {
            var best = 0
            var bestSd = -1.0
            for (a in 0..2) {
                val sd = std(win[a])
                if (sd > bestSd) { bestSd = sd; best = a }
            }
            if (best != axis) { axis = best; armedLow = false }
            lastAxisPick = tick
        }
        val sd = std(win[axis])
        val v = win[axis].last()
        // Floors (in mG) keep a breath hold flat instead of blowing sensor noise up to full scale.
        val scale = maxOf(sd, MIN_SCALE)
        val thr = 0.4 * maxOf(sd, MIN_THRESHOLD_SD)
        if (v < -thr) armedLow = true
        if (armedLow && v > thr) {
            if (crossings.isEmpty() || tick - crossings.last() >= 8) crossings.addLast(tick)
            armedLow = false
        }
        while (crossings.isNotEmpty() && tick - crossings.first() > 225) crossings.removeFirst()
        return (v / scale).coerceIn(-3.0, 3.0)
    }

    private companion object {
        const val MIN_SCALE = 6.0
        const val MIN_THRESHOLD_SD = 3.0
    }

    /** Breaths per minute over the last 45 s, or null if not enough breaths yet. */
    fun rate(): Double? {
        if (crossings.size < 3) return null
        if (tick - crossings.last() > 100) return null  // no breath detected for 20 s
        val span = (crossings.last() - crossings.first()) / 5.0
        if (span < 5.0) return null
        return 60.0 * (crossings.size - 1) / span
    }

    fun reset() {
        for (a in 0..2) {
            shortBuf[a].clear(); longBuf[a].clear(); win[a].clear()
            shortSum[a] = 0; longSum[a] = 0
        }
        n = 0; tick = 0; lastAxisPick = -1000L; armedLow = false
        crossings.clear()
    }

    private fun std(d: ArrayDeque<Double>): Double {
        if (d.size < 2) return 0.0
        val m = d.average()
        return sqrt(d.sumOf { (it - m) * (it - m) } / d.size)
    }
}

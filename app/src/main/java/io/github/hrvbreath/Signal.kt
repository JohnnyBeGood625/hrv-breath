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
 * Breathing from chest movement, following the real-time method of
 * "Every Breath You Take" by Kieran Brennan (MIT License, github.com/kieranabrennan/every-breath-you-take):
 * - gravity removed with a slow exponential mean, sensor noise with a fast one,
 * - breathing signal = acceleration along the sensor's z axis (out of the chest),
 * - one breath per descending zero crossing of that signal (here with added hysteresis).
 * Input: accelerometer at 200 Hz in mG. Accurate at rest; body movement overrides it.
 */
class BreathEstimator {
    private val gravity = DoubleArray(3)
    private val smooth = DoubleArray(3)
    private var hasGravity = false
    private var n = 0L
    private var t = 0.0                 // seconds, from the sample clock
    private var armedHigh = false
    private var lastCycleT = Double.NaN

    /** Latest breathing signal in mG (z axis, gravity removed), for recording. */
    var lastSignal = 0.0
        private set
    private val periods = ArrayDeque<Double>()
    private val win = ArrayDeque<Double>()   // output samples for display scaling (30 s)
    private val motionWin = ArrayDeque<Double>()   // squared movement magnitude, last 2 s
    private var motionUntil = -1.0

    /** True while the body moves (standing up, walking): breathing cannot be measured then. */
    var moving = false
        private set

    /** Feed one sample. Returns the normalized breathing wave (about -3..3) at 10 Hz, else null. */
    fun add(x: Int, y: Int, z: Int): Double? {
        val a = doubleArrayOf(x.toDouble(), y.toDouble(), z.toDouble())
        t += 1.0 / FS
        if (!hasGravity) {
            for (i in 0..2) gravity[i] = a[i]
            hasGravity = true
        }
        for (i in 0..2) {
            gravity[i] = GRAVITY_ALPHA * gravity[i] + (1 - GRAVITY_ALPHA) * a[i]
            smooth[i] = NOISE_ALPHA * smooth[i] + (1 - NOISE_ALPHA) * (a[i] - gravity[i])
        }
        n++
        if (n % (FS / OUT_HZ) != 0L) return null

        val v = smooth[2]
        win.addLast(v)
        if (win.size > OUT_HZ * 30) win.removeFirst()

        lastSignal = v

        // Movement: breathing moves the chest by a few to about 25 mG, walking or standing up
        // by far more. While moving, and for a few seconds after, no breaths are counted.
        motionWin.addLast(smooth[0] * smooth[0] + smooth[1] * smooth[1] + smooth[2] * smooth[2])
        if (motionWin.size > OUT_HZ * 2) motionWin.removeFirst()
        if (sqrt(motionWin.average()) > MOTION_RMS) {
            if (!moving) {
                periods.clear()
                lastCycleT = Double.NaN
                armedHigh = false
            }
            motionUntil = t + MOTION_HOLD_S
        }
        moving = t < motionUntil

        // Descending zero crossing with hysteresis: the signal must first rise above +thr,
        // then fall below -thr, so sensor noise around zero is not counted as breaths.
        val thr = maxOf(HYSTERESIS * std(win), MIN_THRESHOLD)
        if (!moving && v > thr) armedHigh = true
        if (!moving && armedHigh && v < -thr) {
            armedHigh = false
            val p = t - lastCycleT
            if (lastCycleT.isNaN() || p >= MIN_PERIOD_S) {
                if (!lastCycleT.isNaN() && p <= MAX_PERIOD_S) {
                    periods.addLast(p)
                    if (periods.size > 5) periods.removeFirst()
                }
                lastCycleT = t
            }
        }

        val scale = maxOf(std(win), MIN_SCALE)
        return (v / scale).coerceIn(-3.0, 3.0)
    }

    /**
     * Breaths per minute from the median of the last 3 breath durations, or null when moving,
     * when there are too few breaths, or when no breath came for 2.5 typical cycles (6-20 s).
     */
    fun rate(): Double? {
        if (moving || periods.size < 2 || lastCycleT.isNaN()) return null
        val s = periods.toList().takeLast(3).sorted()
        val period = s[s.size / 2]
        val stale = (STALE_CYCLES * period).coerceIn(STALE_MIN_S, STALE_MAX_S)
        if (t - lastCycleT > stale) return null
        return 60.0 / period
    }

    fun reset() {
        for (i in 0..2) { gravity[i] = 0.0; smooth[i] = 0.0 }
        hasGravity = false
        n = 0; t = 0.0; armedHigh = false; lastCycleT = Double.NaN; lastSignal = 0.0
        periods.clear(); win.clear(); motionWin.clear()
        motionUntil = -1.0; moving = false
    }

    private fun std(d: ArrayDeque<Double>): Double {
        if (d.size < 2) return 0.0
        val m = d.average()
        return sqrt(d.sumOf { (it - m) * (it - m) } / d.size)
    }

    private companion object {
        const val FS = 200L              // accelerometer sample rate, Hz
        const val OUT_HZ = 10L           // breathing signal rate, Hz
        const val GRAVITY_ALPHA = 0.999  // time constant about 5 s at 200 Hz
        const val NOISE_ALPHA = 0.98     // time constant about 0.25 s at 200 Hz
        const val MIN_PERIOD_S = 2.0     // faster than 30 breaths/min is noise
        const val MAX_PERIOD_S = 30.0    // slower than 2 breaths/min is not breathing
        const val STALE_CYCLES = 2.5     // no breath for this many typical cycles: show no rate
        const val STALE_MIN_S = 6.0
        const val STALE_MAX_S = 20.0
        const val MOTION_RMS = 35.0      // mG over 2 s; deep seated breathing reached about 21
        const val MOTION_HOLD_S = 5.0    // keep "moving" this long after movement stops
        const val HYSTERESIS = 0.3       // share of the signal's spread needed to count a crossing
        const val MIN_THRESHOLD = 2.0    // mG, below this movement is treated as noise
        const val MIN_SCALE = 3.0        // mG, keeps a breath hold flat on the chart
    }
}

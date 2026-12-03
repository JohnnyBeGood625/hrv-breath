package io.github.hrvbreath

enum class Conn { DISCONNECTED, CONNECTING, CONNECTED, RECONNECTING }

/** Shared live state between the service (writer) and the screen (reader). */
object Live {
    @Volatile var conn = Conn.DISCONNECTED
    @Volatile var deviceName = ""
    @Volatile var hr = 0
    @Volatile var rmssd = Double.NaN
    @Volatile var breathRate = Double.NaN
    @Volatile var accActive = false
    @Volatile var moving = false

    @Volatile var recording = false
    @Volatile var recordingName = ""
    @Volatile var recordStart = 0L
    @Volatile var summary: Summary? = null

    // Pacer settings (written by the screen, read by the service for sound/vibration cues)
    @Volatile var pacerOn = false
    @Volatile var pacerRate = 6.0          // breaths per minute
    @Volatile var inhaleFrac = 0.4         // share of the cycle spent inhaling
    @Volatile var sound = true
    @Volatile var vibrate = true
    @Volatile var pacerStart = 0L          // elapsedRealtime when the current pacer cycle started

    private const val KEEP_MS = 70_000L
    private val hrPts = ArrayDeque<Pair<Long, Float>>()
    private val brPts = ArrayDeque<Pair<Long, Float>>()

    fun addHr(t: Long, bpm: Float) = synchronized(hrPts) {
        hrPts.addLast(Pair(t, bpm))
        while (hrPts.isNotEmpty() && t - hrPts.first().first > KEEP_MS) hrPts.removeFirst()
    }

    fun addBreath(t: Long, v: Float) = synchronized(brPts) {
        brPts.addLast(Pair(t, v))
        while (brPts.isNotEmpty() && t - brPts.first().first > KEEP_MS) brPts.removeFirst()
    }

    fun hrSnapshot(): List<Pair<Long, Float>> = synchronized(hrPts) { hrPts.toList() }
    fun breathSnapshot(): List<Pair<Long, Float>> = synchronized(brPts) { brPts.toList() }

    fun resetLive() {
        hr = 0
        rmssd = Double.NaN
        breathRate = Double.NaN
        accActive = false
        moving = false
        synchronized(hrPts) { hrPts.clear() }
        synchronized(brPts) { brPts.clear() }
    }

    /** Returns (isInhale, progress 0..1 within the current phase). */
    fun pacerPhase(now: Long): Pair<Boolean, Double> {
        val cycle = 60_000.0 / pacerRate
        val t = (now - pacerStart).toDouble().mod(cycle)
        val inhaleMs = cycle * inhaleFrac
        return if (t < inhaleMs) Pair(true, t / inhaleMs)
        else Pair(false, (t - inhaleMs) / (cycle - inhaleMs))
    }
}

data class Summary(
    val file: String,
    val durationS: Long,
    val meanHr: Double?,
    val rmssd: Double?,
    val breath: Double?,
    val artifacts: Int,
    val beats: Int,
)

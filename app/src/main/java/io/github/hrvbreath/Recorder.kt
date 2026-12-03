package io.github.hrvbreath

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import java.io.BufferedWriter
import java.io.IOException
import java.io.OutputStreamWriter
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.sqrt

/**
 * Writes a session to Download/HRVBreath/ as CSV.
 * Format matches OpenHRV (event,value,timestamp), with extra event types.
 */
class Recorder(ctx: Context) {
    val name: String =
        "HRVBreath_" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd-HH-mm-ss")) + ".csv"
    private val out: BufferedWriter
    private val fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS")
    private val startMs = SystemClock.elapsedRealtime()
    private var lines = 0

    private var rrSum = 0L
    private var rrN = 0
    private var beats = 0
    private var diffSqSum = 0.0
    private var diffN = 0
    private var artifacts = 0
    private var breathSum = 0.0
    private var breathN = 0

    init {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "text/csv")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/HRVBreath")
        }
        val resolver = ctx.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Cannot create file")
        val stream = resolver.openOutputStream(uri) ?: throw IOException("Cannot open file")
        out = BufferedWriter(OutputStreamWriter(stream, Charsets.UTF_8))
        out.write("event,value,timestamp\n")
    }

    fun event(e: String, v: String) {
        try {
            out.write(e + "," + v + "," + LocalDateTime.now().format(fmt) + "\n")
            lines++
            if (lines % 50 == 0) out.flush()
        } catch (_: IOException) {
        }
    }

    fun beat(rr: Int, accepted: Boolean, diffSq: Double?) {
        beats++
        if (accepted) {
            rrSum += rr; rrN++
            if (diffSq != null) { diffSqSum += diffSq; diffN++ }
        } else {
            artifacts++
        }
    }

    fun breath(rate: Double) {
        breathSum += rate; breathN++
    }

    fun close(): Summary {
        try { out.flush(); out.close() } catch (_: IOException) {}
        return Summary(
            file = name,
            durationS = (SystemClock.elapsedRealtime() - startMs) / 1000,
            meanHr = if (rrN > 0) 60000.0 / (rrSum.toDouble() / rrN) else null,
            rmssd = if (diffN >= 10) sqrt(diffSqSum / diffN) else null,
            breath = if (breathN > 0) breathSum / breathN else null,
            artifacts = artifacts,
            beats = beats,
        )
    }
}

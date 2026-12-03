package io.github.hrvbreath

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

/**
 * Foreground service: keeps the Bluetooth connection, computes metrics, records,
 * and plays pacer cues even when the screen is off.
 */
class HrvService : Service() {

    companion object {
        const val ACTION_CONNECT = "io.github.hrvbreath.CONNECT"
        const val ACTION_STOP = "io.github.hrvbreath.STOP"
        const val EXTRA_ADDRESS = "address"
        private const val CHANNEL_ID = "session"
        private const val NOTIF_ID = 1

        val HR_SERVICE: UUID = UUID.fromString("0000180d-0000-1000-8000-00805f9b34fb")
        val HR_MEASUREMENT: UUID = UUID.fromString("00002a37-0000-1000-8000-00805f9b34fb")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        val PMD_SERVICE: UUID = UUID.fromString("fb005c80-02e7-f387-1cad-8acd2d8df0c8")
        val PMD_CP: UUID = UUID.fromString("fb005c81-02e7-f387-1cad-8acd2d8df0c8")
        val PMD_DATA: UUID = UUID.fromString("fb005c82-02e7-f387-1cad-8acd2d8df0c8")

        /** Start accelerometer: 200 Hz, 16-bit, range 8 G. */
        val ACC_START = byteArrayOf(0x02, 0x02, 0x00, 0x01, 0xC8.toByte(), 0x00, 0x01, 0x01, 0x10, 0x00, 0x02, 0x01, 0x08, 0x00)

        @Volatile var instance: HrvService? = null
            private set
    }

    private val main = Handler(Looper.getMainLooper())
    private var gatt: BluetoothGatt? = null
    private var address: String? = null
    private var userStopped = false
    private var servicesRequested = false
    private val ops = ArrayDeque<() -> Unit>()

    private val metrics = Metrics()
    private val breath = BreathEstimator()
    private var recorder: Recorder? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var tone: ToneGenerator? = null
    private var lastPhaseInhale: Boolean? = null
    private var lastNotif = 0L
    private var lastBreathLog = 0L
    private var loopRunning = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onDestroy() {
        cleanup()
        instance = null
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CONNECT -> {
                val addr = intent.getStringExtra(EXTRA_ADDRESS)
                if (addr == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                goForeground()
                connect(addr)
            }
            ACTION_STOP -> {
                cleanup()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    // ---------- Recording (called from the screen) ----------

    fun startRecording(): Boolean {
        if (recorder != null) return true
        return try {
            val r = Recorder(this)
            recorder = r
            Live.recording = true
            Live.recordingName = r.name
            Live.recordStart = SystemClock.elapsedRealtime()
            Live.summary = null
            logPacer()
            true
        } catch (e: Exception) {
            false
        }
    }

    fun stopRecording() {
        val r = recorder ?: return
        recorder = null
        Live.recording = false
        Live.summary = r.close()
    }

    /** Called when pacer settings change, to log them in the recording. */
    fun logPacer() {
        val r = recorder ?: return
        r.event("PacerRate", if (Live.pacerOn) fmt1(Live.pacerRate) else "0")
        r.event("PacerInhaleShare", fmt1(Live.inhaleFrac * 100))
    }

    // ---------- Foreground notification ----------

    private fun goForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW)
        )
        startForeground(NOTIF_ID, buildNotification(getString(R.string.status_connecting)),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, HrvService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, getString(R.string.disconnect), stop).build())
            .build()
    }

    private fun updateNotification() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastNotif < 3000) return
        lastNotif = now
        val text = when (Live.conn) {
            Conn.CONNECTED -> getString(
                R.string.notif_text,
                if (Live.hr > 0) Live.hr.toString() else "–",
                if (Live.rmssd.isNaN()) "–" else Live.rmssd.roundToInt().toString(),
                if (Live.breathRate.isNaN()) "–" else fmt1(Live.breathRate)
            )
            Conn.RECONNECTING -> getString(R.string.status_reconnecting)
            else -> getString(R.string.status_connecting)
        }
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
    }

    // ---------- Bluetooth ----------

    @SuppressLint("MissingPermission")
    private fun connect(addr: String) {
        userStopped = false
        address = addr
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter ?: return
        val device = adapter.getRemoteDevice(addr)
        Live.conn = Conn.CONNECTING
        Live.deviceName = device.name ?: addr
        Live.resetLive()
        metrics.reset()
        breath.reset()
        acquireWakeLock()
        gatt?.close()
        gatt = device.connectGatt(this, false, callback, BluetoothDevice.TRANSPORT_LE)
        startLoop()
    }

    @SuppressLint("MissingPermission")
    private fun reconnect() {
        if (userStopped) return
        val addr = address ?: return
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter ?: return
        gatt?.close()
        gatt = adapter.getRemoteDevice(addr).connectGatt(this, true, callback, BluetoothDevice.TRANSPORT_LE)
    }

    private val callback = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            main.post {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    Live.conn = Conn.CONNECTED
                    ops.clear()
                    servicesRequested = false
                    g.requestMtu(232)
                    // Some phones never answer the MTU request: discover services anyway.
                    main.postDelayed({ discover(g) }, 1500)
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    g.close()
                    if (gatt == g) gatt = null
                    Live.accActive = false
                    Live.hr = 0
                    if (!userStopped && address != null) {
                        Live.conn = Conn.RECONNECTING
                        main.postDelayed({ reconnect() }, 2000)
                    } else {
                        Live.conn = Conn.DISCONNECTED
                    }
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            main.post { discover(g) }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            main.post { setup(g) }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            main.post { nextOp() }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            main.post { nextOp() }
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            val v = c.value ?: return
            val copy = v.copyOf()
            val id = c.uuid
            main.post { onData(id, copy) }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            val id = c.uuid
            main.post { onData(id, value) }
        }
    }

    @SuppressLint("MissingPermission")
    private fun discover(g: BluetoothGatt) {
        if (servicesRequested || g != gatt) return
        servicesRequested = true
        g.discoverServices()
    }

    private fun setup(g: BluetoothGatt) {
        ops.clear()
        val hr = g.getService(HR_SERVICE)?.getCharacteristic(HR_MEASUREMENT)
        if (hr != null) ops.addLast { enableNotify(g, hr, false) }
        val pmd = g.getService(PMD_SERVICE)
        val cp = pmd?.getCharacteristic(PMD_CP)
        val data = pmd?.getCharacteristic(PMD_DATA)
        if (cp != null && data != null) {
            ops.addLast { enableNotify(g, cp, true) }
            ops.addLast { enableNotify(g, data, false) }
            ops.addLast { write(g, cp, ACC_START) }
        }
        nextOp()
    }

    private fun nextOp() {
        val op = ops.removeFirstOrNull() ?: return
        op()
    }

    @SuppressLint("MissingPermission")
    private fun enableNotify(g: BluetoothGatt, c: BluetoothGattCharacteristic, indicate: Boolean) {
        g.setCharacteristicNotification(c, true)
        val d = c.getDescriptor(CCCD)
        if (d == null) {
            main.post { nextOp() }
            return
        }
        val v = if (indicate) BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        else BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        val ok = if (Build.VERSION.SDK_INT >= 33) {
            g.writeDescriptor(d, v) == BluetoothStatusCodes.SUCCESS
        } else {
            legacyWriteDescriptor(g, d, v)
        }
        if (!ok) main.post { nextOp() }
    }

    @SuppressLint("MissingPermission")
    private fun write(g: BluetoothGatt, c: BluetoothGattCharacteristic, v: ByteArray) {
        val ok = if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(c, v, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
        } else {
            legacyWriteCharacteristic(g, c, v)
        }
        if (!ok) main.post { nextOp() }
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun legacyWriteDescriptor(g: BluetoothGatt, d: BluetoothGattDescriptor, v: ByteArray): Boolean {
        d.value = v
        return g.writeDescriptor(d)
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun legacyWriteCharacteristic(g: BluetoothGatt, c: BluetoothGattCharacteristic, v: ByteArray): Boolean {
        c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        c.value = v
        return g.writeCharacteristic(c)
    }

    // ---------- Data ----------

    private fun onData(id: UUID, v: ByteArray) {
        when (id) {
            HR_MEASUREMENT -> onHeartRate(v)
            PMD_DATA -> onPmd(v)
        }
    }

    private fun u16(v: ByteArray, i: Int): Int =
        (v[i].toInt() and 0xFF) or ((v[i + 1].toInt() and 0xFF) shl 8)

    private fun onHeartRate(v: ByteArray) {
        if (v.isEmpty()) return
        val flags = v[0].toInt() and 0xFF
        var i = 1
        val hr: Int
        if ((flags and 0x01) != 0) {
            if (v.size < 3) return
            hr = u16(v, i); i += 2
        } else {
            if (v.size < 2) return
            hr = v[i].toInt() and 0xFF; i += 1
        }
        if ((flags and 0x08) != 0) i += 2
        Live.hr = hr
        recorder?.event("HeartRate", hr.toString())

        if ((flags and 0x10) != 0) {
            val rrs = ArrayList<Int>()
            while (i + 1 < v.size) {
                rrs.add((u16(v, i) * 1000.0 / 1024.0).roundToInt())
                i += 2
            }
            val now = SystemClock.elapsedRealtime()
            var t = now - rrs.drop(1).sum()
            for ((k, rr) in rrs.withIndex()) {
                if (k > 0) t += rr
                onBeat(rr, t)
            }
        }
    }

    private fun onBeat(rr: Int, t: Long) {
        val accepted = metrics.add(rr, t)
        val rec = recorder
        rec?.event("InterBeatInterval", rr.toString())
        rec?.beat(rr, accepted, metrics.lastDiffSq)
        if (!accepted) {
            rec?.event("Artifact", rr.toString())
            return
        }
        Live.addHr(t, 60000f / rr)
        val r = metrics.rmssd()
        if (r != null) {
            Live.rmssd = r
            rec?.event("RMSSD", fmt1(r))
        }
    }

    private fun onPmd(v: ByteArray) {
        if (v.size < 11 || (v[0].toInt() and 0xFF) != 0x02) return
        val samples = AccParser.parse(v) ?: return
        Live.accActive = true
        val now = SystemClock.elapsedRealtime()
        // One packet carries many samples (200 Hz): spread them back in time instead of
        // giving them all the arrival time, which drew the wave as a staircase.
        val n = samples.size
        for ((idx, s) in samples.withIndex()) {
            val wave = breath.add(s[0], s[1], s[2]) ?: continue
            Live.addBreath(now - (n - 1 - idx) * 5L, wave.toFloat())
            recorder?.event("BreathSignal", String.format(Locale.US, "%.2f", breath.lastSignal))
        }
        if (breath.moving != Live.moving) {
            Live.moving = breath.moving
            recorder?.event("Motion", if (breath.moving) "1" else "0")
        }
        val rate = breath.rate()
        Live.breathRate = rate ?: Double.NaN
        if (rate != null && now - lastBreathLog >= 5000) {
            lastBreathLog = now
            recorder?.event("BreathingRate", fmt1(rate))
            recorder?.breath(rate)
        }
    }

    // ---------- Pacer cues + periodic work ----------

    private val loop = object : Runnable {
        override fun run() {
            if (Live.pacerOn) {
                val inhale = Live.pacerPhase(SystemClock.elapsedRealtime()).first
                if (inhale != lastPhaseInhale) {
                    cue(inhale)
                    lastPhaseInhale = inhale
                }
            } else {
                lastPhaseInhale = null
            }
            updateNotification()
            main.postDelayed(this, 40)
        }
    }

    private fun startLoop() {
        if (loopRunning) return
        loopRunning = true
        main.post(loop)
    }

    private fun cue(inhale: Boolean) {
        if (Live.sound) {
            try {
                val t = tone ?: ToneGenerator(AudioManager.STREAM_MUSIC, 80).also { tone = it }
                t.startTone(if (inhale) ToneGenerator.TONE_PROP_BEEP else ToneGenerator.TONE_PROP_BEEP2, 150)
            } catch (_: Exception) {
            }
        }
        if (Live.vibrate) {
            try {
                val vib = getSystemService(Vibrator::class.java)
                val effect = if (inhale) VibrationEffect.createOneShot(90, VibrationEffect.DEFAULT_AMPLITUDE)
                else VibrationEffect.createWaveform(longArrayOf(0, 60, 90, 60), -1)
                vib?.vibrate(effect)
            } catch (_: Exception) {
            }
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HRVBreath:session").also {
            it.setReferenceCounted(false)
            it.acquire(6 * 60 * 60 * 1000L)
        }
    }

    @SuppressLint("MissingPermission")
    private fun cleanup() {
        userStopped = true
        stopRecording()
        main.removeCallbacksAndMessages(null)
        loopRunning = false
        try {
            gatt?.disconnect()
            gatt?.close()
        } catch (_: Exception) {
        }
        gatt = null
        ops.clear()
        Live.conn = Conn.DISCONNECTED
        Live.resetLive()
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        tone?.release()
        tone = null
    }

    private fun fmt1(x: Double) = String.format(Locale.US, "%.1f", x)
}

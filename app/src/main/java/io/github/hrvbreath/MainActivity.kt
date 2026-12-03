package io.github.hrvbreath

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var prefs: SharedPreferences

    private lateinit var status: TextView
    private lateinit var btnConnect: Button
    private lateinit var hrText: TextView
    private lateinit var rmssdText: TextView
    private lateinit var breathText: TextView
    private lateinit var chart: ChartView
    private lateinit var pacer: PacerView
    private lateinit var swPacer: Switch
    private lateinit var rateLabel: TextView
    private lateinit var seekRate: SeekBar
    private lateinit var inhaleLabel: TextView
    private lateinit var seekInhale: SeekBar
    private lateinit var cbSound: CheckBox
    private lateinit var cbVibrate: CheckBox
    private lateinit var btnRecord: Button
    private lateinit var recLabel: TextView
    private lateinit var summaryText: TextView

    private var scanning = false
    private val found = LinkedHashMap<String, String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = getSharedPreferences("settings", MODE_PRIVATE)

        status = findViewById(R.id.status)
        btnConnect = findViewById(R.id.btnConnect)
        hrText = findViewById(R.id.hr)
        rmssdText = findViewById(R.id.rmssd)
        breathText = findViewById(R.id.breath)
        chart = findViewById(R.id.chart)
        pacer = findViewById(R.id.pacer)
        swPacer = findViewById(R.id.swPacer)
        rateLabel = findViewById(R.id.rateLabel)
        seekRate = findViewById(R.id.seekRate)
        inhaleLabel = findViewById(R.id.inhaleLabel)
        seekInhale = findViewById(R.id.seekInhale)
        cbSound = findViewById(R.id.cbSound)
        cbVibrate = findViewById(R.id.cbVibrate)
        btnRecord = findViewById(R.id.btnRecord)
        recLabel = findViewById(R.id.recLabel)
        summaryText = findViewById(R.id.summary)

        // Restore pacer settings unless a session is already running
        if (HrvService.instance == null) {
            Live.pacerRate = prefs.getFloat("rate", 6f).toDouble()
            Live.inhaleFrac = prefs.getFloat("inhale", 0.4f).toDouble()
            Live.sound = prefs.getBoolean("sound", true)
            Live.vibrate = prefs.getBoolean("vibrate", true)
        }
        seekRate.progress = ((Live.pacerRate - 3.0) * 2).roundToInt()
        seekInhale.progress = (Live.inhaleFrac * 100 - 30).roundToInt()
        swPacer.isChecked = Live.pacerOn
        cbSound.isChecked = Live.sound
        cbVibrate.isChecked = Live.vibrate
        updatePacerLabels()

        btnConnect.setOnClickListener {
            if (Live.conn == Conn.DISCONNECTED) startConnectFlow()
            else startService(Intent(this, HrvService::class.java).setAction(HrvService.ACTION_STOP))
        }

        swPacer.setOnCheckedChangeListener { _, on ->
            Live.pacerOn = on
            Live.pacerStart = SystemClock.elapsedRealtime()
            applyKeepScreenOn()
            pacer.invalidate()
            HrvService.instance?.logPacer()
        }
        seekRate.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                Live.pacerRate = 3.0 + p * 0.5
                Live.pacerStart = SystemClock.elapsedRealtime()
                updatePacerLabels()
            }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {
                savePacer()
                HrvService.instance?.logPacer()
            }
        })
        seekInhale.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                Live.inhaleFrac = (30 + p) / 100.0
                Live.pacerStart = SystemClock.elapsedRealtime()
                updatePacerLabels()
            }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {
                savePacer()
                HrvService.instance?.logPacer()
            }
        })
        cbSound.setOnCheckedChangeListener { _, on -> Live.sound = on; savePacer() }
        cbVibrate.setOnCheckedChangeListener { _, on -> Live.vibrate = on; savePacer() }

        btnRecord.setOnClickListener {
            val s = HrvService.instance
            if (s == null || Live.conn == Conn.DISCONNECTED) toast(R.string.connect_first)
            else if (Live.recording) s.stopRecording()
            else if (!s.startRecording()) toast(R.string.record_failed)
            render()
        }

        if (Build.VERSION.SDK_INT >= 33 && !prefs.getBoolean("askedNotif", false) &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            prefs.edit().putBoolean("askedNotif", true).apply()
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        }
    }

    override fun onResume() {
        super.onResume()
        applyKeepScreenOn()
        main.post(refresh)
    }

    override fun onPause() {
        main.removeCallbacks(refresh)
        super.onPause()
    }

    private val refresh = object : Runnable {
        override fun run() {
            render()
            main.postDelayed(this, 250)
        }
    }

    private fun render() {
        if (!scanning) {
            status.text = when (Live.conn) {
                Conn.DISCONNECTED -> getString(R.string.status_disconnected)
                Conn.CONNECTING -> getString(R.string.status_connecting)
                Conn.CONNECTED -> getString(R.string.status_connected, Live.deviceName)
                Conn.RECONNECTING -> getString(R.string.status_reconnecting)
            }
        }
        btnConnect.setText(if (Live.conn == Conn.DISCONNECTED) R.string.connect else R.string.disconnect)
        hrText.text = if (Live.conn == Conn.CONNECTED && Live.hr > 0) Live.hr.toString() else "–"
        rmssdText.text = if (Live.rmssd.isNaN()) "–" else Live.rmssd.roundToInt().toString()
        breathText.text = when {
            Live.moving -> getString(R.string.moving)
            !Live.breathRate.isNaN() -> String.format(Locale.US, "%.1f", Live.breathRate)
            Live.conn == Conn.CONNECTED && !Live.accActive && Live.hr > 0 -> getString(R.string.na)
            else -> "–"
        }
        btnRecord.setText(if (Live.recording) R.string.record_stop else R.string.record_start)
        recLabel.text = if (Live.recording) {
            getString(R.string.recording_to, Live.recordingName,
                clock((SystemClock.elapsedRealtime() - Live.recordStart) / 1000))
        } else ""
        summaryText.text = Live.summary?.let { s ->
            getString(
                R.string.summary, s.file, clock(s.durationS),
                s.meanHr?.let { String.format(Locale.US, "%.0f", it) } ?: "–",
                s.rmssd?.let { String.format(Locale.US, "%.0f", it) } ?: "–",
                s.breath?.let { String.format(Locale.US, "%.1f", it) } ?: "–",
                s.artifacts, s.beats
            )
        } ?: ""
        chart.invalidate()
    }

    private fun clock(sec: Long) = String.format(Locale.US, "%d:%02d", sec / 60, sec % 60)

    private fun updatePacerLabels() {
        val cycle = 60.0 / Live.pacerRate
        val inh = cycle * Live.inhaleFrac
        rateLabel.text = getString(R.string.pacer_rate,
            String.format(Locale.US, "%.1f", Live.pacerRate), String.format(Locale.US, "%.1f", cycle))
        inhaleLabel.text = getString(R.string.inhale_share, (Live.inhaleFrac * 100).roundToInt(),
            String.format(Locale.US, "%.1f", inh), String.format(Locale.US, "%.1f", cycle - inh))
    }

    private fun savePacer() {
        prefs.edit()
            .putFloat("rate", Live.pacerRate.toFloat())
            .putFloat("inhale", Live.inhaleFrac.toFloat())
            .putBoolean("sound", Live.sound)
            .putBoolean("vibrate", Live.vibrate)
            .apply()
    }

    private fun applyKeepScreenOn() {
        if (Live.pacerOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    // ---------- Connecting ----------

    private fun btPermissions(): Array<String> {
        val list = if (Build.VERSION.SDK_INT >= 31) {
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        return list.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }.toTypedArray()
    }

    private fun startConnectFlow() {
        val need = btPermissions()
        if (need.isNotEmpty()) {
            requestPermissions(need, 1)
            return
        }
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            toast(R.string.bt_off)
            return
        }
        scan(adapter)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != 1) return
        if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
            startConnectFlow()
        } else {
            toast(R.string.perm_denied)
        }
    }

    @SuppressLint("MissingPermission")
    private fun scan(adapter: BluetoothAdapter) {
        if (scanning) return
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            toast(R.string.bt_off)
            return
        }
        found.clear()
        scanning = true
        status.setText(R.string.scanning)
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val name = result.scanRecord?.deviceName ?: result.device.name ?: return
                val hasHr = result.scanRecord?.serviceUuids?.any { it.uuid == HrvService.HR_SERVICE } == true
                if (name.startsWith("Polar") || hasHr) found[result.device.address] = name
            }
        }
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        try {
            scanner.startScan(null, settings, cb)
        } catch (e: Exception) {
            scanning = false
            toast(R.string.bt_off)
            return
        }
        main.postDelayed({
            try { scanner.stopScan(cb) } catch (_: Exception) {}
            scanning = false
            pickDevice()
        }, 5000)
    }

    private fun pickDevice() {
        if (found.isEmpty()) {
            toast(R.string.none_found)
            return
        }
        if (found.size == 1) {
            connectTo(found.keys.first())
            return
        }
        val addrs = found.keys.toList()
        val names = addrs.map { found[it] ?: it }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.choose_sensor)
            .setItems(names) { _, i -> connectTo(addrs[i]) }
            .show()
    }

    private fun connectTo(addr: String) {
        prefs.edit().putString("last", addr).apply()
        val i = Intent(this, HrvService::class.java)
            .setAction(HrvService.ACTION_CONNECT)
            .putExtra(HrvService.EXTRA_ADDRESS, addr)
        startForegroundService(i)
    }

    private fun toast(res: Int) = Toast.makeText(this, res, Toast.LENGTH_LONG).show()
}

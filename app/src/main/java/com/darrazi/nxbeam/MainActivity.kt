package com.darrazi.nxbeam

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import com.darrazi.nxbeam.net.TinfoilNetPush
import com.darrazi.nxbeam.usb.UsbLink
import kotlin.concurrent.thread

class MainActivity : Activity(), TransferHub.Listener {

    companion object {
        private const val REQ_PICK = 10
        private const val ACTION_USB_PERMISSION = "com.darrazi.nxbeam.USB_PERMISSION"
    }

    private lateinit var fileList: LinearLayout
    private lateinit var fileSummary: TextView
    private lateinit var radioUsb: RadioGroup
    private lateinit var usbHint: TextView
    private lateinit var serverInfo: TextView
    private lateinit var editIp: EditText
    private lateinit var statusText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var logView: TextView
    private lateinit var btnBattery: Button

    private var pendingUsbMode: String? = null

    private val usbPermissionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION_USB_PERMISSION) return
            val mode = pendingUsbMode ?: return
            pendingUsbMode = null
            val um = getSystemService(Context.USB_SERVICE) as UsbManager
            val dev = UsbLink.findSwitch(um)
            if (dev != null && um.hasPermission(dev)) {
                TransferService.start(this@MainActivity, TransferService.ACTION_USB, mode)
            } else {
                TransferHub.log("USB permission was not given.")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        fileList = findViewById(R.id.fileList)
        fileSummary = findViewById(R.id.fileSummary)
        radioUsb = findViewById(R.id.radioUsb)
        usbHint = findViewById(R.id.usbHint)
        serverInfo = findViewById(R.id.serverInfo)
        editIp = findViewById(R.id.editIp)
        statusText = findViewById(R.id.statusText)
        progressBar = findViewById(R.id.progressBar)
        logView = findViewById(R.id.logView)
        btnBattery = findViewById(R.id.btnBattery)

        findViewById<TextView>(R.id.licenseBanner).text =
            if (Licensing.TEST_BUILD) "TEST VERSION: everything is unlocked." else "Full version"
        btnBattery.setOnClickListener { askBatteryExemption() }

        GameLibrary.load(this)

        findViewById<Button>(R.id.btnAdd).setOnClickListener { pickFiles() }
        findViewById<Button>(R.id.btnClear).setOnClickListener {
            GameLibrary.clear(this)
            renderFiles()
        }
        findViewById<Button>(R.id.btnUsb).setOnClickListener { startUsb() }
        findViewById<Button>(R.id.btnWifi).setOnClickListener { startWifi() }
        findViewById<Button>(R.id.btnPush).setOnClickListener { pushToTinfoil() }
        findViewById<Button>(R.id.btnStop).setOnClickListener {
            TransferService.start(this, TransferService.ACTION_STOP)
        }
        when (prefs().getString("usb_mode", "tinfoil")) {
            "dbi" -> radioUsb.check(R.id.rbDbi)
            "goldleaf" -> radioUsb.check(R.id.rbGoldleaf)
            else -> radioUsb.check(R.id.rbTinfoil)
        }
        radioUsb.setOnCheckedChangeListener { _, _ ->
            prefs().edit().putString("usb_mode", selectedMode()).apply()
            updateUsbHint()
        }
        editIp.setText(getSharedPreferences("settings", MODE_PRIVATE).getString("switch_ip", ""))

        val filter = IntentFilter(ACTION_USB_PERMISSION)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(usbPermissionReceiver, filter, Context.RECEIVER_EXPORTED)
        else registerReceiver(usbPermissionReceiver, filter)

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }

        renderFiles()
        updateUsbHint()
        handleUsbAttach(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleUsbAttach(intent)
    }

    /** Plugging in the Switch starts the USB transfer by itself. */
    private fun handleUsbAttach(intent: Intent?) {
        if (intent?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return
        if (GameLibrary.all().isEmpty() || TransferHub.running != null) return
        TransferHub.log("Switch connected. Starting USB automatically…")
        startUsb()
    }

    private fun prefs() = getSharedPreferences("settings", MODE_PRIVATE)

    override fun onResume() {
        super.onResume()
        TransferHub.listener = this
        val history = TransferHub.history()
        logView.text = if (history.isEmpty()) "" else history.joinToString("\n", postfix = "\n")
        onStateChanged()
        updateBatteryButton()
    }

    override fun onPause() {
        if (TransferHub.listener === this) TransferHub.listener = null
        super.onPause()
    }

    override fun onDestroy() {
        try { unregisterReceiver(usbPermissionReceiver) } catch (_: Exception) {}
        super.onDestroy()
    }

    // ---- Files ----

    private fun pickFiles() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*")
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        startActivityForResult(i, REQ_PICK)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK || resultCode != RESULT_OK || data == null) return
        val uris = ArrayList<Uri>()
        val clip = data.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { uris.add(it) }
        } else {
            data.data?.let { uris.add(it) }
        }
        var added = 0
        for (u in uris) {
            try {
                contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: SecurityException) {
            }
            if (GameLibrary.add(this, u) != null) added++
        }
        renderFiles()
        if (added > 0) TransferHub.log("Added $added file(s).")
    }

    private fun renderFiles() {
        fileList.removeAllViews()
        val files = GameLibrary.all()
        val pad = (8 * resources.displayMetrics.density).toInt()
        for (f in files) {
            val tv = TextView(this)
            tv.text = "•  ${f.name}   (${Format.size(f.size)})"
            tv.setPadding(0, pad, 0, pad)
            tv.textSize = 15f
            tv.setOnClickListener {
                AlertDialog.Builder(this)
                    .setTitle("Remove this file?")
                    .setMessage(f.name)
                    .setPositiveButton("Remove") { _, _ ->
                        GameLibrary.remove(this, f)
                        renderFiles()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            fileList.addView(tv)
        }
        fileSummary.text = if (files.isEmpty()) {
            "No files yet. Tap Add files and pick your .nsp, .nsz, .xci or .xcz files."
        } else {
            "${files.size} file(s), ${Format.size(files.sumOf { it.size })}. Tap a file to remove it."
        }
    }

    // ---- USB ----

    private fun selectedMode(): String = when (radioUsb.checkedRadioButtonId) {
        R.id.rbDbi -> "dbi"
        R.id.rbGoldleaf -> "goldleaf"
        else -> "tinfoil"
    }

    private fun updateUsbHint() {
        usbHint.text = when (selectedMode()) {
            "dbi" -> "On the Switch: open DBI → \"Install title from DBIbackend\". Then plug in the cable and tap Start USB."
            "goldleaf" -> "On the Switch: open Goldleaf → \"Remote PC (via USB)\". Then tap Start USB and open the \"Phone\" drive. (Experimental)"
            else -> "On the Switch: open Tinfoil and go to its USB install screen. Then plug in the cable and tap Start USB."
        } + "\nCable: USB-C to USB-C, or an OTG adapter. Your phone must support USB OTG."
    }

    private fun startUsb() {
        if (GameLibrary.all().isEmpty()) return toast("Add at least one file first")
        if (TransferHub.running != null) return toast("Already running. Press Stop first.")
        val um = getSystemService(Context.USB_SERVICE) as UsbManager
        val dev = UsbLink.findSwitch(um)
        if (dev == null) {
            TransferHub.log("No Switch found on USB. Open the installer's USB screen on the Switch, then connect the cable.")
            return
        }
        val mode = selectedMode()
        if (um.hasPermission(dev)) {
            TransferService.start(this, TransferService.ACTION_USB, mode)
            return
        }
        pendingUsbMode = mode
        val intent = Intent(ACTION_USB_PERMISSION).setPackage(packageName)
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        um.requestPermission(dev, PendingIntent.getBroadcast(this, 0, intent, flags))
    }

    // ---- Wi-Fi ----

    private fun startWifi() {
        if (GameLibrary.all().isEmpty()) return toast("Add at least one file first")
        if (TransferHub.running != null) return toast("Already running. Press Stop first.")
        TransferService.start(this, TransferService.ACTION_WIFI)
    }

    private fun pushToTinfoil() {
        val base = TransferHub.serverUrl ?: return toast("Start the Wi-Fi server first")
        val ip = editIp.text.toString().trim()
        if (ip.isEmpty()) return toast("Type the Switch IP (Switch: System Settings → Internet)")
        getSharedPreferences("settings", MODE_PRIVATE).edit().putString("switch_ip", ip).apply()
        val names = TransferHub.serverNames
        thread(isDaemon = true, name = "tinfoil-push") {
            try {
                TinfoilNetPush.push(ip, base, names)
            } catch (e: Exception) {
                TransferHub.log("Could not reach Tinfoil at $ip:2000 (${e.message}). Is Tinfoil on its network install screen?")
            }
        }
    }

    // ---- Battery ----

    private fun isBatteryExempt(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun updateBatteryButton() {
        btnBattery.visibility = if (isBatteryExempt()) View.GONE else View.VISIBLE
    }

    private fun askBatteryExemption() {
        try {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
            )
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
                toast("Open Settings → Apps → NX Beam → Battery → Unrestricted")
            }
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    // ---- TransferHub.Listener ----

    override fun onLog(line: String) {
        logView.append(line + "\n")
    }

    override fun onProgress(label: String, done: Long, total: Long, bytesPerSecond: Double) {
        val pct = if (total > 0) (done * 100 / total).toInt() else 0
        progressBar.progress = if (total > 0) (done * 1000 / total).toInt() else 0
        val speed = if (bytesPerSecond > 0) "${Format.size(bytesPerSecond.toLong())}/s" else "--"
        val left = if (bytesPerSecond > 0) Format.duration(((total - done) / bytesPerSecond).toLong()) else "--"
        statusText.text = "Sending $label\n$pct%  ·  ${Format.size(done)} of ${Format.size(total)}\nSpeed $speed  ·  about $left left"
    }

    override fun onStateChanged() {
        val running = TransferHub.running
        statusText.text = if (running != null) "Running: $running" else "Idle"
        if (running == null) progressBar.progress = 0
        serverInfo.text = TransferHub.serverUrl?.let { "Server: $it" } ?: "Server is off"
    }
}

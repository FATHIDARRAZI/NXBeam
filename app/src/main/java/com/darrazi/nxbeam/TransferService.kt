package com.darrazi.nxbeam

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import com.darrazi.nxbeam.net.HttpFileServer
import com.darrazi.nxbeam.net.NetUtils
import com.darrazi.nxbeam.usb.DbiUsb
import com.darrazi.nxbeam.usb.GoldleafUsb
import com.darrazi.nxbeam.usb.StoppedException
import com.darrazi.nxbeam.usb.TinfoilUsb
import com.darrazi.nxbeam.usb.UsbLink
import java.io.IOException
import kotlin.concurrent.thread

/** Keeps transfers running when the screen is off or the app is in the background. */
class TransferService : Service() {

    companion object {
        const val ACTION_USB = "com.darrazi.nxbeam.USB"
        const val ACTION_WIFI = "com.darrazi.nxbeam.WIFI"
        const val ACTION_STOP = "com.darrazi.nxbeam.STOP"
        const val EXTRA_MODE = "mode"
        private const val CHANNEL = "transfers"
        private const val NOTIFICATION_ID = 1

        fun start(ctx: Context, action: String, mode: String? = null) {
            val i = Intent(ctx, TransferService::class.java).setAction(action)
            if (mode != null) i.putExtra(EXTRA_MODE, mode)
            if (action != ACTION_STOP && Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }
    }

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var stopRequested = false
    @Volatile private var detached = false
    @Volatile private var usbActive = false
    @Volatile private var usbLink: UsbLink? = null
    private var server: HttpFileServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val detachReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != UsbManager.ACTION_USB_DEVICE_DETACHED) return
            @Suppress("DEPRECATION")
            val d = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
            if (d == null || d.vendorId == UsbLink.VENDOR_ID) {
                detached = true
                usbLink?.close()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val filter = IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(detachReceiver, filter, Context.RECEIVER_EXPORTED)
        else registerReceiver(detachReceiver, filter)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_USB -> {
                goForeground("USB transfer")
                startUsb(intent.getStringExtra(EXTRA_MODE) ?: "tinfoil")
            }
            ACTION_WIFI -> {
                goForeground("Wi-Fi server")
                startWifi()
            }
            ACTION_STOP -> {
                shutdown()
                stopIfIdle()
            }
            else -> stopIfIdle()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        shutdown()
        try { unregisterReceiver(detachReceiver) } catch (_: Exception) {}
        super.onDestroy()
    }

    private fun busy(): Boolean {
        if (usbActive || server != null) {
            TransferHub.log("Already running (${TransferHub.running}). Press Stop first.")
            return true
        }
        return false
    }

    private fun startUsb(mode: String) {
        if (busy()) return
        val files = GameLibrary.withUniqueNames(GameLibrary.checkReadable(this, GameLibrary.all()))
        if (files.isEmpty()) {
            TransferHub.log("No readable files. Add your files again.")
            stopIfIdle()
            return
        }
        val label = when (mode) { "dbi" -> "DBI"; "goldleaf" -> "Goldleaf"; else -> "Tinfoil" }
        stopRequested = false
        detached = false
        usbActive = true
        acquireLocks(wifi = false)
        TransferHub.resetSpeed()
        TransferHub.setRunning("USB · $label")
        thread(name = "usb-transfer") {
            try {
                val um = getSystemService(Context.USB_SERVICE) as UsbManager
                val device = UsbLink.findSwitch(um)
                    ?: throw IOException("No Switch found. Open $label's USB screen first, then plug in the cable.")
                if (!um.hasPermission(device)) throw IOException("USB permission not granted.")
                val link = UsbLink.open(um, device) { stopRequested || detached }
                usbLink = link
                TransferHub.log("Connected to the Switch over USB ($label).")
                ReaderCache(this).use { readers ->
                    when (mode) {
                        "dbi" -> DbiUsb(link, files, readers).run()
                        "goldleaf" -> GoldleafUsb(link, files, readers).run()
                        else -> TinfoilUsb(link, files, readers).run()
                    }
                }
                TransferHub.log("USB session finished.")
            } catch (e: StoppedException) {
                TransferHub.log(if (detached) "Cable unplugged. USB stopped." else "USB stopped.")
            } catch (e: Exception) {
                TransferHub.log(if (stopRequested || detached) "USB stopped." else "USB error: ${e.message}")
            } finally {
                usbLink?.close()
                usbLink = null
                usbActive = false
                TransferHub.setRunning(if (server != null) "Wi-Fi server" else null)
                main.post { stopIfIdle() }
            }
        }
    }

    private fun startWifi() {
        if (busy()) return
        val files = GameLibrary.withUniqueNames(GameLibrary.checkReadable(this, GameLibrary.all()))
        if (files.isEmpty()) {
            TransferHub.log("No readable files. Add your files again.")
            stopIfIdle()
            return
        }
        val srv = HttpFileServer(this, files)
        val port = try {
            srv.start()
        } catch (e: IOException) {
            TransferHub.log("Could not start the server: ${e.message}")
            stopIfIdle()
            return
        }
        server = srv
        acquireLocks(wifi = true)
        TransferHub.resetSpeed()
        val ip = NetUtils.localIp()
        val url = "http://${ip ?: "PHONE-IP"}:$port/"
        TransferHub.setServer(url, files.keys.toList())
        TransferHub.setRunning("Wi-Fi server")
        if (ip == null) TransferHub.log("Could not find the phone's Wi-Fi address. Is Wi-Fi or hotspot on?")
        TransferHub.log("Wi-Fi server running at $url")
        TransferHub.log("Tinfoil: type the Switch IP below and tap Send. DBI / Tinfoil browser: add $url as an HTTP source.")
    }

    private fun shutdown() {
        stopRequested = true
        usbLink?.close()
        server?.let {
            it.stop()
            TransferHub.log("Wi-Fi server stopped.")
        }
        server = null
        TransferHub.setServer(null)
        if (!usbActive) TransferHub.setRunning(null)
    }

    private fun stopIfIdle() {
        if (usbActive || server != null) return
        releaseLocks()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun goForeground(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Transfers", NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val n = builder
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
    }

    private fun acquireLocks(wifi: Boolean) {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NXBeam:transfer").apply {
                setReferenceCounted(false)
                acquire(24 * 60 * 60 * 1000L) // big games over slow Wi-Fi can take hours
            }
        }
        if (wifi && wifiLock == null) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
            wifiLock = wm.createWifiLock(mode, "NXBeam:wifi").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseLocks() {
        try { wakeLock?.release() } catch (_: Exception) {}
        wakeLock = null
        try { wifiLock?.release() } catch (_: Exception) {}
        wifiLock = null
    }
}

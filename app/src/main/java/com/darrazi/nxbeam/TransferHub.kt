package com.darrazi.nxbeam

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Shared state between the background service and the screen: log lines, progress, what is running. */
object TransferHub {

    interface Listener {
        fun onLog(line: String)
        fun onProgress(label: String, done: Long, total: Long, bytesPerSecond: Double)
        fun onStateChanged()
    }

    private val main = Handler(Looper.getMainLooper())
    private val lines = ArrayDeque<String>()
    private val clock = SimpleDateFormat("HH:mm:ss", Locale.US)
    private var lastProgressAt = 0L

    @Volatile var listener: Listener? = null
    @Volatile var running: String? = null
        private set
    @Volatile var serverUrl: String? = null
        private set
    @Volatile var serverNames: List<String> = emptyList()

    fun log(message: String) {
        val line = "${clock.format(Date())}  $message"
        main.post {
            lines.addLast(line)
            while (lines.size > 300) lines.removeFirst()
            listener?.onLog(line)
        }
    }

    /** Main thread only. */
    fun history(): List<String> = lines.toList()

    private var bytesSent = 0L
    private var sampleAt = 0L
    private var sampleBytes = 0L
    @Volatile private var speed = 0.0 // bytes per second

    /** [sent] = bytes just sent; [done] / [total] = position in the current file. */
    fun progress(label: String, done: Long, total: Long, sent: Long) {
        val now = SystemClock.elapsedRealtime()
        val currentSpeed: Double
        synchronized(this) {
            bytesSent += sent
            if (sampleAt == 0L || now - sampleAt > 5000) {
                sampleAt = now
                sampleBytes = bytesSent
            } else if (now - sampleAt >= 1000) {
                val instant = (bytesSent - sampleBytes) * 1000.0 / (now - sampleAt)
                speed = if (speed == 0.0) instant else speed * 0.7 + instant * 0.3
                sampleAt = now
                sampleBytes = bytesSent
            }
            currentSpeed = speed
            if (done < total && now - lastProgressAt < 250) return
            lastProgressAt = now
        }
        main.post { listener?.onProgress(label, done, total, currentSpeed) }
    }

    fun resetSpeed() {
        synchronized(this) {
            sampleAt = 0L
            speed = 0.0
        }
    }

    fun setRunning(value: String?) {
        running = value
        main.post { listener?.onStateChanged() }
    }

    fun setServer(url: String?, names: List<String> = emptyList()) {
        serverUrl = url
        serverNames = names
        main.post { listener?.onStateChanged() }
    }
}

object Format {
    fun size(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var value = bytes / 1024.0
        var i = 0
        while (value >= 1024 && i < units.size - 1) {
            value /= 1024
            i++
        }
        return String.format(Locale.US, "%.1f %s", value, units[i])
    }

    fun duration(seconds: Long): String {
        if (seconds < 0) return "--"
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        return if (h > 0) "${h}h ${m}m" else if (m > 0) "${m}m ${s}s" else "${s}s"
    }
}

/**
 * Paid-version switch. This is the TEST build: everything is unlocked.
 * Later: check an activation code bought on your website here.
 */
object Licensing {
    const val TEST_BUILD = true
    fun isUnlocked(): Boolean = TEST_BUILD
}

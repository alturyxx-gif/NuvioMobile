package com.nuvio.app.features.diagnostics

import android.app.Activity
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.FrameMetrics
import android.view.Window
import com.nuvio.app.features.player.PlaybackStatLine
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking

/**
 * Records what the app is doing while "Record diagnostics" is on:
 *  - UI stalls: the main thread not answering for 250 ms+, with its most common stack while stuck
 *  - frame times of the app's own UI (not the video, which has its own surface)
 *  - CPU use of the process and its busiest threads, thermal state, every 5 s
 *  - the playback stats (decoder, HDR path, dropped frames) every 10 s while something plays
 * Everything goes to a rotating log file that the share report includes.
 */
internal object DiagnosticsRecorder {
    private const val TAG = "NuvioDiagnostics"
    private const val MAX_LOG_BYTES = 3L * 1024 * 1024
    private const val STALL_THRESHOLD_MS = 250L

    private lateinit var logFile: File
    private var appContext: Context? = null
    private var worker: HandlerThread? = null
    private var workerHandler: Handler? = null
    private var watchdog: Thread? = null
    @Volatile private var running = false
    private val timeFormat = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    /** Set by the active player; read on the worker thread. */
    @Volatile var playbackStatsProvider: (suspend () -> List<PlaybackStatLine>)? = null

    fun logDirectory(context: Context): File = File(context.filesDir, "diagnostics").apply { mkdirs() }

    fun init(context: Context) {
        appContext = context.applicationContext
        logFile = File(logDirectory(context), "diagnostics.log")
    }

    fun log(message: String) {
        Log.i(TAG, message)
        if (!running || !::logFile.isInitialized) return
        synchronized(this) {
            runCatching {
                if (logFile.length() > MAX_LOG_BYTES) {
                    logFile.renameTo(File(logFile.parentFile, "diagnostics.1.log"))
                }
                logFile.appendText("${timeFormat.format(Date())} $message\n")
            }
        }
    }

    @Synchronized
    fun start() {
        if (running) return
        running = true
        log("=== recording started (${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}) ===")
        val thread = HandlerThread("NuvioDiagnostics").apply { start() }
        worker = thread
        workerHandler = Handler(thread.looper).also { handler ->
            handler.post(cpuTick(handler))
            handler.postDelayed(playbackTick(handler), 2_000)
        }
        watchdog = Thread(::watchMainThread, "NuvioWatchdog").apply {
            isDaemon = true
            start()
        }
    }

    @Synchronized
    fun stop() {
        if (!running) return
        log("=== recording stopped ===")
        running = false
        watchdog?.interrupt()
        watchdog = null
        worker?.quitSafely()
        worker = null
        workerHandler = null
    }

    // ---- UI frame times ----

    private var frameWindow: Window? = null
    private val frameListener = Window.OnFrameMetricsAvailableListener { _, metrics, _ -> onFrame(metrics) }
    private var frames = 0
    private var slowFrames = 0
    private var frozenFrames = 0
    private var worstFrameMs = 0f
    private var worstFrameBreakdown = ""

    /** Watches the activity's own frames (the UI, not the video surface). */
    fun attach(activity: Activity) {
        detach()
        val handler = workerHandler ?: return
        frameWindow = activity.window
        runCatching { activity.window.addOnFrameMetricsAvailableListener(frameListener, handler) }
    }

    fun detach() {
        frameWindow?.let { window -> runCatching { window.removeOnFrameMetricsAvailableListener(frameListener) } }
        frameWindow = null
    }

    private fun onFrame(metrics: FrameMetrics) {
        val totalMs = metrics.getMetric(FrameMetrics.TOTAL_DURATION) / 1_000_000f
        frames++
        if (totalMs > 20f) slowFrames++
        if (totalMs > 700f) frozenFrames++
        if (totalMs > worstFrameMs) {
            worstFrameMs = totalMs
            fun ms(id: Int) = "%.0f".format(metrics.getMetric(id) / 1_000_000f)
            worstFrameBreakdown = "input ${ms(FrameMetrics.INPUT_HANDLING_DURATION)} anim ${ms(FrameMetrics.ANIMATION_DURATION)} " +
                "layout ${ms(FrameMetrics.LAYOUT_MEASURE_DURATION)} draw ${ms(FrameMetrics.DRAW_DURATION)} " +
                "sync ${ms(FrameMetrics.SYNC_DURATION)} gpu-cmd ${ms(FrameMetrics.COMMAND_ISSUE_DURATION)} " +
                "swap ${ms(FrameMetrics.SWAP_BUFFERS_DURATION)}"
        }
    }

    // ---- CPU / thermal every 5 s ----

    private val cpuSampler = ProcessCpuSampler()

    private fun cpuTick(handler: Handler): Runnable = object : Runnable {
        override fun run() {
            if (!running) return
            val cpu = cpuSampler.sample(topCount = 6)
            val thermal = appContext?.getSystemService(PowerManager::class.java)
                ?.takeIf { Build.VERSION.SDK_INT >= 29 }
                ?.currentThermalStatus
                ?.let(::thermalName)
            val frameSummary = if (frames > 0) {
                "ui frames $frames, slow(>20ms) $slowFrames, frozen(>700ms) $frozenFrames, worst %.0fms [%s]"
                    .format(worstFrameMs, worstFrameBreakdown)
            } else {
                "ui frames 0"
            }
            frames = 0; slowFrames = 0; frozenFrames = 0; worstFrameMs = 0f; worstFrameBreakdown = ""
            log("cpu ${cpu?.let(ProcessCpuSampler::format) ?: "-"} | thermal ${thermal ?: "-"} | $frameSummary")
            handler.postDelayed(this, 5_000)
        }
    }

    private fun thermalName(status: Int): String = when (status) {
        PowerManager.THERMAL_STATUS_NONE -> "none"
        PowerManager.THERMAL_STATUS_LIGHT -> "light"
        PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
        PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
        PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
        PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
        PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
        else -> status.toString()
    }

    // ---- playback stats every 10 s ----

    private var lastPlaybackSummary = ""

    private fun playbackTick(handler: Handler): Runnable = object : Runnable {
        override fun run() {
            if (!running) return
            val provider = playbackStatsProvider
            if (provider != null) {
                val lines = runCatching { runBlocking { provider() } }.getOrDefault(emptyList())
                val summary = lines.joinToString(" | ") { "${it.label.trim()}: ${it.value}" }
                // The frame counters change every time; log the rest only when it changes.
                val stable = lines.filterNot { it.label.startsWith("Frames") || it.label.startsWith("CPU") || it.label.startsWith("Buffer") }
                    .joinToString("|") { it.value }
                if (stable != lastPlaybackSummary) {
                    lastPlaybackSummary = stable
                    log("player $summary")
                } else {
                    log("player " + lines.filter { it.label.startsWith("Frames") || it.label.startsWith("Buffer") }
                        .joinToString(" | ") { "${it.label.trim()}: ${it.value}" })
                }
            }
            handler.postDelayed(this, 10_000)
        }
    }

    // ---- main thread watchdog ----

    private fun watchMainThread() {
        val main = Handler(Looper.getMainLooper())
        val mainThread = Looper.getMainLooper().thread
        val answered = AtomicLong(0)
        var sequence = 0L
        try {
            while (running) {
                val ticket = ++sequence
                val postedAt = SystemClock.uptimeMillis()
                main.post { answered.set(ticket) }
                Thread.sleep(100)
                if (answered.get() >= ticket) continue
                // Stuck: sample the main thread's stack until it answers.
                val stacks = HashMap<String, Int>()
                var samples = 0
                while (running && answered.get() < ticket) {
                    if (SystemClock.uptimeMillis() - postedAt >= STALL_THRESHOLD_MS) {
                        val key = mainThread.stackTrace.take(14).joinToString("\n    at ")
                        stacks[key] = (stacks[key] ?: 0) + 1
                        samples++
                    }
                    Thread.sleep(50)
                }
                val stallMs = SystemClock.uptimeMillis() - postedAt
                if (stallMs >= STALL_THRESHOLD_MS && samples > 0) {
                    val top = stacks.entries.sortedByDescending { it.value }.take(2)
                    log(
                        "UI STALL ${stallMs}ms (main thread busy; $samples stack samples)\n" +
                            top.joinToString("\n") { (stack, count) -> "  [$count/$samples]\n    at $stack" },
                    )
                }
            }
        } catch (_: InterruptedException) {
        }
    }
}

package com.nuvio.app.features.diagnostics

import android.app.Activity
import android.app.Application
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.view.Display
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

actual object AppDiagnostics {
    private const val PREFS = "nuvio_diagnostics"
    private const val KEY_OVERLAY = "stats_overlay"
    private const val KEY_RECORDING = "recording"

    private var appContext: Context? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val overlay = MutableStateFlow(false)
    private val recording = MutableStateFlow(false)

    actual val isSupported: Boolean = true
    actual val statsOverlayEnabled: StateFlow<Boolean> = overlay.asStateFlow()
    actual val recordingEnabled: StateFlow<Boolean> = recording.asStateFlow()

    /** Called once from MainActivity. Restores the switches and resumes recording if it was on. */
    fun initialize(activity: Activity) {
        if (appContext != null) {
            DiagnosticsRecorder.attach(activity)
            return
        }
        val context = activity.applicationContext
        appContext = context
        DiagnosticsRecorder.init(context)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        overlay.value = prefs.getBoolean(KEY_OVERLAY, false)
        recording.value = prefs.getBoolean(KEY_RECORDING, false)
        (context as? Application)?.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) = DiagnosticsRecorder.attach(activity)
            override fun onActivityPaused(activity: Activity) = DiagnosticsRecorder.detach()
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
        if (recording.value) {
            DiagnosticsRecorder.start()
            DiagnosticsRecorder.attach(activity)
        }
    }

    actual fun setStatsOverlayEnabled(enabled: Boolean) {
        overlay.value = enabled
        prefs()?.edit()?.putBoolean(KEY_OVERLAY, enabled)?.apply()
    }

    actual fun setRecordingEnabled(enabled: Boolean) {
        recording.value = enabled
        prefs()?.edit()?.putBoolean(KEY_RECORDING, enabled)?.apply()
        if (enabled) DiagnosticsRecorder.start() else DiagnosticsRecorder.stop()
    }

    actual fun shareReport() {
        val context = appContext ?: return
        scope.launch {
            val report = runCatching { buildReport(context) }
            withContext(Dispatchers.Main) {
                report.onSuccess { file -> openShareSheet(context, file) }
                    .onFailure { Toast.makeText(context, "Could not build the report: ${it.message}", Toast.LENGTH_LONG).show() }
            }
        }
    }

    private fun prefs() = appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun openShareSheet(context: Context, file: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, file.name)
            clipData = ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(
            Intent.createChooser(send, "Share diagnostics").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION),
        )
    }

    private fun buildReport(context: Context): File {
        DiagnosticsRecorder.log("report requested")
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val directory = File(context.cacheDir, "diagnostics").apply {
            deleteRecursively()
            mkdirs()
        }
        val zip = File(directory, "nuvio-diagnostics-$stamp.zip")
        ZipOutputStream(zip.outputStream().buffered()).use { out ->
            fun add(name: String, text: String) {
                out.putNextEntry(ZipEntry(name))
                out.write(text.toByteArray())
                out.closeEntry()
            }
            add("device.txt", deviceReport(context))
            add("logcat.txt", appLogcat())
            DiagnosticsRecorder.logDirectory(context).listFiles()?.sortedBy { it.name }?.forEach { file ->
                out.putNextEntry(ZipEntry(file.name))
                file.inputStream().use { it.copyTo(out) }
                out.closeEntry()
            }
        }
        return zip
    }

    /** This process's log (apps may read their own logcat without a permission). */
    private fun appLogcat(): String = runCatching {
        val process = ProcessBuilder("logcat", "-d", "-v", "threadtime", "--pid=${Process.myPid()}")
            .redirectErrorStream(true)
            .start()
        val text = process.inputStream.bufferedReader().readText()
        process.waitFor(10, TimeUnit.SECONDS)
        text
    }.getOrElse { "logcat failed: $it" }

    private fun deviceReport(context: Context): String = buildString {
        val packageInfo = runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }.getOrNull()
        appendLine("App: ${context.packageName} ${packageInfo?.versionName} (${packageInfo?.longVersionCodeCompat()})")
        appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}), Android ${Build.VERSION.RELEASE} / SDK ${Build.VERSION.SDK_INT}")
        if (Build.VERSION.SDK_INT >= 31) appendLine("SoC: ${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}")
        appendLine("Build: ${Build.FINGERPRINT}")
        appendLine("Recording diagnostics: ${recording.value}")
        appendLine()
        context.getSystemService(DisplayManager::class.java)?.displays?.forEach { display -> appendDisplay(display) }
        appendLine()
        appendLine("Video decoders (hw = hardware accelerated):")
        val types = listOf("video/dolby-vision", "video/hevc", "video/av01", "video/avc", "video/x-vnd.on2.vp9")
        MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.filter { !it.isEncoder }.forEach { info ->
            info.supportedTypes.filter { it in types }.forEach { type ->
                val hardware = if (Build.VERSION.SDK_INT >= 29) (if (info.isHardwareAccelerated) "hw" else "sw") else "?"
                val profiles = runCatching {
                    info.getCapabilitiesForType(type).profileLevels.joinToString(",") { "${it.profile}/${it.level}" }
                }.getOrDefault("")
                appendLine("  [$hardware] ${info.name}  $type  profiles(profile/level): $profiles")
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun StringBuilder.appendDisplay(display: Display) {
        appendLine("Display ${display.displayId} \"${display.name}\": ${display.mode.physicalWidth}x${display.mode.physicalHeight} @ ${display.refreshRate} Hz")
        appendLine("  modes: " + display.supportedModes.joinToString { "${it.physicalWidth}x${it.physicalHeight}@${"%.0f".format(it.refreshRate)}" })
        val hdrTypes = display.hdrCapabilities?.supportedHdrTypes?.map(::hdrTypeName).orEmpty()
        appendLine("  HDR types: ${hdrTypes.ifEmpty { listOf("none") }.joinToString()}  isHdr=${display.isHdr}  wideColor=${display.isWideColorGamut}")
        display.hdrCapabilities?.let {
            appendLine("  luminance: max ${it.desiredMaxLuminance} nits, max avg ${it.desiredMaxAverageLuminance}, min ${it.desiredMinLuminance}")
        }
        if (Build.VERSION.SDK_INT >= 34 && display.isHdrSdrRatioAvailable) {
            appendLine("  current HDR/SDR headroom: ${display.hdrSdrRatio}")
        }
    }

    private fun android.content.pm.PackageInfo.longVersionCodeCompat(): Long =
        if (Build.VERSION.SDK_INT >= 28) longVersionCode else @Suppress("DEPRECATION") versionCode.toLong()
}

internal fun hdrTypeName(type: Int): String = when (type) {
    Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION -> "Dolby Vision"
    Display.HdrCapabilities.HDR_TYPE_HDR10 -> "HDR10"
    Display.HdrCapabilities.HDR_TYPE_HLG -> "HLG"
    Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS -> "HDR10+"
    else -> "type $type"
}

package com.nuvio.app.features.player

import android.app.Activity
import android.os.Build
import android.util.Log
import android.view.Display
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberUpdatedState
import kotlin.math.abs
import kotlin.math.roundToInt

private const val TAG = "DisplayRateMatcher"

/** How far a refresh rate may be from a whole multiple of the video's frame rate (0.2%). */
private const val MULTIPLE_TOLERANCE = 0.002f

/**
 * Smooth motion, part 1: asks the screen to run at a refresh rate that is a whole multiple of
 * the video's frame rate (24 fps on a 120 Hz or 48 Hz mode), so every frame is shown for the
 * same time and 24 fps loses its 3:2 judder. Only modes at the current resolution are used, so
 * the switch is usually seamless. The window's original choice is restored on dispose.
 */
internal class DisplayRateMatcher(private val activity: Activity) {
    private var originalModeId: Int? = null

    /** Picks and requests a mode for [fps]. Returns the refresh rate the screen will use. */
    fun match(fps: Float): Float? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || fps < 10f || fps > 121f) return currentRate()
        val display = display() ?: return null
        val current = display.mode
        val candidates = display.supportedModes.filter {
            it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight
        }
        val best = candidates
            .filter { isWholeMultiple(it.refreshRate, fps) }
            // Highest multiple: smoother menus and, for libmpv, finer frame timing.
            .maxByOrNull { it.refreshRate }
        if (best == null) {
            Log.d(TAG, "no mode is a multiple of ${fps}fps among ${candidates.map { it.refreshRate }}")
            return current.refreshRate
        }
        val window = activity.window ?: return current.refreshRate
        val attributes = window.attributes
        if (originalModeId == null) originalModeId = attributes.preferredDisplayModeId
        if (attributes.preferredDisplayModeId != best.modeId) {
            attributes.preferredDisplayModeId = best.modeId
            window.attributes = attributes
            Log.d(TAG, "video ${fps}fps: display ${current.refreshRate}Hz -> ${best.refreshRate}Hz")
        }
        return best.refreshRate
    }

    fun restore() {
        val original = originalModeId ?: return
        originalModeId = null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val window = activity.window ?: return
        val attributes = window.attributes
        attributes.preferredDisplayModeId = original
        window.attributes = attributes
    }

    fun currentRate(): Float? = display()?.refreshRate

    private fun display(): Display? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            activity.display
        } else {
            @Suppress("DEPRECATION")
            activity.windowManager.defaultDisplay
        }

    private fun isWholeMultiple(rate: Float, fps: Float): Boolean {
        val ratio = rate / fps
        val whole = ratio.roundToInt()
        return whole >= 1 && abs(ratio - whole) / whole <= MULTIPLE_TOLERANCE
    }
}

/**
 * Keeps the screen's refresh rate matched to [videoFps] while [enabled]; [onRefreshRate]
 * receives the rate the screen runs at (libmpv needs it for display-resample).
 */
@Composable
internal fun MatchDisplayRate(
    activity: Activity?,
    enabled: Boolean,
    videoFps: Float?,
    onRefreshRate: (Float) -> Unit = {},
) {
    val latestOnRefreshRate = rememberUpdatedState(onRefreshRate)
    DisposableEffect(activity, enabled, videoFps) {
        val matcher = activity?.takeIf { enabled }?.let(::DisplayRateMatcher)
        if (matcher != null) {
            val rate = videoFps?.takeIf { it > 0f }?.let(matcher::match) ?: matcher.currentRate()
            rate?.let { latestOnRefreshRate.value(it) }
        }
        onDispose { matcher?.restore() }
    }
}

/**
 * The frame rate frame interpolation should produce: 60 when the screen has a mode that is a
 * multiple of 60 at its current resolution (60/120 Hz), otherwise the highest rate up to 60 that
 * divides the current refresh rate (45 on a 90 Hz-only screen).
 */
internal fun interpolationTargetFps(activity: Activity?): Float {
    if (activity == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return 60f
    val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) activity.display else {
        @Suppress("DEPRECATION")
        activity.windowManager.defaultDisplay
    } ?: return 60f
    val current = display.mode
    val rates = display.supportedModes
        .filter { it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight }
        .map { it.refreshRate }
    if (rates.any { rate -> val m = rate / 60f; abs(m - m.roundToInt()) < 0.01f && m >= 0.99f }) return 60f
    val rate = current.refreshRate
    for (divisor in 1..8) {
        val fps = rate / divisor
        if (fps <= 60.5f) return fps
    }
    return 60f
}

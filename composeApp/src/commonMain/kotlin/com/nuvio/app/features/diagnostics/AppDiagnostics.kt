package com.nuvio.app.features.diagnostics

import kotlinx.coroutines.flow.StateFlow

/**
 * Device-local troubleshooting tools: the playback stats overlay and a diagnostics recorder
 * (UI stalls, frame times, CPU per thread, player state) whose report can be shared.
 * Not synced: they describe this device.
 */
expect object AppDiagnostics {
    val isSupported: Boolean

    /** Show live decoder/HDR/frame stats over the video. */
    val statsOverlayEnabled: StateFlow<Boolean>
    fun setStatsOverlayEnabled(enabled: Boolean)

    /** Record diagnostics in the background until turned off. */
    val recordingEnabled: StateFlow<Boolean>
    fun setRecordingEnabled(enabled: Boolean)

    /** Builds a report (recorded log, app log, device and codec info) and opens the share sheet. */
    fun shareReport()
}

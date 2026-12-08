package com.nuvio.app.features.diagnostics

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

actual object AppDiagnostics {
    actual val isSupported: Boolean = false
    actual val statsOverlayEnabled: StateFlow<Boolean> = MutableStateFlow(false)
    actual fun setStatsOverlayEnabled(enabled: Boolean) = Unit
    actual val recordingEnabled: StateFlow<Boolean> = MutableStateFlow(false)
    actual fun setRecordingEnabled(enabled: Boolean) = Unit
    actual fun shareReport() = Unit
}

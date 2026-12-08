package com.nuvio.android

import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.nuvio.app.core.ui.NuvioTheme
import com.nuvio.app.features.player.AndroidPlaybackEngine
import com.nuvio.app.features.player.PlatformPlayerSurface
import com.nuvio.app.features.player.PlayerEngineController
import com.nuvio.app.features.player.PlayerPlaybackSnapshot
import com.nuvio.app.features.player.PlayerSettingsRepository
import org.junit.After
import androidx.compose.ui.test.onAllNodesWithText
import android.util.Log
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import com.nuvio.app.features.diagnostics.AppDiagnostics
import com.nuvio.app.features.player.PlaybackStatsOverlay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Dolby Vision files must show a picture in ExoPlayer. Profile 7 (UHD Blu-ray remuxes) used to
 * play black on phones: it went to a Dolby Vision decoder that only handles Profiles 5 and 8.
 * The fixtures are 1080p 8-bit HEVC (the emulator decodes no 10-bit HEVC) with a dvcC box
 * marking them as Dolby Vision
 * (scripts/make-dolby-vision-fixture.py).
 */
@RunWith(AndroidJUnit4::class)
class DolbyVisionPlaybackTest {
    private companion object { const val TAG = "DolbyVisionTest" }

    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private var originalMapDv7 = false

    @After fun restoreSetting() {
        PlayerSettingsRepository.setMapDV7ToHevc(originalMapDv7)
    }

    @Test fun profile7PlaysWithHevcFallbackOn() = play("dv-p7.mp4", mapDv7ToHevc = true)

    // Off is the default: Profile 7 must still play on a device whose DV decoder can't take it.
    @Test fun profile7PlaysWithHevcFallbackOff() = play("dv-p7.mp4", mapDv7ToHevc = false)

    // The same video without the Dolby Vision box: what every DV file should match.
    @Test fun hevcControl() = play("hevc.mp4", mapDv7ToHevc = false)

    @Test fun profile8PlaysUnchanged() = play("dv-p81.mp4", mapDv7ToHevc = false)

    /** Record diagnostics logs the decoder and CPU while something plays, and builds a report. */
    @Test fun diagnosticsRecorderLogsPlayback() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        AppDiagnostics.initialize(compose.activity)
        AppDiagnostics.setRecordingEnabled(true)
        try {
            val log = File(context.filesDir, "diagnostics/diagnostics.log")
            play("dv-p7.mp4", mapDv7ToHevc = false)
            compose.waitUntil(20_000) { log.exists() && log.readText().let { "cpu " in it && "player " in it } }
            val text = log.readText()
            Log.i(TAG, "diagnostics.log:\n$text")
            assertTrue("decoder not logged", "video decoder " in text)
            AppDiagnostics.shareReport()
            val reports = File(context.cacheDir, "diagnostics")
            compose.waitUntil(20_000) { reports.listFiles()?.any { it.name.endsWith(".zip") && it.length() > 0 } == true }
        } finally {
            AppDiagnostics.setRecordingEnabled(false)
            InstrumentationRegistry.getInstrumentation().uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
        }
    }

    private fun play(fixture: String, mapDv7ToHevc: Boolean) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        PlayerSettingsRepository.ensureLoaded()
        originalMapDv7 = PlayerSettingsRepository.uiState.value.mapDV7ToHevc
        PlayerSettingsRepository.setMapDV7ToHevc(mapDv7ToHevc)

        val directory = File(instrumentation.targetContext.cacheDir, "dolby-vision-test").apply { mkdirs() }
        val file = File(directory, fixture)
        instrumentation.context.assets.open("dolby-vision/$fixture").use { input ->
            file.outputStream().use(input::copyTo)
        }

        var controller by mutableStateOf<PlayerEngineController?>(null)
        var snapshot = PlayerPlaybackSnapshot()
        var error: String? = null
        compose.setContent {
            NuvioTheme {
              Box(Modifier.fillMaxSize()) {
                PlatformPlayerSurface(
                    sourceUrl = Uri.fromFile(file).toString(),
                    modifier = Modifier.fillMaxSize().background(Color.Black),
                    playbackEngine = AndroidPlaybackEngine.ExoPlayer,
                    playWhenReady = true,
                    onControllerReady = { controller = it },
                    onSnapshot = { snapshot = it },
                    onError = { error = it },
                )
                PlaybackStatsOverlay(controller, Modifier.align(Alignment.TopStart).padding(24.dp))
              }
            }
        }

        // The video size only arrives once the decoder has output a frame.
        compose.waitUntil(30_000) {
            compose.runOnIdle { error != null || (snapshot.videoWidth > 0 && snapshot.positionMs >= 1_500) }
        }
        compose.runOnIdle {
            assertNull("playback error", error)
            assertEquals(1920, snapshot.videoWidth)
            assertEquals(1080, snapshot.videoHeight)
            controller!!.pause()
        }
        val stats = runBlocking { controller!!.getPlaybackStats() }
        Log.i(TAG, "$fixture stats:\n" + stats.joinToString("\n") { "  ${it.label}: ${it.value}${if (it.warn) "  [!]" else ""}" })
        fun stat(label: String) = stats.firstOrNull { it.label == label }?.value
        assertTrue("decoder missing: ${stat("Decoder")}", stat("Decoder")?.startsWith("c2.") == true)
        assertTrue("video line: ${stat("Video")}", stat("Video")?.startsWith("1920x1080") == true)
        assertTrue("no Showing line", stat("Showing") != null)
        // Base-layer playback for every DV file on a device without a DV decoder (this emulator).
        if (fixture == "hevc.mp4") assertNull("DV line on plain HEVC", stat("DV path"))
        if (fixture == "dv-p7.mp4") assertTrue("no DV base-layer line", stat("DV path") != null)
        // The overlay refreshes every second; it must have picked up the decoder by now.
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText("hevc.decoder", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        val name = "${fixture.removeSuffix(".mp4")}-map-${if (mapDv7ToHevc) "on" else "off"}.png"
        assertTrue("The video area is black ($name)", screenshotShowsPicture(name))
    }

    /** Saves a screenshot and checks the centre of the screen isn't uniformly black. */
    private fun screenshotShowsPicture(name: String): Boolean {
        compose.waitForIdle()
        Thread.sleep(500)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val directory = File(instrumentation.targetContext.getExternalFilesDir(null), "dolby-vision-tests").apply { mkdirs() }
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
        try {
            File(directory, name).outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            var bright = 0
            val samples = 20
            for (y in 1 until samples) for (x in 1 until samples) {
                val pixel = bitmap.getPixel(bitmap.width * x / samples, bitmap.height * y / samples)
                val luma = (pixel shr 16 and 0xFF) + (pixel shr 8 and 0xFF) + (pixel and 0xFF)
                if (luma > 60) bright++
            }
            return bright > samples * samples / 10
        } finally {
            bitmap.recycle()
        }
    }
}

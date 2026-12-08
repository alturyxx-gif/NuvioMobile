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

        var controller: PlayerEngineController? = null
        var snapshot = PlayerPlaybackSnapshot()
        var error: String? = null
        compose.setContent {
            NuvioTheme {
                PlatformPlayerSurface(
                    sourceUrl = Uri.fromFile(file).toString(),
                    modifier = Modifier.fillMaxSize().background(Color.Black),
                    playbackEngine = AndroidPlaybackEngine.ExoPlayer,
                    playWhenReady = true,
                    onControllerReady = { controller = it },
                    onSnapshot = { snapshot = it },
                    onError = { error = it },
                )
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

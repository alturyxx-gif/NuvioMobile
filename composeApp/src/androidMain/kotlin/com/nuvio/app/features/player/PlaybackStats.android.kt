package com.nuvio.app.features.player

import android.media.MediaFormat
import android.os.Build
import android.view.Display
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.nuvio.app.features.diagnostics.ProcessCpuSampler
import com.nuvio.app.features.diagnostics.hdrTypeName

/**
 * What the video renderer actually did, filled in by [DolbyVisionProfile7VideoRenderer]: which
 * decoder ran and what colour format came out of it. ExoPlayer's public API exposes neither.
 */
internal class VideoPipelineMonitor {
    @Volatile var decoderName: String? = null
    @Volatile var decoderHardware: Boolean? = null
    /** The decoder's own MIME type; differs from the track's for Dolby Vision played as HEVC. */
    @Volatile var decoderMimeType: String? = null
    @Volatile var outputTransfer: Int? = null
    @Volatile var outputStandard: Int? = null
    @Volatile var outputHdrStaticInfo = false
    /** HDR10+ dynamic metadata seen, from the container (MKV/MP4) or reported by the decoder. */
    @Volatile var hdr10Plus = false

    fun reset() {
        decoderName = null
        decoderHardware = null
        decoderMimeType = null
        outputTransfer = null
        outputStandard = null
        outputHdrStaticInfo = false
        hdr10Plus = false
    }
}

private val cpuSampler = ProcessCpuSampler()

/** CPU use since the previous call; reads /proc, so call it off the main thread. */
internal fun cpuStatLine(): PlaybackStatLine? = cpuSampler.sample(topCount = 3)?.let { sample ->
    PlaybackStatLine("CPU", ProcessCpuSampler.format(sample), warn = sample.percent > 150f)
}

/** Overlay lines for ExoPlayer. Reads the player, so call it on the main thread. */
@OptIn(UnstableApi::class)
internal fun exoPlaybackStats(player: ExoPlayer, monitor: VideoPipelineMonitor, display: Display?): List<PlaybackStatLine> {
    val format = player.videoFormat ?: return listOf(PlaybackStatLine("Engine", "ExoPlayer · no video track yet"))
    val lines = mutableListOf(PlaybackStatLine("Engine", "ExoPlayer"))

    val decoder = monitor.decoderName
    lines += when {
        decoder == null -> PlaybackStatLine("Decoder", "not started")
        monitor.decoderHardware == false -> PlaybackStatLine("Decoder", "$decoder (SOFTWARE: decoding on the CPU)", warn = true)
        else -> PlaybackStatLine("Decoder", "$decoder (hardware)")
    }

    val dolbyVisionProfile = dolbyVisionProfile(format)
    val decodedAsBaseLayer = dolbyVisionProfile != null && monitor.decoderMimeType != null &&
        monitor.decoderMimeType != MimeTypes.VIDEO_DOLBY_VISION
    val sourceHdr = sourceHdrName(format, monitor)
    lines += PlaybackStatLine(
        "Source",
        buildString {
            append(codecName(format))
            if (dolbyVisionProfile != null) append(" · Dolby Vision profile $dolbyVisionProfile")
            append(" · ").append(sourceHdr)
        },
    )
    if (decodedAsBaseLayer) {
        lines += PlaybackStatLine("DV path", "Dolby Vision layer skipped; playing the base layer (below)")
    }
    lines += PlaybackStatLine("Decoded", outputDescription(monitor))
    lines += displayLines(display)
    lines += showingLine(format, monitor, display, dolbyVisionProfile, decodedAsBaseLayer)

    val fps = format.frameRate.takeIf { it > 0f }?.let { " @ %.3f fps".format(it) }.orEmpty()
    val bitrate = format.bitrate.takeIf { it > 0 }?.let { " · %.1f Mbps".format(it / 1_000_000f) }.orEmpty()
    lines += PlaybackStatLine("Video", "${format.width}x${format.height}$fps$bitrate")

    player.videoDecoderCounters?.let { counters ->
        counters.ensureUpdated()
        lines += PlaybackStatLine(
            "Frames",
            "rendered ${counters.renderedOutputBufferCount} · dropped ${counters.droppedBufferCount} · " +
                "skipped ${counters.skippedOutputBufferCount}",
            warn = counters.droppedBufferCount > 0,
        )
    }
    if (com.nuvio.app.features.player.interpolation.FrameInterpolationStats.active) {
        val stats = com.nuvio.app.features.player.interpolation.FrameInterpolationStats
        lines += PlaybackStatLine("Interpolation", stats.summary(), warn = stats.skipped > 0)
    }
    val bufferedS = (player.bufferedPosition - player.currentPosition).coerceAtLeast(0L) / 1000f
    lines += PlaybackStatLine("Buffer", "%.1f s ahead".format(bufferedS), warn = bufferedS < 2f && player.isLoading)
    return lines
}

/** Overlay lines for libmpv, from its properties. */
internal fun mpvPlaybackStats(property: (String) -> String?, display: Display?): List<PlaybackStatLine> {
    val lines = mutableListOf(PlaybackStatLine("Engine", "libmpv (vo ${property("current-vo") ?: "?"})"))
    val hwdec = property("hwdec-current")
    lines += if (hwdec.isNullOrBlank() || hwdec == "no") {
        PlaybackStatLine("Decoder", "${property("video-codec") ?: "?"} · SOFTWARE (CPU)", warn = true)
    } else {
        PlaybackStatLine("Decoder", "${property("video-codec") ?: "?"} · hardware ($hwdec)")
    }
    val gamma = property("video-params/gamma")
    val primaries = property("video-params/primaries")
    val sourceHdr = when (gamma) {
        "pq" -> "HDR10 (PQ)"
        "hlg" -> "HLG"
        null -> "?"
        else -> "SDR ($gamma)"
    }
    lines += PlaybackStatLine("Source", "$sourceHdr · ${primaries ?: "?"}")
    val outGamma = property("video-out-params/gamma")
    lines += PlaybackStatLine("Output", "${outGamma ?: "?"} · ${property("video-out-params/primaries") ?: "?"}")
    lines += displayLines(display)
    val sourceIsHdr = gamma == "pq" || gamma == "hlg"
    lines += when {
        !sourceIsHdr -> PlaybackStatLine("Showing", "SDR")
        outGamma == "pq" || outGamma == "hlg" -> PlaybackStatLine("Showing", "HDR passthrough ($outGamma)")
        else -> PlaybackStatLine("Showing", "SDR: mpv tone-maps HDR to SDR (no HDR output on Android)", warn = true)
    }
    val w = property("video-params/w")
    val h = property("video-params/h")
    val fps = property("container-fps")?.toDoubleOrNull()?.let { " @ %.3f fps".format(it) }.orEmpty()
    lines += PlaybackStatLine("Video", "${w}x$h$fps")
    val dropped = property("frame-drop-count")?.toLongOrNull() ?: 0
    val decoderDropped = property("decoder-frame-drop-count")?.toLongOrNull() ?: 0
    lines += PlaybackStatLine("Frames", "dropped $dropped · decoder dropped $decoderDropped", warn = dropped + decoderDropped > 0)
    property("demuxer-cache-duration")?.toDoubleOrNull()?.let {
        lines += PlaybackStatLine("Buffer", "%.1f s ahead".format(it), warn = it < 2.0)
    }
    return lines
}

private fun dolbyVisionProfile(format: Format): Int? {
    if (format.sampleMimeType != MimeTypes.VIDEO_DOLBY_VISION) return null
    // codecs: dvhe.07.06 / dvh1.08.06 / dav1.10.06
    return format.codecs?.split('.')?.getOrNull(1)?.toIntOrNull()
}

private fun codecName(format: Format): String {
    val codecs = format.codecs.orEmpty()
    return when {
        codecs.startsWith("dvhe") || codecs.startsWith("dvh1") || codecs.startsWith("hev1") ||
            codecs.startsWith("hvc1") || format.sampleMimeType == MimeTypes.VIDEO_H265 -> "HEVC"
        codecs.startsWith("dav1") || format.sampleMimeType == MimeTypes.VIDEO_AV1 -> "AV1"
        format.sampleMimeType == MimeTypes.VIDEO_H264 -> "H.264"
        format.sampleMimeType == MimeTypes.VIDEO_VP9 -> "VP9"
        else -> format.sampleMimeType ?: "?"
    } + format.colorInfo?.lumaBitdepth?.takeIf { it > 0 }?.let { " ${it}-bit" }.orEmpty()
}

private fun sourceHdrName(format: Format, monitor: VideoPipelineMonitor): String {
    val base = when (format.colorInfo?.colorTransfer) {
        C.COLOR_TRANSFER_ST2084 -> if (monitor.hdr10Plus) "HDR10+ (PQ + dynamic metadata)" else "HDR10 (PQ)"
        C.COLOR_TRANSFER_HLG -> "HLG"
        C.COLOR_TRANSFER_SDR, C.COLOR_TRANSFER_GAMMA_2_2 -> "SDR"
        else -> when (monitor.outputTransfer) {
            // Not tagged in the container (common in remuxes); the video stream carries it.
            MediaFormat.COLOR_TRANSFER_ST2084 -> if (monitor.hdr10Plus) "HDR10+ (from the video stream)" else "HDR10 (from the video stream)"
            MediaFormat.COLOR_TRANSFER_HLG -> "HLG (from the video stream)"
            else -> "SDR/unspecified"
        }
    }
    val space = when (format.colorInfo?.colorSpace) {
        C.COLOR_SPACE_BT2020 -> "BT.2020"
        C.COLOR_SPACE_BT709 -> "BT.709"
        C.COLOR_SPACE_BT601 -> "BT.601"
        else -> null
    }
    return listOfNotNull(base, space).joinToString(" ")
}

private fun outputDescription(monitor: VideoPipelineMonitor): String {
    val transfer = when (monitor.outputTransfer) {
        MediaFormat.COLOR_TRANSFER_ST2084 -> "PQ (HDR)"
        MediaFormat.COLOR_TRANSFER_HLG -> "HLG (HDR)"
        MediaFormat.COLOR_TRANSFER_SDR_VIDEO -> "SDR"
        MediaFormat.COLOR_TRANSFER_LINEAR -> "linear"
        null -> "not reported"
        else -> "transfer ${monitor.outputTransfer}"
    }
    val standard = when (monitor.outputStandard) {
        MediaFormat.COLOR_STANDARD_BT2020 -> "BT.2020"
        MediaFormat.COLOR_STANDARD_BT709 -> "BT.709"
        MediaFormat.COLOR_STANDARD_BT601_PAL, MediaFormat.COLOR_STANDARD_BT601_NTSC -> "BT.601"
        else -> null
    }
    return listOfNotNull(
        transfer,
        standard,
        "static HDR metadata".takeIf { monitor.outputHdrStaticInfo },
        "HDR10+ metadata".takeIf { monitor.hdr10Plus },
    ).joinToString(" · ")
}

@Suppress("DEPRECATION")
private fun displayHdrTypes(display: Display?): List<Int> =
    display?.hdrCapabilities?.supportedHdrTypes?.toList().orEmpty()

private fun headroom(display: Display?): Float? =
    if (display != null && Build.VERSION.SDK_INT >= 34 && display.isHdrSdrRatioAvailable) display.hdrSdrRatio else null

private fun displayLines(display: Display?): List<PlaybackStatLine> {
    if (display == null) return emptyList()
    val types = displayHdrTypes(display).map(::hdrTypeName)
    val ratio = headroom(display)?.let { " · headroom now ×%.2f".format(it) }.orEmpty()
    return listOf(PlaybackStatLine("Display", "${types.ifEmpty { listOf("no HDR") }.joinToString()}$ratio"))
}

private fun showingLine(
    format: Format,
    monitor: VideoPipelineMonitor,
    display: Display?,
    dolbyVisionProfile: Int?,
    decodedAsBaseLayer: Boolean,
): PlaybackStatLine {
    val types = displayHdrTypes(display)
    // The decoder's output is what reaches the screen; the container's tag can be missing.
    val transfer = when (monitor.outputTransfer) {
        MediaFormat.COLOR_TRANSFER_ST2084 -> C.COLOR_TRANSFER_ST2084
        MediaFormat.COLOR_TRANSFER_HLG -> C.COLOR_TRANSFER_HLG
        else -> format.colorInfo?.colorTransfer
    }
    val baseIsHdr = transfer == C.COLOR_TRANSFER_ST2084 || transfer == C.COLOR_TRANSFER_HLG
    // Dolby Vision on a DV decoder is HDR whatever the base layer says; played as its base layer,
    // it is whatever that layer is.
    val sourceIsHdr = baseIsHdr || (dolbyVisionProfile != null && !decodedAsBaseLayer)
    val ratio = headroom(display)
    val label = "Showing"
    return when {
        !sourceIsHdr -> PlaybackStatLine(label, "SDR")
        dolbyVisionProfile != null && !decodedAsBaseLayer && monitor.decoderMimeType != null ->
            if (Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION in types) {
                PlaybackStatLine(label, "Dolby Vision")
            } else {
                PlaybackStatLine(label, "Dolby Vision decoder, but the display lists no Dolby Vision", warn = true)
            }
        monitor.outputTransfer == MediaFormat.COLOR_TRANSFER_SDR_VIDEO ->
            PlaybackStatLine(label, "SDR: the decoder converted HDR to SDR", warn = true)
        transfer == C.COLOR_TRANSFER_HLG && Display.HdrCapabilities.HDR_TYPE_HLG !in types ->
            PlaybackStatLine(label, "SDR: display has no HLG, Android tone-maps", warn = true)
        transfer != C.COLOR_TRANSFER_HLG && Display.HdrCapabilities.HDR_TYPE_HDR10 !in types ->
            PlaybackStatLine(label, "SDR: display has no HDR10, Android tone-maps", warn = true)
        ratio != null && ratio < 1.05f ->
            PlaybackStatLine(label, "HDR sent, but the screen is not in HDR mode (headroom ×%.2f)".format(ratio), warn = true)
        else -> {
            val kind = when {
                transfer == C.COLOR_TRANSFER_HLG -> "HLG"
                monitor.hdr10Plus && Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS in types -> "HDR10+"
                else -> "HDR10"
            }
            PlaybackStatLine(label, kind + if (decodedAsBaseLayer) " (Dolby Vision base layer)" else "")
        }
    }
}

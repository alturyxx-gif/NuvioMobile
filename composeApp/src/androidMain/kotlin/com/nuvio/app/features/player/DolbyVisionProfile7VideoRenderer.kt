package com.nuvio.app.features.player

import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaFormat
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.MediaFormatUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.video.VideoSink
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import com.nuvio.app.features.diagnostics.DiagnosticsRecorder
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer

/**
 * Plays Dolby Vision Profile 7 (UHD Blu-ray: HEVC base layer + enhancement layer) as its
 * HDR10 base layer on the plain HEVC decoder.
 *
 * The bundled ExoPlayer accepts setMapDV7ToHevc but never uses it when picking a decoder, so a
 * Profile 7 track went to the device's Dolby Vision decoder. Phone DV decoders only handle
 * Profiles 5 and 8, which left the picture black. HEVC decoders skip the enhancement layer and
 * RPU NAL units (types 62/63), so the base layer plays as HDR10 (HDR10+ metadata included).
 *
 * The fallback applies when [forceHevcFallback] is on (the "DV7 - HEVC Fallback" setting), or
 * when no Dolby Vision decoder on the device lists Profile 7 support.
 */
@OptIn(UnstableApi::class)
internal class DolbyVisionProfile7VideoRenderer(
    builder: Builder,
    private val forceHevcFallback: Boolean,
    private val monitor: VideoPipelineMonitor? = null,
) : MediaCodecVideoRenderer(builder) {

    override fun onCodecInitialized(
        name: String,
        configuration: MediaCodecAdapter.Configuration,
        initializedTimestampMs: Long,
        initializationDurationMs: Long,
    ) {
        super.onCodecInitialized(name, configuration, initializedTimestampMs, initializationDurationMs)
        val info = codecInfo
        monitor?.apply {
            outputTransfer = null
            outputStandard = null
            outputHdrStaticInfo = false
            decoderName = name
            decoderHardware = info?.hardwareAccelerated
            decoderMimeType = info?.codecMimeType
        }
        val input = codecInputFormat
        DiagnosticsRecorder.log(
            "video decoder $name (${if (info?.hardwareAccelerated == true) "hardware" else "software"}, " +
                "${info?.codecMimeType}) for ${input?.sampleMimeType} ${input?.codecs} " +
                "${input?.width}x${input?.height} in ${initializationDurationMs}ms",
        )
    }

    /** The decoder's latest output format: its colour keys are right even when the file's are missing. */
    private var decoderOutputFormat: MediaFormat? = null

    override fun onOutputFormatChanged(format: Format, mediaFormat: MediaFormat?) {
        // Set before super: super hands the format to the video effects pipeline.
        decoderOutputFormat = mediaFormat
        super.onOutputFormatChanged(format, mediaFormat)
        val output = mediaFormat ?: return
        monitor?.apply {
            if (output.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) outputTransfer = output.getInteger(MediaFormat.KEY_COLOR_TRANSFER)
            if (output.containsKey(MediaFormat.KEY_COLOR_STANDARD)) outputStandard = output.getInteger(MediaFormat.KEY_COLOR_STANDARD)
            outputHdrStaticInfo = output.containsKey(MediaFormat.KEY_HDR_STATIC_INFO)
            if (output.containsKey(MediaFormat.KEY_HDR10_PLUS_INFO)) hdr10Plus = true
        }
        DiagnosticsRecorder.log("video decoder output format: $output")
    }

    /**
     * With video effects on (frame interpolation, libass effects mode), Media3 picks HDR or SDR
     * output from the format's colour info. Remuxes often leave it empty, and Media3 then treats
     * HDR as SDR: PQ/HLG video shown as SDR looks washed out. Fill it in from the decoder.
     */
    override fun changeVideoSinkInputStream(
        videoSink: VideoSink,
        inputType: Int,
        format: Format,
        firstFrameReleaseInstruction: Int,
    ) {
        val fixed = format.colorInfo?.takeIf { it.isDataSpaceValid }?.let { format } ?: run {
            val decoderColor = decoderOutputFormat?.let { MediaFormatUtil.getColorInfo(it) }
            if (decoderColor != null && decoderColor.isDataSpaceValid) {
                DiagnosticsRecorder.log("video colour info missing in the file; using the decoder's: $decoderColor")
                format.buildUpon().setColorInfo(decoderColor).build()
            } else {
                format
            }
        }
        super.changeVideoSinkInputStream(videoSink, inputType, fixed, firstFrameReleaseInstruction)
    }

    override fun handleInputBufferSupplementalData(buffer: DecoderInputBuffer) {
        // ExoPlayer passes container HDR10+ metadata (MKV BlockAdditional / MP4) to the decoder here.
        if ((buffer.supplementalData?.remaining() ?: 0) > 0) monitor?.hdr10Plus = true
        super.handleInputBufferSupplementalData(buffer)
    }

    override fun supportsFormat(mediaCodecSelector: MediaCodecSelector, format: Format): Int =
        super.supportsFormat(selectorFor(mediaCodecSelector, format), format)

    override fun getDecoderInfos(
        mediaCodecSelector: MediaCodecSelector,
        format: Format,
        requiresSecureDecoder: Boolean,
    ): List<MediaCodecInfo> {
        val infos = super.getDecoderInfos(selectorFor(mediaCodecSelector, format), format, requiresSecureDecoder)
        // ExoPlayer ranks the HEVC decoders against the Dolby Vision format, which none of them
        // claims, so its order says nothing. A software decoder on a 4K remux keeps the video
        // smooth but starves the CPU, so hardware decoders go first. Stable: keeps the
        // device's order within each group.
        return if (isDolbyVisionProfile7(format)) infos.sortedByDescending { it.hardwareAccelerated } else infos
    }

    override fun getMediaFormat(
        format: Format,
        codecMimeType: String,
        codecMaxValues: CodecMaxValues,
        codecOperatingRate: Float,
        deviceNeedsNoPostProcessWorkaround: Boolean,
        tunnelingAudioSessionId: Int,
    ): MediaFormat {
        val mediaFormat = super.getMediaFormat(
            format,
            codecMimeType,
            codecMaxValues,
            codecOperatingRate,
            deviceNeedsNoPostProcessWorkaround,
            tunnelingAudioSessionId,
        )
        // ExoPlayer copies the Dolby Vision profile (128) onto the codec; the HEVC decoder needs
        // the base layer's profile instead.
        if (isDolbyVisionProfile7(format) && codecMimeType == MimeTypes.VIDEO_H265) {
            mediaFormat.setInteger(MediaFormat.KEY_PROFILE, CodecProfileLevel.HEVCProfileMain10)
        }
        return mediaFormat
    }

    private fun selectorFor(selector: MediaCodecSelector, format: Format): MediaCodecSelector {
        if (!isDolbyVisionProfile7(format)) return selector
        if (!forceHevcFallback && deviceHasProfile7Decoder(selector)) return selector
        return MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
            val queried = if (mimeType == MimeTypes.VIDEO_DOLBY_VISION) MimeTypes.VIDEO_H265 else mimeType
            selector.getDecoderInfos(queried, requiresSecureDecoder, requiresTunnelingDecoder)
        }
    }

    private fun deviceHasProfile7Decoder(selector: MediaCodecSelector): Boolean =
        runCatching {
            selector.getDecoderInfos(MimeTypes.VIDEO_DOLBY_VISION, false, false).any { info ->
                info.profileLevels.any { it.profile == CodecProfileLevel.DolbyVisionProfileDvheDtb }
            }
        }.getOrDefault(false)

    companion object {
        fun isDolbyVisionProfile7(format: Format): Boolean =
            format.sampleMimeType == MimeTypes.VIDEO_DOLBY_VISION &&
                MediaCodecUtil.getCodecProfileAndLevel(format)?.first ==
                CodecProfileLevel.DolbyVisionProfileDvheDtb
    }
}

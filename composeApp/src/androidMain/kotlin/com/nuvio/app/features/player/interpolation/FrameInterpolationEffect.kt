package com.nuvio.app.features.player.interpolation

import android.content.Context
import android.opengl.GLES20
import android.opengl.GLES30
import android.util.Log
import androidx.media3.common.GlObjectsProvider
import androidx.media3.common.GlTextureInfo
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import com.google.common.util.concurrent.MoreExecutors
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executor
import kotlin.math.ceil
import kotlin.math.roundToLong

private const val TAG = "FrameInterpolation"

/**
 * How frames should fill the player, set by the player UI. With video effects, Media3 draws each
 * frame into the player area keeping its shape, so the view's own zoom modes can't crop or
 * stretch; the effect does it instead (the view is left on fill so the area is the whole player).
 */
internal object InterpolationViewport {
    /** 0 = fit, 1 = stretch to the player, 2 = zoom (crop) to the player. */
    @Volatile var mode = 0
    /** Player area width / height; 0 until laid out. */
    @Volatile var aspect = 0f
}

/** Live numbers for the playback stats overlay (Settings > Advanced > stats overlay). */
internal object FrameInterpolationStats {
    @Volatile var active = false
    @Volatile var targetFps = 0f
    @Volatile var pairs = 0L
    @Volatile var made = 0L
    /** Whether frames reach the effect as HDR (false = Media3 tone-mapped to SDR before it). */
    @Volatile var hdr = false
    @Volatile var skipped = 0L
    /** GPU+CPU time to estimate motion for one pair, smoothed, in ms (sampled every 24 pairs). */
    @Volatile var motionMs = 0f
    @Volatile var motionSize = ""

    fun reset(target: Float) {
        active = true; targetFps = target; pairs = 0; made = 0; skipped = 0; motionMs = 0f; motionSize = ""
    }

    fun summary(): String =
        "→ %.0f fps · %s · made %d · pairs %d · skipped %d · motion %.1f ms @ %s"
            .format(targetFps, if (hdr) "HDR" else "SDR", made, pairs, skipped, motionMs, motionSize)
}

/**
 * Makes in-between frames so 24 fps video plays at [targetFps] (e.g. 60). Motion is estimated
 * once per pair of real frames on the GPU; every output frame is one cheap warp. Real frames
 * pass through unchanged. Scene cuts, seeks, stream changes and frame rates already near the
 * target pass through without interpolation.
 */
@UnstableApi
internal class FrameInterpolationEffect(private val targetFps: Float) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        FrameInterpolationShaderProgram(targetFps, useHdr)
}

/** A texture with its framebuffer. */
private class Target(val texId: Int, val fboId: Int, val width: Int, val height: Int) {
    val info get() = GlTextureInfo(texId, fboId, C_LENGTH_UNSET, width, height)

    fun delete() {
        runCatching { GlUtil.deleteFbo(fboId) }
        runCatching { GlUtil.deleteTexture(texId) }
    }

    companion object {
        const val C_LENGTH_UNSET = -1

        /** [format]: GL_RGBA8 / GL_RGBA16F / GL_R16F. */
        fun create(width: Int, height: Int, internalFormat: Int, format: Int, type: Int): Target {
            val ids = IntArray(1)
            GLES20.glGenTextures(1, ids, 0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, internalFormat, width, height, 0, format, type, null)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GlUtil.checkGlError()
            return Target(ids[0], GlUtil.createFboForTexture(ids[0]), width, height)
        }

        fun rgba(width: Int, height: Int, hdr: Boolean) =
            if (hdr) create(width, height, GLES30.GL_RGBA16F, GLES20.GL_RGBA, GLES30.GL_HALF_FLOAT)
            else create(width, height, GLES30.GL_RGBA8, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE)

        fun luma(width: Int, height: Int) = create(width, height, GLES30.GL_R16F, GLES30.GL_RED, GLES30.GL_HALF_FLOAT)

        fun field(width: Int, height: Int) = create(width, height, GLES30.GL_RGBA16F, GLES20.GL_RGBA, GLES30.GL_HALF_FLOAT)
    }
}

/** Luma pyramid of one frame: level 0 is half the frame size. */
private class Pyramid(val levels: List<Target>) {
    fun delete() = levels.forEach(Target::delete)
}

@UnstableApi
internal class FrameInterpolationShaderProgram(
    private val targetFps: Float,
    private val useHdr: Boolean,
) : GlShaderProgram {
    private var inputListener: GlShaderProgram.InputListener = object : GlShaderProgram.InputListener {}
    private var outputListener: GlShaderProgram.OutputListener = object : GlShaderProgram.OutputListener {}
    private var errorListener: GlShaderProgram.ErrorListener = GlShaderProgram.ErrorListener { Log.e(TAG, "error", it) }
    private var errorExecutor: Executor = MoreExecutors.directExecutor()

    private val programs = HashMap<String, Int>()
    private var triangle = 0

    private var width = 0
    private var height = 0
    /** Output frames handed downstream and not yet released; free ones are reused. */
    private val freeOutputs = ArrayDeque<Target>()
    private val usedOutputs = ArrayList<Target>()
    /** Output frame size; differs from the video's for stretch/zoom. */
    private var outWidth = 0
    private var outHeight = 0
    private val uvScale = floatArrayOf(1f, 1f)
    private val uvOffset = floatArrayOf(0f, 0f)
    private var identity = true

    /** Two real-frame slots: the newest frame (B) is written to [slot], the other holds A. */
    private val frames = arrayOfNulls<Target>(2)
    private val pyramids = arrayOfNulls<Pyramid>(2)
    private var slot = 0
    /** False after a seek or stream change: the next frame has no partner. */
    private var hasPrevious = false
    private var previousTimeUs = Long.MIN_VALUE
    private val fields = ArrayList<Target>()
    private val fieldScratch = ArrayList<Target>()
    /** Scene-cut state ping-pong (1x1, see STATE): stateTargets[stateIndex] is the latest. */
    private val stateTargets = arrayOfNulls<Target>(2)
    private var stateIndex = 0
    private var hasState = false
    /** Stand-in "coarser field" for the coarsest level (never the texture being drawn to). */
    private var zeroField: Target? = null

    /** Whether onReadyToAcceptInputFrame was signalled and not yet answered by a frame. */
    private var readySignalled = false
    /** Real frame interval seen most recently, to spot gaps and frame rates near the target. */
    private var frameIntervalUs = 0L
    /** fields[0] holds the previous pair's motion and can seed this pair's search. */
    private var temporalValid = false

    override fun setInputListener(listener: GlShaderProgram.InputListener) {
        inputListener = listener
        readySignalled = false
        maybeSignalReady()
    }

    override fun setOutputListener(listener: GlShaderProgram.OutputListener) {
        outputListener = listener
    }

    override fun setErrorListener(executor: Executor, listener: GlShaderProgram.ErrorListener) {
        errorExecutor = executor
        errorListener = listener
    }

    override fun queueInputFrame(glObjectsProvider: GlObjectsProvider, inputTexture: GlTextureInfo, presentationTimeUs: Long) {
        readySignalled = false
        try {
            configure(inputTexture.width, inputTexture.height)
            updateViewport()
            val b = frames[slot]!!
            run(COPY, b, mapOf("uSrc" to inputTexture.texId))
            buildPyramid(b, pyramids[slot]!!)
            inputListener.onInputFrameProcessed(inputTexture)

            val other = 1 - slot
            val gapUs = presentationTimeUs - previousTimeUs
            if (hasPrevious && gapUs > 0) {
                if (frameIntervalUs == 0L || gapUs < frameIntervalUs * 3) frameIntervalUs = gapUs
                emitInBetween(frames[other]!!, b, pyramids[other]!!, pyramids[slot]!!, previousTimeUs, presentationTimeUs)
            }
            emit(b, presentationTimeUs)

            // B becomes A for the next pair.
            hasPrevious = true
            previousTimeUs = presentationTimeUs
            slot = other
        } catch (e: Exception) {
            errorExecutor.execute { errorListener.onError(VideoFrameProcessingException.from(e)) }
        }
        maybeSignalReady()
    }

    /** Interpolated frames on a steady targetFps grid strictly between the two real frames. */
    private fun emitInBetween(a: Target, b: Target, pa: Pyramid, pb: Pyramid, aUs: Long, bUs: Long) {
        val gapUs = bUs - aUs
        val outIntervalUs = (1_000_000.0 / targetFps).roundToLong()
        // No interpolation when the video is already near the target rate, or across a gap
        // (dropped frames, a stream switch) that is far longer than the usual frame interval.
        if (gapUs <= outIntervalUs * 1.25 || gapUs > frameIntervalUs * 2.5 || gapUs > 200_000) return
        // Nothing here waits for the GPU: the scene-cut decision stays on the GPU (STATE) and the
        // warp reads it. Every 240 pairs (~10 s) the GPU is drained once to time the motion step.
        val timed = FrameInterpolationStats.pairs % 240 == 0L
        if (timed) GLES20.glFinish()
        val startNs = if (timed) System.nanoTime() else 0L
        estimateMotion(pa, pb)
        updateCutState()
        if (timed) {
            GLES20.glFinish()
            val ms = (System.nanoTime() - startNs) / 1e6f
            FrameInterpolationStats.motionMs = if (FrameInterpolationStats.motionMs == 0f) ms else FrameInterpolationStats.motionMs * 0.5f + ms * 0.5f
            FrameInterpolationStats.motionSize = "${pa.levels[0].width}x${pa.levels[0].height}"
        }
        FrameInterpolationStats.pairs++
        temporalValid = true  // the MATCH shader skips last pair's vectors itself after a cut
        val vecScale = floatArrayOf(width.toFloat() / pa.levels[0].width, height.toFloat() / pa.levels[0].height)
        var k = ceil((aUs + 1).toDouble() / outIntervalUs).toLong()
        while (true) {
            val tUs = k * outIntervalUs
            if (tUs >= bUs) break
            val t = (tUs - aUs).toFloat() / gapUs
            // Frames within a few ms of a real frame would be near-duplicates; skip them.
            if (t > 0.08f && t < 0.92f) {
                val out = takeOutput() ?: run { FrameInterpolationStats.skipped++; null } ?: break
                // Tuned on real film (docs/frame-interpolation.md): each made frame comes from
                // the nearer real frame moved by whole pixels, so grain and detail match the
                // real frames and nothing pulses; the ghost guard covers wrong vectors.
                run(WARP, out, mapOf("uA" to a.texId, "uB" to b.texId, "uField" to fields[0].texId,
                    "uState" to stateTargets[stateIndex]!!.texId),
                    floats = mapOf("uT" to t, "uGuard" to 1f, "uCubic" to 0f, "uBlendK" to 100f, "uSnap" to 1f,
                        "uIdentity" to if (identity) 1f else 0f),
                    vec2s = mapOf("uVecScale" to vecScale, "uOutSize" to floatArrayOf(outWidth.toFloat(), outHeight.toFloat()),
                        "uUvScale" to uvScale, "uUvOffset" to uvOffset))
                usedOutputs += out
                FrameInterpolationStats.made++
                outputListener.onOutputFrameAvailable(out.info, tUs)
            }
            k++
        }
    }

    private fun emit(frame: Target, timeUs: Long) {
        val out = takeOutput() ?: run {
            // Should not happen: input is only accepted with room for a full pair.
            Log.w(TAG, "no free output for a real frame at $timeUs")
            return
        }
        if (identity) {
            run(COPY, out, mapOf("uSrc" to frame.texId))
        } else {
            run(PLACE, out, mapOf("uSrc" to frame.texId),
                vec2s = mapOf("uOutSize" to floatArrayOf(outWidth.toFloat(), outHeight.toFloat()),
                    "uUvScale" to uvScale, "uUvOffset" to uvOffset))
        }
        usedOutputs += out
        outputListener.onOutputFrameAvailable(out.info, timeUs)
    }

    private fun takeOutput(): Target? = freeOutputs.removeFirstOrNull()

    /** Outputs one pair can need: the in-between frames plus the real one. */
    private fun outputsPerInput(): Int = ceil(targetFps / 20f).toInt() + 1

    private fun maybeSignalReady() {
        if (readySignalled) return
        if (width == 0 || freeOutputs.size >= outputsPerInput()) {
            readySignalled = true
            inputListener.onReadyToAcceptInputFrame()
        }
    }

    override fun releaseOutputFrame(outputTexture: GlTextureInfo) {
        val index = usedOutputs.indexOfFirst { it.texId == outputTexture.texId }
        if (index < 0) return
        val released = usedOutputs.removeAt(index)
        if (released.width == outWidth && released.height == outHeight) freeOutputs += released else released.delete()
        maybeSignalReady()
    }

    override fun signalEndOfCurrentInputStream() {
        // Never interpolate across streams.
        forgetPrevious()
        outputListener.onCurrentOutputStreamEnded()
    }

    override fun flush() {
        forgetPrevious()
        usedOutputs.forEach { if (it.width == outWidth && it.height == outHeight) freeOutputs += it else it.delete() }
        usedOutputs.clear()
        readySignalled = false
        inputListener.onFlush()
        maybeSignalReady()
    }

    private fun forgetPrevious() {
        temporalValid = false
        hasPrevious = false
        previousTimeUs = Long.MIN_VALUE
        frameIntervalUs = 0L
        hasState = false
    }

    override fun release() {
        FrameInterpolationStats.active = false
        (freeOutputs + usedOutputs).forEach(Target::delete)
        freeOutputs.clear(); usedOutputs.clear()
        (frames.filterNotNull() + stateTargets.filterNotNull() + listOfNotNull(zeroField)).forEach(Target::delete)
        frames.fill(null); stateTargets.fill(null); zeroField = null
        pyramids.filterNotNull().forEach(Pyramid::delete)
        pyramids.fill(null)
        forgetPrevious()
        (fields + fieldScratch).forEach(Target::delete)
        fields.clear(); fieldScratch.clear()
        programs.values.forEach(GLES20::glDeleteProgram)
        programs.clear()
        if (triangle != 0) GLES20.glDeleteBuffers(1, intArrayOf(triangle), 0)
        triangle = 0
    }

    /**
     * Applies the player's zoom mode: output size and the output->source uv mapping. When the
     * size changes, outputs of the old size are freed as they come back.
     */
    private fun updateViewport() {
        val mode = InterpolationViewport.mode
        val viewAspect = InterpolationViewport.aspect
        val videoAspect = width.toFloat() / height
        var w = width
        var h = height
        uvScale[0] = 1f; uvScale[1] = 1f; uvOffset[0] = 0f; uvOffset[1] = 0f
        if (mode != 0 && viewAspect > 0f && kotlin.math.abs(viewAspect / videoAspect - 1f) > 0.01f) {
            // Output in the player's shape at the video's width (even height for encoders).
            h = ((width / viewAspect).toInt() / 2 * 2).coerceIn(16, 8192)
            if (mode == 2) {
                if (viewAspect > videoAspect) {
                    val keep = videoAspect / viewAspect   // fraction of the height shown
                    uvScale[1] = keep; uvOffset[1] = (1f - keep) / 2f
                } else {
                    val keep = viewAspect / videoAspect   // fraction of the width shown
                    uvScale[0] = keep; uvOffset[0] = (1f - keep) / 2f
                }
            }
        }
        identity = w == width && h == height && uvScale[0] == 1f && uvScale[1] == 1f
        if (w == outWidth && h == outHeight) return
        freeOutputs.forEach(Target::delete)
        freeOutputs.clear()
        outWidth = w; outHeight = h
        // Outputs still downstream keep their old size and are deleted when released.
        repeat(outputsPerInput() + 1) { freeOutputs += Target.rgba(w, h, useHdr) }
        Log.d(TAG, "output ${w}x$h (mode $mode, player aspect $viewAspect)")
    }

    // ---- setup ----

    private fun configure(w: Int, h: Int) {
        if (w == width && h == height && frames[0] != null) return
        release()
        width = w; height = h
        outWidth = 0; outHeight = 0
        updateViewport()
        for (i in 0..1) { frames[i] = Target.rgba(w, h, useHdr); pyramids[i] = newPyramid() }
        slot = 0
        val levels = pyramids[0]!!.levels
        for (level in levels) {
            val fw = (level.width + BLOCK - 1) / BLOCK
            val fh = (level.height + BLOCK - 1) / BLOCK
            fields += Target.field(fw, fh)
            fieldScratch += Target.field(fw, fh)
        }
        for (i in 0..1) stateTargets[i] = Target.field(1, 1)
        hasState = false
        zeroField = Target.field(1, 1).also {
            GlUtil.focusFramebufferUsingCurrentContext(it.fboId, 1, 1)
            GlUtil.clearFocusedBuffers()
        }
        FrameInterpolationStats.reset(targetFps)
        FrameInterpolationStats.hdr = useHdr
        Log.d(TAG, "configured ${w}x$h hdr=$useHdr target=${targetFps}fps levels=${levels.size}")
    }

    private fun newPyramid(): Pyramid {
        val levels = ArrayList<Target>()
        // Motion is estimated at half size, or quarter size above 1080p (4K costs the same as 1080p).
        val divisor = if (width > 2048) 4 else 2
        var w = (width + divisor - 1) / divisor
        var h = (height + divisor - 1) / divisor
        repeat(LEVELS) {
            levels += Target.luma(w, h)
            w = (w + 1) / 2; h = (h + 1) / 2
        }
        return Pyramid(levels)
    }

    private fun buildPyramid(frame: Target, pyramid: Pyramid) {
        val l0 = pyramid.levels[0]
        run(LUMA, l0, mapOf("uSrc" to frame.texId), vec2s = mapOf("uDstSize" to floatArrayOf(l0.width.toFloat(), l0.height.toFloat())))
        for (i in 1 until pyramid.levels.size) run(DOWN, pyramid.levels[i], mapOf("uSrc" to pyramid.levels[i - 1].texId))
    }

    /** Coarse-to-fine matching; the finest field ends up in fields[0]. */
    private fun estimateMotion(pa: Pyramid, pb: Pyramid) {
        val a = pa.levels
        val b = pb.levels
        var prev: Target? = null
        for (l in a.indices.reversed()) {
            val raw = fieldScratch[l]
            val finest = l == 0
            val useTemporal = finest && temporalValid
            val textures = mutableMapOf(
                "uA" to a[l].texId, "uB" to b[l].texId, "uPrev" to (prev ?: zeroField!!).texId,
                // fields[0] is still the previous pair's result here (MEDIAN overwrites it below).
                "uTemporal" to (if (useTemporal) fields[0] else zeroField!!).texId,
                // Last pair's cut state: after a cut its vectors are not offered.
                "uState" to (if (hasState) stateTargets[stateIndex]!! else zeroField!!).texId,
            )
            run(MATCH, raw, textures,
                floats = mapOf(
                    "uHasPrev" to if (prev != null) 1f else 0f, "uSearch" to SEARCH, "uLambda" to LAMBDA,
                    "uSubpel" to if (finest) 1f else 0f, "uHasTemporal" to if (useTemporal) 1f else 0f,
                ),
                vec2s = mapOf("uPrevScale" to if (prev != null) floatArrayOf(prev.width.toFloat() / raw.width, prev.height.toFloat() / raw.height) else floatArrayOf(1f, 1f)))
            run(MEDIAN, fields[l], mapOf("uSrc" to raw.texId))
            prev = fields[l]
        }
    }

    /** Runs STATE: this pair's cut decision and the running average, written for the warp. */
    private fun updateCutState() {
        val prev = if (hasState) stateTargets[stateIndex] else null
        val next = 1 - stateIndex
        run(STATE, stateTargets[next]!!, mapOf("uField" to fields[0].texId, "uPrevState" to (prev ?: zeroField!!).texId),
            floats = mapOf("uHasPrevState" to if (prev != null) 1f else 0f, "uCutCost" to CUT_COST,
                "uJumpFactor" to JUMP_FACTOR, "uJumpMin" to JUMP_MIN_COST))
        stateIndex = next
        hasState = true
    }

    // ---- drawing ----

    private fun program(source: String): Int = programs.getOrPut(source) {
        fun compile(type: Int, src: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, src)
            GLES20.glCompileShader(shader)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) throw GlUtil.GlException("shader: " + GLES20.glGetShaderInfoLog(shader))
            return shader
        }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, compile(GLES20.GL_VERTEX_SHADER, FrameInterpolationShaders.VERTEX))
        GLES20.glAttachShader(p, compile(GLES20.GL_FRAGMENT_SHADER, source))
        GLES20.glBindAttribLocation(p, 0, "aPos")
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) throw GlUtil.GlException("link: " + GLES20.glGetProgramInfoLog(p))
        p
    }

    private fun run(
        source: String,
        dst: Target,
        textures: Map<String, Int>,
        floats: Map<String, Float> = emptyMap(),
        vec2s: Map<String, FloatArray> = emptyMap(),
    ) {
        val p = program(source)
        GLES20.glUseProgram(p)
        GlUtil.focusFramebufferUsingCurrentContext(dst.fboId, dst.width, dst.height)
        var unit = 0
        for ((name, tex) in textures) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(p, name), unit)
            unit++
        }
        for ((name, v) in floats) GLES20.glUniform1f(GLES20.glGetUniformLocation(p, name), v)
        for ((name, v) in vec2s) GLES20.glUniform2f(GLES20.glGetUniformLocation(p, name), v[0], v[1])
        if (triangle == 0) {
            val ids = IntArray(1)
            GLES20.glGenBuffers(1, ids, 0)
            triangle = ids[0]
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, triangle)
            val verts = floatArrayOf(-1f, -1f, 3f, -1f, -1f, 3f)
            val buf = ByteBuffer.allocateDirect(verts.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().put(verts)
            buf.position(0)
            GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, verts.size * 4, buf, GLES20.GL_STATIC_DRAW)
        }
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, triangle)
        GLES20.glEnableVertexAttribArray(0)
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 3)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
        GlUtil.checkGlError()
    }

    private companion object {
        const val BLOCK = FrameInterpolationShaders.BLOCK
        const val LEVELS = 5
        const val SEARCH = 4f
        const val LAMBDA = 0.002f
        /** Mean matching cost above which a pair is treated as a scene cut (tuned offline). */
        const val CUT_COST = 0.06f
        const val JUMP_FACTOR = 3f
        const val JUMP_MIN_COST = 0.02f
        val COPY = FrameInterpolationShaders.COPY
        val PLACE = FrameInterpolationShaders.PLACE
        val LUMA = FrameInterpolationShaders.LUMA
        val DOWN = FrameInterpolationShaders.DOWN
        val MATCH = FrameInterpolationShaders.MATCH
        val MEDIAN = FrameInterpolationShaders.MEDIAN
        val STATE = FrameInterpolationShaders.STATE
        val WARP = FrameInterpolationShaders.WARP
    }
}

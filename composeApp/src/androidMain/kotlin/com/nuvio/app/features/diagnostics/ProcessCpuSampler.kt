package com.nuvio.app.features.diagnostics

import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import java.io.File

/**
 * CPU use of this process and its busiest threads since the previous [sample] call, read from
 * /proc. Threads are named (e.g. "RenderThread", "c2.qti.hevc", "CCodec"), which shows what is
 * keeping the CPU busy.
 */
internal class ProcessCpuSampler {
    data class ThreadUse(val name: String, val percent: Float)

    /** [percent] is of one core, so it can exceed 100 on a multi-core phone. */
    data class Sample(val percent: Float, val cores: Int, val topThreads: List<ThreadUse>)

    private val ticksPerSecond = runCatching { Os.sysconf(OsConstants._SC_CLK_TCK) }.getOrDefault(100L).coerceAtLeast(1L)
    private val cores = Runtime.getRuntime().availableProcessors()
    private var lastUptimeMs = 0L
    private var lastProcessTicks = 0L
    private var lastThreadTicks = HashMap<String, Long>()

    @Synchronized
    fun sample(topCount: Int = 5): Sample? {
        val now = SystemClock.uptimeMillis()
        val processTicks = readTicks(File("/proc/self/stat")) ?: return null
        val threadTicks = HashMap<String, Long>()
        val threadNames = HashMap<String, String>()
        File("/proc/self/task").listFiles()?.forEach { task ->
            val ticks = readTicks(File(task, "stat")) ?: return@forEach
            threadTicks[task.name] = ticks
            threadNames[task.name] = runCatching { File(task, "comm").readText().trim() }.getOrDefault(task.name)
        }
        val previousUptime = lastUptimeMs
        val previousProcess = lastProcessTicks
        val previousThreads = lastThreadTicks
        lastUptimeMs = now
        lastProcessTicks = processTicks
        lastThreadTicks = threadTicks
        if (previousUptime == 0L) return null
        val elapsedTicks = (now - previousUptime) * ticksPerSecond / 1000f
        if (elapsedTicks <= 0f) return null
        val top = threadTicks.mapNotNull { (tid, ticks) ->
            val before = previousThreads[tid] ?: return@mapNotNull null
            val percent = (ticks - before) * 100f / elapsedTicks
            if (percent >= 1f) ThreadUse(threadNames[tid].orEmpty(), percent) else null
        }
            // Thread pools share a name; add them up so "DefaultDispatch ×8" counts as one.
            .groupBy { it.name }
            .map { (name, uses) -> ThreadUse(if (uses.size > 1) "$name ×${uses.size}" else name, uses.sumOf { it.percent.toDouble() }.toFloat()) }
            .sortedByDescending { it.percent }
            .take(topCount)
        return Sample((processTicks - previousProcess) * 100f / elapsedTicks, cores, top)
    }

    /** utime + stime from a /proc stat file. The name field can hold spaces, so parse after ')'. */
    private fun readTicks(file: File): Long? = runCatching {
        val text = file.readText()
        val fields = text.substring(text.lastIndexOf(')') + 2).split(' ')
        fields[11].toLong() + fields[12].toLong()
    }.getOrNull()

    companion object {
        fun format(sample: Sample): String = buildString {
            append("%.0f%% (of %d cores ×100%%)".format(sample.percent, sample.cores))
            if (sample.topThreads.isNotEmpty()) {
                append(" · ")
                append(sample.topThreads.joinToString(", ") { "%s %.0f%%".format(it.name, it.percent) })
            }
        }
    }
}

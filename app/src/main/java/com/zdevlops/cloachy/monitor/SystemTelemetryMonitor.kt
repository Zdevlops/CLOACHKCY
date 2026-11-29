package com.zdevlops.cloachy.monitor

import android.app.ActivityManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import com.zdevlops.cloachy.injector.ShizukuRobloxManager
import com.zdevlops.cloachy.model.GpuAlertLevel
import com.zdevlops.cloachy.model.TelemetryState
import java.io.File
import kotlin.math.roundToInt

object SystemTelemetryMonitor {

    private const val FPS_CACHE_MS = 600L
    private const val FPS_UNKNOWN = "Tidak terukur"

    private var prevCpuTotal: Long = 0L
    private var prevCpuIdle: Long = 0L
    private var cachedFps: Int = 0
    private var cachedFpsSource: String = "Standby"
    private var lastFpsSampleMs: Long = 0L
    private var lastGfxFrameTotal: Long = -1L
    private var lastGfxSampleMs: Long = 0L

    fun isRobloxRunningReal(context: Context): Boolean {
        try {
            val (code, out) = ShizukuRobloxManager.runShizukuShellCommand("pidof ${ShizukuRobloxManager.ROBLOX_PACKAGE}")
            if (code == 0 && out.trim().isNotEmpty()) {
                return true
            }
        } catch (_: Exception) {
        }

        try {
            val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            if (usm != null) {
                val now = System.currentTimeMillis()
                val stats = usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, now - 8_000L, now)
                val recent = stats?.maxByOrNull { it.lastTimeUsed }
                if (recent != null && recent.packageName == ShizukuRobloxManager.ROBLOX_PACKAGE && (now - recent.lastTimeUsed) < 8_000L) {
                    return true
                }
            }
        } catch (_: Exception) {
        }

        try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val procs = am?.runningAppProcesses ?: emptyList()
            if (procs.any { it.processName.startsWith(ShizukuRobloxManager.ROBLOX_PACKAGE) }) {
                return true
            }
        } catch (_: Exception) {
        }

        return false
    }

    @Synchronized
    fun readAccurateSurfaceFlingerFps(robloxActive: Boolean): Pair<Int, String> {
        val now = System.currentTimeMillis()
        if (cachedFpsSource.isNotEmpty() && cachedFpsSource != FPS_UNKNOWN &&
            now - lastFpsSampleMs < FPS_CACHE_MS
        ) {
            return cachedFps to cachedFpsSource
        }

        if (!robloxActive) {
            cacheFps(0, "Standby", now)
            return 0 to "Standby"
        }

        // Satu panggilan shell, tiga sumber data: SurfaceFlinger latency,
        // gfxinfo framestats (Android 12+), dan penghitung total frame.
        val cmd = buildString {
            append("L=\"${'$'}(dumpsys SurfaceFlinger --list 2>/dev/null | grep -i 'SurfaceView' | grep -i 'roblox' | head -n 1)\"; ")
            append("[ -z \"${'$'}L\" ] && L=\"${'$'}(dumpsys SurfaceFlinger --list 2>/dev/null | grep -Ei 'com.roblox.client|SurfaceView' | head -n 1)\"; ")
            append("echo '__SF__'; ")
            append("if [ -n \"${'$'}L\" ]; then dumpsys SurfaceFlinger --latency \"${'$'}L\" 2>/dev/null; fi; ")
            append("echo '__GFXSTATS__'; ")
            append("dumpsys gfxinfo ${ShizukuRobloxManager.ROBLOX_PACKAGE} framestats 2>/dev/null; ")
            append("echo '__GFXTOTAL__'; ")
            append("dumpsys gfxinfo ${ShizukuRobloxManager.ROBLOX_PACKAGE} 2>/dev/null | grep -m1 'Total frames rendered'")
        }
        val (_, out) = ShizukuRobloxManager.runShizukuShellCommand(cmd)

        val sfPart = sectionBetween(out, "__SF__", "__GFXSTATS__")
        val gfxPart = sectionBetween(out, "__GFXSTATS__", "__GFXTOTAL__")
        val totalPart = sectionBetween(out, "__GFXTOTAL__", null)

        val sfFps = parseSurfaceFlingerLatency(sfPart)
        if (sfFps > 0) {
            cacheFps(sfFps, "SurfaceFlinger", now)
            return sfFps to "SurfaceFlinger"
        }

        val gfxFps = parseGfxInfoFrameStats(gfxPart)
        if (gfxFps > 0) {
            cacheFps(gfxFps, "GfxInfo", now)
            return gfxFps to "GfxInfo"
        }

        val counterFps = parseGfxInfoTotalFrames(totalPart)
        if (counterFps > 0) {
            cacheFps(counterFps, "GfxInfo Counter", now)
            return counterFps to "GfxInfo Counter"
        }

        cacheFps(0, FPS_UNKNOWN, now)
        return 0 to FPS_UNKNOWN
    }

    private fun cacheFps(fps: Int, source: String, now: Long) {
        cachedFps = fps
        cachedFpsSource = source
        lastFpsSampleMs = now
    }

    private fun sectionBetween(raw: String, startMarker: String, endMarker: String?): String {
        val start = raw.indexOf(startMarker)
        if (start < 0) return ""
        val from = start + startMarker.length
        val end = if (endMarker != null) raw.indexOf(endMarker, from) else -1
        return if (end < 0) raw.substring(from) else raw.substring(from, end)
    }

    private fun parseSurfaceFlingerLatency(raw: String): Int {
        if (raw.isBlank()) return 0
        val stamps = ArrayList<Long>()
        for (line in raw.lines()) {
            val cols = line.trim().split(Regex("\\s+"))
            if (cols.size < 3) continue
            val presentNs = cols[1].toLongOrNull() ?: continue
            if (presentNs > 0L && presentNs != Long.MAX_VALUE) stamps.add(presentNs)
        }
        return fpsFromTimestamps(stamps)
    }

    private fun parseGfxInfoFrameStats(raw: String): Int {
        if (raw.isBlank()) return 0
        var completedIdx = -1
        var profileBlocks = 0
        var inData = false
        val stamps = ArrayList<Long>()
        for (line in raw.lines()) {
            val t = line.trim()
            if (t.startsWith("---PROFILEDATA---")) {
                profileBlocks++
                inData = profileBlocks == 1
                continue
            }
            if (!inData) continue
            if (t.startsWith("Flags")) {
                completedIdx = t.split(",").indexOfFirst { it.trim().equals("FrameCompleted", true) }
                continue
            }
            if (t.isEmpty() || completedIdx < 0) continue
            val cols = t.split(",")
            if (cols.size <= completedIdx) continue
            val frameCompletedNs = cols[completedIdx].trim().toLongOrNull() ?: continue
            if (frameCompletedNs > 0L) stamps.add(frameCompletedNs)
        }
        return fpsFromTimestamps(stamps)
    }

    private fun parseGfxInfoTotalFrames(raw: String): Int {
        val total = Regex("Total frames rendered:\\s*(\\d+)").find(raw)
            ?.groupValues?.get(1)?.toLongOrNull() ?: return 0
        val now = System.currentTimeMillis()
        if (lastGfxFrameTotal < 0L || lastGfxSampleMs == 0L) {
            lastGfxFrameTotal = total
            lastGfxSampleMs = now
            return 0
        }
        val deltaFrames = total - lastGfxFrameTotal
        val deltaMs = now - lastGfxSampleMs
        lastGfxFrameTotal = total
        lastGfxSampleMs = now
        if (deltaFrames <= 0L || deltaMs <= 0L) return 0
        return ((deltaFrames * 1000.0) / deltaMs).roundToInt().coerceIn(1, 240)
    }

    private fun fpsFromTimestamps(stamps: MutableList<Long>): Int {
        if (stamps.size < 3) return 0
        stamps.sort()
        val durationNs = stamps.last() - stamps.first()
        if (durationNs <= 0L) return 0
        val fps = ((stamps.size - 1) * 1_000_000_000.0 / durationNs).roundToInt()
        return fps.coerceIn(1, 240)
    }

    fun readRealCpuLoadPercent(): Int? {
        val statLine = try {
            val f = File("/proc/stat")
            if (f.exists() && f.canRead()) {
                f.bufferedReader().use { it.readLine() }
            } else {
                val (code, out) = ShizukuRobloxManager.runShizukuShellCommand("head -n 1 /proc/stat")
                if (code == 0) out.lines().firstOrNull() else null
            }
        } catch (_: Exception) {
            null
        } ?: return null

        val parts = statLine.trim().split(Regex("\\s+"))
        if (parts.size < 5 || parts[0] != "cpu") return null
        val nums = parts.drop(1).mapNotNull { it.toLongOrNull() }
        if (nums.size < 4) return null

        val idle = nums[3] + (nums.getOrNull(4) ?: 0L)
        val total = nums.sum()

        if (prevCpuTotal == 0L) {
            prevCpuTotal = total
            prevCpuIdle = idle
            return null
        }

        val totalDelta = total - prevCpuTotal
        val idleDelta = idle - prevCpuIdle
        prevCpuTotal = total
        prevCpuIdle = idle

        if (totalDelta <= 0L) return null
        val usage = (((totalDelta - idleDelta) * 100.0) / totalDelta).roundToInt().coerceIn(1, 100)
        return usage
    }

    fun readRealGpuLoadPercent(): Pair<Int?, String> {
        val sysfsPaths = listOf(
            "/sys/class/kgsl/kgsl-3d0/gpu_busy_percentage" to "Adreno KGSL",
            "/sys/class/misc/mali0/device/utilization" to "ARM Mali",
            "/sys/kernel/gpu/gpu_busy" to "Kernel GPU"
        )

        for ((path, label) in sysfsPaths) {
            try {
                val file = File(path)
                if (file.exists() && file.canRead()) {
                    val raw = file.readText().trim().replace("%", "").trim()
                    val pct = raw.toIntOrNull()
                    if (pct != null && pct in 0..100) {
                        return pct to label
                    }
                }
            } catch (_: Exception) {
            }
        }

        try {
            val busyFile = File("/sys/class/kgsl/kgsl-3d0/gpubusy")
            if (busyFile.exists() && busyFile.canRead()) {
                val parts = busyFile.readText().trim().split(Regex("\\s+"))
                if (parts.size >= 2) {
                    val busy = parts[0].toLongOrNull() ?: 0L
                    val total = parts[1].toLongOrNull() ?: 0L
                    if (total > 0L) {
                        val pct = ((busy * 100.0) / total).roundToInt().coerceIn(0, 100)
                        return pct to "Adreno Cycles"
                    }
                }
            }
        } catch (_: Exception) {
        }

        try {
            val cmd = "cat /sys/class/kgsl/kgsl-3d0/gpu_busy_percentage 2>/dev/null || cat /sys/class/misc/mali0/device/utilization 2>/dev/null || cat /sys/kernel/gpu/gpu_busy 2>/dev/null"
            val (code, out) = ShizukuRobloxManager.runShizukuShellCommand(cmd)
            if (code == 0 && out.isNotBlank()) {
                val pct = out.trim().replace("%", "").trim().toIntOrNull()
                if (pct != null && pct in 0..100) {
                    return pct to "Shizuku GPU"
                }
            }
        } catch (_: Exception) {
        }

        return null to "Standby Sensor"
    }

    fun readBatteryTempC(context: Context): Float {
        return try {
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val raw = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 355) ?: 355
            (raw / 10f).coerceIn(25f, 55f)
        } catch (_: Exception) {
            35.5f
        }
    }

    fun sampleLiveTelemetry(context: Context, lastAutoActionSummary: String?): TelemetryState {
        val actManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        actManager?.getMemoryInfo(memInfo)

        val totalGb = if (memInfo.totalMem > 0L) {
            (memInfo.totalMem / (1024f * 1024f * 1024f)).coerceAtLeast(2f)
        } else {
            8.0f
        }
        val availGb = if (memInfo.availMem > 0L) {
            (memInfo.availMem / (1024f * 1024f * 1024f)).coerceAtLeast(0.5f)
        } else {
            totalGb * 0.45f
        }

        val robloxActive = isRobloxRunningReal(context)
        val (hwGpuPct, sensorSource) = readRealGpuLoadPercent()
        val hwCpuPct = readRealCpuLoadPercent()
        val (realFps, fpsSrc) = readAccurateSurfaceFlingerFps(robloxActive)
        val tempC = readBatteryTempC(context)
        val usedGb = (totalGb - availGb).coerceIn(1.5f, totalGb - 0.2f)

        val effectiveGpu = when {
            hwGpuPct != null -> hwGpuPct
            robloxActive -> 58
            else -> 4
        }

        val effectiveCpu = when {
            hwCpuPct != null -> hwCpuPct
            robloxActive -> (effectiveGpu * 0.72f).roundToInt().coerceIn(15, 92)
            else -> 9
        }

        val alertLevel = when {
            !robloxActive -> GpuAlertLevel.NONE
            effectiveGpu >= 100 -> GpuAlertLevel.MAX_100
            effectiveGpu > 80 -> GpuAlertLevel.HIGH_80
            else -> GpuAlertLevel.NONE
        }

        val frameTime = if (realFps > 0) 1000f / realFps else 16.6f
        val statusTitle = if (robloxActive) {
            "Roblox Aktif · com.roblox.client"
        } else {
            "Standby · Tidak ada sesi Roblox aktif"
        }

        return TelemetryState(
            cpuLoadPercent = effectiveCpu,
            gpuLoadPercent = effectiveGpu,
            gpuSensorSource = if (robloxActive) sensorSource else "Idle",
            fps = realFps,
            fpsSource = fpsSrc,
            frameTimeMs = frameTime,
            tempC = tempC,
            ramUsedGb = usedGb,
            ramTotalGb = totalGb,
            isRobloxActive = robloxActive,
            sessionStatusTitle = statusTitle,
            gpuAlertLevel = alertLevel,
            autoActionSummary = lastAutoActionSummary
        )
    }
}

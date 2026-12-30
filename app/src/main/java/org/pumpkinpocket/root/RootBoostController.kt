package org.pumpkinpocket.root

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Optional Magisk / Root Boost controller.
 * Standard non-root phones work normally when `isRootAvailable()` is false.
 */
object RootBoostController {
    private val commonSuPaths = listOf(
        "/sbin/su",
        "/system/bin/su",
        "/system/xbin/su",
        "/data/adb/magisk/magisk",
        "/debug_ramdisk/su"
    )

    @Volatile
    private var rootAvailableCache: Boolean? = null

    fun isRootAvailable(): Boolean {
        rootAvailableCache?.let { return it }
        synchronized(this) {
            rootAvailableCache?.let { return it }
            val detected = if (commonSuPaths.any { File(it).exists() }) {
                true
            } else {
                try {
                    val proc = ProcessBuilder("which", "su").start()
                    val finished = proc.waitFor(2, TimeUnit.SECONDS)
                    if (!finished) {
                        proc.destroyForcibly()
                        false
                    } else {
                        proc.exitValue() == 0
                    }
                } catch (_: Exception) {
                    false
                }
            }
            rootAvailableCache = detected
            return detected
        }
    }

    fun resolveProcessPid(process: Process?, binaryName: String = "libpumpkin.so"): Long? {
        if (process != null) {
            try {
                val field = process.javaClass.getDeclaredField("pid")
                field.isAccessible = true
                val value = field.get(process)
                if (value is Int && value > 0) return value.toLong()
                if (value is Long && value > 0) return value
            } catch (_: Exception) {
            }
        }
        return runSu("pidof $binaryName")?.trim()?.split(Regex("\\s+"))?.firstOrNull()?.toLongOrNull()
    }

    fun applyBoost(pid: Long?, packageName: String, pinPerformanceCores: Boolean = false): List<String> {
        val applied = mutableListOf<String>()
        runSu("dumpsys deviceidle whitelist +$packageName")?.let {
            applied.add("Doze whitelist enabled")
        }
        if (pid != null && pid > 0) {
            runSu("renice -n -10 -p $pid")?.let {
                applied.add("Process priority raised (nice -10, PID $pid)")
            }
            runSu("ionice -c 2 -n 0 -p $pid")?.let {
                applied.add("Chunk I/O priority raised (ionice BE-0)")
            }
            if (pinPerformanceCores) {
                val mask = detectPerformanceCoreMask()
                if (mask != null) {
                    runSu("taskset -ap $mask $pid")?.let {
                        applied.add("Pinned to performance cores (mask 0x$mask)")
                    }
                }
            }
        }
        return applied
    }

    private fun detectPerformanceCoreMask(): String? {
        return try {
            val cpuDir = File("/sys/devices/system/cpu")
            val freqs = cpuDir.listFiles { f -> f.name.matches(Regex("cpu[0-9]+")) }
                ?.mapNotNull { dir ->
                    val id = dir.name.removePrefix("cpu").toIntOrNull() ?: return@mapNotNull null
                    val maxFreq = File(dir, "cpufreq/cpuinfo_max_freq")
                        .takeIf { it.canRead() }
                        ?.readText()
                        ?.trim()
                        ?.toLongOrNull() ?: return@mapNotNull null
                    id to maxFreq
                } ?: return null
            if (freqs.isEmpty()) return null
            val minFreq = freqs.minOf { it.second }
            val bigCores = freqs.filter { it.second > minFreq }.map { it.first }
            if (bigCores.isEmpty()) return null
            val bitmask = bigCores.fold(0) { acc, id -> acc or (1 shl id) }
            bitmask.toString(16)
        } catch (_: Exception) {
            null
        }
    }

    private fun runSu(command: String, timeoutMs: Long = 5_000L): String? {
        return try {
            val proc = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()
            val outBuf = StringBuilder()
            val reader = Thread {
                try {
                    proc.inputStream.bufferedReader().use { r ->
                        val ch = CharArray(1024)
                        while (true) {
                            val n = r.read(ch)
                            if (n <= 0) break
                            synchronized(outBuf) {
                                if (outBuf.length < 65_536) {
                                    outBuf.append(ch, 0, minOf(n, 65_536 - outBuf.length))
                                }
                            }
                        }
                    }
                } catch (_: Exception) {}
            }.apply { isDaemon = true; start() }
            val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return null
            }
            reader.join(500L)
            if (proc.exitValue() == 0) synchronized(outBuf) { outBuf.toString() } else null
        } catch (_: Exception) {
            null
        }
    }
}

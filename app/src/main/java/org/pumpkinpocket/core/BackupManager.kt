package org.pumpkinpocket.core

import android.content.Context
import android.os.Process
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

data class BackupRecord(
    val fileName: String,
    val sizeBytes: Long,
    val modifiedMs: Long
)

/**
 * Creates, lists, restores, and deletes zip backups of the Pumpkin server world & configs.
 *
 * Phase 4 (P4-703):
 * - Runs at background thread priority and yields between files so the server tick
 *   and eMMC queue stay responsive.
 * - Skips `logs/`, `crash-reports/`, `*.tmp`, `playit.log`, `backups/` and the stale
 *   `server-icon.orig.png`.
 * - Pumpkin chunk files are already compressed, so files up to [STORED_LIMIT] are written
 *   with ZipEntry.STORED (CRC32 only, zero Deflate CPU). Larger files keep streaming Deflate.
 * - Rotation keeps at most [MAX_KEEP] archives and at most [MAX_TOTAL_BYTES] total.
 */
object BackupStats {
    @Volatile var lastSummary: String = ""
}

object BackupManager {
    private const val MAX_KEEP = 3
    private const val MAX_TOTAL_BYTES = 2_600_000_000L
    private const val STORED_LIMIT = 32L * 1024L * 1024L
    private const val IO_BUF_SIZE = 1 shl 16
    private const val MAX_RESTORE_ENTRIES = 50_000
    private const val MAX_RESTORE_ENTRY_BYTES = 512L * 1024L * 1024L
    private const val MAX_RESTORE_TOTAL_BYTES = 4_000_000_000L
    private val SKIP_DIRS = listOf("backups/", "logs/", "crash-reports/")
    private val SKIP_NAMES = setOf("playit.log", "server-icon.orig.png")

    private fun backupsDir(context: Context): File =
        File(context.applicationContext.filesDir, "backups").apply { mkdirs() }

    fun listBackups(context: Context): List<BackupRecord> {
        return backupsDir(context).listFiles()
            ?.filter { it.isFile && it.name.endsWith(".zip") }
            ?.sortedByDescending { it.lastModified() }
            ?.map { BackupRecord(it.name, it.length(), it.lastModified()) }
            ?: emptyList()
    }

    /** Flushes the live world to disk first (when the server is running). */
    fun flushBeforeBackup(port: Int, secret: String, enabled: Boolean): Boolean {
        if (!enabled || secret.isBlank()) return false
        return try {
            MsmpClient.saveWorld(port, secret, flush = true)
        } catch (_: Exception) {
            false
        }
    }

    private fun shouldSkip(rel: String): Boolean {
        if (SKIP_DIRS.any { rel.startsWith(it) }) return true
        if (rel.endsWith(".tmp")) return true
        val name = rel.substringAfterLast('/')
        return SKIP_NAMES.contains(name)
    }

    fun createBackup(context: Context, serverDir: File): BackupRecord {
        val started = System.currentTimeMillis()
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        } catch (_: Throwable) {}
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(started))
        val dir = backupsDir(context)
        val outFile = File(dir, "world-$stamp.zip")
        val tmpFile = File(dir, "world-$stamp.zip.tmp")
        var storedCount = 0
        var deflatedCount = 0
        val buffer = ByteArray(IO_BUF_SIZE)
        try {
            ZipOutputStream(BufferedOutputStream(FileOutputStream(tmpFile), IO_BUF_SIZE)).use { zos ->
                val files = serverDir.walkTopDown()
                    .filter { it.isFile }
                    .map { it to it.relativeTo(serverDir).path.replace(File.separatorChar, '/') }
                    .filter { (_, rel) -> !shouldSkip(rel) }
                    .toList()
                var sinceYield = 0
                for ((file, rel) in files) {
                    val length = file.length()
                    if (length in 0..STORED_LIMIT) {
                        // Already-compressed world/chunk data: two 64 KB streaming passes (CRC32 then copy).
                        val crc = CRC32()
                        var totalSize = 0L
                        val pass1Ok = try {
                            BufferedInputStream(FileInputStream(file), IO_BUF_SIZE).use { input ->
                                while (true) {
                                    val read = input.read(buffer)
                                    if (read <= 0) break
                                    crc.update(buffer, 0, read)
                                    totalSize += read
                                }
                            }
                            true
                        } catch (_: Exception) {
                            false
                        }
                        if (!pass1Ok) continue
                        val entry = ZipEntry(rel).apply {
                            method = ZipEntry.STORED
                            size = totalSize
                            compressedSize = totalSize
                            this.crc = crc.value
                            time = file.lastModified()
                        }
                        zos.putNextEntry(entry)
                        val verifyCrc = CRC32()
                        var copied = 0L
                        BufferedInputStream(FileInputStream(file), IO_BUF_SIZE).use { input ->
                            while (copied < totalSize) {
                                val toRead = minOf(buffer.size.toLong(), totalSize - copied).toInt()
                                val read = input.read(buffer, 0, toRead)
                                if (read <= 0) break
                                verifyCrc.update(buffer, 0, read)
                                zos.write(buffer, 0, read)
                                copied += read
                            }
                        }
                        if (copied != totalSize || verifyCrc.value != crc.value) {
                            throw java.io.IOException("File changed during backup: $rel")
                        }
                        zos.closeEntry()
                        storedCount++
                    } else {
                        val entry = ZipEntry(rel).apply { time = file.lastModified() }
                        zos.putNextEntry(entry)
                        BufferedInputStream(FileInputStream(file), IO_BUF_SIZE).use { input ->
                            while (true) {
                                val read = input.read(buffer)
                                if (read <= 0) break
                                zos.write(buffer, 0, read)
                            }
                        }
                        zos.closeEntry()
                        deflatedCount++
                    }
                    sinceYield++
                    if (sinceYield >= 16) {
                        sinceYield = 0
                        try { Thread.sleep(2L) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
                    }
                }
            }
            if (!tmpFile.renameTo(outFile)) {
                tmpFile.copyTo(outFile, overwrite = true)
                tmpFile.delete()
            }
        } catch (t: Throwable) {
            runCatching { tmpFile.delete() }
            throw t
        }
        pruneOldBackups(context, MAX_KEEP)
        val record = BackupRecord(outFile.name, outFile.length(), outFile.lastModified())
        val elapsed = System.currentTimeMillis() - started
        org.pumpkinpocket.core.BackupStats.lastSummary =
            "${record.fileName}: ${record.sizeBytes / 1024} KB in ${elapsed} ms " +
                "($storedCount stored, $deflatedCount deflated)"
        return record
    }

    private fun pruneOldBackups(context: Context, maxKeep: Int) {
        val zips = backupsDir(context).listFiles()
            ?.filter { it.isFile && it.name.endsWith(".zip") }
            ?.sortedByDescending { it.lastModified() }
            ?: return
        var kept = 0
        var keptBytes = 0L
        for (zip in zips) {
            val size = zip.length()
            val fitsCount = kept < maxKeep
            val fitsBytes = keptBytes + size <= MAX_TOTAL_BYTES
            if (kept == 0 || (fitsCount && fitsBytes)) {
                kept++
                keptBytes += size
            } else {
                runCatching { zip.delete() }
            }
        }
    }

    fun restoreBackup(context: Context, serverDir: File, fileName: String): Boolean {
        val safeName = fileName.substringAfterLast('/').substringAfterLast('\\')
        val zipFile = File(backupsDir(context), safeName)
        if (!zipFile.exists()) return false
        val canonicalTarget = serverDir.canonicalFile
        val basePrefix = canonicalTarget.path + File.separator
        val buffer = ByteArray(IO_BUF_SIZE)
        var entryCount = 0
        var totalBytes = 0L
        ZipInputStream(BufferedInputStream(FileInputStream(zipFile), IO_BUF_SIZE)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                entryCount++
                if (entryCount > MAX_RESTORE_ENTRIES) {
                    throw java.io.IOException("Backup exceeds max entry limit ($MAX_RESTORE_ENTRIES)")
                }
                val outFile = File(canonicalTarget, entry.name).canonicalFile
                if (outFile.path != canonicalTarget.path && !outFile.path.startsWith(basePrefix)) {
                    zis.closeEntry()
                    entry = zis.nextEntry
                    continue
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    var entryBytes = 0L
                    BufferedOutputStream(FileOutputStream(outFile), IO_BUF_SIZE).use { fos ->
                        while (true) {
                            val n = zis.read(buffer)
                            if (n <= 0) break
                            entryBytes += n
                            totalBytes += n
                            if (entryBytes > MAX_RESTORE_ENTRY_BYTES || totalBytes > MAX_RESTORE_TOTAL_BYTES) {
                                throw java.io.IOException("Backup exceeds extracted size safety limit")
                            }
                            fos.write(buffer, 0, n)
                        }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        return true
    }

    fun deleteBackup(context: Context, fileName: String): Boolean {
        val safeName = fileName.substringAfterLast('/').substringAfterLast('\\')
        return File(backupsDir(context), safeName).delete()
    }
}

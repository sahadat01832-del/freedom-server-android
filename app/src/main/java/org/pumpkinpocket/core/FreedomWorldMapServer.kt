package org.pumpkinpocket.core

import android.util.Log
import com.github.luben.zstd.Zstd
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.Inflater

/**
 * Lightweight, disk-cached World Map tile generator for the Freedom SMP launcher.
 *
 * Reads the generated Anvil region files (`<serverDir>/world/dimensions/minecraft/overworld/region/r.<rx>.<rz>.mca`,
 * or `<serverDir>/world/region/` region files) strictly on one low-priority background thread, turns each 512x512 block
 * region into a 128x128 overview tile (4x4 blocks per pixel: RGB565 colour + signed height) and caches it at
 * `<serverDir>/data/worldmap_cache/r.<rx>.<rz>.tile`. A `.mca` file is parsed again ONLY when its
 * `lastModified`/size revision changes, so repeated map syncs cost near zero CPU on the server.
 */
class FreedomWorldMapServer(private val serverDirProvider: () -> File?) {
    class Tile(val rev: String, val size: Int, val rgb565: ByteArray, val heights: ByteArray, val deflated: Boolean = false)

    private data class Section(val y: Int, val palette: Array<String>, val data: LongArray?)

    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "freedom-worldmap").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }
    private val cacheLock = Any()
    private val mem = object : LinkedHashMap<String, Tile>(6, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Tile>?): Boolean = size > 6
    }
    private val hdMem = object : LinkedHashMap<String, Tile>(3, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Tile>?): Boolean = size > 3
    }

    private fun regionDir(): File? {
        val sd = serverDirProvider() ?: return null
        val a = File(sd, "world/dimensions/minecraft/overworld/region")
        if (a.isDirectory) return a
        val b = File(sd, "world/region")
        return if (b.isDirectory) b else null
    }

    private fun cacheDir(): File? {
        val sd = serverDirProvider() ?: return null
        return File(sd, "data/worldmap_cache").apply { mkdirs() }
    }

    private fun worldDir(): File? {
        val sd = serverDirProvider() ?: return null
        val d = File(sd, "world")
        return if (d.isDirectory) d else null
    }

    @Volatile private var cachedEpochDir: String = ""
    @Volatile private var cachedEpochVal: String = ""

    /**
     * Stable epoch identifier for the currently active world.
     * Persists across server restarts and `worldmap_cache` clears; automatically changes
     * when `world/` is wiped/reset (or falls back to `level.dat` fingerprint if read-only).
     */
    fun worldEpoch(): String {
        val wd = worldDir() ?: return ""
        val wdPath = wd.absolutePath
        val epochFile = File(wd, ".freedom_world_epoch")
        if (epochFile.isFile) {
            val raw = try { epochFile.readText(Charsets.US_ASCII).trim() } catch (_: Throwable) { "" }
            if (raw.length == 16 && raw.all { it in '0'..'9' || it in 'a'..'f' }) {
                cachedEpochDir = wdPath
                cachedEpochVal = raw
                return raw
            }
        }
        if (cachedEpochDir == wdPath && cachedEpochVal.isNotEmpty() && !epochFile.exists()) {
            // World folder may have been reset while running; regenerate epoch below.
        }
        val seedMaterial = buildString {
            append(UUID.randomUUID().toString())
            append(':')
            append(System.nanoTime())
        }
        val generated = sha1Hex16(seedMaterial.toByteArray(Charsets.UTF_8))
        val persisted = try {
            val tmp = File(wd, ".freedom_world_epoch.tmp")
            tmp.writeText(generated, Charsets.US_ASCII)
            if (!tmp.renameTo(epochFile)) {
                epochFile.writeText(generated, Charsets.US_ASCII)
                tmp.delete()
            }
            generated
        } catch (_: Throwable) {
            // Fallback when world dir is read-only: hash stable level.dat / directory metadata.
            val levelDat = File(wd, "level.dat")
            val fallbackSrc = if (levelDat.isFile && levelDat.length() in 1L..262144L) {
                try { levelDat.readBytes() } catch (_: Throwable) { wdPath.toByteArray(Charsets.UTF_8) }
            } else {
                wdPath.toByteArray(Charsets.UTF_8)
            }
            sha1Hex16(fallbackSrc)
        }
        cachedEpochDir = wdPath
        cachedEpochVal = persisted
        return persisted
    }

    private fun sha1Hex16(bytes: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-1")
        md.update(bytes)
        return md.digest().joinToString("") { "%02x".format(it) }.substring(0, 16)
    }

    /** All generated regions (`.pump` preferred, `.mca` fallback), closest to spawn first. */
    fun index(): JSONArray {
        val arr = JSONArray()
        val dir = regionDir() ?: return arr
        val files = dir.listFiles { f ->
            f.isFile && (f.name.endsWith(".pump") || f.name.endsWith(".mca"))
        } ?: return arr
        val entries = ArrayList<Triple<Int, Int, File>>(files.size)
        val seen = HashSet<String>(files.size)
        // Prefer .pump over .mca when both exist for the same region coords.
        files.sortWith(compareBy({ if (it.name.endsWith(".pump")) 0 else 1 }, { it.name }))
        for (f in files) {
            val stem = f.name.removeSuffix(".pump").removeSuffix(".mca")
            val parts = stem.split('.')
            if (parts.size != 3 || parts[0] != "r") continue
            val rx = parts[1].toIntOrNull() ?: continue
            val rz = parts[2].toIntOrNull() ?: continue
            val key = "$rx:$rz"
            if (!seen.add(key)) continue
            entries.add(Triple(rx, rz, f))
        }
        entries.sortBy { (rx, rz, _) -> rx.toLong() * rx + rz.toLong() * rz }
        for ((rx, rz, f) in entries) {
            arr.put(JSONObject().put("rx", rx).put("rz", rz).put("rev", revOf(f)))
        }
        return arr
    }

    private fun revOf(f: File): String {
        val md = MessageDigest.getInstance("SHA-1")
        md.update("${f.lastModified()}:${f.length()}".toByteArray())
        return md.digest().joinToString("") { "%02x".format(it) }.substring(0, 16)
    }

    /** Legacy 128x128 overview tile (4x4 blocks/px). */
    fun region(rx: Int, rz: Int): Tile? = regionLod(rx, rz, 4, 0, 0)

    /**
     * Hybrid LOD region tile server:
     * - lod=4 -> 128x128 legacy raw (4x4 blocks/px)
     * - lod=2 -> 256x256 deflated overview (2x2 blocks/px)
     * - lod=1 -> 256x256 deflated 1:1 quadrant (qx, qz in 0..1) from cached 512x512 master tile
     */
    fun regionLod(rx: Int, rz: Int, lod: Int, qx: Int, qz: Int): Tile? {
        val dir = regionDir() ?: return null
        val pumpFile = File(dir, "r.$rx.$rz.pump")
        val file = if (pumpFile.isFile) pumpFile else File(dir, "r.$rx.$rz.mca")
        if (!file.isFile) return null
        val rev = revOf(file)
        if (lod >= 4) {
            val key = "$rx:$rz:4"
            synchronized(cacheLock) { mem[key]?.let { if (it.rev == rev) return it } }
            val hd = getOrBuildHd512(file, rx, rz, rev) ?: return null
            val out = downsample(hd, 128, rev, deflateOut = false)
            synchronized(cacheLock) { mem[key] = out }
            return out
        }
        if (lod == 2) {
            val key = "$rx:$rz:2"
            synchronized(cacheLock) { mem[key]?.let { if (it.rev == rev) return it } }
            val hd = getOrBuildHd512(file, rx, rz, rev) ?: return null
            val out = downsample(hd, 256, rev, deflateOut = true)
            synchronized(cacheLock) { mem[key] = out }
            return out
        }
        val sqx = qx.coerceIn(0, 1)
        val sqz = qz.coerceIn(0, 1)
        val hd = getOrBuildHd512(file, rx, rz, rev) ?: return null
        return sliceQuadrant256(hd, sqx, sqz, rev)
    }

    private fun getOrBuildHd512(file: File, rx: Int, rz: Int, rev: String): Tile? {
        val key = "$rx:$rz:hd"
        synchronized(cacheLock) { hdMem[key]?.let { if (it.rev == rev) return it } }
        val tileFile = cacheDir()?.let { File(it, "r.$rx.$rz.hd512") }
        if (tileFile != null && tileFile.isFile) {
            val cached = readHdTile(tileFile, rx, rz)
            if (cached != null && cached.rev == rev) {
                synchronized(cacheLock) { hdMem[key] = cached }
                return cached
            }
        }
        return try {
            val tile = io.submit(Callable {
                if (file.name.endsWith(".pump")) buildTile512Pump(file, rev) else buildTile512(file, rev)
            }).get(25, TimeUnit.SECONDS)
            if (tile != null) {
                synchronized(cacheLock) { hdMem[key] = tile }
                if (tileFile != null) writeHdTile(tileFile, rx, rz, tile)
            }
            tile
        } catch (t: Throwable) {
            Log.w(TAG, "region hd512 $rx,$rz failed: ${t.message}")
            null
        }
    }

    private fun buildTile512(file: File, rev: String): Tile? {
        if (file.length() > 96L * 1024L * 1024L) return null
        val data = file.readBytes()
        val hdSize = 512
        val argb = IntArray(hdSize * hdSize)
        val hmap = IntArray(hdSize * hdSize) { -1 }
        val isWater = BooleanArray(hdSize * hdSize)
        for (cz in 0 until 32) {
            for (cx in 0 until 32) {
                val idx = cx + cz * 32
                val off = idx * 4
                if (off + 4 > data.size) continue
                val loc = be32(data, off)
                val sector = loc ushr 8
                val count = loc and 0xFF
                if (sector <= 0 || count <= 0) continue
                val start = sector * 4096
                if (start + 5 > data.size) continue
                val len = be32(data, start)
                if (len <= 1 || start + 4 + len > data.size) continue
                val comp = data[start + 4].toInt() and 0xFF
                val nbt = try {
                    when (comp) {
                        1 -> gunzip(data, start + 5, len - 1)
                        2 -> inflate(data, start + 5, len - 1)
                        3 -> data.copyOfRange(start + 5, start + 4 + len)
                        else -> continue
                    }
                } catch (_: Throwable) { null } ?: continue
                val sections = try { sectionsOf(nbt) } catch (_: Throwable) { null } ?: continue
                surfaceOf512(sections, cx, cz, argb, hmap, isWater)
            }
        }
        return finalizeTile512(rev, argb, hmap, isWater)
    }

    private fun finalizeTile512(rev: String, argb: IntArray, hmap: IntArray, isWater: BooleanArray): Tile {
        val hdSize = 512
        val pix = ByteArray(hdSize * hdSize * 2)
        val hgt = ByteArray(hdSize * hdSize)
        for (i in 0 until hdSize * hdSize) {
            if (hmap[i] < 0) {
                pix[i * 2] = 0
                pix[i * 2 + 1] = 0
                hgt[i] = HEIGHT_EMPTY_SENTINEL
                continue
            }
            var c = argb[i]
            if (isWater[i]) {
                val w = i % hdSize
                val h = i / hdSize
                var landNear = false
                if (w > 0 && !isWater[i - 1] && hmap[i - 1] >= 0) landNear = true
                else if (w + 1 < hdSize && !isWater[i + 1] && hmap[i + 1] >= 0) landNear = true
                else if (h > 0 && !isWater[i - hdSize] && hmap[i - hdSize] >= 0) landNear = true
                else if (h + 1 < hdSize && !isWater[i + hdSize] && hmap[i + hdSize] >= 0) landNear = true
                c = if (landNear) 0x359CB5 else 0x2656A8
            }
            val r = (c ushr 16) and 0xFF
            val g = (c ushr 8) and 0xFF
            val b = c and 0xFF
            val rgb565 = ((r shr 3) shl 11) or ((g shr 2) shl 5) or (b shr 3)
            pix[i * 2] = (rgb565 and 0xFF).toByte()
            pix[i * 2 + 1] = ((rgb565 ushr 8) and 0xFF).toByte()
            hgt[i] = ((hmap[i] - 64).coerceIn(-64, 127)).toByte()
        }
        return Tile(rev, hdSize, pix, hgt, deflated = false)
    }

    /** Streaming PUMP (`PCHK` v4 + Zstd) 512x512 region tile decoder with low RAM footprint. */
    private fun buildTile512Pump(file: File, rev: String): Tile? {
        val fileLen = file.length()
        if (fileLen < 8448L || fileLen > 128L * 1024L * 1024L) return null
        val hdSize = 512
        val argb = IntArray(hdSize * hdSize)
        val hmap = IntArray(hdSize * hdSize) { -1 }
        val isWater = BooleanArray(hdSize * hdSize)
        RandomAccessFile(file, "r").use { raf ->
            val header = ByteArray(8448)
            raf.readFully(header)
            if (header[0] != 0x50.toByte() || header[1] != 0x55.toByte() ||
                header[2] != 0x4D.toByte() || header[3] != 0x50.toByte() ||
                header[4] != 0.toByte() || header[5] != 0.toByte() ||
                header[6] != 0.toByte() || header[7] != 1.toByte()
            ) {
                return null
            }
            var compBuf = ByteArray(16384)
            for (ci in 0 until 1024) {
                val entryOff = 256 + ci * 8
                val sector = be32(header, entryOff).toLong() and 0xFFFFFFFFL
                val byteLen = be32(header, entryOff + 4).toLong() and 0xFFFFFFFFL
                if (sector < 33L || byteLen <= 12L) continue
                val pos = sector * 256L
                if (pos + byteLen > fileLen || byteLen > 4L * 1024L * 1024L) continue
                val bl = byteLen.toInt()
                if (compBuf.size < bl) compBuf = ByteArray(maxOf(bl, compBuf.size * 2))
                raf.seek(pos)
                raf.readFully(compBuf, 0, bl)
                val uncompLen = be32(compBuf, 0)
                if (uncompLen < 31 || uncompLen > 4 * 1024 * 1024) continue
                val zLen = bl - 12
                val raw = try {
                    val out = ByteArray(uncompLen)
                    val got = Zstd.decompressByteArray(out, 0, uncompLen, compBuf, 12, zLen)
                    if (got.toInt() != uncompLen) continue
                    out
                } catch (_: Throwable) {
                    continue
                }
                val cx = ci and 31
                val cz = ci ushr 5
                try {
                    surfaceOfPchkV4(raw, cx, cz, argb, hmap, isWater)
                } catch (_: Throwable) {
                    continue
                }
            }
        }
        return finalizeTile512(rev, argb, hmap, isWater)
    }

    private fun u16(b: ByteArray, pos: Int): Int =
        ((b[pos].toInt() and 0xFF) shl 8) or (b[pos + 1].toInt() and 0xFF)

    private fun surfaceOfPchkV4(
        p: ByteArray,
        cx: Int,
        cz: Int,
        argb: IntArray,
        hmap: IntArray,
        isWater: BooleanArray
    ) {
        if (p.size < 34) return
        if (p[0] != 0x50.toByte() || p[1] != 0x43.toByte() ||
            p[2] != 0x48.toByte() || p[3] != 0x4B.toByte()
        ) return
        if ((p[4].toInt() and 0xFF) != 4) return
        val minY = be32(p, 17)
        var pos = 31
        val hmCount = p[pos++].toInt() and 0xFF
        if (hmCount > 16) return
        for (h in 0 until hmCount) {
            if (pos + 3 > p.size) return
            pos += 1 // kind
            val longCount = u16(p, pos)
            pos += 2 + longCount * 8
        }
        if (pos + 2 > p.size) return
        val bsCount = u16(p, pos); pos += 2
        val bsNames = Array(bsCount) { "" }
        val bsColors = IntArray(bsCount)
        val bsSkip = BooleanArray(bsCount)
        val bsWater = BooleanArray(bsCount)
        for (bi in 0 until bsCount) {
            if (pos + 2 > p.size) return
            val nlen = u16(p, pos); pos += 2
            if (pos + nlen + 1 > p.size) return
            val name = String(p, pos, nlen, Charsets.UTF_8); pos += nlen
            val propCount = p[pos++].toInt() and 0xFF
            for (pi in 0 until propCount) {
                val kl = u16(p, pos); pos += 2 + kl
                val vl = u16(p, pos); pos += 2 + vl
            }
            bsNames[bi] = name
            bsSkip[bi] = isAirOrVoid(name) || isPlant(name)
            bsColors[bi] = if (bsSkip[bi]) 0 else colorFor(name)
            val clean = name.removePrefix("minecraft:")
            bsWater[bi] = clean.contains("water") || clean == "bubble_column"
        }
        // Biome table
        val biomeCount = u16(p, pos); pos += 2
        for (i in 0 until biomeCount) {
            val l = u16(p, pos); pos += 2 + l
        }
        // Block tick target table
        val btCount = u16(p, pos); pos += 2
        for (i in 0 until btCount) {
            val l = u16(p, pos); pos += 2 + l
        }
        // Fluid tick target table
        val ftCount = u16(p, pos); pos += 2
        for (i in 0 until ftCount) {
            val l = u16(p, pos); pos += 2 + l
        }
        val secCount = u16(p, pos); pos += 2
        if (secCount <= 0 || secCount > 256) return
        val secModes = IntArray(secCount)
        val secHom = IntArray(secCount)
        val secPal = arrayOfNulls<IntArray>(secCount)
        val secOff = IntArray(secCount)
        for (s in 0 until secCount) {
            if (pos >= p.size) return
            val bmode = p[pos++].toInt() and 0xFF
            secModes[s] = bmode
            when (bmode) {
                0 -> {
                    secHom[s] = u16(p, pos); pos += 2
                }
                1 -> {
                    val plen = u16(p, pos); pos += 2
                    val pal = IntArray(plen)
                    for (k in 0 until plen) {
                        pal[k] = u16(p, pos); pos += 2
                    }
                    secPal[s] = pal
                    secOff[s] = pos
                    pos += 4096
                }
                2 -> {
                    secOff[s] = pos
                    pos += 8192
                }
                else -> return
            }
            if (pos >= p.size) return
            val biMode = p[pos++].toInt() and 0xFF
            when (biMode) {
                0 -> pos += 2
                1 -> {
                    val blen = p[pos++].toInt() and 0xFF
                    pos += blen * 2 + 64
                }
                else -> return
            }
            if (pos >= p.size) return
            val lf = p[pos++].toInt() and 0xFF
            if ((lf and 1) != 0) pos += 2048 else if ((lf and 4) != 0) pos += 1
            if ((lf and 2) != 0) pos += 2048 else if ((lf and 8) != 0) pos += 1
        }
        val tops = IntArray(256) { -9999 }
        val topBs = IntArray(256) { -1 }
        var remaining = 256
        for (s in secCount - 1 downTo 0) {
            if (remaining <= 0) break
            val baseY = minY + s * 16
            when (secModes[s]) {
                0 -> {
                    val si = secHom[s]
                    if (si !in 0 until bsCount || bsSkip[si]) continue
                    for (col in 0 until 256) {
                        if (tops[col] < -9000) {
                            tops[col] = baseY + 15
                            topBs[col] = si
                            remaining--
                        }
                    }
                }
                1 -> {
                    val pal = secPal[s] ?: continue
                    val off = secOff[s]
                    for (y in 15 downTo 0) {
                        val yBase = off + (y shl 8)
                        for (col in 0 until 256) {
                            if (tops[col] >= -9000) continue
                            val pi = p[yBase + col].toInt() and 0xFF
                            if (pi !in pal.indices) continue
                            val si = pal[pi]
                            if (si !in 0 until bsCount || bsSkip[si]) continue
                            tops[col] = baseY + y
                            topBs[col] = si
                            remaining--
                        }
                        if (remaining <= 0) break
                    }
                }
                2 -> {
                    val off = secOff[s]
                    for (y in 15 downTo 0) {
                        val yBase = off + (y shl 9)
                        for (col in 0 until 256) {
                            if (tops[col] >= -9000) continue
                            val si = u16(p, yBase + (col shl 1))
                            if (si !in 0 until bsCount || bsSkip[si]) continue
                            tops[col] = baseY + y
                            topBs[col] = si
                            remaining--
                        }
                        if (remaining <= 0) break
                    }
                }
            }
        }
        for (lz in 0 until 16) {
            for (lx in 0 until 16) {
                val col = (lz shl 4) or lx
                val top = tops[col]
                val si = topBs[col]
                if (top < -9000 || si < 0) continue
                val wx = cx * 16 + lx
                val wz = cz * 16 + lz
                val tIdx = wz * 512 + wx
                hmap[tIdx] = maxOf(0, top)
                argb[tIdx] = bsColors[si]
                isWater[tIdx] = bsWater[si]
            }
        }
    }

    private fun surfaceOf512(
        sections: List<Section>,
        cx: Int,
        cz: Int,
        argb: IntArray,
        hmap: IntArray,
        isWater: BooleanArray
    ) {
        val tops = IntArray(256) { -1 }
        val names = arrayOfNulls<String>(256)
        var remaining = 256
        for (s in sections.sortedByDescending { it.y }) {
            if (remaining <= 0) break
            val pal = s.palette
            if (pal.isEmpty()) continue
            if (pal.size == 1) {
                val name = pal[0]
                if (isAirOrVoid(name)) continue
                val baseY = s.y * 16
                for (col in 0 until 256) {
                    if (tops[col] < 0) {
                        tops[col] = baseY + 15
                        names[col] = name
                        remaining--
                    }
                }
                continue
            }
            val data = s.data ?: continue
            val bits = maxOf(4, bitsFor(pal.size))
            val perLong = 64 / bits
            val mask = (1L shl bits) - 1
            val baseY = s.y * 16
            for (y in 15 downTo 0) {
                val yBase = y shl 8
                for (col in 0 until 256) {
                    if (tops[col] >= 0) continue
                    val i = yBase or col
                    val li = i / perLong
                    val shift = (i % perLong) * bits
                    val v = if (li < data.size) ((data[li] ushr shift) and mask).toInt() else 0
                    val name = if (v in pal.indices) pal[v] else "minecraft:air"
                    if (isAirOrVoid(name) || isPlant(name)) continue
                    tops[col] = baseY + y
                    names[col] = name
                    remaining--
                }
                if (remaining <= 0) break
            }
        }
        for (lz in 0 until 16) {
            for (lx in 0 until 16) {
                val col = lz * 16 + lx
                val top = tops[col]
                if (top < 0) continue
                val wx = cx * 16 + lx
                val wz = cz * 16 + lz
                val tIdx = wz * 512 + wx
                hmap[tIdx] = top
                val nm = names[col] ?: "minecraft:stone"
                argb[tIdx] = colorFor(nm)
                val clean = nm.removePrefix("minecraft:")
                isWater[tIdx] = clean.contains("water") || clean == "bubble_column"
            }
        }
    }

    private fun downsample(hd: Tile, targetSize: Int, rev: String, deflateOut: Boolean): Tile {
        val factor = 512 / targetSize
        val pix = ByteArray(targetSize * targetSize * 2)
        val hgt = ByteArray(targetSize * targetSize)
        for (tz in 0 until targetSize) {
            for (tx in 0 until targetSize) {
                var bestH = -128
                var bestLo = 0.toByte()
                var bestHi = 0.toByte()
                var hasValid = false
                for (dz in 0 until factor) {
                    val sz = tz * factor + dz
                    for (dx in 0 until factor) {
                        val sx = tx * factor + dx
                        val si = sz * 512 + sx
                        val hv = hd.heights[si].toInt()
                        if (hv == -128) continue
                        val lo = hd.rgb565[si * 2]
                        val hi = hd.rgb565[si * 2 + 1]
                        if (lo.toInt() == 0 && hi.toInt() == 0) continue
                        if (!hasValid || hv > bestH) {
                            hasValid = true
                            bestH = hv
                            bestLo = lo
                            bestHi = hi
                        }
                    }
                }
                val di = tz * targetSize + tx
                if (hasValid) {
                    pix[di * 2] = bestLo
                    pix[di * 2 + 1] = bestHi
                    hgt[di] = bestH.coerceIn(-127, 127).toByte()
                } else {
                    pix[di * 2] = 0
                    pix[di * 2 + 1] = 0
                    hgt[di] = HEIGHT_EMPTY_SENTINEL
                }
            }
        }
        return if (deflateOut) {
            Tile(rev, targetSize, deflateBytes(pix), deflateBytes(hgt), deflated = true)
        } else {
            Tile(rev, targetSize, pix, hgt, deflated = false)
        }
    }

    private fun sliceQuadrant256(hd: Tile, qx: Int, qz: Int, rev: String): Tile {
        val qSize = 256
        val ox = qx * qSize
        val oz = qz * qSize
        val pix = ByteArray(qSize * qSize * 2)
        val hgt = ByteArray(qSize * qSize)
        for (z in 0 until qSize) {
            val srcRow = (oz + z) * 512 + ox
            val dstRow = z * qSize
            System.arraycopy(hd.rgb565, srcRow * 2, pix, dstRow * 2, qSize * 2)
            System.arraycopy(hd.heights, srcRow, hgt, dstRow, qSize)
        }
        return Tile(rev, qSize, deflateBytes(pix), deflateBytes(hgt), deflated = true)
    }

    private fun deflateBytes(src: ByteArray): ByteArray {
        val def = java.util.zip.Deflater(java.util.zip.Deflater.BEST_SPEED)
        def.setInput(src)
        def.finish()
        val out = ByteArrayOutputStream(src.size / 4)
        val buf = ByteArray(8192)
        try {
            while (!def.finished()) {
                val n = def.deflate(buf)
                if (n > 0) out.write(buf, 0, n)
            }
        } finally {
            def.end()
        }
        return out.toByteArray()
    }

    private fun readHdTile(file: File, rx: Int, rz: Int): Tile? {
        return try {
            val b = file.readBytes()
            val expected = 512 * 512
            if (b.size < 33 + expected * 3) return null
            if (be32(b, 0) != TILE_MAGIC) return null
            if ((b[4].toInt() and 0xFF) != HD_CACHE_VERSION) return null
            if (be32(b, 5) != rx || be32(b, 9) != rz) return null
            val rev = String(b, 13, 16, Charsets.US_ASCII)
            if (be32(b, 29) != 512) return null
            val rgb565 = b.copyOfRange(33, 33 + expected * 2)
            val heights = b.copyOfRange(33 + expected * 2, 33 + expected * 3)
            Tile(rev, 512, rgb565, heights, deflated = false)
        } catch (_: Throwable) { null }
    }

    private fun writeHdTile(file: File, rx: Int, rz: Int, tile: Tile) {
        try {
            val out = ByteArrayOutputStream(33 + tile.rgb565.size + tile.heights.size)
            out.write(byteArrayOf(0x46, 0x57, 0x4D, 0x54))
            out.write(HD_CACHE_VERSION)
            writeBe32(out, rx)
            writeBe32(out, rz)
            out.write(tile.rev.padEnd(16, ' ').substring(0, 16).toByteArray(Charsets.US_ASCII))
            writeBe32(out, 512)
            out.write(tile.rgb565)
            out.write(tile.heights)
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeBytes(out.toByteArray())
            if (!tmp.renameTo(file)) {
                file.writeBytes(out.toByteArray())
                tmp.delete()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "writeHdTile failed: ${t.message}")
        }
    }

    private fun buildTile(file: File, rx: Int, rz: Int, rev: String): Tile? {
        if (file.length() > 96L * 1024L * 1024L) return null
        val data = file.readBytes()
        val argb = IntArray(TILE * TILE)
        val hmap = IntArray(TILE * TILE) { -1 }
        val cxCount = 32
        val czCount = 32
        for (cz in 0 until czCount) {
            for (cx in 0 until cxCount) {
                val idx = cx + cz * 32
                val off = idx * 4
                if (off + 4 > data.size) continue
                val loc = be32(data, off)
                val sector = loc ushr 8
                val count = loc and 0xFF
                if (sector <= 0 || count <= 0) continue
                val start = sector * 4096
                if (start + 5 > data.size) continue
                val len = be32(data, start)
                if (len <= 1 || start + 4 + len > data.size) continue
                val comp = data[start + 4].toInt() and 0xFF
                val nbt = try {
                    when (comp) {
                        1 -> gunzip(data, start + 5, len - 1)
                        2 -> inflate(data, start + 5, len - 1)
                        3 -> data.copyOfRange(start + 5, start + 4 + len)
                        else -> continue
                    }
                } catch (_: Throwable) {
                    null
                } ?: continue
                val sections = try {
                    sectionsOf(nbt)
                } catch (_: Throwable) {
                    null
                } ?: continue
                surfaceOf(sections, cx, cz, argb, hmap)
            }
        }
        val pix = ByteArray(TILE * TILE * 2)
        val hgt = ByteArray(TILE * TILE)
        for (i in 0 until TILE * TILE) {
            if (hmap[i] < 0) {
                pix[i * 2] = 0
                pix[i * 2 + 1] = 0
                hgt[i] = HEIGHT_EMPTY_SENTINEL
                continue
            }
            val c = argb[i]
            val r = (c ushr 16) and 0xFF
            val g = (c ushr 8) and 0xFF
            val b = c and 0xFF
            val rgb565 = ((r shr 3) shl 11) or ((g shr 2) shl 5) or (b shr 3)
            pix[i * 2] = (rgb565 and 0xFF).toByte()
            pix[i * 2 + 1] = ((rgb565 ushr 8) and 0xFF).toByte()
            hgt[i] = ((hmap[i] - 64).coerceIn(-64, 127)).toByte()
        }
        return Tile(rev, TILE, pix, hgt)
    }

    private fun surfaceOf(sections: List<Section>, cx: Int, cz: Int, argb: IntArray, hmap: IntArray) {
        val tops = IntArray(256) { -1 }
        val names = arrayOfNulls<String>(256)
        var remaining = 256
        for (s in sections.sortedByDescending { it.y }) {
            if (remaining <= 0) break
            val pal = s.palette
            if (pal.isEmpty()) continue
            if (pal.size == 1) {
                val name = pal[0]
                if (isAirOrVoid(name)) continue
                val baseY = s.y * 16
                for (col in 0 until 256) {
                    if (tops[col] < 0) {
                        tops[col] = baseY + 15
                        names[col] = name
                        remaining--
                    }
                }
                continue
            }
            val data = s.data ?: continue
            val bits = maxOf(4, bitsFor(pal.size))
            val perLong = 64 / bits
            val mask = (1L shl bits) - 1
            val baseY = s.y * 16
            for (i in 0 until 4096) {
                val col = ((i ushr 4) and 15) + ((i and 15) shl 4)
                if (tops[col] >= 0) continue
                val li = i / perLong
                val shift = (i % perLong) * bits
                val v = if (li < data.size) ((data[li] ushr shift) and mask).toInt() else 0
                val name = if (v in pal.indices) pal[v] else "minecraft:air"
                if (isAirOrVoid(name) || isPlant(name)) continue
                val y = baseY + (i ushr 8)
                tops[col] = y
                names[col] = name
                remaining--
            }
        }
        for (lz in 0 until 16) {
            for (lx in 0 until 16) {
                val col = lz * 16 + lx
                val top = tops[col]
                if (top < 0) continue
                val wx = cx * 16 + lx
                val wz = cz * 16 + lz
                val tIdx = (wz shr 2) * TILE + (wx shr 2)
                if (top > hmap[tIdx]) {
                    hmap[tIdx] = top
                    argb[tIdx] = colorFor(names[col] ?: "minecraft:stone")
                }
            }
        }
    }

    private fun bitsFor(n: Int): Int {
        var b = 1
        while ((1 shl b) < n) b++
        return b
    }

    private fun isAirOrVoid(name: String): Boolean {
        val n = name.removePrefix("minecraft:")
        return n == "air" || n == "cave_air" || n == "void_air" || n == "structure_void" || n == "barrier"
    }

    private fun isPlant(name: String): Boolean {
        val n = name.removePrefix("minecraft:")
        if (n.contains("grass") && n != "grass_block" && n != "tall_grass") return true
        if (n == "tall_grass" || n == "short_grass" || n == "fern" || n == "large_fern" || n == "dead_bush") return true
        if (n == "seagrass" || n == "tall_seagrass" || n == "kelp" || n == "kelp_plant") return true
        if (n.endsWith("_tulip") || n == "dandelion" || n == "poppy" || n == "oxeye_daisy" || n == "cornflower") return true
        if (n == "vine" || n == "sugar_cane" || n == "bamboo" || n == "cactus") return true
        if (n == "torch" || n == "wall_torch" || n == "soul_torch") return true
        return false
    }

    private fun colorFor(name: String): Int {
        val n = name.removePrefix("minecraft:")
        when {
            n.contains("water") || n == "bubble_column" -> return 0x3B6FD4
            n == "lava" -> return 0xD9541E
            n.contains("leaves") || n.contains("azalea") -> return 0x3E7A32
            n.endsWith("_log") || n.endsWith("_wood") || n.contains("_log_") -> return 0x6B5334
            n == "grass_block" || n == "moss_block" || n == "moss_carpet" -> return 0x5FA34A
            n == "dirt" || n == "coarse_dirt" || n == "rooted_dirt" -> return 0x7A5A3A
            n == "podzol" || n == "mycelium" -> return 0x6B4E2A
            n == "sand" || n == "sandstone" || n == "smooth_sandstone" -> return 0xE0D29A
            n.contains("red_sand") -> return 0xC46A3B
            n == "gravel" -> return 0x8B8885
            n == "clay" -> return 0x9DA6B0
            n.contains("terracotta") -> return 0x9C6B4E
            n.contains("snow") || n.contains("ice") -> return 0xEAF2F8
            n == "deepslate" || n.contains("deepslate") -> return 0x55555A
            n == "bedrock" -> return 0x333333
            n == "netherrack" -> return 0x6E2B2B
            n == "stone" || n == "cobblestone" || n == "andesite" || n == "diorite" || n == "granite" || n == "tuff" -> return 0x8A8A8A
            n.contains("planks") -> return 0xA5834F
            n.contains("brick") -> return 0x9A5548
            n.contains("stone") -> return 0x8A8A8A
        }
        // Unknown block: stable muted earth tone by name hash.
        val h = n.hashCode()
        val r = 0x50 + ((h ushr 16) and 0x3F)
        val g = 0x68 + ((h ushr 8) and 0x3F)
        val b = 0x42 + (h and 0x3F)
        return (r shl 16) or (g shl 8) or b
    }

    private fun gunzip(src: ByteArray, off: Int, len: Int): ByteArray {
        GZIPInputStream(src.copyOfRange(off, off + len).inputStream()).use { ins ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                total += n
                if (total > 8 * 1024 * 1024) break
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }

    private fun inflate(src: ByteArray, off: Int, len: Int): ByteArray {
        val inf = Inflater()
        inf.setInput(src, off, len)
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        try {
            while (!inf.finished()) {
                val n = inf.inflate(buf)
                if (n <= 0) {
                    if (inf.needsInput() || inf.needsDictionary()) break
                    continue
                }
                total += n
                if (total > 8 * 1024 * 1024) break
                out.write(buf, 0, n)
            }
        } finally {
            inf.end()
        }
        return out.toByteArray()
    }

    private class NbtReader(private val b: ByteArray) {
        var pos = 0
        fun u8(): Int = b[pos++].toInt() and 0xFF
        fun i8(): Int = b[pos++].toInt()
        fun i16(): Int {
            val v = ((b[pos].toInt() and 0xFF) shl 8) or (b[pos + 1].toInt() and 0xFF)
            pos += 2
            return v.toShort().toInt()
        }
        fun i32(): Int {
            val v = be32(b, pos)
            pos += 4
            return v
        }
        fun i64(): Long {
            var v = 0L
            for (i in 0 until 8) v = (v shl 8) or (b[pos + i].toLong() and 0xFF)
            pos += 8
            return v
        }
        fun str(): String {
            val n = i16()
            val s = String(b, pos, n, Charsets.UTF_8)
            pos += n
            return s
        }
        fun skip(tag: Int) {
            when (tag) {
                1 -> pos += 1
                2 -> pos += 2
                3, 4 -> pos += 4
                5, 6 -> pos += 8
                7 -> { val n = i32(); pos += n }
                8 -> { val n = i16(); pos += n }
                9 -> { val child = u8(); val n = i32(); for (i in 0 until n) skip(child) }
                10 -> { while (true) { val id = u8(); if (id == 0) break; str(); skip(id) } }
                11 -> { val n = i32(); pos += n * 4 }
                12 -> { val n = i32(); pos += n * 8 }
                else -> throw IllegalArgumentException("bad NBT tag $tag")
            }
        }
    }

    private fun sectionsOf(nbt: ByteArray): List<Section> {
        val r = NbtReader(nbt)
        if (r.u8() != 10) return emptyList()
        r.str()
        val out = ArrayList<Section>()
        while (true) {
            val id = r.u8()
            if (id == 0) break
            val name = r.str()
            if (id == 9 && name == "sections") {
                val child = r.u8()
                val n = r.i32()
                for (i in 0 until n) {
                    if (child == 10) parseSection(r, out) else r.skip(child)
                }
            } else {
                r.skip(id)
            }
        }
        return out
    }

    private fun parseSection(r: NbtReader, out: MutableList<Section>) {
        var y = -1
        var palette: Array<String>? = null
        var data: LongArray? = null
        while (true) {
            val id = r.u8()
            if (id == 0) break
            val name = r.str()
            when {
                id == 1 && name == "Y" -> y = r.i8()
                id == 10 && name == "block_states" -> {
                    while (true) {
                        val cid = r.u8()
                        if (cid == 0) break
                        val cname = r.str()
                        if (cid == 9 && cname == "palette") {
                            val et = r.u8()
                            val n = r.i32()
                            val names = ArrayList<String>(n)
                            for (i in 0 until n) {
                                if (et == 10) {
                                    var pname = "minecraft:air"
                                    while (true) {
                                        val pid = r.u8()
                                        if (pid == 0) break
                                        val pn = r.str()
                                        if (pid == 8 && pn == "Name") pname = r.str() else r.skip(pid)
                                    }
                                    names.add(pname)
                                } else {
                                    r.skip(et)
                                }
                            }
                            palette = names.toTypedArray()
                        } else if (cid == 12 && cname == "data") {
                            val n = r.i32()
                            val arr = LongArray(n)
                            for (i in 0 until n) arr[i] = r.i64()
                            data = arr
                        } else {
                            r.skip(cid)
                        }
                    }
                }
                else -> r.skip(id)
            }
        }
        if (y >= 0 && palette != null && y < 24) out.add(Section(y, palette, data))
    }

    private fun readTile(file: File, rx: Int, rz: Int): Tile? {
        return try {
            val b = file.readBytes()
            if (b.size < 4 + 1 + 8 + 16 + 4 + TILE * TILE * 3) return null
            if (be32(b, 0) != TILE_MAGIC) return null
            if ((b[4].toInt() and 0xFF) != 1) return null
            if (be32(b, 5) != rx || be32(b, 9) != rz) return null
            val rev = String(b, 13, 16, Charsets.US_ASCII)
            val size = be32(b, 29)
            if (size != TILE) return null
            val rgb565 = b.copyOfRange(33, 33 + TILE * TILE * 2)
            val heights = b.copyOfRange(33 + TILE * TILE * 2, 33 + TILE * TILE * 3)
            Tile(rev, size, rgb565, heights)
        } catch (_: Throwable) {
            null
        }
    }

    private fun writeTile(file: File, rx: Int, rz: Int, tile: Tile) {
        try {
            val out = ByteArrayOutputStream()
            out.write(byteArrayOf(0x46, 0x57, 0x4D, 0x54))
            out.write(1)
            writeBe32(out, rx)
            writeBe32(out, rz)
            val rev = tile.rev.padEnd(16, ' ').substring(0, 16).toByteArray(Charsets.US_ASCII)
            out.write(rev)
            writeBe32(out, tile.size)
            out.write(tile.rgb565)
            out.write(tile.heights)
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeBytes(out.toByteArray())
            if (!tmp.renameTo(file)) {
                file.writeBytes(out.toByteArray())
                tmp.delete()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "writeTile failed: ${t.message}")
        }
    }

    private fun writeBe32(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 24) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }

    companion object {
        private const val TAG = "FreedomWorldMap"
        const val TILE = 128
        private const val TILE_MAGIC = 0x46574D54 // "FWMT"
        private const val HD_CACHE_VERSION = 3 // v3 encodes ungenerated cells as -128 + rgb565=0x0000
        private const val HEIGHT_EMPTY_SENTINEL: Byte = (-128).toByte()
        fun be32(b: ByteArray, off: Int): Int =
            ((b[off].toInt() and 0xFF) shl 24) or
                ((b[off + 1].toInt() and 0xFF) shl 16) or
                ((b[off + 2].toInt() and 0xFF) shl 8) or
                (b[off + 3].toInt() and 0xFF)
    }
}

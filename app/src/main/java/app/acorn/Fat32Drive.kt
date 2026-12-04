package app.acorn

import java.io.Closeable
import java.io.IOException
import java.util.Calendar

/** Operations needed on the freshly written COREELEC partition. */
interface DriveFs : Closeable {
    fun dtbNames(): List<String>
    fun installDtb(name: String)
    fun installRemote(data: ByteArray)
}

private val LFN_OFFS = intArrayOf(1, 3, 5, 7, 9, 14, 16, 18, 20, 22, 24, 28, 30)

private fun u16(b: ByteArray, o: Int): Int = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
private fun u32(b: ByteArray, o: Int): Long = u16(b, o).toLong() or (u16(b, o + 2).toLong() shl 16)
private fun put16(b: ByteArray, o: Int, v: Int) { b[o] = v.toByte(); b[o + 1] = (v shr 8).toByte() }
private fun put32(b: ByteArray, o: Int, v: Long) {
    put16(b, o, (v and 0xFFFF).toInt())
    put16(b, o + 2, ((v shr 16) and 0xFFFF).toInt())
}

/**
 * Small self-contained FAT32 driver (read + create/replace files in the root directory)
 * working directly on the raw SCSI device. Used when libaums cannot mount the drive.
 */
class Fat32Drive private constructor(private val dev: RawScsiDevice) : DriveFs {

    private class Entry(
        val name: String, val attr: Int, val cluster: Int, val size: Long,
        val firstIdx: Int, val shortIdx: Int,
    )

    private val bs = dev.blockSize
    private var bps = 512
    private var spc = 1
    private var numFats = 2
    private var spf = 0
    private var rootCluster = 2
    private var clusterBytes = 512
    private var clusterCount = 0
    private var fatStart = 0L
    private var dataStart = 0L
    private var fsInfoOff = -1L
    private var fatBits = 32
    private var rootDirStart = 0L
    private var rootDirBytes = 0
    private lateinit var fat: ByteArray
    private val dirtyFat = java.util.TreeSet<Int>()

    companion object {
        fun open(dev: RawScsiDevice): Fat32Drive {
            val d = Fat32Drive(dev)
            d.mountPartition()
            return d
        }

        /** 32 / 16 for FAT32 / FAT16 boot sectors, 0 otherwise (decided by cluster count, like the spec says). */
        fun fatKind(b: ByteArray): Int {
            if (b.size < 512 || u16(b, 510) != 0xAA55) return 0
            val bytesPerSector = u16(b, 0x0B)
            if (bytesPerSector !in intArrayOf(512, 1024, 2048, 4096)) return 0
            val spc = b[0x0D].toInt() and 0xFF
            if (spc == 0 || (spc and (spc - 1)) != 0) return 0
            val reserved = u16(b, 0x0E)
            val nf = b[0x10].toInt() and 0xFF
            if (reserved == 0 || nf == 0) return 0
            val rootEnt = u16(b, 0x11)
            var total = u16(b, 0x13).toLong()
            if (total == 0L) total = u32(b, 0x20)
            var spf = u16(b, 0x16).toLong()
            if (spf == 0L) spf = u32(b, 0x24)
            if (spf == 0L || total == 0L) return 0
            val rootSectors = (rootEnt * 32L + bytesPerSector - 1) / bytesPerSector
            val clusters = (total - reserved - nf * spf - rootSectors) / spc
            return when {
                clusters < 4085 -> 0
                clusters < 65525 -> 16
                else -> 32
            }
        }
    }

    // ───────────────────────── raw byte IO ─────────────────────────

    private fun readBytes(off: Long, len: Int): ByteArray {
        val first = off / bs
        val last = (off + len - 1) / bs
        val buf = ByteArray(((last - first + 1) * bs).toInt())
        dev.read(first, buf, buf.size)
        val head = (off - first * bs).toInt()
        return buf.copyOfRange(head, head + len)
    }

    private fun writeBytes(off: Long, data: ByteArray) {
        val first = off / bs
        val last = (off + data.size - 1) / bs
        val buf = ByteArray(((last - first + 1) * bs).toInt())
        val head = (off - first * bs).toInt()
        if (head != 0 || data.size % bs != 0) dev.read(first, buf, buf.size)
        System.arraycopy(data, 0, buf, head, data.size)
        dev.write(first, buf, buf.size)
    }

    // ───────────────────────── mount ─────────────────────────

    private fun mountPartition() {
        val diag = StringBuilder()
        val sector0 = readBytes(0, 512)
        diag.append(String.format("sig=%04X", u16(sector0, 510)))
        val candidates = ArrayList<Long>()
        var gpt = false
        if (u16(sector0, 510) == 0xAA55) {
            for (i in 0 until 4) {
                val o = 0x1BE + 16 * i
                val type = sector0[o + 4].toInt() and 0xFF
                val lba = u32(sector0, o + 8)
                val size = u32(sector0, o + 12)
                if (type != 0) diag.append(String.format(" [p%d type=%02X lba=%d size=%d]", i + 1, type, lba, size))
                if (type == 0xEE) gpt = true
                else if (type != 0 && lba > 0) candidates.add(lba * 512)
            }
        }
        // GPT (protective MBR or plain GPT)
        try {
            val hdr = readBytes(bs.toLong(), 92)
            if (String(hdr, 0, 8, Charsets.ISO_8859_1) == "EFI PART") {
                gpt = true
                val entriesLba = u32(hdr, 72)
                val count = minOf(u32(hdr, 80), 128L).toInt()
                val esize = u32(hdr, 84).toInt()
                if (esize in 128..1024 && count > 0) {
                    val ent = readBytes(entriesLba * bs, count * esize)
                    for (i in 0 until count) {
                        val o = i * esize
                        if ((0 until 16).any { ent[o + it].toInt() != 0 }) {
                            val first = u32(ent, o + 32)
                            diag.append(String.format(" [gpt%d lba=%d]", i + 1, first))
                            candidates.add(first * bs)
                        }
                    }
                }
            }
        } catch (e: IOException) {
            diag.append(" gpt-read-failed")
        }
        if (gpt) diag.append(" GPT")
        candidates.add(0L) // "superfloppy" without partition table

        var start = -1L
        var boot: ByteArray? = null
        var kind = 0
        for (off in candidates) {
            val b = try { readBytes(off, 512) } catch (e: IOException) { continue }
            val k = fatKind(b)
            if (k != 0) { start = off; boot = b; kind = k; break }
            diag.append(String.format(" (@%d: no FAT, sig=%04X)", off / 512, u16(b, 510)))
        }
        if (boot == null) throw IOException("No FAT partition found. $diag")

        fatBits = kind
        bps = u16(boot, 0x0B)
        spc = boot[0x0D].toInt() and 0xFF
        val reserved = u16(boot, 0x0E)
        numFats = boot[0x10].toInt() and 0xFF
        var total = u16(boot, 0x13).toLong()
        if (total == 0L) total = u32(boot, 0x20)
        clusterBytes = bps * spc
        fatStart = start + reserved.toLong() * bps

        if (kind == 32) {
            spf = u32(boot, 0x24).toInt()
            rootCluster = u32(boot, 0x2C).toInt()
            val fsInfo = u16(boot, 0x30)
            dataStart = start + (reserved + numFats.toLong() * spf) * bps
            clusterCount = ((total - reserved - numFats.toLong() * spf) / spc).toInt()
            if (fsInfo in 1 until reserved) fsInfoOff = start + fsInfo.toLong() * bps
        } else {
            spf = u16(boot, 0x16)
            val rootEnt = u16(boot, 0x11)
            rootDirStart = start + (reserved + numFats.toLong() * spf) * bps
            rootDirBytes = (((rootEnt * 32 + bps - 1) / bps) * bps)
            dataStart = rootDirStart + rootDirBytes
            clusterCount = ((total - reserved - numFats.toLong() * spf - rootDirBytes / bps) / spc).toInt()
        }

        val fatBytes = spf.toLong() * bps
        if (fatBytes <= 0 || fatBytes > 96L * 1024 * 1024) throw IOException("Unsupported FAT size")
        fat = readBytes(fatStart, fatBytes.toInt())
    }

    // ───────────────────────── FAT table ─────────────────────────

    private val eoc: Int get() = if (fatBits == 32) 0x0FFFFFFF else 0xFFFF
    private fun isEnd(c: Int): Boolean = c >= (if (fatBits == 32) 0x0FFFFFF8 else 0xFFF8)

    private fun fatGet(c: Int): Int =
        if (fatBits == 32) (u32(fat, c * 4) and 0x0FFFFFFFL).toInt() else u16(fat, c * 2)

    private fun fatSet(c: Int, v: Int) {
        if (fatBits == 32) {
            val keep = u32(fat, c * 4) and 0xF0000000L
            put32(fat, c * 4, keep or (v.toLong() and 0x0FFFFFFFL))
            dirtyFat.add((c * 4) / bps)
        } else {
            put16(fat, c * 2, v and 0xFFFF)
            dirtyFat.add((c * 2) / bps)
        }
    }

    private fun flushFat() {
        for (idx in dirtyFat) {
            val sector = fat.copyOfRange(idx * bps, idx * bps + bps)
            for (f in 0 until numFats) {
                writeBytes(fatStart + f.toLong() * spf * bps + idx.toLong() * bps, sector)
            }
        }
        dirtyFat.clear()
        if (fsInfoOff >= 0) {
            try {
                val s = readBytes(fsInfoOff, 512)
                if (u32(s, 0) == 0x41615252L && u32(s, 484) == 0x61417272L) {
                    put32(s, 488, 0xFFFFFFFFL) // free count unknown
                    put32(s, 492, 0xFFFFFFFFL) // next free unknown
                    writeBytes(fsInfoOff, s)
                }
            } catch (e: IOException) {
                // non critical
            }
        }
    }

    private fun chain(start: Int): MutableList<Int> {
        val l = ArrayList<Int>()
        var c = start
        while (c >= 2 && c < clusterCount + 2 && !isEnd(c) && l.size <= clusterCount) {
            l.add(c)
            c = fatGet(c)
        }
        return l
    }

    private fun freeChain(start: Int) {
        var c = start
        var guard = 0
        while (c >= 2 && c < clusterCount + 2 && !isEnd(c) && guard++ <= clusterCount) {
            val nx = fatGet(c)
            fatSet(c, 0)
            c = nx
        }
    }

    private fun allocClusters(n: Int): IntArray {
        val res = IntArray(n)
        var found = 0
        var c = 2
        while (found < n && c < clusterCount + 2) {
            if (fatGet(c) == 0) res[found++] = c
            c++
        }
        if (found < n) throw IOException("Not enough free space on the drive")
        for (i in 0 until n) fatSet(res[i], if (i == n - 1) eoc else res[i + 1])
        return res
    }

    private fun clusterOffset(c: Int): Long = dataStart + (c - 2).toLong() * clusterBytes

    // ───────────────────────── directories ─────────────────────────

    private fun readChainBytes(ch: List<Int>): ByteArray {
        val out = ByteArray(ch.size * clusterBytes)
        for ((i, c) in ch.withIndex()) {
            System.arraycopy(readBytes(clusterOffset(c), clusterBytes), 0, out, i * clusterBytes, clusterBytes)
        }
        return out
    }

    private fun checksum(d: ByteArray, o: Int): Int {
        var sum = 0
        for (i in 0 until 11) sum = (((sum and 1) shl 7) + (sum shr 1) + (d[o + i].toInt() and 0xFF)) and 0xFF
        return sum
    }

    private fun lfnPiece(d: ByteArray, o: Int): String {
        val sb = StringBuilder()
        for (off in LFN_OFFS) {
            val c = u16(d, o + off)
            if (c == 0 || c == 0xFFFF) break
            sb.append(c.toChar())
        }
        return sb.toString()
    }

    private fun shortName(d: ByteArray, o: Int): String {
        var base = String(d, o, 8, Charsets.ISO_8859_1).trimEnd(' ')
        var ext = String(d, o + 8, 3, Charsets.ISO_8859_1).trimEnd(' ')
        val nt = d[o + 12].toInt() and 0xFF
        if ((nt and 0x08) != 0) base = base.lowercase()
        if ((nt and 0x10) != 0) ext = ext.lowercase()
        return if (ext.isEmpty()) base else "$base.$ext"
    }

    private fun parseDir(data: ByteArray): List<Entry> {
        val out = ArrayList<Entry>()
        val parts = ArrayList<String>()
        var lfnFirst = -1
        var lfnSum = -1
        val n = data.size / 32
        for (i in 0 until n) {
            val o = i * 32
            val b0 = data[o].toInt() and 0xFF
            if (b0 == 0) break
            if (b0 == 0xE5) { parts.clear(); lfnFirst = -1; continue }
            val attr = data[o + 11].toInt() and 0xFF
            if (attr == 0x0F) {
                if ((b0 and 0x40) != 0) {
                    parts.clear()
                    lfnFirst = i
                    lfnSum = data[o + 13].toInt() and 0xFF
                }
                parts.add(0, lfnPiece(data, o))
                continue
            }
            if ((attr and 0x08) != 0) { parts.clear(); lfnFirst = -1; continue }
            var name = shortName(data, o)
            var first = i
            if (lfnFirst >= 0 && parts.isNotEmpty() && lfnSum == checksum(data, o)) {
                name = parts.joinToString("")
                first = lfnFirst
            }
            parts.clear()
            lfnFirst = -1
            if (name == "." || name == "..") continue
            val cluster = (u16(data, o + 20) shl 16) or u16(data, o + 26)
            out.add(Entry(name, attr, cluster, u32(data, o + 28), first, i))
        }
        return out
    }

    private fun entryOffset(ch: List<Int>, idx: Int): Long {
        val byteOff = idx.toLong() * 32
        val ci = (byteOff / clusterBytes).toInt()
        return clusterOffset(ch[ci]) + byteOff % clusterBytes
    }

    private fun readFile(e: Entry): ByteArray {
        val size = e.size.toInt()
        val out = ByteArray(size)
        if (size == 0) return out
        var pos = 0
        for (c in chain(e.cluster)) {
            if (pos >= size) break
            val b = readBytes(clusterOffset(c), clusterBytes)
            val n = minOf(clusterBytes, size - pos)
            System.arraycopy(b, 0, out, pos, n)
            pos += n
        }
        if (pos < size) throw IOException("File is truncated: ${e.name}")
        return out
    }

    private fun readRoot(): ByteArray =
        if (fatBits == 32) readChainBytes(chain(rootCluster)) else readBytes(rootDirStart, rootDirBytes)

    private fun deviceTrees(): Entry? {
        val root = parseDir(readRoot())
        return root.firstOrNull { (it.attr and 0x10) != 0 && it.name.equals("device_trees", true) }
    }

    // ───────────────────────── DriveFs ─────────────────────────

    override fun dtbNames(): List<String> {
        val dir = deviceTrees() ?: return emptyList()
        return parseDir(readChainBytes(chain(dir.cluster)))
            .filter { (it.attr and 0x10) == 0 && !it.name.startsWith(".") && it.name.endsWith(".dtb", true) }
            .map { it.name }
            .sortedBy { it.lowercase() }
    }

    override fun installDtb(name: String) {
        val dir = deviceTrees() ?: throw IOException("device_trees not found")
        val e = parseDir(readChainBytes(chain(dir.cluster)))
            .firstOrNull { (it.attr and 0x10) == 0 && it.name == name }
            ?: throw IOException("File not found: $name")
        replaceInRoot("dtb.img", readFile(e))
    }

    override fun installRemote(data: ByteArray) = replaceInRoot("remote.conf", data)

    override fun close() {
        runCatching { dev.sync() }
        runCatching { dev.close() }
    }

    // ───────────────────────── writing ─────────────────────────

    private fun isSimpleChar(c: Char) = c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c == '_' || c == '-'

    private fun caseFlag(s: String): Int? {
        val hasLower = s.any { it in 'a'..'z' }
        val hasUpper = s.any { it in 'A'..'Z' }
        return if (hasLower && hasUpper) null else if (hasLower) 1 else 0
    }

    private fun dosDateTime(): Pair<Int, Int> {
        val c = Calendar.getInstance()
        val date = ((c.get(Calendar.YEAR) - 1980) shl 9) or ((c.get(Calendar.MONTH) + 1) shl 5) or c.get(Calendar.DAY_OF_MONTH)
        val time = (c.get(Calendar.HOUR_OF_DAY) shl 11) or (c.get(Calendar.MINUTE) shl 5) or (c.get(Calendar.SECOND) / 2)
        return Pair(date, time)
    }

    private fun buildEntries(name: String, cluster: Int, size: Int, usedShort: Set<String>): List<ByteArray> {
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot + 1) else ""
        val baseCase = caseFlag(base)
        val extCase = caseFlag(ext)
        val simple = base.length in 1..8 && ext.length <= 3 &&
            base.all { isSimpleChar(it) } && ext.all { isSimpleChar(it) } && baseCase != null && extCase != null

        var nt = 0
        val short11: String
        if (simple) {
            short11 = base.uppercase().padEnd(8) + ext.uppercase().padEnd(3)
            if (baseCase == 1) nt = nt or 0x08
            if (extCase == 1) nt = nt or 0x10
        } else {
            val bc = base.uppercase().filter { isSimpleChar(it) }.take(6).ifEmpty { "FILE" }
            val ec = ext.uppercase().filter { isSimpleChar(it) }.take(3)
            var pick: String? = null
            var n = 1
            while (pick == null && n < 1000000) {
                val tail = "~$n"
                val cand = (bc.take(8 - tail.length) + tail).padEnd(8) + ec.padEnd(3)
                if (cand !in usedShort) pick = cand
                n++
            }
            short11 = pick ?: throw IOException("Cannot create short name")
        }
        val sn = short11.toByteArray(Charsets.ISO_8859_1)
        var sum = 0
        for (b in sn) sum = (((sum and 1) shl 7) + (sum shr 1) + (b.toInt() and 0xFF)) and 0xFF

        val (date, time) = dosDateTime()
        val shortEntry = ByteArray(32)
        System.arraycopy(sn, 0, shortEntry, 0, 11)
        shortEntry[11] = 0x20
        shortEntry[12] = nt.toByte()
        put16(shortEntry, 14, time)
        put16(shortEntry, 16, date)
        put16(shortEntry, 18, date)
        put16(shortEntry, 20, (cluster ushr 16) and 0xFFFF)
        put16(shortEntry, 22, time)
        put16(shortEntry, 24, date)
        put16(shortEntry, 26, cluster and 0xFFFF)
        put32(shortEntry, 28, size.toLong())

        val result = ArrayList<ByteArray>()
        if (!simple) {
            val count = (name.length + 12) / 13
            val chars = IntArray(count * 13) { 0xFFFF }
            for (i in name.indices) chars[i] = name[i].code
            if (name.length < chars.size) chars[name.length] = 0
            for (seq in count downTo 1) {
                val e = ByteArray(32)
                e[0] = (seq or (if (seq == count) 0x40 else 0)).toByte()
                e[11] = 0x0F
                e[12] = 0
                e[13] = sum.toByte()
                for (k in 0 until 13) put16(e, LFN_OFFS[k], chars[(seq - 1) * 13 + k])
                result.add(e)
            }
        }
        result.add(shortEntry)
        return result
    }

    private fun findSlot(dir: ByteArray, need: Int): Int {
        var run = 0
        var start = 0
        for (i in 0 until dir.size / 32) {
            val b = dir[i * 32].toInt() and 0xFF
            if (b == 0xE5 || b == 0) {
                if (run == 0) start = i
                run++
                if (run >= need) return start
            } else {
                run = 0
            }
        }
        return -1
    }

    private fun replaceInRoot(name: String, data: ByteArray) {
        val ch: MutableList<Int>? = if (fatBits == 32) chain(rootCluster) else null
        var dir = readRoot()
        fun entryAt(idx: Int): Long =
            if (ch != null) entryOffset(ch, idx) else rootDirStart + idx.toLong() * 32

        val existing = parseDir(dir).firstOrNull { (it.attr and 0x10) == 0 && it.name.equals(name, true) }
        if (existing != null) {
            if (existing.cluster >= 2) freeChain(existing.cluster)
            for (i in existing.firstIdx..existing.shortIdx) {
                writeBytes(entryAt(i), byteArrayOf(0xE5.toByte()))
                dir[i * 32] = 0xE5.toByte()
            }
        }

        // file data
        var firstCluster = 0
        if (data.isNotEmpty()) {
            val clusters = allocClusters((data.size + clusterBytes - 1) / clusterBytes)
            firstCluster = clusters[0]
            for ((i, c) in clusters.withIndex()) {
                val from = i * clusterBytes
                val piece = ByteArray(clusterBytes)
                System.arraycopy(data, from, piece, 0, minOf(clusterBytes, data.size - from))
                writeBytes(clusterOffset(c), piece)
            }
        }

        // directory entries
        val used = HashSet<String>()
        for (i in 0 until dir.size / 32) {
            val b = dir[i * 32].toInt() and 0xFF
            if (b == 0) break
            if (b == 0xE5 || (dir[i * 32 + 11].toInt() and 0xFF) == 0x0F) continue
            used.add(String(dir, i * 32, 11, Charsets.ISO_8859_1))
        }
        val built = buildEntries(name, firstCluster, data.size, used)
        var idx = findSlot(dir, built.size)
        if (idx < 0) {
            if (ch == null) throw IOException("Root directory is full")
            val nc = allocClusters(1)[0]
            fatSet(ch.last(), nc)
            writeBytes(clusterOffset(nc), ByteArray(clusterBytes))
            idx = dir.size / 32
            ch.add(nc)
            dir = dir + ByteArray(clusterBytes)
        }
        for ((k, e) in built.withIndex()) writeBytes(entryAt(idx + k), e)
        flushFat()
    }
}

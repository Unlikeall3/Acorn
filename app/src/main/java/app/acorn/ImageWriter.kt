package app.acorn

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.jahnen.libaums.core.UsbMassStorageDevice
import java.io.BufferedInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

/**
 * Streams an image (.img / .iso / .img.gz / .zip) straight onto the raw block device.
 * Nothing is unpacked to phone storage: data is decompressed on the fly in a small buffer.
 */
class ImageWriter(private val ctx: Context) {

    private class Counting(input: InputStream) : FilterInputStream(input) {
        @Volatile var count = 0L
        override fun read(): Int { val r = super.read(); if (r >= 0) count++; return r }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val r = super.read(b, off, len); if (r > 0) count += r; return r
        }
        override fun skip(n: Long): Long { val r = super.skip(n); if (r > 0) count += r; return r }
    }

    private fun decode(raw: InputStream): InputStream {
        val b = BufferedInputStream(raw, 256 * 1024)
        b.mark(8)
        val h = ByteArray(4)
        val n = b.read(h)
        b.reset()
        return when {
            n >= 2 && h[0] == 0x1f.toByte() && h[1] == 0x8b.toByte() -> GZIPInputStream(b, 256 * 1024)
            n >= 4 && h[0] == 'P'.code.toByte() && h[1] == 'K'.code.toByte() -> openZipEntry(ZipInputStream(b))
            else -> b
        }
    }

    private fun openZipEntry(zis: ZipInputStream): InputStream {
        while (true) {
            val e = zis.nextEntry ?: throw AcornException(R.string.err_zip)
            if (e.isDirectory) continue
            val n = e.name.lowercase()
            if (n.endsWith(".img") || n.endsWith(".iso") || n.endsWith(".bin") || n.endsWith(".raw")) return zis
            if (n.endsWith(".img.gz")) return GZIPInputStream(zis, 256 * 1024)
        }
    }

    private fun readFully(i: InputStream, b: ByteArray): Int {
        var t = 0
        while (t < b.size) {
            val r = i.read(b, t, b.size - t)
            if (r < 0) break
            t += r
        }
        return t
    }

    suspend fun write(
        src: ImageSource,
        device: UsbMassStorageDevice,
        onProgress: (WriteProgress) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val bd = device.blockDevices[0] ?: throw AcornException(R.string.err_no_block)
        val bs = bd.blockSize
        val totalBlocks = bd.blocks.toLong()
        val chunk = maxOf(1, (512 * 1024) / bs) * bs
        val arr = ByteArray(chunk)
        val bb = ByteBuffer.wrap(arr)
        val total = src.size

        val rawStream = ctx.contentResolver.openInputStream(src.uri)
            ?: throw IOException("Cannot open ${src.name}")
        rawStream.use { raw ->
            val counting = Counting(raw)
            decode(counting).use { input ->
                var block = 0L
                var written = 0L
                var speed = 0.0
                var cSpeed = 0.0
                var lastT = SystemClock.elapsedRealtime()
                var lastW = 0L
                var lastC = 0L
                while (true) {
                    ensureActive()
                    val n = readFully(input, arr)
                    if (n <= 0) break
                    val padded = ((n + bs - 1) / bs) * bs
                    if (padded > n) java.util.Arrays.fill(arr, n, padded, 0.toByte())
                    val blocks = padded / bs
                    if (block + blocks > totalBlocks) throw AcornException(R.string.err_too_big)
                    bb.clear()
                    bb.limit(padded)
                    bd.write(block, bb)
                    block += blocks
                    written += n

                    val now = SystemClock.elapsedRealtime()
                    if (now - lastT >= 300) {
                        val dt = (now - lastT) / 1000.0
                        val inst = (written - lastW) / dt
                        speed = if (speed == 0.0) inst else speed * 0.7 + inst * 0.3
                        val c = counting.count
                        val cInst = (c - lastC) / dt
                        cSpeed = if (cSpeed == 0.0) cInst else cSpeed * 0.7 + cInst * 0.3
                        val eta = if (total > 0 && cSpeed > 1) ((total - c).coerceAtLeast(0) / cSpeed).toLong() else -1L
                        val frac = if (total > 0) (c.toFloat() / total).coerceIn(0f, 0.999f) else 0f
                        onProgress(WriteProgress(frac, written, speed, eta))
                        lastT = now; lastW = written; lastC = c
                    }
                    if (n < arr.size) break // EOF
                }
                onProgress(WriteProgress(1f, written, speed, 0))
            }
        }
    }
}

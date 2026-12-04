package app.acorn

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Minimal USB Mass Storage (Bulk-Only Transport + SCSI) driver for raw whole-disk access.
 * No root needed: uses UsbDeviceConnection with the permission granted to the app.
 */
class RawScsiDevice private constructor(
    private val conn: UsbDeviceConnection,
    private val usbIf: UsbInterface,
    private val epIn: UsbEndpoint,
    private val epOut: UsbEndpoint,
) : Closeable {

    var blockSize: Int = 512
        private set
    var blocks: Long = 0
        private set

    private var tag = 0

    companion object {
        private const val CHUNK = 16 * 1024          // safe bulkTransfer size on all Android versions
        private const val TIMEOUT_MS = 20_000
        private const val CBW_SIGNATURE = 0x43425355
        private const val CSW_SIGNATURE = 0x53425355

        fun open(mgr: UsbManager, dev: UsbDevice): RawScsiDevice {
            var found: UsbInterface? = null
            var inEp: UsbEndpoint? = null
            var outEp: UsbEndpoint? = null
            for (i in 0 until dev.interfaceCount) {
                val intf = dev.getInterface(i)
                if (intf.interfaceClass != UsbConstants.USB_CLASS_MASS_STORAGE) continue
                if (intf.interfaceSubclass != 6 || intf.interfaceProtocol != 80) continue
                var ein: UsbEndpoint? = null
                var eout: UsbEndpoint? = null
                for (e in 0 until intf.endpointCount) {
                    val ep = intf.getEndpoint(e)
                    if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
                    if (ep.direction == UsbConstants.USB_DIR_IN) ein = ep else eout = ep
                }
                if (ein != null && eout != null) { found = intf; inEp = ein; outEp = eout; break }
            }
            if (found == null || inEp == null || outEp == null) throw AcornException(R.string.err_no_block)

            val conn = mgr.openDevice(dev) ?: throw AcornException(R.string.err_no_device)
            if (!conn.claimInterface(found, true)) {
                conn.close()
                throw IOException("Cannot claim USB interface")
            }
            val d = RawScsiDevice(conn, found, inEp, outEp)
            try {
                d.init()
            } catch (e: Throwable) {
                d.close()
                throw e
            }
            return d
        }
    }

    // ───────────────────────── Bulk-Only Transport ─────────────────────────

    private fun clearHalt(ep: UsbEndpoint) {
        conn.controlTransfer(0x02, 0x01, 0, ep.address, null, 0, 1000)
    }

    /** Executes one SCSI command. Returns CSW status (0 = good). */
    private fun execute(cb: ByteArray, dataLen: Int, dirIn: Boolean, data: ByteArray?, off: Int): Int {
        val cbw = ByteArray(31)
        ByteBuffer.wrap(cbw).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(CBW_SIGNATURE)
            putInt(++tag)
            putInt(dataLen)
            put(if (dirIn) 0x80.toByte() else 0)
            put(0)                       // LUN 0
            put(cb.size.toByte())
            put(cb)
        }
        if (conn.bulkTransfer(epOut, cbw, 0, cbw.size, TIMEOUT_MS) != cbw.size) {
            clearHalt(epOut)
            throw IOException("USB: command block transfer failed")
        }

        var stalled = false
        if (dataLen > 0 && data != null) {
            var done = 0
            while (done < dataLen) {
                val n = minOf(CHUNK, dataLen - done)
                val r = conn.bulkTransfer(if (dirIn) epIn else epOut, data, off + done, n, TIMEOUT_MS)
                if (r <= 0) {
                    clearHalt(if (dirIn) epIn else epOut)
                    stalled = true
                    break
                }
                done += r
            }
        }

        val csw = ByteArray(13)
        var r = conn.bulkTransfer(epIn, csw, 0, csw.size, TIMEOUT_MS)
        if (r != csw.size) {
            clearHalt(epIn)
            r = conn.bulkTransfer(epIn, csw, 0, csw.size, TIMEOUT_MS)
        }
        if (r != csw.size) throw IOException("USB: no status from device")
        val bb = ByteBuffer.wrap(csw).order(ByteOrder.LITTLE_ENDIAN)
        if (bb.getInt(0) != CSW_SIGNATURE) throw IOException("USB: bad status signature")
        val status = csw[12].toInt() and 0xFF
        if (stalled && status == 0) return 1
        return status
    }

    private fun requestSense(): String {
        return try {
            val cb = ByteArray(6)
            cb[0] = 0x03
            cb[4] = 18
            val buf = ByteArray(18)
            if (execute(cb, 18, true, buf, 0) == 0) {
                String.format("sense %02X/%02X/%02X", buf[2].toInt() and 0x0F, buf[12].toInt() and 0xFF, buf[13].toInt() and 0xFF)
            } else "sense n/a"
        } catch (e: IOException) {
            "sense n/a"
        }
    }

    private fun init() {
        // TEST UNIT READY until the medium answers (clears UNIT ATTENTION too)
        for (i in 0 until 10) {
            try {
                if (execute(ByteArray(6), 0, true, null, 0) == 0) break
                requestSense()
            } catch (e: IOException) {
                // retry
            }
            Thread.sleep(300)
        }
        readCapacity()
    }

    private fun readCapacity() {
        val buf = ByteArray(8)
        val cb = ByteArray(10)
        cb[0] = 0x25
        if (execute(cb, 8, true, buf, 0) != 0) throw IOException("READ CAPACITY failed (${requestSense()})")
        val bb = ByteBuffer.wrap(buf) // big endian
        val last = bb.int.toLong() and 0xFFFFFFFFL
        val len = bb.int
        if (last == 0xFFFFFFFFL) {
            val cb16 = ByteArray(16)
            cb16[0] = 0x9E.toByte()
            cb16[1] = 0x10
            cb16[13] = 32
            val b16 = ByteArray(32)
            if (execute(cb16, 32, true, b16, 0) != 0) throw IOException("READ CAPACITY(16) failed")
            val w = ByteBuffer.wrap(b16)
            blocks = w.long + 1
            blockSize = w.int
        } else {
            blocks = last + 1
            blockSize = len
        }
        if (blockSize <= 0 || blocks <= 0) throw IOException("Invalid drive capacity")
    }

    /** Writes [length] bytes (multiple of blockSize) from [data] starting at block [block]. */
    fun write(block: Long, data: ByteArray, length: Int) {
        require(length % blockSize == 0)
        var done = 0
        var lba = block
        while (done < length) {
            val cnt = minOf((length - done) / blockSize, 0xFFFF)
            if (lba + cnt > 0xFFFFFFFFL) throw AcornException(R.string.err_too_big)
            val cb = ByteArray(10)
            cb[0] = 0x2A
            cb[2] = (lba shr 24).toByte()
            cb[3] = (lba shr 16).toByte()
            cb[4] = (lba shr 8).toByte()
            cb[5] = lba.toByte()
            cb[7] = (cnt shr 8).toByte()
            cb[8] = cnt.toByte()
            val st = execute(cb, cnt * blockSize, false, data, done)
            if (st != 0) throw IOException("SCSI WRITE failed at block $lba (${requestSense()})")
            done += cnt * blockSize
            lba += cnt
        }
    }

    /** Reads [length] bytes (multiple of blockSize) starting at block [block] into [data]. */
    fun read(block: Long, data: ByteArray, length: Int) {
        require(length % blockSize == 0)
        var done = 0
        var lba = block
        while (done < length) {
            val cnt = minOf((length - done) / blockSize, 0xFFFF)
            if (lba + cnt > 0xFFFFFFFFL) throw IOException("Block address out of range")
            val cb = ByteArray(10)
            cb[0] = 0x28
            cb[2] = (lba shr 24).toByte()
            cb[3] = (lba shr 16).toByte()
            cb[4] = (lba shr 8).toByte()
            cb[5] = lba.toByte()
            cb[7] = (cnt shr 8).toByte()
            cb[8] = cnt.toByte()
            val st = execute(cb, cnt * blockSize, true, data, done)
            if (st != 0) throw IOException("SCSI READ failed at block $lba (${requestSense()})")
            done += cnt * blockSize
            lba += cnt
        }
    }

    /** SYNCHRONIZE CACHE(10): flush the drive's write cache. */
    fun sync() {
        try {
            val cb = ByteArray(10)
            cb[0] = 0x35
            execute(cb, 0, false, null, 0)
        } catch (e: IOException) {
            // not supported by some drives
        }
    }

    override fun close() {
        runCatching { conn.releaseInterface(usbIf) }
        runCatching { conn.close() }
    }
}

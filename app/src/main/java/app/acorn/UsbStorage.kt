package app.acorn

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import me.jahnen.libaums.core.UsbMassStorageDevice
import me.jahnen.libaums.core.fs.UsbFile
import me.jahnen.libaums.core.fs.UsbFileInputStream
import me.jahnen.libaums.core.fs.UsbFileOutputStream
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.InputStream
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.nio.ByteBuffer

/** Thin wrapper over libaums: device discovery, permission, capacity, re-mount of FAT32 partition. */
class UsbStorage(private val ctx: Context) {

    companion object {
        const val ACTION_PERMISSION = "app.acorn.USB_PERMISSION"
    }

    private val usb = ctx.getSystemService(Context.USB_SERVICE) as UsbManager

    fun devices(): List<UsbMassStorageDevice> =
        try { UsbMassStorageDevice.getMassStorageDevices(ctx).toList() } catch (e: Exception) { emptyList() }

    fun find(id: String): UsbMassStorageDevice? = devices().firstOrNull { it.usbDevice.deviceName == id }

    fun hasPermission(d: UsbDevice): Boolean = usb.hasPermission(d)

    fun requestPermission(d: UsbDevice) {
        val intent = Intent(ACTION_PERMISSION).setPackage(ctx.packageName)
        val pi = PendingIntent.getBroadcast(
            ctx, 0, intent, PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        usb.requestPermission(d, pi)
    }

    /** Raw capacity in bytes (opens and closes the device). */
    fun capacity(id: String): Long? {
        val dev = find(id) ?: return null
        return try {
            dev.init()
            RawBlockDevice.of(dev)?.let { it.blocks * it.blockSize }
        } catch (e: Exception) {
            null
        } finally {
            runCatching { dev.close() }
        }
    }

    /**
     * Re-opens the drive after raw writing so libaums re-reads the partition table
     * and mounts the first FAT32 partition (COREELEC).
     */
    suspend fun mount(id: String): MountedDrive = withContext(Dispatchers.IO) {
        repeat(8) {
            val dev = find(id) ?: devices().singleOrNull()
            if (dev != null) {
                try {
                    dev.init()
                    val parts = dev.partitions
                    val part = parts.firstOrNull {
                        runCatching { it.fileSystem.volumeLabel.equals("COREELEC", true) }.getOrDefault(false)
                    } ?: parts.firstOrNull()
                    if (part != null) {
                        return@withContext MountedDrive(dev, part.fileSystem.rootDirectory)
                    }
                    dev.close()
                } catch (e: Exception) {
                    runCatching { dev.close() }
                }
            }
            delay(1000)
        }
        throw AcornException(R.string.err_mount)
    }
}

/** The mounted COREELEC FAT32 partition. */
class MountedDrive(private val device: UsbMassStorageDevice, private val root: UsbFile) : Closeable {

    private fun deviceTrees(): UsbFile? =
        root.listFiles().firstOrNull { it.isDirectory && it.name.equals("device_trees", true) }

    fun dtbNames(): List<String> =
        deviceTrees()?.listFiles()
            ?.filter { !it.isDirectory && !it.name.startsWith(".") && it.name.endsWith(".dtb", true) }
            ?.map { it.name }
            ?.sortedBy { it.lowercase() }
            ?: emptyList()

    /** Copies device_trees/<name> to the partition root as dtb.img (overwriting). */
    fun installDtb(name: String) {
        val src = deviceTrees()?.listFiles()?.firstOrNull { it.name == name }
            ?: throw java.io.FileNotFoundException(name)
        UsbFileInputStream(src).use { input -> replaceInRoot("dtb.img", input, src.length) }
    }

    fun installRemote(data: ByteArray) {
        replaceInRoot("remote.conf", ByteArrayInputStream(data), data.size.toLong())
    }

    private fun replaceInRoot(target: String, input: InputStream, size: Long) {
        root.listFiles().firstOrNull { it.name.equals(target, true) && !it.isDirectory }?.delete()
        val file = root.createFile(target)
        if (size > 0) file.length = size
        UsbFileOutputStream(file).use { out -> input.copyTo(out, 32 * 1024) }
        runCatching { root.flush() }
    }

    override fun close() {
        runCatching { root.flush() }
        runCatching { device.close() }
    }
}

/**
 * Raw (whole-disk, LUN 0) block access to a libaums device.
 * libaums keeps its SCSI block device private, so it is reached via reflection
 * after UsbMassStorageDevice.init(). Offsets are in blocks, buffers must be block-aligned.
 */
class RawBlockDevice private constructor(private val drv: Any) {

    private fun method(name: String, vararg types: Class<*>): Method =
        drv.javaClass.getMethod(name, *types).also { it.isAccessible = true }

    private val mBlockSize = method("getBlockSize")
    private val mBlocks = method("getBlocks")
    private val mWrite = method("write", java.lang.Long.TYPE, ByteBuffer::class.java)

    val blockSize: Int get() = (mBlockSize.invoke(drv) as Number).toInt()
    val blocks: Long get() = (mBlocks.invoke(drv) as Number).toLong()

    fun write(block: Long, buffer: ByteBuffer) {
        try {
            mWrite.invoke(drv, block, buffer)
        } catch (e: InvocationTargetException) {
            throw e.targetException ?: e
        }
    }

    companion object {
        private fun looksLikeBlockDevice(o: Any?): Boolean {
            if (o == null || o is Collection<*> || o is Map<*, *>) return false
            val names = o.javaClass.methods.map { it.name }
            return "getBlockSize" in names && "getBlocks" in names && "write" in names
        }

        fun of(device: UsbMassStorageDevice): RawBlockDevice? {
            var cls: Class<*>? = device.javaClass
            while (cls != null && cls != Any::class.java) {
                for (f in cls.declaredFields) {
                    if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                    val v = try { f.isAccessible = true; f.get(device) } catch (e: Exception) { null }
                    val candidate: Any? = when {
                        v is Map<*, *> -> v.values.firstOrNull()
                        else -> v
                    }
                    if (looksLikeBlockDevice(candidate)) return RawBlockDevice(candidate!!)
                }
                cls = cls.superclass
            }
            return null
        }
    }
}

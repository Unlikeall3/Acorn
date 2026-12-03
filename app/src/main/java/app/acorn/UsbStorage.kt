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
import java.io.IOException
import java.io.InputStream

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

    /** Opens the drive for raw SCSI access (needs USB permission). */
    fun openRaw(id: String): RawScsiDevice {
        val dev = usb.deviceList.values.firstOrNull { it.deviceName == id }
            ?: throw AcornException(R.string.err_no_device)
        return RawScsiDevice.open(usb, dev)
    }

    /** Raw capacity in bytes (opens and closes the device). */
    fun capacity(id: String): Long? = try {
        openRaw(id).use { it.blocks * it.blockSize }
    } catch (e: Exception) {
        null
    }

    /**
     * Re-opens the drive after raw writing and mounts the COREELEC FAT32 partition.
     * First tries libaums; if that fails, falls back to the built-in FAT32 driver.
     */
    suspend fun mount(id: String): DriveFs = withContext(Dispatchers.IO) {
        delay(1500) // let the drive settle after the last write
        var libErr = "no partition found"
        repeat(2) {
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
                } catch (e: Throwable) {
                    libErr = e.toString()
                    runCatching { dev.close() }
                }
            } else {
                libErr = "device not found"
            }
            delay(1000)
        }

        var nativeErr = ""
        repeat(3) {
            try {
                val raw = openRaw(id)
                try {
                    return@withContext Fat32Drive.open(raw)
                } catch (e: Throwable) {
                    runCatching { raw.close() }
                    throw e
                }
            } catch (e: Throwable) {
                nativeErr = e.toString()
            }
            delay(1000)
        }
        throw IOException(ctx.getString(R.string.err_mount) + "\n\nlibaums: $libErr\nbuilt-in: $nativeErr")
    }
}

/** The mounted COREELEC FAT32 partition. */
class MountedDrive(private val device: UsbMassStorageDevice, private val root: UsbFile) : DriveFs {

    private fun deviceTrees(): UsbFile? =
        root.listFiles().firstOrNull { it.isDirectory && it.name.equals("device_trees", true) }

    override fun dtbNames(): List<String> =
        deviceTrees()?.listFiles()
            ?.filter { !it.isDirectory && !it.name.startsWith(".") && it.name.endsWith(".dtb", true) }
            ?.map { it.name }
            ?.sortedBy { it.lowercase() }
            ?: emptyList()

    /** Copies device_trees/<name> to the partition root as dtb.img (overwriting). */
    override fun installDtb(name: String) {
        val src = deviceTrees()?.listFiles()?.firstOrNull { it.name == name }
            ?: throw java.io.FileNotFoundException(name)
        UsbFileInputStream(src).use { input -> replaceInRoot("dtb.img", input, src.length) }
    }

    override fun installRemote(data: ByteArray) {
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


package app.acorn

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.IOException

/** Localizable error: resolved to text in the ViewModel. */
class AcornException(val resId: Int, val args: List<Any> = emptyList()) : IOException()

data class UsbDriveInfo(
    val id: String,
    val title: String,
    val details: String,
    val hasPermission: Boolean,
    val capacityBytes: Long?,
)

data class ImageSource(val uri: Uri, val name: String, val size: Long) {
    companion object {
        fun fromUri(ctx: Context, uri: Uri): ImageSource {
            var name = uri.lastPathSegment?.substringAfterLast('/') ?: "image"
            var size = -1L
            if (uri.scheme == "content") {
                runCatching {
                    ctx.contentResolver.query(
                        uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null
                    )?.use { c ->
                        if (c.moveToFirst()) {
                            val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            val si = c.getColumnIndex(OpenableColumns.SIZE)
                            if (ni >= 0 && !c.isNull(ni)) name = c.getString(ni)
                            if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                        }
                    }
                }
            } else {
                uri.path?.let { File(it) }?.let { name = it.name; size = it.length() }
            }
            return ImageSource(uri, name, size)
        }
    }
}

data class CoreElecAsset(
    val name: String,
    val url: String,
    val size: Long,
    val branch: String,
    val release: String,
    val prerelease: Boolean,
)

data class RemoteEntry(val path: String, val url: String) {
    val label: String get() = path.removeSuffix(".conf")
}

class RemoteChoice(val name: String, val data: ByteArray)

data class WriteProgress(
    val fraction: Float = 0f,
    val bytesWritten: Long = 0,
    val speedBps: Double = 0.0,
    val etaSeconds: Long = -1,
)

data class DownloadState(val name: String, val done: Long, val total: Long)

enum class Phase { Idle, Writing, Mounting, PickDtb, Finalizing }

sealed interface Loadable<out T> {
    data object Idle : Loadable<Nothing>
    data object Loading : Loadable<Nothing>
    data class Ready<T>(val value: T) : Loadable<T>
    data class Failed(val message: String) : Loadable<Nothing>
}

data class UiState(
    val devices: List<UsbDriveInfo> = emptyList(),
    val selectedId: String? = null,
    val image: ImageSource? = null,
    val remote: RemoteChoice? = null,
    val phase: Phase = Phase.Idle,
    val progress: WriteProgress = WriteProgress(),
    val showWarning: Boolean = false,
    val showBrowser: Boolean = false,
    val dtbNames: List<String> = emptyList(),
    val showDownloads: Boolean = false,
    val releases: Loadable<List<CoreElecAsset>> = Loadable.Idle,
    val download: DownloadState? = null,
    val showRemotes: Boolean = false,
    val remotes: Loadable<List<RemoteEntry>> = Loadable.Idle,
    val remoteBusy: Boolean = false,
    val resultMessage: String? = null,
    val errorMessage: String? = null,
) {
    val selected: UsbDriveInfo? get() = devices.firstOrNull { it.id == selectedId }
    val busy: Boolean get() = phase != Phase.Idle
    val canWrite: Boolean
        get() = selected?.hasPermission == true && image != null && phase == Phase.Idle
}

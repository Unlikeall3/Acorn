package app.acorn

import android.app.Application
import android.net.Uri
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class AcornViewModel(app: Application) : AndroidViewModel(app) {

    private val usb = UsbStorage(app)
    private val writer = ImageWriter(app)
    private val repo = CoreElecRepository(app.cacheDir)

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var job: Job? = null
    private var dlJob: Job? = null
    private var mounted: DriveFs? = null
    private val capacities = HashMap<String, Long>()
    private val probed = HashSet<String>()

    private fun str(@StringRes id: Int, vararg args: Any): String = getApplication<Application>().getString(id, *args)

    private fun Throwable.text(): String =
        if (this is AcornException) str(resId, *args.toTypedArray()) else (message ?: javaClass.simpleName)

    // ───────────────────────── USB devices ─────────────────────────

    fun refreshDevices() {
        val found = usb.devices()
        val present = found.map { it.usbDevice.deviceName }.toSet()
        capacities.keys.retainAll(present)
        probed.retainAll(present)

        val infos = found.map { d ->
            val u = d.usbDevice
            val name = runCatching { u.productName }.getOrNull()
            val vendor = runCatching { u.manufacturerName }.getOrNull()
            UsbDriveInfo(
                id = u.deviceName,
                title = listOfNotNull(vendor, name).joinToString(" ").ifBlank { "USB drive" },
                details = String.format("%04X:%04X", u.vendorId, u.productId),
                hasPermission = usb.hasPermission(u),
                capacityBytes = capacities[u.deviceName],
            )
        }
        _state.update { s ->
            var sel = s.selectedId?.takeIf { it in present }
            if (sel == null && infos.size == 1 && !s.busy) sel = infos[0].id
            s.copy(devices = infos, selectedId = sel)
        }
        val s = _state.value
        val sel = s.selected
        if (sel != null && sel.hasPermission && !s.busy) probe(sel.id)
        else if (sel != null && !sel.hasPermission && !s.busy && sel.id !in probed) {
            // auto-select on attach: ask for permission once
            probed.add(sel.id)
            usb.find(sel.id)?.let { usb.requestPermission(it.usbDevice) }
        }
    }

    fun onPermissionResult(granted: Boolean) {
        refreshDevices()
        if (!granted) _state.update { it.copy(errorMessage = str(R.string.permission_denied)) }
    }

    fun selectDevice(id: String) {
        if (_state.value.busy) return
        _state.update { it.copy(selectedId = id) }
        val d = _state.value.devices.firstOrNull { it.id == id } ?: return
        if (!d.hasPermission) usb.find(id)?.let { usb.requestPermission(it.usbDevice) } else probe(id)
    }

    private fun probe(id: String) {
        if (capacities.containsKey(id) || !probed.add(id)) return
        viewModelScope.launch(Dispatchers.IO) {
            val c = usb.capacity(id)
            if (c != null) capacities[id] = c
            withContext(Dispatchers.Main) { refreshDevices() }
        }
    }

    // ───────────────────────── Image source ─────────────────────────

    fun setImage(uri: Uri) {
        _state.update { it.copy(image = ImageSource.fromUri(getApplication(), uri)) }
    }

    fun openBrowser() = _state.update { it.copy(showBrowser = true) }

    fun closeBrowser() = _state.update { it.copy(showBrowser = false) }

    fun pickFromBrowser(f: File) {
        _state.update { it.copy(showBrowser = false, image = ImageSource.fromUri(getApplication(), Uri.fromFile(f))) }
    }

    fun clearImage() = _state.update { it.copy(image = null) }

    // ───────────────────────── CoreELEC download ─────────────────────────

    fun openDownloads() {
        _state.update { it.copy(showDownloads = true) }
        if (_state.value.releases !is Loadable.Ready) loadReleases()
    }

    fun closeDownloads() = _state.update { it.copy(showDownloads = false) }

    fun loadReleases() {
        _state.update { it.copy(releases = Loadable.Loading) }
        viewModelScope.launch {
            try {
                val list = repo.loadAssets()
                _state.update { it.copy(releases = Loadable.Ready(list)) }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                _state.update { it.copy(releases = Loadable.Failed(t.text())) }
            }
        }
    }

    fun downloadAsset(a: CoreElecAsset) {
        _state.update { it.copy(download = DownloadState(a.name, 0, a.size)) }
        dlJob = viewModelScope.launch {
            try {
                val f = repo.downloadFile(a.url, a.name) { d, t ->
                    _state.update { it.copy(download = DownloadState(a.name, d, if (t > 0) t else a.size)) }
                }
                _state.update {
                    it.copy(
                        download = null,
                        showDownloads = false,
                        image = ImageSource.fromUri(getApplication(), Uri.fromFile(f)),
                    )
                }
            } catch (e: CancellationException) {
                _state.update { it.copy(download = null) }
                throw e
            } catch (t: Throwable) {
                _state.update { it.copy(download = null, errorMessage = t.text()) }
            }
        }
    }

    fun cancelDownload() { dlJob?.cancel() }

    // ───────────────────────── Remotes ─────────────────────────

    fun openRemotes() {
        _state.update { it.copy(showRemotes = true) }
        if (_state.value.remotes !is Loadable.Ready) loadRemotes()
    }

    fun closeRemotes() = _state.update { it.copy(showRemotes = false) }

    fun loadRemotes() {
        _state.update { it.copy(remotes = Loadable.Loading) }
        viewModelScope.launch {
            try {
                val list = repo.loadRemotes()
                _state.update { it.copy(remotes = Loadable.Ready(list)) }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                _state.update { it.copy(remotes = Loadable.Failed(t.text())) }
            }
        }
    }

    fun chooseRemote(e: RemoteEntry?) {
        if (e == null) {
            _state.update { it.copy(remote = null, showRemotes = false) }
            return
        }
        _state.update { it.copy(remoteBusy = true) }
        viewModelScope.launch {
            try {
                val data = repo.downloadBytes(e.url)
                _state.update { it.copy(remote = RemoteChoice(e.label, data), showRemotes = false, remoteBusy = false) }
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                _state.update { it.copy(remoteBusy = false, errorMessage = t.text()) }
            }
        }
    }

    // ───────────────────────── Write flow ─────────────────────────

    fun requestWrite() {
        if (_state.value.canWrite) _state.update { it.copy(showWarning = true) }
    }

    fun dismissWarning() = _state.update { it.copy(showWarning = false) }

    fun cancelWrite() { job?.cancel() }

    private suspend fun writeImage(id: String, img: ImageSource) {
        val dev = withContext(Dispatchers.IO) { usb.openRaw(id) }
        try {
            writer.write(img, dev) { p -> _state.update { it.copy(progress = p) } }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { runCatching { dev.close() } }
        }
    }

    fun confirmWrite() {
        val s = _state.value
        val id = s.selectedId ?: return
        val img = s.image ?: return
        _state.update {
            it.copy(
                showWarning = false, phase = Phase.Writing, progress = WriteProgress(),
                errorMessage = null, resultMessage = null,
            )
        }
        job = viewModelScope.launch {
            try {
                writeImage(id, img)
                _state.update { it.copy(phase = Phase.Mounting) }
                val m = usb.mount(id)
                mounted = m
                val names = withContext(Dispatchers.IO) { m.dtbNames() }
                if (names.isEmpty()) finish(null)
                else _state.update { it.copy(phase = Phase.PickDtb, dtbNames = names) }
            } catch (e: CancellationException) {
                closeMounted()
                _state.update { it.copy(phase = Phase.Idle, errorMessage = str(R.string.cancelled)) }
                throw e
            } catch (t: Throwable) {
                closeMounted()
                _state.update { it.copy(phase = Phase.Idle, errorMessage = t.text()) }
            }
        }
    }

    /** Called from the DTB dialog; null = skip. */
    fun chooseDtb(name: String?) {
        job = viewModelScope.launch { finish(name) }
    }

    private suspend fun finish(dtb: String?) {
        val m = mounted ?: return
        _state.update { it.copy(phase = Phase.Finalizing) }
        try {
            val remote = _state.value.remote
            withContext(Dispatchers.IO) {
                if (dtb != null) m.installDtb(dtb)
                if (remote != null) m.installRemote(remote.data)
            }
            withContext(NonCancellable + Dispatchers.IO) { m.close() }
            mounted = null

            val img = _state.value.image
            val downloaded = img != null && img.uri.scheme == "file"
            if (downloaded) img?.uri?.path?.let { File(it).delete() }

            val sb = StringBuilder(str(R.string.done_text)).append("\n\n")
            sb.append(if (dtb != null) str(R.string.done_dtb, dtb) else str(R.string.done_nodtb))
            if (remote != null) sb.append("\n").append(str(R.string.done_remote))
            sb.append("\n\n").append(str(R.string.done_dovi))
            _state.update {
                it.copy(
                    phase = Phase.Idle, dtbNames = emptyList(), resultMessage = sb.toString(),
                    image = if (downloaded) null else it.image,
                )
            }
        } catch (t: Throwable) {
            closeMounted()
            _state.update {
                it.copy(
                    phase = Phase.Idle, dtbNames = emptyList(),
                    errorMessage = if (t is CancellationException) str(R.string.cancelled) else t.text(),
                )
            }
            if (t is CancellationException) throw t
        }
    }

    private fun closeMounted() {
        val m = mounted ?: return
        mounted = null
        viewModelScope.launch(NonCancellable + Dispatchers.IO) { m.close() }
    }

    fun dismissMessages() = _state.update { it.copy(resultMessage = null, errorMessage = null) }

    override fun onCleared() {
        mounted?.let { runCatching { it.close() } }
        super.onCleared()
    }
}

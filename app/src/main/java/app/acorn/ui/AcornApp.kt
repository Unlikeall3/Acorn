@file:OptIn(ExperimentalMaterial3Api::class)

package app.acorn.ui

import android.content.Context
import android.os.Environment
import androidx.annotation.StringRes
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.platform.LocalContext
import java.io.File
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SettingsRemote
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.acorn.AcornViewModel
import app.acorn.CoreElecAsset
import app.acorn.Loadable
import app.acorn.Phase
import app.acorn.R
import app.acorn.RemoteEntry
import app.acorn.UiState
import app.acorn.formatEta
import app.acorn.formatSize

@Composable
fun AcornApp(vm: AcornViewModel, onPickFile: () -> Unit, onRequestStorage: () -> Unit) {
    val s by vm.state.collectAsState()
    AcornTheme {
        Scaffold(
            topBar = {
                CenterAlignedTopAppBar(title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Image(painterResource(R.drawable.ic_acorn), null, Modifier.size(44.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.app_name), fontWeight = FontWeight.Bold)
                    }
                })
            },
        ) { pad ->
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(pad)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Text(
                    stringResource(R.string.tagline),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                SectionCard(R.string.step_drive) { DriveSection(s, vm) }
                SectionCard(R.string.step_image) { ImageSection(s, vm, onPickFile) }
                SectionCard(R.string.step_remote) { RemoteSection(s, vm) }
                Button(
                    onClick = { vm.requestWrite() },
                    enabled = s.canWrite,
                    modifier = Modifier.fillMaxWidth().height(56.dp),
                ) {
                    Icon(Icons.Default.Usb, null)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.write))
                }
                Spacer(Modifier.height(12.dp))
            }
        }

        if (s.showWarning) WarningDialog(s, vm)
        if (s.showBrowser) FileBrowserDialog(vm, onRequestStorage)
        if (s.showDownloads) DownloadDialog(s, vm)
        if (s.showRemotes) RemoteDialog(s, vm)
        if (s.phase == Phase.Writing || s.phase == Phase.Mounting || s.phase == Phase.Finalizing) ProgressDialog(s, vm)
        if (s.phase == Phase.PickDtb) DtbDialog(s, vm)
        s.resultMessage?.let { MessageDialog(R.string.done_title, it) { vm.dismissMessages() } }
        s.errorMessage?.let { MessageDialog(R.string.error_title, it) { vm.dismissMessages() } }
    }
}

// ───────────────────────── Sections ─────────────────────────

@Composable
private fun SectionCard(@StringRes title: Int, content: @Composable ColumnScope.() -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
        ),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                stringResource(title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
            )
            content()
        }
    }
}

@Composable
private fun DriveSection(s: UiState, vm: AcornViewModel) {
    if (s.devices.isEmpty()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.Usb, null, tint = MaterialTheme.colorScheme.outline)
            Spacer(Modifier.width(12.dp))
            Text(stringResource(R.string.no_drive), style = MaterialTheme.typography.bodyMedium)
        }
        return
    }
    s.devices.forEach { d ->
        Row(
            Modifier
                .fillMaxWidth()
                .clickable(enabled = !s.busy) { vm.selectDevice(d.id) }
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected = d.id == s.selectedId, onClick = null)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(d.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    listOfNotNull(d.capacityBytes?.let { formatSize(it) }, d.details).joinToString(" • "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (!d.hasPermission) {
                TextButton(onClick = { vm.selectDevice(d.id) }) { Text(stringResource(R.string.grant_access)) }
            }
        }
    }
}

@Composable
private fun ImageSection(s: UiState, vm: AcornViewModel, onPickFile: () -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = onPickFile, modifier = Modifier.weight(1f), enabled = !s.busy) {
            Icon(Icons.Default.FolderOpen, null)
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.choose_file), maxLines = 1)
        }
        FilledTonalButton(onClick = { vm.openDownloads() }, modifier = Modifier.weight(1f), enabled = !s.busy) {
            Icon(Icons.Default.Download, null)
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.download_coreelec), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    val img = s.image
    if (img == null) {
        Text(stringResource(R.string.no_image), style = MaterialTheme.typography.bodyMedium)
        Text(
            stringResource(R.string.supported_formats),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    } else {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(img.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(formatSize(img.size), style = MaterialTheme.typography.bodySmall)
            }
            IconButton(onClick = { vm.clearImage() }, enabled = !s.busy) {
                Icon(Icons.Default.Close, stringResource(R.string.clear))
            }
        }
    }
}

@Composable
private fun RemoteSection(s: UiState, vm: AcornViewModel) {
    OutlinedButton(onClick = { vm.openRemotes() }, enabled = !s.busy, modifier = Modifier.fillMaxWidth()) {
        Icon(Icons.Default.SettingsRemote, null)
        Spacer(Modifier.width(6.dp))
        Text(stringResource(R.string.choose_remote))
    }
    val r = s.remote
    if (r == null) {
        Text(
            stringResource(R.string.remote_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    } else {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(r.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            IconButton(onClick = { vm.chooseRemote(null) }, enabled = !s.busy) {
                Icon(Icons.Default.Close, stringResource(R.string.clear))
            }
        }
    }
}

// ───────────────────────── Dialogs ─────────────────────────

@Composable
private fun WarningDialog(s: UiState, vm: AcornViewModel) {
    AlertDialog(
        onDismissRequest = { vm.dismissWarning() },
        title = { Text(stringResource(R.string.warn_title)) },
        text = {
            Text(
                stringResource(
                    R.string.warn_text,
                    s.selected?.let { "${it.title} (${it.capacityBytes?.let { c -> formatSize(c) } ?: it.details})" } ?: "",
                    s.image?.name ?: "",
                )
            )
        },
        confirmButton = {
            TextButton(onClick = { vm.confirmWrite() }) {
                Text(stringResource(R.string.warn_confirm), color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = { TextButton(onClick = { vm.dismissWarning() }) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun ProgressDialog(s: UiState, vm: AcornViewModel) {
    val title = when (s.phase) {
        Phase.Writing -> R.string.writing
        Phase.Mounting -> R.string.mounting
        else -> R.string.finalizing
    }
    AlertDialog(
        onDismissRequest = {},
        title = { Text(stringResource(title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (s.phase == Phase.Writing) {
                    val p = s.progress
                    if (p.fraction > 0f) LinearProgressIndicator(progress = { p.fraction }, modifier = Modifier.fillMaxWidth())
                    else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text(
                        stringResource(
                            R.string.progress_line,
                            (p.fraction * 100).toInt(),
                            formatSize(p.speedBps.toLong()),
                            formatEta(p.etaSeconds, stringResource(R.string.eta_unknown)),
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        stringResource(R.string.keep_open),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            if (s.phase == Phase.Writing) {
                TextButton(onClick = { vm.cancelWrite() }) { Text(stringResource(R.string.cancel)) }
            }
        },
    )
}

@Composable
private fun MessageDialog(@StringRes title: Int, text: String, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(title)) },
        text = { Text(text) },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.ok)) } },
    )
}

@Composable
private fun DtbDialog(s: UiState, vm: AcornViewModel) {
    var query by remember { mutableStateOf("") }
    val filtered = remember(s.dtbNames, query) {
        val q = query.trim()
        if (q.isEmpty()) s.dtbNames else s.dtbNames.filter { it.contains(q, ignoreCase = true) }
    }
    AlertDialog(
        onDismissRequest = {},
        title = { Text(stringResource(R.string.dtb_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.dtb_hint), style = MaterialTheme.typography.bodySmall)
                SearchField(query) { query = it }
                if (filtered.isEmpty()) {
                    Text(stringResource(R.string.nothing_found), style = MaterialTheme.typography.bodyMedium)
                }
                LazyColumn(Modifier.heightIn(max = 320.dp)) {
                    items(filtered, key = { it }) { name ->
                        ListItem(
                            headlineContent = { Text(name, style = MaterialTheme.typography.bodyMedium) },
                            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                            modifier = Modifier.clickable { vm.chooseDtb(name) },
                        )
                        HorizontalDivider()
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = { vm.chooseDtb(null) }) { Text(stringResource(R.string.skip)) } },
    )
}

@Composable
private fun SearchField(value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        singleLine = true,
        leadingIcon = { Icon(Icons.Default.Search, null) },
        placeholder = { Text(stringResource(R.string.search_hint)) },
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun <T> LoadableContent(state: Loadable<T>, onRetry: () -> Unit, ready: @Composable (T) -> Unit) {
    when (state) {
        is Loadable.Idle, is Loadable.Loading -> Row(
            Modifier.fillMaxWidth().padding(24.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CircularProgressIndicator(Modifier.size(28.dp))
            Spacer(Modifier.width(12.dp))
            Text(stringResource(R.string.dl_loading))
        }
        is Loadable.Failed -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.dl_failed, state.message), color = MaterialTheme.colorScheme.error)
            TextButton(onClick = onRetry) { Text(stringResource(R.string.retry)) }
        }
        is Loadable.Ready -> ready(state.value)
    }
}

@Composable
private fun DownloadDialog(s: UiState, vm: AcornViewModel) {
    val dl = s.download
    AlertDialog(
        onDismissRequest = { if (dl == null) vm.closeDownloads() },
        title = { Text(stringResource(R.string.dl_title)) },
        text = {
            if (dl != null) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.dl_downloading, dl.name), style = MaterialTheme.typography.bodyMedium)
                    if (dl.total > 0) {
                        LinearProgressIndicator(
                            progress = { (dl.done.toFloat() / dl.total).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text("${formatSize(dl.done)} / ${formatSize(dl.total)}", style = MaterialTheme.typography.bodySmall)
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text(formatSize(dl.done), style = MaterialTheme.typography.bodySmall)
                    }
                }
            } else {
                LoadableContent(s.releases, onRetry = { vm.loadReleases() }) { assets ->
                    ReleaseList(assets) { vm.downloadAsset(it) }
                }
            }
        },
        confirmButton = {
            if (dl != null) TextButton(onClick = { vm.cancelDownload() }) { Text(stringResource(R.string.cancel)) }
            else TextButton(onClick = { vm.closeDownloads() }) { Text(stringResource(R.string.close)) }
        },
    )
}

@Composable
private fun ReleaseList(assets: List<CoreElecAsset>, onPick: (CoreElecAsset) -> Unit) {
    val branches = remember(assets) { assets.map { it.branch }.distinct().sorted() }
    var branch by remember(branches) { mutableStateOf(branches.firstOrNull() ?: "") }
    val items = remember(assets, branch) { assets.filter { it.branch == branch } }
    val pre = stringResource(R.string.dl_prerelease)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            branches.forEach { b ->
                FilterChip(selected = b == branch, onClick = { branch = b }, label = { Text(b) })
            }
        }
        LazyColumn(Modifier.heightIn(max = 340.dp)) {
            items(items, key = { it.url }) { a ->
                ListItem(
                    headlineContent = { Text(a.name, style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis) },
                    supportingContent = {
                        Text(
                            listOfNotNull(
                                a.release.ifBlank { null },
                                if (a.size > 0) formatSize(a.size) else null,
                                if (a.prerelease) pre else null,
                            ).joinToString(" • ")
                        )
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.clickable { onPick(a) },
                )
                HorizontalDivider()
            }
        }
    }
}

@Composable
private fun RemoteDialog(s: UiState, vm: AcornViewModel) {
    var query by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = { if (!s.remoteBusy) vm.closeRemotes() },
        title = { Text(stringResource(R.string.remote_title)) },
        text = {
            if (s.remoteBusy) {
                Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            } else {
                LoadableContent(s.remotes, onRetry = { vm.loadRemotes() }) { list ->
                    val filtered = remember(list, query) {
                        val q = query.trim()
                        if (q.isEmpty()) list else list.filter { it.path.contains(q, ignoreCase = true) }
                    }
                    RemoteList(filtered, query, { query = it }) { vm.chooseRemote(it) }
                }
            }
        },
        confirmButton = { TextButton(onClick = { vm.closeRemotes() }, enabled = !s.remoteBusy) { Text(stringResource(R.string.close)) } },
    )
}

@Composable
private fun RemoteList(
    items: List<RemoteEntry>,
    query: String,
    onQuery: (String) -> Unit,
    onPick: (RemoteEntry?) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SearchField(query, onQuery)
        LazyColumn(Modifier.heightIn(max = 340.dp)) {
            item {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.no_remote)) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.clickable { onPick(null) },
                )
                HorizontalDivider()
            }
            items(items, key = { it.path }) { e ->
                ListItem(
                    headlineContent = { Text(e.label, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    modifier = Modifier.clickable { onPick(e) },
                )
                HorizontalDivider()
            }
        }
    }
}


// ───────────────────────── Built-in file browser (Android TV has no system picker) ─────────────────────────

private fun isImageName(n: String): Boolean {
    val l = n.lowercase()
    return l.endsWith(".img") || l.endsWith(".iso") || l.endsWith(".gz") || l.endsWith(".zip") || l.endsWith(".bin")
}

private fun storageRoots(ctx: Context): List<File> {
    val out = LinkedHashSet<File>()
    out.add(Environment.getExternalStorageDirectory())
    File("/storage").listFiles()?.forEach {
        if (it.isDirectory && it.name != "self" && it.name != "emulated" && it.canRead()) out.add(it)
    }
    ctx.getExternalFilesDirs(null)?.filterNotNull()?.forEach { out.add(it) }
    return out.filter { it.exists() }
}

private fun rootLabel(ctx: Context, f: File): String = when {
    f.absolutePath.contains("/Android/data/") -> ctx.getString(R.string.browse_app_folder)
    f == Environment.getExternalStorageDirectory() -> ctx.getString(R.string.browse_internal)
    else -> f.name
}

@Composable
private fun BrowserRow(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, sub: String?, onClick: () -> Unit) {
    ListItem(
        leadingContent = { Icon(icon, null) },
        headlineContent = { Text(title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        supportingContent = if (sub != null) ({ Text(sub) }) else null,
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.clickable { onClick() },
    )
    HorizontalDivider()
}

@Composable
private fun FileBrowserDialog(vm: AcornViewModel, onGrant: () -> Unit) {
    val ctx = LocalContext.current
    var dir by remember { mutableStateOf<File?>(null) }
    var tick by remember { mutableIntStateOf(0) }
    val roots = remember(tick) { storageRoots(ctx) }
    val listing: List<File>? = remember(dir, tick) {
        dir?.listFiles()
            ?.filter { !it.name.startsWith(".") && (it.isDirectory || isImageName(it.name)) }
            ?.sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase() }))
    }
    val current = dir

    AlertDialog(
        onDismissRequest = { vm.closeBrowser() },
        title = {
            Text(
                current?.absolutePath ?: stringResource(R.string.browse_title),
                style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
        },
        text = {
            Column {
                if (current == null) {
                    LazyColumn(Modifier.heightIn(max = 380.dp)) {
                        items(roots, key = { it.absolutePath }) { r ->
                            BrowserRow(Icons.Default.Folder, rootLabel(ctx, r), null) { dir = r }
                        }
                    }
                } else if (listing == null) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            stringResource(R.string.browse_no_access, ctx.getExternalFilesDir(null)?.absolutePath ?: ""),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Button(onClick = onGrant) { Text(stringResource(R.string.browse_grant)) }
                        TextButton(onClick = { dir = null }) { Text(stringResource(R.string.browse_up)) }
                    }
                } else {
                    LazyColumn(Modifier.heightIn(max = 380.dp)) {
                        item {
                            BrowserRow(Icons.Default.ArrowUpward, "..", stringResource(R.string.browse_up)) {
                                dir = if (roots.any { it == current }) null else current.parentFile
                            }
                        }
                        items(listing, key = { it.absolutePath }) { f ->
                            if (f.isDirectory) BrowserRow(Icons.Default.Folder, f.name, null) { dir = f }
                            else BrowserRow(Icons.Default.InsertDriveFile, f.name, formatSize(f.length())) { vm.pickFromBrowser(f) }
                        }
                    }
                    if (listing.isEmpty()) Text(stringResource(R.string.browse_empty), style = MaterialTheme.typography.bodyMedium)
                }
            }
        },
        confirmButton = { TextButton(onClick = { tick++ }) { Text(stringResource(R.string.browse_refresh)) } },
        dismissButton = { TextButton(onClick = { vm.closeBrowser() }) { Text(stringResource(R.string.cancel)) } },
    )
}

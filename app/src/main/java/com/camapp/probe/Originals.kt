package com.camapp.probe

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import java.io.File
import java.text.DateFormat
import java.util.Date

internal class ExportModel(app: Application) : AndroidViewModel(app) {
    var copying by mutableStateOf(false)
        private set
    var message by mutableStateOf<String?>(null)
        private set

    fun pickerFailed() {
        message = "No file picker available."
    }

    fun copy(source: File, uri: Uri) {
        if (copying) return
        copying = true
        message = "Copying…"
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val resolver = getApplication<Application>().contentResolver
                    requireNotNull(resolver.openOutputStream(uri)).use { output ->
                        source.inputStream().use { it.copyTo(output) }
                    }
                }
                message = "Original copied"
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                message = "Copy failed. Your original is still here."
            } finally {
                copying = false
            }
        }
    }
}

@Composable
internal fun Originals(negatives: Negatives, exports: ExportModel, dismiss: () -> Unit) {
    var frames by remember { mutableStateOf<List<Negatives.Negative>?>(null) }
    var picking by rememberSaveable { mutableStateOf<File?>(null) }
    val format = remember { DateFormat.getDateTimeInstance() }
    LaunchedEffect(Unit) { frames = withContext(Dispatchers.IO) { negatives.list() } }
    val export = rememberLauncherForActivityResult(CreateDocument("image/x-adobe-dng")) { uri ->
        val source = picking
        picking = null
        if (source != null && uri != null) exports.copy(source, uri)
    }
    AlertDialog(onDismissRequest = { if (!exports.copying) dismiss() },
        title = { Text("Originals") },
        text = {
            Column {
                Text(exports.message ?: "Export before uninstalling to keep your photos.")
                if (frames?.isEmpty() == true) Text("No DNGs yet.", Modifier.padding(top = 18.dp))
                LazyColumn {
                    items(frames.orEmpty(), key = { it.file.name }) { entry ->
                        HorizontalDivider(Modifier.padding(top = 16.dp))
                        Text(format.format(Date(entry.modified)),
                            Modifier.padding(top = 12.dp))
                        TextButton(enabled = !exports.copying, onClick = {
                            picking = entry.file
                            try {
                                export.launch(entry.file.name)
                            } catch (_: android.content.ActivityNotFoundException) {
                                picking = null
                                exports.pickerFailed()
                            }
                        }) { Text("Export DNG  ·  ${"%.1f".format(entry.size / 1e6)} MB") }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(dismiss, enabled = !exports.copying) { Text("Close") }
        })
}

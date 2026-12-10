package dev.taracore.app.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.taracore.app.MainViewModel
import dev.taracore.app.ui.formatBytes
import dev.taracore.app.ui.formatPercent
import dev.taracore.service.model.DownloadProgress
import dev.taracore.service.model.ModelEntity

/**
 * The model hub. Each card has to answer one question before anything else: will
 * this run on *this* phone? So the RAM estimate is shown against the device's actual
 * available memory, and a model that will not fit says so plainly.
 */
@Composable
fun ModelsScreen(viewModel: MainViewModel) {
    val models by viewModel.models.collectAsStateWithLifecycle()
    val downloads by viewModel.downloads.collectAsStateWithLifecycle()
    val device by viewModel.deviceStats.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val status by viewModel.status.collectAsStateWithLifecycle()

    var showAddDialog by rememberSaveable { mutableStateOf(false) }
    var submitted by rememberSaveable { mutableStateOf(false) }
    val addError by viewModel.addModelError.collectAsStateWithLifecycle()
    val adding by viewModel.addingModel.collectAsStateWithLifecycle()

    if (showAddDialog) {
        AddModelDialog(
            busy = adding,
            error = addError,
            onDismiss = {
                showAddDialog = false
                submitted = false
                viewModel.clearAddModelError()
            },
            onAdd = { url, name ->
                submitted = true
                viewModel.addModel(url, name)
            },
        )
    }

    // Close once an add has actually gone through. Gated on `submitted` so opening
    // the dialog -- which also starts with no error and nothing in flight -- does
    // not immediately satisfy the condition and shut it again. An error keeps it
    // open so the link can be corrected rather than retyped.
    LaunchedEffect(submitted, adding, addError) {
        if (submitted && !adding && addError == null) {
            showAddDialog = false
            submitted = false
        }
    }

    val grouped = models.sortedWith(
        // Downloaded first, then the recommended one, then by family and size: what
        // you can use now is what you want to see first, and the model we would pick
        // for you should be easy to find.
        compareByDescending<ModelEntity> { it.downloaded }
            .thenByDescending { it.recommended }
            .thenBy { it.family }
            .thenBy { it.sizeBytes }
    )

    LazyColumn(
        modifier = Modifier.fillMaxWidth().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Models", style = MaterialTheme.typography.headlineMedium)
                    Text(
                        "${formatBytes(device.availableRamBytes)} memory free · " +
                            "${formatBytes(device.freeStorageBytes)} storage free",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedButton(onClick = { showAddDialog = true }) { Text("Add your own") }
            }
        }

        items(grouped, key = { it.id }) { model ->
            ModelCard(
                model = model,
                progress = downloads[model.id],
                availableRam = device.availableRamBytes,
                totalRam = device.totalRamBytes,
                isActive = settings.activeModelId == model.id,
                isLoaded = status.loadedModelId == model.id,
                onDownload = { viewModel.download(model.id) },
                onCancel = { viewModel.cancelDownload(model.id) },
                onDelete = { viewModel.deleteModel(model.id) },
                onSetActive = { viewModel.setActive(model.id) },
            )
        }
    }
}

/**
 * Quantisation level in words.
 *
 * The same model appears twice in the catalogue at different quantisations, so users
 * do need to tell them apart -- but "Q4_K_M" tells them nothing. What it actually
 * means to them is a trade between size and quality.
 */
private fun qualityLabel(quant: String): String = when (quant.uppercase()) {
    "Q4_K_M", "Q4_K_S", "Q4_0" -> "Standard quality"
    "Q8_0" -> "Higher quality"
    "Q5_K_M", "Q5_K_S", "Q6_K" -> "High quality"
    "Q2_K", "Q3_K_M", "Q3_K_S", "Q3_K_L" -> "Smaller, lower quality"
    "F16", "BF16", "F32" -> "Full quality"
    else -> quant
}

@Composable
private fun ModelCard(
    model: ModelEntity,
    progress: DownloadProgress?,
    availableRam: Long,
    totalRam: Long,
    isActive: Boolean,
    isLoaded: Boolean,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
    onSetActive: () -> Unit,
) {
    // Two different questions, and the old code asked the wrong one. The weights are
    // memory-mapped, so they do not need free memory: only the KV cache and compute
    // buffers do. Comparing the whole footprint against free memory told people that
    // models which run perfectly well would not fit.
    val nonEvictable = (model.estRamBytes - model.sizeBytes).coerceAtLeast(64L * 1000 * 1000)
    val tooBigForPhone = totalRam > 0 && model.estRamBytes > (totalRam * 0.75).toLong()
    val slowRightNow = !tooBigForPhone && nonEvictable > availableRam
    // Non-null exactly when a transfer is in flight, so the UI below needs one check
    // rather than a state test and a null test that the compiler knows are redundant.
    val inFlight = progress?.takeIf {
        it.state == DownloadProgress.State.DOWNLOADING ||
            it.state == DownloadProgress.State.QUEUED ||
            it.state == DownloadProgress.State.VERIFYING
    }
    val downloading = inFlight != null

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        model.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        "${qualityLabel(model.quant)} · ${formatBytes(model.sizeBytes)} · " +
                            model.license,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                when {
                    isLoaded -> AssistChip(onClick = {}, label = { Text("in use") })
                    isActive -> AssistChip(onClick = {}, label = { Text("selected") })
                    model.recommended -> AssistChip(onClick = {}, label = { Text("recommended") })
                }
            }

            if (model.description.isNotBlank()) {
                Text(
                    model.description,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }

            Text(
                text = when {
                    tooBigForPhone ->
                        "Needs ${formatBytes(model.estRamBytes)} — too much for this phone"
                    slowRightNow ->
                        "Needs ${formatBytes(model.estRamBytes)}. Will work, but may be " +
                            "slow until you close some apps"
                    else -> "Needs ${formatBytes(model.estRamBytes)}"
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (tooBigForPhone) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp),
            )

            // Only for models with somewhere to download from. A side-loaded file
            // already on disk has no digest either, but the user put it there
            // themselves, so there is nothing to warn them about.
            if (model.sha256.isBlank() && model.url.isNotBlank()) {
                Text(
                    "No checksum available from this source, so the download cannot be verified",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }

            if (inFlight != null) {
                Column(modifier = Modifier.padding(top = 10.dp)) {
                    LinearProgressIndicator(
                        progress = { inFlight.fraction },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        when (inFlight.state) {
                            DownloadProgress.State.QUEUED -> "Queued"
                            DownloadProgress.State.VERIFYING -> "Checking the download…"
                            else -> "${formatPercent(inFlight.fraction)} · " +
                                "${formatBytes(inFlight.bytesDownloaded)} of " +
                                formatBytes(inFlight.totalBytes)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }

            if (progress?.state == DownloadProgress.State.FAILED) {
                Text(
                    progress.message ?: "Download failed",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                when {
                    downloading -> OutlinedButton(onClick = onCancel) { Text("Cancel") }

                    model.downloaded -> {
                        Button(onClick = onSetActive, enabled = !isLoaded) {
                            Text(if (isLoaded) "In use" else "Use this one")
                        }
                        TextButton(onClick = onDelete) { Text("Delete") }
                    }

                    model.url.isBlank() -> Text(
                        "Added by hand",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    else -> {
                        Button(onClick = onDownload) { Text("Download") }
                        // A catalogue entry that is not downloaded is just an offer
                        // and there is nothing to remove. One the user added is a row
                        // they created, so they need a way to take it back -- not
                        // least when they pasted the wrong link.
                        if (model.userSupplied) {
                            TextButton(onClick = onDelete) { Text("Remove") }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Add a model by pasting a link to it.
 *
 * Deliberately one field plus an optional name. The things a model needs -- its
 * size, and its checksum where there is one -- are read from the server, because
 * the user does not know them and should not have to.
 */
@Composable
private fun AddModelDialog(
    busy: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onAdd: (url: String, name: String?) -> Unit,
) {
    var url by rememberSaveable { mutableStateOf("") }
    var name by rememberSaveable { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Add your own model") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "Paste a link to a .gguf file. On Hugging Face, open the model's " +
                        "Files tab, pick the .gguf you want and copy the address.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text("Link to the .gguf file") },
                    singleLine = true,
                    enabled = !busy,
                    isError = error != null,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Name (optional)") },
                    singleLine = true,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (error != null) {
                    Text(
                        error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (busy) {
                    Text(
                        "Checking the link…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onAdd(url, name.ifBlank { null }) },
                enabled = !busy && url.isNotBlank(),
            ) { Text("Add") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text("Cancel") }
        },
    )
}

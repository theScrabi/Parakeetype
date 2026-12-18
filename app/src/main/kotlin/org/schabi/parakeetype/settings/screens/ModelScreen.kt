package org.schabi.parakeetype.settings.screens

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material.icons.rounded.Warning
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import org.schabi.parakeetype.R
import org.schabi.parakeetype.settings.model.*
import org.schabi.parakeetype.ui.theme.ParakeetypeTheme
import kotlinx.coroutines.launch

/**
 * Displays the full model catalog - one card per registered model - and allows the user
 * to install (download in the browser, then import the archive), delete, and select the
 * active speech recognition model. Parakeetype itself has no network access.
 */
@Composable
fun ModelScreen(
    onNavigateToHelper: () -> Unit = {},
    viewModel: ModelViewModel = viewModel(),
) {
    val modelStates by viewModel.modelStates.collectAsState()
    val selectedModel by viewModel.selectedModelId.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    LaunchedEffect(viewModel) {
        viewModel.messages.collect { message ->
            snackbarHostState.showSnackbar(message = message, duration = SnackbarDuration.Long)
        }
    }

    val noBrowserMessage = stringResource(R.string.model_no_browser)

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = Color.Transparent,
    ) { padding ->
        ModelListContent(
            modelStates = modelStates,
            selectedModel = selectedModel,
            modifier = Modifier.padding(padding),
            onImport = { id, uri -> viewModel.importArchive(id, uri) },
            onNoBrowser = { scope.launch { snackbarHostState.showSnackbar(noBrowserMessage) } },
            onCancel = { viewModel.cancelImport(it) },
            onDelete = { viewModel.deleteModel(it) },
            onSelect = { viewModel.selectModel(it) },
            onNavigateToHelper = onNavigateToHelper,
        )
    }
}

@Composable
private fun ModelListContent(
    modelStates: Map<ModelId, ModelState>,
    selectedModel: ModelId?,
    onImport: (ModelId, Uri) -> Unit,
    onNoBrowser: () -> Unit,
    onCancel: (ModelId) -> Unit,
    onDelete: (ModelId) -> Unit,
    onSelect: (ModelId) -> Unit,
    modifier: Modifier = Modifier,
    onNavigateToHelper: () -> Unit = {},
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        item { PageText(stringResource(R.string.model_screen_subtitle)) }
        item {
            SettingsItem(
                icon = Icons.Rounded.Translate,
                title = stringResource(R.string.model_helper_entry),
                subtitle = stringResource(R.string.model_helper_entry_summary),
                onClick = onNavigateToHelper,
                shape = groupItemShape(0, 1),
            )
        }
        item { SectionHeader(stringResource(R.string.model_screen_title)) }

        itemsIndexed(ModelRegistry.available, key = { _, info -> info.id.name }) { index, modelInfo ->
            val state = modelStates[modelInfo.id] ?: ModelState.NotDownloaded
            val isSelected = selectedModel == modelInfo.id
            ModelCard(
                modelInfo = modelInfo,
                state = state,
                isSelected = isSelected,
                onImport = { uri -> onImport(modelInfo.id, uri) },
                onNoBrowser = onNoBrowser,
                onCancel = { onCancel(modelInfo.id) },
                onDelete = { onDelete(modelInfo.id) },
                onSelect = { onSelect(modelInfo.id) },
                shape = groupItemShape(index, ModelRegistry.available.size),
            )
        }
    }
}

@Composable
internal fun ModelCard(
    modelInfo: ModelInfo,
    state: ModelState,
    isSelected: Boolean,
    onImport: (Uri) -> Unit,
    onNoBrowser: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
    onSelect: () -> Unit,
    shape: Shape,
    label: String? = null,
    warnings: List<String> = emptyList(),
) {
    SettingsCard(shape) {
        if (label != null) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        // Title row
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Top,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                ItemTitle(modelInfo.displayName)
                ItemSummary(stringResource(R.string.model_size_format, modelInfo.approximateSizeMb))
            }
            if (isSelected) {
                Icon(
                    imageVector = Icons.Rounded.CheckCircle,
                    contentDescription = stringResource(R.string.cd_active_model),
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp),
                )
            }
        }

        ItemSummary(modelInfo.description)

        warnings.forEach { warning ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(
                    imageVector = Icons.Rounded.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = warning,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }

        // State-specific actions
        when (state) {
            is ModelState.NotDownloaded -> InstallActions(modelInfo, onImport, onNoBrowser)
            is ModelState.Importing -> ImportingActions(state.progressFraction, onCancel)
            is ModelState.Ready -> ReadyActions(isSelected, onSelect, onDelete)
        }
    }
}

/**
 * Two-step install: (1) open the model archive URL in the browser, (2) import the
 * downloaded archive through the system file picker (no storage permission needed).
 */
@Composable
private fun InstallActions(
    modelInfo: ModelInfo,
    onImport: (Uri) -> Unit,
    onNoBrowser: () -> Unit,
) {
    val context = LocalContext.current
    val pickArchive = rememberLauncherForActivityResult(OpenDocumentInDownloads()) { uri ->
        if (uri != null) onImport(uri)
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = stringResource(R.string.model_install_explanation, modelInfo.approximateSizeMb),
            style = MaterialTheme.typography.bodySmall,
        )
        OutlinedButton(
            onClick = {
                try {
                    context.startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse(modelInfo.archiveUrl))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                } catch (_: ActivityNotFoundException) {
                    onNoBrowser()
                }
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(Icons.Rounded.Download, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.action_download_in_browser))
        }
        Button(
            // "*/*": browsers do not reliably tag the download as application/zip.
            onClick = { pickArchive.launch(arrayOf("*/*")) },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(Icons.Rounded.CloudDownload, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.action_import_model_file))
        }
    }
}

/**
 * [ActivityResultContracts.OpenDocument] that starts in the Downloads folder, where the
 * browser saved the archive. The system picker ignores the hint if it cannot resolve it.
 */
private class OpenDocumentInDownloads : ActivityResultContracts.OpenDocument() {
    override fun createIntent(context: Context, input: Array<String>): Intent =
        super.createIntent(context, input).putExtra(
            DocumentsContract.EXTRA_INITIAL_URI,
            DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Download"),
        )
}

@Composable
private fun ImportingActions(progress: Float, onCancel: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        LinearProgressIndicator(
            progress = { progress },
            modifier = Modifier.fillMaxWidth(),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = stringResource(R.string.model_importing_format, (progress * 100).toInt()),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Icon(
                imageVector = Icons.Rounded.Sync,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = MaterialTheme.colorScheme.primary,
            )
        }
        OutlinedButton(
            onClick = onCancel,
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.action_cancel)) }
    }
}

@Composable
private fun ReadyActions(
    isSelected: Boolean,
    onSelect: () -> Unit,
    onDelete: () -> Unit,
) {
    var isDeleteDialogVisible by remember { mutableStateOf(false) }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (!isSelected) {
            Button(
                onClick = onSelect,
                modifier = Modifier.weight(1f),
            ) {
                Text(stringResource(R.string.action_set_as_active))
            }
        } else {
            Text(
                text = stringResource(R.string.model_active_label),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .weight(1f)
                    .align(Alignment.CenterVertically),
            )
        }
        OutlinedButton(
            onClick = { isDeleteDialogVisible = true },
            colors = ButtonDefaults.outlinedButtonColors(
                contentColor = MaterialTheme.colorScheme.error,
            ),
        ) {
            Icon(Icons.Rounded.Delete, contentDescription = stringResource(R.string.cd_delete_model))
        }
    }

    if (isDeleteDialogVisible) {
        DeleteConfirmDialog(
            onConfirm = {
                onDelete()
                isDeleteDialogVisible = false
            },
            onDismiss = { isDeleteDialogVisible = false }
        )
    }
}

@Composable
private fun DeleteConfirmDialog(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.dialog_delete_title)) },
        text = { Text(stringResource(R.string.dialog_delete_message)) },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                colors = ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.error,
                ),
            ) {
                Text(stringResource(R.string.action_delete))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        },
    )
}

private val previewModelSmall = ModelInfo(
    id = ModelId.PARAKEET_ULTRA,
    displayName = "Parakeet Ultra (Default)",
    description = "Fast and compact multilingual on-device ASR. Recommended for most devices.",
    approximateSizeMb = 630,
    archiveUrl = "https://example.com/model.zip",
    files = listOf(ModelFile("model.onnx")),
)

private val previewModelLarge = ModelInfo(
    id = ModelId.PARAKEET_LITHUANIAN,
    displayName = "Parakeet Lithuanian",
    description = "Parakeet TDT v3 fine-tuned for Lithuanian.",
    approximateSizeMb = 910,
    archiveUrl = "https://example.com/model.zip",
    files = listOf(ModelFile("encoder.onnx"), ModelFile("decoder.onnx")),
)

@Preview(showBackground = true, name = "Model Screen · Mixed States")
@Composable
private fun ModelListContentPreview() {
    ParakeetypeTheme {
        ModelListContent(
            modelStates = mapOf(
                ModelId.PARAKEET_ULTRA to ModelState.Ready,
                ModelId.PARAKEET_LITHUANIAN to ModelState.NotDownloaded,
            ),
            selectedModel = ModelId.PARAKEET_ULTRA,
            onImport = { _, _ -> }, onNoBrowser = {}, onCancel = {}, onDelete = {}, onSelect = {},
        )
    }
}

@Preview(showBackground = true, name = "Model Card · Not Installed")
@Composable
private fun ModelCardNotInstalledPreview() {
    ParakeetypeTheme {
        ModelCard(
            modelInfo = previewModelSmall,
            state = ModelState.NotDownloaded,
            isSelected = false,
            onImport = {}, onNoBrowser = {}, onCancel = {}, onDelete = {}, onSelect = {},
            shape = groupItemShape(0, 1),
        )
    }
}

@Preview(showBackground = true, name = "Model Card · Importing 45%")
@Composable
private fun ModelCardImportingPreview() {
    ParakeetypeTheme {
        ModelCard(
            modelInfo = previewModelLarge,
            state = ModelState.Importing(0.45f),
            isSelected = false,
            onImport = {}, onNoBrowser = {}, onCancel = {}, onDelete = {}, onSelect = {},
            shape = groupItemShape(0, 1),
        )
    }
}

@Preview(showBackground = true, name = "Model Card · Ready (selected)")
@Composable
private fun ModelCardReadySelectedPreview() {
    ParakeetypeTheme {
        ModelCard(
            modelInfo = previewModelSmall,
            state = ModelState.Ready,
            isSelected = true,
            onImport = {}, onNoBrowser = {}, onCancel = {}, onDelete = {}, onSelect = {},
            shape = groupItemShape(0, 1),
        )
    }
}

@Preview(showBackground = true, name = "Action · Ready (not selected)")
@Composable
private fun ReadyActionsNotSelectedPreview() {
    ParakeetypeTheme { ReadyActions(isSelected = false, onSelect = {}, onDelete = {}) }
}

@Preview(showBackground = true, name = "Delete Confirm Dialog")
@Composable
private fun DeleteConfirmDialogPreview() {
    ParakeetypeTheme { DeleteConfirmDialog(onConfirm = {}, onDismiss = {}) }
}

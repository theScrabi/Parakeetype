package org.schabi.parakeetype.settings.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.launch
import org.schabi.parakeetype.R
import org.schabi.parakeetype.settings.model.ModelRegistry
import org.schabi.parakeetype.settings.model.ModelState
import org.schabi.parakeetype.settings.postprocess.PostProcessViewModel
import java.util.Locale

/**
 * The LLM post-processing page (2nd level, from the home screen's setup group): the main
 * switch, the model (3rd level: install / select), the app whitelist (3rd level) and whether
 * the model stays loaded.
 */
@Composable
fun PostProcessScreen(
    onNavigateToModel: () -> Unit,
    onNavigateToApps: () -> Unit,
    viewModel: PostProcessViewModel = viewModel(),
) {
    val enabled by viewModel.enabled.collectAsState()
    val keepLoaded by viewModel.keepLoaded.collectAsState()
    val apps by viewModel.apps.collectAsState()
    val activeModel by viewModel.activeModel.collectAsState()

    SettingsColumn {
        PageText(stringResource(R.string.pp_intro))
        SettingsGroup(
            listOf {
                SwitchItem(
                    title = stringResource(R.string.pp_enable),
                    subtitle = stringResource(R.string.pp_enable_subtitle),
                    checked = enabled,
                    onCheckedChange = { viewModel.setEnabled(it) },
                    shape = it,
                )
            },
        )

        SectionHeader(stringResource(R.string.pp_section_setup))
        SettingsGroup(
            listOf(
                {
                    SettingsItem(
                        icon = Icons.Rounded.Memory,
                        title = stringResource(R.string.pp_model),
                        subtitle = activeModel?.let { ModelRegistry[it].displayName }
                            ?: stringResource(R.string.pp_model_none),
                        onClick = onNavigateToModel,
                        shape = it,
                    )
                },
                {
                    SettingsItem(
                        icon = Icons.Rounded.Apps,
                        title = stringResource(R.string.pp_apps),
                        subtitle = if (apps.isEmpty()) stringResource(R.string.pp_apps_none)
                        else stringResource(R.string.pp_apps_count, apps.size),
                        onClick = onNavigateToApps,
                        shape = it,
                    )
                },
            ),
        )

        SectionHeader(stringResource(R.string.pp_section_memory))
        SettingsGroup(
            listOf {
                SwitchItem(
                    title = stringResource(R.string.pp_keep_loaded),
                    subtitle = stringResource(R.string.pp_keep_loaded_subtitle),
                    checked = keepLoaded,
                    onCheckedChange = { viewModel.setKeepLoaded(it) },
                    shape = it,
                )
            },
        )
    }
}

/**
 * Installing and choosing the post-processing model (3rd level). Phones with less than 8 GB
 * of RAM are only offered the small model.
 */
@Composable
fun PostProcessModelScreen(viewModel: PostProcessViewModel = viewModel()) {
    val states by viewModel.modelStates.collectAsState()
    val activeModel by viewModel.activeModel.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val noBrowserMessage = stringResource(R.string.model_no_browser)

    LaunchedEffect(viewModel) {
        viewModel.messages.collect { snackbarHostState.showSnackbar(it, duration = SnackbarDuration.Long) }
    }

    val ramGb = String.format(Locale.getDefault(), "%.0f", viewModel.totalRamBytes / 1e9)
    val models = viewModel.offeredModels
    Scaffold(snackbarHost = { SnackbarHost(snackbarHostState) }, containerColor = Color.Transparent) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            item {
                PageText(
                    stringResource(R.string.pp_model_intro, ramGb, ModelRegistry[viewModel.recommendedModel].displayName)
                )
            }
            if (models.size < ModelRegistry.postProcessing.size) {
                item { PageText(stringResource(R.string.pp_model_small_ram)) }
            }
            item { SectionHeader(stringResource(R.string.pp_model)) }
            itemsIndexed(models, key = { _, info -> info.id.name }) { index, info ->
                ModelCard(
                    modelInfo = info,
                    state = states[info.id] ?: ModelState.NotDownloaded,
                    isSelected = activeModel == info.id,
                    onImport = { uri -> viewModel.importArchive(info.id, uri) },
                    onNoBrowser = { scope.launch { snackbarHostState.showSnackbar(noBrowserMessage) } },
                    onCancel = { viewModel.cancelImport(info.id) },
                    onDelete = { viewModel.deleteModel(info.id) },
                    onSelect = { viewModel.selectModel(info.id) },
                    shape = groupItemShape(index, models.size),
                )
            }
        }
    }
}

/** The app whitelist (3rd level): every launchable app with a checkbox. */
@Composable
fun PostProcessAppsScreen(viewModel: PostProcessViewModel = viewModel()) {
    val installed by viewModel.installedApps.collectAsState()
    val selected by viewModel.apps.collectAsState()
    LaunchedEffect(viewModel) { viewModel.loadApps() }

    val apps = installed
    if (apps == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        item { PageText(stringResource(R.string.pp_apps_intro)) }
        itemsIndexed(apps, key = { _, app -> app.packageName }) { index, app ->
            val checked = app.packageName in selected
            SettingsItem(
                title = app.label,
                subtitle = app.packageName,
                shape = groupItemShape(index, apps.size),
                rowModifier = Modifier.toggleable(
                    value = checked,
                    role = Role.Checkbox,
                    onValueChange = { viewModel.setAppEnabled(app.packageName, it) },
                ),
                trailing = { Checkbox(checked = checked, onCheckedChange = null) },
                leading = app.icon?.let { icon ->
                    {
                        Image(
                            bitmap = icon.asImageBitmap(),
                            contentDescription = null,
                            modifier = Modifier.size(40.dp),
                        )
                    }
                },
            )
        }
    }
}

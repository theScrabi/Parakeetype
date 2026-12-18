package org.schabi.parakeetype.settings.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Translate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.launch
import org.schabi.parakeetype.R
import org.schabi.parakeetype.settings.model.ModelRecommender
import org.schabi.parakeetype.settings.model.ModelRegistry
import org.schabi.parakeetype.settings.model.ModelState
import org.schabi.parakeetype.settings.model.ModelSuggestion
import org.schabi.parakeetype.settings.model.ModelViewModel
import java.util.Locale

/** A language code's name in the UI language, e.g. "German" for "de". */
private fun languageName(code: String): String =
    Locale.forLanguageTag(code).getDisplayLanguage(Locale.getDefault())
        .replaceFirstChar { it.titlecase(Locale.getDefault()) }

private fun languageNames(codes: Collection<String>): String = codes.joinToString(", ") { languageName(it) }

private enum class LanguageDialog { PRIMARY, ADDITIONAL }

/**
 * The model screen's selection helper (3rd level): the user enters their main language and the
 * other languages they speak, and gets the models suggested by [ModelRecommender], each with
 * the languages it does not recognise and its install / select actions.
 */
@Composable
fun ModelHelperScreen(viewModel: ModelViewModel = viewModel()) {
    val languages by viewModel.languages.collectAsState()
    val modelStates by viewModel.modelStates.collectAsState()
    val selectedModel by viewModel.selectedModelId.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var dialog by remember { mutableStateOf<LanguageDialog?>(null) }

    LaunchedEffect(viewModel) {
        viewModel.messages.collect { snackbarHostState.showSnackbar(it, duration = SnackbarDuration.Long) }
    }
    val noBrowserMessage = stringResource(R.string.model_no_browser)

    val suggestions = remember(languages) {
        ModelRecommender.suggest(languages.primary, languages.additional, ModelRegistry.available)
    }
    val choices = remember(viewModel) { viewModel.supportedLanguages.sortedBy { languageName(it) } }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = Color.Transparent,
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            item { PageText(stringResource(R.string.model_helper_intro)) }
            item { SectionHeader(stringResource(R.string.model_helper_section_languages)) }
            item {
                SettingsItem(
                    icon = Icons.Rounded.Language,
                    title = stringResource(R.string.model_helper_primary),
                    subtitle = languageName(languages.primary),
                    onClick = { dialog = LanguageDialog.PRIMARY },
                    shape = groupItemShape(0, 2),
                )
            }
            item {
                SettingsItem(
                    icon = Icons.Rounded.Translate,
                    title = stringResource(R.string.model_helper_additional),
                    subtitle = if (languages.additional.isEmpty()) stringResource(R.string.model_helper_additional_none)
                    else languageNames(languages.additional.sortedBy { languageName(it) }),
                    onClick = { dialog = LanguageDialog.ADDITIONAL },
                    shape = groupItemShape(1, 2),
                )
            }

            item { SectionHeader(stringResource(R.string.model_helper_section_suggestions)) }
            if (suggestions.none { it.supportsPrimary }) {
                item { PageText(stringResource(R.string.model_helper_no_model, languageName(languages.primary))) }
            }
            itemsIndexed(suggestions, key = { _, s -> s.model.id.name }) { index, suggestion ->
                val id = suggestion.model.id
                ModelCard(
                    modelInfo = suggestion.model,
                    state = modelStates[id] ?: ModelState.NotDownloaded,
                    isSelected = selectedModel == id,
                    onImport = { uri -> viewModel.importArchive(id, uri) },
                    onNoBrowser = { scope.launch { snackbarHostState.showSnackbar(noBrowserMessage) } },
                    onCancel = { viewModel.cancelImport(id) },
                    onDelete = { viewModel.deleteModel(id) },
                    onSelect = { viewModel.selectModel(id) },
                    shape = groupItemShape(index, suggestions.size),
                    label = stringResource(
                        if (index == 0 && suggestion.supportsPrimary) R.string.model_helper_recommended
                        else R.string.model_helper_alternative
                    ),
                    warnings = suggestionWarnings(suggestion, isFirst = index == 0),
                )
            }
        }
    }

    when (dialog) {
        LanguageDialog.PRIMARY -> PrimaryLanguageDialog(
            choices = choices,
            selected = languages.primary,
            onSelect = {
                viewModel.setLanguages(it, languages.additional)
                dialog = null
            },
            onDismiss = { dialog = null },
        )

        LanguageDialog.ADDITIONAL -> AdditionalLanguagesDialog(
            choices = choices.filter { it != languages.primary },
            selected = languages.additional,
            onConfirm = {
                viewModel.setLanguages(languages.primary, it)
                dialog = null
            },
            onDismiss = { dialog = null },
        )

        null -> Unit
    }
}

@Composable
private fun suggestionWarnings(suggestion: ModelSuggestion, isFirst: Boolean): List<String> = buildList {
    if (!suggestion.supportsPrimary) add(stringResource(R.string.model_helper_no_primary))
    val missing = suggestion.unsupported.drop(if (suggestion.supportsPrimary) 0 else 1)
    if (missing.isEmpty()) return@buildList
    add(stringResource(R.string.model_helper_unsupported, languageNames(missing)))
    // The recommended model misses a language that an alternative below recognises.
    if (isFirst && suggestion.supportsPrimary && suggestion.coveredElsewhere.isNotEmpty()) {
        add(stringResource(R.string.model_helper_better_overall, languageNames(suggestion.coveredElsewhere)))
    }
}

@Composable
private fun PrimaryLanguageDialog(
    choices: List<String>,
    selected: String,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.model_helper_primary)) },
        text = {
            LazyColumn(modifier = Modifier.heightIn(max = 420.dp)) {
                items(choices) { code ->
                    LanguageRow(
                        name = languageName(code),
                        modifier = Modifier.selectable(
                            selected = code == selected,
                            role = Role.RadioButton,
                            onClick = { onSelect(code) },
                        ),
                    ) { RadioButton(selected = code == selected, onClick = null) }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

@Composable
private fun AdditionalLanguagesDialog(
    choices: List<String>,
    selected: Set<String>,
    onConfirm: (Set<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    var checked by remember { mutableStateOf(selected.intersect(choices.toSet())) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.model_helper_additional)) },
        text = {
            LazyColumn(modifier = Modifier.heightIn(max = 420.dp)) {
                items(choices) { code ->
                    val isChecked = code in checked
                    LanguageRow(
                        name = languageName(code),
                        modifier = Modifier.toggleable(
                            value = isChecked,
                            role = Role.Checkbox,
                            onValueChange = { checked = if (it) checked + code else checked - code },
                        ),
                    ) { Checkbox(checked = isChecked, onCheckedChange = null) }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onConfirm(checked) }) { Text(stringResource(R.string.action_save)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

@Composable
private fun LanguageRow(name: String, modifier: Modifier, control: @Composable () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .then(modifier),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        control()
        Spacer(Modifier.width(16.dp))
        Text(name, style = MaterialTheme.typography.bodyLarge)
    }
}

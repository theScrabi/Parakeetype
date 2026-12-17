package org.schabi.parakeetype.settings.postprocess

import android.app.ActivityManager
import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.schabi.parakeetype.R
import org.schabi.parakeetype.postprocess.PostProcessModels
import org.schabi.parakeetype.settings.model.ImportResult
import org.schabi.parakeetype.settings.model.ModelId
import org.schabi.parakeetype.settings.model.ModelImporter
import org.schabi.parakeetype.settings.model.ModelInfo
import org.schabi.parakeetype.settings.model.ModelRegistry
import org.schabi.parakeetype.settings.model.ModelState
import org.schabi.parakeetype.settings.model.ModelStorageManager
import org.schabi.parakeetype.settings.preferences.AppPreferences

/** A launchable app for the post-processing whitelist. */
data class AppEntry(val packageName: String, val label: String, val icon: Bitmap?)

/**
 * State of the LLM post-processing pages: the settings, the install state of the
 * post-processing models offered on this device (imported like speech models through
 * [ModelImporter]) and the launchable apps for the whitelist.
 */
class PostProcessViewModel(application: Application) : AndroidViewModel(application) {

    private val prefs = AppPreferences(application)

    /** Total RAM of the device; decides which models are offered ([PostProcessModels]). */
    val totalRamBytes: Long = ActivityManager.MemoryInfo()
        .also { application.getSystemService(ActivityManager::class.java)?.getMemoryInfo(it) }.totalMem

    /** The models offered on this device, best (recommended) first. */
    val offeredModels: List<ModelInfo> = PostProcessModels.offered(totalRamBytes)

    val recommendedModel: ModelId = PostProcessModels.recommended(totalRamBytes)

    val enabled: StateFlow<Boolean> = prefs.llmPostprocessEnabled.stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val keepLoaded: StateFlow<Boolean> = prefs.keepLlmPostprocessLoaded.stateIn(viewModelScope, SharingStarted.Eagerly, true)
    val apps: StateFlow<Set<String>> = prefs.llmPostprocessApps.stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    private fun diskState(info: ModelInfo): ModelState =
        if (ModelStorageManager.isModelReady(getApplication(), info)) ModelState.Ready else ModelState.NotDownloaded

    private val _modelStates = MutableStateFlow(ModelRegistry.postProcessing.associate { it.id to diskState(it) })
    val modelStates: StateFlow<Map<ModelId, ModelState>> = _modelStates.asStateFlow()

    /** The model post-processing runs with (`null` without an installed one). */
    val activeModel: StateFlow<ModelId?> = combine(prefs.llmPostprocessModel, modelStates) { selected, states ->
        PostProcessModels.resolve(selected, states.filterValues { it == ModelState.Ready }.keys, totalRamBytes)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _messages = MutableSharedFlow<String>()
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    private val _installedApps = MutableStateFlow<List<AppEntry>?>(null)

    /** Launchable apps sorted by label; `null` until [loadApps] finished. */
    val installedApps: StateFlow<List<AppEntry>?> = _installedApps.asStateFlow()

    init {
        val ids = ModelRegistry.postProcessing.map { it.id }.toSet()
        viewModelScope.launch {
            ModelImporter.importStates.collect { importing ->
                _modelStates.value = ModelRegistry.postProcessing.associate { info ->
                    info.id to (importing[info.id] ?: diskState(info))
                }
            }
        }
        viewModelScope.launch {
            ModelImporter.results.collect { (id, result) ->
                if (id !in ids) return@collect
                _modelStates.update { it + (id to diskState(ModelRegistry[id])) }
                describe(result)?.let { _messages.emit(it) }
            }
        }
    }

    private fun describe(result: ImportResult): String? {
        val app = getApplication<Application>()
        return when (result) {
            ImportResult.Success -> app.getString(R.string.model_import_success)
            ImportResult.NotAnArchive -> app.getString(R.string.model_import_not_archive)
            is ImportResult.MissingFiles -> app.getString(R.string.model_import_missing_files, result.names.joinToString())
            is ImportResult.ChecksumMismatch -> app.getString(R.string.model_import_corrupted, result.names.joinToString())
            is ImportResult.IoError -> app.getString(R.string.model_import_io_error, result.message)
        }
    }

    fun setEnabled(value: Boolean) = viewModelScope.launch { prefs.setLlmPostprocessEnabled(value) }
    fun setKeepLoaded(value: Boolean) = viewModelScope.launch { prefs.setKeepLlmPostprocessLoaded(value) }
    fun setAppEnabled(packageName: String, value: Boolean) =
        viewModelScope.launch { prefs.setLlmPostprocessApp(packageName, value) }

    fun selectModel(id: ModelId) = viewModelScope.launch { prefs.setLlmPostprocessModel(id) }

    fun importArchive(id: ModelId, uri: Uri) = ModelImporter.import(getApplication(), ModelRegistry[id], uri)

    fun cancelImport(id: ModelId) = ModelImporter.cancel(id)

    fun deleteModel(id: ModelId) {
        ModelStorageManager.deleteModel(getApplication(), id)
        _modelStates.update { it + (id to ModelState.NotDownloaded) }
    }

    /** Loads the launchable apps (labels and icons) off the main thread, once. */
    fun loadApps() {
        if (_installedApps.value != null) return
        viewModelScope.launch {
            _installedApps.value = withContext(Dispatchers.IO) {
                val app = getApplication<Application>()
                val pm = app.packageManager
                val iconPx = (40 * app.resources.displayMetrics.density).toInt()
                pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                    .map { it.activityInfo.applicationInfo }
                    .distinctBy { it.packageName }
                    .filter { it.packageName != app.packageName }
                    .map { info ->
                        AppEntry(
                            packageName = info.packageName,
                            label = info.loadLabel(pm).toString(),
                            icon = runCatching { info.loadIcon(pm).toBitmap(iconPx, iconPx) }.getOrNull(),
                        )
                    }
                    .sortedBy { it.label.lowercase() }
            }
        }
    }
}

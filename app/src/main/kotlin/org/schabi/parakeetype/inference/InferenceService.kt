package org.schabi.parakeetype.inference

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.os.*
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import org.schabi.parakeetype.R
import org.schabi.parakeetype.settings.model.ModelId
import org.schabi.parakeetype.settings.model.ModelRegistry
import org.schabi.parakeetype.settings.model.ModelStorageManager
import org.schabi.parakeetype.settings.SettingsActivity
import org.schabi.parakeetype.settings.preferences.AppPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

private const val TAG = "InferenceService"
private const val CHANNEL_ID = "parakeetype_inference"
private const val NOTIFICATION_ID = 1001

/**
 * A [LifecycleService] that owns the [SpeechEngine] lifecycle.
 *
 * **Lifetime.** With the [AppPreferences.keepModelLoaded] setting (on by default) the
 * service is bound by the IME and additionally *starts* itself as a foreground service
 * (see [startKeepLoaded] / [onStartCommand]); a started service survives the unbind and the
 * foreground state protects the process from being reclaimed, so the model stays warm
 * across keyboard switches. When the user opts out, the service is only *bound*, so it
 * lives exactly as long as the IME: when the user switches to another keyboard the system
 * destroys the IME, the last binding goes away, the service is destroyed and the model is
 * unloaded.
 *
 * Responsibilities:
 *  - Show a persistent low-priority notification while running in the foreground
 *  - Observe [AppPreferences.selectedModelId] and load the appropriate [SpeechEngine]
 *    via [SpeechEngineFactory] whenever the selection changes
 *  - Watch the `models/` directory for file-system changes so the engine auto-reloads
 *    after a download completes and auto-unloads when model files are deleted
 *  - Expose [InferenceRepository] to bound clients (the IME) via [InferenceBinder]
 *  - Cleanly close the engine on [onDestroy]
 */
class InferenceService : LifecycleService() {

    /** Currently active grammar corrector. Tied to the service lifecycle. */
    private val grammarCorrector: GrammarCorrector = NoOpGrammarCorrector

    /** The currently loaded engine, or `null` while loading / unloaded. */
    @Volatile
    private var currentEngine: SpeechEngine? = null

    /** Repository wrapping [currentEngine]. Rebuilt each time the engine changes. */
    @Volatile
    private var currentRepository: InferenceRepository? = null

    /**
     * The model id currently selected (or being loaded). Tracked so [reloadIfNeeded] can
     * reload exactly the same model after a memory-pressure unload without re-reading
     * preferences.
     */
    @Volatile
    private var currentModelId: ModelId? = null

    /**
     * `true` after the engine was proactively closed under memory pressure (see
     * [memoryCallback]). The next [reloadIfNeeded] call reloads the model and clears it.
     */
    @Volatile
    private var memoryUnloaded: Boolean = false

    /**
     * Mirrors [AppPreferences.keepModelLoaded]. While `true` the engine is only released
     * on critical memory pressure (see [registerMemoryCallback]).
     */
    @Volatile
    private var keepLoaded: Boolean = true

    /** `true` while the service is in the started (keep-loaded foreground) state. Main thread only. */
    private var isStarted: Boolean = false

    /**
     * `true` when the keep-loaded foreground state may lack the microphone capability: it was
     * entered from the background (boot, app update, after a restore — [EXTRA_BACKGROUND_START],
     * or a START_STICKY restart), where Android 15+ rejects the microphone type and older
     * versions accept it without granting the capability, or it fell back to specialUse.
     * See [InferenceBinder.ensureMicrophoneForeground]. Main thread only.
     */
    private var needsMicrophoneRefresh: Boolean = false

    /** Mutex preventing concurrent [reloadForModel] calls from racing. */
    private val engineLoadMutex = Mutex()

    private val _engineState = MutableStateFlow<EngineState>(EngineState.Loading)

    /** Observable loading / runtime state observed by the IME. */
    val engineState: StateFlow<EngineState> = _engineState.asStateFlow()

    inner class InferenceBinder : Binder() {
        /** Returns the active [InferenceRepository], or `null` while the engine is loading. */
        fun getRepository(): InferenceRepository? = currentRepository
        fun getEngineState(): StateFlow<EngineState> = engineState

        /**
         * Reload the previously-selected model if it was closed under memory pressure.
         *
         * Called by the IME on [android.inputmethodservice.InputMethodService.onWindowShown]
         * (and as a safety net from the keyboard VM when the user presses record while the
         * engine is Unloaded). No-op when the engine is still loaded or already loading.
         */
        fun reloadIfNeeded() = reloadAfterShed()

        /**
         * The IME reports whether the keyboard is visible (`onWindowShown` / `onWindowHidden`):
         * while it is, the user is about to speak and the memory check never drops the model.
         */
        fun keyboardShown(shown: Boolean) {
            keyboardVisible = shown
        }

        /**
         * Re-enters the keep-loaded foreground state with the microphone type when it was
         * started without it (in the background: boot, app update, after a restore — see
         * [ModelAutostartReceiver]). Called by the IME on `onWindowShown`, when Parakeetype
         * may use the microphone, so Android grants the capability the recognition service
         * needs on Android 17. No-op otherwise. Main thread only.
         */
        fun ensureMicrophoneForeground() {
            if (keepLoaded && isStarted && needsMicrophoneRefresh) {
                Log.i(TAG, "Upgrading keep-loaded foreground service to the microphone type")
                startKeepLoaded(this@InferenceService)
            }
        }
    }

    private val binder = InferenceBinder()

    override fun onBind(intent: android.content.Intent): IBinder {
        super.onBind(intent)
        return binder
    }

    override fun onCreate() {
        super.onCreate()

        createNotificationChannel()
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(getString(R.string.notif_engine_loading)),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
        } catch (e: SecurityException) {
            // startForeground() is rejected when the service is started via the IME binding
            // (no Activity in the foreground).  We continue running as a plain bound service -
            // no persistent notification, but the engine loads and the keyboard stays functional.
            // The notification will appear the next time the user opens the companion Activity.
            Log.w(TAG, "startForeground rejected - running as bound service without notification", e)
        } catch (e: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException (API 31+) when created in the background,
            // e.g. a START_STICKY restart. Same fallback as above.
            Log.w(TAG, "startForeground not allowed - running as bound service without notification", e)
        }

        // Log device and memory info at service startup
        val am = getSystemService(ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo().also { am?.getMemoryInfo(it) }
        Log.i(
            TAG,
            "Service created on device: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})"
        )
        Log.i(
            TAG,
            "Total RAM: ${memInfo.totalMem / (1024 * 1024)} MB, Avail: ${memInfo.availMem / (1024 * 1024)} MB, LowMem: ${memInfo.lowMemory}"
        )

        Log.d(TAG, "Service created - observing selected model preference")

        // After a low-memory kill this is a START_STICKY restart into the same shortage: don't
        // load the model now, but on the next keyboard show / unlock (reloadIfNeeded).
        var deferFirstLoad = lastExitWasLowMemoryKill()

        // Observe the selected model preference and reload the engine whenever it changes.
        lifecycleScope.launch(Dispatchers.Default) {
            AppPreferences(applicationContext).selectedModelId.collect { modelId ->
                currentModelId = modelId
                if (deferFirstLoad) {
                    deferFirstLoad = false
                    Log.i(TAG, "Last process was killed for low memory - $modelId loads on next use")
                    memoryUnloaded = true
                    _engineState.value = EngineState.Unloaded
                    updateNotification(getString(R.string.notif_model_not_downloaded))
                    return@collect
                }
                memoryUnloaded = false  // a model change supersedes any memory-pressure unload
                reloadForModel(modelId)
            }
        }

        // A language set later (the model screen's selection helper) reaches the loaded engine
        // without a reload; a load applies the current one itself.
        lifecycleScope.launch {
            AppPreferences(applicationContext).forcedLanguage.distinctUntilChanged().drop(1).collect { lang ->
                currentEngine?.setLanguage(lang ?: "auto")
            }
        }

        // Keep-loaded mode (default, opt-out): become a started foreground service so the engine
        // outlives the IME binding (keyboard switches destroy the IME and unbind us).
        lifecycleScope.launch {
            AppPreferences(applicationContext).keepModelLoaded.distinctUntilChanged().collect { keep ->
                keepLoaded = keep
                if (keep && !isStarted) {
                    // The binding client may be invisible (recognition service, an IME created
                    // in the background): let the next keyboard show refresh the microphone type.
                    startKeepLoaded(this@InferenceService, backgroundStart = true)
                } else if (!keep && isStarted) {
                    Log.i(TAG, "keep-model-loaded disabled - leaving started foreground state")
                    isStarted = false
                    needsMicrophoneRefresh = false
                    ServiceCompat.stopForeground(this@InferenceService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    // Only clears the started state: while the IME is still bound the service
                    // keeps running and is destroyed on the next unbind, as in the default mode.
                    stopSelf()
                }
            }
        }

        // The model stays loaded across keyboard hide/show and app switches. So that it never
        // holds memory another app needs, a memory check closes it when the system runs low
        // (screen on, no battery saver); the IME reloads it on the next onWindowShown via
        // InferenceBinder.reloadIfNeeded(), the unlock receiver even earlier.
        registerMemoryCallback()

        // Watch the models/root directory to detect external changes (e.g. download complete).
        startModelWatcher()
    }

    /**
     * Enters the started foreground state requested via [startKeepLoaded]. Must call
     * startForeground promptly: the service was launched with `startForegroundService`.
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val text = when (_engineState.value) {
            EngineState.Ready -> currentModelId?.let { getString(R.string.notif_engine_ready, ModelRegistry[it].displayName) }
            EngineState.Unloaded -> getString(R.string.notif_model_not_downloaded)
            else -> null
        } ?: getString(R.string.notif_engine_loading)
        val types = keepLoadedServiceTypes(Build.VERSION.SDK_INT)
        // A null intent is a START_STICKY restart, which happens in the background too.
        val backgroundStart = intent?.getBooleanExtra(EXTRA_BACKGROUND_START, false) ?: true
        for ((index, type) in types.withIndex()) {
            try {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(text), type)
                isStarted = true
                val hasMicrophoneType = type == 0 || type and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE != 0
                needsMicrophoneRefresh = backgroundStart || !hasMicrophoneType
                Log.i(TAG, "Started as keep-loaded foreground service (type=$type)")
                return START_STICKY
            } catch (e: Exception) {
                // The microphone type needs RECORD_AUDIO (SecurityException), and on Android 15+
                // a BOOT_COMPLETED start may not use it (ForegroundServiceStartNotAllowedException);
                // fall back to the next type.
                if (index == types.lastIndex) {
                    return leaveKeepLoaded(startId, e)
                }
                Log.w(TAG, "Foreground service type $type rejected - trying the next one", e)
            }
        }
        return START_NOT_STICKY
    }

    /**
     * ForegroundServiceStartNotAllowedException / SecurityException: we cannot hold the
     * process in the foreground right now. Drop the started state; the service keeps working
     * as a plain bound service.
     */
    private fun leaveKeepLoaded(startId: Int, e: Exception): Int {
        Log.w(TAG, "Could not enter keep-loaded foreground state", e)
        stopSelf(startId)
        return START_NOT_STICKY
    }

    /**
     * Reloads the previously selected model if the memory check (or a low-memory kill, see
     * [lastExitWasLowMemoryKill]) dropped it. No-op when the engine is loaded or loading.
     */
    private fun reloadAfterShed() {
        if (!memoryUnloaded) return
        lifecycleScope.launch(Dispatchers.Default) {
            val modelId = currentModelId
                ?: AppPreferences(applicationContext).selectedModelId.first()
            Log.i(TAG, "Reloading $modelId after a memory-pressure unload")
            reloadForModel(modelId)
        }
    }

    // ── Memory check ─────────────────────────────────────────────────────────────────────
    //
    // Both engines keep their weights in the app's own memory, which Android can only take
    // back by killing the process. Since API 34 apps get no memory-pressure trim levels and no
    // onLowMemory any more, so the service polls ActivityManager.MemoryInfo.lowMemory every
    // MEMORY_CHECK_INTERVAL_MS while the screen is on (not in battery saver) and lets
    // MemoryGuard decide whether to drop the model. The keyboard (reloadIfNeeded) and the
    // unlock (ACTION_USER_PRESENT) bring it back.

    /** `true` while the keyboard is visible ([InferenceBinder.keyboardShown]). */
    @Volatile
    private var keyboardVisible: Boolean = false

    private var memoryCheckJob: Job? = null

    /**
     * Screen on / off, battery saver, unlock: starts and stops the memory check loop and
     * reloads a dropped model on unlock. Registered in [onCreate].
     */
    private var powerReceiver: BroadcastReceiver? = null

    /**
     * Still registered for the trim callbacks: on Android 12 / 13 they report pressure, from
     * Android 14 only UI_HIDDEN / BACKGROUND arrive. Each one just runs an extra memory check.
     */
    private var memoryCallback: ComponentCallbacks2? = null

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    private fun registerMemoryCallback() {
        val cb = object : ComponentCallbacks2 {
            override fun onTrimMemory(level: Int) = checkMemory("trim level $level")
            override fun onLowMemory() = checkMemory("onLowMemory")
            override fun onConfigurationChanged(newConfig: Configuration) = Unit
        }
        memoryCallback = cb
        applicationContext.registerComponentCallbacks(cb)

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Intent.ACTION_SCREEN_ON, Intent.ACTION_SCREEN_OFF,
                    PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> updateMemoryChecks()

                    Intent.ACTION_USER_PRESENT -> {
                        val info = memoryInfo()
                        if (!powerSaveMode() && info?.lowMemory != true) reloadAfterShed()
                    }
                }
            }
        }
        powerReceiver = receiver
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        }
        // Exported: USER_PRESENT comes from SystemUI, not from the system server, and a
        // not-exported receiver only gets broadcasts from the system and from this app. All four
        // actions are protected broadcasts, which no ordinary app can send.
        ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        updateMemoryChecks()
    }

    private fun powerSaveMode(): Boolean = getSystemService(PowerManager::class.java)?.isPowerSaveMode == true

    private fun memoryInfo(): ActivityManager.MemoryInfo? =
        getSystemService(ActivityManager::class.java)?.let { am -> ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) } }

    /** Runs the check loop while the screen is on and battery saver is off, else stops it. */
    private fun updateMemoryChecks() {
        val power = getSystemService(PowerManager::class.java)
        val run = power?.isInteractive == true && !power.isPowerSaveMode
        if (run && memoryCheckJob?.isActive != true) {
            memoryCheckJob = lifecycleScope.launch {
                Log.d(TAG, "[MEMORY] checks started")
                while (isActive) {
                    checkMemory("tick")
                    delay(MEMORY_CHECK_INTERVAL_MS)
                }
            }
        } else if (!run && memoryCheckJob != null) {
            memoryCheckJob?.cancel()
            memoryCheckJob = null
            Log.d(TAG, "[MEMORY] checks stopped (screen off or battery saver)")
        }
    }

    private fun checkMemory(reason: String) {
        val info = memoryInfo() ?: return
        val decision = MemoryGuard.decide(
            lowMemory = info.lowMemory,
            engineLoaded = currentEngine != null && _engineState.value == EngineState.Ready,
            sessionActive = currentRepository?.isBusy == true,
            keyboardVisible = keyboardVisible,
        )
        Log.d(
            TAG, "[MEMORY] $reason: avail=${info.availMem / MB} MB threshold=${info.threshold / MB} MB" +
                    " lowMemory=${info.lowMemory} keyboard=$keyboardVisible → $decision"
        )
        if (decision == MemoryGuard.Decision.Shed) unloadDueToMemoryPressure(reason)
    }

    /**
     * `true` when Android's low-memory killer ended the previous `:app` process recently. The
     * service is then a START_STICKY restart into the same memory shortage: it must not load
     * the model right away, or it competes with the app that needed the memory.
     */
    private fun lastExitWasLowMemoryKill(): Boolean {
        val am = getSystemService(ActivityManager::class.java) ?: return false
        val exit = try {
            am.getHistoricalProcessExitReasons(packageName, 0, 10)
                .firstOrNull { it.processName == "$packageName:app" }
        } catch (e: Exception) {
            Log.w(TAG, "Could not read the last exit reasons", e)
            null
        } ?: return false
        return exit.reason == ApplicationExitInfo.REASON_LOW_MEMORY &&
                System.currentTimeMillis() - exit.timestamp < LOW_MEMORY_KILL_WINDOW_MS
    }

    /**
     * Closes the currently loaded engine cooperatively under memory pressure and marks the
     * engine as memory-unloaded so [InferenceBinder.reloadIfNeeded] reloads it on next use.
     * No-op if the engine is not currently loaded / ready (e.g. still loading or already
     * unloaded) or in use by a transcription. Serialized with [reloadForModel] via
     * [engineLoadMutex].
     */
    private fun unloadDueToMemoryPressure(reason: String) {
        if (currentEngine == null || _engineState.value != EngineState.Ready) return
        Log.w(TAG, "Memory pressure ($reason) - cooperatively closing engine to free RAM")
        lifecycleScope.launch(Dispatchers.Default) {
            engineLoadMutex.withLock {
                if (currentEngine == null) return@withLock
                // A session may have started since the check; the next check tries again.
                if (currentRepository?.isBusy == true || keyboardVisible) {
                    Log.i(TAG, "Memory pressure unload skipped - the engine is in use")
                    return@withLock
                }
                currentEngine?.close()
                currentEngine = null
                currentRepository = null
                memoryUnloaded = true
                _engineState.value = EngineState.Unloaded
                updateNotification(getString(R.string.notif_model_not_downloaded))
                logMemoryUsage()
            }
        }
    }

    override fun onDestroy() {
        modelFileObserver?.stopWatching()
        modelFileObserver = null
        currentWatchDir = null
        memoryCallback?.let { applicationContext.unregisterComponentCallbacks(it) }
        memoryCallback = null
        powerReceiver?.let { unregisterReceiver(it) }
        powerReceiver = null
        memoryCheckJob?.cancel()
        memoryCheckJob = null
        super.onDestroy()
        currentEngine?.close()
        currentEngine = null
        currentRepository = null
        grammarCorrector.close()
        logMemoryUsage()
        Log.d(TAG, "Service destroyed - engine closed")
    }

    /**
     * Closes any existing engine and loads a fresh one for [modelId].
     * Always called inside [engineLoadMutex] to serialise concurrent invocations.
     */
    private suspend fun reloadForModel(modelId: ModelId) {
        engineLoadMutex.withLock {
            // We are (re)loading on purpose, so any prior memory-pressure unload no
            // longer applies — clear the flag so reloadIfNeeded() does not re-trigger.
            memoryUnloaded = false

            // Close the current engine before replacing it.
            currentEngine?.let { engine ->
                engine.close()
                Log.d(TAG, "Previous engine closed before reload")
            }
            currentEngine = null
            currentRepository = null

            if (!ModelStorageManager.isModelReady(applicationContext, modelId)) {
                Log.w(TAG, "Model $modelId files not present - engine stays Unloaded")
                _engineState.value = EngineState.Unloaded
                updateNotification(getString(R.string.notif_model_not_downloaded))
                return
            }

            // Log model file size and available memory before loading
            val modelDir = ModelStorageManager.getModelDir(applicationContext, modelId)
            val modelSizeMB = modelDir.walkTopDown().filter { it.isFile }.sumOf { it.length() } / (1024 * 1024)
            val am = getSystemService(ACTIVITY_SERVICE) as? ActivityManager
            val memInfo = ActivityManager.MemoryInfo().also { am?.getMemoryInfo(it) }
            Log.i(TAG, "Preparing to load model $modelId, modelDir=${modelDir.path}, size=${modelSizeMB}MB")
            Log.i(TAG, "Available RAM: ${memInfo.availMem / (1024 * 1024)} MB, LowMem: ${memInfo.lowMemory}")
            if (modelSizeMB > 500 && memInfo.availMem < modelSizeMB * 2 * 1024 * 1024) {
                Log.w(
                    TAG,
                    "Device RAM may be insufficient for large model $modelId (model: ${modelSizeMB}MB, avail: ${memInfo.availMem / (1024 * 1024)}MB)"
                )
            }

            _engineState.value = EngineState.Loading
            updateNotification(getString(R.string.notif_engine_loading))

            val startTime = System.currentTimeMillis()
            try {
                // Closes the engine again when the service is destroyed during the load.
                val engine = loadEngine(create = { SpeechEngineFactory.create(modelId, applicationInfo.nativeLibraryDir) }, modelDir = modelDir) { engine ->
                    // Apply forced-language preference so post-processing uses the correct locale.
                    // For Parakeet TDT, this does not affect ONNX inference (no language tensor in
                    // the current export) but controls filler removal and number normalisation.
                    val lang = AppPreferences(applicationContext).forcedLanguage.first()
                    if (lang != null) {
                        engine.setLanguage(lang)
                        Log.d(TAG, "Forced language '$lang' applied to engine for $modelId")
                    }
                }

                currentEngine = engine
                currentRepository = InferenceRepository(engine, grammarCorrector)
                _engineState.value = EngineState.Ready
                updateNotification(getString(R.string.notif_engine_ready, ModelRegistry[modelId].displayName))
                val elapsed = System.currentTimeMillis() - startTime
                Log.i(TAG, "Engine loaded successfully for $modelId in ${elapsed}ms")
                logMemoryUsage()
            } catch (e: CancellationException) {
                Log.i(TAG, "Engine load for $modelId abandoned - the service was destroyed")
                throw e
            } catch (e: Exception) {
                val msg = e.localizedMessage ?: "Unknown error"
                Log.e(TAG, "Engine load failed for $modelId: $msg", e)
                _engineState.value = EngineState.Error(msg)
                updateNotification(getString(R.string.notif_engine_failed, msg))
                logMemoryUsage()
            }
        }
    }

    /**
     * Watches the `models/` root directory so we detect both deletion and installation of
     * model files for any model - triggering an engine reload for the selected model.
     *
     * The observer is only recreated when the watched directory actually changes.
     */
    private var modelFileObserver: FileObserver? = null
    private var currentWatchDir: File? = null

    private fun startModelWatcher() {
        val context = applicationContext
        // Watch the models/ root; fall back to filesDir if models/ doesn't exist yet.
        val modelsRoot = ModelStorageManager.getModelsRoot(context).also { it.mkdirs() }
        val watchDir = if (modelsRoot.exists()) modelsRoot else context.filesDir

        if (watchDir == currentWatchDir) return

        modelFileObserver?.stopWatching()
        currentWatchDir = watchDir

        modelFileObserver = object : FileObserver(watchDir, ALL_EVENTS) {
            override fun onEvent(event: Int, path: String?) {
                val mask = event and ALL_EVENTS
                if (mask and (DELETE or DELETE_SELF or MOVED_FROM or
                            CREATE or MOVED_TO or CLOSE_WRITE) != 0
                ) {
                    onModelDirectoryChanged()
                }
            }
        }.also { it.startWatching() }

        Log.d(TAG, "FileObserver started on: $watchDir")
    }

    /**
     * Called (on a FileObserver background thread) whenever anything changes under the
     * `models/` directory. Checks whether the selected model's readiness changed and
     * reloads or unloads the engine accordingly.
     */
    private fun onModelDirectoryChanged() {
        lifecycleScope.launch(Dispatchers.Default) {
            val context = applicationContext
            val selectedModelId = AppPreferences(context).selectedModelId.first()
            val isReady = ModelStorageManager.isModelReady(context, selectedModelId)
            val currentState = _engineState.value

            when {
                !isReady && currentState == EngineState.Ready -> {
                    Log.w(TAG, "Selected model files removed - unloading engine")
                    reloadForModel(selectedModelId) // will detect !isReady and set Unloaded
                    startModelWatcher()
                }

                isReady && currentState == EngineState.Unloaded -> {
                    Log.d(TAG, "Selected model files appeared - loading engine")
                    reloadForModel(selectedModelId)
                    startModelWatcher()
                }
            }
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notif_channel_desc)
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Parakeetype")
            .setContentText(text)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(
                PendingIntent.getActivity(
                    this,
                    0,
                    Intent(this, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
            )
            .build()

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun logMemoryUsage() {
        val runtime = Runtime.getRuntime()
        val usedMemMB = (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024)
        val maxMemMB = runtime.maxMemory() / (1024 * 1024)
        Log.i(TAG, "App memory usage: used=${usedMemMB}MB, max=${maxMemMB}MB")
        val debugMem = Debug.MemoryInfo()
        Debug.getMemoryInfo(debugMem)
        Log.i(
            TAG,
            "Debug memory: dalvik=${debugMem.dalvikPrivateDirty}KB, native=${debugMem.nativePrivateDirty}KB, totalPss=${debugMem.totalPss}KB"
        )
    }

    companion object {
        private const val MB = 1024L * 1024L

        /** How often the memory check runs while the screen is on. */
        private const val MEMORY_CHECK_INTERVAL_MS = 15_000L

        /** A low-memory kill this recent defers the model load of the restarted service. */
        private const val LOW_MEMORY_KILL_WINDOW_MS = 10 * 60_000L

        /** Boolean extra: the caller may not be visible, so the microphone capability may be missing. */
        private const val EXTRA_BACKGROUND_START = "org.schabi.parakeetype.extra.BACKGROUND_START"

        /**
         * Starts the service in keep-loaded foreground mode (and loads the model if the
         * service was not running yet). Allowed from a visible Activity or from the IME
         * process (the current input method is exempt from background-start limits), or with
         * [backgroundStart] when the caller may not be visible ([ModelAutostartReceiver]);
         * failures are logged and otherwise ignored — the service still works bound-only.
         */
        fun startKeepLoaded(context: Context, backgroundStart: Boolean = false) {
            try {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, InferenceService::class.java).putExtra(EXTRA_BACKGROUND_START, backgroundStart),
                )
            } catch (e: IllegalStateException) {
                Log.w(TAG, "Cannot start keep-loaded foreground service right now", e)
            } catch (e: SecurityException) {
                Log.w(TAG, "Cannot start keep-loaded foreground service", e)
            }
        }
    }
}

/**
 * The foreground-service types [InferenceService] tries, in order, when it enters the
 * keep-loaded state.
 *
 * The microphone type comes first: on Android 17 the platform binds a third-party recognition
 * service without the calling app's capabilities, so the recognition service (and the hidden
 * keyboard) can only record while Parakeetype's process holds the microphone capability
 * itself. Android only grants it when the service starts while Parakeetype may use the
 * microphone (e.g. from the open app); otherwise the type is accepted without the capability.
 * Without RECORD_AUDIO the microphone type is rejected, hence the specialUse fallback. Before
 * Android 14, type 0 means all types the manifest declares (microphone|specialUse).
 */
internal fun keepLoadedServiceTypes(sdkInt: Int): List<Int> =
    if (sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        listOf(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
        )
    } else listOf(0)

package org.schabi.parakeetype.ime

import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.res.Resources
import android.inputmethodservice.InputMethodService
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.core.view.ViewCompat
import androidx.lifecycle.*
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import org.schabi.parakeetype.audio.AudioCaptureManager
import org.schabi.parakeetype.audio.PermissionHelper
import org.schabi.parakeetype.inference.EngineState
import org.schabi.parakeetype.inference.InferenceService
import org.schabi.parakeetype.inference.cleanForDisplay
import org.schabi.parakeetype.settings.model.ModelStorageManager
import org.schabi.parakeetype.settings.preferences.AppPreferences
import org.schabi.parakeetype.ui.keyboard.ImeComposeView
import org.schabi.parakeetype.ui.keyboard.KeyboardScreen
import org.schabi.parakeetype.ui.keyboard.KeyboardViewModel
import org.schabi.parakeetype.ui.theme.ParakeetypeKeyboardTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File

private const val TAG = "ParakeetypeIME"

/**
 * Minimum keyboard content height (above the nav bar), in dp: the top row (~46 dp incl.
 * spacing), the 72 dp button row and a small bottom margin. Only binds when 20 % of the
 * screen height is less, i.e. in landscape on phones.
 */
private const val MIN_KEYBOARD_CONTENT_HEIGHT_DP = 130

/**
 * Instant mode treats the first input view shown within this long after [InputMethodService.onCreate]
 * as "the user just switched to Parakeetype". The system creates a new IME service on every
 * switch and shows it right away; when Parakeetype is the default keyboard it is created at
 * boot (or after its process was killed) long before a text field is focused.
 */
private const val INSTANT_SWITCH_WINDOW_MS = 3_000L

/**
 * The core IME service. Implements [LifecycleOwner], [ViewModelStoreOwner], and
 * [SavedStateRegistryOwner] so that [ImeComposeView] can wire them onto the view tree,
 * allowing Compose to function correctly inside a Service context.
 */
class ParakeetypeInputMethodService :
    InputMethodService(),
    LifecycleOwner,
    ViewModelStoreOwner,
    SavedStateRegistryOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = lifecycleRegistry

    private val store = ViewModelStore()
    override val viewModelStore: ViewModelStore get() = store

    private val savedStateRegistryController = SavedStateRegistryController.create(this)
    override val savedStateRegistry: SavedStateRegistry
        get() = savedStateRegistryController.savedStateRegistry

    private lateinit var keyboardViewModel: KeyboardViewModel

    /** [SystemClock.elapsedRealtime] of [onCreate], for [INSTANT_SWITCH_WINDOW_MS]. */
    private var createdAtMs = 0L

    /** `true` until the first [onStartInputView] of this service instance. */
    private var firstInputView = true

    /**
     * Cached reference to the current input view so the window height can be re-applied
     * when the keyboard is reshown without recreating the whole Compose hierarchy.
     */
    private var imeComposeView: ImeComposeView? = null

    /** Non-null while the service is bound and the engine is available. */
    private var inferenceBinder: InferenceService.InferenceBinder? = null

    /** True whenever [bindService] has been called and [unbindService] has not yet matched it. */
    private var isBound = false

    /** Between [onWindowShown] and [onWindowHidden]; reported to the service's memory check. */
    private var windowShown = false

    /**
     * The active collector of [InferenceService.engineState], launched inside
     * [onServiceConnected]. Cancelled on every unbind / disconnect / destroy so that we
     * never have two collectors racing to push state from different binder instances
     * (e.g. after [onServiceDisconnected] rebinds and a second [onServiceConnected]
     * fires, or after a deliberate unbind leaves a dead binder's StateFlow dangling).
     */
    private var engineStateCollector: Job? = null

    /**
     * Cancels [engineStateCollector] and clears the binder-derived state on the VM.
     * Called on every path that detaches us from the current binder (deliberate unbind,
     * unexpected disconnect, destroy) so no stale collector keeps emitting from a dead
     * binder and re-arming a "Ready but no repo" UI state.
     */
    private fun detachFromBinder() {
        engineStateCollector?.cancel()
        engineStateCollector = null
        inferenceBinder = null
        keyboardViewModel.setInferenceRepository(null)
    }

    private val inferenceServiceConnection: ServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val b = binder as InferenceService.InferenceBinder
            inferenceBinder = b
            b.keyboardShown(windowShown)

            // Replace any previous collector (e.g. left over from a rebind after
            // onServiceDisconnected) so only one collector ever drives the VM.
            engineStateCollector?.cancel()
            engineStateCollector = lifecycleScope.launch {
                b.getEngineState().collect { state ->
                    keyboardViewModel.setEngineState(state)
                    keyboardViewModel.setInferenceRepository(
                        if (state == EngineState.Ready) b.getRepository() else null
                    )
                }
            }

            // Sync the repo immediately so onRecordStart does not see a Ready state with
            // a null repo during the window before the first StateFlow emission.
            keyboardViewModel.setInferenceRepository(b.getRepository())

            Log.d(TAG, "InferenceService connected - engine state: ${b.getEngineState().value}")
        }

        override fun onServiceDisconnected(name: ComponentName) {
            Log.w(TAG, "InferenceService disconnected unexpectedly - attempting rebind")
            detachFromBinder()
            // Show "Loading…" rather than "Model not downloaded" - the model is still present;
            // the service was killed by the OS (e.g. OOM) and we are about to restart it.
            keyboardViewModel.setEngineState(EngineState.Loading)
            // isBound stays true - we already held the bind and are re-establishing it.
            // BIND_AUTO_CREATE will recreate the service process and reload the engine.
            bindService(inferenceServiceIntent(), inferenceServiceConnection, BIND_AUTO_CREATE)
        }
    }

    private fun inferenceServiceIntent() = Intent(this, InferenceService::class.java)

    override fun onCreate() {
        savedStateRegistryController.performAttach()
        savedStateRegistryController.performRestore(null)
        super.onCreate()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)

        window?.window?.decorView?.let { decorView ->
            decorView.setViewTreeLifecycleOwner(this)
            decorView.setViewTreeViewModelStoreOwner(this)
            decorView.setViewTreeSavedStateRegistryOwner(this)
        }

        keyboardViewModel = ViewModelProvider(
            this,
            KeyboardViewModel.Factory(
                AudioCaptureManager(this),
                AppPreferences(this),
            ),
        )[KeyboardViewModel::class.java]

        // If the user presses record while EngineState is Ready but
        // no InferenceRepository is bound (a binder desync), let the VM nudge us so we can
        // request a reload of the (still-present) model instead of silently opening the
        // mic with no transcription.
        createdAtMs = SystemClock.elapsedRealtime()

        // Instant mode: the session started on the switch to this keyboard has typed its
        // text — return to the keyboard the user came from, like the switch-keyboard key.
        // Without a previous keyboard (none recorded) stay here instead of opening the picker.
        keyboardViewModel.onInstantSessionFinished = {
            switchToPreviousInputMethod().also { switched ->
                if (!switched) Log.d(TAG, "Instant mode - no previous keyboard to switch back to")
            }
        }

        // Another app (e.g. a phone call) has the microphone and the keyboard has shown that
        // for a few seconds: close it — or return to the keyboard an instant-mode session
        // came from.
        keyboardViewModel.onCloseForBusyMic = { switchBack ->
            if (!switchBack || !switchToPreviousInputMethod()) requestHideSelf(0)
        }

        keyboardViewModel.onMissingRepo = {
            inferenceBinder?.reloadIfNeeded()
            if (!isBound) {
                bindService(inferenceServiceIntent(), inferenceServiceConnection, BIND_AUTO_CREATE)
                isBound = true
            }
        }

        bindService(inferenceServiceIntent(), inferenceServiceConnection, BIND_AUTO_CREATE)
        isBound = true
        Log.d(TAG, "InferenceService bind requested")

        // The word-suggestion feature was removed; free the language packs it may have
        // downloaded into internal storage on earlier versions. Parakeet-V3 was replaced by
        // Parakeet Ultra; its model directory can no longer be loaded.
        lifecycleScope.launch(Dispatchers.IO) {
            File(filesDir, "suggestion_files").takeIf { it.exists() }?.deleteRecursively()
            File(ModelStorageManager.getModelsRoot(this@ParakeetypeInputMethodService), "parakeet-v3")
                .takeIf { it.exists() }?.deleteRecursively()
        }
    }

    override fun onBindInput() {
        super.onBindInput()
        Log.d(TAG, "onBindInput")
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
    }

    override fun onWindowShown() {
        super.onWindowShown()
        Log.d(TAG, "onWindowShown imeComposeView=${imeComposeView != null} isBound=$isBound")
        // Rebind if a previous unbind (process-death recovery path or a future
        // explicit unload) left us disconnected. Without this the keyboard stayed
        // permanently detached from InferenceService after any unbind.
        if (!isBound) {
            bindService(inferenceServiceIntent(), inferenceServiceConnection, BIND_AUTO_CREATE)
            isBound = true
            Log.d(TAG, "onWindowShown - rebinding InferenceService")
        }
        // The model is kept warm across app switches because the
        // service stays bound. If Android reclaimed it under memory pressure (the service
        // closed the engine and went Unloaded), reload it now so it is ready by the time
        // the user presses the talk button.
        windowShown = true
        inferenceBinder?.keyboardShown(true)
        inferenceBinder?.reloadIfNeeded()
        // A keep-loaded service started in the background (boot, update, after a restore)
        // lacks the microphone type; the visible keyboard may now add it.
        inferenceBinder?.ensureMicrophoneForeground()
        applyWindowHeight(keyboardHeightPx, force = true)
    }

    override fun onWindowHidden() {
        super.onWindowHidden()
        Log.d(TAG, "onWindowHidden")
        windowShown = false
        inferenceBinder?.keyboardShown(false)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        // Intentionally do NOT unbind here. The inference service stays
        // bound for the lifetime of the IME process so the ~700 MB Parakeet model remains
        // warm in RAM across brief app switches and keyboard hide/show cycles, matching
        // the user expectation that switching back "soon" does not require a full reload.
        // Memory pressure is handled by InferenceService's memory check (it closes the
        // engine while the keyboard is hidden and reloads on the next onWindowShown via
        // reloadIfNeeded).
    }

    override fun onUnbindInput() {
        super.onUnbindInput()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
    }

    override fun onDestroy() {
        detachFromBinder()
        if (isBound) {
            unbindService(inferenceServiceConnection)
            isBound = false
        }
        super.onDestroy()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        store.clear()
    }

    /**
     * Height of the navigation bar in pixels, or 0 when gesture navigation is active.
     *
     * Two independent sources are consulted to guard against OEM ROMs (e.g. Realme UI)
     * that return 0 from [WindowManager.currentWindowMetrics] at the service-context level
     * even when button navigation is active:
     *
     *  1. [WindowManager.currentWindowMetrics] (public API, API 30+) — primary source,
     *     correct on stock AOSP and most devices.
     *
     *  2. The `navigation_bar_height` system dimension resource — a private-but-stable
     *     internal resource present on all known Android versions and OEM ROMs. Used only
     *     as a fallback when source 1 returns 0, and only when we can confirm button
     *     navigation is actually active (i.e. the resource itself is > 0 AND the system
     *     navigation mode is not gesture-only). This avoids adding spurious bottom padding
     *     on gesture-nav devices where both sources should be 0.
     *
     * On gesture navigation both sources return 0, so the result is correctly 0.
     * On button navigation, if source 1 is broken by the OEM, source 2 saves us.
     *
     * Computed on every access (not cached): it changes with the orientation. In landscape
     * the button nav bar usually moves to the side of the screen, in which case there is no
     * bottom bar and the result is 0.
     */
    private val navBarHeightPx: Int
        get() {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager

            // Source 1: public API
            val navInsets = wm.currentWindowMetrics.windowInsets
                .getInsets(android.view.WindowInsets.Type.navigationBars())
            val fromWindowMetrics = navInsets.bottom

            // Source 2: internal system resource — only consulted when source 1 returns 0,
            // because on gesture-nav devices the resource may still report the physical bar
            // height even though no space is reserved. We only trust it when source 1 is 0.
            return if (fromWindowMetrics > 0) {
                fromWindowMetrics
            } else if (navInsets.left > 0 || navInsets.right > 0) {
                // Nav bar is on the side (landscape): nothing to reserve at the bottom.
                0
            } else {
                try {
                    val resId = Resources.getSystem()
                        .getIdentifier("navigation_bar_height", "dimen", "android")
                    if (resId != 0) Resources.getSystem().getDimensionPixelSize(resId) else 0
                } catch (_: Exception) {
                    0
                }
            }
        }

    /**
     * Left / right system insets (a side navigation bar or a display cutout, typically in
     * landscape), in pixels. Passed to [KeyboardScreen] so a keyboard docked to that side is
     * not drawn underneath them. Computed on every access, like [navBarHeightPx].
     */
    private val sideInsetsPx: android.graphics.Insets
        get() {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            return wm.currentWindowMetrics.windowInsets.getInsets(
                android.view.WindowInsets.Type.navigationBars() or
                        android.view.WindowInsets.Type.displayCutout()
            )
        }

    /**
     * Total height of the IME window for the keyboard panel. This equals 20 % of the usable
     * screen height (above the nav bar), but never less than [MIN_KEYBOARD_CONTENT_HEIGHT_DP]
     * so the talk button and top row always fit (20 % of a landscape screen is too little),
     * PLUS the nav bar height.
     *
     * Computed on every access (not cached): the IME service survives rotation, and a value
     * cached in the first orientation made landscape keyboards far too tall (or, when first
     * opened in landscape, portrait ones far too short).
     *
     * Why include [navBarHeightPx]:
     * The Android IME window is anchored to the very bottom of the screen — it is NOT
     * automatically placed above the navigation bar. The window therefore must be tall
     * enough to span the nav bar area so that its top edge reaches the desired keyboard
     * height above the nav bar. Content inside the Compose tree is then pushed above the
     * nav bar via explicit [navBarHeightPx] bottom padding (passed down to [KeyboardScreen]),
     * which is more reliable than [Modifier.navigationBarsPadding]
     * because inset dispatch inside IME windows is broken on some OEM ROMs.
     */
    private val keyboardHeightPx: Int
        get() {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            val screenHeight = wm.currentWindowMetrics.bounds.height()
            val navBar = navBarHeightPx
            val usableHeight = screenHeight - navBar
            val minContentPx = (MIN_KEYBOARD_CONTENT_HEIGHT_DP * resources.displayMetrics.density).toInt()
            return maxOf((usableHeight * 0.20f).toInt(), minContentPx) + navBar
        }

    /**
     * Apply [height] to both the compose view layout params and the IME window attributes.
     *
     * The [force] flag bypasses the equality guard on the view's layout params — necessary
     * after the keyboard window is hidden and reshown, because the system may have silently
     * overridden the actual window height while our [imeComposeView] still reports the old
     * cached value in its [android.view.ViewGroup.LayoutParams].
     */
    private fun applyWindowHeight(height: Int, force: Boolean = false) {
        val view = imeComposeView
        if (view == null) {
            // The framework sometimes reuses the decor view without calling onCreateInputView
            // again (mViewsCreated=true path). In that case imeComposeView is null but the
            // window still exists and must be resized directly.
            Log.d(TAG, "applyWindowHeight($height) — imeComposeView null, applying to window only")
            window?.window?.also { win ->
                val attrs = win.attributes
                if (!force && attrs.height == height) return
                attrs.height = height
                win.attributes = attrs
            }
            return
        }

        val currentHeight = view.layoutParams?.height ?: return
        Log.d(TAG, "applyWindowHeight($height) force=$force currentHeight=$currentHeight")
        if (!force && currentHeight == height) return

        view.layoutParams = view.layoutParams.also { it.height = height }

        window?.window?.also { win ->
            val attrs = win.attributes
            attrs.height = height
            win.attributes = attrs
        }

        view.requestLayout()
    }

    override fun onCreateInputView(): View {
        val initialHeight = keyboardHeightPx
        val navBarPx = navBarHeightPx
        val sideInsets = sideInsetsPx
        Log.d(TAG, "onCreateInputView initialHeight=$initialHeight")
        return ImeComposeView(
            context = this,
            lifecycleOwner = this,
            viewModelStoreOwner = this,
            savedStateRegistryOwner = this,
        ).also { view ->
            imeComposeView = view
            view.layoutParams = android.view.ViewGroup.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                initialHeight,
            )
            // Pin the window to the correct height immediately so the OS never briefly
            // shows a mis-sized IME frame before the first layout pass arrives.
            window?.window?.also { win ->
                val attrs = win.attributes
                attrs.height = initialHeight
                win.attributes = attrs
            }
            ViewCompat.requestApplyInsets(view)
            view.setKeyboardContent {
                ParakeetypeKeyboardTheme {
                    KeyboardScreen(
                        viewModel = keyboardViewModel,
                        onSwitchKeyboard = {
                            if (!switchToPreviousInputMethod()) {
                                (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
                                    .showInputMethodPicker()
                            }
                        },
                        onOpenCompanionApp = {
                            startActivity(
                                PermissionHelper.requestPermissionIntent()
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        },
                        keyboardContentHeightPx = initialHeight,
                        navBarHeightPx = navBarPx,
                        leftInsetPx = sideInsets.left,
                        rightInsetPx = sideInsets.right,
                    )
                }
            }
        }
    }

    /**
     * Never enter fullscreen (extract-text) mode - the keyboard panel is always compact.
     */
    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onStartInputView(editorInfo: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(editorInfo, restarting)
        if (firstInputView) {
            firstInputView = false
            if (SystemClock.elapsedRealtime() - createdAtMs < INSTANT_SWITCH_WINDOW_MS) {
                // The user just switched to this keyboard (e.g. with another keyboard's
                // microphone key); the VM checks whether instant mode is enabled.
                keyboardViewModel.requestInstantStart()
            }
        }
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        Log.d(TAG, "onFinishInputView finishingInput=$finishingInput")
        super.onFinishInputView(finishingInput)
        imeComposeView = null
    }

    /**
     * Report insets to the framework so the focused app scrolls its content above the
     * keyboard correctly, and so that the IME window properly intercepts touch events.
     *
     * The IME window height equals [keyboardHeightPx]. Setting
     * [Insets.contentTopInsets] and [Insets.visibleTopInsets] to 0 tells the framework
     * that the IME content occupies the full window height, so the app above scrolls up
     * by the full window height — exactly matching GBoard's behaviour.
     *
     * [Insets.TOUCHABLE_INSETS_FRAME] ensures the full window frame consumes all touch
     * events — without this the default TOUCHABLE_INSETS_VISIBLE mode would compute a
     * zero-height touchable region and let taps fall through to the app underneath.
     */
    override fun onComputeInsets(outInsets: Insets) {
        super.onComputeInsets(outInsets)
        outInsets.contentTopInsets = 0
        outInsets.visibleTopInsets = 0
        outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_FRAME
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        Log.d(TAG, "onStartInput restarting=$restarting")
        val connection = currentInputConnection ?: return
        keyboardViewModel.setTextInjector(
            TextInjector(
                connection,
                attribute ?: EditorInfo(),
                // Display-clean with the user's current language so the field gets the same
                // language-aware cleaning the repository's partial/final cleaning uses
                // (filler removal, number normalisation, structural). Reading the
                // StateFlow snapshot here is safe — currentLanguage is collected eagerly and
                // always has a value.
                //
                // isSentenceStart tells the cleaner whether the chunk head begins a
                // sentence: without it every frozen chunk / composing span would be
                // capitalised mid-sentence (the cleaner capitalises its first word).
                //
                // skipSpuriousPeriods: the spurious-period filter already ran on the FULL
                // transcript in the repository (partial + final). Re-running it here on a
                // frozen substring would misfire on the substring's first segment (the tail
                // of a longer sentence) and delete a genuine sentence-final period, so it
                // is skipped — the authoritative full-text periods are preserved.
                //
                // The user's word replacements are applied here and only here: the preview
                // shows them, while the injector keeps aligning on the model's own words.
                displayCleanFn = { text, isSentenceStart ->
                    text.cleanForDisplay(
                        isSentenceStart = isSentenceStart,
                        language = keyboardViewModel.currentLanguage.value,
                        formatNumbersAsDigits = keyboardViewModel.formatNumbersAsDigits.value,
                        replacements = keyboardViewModel.textReplacements.value,
                    )
                },
                splitsPhrase = { before, after ->
                    keyboardViewModel.textReplacements.value.splitsPhrase(before, after)
                },
            )
        )
        Log.d(TAG, "onStartInput - engine: ${inferenceBinder?.getEngineState()?.value}")
    }

    /**
     * Detects when the focused text field is cleared externally - the primary signal for
     * "the user pressed Send and the app wiped the EditText".
     *
     * Most messaging and chat apps clear the field in-place without triggering
     * [onFinishInput] / [onStartInput], so this callback is the only reliable hook.
     *
     * Strategy: the update is only interesting when the cursor moves to (0, 0).  We then
     * do a cheap two-byte IPC read to confirm the field is genuinely empty (as opposed to
     * the user merely clicking at the very start of a non-empty field).  If it is empty we
     * forward to [KeyboardViewModel.onFieldCleared], which resets [TextInjector] alignment
     * state and, if recording is active, restarts the capture with a fresh audio window.
     */
    override fun onUpdateSelection(
        oldSelStart: Int, oldSelEnd: Int,
        newSelStart: Int, newSelEnd: Int,
        candidatesStart: Int, candidatesEnd: Int,
    ) {
        super.onUpdateSelection(
            oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd
        )

        // Fast-path exit: the vast majority of selection updates have newSelStart > 0
        // (cursor after injected text, user tapped elsewhere, etc.).  Skip the IPC calls
        // unless the cursor landed at position 0.
        if (newSelStart != 0 || newSelEnd != 0) return

        // Also skip if the selection was already at (0,0) - no meaningful change occurred.
        if (oldSelStart == 0 && oldSelEnd == 0) return

        // Confirm the field is truly empty (cursor at 0 can also mean the user tapped at
        // the beginning of a non-empty field).
        val connection = currentInputConnection ?: return
        val before = connection.getTextBeforeCursor(1, 0)
        val after = connection.getTextAfterCursor(1, 0)
        if (before != null && before.isEmpty() && after != null && after.isEmpty()) {
            Log.d(TAG, "onUpdateSelection: field cleared externally → onFieldCleared")
            keyboardViewModel.onFieldCleared()
        }
    }

    override fun onFinishInput() {
        super.onFinishInput()
        keyboardViewModel.commitPartialAndStop()
        keyboardViewModel.setTextInjector(null)
    }
}




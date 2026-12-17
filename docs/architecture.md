# Parakeetype - Architecture Reference

> **Scope**: Authoritative technical reference for the Parakeetype Android IME codebase.
> Intended for developers adding features, new engines, or debugging the inference pipeline.
> For user-facing information see README.md; for potential future improvements see analysis.md.

---

## Table of Contents

1. High-Level Overview
2. Module and Package Map
3. Layer-by-Layer Architecture
4. Data Flow End to End
5. Key Interfaces and Sealed Classes
6. Sliding-Window Inference Details
7. Post-Processing Pipeline
8. Text Injection and Alignment
9. Model Registry and Import
10. Engine Implementations
11. Service and Lifecycle Management
12. State Machines
13. Build Configuration and ABI Splits
14. Testing Strategy
15. Extension Guide: Adding a New Engine
16. Key Conventions and Invariants

---

## 1. High-Level Overview

Parakeetype is a privacy-first Android Input Method Editor (IME). All speech recognition runs
on-device via ONNX Runtime; no audio ever leaves the device, and the app has no network access at all (no INTERNET permission).

    Active App (Text Field)
         | InputConnection API
    ParakeetypeInputMethodService    <- Android IME entry-point (LifecycleOwner + Compose UI)
         | KeyboardViewModel      <- UI state + capture lifecycle
         | binds to
    InferenceService              <- Foreground LifecycleService
         | InferenceRepository    <- Sliding-window buffer (<=30 s)
         |   SpeechEngine         <- Interface; swap models here (currently ParakeetEngine)
         | Flow<AudioChunk>
    AudioCaptureManager           <- 16 kHz / 16-bit / mono PCM
    SileroVadFilter               <- Neural VAD (Silero v6, ONNX) - primary
    RMSVadFilter                  <- Energy-threshold VAD - fallback

**Core design principles:**

- SpeechEngine is the *only* seam for adding a new ASR model. Nothing in the IME or service layer changes.
- InferenceService keeps the engine alive across keyboard hide/show cycles. With the *Keep model loaded* setting (`keep_model_loaded`, on by default) it also starts itself as a `microphone|specialUse` foreground service, which survives the unbind and keeps the model warm across keyboard switches; when the user opts out it is bound-only (destroyed — model unloaded — when the user switches to another IME and the IME unbinds). The microphone type (keepLoadedServiceTypes; specialUse only without RECORD_AUDIO) gives the process the microphone capability the Android 17 recognition-service binding no longer passes on. With *Load model on startup* (`load_model_on_startup`, on by default, only effective with keep-loaded) ModelAutostartReceiver starts it on BOOT_COMPLETED / MY_PACKAGE_REPLACED and on an alarm that ParakeetypeBackupAgent (fullBackupOnly, default rule-based full backup) schedules ~60 s after a restore, for which it kills the `:app` process so the restored settings apply (the alarm start only succeeds when Android allows background FGS starts, e.g. battery optimisation off). Background starts (and the service's own start from onCreate) mark the foreground state as needing a microphone refresh; the IME's onWindowShown calls InferenceBinder.ensureMicrophoneForeground, which restarts the foreground state with the microphone type while the keyboard is visible. All components run in the `:app` process; only the backup agent runs in the default process, the only one Android kills after a full backup — so backups (e.g. Seedvault) no longer unload the model. Engine loads go through loadEngine, which closes an engine the destroyed service no longer wants instead of leaking ~660 MB.
- Constructor injection only throughout; no field injection.
- No external SDKs that phone home (no analytics, no crash-reporting services). Crashes are logged locally only and shared by the user on request (`crash` package).

---

## 2. Module and Package Map

Single Gradle module (app). All Kotlin source lives under app/src/main/kotlin/ (package root org.schabi.parakeetype).

| Package | Key files | Responsibility |
|---|---|---|
| audio | AudioCaptureManager, MicCalibrationManager, SileroVadFilter, RMSVadFilter, VadFilter, SpeechEndpointer, AudioChunk, ClientAudioReader, PcmConverter, PermissionHelper | Mic capture, client-supplied audio (EXTRA_AUDIO_SOURCE), PCM chunking, Voice Activity Detection, end-of-speech detection, optional mic calibration |
| inference | SpeechEngine, ParakeetEngine, ChunkStreamingEngine, VoxtralEngine, SpeechEngineFactory, InferenceRepository, InferenceService, TranscriptResult, EngineState, PipelineDiagnostics, NumberNormaliser, TextReplacements, GrammarCorrector | ASR pipeline, sliding window, post-processing, foreground service |
| ime | ParakeetypeInputMethodService, TextInjector, TranscriptAligner, EnterAction | Keyboard service, composing text management, alignment |
| recognition | ParakeetypeRecognitionService, VoiceInputActivity, RecognitionSession, InferenceConnection, TranscriptAccumulator | Speech recognizer for other apps: android.speech RecognitionService and RecognizerIntent.ACTION_RECOGNIZE_SPEECH |
| settings/model | ModelId, ModelRegistry, ModelImporter, ModelStorageManager, ModelState, ModelViewModel | Model enumeration, single-archive import, SHA-256 verification, on-disk paths |
| settings/preferences | AppPreferences, PreferencesViewModel | DataStore-backed user preferences |
| settings/screens | HomeScreen, ModelScreen, PreferencesScreen, ReplacementsScreen, MicCalibrationScreen, PostProcessScreens | Settings Compose UI |
| ui/keyboard | KeyboardViewModel, KeyboardUiState, KeyboardScreen, ImeComposeView | IME Compose hosting, UI state |
| ui/keyboard/components | TalkButton, StatusIndicator, KeyboardActionButton | Keyboard UI sub-components |
| ui/theme | ParakeetypeKeyboardTheme | Compose theming |
| postprocess | LlmPostProcessor, LlamaNative, SelfCorrection, PostProcessorHost, PostProcessPolicy | Optional LLM post-processing (Qwen GGUF via llama.cpp) of finished transcripts in whitelisted apps: folds spoken self-corrections back in |
| settings/postprocess | PostProcessViewModel | Post-processing settings, model install state, launchable apps |
| crash | ParakeetypeApplication, CrashReporter, CrashReportDialog, CrashReportFormatter, LogcatReader | Local crash log: JVM uncaught-exception handler + ApplicationExitInfo (native crashes, ANRs), notification, Share dialog |

---

## 3. Layer-by-Layer Architecture

### 3.1 Audio Capture and VAD

**AudioCaptureManager**

- Opens AudioRecord with source DEFAULT (the vendor-recommended source), 16 kHz mono PCM-16. No application-side gain: DEFAULT arrives at a usable level.
- Emits 512-sample (32 ms) chunks (the frame size Silero v5+ requires) as a cold Flow<AudioChunk>.
- When the user has run mic calibration, applies the selected microphone via AudioRecord.setPreferredDevice (no-op when unset or the device is gone).
- On stop: drains the hardware buffer then waits HANGOVER_DRAIN_SAFETY_FRAMES = 20 frames (640 ms) to flush VAD hangover before the flow completes.

**VadFilter interface**

    interface VadFilter {
        fun process(chunk: AudioChunk, rms: Float): AudioChunk?  // null = silence, drop
        fun flush(): List<AudioChunk>                             // drain tail on stop
        fun isSpeechActive(): Boolean
        fun close()
    }

**SileroVadFilter** (primary)

- Silero VAD v6 ONNX (v6.2.3). Inputs: the last 64 samples of the previous chunk + the 512-sample chunk, the RNN state [2,1,128] and the sample rate; state and context are carried across chunks and reset by flush().
- Speech probability threshold: 0.3.
- Three layers: onset gate (1 frame/32 ms), pre-roll buffer (20 frames/640 ms lead-in), hangover (15 frames/480 ms).
- The model (silero_vad_v6.onnx) is not in the APK: it ships in the model archive and is loaded from the installed model's directory (ModelStorageManager.findVadModel).
- Falls back to RMSVadFilter if the ONNX model fails to load.

**RMSVadFilter** (fallback)

- Energy threshold with the same 3-layer onset/pre-roll/hangover structure.

**MicCalibrationManager / MicScorer** (optional, user-triggered)

- MicCalibrationScreen (settings) lists the input microphones, records a short reference clip on each, and ranks them with MicScorer (HF energy fraction + percentile SNR).
- The winning mic id is persisted (AppPreferences.preferredMicId) and applied to production capture via AudioRecord.setPreferredDevice; falls back to the system default when the device is no longer present.
- Strict opt-in: nothing runs unless the user opens the calibration screen.

---

### 3.2 Inference Pipeline

**SpeechEngine interface** - the single extension point for new models:

    interface SpeechEngine {
        val isLoaded: Boolean
        fun load(modelDir: File)
        fun transcribe(chunk: AudioChunk): TranscriptResult
        fun setLanguage(tag: String)
        fun setLanguageFilter(tags: List<String>)
        fun close()
    }

**SpeechEngineFactory** routes ModelId to a concrete engine implementation.

**InferenceRepository**

- Receives Flow<AudioChunk> from AudioCaptureManager.
- Maintains a rolling audio window (see Section 6).
- Emits Flow<TranscriptResult> consumed by KeyboardViewModel -> TextInjector.
- Applies an 8-step post-processing pipeline to every raw transcript (see Section 7).

**InferenceService**

- LifecycleService, bound by the IME; optionally a started `microphone|specialUse` foreground service (keep-loaded mode).
- Notification channel: parakeetype_inference, notification ID 1001.
- Owns the SpeechEngine instance; reloads on selectedModelId preference change.
- Uses a Mutex to protect engine swaps.
- Exposes StateFlow<EngineState> to bound clients.
- FileObserver on models/ directory detects newly imported models.
- Default: destroyed on the IME's final unbind (keyboard switch). Keep-loaded mode: started + foreground, survives the unbind; only critical memory pressure unloads the engine.

---

### 3.3 IME and Text Injection

**ParakeetypeInputMethodService**

- Extends InputMethodService; implements LifecycleOwner and SavedStateRegistryOwner to host Compose.
- Hosts the keyboard UI via ImeComposeView.
- Binds to InferenceService in onCreate and stays bound for the IME's lifetime (unbinds in onDestroy, i.e. when another keyboard is selected).
- Forwards InputConnection changes to TextInjector and KeyboardViewModel.
- Instant mode (`instant_mode`, opt-in): the system creates a new IME service on every switch to Parakeetype, so the first onStartInputView within 3 s of onCreate means "the user just switched here" (e.g. with another keyboard's microphone key; a default keyboard created at boot is shown much later). KeyboardViewModel.requestInstantStart then records as soon as the engine is ready — VAD forced on, talk button shown as if held — and a SpeechEndpointer stops capture after 2 s of silence following speech or 8 s without speech. Once the final text is committed the IME calls switchToPreviousInputMethod(); a session that ends in an error stays on the keyboard. Touching the talk button during the session keeps the keyboard open: a press (KeyboardViewModel.onTalkPress) turns it into a normal hold — release stops it, drag left locks it, the endpointer no longer applies — and a stop via the button ends it without switching.

**TextInjector**

- Manages all writes to the active InputConnection.
- Keeps the last 6 words (MUTABLE_WORD_COUNT = 6) as a composing (underlined) span via setComposingText; all earlier words are permanently committed.
- On WindowTrimmed: commits composing text minus the last TRIM_TAIL_WORD_COUNT uncertain tail words, clears lastPartial, re-anchors committedWords from actual field content.
- Two-layer alignment recovery (field-scan -> composing-commit fallback) handles complete divergence.
- Delegates new-content discovery to TranscriptAligner.

**TranscriptAligner** (pure / stateless)

- normalizeWord(), splitToWords(), wordsMatch().
- findNewContent(committed, partial) performs a 3-layer overlap search (see Section 8).
- Tolerates Parakeet attention drift and post-trim leading garbage tokens.

---

### 3.4 Settings and Model Lifecycle

**ModelId enum:**

| Value | storageDirName | Status |
|---|---|---|
| PARAKEET_ULTRA | parakeet-ultra | Active (default) |
| VOXTRAL_MINI | voxtral-mini-4b | Disabled (resource limits) |

> Warning: storageDirName must never change after release - it is the on-disk key for existing installations.

**ModelRegistry** maps each ModelId to a ModelInfo: display name, archiveUrl (the single-file ZIP the user downloads in the browser), ModelFile list with SHA-256 hashes, size estimate. ModelRegistry.all contains only models confirmed to run within acceptable resource limits on real devices.

**ModelStorageManager** stores all files in <filesDir>/models/<storageDirName>/. Checks the requiredFiles list (all ModelFile names) for readiness.

**ModelImporter** installs a model from the ZIP archive the user picked via the system file picker (SAF OpenDocument, no storage permission), verifies SHA-256 of every file and emits ModelState.Importing(progress). Parakeetype itself never downloads anything.

**AppPreferences** (DataStore, store name parakeetype_prefs): trigger_mode (String, default HOLD), instant_mode (Boolean, default false — listen on switching to the keyboard, switch back after the end of speech), delete_button_mode (String, DELETE_ALL | DELETE_LAST_SENTENCE, default DELETE_ALL), vad_sensitivity (Float, default 0.0), selected_model_id (String), postprocessing_enabled (Boolean, default true), show_pipeline_diagnostics (Boolean, default false), forced_language (String?, default null), format_numbers_as_digits (Boolean, default true), keep_model_loaded (Boolean, default true — runs InferenceService as a started foreground service so the model survives keyboard switches), load_model_on_startup (Boolean, default true — with keep_model_loaded, start that service after boot, app updates and restores), keyboard_position_portrait (String, CENTER | LEFT | RIGHT, default CENTER), keyboard_position_landscape (String, LEFT | RIGHT, default RIGHT), left_handed_mode (Boolean, default false — mirrors the keyboard button row: Enter on the left, drag right to lock), raw_mic_capture (Boolean, default false — true captures from AudioSource.UNPROCESSED to bypass AEC, needed for the speakerphone use case), preferredMicId (Int, default 0), text_replacements (String, default absent — the user's word / phrase replacement table, one `from<TAB>to` rule per line, see TextReplacements), llm_postprocess_enabled (Boolean, default false), llm_postprocess_model (String?, ModelId name, default null = best installed), llm_postprocess_apps (String, newline-separated package names), keep_llm_postprocess_loaded (Boolean, default true).

The home screen's overflow menu exports all settings except preferred_mic_id to a JSON file (`{"parakeetype_settings": 1, "settings": {...}}`) and imports one through the system file picker; an import replaces every exported setting, so settings the file lacks return to their defaults.

---

### 3.5 UI Layer

**KeyboardViewModel** bridges IME lifecycle, AudioCaptureManager, and InferenceRepository results into KeyboardUiState. Owns captureJob - the coroutine driving audio capture for a recording session.

**KeyboardUiState** (sealed class):

| State | Meaning |
|---|---|
| Idle | Keyboard visible, not recording |
| Listening | Mic open, VAD active |
| Processing(partial) | Partial transcript available |
| Transcribing | Final inference running |
| PostProcessing | The recording's text is typed; the LLM is rewriting it (talk button stays enabled, a new recording cancels it) |
| EngineLoading(reason) | Engine is being loaded |
| Error(reason, detail) | Unrecoverable error |

---

## 4. Data Flow End to End

    Microphone (PCM-16, 16 kHz, 480-sample chunks)
        |
    AudioCaptureManager  [peak-envelope normalisation]
        |  AudioChunk (float32)
    SileroVadFilter / RMSVadFilter  [silence suppression]
        |  AudioChunk (speech only)
    InferenceRepository  [rolling window, fires every 1 s once >=2 s buffered]
        |
    SpeechEngine.transcribe()  [ParakeetEngine: nemo128 -> encoder -> decoder/joint]
        |  raw transcript string
    cleanTranscript()  [8-step post-processing]
        |  TranscriptResult (Partial | Final | WindowTrimmed | Failure)
    KeyboardViewModel
        |-- KeyboardUiState --> KeyboardScreen (Compose)
        +-- TextInjector
                |  TranscriptAligner.findNewContent()
            InputConnection (setComposingText / commitText)
                |
            Active App Text Field

---

## 5. Key Interfaces and Sealed Classes

### TranscriptResult (sealed class)

| Variant | Fields | TextInjector action |
|---|---|---|
| Partial(text) | text: String | setComposingText - keep last 6 words mutable |
| Final(text, isUtteranceBoundary) | isUtteranceBoundary: Boolean | commitText; when isUtteranceBoundary=true do NOT stop capture |
| WindowTrimmed(stableWords) | stableWords: List<String> | Call resetAfterTrim(stableWords) immediately - skipping causes silent word drops |
| Failure(exception) | exception: Throwable | Log; surface to user via KeyboardUiState.Error |

### EngineState (sealed class)

Unloaded | Loading | Ready | Error(message: String)

### ModelState (sealed class)

NotDownloaded | Importing(progress: Float) | Ready

### PipelineDiagnostics

Counters: windowTrims, alignmentRecoveries, blanksDiscarded.
summary() returns e.g. "2T . 1R . 3B" or "OK" when all zero.

---

## 6. Sliding-Window Inference Details

Key constants in InferenceRepository:

| Constant | Value | Purpose |
|---|---|---|
| MIN_SAMPLES | 2 s | Minimum window before first partial fires |
| STRIDE_SAMPLES | 1 s | New inference every second of new audio |
| MAX_WINDOW_SAMPLES | 30 s | Hard ceiling |
| STABLE_STRIDES | 3 | Consecutive strides that must agree before audio trim |
| TRIGGER_WINDOW_SAMPLES | 6 s | Trim logic activates above this size |
| MIN_CONTEXT_SAMPLES | 4 s | Tail context kept after a stable-chunk trim |
| FORCE_TRIM_WINDOW_SAMPLES | 12 s | Aggressive trim when strides diverge |
| SILENCE_TRIM_STRIDES | 2 | Consecutive blank strides before proactive trim |
| SHORT_UTTERANCE_THRESHOLD_SAMPLES | 2.5 s | Below this the final flush uses the short-utterance path |
| MIN_PADDING_SAMPLES | 1.25 s | Tail zero-pad floor for short-utterance decodes |
| SHORT_UTT_LEAD_SILENCE_SAMPLES | 600 ms | Lead silence prepended to short-utterance decodes |
| CONFIDENCE_THRESHOLD | 0.55 | Legacy (non-Parakeet) final-confidence gate; the Parakeet short-utterance path uses a plausibility floor (≥2 word chars) instead |

**Trim triggers** (all emit TranscriptResult.WindowTrimmed):

1. Stable-prefix trim: last 3 partials share a common leading-word prefix -> trim audio corresponding to stable words, retain MIN_CONTEXT_SAMPLES tail.
2. Silence trim: 2 consecutive blank strides -> proactive trim regardless of prefix agreement.
3. Force trim: window > FORCE_TRIM_WINDOW_SAMPLES with no stable prefix -> unconditional trim.

**End of speech** (ending a recognizer or instant-mode session) is not taken from these boundaries but from SpeechEndpointer, fed with the VAD's raw per-frame speech probability (VadFilter.lastSpeechProbability via AudioCaptureManager.startCapture(onSpeechProbability)). The VAD's filtered output opens on one frame ≥ 0.3 and replays its 640 ms lead-in, so a breath or a tap on the phone looked like resumed speech and postponed an endpoint that waited past the boundary forever. SpeechEndpointer counts only 8 consecutive frames (256 ms) at ≥ 0.5 as speech (with Silero v6 the shortest words reach 12+; taps and breaths on their own never reach 0.5, a breath right after speech ~6) and measures the silence in frames from the last such run.

**Mid-session final**: when isSilenceBoundary is set on an AudioChunk, the repository emits Final(isUtteranceBoundary = true) without stopping capture (useful for long continuous dictation).

**Recording-stop final**: one final inference runs over the remaining window when the audio flow completes. **Short utterances** (< SHORT_UTTERANCE_THRESHOLD_SAMPLES) get a decode-context retry: the TDT decoder is extremely context-sensitive on short clips (real-model probes: 600 ms of leading silence flips blank decodes into correct words; trailing digital silence can flip a correct decode into blank). The primary attempt re-decodes the buffer from frame 0 with SHORT_UTT_LEAD_SILENCE_SAMPLES of silence prepended (and a tail zero-pad to MIN_PADDING_SAMPLES when still short). A decode is accepted when it contains a plausible word (≥2 letters/digits); if the lead attempt yields no word, one retry runs the original context (no lead), and the first attempt with a word wins. There is **no confidence gate** on the Parakeet short-utterance path: a correct-but-low-confidence decode is always emitted (the geometric-mean confidence of a single short word is fragile — one low-probability token, often the trailing period, can drag it below any fixed threshold — and other Parakeet tools emit whatever the model decodes rather than gating on confidence). A no-word decode in both contexts stays silent (no output, no warning) rather than emitting a hallucination.

---

## 7. Post-Processing Pipeline

Applied to every raw transcript string before wrapping in a TranscriptResult:

| Step | Operation |
|---|---|
| 1 | Filler-word removal (um, uh, hmm, etc.) |
| 2 | Stutter collapse (>=3x consecutive word repeats -> single instance) |
| 3 | Phrase-loop deduplication (repeated phrase sequences) |
| 3.5 | Spurious-period removal (`filterSpuriousPeriods`): strips mid-utterance periods produced by Parakeet TDT on prosodic pauses. A period is removed when it is **not** the final token AND either (a) the preceding word is a conjunction/preposition/article/determiner in `NON_SENTENCE_CLOSING_WORDS`, or (b) the sentence segment before the period is fewer than 5 words. Must run before step 8 (capitalisation) to prevent false sentence-start capitalisation. |
| 4 | Leading-dot strip (LEADING_DOTS_RE) |
| 5 | Leading-punctuation strip (LEADING_PUNCT_RE: ^[,;]+) |
| 6 | Multi-dot normalisation (two or more consecutive dots -> single dot) |
| 7 | Missing sentence-space repair (punctuation followed by capital letter without space) |
| 8 | Sentence-boundary capitalisation |

---

## 8. Text Injection and Alignment

### Composing span management (TextInjector)

    [... permanently committed words ...] [last 6 words -- composing span (underlined)]
                                           ^
                                           MUTABLE_WORD_COUNT boundary

- Every Partial: TranscriptAligner.findNewContent identifies genuinely new tokens; setComposingText updates the composing span.
- Every Final: finishComposingText + commitText flushes the composing span.
- Every WindowTrimmed: resetAfterTrim(stableWords) must be called immediately.
  - Commits all composing text except the last TRIM_TAIL_WORD_COUNT uncertain tail words.
  - Clears lastPartial.
  - Re-reads committedWords from the actual field content to re-anchor alignment.

### Three-layer overlap search (TranscriptAligner.findNewContent)

1. Full prefix match: check if partial starts with all committed words -> fast path, emit only the suffix.
2. Suffix-prefix overlap >=2 words: find the longest suffix of committed words that is a prefix of the new partial.
3. Interior scan >=2 words: slide a window across the partial looking for a matching subsequence.

If all three layers fail, the entire partial is returned as new content (alignment recovery, counted in PipelineDiagnostics.alignmentRecoveries).

---

## 9. Model Registry and Import

### Storage layout

    <filesDir>/models/
      parakeet-ultra/
        nemo128.onnx
        encoder.int8.onnx
        decoder.int8.onnx
        joiner.int8.onnx
        vocab.txt
      voxtral-mini-4b/    (placeholder - disabled)


### Install flow (no network access)

1. The model screen's *Download in browser* button opens ModelInfo.archiveUrl (for Parakeet Ultra the release asset itself, https://github.com/theScrabi/Parakeetype/releases/download/v0.6.0/parakeetype_models.zip, built by devtools/package-model.sh from the Hugging Face files; the import picker opens in the Downloads folder) with ACTION_VIEW; the browser downloads the single ZIP.
2. *Import model file* opens the SAF picker; the user selects the archive.
3. ModelImporter streams the ZIP once: entries whose file name (directories ignored) matches a ModelFile are written to models/.import-<storageDirName>/ while their SHA-256 is computed.
4. Any checksum mismatch, missing file, or non-ZIP input aborts and deletes the staging directory; the previous state is untouched.
5. On success the staging directory is renamed over models/<storageDirName>/ in one step; ModelStorageManager.isModelReady(modelId) then checks all files exist.

---

## 10. Engine Implementations

### ParakeetEngine (active)

Parakeet Ultra (Moondream's further-trained NVIDIA Parakeet-TDT 0.6B v3, sherpa-onnx export by mldecode), INT8 quantized, ~630 MB on disk. The export has no preprocessor, so the archive carries the nemo128.onnx of istupakov's v3 ONNX export (same front end). The IME deletes the directory of the former Parakeet-V3 model (models/parakeet-v3/) on start.

4-ONNX pipeline:

| Session | File | Input -> Output |
|---|---|---|
| Preprocessor | nemo128.onnx | Raw PCM float32 -> 128-dim log-mel spectrogram |
| Encoder | encoder.int8.onnx | Spectrogram -> [B, 640, T_enc] encoder features |
| Decoder | decoder.int8.onnx | Previous token + LSTM state -> [B, 640, 1] prediction output + next LSTM state (cached across blank frames) |
| Joiner | joiner.int8.onnx | One encoder frame + prediction output -> [B, 1, 1, 8198] logits |

- Tokenizer: SentencePiece-like vocabulary from vocab.json (1024 tokens + blank).
- Decoding: greedy TDT (Token-and-Duration Transducer). LSTM state is carried across strides.
- Logit tensor: first 1025 entries = token probabilities (vocab 1024 + blank); remainder = duration predictions. Only the greedy argmax is currently consumed.

### VoxtralEngine (disabled - resource limits)

Voxtral-Mini-4B-Realtime ONNX (~4 GB RAM requirement). Whisper-compatible log-mel preprocessing. Mistral decoder architecture with KV-cache.

---

## 10a. LLM Post-Processing (optional)

An optional second pass over a *finished* recording, by a small instruction-tuned LLM run by llama.cpp: Qwen3 1.7B (recommended, offered from ~7 GB reported RAM, i.e. 8 GB phones) or Qwen2.5 0.5B Instruct (offered on every phone). Both are GGUF Q4_K_M files (`model.gguf`), installed like speech models from one archive each (`devtools/package-postprocess-model.sh`, `ModelRegistry.postProcessing`; `ModelId.QWEN3_1_7B` / `QWEN2_5_0_5B`, never selectable as speech models).

- **Runtime.** llama.cpp (`app/src/main/cpp/llama.cpp`, pinned upstream release) behind a small JNI wrapper (`llm_jni.cpp`, `LlamaNative`): greedy decoding, the fixed prompt part's KV cache kept in sequence 0 and reused, cancellation polled per token. Built through CMake for arm64-v8a and x86_64 (emulator) only, with `GGML_BACKEND_DL` + `GGML_CPU_ALL_VARIANTS` (one library per CPU feature level, the best loaded at runtime), nothing downloaded at build time (no KleidiAI, no OpenMP). On other ABIs the feature is hidden. ONNX Runtime was dropped for this model: the onnx-community int4 / int8 exports resolved ~1 of 8 self-corrections where the GGUF Q4_K_M build resolves 6–7 (same prompt).

- **Scope.** Only spoken self-corrections are folded back in ("bread, milk, honey? Oh wait, no honey, but cherries" → "bread, milk and cherries"), at most 150 words. Parakeet already gets punctuation, casing and spelling right; asking a 1.7B model to also repair misheard words fixed none and made the corrections worse. The model only runs when the transcript contains a correction word (`SelfCorrection.hasCue`: no / wait / I mean / nein / ich meine / non / anzi / perdón …). The system prompt is language-neutral with five examples; Qwen3 runs in non-thinking mode (` /no_think` + empty `<think>` block; thinking mode resolved no more and took 10–40x longer).
- **Guard.** `LlmPostProcessor.guard` keeps the input when the output is empty, hit the token limit, starts like an explanation, or changes the word count beyond 0.4–1.6x; `SelfCorrection.accept` then requires the shape of a correction: words only removed (a joiner such as and/und/e may be added, at most 2 kept words moved), the removed part contains a correction word and words spoken before it (the earlier version), and a word after it stays (the later version). This rejects keeping the wrong alternative ("green. Wait, no, blue" → "green"), keeping both ("two, no, three" → "two, three") and dropped tails.
- **Host.** `PostProcessorHost` lives in `InferenceService` (binder `getPostProcessor()`). It loads the resolved model lazily (`PostProcessModels.resolve`: user choice → best offered installed → any installed), unloads it 60 s after use unless `keep_llm_postprocess_loaded`, on memory pressure (before the speech engine) and on `onDestroy`; with keep-loaded it loads as soon as the feature is enabled with at least one app. No language detection: the cue filter and the guard stand in for it.
- **Keyboard.** On the recording's last `Final` (not an utterance boundary) `KeyboardViewModel` checks `appliesTo(EditorInfo.packageName)`, reads back the recording's text (`TextInjector.takeRecordingText`: the field text before the cursor captured just before the recording's first write is the prefix; anything after it is the recording), shows `PostProcessing`, runs the model (30 s timeout) and swaps the text only if the field still ends with exactly that text (`replaceRecordingText`, one batch edit). Untracked fields (> 10 000 chars before the cursor, password / non-composing editors) are left alone.
- **Recognition service / voice-input sheet.** A non-segmented session's result is post-processed before `onResult` when the calling package (`getCallingAttributionSource().packageName`, `getCallingActivity()`) is whitelisted and no word timings were requested.
- **App whitelist.** Launchable apps only (manifest `<queries>` for MAIN/LAUNCHER, no `QUERY_ALL_PACKAGES`).

## 11. Service and Lifecycle Management

### Binding lifecycle

    ParakeetypeInputMethodService.onCreate()
        -> bindService(InferenceService, BIND_AUTO_CREATE)

    ParakeetypeInputMethodService.onDestroy()          (user switched to another keyboard)
        -> unbindService(InferenceService)
               keep-loaded mode (default): service is started + foreground -> stays alive, engine warm
               opted out:                  last client gone -> service destroyed -> engine closed

    AppPreferences.keepModelLoaded (DataStore Flow, observed in InferenceService.onCreate)
        true  -> startForegroundService(self) -> onStartCommand -> startForeground(SPECIAL_USE), START_STICKY
        false -> stopForeground(REMOVE) + stopSelf()  (service lives on while still bound)

Memory pressure: by default RUNNING_LOW / RUNNING_CRITICAL / MODERATE / COMPLETE close the engine; in keep-loaded mode only RUNNING_CRITICAL / onLowMemory do. The IME reloads it on the next onWindowShown via InferenceBinder.reloadIfNeeded().

### Engine reload on model change

    AppPreferences.selectedModelId (DataStore Flow)
        -> InferenceService observer
               -> acquire Mutex
               -> close old SpeechEngine
               -> SpeechEngineFactory.create(newModelId)
               -> engine.load(modelDir)
               -> emit EngineState.Ready
               -> release Mutex

### FileObserver integration

InferenceService watches <filesDir>/models/ for CLOSE_WRITE / MOVED_TO events. The observer only watches the models/ root (not subdirectories); ModelImporter's final directory rename (MOVED_TO) is what triggers the reload check, so a new model loads without an app restart.

### Speech recognizer for other apps (recognition package)

Two entry points bind the same InferenceService as the IME (via InferenceConnection), so all of them share one loaded model:

    ParakeetypeRecognitionService (android.speech.RecognitionService, exported, meta-data @xml/recognition_service)
        client SpeechRecognizer created   -> onCreate -> bind InferenceService (model starts loading)
        startListening(intent)            -> RecognitionSession on an attribution context built from
                                             Callback.getCallingAttributionSource (mic use is attributed
                                             to the calling app; the platform already checked its RECORD_AUDIO)
        stopListening / cancel            -> RecognitionSession.stop() / cancel()
        checkRecognitionSupport (API 33+) -> the 25 Parakeet v3 languages, installed or supported
        model not loaded yet              -> toast "Loading transcription engine…" (the service has no UI)
        no model installed                -> toast "Open Parakeetype to install one" + ERROR_LANGUAGE_UNAVAILABLE
                                             (a background service may not start a dialog activity)
        (Android suppresses both toasts while Parakeetype's notifications are disabled)

    VoiceInputActivity (RecognizerIntent.ACTION_RECOGNIZE_SPEECH, translucent Compose sheet)
        -> requests RECORD_AUDIO if needed -> RecognitionSession -> EXTRA_RESULTS / EXTRA_CONFIDENCE_SCORES
           (or EXTRA_RESULTS_PENDINGINTENT); leaving the activity cancels; while the model loads the
           sheet's title shows the keyboard's "Loading transcription engine…" text

RecognitionSession starts capture at once and buffers it in an unlimited channel while InferenceConnection.awaitRepository() waits for EngineState.Ready (reloading a memory-pressure unload; no model installed -> ERROR_LANGUAGE_UNAVAILABLE); when an installed model has to load first, Listener.onModelLoading(true / false) brackets the wait. VAD is always on and feeds a SpeechEndpointer, which ends a normal session (end of speech = 1 s of silence after sustained speech; EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS / _MINIMUM_LENGTH_MILLIS change it), 8 s without speech ends it with ERROR_SPEECH_TIMEOUT, and EXTRA_SEGMENTED_SESSION (API 33+) reports each utterance via segmentResults until stopped. TranscriptAccumulator rebuilds the full text from the TranscriptResult stream (finals + current partial; WindowTrimmed on the legacy path is merged with TranscriptAligner.findNewContent). EXTRA_AUDIO_SOURCE (client-supplied raw PCM in a file or pipe, format from EXTRA_AUDIO_SOURCE_ENCODING / _CHANNEL_COUNT / _SAMPLING_RATE, default 16-bit mono 16 kHz) replaces the microphone: ClientAudioReader converts it with PcmConverter to 16 kHz mono and emits the same VAD-filtered 32 ms chunks into a bounded queue (the input is read faster than real time); the endpointer's end of speech stops the reader on that frame, end of input ends the session like stop(), unsupported formats get ERROR_CLIENT, Parakeetype needs no RECORD_AUDIO of its own for it, and readyForSpeech is reported right at the session start instead of on the first frame (clients such as Duolingo write to the pipe only after it); EXTRA_LANGUAGE is ignored (Parakeet detects the language itself). Microphone sessions pass the raw PCM16 audio to bufferReceived (AudioCaptureManager.startCapture(onAudio), before VAD). onTriggerModelDownload has nothing to download: the ModelDownloadListener overload (API 34+) reports onSuccess when the model is installed, otherwise ERROR_LANGUAGE_UNAVAILABLE, and both overloads show the install-a-model toast when it is missing. Language detection (API 34+, EXTRA_ENABLE_LANGUAGE_DETECTION / EXTRA_ENABLE_LANGUAGE_SWITCH): Parakeet reports no language, so LanguageTracker guesses it from the transcript's last clauses (>= 3 words, languageDetectionText) with the system's on-device TextClassifier.detectLanguage (TextClassifierLanguageDetector; AOSP's ExtServices provides it, also without Google apps - no fallback detector), limited to the allowed languages (else Parakeet's), and reports each change through languageDetection before the result; a change counts as LANGUAGE_SWITCH_RESULT_SUCCEEDED, since the model follows it without a switch. When classification is not possible (no classifier, an error, or the NO_OP fallback's empty answer) and nothing was reported yet, it reports "und" with LANGUAGE_DETECTION_CONFIDENCE_LEVEL_UNKNOWN once. Word timings (API 34+, EXTRA_REQUEST_WORD_TIMING / EXTRA_REQUEST_WORD_CONFIDENCE, only when the client asks - the keyboard never requests them): results and segmentResults carry RECOGNITION_PARTS, one RecognitionPart per word with its punctuation, with the timestamp (ms from the session start) and/or the confidence level (geometric mean of the word's token probabilities, wordConfidenceLevel) as requested. The TDT decoder records the encoder frame (80 ms) and log-probability of each token (ChunkDecodeResult.tokenFrames / tokenLogProbs); InferenceRepository.transcribe(wordTimings = true) groups the tokens into SentencePiece words, maps their frames back to capture positions through AudioChunk.timestampMs (the chunk's position since capture start - the VAD drops silence, so sample positions alone are not enough; CapturePositions) and aligns them with the post-processed text by edit distance (alignWordTimings: a replaced word such as "2025" takes the timing of its first raw word, removed fillers are dropped) into TranscriptResult.Final.words.

AudioCaptureManager builds its AudioRecord with AudioRecord.Builder.setContext(context) — that is what carries the attribution — and reports the raw level of every chunk through the optional onLevel callback (used for rmsChanged).

---

## 12. State Machines

### Engine state

    Unloaded --load()--> Loading --success--> Ready
                             |                  |
                             +--failure--> Error(message)
                                                |
                                           retry load()--> Loading

### Model install state

    NotDownloaded --import--> Importing(0..1) --verified + renamed--> Ready
                                   |
                  cancel / SHA-256 fail / missing file / not a ZIP
                                   v
                             NotDownloaded   (message shown in a snackbar)

### Keyboard UI state

    Idle --tap mic--> Listening --audio buffered--> Processing(partial)
     ^                    |                               |
     |              release mic                    recording stop
     |                    v                               v
     +--------------- Transcribing <---------- (final inference)
                           |
                      inject text
                           v
                         Idle

---

## 13. Build Configuration and ABI Splits

- compileSdk 37, minSdk 31 (Android 12+), targetSdk 37
- versionCode 12, versionName 0.4.0
- Kotlin 2.4.20, AGP 9.4.1, JVM target 11
- buildFeatures: compose = true, buildConfig = true
- Release: isMinifyEnabled = true, isShrinkResources = true, ProGuard enabled

**ABI splits:**

| ABI | Code offset | versionCode formula |
|---|---|---|
| armeabi-v7a | x1 | defaultVersionCode * 10 + 1 |
| arm64-v8a | x2 | defaultVersionCode * 10 + 2 |
| universal | x0 | defaultVersionCode * 10 + 0 |

dependenciesInfo { includeInApk = false; includeInBundle = false } - required for F-Droid reproducibility.

Repositories: Google, MavenCentral, Gradle Plugin Portal only.

---

## 14. Testing Strategy

All unit tests in app/src/test/kotlin/org/schabi/parakeetype/.
testOptions { unitTests.isReturnDefaultValues = true }.

The model (incl. the Silero VAD) is not in the repository; devtools/fetch-test-model.sh downloads it from the pinned release page. The speech WAV fixtures (app/src/test/resources/audio/, git-ignored) are internal development data and not published. Tests that need either skip themselves (JUnit Assume) when they are missing.

| Test file | What it covers |
|---|---|
| audio/AudioChunkTest | AudioChunk data class, normalisation |
| audio/MicScorerTest | Mic quality scoring (HF fraction, percentile SNR) |
| audio/RMSVadFilterTest | Energy VAD onset/hangover logic |
| audio/PcmConverterTest | Client PCM decoding (8/16/24/32-bit, float), channel downmix, resampling to 16 kHz |
| audio/ClientAudioReaderTest | Client audio framing into 512-sample chunks, stop from the endpointer callback |
| ime/TranscriptAlignerTest | All 3 layers of findNewContent |
| ime/TextInjectorTest | Composing span management, trim resets |
| inference/InferenceRepositoryTest | Sliding-window buffering strategy (stride/trim constants) |
| inference/InferenceRepositoryPipelineTest | Full pipeline integration |
| inference/HumanSpeechPipelineTest | Human speech patterns: pauses, restarts, trailing-off, force-trim |
| inference/ShortUtterancePipelineTest | Short-utterance decode-context retry: no-lead-in word, VAD path, silence/noise no-Final (real model) |
| inference/ParakeetEngineRealAudioTest | One-shot engine path against WAV fixtures (real model) |
| inference/RealAudioPipelineTest | Full-stack streaming dictation, pipe-* no-loss/no-duplication battery (real model) |
| inference/StreamingParityTest | Streaming vs one-shot output parity across fixtures (real model) |
| inference/CleanTranscriptTest | All 8 post-processing steps |
| inference/CollapsePhrasesTest | Phrase-loop deduplication |
| inference/CollapseStuttersTest | Stutter collapse |
| inference/ScriptHallucinationTest | Script-consistency hallucination filter, 20% threshold boundary |
| inference/ParakeetAllLanguagesTest | Post-processing does not block or corrupt any Parakeet-supported language's script |
| inference/ParakeetLanguageTest | Language forcing threads into cleanTranscript (EN vs DE filler/disfluency handling) |
| inference/NumberNormaliserTest | Number-word to digit normalisation |
| inference/TextReplacementsTest | User word / phrase replacements: whole-word matching, ordering, encoding, CSV import / export, merging |
| settings/preferences/SettingsExportTest | Settings export / import round trip: restored values, defaults for missing ones, microphone id kept, non-export files rejected |
| inference/GrammarCorrectorTest | GrammarCorrector implementations and repository integration |
| inference/TranscriptResultTest | TranscriptResult sealed class |
| inference/WavReaderTest | WAV parsing, resampling, channel downmix |
| e2e/GoldenPathTest | End-to-end repository + TextInjector golden paths |

Test helpers: RealAudioTestUtils (model-dir resolution, WER), WavReader, FakeSpeechEngine, FakeInputConnection.

**CI behaviour:** the real-model tests resolve the model directory (-Dtest.model.dir > $PARAKEETYPE_TEST_MODEL_DIR > ~/.cache/parakeetype-test-model/parakeet-ultra/) and skip themselves (JUnit Assume) when it is absent — so the CI pipeline always runs the model-free suite, while a local machine with the model present runs everything.

Instrumented tests (device/emulator required) in app/src/androidTest/, run with ./gradlew connectedAndroidTest.

---

## 15. Extension Guide: Adding a New Engine

1. **ModelId**: add a new enum value with a stable storageDirName. Never change existing values.
2. **ModelRegistry**: add a ModelInfo (display name, archiveUrl of the single-file ZIP, ModelFile list with SHA-256 hashes, size estimate) and publish the archive. Add to ModelRegistry.all only when confirmed to run within acceptable resource limits on real devices.
3. **New engine class** under inference/: implement SpeechEngine.
4. **SpeechEngineFactory**: add a branch for the new ModelId.

No changes required in InferenceRepository, InferenceService, TextInjector, or any IME class.

---

## 16. Key Conventions and Invariants

| Rule | Details |
|---|---|
| No field injection | Constructor injection only throughout |
| val over var | Avoid nullable types unless genuinely optional |
| No external telemetry | No analytics, crash-reporting SDKs, or SDKs that phone home; the local crash log is only shared by the user |
| Model storage | <filesDir>/models/<storageDirName>/ - no external storage permission |
| SHA-256 verification | Required for all model files on import; add hashes to ModelFile entries |
| No network access | No INTERNET / ACCESS_NETWORK_STATE permission (stripped from onnxruntime's manifest via tools:node="remove"); models come from a single user-downloaded ZIP |
| storageDirName immutability | Changing it breaks existing installations |
| WindowTrimmed handling | TextInjector.resetAfterTrim(stableWords) must be called immediately on every WindowTrimmed event - skipping causes silent word drops on every stride after a window trim |
| Final(isUtteranceBoundary=true) | Do NOT stop audio capture - used for mid-session sentence boundaries in long dictation |
| InferenceService stop | Default: destroyed on the IME's final unbind. Keep-loaded mode: started foreground service, survives the unbind until the setting is turned off |
| Kotlin code style | kotlin.code.style=official |

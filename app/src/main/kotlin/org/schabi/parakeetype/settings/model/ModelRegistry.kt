package org.schabi.parakeetype.settings.model

import org.schabi.parakeetype.inference.CohereEngine
import org.schabi.parakeetype.inference.NativeRuntime

/**
 * The pinned release page that hosts the single-file model archives as release assets.
 * The app itself never contacts it (it has no INTERNET permission) - the URL is only
 * handed to the user's browser. Build the archive with `devtools/package-model.sh`.
 */
private const val MODEL_ARCHIVE_RELEASE =
    "https://github.com/theScrabi/Parakeetype/releases/tag/v0.8.0"

/** Direct download link of the Parakeet Ultra archive (a release asset of [MODEL_ARCHIVE_RELEASE]). */
private const val PARAKEET_ULTRA_ARCHIVE =
    "https://github.com/theScrabi/Parakeetype/releases/download/v0.8.0/parakeet-ultra_model.zip"

/** Direct download link of the Parakeet Lithuanian archive (a release asset of [MODEL_ARCHIVE_RELEASE]). */
private const val PARAKEET_LITHUANIAN_ARCHIVE =
    "https://github.com/theScrabi/Parakeetype/releases/download/v0.8.0/parakeet-lithuanian_model.zip"

/** Direct download link of the Cohere Transcribe 2 Nano archive (a release asset of [MODEL_ARCHIVE_RELEASE]). */
private const val COHERE_NANO_ARCHIVE =
    "https://github.com/theScrabi/Parakeetype/releases/download/v0.8.0/cohere_model.zip"

/**
 * The Silero VAD v6 model (MIT). It ships in every model archive (not in the APK), so it lives in
 * the installed model's directory; see [ModelStorageManager.findVadModel].
 */
const val SILERO_VAD_FILE = "silero_vad_v6.onnx"

/** The pinned Silero VAD v6 every model archive contains. */
private val SILERO_VAD = ModelFile(SILERO_VAD_FILE, "1a153a22f4509e292a94e67d6f9b85e8deb25b4988682b7e174c65279d8788e3")

/**
 * One file of an installed model.
 *
 * @param filename Name of the file inside the model directory (and inside the archive).
 * @param sha256   Expected lowercase-hex SHA-256 digest, or `null` to skip verification.
 */
data class ModelFile(
    val filename: String,
    val sha256: String? = null,
)

/**
 * All metadata needed to display, install, store, and identify a speech model.
 *
 * A model is installed from a **single ZIP archive** that the user downloads in their
 * browser from [archiveUrl] and then imports via the system file picker
 * ([ModelImporter]). Every entry is matched by file name (directories inside the archive
 * are ignored) and verified against [ModelFile.sha256].
 */
data class ModelInfo(
    val id: ModelId,
    val displayName: String,
    val description: String,
    /** Approximate installed size displayed in the UI. */
    val approximateSizeMb: Int,
    /** Browser download URL of the single-file model archive. */
    val archiveUrl: String,
    /** Files the archive must contain; all must be present for the model to be ready. */
    val files: List<ModelFile>,
    /** The languages the model recognises well (ISO 639-1 codes); empty for non-speech models. */
    val languages: Set<String> = emptySet(),
    /** Runs on the app's native library (transcribe.cpp on ggml), which not every ABI has. */
    val needsNativeRuntime: Boolean = false,
) {
    /** Files that must be present and non-empty for [ModelStorageManager.isModelReady]. */
    val requiredFiles: List<String> get() = files.map { it.filename }
}

/**
 * Central registry of all supported speech recognition models.
 *
 * Add a new [ModelInfo] entry here and a corresponding [ModelId] value to expose a new
 * model in the model-management UI without touching any other code.
 */
object ModelRegistry {

    /**
     * Every speech model, recommended first. Includes models this device cannot run; the UI
     * offers [available].
     */
    val all: List<ModelInfo> =
        listOf(cohereNano, parakeetUltra, parakeetLithuanian) // for now removed voxtralMini as I could not get it to run on-device within reasonable resource limits

    /** The speech models this device can run (the GGUF ones need the native library's ABI). */
    val available: List<ModelInfo>
        get() = all.filter { !it.needsNativeRuntime || NativeRuntime.isSupported }

    private val byId: Map<ModelId, ModelInfo> = all.associateBy { it.id }

    /** Returns the [ModelInfo] for [id], throwing if the ID is not registered. */
    operator fun get(id: ModelId): ModelInfo =
        byId[id] ?: error("ModelRegistry: unknown ModelId $id")
}

/** The 25 European languages of Parakeet TDT 0.6B v3 (and so of Parakeet Ultra). */
private val PARAKEET_V3_LANGUAGES = setOf(
    "bg", "hr", "cs", "da", "nl", "en", "et", "fi", "fr", "de", "el", "hu", "it", "lv", "lt",
    "mt", "pl", "pt", "ro", "sk", "sl", "es", "sv", "ru", "uk",
)

// Cohere Transcribe 2 Nano (Cohere Labs, Apache 2.0) as the Q4_K_M GGUF conversion by
// handy-computer for transcribe.cpp, which runs it on the native ggml runtime (CohereEngine).
private val cohereNano = ModelInfo(
    id = ModelId.COHERE_NANO,
    displayName = "Cohere Transcribe 2 Nano",
    description = "Cohere's speech model (450M parameters, 4-bit) for English, French, German, Italian, " +
            "Spanish, Portuguese, Greek, Dutch, Polish, Chinese, Japanese, Korean, Vietnamese and " +
            "Arabic. The most accurate model for these languages.",
    approximateSizeMb = 340,
    // The unmodified GGUF from https://huggingface.co/handy-computer/cohere-transcribe-2.0-nano-gguf,
    // packed by devtools/package-model.sh.
    archiveUrl = COHERE_NANO_ARCHIVE,
    files = listOf(
        ModelFile(CohereEngine.MODEL_FILE, "96685bb54510d43e6cd7c729d02931a232466721cc4de3cec5d5d4f3438bcf81"),
        SILERO_VAD,
    ),
    languages = CohereEngine.LANGUAGES,
    needsNativeRuntime = true,
)

// Moondream's further-trained Parakeet TDT 0.6B v3 in the sherpa-onnx layout
// (separate decoder / joiner, 640-dim encoder output).
private val parakeetUltra = ModelInfo(
    id = ModelId.PARAKEET_ULTRA,
    displayName = "Parakeet Ultra",
    description = "NVIDIA's Parakeet TDT v3 further trained by Moondream, for on-device ASR in English " +
            "and 24 other european languages like DE, FR, ES, IT, RU etc. Robust against background " +
            "noise, very fast and compact. Works on every device.",
    approximateSizeMb = 630,
    // Built from https://huggingface.co/mldecode/parakeet-ultra-onnx-int8 by devtools/package-model.sh.
    archiveUrl = PARAKEET_ULTRA_ARCHIVE,
    files = listOf(
        ModelFile("encoder.int8.onnx", "181382735a719c75076d13658dc4418de4b566aef39935ca0f8f55da16928f4e"),
        ModelFile("decoder.int8.onnx", "0ba8ace2de04bb2d9a6b20ed2d67138c23df4a385f268438df0ff200502de77a"),
        ModelFile("joiner.int8.onnx", "20ae4350c2484ba607d94f08ef25ae3ead762d8aaf70753758ffcc504e255ebb"),
        ModelFile("nemo128.onnx", "a9fde1486ebfcc08f328d75ad4610c67835fea58c73ba57e3209a6f6cf019e9f"),
        ModelFile("vocab.txt", "d58544679ea4bc6ac563d1f545eb7d474bd6cfa467f0a6e2c1dc1c7d37e3c35d"),
        SILERO_VAD,
    ),
    languages = PARAKEET_V3_LANGUAGES,
)

// Parakeet TDT 0.6B v3 fine-tuned on Lithuanian (kmynas v4 by Kristijonas Jakubsonas, CC BY 4.0),
// re-exported into the same layout as Parakeet Ultra (640-dim encoder output, separate
// decoder / joiner) so it runs on ParakeetEngine unchanged. Vocabulary 8196 + blank, 5 durations.
private val parakeetLithuanian = ModelInfo(
    id = ModelId.PARAKEET_LITHUANIAN,
    displayName = "Parakeet Lithuanian",
    description = "Parakeet TDT v3 fine-tuned for Lithuanian (kmynas v4 by Kristijonas Jakubsonas, " +
            "trained on the LIEPA-3 corpus). Recognises Lithuanian far better than the default model; " +
            "for other languages use Parakeet Ultra.",
    approximateSizeMb = 910,
    // Converted from https://huggingface.co/kristijonas/kmynas-parakeet-lt-v4; the archive's NOTICE.txt lists the changes.
    archiveUrl = PARAKEET_LITHUANIAN_ARCHIVE,
    files = listOf(
        ModelFile("encoder.int8.onnx", "8f4dafb7d62ae117dc5f1133d44457b6ae8d4f91e6d899588581a519f14319dc"),
        ModelFile("decoder.int8.onnx", "78246a6d979ddecf47b3c66b2c332a32cb60abef75b019692b78f2bcb3d9aad2"),
        ModelFile("joiner.int8.onnx", "0c965ab9c66720bb101ca6457c3c54dfd6d7780b668e8d0b641abef459b49cf5"),
        ModelFile("nemo128.onnx", "a9fde1486ebfcc08f328d75ad4610c67835fea58c73ba57e3209a6f6cf019e9f"),
        ModelFile("vocab.txt", "fab30a2363a8eccd053cf0def763db0b2f9e37a4b321070698f36da013e448e4"),
        SILERO_VAD,
    ),
    languages = setOf("lt"),
)

// Q4-quantised variant: audio_encoder_q4 (661 MB) + embed_tokens_q4 (258 MB)
//                       + decoder_model_merged_q4 (~2.3 GB) + tokenizer.json
// Total ≈ 3 300 MB - suitable only for high-end devices with ≥ 6 GB RAM.
// Source: https://huggingface.co/onnx-community/Voxtral-Mini-4B-Realtime-2602-ONNX (no archive published).
@Suppress("unused")
private val voxtralMini = ModelInfo(
    id = ModelId.VOXTRAL_MINI,
    displayName = "Voxtral Mini 4B (Q4)",
    description = "Mistral-based multilingual speech model from onnx-community. " +
            "Q4-quantised (~3.3 GB) - requires a high-end device with ample storage.",
    approximateSizeMb = 3_300,
    archiveUrl = "$MODEL_ARCHIVE_RELEASE/voxtral-mini-4b-q4.zip",
    files = listOf(
        ModelFile("audio_encoder_q4.onnx"),
        ModelFile("audio_encoder_q4.onnx_data"),
        ModelFile("embed_tokens_q4.onnx"),
        ModelFile("embed_tokens_q4.onnx_data"),
        ModelFile("decoder_model_merged_q4.onnx"),
        ModelFile("decoder_model_merged_q4.onnx_data"),
        ModelFile("decoder_model_merged_q4.onnx_data_1"),
        ModelFile("tokenizer.json"),
        ModelFile("tokenizer_config.json"),
        ModelFile("generation_config.json"),
    ),
)

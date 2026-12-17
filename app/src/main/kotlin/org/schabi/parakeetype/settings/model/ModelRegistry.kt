package org.schabi.parakeetype.settings.model

/**
 * The pinned release page that hosts the single-file model archives as release assets.
 * The app itself never contacts it (it has no INTERNET permission) - the URL is only
 * handed to the user's browser. Build the archive with `devtools/package-model.sh`.
 */
private const val MODEL_ARCHIVE_RELEASE =
    "https://github.com/theScrabi/Parakeetype/releases/tag/v0.6.0"

/** Direct download link of the Parakeet Ultra archive (a release asset of [MODEL_ARCHIVE_RELEASE]). */
private const val PARAKEET_ULTRA_ARCHIVE =
    "https://github.com/theScrabi/Parakeetype/releases/download/v0.6.0/parakeetype_models.zip"

/**
 * The release that will host the post-processing model archives (built with
 * devtools/package-postprocess-model.sh). Like the speech models, only the user's browser opens it.
 */
private const val POSTPROCESS_ARCHIVE_RELEASE =
    "https://github.com/theScrabi/Parakeetype/releases/download/v0.8.0"

/**
 * The Silero VAD v6 model. It ships in the model archive (not in the APK), so it lives in the
 * installed model's directory; see [ModelStorageManager.findVadModel].
 */
const val SILERO_VAD_FILE = "silero_vad_v6.onnx"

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

    //    val all: List<ModelInfo> = listOf(parakeetUltra, voxtralMini)
    val all: List<ModelInfo> =
        listOf(parakeetUltra, parakeetLithuanian) // for now removed voxtralMini as I could not get it to run on-device within reasonable resource limits

    /**
     * The language models of the optional LLM post-processing, best first. Kept out of [all]:
     * they are no speech models (the model screen, the VAD lookup and the engine factory only
     * know [all]). Installed like speech models, into `models/<storageDirName>/`.
     */
    val postProcessing: List<ModelInfo> = listOf(qwen3, qwen25)

    private val byId: Map<ModelId, ModelInfo> = (all + postProcessing).associateBy { it.id }

    /** Returns the [ModelInfo] for [id], throwing if the ID is not registered. */
    operator fun get(id: ModelId): ModelInfo =
        byId[id] ?: error("ModelRegistry: unknown ModelId $id")
}

// Moondream's further-trained Parakeet TDT 0.6B v3 in the sherpa-onnx layout
// (separate decoder / joiner, 640-dim encoder output).
private val parakeetUltra = ModelInfo(
    id = ModelId.PARAKEET_ULTRA,
    displayName = "Parakeet Ultra (Default)",
    description = "NVIDIA's Parakeet TDT v3 further trained by Moondream, for on-device ASR in English " +
            "and 24 other european languages like DE, FR, ES, IT, RU etc. Robust against background " +
            "noise, very fast and compact - the recommended choice for most devices. " +
            "The archive also contains the Silero VAD model, which filters out silence " +
            "before transcription.",
    approximateSizeMb = 630,
    // Built from https://huggingface.co/mldecode/parakeet-ultra-onnx-int8 by devtools/package-model.sh.
    archiveUrl = PARAKEET_ULTRA_ARCHIVE,
    files = listOf(
        ModelFile("encoder.int8.onnx", "181382735a719c75076d13658dc4418de4b566aef39935ca0f8f55da16928f4e"),
        ModelFile("decoder.int8.onnx", "0ba8ace2de04bb2d9a6b20ed2d67138c23df4a385f268438df0ff200502de77a"),
        ModelFile("joiner.int8.onnx", "20ae4350c2484ba607d94f08ef25ae3ead762d8aaf70753758ffcc504e255ebb"),
        ModelFile("nemo128.onnx", "a9fde1486ebfcc08f328d75ad4610c67835fea58c73ba57e3209a6f6cf019e9f"),
        ModelFile("vocab.txt", "d58544679ea4bc6ac563d1f545eb7d474bd6cfa467f0a6e2c1dc1c7d37e3c35d"),
        ModelFile(SILERO_VAD_FILE, "1a153a22f4509e292a94e67d6f9b85e8deb25b4988682b7e174c65279d8788e3"),
    ),
)

// Parakeet TDT 0.6B v3 fine-tuned on Lithuanian (kmynas v4 by Kristijonas Jakubsonas, CC BY 4.0),
// re-exported into the same layout as Parakeet Ultra (640-dim encoder output, separate
// decoder / joiner) so it runs on ParakeetEngine unchanged. Vocabulary 8196 + blank, 5 durations.
private val parakeetLithuanian = ModelInfo(
    id = ModelId.PARAKEET_LITHUANIAN,
    displayName = "Parakeet Lithuanian",
    description = "Parakeet TDT v3 fine-tuned for Lithuanian (kmynas v4 by Kristijonas Jakubsonas, " +
            "trained on the LIEPA-3 corpus). Recognises Lithuanian far better than the default model; " +
            "for other languages use the default model. " +
            "The archive also contains the Silero VAD model.",
    approximateSizeMb = 910,
    // Converted from https://huggingface.co/kristijonas/kmynas-parakeet-lt-v4; the archive's NOTICE.txt lists the changes.
    archiveUrl = MODEL_ARCHIVE_RELEASE,
    files = listOf(
        ModelFile("encoder.int8.onnx", "8f4dafb7d62ae117dc5f1133d44457b6ae8d4f91e6d899588581a519f14319dc"),
        ModelFile("decoder.int8.onnx", "78246a6d979ddecf47b3c66b2c332a32cb60abef75b019692b78f2bcb3d9aad2"),
        ModelFile("joiner.int8.onnx", "0c965ab9c66720bb101ca6457c3c54dfd6d7780b668e8d0b641abef459b49cf5"),
        ModelFile("nemo128.onnx", "a9fde1486ebfcc08f328d75ad4610c67835fea58c73ba57e3209a6f6cf019e9f"),
        ModelFile("vocab.txt", "fab30a2363a8eccd053cf0def763db0b2f9e37a4b321070698f36da013e448e4"),
        ModelFile(SILERO_VAD_FILE, "1a153a22f4509e292a94e67d6f9b85e8deb25b4988682b7e174c65279d8788e3"),
    ),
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

// Post-processing models: onnx-community int4 exports of Qwen 3 1.7B and Qwen 2.5 0.5B Instruct
// (Apache 2.0). Archives built by devtools/package-postprocess-model.sh; the benchmark that
// chose them is PostProcessBenchmarkTest (Qwen 2.5 1.5B was dropped: no better than 1.7B).
private val qwen3 = ModelInfo(
    id = ModelId.QWEN3_1_7B,
    displayName = "Qwen 3 1.7B",
    description = "Alibaba's Qwen 3 (1.7B parameters, 4-bit). Fixes punctuation, capitalisation, " +
            "grammar and numbers reliably and leaves correct text alone. Needs about 3.5 GB of RAM " +
            "while loaded - for phones with 8 GB of RAM or more.",
    approximateSizeMb = 2_160,
    archiveUrl = "$POSTPROCESS_ARCHIVE_RELEASE/qwen3-1.7b-postprocess.zip",
    files = listOf(
        ModelFile("model.onnx", "3763020b62164be3d9c31dc6b15aa042052f5a9da846e991f6c45e0f1a6dced7"),
        ModelFile("tokenizer.json", "e7a95fce95bf5b0946d0ddb3f9d7caa030b7e850bbe92b0edb26bcf563e9f3d5"),
        ModelFile("config.json", "d443f9cfc878a105bd075083230394623e477574e47061784744534361214d00"),
    ),
)

private val qwen25 = ModelInfo(
    id = ModelId.QWEN2_5_0_5B,
    displayName = "Qwen 2.5 0.5B",
    description = "Alibaba's Qwen 2.5 Instruct (0.5B parameters, 4-bit). Small and fast, but " +
            "less accurate: it fixes most punctuation, yet now and then changes a word. Needs about " +
            "1.9 GB of RAM while loaded - for phones with less than 8 GB of RAM.",
    approximateSizeMb = 800,
    archiveUrl = "$POSTPROCESS_ARCHIVE_RELEASE/qwen2.5-0.5b-postprocess.zip",
    files = listOf(
        ModelFile("model.onnx", "09235a3b1c135cd04ef570e5053b5c079e028078a2cc5f76ba6a251e91bf3296"),
        ModelFile("tokenizer.json", "a8506e7111b80c6d8635951a02eab0f4e1a8e4e5772da83846579e97b16f61bf"),
        ModelFile("config.json", "777e01f0fbb3346eb229cb6fb278ed6533c1e4dcb9ebf4bed0f6e94ef17fa1b5"),
    ),
)

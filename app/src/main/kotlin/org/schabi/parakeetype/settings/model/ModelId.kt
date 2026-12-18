package org.schabi.parakeetype.settings.model

import org.schabi.parakeetype.settings.model.ModelId.Companion.DEFAULT


/**
 * Type-safe identifier for every supported on-device speech recognition model.
 *
 * [storageDirName] is the name of the sub-directory under `<filesDir>/models/` where all
 * files for that model are stored. Changing it will break existing installs - treat as stable.
 */
enum class ModelId(val storageDirName: String) {
    COHERE_NANO("cohere-transcribe-2-nano"),
    PARAKEET_ULTRA("parakeet-ultra"),
    PARAKEET_LITHUANIAN("parakeet-lithuanian"),
    VOXTRAL_MINI("voxtral-mini-4b"),
    ;

    companion object {
        /**
         * The model used when no preference has been saved yet. Stays Parakeet Ultra, the model
         * installs from before Cohere had (an existing install never saved its choice); a fresh
         * install selects the first model it imports ([ModelViewModel]).
         */
        val DEFAULT: ModelId = PARAKEET_ULTRA

        /** Returns the [ModelId] whose [storageDirName] matches [name], or [DEFAULT] if none found. */
        fun fromName(name: String): ModelId =
            entries.firstOrNull { it.name == name } ?: DEFAULT
    }
}


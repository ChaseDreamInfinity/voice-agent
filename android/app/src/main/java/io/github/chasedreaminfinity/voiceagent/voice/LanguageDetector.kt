package io.github.chasedreaminfinity.voiceagent.voice

import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.languageid.LanguageIdentificationOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Thin coroutine-friendly wrapper around ML Kit's on-device Language
 * Identification (`com.google.mlkit:language-id`, ~3 MB bundled model, no
 * Play Services dependency).
 *
 * Used by `ChatViewModel` to (a) match the recognizer's `EXTRA_LANGUAGE` to
 * the user's actual spoken language across turns, and (b) align the TTS
 * locale to the language the model replies in.
 *
 * The detector returns BCP-47 codes — `"en"`, `"fr"`, `"zh"`, `"ja"`,
 * `"fr-CA"` etc. `null` is returned for blank input, ML Kit's `"und"`
 * (undetermined), or any failure. Callers should treat null as "keep the
 * previous language" rather than as a hard error.
 *
 * Bridges the ML Kit `Task` API with `suspendCancellableCoroutine` so we
 * don't pull in `kotlinx-coroutines-play-services` just for one `await()`.
 */
class LanguageDetector {

    private val client = LanguageIdentification.getClient(
        LanguageIdentificationOptions.Builder()
            // ML Kit's default 0.5 — conservative enough to return "und" for
            // truly mixed/short input rather than guessing.
            .setConfidenceThreshold(0.5f)
            .build()
    )

    suspend fun detect(text: String): String? = suspendCancellableCoroutine { cont ->
        if (text.isBlank()) {
            cont.resume(null); return@suspendCancellableCoroutine
        }
        client.identifyLanguage(text)
            .addOnSuccessListener { tag -> cont.resume(if (tag == "und") null else tag) }
            .addOnFailureListener { cont.resume(null) }
    }

    fun close() {
        client.close()
    }
}

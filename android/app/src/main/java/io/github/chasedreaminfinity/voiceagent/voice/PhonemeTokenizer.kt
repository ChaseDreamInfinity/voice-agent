package io.github.chasedreaminfinity.voiceagent.voice

import android.util.Log
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive

/**
 * Maps Kokoro's IPA phoneme symbols to the integer token IDs the model
 * expects on its `input_ids` tensor. Per the Kokoro recipe (mirrored from
 * `hexgrad/Kokoro-82M`'s `config.json` vocab field), tokenization is a
 * per-character lookup; unknown characters are dropped silently.
 *
 * Sentence boundaries are marked by the PAD token (`$`, id 0) prepended
 * and appended to the sequence — Kokoro relies on these to bound the
 * style conditioning. We emit the boundary IDs even for empty phoneme
 * input so the engine never sends a zero-length tensor (ONNX rejects).
 *
 * The vocab table itself is pushed to the device alongside the Kokoro
 * model via `adb push` (see README), not bundled in the APK. Mirrors how
 * `OnnxEncoder`'s `tokenizer.json` is delivered. Off-target updates to
 * Kokoro vocab don't require a rebuild.
 */
class PhonemeTokenizer(private val vocab: Map<String, Int>) {

    /** Token id for the PAD / boundary symbol `$`. Defaults to 0 if absent. */
    private val padId: Int = vocab[PAD] ?: 0

    /**
     * Tokenize an IPA string. Per-character lookup; unknown symbols are
     * dropped (matches kokoro-onnx Python). Boundary IDs are NOT added
     * here — call [withBoundaries] when feeding the result into Kokoro.
     */
    fun tokenize(ipa: String): IntArray {
        if (ipa.isEmpty()) return IntArray(0)
        val ids = ArrayList<Int>(ipa.length)
        for (c in ipa) {
            val id = vocab[c.toString()] ?: continue
            ids.add(id)
        }
        return ids.toIntArray()
    }

    /** Wrap [ids] with PAD on either side, ready for Kokoro's `input_ids`. */
    fun withBoundaries(ids: IntArray): IntArray {
        val out = IntArray(ids.size + 2)
        out[0] = padId
        System.arraycopy(ids, 0, out, 1, ids.size)
        out[out.size - 1] = padId
        return out
    }

    /** Convenience: tokenize and bound in one shot. */
    fun encode(ipa: String): IntArray = withBoundaries(tokenize(ipa))

    companion object {
        const val PAD = "$"

        /**
         * Load a Kokoro vocab JSON file. Returns null if the file is
         * missing, unreadable, or malformed — caller should treat that as
         * fail-open and disable Kokoro for the process lifetime, mirroring
         * `OnnxEncoder` behavior.
         *
         * Expected format: a JSON object whose values are integer token
         * IDs, e.g. `{"$": 0, ";": 1, ":": 2, ...}`. Values that are
         * non-numeric strings are skipped with a warning so a bad row
         * doesn't kill the whole table.
         */
        fun fromJsonFile(file: File): PhonemeTokenizer? {
            if (!file.exists() || !file.canRead()) {
                Log.w(TAG, "vocab file missing or unreadable at ${file.absolutePath}")
                return null
            }
            return try {
                val raw = file.readText()
                val element = Json.parseToJsonElement(raw)
                val obj = element as? kotlinx.serialization.json.JsonObject
                    ?: run {
                        Log.w(TAG, "vocab is not a JSON object: ${file.absolutePath}")
                        return null
                    }
                val map = HashMap<String, Int>(obj.size)
                for ((k, v) in obj) {
                    val id = v.jsonPrimitive.intOrNull() ?: continue
                    map[k] = id
                }
                if (map.isEmpty()) {
                    Log.w(TAG, "vocab file parsed empty: ${file.absolutePath}")
                    return null
                }
                PhonemeTokenizer(map)
            } catch (e: Exception) {
                Log.w(TAG, "vocab parse failed: ${file.absolutePath}", e)
                null
            }
        }

        private fun kotlinx.serialization.json.JsonPrimitive.intOrNull(): Int? = try {
            content.toIntOrNull()
        } catch (_: Exception) { null }

        private const val TAG = "PhonemeTokenizer"
    }
}

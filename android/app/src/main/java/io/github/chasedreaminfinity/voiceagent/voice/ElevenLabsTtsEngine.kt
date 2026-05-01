package io.github.chasedreaminfinity.voiceagent.voice

import android.util.Log
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.coroutines.coroutineContext

/**
 * Cloud TTS via ElevenLabs HTTP streaming. Used as the **default** path
 * for every locale when an API key is configured. Falls open to system
 * TTS when the key is blank or any sentence's request fails — the
 * routing layer ([RoutingTtsEngine]) does the per-turn sticky fallback
 * via [onFallbackNeeded].
 *
 * Pipeline per sentence:
 *   text → POST /v1/text-to-speech/{voiceId}/stream?output_format=pcm_16000 →
 *   16-bit LE int16 PCM body → [Pcm16AudioTrackPlayer]
 *
 * Threading mirrors [KokoroTtsEngine]: a single worker coroutine drains
 * a [Channel] of sentence jobs on `Dispatchers.IO`. One HTTP call per
 * sentence; response is streamed in 4 KB blocks straight into AudioTrack
 * — no MP3/AAC decode step. [stop] cancels the worker, disconnects any
 * in-flight connection, tears down the AudioTrack, and immediately
 * restarts a fresh worker so the next [speak] doesn't race with
 * cancellation.
 *
 * Security: the API key is never logged, never echoed in exception
 * messages, never sent to any network destination other than
 * `api.elevenlabs.io`. The key originates from `local.properties`
 * (which is gitignored) via [io.github.chasedreaminfinity.voiceagent.BuildConfig].
 */
class ElevenLabsTtsEngine(
    apiKey: String,
    voiceId: String = ElevenLabsVoices.DEFAULT_VOICE_ID,
    modelId: String = ElevenLabsModels.DEFAULT_MODEL_ID,
    private val onFallbackNeeded: () -> Unit = {},
    private val httpExecutor: HttpExecutor = DefaultHttpExecutor,
) : TtsEngineApi {

    // Mutable so the settings dialog can swap key, voice, or model at
    // runtime without rebuilding the whole engine. @Volatile because
    // setters fire on Main while [processJob] reads on IO.
    @Volatile private var apiKey: String = apiKey
    @Volatile private var voiceId: String = voiceId
    @Volatile private var modelId: String = modelId

    private val player = Pcm16AudioTrackPlayer()
    private val workerScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    @Volatile private var queue: Channel<SentenceJob>? = null
    @Volatile private var workerJob: Job? = null
    @Volatile private var currentConnection: HttpURLConnection? = null

    @Volatile private var onDoneCallback: (() -> Unit)? = null
    @Volatile private var suppressOnDone: Boolean = false
    @Volatile private var turnActive: Boolean = false
    @Volatile private var ready: Boolean = false

    /**
     * Initialize once the API key is present. Idempotent — safe to call
     * a second time after [setApiKey] flips the key from blank → set
     * (the player + worker only get constructed on the first non-blank
     * call). When the key is blank, returns false and the engine sits
     * dormant; subsequent setApiKey() with a real key re-attempts init.
     */
    override suspend fun initialize(): Boolean {
        if (apiKey.isBlank()) {
            Log.i(
                TAG,
                "ELEVENLABS_API_KEY is blank — ElevenLabs TTS disabled. Set it " +
                    "in android/local.properties or in the in-app TTS settings dialog.",
            )
            return false
        }
        if (ready) return true
        if (!player.initialize()) {
            Log.w(TAG, "AudioTrack init failed; ElevenLabs disabled")
            return false
        }
        startWorker()
        ready = true
        Log.i(
            TAG,
            "ElevenLabs ready (voice=${ElevenLabsVoices.displayNameFor(voiceId)}, " +
                "model=${ElevenLabsModels.displayNameFor(modelId)})",
        )
        return true
    }

    /**
     * ElevenLabs's multilingual model handles every locale we route
     * through it; the engine never rejects a language.
     */
    override fun setLanguage(locale: Locale): Boolean = ready

    override fun setLanguageTag(tag: String): Boolean = ready

    override fun speak(chunk: String, isLast: Boolean) {
        if (isLast) suppressOnDone = false
        val q = queue ?: run {
            Log.w(TAG, "speak() before initialize(); dropping chunk")
            return
        }
        if (!turnActive) {
            turnActive = true
            player.markTurnStart()
        }
        q.trySend(SentenceJob(chunk, isLast))
    }

    override fun stop() {
        suppressOnDone = true
        turnActive = false
        // Disconnect any in-flight HTTP request first so the worker's
        // blocking inputStream.read() throws IOException promptly. If we
        // cancelled the worker first the disconnect would race the JVM
        // tearing down its coroutine context.
        try { currentConnection?.disconnect() } catch (_: Exception) {}
        currentConnection = null
        workerJob?.cancel()
        queue?.close()
        player.flushAndStop()
        if (ready) startWorker()
    }

    override fun setOnDone(callback: () -> Unit) {
        onDoneCallback = callback
    }

    /**
     * Update the ElevenLabs API key. Takes effect at the next HTTP
     * request — `processJob` reads `apiKey` at request-construction
     * time. The settings dialog calls this when the user enters or
     * changes a key. Returns the post-update [isAvailable] state so
     * the routing layer can flip [elevenLabsAvailable] in one call.
     *
     * If the key was blank and is now non-blank, the caller (the
     * router, via [io.github.chasedreaminfinity.voiceagent.voice.RoutingTtsEngine.reload])
     * is responsible for invoking [initialize] to set up the player +
     * worker. We don't auto-init here because [initialize] is suspend
     * and this setter fires on Main.
     */
    fun setApiKey(newApiKey: String): Boolean {
        if (newApiKey == apiKey) return ready
        // Don't log the key. Log only the transition shape.
        Log.i(TAG, "api key change: blank=${apiKey.isBlank()} → blank=${newApiKey.isBlank()}")
        apiKey = newApiKey
        return apiKey.isNotBlank() && ready
    }

    /** True iff the engine is configured with a key and finished init. */
    fun isAvailable(): Boolean = apiKey.isNotBlank() && ready

    /**
     * Update the voice ID used for subsequent HTTP requests. Takes
     * effect at the next request the worker builds — `processJob` reads
     * `voiceId` at request-construction time, so any sentence still in
     * the channel (not yet streaming) will switch to the new voice
     * immediately. The single sentence whose connection is already
     * open finishes on the previous voice. Settings-dialog UX: switch
     * is effectively immediate; users don't see a mid-reply voice
     * swap because the dialog is only opened between turns.
     */
    fun setVoiceId(newVoiceId: String) {
        if (newVoiceId == voiceId) return
        Log.i(TAG, "voice change: ${ElevenLabsVoices.displayNameFor(voiceId)} → ${ElevenLabsVoices.displayNameFor(newVoiceId)}")
        voiceId = newVoiceId
    }

    /**
     * Update the ElevenLabs `model_id` used for subsequent HTTP
     * requests. Same semantics as [setVoiceId]: takes effect at the
     * next request built by the worker; the in-flight streaming
     * sentence (if any) finishes on the previous model.
     */
    fun setModelId(newModelId: String) {
        if (newModelId == modelId) return
        Log.i(TAG, "model change: ${ElevenLabsModels.displayNameFor(modelId)} → ${ElevenLabsModels.displayNameFor(newModelId)}")
        modelId = newModelId
    }

    override fun shutdown() {
        try { currentConnection?.disconnect() } catch (_: Exception) {}
        currentConnection = null
        workerJob?.cancel()
        queue?.close()
        player.shutdown()
        workerScope.cancel()
        ready = false
    }

    private fun startWorker() {
        val ch = Channel<SentenceJob>(Channel.UNLIMITED)
        queue = ch
        workerJob = workerScope.launch {
            for (job in ch) {
                try {
                    processJob(job)
                } catch (e: IOException) {
                    // Either a connection-level error OR a stop()-driven
                    // disconnect. Either way: abandon this turn's audio,
                    // fire the fallback so the router routes the rest of
                    // the turn to system TTS, and don't fire onDone.
                    Log.w(TAG, "stream aborted: ${redact(e.message)}")
                    if (!suppressOnDone) onFallbackNeeded()
                    if (job.isLast && !suppressOnDone) finishTurn()
                } catch (e: Exception) {
                    Log.w(TAG, "process job failed: ${redact(e.message)}")
                    if (!suppressOnDone) onFallbackNeeded()
                    if (job.isLast && !suppressOnDone) finishTurn()
                }
            }
        }
    }

    private suspend fun processJob(job: SentenceJob) {
        val text = job.chunk.trim()
        if (text.isEmpty()) {
            if (job.isLast) finishTurn()
            return
        }
        val tStart = System.currentTimeMillis()
        var status = -1
        var totalBytes = 0L
        try {
            val url = URL("$BASE_URL/$voiceId/stream?output_format=$OUTPUT_FORMAT")
            val conn = httpExecutor.open(url)
            // Stash before any blocking IO (outputStream.write below) so a
            // concurrent stop() can disconnect this connection promptly.
            currentConnection = conn
            conn.requestMethod = "POST"
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.doOutput = true
            conn.setRequestProperty("xi-api-key", apiKey)
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Accept", "audio/pcm")
            val body = JSON.encodeToString(
                ElevenLabsRequest.serializer(),
                ElevenLabsRequest(text = text, model_id = modelId),
            )
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            status = conn.responseCode
            if (status != 200) {
                Log.w(
                    TAG,
                    "non-200 status=$status voice=$voiceId — falling back",
                )
                if (!suppressOnDone) onFallbackNeeded()
                if (job.isLast && !suppressOnDone) finishTurn()
                return
            }
            totalBytes = streamBody(conn.inputStream)
        } finally {
            try { currentConnection?.disconnect() } catch (_: Exception) {}
            currentConnection = null
        }
        Log.d(
            TAG,
            "chunk: bytes=$totalBytes voice=$voiceId status=$status " +
                "ttfb_ms=${System.currentTimeMillis() - tStart}" +
                if (job.isLast) " [LAST]" else "",
        )
        if (job.isLast) finishTurn()
    }

    private suspend fun streamBody(input: InputStream): Long =
        streamPcm16(input) { shorts -> player.write(shorts) }

    private suspend fun finishTurn() {
        player.awaitDrain()
        turnActive = false
        if (!suppressOnDone) onDoneCallback?.invoke()
    }

    /**
     * Strip anything that might contain the API key from a log line.
     * Java's URLConnection occasionally embeds the request URL in
     * exception toStrings; if a future API revision ever moves the key
     * to a query param, this guard prevents an accidental leak.
     */
    private fun redact(s: String?): String =
        s?.replace(apiKey, "[redacted]") ?: "<no message>"

    private data class SentenceJob(val chunk: String, val isLast: Boolean)

    @Serializable
    internal data class ElevenLabsRequest(
        val text: String,
        val model_id: String,
    )

    /**
     * Indirection layer over [HttpURLConnection.openConnection] so unit
     * tests can swap in a fake without spinning up a MockWebServer.
     */
    fun interface HttpExecutor {
        fun open(url: URL): HttpURLConnection
    }

    private object DefaultHttpExecutor : HttpExecutor {
        override fun open(url: URL): HttpURLConnection =
            url.openConnection() as HttpURLConnection
    }

    companion object {
        private const val TAG = "ElevenLabsTtsEngine"
        private const val BASE_URL = "https://api.elevenlabs.io/v1/text-to-speech"
        private const val OUTPUT_FORMAT = "pcm_16000"
        private const val CONNECT_TIMEOUT_MS = 5_000
        private const val READ_TIMEOUT_MS = 15_000
        private const val BUFFER_BYTES = 4 * 1024

        private val JSON = Json { encodeDefaults = true }

        /** Test-only: build the JSON request body for a sentence chunk. */
        internal fun buildRequestBody(
            text: String,
            modelId: String = ElevenLabsModels.DEFAULT_MODEL_ID,
        ): String = JSON.encodeToString(
            ElevenLabsRequest.serializer(),
            ElevenLabsRequest(text = text, model_id = modelId),
        )

        /**
         * Read 16-bit LE PCM bytes from [input], decode to int16, and
         * deliver via [onSamples]. Returns total bytes read.
         *
         * HTTP chunked transfer can return odd-byte reads at chunk
         * boundaries. Without a carry, the trailing byte gets dropped
         * and every subsequent 16-bit sample shifts by 1 byte (high/low
         * swap → static / clicking artifacts). Carry the leftover byte
         * into the next iteration so frame alignment holds across the
         * entire response.
         *
         * Internal so unit tests can verify the carry logic against
         * intentionally pathological [InputStream]s without going
         * through AudioTrack.
         */
        internal suspend fun streamPcm16(
            input: InputStream,
            onSamples: suspend (ShortArray) -> Unit,
        ): Long {
            var total = 0L
            val buf = ByteArray(BUFFER_BYTES)
            var carryHas = false
            input.use { stream ->
                while (coroutineContext.isActive) {
                    val readOffset = if (carryHas) 1 else 0
                    val n = stream.read(buf, readOffset, buf.size - readOffset)
                    if (n <= 0) break
                    total += n
                    val available = n + readOffset
                    val frames = available / 2
                    val consumed = frames * 2
                    if (frames > 0) {
                        val shorts = ShortArray(frames)
                        ByteBuffer.wrap(buf, 0, consumed)
                            .order(ByteOrder.LITTLE_ENDIAN)
                            .asShortBuffer()
                            .get(shorts)
                        onSamples(shorts)
                    }
                    if (available > consumed) {
                        // Stash the unpaired byte at index 0 for the next read.
                        buf[0] = buf[consumed]
                        carryHas = true
                    } else {
                        carryHas = false
                    }
                }
            }
            return total
        }
    }
}

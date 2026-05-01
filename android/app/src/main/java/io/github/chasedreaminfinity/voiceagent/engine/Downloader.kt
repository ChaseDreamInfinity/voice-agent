package io.github.chasedreaminfinity.voiceagent.engine

import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/**
 * Generic HTTP downloader with **Range-header resume**. Used by the
 * in-app model downloader (`ChatViewModel.downloadActiveModel` and
 * the optional-features dialog) so a 3 GB Gemma download survives
 * network blips, app restarts, and a "Cancel → Download again" tap.
 *
 * Resume mechanism:
 *  - If `<dest>.part` exists, the next attempt sends `Range: bytes=N-`.
 *  - Server responds 206 → append to the partial file.
 *  - Server responds 200 (no range support) → discard the partial and
 *    start over.
 *  - On success, atomically rename `<dest>.part` to `<dest>`.
 *
 * Cancellation is via `coroutineContext.isActive`: a cancelled coroutine
 * stops reading the input stream; the partial file stays on disk so the
 * next call can resume.
 *
 * Layered into `engine/` because it's used by both LLM and non-LLM
 * model downloads. No Android UI dependency.
 *
 * **Range across cross-host redirects:** Hugging Face URLs return a
 * 302 to a presigned S3 URL on a different host. Empirically verified
 * (2026-05-01, Java 17 + Android API 36) that `instanceFollowRedirects
 * = true` does forward the `Range` header through the redirect — both
 * Java's `HttpURLConnection` and Android's OkHttp-backed
 * implementation re-send the header, and the S3 endpoint responds 206
 * with the expected `Content-Range`. Resume therefore works against
 * Hugging Face URLs without manual redirect handling.
 */
object Downloader {

    private const val TAG = "Downloader"
    private const val BUFFER_BYTES = 64 * 1024
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 30_000

    /**
     * Download [url] to [dest]. Resumes from `<dest>.part` if present.
     * [onProgress] receives `(bytesRead, totalBytes)` periodically;
     * `totalBytes` is null until the server responds. Returns
     * [Result.Success] on completion, [Result.Cancelled] on
     * coroutine cancellation, [Result.Failure] on any exception or
     * non-2xx status.
     *
     * When [forceRedownload] is true, any pre-existing destination or
     * partial file is deleted before the request — used by the
     * "Re-download" path in the optional-features dialog so a tap
     * actually fetches fresh bytes rather than no-op'ing on the
     * already-installed file.
     */
    suspend fun download(
        url: String,
        dest: File,
        forceRedownload: Boolean = false,
        onProgress: (Long, Long?) -> Unit,
    ): Result = withContext(Dispatchers.IO) {
        val partFile = File(dest.parentFile, "${dest.name}.part")
        var connection: HttpURLConnection? = null
        try {
            if (forceRedownload) {
                if (dest.exists()) dest.delete()
                if (partFile.exists()) partFile.delete()
            }
            // Already-complete file? Nothing to do.
            if (dest.exists() && dest.length() > 0) {
                return@withContext Result.Success
            }

            val resumeFrom = if (partFile.exists()) partFile.length() else 0L

            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = true
                if (resumeFrom > 0) {
                    setRequestProperty("Range", "bytes=$resumeFrom-")
                }
            }
            connection = conn

            val status = conn.responseCode
            val totalLen: Long? = when {
                status == 200 -> {
                    // Full content. If we had a partial, the server
                    // didn't honor the Range header — discard and start over.
                    if (resumeFrom > 0) {
                        Log.i(TAG, "Range not honored; discarding partial $resumeFrom bytes")
                        partFile.delete()
                    }
                    conn.contentLengthLong.takeIf { it >= 0 }
                }
                status == 206 -> {
                    // Partial content. Total = Content-Range total, fall
                    // back to (Content-Length + resumeFrom).
                    parseContentRangeTotal(conn.getHeaderField("Content-Range"))
                        ?: conn.contentLengthLong.takeIf { it >= 0 }?.let { it + resumeFrom }
                }
                else -> {
                    return@withContext Result.Failure("HTTP $status")
                }
            }

            // Append from resumeFrom (or 0 for non-resume / 200 fallback).
            val appendOffset = if (status == 206) resumeFrom else 0L
            if (appendOffset == 0L && partFile.exists()) partFile.delete()

            var bytesRead = appendOffset
            onProgress(bytesRead, totalLen)

            FileOutputStream(partFile, /* append = */ appendOffset > 0).use { out ->
                conn.inputStream.use { input ->
                    val buf = ByteArray(BUFFER_BYTES)
                    var lastReportedMs = 0L
                    while (coroutineContext.isActive) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n == 0) continue
                        out.write(buf, 0, n)
                        bytesRead += n
                        // Throttle progress callbacks to ~10 Hz so the UI
                        // doesn't recompose on every 64 KB chunk.
                        val now = System.currentTimeMillis()
                        if (now - lastReportedMs >= 100L) {
                            onProgress(bytesRead, totalLen)
                            lastReportedMs = now
                        }
                    }
                }
            }

            if (!coroutineContext.isActive) {
                onProgress(bytesRead, totalLen)
                return@withContext Result.Cancelled
            }

            // Sanity check before atomic rename: if total is known and
            // we got fewer bytes, that's a truncated stream — leave the
            // partial in place and report failure so the next call
            // resumes from where we left off.
            if (totalLen != null && bytesRead < totalLen) {
                return@withContext Result.Failure(
                    "truncated: read=$bytesRead expected=$totalLen",
                )
            }

            if (!partFile.renameTo(dest)) {
                return@withContext Result.Failure(
                    "rename failed: ${partFile.absolutePath} → ${dest.absolutePath}",
                )
            }
            onProgress(bytesRead, totalLen)
            Result.Success
        } catch (e: IOException) {
            Log.w(TAG, "download IO error: ${e.message}")
            Result.Failure(e.message ?: "IO error")
        } catch (e: Exception) {
            Log.w(TAG, "download error", e)
            Result.Failure(e.message ?: e.javaClass.simpleName)
        } finally {
            try { connection?.disconnect() } catch (_: Exception) {}
        }
    }

    /**
     * Parse `Content-Range: bytes 100-499/1000` and return 1000.
     * Returns null on unrecognized formats or `*` total.
     */
    internal fun parseContentRangeTotal(header: String?): Long? {
        if (header.isNullOrBlank()) return null
        val slash = header.lastIndexOf('/')
        if (slash < 0) return null
        val totalStr = header.substring(slash + 1).trim()
        if (totalStr == "*") return null
        return totalStr.toLongOrNull()
    }

    sealed class Result {
        object Success : Result()
        object Cancelled : Result()
        data class Failure(val reason: String) : Result()
    }
}

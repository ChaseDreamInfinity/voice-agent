package io.github.chasedreaminfinity.voiceagent.voice

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.util.Log
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import io.github.chasedreaminfinity.voiceagent.engine.profiling.ProfileContext
import io.github.chasedreaminfinity.voiceagent.engine.profiling.Profiler
import java.io.ByteArrayOutputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * CameraX wrapper used by voice-conversation mode's optional vision channel.
 * Mirrors [AudioCaptureEngine]'s shape: an Android-API wrapper, no LLM
 * dependency, lazy-bound from the UI layer when the user toggles the camera.
 *
 * Lifecycle: [attach] binds the [PreviewView] + [ImageCapture] use case to the
 * given [LifecycleOwner] (the Compose lifecycle from `LocalLifecycleOwner`).
 * [detach] unbinds without releasing the executor; [release] also shuts the
 * executor down (called from `ChatViewModel.onCleared`).
 *
 * Output of [captureJpeg] is a self-describing JPEG byte array, EXIF-correct
 * (rotated to "up" before re-encoding) so Gemma's vision encoder doesn't have
 * to interpret a sideways image. We pay the decode/re-encode cost
 * (≈10–30 ms on Snapdragon for ~640×480) to avoid threading a rotation hint
 * through the SDK — `Content.ImageBytes` carries no orientation metadata.
 */
class CameraEngine(private val context: Context) {

    private var cameraProvider: ProcessCameraProvider? = null
    private var imageCapture: ImageCapture? = null
    // Typed as ExecutorService (not Executor) so release() can call
    // shutdown() directly without an unchecked cast that would silently
    // skip cleanup if the runtime type ever changed.
    private val executor: ExecutorService = Executors.newSingleThreadExecutor()

    // Defaults to back camera ("the view"). flipCamera() toggles to front
    // and re-binds; persisted across attach/detach so re-entering voice
    // mode keeps the user's last choice.
    @Volatile private var cameraSelector: CameraSelector = CameraSelector.DEFAULT_BACK_CAMERA

    // Cached attach() inputs so flipCamera() can re-bind without round-
    // tripping through the Composable. Cleared on release(); detach()
    // keeps them so the next attach() (e.g., on Compose recomposition)
    // can still flip cleanly.
    private var lastLifecycleOwner: LifecycleOwner? = null
    private var lastPreviewView: PreviewView? = null
    private var lastOnError: ((String) -> Unit)? = null

    /** True when the front camera is currently selected. */
    fun isFront(): Boolean = cameraSelector == CameraSelector.DEFAULT_FRONT_CAMERA

    /**
     * Bind preview + image-capture use cases to [lifecycleOwner]. Must be
     * called from the main thread. Permission failures and provider-init
     * errors surface via [onError]; the engine is left unbound on failure.
     */
    fun attach(
        lifecycleOwner: LifecycleOwner,
        previewView: PreviewView,
        onError: (String) -> Unit,
    ) {
        if (ContextCompat.checkSelfPermission(context, android.Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            onError("CAMERA permission not granted")
            return
        }
        // Cache so flipCamera() can re-bind without involving the UI.
        lastLifecycleOwner = lifecycleOwner
        lastPreviewView = previewView
        lastOnError = onError

        val future = ProcessCameraProvider.getInstance(context)
        val bindStartNanos = Profiler.nowNanos()
        future.addListener({
            try {
                val provider = future.get()
                val preview = Preview.Builder().build().apply {
                    surfaceProvider = previewView.surfaceProvider
                }
                // Cap capture at ~1024×768. Gemma 4's vision encoder resizes
                // its input to 768×768 internally, so any larger capture is
                // thrown away after a downsample — and a full-sensor 4032×
                // 3024 JPEG would force `rotateJpeg` to decode a ~48 MB
                // Bitmap on every turn. CLOSEST_LOWER_THEN_HIGHER picks the
                // nearest device-supported size at or below this target;
                // most back cameras expose 1024×768 or 1280×720 directly.
                val selector = ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            Size(1024, 768),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER,
                        )
                    )
                    .build()
                val capture = ImageCapture.Builder()
                    .setResolutionSelector(selector)
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .build()

                provider.unbindAll()
                provider.bindToLifecycle(
                    lifecycleOwner,
                    cameraSelector,
                    preview,
                    capture,
                )
                cameraProvider = provider
                imageCapture = capture
                Log.d(TAG, "CameraEngine bound (front=${isFront()}, minimize-latency)")
                Profiler.mark("camera.bind", bindStartNanos)
                // Profiler anchor #5 of seven: camera bound — captures
                // the resident set after CameraX use cases attached.
                ProfileContext.appScope?.launch { Profiler.memSnapshot("camera.bound") }
            } catch (e: Exception) {
                Log.w(TAG, "CameraEngine bind failed", e)
                onError("Camera bind failed: ${e.message}")
            }
        }, ContextCompat.getMainExecutor(context))
    }

    /** Unbind without shutting the executor down — safe to re-[attach] later. */
    fun detach() {
        try { cameraProvider?.unbindAll() } catch (_: Exception) {}
        cameraProvider = null
        imageCapture = null
    }

    /**
     * Flip between back and front camera and re-bind. Uses the lifecycle
     * owner / preview view / error callback cached from the most recent
     * [attach] call so the UI doesn't need to participate. No-op if attach
     * was never called.
     */
    fun flipCamera() {
        cameraSelector = if (cameraSelector == CameraSelector.DEFAULT_BACK_CAMERA) {
            CameraSelector.DEFAULT_FRONT_CAMERA
        } else {
            CameraSelector.DEFAULT_BACK_CAMERA
        }
        val owner = lastLifecycleOwner ?: return
        val view = lastPreviewView ?: return
        val onError = lastOnError ?: return
        // attach() will read cameraSelector and rebind.
        attach(owner, view, onError)
    }

    /**
     * Capture a single JPEG frame. Returns null if the engine isn't bound or
     * if CameraX failed (logged). The returned bytes are pre-rotated to
     * upright orientation (see class kdoc).
     */
    suspend fun captureJpeg(): ByteArray? {
        val ic = imageCapture ?: return null
        val raw = suspendCancellableCoroutine<Pair<ByteArray, Int>?> { cont ->
            ic.takePicture(executor, object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    try {
                        val buffer = image.planes[0].buffer
                        val bytes = ByteArray(buffer.remaining())
                        buffer.get(bytes)
                        cont.resume(bytes to image.imageInfo.rotationDegrees)
                    } catch (e: Exception) {
                        Log.w(TAG, "captureJpeg: copy failed", e)
                        cont.resume(null)
                    } finally {
                        image.close()
                    }
                }
                override fun onError(exc: ImageCaptureException) {
                    Log.w(TAG, "captureJpeg: takePicture failed", exc)
                    cont.resume(null)
                }
            })
        } ?: return null

        val (jpegBytes, rotation) = raw
        return if (rotation == 0) jpegBytes else rotateJpeg(jpegBytes, rotation)
    }

    /**
     * Capture [n] frames in quick succession and return the sharpest one,
     * scored by [sharpness] (Laplacian variance — higher = sharper).
     * Mitigates motion blur when the user is moving the phone or framing
     * the shot; a single shot can land mid-shake. Default n=2 is a good
     * balance — more frames help marginally but the 150–300 ms per
     * `takePicture` adds up.
     */
    suspend fun captureBest(n: Int = 2): ByteArray? = Profiler.latency("camera.captureBest") {
        var best: ByteArray? = null
        var bestSharpness = -1.0
        repeat(n) { i ->
            val bytes = captureJpeg() ?: return@repeat
            val s = sharpness(bytes)
            Log.d(TAG, "burst[$i] sharpness=${"%.1f".format(s)} (${bytes.size} bytes)")
            if (s > bestSharpness) {
                bestSharpness = s
                best = bytes
            }
            // Space frames so hand motion produces meaningfully different
            // captures; takePicture latency itself adds another ~150-300 ms.
            if (i < n - 1) delay(80)
        }
        Profiler.event(
            "camera.captureBest.done",
            "n=$n bytes=${best?.size ?: 0} sharpness=${"%.1f".format(bestSharpness)}",
        )
        best
    }

    fun release() {
        detach()
        lastLifecycleOwner = null
        lastPreviewView = null
        lastOnError = null
        executor.shutdown()
    }

    companion object {
        private const val TAG = "CameraEngine"

        // Upper bound on the longer side of the rotated bitmap. Gemma 4's
        // vision encoder resizes to 768×768; ~1024 leaves a small margin
        // and is well above SigLIP-class encoder needs. The constant is a
        // safety net — `ResolutionSelector` already caps capture, but some
        // devices treat the strategy as a hint, so we recompute on decode.
        private const val MAX_DECODE_SIDE = 1024

        private fun rotateJpeg(jpeg: ByteArray, degrees: Int): ByteArray {
            // Probe dimensions without allocating the full Bitmap so we can
            // pick an inSampleSize for any oversized capture.
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
            val opts = BitmapFactory.Options().apply {
                inSampleSize = computeInSampleSize(bounds.outWidth, bounds.outHeight, MAX_DECODE_SIDE)
            }
            val src = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts) ?: return jpeg
            val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
            val rotated = Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
            val out = ByteArrayOutputStream(jpeg.size)
            rotated.compress(Bitmap.CompressFormat.JPEG, 90, out)
            if (rotated !== src) src.recycle()
            rotated.recycle()
            return out.toByteArray()
        }

        // BitmapFactory only honors power-of-two inSampleSize values, so we
        // double until the longer side fits under the cap. Returns at least 1.
        private fun computeInSampleSize(width: Int, height: Int, maxSide: Int): Int {
            if (width <= 0 || height <= 0) return 1
            var sample = 1
            var longer = maxOf(width, height)
            while (longer / 2 >= maxSide) {
                sample *= 2
                longer /= 2
            }
            return sample
        }

        /**
         * Laplacian variance — the canonical no-reference blur metric. Higher
         * value = sharper image (Laplacian responds to edges; blurry frames
         * have low edge magnitude variance). We decode at inSampleSize=4 so
         * the convolution runs on a ~256×192 grayscale grid (≈50k pixels) —
         * a few ms even on warm-cache hot-path. Returns 0.0 on decode
         * failure so the caller's max-comparison naturally skips it.
         */
        internal fun sharpness(jpeg: ByteArray): Double {
            val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
            val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, opts) ?: return 0.0
            val w = bmp.width
            val h = bmp.height
            if (w < 3 || h < 3) {
                bmp.recycle()
                return 0.0
            }
            val pixels = IntArray(w * h)
            bmp.getPixels(pixels, 0, w, 0, 0, w, h)
            bmp.recycle()

            // Approximate luminance: (R + 2G + B) / 4. Cheap, close enough
            // to the canonical Rec. 709 luma for blur detection.
            val gray = IntArray(w * h)
            for (i in pixels.indices) {
                val p = pixels[i]
                val r = (p shr 16) and 0xff
                val g = (p shr 8) and 0xff
                val b = p and 0xff
                gray[i] = (r + g + g + b) shr 2
            }

            // Single-pass Laplacian + Welford's online mean/variance over
            // the (w-2)*(h-2) interior pixels. Avoids a second loop and
            // a DoubleArray allocation.
            var n = 0L
            var mean = 0.0
            var m2 = 0.0
            for (y in 1 until h - 1) {
                val row = y * w
                val rowUp = (y - 1) * w
                val rowDn = (y + 1) * w
                for (x in 1 until w - 1) {
                    val l = (4 * gray[row + x]
                        - gray[rowUp + x] - gray[rowDn + x]
                        - gray[row + x - 1] - gray[row + x + 1]).toDouble()
                    n++
                    val delta = l - mean
                    mean += delta / n
                    m2 += delta * (l - mean)
                }
            }
            return if (n > 0) m2 / n else 0.0
        }
    }
}

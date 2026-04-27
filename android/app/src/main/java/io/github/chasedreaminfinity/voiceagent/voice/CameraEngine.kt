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
import java.io.ByteArrayOutputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.coroutines.resume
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

        val future = ProcessCameraProvider.getInstance(context)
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
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    capture,
                )
                cameraProvider = provider
                imageCapture = capture
                Log.d(TAG, "CameraEngine bound (back camera, minimize-latency)")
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

    fun release() {
        detach()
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
    }
}

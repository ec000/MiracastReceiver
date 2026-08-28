package com.weekd.miracastreceiver.ui

import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.widget.ImageView
import com.weekd.miracastreceiver.airplay.AirPlayPerf
import java.lang.ref.WeakReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.Locale

/**
 * Freezes the last visible AirPlay frame over the decoder Surface while MTK changes output size.
 *
 * PixelCopy reads the Surface itself, not this overlay. After MediaCodec releases the first frame
 * at the new size, a small Surface sample is checked until it contains real (non-black) pixels.
 * The hold is bounded so legitimately black content can never leave a stale frame on screen.
 */
class MirrorTransitionMaskController(
    private val surfaceView: SurfaceView,
    private val overlayView: ImageView,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var generation = 0
    private var transitionStartNs = 0L
    private var overlayBitmap: Bitmap? = null
    private var sampleAttempts = 0

    fun captureCurrentFrame(onComplete: (Boolean) -> Unit) {
        mainHandler.post {
            generation++
            val requestGeneration = generation
            transitionStartNs = SystemClock.elapsedRealtimeNanos()
            sampleAttempts = 0

            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N ||
                !surfaceView.holder.surface.isValid ||
                surfaceView.width <= 0 || surfaceView.height <= 0
            ) {
                log("event=capture_unavailable sdk=${Build.VERSION.SDK_INT} " +
                    "surfaceValid=${surfaceView.holder.surface.isValid} " +
                    "view=${surfaceView.width}x${surfaceView.height}")
                onComplete(false)
                return@post
            }

            val (captureWidth, captureHeight) = scaledCaptureSize(
                surfaceView.width,
                surfaceView.height,
            )
            val bitmap = runCatching {
                Bitmap.createBitmap(captureWidth, captureHeight, Bitmap.Config.ARGB_8888)
            }.getOrElse {
                log("event=capture_alloc_failed error=${it.javaClass.simpleName}")
                onComplete(false)
                return@post
            }

            try {
                PixelCopy.request(surfaceView, bitmap, { result ->
                    if (requestGeneration != generation) {
                        bitmap.recycle()
                        onComplete(false)
                        return@request
                    }
                    if (result == PixelCopy.SUCCESS) {
                        val previous = overlayBitmap
                        overlayBitmap = bitmap
                        overlayView.setImageBitmap(bitmap)
                        overlayView.visibility = View.VISIBLE
                        previous?.let { old -> mainHandler.post { if (!old.isRecycled) old.recycle() } }
                        log("event=capture_ready durationMs=${elapsedMs()} " +
                            "sourceView=${surfaceView.width}x${surfaceView.height} " +
                            "bitmap=${bitmap.width}x${bitmap.height}")
                        onComplete(true)
                    } else {
                        bitmap.recycle()
                        log("event=capture_failed result=$result durationMs=${elapsedMs()}")
                        onComplete(false)
                    }
                }, mainHandler)
            } catch (e: Exception) {
                bitmap.recycle()
                log("event=capture_exception error=${e.javaClass.simpleName}")
                onComplete(false)
            }
        }
    }

    /** Called after the new-size probe frame has been released to the Surface. */
    fun onReconfiguredFrameReleased() {
        mainHandler.post {
            if (overlayView.visibility != View.VISIBLE || transitionStartNs == 0L) {
                log("event=release_without_mask")
                return@post
            }
            log("event=probe_frame_released durationMs=${elapsedMs()}")
            sampleAttempts = 0
            val requestGeneration = generation
            mainHandler.postDelayed(
                { sampleSurface(requestGeneration) },
                PRESENTATION_SETTLE_MS,
            )
        }
    }

    fun cancelPendingCapture() {
        mainHandler.post {
            if (overlayView.visibility != View.VISIBLE) generation++
        }
    }

    /** Applies an SPS-derived aspect ratio immediately instead of waiting for the 300ms UI poll. */
    fun onSourceSizeChanged(videoWidth: Int, videoHeight: Int) {
        if (videoWidth <= 0 || videoHeight <= 0) return
        mainHandler.post {
            val parent = surfaceView.parent as? View ?: return@post
            val parentWidth = parent.width
            val parentHeight = parent.height
            if (parentWidth <= 0 || parentHeight <= 0) return@post

            val videoAspect = videoWidth.toFloat() / videoHeight.toFloat()
            val parentAspect = parentWidth.toFloat() / parentHeight.toFloat()
            val (targetWidth, targetHeight) = if (videoAspect > parentAspect) {
                parentWidth to (parentWidth / videoAspect).toInt()
            } else {
                (parentHeight * videoAspect).toInt() to parentHeight
            }
            surfaceView.layoutParams = surfaceView.layoutParams.apply {
                width = targetWidth.coerceAtLeast(1)
                height = targetHeight.coerceAtLeast(1)
            }
            log("event=source_size_applied source=${videoWidth}x$videoHeight " +
                "view=${targetWidth}x$targetHeight")
        }
    }

    fun release() {
        mainHandler.removeCallbacksAndMessages(null)
        generation++
        overlayView.visibility = View.GONE
        overlayView.setImageDrawable(null)
        overlayBitmap?.let { if (!it.isRecycled) it.recycle() }
        overlayBitmap = null
        transitionStartNs = 0L
    }

    private fun sampleSurface(requestGeneration: Int) {
        if (requestGeneration != generation || overlayView.visibility != View.VISIBLE) return
        if (elapsedMsValue() >= MAX_HOLD_MS) {
            hideMask("timeout")
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || !surfaceView.holder.surface.isValid) {
            scheduleRetry(requestGeneration, "surface_unavailable")
            return
        }

        val sample = Bitmap.createBitmap(SAMPLE_WIDTH, SAMPLE_HEIGHT, Bitmap.Config.ARGB_8888)
        sampleAttempts++
        try {
            PixelCopy.request(surfaceView, sample, { result ->
                if (requestGeneration != generation) {
                    sample.recycle()
                    return@request
                }
                if (result == PixelCopy.SUCCESS) {
                    val stats = measurePixels(sample)
                    sample.recycle()
                    log("event=sample attempt=$sampleAttempts durationMs=${elapsedMs()} " +
                        "brightRatio=${String.format(Locale.US, "%.4f", stats.brightRatio)} " +
                        "meanLuma=${String.format(Locale.US, "%.2f", stats.meanLuma)}")
                    if (stats.brightRatio >= MIN_BRIGHT_RATIO || stats.meanLuma >= MIN_MEAN_LUMA) {
                        hideMask("non_black_presented")
                    } else {
                        scheduleRetry(requestGeneration, "black")
                    }
                } else {
                    sample.recycle()
                    scheduleRetry(requestGeneration, "pixel_copy_$result")
                }
            }, mainHandler)
        } catch (e: Exception) {
            sample.recycle()
            scheduleRetry(requestGeneration, e.javaClass.simpleName)
        }
    }

    private fun scheduleRetry(requestGeneration: Int, reason: String) {
        log("event=sample_retry attempt=$sampleAttempts reason=$reason durationMs=${elapsedMs()}")
        mainHandler.postDelayed({ sampleSurface(requestGeneration) }, SAMPLE_INTERVAL_MS)
    }

    private fun hideMask(reason: String) {
        log("event=hidden reason=$reason attempts=$sampleAttempts durationMs=${elapsedMs()}")
        overlayView.visibility = View.GONE
        overlayView.setImageDrawable(null)
        transitionStartNs = 0L
        // Keep one detached bitmap until the next transition to avoid recycling while RenderThread
        // may still hold the just-removed drawable for the current display transaction.
    }

    private fun elapsedMs(): String {
        return String.format(Locale.US, "%.3f", elapsedMsValue())
    }

    private fun elapsedMsValue(): Double =
        if (transitionStartNs == 0L) 0.0
        else (SystemClock.elapsedRealtimeNanos() - transitionStartNs) / 1_000_000.0

    private fun measurePixels(bitmap: Bitmap): PixelStats {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        var bright = 0
        var lumaSum = 0.0
        for (pixel in pixels) {
            val r = pixel shr 16 and 0xFF
            val g = pixel shr 8 and 0xFF
            val b = pixel and 0xFF
            val max = maxOf(r, g, b)
            if (max >= BRIGHT_CHANNEL_THRESHOLD) bright++
            lumaSum += 0.2126 * r + 0.7152 * g + 0.0722 * b
        }
        return PixelStats(
            brightRatio = bright.toDouble() / pixels.size.coerceAtLeast(1),
            meanLuma = lumaSum / pixels.size.coerceAtLeast(1),
        )
    }

    private data class PixelStats(val brightRatio: Double, val meanLuma: Double)

    private fun scaledCaptureSize(width: Int, height: Int): Pair<Int, Int> {
        val scale = minOf(
            1.0,
            MAX_CAPTURE_WIDTH.toDouble() / width.coerceAtLeast(1),
            MAX_CAPTURE_HEIGHT.toDouble() / height.coerceAtLeast(1),
        )
        return (width * scale).toInt().coerceAtLeast(1) to
            (height * scale).toInt().coerceAtLeast(1)
    }

    private fun log(message: String) = Log.i(AirPlayPerf.TAG, "transitionMask $message")

    companion object {
        private const val PRESENTATION_SETTLE_MS = 24L
        private const val SAMPLE_INTERVAL_MS = 32L
        private const val MAX_HOLD_MS = 900.0
        private const val SAMPLE_WIDTH = 160
        private const val SAMPLE_HEIGHT = 90
        private const val BRIGHT_CHANNEL_THRESHOLD = 16
        private const val MIN_BRIGHT_RATIO = 0.01
        private const val MIN_MEAN_LUMA = 3.0
        private const val MAX_CAPTURE_WIDTH = 960
        private const val MAX_CAPTURE_HEIGHT = 540
    }
}

/** Thread-safe bridge from the decoder/service thread to the currently visible PlayerActivity. */
object MirrorTransitionMaskBridge {
    @Volatile
    private var controllerRef: WeakReference<MirrorTransitionMaskController>? = null

    fun attach(controller: MirrorTransitionMaskController) {
        controllerRef = WeakReference(controller)
    }

    fun detach(controller: MirrorTransitionMaskController) {
        if (controllerRef?.get() === controller) controllerRef = null
        controller.release()
    }

    fun capture(timeoutMs: Long): Boolean {
        val controller = controllerRef?.get() ?: return false
        if (Looper.myLooper() == Looper.getMainLooper()) return false
        val latch = CountDownLatch(1)
        var captured = false
        controller.captureCurrentFrame {
            captured = it
            latch.countDown()
        }
        val completed = runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }
            .getOrDefault(false)
        if (!completed) controller.cancelPendingCapture()
        return completed && captured
    }

    fun onReconfiguredFrameReleased() {
        controllerRef?.get()?.onReconfiguredFrameReleased()
    }

    fun onSourceSizeChanged(width: Int, height: Int) {
        controllerRef?.get()?.onSourceSizeChanged(width, height)
    }
}

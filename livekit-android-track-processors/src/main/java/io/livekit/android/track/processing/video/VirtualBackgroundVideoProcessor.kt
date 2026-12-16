/*
 * Copyright 2024-2026 LiveKit, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.livekit.android.track.processing.video

import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.media.Image
import android.os.SystemClock
import android.view.Surface
import androidx.annotation.OptIn
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.Segmenter
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import io.livekit.android.room.track.video.NoDropVideoProcessor
import io.livekit.android.util.LKLog
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import livekit.org.webrtc.EglBase
import livekit.org.webrtc.EglRenderer
import livekit.org.webrtc.SurfaceTextureHelper
import livekit.org.webrtc.VideoFrame
import livekit.org.webrtc.VideoSink
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * A virtual background video processor for the local camera video stream.
 *
 * By default, blurs the background of the video stream.
 * Setting [backgroundImage] will use the provided image instead.
 */
class VirtualBackgroundVideoProcessor(
    eglBase: EglBase,
    @Suppress("UNUSED_PARAMETER")
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    initialBlurRadius: Float = 16f,
) : NoDropVideoProcessor() {

    @Volatile
    private var targetSink: VideoSink? = null

    @Volatile
    private var disposed = false

    private val segmenterInitialized = AtomicBoolean(false)
    private val segmenterClosed = AtomicBoolean(false)
    private val inFlightAnalysis = AtomicInteger(0)

    private val segmenter: Segmenter by lazy {
        segmenterInitialized.set(true)
        val options =
            SelfieSegmenterOptions.Builder()
                .setDetectorMode(SelfieSegmenterOptions.STREAM_MODE)
                .build()
        Segmentation.getClient(options)
    }

    private var lastRotation = -1
    private var lastWidth = 0
    private var lastHeight = 0
    private var lastRotatedBackground: Bitmap? = null

    private val surfaceTextureHelper = SurfaceTextureHelper.create("BitmapToYUV", eglBase.eglBaseContext)
    private val surface = Surface(surfaceTextureHelper.surfaceTexture)
    private val backgroundTransformer = VirtualBackgroundTransformer(blurRadius = initialBlurRadius, downSampleFactor = 4)
    private val eglRenderer = EglRenderer(VirtualBackgroundVideoProcessor::class.java.simpleName)
        .apply {
            init(eglBase.eglBaseContext, EglBase.CONFIG_PLAIN, backgroundTransformer)
            createEglSurface(surface)
        }

    private val frameInFlight = AtomicBoolean(false)
    private val lastMask = AtomicReference<VirtualBackgroundTransformer.MaskHolder?>(null)
    private val directExecutor = Executor { runnable -> runnable.run() }

    /**
     * Enables or disables the virtual background.
     *
     * Defaults to true.
     */
    @Volatile
    var enabled: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            if (!value) {
                lastMask.set(null)
                backgroundTransformer.clearMask()
            }
        }

    /**
     * A virtual background image to use.
     */
    @Volatile
    var backgroundImage: Bitmap? = null
        set(value) {
            field = value
            backgroundImageNeedsUpdating.set(true)
        }
    private val backgroundImageNeedsUpdating = AtomicBoolean(false)

    private inner class ImageAnalyser : ImageAnalysis.Analyzer {
        private var reusedNv21: ByteArray? = null
        private var lastSegCompletedMs: Long = 0L

        @OptIn(ExperimentalGetImage::class)
        override fun analyze(imageProxy: ImageProxy) {
            val image = imageProxy.image
            if (disposed || !enabled || image == null) {
                imageProxy.close()
                return
            }

            val nowMs = SystemClock.elapsedRealtime()
            if (nowMs - lastSegCompletedMs < MIN_SEGMENTATION_INTERVAL_MS) {
                imageProxy.close()
                return
            }

            inFlightAnalysis.incrementAndGet()
            try {
                if (disposed || !enabled) {
                    return
                }
                val rotation = imageProxy.imageInfo.rotationDegrees
                val inputImage = buildSegmentationInput(image, rotation)
                val done = CountDownLatch(1)
                segmenter.process(inputImage)
                    .addOnSuccessListener(directExecutor) { mask ->
                        if (!disposed && enabled) {
                            lastMask.set(VirtualBackgroundTransformer.MaskHolder(mask.width, mask.height, mask.buffer))
                        }
                    }
                    .addOnFailureListener(directExecutor) { error ->
                        LKLog.w(error) { "Selfie segmentation failed" }
                    }
                    .addOnCompleteListener(directExecutor) {
                        lastSegCompletedMs = SystemClock.elapsedRealtime()
                        done.countDown()
                    }
                try {
                    done.await()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            } finally {
                imageProxy.close()
                if (inFlightAnalysis.decrementAndGet() == 0) {
                    maybeCloseSegmenter()
                }
            }
        }

        private fun buildSegmentationInput(image: Image, rotationDegrees: Int): InputImage {
            val srcW = image.width
            val srcH = image.height
            if (image.format == ImageFormat.YUV_420_888 &&
                image.planes.size >= 3 &&
                max(srcW, srcH) > MAX_SEGMENTATION_SIDE
            ) {
                val (dstW, dstH) = computeSegmentationSize(srcW, srcH, MAX_SEGMENTATION_SIDE)
                val planes = image.planes
                val nv21 = yuv420ToDownscaledNv21(
                    srcW = srcW,
                    srcH = srcH,
                    yBuf = planes[0].buffer,
                    yRowStride = planes[0].rowStride,
                    yPixelStride = planes[0].pixelStride,
                    uBuf = planes[1].buffer,
                    uRowStride = planes[1].rowStride,
                    uPixelStride = planes[1].pixelStride,
                    vBuf = planes[2].buffer,
                    vRowStride = planes[2].rowStride,
                    vPixelStride = planes[2].pixelStride,
                    dstW = dstW,
                    dstH = dstH,
                    reuse = reusedNv21,
                )
                reusedNv21 = nv21
                return InputImage.fromByteArray(nv21, dstW, dstH, rotationDegrees, InputImage.IMAGE_FORMAT_NV21)
            }
            return InputImage.fromMediaImage(image, rotationDegrees)
        }
    }

    @Suppress("unused")
    val imageAnalyzer: ImageAnalysis.Analyzer = ImageAnalyser()

    override fun onCapturerStarted(started: Boolean) {
        if (started && !disposed) {
            surfaceTextureHelper.stopListening()
            surfaceTextureHelper.startListening { frame ->
                targetSink?.onFrame(frame)
            }
        }
    }

    override fun onCapturerStopped() {
        surfaceTextureHelper.stopListening()
    }

    override fun onFrameCaptured(frame: VideoFrame) {
        // If disabled, just pass through to the sink.
        if (!enabled || disposed) {
            targetSink?.onFrame(frame)
            return
        }

        // Drop intermediate frames while the GL render path is busy so latency never piles up.
        if (!frameInFlight.compareAndSet(false, true)) {
            return
        }

        try {
            frame.retain()
        } catch (_: Exception) {
            frameInFlight.set(false)
            return
        }

        val posted = surfaceTextureHelper.handler.post {
            try {
                if (!disposed && enabled) {
                    processFrame(frame)
                }
            } finally {
                frame.release()
                frameInFlight.set(false)
            }
        }
        if (!posted) {
            frame.release()
            frameInFlight.set(false)
        }
    }

    override fun setSink(sink: VideoSink?) {
        targetSink = sink
    }

    private fun processFrame(frame: VideoFrame) {
        if (lastRotation != frame.rotation) {
            lastRotation = frame.rotation
            lastMask.set(null)
            backgroundTransformer.clearMask()
            backgroundImageNeedsUpdating.set(true)
        }

        if (lastWidth != frame.rotatedWidth || lastHeight != frame.rotatedHeight) {
            surfaceTextureHelper.setTextureSize(frame.rotatedWidth, frame.rotatedHeight)
            lastWidth = frame.rotatedWidth
            lastHeight = frame.rotatedHeight
            backgroundImageNeedsUpdating.set(true)
        }

        if (backgroundImageNeedsUpdating.compareAndSet(true, false)) {
            updateTransformerBackground(frame)
        }

        lastMask.getAndSet(null)?.let {
            backgroundTransformer.updateMask(it)
        }
        eglRenderer.onFrame(frame)
    }

    private fun updateTransformerBackground(frame: VideoFrame) {
        val source = this.backgroundImage
        val previous = lastRotatedBackground
        if (source == null || source.isRecycled) {
            backgroundTransformer.backgroundImage = null
            lastRotatedBackground = null
            if (previous != null && previous !== source) {
                previous.recycle()
            }
            return
        }

        val imageAspect = source.width / source.height.toFloat()
        val targetAspect = frame.rotatedWidth / frame.rotatedHeight.toFloat()
        var sx = 0
        var sy = 0
        var sWidth = source.width
        var sHeight = source.height

        if (imageAspect > targetAspect) {
            sWidth = (source.height * targetAspect).roundToInt().coerceIn(1, source.width)
            sx = ((source.width - sWidth) / 2f).roundToInt().coerceIn(0, source.width - sWidth)
        } else {
            sHeight = (source.width / targetAspect).roundToInt().coerceIn(1, source.height)
            sy = ((source.height - sHeight) / 2f).roundToInt().coerceIn(0, source.height - sHeight)
        }

        val matrix = Matrix()
        matrix.postRotate(-frame.rotation.toFloat())

        val resizedImage = Bitmap.createBitmap(
            source,
            sx,
            sy,
            sWidth,
            sHeight,
            matrix,
            true,
        )
        backgroundTransformer.backgroundImage = resizedImage
        lastRotatedBackground = if (resizedImage !== source) resizedImage else null
        if (previous != null && previous !== resizedImage && previous !== source) {
            previous.recycle()
        }
    }

    /**
     * Updates the background blur radius.
     */
    fun updateBlurRadius(blurRadius: Float) {
        backgroundTransformer.blurRadius = blurRadius
    }

    /**
     * Releases all GL, surface, and segmentation resources owned by this processor.
     */
    fun dispose() {
        if (disposed) return
        disposed = true
        enabled = false
        lastMask.set(null)
        surfaceTextureHelper.stopListening()
        // EglRenderer.release() releases the drawer while the EGL context is still current,
        // then detaches and destroys the EGL surface.
        eglRenderer.release()
        surface.release()
        surfaceTextureHelper.dispose()
        val previous = lastRotatedBackground
        lastRotatedBackground = null
        if (previous != null && previous !== backgroundImage && !previous.isRecycled) {
            previous.recycle()
        }
        maybeCloseSegmenter()
    }

    private fun maybeCloseSegmenter() {
        if (!disposed || inFlightAnalysis.get() != 0) return
        if (segmenterInitialized.get() && segmenterClosed.compareAndSet(false, true)) {
            try {
                segmenter.close()
            } catch (error: Exception) {
                LKLog.w(error) { "Failed to close selfie segmenter" }
            }
        }
    }

    internal companion object {
        private const val MAX_SEGMENTATION_SIDE = 256
        private const val MIN_SEGMENTATION_INTERVAL_MS = 40L

        private fun align4(value: Int): Int = max(4, ((value + 2) / 4) * 4)

        /**
         * Computes aspect-preserving segmentation input dimensions fitting inside [maxSide].
         * Both axes are aligned to multiples of 4 so rotated RGB buffers satisfy ML Kit MediaPipe's
         * 4-byte row alignment requirement for 0/90/180/270 sensor rotations.
         */
        internal fun computeSegmentationSize(width: Int, height: Int, maxSide: Int = MAX_SEGMENTATION_SIDE): Pair<Int, Int> {
            val alignedMax = align4(maxSide)
            if (width <= 0 || height <= 0) return alignedMax to alignedMax
            val longest = max(width, height)
            if (longest <= alignedMax) {
                return min(alignedMax, align4(width)) to min(alignedMax, align4(height))
            }
            val scale = alignedMax.toFloat() / longest.toFloat()
            val dstW = min(alignedMax, align4((width * scale).roundToInt()))
            val dstH = min(alignedMax, align4((height * scale).roundToInt()))
            return dstW to dstH
        }

        /**
         * Nearest-neighbor downscales a `YUV_420_888` image directly into a reused `NV21` byte array
         * so high-resolution CameraX analysis frames do not trigger large per-frame GC allocations
         * inside ML Kit.
         */
        @Suppress("LongParameterList")
        internal fun yuv420ToDownscaledNv21(
            srcW: Int,
            srcH: Int,
            yBuf: ByteBuffer,
            yRowStride: Int,
            yPixelStride: Int,
            uBuf: ByteBuffer,
            uRowStride: Int,
            uPixelStride: Int,
            vBuf: ByteBuffer,
            vRowStride: Int,
            vPixelStride: Int,
            dstW: Int,
            dstH: Int,
            reuse: ByteArray?,
        ): ByteArray {
            val ySize = dstW * dstH
            val dstChromaW = dstW / 2
            val dstChromaH = dstH / 2
            val total = ySize + dstChromaW * dstChromaH * 2
            val out = if (reuse != null && reuse.size == total) reuse else ByteArray(total)

            val yDup = yBuf.duplicate()
            var dst = 0
            for (dy in 0 until dstH) {
                val sy = (dy * srcH) / dstH
                val rowBase = sy * yRowStride
                if (yPixelStride == 1) {
                    for (dx in 0 until dstW) {
                        val sx = (dx * srcW) / dstW
                        out[dst++] = yDup.get(rowBase + sx)
                    }
                } else {
                    for (dx in 0 until dstW) {
                        val sx = (dx * srcW) / dstW
                        out[dst++] = yDup.get(rowBase + sx * yPixelStride)
                    }
                }
            }

            val srcChromaW = (srcW + 1) / 2
            val srcChromaH = (srcH + 1) / 2
            val uDup = uBuf.duplicate()
            val vDup = vBuf.duplicate()
            for (cy in 0 until dstChromaH) {
                val scy = (cy * srcChromaH) / dstChromaH
                val uRowBase = scy * uRowStride
                val vRowBase = scy * vRowStride
                for (cx in 0 until dstChromaW) {
                    val scx = (cx * srcChromaW) / dstChromaW
                    out[dst++] = vDup.get(vRowBase + scx * vPixelStride)
                    out[dst++] = uDup.get(uRowBase + scx * uPixelStride)
                }
            }

            return out
        }
    }
}

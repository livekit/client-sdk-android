/*
 * Copyright 2025-2026 LiveKit, Inc.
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
import android.opengl.GLES20
import android.opengl.GLES30
import android.opengl.GLUtils
import io.livekit.android.track.processing.video.opengl.LKGlTextureFrameBuffer
import io.livekit.android.track.processing.video.shader.BlurShader
import io.livekit.android.track.processing.video.shader.CompositeShader
import io.livekit.android.track.processing.video.shader.ResamplerShader
import io.livekit.android.track.processing.video.shader.createBlurShader
import io.livekit.android.track.processing.video.shader.createBoxBlurShader
import io.livekit.android.track.processing.video.shader.createCompsiteShader
import io.livekit.android.track.processing.video.shader.createResampler
import io.livekit.android.util.LKLog
import livekit.org.webrtc.GlRectDrawer
import livekit.org.webrtc.GlTextureFrameBuffer
import livekit.org.webrtc.GlUtil
import livekit.org.webrtc.RendererCommon
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min

/**
 * Blurs or replaces the background of the camera video stream.
 */
class VirtualBackgroundTransformer(
    var blurRadius: Float = 16f,
    var downSampleFactor: Int = 4,
) : RendererCommon.GlDrawer {

    data class MaskHolder(val width: Int, val height: Int, val buffer: ByteBuffer)

    private lateinit var compositeShader: CompositeShader
    private lateinit var blurShader: BlurShader
    private lateinit var boxBlurShader: BlurShader

    private var bgTexture = 0
    private var emptyMaskTexture = 0

    private lateinit var bgTextureFrameBuffers: Pair<GlTextureFrameBuffer, GlTextureFrameBuffer>

    private lateinit var downSampler: ResamplerShader
    private var fallbackDrawer: GlRectDrawer? = null

    private val backgroundImageStateLock = Any()
    var backgroundImage: Bitmap? = null
        set(value) {
            if (value == field) {
                return
            }

            synchronized(backgroundImageStateLock) {
                field = value
                backgroundImageNeedsUploading = true
            }
        }
    private var backgroundImageNeedsUploading = false

    // For double buffering the final mask
    private var readMaskIndex = 0 // Index for renderFrame to read from
    private var writeMaskIndex = 1 // Index for updateMask to write to

    private fun swapMaskIndexes() {
        if (readMaskIndex == 0) {
            readMaskIndex = 1
            writeMaskIndex = 0
        } else {
            readMaskIndex = 0
            writeMaskIndex = 1
        }
    }

    private val pendingMask = AtomicReference<MaskHolder?>(null)

    @Volatile
    private var hasValidMask = false

    private var maskUploadBuffer: ByteBuffer? = null

    var newMask: MaskHolder?
        get() = pendingMask.get()
        set(value) {
            pendingMask.set(value)
        }

    lateinit var anotherTempMaskFrameBuffer: LKGlTextureFrameBuffer
    lateinit var tempMaskTextureFrameBuffer: GlTextureFrameBuffer

    lateinit var finalMaskFrameBuffers: List<GlTextureFrameBuffer>

    var initialized = false

    fun initialize() {
        LKLog.v { "initialize shaders" }
        compositeShader = createCompsiteShader()
        blurShader = createBlurShader()
        boxBlurShader = createBoxBlurShader()

        bgTexture = GlUtil.generateTexture(GLES20.GL_TEXTURE_2D)
        emptyMaskTexture = createEmptyMaskTexture()

        bgTextureFrameBuffers = GlTextureFrameBuffer(GLES20.GL_RGBA) to GlTextureFrameBuffer(GLES20.GL_RGBA)

        downSampler = createResampler()

        // Use core ES 3.0 GL_R8 (always linear-filterable and color-renderable across PowerVR/Mali/Adreno).
        anotherTempMaskFrameBuffer = LKGlTextureFrameBuffer(GLES30.GL_R8, GLES30.GL_RED, GLES20.GL_UNSIGNED_BYTE)
        tempMaskTextureFrameBuffer = GlTextureFrameBuffer(GLES20.GL_RGBA)

        finalMaskFrameBuffers = listOf(GlTextureFrameBuffer(GLES20.GL_RGBA), GlTextureFrameBuffer(GLES20.GL_RGBA))

        GlUtil.checkNoGLES2Error("VirtualBackgroundTransformer.initialize")
        initialized = true
    }

    override fun drawOes(
        oesTextureId: Int,
        texMatrix: FloatArray,
        frameWidth: Int,
        frameHeight: Int,
        viewportX: Int,
        viewportY: Int,
        viewportWidth: Int,
        viewportHeight: Int,
    ) {
        if (!initialized) {
            initialize()
        }

        pendingMask.getAndSet(null)?.let {
            updateMaskFrameBuffer(it)
        }

        val backgroundTexture: Int

        synchronized(backgroundImageStateLock) {
            val backgroundImage = this.backgroundImage
            if (backgroundImage != null && !backgroundImage.isRecycled) {
                if (backgroundImageNeedsUploading) {
                    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, bgTexture)
                    checkNoError("bindBackgroundTexture")
                    GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, backgroundImage, 0)
                    checkNoError("updateBackgroundTexture")
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
                    backgroundImageNeedsUploading = false
                }
                backgroundTexture = bgTexture
            } else {
                val factor = downSampleFactor.coerceAtLeast(1)
                val downSampleWidth = (frameWidth / factor).coerceAtLeast(1)
                val downSampleHeight = (frameHeight / factor).coerceAtLeast(1)
                val scaledRadius = computeScaledBlurRadius(blurRadius, factor)

                val downSampledFrameTexture = downSampler.resample(oesTextureId, downSampleWidth, downSampleHeight, IDENTITY)
                backgroundTexture =
                    blurShader.applyBlur(downSampledFrameTexture, scaledRadius, downSampleWidth, downSampleHeight, bgTextureFrameBuffers)
            }
        }

        // When no valid mask is ready (initial frames or after rotation/camera switch), composite
        // against a 1x1 all-background mask so unfiltered surroundings are never exposed.
        val activeMaskTextureId = if (hasValidMask) {
            finalMaskFrameBuffers[readMaskIndex].textureId
        } else {
            emptyMaskTexture
        }

        compositeShader.renderComposite(
            backgroundTextureId = backgroundTexture,
            frameTextureId = oesTextureId,
            maskTextureId = activeMaskTextureId,
            viewportX = viewportX,
            viewportY = viewportY,
            viewportWidth = viewportWidth,
            viewportHeight = viewportHeight,
            texMatrix = texMatrix,
        )
    }

    /**
     * Thread-safe method to set the foreground mask.
     */
    fun updateMask(segmentationMask: MaskHolder) {
        pendingMask.set(segmentationMask)
    }

    /**
     * Clears any cached mask so subsequent frames pass through cleanly until a fresh mask arrives.
     */
    fun clearMask() {
        pendingMask.set(null)
        hasValidMask = false
    }

    private fun updateMaskFrameBuffer(segmentationMask: MaskHolder) {
        val width = segmentationMask.width
        val height = segmentationMask.height
        if (width <= 0 || height <= 0) {
            return
        }

        val pixelCount = width * height
        val uploadBytes = quantizeMaskToR8(segmentationMask.buffer, pixelCount, maskUploadBuffer)
        maskUploadBuffer = uploadBytes

        anotherTempMaskFrameBuffer.setSize(width, height)
        tempMaskTextureFrameBuffer.setSize(width, height)
        finalMaskFrameBuffers[0].setSize(width, height)
        finalMaskFrameBuffers[1].setSize(width, height)

        // Upload the 8-bit confidence mask into GL_R8 with 1-byte row alignment.
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, anotherTempMaskFrameBuffer.textureId)
        checkNoError("bindMaskTexture")

        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        GLES20.glTexSubImage2D(
            /*target*/
            GLES20.GL_TEXTURE_2D,
            0,
            0,
            0,
            width,
            height,
            /*format*/
            GLES30.GL_RED,
            /*type*/
            GLES20.GL_UNSIGNED_BYTE,
            uploadBytes,
        )
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 4)

        checkNoError("updateMaskFrameBuffer")

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)

        val finalMaskBuffer = finalMaskFrameBuffers[writeMaskIndex]
        val frameBuffers = tempMaskTextureFrameBuffer to finalMaskBuffer

        boxBlurShader.applyBlur(anotherTempMaskFrameBuffer.textureId, 2f, width, height, frameBuffers)

        // Swap indices for next frame.
        swapMaskIndexes()
        hasValidMask = true
    }

    override fun drawRgb(
        textureId: Int,
        texMatrix: FloatArray,
        frameWidth: Int,
        frameHeight: Int,
        viewportX: Int,
        viewportY: Int,
        viewportWidth: Int,
        viewportHeight: Int,
    ) {
        val drawer = fallbackDrawer ?: GlRectDrawer().also { fallbackDrawer = it }
        drawer.drawRgb(textureId, texMatrix, frameWidth, frameHeight, viewportX, viewportY, viewportWidth, viewportHeight)
    }

    override fun drawYuv(
        yuvTextures: IntArray,
        texMatrix: FloatArray,
        frameWidth: Int,
        frameHeight: Int,
        viewportX: Int,
        viewportY: Int,
        viewportWidth: Int,
        viewportHeight: Int,
    ) {
        val drawer = fallbackDrawer ?: GlRectDrawer().also { fallbackDrawer = it }
        drawer.drawYuv(yuvTextures, texMatrix, frameWidth, frameHeight, viewportX, viewportY, viewportWidth, viewportHeight)
    }

    override fun release() {
        fallbackDrawer?.release()
        fallbackDrawer = null
        if (!initialized) return
        initialized = false
        hasValidMask = false
        pendingMask.set(null)
        maskUploadBuffer = null

        compositeShader.release()
        blurShader.release()
        boxBlurShader.release()

        bgTextureFrameBuffers.first.release()
        bgTextureFrameBuffers.second.release()
        downSampler.release()

        if (bgTexture != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(bgTexture), 0)
            bgTexture = 0
        }
        if (emptyMaskTexture != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(emptyMaskTexture), 0)
            emptyMaskTexture = 0
        }

        anotherTempMaskFrameBuffer.release()
        tempMaskTextureFrameBuffer.release()
        finalMaskFrameBuffers.forEach {
            it.release()
        }
    }

    private fun createEmptyMaskTexture(): Int {
        val texId = GlUtil.generateTexture(GLES20.GL_TEXTURE_2D)
        val zeroPixel = ByteBuffer.allocateDirect(4).apply {
            put(0)
            put(0)
            put(0)
            put(0xFF.toByte())
            flip()
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D,
            0,
            GLES20.GL_RGBA,
            1,
            1,
            0,
            GLES20.GL_RGBA,
            GLES20.GL_UNSIGNED_BYTE,
            zeroPixel,
        )
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        return texId
    }

    companion object {

        val TAG = VirtualBackgroundTransformer::class.java.simpleName
        val IDENTITY =
            floatArrayOf(
                1f, 0f, 0f, 0f,
                0f, 1f, 0f, 0f,
                0f, 0f, 1f, 0f,
                0f, 0f, 0f, 1f,
            )

        /**
         * Scales blur radius relative to the legacy `downSampleFactor = 2` baseline so increasing
         * downsampling preserves visual blur strength while lowering GPU fragment cost.
         */
        internal fun computeScaledBlurRadius(blurRadius: Float, downSampleFactor: Int): Float {
            if (blurRadius <= 0f) return 0f
            val factor = downSampleFactor.coerceAtLeast(1)
            return blurRadius * (2f / factor.toFloat())
        }

        /**
         * Converts an ML Kit float confidence mask (`[0..1]`, 4 bytes/pixel) or an already 8-bit
         * mask into a reused direct `ByteBuffer` suitable for `GLES30.GL_R8` texture upload.
         */
        internal fun quantizeMaskToR8(
            source: ByteBuffer,
            pixelCount: Int,
            reuse: ByteBuffer?,
        ): ByteBuffer {
            val out = if (reuse != null && reuse.capacity() >= pixelCount) {
                reuse.clear()
                reuse
            } else {
                ByteBuffer.allocateDirect(pixelCount)
            }
            val dup = source.duplicate().order(ByteOrder.nativeOrder())
            dup.rewind()
            if (dup.remaining() >= pixelCount * 4) {
                val floats = dup.asFloatBuffer()
                val count = min(pixelCount, floats.remaining())
                for (i in 0 until count) {
                    val v = floats.get(i).coerceIn(0f, 1f)
                    out.put((v * 255f + 0.5f).toInt().coerceIn(0, 255).toByte())
                }
                for (i in count until pixelCount) {
                    out.put(0)
                }
            } else {
                val count = min(pixelCount, dup.remaining())
                for (i in 0 until count) {
                    out.put(dup.get())
                }
                for (i in count until pixelCount) {
                    out.put(0)
                }
            }
            out.flip()
            return out
        }
    }

    private fun checkNoError(message: String) {
        GlUtil.checkNoGLES2Error("$TAG.$message")
    }
}

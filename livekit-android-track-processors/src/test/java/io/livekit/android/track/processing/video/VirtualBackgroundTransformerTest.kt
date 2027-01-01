/*
 * Copyright 2026 LiveKit, Inc.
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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class VirtualBackgroundTransformerTest {

    @Test
    fun quantizeMaskToR8ClampsRoundsAndReusesBuffer() {
        val floats = ByteBuffer.allocateDirect(4 * 4).order(ByteOrder.nativeOrder())
        floats.asFloatBuffer().put(floatArrayOf(-0.25f, 0f, 0.5f, 1.5f))

        val out = VirtualBackgroundTransformer.quantizeMaskToR8(floats, pixelCount = 4, reuse = null)
        assertTrue(out.isDirect)
        assertEquals(4, out.remaining())
        assertEquals(0, out.get(0).toInt() and 0xFF)
        assertEquals(0, out.get(1).toInt() and 0xFF)
        assertEquals(128, out.get(2).toInt() and 0xFF)
        assertEquals(255, out.get(3).toInt() and 0xFF)

        val reused = VirtualBackgroundTransformer.quantizeMaskToR8(floats, pixelCount = 4, reuse = out)
        assertSame(out, reused)
    }

    @Test
    fun quantizeMaskToR8HandlesByteBuffersAndShortInputs() {
        val bytes = ByteBuffer.wrap(byteArrayOf(10, 20, 30))
        val out = VirtualBackgroundTransformer.quantizeMaskToR8(bytes, pixelCount = 5, reuse = null)
        assertEquals(5, out.remaining())
        assertEquals(10, out.get(0).toInt() and 0xFF)
        assertEquals(20, out.get(1).toInt() and 0xFF)
        assertEquals(30, out.get(2).toInt() and 0xFF)
        assertEquals(0, out.get(3).toInt() and 0xFF)
        assertEquals(0, out.get(4).toInt() and 0xFF)
    }

    @Test
    fun computeScaledBlurRadiusPreservesLegacyVisualRadius() {
        assertEquals(0f, VirtualBackgroundTransformer.computeScaledBlurRadius(0f, 4), 0.001f)
        assertEquals(16f, VirtualBackgroundTransformer.computeScaledBlurRadius(16f, 2), 0.001f)
        assertEquals(8f, VirtualBackgroundTransformer.computeScaledBlurRadius(16f, 4), 0.001f)
        assertEquals(32f, VirtualBackgroundTransformer.computeScaledBlurRadius(16f, 0), 0.001f)
    }

    @Test
    fun computeSegmentationSizePreservesAspectAndAlignsTo4() {
        assertEquals(256 to 144, VirtualBackgroundVideoProcessor.computeSegmentationSize(1280, 720, 256))
        assertEquals(256 to 144, VirtualBackgroundVideoProcessor.computeSegmentationSize(640, 360, 256))
        assertEquals(144 to 256, VirtualBackgroundVideoProcessor.computeSegmentationSize(720, 1280, 256))
        assertEquals(256 to 192, VirtualBackgroundVideoProcessor.computeSegmentationSize(640, 480, 256))
        val odd = VirtualBackgroundVideoProcessor.computeSegmentationSize(135, 240, 256)
        assertEquals(0, odd.first % 4)
        assertEquals(0, odd.second % 4)
    }

    @Test
    fun yuv420ToDownscaledNv21HandlesSemiPlanarPaddingAndReusesArray() {
        // 8x4 source with padded rowStride (10 for Y) and semi-planar UV (pixelStride = 2).
        val yBytes = ByteArray(4 * 10)
        for (row in 0 until 4) {
            for (col in 0 until 8) {
                yBytes[row * 10 + col] = (row * 10 + col).toByte()
            }
        }
        val uBytes = ByteArray(2 * 8)
        val vBytes = ByteArray(2 * 8)
        for (row in 0 until 2) {
            for (col in 0 until 4) {
                uBytes[row * 8 + col * 2] = (100 + row * 10 + col).toByte()
                vBytes[row * 8 + col * 2] = (200 + row * 10 + col).toByte()
            }
        }

        val nv21 = VirtualBackgroundVideoProcessor.yuv420ToDownscaledNv21(
            srcW = 8,
            srcH = 4,
            yBuf = ByteBuffer.wrap(yBytes),
            yRowStride = 10,
            yPixelStride = 1,
            uBuf = ByteBuffer.wrap(uBytes),
            uRowStride = 8,
            uPixelStride = 2,
            vBuf = ByteBuffer.wrap(vBytes),
            vRowStride = 8,
            vPixelStride = 2,
            dstW = 4,
            dstH = 2,
            reuse = null,
        )
        // 4x2 Y (8 bytes) + 2x1 VU pairs (4 bytes) = 12 bytes
        assertEquals(12, nv21.size)
        // Row 0 -> sy=0, sx=0,2,4,6
        assertEquals(0, nv21[0].toInt() and 0xFF)
        assertEquals(2, nv21[1].toInt() and 0xFF)
        assertEquals(4, nv21[2].toInt() and 0xFF)
        assertEquals(6, nv21[3].toInt() and 0xFF)
        // Row 1 -> sy=2, sx=0,2,4,6
        assertEquals(20, nv21[4].toInt() and 0xFF)
        assertEquals(22, nv21[5].toInt() and 0xFF)
        // Chroma row 0 -> scy=0, scx=0,2 -> V then U
        assertEquals(200, nv21[8].toInt() and 0xFF)
        assertEquals(100, nv21[9].toInt() and 0xFF)
        assertEquals(202, nv21[10].toInt() and 0xFF)
        assertEquals(102, nv21[11].toInt() and 0xFF)

        val reused = VirtualBackgroundVideoProcessor.yuv420ToDownscaledNv21(
            srcW = 8,
            srcH = 4,
            yBuf = ByteBuffer.wrap(yBytes),
            yRowStride = 10,
            yPixelStride = 1,
            uBuf = ByteBuffer.wrap(uBytes),
            uRowStride = 8,
            uPixelStride = 2,
            vBuf = ByteBuffer.wrap(vBytes),
            vRowStride = 8,
            vPixelStride = 2,
            dstW = 4,
            dstH = 2,
            reuse = nv21,
        )
        assertSame(nv21, reused)
    }
}

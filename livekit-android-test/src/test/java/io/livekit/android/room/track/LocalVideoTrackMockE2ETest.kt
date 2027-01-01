/*
 * Copyright 2026-2027 LiveKit, Inc.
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

package io.livekit.android.room.track

import android.Manifest
import android.app.Application
import io.livekit.android.test.MockE2ETest
import io.livekit.android.test.mock.MockVideoStreamTrack
import io.livekit.android.test.mock.camera.MockCameraProvider
import io.livekit.android.test.mock.camera.MockCameraVideoCapturer
import kotlinx.coroutines.ExperimentalCoroutinesApi
import livekit.org.webrtc.VideoFrame
import livekit.org.webrtc.VideoProcessor
import livekit.org.webrtc.VideoSink
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class LocalVideoTrackMockE2ETest : MockE2ETest() {

    private class CountingSink : VideoSink {
        var frames = 0

        override fun onFrame(frame: VideoFrame) {
            frames++
        }
    }

    @Before
    fun setupCamera() {
        MockCameraProvider.register()
        Shadows.shadowOf(context as Application).grantPermissions(Manifest.permission.CAMERA)
    }

    private fun createTrack(videoProcessor: VideoProcessor? = null) =
        room.localParticipant.createVideoTrack(videoProcessor = videoProcessor)

    private fun createProcessor() = mock(VideoProcessor::class.java)

    private fun LocalVideoTrack.addCountingRenderer() = CountingSink().also { addRenderer(it) }

    /**
     * Captures a frame with the track's current camera. WebRTC would then hand it to the sinks of
     * the track's current rtcTrack, so that part is simulated here.
     */
    private fun LocalVideoTrack.captureFrame() {
        val frame = VideoFrame(mock(VideoFrame.Buffer::class.java), 0, 0L)
        (capturer as MockCameraVideoCapturer).capturerObserver!!.onFrameCaptured(frame)
        (rtcTrack as MockVideoStreamTrack).sinks.toList().forEach { it.onFrame(frame) }
    }

    @Test
    fun rendererReceivesFramesAfterRestartWithoutProcessor() = runTest {
        val track = createTrack()
        val renderer = track.addCountingRenderer()

        track.restartTrack()
        track.captureFrame()

        assertEquals(1, renderer.frames)
    }

    @Test
    fun rendererReceivesFramesAfterRestartThatAddsProcessor() = runTest {
        val track = createTrack()
        val renderer = track.addCountingRenderer()

        track.restartTrack(videoProcessor = createProcessor())
        track.captureFrame()

        assertEquals(1, renderer.frames)
    }

    @Test
    fun rendererReceivesFramesAfterRestartThatRemovesProcessor() = runTest {
        val track = createTrack(createProcessor())
        val renderer = track.addCountingRenderer()

        track.restartTrack()
        track.captureFrame()

        assertEquals(1, renderer.frames)
    }

    @Test
    fun rendererReceivesFramesAfterRestartThatReplacesProcessor() = runTest {
        val track = createTrack(createProcessor())
        val renderer = track.addCountingRenderer()

        track.restartTrack(videoProcessor = createProcessor())
        track.captureFrame()

        assertEquals(1, renderer.frames)
    }

    @Test
    fun allRenderersReceiveFramesAfterRepeatedRestarts() = runTest {
        val track = createTrack()
        val renderers = List(2) { track.addCountingRenderer() }

        repeat(3) { track.restartTrack() }
        track.captureFrame()

        assertEquals(listOf(1, 1), renderers.map { it.frames })
    }

    @Test
    fun rendererAddedAfterRestartReceivesFrames() = runTest {
        val track = createTrack()
        track.restartTrack()

        val renderer = track.addCountingRenderer()
        track.captureFrame()

        assertEquals(1, renderer.frames)
    }

    @Test
    fun rendererCanBeRemovedAfterRestartThatRemovesProcessor() = runTest {
        val track = createTrack(createProcessor())
        val renderer = track.addCountingRenderer()
        track.restartTrack()

        track.removeRenderer(renderer)
        track.captureFrame()

        assertEquals(0, renderer.frames)
    }
}

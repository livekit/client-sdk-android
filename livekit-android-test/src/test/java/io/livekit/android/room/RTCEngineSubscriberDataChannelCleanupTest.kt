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

package io.livekit.android.room

import io.livekit.android.test.MockE2ETest
import io.livekit.android.test.mock.MockDataChannel
import io.livekit.android.test.mock.MockPeerConnection
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * In subscriber-primary mode the server opens the subscriber data channels, and the engine
 * registers an observer directly on each of them. Closing the engine must unregister those
 * observers, otherwise the native observer keeps the engine and its Room alive.
 */
@ExperimentalCoroutinesApi
@RunWith(RobolectricTestRunner::class)
class RTCEngineSubscriberDataChannelCleanupTest : MockE2ETest() {

    lateinit var rtcEngine: RTCEngine

    @Before
    fun setupRTCEngine() {
        rtcEngine = component.rtcEngine()
    }

    @Test
    fun closeUnregistersSubscriberDataChannelObservers() = runTest {
        connect()
        val subscriber = rtcEngine.getSubscriberPeerConnection() as MockPeerConnection
        val observer = subscriber.observer
        assertNotNull(observer)

        val labels = listOf(
            RTCEngine.RELIABLE_DATA_CHANNEL_LABEL,
            RTCEngine.LOSSY_DATA_CHANNEL_LABEL,
            RTCEngine.DATA_TRACK_DATA_CHANNEL_LABEL,
        )
        val channels = labels.map { MockDataChannel(it) }
        channels.forEach { observer!!.onDataChannel(it) }
        channels.forEach { assertNotNull("no observer registered on ${it.label()}", it.observer) }

        rtcEngine.close()

        labels.zip(channels).forEach { (label, channel) ->
            assertNull("observer still registered on $label after close", channel.observer)
            assertTrue("$label was not disposed", channel.isDisposed)
        }
    }
}

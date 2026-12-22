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

import android.javax.sdp.SdpFactory
import io.livekit.android.room.util.PeerConnectionStateObservable
import io.livekit.android.test.mock.MockPeerConnection
import io.livekit.android.test.mock.MockRTCThreadToken
import io.livekit.android.util.FlowObservable
import io.livekit.android.util.flowDelegate
import io.livekit.android.webrtc.toProtoSessionDescription
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import livekit.org.webrtc.IceCandidate
import livekit.org.webrtc.PeerConnection
import livekit.org.webrtc.PeerConnection.PeerConnectionState
import livekit.org.webrtc.PeerConnectionFactory
import livekit.org.webrtc.SessionDescription
import livekit.org.webrtc.WebRTCInitializer
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.spy
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

/**
 * A soft reconnect prepares the subscriber for an ICE restart, but on a same-node resume the
 * server sends the subscriber no new offer, so nothing would clear a restart flag. Remote
 * candidates that arrive afterwards must still reach the subscriber peer connection.
 */
@ExperimentalCoroutinesApi
class DualPeerConnectionTransportResumeTest {

    private class FakeConnectionState : PeerConnectionStateObservable {
        @FlowObservable
        @get:FlowObservable
        override var connectionState by flowDelegate(PeerConnectionState.NEW)
    }

    private lateinit var publisher: PeerConnectionTransport
    private lateinit var subscriber: PeerConnectionTransport

    private val subscriberPc: MockPeerConnection
        get() = subscriber.peerConnection as MockPeerConnection

    private val candidate = IceCandidate("0", 0, "candidate:1 1 udp 2122260223 192.168.1.2 50000 typ host")

    private val offer = SessionDescription(
        SessionDescription.Type.OFFER,
        "v=0\r\no=- 0 0 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\n",
    )

    @Before
    fun setup() {
        WebRTCInitializer.initialize()
        publisher = createPeerConnectionTransport()
        subscriber = createPeerConnectionTransport()
    }

    private fun createPeerConnectionTransport(): PeerConnectionTransport {
        val observer = mock<PeerConnection.Observer>()
        val pc = spy(MockPeerConnection(PeerConnection.RTCConfiguration(emptyList()), observer))
        val factory = mock<PeerConnectionFactory>()
        whenever(factory.createPeerConnection(any<PeerConnection.RTCConfiguration>(), any<PeerConnection.Observer>())).thenReturn(pc)
        return PeerConnectionTransport(
            config = PeerConnection.RTCConfiguration(emptyList()),
            pcObserver = observer,
            listener = null,
            ioDispatcher = Dispatchers.Unconfined,
            connectionFactory = factory,
            sdpFactory = SdpFactory.getInstance(),
            rtcThreadToken = MockRTCThreadToken(),
        )
    }

    @Test
    fun subscriberCandidatesAreAppliedAfterResumeWithoutNewOffer() = runTest {
        val transport = DualPeerConnectionTransport(
            publisher = publisher,
            subscriber = subscriber,
            publisherState = FakeConnectionState(),
            subscriberState = FakeConnectionState(),
            subscriberPrimary = true,
            fastPublish = false,
        )
        subscriber.setRemoteDescription(offer, 0)

        transport.prepareForIceRestart()
        transport.addIceCandidate(candidate, livekit.LivekitRtc.SignalTarget.SUBSCRIBER)

        verify(subscriberPc).addIceCandidate(candidate)
    }

    private companion object {
        val SignalTargetStub = livekit.LivekitRtc.SignalTarget.SUBSCRIBER
    }
}

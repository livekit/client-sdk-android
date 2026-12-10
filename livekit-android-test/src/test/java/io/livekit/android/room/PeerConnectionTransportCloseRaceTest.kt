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
import io.livekit.android.room.util.MediaConstraintKeys
import io.livekit.android.test.mock.MockPeerConnection
import io.livekit.android.test.mock.MockRTCThreadToken
import io.livekit.android.webrtc.JainSdpUtilsTest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import livekit.org.webrtc.IceCandidate
import livekit.org.webrtc.MediaConstraints
import livekit.org.webrtc.MockPeerConnectionFactory
import livekit.org.webrtc.PeerConnection
import livekit.org.webrtc.PeerConnection.RTCConfiguration
import livekit.org.webrtc.SessionDescription
import livekit.org.webrtc.WebRTCInitializer
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.mock

class PeerConnectionTransportCloseRaceTest {

    private class RecordingListener : PeerConnectionTransport.Listener {
        val offers = mutableListOf<SessionDescription>()

        override fun onOffer(sd: SessionDescription, offerId: Int) {
            synchronized(offers) { offers.add(sd) }
        }
    }

    private val listener = RecordingListener()
    private lateinit var transport: PeerConnectionTransport

    private val pc: MockPeerConnection
        get() = transport.peerConnection as MockPeerConnection

    @Before
    fun setup() {
        WebRTCInitializer.initialize()
        transport = PeerConnectionTransport(
            config = RTCConfiguration(emptyList()),
            pcObserver = mock<PeerConnection.Observer>(),
            listener = listener,
            ioDispatcher = Dispatchers.Unconfined,
            connectionFactory = MockPeerConnectionFactory(),
            sdpFactory = SdpFactory.getInstance(),
            rtcThreadToken = MockRTCThreadToken(),
        )
        pc.offerDescription = JainSdpUtilsTest.DESCRIPTION
    }

    private suspend fun awaitOffers(count: Int) {
        withTimeout(5_000) {
            while (synchronized(listener.offers) { listener.offers.size } < count) delay(10)
        }
    }

    private fun iceRestart() = MediaConstraints().apply {
        mandatory.add(MediaConstraints.KeyValuePair(MediaConstraintKeys.ICE_RESTART, MediaConstraintKeys.TRUE))
    }

    private fun offer(description: String) = SessionDescription(SessionDescription.Type.OFFER, description)

    private fun candidate(index: Int) = IceCandidate("0", 0, "candidate:$index 1 udp 2130706431 10.0.2.2 7882 typ host")

    private fun closeWhileTheDescriptionIsApplying(description: SessionDescription, offerId: Int) = runBlocking {
        pc.holdRemoteDescriptionCallbacks = true
        val applying = async(Dispatchers.Default) { transport.setRemoteDescription(description, offerId) }
        withTimeout(5_000) {
            while (pc.heldRemoteDescriptionCount == 0) delay(5)
        }

        transport.close()
        pc.completeHeldRemoteDescriptions()
        withTimeout(5_000) { applying.await() }
    }

    @Test
    fun closeDuringIceRestartKeepsQueuedCandidatesOutOfTheDisposedConnection() {
        runBlocking { transport.setRemoteDescription(offer("remote_offer"), 1) }
        transport.prepareForIceRestart()
        transport.addIceCandidate(candidate(1))
        transport.addIceCandidate(candidate(2))

        closeWhileTheDescriptionIsApplying(offer("remote_ice_restart_offer"), 2)

        assertEquals(0, pc.iceCandidatesAddedAfterDispose)
    }

    @Test
    fun closeDuringIceRestartRollbackCreatesNoOfferOnTheDisposedConnection() = runBlocking {
        transport.negotiate(null)
        awaitOffers(1)
        transport.setRemoteDescription(SessionDescription(SessionDescription.Type.ANSWER, "remote_answer"), 1)
        transport.negotiate(null)
        awaitOffers(2)

        pc.holdRemoteDescriptionCallbacks = true
        transport.negotiate(iceRestart())
        withTimeout(5_000) {
            while (pc.heldRemoteDescriptionCount == 0) delay(5)
        }
        transport.close()
        pc.completeHeldRemoteDescriptions()
        delay(300)

        assertEquals(0, pc.offersCreatedAfterDispose)
    }

    @Test
    fun closeDuringFullReconnectPublisherAnswerKeepsQueuedCandidatesOutOfTheDisposedConnection() {
        runBlocking {
            transport.negotiate(iceRestart())
            awaitOffers(1)
        }
        transport.addIceCandidate(candidate(1))
        transport.addIceCandidate(candidate(2))

        closeWhileTheDescriptionIsApplying(SessionDescription(SessionDescription.Type.ANSWER, "remote_answer"), 1)

        assertEquals(0, pc.iceCandidatesAddedAfterDispose)
    }

    @Test
    fun closeDuringFirstNegotiationKeepsQueuedCandidatesOutOfTheDisposedConnection() {
        transport.addIceCandidate(candidate(1))

        closeWhileTheDescriptionIsApplying(offer("remote_offer"), 1)

        assertEquals(0, pc.iceCandidatesAddedAfterDispose)
    }
}

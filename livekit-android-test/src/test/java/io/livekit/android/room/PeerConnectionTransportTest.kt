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

package io.livekit.android.room

import android.javax.sdp.SdpFactory
import io.livekit.android.room.util.MediaConstraintKeys
import io.livekit.android.room.util.findConstraint
import io.livekit.android.test.mock.MockPeerConnection
import io.livekit.android.test.mock.MockRTCThreadToken
import io.livekit.android.util.Either
import io.livekit.android.webrtc.JainSdpUtilsTest
import io.livekit.android.webrtc.peerconnection.executeBlockingOnRTCThread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import livekit.org.webrtc.IceCandidate
import livekit.org.webrtc.MediaConstraints
import livekit.org.webrtc.MockPeerConnectionFactory
import livekit.org.webrtc.PeerConnection
import livekit.org.webrtc.PeerConnection.RTCConfiguration
import livekit.org.webrtc.PeerConnection.SignalingState
import livekit.org.webrtc.SdpObserver
import livekit.org.webrtc.SessionDescription
import livekit.org.webrtc.WebRTCInitializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.kotlin.mock

class PeerConnectionTransportTest {

    private class RecordingListener : PeerConnectionTransport.Listener {
        val offers = mutableListOf<Pair<SessionDescription, Int>>()

        override fun onOffer(sd: SessionDescription, offerId: Int) {
            offers.add(sd to offerId)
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
        // The initial offer is stored munged, which needs an offer that parses as SDP.
        pc.offerDescription = JainSdpUtilsTest.DESCRIPTION
    }

    private fun answer() = SessionDescription(SessionDescription.Type.ANSWER, "remote_answer")

    private suspend fun initialOffer(constraints: MediaConstraints = MediaConstraints()): PeerConnectionTransport.InitialOffer {
        return when (val result = transport.createInitialOffer(constraints)) {
            is Either.Left -> result.value
            is Either.Right -> throw AssertionError("createInitialOffer failed: ${result.value}")
        }
    }

    /**
     * [PeerConnectionTransport.negotiate] is debounced on the real clock, so offers are awaited
     * rather than scheduled.
     */
    private suspend fun awaitOffers(count: Int) {
        withTimeout(OFFER_TIMEOUT_MS) {
            while (listener.offers.size < count) {
                delay(10)
            }
        }
    }

    private fun remoteOffer(description: String) = SessionDescription(SessionDescription.Type.OFFER, description)

    private fun iceRestart() = MediaConstraints().apply {
        mandatory.add(MediaConstraints.KeyValuePair(MediaConstraintKeys.ICE_RESTART, MediaConstraintKeys.TRUE))
    }

    private fun candidate(index: Int) = IceCandidate("0", 0, "candidate:$index 1 udp 2130706431 10.0.2.2 7882 typ host")

    private suspend fun awaitHeldRemoteDescription() {
        withTimeout(SDP_TIMEOUT_MS) {
            while (pc.heldRemoteDescriptionCount == 0) {
                delay(5)
            }
        }
    }

    /**
     * Waits for the RTC thread to run everything queued on it so far, such as a coroutine
     * that a released SDP callback resumed.
     */
    private fun awaitQueuedRTCWork() {
        executeBlockingOnRTCThread(MockRTCThreadToken()) {}
    }

    /**
     * Applies [description] with its callback held, closes the transport, then releases the
     * callback, as when a disconnect or full reconnect lands during the wait.
     */
    private fun closeWhileTheRemoteDescriptionIsApplying(description: SessionDescription, offerId: Int) {
        runBlocking {
            pc.holdsRemoteDescriptionCallbacks = true
            val applying = async(Dispatchers.Default) { transport.setRemoteDescription(description, offerId) }
            awaitHeldRemoteDescription()

            transport.close()
            pc.completeRemoteDescriptions()
            withTimeout(SDP_TIMEOUT_MS) { applying.await() }
        }
    }

    // region createInitialOffer

    @Test
    fun initialOfferTakesTheFirstOfferId() = runTest {
        val offer = initialOffer()

        assertEquals(1, offer.offerId)
        assertEquals(SessionDescription.Type.OFFER, offer.sessionDescription.type)
        assertTrue(offer.sessionDescription.description.isNotEmpty())
    }

    @Test
    fun initialOfferUsesTheGivenConstraints() = runTest {
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair(MediaConstraintKeys.OFFER_TO_RECV_AUDIO, MediaConstraintKeys.FALSE))
        }

        initialOffer(constraints)

        assertEquals(
            MediaConstraintKeys.FALSE,
            pc.lastOfferConstraints?.findConstraint(MediaConstraintKeys.OFFER_TO_RECV_AUDIO),
        )
    }

    @Test
    fun initialOfferIsMunged() = runTest {
        pc.offerDescription = SdpMungingTest.NO_DD_DESCRIPTION

        val offer = initialOffer()

        assertTrue(
            "AV1 section is missing the dependency descriptor extension",
            offer.sessionDescription.description.contains(DD_EXTENSION_URI),
        )
    }

    @Test
    fun initialOfferIsUnmungedWhenTheMungeLeavesNothing() = runTest {
        pc.offerDescription = UNPARSEABLE_OFFER

        val offer = initialOffer()

        assertEquals(UNPARSEABLE_OFFER, offer.sessionDescription.description)
    }

    @Test
    fun initialOfferIsNotSetAsLocalDescription() = runTest {
        initialOffer()

        assertNull(pc.localDesc)
        assertEquals(SignalingState.STABLE, pc.signalingState())
    }

    @Test
    fun initialOfferIsNotSentToTheListener() = runBlocking {
        initialOffer()
        delay(OFFER_SETTLE_MS)

        assertTrue(listener.offers.isEmpty())
    }

    @Test
    fun initialOfferFailsOutsideStableState() = runTest {
        pc.setLocalDescription(NoopSdpObserver, SessionDescription(SessionDescription.Type.OFFER, "in_flight_offer"))
        assertEquals(SignalingState.HAVE_LOCAL_OFFER, pc.signalingState())

        assertTrue(transport.createInitialOffer() is Either.Right)
    }

    @Test
    fun initialOfferFailsWhenClosed() = runTest {
        transport.close()

        assertTrue(transport.createInitialOffer() is Either.Right)
    }

    // endregion

    // region answer

    @Test
    fun answerAppliesThePendingOfferFirst() = runTest {
        val offer = initialOffer()

        val result = transport.setRemoteDescription(answer(), offer.offerId)

        assertTrue(result is Either.Left)
        assertEquals(offer.sessionDescription.description, pc.localDesc?.description)
        assertEquals("remote_answer", pc.remoteDesc?.description)
        assertEquals(SignalingState.STABLE, pc.signalingState())
    }

    @Test
    fun answerWithoutAnOfferIdAppliesThePendingOffer() = runTest {
        val offer = initialOffer()

        val result = transport.setRemoteDescription(answer(), 0)

        assertTrue(result is Either.Left)
        assertEquals(offer.sessionDescription.description, pc.localDesc?.description)
    }

    @Test
    fun answerIsNotAppliedWhenThePendingOfferIsRejected() = runTest {
        val offer = initialOffer()
        pc.localDescriptionError = "rejected"

        val result = transport.setRemoteDescription(answer(), offer.offerId)

        assertTrue(result is Either.Right)
        assertTrue((result as Either.Right).value.orEmpty().contains("rejected"))
        assertNull(pc.remoteDesc)
        assertTrue(transport.hasPendingInitialOffer())
    }

    @Test
    fun negotiationWaitsForThePendingOfferToBeAnswered() = runBlocking {
        val offer = initialOffer()

        transport.negotiate(null)
        delay(OFFER_SETTLE_MS)
        assertTrue("offered over the pending initial offer", listener.offers.isEmpty())
        assertEquals(SignalingState.STABLE, pc.signalingState())

        assertTrue(transport.setRemoteDescription(answer(), offer.offerId) is Either.Left)

        awaitOffers(1)
        assertEquals(2, listener.offers.single().second)
        assertEquals(SignalingState.HAVE_LOCAL_OFFER, pc.signalingState())
    }

    // endregion

    // region negotiate

    @Test
    fun negotiateWhileAnOfferIsBeingSetStillSendsThatOffer() = runBlocking {
        pc.holdsLocalDescriptionCallbacks = true
        transport.negotiate(null)
        withTimeout(OFFER_TIMEOUT_MS) {
            while (pc.heldLocalDescriptionCount == 0) {
                delay(10)
            }
        }
        assertEquals(SignalingState.HAVE_LOCAL_OFFER, pc.signalingState())

        transport.negotiate(null)
        pc.holdsLocalDescriptionCallbacks = false
        pc.completeLocalDescriptions()

        awaitOffers(1)
        val firstOfferId = listener.offers.single().second

        assertTrue(transport.setRemoteDescription(answer(), firstOfferId) is Either.Left)
        awaitOffers(2)
        assertTrue(listener.offers[1].second > firstOfferId)
    }

    @Test
    fun offerBeingSetWhenTheTransportClosesIsNotSent() = runBlocking {
        pc.holdsLocalDescriptionCallbacks = true
        transport.negotiate(null)
        withTimeout(OFFER_TIMEOUT_MS) {
            while (pc.heldLocalDescriptionCount == 0) {
                delay(10)
            }
        }

        transport.close()
        pc.completeLocalDescriptions()
        delay(OFFER_SETTLE_MS)

        assertTrue("offered from a closed transport", listener.offers.isEmpty())
    }

    // endregion

    // region close during an SDP wait

    @Test
    fun closeDuringIceRestartKeepsQueuedCandidatesOutOfTheDisposedConnection() {
        runBlocking { transport.setRemoteDescription(remoteOffer("remote_offer"), 1) }
        transport.prepareForIceRestart()
        transport.addIceCandidate(candidate(1))
        transport.addIceCandidate(candidate(2))

        closeWhileTheRemoteDescriptionIsApplying(remoteOffer("remote_ice_restart_offer"), 2)

        assertEquals(0, pc.iceCandidatesAddedAfterDispose)
    }

    @Test
    fun closeDuringIceRestartOverAPendingOfferCreatesNoOfferOnTheDisposedConnection() = runBlocking {
        transport.negotiate(null)
        awaitOffers(1)
        transport.setRemoteDescription(answer(), 1)
        transport.negotiate(null)
        awaitOffers(2)

        pc.holdsRemoteDescriptionCallbacks = true
        transport.negotiate(iceRestart())
        awaitHeldRemoteDescription()
        transport.close()
        pc.completeRemoteDescriptions()
        awaitQueuedRTCWork()

        assertEquals(0, pc.offersCreatedAfterDispose)
    }

    @Test
    fun closeWhileThePendingOfferIsBeingSetDoesNotApplyTheAnswerToTheDisposedConnection() = runBlocking {
        val offer = initialOffer()
        pc.holdsLocalDescriptionCallbacks = true
        val applying = async(Dispatchers.Default) { transport.setRemoteDescription(answer(), offer.offerId) }
        withTimeout(SDP_TIMEOUT_MS) {
            while (pc.heldLocalDescriptionCount == 0) {
                delay(5)
            }
        }

        transport.close()
        pc.completeLocalDescriptions()

        assertTrue(withTimeout(SDP_TIMEOUT_MS) { applying.await() } is Either.Right)
        assertNull("applied an answer after dispose", pc.remoteDesc)
    }

    @Test
    fun closeDuringFullReconnectPublisherAnswerKeepsQueuedCandidatesOutOfTheDisposedConnection() {
        runBlocking {
            transport.negotiate(iceRestart())
            awaitOffers(1)
        }
        transport.addIceCandidate(candidate(1))
        transport.addIceCandidate(candidate(2))

        closeWhileTheRemoteDescriptionIsApplying(answer(), 1)

        assertEquals(0, pc.iceCandidatesAddedAfterDispose)
    }

    @Test
    fun closeDuringFirstNegotiationKeepsQueuedCandidatesOutOfTheDisposedConnection() {
        transport.addIceCandidate(candidate(1))

        closeWhileTheRemoteDescriptionIsApplying(remoteOffer("remote_offer"), 1)

        assertEquals(0, pc.iceCandidatesAddedAfterDispose)
    }

    // endregion

    private object NoopSdpObserver : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription?) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(error: String?) {}
        override fun onSetFailure(error: String?) {}
    }

    companion object {
        private const val OFFER_TIMEOUT_MS = 2_000L
        private const val SDP_TIMEOUT_MS = 2_000L
        private const val DD_EXTENSION_URI = "https://aomediacodec.github.io/av1-rtp-spec/#dependency-descriptor-rtp-header-extension"

        /** Comfortably longer than the negotiate debounce. */
        private const val OFFER_SETTLE_MS = 200L

        /** Not SDP, so munging it leaves an empty description. */
        private const val UNPARSEABLE_OFFER = "local_offer"
    }
}

/*
 * Copyright 2023-2026 LiveKit, Inc.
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

import com.google.protobuf.ByteString
import io.livekit.android.ConnectOptions
import io.livekit.android.events.RoomEvent
import io.livekit.android.room.track.TrackException
import io.livekit.android.room.util.MediaConstraintKeys
import io.livekit.android.room.util.findConstraint
import io.livekit.android.test.MockE2ETest
import io.livekit.android.test.events.EventCollector
import io.livekit.android.test.events.FlowCollector
import io.livekit.android.test.mock.MockDataChannel
import io.livekit.android.test.mock.MockPeerConnection
import io.livekit.android.test.mock.SignalRequestHandler
import io.livekit.android.test.mock.TestData
import io.livekit.android.test.util.toPBByteString
import io.livekit.android.util.TimeoutException
import io.livekit.android.util.flow
import io.livekit.android.util.toOkioByteString
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import livekit.LivekitModels
import livekit.LivekitModels.DataPacket
import livekit.LivekitRtc
import livekit.org.webrtc.MediaConstraints
import livekit.org.webrtc.PeerConnection
import org.junit.Assert
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import java.io.IOException

@ExperimentalCoroutinesApi
@RunWith(ParameterizedRobolectricTestRunner::class)
class RTCEngineMockE2ETest(singlePeerConnection: Boolean) : MockE2ETest(singlePeerConnection) {

    lateinit var rtcEngine: RTCEngine

    /**
     * The ID of the first offer the client sends after connecting. With a single peer connection
     * the offer bundled with the join request already took the first ID.
     */
    private val firstRenegotiationOfferId = if (singlePeerConnection) 2 else 1

    @Before
    fun setupRTCEngine() {
        rtcEngine = component.rtcEngine()
    }

    private fun negotiatePublisherOffer(): MediaConstraints {
        val publisher = rtcEngine.getPublisherPeerConnection() as MockPeerConnection
        publisher.lastOfferConstraints = null
        publisher.observer?.onRenegotiationNeeded()
        coroutineRule.dispatcher.scheduler.advanceUntilIdle()
        return requireNotNull(publisher.lastOfferConstraints) { "publisher did not create an offer" }
    }

    @Test
    fun dualPeerConnectionOfferDoesNotOfferToReceive() = runTest {
        assumeFalse(singlePeerConnection)
        connect()

        val constraints = negotiatePublisherOffer()

        assertEquals(MediaConstraintKeys.FALSE, constraints.findConstraint(MediaConstraintKeys.OFFER_TO_RECV_AUDIO))
        assertEquals(MediaConstraintKeys.FALSE, constraints.findConstraint(MediaConstraintKeys.OFFER_TO_RECV_VIDEO))
    }

    @Test
    fun connectionState() = runTest {
        val collector = FlowCollector(rtcEngine::connectionState.flow, coroutineRule.scope)
        connect()
        val events = collector.stopCollecting()
        println(events)
        assertEquals(3, events.size)
        assertEquals(ConnectionState.DISCONNECTED, events[0])
        assertEquals(ConnectionState.CONNECTING, events[1])
        assertEquals(ConnectionState.CONNECTED, events[2])
    }

    @Test
    fun iceServersSetOnJoin() = runTest {
        connect()
        val sentIceServers = TestData.JOIN.join.iceServersList
            .map { it.toWebrtc() }
        val subPeerConnection = getSubscriberPeerConnection()

        assertEquals(sentIceServers, subPeerConnection.rtcConfig.iceServers)
    }

    @Test
    fun customRtcConfigWithEmptyIceServersUsesServerIceServers() = runTest {
        val connectJob = async {
            room.connect(
                url = TestData.EXAMPLE_URL,
                token = "token",
                options = ConnectOptions(
                    singlePeerConnection = singlePeerConnection,
                    rtcConfig = PeerConnection.RTCConfiguration(emptyList()).apply {
                        iceTransportsType = PeerConnection.IceTransportsType.RELAY
                    },
                ),
            )
        }
        prepareSignal(TestData.JOIN)
        connectJob.await()
        connectPeerConnection()

        val subPeerConnection = getSubscriberPeerConnection()
        assertEquals(PeerConnection.IceTransportsType.RELAY, subPeerConnection.rtcConfig.iceTransportsType)
        val sentIceServers = TestData.JOIN.join.iceServersList
            .map { it.toWebrtc() }
        assertEquals(sentIceServers, subPeerConnection.rtcConfig.iceServers)
        assertEquals(
            PeerConnection.SdpSemantics.UNIFIED_PLAN,
            subPeerConnection.rtcConfig.sdpSemantics,
        )
        assertEquals(
            PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY,
            subPeerConnection.rtcConfig.continualGatheringPolicy,
        )
    }

    @Test
    fun roomConnectDoesNotHangOnWebSocketFailure() = runTest {
        val connectJob = async {
            try {
                room.connect(
                    url = TestData.EXAMPLE_URL,
                    token = "token",
                )
                null
            } catch (e: Throwable) {
                e
            }
        }

        room::state.flow
            .takeWhile { it != Room.State.CONNECTING }
            .collect()
        runCurrent()

        wsFactory.listener.onOpen(wsFactory.ws, createOpenResponse(wsFactory.request))
        // simulate websocket failure
        wsFactory.ws.cancel()
        advanceUntilIdle()

        val connectResult = connectJob.await()
        assertTrue("connect job should fail on websocket cancel", connectResult != null)
        assertTrue(
            "Expected RoomException.ConnectException, got $connectResult",
            connectResult is RoomException.ConnectException,
        )
    }

    @Test
    fun joinFailsIfSignalSocketFailsBeforeEngineOpens() = runTest {
        assertJoinFailsAfterSignalClose { wsFactory.ws.cancel() }
    }

    @Test
    fun joinFailsIfSignalSocketClosesBeforeEngineOpens() = runTest {
        assertJoinFailsAfterSignalClose { wsFactory.ws.close(1000, "server closed") }
    }

    private suspend fun TestScope.assertJoinFailsAfterSignalClose(closeSignal: () -> Unit) {
        val collector = EventCollector(room.events, coroutineRule.scope)
        val roomListener = requireNotNull(rtcEngine.listener)
        rtcEngine.listener = object : RTCEngine.Listener by roomListener {
            override fun onJoinResponse(response: LivekitRtc.JoinResponse) {
                roomListener.onJoinResponse(response)
                // Force the socket to close after the join response but before the engine opens.
                assertTrue(rtcEngine.client.isConnected)
                closeSignal()
                assertFalse(rtcEngine.client.isConnected)
            }
        }
        val connectJob = async {
            runCatching {
                room.connect(
                    url = TestData.EXAMPLE_URL,
                    token = "token",
                    options = ConnectOptions(singlePeerConnection = singlePeerConnection),
                )
            }
        }
        prepareSignal(
            TestData.JOIN.toBuilder()
                .setJoin(TestData.JOIN.join.toBuilder().addOtherParticipants(TestData.REMOTE_PARTICIPANT))
                .build(),
        )
        advanceUntilIdle()
        val error = connectJob.await().exceptionOrNull()
        assertTrue("Expected ConnectException, got $error", error is RoomException.ConnectException)
        assertEquals(Room.State.DISCONNECTED, room.state)
        assertEquals(ConnectionState.DISCONNECTED, rtcEngine.connectionState)
        assertTrue(room.remoteParticipants.isEmpty())
        val events = collector.stopCollecting()
        assertEquals(0, events.count { it is RoomEvent.ParticipantDisconnected })
        assertEquals(0, events.count { it is RoomEvent.TrackUnpublished })

        // A failed join should leave the same room reusable.
        rtcEngine.listener = roomListener
        connect()
        assertEquals(Room.State.CONNECTED, room.state)
    }

    @Test
    fun regionFailoverDiscardsFailedJoinParticipants() = runTest {
        assertRegionFailoverDiscardsFailedJoinParticipants { wsFactory.ws.cancel() }
    }

    @Test
    fun regionFailoverDiscardsFailedJoinParticipantsOnNormalClose() = runTest {
        assertRegionFailoverDiscardsFailedJoinParticipants { wsFactory.ws.close(1000, "server closed") }
    }

    @Test
    fun regionFailoverPublishesOnlyFallbackDataTracks() = runTest {
        assertRegionFailoverDiscardsFailedJoinParticipants(withFallbackTracks = true) { wsFactory.ws.cancel() }
    }

    private suspend fun TestScope.assertRegionFailoverDiscardsFailedJoinParticipants(
        withFallbackTracks: Boolean = false,
        closeSignal: () -> Unit,
    ) {
        val collector = EventCollector(room.events, coroutineRule.scope)
        val firstParticipant = TestData.REMOTE_PARTICIPANT
        val sharedParticipant = firstParticipant.toBuilder()
            .setIdentity("shared-participant")
            .setSid("shared-old-sid")
            .clearTracks()
            .addDataTracks(LivekitModels.DataTrackInfo.newBuilder().setPubHandle(1).setSid("DT_old").setName("telemetry"))
            .build()
        val secondParticipant = firstParticipant.toBuilder()
            .setIdentity("second-participant")
            .setSid("second-sid")
            .build()
        val refreshedParticipant = sharedParticipant.toBuilder()
            .setSid("shared-new-sid")
            .apply {
                if (withFallbackTracks) {
                    addDataTracks(LivekitModels.DataTrackInfo.newBuilder().setPubHandle(2).setSid("DT_new").setName("position"))
                } else {
                    clearDataTracks()
                }
            }
            .build()
        fun joinWithParticipants(vararg participants: LivekitModels.ParticipantInfo) =
            TestData.JOIN.toBuilder()
                .setJoin(TestData.JOIN.join.toBuilder().clearOtherParticipants().addAllOtherParticipants(participants.toList()))
                .build()

        val roomListener = requireNotNull(rtcEngine.listener)
        rtcEngine.listener = object : RTCEngine.Listener by roomListener {
            override fun onJoinResponse(response: LivekitRtc.JoinResponse) {
                roomListener.onJoinResponse(response)
                if (response.otherParticipantsList.any { it.identity == firstParticipant.identity }) {
                    requireNotNull(rtcEngine.regionUrlProvider).setServerReportedRegions(
                        RegionSettings(listOf(RegionInfo("fallback", "https://fallback.livekit.cloud", 1))),
                    )
                    // Exercise cleanup even when the incoming manager was created before the join completed.
                    rtcEngine.onDataTrackSubscriberHandles(byteArrayOf())
                    closeSignal()
                }
            }
        }
        val connectJob = async {
            room.connect(
                url = "wss://initial.livekit.cloud",
                token = "token",
                options = ConnectOptions(singlePeerConnection = singlePeerConnection),
            )
        }
        prepareSignal(joinWithParticipants(firstParticipant, sharedParticipant))
        runCurrent()
        assertEquals("fallback.livekit.cloud", wsFactory.request.url.host)
        val failedDataTrackManager = remoteDataTrackManagerFactory.manager
        wsFactory.listener.onOpen(wsFactory.ws, createOpenResponse(wsFactory.request))
        simulateMessageFromServer(joinWithParticipants(secondParticipant, refreshedParticipant))
        connectJob.await()
        connectPeerConnection()
        runCurrent()

        assertEquals(Room.State.CONNECTED, room.state)
        assertEquals(setOf(secondParticipant.identity, refreshedParticipant.identity), room.remoteParticipants.keys.map { it.value }.toSet())
        assertEquals(refreshedParticipant.sid, room.getParticipantByIdentity(refreshedParticipant.identity)?.sid?.value)
        assertEquals(null, room.getParticipantBySid(sharedParticipant.sid))
        assertTrue(failedDataTrackManager.closed)
        assertTrue(failedDataTrackManager !== remoteDataTrackManagerFactory.manager)
        assertEquals(1, remoteDataTrackManagerFactory.manager.handledJoinResponses.size)
        val expectedSids = refreshedParticipant.dataTracksList.map { it.sid }.sorted()
        val attached = room.remoteParticipants.values.flatMap { it.dataTracks.values }
        assertEquals(expectedSids, attached.map { it.info.sid.value }.sorted())
        val events = collector.stopCollecting()
        val published = events.filterIsInstance<RoomEvent.DataTrackPublished>()
        assertEquals(expectedSids, published.map { it.track.info.sid.value }.sorted())
        assertTrue(published.all { it.participant.sid.value == refreshedParticipant.sid })
        assertEquals(0, events.count { it is RoomEvent.ParticipantDisconnected })
        assertEquals(0, events.count { it is RoomEvent.TrackUnpublished })
        assertEquals(0, events.count { it is RoomEvent.TrackUnsubscribed })
        assertEquals(0, events.count { it is RoomEvent.DataTrackUnpublished })

        // Actual departures must still be reported after the successful join.
        remoteDataTrackManagerFactory.manager.simulateTrackPublished(
            name = "telemetry",
            publisherIdentity = secondParticipant.identity,
            sid = "DT_real_departure",
        )
        runCurrent()
        val departureCollector = EventCollector(room.events, coroutineRule.scope)
        runCurrent()
        simulateMessageFromServer(
            LivekitRtc.SignalResponse.newBuilder()
                .setUpdate(
                    LivekitRtc.ParticipantUpdate.newBuilder().addParticipants(
                        secondParticipant.toBuilder().setState(LivekitModels.ParticipantInfo.State.DISCONNECTED),
                    ),
                )
                .build(),
        )
        runCurrent()
        val departureEvents = departureCollector.stopCollecting()
        assertEquals(1, departureEvents.count { it is RoomEvent.ParticipantDisconnected })
        assertEquals(secondParticipant.tracksCount, departureEvents.count { it is RoomEvent.TrackUnpublished })
        assertEquals(1, departureEvents.count { it is RoomEvent.DataTrackUnpublished })
        assertEquals(null, room.getParticipantByIdentity(secondParticipant.identity))
    }

    @Test
    fun joinFailureWithoutFallbackReportsFailedToConnectOnce() = runTest {
        val collector = EventCollector(room.events, coroutineRule.scope)
        val connectJob = async {
            runCatching { room.connect(url = TestData.EXAMPLE_URL, token = "token") }
        }
        room::state.flow
            .takeWhile { it != Room.State.CONNECTING }
            .collect()
        runCurrent()

        val firstRequest = wsFactory.request
        wsFactory.listener.onFailure(wsFactory.ws, IOException("500"), createFailedHandshakeResponse(firstRequest, 500))
        advanceUntilIdle()

        val error = connectJob.await().exceptionOrNull()
        assertTrue("expected ConnectException, got $error", error is RoomException.ConnectException)
        assertEquals(500, (error as RoomException.ConnectException).statusCode)
        assertTrue("no retry expected", wsFactory.request === firstRequest)
        val events = collector.stopCollecting()
        assertEquals(1, events.count { it is RoomEvent.FailedToConnect })
    }

    @Test
    fun iceSubscriberConnect() = runTest {
        // The server offers on the subscriber only when there are two peer connections.
        assumeFalse(singlePeerConnection)
        connect()
        assertEquals(
            TestData.OFFER.offer.sdp,
            getSubscriberPeerConnection().remoteDescription?.description,
        )

        val ws = wsFactory.ws
        val sentRequest = LivekitRtc.SignalRequest.newBuilder()
            .mergeFrom(ws.sentRequests[0].toPBByteString())
            .build()

        val subPeerConnection = getSubscriberPeerConnection()
        val localAnswer = subPeerConnection.localDescription ?: throw IllegalStateException("no answer was created.")
        assertTrue(sentRequest.hasAnswer())
        assertEquals(localAnswer.description, sentRequest.answer.sdp)
        assertEquals(localAnswer.type.canonicalForm(), sentRequest.answer.type)
        assertEquals(ConnectionState.CONNECTED, rtcEngine.connectionState)
        assertEquals(TestData.OFFER.offer.id, sentRequest.answer.id) // Offer id must match answer id
    }

    @Test
    fun icePublisherConnect() = runTest {
        connect()

        val ws = wsFactory.ws
        wsFactory.registerSignalRequestHandler { request ->
            if (request.hasOffer()) {
                val answer = with(LivekitRtc.SignalResponse.newBuilder()) {
                    answer = with(LivekitRtc.SessionDescription.newBuilder()) {
                        sdp = "remote_answer"
                        type = "answer"
                        id = request.offer.id
                        build()
                    }
                    build()
                }
                wsFactory.receiveMessage(answer)
                true
            }
            false
        }

        val publisher = rtcEngine.getPublisherPeerConnection() as MockPeerConnection

        ws.clearRequests()
        publisher.observer?.onRenegotiationNeeded()
        advanceUntilIdle()

        assertEquals(1, ws.sentRequests.size)
        val sentRequest = LivekitRtc.SignalRequest.newBuilder()
            .mergeFrom(ws.sentRequests[0].toPBByteString())
            .build()

        assertTrue(sentRequest.hasOffer())

        assertEquals("local_offer", sentRequest.offer.sdp)
        assertEquals("offer", sentRequest.offer.type)
        assertEquals(firstRenegotiationOfferId, sentRequest.offer.id) // Offer id must match answer id
        assertEquals(PeerConnection.SignalingState.STABLE, publisher.signalingState())
        assertEquals(PeerConnection.PeerConnectionState.CONNECTED, publisher.connectionState())
    }

    @Test
    fun multiplePublisherOffersIncrementsIds() = runTest {
        connect()

        val ws = wsFactory.ws
        wsFactory.registerSignalRequestHandler { request ->
            if (request.hasOffer()) {
                val answer = with(LivekitRtc.SignalResponse.newBuilder()) {
                    answer = with(LivekitRtc.SessionDescription.newBuilder()) {
                        sdp = "remote_answer"
                        type = "answer"
                        id = request.offer.id
                        build()
                    }
                    build()
                }
                wsFactory.receiveMessage(answer)
                true
            }
            false
        }

        val publisher = rtcEngine.getPublisherPeerConnection() as MockPeerConnection

        for (i in 0..2) {
            ws.clearRequests()
            publisher.observer?.onRenegotiationNeeded()
            advanceUntilIdle()

            assertEquals(1, ws.sentRequests.size)
            val sentRequest = LivekitRtc.SignalRequest.newBuilder()
                .mergeFrom(ws.sentRequests[0].toPBByteString())
                .build()

            assertTrue(sentRequest.hasOffer())

            assertEquals("local_offer", sentRequest.offer.sdp)
            assertEquals("offer", sentRequest.offer.type)
            assertEquals(firstRenegotiationOfferId + i, sentRequest.offer.id) // Offer id must match answer id
            assertEquals(PeerConnection.SignalingState.STABLE, publisher.signalingState())
            assertEquals(PeerConnection.PeerConnectionState.CONNECTED, publisher.connectionState())
        }
    }

    @Test
    fun offerIdMismatchIsIgnored() = runTest {
        connect()

        val goodHandler: SignalRequestHandler = { request ->
            if (request.hasOffer()) {
                val answer = with(LivekitRtc.SignalResponse.newBuilder()) {
                    answer = with(LivekitRtc.SessionDescription.newBuilder()) {
                        sdp = "remote_answer"
                        type = "answer"
                        id = request.offer.id
                        build()
                    }
                    build()
                }
                wsFactory.receiveMessage(answer)
                true
            }
            false
        }
        wsFactory.registerSignalRequestHandler(goodHandler)

        val publisher = rtcEngine.getPublisherPeerConnection() as MockPeerConnection
        publisher.observer?.onRenegotiationNeeded()
        advanceUntilIdle()
        assertEquals(PeerConnection.SignalingState.STABLE, publisher.signalingState())
        wsFactory.unregisterSignalRequestHandler(goodHandler)

        val oldIdHandler: SignalRequestHandler = { request ->
            if (request.hasOffer()) {
                val answer = with(LivekitRtc.SignalResponse.newBuilder()) {
                    answer = with(LivekitRtc.SessionDescription.newBuilder()) {
                        sdp = "remote_answer"
                        type = "answer"
                        id = 1
                        build()
                    }
                    build()
                }
                wsFactory.receiveMessage(answer)
                true
            }
            false
        }
        wsFactory.registerSignalRequestHandler(oldIdHandler)
        publisher.observer?.onRenegotiationNeeded()
        advanceUntilIdle()

        // Answer with old id must be ignored
        assertEquals(PeerConnection.SignalingState.HAVE_LOCAL_OFFER, publisher.signalingState())
        wsFactory.unregisterSignalRequestHandler(goodHandler)
    }

    @Test
    fun offerIdMismatchButZeroIsAccepted() = runTest {
        connect()

        val goodHandler: SignalRequestHandler = { request ->
            if (request.hasOffer()) {
                val answer = with(LivekitRtc.SignalResponse.newBuilder()) {
                    answer = with(LivekitRtc.SessionDescription.newBuilder()) {
                        sdp = "remote_answer"
                        type = "answer"
                        id = request.offer.id
                        build()
                    }
                    build()
                }
                wsFactory.receiveMessage(answer)
                true
            }
            false
        }
        wsFactory.registerSignalRequestHandler(goodHandler)

        val publisher = rtcEngine.getPublisherPeerConnection() as MockPeerConnection
        publisher.observer?.onRenegotiationNeeded()
        advanceUntilIdle()
        assertEquals(PeerConnection.SignalingState.STABLE, publisher.signalingState())
        wsFactory.unregisterSignalRequestHandler(goodHandler)

        val oldIdHandler: SignalRequestHandler = { request ->
            if (request.hasOffer()) {
                val answer = with(LivekitRtc.SignalResponse.newBuilder()) {
                    answer = with(LivekitRtc.SessionDescription.newBuilder()) {
                        sdp = "remote_answer"
                        type = "answer"
                        id = 0
                        build()
                    }
                    build()
                }
                wsFactory.receiveMessage(answer)
                true
            }
            false
        }
        wsFactory.registerSignalRequestHandler(oldIdHandler)
        publisher.observer?.onRenegotiationNeeded()
        advanceUntilIdle()

        // Answer with zero id must be accepted
        assertEquals(PeerConnection.SignalingState.STABLE, publisher.signalingState())
        wsFactory.unregisterSignalRequestHandler(goodHandler)
    }

    @Test
    fun reconnectOnFailure() = runTest {
        connect()
        val oldWs = wsFactory.ws
        wsFactory.listener.onFailure(oldWs, Exception(), null)
        testScheduler.advanceTimeBy(1000)
        val newWs = wsFactory.ws
        Assert.assertNotEquals(oldWs, newWs)
    }

    @Test
    fun reconnectOnSubscriberFailure() = runTest {
        connect()
        val oldWs = wsFactory.ws

        val subPeerConnection = getSubscriberPeerConnection()
        subPeerConnection.moveToIceConnectionState(PeerConnection.IceConnectionState.FAILED)
        testScheduler.advanceTimeBy(1000)

        val newWs = wsFactory.ws
        Assert.assertNotEquals(oldWs, newWs)
    }

    @Test
    fun reconnectOnPublisherFailure() = runTest {
        connect()
        val oldWs = wsFactory.ws

        val pubPeerConnection = getPublisherPeerConnection()
        pubPeerConnection.moveToIceConnectionState(PeerConnection.IceConnectionState.FAILED)
        testScheduler.advanceTimeBy(1000)

        val newWs = wsFactory.ws
        Assert.assertNotEquals(oldWs, newWs)
    }

    @Test
    fun refreshToken() = runTest {
        connect()

        val oldToken = wsFactory.request.header("Authorization")
            ?.split(" ")
            ?.get(1)
        wsFactory.listener.onMessage(wsFactory.ws, TestData.REFRESH_TOKEN.toOkioByteString())
        wsFactory.listener.onFailure(wsFactory.ws, Exception(), null)

        testScheduler.advanceUntilIdle()
        val newToken = wsFactory.request.header("Authorization")
            ?.split(" ")
            ?.get(1)
        Assert.assertNotEquals(oldToken, newToken)
        assertEquals(TestData.REFRESH_TOKEN.refreshToken, newToken)
    }

    @Test
    fun relayConfiguration() = runTest {
        connect(
            with(TestData.JOIN.toBuilder()) {
                join = with(join.toBuilder()) {
                    clientConfiguration = with(LivekitModels.ClientConfiguration.newBuilder()) {
                        forceRelay = LivekitModels.ClientConfigSetting.ENABLED
                        build()
                    }
                    build()
                }
                build()
            },
        )

        val subPeerConnection = getSubscriberPeerConnection()
        assertEquals(PeerConnection.IceTransportsType.RELAY, subPeerConnection.rtcConfig.iceTransportsType)
    }

    @Test
    fun participantIdOnReconnect() = runTest {
        connect()
        wsFactory.listener.onFailure(wsFactory.ws, Exception(), null)

        testScheduler.advanceTimeBy(1000)
        wsFactory.listener.onOpen(wsFactory.ws, createOpenResponse(wsFactory.request))
        simulateMessageFromServer(TestData.RECONNECT)

        val sid = if (singlePeerConnection) {
            joinRequest().participantSid
        } else {
            wsFactory.request.url.queryParameter(SignalClient.CONNECT_QUERY_PARTICIPANT_SID)
        }
        assertEquals(TestData.JOIN.join.participant.sid, sid)
    }

    @Test
    fun publishDataRejectsLargePacket() = runTest {
        connect()
        val pubDataChannel = getPublisherPeerConnection()
            .dataChannels[RTCEngine.RELIABLE_DATA_CHANNEL_LABEL] as MockDataChannel

        val oversizedPayload = ByteArray(RTCEngine.MAX_DATA_PACKET_SIZE + 1)
        val result = room.localParticipant.publishData(oversizedPayload)

        assertTrue(result.isFailure)
        assertTrue(
            "Expected IllegalArgumentException, got ${result.exceptionOrNull()}",
            result.exceptionOrNull() is IllegalArgumentException,
        )
        assertEquals(0, pubDataChannel.sentBuffers.size)
    }

    @Test
    fun resendReliableMessagesReplaysFullPayloadAcrossMultipleResumes() = runTest {
        connect()
        val pubPeerConnection = getPublisherPeerConnection()
        val pubDataChannel = pubPeerConnection
            .dataChannels[RTCEngine.RELIABLE_DATA_CHANNEL_LABEL] as MockDataChannel
        pubDataChannel.consumeSentBuffer = true

        val payload = "hello-resume".toByteArray()
        val publishResult = room.localParticipant.publishData(payload)
        assertTrue(publishResult.isSuccess)

        // Two consecutive resumes without server progress (lastMessageSeq=0 pops nothing).
        rtcEngine.resendReliableMessagesForResume(0)
        rtcEngine.resendReliableMessagesForResume(0)

        // 1 initial publish + 2 replays.
        assertEquals(3, pubDataChannel.sentPayloads.size)

        // Both replays must carry the original payload, not an empty buffer.
        val replay1 = DataPacket.parseFrom(pubDataChannel.sentPayloads[1])
        val replay2 = DataPacket.parseFrom(pubDataChannel.sentPayloads[2])
        assertArrayEquals(payload, replay1.user.payload.toByteArray())
        assertArrayEquals(payload, replay2.user.payload.toByteArray())
    }

    /**
     * Regression for https://github.com/livekit/client-sdk-android/issues/1063: the reliable buffer
     * must be trimmed on send, even when the channel's buffered amount never changes.
     */
    @Test
    fun reliableBufferTrimsOnSendWithoutBufferedAmountChange() = runTest {
        connect()
        val pubDataChannel = getPublisherPeerConnection()
            .dataChannels[RTCEngine.RELIABLE_DATA_CHANNEL_LABEL] as MockDataChannel

        // 50 x 60 KB = 3 MB, past the 2.5 MB retry allowance; bufferedAmount stays 0 throughout.
        val packetCount = 50
        repeat(packetCount) {
            assertTrue(room.localParticipant.publishData(ByteArray(60_000)).isSuccess)
        }
        pubDataChannel.clearSentBuffers()

        assertTrue(rtcEngine.resendReliableMessagesForResume(0).isSuccess)

        val replayedSequences = pubDataChannel.sentPayloads.map { DataPacket.parseFrom(it).sequence }
        assertTrue("oldest packets should be trimmed, got $replayedSequences", replayedSequences.first() > 1)
        assertEquals(packetCount, replayedSequences.last())
    }

    @Test
    fun resendReliableMessagesReturnsFailureWhenReplaySendFails() = runTest {
        connect()
        val pubPeerConnection = getPublisherPeerConnection()
        val pubDataChannel = pubPeerConnection
            .dataChannels[RTCEngine.RELIABLE_DATA_CHANNEL_LABEL] as MockDataChannel

        val publishResult = room.localParticipant.publishData("queued".toByteArray())
        assertTrue(publishResult.isSuccess)

        pubDataChannel.sendResult = false

        val resendResult = rtcEngine.resendReliableMessagesForResume(0)
        assertTrue(resendResult.isFailure)
        assertTrue(resendResult.exceptionOrNull() is RoomException.ConnectException)
    }

    /**
     * Regression: an AddTrack timeout used to leave the cid in pendingTrackResolvers,
     * poisoning every subsequent publish of the same track with DuplicateTrackException
     * until the connection was torn down (or the server eventually responded.
     */
    @Test
    fun addTrackTimeoutDoesNotPoisonRetry() = runTest {
        connect()
        // The default mock handler auto-replies to ADD_TRACK; remove it so we can
        // simulate the "server never responds" case that triggers the timeout.
        wsFactory.unregisterSignalRequestHandler(wsFactory.defaultSignalRequestHandler)

        // Use a SupervisorJob so timeout/cancellation in addTrack does not cancel the test scope.
        val supervisor = CoroutineScope(coroutineRule.dispatcher + SupervisorJob())
        try {
            val cid = TestData.LOCAL_TRACK_PUBLISHED.trackPublished.cid

            val firstPublish = supervisor.async {
                rtcEngine.addTrack(cid, "audio", LivekitModels.TrackType.AUDIO, stream = null)
            }
            runCurrent()

            // Push past the 20s AddTrack deadline without the server replying.
            testScheduler.advanceTimeBy(21_000)
            runCurrent()

            assertTrue("firstPublish should be completed", firstPublish.isCompleted)
            val firstFailure = firstPublish.getCompletionExceptionOrNull()
            assertTrue(
                "Expected TimeoutException, got $firstFailure",
                firstFailure is TimeoutException,
            )

            // Retry with the same cid — must not be rejected by the duplicate guard.
            val secondPublish = supervisor.async {
                rtcEngine.addTrack(cid, "audio", LivekitModels.TrackType.AUDIO, stream = null)
            }
            // runCurrent (not advanceUntilIdle): otherwise the new 20s deadline fires
            // before the simulated server response is delivered.
            runCurrent()

            if (secondPublish.isCompleted) {
                val syncFailure = secondPublish.getCompletionExceptionOrNull()
                assertFalse(
                    "Retry must not fail synchronously with DuplicateTrackException, got $syncFailure",
                    syncFailure is TrackException.DuplicateTrackException,
                )
            }

            // Server now replies for the retry; the second publish should resolve cleanly.
            simulateMessageFromServer(TestData.LOCAL_TRACK_PUBLISHED)
            runCurrent()

            assertTrue("secondPublish should be completed", secondPublish.isCompleted)
            val secondFailure = secondPublish.getCompletionExceptionOrNull()
            assertTrue("Retry should have succeeded, got $secondFailure", secondFailure == null)
            assertEquals(
                TestData.LOCAL_TRACK_PUBLISHED.trackPublished.track.sid,
                secondPublish.getCompleted().sid,
            )
        } finally {
            supervisor.cancel()
        }
    }

    /**
     * Regression: caller cancellation of an in-flight addTrack must also clean up
     * the pendingTrackResolvers entry so the same cid can be retried.
     */
    @Test
    fun addTrackCallerCancellationDoesNotPoisonRetry() = runTest {
        connect()
        wsFactory.unregisterSignalRequestHandler(wsFactory.defaultSignalRequestHandler)

        val supervisor = CoroutineScope(coroutineRule.dispatcher + SupervisorJob())
        try {
            val cid = TestData.LOCAL_TRACK_PUBLISHED.trackPublished.cid

            val firstPublish = supervisor.async {
                rtcEngine.addTrack(cid, "audio", LivekitModels.TrackType.AUDIO, stream = null)
            }
            runCurrent()
            assertFalse("firstPublish should still be in-flight", firstPublish.isCompleted)

            firstPublish.cancel()
            runCurrent()
            assertTrue("firstPublish should be cancelled", firstPublish.isCancelled)

            val secondPublish = supervisor.async {
                rtcEngine.addTrack(cid, "audio", LivekitModels.TrackType.AUDIO, stream = null)
            }
            runCurrent()

            if (secondPublish.isCompleted) {
                val syncFailure = secondPublish.getCompletionExceptionOrNull()
                assertFalse(
                    "Retry must not fail synchronously with DuplicateTrackException, got $syncFailure",
                    syncFailure is TrackException.DuplicateTrackException,
                )
            }

            simulateMessageFromServer(TestData.LOCAL_TRACK_PUBLISHED)
            runCurrent()

            assertTrue("secondPublish should be completed", secondPublish.isCompleted)
            val secondFailure = secondPublish.getCompletionExceptionOrNull()
            assertTrue(
                "Retry after cancellation should have succeeded, got $secondFailure",
                secondFailure == null,
            )
        } finally {
            supervisor.cancel()
        }
    }

    /**
     * After a soft reconnect, the server reports [LivekitRtc.ReconnectResponse.lastMessageSeq]. The engine
     * drops buffered reliable payloads up to that sequence (inclusive) and re-sends the remainder on the
     * reliable data channel — see [RTCEngine.resendReliableMessagesForResume].
     */
    @Test
    fun softReconnectResendsBufferedReliableData() = runTest {
        room.setReconnectionType(ReconnectType.FORCE_SOFT_RECONNECT)

        val publisherOfferHandler: SignalRequestHandler = { request ->
            if (request.hasOffer()) {
                val answer = with(LivekitRtc.SignalResponse.newBuilder()) {
                    answer = with(LivekitRtc.SessionDescription.newBuilder()) {
                        sdp = "remote_answer"
                        type = "answer"
                        id = request.offer.id
                        build()
                    }
                    build()
                }
                wsFactory.receiveMessage(answer)
                true
            } else {
                false
            }
        }
        wsFactory.registerSignalRequestHandler(publisherOfferHandler)
        connect()

        val lastMessageSeq = TestData.RECONNECT.reconnect.lastMessageSeq
        val pubDataChannel =
            getPublisherPeerConnection().dataChannels[RTCEngine.RELIABLE_DATA_CHANNEL_LABEL] as MockDataChannel

        val payloads = listOf(byteArrayOf(1), byteArrayOf(2), byteArrayOf(3))
        for (payload in payloads) {
            assertTrue(room.localParticipant.publishData(payload).isSuccess)
        }
        assertEquals(3, pubDataChannel.sentBuffers.size)

        disconnectPeerConnection()
        testScheduler.advanceTimeBy(1000)
        wsFactory.listener.onOpen(wsFactory.ws, createOpenResponse(wsFactory.request))
        simulateMessageFromServer(TestData.RECONNECT)
        connectPeerConnection()

        advanceUntilIdle()

        val expectedResentSequences = listOf(1, 2, 3).filter { it > lastMessageSeq }
        assertEquals(3 + expectedResentSequences.size, pubDataChannel.sentBuffers.size)
        expectedResentSequences.forEachIndexed { index, sequence ->
            val packet = DataPacket.parseFrom(
                ByteString.copyFrom(pubDataChannel.sentBuffers[3 + index].data),
            )
            assertEquals(sequence, packet.sequence)
            assertTrue(
                packet.user.payload.toByteArray().contentEquals(byteArrayOf(sequence.toByte())),
            )
        }
    }
}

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

import io.livekit.android.room.track.DataPublishReliability
import io.livekit.android.room.track.FecProtection
import io.livekit.android.room.track.FecProtectionLevel
import io.livekit.android.room.track.LocalTrackPublication
import io.livekit.android.room.track.LocalVideoTrack
import io.livekit.android.room.track.LocalVideoTrackOptions
import io.livekit.android.room.track.RemoteTrackPublication
import io.livekit.android.room.track.Track
import io.livekit.android.room.track.VideoCaptureParameter
import io.livekit.android.test.MockE2ETest
import io.livekit.android.test.mock.MockDataChannel
import io.livekit.android.test.mock.MockEglBase
import io.livekit.android.test.mock.MockMediaStream
import io.livekit.android.test.mock.MockRTCThreadToken
import io.livekit.android.test.mock.MockRtpReceiver
import io.livekit.android.test.mock.MockVideoCapturer
import io.livekit.android.test.mock.MockVideoStreamTrack
import io.livekit.android.test.mock.SignalRequestHandler
import io.livekit.android.test.mock.TestData
import io.livekit.android.test.mock.createMediaStreamId
import io.livekit.android.test.mock.room.track.createMockLocalAudioTrack
import io.livekit.android.test.util.toPBByteString
import io.livekit.android.util.toOkioByteString
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import livekit.LivekitRtc
import livekit.org.webrtc.MediaStreamTrack
import livekit.org.webrtc.PeerConnection
import livekit.org.webrtc.RtpParameters
import livekit.org.webrtc.VideoSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.ParameterizedRobolectricTestRunner

/**
 * For tests that only target one reconnection type.
 *
 * Tests that cover all connection types should be put in [RoomReconnectionTypesMockE2ETest].
 */
@ExperimentalCoroutinesApi
@RunWith(ParameterizedRobolectricTestRunner::class)
class RoomReconnectionMockE2ETest(singlePeerConnection: Boolean) : MockE2ETest(singlePeerConnection) {

    @Test
    fun softReconnectSendsSyncState() = runTest {
        room.setReconnectionType(ReconnectType.FORCE_SOFT_RECONNECT)

        connect()

        wsFactory.listener.onMessage(
            wsFactory.ws,
            TestData.PARTICIPANT_JOIN.toOkioByteString(),
        )

        room.onAddTrack(
            MockRtpReceiver.create(),
            MockVideoStreamTrack(),
            arrayOf(
                MockMediaStream(
                    id = createMediaStreamId(
                        TestData.REMOTE_PARTICIPANT.sid,
                        TestData.REMOTE_VIDEO_TRACK.sid,
                    ),
                ),
            ),
        )

        advanceUntilIdle()

        disconnectPeerConnection()
        // Wait so that the reconnect job properly starts first.
        testScheduler.advanceTimeBy(1000)
        reconnectWebsocket()
        connectPeerConnection()

        testScheduler.advanceUntilIdle()
        val sentRequests = wsFactory.ws.sentRequests
        val sentSyncState = sentRequests.any { requestString ->
            val sentRequest = LivekitRtc.SignalRequest.newBuilder()
                .mergeFrom(requestString.toPBByteString())
                .build()

            // Should send zero since we auto subscribe and don't want to unsub from anything.
            assertEquals(0, sentRequest.syncState.subscription.participantTracksCount)
            return@any sentRequest.hasSyncState()
        }

        assertTrue(sentSyncState)
    }

    @Test
    fun softReconnectSendsSyncStatePreSubscribe() = runTest {
        room.setReconnectionType(ReconnectType.FORCE_SOFT_RECONNECT)

        connect()

        wsFactory.listener.onMessage(
            wsFactory.ws,
            TestData.PARTICIPANT_JOIN.toOkioByteString(),
        )

        advanceUntilIdle()

        disconnectPeerConnection()
        // Wait so that the reconnect job properly starts first.
        testScheduler.advanceTimeBy(1000)
        reconnectWebsocket()
        connectPeerConnection()

        testScheduler.advanceUntilIdle()
        val sentRequests = wsFactory.ws.sentRequests
        val sentSyncState = sentRequests.any { requestString ->
            val sentRequest = LivekitRtc.SignalRequest.newBuilder()
                .mergeFrom(requestString.toPBByteString())
                .build()

            // Should send zero since we auto subscribe and don't want to unsub from anything.
            assertEquals(0, sentRequest.syncState.subscription.participantTracksCount)
            return@any sentRequest.hasSyncState()
        }

        assertTrue(sentSyncState)
    }

    @Test
    fun softReconnectSyncStateCarriesSubscriberDescriptions() = runTest {
        room.setReconnectionType(ReconnectType.FORCE_SOFT_RECONNECT)

        connect()

        disconnectPeerConnection()
        // Wait so that the reconnect job properly starts first.
        testScheduler.advanceTimeBy(1000)
        reconnectWebsocket()
        connectPeerConnection()

        testScheduler.advanceUntilIdle()
        val syncState = wsFactory.ws.sentRequests
            .map { requestString ->
                LivekitRtc.SignalRequest.newBuilder()
                    .mergeFrom(requestString.toPBByteString())
                    .build()
            }
            .last { it.hasSyncState() }
            .syncState

        // The receiving peer connection's descriptions. A subscriber answers the server's offer,
        // while a single peer connection holds the server's answer to its own offer.
        val expectedAnswer: String
        val expectedOffer: String
        if (singlePeerConnection) {
            val peerConnection = getPublisherPeerConnection()
            expectedAnswer = peerConnection.remoteDescription!!.description
            expectedOffer = peerConnection.localDescription!!.description
        } else {
            expectedAnswer = getSubscriberPeerConnection().localDescription!!.description
            expectedOffer = TestData.OFFER.offer.sdp
        }
        assertEquals("answer", syncState.answer.type)
        assertEquals(expectedAnswer, syncState.answer.sdp)
        assertEquals("offer", syncState.offer.type)
        assertEquals(expectedOffer, syncState.offer.sdp)
    }

    @Test
    fun softReconnectSendsSyncStateUnsub() = runTest {
        room.setReconnectionType(ReconnectType.FORCE_SOFT_RECONNECT)

        connect()

        wsFactory.listener.onMessage(
            wsFactory.ws,
            TestData.PARTICIPANT_JOIN.toOkioByteString(),
        )

        room.onAddTrack(
            MockRtpReceiver.create(),
            MockVideoStreamTrack(),
            arrayOf(
                MockMediaStream(
                    id = createMediaStreamId(
                        TestData.REMOTE_PARTICIPANT.sid,
                        TestData.REMOTE_VIDEO_TRACK.sid,
                    ),
                ),
            ),
        )

        advanceUntilIdle()

        val remoteTrackPub = room.remoteParticipants.values.first().getTrackPublication(Track.Source.CAMERA) as RemoteTrackPublication
        remoteTrackPub.setSubscribed(false)

        disconnectPeerConnection()
        // Wait so that the reconnect job properly starts first.
        testScheduler.advanceTimeBy(1000)
        reconnectWebsocket()
        connectPeerConnection()

        testScheduler.advanceUntilIdle()
        val sentRequests = wsFactory.ws.sentRequests
        val sentSyncState = sentRequests.any { requestString ->
            val sentRequest = LivekitRtc.SignalRequest.newBuilder()
                .mergeFrom(requestString.toPBByteString())
                .build()

            // Should include the track of the remote participant to unsubscribe.
            assertEquals(1, sentRequest.syncState.subscription.participantTracksCount)
            return@any sentRequest.hasSyncState()
        }

        assertTrue(sentSyncState)
    }

    @Test
    fun softReconnectResendsPackets() = runTest {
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

        for (i in 1..5) {
            assertTrue(room.localParticipant.publishData(ByteArray(i), reliability = DataPublishReliability.RELIABLE).isSuccess)
        }
        disconnectPeerConnection()
        // Wait so that the reconnect job properly starts first.
        testScheduler.advanceTimeBy(1000)
        reconnectWebsocket()
        connectPeerConnection()

        testScheduler.advanceUntilIdle()
        val pubPeerConnection = getPublisherPeerConnection()
        val pubDataChannel = pubPeerConnection.dataChannels[RTCEngine.RELIABLE_DATA_CHANNEL_LABEL] as MockDataChannel

        val expectedResentCount = (1..5).count { it > lastMessageSeq }
        assertEquals(5 + expectedResentCount, pubDataChannel.sentBuffers.size)
    }

    @Test
    fun softReconnectConfiguration() = runTest {
        room.setReconnectionType(ReconnectType.FORCE_SOFT_RECONNECT)
        connect()
        disconnectPeerConnection()
        // Wait so that the reconnect job properly starts first.
        testScheduler.advanceTimeBy(1000)
        reconnectWebsocket()
        connectPeerConnection()

        val rtcConfig = getSubscriberPeerConnection().rtcConfig
        assertEquals(PeerConnection.IceTransportsType.RELAY, rtcConfig.iceTransportsType)

        val sentIceServers = TestData.RECONNECT.reconnect.iceServersList
            .map { server -> server.toWebrtc() }
        assertEquals(sentIceServers, rtcConfig.iceServers)
    }

    @Test
    fun fullReconnectRepublishesTracks() = runTest {
        room.setReconnectionType(ReconnectType.FORCE_FULL_RECONNECT)
        connect()

        // publish track
        room.localParticipant.publishAudioTrack(
            track = createMockLocalAudioTrack(),
        )

        disconnectPeerConnection()
        // Wait so that the reconnect job properly starts first.
        testScheduler.advanceTimeBy(1000)
        reconnectWebsocket()
        connectPeerConnection()

        testScheduler.advanceUntilIdle()
        val sentRequests = wsFactory.ws.sentRequests
        val sentAddTrack = sentRequests.any { requestString ->
            val sentRequest = LivekitRtc.SignalRequest.newBuilder()
                .mergeFrom(requestString.toPBByteString())
                .build()

            return@any sentRequest.hasAddTrack()
        }

        println(sentRequests)
        assertTrue(sentAddTrack)
    }

    @Test
    fun fullReconnectRepublishesWithSwitchedFecProtection() = runTest {
        room.setReconnectionType(ReconnectType.FORCE_FULL_RECONNECT)
        room.videoTrackPublishDefaults = room.videoTrackPublishDefaults.copy(simulcast = false)
        connect()

        room.localParticipant.publishVideoTrack(track = createLocalVideoTrack())
        val publication = room.localParticipant.videoTrackPublications.first().first as LocalTrackPublication
        publication.setFecProtection(FecProtection.Minimum(FecProtectionLevel.MEDIUM))

        disconnectPeerConnection()
        // Wait so that the reconnect job properly starts first.
        testScheduler.advanceTimeBy(1000)
        reconnectWebsocket()
        connectPeerConnection()
        testScheduler.advanceUntilIdle()

        val transceiver = getPublisherPeerConnection().transceivers
            .last { it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO }
        val fecProtection = requireNotNull(transceiver.sender.parameters.fecProtection)
        assertEquals(RtpParameters.FecProtectionMode.MINIMUM, fecProtection.mode)
        assertEquals(0.25, fecProtection.protectionFactor, 0.0)
    }

    private fun TestScope.fullReconnect() {
        disconnectPeerConnection()
        // Wait so that the reconnect job properly starts first.
        testScheduler.advanceTimeBy(1000)
        reconnectWebsocket()
        connectPeerConnection()
        testScheduler.advanceUntilIdle()
    }

    private fun publishedVideoFecMode(): RtpParameters.FecProtectionMode {
        val transceiver = getPublisherPeerConnection().transceivers
            .last { it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO }
        return requireNotNull(transceiver.sender.parameters.fecProtection?.mode)
    }

    @Test
    fun retainedPublicationSetsFecProtectionOnReplacement() = runTest {
        room.setReconnectionType(ReconnectType.FORCE_FULL_RECONNECT)
        room.videoTrackPublishDefaults = room.videoTrackPublishDefaults.copy(simulcast = false)
        connect()

        room.localParticipant.publishVideoTrack(track = createLocalVideoTrack())
        val retained = room.localParticipant.videoTrackPublications.first().first as LocalTrackPublication

        fullReconnect()

        val replacement = room.localParticipant.videoTrackPublications.first().first as LocalTrackPublication
        assertTrue(replacement !== retained)

        retained.setFecProtection(FecProtection.Disabled)

        assertEquals(FecProtection.Disabled, replacement.fecProtection)
        assertEquals(FecProtection.Disabled, retained.fecProtection)
        assertEquals(RtpParameters.FecProtectionMode.DISABLED, publishedVideoFecMode())

        fullReconnect()

        val republished = room.localParticipant.videoTrackPublications.first().first as LocalTrackPublication
        assertEquals(FecProtection.Disabled, republished.fecProtection)
        assertEquals(RtpParameters.FecProtectionMode.DISABLED, publishedVideoFecMode())
    }

    @Test
    fun fecProtectionSetWhilePendingRepublishIsRepublished() = runTest {
        room.setReconnectionType(ReconnectType.FORCE_FULL_RECONNECT)
        room.videoTrackPublishDefaults = room.videoTrackPublishDefaults.copy(simulcast = false)
        connect()

        room.localParticipant.publishVideoTrack(track = createLocalVideoTrack())
        val publication = room.localParticipant.videoTrackPublications.first().first as LocalTrackPublication

        disconnectPeerConnection()
        // Wait so that the reconnect job properly starts first.
        testScheduler.advanceTimeBy(1000)
        assertTrue(room.localParticipant.videoTrackPublications.isEmpty())

        publication.setFecProtection(FecProtection.Fixed(FecProtectionLevel.HIGH))

        reconnectWebsocket()
        connectPeerConnection()
        testScheduler.advanceUntilIdle()

        val republished = room.localParticipant.videoTrackPublications.first().first as LocalTrackPublication
        assertEquals(FecProtection.Fixed(FecProtectionLevel.HIGH), republished.fecProtection)
        assertEquals(RtpParameters.FecProtectionMode.FIXED, publishedVideoFecMode())
    }

    private fun createLocalVideoTrack() = LocalVideoTrack(
        capturer = MockVideoCapturer(),
        source = mock(VideoSource::class.java),
        name = "",
        options = LocalVideoTrackOptions(
            isScreencast = false,
            deviceId = null,
            position = null,
            captureParams = VideoCaptureParameter(width = 1280, height = 720, maxFps = 30),
        ),
        rtcTrack = MockVideoStreamTrack(),
        peerConnectionFactory = component.peerConnectionFactory(),
        context = context,
        eglBase = MockEglBase(),
        defaultsManager = DefaultsManager(),
        trackFactory = mock(LocalVideoTrack.Factory::class.java),
        rtcThreadToken = MockRTCThreadToken(),
    )

    @Test
    fun fullReconnectStopsFeatureUpdatesFromOldPublication() = runTest {
        room.setReconnectionType(ReconnectType.FORCE_FULL_RECONNECT)
        connect()

        val audioTrack = createMockLocalAudioTrack()
        room.localParticipant.publishAudioTrack(track = audioTrack)

        fullReconnect()

        val baseline = countAudioTrackFeatureUpdates()
        assertTrue(audioTrack.applyOptions(audioTrack.options.copy(echoCancellation = false)).isSuccess)
        testScheduler.advanceUntilIdle()

        assertEquals(1, countAudioTrackFeatureUpdates() - baseline)
    }

    private fun countAudioTrackFeatureUpdates() = wsFactory.ws.sentRequests.count { requestString ->
        LivekitRtc.SignalRequest.newBuilder()
            .mergeFrom(requestString.toPBByteString())
            .build()
            .hasUpdateAudioTrack()
    }
}

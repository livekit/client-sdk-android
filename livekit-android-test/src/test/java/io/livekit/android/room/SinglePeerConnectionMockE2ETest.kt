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

import io.livekit.android.ConnectOptions
import io.livekit.android.events.RoomEvent
import io.livekit.android.room.participant.RemoteParticipant
import io.livekit.android.room.track.LocalVideoTrack
import io.livekit.android.room.track.LocalVideoTrackOptions
import io.livekit.android.room.track.Track
import io.livekit.android.room.track.VideoCaptureParameter
import io.livekit.android.room.util.SignalUrlBuilder
import io.livekit.android.test.MockE2ETest
import io.livekit.android.test.events.EventCollector
import io.livekit.android.test.mock.MockAudioStreamTrack
import io.livekit.android.test.mock.MockDataChannel
import io.livekit.android.test.mock.MockEglBase
import io.livekit.android.test.mock.MockMediaStream
import io.livekit.android.test.mock.MockRTCThreadToken
import io.livekit.android.test.mock.MockVideoCapturer
import io.livekit.android.test.mock.MockVideoStreamTrack
import io.livekit.android.test.mock.TestData
import io.livekit.android.test.mock.createMediaStreamId
import io.livekit.android.test.util.toPBByteString
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import livekit.LivekitModels
import livekit.LivekitRtc
import livekit.org.webrtc.DataChannel
import livekit.org.webrtc.MediaStreamTrack
import livekit.org.webrtc.PeerConnection
import livekit.org.webrtc.RtpTransceiver
import livekit.org.webrtc.VideoSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.kotlin.any
import org.mockito.kotlin.argThat
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner

/**
 * Connecting with [ConnectOptions.singlePeerConnection] to a server that serves `/rtc/v1`:
 * one peer connection carries the join-time offer, the server's media sections, and the
 * received tracks.
 */
@ExperimentalCoroutinesApi
@RunWith(RobolectricTestRunner::class)
class SinglePeerConnectionMockE2ETest : MockE2ETest() {

    private fun publisherPeerConnection() = getPublisherPeerConnection()

    /**
     * Answers the client's most recent offer sent over the signal connection, with
     * [midToTrackId] as the answer's mapping of receiving media sections to track IDs.
     */
    private fun TestScope.answerLastOffer(midToTrackId: Map<String, String> = emptyMap()) {
        answerOffer(sentOffers().last().id, midToTrackId)
    }

    private fun TestScope.answerOffer(offerId: Int, midToTrackId: Map<String, String> = emptyMap()) {
        simulateMessageFromServer(answerTo(offerId, midToTrackId))
        advanceUntilIdle()
    }

    /**
     * Joins through `/rtc/v1` and leaves the offer bundled with the join request unanswered.
     */
    private suspend fun TestScope.joinSinglePeerConnection() {
        val connectJob = coroutineRule.scope.launch {
            room.connect(
                url = TestData.EXAMPLE_URL,
                token = "token",
                options = ConnectOptions(singlePeerConnection = true),
            )
        }
        prepareSignal()
        connectJob.join()
        advanceUntilIdle()
    }

    /**
     * Joins through `/rtc/v1`, answers the offer bundled with the join request, and connects
     * the peer connection.
     */
    private suspend fun TestScope.connectSinglePeerConnection() {
        joinSinglePeerConnection()

        answerOffer(joinOffer().id)
        publisherPeerConnection().moveToIceConnectionState(PeerConnection.IceConnectionState.CONNECTED)
        runCurrent()
    }

    /**
     * Has the server require [audios] receiving audio sections and [videos] video ones, which
     * leaves the renegotiation offer that follows unanswered.
     */
    private fun TestScope.requireMediaSections(audios: Int, videos: Int) {
        val requirement = with(LivekitRtc.SignalResponse.newBuilder()) {
            setMediaSectionsRequirement(
                with(LivekitRtc.MediaSectionsRequirement.newBuilder()) {
                    numAudios = audios
                    numVideos = videos
                    build()
                },
            )
            build()
        }
        simulateMessageFromServer(requirement)
        advanceUntilIdle()
    }

    @Test
    fun joinsThroughV1WithOnePeerConnection() = runTest {
        val collector = EventCollector(room.events, coroutineRule.scope)

        connectSinglePeerConnection()

        val request = wsFactory.request
        assertEquals("/rtc/v1", request.url.encodedPath)
        assertNotNull(request.url.queryParameter(SignalUrlBuilder.QUERY_JOIN_REQUEST))
        assertTrue(component.rtcEngine().transport is SinglePeerConnectionTransport)
        assertSame(getPublisherPeerConnection(), getSubscriberPeerConnection())
        assertEquals(Room.State.CONNECTED, room.state)
        val events = collector.stopCollecting()
        assertTrue(events.none { it is RoomEvent.FailedToConnect })
    }

    @Test
    fun publisherOfferRidesInTheJoinRequest() = runTest {
        joinSinglePeerConnection()

        val offer = joinOffer()
        assertEquals("offer", offer.type)
        assertEquals(1, offer.id)
        assertTrue(offer.sdp.isNotEmpty())
        assertTrue("no offer is expected over the signal connection", sentOffers().isEmpty())

        answerOffer(offer.id)

        assertEquals(offer.sdp, publisherPeerConnection().localDescription?.description)
        assertTrue("the answered join offer must not be offered again", sentOffers().isEmpty())
    }

    @Test
    fun rejectedJoinOfferRejoinsWithANewPeerConnection() = runTest {
        joinSinglePeerConnection()
        val joinRequest = wsFactory.request
        val rejectingPeerConnection = publisherPeerConnection()
        rejectingPeerConnection.localDescriptionError = "rejected"

        simulateMessageFromServer(answerTo(joinOffer().id))
        // Wait so that the reconnect job properly starts first.
        testScheduler.advanceTimeBy(1000)

        val rejoinRequest = wsFactory.request
        assertTrue("expected a new websocket for the rejoin", rejoinRequest !== joinRequest)
        assertEquals("/rtc/v1", rejoinRequest.url.encodedPath)
        assertNull(rejectingPeerConnection.remoteDescription)

        wsFactory.listener.onOpen(wsFactory.ws, createOpenResponse(rejoinRequest))
        simulateMessageFromServer(TestData.JOIN)
        runCurrent()
        assertTrue("expected a new peer connection for the rejoin", publisherPeerConnection() !== rejectingPeerConnection)
        simulateMessageFromServer(answerTo(joinOffer().id))
        publisherPeerConnection().moveToIceConnectionState(PeerConnection.IceConnectionState.CONNECTED)
        testScheduler.advanceUntilIdle()

        assertEquals(Room.State.CONNECTED, room.state)
    }

    @Test
    fun publisherOffersOnJoinWithoutOfferingToReceive() = runTest {
        connectSinglePeerConnection()

        val constraints = publisherPeerConnection().lastOfferConstraints
        assertNotNull(constraints)
        assertTrue(constraints!!.mandatory.isEmpty())
    }

    @Test
    fun mediaSectionsRequirementAddsReceivingSections() = runTest {
        connectSinglePeerConnection()

        requireMediaSections(audios = 1, videos = 2)
        answerLastOffer()

        val transceivers = publisherPeerConnection().transceivers
        assertEquals(3, transceivers.size)
        assertTrue(transceivers.all { it.direction == RtpTransceiver.RtpTransceiverDirection.RECV_ONLY })
        assertEquals(1, transceivers.count { it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO })
        assertEquals(2, transceivers.count { it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO })
    }

    @Test
    fun receivingVideoSectionsKeepFlexFecByDefault() = runTest {
        connectSinglePeerConnection()

        requireMediaSections(audios = 0, videos = 1)

        val transceiver = publisherPeerConnection().transceivers.single()
        verify(transceiver, never()).setCodecPreferences(any())
    }

    @Test
    fun receivingVideoSectionsExcludeFlexFecWhenRoomDisablesIt() = runTest {
        room.flexFec = false
        connectSinglePeerConnection()

        requireMediaSections(audios = 1, videos = 2)

        val transceivers = publisherPeerConnection().transceivers
        transceivers.filter { it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO }.forEach { transceiver ->
            verify(transceiver).setCodecPreferences(
                argThat { codecs -> codecs.isNotEmpty() && codecs.none { it.name.lowercase() == "flexfec-03" } },
            )
        }
        val audio = transceivers.single { it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO }
        verify(audio, never()).setCodecPreferences(any())
    }

    @Test
    fun audioOffersAdvertiseOpusNack() = runTest {
        connectSinglePeerConnection()
        publisherPeerConnection().offerDescription = OpusNackOfferTest.OFFER

        requireMediaSections(audios = 1, videos = 0)

        val offer = sentOffers().last().sdp
        assertTrue("expected Opus NACK in the offer:\n$offer", offer.lineSequence().any { it == "a=rtcp-fb:109 nack" })
    }

    /**
     * Adds one receiving audio section with mid "0" and a track on its receiver, and leaves
     * the renegotiation offer unanswered.
     */
    private fun TestScope.addReceivingAudioSection(): RtpTransceiver {
        requireMediaSections(audios = 1, videos = 0)
        val transceiver = publisherPeerConnection().transceivers.single()
        whenever(transceiver.mid).thenReturn("0")
        whenever(transceiver.receiver.track()).thenReturn(MockAudioStreamTrack())
        return transceiver
    }

    /**
     * Has the peer connection report [transceiver] as receiving and then the track on its
     * receiver, in the order libwebrtc does. The stream ID names the participant but no track
     * SID, so only the answer's mapping can resolve it.
     */
    private fun reportReceiving(transceiver: RtpTransceiver) {
        val observer = publisherPeerConnection().observer
        observer?.onTrack(transceiver)
        observer?.onAddTrack(
            transceiver.receiver,
            arrayOf(MockMediaStream(id = createMediaStreamId(TestData.REMOTE_PARTICIPANT.sid, "stream"))),
        )
    }

    private fun TestScope.reportTrack(transceiver: RtpTransceiver) {
        reportReceiving(transceiver)
        advanceUntilIdle()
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
    fun unpublishAfterRemoteTrackStopsVideoTransceiver() = runTest {
        connectSinglePeerConnection()
        simulateMessageFromServer(TestData.PARTICIPANT_JOIN)
        val remoteParticipant = room.getParticipantBySid(TestData.REMOTE_PARTICIPANT.sid) as RemoteParticipant
        val receiving = addReceivingAudioSection()
        val videoTrack = createLocalVideoTrack()
        room.localParticipant.publishVideoTrack(videoTrack)
        val sending = publisherPeerConnection().transceivers.single {
            it.direction == RtpTransceiver.RtpTransceiverDirection.SEND_ONLY
        }
        publisherPeerConnection().disposesTransceiversOnGet = true
        answerLastOffer(midToTrackId = mapOf("0" to TestData.REMOTE_AUDIO_TRACK.sid))
        reportTrack(receiving)
        assertNotNull(remoteParticipant.getTrackPublication(Track.Source.MICROPHONE)?.track)

        room.localParticipant.unpublishTrack(videoTrack)

        verify(sending).stopInternal()
    }

    @Test
    fun reportedTrackResolvesThroughAnswerMapping() = runTest {
        connectSinglePeerConnection()
        simulateMessageFromServer(TestData.PARTICIPANT_JOIN)
        val remoteParticipant = room.getParticipantBySid(TestData.REMOTE_PARTICIPANT.sid) as RemoteParticipant
        val transceiver = addReceivingAudioSection()
        val collector = EventCollector(room.events, coroutineRule.scope)
        answerLastOffer(midToTrackId = mapOf("0" to TestData.REMOTE_AUDIO_TRACK.sid))

        reportTrack(transceiver)

        val events = collector.stopCollecting()
        assertEquals(1, events.count { it is RoomEvent.TrackSubscribed })
        val micPub = remoteParticipant.getTrackPublication(Track.Source.MICROPHONE)
        assertNotNull(micPub?.track)
    }

    @Test
    fun mappedTrackIsNotAttachedUntilReported() = runTest {
        connectSinglePeerConnection()
        simulateMessageFromServer(TestData.PARTICIPANT_JOIN)
        val remoteParticipant = room.getParticipantBySid(TestData.REMOTE_PARTICIPANT.sid) as RemoteParticipant
        addReceivingAudioSection()

        answerLastOffer(midToTrackId = mapOf("0" to TestData.REMOTE_AUDIO_TRACK.sid))

        assertNull(remoteParticipant.getTrackPublication(Track.Source.MICROPHONE)?.track)
    }

    @Test
    fun trackReportedAfterReboundAttachesToTheNewPublication() = runTest {
        connectSinglePeerConnection()
        val secondAudioTrack = with(TestData.REMOTE_AUDIO_TRACK.toBuilder()) {
            sid = "TR_second_remote_audio_track_sid"
            source = LivekitModels.TrackSource.SCREEN_SHARE_AUDIO
            build()
        }
        val participantWithTwoAudioTracks = with(TestData.PARTICIPANT_JOIN.toBuilder()) {
            update = with(update.toBuilder()) {
                clearParticipants()
                addParticipants(TestData.REMOTE_PARTICIPANT.toBuilder().addTracks(secondAudioTrack))
                build()
            }
            build()
        }
        simulateMessageFromServer(participantWithTwoAudioTracks)
        val remoteParticipant = room.getParticipantBySid(TestData.REMOTE_PARTICIPANT.sid) as RemoteParticipant
        val transceiver = addReceivingAudioSection()
        answerLastOffer(midToTrackId = mapOf("0" to TestData.REMOTE_AUDIO_TRACK.sid))
        reportTrack(transceiver)

        // The server binds another track to the same section and libwebrtc reports it again.
        publisherPeerConnection().observer?.onRenegotiationNeeded()
        advanceUntilIdle()
        answerLastOffer(midToTrackId = mapOf("0" to secondAudioTrack.sid))
        reportTrack(transceiver)

        assertNotNull(remoteParticipant.getTrackPublication(Track.Source.SCREEN_SHARE_AUDIO)?.track)
    }

    @Test
    fun reportedTrackAttachesOncePublicationArrives() = runTest {
        connectSinglePeerConnection()
        val participantWithoutTracks = with(TestData.PARTICIPANT_JOIN.toBuilder()) {
            update = with(update.toBuilder()) {
                clearParticipants()
                addParticipants(TestData.REMOTE_PARTICIPANT.toBuilder().clearTracks())
                build()
            }
            build()
        }
        simulateMessageFromServer(participantWithoutTracks)
        val transceiver = addReceivingAudioSection()
        val collector = EventCollector(room.events, coroutineRule.scope)
        answerLastOffer(midToTrackId = mapOf("0" to TestData.REMOTE_AUDIO_TRACK.sid))

        reportReceiving(transceiver)
        runCurrent()
        simulateMessageFromServer(TestData.PARTICIPANT_JOIN)
        advanceUntilIdle()

        val subscribed = collector.stopCollecting().filterIsInstance<RoomEvent.TrackSubscribed>()
        assertEquals(1, subscribed.size)
        val remoteParticipant = room.getParticipantBySid(TestData.REMOTE_PARTICIPANT.sid) as RemoteParticipant
        assertSame(subscribed.single().track, remoteParticipant.getTrackPublication(Track.Source.MICROPHONE)?.track)
    }

    @Test
    fun zeroCountRequirementSendsOffer() = runTest {
        connectSinglePeerConnection()
        val offersBefore = sentOffers().size

        requireMediaSections(audios = 0, videos = 0)

        assertEquals(offersBefore + 1, sentOffers().size)
        assertTrue(publisherPeerConnection().transceivers.isEmpty())
    }

    @Test
    fun publishDataWaitsForTheDataChannelToOpen() = runTest {
        connectSinglePeerConnection()
        val channel = publisherPeerConnection().dataChannels[RTCEngine.RELIABLE_DATA_CHANNEL_LABEL] as MockDataChannel
        channel.state = DataChannel.State.CONNECTING

        val publish = async { room.localParticipant.publishData("hello".toByteArray()) }
        runCurrent()
        assertTrue("published before the data channel opened", publish.isActive)

        channel.state = DataChannel.State.OPEN
        val result = publish.await()

        assertTrue("publishData failed: ${result.exceptionOrNull()}", result.isSuccess)
        assertEquals(1, channel.sentBuffers.size)
    }

    @Test
    fun serverOfferIsIgnored() = runTest {
        connectSinglePeerConnection()
        val sentBefore = wsFactory.ws.sentRequests.size

        simulateMessageFromServer(TestData.OFFER)
        advanceUntilIdle()

        val answers = wsFactory.ws.sentRequests.drop(sentBefore)
            .map { LivekitRtc.SignalRequest.newBuilder().mergeFrom(it.toPBByteString()).build() }
            .count { it.hasAnswer() }
        assertEquals(0, answers)
        assertEquals(Room.State.CONNECTED, room.state)
    }
}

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

import io.livekit.android.events.RoomEvent
import io.livekit.android.room.participant.Participant
import io.livekit.android.test.MockE2ETest
import io.livekit.android.test.assert.assertIsClassList
import io.livekit.android.test.events.EventCollector
import io.livekit.android.test.mock.TestData
import kotlinx.coroutines.ExperimentalCoroutinesApi
import livekit.LivekitModels.ParticipantInfo
import livekit.LivekitRtc.ParticipantUpdate
import livekit.LivekitRtc.SignalResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * A participant that rejoins with the same identity gets a new session (a new sid). Updates for its
 * previous session can still arrive afterwards, and must not affect the new session.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class RoomParticipantSessionMockE2ETest : MockE2ETest() {

    private val identity = Participant.Identity(TestData.REMOTE_PARTICIPANT.identity)

    private val oldSession = TestData.REMOTE_PARTICIPANT.toBuilder()
        .setSid("PA_old")
        .setJoinedAt(100)
        .setJoinedAtMs(100_000)
        .build()

    private val newSession = TestData.REMOTE_PARTICIPANT.toBuilder()
        .setSid("PA_new")
        .setJoinedAt(200)
        .setJoinedAtMs(200_000)
        .clearTracks()
        .addTracks(TestData.REMOTE_AUDIO_TRACK.toBuilder().setSid("TR_new_audio"))
        .build()

    @Test
    fun lateDisconnectForOlderSessionKeepsNewSession() = runTest {
        connectWithSessions(oldSession, newSession)

        val collector = EventCollector(room.events, coroutineRule.scope)
        simulateMessageFromServer(participantUpdate(oldSession.disconnected()))

        assertEquals(emptyList<RoomEvent>(), collector.stopCollecting())
        assertNewSessionIsCurrent()
    }

    @Test
    fun replayedDisconnectForOlderSessionKeepsNewSession() = runTest {
        connectWithSessions(oldSession, newSession)

        // On resume, the server replays recent disconnects without join times.
        val replayed = ParticipantInfo.newBuilder()
            .setSid(oldSession.sid)
            .setIdentity(oldSession.identity)
            .setState(ParticipantInfo.State.DISCONNECTED)
            .build()
        simulateMessageFromServer(participantUpdate(replayed))

        assertNewSessionIsCurrent()
    }

    @Test
    fun lateUpdateForOlderSessionKeepsNewSession() = runTest {
        connectWithSessions(oldSession, newSession)

        val collector = EventCollector(room.events, coroutineRule.scope)
        simulateMessageFromServer(participantUpdate(oldSession))

        assertEquals(emptyList<RoomEvent>(), collector.stopCollecting())
        assertNewSessionIsCurrent()
    }

    @Test
    fun disconnectForCurrentSessionRemovesParticipant() = runTest {
        connectWithSessions(oldSession, newSession)

        val collector = EventCollector(room.events, coroutineRule.scope)
        simulateMessageFromServer(participantUpdate(newSession.disconnected()))

        assertIsClassList(
            listOf(
                RoomEvent.TrackUnpublished::class.java,
                RoomEvent.ParticipantDisconnected::class.java,
            ),
            collector.stopCollecting(),
        )
        assertFalse(room.remoteParticipants.containsKey(identity))
    }

    @Test
    fun disconnectForNewerSessionRemovesParticipant() = runTest {
        connectWithSessions(oldSession)

        simulateMessageFromServer(participantUpdate(newSession.disconnected()))

        assertFalse(room.remoteParticipants.containsKey(identity))
    }

    @Test
    fun olderSessionSidNoLongerResolves() = runTest {
        connectWithSessions(oldSession, newSession)

        assertNull(room.getParticipantBySid(oldSession.sid))
        assertSame(room.remoteParticipants[identity], room.getParticipantBySid(newSession.sid))
    }

    @Test
    fun ignoredUpdateIsNotForwardedToDataTracks() = runTest {
        connectWithSessions(oldSession, newSession)

        val otherParticipant = TestData.REMOTE_PARTICIPANT.toBuilder()
            .setSid("PA_other")
            .setIdentity("other_identity")
            .build()
        simulateMessageFromServer(participantUpdate(oldSession.disconnected(), otherParticipant))

        val forwarded = SignalResponse.parseFrom(remoteDataTrackManagerFactory.manager.handledParticipantUpdates.last())
        assertEquals(listOf(otherParticipant), forwarded.update.participantsList)
    }

    private suspend fun connectWithSessions(vararg sessions: ParticipantInfo) {
        connect()
        for (session in sessions) {
            simulateMessageFromServer(participantUpdate(session))
        }
    }

    private fun assertNewSessionIsCurrent() {
        val participant = room.remoteParticipants[identity]
        assertNotNull(participant)
        assertEquals(Participant.Sid(newSession.sid), participant!!.sid)
        assertEquals(setOf("TR_new_audio"), participant.trackPublications.keys)
    }

    private fun participantUpdate(vararg infos: ParticipantInfo): SignalResponse =
        with(SignalResponse.newBuilder()) {
            update = ParticipantUpdate.newBuilder().addAllParticipants(infos.toList()).build()
            build()
        }

    private fun ParticipantInfo.disconnected(): ParticipantInfo =
        toBuilder().setState(ParticipantInfo.State.DISCONNECTED).build()
}

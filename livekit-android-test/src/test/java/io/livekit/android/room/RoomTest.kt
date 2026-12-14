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

import android.content.Context
import android.media.AudioManager
import android.net.ConnectivityManager.NetworkCallback
import android.net.Network
import androidx.test.core.app.ApplicationProvider
import com.twilio.audioswitch.AudioDeviceChangeListener
import io.livekit.android.audio.AudioHandler
import io.livekit.android.audio.AudioSwitchHandler
import io.livekit.android.audio.NoAudioHandler
import io.livekit.android.audio.NoAudioRecordPrewarmer
import io.livekit.android.audio.NoopCommunicationWorkaround
import io.livekit.android.e2ee.E2EEManager
import io.livekit.android.events.DisconnectReason
import io.livekit.android.events.EventListenable
import io.livekit.android.events.ParticipantEvent
import io.livekit.android.events.RoomEvent
import io.livekit.android.memory.CloseableManager
import io.livekit.android.room.datastream.DataStreams
import io.livekit.android.room.datastream.incoming.IncomingDataStreamManagerImpl
import io.livekit.android.room.datatrack.IncomingDataTrackEvent
import io.livekit.android.room.datatrack.IncomingDataTrackManager
import io.livekit.android.room.framemetadata.FrameMetadataManager
import io.livekit.android.room.framemetadata.FrameTransformerInstaller
import io.livekit.android.room.network.NetworkCallbackManagerImpl
import io.livekit.android.room.participant.LocalParticipant
import io.livekit.android.test.assert.assertIsClassList
import io.livekit.android.test.coroutines.TestCoroutineRule
import io.livekit.android.test.events.EventCollector
import io.livekit.android.test.mock.MockAudioDeviceModule
import io.livekit.android.test.mock.MockAudioProcessingController
import io.livekit.android.test.mock.MockEglBase
import io.livekit.android.test.mock.MockFrameTransformerFactory
import io.livekit.android.test.mock.MockLKObjects
import io.livekit.android.test.mock.MockNetworkCallbackRegistry
import io.livekit.android.test.mock.TestData
import io.livekit.android.test.mock.room.participant.TestRemoteParticipantFactory
import io.livekit.android.test.mock.room.util.MockConnectionWarmer
import io.livekit.android.util.UniffiNativeLibrary
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import livekit.LivekitRtc.JoinResponse
import livekit.org.webrtc.EglBase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mock
import org.mockito.Mockito
import org.mockito.junit.MockitoJUnit
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.stub
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import uniffi.livekit_telemetry.TelemetryReconnectReason

@ExperimentalCoroutinesApi
@RunWith(RobolectricTestRunner::class)
class RoomTest {

    @get:Rule
    var mockitoRule = MockitoJUnit.rule()

    @get:Rule
    var coroutineRule = TestCoroutineRule()

    lateinit var context: Context

    @Mock
    lateinit var rtcEngine: RTCEngine

    @Mock
    lateinit var e2EEManagerFactory: E2EEManager.Factory

    @Mock
    lateinit var regionUrlProviderFactory: RegionUrlProvider.Factory

    @Mock
    lateinit var incomingDataTrackManager: IncomingDataTrackManager

    lateinit var networkCallbackRegistry: MockNetworkCallbackRegistry

    var eglBase: EglBase = MockEglBase()

    val localParticipantFactory = object : LocalParticipant.Factory {
        override fun create(dynacast: Boolean): LocalParticipant {
            return Mockito.mock(LocalParticipant::class.java)
                .apply {
                    // A real participant's sid is empty until the join; the mock's value class getter would be null.
                    doReturn("").whenever(this).sid
                    whenever(this.events).thenReturn(
                        object : EventListenable<ParticipantEvent> {
                            override val events: SharedFlow<ParticipantEvent> = MutableSharedFlow()
                        },
                    )
                }
        }
    }

    val room by lazy { createRoom(NoAudioHandler()) }
    lateinit var dataStreams: DataStreams

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        networkCallbackRegistry = MockNetworkCallbackRegistry()
        dataStreams = DataStreams(
            engine = rtcEngine,
            closeableManager = CloseableManager(),
            nativeLibrary = UniffiNativeLibrary(),
        )
        whenever(incomingDataTrackManager.events).thenReturn(
            object : EventListenable<IncomingDataTrackEvent> {
                override val events: SharedFlow<IncomingDataTrackEvent> = MutableSharedFlow()
            },
        )
        whenever(incomingDataTrackManager.snapshotRemoteTracks()).thenReturn(emptyList())
    }

    private fun createRoom(audioHandler: AudioHandler): Room =
        Room(
            context = context,
            engine = rtcEngine,
            eglBase = eglBase,
            localParticipantFactory = localParticipantFactory,
            defaultsManager = DefaultsManager(),
            defaultDispatcher = coroutineRule.dispatcher,
            ioDispatcher = coroutineRule.dispatcher,
            audioHandler = audioHandler,
            closeableManager = CloseableManager(),
            e2EEManagerFactory = e2EEManagerFactory,
            communicationWorkaround = NoopCommunicationWorkaround(),
            audioProcessingController = MockAudioProcessingController(),
            lkObjects = MockLKObjects.get(),
            networkCallbackManagerFactory = { networkCallback: NetworkCallback ->
                NetworkCallbackManagerImpl(networkCallback, networkCallbackRegistry)
            },
            audioDeviceModule = MockAudioDeviceModule(),
            regionUrlProviderFactory = regionUrlProviderFactory,
            connectionWarmer = MockConnectionWarmer(),
            audioRecordPrewarmer = NoAudioRecordPrewarmer(),
            incomingDataStreamManager = IncomingDataStreamManagerImpl(dataStreams),
            dataStreams = dataStreams,
            incomingDataTrackManager = incomingDataTrackManager,
            rpcClientManager = io.livekit.android.room.rpc.RpcClientManager(
                engine = rtcEngine,
                outgoingDataStreamManager = Mockito.mock(io.livekit.android.room.datastream.outgoing.OutgoingDataStreamManager::class.java),
            ),
            rpcServerManager = io.livekit.android.room.rpc.RpcServerManager(
                engine = rtcEngine,
                outgoingDataStreamManager = Mockito.mock(io.livekit.android.room.datastream.outgoing.OutgoingDataStreamManager::class.java),
            ),
            remoteParticipantFactory = TestRemoteParticipantFactory(
                rtcEngine = rtcEngine,
                ioDispatcher = coroutineRule.dispatcher,
                defaultDispatcher = coroutineRule.dispatcher,
            ),
            frameMetadataManager = FrameMetadataManager(frameTransformerFactory.factory),
            frameTransformerInstaller = FrameTransformerInstaller(frameTransformerFactory.factory),
        )

    private val frameTransformerFactory = MockFrameTransformerFactory()

    suspend fun connect(joinResponse: JoinResponse = TestData.JOIN.join) {
        rtcEngine.stub {
            onBlocking { rtcEngine.join(any(), any(), anyOrNull(), anyOrNull()) }
                .doSuspendableAnswer {
                    room.onJoinResponse(joinResponse)
                    joinResponse
                }
        }
        rtcEngine.stub {
            onBlocking { rtcEngine.client }
                .doReturn(Mockito.mock(SignalClient::class.java))
        }

        room.connect(
            url = TestData.EXAMPLE_URL,
            token = "",
        )
    }

    @Test
    fun focusListenerCanReleaseTheLastRoomDuringDispatch() {
        val handler = AudioSwitchHandler(context)
        lateinit var owner: Room
        var releases = 0
        handler.registerOnAudioFocusChangeListener {
            releases++
            owner.release()
        }
        owner = createRoom(handler)
        assertTrue("the Room registered telemetry", owner.telemetryScope != null)

        val getter = handler.javaClass.getDeclaredMethod("getOnAudioFocusChangeDispatcher").apply { isAccessible = true }
        (getter.invoke(handler) as AudioManager.OnAudioFocusChangeListener).onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
        assertEquals(1, releases)
    }

    @Test
    fun routeListenerCanReleaseTheLastRoomDuringDispatch() {
        val handler = AudioSwitchHandler(context)
        lateinit var owner: Room
        var releases = 0
        handler.registerAudioDeviceChangeListener { _, _ ->
            releases++
            owner.release()
        }
        owner = createRoom(handler)
        assertTrue("the Room registered telemetry", owner.telemetryScope != null)

        val getter = handler.javaClass.getDeclaredMethod("getAudioDeviceChangeDispatcher").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (getter.invoke(handler) as AudioDeviceChangeListener).invoke(emptyList(), null)
        assertEquals(1, releases)
    }

    @Test
    fun connectTest() = runTest {
        connect()
        val roomInfo = TestData.JOIN.join.room

        assertEquals(roomInfo.name, room.name)
        assertEquals(Room.Sid(roomInfo.sid), room.sid)
        assertEquals(roomInfo.metadata, room.metadata)
        assertEquals(roomInfo.activeRecording, room.isRecording)
    }

    @Test
    fun roomUpdate() = runTest {
        connect()
        val update = TestData.ROOM_UPDATE.roomUpdate.room

        val eventCollector = EventCollector(room.events, coroutineRule.scope)
        room.onRoomUpdate(update)
        val events = eventCollector.stopCollecting()

        assertEquals(update.sid, room.sid?.sid)
        assertEquals(update.metadata, room.metadata)
        assertEquals(update.activeRecording, room.isRecording)

        assertIsClassList(
            listOf(
                RoomEvent.RoomMetadataChanged::class.java,
                RoomEvent.RecordingStatusChanged::class.java,
            ),
            events,
        )
    }

    @Test
    fun onConnectionAvailableWillReconnect() = runTest {
        connect()

        val network = Mockito.mock(Network::class.java)

        networkCallbackRegistry.networkCallbacks.forEach { callback ->
            callback.onLost(network)
        }
        networkCallbackRegistry.networkCallbacks.forEach { callback ->
            callback.onAvailable(network)
        }

        Mockito.verify(rtcEngine).reconnect(TelemetryReconnectReason.NETWORK_CHANGED)
    }

    @Test
    fun onServerLeave() = runTest {
        connect()

        val eventCollector = EventCollector(room.events, coroutineRule.scope)
        room.onEngineDisconnected(DisconnectReason.SERVER_SHUTDOWN)
        val events = eventCollector.stopCollecting()

        assertEquals(1, events.size)
        assertEquals(true, events[0] is RoomEvent.Disconnected)
        assertEquals(DisconnectReason.SERVER_SHUTDOWN, (events[0] as RoomEvent.Disconnected).reason)

        // Verify Room state
        assertEquals(Room.State.DISCONNECTED, room.state)
        assertNull(room.sid)
        assertNull(room.metadata)
        assertNull(room.name)
        assertFalse(room.isRecording)
    }

    @Test
    fun onDisconnect() = runTest {
        connect()
        val eventCollector = EventCollector(room.events, coroutineRule.scope)
        room.disconnect()
        val events = eventCollector.stopCollecting()

        assertEquals(1, events.size)
        assertEquals(true, events[0] is RoomEvent.Disconnected)
        assertEquals(DisconnectReason.CLIENT_INITIATED, (events[0] as RoomEvent.Disconnected).reason)

        // Verify Room state
        assertEquals(Room.State.DISCONNECTED, room.state)
        assertNull(room.sid)
        assertNull(room.metadata)
        assertNull(room.name)
        assertFalse(room.isRecording)
    }

    @Test
    fun getSidSuspendsUntilPopulated() = runTest {
        val job = async {
            room.getSid()
        }

        assertFalse(job.isCompleted)
        connect()
        assertFalse(job.isCompleted)
        val update = TestData.ROOM_UPDATE.roomUpdate.room
        room.onRoomUpdate(update)

        advanceUntilIdle()
        assertTrue(job.isCompleted)
        val sid = job.await()

        assertEquals(update.sid, sid.sid)
    }

    @Test
    fun connectFailureResetsStateToDisconnected() = runTest {
        val connectException = RuntimeException("Connection failed")
        rtcEngine.stub {
            onBlocking { rtcEngine.join(any(), any(), anyOrNull(), anyOrNull()) }
                .doSuspendableAnswer {
                    throw connectException
                }
        }
        rtcEngine.stub {
            onBlocking { rtcEngine.client }
                .doReturn(Mockito.mock(SignalClient::class.java))
        }

        val eventCollector = EventCollector(room.events, coroutineRule.scope)

        var caughtException: Throwable? = null
        try {
            room.connect(
                url = TestData.EXAMPLE_URL,
                token = "",
            )
        } catch (e: Throwable) {
            caughtException = e
        }

        val events = eventCollector.stopCollecting()

        // Verify exception was thrown (check message since coroutines may wrap exceptions)
        assertEquals("Connection failed", caughtException?.message)

        // Verify room state is reset to DISCONNECTED
        assertEquals(Room.State.DISCONNECTED, room.state)

        // Verify Disconnected event was posted with JOIN_FAILURE reason
        val disconnectedEvents = events.filterIsInstance<RoomEvent.Disconnected>()
        assertEquals(1, disconnectedEvents.size)
        assertEquals(DisconnectReason.JOIN_FAILURE, disconnectedEvents[0].reason)
    }

    @Test
    fun connectRetryAfterFailureSucceeds() = runTest {
        val connectException = RuntimeException("Connection failed")
        var shouldFail = true

        rtcEngine.stub {
            onBlocking { rtcEngine.join(any(), any(), anyOrNull(), anyOrNull()) }
                .doSuspendableAnswer {
                    if (shouldFail) {
                        throw connectException
                    }
                    room.onJoinResponse(TestData.JOIN.join)
                    TestData.JOIN.join
                }
        }
        rtcEngine.stub {
            onBlocking { rtcEngine.client }
                .doReturn(Mockito.mock(SignalClient::class.java))
        }

        // First connect attempt fails
        try {
            room.connect(
                url = TestData.EXAMPLE_URL,
                token = "",
            )
        } catch (e: Throwable) {
            // Expected
        }

        // Verify room is in DISCONNECTED state after failure
        assertEquals(Room.State.DISCONNECTED, room.state)

        // Second connect attempt should succeed
        shouldFail = false
        room.connect(
            url = TestData.EXAMPLE_URL,
            token = "",
        )

        // Verify room connected successfully
        val roomInfo = TestData.JOIN.join.room
        assertEquals(roomInfo.name, room.name)
        assertEquals(Room.Sid(roomInfo.sid), room.sid)
    }
}

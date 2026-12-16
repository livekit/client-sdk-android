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

package io.livekit.android.telemetry

import android.media.AudioManager
import com.twilio.audioswitch.AudioDeviceChangeListener
import io.livekit.android.audio.AudioSwitchHandler
import io.livekit.android.audio.NoAudioRecordPrewarmer
import io.livekit.android.events.DisconnectReason
import io.livekit.android.events.RoomEvent
import io.livekit.android.room.DefaultsManager
import io.livekit.android.room.Room
import io.livekit.android.room.network.ReconnectContext
import io.livekit.android.room.network.ReconnectPolicy
import io.livekit.android.room.track.LocalAudioTrack
import io.livekit.android.room.track.LocalVideoTrack
import io.livekit.android.room.track.LocalVideoTrackOptions
import io.livekit.android.room.track.RemoteTrackPublication
import io.livekit.android.room.track.TrackException
import io.livekit.android.room.track.VideoCaptureParameter
import io.livekit.android.test.MockE2ETest
import io.livekit.android.test.events.EventCollector
import io.livekit.android.test.mock.MockAudioStreamTrack
import io.livekit.android.test.mock.MockEglBase
import io.livekit.android.test.mock.MockPeerConnection
import io.livekit.android.test.mock.MockRTCThreadToken
import io.livekit.android.test.mock.MockRtpReceiver
import io.livekit.android.test.mock.MockVideoCapturer
import io.livekit.android.test.mock.MockVideoStreamTrack
import io.livekit.android.test.mock.TestData
import io.livekit.android.test.mock.dagger.DaggerTestLiveKitComponent
import io.livekit.android.test.mock.dagger.TestCoroutinesModule
import io.livekit.android.test.mock.room.track.TestRemoteAudioTrackFactory
import io.livekit.android.test.mock.room.track.createMockLocalAudioTrack
import io.livekit.android.util.LKLog
import io.livekit.android.util.LoggingLevel
import io.livekit.android.util.flow
import io.livekit.ffi.TelemetryScope
import io.livekit.ffi.TelemetrySpan
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import livekit.LivekitModels
import livekit.LivekitRtc
import livekit.org.webrtc.PeerConnection
import livekit.org.webrtc.RTCStats
import livekit.org.webrtc.RTCStatsCollectorCallback
import livekit.org.webrtc.RTCStatsReport
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atLeastOnce
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.mockito.stubbing.Answer
import org.robolectric.RobolectricTestRunner
import uniffi.livekit_telemetry.AttributeValue
import uniffi.livekit_telemetry.DeviceEvent
import uniffi.livekit_telemetry.ExportException
import uniffi.livekit_telemetry.ExportRequest
import uniffi.livekit_telemetry.InternalException
import uniffi.livekit_telemetry.SpanName
import uniffi.livekit_telemetry.SpanTrack
import java.math.BigInteger
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.time.Duration
import uniffi.livekit_telemetry.DisconnectReason as FfiDisconnectReason

/** The platform paths the end-to-end test cannot see: tokens, redirects, poll pacing, the opt-out's cache, shared audio listeners. */
@ExperimentalCoroutinesApi
@RunWith(RobolectricTestRunner::class)
class TelemetryPlatformTest : MockE2ETest() {

    @Test
    fun everyTokenReachesTheScope() = runTest {
        val scope = mock<TelemetryScope>()
        component.rtcEngine().telemetryScope = scope

        connect()
        simulateMessageFromServer(TestData.REFRESH_TOKEN)

        inOrder(scope) {
            verify(scope).setServer(TestData.EXAMPLE_URL, "token")
            verify(scope).setServer(TestData.EXAMPLE_URL, TestData.REFRESH_TOKEN.refreshToken)
        }
    }

    @Test
    fun wakesFasterThanTheIntervalNeverStarveThePolls() = runTest {
        val wake = Channel<Unit>(Channel.CONFLATED)
        var polls = 0
        val poller = launch { pollStats(interval = { 1000 }, wake = wake, now = { testScheduler.currentTime }) { polls++ } }
        repeat(50) { // a track event every 100 ms, for 5 s
            wake.trySend(Unit)
            delay(100)
        }
        poller.cancel()
        assertTrue("one poll per second whatever wakes it: $polls", polls >= 4)
    }

    @Test
    fun aRoomWaitingToInstallRechecksOptOut() {
        val installed = Telemetry.installed
        val disabled = Telemetry.disabled
        val factory = DaggerTestLiveKitComponent.factory().create(context, TestCoroutinesModule(coroutineRule.dispatcher)).roomFactory()
        val creating = FutureTask { factory.create(context) }
        val worker = Thread(creating)
        try {
            synchronized(Telemetry) {
                Telemetry.installed = null
                Telemetry.disabled = false
                worker.start()
                awaitCondition(5000, "Room waiting to install") {
                    worker.state == Thread.State.BLOCKED && worker.stackTrace.any { it.className == Telemetry::class.java.name && it.methodName == "scope" }
                }
                Telemetry.disabled = true // disableTelemetry's lock-protected flag, before background cleanup
            }
            val created = creating.get(5, TimeUnit.SECONDS)
            try {
                assertEquals(null, created.telemetryScope)
                assertEquals("no configure ran on the Room thread", null, Telemetry.installed)
            } finally {
                created.release()
            }
        } finally {
            worker.join(5000)
            Telemetry.disabled = disabled
            Telemetry.installed = installed
        }
    }

    @Test
    fun aConnectedRoomCollectsNothingAfterTheOptOut() = runTest {
        val wasDisabled = Telemetry.disabled
        Telemetry.disabled = false // an earlier test in this JVM may have opted out
        connect()
        val scope = mock<TelemetryScope>()
        doAnswer { 50L }.whenever(scope).statsPollIntervalMs()
        val subscriber = getSubscriberPeerConnection()
        subscriber.statsReport = RTCStatsReport(0, mapOf("IN" to RTCStats(0, "inbound-rtp", "IN", mapOf("bytesReceived" to 1L))))
        val connection = CoroutineScope(SupervisorJob())
        RTCTelemetry(room, scope).start(connection)
        try {
            repeat(100) { if (subscriber.statsRequests == 0) Thread.sleep(50) }
            assertTrue("the Room's stats are collected while telemetry is on", subscriber.statsRequests > 0)

            Telemetry.disabled = true // what disableTelemetry() sets before it returns
            Thread.sleep(200) // a poll already running finishes
            val collected = subscriber.statsRequests
            clearInvocations(scope)
            Thread.sleep(500) // ten poll intervals
            simulateMessageFromServer(TestData.PARTICIPANT_JOIN) // remote tracks after the opt-out

            assertEquals("no getStats() after the opt-out", collected, subscriber.statsRequests)
            verifyNoInteractions(scope)
        } finally {
            Telemetry.disabled = wasDisabled
            connection.cancel()
        }
    }

    @Test
    fun anOptOutDuringAPollStartsNoFurtherRequestAndSubmitsNothing() = runTest {
        val wasDisabled = Telemetry.disabled
        Telemetry.disabled = false // an earlier test in this JVM may have opted out
        // fastPublish: the publisher exists from the join, so a poll asks it first, then the subscriber.
        connect(TestData.JOIN.toBuilder().apply { join = join.toBuilder().setFastPublish(true).build() }.build())
        val scope = mock<TelemetryScope>()
        val publisher = getPublisherPeerConnection()
        val subscriber = getSubscriberPeerConnection()
        val report = RTCStatsReport(0, mapOf("IN" to RTCStats(0, "inbound-rtp", "IN", mapOf("bytesReceived" to 1L))))
        val rtc = RTCTelemetry(room, scope) // not started: the test runs one poll itself

        /** One poll, paused in [pc]'s answer while the opt-out happens, then run to its end. */
        fun pollOptingOutDuring(pc: MockPeerConnection) = runBlocking(Dispatchers.Default) {
            val held = CompletableDeferred<RTCStatsCollectorCallback>()
            pc.statsAnswer = { held.complete(it) }
            val poll = launch { rtc.recordPeerStats() }
            val answer = withTimeout(5_000) { held.await() }
            synchronized(Telemetry) { Telemetry.disabled = true } // disableTelemetry()'s platform half; the core's opt-out would last the JVM
            answer.onStatsDelivered(report)
            poll.join()
        }

        try {
            // Paused before the subscriber's request is initiated: it never is.
            pollOptingOutDuring(publisher)
            assertEquals("no getStats() begins after the opt-out", 0, subscriber.statsRequests)

            // Paused before the submit (both answers in hand): nothing reaches the core.
            Telemetry.disabled = false
            publisher.statsAnswer = { it.onStatsDelivered(report) }
            pollOptingOutDuring(subscriber)
            verify(scope, never()).recordPeerStats(any(), any(), anyOrNull())
        } finally {
            Telemetry.disabled = wasDisabled
        }
    }

    @Test
    fun aThrowingCoreNeverFailsLoggingDisconnectOrPublishCleanup() = runTest {
        val panic = Answer<Any> { throw InternalException("core panic") }
        val span = mock<TelemetrySpan>(defaultAnswer = panic)
        val scope = mock<TelemetryScope>(defaultAnswer = panic)
        doReturn(span).whenever(scope).start(any(), anyOrNull())
        val installed = Telemetry.installed
        val wasDisabled = Telemetry.disabled
        Telemetry.installed = true // so logs and device events reach the (throwing) core,
        Telemetry.disabled = false // whatever an earlier test in this JVM did
        // The app's logger throws on the very diagnostic that reports the core's failure.
        val appLogger = LKLog.logger
        val appLevel = LKLog.loggingLevel
        LKLog.loggingLevel = LoggingLevel.WARN
        var loggerThrew = 0
        LKLog.logger = object : LKLog.Logger {
            override fun log(priority: LoggingLevel, t: Throwable?, message: String) {
                if (t is InternalException) {
                    loggerThrew++
                    throw IllegalStateException("app logger failed")
                }
                appLogger?.log(priority, t, message)
            }
        }
        try {
            room.telemetryScope = scope
            component.rtcEngine().telemetryScope = scope
            room.localParticipant.telemetryScope = scope
            connect(TestData.JOIN.toBuilder().apply { join = join.toBuilder().setFastPublish(true).build() }.build())

            // An SDK warning from a Room handler (outside the telemetry package, which capture skips),
            // filed under the Room's throwing scope; and a device event.
            simulateMessageFromServer(
                LivekitRtc.SignalResponse.newBuilder()
                    .setTrackUnpublished(LivekitRtc.TrackUnpublishedResponse.newBuilder().setTrackSid("TR_unknown"))
                    .build(),
            )
            verify(scope, atLeastOnce()).log(any())
            Telemetry.deviceEvent(DeviceEvent.AudioInterruption(began = true))

            // A publish the server never answers, cancelled: the video transceiver is still rolled back.
            wsFactory.unregisterSignalRequestHandler(wsFactory.defaultSignalRequestHandler)
            val publish = launch(StandardTestDispatcher(testScheduler)) { room.localParticipant.publishVideoTrack(createVideoTrack()) }
            runCurrent()
            publish.cancelAndJoin()
            val transceiver = getPublisherPeerConnection().transceivers.single()
            verify(transceiver).stopInternal()

            // Disconnect: the engine still closes, and the Room says it disconnected.
            val subscriber = getSubscriberPeerConnection()
            val events = EventCollector(room.events, coroutineRule.scope)
            room.disconnect()
            assertEquals(PeerConnection.IceConnectionState.CLOSED, subscriber.iceConnectionState())
            assertTrue(events.stopCollecting().any { it is RoomEvent.Disconnected })
            assertTrue("the app's logger threw on the failure diagnostic", loggerThrew > 0)
        } finally {
            Telemetry.installed = installed
            Telemetry.disabled = wasDisabled
            LKLog.logger = appLogger
            LKLog.loggingLevel = appLevel
        }
    }

    private fun createVideoTrack() = LocalVideoTrack(
        capturer = MockVideoCapturer(),
        source = mock(),
        name = "",
        options = LocalVideoTrackOptions(isScreencast = false, deviceId = null, position = null, captureParams = VideoCaptureParameter(1280, 720, 30)),
        rtcTrack = MockVideoStreamTrack(),
        peerConnectionFactory = component.peerConnectionFactory(),
        context = context,
        eglBase = MockEglBase(),
        defaultsManager = DefaultsManager(),
        trackFactory = mock(),
        rtcThreadToken = MockRTCThreadToken(),
    )

    @Test
    fun aSharedAudioHandlerHasOneListenerPairUntilItsLastRoomLeaves() {
        // An app-supplied handler is shared by every Room; route and focus are process events.
        val handler = mock<AudioSwitchHandler>()
        val first = handler.observeForTelemetry()
        val second = handler.observeForTelemetry()
        val route = argumentCaptor<AudioDeviceChangeListener>()
        val focus = argumentCaptor<AudioManager.OnAudioFocusChangeListener>()
        verify(handler, times(1)).registerAudioDeviceChangeListener(route.capture())
        verify(handler, times(1)).registerOnAudioFocusChangeListener(focus.capture())

        first()
        first() // a release is idempotent
        verify(handler, never()).unregisterAudioDeviceChangeListener(any())
        second()
        verify(handler).unregisterAudioDeviceChangeListener(route.firstValue)
        verify(handler).unregisterOnAudioFocusChangeListener(focus.firstValue)

        val third = handler.observeForTelemetry() // a later Room registers afresh
        verify(handler, times(2)).registerAudioDeviceChangeListener(any())
        third()
        verify(handler, times(2)).unregisterAudioDeviceChangeListener(any())
    }

    @Test
    fun aRoomCreatedFromAnAudioCallbackNeverDeadlocksTheLastRelease() {
        // Model contention while registering and unregistering a shared handler.
        val listenerLock = Object()
        val unregistering = CountDownLatch(1)
        val handler = mock<AudioSwitchHandler>()
        doAnswer { synchronized(listenerLock) {} }.whenever(handler).registerAudioDeviceChangeListener(any())
        doAnswer {
            unregistering.countDown()
            synchronized(listenerLock) {}
        }.whenever(handler).unregisterAudioDeviceChangeListener(any())
        val last = handler.observeForTelemetry()
        var created: (() -> Unit)? = null

        val dispatch = thread {
            synchronized(listenerLock) {
                unregistering.await(5, TimeUnit.SECONDS)
                created = handler.observeForTelemetry() // a Room created from the route callback
            }
        }
        val release = thread { last() }
        dispatch.join(5_000)
        release.join(5_000)

        assertFalse("no deadlock", dispatch.isAlive || release.isAlive)
        // The release unregistered, then re-registered for the Room the callback created.
        verify(handler, times(2)).registerAudioDeviceChangeListener(any())
        created!!()
        verify(handler, times(2)).unregisterAudioDeviceChangeListener(any())
    }

    @Test
    fun aPublishCancelledBeforeItStartsLeavesNoOpenSpan() = runTest {
        val span = mock<TelemetrySpan>()
        val scope = mock<TelemetryScope>()
        doReturn(span).whenever(scope).start(any(), anyOrNull())
        room.localParticipant.telemetryScope = scope
        launch {
            coroutineContext.job.cancel() // wins before withContext runs the publish
            room.localParticipant.publishAudioTrack(createMockLocalAudioTrack())
        }.join()
        verify(scope).start(SpanName.Publish, null)
        verify(span).cancel()
    }

    @Test
    fun aConnectAttemptOpensItsSpanBeforeItHandsOverTheServer() = runTest {
        val scope = mock<TelemetryScope>()
        room.telemetryScope = scope // the engine has none: only Room.connect can call it
        connect()
        // An open `lk.connect` holds cached uploads: a server handed over first would let them leave mid-connect.
        inOrder(scope) {
            verify(scope).start(eq(SpanName.Connect), anyOrNull())
            verify(scope).setServer(TestData.EXAMPLE_URL, "token")
        }
    }

    @Test
    fun aConnectCancelledInItsHandshakeCancelsItsAttemptOnce() = runTest {
        val span = mock<TelemetrySpan>()
        val scope = mock<TelemetryScope>()
        doReturn(span).whenever(scope).start(any(), anyOrNull())
        room.telemetryScope = scope
        val caller = launch { room.connect(TestData.EXAMPLE_URL, "token") }
        room::state.flow.first { it == Room.State.CONNECTING }
        testScheduler.runCurrent() // the websocket is opening, never answered
        verify(span, never()).cancel()

        caller.cancelAndJoin()
        testScheduler.runCurrent()
        verify(span).cancel()
        verify(span, never()).fail(any())
        assertEquals("main's state after a cancelled connect", Room.State.CONNECTING, room.state)

        // The app's own disconnect ends the session, not the attempt's span a second time.
        room.disconnect()
        assertEquals(Room.State.DISCONNECTED, room.state)
        verify(span).cancel()
    }

    @Test
    fun aConnectCancelledBeforeItsAttemptRunsEndsThatAttempt() = runTest {
        val span = mock<TelemetrySpan>()
        val scope = mock<TelemetryScope>()
        doReturn(span).whenever(scope).start(any(), anyOrNull())
        room.telemetryScope = scope
        // Runs up to its join(): the attempt is launched, not yet dispatched.
        val caller = launch(start = CoroutineStart.UNDISPATCHED) { room.connect(TestData.EXAMPLE_URL, "token") }
        verify(scope).start(eq(SpanName.Connect), anyOrNull())
        caller.cancel()
        testScheduler.runCurrent()
        verify(span).cancel()
        verify(span, never()).fail(any())
        assertEquals("main's state after a cancelled connect", Room.State.CONNECTING, room.state)

        room.disconnect()
        assertEquals(Room.State.DISCONNECTED, room.state)
        verify(span).cancel()
    }

    @Test
    fun aRetiredTracksStatsNeverMapToANewerSubscribe() = runTest {
        connect()
        simulateMessageFromServer(TestData.PARTICIPANT_JOIN)
        val scope = mock<TelemetryScope>()
        val rtc = RTCTelemetry(room, scope) // not started: the test runs each poll itself
        component.rtcEngine().client.rtcTelemetry = rtc
        val publication = room.remoteParticipants.values.single().trackPublications.values.first() as RemoteTrackPublication
        fun remoteTrack(id: String) = TestRemoteAudioTrackFactory.create(id, MockAudioStreamTrack(id = id), MockRtpReceiver.create())
        publication.track = remoteTrack("old")
        val subscriber = getSubscriberPeerConnection()
        subscriber.statsReport = RTCStatsReport(0, mapOf("IN" to RTCStats(0, "inbound-rtp", "IN", mapOf("trackIdentifier" to "old", "bytesReceived" to 1L))))
        val wasDisabled = Telemetry.disabled
        Telemetry.disabled = false
        try {
            runBlocking(Dispatchers.Default) {
                rtc.recordPeerStats() // the control: the attached track maps to its publication

                // In flight: the poll took its track list, then the app unsubscribes and resubscribes.
                val held = CompletableDeferred<RTCStatsCollectorCallback>()
                subscriber.statsAnswer = { held.complete(it) }
                val poll = launch { rtc.recordPeerStats() }
                val answer = withTimeout(5_000) { held.await() }
                publication.setSubscribed(false)
                publication.setSubscribed(true)
                answer.onStatsDelivered(subscriber.statsReport)
                poll.join()
                subscriber.statsAnswer = { it.onStatsDelivered(subscriber.statsReport) }

                rtc.recordPeerStats() // the retired track is still attached: it maps to nothing

                publication.track = remoteTrack("new") // the replacement's own media maps
                subscriber.statsReport = RTCStatsReport(0, mapOf("IN" to RTCStats(0, "inbound-rtp", "IN", mapOf("trackIdentifier" to "new", "bytesReceived" to 1L))))
                rtc.recordPeerStats()
            }
        } finally {
            Telemetry.disabled = wasDisabled
        }
        val tracks = argumentCaptor<Map<String, String>>()
        verify(scope, times(4)).recordPeerStats(any(), tracks.capture(), anyOrNull())
        assertEquals(
            listOf(mapOf("old" to publication.sid), emptyMap(), emptyMap(), mapOf("new" to publication.sid)),
            tracks.allValues.map { map -> map.filterValues { it == publication.sid } },
        )
    }

    @Test
    fun aPublishFilesItsWarningsUnderItsOwnSpanAndSkipsAnEndedParent() = runTest {
        val ended = mock<TelemetrySpan>()
        doReturn(true).whenever(ended).isEnded()
        val span = mock<TelemetrySpan>()
        val scope = mock<TelemetryScope>()
        doReturn(span).whenever(scope).start(any(), anyOrNull())
        val installed = Telemetry.installed
        val wasDisabled = Telemetry.disabled
        Telemetry.installed = true
        Telemetry.disabled = false
        room.localParticipant.telemetryScope = scope
        try {
            // Not connected, so the publish fails its permission check with a warning.
            withContext(Telemetry.currentSpan.asContextElement(ended)) {
                runCatching { room.localParticipant.publishAudioTrack(createMockLocalAudioTrack()) }
            }
            verify(scope).start(SpanName.Publish, null)
            verify(span, atLeastOnce()).context() // the warning asked lk.publish for its span id
        } finally {
            Telemetry.installed = installed
            Telemetry.disabled = wasDisabled
        }
    }

    @Test
    fun aReconnectThatGivesUpEndsTheSessionAsReconnectFailed() = runTest {
        val scope = mock<TelemetryScope>()
        room.telemetryScope = scope
        connect()
        component.rtcEngine().reconnectPolicy = object : ReconnectPolicy {
            override fun getNextRetryDelay(context: ReconnectContext): Duration? = null
        }
        disconnectPeerConnection()
        testScheduler.advanceUntilIdle()
        verify(scope).disconnected(FfiDisconnectReason.RECONNECT_FAILED)
    }

    @Test
    fun aServerLeaveKeepsItsProtocolReason() = runTest {
        val scope = mock<TelemetryScope>()
        room.telemetryScope = scope
        connect()
        simulateMessageFromServer(
            LivekitRtc.SignalResponse.newBuilder()
                .setLeave(LivekitRtc.LeaveRequest.newBuilder().setReason(LivekitModels.DisconnectReason.AGENT_ERROR))
                .build(),
        )
        verify(scope).disconnected(FfiDisconnectReason.AGENT_ERROR) // the SDK's own enum has no agent_error
    }

    @Test
    fun anUnknownServerLeaveStillDisconnectsTheRoom() = runTest {
        val scope = mock<TelemetryScope>()
        room.telemetryScope = scope
        connect()
        val events = EventCollector(room.events, coroutineRule.scope)
        simulateMessageFromServer(
            LivekitRtc.SignalResponse.newBuilder()
                .setLeave(LivekitRtc.LeaveRequest.newBuilder().setReasonValue(12345))
                .build(),
        )

        assertEquals(Room.State.DISCONNECTED, room.state)
        assertEquals(DisconnectReason.UNKNOWN_REASON, events.stopCollecting().filterIsInstance<RoomEvent.Disconnected>().single().reason)
        verify(scope).disconnected(FfiDisconnectReason.UNKNOWN)
    }

    @Test
    fun statsOmitIntegersOutsideTheCoresSignedRange() {
        val max = BigInteger.valueOf(Long.MAX_VALUE)
        val members = mapOf("max" to max, "overflow" to max + BigInteger.ONE, "unsignedMax" to BigInteger("18446744073709551615"))
        val report = RTCStatsReport(0, mapOf("IN" to RTCStats(0, "inbound-rtp", "IN", members)))
        assertEquals(mapOf("max" to AttributeValue.Int(Long.MAX_VALUE)), report.telemetryStats.single().members)
    }

    @Test
    fun lateManualReportsRespectTheCurrentSubscription() = runTest {
        connect()
        simulateMessageFromServer(TestData.PARTICIPANT_JOIN)
        val participant = room.remoteParticipants.values.single()
        val publication = participant.trackPublications.values.first() as RemoteTrackPublication
        val scope = mock<TelemetryScope>()
        val rtc = RTCTelemetry(room, scope)
        component.rtcEngine().client.rtcTelemetry = rtc

        // Hold the report monitor so the older public call has set its preference and signaled.
        // The newer public call can then report first by reentering the monitor on this thread.
        val transitions = RTCTelemetry::class.java.getDeclaredField("transitions").apply { isAccessible = true }.get(rtc)
        fun reportInReverse(older: Boolean) {
            val caller = thread(start = false) { publication.setSubscribed(older) }
            try {
                synchronized(transitions) {
                    caller.start()
                    awaitCondition(message = "older preference waiting to report") {
                        caller.state == Thread.State.BLOCKED && caller.stackTrace.any { it.className == RTCTelemetry::class.java.name }
                    }
                    publication.setSubscribed(!older)
                }
            } finally {
                caller.join(5000)
            }
            assertFalse("older public call returned", caller.isAlive)
        }

        reportInReverse(older = false)
        verify(scope, never()).trackEnded(any())
        reportInReverse(older = true)
        verify(scope).subscribeStarted(any())
        verify(scope).trackEnded(publication.sid)
    }

    @Test
    fun aJoinAndManualUnsubscribeReportInOrder() = runTest {
        connect()
        simulateMessageFromServer(TestData.PARTICIPANT_JOIN)
        val participant = room.remoteParticipants.values.single()
        val publication = participant.trackPublications.values.first() as RemoteTrackPublication
        val scope = mock<TelemetryScope>()
        val rtc = RTCTelemetry(room, scope)
        component.rtcEngine().client.rtcTelemetry = rtc
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val reports = CopyOnWriteArrayList<String>()
        doAnswer {
            if (it.getArgument<SpanTrack>(0).sid == publication.sid) {
                entered.countDown()
                check(resume.await(5, TimeUnit.SECONDS))
                reports.add("start")
            }
            Unit
        }.whenever(scope).subscribeStarted(any())
        doAnswer {
            reports.add("end")
            Unit
        }.whenever(scope).trackEnded(publication.sid)

        val join = thread { rtc.onEvent(RoomEvent.Connected(room)) }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val unsubscribe = thread { publication.setSubscribed(false) }
            try {
                awaitCondition(5000, "unsubscribe reaches the transition") { unsubscribe.state == Thread.State.BLOCKED || !unsubscribe.isAlive }
            } finally {
                resume.countDown()
                unsubscribe.join(5000)
            }
        } finally {
            resume.countDown()
            join.join(5000)
        }
        assertEquals(listOf("start", "end"), reports)
    }

    @Test
    fun aManualSubscribeWakesThePollerAtOnce() = runTest {
        connect()
        simulateMessageFromServer(TestData.PARTICIPANT_JOIN)
        val scope = mock<TelemetryScope>()
        var interval = 60_000L
        doAnswer { interval }.whenever(scope).statsPollIntervalMs()
        val subscriber = getSubscriberPeerConnection()
        subscriber.statsReport = RTCStatsReport(0, mapOf("IN" to RTCStats(0, "inbound-rtp", "IN", mapOf("bytesReceived" to 1L))))
        val rtc = RTCTelemetry(room, scope)
        component.rtcEngine().client.rtcTelemetry = rtc
        val wasDisabled = Telemetry.disabled
        Telemetry.disabled = false
        val connection = CoroutineScope(SupervisorJob())
        rtc.start(connection)
        try {
            Thread.sleep(300)
            assertEquals("idle: the next poll is a minute away", 0, subscriber.statsRequests)

            interval = 50 // what the core answers once a subscribe awaits first media
            val publication = room.remoteParticipants.values.single().trackPublications.values.first() as RemoteTrackPublication
            publication.setSubscribed(true)
            repeat(40) { if (subscriber.statsRequests == 0) Thread.sleep(50) }

            verify(scope).subscribeStarted(any())
            assertTrue("polled right after the manual subscribe", subscriber.statsRequests > 0)
        } finally {
            Telemetry.disabled = wasDisabled
            connection.cancel()
        }
    }

    @Test
    fun aLateDetachNeverEndsANewerSubscribe() = runTest {
        connect()
        simulateMessageFromServer(TestData.PARTICIPANT_JOIN)
        val scope = mock<TelemetryScope>()
        val rtc = RTCTelemetry(room, scope)
        component.rtcEngine().client.rtcTelemetry = rtc
        val participant = room.remoteParticipants.values.single()
        val publication = participant.trackPublications.values.first() as RemoteTrackPublication
        fun remoteTrack(id: String) = TestRemoteAudioTrackFactory.create(id, MockAudioStreamTrack(id = id), MockRtpReceiver.create())
        val oldTrack = remoteTrack("old")
        publication.track = oldTrack

        publication.setSubscribed(false) // ends at once: a reused single peer connection transceiver may never detach
        verify(scope, times(1)).trackEnded(publication.sid)
        publication.setSubscribed(true)
        verify(scope).subscribeStarted(any())

        // The old track's detach arrives after the resubscribe, and a late subscribed event with it.
        val newTrack = remoteTrack("new")
        publication.track = newTrack
        rtc.onEvent(RoomEvent.TrackUnsubscribed(room, oldTrack, publication, participant))
        rtc.onEvent(RoomEvent.TrackSubscribed(room, oldTrack, publication, participant))
        verify(scope, times(1)).trackEnded(publication.sid)
        verify(scope, never()).subscribed(any())

        // The current track's subscription, then its genuine removal: ended exactly once more.
        rtc.onEvent(RoomEvent.TrackSubscribed(room, newTrack, publication, participant))
        verify(scope).subscribed(any())
        rtc.onEvent(RoomEvent.TrackUnsubscribed(room, newTrack, publication, participant))
        verify(scope, times(2)).trackEnded(publication.sid)
    }

    @Test
    fun aQueuedFailureOrUnpublishNeverEndsANewerSubscribe() = runTest {
        connect()
        simulateMessageFromServer(TestData.PARTICIPANT_JOIN)
        val scope = mock<TelemetryScope>()
        val rtc = RTCTelemetry(room, scope)
        component.rtcEngine().client.rtcTelemetry = rtc
        val wasDisabled = Telemetry.disabled
        Telemetry.disabled = false
        try {
            val participant = room.remoteParticipants.values.single()
            val publication = participant.trackPublications.values.first() as RemoteTrackPublication
            val sid = publication.sid

            // A's failure arrives; its event is delivered only after the app resubscribed (B).
            room.onSubscriptionError(LivekitRtc.SubscriptionResponse.newBuilder().setTrackSid(sid).setErr(LivekitModels.SubscriptionError.SE_CODEC_UNSUPPORTED).build())
            publication.setSubscribed(false)
            publication.setSubscribed(true)
            rtc.onEvent(RoomEvent.TrackSubscriptionFailed(room, sid, TrackException.MediaException("Codec not supported"), participant))
            inOrder(scope) {
                verify(scope).subscribeFailed(sid, "MediaException")
                verify(scope).trackEnded(sid)
                verify(scope).subscribeStarted(any())
            }
            verify(scope, times(1)).subscribeFailed(any(), any())

            // The unpublish ends the track as it arrives; its late event ends nothing more.
            participant.unpublishTrack(sid, sendUnpublish = true)
            verify(scope, times(2)).trackEnded(sid)
            rtc.onEvent(RoomEvent.TrackUnpublished(room, publication, participant))
            verify(scope, times(2)).trackEnded(sid)
        } finally {
            Telemetry.disabled = wasDisabled
        }
    }

    @Test
    fun aLatePublishedEventOpensASubscribeOnlyForItsLivePublication() = runTest {
        connect()
        simulateMessageFromServer(TestData.PARTICIPANT_JOIN)
        val scope = mock<TelemetryScope>()
        val rtc = RTCTelemetry(room, scope)
        val wasDisabled = Telemetry.disabled
        Telemetry.disabled = false
        try {
            val participant = room.remoteParticipants.values.single()
            val removed = participant.trackPublications.values.first() as RemoteTrackPublication
            val sid = removed.sid

            // Unpublished before its event is delivered: no subscribe intent left to open.
            participant.unpublishTrack(sid, sendUnpublish = true)
            rtc.onEvent(RoomEvent.TrackPublished(room, removed, participant))
            verify(scope, never()).subscribeStarted(any())

            // Published again under the same SID: the stale event opens nothing, the new publication's does.
            participant.updateFromInfo(TestData.PARTICIPANT_JOIN.update.participantsList.single())
            val replacement = participant.trackPublications[sid] as RemoteTrackPublication
            assertNotSame(removed, replacement)
            rtc.onEvent(RoomEvent.TrackPublished(room, removed, participant))
            verify(scope, never()).subscribeStarted(any())
            rtc.onEvent(RoomEvent.TrackPublished(room, replacement, participant))
            verify(scope, times(1)).subscribeStarted(any())
        } finally {
            Telemetry.disabled = wasDisabled
        }
    }

    @Test
    fun eachMicrophoneCaptureAttemptReportsItsFirstFailureOnce() = runTest {
        connect()
        val capture = room.localParticipant.microphoneCapture
        val track = room.localParticipant.createAudioTrack()
        LocalAudioTrack::class.java.getDeclaredField("audioRecordPrewarmer").apply { isAccessible = true }
            .set(track, NoAudioRecordPrewarmer().reportingTo(capture))

        // A prewarm and the publish that sends it are one attempt: the module's repeated callbacks, one report.
        track.prewarm()
        assertTrue(room.localParticipant.publishAudioTrack(track))
        assertEquals(listOf(true, false), List(2) { capture.failed() })
        assertFalse("a late callback of that attempt", capture.failed())

        // Released, the next start is a new attempt; the module stopping recording ends one too.
        track.stopPrewarm()
        track.prewarm()
        assertTrue(capture.failed())
        capture.stopped()
        capture.starting()
        assertTrue(capture.failed())

        // Another Room's module, starting while this one's attempt is open: each reports its own.
        val other = DaggerTestLiveKitComponent.factory().create(context, TestCoroutinesModule(coroutineRule.dispatcher))
            .roomFactory().create(context).localParticipant.microphoneCapture
        assertNotSame(capture, other)
        capture.starting()
        other.starting()
        assertTrue(capture.failed())
        assertTrue(other.failed())
        assertFalse(capture.failed())
        assertFalse(other.failed())
    }

    @Test
    fun aFailingPollIntervalKeepsThePollerAlive() = runTest {
        connect()
        simulateMessageFromServer(TestData.PARTICIPANT_JOIN)
        val scope = mock<TelemetryScope>()
        var fail = true
        doAnswer { if (fail) throw InternalException("interval") else 50uL }.whenever(scope).statsPollIntervalMs()
        val subscriber = getSubscriberPeerConnection()
        subscriber.statsReport = RTCStatsReport(0, mapOf("IN" to RTCStats(0, "inbound-rtp", "IN", mapOf("bytesReceived" to 1L))))
        val rtc = RTCTelemetry(room, scope)
        val wasDisabled = Telemetry.disabled
        Telemetry.disabled = false
        val connection = CoroutineScope(SupervisorJob())
        rtc.start(connection)
        try {
            Thread.sleep(300) // the failed read: the idle fallback, 30 s away
            assertEquals(0, subscriber.statsRequests)
            fail = false
            val publication = room.remoteParticipants.values.single().trackPublications.values.first() as RemoteTrackPublication
            rtc.subscribeIntent(publication, room.remoteParticipants.values.single()) // a wake re-reads the interval
            repeat(40) { if (subscriber.statsRequests == 0) Thread.sleep(50) }
            assertTrue("the poller survived the failed read", subscriber.statsRequests > 0)
        } finally {
            Telemetry.disabled = wasDisabled
            connection.cancel()
        }
    }

    @Test
    fun transportPassesAnswersThroughAndFollowsNoRedirect() = runTest {
        val server = MockWebServer()
        server.start()
        val transport = OkHttpTelemetryTransport()
        val request = ExportRequest(server.url("/v1/logs").toString(), mapOf("Authorization" to "Bearer token"), byteArrayOf(1, 2, 3))

        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "7").setBody("quota"))
        val throttled = transport.send(request)
        assertEquals(429, throttled.status.toInt())
        assertEquals("7", throttled.headers["Retry-After"])
        assertArrayEquals("quota".toByteArray(), throttled.body)
        assertEquals("Bearer token", server.takeRequest().getHeader("Authorization"))

        server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", server.url("/elsewhere")))
        assertEquals("a redirect is the answer, never followed", 307, transport.send(request).status.toInt())
        assertEquals("the redirect target is never requested", 2, server.requestCount)

        // A longer answer comes back one byte over the core's limit, which the core reads as an overflow.
        server.enqueue(MockResponse().setBody(okio.Buffer().write(ByteArray(200_000))))
        assertEquals(OkHttpTelemetryTransport.MAX_RESPONSE_BYTES + 1, transport.send(request).body.size.toLong())

        server.shutdown()
        val noAnswer = runCatching { transport.send(request) }.exceptionOrNull()
        assertTrue("no answer is the transport's only error: $noAnswer", noAnswer is ExportException.Retryable)
    }
}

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

import io.livekit.android.ConnectOptions
import io.livekit.android.audio.AudioHandler
import io.livekit.android.room.Room
import io.livekit.android.room.track.RemoteTrackPublication
import io.livekit.android.test.MockE2ETest
import io.livekit.android.test.mock.TestData
import io.livekit.android.util.LKLog
import io.livekit.android.util.LoggingLevel
import io.livekit.android.util.flow
import io.livekit.android.util.toOkioByteString
import io.livekit.ffi.TelemetryScope
import io.livekit.ffi.TelemetrySpan
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import livekit.LivekitModels
import livekit.LivekitRtc
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.mockingDetails
import org.mockito.kotlin.whenever
import org.robolectric.ParameterizedRobolectricTestRunner
import uniffi.livekit_telemetry.RoomIdentity
import uniffi.livekit_telemetry.SpanName
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import uniffi.livekit_telemetry.DisconnectReason as FfiDisconnectReason

/**
 * A callback from connect A's socket that the SDK still delivers after connect B of the same Room
 * took over is not B's telemetry. Delivery itself is unchanged, so B's public outcome is whatever it
 * was without telemetry; only what is recorded on B is checked here.
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
class TelemetryOwnershipMockE2ETest(singlePeerConnection: Boolean) : MockE2ETest(singlePeerConnection) {
    private val connects = CopyOnWriteArrayList<TelemetrySpan>()
    private val reconnects = CopyOnWriteArrayList<SpanName.Reconnect>()
    private lateinit var scope: TelemetryScope
    private val leave = LivekitRtc.SignalResponse.newBuilder()
        .setLeave(
            LivekitRtc.LeaveRequest.newBuilder()
                .setAction(LivekitRtc.LeaveRequest.Action.DISCONNECT)
                .setReason(LivekitModels.DisconnectReason.AGENT_ERROR),
        )
        .build()
        .toOkioByteString()

    @Before
    fun recordSpans() {
        scope = mock()
        doAnswer { call ->
            mock<TelemetrySpan>().also { span ->
                when (val name = call.arguments[0]) {
                    SpanName.Connect -> connects.add(span)
                    is SpanName.Reconnect -> reconnects.add(name)
                }
            }
        }.whenever(scope).start(any(), anyOrNull())
        room.telemetryScope = scope
        component.rtcEngine().telemetryScope = scope
    }

    /** A connect of [room] in this run's peer connection mode, [url] standing for its project. */
    private suspend fun connectTo(url: String) = room.connect(url, "", ConnectOptions(singlePeerConnection = singlePeerConnection))

    private fun steps(span: TelemetrySpan) = mockingDetails(span).invocations
        .filter { it.method.name == "step" }
        .map { it.arguments[0].javaClass.simpleName }

    private fun disconnects() = mockingDetails(scope).invocations
        .filter { it.method.name == "disconnected" }
        .map { it.arguments[0] }

    private fun awaitEnded() {
        val roomScope = Room::class.java.getDeclaredField("coroutineScope")
            .apply { isAccessible = true }
            .get(room) as CoroutineScope
        runBlocking { withTimeout(5_000) { roomScope.coroutineContext.job.join() } }
    }

    private fun validateWith(code: Int) {
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("")
                .body("".toResponseBody()).build()
        }.build()
        val signal = component.rtcEngine().client
        signal.javaClass.getDeclaredField("okHttpClient").apply { isAccessible = true }.set(signal, http)
    }

    /** Runs [callback] on its own thread, held at the first log [at] matches until [takeOver] returns. */
    private suspend fun deliverAfter(at: (String) -> Boolean, callback: () -> Unit, takeOver: suspend () -> Unit) {
        val logger = LKLog.logger
        val level = LKLog.loggingLevel
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        LKLog.loggingLevel = LoggingLevel.VERBOSE
        LKLog.logger = object : LKLog.Logger {
            override fun log(priority: LoggingLevel, t: Throwable?, message: String) {
                if (at(message) && held.count != 0L) {
                    held.countDown()
                    check(release.await(15, TimeUnit.SECONDS))
                }
            }
        }
        try {
            val delivery = thread(isDaemon = true) { callback() }
            assertTrue("callback reached its pause", held.await(5, TimeUnit.SECONDS))
            takeOver()
            release.countDown()
            delivery.join(5_000)
        } finally {
            release.countDown()
            LKLog.logger = logger
            LKLog.loggingLevel = level
        }
    }

    @Test
    fun oldSocketOpenIsNotNewConnectCheckpoint() = runTest {
        val a = launch(start = CoroutineStart.UNDISPATCHED) { connectTo(TestData.EXAMPLE_URL) }
        testScheduler.runCurrent()
        val oldWs = wsFactory.ws
        val oldListener = wsFactory.listener
        val oldOpen = createOpenResponse(oldWs.request())
        a.cancelAndJoin()
        room.disconnect()
        awaitEnded()
        // B's span exists from before its audio start, its handshake only after it: the old open lands in between.
        val audioHandler = object : AudioHandler {
            override fun start() = oldListener.onOpen(oldWs, oldOpen)
            override fun stop() {}
        }
        Room::class.java.getDeclaredField("audioHandler").apply { isAccessible = true }.set(room, audioHandler)
        val b = async { runCatching { connectTo(TestData.EXAMPLE_URL) } }
        testScheduler.runCurrent()
        assertTrue("B has its own socket", wsFactory.ws !== oldWs)

        oldListener.onOpen(oldWs, oldOpen)
        assertEquals(emptyList<String>(), steps(connects.last()))

        wsFactory.listener.onOpen(wsFactory.ws, createOpenResponse(wsFactory.request))
        assertEquals(listOf("WsOpen"), steps(connects.last()))
        b.cancelAndJoin()
    }

    @Test
    fun oldJoinIsNotNewConnectCheckpointNorIdentity() = runTest {
        val a = launch(start = CoroutineStart.UNDISPATCHED) { connectTo(TestData.EXAMPLE_URL) }
        testScheduler.runCurrent()
        val oldWs = wsFactory.ws
        val oldListener = wsFactory.listener
        val oldJoin = TestData.JOIN.toBuilder().setJoin(
            TestData.JOIN.join.toBuilder()
                .setRoom(TestData.JOIN.join.room.toBuilder().setName("old-room"))
                .setParticipant(TestData.JOIN.join.participant.toBuilder().setIdentity("old-identity")),
        ).build()
        val b = async(start = CoroutineStart.LAZY) { runCatching { connectTo(TestData.EXAMPLE_URL) } }
        deliverAfter({ it.startsWith("response:") }, { oldListener.onMessage(oldWs, oldJoin.toOkioByteString()) }) {
            a.cancelAndJoin()
            room.disconnect()
            awaitEnded()
            b.start()
            testScheduler.runCurrent()
        }
        testScheduler.runCurrent()
        // The old JOIN still completes B, as without telemetry.
        assertTrue(b.isCompleted && b.await().isSuccess)

        assertTrue(steps(connects.last()).none { it in listOf("Signal", "JoinRecv", "PcCreated") })
        // Neither the JOIN nor a later room update of that session names its room or participant.
        simulateMessageFromServer(TestData.ROOM_UPDATE)
        testScheduler.runCurrent()
        assertEquals(emptyList<String?>(), identities())

        room.disconnect()
        awaitEnded()
        connect()
        assertEquals(listOf(TestData.JOIN.join.participant.identity), identities())
    }

    @Test
    fun inFlightOldOpenStampsOnlyItsOwnSpan() = runTest {
        val a = launch(start = CoroutineStart.UNDISPATCHED) { connectTo(TestData.EXAMPLE_URL) }
        testScheduler.runCurrent()
        val spanA = connects.last()
        val oldWs = wsFactory.ws
        val oldListener = wsFactory.listener
        val stamping = CountDownLatch(1)
        val release = CountDownLatch(1)
        doAnswer {
            stamping.countDown()
            check(release.await(15, TimeUnit.SECONDS))
        }.whenever(spanA).step(any())
        // A's open passed its ownership check while A was current, and B takes over before it returns.
        val open = thread(isDaemon = true) { oldListener.onOpen(oldWs, createOpenResponse(oldWs.request())) }
        val b = try {
            assertTrue("A's open is stamping", stamping.await(5, TimeUnit.SECONDS))
            a.cancelAndJoin()
            room.disconnect()
            awaitEnded()
            async { runCatching { connectTo(TestData.EXAMPLE_URL) } }.also {
                testScheduler.runCurrent()
                assertTrue("B has its own socket", wsFactory.ws !== oldWs)
                wsFactory.listener.onOpen(wsFactory.ws, createOpenResponse(wsFactory.request))
            }
        } finally {
            release.countDown()
            open.join(5_000)
        }
        assertTrue(!open.isAlive)
        assertEquals("B's own open, once", listOf("WsOpen"), steps(connects.last()))
        assertEquals("A's open stays on A", listOf("WsOpen"), steps(spanA))
        b.cancelAndJoin()
    }

    @Test
    fun oldJoinsTracksAreNotThisSessionsSubscriptions() = runTest {
        val rtc = RTCTelemetry(room, scope)
        Room::class.java.getDeclaredField("rtcTelemetry").apply { isAccessible = true }.set(room, rtc)
        component.rtcEngine().client.rtcTelemetry = rtc
        // An app that subscribes the moment a publication appears, on the thread that publishes it.
        val seen = mutableSetOf<String>()
        val observer = launch(Executor { it.run() }.asCoroutineDispatcher(), start = CoroutineStart.UNDISPATCHED) {
            room::remoteParticipants.flow.collect { remotes ->
                remotes.values.forEach { participant ->
                    participant.trackPublications.values.filter { seen.add("${participant.identity?.value}/${it.sid}") }
                        .forEach { (it as RemoteTrackPublication).setSubscribed(true) }
                }
            }
        }
        val a = launch(start = CoroutineStart.UNDISPATCHED) { connectTo(TestData.EXAMPLE_URL) }
        testScheduler.runCurrent()
        val oldWs = wsFactory.ws
        val oldListener = wsFactory.listener
        val oldJoin = TestData.JOIN.toBuilder().setJoin(
            TestData.JOIN.join.toBuilder()
                .addOtherParticipants(TestData.REMOTE_PARTICIPANT.toBuilder().setIdentity("A-publisher")),
        ).build()
        // B dials another project: what A's JOIN announced must not reach it.
        val b = async(start = CoroutineStart.LAZY) { runCatching { connectTo("ws://other-project.invalid") } }
        deliverAfter({ it.startsWith("response:") }, { oldListener.onMessage(oldWs, oldJoin.toOkioByteString()) }) {
            a.cancelAndJoin()
            room.disconnect()
            awaitEnded()
            b.start()
            testScheduler.runCurrent()
        }
        testScheduler.runCurrent()
        assertTrue(b.isCompleted && b.await().isSuccess)
        connectPeerConnection()
        testScheduler.runCurrent()
        assertEquals(Room.State.CONNECTED, room.state)
        // Main's handling is unchanged: the old JOIN's publisher and its tracks are in the Room.
        val announced = room.remoteParticipants.values.single { it.identity?.value == "A-publisher" }.trackPublications.size
        assertTrue(announced > 0)
        assertEquals("old JOIN's tracks traced on B", 0, subscriptions("A-publisher"))

        // Control: a current JOIN's tracks are this session's.
        room.disconnect()
        awaitEnded()
        connect(
            TestData.JOIN.toBuilder().setJoin(
                TestData.JOIN.join.toBuilder()
                    .addOtherParticipants(TestData.REMOTE_PARTICIPANT.toBuilder().setIdentity("B-publisher")),
            ).build(),
        )
        testScheduler.runCurrent()
        assertTrue("the observer saw both JOINs' tracks", seen.size >= 2 * announced)
        // The app's subscribe repeats the automatic one: the core keeps one span per track.
        assertEquals(announced, subscribedTracks("B-publisher"))
        assertEquals(0, subscriptions("A-publisher"))
        observer.cancelAndJoin()
    }

    @Test
    fun aConnectedObserverStartingTheNextConnectLeavesItsSpanAlone() = runTest {
        connectSignal()
        val a = connects.single()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        // App code that runs on the thread announcing CONNECTED and holds it there.
        val observer = launch(Executor { it.run() }.asCoroutineDispatcher(), start = CoroutineStart.UNDISPATCHED) {
            room::state.flow.collect { state ->
                if (state == Room.State.CONNECTED && entered.count != 0L) {
                    entered.countDown()
                    check(release.await(8, TimeUnit.SECONDS))
                }
            }
        }
        val pc = if (singlePeerConnection) getPublisherPeerConnection() else getSubscriberPeerConnection()
        val connected = thread(isDaemon = true) { pc.moveToIceConnectionState(livekit.org.webrtc.PeerConnection.IceConnectionState.CONNECTED) }
        try {
            assertTrue("A reached its CONNECTED observer", entered.await(5, TimeUnit.SECONDS))
            room.disconnect()
            awaitEnded()
            val b = async(start = CoroutineStart.UNDISPATCHED) { runCatching { connectTo("ws://other-project.invalid") } }
            testScheduler.runCurrent()
            val spanB = connects.last()
            assertTrue(spanB !== a)
            release.countDown()
            connected.join(5_000)
            assertTrue(!connected.isAlive)
            assertEquals("B stamped by A's CONNECTED", listOf<String>(), steps(spanB))
            assertEquals(0, terminals(spanB).size)

            wsFactory.listener.onOpen(wsFactory.ws, createOpenResponse(wsFactory.request))
            simulateMessageFromServer(TestData.JOIN)
            testScheduler.runCurrent()
            assertTrue(b.await().isSuccess)
            connectPeerConnection()
            testScheduler.runCurrent()
            assertEquals(Room.State.CONNECTED, room.state)
            // Each ends once, on its own connect.
            assertEquals(listOf("end"), terminals(a))
            assertEquals(listOf("end"), terminals(spanB))
            assertEquals(1, steps(spanB).count { it == "RoomConnected" })
        } finally {
            release.countDown()
            observer.cancelAndJoin()
        }
    }

    @Test
    fun aReleasedRoomKeepsNoEndedConnectSpan() = runTest {
        validateWith(403)
        val a = launch(start = CoroutineStart.UNDISPATCHED) { connectTo(TestData.EXAMPLE_URL) }
        testScheduler.runCurrent()
        val first = connects.single()
        a.cancelAndJoin()
        room.disconnect()
        awaitEnded()
        connect()
        val second = connects.last()
        room.release()
        awaitEnded()
        fun field(owner: Any, name: String) = owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner)
        val client = component.rtcEngine().client
        // The attempts stay, for identity; the spans they began under are not kept past their end.
        assertEquals(null, field(field(client, "attempt")!!, "span"))
        assertEquals(null, field(field(client, "cancelledAttempt")!!, "span"))
        assertEquals(listOf("cancel"), terminals(first))
        assertEquals(listOf("end"), terminals(second))
    }

    private fun terminals(span: TelemetrySpan) = mockingDetails(span).invocations
        .map { it.method.name }.filter { it in setOf("end", "cancel", "fail") }

    private fun subscriptions(identity: String) = mockingDetails(scope).invocations.count {
        it.method.name == "subscribeStarted" && it.arguments[0].toString().contains(identity)
    }

    private fun subscribedTracks(identity: String) = mockingDetails(scope).invocations
        .filter { it.method.name == "subscribeStarted" && it.arguments[0].toString().contains(identity) }
        .map { it.arguments[0] }.toSet().size

    /** Participant identities bound to the Room's scope; a cleared identity is not listed. */
    private fun identities() = mockingDetails(scope).invocations
        .filter { it.method.name == "setRoom" }
        .mapNotNull { (it.arguments[0] as RoomIdentity).participantIdentity }

    @Test
    fun oldSocketCloseStartsNoReconnectSpan() = runTest {
        validateWith(403)
        connect()
        val oldWs = wsFactory.ws
        deliverAfter({ it == "websocket closed" }, { oldWs.cancel() }) {
            room.disconnect()
            awaitEnded()
            connect()
        }
        testScheduler.runCurrent()

        assertEquals(emptyList<SpanName.Reconnect>(), reconnects)
    }

    @Test
    fun oldSocketFailureStartsNoReconnectSpanButCurrentOneDoes() = runTest {
        validateWith(200)
        connect()
        val oldWs = wsFactory.ws
        val oldListener = wsFactory.listener
        val logger = LKLog.logger
        LKLog.logger = null // the exception's text is first read by the delivery, after its socket check
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val error = object : IOException("stopped") {
            override fun getLocalizedMessage(): String {
                if (Thread.currentThread().stackTrace.any { it.methodName == "onFailure" }) {
                    held.countDown()
                    check(release.await(15, TimeUnit.SECONDS))
                }
                return "stopped"
            }
        }
        try {
            val delivery = thread(isDaemon = true) { oldListener.onFailure(oldWs, error, null) }
            assertTrue(held.await(5, TimeUnit.SECONDS))
            room.disconnect()
            connect()
            release.countDown()
            delivery.join(5_000)
        } finally {
            release.countDown()
            LKLog.logger = logger
        }
        testScheduler.advanceTimeBy(2_000)
        // The old failure still reconnects the new session, as without telemetry: let that finish.
        reconnectWebsocket()
        connectPeerConnection()
        testScheduler.advanceTimeBy(2_000)
        assertEquals(emptyList<SpanName.Reconnect>(), reconnects)

        wsFactory.listener.onFailure(wsFactory.ws, IOException("current"), null)
        testScheduler.advanceTimeBy(2_000)

        assertEquals(1, reconnects.size)
    }

    @Test
    fun oldLeaveReasonIsNotNewSession() = runTest {
        val a = launch(start = CoroutineStart.UNDISPATCHED) { connectTo(TestData.EXAMPLE_URL) }
        testScheduler.runCurrent()
        val oldWs = wsFactory.ws
        val oldListener = wsFactory.listener
        deliverAfter({ it.startsWith("leave request received") }, { oldListener.onMessage(oldWs, leave) }) {
            a.cancelAndJoin()
            room.disconnect()
            connect()
            clearInvocations(scope)
        }
        testScheduler.runCurrent()
        // The old LEAVE still ends the new session, as without telemetry, but not with its reason.
        assertEquals(listOf(FfiDisconnectReason.UNKNOWN), disconnects())

        clearInvocations(scope)
        connect()
        wsFactory.listener.onMessage(wsFactory.ws, leave)
        testScheduler.runCurrent()

        assertEquals(listOf(FfiDisconnectReason.AGENT_ERROR), disconnects())
    }
}

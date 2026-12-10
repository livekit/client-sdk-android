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
import io.livekit.android.audio.AudioHandler
import io.livekit.android.events.DisconnectReason
import io.livekit.android.test.MockE2ETest
import io.livekit.android.test.mock.TestData
import io.livekit.ffi.TelemetryScope
import io.livekit.ffi.TelemetrySpan
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * The audio handler is app code: [Room.connect] calls it outside its state lock, a start that
 * throws fails only its own attempt, and its stop always follows.
 */
@ExperimentalCoroutinesApi
class RoomAudioHandlerMockE2ETest : MockE2ETest() {

    /** Records its calls; [onCall] runs inside each, and [onStart] inside each start with that start's number (from 1). */
    private class RecordingHandler(private val onCall: () -> Unit = {}, private val onStart: (Int) -> Unit = {}) : AudioHandler {
        val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
        private val starts = AtomicInteger()

        override fun start() {
            calls += "start"
            onCall()
            onStart(starts.incrementAndGet())
        }

        override fun stop() {
            calls += "stop"
            onCall()
        }
    }

    private fun useHandler(handler: AudioHandler) =
        Room::class.java.getDeclaredField("audioHandler").apply { isAccessible = true }.set(room, handler)

    private fun attemptScope() = Room::class.java.getDeclaredField("coroutineScope").apply { isAccessible = true }.get(room) as CoroutineScope

    /**
     * The app disconnects attempt A while A's start blocks on [release], then connects again (B).
     * B waits for its own start, which runs once A's ends; [joins] answers B's join. A's outcome, then B's.
     */
    private suspend fun TestScope.replaceBlockedAttempt(release: CountDownLatch, outcomeA: () -> Throwable?, joins: Boolean): Pair<Throwable?, Throwable?> {
        room.disconnect()
        awaitEndedSession()
        val b = coroutineRule.scope.async {
            runCatching { room.connect(TestData.EXAMPLE_URL, "token", ConnectOptions(singlePeerConnection = singlePeerConnection)) }.exceptionOrNull()
        }
        testScheduler.runCurrent()
        assertTrue("B waits for its start", room.state == Room.State.CONNECTING && b.isActive)
        assertTrue("B's join waits for its start too: no websocket yet", runCatching { wsFactory.listener }.isFailure)
        release.countDown()
        val a = outcomeA() // A's thread ran B's start before it returned
        testScheduler.runCurrent()
        if (joins) {
            prepareSignal()
            connectPeerConnection()
        }
        return a to b.await()
    }

    /** Connect on a thread of its own: its outcome, or a timeout when it never returns. */
    private fun connectOnThread(): Pair<Thread, () -> Throwable?> {
        val done = CountDownLatch(1)
        val outcome = AtomicReference<Throwable?>()
        val worker = thread(isDaemon = true) {
            outcome.set(runCatching { runBlocking { room.connect(TestData.EXAMPLE_URL, "token") } }.exceptionOrNull())
            done.countDown()
        }
        return worker to {
            assertTrue("connect returned", done.await(5, TimeUnit.SECONDS))
            outcome.get()
        }
    }

    @Test
    fun aThrowingStartFailsItsAttemptAndUnwinds() = runTest {
        val span = mock<TelemetrySpan>()
        room.telemetryScope = mock<TelemetryScope> { on { start(any(), anyOrNull()) } doReturn span }
        val handler = RecordingHandler { if (it == 1) throw IllegalStateException("start failed") }
        useHandler(handler)

        val error = runCatching { room.connect(TestData.EXAMPLE_URL, "token") }.exceptionOrNull()

        assertEquals("connect throws the handler's exception", "start failed", error?.message)
        assertEquals(Room.State.DISCONNECTED, room.state)
        verify(span).fail(DisconnectReason.JOIN_FAILURE.name)
        assertNull("no connect span left open", component.rtcEngine().connectSpan)
        assertEquals("the partial start unwound", listOf("start", "stop"), handler.calls)

        // Ordinary routing afterwards: the next attempt starts the handler once.
        connect()
        assertEquals(Room.State.CONNECTED, room.state)
        assertEquals(listOf("start", "stop", "start"), handler.calls)
    }

    @Test
    fun aStartThatDisconnectsReturnsAndStopsTheHandler() = runTest {
        val handler = RecordingHandler { room.disconnect() }
        useHandler(handler)

        val (worker, outcome) = connectOnThread()
        try {
            assertTrue("the attempt the app ended is cancelled", outcome() is CancellationException)
        } finally {
            worker.interrupt() // unblocks a deadlocked attempt, so a failure ends the test
        }
        assertEquals(Room.State.DISCONNECTED, room.state)
        assertEquals(listOf("start", "stop"), handler.calls)
    }

    @Test
    fun aCancelledConnectEndsItsSpanOnceAndADisconnectPermitsAReconnect() = runTest {
        val span = mock<TelemetrySpan>()
        room.telemetryScope = mock<TelemetryScope> { on { start(any(), anyOrNull()) } doReturn span }
        val handler = RecordingHandler()
        useHandler(handler)

        val caller = launch(start = CoroutineStart.UNDISPATCHED) { room.connect(TestData.EXAMPLE_URL, "token") }
        testScheduler.runCurrent() // in the handshake
        caller.cancelAndJoin()
        testScheduler.runCurrent()

        // As on main: the Room stays CONNECTING, with its scope and handler, until the app disconnects.
        assertEquals(Room.State.CONNECTING, room.state)
        assertTrue("the Room's scope lives on", attemptScope().coroutineContext.job.isActive)
        assertEquals(listOf("start"), handler.calls)
        verify(span).cancel()
        verify(span, never()).fail(any())

        room.disconnect()
        awaitEndedSession()
        assertEquals(Room.State.DISCONNECTED, room.state)
        assertTrue("the attempt's scope and children ended", !attemptScope().coroutineContext.job.isActive)
        assertEquals(listOf("start", "stop"), handler.calls)
        verify(span).cancel()

        connect()
        assertEquals(Room.State.CONNECTED, room.state)
        assertEquals(listOf("start", "stop", "start"), handler.calls)
        verify(span).cancel()
    }

    @Test
    fun aStaleStartNeverEndsOrSilencesTheNextAttempt() = runTest {
        val spanA = mock<TelemetrySpan>()
        val spanB = mock<TelemetrySpan>()
        room.telemetryScope = mock<TelemetryScope> { on { start(any(), anyOrNull()) }.doReturn(spanA, spanB) }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val handler = RecordingHandler {
            if (it == 1) {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
                throw IllegalStateException("stale start failed")
            }
        }
        useHandler(handler)

        val (worker, outcomeA) = connectOnThread()
        val (a, b) = try {
            assertTrue("attempt A is in its start", entered.await(5, TimeUnit.SECONDS))
            replaceBlockedAttempt(release, outcomeA, joins = true)
        } finally {
            release.countDown()
            worker.interrupt()
        }

        assertTrue("A ends as the app's disconnect: $a", a is CancellationException)
        assertNull("B joins", b)
        assertEquals("B stays connected", Room.State.CONNECTED, room.state)
        verify(spanA).cancel()
        verify(spanB, never()).cancel()
        verify(spanB, never()).fail(any())
        assertEquals("A's start unwound, then B's started", listOf("start", "stop", "start"), handler.calls)
    }

    @Test
    fun aReplacementConnectFailsWithItsOwnDelayedStart() = runTest {
        val spanA = mock<TelemetrySpan>()
        val spanB = mock<TelemetrySpan>()
        room.telemetryScope = mock<TelemetryScope> { on { start(any(), anyOrNull()) }.doReturn(spanA, spanB) }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val stateLock = Room::class.java.getDeclaredField("stateLock").apply { isAccessible = true }.get(room) as Mutex
        val underLock = AtomicInteger()
        val handler = RecordingHandler(onCall = { if (stateLock.isLocked) underLock.incrementAndGet() }) {
            if (it == 1) {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            throw IllegalStateException("audio failure $it")
        }
        useHandler(handler)

        val (worker, outcomeA) = connectOnThread()
        val (a, b) = try {
            assertTrue("attempt A is in its start", entered.await(5, TimeUnit.SECONDS))
            replaceBlockedAttempt(release, outcomeA, joins = false)
        } finally {
            release.countDown()
            worker.interrupt()
        }

        assertTrue("A ends as the app's disconnect: $a", a is CancellationException)
        assertEquals("B throws what its own start threw", "audio failure 2", b?.message)
        assertEquals(Room.State.DISCONNECTED, room.state)
        verify(spanB).fail(DisconnectReason.JOIN_FAILURE.name)
        assertEquals("each start unwound", listOf("start", "stop", "start", "stop"), handler.calls)
        assertEquals("app code under the state lock", 0, underLock.get())
    }

    @Test
    fun aDisconnectEndsAWaitingAttemptOutsideTheStateLock() = runTest {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val handler = RecordingHandler {
            if (it == 1) {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
        }
        useHandler(handler)
        val stateLock = Room::class.java.getDeclaredField("stateLock").apply { isAccessible = true }.get(room) as Mutex

        val (worker, outcomeA) = connectOnThread()
        try {
            assertTrue("attempt A is in its start", entered.await(5, TimeUnit.SECONDS))
            room.disconnect()
            awaitEndedSession()
            // B waits for its start; an unconfined caller resumes on the thread that ends it.
            var lockedOnResume: Boolean? = null
            val b = launch(Dispatchers.Unconfined) {
                val error = runCatching { room.connect(TestData.EXAMPLE_URL, "token") }.exceptionOrNull()
                lockedOnResume = stateLock.isLocked
                assertTrue("B ends as the app's disconnect: $error", error is CancellationException)
            }
            assertEquals(Room.State.CONNECTING, room.state)
            room.disconnect()
            assertTrue("B returned", b.isCompleted)
            assertEquals("B's caller resumed outside the state lock", false, lockedOnResume)
            release.countDown()
            assertTrue(outcomeA() is CancellationException)
        } finally {
            release.countDown()
            worker.interrupt()
        }
        assertEquals(Room.State.DISCONNECTED, room.state)
        assertEquals(listOf("start", "stop"), handler.calls)
    }

    @Test
    fun aStaleStartThatSucceedsNeverJoinsInTheNextAttempt() = runTest {
        val spanA = mock<TelemetrySpan>()
        val spanB = mock<TelemetrySpan>()
        room.telemetryScope = mock<TelemetryScope> { on { start(any(), anyOrNull()) }.doReturn(spanA, spanB) }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val handler = RecordingHandler {
            if (it == 1) {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
        }
        useHandler(handler)

        val (worker, outcomeA) = connectOnThread()
        val (a, b) = try {
            assertTrue("attempt A is in its start", entered.await(5, TimeUnit.SECONDS))
            replaceBlockedAttempt(release, outcomeA, joins = true)
        } finally {
            release.countDown()
            worker.interrupt()
        }

        // A's scope was cancelled by the disconnect: its job never runs, in B's scope or its own.
        assertTrue("A ends as the app's disconnect: $a", a is CancellationException)
        assertNull("B joins", b)
        assertEquals("B stays connected", Room.State.CONNECTED, room.state)
        verify(spanA).cancel()
        verify(spanA, never()).fail(any())
        verify(spanB, never()).cancel()
        verify(spanB, never()).fail(any())
        assertEquals("A's start serves B: one start, no stop", listOf("start"), handler.calls)
    }

    @Test
    fun aThrowingStopNeverBreaksTheTeardown() = runTest {
        val handler = object : AudioHandler {
            val calls: MutableList<String> = Collections.synchronizedList(mutableListOf())
            override fun start() {
                calls += "start"
            }

            override fun stop() {
                calls += "stop"
                throw IllegalStateException("stop failed")
            }
        }
        useHandler(handler)

        connect()
        room.disconnect() // returns: the handler's exception is logged, not thrown
        assertEquals(Room.State.DISCONNECTED, room.state)
        assertEquals(listOf("start", "stop"), handler.calls)
        assertNull("the session's span ended", component.rtcEngine().connectSpan)
    }
}

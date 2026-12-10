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

package io.livekit.android.room.rpc

import com.vdurmont.semver4j.Semver
import io.livekit.android.room.ClientProtocolVersion
import io.livekit.android.room.RTCEngine
import io.livekit.android.room.datastream.outgoing.OutgoingDataStreamManager
import io.livekit.android.room.participant.Participant
import io.livekit.android.rpc.RpcError
import io.livekit.android.test.BaseTest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.stub
import kotlin.time.Duration.Companion.seconds

/** A request's registrations end with the request, however it ends. */
@OptIn(ExperimentalCoroutinesApi::class)
class RpcClientManagerLifecycleTest : BaseTest() {
    private val settledKept = 256 // RpcClientManager.SETTLED_KEPT, which is private

    @Test
    fun aCallCancelledDuringItsPublishReleasesItsCallbacks() = runTest {
        val engine = mock<RTCEngine>()
        val sending = CompletableDeferred<Unit>()
        engine.stub {
            on { serverVersion } doReturn Semver("1.8.0")
            // Registered, then cancelled while the packet is still being sent.
            onBlocking { sendData(any()) } doSuspendableAnswer {
                sending.complete(Unit)
                awaitCancellation()
            }
        }
        val manager = RpcClientManager(engine, mock())

        repeat(3) {
            val call = launch { manager.performRpc(Participant.Identity("peer"), "method", "", 5.seconds, 1.seconds) }
            sending.await()
            call.cancelAndJoin()
            assertTrue(call.isCancelled)
        }

        assertEquals("ack and response callbacks after 3 cancelled publishes", 0 to 0, manager.pendingSizes())
        assertEquals("each cancelled request is settled: a late answer is expected", 3, manager.settledSize())
    }

    @Test
    fun aV2CallCancelledWhileOpeningItsStreamIsCancelled() = runTest {
        val engine = mock<RTCEngine> { on { serverVersion } doReturn Semver("1.8.0") }
        val streams = mock<OutgoingDataStreamManager>()
        val opening = CompletableDeferred<Unit>()
        streams.stub {
            onBlocking { streamText(any()) } doSuspendableAnswer {
                opening.complete(Unit)
                awaitCancellation()
            }
        }
        val manager = RpcClientManager(engine, streams)
        manager.getRemoteClientProtocol = { ClientProtocolVersion.DATA_STREAM_RPC.value }

        var error: Throwable? = null
        val call = launch { error = runCatching { manager.performRpc(Participant.Identity("peer"), "method", "", 5.seconds, 1.seconds) }.exceptionOrNull() }
        opening.await()
        call.cancelAndJoin()

        assertTrue("the caller sees its cancellation, not a failed send: $error", error is CancellationException)
        assertEquals(0 to 0, manager.pendingSizes())
    }

    @Test
    fun failedPublishesStayBounded() = runTest {
        val engine = mock<RTCEngine>()
        engine.stub {
            on { serverVersion } doReturn Semver("1.8.0")
            onBlocking { sendData(any()) } doReturn Result.failure(IllegalStateException("send failed"))
        }
        val manager = RpcClientManager(engine, mock())

        repeat(settledKept + 2) {
            val error = runCatching { manager.performRpc(Participant.Identity("peer"), "method", "", 5.seconds, 1.seconds) }.exceptionOrNull()
            assertTrue("$error", error is RpcError)
        }

        assertEquals(0 to 0, manager.pendingSizes())
        assertEquals(settledKept, manager.settledSize())
    }

    private fun RpcClientManager.field(name: String): Any =
        RpcClientManager::class.java.getDeclaredField(name).apply { isAccessible = true }.get(this)

    private fun RpcClientManager.pendingSizes() = (field("pendingAcks") as Map<*, *>).size to (field("pendingResponses") as Map<*, *>).size

    private fun RpcClientManager.settledSize() = (field("settled") as Set<*>).size
}

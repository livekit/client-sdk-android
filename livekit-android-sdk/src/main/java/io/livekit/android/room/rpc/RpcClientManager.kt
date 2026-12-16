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

import androidx.annotation.CheckResult
import com.vdurmont.semver4j.Semver
import io.livekit.android.room.ClientProtocolVersion
import io.livekit.android.room.RTCEngine
import io.livekit.android.room.datastream.StreamTextOptions
import io.livekit.android.room.datastream.incoming.TextStreamReceiver
import io.livekit.android.room.datastream.outgoing.OutgoingDataStreamManager
import io.livekit.android.room.datastream.outgoing.useStreamSender
import io.livekit.android.room.participant.Participant.Identity
import io.livekit.android.rpc.RpcError
import io.livekit.android.util.LKLog
import io.livekit.android.util.LoggingLevel
import io.livekit.android.util.Repeats
import io.livekit.android.util.byteLength
import io.livekit.android.util.rethrowIfCancellationSignal
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import livekit.LivekitModels
import livekit.LivekitModels.DataPacket
import java.util.Collections
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Manages the **caller** (client) side of RPC:
 *  - issuing `performRpc` calls,
 *  - tracking pending acks and responses by request id,
 *  - routing incoming acks / responses (whether via v1 packet or v2 data stream) to the
 *    awaiting coroutines.
 *
 * Lives on `Room` (one instance per room session, injected by Dagger).
 *
 * @suppress
 */
@Singleton
class RpcClientManager @Inject constructor(
    private val engine: RTCEngine,
    private val outgoingDataStreamManager: OutgoingDataStreamManager,
) {

    /**
     * Late-bound: returns the advertised `clientProtocol` of the remote participant with the
     * given identity, or [ClientProtocolVersion.DEFAULT] if unknown. Set by `Room` once the
     * participant store is available.
     */
    var getRemoteClientProtocol: (Identity) -> Int = { ClientProtocolVersion.DEFAULT.value }

    private val pendingAcks = Collections.synchronizedMap(mutableMapOf<String, PendingRpcAck>())
    private val pendingResponses = Collections.synchronizedMap(mutableMapOf<String, PendingRpcResponse>())

    /**
     * This client's requests that already settled (answered, timed out, cancelled, failed to
     * send): a late ack or response for one is expected, anything else is not. The most recent
     * [SETTLED_KEPT] only. ponytail: an answer later than that many newer requests logs as unexpected.
     */
    private val settled = Collections.synchronizedSet(
        Collections.newSetFromMap(
            object : LinkedHashMap<String, Boolean>() {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?) = size > SETTLED_KEPT
            },
        ),
    )

    private val unexpectedAcks = Repeats()
    private val unexpectedResponses = Repeats()
    private val unexpectedErrors = Repeats()

    private fun unexpected(requestId: String, what: String, repeats: Repeats) {
        val message = { "$what received for unexpected RPC request, id = $requestId" }
        if (requestId in settled) {
            LKLog.appLog(LoggingLevel.ERROR, message = message)
        } else {
            repeats.log(LoggingLevel.ERROR, "$what received for an unexpected RPC request", engine.telemetryScope, message)
        }
    }

    /**
     * @throws RpcError
     */
    suspend fun performRpc(
        destinationIdentity: Identity,
        method: String,
        payload: String,
        responseTimeout: Duration,
        maxRoundTripLatency: Duration,
    ): String = coroutineScope {
        val minEffectiveTimeout = 1.seconds

        val remoteClientProtocol = getRemoteClientProtocol(destinationIdentity)

        // The 15 KB packet limit only applies to v1; v2 streams chunk transparently.
        if (remoteClientProtocol < ClientProtocolVersion.DATA_STREAM_RPC.value &&
            payload.byteLength() > MAX_V1_PAYLOAD_BYTES
        ) {
            throw RpcError.BuiltinRpcError.REQUEST_PAYLOAD_TOO_LARGE.create()
        }

        val serverVersion = engine.serverVersion
            ?: throw RpcError.BuiltinRpcError.SEND_FAILED.create(data = "Not connected.")
        if (serverVersion < Semver("1.8.0")) {
            throw RpcError.BuiltinRpcError.UNSUPPORTED_SERVER.create()
        }

        val requestId = UUID.randomUUID().toString()
        val effectiveTimeout = (responseTimeout - maxRoundTripLatency).coerceAtLeast(minEffectiveTimeout)

        val responseDeferred = CompletableDeferred<String>()

        val ackTimeoutJob = launch {
            delay(maxRoundTripLatency)
            if (pendingAcks.remove(requestId) != null) {
                settled += requestId
                pendingResponses.remove(requestId)
                responseDeferred.completeExceptionally(
                    RpcError.BuiltinRpcError.CONNECTION_TIMEOUT.create(),
                )
            }
        }

        val responseTimeoutJob = launch {
            delay(responseTimeout)
            if (pendingResponses.remove(requestId) != null) {
                settled += requestId
                responseDeferred.completeExceptionally(
                    RpcError.BuiltinRpcError.RESPONSE_TIMEOUT.create(),
                )
            }
        }

        // Register pending state BEFORE the suspending publish so a response that arrives
        // during the publish path is routed correctly (spec #12). From here on every exit (an
        // answer, a timeout, a failed send, a cancellation mid-publish) unregisters it below.
        pendingAcks[requestId] = PendingRpcAck(destinationIdentity) {
            ackTimeoutJob.cancel()
        }
        pendingResponses[requestId] = PendingRpcResponse(destinationIdentity) { responsePayload, error ->
            settled += requestId // before the ack check: an ack after this response is late, not unexpected
            if (pendingAcks.remove(requestId) != null) {
                LKLog.i { "RPC response received before ack, id: $requestId" }
                ackTimeoutJob.cancel()
            }
            responseTimeoutJob.cancel()
            if (error != null) {
                responseDeferred.completeExceptionally(error)
            } else {
                responseDeferred.complete(responsePayload ?: "")
            }
        }

        try {
            val publishResult = if (remoteClientProtocol >= ClientProtocolVersion.DATA_STREAM_RPC.value) {
                publishRpcRequestV2(destinationIdentity, requestId, method, payload, effectiveTimeout)
            } else {
                publishRpcRequestV1(destinationIdentity, requestId, method, payload, effectiveTimeout)
            }

            if (publishResult.isFailure) {
                val cause = publishResult.exceptionOrNull()
                val exception = cause as? RpcError
                    ?: RpcError.BuiltinRpcError.SEND_FAILED.create(
                        data = "Error while sending rpc request.",
                        cause = cause,
                    )
                throw exception
            }

            responseDeferred.await()
        } finally {
            settled += requestId
            pendingAcks.remove(requestId)
            pendingResponses.remove(requestId)
            ackTimeoutJob.cancel()
            responseTimeoutJob.cancel()
        }
    }

    @CheckResult
    private suspend fun publishRpcRequestV1(
        destinationIdentity: Identity,
        requestId: String,
        method: String,
        payload: String,
        responseTimeout: Duration,
    ): Result<Unit> {
        val dataPacket = with(DataPacket.newBuilder()) {
            addDestinationIdentities(destinationIdentity.value)
            kind = DataPacket.Kind.RELIABLE
            rpcRequest = with(LivekitModels.RpcRequest.newBuilder()) {
                this.id = requestId
                this.method = method
                this.payload = payload
                this.responseTimeoutMs = responseTimeout.inWholeMilliseconds.toUInt().toInt()
                this.version = RPC_VERSION_V1
                build()
            }
            build()
        }
        val result = engine.sendData(dataPacket)
        return if (result.isFailure) {
            Result.failure(RpcError.BuiltinRpcError.SEND_FAILED.create(cause = result.exceptionOrNull()))
        } else {
            result
        }
    }

    @CheckResult
    private suspend fun publishRpcRequestV2(
        destinationIdentity: Identity,
        requestId: String,
        method: String,
        payload: String,
        responseTimeout: Duration,
    ): Result<Unit> {
        val sender = try {
            outgoingDataStreamManager.streamText(
                StreamTextOptions(
                    topic = RPC_REQUEST_DATA_STREAM_TOPIC,
                    destinationIdentities = listOf(destinationIdentity),
                    attributes = mapOf(
                        RpcRequestAttrs.REQUEST_ID to requestId,
                        RpcRequestAttrs.METHOD to method,
                        RpcRequestAttrs.RESPONSE_TIMEOUT_MS to responseTimeout.inWholeMilliseconds.toString(),
                        RpcRequestAttrs.VERSION to RPC_VERSION_V2.toString(),
                    ),
                ),
            )
        } catch (e: Throwable) {
            e.rethrowIfCancellationSignal() // a cancelled caller is not a failed send
            return Result.failure(e)
        }
        return useStreamSender(sender) {
            write(payload).getOrThrow()
            close()
        }
    }

    fun handleIncomingRpcAck(requestId: String) {
        val handler = pendingAcks.remove(requestId)
        if (handler != null) {
            handler.onResolve()
        } else {
            unexpected(requestId, "Ack", unexpectedAcks)
        }
    }

    fun handleIncomingRpcResponseSuccess(requestId: String, payload: String) {
        val handler = pendingResponses.remove(requestId)
        if (handler != null) {
            handler.onResolve(payload, null)
        } else {
            unexpected(requestId, "Response", unexpectedResponses)
        }
    }

    fun handleIncomingRpcResponseFailure(requestId: String, error: RpcError) {
        val handler = pendingResponses.remove(requestId)
        if (handler != null) {
            handler.onResolve(null, error)
        } else {
            unexpected(requestId, "Error response", unexpectedErrors)
        }
    }

    /**
     * Handle an incoming v2 RPC response data stream on topic `lk.rpc_response`.
     */
    suspend fun handleIncomingDataStreamResponse(receiver: TextStreamReceiver, fromIdentity: Identity) {
        val requestId = receiver.info.attributes[RpcRequestAttrs.REQUEST_ID]
        if (requestId.isNullOrEmpty()) {
            LKLog.w { "RPC response stream malformed: ${RpcRequestAttrs.REQUEST_ID} not set." }
            return
        }

        // Validate sender identity matches the expected destination of the pending request.
        // (Spec #14: a response data stream from an unexpected sender MUST NOT resolve the
        // pending request.)
        val pending = pendingResponses[requestId]
        if (pending != null && pending.participantIdentity != fromIdentity) {
            LKLog.w(null, telemetryMessage = "RPC response stream arrived from an unexpected sender") {
                "RPC response stream for $requestId arrived from unexpected sender " +
                    "${fromIdentity.value}, expected ${pending.participantIdentity.value}. Ignoring."
            }
            return
        }

        val payload = try {
            receiver.readAll().joinToString(separator = "")
        } catch (e: Throwable) {
            LKLog.w(e, telemetryMessage = "Error reading an RPC response payload") { "Error reading RPC response payload for $requestId" }
            handleIncomingRpcResponseFailure(
                requestId,
                RpcError.BuiltinRpcError.APPLICATION_ERROR.create(
                    data = "Error reading RPC response payload",
                    cause = e,
                ),
            )
            return
        }

        handleIncomingRpcResponseSuccess(requestId, payload)
    }

    fun handleParticipantDisconnect(identity: Identity) {
        synchronized(pendingAcks) {
            val acksIterator = pendingAcks.iterator()
            while (acksIterator.hasNext()) {
                val (_, ack) = acksIterator.next()
                if (ack.participantIdentity == identity) {
                    acksIterator.remove()
                }
            }
        }

        synchronized(pendingResponses) {
            val responsesIterator = pendingResponses.iterator()
            while (responsesIterator.hasNext()) {
                val (_, response) = responsesIterator.next()
                if (response.participantIdentity == identity) {
                    responsesIterator.remove()
                    response.onResolve(null, RpcError.BuiltinRpcError.RECIPIENT_DISCONNECTED.create())
                }
            }
        }
    }

    /**
     * Rejects every in-flight call, whoever it was addressed to. Called when the room
     * disconnects.
     *
     * Room cleanup already reports each remote participant as disconnected, which
     * [handleParticipantDisconnect] turns into a rejection. That only covers calls addressed to
     * a participant the room still knows about: a call to an identity that never appeared in the
     * participant list -- an agent that has not joined yet, say -- is in neither loop, and would
     * otherwise stay pending until its response timeout, long after the room has gone.
     *
     * No ack or response can arrive once the local participant has left, so there is nothing to
     * wait for.
     */
    fun failAllPending() {
        // Resolve outside the locks: onResolve reaches back into pendingAcks.
        val stranded = synchronized(pendingResponses) {
            val responses = pendingResponses.values.toList()
            pendingResponses.clear()
            responses
        }
        synchronized(pendingAcks) {
            pendingAcks.clear()
        }

        for (response in stranded) {
            response.onResolve(null, RpcError.BuiltinRpcError.RECIPIENT_DISCONNECTED.create())
        }
    }

    private data class PendingRpcAck(
        val participantIdentity: Identity,
        val onResolve: () -> Unit,
    )

    private data class PendingRpcResponse(
        val participantIdentity: Identity,
        val onResolve: (payload: String?, error: RpcError?) -> Unit,
    )

    private companion object {
        const val SETTLED_KEPT = 256
    }
}

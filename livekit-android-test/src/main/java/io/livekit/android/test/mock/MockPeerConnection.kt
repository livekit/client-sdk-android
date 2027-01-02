/*
 * Copyright 2023-2027 LiveKit, Inc.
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

package io.livekit.android.test.mock

import livekit.org.webrtc.DataChannel
import livekit.org.webrtc.IceCandidate
import livekit.org.webrtc.MediaConstraints
import livekit.org.webrtc.MediaStream
import livekit.org.webrtc.MediaStreamTrack
import livekit.org.webrtc.MockRtpTransceiver
import livekit.org.webrtc.NativePeerConnectionFactory
import livekit.org.webrtc.PeerConnection
import livekit.org.webrtc.RTCStatsCollectorCallback
import livekit.org.webrtc.RTCStatsReport
import livekit.org.webrtc.RtcCertificatePem
import livekit.org.webrtc.RtpReceiver
import livekit.org.webrtc.RtpSender
import livekit.org.webrtc.RtpTransceiver
import livekit.org.webrtc.SdpObserver
import livekit.org.webrtc.SessionDescription
import livekit.org.webrtc.StatsObserver

private class MockNativePeerConnectionFactory : NativePeerConnectionFactory {
    override fun createNativePeerConnection(): Long = 0L
}

class MockPeerConnection(
    var rtcConfig: RTCConfiguration,
    val observer: Observer?,
) : PeerConnection(MockNativePeerConnectionFactory()) {

    private var closed = false
    var localDesc: SessionDescription? = null
    var remoteDesc: SessionDescription? = null

    private val signalStateMachine = SignalStateMachine { newState ->
        observer?.onSignalingChange(newState)
    }

    private val transceivers = mutableListOf<RtpTransceiver>()

    /**
     * Whether [getTransceivers] disposes every transceiver handed out so far and returns new
     * ones in their place, as libwebrtc does. Off by default so that tests can inspect the
     * transceivers without invalidating the ones the SDK holds.
     */
    var disposesTransceiversOnGet = false

    /**
     * Called with each transceiver [addTransceiver] creates, before it's returned.
     */
    var onTransceiverAdded: ((RtpTransceiver) -> Unit)? = null

    /**
     * When set, [setLocalDescription] fails with this error.
     */
    var localDescriptionError: String? = null

    /**
     * Whether [setLocalDescription] applies the description but holds its success callback
     * until [completeLocalDescriptions], as libwebrtc reports the result some time after the
     * signaling state has changed.
     */
    @Volatile
    var holdsLocalDescriptionCallbacks = false
    private val heldLocalDescriptionCallbacks = mutableListOf<() -> Unit>()

    /**
     * The number of [setLocalDescription] calls waiting on [completeLocalDescriptions].
     */
    val heldLocalDescriptionCount: Int
        get() = synchronized(heldLocalDescriptionCallbacks) { heldLocalDescriptionCallbacks.size }

    /**
     * Reports success for every [setLocalDescription] call held so far.
     */
    fun completeLocalDescriptions() {
        val callbacks = synchronized(heldLocalDescriptionCallbacks) {
            heldLocalDescriptionCallbacks.toList().also { heldLocalDescriptionCallbacks.clear() }
        }
        callbacks.forEach { it() }
    }

    override fun getLocalDescription(): SessionDescription? = localDesc
    override fun setLocalDescription(observer: SdpObserver, sdp: SessionDescription) {
        localDescriptionError?.let {
            observer.onSetFailure(it)
            return
        }
        if (sdp.description.isEmpty()) {
            observer.onSetFailure("empty local description")
            return
        }

        try {
            signalStateMachine.handleSetMethod(Location.LOCAL, sdp.type)
        } catch (e: IllegalStateException) {
            observer.onSetFailure(e.message)
        }

        localDesc = sdp
        if (holdsLocalDescriptionCallbacks) {
            synchronized(heldLocalDescriptionCallbacks) {
                heldLocalDescriptionCallbacks.add { observer.onSetSuccess() }
            }
        } else {
            observer.onSetSuccess()
        }

        if (signalingState() == SignalingState.STABLE) {
            moveToIceConnectionState(IceConnectionState.CONNECTED)
        }
    }

    /**
     * When set, [setRemoteDescription] applies the description right away but holds its callback
     * until [completeRemoteDescriptions], as when libwebrtc has applied a description but the
     * callback has not reached the SDK yet.
     */
    @Volatile
    var holdsRemoteDescriptionCallbacks = false
    private val heldRemoteDescriptionCallbacks = mutableListOf<SdpObserver>()

    /**
     * How many [setRemoteDescription] callbacks are held.
     */
    val heldRemoteDescriptionCount: Int
        get() = synchronized(heldRemoteDescriptionCallbacks) { heldRemoteDescriptionCallbacks.size }

    /**
     * Reports success to every held [setRemoteDescription] callback, even after [dispose].
     */
    fun completeRemoteDescriptions() {
        val held = synchronized(heldRemoteDescriptionCallbacks) {
            heldRemoteDescriptionCallbacks.toList().also { heldRemoteDescriptionCallbacks.clear() }
        }
        held.forEach { it.onSetSuccess() }
    }

    /**
     * How many candidates [addIceCandidate] received after [dispose].
     */
    @Volatile
    var iceCandidatesAddedAfterDispose = 0

    override fun getRemoteDescription(): SessionDescription? = remoteDesc
    override fun setRemoteDescription(observer: SdpObserver, sdp: SessionDescription) {
        if (sdp.description.isEmpty()) {
            observer.onSetFailure("empty remote description")
            return
        }

        try {
            signalStateMachine.handleSetMethod(Location.REMOTE, sdp.type)
        } catch (e: IllegalStateException) {
            observer.onSetFailure(e.message)
        }

        remoteDesc = sdp
        if (holdsRemoteDescriptionCallbacks) {
            synchronized(heldRemoteDescriptionCallbacks) { heldRemoteDescriptionCallbacks.add(observer) }
        } else {
            observer.onSetSuccess()
        }

        if (signalingState() == SignalingState.STABLE) {
            moveToIceConnectionState(IceConnectionState.CONNECTED)
        }
    }

    override fun getCertificate(): RtcCertificatePem? {
        return null
    }

    val dataChannels = mutableMapOf<String, DataChannel>()
    override fun createDataChannel(label: String?, init: DataChannel.Init?): DataChannel {
        val dataChannel = MockDataChannel(label)
        if (label != null) {
            dataChannels[label] = dataChannel
        }
        return dataChannel
    }

    /**
     * The constraints passed to the most recent [createOffer].
     */
    var lastOfferConstraints: MediaConstraints? = null

    /**
     * The description every [createOffer] returns.
     */
    var offerDescription: String = "local_offer"

    /**
     * How many offers [createOffer] created after [dispose].
     */
    @Volatile
    var offersCreatedAfterDispose = 0

    override fun createOffer(observer: SdpObserver?, constraints: MediaConstraints?) {
        if (closed) {
            offersCreatedAfterDispose++
        }
        lastOfferConstraints = constraints
        val sdp = SessionDescription(SessionDescription.Type.OFFER, offerDescription)
        observer?.onCreateSuccess(sdp)
    }

    override fun createAnswer(observer: SdpObserver?, constraints: MediaConstraints?) {
        val sdp = SessionDescription(SessionDescription.Type.ANSWER, "local_answer")
        observer?.onCreateSuccess(sdp)
    }

    override fun setAudioPlayout(playout: Boolean) {
    }

    override fun setAudioRecording(recording: Boolean) {
    }

    override fun setConfiguration(config: RTCConfiguration): Boolean {
        this.rtcConfig = config
        return true
    }

    override fun addIceCandidate(candidate: IceCandidate?): Boolean {
        if (closed) {
            iceCandidatesAddedAfterDispose++
        }
        return true
    }

    override fun removeIceCandidates(candidates: Array<out IceCandidate>?): Boolean {
        return true
    }

    override fun addStream(stream: MediaStream?): Boolean {
        return super.addStream(stream)
    }

    override fun removeStream(stream: MediaStream?) {
        super.removeStream(stream)
    }

    override fun createSender(kind: String?, stream_id: String?): RtpSender {
        return super.createSender(kind, stream_id)
    }

    override fun getSenders(): List<RtpSender> {
        return transceivers.mapNotNull { it.sender }
    }

    override fun getReceivers(): List<RtpReceiver> {
        return emptyList()
    }

    override fun getTransceivers(): List<RtpTransceiver> {
        if (disposesTransceiversOnGet) {
            val refreshed = transceivers.map { MockRtpTransceiver.refresh(it) }
            transceivers.clear()
            transceivers.addAll(refreshed)
        }
        return transceivers
    }

    override fun addTrack(track: MediaStreamTrack?): RtpSender {
        return super.addTrack(track)
    }

    override fun addTrack(track: MediaStreamTrack?, streamIds: MutableList<String>?): RtpSender {
        return super.addTrack(track, streamIds)
    }

    /**
     * The senders passed to [removeTrack], oldest first.
     */
    val removedSenders = mutableListOf<RtpSender>()

    override fun removeTrack(sender: RtpSender?): Boolean {
        sender?.let { removedSenders.add(it) }
        return true
    }

    override fun addTransceiver(track: MediaStreamTrack): RtpTransceiver {
        return added(MockRtpTransceiver.create(track, RtpTransceiver.RtpTransceiverInit()))
    }

    override fun addTransceiver(
        track: MediaStreamTrack,
        init: RtpTransceiver.RtpTransceiverInit?,
    ): RtpTransceiver {
        return added(MockRtpTransceiver.create(track, init ?: RtpTransceiver.RtpTransceiverInit()))
    }

    override fun addTransceiver(mediaType: MediaStreamTrack.MediaType): RtpTransceiver {
        return added(MockRtpTransceiver.create(mediaType, RtpTransceiver.RtpTransceiverInit()))
    }

    override fun addTransceiver(
        mediaType: MediaStreamTrack.MediaType,
        init: RtpTransceiver.RtpTransceiverInit?,
    ): RtpTransceiver {
        return added(MockRtpTransceiver.create(mediaType, init ?: RtpTransceiver.RtpTransceiverInit()))
    }

    private fun added(transceiver: RtpTransceiver): RtpTransceiver {
        transceivers.add(transceiver)
        onTransceiverAdded?.invoke(transceiver)
        return transceiver
    }

    @Deprecated("Deprecated in Java")
    override fun getStats(observer: StatsObserver?, track: MediaStreamTrack?): Boolean {
        observer?.onComplete(emptyArray())
        return true
    }

    override fun getStats(callback: RTCStatsCollectorCallback?) {
        callback?.onStatsDelivered(RTCStatsReport(0, emptyMap()))
    }

    override fun setBitrate(min: Int?, current: Int?, max: Int?): Boolean {
        return true
    }

    override fun startRtcEventLog(file_descriptor: Int, max_size_bytes: Int): Boolean {
        return true
    }

    override fun stopRtcEventLog() {
    }

    override fun signalingState(): SignalingState = signalStateMachine.state

    private var iceConnectionState = IceConnectionState.NEW
        set(value) {
            if (field != value) {
                field = value
                observer?.onIceConnectionChange(field)

                connectionState = when (field) {
                    IceConnectionState.NEW -> PeerConnectionState.NEW
                    IceConnectionState.CHECKING -> PeerConnectionState.CONNECTING
                    IceConnectionState.CONNECTED,
                    IceConnectionState.COMPLETED,
                    -> PeerConnectionState.CONNECTED

                    IceConnectionState.DISCONNECTED -> PeerConnectionState.DISCONNECTED
                    IceConnectionState.FAILED -> PeerConnectionState.FAILED
                    IceConnectionState.CLOSED -> PeerConnectionState.CLOSED
                }
            }
        }

    private var connectionState = PeerConnectionState.NEW
        set(value) {
            if (field != value) {
                field = value
                observer?.onConnectionChange(field)
            }
        }

    override fun iceConnectionState(): IceConnectionState = iceConnectionState

    fun moveToIceConnectionState(newState: IceConnectionState) {
        if (closed && newState != IceConnectionState.CLOSED) {
            throw IllegalArgumentException("peer connection closed, but attempting to move to $newState")
        }

        when (newState) {
            IceConnectionState.NEW,
            IceConnectionState.CHECKING,
            IceConnectionState.CONNECTED,
            IceConnectionState.COMPLETED,
            -> {
                val currentOrdinal = iceConnectionState.ordinal
                val newOrdinal = newState.ordinal

                if (currentOrdinal < newOrdinal) {
                    // Ensure that we move through each state.
                    for (ordinal in ((currentOrdinal + 1)..newOrdinal)) {
                        iceConnectionState = IceConnectionState.entries[ordinal]
                    }
                } else {
                    iceConnectionState = newState
                }
            }

            IceConnectionState.FAILED,
            IceConnectionState.DISCONNECTED,
            IceConnectionState.CLOSED,
            -> {
                // jump to state directly.
                iceConnectionState = newState
            }
        }
    }

    override fun connectionState(): PeerConnectionState = connectionState

    override fun iceGatheringState(): IceGatheringState {
        return super.iceGatheringState()
    }

    override fun close() {
        dispose()
    }

    override fun dispose() {
        iceConnectionState = IceConnectionState.CLOSED
        closed = true
        signalStateMachine.close()

        transceivers.forEach { t -> t.dispose() }
        transceivers.clear()
    }

    override fun getNativePeerConnection(): Long = 0L
}

private class SignalStateMachine(
    var changeListener: ((PeerConnection.SignalingState) -> Unit)? = null,
) {
    var state = PeerConnection.SignalingState.STABLE
        set(value) {
            val changed = field != value
            field = value
            if (changed) {
                changeListener?.invoke(field)
            }
        }

    /**
     * Throws if would go to invalid state.
     *
     * Does not handle PRANSWER or ROLLBACK.
     *
     * State machine as shown here:
     * https://w3c.github.io/webrtc-pc/#fig-non-normative-signaling-state-transitions-diagram-method-calls-abbreviated
     */
    @Throws(IllegalStateException::class)
    fun handleSetMethod(location: Location, type: SessionDescription.Type) {
        fun throwException() {
            throw IllegalStateException("Illegal set of $location with $type on signal state $state")
        }
        when (state) {
            PeerConnection.SignalingState.STABLE -> {
                // Can only accept offers from stable
                if (type != SessionDescription.Type.OFFER) {
                    throwException()
                }
                state = when (location) {
                    Location.LOCAL -> PeerConnection.SignalingState.HAVE_LOCAL_OFFER
                    Location.REMOTE -> PeerConnection.SignalingState.HAVE_REMOTE_OFFER
                }
            }

            PeerConnection.SignalingState.HAVE_LOCAL_OFFER -> {
                if (location == Location.LOCAL && type == SessionDescription.Type.OFFER) {
                    // legal, does not change state.
                } else if (location == Location.REMOTE && type == SessionDescription.Type.ANSWER) {
                    state = PeerConnection.SignalingState.STABLE
                } else {
                    throwException()
                }
            }

            PeerConnection.SignalingState.HAVE_REMOTE_OFFER -> {
                if (location == Location.REMOTE && type == SessionDescription.Type.OFFER) {
                    // legal, does not change state.
                } else if (location == Location.LOCAL && type == SessionDescription.Type.ANSWER) {
                    state = PeerConnection.SignalingState.STABLE
                } else {
                    throwException()
                }
            }

            PeerConnection.SignalingState.HAVE_LOCAL_PRANSWER -> TODO()
            PeerConnection.SignalingState.HAVE_REMOTE_PRANSWER -> TODO()
            PeerConnection.SignalingState.CLOSED -> {
                throw IllegalStateException("Closed")
            }
        }
    }

    fun close() {
        state = PeerConnection.SignalingState.CLOSED
    }
}

private enum class Location {
    LOCAL,
    REMOTE
}

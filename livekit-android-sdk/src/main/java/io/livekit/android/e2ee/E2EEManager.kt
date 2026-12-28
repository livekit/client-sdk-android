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

package io.livekit.android.e2ee

import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import io.livekit.android.annotations.Beta
import io.livekit.android.events.RoomEvent
import io.livekit.android.room.Room
import io.livekit.android.room.framemetadata.DefaultFrameTransformerFactory
import io.livekit.android.room.framemetadata.FrameTransformerFactory
import io.livekit.android.room.participant.LocalParticipant
import io.livekit.android.room.participant.Participant
import io.livekit.android.room.participant.RemoteParticipant
import io.livekit.android.room.track.LocalAudioTrack
import io.livekit.android.room.track.LocalVideoTrack
import io.livekit.android.room.track.RemoteAudioTrack
import io.livekit.android.room.track.RemoteVideoTrack
import io.livekit.android.room.track.Track
import io.livekit.android.room.track.TrackPublication
import io.livekit.android.util.LKLog
import io.livekit.android.webrtc.peerconnection.RTCThreadToken
import io.livekit.android.webrtc.peerconnection.executeBlockingOnRTCThread
import io.livekit.android.webrtc.peerconnection.executeOnRTCThread
import livekit.LivekitModels.Encryption
import livekit.org.webrtc.FrameCryptor
import livekit.org.webrtc.FrameCryptor.FrameCryptionState
import livekit.org.webrtc.FrameCryptorAlgorithm
import livekit.org.webrtc.PeerConnectionFactory
import livekit.org.webrtc.RtpReceiver
import livekit.org.webrtc.RtpSender
import java.util.Collections

class E2EEManager
@AssistedInject
constructor(
    @Assisted val keyProvider: KeyProvider,
    val peerConnectionFactory: PeerConnectionFactory,
    dataPacketCryptorManagerFactory: DataPacketCryptorManager.Factory,
    private val rtcThreadToken: RTCThreadToken,
) {
    private var room: Room? = null
    private val frameCryptors = Collections.synchronizedMap(mutableMapOf<Pair<String, Participant.Identity>, FrameCryptor>())
    private var algorithm: FrameCryptorAlgorithm = FrameCryptorAlgorithm.AES_GCM
    private lateinit var emitEvent: (roomEvent: RoomEvent) -> Unit?

    internal var dataPacketCryptorManager: DataPacketCryptorManager = dataPacketCryptorManagerFactory.create(keyProvider)

    internal var frameTransformerFactory: FrameTransformerFactory = DefaultFrameTransformerFactory(peerConnectionFactory)

    var enabled: Boolean = false
        set(value) {
            field = value
            synchronized(frameCryptors) {
                for (item in frameCryptors.entries) {
                    val frameCryptor = item.value
                    frameCryptor.isEnabled = enabled
                }
            }
        }

    /**
     * Enables data channel encryption. Decryption is always enabled for forward compatibility.
     */
    @Beta
    var dataChannelEncryptionEnabled = false

    fun isDataChannelEncryptionEnabled(): Boolean {
        return enabled && dataChannelEncryptionEnabled
    }

    /**
     * Whether data-track frames should be encrypted: the runtime flag plus a configured
     * encryption type (unlike the data-channel gate, which also requires
     * [dataChannelEncryptionEnabled]).
     */
    internal fun isDataTrackEncryptionEnabled(): Boolean {
        val type = room?.e2eeOptions?.encryptionType ?: return false
        return enabled && type != Encryption.Type.NONE
    }

    fun keyProvider(): KeyProvider {
        return this.keyProvider
    }

    fun setup(room: Room, emitEvent: (roomEvent: RoomEvent) -> Unit) {
        if (this.room != room && this.room != null) {
            // E2EEManager already setup, clean up first
            cleanup()
        }
        this.enabled = true
        this.room = room
        this.emitEvent = emitEvent
        observeKeyIndex()
        this.room?.localParticipant?.trackPublications?.forEach { item ->
            val participant = this.room!!.localParticipant
            val publication = item.value
            val track = publication.track
            if (track != null) {
                val frameCryptor = addPublishedTrack(track, publication, participant, room)
                room.installSendTransformers(track, frameCryptor)
            }
        }
        this.room?.remoteParticipants?.forEach { item ->
            val participant = item.value
            participant.trackPublications.forEach { item ->
                val publication = item.value
                val track = publication.track
                if (track != null) {
                    val frameCryptor = addSubscribedTrack(track, publication, participant, room)
                    room.installReceiveTransformers(track, frameCryptor)
                }
            }
        }
    }

    /**
     * Creates the cryptor for a subscribed track, without installing it.
     */
    internal fun addSubscribedTrack(track: Track, publication: TrackPublication, participant: RemoteParticipant, room: Room): FrameCryptor {
        val rtpReceiver: RtpReceiver? = when (publication.track!!) {
            is RemoteAudioTrack -> (publication.track!! as RemoteAudioTrack).receiver
            is RemoteVideoTrack -> (publication.track!! as RemoteVideoTrack).receiver
            else -> {
                throw IllegalArgumentException("unsupported track type")
            }
        }
        val frameCryptor = addRtpReceiver(rtpReceiver!!, participant.identity!!, publication.sid, publication.track!!.kind.name.lowercase())
        frameCryptor.setObserver { trackId, state ->
            LKLog.i { "Receiver::onFrameCryptionStateChanged: $trackId, state:  $state" }
            emitEvent(
                RoomEvent.TrackE2EEStateEvent(
                    room,
                    publication.track!!,
                    publication,
                    participant,
                    state = e2eeStateFromFrameCryptoState(state),
                ),
            )
        }
        return frameCryptor
    }

    internal fun removeSubscribedTrack(track: Track, publication: TrackPublication, participant: RemoteParticipant, room: Room) {
        val trackId = publication.sid
        val participantId = participant.identity
        // Remove before disposing: a loop over frameCryptors (key-index re-stamp,
        // enabled toggle, cleanup) must never see a disposed cryptor, and only the
        // caller that removed the entry disposes it.
        val frameCryptor = frameCryptors.remove(trackId to participantId) ?: return
        frameCryptor.isEnabled = false
        frameCryptor.dispose()
    }

    /**
     * Creates the cryptor for a published track, without installing it.
     */
    internal fun addPublishedTrack(track: Track, publication: TrackPublication, participant: LocalParticipant, room: Room): FrameCryptor {
        val rtpSender: RtpSender = when (publication.track!!) {
            is LocalAudioTrack -> (publication.track!! as LocalAudioTrack).sender
            is LocalVideoTrack -> (publication.track!! as LocalVideoTrack).sender
            else -> {
                throw IllegalArgumentException("unsupported track type")
            }
        } ?: throw IllegalArgumentException("rtpSender is null")

        val frameCryptor = addRtpSender(rtpSender, participant.identity!!, publication.sid, publication.track!!.kind.name.lowercase())
        frameCryptor.setObserver { trackId, state ->
            LKLog.i { "Sender::onFrameCryptionStateChanged: $trackId, state:  $state" }
            emitEvent(
                RoomEvent.TrackE2EEStateEvent(
                    room,
                    publication.track!!,
                    publication,
                    participant,
                    state = e2eeStateFromFrameCryptoState(state),
                ),
            )
        }
        return frameCryptor
    }

    internal fun removePublishedTrack(track: Track, publication: TrackPublication, participant: LocalParticipant, room: Room) {
        val trackId = publication.sid
        val participantId = participant.identity
        // Remove before disposing: a loop over frameCryptors (key-index re-stamp,
        // enabled toggle, cleanup) must never see a disposed cryptor, and only the
        // caller that removed the entry disposes it.
        val frameCryptor = frameCryptors.remove(trackId to participantId) ?: return
        frameCryptor.isEnabled = false
        frameCryptor.dispose()
    }

    private fun e2eeStateFromFrameCryptoState(state: FrameCryptionState?): E2EEState {
        return when (state) {
            FrameCryptionState.NEW -> E2EEState.NEW
            FrameCryptionState.OK -> E2EEState.OK
            FrameCryptionState.KEYRATCHETED -> E2EEState.KEY_RATCHETED
            FrameCryptionState.MISSINGKEY -> E2EEState.MISSING_KEY
            FrameCryptionState.ENCRYPTIONFAILED -> E2EEState.ENCRYPTION_FAILED
            FrameCryptionState.DECRYPTIONFAILED -> E2EEState.DECRYPTION_FAILED
            FrameCryptionState.INTERNALERROR -> E2EEState.INTERNAL_ERROR
            else -> E2EEState.INTERNAL_ERROR
        }
    }

    private fun addRtpSender(sender: RtpSender, participantId: Participant.Identity, trackId: String, kind: String): FrameCryptor {
        val frameCryptor = frameTransformerFactory.createFrameCryptor(
            sender,
            participantId.value,
            algorithm,
            keyProvider.rtcKeyProvider,
        )

        // Insert and stamp under the same monitor the key-index re-stamp holds, so a
        // rotation landing mid-setup can't be overwritten by a stale index read here.
        synchronized(frameCryptors) {
            frameCryptors[trackId to participantId] = frameCryptor
            frameCryptor.isEnabled = enabled
            frameCryptor.keyIndex = keyProvider.getLatestKeyIndex(participantId.value)
        }
        return frameCryptor
    }

    private fun addRtpReceiver(receiver: RtpReceiver, participantId: Participant.Identity, trackId: String, kind: String): FrameCryptor {
        val frameCryptor = frameTransformerFactory.createFrameCryptor(
            receiver,
            participantId.value,
            algorithm,
            keyProvider.rtcKeyProvider,
        )

        // Receivers read the key index from each frame's trailer; locked for
        // consistency with addRtpSender (one insert-and-configure step per cryptor).
        synchronized(frameCryptors) {
            frameCryptors[trackId to participantId] = frameCryptor
            frameCryptor.isEnabled = enabled
            frameCryptor.keyIndex = keyProvider.getLatestKeyIndex(participantId.value)
        }
        return frameCryptor
    }

    /**
     * Enable or disable E2EE
     * @param enabled
     */
    fun enableE2EE(enabled: Boolean) {
        this.enabled = enabled
    }

    /**
     * Ratchet key for local participant
     */
    fun ratchetKey() {
        // Pass the slot local senders encrypt with: a custom provider may treat null as slot 0.
        val localIdentity = room?.localParticipant?.identity?.value ?: ""
        val newKey = keyProvider.ratchetSharedKey(keyProvider.getLatestKeyIndex(localIdentity))
        LKLog.d { "ratchetSharedKey: newKey: $newKey" }
    }

    /**
     * Re-stamps the frame cryptors of every track the local participant has
     * already published, when [participantId] is the local participant or
     * `null` (the shared key). Runs on the RTC thread like all other frame
     * cryptor calls, and reads the index there rather than using the notified
     * one, so a re-stamp queued behind a newer one can't apply a stale index.
     */
    internal fun restampLocalSenders(participantId: String?) {
        executeOnRTCThread(rtcThreadToken) {
            val localIdentity = room?.localParticipant?.identity ?: return@executeOnRTCThread
            if (participantId != null && participantId != localIdentity.value) {
                return@executeOnRTCThread
            }
            synchronized(frameCryptors) {
                val keyIndex = keyProvider.getLatestKeyIndex(localIdentity.value)
                for ((key, frameCryptor) in frameCryptors) {
                    if (key.second == localIdentity) {
                        frameCryptor.keyIndex = keyIndex
                    }
                }
            }
        }
    }

    private fun observeKeyIndex() {
        (keyProvider as? KeyIndexObservable)?.addKeyIndexObserver(this) { participantId, _ ->
            restampLocalSenders(participantId)
        }
    }

    internal fun cleanup() {
        (keyProvider as? KeyIndexObservable)?.removeKeyIndexObserver(this)
        synchronized(frameCryptors) {
            for (frameCryptor in frameCryptors.values) {
                frameCryptor.dispose()
            }
            frameCryptors.clear()
        }
    }

    internal fun dispose() {
        executeBlockingOnRTCThread(rtcThreadToken) {
            cleanup()
            dataPacketCryptorManager.dispose()
        }
    }

    fun encrypt(byteArray: ByteArray): EncryptedPacket? {
        val participantId = room?.localParticipant?.identity ?: Participant.Identity("")
        return dataPacketCryptorManager.encrypt(
            participantId,
            keyIndex = keyProvider.getLatestKeyIndex(participantId.value),
            payload = byteArray,
        )
    }

    fun decrypt(participantId: Participant.Identity, packet: EncryptedPacket): ByteArray? {
        return dataPacketCryptorManager.decrypt(
            participantId = participantId,
            packet = packet,
        )
    }

    @AssistedFactory
    interface Factory {
        fun create(
            @Assisted keyProvider: KeyProvider,
        ): E2EEManager
    }
}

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

package livekit.org.webrtc

import io.livekit.android.test.mock.MockRtpReceiver
import io.livekit.android.test.mock.MockRtpSender
import livekit.org.webrtc.RtpTransceiver.RtpTransceiverDirection
import org.mockito.Mockito
import org.mockito.kotlin.any
import java.util.UUID

object MockRtpTransceiver {
    fun create(
        track: MediaStreamTrack,
        init: RtpTransceiver.RtpTransceiverInit = RtpTransceiver.RtpTransceiverInit(),
    ): RtpTransceiver {
        val mediaType = when (track.kind()) {
            MediaStreamTrack.AUDIO_TRACK_KIND -> MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO
            MediaStreamTrack.VIDEO_TRACK_KIND -> MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO
            else -> throw IllegalStateException("illegal kind: ${track.kind()}")
        }
        return create(mediaType, init).also { transceiver ->
            transceiver.sender?.let { sender -> Mockito.`when`(sender.track()).then { track } }
        }
    }

    fun create(
        mediaType: MediaStreamTrack.MediaType,
        init: RtpTransceiver.RtpTransceiverInit = RtpTransceiver.RtpTransceiverInit(),
    ): RtpTransceiver {
        val mock = Mockito.mock(RtpTransceiver::class.java)
        val id = UUID.randomUUID().toString()
        Mockito.`when`(mock.mediaType).then { mediaType }

        val direction = RtpTransceiverDirection.fromNativeIndex(init.directionNativeIndex)
        Mockito.`when`(mock.direction).then { direction }

        when (direction) {
            RtpTransceiverDirection.SEND_RECV, RtpTransceiverDirection.SEND_ONLY -> {
                val sender = MockRtpSender.create(id = id, encodings = init.sendEncodings)
                Mockito.`when`(mock.sender)
                    .then { sender }
            }

            else -> {}
        }

        when (direction) {
            RtpTransceiverDirection.SEND_RECV, RtpTransceiverDirection.RECV_ONLY -> {
                val receiver = MockRtpReceiver.create(id = id)
                Mockito.`when`(mock.receiver)
                    .then { receiver }
            }

            else -> {}
        }

        return mock
    }

    /**
     * Disposes [transceiver] and returns a new transceiver for the same media section, as
     * libwebrtc does for each transceiver when a peer connection's transceivers are read.
     * The disposed transceiver and its sender and receiver throw when used.
     */
    fun refresh(transceiver: RtpTransceiver): RtpTransceiver {
        val mediaType = transceiver.mediaType
        val direction = transceiver.direction
        val mid = transceiver.mid
        val sender = transceiver.sender
        val receiver = transceiver.receiver

        val replacement = Mockito.mock(RtpTransceiver::class.java)
        Mockito.`when`(replacement.mediaType).then { mediaType }
        Mockito.`when`(replacement.direction).then { direction }
        Mockito.`when`(replacement.mid).then { mid }
        if (sender != null) {
            val newSender = MockRtpSender.create(id = sender.id(), encodings = sender.parameters.encodings)
            val track = sender.track()
            Mockito.`when`(newSender.track()).then { track }
            Mockito.`when`(replacement.sender).then { newSender }
        }
        if (receiver != null) {
            val newReceiver = MockRtpReceiver.create(id = receiver.id())
            Mockito.`when`(replacement.receiver).then { newReceiver }
        }

        val transceiverDisposed = IllegalStateException("RtpTransceiver has been disposed.")
        Mockito.doThrow(transceiverDisposed).`when`(transceiver).mediaType
        Mockito.doThrow(transceiverDisposed).`when`(transceiver).direction
        Mockito.doThrow(transceiverDisposed).`when`(transceiver).mid
        Mockito.doThrow(transceiverDisposed).`when`(transceiver).isStopped
        Mockito.doThrow(transceiverDisposed).`when`(transceiver).stopInternal()
        if (sender != null) {
            val senderDisposed = IllegalStateException("RtpSender has been disposed.")
            Mockito.doThrow(senderDisposed).`when`(sender).id()
            Mockito.doThrow(senderDisposed).`when`(sender).parameters
            Mockito.doThrow(senderDisposed).`when`(sender).setParameters(any())
        }
        if (receiver != null) {
            Mockito.doThrow(IllegalStateException("RtpReceiver has been disposed.")).`when`(receiver).id()
        }
        return replacement
    }
}

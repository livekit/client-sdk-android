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

package io.livekit.android.room.track

import io.livekit.android.room.participant.LocalParticipant
import io.livekit.android.room.participant.TrackPublishOptions
import io.livekit.android.room.participant.VideoTrackPublishOptions
import io.livekit.android.util.LKLog
import livekit.LivekitModels

class LocalTrackPublication(
    info: LivekitModels.TrackInfo,
    track: Track,
    participant: LocalParticipant,
    options: TrackPublishOptions,
) : TrackPublication(info, track, participant) {

    /**
     * The options this track was published with, including changes made since, such as
     * [setFecProtection]. A full reconnect republishes the track with these options.
     */
    @Volatile
    var options: TrackPublishOptions = options
        private set

    /**
     * The FlexFEC protection this video track sends, see [setFecProtection].
     *
     * [FecProtection.Disabled] for audio tracks.
     */
    val fecProtection: FecProtection
        get() {
            val participant = this.participant.get() as? LocalParticipant
            val publication = participant?.activePublicationFor(this) ?: this
            return (publication.options as? VideoTrackPublishOptions)?.fecProtection ?: FecProtection.Disabled
        }

    /**
     * Changes the FlexFEC protection this published video track sends, without renegotiation.
     *
     * The protection is kept in [options], so a full reconnect republishes the track with it.
     * After a full reconnect has republished the track, calls on this publication apply to the
     * publication that replaced it. Repairs are only sent for tracks without simulcast, which are
     * the only ones to negotiate `flexfec-03`. Ignored for audio tracks, for tracks that are no
     * longer published, and when [io.livekit.android.room.Room.flexFec] is disabled.
     *
     * ```
     * publication.setFecProtection(FecProtection.Fixed(FecProtectionLevel.HIGH))
     * ```
     */
    fun setFecProtection(protection: FecProtection) {
        val participant = this.participant.get() as? LocalParticipant
        val publication = if (participant != null) participant.activePublicationFor(this) else this
        if (publication == null) {
            LKLog.w { "Ignoring FEC protection $protection for track $sid: it is no longer published" }
            return
        }
        publication.applyFecProtection(protection, participant)
    }

    private fun applyFecProtection(protection: FecProtection, participant: LocalParticipant?) {
        val videoOptions = options as? VideoTrackPublishOptions
        val videoTrack = track as? LocalVideoTrack
        if (videoOptions == null || videoTrack == null) {
            LKLog.w { "Cannot set FEC protection for a track that is not video" }
            return
        }
        if (participant != null && !participant.flexFec) {
            LKLog.w { "Ignoring FEC protection $protection for track $sid: FlexFEC is disabled for the room" }
            return
        }
        options = videoOptions.copy(fecProtection = protection)
        videoTrack.setFecProtection(protection)
    }

    /**
     * Mute or unmute the current track. Muting the track would stop audio or video from being
     * transmitted to the server, and notify other participants in the room.
     */
    override var muted: Boolean
        get() = super.muted
        public set(muted) {
            if (muted == this.muted) {
                return
            }

            val mediaTrack = track ?: return

            mediaTrack.enabled = !muted
            super.muted = muted

            // send updates to server
            val participant = this.participant.get() as? LocalParticipant ?: return

            participant.engine.updateMuteStatus(sid, muted)

            if (muted) {
                participant.onTrackMuted(this)
            } else {
                participant.onTrackUnmuted(this)
            }
        }
}

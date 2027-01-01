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

package io.livekit.android

import android.app.Application
import android.content.Context
import io.livekit.android.LiveKit.loggingLevel
import io.livekit.android.dagger.DaggerLiveKitComponent
import io.livekit.android.dagger.RTCModule
import io.livekit.android.dagger.create
import io.livekit.android.room.Room
import io.livekit.android.util.LKLog
import io.livekit.android.util.LoggingLevel

/**
 * The main entry point into using LiveKit.
 *
 * @see [LiveKit.create]
 */
object LiveKit {
    /**
     * [LoggingLevel] to use for Livekit logs. Set to [LoggingLevel.OFF] to turn off logs.
     *
     * Defaults to [LoggingLevel.OFF]
     */
    @JvmStatic
    var loggingLevel: LoggingLevel
        get() = LKLog.loggingLevel
        set(value) {
            LKLog.loggingLevel = value
        }

    /**
     * The [LKLog.Logger] to use for Livekit logs.
     *
     * Default implementation prints to logcat.
     */
    @JvmStatic
    var logger: LKLog.Logger?
        get() = LKLog.logger
        set(value) {
            LKLog.logger = value
        }

    /**
     * Enables logs for the underlying WebRTC sdk logging. Used in conjunction with [loggingLevel].
     *
     * Note: WebRTC logging is very noisy and should only be used to diagnose native WebRTC issues.
     */
    @JvmStatic
    var enableWebRTCLogging: Boolean = false

    /**
     * Enables sending FlexFEC forward error correction for published video. Enabled by default.
     *
     * This is a process-wide WebRTC setting that makes `flexfec-03` available to senders at all.
     * Whether a room negotiates FlexFEC is controlled per room with [RoomOptions.flexFec]
     * ([io.livekit.android.room.Room.flexFec]), which is the setting to use to turn FlexFEC off.
     *
     * When both are enabled, published video tracks without simulcast offer `flexfec-03` and can
     * send repair packets to the server, see
     * [io.livekit.android.room.participant.BaseVideoTrackPublishOptions.fecProtection].
     *
     * This setting does not affect receiving: subscribed video tracks can negotiate `flexfec-03`
     * and receive repair packets, which are requested per track with
     * [io.livekit.android.room.track.RemoteTrackPublication.setFecProtection].
     *
     * It must be set before the first [Room] is created or [init] is called; later changes have
     * no effect.
     *
     * ```
     * LiveKit.enableFlexFec = false
     * val room = LiveKit.create(appContext)
     * ```
     */
    @JvmStatic
    var enableFlexFec: Boolean = true

    /**
     * Certain WebRTC classes need to be initialized prior to use.
     *
     * This does not need to be called under normal circumstances, as [LiveKit.create]
     * will handle this for you.
     */
    fun init(appContext: Context) {
        RTCModule.libWebrtcInitialization(appContext)
    }

    /**
     * Create a Room object.
     */
    fun create(
        appContext: Context,
        options: RoomOptions = RoomOptions(),
        overrides: LiveKitOverrides = LiveKitOverrides(),
    ): Room {
        val ctx = appContext.applicationContext

        if (ctx !is Application) {
            LKLog.w { "Application context was not found, this may cause memory leaks." }
        }

        val component = DaggerLiveKitComponent
            .factory()
            .create(ctx, overrides)

        val room = component.roomFactory().create(ctx)
        room.setRoomOptions(options)

        return room
    }
}

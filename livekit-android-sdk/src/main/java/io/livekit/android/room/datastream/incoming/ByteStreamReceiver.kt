/*
 * Copyright 2025-2026 LiveKit, Inc.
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

package io.livekit.android.room.datastream.incoming

import io.livekit.android.room.Room
import io.livekit.android.room.datastream.ByteStreamInfo
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow

/**
 * Receiver for an incoming byte stream.
 *
 * Provided to [ByteStreamHandler] callbacks registered through [Room].
 *
 * @see Room.registerByteStreamHandler
 */
class ByteStreamReceiver internal constructor(
    /** Metadata for this stream. */
    val info: ByteStreamInfo,
    channel: Channel<ByteArray>,
    pumpJob: Job?,
) : BaseStreamReceiver<ByteArray>(channel, pumpJob) {
    constructor(info: ByteStreamInfo, channel: Channel<ByteArray>) : this(info, channel, null)

    override val flow: Flow<ByteArray> = channel.receiveAsFlow()
}

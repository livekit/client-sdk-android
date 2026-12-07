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

package io.livekit.android.room

import io.livekit.android.events.RoomEvent
import io.livekit.android.test.MockE2ETest
import io.livekit.android.test.assert.assertIsClassList
import io.livekit.android.test.events.EventCollector
import io.livekit.android.test.events.FlowCollector
import io.livekit.android.util.flow
import junit.framework.Assert.assertEquals
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner

@ExperimentalCoroutinesApi
@RunWith(ParameterizedRobolectricTestRunner::class)
class RoomReconnectionTypesMockE2ETest(
    private val reconnectType: ReconnectType,
    singlePeerConnection: Boolean,
) : MockE2ETest(singlePeerConnection) {

    companion object {
        // parameters are provided as arrays, allowing more than one parameter
        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "Input: {0}, singlePeerConnection={1}")
        fun params() = listOf(
            arrayOf(ReconnectType.FORCE_SOFT_RECONNECT, false),
            arrayOf(ReconnectType.FORCE_SOFT_RECONNECT, true),
            arrayOf(ReconnectType.FORCE_FULL_RECONNECT, false),
            arrayOf(ReconnectType.FORCE_FULL_RECONNECT, true),
        )
    }

    @Before
    fun setup() {
        room.setReconnectionType(reconnectType)
    }

    private fun expectedEventsForReconnectType(reconnectType: ReconnectType): List<Class<out RoomEvent>> {
        return when (reconnectType) {
            ReconnectType.FORCE_SOFT_RECONNECT -> {
                emptyList()
            }

            ReconnectType.FORCE_FULL_RECONNECT -> {
                listOf(
                    RoomEvent.Reconnecting::class.java,
                    RoomEvent.Reconnected::class.java,
                )
            }

            else -> {
                throw IllegalArgumentException()
            }
        }
    }

    private fun expectedStatesForReconnectType(reconnectType: ReconnectType): List<Room.State> {
        return when (reconnectType) {
            ReconnectType.FORCE_SOFT_RECONNECT -> {
                listOf(Room.State.CONNECTED)
            }

            ReconnectType.FORCE_FULL_RECONNECT -> {
                listOf(
                    Room.State.CONNECTED,
                    Room.State.RECONNECTING,
                    Room.State.CONNECTED,
                )
            }

            else -> {
                throw IllegalArgumentException()
            }
        }
    }

    @Test
    fun reconnectFromPeerConnectionDisconnect() = runTest {
        connect()

        val eventCollector = EventCollector(room.events, coroutineRule.scope)
        val stateCollector = FlowCollector(room::state.flow, coroutineRule.scope)
        disconnectPeerConnection()
        // Wait so that the reconnect job properly starts first.
        testScheduler.advanceTimeBy(1000)
        reconnectWebsocket()
        connectPeerConnection()

        testScheduler.advanceUntilIdle()
        val events = eventCollector.stopCollecting()
        val states = stateCollector.stopCollecting()

        assertIsClassList(
            expectedEventsForReconnectType(reconnectType),
            events,
        )

        assertEquals(
            expectedStatesForReconnectType(reconnectType),
            states,
        )
    }

    @Test
    fun reconnectFromWebSocketFailure() = runTest {
        connect()

        val eventCollector = EventCollector(room.events, coroutineRule.scope)
        val stateCollector = FlowCollector(room::state.flow, coroutineRule.scope)
        wsFactory.ws.cancel()
        // Wait so that the reconnect job properly starts first.
        testScheduler.advanceTimeBy(1000)
        reconnectWebsocket()
        connectPeerConnection()

        testScheduler.advanceUntilIdle()
        val events = eventCollector.stopCollecting()
        val states = stateCollector.stopCollecting()

        assertIsClassList(
            expectedEventsForReconnectType(reconnectType),
            events,
        )

        assertEquals(
            expectedStatesForReconnectType(reconnectType),
            states,
        )
    }
}

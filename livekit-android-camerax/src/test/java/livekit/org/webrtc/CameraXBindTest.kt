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

package livekit.org.webrtc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

class CameraXBindTest {
    @Test
    fun inlineExecutorDoesNotTreatAThrowingFailureCallbackAsASecondBindFailure() {
        val binding = IllegalArgumentException("binding failed")
        val callback = IllegalStateException("callback failed")
        val failures = mutableListOf<Exception>()
        val thrown = assertThrows(IllegalStateException::class.java) {
            executeCameraBind(
                executor = { Executor(Runnable::run) },
                onFailure = {
                    failures.add(it)
                    throw callback
                },
            ) { throw binding }
        }
        assertSame(callback, thrown)
        assertEquals(listOf(binding), failures)
    }

    @Test
    fun acquisitionSubmissionAndAsynchronousBindingReportTheOriginalFailureOnce() {
        val acquisition = IllegalStateException("executor unavailable")
        val rejection = RejectedExecutionException("executor stopped")
        val binding = IllegalArgumentException("binding failed")
        val failures = mutableListOf<Exception>()

        executeCameraBind({ throw acquisition }, failures::add) { error("unexpected bind") }
        executeCameraBind({ Executor { throw rejection } }, failures::add) { error("unexpected bind") }

        lateinit var queued: Runnable
        executeCameraBind({ Executor { queued = it } }, failures::add) { throw binding }
        assertEquals(listOf(acquisition, rejection), failures)
        queued.run()
        assertEquals(listOf(acquisition, rejection, binding), failures)
    }
}

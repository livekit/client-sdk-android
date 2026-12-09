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

package io.livekit.android.room.framemetadata

import io.livekit.android.test.mock.MockFrameTransformerFactory
import livekit.org.webrtc.FrameCryptor
import livekit.org.webrtc.FrameMetadataTransformer
import livekit.org.webrtc.FrameTransformer
import livekit.org.webrtc.RtpReceiver
import livekit.org.webrtc.RtpSender
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.whenever

class FrameTransformerInstallerTest {

    private val factory = MockFrameTransformerFactory()
    private val installer = FrameTransformerInstaller(factory.factory)
    private val cryptor = Mockito.mock(FrameCryptor::class.java)
    private val metadataTransformer = Mockito.mock(FrameMetadataTransformer::class.java)

    @Test
    fun installedChainIsReturnedWithoutBeingDisposed() {
        val sender = Mockito.mock(RtpSender::class.java)

        val chain = installer.installSend(sender, cryptor, metadataTransformer)

        assertSame(factory.chains.single().chain, chain)
        Mockito.verify(sender).setFrameTransformer(chain)
        Mockito.verify(chain!!, Mockito.never()).dispose()
    }

    @Test
    fun sendChainIsDisposedWhenInstallingItThrows() {
        val sender = Mockito.mock(RtpSender::class.java)
        doThrow(IllegalStateException("RtpSender has been disposed.")).whenever(sender).setFrameTransformer(any<FrameTransformer>())

        assertThrows(IllegalStateException::class.java) {
            installer.installSend(sender, cryptor, metadataTransformer)
        }

        Mockito.verify(factory.chains.single().chain).dispose()
    }

    @Test
    fun receiveChainIsDisposedWhenInstallingItThrows() {
        val receiver = Mockito.mock(RtpReceiver::class.java)
        doThrow(IllegalStateException("RtpReceiver has been disposed.")).whenever(receiver).setFrameTransformer(any<FrameTransformer>())

        assertThrows(IllegalStateException::class.java) {
            installer.installReceive(receiver, metadataTransformer, cryptor)
        }

        Mockito.verify(factory.chains.single().chain).dispose()
    }
}

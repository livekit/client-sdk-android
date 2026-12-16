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

package livekit.org.webrtc;

import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import androidx.camera.core.UseCase;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.lifecycle.LifecycleOwner;

import org.mockito.MockedStatic;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Drives the session's bind-error path with a queued camera handler and no physical camera. */
public final class CameraXFailureControl {
    public static void failOffCameraThread(Context context, Exception bind, Runnable onFailure)
            throws Exception {
        Handler handler = mock(Handler.class);
        Looper looper = mock(Looper.class);
        when(handler.getLooper()).thenReturn(looper);
        when(looper.getThread()).thenReturn(Thread.currentThread());
        SurfaceTextureHelper texture = mock(SurfaceTextureHelper.class);
        when(texture.getHandler()).thenReturn(handler);
        CameraSession.CreateSessionCallback created =
                mock(CameraSession.CreateSessionCallback.class);
        String detail = "Failed to open camera: " + bind;
        doAnswer(
                        call -> {
                            onFailure.run();
                            return null;
                        })
                .when(created)
                .onFailure(CameraSession.FailureType.ERROR, detail);

        // Skip native histogram creation and the session's hardware startup on the host.
        try (MockedStatic<Histogram> ignored = mockStatic(Histogram.class)) {
            CameraXSession session =
                    new CameraXSession(
                            created,
                            mock(CameraSession.Events.class),
                            context,
                            mock(LifecycleOwner.class),
                            texture,
                            "0",
                            640,
                            480,
                            30,
                            new UseCase[0]);
            Field provider = CameraXSession.class.getDeclaredField("cameraProvider");
            provider.setAccessible(true);
            provider.set(session, mock(ProcessCameraProvider.class));

            AtomicReference<Runnable> posted = new AtomicReference<>();
            when(handler.post(any()))
                    .thenAnswer(
                            call -> {
                                assertTrue(posted.compareAndSet(null, call.getArgument(0)));
                                return true;
                            });
            Method fail = CameraXSession.class.getDeclaredMethod("failToOpen", Exception.class);
            fail.setAccessible(true);
            FutureTask<Void> worker =
                    new FutureTask<>(
                            () -> {
                                fail.invoke(session, bind);
                                return null;
                            });
            new Thread(worker).start();
            worker.get(5, TimeUnit.SECONDS);
            verifyNoInteractions(created);
            try {
                posted.get().run();
            } finally {
                verify(created).onFailure(CameraSession.FailureType.ERROR, detail);
                verifyNoMoreInteractions(created);
                verify(texture).stopListening();
            }
        }
    }

    private CameraXFailureControl() {}
}

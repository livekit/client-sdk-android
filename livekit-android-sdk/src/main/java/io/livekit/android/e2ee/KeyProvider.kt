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

import io.livekit.android.util.LKLog
import livekit.org.webrtc.FrameCryptorFactory
import livekit.org.webrtc.FrameCryptorKeyDerivationAlgorithm
import livekit.org.webrtc.FrameCryptorKeyProvider
import java.util.concurrent.ConcurrentHashMap

internal class KeyInfo(var participantId: String, var keyIndex: Int, var key: String) {
    override fun toString(): String {
        return "KeyInfo(participantId='$participantId', keyIndex=$keyIndex)"
    }
}

/**
 * The length of the AES-GCM key derived from the shared or per-participant key material.
 *
 * Every participant in a room must use the same size: a 256-bit client and a 128-bit client
 * cannot decrypt each other's media or data. The default is [BITS_128], which matches the
 * historical behavior of all SDKs.
 */
enum class KeyProviderKeySize(val bits: Int) {
    BITS_128(128),
    BITS_256(256),
}

/**
 * Holds the keys used for end-to-end encryption.
 *
 * Wherever a `keyIndex` is omitted or `null`, the call acts on the current slot: the one
 * [getLatestKeyIndex] returns, which is 0 until a key is set at another index.
 */
interface KeyProvider {
    fun setSharedKey(key: String, keyIndex: Int? = null): Boolean
    fun ratchetSharedKey(keyIndex: Int? = null): ByteArray
    fun exportSharedKey(keyIndex: Int? = null): ByteArray
    fun setKey(key: String, participantId: String?, keyIndex: Int? = null)
    fun ratchetKey(participantId: String, keyIndex: Int? = null): ByteArray
    fun exportKey(participantId: String, keyIndex: Int? = null): ByteArray
    fun setSifTrailer(trailer: ByteArray)
    fun getLatestKeyIndex(participantId: String): Int

    val rtcKeyProvider: FrameCryptorKeyProvider

    var enableSharedKey: Boolean
}

/**
 * Implemented by [KeyProvider]s that report when the index returned by
 * [KeyProvider.getLatestKeyIndex] changes.
 *
 * [E2EEManager] subscribes so the frame cryptors of tracks the local
 * participant has already published are re-stamped with the new index;
 * without it, only senders created after the change pick it up. Receivers
 * are unaffected: they read the index from each incoming frame.
 */
interface KeyIndexObservable {

    /**
     * Registers [observer] under [owner]; [removeKeyIndexObserver] with the
     * same owner detaches it. [observer] receives the participant whose latest
     * key index was written, or `null` when the shared key index was, plus the
     * index written. It may be called from any thread.
     */
    fun addKeyIndexObserver(owner: Any, observer: (participantId: String?, keyIndex: Int) -> Unit)

    /**
     * Detaches the observer previously registered under [owner].
     */
    fun removeKeyIndexObserver(owner: Any)
}

class BaseKeyProvider(
    ratchetSalt: String = defaultRatchetSalt,
    uncryptedMagicBytes: String = defaultMagicBytes,
    ratchetWindowSize: Int = defaultRatchetWindowSize,
    override var enableSharedKey: Boolean = true,
    failureTolerance: Int = defaultFailureTolerance,
    keyRingSize: Int = defaultKeyRingSize,
    discardFrameWhenCryptorNotReady: Boolean = defaultDiscardFrameWhenCryptorNotReady,
    keyDerivationAlgorithm: FrameCryptorKeyDerivationAlgorithm = defaultKeyDerivationAlgorithm,
    keySize: KeyProviderKeySize = defaultKeySize,
) : KeyProvider, KeyIndexObservable {

    // The native key ring is clamped this way (<= 0 -> default, > 256 -> 256) and wraps an
    // installed index by its size. Recorded indexes must be the slot actually written: senders
    // are stamped with them, and native doesn't wrap the stamp when looking it up. Native also
    // checks incoming frames against the size it was given, not the clamped one, so pass this.
    private val effectiveKeyRingSize: Int =
        if (keyRingSize <= 0) defaultKeyRingSize else minOf(keyRingSize, maxKeyRingSize)

    // Written from the app's thread, read on the RTC thread by E2EEManager.
    private val latestSetIndex = ConcurrentHashMap<String, Int>()

    @Volatile
    private var sharedKeyIndex: Int = 0

    private val keyIndexObservers = ConcurrentHashMap<Any, (String?, Int) -> Unit>()

    override val rtcKeyProvider: FrameCryptorKeyProvider = FrameCryptorFactory.createFrameCryptorKeyProvider(
        enableSharedKey,
        ratchetSalt.toByteArray(),
        ratchetWindowSize,
        uncryptedMagicBytes.toByteArray(),
        failureTolerance,
        effectiveKeyRingSize,
        discardFrameWhenCryptorNotReady,
        keyDerivationAlgorithm,
        keySize.bits,
    )

    /**
     * Installs the shared key at [keyIndex] and, on success, makes it the index
     * the local participant encrypts with; already-published tracks follow.
     *
     * Like the native key provider, an index past the key ring wraps to
     * `keyIndex % keyRingSize`. A `null` or negative [keyIndex] replaces the key in
     * the current shared slot without moving it.
     */
    override fun setSharedKey(key: String, keyIndex: Int?): Boolean {
        val installed = rtcKeyProvider.setSharedKey(sharedSlot(keyIndex), key.toByteArray())
        if (installed && keyIndex != null) {
            setSharedKeyIndex(keyIndex)
        }
        return installed
    }

    /**
     * Switches the local participant to encrypting with the shared key already
     * installed at [keyIndex], without installing a key; already-published tracks
     * follow. Until a key is installed there, outgoing media is dropped with
     * [E2EEState.MISSING_KEY].
     *
     * An index past the key ring wraps to `keyIndex % keyRingSize`, and a negative
     * one is ignored. Has no effect in per-participant mode; use [setKeyIndex].
     */
    fun setSharedKeyIndex(keyIndex: Int) {
        if (keyIndex < 0) {
            return
        }
        val slot = keyIndex % effectiveKeyRingSize
        sharedKeyIndex = slot
        notifyKeyIndexObservers(null, slot)
    }

    /**
     * Ratchets the shared key at [keyIndex], or at the current shared slot when
     * [keyIndex] is `null` or negative. An index past the key ring wraps as in
     * [setSharedKey].
     */
    override fun ratchetSharedKey(keyIndex: Int?): ByteArray {
        return rtcKeyProvider.ratchetSharedKey(sharedSlot(keyIndex))
    }

    // Native fans shared installs and ratchets out to every participant's key handler with
    // the index it was given, and each handler resolves -1 to its own current slot, which
    // differs per participant once a receiver has auto-ratcheted. So shared operations
    // never pass a negative index to native: it resolves to the recorded shared slot.
    // An index past the ring is wrapped here because native wraps only installs: a ratchet
    // finds no key there, then overwrites each participant's wrapped slot with an empty one.
    private fun sharedSlot(index: Int?): Int =
        if (index != null && index >= 0) index % effectiveKeyRingSize else sharedKeyIndex

    /**
     * Exports the shared key at [keyIndex], or at the current shared slot when
     * [keyIndex] is `null` or negative. An index past the key ring wraps as in
     * [setSharedKey].
     */
    override fun exportSharedKey(keyIndex: Int?): ByteArray {
        return rtcKeyProvider.exportSharedKey(sharedSlot(keyIndex))
    }

    /**
     * Set a key for a participant
     * @param key
     * @param participantId
     * @param keyIndex the index to install the key at, which becomes the participant's current
     * slot. `null` replaces the key in their current slot.
     */
    override fun setKey(key: String, participantId: String?, keyIndex: Int?) {
        if (enableSharedKey) {
            return
        }

        if (participantId == null) {
            LKLog.d { "Please provide valid participantId for non-SharedKey mode." }
            return
        }

        rtcKeyProvider.setKey(participantId, keyIndex ?: getLatestKeyIndex(participantId), key.toByteArray())

        // A negative index installs into native's current slot and doesn't move the
        // stamped index; setKeyIndex ignores it.
        if (keyIndex != null) {
            setKeyIndex(participantId, keyIndex)
        }
    }

    /**
     * Switches [participantId] to the key already installed for them at [keyIndex],
     * without installing a key. Pass the local participant's identity to change what
     * they encrypt with; already-published tracks follow. Until a key is installed
     * there, outgoing media is dropped with [E2EEState.MISSING_KEY]. A remote
     * participant's identity doesn't affect decryption, which reads the index from
     * each frame.
     *
     * An index past the key ring wraps to `keyIndex % keyRingSize`, and a negative
     * one is ignored. Has no effect in shared key mode; use [setSharedKeyIndex].
     */
    fun setKeyIndex(participantId: String, keyIndex: Int) {
        if (keyIndex < 0) {
            return
        }
        val slot = keyIndex % effectiveKeyRingSize
        latestSetIndex[participantId] = slot
        notifyKeyIndexObservers(participantId, slot)
    }

    /**
     * Ratchets [participantId]'s key at [keyIndex], or at their current slot when
     * [keyIndex] is `null`.
     */
    override fun ratchetKey(participantId: String, keyIndex: Int?): ByteArray {
        return rtcKeyProvider.ratchetKey(participantId, keyIndex ?: getLatestKeyIndex(participantId))
    }

    /**
     * Exports [participantId]'s key at [keyIndex], or at their current slot when
     * [keyIndex] is `null`.
     */
    override fun exportKey(participantId: String, keyIndex: Int?): ByteArray {
        return rtcKeyProvider.exportKey(participantId, keyIndex ?: getLatestKeyIndex(participantId))
    }

    override fun setSifTrailer(trailer: ByteArray) {
        rtcKeyProvider.setSifTrailer(trailer)
    }

    /**
     * The key index last set for [participantId] with [setKey] or [setKeyIndex], or
     * in shared key mode the one last set with [setSharedKey] or [setSharedKeyIndex].
     */
    override fun getLatestKeyIndex(participantId: String): Int {
        return if (enableSharedKey) sharedKeyIndex else latestSetIndex[participantId] ?: 0
    }

    override fun addKeyIndexObserver(owner: Any, observer: (participantId: String?, keyIndex: Int) -> Unit) {
        keyIndexObservers[owner] = observer
    }

    override fun removeKeyIndexObserver(owner: Any) {
        keyIndexObservers.remove(owner)
    }

    private fun notifyKeyIndexObservers(participantId: String?, keyIndex: Int) {
        keyIndexObservers.values.forEach { it(participantId, keyIndex) }
    }
}

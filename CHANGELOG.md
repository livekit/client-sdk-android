# client-sdk-android

## 2.33.0

### Minor Changes

- Add `fecProtection` to video publish options to choose how much FlexFEC a published video track without simulcast sends to the server, with the same modes and levels as subscriber FEC protection; it defaults to adaptive, and a simulcast track does not offer `flexfec-03` at all. - [#1086](https://github.com/livekit/client-sdk-android/pull/1086) ([@cloudwebrtc](https://github.com/cloudwebrtc))
- Add `RoomOptions.flexFec` (and `Room.flexFec`), on by default, to control FlexFEC per room: when on, published video without simulcast defaults to adaptive `fecProtection`, every subscribed video track requests adaptive FEC, `LocalTrackPublication.setFecProtection` changes a published track's protection at runtime, and requested subscriber protection is restored after a full reconnect; when off, `flexfec-03` is not negotiated in either direction. `LiveKit.enableFlexFec` now defaults to true. - [#1086](https://github.com/livekit/client-sdk-android/pull/1086) ([@cloudwebrtc](https://github.com/cloudwebrtc))
- Fix E2EE key rotation for tracks that are already published. They now switch to the new key after `setSharedKey(key, index)` or `setKey(key, localIdentity, index)`, instead of staying on the old one. - [#1042](https://github.com/livekit/client-sdk-android/pull/1042) ([@tangowhisky-dev](https://github.com/tangowhisky-dev))
  
  - Add `BaseKeyProvider.setSharedKeyIndex` and `BaseKeyProvider.setKeyIndex` to switch to a key that is already installed.
  - Add `KeyIndexObservable`, which a custom `KeyProvider` can implement so that published tracks follow its key changes.
  
  Behavior changes (apps that only use key index 0 with `BaseKeyProvider` are unaffected):
  
  - In shared key mode, sending now uses the last index passed to `setSharedKey`, where it previously always used index 0. If you preload several keys, install the active one last or select it with `setSharedKeyIndex`.
  - Setting, ratcheting or exporting a key without a key index now uses the current index instead of 0. Custom `KeyProvider`s receive `null` instead of 0 in this case.

### Patch Changes

- `BackupVideoCodec.simulcast = false` now publishes the backup codec as a single stream, which it previously ignored. - [#1086](https://github.com/livekit/client-sdk-android/pull/1086) ([@cloudwebrtc](https://github.com/cloudwebrtc))
- Fix a rare crash, and video occasionally starting at low quality, when publishing a video track. - [#821](https://github.com/livekit/client-sdk-android/pull/821) ([@adrian-niculescu](https://github.com/adrian-niculescu))
- Make `Room.connect` faster after `Room.prepareConnection`: the signal connection can reuse the connection that `prepareConnection` opened, and then skips the TCP and TLS handshakes. - [#1089](https://github.com/livekit/client-sdk-android/pull/1089) ([@pblazej](https://github.com/pblazej))
- Fix `publishData` failing when called as soon as the room connects in single peer connection mode. The call now waits for the data channel to open. - [#1097](https://github.com/livekit/client-sdk-android/pull/1097) ([@changt](https://github.com/changt))
- Fix a native crash that could happen when disconnecting from a room, or during a full reconnect, while the connection was still being set up or renegotiated. - [#1091](https://github.com/livekit/client-sdk-android/pull/1091) ([@Leen4k](https://github.com/Leen4k))
- Fix a room that could stay silent after joining: now and then, publishing a track right after connecting left the local track unpublished, and in single peer connection mode remote tracks unreceived, until the connection was restarted. - [#1097](https://github.com/livekit/client-sdk-android/pull/1097) ([@changt](https://github.com/changt))

## 2.32.0

### Minor Changes

- Add `LiveKit.enableFlexFec` to negotiate FlexFEC, and `RemoteTrackPublication.setFecProtection` to request FlexFEC repair packets from the server for a subscribed video track, with disabled, adaptive, fixed and minimum modes and low, medium and high levels. - [#1071](https://github.com/livekit/client-sdk-android/pull/1071) ([@cloudwebrtc](https://github.com/cloudwebrtc))
- Add frame metadata for video tracks. A publisher can send a capture timestamp, a frame ID and its own user data with each video frame, carried in a trailer after the encoded frame, and subscribers look them up by RTP timestamp. The format is the same as the JavaScript and Rust SDKs, so metadata works between them, with or without end-to-end encryption. - [#1073](https://github.com/livekit/client-sdk-android/pull/1073) ([@davidliu](https://github.com/davidliu))
  
  To publish, set `frameMetadata` on `VideoTrackPublishOptions` or `VideoTrackPublishDefaults`. By default the SDK sends the frame's capture time as wall-clock time and a per-track frame ID; supply your own values with `LocalVideoTrack.frameMetadataProvider`, or on the frames your video processor emits. To read them, call `RemoteVideoTrack.lookupFrameMetadata(frame.rtpTimestamp)` from a video sink. `TrackPublication.frameMetadataFeatures` lists the fields a track's publisher declared, as `FrameMetadataFeature` values. `FrameMetadata`, `FrameMetadataFeature`, `FrameMetadataProvider`, `frameMetadataProvider`, `frameMetadataFeatures` and `lookupFrameMetadata` are in beta and need an opt-in to `@Beta`; the publish options don't, so `copy()` on the publish option classes works as before. User data isn't encrypted under end-to-end encryption, so the server can read it.
  
  `E2EEManager.addPublishedTrack`, `addSubscribedTrack`, `removePublishedTrack` and `removeSubscribedTrack` are now internal. They were only meant for the SDK's own use.
  
  `LocalVideoTrack.restartTrack` now moves backup codec senders to the new track as well. Before, backup codec video stopped after a restart.
- `ConnectOptions.singlePeerConnection` now defaults to true, so a room publishes and receives on one peer connection. A server without the `/rtc/v1` signal path is still joined with a publisher and a subscriber. Pass `ConnectOptions(singlePeerConnection = false)` to always use the two peer connections. - [#1081](https://github.com/livekit/client-sdk-android/pull/1081) ([@changt](https://github.com/changt))

### Patch Changes

- Fix a crash that could happen when the room fully reconnects while a backup video codec is being published. - [#1073](https://github.com/livekit/client-sdk-android/pull/1073) ([@davidliu](https://github.com/davidliu))
- Fix data messages, data streams and RPCs being sent unencrypted when data channel encryption is enabled but no key is set for the current key index. Sending now fails instead. - [#1085](https://github.com/livekit/client-sdk-android/pull/1085) ([@davidliu](https://github.com/davidliu))
- Fix memory usage growing steadily for as long as a room stays connected. - [#1077](https://github.com/livekit/client-sdk-android/pull/1077) ([@davidliu](https://github.com/davidliu))
- Recover from brief signalling failures with a resume instead of a full reconnect, so published tracks and subscriptions survive more reconnects. Full reconnect is still used once the session can no longer be resumed. - [#1083](https://github.com/livekit/client-sdk-android/pull/1083) ([@xianshijing-lk](https://github.com/xianshijing-lk))
- Fix `IllegalStateException` from a published video track in single peer connection mode once a remote track has been received. Resolving the remote track read the peer connection's transceivers, which disposes the transceivers that local tracks hold, so unpublishing the video track or reading its stats threw. The media section of a received track is now taken from the track callback instead. - [#1082](https://github.com/livekit/client-sdk-android/pull/1082) ([@changt](https://github.com/changt))
- Update libwebrtc to 150.7871.08. It reports a received track again when a media section that is already receiving gains a stream, so the SDK no longer scans the receivers after each answer in single peer connection mode. - [#1078](https://github.com/livekit/client-sdk-android/pull/1078) ([@changt](https://github.com/changt))
  
  This version also drops encrypted frames that are too short to decrypt, keeps the H.264 PPS id readable in E2EE keyframes, and fixes a native observer leak in `FrameCryptor.setObserver`.
- Update libwebrtc to 150.7871.10. It adds the packet trailer transformer that frame metadata uses, and turns on DTLS post-quantum key exchange (X25519MLKEM768) by default. - [#1073](https://github.com/livekit/client-sdk-android/pull/1073) ([@davidliu](https://github.com/davidliu))
  
  This version also fixes a crash in the FlexFEC send stats for streams without a FlexFEC SSRC, and adds `usernameFragment` to `IceCandidate`.

## 2.31.0

### Minor Changes

- Add a `keySize` option to `BaseKeyProvider` (`KeyProviderKeySize.BITS_128` by default, or `BITS_256`) to derive AES-256-GCM frame keys for E2EE. All participants in a room must use the same size. Matches `KeyProviderOptions.keySize` in the JS and Swift SDKs. - [#1061](https://github.com/livekit/client-sdk-android/pull/1061) ([@netbrut](https://github.com/netbrut))

- Add `ConnectOptions.singlePeerConnection`, which joins through the `/rtc/v1` signal path and publishes and receives on one peer connection instead of a publisher and a subscriber. The client makes every offer; the server's media sections requirement adds receive-only transceivers, and the answer's mid-to-track mapping resolves received tracks. A server without `/rtc/v1` answers that handshake with 404, in which case the join retries on the legacy path with dual peer connections and later reconnects stay there. The option is off by default. - [#1066](https://github.com/livekit/client-sdk-android/pull/1066) ([@changt](https://github.com/changt))

### Patch Changes

- Expose `participantIdentity` on `RoomEvent.DataReceived`. The event's `participant` is nullable and is null whenever the sender is not in the room — data sent through the Server API, or by a participant that has already left. In that case the receiver had no way to tell who sent the data, because the engine dropped the identity before building the event: `onUserPacket` was handed only the inner `UserPacket`, while the authoritative identity lives on the enclosing `DataPacket`. - [#1046](https://github.com/livekit/client-sdk-android/pull/1046) ([@xianshijing-lk](https://github.com/xianshijing-lk))

  The internal engine listener now forwards that identity, and it is reported on every `DataReceived` event whether or not the sender resolves to a `RemoteParticipant`.

  This matches the JavaScript SDK (livekit/client-sdk-js#2092).

- `hasValidToken` now validates against its `date` parameter. Previously the parameter was ignored and the current time was always used. - [#1055](https://github.com/livekit/client-sdk-android/pull/1055) ([@davidliu](https://github.com/davidliu))

- Send track registration before creating the sender during fast publication, preserving overlap with server acceptance in both single and dual peer connection modes. - [#1074](https://github.com/livekit/client-sdk-android/pull/1074) ([@xianshijing-lk](https://github.com/xianshijing-lk))

- Add proportional jitter to the default reconnect delays. `DefaultReconnectPolicy` returned a fixed delay for each retry count, so every client disconnected by the same event — a server restart, a region failover, a dropped uplink — waited exactly 100ms, then 300ms, then 300ms, and so on, in lockstep. They retried as one herd and could keep re-synchronising across attempts. - [#1045](https://github.com/livekit/client-sdk-android/pull/1045) ([@xianshijing-lk](https://github.com/xianshijing-lk))

  Each delay is now scaled by a random factor between 0.5 and 1.5, spreading clients further apart with every retry. A first retry whose configured delay is zero instead draws from a fixed 0–500ms window, since there is no base delay to scale; a zero at any later index still means retry immediately.

  This matches the JavaScript SDK (livekit/client-sdk-js#2124).

- Fix not truncating outgoing `RpcError` messages to 256 bytes and data to 15 KB. - [#1044](https://github.com/livekit/client-sdk-android/pull/1044) ([@xianshijing-lk](https://github.com/xianshijing-lk))

- `performRpc` now fails as soon as the room disconnects, rather than staying suspended until its response timeout. - [#1067](https://github.com/livekit/client-sdk-android/pull/1067) ([@xianshijing-lk](https://github.com/xianshijing-lk))

  Room cleanup reports every remote participant as disconnected, which already rejected calls addressed to a participant the room knew about. A call to an identity that never appeared in the participant list — an agent that has not joined yet, say — was in no such loop, so it stayed pending for the full `responseTimeout` after the room had gone. The caller's coroutine is now resumed with `RECIPIENT_DISCONNECTED` instead.

  This matches the Rust SDK's `fail_all_pending` and the Swift SDK's `handleAllPendingDisconnected` (livekit/client-sdk-js#2251).

- Bundle the publisher offer with the `/rtc/v1` join request when connecting with `ConnectOptions.singlePeerConnection`. The publisher peer connection, its data channels and the first offer are created before the signal connection opens, and the server answers that offer right after the join response, which saves one offer/answer round trip on connect. - [#1070](https://github.com/livekit/client-sdk-android/pull/1070) ([@changt](https://github.com/changt))

- Negotiate Opus NACK on every audio section in single peer connection mode, including send-only offers created before any subscriptions, enabling retransmission of lost audio in both publish and subscribe directions when RED is disabled, such as with end-to-end encryption. Accept server-offered Opus NACK in dual peer connection subscriber answers, with fallback if the modified answer is rejected. - [#1072](https://github.com/livekit/client-sdk-android/pull/1072) ([@xianshijing-lk](https://github.com/xianshijing-lk))

- Fix caching token source incorrectly calculating the expiration. It now treats a token within the tolerance (default: 60 seconds) as already expired and fetches a fresh one, instead of keeping it past its expiry. - [#1055](https://github.com/livekit/client-sdk-android/pull/1055) ([@davidliu](https://github.com/davidliu))

- Move RTCEngine's peer connections behind an internal `Transport` interface. `DualPeerConnectionTransport` implements it for the existing publisher and subscriber peer connection pair and owns the decisions that depend on that arrangement: ICE candidate routing, answering server offers, which peer connections a resume waits on, and the sync state descriptions. No behavior changes. - [#1064](https://github.com/livekit/client-sdk-android/pull/1064) ([@changt](https://github.com/changt))

- Fix long RPC error messages and data sometimes ending in a garbled character when truncated in the middle of an emoji or similar character. - [#1044](https://github.com/livekit/client-sdk-android/pull/1044) ([@xianshijing-lk](https://github.com/xianshijing-lk))

## 2.30.0

### Minor Changes

- Data streams v2: Data streams are now backed by the shared Rust core (`livekit-ffi`), which adds the v2 wire format: a small, known-size payload is sent as a single packet with the content inline in the header, and payloads can be `deflate-raw` compressed. Both are negotiated per recipient, so rooms with older peers keep working. - [#1052](https://github.com/livekit/client-sdk-android/pull/1052) ([@xianshijing-lk](https://github.com/xianshijing-lk))

  - `ConnectOptions.clientProtocol` now defaults to `ClientProtocolVersion.DATA_STREAM_V2`.
  - New `ClientCapability` enum and `Participant.capabilities`, mirroring the capabilities each peer's client advertises.
  - New `RoomOptions.dataStreamOptions` / `Room.dataStreamOptions`, with `DataStreamOptions.maxPayloadByteLength` to cap the size of a reassembled incoming payload.
  - New `compress` flag on `StreamTextOptions` and `StreamBytesOptions` (default `true`). Only applies to whole-payload sends such as `sendText`/`sendBytes`; incremental streams are never compressed.
  - New `OutgoingDataStreamManager.sendBytes` convenience for sending a whole byte array.
  - New `StreamException` types: `HeaderTooLargeException` and `PayloadTooLargeException` (both subclasses of `LengthExceededException`), and `InternalException`. `TerminatedException` gains a `reason`. An exhaustive `when` over `StreamException` needs a branch for the new cases.
  - Incoming streams are held to the encryption type their header arrived with; a mismatching chunk or trailer fails the reader with `EncryptionTypeMismatch`.

### Patch Changes

- Fix a crash when a participant's `lk.agent.inputs` or `lk.agent.outputs` attribute is not a valid JSON array. The attribute is now logged as a warning and the participant's agent attributes are left unchanged. - [#1053](https://github.com/livekit/client-sdk-android/pull/1053) ([@1egoman](https://github.com/1egoman))

- Fix crashes when a data channel packet, a decrypted end-to-end encrypted payload, or a signal message cannot be parsed. The message is now logged and dropped. - [#1054](https://github.com/livekit/client-sdk-android/pull/1054) ([@1egoman](https://github.com/1egoman))

- Update protocol to v1.53.1 - [#1049](https://github.com/livekit/client-sdk-android/pull/1049) ([@changt](https://github.com/changt))

- Validate region URLs before failing over to them. Regions returned by `/settings/regions` or reported by the server were previously used as-is. Each URL must now name a LiveKit Cloud host and use an encrypted scheme (`wss`/`https`); entries that do not are logged and dropped. - [#1052](https://github.com/livekit/client-sdk-android/pull/1052) ([@xianshijing-lk](https://github.com/xianshijing-lk))

## 2.29.2

### Patch Changes

- Keep dynacast-paused simulcast layers paused across publisher renegotiations. Previously a paused layer started to upload again after any renegotiation of the publisher connection. Publishing a track, unpublishing one, a codec change, and an ICE restart all caused this. With servers before v1.13.8, the layer stayed on until the next subscribed-quality change. Newer servers restate the pause a few seconds after the answer (livekit/livekit#4907), so there it stayed on for that window. - [#1037](https://github.com/livekit/client-sdk-android/pull/1037) ([@lukasIO](https://github.com/lukasIO))

  The server's answer to a publisher offer no longer carries the RFC 8853 pause markers. Applying that answer re-enables every layer the client paused. Directly after it applies a publisher answer, the SDK now re-applies the last known subscribed codecs.

  One frame per layer can still escape, because the encoders restart during the apply. This matches the JavaScript and Rust SDKs.

- Update libwebrtc to 150.7871.04, which removes the AAA Certificate Services root from the TURN/TLS trust anchors so certificates from the compromised eMudhra intermediates are rejected. - [#1043](https://github.com/livekit/client-sdk-android/pull/1043) ([@erikhortsch](https://github.com/erikhortsch))

  This version also passes the TLS hostname to the Android platform certificate verifier, so the fallback to the OS trust store no longer fails when the app's `network_security_config` has a `domain-config`.

## 2.29.1

### Patch Changes

- Fix region failover being skipped on later connects after a failed attempt - [#1027](https://github.com/livekit/client-sdk-android/pull/1027) ([@xianshijing-lk](https://github.com/xianshijing-lk))

- Scale the `x-google-start-bitrate` hint by connection setup time: the 1 Mbps camera cap now applies to connections that set up within 1.5 s and ramps linearly down to 300 kbps at 3.5 s or slower; screen share stays uncapped. - [#1031](https://github.com/livekit/client-sdk-android/pull/1031) ([@changt](https://github.com/changt))

- Seed the bandwidth estimator with `x-google-start-bitrate` for all video codecs, not just SVC, so published video reaches its target quality in the first second or two instead of ramping from ~300 kbps over 5-15 seconds. The hint is 90% of the track's target bitrate, capped at 1 Mbps for camera tracks (screen shares are exempt, since they are published at high bitrates for text legibility) and skipped below a 300 kbps target, where seeding high costs more than it gains. - [#973](https://github.com/livekit/client-sdk-android/pull/973) ([@xianshijing-lk](https://github.com/xianshijing-lk))

  Because libwebrtc applies these codec fmtp parameters to the whole peer connection rather than the m-section carrying them, the SDK now writes a single connection-level value to every video m-section, once per publisher connection. Re-seeding a converged estimator is avoided: the value persists in libwebrtc's bitrate configurator and is automatically re-applied on network route changes, and a full reconnect builds a new peer connection and seeds it again.

  **Behavior change:** the SDK no longer writes `x-google-max-bitrate` into SDP. That value was promoted to a ceiling on total send bandwidth for the entire connection, so a camera publication could throttle a concurrent screen share. Per-track and per-layer limits continue to be enforced through `RtpParameters.Encoding.maxBitrateBps`, which is correctly scoped per encoding. Applications that relied on the SDP value as a connection-wide cap should set encoding bitrates instead. This matches client-sdk-js and the Rust SDK, neither of which writes it.

  `TrackBitrateInfo` and `TrackBitrateInfoKey` are now `internal`. They were never intended as public API (both were `@suppress`ed and only reachable through a `@VisibleForTesting` helper) and were public only to be visible from the test module, which is no longer necessary.

- Update libwebrtc to 150.7871.01 and turn on WARP (draft-uberti-tsvwg-warp) by default. - [#1028](https://github.com/livekit/client-sdk-android/pull/1028) ([@cloudwebrtc](https://github.com/cloudwebrtc))

  Two connection-setup accelerations are now enabled out of the box: the `WebRTC-IceHandshakeDtls`
  field trial, which carries the DTLS handshake inside the ICE STUN binding exchange so DTLS and ICE
  negotiate in parallel, and `RTCConfiguration.enableSctpSnap`, which puts the SCTP INIT parameters
  in the SDP so a data channel skips SCTP's cookie exchange. Both are negotiated with the server and
  fall back to the plain DTLS/SCTP setup when it doesn't support them.

## 2.29.0

### Minor Changes

- Add data tracks, a named channel for streaming structured frames to a room. - [#1004](https://github.com/livekit/client-sdk-android/pull/1004) ([@davidliu](https://github.com/davidliu))

  Publish with `LocalParticipant.publishDataTrack` (or `withDataTrack` to scope a publication to a
  block), then push frames with `LocalDataTrack.tryPush` or `send`. Subscribers find published tracks
  through `RemoteParticipant.dataTracks` or the new `RoomEvent.DataTrackPublished` /
  `DataTrackUnpublished` events, and call `RemoteDataTrack.subscribe` for a `DataTrackStream` of
  incoming frames.

  Frame formats are declared through `DataTrackPublishOptions` using `DataTrackFrameEncoding`
  (protobuf, flatbuffer, CDR, ROS 1, CBOR, msgpack, JSON), and schema definitions can be shared
  with `LocalParticipant.defineSchema` / `getSchema`. Frames are end-to-end encrypted when E2EE
  is enabled on the room.

  This adds a dependency on `io.livekit:livekit-uniffi-android`, containing the shared Rust core also
  used by the other native SDKs.

### Patch Changes

- Fixed `DataTrackStream.flow` sometimes completing without delivering the frames that arrived just before the stream ended. - [#1025](https://github.com/livekit/client-sdk-android/pull/1025) ([@adrian-niculescu](https://github.com/adrian-niculescu))

- Fix crash when a duplicate SubscribedQualityUpdate requests a backup codec that is already added. addSimulcastTrack now skips the duplicate instead of throwing IllegalStateException ("VP8 already added!"), matching the JS SDK behavior. - [#1010](https://github.com/livekit/client-sdk-android/pull/1010) ([@davibittencourtome](https://github.com/davibittencourtome))

- Fixed data tracks failing to load in apps minified with R8. - [#1023](https://github.com/livekit/client-sdk-android/pull/1023) ([@adrian-niculescu](https://github.com/adrian-niculescu))

## 2.28.2

### Patch Changes

- Update liwebrtc to 144.7559.14 - [#1011](https://github.com/livekit/client-sdk-android/pull/1011) ([@davidliu](https://github.com/davidliu))

## 2.28.1

### Patch Changes

- Bumped protobuf-javalite to 3.25.9, which fixes the unbounded parser recursion reported as CVE-2024-7254. - [#1002](https://github.com/livekit/client-sdk-android/pull/1002) ([@adrian-niculescu](https://github.com/adrian-niculescu))

- Fix CachingTokenSource treating a JWT with no exp as still valid, so a token that never expires stays cached forever. Require exp; keep nbf optional. - [#1008](https://github.com/livekit/client-sdk-android/pull/1008) ([@SashaMIT](https://github.com/SashaMIT))

## 2.28.0

### Minor Changes

- Add `TokenSource.fromDevelopmentTokenServer`, the new name for the now-deprecated `TokenSource.fromSandboxTokenServer` (`SandboxTokenServerOptions` is likewise deprecated in favor of `DevelopmentTokenServerOptions`) - [#994](https://github.com/livekit/client-sdk-android/pull/994) ([@MaxHeimbrock](https://github.com/MaxHeimbrock))

### Patch Changes

- Use source-specific default video degradation preferences: camera tracks default to maintaining framerate, screen share tracks default to maintaining resolution, and other video sources default to balanced. This matches client-sdk-js. Video tracks published with an explicit `source` other than camera or screen share now use balanced rather than WebRTC's implicit choice; set `degradationPreference` on the publish options to override. - [#991](https://github.com/livekit/client-sdk-android/pull/991) ([@xianshijing-lk](https://github.com/xianshijing-lk))

  The resolved preference is now also applied to the backup codec's sender. Previously only the primary encoder was configured and the backup encoder let libwebrtc derive a preference implicitly, so the two encoders could adapt along different axes off the same video source.

- Add SDK size documentation to README explaining multi-architecture native libraries and how to measure actual size impact - [#981](https://github.com/livekit/client-sdk-android/pull/981) ([@xianshijing-lk](https://github.com/xianshijing-lk))

- Fix `ScreenAudioCapturer` crashing the audio thread when its `MediaProjection` is revoked (for example via the system "stop sharing" chip) before the first microphone buffer arrives. `initAudioRecord` now returns false when the `AudioRecord` cannot be created instead of throwing inside WebRTC's audio record thread, where an unhandled exception kills the process; only `startRecording()` was guarded before. `AudioRecord.read` failures are also handled now: the return value was ignored, so once the projection died the buffer's stale contents (the last captured frame) were mixed into the microphone track on every callback, an audible loop until the callback was detached. On a read error the capturer releases its `AudioRecord` and degrades to mic-only audio. - [#982](https://github.com/livekit/client-sdk-android/pull/982) ([@adrian-niculescu](https://github.com/adrian-niculescu))

  `releaseAudioResources` is also safe to call while `initAudioRecord` is still running. It runs on the app's thread while init runs on the audio record thread, and it used to observe a null `audioRecord` and do nothing, so the recorder that init went on to publish stayed running until finalization. Leaked recorders hold the playback capture input open, and later capture attempts fail once enough of them accumulate.

- Fix `ScreenCaptureService` staying bound when screen share setup is cancelled. `ScreenCaptureConnection` recorded a binding only once `onServiceConnected` arrived, so a coroutine cancelled before `connect()` returned left the `ServiceConnection` registered, and `BIND_AUTO_CREATE` kept the service alive for the lifetime of the context. `LocalParticipant.setScreenShareEnabled` awaits the bind internally and abandons the track it just created if cancelled, so nothing reached `stop()` on that path. A cancelled connect now releases the binding itself once no caller is left waiting on it, and `stop()` unbinds on the same wider condition. Callers stay tracked until `connect()` actually returns, so a cancellation landing after the service connected but before the caller resumed releases the binding too. This also covers the documented case where `bindService` leaves a connection registered while reporting failure or throwing. - [#983](https://github.com/livekit/client-sdk-android/pull/983) ([@adrian-niculescu](https://github.com/adrian-niculescu))

  Two paths that could leave `connect()` suspended forever are fixed as well. `stop()` racing a connect no longer strands the caller, since requesting the bind and registering the waiter now happen under one lock, and a failed `bindService` no longer leaves the state claiming a bind is in flight for the next caller to wait on.

- Fixed setTrackEnabled leaking track resources when cancelled before the track is published, including the sender negotiated for a failed publish, and LocalScreencastVideoTrack leaking its SurfaceTextureHelper on dispose. - [#986](https://github.com/livekit/client-sdk-android/pull/986) ([@adrian-niculescu](https://github.com/adrian-niculescu))

- Fix silent mic race between Room.connect audio publish and setMicrophoneEnabled - [#988](https://github.com/livekit/client-sdk-android/pull/988) ([@MaxHeimbrock](https://github.com/MaxHeimbrock))

- Fix custom RTCConfigurations not picking up server-provided ice servers when user-provided list is empty - [#993](https://github.com/livekit/client-sdk-android/pull/993) ([@davidliu](https://github.com/davidliu))

- Fix: only latch WebRTC initialization after PeerConnectionFactory.initialize succeeds, so a failed native library load stays retryable and surfaces as a catchable exception instead of poisoning the process and crashing on the next LiveKit.create() call. - [#992](https://github.com/livekit/client-sdk-android/pull/992) ([@shivanshu877](https://github.com/shivanshu877))

## 2.27.0

### Minor Changes

- Add `LocalAudioTrack.applyOptions`, which allows updating the audio track options on the fly. - [#974](https://github.com/livekit/client-sdk-android/pull/974) ([@davidliu](https://github.com/davidliu))

### Patch Changes

- Fix custom LocalAudioTrackOptions not applying correctly - [#974](https://github.com/livekit/client-sdk-android/pull/974) ([@davidliu](https://github.com/davidliu))

- Properly update the server info after reconnect - [#962](https://github.com/livekit/client-sdk-android/pull/962) ([@davidliu](https://github.com/davidliu))

- Scoped the protobuf consumer keep rule to the SDK's generated messages and the well-known types they embed, instead of every GeneratedMessageLite subclass in the consuming app. - [#975](https://github.com/livekit/client-sdk-android/pull/975) ([@adrian-niculescu](https://github.com/adrian-niculescu))

- Fix native memory leaks on video track publish/unpublish cycles (#521). `LocalVideoTrack.dispose()` now disposes its backing `VideoSource`, which was previously left undisposed and leaked for the lifetime of the process (only the track and capturer were released). Unpublishing a video track now also stops its `RtpTransceiver`, along with any extra transceivers added for backup codecs; since a new transceiver is created on every publish, removing the track from its sender alone left them retained until the connection closed. - [#971](https://github.com/livekit/client-sdk-android/pull/971) ([@adrian-niculescu](https://github.com/adrian-niculescu))

## 2.26.1

### Patch Changes

- Fix audio output getting stuck on the earpiece after reconnecting on a reused `Room` (Android 12+). `AudioSwitchHandler.stop()` now clears its `audioSwitch` reference synchronously (and the field is `@Volatile`) so a subsequent `start()` reliably observes the teardown and re-creates the switch, instead of racing the posted teardown runnable and reusing a stale, already-stopped switch. - [#967](https://github.com/livekit/client-sdk-android/pull/967) ([@YashJainSC](https://github.com/YashJainSC))

- Emit `TrackSubscriptionFailed` events through `Room` and `RemoteParticipant` when the server detects a subscription failure - [#959](https://github.com/livekit/client-sdk-android/pull/959) ([@davidliu](https://github.com/davidliu))

- Clarified documentation regarding data stream receivers and errors - [#965](https://github.com/livekit/client-sdk-android/pull/965) ([@davidliu](https://github.com/davidliu))

## 2.26.0

### Minor Changes

- Allow customizing `maxRoundTripLatency` on `LocalParticipant.performRpc` for high-latency networks - [#953](https://github.com/livekit/client-sdk-android/pull/953) ([@1egoman](https://github.com/1egoman))

- Add support for RPC V2 - [#946](https://github.com/livekit/client-sdk-android/pull/946) ([@1egoman](https://github.com/1egoman))

### Patch Changes

- Change proguard rule for protobufs to official recommended rule, allowing unused protobuf classes to be removed with minification - [#946](https://github.com/livekit/client-sdk-android/pull/946) ([@1egoman](https://github.com/1egoman))

- Increased max data packet size for `LocalParticipant.publishData` to 65535 bytes (64KB - 1) - [#948](https://github.com/livekit/client-sdk-android/pull/948) ([@1egoman](https://github.com/1egoman))

## 2.25.3

### Patch Changes

- docs(audio): clarify that `AudioSwitchHandler.selectDevice()` is sticky and overrides `preferredDeviceList`. Document that callers who only need a different priority order should set `preferredDeviceList` instead, and that `selectDevice(null)` clears a sticky selection. - [#941](https://github.com/livekit/client-sdk-android/pull/941) ([@daxiondi](https://github.com/daxiondi))

- Update libwebrtc to 144.7559.05 - [#936](https://github.com/livekit/client-sdk-android/pull/936) ([@davidliu](https://github.com/davidliu))

- fix: resume joinContinuation when LEAVE received during reconnect handshake to avoid reconnection loop hanging issue - [#934](https://github.com/livekit/client-sdk-android/pull/934) ([@YashJainSC](https://github.com/YashJainSC))

- Fixed silent loss of reliable data when DataChannel.send returned false and when buffered items were replayed across multiple resumes. - [#921](https://github.com/livekit/client-sdk-android/pull/921) ([@adrian-niculescu](https://github.com/adrian-niculescu))

- Fix byte streams not sending the name of the bytestream - [#939](https://github.com/livekit/client-sdk-android/pull/939) ([@davidliu](https://github.com/davidliu))

- Update AudioSwitch to handle potential exception when unregistering audio device listeners - [#944](https://github.com/livekit/client-sdk-android/pull/944) ([@davidliu](https://github.com/davidliu))

## 2.25.2

### Patch Changes

- Fix Room.connect not properly throwing ConnectException for websocket connection failures during Room.join() - [#926](https://github.com/livekit/client-sdk-android/pull/926) ([@davidliu](https://github.com/davidliu))

- Fix reconnect potentially getting cancelled by websocket failure - [#926](https://github.com/livekit/client-sdk-android/pull/926) ([@davidliu](https://github.com/davidliu))

- Fixed RTCEngine.addTrack leaking pendingTrackResolvers entries on timeout or caller cancellation, which previously caused subsequent publishes of the same track to fail with DuplicateTrackException until the connection was torn down. - [#920](https://github.com/livekit/client-sdk-android/pull/920) ([@adrian-niculescu](https://github.com/adrian-niculescu))

- Fix exception when resending data channel messages after a resume - [#923](https://github.com/livekit/client-sdk-android/pull/923) ([@davidliu](https://github.com/davidliu))

## 2.25.1

### Patch Changes

- Add convenience constructor to E2EEOptions for shared key encryption - [#917](https://github.com/livekit/client-sdk-android/pull/917) ([@davidliu](https://github.com/davidliu))

## 2.25.0

### Minor Changes

- AudioOptions: Added disableAudioPrewarming flag - [#912](https://github.com/livekit/client-sdk-android/pull/912) ([@davidliu](https://github.com/davidliu))

### Patch Changes

- Fix potential leak for StreamSender caused by exceptions - [#913](https://github.com/livekit/client-sdk-android/pull/913) ([@davidliu](https://github.com/davidliu))

- Update audio handling to use AudioManager communication device APIs on S and above - [#910](https://github.com/livekit/client-sdk-android/pull/910) ([@davidliu](https://github.com/davidliu))

- Rethrow cancellation exceptions for coroutines - [#913](https://github.com/livekit/client-sdk-android/pull/913) ([@davidliu](https://github.com/davidliu))

- Implement changing preferred audio device list on AudioSwitchHandler mid-call - [#910](https://github.com/livekit/client-sdk-android/pull/910) ([@davidliu](https://github.com/davidliu))

## 2.24.1

### Patch Changes

- Fix LocalParticipant.publishData throwing exception for packets over 15KB - [#902](https://github.com/livekit/client-sdk-android/pull/902) ([@xianshijing-lk](https://github.com/xianshijing-lk))

## 2.24.0

### Minor Changes

- Add setting custom reconnect policy - [#894](https://github.com/livekit/client-sdk-android/pull/894) ([@davidliu](https://github.com/davidliu))

- Update libwebrtc to m144 - [#886](https://github.com/livekit/client-sdk-android/pull/886) ([@davidliu](https://github.com/davidliu))

### Patch Changes

- Fix resume not working sometimes after connection loss/gain - [#894](https://github.com/livekit/client-sdk-android/pull/894) ([@davidliu](https://github.com/davidliu))

- Fix transcription attributes not converting correctly - [#889](https://github.com/livekit/client-sdk-android/pull/889) ([@davidliu](https://github.com/davidliu))

- Specifically keep native libwebrtc methods from being obfuscated - [#893](https://github.com/livekit/client-sdk-android/pull/893) ([@davidliu](https://github.com/davidliu))

- Properly cancel jobs awaiting on DataChannel low buffer instead of completing on dispose - [#897](https://github.com/livekit/client-sdk-android/pull/897) ([@davidliu](https://github.com/davidliu))

- Fix exception not being caught when using LocalParticipant.publishData - [#897](https://github.com/livekit/client-sdk-android/pull/897) ([@davidliu](https://github.com/davidliu))

## 2.23.5

### Patch Changes

- Fix not detecting server supported video codecs correctly - [#876](https://github.com/livekit/client-sdk-android/pull/876) ([@davidliu](https://github.com/davidliu))

- Remove Timber from dependencies - [#874](https://github.com/livekit/client-sdk-android/pull/874) ([@davidliu](https://github.com/davidliu))

## 2.23.4

### Patch Changes

- Make selfie segmenter work better - [#861](https://github.com/livekit/client-sdk-android/pull/861) ([@Deneath](https://github.com/Deneath))

- Ensure child jobs are cleaned up on ICE reconnect timeout - [#870](https://github.com/livekit/client-sdk-android/pull/870) ([@davidliu](https://github.com/davidliu))

- Cancel websocket when join coroutine is cancelled - [#871](https://github.com/livekit/client-sdk-android/pull/871) ([@davidliu](https://github.com/davidliu))

- Concurrency fixes for SignalClient connection - [#871](https://github.com/livekit/client-sdk-android/pull/871) ([@davidliu](https://github.com/davidliu))

## 2.23.3

### Patch Changes

- Optimised connection params building - [#852](https://github.com/livekit/client-sdk-android/pull/852) ([@pulakdp](https://github.com/pulakdp))

- Fixed ScreenCaptureConnection suspending forever when bindService fails and crashing when resuming canceled continuations. - [#838](https://github.com/livekit/client-sdk-android/pull/838) ([@adrian-niculescu](https://github.com/adrian-niculescu))

- Migrate from Klaxon decoding to kotlinx-serialization for AgentAttribute deserialization - [#851](https://github.com/livekit/client-sdk-android/pull/851) ([@davidliu](https://github.com/davidliu))

- perf: Skip Klaxon parsing for empty agent attribute maps - [#849](https://github.com/livekit/client-sdk-android/pull/849) ([@YashJainSC](https://github.com/YashJainSC))

## 2.23.2

### Patch Changes

- Fix exception when parsing AgentAttribute inputs and outputs - [#847](https://github.com/livekit/client-sdk-android/pull/847) ([@davidliu](https://github.com/davidliu))

- Properly reset network callback manager after disconnect - [#841](https://github.com/livekit/client-sdk-android/pull/841) ([@davidliu](https://github.com/davidliu))

- Fixed audio focus not being abandoned on pre-O devices due to mismatched listener instance. - [#837](https://github.com/livekit/client-sdk-android/pull/837) ([@adrian-niculescu](https://github.com/adrian-niculescu))

- Fixed file descriptor leak in ByteStreamSender where Source was not closed after reading. - [#839](https://github.com/livekit/client-sdk-android/pull/839) ([@adrian-niculescu](https://github.com/adrian-niculescu))

- Fixed data race in `CameraEventsDispatchHandler` by using `CopyOnWriteArraySet` for thread-safe iteration. - [#822](https://github.com/livekit/client-sdk-android/pull/822) ([@adrian-niculescu](https://github.com/adrian-niculescu))

- Fixed Room getting stuck in CONNECTING state after failed connect attempts. - [#836](https://github.com/livekit/client-sdk-android/pull/836) ([@adrian-niculescu](https://github.com/adrian-niculescu))

- Fix thread visibility issues in SignalClient that could cause messages to be silently dropped. - [#819](https://github.com/livekit/client-sdk-android/pull/819) ([@adrian-niculescu](https://github.com/adrian-niculescu))

- Fix race condition when sending sync state before tracks are subscribed - [#831](https://github.com/livekit/client-sdk-android/pull/831) ([@davidliu](https://github.com/davidliu))

- Don't throw on invalid values for Agent enum types - [#847](https://github.com/livekit/client-sdk-android/pull/847) ([@davidliu](https://github.com/davidliu))

- Add overload for TokenSource.fromEndpoint that accepts a string for the url - [#844](https://github.com/livekit/client-sdk-android/pull/844) ([@davidliu](https://github.com/davidliu))

- Fixed screen sharing with VP9/AV1 codecs - [#828](https://github.com/livekit/client-sdk-android/pull/828) ([@pblazej](https://github.com/pblazej))

- Proguard rule optimizations - [#803](https://github.com/livekit/client-sdk-android/pull/803) ([@davidliu](https://github.com/davidliu))

## 2.23.1

### Patch Changes

- Fixed non-local return in `onConnectionQuality` that caused lost connection quality updates for remaining participants when one participant was not found in the list. - [#817](https://github.com/livekit/client-sdk-android/pull/817) ([@adrian-niculescu](https://github.com/adrian-niculescu))

- Fixed impossible empty streams check in Room.onAddTrack that could crash if WebRTC called onAddTrack with an empty streams array. - [#816](https://github.com/livekit/client-sdk-android/pull/816) ([@adrian-niculescu](https://github.com/adrian-niculescu))

- Improve thread-safety and reconnection reliability for hasPublished flag. - [#814](https://github.com/livekit/client-sdk-android/pull/814) ([@adrian-niculescu](https://github.com/adrian-niculescu))

- Fixed `ConcurrentModificationException` in `LocalAudioTrack.dispose()` when sinks are registered. - [#820](https://github.com/livekit/client-sdk-android/pull/820) ([@adrian-niculescu](https://github.com/adrian-niculescu))

- Fix LocalParticipant jobs map clean-up when unpublishing tracks. - [#807](https://github.com/livekit/client-sdk-android/pull/807) ([@adrian-niculescu](https://github.com/adrian-niculescu))

- Fixed PeerConnectionTransport coroutine scope not being cancelled on close. - [#818](https://github.com/livekit/client-sdk-android/pull/818) ([@adrian-niculescu](https://github.com/adrian-niculescu))

- Improve reconnection reliability by hardening state flags and synchronizing data channel receive state. - [#806](https://github.com/livekit/client-sdk-android/pull/806) ([@adrian-niculescu](https://github.com/adrian-niculescu))

- Remove reference to internal OkHttp method - [#811](https://github.com/livekit/client-sdk-android/pull/811) ([@davidliu](https://github.com/davidliu))

- Increase RTC negotiation reliability by dropping outdated sdp answers and forwarding offer ids - [#813](https://github.com/livekit/client-sdk-android/pull/813) ([@davidliu](https://github.com/davidliu))

- Fixed ProGuard/R8 minification crash in release builds when using AgentAttributes. Added @Keep annotations to Klaxon-based data classes and updated ProGuard rules to prevent obfuscation of reflection-based JSON parsing classes. #808 - [#809](https://github.com/livekit/client-sdk-android/pull/809) ([@adrian-niculescu](https://github.com/adrian-niculescu))

- Update WebRTC-SDK to 137.7151.05. - [#824](https://github.com/livekit/client-sdk-android/pull/824) ([@davidliu](https://github.com/davidliu))

  - Fixes echo cancellation and noise suppression failing to enable.
  - Fixes microphone not shutting off when muted.

## 2.23.0

### Minor Changes

- Change TokenSource.fetch methods to return Result<TokenSourceResponse> to explicitly handle exceptions - [#802](https://github.com/livekit/client-sdk-android/pull/802) ([@davidliu](https://github.com/davidliu))

- Add support for multiple listeners on AudioSwitchHandler - [#802](https://github.com/livekit/client-sdk-android/pull/802) ([@davidliu](https://github.com/davidliu))

- Rename AgentState to AgentSdkState - [#802](https://github.com/livekit/client-sdk-android/pull/802) ([@davidliu](https://github.com/davidliu))

- Deprecate Room.withPreconnectAudio method. - [#802](https://github.com/livekit/client-sdk-android/pull/802) ([@davidliu](https://github.com/davidliu))

  - Set AudioTrackPublishDefaults.preconnect = true on the RoomOptions instead to use the preconnect buffer.

- Expose agentAttributes as a value on Participant - [#802](https://github.com/livekit/client-sdk-android/pull/802) ([@davidliu](https://github.com/davidliu))

- Expose the server info of the currently connected server on Room - [#802](https://github.com/livekit/client-sdk-android/pull/802) ([@davidliu](https://github.com/davidliu))

### Patch Changes

- Fix crash when cleaning up local participant - [#802](https://github.com/livekit/client-sdk-android/pull/802) ([@davidliu](https://github.com/davidliu))

- Fix crash when creating audio track for communication mode workaround - [#805](https://github.com/livekit/client-sdk-android/pull/805) ([@davidliu](https://github.com/davidliu))

## 2.22.1

### Patch Changes

- Fixed camera indicator remaining on after network disconnection by disposing orphaned tracks from failed reconnection attempts (#296) - [#798](https://github.com/livekit/client-sdk-android/pull/798) ([@adrian-niculescu](https://github.com/adrian-niculescu))

## 2.22.0

### Minor Changes

- Extract CameraXProvider and expose it. - [#754](https://github.com/livekit/client-sdk-android/pull/754) ([@KasemJaffer](https://github.com/KasemJaffer))

### Patch Changes

- Fix camera lookup to check physicalId - [#792](https://github.com/livekit/client-sdk-android/pull/792) ([@KasemJaffer](https://github.com/KasemJaffer))

## 2.21.1

### Patch Changes

- #721 Fixed publisher negotiation race condition causing ICE timeouts. - [#789](https://github.com/livekit/client-sdk-android/pull/789) ([@adrian-niculescu](https://github.com/adrian-niculescu))

## 2.21.0

### Minor Changes

- End to end encryption for data channels option - [#762](https://github.com/livekit/client-sdk-android/pull/762) ([@davidliu](https://github.com/davidliu))

  - Added EncryptionType fields to DataReceived events and StreamInfo objects to indicate the
    encryption status.

- Add TokenSource implementation for use with token servers - [#769](https://github.com/livekit/client-sdk-android/pull/769) ([@davidliu](https://github.com/davidliu))

### Patch Changes

- Increase RPC method max roundtrip time to 7s - [#775](https://github.com/livekit/client-sdk-android/pull/775) ([@davidliu](https://github.com/davidliu))

## 2.20.3

### Patch Changes

- Switch to using header based auth bearer token - [#770](https://github.com/livekit/client-sdk-android/pull/770) ([@davidliu](https://github.com/davidliu))

## 2.20.2

### Patch Changes

- Remove unneeded suspend modifier from registerRpcMethod - [#757](https://github.com/livekit/client-sdk-android/pull/757) ([@davidliu](https://github.com/davidliu))

- Fix crash when publishing disposed tracks - [#758](https://github.com/livekit/client-sdk-android/pull/758) ([@davidliu](https://github.com/davidliu))

- Fix race condition when releasing Room object - [#756](https://github.com/livekit/client-sdk-android/pull/756) ([@davidliu](https://github.com/davidliu))

- Fix VirtualBackgroundVideoProcessor not responding to changes in backgroundImage - [#752](https://github.com/livekit/client-sdk-android/pull/752) ([@davidliu](https://github.com/davidliu))

- Ensure room is disconnected before releasing resources - [#756](https://github.com/livekit/client-sdk-android/pull/756) ([@davidliu](https://github.com/davidliu))

## 2.20.1

### Patch Changes

- Fix crash caused by extra simulcast layers equal to original resolution - [#749](https://github.com/livekit/client-sdk-android/pull/749) ([@davidliu](https://github.com/davidliu))

- Wrap exceptions thrown in sendText and sendFile into Result - [#749](https://github.com/livekit/client-sdk-android/pull/749) ([@davidliu](https://github.com/davidliu))

## 2.20.0

### Minor Changes

- Update libwebrtc to 137.7151.03 - [#742](https://github.com/livekit/client-sdk-android/pull/742) ([@davidliu](https://github.com/davidliu))

- Return streamInfo from datastream send helper methods - [#741](https://github.com/livekit/client-sdk-android/pull/741) ([@davidliu](https://github.com/davidliu))

- Add simulcastLayers to VideoTrackPublishOptions for directly specifying the resolutions to use - [#746](https://github.com/livekit/client-sdk-android/pull/746) ([@davidliu](https://github.com/davidliu))

- Add H265 as a supported codec - [#742](https://github.com/livekit/client-sdk-android/pull/742) ([@davidliu](https://github.com/davidliu))

### Patch Changes

- E2E reliability for data channels with resending after reconnects - [#738](https://github.com/livekit/client-sdk-android/pull/738) ([@davidliu](https://github.com/davidliu))

- Fix default simulcast layers using a lower than intended resolution - [#746](https://github.com/livekit/client-sdk-android/pull/746) ([@davidliu](https://github.com/davidliu))

- Properly use screenShareTrackPublishDefaults when manually publishing a screenshare track - [#746](https://github.com/livekit/client-sdk-android/pull/746) ([@davidliu](https://github.com/davidliu))

## 2.19.1

### Patch Changes

- Fixed ProGuard rules to keep JniInit class for WebRTC native registration (#735) - [#736](https://github.com/livekit/client-sdk-android/pull/736) ([@adrian-niculescu](https://github.com/adrian-niculescu))

## 2.19.0

### Minor Changes

- Add types for agent and transcription attributes - [#733](https://github.com/livekit/client-sdk-android/pull/733) ([@davidliu](https://github.com/davidliu))

- Update libwebrtc to 137.7151.01 - [#727](https://github.com/livekit/client-sdk-android/pull/727) ([@davidliu](https://github.com/davidliu))

### Patch Changes

- Fix IllegalStateException when switchCamera of localVideoTrack - [#725](https://github.com/livekit/client-sdk-android/pull/725) ([@binkos](https://github.com/binkos))

- Make blurRadius in the VirtualBackgroundTransformer variable to allow for dynamically changing the value. - [#731](https://github.com/livekit/client-sdk-android/pull/731) ([@binkos](https://github.com/binkos))

- Add sendText and sendFile helper methods to LocalParticipant for ease of use - [#732](https://github.com/livekit/client-sdk-android/pull/732) ([@davidliu](https://github.com/davidliu))

- Add default name of "unknown" for StreamByteOptions to allow for no-arg construction - [#732](https://github.com/livekit/client-sdk-android/pull/732) ([@davidliu](https://github.com/davidliu))

## 2.18.3

### Patch Changes

- Move audio handling to background thread to avoid UI freezes. - [#715](https://github.com/livekit/client-sdk-android/pull/715) ([@davidliu](https://github.com/davidliu))

## 2.18.2

### Patch Changes

- Properly return Result on ByteStreamSender convenience methods - [#709](https://github.com/livekit/client-sdk-android/pull/709) ([@davidliu](https://github.com/davidliu))

## 2.18.1

### Patch Changes

- Fix not being able to publish immediately after connecting - [#706](https://github.com/livekit/client-sdk-android/pull/706) ([@davidliu](https://github.com/davidliu))

## 2.18.0

### Minor Changes

- Refactor some internal data message sending methods to use Result instead of throwing Exceptions to - [#703](https://github.com/livekit/client-sdk-android/pull/703) ([@davidliu](https://github.com/davidliu))
  fix crashes.

## 2.17.1

### Patch Changes

- Update CameraX dependency to 1.4.2 - [#694](https://github.com/livekit/client-sdk-android/pull/694) ([@davidliu](https://github.com/davidliu))

- Avoid a crash on reconnection when a track is disposed - [#691](https://github.com/livekit/client-sdk-android/pull/691) ([@jeankruger](https://github.com/jeankruger))

## 2.17.0

### Minor Changes

- Change isMicrophoneEnabled, isCameraEnabled, isScreenshareEnabled to FlowObservable variables - [#685](https://github.com/livekit/client-sdk-android/pull/685) ([@davidliu](https://github.com/davidliu))

### Patch Changes

- Fix switchCamera not working if the camera id is physical id - [#676](https://github.com/livekit/client-sdk-android/pull/676) ([@KasemJaffer](https://github.com/KasemJaffer))

- Fix sending pre-connect audio data when byte buffer has backing array - [#678](https://github.com/livekit/client-sdk-android/pull/678) ([@davidliu](https://github.com/davidliu))

- Specify default values for StreamTextOptions and streamText - [#688](https://github.com/livekit/client-sdk-android/pull/688) ([@davidliu](https://github.com/davidliu))

## 2.16.0

### Minor Changes

- Unorder the lossy data channel - [#665](https://github.com/livekit/client-sdk-android/pull/665) ([@bcherry](https://github.com/bcherry))

- Add pre-connect audio for use with agents - [#666](https://github.com/livekit/client-sdk-android/pull/666) ([@davidliu](https://github.com/davidliu))

  See Room.withPreconnectAudio for details.

- CameraX: support for selecting cameras by their physical id - [#668](https://github.com/livekit/client-sdk-android/pull/668) ([@KasemJaffer](https://github.com/KasemJaffer))

- Add Participant.State and related events - [#666](https://github.com/livekit/client-sdk-android/pull/666) ([@davidliu](https://github.com/davidliu))

### Patch Changes

- Fix NPE when streaming text - [#670](https://github.com/livekit/client-sdk-android/pull/670) ([@davidliu](https://github.com/davidliu))

- Add rpc handler methods to Room class for convenience. - [#663](https://github.com/livekit/client-sdk-android/pull/663) ([@davidliu](https://github.com/davidliu))

- Fix outgoing datastreams incorrectly padding data - [#666](https://github.com/livekit/client-sdk-android/pull/666) ([@davidliu](https://github.com/davidliu))

## 2.15.0

### Minor Changes

- Add VirtualBackgroundVideoProcessor and track-processors package - [#660](https://github.com/livekit/client-sdk-android/pull/660) ([@davidliu](https://github.com/davidliu))

## 2.14.3

### Patch Changes

- Fixes disconnect issue - [#656](https://github.com/livekit/client-sdk-android/pull/656) ([@jeankruger](https://github.com/jeankruger))

## 2.14.2

### Patch Changes

- Fix CameraXSession not setting the target capture format correctly - [#652](https://github.com/livekit/client-sdk-android/pull/652) ([@davidliu](https://github.com/davidliu))

- Improved handling of track publication failures by introducing a new TrackPublicationFailed event and fixing a broken state issue where the track remained active but inaccessible, causing the microphone or camera to stay on without a published track and leading to unreliable republishing. - [#637](https://github.com/livekit/client-sdk-android/pull/637) ([@jeankruger](https://github.com/jeankruger))

## 2.14.1

### Patch Changes

- Fix ConcurrentModificationException in IncomingDataStreamManager - [#642](https://github.com/livekit/client-sdk-android/pull/642) ([@davidliu](https://github.com/davidliu))

- Dedupe supported codecs to provide valid SDP - [#643](https://github.com/livekit/client-sdk-android/pull/643) ([@davidliu](https://github.com/davidliu))

## 2.14.0

### Minor Changes

- Implement data streams feature - [#625](https://github.com/livekit/client-sdk-android/pull/625) ([@davidliu](https://github.com/davidliu))

### Patch Changes

- Unpublish the screen sharing track on stop and introduce ScreenCaptureParams to be able to define the notification and set a callback for onStop - [#626](https://github.com/livekit/client-sdk-android/pull/626) ([@jeankruger](https://github.com/jeankruger))

## 2.13.0

### Minor Changes

- Prewarm audio to speed up mic publishing - [#623](https://github.com/livekit/client-sdk-android/pull/623) ([@davidliu](https://github.com/davidliu))

- Fast track publication support - [#612](https://github.com/livekit/client-sdk-android/pull/612) ([@davidliu](https://github.com/davidliu))

### Patch Changes

- Fix publish deadlock when no response from server - [#618](https://github.com/livekit/client-sdk-android/pull/618) ([@davidliu](https://github.com/davidliu))

- Add SCREEN_SHARE_AUDIO as a Track.Source.Type - [#610](https://github.com/livekit/client-sdk-android/pull/610) ([@davidliu](https://github.com/davidliu))

- Surface canPublishSources, canUpdateMetadata, and canSubscribeMetrics on ParticipantPermission - [#610](https://github.com/livekit/client-sdk-android/pull/610) ([@davidliu](https://github.com/davidliu))

- Fast fail attempts to publish without permissions - [#618](https://github.com/livekit/client-sdk-android/pull/618) ([@davidliu](https://github.com/davidliu))

## 2.12.3

### Patch Changes

- Fixes deadlock on publish track - [#604](https://github.com/livekit/client-sdk-android/pull/604) ([@jeankruger](https://github.com/jeankruger))

## 2.12.2

### Patch Changes

- Add version number to rpc requests - [#605](https://github.com/livekit/client-sdk-android/pull/605) ([@davidliu](https://github.com/davidliu))

## 2.12.1

### Patch Changes

- Fix documented default of preferredDeviceList in AudioSwitchHandler - [#584](https://github.com/livekit/client-sdk-android/pull/584) ([@davidliu](https://github.com/davidliu))

- Allow access to participant field in ParticipantAttributesChanged event - [#591](https://github.com/livekit/client-sdk-android/pull/591) ([@binkos](https://github.com/binkos))

## 2.12.0

### Minor Changes

- Default prioritizing speaker over earpiece - [#579](https://github.com/livekit/client-sdk-android/pull/579) ([@davidliu](https://github.com/davidliu))

- Implement RPC - [#578](https://github.com/livekit/client-sdk-android/pull/578) ([@davidliu](https://github.com/davidliu))

- Explicitly expose AudioSwitchHandler from Room for easier audio handling - [#579](https://github.com/livekit/client-sdk-android/pull/579) ([@davidliu](https://github.com/davidliu))

### Patch Changes

- Add publishDTMF method for Sending DTMF signals to SIP Participant - [#576](https://github.com/livekit/client-sdk-android/pull/576) ([@dipak140](https://github.com/dipak140))

## 2.11.1

### Patch Changes

- Fix maxFps not applying for very low framerates - [#573](https://github.com/livekit/client-sdk-android/pull/573) ([@davidliu](https://github.com/davidliu))

## 2.11.0

### Minor Changes

- Add use cases to CameraX createCameraProvider - [#536](https://github.com/livekit/client-sdk-android/pull/536) ([@KasemJaffer](https://github.com/KasemJaffer))

- Detect rotation for screenshare tracks - [#552](https://github.com/livekit/client-sdk-android/pull/552) ([@davidliu](https://github.com/davidliu))

- Default to scaling and cropping camera output to fit desired dimensions - [#558](https://github.com/livekit/client-sdk-android/pull/558) ([@davidliu](https://github.com/davidliu))

  - This behavior may be turned off through the `VideoCaptureParams.adaptOutputToDimensions`

- Add separate default capture/publish options for screenshare tracks - [#552](https://github.com/livekit/client-sdk-android/pull/552) ([@davidliu](https://github.com/davidliu))

### Patch Changes

- Add AudioPresets and increase default audio max bitrate to 48kbps - [#551](https://github.com/livekit/client-sdk-android/pull/551) ([@davidliu](https://github.com/davidliu))

- Fix crash when setting publishing layers - [#559](https://github.com/livekit/client-sdk-android/pull/559) ([@davidliu](https://github.com/davidliu))

- Added VideoFrameCapturer for pushing video frames directly - [#538](https://github.com/livekit/client-sdk-android/pull/538) ([@davidliu](https://github.com/davidliu))

- Fix surface causing null pointer exception on some devices - [#544](https://github.com/livekit/client-sdk-android/pull/544) ([@KasemJaffer](https://github.com/KasemJaffer))

- Update Kotlin dependency to 1.9.25 - [#552](https://github.com/livekit/client-sdk-android/pull/552) ([@davidliu](https://github.com/davidliu))

## 2.10.0

### Minor Changes

- Implement custom audio mixing into audio track - [#528](https://github.com/livekit/client-sdk-android/pull/528) ([@davidliu](https://github.com/davidliu))

- Update to webrtc-sdk 125.6422.06.1 - [#528](https://github.com/livekit/client-sdk-android/pull/528) ([@davidliu](https://github.com/davidliu))

- Implement screen share audio capturer - [#528](https://github.com/livekit/client-sdk-android/pull/528) ([@davidliu](https://github.com/davidliu))

## 2.9.0

### Minor Changes

- Implement LocalAudioTrack.addSink to receive audio data from local mic - [#516](https://github.com/livekit/client-sdk-android/pull/516) ([@davidliu](https://github.com/davidliu))

- Implement client metrics - [#511](https://github.com/livekit/client-sdk-android/pull/511) ([@davidliu](https://github.com/davidliu))

### Patch Changes

- Properly dispose peer connection on RTC thread - [#506](https://github.com/livekit/client-sdk-android/pull/506) ([@davidliu](https://github.com/davidliu))

- Documentation updates for LocalParticipant methods - [#510](https://github.com/livekit/client-sdk-android/pull/510) ([@davidliu](https://github.com/davidliu))

- Initialize WebRTC library only once - [#508](https://github.com/livekit/client-sdk-android/pull/508) ([@davidliu](https://github.com/davidliu))

## 2.8.1

### Patch Changes

- Fix local video tracks not rendering processed frames - [#495](https://github.com/livekit/client-sdk-android/pull/495) ([@davidliu](https://github.com/davidliu))

- Add utility class NoDropVideoProcessor to force video processing while not connected - [#495](https://github.com/livekit/client-sdk-android/pull/495) ([@davidliu](https://github.com/davidliu))

- More fixes for crashes caused by using disposed track - [#497](https://github.com/livekit/client-sdk-android/pull/497) ([@davidliu](https://github.com/davidliu))

## 2.8.0

### Minor Changes

- Implement LocalTrackSubscribed event - [#489](https://github.com/livekit/client-sdk-android/pull/489) ([@davidliu](https://github.com/davidliu))

- Add first and last received times to TranscriptionSegment - [#485](https://github.com/livekit/client-sdk-android/pull/485) ([@davidliu](https://github.com/davidliu))

### Patch Changes

- More guarding of rtc api usages to prevent crashes - [#488](https://github.com/livekit/client-sdk-android/pull/488) ([@davidliu](https://github.com/davidliu))

## 2.7.1

### Patch Changes

- Noisily log when a VideoRenderer is used without initializing it first - [#482](https://github.com/livekit/client-sdk-android/pull/482) ([@davidliu](https://github.com/davidliu))

- Fix NPE in RegionProvider when host can't be determined - [#482](https://github.com/livekit/client-sdk-android/pull/482) ([@davidliu](https://github.com/davidliu))

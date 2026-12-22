# LiveKit Android SDK

## Commands

Supported platforms: Android (minimum API level 21)

- Assemble: `./gradlew assemble`
- Run tests: `./gradlew test`
- Run detekt (static analysis): `./gradlew detektDebug`
- Run detekt with baseline: `./gradlew detektRelease`
- Install example app: `./gradlew sample-app-compose:installDebug`

## Architecture

The SDK is provided through the `livekit-android-sdk` Gradle module (package root `io.livekit.android`).

```
livekit-android-sdk/src/main/java/io/livekit/android
├── annotations/           # Annotations for marking APIs (e.g. @Beta)
├── audio/                 # AudioHandler, AudioProcessingController
├── coroutines/            # Utility methods relating to coroutines
├── dagger/                # Dependency injection internal to LiveKit SDK
├── e2ee/                  # End-to-end encryption
├── events/                # RoomEvent, TrackEvent, ParticipantEvent
├── memory/                # Resource lifecycle helpers
├── renderer/              # Video render views
├── room/                  # Room, SignalClient, RTCEngine, tracks
│   ├── datastream/        # Incoming/outgoing datastream IO
│   ├── metrics/           # RTC metrics
│   ├── network/           # Reconnect and network callbacks
│   ├── participant/       # LocalParticipant, RemoteParticipant
│   ├── provisions/        # Internal provisioning helpers
│   ├── rpc/               # Room-scoped RPC
│   ├── track/             # Audio/video/screencast tracks and publications
│   ├── types/             # Shared room-related types
│   └── util/              # Room-internal utilities
├── rpc/                   # RPC error types (package-level)
├── stats/                 # Client/network stats helpers
├── token/                 # TokenSource implementations for auth
├── util/                  # Generic utility methods, logging, FlowDelegate
└── webrtc/                # WebRTC helper classes and extensions
```

Entry types such as `LiveKit` and `ConnectOptions` live in the `io.livekit.android` package alongside these directories.

Key components:

- `LiveKit` - main entry point; creates a `Room` object.
- `Room` - primary class that users will interact with; manages connection state, participants, and
  tracks
- `Participant` - base class for `LocalParticipant`/`RemoteParticipant`; holds track publications
- `SignalClient` - WebSocket connection to LiveKit server
- `FlowDelegate` - provides the consumption of class members marked with `@FlowObservable` as a
  `Flow` through the `flow` property extension.

## WebRTC

WebRTC handles the actual media transport (audio/video/data) between participants. The SDK abstracts
WebRTC complexity behind `Room`, `Participant`, and `Track` APIs while LiveKit server coordinates
signaling.

Key classes:

- `PeerConnectionTransport` - wraps a `PeerConnection`; handles ICE candidates, SDP offer/answer
- `RTCEngine` - integrates the SignalClient and PeerConnectionTransport into a consolidated
  connection
- `io.livekit.android.webrtc` package - convenience extensions on WebRTC types

Threading:

- All WebRTC API calls must use `executeOnRTCThread`, `executeBlockingOnRTCThread`, or
  `launchBlockingOnRTCThread` for thread safety
- Each call requires a `RTCThreadToken` that manages the thread execution requests

## Dependency Injection

This library makes extensive use of Dagger to provide dependency injection throughout the codebase.

- Dependency needs should be met through injecting into an `@Inject` or `@AssistedInject` annotated
  constructor
- Variable dependencies (such as IDs, varying implementations) can be provided through the use of an
  `@AssistedFactory`

## FlowObservable

The SDK heavily relies on `@FlowObservable` class members, which allow them to be used as regular variables,
while also allowing them to be observed as a `Flow`. This is especially useful for Android Compose projects,
as this allows them to be converted to `State` objects and update the UI appropriately.

```kotlin
val identity = participant.identity // regular access
val identityFlow = participant::identity.flow // as a flow
val identityState = participant::identity.flow.collectAsState() // as a state
```

A `@FlowObservable` class member can be created using the `flowDelegate` property delegate:

```kotlin
@FlowObservable
@get:FlowObservable
var identity: Identity? by flowDelegate(identity)
```

## Testing

Unit tests are provided through the `livekit-android-test` module.

- `io.livekit.android.test.mock` package - mocks and fakes
- `MockE2ETest` - the base class for when testing `Room` behavior

`livekit-android-test` is setup as a friend module to `livekit-android-sdk`, so that internal
classes may be tested directly. However, avoid usage of internal methods for tests where possible
in tests.

## Using Kotlin

### Concurrency and State

- The SDK uses coroutines for background thread processing.
- Classes should create and own their own coroutine scope if they use coroutines.

### Error Handling

- Crashing consumer code via unchecked exceptions is **not allowed**
- `assert()`/`Preconditions` should be avoided
- Prefer returning `Result` rather than throwing exceptions.
- Methods that can throw exceptions must be annotated with `@throws` in the documentation.
- For recoverable errors, consider defensive programming first (retry, backoff, graceful failure)
- Anticipate invalid states at compile time using algebraic data types, typestates, etc.

### Coding Style

- Follow official Kotlin code style
- Consistency across features is more important than latest syntactic sugar
- Run `./gradlew spotless` to check for code style; **do not** introduce new warnings
- Deprecation warnings are allowed in public APIs; do not fix them
- `// Code comments` should be used sparingly; prefer better naming/structuring
- Do not add trivial "what" comments like `// Here is the change`
- Kdoc comments for **every** public API
- Add short code examples for new APIs to the entry point (e.g., `Room` class)
- Use `LKLog` for logging

## Changesets

- Add a changeset in `.changeset/` for every change SDK users will notice (fixes, new APIs,
  behavior changes). Tests, CI and internal refactors don't need one.
- Write the file by hand, for example `.changeset/my-change.md`:

```md
---
"client-sdk-android": patch
---

Fix memory usage growing steadily for as long as a room stays connected.
```

- Use `patch` for fixes and `minor` for new APIs or behavior changes that could affect an app on
  upgrade.
- Write it for app developers: one or two plain sentences about what they will notice. Name the
  public APIs they call, but leave out internal details such as internal class names, root causes
  and implementation; those belong in the commit message or PR.
- If an app might have to change something when upgrading, say who is affected and what to do. Use
  a short bullet list if there is more than one such change.
- Leave out edge cases that apps are unlikely to hit.

For example, instead of:

> Frame cryptors were stamped with a key index once, at sender creation. `E2EEManager` now observes
> the key provider and re-stamps them on the RTC thread.

write:

> Fix E2EE key rotation for tracks that are already published. They now switch to the new key
> instead of staying on the old one.

<skills_system priority="1">

## Available Skills

<!-- SKILLS_TABLE_START -->
<usage>
When users ask you to perform tasks, check if any of the available skills below can help complete the task more effectively. Skills provide specialized capabilities and domain knowledge.

How to use skills:

- Invoke: `npx openskills read <skill-name>` (run in your shell)
    - For multiple: `npx openskills read skill-one,skill-two`
- The skill content will load with detailed instructions on how to complete the task
- Base directory provided in output for resolving bundled resources (references/, scripts/, assets/)

Usage notes:

- Only use skills listed in <available_skills> below
- Do not invoke a skill that is already loaded in your context
- Each skill invocation is stateless
  </usage>

<available_skills>

<skill>
<name>android-coroutines</name>
<description>Authoritative rules and patterns for production-quality Kotlin Coroutines onto Android. Covers structured concurrency, lifecycle integration, and reactive streams.</description>
<location>project</location>
</skill>

<skill>
<name>android-gradle-logic</name>
<description>Expert guidance on setting up scalable Gradle build logic using Convention Plugins and Version Catalogs.</description>
<location>project</location>
</skill>

<skill>
<name>android-testing</name>
<description>Comprehensive testing strategy involving Unit, Integration, Hilt, and Screenshot tests.</description>
<location>project</location>
</skill>

<skill>
<name>gradle-build-performance</name>
<description>Debug and optimize Android/Gradle build performance. Use when builds are slow, investigating CI/CD performance, analyzing build scans, or identifying compilation bottlenecks.</description>
<location>project</location>
</skill>

<skill>
<name>kotlin-concurrency-expert</name>
<description>Kotlin Coroutines review and remediation for Android. Use when asked to review concurrency usage, fix coroutine-related bugs, improve thread safety, or resolve lifecycle issues in Kotlin/Android code.</description>
<location>project</location>
</skill>

</available_skills>
<!-- SKILLS_TABLE_END -->

</skills_system>

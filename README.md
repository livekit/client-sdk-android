<!--BEGIN_BANNER_IMAGE-->

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="/.github/banner_dark.png">
  <source media="(prefers-color-scheme: light)" srcset="/.github/banner_light.png">
  <img style="width:100%;" alt="The LiveKit icon, the name of the repository and some sample code in the background." src="https://raw.githubusercontent.com/livekit/client-sdk-android/main/.github/banner_light.png">
</picture>

<!--END_BANNER_IMAGE-->

# Android Kotlin SDK for LiveKit
[![Maven Central](https://maven-badges.herokuapp.com/maven-central/io.livekit/livekit-android/badge.svg)](https://maven-badges.herokuapp.com/maven-central/io.livekit/livekit-android)
<!--BEGIN_DESCRIPTION-->
Use this SDK to add realtime video, audio and data features to your Android/Kotlin app. By connecting to <a href="https://livekit.io/">LiveKit</a> Cloud or a self-hosted server, you can quickly build applications such as multi-modal AI, live streaming, or video calls with just a few lines of code.
<!--END_DESCRIPTION-->

<!--BEGIN_AGENTS_INFO-->
> [!IMPORTANT]
> If you're building Voice AI, [LiveKit Agents](https://github.com/livekit/agents) is the SDK for code-first realtime voice agents. STT, LLM, TTS, turn detection, [expressive speech](https://docs.livekit.io/agents/models/tts/expressive/), [keyterm accuracy](https://docs.livekit.io/agents/models/stt/keyterms/), tool usage, and telephony all come bundled in the framework. It's available in both [Python](https://github.com/livekit/agents) and [Node.js](https://github.com/livekit/agents-js).
>
> LiveKit Agents is a great fit for customer support, healthcare, financial services, and outbound calling. Try the [live demos](https://livekit.com/agents).
>
> ```python
> # agent.py
> from livekit import agents
> from livekit.agents import Agent, AgentServer, AgentSession, STTContextOptions, TurnHandlingOptions, inference
>
> server = AgentServer()
>
>
> @server.rtc_session(agent_name="my-agent")
> async def my_agent(ctx: agents.JobContext):
>     session = AgentSession(
>         stt=inference.STT(model="deepgram/nova-3", language="multi"),
>         llm=inference.LLM(model="google/gemma-4-31b-it"),
>         tts=inference.TTS(model="inworld/inworld-tts-2", voice="Ashley"),
>         turn_handling=TurnHandlingOptions(turn_detection=inference.TurnDetector()),
>         stt_context_options=STTContextOptions(keyterms=["LiveKit", "Acme Corp"]),
>         expressive=True,
>     )
>     await session.start(room=ctx.room, agent=Agent(instructions="You are a helpful voice AI assistant."))
>     await session.generate_reply(instructions="Greet the user and offer your assistance.")
>
>
> if __name__ == "__main__":
>     agents.cli.run_app(server)
> ```
>
> Models come from [LiveKit Inference](https://docs.livekit.io/agents/models/) with no per-provider API keys, and LiveKit Cloud handles [deployment](https://docs.livekit.io/deploy/agents/) and [observability](https://docs.livekit.io/deploy/observability/). Visit the docs for more info at [docs.livekit.io/agents](https://docs.livekit.io/agents/).
>
> Using a coding agent? Install the LiveKit skill with `npx skills add livekit/agent-skills` and add the docs MCP at `https://docs.livekit.io/mcp/` (see [coding agent support](https://docs.livekit.io/intro/coding-agents/)).
<!--END_AGENTS_INFO-->

# Table of Contents

- [Docs](#docs)
- [Installation](#installation)
- [SDK Size](#sdk-size)
- [Usage](#usage)
    - [Permissions](#permissions)
    - [Token sources](#token-sources)
    - [Publishing camera and microphone](#publishing-camera-and-microphone)
    - [Sharing screen](#sharing-screen)
    - [Rendering subscribed tracks](#rendering-subscribed-tracks)
    - [Audio modes](#audio-modes)
    - [@FlowObservable](#flowobservable)
    - [Telemetry and data collection](#telemetry-and-data-collection)
- [Sample App](#sample-app)
- [Dev Environment](#dev-environment)
    - [Optional (Dev convenience)](#optional-dev-convenience)

## Docs

Docs and guides at [https://docs.livekit.io](https://docs.livekit.io).

API reference can be found
at [https://docs.livekit.io/client-sdk-android/index.html](https://docs.livekit.io/client-sdk-android/index.html)
.

> [!NOTE]
> This is v2 of the Android SDK. When migrating from v1.x to v2.x you might encounter a small set of breaking changes.
> Read the [migration guide](https://docs.livekit.io/recipes/migrate-from-v1/) for a detailed overview of what has changed.

## Installation

LiveKit for Android is available as a Maven package.
```groovy title="build.gradle"
...
dependencies {
  def livekit_version = "2.32.0"

  implementation "io.livekit:livekit-android:$livekit_version"

  // CameraX support with pinch to zoom, torch control, etc.
  implementation "io.livekit:livekit-android-camerax:$livekit_version"

  // Track processors, such as virtual background
  implementation "io.livekit:livekit-android-track-processors:$livekit_version"

  // Snapshots of the latest development version are published as the next patch version:
  // implementation "io.livekit:livekit-android:<next patch version>-SNAPSHOT"
}
```

Compose-based apps should check out our [Android Components SDK](https://github.com/livekit/components-android) for composables support.

You'll also need JitPack as one of your repositories. In your `settings.gradle` file:

```groovy title="settings.gradle"
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        //...
        maven { url 'https://jitpack.io' }

        // For SNAPSHOT access
        // maven { url 'https://central.sonatype.com/repository/maven-snapshots/' }
    }
}
```

## SDK Size

The SDK includes native WebRTC libraries for multiple CPU architectures (arm64-v8a, armeabi-v7a, x86, x86_64). When inspecting the AAR or a universal APK, the combined size may appear to be dozens of megabytes.

However, when distributing your app via Google Play using [App Bundles](https://developer.android.com/guide/app-bundle), only the native library for the user's specific device architecture is delivered, resulting in a significantly smaller download size.

To measure the actual size impact for a specific architecture:
- Use [bundletool](https://developer.android.com/tools/bundletool) to generate device-specific APKs from your App Bundle
- Or open the APK in Android Studio's APK Analyzer and inspect the `/lib/<arch>/` folders individually

If you have strict size requirements, such as voice-only use cases where video codecs are not needed, please contact our [support team](https://livekit.io/contact) to discuss options for further reducing the SDK footprint.

## Usage

### Permissions

LiveKit relies on the `RECORD_AUDIO` and `CAMERA` permissions to use the microphone and camera.
These permission must be requested at runtime. Reference
the [sample app](https://github.com/livekit/client-sdk-android/blob/4e76e36e0d9f895c718bd41809ab5ff6c57aabd4/sample-app-compose/src/main/java/io/livekit/android/composesample/MainActivity.kt#L134)
for an example.

### Token sources

To connect to a room, you need a server URL and a participant token. The `TokenSource` factory
methods cover the common ways of obtaining these credentials:

#### 1. Literal

Use this to pass a pregenerated server URL and token. Generate tokens via the
[LiveKit CLI](https://docs.livekit.io/frontends/build/authentication/custom/#manual-token-creation)
or from your [LiveKit Cloud](https://cloud.livekit.io/) project's API key page.

```kt
val source = TokenSource.fromLiteral("wss://your.livekit.host", "your_token")
```

#### 2. Development Token Server

For development and testing. Follow the
[development token server guide](https://docs.livekit.io/frontends/build/authentication/sandbox-token-server/)
to enable your project's development token server and get the token server ID from the settings page.

This token generation mechanism is inherently insecure and should only be used for prototyping;
do **not** use it in production.

```kt
val source = TokenSource.fromDevelopmentTokenServer("your token server id")
```

#### 3. Endpoint

For production. Point to your own token endpoint URL and add any required authentication headers.
The request and response follow the standard format described in the
[endpoint token generation guide](https://docs.livekit.io/frontends/build/authentication/endpoint/).

```kt
val source = TokenSource.fromEndpoint(
    url = "https://your.token-server/api/token",
    headers = mapOf("Authorization" to "Bearer <auth>"),
)
```

#### 4. Custom

For fully custom logic, supply your own fetch function:

```kt
val source = TokenSource.fromCustom { options ->
    // Generate credentials via custom means here.
    Result.success(TokenSourceResponse(serverUrl = "...", participantToken = "..."))
}
```

#### Fetching credentials and connecting

Configurable token sources (development token server, endpoint, custom) accept
`TokenRequestOptions` per fetch; fixed sources (literal) take no options:

```kt
val response = source.fetch(
    TokenRequestOptions(roomName = "room", participantName = "participant"),
).getOrThrow()

room.connect(response.serverUrl, response.participantToken)
```

To avoid refetching credentials that are still valid, wrap any token source with `.cached()`:

```kt
val cachedSource = source.cached()
```

### Publishing camera and microphone

```kt
room.localParticipant.setCameraEnabled(true)
room.localParticipant.setMicrophoneEnabled(true)
```

### Sharing screen

```kt
// create an intent launcher for screen capture
// this *must* be registered prior to onCreate(), ideally as an instance val
val screenCaptureIntentLauncher = registerForActivityResult(
    ActivityResultContracts.StartActivityForResult()
) { result ->
    val resultCode = result.resultCode
    val data = result.data
    if (resultCode != Activity.RESULT_OK || data == null) {
        return@registerForActivityResult
    }
    lifecycleScope.launch {
        room.localParticipant.setScreenShareEnabled(true, data)
    }
}

// when it's time to enable the screen share, perform the following
val mediaProjectionManager =
    getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
screenCaptureIntentLauncher.launch(mediaProjectionManager.createScreenCaptureIntent())
```

### Rendering subscribed tracks

LiveKit uses `SurfaceViewRenderer` to render video tracks. A `TextureView` implementation is also
provided through `TextureViewRenderer`. Subscribed audio tracks are automatically played.

```kt
class MainActivity : AppCompatActivity() {

    lateinit var room: Room

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContentView(R.layout.activity_main)

        // Create Room object.
        room = LiveKit.create(applicationContext)

        // Setup the video renderer
        room.initVideoRenderer(findViewById<SurfaceViewRenderer>(R.id.renderer))

        connectToRoom()
    }

    private fun connectToRoom() {

        val url = "wss://your_host"
        val token = "your_token"

        lifecycleScope.launch {

            // Setup event handling.
            launch {
                room.events.collect { event ->
                    when (event) {
                        is RoomEvent.TrackSubscribed -> onTrackSubscribed(event)
                        else -> {}
                    }
                }
            }

            // Connect to server.
            room.connect(
                url,
                token,
            )

            // Turn on audio/video recording.
            val localParticipant = room.localParticipant
            localParticipant.setMicrophoneEnabled(true)
            localParticipant.setCameraEnabled(true)
        }
    }

    private fun onTrackSubscribed(event: RoomEvent.TrackSubscribed) {
        val track = event.track
        if (track is VideoTrack) {
            attachVideo(track)
        }
    }

    private fun attachVideo(videoTrack: VideoTrack) {
        videoTrack.addRenderer(findViewById<SurfaceViewRenderer>(R.id.renderer))
        findViewById<View>(R.id.progress).visibility = View.GONE
    }
}
```

See
the [basic sample app](https://github.com/livekit/client-sdk-android/blob/main/sample-app-basic/src/main/java/io/livekit/android/sample/basic/MainActivity.kt)
for the full implementation.

### Audio modes

By default, the audio is configured for two-way communications.

If you are building a livestreaming or media playback focus app, you can use the preset
`MediaAudioType` when creating the `Room` object for better audio quality.

```kt
val room = LiveKit.create(
    appContext = application,
    overrides = LiveKitOverrides(
        audioOptions = AudioOptions(
            audioOutputType = AudioType.MediaAudioType()
        )
    )
)
```

Note: audio routing becomes automatically handled by the system and cannot be manually controlled.

For more control over the specific audio attributes and modes, a `CustomAudioType` can be
passed instead.

### `@FlowObservable`

Properties marked with `@FlowObservable` can be accessed as a Kotlin Flow to observe changes
directly:

```kt
coroutineScope.launch {
    room::activeSpeakers.flow.collectLatest { speakersList ->
        /*...*/
    }
}
```

### Telemetry and data collection

The SDK records client telemetry to help diagnose connection and media quality problems. By default, it uploads telemetry over HTTPS, and only to a LiveKit Cloud project. The SDK uses the Room's current participant token, and that token must carry an observability grant. When the server refreshes the token during a session, the SDK gives the new token to the telemetry core. If the new token carries the grant, uploads use it. If it does not, uploads keep the earlier token while that token is valid and carries the grant. When that token expires, uploads stop, and records stay in the cache until the SDK gets a token with the grant for that project, or until the cache limit deletes them. A refreshed token can lack the grant: a local `livekit-server` refreshes the token without it, for example. If no token for a project carried the grant yet, the SDK does not keep that project's records. Some records are not part of a Room, for example device state and capture failures. The SDK picks the project for these records when it uploads them, not when it records them. It uses the project that most recently got a token from a Room, at connect or at a token refresh. If that project does not accept telemetry, the SDK uses another known project that does. If no project is known yet, these records stay in the cache. If every known project does not accept telemetry, the SDK deletes them. The upload uses the latest token that a Room gave for that project. Thus, if your app connects to more than one project, a record from a call in one project can go to another project. By default, the SDK does not upload telemetry for Rooms on servers other than LiveKit Cloud.

The environment variable `LK_TELEMETRY_ENDPOINT` changes this. When telemetry starts, the Rust core reads it. If it holds an HTTP or HTTPS URL, the SDK sends all telemetry of the process to that URL. It sends no token, and it does not apply the Cloud and grant rules. The variable exists for test collectors, but release builds also read it. Android apps rarely set process environment variables. Do not set it in production apps. For apps that target Android 9 (API level 28) or higher, Android blocks plain HTTP by default. For these apps, an `http://` URL fails unless your network security configuration allows cleartext traffic.

Telemetry records can contain:

- Timing and outcome of connect, reconnect, publish and subscribe operations, and the disconnect reason.
- WebRTC quality statistics per track, for example bitrate, packet loss, jitter, round-trip time, frame rate, freezes and audio level. The audio level is a measured number, not a recording.
- Device state: thermal status, battery saver (power save mode), battery percentage and charging status, memory pressure (trim level), and foreground or background state.
- Network type, audio route changes, audio focus interruptions, and camera and microphone capture failures, including a missing permission.
- Warning and error logs from the SDK, with the file, line and function available in the runtime stack frame. In minified builds these locations can be obfuscated or absent. For error logs from WebRTC, only that an error occurred, never where or its text. On Android, the SDK does not collect the Rust core's own warning and error logs.
- SDK version, OS name and version, and device manufacturer and model.
- Identifiers: room name and room ID, local participant identity and ID, remote participant identities, track IDs, and session and trace IDs.
- Custom events and attributes that your app supplies with `Room.emitTelemetryEvent(name, attributes)` and `Room.setTelemetryAttribute(key, value)`, unchanged.

Telemetry is not anonymous. Room names and participant identities come from your tokens and can identify a person. SDK warning and error logs can contain them too. For an exception, an SDK log record carries only the exception's class name. The exception's message, which can contain network addresses, goes only to your app's logger. Before upload, the telemetry core replaces credential patterns (JWTs, bearer tokens and `token` values) in log text. This is not general personal-data redaction. It does not change identifiers, custom events or attributes. Do not put secrets or unnecessary personal data in room names, participant identities, custom events or attributes.

The SDK keeps telemetry in the app's cache directory (`cacheDir/livekit-telemetry`) until it uploads it. When storage is low, Android can delete files in this directory. When the user uninstalls the app, Android deletes them. Auto Backup and device-to-device transfer exclude this directory. On the default path, the participant token authorizes each upload. When the SDK processes the cache, it deletes cached telemetry that is older than 24 hours. It does not delete files at an exact time, for example while the app does not run. This limit applies only to the cache on the device. It is not the retention period of uploaded data.

To turn telemetry off, call `LiveKit.disableTelemetry()`. The SDK does not remember this choice. Call it at every launch before you create a `Room`, for example in `Application.onCreate()`. When the call returns, collection stops in all Rooms, including existing ones. You cannot turn telemetry on again in that process. The SDK then starts to delete pending telemetry in the background, including cached files from earlier launches. The call does not wait for this deletion and does not report its result. Creating a `Room` does not wait for it either. The deletion can fail, and then files can stay on the device. The SDK gets an Android `Context` from `LiveKit.create` or `LiveKit.init`. If you opt out before that, the SDK starts to delete the cache of earlier launches when it gets one. An upload already in progress can still reach the server. The SDK cannot recall data that it already sent. `LiveKit.loggingLevel` does not turn telemetry off.

Telemetry adds no Android permissions. It uses the SDK’s existing `INTERNET` permission to upload and `ACCESS_NETWORK_STATE` to observe connectivity. Android grants both at install time.

Google Play requires your app's Data safety form to include data that SDKs in your app collect and share. Google explains the rules in [Data safety section](https://support.google.com/googleplay/android-developer/answer/10787469). Complete the form with this section, your own configuration and your agreement with LiveKit. Google does not classify data for you. The table shows the Data safety types to consider.

| Telemetry data | Data safety type to consider |
|---|---|
| Timing and outcome of Room operations, WebRTC quality statistics, device and network state, SDK and OS version, device manufacturer and model | App info and performance > Diagnostics |
| Warning and error logs | App info and performance > Diagnostics, or Other app performance data |
| Participant identities | If your identities are account IDs: Personal info > User IDs. If they contain names: Personal info > Name. |
| Room names, custom events and attributes | The types that match the content your app puts in them |
| Room, participant, track, session and trace IDs | Google does not require Device or other IDs for an identifier that does not relate to an individual device, browser or app. |
| Connect, publish and subscribe as user actions | If you count them as user activity: App activity > App interactions or Other actions |

Telemetry leaves the device, so Google counts it as collected. Google does not count a transfer to a service provider as sharing. A service provider processes data on your behalf and follows your instructions. You decide whether LiveKit Cloud meets this definition for your project. Telemetry stays in a disk cache and on the server, so it is not ephemeral processing. On the default path, the SDK sends telemetry only over HTTPS. Google lets you declare encryption in transit only for an app that encrypts all the data it collects. If every user can turn telemetry off in your app, you can declare it as optional. Then your app must call `LiveKit.disableTelemetry()` at every launch for that user. The 24-hour cache limit and `LiveKit.disableTelemetry()` do not delete uploaded data. Your answer about data deletion requests depends on your own process and on how long LiveKit Cloud keeps telemetry. Ask LiveKit for that retention period before you complete the form. If your users do not expect this collection, the Google Play [User Data policy](https://support.google.com/googleplay/android-developer/answer/10144311) can also require an in-app disclosure and consent.

## Sample App

**Note**: If you wish to run the sample apps directly from this repo, please consult
the [Dev Environment instructions](#dev-environment).

We have a basic quickstart sample
app [here](https://github.com/livekit/client-sdk-android/blob/main/sample-app-basic), showing how to
connect to a room, publish your device's audio/video, and display the video of one remote
participant.

There are two more full featured video conferencing sample apps:

- [Compose app](https://github.com/livekit/client-sdk-android/tree/main/sample-app-compose/src/main/java/io/livekit/android/composesample)
- [Standard app](https://github.com/livekit/client-sdk-android/tree/main/sample-app/src/main/java/io/livekit/android/sample)

They both use
the [`CallViewModel`](https://github.com/livekit/client-sdk-android/blob/main/sample-app-common/src/main/java/io/livekit/android/sample/CallViewModel.kt)
, which handles the `Room` connection and exposes the data needed for a basic video conferencing
app.

The respective `ParticipantItem` class in each app is responsible for the displaying of each
participant's UI.

- [Compose `ParticipantItem`](https://github.com/livekit/client-sdk-android/blob/main/sample-app-compose/src/main/java/io/livekit/android/composesample/ParticipantItem.kt)
- [Standard `ParticipantItem`](https://github.com/livekit/client-sdk-android/blob/main/sample-app/src/main/java/io/livekit/android/sample/ParticipantItem.kt)

## Dev Environment

To develop the Android SDK or running the sample app directly from this repo, you'll need:

- Clone the repo to your computer
- Ensure the protocol submodule repo is initialized and updated

```
git clone https://github.com/livekit/client-sdk-android.git
cd client-sdk-android
git submodule update --init
```

---

For those developing on Macs with Apple silicon (e.g. M1, M2, etc.), please add below to $HOME/.gradle/gradle.properties

```
protoc_platform=osx-x86_64
```

### Optional (Dev convenience)

1. Download webrtc sources from https://webrtc.googlesource.com/src
2. Add sources to Android Studio by pointing at the `webrtc/sdk/android` folder.

<!--BEGIN_REPO_NAV-->
<br/><table>
<thead><tr><th colspan="2">LiveKit Ecosystem</th></tr></thead>
<tbody>
<tr><td>Agents SDKs</td><td><a href="https://github.com/livekit/agents">Python</a> · <a href="https://github.com/livekit/agents-js">Node.js</a></td></tr><tr></tr>
<tr><td>LiveKit SDKs</td><td><a href="https://github.com/livekit/client-sdk-js">Browser</a> · <a href="https://github.com/livekit/client-sdk-swift">Swift</a> · <b>Android</b> · <a href="https://github.com/livekit/client-sdk-flutter">Flutter</a> · <a href="https://github.com/livekit/client-sdk-react-native">React Native</a> · <a href="https://github.com/livekit/rust-sdks">Rust</a> · <a href="https://github.com/livekit/node-sdks">Node.js</a> · <a href="https://github.com/livekit/python-sdks">Python</a> · <a href="https://github.com/livekit/client-sdk-unity">Unity</a> · <a href="https://github.com/livekit/client-sdk-unity-web">Unity (WebGL)</a> · <a href="https://github.com/livekit/client-sdk-esp32">ESP32</a> · <a href="https://github.com/livekit/client-sdk-cpp">C++</a></td></tr><tr></tr>
<tr><td>Robotics</td><td><a href="https://github.com/livekit/portal">Portal</a> · <a href="https://github.com/livekit/ros-portal">Portal for ROS</a></td></tr><tr></tr>
<tr><td>Starter Apps</td><td><a href="https://github.com/livekit-examples/agent-starter-python">Python Agent</a> · <a href="https://github.com/livekit-examples/agent-starter-node">TypeScript Agent</a> · <a href="https://github.com/livekit-examples/agent-starter-react">React App</a> · <a href="https://github.com/livekit-examples/agent-starter-swift">SwiftUI App</a> · <a href="https://github.com/livekit-examples/agent-starter-android">Android App</a> · <a href="https://github.com/livekit-examples/agent-starter-flutter">Flutter App</a> · <a href="https://github.com/livekit-examples/agent-starter-react-native">React Native App</a> · <a href="https://github.com/livekit-examples/agent-starter-embed">Web Embed</a></td></tr><tr></tr>
<tr><td>UI Components</td><td><a href="https://github.com/livekit/components-js">React</a> · <a href="https://github.com/livekit/components-android">Android Compose</a> · <a href="https://github.com/livekit/components-swift">SwiftUI</a> · <a href="https://github.com/livekit/components-flutter">Flutter</a></td></tr><tr></tr>
<tr><td>Server APIs</td><td><a href="https://github.com/livekit/node-sdks">Node.js</a> · <a href="https://github.com/livekit/server-sdk-go">Golang</a> · <a href="https://github.com/livekit/server-sdk-ruby">Ruby</a> · <a href="https://github.com/livekit/server-sdk-kotlin">Java/Kotlin</a> · <a href="https://github.com/livekit/python-sdks">Python</a> · <a href="https://github.com/livekit/rust-sdks">Rust</a> · <a href="https://github.com/agence104/livekit-server-sdk-php">PHP (community)</a> · <a href="https://github.com/pabloFuente/livekit-server-sdk-dotnet">.NET (community)</a></td></tr><tr></tr>
<tr><td>Resources</td><td><a href="https://docs.livekit.io">Docs</a> · <a href="https://docs.livekit.io/mcp">Docs MCP Server</a> · <a href="https://github.com/livekit/livekit-cli">CLI</a> · <a href="https://cloud.livekit.io">LiveKit Cloud</a></td></tr><tr></tr>
<tr><td>LiveKit Server OSS</td><td><a href="https://github.com/livekit/livekit">LiveKit server</a> · <a href="https://github.com/livekit/egress">Egress</a> · <a href="https://github.com/livekit/ingress">Ingress</a> · <a href="https://github.com/livekit/sip">SIP</a></td></tr><tr></tr>
<tr><td>Community</td><td><a href="https://community.livekit.io">Developer Community</a> · <a href="https://livekit.io/join-slack">Slack</a> · <a href="https://x.com/livekit">X</a> · <a href="https://www.youtube.com/@livekit_io">YouTube</a></td></tr>
</tbody>
</table>
<!--END_REPO_NAV-->

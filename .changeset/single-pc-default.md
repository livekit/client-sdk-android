---
"client-sdk-android": minor
---

`ConnectOptions.singlePeerConnection` now defaults to true, so a room publishes and receives on one peer connection. A server without the `/rtc/v1` signal path is still joined with a publisher and a subscriber. Pass `ConnectOptions(singlePeerConnection = false)` to always use the two peer connections.

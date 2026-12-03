---
"client-sdk-android": patch
---

Fix `IllegalStateException` from a published video track in single peer connection mode once a remote track has been received. Resolving the remote track read the peer connection's transceivers, which disposes the transceivers that local tracks hold, so unpublishing the video track or reading its stats threw. The media section of a received track is now taken from the track callback instead.

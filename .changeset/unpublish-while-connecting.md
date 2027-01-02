---
"client-sdk-android": patch
---

Fix a track still being sent after it was unpublished while the room was connecting or resuming, and a crash when unpublishing an encrypted video track from `onPublishSuccess`.

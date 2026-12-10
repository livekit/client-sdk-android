---
"client-sdk-android": patch
---

Make `Room.connect` faster after `Room.prepareConnection`: the signal connection now uses the connection that `prepareConnection` opened, so it no longer waits for a new TCP and TLS handshake.

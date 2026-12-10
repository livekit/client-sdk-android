---
"client-sdk-android": patch
---

Make `Room.connect` faster after `Room.prepareConnection`: the signal connection can reuse the connection that `prepareConnection` opened, and then skips the TCP and TLS handshakes.

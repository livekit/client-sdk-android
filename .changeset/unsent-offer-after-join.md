---
"client-sdk-android": patch
---

Fix a room that could stay silent after joining: now and then, publishing a track right after connecting left the local track unpublished, and in single peer connection mode remote tracks unreceived, until the connection was restarted.

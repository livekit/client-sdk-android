---
"client-sdk-android": patch
---

Recover from brief signalling failures with a resume instead of a full reconnect, so published tracks and subscriptions survive more reconnects. Full reconnect is still used once the session can no longer be resumed.

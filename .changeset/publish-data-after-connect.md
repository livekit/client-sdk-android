---
"client-sdk-android": patch
---

Fix `publishData` failing when called as soon as the room connects in single peer connection mode. The call now waits for the data channel to open.

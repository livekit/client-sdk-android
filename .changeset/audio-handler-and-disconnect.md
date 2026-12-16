---
"client-sdk-android": patch
---

Allow audio listeners to release a Room during callbacks and handle disconnect reasons from newer servers. Audio handler starts can wait for earlier lifecycle operations, start exceptions fail the connection attempt, and stop exceptions are logged while cleanup continues.

---
"client-sdk-android": minor
---

Add `cancel()` and `cancelAndJoin()` on `BaseStreamReceiver` (inherited by `ByteStreamReceiver` and `TextStreamReceiver`) to stop reading an individual incoming data stream, discard buffered chunks, and release its stream resources without disconnecting the room or affecting other active streams.

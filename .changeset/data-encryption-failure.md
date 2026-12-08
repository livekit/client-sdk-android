---
"client-sdk-android": patch
---

Fix data messages, data streams and RPCs being sent unencrypted when data channel encryption is enabled but no key is set for the current key index. Sending now fails instead.

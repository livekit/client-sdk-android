---
"client-sdk-android": minor
---

Add `fecProtection` to video publish options to choose how much FlexFEC a published video track without simulcast sends to the server, with the same modes and levels as subscriber FEC protection; it defaults to adaptive, and a simulcast track does not offer `flexfec-03` at all.

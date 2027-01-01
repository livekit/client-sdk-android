---
"client-sdk-android": minor
---

Add `RoomOptions.flexFec` (and `Room.flexFec`), on by default, to control FlexFEC per room: when on, published video without simulcast defaults to adaptive `fecProtection`, every subscribed video track requests adaptive FEC, `LocalTrackPublication.setFecProtection` changes a published track's protection at runtime, and requested subscriber protection is restored after a full reconnect; when off, `flexfec-03` is not negotiated in either direction. `LiveKit.enableFlexFec` now defaults to true.

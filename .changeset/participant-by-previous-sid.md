---
"client-sdk-android": patch
---

Fix `Room.getParticipantBySid` returning a remote participant for a sid it no longer has. After a participant rejoins with the same identity, looking it up by its previous sid now returns `null`.

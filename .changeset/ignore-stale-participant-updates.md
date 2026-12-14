---
"client-sdk-android": patch
---

Fix a remote participant disappearing from `Room.remoteParticipants`, along with its tracks, when it rejoins with the same identity and a late update for its previous session arrives.

---
"client-sdk-android": patch
---

Fix memory growing each time a room is disconnected and released in subscriber-primary mode. Closed rooms and their connections are now released instead of staying in memory.

---
"client-sdk-android": patch
---

A signalling failure during a resume is now retried as another resume instead of forcing a full reconnect. Previously the first failed resume escalated unconditionally, so a single lost packet on the reconnect handshake tore down both peer connections, re-ran ICE and DTLS, and republished every track — the most expensive possible recovery for the most common transient fault. Resumes are now bounded by the window the server gives a dropped participant rather than by an attempt counter, and still escalate immediately when the media transport fails to come back or the server answers with a `RECONNECT` leave

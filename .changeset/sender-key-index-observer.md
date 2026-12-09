---
"client-sdk-android": minor
---

Fix E2EE key rotation for tracks that are already published. They now switch to the new key after `setSharedKey(key, index)` or `setKey(key, localIdentity, index)`, instead of staying on the old one.

- Add `BaseKeyProvider.setSharedKeyIndex` and `BaseKeyProvider.setKeyIndex` to switch to a key that is already installed.
- Add `KeyIndexObservable`, which a custom `KeyProvider` can implement so that published tracks follow its key changes.

Behavior changes (apps that only use key index 0 with `BaseKeyProvider` are unaffected):

- In shared key mode, sending now uses the last index passed to `setSharedKey`, where it previously always used index 0. If you preload several keys, install the active one last or select it with `setSharedKeyIndex`.
- Setting, ratcheting or exporting a key without a key index now uses the current index instead of 0. Custom `KeyProvider`s receive `null` instead of 0 in this case.

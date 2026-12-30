# FileSec

An Android app that prioritizes privacy: move photos, videos and other files out of
main storage into an encrypted vault.

**Status: early development. Do not trust it with your only copy of anything yet.**

## Goals

- Files are encrypted as they enter the vault, each with its own key.
- Photos and videos are viewed without writing a decrypted copy to storage.
- Unlock with a PIN, biometrics or a passkey. A 24-word phrase is the only recovery path.
- Albums, encrypted backups, moving files back out, and sharing through Android's share sheet.
- No internet permission, no accounts, no analytics.

## Layout

- `vault-core`: plain Kotlin/JVM. Key slots, file encryption, recovery phrase, backup format.
- `app`: the Android app, with `play` and `github` flavors.

## Building

Needs JDK 21 and the Android SDK (platform 37.2).

```
./gradlew :vault-core:test
./gradlew :app:assembleGithubDebug
```

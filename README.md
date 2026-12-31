# FileSec

An Android app that prioritizes privacy: move photos, videos and other files out of
main storage into an encrypted vault.

- **Encrypted on the way in.** Each file has its own key, is checked after encryption, and only then
  does FileSec offer to delete the original.
- **Viewed from memory.** Photos and videos open without a readable copy being written to storage.
- **Unlock your way.** PIN or password, fingerprint or face, or a passkey. A 24-word recovery phrase
  is the only way back in if you forget them.
- **Albums**, and a **camera** that saves straight into the vault.
- **Moves files back out** byte for byte, with location, dates and folder.
- **Shares** through Android's share menu, including Quick Share.
- **Encrypted backups** you can restore on another phone.
- **No internet permission**, no account, no analytics.

FileSec has not been independently audited. Keep a backup, and read [SECURITY.md](SECURITY.md) for
what it does and does not protect against. Uninstalling the app deletes the vault.

Needs Android 11 or newer.

## Building

Needs JDK 21 and the Android SDK (platform 37.2).

```
./gradlew :vault-core:test                        # encryption tests, no device needed
./gradlew :app:assembleGithubDebug                # build a test APK
./gradlew :app:connectedGithubDebugAndroidTest    # app tests, needs an emulator
```

- `vault-core`: plain Kotlin. Keys, file encryption, recovery phrase, backup format.
- `app`: the Android app. The `github` flavor can disguise its icon; the `play` flavor cannot.
- `docs`: the website, which also ties passkeys to `filesec.vandersluis.club`.

## Releasing

1. Create a signing key once, and keep a safe copy. Losing it means no more updates.

   ```
   keytool -genkeypair -v -keystore filesec-release.jks -alias filesec -keyalg RSA -keysize 4096 -validity 10000
   ```

2. Run `scripts/write-assetlinks.sh filesec-release.jks filesec` and commit the result. Passkeys work
   only in builds signed with this key. Give the same key to Play App Signing.
3. Add the repository secrets `KEYSTORE_BASE64` (from `base64 -w0 filesec-release.jks`),
   `KEYSTORE_PASSWORD`, `KEY_ALIAS` and `KEY_PASSWORD`.
4. Raise `versionCode` and `versionName` in `app/build.gradle.kts`, then push a matching tag such as
   `v1.0.0`. The workflow makes a draft release with a signed APK, and a bundle for Google Play.

# Security

FileSec has not been independently audited.

## Reporting a problem

Use **Report a vulnerability** on this repository's Security tab. Please do not open a public issue
for something that could expose people's files.

## What FileSec protects against

- **Other apps** reading or listing vault files.
- **Someone holding your locked phone**, including one who copies FileSec's files off it. The PIN
  key also depends on a key inside the phone's secure hardware, so PINs cannot be guessed on
  another computer.
- **Someone who finds a backup file.** It opens only with the 24-word recovery phrase.
- **Damaged or altered files.** Every part of a file is authenticated before it is used.

## What it does not protect against

- **A compromised or rooted phone.** Malware with full control can read files while the vault is
  open, and may be able to use the secure hardware to guess a short PIN. Use a long PIN or password.
- **Someone with your recovery phrase** and either your phone or a backup.
- **Traces from before.** Deleting an original does not reliably erase it from flash storage, and
  does not touch copies in Google Photos or any other cloud.
- **Files that have left.** Anything moved out or shared is a normal file from then on.
- **Being noticed.** A disguise changes the launcher only. Android's settings and FileSec's
  notifications still show the app's name.

## Design

| Part | How it works |
|---|---|
| Master key | Random 256 bits. In memory only while the vault is open or a transfer is finishing |
| PIN | Argon2id (64 MiB, 3 passes), then HMAC-SHA-256 with a non-exportable Android Keystore key, then HKDF. The result wraps the master key with AES-256-GCM |
| Wrong PINs | From the 5th in a row: waits of 30 s, 1, 5, 15 and then 60 minutes. Kept across restarts and not affected by the clock |
| Biometrics | A Keystore AES-GCM key that needs a strong biometric for each use and is invalidated when biometrics change |
| Passkey | The WebAuthn PRF output, mixed with the same Keystore HMAC. A synced passkey alone opens nothing |
| Recovery phrase | 256 random bits as 24 BIP39 words, through HKDF. Not tied to the phone |
| Files | One random key each, wrapped by the master key. Content uses Tink's streaming AES-256-GCM in 64 KiB segments, bound to the file's ID |
| Names, albums, dates | SQLCipher database, with a key derived from the master key |
| Video recording | Written in encrypted pages under a key that is never stored, then re-encrypted as a normal vault file |
| Backup | One AES-256-GCM stream over an encrypted file list and the already encrypted files |

Decrypted data is written to storage only when you move files out or export them. Viewing, playing,
sharing and recording work from memory. The tests search storage for readable data to check this.

What a copy of the app's files does reveal: how many items there are, their approximate sizes, when
they were added, and which unlock methods are set up. A backup file reveals only its total size.

The app has no internet permission, and the build fails if one is added.

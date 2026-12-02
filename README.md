# S.K.A.M — Stop Knowing About Me

The Android app of SKAM, an end-to-end encrypted messenger with a built-in self-custody crypto wallet.
This repository is the source code of the app as it is published on Google Play (`skam.messenger`) and on
[skammessenger.com](https://skammessenger.com) (`com.skammessenger.app`). The server is not part of it.

Operator: LIMITED LIABILITY COMPANY "S.K.A.M - Digital", Kyiv, Ukraine.

## What you can check here

- **Encryption happens on the phone.** Direct chats use the Olm protocol through
  [vodozemac](https://github.com/matrix-org/vodozemac) (`android/native/skam-ratchet`), groups use group keys
  sent over those encrypted channels, files are encrypted before upload. The server relays and stores only
  ciphertext; see `android/app/src/main/java/com/skammessenger/ratchet` and `history`.
- **Keys never leave the device.** Account and wallet keys are created and sealed on the phone
  (`history/VaultCrypto.kt`, `wallet/WalletSealedCustody.kt`).
- **The wallet is self-custody.** Transactions are built and signed on the phone with
  [Trust Wallet Core](https://github.com/trustwallet/wallet-core) and sent directly to public blockchain
  nodes (`wallet/`).
- **No ads, no analytics, no advertising ID.**

The privacy policy, the terms of service, the wallet terms and the community rules the app shows are in `public/`.

## Building

Requirements: JDK 17, Android SDK 36, Android NDK 28.0.12674087.

```sh
cd android
./gradlew assembleDebug
```

- **Push notifications** need your own Firebase project: put its `google-services.json` in `android/app/`.
  Without it the app builds and works, but receives no push notifications.
- **Trust Wallet Core** is built from source at the commit pinned in `wallet/wallet-core.lock.json`; the build
  checks the SHA-256 of `wallet-core-4.8.3.aar` and `wallet-core-proto-4.8.3.jar` in `.cache/wallet-android/`.
- **libsodium** and the **vodozemac adapter** are included as prebuilt libraries with their build provenance
  (`android/native/*/provenance.json`); the adapter's Rust source is in `android/native/skam-ratchet`.
- Release signing reads its keystore from environment variables (`android/RELEASE-SIGNING.md`); debug builds
  need nothing.

Builds made from this repository connect to the production server `app.skammessenger.com`.

## Reporting a vulnerability

Write to **support@skammessenger.com** with «Security» in the subject. Please do not open a public issue for a
vulnerability.

## Licence

Copyright © 2026 LIMITED LIABILITY COMPANY "S.K.A.M - Digital".

This program is free software: you can redistribute it and/or modify it under the terms of the GNU General
Public License as published by the Free Software Foundation, either version 3 of the License, or (at your
option) any later version. See [LICENSE](LICENSE).

Third-party components keep their own licences: see `android/app/src/main/assets/wallet-licenses/`,
`android/FONT-LICENSES.md`, `android/NEUCHA-OFL.txt`, `android/native/libsodium/1.0.21/LICENSE`, and the app's
Settings → About → Open-source licences.

The name S.K.A.M, the logo and the app icons are not covered by the GPL and may not be used for other apps.

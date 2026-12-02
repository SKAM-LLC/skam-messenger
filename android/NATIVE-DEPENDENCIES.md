# Android native dependencies

The Android application supports **Android 7.0 and newer (API 24+)**. The supported ABIs are `arm64-v8a`, `armeabi-v7a`, `x86_64`, and `x86`; each must contain all three native libraries.

## 16 KB pages

AGP 8.2.1 remains pinned. `jniLibs.useLegacyPackaging=true` compresses native libraries, so Android extracts them before loading. This is the [official supported alternative for older AGP](https://developer.android.com/guide/practices/page-sizes). It uses more installed storage than direct mapping from an uncompressed APK. Every 64-bit ELF still requires compatible LOAD alignment; compression cannot fix an incompatible ELF.

JNA 5.17.0 contains both upstream Android 16 KB loading fixes. The existing WebRTC 144.7559.09 has 16 KB LOAD alignment in both 64-bit ABIs. Android's 16 KB requirement concerns arm64 and x86_64; 32-bit WebRTC retains its upstream 4 KB alignment.

Lazysodium Android 5.2.0 requires [API 24 and JNA 5.17](https://github.com/terl/lazysodium-android/releases/tag/v5.2.0). Its Java binding is retained, while the original native libsodium 1.0.20 is replaced by a local build of the **signed upstream libsodium 1.0.21 source**. `native-sodium.gradle` checks the official AAR SHA256, removes every original JNI entry, validates the four replacement hashes and creates a deterministic derived AAR. Missing or mismatching binaries fail the build.

## Security scope

[CVE-2025-69277](https://00f.net/2025/12/30/libsodium-vulnerability/) fixes an Edwards25519 subgroup check. Ordinary `crypto_sign_*` signing/verification is not affected according to the author. However, the old [Ed25519 → Curve25519 conversion implementation](https://github.com/jedisct1/libsodium/blob/1.0.20-RELEASE/src/libsodium/crypto_sign/ed25519/ref10/keypair.c) calls the same internal subgroup checker. The application uses that conversion for peer public keys, so it must use the corrected core. This upgrade retains formats and keys; it does not migrate stored data.

The app uses Ed25519 signatures and key conversion, Curve25519 boxes/sealed boxes, XSalsa20-Poly1305 secret boxes, XChaCha20-Poly1305 group encryption, BLAKE2b hashing, Argon2id password derivation and secure random bytes. It does not use SecretStream structures. A library version string alone does not prove this CVE exists: stable patched builds can retain `1.0.20`; use the upstream regression vector as well.

## Reproduce the native core

The build runs on Linux with Python 3.12+, Node, curl and standard POSIX tools. It installs nothing globally. Google NDK r30 supplies Clang and GNU make; the script downloads pinned archives and verifies the Google published SHA1, source SHA256, and the author's Minisign signature using Node's Ed25519 implementation. The source and NDK archives remain in the specified build directory. Rebuilds require a fresh directory: reusing extracted source, NDK or output trees is rejected, so modified cached source cannot inherit a trusted archive's provenance. Verified archive files themselves can be reused.

```sh
mkdir -p /absolute/staging/native-build
cp scripts/verify-sodium-source.mjs /absolute/staging/native-build/
sh scripts/build-native-sodium.sh /absolute/staging/native-build
```

For a shared build host, run inside a resource-limited scope/container. The verification run uses one make job, CPU quota 30%, maximum memory 450 MB, no swap, Nice 15 and idle I/O priority. Do not run an unrestricted build on the application server.

The output archive contains four `libsodium.so` files, readelf reports and `provenance.json`. Import it using `scripts/import-native-sodium.py ARCHIVE --sha256 REVIEWED_BUILD_ARCHIVE_HASH --recipe EXACT_EXECUTED_SCRIPT`, which accepts only the expected files, source/toolchain provenance and native hashes. Its target is `android/native/libsodium/1.0.21/`. `build-recipe.executed.txt` records the exact historical recipe for auditing; use the current `scripts/build-native-sodium.sh` for future rebuilds. Review these files as a dependency update. Re-run this build for another version; do not replace a binary from an unknown prebuilt package.

```sh
python scripts/test-apk-page-size.py android/app/build/outputs/apk/debug/app-debug.apk --native-provenance android/native/libsodium/1.0.21/provenance.json --output artifacts/apk-16kb-final.json
# SDK build-tools 35+:
zipalign -c -P 16 -v 4 android/app/build/outputs/apk/debug/app-debug.apk
```

The Python report records actual ELF LOAD segments, RELRO padding, native file hashes and APK ZIP offsets. Runtime checks on the phone are still required for native loading, cryptographic interoperability, calls and file export; build-time alignment checks alone cannot establish those behaviours. Repeat these checks on the final signed release APK/AAB output.

The Android instrumentation fixtures use only public test identities. Use the isolated device-test build (`-PskamQa=true -PskamDeviceTests=true`), with application ID `com.skammessenger.securitytest`, rather than instrumenting the personal application. Select the disposable device explicitly. The crypto classes do not read real account storage or use the network; instrumentation restarts the isolated target process.

`NativeSodiumCompatibilityTest` covers packaged JNI compatibility, `GroupNumericBridgeTest` exercises real numeric-context PluginCalls, and `GroupDecryptNegativeTest` checks untagged/foreign-domain signatures, author/context/ciphertext tampering, AEAD and malformed inputs through the real production plugin. See [the package 3 review and execution procedure](../docs/security/NATIVE-GROUP-DECRYPT-REVIEW-2026-09-30.md) for the precise scope, integration prerequisites and remaining runtime acceptance. A successful compile or JavaScript fixture run is not a native instrumentation pass.

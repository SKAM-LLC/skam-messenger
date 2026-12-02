Olm v1 fixtures written by the skam-ratchet crate at commit 772d08f (vodozemac 0.11.1, features = ["precomputed-tables"] only,
BEFORE experimental-session-config was enabled). Pickle key = 32 x 0x07; public test material, no secrets.
The post-feature build must keep loading the account pickle and decrypting olm-v1-message.bin ("fixture")
with olm-v1-session.pickle: test core::tests::olm_v1_fixture_pickles_still_load_and_decrypt.
Reported crate version at generation: skam-ratchet 0.1.0 / vodozemac 0.11.1 (olm v1)

olm-prekey-vectors.json: real Olm pre-key packets (version 0x03 + protobuf fields 1-4) and two normal messages from the
ignored host test core::tests::write_olm_prekey_vectors (vodozemac 0.11.1, random session keys, no account material).
Consumed by scripts/test-olm-prekey-header.mjs as differential vectors for public/js/olm-prekey-header.js.
Regenerate: cargo test --lib write_olm_prekey_vectors -- --ignored

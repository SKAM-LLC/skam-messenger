//! skam-ratchet: a deliberately small adapter over vodozemac's Olm implementation.
//!
//! Design rules (see docs/security/FORWARD-SECRECY-ADR-2026-09-30.md):
//! - No cryptographic construction of our own: every primitive comes from vodozemac.
//! - Stateless FFI: pickle in, advanced pickle out. The Kotlin side owns persistence
//!   and commits new state together with the ciphertext before any network send.
//! - Nothing crosses the boundary unencrypted except what the caller asked for
//!   (plaintext of a decrypt, public keys, signatures).
//! - A panic never unwinds into the JVM: every entry point is wrapped.

pub mod core;

// The same JNI entry points serve the Windows desktop core (desktop/core, a JVM sidecar of the Tauri window).
#[cfg(any(target_os = "android", target_os = "windows"))]
mod android {
    use crate::core::{self, Error};
    use jni::objects::{JByteArray, JClass, JString};
    use jni::sys::{jbyteArray, jint, jlong, jstring};
    use jni::JNIEnv;
    use std::panic::{catch_unwind, AssertUnwindSafe};
    use zeroize::Zeroizing;

    const EXCEPTION: &str = "com/skammessenger/ratchet/RatchetException";

    /// The Rust copy of a Java argument (a pickle, the pickle key, a plaintext) is wiped when the call ends
    /// (point 50, 2026-10-13): the Kotlin side wipes its own arrays, this copy used to stay in freed memory.
    fn bytes(env: &JNIEnv, array: &JByteArray) -> Result<Zeroizing<Vec<u8>>, Error> {
        env.convert_byte_array(array).map(Zeroizing::new).map_err(|_| Error::Internal)
    }

    /// Runs `f`, converting both `Err` and panics into a thrown RatchetException.
    /// Returns a null reference after throwing, which the JVM turns into the exception.
    fn call_bytes<F>(mut env: JNIEnv, f: F) -> jbyteArray
    where
        F: FnOnce(&JNIEnv) -> Result<Vec<u8>, Error>,
    {
        let outcome = catch_unwind(AssertUnwindSafe(|| f(&env)));
        match outcome {
            // The result (an advanced pickle, a plaintext, an exported key) is wiped once copied into the Java array.
            Ok(Ok(out)) => match env.byte_array_from_slice(&Zeroizing::new(out)) {
                Ok(array) => array.into_raw(),
                Err(_) => throw(&mut env, Error::Internal),
            },
            Ok(Err(e)) => throw(&mut env, e),
            Err(_) => throw(&mut env, Error::Internal),
        }
    }

    fn call_string<F>(mut env: JNIEnv, f: F) -> jstring
    where
        F: FnOnce(&JNIEnv) -> Result<String, Error>,
    {
        let outcome = catch_unwind(AssertUnwindSafe(|| f(&env)));
        match outcome {
            Ok(Ok(out)) => match env.new_string(out) {
                Ok(s) => s.into_raw(),
                Err(_) => throw(&mut env, Error::Internal) as jstring,
            },
            Ok(Err(e)) => throw(&mut env, e) as jstring,
            Err(_) => throw(&mut env, Error::Internal) as jstring,
        }
    }

    fn throw(env: &mut JNIEnv, e: Error) -> jbyteArray {
        // Only a short code crosses the boundary: never pickle contents or key bytes.
        let _ = env.throw_new(EXCEPTION, e.code());
        std::ptr::null_mut()
    }

    macro_rules! bytes_fn {
        ($name:ident, |$env:ident, $($arg:ident),*| $body:expr) => {
            #[no_mangle]
            pub extern "system" fn $name<'l>(env: JNIEnv<'l>, _class: JClass<'l>, $($arg: JByteArray<'l>),*) -> jbyteArray {
                call_bytes(env, |$env| { $(let $arg = bytes($env, &$arg)?;)* $body })
            }
        };
    }

    #[no_mangle]
    pub extern "system" fn Java_com_skammessenger_ratchet_RatchetNative_version<'l>(env: JNIEnv<'l>, _class: JClass<'l>) -> jstring {
        call_string(env, |_| Ok(core::version().to_string()))
    }

    bytes_fn!(Java_com_skammessenger_ratchet_RatchetNative_accountNew, |env, key| core::account_new(&key));
    bytes_fn!(Java_com_skammessenger_ratchet_RatchetNative_accountIdentityKeys, |env, pickle, key| core::account_identity_keys(&pickle, &key));
    bytes_fn!(Java_com_skammessenger_ratchet_RatchetNative_accountSign, |env, pickle, key, message| core::account_sign(&pickle, &key, &message));
    bytes_fn!(Java_com_skammessenger_ratchet_RatchetNative_accountOneTimeKeys, |env, pickle, key| core::account_one_time_keys(&pickle, &key));
    bytes_fn!(Java_com_skammessenger_ratchet_RatchetNative_accountGenerateFallbackKey, |env, pickle, key| core::account_generate_fallback_key(&pickle, &key));
    bytes_fn!(Java_com_skammessenger_ratchet_RatchetNative_accountMarkPublished, |env, pickle, key| core::account_mark_published(&pickle, &key));
    bytes_fn!(Java_com_skammessenger_ratchet_RatchetNative_accountKeyCounts, |env, pickle, key| core::account_key_counts(&pickle, &key));
    bytes_fn!(Java_com_skammessenger_ratchet_RatchetNative_accountForgetFallbackKey, |env, pickle, key| core::account_forget_fallback_key(&pickle, &key));
    bytes_fn!(Java_com_skammessenger_ratchet_RatchetNative_sessionCreateOutbound, |env, account, key, their_identity, their_one_time|
        core::session_create_outbound(&account, &key, &their_identity, &their_one_time));
    bytes_fn!(Java_com_skammessenger_ratchet_RatchetNative_sessionCreateInbound, |env, account, key, their_identity, pre_key|
        core::session_create_inbound(&account, &key, &their_identity, &pre_key));
    bytes_fn!(Java_com_skammessenger_ratchet_RatchetNative_sessionEncrypt, |env, session, key, plaintext| core::session_encrypt(&session, &key, &plaintext));
    bytes_fn!(Java_com_skammessenger_ratchet_RatchetNative_preKeyMessageInfo, |env, message| core::prekey_message_info(&message));
    bytes_fn!(Java_com_skammessenger_ratchet_RatchetNative_groupOutboundNew, |env, key| core::group_outbound_new(&key));
    bytes_fn!(Java_com_skammessenger_ratchet_RatchetNative_groupOutboundInfo, |env, pickle, key| core::group_outbound_info(&pickle, &key));
    bytes_fn!(Java_com_skammessenger_ratchet_RatchetNative_groupEncrypt, |env, pickle, key, plaintext| core::group_encrypt(&pickle, &key, &plaintext));
    bytes_fn!(Java_com_skammessenger_ratchet_RatchetNative_groupInboundNew, |env, session_key, key| core::group_inbound_new(&session_key, &key));
    bytes_fn!(Java_com_skammessenger_ratchet_RatchetNative_groupInboundImport, |env, exported, key| core::group_inbound_import(&exported, &key));
    bytes_fn!(Java_com_skammessenger_ratchet_RatchetNative_groupInboundInfo, |env, pickle, key| core::group_inbound_info(&pickle, &key));
    bytes_fn!(Java_com_skammessenger_ratchet_RatchetNative_groupDecrypt, |env, pickle, key, message| core::group_decrypt(&pickle, &key, &message));
    bytes_fn!(Java_com_skammessenger_ratchet_RatchetNative_groupInboundCompare, |env, pickle, other, key| core::group_inbound_compare(&pickle, &other, &key));

    #[no_mangle]
    pub extern "system" fn Java_com_skammessenger_ratchet_RatchetNative_groupExportAt<'l>(
        env: JNIEnv<'l>, _class: JClass<'l>, pickle: JByteArray<'l>, key: JByteArray<'l>, index: jlong,
    ) -> jbyteArray {
        call_bytes(env, |env| {
            let pickle = bytes(env, &pickle)?;
            let key = bytes(env, &key)?;
            let index = u32::try_from(index).map_err(|_| Error::InvalidArgument)?;
            core::group_export_at(&pickle, &key, index)
        })
    }

    #[no_mangle]
    pub extern "system" fn Java_com_skammessenger_ratchet_RatchetNative_groupAdvanceTo<'l>(
        env: JNIEnv<'l>, _class: JClass<'l>, pickle: JByteArray<'l>, key: JByteArray<'l>, index: jlong,
    ) -> jbyteArray {
        call_bytes(env, |env| {
            let pickle = bytes(env, &pickle)?;
            let key = bytes(env, &key)?;
            let index = u32::try_from(index).map_err(|_| Error::InvalidArgument)?;
            core::group_advance_to(&pickle, &key, index)
        })
    }

    #[no_mangle]
    pub extern "system" fn Java_com_skammessenger_ratchet_RatchetNative_accountGenerateOneTimeKeys<'l>(
        env: JNIEnv<'l>, _class: JClass<'l>, pickle: JByteArray<'l>, key: JByteArray<'l>, count: jint,
    ) -> jbyteArray {
        call_bytes(env, |env| {
            let pickle = bytes(env, &pickle)?;
            let key = bytes(env, &key)?;
            let count = usize::try_from(count).map_err(|_| Error::InvalidArgument)?;
            core::account_generate_one_time_keys(&pickle, &key, count)
        })
    }

    #[no_mangle]
    pub extern "system" fn Java_com_skammessenger_ratchet_RatchetNative_sessionDecrypt<'l>(
        env: JNIEnv<'l>, _class: JClass<'l>, session: JByteArray<'l>, key: JByteArray<'l>, message_type: jint, ciphertext: JByteArray<'l>,
    ) -> jbyteArray {
        call_bytes(env, |env| {
            let session = bytes(env, &session)?;
            let key = bytes(env, &key)?;
            let ciphertext = bytes(env, &ciphertext)?;
            let message_type = usize::try_from(message_type).map_err(|_| Error::InvalidArgument)?;
            core::session_decrypt(&session, &key, message_type, &ciphertext)
        })
    }

    #[no_mangle]
    pub extern "system" fn Java_com_skammessenger_ratchet_RatchetNative_sessionId<'l>(
        env: JNIEnv<'l>, _class: JClass<'l>, session: JByteArray<'l>, key: JByteArray<'l>,
    ) -> jstring {
        call_string(env, |env| {
            let session = bytes(env, &session)?;
            let key = bytes(env, &key)?;
            core::session_id(&session, &key)
        })
    }

    // JString is imported for completeness of the jni surface; no string inputs exist today.
    #[allow(dead_code)]
    fn _unused(_: JString) {}
}

//! Pure-Rust core: byte slices in, framed byte vectors out. No JNI types here so the
//! same code is exercised by `cargo test` on the build host and by the Android tests.

use std::collections::BTreeMap;

use vodozemac::olm::{Account, AccountPickle, OlmMessage, PreKeyMessage, Session, SessionConfig, SessionPickle};
use vodozemac::Curve25519PublicKey;
use zeroize::Zeroizing;

/// Reported to the app and to diagnostics; the exact dependency pin lives in Cargo.lock
/// and provenance.json, this string is informational only.
pub const VERSION: &str = concat!("skam-ratchet ", env!("CARGO_PKG_VERSION"), " / vodozemac 0.11.1 (olm v1, megolm v2)");

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Error {
    InvalidArgument,
    InvalidKey,
    InvalidPickle,
    InvalidMessage,
    SessionCreation,
    Encrypt,
    Decrypt,
    /// Generating more one-time keys would evict stored ones (vodozemac keeps up to 5000): nothing was saved.
    Capacity,
    Internal,
}

impl Error {
    /// Short stable codes for the Kotlin side. Never carries data.
    pub fn code(&self) -> &'static str {
        match self {
            Error::InvalidArgument => "invalid_argument",
            Error::InvalidKey => "invalid_key",
            Error::InvalidPickle => "invalid_pickle",
            Error::InvalidMessage => "invalid_message",
            Error::SessionCreation => "session_creation",
            Error::Encrypt => "encrypt",
            Error::Decrypt => "decrypt",
            Error::Capacity => "capacity",
            Error::Internal => "internal",
        }
    }
}

pub fn version() -> &'static str {
    VERSION
}

// ---------- framing ----------

fn frame(out: &mut Vec<u8>, part: &[u8]) {
    out.extend_from_slice(&(part.len() as u32).to_be_bytes());
    out.extend_from_slice(part);
}

/// `frame` of every part into a buffer of the exact final size, for results holding a secret (a plaintext, a session
/// key): a growing Vec moves its contents and leaves the old copy in freed memory (point 50, 2026-10-14).
fn framed(parts: &[&[u8]]) -> Vec<u8> {
    let mut out = Vec::with_capacity(parts.iter().map(|part| 4 + part.len()).sum());
    for part in parts {
        frame(&mut out, part);
    }
    out
}

/// Inverse of `frame`; used by tests and available to any non-JNI caller.
pub fn unframe(packed: &[u8]) -> Result<Vec<Vec<u8>>, Error> {
    let mut parts = Vec::new();
    let mut rest = packed;
    while !rest.is_empty() {
        if rest.len() < 4 {
            return Err(Error::InvalidArgument);
        }
        let len = u32::from_be_bytes([rest[0], rest[1], rest[2], rest[3]]) as usize;
        rest = &rest[4..];
        if rest.len() < len {
            return Err(Error::InvalidArgument);
        }
        parts.push(rest[..len].to_vec());
        rest = &rest[len..];
    }
    Ok(parts)
}

// ---------- pickles ----------

fn pickle_key(key: &[u8]) -> Result<Zeroizing<[u8; 32]>, Error> {
    let array: [u8; 32] = key.try_into().map_err(|_| Error::InvalidKey)?;
    Ok(Zeroizing::new(array))
}

fn load_account(pickle: &[u8], key: &[u8]) -> Result<Account, Error> {
    let key = pickle_key(key)?;
    let text = std::str::from_utf8(pickle).map_err(|_| Error::InvalidPickle)?;
    let pickle = AccountPickle::from_encrypted(text, &key).map_err(|_| Error::InvalidPickle)?;
    Ok(Account::from_pickle(pickle))
}

fn save_account(account: &Account, key: &[u8]) -> Result<Vec<u8>, Error> {
    let key = pickle_key(key)?;
    Ok(account.pickle().encrypt(&key).into_bytes())
}

fn load_session(pickle: &[u8], key: &[u8]) -> Result<Session, Error> {
    let key = pickle_key(key)?;
    let text = std::str::from_utf8(pickle).map_err(|_| Error::InvalidPickle)?;
    let pickle = SessionPickle::from_encrypted(text, &key).map_err(|_| Error::InvalidPickle)?;
    Ok(Session::from_pickle(pickle))
}

fn save_session(session: &Session, key: &[u8]) -> Result<Vec<u8>, Error> {
    let key = pickle_key(key)?;
    Ok(session.pickle().encrypt(&key).into_bytes())
}

fn curve_key(bytes: &[u8]) -> Result<Curve25519PublicKey, Error> {
    Curve25519PublicKey::from_slice(bytes).map_err(|_| Error::InvalidKey)
}

/// Sorted by key id so repeated calls produce identical bytes.
fn frame_keys(out: &mut Vec<u8>, keys: BTreeMap<String, [u8; 32]>) {
    for (id, public) in keys {
        frame(out, id.as_bytes());
        frame(out, &public);
    }
}

// ---------- account ----------

pub fn account_new(key: &[u8]) -> Result<Vec<u8>, Error> {
    let account = Account::new();
    save_account(&account, key)
}

pub fn account_identity_keys(pickle: &[u8], key: &[u8]) -> Result<Vec<u8>, Error> {
    let account = load_account(pickle, key)?;
    let mut out = Vec::with_capacity(72);
    frame(&mut out, account.ed25519_key().as_bytes());
    frame(&mut out, &account.curve25519_key().to_bytes());
    Ok(out)
}

pub fn account_sign(pickle: &[u8], key: &[u8], message: &[u8]) -> Result<Vec<u8>, Error> {
    let account = load_account(pickle, key)?;
    Ok(account.sign(message).to_bytes().to_vec())
}

pub fn account_generate_one_time_keys(pickle: &[u8], key: &[u8], count: usize) -> Result<Vec<u8>, Error> {
    if count == 0 || count > 100 {
        return Err(Error::InvalidArgument);
    }
    let mut account = load_account(pickle, key)?;
    // Review 3ffb069 D4: never commit an eviction silently; the caller publishes or defers instead.
    let result = account.generate_one_time_keys(count);
    if !result.removed.is_empty() {
        return Err(Error::Capacity);
    }
    let created = result.created;
    let mut out = Vec::new();
    frame(&mut out, &save_account(&account, key)?);
    let keys = account
        .one_time_keys()
        .into_iter()
        .filter(|(_, public)| created.contains(public))
        .map(|(id, public)| (id.to_base64(), public.to_bytes()))
        .collect();
    frame_keys(&mut out, keys);
    Ok(out)
}

pub fn account_one_time_keys(pickle: &[u8], key: &[u8]) -> Result<Vec<u8>, Error> {
    let account = load_account(pickle, key)?;
    let mut out = Vec::new();
    let keys = account.one_time_keys().into_iter().map(|(id, public)| (id.to_base64(), public.to_bytes())).collect();
    frame_keys(&mut out, keys);
    Ok(out)
}

/// Frames: stored one-time keys (u32 BE), unpublished one-time keys (u32 BE), recommended
/// publication target (u32 BE, vodozemac max_number_of_one_time_keys = 50). The store itself
/// holds up to 5000 keys; generation that would evict returns Capacity.
pub fn account_key_counts(pickle: &[u8], key: &[u8]) -> Result<Vec<u8>, Error> {
    let account = load_account(pickle, key)?;
    let mut out = Vec::new();
    frame(&mut out, &(account.stored_one_time_key_count() as u32).to_be_bytes());
    frame(&mut out, &(account.one_time_keys().len() as u32).to_be_bytes());
    frame(&mut out, &(account.max_number_of_one_time_keys() as u32).to_be_bytes());
    Ok(out)
}

/// Frames: new pickle, forgot flag (1 byte). Drops the PREVIOUS fallback key only; the current
/// one stays. A narrow primitive: the retirement policy that may call it is still under review.
pub fn account_forget_fallback_key(pickle: &[u8], key: &[u8]) -> Result<Vec<u8>, Error> {
    let mut account = load_account(pickle, key)?;
    let forgot = account.forget_fallback_key();
    let mut out = Vec::new();
    frame(&mut out, &save_account(&account, key)?);
    frame(&mut out, &[u8::from(forgot)]);
    Ok(out)
}

pub fn account_generate_fallback_key(pickle: &[u8], key: &[u8]) -> Result<Vec<u8>, Error> {
    let mut account = load_account(pickle, key)?;
    account.generate_fallback_key();
    let mut out = Vec::new();
    frame(&mut out, &save_account(&account, key)?);
    let keys = account.fallback_key().into_iter().map(|(id, public)| (id.to_base64(), public.to_bytes())).collect();
    frame_keys(&mut out, keys);
    Ok(out)
}

pub fn account_mark_published(pickle: &[u8], key: &[u8]) -> Result<Vec<u8>, Error> {
    let mut account = load_account(pickle, key)?;
    account.mark_keys_as_published();
    save_account(&account, key)
}

// ---------- sessions ----------

pub fn session_create_outbound(account: &[u8], key: &[u8], their_identity: &[u8], their_one_time: &[u8]) -> Result<Vec<u8>, Error> {
    let account = load_account(account, key)?;
    let session = account
        .create_outbound_session(SessionConfig::version_1(), curve_key(their_identity)?, curve_key(their_one_time)?)
        .map_err(|_| Error::SessionCreation)?;
    save_session(&session, key)
}

pub fn session_create_inbound(account: &[u8], key: &[u8], their_identity: &[u8], pre_key: &[u8]) -> Result<Vec<u8>, Error> {
    let mut account = load_account(account, key)?;
    let message = PreKeyMessage::from_bytes(pre_key).map_err(|_| Error::InvalidMessage)?;
    let result = account
        .create_inbound_session(SessionConfig::version_1(), curve_key(their_identity)?, &message)
        .map_err(|_| Error::SessionCreation)?;
    let plaintext = Zeroizing::new(result.plaintext);
    Ok(framed(&[&save_account(&account, key)?, &save_session(&result.session, key)?, &plaintext]))
}

pub fn session_encrypt(session: &[u8], key: &[u8], plaintext: &[u8]) -> Result<Vec<u8>, Error> {
    let mut session = load_session(session, key)?;
    let message = session.encrypt(plaintext).map_err(|_| Error::Encrypt)?;
    let (message_type, ciphertext) = message.to_parts();
    let mut out = Vec::new();
    frame(&mut out, &save_session(&session, key)?);
    frame(&mut out, &[u8::try_from(message_type).map_err(|_| Error::Internal)?]);
    frame(&mut out, &ciphertext);
    Ok(out)
}

pub fn session_decrypt(session: &[u8], key: &[u8], message_type: usize, ciphertext: &[u8]) -> Result<Vec<u8>, Error> {
    let mut session = load_session(session, key)?;
    let message = OlmMessage::from_parts(message_type, ciphertext).map_err(|_| Error::InvalidMessage)?;
    let plaintext = Zeroizing::new(session.decrypt(&message).map_err(|_| Error::Decrypt)?);
    Ok(framed(&[&save_session(&session, key)?, &plaintext]))
}

pub fn session_id(session: &[u8], key: &[u8]) -> Result<String, Error> {
    Ok(load_session(session, key)?.session_id())
}

pub fn prekey_message_info(bytes: &[u8]) -> Result<Vec<u8>, Error> {
    let message = PreKeyMessage::from_bytes(bytes).map_err(|_| Error::InvalidMessage)?;
    let mut out = Vec::new();
    frame(&mut out, message.session_id().as_bytes());
    frame(&mut out, &message.identity_key().to_bytes());
    frame(&mut out, &message.one_time_key().to_bytes());
    Ok(out)
}

// ---------- megolm (groups) ----------
//
// Sender-side outbound sessions and receiver-side inbound sessions, same
// pickle-in/pickle-out contract. Megolm itself does NOT reject replays: the
// caller must dedup by (session id, message index). Forward secrecy for an
// inbound session starts at its first known index; call group_advance_to once
// older messages are durably stored to drop the ability to decrypt them.

use vodozemac::megolm::{
    ExportedSessionKey, GroupSession, GroupSessionPickle, InboundGroupSession, InboundGroupSessionPickle, MegolmMessage,
    SessionConfig as MegolmConfig, SessionKey, SessionOrdering,
};

fn load_outbound(pickle: &[u8], key: &[u8]) -> Result<GroupSession, Error> {
    let key = pickle_key(key)?;
    let text = std::str::from_utf8(pickle).map_err(|_| Error::InvalidPickle)?;
    Ok(GroupSession::from_pickle(GroupSessionPickle::from_encrypted(text, &key).map_err(|_| Error::InvalidPickle)?))
}

fn save_outbound(session: &GroupSession, key: &[u8]) -> Result<Vec<u8>, Error> {
    let key = pickle_key(key)?;
    Ok(session.pickle().encrypt(&key).into_bytes())
}

fn load_inbound(pickle: &[u8], key: &[u8]) -> Result<InboundGroupSession, Error> {
    let key = pickle_key(key)?;
    let text = std::str::from_utf8(pickle).map_err(|_| Error::InvalidPickle)?;
    Ok(InboundGroupSession::from_pickle(InboundGroupSessionPickle::from_encrypted(text, &key).map_err(|_| Error::InvalidPickle)?))
}

fn save_inbound(session: &InboundGroupSession, key: &[u8]) -> Result<Vec<u8>, Error> {
    let key = pickle_key(key)?;
    Ok(session.pickle().encrypt(&key).into_bytes())
}

fn u32_frame(n: u32) -> [u8; 4] {
    n.to_be_bytes()
}

pub fn group_outbound_new(key: &[u8]) -> Result<Vec<u8>, Error> {
    save_outbound(&GroupSession::new(MegolmConfig::version_2()), key)
}

/// Frames: session id (utf8), next message index (u32 BE), session key bytes (secret: share only over Olm).
pub fn group_outbound_info(pickle: &[u8], key: &[u8]) -> Result<Vec<u8>, Error> {
    let session = load_outbound(pickle, key)?;
    let shared = Zeroizing::new(session.session_key().to_bytes());
    Ok(framed(&[session.session_id().as_bytes(), &u32_frame(session.message_index()), &shared]))
}

/// Frames: new pickle, message index used (u32 BE), Megolm message bytes.
pub fn group_encrypt(pickle: &[u8], key: &[u8], plaintext: &[u8]) -> Result<Vec<u8>, Error> {
    let mut session = load_outbound(pickle, key)?;
    let index = session.message_index();
    let message = session.encrypt(plaintext);
    let mut out = Vec::new();
    frame(&mut out, &save_outbound(&session, key)?);
    frame(&mut out, &u32_frame(index));
    frame(&mut out, &message.to_bytes());
    Ok(out)
}

pub fn group_inbound_new(session_key: &[u8], key: &[u8]) -> Result<Vec<u8>, Error> {
    let shared = SessionKey::from_bytes(session_key).map_err(|_| Error::InvalidKey)?;
    save_inbound(&InboundGroupSession::new(&shared, MegolmConfig::version_2()), key)
}

pub fn group_inbound_import(exported: &[u8], key: &[u8]) -> Result<Vec<u8>, Error> {
    let shared = ExportedSessionKey::from_bytes(exported).map_err(|_| Error::InvalidKey)?;
    save_inbound(&InboundGroupSession::import(&shared, MegolmConfig::version_2()), key)
}

/// Frames: session id (utf8), first known index (u32 BE).
pub fn group_inbound_info(pickle: &[u8], key: &[u8]) -> Result<Vec<u8>, Error> {
    let session = load_inbound(pickle, key)?;
    let mut out = Vec::new();
    frame(&mut out, session.session_id().as_bytes());
    frame(&mut out, &u32_frame(session.first_known_index()));
    Ok(out)
}

/// Frames: new pickle, plaintext, message index (u32 BE). Replays are NOT rejected here.
pub fn group_decrypt(pickle: &[u8], key: &[u8], message: &[u8]) -> Result<Vec<u8>, Error> {
    let mut session = load_inbound(pickle, key)?;
    let message = MegolmMessage::from_bytes(message).map_err(|_| Error::InvalidMessage)?;
    let decrypted = session.decrypt(&message).map_err(|_| Error::Decrypt)?;
    let plaintext = Zeroizing::new(decrypted.plaintext);
    Ok(framed(&[&save_inbound(&session, key)?, &plaintext, &u32_frame(decrypted.message_index)]))
}

/// Exported key readable from the given index on (for a newcomer); InvalidArgument if the session cannot reach it.
pub fn group_export_at(pickle: &[u8], key: &[u8], index: u32) -> Result<Vec<u8>, Error> {
    let mut session = load_inbound(pickle, key)?;
    let exported = session.export_at(index).ok_or(Error::InvalidArgument)?;
    Ok(Zeroizing::new(exported.to_bytes()).to_vec())
}

/// Frames: new pickle, advanced flag (1 byte). Drops the ability to decrypt below the given index.
pub fn group_advance_to(pickle: &[u8], key: &[u8], index: u32) -> Result<Vec<u8>, Error> {
    let mut session = load_inbound(pickle, key)?;
    let advanced = session.advance_to(index);
    let mut out = Vec::new();
    frame(&mut out, &save_inbound(&session, key)?);
    frame(&mut out, &[u8::from(advanced)]);
    Ok(out)
}

/// One byte: 0 unconnected (another ratchet, even under the same session signing key),
/// 1 equal, 2 `pickle` starts earlier than `other`, 3 later. Connected = the same session; the
/// caller keeps whatever state and floor it already holds in that case.
pub fn group_inbound_compare(pickle: &[u8], other: &[u8], key: &[u8]) -> Result<Vec<u8>, Error> {
    let mut a = load_inbound(pickle, key)?;
    let mut b = load_inbound(other, key)?;
    let code = match a.compare(&mut b) {
        SessionOrdering::Unconnected => 0u8,
        SessionOrdering::Equal => 1,
        SessionOrdering::Better => 2,
        SessionOrdering::Worse => 3,
    };
    Ok(vec![code])
}

#[cfg(test)]
mod tests {
    use super::*;

    const KEY_A: [u8; 32] = [7u8; 32];
    const KEY_B: [u8; 32] = [9u8; 32];

    struct Peer {
        key: [u8; 32],
        account: Vec<u8>,
    }

    impl Peer {
        fn new(key: [u8; 32]) -> Self {
            Peer { key, account: account_new(&key).unwrap() }
        }
        fn curve(&self) -> Vec<u8> {
            unframe(&account_identity_keys(&self.account, &self.key).unwrap()).unwrap()[1].clone()
        }
        fn one_time_key(&mut self) -> Vec<u8> {
            let frames = unframe(&account_generate_one_time_keys(&self.account, &self.key, 1).unwrap()).unwrap();
            self.account = frames[0].clone();
            assert_eq!(frames.len(), 3, "pickle + (id, key)");
            frames[2].clone()
        }
    }

    /// Message type as the encrypt call reported it. Olm keeps emitting pre-key messages
    /// (type 0) until the sender has decrypted one reply, so callers must never guess.
    fn kind(enc: &[Vec<u8>]) -> usize {
        enc[1][0] as usize
    }

    /// Alice opens a session to Bob; returns (alice_session, bob_session) after the pre-key exchange.
    fn handshake(alice: &mut Peer, bob: &mut Peer) -> (Vec<u8>, Vec<u8>) {
        let otk = bob.one_time_key();
        let a_session = session_create_outbound(&alice.account, &alice.key, &bob.curve(), &otk).unwrap();
        let enc = unframe(&session_encrypt(&a_session, &alice.key, b"hello bob").unwrap()).unwrap();
        assert_eq!(enc[1], vec![0u8], "first message is a pre-key message");
        let info = unframe(&prekey_message_info(&enc[2]).unwrap()).unwrap();
        assert_eq!(info[1], alice.curve(), "routing info exposes the sender identity key");
        assert_eq!(info[2], otk, "and the one-time key that was consumed");
        let inbound = unframe(&session_create_inbound(&bob.account, &bob.key, &alice.curve(), &enc[2]).unwrap()).unwrap();
        assert_ne!(inbound[0], bob.account, "one-time key consumption advances the account pickle");
        assert_eq!(inbound[2], b"hello bob");
        bob.account = inbound[0].clone();
        (enc[0].clone(), inbound[1].clone())
    }

    #[test]
    fn loopback_both_directions() {
        let (mut alice, mut bob) = (Peer::new(KEY_A), Peer::new(KEY_B));
        let (a, b) = handshake(&mut alice, &mut bob);
        let reply = unframe(&session_encrypt(&b, &bob.key, b"hi alice").unwrap()).unwrap();
        assert_eq!(reply[1], vec![1u8], "after the handshake messages are normal type");
        let got = unframe(&session_decrypt(&a, &alice.key, 1, &reply[2]).unwrap()).unwrap();
        assert_eq!(got[1], b"hi alice");
        assert_eq!(session_id(&a, &alice.key).unwrap(), session_id(&b, &bob.key).unwrap());
    }

    #[test]
    fn later_state_cannot_decrypt_earlier_message() {
        let (mut alice, mut bob) = (Peer::new(KEY_A), Peer::new(KEY_B));
        let (a0, b0) = handshake(&mut alice, &mut bob);
        let m1 = unframe(&session_encrypt(&a0, &alice.key, b"one").unwrap()).unwrap();
        assert_eq!(kind(&m1), 0, "no reply received yet, so Alice still sends pre-key messages");
        let after = unframe(&session_decrypt(&b0, &bob.key, kind(&m1), &m1[2]).unwrap()).unwrap();
        assert_eq!(after[1], b"one");
        // The advanced pickle has erased the message key: replay must fail.
        assert_eq!(session_decrypt(&after[0], &bob.key, kind(&m1), &m1[2]).unwrap_err(), Error::Decrypt);
        // The pre-handshake pickle still can, which is why callers must persist the new one.
        assert!(session_decrypt(&b0, &bob.key, kind(&m1), &m1[2]).is_ok());
    }

    #[test]
    fn out_of_order_delivery_then_replay() {
        let (mut alice, mut bob) = (Peer::new(KEY_A), Peer::new(KEY_B));
        let (mut a, mut b) = handshake(&mut alice, &mut bob);
        let mut sent = Vec::new();
        for text in [b"m1".as_ref(), b"m2", b"m3"] {
            let enc = unframe(&session_encrypt(&a, &alice.key, text).unwrap()).unwrap();
            a = enc[0].clone();
            sent.push((kind(&enc), enc[2].clone()));
        }
        for index in [2usize, 0, 1] {
            let (kind, cipher) = &sent[index];
            let dec = unframe(&session_decrypt(&b, &bob.key, *kind, cipher).unwrap()).unwrap();
            b = dec[0].clone();
            assert_eq!(dec[1], format!("m{}", index + 1).as_bytes());
        }
        let (kind, cipher) = &sent[2];
        assert_eq!(session_decrypt(&b, &bob.key, *kind, cipher).unwrap_err(), Error::Decrypt);
    }

    #[test]
    fn wrong_pickle_key_and_tampering_are_rejected() {
        let (mut alice, mut bob) = (Peer::new(KEY_A), Peer::new(KEY_B));
        let (a, b) = handshake(&mut alice, &mut bob);
        assert_eq!(load_session(&a, &KEY_B).unwrap_err(), Error::InvalidPickle);
        assert_eq!(pickle_key(&[1u8; 31]).unwrap_err(), Error::InvalidKey);
        let enc = unframe(&session_encrypt(&a, &alice.key, b"x").unwrap()).unwrap();
        let mut bad = enc[2].clone();
        let last = bad.len() - 1;
        bad[last] ^= 0x01;
        assert_eq!(session_decrypt(&b, &bob.key, kind(&enc), &bad).unwrap_err(), Error::Decrypt);
        assert_eq!(session_decrypt(&b, &bob.key, 7, &enc[2]).unwrap_err(), Error::InvalidMessage);
        // Declaring the wrong (but valid) type is also just an undecodable message, not a crash.
        assert_eq!(session_decrypt(&b, &bob.key, 1 - kind(&enc), &enc[2]).unwrap_err(), Error::InvalidMessage);
    }

    #[test]
    fn one_time_key_is_consumed_once() {
        let (alice, mut bob) = (Peer::new(KEY_A), Peer::new(KEY_B));
        let otk = bob.one_time_key();
        let a = session_create_outbound(&alice.account, &alice.key, &bob.curve(), &otk).unwrap();
        let enc = unframe(&session_encrypt(&a, &alice.key, b"first").unwrap()).unwrap();
        let inbound = unframe(&session_create_inbound(&bob.account, &bob.key, &alice.curve(), &enc[2]).unwrap()).unwrap();
        // Same pre-key message against the advanced account: the key is gone.
        assert_eq!(
            session_create_inbound(&inbound[0], &bob.key, &alice.curve(), &enc[2]).unwrap_err(),
            Error::SessionCreation
        );
        // Mismatched claimed identity is refused before any key material is touched.
        assert_eq!(
            session_create_inbound(&bob.account, &bob.key, &bob.curve(), &enc[2]).unwrap_err(),
            Error::SessionCreation
        );
    }

    #[test]
    fn published_keys_are_cleared_and_fallback_exists() {
        let mut bob = Peer::new(KEY_B);
        bob.one_time_key();
        assert_eq!(unframe(&account_one_time_keys(&bob.account, &bob.key).unwrap()).unwrap().len(), 2);
        bob.account = account_mark_published(&bob.account, &bob.key).unwrap();
        assert!(unframe(&account_one_time_keys(&bob.account, &bob.key).unwrap()).unwrap().is_empty());
        let fallback = unframe(&account_generate_fallback_key(&bob.account, &bob.key).unwrap()).unwrap();
        assert_eq!(fallback.len(), 3);
        assert_eq!(fallback[2].len(), 32);
        assert!(matches!(account_generate_one_time_keys(&bob.account, &bob.key, 0), Err(Error::InvalidArgument)));
    }

    #[test]
    fn signatures_use_the_account_identity() {
        let alice = Peer::new(KEY_A);
        let sig = account_sign(&alice.account, &alice.key, b"SKAM-device-v2:test").unwrap();
        assert_eq!(sig.len(), 64);
        let ed = unframe(&account_identity_keys(&alice.account, &alice.key).unwrap()).unwrap()[0].clone();
        let public = vodozemac::Ed25519PublicKey::from_slice(ed.as_slice().try_into().unwrap()).unwrap();
        let signature = vodozemac::Ed25519Signature::from_slice(&sig).unwrap();
        assert!(public.verify(b"SKAM-device-v2:test", &signature).is_ok());
        assert!(public.verify(b"SKAM-device-v2:other", &signature).is_err());
    }

    fn be(v: &[u8]) -> u32 {
        u32::from_be_bytes([v[0], v[1], v[2], v[3]])
    }

    #[test]
    fn megolm_loopback_out_of_order_and_no_replay_protection() {
        let k = [5u8; 32];
        let mut out = group_outbound_new(&k).unwrap();
        let info = unframe(&group_outbound_info(&out, &k).unwrap()).unwrap();
        assert_eq!(be(&info[1]), 0);
        let mut inb = group_inbound_new(&info[2], &k).unwrap();
        assert_eq!(unframe(&group_inbound_info(&inb, &k).unwrap()).unwrap()[0], info[0], "same session id on both sides");
        let texts: [&[u8]; 3] = [b"g1", b"g2", b"g3"];
        let mut sent = Vec::new();
        for text in texts {
            let e = unframe(&group_encrypt(&out, &k, text).unwrap()).unwrap();
            out = e[0].clone();
            sent.push((be(&e[1]), e[2].clone()));
        }
        assert_eq!(sent.iter().map(|s| s.0).collect::<Vec<_>>(), vec![0, 1, 2]);
        for i in [2usize, 0, 1] {
            let d = unframe(&group_decrypt(&inb, &k, &sent[i].1).unwrap()).unwrap();
            inb = d[0].clone();
            assert_eq!(d[1], texts[i]);
            assert_eq!(be(&d[2]), sent[i].0);
        }
        // Megolm itself happily decrypts the same message again: dedup is the journal's job.
        let again = unframe(&group_decrypt(&inb, &k, &sent[0].1).unwrap()).unwrap();
        assert_eq!(again[1], b"g1");
        let mut bad = sent[1].1.clone();
        let last = bad.len() - 1;
        bad[last] ^= 1;
        assert_eq!(group_decrypt(&inb, &k, &bad).unwrap_err(), Error::Decrypt);
        assert!(matches!(load_inbound(&inb, &[6u8; 32]), Err(Error::InvalidPickle)));
        assert_eq!(group_decrypt(&inb, &k, b"junk").unwrap_err(), Error::InvalidMessage);
    }

    #[test]
    fn megolm_export_from_index_and_advance_drop_history() {
        let k = [5u8; 32];
        let mut out = group_outbound_new(&k).unwrap();
        let info = unframe(&group_outbound_info(&out, &k).unwrap()).unwrap();
        let inb = group_inbound_new(&info[2], &k).unwrap();
        let mut msgs = Vec::new();
        for i in 0..4u8 {
            let e = unframe(&group_encrypt(&out, &k, &[i; 8]).unwrap()).unwrap();
            out = e[0].clone();
            msgs.push(e[2].clone());
        }
        // A newcomer who received the export at index 2 reads 2 and 3 but never 0 or 1.
        let exported = group_export_at(&inb, &k, 2).unwrap();
        let newcomer = group_inbound_import(&exported, &k).unwrap();
        assert_eq!(be(&unframe(&group_inbound_info(&newcomer, &k).unwrap()).unwrap()[1]), 2);
        assert_eq!(group_decrypt(&newcomer, &k, &msgs[1]).unwrap_err(), Error::Decrypt);
        assert_eq!(unframe(&group_decrypt(&newcomer, &k, &msgs[2]).unwrap()).unwrap()[1], vec![2u8; 8]);
        assert_eq!(unframe(&group_decrypt(&newcomer, &k, &msgs[3]).unwrap()).unwrap()[1], vec![3u8; 8]);
        assert_eq!(group_export_at(&newcomer, &k, 1).unwrap_err(), Error::InvalidArgument);
        // The original member stores 0..=1 durably, then advances: those indices become unreadable.
        let adv = unframe(&group_advance_to(&inb, &k, 2).unwrap()).unwrap();
        assert_eq!(adv[1], vec![1u8]);
        assert_eq!(group_decrypt(&adv[0], &k, &msgs[0]).unwrap_err(), Error::Decrypt);
        assert_eq!(unframe(&group_decrypt(&adv[0], &k, &msgs[3]).unwrap()).unwrap()[1], vec![3u8; 8]);
        assert_eq!(group_inbound_new(b"not a session key", &k).unwrap_err(), Error::InvalidKey);
    }

    #[test]
    fn same_session_later_key_is_connected_and_foreign_ratchet_is_not() {
        let k = [5u8; 32];
        let mut out = group_outbound_new(&k).unwrap();
        let first = unframe(&group_outbound_info(&out, &k).unwrap()).unwrap();
        out = unframe(&group_encrypt(&out, &k, b"x").unwrap()).unwrap()[0].clone();
        let later = unframe(&group_outbound_info(&out, &k).unwrap()).unwrap();
        assert_eq!(first[0], later[0], "same session id");
        assert_ne!(first[2], later[2], "key bytes differ after one encryption");
        let a = group_inbound_new(&first[2], &k).unwrap();
        let b = group_inbound_new(&later[2], &k).unwrap();
        assert_eq!(group_inbound_compare(&a, &b, &k).unwrap(), vec![2u8], "a starts earlier");
        assert_eq!(group_inbound_compare(&b, &a, &k).unwrap(), vec![3u8]);
        assert_eq!(group_inbound_compare(&a, &a, &k).unwrap(), vec![1u8]);
        let other = unframe(&group_outbound_info(&group_outbound_new(&k).unwrap(), &k).unwrap()).unwrap();
        let c = group_inbound_new(&other[2], &k).unwrap();
        assert_eq!(group_inbound_compare(&a, &c, &k).unwrap(), vec![0u8], "different session");
        // An exported key is not a direct SessionKey: the direct constructor refuses it.
        let exported = group_export_at(&a, &k, 0).unwrap();
        assert_eq!(group_inbound_new(&exported, &k).unwrap_err(), Error::InvalidKey);
        // And a direct key is not an export.
        assert_eq!(group_inbound_import(&first[2], &k).unwrap_err(), Error::InvalidKey);
    }

    #[test]
    fn genuine_megolm_v1_frame_is_rejected_by_v2_inbound() {
        let k = [5u8; 32];
        let mut legacy = GroupSession::new(MegolmConfig::version_1());
        let key = legacy.session_key().to_bytes();
        let inb = group_inbound_new(&key, &k).unwrap(); // our side always builds v2
        let frame = legacy.encrypt(b"truncated mac").to_bytes();
        assert_eq!(frame[0], 3, "v1 frame version byte");
        assert_eq!(group_decrypt(&inb, &k, &frame).unwrap_err(), Error::Decrypt);
        let v2 = unframe(&group_encrypt(&group_outbound_new(&k).unwrap(), &k, b"full mac").unwrap()).unwrap();
        assert_eq!(v2[2][0], 4, "v2 frame version byte");
    }

    #[test]
    fn genuine_olm_v2_prekey_is_rejected_by_expected_v1_path() {
        let k = [5u8; 32];
        let bob = unframe(&account_generate_one_time_keys(&account_new(&k).unwrap(), &k, 1).unwrap()).unwrap();
        let bob_keys = unframe(&account_identity_keys(&bob[0], &k).unwrap()).unwrap();
        let alice = Account::new();
        let alice_curve = alice.curve25519_key().to_bytes();
        let mut v2 = alice.create_outbound_session(SessionConfig::version_2(), curve_key(&bob_keys[1]).unwrap(), curve_key(&bob[2]).unwrap()).unwrap();
        let message = match v2.encrypt(b"v2 handshake").unwrap() { OlmMessage::PreKey(m) => m, _ => panic!("first message is pre-key") };
        assert_eq!(session_create_inbound(&bob[0], &k, &alice_curve, &message.to_bytes()).unwrap_err(), Error::SessionCreation);
        // The same handshake under v1 is accepted: the rejection above is the config check, not a broken message.
        let mut v1 = alice.create_outbound_session(SessionConfig::version_1(), curve_key(&bob_keys[1]).unwrap(), curve_key(&bob[2]).unwrap()).unwrap();
        let message = match v1.encrypt(b"v1 handshake").unwrap() { OlmMessage::PreKey(m) => m, _ => panic!("first message is pre-key") };
        let ok = unframe(&session_create_inbound(&bob[0], &k, &alice_curve, &message.to_bytes()).unwrap()).unwrap();
        assert_eq!(ok[2], b"v1 handshake");
    }

    fn fixture(name: &str) -> std::path::PathBuf {
        std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("fixtures").join(name)
    }

    /// Olm v1 pickles written by the PRE-feature build (commit 772d08f, see fixtures/README.md)
    /// must keep loading and decrypting after experimental-session-config was enabled.
    #[test]
    fn olm_v1_fixture_pickles_still_load_and_decrypt() {
        let k = [7u8; 32];
        let account = std::fs::read(fixture("olm-v1-account.pickle")).expect("fixture: run write_olm_v1_fixture once");
        let session = std::fs::read(fixture("olm-v1-session.pickle")).unwrap();
        let message = std::fs::read(fixture("olm-v1-message.bin")).unwrap();
        let kind = std::fs::read(fixture("olm-v1-message.type")).unwrap()[0] as usize;
        assert_eq!(unframe(&account_identity_keys(&account, &k).unwrap()).unwrap().len(), 2);
        let d = unframe(&session_decrypt(&session, &k, kind, &message).unwrap()).unwrap();
        assert_eq!(d[1], b"fixture");
    }

    #[test]
    fn same_signing_key_with_unrelated_ratchet_is_unconnected() {
        let k = [5u8; 32];
        let info = unframe(&group_outbound_info(&group_outbound_new(&k).unwrap(), &k).unwrap()).unwrap();
        let genuine = group_inbound_new(&info[2], &k).unwrap();
        // An export carries no signature, so one can be forged under the SAME session signing key
        // with a different ratchet: version 1, index, 128 ratchet bytes, the genuine Ed25519 key.
        let mut forged = vec![1u8];
        forged.extend_from_slice(&0u32.to_be_bytes());
        forged.extend_from_slice(&[0xA5u8; 128]);
        forged.extend_from_slice(&info[2][133..165]);
        let impostor = group_inbound_import(&forged, &k).unwrap();
        assert_eq!(unframe(&group_inbound_info(&impostor, &k).unwrap()).unwrap()[0], info[0], "same session id");
        assert_eq!(group_inbound_compare(&genuine, &impostor, &k).unwrap(), vec![0u8]);
        assert_eq!(group_inbound_compare(&impostor, &genuine, &k).unwrap(), vec![0u8]);
    }

    #[test]
    fn indices_cover_the_full_u32_range_at_the_boundary() {
        let k = [5u8; 32];
        let info = unframe(&group_outbound_info(&group_outbound_new(&k).unwrap(), &k).unwrap()).unwrap();
        let inb = group_inbound_new(&info[2], &k).unwrap();
        for index in [0x7fff_ffffu32, 0x8000_0000, u32::MAX] {
            let exported = group_export_at(&inb, &k, index).unwrap();
            assert_eq!(u32::from_be_bytes([exported[1], exported[2], exported[3], exported[4]]), index);
            let adv = unframe(&group_advance_to(&inb, &k, index).unwrap()).unwrap();
            assert_eq!(adv[1], vec![1u8]);
            assert_eq!(be(&unframe(&group_inbound_info(&adv[0], &k).unwrap()).unwrap()[1]), index);
        }
    }

    #[test]
    fn generation_refuses_eviction_and_leaves_the_pickle_untouched() {
        let k = [5u8; 32];
        let mut a = account_new(&k).unwrap();
        for _ in 0..50 {
            a = unframe(&account_generate_one_time_keys(&a, &k, 100).unwrap()).unwrap()[0].clone();
        }
        let counts = unframe(&account_key_counts(&a, &k).unwrap()).unwrap();
        assert_eq!(be(&counts[0]), 5000, "the private store holds 5000 keys");
        assert_eq!(be(&counts[1]), 5000, "none published yet");
        assert_eq!(be(&counts[2]), 50, "recommended publication target, not a limit");
        assert_eq!(account_generate_one_time_keys(&a, &k, 1).unwrap_err(), Error::Capacity);
        assert_eq!(be(&unframe(&account_key_counts(&a, &k).unwrap()).unwrap()[0]), 5000, "nothing evicted, nothing saved");
        let published = account_mark_published(&a, &k).unwrap();
        assert_eq!(be(&unframe(&account_key_counts(&published, &k).unwrap()).unwrap()[1]), 0);
        assert_eq!(account_generate_one_time_keys(&published, &k, 1).unwrap_err(), Error::Capacity, "published keys still occupy the store");
    }

    #[test]
    fn forget_fallback_drops_only_the_previous_key() {
        let k = [5u8; 32];
        let a = account_new(&k).unwrap();
        let f = unframe(&account_forget_fallback_key(&a, &k).unwrap()).unwrap();
        assert_eq!(f[1], vec![0u8], "nothing to forget");
        let a = unframe(&account_generate_fallback_key(&a, &k).unwrap()).unwrap()[0].clone();
        assert_eq!(unframe(&account_forget_fallback_key(&a, &k).unwrap()).unwrap()[1], vec![0u8], "one fallback: no previous key yet");
        let a = unframe(&account_generate_fallback_key(&a, &k).unwrap()).unwrap()[0].clone();
        let f = unframe(&account_forget_fallback_key(&a, &k).unwrap()).unwrap();
        assert_eq!(f[1], vec![1u8], "two fallbacks: the previous one is forgotten");
        assert_eq!(unframe(&account_forget_fallback_key(&f[0], &k).unwrap()).unwrap()[1], vec![0u8], "idempotent");
        assert_eq!(unframe(&account_generate_fallback_key(&f[0], &k).unwrap()).unwrap().len(), 3, "the current fallback still rotates normally");
    }

    #[test]
    fn forgotten_previous_fallback_no_longer_establishes_sessions() {
        let (alice, mut bob) = (Peer::new(KEY_A), Peer::new(KEY_B));
        // Bob publishes fallback F0; Alice opens a session on it before Bob rotates.
        let f0 = unframe(&account_generate_fallback_key(&bob.account, &bob.key).unwrap()).unwrap();
        bob.account = account_mark_published(&f0[0], &bob.key).unwrap();
        let on_f0 = session_create_outbound(&alice.account, &alice.key, &bob.curve(), &f0[2]).unwrap();
        let m0 = unframe(&session_encrypt(&on_f0, &alice.key, b"before rotation").unwrap()).unwrap();
        // Rotation to F1: F0 is now the PREVIOUS fallback and still establishes the session.
        let f1 = unframe(&account_generate_fallback_key(&bob.account, &bob.key).unwrap()).unwrap();
        bob.account = account_mark_published(&f1[0], &bob.key).unwrap();
        let inbound = unframe(&session_create_inbound(&bob.account, &bob.key, &alice.curve(), &m0[2]).unwrap()).unwrap();
        assert_eq!(inbound[2], b"before rotation");
        bob.account = inbound[0].clone();
        // Forget the previous key: a NEW session on F0 can no longer be established, F1 still works.
        let forgot = unframe(&account_forget_fallback_key(&bob.account, &bob.key).unwrap()).unwrap();
        assert_eq!(forgot[1], vec![1u8]);
        bob.account = forgot[0].clone();
        let carol = Peer::new([11u8; 32]);
        let late_on_f0 = session_create_outbound(&carol.account, &carol.key, &bob.curve(), &f0[2]).unwrap();
        let m1 = unframe(&session_encrypt(&late_on_f0, &carol.key, b"too late").unwrap()).unwrap();
        assert_eq!(session_create_inbound(&bob.account, &bob.key, &carol.curve(), &m1[2]).unwrap_err(), Error::SessionCreation);
        let on_f1 = session_create_outbound(&carol.account, &carol.key, &bob.curve(), &f1[2]).unwrap();
        let m2 = unframe(&session_encrypt(&on_f1, &carol.key, b"current fallback").unwrap()).unwrap();
        assert_eq!(unframe(&session_create_inbound(&bob.account, &bob.key, &carol.curve(), &m2[2]).unwrap()).unwrap()[2], b"current fallback");
    }

    /// Writes real native packets for public/js/olm-prekey-header.js (differential vectors):
    /// cargo test write_olm_prekey_vectors -- --ignored --nocapture
    #[test]
    #[ignore]
    fn write_olm_prekey_vectors() {
        use vodozemac::olm::PreKeyMessage;
        let hex = |b: &[u8]| b.iter().map(|x| format!("{:02x}", x)).collect::<String>();
        let (alice, mut bob) = (Peer::new(KEY_A), Peer::new(KEY_B));
        let otk = bob.one_time_key();
        let mut a = session_create_outbound(&alice.account, &alice.key, &bob.curve(), &otk).unwrap();
        let mut vectors = Vec::new();
        for (i, text) in [&b"first"[..], b"second, still a pre-key message", &[0u8; 1024][..]].iter().enumerate() {
            let e = unframe(&session_encrypt(&a, &alice.key, text).unwrap()).unwrap();
            a = e[0].clone();
            assert_eq!(e[1][0], 0, "pre-key until the first reply");
            let p = PreKeyMessage::from_bytes(&e[2]).unwrap();
            vectors.push(format!(
                "    {{\"label\": \"pre-key {}\", \"bytes\": \"{}\", \"oneTimeKey\": \"{}\", \"baseKey\": \"{}\", \"identityKey\": \"{}\", \"messageBytes\": {}}}",
                i, hex(&e[2]), hex(p.one_time_key().as_bytes()), hex(p.base_key().as_bytes()), hex(p.identity_key().as_bytes()), p.message().to_bytes().len()));
        }
        // Bob answers: a NORMAL message (type 1) also starts with 0x03 and must be refused by the header parser.
        let inbound = unframe(&session_create_inbound(&bob.account, &bob.key, &alice.curve(), &unframe(&session_encrypt(&a, &alice.key, b"hello").unwrap()).unwrap()[2]).unwrap()).unwrap();
        let short = unframe(&session_encrypt(&inbound[1], &bob.key, b"normal message").unwrap()).unwrap();
        let long = unframe(&session_encrypt(&short[0], &bob.key, &[b'n'; 400]).unwrap()).unwrap();
        assert_eq!((short[1][0], long[1][0]), (1, 1), "both replies are normal messages");
        let json = format!(
            "{{\n  \"note\": \"Real vodozemac 0.11.1 packets from the skam-ratchet host test write_olm_prekey_vectors; public test material (random session keys, no account). Pre-key wire: version 0x03 then protobuf fields 1-4 (one_time_key, base_key, identity_key, message), each length-delimited, in this order.\",\n  \"vectors\": [\n{}\n  ],\n  \"normalMessages\": {{\"short\": \"{}\", \"long\": \"{}\"}}\n}}\n",
            vectors.join(",\n"), hex(&short[2]), hex(&long[2]));
        std::fs::create_dir_all(fixture("")).unwrap();
        std::fs::write(fixture("olm-prekey-vectors.json"), json).unwrap();
        println!("written {} vectors", vectors.len());
    }

    #[test]
    fn unframe_rejects_truncation() {
        assert_eq!(unframe(&[0, 0, 0, 5, 1]).unwrap_err(), Error::InvalidArgument);
        assert_eq!(unframe(&[0, 0]).unwrap_err(), Error::InvalidArgument);
        assert!(unframe(&[]).unwrap().is_empty());
    }
}

#[cfg(test)]
mod sizing {
    //! Not an assertion suite: prints pickle sizes and per-operation timings so the
    //! phase-0 store can pick record buckets. Run with `cargo test sizing -- --nocapture`.
    use super::*;
    use std::time::Instant;

    #[test]
    fn report_sizes_and_timings() {
        let k = [3u8; 32];
        let mut a = account_new(&k).unwrap();
        let mut b = account_new(&k).unwrap();
        let base = a.len();
        let gen = unframe(&account_generate_one_time_keys(&a, &k, 50).unwrap()).unwrap();
        a = gen[0].clone();
        let bob_otk = { let f = unframe(&account_generate_one_time_keys(&b, &k, 1).unwrap()).unwrap(); b = f[0].clone(); f[2].clone() };
        let bob_curve = unframe(&account_identity_keys(&b, &k).unwrap()).unwrap()[1].clone();
        let alice_curve = unframe(&account_identity_keys(&a, &k).unwrap()).unwrap()[1].clone();
        let t = Instant::now();
        let sa = session_create_outbound(&a, &k, &bob_curve, &bob_otk).unwrap();
        let t_out = t.elapsed();
        let first = unframe(&session_encrypt(&sa, &k, &[0u8; 1024]).unwrap()).unwrap();
        let t = Instant::now();
        let inbound = unframe(&session_create_inbound(&b, &k, &alice_curve, &first[2]).unwrap()).unwrap();
        let t_in = t.elapsed();
        let mut sb = inbound[1].clone();
        let mut sa = first[0].clone();
        // Warm sessions: 200 round trips of 1 KiB.
        let t = Instant::now();
        for _ in 0..100 {
            let e = unframe(&session_encrypt(&sb, &k, &[1u8; 1024]).unwrap()).unwrap(); sb = e[0].clone();
            let d = unframe(&session_decrypt(&sa, &k, e[1][0] as usize, &e[2]).unwrap()).unwrap(); sa = d[0].clone();
            let e = unframe(&session_encrypt(&sa, &k, &[2u8; 1024]).unwrap()).unwrap(); sa = e[0].clone();
            let d = unframe(&session_decrypt(&sb, &k, e[1][0] as usize, &e[2]).unwrap()).unwrap(); sb = d[0].clone();
        }
        let per_op = t.elapsed() / 400;
        // Skipped keys: Bob stops reading while Alice sends 50; Bob's pickle must grow boundedly.
        let mut pending = Vec::new();
        for _ in 0..50 { let e = unframe(&session_encrypt(&sa, &k, &[3u8; 64]).unwrap()).unwrap(); sa = e[0].clone(); pending.push(e); }
        let last = pending.pop().unwrap();
        let d = unframe(&session_decrypt(&sb, &k, last[1][0] as usize, &last[2]).unwrap()).unwrap();
        println!("SIZES account pickle: fresh {} B, with 50 one-time keys {} B", base, a.len());
        println!("SIZES session pickle: fresh {} B, warm {} B, with 49 skipped keys {} B", first[0].len(), sa.len(), d[0].len());
        println!("SIZES ciphertext overhead: pre-key msg {} B for 1 KiB, normal msg {} B for 1 KiB", first[2].len(), pending[0][2].len() - 64 + 1024);
        println!("TIMING outbound session {:?}, inbound session {:?}, warm encrypt/decrypt {:?} per op (host CPU)", t_out, t_in, per_op);
        // Megolm: what one key share costs on the wire and how pickles grow with use.
        let mut out = group_outbound_new(&k).unwrap();
        let fresh_out = out.len();
        let info = unframe(&group_outbound_info(&out, &k).unwrap()).unwrap();
        let mut inb = group_inbound_new(&info[2], &k).unwrap();
        let fresh_in = inb.len();
        let t = Instant::now();
        let mut last_msg = Vec::new();
        for _ in 0..100 {
            let e = unframe(&group_encrypt(&out, &k, &[4u8; 1024]).unwrap()).unwrap();
            out = e[0].clone();
            last_msg = e[2].clone();
        }
        let per_enc = t.elapsed() / 100;
        let t = Instant::now();
        let d = unframe(&group_decrypt(&inb, &k, &last_msg).unwrap()).unwrap();
        let per_dec = t.elapsed();
        inb = d[0].clone();
        let exported = group_export_at(&inb, &k, 99).unwrap();
        println!("SIZES megolm: session key share {} B, exported key {} B, outbound pickle fresh {} B / after 100 msgs {} B, inbound pickle fresh {} B / used {} B, message overhead {} B for 1 KiB",
            info[2].len(), exported.len(), fresh_out, out.len(), fresh_in, inb.len(), last_msg.len() - 1024);
        println!("TIMING megolm: encrypt {:?} per op, decrypt (skipping 99 ahead) {:?} (host CPU)", per_enc, per_dec);
    }
}

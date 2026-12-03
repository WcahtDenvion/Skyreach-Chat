//! Squad live: live video for a group of friends (DSCP-2 "sealed live").
//!
//! A live stream is a chain of short encrypted segments, about half a second each:
//!
//! ```text
//!   blob = "DLS1" | epoch u32 | n u64 | prev[32] | nonce[24] | sig[64] | ciphertext   (LE)
//! ```
//!
//! * `ciphertext` is XChaCha20-Poly1305 under the epoch key; the AAD binds the stream id, the
//!   epoch, the segment number and `prev`, so no segment can be moved, swapped or replayed.
//! * `prev` is the content address (the relay's blob name) of segment `n - 1`, all zero for the
//!   first. The segments form a hash chain: the last name commits to the whole stream, which is
//!   what the end-of-live summary carries onto the chain.
//! * `sig` is the streamer's identity key over all of it. A viewer can show anyone that the
//!   streamer sent exactly this (report with proof), and nobody can slip a segment in.
//!
//! The relays hold only these blobs (content-addressed, see relay.rs) and the streamer's piece
//! lists; they never hold a key.
//!
//! Keys: one random key per epoch. Every invited viewer gets it wrapped to their device key
//! (HPKE) in an invite signed by the streamer. Removing a viewer starts a new epoch whose key
//! goes to everyone else: from that segment on the removed phone holds nothing that opens the
//! stream.

use std::ffi::c_char;

use jni::objects::{JClass, JString};
use jni::sys::{jint, jlong, jstring};
use jni::JNIEnv;
use seal_core::{mailbox_tag, now_unix};
use seal_crypto as sc;
use serde_json::{json, Value};

use super::{cstr, jstr, ret, seed_from_hex, to_c};

const MAGIC: &[u8; 4] = b"DLS1";
const HEADER_LEN: usize = 4 + 4 + 8 + 32 + sc::NONCE_LEN + sc::SIG_LEN;
/// A segment is a fraction of a second of video; anything this big is not one.
const MAX_SEGMENT_BYTES: u64 = 4 * 1024 * 1024;

fn bad(why: &str) -> String {
    json!({ "ok": false, "reason": why }).to_string()
}

fn hex32(s: &str) -> Option<[u8; 32]> {
    hex::decode(s.trim()).ok().and_then(|v| v.try_into().ok())
}

/// A new stream: its id, the owner token for its relay piece lists, and the first key.
pub(crate) fn live_new_json() -> String {
    json!({
        "ok": true,
        "stream": hex::encode(sc::random_32()),
        "token": hex::encode(sc::random_32()),
        "key": hex::encode(sc::random_32()),
    })
    .to_string()
}

/// A fresh key for the next epoch (after a viewer is removed).
pub(crate) fn live_key_json() -> String {
    json!({ "ok": true, "key": hex::encode(sc::random_32()) }).to_string()
}

/// Ids derived from the stream id: the relay piece list for part `part`, and the id viewers put
/// in their signed "watching" notes so the streamer can see who is there.
pub(crate) fn live_ids_json(stream_hex: &str, part: u32) -> String {
    let Some(stream) = hex32(stream_hex) else { return bad("bad stream id") };
    let mut m = stream.to_vec();
    m.extend_from_slice(&part.to_le_bytes());
    json!({
        "ok": true,
        "part_id": hex::encode(sc::hash("DSCP-2/live-part", &m)),
        "watch_id": hex::encode(sc::hash("DSCP-2/live-watch", &stream)),
    })
    .to_string()
}

fn seg_aad(stream: &[u8; 32], epoch: u32, n: u64, prev: &[u8; 32]) -> Vec<u8> {
    let mut a = Vec::with_capacity(4 + 32 + 4 + 8 + 32);
    a.extend_from_slice(MAGIC);
    a.extend_from_slice(stream);
    a.extend_from_slice(&epoch.to_le_bytes());
    a.extend_from_slice(&n.to_le_bytes());
    a.extend_from_slice(prev);
    a
}

fn seg_digest(stream: &[u8; 32], epoch: u32, n: u64, prev: &[u8; 32], nonce: &[u8], ct: &[u8]) -> [u8; 32] {
    let mut m = seg_aad(stream, epoch, n, prev);
    m.extend_from_slice(nonce);
    m.extend_from_slice(ct);
    sc::hash("DSCP-2/live-seg", &m)
}

/// Seal segment `n` (the plaintext in `in_path`) into a signed blob at `out_path`.
/// Returns `{ok, name, size}`: `name` is the blob's relay address, the next segment's `prev`.
#[allow(clippy::too_many_arguments)]
pub(crate) fn live_seal_segment_json(
    identity_seed_hex: &str,
    stream_hex: &str,
    epoch: u32,
    n: u64,
    prev_hex: &str,
    key_hex: &str,
    in_path: &str,
    out_path: &str,
) -> String {
    let (Some(stream), Some(key)) = (hex32(stream_hex), hex32(key_hex)) else {
        return bad("bad stream id or key");
    };
    let prev = if prev_hex.trim().is_empty() {
        [0u8; 32]
    } else {
        match hex32(prev_hex) {
            Some(p) => p,
            None => return bad("bad prev"),
        }
    };
    let plain = match std::fs::read(in_path) {
        Ok(b) => b,
        Err(e) => return bad(&format!("read: {e}")),
    };
    if plain.len() as u64 > MAX_SEGMENT_BYTES {
        return bad("segment too large");
    }
    let me = sc::SignId::from_seed(&seed_from_hex(identity_seed_hex));
    let Ok((ct, nonce)) = sc::aead_seal(&key, &seg_aad(&stream, epoch, n, &prev), &plain) else {
        return bad("seal failed");
    };
    let sig = me.sign(&seg_digest(&stream, epoch, n, &prev, &nonce, &ct));
    let mut blob = Vec::with_capacity(HEADER_LEN + ct.len());
    blob.extend_from_slice(MAGIC);
    blob.extend_from_slice(&epoch.to_le_bytes());
    blob.extend_from_slice(&n.to_le_bytes());
    blob.extend_from_slice(&prev);
    blob.extend_from_slice(&nonce);
    blob.extend_from_slice(&sig);
    blob.extend_from_slice(&ct);
    let name = hex::encode(sc::hash("DSCP-1/media-chunk", &blob));
    if let Err(e) = std::fs::write(out_path, &blob) {
        return bad(&format!("write: {e}"));
    }
    json!({ "ok": true, "name": name, "size": blob.len() }).to_string()
}

/// Check and open a segment blob from streamer `from_hex`. `keys_json` maps epoch -> key hex
/// (`{"0": "...", "1": "..."}`). Returns `{ok, epoch, n, prev, name}` with the plaintext in
/// `out_path`; without the epoch's key: `{ok:false, reason:"no key", epoch, n}`.
pub(crate) fn live_open_segment_json(stream_hex: &str, from_hex: &str, keys_json: &str, in_path: &str, out_path: &str) -> String {
    let (Some(stream), Some(from)) = (hex32(stream_hex), hex32(from_hex)) else {
        return bad("bad stream id or streamer key");
    };
    let blob = match std::fs::read(in_path) {
        Ok(b) => b,
        Err(e) => return bad(&format!("read: {e}")),
    };
    if blob.len() < HEADER_LEN || &blob[..4] != MAGIC {
        return bad("not a live segment");
    }
    let epoch = u32::from_le_bytes(blob[4..8].try_into().expect("4 bytes"));
    let n = u64::from_le_bytes(blob[8..16].try_into().expect("8 bytes"));
    let prev: [u8; 32] = blob[16..48].try_into().expect("32 bytes");
    let nonce: [u8; sc::NONCE_LEN] = blob[48..48 + sc::NONCE_LEN].try_into().expect("nonce");
    let s0 = 48 + sc::NONCE_LEN;
    let sig: [u8; sc::SIG_LEN] = blob[s0..s0 + sc::SIG_LEN].try_into().expect("sig");
    let ct = &blob[HEADER_LEN..];
    if !sc::verify_sig(&from, &seg_digest(&stream, epoch, n, &prev, &nonce, ct), &sig) {
        return json!({ "ok": false, "reason": "bad signature", "epoch": epoch, "n": n }).to_string();
    }
    let keys: Value = serde_json::from_str(keys_json).unwrap_or(Value::Null);
    let Some(key) = keys.get(epoch.to_string()).and_then(Value::as_str).and_then(hex32) else {
        return json!({ "ok": false, "reason": "no key", "epoch": epoch, "n": n }).to_string();
    };
    let Ok(plain) = sc::aead_open(&key, &nonce, &seg_aad(&stream, epoch, n, &prev), ct) else {
        return json!({ "ok": false, "reason": "cannot open", "epoch": epoch, "n": n }).to_string();
    };
    if let Err(e) = std::fs::write(out_path, &plain) {
        return bad(&format!("write: {e}"));
    }
    json!({
        "ok": true,
        "epoch": epoch,
        "n": n,
        "prev": hex::encode(prev),
        "name": hex::encode(sc::hash("DSCP-1/media-chunk", &blob)),
    })
    .to_string()
}

fn invite_aad(stream: &[u8; 32], epoch: u32) -> Vec<u8> {
    let mut a = b"DSCP-2/live-key".to_vec();
    a.extend_from_slice(stream);
    a.extend_from_slice(&epoch.to_le_bytes());
    a
}

#[allow(clippy::too_many_arguments)]
fn invite_digest(stream: &[u8; 32], epoch: u32, ts: u64, to_tag: &[u8; 32], eph: &[u8], nonce: &[u8], ct: &[u8], meta: &[u8]) -> [u8; 32] {
    let mut m = Vec::with_capacity(128 + ct.len() + meta.len());
    m.extend_from_slice(stream);
    m.extend_from_slice(&epoch.to_le_bytes());
    m.extend_from_slice(&ts.to_le_bytes());
    m.extend_from_slice(to_tag);
    for part in [eph, nonce, ct, meta] {
        m.extend_from_slice(&(part.len() as u32).to_le_bytes());
        m.extend_from_slice(part);
    }
    sc::hash("DSCP-2/live-invite", &m)
}

/// A signed invite for the device `device_pub`: `{ok, mailbox_tag, live}`. With a key, the key
/// travels wrapped to that device; without one (`key_hex` empty) it is a plain signed notice,
/// such as the end of the stream. `meta` is a JSON string the app defines (title, ended, ...).
pub(crate) fn live_invite_json(identity_seed_hex: &str, stream_hex: &str, epoch: u32, key_hex: &str, device_pub_hex: &str, meta: &str) -> String {
    let (Some(stream), Some(device_pub)) = (hex32(stream_hex), hex32(device_pub_hex)) else {
        return bad("bad stream id or device pubkey");
    };
    let me = sc::SignId::from_seed(&seed_from_hex(identity_seed_hex));
    let to_tag = mailbox_tag(&device_pub);
    let ts = now_unix();
    let (eph, nonce, ct) = if key_hex.trim().is_empty() {
        (Vec::new(), Vec::new(), Vec::new())
    } else {
        let Some(key) = hex32(key_hex) else { return bad("bad key") };
        match sc::hpke_seal(&device_pub, &invite_aad(&stream, epoch), &key) {
            Ok(b) => (b.eph_pub.to_vec(), b.nonce.to_vec(), b.ct),
            Err(_) => return bad("wrap failed"),
        }
    };
    let sig = me.sign(&invite_digest(&stream, epoch, ts, &to_tag, &eph, &nonce, &ct, meta.as_bytes()));
    json!({
        "ok": true,
        "mailbox_tag": hex::encode(to_tag),
        "live": {
            "v": 1,
            "stream": hex::encode(stream),
            "epoch": epoch,
            "from": hex::encode(me.public()),
            "ts": ts,
            "eph": hex::encode(&eph),
            "nonce": hex::encode(&nonce),
            "ct": hex::encode(&ct),
            "meta": meta,
            "sig": hex::encode(sig),
        },
    })
    .to_string()
}

/// Check an invite found in MY mailbox and unwrap its key:
/// `{ok, stream, epoch, from, ts, meta, key}` (`key` empty for a plain notice).
/// The app still decides whether `from` is a contact it wants to watch.
pub(crate) fn live_accept_json(device_seed_hex: &str, live_json: &str) -> String {
    let Ok(v): Result<Value, _> = serde_json::from_str(live_json) else { return bad("bad invite") };
    let s = |k: &str| v.get(k).and_then(Value::as_str).unwrap_or_default().to_string();
    let (Some(stream), Some(from)) = (hex32(&s("stream")), hex32(&s("from"))) else {
        return bad("incomplete invite");
    };
    let (Some(epoch), Some(ts)) = (v.get("epoch").and_then(Value::as_u64), v.get("ts").and_then(Value::as_u64)) else {
        return bad("incomplete invite");
    };
    let Ok(epoch) = u32::try_from(epoch) else { return bad("bad epoch") };
    let (Ok(eph), Ok(nonce), Ok(ct), Ok(sig)) = (hex::decode(s("eph")), hex::decode(s("nonce")), hex::decode(s("ct")), hex::decode(s("sig"))) else {
        return bad("bad hex");
    };
    let Ok(sig): Result<[u8; sc::SIG_LEN], _> = sig.try_into() else { return bad("bad signature") };
    let meta = s("meta");
    if ts > now_unix() + 120 {
        return bad("from the future");
    }
    let device = sc::DeviceKey::from_seed(seed_from_hex(device_seed_hex));
    let to_tag = mailbox_tag(&device.public());
    if !sc::verify_sig(&from, &invite_digest(&stream, epoch, ts, &to_tag, &eph, &nonce, &ct, meta.as_bytes()), &sig) {
        return bad("bad signature");
    }
    let key = if ct.is_empty() {
        String::new()
    } else {
        let (Ok(eph_pub), Ok(nonce)) = (<[u8; 32]>::try_from(eph), <[u8; sc::NONCE_LEN]>::try_from(nonce)) else {
            return bad("bad key box");
        };
        let boxed = sc::HpkeBox { eph_pub, nonce, ct };
        match sc::hpke_open(&device, &boxed, &invite_aad(&stream, epoch)) {
            Ok(k) if k.len() == 32 => hex::encode(k),
            _ => return bad("cannot unwrap key"),
        }
    };
    json!({
        "ok": true,
        "stream": hex::encode(stream),
        "epoch": epoch,
        "from": hex::encode(from),
        "ts": ts,
        "meta": meta,
        "key": key,
    })
    .to_string()
}

// ── C ABI (iOS) ─────────────────────────────────────────────────────────────

/// # Safety
/// Takes no arguments; the result must be released with `ss_free`.
#[no_mangle]
pub unsafe extern "C" fn ss_live_new() -> *mut c_char {
    to_c(live_new_json())
}

/// # Safety
/// Takes no arguments; the result must be released with `ss_free`.
#[no_mangle]
pub unsafe extern "C" fn ss_live_key() -> *mut c_char {
    to_c(live_key_json())
}

/// # Safety
/// `stream` must be null or a valid NUL-terminated C string.
#[no_mangle]
pub unsafe extern "C" fn ss_live_ids(stream: *const c_char, part: u32) -> *mut c_char {
    to_c(live_ids_json(&cstr(stream), part))
}

/// # Safety
/// All pointer arguments must be null or valid NUL-terminated C strings.
#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub unsafe extern "C" fn ss_live_seal_segment(
    identity_seed: *const c_char,
    stream: *const c_char,
    epoch: u32,
    n: u64,
    prev: *const c_char,
    key: *const c_char,
    in_path: *const c_char,
    out_path: *const c_char,
) -> *mut c_char {
    to_c(live_seal_segment_json(
        &cstr(identity_seed),
        &cstr(stream),
        epoch,
        n,
        &cstr(prev),
        &cstr(key),
        &cstr(in_path),
        &cstr(out_path),
    ))
}

/// # Safety
/// All pointer arguments must be null or valid NUL-terminated C strings.
#[no_mangle]
pub unsafe extern "C" fn ss_live_open_segment(
    stream: *const c_char,
    from: *const c_char,
    keys_json: *const c_char,
    in_path: *const c_char,
    out_path: *const c_char,
) -> *mut c_char {
    to_c(live_open_segment_json(&cstr(stream), &cstr(from), &cstr(keys_json), &cstr(in_path), &cstr(out_path)))
}

/// # Safety
/// All pointer arguments must be null or valid NUL-terminated C strings.
#[no_mangle]
pub unsafe extern "C" fn ss_live_invite(
    identity_seed: *const c_char,
    stream: *const c_char,
    epoch: u32,
    key: *const c_char,
    device_pub: *const c_char,
    meta: *const c_char,
) -> *mut c_char {
    to_c(live_invite_json(&cstr(identity_seed), &cstr(stream), epoch, &cstr(key), &cstr(device_pub), &cstr(meta)))
}

/// # Safety
/// All pointer arguments must be null or valid NUL-terminated C strings.
#[no_mangle]
pub unsafe extern "C" fn ss_live_accept(device_seed: *const c_char, live_json: *const c_char) -> *mut c_char {
    to_c(live_accept_json(&cstr(device_seed), &cstr(live_json)))
}

// ── JNI (Android) ───────────────────────────────────────────────────────────

#[no_mangle]
pub extern "system" fn Java_com_denvion_splitseal_SealCore_nativeLiveNew<'local>(env: JNIEnv<'local>, _class: JClass<'local>) -> jstring {
    ret(env, live_new_json())
}

#[no_mangle]
pub extern "system" fn Java_com_denvion_splitseal_SealCore_nativeLiveKey<'local>(env: JNIEnv<'local>, _class: JClass<'local>) -> jstring {
    ret(env, live_key_json())
}

#[no_mangle]
pub extern "system" fn Java_com_denvion_splitseal_SealCore_nativeLiveIds<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    stream: JString<'local>,
    part: jint,
) -> jstring {
    let s = jstr(&mut env, &stream);
    ret(env, live_ids_json(&s, part.max(0) as u32))
}

#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_com_denvion_splitseal_SealCore_nativeLiveSealSegment<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    identity_seed: JString<'local>,
    stream: JString<'local>,
    epoch: jint,
    n: jlong,
    prev: JString<'local>,
    key: JString<'local>,
    in_path: JString<'local>,
    out_path: JString<'local>,
) -> jstring {
    let is = jstr(&mut env, &identity_seed);
    let st = jstr(&mut env, &stream);
    let pv = jstr(&mut env, &prev);
    let k = jstr(&mut env, &key);
    let ip = jstr(&mut env, &in_path);
    let op = jstr(&mut env, &out_path);
    ret(env, live_seal_segment_json(&is, &st, epoch.max(0) as u32, n.max(0) as u64, &pv, &k, &ip, &op))
}

#[no_mangle]
pub extern "system" fn Java_com_denvion_splitseal_SealCore_nativeLiveOpenSegment<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    stream: JString<'local>,
    from: JString<'local>,
    keys_json: JString<'local>,
    in_path: JString<'local>,
    out_path: JString<'local>,
) -> jstring {
    let st = jstr(&mut env, &stream);
    let fr = jstr(&mut env, &from);
    let ks = jstr(&mut env, &keys_json);
    let ip = jstr(&mut env, &in_path);
    let op = jstr(&mut env, &out_path);
    ret(env, live_open_segment_json(&st, &fr, &ks, &ip, &op))
}

#[no_mangle]
pub extern "system" fn Java_com_denvion_splitseal_SealCore_nativeLiveInvite<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    identity_seed: JString<'local>,
    stream: JString<'local>,
    epoch: jint,
    key: JString<'local>,
    device_pub: JString<'local>,
    meta: JString<'local>,
) -> jstring {
    let is = jstr(&mut env, &identity_seed);
    let st = jstr(&mut env, &stream);
    let k = jstr(&mut env, &key);
    let dp = jstr(&mut env, &device_pub);
    let m = jstr(&mut env, &meta);
    ret(env, live_invite_json(&is, &st, epoch.max(0) as u32, &k, &dp, &m))
}

#[no_mangle]
pub extern "system" fn Java_com_denvion_splitseal_SealCore_nativeLiveAccept<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    device_seed: JString<'local>,
    live_json: JString<'local>,
) -> jstring {
    let ds = jstr(&mut env, &device_seed);
    let lj = jstr(&mut env, &live_json);
    ret(env, live_accept_json(&ds, &lj))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn j(s: &str) -> Value {
        serde_json::from_str(s).unwrap()
    }

    /// (identity_seed, identity_pub, device_seed, device_pub) for a test person.
    fn person() -> (String, String, String, String) {
        let is = sc::random_32();
        let ds = sc::random_32();
        let ip = sc::SignId::from_seed(&is).public();
        let dp = sc::DeviceKey::from_seed(ds).public();
        (hex::encode(is), hex::encode(ip), hex::encode(ds), hex::encode(dp))
    }

    fn tmp(name: &str) -> String {
        let d = std::env::temp_dir().join(format!("live-test-{}", hex::encode(&sc::random_32()[..6])));
        std::fs::create_dir_all(&d).unwrap();
        d.join(name).to_string_lossy().into_owned()
    }

    #[test]
    fn segments_chain_sign_and_open() {
        let (is, ip, _, _) = person();
        let s = j(&live_new_json());
        let (stream, key) = (s["stream"].as_str().unwrap(), s["key"].as_str().unwrap());
        let plain = tmp("p0");
        std::fs::write(&plain, b"half a second of video").unwrap();

        let b0 = tmp("b0");
        let r0 = j(&live_seal_segment_json(&is, stream, 0, 0, "", key, &plain, &b0));
        assert_eq!(r0["ok"], true, "{r0}");
        let name0 = r0["name"].as_str().unwrap().to_string();
        // the relay accepts a blob only under the hash of its bytes: the name must be exactly that
        assert_eq!(name0, hex::encode(sc::hash("DSCP-1/media-chunk", &std::fs::read(&b0).unwrap())));

        let b1 = tmp("b1");
        let r1 = j(&live_seal_segment_json(&is, stream, 0, 1, &name0, key, &plain, &b1));
        assert_eq!(r1["ok"], true);

        let keys = json!({ "0": key }).to_string();
        let out = tmp("o1");
        let o1 = j(&live_open_segment_json(stream, &ip, &keys, &b1, &out));
        assert_eq!(o1["ok"], true, "{o1}");
        assert_eq!(o1["n"], 1);
        assert_eq!(o1["prev"], name0.as_str(), "segment 1 points at segment 0");
        assert_eq!(std::fs::read(&out).unwrap(), b"half a second of video");
    }

    #[test]
    fn tampering_and_wrong_streamer_are_refused() {
        let (is, ip, _, _) = person();
        let (_, other_ip, _, _) = person();
        let s = j(&live_new_json());
        let (stream, key) = (s["stream"].as_str().unwrap(), s["key"].as_str().unwrap());
        let plain = tmp("p");
        std::fs::write(&plain, b"frames").unwrap();
        let b = tmp("b");
        j(&live_seal_segment_json(&is, stream, 0, 0, "", key, &plain, &b));
        let keys = json!({ "0": key }).to_string();

        // someone else's identity key: the signature does not match
        let r = j(&live_open_segment_json(stream, &other_ip, &keys, &b, &tmp("o")));
        assert_eq!(r["reason"], "bad signature");

        // a flipped ciphertext byte: refused before any decryption
        let mut bytes = std::fs::read(&b).unwrap();
        let last = bytes.len() - 1;
        bytes[last] ^= 1;
        std::fs::write(&b, &bytes).unwrap();
        let r = j(&live_open_segment_json(stream, &ip, &keys, &b, &tmp("o")));
        assert_eq!(r["reason"], "bad signature");
    }

    #[test]
    fn a_removed_viewer_cannot_open_the_next_epoch() {
        let (is, ip, _, _) = person();
        let s = j(&live_new_json());
        let stream = s["stream"].as_str().unwrap();
        let k0 = s["key"].as_str().unwrap();
        let k1 = j(&live_key_json())["key"].as_str().unwrap().to_string();
        let plain = tmp("p");
        std::fs::write(&plain, b"after the ban").unwrap();
        let b = tmp("b");
        j(&live_seal_segment_json(&is, stream, 1, 40, &"ab".repeat(32), &k1, &plain, &b));

        // the removed viewer holds only the epoch-0 key
        let r = j(&live_open_segment_json(stream, &ip, &json!({ "0": k0 }).to_string(), &b, &tmp("o")));
        assert_eq!(r["ok"], false);
        assert_eq!(r["reason"], "no key");
        assert_eq!(r["epoch"], 1);
        // a forged "epoch 1" entry holding the old key opens nothing either
        let r = j(&live_open_segment_json(stream, &ip, &json!({ "1": k0 }).to_string(), &b, &tmp("o")));
        assert_eq!(r["reason"], "cannot open");
        // everyone still in the squad has the new key
        let r = j(&live_open_segment_json(stream, &ip, &json!({ "0": k0, "1": k1 }).to_string(), &b, &tmp("o")));
        assert_eq!(r["ok"], true);
    }

    #[test]
    fn invite_unwraps_only_for_its_device_and_only_unchanged() {
        let (streamer_is, streamer_ip, _, _) = person();
        let (_, _, viewer_ds, viewer_dp) = person();
        let (_, _, other_ds, _) = person();
        let s = j(&live_new_json());
        let (stream, key) = (s["stream"].as_str().unwrap(), s["key"].as_str().unwrap());
        let meta = r#"{"title":"Roblox with the squad"}"#;
        let inv = j(&live_invite_json(&streamer_is, stream, 0, key, &viewer_dp, meta));
        assert_eq!(inv["ok"], true);
        assert_eq!(
            inv["mailbox_tag"],
            hex::encode(mailbox_tag(&hex32(&viewer_dp).unwrap())).as_str(),
            "goes to the viewer's own mailbox"
        );
        let live = inv["live"].to_string();

        let a = j(&live_accept_json(&viewer_ds, &live));
        assert_eq!(a["ok"], true, "{a}");
        assert_eq!(a["key"], key);
        assert_eq!(a["from"], streamer_ip.as_str());
        assert_eq!(a["meta"], meta);

        // another phone cannot use it: the invite is addressed to (and wrapped for) the viewer
        assert_eq!(j(&live_accept_json(&other_ds, &live))["ok"], false);

        // a changed title (or anything else) breaks the streamer's signature
        let mut forged = inv["live"].clone();
        forged["meta"] = Value::String(r#"{"title":"something else"}"#.into());
        assert_eq!(j(&live_accept_json(&viewer_ds, &forged.to_string()))["reason"], "bad signature");
    }

    #[test]
    fn end_notice_carries_no_key() {
        let (is, _, viewer_ds, viewer_dp) = person();
        let stream = j(&live_new_json())["stream"].as_str().unwrap().to_string();
        let inv = j(&live_invite_json(&is, &stream, 0, "", &viewer_dp, r#"{"ended":true}"#));
        let a = j(&live_accept_json(&viewer_ds, &inv["live"].to_string()));
        assert_eq!(a["ok"], true);
        assert_eq!(a["key"], "");
        assert_eq!(a["meta"], r#"{"ended":true}"#);
    }

    #[test]
    fn ids_are_stable_and_distinct() {
        let stream = "11".repeat(32);
        let a = j(&live_ids_json(&stream, 0));
        let b = j(&live_ids_json(&stream, 1));
        assert_eq!(a, j(&live_ids_json(&stream, 0)));
        assert_ne!(a["part_id"], b["part_id"]);
        assert_eq!(a["watch_id"], b["watch_id"]);
        assert_eq!(a["part_id"].as_str().unwrap().len(), 64, "a relay piece-list id is 64 hex");
    }
}

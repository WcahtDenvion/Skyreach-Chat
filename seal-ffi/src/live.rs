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

// ── live chat ───────────────────────────────────────────────────────────────
//
// A viewer's message is signed by the viewer (identity key, bound to this stream and a time)
// and travels to the streamer's phone sealed under the live's key, as a small note in the
// streamer's mailbox (the relay's 15-second "typing" store, which takes JSON up to 1 KB):
//
//   note    = {"lc":1, "w": watch id (16 hex), "e": epoch, "b": base58(nonce[24] | ciphertext)}
//   comment = {"f": viewer identity, "n": name, "t": text, "ts": unix s, "sig": hex}
//
// The streamer's phone opens it and puts the comment itself into the next video segment, so
// every viewer sees it at the same moment of the stream, and it falls under the streamer's
// signature and segment chain: the live's fingerprint covers what was said as well as what was
// shown. Each viewer checks the comment's own signature too, so not even the streamer can put
// words in someone else's mouth. The relays see neither the text nor who wrote it.

/// Longest message (UTF-8 bytes) and name: together they keep a note under the relay's 1 KB.
const MAX_COMMENT_TEXT: usize = 300;
const MAX_COMMENT_NAME: usize = 48;

fn comment_digest(stream: &[u8; 32], ts: u64, name: &str, text: &str) -> [u8; 32] {
    let mut m = Vec::with_capacity(32 + 8 + 8 + name.len() + text.len());
    m.extend_from_slice(stream);
    m.extend_from_slice(&ts.to_le_bytes());
    for part in [name.as_bytes(), text.as_bytes()] {
        m.extend_from_slice(&(part.len() as u32).to_le_bytes());
        m.extend_from_slice(part);
    }
    sc::hash("DSCP-2/live-comment", &m)
}

fn comment_aad(stream: &[u8; 32], epoch: u32) -> Vec<u8> {
    let mut a = b"DSCP-2/live-note".to_vec();
    a.extend_from_slice(stream);
    a.extend_from_slice(&epoch.to_le_bytes());
    a
}

/// The longest prefix of `s` that fits in `max` bytes without cutting a character.
fn clip(s: &str, max: usize) -> &str {
    if s.len() <= max {
        return s;
    }
    let mut end = max;
    while !s.is_char_boundary(end) {
        end -= 1;
    }
    &s[..end]
}

/// Check a signed comment from this stream: `(from, name, text, ts)` or why not.
fn check_comment(stream: &[u8; 32], c: &Value) -> Result<(String, String, String, u64), &'static str> {
    let s = |k: &str| c.get(k).and_then(Value::as_str).unwrap_or_default().to_string();
    let Some(from) = hex32(&s("f")) else { return Err("bad sender") };
    let (name, text) = (s("n"), s("t"));
    let Some(ts) = c.get("ts").and_then(Value::as_u64) else { return Err("no time") };
    if text.trim().is_empty() || text.len() > MAX_COMMENT_TEXT || name.len() > MAX_COMMENT_NAME {
        return Err("bad text");
    }
    let Ok(sig) = hex::decode(s("sig")) else { return Err("bad signature") };
    let Ok(sig): Result<[u8; sc::SIG_LEN], _> = sig.try_into() else { return Err("bad signature") };
    if !sc::verify_sig(&from, &comment_digest(stream, ts, &name, &text), &sig) {
        return Err("bad signature");
    }
    Ok((hex::encode(from), name, text, ts))
}

/// Write a message to a live: `{ok, comment, note}`. `comment` is the signed message (the
/// streamer adds its own straight into the stream); `note` goes to the streamer's mailbox.
pub(crate) fn live_comment_json(identity_seed_hex: &str, stream_hex: &str, epoch: u32, key_hex: &str, name: &str, text: &str) -> String {
    let (Some(stream), Some(key)) = (hex32(stream_hex), hex32(key_hex)) else {
        return bad("bad stream id or key");
    };
    let text = text.trim();
    if text.is_empty() {
        return bad("empty");
    }
    if text.len() > MAX_COMMENT_TEXT {
        return bad("too long");
    }
    let name = clip(name.trim(), MAX_COMMENT_NAME);
    let me = sc::SignId::from_seed(&seed_from_hex(identity_seed_hex));
    let from = me.public();
    let ts = now_unix();
    let sig = me.sign(&comment_digest(&stream, ts, name, text));
    // compact inside the note: from | ts | sig | name length | name | text
    let mut plain = Vec::with_capacity(32 + 8 + sc::SIG_LEN + 1 + name.len() + text.len());
    plain.extend_from_slice(&from);
    plain.extend_from_slice(&ts.to_le_bytes());
    plain.extend_from_slice(&sig);
    plain.push(name.len() as u8);
    plain.extend_from_slice(name.as_bytes());
    plain.extend_from_slice(text.as_bytes());
    let Ok((ct, nonce)) = sc::aead_seal(&key, &comment_aad(&stream, epoch), &plain) else {
        return bad("seal failed");
    };
    let mut boxed = nonce.to_vec();
    boxed.extend_from_slice(&ct);
    let watch = sc::hash("DSCP-2/live-watch", &stream);
    json!({
        "ok": true,
        "comment": { "f": hex::encode(from), "n": name, "t": text, "ts": ts, "sig": hex::encode(sig) },
        "note": { "lc": 1, "w": hex::encode(&watch[..8]), "e": epoch, "b": bs58::encode(boxed).into_string() },
    })
    .to_string()
}

/// The streamer opens a viewer's note: `{ok, comment, from, name, text, ts, epoch}`.
/// `keys_json` maps epoch -> key hex, as for segments. Whether `from` may still talk (is in
/// the squad, was not removed) is the app's call.
pub(crate) fn live_open_comment_json(stream_hex: &str, keys_json: &str, note_json: &str) -> String {
    let Some(stream) = hex32(stream_hex) else { return bad("bad stream id") };
    let Ok(note): Result<Value, _> = serde_json::from_str(note_json) else { return bad("bad note") };
    let watch = sc::hash("DSCP-2/live-watch", &stream);
    if note.get("w").and_then(Value::as_str) != Some(hex::encode(&watch[..8]).as_str()) {
        return bad("another live");
    }
    let Some(epoch) = note.get("e").and_then(Value::as_u64).and_then(|e| u32::try_from(e).ok()) else {
        return bad("bad epoch");
    };
    let keys: Value = serde_json::from_str(keys_json).unwrap_or(Value::Null);
    let Some(key) = keys.get(epoch.to_string()).and_then(Value::as_str).and_then(hex32) else {
        return bad("no key");
    };
    let Ok(boxed) = bs58::decode(note.get("b").and_then(Value::as_str).unwrap_or_default()).into_vec() else {
        return bad("bad note");
    };
    if boxed.len() < sc::NONCE_LEN {
        return bad("bad note");
    }
    let (nonce, ct) = boxed.split_at(sc::NONCE_LEN);
    let nonce: [u8; sc::NONCE_LEN] = nonce.try_into().expect("nonce");
    let Ok(plain) = sc::aead_open(&key, &nonce, &comment_aad(&stream, epoch), ct) else {
        return bad("cannot open");
    };
    let head = 32 + 8 + sc::SIG_LEN + 1;
    if plain.len() < head {
        return bad("bad note");
    }
    let name_len = plain[head - 1] as usize;
    if plain.len() < head + name_len {
        return bad("bad note");
    }
    let (Ok(name), Ok(text)) = (std::str::from_utf8(&plain[head..head + name_len]), std::str::from_utf8(&plain[head + name_len..])) else {
        return bad("bad text");
    };
    let ts = u64::from_le_bytes(plain[32..40].try_into().expect("8 bytes"));
    let comment = json!({
        "f": hex::encode(&plain[..32]),
        "n": name,
        "t": text,
        "ts": ts,
        "sig": hex::encode(&plain[40..40 + sc::SIG_LEN]),
    });
    match check_comment(&stream, &comment) {
        Ok((from, name, text, ts)) => json!({
            "ok": true, "comment": comment, "from": from, "name": name, "text": text, "ts": ts, "epoch": epoch,
        })
        .to_string(),
        Err(why) => bad(why),
    }
}

/// A viewer checks a comment found in the stream: `{ok, from, name, text, ts}`.
pub(crate) fn live_check_comment_json(stream_hex: &str, comment_json: &str) -> String {
    let Some(stream) = hex32(stream_hex) else { return bad("bad stream id") };
    let Ok(c): Result<Value, _> = serde_json::from_str(comment_json) else { return bad("bad comment") };
    match check_comment(&stream, &c) {
        Ok((from, name, text, ts)) => json!({ "ok": true, "from": from, "name": name, "text": text, "ts": ts }).to_string(),
        Err(why) => bad(why),
    }
}

// ── public lives ("anyone on Denvion") ──────────────────────────────────────
//
// A public live is the same stream, but its key goes into a signed card on the relays' `/lives`
// list (seal_core::public_live) instead of into invites, so anyone with the app can watch.
// Segments and chat stay signed: nobody can fake what the streamer showed or said, or post a
// card for someone else's live.

/// My public live's card: `{ok, card}`. `key_hex` empty (and `ended`) for the last card.
pub(crate) fn live_public_card_json(identity_seed_hex: &str, stream_hex: &str, device_pub_hex: &str, epoch: u32, key_hex: &str, ended: bool, meta: &str) -> String {
    let (Some(stream), Some(device)) = (hex32(stream_hex), hex32(device_pub_hex)) else {
        return bad("bad stream id or device pubkey");
    };
    let key = if ended { None } else {
        let Some(k) = hex32(key_hex) else { return bad("bad key") };
        Some(k)
    };
    if meta.len() > seal_core::public_live::MAX_META {
        return bad("meta too big");
    }
    let me = sc::SignId::from_seed(&seed_from_hex(identity_seed_hex));
    let card = seal_core::public_live::sign_card(&me, &stream, &device, epoch, key.as_ref(), ended, meta, now_unix());
    json!({ "ok": true, "card": card }).to_string()
}

/// Check a card from `/lives`: `{ok, stream, from, device, epoch, key, ts, ended, meta}`.
pub(crate) fn live_check_public_json(card_json: &str) -> String {
    let Ok(v): Result<Value, _> = serde_json::from_str(card_json) else { return bad("bad card") };
    match seal_core::public_live::check_card(&v) {
        Ok(c) => json!({
            "ok": true,
            "stream": hex::encode(c.stream),
            "from": hex::encode(c.from),
            "device": hex::encode(c.device),
            "epoch": c.epoch,
            "key": c.key.map(hex::encode).unwrap_or_default(),
            "ts": c.ts,
            "ended": c.ended,
            "meta": c.meta,
        })
        .to_string(),
        Err(why) => bad(why),
    }
}

// ── status ("presence"; seal_core::presence) ─────────────────────────────────
//
// A person's status (Available, Away, In a call, Busy…) is a small card signed with their
// identity, kept by the relays under a tag made from that identity: only someone who knows it
// (a contact, a group member) can ask for it, and only its signer can replace it.

/// My status card: `{ok, card, tag}`, signed now, kept by the relays for `keep_s` seconds.
pub(crate) fn presence_card_json(identity_seed_hex: &str, status: &str, auto: bool, keep_s: u64) -> String {
    let me = sc::SignId::from_seed(&seed_from_hex(identity_seed_hex));
    match seal_core::presence::sign_card(&me, status, auto, now_unix(), keep_s) {
        Ok(card) => json!({ "ok": true, "card": card, "tag": hex::encode(seal_core::presence::tag_for(&me.public())) }).to_string(),
        Err(why) => bad(why),
    }
}

/// Check a card from the relays: `{ok, from, s, auto, ts, exp}`.
pub(crate) fn presence_check_json(card_json: &str) -> String {
    let Ok(v): Result<Value, _> = serde_json::from_str(card_json) else { return bad("bad card") };
    match seal_core::presence::check_card(&v) {
        Ok(p) => json!({ "ok": true, "from": hex::encode(p.from), "s": p.status, "auto": p.auto, "ts": p.ts, "exp": p.exp }).to_string(),
        Err(why) => bad(why),
    }
}

/// The relays' tag for someone's status card: `{ok, tag}`.
pub(crate) fn presence_tag_json(identity_pub_hex: &str) -> String {
    match hex32(identity_pub_hex) {
        Some(p) => json!({ "ok": true, "tag": hex::encode(seal_core::presence::tag_for(&p)) }).to_string(),
        None => bad("bad identity pubkey"),
    }
}

// ── C ABI (iOS) ─────────────────────────────────────────────────────────────

/// # Safety
/// `identity_seed` and `status` must be null or valid NUL-terminated C strings.
#[no_mangle]
pub unsafe extern "C" fn ss_presence_card(identity_seed: *const c_char, status: *const c_char, auto: u32, keep_s: u32) -> *mut c_char {
    to_c(presence_card_json(&cstr(identity_seed), &cstr(status), auto != 0, keep_s as u64))
}

/// # Safety
/// `card` must be null or a valid NUL-terminated C string.
#[no_mangle]
pub unsafe extern "C" fn ss_presence_check(card: *const c_char) -> *mut c_char {
    to_c(presence_check_json(&cstr(card)))
}

/// # Safety
/// `identity_pub` must be null or a valid NUL-terminated C string.
#[no_mangle]
pub unsafe extern "C" fn ss_presence_tag(identity_pub: *const c_char) -> *mut c_char {
    to_c(presence_tag_json(&cstr(identity_pub)))
}

/// # Safety
/// All pointer arguments must be null or valid NUL-terminated C strings.
#[no_mangle]
pub unsafe extern "C" fn ss_live_public_card(
    identity_seed: *const c_char,
    stream: *const c_char,
    device_pub: *const c_char,
    epoch: u32,
    key: *const c_char,
    ended: u32,
    meta: *const c_char,
) -> *mut c_char {
    to_c(live_public_card_json(&cstr(identity_seed), &cstr(stream), &cstr(device_pub), epoch, &cstr(key), ended != 0, &cstr(meta)))
}

/// # Safety
/// `card` must be null or a valid NUL-terminated C string.
#[no_mangle]
pub unsafe extern "C" fn ss_live_check_public(card: *const c_char) -> *mut c_char {
    to_c(live_check_public_json(&cstr(card)))
}

/// # Safety
/// All pointer arguments must be null or valid NUL-terminated C strings.
#[no_mangle]
pub unsafe extern "C" fn ss_live_comment(
    identity_seed: *const c_char,
    stream: *const c_char,
    epoch: u32,
    key: *const c_char,
    name: *const c_char,
    text: *const c_char,
) -> *mut c_char {
    to_c(live_comment_json(&cstr(identity_seed), &cstr(stream), epoch, &cstr(key), &cstr(name), &cstr(text)))
}

/// # Safety
/// All pointer arguments must be null or valid NUL-terminated C strings.
#[no_mangle]
pub unsafe extern "C" fn ss_live_open_comment(stream: *const c_char, keys_json: *const c_char, note_json: *const c_char) -> *mut c_char {
    to_c(live_open_comment_json(&cstr(stream), &cstr(keys_json), &cstr(note_json)))
}

/// # Safety
/// All pointer arguments must be null or valid NUL-terminated C strings.
#[no_mangle]
pub unsafe extern "C" fn ss_live_check_comment(stream: *const c_char, comment_json: *const c_char) -> *mut c_char {
    to_c(live_check_comment_json(&cstr(stream), &cstr(comment_json)))
}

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

#[no_mangle]
pub extern "system" fn Java_com_denvion_splitseal_SealCore_nativeLiveComment<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    identity_seed: JString<'local>,
    stream: JString<'local>,
    epoch: jint,
    key: JString<'local>,
    name: JString<'local>,
    text: JString<'local>,
) -> jstring {
    let is = jstr(&mut env, &identity_seed);
    let st = jstr(&mut env, &stream);
    let k = jstr(&mut env, &key);
    let nm = jstr(&mut env, &name);
    let tx = jstr(&mut env, &text);
    ret(env, live_comment_json(&is, &st, epoch.max(0) as u32, &k, &nm, &tx))
}

#[no_mangle]
pub extern "system" fn Java_com_denvion_splitseal_SealCore_nativeLiveOpenComment<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    stream: JString<'local>,
    keys_json: JString<'local>,
    note_json: JString<'local>,
) -> jstring {
    let st = jstr(&mut env, &stream);
    let ks = jstr(&mut env, &keys_json);
    let nj = jstr(&mut env, &note_json);
    ret(env, live_open_comment_json(&st, &ks, &nj))
}

#[no_mangle]
pub extern "system" fn Java_com_denvion_splitseal_SealCore_nativeLiveCheckComment<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    stream: JString<'local>,
    comment_json: JString<'local>,
) -> jstring {
    let st = jstr(&mut env, &stream);
    let cj = jstr(&mut env, &comment_json);
    ret(env, live_check_comment_json(&st, &cj))
}

#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_com_denvion_splitseal_SealCore_nativeLivePublicCard<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    identity_seed: JString<'local>,
    stream: JString<'local>,
    device_pub: JString<'local>,
    epoch: jint,
    key: JString<'local>,
    ended: jint,
    meta: JString<'local>,
) -> jstring {
    let is = jstr(&mut env, &identity_seed);
    let st = jstr(&mut env, &stream);
    let dp = jstr(&mut env, &device_pub);
    let k = jstr(&mut env, &key);
    let m = jstr(&mut env, &meta);
    ret(env, live_public_card_json(&is, &st, &dp, epoch.max(0) as u32, &k, ended != 0, &m))
}

#[no_mangle]
pub extern "system" fn Java_com_denvion_splitseal_SealCore_nativeLiveCheckPublic<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    card: JString<'local>,
) -> jstring {
    let c = jstr(&mut env, &card);
    ret(env, live_check_public_json(&c))
}

#[no_mangle]
pub extern "system" fn Java_com_denvion_splitseal_SealCore_nativePresenceCard<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    identity_seed: JString<'local>,
    status: JString<'local>,
    auto: jint,
    keep_s: jint,
) -> jstring {
    let is = jstr(&mut env, &identity_seed);
    let st = jstr(&mut env, &status);
    ret(env, presence_card_json(&is, &st, auto != 0, keep_s.max(0) as u64))
}

#[no_mangle]
pub extern "system" fn Java_com_denvion_splitseal_SealCore_nativePresenceCheck<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    card: JString<'local>,
) -> jstring {
    let c = jstr(&mut env, &card);
    ret(env, presence_check_json(&c))
}

#[no_mangle]
pub extern "system" fn Java_com_denvion_splitseal_SealCore_nativePresenceTag<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    identity_pub: JString<'local>,
) -> jstring {
    let p = jstr(&mut env, &identity_pub);
    ret(env, presence_tag_json(&p))
}

// ── meetings ("Start a meeting"; seal_core::meet) ──────────────────────────────
//
// A meeting's media goes through a real-time meeting server that forwards frames it cannot open:
// every frame is encrypted on the phone with the meeting key. The room id and key reach the others
// in the same sealed, signed invites as a live (`live_invite_json`, meta kind "meet"). To join, a
// person shows the meeting service a pass signed with their identity (the host's pass also proves
// they made the room).

/// A new meeting I host: `{ok, room, nonce, key}` (nonce: keep it, it proves I made the room;
/// key: the frame key everyone in the meeting uses).
pub(crate) fn meet_new_json(identity_seed_hex: &str) -> String {
    let me = sc::SignId::from_seed(&seed_from_hex(identity_seed_hex));
    let nonce = sc::random_32();
    let room = seal_core::meet::room_id(&me.public(), &nonce);
    json!({
        "ok": true,
        "room": hex::encode(room),
        "nonce": hex::encode(nonce),
        "key": hex::encode(sc::random_32()),
    })
    .to_string()
}

/// My pass for a meeting, for the meeting service: `{ok, pass}`. `nonce_hex` only when I host it.
pub(crate) fn meet_pass_json(identity_seed_hex: &str, room_hex: &str, nonce_hex: &str, name: &str) -> String {
    let Some(room) = hex32(room_hex) else { return bad("bad room") };
    let nonce = match nonce_hex.trim() {
        "" => None,
        n => match hex32(n) {
            Some(n) => Some(n),
            None => return bad("bad nonce"),
        },
    };
    let me = sc::SignId::from_seed(&seed_from_hex(identity_seed_hex));
    let pass = seal_core::meet::sign_pass(&me, &room, name, nonce.as_ref(), now_unix());
    json!({ "ok": true, "pass": pass }).to_string()
}

/// # Safety
/// `identity_seed` must be null or a valid NUL-terminated C string.
#[no_mangle]
pub unsafe extern "C" fn ss_meet_new(identity_seed: *const c_char) -> *mut c_char {
    to_c(meet_new_json(&cstr(identity_seed)))
}

/// # Safety
/// All pointer arguments must be null or valid NUL-terminated C strings.
#[no_mangle]
pub unsafe extern "C" fn ss_meet_pass(
    identity_seed: *const c_char,
    room: *const c_char,
    nonce: *const c_char,
    name: *const c_char,
) -> *mut c_char {
    to_c(meet_pass_json(&cstr(identity_seed), &cstr(room), &cstr(nonce), &cstr(name)))
}

#[no_mangle]
pub extern "system" fn Java_com_denvion_splitseal_SealCore_nativeMeetNew<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    identity_seed: JString<'local>,
) -> jstring {
    let is = jstr(&mut env, &identity_seed);
    ret(env, meet_new_json(&is))
}

#[no_mangle]
pub extern "system" fn Java_com_denvion_splitseal_SealCore_nativeMeetPass<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    identity_seed: JString<'local>,
    room: JString<'local>,
    nonce: JString<'local>,
    name: JString<'local>,
) -> jstring {
    let is = jstr(&mut env, &identity_seed);
    let r = jstr(&mut env, &room);
    let n = jstr(&mut env, &nonce);
    let nm = jstr(&mut env, &name);
    ret(env, meet_pass_json(&is, &r, &n, &nm))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn j(s: &str) -> Value {
        serde_json::from_str(s).unwrap()
    }

    #[test]
    fn meet_new_and_passes_round_trip() {
        let (is, ipub, _, _) = person();
        let m = j(&meet_new_json(&is));
        assert_eq!(m["ok"], true);
        let room = m["room"].as_str().unwrap();
        let nonce = m["nonce"].as_str().unwrap();
        assert_eq!(m["key"].as_str().unwrap().len(), 64);
        let host = j(&meet_pass_json(&is, room, nonce, "Maya"));
        let checked = seal_core::meet::check_pass(&host["pass"]).expect("host pass");
        assert!(checked.host);
        assert_eq!(hex::encode(checked.from), ipub);
        let guest = j(&meet_pass_json(&is, room, "", "Maya"));
        assert!(!seal_core::meet::check_pass(&guest["pass"]).unwrap().host);
        assert_eq!(j(&meet_pass_json(&is, "zz", "", "x"))["ok"], false);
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
    fn a_stranger_watches_a_public_live_from_its_card() {
        let (is, ip, _, dp) = person();
        let s = j(&live_new_json());
        let (stream, key) = (s["stream"].as_str().unwrap(), s["key"].as_str().unwrap());
        let meta = r#"{"title":"open","mode":"public"}"#;
        let made = j(&live_public_card_json(&is, stream, &dp, 0, key, false, meta));
        assert_eq!(made["ok"], true, "{made}");
        let card = made["card"].to_string();

        // anyone: check the card, take the key, open a segment, read the chat
        let c = j(&live_check_public_json(&card));
        assert_eq!(c["ok"], true, "{c}");
        assert_eq!((c["from"].as_str(), c["device"].as_str(), c["meta"].as_str()), (Some(ip.as_str()), Some(dp.as_str()), Some(meta)));
        let plain = tmp("pp");
        std::fs::write(&plain, b"public picture").unwrap();
        let blob = tmp("pb");
        assert_eq!(j(&live_seal_segment_json(&is, stream, 0, 0, "", key, &plain, &blob))["ok"], true);
        let keys = json!({ "0": c["key"] }).to_string();
        let out = tmp("po");
        assert_eq!(j(&live_open_segment_json(stream, c["from"].as_str().unwrap(), &keys, &blob, &out))["ok"], true);
        assert_eq!(std::fs::read(&out).unwrap(), b"public picture");

        // a stranger's message reaches the streamer under the same key
        let (viewer_is, viewer_ip, _, _) = person();
        let said = j(&live_comment_json(&viewer_is, stream, 0, c["key"].as_str().unwrap(), "Sam", "hello"));
        let opened = j(&live_open_comment_json(stream, &keys, &said["note"].to_string()));
        assert_eq!((opened["ok"].as_bool(), opened["from"].as_str()), (Some(true), Some(viewer_ip.as_str())));

        // the end card carries no key; a changed card fails
        let end = j(&live_public_card_json(&is, stream, &dp, 0, "", true, meta));
        let e = j(&live_check_public_json(&end["card"].to_string()));
        assert_eq!((e["ended"].as_bool(), e["key"].as_str()), (Some(true), Some("")));
        let mut bad = made["card"].clone();
        bad["meta"] = json!("{}");
        assert_eq!(j(&live_check_public_json(&bad.to_string()))["ok"], false);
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
    fn comments_reach_the_streamer_and_check_out_for_viewers() {
        let (viewer_is, viewer_ip, _, _) = person();
        let s = j(&live_new_json());
        let (stream, key) = (s["stream"].as_str().unwrap(), s["key"].as_str().unwrap());
        let c = j(&live_comment_json(&viewer_is, stream, 0, key, "Sam", "nice save 🔥"));
        assert_eq!(c["ok"], true, "{c}");
        let note = c["note"].to_string();
        assert!(!note.contains("nice save") && !note.contains(&viewer_ip), "the relay sees neither text nor sender");

        // the streamer opens it with the live's keys
        let keys = json!({ "0": key }).to_string();
        let o = j(&live_open_comment_json(stream, &keys, &note));
        assert_eq!(o["ok"], true, "{o}");
        assert_eq!(o["from"], viewer_ip.as_str());
        assert_eq!(o["name"], "Sam");
        assert_eq!(o["text"], "nice save 🔥");
        assert_eq!(o["comment"], c["comment"], "the streamer forwards exactly what the viewer signed");

        // every viewer checks the forwarded comment's own signature
        let fwd = o["comment"].to_string();
        assert_eq!(j(&live_check_comment_json(stream, &fwd))["ok"], true);
        // words put in Sam's mouth (by the streamer or anyone) fail
        let mut forged = o["comment"].clone();
        forged["t"] = Value::String("something Sam never said".into());
        assert_eq!(j(&live_check_comment_json(stream, &forged.to_string()))["reason"], "bad signature");
        // and a comment cannot be carried into another live
        let other = j(&live_new_json())["stream"].as_str().unwrap().to_string();
        assert_eq!(j(&live_check_comment_json(&other, &fwd))["reason"], "bad signature");
    }

    #[test]
    fn comment_notes_fit_the_relay_and_need_the_key() {
        let (is, _, _, _) = person();
        let s = j(&live_new_json());
        let (stream, key) = (s["stream"].as_str().unwrap(), s["key"].as_str().unwrap());
        // the longest message and name allowed, all 4-byte characters: still under the relay's 1 KB
        let text = "🔥".repeat(MAX_COMMENT_TEXT / 4);
        let c = j(&live_comment_json(&is, stream, 3, key, &"é".repeat(40), &text));
        assert_eq!(c["ok"], true, "{c}");
        assert!(c["note"].to_string().len() < 1024, "{}", c["note"].to_string().len());
        assert_eq!(j(&live_comment_json(&is, stream, 0, key, "x", &"a".repeat(MAX_COMMENT_TEXT + 1)))["reason"], "too long");
        assert_eq!(j(&live_comment_json(&is, stream, 0, key, "x", "   "))["reason"], "empty");

        let note = c["note"].to_string();
        // someone without the key (the relay, or a removed viewer after the key changed) can't open it
        let other_key = j(&live_key_json())["key"].as_str().unwrap().to_string();
        assert_eq!(j(&live_open_comment_json(stream, &json!({ "3": other_key }).to_string(), &note))["reason"], "cannot open");
        assert_eq!(j(&live_open_comment_json(stream, &json!({ "0": key }).to_string(), &note))["reason"], "no key");
        let other = j(&live_new_json())["stream"].as_str().unwrap().to_string();
        assert_eq!(j(&live_open_comment_json(&other, &json!({ "3": key }).to_string(), &note))["reason"], "another live");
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

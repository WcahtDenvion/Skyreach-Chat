//! Public lives ("anyone on Denvion"): the signed card a streamer posts to the relays' `/lives`
//! list so that anyone with the app can find the live and watch it.
//!
//! A squad live (seal-ffi live.rs) hands its key only to invited friends. A public live puts the
//! key in this card instead, in the clear: anyone can watch it, the relays included. What stays
//! true is that every segment and every chat message is still signed, so nobody can fake what
//! the streamer showed or said, and nobody can post, change or take down a card for someone
//! else's live (the relays check the signature; viewers check it again).
//!
//! ```text
//! card = {"pl":1, "stream", "from" (identity), "device" (where watch notes and chat go),
//!         "epoch", "key" ("" once ended), "ts", "ended", "meta" (app JSON string), "sig"}
//! ```

use serde_json::{json, Value};

use seal_crypto as sc;

/// The app's meta (title, name, start time, viewer count...) is small; anything bigger is not a card.
pub const MAX_META: usize = 600;
/// A whole card as JSON: what a relay accepts.
pub const MAX_CARD: usize = 2048;

/// A checked card.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PublicLive {
    pub stream: [u8; 32],
    pub from: [u8; 32],
    pub device: [u8; 32],
    pub epoch: u32,
    /// The key viewers open segments with; `None` once the live has ended.
    pub key: Option<[u8; 32]>,
    pub ts: u64,
    pub ended: bool,
    pub meta: String,
}

#[allow(clippy::too_many_arguments)]
fn digest(stream: &[u8; 32], from: &[u8; 32], device: &[u8; 32], epoch: u32, ts: u64, ended: bool, key: &[u8], meta: &[u8]) -> [u8; 32] {
    let mut m = Vec::with_capacity(96 + 4 + 8 + 1 + 8 + key.len() + meta.len());
    m.extend_from_slice(stream);
    m.extend_from_slice(from);
    m.extend_from_slice(device);
    m.extend_from_slice(&epoch.to_le_bytes());
    m.extend_from_slice(&ts.to_le_bytes());
    m.push(ended as u8);
    for part in [key, meta] {
        m.extend_from_slice(&(part.len() as u32).to_le_bytes());
        m.extend_from_slice(part);
    }
    sc::hash("DSCP-2/live-public", &m)
}

fn hex32(s: &str) -> Option<[u8; 32]> {
    hex_decode(s.trim()).and_then(|v| v.try_into().ok())
}

fn hex_decode(s: &str) -> Option<Vec<u8>> {
    if s.len() % 2 != 0 {
        return None;
    }
    (0..s.len()).step_by(2).map(|i| u8::from_str_radix(s.get(i..i + 2)?, 16).ok()).collect()
}

fn hex_encode(b: &[u8]) -> String {
    b.iter().map(|x| format!("{x:02x}")).collect()
}

/// Sign a card for my live. `key` is `None` for the last card, the one saying it ended.
#[allow(clippy::too_many_arguments)]
pub fn sign_card(identity: &sc::SignId, stream: &[u8; 32], device: &[u8; 32], epoch: u32, key: Option<&[u8; 32]>, ended: bool, meta: &str, ts: u64) -> Value {
    let from = identity.public();
    let key_bytes: &[u8] = key.map(|k| &k[..]).unwrap_or(&[]);
    let sig = identity.sign(&digest(stream, &from, device, epoch, ts, ended, key_bytes, meta.as_bytes()));
    json!({
        "pl": 1,
        "stream": hex_encode(stream),
        "from": hex_encode(&from),
        "device": hex_encode(device),
        "epoch": epoch,
        "key": hex_encode(key_bytes),
        "ts": ts,
        "ended": ended,
        "meta": meta,
        "sig": hex_encode(&sig),
    })
}

/// Check a card: well formed, signed by its `from`. Freshness (`ts`) is the caller's call.
pub fn check_card(card: &Value) -> Result<PublicLive, &'static str> {
    let s = |k: &str| card.get(k).and_then(Value::as_str).unwrap_or_default();
    if card.get("pl").and_then(Value::as_u64) != Some(1) {
        return Err("not a public live card");
    }
    let (Some(stream), Some(from), Some(device)) = (hex32(s("stream")), hex32(s("from")), hex32(s("device"))) else {
        return Err("bad id");
    };
    let (Some(epoch), Some(ts)) = (card.get("epoch").and_then(Value::as_u64), card.get("ts").and_then(Value::as_u64)) else {
        return Err("incomplete card");
    };
    let Ok(epoch) = u32::try_from(epoch) else { return Err("bad epoch") };
    let ended = card.get("ended").and_then(Value::as_bool).unwrap_or(false);
    let meta = s("meta");
    if meta.len() > MAX_META {
        return Err("meta too big");
    }
    let key = if ended {
        if !s("key").is_empty() {
            return Err("an ended live has no key");
        }
        None
    } else {
        Some(hex32(s("key")).ok_or("bad key")?)
    };
    let sig: [u8; sc::SIG_LEN] = hex_decode(s("sig")).and_then(|v| v.try_into().ok()).ok_or("bad signature")?;
    let key_bytes: &[u8] = key.as_ref().map(|k| &k[..]).unwrap_or(&[]);
    if !sc::verify_sig(&from, &digest(&stream, &from, &device, epoch, ts, ended, key_bytes, meta.as_bytes()), &sig) {
        return Err("bad signature");
    }
    Ok(PublicLive { stream, from, device, epoch, key, ts, ended, meta: meta.to_string() })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cards_check_out_and_cannot_be_altered() {
        let me = sc::SignId::from_seed(&[7u8; 32]);
        let (stream, device, key) = ([1u8; 32], [2u8; 32], [3u8; 32]);
        let card = sign_card(&me, &stream, &device, 0, Some(&key), false, r#"{"title":"hi"}"#, 1_000);
        let ok = check_card(&card).expect("valid");
        assert_eq!((ok.stream, ok.from, ok.device, ok.key, ok.ended), (stream, me.public(), device, Some(key), false));
        assert!(card.to_string().len() < MAX_CARD);

        // every field is covered by the signature
        for (k, v) in [
            ("key", json!(hex_encode(&[4u8; 32]))),
            ("device", json!(hex_encode(&[5u8; 32]))),
            ("meta", json!(r#"{"title":"bye"}"#)),
            ("ts", json!(1_001)),
            ("epoch", json!(1)),
        ] {
            let mut bad = card.clone();
            bad[k] = v;
            assert_eq!(check_card(&bad), Err("bad signature"), "{k}");
        }
        // someone else can't sign for my stream under my name
        let other = sc::SignId::from_seed(&[8u8; 32]);
        let mut forged = sign_card(&other, &stream, &device, 0, Some(&key), false, "{}", 1_000);
        forged["from"] = json!(hex_encode(&me.public()));
        assert_eq!(check_card(&forged), Err("bad signature"));
    }

    #[test]
    fn an_ended_card_carries_no_key() {
        let me = sc::SignId::from_seed(&[7u8; 32]);
        let end = sign_card(&me, &[1u8; 32], &[2u8; 32], 0, None, true, "{}", 2_000);
        let c = check_card(&end).expect("valid");
        assert!(c.ended && c.key.is_none());
        let mut with_key = end.clone();
        with_key["key"] = json!(hex_encode(&[3u8; 32]));
        assert!(check_card(&with_key).is_err());
        // a live card without a key is refused
        let mut no_key = sign_card(&me, &[1u8; 32], &[2u8; 32], 0, Some(&[3u8; 32]), false, "{}", 2_000);
        no_key["key"] = json!("");
        assert!(check_card(&no_key).is_err());
    }
}

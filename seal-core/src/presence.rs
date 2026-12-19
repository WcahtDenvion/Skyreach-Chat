//! A person's status ("presence", owner 2026-12-19): the small signed card a phone posts to the
//! relays so their contacts and group members see a badge on their picture — Available, Away,
//! In a call, Busy, Do not disturb, Be right back, Out of office, Offline.
//!
//! The relays keep each person's newest card under a tag made from their identity key, so only
//! someone who knows that key (a contact, a group member) can ask for it. Only its signer can post
//! or replace it (the relays check the signature; phones check it again). A card is signed, not
//! sealed: the relays can read a status, as they read a public live card.
//!
//! ```text
//! card = {"ps":1, "from" (identity), "s" (status), "auto" (the app chose it, not the person),
//!         "ts" (when signed), "exp" (when the relays let it go), "sig"}
//! tag  = BLAKE3("DSCP-2/presence-tag" 0x1F from)
//! ```
//!
//! A status the person picked (Busy, Out of office…) is kept until `exp`, up to [`MAX_KEEP_S`];
//! an automatic one (Available, Away, In a call) is kept a few minutes and re-signed while the app
//! is open, so a closed app soon shows as offline.

use serde_json::{json, Value};

use seal_crypto as sc;

/// A whole card as JSON: what a relay accepts.
pub const MAX_CARD: usize = 512;
/// The longest a card may ask the relays to keep it.
pub const MAX_KEEP_S: u64 = 7 * 24 * 3600;
/// A status is a short lowercase word ("available", "dnd"…). Apps show the ones they know; a
/// newer app's new word passes through older relays.
pub const MAX_STATUS: usize = 12;

/// A checked card.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Presence {
    pub from: [u8; 32],
    pub status: String,
    pub auto: bool,
    pub ts: u64,
    pub exp: u64,
}

/// The relays' key for `from`'s card.
pub fn tag_for(from: &[u8; 32]) -> [u8; 32] {
    sc::hash("DSCP-2/presence-tag", from)
}

fn digest(from: &[u8; 32], status: &str, auto: bool, ts: u64, exp: u64) -> [u8; 32] {
    let mut m = Vec::with_capacity(32 + 4 + status.len() + 1 + 16);
    m.extend_from_slice(from);
    m.extend_from_slice(&(status.len() as u32).to_le_bytes());
    m.extend_from_slice(status.as_bytes());
    m.push(auto as u8);
    m.extend_from_slice(&ts.to_le_bytes());
    m.extend_from_slice(&exp.to_le_bytes());
    sc::hash("DSCP-2/presence", &m)
}

fn status_ok(s: &str) -> bool {
    !s.is_empty() && s.len() <= MAX_STATUS && s.bytes().all(|b| b.is_ascii_lowercase())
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

/// Sign my status card: kept by the relays until `ts + keep_s` (at most [`MAX_KEEP_S`]).
pub fn sign_card(identity: &sc::SignId, status: &str, auto: bool, ts: u64, keep_s: u64) -> Result<Value, &'static str> {
    if !status_ok(status) {
        return Err("bad status");
    }
    let exp = ts + keep_s.clamp(1, MAX_KEEP_S);
    let from = identity.public();
    let sig = identity.sign(&digest(&from, status, auto, ts, exp));
    Ok(json!({
        "ps": 1,
        "from": hex_encode(&from),
        "s": status,
        "auto": auto,
        "ts": ts,
        "exp": exp,
        "sig": hex_encode(&sig),
    }))
}

/// Check a card: well formed, signed by its `from`. Freshness (`ts`, `exp`) is the caller's call.
pub fn check_card(card: &Value) -> Result<Presence, &'static str> {
    if card.get("ps").and_then(Value::as_u64) != Some(1) {
        return Err("not a status card");
    }
    let s = |k: &str| card.get(k).and_then(Value::as_str).unwrap_or_default();
    let from: [u8; 32] = hex_decode(s("from")).and_then(|v| v.try_into().ok()).ok_or("bad id")?;
    let status = s("s");
    if !status_ok(status) {
        return Err("bad status");
    }
    let auto = card.get("auto").and_then(Value::as_bool).unwrap_or(false);
    let (Some(ts), Some(exp)) = (card.get("ts").and_then(Value::as_u64), card.get("exp").and_then(Value::as_u64)) else {
        return Err("incomplete card");
    };
    if exp <= ts || exp - ts > MAX_KEEP_S {
        return Err("bad expiry");
    }
    let sig: [u8; sc::SIG_LEN] = hex_decode(s("sig")).and_then(|v| v.try_into().ok()).ok_or("bad signature")?;
    if !sc::verify_sig(&from, &digest(&from, status, auto, ts, exp), &sig) {
        return Err("bad signature");
    }
    Ok(Presence { from, status: status.to_string(), auto, ts, exp })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cards_check_out_and_cannot_be_altered() {
        let me = sc::SignId::from_seed(&[7u8; 32]);
        let card = sign_card(&me, "busy", false, 1_000, 3_600).expect("signed");
        let ok = check_card(&card).expect("valid");
        assert_eq!((ok.from, ok.status.as_str(), ok.auto, ok.ts, ok.exp), (me.public(), "busy", false, 1_000, 4_600));
        assert!(card.to_string().len() < MAX_CARD);

        // every field is covered by the signature
        for (k, v) in [("s", json!("available")), ("auto", json!(true)), ("ts", json!(1_001)), ("exp", json!(4_601))] {
            let mut bad = card.clone();
            bad[k] = v;
            assert_eq!(check_card(&bad), Err("bad signature"), "{k}");
        }
        // someone else can't sign a status under my name
        let other = sc::SignId::from_seed(&[8u8; 32]);
        let mut forged = sign_card(&other, "offline", false, 1_000, 60).unwrap();
        forged["from"] = json!(hex_encode(&me.public()));
        assert_eq!(check_card(&forged), Err("bad signature"));
    }

    #[test]
    fn statuses_and_expiry_are_bounded() {
        let me = sc::SignId::from_seed(&[7u8; 32]);
        assert!(sign_card(&me, "", false, 1, 60).is_err());
        assert!(sign_card(&me, "Busy", false, 1, 60).is_err());
        assert!(sign_card(&me, "averyverylongword", false, 1, 60).is_err());
        // a newer app's new word is a fine card
        assert!(check_card(&sign_card(&me, "focusing", true, 1, 60).unwrap()).is_ok());
        // keep is clamped to a week
        let long = check_card(&sign_card(&me, "ooo", false, 10, u64::MAX / 2).unwrap()).unwrap();
        assert_eq!(long.exp, 10 + MAX_KEEP_S);
        // tags differ per person and are stable
        assert_eq!(tag_for(&me.public()), tag_for(&me.public()));
        assert_ne!(tag_for(&me.public()), tag_for(&sc::SignId::from_seed(&[8u8; 32]).public()));
    }
}

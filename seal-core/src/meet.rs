//! Meetings ("Start a meeting": everyone talks and shows video, like a Teams call).
//!
//! The media goes through a real-time meeting server (an SFU: it forwards each person's audio and
//! video to the others, it never mixes or opens them). Three things stay ours:
//!
//! - **Who may join.** A meeting's room id is random and travels only inside sealed invites. To get
//!   a room token from the meeting service a person shows a *pass*: the room id signed with their
//!   identity key. The service checks the signature, so the name the others see is bound to a
//!   real Denvion identity, not typed in.
//! - **Who runs it.** The room id is `H(host identity || nonce)`. Only the host knows the nonce, so
//!   only the host's pass proves they made the room (the service then lets them mute or remove
//!   people and end the meeting for everyone). Nothing is stored server-side for this.
//! - **What is said.** Every frame is encrypted on the phone with the meeting key, which is also
//!   only in the sealed invites. The server forwards frames it cannot open.
//!
//! ```text
//! room = H("DSCP-2/meet-room", host || nonce)
//! pass = {"mp":1, "room", "from" (identity), "name", "nonce" (host only, else ""), "ts", "sig"}
//! sig  = Sign(identity, H("DSCP-2/meet-pass", room || from || ts || len|nonce || len|name))
//! ```

use serde_json::{json, Value};

use seal_crypto as sc;

/// A display name longer than this is cut (it is shown on a tile, nothing more).
pub const MAX_NAME: usize = 64;
/// A pass as JSON: what the meeting service accepts.
pub const MAX_PASS: usize = 1024;

/// A checked pass.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MeetPass {
    pub room: [u8; 32],
    pub from: [u8; 32],
    pub name: String,
    pub ts: u64,
    /// The pass proves its signer made this room.
    pub host: bool,
}

/// The room id a host makes from their identity and a fresh random nonce.
pub fn room_id(host: &[u8; 32], nonce: &[u8; 32]) -> [u8; 32] {
    let mut m = Vec::with_capacity(64);
    m.extend_from_slice(host);
    m.extend_from_slice(nonce);
    sc::hash("DSCP-2/meet-room", &m)
}

fn digest(room: &[u8; 32], from: &[u8; 32], ts: u64, nonce: &[u8], name: &[u8]) -> [u8; 32] {
    let mut m = Vec::with_capacity(64 + 8 + 8 + nonce.len() + name.len());
    m.extend_from_slice(room);
    m.extend_from_slice(from);
    m.extend_from_slice(&ts.to_le_bytes());
    for part in [nonce, name] {
        m.extend_from_slice(&(part.len() as u32).to_le_bytes());
        m.extend_from_slice(part);
    }
    sc::hash("DSCP-2/meet-pass", &m)
}

/// The name as shown: trimmed, at most MAX_NAME bytes, cut on a character boundary.
pub fn clean_name(name: &str) -> String {
    let name = name.trim();
    let mut end = name.len().min(MAX_NAME);
    while !name.is_char_boundary(end) {
        end -= 1;
    }
    name[..end].to_string()
}

/// Sign a pass for `room`. The host passes the room's `nonce`; everyone else passes `None`.
pub fn sign_pass(identity: &sc::SignId, room: &[u8; 32], name: &str, nonce: Option<&[u8; 32]>, ts: u64) -> Value {
    let from = identity.public();
    let name = clean_name(name);
    let nonce_bytes: &[u8] = nonce.map(|n| &n[..]).unwrap_or(&[]);
    let sig = identity.sign(&digest(room, &from, ts, nonce_bytes, name.as_bytes()));
    json!({
        "mp": 1,
        "room": hex_encode(room),
        "from": hex_encode(&from),
        "name": name,
        "nonce": hex_encode(nonce_bytes),
        "ts": ts,
        "sig": hex_encode(&sig),
    })
}

/// Check a pass: well formed, signed by its `from`, and if it carries a nonce, that nonce makes
/// this room with this signer (a pass that claims the room but can't prove it is refused, not
/// quietly downgraded). Freshness (`ts`) is the caller's call.
pub fn check_pass(pass: &Value) -> Result<MeetPass, &'static str> {
    let s = |k: &str| pass.get(k).and_then(Value::as_str).unwrap_or_default();
    if pass.get("mp").and_then(Value::as_u64) != Some(1) {
        return Err("not a meeting pass");
    }
    let (Some(room), Some(from)) = (hex32(s("room")), hex32(s("from"))) else {
        return Err("bad id");
    };
    let Some(ts) = pass.get("ts").and_then(Value::as_u64) else { return Err("incomplete pass") };
    let name = s("name");
    if name.len() > MAX_NAME || name != clean_name(name) {
        return Err("bad name");
    }
    let nonce = match s("nonce") {
        "" => None,
        n => Some(hex32(n).ok_or("bad nonce")?),
    };
    let sig: [u8; sc::SIG_LEN] = hex_decode(s("sig")).and_then(|v| v.try_into().ok()).ok_or("bad signature")?;
    let nonce_bytes: &[u8] = nonce.as_ref().map(|n| &n[..]).unwrap_or(&[]);
    if !sc::verify_sig(&from, &digest(&room, &from, ts, nonce_bytes, name.as_bytes()), &sig) {
        return Err("bad signature");
    }
    let host = match nonce {
        Some(n) if room_id(&from, &n) == room => true,
        Some(_) => return Err("the nonce does not make this room"),
        None => false,
    };
    Ok(MeetPass { room, from, name: name.to_string(), ts, host })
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

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn host_and_guest_passes_check_out() {
        let host = sc::SignId::from_seed(&[7u8; 32]);
        let guest = sc::SignId::from_seed(&[8u8; 32]);
        let nonce = [9u8; 32];
        let room = room_id(&host.public(), &nonce);

        let hp = check_pass(&sign_pass(&host, &room, "Maya", Some(&nonce), 1_000)).expect("host pass");
        assert_eq!((hp.room, hp.from, hp.name.as_str(), hp.host), (room, host.public(), "Maya", true));

        let gp = check_pass(&sign_pass(&guest, &room, "  Ethan  ", None, 1_000)).expect("guest pass");
        assert_eq!((gp.from, gp.name.as_str(), gp.host), (guest.public(), "Ethan", false));
        assert!(sign_pass(&guest, &room, "x", None, 1).to_string().len() < MAX_PASS);
    }

    #[test]
    fn every_field_is_signed() {
        let me = sc::SignId::from_seed(&[7u8; 32]);
        let pass = sign_pass(&me, &[1u8; 32], "Maya", None, 1_000);
        for (k, v) in [
            ("room", json!(hex_encode(&[2u8; 32]))),
            ("name", json!("Mayb")),
            ("ts", json!(1_001)),
        ] {
            let mut bad = pass.clone();
            bad[k] = v;
            assert_eq!(check_pass(&bad), Err("bad signature"), "{k}");
        }
        // someone else can't sign under my identity
        let other = sc::SignId::from_seed(&[8u8; 32]);
        let mut forged = sign_pass(&other, &[1u8; 32], "Maya", None, 1_000);
        forged["from"] = json!(hex_encode(&me.public()));
        assert_eq!(check_pass(&forged), Err("bad signature"));
    }

    #[test]
    fn only_the_host_can_claim_the_room() {
        let host = sc::SignId::from_seed(&[7u8; 32]);
        let guest = sc::SignId::from_seed(&[8u8; 32]);
        let nonce = [9u8; 32];
        let room = room_id(&host.public(), &nonce);
        // a guest who somehow learned the nonce still doesn't make the room with their identity
        assert_eq!(check_pass(&sign_pass(&guest, &room, "Ethan", Some(&nonce), 1)), Err("the nonce does not make this room"));
        // the host's nonce for another room
        let other_room = room_id(&host.public(), &[10u8; 32]);
        assert!(check_pass(&sign_pass(&host, &other_room, "Maya", Some(&nonce), 1)).is_err());
        // adding a nonce to a signed guest pass breaks the signature
        let mut upgraded = sign_pass(&guest, &room, "Ethan", None, 1);
        upgraded["nonce"] = json!(hex_encode(&nonce));
        assert!(check_pass(&upgraded).is_err());
    }

    #[test]
    fn names_are_cut_on_a_character_boundary() {
        let long = "é".repeat(40); // 80 bytes
        let cut = clean_name(&long);
        assert!(cut.len() <= MAX_NAME && cut.chars().all(|c| c == 'é'));
        let me = sc::SignId::from_seed(&[7u8; 32]);
        assert!(check_pass(&sign_pass(&me, &[1u8; 32], &long, None, 1)).is_ok());
        let mut raw = sign_pass(&me, &[1u8; 32], "ok", None, 1);
        raw["name"] = json!(long);
        assert_eq!(check_pass(&raw), Err("bad name"));
    }
}

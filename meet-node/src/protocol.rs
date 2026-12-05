//! The data-channel messages between a phone and its meeting node (JSON, field "t").
//!
//! Phone -> node:
//!   {"t":"state","mic":bool,"cam":bool,"hand":bool}   my mic / camera / raised hand
//!   {"t":"react","e":"👍"}                              a reaction (everyone sees it on my tile)
//!   {"t":"chat","c":"<ciphertext>"}                     meeting chat, encrypted with the meeting key
//!   {"t":"remove","id":"<identity hex>"}                host: out of this meeting, can't come back
//!   {"t":"mute_all"} / {"t":"end"}                      host: ask everyone to mute / end for all
//!   SDP {"type":"offer"|"answer","sdp"}                 renegotiation
//!
//! Node -> phone:
//!   {"t":"roster","me","people":[{"id","name","host","mic","cam","hand"}]}
//!   {"t":"speaker","id"}  {"t":"react","from","e"}  {"t":"chat","from","c"}
//!   {"t":"please_mute","by"}  {"t":"removed","by"}  {"t":"ended","by"}
//!   SDP offers when someone's tracks come or go (each track's stream id = its owner's identity)

use serde_json::{json, Value};

/// Longest reaction (one emoji, perhaps with modifiers).
pub const MAX_REACTION: usize = 32;
/// Longest chat ciphertext (a few thousand characters of text, base64 + overhead).
pub const MAX_CHAT: usize = 12_000;

#[derive(Debug, Clone, PartialEq)]
pub enum Control {
    /// From the phone: its new state (the node keeps it and sends everyone the roster).
    StateOf { mic: bool, cam: bool, hand: bool },
    /// Inside the node: someone's state changed, send the roster.
    State,
    /// To everyone else in the room, with "from" added.
    Relay(Value),
    Remove(String),
    MuteAll,
    End,
}

impl Control {
    pub fn parse(v: &Value) -> Option<Control> {
        let s = |k: &str| v.get(k).and_then(Value::as_str);
        let b = |k: &str, d: bool| v.get(k).and_then(Value::as_bool).unwrap_or(d);
        match s("t")? {
            "state" => Some(Control::StateOf { mic: b("mic", true), cam: b("cam", true), hand: b("hand", false) }),
            "react" => {
                let e = s("e")?;
                (!e.is_empty() && e.len() <= MAX_REACTION).then(|| Control::Relay(json!({"t": "react", "e": e})))
            }
            "chat" => {
                let c = s("c")?;
                (!c.is_empty() && c.len() <= MAX_CHAT).then(|| Control::Relay(json!({"t": "chat", "c": c})))
            }
            "remove" => {
                let id = s("id")?;
                (id.len() == 64 && id.bytes().all(|x| x.is_ascii_hexdigit())).then(|| Control::Remove(id.to_ascii_lowercase()))
            }
            "mute_all" => Some(Control::MuteAll),
            "end" => Some(Control::End),
            _ => None,
        }
    }
}

/// The roster as one person gets it: everyone in the meeting, and which entry is them.
pub fn roster_json(me: &str, people: &[Value]) -> Value {
    json!({"t": "roster", "me": me, "people": people})
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn controls_parse_and_unknown_or_oversized_ones_are_dropped() {
        assert_eq!(
            Control::parse(&json!({"t": "state", "mic": false, "cam": true, "hand": true})),
            Some(Control::StateOf { mic: false, cam: true, hand: true })
        );
        // missing fields: mic and camera on, hand down
        assert_eq!(Control::parse(&json!({"t": "state"})), Some(Control::StateOf { mic: true, cam: true, hand: false }));
        assert_eq!(Control::parse(&json!({"t": "react", "e": "👍"})), Some(Control::Relay(json!({"t": "react", "e": "👍"}))));
        assert_eq!(Control::parse(&json!({"t": "react", "e": "x".repeat(MAX_REACTION + 1)})), None);
        assert_eq!(Control::parse(&json!({"t": "chat", "c": ""})), None);
        assert_eq!(Control::parse(&json!({"t": "chat", "c": "a".repeat(MAX_CHAT + 1)})), None);
        assert!(matches!(Control::parse(&json!({"t": "chat", "c": "abc"})), Some(Control::Relay(_))));
        assert_eq!(Control::parse(&json!({"t": "end"})), Some(Control::End));
        assert_eq!(Control::parse(&json!({"t": "mute_all"})), Some(Control::MuteAll));
        assert_eq!(Control::parse(&json!({"t": "nope"})), None);
        assert_eq!(Control::parse(&json!({"type": "offer"})), None);
    }

    #[test]
    fn remove_takes_a_full_identity_only() {
        let id = "AB".repeat(32);
        assert_eq!(Control::parse(&json!({"t": "remove", "id": id})), Some(Control::Remove("ab".repeat(32))));
        assert_eq!(Control::parse(&json!({"t": "remove", "id": "abcd"})), None);
        assert_eq!(Control::parse(&json!({"t": "remove", "id": "zz".repeat(32)})), None);
    }

    #[test]
    fn a_relayed_message_never_carries_the_senders_own_from() {
        // the node sets "from" itself (from the verified pass); a phone can't claim another's
        let Some(Control::Relay(v)) = Control::parse(&json!({"t": "react", "e": "🎉", "from": "someone-else"})) else {
            panic!("react parses")
        };
        assert!(v.get("from").is_none());
    }

    #[test]
    fn roster_names_me() {
        let r = roster_json("aa", &[json!({"id": "aa"}), json!({"id": "bb"})]);
        assert_eq!(r["t"], "roster");
        assert_eq!(r["me"], "aa");
        assert_eq!(r["people"].as_array().unwrap().len(), 2);
    }
}

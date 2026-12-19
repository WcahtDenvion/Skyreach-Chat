//! HTTP payload-prefetch delivery relay (DSCP-2 fast path).
//!
//! An untrusted store-and-forward for [`EncryptedEnvelope`]s. It carries only
//! ciphertext — never keys or plaintext — so the recipient can PREFETCH the locked
//! ciphertext ahead of the release gate. When the gate opens (pre-confirmation quorum
//! or L1 finality), unlocking is a purely local operation with no network round-trip.
//!
//! Wire contract:
//!   POST /mailbox                     body = EncryptedEnvelope JSON  → 200
//!   GET  /mailbox/<hex mailbox_tag>   → JSON array of EncryptedEnvelope
//!   POST /inbox/<hex tag>             body = {seal_id, ...} JSON (gossiped to peers)
//!   GET  /inbox/<hex tag>             → JSON array of everything posted there
//!   GET  /inbox-since/<hex tag>/<n>   → {next, total, items: [item n onward], typing: [notes]}
//!   POST /typing/<hex tag>            a signed "is typing" note, kept in memory for 15 s only
//!   PUT  /blob/<hash>                 one encrypted media piece (copied to peers)
//!   GET  /blob/<hash>                 the piece (fetched from a peer if not here yet)
//!   POST /pending/<seal_id>           {token, add, done, cancel}: pieces of a send in progress
//!   GET  /pending/<seal_id>           → {hashes, done, cancelled}: what the recipient prefetches
//!   POST /lives                       a signed public-live card (seal_core::public_live), kept 40 s
//!   GET  /lives                       → {lives: [cards]}: the public lives anyone can watch now
//!   POST /push/challenge, /push/register   wake a phone whose app is closed (push.rs)
//!   POST /presence                    a person's signed status card (seal_core::presence)
//!   POST /presence/get                {tags: [...]} → {cards: [...]}: the status cards kept for them

use std::collections::{BTreeMap, HashMap, HashSet};
use std::io::{Read, Write as _};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use anyhow::{anyhow, Result};
use seal_core::EncryptedEnvelope;
use serde_json::Value;

type Store = Arc<Mutex<HashMap<[u8; 32], Vec<EncryptedEnvelope>>>>;

/// Everything the relay's worker threads share.
struct Relay {
    store: Store,
    /// generic bundle inbox: hex mailbox tag -> [bundle JSON string], for full delivery.
    inbox: Arc<Mutex<HashMap<String, Vec<String>>>>,
    /// per-tag set of seen seal-ids, so replay/gossip/replicated writes never duplicate.
    seen: Arc<Mutex<HashMap<String, HashSet<String>>>>,
    peers: Vec<String>,
    log_path: String,
    /// One writer at a time on the inbox log, now that several threads serve requests.
    log_lock: Mutex<()>,
    total: Mutex<u64>,
    buckets: Mutex<BTreeMap<i64, u64>>,
    blob_dir: String,
    gossip_http: Option<reqwest::blocking::Client>,
    /// For server-to-server blob copies: a 1 MiB piece between continents needs more than 4 s.
    peer_http: Option<reqwest::blocking::Client>,
    /// New blobs waiting to be copied to the peer relays.
    replicate: Mutex<std::sync::mpsc::Sender<String>>,
    /// Send-before-Send: seal id -> the pieces of a send that is still being made.
    pending: Mutex<HashMap<String, PendingList>>,
    /// "Is typing" notes, mailbox tag -> (arrived, note). Memory only: never logged, never
    /// copied to peers (the sender posts to every relay), gone after [`TYPING_KEEP`].
    typing: Mutex<HashMap<String, Vec<(Instant, String)>>>,
    /// Public lives ("anyone on Denvion"): stream hex -> its newest signed card. Memory only,
    /// like typing notes: the streamer posts to every relay and repeats it every few seconds.
    lives: Mutex<HashMap<String, LiveCard>>,
    /// Wake-ups for phones whose app is closed (push.rs).
    push: Arc<crate::push::Push>,
    /// Status cards ("presence"): tag hex -> that person's newest card. Kept until the card's own
    /// expiry (at most a week), saved to `presence_path` each minute so a restart keeps a status
    /// someone picked (Busy, Out of office) while their phone is off.
    presence: Mutex<HashMap<String, PresenceCard>>,
    presence_dirty: std::sync::atomic::AtomicBool,
    presence_path: String,
}

/// A person's status card, as this relay keeps it.
struct PresenceCard {
    ts: u64,
    exp: u64,
    json: String,
}

/// Status cards kept in all: at most ~50 MB, whatever is posted.
const MAX_PRESENCE_CARDS: usize = 100_000;
/// How many cards one /presence/get may ask for (a phone's contacts and group members).
const MAX_PRESENCE_ASKED: usize = 300;
/// A card's signing time may differ from the relay's by this much (phones keep network time).
const PRESENCE_SKEW_S: u64 = 120;

/// A public live's card, as this relay keeps it.
struct LiveCard {
    at: Instant,
    from: [u8; 32],
    ts: u64,
    json: String,
}

/// A card not repeated for this long is gone (the streamer repeats it every 10 s; an ended card
/// stays this long too, so viewers see it end).
const LIVE_CARD_KEEP: Duration = Duration::from_secs(40);
/// Cards kept in all, and how many one answer lists.
const MAX_LIVE_CARDS: usize = 5_000;
const MAX_LIVES_LISTED: usize = 300;
/// A card's own time may differ from the relay's by this much (phones keep network time).
const LIVE_CARD_SKEW_S: u64 = 120;

/// How long a typing note is handed out. The sender repeats it every few seconds while typing.
const TYPING_KEEP: Duration = Duration::from_secs(15);
/// A typing note is a small signed JSON object; anything bigger is not one.
const MAX_TYPING_NOTE: usize = 1024;
/// Notes kept per mailbox, and in total: a flood can cost at most a few tens of MB.
const MAX_TYPING_PER_TAG: usize = 8;
const MAX_TYPING_TAGS: usize = 50_000;

/// The pieces a sender has uploaded so far for a send that is still being recorded or shrunk.
/// The recipient's phone follows this list to download the locked pieces before Send.
struct PendingList {
    /// Only whoever created the list (and holds the token) may add to it or cancel it.
    token_hash: [u8; 32],
    hashes: Vec<String>,
    known: HashSet<String>,
    done: bool,
    cancelled: bool,
    /// Blobs stored at or after this moment can be deleted with the list (cancel or abandon).
    /// Anything older was uploaded before the list existed, so it cannot be this send's.
    created: SystemTime,
    updated: Instant,
}

/// A list nobody has touched for this long is dropped; if it never finished, its pieces too.
const PENDING_IDLE: Duration = Duration::from_secs(60 * 60);
/// 512 MiB of 1 MiB pieces, plus room for pieces redone when the file's header was patched.
const MAX_PENDING_PIECES: usize = 1100;
/// Largest JSON body accepted on the inbox/mailbox/pending routes.
const MAX_JSON_BODY: u64 = 2 * 1024 * 1024;

/// Run the relay server (blocking) on `addr`, e.g. `"127.0.0.1:9977"`.
///
/// Durability + replication for the `/inbox` bundle store (the mobile delivery path):
///   * every accepted item is appended to a disk log and reloaded on startup, so a relay
///     restart/crash does not lose queued messages;
///   * a client write is GOSSIPED to peer relays (`WCAHT_RELAY_PEERS`, comma-separated base
///     URLs) with an `X-Gossip: 1` header, so a message that reached ANY one relay propagates
///     to the others — it survives even if the relay it first landed on later dies.
///
/// Media blobs: a phone uploads each encrypted piece to ONE relay; the relay copies it to its
/// peers in the background, and a relay asked for a piece it does not have fetches it from a
/// peer first. Pieces are deleted after `WCAHT_RELAY_BLOB_DAYS` (default 30) days.
///
/// Requests are served by `WCAHT_RELAY_WORKERS` threads (default 16): a phone slowly
/// downloading a video must never hold up everyone else's messages.
///
/// Env: `WCAHT_RELAY_PEERS` (peer base URLs), `WCAHT_RELAY_DATA` (data dir, default `relay-data`).
pub fn serve_relay(addr: &str) -> Result<()> {
    let server = Arc::new(tiny_http::Server::http(addr).map_err(|e| anyhow!("relay bind {addr}: {e}"))?);
    let peers: Vec<String> = std::env::var("WCAHT_RELAY_PEERS")
        .unwrap_or_default()
        .split(',')
        .map(|s| s.trim().trim_end_matches('/').to_string())
        .filter(|s| !s.is_empty())
        .collect();
    let data_dir = std::env::var("WCAHT_RELAY_DATA").unwrap_or_else(|_| "relay-data".to_string());
    std::fs::create_dir_all(&data_dir).ok();
    let log_path = format!("{data_dir}/inbox.log");
    let inbox: Arc<Mutex<HashMap<String, Vec<String>>>> = Arc::new(Mutex::new(HashMap::new()));
    let seen: Arc<Mutex<HashMap<String, HashSet<String>>>> = Arc::new(Mutex::new(HashMap::new()));
    let loaded = load_inbox(&log_path, &inbox, &seen) as u64;
    if !peers.is_empty() {
        println!("relay: {} peer(s) for gossip: {}", peers.len(), peers.join(", "));
    }
    println!("relay: persisting to {log_path}");
    let blob_dir = format!("{data_dir}/blobs");
    std::fs::create_dir_all(&blob_dir).ok();
    println!("relay: media blobs in {blob_dir}");
    let blob_days: u64 = std::env::var("WCAHT_RELAY_BLOB_DAYS")
        .ok()
        .and_then(|v| v.parse().ok())
        .filter(|d| *d > 0)
        .unwrap_or(30);
    let workers: usize = std::env::var("WCAHT_RELAY_WORKERS")
        .ok()
        .and_then(|v| v.parse().ok())
        .filter(|n| (1..=128).contains(n))
        .unwrap_or(16);
    println!("relay: {workers} worker threads; media kept {blob_days} days");

    let (replicate_tx, replicate_rx) = std::sync::mpsc::channel::<String>();
    let push = crate::push::Push::start(&data_dir, &peers);
    let relay = Arc::new(Relay {
        store: Arc::new(Mutex::new(HashMap::new())),
        inbox,
        seen,
        peers,
        log_path,
        log_lock: Mutex::new(()),
        total: Mutex::new(loaded),
        buckets: Mutex::new(BTreeMap::new()),
        blob_dir,
        gossip_http: reqwest::blocking::Client::builder().timeout(Duration::from_secs(4)).build().ok(),
        peer_http: reqwest::blocking::Client::builder()
            .connect_timeout(Duration::from_secs(5))
            .timeout(Duration::from_secs(60))
            .build()
            .ok(),
        replicate: Mutex::new(replicate_tx),
        pending: Mutex::new(HashMap::new()),
        typing: Mutex::new(HashMap::new()),
        lives: Mutex::new(HashMap::new()),
        push,
        presence: Mutex::new(load_presence(&format!("{data_dir}/presence.json"))),
        presence_dirty: std::sync::atomic::AtomicBool::new(false),
        presence_path: format!("{data_dir}/presence.json"),
    });
    println!(
        "relay: {} status card(s) kept from before",
        relay.presence.lock().unwrap_or_else(|p| p.into_inner()).len()
    );

    // Copy new blobs to the peers, two at a time, off the request path.
    let replicate_rx = Arc::new(Mutex::new(replicate_rx));
    for _ in 0..2 {
        let (relay, rx) = (relay.clone(), replicate_rx.clone());
        std::thread::spawn(move || loop {
            let next = rx.lock().unwrap_or_else(|p| p.into_inner()).recv();
            let Ok(name) = next else { return };
            replicate_blob(&relay, &name);
        });
    }
    // Housekeeping: idle pending lists every minute, old blobs every hour.
    {
        let relay = relay.clone();
        std::thread::spawn(move || {
            let mut minute = 0u64;
            loop {
                expire_pending(&relay);
                relay
                    .typing
                    .lock()
                    .unwrap_or_else(|p| p.into_inner())
                    .retain(|_, v| v.iter().any(|(at, _)| at.elapsed() < TYPING_KEEP));
                save_presence(&relay);
                if minute % 60 == 0 {
                    sweep_old_blobs(&relay.blob_dir, Duration::from_secs(blob_days * 86_400));
                }
                minute += 1;
                std::thread::sleep(Duration::from_secs(60));
            }
        });
    }

    let mut handles = Vec::with_capacity(workers);
    for _ in 0..workers {
        let (server, relay) = (server.clone(), relay.clone());
        handles.push(std::thread::spawn(move || {
            for req in server.incoming_requests() {
                handle_request(&relay, req);
            }
        }));
    }
    for h in handles {
        let _ = h.join();
    }
    Ok(())
}

fn handle_request(relay: &Relay, mut req: tiny_http::Request) {
    // an X-Gossip header marks a replicated write from a peer relay → store but do NOT re-gossip.
    let from_gossip = req
        .headers()
        .iter()
        .any(|h| h.field.as_str().as_str().eq_ignore_ascii_case("X-Gossip"));
    let method = req.method().clone();
    let url = req.url().to_string();

    // ── media blob store ──────────────────────────────────────────────────
    // Handled before the JSON routes because chunks are raw binary in and out.
    // The relay stores opaque ciphertext: it holds no key and cannot open any of it.
    // It CAN verify the content address, which is what stops it substituting a blob.
    if let Some(rest) = url.strip_prefix("/blob/") {
        let name = rest.trim_end_matches('/').to_string();
        // The name becomes a filename, so it must be exactly a 64-char lowercase hex
        // hash and nothing else. This is the path-traversal gate.
        if !is_hash_name(&name) {
            respond_json(req, 400, &json_err("blob name must be a 64-char lowercase hex hash"));
            return;
        }
        let path = format!("{}/{name}", relay.blob_dir);
        match method {
            tiny_http::Method::Put | tiny_http::Method::Post => {
                let mut bytes = Vec::new();
                // cap the read itself — never trust a Content-Length we were handed
                let mut limited = Read::take(req.as_reader(), MAX_BLOB_BYTES + 1);
                if limited.read_to_end(&mut bytes).is_err() {
                    respond_json(req, 400, &json_err("unreadable body"));
                    return;
                }
                if bytes.len() as u64 > MAX_BLOB_BYTES {
                    respond_json(req, 413, &json_err("blob too large"));
                    return;
                }
                // content-addressing check: the bytes must hash to the name they claim.
                if hex::encode(seal_crypto::hash("DSCP-1/media-chunk", &bytes)) != name {
                    respond_json(req, 400, &json_err("blob does not match its content hash"));
                    return;
                }
                // already stored → idempotent, so a retried upload costs nothing.
                if std::path::Path::new(&path).exists() {
                    respond_json(req, 200, r#"{"status":"exists"}"#);
                    return;
                }
                match store_blob(&path, &bytes) {
                    Ok(()) => {
                        respond_json(req, 200, r#"{"status":"stored"}"#);
                        // A phone's upload is copied to the peers here, server to server, so
                        // the phone sends each piece only once.
                        if !from_gossip && !relay.peers.is_empty() {
                            let _ = relay.replicate.lock().unwrap_or_else(|p| p.into_inner()).send(name);
                        }
                    }
                    Err(e) => respond_json(req, 500, &json_err(&format!("store: {e}"))),
                }
                return;
            }
            tiny_http::Method::Get => {
                // Not here yet (still being copied, or uploaded to the other relay): fetch it
                // from a peer first. A peer asking us is never forwarded on, so no loops.
                if !std::path::Path::new(&path).exists() && !from_gossip {
                    pull_from_peers(relay, &name, &path);
                }
                match std::fs::File::open(&path) {
                    Ok(f) => {
                        let hdr = tiny_http::Header::from_bytes(&b"Content-Type"[..], &b"application/octet-stream"[..])
                            .expect("static header");
                        let len = f.metadata().ok().map(|m| m.len() as usize);
                        let _ = req.respond(tiny_http::Response::new(tiny_http::StatusCode(200), vec![hdr], f, len, None));
                    }
                    Err(_) => respond_json(req, 404, &json_err("no such blob")),
                }
                return;
            }
            tiny_http::Method::Head => {
                let code = if std::path::Path::new(&path).exists() { 200 } else { 404 };
                respond_json(req, code, "{}");
                return;
            }
            _ => {
                respond_json(req, 405, &json_err("method not allowed"));
                return;
            }
        }
    }

    let (code, body): (u16, String) = match (method, url.as_str()) {
        (tiny_http::Method::Post, "/mailbox") => match read_json_body(&mut req) {
            Err(e) => (400, json_err(&e)),
            Ok(buf) => match serde_json::from_str::<EncryptedEnvelope>(&buf) {
                Ok(env) => {
                    relay.store.lock().unwrap().entry(env.recipient_mailbox_tag).or_default().push(env);
                    (200, r#"{"status":"stored"}"#.to_string())
                }
                Err(e) => (400, json_err(&format!("bad envelope: {e}"))),
            },
        },
        (tiny_http::Method::Get, path) if path.starts_with("/mailbox/") => {
            let hex_tag = &path["/mailbox/".len()..];
            match decode_tag(hex_tag) {
                Ok(tag) => {
                    let items = relay.store.lock().unwrap().get(&tag).cloned().unwrap_or_default();
                    match serde_json::to_string(&items) {
                        Ok(j) => (200, j),
                        Err(e) => (500, json_err(&format!("encode: {e}"))),
                    }
                }
                Err(e) => (400, json_err(&e.to_string())),
            }
        }
        // full-delivery bundle inbox (opaque JSON, keyed by hex mailbox tag)
        (tiny_http::Method::Post, path) if path.starts_with("/inbox/") => {
            let tag = path["/inbox/".len()..].to_string();
            match read_json_body(&mut req) {
                Err(e) => (400, json_err(&e)),
                Ok(buf) => {
                    let sid = seal_id_of(&buf);
                    let newly = {
                        let mut sn = relay.seen.lock().unwrap();
                        if sn.entry(tag.clone()).or_default().insert(sid) {
                            relay.inbox.lock().unwrap().entry(tag.clone()).or_default().push(buf.clone());
                            true
                        } else {
                            false
                        }
                    };
                    if newly {
                        {
                            let _one_writer = relay.log_lock.lock().unwrap_or_else(|p| p.into_inner());
                            persist(&relay.log_path, &tag, &buf); // survive a restart
                        }
                        *relay.total.lock().unwrap() += 1;
                        let minute = (now_unix() / 60) * 60;
                        *relay.buckets.lock().unwrap().entry(minute).or_default() += 1;
                        // its phone's app may be closed: wake it (push.rs). Gossiped items too:
                        // the sender may have reached only another relay.
                        relay.push.on_item(&tag, &buf);
                        if !from_gossip {
                            if let Some(c) = &relay.gossip_http {
                                gossip(c.clone(), relay.peers.clone(), tag.clone(), buf.clone()); // spread to peers
                            }
                        }
                    }
                    (200, r#"{"status":"delivered"}"#.to_string())
                }
            }
        }
        (tiny_http::Method::Get, path) if path.starts_with("/inbox/") => {
            let tag = &path["/inbox/".len()..];
            let items = relay.inbox.lock().unwrap().get(tag).cloned().unwrap_or_default();
            (200, format!("[{}]", items.join(",")))
        }
        // Only what is new since item <n> (a phone remembers how far it has read on each relay),
        // plus anyone typing to this mailbox right now. A poll no longer downloads the whole
        // mailbox history every time, so it can run often while a message is on its way.
        (tiny_http::Method::Get, path) if path.starts_with("/inbox-since/") => {
            let rest = &path["/inbox-since/".len()..];
            match rest.split_once('/').and_then(|(t, n)| n.parse::<usize>().ok().map(|n| (t, n))) {
                None => (400, json_err("use /inbox-since/<tag>/<n>")),
                Some((tag, from)) => {
                    let (total, items) = {
                        let ib = relay.inbox.lock().unwrap();
                        let all = ib.get(tag).map(|v| v.as_slice()).unwrap_or(&[]);
                        (all.len(), all.get(from.min(all.len())..).unwrap_or(&[]).join(","))
                    };
                    let typing = relay
                        .typing
                        .lock()
                        .unwrap_or_else(|p| p.into_inner())
                        .get(tag)
                        .map(|v| {
                            v.iter()
                                .filter(|(at, _)| at.elapsed() < TYPING_KEEP)
                                .map(|(_, n)| n.as_str())
                                .collect::<Vec<_>>()
                                .join(",")
                        })
                        .unwrap_or_default();
                    (200, format!(r#"{{"next":{total},"total":{total},"items":[{items}],"typing":[{typing}]}}"#))
                }
            }
        }
        (tiny_http::Method::Post, path) if path.starts_with("/typing/") => {
            let tag = path["/typing/".len()..].to_string();
            match read_json_body(&mut req) {
                Err(e) => (400, json_err(&e)),
                Ok(buf) if buf.len() > MAX_TYPING_NOTE || tag.len() != 64 => (400, json_err("not a typing note")),
                Ok(buf) => match serde_json::from_str::<Value>(&buf) {
                    Ok(v) if v.is_object() => {
                        let note = v.to_string(); // re-encoded: only well-formed JSON is ever handed out
                        let mut map = relay.typing.lock().unwrap_or_else(|p| p.into_inner());
                        if map.len() >= MAX_TYPING_TAGS && !map.contains_key(&tag) {
                            map.retain(|_, v| v.iter().any(|(at, _)| at.elapsed() < TYPING_KEEP));
                        }
                        if map.len() >= MAX_TYPING_TAGS && !map.contains_key(&tag) {
                            (503, json_err("busy"))
                        } else {
                            let list = map.entry(tag).or_default();
                            list.retain(|(at, n)| at.elapsed() < TYPING_KEEP && *n != note);
                            if list.len() >= MAX_TYPING_PER_TAG {
                                list.remove(0);
                            }
                            list.push((Instant::now(), note));
                            (200, r#"{"status":"ok"}"#.to_string())
                        }
                    }
                    _ => (400, json_err("not a typing note")),
                },
            }
        }
        // Send-before-Send: the sender records each uploaded piece; the recipient follows.
        (tiny_http::Method::Post, path) if path.starts_with("/pending/") => {
            let seal = path["/pending/".len()..].to_string();
            match read_json_body(&mut req) {
                Err(e) => (400, json_err(&e)),
                Ok(buf) => update_pending(relay, &seal, &buf),
            }
        }
        (tiny_http::Method::Get, path) if path.starts_with("/pending/") => {
            let seal = &path["/pending/".len()..];
            match relay.pending.lock().unwrap_or_else(|p| p.into_inner()).get(seal) {
                Some(l) => (
                    200,
                    serde_json::json!({ "hashes": l.hashes, "done": l.done, "cancelled": l.cancelled }).to_string(),
                ),
                None => (404, json_err("no such pending send")),
            }
        }
        // Public lives: anyone may post a card, but only for a live they sign, and only the
        // signer can replace or end it. The relay can watch these lives (the key is in the card):
        // that is what "public" means.
        (tiny_http::Method::Post, "/lives") => match read_json_body(&mut req) {
            Err(e) => (400, json_err(&e)),
            Ok(buf) if buf.len() > seal_core::public_live::MAX_CARD => (413, json_err("card too big")),
            Ok(buf) => post_live_card(relay, &buf),
        },
        // Wake-ups for phones whose app is closed (push.rs): prove the mailbox, then register.
        (tiny_http::Method::Post, "/push/challenge") => match read_json_body(&mut req) {
            Err(e) => (400, json_err(&e)),
            Ok(buf) => relay.push.challenge(&buf),
        },
        (tiny_http::Method::Post, "/push/register") => match read_json_body(&mut req) {
            Err(e) => (400, json_err(&e)),
            Ok(buf) => relay.push.register(&buf),
        },
        // Status cards: only the signer can post or replace theirs; anyone who knows a person's
        // identity key (so can make the tag) can read it.
        (tiny_http::Method::Post, "/presence") => match read_json_body(&mut req) {
            Err(e) => (400, json_err(&e)),
            Ok(buf) if buf.len() > seal_core::presence::MAX_CARD => (413, json_err("card too big")),
            Ok(buf) => post_presence(relay, &buf),
        },
        (tiny_http::Method::Post, "/presence/get") => match read_json_body(&mut req) {
            Err(e) => (400, json_err(&e)),
            Ok(buf) => get_presence(relay, &buf),
        },
        (tiny_http::Method::Get, "/lives") => {
            let mut map = relay.lives.lock().unwrap_or_else(|p| p.into_inner());
            map.retain(|_, c| c.at.elapsed() < LIVE_CARD_KEEP);
            let mut cards: Vec<&LiveCard> = map.values().collect();
            cards.sort_by(|a, b| b.ts.cmp(&a.ts));
            let list = cards.iter().take(MAX_LIVES_LISTED).map(|c| c.json.as_str()).collect::<Vec<_>>().join(",");
            (200, format!(r#"{{"lives":[{list}]}}"#))
        }
        // live metrics for the status dashboard (this node's view).
        (tiny_http::Method::Get, "/stats") => {
            let now_min = (now_unix() / 60) * 60;
            let per_minute: Vec<Value> = {
                let b = relay.buckets.lock().unwrap();
                (0..60)
                    .rev()
                    .map(|i| {
                        let t = now_min - i * 60;
                        serde_json::json!({ "t": t, "n": b.get(&t).copied().unwrap_or(0) })
                    })
                    .collect()
            };
            (
                200,
                serde_json::json!({
                    "node_total": *relay.total.lock().unwrap(),
                    "mailboxes": relay.inbox.lock().unwrap().len(),
                    "per_minute": per_minute,
                    "pending_sends": relay.pending.lock().unwrap_or_else(|p| p.into_inner()).len(),
                    "push_phones": relay.push.count(),
                })
                .to_string(),
            )
        }
        _ => (404, json_err("not found")),
    };

    let header = tiny_http::Header::from_bytes(&b"Content-Type"[..], &b"application/json"[..]).unwrap();
    let response = tiny_http::Response::from_string(body).with_status_code(code).with_header(header);
    let _ = req.respond(response);
}

/// Check and keep a public-live card. One live per person: a newer live replaces their older one.
fn post_live_card(relay: &Relay, body: &str) -> (u16, String) {
    let Ok(v) = serde_json::from_str::<Value>(body) else { return (400, json_err("not JSON")) };
    let card = match seal_core::public_live::check_card(&v) {
        Ok(c) => c,
        Err(why) => return (400, json_err(why)),
    };
    if card.ts.abs_diff(now_unix().max(0) as u64) > LIVE_CARD_SKEW_S {
        return (400, json_err("card time is off"));
    }
    let stream = hex::encode(card.stream);
    let mut map = relay.lives.lock().unwrap_or_else(|p| p.into_inner());
    map.retain(|_, c| c.at.elapsed() < LIVE_CARD_KEEP);
    if let Some(old) = map.get(&stream) {
        if old.from != card.from {
            return (403, json_err("another person's live"));
        }
        if card.ts < old.ts {
            return (409, json_err("older than the card here"));
        }
    } else if map.len() >= MAX_LIVE_CARDS {
        return (503, json_err("busy"));
    }
    map.retain(|s, c| c.from != card.from || *s == stream || c.ts > card.ts);
    map.insert(stream, LiveCard { at: Instant::now(), from: card.from, ts: card.ts, json: v.to_string() });
    (200, r#"{"status":"ok"}"#.to_string())
}

/// Check and keep a status card: the newest per person, until its own expiry.
fn post_presence(relay: &Relay, body: &str) -> (u16, String) {
    let Ok(v) = serde_json::from_str::<Value>(body) else { return (400, json_err("not JSON")) };
    let card = match seal_core::presence::check_card(&v) {
        Ok(c) => c,
        Err(why) => return (400, json_err(why)),
    };
    let now = now_unix().max(0) as u64;
    if card.ts.abs_diff(now) > PRESENCE_SKEW_S {
        return (400, json_err("card time is off"));
    }
    let tag = hex::encode(seal_core::presence::tag_for(&card.from));
    let mut map = relay.presence.lock().unwrap_or_else(|p| p.into_inner());
    if let Some(old) = map.get(&tag) {
        if card.ts < old.ts {
            return (409, json_err("older than the card here"));
        }
    } else if map.len() >= MAX_PRESENCE_CARDS {
        map.retain(|_, c| c.exp > now);
        if map.len() >= MAX_PRESENCE_CARDS {
            return (503, json_err("busy"));
        }
    }
    map.insert(tag, PresenceCard { ts: card.ts, exp: card.exp, json: v.to_string() });
    relay.presence_dirty.store(true, std::sync::atomic::Ordering::Relaxed);
    (200, r#"{"status":"ok"}"#.to_string())
}

/// The cards kept for the tags asked (unknown or expired ones are left out).
fn get_presence(relay: &Relay, body: &str) -> (u16, String) {
    let Ok(v) = serde_json::from_str::<Value>(body) else { return (400, json_err("not JSON")) };
    let Some(tags) = v.get("tags").and_then(Value::as_array) else { return (400, json_err("use {tags: [...]}")) };
    if tags.len() > MAX_PRESENCE_ASKED {
        return (400, json_err("too many tags"));
    }
    let now = now_unix().max(0) as u64;
    let map = relay.presence.lock().unwrap_or_else(|p| p.into_inner());
    let mut seen = HashSet::new();
    let cards: Vec<&str> = tags
        .iter()
        .filter_map(Value::as_str)
        .filter(|t| seen.insert(*t))
        .filter_map(|t| map.get(t))
        .filter(|c| c.exp > now)
        .map(|c| c.json.as_str())
        .collect();
    (200, format!(r#"{{"cards":[{}]}}"#, cards.join(",")))
}

/// Status cards saved before a restart: each checked again, expired ones dropped.
fn load_presence(path: &str) -> HashMap<String, PresenceCard> {
    let now = now_unix().max(0) as u64;
    let mut map = HashMap::new();
    let Ok(text) = std::fs::read_to_string(path) else { return map };
    let Ok(Value::Array(cards)) = serde_json::from_str::<Value>(&text) else { return map };
    for v in cards {
        let Ok(c) = seal_core::presence::check_card(&v) else { continue };
        if c.exp <= now {
            continue;
        }
        let tag = hex::encode(seal_core::presence::tag_for(&c.from));
        if map.get(&tag).map_or(true, |old: &PresenceCard| old.ts <= c.ts) {
            map.insert(tag, PresenceCard { ts: c.ts, exp: c.exp, json: v.to_string() });
        }
    }
    map
}

/// Save the status cards if any changed (the housekeeping thread, once a minute).
fn save_presence(relay: &Relay) {
    if !relay.presence_dirty.swap(false, std::sync::atomic::Ordering::Relaxed) {
        return;
    }
    let now = now_unix().max(0) as u64;
    let text = {
        let mut map = relay.presence.lock().unwrap_or_else(|p| p.into_inner());
        map.retain(|_, c| c.exp > now);
        format!("[{}]", map.values().map(|c| c.json.as_str()).collect::<Vec<_>>().join(","))
    };
    let tmp = format!("{}.tmp", relay.presence_path);
    if std::fs::write(&tmp, text).is_ok() {
        let _ = std::fs::rename(&tmp, &relay.presence_path);
    }
}

fn is_hash_name(name: &str) -> bool {
    name.len() == 64 && name.bytes().all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

/// Read a JSON request body, refusing anything over [`MAX_JSON_BODY`].
fn read_json_body(req: &mut tiny_http::Request) -> std::result::Result<String, String> {
    let mut buf = String::new();
    let mut limited = Read::take(req.as_reader(), MAX_JSON_BODY + 1);
    if limited.read_to_string(&mut buf).is_err() {
        return Err("unreadable body".into());
    }
    if buf.len() as u64 > MAX_JSON_BODY {
        return Err("body too large".into());
    }
    Ok(buf)
}

/// Write a blob under a temporary name, then rename it into place: with several worker
/// threads, a reader must never see a half-written piece.
fn store_blob(path: &str, bytes: &[u8]) -> std::io::Result<()> {
    let tmp = format!("{path}.tmp-{}", hex::encode(&seal_crypto::random_32()[..6]));
    std::fs::write(&tmp, bytes)?;
    std::fs::rename(&tmp, path).inspect_err(|_| {
        let _ = std::fs::remove_file(&tmp);
    })
}

/// Fetch a blob this relay lacks from a peer, check it against its name, and keep it.
fn pull_from_peers(relay: &Relay, name: &str, path: &str) -> bool {
    let Some(http) = &relay.peer_http else { return false };
    for p in &relay.peers {
        let Ok(resp) = http.get(format!("{p}/blob/{name}")).header("X-Gossip", "1").send() else { continue };
        if !resp.status().is_success() {
            continue;
        }
        let Ok(bytes) = resp.bytes() else { continue };
        if bytes.len() as u64 > MAX_BLOB_BYTES || hex::encode(seal_crypto::hash("DSCP-1/media-chunk", &bytes)) != name {
            continue; // a peer cannot hand us a substitute either
        }
        if store_blob(path, &bytes).is_ok() {
            return true;
        }
    }
    false
}

/// Copy one stored blob to every peer that does not have it yet.
fn replicate_blob(relay: &Relay, name: &str) {
    let Some(http) = &relay.peer_http else { return };
    let Ok(bytes) = std::fs::read(format!("{}/{name}", relay.blob_dir)) else { return };
    for p in &relay.peers {
        for _attempt in 0..3 {
            let sent = http
                .put(format!("{p}/blob/{name}"))
                .header("X-Gossip", "1")
                .header("Content-Type", "application/octet-stream")
                .body(bytes.clone())
                .send();
            if matches!(sent, Ok(ref r) if r.status().is_success()) {
                break;
            }
            std::thread::sleep(Duration::from_secs(2));
        }
    }
}

/// `POST /pending/<seal>` with `{token, add:[hashes], done, cancel}`.
fn update_pending(relay: &Relay, seal: &str, body: &str) -> (u16, String) {
    if !is_hash_name(seal) {
        return (400, json_err("pending id must be a 64-char lowercase hex seal id"));
    }
    let Ok(v) = serde_json::from_str::<Value>(body) else { return (400, json_err("bad json")) };
    let Some(token) = v.get("token").and_then(Value::as_str).and_then(|t| hex::decode(t).ok()) else {
        return (400, json_err("missing token"));
    };
    if token.len() != 32 {
        return (400, json_err("token must be 32 bytes hex"));
    }
    let token_hash = seal_crypto::hash("DSCP-2/pending-token", &token);
    let add: Vec<String> = v
        .get("add")
        .and_then(Value::as_array)
        .map(|a| a.iter().filter_map(Value::as_str).map(str::to_string).collect())
        .unwrap_or_default();
    if add.iter().any(|h| !is_hash_name(h)) {
        return (400, json_err("every piece must be a 64-char lowercase hex hash"));
    }
    let cancel = v.get("cancel").and_then(Value::as_bool) == Some(true);
    let done = v.get("done").and_then(Value::as_bool) == Some(true);

    let mut map = relay.pending.lock().unwrap_or_else(|p| p.into_inner());
    let list = map.entry(seal.to_string()).or_insert_with(|| PendingList {
        token_hash,
        hashes: Vec::new(),
        known: HashSet::new(),
        done: false,
        cancelled: false,
        created: SystemTime::now(),
        updated: Instant::now(),
    });
    if list.token_hash != token_hash {
        return (403, json_err("not the owner of this pending send"));
    }
    list.updated = Instant::now();
    for h in add {
        if list.hashes.len() >= MAX_PENDING_PIECES {
            return (413, json_err("too many pieces"));
        }
        if list.known.insert(h.clone()) {
            list.hashes.push(h);
        }
    }
    if done {
        list.done = true;
    }
    if cancel && !list.cancelled {
        list.cancelled = true;
        let removed = delete_pending_blobs(&relay.blob_dir, list);
        return (200, serde_json::json!({ "status": "cancelled", "removed": removed }).to_string());
    }
    (200, serde_json::json!({ "status": "ok", "pieces": list.hashes.len() }).to_string())
}

/// Delete the pieces of a cancelled or abandoned send. Only blobs stored after the list was
/// created can go: nobody can list someone else's older piece and have it removed.
fn delete_pending_blobs(blob_dir: &str, list: &PendingList) -> usize {
    let mut removed = 0;
    for h in &list.hashes {
        let path = format!("{blob_dir}/{h}");
        let fresh = std::fs::metadata(&path).and_then(|m| m.modified()).map(|t| t >= list.created).unwrap_or(false);
        if fresh && std::fs::remove_file(&path).is_ok() {
            removed += 1;
        }
    }
    removed
}

/// Drop pending lists nobody has touched for [`PENDING_IDLE`]. A send that never finished
/// (app killed, phone lost) takes its pieces with it.
fn expire_pending(relay: &Relay) {
    let mut map = relay.pending.lock().unwrap_or_else(|p| p.into_inner());
    let stale: Vec<String> = map.iter().filter(|(_, l)| l.updated.elapsed() > PENDING_IDLE).map(|(k, _)| k.clone()).collect();
    for k in stale {
        if let Some(l) = map.remove(&k) {
            if !l.done && !l.cancelled {
                let n = delete_pending_blobs(&relay.blob_dir, &l);
                println!("relay: abandoned send {}: removed {n} piece(s)", &k[..12]);
            }
        }
    }
}

/// Delete media pieces older than `max_age`, and temporary files a crash left behind.
fn sweep_old_blobs(blob_dir: &str, max_age: Duration) {
    let Ok(dir) = std::fs::read_dir(blob_dir) else { return };
    let now = SystemTime::now();
    let (mut removed, mut bytes) = (0usize, 0u64);
    for entry in dir.flatten() {
        let Ok(meta) = entry.metadata() else { continue };
        let Ok(modified) = meta.modified() else { continue };
        let age = now.duration_since(modified).unwrap_or_default();
        let name = entry.file_name().to_string_lossy().into_owned();
        let old = if name.contains(".tmp-") { age > Duration::from_secs(3600) } else { age > max_age };
        if old && meta.is_file() && std::fs::remove_file(entry.path()).is_ok() {
            removed += 1;
            bytes += meta.len();
        }
    }
    if removed > 0 {
        println!("relay: removed {removed} media piece(s) past retention ({} MB)", bytes / 1_000_000);
    }
}

/// One encrypted media chunk, plus AEAD tag and nonce overhead. Chunks are 1 MiB
/// (`seal_core::DEFAULT_CHUNK_SIZE`); the headroom absorbs framing without letting a
/// caller stream something unbounded at us.
const MAX_BLOB_BYTES: u64 = 8 * 1024 * 1024;

/// Reply with a JSON body and close. Used by the blob routes, which return early.
fn respond_json(req: tiny_http::Request, code: u16, body: &str) {
    let hdr = tiny_http::Header::from_bytes(&b"Content-Type"[..], &b"application/json"[..]).expect("static header");
    let resp = tiny_http::Response::from_string(body.to_string())
        .with_status_code(code)
        .with_header(hdr);
    let _ = req.respond(resp);
}

/// A stable dedup key for an inbox item: its `seal_id` if present, else a hash of the bytes.
fn seal_id_of(item: &str) -> String {
    if let Ok(v) = serde_json::from_str::<Value>(item) {
        if let Some(s) = v.get("seal_id").and_then(Value::as_str) {
            return s.to_string();
        }
    }
    use std::hash::{Hash, Hasher};
    let mut h = std::collections::hash_map::DefaultHasher::new();
    item.hash(&mut h);
    format!("h{:x}", h.finish())
}

/// Append an accepted item to the durable log (one JSON line: `{tag, item}`).
fn persist(log_path: &str, tag: &str, item: &str) {
    if let Ok(mut f) = std::fs::OpenOptions::new().create(true).append(true).open(log_path) {
        let line = serde_json::json!({ "tag": tag, "item": item }).to_string();
        let _ = writeln!(f, "{line}");
    }
}

/// Reload the durable log into memory on startup (deduped by seal-id). Returns the count loaded.
fn load_inbox(
    log_path: &str,
    inbox: &Arc<Mutex<HashMap<String, Vec<String>>>>,
    seen: &Arc<Mutex<HashMap<String, HashSet<String>>>>,
) -> usize {
    let Ok(content) = std::fs::read_to_string(log_path) else { return 0 };
    let mut ib = inbox.lock().unwrap();
    let mut sn = seen.lock().unwrap();
    let mut n = 0usize;
    for line in content.lines() {
        if line.trim().is_empty() {
            continue;
        }
        if let Ok(v) = serde_json::from_str::<Value>(line) {
            let tag = v.get("tag").and_then(Value::as_str).unwrap_or_default().to_string();
            let item = v.get("item").and_then(Value::as_str).unwrap_or_default().to_string();
            if tag.is_empty() || item.is_empty() {
                continue;
            }
            if sn.entry(tag.clone()).or_default().insert(seal_id_of(&item)) {
                ib.entry(tag).or_default().push(item);
                n += 1;
            }
        }
    }
    if n > 0 {
        println!("relay: reloaded {n} persisted message(s)");
    }
    n
}

/// Seconds since the Unix epoch.
fn now_unix() -> i64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_secs() as i64).unwrap_or(0)
}

/// Fan a client write out to peer relays (marked X-Gossip so they don't re-forward). Fire-and-forget.
fn gossip(client: reqwest::blocking::Client, peers: Vec<String>, tag: String, body: String) {
    if peers.is_empty() {
        return;
    }
    std::thread::spawn(move || {
        for p in &peers {
            let _ = client.post(format!("{p}/inbox/{tag}")).header("X-Gossip", "1").body(body.clone()).send();
        }
    });
}

fn json_err(msg: &str) -> String {
    serde_json::json!({ "status": "error", "message": msg }).to_string()
}

fn decode_tag(hex_tag: &str) -> Result<[u8; 32]> {
    hex::decode(hex_tag)?.try_into().map_err(|_| anyhow!("mailbox tag must be 32 bytes hex"))
}

/// Client for the delivery relay. Posts ciphertext and prefetches by mailbox tag.
pub struct DeliveryRelayClient {
    base: String,
    http: reqwest::blocking::Client,
}

impl DeliveryRelayClient {
    pub fn new(base_url: &str) -> Self {
        Self {
            base: base_url.trim_end_matches('/').to_string(),
            http: reqwest::blocking::Client::builder()
                .timeout(Duration::from_secs(10))
                .build()
                .expect("http client"),
        }
    }

    /// Sender posts a ciphertext envelope for later prefetch.
    pub fn post(&self, envelope: &EncryptedEnvelope) -> Result<()> {
        let resp = self.http.post(format!("{}/mailbox", self.base)).json(envelope).send()?;
        if resp.status().is_success() {
            Ok(())
        } else {
            Err(anyhow!("relay post failed: {}", resp.status()))
        }
    }

    /// Recipient prefetches all locked ciphertext addressed to its mailbox tag.
    pub fn prefetch(&self, mailbox_tag: &[u8; 32]) -> Result<Vec<EncryptedEnvelope>> {
        let resp = self
            .http
            .get(format!("{}/mailbox/{}", self.base, hex::encode(mailbox_tag)))
            .send()?
            .error_for_status()?;
        Ok(resp.json()?)
    }
}

#[cfg(test)]
mod tests {
    use seal_core::public_live::sign_card;
    use seal_crypto as sc;
    use serde_json::Value;

    fn post(http: &reqwest::blocking::Client, base: &str, card: &Value) -> u16 {
        http.post(format!("{base}/lives")).body(card.to_string()).send().map(|r| r.status().as_u16()).unwrap_or(0)
    }

    fn listed(http: &reqwest::blocking::Client, base: &str) -> Vec<Value> {
        let v: Value = http.get(format!("{base}/lives")).send().unwrap().json().unwrap();
        v["lives"].as_array().cloned().unwrap_or_default()
    }

    #[test]
    fn public_lives_list_takes_only_signed_cards_from_their_owner() {
        let dir = std::env::temp_dir().join(format!("relay-lives-{}", std::process::id()));
        std::env::set_var("WCAHT_RELAY_DATA", dir.to_string_lossy().to_string());
        let addr = "127.0.0.1:39771";
        std::thread::spawn(move || super::serve_relay(addr));
        std::thread::sleep(std::time::Duration::from_millis(400));
        let base = format!("http://{addr}");
        let http = reqwest::blocking::Client::new();
        let now = seal_core::now_unix();

        let me = sc::SignId::from_seed(&[1u8; 32]);
        let other = sc::SignId::from_seed(&[2u8; 32]);
        let (stream, device, key) = ([9u8; 32], [3u8; 32], [4u8; 32]);
        let card = sign_card(&me, &stream, &device, 0, Some(&key), false, r#"{"title":"hi"}"#, now);
        assert_eq!(post(&http, &base, &card), 200);
        assert_eq!(listed(&http, &base).len(), 1);

        // tampered, or someone else's card for my stream: refused
        let mut bad = card.clone();
        bad["meta"] = Value::String("{}".into());
        assert_eq!(post(&http, &base, &bad), 400);
        let theirs = sign_card(&other, &stream, &device, 0, None, true, "{}", now + 1);
        assert_eq!(post(&http, &base, &theirs), 403);
        // an old card (replayed) is refused
        let stale = sign_card(&me, &[8u8; 32], &device, 0, Some(&key), false, "{}", now - 1000);
        assert_eq!(post(&http, &base, &stale), 400);

        // my newer live replaces my older one; the end card replaces the live one
        let next = sign_card(&me, &[7u8; 32], &device, 0, Some(&key), false, "{}", now + 2);
        assert_eq!(post(&http, &base, &next), 200);
        let l = listed(&http, &base);
        assert_eq!(l.len(), 1);
        assert_eq!(l[0]["stream"], hex::encode([7u8; 32]));
        let end = sign_card(&me, &[7u8; 32], &device, 0, None, true, "{}", now + 3);
        assert_eq!(post(&http, &base, &end), 200);
        assert_eq!(listed(&http, &base)[0]["ended"], true);
        // ...and nobody can bring it back with an older card
        assert_eq!(post(&http, &base, &next), 409);
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn status_cards_are_kept_per_person_and_only_their_signer_replaces_them() {
        use seal_core::presence::{sign_card, tag_for};
        let dir = std::env::temp_dir().join(format!("relay-presence-{}", std::process::id()));
        std::env::set_var("WCAHT_RELAY_DATA", dir.to_string_lossy().to_string());
        let addr = "127.0.0.1:39772";
        std::thread::spawn(move || super::serve_relay(addr));
        std::thread::sleep(std::time::Duration::from_millis(400));
        let base = format!("http://{addr}");
        let http = reqwest::blocking::Client::new();
        let now = seal_core::now_unix() as u64;
        let send = |card: &Value| -> u16 {
            http.post(format!("{base}/presence")).body(card.to_string()).send().map(|r| r.status().as_u16()).unwrap_or(0)
        };
        let ask = |tags: &[String]| -> Vec<Value> {
            let v: Value = http
                .post(format!("{base}/presence/get"))
                .body(serde_json::json!({ "tags": tags }).to_string())
                .send()
                .unwrap()
                .json()
                .unwrap();
            v["cards"].as_array().cloned().unwrap_or_default()
        };

        let me = sc::SignId::from_seed(&[1u8; 32]);
        let other = sc::SignId::from_seed(&[2u8; 32]);
        let (mine, theirs) = (hex::encode(tag_for(&me.public())), hex::encode(tag_for(&other.public())));
        assert_eq!(send(&sign_card(&me, "busy", false, now, 3600).unwrap()), 200);
        assert_eq!(send(&sign_card(&other, "available", true, now, 300).unwrap()), 200);
        let both = ask(&[mine.clone(), theirs.clone(), "00".repeat(32)]);
        assert_eq!(both.len(), 2);
        assert!(both.iter().any(|c| c["s"] == "busy") && both.iter().any(|c| c["s"] == "available"));

        // a newer card replaces mine; an older one (replayed) can't bring the old status back
        let newer = sign_card(&me, "dnd", false, now + 1, 3600).unwrap();
        assert_eq!(send(&newer), 200);
        assert_eq!(ask(&[mine.clone()])[0]["s"], "dnd");
        assert_eq!(send(&sign_card(&me, "busy", false, now, 3600).unwrap()), 409);
        // tampered, or signed long ago: refused
        let mut bad = newer.clone();
        bad["s"] = Value::String("available".into());
        assert_eq!(send(&bad), 400);
        assert_eq!(send(&sign_card(&me, "available", true, now - 1000, 3600).unwrap()), 400);
        // asking for too many at once is refused
        let many: Vec<String> = (0..301).map(|i| format!("{i:064x}")).collect();
        let r = http.post(format!("{base}/presence/get")).body(serde_json::json!({ "tags": many }).to_string()).send().unwrap();
        assert_eq!(r.status().as_u16(), 400);

        // saved cards come back after a restart; expired ones don't
        let path = dir.join("presence-test.json");
        let kept = sign_card(&me, "ooo", false, now, 3600).unwrap();
        let gone = sign_card(&other, "away", true, now - 7200, 60).unwrap();
        std::fs::write(&path, format!("[{kept},{gone}]")).unwrap();
        let loaded = super::load_presence(&path.to_string_lossy());
        assert_eq!(loaded.len(), 1);
        assert!(loaded[&mine].json.contains("\"ooo\""));
        let _ = std::fs::remove_dir_all(dir);
    }
}

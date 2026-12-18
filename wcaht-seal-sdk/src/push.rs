//! Waking a phone whose app is closed (push), as WhatsApp and Signal do (owner 2026-12-17: "go
//! with b, same as WhatsApp and Signal").
//!
//! A phone tells every relay where to wake it, and proves it owns its mailbox first:
//!
//!   POST /push/challenge {device_pub, stream}
//!        -> {live: invite}   a random key wrapped to that device, in the live-invite format the
//!                            apps already open (seal-ffi `ss_live_accept`), meta {"kind":"push"}
//!   POST /push/register  {device_pub, proof, fcm, apns, voip, env, home}
//!        -> {status}         proof = the key from the challenge; every token empty = no more pushes
//!
//! The phone picks the challenge's `stream` itself (fresh random) and refuses any other: the key box
//! is then bound to a stream nobody has used, so a challenge can never get the phone to unwrap
//! someone's live or meeting key (their boxes are bound to their own streams).
//!
//! When something lands in a registered mailbox (POST /inbox/<tag>), the relay sends an EMPTY
//! wake-up, nothing in it but "wake up" (and, for a call on an iPhone, the call's random room id):
//!   * Android: an FCM data message {"w":"1"}, high priority. The app reads its mailbox itself,
//!     opens what came and rings or notifies with names and words only it can read.
//!   * iPhone: a call -> a PushKit VoIP push {"r": room}: CallKit rings, the app fills in who.
//!     A message -> an alert "New message" (the words stay in the sealed message).
//! Google and Apple learn only that this phone got something, and when.
//!
//! What wakes: a sealed message (anything with a `bundle`) and a call invite (a signed "meet"
//! invite for this mailbox with meta `call`, fresh, with a key). Receipts, "a video is coming"
//! notes, live invites, call answers and end notices don't.
//!
//! Each phone names its home relay; the home relay wakes it. Another relay wakes it only while
//! the home relay doesn't answer (checked every 10 s), so a phone is woken once, not once per relay.
//!
//! Config (env; a missing one switches that service off, registrations are still kept):
//!   WCAHT_PUSH_FCM_KEY      path to the Firebase service account JSON
//!   WCAHT_PUSH_APNS_KEY     path to the Apple push key (AuthKey_XXXX.p8)
//!   WCAHT_PUSH_APNS_KEY_ID  its key id;  WCAHT_PUSH_APNS_TEAM  the Apple team id
//!   WCAHT_PUSH_APNS_TOPIC   the app's bundle id (default com.soonloop.app)
//!   WCAHT_PUSH_FCM_URL / WCAHT_PUSH_FCM_TOKEN_URL / WCAHT_PUSH_APNS_URL   (tests only)

use std::collections::HashMap;
use std::sync::mpsc::{channel, Sender};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use base64::Engine as _;
use seal_core::{mailbox_tag, now_unix};
use seal_crypto as sc;
use serde_json::{json, Value};

/// A challenge is good for this long.
const CHALLENGE_KEEP: Duration = Duration::from_secs(120);
/// Open challenges at most (a flood can't grow it without bound).
const MAX_CHALLENGES: usize = 20_000;
/// Phones registered at most on one relay.
const MAX_REGS: usize = 500_000;
/// A push token is an opaque string of at most this many bytes.
const MAX_TOKEN: usize = 4096;
/// A call invite older than this (its own signed time) rings no one: the call has stopped ringing.
const CALL_FRESH_S: u64 = 60;
/// Message wake-ups to one phone at most this often: the app reads everything new when it wakes.
const MESSAGE_EVERY: Duration = Duration::from_secs(2);
/// One wake-up per call, however often its invite is sent again.
const CALL_ONCE: Duration = Duration::from_secs(90);
/// The other relays are checked this often; this many misses in a row = down.
const PEER_CHECK: Duration = Duration::from_secs(10);
const PEER_DOWN_AFTER: u32 = 2;

/// What a phone registered: where to wake it.
#[derive(Clone, Debug, Default, PartialEq)]
pub(crate) struct Reg {
    /// Android: the Firebase token.
    pub fcm: String,
    /// iPhone: the APNs token for alerts (messages) and the PushKit token (calls).
    pub apns: String,
    pub voip: String,
    /// iPhone builds: "prod" (TestFlight / App Store) or "dev" (Xcode): which APNs server.
    pub env: String,
    /// This relay is the phone's home relay.
    pub home: bool,
    /// When it registered (unix seconds).
    pub at: i64,
}

impl Reg {
    fn json(&self) -> Value {
        json!({ "fcm": self.fcm, "apns": self.apns, "voip": self.voip, "env": self.env, "home": self.home, "at": self.at })
    }

    fn of(v: &Value) -> Option<Reg> {
        let s = |k: &str| v.get(k).and_then(Value::as_str).unwrap_or_default().to_string();
        let r = Reg {
            fcm: s("fcm"),
            apns: s("apns"),
            voip: s("voip"),
            env: s("env"),
            home: v.get("home").and_then(Value::as_bool).unwrap_or(true),
            at: v.get("at").and_then(Value::as_i64).unwrap_or(0),
        };
        (!r.fcm.is_empty() || !r.apns.is_empty() || !r.voip.is_empty()).then_some(r)
    }
}

/// What came into a mailbox, as far as waking its phone goes.
#[derive(Clone, Debug, PartialEq)]
pub(crate) enum Wake {
    /// A call invite: its room (hex).
    Call(String),
    Message,
}

struct Job {
    tag: String,
    wake: Wake,
    reg: Reg,
}

pub(crate) struct Push {
    regs: Mutex<HashMap<String, Reg>>,
    path: String,
    /// mailbox tag -> (the key wrapped in its challenge, when)
    challenges: Mutex<HashMap<String, ([u8; 32], Instant)>>,
    /// Signs the challenges (the phone checks the box, not who made it).
    id: sc::SignId,
    jobs: Mutex<Sender<Job>>,
    /// (tag, what) -> when it was last woken for that
    recent: Mutex<HashMap<String, Instant>>,
    peer_down: Arc<Mutex<bool>>,
    has_peers: bool,
}

impl Push {
    /// Load the registrations kept in `data_dir`, and start the senders and the peer check.
    pub(crate) fn start(data_dir: &str, peers: &[String]) -> Arc<Push> {
        let path = format!("{data_dir}/push.json");
        let regs = load_regs(&path);
        let id = sc::SignId::from_seed(&relay_seed(data_dir));
        let senders = Arc::new(Senders::from_env());
        println!(
            "relay: push: {} phone(s) registered; Android (FCM) {}, iPhone (APNs) {}",
            regs.len(),
            if senders.fcm.is_some() { "on" } else { "off (no key)" },
            if senders.apns.is_some() { "on" } else { "off (no key)" },
        );
        let (tx, rx) = channel::<Job>();
        let push = Arc::new(Push {
            regs: Mutex::new(regs),
            path,
            challenges: Mutex::new(HashMap::new()),
            id,
            jobs: Mutex::new(tx),
            recent: Mutex::new(HashMap::new()),
            peer_down: Arc::new(Mutex::new(false)),
            has_peers: !peers.is_empty(),
        });
        // Two senders, so a slow message wake-up never holds up a call.
        let rx = Arc::new(Mutex::new(rx));
        for _ in 0..2 {
            let (rx, senders, push) = (rx.clone(), senders.clone(), push.clone());
            std::thread::spawn(move || loop {
                let next = rx.lock().unwrap_or_else(|p| p.into_inner()).recv();
                let Ok(job) = next else { return };
                for dead in senders.send(&job) {
                    push.drop_token(&job.tag, &dead);
                }
            });
        }
        if !peers.is_empty() {
            let (peers, down) = (peers.to_vec(), push.peer_down.clone());
            std::thread::spawn(move || watch_peers(peers, down));
        }
        push
    }

    pub(crate) fn count(&self) -> usize {
        self.regs.lock().unwrap_or_else(|p| p.into_inner()).len()
    }

    /// `POST /push/challenge`.
    pub(crate) fn challenge(&self, body: &str) -> (u16, String) {
        let Ok(v) = serde_json::from_str::<Value>(body) else { return (400, err("not JSON")) };
        let (Some(device), Some(stream)) = (hex32(v.get("device_pub")), hex32(v.get("stream"))) else {
            return (400, err("device_pub and stream must be 32 bytes hex"));
        };
        let tag = hex::encode(mailbox_tag(&device));
        let key = sc::random_32();
        let invite = match make_invite(&self.id, &stream, &device, &key) {
            Ok(i) => i,
            Err(e) => return (500, err(e)),
        };
        let mut ch = self.challenges.lock().unwrap_or_else(|p| p.into_inner());
        if ch.len() >= MAX_CHALLENGES {
            ch.retain(|_, (_, at)| at.elapsed() < CHALLENGE_KEEP);
            if ch.len() >= MAX_CHALLENGES {
                return (503, err("busy"));
            }
        }
        ch.insert(tag, (key, Instant::now()));
        (200, json!({ "live": invite }).to_string())
    }

    /// `POST /push/register`.
    pub(crate) fn register(&self, body: &str) -> (u16, String) {
        let Ok(v) = serde_json::from_str::<Value>(body) else { return (400, err("not JSON")) };
        let (Some(device), Some(proof)) = (hex32(v.get("device_pub")), hex32(v.get("proof"))) else {
            return (400, err("device_pub and proof must be 32 bytes hex"));
        };
        let tag = hex::encode(mailbox_tag(&device));
        {
            let mut ch = self.challenges.lock().unwrap_or_else(|p| p.into_inner());
            let ok = matches!(ch.get(&tag), Some((key, at)) if at.elapsed() < CHALLENGE_KEEP && same(key, &proof));
            if !ok {
                return (403, err("no such challenge for this device (ask for one first)"));
            }
            ch.remove(&tag); // one use
        }
        let s = |k: &str| v.get(k).and_then(Value::as_str).unwrap_or_default().trim().to_string();
        let reg = Reg {
            fcm: s("fcm"),
            apns: s("apns"),
            voip: s("voip"),
            env: if s("env") == "dev" { "dev".into() } else { "prod".into() },
            home: v.get("home").and_then(Value::as_bool).unwrap_or(true),
            at: now_unix() as i64,
        };
        if [&reg.fcm, &reg.apns, &reg.voip].iter().any(|t| t.len() > MAX_TOKEN || t.chars().any(char::is_whitespace)) {
            return (400, err("bad token"));
        }
        let mut regs = self.regs.lock().unwrap_or_else(|p| p.into_inner());
        if reg.fcm.is_empty() && reg.apns.is_empty() && reg.voip.is_empty() {
            regs.remove(&tag);
        } else {
            if regs.len() >= MAX_REGS && !regs.contains_key(&tag) {
                return (503, err("busy"));
            }
            regs.insert(tag, reg);
        }
        save_regs(&self.path, &regs);
        (200, r#"{"status":"ok"}"#.to_string())
    }

    /// Something new landed in mailbox `tag`: wake its phone if it is something to wake for.
    pub(crate) fn on_item(&self, tag: &str, item: &str) {
        let Some(reg) = self.regs.lock().unwrap_or_else(|p| p.into_inner()).get(tag).cloned() else { return };
        // a backup relay wakes the phone only while its home relay doesn't answer
        if !reg.home && !(self.has_peers && *self.peer_down.lock().unwrap_or_else(|p| p.into_inner())) {
            return;
        }
        let Ok(v) = serde_json::from_str::<Value>(item) else { return };
        let Some(wake) = classify(tag, &v, now_unix()) else { return };
        let (key, every) = match &wake {
            Wake::Call(room) => (format!("{tag}/c/{room}"), CALL_ONCE),
            Wake::Message => (format!("{tag}/m"), MESSAGE_EVERY),
        };
        {
            let mut recent = self.recent.lock().unwrap_or_else(|p| p.into_inner());
            if recent.get(&key).is_some_and(|at| at.elapsed() < every) {
                return;
            }
            if recent.len() > 50_000 {
                recent.retain(|_, at| at.elapsed() < CALL_ONCE);
            }
            recent.insert(key, Instant::now());
        }
        let _ = self.jobs.lock().unwrap_or_else(|p| p.into_inner()).send(Job { tag: tag.to_string(), wake, reg });
    }

    /// A token the push service says is gone (app removed, token replaced): forget it.
    fn drop_token(&self, tag: &str, token: &str) {
        let mut regs = self.regs.lock().unwrap_or_else(|p| p.into_inner());
        let Some(r) = regs.get_mut(tag) else { return };
        for t in [&mut r.fcm, &mut r.apns, &mut r.voip] {
            if t == token {
                t.clear();
            }
        }
        if r.fcm.is_empty() && r.apns.is_empty() && r.voip.is_empty() {
            regs.remove(tag);
        }
        println!("relay: push: dropped a dead token for {}", &tag[..tag.len().min(12)]);
        save_regs(&self.path, &regs);
    }
}

/// What a mailbox item is to its phone: a call invite, a message, or nothing to wake it for.
pub(crate) fn classify(tag: &str, v: &Value, now: u64) -> Option<Wake> {
    if v.get("receipt").is_some() || v.get("prefetch").is_some() || v.get("live").is_some() {
        return None;
    }
    if let Some(m) = v.get("meet") {
        return call_room(tag, m, now).map(Wake::Call);
    }
    v.get("bundle").filter(|b| b.is_object()).map(|_| Wake::Message)
}

/// A real, fresh call invite for mailbox `tag` (signed by whoever sent it, with a key, meta
/// `call` and no answer or end in it): its room.
fn call_room(tag: &str, m: &Value, now: u64) -> Option<String> {
    let s = |k: &str| m.get(k).and_then(Value::as_str).unwrap_or_default();
    let meta: Value = serde_json::from_str(s("meta")).ok()?;
    let call = meta.get("call").and_then(Value::as_str).unwrap_or_default();
    if meta.get("kind").and_then(Value::as_str) != Some("meet") || !(call == "voice" || call == "video") {
        return None;
    }
    if meta.get("re").is_some() || meta.get("ended").and_then(Value::as_bool) == Some(true) {
        return None;
    }
    let stream = hex32(m.get("stream"))?;
    let from = hex32(m.get("from"))?;
    let to_tag = <[u8; 32]>::try_from(hex::decode(tag).ok()?).ok()?;
    let epoch = u32::try_from(m.get("epoch")?.as_u64()?).ok()?;
    let ts = m.get("ts")?.as_u64()?;
    if ts + CALL_FRESH_S < now || ts > now + 120 {
        return None;
    }
    let (eph, nonce, ct) = (hex::decode(s("eph")).ok()?, hex::decode(s("nonce")).ok()?, hex::decode(s("ct")).ok()?);
    if ct.is_empty() {
        return None; // no key in it: a notice, not a call
    }
    let sig: [u8; sc::SIG_LEN] = hex::decode(s("sig")).ok()?.try_into().ok()?;
    let digest = invite_digest(&stream, epoch, ts, &to_tag, &eph, &nonce, &ct, s("meta").as_bytes());
    sc::verify_sig(&from, &digest, &sig).then(|| hex::encode(stream))
}

// ── the live-invite format (seal-ffi live.rs; kept byte for byte the same) ──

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

fn invite_aad(stream: &[u8; 32], epoch: u32) -> Vec<u8> {
    let mut a = b"DSCP-2/live-key".to_vec();
    a.extend_from_slice(stream);
    a.extend_from_slice(&epoch.to_le_bytes());
    a
}

/// A challenge: `key` wrapped to `device`, bound to `stream` (the phone's own random pick).
fn make_invite(id: &sc::SignId, stream: &[u8; 32], device: &[u8; 32], key: &[u8; 32]) -> Result<Value, &'static str> {
    let to_tag = mailbox_tag(device);
    let ts = now_unix();
    let meta = r#"{"kind":"push"}"#;
    let b = sc::hpke_seal(device, &invite_aad(stream, 0), key).map_err(|_| "wrap failed")?;
    let sig = id.sign(&invite_digest(stream, 0, ts, &to_tag, &b.eph_pub, &b.nonce, &b.ct, meta.as_bytes()));
    Ok(json!({
        "v": 1,
        "stream": hex::encode(stream),
        "epoch": 0,
        "from": hex::encode(id.public()),
        "ts": ts,
        "eph": hex::encode(b.eph_pub),
        "nonce": hex::encode(b.nonce),
        "ct": hex::encode(&b.ct),
        "meta": meta,
        "sig": hex::encode(sig),
    }))
}

// ── sending ──

struct Senders {
    http: Option<reqwest::blocking::Client>,
    fcm: Option<Fcm>,
    apns: Option<Apns>,
}

struct Fcm {
    email: String,
    key: ring::signature::RsaKeyPair,
    token_url: String,
    send_url: String,
    access: Mutex<Option<(String, Instant)>>,
}

struct Apns {
    key: ring::signature::EcdsaKeyPair,
    key_id: String,
    team: String,
    topic: String,
    /// Tests only: one server for both environments.
    url: Option<String>,
    jwt: Mutex<Option<(String, Instant)>>,
}

impl Senders {
    fn from_env() -> Senders {
        let env = |k: &str| std::env::var(k).ok().map(|s| s.trim().to_string()).filter(|s| !s.is_empty());
        let fcm = env("WCAHT_PUSH_FCM_KEY").and_then(|path| match Fcm::load(&path) {
            Ok(f) => Some(f),
            Err(e) => {
                println!("relay: push: Firebase key {path} not usable: {e}");
                None
            }
        });
        let apns = match (env("WCAHT_PUSH_APNS_KEY"), env("WCAHT_PUSH_APNS_KEY_ID"), env("WCAHT_PUSH_APNS_TEAM")) {
            (Some(path), Some(key_id), Some(team)) => match pem_der(&path).and_then(|der| {
                ring::signature::EcdsaKeyPair::from_pkcs8(
                    &ring::signature::ECDSA_P256_SHA256_FIXED_SIGNING,
                    &der,
                    &ring::rand::SystemRandom::new(),
                )
                .map_err(|e| format!("not an ES256 key: {e}"))
            }) {
                Ok(key) => Some(Apns {
                    key,
                    key_id,
                    team,
                    topic: env("WCAHT_PUSH_APNS_TOPIC").unwrap_or_else(|| "com.soonloop.app".into()),
                    url: env("WCAHT_PUSH_APNS_URL"),
                    jwt: Mutex::new(None),
                }),
                Err(e) => {
                    println!("relay: push: Apple key {path} not usable: {e}");
                    None
                }
            },
            _ => None,
        };
        let http = reqwest::blocking::Client::builder()
            .connect_timeout(Duration::from_secs(5))
            .timeout(Duration::from_secs(10))
            .build()
            .ok();
        Senders { http, fcm, apns }
    }

    /// Send one wake-up. Returns the tokens the push service says are dead.
    fn send(&self, job: &Job) -> Vec<String> {
        let Some(http) = &self.http else { return vec![] };
        let mut dead = Vec::new();
        let short = &job.tag[..job.tag.len().min(12)];
        let what = match &job.wake {
            Wake::Call(_) => "call",
            Wake::Message => "message",
        };
        if !job.reg.fcm.is_empty() {
            if let Some(f) = &self.fcm {
                match f.send(http, &job.reg.fcm, &job.wake) {
                    Ok(()) => println!("relay: push: woke {short} (Android, {what})"),
                    Err(Sent::Dead) => dead.push(job.reg.fcm.clone()),
                    Err(Sent::Failed(e)) => println!("relay: push: Android wake-up for {short} failed: {e}"),
                }
            }
        }
        if let Some(a) = &self.apns {
            let token = match job.wake {
                Wake::Call(_) => &job.reg.voip,
                Wake::Message => &job.reg.apns,
            };
            if !token.is_empty() {
                match a.send(http, token, &job.reg.env, &job.wake) {
                    Ok(()) => println!("relay: push: woke {short} (iPhone, {what})"),
                    Err(Sent::Dead) => dead.push(token.clone()),
                    Err(Sent::Failed(e)) => println!("relay: push: iPhone wake-up for {short} failed: {e}"),
                }
            }
        }
        dead
    }
}

enum Sent {
    /// The token is no good any more.
    Dead,
    Failed(String),
}

impl Fcm {
    fn load(path: &str) -> Result<Fcm, String> {
        let text = std::fs::read_to_string(path).map_err(|e| e.to_string())?;
        let v: Value = serde_json::from_str(&text).map_err(|e| e.to_string())?;
        let s = |k: &str| v.get(k).and_then(Value::as_str).unwrap_or_default().to_string();
        let (project, email, pem) = (s("project_id"), s("client_email"), s("private_key"));
        if project.is_empty() || email.is_empty() || pem.is_empty() {
            return Err("not a service account key (project_id, client_email, private_key)".into());
        }
        let key = ring::signature::RsaKeyPair::from_pkcs8(&pem_text_der(&pem)?).map_err(|e| format!("bad RSA key: {e}"))?;
        let token_url = std::env::var("WCAHT_PUSH_FCM_TOKEN_URL").unwrap_or_else(|_| {
            Some(s("token_uri")).filter(|u| !u.is_empty()).unwrap_or_else(|| "https://oauth2.googleapis.com/token".into())
        });
        let base = std::env::var("WCAHT_PUSH_FCM_URL").unwrap_or_else(|_| "https://fcm.googleapis.com".into());
        let send_url = format!("{}/v1/projects/{project}/messages:send", base.trim_end_matches('/'));
        Ok(Fcm { email, key, token_url, send_url, access: Mutex::new(None) })
    }

    /// A Google access token for FCM (good for an hour; renewed 5 minutes early).
    fn access_token(&self, http: &reqwest::blocking::Client, fresh: bool) -> Result<String, String> {
        let mut cache = self.access.lock().unwrap_or_else(|p| p.into_inner());
        if !fresh {
            if let Some((t, until)) = cache.as_ref() {
                if Instant::now() < *until {
                    return Ok(t.clone());
                }
            }
        }
        let now = now_unix();
        let claims = json!({
            "iss": self.email,
            "scope": "https://www.googleapis.com/auth/firebase.messaging",
            "aud": self.token_url,
            "iat": now,
            "exp": now + 3600,
        });
        let unsigned = format!("{}.{}", b64(br#"{"alg":"RS256","typ":"JWT"}"#), b64(claims.to_string().as_bytes()));
        let mut sig = vec![0u8; self.key.public().modulus_len()];
        self.key
            .sign(&ring::signature::RSA_PKCS1_SHA256, &ring::rand::SystemRandom::new(), unsigned.as_bytes(), &mut sig)
            .map_err(|_| "signing failed".to_string())?;
        let jwt = format!("{unsigned}.{}", b64(&sig));
        let resp = http
            .post(&self.token_url)
            .form(&[("grant_type", "urn:ietf:params:oauth:grant-type:jwt-bearer"), ("assertion", jwt.as_str())])
            .send()
            .map_err(|e| e.to_string())?;
        let code = resp.status().as_u16();
        let v: Value = resp.json().map_err(|e| e.to_string())?;
        let token = v.get("access_token").and_then(Value::as_str).ok_or_else(|| format!("token answer {code}: {v}"))?;
        let secs = v.get("expires_in").and_then(Value::as_u64).unwrap_or(3600).saturating_sub(300).max(60);
        *cache = Some((token.to_string(), Instant::now() + Duration::from_secs(secs)));
        Ok(token.to_string())
    }

    fn send(&self, http: &reqwest::blocking::Client, token: &str, wake: &Wake) -> Result<(), Sent> {
        // Nothing in it but "wake up": the app reads its mailbox itself.
        let android = match wake {
            Wake::Call(_) => json!({ "priority": "HIGH", "ttl": "45s" }),
            Wake::Message => json!({ "priority": "HIGH", "ttl": "86400s", "collapse_key": "w" }),
        };
        let body = json!({ "message": { "token": token, "data": { "w": "1" }, "android": android } });
        for attempt in 0..2 {
            let access = self.access_token(http, attempt > 0).map_err(Sent::Failed)?;
            let resp = http.post(&self.send_url).bearer_auth(&access).json(&body).send().map_err(|e| Sent::Failed(e.to_string()))?;
            let code = resp.status().as_u16();
            if (200..300).contains(&code) {
                return Ok(());
            }
            let text = resp.text().unwrap_or_default();
            if code == 401 && attempt == 0 {
                continue; // the access token went stale: once more with a new one
            }
            if code == 404 || text.contains("UNREGISTERED") || (code == 400 && text.contains("registration token")) {
                return Err(Sent::Dead);
            }
            return Err(Sent::Failed(format!("{code} {}", text.chars().take(200).collect::<String>())));
        }
        Err(Sent::Failed("unauthorized".into()))
    }
}

impl Apns {
    /// The provider token Apple wants (ES256), renewed every 40 minutes (Apple: 20-60).
    fn jwt(&self, fresh: bool) -> Result<String, String> {
        let mut cache = self.jwt.lock().unwrap_or_else(|p| p.into_inner());
        if !fresh {
            if let Some((t, made)) = cache.as_ref() {
                if made.elapsed() < Duration::from_secs(40 * 60) {
                    return Ok(t.clone());
                }
            }
        }
        let header = json!({ "alg": "ES256", "kid": self.key_id });
        let claims = json!({ "iss": self.team, "iat": now_unix() });
        let unsigned = format!("{}.{}", b64(header.to_string().as_bytes()), b64(claims.to_string().as_bytes()));
        let sig = self
            .key
            .sign(&ring::rand::SystemRandom::new(), unsigned.as_bytes())
            .map_err(|_| "signing failed".to_string())?;
        let jwt = format!("{unsigned}.{}", b64(sig.as_ref()));
        *cache = Some((jwt.clone(), Instant::now()));
        Ok(jwt)
    }

    fn send(&self, http: &reqwest::blocking::Client, token: &str, env: &str, wake: &Wake) -> Result<(), Sent> {
        let base = self.url.clone().unwrap_or_else(|| {
            if env == "dev" { "https://api.sandbox.push.apple.com" } else { "https://api.push.apple.com" }.to_string()
        });
        let url = format!("{}/3/device/{token}", base.trim_end_matches('/'));
        let now = now_unix();
        let (topic, kind, expires, body, collapse) = match wake {
            // CallKit rings at once; the app finds out who from its mailbox
            Wake::Call(room) => (format!("{}.voip", self.topic), "voip", now + 45, json!({ "r": room }), None),
            Wake::Message => (
                self.topic.clone(),
                "alert",
                now + 86_400,
                json!({ "aps": { "alert": { "body": "New message" }, "sound": "default", "thread-id": "denvion" }, "dv": 1 }),
                Some("m"),
            ),
        };
        for attempt in 0..2 {
            let jwt = self.jwt(attempt > 0).map_err(Sent::Failed)?;
            let mut req = http
                .post(&url)
                .header("authorization", format!("bearer {jwt}"))
                .header("apns-topic", &topic)
                .header("apns-push-type", kind)
                .header("apns-priority", "10")
                .header("apns-expiration", expires.to_string())
                .json(&body);
            if let Some(c) = collapse {
                req = req.header("apns-collapse-id", c);
            }
            let resp = req.send().map_err(|e| Sent::Failed(e.to_string()))?;
            let code = resp.status().as_u16();
            if code == 200 {
                return Ok(());
            }
            let text = resp.text().unwrap_or_default();
            if code == 403 && text.contains("ExpiredProviderToken") && attempt == 0 {
                continue;
            }
            if code == 410 || text.contains("BadDeviceToken") || text.contains("Unregistered") || text.contains("DeviceTokenNotForTopic") {
                return Err(Sent::Dead);
            }
            return Err(Sent::Failed(format!("{code} {}", text.chars().take(200).collect::<String>())));
        }
        Err(Sent::Failed("provider token refused".into()))
    }
}

// ── keeping ──

fn load_regs(path: &str) -> HashMap<String, Reg> {
    let Ok(text) = std::fs::read_to_string(path) else { return HashMap::new() };
    let Ok(Value::Object(m)) = serde_json::from_str::<Value>(&text) else { return HashMap::new() };
    m.iter().filter_map(|(tag, v)| Reg::of(v).map(|r| (tag.clone(), r))).collect()
}

/// Written whole to a temporary file and renamed into place: never half a file.
fn save_regs(path: &str, regs: &HashMap<String, Reg>) {
    let m: serde_json::Map<String, Value> = regs.iter().map(|(t, r)| (t.clone(), r.json())).collect();
    let tmp = format!("{path}.tmp");
    if std::fs::write(&tmp, Value::Object(m).to_string()).is_ok() {
        private(&tmp);
        let _ = std::fs::rename(&tmp, path);
    }
}

/// The relay's own key for signing challenges (made once, kept in the data folder).
fn relay_seed(data_dir: &str) -> [u8; 32] {
    let path = format!("{data_dir}/push_id.key");
    if let Some(seed) = std::fs::read_to_string(&path).ok().and_then(|s| hex::decode(s.trim()).ok()).and_then(|b| b.try_into().ok()) {
        return seed;
    }
    let seed = sc::random_32();
    if std::fs::write(&path, hex::encode(seed)).is_ok() {
        private(&path);
    }
    seed
}

/// Only the relay's own user may read it.
fn private(path: &str) {
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = std::fs::set_permissions(path, std::fs::Permissions::from_mode(0o600));
    }
    #[cfg(not(unix))]
    let _ = path;
}

/// Check the other relays every [`PEER_CHECK`]: `down` while any has missed [`PEER_DOWN_AFTER`] in a row.
fn watch_peers(peers: Vec<String>, down: Arc<Mutex<bool>>) {
    let Ok(http) = reqwest::blocking::Client::builder().timeout(Duration::from_secs(4)).build() else { return };
    let mut misses: HashMap<String, u32> = HashMap::new();
    loop {
        for p in &peers {
            let ok = matches!(http.get(format!("{p}/stats")).send(), Ok(r) if r.status().is_success());
            let n = misses.entry(p.clone()).or_default();
            *n = if ok { 0 } else { *n + 1 };
        }
        let now_down = misses.values().any(|n| *n >= PEER_DOWN_AFTER);
        let mut d = down.lock().unwrap_or_else(|p| p.into_inner());
        if *d != now_down {
            println!("relay: push: another relay is {}", if now_down { "DOWN: waking its phones from here" } else { "back" });
            *d = now_down;
        }
        drop(d);
        std::thread::sleep(PEER_CHECK);
    }
}

// ── small helpers ──

fn hex32(v: Option<&Value>) -> Option<[u8; 32]> {
    hex::decode(v?.as_str()?).ok()?.try_into().ok()
}

/// Equal, in time that doesn't depend on where they differ.
fn same(a: &[u8; 32], b: &[u8; 32]) -> bool {
    a.iter().zip(b).fold(0u8, |acc, (x, y)| acc | (x ^ y)) == 0
}

fn b64(bytes: &[u8]) -> String {
    base64::engine::general_purpose::URL_SAFE_NO_PAD.encode(bytes)
}

fn pem_der(path: &str) -> Result<Vec<u8>, String> {
    pem_text_der(&std::fs::read_to_string(path).map_err(|e| e.to_string())?)
}

/// The DER inside a PEM block (a .p8 file, or a service account's private_key).
fn pem_text_der(pem: &str) -> Result<Vec<u8>, String> {
    let body: String = pem.lines().filter(|l| !l.starts_with("-----")).map(str::trim).collect();
    base64::engine::general_purpose::STANDARD.decode(body).map_err(|e| format!("not PEM: {e}"))
}

fn err(msg: &str) -> String {
    json!({ "status": "error", "message": msg }).to_string()
}

#[cfg(test)]
mod tests {
    use super::*;

    /// What a phone does with a challenge (seal-ffi live_accept_json, the same checks).
    fn open_challenge(device_seed: [u8; 32], my_stream: &[u8; 32], live: &Value) -> Option<[u8; 32]> {
        let s = |k: &str| live.get(k).and_then(Value::as_str).unwrap_or_default().to_string();
        if hex32(live.get("stream"))? != *my_stream || s("meta") != r#"{"kind":"push"}"# {
            return None;
        }
        let device = sc::DeviceKey::from_seed(device_seed);
        let to_tag = mailbox_tag(&device.public());
        let (eph, nonce, ct) = (hex::decode(s("eph")).ok()?, hex::decode(s("nonce")).ok()?, hex::decode(s("ct")).ok()?);
        let sig: [u8; sc::SIG_LEN] = hex::decode(s("sig")).ok()?.try_into().ok()?;
        let from = hex32(live.get("from"))?;
        let ts = live.get("ts")?.as_u64()?;
        let digest = invite_digest(my_stream, 0, ts, &to_tag, &eph, &nonce, &ct, s("meta").as_bytes());
        if !sc::verify_sig(&from, &digest, &sig) {
            return None;
        }
        let boxed = sc::HpkeBox { eph_pub: eph.try_into().ok()?, nonce: nonce.try_into().ok()?, ct };
        sc::hpke_open(&device, &boxed, &invite_aad(my_stream, 0)).ok()?.try_into().ok()
    }

    fn temp_dir(name: &str) -> String {
        let d = std::env::temp_dir().join(format!("relay-push-{name}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&d);
        std::fs::create_dir_all(&d).unwrap();
        d.to_string_lossy().to_string()
    }

    /// By hand only, against Google itself: the same sender the relay uses wakes one real phone.
    ///   WCAHT_PUSH_FCM_KEY=<service account key file> WCAHT_PUSH_TEST_TOKEN=<the phone's FCM token>
    ///   cargo test -p wcaht-seal-sdk --lib real_google_wake_up -- --ignored --nocapture
    /// Prints nothing secret (no token, no key); the phone should log "woken (push)".
    #[test]
    #[ignore]
    fn real_google_wake_up() {
        let key = std::env::var("WCAHT_PUSH_FCM_KEY").expect("WCAHT_PUSH_FCM_KEY");
        let token = std::env::var("WCAHT_PUSH_TEST_TOKEN").expect("WCAHT_PUSH_TEST_TOKEN");
        let fcm = Fcm::load(&key).unwrap_or_else(|e| panic!("key: {e}"));
        let http = reqwest::blocking::Client::builder().timeout(Duration::from_secs(20)).build().unwrap();
        let wake = if std::env::var("WCAHT_PUSH_TEST_CALL").is_ok() { Wake::Call("test".into()) } else { Wake::Message };
        match fcm.send(&http, token.trim(), &wake) {
            Ok(()) => println!("Google accepted the wake-up"),
            Err(Sent::Dead) => panic!("Google says this token is no good"),
            Err(Sent::Failed(e)) => panic!("not sent: {e}"),
        }
    }

    /// By hand only, against Apple itself: is the Apple key (with its key id and team) accepted?
    /// Sends to a made-up phone code, so Apple must answer "BadDeviceToken" once it has accepted
    /// the key; a key problem shows as InvalidProviderToken / TopicDisallowed etc. instead.
    ///   WCAHT_PUSH_APNS_KEY=<AuthKey_X.p8> WCAHT_PUSH_APNS_KEY_ID=<id> WCAHT_PUSH_APNS_TEAM=<team>
    ///   cargo test -p wcaht-seal-sdk --lib real_apple_key_check -- --ignored --nocapture
    #[test]
    #[ignore]
    fn real_apple_key_check() {
        let senders = Senders::from_env();
        let (Some(apns), Some(http)) = (&senders.apns, &senders.http) else { panic!("no usable Apple key in the env") };
        let fake = "0".repeat(64);
        let mut ok = true;
        for env in ["dev", "prod"] {
            for wake in [Wake::Message, Wake::Call("00".repeat(16))] {
                let what = format!("{} {}", if env == "dev" { "sandbox" } else { "production" }, if wake == Wake::Message { "message" } else { "call (voip)" });
                match apns.send(http, &fake, env, &wake) {
                    Err(Sent::Dead) => println!("{what}: Apple accepted the key (the made-up phone was refused, as it should be)"),
                    Ok(()) => println!("{what}: sent?! (a made-up phone code should not work)"),
                    Err(Sent::Failed(e)) => {
                        ok = false;
                        println!("{what}: NOT accepted: {e}");
                    }
                }
            }
        }
        assert!(ok, "Apple refused the key for at least one kind of push");
    }

    #[test]
    fn a_phone_registers_only_with_its_own_device_key() {
        let dir = temp_dir("reg");
        let push = Push::start(&dir, &[]);
        let seed = [5u8; 32];
        let device = sc::DeviceKey::from_seed(seed).public();
        let stream = sc::random_32();
        let (code, body) = push.challenge(&json!({ "device_pub": hex::encode(device), "stream": hex::encode(stream) }).to_string());
        assert_eq!(code, 200);
        let live = serde_json::from_str::<Value>(&body).unwrap()["live"].clone();
        let key = open_challenge(seed, &stream, &live).expect("the phone opens its challenge");
        // another device can't open it
        assert!(open_challenge([6u8; 32], &stream, &live).is_none());

        let reg = |proof: [u8; 32]| {
            push.register(&json!({ "device_pub": hex::encode(device), "proof": hex::encode(proof), "fcm": "tok-1", "home": true }).to_string()).0
        };
        assert_eq!(reg([0u8; 32]), 403, "a wrong proof is refused");
        assert_eq!(reg(key), 200);
        assert_eq!(reg(key), 403, "a challenge is good once");
        assert_eq!(push.count(), 1);
        // kept across a restart
        let again = Push::start(&dir, &[]);
        assert_eq!(again.count(), 1);
        let tag = hex::encode(mailbox_tag(&device));
        assert_eq!(again.regs.lock().unwrap()[&tag].fcm, "tok-1");
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn a_challenge_cannot_unwrap_someone_elses_key() {
        // A friend's live invite to this device, its box re-signed by someone else with meta "push":
        // its box is bound to the friend's stream, not to the stream the phone picked.
        let seed = [7u8; 32];
        let device = sc::DeviceKey::from_seed(seed).public();
        let friend_stream = [1u8; 32];
        let secret = [2u8; 32];
        let b = sc::hpke_seal(&device, &invite_aad(&friend_stream, 0), &secret).unwrap();
        let mine = sc::random_32();
        let attacker = sc::SignId::from_seed(&[3u8; 32]);
        let meta = r#"{"kind":"push"}"#;
        for stream in [mine, friend_stream] {
            let ts = now_unix();
            let sig = attacker.sign(&invite_digest(&stream, 0, ts, &mailbox_tag(&device), &b.eph_pub, &b.nonce, &b.ct, meta.as_bytes()));
            let live = json!({
                "stream": hex::encode(stream), "epoch": 0, "from": hex::encode(attacker.public()), "ts": ts,
                "eph": hex::encode(b.eph_pub), "nonce": hex::encode(b.nonce), "ct": hex::encode(&b.ct), "meta": meta,
                "sig": hex::encode(sig),
            });
            assert!(open_challenge(seed, &mine, &live).is_none());
        }
    }

    fn call_item(tag_device: &[u8; 32], meta: &str, ts: u64, with_key: bool) -> Value {
        let caller = sc::SignId::from_seed(&[9u8; 32]);
        let stream = [4u8; 32];
        let to_tag = mailbox_tag(tag_device);
        let (eph, nonce, ct) = if with_key {
            let b = sc::hpke_seal(tag_device, &invite_aad(&stream, 0), &[8u8; 32]).unwrap();
            (b.eph_pub.to_vec(), b.nonce.to_vec(), b.ct)
        } else {
            (vec![], vec![], vec![])
        };
        let sig = caller.sign(&invite_digest(&stream, 0, ts, &to_tag, &eph, &nonce, &ct, meta.as_bytes()));
        json!({ "seal_id": "x", "meet": {
            "v": 1, "stream": hex::encode(stream), "epoch": 0, "from": hex::encode(caller.public()), "ts": ts,
            "eph": hex::encode(&eph), "nonce": hex::encode(&nonce), "ct": hex::encode(&ct), "meta": meta, "sig": hex::encode(sig),
        }})
    }

    #[test]
    fn only_calls_and_messages_wake_a_phone() {
        let device = sc::DeviceKey::from_seed([5u8; 32]).public();
        let tag = hex::encode(mailbox_tag(&device));
        let now = now_unix();
        let room = hex::encode([4u8; 32]);
        let call = r#"{"kind":"meet","call":"video","title":"Video call"}"#;
        assert_eq!(classify(&tag, &call_item(&device, call, now, true), now), Some(Wake::Call(room)));
        // an answer, an end notice, a meeting, an old invite, one with no key: no
        let re = r#"{"kind":"meet","call":"video","re":"ringing"}"#;
        assert_eq!(classify(&tag, &call_item(&device, re, now, false), now), None);
        let ended = r#"{"kind":"meet","call":"voice","ended":true}"#;
        assert_eq!(classify(&tag, &call_item(&device, ended, now, false), now), None);
        let meeting = r#"{"kind":"meet","title":"board room"}"#;
        assert_eq!(classify(&tag, &call_item(&device, meeting, now, true), now), None);
        assert_eq!(classify(&tag, &call_item(&device, call, now - 300, true), now), None);
        assert_eq!(classify(&tag, &call_item(&device, call, now, false), now), None);
        // signed for someone else's mailbox, or tampered: no
        let other = hex::encode(mailbox_tag(&[1u8; 32]));
        assert_eq!(classify(&other, &call_item(&device, call, now, true), now), None);
        let mut bad = call_item(&device, call, now, true);
        bad["meet"]["meta"] = Value::String(r#"{"kind":"meet","call":"voice","title":"x"}"#.into());
        assert_eq!(classify(&tag, &bad, now), None);
        // a sealed message wakes; receipts, prefetch notes and live invites don't
        assert_eq!(classify(&tag, &json!({ "seal_id": "a", "bundle": { "x": 1 } }), now), Some(Wake::Message));
        assert_eq!(classify(&tag, &json!({ "seal_id": "b", "receipt": { "by": "z" } }), now), None);
        assert_eq!(classify(&tag, &json!({ "seal_id": "c", "prefetch": {} }), now), None);
        assert_eq!(classify(&tag, &json!({ "seal_id": "d", "live": {} }), now), None);
    }

    /// A fake push service: records each request (path, headers, body) and answers 200.
    fn fake_service(addr: &'static str) -> Arc<Mutex<Vec<(String, HashMap<String, String>, String)>>> {
        let seen = Arc::new(Mutex::new(Vec::new()));
        let server = tiny_http::Server::http(addr).unwrap();
        let s2 = seen.clone();
        std::thread::spawn(move || {
            for mut req in server.incoming_requests() {
                let mut body = String::new();
                let _ = std::io::Read::read_to_string(req.as_reader(), &mut body);
                let headers = req.headers().iter().map(|h| (h.field.as_str().as_str().to_ascii_lowercase(), h.value.as_str().to_string())).collect();
                let answer = if req.url() == "/token" {
                    r#"{"access_token":"ya29.test","expires_in":3600}"#.to_string()
                } else {
                    "{}".to_string()
                };
                s2.lock().unwrap().push((req.url().to_string(), headers, body));
                let _ = req.respond(tiny_http::Response::from_string(answer));
            }
        });
        seen
    }

    #[test]
    fn apple_wake_ups_carry_no_content() {
        let seen = fake_service("127.0.0.1:39781");
        let rng = ring::rand::SystemRandom::new();
        let doc = ring::signature::EcdsaKeyPair::generate_pkcs8(&ring::signature::ECDSA_P256_SHA256_FIXED_SIGNING, &rng).unwrap();
        let key = ring::signature::EcdsaKeyPair::from_pkcs8(&ring::signature::ECDSA_P256_SHA256_FIXED_SIGNING, doc.as_ref(), &rng).unwrap();
        let public = ring::signature::KeyPair::public_key(&key).as_ref().to_vec();
        let apns = Apns {
            key,
            key_id: "KEY123".into(),
            team: "TEAM456".into(),
            topic: "com.soonloop.app".into(),
            url: Some("http://127.0.0.1:39781".into()),
            jwt: Mutex::new(None),
        };
        let senders = Senders { http: reqwest::blocking::Client::builder().build().ok(), fcm: None, apns: Some(apns) };
        let reg = Reg { apns: "alerttok".into(), voip: "voiptok".into(), env: "prod".into(), home: true, ..Default::default() };
        let room = hex::encode([4u8; 32]);
        assert!(senders.send(&Job { tag: "ab".repeat(32), wake: Wake::Call(room.clone()), reg: reg.clone() }).is_empty());
        assert!(senders.send(&Job { tag: "ab".repeat(32), wake: Wake::Message, reg }).is_empty());
        let got = seen.lock().unwrap().clone();
        assert_eq!(got.len(), 2);
        let (path, h, body) = &got[0];
        assert_eq!(path, "/3/device/voiptok");
        assert_eq!(h["apns-topic"], "com.soonloop.app.voip");
        assert_eq!(h["apns-push-type"], "voip");
        assert_eq!(serde_json::from_str::<Value>(body).unwrap(), json!({ "r": room }));
        // the provider token is a valid ES256 JWT from this key
        let jwt = h["authorization"].strip_prefix("bearer ").unwrap();
        let parts: Vec<&str> = jwt.split('.').collect();
        let sig = base64::engine::general_purpose::URL_SAFE_NO_PAD.decode(parts[2]).unwrap();
        ring::signature::UnparsedPublicKey::new(&ring::signature::ECDSA_P256_SHA256_FIXED, &public)
            .verify(format!("{}.{}", parts[0], parts[1]).as_bytes(), &sig)
            .expect("ES256 signature");
        let (path, h, body) = &got[1];
        assert_eq!(path, "/3/device/alerttok");
        assert_eq!(h["apns-topic"], "com.soonloop.app");
        assert_eq!(h["apns-push-type"], "alert");
        assert_eq!(h["apns-collapse-id"], "m");
        let v: Value = serde_json::from_str(body).unwrap();
        assert_eq!(v["aps"]["alert"]["body"], "New message");
    }

    #[test]
    fn a_registered_phone_is_woken_once_for_a_burst() {
        let dir = temp_dir("wake");
        let push = Push::start(&dir, &[]);
        let seed = [5u8; 32];
        let device = sc::DeviceKey::from_seed(seed).public();
        let stream = sc::random_32();
        let (_, body) = push.challenge(&json!({ "device_pub": hex::encode(device), "stream": hex::encode(stream) }).to_string());
        let key = open_challenge(seed, &stream, &serde_json::from_str::<Value>(&body).unwrap()["live"]).unwrap();
        push.register(&json!({ "device_pub": hex::encode(device), "proof": hex::encode(key), "fcm": "t", "home": true }).to_string());
        let tag = hex::encode(mailbox_tag(&device));
        let msg = json!({ "seal_id": "a", "bundle": {} }).to_string();
        push.on_item(&tag, &msg);
        push.on_item(&tag, &msg);
        let recent = push.recent.lock().unwrap();
        assert_eq!(recent.len(), 1, "two messages in a burst: one wake-up");
        drop(recent);
        // a phone that is not registered: nothing
        push.on_item(&"cd".repeat(32), &msg);
        assert_eq!(push.recent.lock().unwrap().len(), 1);
        let _ = std::fs::remove_dir_all(dir);
    }
}

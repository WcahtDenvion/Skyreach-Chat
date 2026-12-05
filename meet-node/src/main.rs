//! Denvion Meet node: the meeting media node ("Start a meeting", like a Teams call).
//!
//! Every phone in a meeting sends its camera and microphone once, to the nearest meeting node, over
//! WebRTC (UDP, real time). The node forwards each person's frames to everyone else in the same
//! meeting (an SFU) and nowhere else. The frames are end-to-end encrypted on the phones with the
//! meeting key from the sealed invites, so the node forwards what it cannot open.
//!
//! What the node adds, over one data channel per person (JSON, field "t"):
//! - the roster: everyone's verified identity (from their signed pass), name, host flag, and their
//!   mic / camera / raised-hand state;
//! - who is speaking (from the audio level each phone puts in its packet headers);
//! - reactions and meeting chat (chat stays encrypted: the node relays it unopened);
//! - host controls: remove someone (they can't come back into this meeting), ask everyone to mute,
//!   end the meeting for all.
//!
//! Joining: POST /meet/join {"pass": <seal_core::meet pass>, "offer": <SDP offer>} -> {"ok", "answer"}.
//! The pass must be signed by the identity in it and fresh; a host pass proves its signer made the
//! room. A second join with the same identity replaces the first (a phone rejoining).
//!
//! Environment: MEET_PUBLIC_IP (required), MEET_UDP_PORT (7882), MEET_HTTP (0.0.0.0:7880),
//! MEET_MAX_ROOM (12), MEET_MAX_SKEW (600), MEET_NODE (a name for logs and /meet/health).

use std::collections::{HashMap, HashSet, VecDeque};
use std::io::{ErrorKind, Read};
use std::net::{IpAddr, SocketAddr, UdpSocket};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::mpsc::{self, Receiver, SyncSender, TryRecvError};
use std::sync::{Arc, Weak};
use std::thread;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use serde_json::{json, Value};
use str0m::change::{SdpAnswer, SdpOffer, SdpPendingOffer};
use str0m::channel::{ChannelData, ChannelId};
use str0m::media::{Direction, KeyframeRequest, KeyframeRequestKind, MediaData, MediaKind, Mid, Rid};
use str0m::net::{Protocol, Receive};
use str0m::{Candidate, Event, IceConnectionState, Input, Output, Rtc};

mod protocol;
use protocol::{roster_json, Control};

/// How long a room stays closed after its host ended it (late joiners are told it ended).
const ENDED_FOR: Duration = Duration::from_secs(3600);
/// How long a person whose connection dropped keeps their place (a lift, Wi-Fi to mobile): if their
/// phone's checks get through again within this, they carry on as if nothing happened, and the
/// others never see them leave and come back.
const ICE_GRACE: Duration = Duration::from_secs(10);
/// A person's audio and video arrive a moment apart: wait this long after the last new track before
/// offering them to the others, so one offer carries both (one round trip to see and hear someone,
/// not two).
const NEGOTIATE_DEBOUNCE: Duration = Duration::from_millis(40);

fn log(msg: impl AsRef<str>) {
    let t = SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_secs()).unwrap_or(0);
    eprintln!("{t} {}", msg.as_ref());
}

fn env_or<T: std::str::FromStr>(k: &str, d: T) -> T {
    std::env::var(k).ok().and_then(|v| v.trim().parse().ok()).unwrap_or(d)
}

struct Config {
    public: SocketAddr,
    max_room: usize,
    max_skew: u64,
    node: String,
}

fn main() {
    str0m::crypto::from_feature_flags().install_process_default();
    let ip: IpAddr = std::env::var("MEET_PUBLIC_IP")
        .expect("MEET_PUBLIC_IP is not set (the address phones reach this node on)")
        .parse()
        .expect("MEET_PUBLIC_IP is not an IP address");
    let udp_port: u16 = env_or("MEET_UDP_PORT", 7882);
    let http: String = env_or("MEET_HTTP", "0.0.0.0:7880".to_string());
    let cfg = Arc::new(Config {
        public: SocketAddr::new(ip, udp_port),
        max_room: env_or("MEET_MAX_ROOM", 12),
        max_skew: env_or("MEET_MAX_SKEW", 600),
        node: env_or("MEET_NODE", "meet".to_string()),
    });

    let socket = UdpSocket::bind(("0.0.0.0", udp_port)).unwrap_or_else(|e| panic!("UDP {udp_port}: {e}"));
    let (tx, rx) = mpsc::sync_channel::<Join>(64);
    let stats = Arc::new(Stats::default());
    {
        let (cfg, stats) = (cfg.clone(), stats.clone());
        thread::Builder::new().name("meet-media".into()).spawn(move || run(socket, rx, cfg, stats)).expect("media thread");
    }
    let server = tiny_http::Server::http(&http).unwrap_or_else(|e| panic!("HTTP {http}: {e}"));
    log(format!("{}: media on udp {} (public {}), joins on http://{http}", cfg.node, udp_port, cfg.public));
    for req in server.incoming_requests() {
        let (cfg, tx, stats) = (cfg.clone(), tx.clone(), stats.clone());
        // a join waits for the media thread; never hold up the next request behind it
        thread::spawn(move || serve(req, &cfg, &tx, &stats));
    }
}

#[derive(Default)]
struct Stats {
    rooms: AtomicU64,
    people: AtomicU64,
    /// People per live room (room id hex -> count), for GET /meet/room/<id>.
    occupancy: std::sync::Mutex<HashMap<String, usize>>,
}

fn serve(mut req: tiny_http::Request, cfg: &Config, tx: &SyncSender<Join>, stats: &Stats) {
    let (code, body) = match (req.method(), req.url()) {
        (tiny_http::Method::Get, "/meet/health") => (
            200,
            json!({"ok": true, "node": cfg.node, "rooms": stats.rooms.load(Ordering::Relaxed), "people": stats.people.load(Ordering::Relaxed)}),
        ),
        // Is this meeting still on? Lets the app drop invites to meetings everyone has left.
        (tiny_http::Method::Get, url) if url.starts_with("/meet/room/") => {
            let id = url["/meet/room/".len()..].to_ascii_lowercase();
            if id.len() == 64 && id.bytes().all(|b| b.is_ascii_hexdigit()) {
                let n = stats.occupancy.lock().map(|m| m.get(&id).copied().unwrap_or(0)).unwrap_or(0);
                (200, json!({"ok": true, "live": n > 0, "people": n}))
            } else {
                (400, json!({"ok": false, "error": "bad room id"}))
            }
        }
        (tiny_http::Method::Post, "/meet/join") => {
            let mut raw = String::new();
            match req.as_reader().take(64 * 1024).read_to_string(&mut raw) {
                Ok(_) => join(cfg, tx, &raw),
                Err(_) => (400, json!({"ok": false, "error": "bad body"})),
            }
        }
        _ => (404, json!({"ok": false, "error": "not found"})),
    };
    let resp = tiny_http::Response::from_string(body.to_string())
        .with_status_code(code)
        .with_header(tiny_http::Header::from_bytes(&b"Content-Type"[..], &b"application/json"[..]).unwrap());
    let _ = req.respond(resp);
}

/// A checked join on its way to the media thread, with where to send the answer.
struct Join {
    room: String,
    ident: String,
    name: String,
    host: bool,
    offer: SdpOffer,
    reply: SyncSender<Result<SdpAnswer, String>>,
}

fn join(cfg: &Config, tx: &SyncSender<Join>, raw: &str) -> (u16, Value) {
    let Ok(v) = serde_json::from_str::<Value>(raw) else { return (400, json!({"ok": false, "error": "bad json"})) };
    let pass = v.get("pass").cloned().unwrap_or(Value::Null);
    if pass.to_string().len() > seal_core::meet::MAX_PASS {
        return (400, json!({"ok": false, "error": "pass too big"}));
    }
    let p = match seal_core::meet::check_pass(&pass) {
        Ok(p) => p,
        Err(why) => return (403, json!({"ok": false, "error": why})),
    };
    let now = SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_secs()).unwrap_or(0);
    if p.ts.abs_diff(now) > cfg.max_skew {
        return (403, json!({"ok": false, "error": "pass too old or from the future: check the phone's clock"}));
    }
    let Some(offer) = v.get("offer").and_then(|o| serde_json::from_value::<SdpOffer>(o.clone()).ok()) else {
        return (400, json!({"ok": false, "error": "no SDP offer"}));
    };
    let (reply, answer) = mpsc::sync_channel(1);
    let ident = hex::encode(p.from);
    let name = if p.name.is_empty() { ident[..8].to_string() } else { p.name };
    let j = Join { room: hex::encode(p.room), ident: ident.clone(), name, host: p.host, offer, reply };
    if tx.send(j).is_err() {
        return (503, json!({"ok": false, "error": "media thread down"}));
    }
    match answer.recv_timeout(Duration::from_secs(5)) {
        Ok(Ok(a)) => (200, json!({"ok": true, "answer": a, "identity": ident, "host": p.host})),
        Ok(Err(why)) => (409, json!({"ok": false, "error": why})),
        Err(_) => (503, json!({"ok": false, "error": "media thread busy"})),
    }
}

// ───────────────────────────────── media thread ─────────────────────────────────

#[derive(Default)]
struct Room {
    ended_at: Option<Instant>,
    banned: HashSet<String>,
    speaker: Option<String>,
    empty_since: Option<Instant>,
}

fn run(socket: UdpSocket, rx: Receiver<Join>, cfg: Arc<Config>, stats: Arc<Stats>) {
    let mut clients: Vec<Client> = vec![];
    let mut rooms: HashMap<String, Room> = HashMap::new();
    let mut queue: VecDeque<Propagated> = VecDeque::new();
    let mut buf = vec![0; 2000];
    let mut last_tick = Instant::now();

    loop {
        // People gone: tell their rooms.
        let before = clients.len();
        let mut changed: HashSet<String> = HashSet::new();
        clients.retain(|c| {
            let keep = c.rtc.is_alive();
            if !keep {
                log(format!("{} left {}", short(&c.ident), short(&c.room)));
                changed.insert(c.room.clone());
            }
            keep
        });
        if clients.len() != before {
            for room in changed {
                send_roster(&mut clients, &room);
            }
        }

        // New people.
        loop {
            match rx.try_recv() {
                Ok(j) => admit(j, &mut clients, &mut rooms, &cfg),
                Err(TryRecvError::Empty) => break,
                Err(TryRecvError::Disconnected) => return,
            }
        }

        let mut timeout = Instant::now() + Duration::from_millis(100);
        for c in clients.iter_mut() {
            timeout = timeout.min(poll_until_timeout(c, &mut queue, &socket));
            // Wake for a debounced offer that is still ahead; one already due waits on an answer.
            if let Some(t) = c.negotiate_at.filter(|t| *t > Instant::now()) {
                timeout = timeout.min(t);
            }
        }
        if let Some(p) = queue.pop_front() {
            propagate(p, &mut clients, &mut rooms);
            continue;
        }

        // Every 300 ms: who is speaking; rooms that emptied or ended long ago.
        if last_tick.elapsed() >= Duration::from_millis(300) {
            last_tick = Instant::now();
            tick(&mut clients, &mut rooms, &stats);
        }

        let wait = timeout.saturating_duration_since(Instant::now()).max(Duration::from_millis(1));
        let _ = socket.set_read_timeout(Some(wait));
        if let Some(input) = read_socket(&socket, &mut buf, cfg.public) {
            if let Some(c) = clients.iter_mut().find(|c| c.rtc.accepts(&input)) {
                c.handle_input(input);
            }
        }
        let now = Instant::now();
        for c in &mut clients {
            c.handle_input(Input::Timeout(now));
        }
    }
}

fn short(hex: &str) -> &str {
    &hex[..hex.len().min(10)]
}

fn admit(j: Join, clients: &mut Vec<Client>, rooms: &mut HashMap<String, Room>, cfg: &Config) {
    let room = rooms.entry(j.room.clone()).or_default();
    if room.ended_at.is_some() {
        let _ = j.reply.send(Err("this meeting has ended".into()));
        return;
    }
    if room.banned.contains(&j.ident) {
        let _ = j.reply.send(Err("the host removed you from this meeting".into()));
        return;
    }
    // The same person again (a phone rejoining): the new connection takes over.
    for c in clients.iter_mut().filter(|c| c.room == j.room && c.ident == j.ident) {
        c.rtc.disconnect();
    }
    let present = clients.iter().filter(|c| c.room == j.room && c.ident != j.ident && c.rtc.is_alive()).count();
    if present >= cfg.max_room {
        let _ = j.reply.send(Err(format!("this meeting is full ({} people)", cfg.max_room)));
        return;
    }
    let mut rtc = Rtc::builder().build(Instant::now());
    match Candidate::host(cfg.public, "udp") {
        Ok(cand) => {
            rtc.add_local_candidate(cand);
        }
        Err(e) => {
            let _ = j.reply.send(Err(format!("candidate: {e:?}")));
            return;
        }
    }
    let answer = match rtc.sdp_api().accept_offer(j.offer) {
        Ok(a) => a,
        Err(e) => {
            let _ = j.reply.send(Err(format!("offer refused: {e:?}")));
            return;
        }
    };
    let mut client = Client::new(rtc, j.room.clone(), j.ident.clone(), j.name, j.host);
    // Everything already being sent in this room goes to the newcomer as well.
    for track in clients.iter().filter(|c| c.room == j.room && c.rtc.is_alive()).flat_map(|c| c.tracks_in.iter()) {
        client.handle_track_open(Arc::downgrade(&track.id));
    }
    room.empty_since = None;
    log(format!("{} joined {} as {}{}", short(&j.ident), short(&j.room), client.name, if j.host { " (host)" } else { "" }));
    clients.push(client);
    let _ = j.reply.send(Ok(answer));
    send_roster(clients, &j.room);
    if let Some(s) = rooms.get(&j.room).and_then(|r| r.speaker.clone()) {
        if let Some(c) = clients.last_mut() {
            c.say(json!({"t": "speaker", "id": s}));
        }
    }
}

fn send_roster(clients: &mut [Client], room: &str) {
    let people: Vec<Value> = clients
        .iter()
        .filter(|c| c.room == room && c.rtc.is_alive())
        .map(|c| json!({"id": c.ident, "name": c.name, "host": c.host, "mic": c.mic, "cam": c.cam, "hand": c.hand, "share": c.share}))
        .collect();
    for c in clients.iter_mut().filter(|c| c.room == room && c.rtc.is_alive()) {
        let msg = roster_json(&c.ident, &people);
        c.say(msg);
    }
}

fn tick(clients: &mut [Client], rooms: &mut HashMap<String, Room>, stats: &Stats) {
    let now = Instant::now();
    let mut live_rooms: HashMap<String, usize> = HashMap::new();
    for c in clients.iter().filter(|c| c.rtc.is_alive()) {
        *live_rooms.entry(c.room.clone()).or_default() += 1;
    }
    // Connections lost for longer than the grace period: out (the roster is sent next round).
    for c in clients.iter_mut().filter(|c| c.ice_lost_at.is_some_and(|t| t.elapsed() >= ICE_GRACE)) {
        log(format!("{} lost its connection for {} s in {}", short(&c.ident), ICE_GRACE.as_secs(), short(&c.room)));
        c.rtc.disconnect();
    }
    for (id, room) in rooms.iter_mut() {
        // The loudest person who spoke in the last 0.8 s, if anyone did.
        let loudest = clients
            .iter()
            .filter(|c| &c.room == id && c.rtc.is_alive() && c.mic && c.loud_at.is_some_and(|t| t.elapsed() < Duration::from_millis(800)))
            .max_by(|a, b| a.level.total_cmp(&b.level))
            .map(|c| c.ident.clone());
        if loudest.is_some() && loudest != room.speaker {
            room.speaker = loudest.clone();
            for c in clients.iter_mut().filter(|c| &c.room == id) {
                c.say(json!({"t": "speaker", "id": loudest}));
            }
        }
        if live_rooms.contains_key(id) {
            room.empty_since = None;
        } else if room.empty_since.is_none() {
            room.empty_since = Some(now);
        }
    }
    rooms.retain(|_, r| match (r.ended_at, r.empty_since) {
        (Some(t), _) => t.elapsed() < ENDED_FOR,
        (None, Some(t)) => t.elapsed() < Duration::from_secs(600) || !r.banned.is_empty() && t.elapsed() < ENDED_FOR,
        (None, None) => true,
    });
    stats.rooms.store(live_rooms.len() as u64, Ordering::Relaxed);
    if let Ok(mut m) = stats.occupancy.lock() {
        *m = live_rooms.clone();
    }
    stats.people.store(live_rooms.values().sum::<usize>() as u64, Ordering::Relaxed);
}

fn poll_until_timeout(c: &mut Client, queue: &mut VecDeque<Propagated>, socket: &UdpSocket) -> Instant {
    loop {
        if !c.rtc.is_alive() {
            return Instant::now();
        }
        match c.poll_output(socket) {
            Propagated::Timeout(t) => return t,
            p => queue.push_back(p),
        }
    }
}

fn propagate(p: Propagated, clients: &mut [Client], rooms: &mut HashMap<String, Room>) {
    let Some(origin) = p.client_id() else { return };
    let Some(room) = clients.iter().find(|c| c.id == origin).map(|c| c.room.clone()) else { return };
    if let Propagated::Control(_, ctl) = p {
        control(origin, &room, ctl, clients, rooms);
        return;
    }
    for c in clients.iter_mut().filter(|c| c.id != origin && c.room == room) {
        match &p {
            Propagated::TrackOpen(_, t) => c.handle_track_open(t.clone()),
            Propagated::MediaData(_, data) => c.handle_media_data_out(origin, data),
            Propagated::KeyframeRequest(_, req, src, mid_in) => {
                if *src == c.id {
                    c.handle_keyframe_request(*req, *mid_in)
                }
            }
            _ => {}
        }
    }
}

/// A message a person sent on their data channel that concerns the others.
fn control(origin: ClientId, room: &str, ctl: Control, clients: &mut [Client], rooms: &mut HashMap<String, Room>) {
    let Some(from) = clients.iter().find(|c| c.id == origin) else { return };
    let (from_id, from_name, from_host) = (from.ident.clone(), from.name.clone(), from.host);
    match ctl {
        Control::State => send_roster(clients, room),
        Control::Relay(mut v) => {
            v["from"] = json!(from_id);
            for c in clients.iter_mut().filter(|c| c.room == room && c.id != origin) {
                c.say(v.clone());
            }
        }
        Control::Remove(target) if from_host => {
            if let Some(r) = rooms.get_mut(room) {
                r.banned.insert(target.clone());
            }
            for c in clients.iter_mut().filter(|c| c.room == room && c.ident == target) {
                c.say(json!({"t": "removed", "by": from_name}));
                c.close_after_flush = true;
            }
            log(format!("{} removed {} from {}", short(&from_id), short(&target), short(room)));
        }
        Control::MuteAll if from_host => {
            for c in clients.iter_mut().filter(|c| c.room == room && c.id != origin) {
                c.say(json!({"t": "please_mute", "by": from_name}));
            }
        }
        Control::End if from_host => {
            if let Some(r) = rooms.get_mut(room) {
                r.ended_at = Some(Instant::now());
            }
            for c in clients.iter_mut().filter(|c| c.room == room) {
                c.say(json!({"t": "ended", "by": from_name}));
                c.close_after_flush = true;
            }
            log(format!("{} ended {}", short(&from_id), short(room)));
        }
        _ => {} // a host-only control from someone who isn't the host: ignored
    }
}

fn read_socket<'a>(socket: &UdpSocket, buf: &'a mut Vec<u8>, public: SocketAddr) -> Option<Input<'a>> {
    buf.resize(2000, 0);
    match socket.recv_from(buf) {
        Ok((n, source)) => {
            buf.truncate(n);
            let contents = buf.as_slice().try_into().ok()?;
            // The destination is the address phones were given (the host candidate), whatever
            // interface the packet came in on.
            Some(Input::Receive(Instant::now(), Receive { proto: Protocol::Udp, source, destination: public, contents }))
        }
        Err(e) => match e.kind() {
            ErrorKind::WouldBlock | ErrorKind::TimedOut => None,
            _ => {
                log(format!("udp read: {e}"));
                None
            }
        },
    }
}

// ───────────────────────────────── one person ─────────────────────────────────

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct ClientId(u64);

#[derive(Debug)]
struct TrackIn {
    origin: ClientId,
    mid: Mid,
    kind: MediaKind,
    /// The sender's identity: the stream id the others see, so they know whose tile it is.
    ident: String,
    /// The sender's own name for the track ("mic", "camera", "share"): the forwarded track is
    /// named "<this>-<sender id first 10>", so a phone can tell a host's shared content from
    /// their camera.
    track_id: String,
}

#[derive(Debug)]
struct TrackInEntry {
    id: Arc<TrackIn>,
    last_keyframe_request: Option<Instant>,
}

#[derive(Debug)]
struct TrackOut {
    track_in: Weak<TrackIn>,
    state: TrackOutState,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum TrackOutState {
    ToOpen,
    Negotiating(Mid),
    Open(Mid),
    ToStop(Mid),
    NegotiatingStop(Mid),
}

impl TrackOut {
    fn mid(&self) -> Option<Mid> {
        match self.state {
            TrackOutState::ToOpen => None,
            TrackOutState::Negotiating(m) | TrackOutState::Open(m) | TrackOutState::ToStop(m) | TrackOutState::NegotiatingStop(m) => Some(m),
        }
    }
}

struct Client {
    id: ClientId,
    room: String,
    ident: String,
    name: String,
    host: bool,
    rtc: Rtc,
    pending: Option<SdpPendingOffer>,
    cid: Option<ChannelId>,
    tracks_in: Vec<TrackInEntry>,
    tracks_out: Vec<TrackOut>,
    chosen_rid: Option<Rid>,
    mic: bool,
    cam: bool,
    hand: bool,
    /// What the host is presenting ("", "photo", "video", "doc", "screen"); always "" for others.
    share: String,
    /// Smoothed audio level, dBov (-127 silent .. 0 loudest), and when it last showed speech.
    level: f32,
    loud_at: Option<Instant>,
    /// Data channel messages waiting for the channel to open (or to be sent this round).
    outbox: VecDeque<String>,
    close_after_flush: bool,
    /// When the connection was lost (ICE disconnected), if it hasn't come back yet.
    ice_lost_at: Option<Instant>,
    /// What has been logged once already for this person (first media in, first forward, why not).
    noted: HashSet<String>,
    /// Offer new tracks to this person no earlier than this (NEGOTIATE_DEBOUNCE after the last one).
    negotiate_at: Option<Instant>,
}

impl Client {
    fn new(rtc: Rtc, room: String, ident: String, name: String, host: bool) -> Client {
        static NEXT: AtomicU64 = AtomicU64::new(1);
        Client {
            id: ClientId(NEXT.fetch_add(1, Ordering::SeqCst)),
            room,
            ident,
            name,
            host,
            rtc,
            pending: None,
            cid: None,
            tracks_in: vec![],
            tracks_out: vec![],
            chosen_rid: None,
            mic: true,
            cam: true,
            hand: false,
            share: String::new(),
            level: -127.0,
            loud_at: None,
            outbox: VecDeque::new(),
            close_after_flush: false,
            ice_lost_at: None,
            noted: HashSet::new(),
            negotiate_at: None,
        }
    }

    /// Log `what` once per person (`key` says which kind of event it is).
    fn note(&mut self, key: String, what: impl FnOnce() -> String) {
        if self.noted.len() < 200 && self.noted.insert(key) {
            log(format!("{} {}", short(&self.ident), what()));
        }
    }

    fn say(&mut self, v: Value) {
        if self.outbox.len() < 256 {
            self.outbox.push_back(v.to_string());
        }
    }

    fn handle_input(&mut self, input: Input) {
        if self.rtc.is_alive() && self.rtc.handle_input(input).is_err() {
            self.rtc.disconnect();
        }
    }

    fn flush(&mut self) {
        let Some(mut ch) = self.cid.and_then(|id| self.rtc.channel(id)) else { return };
        while let Some(m) = self.outbox.pop_front() {
            if ch.write(false, m.as_bytes()).is_err() {
                break;
            }
        }
        if self.close_after_flush && self.outbox.is_empty() {
            self.rtc.disconnect();
        }
    }

    fn poll_output(&mut self, socket: &UdpSocket) -> Propagated {
        if !self.rtc.is_alive() {
            return Propagated::Noop;
        }
        if !self.outbox.is_empty() {
            self.flush();
            if !self.rtc.is_alive() {
                return Propagated::Noop;
            }
        }
        if self.negotiate_if_needed() {
            return Propagated::Noop;
        }
        match self.rtc.poll_output() {
            Ok(Output::Transmit(t)) => {
                let _ = socket.send_to(&t.contents, t.destination);
                Propagated::Noop
            }
            Ok(Output::Timeout(t)) => Propagated::Timeout(t),
            Ok(Output::Event(e)) => match e {
                // A dropped connection keeps its place for ICE_GRACE (tick() ends it after that).
                Event::IceConnectionStateChange(IceConnectionState::Disconnected) => {
                    self.ice_lost_at.get_or_insert_with(Instant::now);
                    Propagated::Noop
                }
                Event::IceConnectionStateChange(IceConnectionState::Connected | IceConnectionState::Completed) => {
                    if let Some(t) = self.ice_lost_at.take() {
                        log(format!("{} back after {:.1} s in {}", short(&self.ident), t.elapsed().as_secs_f32(), short(&self.room)));
                    }
                    Propagated::Noop
                }
                Event::MediaAdded(e) => self.handle_media_added(e.mid, e.kind),
                Event::MediaData(d) => self.handle_media_data_in(d),
                Event::KeyframeRequest(r) => self.handle_incoming_keyframe_req(r),
                Event::ChannelOpen(cid, label) => {
                    log(format!("{} data channel open ({label})", short(&self.ident)));
                    self.cid = Some(cid);
                    Propagated::Noop
                }
                Event::ChannelData(d) => self.handle_channel_data(d),
                _ => Propagated::Noop,
            },
            Err(_) => {
                self.rtc.disconnect();
                Propagated::Noop
            }
        }
    }

    fn handle_media_added(&mut self, mid: Mid, kind: MediaKind) -> Propagated {
        let track_id = self.rtc.media(mid).map(|m| m.track_id().to_string()).unwrap_or_default();
        log(format!("{} sends {kind:?} on mid {mid} (track {track_id:?})", short(&self.ident)));
        let entry = TrackInEntry {
            id: Arc::new(TrackIn { origin: self.id, mid, kind, ident: self.ident.clone(), track_id }),
            last_keyframe_request: None,
        };
        let weak = Arc::downgrade(&entry.id);
        self.tracks_in.push(entry);
        Propagated::TrackOpen(self.id, weak)
    }

    fn handle_media_data_in(&mut self, data: MediaData) -> Propagated {
        self.note(format!("in-{}", data.mid), || format!("first media in on mid {} pt {} rid {:?}", data.mid, data.pt, data.rid));
        if let Some(lvl) = data.ext_vals.audio_level {
            // RFC 6464: -lvl dBov. Fast attack, slow release.
            let l = f32::from(lvl);
            self.level = if l > self.level { 0.5 * self.level + 0.5 * l } else { 0.9 * self.level + 0.1 * l };
            if l > -45.0 {
                self.loud_at = Some(Instant::now());
            }
        }
        if !data.contiguous {
            self.request_keyframe_throttled(data.mid, data.rid, KeyframeRequestKind::Fir);
        }
        Propagated::MediaData(self.id, data)
    }

    fn request_keyframe_throttled(&mut self, mid: Mid, rid: Option<Rid>, kind: KeyframeRequestKind) {
        let Some(entry) = self.tracks_in.iter_mut().find(|t| t.id.mid == mid) else { return };
        if entry.last_keyframe_request.is_some_and(|t| t.elapsed() < Duration::from_secs(1)) {
            return;
        }
        let Some(mut writer) = self.rtc.writer(mid) else { return };
        let _ = writer.request_keyframe(rid, kind);
        entry.last_keyframe_request = Some(Instant::now());
    }

    fn handle_incoming_keyframe_req(&self, mut req: KeyframeRequest) -> Propagated {
        let Some(out) = self.tracks_out.iter().find(|t| t.mid() == Some(req.mid)) else { return Propagated::Noop };
        let Some(t) = out.track_in.upgrade() else { return Propagated::Noop };
        req.rid = self.chosen_rid;
        Propagated::KeyframeRequest(self.id, req, t.origin, t.mid)
    }

    fn negotiate_if_needed(&mut self) -> bool {
        if self.cid.is_none() || self.pending.is_some() {
            return false;
        }
        if self.negotiate_at.is_some_and(|t| Instant::now() < t) {
            return false;
        }
        for t in &mut self.tracks_out {
            if let TrackOutState::Open(m) = t.state {
                if t.track_in.upgrade().is_none() {
                    t.state = TrackOutState::ToStop(m);
                }
            }
        }
        let mut change = self.rtc.sdp_api();
        for t in &mut self.tracks_out {
            match t.state {
                TrackOutState::ToOpen => {
                    if let Some(tin) = t.track_in.upgrade() {
                        // stream id = whose track this is: the phone puts it on that person's tile
                        let name = format!("{}-{}", tin.track_id, short(&tin.ident));
                        let mid = change.add_media(tin.kind, Direction::SendOnly, Some(tin.ident.clone()), Some(name), None);
                        t.state = TrackOutState::Negotiating(mid);
                    }
                }
                TrackOutState::ToStop(mid) => {
                    change.stop_media(mid);
                    t.state = TrackOutState::NegotiatingStop(mid);
                }
                _ => {}
            }
        }
        if !change.has_changes() {
            return false;
        }
        let Some((offer, pending)) = change.apply() else { return false };
        let Some(mut ch) = self.cid.and_then(|id| self.rtc.channel(id)) else { return false };
        let json = serde_json::to_string(&offer).unwrap_or_default();
        if let Err(e) = ch.write(false, json.as_bytes()) {
            log(format!("{} offer not sent: {e:?}", short(&self.ident)));
            return false;
        }
        let (adding, stopping) = self.tracks_out.iter().fold((0, 0), |(a, s), t| match t.state {
            TrackOutState::Negotiating(_) => (a + 1, s),
            TrackOutState::NegotiatingStop(_) => (a, s + 1),
            _ => (a, s),
        });
        log(format!("{} offer sent ({} bytes): adding {adding}, stopping {stopping}", short(&self.ident), json.len()));
        self.pending = Some(pending);
        self.negotiate_at = None;
        true
    }

    fn handle_channel_data(&mut self, d: ChannelData) -> Propagated {
        let v = match serde_json::from_slice::<Value>(&d.data) {
            Ok(v) => v,
            Err(e) => {
                let head = String::from_utf8_lossy(&d.data[..d.data.len().min(60)]).to_string();
                log(format!("{} unreadable channel message ({} bytes, binary={}): {e}; starts {head:?}", short(&self.ident), d.data.len(), d.binary));
                return Propagated::Noop;
            }
        };
        if v.get("t").is_some() {
            return match Control::parse(&v) {
                Some(Control::StateOf { mic, cam, hand, share }) => {
                    self.mic = mic;
                    self.cam = cam;
                    self.hand = hand;
                    // Presenting is the host's: anyone else's claim is ignored.
                    self.share = if self.host { share } else { String::new() };
                    Propagated::Control(self.id, Control::State)
                }
                Some(ctl) => Propagated::Control(self.id, ctl),
                None => Propagated::Noop,
            };
        }
        match v.get("type").and_then(Value::as_str) {
            Some("offer") => match serde_json::from_value::<SdpOffer>(v) {
                Ok(offer) => self.handle_offer(offer),
                Err(e) => log(format!("{} offer unreadable: {e}", short(&self.ident))),
            },
            Some("answer") => match serde_json::from_value::<SdpAnswer>(v) {
                Ok(answer) => self.handle_answer(answer),
                Err(e) => log(format!("{} answer unreadable: {e}", short(&self.ident))),
            },
            other => log(format!("{} channel message without t or a known type ({other:?}, {} bytes)", short(&self.ident), d.data.len())),
        }
        Propagated::Noop
    }

    fn handle_offer(&mut self, offer: SdpOffer) {
        let answer = match self.rtc.sdp_api().accept_offer(offer) {
            Ok(a) => a,
            Err(e) => {
                log(format!("{} offer refused, disconnecting: {e:?}", short(&self.ident)));
                self.rtc.disconnect();
                return;
            }
        };
        log(format!("{} offer accepted (pending own offer: {})", short(&self.ident), self.pending.is_some()));
        for t in &mut self.tracks_out {
            match t.state {
                TrackOutState::Negotiating(_) => t.state = TrackOutState::ToOpen,
                TrackOutState::NegotiatingStop(m) => t.state = TrackOutState::ToStop(m),
                _ => {}
            }
        }
        if let Some(mut ch) = self.cid.and_then(|id| self.rtc.channel(id)) {
            let _ = ch.write(false, serde_json::to_string(&answer).unwrap_or_default().as_bytes());
        }
    }

    fn handle_answer(&mut self, answer: SdpAnswer) {
        let Some(pending) = self.pending.take() else {
            log(format!("{} answer with no offer of mine pending: ignored", short(&self.ident)));
            return;
        };
        {
            if let Err(e) = self.rtc.sdp_api().accept_answer(pending, answer) {
                log(format!("{} answer refused, disconnecting: {e:?}", short(&self.ident)));
                self.rtc.disconnect();
                return;
            }
            for t in &mut self.tracks_out {
                if let TrackOutState::Negotiating(m) = t.state {
                    t.state = TrackOutState::Open(m);
                }
            }
            self.tracks_out.retain(|t| !matches!(t.state, TrackOutState::NegotiatingStop(_)));
            let open: Vec<String> = self.tracks_out.iter().filter_map(|t| match t.state {
                TrackOutState::Open(m) => Some(m.to_string()),
                _ => None,
            }).collect();
            log(format!("{} answer accepted: sending on mids [{}]", short(&self.ident), open.join(",")));
        }
    }

    fn handle_track_open(&mut self, track_in: Weak<TrackIn>) {
        self.tracks_out.push(TrackOut { track_in, state: TrackOutState::ToOpen });
        self.negotiate_at = Some(Instant::now() + NEGOTIATE_DEBOUNCE);
    }

    fn handle_media_data_out(&mut self, origin: ClientId, data: &MediaData) {
        let src = format!("{}/{}", origin.0, data.mid);
        let Some(out) = self
            .tracks_out
            .iter()
            .find(|o| o.track_in.upgrade().is_some_and(|i| i.origin == origin && i.mid == data.mid))
        else {
            self.note(format!("x-notrack-{src}"), || format!("drops media from {src}: no outgoing track for it"));
            return;
        };
        let state = out.state;
        let Some(mid) = out.mid() else {
            self.note(format!("x-unneg-{src}"), || format!("drops media from {src}: its track is not negotiated yet ({state:?})"));
            return;
        };
        // Simulcast: until per-viewer layer choice lands, the top layer (or the only one).
        if data.rid.is_some() && data.rid != Some("h".into()) {
            let rid = data.rid;
            self.note(format!("x-rid-{src}-{rid:?}"), || format!("skips simulcast layer {rid:?} from {src}"));
            return;
        }
        if self.chosen_rid != data.rid {
            self.chosen_rid = data.rid;
        }
        let Some(writer) = self.rtc.writer(mid) else {
            self.note(format!("x-nowriter-{src}"), || format!("drops media from {src}: no writer on mid {mid} ({state:?})"));
            return;
        };
        let Some(pt) = writer.match_params(data.params) else {
            let params = data.params;
            self.note(format!("x-nopt-{src}"), || format!("drops media from {src}: no payload type on mid {mid} matches {params:?}"));
            return;
        };
        if let Err(e) = writer.write(pt, data.network_time, data.time, data.data.clone()) {
            log(format!("{} write on mid {mid} failed, disconnecting: {e:?}", short(&self.ident)));
            self.rtc.disconnect();
            return;
        }
        self.note(format!("ok-{src}"), || format!("first media forwarded from {src} on mid {mid} pt {pt}"));
    }

    fn handle_keyframe_request(&mut self, req: KeyframeRequest, mid_in: Mid) {
        if !self.tracks_in.iter().any(|i| i.id.mid == mid_in) {
            return;
        }
        if let Some(mut writer) = self.rtc.writer(mid_in) {
            let _ = writer.request_keyframe(req.rid, req.kind);
        }
    }
}

#[allow(clippy::large_enum_variant)]
enum Propagated {
    Noop,
    Timeout(Instant),
    TrackOpen(ClientId, Weak<TrackIn>),
    MediaData(ClientId, MediaData),
    KeyframeRequest(ClientId, KeyframeRequest, ClientId, Mid),
    Control(ClientId, Control),
}

impl Propagated {
    fn client_id(&self) -> Option<ClientId> {
        match self {
            Propagated::TrackOpen(c, _) | Propagated::MediaData(c, _) | Propagated::KeyframeRequest(c, _, _, _) | Propagated::Control(c, _) => Some(*c),
            _ => None,
        }
    }
}

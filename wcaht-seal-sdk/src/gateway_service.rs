//! Seal gateway service (DSCP-2). Holds encrypted key-share envelopes and releases
//! them ONLY after the seal is finalised — the strict-release rule, as a real HTTP
//! service (one of the 3+ independent gateways a t-of-n seal is split across).
//!
//! Wire contract:
//!   POST /deposit                     body = KeyShareEnvelope JSON     → 200
//!   POST /finalize/<hex seal_id>      (the gateway observed L1 finality) → 200
//!        optional body { signed_leaf, sender_id_pub } installs the seal's timelock window,
//!        taken from the SIGNED leaf — a bare {reveal_at,destroy_at} is refused
//!   GET  /release/<hex seal_id>       → [KeyShareEnvelope]  (425 if not finalised yet)

use std::{
    collections::{HashMap, HashSet},
    sync::{Arc, Mutex},
    time::{Duration, SystemTime, UNIX_EPOCH},
};

use anyhow::{anyhow, Result};
use seal_core::{batch_shard_for_seal_id, verify_seal_inclusion, KeyShareEnvelope, SealProof, SignedLeaf};
use serde_json::Value;

#[derive(Default)]
struct GwStore {
    shares: HashMap<String, Vec<KeyShareEnvelope>>, // seal_id hex -> held shares
    finalised: HashSet<String>,
    /// Seals independently proven against a confirmed WCAHT batch-root transaction. In
    /// strict production mode this, not the caller-controlled `/finalize` endpoint, is the
    /// authority that permits key-share release.
    chain_verified: HashSet<String>,
    // Optional timelock window per seal (unix secs, 0 = none). The gateway withholds the key
    // share BEFORE reveal_at and drops it AFTER destroy_at — so the recipient physically cannot
    // reconstruct the key outside the window. This is what makes timelock/self-destruct
    // cryptographic (key-level), not a client-side "please delete" policy.
    windows: HashMap<String, (i64, i64)>,
    /// Chain-time floor from the verified leaf: the slot the chain must have FINALISED past
    /// before this seal's share may be released. Wall-clock windows depend on somebody's
    /// system clock; this one depends on the chain having actually advanced.
    floors: HashMap<String, u64>,
    /// seal_id hex -> (anchor tx signature, slot). Served so a recipient can fetch the anchor
    /// and verify it against its OWN leaf, rather than taking this gateway's word for anything.
    anchors: HashMap<String, (String, u64)>,
    /// Where held seals are saved (`WCAHT_GATEWAY_DATA`). `None` keeps everything in memory only
    /// (tests, demos). With it set, a restart or host reboot no longer loses unopened messages,
    /// and a seal's timelock window survives too, so a restart cannot release a share early.
    data_dir: Option<std::path::PathBuf>,
}

/// Everything a gateway knows about one seal, as saved on disk (`seals/<ab>/<seal_id>.json`).
#[derive(serde::Serialize, serde::Deserialize, Default)]
struct SealRecord {
    shares: Vec<KeyShareEnvelope>,
    #[serde(default)]
    finalised: bool,
    #[serde(default)]
    chain_verified: bool,
    #[serde(default)]
    window: Option<(i64, i64)>,
    #[serde(default)]
    floor: Option<u64>,
    #[serde(default)]
    anchor: Option<(String, u64)>,
}

impl GwStore {
    fn record_path(dir: &std::path::Path, sid: &str) -> std::path::PathBuf {
        dir.join("seals").join(&sid[..2]).join(format!("{sid}.json"))
    }

    /// Save this seal's current state, or delete its file once no share is held any more.
    ///
    /// Only seals with held shares are kept on disk: a window or floor for a seal with no share
    /// can never release anything, and keeping it would let anyone grow the disk with
    /// self-signed leaves for made-up seal ids. Deleting the file when the shares go is also what
    /// makes self-destruct real on disk, not just in memory.
    fn persist(&self, sid: &str) {
        let Some(dir) = self.data_dir.as_deref() else { return };
        if !crate::durable::valid_seal_id_hex(sid) {
            return;
        }
        let path = Self::record_path(dir, sid);
        let shares = self.shares.get(sid).cloned().unwrap_or_default();
        let result = if shares.is_empty() {
            crate::durable::remove_if_exists(&path)
        } else {
            let record = SealRecord {
                shares,
                finalised: self.finalised.contains(sid),
                chain_verified: self.chain_verified.contains(sid),
                window: self.windows.get(sid).copied(),
                floor: self.floors.get(sid).copied(),
                anchor: self.anchors.get(sid).cloned(),
            };
            match serde_json::to_vec(&record) {
                Ok(bytes) => crate::durable::write_atomic(&path, &bytes),
                Err(e) => Err(std::io::Error::new(std::io::ErrorKind::Other, e)),
            }
        };
        if let Err(e) = result {
            eprintln!("gateway: could not save seal {}: {e}", &sid[..12]);
        }
    }

    /// Load every saved seal from `dir`. Unreadable or foreign files are skipped and reported.
    fn load(dir: std::path::PathBuf) -> Self {
        let mut store = GwStore {
            data_dir: Some(dir.clone()),
            ..GwStore::default()
        };
        let Ok(buckets) = std::fs::read_dir(dir.join("seals")) else {
            return store;
        };
        for bucket in buckets.flatten() {
            let Ok(files) = std::fs::read_dir(bucket.path()) else { continue };
            for file in files.flatten() {
                let path = file.path();
                if path.extension().and_then(|e| e.to_str()) != Some("json") {
                    continue;
                }
                let Some(sid) = path.file_stem().and_then(|s| s.to_str()).map(str::to_string) else {
                    continue;
                };
                if !crate::durable::valid_seal_id_hex(&sid) {
                    continue;
                }
                let record: SealRecord = match std::fs::read(&path)
                    .map_err(|e| e.to_string())
                    .and_then(|b| serde_json::from_slice(&b).map_err(|e| e.to_string()))
                {
                    Ok(record) => record,
                    Err(e) => {
                        eprintln!("gateway: skipping unreadable seal file {}: {e}", path.display());
                        continue;
                    }
                };
                if record.shares.is_empty() {
                    continue;
                }
                if record.finalised {
                    store.finalised.insert(sid.clone());
                }
                if record.chain_verified {
                    store.chain_verified.insert(sid.clone());
                }
                if let Some(w) = record.window {
                    store.windows.insert(sid.clone(), w);
                }
                if let Some(f) = record.floor {
                    store.floors.insert(sid.clone(), f);
                }
                if let Some(a) = record.anchor {
                    store.anchors.insert(sid.clone(), a);
                }
                store.shares.insert(sid, record.shares);
            }
        }
        store
    }
}

/// Extract a timelock window from a `{signed_leaf, sender_id_pub}` body, but only if the leaf
/// really is the sender's and really is this seal's.
///
/// `Ok(None)` = the body carried no leaf (legacy/no-window finalise). `Err` = it carried
/// something that failed verification, which we refuse rather than silently ignore.
fn verify_window(body: &str, sid_hex: &str, store: &Arc<Mutex<GwStore>>) -> Result<Option<(i64, i64)>, String> {
    let Ok(v) = serde_json::from_str::<Value>(body) else {
        return Err("unparseable finalize body".into());
    };
    // A bare {reveal_at, destroy_at} is the forgeable shape, so it is IGNORED — but not
    // rejected. Older clients still send it, and failing the whole finalise would leave their
    // messages permanently unopenable. Dropping just the window is safe: the timelock lives in
    // the signed leaf and is enforced by the protocol core regardless of what a gateway thinks.
    if v.get("signed_leaf").is_none() {
        if v.get("reveal_at").is_some() || v.get("destroy_at").is_some() {
            eprintln!("gateway: ignoring an unsigned timelock window (client predates signed leaves)");
        }
        return Ok(None);
    }
    let leaf: SignedLeaf =
        serde_json::from_value(v["signed_leaf"].clone()).map_err(|e| format!("bad signed_leaf: {e}"))?;
    let sender_pub: [u8; 32] = v
        .get("sender_id_pub")
        .and_then(Value::as_str)
        .and_then(|s| hex::decode(s).ok())
        .and_then(|b| b.try_into().ok())
        .ok_or_else(|| "missing sender_id_pub".to_string())?;

    // the leaf must be for the seal named in the path
    if hex::encode(leaf.leaf.seal_id) != sid_hex {
        return Err("signed leaf is for a different seal".into());
    }
    // the pubkey must be the one the leaf commits to, and the signature must verify over it
    if seal_core::identity_commitment(&sender_pub) != leaf.leaf.sender_identity_commitment {
        return Err("sender_id_pub does not match the leaf's identity commitment".into());
    }
    let sig: [u8; 64] = leaf
        .sender_signature
        .as_slice()
        .try_into()
        .map_err(|_| "malformed sender signature".to_string())?;
    if !seal_crypto::verify_sig(&sender_pub, &leaf.leaf.canonical_bytes(), &sig) {
        return Err("invalid sender signature on the leaf".into());
    }
    // and it must be the SAME leaf our shares were issued against, so a valid leaf from
    // elsewhere cannot be pointed at this seal's shares
    {
        let s = store.lock().unwrap();
        if let Some(held) = s.shares.get(sid_hex) {
            let want = leaf.leaf.leaf_hash();
            if held.iter().any(|e| e.leaf_hash != want) {
                return Err("leaf does not match the shares held for this seal".into());
            }
        }
    }
    store
        .lock()
        .unwrap()
        .floors
        .insert(sid_hex.to_string(), leaf.leaf.not_before_finalized_slot);
    Ok(Some((
        leaf.leaf.reveal_at_unix as i64,
        leaf.leaf.destroy_at_unix as i64,
    )))
}

struct StrictChainGate {
    /// Legacy proof sources kept during the :9300 migration.
    batcher_bases: Vec<String>,
    /// Batcher hosts without ports. A seal's fixed shard selects `shard_base_port + shard`;
    /// rotating this host list distributes canonical ownership and preserves ordered failover.
    shard_hosts: Vec<String>,
    shard_base_port: u16,
    expected_sponsor: String,
    rpcs: Arc<crate::WcahtRpcPool>,
    http: reqwest::blocking::Client,
}

impl StrictChainGate {
    fn new(
        batcher_bases: Vec<String>,
        shard_hosts: Vec<String>,
        shard_base_port: u16,
        rpcs: Arc<crate::WcahtRpcPool>,
        expected_sponsor: String,
    ) -> Self {
        Self {
            batcher_bases,
            shard_hosts,
            shard_base_port,
            expected_sponsor,
            rpcs,
            http: reqwest::blocking::Client::builder()
                .timeout(Duration::from_secs(10))
                .build()
                .expect("gateway chain-gate client"),
        }
    }

    fn proof_sources(&self, seal_id: &[u8; 32]) -> Vec<String> {
        let shard = batch_shard_for_seal_id(seal_id) as usize;
        let port = self.shard_base_port + shard as u16;
        let mut out = Vec::new();
        if !self.shard_hosts.is_empty() {
            let first = shard % self.shard_hosts.len();
            for offset in 0..self.shard_hosts.len() {
                out.push(format!(
                    "{}:{port}",
                    self.shard_hosts[(first + offset) % self.shard_hosts.len()]
                ));
            }
        }
        for base in &self.batcher_bases {
            if !out.iter().any(|known| known == base) {
                out.push(base.clone());
            }
        }
        out
    }
}

fn parse_batcher_bases(raw: &str) -> Vec<String> {
    let mut out = Vec::new();
    for value in raw.split(',') {
        let base = value.trim().trim_end_matches('/');
        if !base.is_empty() && !out.iter().any(|known| known == base) {
            out.push(base.to_string());
        }
    }
    out
}

/// Verify the message-to-root Merkle binding before looking at the chain. This is kept as a
/// small pure function so malformed or substituted proofs are covered by unit tests.
fn verify_proof_binding(sid: &[u8; 32], held: &[KeyShareEnvelope], proof: &SealProof) -> Result<()> {
    if proof.seal_id != *sid {
        return Err(anyhow!("batch proof is for a different seal"));
    }
    if held.is_empty() {
        return Err(anyhow!("gateway holds no key share for this seal"));
    }
    if held
        .iter()
        .any(|share| share.seal_id != *sid || share.leaf_hash != proof.leaf_hash)
    {
        return Err(anyhow!("batch proof does not match the held key share"));
    }
    if !verify_seal_inclusion(
        &proof.leaf_hash,
        &proof.merkle_path,
        proof.leaf_index,
        proof.leaf_count,
        &proof.seal_root,
    ) {
        return Err(anyhow!("invalid Merkle inclusion proof"));
    }
    if proof.anchor_signature.is_empty() {
        return Err(anyhow!("batch proof has no WCAHT anchor signature"));
    }
    Ok(())
}

/// Independently prove that the held share's leaf is inside a root paid for by the configured
/// Skyreach treasury and that the root transaction is already in a finalised WCAHT block.
fn verify_chain_anchor(gate: &StrictChainGate, sid_hex: &str, held: &[KeyShareEnvelope]) -> Result<(String, u64)> {
    let sid: [u8; 32] = hex::decode(sid_hex)?
        .try_into()
        .map_err(|_| anyhow!("seal id must be 32 bytes"))?;
    let mut last_error = "no batcher has a finalised proof yet".to_string();
    let mut real_failure = false;

    // Ask every proof source at once and use each answer as it arrives. One after another, a
    // seal whose proof is not out yet cost a round trip to every source (two of them on the far
    // server) before the gateway could answer anyone.
    let (answers_tx, answers) = std::sync::mpsc::channel();
    for batcher_base in gate.proof_sources(&sid) {
        let answers_tx = answers_tx.clone();
        let http = gate.http.clone();
        let url = format!("{batcher_base}/proof/{sid_hex}");
        std::thread::spawn(move || {
            let answer = http.get(url).send().map(|resp| {
                let status = resp.status().as_u16();
                let proof = if status == 425 || status == 404 {
                    None
                } else {
                    Some(resp.error_for_status().and_then(|r| r.json::<SealProof>()))
                };
                (status, proof)
            });
            let _ = answers_tx.send((batcher_base, answer));
        });
    }
    drop(answers_tx);

    for (batcher_base, answer) in answers {
        let proof: SealProof = match answer {
            Err(e) => {
                last_error = format!("{batcher_base}: {e}");
                continue;
            }
            Ok((_, None)) => {
                if !real_failure {
                    last_error = format!("{batcher_base}: batch root is not finalised yet");
                }
                continue;
            }
            Ok((_, Some(Err(e)))) => {
                last_error = format!("{batcher_base}: invalid proof response: {e}");
                real_failure = true;
                continue;
            }
            Ok((_, Some(Ok(proof)))) => proof,
        };

        if let Err(e) = verify_proof_binding(&sid, held, &proof) {
            last_error = format!("{batcher_base}: {e}");
            real_failure = true;
            continue;
        }

        let verified = (|| -> Result<(String, u64)> {
            let tx = gate.rpcs.transaction(&proof.anchor_signature)?;
            if !seal_core::anchor_status_has_landed(tx.get("status").and_then(Value::as_str)) {
                return Err(anyhow!("anchor transaction is not confirmed"));
            }
            let source = tx
                .pointer("/transaction/message/instructions/0/parsed/info/source")
                .and_then(Value::as_str)
                .ok_or_else(|| anyhow!("anchor transaction has no source"))?;
            let destination = tx
                .pointer("/transaction/message/instructions/0/parsed/info/destination")
                .and_then(Value::as_str)
                .ok_or_else(|| anyhow!("anchor transaction has no destination"))?;
            let amount = tx
                .pointer("/transaction/message/instructions/0/parsed/info/kak")
                .and_then(Value::as_u64)
                .ok_or_else(|| anyhow!("anchor transaction has no amount"))?;
            let anchor_slot = tx
                .get("slot")
                .and_then(Value::as_u64)
                .ok_or_else(|| anyhow!("anchor transaction has no slot"))?;

            if source != gate.expected_sponsor {
                return Err(anyhow!("anchor was not paid by the configured Skyreach treasury"));
            }
            if destination != bs58::encode(proof.seal_root).into_string() {
                return Err(anyhow!("anchor transaction does not commit the proven batch root"));
            }
            if !crate::anchor_amount_is_valid(amount) {
                return Err(anyhow!("anchor transaction amount is not the seal amount"));
            }
            let finalized_slot = gate.rpcs.finalized_slot()?;
            if finalized_slot < anchor_slot || proof.finalized_slot < anchor_slot {
                return Err(anyhow!("anchor block is not finalised"));
            }
            Ok((proof.anchor_signature.clone(), anchor_slot))
        })();

        match verified {
            Ok(anchor) => return Ok(anchor),
            Err(e) => {
                last_error = format!("{batcher_base}: {e}");
                real_failure = true;
            }
        }
    }

    Err(anyhow!(
        "no configured batcher supplied a valid finalised proof: {last_error}"
    ))
}

fn now_unix() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs() as i64)
        .unwrap_or(0)
}

/// Run a gateway (blocking) on `addr`, e.g. `"0.0.0.0:9101"`.
pub fn serve_gateway(addr: &str) -> Result<()> {
    let server = tiny_http::Server::http(addr).map_err(|e| anyhow!("gateway bind {addr}: {e}"))?;
    // Held seals are saved under WCAHT_GATEWAY_DATA (default ./gateway-data) and reloaded here,
    // so a restart keeps every unopened message openable and every timelock window in force.
    let data_dir = std::path::PathBuf::from(
        std::env::var("WCAHT_GATEWAY_DATA").unwrap_or_else(|_| "gateway-data".to_string()),
    );
    std::fs::create_dir_all(&data_dir).map_err(|e| anyhow!("gateway data dir {}: {e}", data_dir.display()))?;
    let loaded = GwStore::load(data_dir.clone());
    println!(
        "gateway: {} held seal(s) reloaded from {}",
        loaded.shares.len(),
        data_dir.display()
    );
    let store = Arc::new(Mutex::new(loaded));
    // In strict production mode the gateway obtains the per-message proof from the batcher,
    // verifies the Merkle path, and independently resolves its native anchor transaction.
    let rpc_urls = std::env::var("WCAHT_RPC_URLS")
        .ok()
        .map(|raw| parse_batcher_bases(&raw))
        .filter(|urls| !urls.is_empty())
        .or_else(|| std::env::var("WCAHT_RPC").ok().map(|url| vec![url]))
        .unwrap_or_default();
    let batcher_urls = std::env::var("WCAHT_BATCHER_URLS")
        .ok()
        .or_else(|| std::env::var("WCAHT_BATCHER_URL").ok())
        .map(|raw| parse_batcher_bases(&raw))
        .unwrap_or_default();
    let shard_hosts = std::env::var("WCAHT_BATCHER_SHARD_HOSTS")
        .ok()
        .map(|raw| parse_batcher_bases(&raw))
        .unwrap_or_default();
    let shard_base_port = std::env::var("WCAHT_BATCHER_SHARD_BASE_PORT")
        .ok()
        .and_then(|raw| raw.parse::<u16>().ok())
        .unwrap_or(9400);
    if !shard_hosts.is_empty() && shard_base_port > u16::MAX - seal_core::BATCH_SHARD_COUNT {
        return Err(anyhow!("batch shard port range exceeds 65535"));
    }
    let has_proof_source = !batcher_urls.is_empty() || !shard_hosts.is_empty();
    let rpc_pool = if rpc_urls.is_empty() {
        None
    } else {
        let pool = Arc::new(crate::WcahtRpcPool::new(rpc_urls.clone()));
        pool.start_background_refresh();
        Some(pool)
    };
    let sponsor = std::env::var("WCAHT_ANCHOR_ADDRESS").ok();
    let strict_required = std::env::var("WCAHT_STRICT_CHAIN_GATE").is_ok_and(|v| v == "1");
    let chain_gate = match (has_proof_source, rpc_pool.clone(), sponsor) {
        (true, Some(rpcs), Some(expected)) => Some(StrictChainGate::new(
            batcher_urls,
            shard_hosts,
            shard_base_port,
            rpcs,
            expected,
        )),
        _ => None,
    };
    if strict_required && chain_gate.is_none() {
        return Err(anyhow!(
            "strict chain gate requires batcher proof sources, WCAHT_RPC_URLS (or WCAHT_RPC), and WCAHT_ANCHOR_ADDRESS"
        ));
    }
    let chain_rpcs = rpc_pool;
    // Strict mode: refuse to release a seal whose signed leaf we never saw. OFF by default so
    // deploying this binary cannot strand messages from clients that predate signed leaves.
    let require_signed_leaf = std::env::var("WCAHT_REQUIRE_SIGNED_LEAF").is_ok_and(|v| v == "1");
    if require_signed_leaf {
        println!("gateway: STRICT — a seal with no signed leaf will not be released");
    }
    match &chain_gate {
        Some(gate) => println!(
            "gateway: STRICT chain gate ON — release requires a verified batch proof and finalised WCAHT anchor ({} proof sources)",
            gate.shard_hosts.len() + gate.batcher_bases.len()
        ),
        None => println!("gateway: strict chain gate OFF — legacy caller-finalised mode"),
    }

    // Several workers take requests from the same listener. With one, a release that was busy
    // checking the chain (several network round trips) held up every other phone's request.
    // The store is behind its mutex and chain checks run without holding it.
    let workers = std::env::var("WCAHT_GATEWAY_WORKERS")
        .ok()
        .and_then(|v| v.parse::<usize>().ok())
        .filter(|n| (1..=64).contains(n))
        .unwrap_or(8);
    let server = Arc::new(server);
    let chain_gate = Arc::new(chain_gate);
    let mut handles = Vec::with_capacity(workers);
    for _ in 0..workers {
        let server = server.clone();
        let store = store.clone();
        let chain_gate = chain_gate.clone();
        let chain_rpcs = chain_rpcs.clone();
        handles.push(std::thread::spawn(move || {
            serve_gateway_requests(&server, &store, &chain_gate, &chain_rpcs, require_signed_leaf)
        }));
    }
    for handle in handles {
        let _ = handle.join();
    }
    Ok(())
}

/// One gateway worker: answer requests from the shared listener until it closes.
fn serve_gateway_requests(
    server: &tiny_http::Server,
    store: &Arc<Mutex<GwStore>>,
    chain_gate: &Option<StrictChainGate>,
    chain_rpcs: &Option<Arc<crate::WcahtRpcPool>>,
    require_signed_leaf: bool,
) {
    for mut req in server.incoming_requests() {
        let method = req.method().clone();
        let url = req.url().to_string();

        let (code, body): (u16, String) = match (method, url.as_str()) {
            (tiny_http::Method::Post, "/deposit") => {
                let mut buf = String::new();
                if req.as_reader().read_to_string(&mut buf).is_err() {
                    (400, err_json("unreadable body"))
                } else {
                    match serde_json::from_str::<KeyShareEnvelope>(&buf) {
                        Ok(env) => {
                            let sid = hex::encode(env.seal_id);
                            let mut s = store.lock().unwrap();
                            s.shares.entry(sid.clone()).or_default().push(env);
                            s.persist(&sid);
                            (200, r#"{"status":"held"}"#.to_string())
                        }
                        Err(e) => (400, err_json(&format!("bad share: {e}"))),
                    }
                }
            }
            (tiny_http::Method::Post, path)
                if path.starts_with("/finalize/")
                    && !crate::durable::valid_seal_id_hex(&path["/finalize/".len()..]) =>
            {
                (400, err_json("seal id must be 64 hex characters"))
            }
            (tiny_http::Method::Get, path)
                if path.starts_with("/release/")
                    && !crate::durable::valid_seal_id_hex(&path["/release/".len()..]) =>
            {
                (400, err_json("seal id must be 64 hex characters"))
            }
            (tiny_http::Method::Post, path) if path.starts_with("/finalize/") => {
                let sid = path["/finalize/".len()..].to_string();
                // The timelock window is taken from the SIGNED leaf, never from a bare
                // {reveal_at, destroy_at} body: this endpoint has no authentication, so a
                // caller-supplied window could be set by anyone. Body (optional):
                //   { signed_leaf: SignedLeaf, sender_id_pub: hex }
                // We verify the sender signature, that the leaf is for THIS seal, and that it
                // is the same leaf our held shares were issued against — so the only window
                // anyone can install is the one the sender actually signed.
                let mut buf = String::new();
                let _ = req.as_reader().read_to_string(&mut buf);
                let mut window: Option<(i64, i64)> = None;
                let mut rejected: Option<String> = None;
                if !buf.trim().is_empty() {
                    match verify_window(&buf, &sid, &store) {
                        Ok(Some(w)) => window = Some(w),
                        Ok(None) => {} // no leaf supplied → no window
                        Err(e) => rejected = Some(e),
                    }
                }
                let response = if let Some(e) = rejected {
                    (400, err_json(&e))
                } else {
                    {
                        let mut s = store.lock().unwrap();
                        if let Some((r, d)) = window {
                            if r > 0 || d > 0 {
                                s.windows.insert(sid.clone(), (r, d));
                            }
                        }
                    }

                    if let Some(gate) = chain_gate.as_ref() {
                        let held = store.lock().unwrap().shares.get(&sid).cloned().unwrap_or_default();
                        match verify_chain_anchor(gate, &sid, &held) {
                            Ok((sig, slot)) => {
                                let mut s = store.lock().unwrap();
                                s.chain_verified.insert(sid.clone());
                                s.finalised.insert(sid.clone());
                                s.anchors.insert(sid.clone(), (sig, slot));
                                (200, r#"{"status":"finalised","authority":"wcaht"}"#.to_string())
                            }
                            // Finalize is a notification, not an authority. A 202 keeps older
                            // clients happy while `/release` remains locked and re-checks WCAHT.
                            Err(e) => (
                                202,
                                serde_json::json!({ "status": "pending-chain", "message": e.to_string() }).to_string(),
                            ),
                        }
                    } else {
                        // Legacy mode exists for development only. Production sets
                        // WCAHT_STRICT_CHAIN_GATE=1 and cannot start without the verifier.
                        let chain_says_final = match store.lock().unwrap().floors.get(&sid).copied() {
                            _ if chain_rpcs.is_none() => true,
                            None => !require_signed_leaf,
                            Some(floor) => chain_rpcs
                                .as_ref()
                                .and_then(|rpcs| rpcs.finalized_slot().ok())
                                .is_some_and(|fin| fin >= floor),
                        };
                        if chain_says_final {
                            store.lock().unwrap().finalised.insert(sid.clone());
                            (200, r#"{"status":"finalised","authority":"legacy"}"#.to_string())
                        } else {
                            (425, err_json("chain has not finalised this seal"))
                        }
                    }
                };
                store.lock().unwrap().persist(&sid);
                response
            }
            (tiny_http::Method::Get, path) if path.starts_with("/release/") => {
                let sid = &path["/release/".len()..];
                // A release request is itself enough to drive verification. Clients do not
                // need to win a race by calling `/finalize` again after the batch lands.
                let mut chain_error: Option<String> = None;
                if let Some(gate) = chain_gate.as_ref() {
                    let already_verified = store.lock().unwrap().chain_verified.contains(sid);
                    if !already_verified {
                        let held = store.lock().unwrap().shares.get(sid).cloned().unwrap_or_default();
                        match verify_chain_anchor(gate, sid, &held) {
                            Ok((sig, slot)) => {
                                let mut s = store.lock().unwrap();
                                s.chain_verified.insert(sid.to_string());
                                s.finalised.insert(sid.to_string());
                                s.anchors.insert(sid.to_string(), (sig, slot));
                            }
                            Err(e) => chain_error = Some(e.to_string()),
                        }
                    }
                }
                // Chain-time gate: when this gateway can see a WCAHT node, the seal's signed
                // slot floor is checked against REAL finality before anything is released, so
                // the timelock does not rest on a system clock. Without a node configured we
                // fall back to the wall-clock window alone (logged at startup).
                let chain_floor_ok = match store.lock().unwrap().floors.get(sid).copied() {
                    Some(floor) if floor > 0 => chain_rpcs
                        .as_ref()
                        .and_then(|rpcs| rpcs.finalized_slot().ok())
                        .is_some_and(|fin| fin >= floor),
                    _ => true,
                };
                let mut s = store.lock().unwrap();
                let release_authorized = if chain_gate.is_some() {
                    s.chain_verified.contains(sid)
                } else {
                    s.finalised.contains(sid)
                };
                let response = if let Some(e) = chain_error {
                    (425, err_json(&format!("not finalised on WCAHT: {e}")))
                } else if !release_authorized {
                    (425, err_json("not finalised — no early release")) // 425 Too Early
                } else if !chain_floor_ok {
                    (425, err_json("chain has not finalised past the seal's slot floor"))
                // 425
                } else if let Some(&(reveal_at, destroy_at)) = s.windows.get(sid) {
                    let now = now_unix();
                    if destroy_at > 0 && now >= destroy_at {
                        s.shares.remove(sid); // self-destruct: the share is gone, key unrecoverable
                        (410, err_json("destroyed — window closed")) // 410 Gone
                    } else if reveal_at > 0 && now < reveal_at {
                        (425, err_json("timelocked — not yet revealable")) // 425 Too Early
                    } else {
                        let shares = s.shares.get(sid).cloned().unwrap_or_default();
                        (200, serde_json::to_string(&shares).unwrap_or_else(|_| "[]".into()))
                    }
                } else {
                    let shares = s.shares.get(sid).cloned().unwrap_or_default();
                    (200, serde_json::to_string(&shares).unwrap_or_else(|_| "[]".into()))
                };
                // Saves a newly verified anchor, or deletes the file after a self-destruct.
                s.persist(sid);
                response
            }
            (tiny_http::Method::Get, path) if path.starts_with("/anchor/") => {
                let sid = &path["/anchor/".len()..];
                match store.lock().unwrap().anchors.get(sid) {
                    Some((sig, slot)) => (200, serde_json::json!({ "signature": sig, "slot": slot }).to_string()),
                    None => (404, err_json("no anchor for this seal")),
                }
            }
            _ => (404, err_json("not found")),
        };

        let header = tiny_http::Header::from_bytes(&b"Content-Type"[..], &b"application/json"[..]).unwrap();
        let _ = req.respond(
            tiny_http::Response::from_string(body)
                .with_status_code(code)
                .with_header(header),
        );
    }
}

fn err_json(msg: &str) -> String {
    serde_json::json!({ "status": "error", "message": msg }).to_string()
}

/// Client for a gateway.
pub struct GatewayClient {
    base: String,
    http: reqwest::blocking::Client,
}

impl GatewayClient {
    pub fn new(base_url: &str) -> Self {
        Self {
            base: base_url.trim_end_matches('/').to_string(),
            http: reqwest::blocking::Client::builder()
                .timeout(Duration::from_secs(10))
                .build()
                .expect("http client"),
        }
    }

    /// Sender: hand this gateway its key-share envelope.
    pub fn deposit(&self, env: &KeyShareEnvelope) -> Result<()> {
        let resp = self.http.post(format!("{}/deposit", self.base)).json(env).send()?;
        if resp.status().is_success() {
            Ok(())
        } else {
            Err(anyhow!("deposit failed: {}", resp.status()))
        }
    }

    /// Signal the gateway that the seal finalised (production: it watches WCAHT itself).
    pub fn finalize(&self, seal_id: &[u8; 32]) -> Result<()> {
        let resp = self
            .http
            .post(format!("{}/finalize/{}", self.base, hex::encode(seal_id)))
            .send()?;
        if resp.status().is_success() {
            Ok(())
        } else {
            Err(anyhow!("finalize failed: {}", resp.status()))
        }
    }

    /// Recipient: request the share. Empty until the gateway has seen finality.
    pub fn release(&self, seal_id: &[u8; 32]) -> Result<Vec<KeyShareEnvelope>> {
        let resp = self
            .http
            .get(format!("{}/release/{}", self.base, hex::encode(seal_id)))
            .send()?;
        if resp.status().as_u16() == 425 {
            return Ok(Vec::new());
        }
        Ok(resp.error_for_status()?.json()?)
    }
}

#[cfg(test)]
mod tests {
    use seal_core::{seal_text_with_mode, SealMode};
    use seal_crypto as sc;

    use super::*;

    #[test]
    fn canonical_batcher_list_is_ordered_trimmed_and_deduplicated() {
        assert_eq!(
            parse_batcher_bases(" http://n5:9300/,http://n6:9300,http://n5:9300 "),
            vec!["http://n5:9300".to_string(), "http://n6:9300".to_string()]
        );
    }

    #[test]
    fn shard_routes_rotate_canonical_ownership_and_keep_legacy_fallbacks() {
        let gate = StrictChainGate::new(
            vec!["http://legacy:9300".into()],
            vec!["http://n5".into(), "http://n6".into(), "http://n7".into()],
            9400,
            Arc::new(crate::WcahtRpcPool::new(vec!["http://rpc:8901".into()])),
            "sponsor".into(),
        );
        let mut seal_id = [0u8; 32];
        seal_id[7] = 5;
        assert_eq!(
            gate.proof_sources(&seal_id),
            vec![
                "http://n7:9405".to_string(),
                "http://n5:9405".to_string(),
                "http://n6:9405".to_string(),
                "http://legacy:9300".to_string(),
            ]
        );
    }

    /// Build a real sealed item so we have a genuinely signed leaf to work with.
    fn signed_item(reveal: u64, destroy: u64) -> (seal_core::SealedItem, [u8; 32]) {
        let id = sc::SignId::generate();
        let dev = sc::SignId::generate();
        let bob = sc::DeviceKey::generate();
        let gw: Vec<[u8; 32]> = (0..3).map(|_| sc::random_32()).collect();
        let item = seal_text_with_mode(
            b"x",
            &id,
            &dev,
            &bob.public(),
            sc::random_32(),
            &gw,
            2,
            100,
            100_000,
            SealMode::StrictSeal,
            reveal,
            destroy,
        )
        .unwrap();
        (item, id.public())
    }

    fn body(item: &seal_core::SealedItem, sender_pub: &[u8; 32]) -> String {
        serde_json::json!({
            "signed_leaf": serde_json::to_value(&item.signed_leaf).unwrap(),
            "sender_id_pub": hex::encode(sender_pub),
        })
        .to_string()
    }

    #[test]
    fn a_signed_leaf_installs_its_own_window() {
        let (item, pubk) = signed_item(1_900_000_000, 0);
        let sid = hex::encode(item.signed_leaf.leaf.seal_id);
        let store = Arc::new(Mutex::new(GwStore::default()));
        let w = verify_window(&body(&item, &pubk), &sid, &store).expect("verifies");
        assert_eq!(w, Some((1_900_000_000, 0)));
    }

    #[test]
    fn bare_numbers_install_no_window_but_do_not_break_the_finalise() {
        // The old forgeable shape: anyone could POST it and move a deadline. It must not be
        // honoured — but it must not fail the finalise either, or every client that predates
        // signed leaves would have its messages stranded permanently unopenable.
        let store = Arc::new(Mutex::new(GwStore::default()));
        let w = verify_window(r#"{"reveal_at":1,"destroy_at":2}"#, "aa", &store)
            .expect("must not error — that would strand old clients");
        assert!(w.is_none(), "an unsigned window must never be installed");
    }

    #[test]
    fn a_tampered_deadline_is_refused() {
        let (mut item, pubk) = signed_item(1_900_000_000, 0);
        let sid = hex::encode(item.signed_leaf.leaf.seal_id);
        item.signed_leaf.leaf.reveal_at_unix = 1; // shorten it — signature no longer covers this
        let store = Arc::new(Mutex::new(GwStore::default()));
        let e = verify_window(&body(&item, &pubk), &sid, &store).unwrap_err();
        assert!(e.contains("invalid sender signature"), "{e}");
    }

    #[test]
    fn a_valid_leaf_for_another_seal_is_refused() {
        let (item, pubk) = signed_item(1_900_000_000, 0);
        let store = Arc::new(Mutex::new(GwStore::default()));
        // genuine, correctly signed leaf — but aimed at a different seal id
        let e = verify_window(&body(&item, &pubk), &hex::encode([9u8; 32]), &store).unwrap_err();
        assert!(e.contains("different seal"), "{e}");
    }

    #[test]
    fn a_mismatched_sender_key_is_refused() {
        let (item, _) = signed_item(1_900_000_000, 0);
        let sid = hex::encode(item.signed_leaf.leaf.seal_id);
        let store = Arc::new(Mutex::new(GwStore::default()));
        let e = verify_window(&body(&item, &sc::SignId::generate().public()), &sid, &store).unwrap_err();
        assert!(e.contains("identity commitment"), "{e}");
    }

    #[test]
    fn held_share_requires_a_real_merkle_binding_and_anchor_signature() {
        let (item, _) = signed_item(0, 0);
        let sid = item.signed_leaf.leaf.seal_id;
        let leaf_hash = item.signed_leaf.leaf.leaf_hash();
        let mut proof = SealProof {
            seal_id: sid,
            leaf_hash,
            merkle_path: Vec::new(),
            leaf_index: 0,
            leaf_count: 1,
            seal_root: seal_core::seal_batch_root(&[leaf_hash]),
            finalized_slot: 123,
            anchor_signature: "confirmed-signature".into(),
            anchor_tx_hash: "confirmed-hash".into(),
        };
        assert!(verify_proof_binding(&sid, &item.share_envelopes[..1], &proof).is_ok());

        proof.seal_root = [9u8; 32];
        assert!(verify_proof_binding(&sid, &item.share_envelopes[..1], &proof)
            .unwrap_err()
            .to_string()
            .contains("Merkle"));

        proof.seal_root = seal_core::seal_batch_root(&[leaf_hash]);
        proof.anchor_signature.clear();
        assert!(verify_proof_binding(&sid, &item.share_envelopes[..1], &proof)
            .unwrap_err()
            .to_string()
            .contains("signature"));
    }

    /// A restart must not lose an unopened message, nor forget its timelock window (a gateway
    /// that forgot the window would release a "opens later" message early).
    #[test]
    fn a_restart_keeps_held_shares_their_window_and_their_proof() {
        let dir = crate::durable::test_dir("gw-restart");
        let (item, _) = signed_item(1_900_000_000, 1_950_000_000);
        let sid = hex::encode(item.seal_id);
        {
            let mut s = GwStore::load(dir.clone());
            s.shares.entry(sid.clone()).or_default().push(item.share_envelopes[0].clone());
            s.windows.insert(sid.clone(), (1_900_000_000, 1_950_000_000));
            s.floors.insert(sid.clone(), 1234);
            s.chain_verified.insert(sid.clone());
            s.finalised.insert(sid.clone());
            s.anchors.insert(sid.clone(), ("sig".into(), 99));
            s.persist(&sid);
        } // the old process is gone

        let s = GwStore::load(dir.clone());
        assert_eq!(s.shares.get(&sid).map(Vec::len), Some(1));
        assert_eq!(s.shares[&sid][0].share_commitment, item.share_envelopes[0].share_commitment);
        assert_eq!(s.windows.get(&sid), Some(&(1_900_000_000, 1_950_000_000)));
        assert_eq!(s.floors.get(&sid), Some(&1234));
        assert!(s.chain_verified.contains(&sid) && s.finalised.contains(&sid));
        assert_eq!(s.anchors.get(&sid), Some(&("sig".to_string(), 99)));
        let _ = std::fs::remove_dir_all(&dir);
    }

    /// Self-destruct removes the share from disk too, and a seal with no share leaves no file.
    #[test]
    fn a_destroyed_or_empty_seal_leaves_nothing_on_disk() {
        let dir = crate::durable::test_dir("gw-destroy");
        let (item, _) = signed_item(0, 1_950_000_000);
        let sid = hex::encode(item.seal_id);
        let path = GwStore::record_path(&dir, &sid);

        let mut s = GwStore::load(dir.clone());
        s.windows.insert(sid.clone(), (0, 1_950_000_000));
        s.persist(&sid);
        assert!(!path.exists(), "a window without a share is not worth a file");

        s.shares.entry(sid.clone()).or_default().push(item.share_envelopes[1].clone());
        s.persist(&sid);
        assert!(path.exists());

        s.shares.remove(&sid); // what /release does once destroy_at has passed
        s.persist(&sid);
        assert!(!path.exists(), "the destroyed share must be gone from disk");
        assert!(GwStore::load(dir.clone()).shares.is_empty());
        let _ = std::fs::remove_dir_all(&dir);
    }

    /// Without a data dir (tests, demos) nothing touches the filesystem.
    #[test]
    fn a_store_without_a_data_dir_stays_in_memory() {
        let (item, _) = signed_item(0, 0);
        let sid = hex::encode(item.seal_id);
        let mut s = GwStore::default();
        s.shares.entry(sid.clone()).or_default().push(item.share_envelopes[2].clone());
        s.persist(&sid); // must be a no-op, not a panic
        assert!(s.data_dir.is_none());
    }
}

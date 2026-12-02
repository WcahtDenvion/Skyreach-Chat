//! Seal batcher — one anchoring transaction per interval, a capsule per message.
//!
//! Every message still gets its own signed leaf and its own merkle proof; what it does NOT
//! get is its own transaction. Leaves arriving in a window are committed under a single
//! `SEAL_ROOT`, anchored once, and each sender/recipient can then fetch a proof that THEIR
//! leaf is inside that finalised root.
//!
//! Why this and not a transaction per message: per-message anchoring caps out at the chain's
//! throughput (~2,500 TPS) and, worse, mints a new address per message — state growth no
//! amount of hardware fixes. Batching is flat in both: ~1 transaction per interval regardless
//! of volume.
//!
//! The fee is paid by the batcher's own account (gas sponsorship). Users have no chain
//! account, no balance and no key that could sign a transaction — chat identity keys and
//! wallet keys are deliberately separate (spec §5.2), so a user cannot be charged.
//!
//! Wire contract:
//!   POST /leaf    body = { signed_leaf, sender_id_pub }  → { queued, seal_id }
//!   GET  /proof/<hex seal_id>  → SealProof JSON, or 425 while it is still pending
//!   GET  /stats   → { pending, batches, anchored, last_root }

use std::{
    collections::HashMap,
    sync::{Arc, Mutex},
    time::{Duration, Instant, SystemTime, UNIX_EPOCH},
};

use anyhow::{anyhow, Result};
use seal_core::{batch_shard_for_seal_id, seal_batch_proof, seal_batch_root, SealProof, SignedLeaf, BATCH_SHARD_COUNT};
use serde_json::Value;

/// A leaf waiting to be committed in the next root.
struct Pending {
    leaf: SignedLeaf,
    leaf_hash: [u8; 32],
}

#[derive(Default)]
struct BatcherStore {
    pending: Vec<Pending>,
    /// Leaves whose anchor transaction was accepted and is being checked for finality.
    /// They are deliberately not returned by `/proof` until the chain confirms the tx.
    in_flight: usize,
    in_flight_signature: Option<String>,
    /// A recent-blockhash probe exercises the same chain read needed immediately before signing
    /// an anchor. Balance alone is insufficient: a degraded node can serve account state while
    /// its blockhash endpoint times out.
    rpc_pool_ready: bool,
    rpc_checked_unix: u64,
    /// seal_id hex -> the proof, once its batch has been anchored.
    proofs: HashMap<String, SealProof>,
    batches: u64,
    anchored: u64,
    last_root: Option<[u8; 32]>,
    /// Last observed treasury balance in kak, and when. `None` until a poll succeeds — an
    /// unknown balance is reported as unknown, never as healthy.
    treasury_kak: Option<u128>,
    treasury_checked_unix: u64,
    /// Consecutive failed anchor attempts. Non-zero means messages are queueing but not
    /// reaching the chain — which is how a dry treasury actually presents.
    anchor_failures: u64,
    last_anchor_error: Option<String>,
    /// Leaves refused because the queue was full. Refusing is deliberate — see MAX_PENDING.
    dropped_overflow: u64,
    /// Where the queue and the proofs are saved (`WCAHT_BATCHER_DATA`, one folder per shard).
    /// `None` keeps everything in memory only (tests). With it set, a restart re-queues every
    /// accepted leaf that has no proof yet and keeps serving every proof already published.
    data_dir: Option<std::path::PathBuf>,
}

/// Accepted leaves, one JSON `SignedLeaf` per line, appended before `/leaf` answers "queued".
/// Rewritten down to the still-unanchored queue after each anchored batch and at start-up.
const LEAVES_LOG: &str = "leaves.jsonl";
/// Published proofs, one JSON `SealProof` per line, appended once a batch is final.
const PROOFS_LOG: &str = "proofs.jsonl";

impl BatcherStore {
    /// Load the saved proofs, re-queue every saved leaf that has no proof (in arrival order, each
    /// once), and rewrite the leaf log to exactly that queue.
    fn load(dir: std::path::PathBuf) -> Self {
        let mut store = BatcherStore {
            data_dir: Some(dir.clone()),
            ..BatcherStore::default()
        };
        for line in crate::durable::read_lines(&dir.join(PROOFS_LOG)) {
            if let Ok(proof) = serde_json::from_str::<SealProof>(&line) {
                store.proofs.insert(hex::encode(proof.seal_id), proof);
            }
        }
        let mut queued = std::collections::HashSet::new();
        for line in crate::durable::read_lines(&dir.join(LEAVES_LOG)) {
            let Ok(leaf) = serde_json::from_str::<SignedLeaf>(&line) else { continue };
            let sid = hex::encode(leaf.leaf.seal_id);
            if store.proofs.contains_key(&sid) || !queued.insert(sid) {
                continue;
            }
            let leaf_hash = leaf.leaf.leaf_hash();
            store.pending.push(Pending { leaf, leaf_hash });
        }
        if let Err(e) = store.rewrite_leaf_log() {
            eprintln!("batcher: could not compact {LEAVES_LOG}: {e}");
        }
        store
    }

    /// Save a newly accepted leaf. Called before the leaf is acknowledged.
    fn save_leaf(&self, leaf: &SignedLeaf) -> Result<(), String> {
        let Some(dir) = self.data_dir.as_deref() else { return Ok(()) };
        let line = serde_json::to_string(leaf).map_err(|e| e.to_string())?;
        crate::durable::append_line(&dir.join(LEAVES_LOG), &line).map_err(|e| e.to_string())
    }

    /// Replace the leaf log with the current queue (nothing in flight may be dropped: callers
    /// run this only when no batch is between submission and its saved proofs).
    fn rewrite_leaf_log(&self) -> std::io::Result<()> {
        let Some(dir) = self.data_dir.as_deref() else { return Ok(()) };
        let mut out = String::new();
        for p in &self.pending {
            if let Ok(line) = serde_json::to_string(&p.leaf) {
                out.push_str(&line);
                out.push('\n');
            }
        }
        crate::durable::write_atomic(&dir.join(LEAVES_LOG), out.as_bytes())
    }

    /// Save newly published proofs. Returns false if any could not be saved.
    fn save_proofs(&self, sids: &[String]) -> bool {
        let Some(dir) = self.data_dir.as_deref() else { return true };
        let mut ok = true;
        for sid in sids {
            let Some(proof) = self.proofs.get(sid) else { continue };
            let saved = serde_json::to_string(proof)
                .map_err(|e| e.to_string())
                .and_then(|line| crate::durable::append_line(&dir.join(PROOFS_LOG), &line).map_err(|e| e.to_string()));
            if let Err(e) = saved {
                eprintln!("batcher: could not save the proof for {}: {e}", &sid[..12.min(sid.len())]);
                ok = false;
            }
        }
        ok
    }
}

/// Warn well before anchoring becomes impossible. Default leaves ~200k anchors of headroom;
/// override with `WCAHT_TREASURY_WARN_KAK`.
/// The balance poll also proves that the batcher can still reach a chain RPC. With a 60-second
/// poll interval, 150 seconds allows one slow poll without advertising a dead anchor path.
const TREASURY_CHECK_MAX_AGE_SECS: u64 = 150;

const TREASURY_WARN_DEFAULT: u128 = 1_000_000_000;

/// Hard ceiling on queued-but-unanchored leaves. Without it, a treasury that has run dry — or
/// any sustained submit failure — grows `pending` without bound until the process is OOM
/// killed, taking every already-anchored proof in memory with it. Refusing new leaves is
/// strictly better: the sender still delivers the message, it just is not batched, and both
/// apps already treat batching as best-effort (`submitLeafForBatching` is fire-and-forget).
const MAX_PENDING: usize = 200_000;

fn treasury_warn_threshold() -> u128 {
    std::env::var("WCAHT_TREASURY_WARN_KAK")
        .ok()
        .and_then(|v| v.parse().ok())
        .unwrap_or(TREASURY_WARN_DEFAULT)
}

fn now_unix() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

fn configured_shard() -> Result<Option<u16>> {
    let Some(raw) = std::env::var("WCAHT_BATCH_SHARD").ok() else {
        return Ok(None);
    };
    let shard: u16 = raw
        .parse()
        .map_err(|_| anyhow!("WCAHT_BATCH_SHARD must be an integer"))?;
    if shard >= BATCH_SHARD_COUNT {
        return Err(anyhow!("WCAHT_BATCH_SHARD must be in 0..{}", BATCH_SHARD_COUNT - 1));
    }
    Ok(Some(shard))
}

fn validate_shard(expected: Option<u16>, seal_id: &[u8; 32]) -> Result<u16, String> {
    let actual = batch_shard_for_seal_id(seal_id);
    if expected.is_some_and(|shard| shard != actual) {
        return Err(format!("seal belongs to batch shard {actual}"));
    }
    Ok(actual)
}

fn restore_batch(store: &Arc<Mutex<BatcherStore>>, batch: Vec<Pending>, why: String) -> anyhow::Error {
    let mut s = store.lock().unwrap();
    // Preserve original order ahead of leaves that arrived while this batch was in flight.
    let mut restored = batch;
    restored.append(&mut s.pending);
    s.pending = restored;
    s.in_flight = 0;
    s.in_flight_signature = None;
    s.anchor_failures = s.anchor_failures.saturating_add(1);
    s.last_anchor_error = Some(why.clone());
    anyhow!(why)
}

/// Wait until the exact root transaction is in confirmed storage and its block is finalised.
/// Submission acceptance is only mempool admission; publishing a proof before this check would
/// let recipients open ciphertext that never actually reached WCAHT.
fn wait_for_confirmed_anchor(
    rpc: &crate::WcahtRpcPool,
    signer: &crate::AnchorSigner,
    root: &[u8; 32],
    signature: &str,
    last_valid_slot: u64,
) -> Result<u64> {
    let expected_destination = bs58::encode(root).into_string();
    // One validity window is about fourteen minutes on the live 400 ms slot clock. The hard
    // ceiling only protects against an unreachable RPC whose slot cannot be read at all.
    let hard_deadline = Instant::now() + Duration::from_secs(20 * 60);
    // Expiry is a ~14-minute window, so it is checked every few seconds, not on every 250 ms
    // pass: that check is one more chain round trip in the loop the recipient is waiting on.
    let mut next_expiry_check = Instant::now();

    loop {
        if let Ok(v) = rpc.transaction(signature) {
            if seal_core::anchor_status_has_landed(v.get("status").and_then(Value::as_str)) {
                let source = v
                    .pointer("/transaction/message/instructions/0/parsed/info/source")
                    .and_then(Value::as_str)
                    .ok_or_else(|| anyhow!("confirmed anchor has no source"))?;
                let destination = v
                    .pointer("/transaction/message/instructions/0/parsed/info/destination")
                    .and_then(Value::as_str)
                    .ok_or_else(|| anyhow!("confirmed anchor has no destination"))?;
                let amount = v
                    .pointer("/transaction/message/instructions/0/parsed/info/kak")
                    .and_then(Value::as_u64)
                    .ok_or_else(|| anyhow!("confirmed anchor has no amount"))?;
                let slot = v
                    .get("slot")
                    .and_then(Value::as_u64)
                    .ok_or_else(|| anyhow!("confirmed anchor has no slot"))?;

                if source != signer.address() {
                    return Err(anyhow!("confirmed anchor source mismatch"));
                }
                if destination != expected_destination {
                    return Err(anyhow!("confirmed anchor root mismatch"));
                }
                if amount != crate::ANCHOR_AMOUNT_KAK as u64 {
                    return Err(anyhow!("confirmed anchor amount mismatch"));
                }

                if rpc.finalized_slot()? >= slot {
                    return Ok(slot);
                }
            }
        }

        if Instant::now() >= next_expiry_check {
            next_expiry_check = Instant::now() + Duration::from_secs(4);
            if rpc.wall_clock_slot().is_ok_and(|slot| slot > last_valid_slot) {
                return Err(anyhow!(
                    "anchor expired before finality (last_valid_slot={last_valid_slot})"
                ));
            }
        }
        if Instant::now() >= hard_deadline {
            return Err(anyhow!("timed out waiting for anchor confirmation"));
        }
        std::thread::sleep(Duration::from_millis(250));
    }
}

/// Accept a `{signed_leaf, sender_id_pub}` body, verifying the sender's signature before it
/// is allowed anywhere near a batch. An unverified leaf must never reach a root: the root is
/// what the chain attests to, so anything inside it has to have been genuinely authored.
fn parse_and_verify(body: &str) -> Result<(SignedLeaf, [u8; 32]), String> {
    let v: Value = serde_json::from_str(body).map_err(|e| format!("bad body: {e}"))?;
    let leaf: SignedLeaf = serde_json::from_value(
        v.get("signed_leaf")
            .cloned()
            .ok_or_else(|| "missing signed_leaf".to_string())?,
    )
    .map_err(|e| format!("bad signed_leaf: {e}"))?;
    let sender_pub: [u8; 32] = v
        .get("sender_id_pub")
        .and_then(Value::as_str)
        .and_then(|s| hex::decode(s).ok())
        .and_then(|b| b.try_into().ok())
        .ok_or_else(|| "missing or malformed sender_id_pub".to_string())?;

    if seal_core::identity_commitment(&sender_pub) != leaf.leaf.sender_identity_commitment {
        return Err("sender_id_pub does not match the leaf's identity commitment".into());
    }
    let sig: [u8; 64] = leaf
        .sender_signature
        .as_slice()
        .try_into()
        .map_err(|_| "malformed sender signature".to_string())?;
    if !seal_crypto::verify_sig(&sender_pub, &leaf.leaf.canonical_bytes(), &sig) {
        return Err("invalid sender signature".into());
    }
    Ok((leaf, sender_pub))
}

/// Commit everything pending under one root and anchor it on-chain.
///
/// Returns the number of leaves committed. Proofs are only published AFTER the anchoring
/// transaction is confirmed in a finalised block — mempool acceptance is not a seal.
fn flush_batch(
    store: &Arc<Mutex<BatcherStore>>,
    signer: &crate::AnchorSigner,
    rpc: &crate::WcahtRpcPool,
    api_key: Option<&str>,
    max_leaves: usize,
) -> Result<usize> {
    let batch: Vec<Pending> = {
        let mut s = store.lock().unwrap();
        if s.pending.is_empty() {
            return Ok(0);
        }
        let take = s.pending.len().min(max_leaves);
        s.pending.drain(..take).collect()
    };

    let leaf_hashes: Vec<[u8; 32]> = batch.iter().map(|p| p.leaf_hash).collect();
    let root = seal_batch_root(&leaf_hashes);
    let started = Instant::now();

    // Anchor the ROOT — one transaction for the whole batch. The root becomes the recipient
    // address, exactly as a single-leaf anchor does, so the same verification works.
    let (blockhash, last_valid_slot) = match rpc.recent_blockhash() {
        Ok(value) => value,
        Err(e) => return Err(restore_batch(store, batch, format!("recent blockhash unavailable: {e}"))),
    };
    let fee = std::env::var("WCAHT_ANCHOR_FEE")
        .ok()
        .and_then(|v| v.parse().ok())
        .unwrap_or(crate::ANCHOR_MIN_FEE);
    // `recent_blockhash()` already returns the consensus-computed LAST valid slot. Adding to
    // it pushes the transaction beyond the permitted window and makes every anchor fail.
    let tx = match signer.anchor_tx(&root, &blockhash, last_valid_slot, now_unix(), fee) {
        Ok(tx) => tx,
        Err(e) => return Err(restore_batch(store, batch, format!("could not sign anchor transaction: {e}"))),
    };
    // A failed submit must NEVER lose messages — put the whole batch back and let the next
    // tick retry. (This restore used to sit after a `?`, so any submit error silently dropped
    // every leaf in the batch.)
    let prepared_ms = started.elapsed().as_millis();
    let submitted = rpc.submit_tx_all(&tx, api_key);
    let submitted_ms = started.elapsed().as_millis();
    let sig = tx
        .get("signature")
        .and_then(Value::as_str)
        .unwrap_or_default()
        .to_string();
    if submitted.is_err() || sig.is_empty() {
        let why = match submitted {
            Err(e) => format!("{e}"),
            Ok(_) => "submitted but the signed tx carried no signature".to_string(),
        };
        return Err(restore_batch(store, batch, format!("anchor submit failed: {why}")));
    }
    let tx_hash = tx
        .get("tx_hash")
        .and_then(Value::as_str)
        .unwrap_or_default()
        .to_string();
    {
        let mut s = store.lock().unwrap();
        s.in_flight = batch.len();
        s.in_flight_signature = Some(sig.clone());
    }
    let anchored_slot = match wait_for_confirmed_anchor(rpc, signer, &root, &sig, last_valid_slot) {
        Ok(slot) => slot,
        Err(e) => return Err(restore_batch(store, batch, format!("anchor confirmation failed: {e}"))),
    };

    let n = batch.len();
    let mut s = store.lock().unwrap();
    let mut published = Vec::with_capacity(n);
    for (i, p) in batch.iter().enumerate() {
        let Some(path) = seal_batch_proof(&leaf_hashes, i) else {
            continue;
        };
        published.push(hex::encode(p.leaf.leaf.seal_id));
        s.proofs.insert(
            hex::encode(p.leaf.leaf.seal_id),
            SealProof {
                seal_id: p.leaf.leaf.seal_id,
                leaf_hash: p.leaf_hash,
                merkle_path: path,
                leaf_index: i as u32,
                leaf_count: n as u32,
                seal_root: root,
                finalized_slot: anchored_slot,
                anchor_signature: sig.clone(),
                anchor_tx_hash: tx_hash.clone(),
            },
        );
    }
    // Save the proofs, then shrink the leaf log to what is still queued. If a proof could not be
    // saved, keep the log as it is: after a restart those leaves are re-anchored (one extra
    // anchor) instead of being left with neither a proof nor a queue entry.
    if s.save_proofs(&published) {
        if let Err(e) = s.rewrite_leaf_log() {
            eprintln!("batcher: could not compact {LEAVES_LOG}: {e}");
        }
    }
    s.batches += 1;
    s.anchored += n as u64;
    s.last_root = Some(root);
    s.in_flight = 0;
    s.in_flight_signature = None;
    s.anchor_failures = 0;
    s.last_anchor_error = None;
    println!(
        "batcher: anchored {n} leaves under root {} (tx {sig}) in {} ms: blockhash+sign {prepared_ms}, submit {}, confirm+finality {}",
        hex::encode(&root[..8]),
        started.elapsed().as_millis(),
        submitted_ms - prepared_ms,
        started.elapsed().as_millis() - submitted_ms
    );
    Ok(n)
}

/// Run the batcher (blocking) on `addr`.
///
/// Env: `WCAHT_RPC_URLS` (bootstrap URLs; `WCAHT_RPC` fallback), `WCAHT_BATCHER_SEED` (32-byte hex),
/// `WCAHT_API_KEY`, `WCAHT_BATCH_INTERVAL_MS` (default 1000), `WCAHT_BATCH_MAX` (default 10000).
pub fn serve_batcher(addr: &str) -> Result<()> {
    let shard_id = configured_shard()?;
    let server = tiny_http::Server::http(addr).map_err(|e| anyhow!("batcher bind {addr}: {e}"))?;
    // Queue + proofs live under WCAHT_BATCHER_DATA (default ./batcher-data), one folder per
    // shard so sixteen shard batchers on one host never share a file.
    let data_dir = std::path::PathBuf::from(
        std::env::var("WCAHT_BATCHER_DATA").unwrap_or_else(|_| "batcher-data".to_string()),
    )
    .join(shard_id.map_or_else(|| "legacy".to_string(), |n| format!("shard-{n}")));
    std::fs::create_dir_all(&data_dir).map_err(|e| anyhow!("batcher data dir {}: {e}", data_dir.display()))?;
    let loaded = BatcherStore::load(data_dir.clone());
    println!(
        "batcher: reloaded {} proof(s) and re-queued {} leaf/leaves from {}",
        loaded.proofs.len(),
        loaded.pending.len(),
        data_dir.display()
    );
    let store = Arc::new(Mutex::new(loaded));

    let rpc = crate::WcahtRpcPool::from_env().map(Arc::new);
    if let Some(pool) = &rpc {
        pool.start_background_refresh();
    }
    let signer = std::env::var("WCAHT_BATCHER_SEED")
        .ok()
        .and_then(|h| hex::decode(h.trim()).ok())
        .and_then(|b| <[u8; 32]>::try_from(b).ok())
        .map(|seed| crate::AnchorSigner::from_seed(&seed));
    let api_key = std::env::var("WCAHT_API_KEY").ok();
    let interval_ms: u64 = std::env::var("WCAHT_BATCH_INTERVAL_MS")
        .ok()
        .and_then(|v| v.parse().ok())
        .unwrap_or(1000);
    let max_leaves: usize = std::env::var("WCAHT_BATCH_MAX")
        .ok()
        .and_then(|v| v.parse().ok())
        .unwrap_or(10_000);

    match (&rpc, &signer) {
        (Some(_), Some(sg)) => println!(
            "batcher: shard {} anchoring from {} every {interval_ms}ms (max {max_leaves}/batch)",
            shard_id.map_or_else(|| "legacy".into(), |v| v.to_string()),
            sg.address()
        ),
        _ => println!(
            "batcher: WCAHT_RPC and WCAHT_BATCHER_SEED are both required to anchor — \
             running in QUEUE-ONLY mode, no roots will be submitted"
        ),
    }

    // the anchoring loop, independent of request handling
    if let (Some(rpc), Some(signer)) = (rpc, signer) {
        // Treasury watch. Anchoring is sponsored, so the treasury draining is the one failure
        // that stops every message being committed while everything still *looks* healthy —
        // the batcher keeps accepting leaves and keeps answering 425. Poll it on its own
        // thread (never in the anchor path, where a slow node would stall batching) and make
        // the state visible on /stats and /health for something outside to alert on.
        {
            let store_t = store.clone();
            let rpc_t = rpc.clone();
            let addr = signer.address().to_string();
            let initial_poll_delay = Duration::from_millis(shard_id.map_or(0, |shard| u64::from(shard) * 1_000));
            std::thread::spawn(move || {
                std::thread::sleep(initial_poll_delay);
                loop {
                    let rpc_probe = rpc_t.recent_blockhash();
                    {
                        let mut s = store_t.lock().unwrap();
                        s.rpc_pool_ready = rpc_probe.is_ok();
                        s.rpc_checked_unix = now_unix();
                    }
                    if let Err(e) = rpc_probe {
                        eprintln!("batcher: recent blockhash readiness check failed: {e}");
                    }
                    match rpc_t.balance(&addr) {
                        Ok(bal) => {
                            let warn = treasury_warn_threshold();
                            let anchors_left = bal / crate::ANCHOR_TOTAL_COST_KAK.max(1);
                            {
                                let mut s = store_t.lock().unwrap();
                                s.treasury_kak = Some(bal);
                                s.treasury_checked_unix = now_unix();
                            }
                            if bal < warn {
                                eprintln!(
                                    "batcher: TREASURY LOW — {addr} holds {bal} kak, about {anchors_left} \
                                 anchors left (warn below {warn}). Top it up: when it empties, \
                                 messages stop being committed to any root."
                                );
                            }
                        }
                        // A failed poll is not itself a problem — the node may be restarting.
                        // Leave the last known value and say so rather than inventing one.
                        Err(e) => eprintln!("batcher: treasury balance check failed: {e}"),
                    }
                    std::thread::sleep(Duration::from_secs(60));
                }
            });
        }

        let store_bg = store.clone();
        let key = api_key.clone();
        std::thread::spawn(move || loop {
            std::thread::sleep(Duration::from_millis(interval_ms));
            let empty = store_bg.lock().unwrap().pending.is_empty();
            if empty {
                continue;
            }
            if let Err(e) = flush_batch(&store_bg, &signer, &rpc, key.as_deref(), max_leaves) {
                eprintln!("batcher: flush failed: {e}");
            }
        });
    }

    for mut req in server.incoming_requests() {
        let method = req.method().clone();
        let url = req.url().to_string();
        let (code, body): (u16, String) = match (method, url.as_str()) {
            (tiny_http::Method::Post, "/leaf") => {
                let mut buf = String::new();
                if req.as_reader().read_to_string(&mut buf).is_err() {
                    (400, err_json("unreadable body"))
                } else {
                    match parse_and_verify(&buf) {
                        Ok((leaf, _)) => {
                            let seal_id = hex::encode(leaf.leaf.seal_id);
                            let leaf_hash = leaf.leaf.leaf_hash();
                            if let Err(e) = validate_shard(shard_id, &leaf.leaf.seal_id) {
                                (409, err_json(&e))
                            } else {
                                let mut s = store.lock().unwrap();
                                let known = s.proofs.contains_key(&seal_id)
                                    || s.pending.iter().any(|p| p.leaf.leaf.seal_id == leaf.leaf.seal_id);
                                if known {
                                    (
                                        200,
                                        serde_json::json!({ "queued": true, "seal_id": seal_id }).to_string(),
                                    )
                                } else if s.pending.len() >= MAX_PENDING {
                                    // Backlog ceiling — anchoring is not keeping up (a dry treasury
                                    // looks exactly like this). Say so instead of queueing into an
                                    // OOM; the message itself still gets delivered unbatched.
                                    s.dropped_overflow += 1;
                                    (503, err_json("batcher backlog full — leaf not queued"))
                                } else if let Err(e) = s.save_leaf(&leaf) {
                                    // Never acknowledge a leaf a restart would lose. The apps
                                    // move on to the next batcher in their list.
                                    eprintln!("batcher: could not save leaf {}: {e}", &seal_id[..12]);
                                    (503, err_json("batcher could not save the leaf — try another batcher"))
                                } else {
                                    s.pending.push(Pending { leaf, leaf_hash });
                                    (
                                        200,
                                        serde_json::json!({ "queued": true, "seal_id": seal_id }).to_string(),
                                    )
                                }
                            }
                        }
                        Err(e) => (400, err_json(&e)),
                    }
                }
            }
            (tiny_http::Method::Get, path) if path.starts_with("/proof/") => {
                let sid = &path["/proof/".len()..];
                match store.lock().unwrap().proofs.get(sid) {
                    Some(p) => (200, serde_json::to_string(p).unwrap_or_else(|_| "{}".into())),
                    // 425 Too Early: it is queued but its root has not been anchored yet
                    None => (425, err_json("not anchored yet")),
                }
            }
            (tiny_http::Method::Get, "/stats") => {
                let s = store.lock().unwrap();
                (
                    200,
                    serde_json::json!({
                        "pending": s.pending.len(),
                        "in_flight": s.in_flight,
                        "in_flight_signature": s.in_flight_signature,
                        "batches": s.batches,
                        "anchored": s.anchored,
                        "last_root": s.last_root.map(hex::encode),
                        "treasury_kak": s.treasury_kak.map(|b| b.to_string()),
                        "treasury_anchors_left": s.treasury_kak.map(|b| (b / crate::ANCHOR_TOTAL_COST_KAK.max(1)) as u64),
                        "treasury_checked_unix": s.treasury_checked_unix,
                        "rpc_pool_ready": s.rpc_pool_ready,
                        "rpc_checked_unix": s.rpc_checked_unix,
                        "anchor_failures": s.anchor_failures,
                        "last_anchor_error": s.last_anchor_error,
                        "dropped_overflow": s.dropped_overflow,
                        "anchor_cost_kak": crate::ANCHOR_TOTAL_COST_KAK as u64,
                        "shard": shard_id,
                        "shard_count": BATCH_SHARD_COUNT,
                    })
                    .to_string(),
                )
            }
            // Alerting endpoint: 200 healthy, 503 degraded. Something outside should page on
            // this — a batcher that cannot anchor keeps accepting leaves and answering 425,
            // so it fails silently unless the failure is exposed somewhere with a status code.
            (tiny_http::Method::Get, "/health") => {
                let s = store.lock().unwrap();
                let warn = treasury_warn_threshold();
                let mut problems: Vec<String> = Vec::new();
                let treasury_check_age = now_unix().saturating_sub(s.treasury_checked_unix);
                let rpc_check_age = now_unix().saturating_sub(s.rpc_checked_unix);
                if s.rpc_checked_unix == 0 {
                    problems.push("recent-blockhash RPC check has never completed".to_string());
                } else if rpc_check_age > TREASURY_CHECK_MAX_AGE_SECS {
                    problems.push(format!("recent-blockhash RPC check stale: {rpc_check_age}s old"));
                } else if !s.rpc_pool_ready {
                    problems.push("recent-blockhash RPC check failed".to_string());
                }
                if s.treasury_checked_unix == 0 {
                    problems.push("treasury/RPC check has never succeeded".to_string());
                } else if treasury_check_age > TREASURY_CHECK_MAX_AGE_SECS {
                    problems.push(format!("treasury/RPC check stale: {treasury_check_age}s old"));
                }
                match s.treasury_kak {
                    Some(bal) if bal < warn => {
                        problems.push(format!(
                            "treasury low: {bal} kak (~{} anchors left)",
                            bal / crate::ANCHOR_TOTAL_COST_KAK.max(1)
                        ));
                    }
                    Some(_) => {}
                    None => problems.push("treasury balance unknown".to_string()),
                }
                if s.anchor_failures > 0 {
                    problems.push(format!(
                        "{} consecutive anchor failures: {}",
                        s.anchor_failures,
                        s.last_anchor_error.as_deref().unwrap_or("unknown")
                    ));
                }
                if s.dropped_overflow > 0 {
                    problems.push(format!("{} leaves refused, backlog full", s.dropped_overflow));
                }
                let ok = problems.is_empty();
                (
                    if ok { 200 } else { 503 },
                    serde_json::json!({
                        "ok": ok,
                        "problems": problems,
                        "pending": s.pending.len(),
                        "in_flight": s.in_flight,
                        "treasury_kak": s.treasury_kak.map(|b| b.to_string()),
                        "rpc_pool_ready": s.rpc_pool_ready,
                        "rpc_checked_unix": s.rpc_checked_unix,
                        "shard": shard_id,
                        "shard_count": BATCH_SHARD_COUNT,
                    })
                    .to_string(),
                )
            }
            _ => (404, err_json("not found")),
        };
        let hdr = tiny_http::Header::from_bytes(&b"Content-Type"[..], &b"application/json"[..]).expect("static header");
        let _ = req.respond(
            tiny_http::Response::from_string(body)
                .with_status_code(code)
                .with_header(hdr),
        );
    }
    Ok(())
}

fn err_json(msg: &str) -> String {
    serde_json::json!({ "error": msg }).to_string()
}

#[cfg(test)]
mod tests {
    use seal_core::{seal_text_with_mode, verify_seal_inclusion, SealMode};
    use seal_crypto as sc;

    use super::*;

    #[test]
    fn a_pre_submit_failure_restores_the_drained_batch_in_order() {
        let (first, _) = a_leaf();
        let (accepted_while_flushing, _) = a_leaf();
        let first_id = first.leaf.seal_id;
        let later_id = accepted_while_flushing.leaf.seal_id;
        let first_hash = first.leaf.leaf_hash();
        let later_hash = accepted_while_flushing.leaf.leaf_hash();
        let store = Arc::new(Mutex::new(BatcherStore {
            pending: vec![Pending {
                leaf: accepted_while_flushing,
                leaf_hash: later_hash,
            }],
            ..BatcherStore::default()
        }));
        let error = restore_batch(
            &store,
            vec![Pending {
                leaf: first,
                leaf_hash: first_hash,
            }],
            "recent blockhash unavailable".to_string(),
        );
        let s = store.lock().unwrap();
        assert_eq!(s.pending.len(), 2);
        assert_eq!(s.pending[0].leaf.leaf.seal_id, first_id);
        assert_eq!(s.pending[1].leaf.leaf.seal_id, later_id);
        assert_eq!(s.anchor_failures, 1);
        assert_eq!(s.last_anchor_error.as_deref(), Some("recent blockhash unavailable"));
        assert!(error.to_string().contains("recent blockhash unavailable"));
    }

    #[test]
    fn a_sharded_batcher_rejects_a_leaf_for_another_shard() {
        let mut seal_id = [0u8; 32];
        seal_id[7] = 5;
        assert_eq!(validate_shard(Some(5), &seal_id), Ok(5));
        assert_eq!(validate_shard(None, &seal_id), Ok(5));
        assert!(validate_shard(Some(4), &seal_id).unwrap_err().contains("shard 5"));
    }

    fn a_leaf() -> (SignedLeaf, [u8; 32]) {
        let id = sc::SignId::generate();
        let dev = sc::SignId::generate();
        let bob = sc::DeviceKey::generate();
        let gw: Vec<[u8; 32]> = (0..3).map(|_| sc::random_32()).collect();
        let item = seal_text_with_mode(
            b"hi",
            &id,
            &dev,
            &bob.public(),
            sc::random_32(),
            &gw,
            2,
            100,
            100_000,
            SealMode::StrictSeal,
            0,
            0,
        )
        .unwrap();
        (item.signed_leaf, id.public())
    }

    fn body_for(leaf: &SignedLeaf, pubk: &[u8; 32]) -> String {
        serde_json::json!({
            "signed_leaf": serde_json::to_value(leaf).unwrap(),
            "sender_id_pub": hex::encode(pubk),
        })
        .to_string()
    }

    #[test]
    fn only_genuinely_signed_leaves_can_enter_a_batch() {
        let (leaf, pubk) = a_leaf();
        assert!(parse_and_verify(&body_for(&leaf, &pubk)).is_ok());

        // someone else's key does not vouch for this leaf
        let stranger = sc::SignId::generate().public();
        let e = parse_and_verify(&body_for(&leaf, &stranger)).unwrap_err();
        assert!(e.contains("identity commitment"), "{e}");

        // and an edited leaf no longer verifies under its own key
        let mut tampered = leaf.clone();
        tampered.leaf.expires_at_slot += 1;
        let e = parse_and_verify(&body_for(&tampered, &pubk)).unwrap_err();
        assert!(e.contains("invalid sender signature"), "{e}");
    }

    #[test]
    fn a_batch_gives_every_leaf_a_proof_that_verifies() {
        // what the flush loop builds, checked the way a recipient would check it
        let leaves: Vec<(SignedLeaf, [u8; 32])> = (0..9).map(|_| a_leaf()).collect();
        let hashes: Vec<[u8; 32]> = leaves.iter().map(|(l, _)| l.leaf.leaf_hash()).collect();
        let root = seal_batch_root(&hashes);

        for (i, h) in hashes.iter().enumerate() {
            let path = seal_batch_proof(&hashes, i).expect("path");
            assert!(
                verify_seal_inclusion(h, &path, i as u32, hashes.len() as u32, &root),
                "leaf {i} of {} failed to verify",
                hashes.len()
            );
        }
        // 9 messages, one root — that is the whole point
        assert_eq!(hashes.len(), 9);
    }

    fn proof_for(leaf: &SignedLeaf) -> SealProof {
        let h = leaf.leaf.leaf_hash();
        SealProof {
            seal_id: leaf.leaf.seal_id,
            leaf_hash: h,
            merkle_path: Vec::new(),
            leaf_index: 0,
            leaf_count: 1,
            seal_root: seal_batch_root(&[h]),
            finalized_slot: 42,
            anchor_signature: "sig".into(),
            anchor_tx_hash: "hash".into(),
        }
    }

    /// A restart re-queues every acknowledged leaf that has no proof, keeps serving every proof
    /// already published, and queues nothing twice.
    #[test]
    fn a_restart_keeps_the_queue_and_the_published_proofs() {
        let dir = crate::durable::test_dir("batcher-restart");
        let (a, _) = a_leaf();
        let (b, _) = a_leaf();
        let (c, _) = a_leaf();
        {
            let mut s = BatcherStore::load(dir.clone());
            for leaf in [&a, &b, &c, &b] {
                s.save_leaf(leaf).unwrap(); // `b` twice: a client retry
            }
            // `a` was anchored before the restart
            let sid_a = hex::encode(a.leaf.seal_id);
            s.proofs.insert(sid_a.clone(), proof_for(&a));
            assert!(s.save_proofs(&[sid_a]));
        } // the old process is gone

        let s = BatcherStore::load(dir.clone());
        let queued: Vec<[u8; 32]> = s.pending.iter().map(|p| p.leaf.leaf.seal_id).collect();
        assert_eq!(queued, vec![b.leaf.seal_id, c.leaf.seal_id], "in order, once each, without the anchored one");
        assert_eq!(s.pending[0].leaf_hash, b.leaf.leaf_hash());
        let proof = &s.proofs[&hex::encode(a.leaf.seal_id)];
        assert_eq!(proof.finalized_slot, 42);
        // the start-up compaction left exactly the queue in the log
        assert_eq!(crate::durable::read_lines(&dir.join(LEAVES_LOG)).len(), 2);
        let _ = std::fs::remove_dir_all(&dir);
    }

    /// After a batch's proofs are saved, the leaf log shrinks to the leaves still waiting.
    #[test]
    fn an_anchored_batch_leaves_only_the_waiting_leaves_in_the_log() {
        let dir = crate::durable::test_dir("batcher-compact");
        let (a, _) = a_leaf();
        let (b, _) = a_leaf();
        let mut s = BatcherStore::load(dir.clone());
        s.save_leaf(&a).unwrap();
        s.save_leaf(&b).unwrap();
        // `a` went out in a batch and was anchored; `b` arrived meanwhile and still waits
        s.pending.push(Pending { leaf_hash: b.leaf.leaf_hash(), leaf: b.clone() });
        let sid_a = hex::encode(a.leaf.seal_id);
        s.proofs.insert(sid_a.clone(), proof_for(&a));
        assert!(s.save_proofs(&[sid_a]));
        s.rewrite_leaf_log().unwrap();
        let lines = crate::durable::read_lines(&dir.join(LEAVES_LOG));
        assert_eq!(lines.len(), 1);
        assert_eq!(serde_json::from_str::<SignedLeaf>(&lines[0]).unwrap().leaf.seal_id, b.leaf.seal_id);
        let _ = std::fs::remove_dir_all(&dir);
    }
}

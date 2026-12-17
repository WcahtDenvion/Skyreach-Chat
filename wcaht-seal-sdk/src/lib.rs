//! Real WCAHT integration for Denvion SplitSeal.
//!
//! - [`WcahtRpc`] reads LIVE finality (`/health` → `finalized_slot`) and submits
//!   anchor transactions to a running WCAHT node (default N1 `http://127.0.0.1:8901`).
//! - [`WcahtSealChain`] implements [`seal_core::SealChain`], so the SAME `try_open`
//!   used with the mock now gates on REAL chain finality.
//! - [`AnchorSigner`] builds + signs a WCAHT Transfer that anchors a seal leaf hash
//!   (byte-exact replica of the runtime `TX::v2` canonical preimage).
//!
//! v1 anchors a seal by committing the leaf hash as the recipient address of a tiny
//! transfer; the native `SEAL_ROOT` transaction (spec §9) is the eventual upgrade and
//! slots in behind the same `SealChain` trait.

use std::collections::HashMap;
use std::sync::Mutex;
use std::time::Duration;

use anyhow::{anyhow, Result};
use ed25519_dalek::{Signer, SigningKey};
use seal_core::{SealChain, SealProof, SealStatus};
use serde_json::{json, Value};

pub mod batcher;
pub mod directory;
pub mod durable;
pub mod gateway_service;
mod push;
pub mod relay;
pub mod stats;

// ───────────────────────────── live RPC client ──────────────────────────────

pub struct WcahtRpc {
    base: String,
    http: reqwest::blocking::Client,
}

impl WcahtRpc {
    pub fn new(base_url: &str) -> Self {
        Self {
            base: base_url.trim_end_matches('/').to_string(),
            http: reqwest::blocking::Client::builder()
                .timeout(Duration::from_secs(10))
                .build()
                .expect("http client"),
        }
    }

    /// A client for `base_url` that shares `http` (and so its open keep-alive connections)
    /// with other clients. Building a fresh `reqwest` client per call, as the pool used to,
    /// paid a new TCP connection for every chain read: about 0.25 s each from the far server.
    pub fn with_client(base_url: &str, http: reqwest::blocking::Client) -> Self {
        Self {
            base: base_url.trim_end_matches('/').to_string(),
            http,
        }
    }

    /// The node URL this client talks to, so a caller can build a second client for a
    /// side-channel (e.g. balance polling) without re-reading the environment.
    pub fn base_url(&self) -> &str {
        &self.base
    }

    fn get_json(&self, path: &str) -> Result<Value> {
        Ok(self
            .http
            .get(format!("{}{}", self.base, path))
            .send()?
            .error_for_status()?
            .json()?)
    }

    /// REAL WCAHT finality — the slot the chain has finalised (spec §9.3 FINALISED gate).
    pub fn finalized_slot(&self) -> Result<u64> {
        self.get_json("/health")?
            .get("finalized_slot")
            .and_then(Value::as_u64)
            .ok_or_else(|| anyhow!("no finalized_slot in /health"))
    }

    pub fn wall_clock_slot(&self) -> Result<u64> {
        let v = self.get_json("/health")?;
        v.pointer("/consensus_clock/wall_clock_slot")
            .and_then(Value::as_u64)
            .or_else(|| v.get("slot").and_then(Value::as_u64))
            .ok_or_else(|| anyhow!("no wall_clock_slot in /health"))
    }

    /// An account's balance in kak. The node answers `/balance/<addr>` with a bare number,
    /// but tolerate an object form too so this keeps working if that endpoint is ever wrapped.
    ///
    /// Read this from a node you trust: a balance is only ever a hint here (it drives the
    /// low-treasury warning), never a precondition for anchoring, so a stale or lying answer
    /// can delay an alert but cannot cause a message to be dropped. Nodes have been observed
    /// serving a stale balance for up to a minute after a transaction lands.
    pub fn balance(&self, address: &str) -> Result<u128> {
        let v = self.get_json(&format!("/balance/{address}"))?;
        v.as_u64()
            .or_else(|| v.get("balance").and_then(Value::as_u64))
            .map(u128::from)
            .or_else(|| v.as_str().and_then(|s| s.parse::<u128>().ok()))
            .ok_or_else(|| anyhow!("no balance in /balance/{address} response"))
    }

    /// `(recent_blockhash_hex, last_valid_slot)` for signing an anchor tx.
    pub fn recent_blockhash(&self) -> Result<(String, u64)> {
        let v = self.get_json("/blockchain/recent_blockhash")?;
        let bh = v
            .get("recent_blockhash")
            .and_then(Value::as_str)
            .ok_or_else(|| anyhow!("no recent_blockhash"))?
            .to_string();
        let lvs = v
            .get("last_valid_slot")
            .and_then(Value::as_u64)
            .unwrap_or(0);
        Ok((bh, lvs))
    }

    /// Submit a signed transfer JSON to `/transactions/submit`. `api_key` is the
    /// node's SubmitTransaction API key (WCAHT security_config).
    /// Submit a signed transaction.
    ///
    /// Tries the admin endpoint when an API key is supplied, then falls back to the PUBLIC
    /// JSON-RPC `sendTransaction`, which needs no key. The live nodes reject the documented
    /// default admin key, so a service without the real one would otherwise be unable to
    /// submit anything at all.
    pub fn submit_tx(&self, tx: &Value, api_key: Option<&str>) -> Result<Value> {
        if let Some(k) = api_key {
            let resp = self
                .http
                .post(format!("{}/transactions/submit", self.base))
                .header("x-api-key", k)
                .json(tx)
                .send()?;
            if resp.status().is_success() {
                return Ok(resp.json().unwrap_or(Value::Null));
            }
        }
        self.submit_tx_rpc(tx)
    }

    /// Public JSON-RPC submission — no admin key required.
    pub fn submit_tx_rpc(&self, tx: &Value) -> Result<Value> {
        // The node expects the signed tx as a JSON *string* param, not an object —
        // params: [tx_data]. Passing the object yields -32602 "Expected [tx_data] params".
        let tx_json = serde_json::to_string(tx)?;
        let body = serde_json::json!({
            "jsonrpc": "2.0", "id": 1, "method": "sendTransaction", "params": [tx_json],
        });
        let resp = self
            .http
            .post(format!("{}/rpc", self.base))
            .json(&body)
            .send()?;
        let status = resp.status();
        let out: Value = resp.json().unwrap_or(Value::Null);
        if !status.is_success() || out.get("error").is_some() {
            return Err(anyhow!("submit rejected ({status}): {out}"));
        }
        Ok(out)
    }

    /// GET `/transaction/:signature` — the confirmed tx JSON (`{"status":"confirmed","slot":N,…}`).
    /// Errors while the tx is not yet found (404), which the caller polls through.
    pub fn transaction(&self, signature: &str) -> Result<Value> {
        self.get_json(&format!("/transaction/{signature}"))
    }
}

// ───────────────── dynamic permissionless validator discovery ────────────────

struct RpcPoolState {
    urls: Vec<String>,
    refreshed_at: std::time::Instant,
}

/// A failover RPC pool whose membership follows WCAHT's gossip-backed validator set.
///
/// Configured URLs are bootstrap roots only. Every 30 seconds the pool asks one reachable
/// member for `/api/cluster/validators`, admits only online voting validators whose own
/// `/health` reports chain 7789, and removes validators no longer present. The last healthy
/// snapshot remains available during a temporary discovery outage.
pub struct WcahtRpcPool {
    bootstrap: Vec<String>,
    state: Mutex<RpcPoolState>,
    /// Set once a background thread keeps the membership fresh; calls then never refresh inline.
    background_refresh: std::sync::atomic::AtomicBool,
    discovery_http: reqwest::blocking::Client,
    /// One client for every chain call, so connections to the validators are reused.
    http: reqwest::blocking::Client,
}

impl WcahtRpcPool {
    pub fn new(urls: Vec<String>) -> Self {
        let bootstrap = normalise_rpc_urls(urls);
        let state_urls = bootstrap.clone();
        Self {
            bootstrap,
            state: Mutex::new(RpcPoolState {
                urls: state_urls,
                // Force discovery on the first operation.
                refreshed_at: std::time::Instant::now() - Duration::from_secs(31),
            }),
            background_refresh: std::sync::atomic::AtomicBool::new(false),
            discovery_http: reqwest::blocking::Client::builder()
                .connect_timeout(Duration::from_secs(2))
                .timeout(Duration::from_secs(3))
                .build()
                .expect("RPC discovery client"),
            http: reqwest::blocking::Client::builder()
                .connect_timeout(Duration::from_secs(3))
                .timeout(Duration::from_secs(10))
                .tcp_nodelay(true)
                .build()
                .expect("RPC client"),
        }
    }

    pub fn from_env() -> Option<Self> {
        let raw = std::env::var("WCAHT_RPC_URLS")
            .ok()
            .or_else(|| std::env::var("WCAHT_RPC").ok())?;
        let urls = raw
            .split(',')
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string)
            .collect();
        let pool = Self::new(urls);
        if pool.bootstrap.is_empty() {
            None
        } else {
            Some(pool)
        }
    }

    /// Refresh the membership on a background thread every 30 seconds from now on.
    ///
    /// Without this the refresh (a membership read plus a health probe of every validator) ran
    /// inside whichever call came first after 30 s. On a quiet service that is nearly every
    /// anchor, adding about a second from a far server to the message being anchored.
    pub fn start_background_refresh(self: &std::sync::Arc<Self>) {
        use std::sync::atomic::Ordering;
        if self.background_refresh.swap(true, Ordering::SeqCst) {
            return; // already running
        }
        let pool = std::sync::Arc::downgrade(self);
        std::thread::spawn(move || loop {
            let Some(pool) = pool.upgrade() else { return };
            pool.refresh();
            drop(pool);
            std::thread::sleep(Duration::from_secs(30));
        });
    }

    pub fn urls(&self) -> Vec<String> {
        let due = !self.background_refresh.load(std::sync::atomic::Ordering::SeqCst)
            && self
                .state
                .lock()
                .map(|state| state.refreshed_at.elapsed() >= Duration::from_secs(30))
                .unwrap_or(false);
        if due {
            self.refresh();
        }
        self.state
            .lock()
            .map(|state| state.urls.clone())
            .unwrap_or_else(|_| self.bootstrap.clone())
    }

    pub fn finalized_slot(&self) -> Result<u64> {
        self.try_each("finalized slot", |rpc| rpc.finalized_slot())
    }

    pub fn wall_clock_slot(&self) -> Result<u64> {
        self.try_each("wall-clock slot", |rpc| rpc.wall_clock_slot())
    }

    pub fn balance(&self, address: &str) -> Result<u128> {
        self.try_each("balance", |rpc| rpc.balance(address))
    }

    pub fn recent_blockhash(&self) -> Result<(String, u64)> {
        self.try_each("recent blockhash", |rpc| rpc.recent_blockhash())
    }

    pub fn submit_tx(&self, tx: &Value, api_key: Option<&str>) -> Result<Value> {
        self.try_each("transaction submission", |rpc| rpc.submit_tx(tx, api_key))
    }

    /// Hand the SAME signed transaction to every validator at once; Ok once any accepted it.
    ///
    /// Measured 2026-12-02: an anchor submitted only to the validator next to the European chat
    /// server waited 4-10 s for a block, against under 1 s near the other server. Sent to all,
    /// whichever validator produces the next block includes it. Safe because it is one signed
    /// transaction: nodes reject a copy they already hold ("Duplicate transaction") and block
    /// production and apply both drop a transaction that is already in a block. A "duplicate"
    /// answer therefore also counts as accepted: that node already has it.
    pub fn submit_tx_all(&self, tx: &Value, api_key: Option<&str>) -> Result<Value> {
        let urls: Vec<String> = self.urls().into_iter().take(8).collect();
        if urls.len() <= 1 {
            return self.submit_tx(tx, api_key);
        }
        let (answers_tx, answers) = std::sync::mpsc::channel();
        for base in urls {
            let answers_tx = answers_tx.clone();
            let rpc = WcahtRpc::with_client(&base, self.http.clone());
            let tx = tx.clone();
            let api_key = api_key.map(str::to_string);
            std::thread::spawn(move || {
                let _ = answers_tx.send((base, rpc.submit_tx(&tx, api_key.as_deref())));
            });
        }
        drop(answers_tx);
        let mut errors = Vec::new();
        let mut known_duplicate = false;
        for (base, result) in answers {
            match result {
                Ok(v) => return Ok(v),
                Err(error) => {
                    let text = error.to_string();
                    known_duplicate |= text.to_ascii_lowercase().contains("duplicate");
                    errors.push(format!("{base}: {text}"));
                }
            }
        }
        if known_duplicate {
            return Ok(json!({ "status": "already-known" }));
        }
        Err(anyhow!(
            "transaction submission failed on every discovered validator: {}",
            errors.join("; ")
        ))
    }

    /// Look a transaction up on every validator at once and return the first answer that shows
    /// it landed (else any answer, else every error). One at a time, a validator that does not
    /// have it yet (or holds another lane) cost a full round trip before the next was asked,
    /// and the batcher repeats this lookup every 250 ms while it waits for its anchor.
    pub fn transaction(&self, signature: &str) -> Result<Value> {
        let urls = self.urls();
        if urls.len() <= 1 {
            return self.try_each("transaction lookup", |rpc| rpc.transaction(signature));
        }
        let (tx, rx) = std::sync::mpsc::channel();
        for base in urls {
            let tx = tx.clone();
            let rpc = WcahtRpc::with_client(&base, self.http.clone());
            let signature = signature.to_string();
            std::thread::spawn(move || {
                // The receiver is gone once an earlier answer was used: nothing left to do.
                let _ = tx.send((base, rpc.transaction(&signature)));
            });
        }
        drop(tx);
        let mut answered: Option<Value> = None;
        let mut errors = Vec::new();
        for (base, result) in rx {
            match result {
                Ok(v) if seal_core::anchor_status_has_landed(v.get("status").and_then(Value::as_str)) => {
                    return Ok(v)
                }
                Ok(v) => {
                    answered.get_or_insert(v);
                }
                Err(error) => errors.push(format!("{base}: {error}")),
            }
        }
        answered.ok_or_else(|| {
            anyhow!(
                "transaction lookup failed on every discovered validator: {}",
                errors.join("; ")
            )
        })
    }

    /// Try each validator, nearest first, until one answers.
    fn try_each<T>(
        &self,
        operation: &str,
        mut call: impl FnMut(&WcahtRpc) -> Result<T>,
    ) -> Result<T> {
        let mut errors = Vec::new();
        for base in self.urls() {
            let rpc = WcahtRpc::with_client(&base, self.http.clone());
            match call(&rpc) {
                Ok(value) => return Ok(value),
                Err(error) => errors.push(format!("{base}: {error}")),
            }
        }
        Err(anyhow!(
            "{operation} failed on every discovered validator: {}",
            errors.join("; ")
        ))
    }

    fn refresh(&self) {
        let previous = self
            .state
            .lock()
            .map(|state| state.urls.clone())
            .unwrap_or_default();
        let known = normalise_rpc_urls(
            previous
                .iter()
                .cloned()
                .chain(self.bootstrap.iter().cloned())
                .collect(),
        );
        let mut advertised = Vec::new();
        let mut received_membership = false;

        for base in &known {
            let response = self
                .discovery_http
                .get(format!("{base}/api/cluster/validators"))
                .send()
                .and_then(reqwest::blocking::Response::error_for_status);
            let Ok(body) = response.and_then(|response| response.json::<Value>()) else {
                continue;
            };
            advertised.push(base.clone()); // a source omits its own http_url
            advertised.extend(cluster_rpc_urls(&body));
            received_membership = true;
            break;
        }

        let candidates = if received_membership {
            normalise_rpc_urls(advertised)
        } else {
            known
        };
        // Bound the client pool while probing in parallel: a 200-validator committee must
        // not turn one offline member into 200 sequential timeout windows.
        let mut healthy: Vec<(String, Duration)> = std::thread::scope(|scope| {
            let probes: Vec<_> = candidates
                .into_iter()
                .take(16)
                .map(|base| {
                    let check = base.clone();
                    (base, scope.spawn(move || self.is_healthy_validator(&check)))
                })
                .collect();
            probes
                .into_iter()
                .filter_map(|(base, probe)| probe.join().ok().flatten().map(|rtt| (base, rtt)))
                .collect()
        });
        // Nearest first: every call goes to the first validator that answers, so ordering by
        // the probe's round trip keeps the far server's chain reads on its closest validator.
        healthy.sort_by_key(|(_, rtt)| *rtt);
        let healthy: Vec<String> = healthy.into_iter().map(|(base, _)| base).collect();

        if let Ok(mut state) = self.state.lock() {
            if !healthy.is_empty() {
                state.urls = healthy;
            }
            state.refreshed_at = std::time::Instant::now();
        }
    }

    /// `Some(round trip)` for an online voting validator of this chain, else `None`.
    fn is_healthy_validator(&self, base: &str) -> Option<Duration> {
        let started = std::time::Instant::now();
        let health = self
            .discovery_http
            .get(format!("{base}/health"))
            .send()
            .and_then(reqwest::blocking::Response::error_for_status)
            .and_then(|response| response.json::<Value>());
        let rtt = started.elapsed();
        let Ok(health) = health else { return None };
        let healthy = health.get("status").and_then(Value::as_str) == Some("ok")
            && health
                .pointer("/consensus_clock/evm_chain_id")
                .and_then(Value::as_u64)
                == Some(7789)
            && health
                .pointer("/node/is_voting_validator")
                .and_then(Value::as_bool)
                == Some(true)
            && health
                .get("finalized_slot")
                .and_then(Value::as_u64)
                .is_some_and(|slot| slot > 0);
        healthy.then_some(rtt)
    }
}

fn normalise_rpc_urls(values: Vec<String>) -> Vec<String> {
    let mut out = Vec::new();
    for raw in values {
        let raw = raw.trim().trim_end_matches('/');
        let Ok(url) = reqwest::Url::parse(raw) else {
            continue;
        };
        if !matches!(url.scheme(), "http" | "https")
            || !url.username().is_empty()
            || url.password().is_some()
        {
            continue;
        }
        let Some(host) = url.host_str() else { continue };
        let Some(port) = url.port() else { continue };
        if port < 1024 {
            continue;
        }
        let host = if host.contains(':') {
            format!("[{host}]")
        } else {
            host.to_string()
        };
        let base = format!("{}://{}:{}", url.scheme(), host, port);
        if !out.contains(&base) {
            out.push(base);
        }
    }
    out
}

fn cluster_rpc_urls(body: &Value) -> Vec<String> {
    let values = body
        .get("validators")
        .and_then(Value::as_array)
        .into_iter()
        .flatten()
        .filter(|validator| validator.get("is_online").and_then(Value::as_bool) == Some(true))
        .filter_map(|validator| validator.get("http_url").and_then(Value::as_str))
        .map(str::to_string)
        .collect();
    normalise_rpc_urls(values)
}

// ─────────────────────────── anchor transaction signer ──────────────────────

/// Signs the anchor transfer with a funded WCAHT account key.
pub struct AnchorSigner {
    sk: SigningKey,
    from_b58: String,
}

/// A plain transfer's derived compute floor in the runtime. Declaring this (rather than the
/// generic 200,000) is what keeps an anchor at the 5,000-kak signature floor.
pub const ANCHOR_COMPUTE_UNITS: u64 = 5_000;
/// The consensus minimum fee for a transfer at that budget.
pub const ANCHOR_MIN_FEE: u64 = 5_000;
/// What an anchor actually moves. The destination is derived from a hash, so nobody holds its
/// key and this amount is unspendable forever — it should be the least the chain will accept.
/// That is the chain's account minimum: a smaller first payment to a new address is refused from
/// slot 16,070,400 (`ACCOUNT_MINIMUM_KAK`, 0.001 WCAHT).
pub const ANCHOR_AMOUNT_KAK: u128 = 1_000_000;
/// What anchors sent before the chain's account minimum. Those transactions stay valid.
pub const LEGACY_ANCHOR_AMOUNT_KAK: u64 = 1;

/// Whether a transaction's amount is one an anchor sends.
pub fn anchor_amount_is_valid(amount: u64) -> bool {
    amount == ANCHOR_AMOUNT_KAK as u64 || amount == LEGACY_ANCHOR_AMOUNT_KAK
}
/// What one anchoring transaction costs the treasury, all in.
pub const ANCHOR_TOTAL_COST_KAK: u128 = ANCHOR_MIN_FEE as u128 + ANCHOR_AMOUNT_KAK;

impl AnchorSigner {
    pub fn from_seed(seed: &[u8; 32]) -> Self {
        let sk = SigningKey::from_bytes(seed);
        let from_b58 = bs58::encode(sk.verifying_key().to_bytes()).into_string();
        Self { sk, from_b58 }
    }
    pub fn address(&self) -> &str {
        &self.from_b58
    }

    /// Build + sign a generic Transfer — the on-chain primitive under both anchoring
    /// and gateway staking. Returns tx JSON ready for `/transactions/submit`.
    pub fn transfer_tx(
        &self,
        to_b58: &str,
        amount: u128,
        recent_blockhash_hex: &str,
        last_valid_slot: u64,
        timestamp: u64,
        fee: u64,
    ) -> Result<Value> {
        self.transfer_tx_with_cu(
            to_b58,
            amount,
            recent_blockhash_hex,
            last_valid_slot,
            timestamp,
            fee,
            200_000,
        )
    }

    /// As `transfer_tx`, but declaring the compute budget explicitly.
    ///
    /// This matters for cost, not just tidiness. The runtime charges
    /// `max(base_signature_fee, declared_cu.max(derived_floor) * price_per_cu)`, and a plain
    /// transfer's derived floor is only 5,000 CU. Declaring 200,000 therefore makes an anchor
    /// cost 200,000 kak instead of the 5,000 floor — 40x, for nothing.
    #[allow(clippy::too_many_arguments)]
    pub fn transfer_tx_with_cu(
        &self,
        to_b58: &str,
        amount: u128,
        recent_blockhash_hex: &str,
        last_valid_slot: u64,
        timestamp: u64,
        fee: u64,
        compute_units: u64,
    ) -> Result<Value> {
        let rbh = decode_32(recent_blockhash_hex)?;
        let priority_fee: u64 = 0;

        let preimage = canonical_bytes_v2(
            &rbh,
            &self.from_b58,
            to_b58,
            amount,
            fee,
            compute_units,
            priority_fee,
            last_valid_slot,
            timestamp,
        );
        let signature = bs58::encode(self.sk.sign(&preimage).to_bytes()).into_string();
        let tx_hash = hex::encode(blake3::hash(&preimage).as_bytes());

        Ok(json!({
            "recent_blockhash": recent_blockhash_hex,
            "last_valid_slot": last_valid_slot,
            "from": self.from_b58,
            "to": to_b58,
            "amount": amount,
            "compute_units": compute_units,
            "fee": fee,
            "signature": signature,
            "public_key": self.from_b58,
            "timestamp": timestamp,
            "tx_hash": tx_hash,
            "processor": null,
            "wasm": null,
            "priority_fee": priority_fee,
            "idempotency_key": null,
            "transaction_type": "Transfer",
            "read_set": [],
            "write_set": [],
            "kv_access_list": [],
            "token_op": null,
            "vote_data": null
        }))
    }

    /// Anchor a seal leaf hash on-chain (committed as the recipient address).
    pub fn anchor_tx(
        &self,
        leaf_hash: &[u8; 32],
        recent_blockhash_hex: &str,
        last_valid_slot: u64,
        timestamp: u64,
        fee: u64,
    ) -> Result<Value> {
        self.transfer_tx_with_cu(
            &bs58::encode(leaf_hash).into_string(),
            ANCHOR_AMOUNT_KAK,
            recent_blockhash_hex,
            last_valid_slot,
            timestamp,
            fee,
            // an anchor is a plain transfer — declare the transfer floor, not 200k
            ANCHOR_COMPUTE_UNITS,
        )
    }

    /// Bond a gateway on-chain: lock `bond` into the gateway's deterministic stake
    /// escrow (backs `GatewayRegistry::stake` with a real finalized transfer).
    pub fn stake_anchor_tx(
        &self,
        gateway_id: &[u8; 32],
        bond: u128,
        recent_blockhash_hex: &str,
        last_valid_slot: u64,
        timestamp: u64,
        fee: u64,
    ) -> Result<Value> {
        self.transfer_tx(
            &gateway_escrow_address(gateway_id),
            bond,
            recent_blockhash_hex,
            last_valid_slot,
            timestamp,
            fee,
        )
    }
}

/// Deterministic, unspendable on-chain stake-escrow address for a gateway. Bonding is a
/// transfer here; the funds are locked (no one holds this address's key), and the bond
/// is attributable to `gateway_id` via the derivation.
pub fn gateway_escrow_address(gateway_id: &[u8; 32]) -> String {
    bs58::encode(seal_core_hash(gateway_id)).into_string()
}

fn seal_core_hash(gateway_id: &[u8; 32]) -> [u8; 32] {
    // BLAKE3(domain || 0x1f || gateway_id), matching the seal-crypto convention.
    let mut h = blake3::Hasher::new();
    h.update(b"DSCP-2/gw-escrow");
    h.update(&[0x1f]);
    h.update(gateway_id);
    *h.finalize().as_bytes()
}

fn decode_32(hex_str: &str) -> Result<[u8; 32]> {
    hex::decode(hex_str.trim_start_matches("0x"))?
        .try_into()
        .map_err(|_| anyhow!("recent_blockhash must be 32 bytes"))
}

/// EXACT replica of WCAHT `Transaction::canonical_bytes()` (`TX::v2`) for a simple
/// Transfer with empty access lists and no token/wasm/vote/idempotency payload.
/// Must match the runtime byte-for-byte or the node rejects the signature.
#[allow(clippy::too_many_arguments)]
fn canonical_bytes_v2(
    rbh: &[u8; 32],
    from: &str,
    to: &str,
    amount: u128,
    fee: u64,
    cu: u64,
    priority_fee: u64,
    last_valid_slot: u64,
    timestamp: u64,
) -> Vec<u8> {
    let mut v = Vec::with_capacity(256);
    v.extend_from_slice(b"TX::v2|");
    v.extend_from_slice(rbh);
    v.push(b'|');
    let fb = from.as_bytes();
    v.extend_from_slice(&(fb.len() as u32).to_le_bytes());
    v.extend_from_slice(fb);
    let tb = to.as_bytes();
    v.extend_from_slice(&(tb.len() as u32).to_le_bytes());
    v.extend_from_slice(tb);
    v.extend_from_slice(&amount.to_le_bytes());
    v.extend_from_slice(&fee.to_le_bytes());
    v.extend_from_slice(&cu.to_le_bytes());
    v.extend_from_slice(&0u32.to_le_bytes()); // read_set count
    v.extend_from_slice(&0u32.to_le_bytes()); // write_set count
    v.extend_from_slice(&0u32.to_le_bytes()); // kv_access_list count
    v.extend_from_slice(&priority_fee.to_le_bytes());
    v.extend_from_slice(&last_valid_slot.to_le_bytes());
    v.extend_from_slice(&timestamp.to_le_bytes());
    v.push(0u8); // TransactionType::Transfer
    v.push(0u8); // wasm None
    v.push(0u8); // vote_data None
    v.push(0u8); // idempotency_key None
    v
}

// ─────────────────────── SealChain backed by live WCAHT ─────────────────────

/// A [`SealChain`] whose finality gate is the REAL WCAHT finalized slot. A seal is
/// FINALISED once the chain has finalised past the slot at which its anchor was
/// recorded.
pub struct WcahtSealChain {
    rpc: WcahtRpc,
    anchors: Mutex<HashMap<[u8; 32], ([u8; 32], u64)>>, // seal_id -> (leaf_hash, baseline_finalized_slot)
}

impl WcahtSealChain {
    pub fn new(base_url: &str) -> Self {
        Self {
            rpc: WcahtRpc::new(base_url),
            anchors: Mutex::new(HashMap::new()),
        }
    }
    pub fn rpc(&self) -> &WcahtRpc {
        &self.rpc
    }

    /// Verify a real on-chain anchor and return the slot it confirmed in.
    ///
    /// This is inclusion verification, not a promise: `anchor_tx` commits the leaf hash AS the
    /// recipient address, so a confirmed transaction whose destination equals `base58(leaf_hash)`
    /// is the chain itself attesting that THIS exact leaf existed by that slot. The caller can
    /// then gate opening on the chain having finalised past it, instead of trusting a gateway's
    /// word that finality happened.
    ///
    /// Returns `Ok(None)` when the anchor is unknown or not yet confirmed.
    pub fn verify_anchor(&self, leaf_hash: &[u8; 32], signature: &str) -> Result<Option<u64>> {
        let v = match self.rpc.transaction(signature) {
            Ok(v) => v,
            Err(_) => return Ok(None), // not found / not yet confirmed
        };
        if !seal_core::anchor_status_has_landed(v.get("status").and_then(|s| s.as_str())) {
            return Ok(None);
        }
        let dest = v
            .pointer("/transaction/message/instructions/0/parsed/info/destination")
            .and_then(|d| d.as_str())
            .ok_or_else(|| anyhow!("anchor tx has no destination"))?;
        // THE binding: the address the anchor paid IS the leaf hash. A tx for some other leaf,
        // however well-formed, does not verify this one.
        if dest != bs58::encode(leaf_hash).into_string() {
            return Err(anyhow!("anchor tx does not commit this leaf"));
        }
        Ok(v.get("slot").and_then(|s| s.as_u64()))
    }

    /// Record an on-chain anchor. Call AFTER the anchor tx is accepted. `leaf_hash`
    /// must equal `signed_leaf.leaf.leaf_hash()`.
    pub fn record_anchor(&self, seal_id: [u8; 32], leaf_hash: [u8; 32]) -> Result<()> {
        let baseline = self.rpc.finalized_slot()?;
        self.anchors
            .lock()
            .unwrap()
            .insert(seal_id, (leaf_hash, baseline));
        Ok(())
    }

    /// Record an anchor whose tx confirmed in `anchor_slot`; the seal opens once the
    /// chain finalises at or past that slot (the anchor's own block becomes final).
    pub fn record_anchor_at(&self, seal_id: [u8; 32], leaf_hash: [u8; 32], anchor_slot: u64) {
        self.anchors
            .lock()
            .unwrap()
            .insert(seal_id, (leaf_hash, anchor_slot.saturating_sub(1)));
    }
}

impl SealChain for WcahtSealChain {
    fn slot(&self) -> u64 {
        self.rpc.finalized_slot().unwrap_or(0)
    }
    fn status(&self, seal_id: &[u8; 32]) -> SealStatus {
        let guard = self.anchors.lock().unwrap();
        let Some(&(_, baseline)) = guard.get(seal_id) else {
            return SealStatus::Unknown;
        };
        match self.rpc.finalized_slot() {
            Ok(fin) if fin > baseline => SealStatus::Finalised,
            Ok(_) => SealStatus::Finalising,
            Err(_) => SealStatus::Unknown,
        }
    }
    fn proof(&self, seal_id: &[u8; 32]) -> Option<SealProof> {
        let guard = self.anchors.lock().unwrap();
        let &(leaf_hash, baseline) = guard.get(seal_id)?;
        let fin = self.rpc.finalized_slot().ok()?;
        if fin <= baseline {
            return None;
        }
        Some(SealProof {
            seal_id: *seal_id,
            leaf_hash,
            // A per-message anchor is a one-leaf batch: no siblings, and the root is that
            // leaf's batch root. A batched anchor supplies a real path — same check either way.
            merkle_path: Vec::new(),
            leaf_index: 0,
            leaf_count: 1,
            seal_root: seal_core::seal_batch_root(&[leaf_hash]),
            finalized_slot: fin,
            anchor_signature: String::new(),
            anchor_tx_hash: String::new(),
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn canonical_bytes_are_deterministic_and_prefixed() {
        let rbh = [7u8; 32];
        let a = canonical_bytes_v2(&rbh, "alice", "bob", 1, 5000, 200_000, 0, 10, 123);
        let b = canonical_bytes_v2(&rbh, "alice", "bob", 1, 5000, 200_000, 0, 10, 123);
        assert_eq!(a, b);
        assert!(a.starts_with(b"TX::v2|"));
    }

    /// The anchor destination is a hash-derived address nobody can spend from, so anything we
    /// send there is destroyed. Keep it at the consensus minimum (`amount > 0`) — if this ever
    /// drifts upward again it is a silent, permanent leak of one amount per batch.
    #[test]
    fn anchor_moves_the_least_the_chain_allows() {
        assert_eq!(ANCHOR_AMOUNT_KAK, 1_000_000,
            "anchor amount must stay at the consensus minimum"
        );
        assert!(
            ANCHOR_AMOUNT_KAK > 0,
            "consensus rejects a zero-amount Transfer"
        );
        assert_eq!(ANCHOR_TOTAL_COST_KAK, 1_005_000);

        let signer = AnchorSigner::from_seed(&[7u8; 32]);
        let tx = signer
            .anchor_tx(&[4u8; 32], &hex::encode([2u8; 32]), 100, 42, ANCHOR_MIN_FEE)
            .unwrap();
        assert_eq!(tx["amount"], serde_json::json!(ANCHOR_AMOUNT_KAK));
        assert_eq!(tx["fee"], serde_json::json!(ANCHOR_MIN_FEE));
        // the destination must still be the leaf hash itself — that IS the inclusion proof
        assert_eq!(
            tx["to"],
            serde_json::json!(bs58::encode([4u8; 32]).into_string())
        );
    }

    #[test]
    fn anchor_tx_has_required_fields() {
        let signer = AnchorSigner::from_seed(&[3u8; 32]);
        let tx = signer
            .anchor_tx(&[9u8; 32], &hex::encode([1u8; 32]), 100, 42, 5000)
            .unwrap();
        for f in [
            "from",
            "to",
            "signature",
            "tx_hash",
            "recent_blockhash",
            "transaction_type",
        ] {
            assert!(tx.get(f).is_some(), "missing {f}");
        }
        assert_eq!(tx["transaction_type"], "Transfer");
    }

    #[test]
    fn cluster_discovery_keeps_only_online_rpc_endpoints() {
        let body = serde_json::json!({
            "validators": [
                { "is_online": true, "http_url": "http://203.0.113.10:8901/" },
                { "is_online": false, "http_url": "http://203.0.113.11:8901" },
                { "is_online": true, "http_url": null },
                { "is_online": true, "http_url": "file:///tmp/not-an-rpc" }
            ]
        });
        assert_eq!(cluster_rpc_urls(&body), vec!["http://203.0.113.10:8901"]);
    }
}

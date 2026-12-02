//! Two-device smoke test of the LIVE delivery backend, exercising the EXACT mobile-app
//! wire path: Alice seals to Bob's device -> ships {seal_id,bundle} to the relay + the 3
//! shares to the gateways (+finalize) -> Bob polls HIS OWN mailbox tag -> collects the
//! released shares -> opens with his device seed. If the last line prints PASS, a message
//! sent on one device will show up + open on the other.
//!
//!   cargo run -p wcaht-seal-sdk --bin wcaht-seal-n6-e2e
//!
//! Each run anchors one real batch root on WCAHT (0.001005 WCAHT from the batcher's account).

use anyhow::{anyhow, Result};
use seal_core::*;
use seal_crypto as sc;
use serde_json::{json, Value};

/// The chat servers (relays, gateways, batchers): the two RPC servers since 2026-12, so chat
/// traffic never runs on a validator. Same layout as the apps' `Server` settings.
const CHAT_HOSTS: [&str; 2] = ["139.99.144.207", "51.89.43.171"]; // RPC1, RPC2
/// Any 2 of these 3 gateways open a message; RPC1 runs two of them.
const GATEWAYS: [&str; 3] = [
    "http://139.99.144.207:9201",
    "http://51.89.43.171:9201",
    "http://139.99.144.207:9202",
];
/// WCAHT validators, read only for the anchor's balance and transaction (chain data).
const CHAIN_HOSTS: [&str; 3] = ["139.99.150.23", "51.79.176.134", "51.79.162.80"];

fn main() -> Result<()> {
    // Replicated relays, one per chat server — ship the ciphertext to ALL, read from ALL (merge).
    let relays: Vec<String> = CHAT_HOSTS.iter().map(|h| format!("http://{h}:9200")).collect();
    let gateways: Vec<String> = GATEWAYS.iter().map(|g| g.to_string()).collect();
    println!("relays on {CHAT_HOSTS:?}, gateways {GATEWAYS:?} (any 2 of 3)");
    let http = reqwest::blocking::Client::builder()
        .timeout(std::time::Duration::from_secs(10))
        .build()?;

    // WCAHT_E2E_TO=<denvion: contact code> sends to a real app instead of a throwaway Bob, to time
    // delivery on a phone: the tool ships the message, prints the UTC send time, waits for the
    // anchor and stops (only the phone holds the key that opens it).
    let send_to = std::env::var("WCAHT_E2E_TO").ok().filter(|s| !s.trim().is_empty());
    let text = if send_to.is_some() { "Delivery timing test (Skyreach live test tool)" } else { "meet at the safehouse, 9pm" };
    println!("== two-device transfer test against the live chat servers ==");

    // --- Bob: the recipient (his device seed opens; his device pub is the address) ---
    let bob = Identity::generate("Bob");
    let bob_device_pub = match &send_to {
        Some(code) => ContactCard::decode(code.trim()).map_err(|e| anyhow!("WCAHT_E2E_TO: {e}"))?.device_pub,
        None => bob.device_pub(),
    };
    let bob_device_seed = bob.device_seed;
    match &send_to {
        Some(code) => println!("to the app at {}", ContactCard::decode(code.trim())?.address()),
        None => println!("Bob = {}", bob.address()),
    }

    // --- Alice seals to Bob's device (mirrors ss_seal_shippable) ---
    let sender_id = sc::SignId::generate();
    let sender_dev = sc::SignId::generate();
    let gw_ids: Vec<[u8; 32]> = (0..3).map(|_| sc::random_32()).collect();
    let tag = mailbox_tag(&bob_device_pub);
    let item = seal_text_with_mode(
        text.as_bytes(),
        &sender_id,
        &sender_dev,
        &bob_device_pub,
        tag,
        &gw_ids,
        2,
        100,
        100_000,
        SealMode::StrictSeal,
        0,
        0,
    )
    .map_err(|e| anyhow!("seal: {e}"))?;
    let seal_id_hex = hex::encode(item.signed_leaf.leaf.seal_id);
    let bundle = json!({
        "envelope": serde_json::to_value(&item.envelope)?,
        "signed_leaf": serde_json::to_value(&item.signed_leaf)?,
        "sender_id_pub": hex::encode(sender_id.public()),
    });
    println!("Alice sealed \"{text}\"  (seal {}…)", &seal_id_hex[..16]);

    // --- SHIP: {seal_id,bundle} -> EVERY relay (Bob's tag); shares -> gateways(+finalize) ---
    let item_json = json!({ "seal_id": seal_id_hex, "bundle": bundle });
    let mut relay_ok = 0;
    for r in &relays {
        if http
            .post(format!("{r}/inbox/{}", hex::encode(tag)))
            .json(&item_json)
            .send()
            .and_then(|x| x.error_for_status())
            .is_ok()
        {
            relay_ok += 1;
        }
    }
    // One signed leaf to the canonical batch shard, later hosts only as failover: one batch, one anchor.
    let started = std::time::Instant::now();
    let window = json!({
        "signed_leaf": serde_json::to_value(&item.signed_leaf)?,
        "sender_id_pub": hex::encode(sender_id.public()),
    });
    let hosts = CHAT_HOSTS;
    let shard = batch_shard_for_seal_id(&item.signed_leaf.leaf.seal_id) as usize;
    let batcher = (0..hosts.len())
        .map(|i| format!("http://{}:{}", hosts[(shard + i) % hosts.len()], 9400 + shard))
        .find(|batcher| {
            http.post(format!("{batcher}/leaf"))
                .json(&window)
                .send()
                .and_then(|x| x.error_for_status())
                .is_ok()
        })
        .ok_or_else(|| anyhow!("no batcher accepted the leaf"))?;
    println!("signed leaf -> shard {shard} at {batcher}");
    if send_to.is_some() {
        println!("SENT_UTC {} (ciphertext in the mailbox, leaf queued)", chrono_utc_now());
    }

    // The window travels as the signed leaf. A pending /finalize is normal, as in the app: gateways check the chain again at release.
    let mut finalize_status = Vec::new();
    for (i, share) in item.share_envelopes.iter().enumerate().take(3) {
        http.post(format!("{}/deposit", gateways[i]))
            .json(share)
            .send()?
            .error_for_status()?;
        let answer = http
            .post(format!("{}/finalize/{}", gateways[i], seal_id_hex))
            .json(&window)
            .send()?;
        finalize_status.push(answer.status().as_u16());
    }
    println!(
        "shipped: ciphertext -> {relay_ok}/{} relays, 3 shares -> gateways (finalize answered {finalize_status:?})",
        relays.len()
    );

    // --- The chain: the batch root anchored, the proof for this leaf, the transaction that commits it ---
    let deadline = std::time::Instant::now() + std::time::Duration::from_secs(180);
    let proof: Value = loop {
        let answer = http.get(format!("{batcher}/proof/{seal_id_hex}")).send()?;
        if answer.status().is_success() {
            break answer.json()?;
        }
        if std::time::Instant::now() > deadline {
            let stats: Value = http.get(format!("{batcher}/stats")).send()?.json()?;
            return Err(anyhow!("no anchored proof after 180 s; batcher stats: {stats}"));
        }
        std::thread::sleep(std::time::Duration::from_millis(500));
    };
    let parsed_proof: SealProof = serde_json::from_value(proof.clone())?;
    if parsed_proof.leaf_hash != item.signed_leaf.leaf.leaf_hash()
        || !verify_seal_inclusion(
            &parsed_proof.leaf_hash,
            &parsed_proof.merkle_path,
            parsed_proof.leaf_index,
            parsed_proof.leaf_count,
            &parsed_proof.seal_root,
        )
    {
        return Err(anyhow!("the proof does not put this leaf under its root"));
    }
    let root_address = bs58::encode(parsed_proof.seal_root).into_string();
    println!(
        "anchored after {:.1} s: root {}, leaf {} of {}, finalized slot {}",
        started.elapsed().as_secs_f32(),
        &root_address[..12],
        parsed_proof.leaf_index,
        parsed_proof.leaf_count,
        parsed_proof.finalized_slot
    );
    if send_to.is_some() {
        println!("ANCHORED_UTC {} — the app opens it on its next check from here", chrono_utc_now());
        return Ok(());
    }
    // Since the lane split (Nov 2026) a validator keeps only the accounts of its own lanes and
    // answers any other account with a plain-text "not held by this validator: ask a holder"
    // error. A non-JSON answer therefore means "not this validator's lane", not a failure.
    // A credit to an account in another lane lands a block or two after the transfer itself,
    // so the root's balance can read 0 for a few seconds after the anchor is final.
    let credit_deadline = std::time::Instant::now() + std::time::Duration::from_secs(20);
    let mut on_chain;
    let mut lane_holders;
    loop {
        on_chain = 0;
        lane_holders = 0;
        for host in CHAIN_HOSTS {
            let Ok(answer) = http.get(format!("http://{host}:8901/balance/{root_address}")).send() else {
                continue;
            };
            let Ok(balance) = answer.json::<Value>() else { continue };
            lane_holders += 1;
            if balance.as_u64().unwrap_or(0) > 0 {
                on_chain += 1;
            }
        }
        if on_chain > 0 || std::time::Instant::now() > credit_deadline {
            break;
        }
        std::thread::sleep(std::time::Duration::from_secs(1));
    }
    println!("the root's address holds its anchor on {on_chain} of the {lane_holders} validator(s) holding its lane");
    let signature = proof.get("anchor_signature").and_then(Value::as_str).unwrap_or_default();
    let mut transaction_seen = None;
    for host in CHAIN_HOSTS {
        let Ok(answer) = http
            .get(format!("http://{host}:8901/transaction/{signature}"))
            .send()
            .and_then(|r| r.json::<Value>())
        else {
            println!("transaction on {host}: no JSON answer");
            continue;
        };
        let destination = answer
            .pointer("/transaction/message/instructions/0/parsed/info/destination")
            .and_then(Value::as_str);
        println!(
            "transaction on {host}: status {:?}, slot {:?}, pays the root: {}",
            answer.get("status").and_then(Value::as_str),
            answer.get("slot").and_then(Value::as_u64),
            destination == Some(root_address.as_str())
        );
        if destination == Some(root_address.as_str()) {
            transaction_seen = Some(host);
        }
    }
    if on_chain == 0 {
        return Err(anyhow!("no validator shows the anchor"));
    }
    if transaction_seen.is_none() {
        println!("NOTE: no validator returned the anchor's transaction, so the app's anchored badge could not verify it");
    }

    // --- Bob: poll HIS OWN mailbox tag, fetch bundle, collect released shares, open ---
    let my_tag = mailbox_tag(&bob_device_pub);
    if my_tag != tag {
        return Err(anyhow!("recipient's own tag must equal the ship target"));
    }
    // read from ALL relays and merge (finds the message on whichever relay is up).
    let mut inbox: Vec<Value> = Vec::new();
    for r in &relays {
        if let Ok(resp) = http
            .get(format!("{r}/inbox/{}", hex::encode(my_tag)))
            .send()
        {
            if let Ok(items) = resp.json::<Vec<Value>>() {
                inbox.extend(items);
            }
        }
    }
    let got = inbox
        .iter()
        .find(|v| v.get("seal_id").and_then(Value::as_str) == Some(seal_id_hex.as_str()))
        .ok_or_else(|| anyhow!("Bob's inbox has no such seal"))?;
    println!(
        "Bob polled his inbox (all relays) -> {} item(s)",
        inbox.len()
    );

    let mut shares: Vec<KeyShareEnvelope> = Vec::new();
    let deadline = std::time::Instant::now() + std::time::Duration::from_secs(120);
    for gw in &gateways {
        loop {
            // Each poll repeats /finalize, as the sender's device would: a gateway that said "wait" asks the chain again.
            let _ = http.post(format!("{gw}/finalize/{seal_id_hex}")).json(&window).send();
            let answer = http.get(format!("{gw}/release/{seal_id_hex}")).send()?;
            if answer.status().as_u16() == 425 && std::time::Instant::now() < deadline {
                std::thread::sleep(std::time::Duration::from_secs(1));
                continue;
            }
            let released: Vec<KeyShareEnvelope> = answer.error_for_status()?.json()?;
            shares.extend(released);
            break;
        }
    }
    println!("Bob collected {} released share(s) after {:.1} s", shares.len(), started.elapsed().as_secs_f32());

    // open with Bob's device seed (mirrors ss_open_received)
    let bundle_v = got.get("bundle").cloned().unwrap_or(Value::Null);
    let envelope: EncryptedEnvelope =
        serde_json::from_value(bundle_v.get("envelope").cloned().unwrap_or(Value::Null))?;
    let signed_leaf: SignedLeaf =
        serde_json::from_value(bundle_v.get("signed_leaf").cloned().unwrap_or(Value::Null))?;
    let sender_pub: [u8; 32] = hex::decode(
        bundle_v
            .get("sender_id_pub")
            .and_then(Value::as_str)
            .unwrap_or(""),
    )?
    .try_into()
    .map_err(|_| anyhow!("bad sender pub"))?;
    let recipient = sc::DeviceKey::from_seed(bob_device_seed);
    let mut chain = MockSealChain::new(1000);
    let _ = chain.submit_leaf(&signed_leaf, &sender_pub);
    let _ = chain.finalize(&signed_leaf.leaf.seal_id);

    match try_open(
        &envelope,
        &signed_leaf,
        &sender_pub,
        &recipient,
        &shares,
        &chain,
    ) {
        OpenOutcome::Opened { plaintext } => {
            let got_text = String::from_utf8_lossy(&plaintext);
            println!("\nBob OPENED: \"{got_text}\"");
            if got_text == text {
                println!("\n✅ PASS — the message transferred through the live backend and opened on the other device.");
                Ok(())
            } else {
                Err(anyhow!("plaintext mismatch"))
            }
        }
        OpenOutcome::Locked { reason, .. } => Err(anyhow!("still LOCKED: {reason}")),
        OpenOutcome::Rejected { reason } => Err(anyhow!("REJECTED: {reason}")),
    }
}

/// Wall-clock UTC as HH:MM:SS.mmm (no extra dependency), to line up with the phone's log.
fn chrono_utc_now() -> String {
    let d = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).unwrap_or_default();
    let secs = d.as_secs() % 86_400;
    format!("{:02}:{:02}:{:02}.{:03}", secs / 3600, (secs / 60) % 60, secs % 60, d.subsec_millis())
}

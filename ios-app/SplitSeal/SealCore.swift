import Foundation

/// Swift wrapper over the Rust `seal-core` C ABI (from `seal-ffi`, libseal_ffi.a).
/// The C functions (`ss_version`, `ss_run_demo`, `ss_run_fast_demo`, `ss_free`) are
/// exposed to Swift via the bridging header (`#import "seal_ffi.h"`).
enum SealCore {
    /// `{ "protocol":"DSCP-2", "version":2, "chain_id":7789 }`
    static func version() -> String { copy(ss_version()) }

    /// Fixed DSCP-2 batching shard (0...15), or -1 for a malformed seal id.
    static func batchShard(_ sealIdHex: String) -> Int {
        sealIdHex.withCString { Int(ss_batch_shard($0)) }
    }

    /// StrictSeal: seal -> (locked) -> L1 finalise -> (opened) transcript as JSON.
    static func runDemo() -> String { copy(ss_run_demo()) }

    /// FastSeal: seal -> (locked) -> gateway pre-confirmation quorum -> (opened before finality).
    static func runFastDemo() -> String { copy(ss_run_fast_demo()) }

    /// New account. Returns JSON {name,address,identity_seed,device_seed,identity_pub,device_pub,card}. Persist the seeds!
    static func newIdentity(_ name: String) -> String {
        name.withCString { copy(ss_new_identity($0)) }
    }

    /// Rebuild {name,address,identity_pub,device_pub,card} from stored seeds.
    static func cardFor(_ identitySeed: String, _ deviceSeed: String, _ name: String) -> String {
        identitySeed.withCString { i in deviceSeed.withCString { d in name.withCString { n in copy(ss_card_for(i, d, n)) } } }
    }

    /// Validate a scanned/pasted contact code. Returns {ok,name,address,identity_pub,device_pub} or {ok:false,error}.
    static func parseCard(_ code: String) -> String {
        code.withCString { copy(ss_parse_card($0)) }
    }

    /// Directory key for a phone number: {normalized, phone_commitment}. hash(phone) → address (off-chain).
    static func phoneCommitment(_ phone: String) -> String {
        phone.withCString { copy(ss_phone_commitment($0)) }
    }

    /// My inbox tag {ok, mailbox_tag} from my device pubkey — poll the relay here for inbound seals.
    static func mailboxTag(_ devicePub: String) -> String {
        devicePub.withCString { copy(ss_mailbox_tag($0)) }
    }

    /// Seal text to a contact's device pubkey (hex). Returns {ok, seal_id, recipient_device_commitment, ciphertext_len}.
    static func sealTo(_ devicePub: String, _ text: String, _ fast: Bool) -> String {
        devicePub.withCString { d in text.withCString { t in copy(ss_seal_to(d, t, fast ? 1 : 0)) } }
    }

    /// Seal (signed by MY identitySeed, with MY card embedded so the peer can reply) + return
    /// {ok, seal_id, mailbox_tag, bundle, shares, reveal_at, destroy_at}. revealAt/destroyAt are
    /// unix secs (0 = none) — a timelock window enforced by the gateways.
    static func sealShippable(_ identitySeed: String, _ senderCard: String, _ devicePub: String, _ text: String, _ fast: Bool, _ revealAt: Int64 = 0, _ destroyAt: Int64 = 0, _ currentSlot: Int64 = 0) -> String {
        identitySeed.withCString { i in senderCard.withCString { c in devicePub.withCString { d in text.withCString { t in copy(ss_seal_shippable(i, c, d, t, fast ? 1 : 0, revealAt, destroyAt, currentSlot)) } } } }
    }

    /// Open a collected message with the recipient's device seed. Returns {ok, plaintext} or {ok:false, reason}.
    static func openReceived(_ deviceSeed: String, _ bundle: String, _ shares: String, _ currentSlot: Int64 = 0) -> String {
        deviceSeed.withCString { s in bundle.withCString { b in shares.withCString { sh in copy(ss_open_received(s, b, sh, currentSlot)) } } }
    }

    // ── media ──
    // Media crosses this boundary as FILE PATHS, never as bytes: pushing a 40 MB video
    // through the bridge would cost several copies of it in RAM. Rust reads the source file
    // and writes each encrypted chunk out as its own file; only JSON metadata comes back.

    /// Seal a media file to a contact's device. Writes one encrypted chunk per file into
    /// `outDir`, named by its ciphertext hash. `previewPath` must ALREADY be a blurred /
    /// downscaled image — it is sealed inside the manifest and never uploaded on its own;
    /// pass "" for none. `kind` is "image" | "video" | "audio" | "file".
    ///
    /// Returns `{ok, seal_id, mailbox_tag, bundle, shares, chunk_count, chunks:[{index,hash,path,size}]}`
    /// — the same bundle/shares shape a text seal produces, so `shipSeal` works unchanged.
    static func sealMediaFile(
        _ identitySeed: String, _ senderCard: String, _ devicePub: String, _ inPath: String,
        _ mime: String, _ kind: String, _ caption: String, _ previewPath: String, _ outDir: String,
        _ fast: Bool = false, _ revealAt: Int64 = 0, _ destroyAt: Int64 = 0, _ currentSlot: Int64 = 0
    ) -> String {
        identitySeed.withCString { i in senderCard.withCString { c in devicePub.withCString { d in
        inPath.withCString { p in mime.withCString { m in kind.withCString { k in
        caption.withCString { cap in previewPath.withCString { pv in outDir.withCString { o in
            copy(ss_seal_media_file(i, c, d, p, m, k, cap, pv, o, fast ? 1 : 0, revealAt, destroyAt, currentSlot))
        } } } } } } } } }
    }

    /// Media step 1 — open the MANIFEST only, to learn what the item is and which chunks to
    /// fetch: `{ok, mime_type, kind, chunk_count, chunks:[hash], plaintext_size}`.
    /// Writes the locked preview to `previewOut` when the item carries one.
    static func openMediaInfo(_ deviceSeed: String, _ bundle: String, _ shares: String, _ previewOut: String, _ currentSlot: Int64 = 0) -> String {
        deviceSeed.withCString { s in bundle.withCString { b in shares.withCString { sh in
        previewOut.withCString { pv in copy(ss_open_media_info(s, b, sh, pv, currentSlot)) } } } }
    }

    /// Media step 2 — every chunk having been downloaded into `chunkDir` (each file named by
    /// its hex hash, exactly as `openMediaInfo` listed), decrypt and reassemble into `outPath`.
    /// A missing or altered chunk fails here rather than producing a corrupt file.
    static func openMediaFile(_ deviceSeed: String, _ bundle: String, _ shares: String, _ chunkDir: String, _ outPath: String, _ currentSlot: Int64 = 0) -> String {
        deviceSeed.withCString { s in bundle.withCString { b in shares.withCString { sh in
        chunkDir.withCString { c in outPath.withCString { o in copy(ss_open_media_file(s, b, sh, c, o, currentSlot)) } } } } }
    }

    /// Verify a REAL on-chain anchor against a bundle's own leaf: `{ok, anchor_slot}`.
    /// `txJson` is the body of `GET /transaction/<anchor_sig>` from a WCAHT node. The anchor
    /// commits the leaf hash as the recipient address, so a confirmed tx paying that address
    /// is the chain attesting that this leaf existed by that slot — checked here against bytes
    /// the recipient already holds, trusting neither the relay nor the gateways.
    static func verifyAnchor(_ bundle: String, _ txJson: String) -> String {
        bundle.withCString { b in txJson.withCString { t in copy(ss_verify_anchor(b, t)) } }
    }

    /// Verify a BATCHED seal proof against a bundle's own leaf:
    /// `{ok, seal_root, finalized_slot, leaf_count}`.
    ///
    /// `proofJson` is the body of `GET /proof/<seal_id>` from a batcher. Many messages share
    /// one anchoring transaction; each still proves membership by replaying its own merkle
    /// path, so a batcher cannot claim a message is in a root it is not in.
    static func verifySealProof(_ bundle: String, _ proofJson: String) -> String {
        bundle.withCString { b in proofJson.withCString { p in copy(ss_verify_seal_proof(b, p)) } }
    }

    /// Verify leaf inclusion and the finalized transaction that commits its batch root.
    static func verifyBatchedAnchor(
        _ bundle: String, _ proofJson: String, _ txJson: String, _ chainFinalizedSlot: Int64
    ) -> String {
        bundle.withCString { b in proofJson.withCString { p in txJson.withCString { t in
            copy(ss_verify_batched_anchor(b, p, t, chainFinalizedSlot))
        } } }
    }

    // ── Send-before-Send: media sealed piece by piece while it is still being made ──
    // The content key stays inside Rust; Swift only ever holds the opaque `stream` handle.

    /// Start a streamed item: `{ok, stream, seal_id, chunk_size}`.
    static func mediaStreamBegin() -> String { copy(ss_media_stream_begin()) }

    /// Encrypt the FULL piece at `index` of a file that may still be growing:
    /// `{ok, index, hash, path, size}`, or `{ok, index, hash, unchanged:true}` when those bytes
    /// were already encrypted, or `{ok:false, error}` ("piece not complete yet" means wait).
    /// `last`: the file is complete and this is its last piece, which may be short.
    static func mediaStreamChunk(_ stream: String, _ inPath: String, _ index: Int64, _ outDir: String,
                                 last: Bool = false) -> String {
        stream.withCString { s in inPath.withCString { p in outDir.withCString { o in
            copy(ss_media_stream_chunk(s, p, index, o, last ? 1 : 0))
        } } }
    }

    /// Seal the item from its FINAL file. Same shape as `sealMediaFile`, and each chunk carries
    /// `upload`: true only for pieces that are new or changed — the only ones to send.
    static func mediaStreamFinish(
        _ stream: String, _ identitySeed: String, _ senderCard: String, _ devicePub: String, _ inPath: String,
        _ mime: String, _ kind: String, _ caption: String, _ previewPath: String, _ outDir: String,
        _ fast: Bool = false, _ revealAt: Int64 = 0, _ destroyAt: Int64 = 0, _ currentSlot: Int64 = 0
    ) -> String {
        stream.withCString { st in identitySeed.withCString { i in senderCard.withCString { c in
        devicePub.withCString { d in inPath.withCString { p in mime.withCString { m in
        kind.withCString { k in caption.withCString { cap in previewPath.withCString { pv in
        outDir.withCString { o in
            copy(ss_media_stream_finish(st, i, c, d, p, m, k, cap, pv, o, fast ? 1 : 0, revealAt, destroyAt, currentSlot))
        } } } } } } } } } }
    }

    /// Abandon a streamed item: its key is forgotten, so nothing uploaded can ever open.
    static func mediaStreamAbort(_ stream: String) -> String {
        stream.withCString { copy(ss_media_stream_abort($0)) }
    }

    /// Signed "on its way" note for the recipient: `{ok, mailbox_tag, note}`.
    static func prefetchNote(_ identitySeed: String, _ sealId: String, _ devicePub: String) -> String {
        identitySeed.withCString { i in sealId.withCString { s in devicePub.withCString { d in
            copy(ss_prefetch_note(i, s, d))
        } } }
    }

    /// Check a note from my mailbox: `{ok, seal, from}` (`from` must still be a contact).
    static func verifyPrefetchNote(_ note: String, _ myDevicePub: String) -> String {
        note.withCString { n in myDevicePub.withCString { d in copy(ss_verify_prefetch_note(n, d)) } }
    }

    // ── squad live (Live.swift; seal-ffi live.rs) ──

    /// A new live: `{ok, stream, token, key}` (its id, the relay list token, the first key).
    static func liveNew() -> String { copy(ss_live_new()) }

    /// A fresh key, after someone is removed: `{ok, key}`.
    static func liveKey() -> String { copy(ss_live_key()) }

    /// `{ok, part_id, watch_id}`: the relay list of one 30 s part, and the "watching" note id.
    static func liveIds(_ stream: String, _ part: Int) -> String {
        stream.withCString { copy(ss_live_ids($0, UInt32(max(0, part)))) }
    }

    /// Encrypt + sign one segment file into `outPath`: `{ok, name, size}`. `prev` is the name of
    /// the segment before ("" for the first): every segment names the one before it.
    static func liveSealSegment(_ identitySeed: String, _ stream: String, _ epoch: Int, _ n: Int64,
                                _ prev: String, _ key: String, _ inPath: String, _ outPath: String) -> String {
        identitySeed.withCString { i in stream.withCString { s in prev.withCString { p in
        key.withCString { k in inPath.withCString { ip in outPath.withCString { op in
            copy(ss_live_seal_segment(i, s, UInt32(epoch), UInt64(max(0, n)), p, k, ip, op))
        } } } } } }
    }

    /// Check and decrypt a segment: `{ok, epoch, n, prev, name}`, or `{ok:false, reason, epoch, n}`
    /// ("no key" = sealed with a key this phone does not hold). `keysJson` = `{"<epoch>": key}`.
    static func liveOpenSegment(_ stream: String, _ from: String, _ keysJson: String,
                                _ inPath: String, _ outPath: String) -> String {
        stream.withCString { s in from.withCString { f in keysJson.withCString { k in
        inPath.withCString { ip in outPath.withCString { op in
            copy(ss_live_open_segment(s, f, k, ip, op))
        } } } } }
    }

    /// A signed invite carrying the key of `epoch`, sealed to ONE device (key "" = a notice):
    /// `{ok, mailbox_tag, live}`.
    static func liveInvite(_ identitySeed: String, _ stream: String, _ epoch: Int, _ key: String,
                           _ devicePub: String, _ meta: String) -> String {
        identitySeed.withCString { i in stream.withCString { s in key.withCString { k in
        devicePub.withCString { d in meta.withCString { m in
            copy(ss_live_invite(i, s, UInt32(epoch), k, d, m))
        } } } } }
    }

    /// Open an invite from my mailbox: `{ok, stream, epoch, from, ts, meta, key}` (`from` must be a contact).
    static func liveAccept(_ deviceSeed: String, _ liveJson: String) -> String {
        deviceSeed.withCString { d in liveJson.withCString { l in copy(ss_live_accept(d, l)) } }
    }

    /// Live chat: a signed message -> {ok, comment, note} (note: to the streamer's mailbox).
    static func liveComment(_ identitySeed: String, _ stream: String, _ epoch: Int, _ key: String,
                            _ name: String, _ text: String) -> String {
        identitySeed.withCString { i in stream.withCString { s in key.withCString { k in
            name.withCString { n in text.withCString { t in
                copy(ss_live_comment(i, s, UInt32(max(0, epoch)), k, n, t))
            } }
        } } }
    }

    /// The streamer opens a viewer's note -> {ok, comment, from, name, text, ts, epoch}.
    static func liveOpenComment(_ stream: String, _ keysJson: String, _ noteJson: String) -> String {
        stream.withCString { s in keysJson.withCString { k in noteJson.withCString { n in copy(ss_live_open_comment(s, k, n)) } } }
    }

    /// A viewer checks a message found in the stream -> {ok, from, name, text, ts}.
    static func liveCheckComment(_ stream: String, _ commentJson: String) -> String {
        stream.withCString { s in commentJson.withCString { c in copy(ss_live_check_comment(s, c)) } }
    }

    /// My public live's card for the relays' /lives list -> {ok, card}. Key "" with ended.
    static func livePublicCard(_ identitySeed: String, _ stream: String, _ devicePub: String, _ epoch: Int,
                               _ key: String, _ ended: Bool, _ meta: String) -> String {
        identitySeed.withCString { i in stream.withCString { s in devicePub.withCString { d in
            key.withCString { k in meta.withCString { m in
                copy(ss_live_public_card(i, s, d, UInt32(max(0, epoch)), k, ended ? 1 : 0, m))
            } }
        } } }
    }

    /// Check a card from /lives -> {ok, stream, from, device, epoch, key, ts, ended, meta}.
    static func liveCheckPublic(_ card: String) -> String {
        card.withCString { copy(ss_live_check_public($0)) }
    }

    // ── status (Presence.swift; seal-core presence.rs) ──

    /// My status card, signed now, kept by the relays for `keepS` s -> {ok, card, tag}.
    static func presenceCard(_ identitySeed: String, _ status: String, _ auto: Bool, _ keepS: UInt32) -> String {
        identitySeed.withCString { i in status.withCString { s in copy(ss_presence_card(i, s, auto ? 1 : 0, keepS)) } }
    }

    /// Check a status card from the relays -> {ok, from, s, auto, ts, exp}.
    static func presenceCheck(_ card: String) -> String {
        card.withCString { copy(ss_presence_check($0)) }
    }

    /// The relays' tag for someone's status card -> {ok, tag}.
    static func presenceTag(_ identityPub: String) -> String {
        identityPub.withCString { copy(ss_presence_tag($0)) }
    }

    // ── meetings (Denvion Meet) ──

    /// A new meeting I host: `{ok, room, nonce, key}`. Room = H(my identity || nonce); the
    /// nonce stays on this phone (it proves I'm the host); the key goes in the invites.
    static func meetNew(_ identitySeed: String) -> String {
        identitySeed.withCString { copy(ss_meet_new($0)) }
    }

    /// My signed pass for the meeting node: `{ok, pass}`. `nonce` "" unless I host the meeting.
    static func meetPass(_ identitySeed: String, _ room: String, _ nonce: String, _ name: String) -> String {
        identitySeed.withCString { i in room.withCString { r in nonce.withCString { n in
            name.withCString { m in copy(ss_meet_pass(i, r, n, m)) }
        } } }
    }

    /// Copy a Rust-owned C string into a Swift String and free the original.
    private static func copy(_ ptr: UnsafeMutablePointer<CChar>?) -> String {
        guard let ptr = ptr else { return "{}" }
        defer { ss_free(ptr) }
        return String(cString: ptr)
    }
}

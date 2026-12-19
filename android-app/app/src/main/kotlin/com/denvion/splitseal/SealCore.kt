package com.denvion.splitseal

/**
 * JNI bridge to the shared Rust `seal-core` (via `seal-ffi`, libseal_ffi.so).
 * The native method names map to `Java_com_denvion_splitseal_SealCore_native*`.
 */
object SealCore {
    init {
        System.loadLibrary("seal_ffi")
    }

    private external fun nativeVersion(): String
    private external fun nativeBatchShard(sealIdHex: String): Int
    private external fun nativeRunDemo(): String
    private external fun nativeRunFastDemo(): String
    private external fun nativeNewIdentity(name: String): String
    private external fun nativeCardFor(identitySeed: String, deviceSeed: String, name: String): String
    private external fun nativeParseCard(code: String): String
    private external fun nativePhoneCommitment(phone: String): String
    private external fun nativeMailboxTag(devicePub: String): String
    private external fun nativeSealTo(devicePub: String, text: String, fast: Boolean): String
    private external fun nativeSealShippable(identitySeed: String, senderCard: String, devicePub: String, text: String, fast: Boolean, revealAt: Long, destroyAt: Long, currentSlot: Long): String
    private external fun nativeOpenReceived(deviceSeed: String, bundle: String, shares: String, currentSlot: Long): String
    private external fun nativeSealMediaFile(
        identitySeed: String, senderCard: String, devicePub: String, inPath: String,
        mime: String, kind: String, caption: String, previewPath: String, outDir: String,
        fast: Boolean, revealAt: Long, destroyAt: Long, currentSlot: Long,
    ): String
    private external fun nativeOpenMediaInfo(deviceSeed: String, bundle: String, shares: String, previewOut: String, currentSlot: Long): String
    private external fun nativeVerifyAnchor(bundle: String, txJson: String): String
    private external fun nativeVerifySealProof(bundle: String, proofJson: String): String
    private external fun nativeVerifyBatchedAnchor(bundle: String, proofJson: String, txJson: String, chainFinalizedSlot: Long): String
    private external fun nativeOpenMediaFile(deviceSeed: String, bundle: String, shares: String, chunkDir: String, outPath: String, currentSlot: Long): String
    private external fun nativeMediaStreamBegin(): String
    private external fun nativeMediaStreamChunk(stream: String, inPath: String, index: Long, outDir: String, last: Boolean): String
    private external fun nativeMediaStreamFinish(
        stream: String, identitySeed: String, senderCard: String, devicePub: String, inPath: String,
        mime: String, kind: String, caption: String, previewPath: String, outDir: String,
        fast: Boolean, revealAt: Long, destroyAt: Long, currentSlot: Long,
    ): String
    private external fun nativeMediaStreamAbort(stream: String): String
    private external fun nativePrefetchNote(identitySeed: String, sealId: String, devicePub: String): String
    private external fun nativeVerifyPrefetchNote(note: String, myDevicePub: String): String
    private external fun nativeLiveNew(): String
    private external fun nativeLiveKey(): String
    private external fun nativeLiveIds(stream: String, part: Int): String
    private external fun nativeLiveSealSegment(
        identitySeed: String, stream: String, epoch: Int, n: Long, prev: String, key: String, inPath: String, outPath: String,
    ): String
    private external fun nativeLiveOpenSegment(stream: String, from: String, keysJson: String, inPath: String, outPath: String): String
    private external fun nativeLiveInvite(identitySeed: String, stream: String, epoch: Int, key: String, devicePub: String, meta: String): String
    private external fun nativeLiveAccept(deviceSeed: String, liveJson: String): String
    private external fun nativeLiveComment(identitySeed: String, stream: String, epoch: Int, key: String, name: String, text: String): String
    private external fun nativeLiveOpenComment(stream: String, keysJson: String, noteJson: String): String
    private external fun nativeLiveCheckComment(stream: String, commentJson: String): String
    private external fun nativeLivePublicCard(identitySeed: String, stream: String, devicePub: String, epoch: Int, key: String, ended: Int, meta: String): String
    private external fun nativeLiveCheckPublic(card: String): String
    private external fun nativePresenceCard(identitySeed: String, status: String, auto: Int, keepS: Int): String
    private external fun nativePresenceCheck(card: String): String
    private external fun nativePresenceTag(identityPub: String): String
    private external fun nativeMeetNew(identitySeed: String): String
    private external fun nativeMeetPass(identitySeed: String, room: String, nonce: String, name: String): String

    // ── Squad live (Live.kt; seal-ffi/src/live.rs) ──

    /** A new stream: `{ok, stream, token, key}` (token = owner of its relay piece lists). */
    fun liveNew(): String = nativeLiveNew()

    /** A fresh key for the next epoch: `{ok, key}`. */
    fun liveKey(): String = nativeLiveKey()

    /** `{ok, part_id, watch_id}`: the relay piece list of `part`, and the "watching" note id. */
    fun liveIds(stream: String, part: Int): String = nativeLiveIds(stream, part)

    /** Seal segment `n` from `inPath` into a signed, chained blob at `outPath`: `{ok, name, size}`. */
    fun liveSealSegment(
        identitySeed: String, stream: String, epoch: Int, n: Long, prev: String, key: String, inPath: String, outPath: String,
    ): String = nativeLiveSealSegment(identitySeed, stream, epoch, n, prev, key, inPath, outPath)

    /** Check + open a segment from streamer `from`: `{ok, epoch, n, prev, name}` (or `{ok:false, reason, epoch}`). */
    fun liveOpenSegment(stream: String, from: String, keysJson: String, inPath: String, outPath: String): String =
        nativeLiveOpenSegment(stream, from, keysJson, inPath, outPath)

    /** Signed invite for one device: `{ok, mailbox_tag, live}`; an empty key makes a plain notice. */
    fun liveInvite(identitySeed: String, stream: String, epoch: Int, key: String, devicePub: String, meta: String): String =
        nativeLiveInvite(identitySeed, stream, epoch, key, devicePub, meta)

    /** Check an invite from my mailbox: `{ok, stream, epoch, from, ts, meta, key}`. */
    fun liveAccept(deviceSeed: String, liveJson: String): String = nativeLiveAccept(deviceSeed, liveJson)

    /** Live chat: a signed message -> {ok, comment, note} (note: to the streamer's mailbox). */
    fun liveComment(identitySeed: String, stream: String, epoch: Int, key: String, name: String, text: String): String =
        nativeLiveComment(identitySeed, stream, epoch, key, name, text)

    /** The streamer opens a viewer's note -> {ok, comment, from, name, text, ts, epoch}. */
    fun liveOpenComment(stream: String, keysJson: String, noteJson: String): String = nativeLiveOpenComment(stream, keysJson, noteJson)

    /** A viewer checks a message found in the stream -> {ok, from, name, text, ts}. */
    fun liveCheckComment(stream: String, commentJson: String): String = nativeLiveCheckComment(stream, commentJson)

    /** My public live's card for the relays' /lives list -> {ok, card}. Key "" with ended. */
    fun livePublicCard(identitySeed: String, stream: String, devicePub: String, epoch: Int, key: String, ended: Boolean, meta: String): String =
        nativeLivePublicCard(identitySeed, stream, devicePub, epoch, key, if (ended) 1 else 0, meta)

    /** Check a card from /lives -> {ok, stream, from, device, epoch, key, ts, ended, meta}. */
    fun liveCheckPublic(card: String): String = nativeLiveCheckPublic(card)

    // ── Status (Presence.kt; seal-core/src/presence.rs) ──

    /** My status card, signed now, kept by the relays for [keepS] s -> {ok, card, tag}. */
    fun presenceCard(identitySeed: String, status: String, auto: Boolean, keepS: Int): String =
        nativePresenceCard(identitySeed, status, if (auto) 1 else 0, keepS)

    /** Check a status card from the relays -> {ok, from, s, auto, ts, exp}. */
    fun presenceCheck(card: String): String = nativePresenceCheck(card)

    /** The relays' tag for someone's status card -> {ok, tag}. */
    fun presenceTag(identityPub: String): String = nativePresenceTag(identityPub)

    // ── Meetings (Meet.kt; seal-ffi/src/live.rs "meetings"; seal-core/src/meet.rs) ──

    /** A meeting I host: `{ok, room, nonce, key}`. Keep the nonce: it proves I made the room. */
    fun meetNew(identitySeed: String): String = nativeMeetNew(identitySeed)

    /** My signed pass for the meeting node: `{ok, pass}`. `nonce` "" unless I host the meeting. */
    fun meetPass(identitySeed: String, room: String, nonce: String, name: String): String =
        nativeMeetPass(identitySeed, room, nonce, name)

    /** `{ "protocol":"DSCP-2", "version":2, "chain_id":7789 }` */
    fun version(): String = nativeVersion()

    /** Fixed DSCP-2 batching shard (0..15), or -1 for a malformed seal id. */
    fun batchShard(sealIdHex: String): Int = nativeBatchShard(sealIdHex)

    /** StrictSeal: seal -> (locked) -> L1 finalise -> (opened) transcript as JSON. */
    fun runDemo(): String = nativeRunDemo()

    /** FastSeal: seal -> (locked) -> gateway pre-confirmation quorum -> (opened before finality). */
    fun runFastDemo(): String = nativeRunFastDemo()

    /** New account. Returns JSON {name,address,identity_seed,device_seed,identity_pub,device_pub,card}. Persist the seeds! */
    fun newIdentity(name: String): String = nativeNewIdentity(name)

    /** Rebuild {name,address,identity_pub,device_pub,card} from stored seeds. */
    fun cardFor(identitySeed: String, deviceSeed: String, name: String): String = nativeCardFor(identitySeed, deviceSeed, name)

    /** Validate a scanned/pasted contact code. Returns {ok,name,address,identity_pub,device_pub} or {ok:false,error}. */
    fun parseCard(code: String): String = nativeParseCard(code)

    /** Directory key for a phone number: {normalized, phone_commitment}. hash(phone) → address (off-chain). */
    fun phoneCommitment(phone: String): String = nativePhoneCommitment(phone)

    /** My inbox tag {ok, mailbox_tag} from my device pubkey — poll the relay here for inbound seals. */
    fun mailboxTag(devicePub: String): String = nativeMailboxTag(devicePub)

    /** Seal text to a contact's device pubkey (hex). Returns {ok, seal_id, recipient_device_commitment, ciphertext_len}. */
    fun sealTo(devicePub: String, text: String, fast: Boolean): String = nativeSealTo(devicePub, text, fast)

    /** Seal (signed by MY identitySeed, with MY card embedded so the peer can reply) + return
     *  {ok, seal_id, mailbox_tag, bundle, shares, reveal_at, destroy_at}. revealAt/destroyAt are
     *  unix secs (0 = none) — a timelock window enforced by the gateways. */
    fun sealShippable(identitySeed: String, senderCard: String, devicePub: String, text: String, fast: Boolean, revealAt: Long = 0, destroyAt: Long = 0, currentSlot: Long = 0): String =
        nativeSealShippable(identitySeed, senderCard, devicePub, text, fast, revealAt, destroyAt, currentSlot)

    /** Open a collected message with the recipient's device seed. Returns {ok, plaintext} or {ok:false, reason}. */
    fun openReceived(deviceSeed: String, bundle: String, shares: String, currentSlot: Long = 0): String = nativeOpenReceived(deviceSeed, bundle, shares, currentSlot)

    // ── media ──
    // Media crosses this boundary as FILE PATHS, never as bytes: pushing a 40 MB video
    // through JNI would cost several copies of it in RAM. Rust reads the source file and
    // writes each encrypted chunk out as its own file; only JSON metadata crosses.

    /**
     * Seal a media file to a contact's device. Writes one encrypted chunk per file into
     * `outDir`, named by its ciphertext hash. `previewPath` must ALREADY be a blurred /
     * downscaled image — it is sealed inside the manifest and never uploaded on its own;
     * pass "" for none.
     *
     * Returns `{ok, seal_id, mailbox_tag, bundle, shares, chunk_count, chunks:[{index,hash,path,size}]}`
     * — the same bundle/shares shape a text seal produces, so `shipSeal` works unchanged.
     */
    fun sealMediaFile(
        identitySeed: String, senderCard: String, devicePub: String, inPath: String,
        mime: String, kind: String, caption: String, previewPath: String, outDir: String,
        fast: Boolean = false, revealAt: Long = 0, destroyAt: Long = 0, currentSlot: Long = 0,
    ): String = nativeSealMediaFile(
        identitySeed, senderCard, devicePub, inPath, mime, kind, caption, previewPath, outDir, fast, revealAt, destroyAt, currentSlot,
    )

    /**
     * Verify a REAL on-chain anchor against a bundle's own leaf: `{ok, anchor_slot}`.
     * `txJson` is the body of `GET /transaction/<anchor_sig>` from a WCAHT node. The anchor
     * commits the leaf hash as the recipient address, so a confirmed tx paying that address is
     * the chain attesting that this leaf existed by that slot — checked against bytes the
     * recipient already holds, trusting neither the relay nor the gateways.
     */
    fun verifyAnchor(bundle: String, txJson: String): String = nativeVerifyAnchor(bundle, txJson)

    /**
     * Verify a BATCHED seal proof against this bundle's own leaf:
     * `{ok, seal_root, finalized_slot, leaf_count}`.
     *
     * `proofJson` is the body of `GET /proof/<seal_id>` from a batcher. We recompute the leaf
     * hash from the leaf we already hold and replay the merkle path — a batcher claiming a
     * message is in a root it is not in fails here, because the arithmetic has to come out.
     */
    fun verifySealProof(bundle: String, proofJson: String): String = nativeVerifySealProof(bundle, proofJson)

    /**
     * Verify the production chain path for one seal:
     * leaf -> Merkle proof -> batch root -> confirmed/finalized WCAHT transaction.
     */
    fun verifyBatchedAnchor(bundle: String, proofJson: String, txJson: String, chainFinalizedSlot: Long): String =
        nativeVerifyBatchedAnchor(bundle, proofJson, txJson, chainFinalizedSlot)

    /**
     * Media step 1 — open the MANIFEST only, to learn what the item is and which chunks to
     * fetch: `{ok, mime_type, kind, chunk_count, chunks:[hash], plaintext_size}`.
     * Writes the locked preview to `previewOut` when the item carries one.
     */
    fun openMediaInfo(deviceSeed: String, bundle: String, shares: String, previewOut: String, currentSlot: Long = 0): String =
        nativeOpenMediaInfo(deviceSeed, bundle, shares, previewOut, currentSlot)

    /**
     * Media step 2 — every chunk having been downloaded into `chunkDir` (each file named by
     * its hex hash, exactly as `openMediaInfo` listed), decrypt and reassemble into `outPath`.
     * A missing or altered chunk fails here rather than producing a corrupt file.
     */
    fun openMediaFile(deviceSeed: String, bundle: String, shares: String, chunkDir: String, outPath: String, currentSlot: Long = 0): String =
        nativeOpenMediaFile(deviceSeed, bundle, shares, chunkDir, outPath, currentSlot)

    // ── Send-before-Send: media sealed piece by piece while it is still being made ──
    // The content key stays inside Rust; Kotlin only ever holds the opaque `stream` handle.

    /** Start a streamed item: `{ok, stream, seal_id, chunk_size}`. */
    fun mediaStreamBegin(): String = nativeMediaStreamBegin()

    /**
     * Encrypt the FULL piece at `index` of a file that may still be growing:
     * `{ok, index, hash, path, size}`, or `{ok, index, hash, unchanged:true}` when those bytes
     * were already encrypted, or `{ok:false, error}` ("piece not complete yet" means wait).
     * `last` = the file is complete and this is its last piece, which may be short.
     */
    fun mediaStreamChunk(stream: String, inPath: String, index: Long, outDir: String, last: Boolean = false): String =
        nativeMediaStreamChunk(stream, inPath, index, outDir, last)

    /**
     * Seal the item from its FINAL file. Same shape as [sealMediaFile], and each chunk carries
     * `upload`: true only for pieces that are new or changed, which are the only ones to send.
     */
    fun mediaStreamFinish(
        stream: String, identitySeed: String, senderCard: String, devicePub: String, inPath: String,
        mime: String, kind: String, caption: String, previewPath: String, outDir: String,
        fast: Boolean = false, revealAt: Long = 0, destroyAt: Long = 0, currentSlot: Long = 0,
    ): String = nativeMediaStreamFinish(
        stream, identitySeed, senderCard, devicePub, inPath, mime, kind, caption, previewPath, outDir,
        fast, revealAt, destroyAt, currentSlot,
    )

    /** Abandon a streamed item: its key is forgotten, so nothing uploaded can ever open. */
    fun mediaStreamAbort(stream: String): String = nativeMediaStreamAbort(stream)

    /** Signed "on its way" note for the recipient: `{ok, mailbox_tag, note}`. */
    fun prefetchNote(identitySeed: String, sealId: String, devicePub: String): String =
        nativePrefetchNote(identitySeed, sealId, devicePub)

    /** Check a note from my mailbox: `{ok, seal, from}` (`from` must still be a contact). */
    fun verifyPrefetchNote(note: String, myDevicePub: String): String = nativeVerifyPrefetchNote(note, myDevicePub)
}

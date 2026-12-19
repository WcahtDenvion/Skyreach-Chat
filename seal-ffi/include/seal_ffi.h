/* Denvion SplitSeal — seal-ffi C ABI (DSCP-2).
 * Every ss_* function returns a heap JSON C string owned by the caller;
 * release it with ss_free. */
#ifndef SEAL_FFI_H
#define SEAL_FFI_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* { "protocol":"DSCP-2", "version":2, "chain_id":7789 } */
char *ss_version(void);

/* Deterministic batching shard (0..15) for a 32-byte hex seal id, or -1 if malformed. */
int32_t ss_batch_shard(const char *seal_id_hex);

/* StrictSeal: full seal -> (locked) -> L1 finalise -> (opened) transcript as JSON. */
char *ss_run_demo(void);

/* FastSeal: seal -> (locked) -> gateway pre-confirmation quorum -> (opened, pre-finality). */
char *ss_run_fast_demo(void);

/* Create a new account (identity + device keys). Returns JSON:
 *   { name, address, identity_seed, device_seed, identity_pub, device_pub, card }
 * The app MUST persist identity_seed + device_seed (platform keystore). */
char *ss_new_identity(const char *name);

/* Rebuild { name, address, identity_pub, device_pub, card } from stored seeds. */
char *ss_card_for(const char *identity_seed, const char *device_seed, const char *name);

/* Validate a scanned/pasted contact code ("denvion:…"):
 *   { ok:true, name, address, identity_pub, device_pub }  or  { ok:false, error }. */
char *ss_parse_card(const char *code);

/* Privacy-preserving directory key for a phone number: { normalized, phone_commitment }.
 * The raw number never goes on-chain; hash(phone) resolves to an address in the directory. */
char *ss_phone_commitment(const char *phone);

/* Inbox tag for a device pubkey (hex): { ok, mailbox_tag }.
 * A recipient computes this from its OWN device pubkey and polls the relay at that tag. */
char *ss_mailbox_tag(const char *device_pub);

/* Seal text to a contact's device public key (hex). Openable only by that device.
 *   { ok, seal_id, recipient_device_commitment, ciphertext_len }  (fast: 1=FastSeal, 0=StrictSeal) */
char *ss_seal_to(const char *device_pub, const char *text, int fast);

/* Seal + return artifacts to SHIP over the services (real cross-device delivery):
 *   { ok, seal_id, mailbox_tag, bundle, shares }  (bundle → relay, shares[i] → gateway i)
 * identity_seed = the SENDER's stored identity seed; bundle.sender_id_pub = sender identity_pub.
 * sender_card = the SENDER's own contact card, embedded in the bundle (bundle.sender_card) so the
 * recipient can identify + REPLY without adding the sender first (self-describing message). */
/* reveal_at / destroy_at are unix seconds (0 = none): a timelock window. The gateways withhold
 * the key shares before reveal_at and drop them after destroy_at (self-destruct), so the recipient
 * cannot reconstruct the key outside the window; open_received enforces it too (defense-in-depth). */
/* current_slot = the chain's finalised slot right now, or 0 if unknown. A non-zero value puts
 * a chain-time floor in the leaf (not_before_finalized_slot): the slot the chain must finalise
 * past before the item may open, so the timelock does not rest on a system clock. */
char *ss_seal_shippable(const char *identity_seed, const char *sender_card, const char *device_pub, const char *text, int fast, long long reveal_at, long long destroy_at, long long current_slot);

/* Open a message COLLECTED from the services:
 *   { ok, plaintext }  or  { ok:false, reason }  (device_seed = recipient's stored seed). */
/* current_slot = the chain's finalised slot right now, or 0 if unknown. Non-zero lets the
 * recipient check the seal's signed slot floor against REAL finality instead of taking the
 * gateways' release as proof. */
char *ss_open_received(const char *device_seed, const char *bundle, const char *shares, long long current_slot);

/* ── media ────────────────────────────────────────────────────────────────────
 * Media crosses this boundary as FILE PATHS, never as bytes: pushing a 40 MB video
 * through the bridge would cost several copies of it in RAM. Rust reads the source
 * file and writes each encrypted chunk out as its own file.
 *
 * The envelope carries only an encrypted manifest; the pixels live in the chunks,
 * which the relay stores as opaque blobs. The chain sees just `manifest_root`. */

/* Seal a media FILE (image/video/audio/document). Writes one encrypted chunk per file into
 * out_dir, named by its ciphertext hash, and returns the SAME {bundle, shares} shape a text
 * seal produces — so the existing ship/collect plumbing is unchanged:
 *   { ok, seal_id, mailbox_tag, bundle, shares, chunk_count, chunks:[{index,hash,path,size}] }
 * kind = "image" | "video" | "audio" | "file".
 * caption travels sealed INSIDE the manifest — as private as the pixels; "" for none.
 * preview_path must ALREADY be blurred/downscaled — it is sealed INSIDE the manifest and is
 * never uploaded on its own (spec §10.3); pass "" for none. */
char *ss_seal_media_file(const char *identity_seed, const char *sender_card, const char *device_pub,
                         const char *in_path, const char *mime, const char *kind,
                         const char *caption, const char *preview_path, const char *out_dir,
                         int fast, long long reveal_at, long long destroy_at, long long current_slot);

/* Media step 1 — open the MANIFEST only, to learn what the item is and which chunks to fetch:
 *   { ok, mime_type, kind, plaintext_size, chunk_count, chunks:[hash], width, height, duration_ms }
 * Writes the locked preview to preview_out when the item carries one ("" to skip). */
char *ss_open_media_info(const char *device_seed, const char *bundle, const char *shares,
                         const char *preview_out, long long current_slot);

/* Media step 2 — with every chunk downloaded into chunk_dir (each file named by its hex hash,
 * exactly as ss_open_media_info listed), decrypt and reassemble into out_path:
 *   { ok, out_path, mime_type, kind, bytes }  or  { ok:false, reason }.
 * A missing or altered chunk fails here rather than producing a corrupt file. */
char *ss_open_media_file(const char *device_seed, const char *bundle, const char *shares,
                         const char *chunk_dir, const char *out_path, long long current_slot);

/* Send-before-Send: seal a media item piece by piece while it is still being made.
 * The content key stays inside Rust; the app holds only the opaque `stream` handle.
 *   begin  -> { ok, stream, seal_id, chunk_size }
 *   chunk  -> encrypt the FULL piece at `index` of a (growing) file:
 *             { ok, index, hash, path, size } or { ok, index, hash, unchanged:true }
 *   finish -> re-read the final file, redo only changed pieces, seal: same shape as
 *             ss_seal_media_file plus `upload` per chunk (upload only those with upload:true)
 *   abort  -> forget the key; whatever was uploaded can never be opened. */
char *ss_media_stream_begin(void);
char *ss_media_stream_chunk(const char *stream, const char *in_path, long long index, const char *out_dir, int last);
char *ss_media_stream_finish(const char *stream, const char *identity_seed, const char *sender_card,
                             const char *device_pub, const char *in_path, const char *mime,
                             const char *kind, const char *caption, const char *preview_path,
                             const char *out_dir, int fast, long long reveal_at,
                             long long destroy_at, long long current_slot);
char *ss_media_stream_abort(const char *stream);

/* "A video is on its way" note, signed by the sender's identity key, so the recipient's phone
 * can pull the locked pieces before Send. verify -> { ok, seal, from } (check `from` is a contact). */
char *ss_prefetch_note(const char *identity_seed, const char *seal_id, const char *device_pub);
char *ss_verify_prefetch_note(const char *note, const char *my_device_pub);

/* Verify a REAL on-chain anchor against the bundle's own leaf: { ok, anchor_slot } or
 * { ok:false, reason }. `tx_json` is the body of GET /transaction/<anchor_sig> from a WCAHT
 * node. anchor_tx commits the leaf hash AS the recipient address, so a confirmed transaction
 * paying that address is the chain attesting that THIS leaf existed by that slot — inclusion
 * the recipient checks itself, rather than taking a gateway's word that finality happened. */
char *ss_verify_anchor(const char *bundle, const char *tx_json);

/* Verify a BATCHED seal proof against the bundle's own leaf:
 *   { ok:true, seal_root, finalized_slot, leaf_count }  or  { ok:false, reason }.
 * proof_json is the body of GET /proof/<seal_id> from a batcher. Many messages share one
 * anchoring transaction; each still proves membership of the committed root by replaying its
 * own merkle path, so a batcher cannot claim a message is in a root it is not in. */
char *ss_verify_seal_proof(const char *bundle, const char *proof_json);

/* Verify the complete production path for a batched seal:
 * leaf -> Merkle proof -> batch root -> confirmed/finalized WCAHT transaction. */
char *ss_verify_batched_anchor(const char *bundle, const char *proof_json,
                               const char *tx_json, long long chain_finalized_slot);

/* Squad live: friends-only live video, end-to-end encrypted, every segment signed and chained.
 *   new                -> { ok, stream, token, key }   (a live: its id, relay list token, first key)
 *   key                -> { ok, key }                  (a fresh key, after someone is removed)
 *   ids(stream, part)  -> { ok, part_id, watch_id }    (relay list id of a 30 s part; "watching" id)
 *   seal_segment       -> { ok, name, size }           (encrypts + signs in_path into out_path;
 *                                                       `prev` = name of the segment before, "" first)
 *   open_segment       -> { ok, epoch, n, prev, name } or { ok:false, reason, epoch, n };
 *                         reason "no key" = a key this phone doesn't hold (wait for it, or removed)
 *   invite             -> { ok, mailbox_tag, live }    (key sealed to ONE device; key "" = notice)
 *   accept             -> { ok, stream, epoch, from, ts, meta, key }  (check `from` is a contact) */
char *ss_live_new(void);
char *ss_live_key(void);
char *ss_live_ids(const char *stream, uint32_t part);
char *ss_live_seal_segment(const char *identity_seed, const char *stream, uint32_t epoch,
                           uint64_t n, const char *prev, const char *key,
                           const char *in_path, const char *out_path);
char *ss_live_open_segment(const char *stream, const char *from, const char *keys_json,
                           const char *in_path, const char *out_path);
char *ss_live_invite(const char *identity_seed, const char *stream, uint32_t epoch,
                     const char *key, const char *device_pub, const char *meta);
char *ss_live_accept(const char *device_seed, const char *live_json);
/* Live chat. ss_live_comment -> {ok, comment, note}: `comment` is the signed message (the
 * streamer puts its own into the stream), `note` goes to the streamer's mailbox (/typing).
 * ss_live_open_comment: the streamer opens a note -> {ok, comment, from, name, text, ts, epoch}.
 * ss_live_check_comment: a viewer checks a comment found in the stream -> {ok, from, name, text, ts}. */
char *ss_live_comment(const char *identity_seed, const char *stream, uint32_t epoch,
                      const char *key, const char *name, const char *text);
char *ss_live_open_comment(const char *stream, const char *keys_json, const char *note_json);
char *ss_live_check_comment(const char *stream, const char *comment_json);
/* Public lives ("anyone on Denvion"): the live's key goes into a signed card on the relays'
 * /lives list instead of into invites. ss_live_public_card -> {ok, card} (key "" and ended=1 for
 * the last card); ss_live_check_public -> {ok, stream, from, device, epoch, key, ts, ended, meta}. */
char *ss_live_public_card(const char *identity_seed, const char *stream, const char *device_pub,
                          uint32_t epoch, const char *key, uint32_t ended, const char *meta);
char *ss_live_check_public(const char *card);
/* Status ("presence": Available, Away, In a call, Busy...). ss_presence_card -> {ok, card, tag}: my
 * card, signed now, kept by the relays for keep_s seconds (auto=1: the app chose the status);
 * ss_presence_check -> {ok, from, s, auto, ts, exp}; ss_presence_tag -> {ok, tag}: the relays' key
 * for someone's card (BLAKE3 of their identity pubkey). */
char *ss_presence_card(const char *identity_seed, const char *status, uint32_t auto_, uint32_t keep_s);
char *ss_presence_check(const char *card);
char *ss_presence_tag(const char *identity_pub);
/* Meetings (Denvion Meet). ss_meet_new -> {ok, room, nonce, key}: a new meeting I host
 * (room = H(my identity || nonce); key = the meeting's media + chat key, sent in invites).
 * ss_meet_pass -> {ok, pass}: my signed pass for the meeting node; nonce "" unless I host it. */
char *ss_meet_new(const char *identity_seed);
char *ss_meet_pass(const char *identity_seed, const char *room, const char *nonce,
                   const char *name);

/* Free a string returned by any ss_* function. Safe on NULL. */
void ss_free(char *ptr);

#ifdef __cplusplus
}
#endif

#endif /* SEAL_FFI_H */

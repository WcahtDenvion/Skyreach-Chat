package com.denvion.splitseal

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

// ─────────────── pinned messages (owner 2026-12-15: "pin the message and for how long, same as WhatsApp") ───────────────
//
// Anyone in a chat (both people in a 1:1, every member of a group) can pin a message for 24
// hours, 7 days or 30 days, and unpin it at any time. A chat has at most 3 pins: a fourth pushes
// out the oldest. The pins show in a bar under the chat's header (tap: go to the message; with
// several, each tap goes to the next), the message carries "Pinned", and the chat gets a line
// "Maya pinned a message". A pin ends by itself when its time is up.
//
// A pin travels as an ordinary sealed message to the others (to the person, or to each member of
// the group, as any group message does), its text a small JSON between two U+0012 marks:
//     U+0012 {"pin": ref, "u": until} U+0012      or      U+0012 {"unpin": ref} U+0012
// Each phone keeps a chat's pins itself (Store.pins), never showing the mark as a message.
//
// Which message: the phones don't share one id for it (a group member's copy is sealed for them
// alone, under its own seal id), so a pin names the message as the pinner's phone has it:
//     ref = {"a": who wrote it, "s": its seal id there, "h": a hash of its text (text messages),
//            "m": its type, "z": its size (photos, files), "t": when it came there (ms)}
// Each phone finds its own copy: the same seal id (a 1:1 chat: both phones have it), else the
// message by the same writer with the same text (or the same type and size), nearest in time.
// An app older than this shows a pin as an odd message.

/** At most this many pins in a chat (WhatsApp's 3): a new one pushes out the oldest. */
internal const val PIN_MAX = 3

/** How long a pin lasts, as WhatsApp offers it. */
internal val PIN_DURATIONS = listOf(24 * 3600L to "24 hours", 7 * 24 * 3600L to "7 days", 30 * 24 * 3600L to "30 days")

/** The one offered first: 7 days. */
internal const val PIN_DEFAULT = 1

private const val MARK = '\u0012'

/** Which message a pin is on, as the pinner's phone has it (see above). */
internal data class PinRef(
    val author: String,
    val seal: String,
    val hash: String,
    val mime: String,
    val size: Long,
    val ts: Long,
) {
    fun json(): JSONObject = JSONObject().put("a", author).put("s", seal).put("h", hash)
        .put("m", mime).put("z", size).put("t", ts)

    companion object {
        fun of(o: JSONObject?): PinRef? {
            if (o == null) return null
            val author = o.optString("a").take(128)
            if (author.isBlank()) return null
            return PinRef(
                author, o.optString("s").take(128), o.optString("h").take(64), o.optString("m").take(100),
                o.optLong("z").coerceAtLeast(0), o.optLong("t"),
            )
        }
    }
}

/** A pin in a chat: on [ref], until [until] (unix seconds), put by [by] (identity) at [at] (ms). */
internal data class Pin(val ref: PinRef, val until: Long, val by: String, val at: Long) {
    fun json(): JSONObject = JSONObject().put("r", ref.json()).put("u", until).put("b", by).put("at", at)

    companion object {
        fun of(o: JSONObject?): Pin? {
            val ref = PinRef.of(o?.optJSONObject("r")) ?: return null
            return Pin(ref, o!!.optLong("u"), o.optString("b"), o.optLong("at"))
        }
    }
}

/** A pin or an unpin, as it arrives. */
internal data class PinOp(val pin: Boolean, val ref: PinRef, val until: Long)

/** A pin or unpin as message text, and back. */
internal object PinMark {
    fun pin(ref: PinRef, until: Long): String = MARK + JSONObject().put("pin", ref.json()).put("u", until).toString() + MARK
    fun unpin(ref: PinRef): String = MARK + JSONObject().put("unpin", ref.json()).toString() + MARK

    /** The pin or unpin this text is, or null for an ordinary message. */
    fun parse(text: String): PinOp? {
        if (text.length < 3 || text.first() != MARK || text.last() != MARK) return null
        val o = runCatching { JSONObject(text.substring(1, text.length - 1)) }.getOrNull() ?: return null
        o.optJSONObject("pin")?.let { r ->
            val ref = PinRef.of(r) ?: return null
            val until = o.optLong("u")
            return if (until > 0) PinOp(true, ref, until) else null
        }
        return PinRef.of(o.optJSONObject("unpin"))?.let { PinOp(false, it, 0) }
    }
}

internal fun pinsJson(pins: List<Pin>): String = JSONArray().apply { pins.forEach { put(it.json()) } }.toString()

internal fun pinsOf(s: String?): List<Pin> = runCatching {
    val a = JSONArray(s ?: "[]")
    (0 until a.length()).mapNotNull { Pin.of(a.optJSONObject(it)) }
}.getOrDefault(emptyList())

/** A message as pins see it: its id in the transcript (its seal id), its writer, and what tells it apart. */
internal data class PinTarget(val id: String, val author: String, val hash: String, val mime: String, val size: Long, val ts: Long) {
    fun ref() = PinRef(author, id, hash, mime, size, ts)
}

internal fun pinHash(text: String): String =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        .take(8).joinToString("") { "%02x".format(it) }

/**
 * The messages of a transcript (the store's thread) that can be pinned. [key] is the chat's key (a
 * person's identity, or "g:<id>" for a group), [me] my identity.
 */
internal fun pinTargets(thread: JSONArray, key: String, me: String): List<PinTarget> {
    val out = ArrayList<PinTarget>(thread.length())
    for (i in 0 until thread.length()) {
        val o = thread.optJSONObject(i) ?: continue
        // a line about the chat, or a message deleted (Edits.kt): nothing to pin
        if (o.optBoolean("sys") || o.optBoolean("deleted")) continue
        val id = o.optString("id")
        if (id.isBlank()) continue
        val author = when {
            !o.optBoolean("incoming") -> me
            key.startsWith("g:") -> o.optString("from")
            else -> key
        }
        val media = o.optString("media")
        out += if (media.isBlank()) {
            // an edited message (Edits.kt) is still known by its first words' hash, kept in "h"
            PinTarget(id, author, o.optString("h").ifEmpty { pinHash(o.optString("text")) }, "", 0, o.optLong("ts"))
        } else {
            PinTarget(id, author, "", o.optString("mime"), File(media).length(), o.optLong("ts"))
        }
    }
    return out
}

/** The message a pin is on, on this phone (its id), or null if this phone doesn't have it. */
internal fun resolvePin(ref: PinRef, targets: List<PinTarget>): String? {
    // the same seal: the same message (in a 1:1 chat both phones know it by it)
    if (ref.seal.isNotBlank()) targets.firstOrNull { it.id == ref.seal }?.let { return it.id }
    val same = targets.filter {
        it.author == ref.author && if (ref.hash.isNotEmpty()) it.hash == ref.hash
        else it.hash.isEmpty() && it.mime.substringBefore('/') == ref.mime.substringBefore('/')
    }
    if (same.isEmpty()) return null
    val pool = if (ref.size > 0) same.filter { it.size == ref.size }.ifEmpty { same } else same
    return pool.minByOrNull { kotlin.math.abs(it.ts - ref.ts) }?.id
}

/**
 * A chat's pins after [op] from [by]: those whose time is up go, a message is pinned once, and at
 * most [PIN_MAX] stay (a new one pushes out the oldest). A pin on a message this phone doesn't
 * have (yet) is kept: it shows once the message is here.
 */
internal fun pinsAfter(pins: List<Pin>, op: PinOp, by: String, targets: List<PinTarget>, nowMs: Long): List<Pin> {
    val nowS = nowMs / 1000
    val target = resolvePin(op.ref, targets)
    val kept = pins.filter { p ->
        p.until > nowS && !(if (target != null) resolvePin(p.ref, targets) == target else p.ref == op.ref)
    }
    return if (op.pin) (kept + Pin(op.ref, op.until, by, nowMs)).sortedBy { it.at }.takeLast(PIN_MAX) else kept
}

package com.denvion.splitseal

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONArray
import org.json.JSONObject

// ─────────────── editing a message, and deleting it for everyone (owner's order 2026-12-17, item 3; as WhatsApp) ───────────────
//
// Press and hold a message:
//   Edit    one of my texts, for 15 minutes after it went: the message box takes its words, Send
//           puts the new words in its place, here and on the other phones, marked "Edited".
//   Delete  any message: "Delete for me" takes it off this phone only; "Delete for everyone" (mine,
//           for 60 hours after it went) leaves "This message was deleted" in its place on every
//           phone, its words and its photo or file gone, its pins and reactions too.
// Mirrors iOS Edits.swift.
//
// Both travel as pins and reactions do (Pins.kt, Respond.kt): an ordinary sealed message to the
// others, its text a small JSON between two U+0012 marks, naming the message the way a pin does:
//     U+0012 {"edit": ref, "x": "the new words"} U+0012
//     U+0012 {"del": ref} U+0012
// A phone takes one only from the message's own writer (the seal says who sent the note).
//
// Kept (Store.thread): an edited message has its new words in "text" (a reply's head kept in
// front) and "edited_at"; the hash of its FIRST words stays in "h", as pins, reactions and replies
// find a message by it (Pins.kt). A deleted one keeps its id, side and time, "deleted": true, and
// what it was known by in "was" (a PinRef: a reply quoting it then says "Deleted message"); its
// words and its file are gone, and so are the words a reply quoting it carried. Neither leaves the
// old words anywhere on the phone (the opened-seal log's copy is cleared too, and its notification
// taken away).
// A note for a message not on this phone yet (a timelocked one still shut) waits
// ("pending_changes_<chat>") and is applied the moment the message comes, so it never shows.
// An app older than this shows the note as an odd message.

/** How long after sending a text can be edited (WhatsApp's 15 minutes). */
internal const val EDIT_WINDOW_MS = 15 * 60 * 1000L

/** How long after sending a message can be deleted for everyone (WhatsApp's 60 hours). */
internal const val DELETE_WINDOW_MS = 60 * 3600 * 1000L

private const val MARK = '\u0012'

/** The red of a delete (as the chat list's). */
private val DeleteRed = Color(0xFFE0403A)

/** The longest new text taken. */
private const val EDIT_MAX = 20_000

/** Notes waiting for their message: at most this many in a chat, for at most this long. */
private const val PENDING_KEPT = 200
private const val PENDING_MS = 30L * 24 * 3600 * 1000

/** An edit (new words [text]) or a delete, on [ref]. */
internal data class ChangeOp(val ref: PinRef, val delete: Boolean, val text: String = "")

internal object ChangeMark {
    fun edit(ref: PinRef, text: String): String = MARK + JSONObject().put("edit", ref.json()).put("x", text).toString() + MARK
    fun delete(ref: PinRef): String = MARK + JSONObject().put("del", ref.json()).toString() + MARK

    /** The edit or delete this text is, or null for anything else. */
    fun parse(text: String): ChangeOp? {
        if (text.length < 3 || text.first() != MARK || text.last() != MARK) return null
        val o = runCatching { JSONObject(text.substring(1, text.length - 1)) }.getOrNull() ?: return null
        PinRef.of(o.optJSONObject("del"))?.let { return ChangeOp(it, true) }
        val ref = PinRef.of(o.optJSONObject("edit")) ?: return null
        val x = o.optString("x").take(EDIT_MAX)
        return if (x.isBlank()) null else ChangeOp(ref, false, x)
    }
}

/** A stored message takes new [words] (a reply's head stays in front); it keeps being known by its first words' hash. */
internal fun markEdited(o: JSONObject, words: String, at: Long) {
    val text = o.optString("text")
    if (!o.has("h")) o.put("h", pinHash(text))
    o.put("text", ReplyMark.wrap(ReplyMark.split(text).first, words)).put("edited_at", at)
}

/**
 * A reply quoting a message now deleted: the quoted words come out of it (it still says whom it
 * answered, and shows "Deleted message"); it keeps being known by its own first words' hash.
 */
internal fun unquote(o: JSONObject) {
    val text = o.optString("text")
    val (head, body) = ReplyMark.split(text)
    if (head == null || head.snippet.isEmpty()) return
    if (!o.has("h")) o.put("h", pinHash(text))
    o.put("text", ReplyMark.wrap(head.copy(snippet = "", kind = ""), body))
}

/** A stored message becomes "deleted": what it said and showed goes, what it was known by stays in "was". */
internal fun tombstone(o: JSONObject, was: PinRef) {
    o.put("deleted", true).put("was", was.json()).put("text", "").put("media", "").put("mime", "")
        .put("file", false).put("seen", true).put("destroy_at", 0)
    for (k in listOf("h", "edited_at", "burn_after", "viewed")) o.remove(k)
}

/** The deleted messages of a transcript, as pins knew them (for a reply quoting one). */
internal fun deletedTargets(thread: JSONArray): List<PinTarget> {
    val out = ArrayList<PinTarget>()
    for (i in 0 until thread.length()) {
        val o = thread.optJSONObject(i) ?: continue
        if (!o.optBoolean("deleted")) continue
        val w = PinRef.of(o.optJSONObject("was")) ?: continue
        out += PinTarget(o.optString("id"), w.author, w.hash, w.mime, w.size, w.ts)
    }
    return out
}

/** What a reply's quote of a deleted message shows instead of its words. */
internal const val DELETED_QUOTE = "🚫 Deleted message"

/** Does a reply's [ref] name a message deleted here ([live]: the messages, [gone]: deleted ones)? */
internal fun quotesDeleted(ref: PinRef?, live: List<PinTarget>, gone: List<PinTarget>): Boolean {
    if (ref == null || gone.isEmpty()) return false
    val id = resolvePin(ref, live + gone) ?: return false
    return gone.any { it.id == id }
}

/** A note that came before its message: [op] by [by], at [at] (ms). */
internal data class PendingChange(val op: ChangeOp, val by: String, val at: Long) {
    fun json(): JSONObject = JSONObject().put("r", op.ref.json()).put("d", op.delete).put("x", op.text).put("b", by).put("at", at)

    companion object {
        fun of(o: JSONObject?): PendingChange? {
            val ref = PinRef.of(o?.optJSONObject("r")) ?: return null
            val by = o!!.optString("b")
            if (by.isBlank()) return null
            return PendingChange(ChangeOp(ref, o.optBoolean("d"), o.optString("x").take(EDIT_MAX)), by, o.optLong("at"))
        }
    }
}

internal fun pendingChangesOf(s: String?): List<PendingChange> = runCatching {
    val a = JSONArray(s ?: "[]")
    (0 until a.length()).mapNotNull { PendingChange.of(a.optJSONObject(it)) }
}.getOrDefault(emptyList())

/** Those still worth keeping, as stored text. */
internal fun pendingChangesJson(list: List<PendingChange>, nowMs: Long): String =
    JSONArray().apply { list.filter { nowMs - it.at < PENDING_MS }.takeLast(PENDING_KEPT).forEach { put(it.json()) } }.toString()

// ── on the screen ──

/** Over the message box while editing: what is being edited, and ✕ to stop. */
@Composable
internal fun EditingBar(was: String, onClose: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(Color.White).padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 2.dp)
            .height(IntrinsicSize.Min),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(Modifier.weight(1f).clip(RoundedCornerShape(8.dp)).background(Color(0xFFF0F2F5))) {
            Box(Modifier.width(4.dp).fillMaxHeight().background(Blue))
            Row(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Edit, null, tint = Blue, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(8.dp))
                Column {
                    Text("Edit message", color = Blue, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                    Text(was, color = Sub, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        IconButton(onClick = onClose) { Icon(Icons.Filled.Close, "Stop editing", tint = Sub) }
    }
}

/**
 * "Delete message?": for everyone ([forEveryone]: mine, recent enough) or for me, as WhatsApp asks.
 * [mine]: it's my message (the words under the title differ).
 */
@Composable
internal fun DeleteMessageDialog(
    mine: Boolean,
    forEveryone: Boolean,
    onEveryone: () -> Unit,
    onMe: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color.White,
        title = { Text("Delete message?", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold) },
        text = {
            Text(
                when {
                    forEveryone -> "Delete for everyone takes it off their phones too. They'll see \"This message was deleted\"."
                    mine -> "It's too late to delete this for everyone. It goes from this phone only."
                    else -> "It goes from this phone only."
                },
                color = Sub, fontSize = 14.sp,
            )
        },
        confirmButton = {
            Column(horizontalAlignment = Alignment.End) {
                if (forEveryone) TextButton(onClick = onEveryone) { Text("Delete for everyone", color = DeleteRed, fontWeight = FontWeight.SemiBold) }
                TextButton(onClick = onMe) { Text("Delete for me", color = DeleteRed, fontWeight = if (forEveryone) FontWeight.Normal else FontWeight.SemiBold) }
                TextButton(onClick = onDismiss) { Text("Cancel", color = Sub) }
            }
        },
    )
}

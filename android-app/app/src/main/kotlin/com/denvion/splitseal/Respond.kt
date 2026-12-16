package com.denvion.splitseal

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Forward
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONArray
import org.json.JSONObject

// ─────────────── answering a message (owner 2026-12-17: "in any chat it should have option to respond to message like this", WhatsApp's menu) ───────────────
//
// Press and hold a message: a row of reactions (👍 ❤️ 😂 😮 😢 🙏, + for more) over Reply, Reply
// privately and Message <name> (a group member's message), Copy, Forward and Pin. Mirrors iOS
// Respond.swift.
//
// A REACTION travels like a pin (Pins.kt): an ordinary sealed message to the others, its text a
// small JSON between two U+0012 marks, naming the message the way a pin does (PinRef):
//     U+0012 {"react": ref, "e": "👍"} U+0012          ("e": "" takes my reaction away)
// Each phone keeps a chat's reactions itself (Store.reactions): one per person per message.
//
// A REPLY (and a FORWARDED message) is the message itself with a small head in front of its text,
// between two U+0013 marks, inside the seal:
//     U+0013 {"r": ref, "n": "Maya", "q": "what it said", "k": "photo"} U+0013 <the reply>
//     U+0013 {"f": 1} U+0013 <the forwarded text>
// The quote is a copy of a few words, so it shows even where the quoted message is gone. The
// head is kept in the stored text (pins and reactions match on that text) and taken off for
// showing. An app older than this shows a reaction as an odd message and the head as odd marks.

/** The six offered at once (WhatsApp's). */
internal val QUICK_REACTIONS = listOf("👍", "❤️", "😂", "😮", "😢", "🙏")

/** Behind the +. */
internal val MORE_REACTIONS = listOf(
    "👍", "❤️", "😂", "😮", "😢", "🙏", "👏", "🔥",
    "🎉", "😍", "🥰", "😊", "😁", "🤣", "😅", "😉",
    "🤔", "😎", "😇", "🙌", "💪", "👌", "✌️", "🤝",
    "👀", "💯", "✅", "❌", "⭐", "💙", "💚", "💛",
    "😡", "😱", "😭", "🥺", "😴", "🤯", "🤗", "🙈",
    "🎂", "🍾", "☕", "🌹", "🚀", "⚡", "👎", "🤞",
)

private const val NOTE_MARK = '\u0012'
private const val HEAD_MARK = '\u0013'

/** How much of a quoted message travels in a reply. */
private const val SNIPPET_MAX = 160

/** At most this many reactions kept in one chat (the oldest go). */
private const val REACTIONS_KEPT = 2000

/** What a reply quotes (or that a message was forwarded): the head in front of its text. */
internal data class ReplyHead(
    /** The message answered (as pins name one); null for a forwarded message. */
    val ref: PinRef?,
    /** Who wrote it, as the replier saw them ("You" is shown instead when it was me). */
    val name: String,
    /** A few words of it, or what it is ("📷 Photo"). */
    val snippet: String,
    /** "", "photo", "video", "voice" or "file". */
    val kind: String = "",
    val forwarded: Boolean = false,
    /** A private reply to a group message: the group it was in ("board room"). */
    val where: String = "",
) {
    fun json(): JSONObject = JSONObject().apply {
        ref?.let { put("r", it.json()) }
        if (name.isNotEmpty()) put("n", name.take(80))
        if (snippet.isNotEmpty()) put("q", snippet.take(SNIPPET_MAX))
        if (kind.isNotEmpty()) put("k", kind)
        if (forwarded) put("f", 1)
        if (where.isNotEmpty()) put("w", where.take(80))
    }

    /** It quotes a message (rather than only saying "Forwarded"). */
    val quotes: Boolean get() = ref != null || snippet.isNotEmpty()

    companion object {
        fun of(o: JSONObject): ReplyHead? {
            val h = ReplyHead(
                PinRef.of(o.optJSONObject("r")), o.optString("n").take(80), o.optString("q").take(SNIPPET_MAX),
                o.optString("k").take(16), o.optInt("f") == 1, o.optString("w").take(80),
            )
            return if (h.quotes || h.forwarded) h else null
        }
    }
}

internal object ReplyMark {
    fun wrap(h: ReplyHead?, text: String): String = if (h == null) text else HEAD_MARK + h.json().toString() + HEAD_MARK + text

    /** The head (if any) and the message without it. */
    fun split(raw: String): Pair<ReplyHead?, String> {
        if (raw.length < 3 || raw[0] != HEAD_MARK) return null to raw
        val end = raw.indexOf(HEAD_MARK, 1)
        if (end < 0) return null to raw
        val o = runCatching { JSONObject(raw.substring(1, end)) }.getOrNull() ?: return null to raw
        return ReplyHead.of(o) to raw.substring(end + 1)
    }

    /** The message without its head: what is shown, copied and notified. */
    fun body(raw: String): String = split(raw).second
}

/** A reaction as it arrives: on [ref], [emoji] ("" = taken away). */
internal data class ReactOp(val ref: PinRef, val emoji: String)

internal object ReactMark {
    fun note(ref: PinRef, emoji: String): String =
        NOTE_MARK + JSONObject().put("react", ref.json()).put("e", emoji).toString() + NOTE_MARK

    /** The reaction this text is, or null for anything else. */
    fun parse(text: String): ReactOp? {
        if (text.length < 3 || text.first() != NOTE_MARK || text.last() != NOTE_MARK) return null
        val o = runCatching { JSONObject(text.substring(1, text.length - 1)) }.getOrNull() ?: return null
        val ref = PinRef.of(o.optJSONObject("react")) ?: return null
        val e = o.optString("e")
        if (e.length > 16 || e.any { it == '\n' || it.isLetterOrDigit() }) return null // an emoji, not words
        return ReactOp(ref, e)
    }
}

/** A reaction in a chat: [by] (identity) put [emoji] on [ref] at [at] (ms). */
internal data class Reaction(val ref: PinRef, val by: String, val emoji: String, val at: Long) {
    fun json(): JSONObject = JSONObject().put("r", ref.json()).put("b", by).put("e", emoji).put("at", at)

    companion object {
        fun of(o: JSONObject?): Reaction? {
            val ref = PinRef.of(o?.optJSONObject("r")) ?: return null
            val e = o!!.optString("e")
            if (e.isEmpty()) return null
            return Reaction(ref, o.optString("b"), e, o.optLong("at"))
        }
    }
}

internal fun reactionsJson(list: List<Reaction>): String = JSONArray().apply { list.forEach { put(it.json()) } }.toString()

internal fun reactionsOf(s: String?): List<Reaction> = runCatching {
    val a = JSONArray(s ?: "[]")
    (0 until a.length()).mapNotNull { Reaction.of(a.optJSONObject(it)) }
}.getOrDefault(emptyList())

/** A chat's reactions after [op] from [by]: one per person per message (a new one replaces theirs). */
internal fun reactionsAfter(list: List<Reaction>, op: ReactOp, by: String, targets: List<PinTarget>, nowMs: Long): List<Reaction> {
    val target = resolvePin(op.ref, targets)
    val kept = list.filter { r ->
        !(r.by == by && if (target != null) resolvePin(r.ref, targets) == target else r.ref == op.ref)
    }
    return if (op.emoji.isEmpty()) kept else (kept + Reaction(op.ref, by, op.emoji, nowMs)).takeLast(REACTIONS_KEPT)
}

/** Reactions by the message they are on, on this phone (its seal id). */
internal fun reactionsOn(list: List<Reaction>, targets: List<PinTarget>): Map<String, List<Reaction>> =
    list.mapNotNull { r -> resolvePin(r.ref, targets)?.let { it to r } }.groupBy({ it.first }, { it.second })

/** Something to put in a chat that is about to open: a private reply, or a forwarded message. */
internal sealed class Handoff {
    class Reply(val head: ReplyHead) : Handoff()
    /** Text ([path] blank), or a photo/video/file at [path]: [text] is then a photo's caption or the file's own name. */
    class Forward(val text: String, val path: String, val mime: String, val asFile: Boolean) : Handoff()
}

/** Holds one [Handoff] for the chat with key [put]'s key, until that chat opens and takes it. */
internal object ComposeHandoff {
    @Volatile private var held: Pair<String, Handoff>? = null
    fun put(key: String, h: Handoff) { held = key to h }
    fun take(key: String): Handoff? = held?.takeIf { it.first == key }?.second?.also { held = null }
}

// ── on the screen ──

/** The row of reactions at the top of a message's menu; [mine] is ringed. */
@Composable
internal fun ReactionStrip(mine: String?, onPick: (String) -> Unit, onMore: () -> Unit) {
    Row(
        Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        for (e in QUICK_REACTIONS) {
            Box(
                Modifier.size(42.dp).clip(CircleShape)
                    .background(if (e == mine) Color(0xFFE3E9EF) else Color.Transparent)
                    .clickable { onPick(e) },
                contentAlignment = Alignment.Center,
            ) { Text(e, fontSize = 24.sp) }
        }
        Box(
            Modifier.size(36.dp).clip(CircleShape).background(Color(0xFFF0F2F5)).clickable(onClick = onMore),
            contentAlignment = Alignment.Center,
        ) { Icon(Icons.Filled.Add, "More reactions", tint = Ink, modifier = Modifier.size(20.dp)) }
    }
}

/** Every reaction on offer, behind the strip's +. */
@Composable
internal fun MoreReactionsDialog(mine: String?, onPick: (String) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color.White,
        title = { Text("React", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold) },
        text = {
            // All of them at once, whole rows (scrolls only on a phone too short for them all).
            Column(Modifier.verticalScroll(rememberScrollState())) {
                for (row in MORE_REACTIONS.chunked(6)) {
                    Row(Modifier.fillMaxWidth()) {
                        for (e in row) {
                            Box(
                                Modifier.weight(1f).aspectRatio(1f).clip(CircleShape)
                                    .background(if (e == mine) Color(0xFFE3E9EF) else Color.Transparent)
                                    .clickable { onPick(e) },
                                contentAlignment = Alignment.Center,
                            ) { Text(e, fontSize = 26.sp) }
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel", color = Sub) } },
    )
}

/** Under a message: its reactions (up to three kinds, and how many in all). Tap: who reacted. */
@Composable
internal fun ReactionChips(list: List<Reaction>, onTap: () -> Unit, modifier: Modifier = Modifier) {
    val kinds = list.map { it.emoji }.distinct()
    Row(
        modifier.clip(RoundedCornerShape(12.dp)).background(Color.White)
            .border(1.dp, Color(0xFFE3E7EC), RoundedCornerShape(12.dp))
            .clickable(onClick = onTap).padding(horizontal = 7.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(kinds.take(3).joinToString(""), fontSize = 14.sp, maxLines = 1, softWrap = false)
        if (list.size > 1) {
            Spacer(Modifier.width(4.dp))
            Text("${list.size}", color = Sub, fontSize = 12.sp, maxLines = 1, softWrap = false)
        }
    }
}

/** Who reacted with what; my own can be taken away here. */
@Composable
internal fun ReactorsDialog(list: List<Reaction>, me: String, nameOf: (String) -> String, onRemoveMine: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color.White,
        title = { Text("${list.size} ${if (list.size == 1) "reaction" else "reactions"}", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold) },
        text = {
            LazyColumn(Modifier.heightIn(max = 340.dp)) {
                items(list.sortedByDescending { it.by == me }) { r ->
                    val mine = r.by == me
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                            .then(if (mine) Modifier.clickable { onRemoveMine() } else Modifier)
                            .padding(vertical = 8.dp, horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val name = if (mine) "You" else nameOf(r.by)
                        Avatar(name, 34.dp)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(name, color = Ink, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (mine) Text("Tap to remove", color = Sub, fontSize = 12.sp)
                        }
                        Text(r.emoji, fontSize = 22.sp)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close", color = Blue) } },
    )
}

/**
 * The name to show on a quote: "You" when the quoted message was mine, else the name this phone
 * knows its writer by ([nameOf]: contacts, group members), else the name the replier sent; a
 * private reply adds the group it came from.
 */
internal fun quoteName(h: ReplyHead, me: String, nameOf: (String) -> String? = { null }): String {
    val author = h.ref?.author.orEmpty()
    val who = when {
        author.isNotEmpty() && author == me -> "You"
        author.isNotEmpty() -> nameOf(author)?.takeIf { it.isNotBlank() } ?: h.name.ifBlank { "Message" }
        else -> h.name.ifBlank { "Message" }
    }
    return if (h.where.isNotBlank()) "$who · ${h.where}" else who
}

/** Inside a reply's bubble: the message it answers (tap: go to it), or "Forwarded". */
@Composable
internal fun QuoteBlock(h: ReplyHead, me: String, incoming: Boolean, onTap: (() -> Unit)?, nameOf: (String) -> String? = { null }) {
    if (!h.quotes) {
        Row(Modifier.padding(bottom = 3.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.AutoMirrored.Filled.Forward, null, tint = Sub, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(4.dp))
            Text("Forwarded", color = Sub, fontSize = 12.sp, fontStyle = FontStyle.Italic)
        }
        return
    }
    val name = quoteName(h, me, nameOf)
    val mine = h.ref?.author == me && me.isNotEmpty()
    val tint = if (mine) Blue else avatarColor(name.substringBefore(" · "))
    Row(
        Modifier.padding(bottom = 5.dp).widthIn(min = 120.dp).height(IntrinsicSize.Min)
            .clip(RoundedCornerShape(8.dp)).background(if (incoming) Color(0x0D000000) else Color(0x12000000))
            .then(if (onTap != null) Modifier.clickable(onClick = onTap) else Modifier),
    ) {
        Box(Modifier.width(4.dp).fillMaxHeight().background(tint))
        Column(Modifier.padding(horizontal = 8.dp, vertical = 5.dp)) {
            Text(name, color = tint, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(h.snippet.ifBlank { "Message" }, color = Sub, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** Over the message box while replying: who and what, and ✕ to stop. */
@Composable
internal fun ReplyingBar(h: ReplyHead, me: String, nameOf: (String) -> String? = { null }, onClose: () -> Unit) {
    val name = quoteName(h, me, nameOf)
    Row(
        Modifier.fillMaxWidth().background(Color.White).padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 2.dp)
            .height(IntrinsicSize.Min),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(Modifier.weight(1f).clip(RoundedCornerShape(8.dp)).background(Color(0xFFF0F2F5))) {
            Box(Modifier.width(4.dp).fillMaxHeight().background(Blue))
            Column(Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
                Text("Replying to $name", color = Blue, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(h.snippet.ifBlank { "Message" }, color = Sub, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        IconButton(onClick = onClose) { Icon(Icons.Filled.Close, "Stop replying", tint = Sub) }
    }
}

/** Where to forward a message: my chats and groups. */
@Composable
internal fun ForwardPicker(chats: List<Chat>, onPick: (Chat) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color.White,
        title = { Text("Forward to…", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold) },
        text = {
            if (chats.isEmpty()) {
                Text("No other chats yet.", color = Sub, fontSize = 14.sp)
            } else LazyColumn(Modifier.heightIn(max = 380.dp)) {
                items(chats, key = { it.identityPub }) { c ->
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { onPick(c) }
                            .padding(vertical = 8.dp, horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (c.group.isNotBlank()) {
                            Box(
                                Modifier.size(38.dp).clip(CircleShape).background(Color(0xFFFDE3E3)),
                                contentAlignment = Alignment.Center,
                            ) { Icon(Icons.Filled.Groups, null, tint = Color(0xFFE5675F), modifier = Modifier.size(22.dp)) }
                        } else Avatar(c.name, 38.dp)
                        Spacer(Modifier.width(12.dp))
                        Text(c.name, color = Ink, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel", color = Sub) } },
    )
}

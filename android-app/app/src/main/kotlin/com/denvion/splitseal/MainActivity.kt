package com.denvion.splitseal

import android.app.Activity
import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.Crossfade
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.ui.platform.LocalDensity
import org.json.JSONArray
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.material.icons.outlined.*
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.Chat
import androidx.compose.material.icons.automirrored.outlined.Forward
import androidx.compose.material.icons.automirrored.outlined.Reply
import androidx.compose.material3.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.composed
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.layout.Layout
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.haze
import dev.chrisbanes.haze.hazeChild
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import androidx.lifecycle.lifecycleScope
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// ─────────────────────────────── palette ────────────────────────────────────
internal val Blue = Color(0xFF2E9BF6)
internal val ScreenBg = Color(0xFFFFFFFF)
private val ConvBg = Color(0xFFE8F1F8)
private val Incoming = Color(0xFFFFFFFF)
private val Outgoing = Color(0xFFD3EAFB)
internal val Ink = Color(0xFF101720)
internal val Sub = Color(0xFF8C99A6)
internal val Hair = Color(0xFFECEFF2)
internal val Green = Color(0xFF33C15A)
internal val BarActive = Color(0x1A101720)  // pill behind the selected tab (soft grey on glass)
internal val BarEdge = Color(0x99FFFFFF)    // hairline highlight around the glass
internal val BarShadow = Color(0x26000000)  // soft drop shadow (API 28+ honours the colour)
internal val BadgeRed = Color(0xFFF03D3D)
/** The tab bar: the soft capsule under the open tab, and the glass capsule's faint edge. */
internal val TabSelected = Color(0x14101720)
internal val TabEdge = Color(0x1F101720)

/**
 * Frosted-glass for the floating bar, matching iOS `.ultraThinMaterial`: whatever scrolls
 * underneath is blurred and tinted white. Real backdrop blur needs API 31+; below that haze
 * falls back to a plain translucent scrim, which still reads as glass.
 */
internal val Glass = HazeStyle(
    tint = Color.White.copy(alpha = 0.72f),
    blurRadius = 20.dp,
    noiseFactor = 0.03f,
)

// Bottom-bar tabs, left to right.
internal const val TAB_CONTACTS = 0
internal const val TAB_CALLS = 1
internal const val TAB_CHATS = 2
internal const val TAB_SETTINGS = 3
private val AvatarColors = listOf(
    Color(0xFF5B8DEF), Color(0xFFEF6F6C), Color(0xFF3FBF8F), Color(0xFFF0A84A),
    Color(0xFF9B7EDE), Color(0xFF48B0C7), Color(0xFFE07AAE),
)

private fun now(): String = SimpleDateFormat("h:mm a", Locale.US).format(Date())

/** Clock label for a message read back from the transcript, which stores epoch millis. */
private fun clockLabel(ts: Long): String =
    if (ts <= 0L) "" else SimpleDateFormat("h:mm a", Locale.US).format(Date(ts))
/** Short "time from now" label for a unix-seconds target, e.g. "10m", "1h", "1d". */
private fun relLabel(targetUnixSecs: Long): String {
    val s = targetUnixSecs - System.currentTimeMillis() / 1000
    if (s <= 0) return "now"
    return when {
        s < 3600 -> "${(s / 60).coerceAtLeast(1)}m"
        s < 86400 -> "${s / 3600}h"
        else -> "${s / 86400}d"
    }
}
internal fun avatarColor(name: String) = AvatarColors[(name.hashCode() and 0x7fffffff) % AvatarColors.size]
internal fun initials(name: String) =
    name.trim().split(" ").filter { it.isNotEmpty() }.take(2).joinToString("") { it.first().uppercase() }

// ─────────────────────────────── models ─────────────────────────────────────
internal data class Chat(
    val name: String, val last: String, val time: String, val unread: Int = 0,
    val devicePub: String = "", val identityPub: String = "", val isContact: Boolean = false,
    /** A group chat's id (Groups.kt); then identityPub is the transcript key "g:<id>". */
    val group: String = "",
    /** When the last message was, for the order of the list (0 = never). */
    val ts: Long = 0L,
    val fav: Boolean = false,
)

private enum class Kind { TEXT, IMAGE, VOICE, FILE }

/**
 * A document's original name has nowhere to live in the manifest — spec §8.2 carries mime and
 * size but no filename — so it rides in front of the caption behind a NUL, which cannot occur
 * in text the user typed. A `file_name` field in the manifest would be the honest fix.
 */
private const val FILE_NAME_SEP = '\u0000'

private fun fileCaption(name: String, caption: String) =
    if (caption.isBlank()) name else "$name$FILE_NAME_SEP$caption"

/** Split what `fileCaption` packed: (display name, caption). */
private fun splitFileCaption(packed: String): Pair<String, String> {
    val i = packed.indexOf(FILE_NAME_SEP)
    return if (i < 0) packed to "" else packed.substring(0, i) to packed.substring(i + 1)
}

/** "240 KB", "1.8 MB" — what a document bubble shows under its name. */
private fun sizeLabel(bytes: Long): String = when {
    bytes <= 0L -> ""
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    else -> String.format(Locale.US, "%.1f MB", bytes / 1048576.0)
}

/** True for anything we cannot render inline and therefore treat as a document. */
internal fun isFileMime(mime: String) =
    !(mime.startsWith("image/") || mime.startsWith("video/"))
private enum class State {
    PLAIN, SEALING, OPENED,
    /** Received but time-locked: the gateways withhold the shares until `revealAt`, so there is
     *  nothing to render yet. The bubble shows a lock + countdown, never a hint of the content. */
    LOCKED,
}

private data class Msg(
    val id: Long,
    val text: String,
    val incoming: Boolean,
    val time: String,
    val kind: Kind = Kind.TEXT,
    val state: State = State.PLAIN,
    val read: Boolean = true,
    val mode: String = "STRICT",
    val sealedFor: String? = null, // set when sealed to a real contact's device key
    val revealAt: Long = 0, // unix secs: timelocked to open at/after this time (0 = none)
    val destroyAt: Long = 0, // unix secs: self-destructs after this time (0 = none)
    val mediaPath: String = "", // decrypted file on THIS device only; never uploaded
    val mediaMime: String = "",
    /** Plaintext byte count, for the size line on a document bubble. 0 when unknown. */
    val mediaSize: Long = 0,
    /** Set on a LOCKED placeholder so the real item can replace it when the window opens. */
    val lockedSealId: String = "",
    /** The seal this bubble came from, so the live poll can tell "already on screen" apart from
     *  "already in the store". Those are NOT the same thing: two poll loops run concurrently (the
     *  chat list and the open conversation), and whichever gets there first consumes the store's
     *  one-shot dedup — which used to mean the message never appeared until you left the chat and
     *  came back. Dedup the UI on this, not on the store's return value. */
    val sealId: String = "",
    /** True only for the bubble that replaced a LOCKED placeholder this session — it earns the
     *  gradient halo. Not persisted: a timelock opens once, and reopening the chat later should
     *  show an ordinary photo, not a fresh celebration. */
    val justRevealed: Boolean = false,
    /** Who sent it, in a group chat (shown above the text); "" in a 1:1 chat. */
    val from: String = "",
    /** A line about the group itself ("Maya added Tef"), shown as a small centred note. */
    val sys: Boolean = false,
    /** Self-destruct counted from when it's first seen: seconds, [BURN_VIEW_ONCE], or 0 (TimedMessage.kt).
     *  Its countdown, once started, is [destroyAt]. */
    val burnAfter: Long = 0,
    /** A view-once message has been seen on this phone: it goes when the chat is left. */
    val viewed: Boolean = false,
    /** What it answers, or that it was forwarded (Respond.kt); [text] is without that head. */
    val quote: ReplyHead? = null,
    /** Who sent it in a group chat (identity), for Reply privately; "" otherwise. */
    val fromId: String = "",
    /** When it went or came (ms): how long it can still be edited or deleted for everyone (Edits.kt). */
    val at: Long = System.currentTimeMillis(),
    /** Its writer changed its words (Edits.kt): [text] is the new words, "Edited" by the time. */
    val edited: Boolean = false,
    /** Deleted for everyone (Edits.kt): "This message was deleted" in its place. */
    val deleted: Boolean = false,
    /** In a group, a post to a circle (Circles.kt): [SEC_ANN], an added circle's id, or [SEC_SOON]
     *  for an Upcoming notice; "" for an ordinary message. */
    val section: String = "",
    /** The post's key: an Upcoming notice and the post it is for share it. */
    val postKey: String = "",
    /** An Upcoming notice: when its post opens (unix secs), and the post's circle. */
    val opensAt: Long = 0,
    val forSection: String = "",
)

/** [this] as the store has it now ([o], Edits.kt): its new words if edited, a gap if deleted. */
private fun Msg.asStored(o: JSONObject?): Msg = when {
    o == null -> this
    o.optBoolean("deleted") -> if (deleted) this else copy(
        deleted = true, text = "", kind = Kind.TEXT, mediaPath = "", mediaMime = "", mediaSize = 0,
        quote = null, burnAfter = 0, destroyAt = 0, viewed = false, edited = false,
        revealAt = 0, justRevealed = false, // no "opens in" under a gap
    )
    o.has("edited_at") -> ReplyMark.body(o.optString("text")).let { x -> if (edited && text == x) this else copy(text = x, edited = true) }
    else -> this
}

/** Give up opening a seal after this many *permanent* failures (see `openFailures`). Generous
 *  enough that a blip never discards a real message, small enough that a dead seal stops eating
 *  poll cycles within about a minute. */
private const val MAX_OPEN_ATTEMPTS = 5

/** True only when a seal can NEVER open, so it is safe to stop retrying it.
 *
 *  Being wrong in the "permanent" direction silently loses a real message, so this is a
 *  whitelist of transient states rather than a blacklist: anything about the timelock, missing
 *  key shares, or chain finality is a gate that will clear on its own and must keep retrying.
 *  Only failures that no amount of waiting can fix — ciphertext we cannot decrypt, a malformed
 *  or truncated bundle — count against the give-up budget. */
private fun isPermanentOpenFailure(reason: String): Boolean {
    val r = reason.lowercase()
    val transient = listOf("locked", "share", "final", "pending", "quorum", "not yet", "await")
    return transient.none { it in r }
}

// ─────────────────────── identity + contacts (persisted) ────────────────────
internal data class Contact(val name: String, val address: String, val devicePub: String, val identityPub: String, val phone: String)

/** One lock for every Store: the screens' and a wake-up's (Push.kt) never overwrite each other. */
private val STORE_LOCK = Any()

private class Store(ctx: Context) {
    private val p = ctx.getSharedPreferences("denvion", Context.MODE_PRIVATE)
    private val app: Context = ctx.applicationContext
    fun identity(): JSONObject? = p.getString("identity", null)?.let { JSONObject(it) }
    fun saveIdentity(j: JSONObject) = p.edit().putString("identity", j.toString()).apply()
    fun contacts(): JSONArray = p.getString("contacts", null)?.let { JSONArray(it) } ?: JSONArray()
    /** Save a contact. Someone already saved (same identity_pub) is updated in place, never added
     *  twice: one iPhone saved as both "ios" and "Tef" crashed Go live (two squad chips with one key). */
    fun addContact(c: JSONObject) {
        val a = contacts()
        val idp = c.optString("identity_pub")
        val same = if (idp.isBlank()) null else (0 until a.length()).map { a.getJSONObject(it) }.firstOrNull { it.optString("identity_pub") == idp }
        if (same != null) mergeContact(same, c) else a.put(c)
        p.edit().putString("contacts", a.toString()).apply()
    }
    /** The later save's fields win; a blank one doesn't wipe what we had (e.g. the phone). */
    private fun mergeContact(into: JSONObject, from: JSONObject) {
        val keys = from.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = from.optString(k)
            if (v.isNotBlank()) into.put(k, v)
        }
    }
    /** Merge people saved twice (same identity_pub), possible before addContact checked: one entry
     *  each, where the first one was, with the later save's fields. Saved back only if any were. */
    fun mergeDuplicateContacts() {
        val a = contacts()
        val out = JSONArray()
        val first = HashMap<String, JSONObject>()
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            val idp = o.optString("identity_pub")
            val seen = if (idp.isBlank()) null else first[idp]
            if (seen != null) {
                mergeContact(seen, o)
                continue
            }
            if (idp.isNotBlank()) first[idp] = o
            out.put(o)
        }
        if (out.length() != a.length()) p.edit().putString("contacts", out.toString()).apply()
    }
    /** Add a contact parsed from a card (from an inbound message) unless one with the same
     *  identity_pub already exists. Returns true if it was newly added. */
    fun addContactFromCard(card: JSONObject): Boolean {
        val idp = card.optString("identity_pub")
        val a = contacts()
        if (idp.isNotBlank()) for (i in 0 until a.length()) if (a.getJSONObject(i).optString("identity_pub") == idp) return false
        a.put(
            JSONObject().put("name", card.optString("name", "Contact")).put("address", card.optString("address"))
                .put("device_pub", card.optString("device_pub")).put("identity_pub", idp),
        )
        p.edit().putString("contacts", a.toString()).apply()
        return true
    }
    /** A saved person changed on Edit contact: put in place of the old entry (matched by its identity_pub when it had
     *  one, else by its old name), where it was in the list. A new code that is someone already saved: one entry. */
    fun replaceContact(oldIdentityPub: String, oldName: String, c: JSONObject) {
        val a = contacts()
        val newId = c.optString("identity_pub")
        val out = JSONArray()
        var placed = false
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            val old = if (oldIdentityPub.isNotBlank()) o.optString("identity_pub") == oldIdentityPub else o.optString("name") == oldName
            when {
                old && !placed -> { out.put(c); placed = true }
                newId.isNotBlank() && o.optString("identity_pub") == newId -> {} // the same person saved again: this edit wins
                else -> out.put(o)
            }
        }
        if (!placed) out.put(c)
        p.edit().putString("contacts", out.toString()).apply()
    }
    /** Remove a saved contact (match by identity_pub when present, else by name). */
    fun removeContact(identityPub: String, name: String) {
        val a = contacts(); val out = JSONArray()
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            val match = if (identityPub.isNotBlank()) o.optString("identity_pub") == identityPub else o.optString("name") == name
            if (!match) out.put(o)
        }
        p.edit().putString("contacts", out.toString()).apply()
    }

    // backend host (relay + gateways + directory)
    fun serverHost(): String = Server.effectiveHost(p.getString("server_host", Server.DEFAULT_HOST) ?: Server.DEFAULT_HOST)
    fun saveServerHost(h: String) = p.edit().putString("server_host", h.trim()).apply()

    // received messages, persisted + deduped per mailbox tag (all my inbound share my tag).
    fun inbox(tag: String): JSONArray = p.getString("inbox_$tag", null)?.let { JSONArray(it) } ?: JSONArray()
    /** Append a received message (tagged with the sender's identity_pub); false if already stored. */
    fun addInbox(tag: String, sealId: String, text: String, sender: String): Boolean {
        val a = inbox(tag)
        for (i in 0 until a.length()) if (a.getJSONObject(i).optString("id") == sealId) return false
        a.put(JSONObject().put("id", sealId).put("text", text).put("sender", sender).put("ts", System.currentTimeMillis()))
        p.edit().putString("inbox_$tag", a.toString()).apply()
        return true
    }
    /** Drop every received message from a given sender (used when deleting that conversation). */
    fun clearInboxFrom(tag: String, sender: String) {
        if (tag.isBlank()) return
        val a = inbox(tag); val out = JSONArray()
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            if (o.optString("sender") != sender) out.put(o)
        }
        p.edit().putString("inbox_$tag", out.toString()).apply()
    }

    // Per-conversation transcript (BOTH directions), keyed by the peer's identity_pub — the durable
    // chat history. (inbox_<tag> above is only the opened-seal dedup set for incoming.)
    fun thread(peer: String): JSONArray =
        if (peer.isBlank()) JSONArray() else p.getString("thread_$peer", null)?.let { JSONArray(it) } ?: JSONArray()
    /** Append a message to a conversation (dedup by id); false if already stored. */
    fun addThreadMsg(
        peer: String,
        id: String,
        text: String,
        incoming: Boolean,
        media: String = "", // local path to the DECRYPTED file (this device only)
        mime: String = "",
        destroyAt: Long = 0, // persisted so a self-destruct still fires after an app restart
        // Sent AS a document. Not derivable from the mime: a photo sent deliberately as a file
        // has an image mime but must still come back as a file bubble after a restart.
        asFile: Boolean = false,
        // In a group chat: who sent it (identity pub) and the name to show above it.
        from: String = "",
        fromName: String = "",
        // A line about the group itself rather than a message.
        sys: Boolean = false,
        // Self-destruct counted from when it's first seen (TimedMessage.kt); 0 = none.
        burnAfter: Long = 0,
        // In a group, a post to a circle (Circles.kt) and its key; an Upcoming notice, or one of
        // mine set to open later, when it opens (unix secs); a notice, its post's circle.
        section: String = "",
        postKey: String = "",
        opensAt: Long = 0,
        forSection: String = "",
    ): Boolean { synchronized(STORE_LOCK) {
        if (peer.isBlank()) return false
        val a = thread(peer)
        for (i in 0 until a.length()) if (a.getJSONObject(i).optString("id") == id) return false
        val o = JSONObject().put("id", id).put("text", text).put("incoming", incoming)
            .put("ts", System.currentTimeMillis()).put("media", media).put("mime", mime)
            .put("destroy_at", destroyAt).put("read", false).put("file", asFile)
            // "seen" is MY reading of an incoming message (the unread count); "read" is the
            // other person's receipt for one of mine.
            .put("seen", !incoming)
        if (from.isNotBlank()) o.put("from", from).put("from_name", fromName)
        if (sys) o.put("sys", true)
        if (burnAfter != 0L) o.put("burn_after", burnAfter)
        if (section.isNotEmpty()) o.put("sec", section)
        if (postKey.isNotEmpty()) o.put("ak", postKey)
        if (opensAt > 0) o.put("at", opensAt)
        if (forSection.isNotEmpty()) o.put("f", forSection)
        a.put(o)
        p.edit().putString("thread_$peer", a.toString()).apply()
        // an edit or a delete that came before this message (Edits.kt): applied now, so it never shows
        if (incoming && !sys && p.contains("pending_changes_$peer")) applyPendingChanges(this, peer)
        return true
    } }

    /** One stored message of a conversation, by its id; null if it isn't there. */
    fun threadMsg(peer: String, id: String): JSONObject? {
        if (peer.isBlank() || id.isBlank()) return null
        val a = thread(peer)
        for (i in 0 until a.length()) a.optJSONObject(i)?.takeIf { it.optString("id") == id }?.let { return it }
        return null
    }

    /** Change one stored message in place (Edits.kt); false if it isn't there. */
    fun changeThreadMsg(peer: String, id: String, change: (JSONObject) -> Unit): Boolean { synchronized(STORE_LOCK) {
        if (peer.isBlank() || id.isBlank()) return false
        val a = thread(peer)
        for (i in 0 until a.length()) {
            val o = a.optJSONObject(i) ?: continue
            if (o.optString("id") != id) continue
            change(o)
            p.edit().putString("thread_$peer", a.toString()).apply()
            return true
        }
        return false
    } }

    /** Edits and deletes waiting for their message (Edits.kt). */
    fun pendingChanges(peer: String): List<PendingChange> = pendingChangesOf(p.getString("pending_changes_$peer", null))
    fun savePendingChanges(peer: String, list: List<PendingChange>) {
        if (list.isEmpty()) p.edit().remove("pending_changes_$peer").apply()
        else p.edit().putString("pending_changes_$peer", pendingChangesJson(list, System.currentTimeMillis())).apply()
    }

    /**
     * Delete a message's file from this phone, unless something else still shows it (another
     * message, here or in another chat, or a group's folder) or it isn't the app's own.
     */
    fun dropFile(path: String) {
        if (path.isBlank()) return
        val f = java.io.File(path)
        val mine = runCatching { f.canonicalPath.startsWith(app.filesDir.canonicalPath + java.io.File.separator) }.getOrDefault(false)
        if (!mine) return
        val quoted = JSONObject.quote(path).removeSurrounding("\"")
        val used = p.all.any { (k, v) -> k.startsWith("thread_") && v is String && (v.contains(quoted) || v.contains(path)) }
        if (used || RoomFiles.has(app, path)) return
        runCatching { f.delete() }
    }

    /** The opened-seal log keeps each message's text: an edited or deleted one's goes (Edits.kt). */
    fun forgetInboxText(sealId: String) { synchronized(STORE_LOCK) {
        if (sealId.isBlank()) return
        val e = p.edit()
        var changed = false
        for ((k, v) in p.all) {
            if (!k.startsWith("inbox_") || v !is String || !v.contains(sealId)) continue
            val a = runCatching { JSONArray(v) }.getOrNull() ?: continue
            for (i in 0 until a.length()) a.optJSONObject(i)?.takeIf { it.optString("id") == sealId }?.put("text", "")
            e.putString(k, a.toString())
            changed = true
        }
        if (changed) e.apply()
    } }

    /** A message deleted for everyone: its notification goes too (posted under its seal id). */
    fun cancelNotification(sealId: String) {
        runCatching { androidx.core.app.NotificationManagerCompat.from(app).cancel(sealId, NOTIF_MSG_ID) }
    }

    /** The newest entry of a conversation and how many incoming ones I haven't seen. */
    fun threadSummary(peer: String): Pair<JSONObject?, Int> {
        val a = thread(peer)
        if (a.length() == 0) return null to 0
        // Messages from before unread counts existed count as seen, or every old chat would
        // light up the first time this version opens.
        val since = unreadSince()
        var unread = 0
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            if (o.optBoolean("incoming") && !o.optBoolean("seen", true) && o.optLong("ts") >= since && !o.optBoolean("sys")) unread++
        }
        return a.getJSONObject(a.length() - 1) to unread
    }

    /** When I last looked in each circle of group chat [key] (Circles.kt): circle id -> epoch ms. */
    fun circleSeen(key: String): Map<String, Long> {
        val o = p.getString("circle_seen_$key", null)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return emptyMap()
        return o.keys().asSequence().associateWith { o.optLong(it) }
    }

    /** I looked in [circle] of group chat [key] just now. */
    fun markCircleSeen(key: String, circle: String) { synchronized(STORE_LOCK) {
        if (key.isBlank() || circle.isBlank()) return
        val o = p.getString("circle_seen_$key", null)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()
        o.put(circle, System.currentTimeMillis())
        p.edit().putString("circle_seen_$key", o.toString()).apply()
    } }

    /** I opened the chat: everything in it is seen. */
    fun markThreadSeen(peer: String) { synchronized(STORE_LOCK) {
        if (peer.isBlank()) return
        val a = thread(peer)
        var changed = false
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            if (o.optBoolean("incoming") && !o.optBoolean("seen", true)) {
                o.put("seen", true)
                changed = true
            }
        }
        if (changed) p.edit().putString("thread_$peer", a.toString()).apply()
    } }

    fun unreadSince(): Long {
        val t = p.getLong("unread_since", 0L)
        if (t > 0L) return t
        val now = System.currentTimeMillis()
        p.edit().putLong("unread_since", now).apply()
        return now
    }

    /** Chats starred as favourites (transcript keys). */
    fun favourites(): Set<String> = p.getStringSet("favourites", emptySet()) ?: emptySet()
    fun setFavourite(key: String, on: Boolean) {
        val s = favourites().toMutableSet()
        if (on) s.add(key) else s.remove(key)
        p.edit().putStringSet("favourites", s).apply()
    }

    /** A chat's pinned messages (Pins.kt), oldest first; ones whose time is up are left out. */
    fun pins(key: String): List<Pin> = pinsOf(p.getString("pins_$key", null)).filter { it.until > System.currentTimeMillis() / 1000 }
    fun savePins(key: String, pins: List<Pin>) { p.edit().putString("pins_$key", pinsJson(pins)).apply() }

    /** A chat's reactions (Respond.kt), one per person per message. */
    fun reactions(key: String): List<Reaction> = reactionsOf(p.getString("reactions_$key", null))
    fun saveReactions(key: String, list: List<Reaction>) { p.edit().putString("reactions_$key", reactionsJson(list)).apply() }

    /** The one group pinned to the tab bar, between Chats and Settings (its id), or "". Only on this phone. */
    fun pinnedGroup(): String = p.getString("pinned_group", "") ?: ""
    fun setPinnedGroup(id: String) { p.edit().putString("pinned_group", id).apply() }

    /** My own lists on the chat list (CustomList, ChatScreens.kt), in the order made. Only on this phone. */
    fun customLists(): List<CustomList> = runCatching {
        val a = JSONArray(p.getString("custom_lists", "[]"))
        (0 until a.length()).map { i ->
            val o = a.getJSONObject(i)
            val k = o.optJSONArray("keys") ?: JSONArray()
            CustomList(o.getString("id"), o.optString("name"), (0 until k.length()).map { k.getString(it) }.toSet())
        }
    }.getOrDefault(emptyList())
    fun saveCustomLists(lists: List<CustomList>) {
        val a = JSONArray()
        for (l in lists) a.put(JSONObject().put("id", l.id).put("name", l.name).put("keys", JSONArray(l.keys.toList())))
        p.edit().putString("custom_lists", a.toString()).apply()
    }

    /**
     * Seals we have already sent a read receipt for.
     *
     * Persisted, because "have I acknowledged this?" must survive the app being closed. Without
     * it, a message that arrived while the app was shut is opened by the chat-list poll on next
     * launch, marked seen, and then skipped by the conversation poll — so the sender's tick would
     * never turn blue no matter how many times the chat was opened.
     */
    fun hasReceipted(sealId: String): Boolean =
        p.getStringSet("receipted", emptySet())?.contains(sealId) == true

    fun markReceipted(sealIds: Collection<String>) {
        if (sealIds.isEmpty()) return
        val cur = p.getStringSet("receipted", emptySet())?.toMutableSet() ?: mutableSetOf()
        cur.addAll(sealIds)
        p.edit().putStringSet("receipted", cur).apply()
    }

    /** Incoming seal ids in this peer's transcript — the candidates to acknowledge on open. */
    fun incomingSealIds(peer: String): List<String> {
        if (peer.isBlank()) return emptyList()
        val a = thread(peer)
        val out = mutableListOf<String>()
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            if (o.optBoolean("incoming")) o.optString("id").takeIf { it.isNotBlank() }?.let { out.add(it) }
        }
        return out
    }

    /**
     * Mark one of OUR sent messages as read, because the recipient told us so.
     *
     * Matched by seal id — which is why an outgoing message is persisted under its seal id rather
     * than a local counter: the receipt travels with the seal id and nothing else identifies the
     * message on both devices.
     */
    fun markThreadRead(peer: String, sealId: String): Boolean { synchronized(STORE_LOCK) {
        if (peer.isBlank() || sealId.isBlank()) return false
        val a = thread(peer)
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            if (o.optString("id") == sealId && !o.optBoolean("read")) {
                o.put("read", true)
                // Self-destruct after opening: they have opened it, so my copy's countdown starts too.
                val burn = o.optLong("burn_after")
                if (burn != 0L && o.optLong("destroy_at") == 0L) {
                    o.put("destroy_at", burnDeadline(burn, System.currentTimeMillis() / 1000))
                }
                p.edit().putString("thread_$peer", a.toString()).apply()
                return true
            }
        }
        return false
    } }
    fun clearThread(peer: String) { if (peer.isNotBlank()) p.edit().remove("thread_$peer").apply() }

    /** Drop a self-destructed item from the durable transcript so it never comes back on reopen. */
    fun removeThreadMedia(peer: String, mediaPath: String) {
        if (peer.isBlank() || mediaPath.isBlank()) return
        val a = thread(peer)
        val keep = JSONArray()
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            if (o.optString("media") != mediaPath) keep.put(o)
        }
        p.edit().putString("thread_$peer", keep.toString()).apply()
    }

    /** Drop one message (a burnt one) from the durable transcript, by its seal id. */
    fun removeThreadMsg(peer: String, id: String) { synchronized(STORE_LOCK) {
        if (peer.isBlank() || id.isBlank()) return
        val a = thread(peer)
        val keep = JSONArray()
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            if (o.optString("id") != id) keep.put(o)
        }
        if (keep.length() != a.length()) p.edit().putString("thread_$peer", keep.toString()).apply()
    } }

    /** A self-destructing message was seen: its countdown runs to [destroyAt], or (view once) it is [viewed]. */
    fun startThreadBurn(peer: String, id: String, destroyAt: Long, viewed: Boolean) { synchronized(STORE_LOCK) {
        if (peer.isBlank() || id.isBlank()) return
        val a = thread(peer)
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            if (o.optString("id") != id) continue
            if (destroyAt > 0L) o.put("destroy_at", destroyAt)
            if (viewed) o.put("viewed", true)
            p.edit().putString("thread_$peer", a.toString()).apply()
            return
        }
    } }

    /**
     * Messages that are gone, out of the transcript: view-once ones already seen here, and ones whose
     * time ran out while the chat was closed (or scrolled away), which used to come back on reopen
     * just long enough to burn again. Returns their files, to delete.
     */
    fun dropBurnt(peer: String): List<String> { synchronized(STORE_LOCK) {
        if (peer.isBlank()) return emptyList()
        val a = thread(peer)
        val keep = JSONArray()
        val files = mutableListOf<String>()
        val now = System.currentTimeMillis() / 1000
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            val dz = o.optLong("destroy_at")
            if ((o.optLong("burn_after") == BURN_VIEW_ONCE && o.optBoolean("viewed")) || (dz > 0L && dz <= now)) {
                o.optString("media").takeIf { it.isNotBlank() }?.let { files.add(it) }
            } else keep.put(o)
        }
        if (keep.length() != a.length()) p.edit().putString("thread_$peer", keep.toString()).apply()
        return files
    } }
}

private fun loadOrCreateIdentity(store: Store): JSONObject {
    store.identity()?.let { return it }
    val id = JSONObject(SealCore.newIdentity("Me"))
    store.saveIdentity(id)
    return id
}

/** Parse a pasted/scanned contact code, tolerant of copy noise: strips whitespace/newlines and
 *  auto-adds the "denvion:" prefix if the user copied only the card body. Returns null if invalid. */
private fun tryParseCard(code: String): JSONObject? {
    val cleaned = code.trim().replace(Regex("\\s"), "")
    if (cleaned.isEmpty()) return null
    // A whole shared message pasted ("Add … on SoonLoop with this code: denvion:…"): the code in it first.
    val inText = Regex("denvion:[1-9A-HJ-NP-Za-km-z]+").find(code)?.value
    val candidates = listOfNotNull(inText) +
        (if (cleaned.startsWith("denvion:")) listOf(cleaned) else listOf(cleaned, "denvion:$cleaned"))
    for (cand in candidates) {
        val r = runCatching { JSONObject(SealCore.parseCard(cand)) }.getOrNull() ?: continue
        if (r.optBoolean("ok")) return r
    }
    return null
}

private fun loadContacts(store: Store): List<Contact> {
    store.mergeDuplicateContacts()
    val a = store.contacts()
    return (0 until a.length()).map {
        val o = a.getJSONObject(it)
        Contact(o.optString("name"), o.optString("address"), o.optString("device_pub"), o.optString("identity_pub"), o.optString("phone"))
    }
}

/** Where an opened message belongs (see [routeIncoming]). */
private data class Routed(
    /** Transcript key: the sender's identity pub, or "g:<id>" for a group. */
    val key: String,
    /** What to show: a group message without its envelope, a group change as a sentence. */
    val text: String,
    /** In a group: who sent it, and the name to show above it. */
    val from: String = "",
    val fromName: String = "",
    val sys: Boolean = false,
    val group: Group? = null,
    /** Self-destruct counted from when it's first seen, from the message's [BurnMark]; 0 = none. */
    val burnAfter: Long = 0,
    /** A group post to a circle (Circles.kt), its key; an Upcoming notice, when and for which circle. */
    val section: String = "",
    val postKey: String = "",
    val opensAt: Long = 0,
    val forSection: String = "",
)

/** A group message's notification title: the group, and the circle a post is for (Circles.kt). */
private fun groupNotifyTitle(r: Routed): String {
    val g = r.group ?: return ""
    return g.name + when (r.section) {
        "" -> ""
        SEC_ANN -> " · 📢 " + circleName(SEC_ANN, g)
        SEC_SOON -> " · Coming up"
        else -> circleName(r.section, g).let { if (it.isBlank()) "" else " · $it" }
    }
}

/** The name I know someone by: my contact name, else [fallback]. */
private fun knownName(store: Store, identityPub: String, fallback: String): String {
    val a = store.contacts()
    for (i in 0 until a.length()) {
        val o = a.getJSONObject(i)
        if (o.optString("identity_pub") == identityPub) return o.optString("name").ifBlank { fallback }
    }
    return fallback
}

/**
 * Route an opened message. A 1:1 message stays with its sender. A group message (Groups.kt)
 * brings the group up to date and goes to the group's transcript. null = a group message this
 * phone must drop (not from a member).
 */
private fun routeIncoming(groups: GroupStore, store: Store, me: String, sender: String, cardName: String, text: String): Routed? {
    val env = GroupEnvelope.parse(text) ?: return BurnMark.split(text).let { (burn, t) -> Routed(sender, t, burnAfter = burn) }
    val name = knownName(store, sender, env.group.member(sender)?.name ?: cardName.ifBlank { "Someone" })
    val up = applyGroupEnvelope(groups, env, sender, name, me) ?: run {
        android.util.Log.w("Groups", "dropped a message for group ${env.group.id.take(8)} from ${sender.take(12)}")
        return null
    }
    // A message's burn time sits in front of its body, inside the envelope; a group change has none.
    val (burn, line) = if (up.system) 0L to up.line else BurnMark.split(up.line)
    return Routed(up.group.key, line, sender, name, up.system, up.group, burn, up.section, up.key, up.opensAt, up.forSection)
}

/**
 * A pin or unpin in chat [key] by [by] (named [who]; me included): onto the chat's pins (Pins.kt). A
 * pin also leaves a line in the chat, "Maya pinned a message" (its id [lineId]); returned, else null.
 */
private fun applyPinOp(store: Store, key: String, op: PinOp, by: String, me: String, who: String, lineId: String): String? {
    val targets = pinTargets(store.thread(key), key, me)
    store.savePins(key, pinsAfter(store.pins(key), op, by, targets, System.currentTimeMillis()))
    if (!op.pin) return null
    val line = if (by == me) "You pinned a message" else "$who pinned a message"
    store.addThreadMsg(key, lineId, line, false, sys = true) // not unread: a note, like a group change
    return line
}

/** A reaction in chat [key] by [by] (me included): onto the chat's reactions (Respond.kt). */
private fun applyReactOp(store: Store, key: String, op: ReactOp, by: String, me: String) {
    val targets = pinTargets(store.thread(key), key, me)
    store.saveReactions(key, reactionsAfter(store.reactions(key), op, by, targets, System.currentTimeMillis()))
}

/**
 * An edit or a delete in chat [key] from [by] (me included), Edits.kt. Only the message's own
 * writer can change it. One for a message not here yet waits for it. Returns the message's id
 * when something changed.
 */
private fun applyChangeOp(store: Store, key: String, op: ChangeOp, by: String, me: String): String? {
    val targets = pinTargets(store.thread(key), key, me)
    val target = resolvePin(op.ref, targets)?.let { id -> targets.firstOrNull { it.id == id } }
    if (target == null) {
        // not here (yet): a timelocked message still shut, or one still on its way
        if (by != me) store.savePendingChanges(key, store.pendingChanges(key) + PendingChange(op, by, System.currentTimeMillis()))
        return null
    }
    if (target.author != by) {
        android.util.Log.w("Edits", "refused a change to ${target.id.take(12)}: not its writer")
        return null
    }
    return if (op.delete) {
        deleteStored(store, key, target, targets)
        target.id
    } else if (target.hash.isEmpty()) {
        null // a photo or a file: only words are edited
    } else {
        store.changeThreadMsg(key, target.id) { markEdited(it, op.text, System.currentTimeMillis()) }
        store.forgetInboxText(target.id)
        target.id
    }
}

/** A message deleted for everyone: its pins, reactions and file go, a gap stays in its place. */
private fun deleteStored(store: Store, key: String, target: PinTarget, targets: List<PinTarget>) {
    store.savePins(key, store.pins(key).filter { resolvePin(it.ref, targets) != target.id })
    store.saveReactions(key, store.reactions(key).filter { resolvePin(it.ref, targets) != target.id })
    var file = ""
    store.changeThreadMsg(key, target.id) { o ->
        file = o.optString("media")
        tombstone(o, target.ref())
    }
    store.dropFile(file)
    store.forgetInboxText(target.id)
    store.cancelNotification(target.id)
    // replies quoting it: its words come out of their quotes too
    val t = store.thread(key)
    for (i in 0 until t.length()) {
        val o = t.optJSONObject(i) ?: continue
        if (o.optBoolean("deleted") || o.optBoolean("sys") || o.optString("media").isNotBlank()) continue
        val head = ReplyMark.split(o.optString("text")).first ?: continue
        val ref = head.ref ?: continue
        if (head.snippet.isEmpty() || resolvePin(ref, targets) != target.id) continue
        val id = o.optString("id")
        store.changeThreadMsg(key, id) { unquote(it) }
        store.forgetInboxText(id)
    }
}

/** A message came: any edit or delete that was waiting for it now applies (Edits.kt). */
private fun applyPendingChanges(store: Store, key: String) {
    val waiting = store.pendingChanges(key)
    if (waiting.isEmpty()) return
    // only someone else's message can have a change waiting: whose mine are doesn't matter here
    val targets = pinTargets(store.thread(key), key, "")
    val left = ArrayList<PendingChange>()
    for (w in waiting) {
        val target = resolvePin(w.op.ref, targets)?.let { id -> targets.firstOrNull { it.id == id } }
        when {
            target == null -> left += w
            target.author != w.by -> {} // not its writer: dropped
            w.op.delete -> deleteStored(store, key, target, targets)
            target.hash.isNotEmpty() -> {
                store.changeThreadMsg(key, target.id) { markEdited(it, w.op.text, w.at) }
                store.forgetInboxText(target.id)
            }
        }
    }
    store.savePendingChanges(key, left)
}

/** The name in a seal's sender card ("" if none). */
private fun cardNameOf(bundle: JSONObject): String {
    val card = bundle.optString("sender_card")
    if (card.isBlank()) return ""
    val parsed = runCatching { JSONObject(SealCore.parseCard(card)) }.getOrNull() ?: return ""
    return if (parsed.optBoolean("ok")) parsed.optString("name") else ""
}

/** "1 person", "3 people". */
private fun people(n: Int) = if (n == 1) "1 person" else "$n people"

/** The line under a chat's name: its newest message. */
private fun previewOf(o: JSONObject, group: Boolean): String {
    if (o.optBoolean("sys")) return o.optString("text")
    // deleted for everyone, or edited (Edits.kt)
    if (o.optBoolean("deleted")) return if (o.optBoolean("incoming")) "🚫 This message was deleted" else "🚫 You deleted this message"
    val mime = o.optString("mime")
    val text = ReplyMark.body(o.optString("text"))
    val body = when {
        // Not shown in the list: it's meant to be seen in the chat, once.
        o.optLong("burn_after") != 0L && o.optBoolean("incoming") ->
            if (o.optLong("burn_after") == BURN_VIEW_ONCE) "👁 View-once message" else "💥 Disappearing message"
        mime.isBlank() && o.optString("media").isBlank() -> text
        o.optBoolean("file") || isFileMime(mime) -> "📄 $text"
        mime.startsWith("video") -> "🎥 " + text.ifBlank { "Video" }
        else -> "📷 " + text.ifBlank { "Photo" }
    }.lineSequence().firstOrNull().orEmpty()
    val who = when {
        !o.optBoolean("incoming") -> "You: "
        group -> o.optString("from_name").ifBlank { "Someone" } + ": "
        else -> ""
    }
    // an announcement (Circles.kt); an Upcoming notice says what it is itself
    return (if (o.optString("sec") == SEC_ANN) "📢 " else "") + who + body
}

/** The Chats tab: every conversation that has messages, and every group, newest first. */
private fun buildChatRows(store: Store, contacts: List<Contact>, groups: List<Group>): List<Chat> {
    val favs = store.favourites()
    val rows = ArrayList<Chat>()
    for (c in contacts.distinctBy { it.identityPub }) {
        if (c.identityPub.isBlank()) continue
        val (last, unread) = store.threadSummary(c.identityPub)
        // Someone never talked to is under New chat and Contacts, not here.
        if (last == null) continue
        val ts = last.optLong("ts")
        rows += Chat(
            c.name, previewOf(last, false), chatTime(ts), unread, c.devicePub, c.identityPub,
            isContact = true, ts = ts, fav = c.identityPub in favs,
        )
    }
    for (g in groups) {
        val (last, unread) = store.threadSummary(g.key)
        val ts = last?.optLong("ts") ?: g.version
        rows += Chat(
            g.name, last?.let { previewOf(it, true) } ?: "", chatTime(ts), unread,
            identityPub = g.key, group = g.id, ts = ts, fav = g.key in favs,
        )
    }
    return rows.sortedByDescending { it.ts }
}

// ── Configurable backend: relay + 3 gateways + directory all live on ONE host. ──
// Default = the live backbone below (RPC1 is the "default host"). Override it in Settings —
// e.g. "10.0.2.2" for services on the emulator's own host machine. Only a hostname/IP: the
// ports are fixed. Nothing here is secret; the servers only ever see ciphertext + hashes.
object Server {
    const val DEFAULT_HOST = "139.99.144.207" // RPC1
    /** Where the chat services ran before they moved off the validators (2026-12). A saved
     *  Settings value equal to one of these means "the default", not a machine the user pinned,
     *  so phones that saved the old default follow the move instead of losing their backend. */
    private val LEGACY_DEFAULT_HOSTS = setOf("51.79.176.134", "139.99.150.23", "51.79.162.80")
    private const val BATCH_SHARD_BASE_PORT = 9400
    @Volatile var host: String = DEFAULT_HOST
    // The chat backbone runs on the two RPC servers (RPC1, RPC2), not on validators, so a chat
    // bug or traffic spike can never slow block production. Either server can be down and
    // messages still send and deliver.
    val nodeHosts = listOf("139.99.144.207", "51.89.43.171")
    // 3 gateways (any 2 of 3 open a message) on two machines, so RPC1 holds two of them. The key
    // shares are encrypted to the recipient's device: no gateway, and no machine holding two,
    // can read a message. What two-on-one-machine weakens is only the release rule (RPC1 alone
    // could release a timed message early), and opening needs RPC1 up.
    private val gatewayEndpoints = listOf(
        "http://139.99.144.207:9201",
        "http://51.89.43.171:9201",
        "http://139.99.144.207:9202",
    )

    /** Dynamic consensus/RPC membership; Skyreach service roles stay separately controlled. */
    val rpcUrls: List<String> get() =
        if (pinned) listOf("http://$host:8901") else ValidatorDiscovery.rpcUrls

    /** A saved host, with the pre-move defaults read as today's default. */
    fun effectiveHost(saved: String): String =
        if (saved.trim() in LEGACY_DEFAULT_HOSTS) DEFAULT_HOST else saved

    fun configure(context: Context, configuredHost: String) {
        host = effectiveHost(configuredHost)
        ValidatorDiscovery.start(context)
    }

    /** True when Settings points us at one specific machine instead of the live backbone. */
    private val pinned: Boolean get() = host.isNotBlank() && host != DEFAULT_HOST

    // Replicated relays: ship the ciphertext to ALL, read from ALL (merge) — delivery survives
    // any node outage as long as one relay that got the message is up.
    // Pinned to one host (dev/self-host), everything runs on that machine instead.
    val relays: List<String> get() = if (pinned) {
        listOf("http://$host:9200")
    } else {
        // Prefer the configured/default service host for reads. Writes still visit every relay,
        // but a media download should not wait on an unhealthy relay before trying a healthy one.
        (listOf(host) + nodeHosts).distinct().map { "http://$it:9200" }
    }

    // 3 gateways (t=2 of 3), see gatewayEndpoints. Pinned to one host they sit on consecutive
    // ports — convenient for a local stack, but NOT independent, so dev only.
    val gateways: List<String> get() =
        if (pinned) listOf("http://$host:9201", "http://$host:9202", "http://$host:9203")
        else gatewayEndpoints
    // Replicated directories (gossip + persist server-side): register to ALL, look up on ANY.
    val directories: List<String> get() = nodeHosts.map { "http://$it:9988" }
    // Sixteen fixed message shards. The shard chooses a port; rotating the host order spreads
    // canonical ownership while every other host remains an ordered failover. Legacy :9300
    // stays last during migration so old, already-anchored proofs remain readable.
    fun batchersForSeal(sealId: String): List<String> {
        val shard = SealCore.batchShard(sealId)
        if (shard !in 0..15) return emptyList()
        val port = BATCH_SHARD_BASE_PORT + shard
        if (pinned) return listOf("http://$host:$port", "http://$host:9300")
        val first = shard % nodeHosts.size
        val ordered = nodeHosts.indices.map { nodeHosts[(first + it) % nodeHosts.size] }
        return (ordered.map { "http://$it:$port" } + nodeHosts.map { "http://$it:9300" }).distinct()
    }

    /** Compatibility gate for legacy batchers that still talk only to their colocated RPC.
     *  New batchers advertise `rpc_pool_ready` and do not need this host relationship. */
    fun hasActiveColocatedValidator(serviceUrl: String): Boolean {
        if (pinned) return true
        val serviceHost = runCatching { java.net.URI(serviceUrl).host }.getOrNull() ?: return false
        return rpcUrls.any { rpc ->
            runCatching { java.net.URI(rpc).host == serviceHost }.getOrDefault(false)
        }
    }
}

private fun directoryLookup(phone: String): JSONObject? {
    val commit = runCatching { JSONObject(SealCore.phoneCommitment(phone)).optString("phone_commitment") }.getOrNull()
    if (commit.isNullOrEmpty()) return null
    // try each directory node until one answers (any replica resolves — survives a node outage).
    for (d in Server.directories) {
        val res = runCatching {
            val conn = (java.net.URL("$d/lookup/$commit").openConnection() as java.net.HttpURLConnection).apply {
                connectTimeout = 4000; readTimeout = 4000
            }
            if (conn.responseCode == 200) {
                val card = JSONObject(conn.inputStream.bufferedReader().use { it.readText() }).optString("card")
                JSONObject(SealCore.parseCard(card)).takeIf { it.optBoolean("ok") }
            } else null
        }.getOrNull()
        if (res != null) return res
    }
    return null
}

private fun directoryPublish(phone: String, cardCode: String): Boolean {
    val commit = runCatching { JSONObject(SealCore.phoneCommitment(phone)).optString("phone_commitment") }.getOrNull()
    if (commit.isNullOrEmpty()) return false
    // register to every directory node (they also gossip) — published as long as one accepts.
    var ok = false
    val body = JSONObject().put("commitment", commit).put("card", cardCode).toString()
    for (d in Server.directories) {
        val code = runCatching {
            val conn = (java.net.URL("$d/register").openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = "POST"; doOutput = true; connectTimeout = 4000; readTimeout = 4000
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { it.write(body.toByteArray()) }
            conn.responseCode
        }.getOrDefault(-1)
        if (code == 200) ok = true
    }
    return ok
}

/** A saved person's contact code, rebuilt from their two public keys and a name: the same "denvion:…" their
 *  own phone shows (seal-core ContactCard::encode = base58 of version 1 | chain id 7789 LE | identity_pub |
 *  device_pub | name; nothing in it is signed). "" without both keys. */
internal fun contactCode(identityPubHex: String, devicePubHex: String, name: String): String {
    if (identityPubHex.length != 64 || devicePubHex.length != 64) return ""
    fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    val b = java.io.ByteArrayOutputStream()
    b.write(1)
    var chain = 7789L
    repeat(8) { b.write((chain and 0xff).toInt()); chain = chain shr 8 }
    b.write(hex(identityPubHex))
    b.write(hex(devicePubHex))
    b.write(name.toByteArray(Charsets.UTF_8))
    val bytes = b.toByteArray()
    val alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    val base = java.math.BigInteger.valueOf(58)
    var n = java.math.BigInteger(1, bytes)
    val out = StringBuilder()
    while (n.signum() > 0) {
        val qr = n.divideAndRemainder(base)
        out.append(alphabet[qr[1].toInt()])
        n = qr[0]
    }
    for (x in bytes) if (x.toInt() == 0) out.append('1') else break
    return "denvion:" + out.reverse()
}

private fun qrBitmap(text: String, size: Int = 480): androidx.compose.ui.graphics.ImageBitmap {
    val matrix = com.google.zxing.qrcode.QRCodeWriter().encode(text, com.google.zxing.BarcodeFormat.QR_CODE, size, size)
    val pixels = IntArray(size * size)
    for (y in 0 until size) for (x in 0 until size) {
        pixels[y * size + x] = if (matrix.get(x, y)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
    }
    val bmp = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
    bmp.setPixels(pixels, 0, size, 0, 0, size, size)
    return bmp.asImageBitmap()
}

// Delivery services (see Server above). Ship ciphertext to the relay + shares to gateways.
internal fun httpPost(url: String, body: String): Int = try {
    val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
        requestMethod = "POST"; doOutput = true; connectTimeout = 4000; readTimeout = 4000
        setRequestProperty("Content-Type", "application/json")
    }
    conn.outputStream.use { it.write(body.toByteArray()) }
    conn.responseCode
} catch (e: Exception) { -1 }

internal fun httpGet(url: String): String? = try {
    val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply { connectTimeout = 4000; readTimeout = 4000 }
    if (conn.responseCode == 200) conn.inputStream.bufferedReader().use { it.readText() } else null
} catch (e: Exception) { null }

/**
 * Tell the sender we have read their message (WhatsApp's blue ticks).
 *
 * A receipt is NOT a seal — there is no ciphertext and nothing to open. It is a tiny marker
 * dropped in the sender's own mailbox saying "seal X was read". It carries no content, so the
 * relay learns only that some mailbox acknowledged some seal id, which it already saw delivered.
 *
 * The sender's mailbox tag comes from the device key inside the `sender_card` that travelled with
 * their message — the recipient never has to be told where to reply.
 */
private fun sendReadReceipts(peerDevicePub: String, sealIds: Collection<String>, myIdentityPub: String) {
    if (peerDevicePub.isBlank() || sealIds.isEmpty()) return
    val tag = runCatching { JSONObject(SealCore.mailboxTag(peerDevicePub)).optString("mailbox_tag") }
        .getOrNull().orEmpty()
    if (tag.isBlank()) return
    for (sealId in sealIds) {
        if (sealId.isBlank()) continue
        val item = JSONObject()
            .put("seal_id", "rcpt-$sealId")       // unique so the relay dedups it like any item
            .put("receipt", JSONObject().put("read_seal", sealId).put("by", myIdentityPub))
        for (r in Server.relays) httpPost("$r/inbox/$tag", item.toString())
    }
}

/** Ship a shippable seal: {seal_id,bundle} → ALL relays, each share → a gateway (+ finalize).
 *  Returns true only when the ciphertext, one batch commitment, and a threshold of shares were
 *  accepted. A pending /finalize is normal; gateways verify the chain again at release time.
 *
 *  The batcher, the relays and the gateways are independent, so they are contacted at the same
 *  time. Done one after another (as before) a send cost about ten WAN round trips, several of
 *  them to the far server, before the message was fully out. */
internal suspend fun shipSeal(ship: JSONObject, leafQueued: Boolean = false): Boolean = coroutineScope {
    val tag = ship.optString("mailbox_tag")
    val sealId = ship.optString("seal_id")
    // carry seal_id alongside the ciphertext so the recipient (who has neither) can collect shares.
    val item = JSONObject().put("seal_id", sealId).put("bundle", ship.getJSONObject("bundle")).apply {
        // sealed while typing: its batch proof may already be here (see CarriedProofs)
        CarriedProofs.take(sealId)?.let { proof -> runCatching { put("anchor_proof", JSONObject(proof)) } }
    }.toString()
    val bundle = ship.getJSONObject("bundle")
    // Submit once to the canonical batcher. Later entries are failovers, not extra anchors.
    // Started first: the anchor (what the recipient waits for) cannot begin before the leaf.
    // A message sealed while its text was being typed (PreSeal) handed its leaf over then.
    val batcher = async(Dispatchers.IO) { leafQueued || submitLeafForBatching(sealId, bundle) }
    // replicate the ciphertext to every relay so any one of them can serve the recipient.
    val relays = Server.relays.map { r -> async(Dispatchers.IO) { httpPost("$r/inbox/$tag", item) in 200..299 } }
    val shares = ship.getJSONArray("shares")
    val gateways = Server.gateways
    // The timelock travels to the gateways as the SIGNED LEAF, not as bare numbers: the
    // gateway verifies the sender signature and reads the window out of the leaf, so nobody
    // else can install a different one.
    val window = JSONObject()
        .put("signed_leaf", bundle.opt("signed_leaf"))
        .put("sender_id_pub", bundle.optString("sender_id_pub"))
        .toString()
    // Per gateway the order stays deposit THEN finalize (finalize checks the leaf against the
    // held share); different gateways run side by side.
    val deposits = (0 until minOf(shares.length(), gateways.size)).map { i ->
        val share = shares.getJSONObject(i).toString()
        async(Dispatchers.IO) {
            val held = httpPost("${gateways[i]}/deposit", share) in 200..299
            httpPost("${gateways[i]}/finalize/$sealId", window)
            held
        }
    }
    val threshold = bundle.optJSONObject("signed_leaf")
        ?.optJSONObject("leaf")
        ?.optInt("threshold_t", 2)
        ?.coerceAtLeast(1) ?: 2
    val batcherOk = batcher.await()
    val relayOk = relays.awaitAll().any { it }
    val depositedShares = deposits.awaitAll().count { it }
    val ok = relayOk && batcherOk && depositedShares >= threshold
    if (!ok) {
        android.util.Log.w(
            "SealSend",
            "not sent ${sealId.take(12)}: relay=$relayOk batcher=$batcherOk shares=$depositedShares/$threshold (${item.length} bytes)",
        )
    }
    ok
}

/** Hand this message's signed leaf to the batchers so it gets committed under a SEAL_ROOT.
 *  The ordered list is canonical-first. Stop after the first accepted submission so one message
 *  produces one anchor; try the remaining entries only when an earlier batcher is unavailable. */
internal suspend fun submitLeafForBatching(sealId: String, bundle: JSONObject): Boolean {
    val body = JSONObject()
        .put("signed_leaf", bundle.opt("signed_leaf"))
        .put("sender_id_pub", bundle.optString("sender_id_pub"))
        .toString()
    val expectedShard = SealCore.batchShard(sealId)
    for (b in Server.batchersForSeal(sealId)) {
        if (!batcherReady(b, expectedShard)) continue
        val status = withContext(Dispatchers.IO) { runCatching { httpPost("$b/leaf", body) }.getOrDefault(-1) }
        if (status in 200..299) {
            android.util.Log.i("SealSend", "queued ${sealId.take(12)} on shard $expectedShard at $b")
            return true
        }
        batcherReadyAt.remove(b)
    }
    android.util.Log.e("SealSend", "no healthy batcher accepted ${sealId.take(12)} on shard $expectedShard")
    return false
}

/** Batchers that passed the readiness check below: url -> when (SystemClock). */
private val batcherReadyAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
/** A passed check is trusted this long, so a send prepared ahead (a staged photo or video) only
 *  has to hand over its leaf at Send. Kept short: a batcher can go bad. */
private const val BATCHER_READY_FOR_MS = 15_000L

/** Check this seal's batcher now, while the user is still composing (see PreSend.start). */
internal suspend fun warmBatcherFor(sealId: String) {
    val b = Server.batchersForSeal(sealId).firstOrNull() ?: return
    batcherReady(b, SealCore.batchShard(sealId))
}

private suspend fun batcherReady(b: String, expectedShard: Int): Boolean {
    val at = batcherReadyAt[b]
    if (at != null && android.os.SystemClock.elapsedRealtime() - at < BATCHER_READY_FOR_MS) return true
    run {
        // /leaf accepts into a queue before it needs the chain. A batcher whose last successful
        // treasury/RPC check is stale can therefore return 200 and then fail immediately while
        // fetching a recent blockhash. Require fresh service-owned anchoring telemetry before
        // choosing it; this keeps RPC/validator roles separate and makes the next shard host the
        // ordered failover when the first host's chain connection is degraded.
        // /health and /stats are read together: one round trip instead of two.
        val (healthBody, statsBody) = coroutineScope {
            val h = async(Dispatchers.IO) { httpGet("$b/health") }
            val s = async(Dispatchers.IO) { httpGet("$b/stats") }
            h.await() to s.await()
        }
        val health = healthBody?.let { runCatching { JSONObject(it) }.getOrNull() }
        val stats = statsBody?.let { runCatching { JSONObject(it) }.getOrNull() }
        val checkedAt = stats?.optLong("treasury_checked_unix", 0L) ?: 0L
        val checkAge = System.currentTimeMillis() / 1000L - checkedAt
        val reportedShard = stats?.optInt("shard", -1) ?: -1
        // During the rolling upgrade, old batchers do not expose rpc_pool_ready and still depend
        // on the validator on the same machine. New batchers own a dynamic RPC pool and advertise
        // that directly, preserving the architectural separation between service and node roles.
        val anchorPathReady = health?.optBoolean("rpc_pool_ready", false) == true ||
            Server.hasActiveColocatedValidator(b)
        val ready = health?.optBoolean("ok", false) == true &&
            stats != null && stats.optLong("anchor_failures", 0L) == 0L &&
            checkedAt > 0L && checkAge in 0L..150L &&
            (reportedShard == -1 || reportedShard == expectedShard) && anchorPathReady
        if (!ready) {
            android.util.Log.w(
                "SealSend",
                "skipping shard $expectedShard batcher $b: anchoring telemetry is stale or degraded",
            )
            batcherReadyAt.remove(b)
            return false
        }
        batcherReadyAt[b] = android.os.SystemClock.elapsedRealtime()
        return true
    }
}

/** Every {seal_id,bundle} item for my mailbox, merged + deduped by seal_id across the relays.
 *  Only what is new is downloaded (see InboxSync in FastText.kt); typing notes ride along. */
private suspend fun fetchInboxAll(tag: String, myDevicePub: String): List<JSONObject> =
    InboxSync.fetch(tag, myDevicePub)

/** The chain's current finalised slot, read from a WCAHT node's /health.
 *  Sealing uses it to put a chain-time floor in the leaf: the slot the chain must finalise
 *  past before the item may open. 0 means "couldn't reach a node" — the seal still carries
 *  its signed wall-clock window, it just has no chain floor. */
private fun finalizedSlot(): Long {
    for (rpc in Server.rpcUrls) {
        val body = httpGet("$rpc/health") ?: continue
        val v = runCatching { JSONObject(body).optLong("finalized_slot") }.getOrNull() ?: continue
        if (v > 0) return v
    }
    return 0
}

// ───────────────────────────── media send / receive ─────────────────────────
//
// The picked file is copied into the app cache, sealed by Rust into encrypted chunks on
// disk, and only those chunks are uploaded. The readable original never leaves the device.
// Uploading and downloading the chunks lives in FastMedia.kt (Pieces, PreSend, Prefetch):
// each chunk goes to ONE relay and the relays copy it between themselves.

/**
 * What an opened media seal turned out to be.
 *
 * `kind` is the sender's declared ContentKind, not a guess from the mime type — a photo sent
 * deliberately AS a document has an image mime but must still arrive as a file, untouched.
 */
private data class GotMedia(val path: String, val mime: String, val caption: String, val kind: String)

/** The name the picker shows for a content:// item, for a document bubble. */
private fun displayName(ctx: Context, uri: android.net.Uri): String {
    runCatching {
        ctx.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val n = c.getString(0)
                if (!n.isNullOrBlank()) return n
            }
        }
    }
    return uri.lastPathSegment?.substringAfterLast('/') ?: "File"
}

/** Copy a picked content:// item into our cache so Rust can read it by path. */
private fun cacheFromUri(ctx: Context, uri: android.net.Uri, name: String): java.io.File? = try {
    val f = java.io.File(ctx.cacheDir, name)
    ctx.contentResolver.openInputStream(uri)?.use { input -> f.outputStream().use { input.copyTo(it) } }
    if (f.length() > 0) f else null
} catch (_: Exception) { null }

/**
 * A deliberately TINY thumbnail: it is sealed inside the manifest, so it is only ever seen
 * by the recipient — but keeping it small is what makes it a blur rather than a preview
 * (spec §10.3: never a readable thumbnail for a locked item).
 */
private fun buildPreview(ctx: Context, src: java.io.File, isVideo: Boolean): java.io.File? = try {
    val bmp = if (isVideo) {
        android.media.MediaMetadataRetriever().use { it.setDataSource(src.path); it.getFrameAtTime(0) }
    } else {
        val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = 16 }
        android.graphics.BitmapFactory.decodeFile(src.path, opts)
    }
    if (bmp == null) null else {
        val small = android.graphics.Bitmap.createScaledBitmap(bmp, 32, 32, true)
        val out = java.io.File(ctx.cacheDir, "preview-${System.nanoTime()}.jpg")
        out.outputStream().use { small.compress(android.graphics.Bitmap.CompressFormat.JPEG, 60, it) }
        out
    }
} catch (_: Exception) { null }

/** Long edge, in pixels, of a photo as actually sent. WhatsApp uses ~1600, Telegram ~1280. */
private const val SEND_MAX_EDGE = 1600
private const val SEND_JPEG_QUALITY = 80

/**
 * Resize and re-encode a picked photo before it is sealed.
 *
 * A phone camera file is 3–12 MB, and every byte of it gets encrypted, split into 1 MiB chunks,
 * and pushed to the relay — then pulled down again by the recipient. At 1600px/q80 the same
 * picture is a few hundred KB with no visible difference on a phone screen, which is most of the
 * reason a photo takes as long as it does to arrive.
 *
 * Re-encoding also drops every EXIF tag, GPS coordinates included. That is a real win for a
 * sealed messenger, but it means the orientation tag goes too — so rotation is baked into the
 * pixels first, or portrait shots would arrive on their side.
 *
 * Returns null when the original should be sent as-is (video, undecodable, or already smaller).
 */
private fun compressForSend(ctx: Context, src: java.io.File, isVideo: Boolean): java.io.File? {
    if (isVideo) return null // re-encoding video is a different job entirely; sent untouched
    return try {
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(src.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        // Sample down during decode so a 12 MP file never has to be fully materialised.
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= SEND_MAX_EDGE) sample *= 2
        val decoded = android.graphics.BitmapFactory.decodeFile(
            src.path,
            android.graphics.BitmapFactory.Options().apply { inSampleSize = sample },
        ) ?: return null
        val longEdge = maxOf(decoded.width, decoded.height)
        val scaled = if (longEdge > SEND_MAX_EDGE) {
            val f = SEND_MAX_EDGE.toFloat() / longEdge
            android.graphics.Bitmap.createScaledBitmap(
                decoded,
                (decoded.width * f).toInt().coerceAtLeast(1),
                (decoded.height * f).toInt().coerceAtLeast(1),
                true,
            )
        } else decoded
        val out = java.io.File(ctx.cacheDir, "send-${System.nanoTime()}.jpg")
        out.outputStream().use {
            uprightCopy(src, scaled).compress(android.graphics.Bitmap.CompressFormat.JPEG, SEND_JPEG_QUALITY, it)
        }
        // A picture already smaller than what we would produce is left exactly as it is.
        if (out.length() in 1 until src.length()) out else { out.delete(); null }
    } catch (_: Exception) { null }
}

/** Bake the EXIF orientation into the pixels, since re-encoding discards the tag. */
private fun uprightCopy(src: java.io.File, bmp: android.graphics.Bitmap): android.graphics.Bitmap = try {
    val deg = when (
        android.media.ExifInterface(src.path)
            .getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, android.media.ExifInterface.ORIENTATION_NORMAL)
    ) {
        android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
        android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
        android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
        else -> 0f
    }
    if (deg == 0f) bmp else android.graphics.Bitmap.createBitmap(
        bmp, 0, 0, bmp.width, bmp.height,
        android.graphics.Matrix().apply { postRotate(deg) }, true,
    )
} catch (_: Exception) { bmp }

/**
 * Receive one media seal: open the manifest, fetch every chunk not already here, then decrypt
 * and reassemble. Returns (localPath, mime), or null while it is still locked or the chunks
 * have not all arrived — the caller simply retries on the next poll.
 *
 * With Send-before-Send the chunks are usually here already: [Prefetch] pulled them into the
 * same `chunks/<sealId>` folder while the sender was still recording, so opening is local.
 */
private suspend fun receiveMedia(ctx: Context, deviceSeed: String, sealId: String, bundle: String, shares: String, slot: Long): GotMedia? {
    val previewPath = java.io.File(ctx.cacheDir, "pv-$sealId.jpg").path
    val info = runCatching { JSONObject(SealCore.openMediaInfo(deviceSeed, bundle, shares, previewPath, slot)) }.getOrNull() ?: return null
    if (!info.optBoolean("ok")) return null // locked, or not enough shares released yet

    val chunkDir = java.io.File(ctx.cacheDir, "chunks/$sealId").apply { mkdirs() }
    val hashes = info.optJSONArray("chunks") ?: return null
    val all = (0 until hashes.length()).map { hashes.getString(it) }
    val missing = all.filter { !java.io.File(chunkDir, it).exists() } // resume: never fetch one twice
    val t0 = android.os.SystemClock.elapsedRealtime()
    if (missing.isNotEmpty() && !Pieces.fetchAll(chunkDir, missing)) return null
    android.util.Log.i(
        "FastMedia",
        "receive ${sealId.take(12)}: ${all.size - missing.size} of ${all.size} piece(s) were already here; " +
            "fetched ${missing.size} in ${android.os.SystemClock.elapsedRealtime() - t0} ms",
    )

    val mime = info.optString("mime_type", "application/octet-stream")
    val caption = info.optString("caption")
    // A document keeps its own name and extension, which is what lets the viewer app that
    // opens it recognise the thing. Photos and video keep the old fixed extensions.
    val name = if (info.optString("kind") == "file") splitFileCaption(caption).first else ""
    val ext = when {
        name.contains('.') -> name.substringAfterLast('.')
        mime.startsWith("video") -> "mp4"
        mime.contains("png") -> "png"
        else -> "jpg"
    }
    val mediaDir = java.io.File(ctx.filesDir, "media").apply { mkdirs() }
    val out = java.io.File(mediaDir, "$sealId.$ext")
    val done = runCatching {
        JSONObject(SealCore.openMediaFile(deviceSeed, bundle, shares, chunkDir.path, out.path, slot))
    }.getOrNull() ?: return null
    if (!done.optBoolean("ok")) {
        // A stored chunk that is not the one the manifest names (a bad relay or a damaged
        // file) would otherwise be skipped as "already here" on every retry, forever.
        val bad = Regex("chunk (\\d+) does not match").find(done.optString("reason"))?.groupValues?.get(1)?.toIntOrNull()
        if (bad != null && bad in all.indices) java.io.File(chunkDir, all[bad]).delete()
        return null
    }
    chunkDir.deleteRecursively() // plaintext is assembled; the ciphertext copies are dead weight
    return GotMedia(out.path, mime, caption, info.optString("kind"))
}

/** A retry schedule for a seal whose batch proof is not available yet. */
private data class AnchorRetry(val attempts: Int, val retryAtMillis: Long, val firstSeenMillis: Long)

/** Mailbox poll interval while a conversation is on screen. A poll is one small GET per relay;
 *  at 3 s the wait for the next poll alone added up to 3 s to every message. */
private const val CONVERSATION_POLL_MILLIS = 1_500L
/** Mailbox poll interval on the chat list (no conversation open). */
private const val CHAT_LIST_POLL_MILLIS = 2_000L

/** How long a newly seen message is checked on EVERY poll. Its anchor normally lands a few
 *  seconds after it was sent, and any wait added on top shows up directly as delivery delay. */
private const val FRESH_SEAL_MILLIS = 60_000L

private fun nextAnchorRetry(previous: AnchorRetry?, sealId: String, seenLately: Boolean = false): AnchorRetry {
    val now = System.currentTimeMillis()
    val attempts = (previous?.attempts ?: 0) + 1
    val firstSeen = previous?.firstSeenMillis ?: now
    // A fresh message is retried on the next poll. The old schedule backed off by attempt count
    // (3, 3, 6, 12, 24 s), so an anchor that took ~10 s to land showed up after ~30 s. Only an
    // old/orphaned seal backs off, so it cannot consume every poll. "Fresh" = it arrived in the
    // mailbox while the app was running, under a minute ago: a message that was already there
    // when the app started (say, one whose anchor never landed) used to be retried on every
    // poll for the first minute of every chat opened, slowing every check.
    // seenLately: first seen under a minute ago by any run of the app (Unopened), so one that came
    // just before a wake-up started the app counts as fresh too.
    val fresh = (InboxSync.arrivedWithin(sealId, FRESH_SEAL_MILLIS) || seenLately) && now - firstSeen < FRESH_SEAL_MILLIS
    val delay = if (fresh) 0L else {
        minOf(30_000L, 3_000L * (1L shl (attempts - 3).coerceIn(0, 4)))
    }
    return AnchorRetry(attempts, now + delay, firstSeen)
}

/** Read the reveal time from the leaf that the verified batch proof commits to. */
private fun signedRevealAt(bundle: JSONObject): Long =
    bundle.optJSONObject("signed_leaf")
        ?.optJSONObject("leaf")
        ?.optLong("reveal_at_unix", 0L) ?: 0L

/**
 * The chain slot at which THIS seal was anchored, verified by us.
 *
 * Fetches the message's Merkle proof from a batcher and the named transaction from a WCAHT
 * node, then hands all of it to Rust. Rust verifies leaf -> proof -> batch root -> transaction,
 * including the exact signature and the node's current finalized slot. A batch transaction
 * commits the root, not the individual leaf hash. 0 = no verifiable anchor yet; -1 = a
 * contradictory proof/transaction that must never be opened.
 */
private suspend fun verifiedAnchorSlot(sealId: String, bundle: String, carried: String? = null): Long {
    // The sender's app fetched the batch proof while the user was still reading over the message
    // and sent it along (see CarriedProofs). It proves nothing by itself: it is checked against
    // the chain exactly like a proof from a batcher. It only saves asking a batcher that may sit
    // on the other side of the world. A carried proof that does not check out is ignored.
    if (carried != null) {
        val slot = checkProof(bundle, carried)
        if (slot > 0) return slot
    }
    val proofUrls = Server.batchersForSeal(sealId).map { "$it/proof/$sealId" }
    val proofs = answersAsTheyArrive(proofUrls)
    repeat(proofUrls.size) {
        val proofJson = proofs.receive() ?: return@repeat
        val slot = checkProof(bundle, proofJson)
        if (slot != 0L) return slot
    }
    return 0L
}

/** Check one batch proof against the chain: the anchor slot, 0 = not verifiable (yet), or -1 =
 *  a contradictory proof/transaction that must never be opened. */
private suspend fun checkProof(bundle: String, proofJson: String): Long {
    val permanentReasons = setOf(
        "proof is for a different leaf",
        "proof/leaf seal_id mismatch",
        "proof does not reconstruct the root",
        "anchor transaction does not match proof signature",
        "anchor commits a different batch root",
        "proof slot does not match anchor transaction",
    )
    // (A proof may live on whichever shard host accepted the failover submission: the caller
    // asks those independent stores together and checks each answer AS IT ARRIVES.)
    run {
        val sig = runCatching { JSONObject(proofJson).optString("anchor_signature") }.getOrNull().orEmpty()
        if (sig.isBlank()) return 0L
        for (rpc in Server.rpcUrls) {
            val (txJson, healthJson) = coroutineScope {
                val txRequest = async(Dispatchers.IO) { httpGet("$rpc/transaction/$sig") }
                val healthRequest = async(Dispatchers.IO) { httpGet("$rpc/health") }
                txRequest.await() to healthRequest.await()
            }
            if (txJson == null || healthJson == null) continue
            val finalized = runCatching { JSONObject(healthJson).optLong("finalized_slot") }.getOrDefault(0L)
            val v = runCatching {
                JSONObject(SealCore.verifyBatchedAnchor(bundle, proofJson, txJson, finalized))
            }.getOrNull() ?: continue
            if (v.optBoolean("ok")) return v.optLong("anchor_slot")
            if (v.optString("reason") in permanentReasons) return -1L
        }
    }
    return 0L
}

/**
 * GET every URL at once and hand back the bodies in the order they ARRIVE (null = failed).
 *
 * The requests run outside the caller's scope on purpose: a blocking HTTP call cannot be
 * cancelled, so a structured scope would make the caller wait for the slowest server even after
 * it already has what it needs. The channel holds every answer, so no request ever blocks.
 */
private fun answersAsTheyArrive(urls: List<String>): kotlinx.coroutines.channels.Channel<String?> {
    val out = kotlinx.coroutines.channels.Channel<String?>(urls.size.coerceAtLeast(1))
    val scope = kotlinx.coroutines.CoroutineScope(Dispatchers.IO)
    for (url in urls) scope.launch { out.send(httpGet(url)) }
    return out
}

/** Collect the shares that gateways are currently willing to release, returning as soon as
 *  [threshold] are in hand: a slow or far gateway no longer holds up a message that the
 *  nearer ones can already open. */
private suspend fun collectReleasedShares(sealId: String, threshold: Int): JSONArray {
    val all = JSONArray()
    val gateways = Server.gateways
    val answers = answersAsTheyArrive(gateways.map { "$it/release/$sealId" })
    repeat(gateways.size) {
        val body = answers.receive() ?: return@repeat
        val arr = runCatching { JSONArray(body) }.getOrNull() ?: return@repeat
        for (i in 0 until arr.length()) all.put(arr.getJSONObject(i))
        if (all.length() >= threshold) return all
    }
    return all
}

/**
 * Collect threshold key shares after the batch anchor has been independently verified.
 *
 * The sender asks gateways to finalize immediately after deposit, which can legitimately return
 * 425 while chain finality or an RPC is catching up. That used to be a one-shot call: the proof
 * could later become valid while the shares stayed locked forever. If a release is still short of
 * threshold, repeat the same signed finalize request and fetch once more. Gateways still perform
 * their own signature, chain-floor, timelock, and destruction checks before releasing anything.
 */
private suspend fun collectShares(sealId: String, bundle: JSONObject): String = coroutineScope {
    val threshold = bundle.optJSONObject("signed_leaf")
        ?.optJSONObject("leaf")
        ?.optInt("threshold_t", 2)
        ?.coerceAtLeast(1) ?: 2
    var all = collectReleasedShares(sealId, threshold)
    if (all.length() >= threshold) return@coroutineScope all.toString()

    val window = JSONObject()
        .put("signed_leaf", bundle.opt("signed_leaf"))
        .put("sender_id_pub", bundle.optString("sender_id_pub"))
        .toString()
    Server.gateways.map { gw ->
        async(Dispatchers.IO) { httpPost("$gw/finalize/$sealId", window) }
    }.awaitAll()
    all = collectReleasedShares(sealId, threshold)
    all.toString()
}

// ─────────────────────── reading my mailbox (the chat list, and wake-ups) ───────────────────────

/**
 * Reading my mailbox when no chat is on screen: fetch → open → keep the sender as a contact I
 * can reply to (from the card in the bundle) → store → notify. The chat list runs it every 2 s;
 * a wake-up (Push.kt) runs it while the app is closed. One reader per app, so the two never
 * handle the same item at once.
 */
/**
 * When this phone first saw each message it can't open yet (its chain record hasn't landed),
 * kept across restarts. A wake-up (Push.kt) starts a new process, in which everything in the
 * mailbox looks "already there": the message that just came and an old one whose record never
 * landed alike. First seen under a minute ago: on its way. Older: don't wait for it.
 */
private object Unopened {
    private const val KEEP = 300
    private const val KEY = "unopened_since"
    @Volatile private var since: java.util.concurrent.ConcurrentHashMap<String, Long>? = null

    private fun load(ctx: Context): java.util.concurrent.ConcurrentHashMap<String, Long> =
        since ?: java.util.concurrent.ConcurrentHashMap<String, Long>().also { m ->
            runCatching {
                val o = JSONObject(ctx.getSharedPreferences("denvion", Context.MODE_PRIVATE).getString(KEY, null) ?: "{}")
                for (k in o.keys()) m[k] = o.optLong(k)
            }
            since = m
        }

    private fun save(ctx: Context, m: Map<String, Long>) {
        ctx.getSharedPreferences("denvion", Context.MODE_PRIVATE).edit()
            .putString(KEY, JSONObject(m.toMap()).toString()).apply()
    }

    /** When it was first seen (ms): now, if this is the first time. */
    fun firstSeen(ctx: Context, sealId: String): Long {
        val m = load(ctx)
        m[sealId]?.let { return it }
        val now = System.currentTimeMillis()
        m[sealId] = now
        while (m.size > KEEP) m.entries.minByOrNull { it.value }?.let { m.remove(it.key) } ?: break
        save(ctx, m)
        return now
    }

    /** Opened, or turned away: nothing to wait for any more. */
    fun done(ctx: Context, sealId: String) {
        val m = load(ctx)
        if (m.remove(sealId) != null) save(ctx, m)
    }

    fun onItsWay(sealId: String, now: Long): Boolean =
        since?.get(sealId)?.let { now - it < FRESH_SEAL_MILLIS } ?: false
}

internal object Mailbox {
    private val lock = Mutex()
    private var tag = ""
    /** Also read by a video's download in the background (Prefetch): a thread-safe set. */
    private val seen: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val anchors = HashMap<String, Long>()
    /** Read outside the lock too (waiting), so thread-safe. */
    private val retries = java.util.concurrent.ConcurrentHashMap<String, AnchorRetry>()
    /** Bumped when the store changed (a message, a receipt, a pin...): the chat list reads it again. */
    val changed = MutableStateFlow(0)
    /** Bumped when someone who messaged me became a contact. */
    val contactsChanged = MutableStateFlow(0)

    /** A message here that came under a minute ago and whose chain record hasn't landed yet:
     *  worth reading again soon. Not one whose record never landed (it would hold a wake-up
     *  open for its whole time, every time). */
    val waiting: Boolean get() {
        val now = System.currentTimeMillis()
        return retries.keys.any { Unopened.onItsWay(it, now) }
    }

    /**
     * One read. `fresh`: first read of a run, so what a chat on screen opened meanwhile counts as
     * seen. Returns how many messages came (each one notified, unless it was taken back).
     */
    suspend fun readOnce(context: Context, fresh: Boolean = false): Int = lock.withLock {
        val ctx = context.applicationContext
        val store = Store(ctx)
        val identity = store.identity() ?: return@withLock 0
        val devicePub = identity.optString("device_pub")
        val deviceSeed = identity.optString("device_seed")
        val myIdentityPub = identity.optString("identity_pub")
        val myTag = runCatching { JSONObject(SealCore.mailboxTag(devicePub)).optString("mailbox_tag") }.getOrDefault("")
        if (myTag.isBlank()) return@withLock 0
        if (myTag != tag) {
            tag = myTag
            seen.clear(); anchors.clear(); retries.clear()
        }
        if (fresh || seen.isEmpty()) store.inbox(myTag).let { s -> for (i in 0 until s.length()) seen.add(s.getJSONObject(i).optString("id")) }
        val groupStore = GroupStore(ctx)
        var storeChanged = false
        var newContacts = false
        var came = 0
        val items = withContext(Dispatchers.IO) { fetchInboxAll(myTag, devicePub) }
        for (item in items) {
            val sealId = item.optString("seal_id")
            // A read receipt, not a message: no bundle, nothing to open. Mark OUR sent
            // message read and move on. Handled before the bundle check below, which would
            // otherwise skip it silently.
            item.optJSONObject("receipt")?.let { rc ->
                if (sealId in seen) return@let
                seen.add(sealId)
                val readSeal = rc.optString("read_seal")
                val by = rc.optString("by")
                if (readSeal.isNotBlank() && by.isNotBlank() && store.markThreadRead(by, readSeal)) {
                    storeChanged = true // refresh so the list reflects it
                }
            }
            if (item.has("receipt")) continue
            // "A video is on its way": start pulling its locked pieces down now.
            if (item.has("prefetch")) {
                Prefetch.consider(
                    ctx, item, devicePub,
                    loadContacts(store).map { it.identityPub }.toSet(),
                ) { it in seen }
                continue
            }
            // A meeting invite, or its end: Meet.kt
            if (item.has("meet")) {
                MeetInvites.consider(item)
                continue
            }
            // A friend went live (or changed the key, or ended): Live.kt
            if (item.has("live")) {
                LiveInvites.consider(item)
                continue
            }
            val bundle = item.optJSONObject("bundle") ?: continue
            if (sealId.isBlank() || sealId in seen) continue
            val retry = retries[sealId]
            if (retry != null && System.currentTimeMillis() < retry.retryAtMillis) continue
            val anchorSlot = anchors[sealId]
                ?: withContext(Dispatchers.IO) { verifiedAnchorSlot(sealId, bundle.toString(), item.optJSONObject("anchor_proof")?.toString()) }
            if (anchorSlot < 0) {
                seen.add(sealId)
                retries.remove(sealId)
                Unopened.done(ctx, sealId)
                android.util.Log.w("SealPoll", "rejecting ${sealId.take(12)}: invalid chain anchor")
                continue
            }
            if (anchorSlot == 0L) {
                val lately = System.currentTimeMillis() - Unopened.firstSeen(ctx, sealId) < FRESH_SEAL_MILLIS
                retries[sealId] = nextAnchorRetry(retry, sealId, lately)
                continue // proof/transaction still pending; retry with bounded backoff
            }
            anchors[sealId] = anchorSlot
            retries.remove(sealId)
            Unopened.done(ctx, sealId)
            // The signed leaf already tells us this item is deliberately time-locked. Do
            // not hammer gateways for keys they must refuse until the window opens.
            if (signedRevealAt(bundle) > System.currentTimeMillis() / 1000L) continue
            val shares = withContext(Dispatchers.IO) { collectShares(sealId, bundle) }

            val sender = bundle.optString("sender_id_pub")
            var senderName = "New message"
            val senderCard = bundle.optString("sender_card")
            var senderParsed: JSONObject? = null
            if (senderCard.isNotBlank()) {
                val parsed = runCatching { JSONObject(SealCore.parseCard(senderCard)) }.getOrNull()
                if (parsed != null && parsed.optBoolean("ok")) {
                    senderName = parsed.optString("name").ifBlank { senderName }
                    senderParsed = parsed
                }
            }
            // Someone who messages me becomes a contact I can reply to; everyone in a group
            // I'm in does not.
            fun keepSender(r: Routed) {
                if (r.group != null) return
                senderParsed?.let { if (store.addContactFromCard(it)) newContacts = true }
            }
            fun notify(r: Routed, shown: String) {
                came++
                // A self-destructing message isn't put on the lock screen: it's for the chat.
                val text = when (r.burnAfter) {
                    0L -> shown
                    BURN_VIEW_ONCE -> "👁 View-once message"
                    else -> "💥 Disappearing message"
                }
                // titled with the name I saved them under (as WhatsApp does), else the name they gave themselves
                if (r.group == null) notifyMessage(ctx, knownName(store, sender, senderName), text, sealId)
                else notifyMessage(ctx, groupNotifyTitle(r), if (r.sys) text else "${r.fromName}: $text", sealId)
            }

            // Media must use the manifest/chunk path. The text opener deliberately refuses
            // it, so handling it here is what lets photos arrive while the chat is closed.
            if (bundle.optJSONObject("signed_leaf")?.optJSONObject("leaf")?.optString("content_type") == "Media") {
                val got = withContext(Dispatchers.IO) {
                    receiveMedia(ctx, deviceSeed, sealId, bundle.toString(), shares, 0L)
                }
                if (got != null) {
                    seen.add(sealId)
                    val r = routeIncoming(groupStore, store, myIdentityPub, sender, senderName, got.caption)
                    if (r == null) {
                        runCatching { java.io.File(got.path).delete() }
                        continue
                    }
                    keepSender(r)
                    val asFile = got.kind == "file" || isFileMime(got.mime)
                    val label = if (asFile) splitFileCaption(r.text).first
                    else r.text.ifBlank { if (got.mime.startsWith("video")) "Video" else "Photo" }
                    if (store.addInbox(myTag, sealId, keptText(label, r.burnAfter, bundle.optLong("destroy_at")), r.key)) {
                        store.addThreadMsg(
                            r.key, sealId, label, true,
                            media = got.path, mime = got.mime,
                            destroyAt = bundle.optLong("destroy_at"), asFile = asFile,
                            from = r.from, fromName = r.fromName, burnAfter = r.burnAfter,
                            section = r.section, postKey = r.postKey,
                        )
                        // not if a delete for everyone was waiting for it (Edits.kt)
                        if (store.threadMsg(r.key, sealId)?.optBoolean("deleted") != true) notify(r, label)
                    }
                    storeChanged = true
                }
                continue
            }

            val opened = runCatching {
                withContext(Dispatchers.IO) { JSONObject(SealCore.openReceived(deviceSeed, bundle.toString(), shares)) }
            }.getOrNull()
            if (opened != null && opened.optBoolean("ok")) {
                seen.add(sealId)
                android.util.Log.i("SealPoll", "chat list opened ${sealId.take(12)}")
                val r = routeIncoming(groupStore, store, myIdentityPub, sender, senderName, opened.optString("plaintext"))
                    ?: continue
                keepSender(r)
                // a pin or unpin (Pins.kt): onto the chat's pins, not a message
                val pinOp = PinMark.parse(r.text)
                if (pinOp != null) {
                    if (store.addInbox(myTag, sealId, "", r.key)) {
                        applyPinOp(store, r.key, pinOp, sender, myIdentityPub, r.fromName.ifBlank { knownName(store, sender, senderName.ifBlank { "Someone" }) }, "pin-$sealId")
                    }
                    storeChanged = true
                    continue
                }
                // a reaction (Respond.kt): onto the chat's reactions, not a message
                val reactOp = ReactMark.parse(r.text)
                if (reactOp != null) {
                    if (store.addInbox(myTag, sealId, "", r.key)) applyReactOp(store, r.key, reactOp, sender, myIdentityPub)
                    storeChanged = true
                    continue
                }
                // an edit or a delete for everyone (Edits.kt): onto the message it names, not a message
                val changeOp = ChangeMark.parse(r.text)
                if (changeOp != null) {
                    if (store.addInbox(myTag, sealId, "", r.key)) applyChangeOp(store, r.key, changeOp, sender, myIdentityPub)
                    storeChanged = true
                    continue
                }
                val text = r.text
                if (store.addInbox(myTag, sealId, keptText(text, r.burnAfter, bundle.optLong("destroy_at")), r.key)) {
                    // Carry the destroy deadline, or a self-destructing text received while
                    // the chat is closed is persisted with destroyAt = 0 and never burns.
                    store.addThreadMsg(
                        r.key, sealId, text, true, destroyAt = bundle.optLong("destroy_at"),
                        from = r.from, fromName = r.fromName, sys = r.sys, burnAfter = r.burnAfter,
                        section = r.section, postKey = r.postKey, opensAt = r.opensAt, forSection = r.forSection,
                    )
                    // as it is now: deleted (nothing to say) or edited, if a change was waiting for it (Edits.kt)
                    val stored = store.threadMsg(r.key, sealId)
                    if (stored?.optBoolean("deleted") != true) notify(r, ReplyMark.body(stored?.optString("text") ?: text))
                }
                storeChanged = true
            }
        }
        if (storeChanged) changed.update { it + 1 }
        if (newContacts) {
            syncLiveMe(ctx)
            contactsChanged.update { it + 1 }
        }
        came
    }
}

/** The live, meeting and call code's view of me, my contacts and my groups (Live.kt LiveMe), from the store. */
internal fun syncLiveMe(context: Context) {
    val ctx = context.applicationContext
    val store = Store(ctx)
    val identity = store.identity() ?: return
    LiveMe.identitySeed = identity.optString("identity_seed")
    LiveMe.identityPub = identity.optString("identity_pub")
    LiveMe.deviceSeed = identity.optString("device_seed")
    LiveMe.devicePub = identity.optString("device_pub")
    LiveMe.name = identity.optString("name")
    LiveMe.tag = runCatching { JSONObject(SealCore.mailboxTag(LiveMe.devicePub)).optString("mailbox_tag") }.getOrDefault("")
    LiveMe.friends = loadContacts(store).filter { it.devicePub.isNotBlank() && it.identityPub.isNotBlank() }
        .distinctBy { it.identityPub }
        .map { LiveFriend(it.name, it.identityPub, it.devicePub) }
    LiveMe.groups = runCatching { GroupStore(ctx).all() }.getOrDefault(LiveMe.groups)
}

/** What the app sets up when it starts, with a screen or without one (a wake-up starts it: Push.kt). */
internal object AppBoot {
    @Volatile private var done = false

    fun ensure(context: Context) = synchronized(this) {
        if (done) return@synchronized
        val ctx = context.applicationContext
        Server.configure(ctx, Store(ctx).serverHost()) // apply settings + start validator discovery
        LiveBans.load(ctx)
        ensureNotifChannel(ctx)
        Calls.init(ctx)
        syncLiveMe(ctx)
        Presence.init(ctx)
        done = true
    }
}

// ─────────────────────────────── activity ───────────────────────────────────
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // settings, validator discovery, notification channels, calls, LiveMe: shared with a wake-up (Push.kt)
        AppBoot.ensure(this)
        // A call rings over the lock screen; once nothing rings and no call is on, the app goes back behind it.
        if (intent?.action == Calls.ACTION_CALL) overLockScreen(true)
        lifecycleScope.launch {
            combine(Calls.ringing, MeetHost.current) { r, m -> r != null || m != null }.collect { on -> if (!on) overLockScreen(false) }
        }
        // Only when not allowed yet. Asked on every start, Android flashes its permission screen and the
        // request stays open a moment: opened by Answer on a call, the call's own microphone request then
        // got "only one set of permissions at a time" and the call started muted, never asking (2026-12-18).
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            runCatching { requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1001) }
        }
        val proto = runCatching {
            JSONObject(SealCore.version()).let { "DSCP-${it.getInt("version")} · chain ${it.getLong("chain_id")}" }
        }.getOrDefault("DSCP-2")
        setContent { MaterialTheme(colorScheme = lightColorScheme(primary = Blue)) { App(proto) } }
        // opened from an incoming call's notification (Answer, or the notification itself): Calls.kt
        Calls.fromIntent(this, intent)
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.action == Calls.ACTION_CALL) overLockScreen(true)
        Calls.fromIntent(this, intent)
    }

    /** Shown over the lock screen (and the screen turned on), for a call only. */
    private fun overLockScreen(on: Boolean) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(on)
            setTurnScreenOn(on)
        } else {
            @Suppress("DEPRECATION")
            val flags = android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or android.view.WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            if (on) window.addFlags(flags) else window.clearFlags(flags)
        }
    }

    // While the app is on screen a ringing call shows full screen; when it isn't, a notification rings.
    // Counted, not last-one-wins: a notification or a launcher tap can start a second copy of this
    // screen, and the old copy's onStop then arrives AFTER the new one's onStart (seen 2026-12-19:
    // the app on screen counted as away, and a ringing call would have gone to a notification).
    override fun onStart() {
        super.onStart()
        onScreenCount++
        Calls.onAppVisible(true)
        Presence.onScreen(true)
    }

    override fun onStop() {
        onScreenCount = (onScreenCount - 1).coerceAtLeast(0)
        val still = onScreenCount > 0
        Calls.onAppVisible(still)
        Presence.onScreen(still)
        super.onStop()
    }

    private companion object {
        /** Copies of this screen started and not stopped (main thread only). */
        var onScreenCount = 0
    }

    // Any touch: I'm here, not away (Presence.kt).
    override fun onUserInteraction() {
        super.onUserInteraction()
        Presence.touched()
    }
}

// ── local notifications for inbound messages ──
private const val NOTIF_CHANNEL = "denvion_messages"
/** Messages while my status is Do not disturb (Presence.kt): shown, without a sound. */
private const val NOTIF_CHANNEL_QUIET = "denvion_messages_quiet"
private var notifSeq = 2000

private fun ensureNotifChannel(ctx: Context) {
    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
        val ch = android.app.NotificationChannel(NOTIF_CHANNEL, "Messages", android.app.NotificationManager.IMPORTANCE_HIGH)
        ch.description = "New sealed messages"
        val quiet = android.app.NotificationChannel(NOTIF_CHANNEL_QUIET, "Messages while Do not disturb", android.app.NotificationManager.IMPORTANCE_LOW)
        quiet.description = "New messages while your status is Do not disturb: no sound"
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        nm.createNotificationChannel(ch)
        nm.createNotificationChannel(quiet)
    }
}

/** A message's notification is posted under its seal id (the tag) and this id, so a delete can take it away (Edits.kt). */
private const val NOTIF_MSG_ID = 1

private fun notifyMessage(ctx: Context, title: String, text: String, sealId: String = "") {
    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU &&
        androidx.core.content.ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.POST_NOTIFICATIONS) !=
        android.content.pm.PackageManager.PERMISSION_GRANTED
    ) return
    val quiet = Presence.quiet()
    val n = androidx.core.app.NotificationCompat.Builder(ctx, if (quiet) NOTIF_CHANNEL_QUIET else NOTIF_CHANNEL)
        .setSmallIcon(android.R.drawable.ic_dialog_email)
        .setContentTitle(title)
        .setContentText(text)
        .setAutoCancel(true)
        .setSilent(quiet)
        .setPriority(if (quiet) androidx.core.app.NotificationCompat.PRIORITY_LOW else androidx.core.app.NotificationCompat.PRIORITY_HIGH)
        .build()
    runCatching {
        val nm = androidx.core.app.NotificationManagerCompat.from(ctx)
        if (sealId.isNotBlank()) nm.notify(sealId, NOTIF_MSG_ID, n) else nm.notify(notifSeq++, n)
    }
}

@Composable
internal fun SystemBars(color: Color, darkIcons: Boolean) {
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as Activity).window
            window.statusBarColor = color.toArgb()
            WindowCompat.getInsetsController(window, view).isAppearanceLightStatusBars = darkIcons
        }
    }
}

@Composable
private fun App(proto: String) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { Store(ctx) }
    var identity by remember { mutableStateOf(loadOrCreateIdentity(store)) }
    var contacts by remember { mutableStateOf(loadContacts(store)) }
    val groupStore = remember { GroupStore(ctx) }
    /** Bumped whenever a message or a group changes, so the chat list reads the store again. */
    var listTick by remember { mutableStateOf(0) }
    /** My own lists on the chat list's top row (CustomList). */
    var customLists by remember { mutableStateOf(store.customLists()) }
    /** The group pinned to the tab bar (PinnedTab), or "". One at a time: pinning another replaces it. */
    var pinnedGroup by remember { mutableStateOf(store.pinnedGroup()) }
    fun pinGroup(id: String, on: Boolean) {
        val next = if (on) id else if (pinnedGroup == id) "" else pinnedGroup
        pinnedGroup = next
        store.setPinnedGroup(next)
    }
    val myIdentityPub = identity.optString("identity_pub")
    // My own inbox tag — every seal addressed to me lands here; also purged when I delete a chat.
    val myTag = remember {
        val dp = identity.optString("device_pub")
        if (dp.isBlank()) "" else runCatching { JSONObject(SealCore.mailboxTag(dp)).optString("mailbox_tag") }.getOrDefault("")
    }
    var openChat by remember { mutableStateOf<Chat?>(null) }
    // tell the relays where to wake this phone while the app is closed (Push.kt)
    LaunchedEffect(myTag) { if (myTag.isNotBlank()) PushReg.refresh(ctx) }

    // ── Squad live (Live.kt) ──
    LaunchedEffect(identity, myTag) {
        LiveMe.identitySeed = identity.optString("identity_seed")
        LiveMe.identityPub = identity.optString("identity_pub")
        LiveMe.deviceSeed = identity.optString("device_seed")
        LiveMe.devicePub = identity.optString("device_pub")
        LiveMe.name = identity.optString("name")
        LiveMe.tag = myTag
    }
    LaunchedEffect(contacts) {
        // Once per person: the live screens key everything by identity.
        LiveMe.friends = contacts.filter { it.devicePub.isNotBlank() && it.identityPub.isNotBlank() }
            .distinctBy { it.identityPub }
            .map { LiveFriend(it.name, it.identityPub, it.devicePub) }
    }
    /** Picking the squad for a new live (identity pubs ticked to start with), or null. */
    var liveSetup by remember { mutableStateOf<Set<String>?>(null) }
    /** The live / meeting being set up came from this group (its members are the ones offered). */
    var liveGroup by remember { mutableStateOf<LiveGroup?>(null) }
    var watchingLive by remember { mutableStateOf<LiveInvite?>(null) }
    /** The "Live now" list of public lives is open. */
    var showLiveNow by remember { mutableStateOf(false) }
    /** Settings → Backup (Backup.kt): make one, or restore one on a new phone. */
    var showBackup by remember { mutableStateOf(false) }
    var backupRestoreFirst by remember { mutableStateOf(false) }
    var showNewChat by remember { mutableStateOf(false) }
    /** Picking people: "new" for a new group, else the id of the group they join. */
    var pickingFor by remember { mutableStateOf<String?>(null) }
    /** People picked for a new group, while it is being named. */
    var naming by remember { mutableStateOf<List<Contact>?>(null) }
    var groupInfo by remember { mutableStateOf<String?>(null) }
    /**
     * The open chat is what's on screen, and it polls the mailbox itself. Anything drawn in its
     * place (group info, picking members, a live's setup) leaves the poll below running, or a
     * group info page showed members who had already left.
     */
    val chatOnScreen = openChat != null && liveSetup == null && !showLiveNow &&
        naming == null && pickingFor == null && groupInfo == null
    val hosting by LiveHost.current.collectAsState()
    /** The meeting I'm in (Meet.kt), full screen or a pill over the app; the setup screen's Meeting side. */
    val meeting by MeetHost.current.collectAsState()
    var meetFull by remember { mutableStateOf(true) }
    var meetSetup by remember { mutableStateOf(false) }
    LaunchedEffect(meeting) {
        if (meeting != null) {
            meetFull = true
            // a call answered from its notification: the live I was watching stops (one at a time)
            if (meeting?.isCall == true) watchingLive = null
        }
    }
    val meetInvites by MeetInvites.active.collectAsState()
    /** A call ringing on this phone (Calls.kt), and the call history for the Calls tab. */
    val callRinging by Calls.ringing.collectAsState()
    val callLog by CallLog.entries.collectAsState()
    // a new invite shows as a card for two minutes: look again now and then
    var ringTick by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(10_000)
            ringTick++
        }
    }
    // Public lives (anyone's, listed on the relays): checked every few seconds while the app is open.
    LaunchedEffect(Unit) {
        while (true) {
            withContext(Dispatchers.IO) { runCatching { LiveInvites.pollPublic() } }
            delay(6000)
        }
    }
    /** The live (mine or one I watch) fills the screen, or floats small over the app. */
    var liveFull by remember { mutableStateOf(true) }
    // My live ended (my End, or outside the app: screen sharing stopped). The fingerprint goes out
    // as an ordinary sealed message: the chain records it.
    val finishedLive by LiveHost.finished.collectAsState()
    LaunchedEffect(finishedLive) {
        val summary = finishedLive ?: return@LaunchedEffect
        // Taken once: with the app open twice (launched from two places) each copy would send it.
        if (!LiveHost.finished.compareAndSet(summary, null)) return@LaunchedEffect
        liveFull = true
        summary.reason?.let { android.widget.Toast.makeText(ctx, "Your live ended: $it", android.widget.Toast.LENGTH_LONG).show() }
        scope.launch(Dispatchers.IO) { sendLiveSummary(store, identity, summary) }
    }
    // One live at a time on this phone: while I stream, Watch does nothing; Go live opens mine.
    val startWatching: (LiveInvite) -> Unit = { inv ->
        if (LiveHost.current.value == null && MeetHost.current.value == null) {
            watchingLive = inv
            liveFull = true
        }
    }
    val goLive: (Set<String>) -> Unit = { picked ->
        when {
            MeetHost.current.value != null -> meetFull = true
            LiveHost.current.value != null -> liveFull = true
            else -> { liveGroup = null; liveSetup = picked }
        }
    }
    /** Ring a contact (Calls.kt): a voice call, or a video call. */
    val startCall: (String, Boolean) -> Unit = { who, video ->
        val friend = LiveMe.friends.firstOrNull { it.identityPub == who }
        fun say(t: String) = android.widget.Toast.makeText(ctx, t, android.widget.Toast.LENGTH_SHORT).show()
        when {
            friend == null -> say("Save them as a contact to call them")
            MeetHost.current.value != null -> { meetFull = true; say("You're already in a call or meeting") }
            LiveHost.current.value != null -> { liveFull = true; say("End your live first") }
            else -> {
                watchingLive = null
                if (Calls.start(ctx, friend, video) == null) say("The call couldn't start")
            }
        }
    }

    // ── Always-on inbox poll (whenever no chat is on screen) ──
    // Receive messages even when the specific chat isn't open (Mailbox, below): the same reader a
    // wake-up uses while the app is closed (Push.kt).
    LaunchedEffect(chatOnScreen, myTag) {
        if (chatOnScreen || myTag.isBlank()) return@LaunchedEffect
        var fresh = true
        while (true) { // stopped by the key changing: a chat came on screen
            Mailbox.readOnce(ctx, fresh)
            fresh = false
            delay(CHAT_LIST_POLL_MILLIS)
        }
    }
    LaunchedEffect(Unit) { Mailbox.changed.drop(1).collect { listTick++ } }
    LaunchedEffect(Unit) { Mailbox.contactsChanged.drop(1).collect { contacts = loadContacts(store) } }
    var tab by remember { mutableStateOf(TAB_CHATS) }
    var showNew by remember { mutableStateOf(false) }
    var scanned by remember { mutableStateOf<JSONObject?>(null) }
    /** Edit contact: the saved person (a copy of their entry) shown on the contact screen to change. */
    var editingContact by remember { mutableStateOf<JSONObject?>(null) }

    val scanLauncher = rememberLauncherForActivityResult(ScanContract()) { result ->
        result.contents?.let { code ->
            val res = JSONObject(SealCore.parseCard(code))
            if (res.optBoolean("ok")) scanned = res
            else android.widget.Toast.makeText(ctx, res.optString("error", "invalid code"), android.widget.Toast.LENGTH_SHORT).show()
        }
    }
    fun launchScan() {
        scanLauncher.launch(
            ScanOptions().apply {
                setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                setPrompt("Scan a SoonLoop contact code")
                setBeepEnabled(false)
                setOrientationLocked(false)
            }
        )
    }

    /** Contacts tab: the person and the conversation go. */
    /** Open a saved person on the contact screen (press and hold them, or tap their name in the chat). */
    fun editContact(identityPub: String, name: String) {
        val a = store.contacts()
        val o = (0 until a.length()).map { a.getJSONObject(it) }
            .firstOrNull { if (identityPub.isNotBlank()) it.optString("identity_pub") == identityPub else it.optString("name") == name }
            ?: return
        editingContact = JSONObject(o.toString())
        scanned = if (o.optString("device_pub").isNotBlank() && o.optString("identity_pub").isNotBlank()) {
            JSONObject().put("name", o.optString("name")).put("address", o.optString("address"))
                .put("device_pub", o.optString("device_pub")).put("identity_pub", o.optString("identity_pub"))
        } else null
    }

    fun deleteContact(c: Chat) {
        if (c.isContact) {
            store.removeContact(c.identityPub, c.name)
            store.clearInboxFrom(myTag, c.identityPub)
            store.clearThread(c.identityPub)
            contacts = loadContacts(store)
        }
        listTick++
    }

    // ── Groups (Groups.kt) ──
    /** The device key to seal to: my own saved contact's (checked from their card) if I have one. */
    fun groupKeyFor(m: GroupMember): String =
        contacts.firstOrNull { it.identityPub == m.identityPub && it.devicePub.isNotBlank() }?.devicePub ?: m.devicePub
    fun memberName(m: GroupMember) = knownName(store, m.identityPub, m.name)
    fun groupNote(g: Group, line: String) {
        store.addThreadMsg(g.key, "sys-${System.nanoTime()}", line, false, sys = true)
    }
    /** Tell everyone in [g] (and [extra]) about a change. A change carries the group's picture along. */
    fun groupShout(g: Group, event: String, body: String, extra: List<GroupMember> = emptyList()) {
        val seed = identity.optString("identity_seed")
        val card = identity.optString("card")
        scope.launch {
            val ids = withContext(Dispatchers.IO) {
                val change = event == "new" || event == "upd"
                val photo = if (change) groupStore.photoBytes(g) else null
                // the circles' pictures too (Circles.kt), so a member added later has them
                val circlePhotos = if (change) runCatching { groupStore.circlePhotoBytes(g) }.getOrDefault(emptyMap()) else emptyMap()
                groupSendText(
                    g, myIdentityPub, seed, card, event, body, keyFor = ::groupKeyFor, extra = extra, photo = photo,
                    circlePhotos = circlePhotos,
                )
            }
            val wanted = (groupRecipients(g, myIdentityPub) + extra).isNotEmpty()
            if (wanted && ids.isEmpty()) {
                android.widget.Toast.makeText(ctx, "Couldn't reach the server: the group wasn't told", android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }
    fun createGroup(name: String, picked: List<Contact>, photo: ByteArray? = null) {
        val me = GroupMember(identity.optString("name").ifBlank { "Me" }, myIdentityPub, identity.optString("device_pub"))
        val members = listOf(me) + picked.filter { it.identityPub != myIdentityPub }
            .distinctBy { it.identityPub }.map { GroupMember(it.name, it.identityPub, it.devicePub) }
        val g = Group(
            newGroupId(), cleanGroupText(name, 60).ifBlank { "Group" }, myIdentityPub, nextGroupVersion(0), members,
            photo = photo?.let(::groupPhotoHash).orEmpty(),
        )
        if (photo != null) runCatching { groupStore.writePhoto(g.id, photo) }
        groupStore.save(g)
        groupNote(g, "You created the group “${g.name}”")
        groupShout(g, "new", "")
        listTick++
        openChat = Chat(g.name, "", "", identityPub = g.key, group = g.id)
    }
    fun addMembers(g: Group, picked: List<Contact>) {
        val added = picked.filter { !g.has(it.identityPub) }.distinctBy { it.identityPub }
            .map { GroupMember(it.name, it.identityPub, it.devicePub) }
        if (added.isEmpty()) return
        val next = g.copy(members = (g.members + added).take(GROUP_MAX_MEMBERS), version = nextGroupVersion(g.version))
        groupStore.save(next)
        val names = added.joinToString(", ") { it.name }
        groupNote(next, "You added $names")
        groupShout(next, "upd", "added $names")
        listTick++
    }
    fun removeMember(g: Group, m: GroupMember) {
        val next = g.copy(
            members = g.members.filter { it.identityPub != m.identityPub }, admins = g.admins - m.identityPub,
            version = nextGroupVersion(g.version),
        )
        groupStore.save(next)
        groupNote(next, "You removed ${memberName(m)}")
        // They get it too, so their phone knows they are out.
        groupShout(next, "upd", "removed ${m.name}", extra = listOf(m))
        listTick++
    }
    /** Make [m] an admin of [g] too, or dismiss them as one (the owner always stays one). */
    fun setAdmin(g: Group, m: GroupMember, on: Boolean) {
        if (m.identityPub == g.admin || !g.has(m.identityPub)) return
        val admins = if (on) (g.admins + m.identityPub).distinct() else g.admins - m.identityPub
        if (admins == g.admins) return
        val next = g.copy(admins = admins, version = nextGroupVersion(g.version))
        groupStore.save(next)
        groupNote(next, if (on) "You made ${memberName(m)} an admin" else "You dismissed ${memberName(m)} as admin")
        groupShout(next, "upd", if (on) "made ${m.name} an admin" else "dismissed ${m.name} as admin")
        listTick++
    }
    fun renameGroup(g: Group, name: String) {
        val next = g.copy(name = cleanGroupText(name, 60).ifBlank { g.name }, version = nextGroupVersion(g.version))
        groupStore.save(next)
        groupNote(next, "You named the group “${next.name}”")
        groupShout(next, "upd", "named the group “${next.name}”")
        listTick++
    }
    /** An admin's new picture for [g], or none ([bytes] null): everyone in it gets it. */
    fun setGroupPhoto(g: Group, bytes: ByteArray?) {
        val hash = bytes?.let(::groupPhotoHash).orEmpty()
        if (hash == g.photo) return
        val next = g.copy(photo = hash, version = nextGroupVersion(g.version))
        runCatching { groupStore.writePhoto(g.id, bytes) }
        groupStore.save(next)
        groupNote(next, if (bytes != null) "You changed the group picture" else "You removed the group picture")
        groupShout(next, "upd", if (bytes != null) "changed the group picture" else "removed the group picture")
        listTick++
    }
    /**
     * An admin's new row of circles for [g] (Circles.kt): everyone in it gets it; [what] says what
     * changed; [photos]: new circle pictures, by hash.
     */
    fun setCircles(g: Group, circles: List<GroupCircle>, what: String, photos: Map<String, ByteArray> = emptyMap()) {
        val now = groupStore.get(g.id) ?: g
        if (!now.isAdmin(myIdentityPub) || now.gone) return
        val next = now.copy(circles = tidyCircles(circles), version = nextGroupVersion(now.version))
        runCatching { groupStore.syncCirclePhotos(next, photos) }
        groupStore.save(next)
        groupNote(next, "You $what")
        groupShout(next, "upd", what)
        listTick++
    }
    fun leaveGroup(g: Group) {
        if (g.gone) return
        groupShout(g, "left", "") // with the group as it was: everyone takes me out of their list
        groupStore.save(withoutMember(g, myIdentityPub).copy(gone = true))
        groupNote(g, "You left")
        pinGroup(g.id, false)
        listTick++
    }

    /**
     * Go live (or start a meeting) from a group, as one of its admins: every member is offered
     * and picked to start with, contacts or not (owner 2026-12-06).
     */
    fun goLiveGroup(g: Group) {
        if (MeetHost.current.value != null || LiveHost.current.value != null) { goLive(emptySet()); return }
        val members = groupRecipients(g, myIdentityPub).map { LiveFriend(memberName(it), it.identityPub, groupKeyFor(it)) }
        liveGroup = LiveGroup(g.name, members, g.id)
        liveSetup = members.map { it.identityPub }.toSet()
    }

    /** Chats tab: the conversation goes; the contact stays. A group is left first. */
    fun deleteChat(c: Chat) {
        if (c.group.isNotBlank()) {
            groupStore.get(c.group)?.let { leaveGroup(it) }
            groupStore.remove(c.group)
            store.clearThread(c.identityPub)
            store.setFavourite(c.identityPub, false)
            pinGroup(c.group, false)
        } else if (c.isContact) {
            store.clearInboxFrom(myTag, c.identityPub)
            store.clearThread(c.identityPub)
        } else {
            deleteContact(c)
        }
        listTick++
    }
    /** The open chat is gone: the list shows what changed in it. */
    LaunchedEffect(openChat) { if (openChat == null) listTick++ }
    val chatRows = remember(contacts, listTick) { buildChatRows(store, contacts, groupStore.all()) }
    // My groups, for lives started from one of them (Live.kt LiveInvites.consider).
    LaunchedEffect(listTick) { LiveMe.groups = withContext(Dispatchers.IO) { groupStore.all() } }
    // The pinned group's tab: gone with the group, or once I'm no longer in it (removed by an admin).
    val pinnedTab = remember(pinnedGroup, listTick) {
        groupStore.get(pinnedGroup)?.takeIf { !it.gone }?.let { g ->
            PinnedTab(
                g.id, g.name, store.threadSummary(g.key).second,
                open = { openChat = Chat(g.name, "", "", identityPub = g.key, group = g.id) },
                watch = startWatching,
                meet = { inv ->
                    when {
                        MeetHost.current.value != null -> meetFull = true // the meeting I'm in
                        inv != null -> {
                            watchingLive = null
                            if (MeetHost.join(ctx, inv) == null) {
                                android.widget.Toast.makeText(ctx, "End your live first", android.widget.Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                },
            )
        }
    }

    // Tell a freshly-added contact they were added: ship a small hello so THEIR device gets a real
    // inbound event → the chat + a notification appear on their side ("X added you").
    fun sendHello(devicePub: String) {
        if (devicePub.isBlank()) return
        val seed = identity.optString("identity_seed")
        val card = identity.optString("card")
        val myName = identity.optString("name", "Someone").ifBlank { "Someone" }
        scope.launch(Dispatchers.IO) {
            val ship = runCatching {
                JSONObject(SealCore.sealShippable(seed, card, devicePub, "👋 $myName added you on SoonLoop", false))
            }.getOrNull()
            if (ship != null && ship.optBoolean("ok")) shipSeal(ship)
        }
    }

    fun publishPhone(phone: String) {
        identity.put("phone", phone)
        store.saveIdentity(identity)
        val card = identity.optString("card")
        scope.launch {
            val ok = withContext(Dispatchers.IO) { directoryPublish(phone, card) }
            android.widget.Toast.makeText(
                ctx,
                if (ok) "Published — others can add you by number" else "Publish failed (is the directory running?)",
                android.widget.Toast.LENGTH_SHORT,
            ).show()
        }
    }

    val chat = openChat
    val host = hosting
    val watch = watchingLive
    val setup = liveSetup
    // Under a full-screen live the app keeps its state but isn't drawn: each video frame
    // would otherwise redraw the whole screen beneath it.
    val liveCovers = (liveFull && (host != null || watch != null)) || (meetFull && meeting != null)
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().graphicsLayer { alpha = if (liveCovers) 0f else 1f }) {
            // A call going on while the app is used: a green bar across the top (Calls.kt). It pushes
            // the screen down rather than covering any of it.
            meeting?.let { m -> if (m.isCall && !meetFull) CallBar(m) { meetFull = true } }
            Box(Modifier.fillMaxWidth().weight(1f)) {
            // every tab bar below shows the pinned group
            CompositionLocalProvider(LocalPinnedTab provides pinnedTab) {
            when {
                setup != null && meetSetup -> MeetSetupScreen(
                    friends = LiveMe.friends,
                    preselected = setup,
                    onCancel = { liveSetup = null; meetSetup = false },
                    onLive = { meetSetup = false },
                    group = liveGroup,
                ) { invitees, title ->
                    liveSetup = null
                    meetSetup = false
                    watchingLive = null
                    if (MeetHost.start(ctx, invitees, title, group = liveGroup?.id ?: "") == null) {
                        android.widget.Toast.makeText(ctx, "End your live first", android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
                setup != null -> LiveSetupScreen(
                    friends = LiveMe.friends,
                    preselected = setup,
                    onCancel = { liveSetup = null },
                    onMeeting = { meetSetup = true },
                    group = liveGroup,
                ) { squad, title, mode, screen ->
                    liveSetup = null
                    watchingLive = null
                    liveFull = true
                    LiveHost.current.value = LiveSession(ctx, squad, title, mode, sharing = screen, group = liveGroup?.id ?: "")
                }
                showLiveNow -> LiveNowScreen(onWatch = startWatching, onClose = { showLiveNow = false })
                showBackup -> BackupScreen(
                    onBack = { showBackup = false; backupRestoreFirst = false },
                    startWithRestore = backupRestoreFirst,
                    busyElsewhere = {
                        when {
                            MeetHost.current.value?.isCall == true -> "End the call first"
                            MeetHost.current.value != null -> "Leave the meeting first"
                            LiveHost.current.value != null -> "End your live first"
                            else -> null
                        }
                    },
                )
                naming != null -> {
                    val picked = naming.orEmpty()
                    NameGroupScreen(
                        identity.optString("name"), picked,
                        onBack = { naming = null; pickingFor = "new" },
                        onCreate = { name, photo -> naming = null; createGroup(name, picked, photo) },
                    )
                }
                pickingFor != null -> {
                    val target = pickingFor
                    val g = if (target == "new") null else target?.let { groupStore.get(it) }
                    PickMembersScreen(
                        title = if (g == null) "Add members" else "Add to ${g.name}",
                        contacts = contacts,
                        exclude = g?.members?.map { it.identityPub }?.toSet() ?: setOf(myIdentityPub),
                        max = GROUP_MAX_MEMBERS - (g?.members?.size ?: 1),
                        done = if (g == null) "Next" else "Add",
                        onBack = { pickingFor = null },
                    ) { picked ->
                        pickingFor = null
                        if (g == null) naming = picked else addMembers(g, picked)
                    }
                }
                groupInfo != null -> {
                    val g = remember(groupInfo, listTick) { groupInfo?.let { groupStore.get(it) } }
                    if (g == null) {
                        LaunchedEffect(Unit) { groupInfo = null }
                    } else {
                        GroupInfoScreen(
                            g, myIdentityPub, ::memberName,
                            onBack = { groupInfo = null },
                            onAddMembers = { pickingFor = g.id },
                            onRemove = { m -> removeMember(g, m) },
                            onRename = { n -> renameGroup(g, n) },
                            onLeave = { leaveGroup(g) },
                            onDelete = {
                                deleteChat(Chat(g.name, "", "", identityPub = g.key, group = g.id))
                                groupInfo = null
                                openChat = null
                            },
                            onGoLive = {
                                groupInfo = null
                                goLiveGroup(g)
                            },
                            onSetAdmin = { m, on -> setAdmin(g, m, on) },
                            pinned = pinnedGroup == g.id,
                            onPin = { on -> pinGroup(g.id, on) },
                            onSetPhoto = { b -> setGroupPhoto(g, b) },
                            onShowCircle = { id ->
                                val now = groupStore.get(g.id) ?: g
                                setCircles(
                                    now, now.circles.map { if (it.id == id) it.copy(hidden = false) else it },
                                    "brought back the circle “${circleLabel(id, now)}”",
                                )
                            },
                        )
                    }
                }
                // New contact, or Edit contact (owner 2026-12-18): above an open chat, since a chat's name opens it.
                showNew || editingContact != null -> NewContactScreen(
                    editing = editingContact,
                    scanned = scanned,
                    onScan = { launchScan() },
                    onLookup = { phone ->
                        scope.launch {
                            val card = withContext(Dispatchers.IO) { directoryLookup(phone) }
                            if (card != null) {
                                scanned = card
                                android.widget.Toast.makeText(ctx, "Found ${card.optString("name")} in directory", android.widget.Toast.LENGTH_SHORT).show()
                            } else {
                                android.widget.Toast.makeText(ctx, "No directory match for that number", android.widget.Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                    onPasteCode = { c ->
                        val res = tryParseCard(c)
                        if (res != null) {
                            scanned = res
                            android.widget.Toast.makeText(ctx, "Found ${res.optString("name", "contact")} — tap ✓ to save", android.widget.Toast.LENGTH_SHORT).show()
                        } else {
                            android.widget.Toast.makeText(
                                ctx,
                                "That's not a contact code. Copy the full \"denvion:…\" code from the other person's Settings (under \"Share this code\") — not their address.",
                                android.widget.Toast.LENGTH_LONG,
                            ).show()
                        }
                    },
                    onCancel = { showNew = false; editingContact = null; scanned = null },
                    onSave = { first, last, phone, dial ->
                        val nm = listOf(first, last).filter { it.isNotBlank() }.joinToString(" ")
                            .ifBlank { scanned?.optString("name") ?: "Contact" }
                        // first / last / dial kept as typed, so Edit contact shows them as they were
                        val c = JSONObject().put("name", nm).put("phone", phone).put("first", first).put("last", last).put("dial", dial)
                        scanned?.let {
                            c.put("address", it.optString("address"))
                                .put("device_pub", it.optString("device_pub"))
                                .put("identity_pub", it.optString("identity_pub"))
                        }
                        val old = editingContact
                        if (old != null) {
                            // Edit contact: in place of what was saved. A new code that is someone else (a
                            // new SoonLoop ID) gets my hello; an open chat with them shows the new name.
                            val oldId = old.optString("identity_pub")
                            store.replaceContact(oldId, old.optString("name"), c)
                            contacts = loadContacts(store)
                            val newId = c.optString("identity_pub")
                            if (newId.isNotBlank() && newId != oldId) c.optString("device_pub").let { if (it.isNotBlank()) sendHello(it) }
                            openChat?.let { oc ->
                                if (oc.identityPub == oldId) {
                                    openChat = if (newId == oldId || newId.isBlank()) oc.copy(name = nm) else null
                                }
                            }
                            editingContact = null; scanned = null
                            listTick++
                        } else {
                            store.addContact(c)
                            contacts = loadContacts(store)
                            scanned?.optString("device_pub")?.let { if (it.isNotBlank()) sendHello(it) }
                            // Straight into the chat with them, as "New contact" does elsewhere.
                            val dp = scanned?.optString("device_pub").orEmpty()
                            val idp = scanned?.optString("identity_pub").orEmpty()
                            if (dp.isNotBlank() && idp.isNotBlank()) {
                                openChat = Chat(nm, "", "", devicePub = dp, identityPub = idp, isContact = true)
                            }
                            showNew = false; scanned = null
                        }
                    },
                )
                chat != null -> key(chat.identityPub) { ConversationScreen(
                    chat,
                    myDeviceSeed = identity.optString("device_seed"),
                    myDevicePub = identity.optString("device_pub"),
                    myIdentitySeed = identity.optString("identity_seed"),
                    myCard = identity.optString("card"),
                    store = store,
                    groups = groupStore,
                    keyFor = ::groupKeyFor,
                    onGroupInfo = { groupInfo = chat.group },
                    onCircles = { g, next, what, photos -> setCircles(g, next, what, photos) },
                    onContactInfo = { editContact(chat.identityPub, chat.name) },
                    onGoLive = {
                        if (chat.group.isBlank()) goLive(setOf(chat.identityPub))
                        else groupStore.get(chat.group)?.let { goLiveGroup(it) }
                    },
                    onWatchLive = startWatching,
                    onOpenChat = { openChat = it },
                    onCall = { video -> startCall(chat.identityPub, video) },
                ) { openChat = null } }
                showNewChat -> NewChatScreen(
                    contacts = contacts,
                    onClose = { showNewChat = false },
                    onNewGroup = { showNewChat = false; pickingFor = "new" },
                    onNewContact = { showNewChat = false; scanned = null; showNew = true },
                    onScan = { showNewChat = false; scanned = null; showNew = true; launchScan() },
                    onOpen = { c ->
                        showNewChat = false
                        openChat = Chat(c.name, "", "", devicePub = c.devicePub, identityPub = c.identityPub, isContact = true)
                    },
                )
                tab == TAB_SETTINGS -> {
                // Back from Settings goes to Chats, as it does from Contacts and Calls.
                BackHandler { tab = TAB_CHATS }
                ProfileScreen(
                    identity, tab,
                    currentHost = Server.host,
                    onTab = { tab = it },
                    onBackup = { backupRestoreFirst = false; showBackup = true },
                    onPublish = { publishPhone(it) },
                    onSaveName = { newName ->
                        val nm = newName.trim().ifBlank { "Me" }
                        val rebuilt = runCatching {
                            JSONObject(SealCore.cardFor(identity.optString("identity_seed"), identity.optString("device_seed"), nm))
                        }.getOrNull()
                        if (rebuilt != null) {
                            // reassign a fresh object so the card/QR recompose; identity_pub/address stay stable.
                            val next = JSONObject(identity.toString())
                                .put("name", nm).put("card", rebuilt.optString("card")).put("address", rebuilt.optString("address"))
                            store.saveIdentity(next)
                            identity = next
                            android.widget.Toast.makeText(ctx, "Name saved — your contact card now shows \"$nm\"", android.widget.Toast.LENGTH_SHORT).show()
                        }
                    },
                    onSaveHost = { h ->
                        Server.host = h
                        store.saveServerHost(h)
                        android.widget.Toast.makeText(ctx, "Server set to $h", android.widget.Toast.LENGTH_SHORT).show()
                    },
                )
                }
                else -> ChatListScreen(
                    myName = identity.optString("name"),
                    chats = chatRows,
                    contacts = contacts,
                    tab = tab,
                    onTab = { tab = it },
                    onOpen = { openChat = it },
                    onNewChat = { showNewChat = true },
                    onNewGroup = { pickingFor = "new" },
                    onDeleteChat = { deleteChat(it) },
                    onDeleteContact = { deleteContact(it) },
                    onEditContact = { c -> editContact(c.identityPub, c.name) },
                    onFavourite = { c, on -> store.setFavourite(c.identityPub, on); listTick++ },
                    onReadAll = { chatRows.forEach { store.markThreadSeen(it.identityPub) }; listTick++ },
                    onRestoreBackup = { backupRestoreFirst = true; showBackup = true },
                    onGoLive = { goLive(emptySet()) },
                    onWatchLive = startWatching,
                    onLiveNow = { showLiveNow = true },
                    lists = customLists,
                    onSaveLists = { customLists = it; store.saveCustomLists(it) },
                    pinnedGroup = pinnedGroup,
                    onPin = { c, on -> pinGroup(c.group, on) },
                    calls = callLog,
                    onCall = { who, video -> startCall(who, video) },
                    onDeleteCall = { CallLog.remove(ctx, it.id) },
                    onClearCalls = { CallLog.clear(ctx) },
                )
            }
            }
            }
        }
        // The live on top: full screen, or floating while the app is used underneath (chats stay as they were).
        if (host != null) {
            LiveHostScreen(host, full = liveFull, onMinimize = { liveFull = false }, onExpand = { liveFull = true })
        } else if (watch != null) {
            LiveWatchScreen(watch, full = liveFull, onMinimize = { liveFull = false }, onExpand = { liveFull = true }) {
                watchingLive = null
                liveFull = true
            }
        }
        meeting?.let { m ->
            MeetScreen(m, full = meetFull, onMinimize = { meetFull = false }, onExpand = { meetFull = true })
        }
        // a finished meeting recording: Save to phone / Share / Delete (in the meeting or after it)
        MeetRecordingPrompt()
        // "Maya invited you to a meeting": while I'm not in one or streaming
        val ringing = remember(meetInvites, ringTick, meeting, host) {
            if (meeting == null && host == null) MeetInvites.ringing(meetInvites).firstOrNull() else null
        }
        if (ringing != null) MeetInviteCard(
            ringing,
            onJoin = {
                watchingLive = null
                if (MeetHost.join(ctx, ringing) == null) {
                    android.widget.Toast.makeText(ctx, "End your live first", android.widget.Toast.LENGTH_SHORT).show()
                }
            },
            onDismiss = { MeetInvites.dismiss(ringing) },
            modifier = Modifier.align(Alignment.TopCenter).padding(top = 44.dp),
        )
        // A call ringing here (Calls.kt): over everything
        callRinging?.let { inv ->
            IncomingCallScreen(
                inv,
                onAnswer = {
                    watchingLive = null
                    if (!Calls.answer(ctx, inv)) {
                        android.widget.Toast.makeText(ctx, "The call couldn't be answered", android.widget.Toast.LENGTH_SHORT).show()
                    }
                },
                onDecline = { Calls.decline(ctx, inv) },
            )
        }
    }
}

/**
 * After a live: each friend in the squad gets "Live ended · 2:31" with the stream's fingerprint
 * (the last segment's name, which every earlier segment chains to). It is an ordinary sealed
 * message, so the WCAHT chain records it: proof of exactly what was streamed, and by when.
 */
private suspend fun sendLiveSummary(store: Store, identity: JSONObject, s: LiveSummary) {
    if (s.segments == 0L || s.fingerprint.isBlank()) return
    val text = "🔴 Live ended · ${s.seconds / 60}:${"%02d".format(s.seconds % 60)} · ${s.segments} parts\n" +
        "Fingerprint ${s.fingerprint}"
    for (f in s.audience) {
        val ship = runCatching {
            JSONObject(
                SealCore.sealShippable(
                    identity.optString("identity_seed"), identity.optString("card"), f.devicePub,
                    text, false, 0L, 0L, 0L,
                ),
            )
        }.getOrNull() ?: continue
        if (!ship.optBoolean("ok")) continue
        val ok = runCatching { shipSeal(ship) }.getOrDefault(false)
        store.addThreadMsg(f.identityPub, ship.optString("seal_id"), text, false)
        android.util.Log.i("Live", "summary to ${f.name}: ${if (ok) "sent" else "not fully sent"}")
    }
}

/**
 * The tab bar, as WhatsApp's on a new iPhone (owner 12-10, with its screenshot: "see how clean"): a
 * frosted capsule floating over the bottom of the list (what scrolls under it shows through,
 * blurred), a faint edge and shadow. Each tab is a black outline icon over its label; the open one
 * has the filled icon and sits on a soft grey capsule that fills its slot. It overlays the content
 * (the lists pad their bottom for it).
 */
@Composable
internal fun BottomBar(
    hazeState: HazeState,
    tab: Int,
    onTab: (Int) -> Unit,
    chatBadge: Int = 0,
    settingsAlert: Boolean = false,
) {
    Row(
        Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, bottom = 10.dp)
            // faint: the glass is see-through, so a strong shadow greys the whole bar
            .shadow(14.dp, CircleShape, clip = false, ambientColor = BarShadow, spotColor = BarShadow)
            .hazeChild(state = hazeState, shape = CircleShape, style = Glass)
            .border(0.5.dp, TabEdge, CircleShape)
            .padding(5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        NavItem(Icons.Filled.People, Icons.Outlined.People, "Contacts", tab == TAB_CONTACTS) { onTab(TAB_CONTACTS) }
        NavItem(Icons.Filled.Phone, PhoneOutline, "Calls", tab == TAB_CALLS) { onTab(TAB_CALLS) }
        // The group pinned here opens in one tap (owner 12-11: "a company has a live feed"), in the
        // middle of the bar with Chats on its right (owner 12-11).
        LocalPinnedTab.current?.let { PinnedNavItem(it) }
        NavItem(Icons.Filled.Forum, Icons.Outlined.Forum, "Chats", tab == TAB_CHATS, badge = chatBadge) { onTab(TAB_CHATS) }
        NavItem(Icons.Filled.Settings, Icons.Outlined.Settings, "Settings", tab == TAB_SETTINGS, dot = settingsAlert) { onTab(TAB_SETTINGS) }
    }
}

/**
 * The one group pinned to the tab bar, in its middle (owner 2026-12-11, for a
 * company's group with its live feed): its name and unread count, and opening its chat. Pinned
 * from the group's press-and-hold menu or its Group info; kept only on this phone.
 */
internal class PinnedTab(
    val groupId: String,
    val name: String,
    val unread: Int,
    val open: () -> Unit,
    /** While the group is live (its admin's live, LiveInvites.ofGroup): the tab shows it, and a tap watches. */
    val watch: (LiveInvite) -> Unit,
    /**
     * While the group's meeting is on: a tap joins it (its invite, MeetInvites.ofGroup), or with
     * null opens the meeting I'm already in.
     */
    val meet: (MeetInvite?) -> Unit,
)
internal val LocalPinnedTab = compositionLocalOf<PinnedTab?> { null }

/**
 * The pinned group's tab (PinnedTab): the group's picture over its name and unread count; while the
 * group is live (owner 2026-12-11: "if it live it should be changing to live screen") the live's
 * newest picture instead (LiveThumbs, every 3 s, as the tiles at the top of the chats), in the live
 * ring with LIVE on it, and a tap watches it. While the group's meeting is on (owner 2026-12-11:
 * "this icon should change to meeting icon") a red MEETING tile, and a tap joins it. Otherwise a
 * tap opens the group's chat.
 */
@Composable
private fun RowScope.PinnedNavItem(p: PinnedTab) {
    val lives by LiveInvites.active.collectAsState()
    val pics by LiveThumbs.pics.collectAsState()
    val meets by MeetInvites.active.collectAsState()
    val inMeeting by MeetHost.current.collectAsState()
    // the group's meeting: the one I'm in (I started it from the group, or joined its invite), or
    // one I can join; it goes before a live of the group
    val myMeet = inMeeting?.takeIf { p.groupId.isNotEmpty() && it.group == p.groupId }
    val meetInvite = if (myMeet == null) MeetInvites.ofGroup(p.groupId, meets) else null
    val meeting = myMeet != null || meetInvite != null
    val live = if (meeting) null else LiveInvites.ofGroup(p.groupId, lives)
    val ctx = LocalContext.current
    val stream = live?.stream
    LaunchedEffect(stream) {
        val inv = live ?: return@LaunchedEffect
        val dir = java.io.File(ctx.cacheDir, "live-tiles")
        while (true) {
            withContext(Dispatchers.IO) { runCatching { LiveThumbs.poll(listOf(inv), dir, prune = false) } }
            delay(3000)
        }
    }
    val pic = stream?.let { pics[it] }
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        // no clip: this tab is never the open one, and a capsule clip cut a long name's ends
        modifier = Modifier
            .weight(1f)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                when {
                    meeting -> p.meet(meetInvite)
                    live != null -> p.watch(live)
                    else -> p.open()
                }
            }
            .padding(top = 6.dp, bottom = 6.dp),
    ) {
        Box(contentAlignment = Alignment.BottomCenter) {
            if (meeting) {
                MeetingTile()
            } else if (live == null) {
                Box(Modifier.size(29.dp), contentAlignment = Alignment.Center) { GroupAvatar(p.name, 29.dp, p.groupId) }
            } else {
                Box(Modifier.size(29.dp).border(1.5.dp, LiveRing, CircleShape).padding(2.5.dp).clip(CircleShape)) {
                    Crossfade(pic, animationSpec = tween(450), label = "pinned live") { b ->
                        if (b != null) {
                            Image(b, "${p.name} live", contentScale = androidx.compose.ui.layout.ContentScale.Crop, modifier = Modifier.fillMaxSize())
                        } else {
                            GroupAvatar(p.name, 24.dp, p.groupId)
                        }
                    }
                }
                Text(
                    "LIVE", color = Color.White, fontSize = 7.sp, lineHeight = 8.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.5.sp,
                    modifier = Modifier.offset(y = 5.dp).clip(RoundedCornerShape(4.dp)).background(Color.White).padding(1.dp)
                        .clip(RoundedCornerShape(3.dp)).background(LiveRing).padding(horizontal = 4.dp, vertical = 1.dp),
                )
            }
            if (!meeting && live == null && p.unread > 0) {
                Box(
                    Modifier.align(Alignment.TopEnd).offset(x = 13.dp, y = (-5).dp)
                        .defaultMinSize(minWidth = 20.dp, minHeight = 20.dp)
                        .clip(CircleShape).background(Blue).padding(horizontal = 5.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        if (p.unread > 99) "99+" else "${p.unread}",
                        color = Color.White, fontSize = 12.sp, lineHeight = 14.sp, fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
        Spacer(Modifier.height(2.dp)) // the name on the same line as the other tabs' (29 dp picture vs 27 dp icons)
        Text(pinnedLabel(p.name), color = Ink, fontSize = 12.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/**
 * The pinned group's tab while its meeting is on, after the owner's picture (2026-12-11): a red
 * tile with a white "● MEETING" pill. Wider than it is tall, so the word can be read at tab size;
 * as tall as the group's picture, so the name stays on the other tabs' line.
 */
@Composable
private fun MeetingTile() {
    Box(
        Modifier.height(29.dp).clip(RoundedCornerShape(9.dp)).background(MeetingRed).padding(horizontal = 4.5.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier.clip(CircleShape).background(Color.White).padding(start = 4.dp, end = 5.dp, top = 2.dp, bottom = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(5.dp).clip(CircleShape).background(MeetingGreen))
            Spacer(Modifier.width(2.5.dp))
            Text(
                "MEETING", color = MeetingInk, fontSize = 7.sp, lineHeight = 8.sp, fontWeight = FontWeight.Bold,
                letterSpacing = 0.3.sp, maxLines = 1, softWrap = false,
            )
        }
    }
}
private val MeetingRed = Color(0xFFEF1C1E)
private val MeetingGreen = Color(0xFF00C53D)
private val MeetingInk = Color(0xFF333333)

/** A long group name shows its first few letters and "…" (owner 12-11: "only show a few if it too long"). */
internal fun pinnedLabel(name: String): String = if (name.length <= 10) name else name.take(8).trimEnd() + "…"

/** An outline handset for the Calls tab (Material's is solid only): the same shape, drawn as a line. */
private val PhoneOutline: ImageVector by lazy {
    ImageVector.Builder("PhoneOutline", 24.dp, 24.dp, 24f, 24f).addPath(
        pathData = addPathNodes(
            "M6.62,10.79c1.44,2.83 3.76,5.14 6.59,6.59l2.2,-2.2c0.27,-0.27 0.67,-0.36 1.02,-0.24 " +
                "1.12,0.37 2.33,0.57 3.57,0.57 0.55,0 1,0.45 1,1V20c0,0.55 -0.45,1 -1,1 -9.39,0 -17,-7.61 " +
                "-17,-17 0,-0.55 0.45,-1 1,-1h3.5c0.55,0 1,0.45 1,1 0,1.25 0.2,2.45 0.57,3.57 0.11,0.35 " +
                "0.03,0.74 -0.25,1.02l-2.2,2.2z",
        ),
        fill = null, stroke = SolidColor(Color.Black), strokeLineWidth = 1.6f,
        strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round,
    ).build()
}

/** One tab: the whole slot is the tap target, with no ripple (as on an iPhone). */
@Composable
private fun RowScope.NavItem(
    iconOn: androidx.compose.ui.graphics.vector.ImageVector,
    iconOff: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    active: Boolean,
    badge: Int = 0,
    dot: Boolean = false,
    onClick: () -> Unit,
) {
    // the soft capsule fades in under the tab that opens
    val under by animateColorAsState(if (active) TabSelected else Color.Transparent, tween(180), label = "tab")
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .weight(1f)
            // drawn under the tab, NOT a clip: with five tabs the count badge reaches the capsule's
            // rounded corner and a clip cut its top off (owner 2026-12-11)
            .background(under, CircleShape)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick)
            .semantics { selected = active }
            .padding(top = 7.dp, bottom = 6.dp),
    ) {
        Box {
            Icon(if (active) iconOn else iconOff, label, tint = Ink, modifier = Modifier.size(27.dp))
            if (badge > 0 || dot) {
                Box(
                    Modifier.align(Alignment.TopEnd).offset(x = 13.dp, y = (-5).dp)
                        .defaultMinSize(minWidth = 20.dp, minHeight = 20.dp)
                        .clip(CircleShape).background(if (dot && badge == 0) BadgeRed else Blue)
                        .padding(horizontal = 5.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        if (dot && badge == 0) "!" else if (badge > 99) "99+" else "$badge",
                        color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
        Spacer(Modifier.height(3.dp))
        Text(
            label, color = Ink, fontSize = 12.5.sp, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1, overflow = TextOverflow.Ellipsis, // a long pinned group name
        )
    }
}

// ───────────────────────────── profile / add ────────────────────────────────
@Composable
private fun ProfileScreen(
    identity: JSONObject,
    tab: Int,
    currentHost: String,
    onTab: (Int) -> Unit,
    onPublish: (String) -> Unit,
    onSaveName: (String) -> Unit,
    onSaveHost: (String) -> Unit,
    onBackup: () -> Unit = {},
) {
    SystemBars(Blue, darkIcons = false)
    val ctxBackup = LocalContext.current
    val lastBackup = remember { Backup.last(ctxBackup) }
    val name = identity.optString("name", "Me")
    val address = identity.optString("address")
    val card = identity.optString("card")
    val qr = remember(card) { runCatching { qrBitmap(card) }.getOrNull() }
    var myName by remember(name) { mutableStateOf(name) }
    var myPhone by remember { mutableStateOf(identity.optString("phone")) }
    var host by remember { mutableStateOf(currentHost) }
    val hazeState = remember { HazeState() }
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize().background(ScreenBg).haze(state = hazeState, style = Glass)) {
        Row(
            Modifier.fillMaxWidth().background(Blue).padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Filled.Shield, null, tint = Color.White, modifier = Modifier.size(24.dp))
            Spacer(Modifier.width(8.dp))
            Text("My SoonLoop ID", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        }
        Box(Modifier.weight(1f)) {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Avatar(name, 76.dp)
                Spacer(Modifier.height(10.dp))
                Text(name, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = Ink)

                Spacer(Modifier.height(16.dp))
                Text("Your display name", fontSize = 13.sp, color = Sub)
                Spacer(Modifier.height(4.dp))
                Text("This is the name shown when others add you or get your messages.", fontSize = 11.sp, color = Sub, textAlign = TextAlign.Center)
                Spacer(Modifier.height(8.dp))
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color(0xFFF1F4F7)).padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.weight(1f)) {
                        if (myName.isEmpty()) Text("your name", color = Sub, fontSize = 15.sp)
                        BasicTextField(
                            value = myName,
                            onValueChange = { myName = it },
                            singleLine = true,
                            textStyle = TextStyle(color = Ink, fontSize = 15.sp),
                            cursorBrush = Brush.verticalGradient(listOf(Blue, Blue)),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                Box(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                        .background(if (myName.isNotBlank() && myName != name) Blue else Color(0xFFCBD3DA))
                        .clickable(enabled = myName.isNotBlank() && myName != name) { onSaveName(myName) }
                        .padding(vertical = 14.dp),
                    contentAlignment = Alignment.Center,
                ) { Text("Save name", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold) }

                // Backup and a new phone (Backup.kt)
                Spacer(Modifier.height(16.dp))
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color(0xFFF1F4F7))
                        .clickable(onClick = onBackup).padding(horizontal = 14.dp, vertical = 13.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Outlined.Backup, null, tint = Blue, modifier = Modifier.size(24.dp))
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Backup and new phone", color = Ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                        Text(
                            lastBackup?.let { "Last backup ${chatTime(it.first)}" } ?: "No backup yet",
                            color = Sub, fontSize = 13.sp, maxLines = 1,
                        )
                    }
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = Sub, modifier = Modifier.size(22.dp))
                }

                // My status (Presence.kt): who sees it; picked by tapping my picture on Chats.
                Spacer(Modifier.height(10.dp))
                val sharing by Presence.share.collectAsState()
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color(0xFFF1F4F7))
                        .clickable { Presence.setShare(!sharing) }.padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val mine by Presence.mine.collectAsState()
                    StatusBadge(mine, 24.dp)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Share my status", color = Ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                        Text(
                            if (sharing) "Contacts and group members see if you're available, away or in a call"
                            else "Off: everyone sees you as offline",
                            color = Sub, fontSize = 13.sp,
                        )
                    }
                    Switch(checked = sharing, onCheckedChange = { Presence.setShare(it) })
                }

                Spacer(Modifier.height(18.dp))
                Text("WCAHT identity address", fontSize = 12.sp, color = Sub)
                Spacer(Modifier.height(2.dp))
                SelectionContainer { Text(address, fontSize = 13.sp, color = Blue, textAlign = TextAlign.Center) }
                Spacer(Modifier.height(20.dp))
                if (qr != null) {
                    Image(
                        bitmap = qr,
                        contentDescription = "My QR code",
                        modifier = Modifier.size(230.dp).clip(RoundedCornerShape(12.dp)).border(1.dp, Hair, RoundedCornerShape(12.dp)),
                    )
                }
                Spacer(Modifier.height(18.dp))
                Text("Share this code so others can add you", fontSize = 13.sp, color = Sub, textAlign = TextAlign.Center)
                Spacer(Modifier.height(6.dp))
                SelectionContainer {
                    Text(
                        card, fontSize = 11.sp, color = Ink, textAlign = TextAlign.Center,
                        modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(Color(0xFFF1F4F7)).padding(12.dp),
                    )
                }
                Spacer(Modifier.height(8.dp))
                val ctxCopy = LocalContext.current
                Box(
                    Modifier.clip(RoundedCornerShape(10.dp)).background(Blue)
                        .clickable {
                            val clip = ctxCopy.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                            clip?.setPrimaryClip(android.content.ClipData.newPlainText("SoonLoop code", card))
                            android.widget.Toast.makeText(ctxCopy, "Code copied — paste it on the other device", android.widget.Toast.LENGTH_SHORT).show()
                        }
                        .padding(horizontal = 18.dp, vertical = 10.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.ContentCopy, null, tint = Color.White, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Copy my code", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    }
                }

                Spacer(Modifier.height(24.dp))
                Box(Modifier.fillMaxWidth().height(1.dp).background(Hair))
                Spacer(Modifier.height(16.dp))
                Text("Let others add you by phone number", fontSize = 13.sp, color = Sub, textAlign = TextAlign.Center)
                Spacer(Modifier.height(10.dp))
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color(0xFFF1F4F7)).padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("+855", color = Ink, fontSize = 15.sp)
                    Spacer(Modifier.width(12.dp))
                    Box(Modifier.weight(1f)) {
                        if (myPhone.isEmpty()) Text("your number", color = Sub, fontSize = 15.sp)
                        BasicTextField(
                            value = myPhone,
                            onValueChange = { myPhone = it.filter { c -> c.isDigit() || c == ' ' } },
                            textStyle = TextStyle(color = Ink, fontSize = 15.sp),
                            cursorBrush = Brush.verticalGradient(listOf(Blue, Blue)),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                Box(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                        .background(if (myPhone.isNotBlank()) Blue else Color(0xFFCBD3DA))
                        .clickable(enabled = myPhone.isNotBlank()) { onPublish(myPhone.trim()) }
                        .padding(vertical = 14.dp),
                    contentAlignment = Alignment.Center,
                ) { Text("Publish my number to the directory", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold) }
                Spacer(Modifier.height(6.dp))
                Text("Only a hash of your number is stored — never the number itself.", fontSize = 11.sp, color = Sub, textAlign = TextAlign.Center)

                Spacer(Modifier.height(24.dp))
                Box(Modifier.fillMaxWidth().height(1.dp).background(Hair))
                Spacer(Modifier.height(16.dp))
                Text("Server", fontSize = 13.sp, color = Sub)
                Spacer(Modifier.height(4.dp))
                Text(
                    "Host running the relay + gateways + directory. Both people must point at the same one.",
                    fontSize = 11.sp, color = Sub, textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(10.dp))
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color(0xFFF1F4F7)).padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.weight(1f)) {
                        if (host.isEmpty()) Text("server IP or hostname", color = Sub, fontSize = 15.sp)
                        BasicTextField(
                            value = host,
                            onValueChange = { host = it.trim() },
                            singleLine = true,
                            textStyle = TextStyle(color = Ink, fontSize = 15.sp),
                            cursorBrush = Brush.verticalGradient(listOf(Blue, Blue)),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                Box(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                        .background(if (host.isNotBlank()) Blue else Color(0xFFCBD3DA))
                        .clickable(enabled = host.isNotBlank()) { onSaveHost(host.trim()) }
                        .padding(vertical = 14.dp),
                    contentAlignment = Alignment.Center,
                ) { Text("Save server", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold) }
                Spacer(Modifier.height(100.dp)) // clear the tab bar
            }
        }
        }
        Box(Modifier.align(Alignment.BottomCenter)) { BottomBar(hazeState, tab, onTab) }
    }
}

@Composable
private fun NewContactScreen(
    scanned: JSONObject?,
    onScan: () -> Unit,
    onLookup: (String) -> Unit,
    onPasteCode: (String) -> Unit,
    onCancel: () -> Unit,
    /** First name, last name, phone number, and the phone number's country code (dial). */
    onSave: (String, String, String, String) -> Unit,
    /** Edit contact (owner 2026-12-18): the saved person shown here to change, else a new contact. */
    editing: JSONObject? = null,
) {
    val bg = Color(0xFFF2F3F5)
    SystemBars(bg, darkIcons = true)
    val ctx = LocalContext.current
    // Editing: what was saved (first and last as typed then; someone saved before those were kept:
    // their name split at the first space).
    val savedName = editing?.optString("name").orEmpty()
    var first by remember {
        mutableStateOf(
            when {
                editing == null -> scanned?.optString("name") ?: ""
                editing.has("first") -> editing.optString("first")
                else -> savedName.substringBefore(' ')
            },
        )
    }
    var last by remember {
        mutableStateOf(
            when {
                editing == null -> ""
                editing.has("last") -> editing.optString("last")
                else -> if (' ' in savedName) savedName.substringAfter(' ') else ""
            },
        )
    }
    // A code pasted or scanned fills in the name they gave themselves only while I haven't typed one.
    // It used to replace First name every time: names typed first, then the code pasted, saved as
    // "Me phone" (their own name "Me" + my last name) (owner 2026-12-18).
    LaunchedEffect(scanned) {
        val theirs = scanned?.optString("name").orEmpty()
        if (theirs.isNotBlank() && first.isBlank() && last.isBlank()) first = theirs
    }
    var phone by remember { mutableStateOf(editing?.optString("phone").orEmpty()) }
    // Editing: they're on the phone's contacts already if they were synced then; don't add them twice.
    var sync by remember { mutableStateOf(editing == null) }
    var country by remember {
        mutableStateOf(editing?.optString("dial")?.let { d -> COUNTRIES.firstOrNull { it.dial == d } } ?: COUNTRIES[0])
    }
    var countryMenu by remember { mutableStateOf(false) }
    var code by remember { mutableStateOf("") } // the denvion: contact code, typed or pasted
    val canSave = first.isNotBlank() || scanned != null
    // Their code as it stands: the linked keys (a new code pasted or scanned shows at once) and the
    // name typed here, which the code carries. Its QR, Copy and Share follow every change.
    val typedName = listOf(first, last).map { it.trim() }.filter { it.isNotBlank() }.joinToString(" ")
    val theirCode = scanned?.let {
        contactCode(it.optString("identity_pub"), it.optString("device_pub"), typedName.ifBlank { it.optString("name") })
    }.orEmpty()

    fun syncToPhone() {
        if (!sync) return
        runCatching {
            val name = listOf(first, last).filter { it.isNotBlank() }.joinToString(" ").ifBlank { scanned?.optString("name") ?: "" }
            val i = android.content.Intent(android.content.Intent.ACTION_INSERT).apply {
                type = android.provider.ContactsContract.Contacts.CONTENT_TYPE
                if (name.isNotBlank()) putExtra(android.provider.ContactsContract.Intents.Insert.NAME, name)
                if (phone.isNotBlank()) putExtra(android.provider.ContactsContract.Intents.Insert.PHONE, "+${country.dial}${phone.filter { it.isDigit() }}")
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(i)
        }
    }

    /** Who this is: their WCAHT address, their code as a QR (it changes with a new code or name), Copy and Share. */
    @Composable
    fun LinkedCard() {
        val s = scanned ?: return
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color(0xFFE9F7EE)).padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.CheckCircle, null, tint = Green, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Linked to WCAHT address", color = Ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.height(4.dp))
            Text(s.optString("address"), color = Blue, fontSize = 12.sp)
            if (theirCode.isNotBlank()) {
                Spacer(Modifier.height(14.dp))
                val qr = remember(theirCode) { qrBitmap(theirCode) }
                Box(
                    Modifier.align(Alignment.CenterHorizontally).size(200.dp).clip(RoundedCornerShape(12.dp))
                        .background(Color.White).padding(10.dp),
                ) { Image(qr, "Their QR code", Modifier.fillMaxSize()) }
                Spacer(Modifier.height(10.dp))
                Text(theirCode, color = Ink, fontSize = 11.sp, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(12.dp))
                val who = typedName.ifBlank { s.optString("name") }
                Row(Modifier.fillMaxWidth()) {
                    listOf(
                        Triple("Copy code", Icons.Filled.ContentCopy) {
                            val clip = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                            clip?.setPrimaryClip(android.content.ClipData.newPlainText("SoonLoop code", theirCode))
                            android.widget.Toast.makeText(ctx, "Code copied", android.widget.Toast.LENGTH_SHORT).show()
                        },
                        Triple("Share", Icons.Filled.Share) {
                            val text = "Add $who on SoonLoop with this code:\n$theirCode"
                            runCatching {
                                ctx.startActivity(
                                    android.content.Intent.createChooser(
                                        android.content.Intent(android.content.Intent.ACTION_SEND).setType("text/plain")
                                            .putExtra(android.content.Intent.EXTRA_TEXT, text),
                                        null,
                                    ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                                )
                            }
                        },
                    ).forEachIndexed { i, (label, icon, act) ->
                        if (i > 0) Spacer(Modifier.width(10.dp))
                        Row(
                            Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).background(Color.White)
                                .border(1.dp, Blue, RoundedCornerShape(12.dp)).clickable { act() }.padding(vertical = 12.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(icon, null, tint = Blue, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(label, color = Blue, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }
    }

    Column(Modifier.fillMaxSize().background(bg)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(36.dp).clip(CircleShape).background(Color.White).clickable(onClick = onCancel),
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Filled.Close, "Cancel", tint = Ink, modifier = Modifier.size(20.dp)) }
            Spacer(Modifier.weight(1f))
            Text(if (editing != null) "Edit Contact" else "New Contact", fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = Ink)
            Spacer(Modifier.weight(1f))
            Box(
                Modifier.size(36.dp).clip(CircleShape).background(if (canSave) Blue else Color(0xFFCBD3DA))
                    .clickable(enabled = canSave) { syncToPhone(); onSave(first.trim(), last.trim(), phone.trim(), country.dial) },
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Filled.Check, "Save", tint = Color.White, modifier = Modifier.size(20.dp)) }
        }

        Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
            FormField("First name", first, KeyboardType.Text) { first = it }
            Spacer(Modifier.height(10.dp))
            FormField("Last name", last, KeyboardType.Text) { last = it }
            Spacer(Modifier.height(18.dp))

            // working country picker
            Box {
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).border(1.dp, Hair, RoundedCornerShape(12.dp))
                        .clickable { countryMenu = true }.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("${country.flag}  ${country.name}", color = Ink, fontSize = 16.sp)
                    Spacer(Modifier.weight(1f))
                    Text("+${country.dial}", color = Sub, fontSize = 15.sp)
                    Icon(Icons.Filled.ArrowDropDown, null, tint = Sub)
                }
                DropdownMenu(expanded = countryMenu, onDismissRequest = { countryMenu = false }) {
                    COUNTRIES.forEach { c ->
                        DropdownMenuItem(text = { Text("${c.flag}  ${c.name}  +${c.dial}") }, onClick = { country = c; countryMenu = false })
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            FormField("Phone number", phone, KeyboardType.Phone) { phone = it.filter { c -> c.isDigit() || c == ' ' } }
            Spacer(Modifier.height(18.dp))

            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color.White).padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Sync Contact to Phone", color = Ink, fontSize = 16.sp)
                    Text("Also save it to your phone's contacts", color = Sub, fontSize = 12.sp)
                }
                Switch(checked = sync, onCheckedChange = { sync = it })
            }
            Spacer(Modifier.height(18.dp))

            // Editing: who they are comes first; below it, how to give them a new code.
            if (editing != null && scanned != null) {
                LinkedCard()
                Spacer(Modifier.height(18.dp))
            }

            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color.White).clickable(onClick = onScan).padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Filled.QrCode2, null, tint = Blue)
                Spacer(Modifier.width(12.dp))
                Text(if (editing != null) "Scan a new QR code" else "Add via QR Code", color = Blue, fontSize = 16.sp)
            }

            // Add by the denvion: contact code. The field is EDITABLE so a code can be typed or
            // pasted with the keyboard, and so you can see/correct what actually arrived — the
            // clipboard button alone gave no way to recover from a truncated copy.
            Spacer(Modifier.height(18.dp))
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color.White).padding(16.dp)) {
                Text(if (editing != null) "Or paste a new contact code" else "Or add by contact code", color = Sub, fontSize = 13.sp)
                Spacer(Modifier.height(4.dp))
                Text("On the other phone: Settings ▸ Copy my code. Paste or type it here.", color = Sub, fontSize = 11.sp)
                Spacer(Modifier.height(10.dp))
                Box(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Color(0xFFF1F4F7))
                        .padding(horizontal = 12.dp, vertical = 10.dp)
                ) {
                    if (code.isEmpty()) Text("denvion:…", color = Sub, fontSize = 12.sp)
                    BasicTextField(
                        value = code,
                        onValueChange = { code = it },
                        textStyle = TextStyle(color = Ink, fontSize = 12.sp),
                        cursorBrush = Brush.verticalGradient(listOf(Blue, Blue)),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Row(
                        Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).border(1.dp, Blue, RoundedCornerShape(12.dp))
                            .clickable {
                                val clip = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                                val t = clip?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString().orEmpty()
                                if (t.isBlank()) android.widget.Toast.makeText(ctx, "Clipboard is empty — copy the denvion: code first", android.widget.Toast.LENGTH_SHORT).show()
                                else code = t
                            }
                            .padding(vertical = 12.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Filled.ContentPaste, null, tint = Blue, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Paste", color = Blue, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    }
                    Spacer(Modifier.width(10.dp))
                    val ready = code.isNotBlank()
                    Box(
                        Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                            .background(if (ready) Blue else Color(0xFFCBD3DA))
                            .clickable(enabled = ready) { onPasteCode(code) }
                            .padding(vertical = 12.dp),
                        contentAlignment = Alignment.Center,
                    ) { Text("Use this code", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold) }
                }
            }

            if (phone.isNotBlank() && scanned == null) {
                Spacer(Modifier.height(12.dp))
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color.White).clickable { onLookup(phone) }.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Filled.Search, null, tint = Blue)
                    Spacer(Modifier.width(12.dp))
                    Text("Look up this number on the directory", color = Blue, fontSize = 16.sp)
                }
            }

            if (scanned != null && editing == null) {
                Spacer(Modifier.height(16.dp))
                LinkedCard()
            }
        }
    }
}

private data class Country(val flag: String, val name: String, val dial: String)

private val COUNTRIES = listOf(
    Country("🇰🇭", "Cambodia", "855"),
    Country("🇺🇸", "United States", "1"),
    Country("🇬🇧", "United Kingdom", "44"),
    Country("🇻🇳", "Vietnam", "84"),
    Country("🇹🇭", "Thailand", "66"),
    Country("🇸🇬", "Singapore", "65"),
    Country("🇮🇳", "India", "91"),
    Country("🇦🇺", "Australia", "61"),
    Country("🇯🇵", "Japan", "81"),
    Country("🇨🇳", "China", "86"),
)

@Composable
private fun FormField(
    placeholder: String,
    value: String,
    keyboardType: KeyboardType = KeyboardType.Text,
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        placeholder = { Text(placeholder, color = Sub) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
        shape = RoundedCornerShape(12.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = Blue,
            unfocusedBorderColor = Hair,
            focusedContainerColor = Color.White,
            unfocusedContainerColor = Color.White,
            cursorColor = Blue,
            focusedTextColor = Ink,
            unfocusedTextColor = Ink,
        ),
        modifier = Modifier.fillMaxWidth(),
    )
}

// ────────────────────────────── conversation ────────────────────────────────
@Composable
private fun ConversationScreen(
    chat: Chat,
    myDeviceSeed: String,
    myDevicePub: String,
    myIdentitySeed: String,
    myCard: String,
    store: Store,
    groups: GroupStore,
    /** The device key a group member's copy is sealed to. */
    keyFor: (GroupMember) -> String = { it.devicePub },
    onGroupInfo: () -> Unit = {},
    /**
     * An admin changed the group's circles (Circles.kt): the new list, what was done ("added the
     * circle …"), and new circle pictures by hash.
     */
    onCircles: (Group, List<GroupCircle>, String, Map<String, ByteArray>) -> Unit = { _, _, _, _ -> },
    /** A saved person's chat: tap their name for their contact (Edit contact). */
    onContactInfo: () -> Unit = {},
    onGoLive: () -> Unit = {},
    onWatchLive: (LiveInvite) -> Unit = {},
    /** Open another chat (Reply privately, Message <name>, Forward: Respond.kt). */
    onOpenChat: (Chat) -> Unit = {},
    /** Ring this contact: a voice call (false) or a video call (true). Calls.kt */
    onCall: (Boolean) -> Unit = {},
    onBack: () -> Unit,
) {
    SystemBars(Color.White, darkIcons = true)
    BackHandler(onBack = onBack)

    // A group chat (Groups.kt): `chat.identityPub` is its transcript key "g:<id>".
    val isGroup = chat.group.isNotBlank()
    var group by remember { mutableStateOf(if (isGroup) groups.get(chat.group) else null) }
    // A "real" conversation is linked to a contact's device key or is a group (vs. the demo threads).
    val real = chat.devicePub.isNotBlank() || isGroup
    /** A group I have left or was removed from: no message box, no going live to it. */
    val leftGroup = isGroup && (group == null || group?.gone == true)
    // My own inbox tag: every message sealed TO me lands here, and I poll it to receive.
    val myTag = remember(myDevicePub) {
        if (myDevicePub.isBlank()) ""
        else runCatching { JSONObject(SealCore.mailboxTag(myDevicePub)).optString("mailbox_tag") }.getOrDefault("")
    }
    /** My own identity key, read out of my contact card — the receipt has to say who read the
     *  message so the sender can find the right transcript to tick. */
    val myIdentityPub = remember(myCard) {
        runCatching { JSONObject(SealCore.parseCard(myCard)).optString("identity_pub") }.getOrDefault("")
    }
    val seen = remember { mutableSetOf<String>() }
    /** How many times each seal has been tried and failed to open.
     *
     *  A seal that cannot be opened — sealed to a device key we no longer hold, ciphertext we
     *  can never decrypt — used to be retried on EVERY poll forever, because only a successful
     *  open marks a seal `seen`. Each retry costs ~15 HTTP calls (shares, anchor, proof), so a
     *  handful of dead seals at the front of the mailbox consumed every cycle and newly arrived
     *  messages were never reached. The inbox looked frozen while the app was in fact busy.
     *
     *  So: give up after [MAX_OPEN_ATTEMPTS]. Timelocked and still-gathering seals are NOT
     *  counted here — those `continue` earlier and must keep retrying until their window opens. */
    val openFailures = remember { mutableMapOf<String, Int>() }
    val verifiedAnchors = remember { mutableMapOf<String, Long>() }
    val anchorRetries = remember { mutableMapOf<String, AnchorRetry>() }
    val ctx = LocalContext.current
    val messages = remember {
        mutableStateListOf<Msg>().apply {
            if (real) {
                // seed `seen` with every opened-seal id so the poll never re-opens them.
                val stored = store.inbox(myTag)
                for (i in 0 until stored.length()) seen.add(stored.getJSONObject(i).optString("id"))
                // Gone since last time: view-once messages seen, and ones whose time ran out.
                store.dropBurnt(chat.identityPub).forEach { runCatching { java.io.File(it).delete() } }
                // restore the durable transcript for THIS peer (both directions, in order).
                val t = store.thread(chat.identityPub)
                // a reply quoting a message deleted for everyone says so, not what it said (Edits.kt)
                val gone = deletedTargets(t)
                val live = if (gone.isEmpty()) emptyList() else pinTargets(t, chat.identityPub, myIdentityPub)
                for (i in 0 until t.length()) {
                    val o = t.getJSONObject(i)
                    val media = o.optString("media")
                    val deleted = o.optBoolean("deleted")
                    // a reply's (or forward's) head comes off for showing (Respond.kt)
                    val (head0, body0) = if (media.isBlank() && !o.optBoolean("sys") && !deleted) ReplyMark.split(o.optString("text")) else null to o.optString("text")
                    val head = head0?.let { h -> if (quotesDeleted(h.ref, live, gone)) h.copy(snippet = DELETED_QUOTE, kind = "") else h }
                    // edited (Edits.kt): "Edited" by the time
                    val edited = !deleted && o.has("edited_at")
                    val body = body0
                    add(
                        Msg(
                            // the transcript keeps epoch millis, so rebuild the clock from it —
                            // this used to restore as "" and every reopened message lost its time
                            System.nanoTime() + i, body, o.optBoolean("incoming"),
                            clockLabel(o.optLong("ts")),
                            kind = when {
                                media.isBlank() -> Kind.TEXT
                                o.optBoolean("file") || isFileMime(o.optString("mime")) -> Kind.FILE
                                else -> Kind.IMAGE
                            },
                            state = State.OPENED,
                            mediaPath = media, mediaMime = o.optString("mime"),
                            mediaSize = java.io.File(media).length(),
                            destroyAt = o.optLong("destroy_at"),
                            // carry the persisted read state and seal id so ticks survive a
                            // reopen, and a receipt arriving later can still find the message
                            read = o.optBoolean("read"),
                            sealId = o.optString("id"),
                            from = if (o.has("from")) o.optString("from_name").ifBlank { "Someone" } else "",
                            sys = o.optBoolean("sys"),
                            burnAfter = o.optLong("burn_after"),
                            quote = head,
                            fromId = if (o.optBoolean("incoming")) o.optString("from") else "",
                            at = o.optLong("ts"), edited = edited, deleted = deleted,
                            // one of mine set to open later still says so after a reopen, until it opens
                            revealAt = if (o.optBoolean("incoming")) 0L else o.optLong("at").takeIf { it > System.currentTimeMillis() / 1000 } ?: 0L,
                            section = o.optString("sec"), postKey = o.optString("ak"),
                            opensAt = o.optLong("at"), forSection = o.optString("f"),
                        )
                    )
                }
            }
        }
    }
    var draft by remember { mutableStateOf("") }
    var fastMode by remember { mutableStateOf(false) }
    // The clock in the message box (TimedMessage.kt): opens later or self-destruct, for the NEXT
    // message only, and whether its panel is up.
    var timed by remember { mutableStateOf(TimedState()) }
    var timerOpen by remember { mutableStateOf(false) }
    /** The chat's folder: every photo, video and file in it (ChatFiles.kt). */
    var showFiles by remember { mutableStateOf(false) }
    /** A photo from the folder, full screen over everything. */
    var viewingFile by remember { mutableStateOf<ChatFile?>(null) }
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val polling = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    val nowSecs = rememberNowSeconds() // drives reveal countdowns and destroy deadlines
    // Pinned messages (Pins.kt): this chat's pins, the message being asked about, the one just gone to.
    var pins by remember(chat.identityPub) { mutableStateOf(if (real) store.pins(chat.identityPub) else emptyList()) }
    var menuFor by remember { mutableStateOf<Long?>(null) }
    var pinAsk by remember { mutableStateOf<Msg?>(null) }
    // Answering a message (Respond.kt): this chat's reactions, the message being replied to, and
    // the message whose full reaction list, reactors or forward picker is up.
    var reactions by remember(chat.identityPub) { mutableStateOf(if (real) store.reactions(chat.identityPub) else emptyList()) }
    var replyTo by remember { mutableStateOf<ReplyHead?>(null) }
    var moreFor by remember { mutableStateOf<Msg?>(null) }
    var reactorsFor by remember { mutableStateOf<Msg?>(null) }
    var forwardFor by remember { mutableStateOf<Msg?>(null) }
    var focusTick by remember { mutableIntStateOf(0) }
    // Editing one of my messages, and the message whose "Delete message?" is up (Edits.kt);
    // changeTick: a message here was edited or deleted (the chat's folder reads again).
    var editing by remember { mutableStateOf<Msg?>(null) }
    var deleteAsk by remember { mutableStateOf<Msg?>(null) }
    var changeTick by remember { mutableIntStateOf(0) }
    // Circles (Circles.kt, groups only): the one shown, when I last looked in each, and an admin's
    // new circle and the circle held to change (picture, name, Hide or Remove).
    var circle by remember { mutableStateOf(CIRCLE_CHAT) }
    var circleSeen by remember { mutableStateOf(if (isGroup) store.circleSeen(chat.identityPub) else emptyMap()) }
    var circleNew by remember { mutableStateOf(false) }
    var circleEdit by remember { mutableStateOf<String?>(null) }
    val amAdmin = group?.isAdmin(myIdentityPub) == true
    /** Where I can write in the circle shown: Chat, or (admins) Announcements, Upcoming and the added ones. */
    val canPostHere = !isGroup || circle == CIRCLE_CHAT || (amAdmin && circle != CIRCLE_PINS && circle != CIRCLE_FILES)

    /** The circle a post written here goes to: Announcements (from Upcoming too), an added circle, or none. */
    fun postSection(): String = when (circle) {
        CIRCLE_CHAT, CIRCLE_PINS, CIRCLE_FILES -> ""
        SEC_SOON -> SEC_ANN
        else -> circle
    }

    /** Upcoming is for posts set to open later: without a time, the clock comes up to choose one. */
    fun needsOpenTime(rv: Long): Boolean {
        if (!isGroup || circle != SEC_SOON || rv > 0L) return false
        timed = TimedState()
        timerOpen = true
        android.widget.Toast.makeText(ctx, "Choose when it opens", android.widget.Toast.LENGTH_SHORT).show()
        return true
    }

    /** A post to [sec] (key [key]) opens at [at]: everyone sees it coming, in Upcoming, now. */
    suspend fun sendSoonNotice(g: Group, sec: String, key: String, at: Long) {
        if (sec.isEmpty() || at <= 0L) return
        runCatching {
            groupSendText(
                g, myIdentityPub, myIdentitySeed, myCard, "msg", soonNoticeText(sec, g, at, System.currentTimeMillis() / 1000),
                keyFor = keyFor, section = SEC_SOON, key = key, at = at, forSection = sec,
            )
        }
    }

    /** An admin adds, changes, hides or removes a circle: everyone in the group gets the new row. */
    fun changeCircles(next: List<GroupCircle>, what: String, photos: Map<String, ByteArray> = emptyMap()) {
        val g = group ?: return
        if (!g.isAdmin(myIdentityPub) || g.gone) return
        onCircles(g, next, what, photos)
        group = groups.get(chat.group)
        messages.add(Msg(System.nanoTime(), "You $what", false, now(), state = State.OPENED, sys = true))
    }

    /** Edits and deletes (Edits.kt) onto the messages on screen, as the store has them now. */
    fun syncChanges() {
        if (!real) return
        val t = store.thread(chat.identityPub)
        val byId = HashMap<String, JSONObject>(t.length())
        for (i in 0 until t.length()) t.optJSONObject(i)?.let { o -> o.optString("id").takeIf { it.isNotBlank() }?.let { byId[it] = o } }
        var changed = false
        var lastChanged = false
        for (i in messages.indices) {
            val m = messages[i]
            if (m.sealId.isBlank()) continue
            val upd = m.asStored(byId[m.sealId])
            if (upd != m) { messages[i] = upd; changed = true; if (i == messages.lastIndex) lastChanged = true }
            if (upd.deleted && editing?.id == m.id) { editing = null; draft = "" }
        }
        // a reply quoting a message now deleted says so, not what it said
        val gone = deletedTargets(t)
        if (gone.isNotEmpty()) {
            val live = pinTargets(t, chat.identityPub, myIdentityPub)
            for (i in messages.indices) {
                val q = messages[i].quote ?: continue
                if (q.snippet != DELETED_QUOTE && quotesDeleted(q.ref, live, gone)) {
                    messages[i] = messages[i].copy(quote = q.copy(snippet = DELETED_QUOTE, kind = ""))
                    changed = true
                }
            }
        }
        if (changed) {
            pins = store.pins(chat.identityPub)
            reactions = store.reactions(chat.identityPub)
            changeTick++
        }
        // the newest message grew or shrank: keep it whole in view for someone reading at the bottom
        if (lastChanged) scope.launch {
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: return@launch
            if (lastVisible >= messages.size - 1) listState.animateScrollToItem(messages.size) // + the date chip first
        }
    }

    /**
     * Change the bubble [id] (Msg.id), found by its id rather than its place in the list: a message
     * above it may have gone meanwhile (deleted, burnt), and a place kept from before would then be
     * another message's, or past the end.
     */
    fun updateMsg(id: Long, change: (Msg) -> Msg) {
        val i = messages.indexOfFirst { it.id == id }
        if (i >= 0) messages[i] = change(messages[i])
    }
    var flash by remember { mutableStateOf("") }
    var pinShown by remember { mutableIntStateOf(0) }
    val clipboard = LocalClipboardManager.current
    // A picked photo/video waiting in the composer. It is NOT sent until the user taps send,
    // so a caption can be typed alongside it.
    var pending by remember { mutableStateOf<android.net.Uri?>(null) }
    // "Full size" stages exactly like Photos does but skips the resize on the way out.
    var pendingOriginal by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { if (messages.isNotEmpty()) listState.scrollToItem(messages.lastIndex) }
    // Open = seen: the chat list's unread count for this chat goes to zero.
    DisposableEffect(chat.identityPub) {
        if (real) store.markThreadSeen(chat.identityPub)
        onDispose {
            if (real) {
                store.markThreadSeen(chat.identityPub)
                // View once: seen, and now the chat is left — gone, on this phone.
                store.dropBurnt(chat.identityPub).forEach { runCatching { java.io.File(it).delete() } }
            }
        }
    }

    // Opening the chat acknowledges everything in it — WhatsApp's semantics, and the fix for
    // "the tick never turns blue if the app was closed when the message arrived".
    //
    // A message that lands while the app is shut is opened and stored by the CHAT-LIST poll on
    // next launch. That poll deliberately sends no receipt (arriving on the device is not the
    // same as being seen), and by the time the user opens the chat the seal is already in `seen`,
    // so the conversation poll skips it and no receipt was ever sent. Sweeping the stored
    // transcript here catches exactly those, and `hasReceipted` keeps it to once per seal.
    LaunchedEffect(chat.identityPub, real) {
        if (!real || chat.devicePub.isBlank() || myIdentityPub.isBlank()) return@LaunchedEffect
        val pending = store.incomingSealIds(chat.identityPub).filterNot { store.hasReceipted(it) }
        if (pending.isEmpty()) return@LaunchedEffect
        withContext(Dispatchers.IO) { sendReadReceipts(chat.devicePub, pending, myIdentityPub) }
        store.markReceipted(pending)
    }

    // Poll my inbox: fetch delivered ciphertext, collect released shares, open, show. One at a time.
    suspend fun poll() {
        if (!real || myTag.isBlank()) return
        if (!polling.compareAndSet(false, true)) return
        try {
            val items = withContext(Dispatchers.IO) { fetchInboxAll(myTag, myDevicePub) }
            android.util.Log.i("SealPoll", "poll: ${items.size} items in mailbox, seen=${seen.size}, onScreen=${messages.size}")
            // (The chain slot used to be read once per pass and handed to the open calls. It is
            // no longer passed — a slot behind the seal's finality floor made the open fail
            // outright — so the read is dropped rather than left as dead work.)
            for (item in items) {
                val sealId = item.optString("seal_id")
                // A read receipt from the peer: mark OUR sent message read, on screen and on
                // disk. Handled before the bundle check, which would otherwise skip it silently.
                item.optJSONObject("receipt")?.let { rc ->
                    if (sealId in seen) return@let
                    seen.add(sealId)
                    val readSeal = rc.optString("read_seal")
                    if (readSeal.isNotBlank()) {
                        store.markThreadRead(rc.optString("by"), readSeal)
                        messages.indexOfFirst { it.sealId == readSeal && !it.incoming }.takeIf { it >= 0 }?.let {
                            val m0 = messages[it]
                            // Self-destruct after opening: they've opened it, so my copy's countdown starts.
                            val dz = if (m0.burnAfter != 0L && m0.destroyAt == 0L) burnDeadline(m0.burnAfter, System.currentTimeMillis() / 1000) else m0.destroyAt
                            messages[it] = m0.copy(read = true, destroyAt = dz)
                        }
                    }
                }
                if (item.has("receipt")) continue
                // "A video is on its way": start pulling its locked pieces down now.
                if (item.has("prefetch")) {
                    Prefetch.consider(
                        ctx, item, myDevicePub,
                        loadContacts(store).map { it.identityPub }.toSet(),
                    ) { it in seen }
                    continue
                }
                if (item.has("meet")) {
                    MeetInvites.consider(item) // a meeting invite: Meet.kt
                    continue
                }
                if (item.has("live")) {
                    LiveInvites.consider(item) // a friend went live: Live.kt
                    continue
                }
                val bundle = item.optJSONObject("bundle") ?: continue
                if (sealId.isBlank() || sealId in seen) continue
                val retry = anchorRetries[sealId]
                if (retry != null && System.currentTimeMillis() < retry.retryAtMillis) continue
                android.util.Log.i("SealPoll", "processing ${sealId.take(12)}")
                val anchorSlot = verifiedAnchors[sealId]
                    ?: withContext(Dispatchers.IO) { verifiedAnchorSlot(sealId, bundle.toString(), item.optJSONObject("anchor_proof")?.toString()) }
                // No plaintext path runs until this device independently verifies the finalized
                // transaction that committed the batch root containing this exact leaf.
                if (anchorSlot < 0) {
                    seen.add(sealId)
                    android.util.Log.w("SealPoll", "rejecting ${sealId.take(12)}: invalid chain anchor")
                    continue
                }
                if (anchorSlot == 0L) {
                    anchorRetries[sealId] = nextAnchorRetry(retry, sealId)
                    continue // not finalized/provable yet; retry with bounded backoff
                }
                verifiedAnchors[sealId] = anchorSlot
                anchorRetries.remove(sealId)

                // A timelock is part of the signed, now chain-verified leaf. Show it immediately
                // instead of repeatedly asking gateways for shares they are required to withhold.
                val revealAtSigned = signedRevealAt(bundle)
                if (revealAtSigned > System.currentTimeMillis() / 1000L) {
                    val sender = bundle.optString("sender_id_pub")
                    if (sender == chat.identityPub && messages.none { it.lockedSealId == sealId }) {
                        val media = bundle.optJSONObject("signed_leaf")
                            ?.optJSONObject("leaf")
                            ?.optString("content_type") == "Media"
                        messages.add(
                            Msg(
                                System.nanoTime(), if (media) "Photo" else "Message", true, now(),
                                kind = if (media) Kind.IMAGE else Kind.TEXT,
                                state = State.LOCKED, revealAt = revealAtSigned, lockedSealId = sealId,
                            )
                        )
                        listState.animateScrollToItem(messages.lastIndex)
                    }
                    continue
                }
                val shares = withContext(Dispatchers.IO) { collectShares(sealId, bundle) }

                // Media arrives as a manifest, not as bytes: open the manifest, pull the
                // chunks the relay is holding, then decrypt and reassemble locally.
                if (bundle.optJSONObject("signed_leaf")?.optJSONObject("leaf")?.optString("content_type") == "Media") {
                    // Time-locked? Show a locked placeholder with a countdown rather than
                    // nothing at all, and keep polling — it opens by itself at revealAt.
                    val gate = withContext(Dispatchers.IO) {
                        // no currentSlot — same reason as the text path below: a lagging chain
                        // slot makes this refuse a photo the chat-list poll would open fine.
                        runCatching { JSONObject(SealCore.openMediaInfo(myDeviceSeed, bundle.toString(), shares, "")) }.getOrNull()
                    }
                    if (gate != null && !gate.optBoolean("ok")) {
                        when (gate.optString("reason")) {
                            "destroyed" -> { seen.add(sealId); continue } // gone before it was ever opened
                            "locked" -> {
                                val revealAt = gate.optLong("reveal_at")
                                val sender = bundle.optString("sender_id_pub")
                                if (sender == chat.identityPub && messages.none { it.lockedSealId == sealId }) {
                                    messages.add(
                                        Msg(
                                            System.nanoTime(), "Photo", true, now(), kind = Kind.IMAGE,
                                            state = State.LOCKED, revealAt = revealAt, lockedSealId = sealId,
                                        )
                                    )
                                    listState.animateScrollToItem(messages.lastIndex)
                                }
                                continue // NOT marked seen: the next poll opens it once the window does
                            }
                        }
                    }
                    val got = withContext(Dispatchers.IO) {
                        receiveMedia(ctx, myDeviceSeed, sealId, bundle.toString(), shares, 0L)
                    }
                    // Was this photo sitting behind a countdown a moment ago? Has to be read
                    // BEFORE the placeholder is dropped, and it is what earns the reveal halo.
                    val cameOutOfLock = got != null && messages.any { it.lockedSealId == sealId }
                    if (got != null) InboxSync.stopTyping(bundle.optString("sender_id_pub"))
                    if (got != null) {
                        // replace the locked placeholder, if one is on screen
                        messages.indexOfFirst { it.lockedSealId == sealId }.takeIf { it >= 0 }?.let { messages.removeAt(it) }
                    }
                    if (got != null) {
                        seen.add(sealId)
                        val sender = bundle.optString("sender_id_pub")
                        // A group's photo carries the group in front of its caption (Groups.kt).
                        val r = routeIncoming(groups, store, myIdentityPub, sender, cardNameOf(bundle), got.caption)
                        if (r == null) {
                            runCatching { java.io.File(got.path).delete() }
                            continue
                        }
                        // A photo we have opened and are about to show counts as read too — the
                        // text path already reported back, media did not, so a photo's R never
                        // turned blue however long the recipient looked at it. Only to the person
                        // whose chat this is: a receipt names a seal only they sent.
                        if (r.group == null && sender == chat.identityPub && !store.hasReceipted(sealId)) {
                            withContext(Dispatchers.IO) {
                                sendReadReceipts(chat.devicePub, listOf(sealId), myIdentityPub)
                            }
                            store.markReceipted(listOf(sealId))
                        }
                        // A document bubble shows the sender's filename, which travels packed in
                        // front of the caption. Decided by the sender's declared kind, so a photo
                        // sent deliberately as a document stays a document here.
                        val asFile = got.kind == "file" || isFileMime(got.mime)
                        val label =
                            if (asFile) splitFileCaption(r.text).first
                            else r.text.ifBlank { if (got.mime.startsWith("video")) "Video" else "Photo" }
                        // carry the destroy deadline across: the recipient's copy must burn too,
                        // otherwise a "self-destruct" only ever removed the sender's side.
                        val dz = bundle.optLong("destroy_at")
                        // persist once …
                        if (store.addInbox(myTag, sealId, keptText(label, r.burnAfter, dz), r.key)) {
                            store.addThreadMsg(
                                r.key, sealId, label, true, media = got.path, mime = got.mime, destroyAt = dz, asFile = asFile,
                                from = r.from, fromName = r.fromName, burnAfter = r.burnAfter,
                                section = r.section, postKey = r.postKey,
                            )
                        }
                        // … and append to the open conversation independently of that dedup, or a
                        // photo that the chat-list poll persisted first never shows up live.
                        if (r.key == chat.identityPub && messages.none { it.sealId == sealId }) {
                            r.group?.let { group = it }
                            messages.add(
                                Msg(
                                    System.nanoTime(), label, true, now(),
                                    kind = if (asFile) Kind.FILE else Kind.IMAGE,
                                    state = State.OPENED, mediaPath = got.path, mediaMime = got.mime,
                                    mediaSize = java.io.File(got.path).length(),
                                    destroyAt = dz, sealId = sealId, justRevealed = cameOutOfLock,
                                    from = if (r.group != null) r.fromName else "", burnAfter = r.burnAfter,
                                    fromId = if (r.group != null) r.from else "",
                                    section = r.section, postKey = r.postKey,
                                ).asStored(store.threadMsg(r.key, sealId)), // an edit or delete that was waiting for it (Edits.kt)
                            )
                            store.markThreadSeen(chat.identityPub)
                            listState.animateScrollToItem(messages.lastIndex)
                        }
                    }
                    // Media that did NOT open this round. A timelocked item returned "locked"
                    // above and already `continue`d, so reaching here with got == null means the
                    // open genuinely failed (chunks missing, or ciphertext we can never decrypt).
                    // Count it and give up eventually — otherwise one dead photo is retried on
                    // every poll forever and starves the loop, which is exactly what jammed the
                    // inbox: a single undecryptable media seal consumed every cycle.
                    // `gate` above already told us WHY; only count reasons that can never clear.
                    // A photo still gathering chunks or shares must keep retrying.
                    if (got == null) {
                        val why = gate?.optString("reason") ?: "no result"
                        if (isPermanentOpenFailure(why)) {
                            val n = (openFailures[sealId] ?: 0) + 1
                            openFailures[sealId] = n
                            if (n >= MAX_OPEN_ATTEMPTS) {
                                seen.add(sealId)
                                android.util.Log.w("SealPoll", "giving up on media ${sealId.take(12)} after $n: $why")
                            }
                        }
                    }
                    continue // still gathering chunks → retry on the next poll
                }

                val opened = runCatching {
                    // NOTE: no currentSlot, deliberately — matching the chat-list poll above.
                    // Passing a slot makes the core enforce the seal's finality floor against
                    // THAT slot. Whenever chain finality lags (it routinely runs a minute or
                    // more behind), the slot we just read is older than the floor, so the open
                    // is refused — while the chat-list poll, which passes no slot, opens the
                    // same message happily. Since that poll is paused while a chat is open, the
                    // message only appeared after leaving the chat and coming back.
                    // The gateways withholding shares are the primary release gate (see the FFI
                    // "defense-in-depth" note), so the two paths agreeing matters more here than
                    // one of them being selectively stricter.
                    withContext(Dispatchers.IO) { JSONObject(SealCore.openReceived(myDeviceSeed, bundle.toString(), shares)) }
                }.getOrNull()
                if (opened != null && opened.optBoolean("ok")) {
                    seen.add(sealId)
                    val sender = bundle.optString("sender_id_pub") // sender's stable identity_pub
                    // A group message goes to the group's transcript, without its envelope.
                    val r = routeIncoming(groups, store, myIdentityPub, sender, cardNameOf(bundle), opened.optString("plaintext"))
                        ?: continue
                    // a pin or unpin (Pins.kt): onto the chat's pins, not a message
                    val pinOp = PinMark.parse(r.text)
                    if (pinOp != null) {
                        val who = r.fromName.ifBlank { knownName(store, sender, cardNameOf(bundle).ifBlank { "Someone" }) }
                        val line = if (store.addInbox(myTag, sealId, "", r.key)) {
                            applyPinOp(store, r.key, pinOp, sender, myIdentityPub, who, "pin-$sealId")
                        } else null
                        if (r.key == chat.identityPub) {
                            pins = store.pins(chat.identityPub)
                            if (line != null) messages.add(Msg(System.nanoTime(), line, false, now(), state = State.OPENED, sys = true))
                        }
                        continue
                    }
                    // a reaction (Respond.kt): onto the chat's reactions, not a message
                    val reactOp = ReactMark.parse(r.text)
                    if (reactOp != null) {
                        if (store.addInbox(myTag, sealId, "", r.key)) applyReactOp(store, r.key, reactOp, sender, myIdentityPub)
                        if (r.key == chat.identityPub) reactions = store.reactions(chat.identityPub)
                        continue
                    }
                    // an edit or a delete for everyone (Edits.kt): onto the message it names, not a message
                    val changeOp = ChangeMark.parse(r.text)
                    if (changeOp != null) {
                        if (store.addInbox(myTag, sealId, "", r.key)) applyChangeOp(store, r.key, changeOp, sender, myIdentityPub)
                        if (r.key == chat.identityPub) syncChanges()
                        continue
                    }
                    val text = r.text
                    InboxSync.stopTyping(sender) // their message is here: no longer "typing…"
                    // Carry the destroy deadline across, exactly as the media path above does.
                    // Without this the recipient's copy of a self-destructing TEXT message lands
                    // with destroyAt = 0 and never burns — the countdown only ever ran on the
                    // sender's side, so "self-destruct" silently did nothing for text.
                    val dz = bundle.optLong("destroy_at")
                    // dedup on the opened seal, persist to the sender's transcript, show if it's THIS chat.
                    // Persist once (addInbox is a one-shot dedup) …
                    if (store.addInbox(myTag, sealId, keptText(text, r.burnAfter, dz), r.key)) {
                        store.addThreadMsg(
                            r.key, sealId, text, true, destroyAt = dz, from = r.from, fromName = r.fromName, sys = r.sys, burnAfter = r.burnAfter,
                            section = r.section, postKey = r.postKey, opensAt = r.opensAt, forSection = r.forSection,
                        )
                    }
                    // … but decide the on-screen append SEPARATELY. The chat-list poll and this
                    // conversation poll both run, and if the list one persists the message first
                    // it eats the dedup — so gating the UI on addInbox() meant the bubble never
                    // appeared until the user left the chat and came back.
                    android.util.Log.i(
                        "SealPoll",
                        "opened ${sealId.take(12)} sender=${sender.take(12)} chatPeer=${chat.identityPub.take(12)} match=${sender == chat.identityPub}"
                    )
                    // We have opened and are about to display it — tell the sender (blue ticks).
                    // Only from the conversation poll: this is the path that runs while the chat
                    // is on screen, so a receipt means "seen", not merely "reached the device".
                    // Only for THIS chat's person: anyone else's is sent when their chat opens.
                    if (r.group == null && sender == chat.identityPub && !store.hasReceipted(sealId)) {
                        withContext(Dispatchers.IO) {
                            sendReadReceipts(chat.devicePub, listOf(sealId), myIdentityPub)
                        }
                        store.markReceipted(listOf(sealId))
                    }
                    // a timelocked text put a sealed placeholder on screen — swap it for the real
                    // message now the window has opened, rather than leaving both.
                    messages.indexOfFirst { it.lockedSealId == sealId }.takeIf { it >= 0 }?.let { messages.removeAt(it) }
                    if (r.key == chat.identityPub && messages.none { it.sealId == sealId }) {
                        r.group?.let { group = it }
                        val (head, body) = if (r.sys) null to text else ReplyMark.split(text)
                        messages.add(
                            Msg(
                                System.nanoTime(), body, true, now(), state = State.OPENED, destroyAt = dz, sealId = sealId,
                                from = if (r.group != null && !r.sys) r.fromName else "", sys = r.sys, burnAfter = r.burnAfter,
                                quote = head, fromId = if (r.group != null && !r.sys) r.from else "",
                                section = r.section, postKey = r.postKey, opensAt = r.opensAt, forSection = r.forSection,
                            ).asStored(store.threadMsg(r.key, sealId)), // an edit or delete that was waiting for it (Edits.kt)
                        )
                        store.markThreadSeen(chat.identityPub)
                        listState.animateScrollToItem(messages.lastIndex)
                        android.util.Log.i("SealPoll", "APPENDED to open conversation")
                    }
                } else if (opened?.optString("reason") == "destroyed") {
                    seen.add(sealId) // self-destructed before it was opened → stop retrying, never shows
                } else if (opened?.optString("reason") == "locked") {
                    // Timelocked text: show the same sealed card a locked photo gets, so the
                    // recipient sees SOMETHING is waiting and when it opens. Previously a
                    // timed-reveal text rendered nothing at all until the window passed, so it
                    // looked like the message had simply never arrived.
                    // NOT marked seen — the next poll opens it once the window does.
                    val rv = opened.optLong("reveal_at")
                    val sender = bundle.optString("sender_id_pub")
                    if (sender == chat.identityPub && messages.none { it.lockedSealId == sealId }) {
                        messages.add(
                            Msg(
                                System.nanoTime(), "Message", true, now(),
                                state = State.LOCKED, revealAt = rv, lockedSealId = sealId,
                            )
                        )
                        listState.animateScrollToItem(messages.lastIndex)
                    }
                } else {
                    val why = opened?.optString("reason") ?: "no result"
                    android.util.Log.i("SealPoll", "not opened ${sealId.take(12)}: $why")
                    if (isPermanentOpenFailure(why)) {
                        // Genuinely unopenable — count it and stop after a few. Otherwise one
                        // undecryptable seal is retried every poll forever and starves the loop.
                        val n = (openFailures[sealId] ?: 0) + 1
                        openFailures[sealId] = n
                        if (n >= MAX_OPEN_ATTEMPTS) {
                            seen.add(sealId)
                            android.util.Log.w("SealPoll", "giving up on ${sealId.take(12)} after $n: $why")
                        }
                    }
                    // else: waiting on the timelock, on shares, or on finality — all transient.
                    // Never count those; the message is fine and will open once the gate clears.
                }
                // timelocked ("locked") or shares still gathering → leave unseen; it opens when the window does
            }
        } finally {
            polling.set(false)
        }
    }

    // live receive: poll every 1.5 s while the conversation is open, every 0.4 s while the
    // other person is typing to us (their message is about to land)
    LaunchedEffect(myTag, real) {
        if (real && myTag.isNotBlank()) while (true) {
            poll()
            delay(if (InboxSync.isHot(chat.identityPub)) HOT_POLL_MS else CONVERSATION_POLL_MILLIS)
        }
    }

    // ── Send-before-Send (FastMedia.kt) ──
    // A staged video starts going out the moment it is picked, or while it is being recorded:
    // its encrypted pieces upload, and the recipient's phone pulls them down, before Send.
    // Send then only seals what is already on its way.
    var pendingPre by remember { mutableStateOf<PreSend?>(null) }
    // whether `pendingPre` was made full size; flipping "Full size" afterwards rebuilds it at Send
    var stagedOriginal by remember { mutableStateOf(false) }
    var recordingPre by remember { mutableStateOf<PreSend?>(null) }
    var showCamera by remember { mutableStateOf(false) }
    var discardRecording by remember { mutableStateOf(false) }
    DisposableEffect(Unit) {
        onDispose {
            // Leaving the chat abandons whatever was staged but never sent.
            pendingPre?.cancel()
            recordingPre?.cancel()
        }
    }

    fun newPreSend(): PreSend = PreSend(ctx, chat.devicePub, myIdentitySeed).start()

    /** Resize a photo (unless full size) and hand it to [pre], off the main thread. */
    fun feedPhoto(pre: PreSend, uri: android.net.Uri, mime: String, original: Boolean) {
        scope.launch(Dispatchers.IO) {
            val src = cacheFromUri(ctx, uri, "pick-${System.nanoTime()}")
            if (src == null) {
                pre.sourceFailed("unreadable")
                return@launch
            }
            // `body` is what gets sealed, previewed and kept, so both ends hold the same picture.
            val shrunk = if (original) null else compressForSend(ctx, src, false)
            if (shrunk != null) {
                src.delete()
                pre.attach(shrunk, "image/jpeg") // a re-encoded photo ships as JPEG
            } else {
                pre.attach(src, mime)
            }
            pre.sourceReady()
        }
    }

    /** Stage a picked photo/video in the composer. It starts going out right away, while the
     *  caption is typed: the other phone has the locked pieces before Send. */
    fun stageMedia(uri: android.net.Uri) {
        pendingPre?.cancel()
        pendingPre = null
        pending = uri
        stagedOriginal = pendingOriginal
        // A group's item is sent to each member at Send (groupShip), not ahead.
        if (!real || isGroup) return
        val mime = ctx.contentResolver.getType(uri).orEmpty()
        val pre = newPreSend()
        if (!pre.ok) return
        pendingPre = pre
        if (mime.startsWith("video")) VideoShrinker.feed(ctx, uri, pre, original = pendingOriginal)
        else feedPhoto(pre, uri, mime.ifBlank { "image/jpeg" }, pendingOriginal)
    }

    /**
     * Seal and ship one media item through a [PreSend] (which may already be uploading), with
     * a SEALING bubble until it is out. `retry` rebuilds the item from the untouched original
     * when shrinking a video failed.
     */
    fun shipMedia(
        pre: PreSend,
        label: String,
        bubble: Kind,
        sealKind: String,
        sealCaption: String,
        ext: String,
        asFile: Boolean,
        withPreview: Boolean,
        retry: (() -> PreSend?)? = null,
    ) {
        val fast = fastMode
        val rv = timed.revealAt(System.currentTimeMillis() / 1000); val burn = timed.burn
        messages.add(
            Msg(
                System.nanoTime(), label, false, now(), kind = bubble, state = State.SEALING,
                mode = if (fast) "FAST" else "STRICT", revealAt = rv, burnAfter = burn,
            )
        )
        val idx = messages.last().id
        timed = timed.cleared(); timerOpen = false
        // Self-destruct after opening travels sealed in front of the caption (TimedMessage.kt).
        val caption = BurnMark.wrap(burn, sealCaption)
        scope.launch {
            listState.animateScrollToItem(messages.lastIndex)
            var item = pre
            var result: Triple<String, String, Long>? = null
            for (attempt in 0..1) {
                val current = item
                result = withContext(Dispatchers.IO) {
                    val src = current.awaitSource() ?: return@withContext null
                    val slot = if (rv > 0) finalizedSlot() else 0L // only needed for a reveal floor
                    val preview = if (withPreview) buildPreview(ctx, src, sealKind == "video") else null
                    val size = src.length()
                    val sealed = current.finish(myCard, sealKind, caption, preview?.path ?: "", fast, rv, 0L, slot)
                    preview?.delete()
                    if (sealed == null) return@withContext null
                    val sid = sealed.optString("seal_id")
                    // keep OUR readable copy so the sent bubble can open it
                    val mediaDir = java.io.File(ctx.filesDir, "media").apply { mkdirs() }
                    val mine = java.io.File(mediaDir, "sent-$sid$ext")
                    Triple(if (current.keepSourceAs(mine)) mine.path else "", sid, size)
                }
                if (result != null || current.failure != "shrink" || retry == null) break
                item = retry() ?: break // shrinking failed: send the original instead
            }
            val r = result
            if (r != null) {
                updateMsg(idx) { it.copy(
                    state = State.OPENED, sealedFor = chat.name, mediaPath = r.first, mediaMime = item.mime,
                    mediaSize = r.third, sealId = r.second, read = false,
                ) }
                store.addThreadMsg(chat.identityPub, r.second, label, false, media = r.first, mime = item.mime, asFile = asFile, burnAfter = burn)
            } else {
                messages.removeAll { it.id == idx }
                val why = if (item.failure == "too_big") "$label is over the 512 MB limit for one item"
                else "Couldn't send $label — check the server"
                android.widget.Toast.makeText(ctx, why, android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    /**
     * Seal and send an arbitrary file, byte for byte — no resize, no re-encode.
     *
     * Goes out immediately rather than staging in the composer: there is no thumbnail to show
     * and nothing useful to caption. Its pieces upload several at a time, and the recipient's
     * phone starts pulling them down while the rest are still going up.
     */
    /**
     * A photo, video or file to everyone in the group. [feed] fills the first member's send (the
     * photo resizer, the video shrinker, or the file as it is); every other member's send then
     * takes the finished file. [retry] feeds it again from the untouched original when
     * shrinking a video failed.
     */
    fun groupShip(
        label: String,
        bubble: Kind,
        sealKind: String,
        caption: String,
        ext: String,
        asFile: Boolean,
        withPreview: Boolean,
        retry: ((PreSend) -> Unit)? = null,
        feed: (PreSend) -> Unit,
    ) {
        val g = group
        val to = g?.let { groupRecipients(it, myIdentityPub) }.orEmpty()
        if (g == null || g.gone || to.isEmpty()) {
            android.widget.Toast.makeText(
                ctx, if (g == null || g.gone) "You're no longer in this group" else "No one else is in this group yet",
                android.widget.Toast.LENGTH_SHORT,
            ).show()
            return
        }
        val fast = fastMode
        val rv = timed.revealAt(System.currentTimeMillis() / 1000); val burn = timed.burn
        if (needsOpenTime(rv)) return
        // a post to a circle (Circles.kt): admins only
        val sec = postSection()
        if (sec.isNotEmpty() && !g.isAdmin(myIdentityPub)) return
        val key = if (sec.isNotEmpty()) newPostKey() else ""
        messages.add(
            Msg(
                System.nanoTime(), label, false, now(), kind = bubble, state = State.SEALING,
                mode = if (fast) "FAST" else "STRICT", revealAt = rv, burnAfter = burn,
                section = sec, postKey = key,
            )
        )
        val idx = messages.last().id
        timed = timed.cleared(); timerOpen = false
        val sealCaption = BurnMark.wrap(burn, caption) // inside the group envelope, in front of the caption
        val first = to.first()
        scope.launch {
            listState.animateScrollToItem(messages.lastIndex)
            var pre = PreSend(ctx, keyFor(first), myIdentitySeed).start()
            feed(pre)
            var sent: Pair<java.io.File?, List<String>> = null to emptyList()
            for (attempt in 0..1) {
                val current = pre
                sent = withContext(Dispatchers.IO) {
                    val slot = if (rv > 0) finalizedSlot() else 0L // only needed for a reveal floor
                    groupSendMedia(
                        ctx, g, myIdentityPub, myIdentitySeed, myCard, first to current, sealKind, sealCaption,
                        makePreview = { f -> if (withPreview) buildPreview(ctx, f, sealKind == "video")?.path.orEmpty() else "" },
                        fast = fast, revealAt = rv, destroyAt = 0L, slot = slot, keyFor = keyFor,
                        section = sec, key = key,
                    )
                }
                if (sent.first != null || current.failure != "shrink" || retry == null) break
                pre = PreSend(ctx, keyFor(first), myIdentitySeed).start() // shrinking failed: the original
                retry(pre)
            }
            val (src, ids) = sent
            val mime = pre.mime
            val size = src?.length() ?: 0L
            val mine = withContext(Dispatchers.IO) {
                // keep OUR readable copy so the sent bubble can open it
                var path = ""
                if (src != null && ids.isNotEmpty()) {
                    val f = java.io.File(java.io.File(ctx.filesDir, "media").apply { mkdirs() }, "sent-${ids.first()}$ext")
                    if (runCatching { src.copyTo(f, overwrite = true) }.isSuccess) path = f.path
                }
                src?.delete()
                path
            }
            if (ids.isNotEmpty()) {
                updateMsg(idx) { it.copy(
                    state = State.OPENED, sealedFor = people(ids.size), mediaPath = mine, mediaMime = mime,
                    mediaSize = size, sealId = ids.first(), read = false,
                ) }
                store.addThreadMsg(
                    chat.identityPub, ids.first(), label, false, media = mine, mime = mime, asFile = asFile, burnAfter = burn,
                    section = sec, postKey = key, opensAt = rv,
                )
                sendSoonNotice(g, sec, key, rv) // set to open later: everyone sees it coming
                if (ids.size < to.size) {
                    android.widget.Toast.makeText(ctx, "$label went to ${ids.size} of ${to.size} people", android.widget.Toast.LENGTH_LONG).show()
                }
            } else {
                messages.removeAll { it.id == idx }
                val why = if (pre.failure == "too_big") "$label is over the 512 MB limit for one item"
                else "Couldn't send $label — check the server"
                android.widget.Toast.makeText(ctx, why, android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    fun sendFile(uri: android.net.Uri, asName: String = "", asMime: String = "") {
        if (!real) {
            android.widget.Toast.makeText(ctx, "Add this person as a contact first", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        // a forwarded file goes under its own name, not the name it is kept under here
        val mime = asMime.ifBlank { ctx.contentResolver.getType(uri) ?: "application/octet-stream" }
        val name = asName.ifBlank { displayName(ctx, uri) }
        val feedFile: (PreSend) -> Unit = { p ->
            scope.launch(Dispatchers.IO) {
                val src = cacheFromUri(ctx, uri, "doc-${System.nanoTime()}")
                when {
                    src == null -> p.sourceFailed("unreadable")
                    src.length() > MAX_STREAM_BYTES -> { src.delete(); p.sourceFailed("too_big") }
                    else -> { p.attach(src, mime); p.sourceReady() }
                }
            }
        }
        if (isGroup) {
            groupShip(name, Kind.FILE, "file", fileCaption(name, ""), "-$name", asFile = true, withPreview = false, feed = feedFile)
            return
        }
        val pre = newPreSend()
        scope.launch(Dispatchers.IO) {
            val src = cacheFromUri(ctx, uri, "doc-${System.nanoTime()}")
            when {
                src == null -> pre.sourceFailed("unreadable")
                // Refuse here rather than after the upload: the user deserves to know which
                // limit they hit.
                src.length() > MAX_STREAM_BYTES -> { src.delete(); pre.sourceFailed("too_big") }
                else -> { pre.attach(src, mime); pre.sourceReady() }
            }
        }
        shipMedia(pre, name, Kind.FILE, "file", fileCaption(name, ""), "-$name", asFile = true, withPreview = false)
    }

    /**
     * Seal and ship a photo or video. A staged video arrives with its [PreSend] already
     * uploading; anything else gets one here. Photos are resized first (see compressForSend),
     * videos shrunk to 720p (see VideoShrinker) unless "full size" was chosen.
     */
    fun sendMedia(uri: android.net.Uri, caption: String, original: Boolean = false, staged: PreSend? = null) {
        if (!real) {
            staged?.cancel()
            android.widget.Toast.makeText(ctx, "Add this person as a contact first", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val mime = ctx.contentResolver.getType(uri) ?: "image/jpeg"
        val isVideo = mime.startsWith("video")
        val label = caption.ifBlank { if (isVideo) "Video" else "Photo" }
        if (isGroup) {
            staged?.cancel()
            groupShip(
                label, Kind.IMAGE, if (isVideo) "video" else "image", caption,
                if (isVideo) ".mp4" else ".jpg", asFile = false, withPreview = true,
                retry = if (isVideo) ({ p -> VideoShrinker.sendAsIs(ctx, uri, p, mime) }) else null,
            ) { p -> if (isVideo) VideoShrinker.feed(ctx, uri, p, original) else feedPhoto(p, uri, mime, original) }
            return
        }
        val pre = staged ?: newPreSend().also { p ->
            if (isVideo) VideoShrinker.feed(ctx, uri, p, original) else feedPhoto(p, uri, mime, original)
        }
        val retry: (() -> PreSend?)? =
            if (isVideo) ({ newPreSend().also { VideoShrinker.sendAsIs(ctx, uri, it, mime) } }) else null
        shipMedia(
            pre, label, Kind.IMAGE, if (isVideo) "video" else "image", caption,
            if (isVideo) ".mp4" else ".jpg", asFile = false, withPreview = true, retry = retry,
        )
    }

    val pickMedia = rememberMediaPicker { uri -> stageMedia(uri) } // stage it; the user captions + sends
    var showAttach by remember { mutableStateOf(false) }
    // A document goes straight out: there is nothing to preview and nothing to caption.
    var pickedDoc by remember { mutableStateOf<android.net.Uri?>(null) }
    var showDocSheet by remember { mutableStateOf(false) }
    val pickDocument = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        pickedDoc = uri
    }
    // "Choose photo or video" under Document: the same picker, but the result is sealed as a
    // FILE — original bytes, no resize — rather than as a photo.
    val pickMediaAsDoc = rememberMediaPicker { uri -> pickedDoc = uri }
    // Document scanning runs inside Play services and hands back a PDF, so the captured pages
    // never pass through this app before they are sealed.
    val scanDocument = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
        val pdf = com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
            .fromActivityResultIntent(res.data)?.getPdf()?.getUri()
        if (pdf != null) pickedDoc = pdf
    }
    // The camera writes into files/capture, the one other place the FileProvider exposes.
    var captureUri by remember { mutableStateOf<android.net.Uri?>(null) }
    val takePhoto = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        if (ok) captureUri?.let { stageMedia(it) }
    }

    // ── Send while you type (FastText.kt) ──
    // Typing tells the other phone to check its mailbox quickly; a pause in typing seals the
    // draft and hands its leaf to the batcher, so the chain record exists by the time of Send.
    val preseal = remember(chat.identityPub) {
        PreSeal(scope) { text, fast, dz ->
            val ship = JSONObject(SealCore.sealShippable(myIdentitySeed, myCard, chat.devicePub, text, fast, 0L, dz, 0L))
            if (!ship.optBoolean("ok")) null else {
                val queued = submitLeafForBatching(ship.optString("seal_id"), ship.getJSONObject("bundle"))
                android.util.Log.i("FastText", "pre-sealed ${ship.optString("seal_id").take(12)} (${text.length} chars), chain record started=$queued")
                sendTypingNote(myIdentitySeed, chat.devicePub) // keep their app checking quickly
                if (queued) CarriedProofs.fetchSoon(scope, ship.optString("seal_id"))
                ship.put("leaf_queued", queued)
            }
        }
    }
    val typingNoteAt = remember { longArrayOf(0L) }
    LaunchedEffect(draft, replyTo, editing) {
        val text = draft.trim()
        // No typing notes or sealing ahead in a group: each member gets their own copy at Send.
        // Nor while editing (Edits.kt): the new words go as an edit, not as a message.
        if (!real || isGroup || text.isEmpty() || editing != null) return@LaunchedEffect
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - typingNoteAt[0] > TYPING_NOTE_EVERY_MS) {
            typingNoteAt[0] = now
            scope.launch(Dispatchers.IO) { sendTypingNote(myIdentitySeed, chat.devicePub) }
        }
        // A caption travels inside the photo/video; a timelocked message needs the chain slot
        // at Send. Neither is sealed ahead.
        if (pending != null || timed.revealAt(0L) > 0L) return@LaunchedEffect
        delay(PRESEAL_PAUSE_MS) // restarted by every keystroke: this runs only after a pause
        delay(preseal.waitBeforeNext())
        // Sealed as it will go: with its burn time and any reply in front (Send seals again if either changed).
        preseal.prepare(BurnMark.wrap(timed.burn, ReplyMark.wrap(replyTo, text)), fastMode, 0L)
    }

    /** A self-destructing message is on screen for the first time: start its countdown (view once: mark it seen). */
    fun startBurn(id: Long) {
        val i = messages.indexOfFirst { it.id == id }.takeIf { it >= 0 } ?: return
        val m = messages[i]
        if (m.burnAfter == 0L || m.destroyAt != 0L || m.viewed) return
        val upd = if (m.burnAfter == BURN_VIEW_ONCE) m.copy(viewed = true)
        else m.copy(destroyAt = burnDeadline(m.burnAfter, System.currentTimeMillis() / 1000))
        messages[i] = upd
        if (real && m.sealId.isNotBlank()) store.startThreadBurn(chat.identityPub, m.sealId, upd.destroyAt, upd.viewed)
    }

    /** A burnt message: off the screen and out of the transcript for good, its file deleted. */
    fun burnt(m: Msg) {
        messages.remove(m)
        if (real) {
            // by seal id: a burnt TEXT used to stay stored and burn again on every reopen
            if (m.sealId.isNotBlank()) store.removeThreadMsg(chat.identityPub, m.sealId)
            else store.removeThreadMedia(chat.identityPub, m.mediaPath)
        }
        if (m.mediaPath.isNotBlank()) runCatching { java.io.File(m.mediaPath).delete() }
    }
    // Only a bubble on screen plays its burn. One whose time ran out while scrolled away (or under
    // the clock's panel) goes here instead, once the burn would have finished.
    LaunchedEffect(nowSecs) {
        messages.filter { it.destroyAt > 0 && nowSecs >= it.destroyAt + BURN_SWEEP_SECS }.forEach { burnt(it) }
    }

    /** Can [m] be pinned: a message that has gone or come (it has its seal id), not timed or going. */
    fun canPin(m: Msg) = real && !leftGroup && !m.sys && !m.deleted && m.sealId.isNotBlank() && m.state == State.OPENED &&
        m.burnAfter == 0L && m.destroyAt == 0L && m.revealAt == 0L

    /**
     * A pin, unpin, reaction, edit or delete to the others in the chat, as a sealed note (Pins.kt,
     * Respond.kt, Edits.kt). [failed]: what to say if it can't go; [onDone]: whether it went.
     */
    fun sendNote(
        note: String,
        failed: String = "Couldn't reach the server: the others don't see this yet",
        onDone: (Boolean) -> Unit = {},
    ) {
        val g = group
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    if (isGroup) {
                        g != null && !g.gone && groupSendText(g, myIdentityPub, myIdentitySeed, myCard, "msg", note, true, 0L, 0L, 0L, keyFor).isNotEmpty()
                    } else {
                        val ship = JSONObject(SealCore.sealShippable(myIdentitySeed, myCard, chat.devicePub, note, true, 0L, 0L, 0L))
                        ship.optBoolean("ok") && shipSeal(ship)
                    }
                }.getOrDefault(false)
            }
            if (!ok) android.widget.Toast.makeText(ctx, failed, android.widget.Toast.LENGTH_SHORT).show()
            onDone(ok)
        }
    }

    /**
     * Pin [m] for [secs] seconds, or unpin it (null) (Pins.kt): here at once, with the line "You
     * pinned a message", then to the others in the chat as a sealed note, as a message goes.
     */
    fun pinMessage(m: Msg, secs: Long?) {
        if (!real || m.sealId.isBlank()) return
        val key = chat.identityPub
        val target = pinTargets(store.thread(key), key, myIdentityPub).firstOrNull { it.id == m.sealId } ?: return
        val ref = target.ref()
        val op = if (secs != null) PinOp(true, ref, System.currentTimeMillis() / 1000 + secs) else PinOp(false, ref, 0)
        val line = applyPinOp(store, key, op, myIdentityPub, myIdentityPub, "You", "pin-${System.nanoTime()}")
        pins = store.pins(key)
        if (line != null) messages.add(Msg(System.nanoTime(), line, false, now(), state = State.OPENED, sys = true))
        sendNote(if (op.pin) PinMark.pin(ref, op.until) else PinMark.unpin(ref))
    }

    // ── answering a message (Respond.kt) ──

    val myName = remember(myCard) {
        LiveMe.name.ifBlank { runCatching { JSONObject(SealCore.parseCard(myCard)).optString("name") }.getOrDefault("") }
    }

    /** The name this phone knows someone by: a group member, the person in this chat, a contact. */
    fun localName(id: String): String? {
        if (id.isBlank()) return null
        if (id == myIdentityPub) return myName.ifBlank { null }
        val member = group?.members?.firstOrNull { it.identityPub == id }
        return when {
            member != null -> knownName(store, id, member.name)
            !isGroup && id == chat.identityPub -> chat.name
            else -> knownName(store, id, "").ifBlank { null }
        }
    }

    /** Who wrote [m] (identity) and the name to show for them. */
    fun authorOf(m: Msg): Pair<String, String> = when {
        !m.incoming -> myIdentityPub to myName.ifBlank { "Me" }
        isGroup -> m.fromId to m.from.ifBlank { "Someone" }
        else -> chat.identityPub to chat.name
    }

    /** How a message is named in a reply ([m] as pins name it, a few words, what kind). */
    fun headFor(m: Msg): ReplyHead? {
        val key = chat.identityPub
        val ref = pinTargets(store.thread(key), key, myIdentityPub).firstOrNull { it.id == m.sealId }?.ref() ?: return null
        val video = m.mediaMime.startsWith("video")
        val (snippet, kind) = when {
            m.burnAfter != 0L -> "💥 Disappearing message" to ""
            m.kind == Kind.FILE -> "📄 " + splitFileCaption(m.text).first to "file"
            m.kind == Kind.IMAGE && video -> "🎥 " + m.text.ifBlank { "Video" } to "video"
            m.kind == Kind.IMAGE -> "📷 " + m.text.ifBlank { "Photo" } to "photo"
            m.kind == Kind.VOICE -> "🎤 Voice message" to "voice"
            else -> m.text.lineSequence().firstOrNull().orEmpty() to ""
        }
        return ReplyHead(ref, authorOf(m).second, snippet, kind)
    }

    /** React to [m] with [emoji]; the same one again takes mine away. Here at once, then to the others. */
    fun react(m: Msg, emoji: String) {
        if (!real || m.sealId.isBlank()) return
        val key = chat.identityPub
        val targets = pinTargets(store.thread(key), key, myIdentityPub)
        val target = targets.firstOrNull { it.id == m.sealId } ?: return
        val mine = reactionsOn(reactions, targets)[m.sealId]?.firstOrNull { it.by == myIdentityPub }?.emoji
        val op = ReactOp(target.ref(), if (emoji == mine) "" else emoji)
        applyReactOp(store, key, op, myIdentityPub, myIdentityPub)
        reactions = store.reactions(key)
        sendNote(ReactMark.note(op.ref, op.emoji))
    }

    // ── editing and deleting (Edits.kt) ──

    /** One of my texts, sent less than 15 minutes ago: its words can be changed. */
    fun canEdit(m: Msg) = real && !leftGroup && !m.incoming && !m.sys && !m.deleted && m.kind == Kind.TEXT &&
        m.state == State.OPENED && m.sealId.isNotBlank() && m.burnAfter == 0L && m.destroyAt == 0L && m.revealAt == 0L &&
        m.quote?.forwarded != true && System.currentTimeMillis() - m.at < EDIT_WINDOW_MS

    /** One of mine that went to the others (and is still there): it may be changed or taken back. */
    fun sentByMe(m: Msg) = real && !leftGroup && !m.incoming && !m.sys && !m.deleted &&
        m.state == State.OPENED && m.sealId.isNotBlank()

    /** One of mine that went less than 60 hours ago: it can go from every phone. */
    fun canDeleteForEveryone(m: Msg) = sentByMe(m) && System.currentTimeMillis() - m.at < DELETE_WINDOW_MS

    /** Edit: the message box takes its words (Send puts the new ones in its place). */
    fun startEdit(m: Msg) {
        replyTo = null
        pending?.let { pendingPre?.cancel(); pendingPre = null; pending = null; pendingOriginal = false }
        timed = timed.cleared(); timerOpen = false
        editing = m
        draft = m.text
        focusTick++
    }

    /** The new words for [m]: here at once, marked "Edited", then to the others. */
    fun saveEdit(m: Msg, words: String) {
        editing = null
        draft = ""
        if (words.isBlank() || words == m.text) return
        if (System.currentTimeMillis() - m.at >= EDIT_WINDOW_MS) {
            android.widget.Toast.makeText(ctx, "A message can be edited for 15 minutes after it's sent", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val key = chat.identityPub
        val target = pinTargets(store.thread(key), key, myIdentityPub).firstOrNull { it.id == m.sealId } ?: return
        store.changeThreadMsg(key, m.sealId) { markEdited(it, words, System.currentTimeMillis()) }
        syncChanges()
        sendNote(ChangeMark.edit(target.ref(), words), failed = "Couldn't reach the server: the others still see the old words")
    }

    /** Delete for everyone: to the others first, then here (so it never looks gone when it isn't). */
    fun deleteForEveryone(m: Msg) {
        val key = chat.identityPub
        val target = pinTargets(store.thread(key), key, myIdentityPub).firstOrNull { it.id == m.sealId } ?: return
        val op = ChangeOp(target.ref(), delete = true)
        sendNote(ChangeMark.delete(op.ref), failed = "Couldn't reach the server: it isn't deleted for everyone yet") { ok ->
            if (!ok) return@sendNote
            applyChangeOp(store, key, op, myIdentityPub, myIdentityPub)
            syncChanges()
        }
    }

    /** Delete for me: off this phone only (its file too, unless something else shows it). */
    fun deleteForMe(m: Msg) {
        messages.removeAll { it.id == m.id }
        if (editing?.id == m.id) { editing = null; draft = "" }
        if (real) {
            if (m.sealId.isNotBlank()) store.removeThreadMsg(chat.identityPub, m.sealId)
            else if (m.mediaPath.isNotBlank()) store.removeThreadMedia(chat.identityPub, m.mediaPath)
            store.forgetInboxText(m.sealId) // its words out of the opened-seal log too
            store.dropFile(m.mediaPath)
        }
        changeTick++
    }

    /** A group member's own chat with me (Reply privately, Message <name>). */
    fun memberChat(m: Msg): Chat? {
        if (!isGroup || !m.incoming || m.fromId.isBlank() || m.fromId == myIdentityPub) return null
        val member = group?.members?.firstOrNull { it.identityPub == m.fromId } ?: return null
        val device = keyFor(member).ifBlank { return null }
        val contacts = store.contacts()
        val isContact = (0 until contacts.length()).any { contacts.getJSONObject(it).optString("identity_pub") == member.identityPub }
        return Chat(knownName(store, member.identityPub, member.name), "", "", devicePub = device, identityPub = member.identityPub, isContact = isContact)
    }

    /** Where a message can be forwarded: my other chats, newest first. */
    fun forwardTargets(): List<Chat> {
        val out = ArrayList<Pair<Long, Chat>>()
        val a = store.contacts()
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            val id = o.optString("identity_pub")
            val dev = o.optString("device_pub")
            if (id.isBlank() || dev.isBlank() || id == chat.identityPub || id == myIdentityPub || out.any { it.second.identityPub == id }) continue
            out += (store.threadSummary(id).first?.optLong("ts") ?: 0L) to Chat(o.optString("name"), "", "", devicePub = dev, identityPub = id, isContact = true)
        }
        for (g in groups.all()) {
            if (g.gone || g.key == chat.identityPub) continue
            out += (store.threadSummary(g.key).first?.optLong("ts") ?: g.version) to Chat(g.name, "", "", identityPub = g.key, group = g.id)
        }
        return out.sortedByDescending { it.first }.map { it.second }
    }

    fun send() {
        // editing one of mine (Edits.kt): Send puts the new words in its place
        editing?.let { m ->
            saveEdit(m, draft.trim())
            return
        }
        // from Upcoming (Circles.kt): a time to open first
        if (needsOpenTime(timed.revealAt(System.currentTimeMillis() / 1000))) return
        // An attached photo/video takes the typed text as its (sealed) caption, so the two
        // travel as ONE item rather than a picture followed by a stray message.
        pending?.let { uri ->
            val caption = draft.trim()
            val asIs = pendingOriginal
            // already uploading (Send-before-Send); handed over, not cancelled. If "Full size"
            // changed since it was staged, it is the wrong version: start again.
            val staged = pendingPre?.takeIf { stagedOriginal == asIs } ?: run { pendingPre?.cancel(); null }
            draft = ""
            pending = null
            pendingPre = null
            pendingOriginal = false
            sendMedia(uri, caption, original = asIs, staged = staged)
            return
        }
        val text = draft.trim()
        if (text.isEmpty()) return
        // a reply (or a forwarded text) carries its head in front of the text (Respond.kt)
        val head = replyTo
        val raw = ReplyMark.wrap(head, text)
        if (isGroup) {
            val g = group
            val to = g?.let { groupRecipients(it, myIdentityPub) }.orEmpty()
            if (g == null || g.gone || to.isEmpty()) {
                android.widget.Toast.makeText(
                    ctx, if (g == null || g.gone) "You're no longer in this group" else "No one else is in this group yet",
                    android.widget.Toast.LENGTH_SHORT,
                ).show()
                return
            }
            val fast = fastMode
            val rv = timed.revealAt(System.currentTimeMillis() / 1000); val burn = timed.burn
            // a post to a circle (Circles.kt): admins only
            val sec = postSection()
            if (sec.isNotEmpty() && !g.isAdmin(myIdentityPub)) return
            val key = if (sec.isNotEmpty()) newPostKey() else ""
            messages.add(Msg(
                System.nanoTime(), text, false, now(), state = State.SEALING, mode = if (fast) "FAST" else "STRICT", revealAt = rv, burnAfter = burn, quote = head,
                section = sec, postKey = key,
            ))
            val idx = messages.last().id
            draft = ""; timed = timed.cleared(); timerOpen = false; replyTo = null
            scope.launch {
                listState.animateScrollToItem(messages.lastIndex)
                // One sealed copy for each member, each chain-anchored on its own.
                val ids = withContext(Dispatchers.IO) {
                    val slot = if (rv > 0) finalizedSlot() else 0L // only needed for a reveal floor
                    groupSendText(g, myIdentityPub, myIdentitySeed, myCard, "msg", BurnMark.wrap(burn, raw), fast, rv, 0L, slot, keyFor, section = sec, key = key)
                        // set to open later: everyone sees it coming, in Upcoming
                        .also { if (it.isNotEmpty()) sendSoonNotice(g, sec, key, rv) }
                }
                if (ids.isNotEmpty()) store.addThreadMsg(chat.identityPub, ids.first(), raw, false, burnAfter = burn, section = sec, postKey = key, opensAt = rv)
                updateMsg(idx) { it.copy(
                    state = if (ids.isNotEmpty()) State.OPENED else State.SEALING,
                    sealedFor = people(ids.size), sealId = ids.firstOrNull().orEmpty(), read = false,
                ) }
                when {
                    ids.isEmpty() -> android.widget.Toast.makeText(ctx, "Couldn't reach the server — message not sent", android.widget.Toast.LENGTH_SHORT).show()
                    ids.size < to.size -> android.widget.Toast.makeText(ctx, "Sent to ${ids.size} of ${to.size} people", android.widget.Toast.LENGTH_LONG).show()
                }
            }
            return
        }
        val fast = fastMode
        // capture the one-shot clock for THIS message; a burn time travels sealed in front of the text
        val rv = timed.revealAt(System.currentTimeMillis() / 1000); val burn = timed.burn
        val sealText = BurnMark.wrap(burn, raw)
        // Sealed during a pause in typing? Then its chain record is already being made.
        val early = if (rv == 0L) preseal.take(sealText, fast, 0L) else { preseal.reset(); null }
        messages.add(Msg(System.nanoTime(), text, false, now(), state = State.SEALING, mode = if (fast) "FAST" else "STRICT", revealAt = rv, burnAfter = burn, quote = head))
        val idx = messages.last().id
        draft = ""; timed = timed.cleared(); timerOpen = false; replyTo = null // the clock is for one message
        scope.launch {
            listState.animateScrollToItem(messages.lastIndex)
            if (real) {
                // seal + SHIP over the relay + gateways; the recipient's device polls + opens.
                // `ok` now means the RELAY actually accepted the ciphertext (real delivery signal).
                // Persist AFTER sealing, under the seal id: a read receipt names the seal, and
                // that is the only identifier both devices share. Storing under a local counter
                // (the old "out-<nanotime>") left nothing for an incoming receipt to match.
                var sentSealId = ""
                val ok = runCatching {
                    withContext(Dispatchers.IO) {
                        val pre = early?.first?.await()?.takeIf { it.optBoolean("ok") }
                        val ship = pre ?: run {
                            val slot = if (rv > 0) finalizedSlot() else 0L // only needed for a reveal floor
                            JSONObject(SealCore.sealShippable(myIdentitySeed, myCard, chat.devicePub, sealText, fast, rv, 0L, slot))
                        }
                        if (!ship.optBoolean("ok")) return@withContext false
                        sentSealId = ship.optString("seal_id")
                        val queued = pre?.optBoolean("leaf_queued") == true
                        android.util.Log.i(
                            "FastText",
                            "SENT text ${sentSealId.take(12)}: " +
                                if (pre != null) "sealed ${early?.second} ms before Send, chain record started=$queued"
                                else "sealed at Send",
                        )
                        shipSeal(ship, leafQueued = queued)
                    }
                }.getOrDefault(false)
                if (real && sentSealId.isNotBlank()) {
                    store.addThreadMsg(chat.identityPub, sentSealId, raw, false, burnAfter = burn)
                }
                delay(if (fast) 400 else 800)
                updateMsg(idx) { it.copy(state = if (ok) State.OPENED else State.SEALING, sealedFor = chat.name, sealId = sentSealId, read = false) }
                if (!ok) android.widget.Toast.makeText(ctx, "Couldn't reach the server — message not sent", android.widget.Toast.LENGTH_SHORT).show()
                poll() // pick up a self-loopback / any pending inbound right away
            } else {
                val transcript = runCatching {
                    withContext(Dispatchers.Default) { if (fast) SealCore.runFastDemo() else SealCore.runDemo() }
                }.getOrNull()
                delay(if (fast) 550 else 1150)
                val opened = transcript?.let { runCatching { JSONObject(it).getJSONArray("transcript").let { a -> a.toString().contains("OPENED") } }.getOrDefault(true) } ?: true
                updateMsg(idx) { it.copy(state = if (opened) State.OPENED else State.SEALING) }
            }
        }
    }

    // Is the other person typing to us? Drives the header line and the "…" bubble at the end of
    // the chat. nowSecs ticks every second, so both also go away on their own.
    val typingNow by InboxSync.typing.collectAsState()
    val peerTyping = nowSecs > 0 && typingNow[chat.identityPub]?.let {
        android.os.SystemClock.elapsedRealtime() - it < TYPING_SHOWN_MS
    } == true
    // Bring the bubble into view, but only for a reader already at the bottom: never pull
    // someone away from older messages they scrolled up to read.
    LaunchedEffect(peerTyping) {
        if (!peerTyping) return@LaunchedEffect
        val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: return@LaunchedEffect
        // items: the date chip, the messages, then the bubble
        if (lastVisible >= messages.size - 1) listState.animateScrollToItem(messages.size + 1)
    }

    // Opened for a private reply or to forward something (Respond.kt): the reply waits in the
    // message box; a forwarded message goes at once, as a message sent here would.
    LaunchedEffect(chat.identityPub) {
        when (val h = ComposeHandoff.take(chat.identityPub)) {
            is Handoff.Reply -> { replyTo = h.head; focusTick++ }
            is Handoff.Forward -> {
                if (!real || leftGroup) return@LaunchedEffect
                if (h.path.isBlank()) {
                    draft = h.text
                    replyTo = ReplyHead(null, "", "", forwarded = true)
                    send()
                } else {
                    val f = java.io.File(h.path)
                    val uri = if (f.exists()) runCatching {
                        androidx.core.content.FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f)
                    }.getOrNull() else null
                    when {
                        uri == null -> android.widget.Toast.makeText(ctx, "That's no longer on this phone", android.widget.Toast.LENGTH_SHORT).show()
                        h.asFile -> sendFile(uri, h.text, h.mime)
                        else -> sendMedia(uri, h.text)
                    }
                }
            }
            null -> {}
        }
    }

    Column(Modifier.fillMaxSize().background(ConvBg)) {
        // top bar (white): back, who it is, then round grey buttons and the red LIVE pill
        // (owner's design 2026-12-06)
        Row(
            Modifier.fillMaxWidth().background(Color.White).padding(start = 4.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.size(width = 36.dp, height = 44.dp).clip(RoundedCornerShape(12.dp)).clickable(onClick = onBack),
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Filled.ArrowBackIosNew, "Back", tint = Ink, modifier = Modifier.size(20.dp)) }
            if (isGroup) {
                // A group: its name, how many are in it and who; tap for group info.
                val g = group
                Row(
                    Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).clickable(onClick = onGroupInfo),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    GroupAvatar(g?.name ?: chat.name, 44.dp, chat.group)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            g?.name ?: chat.name, color = Ink, fontSize = 17.sp, fontWeight = FontWeight.Bold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        if (g == null || g.gone) {
                            Text(
                                if (g == null) "" else "You're no longer in this group",
                                color = Sub, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                        } else {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    if (g.members.size == 1) "1 member" else "${g.members.size} members",
                                    color = Blue, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
                                )
                                Box(Modifier.padding(horizontal = 6.dp).size(3.dp).clip(CircleShape).background(Color(0xFFB8C0CA)))
                                Text(
                                    (listOf("You") + g.members.filter { it.identityPub != myIdentityPub }
                                        .map { knownName(store, it.identityPub, it.name) }).joinToString(", "),
                                    color = Sub, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            } else {
                // A saved person: tap their name or picture for their contact (Edit contact, owner 2026-12-18).
                Row(
                    Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).clickable(enabled = real && chat.isContact, onClick = onContactInfo),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                StatusAvatar(chat.name, 44.dp, if (real) chat.identityPub else "")
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(chat.name, color = Ink, fontSize = 17.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    // Send-before-Send, receiving end: their video is already landing here.
                    val incoming by Prefetch.incoming.collectAsState()
                    val coming = incoming[chat.identityPub]
                    // their status (Presence.kt); nothing when they send none (an older app)
                    val status = peerStatus(if (real) chat.identityPub else "")
                    val line = when {
                        coming != null -> "Sending you something · ${mbLabel(coming)} here"
                        peerTyping -> "typing…"
                        status != null -> statusLabel(status)
                        else -> ""
                    }
                    if (line.isNotEmpty()) Text(
                        line,
                        color = if (coming != null || peerTyping) Green else statusTextColor(status ?: ""),
                        fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                }
            }
            // The chat's folder: every photo, video and file in it (ChatFiles.kt). It opens in the
            // keyboard's place under the message box, as the + panel does.
            // In a group it is the Files circle (Circles.kt), under the header.
            if (real && (!isGroup || leftGroup || group?.circle(CIRCLE_FILES)?.hidden == true)) HeaderCircle(Icons.Outlined.Folder, "Media and files") {
                if (showFiles) showFiles = false
                else {
                    keyboard?.hide()
                    focusManager.clearFocus()
                    showAttach = false
                    timerOpen = false
                    showFiles = true
                }
            }
            // seal mode: StrictSeal (lock) or FastSeal (bolt)
            HeaderCircle(
                if (fastMode) Icons.Outlined.Bolt else Icons.Outlined.Lock,
                if (fastMode) "FastSeal" else "StrictSeal",
            ) { fastMode = !fastMode }
            // Squad live: start one with this friend (or this group's members) already picked
            // (LiveScreens.kt). In a group only its admins can (owner 2026-12-06).
            if (real && !leftGroup && (!isGroup || group?.isAdmin(myIdentityPub) == true)) {
                Spacer(Modifier.width(6.dp))
                GoLiveButton(onGoLive)
            }
            // Call: a small menu, Voice call or Video call (the header has room for one button)
            if (!isGroup) Box {
                var callMenu by remember { mutableStateOf(false) }
                HeaderCircle(Icons.Outlined.Call, "Call") { callMenu = true }
                DropdownMenu(expanded = callMenu, onDismissRequest = { callMenu = false }) {
                    DropdownMenuItem(
                        text = { Text("Voice call") },
                        leadingIcon = { Icon(Icons.Outlined.Call, null) },
                        onClick = { callMenu = false; onCall(false) },
                    )
                    DropdownMenuItem(
                        text = { Text("Video call") },
                        leadingIcon = { Icon(Icons.Outlined.Videocam, null) },
                        onClick = { callMenu = false; onCall(true) },
                    )
                }
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(Hair))
        // Circles (Circles.kt): Chat, Announcements, Upcoming, Pinned, Files, and the admins' own.
        val g0 = group
        // a post's key whose post is here (opened): its Upcoming notice is done
        val openedKeys = if (!isGroup) emptySet() else messages.mapNotNullTo(HashSet()) { m -> m.postKey.takeIf { it.isNotBlank() && m.section != SEC_SOON } }
        if (isGroup && !leftGroup && g0 != null) {
            fun unreadIn(id: String): Int {
                if (id == circle) return 0
                val since = circleSeen[id] ?: 0L
                return messages.count { m ->
                    m.incoming && !m.sys && !m.deleted && m.at > since &&
                        if (id == SEC_SOON) m.section == SEC_SOON && m.postKey !in openedKeys && m.opensAt > nowSecs else m.section == id
                }
            }
            CirclesRow(
                circleItems(g0, ::unreadIn), if (showFiles) CIRCLE_FILES else circle, g0.isAdmin(myIdentityPub) && !g0.gone,
                onPick = { id ->
                    if (id == CIRCLE_FILES) {
                        // the chat's folder, in the keyboard's place (ChatFiles.kt)
                        keyboard?.hide()
                        focusManager.clearFocus()
                        showAttach = false
                        timerOpen = false
                        // the folder sits where the message box is: from a circle I only read, back to Chat under it
                        if (!showFiles && !canPostHere) circle = CIRCLE_CHAT
                        showFiles = !showFiles
                    } else {
                        circle = id
                        showFiles = false
                        if (editing != null) { editing = null; draft = "" }
                    }
                },
                onHold = { circleEdit = it },
                onAdd = { circleNew = true },
                groupId = g0.id,
            )
            Box(Modifier.fillMaxWidth().height(1.dp).background(Hair))
            // looking in a circle: what is in it is seen
            LaunchedEffect(circle, messages.size) {
                if (circle != CIRCLE_CHAT) {
                    store.markCircleSeen(chat.identityPub, circle)
                    circleSeen = store.circleSeen(chat.identityPub)
                }
            }
            // the circle shown was removed or hidden (by any admin): back to Chat; Files hidden: its folder shuts
            LaunchedEffect(g0.circles) {
                if (circleItems(g0) { 0 }.none { it.id == circle }) circle = CIRCLE_CHAT
                if (showFiles && g0.circle(CIRCLE_FILES)?.hidden == true) showFiles = false
            }
        }
        if (circleNew) CircleEditDialog(
            "New circle", "", "", null, null, canHide = false, canRemove = false,
            onSave = { name, bytes, _ ->
                circleNew = false
                group?.let { g ->
                    if (name.isBlank()) return@let
                    if (g.added.any { it.name.equals(name, ignoreCase = true) }) {
                        android.widget.Toast.makeText(ctx, "There's already a circle called $name", android.widget.Toast.LENGTH_SHORT).show()
                        return@let
                    }
                    val c = GroupCircle(newCircleId(), name, bytes?.let(::groupPhotoHash).orEmpty())
                    changeCircles(g.circles + c, "added the circle “$name”", if (bytes != null) mapOf(c.photo to bytes) else emptyMap())
                    circle = c.id
                }
            },
            onHide = {}, onRemove = {},
            onDismiss = { circleNew = false },
        )
        circleEdit?.let { id ->
            val g = group
            val builtin = id in BUILTIN_CIRCLES
            val c = g?.circle(id) ?: if (builtin) GroupCircle(id, "") else null
            if (g == null || c == null) { circleEdit = null; return@let }
            val label = circleLabel(id, g)
            /** [c] as it is now, in the group's list (a built-in one not changed before goes in now). */
            fun withCircle(next: GroupCircle) =
                if (g.circle(id) != null) g.circles.map { if (it.id == id) next else it } else g.circles + next
            CircleEditDialog(
                "Edit circle", label, if (builtin) builtinCircleLabel(id) else "", builtinCircleIcon(id),
                circlePhotoBitmap(ctx, g.id, c.photo),
                canHide = builtin && id != CIRCLE_CHAT, canRemove = !builtin,
                onSave = { typed, bytes, photoRemoved ->
                    circleEdit = null
                    // a built-in one given its own name back keeps no name of its own
                    val name = if (builtin && (typed.isBlank() || typed == builtinCircleLabel(id))) "" else typed
                    if (!builtin && name.isBlank()) return@CircleEditDialog
                    if (!builtin && g.added.any { it.id != id && it.name.equals(name, ignoreCase = true) }) {
                        android.widget.Toast.makeText(ctx, "There's already a circle called $name", android.widget.Toast.LENGTH_SHORT).show()
                        return@CircleEditDialog
                    }
                    val photo = when { bytes != null -> groupPhotoHash(bytes); photoRemoved -> ""; else -> c.photo }
                    if (name == c.name && photo == c.photo) return@CircleEditDialog
                    val newLabel = name.ifBlank { builtinCircleLabel(id) }
                    val what = when {
                        newLabel != label -> "renamed the circle “$label” to “$newLabel”"
                        photo.isNotEmpty() -> "changed the picture of the circle “$newLabel”"
                        else -> "removed the picture of the circle “$newLabel”"
                    }
                    changeCircles(withCircle(c.copy(name = name, photo = photo)), what, if (bytes != null) mapOf(photo to bytes) else emptyMap())
                },
                onHide = {
                    circleEdit = null
                    changeCircles(withCircle(c.copy(hidden = true)), "hid the circle “$label”")
                    if (circle == id) circle = CIRCLE_CHAT
                },
                onRemove = {
                    circleEdit = null
                    changeCircles(g.circles.filter { it.id != id }, "removed the circle “$label”")
                    if (circle == id) circle = CIRCLE_CHAT
                },
                onDismiss = { circleEdit = null },
            )
        }
        // they're live right now, and I'm invited
        val lives by LiveInvites.active.collectAsState()
        LiveInvites.liveFrom(chat.identityPub, lives)?.let { inv -> LiveBanner(inv) { onWatchLive(inv) } }

        // Pinned messages (Pins.kt), newest pin first, as the messages here (a pin on one not here yet waits).
        val pinTargetsNow = remember(pins, messages.size, messages.lastOrNull()?.sealId) {
            if (real && pins.isNotEmpty()) pinTargets(store.thread(chat.identityPub), chat.identityPub, myIdentityPub) else emptyList()
        }
        val pinnedIds = remember(pins, pinTargetsNow, nowSecs / 30) {
            pins.filter { it.until > System.currentTimeMillis() / 1000 }.sortedByDescending { it.at }
                .mapNotNull { resolvePin(it.ref, pinTargetsNow) }.distinct()
        }
        val pinnedMsgs = pinnedIds.mapNotNull { id -> messages.firstOrNull { it.sealId == id } }
        // Reactions (Respond.kt), by the message here they are on.
        val reactionsByMsg = remember(reactions, messages.size, messages.lastOrNull()?.sealId) {
            if (real && reactions.isNotEmpty()) reactionsOn(reactions, pinTargets(store.thread(chat.identityPub), chat.identityPub, myIdentityPub))
            else emptyMap()
        }
        /** A reply's quote tapped: go to the message it answers, if it is here. */
        fun goToQuoted(ref: PinRef) {
            val id = resolvePin(ref, pinTargets(store.thread(chat.identityPub), chat.identityPub, myIdentityPub)) ?: return
            val i = messages.indexOfFirst { it.sealId == id }
            if (i < 0) return
            val away = circle != CIRCLE_CHAT
            circle = CIRCLE_CHAT // in a circle: the message is found in Chat (Circles.kt)
            scope.launch {
                if (away) delay(60) // Chat's list first
                listState.animateScrollToItem(i + 1) // + the date chip first
            }
            flash = id
        }
        moreFor?.let { m ->
            MoreReactionsDialog(
                mine = reactionsByMsg[m.sealId]?.firstOrNull { it.by == myIdentityPub }?.emoji,
                onPick = { e -> moreFor = null; react(m, e) },
                onDismiss = { moreFor = null },
            )
        }
        reactorsFor?.let { m ->
            val list = reactionsByMsg[m.sealId].orEmpty()
            if (list.isEmpty()) reactorsFor = null
            else ReactorsDialog(
                list, myIdentityPub,
                nameOf = { id -> localName(id) ?: "Someone" },
                onRemoveMine = {
                    reactorsFor = null
                    list.firstOrNull { it.by == myIdentityPub }?.let { react(m, it.emoji) } // the same again: taken away
                },
                onDismiss = { reactorsFor = null },
            )
        }
        forwardFor?.let { m ->
            val targets = remember(m.id) { forwardTargets() }
            ForwardPicker(
                targets,
                onPick = { c ->
                    forwardFor = null
                    val h = when (m.kind) {
                        Kind.TEXT -> Handoff.Forward(m.text, "", "", false)
                        Kind.FILE -> Handoff.Forward(splitFileCaption(m.text).first, m.mediaPath, m.mediaMime, true)
                        else -> Handoff.Forward(m.text, m.mediaPath, m.mediaMime, false) // a photo's caption goes with it
                    }
                    ComposeHandoff.put(c.identityPub, h)
                    onOpenChat(c)
                },
                onDismiss = { forwardFor = null },
            )
        }
        LaunchedEffect(flash) {
            if (flash.isNotBlank()) {
                delay(1600)
                flash = ""
            }
        }
        if (pinnedMsgs.isNotEmpty() && circle == CIRCLE_CHAT) {
            // tap: go to it; with several, each tap goes on to the next (as WhatsApp)
            val at = pinShown % pinnedMsgs.size
            PinnedBar(
                pinnedMsgs, at, isGroup,
                onTap = {
                    val target = pinnedMsgs[at]
                    val i = messages.indexOfFirst { it.id == target.id }
                    if (i >= 0) scope.launch { listState.animateScrollToItem(i + 1) } // + the date chip first
                    flash = target.sealId
                    pinShown = (at + 1) % pinnedMsgs.size
                },
                onUnpin = { pinMessage(pinnedMsgs[at], null) },
            )
        }
        deleteAsk?.let { m ->
            DeleteMessageDialog(
                mine = sentByMe(m), // went to the others: "too late" for them if not forEveryone
                forEveryone = canDeleteForEveryone(m),
                onEveryone = { deleteAsk = null; deleteForEveryone(m) },
                onMe = { deleteAsk = null; deleteForMe(m) },
                onDismiss = { deleteAsk = null },
            )
        }
        pinAsk?.let { m ->
            var choice by remember(m.id) { mutableIntStateOf(PIN_DEFAULT) }
            AlertDialog(
                onDismissRequest = { pinAsk = null },
                containerColor = Color.White,
                title = { Text("Choose how long your pin lasts", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold) },
                text = {
                    Column {
                        Text("You can unpin at any time.", color = Sub, fontSize = 14.sp)
                        Spacer(Modifier.height(8.dp))
                        PIN_DURATIONS.forEachIndexed { i, (_, label) ->
                            Row(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { choice = i },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(selected = choice == i, onClick = { choice = i }, colors = RadioButtonDefaults.colors(selectedColor = Blue))
                                Text(label, color = Ink, fontSize = 15.sp)
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { pinAsk = null; pinMessage(m, PIN_DURATIONS[choice].first) }) {
                        Text("Pin", color = Blue, fontWeight = FontWeight.SemiBold)
                    }
                },
                dismissButton = { TextButton(onClick = { pinAsk = null }) { Text("Cancel", color = Sub) } },
            )
        }

        // What the circle shown holds (Circles.kt). Chat: everything (an Upcoming notice whose post
        // is here draws nothing: Chat keeps every message in its place, for going to a pin or a
        // quote). Upcoming: the notices still to open, and mine set to open later, soonest first.
        // Pinned: the pins. Announcements and the added circles: their posts once open.
        val inChat = !isGroup || circle == CIRCLE_CHAT
        val shown: List<Msg> = when {
            inChat -> messages
            circle == CIRCLE_PINS -> messages.filter { it.sealId.isNotBlank() && it.sealId in pinnedIds }
            circle == SEC_SOON -> messages.filter { m ->
                if (m.section == SEC_SOON) m.postKey !in openedKeys && m.opensAt > nowSecs - SOON_GRACE_SECS
                else !m.incoming && m.section.isNotEmpty() && m.revealAt > nowSecs && !m.deleted
            }.sortedBy { if (it.section == SEC_SOON) it.opensAt else it.revealAt }
            else -> messages.filter { m -> m.section == circle && (m.incoming || m.revealAt <= nowSecs) }
        }
        // a circle opened: at its newest post (Upcoming: at the soonest)
        LaunchedEffect(circle) {
            if (isGroup) listState.scrollToItem(if (circle == SEC_SOON) 0 else if (inChat) shown.size else (shown.size - 1).coerceAtLeast(0))
        }

        // messages
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
        ) {
            if (inChat) item { DateChip("Today") }
            else if (shown.isEmpty()) item(key = "empty-$circle") { CircleEmpty(circle, circleLabel(circle, group).ifBlank { "this circle" }, amAdmin) }
            items(shown, key = { it.id }) { m ->
                // "Maya added Tef": a note about the group, not a message
                if (m.sys) {
                    DateChip(m.text)
                    return@items
                }
                // a post that opens later (Circles.kt): when, and how long until then
                if (m.section == SEC_SOON) {
                    if (m.postKey !in openedKeys) UpcomingCard(m.from, circleName(m.forSection, group), m.opensAt, nowSecs)
                    return@items
                }
                if (circle == SEC_SOON) { // mine, set to open later: I know what it says
                    UpcomingCard(
                        "You", circleName(m.section, group), m.revealAt, nowSecs,
                        preview = if (m.kind == Kind.TEXT) m.text else m.text.ifBlank { if (m.kind == Kind.FILE) "File" else "Photo" },
                    )
                    return@items
                }
                // Self-destruct after opening: this is the first time it's on screen, so its
                // countdown starts now. In a group my own copy counts from here too (no receipts).
                if (m.burnAfter != 0L && m.destroyAt == 0L && !m.viewed && m.state == State.OPENED && (m.incoming || isGroup)) {
                    LaunchedEffect(m.id) { startBurn(m.id) }
                }
                // Press and hold (Respond.kt, as WhatsApp): reactions, then Reply, Reply privately,
                // Message <name>, Copy, Forward and Pin / Unpin (Pins.kt), next to the message.
                val isPinned = m.sealId.isNotBlank() && m.sealId in pinnedIds
                val pinnable = canPin(m)
                val copyable = m.kind == Kind.TEXT && m.state == State.OPENED && !m.deleted
                val answerable = real && !leftGroup && !m.sys && !m.deleted && m.sealId.isNotBlank() && m.state == State.OPENED
                val editable = canEdit(m)
                val forwardable = answerable && m.burnAfter == 0L && m.destroyAt == 0L && m.revealAt == 0L && m.kind != Kind.VOICE &&
                    (m.kind == Kind.TEXT || (m.mediaPath.isNotBlank() && java.io.File(m.mediaPath).exists()))
                val onMsg = reactionsByMsg[m.sealId].orEmpty()
                val under by animateColorAsState(
                    if (flash.isNotBlank() && m.sealId == flash) Color(0x262E9BF6) else Color.Transparent, label = "pinned flash",
                )
                Box(
                    Modifier.fillMaxWidth().background(under, RoundedCornerShape(12.dp))
                        // every message can at least be deleted from this phone (Edits.kt); not a
                        // sealed placeholder (it comes back when it opens) or one still going out
                        .then(if (m.state == State.OPENED || m.state == State.PLAIN) Modifier.onLongPress { menuFor = m.id } else Modifier),
                ) {
                    Column(Modifier.fillMaxWidth(), horizontalAlignment = if (m.incoming) Alignment.Start else Alignment.End) {
                        Bubble(
                            m, nowSecs, pinned = isPinned, me = myIdentityPub,
                            onQuote = m.quote?.ref?.let { ref -> { goToQuoted(ref) } },
                            nameOf = ::localName,
                            // a post to a circle, in Chat (Circles.kt): marked, so it stands out
                            tag = if (circle == CIRCLE_CHAT || circle == CIRCLE_PINS) circleName(m.section, group) else "",
                        ) { burnt(m) } // burn finished: gone for good
                        if (onMsg.isNotEmpty()) {
                            ReactionChips(onMsg, onTap = { reactorsFor = m }, modifier = Modifier.padding(horizontal = 10.dp).offset(y = (-5).dp))
                        }
                    }
                    Box(Modifier.align(if (m.incoming) Alignment.BottomStart else Alignment.BottomEnd)) {
                        DropdownMenu(
                            expanded = menuFor == m.id, onDismissRequest = { menuFor = null },
                            modifier = Modifier.background(Color.White),
                        ) {
                            val member = remember(m.id, menuFor) { if (menuFor == m.id) memberChat(m) else null }
                            if (answerable) {
                                ReactionStrip(
                                    mine = onMsg.firstOrNull { it.by == myIdentityPub }?.emoji,
                                    onPick = { e -> menuFor = null; react(m, e) },
                                    onMore = { menuFor = null; moreFor = m },
                                )
                                HorizontalDivider(color = Hair)
                                DropdownMenuItem(
                                    text = { Text("Reply", color = Ink) },
                                    leadingIcon = { Icon(Icons.AutoMirrored.Outlined.Reply, null, tint = Ink) },
                                    onClick = {
                                        menuFor = null; replyTo = headFor(m)
                                        if (replyTo != null) {
                                            if (!canPostHere) circle = CIRCLE_CHAT // where I can answer (Circles.kt)
                                            focusTick++
                                        }
                                    },
                                )
                            }
                            if (answerable && member != null) {
                                DropdownMenuItem(
                                    text = { Text("Reply privately", color = Ink) },
                                    leadingIcon = { Icon(Icons.Outlined.PersonOutline, null, tint = Ink) },
                                    onClick = {
                                        menuFor = null
                                        headFor(m)?.let { h ->
                                            ComposeHandoff.put(member.identityPub, Handoff.Reply(h.copy(where = group?.name ?: chat.name)))
                                        }
                                        onOpenChat(member)
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("Message ${member.name}", color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                    leadingIcon = { Icon(Icons.AutoMirrored.Outlined.Chat, null, tint = Ink) },
                                    onClick = { menuFor = null; onOpenChat(member) },
                                )
                            }
                            if (copyable) DropdownMenuItem(
                                text = { Text("Copy", color = Ink) },
                                leadingIcon = { Icon(Icons.Outlined.ContentCopy, null, tint = Ink) },
                                onClick = {
                                    menuFor = null
                                    clipboard.setText(AnnotatedString(m.text))
                                },
                            )
                            if (forwardable) DropdownMenuItem(
                                text = { Text("Forward", color = Ink) },
                                leadingIcon = { Icon(Icons.AutoMirrored.Outlined.Forward, null, tint = Ink) },
                                onClick = { menuFor = null; forwardFor = m },
                            )
                            if (editable) DropdownMenuItem(
                                text = { Text("Edit", color = Ink) },
                                leadingIcon = { Icon(Icons.Outlined.Edit, null, tint = Ink) },
                                onClick = { menuFor = null; startEdit(m) },
                            )
                            if (pinnable) DropdownMenuItem(
                                text = { Text(if (isPinned) "Unpin" else "Pin", color = Ink) },
                                leadingIcon = { Icon(Icons.Outlined.PushPin, null, tint = Ink) },
                                onClick = {
                                    menuFor = null
                                    if (isPinned) pinMessage(m, null) else pinAsk = m
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Delete", color = Color(0xFFE0403A)) },
                                leadingIcon = { Icon(Icons.Outlined.Delete, null, tint = Color(0xFFE0403A)) },
                                onClick = { menuFor = null; deleteAsk = m },
                            )
                        }
                    }
                }
            }
            // their message is on its way: "…" until it lands (InboxSync.stopTyping) or they stop
            if (peerTyping) item(key = "typing") { TypingBubble() }
        }

        val timerLabel = timed.label(nowSecs)?.let { (if (timed.selfDestruct) "💥 " else "🔒 ") + it }
        // replying (Respond.kt): the message answered, over the message box
        // editing (Edits.kt): the message being changed, over the message box
        if (!leftGroup) editing?.let { m -> EditingBar(m.text) { editing = null; draft = "" } }
        if (!leftGroup && editing == null) replyTo?.takeIf { it.quotes }?.let { h -> ReplyingBar(h, myIdentityPub, ::localName) { replyTo = null } }
        if (leftGroup) {
            // Left or removed: no message box, as other messengers do.
            Text(
                "You can't send messages to this group because you're no longer a member.",
                color = Sub, fontSize = 13.sp, textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().background(Color.White).padding(horizontal = 28.dp, vertical = 18.dp),
            )
        } else if (!canPostHere) {
            // a circle only admins post in, or Pinned (Circles.kt)
            CircleReadOnlyBar(
                if (circle == CIRCLE_PINS) "Pinned messages from the chat. Tap Chat to write."
                else "Only admins post in ${circleLabel(if (circle == SEC_SOON) SEC_ANN else circle, group).ifBlank { "this circle" }}. You can react, or reply privately."
            )
        } else Composer(
            draft, { draft = it }, timerLabel, { timerOpen = !timerOpen; if (timerOpen) { showAttach = false; showFiles = false } }, { timed = timed.cleared() },
            focusTick = focusTick,
            hint = when {
                !isGroup || circle == CIRCLE_CHAT -> "Message"
                circle == SEC_ANN -> if (group?.circle(SEC_ANN)?.name.isNullOrBlank()) "Announcement…" else "Post in ${circleLabel(SEC_ANN, group)}…"
                circle == SEC_SOON -> "Set for later…"
                else -> "Post in ${circleName(circle, group).ifBlank { "this circle" }}…"
            },
            timerOpen = timerOpen,
            timerPanel = {
                TimedPanel(timed, { timed = it }, nowSecs)
            },
            onPlus = { timerOpen = false; showFiles = false; showAttach = true },
            onCloseAttach = { showAttach = false; showFiles = false },
            filesOpen = showFiles,
            filesPanel = {
                // Read again whenever a message comes or goes, so something arriving shows up too,
                // and when a group's meeting leaves something (a recording, a file: RoomFiles.kt).
                val roomRev by RoomFiles.rev.collectAsState()
                val files = remember(messages.size, roomRev, changeTick) {
                    chatFiles(store.thread(chat.identityPub), chat.name, RoomFiles.list(ctx, chat.identityPub.takeIf { isGroup }.orEmpty()))
                }
                ChatFilesPanel(
                    files,
                    onClose = { showFiles = false },
                    onView = { viewingFile = it },
                    onOpen = { f -> openExternally(ctx, f.path, f.mime) },
                )
            },
            attachOpen = showAttach,
            attachPanel = {
                AttachPanel(
                    onDismiss = { showAttach = false },
                    onPhotos = {
                        showAttach = false
                        pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                    },
                    onCamera = {
                        showAttach = false
                        discardRecording = false
                        showCamera = true
                    },
                    onDocument = { showAttach = false; showDocSheet = true },
                    // Tapping the roll stages the picture exactly as the picker does.
                    onPickRecent = { u -> showAttach = false; stageMedia(u) },
                    fullSize = pendingOriginal,
                    onFullSize = { pendingOriginal = it },
                )
            },
            // the camera button opens the in-app camera (photo, or hold to film), as iOS does
            onAttach = { showAttach = false; discardRecording = false; showCamera = true },
            onSend = ::send,
            attachment = pending,
            onClearAttachment = { pendingPre?.cancel(); pendingPre = null; pending = null; pendingOriginal = false },
            attachmentNote = pendingPre?.status?.collectAsState()?.value,
        )
    }

    // A picked document goes out on its own, so it is handled here rather than in send().
    LaunchedEffect(pickedDoc) {
        pickedDoc?.let { sendFile(it); pickedDoc = null }
    }

    // In-app camera: tap for a photo; record a video and it uploads while you film.
    if (showCamera) androidx.compose.ui.window.Dialog(
        onDismissRequest = { discardRecording = true; showCamera = false },
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
    ) {
        CameraScreen(
            onPhoto = { f ->
                showCamera = false
                stageMedia(androidx.core.content.FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f))
            },
            onVideoStarted = { f ->
                recordingPre?.cancel()
                recordingPre = if (real && !isGroup) newPreSend().takeIf { it.ok }?.also {
                    it.attach(f, "video/mp4")
                    it.status.value = "Sending ahead while you record…"
                } else null
            },
            onVideoStopped = { f, ok ->
                val pre = recordingPre
                recordingPre = null
                showCamera = false
                if (!ok || discardRecording) {
                    pre?.cancel()
                    f.delete()
                    if (!ok) android.widget.Toast.makeText(ctx, "The recording didn't save", android.widget.Toast.LENGTH_SHORT).show()
                } else {
                    pre?.status?.value = "Ready"
                    pre?.sourceReady()
                    pendingPre?.cancel()
                    pending = androidx.core.content.FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f)
                    pendingPre = pre
                }
            },
            onUnavailable = {
                // No usable camera through CameraX: fall back to the system camera app (photo).
                showCamera = false
                val dir = java.io.File(ctx.filesDir, "capture").apply { mkdirs() }
                val f = java.io.File(dir, "cam-${System.nanoTime()}.jpg")
                val u = androidx.core.content.FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f)
                captureUri = u
                takePhoto.launch(u)
            },
            onClose = { discardRecording = true; showCamera = false },
        )
    }

    // Back puts the + panel away before it leaves the chat.
    BackHandler(enabled = showAttach) { showAttach = false }

    if (showDocSheet) DocumentSheet(
        onDismiss = { showDocSheet = false },
        onFiles = { showDocSheet = false; pickDocument.launch(arrayOf("*/*")) },
        onPhotoVideo = {
            showDocSheet = false
            pickMediaAsDoc.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
        },
        onScan = {
            showDocSheet = false
            val activity = ctx as? android.app.Activity
            if (activity == null) {
                android.widget.Toast.makeText(ctx, "Can't open the scanner here", android.widget.Toast.LENGTH_SHORT).show()
            } else {
                val opts = com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.Builder()
                    .setGalleryImportAllowed(true)
                    .setResultFormats(com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.RESULT_FORMAT_PDF)
                    .setScannerMode(com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.SCANNER_MODE_FULL)
                    .build()
                com.google.mlkit.vision.documentscanner.GmsDocumentScanning.getClient(opts)
                    .getStartScanIntent(activity)
                    .addOnSuccessListener { sender ->
                        scanDocument.launch(androidx.activity.result.IntentSenderRequest.Builder(sender).build())
                    }
                    .addOnFailureListener {
                        // Play services can decline: no module, too old, or an emulator without it.
                        android.widget.Toast.makeText(
                            ctx, "Scanner unavailable on this device", android.widget.Toast.LENGTH_SHORT,
                        ).show()
                    }
            }
        },
    )

    // Back puts the clock's panel away before it leaves the chat.
    BackHandler(enabled = timerOpen) { timerOpen = false }

    // Back puts the folder away before it leaves the chat.
    BackHandler(enabled = showFiles) { showFiles = false }
    // A photo from the folder: full screen, over everything (its own Back closes it first).
    viewingFile?.let { f -> ChatFilePhotoView(f, onClose = { viewingFile = null }, onOpen = { openExternally(ctx, f.path, f.mime) }) }
}

/** Photo/video picker. `PickVisualMedia` needs no storage permission. */
@Composable
private fun rememberMediaPicker(onPicked: (android.net.Uri) -> Unit) =
    rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> uri?.let(onPicked) }

/**
 * Newest items in the phone's camera roll, for the strip under the attachment tiles.
 *
 * Needs the media-read permission, which `PickVisualMedia` deliberately avoids — showing the
 * roll inline is the thing that costs it. Returns empty when the permission is not granted, and
 * the sheet shows an "allow" row instead.
 */
private fun recentMedia(ctx: Context, limit: Int = 60): List<android.net.Uri> {
    // Query the Images and Video collections directly. The combined `Files` table looks like the
    // tidier option but returns nothing under scoped storage, which is why the strip came up
    // empty the first time.
    fun collect(base: android.net.Uri, dateCol: String): List<Pair<Long, android.net.Uri>> {
        val rows = mutableListOf<Pair<Long, android.net.Uri>>()
        runCatching {
            ctx.contentResolver.query(
                base, arrayOf(android.provider.MediaStore.MediaColumns._ID, dateCol),
                null, null, "$dateCol DESC",
            )?.use { c ->
                while (c.moveToNext() && rows.size < limit) {
                    rows += c.getLong(1) to android.content.ContentUris.withAppendedId(base, c.getLong(0))
                }
            }
        }
        return rows
    }
    val images = collect(
        android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
        android.provider.MediaStore.Images.Media.DATE_ADDED,
    )
    val videos = collect(
        android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
        android.provider.MediaStore.Video.Media.DATE_ADDED,
    )
    return (images + videos).sortedByDescending { it.first }.take(limit).map { it.second }
}

/** The permission that lets us list the camera roll ourselves, by platform version. */
private val MEDIA_READ_PERMISSION =
    if (android.os.Build.VERSION.SDK_INT >= 33) android.Manifest.permission.READ_MEDIA_IMAGES
    else android.Manifest.permission.READ_EXTERNAL_STORAGE

private fun hasMediaRead(ctx: Context) =
    androidx.core.content.ContextCompat.checkSelfPermission(ctx, MEDIA_READ_PERMISSION) ==
        android.content.pm.PackageManager.PERMISSION_GRANTED

/**
 * The panel behind the message box's `+`. It opens in the keyboard's place, under the message
 * box, which stays on screen (WhatsApp's way); it was a sheet over everything before.
 *
 * Photos, Camera and Document are wired. Location, Contact, Poll, Event and AI images are drawn
 * because the panel is meant to look like this, but each needs a backend the app does not have
 * — they say so when tapped rather than failing silently.
 */
@Composable
internal fun AttachPanel(
    onPhotos: () -> Unit,
    onCamera: () -> Unit,
    onDocument: () -> Unit,
    onPickRecent: (android.net.Uri) -> Unit,
    fullSize: Boolean,
    onFullSize: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val ctx = LocalContext.current
    var granted by remember { mutableStateOf(hasMediaRead(ctx)) }
    var roll by remember { mutableStateOf(emptyList<android.net.Uri>()) }
    val askMedia = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        granted = ok
    }
    LaunchedEffect(granted) {
        roll = if (granted) withContext(Dispatchers.IO) { recentMedia(ctx) } else emptyList()
    }
    val soon = { what: String ->
        android.widget.Toast.makeText(ctx, "$what isn't built yet", android.widget.Toast.LENGTH_SHORT).show()
    }
    // Pull the handle down to put the panel away.
    val closeAfter = with(LocalDensity.current) { 56.dp.toPx() }
    var pulled by remember { mutableFloatStateOf(0f) }

    Column(
        Modifier.fillMaxWidth().height(ATTACH_PANEL_HEIGHT)
            .clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)).background(Color(0xFFF2F3F5)),
    ) {
        Box(
            Modifier.fillMaxWidth().draggable(
                rememberDraggableState { d -> pulled = (pulled + d).coerceAtLeast(0f) },
                Orientation.Vertical,
                onDragStopped = { if (pulled > closeAfter) onDismiss(); pulled = 0f },
            ).padding(top = 10.dp, bottom = 14.dp),
            contentAlignment = Alignment.Center,
        ) { Box(Modifier.size(width = 40.dp, height = 4.dp).clip(CircleShape).background(Color(0xFFCFD5DC))) }
        // The tiles, the full-size switch and the recent photos scroll as one.
        androidx.compose.foundation.lazy.grid.LazyVerticalGrid(
            columns = androidx.compose.foundation.lazy.grid.GridCells.Fixed(4),
            modifier = Modifier.fillMaxWidth().weight(1f),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
          item(span = { GridItemSpan(maxLineSpan) }) {
          Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                AttachTile(Icons.Filled.PhotoLibrary, "Photos", Color(0xFF2E9BF6), onPhotos)
                AttachTile(Icons.Filled.PhotoCamera, "Camera", Color(0xFF4A5560), onCamera)
                AttachTile(Icons.Filled.LocationOn, "Location", Color(0xFF16B27A)) { soon("Location") }
                AttachTile(Icons.Filled.AccountCircle, "Contact", Color(0xFF6B7784)) { soon("Contact") }
            }
            Spacer(Modifier.height(14.dp))
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                AttachTile(Icons.Filled.InsertDriveFile, "Document", Color(0xFF2E9BF6), onDocument)
                AttachTile(Icons.Filled.BarChart, "Poll", Color(0xFFF0A32E)) { soon("Polls") }
                AttachTile(Icons.Filled.CalendarMonth, "Event", Color(0xFFE0403A)) { soon("Events") }
                AttachTile(Icons.Filled.AutoAwesome, "AI images", Color(0xFF2E9BF6)) { soon("AI images") }
            }
            Spacer(Modifier.height(16.dp))
            // Photos go out resized unless this is on; a document is always sent untouched.
            Row(
                Modifier.fillMaxWidth().clickable { onFullSize(!fullSize) }.padding(horizontal = 20.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    if (fullSize) Icons.Filled.CheckCircle else Icons.Filled.RadioButtonUnchecked,
                    null, tint = if (fullSize) Blue else Sub, modifier = Modifier.size(19.dp),
                )
                Spacer(Modifier.width(9.dp))
                Text("Send photos at full size", color = Ink, fontSize = 13.sp)
            }
            Spacer(Modifier.height(10.dp))
          }
          }
          if (!granted) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Row(
                    Modifier.fillMaxWidth().clickable { askMedia.launch(MEDIA_READ_PERMISSION) }
                        .padding(horizontal = 20.dp, vertical = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Filled.PhotoLibrary, null, tint = Blue, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(10.dp))
                    Text("Show my recent photos here", color = Blue, fontSize = 13.sp)
                }
            }
          } else {
            items(roll.size) { i -> RollThumb(roll[i]) { onPickRecent(roll[i]) } }
          }
        }
    }
}

/** The + panel's height: about a keyboard's, so the message box stays where typing left it. */
private val ATTACH_PANEL_HEIGHT = 330.dp

/**
 * The second sheet, behind Document.
 *
 * The limit in the subtitle is the real one the core enforces, not a round marketing number —
 * see MAX_STREAM_BYTES (FastMedia.kt) and seal-ffi's MAX_STREAM_MEDIA_BYTES.
 */
@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun DocumentSheet(
    onFiles: () -> Unit,
    onPhotoVideo: () -> Unit,
    onScan: () -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Color(0xFFF2F3F5)) {
        Column(Modifier.fillMaxWidth().padding(bottom = 30.dp)) {
            Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Choose document", color = Ink, fontSize = 21.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(5.dp))
                    Text("Send original files up to ${MAX_STREAM_BYTES / (1024 * 1024)} MB.", color = Sub, fontSize = 15.sp)
                }
                Box(
                    Modifier.align(Alignment.TopEnd).size(38.dp).clip(CircleShape)
                        .background(Color(0xFFE4E6E9)).clickable(onClick = onDismiss),
                    contentAlignment = Alignment.Center,
                ) { Icon(Icons.Filled.Close, "Close", tint = Ink, modifier = Modifier.size(20.dp)) }
            }
            Spacer(Modifier.height(20.dp))
            Column(
                Modifier.padding(horizontal = 14.dp).clip(RoundedCornerShape(20.dp)).background(Color.White),
            ) {
                DocRow(Icons.Outlined.InsertDriveFile, "Choose from files", onFiles)
                Box(Modifier.padding(start = 58.dp).fillMaxWidth().height(1.dp).background(Hair))
                DocRow(Icons.Outlined.Image, "Choose photo or video", onPhotoVideo)
                Box(Modifier.padding(start = 58.dp).fillMaxWidth().height(1.dp).background(Hair))
                DocRow(Icons.Outlined.DocumentScanner, "Scan document", onScan)
            }
        }
    }
}

@Composable
private fun DocRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 18.dp, vertical = 17.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = Ink, modifier = Modifier.size(24.dp))
        Spacer(Modifier.width(16.dp))
        Text(label, color = Ink, fontSize = 17.sp)
    }
}

/** One camera-roll thumbnail. Decoded small, and only while it is on screen. */
@Composable
private fun RollThumb(uri: android.net.Uri, onClick: () -> Unit) {
    val ctx = LocalContext.current
    var bmp by remember(uri) { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(uri) {
        bmp = withContext(Dispatchers.IO) {
            runCatching {
                if (android.os.Build.VERSION.SDK_INT >= 29) {
                    ctx.contentResolver.loadThumbnail(uri, android.util.Size(256, 256), null)
                } else {
                    // Pre-29 has no loadThumbnail; decode the file downsampled instead.
                    ctx.contentResolver.openInputStream(uri)?.use { ins ->
                        android.graphics.BitmapFactory.decodeStream(
                            ins, null,
                            android.graphics.BitmapFactory.Options().apply { inSampleSize = 8 },
                        )
                    }
                }
            }.getOrNull()
        }
    }
    Box(
        Modifier.aspectRatio(1f).background(Color(0xFFE3E9EF)).clickable(onClick = onClick),
    ) {
        bmp?.let {
            Image(
                bitmap = it.asImageBitmap(), contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = androidx.compose.ui.layout.ContentScale.Crop,
            )
        }
    }
}

@Composable
private fun AttachTile(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    tint: Color,
    onClick: () -> Unit,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.clickable(onClick = onClick)) {
        Box(
            Modifier.size(60.dp).clip(RoundedCornerShape(20.dp)).background(Color.White),
            contentAlignment = Alignment.Center,
        ) { Icon(icon, label, tint = tint, modifier = Modifier.size(27.dp)) }
        Spacer(Modifier.height(6.dp))
        Text(label, color = Ink, fontSize = 12.sp)
    }
}

@Composable
private fun DateChip(text: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.Center) {
        Box(
            Modifier.background(Color.White, RoundedCornerShape(12.dp)).padding(horizontal = 12.dp, vertical = 4.dp),
        ) { Text(text, color = Sub, fontSize = 12.sp) }
    }
}

/** Wall-clock seconds, ticking once a second, for countdowns and destroy deadlines. */
@Composable
private fun rememberNowSeconds(): Long {
    var now by remember { mutableStateOf(System.currentTimeMillis() / 1000) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000)
            now = System.currentTimeMillis() / 1000
        }
    }
    return now
}

/** mm:ss for a countdown; falls back to h/d for long windows. */
private fun countdown(secondsLeft: Long): String {
    val s = secondsLeft.coerceAtLeast(0)
    return when {
        s >= 86400 -> "${s / 86400}d ${(s % 86400) / 3600}h"
        s >= 3600 -> "${s / 3600}h ${(s % 3600) / 60}m"
        else -> "%d:%02d".format(s / 60, s % 60)
    }
}

/**
 * Burns the content away: it shrinks and fades while puffs of smoke rise off it, then
 * `onFinished` fires so the caller can drop the message for good.
 */
@Composable
private fun SmokeDestroy(onFinished: () -> Unit, content: @Composable () -> Unit) {
    val p = remember { androidx.compose.animation.core.Animatable(0f) }
    LaunchedEffect(Unit) {
        p.animateTo(1f, androidx.compose.animation.core.tween(1500, easing = androidx.compose.animation.core.LinearEasing))
        onFinished()
    }
    Box {
        Box(
            Modifier.graphicsLayer {
                alpha = (1f - p.value * 1.35f).coerceIn(0f, 1f)
                val shrink = 1f - 0.14f * p.value
                scaleX = shrink; scaleY = shrink
            }
        ) { content() }

        // puffs: deterministic per-index so they don't jitter between recompositions
        Canvas(Modifier.matchParentSize()) {
            val t = p.value
            for (i in 0 until 14) {
                val seed = i * 7919
                val fx = ((seed % 100) / 100f)                 // horizontal position 0..1
                val drift = (((seed / 100) % 100) / 100f - 0.5f) // sideways drift
                val delay = (i % 5) * 0.08f
                val local = ((t - delay) / (1f - delay)).coerceIn(0f, 1f)
                if (local <= 0f) continue
                val r = size.minDimension * (0.06f + 0.16f * local)
                val cx = size.width * fx + drift * size.width * 0.35f * local
                val cy = size.height * (0.85f - 1.05f * local)
                drawCircle(
                    color = Color(0xFF9AA5B1).copy(alpha = (0.42f * (1f - local)).coerceAtLeast(0f)),
                    radius = r,
                    center = androidx.compose.ui.geometry.Offset(cx, cy),
                )
            }
        }
    }
}

/** The locked card: a lock and a live countdown, and deliberately NO hint of the content —
 *  the preview is sealed inside the manifest, which cannot be opened before the window. */
@Composable
private fun LockedContent(m: Msg, now: Long, caption: String = "") {
    Column(horizontalAlignment = Alignment.Start) {
        Column(
            Modifier.size(width = 220.dp, height = 160.dp).clip(RoundedCornerShape(12.dp))
                .background(Color(0xFFE3E9EF)),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(Icons.Filled.Lock, null, tint = Sub, modifier = Modifier.size(30.dp))
            Spacer(Modifier.height(8.dp))
            Text(countdown(m.revealAt - now), color = Ink, fontSize = 26.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(4.dp))
            // A timelocked TEXT gets the same sealed card as a photo — the recipient sees that
            // something is waiting and when it opens, but never a hint of what it says.
            Text(
                if (m.kind == Kind.IMAGE) "Photo · opens in" else "Message · opens in",
                color = Sub, fontSize = 12.sp,
            )
        }
        // the sender's own caption stays readable — they wrote it; only the picture is sealed
        if (caption.isNotBlank() && caption != "Photo" && caption != "Video") {
            Spacer(Modifier.height(6.dp))
            Text(caption, color = Ink, fontSize = 15.sp, modifier = Modifier.widthIn(max = 220.dp))
        }
    }
}

/** The other person is typing to us: three dots rising in turn, in an incoming bubble. */
@Composable
private fun TypingBubble() {
    val t = rememberInfiniteTransition(label = "typing")
    // 0..3 over 1.2 s: dot i is lifted while the phase is between i and i + 1
    val phase by t.animateFloat(
        0f, 3f, infiniteRepeatable(tween(1200, easing = LinearEasing), RepeatMode.Restart), label = "dots",
    )
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Row(
            Modifier
                .clip(RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp, bottomStart = 4.dp, bottomEnd = 18.dp))
                .background(Incoming)
                .padding(horizontal = 14.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            repeat(3) { i ->
                val d = (phase - i + 3f) % 3f
                val lift = if (d < 1f) kotlin.math.sin(d * Math.PI).toFloat() else 0f
                Box(
                    Modifier
                        .offset(y = (-3f * lift).dp)
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(Sub.copy(alpha = 0.45f + 0.55f * lift)),
                )
            }
        }
    }
}

/**
 * A long press anywhere on it, even over a photo or file that opens on a tap (whose tap is then not
 * made): seen before they see it (the Initial pass). Moving first (a scroll) is not one.
 */
private fun Modifier.onLongPress(action: () -> Unit): Modifier = composed {
    val act by rememberUpdatedState(action)
    pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val slop = viewConfiguration.touchSlop
            val ended = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                while (true) {
                    val e = awaitPointerEvent(PointerEventPass.Initial)
                    val c = e.changes.firstOrNull { it.id == down.id } ?: break
                    if (!c.pressed || (c.position - down.position).getDistance() > slop) break
                }
                true
            }
            if (ended == null) {
                act()
                // the rest of this press is mine: no tap for what's under it
                while (true) {
                    val e = awaitPointerEvent(PointerEventPass.Initial)
                    e.changes.forEach { it.consume() }
                    if (e.changes.none { it.pressed }) break
                }
            }
        }
    }
}

/** A pinned message in the bar: who (in a group, or me) and its first line, or what it is. */
private fun pinLine(m: Msg, group: Boolean): String {
    val what = when (m.kind) {
        Kind.IMAGE -> if (m.mediaMime.startsWith("video")) "🎥 " + m.text.ifBlank { "Video" } else "📷 " + m.text.ifBlank { "Photo" }
        Kind.FILE -> "📄 " + m.text
        Kind.VOICE -> "🎤 Voice message"
        Kind.TEXT -> m.text
    }.lineSequence().firstOrNull().orEmpty()
    val who = when {
        !m.incoming -> "You: "
        group && m.from.isNotBlank() -> "${m.from}: "
        else -> ""
    }
    return who + what
}

/**
 * The pinned messages bar under a chat's header (Pins.kt): the one at [at] of [msgs], newest pin
 * first; with several, a small bar for each on the left, the one shown lit. Tap: go to it. Press and
 * hold: go to it, or unpin it.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PinnedBar(msgs: List<Msg>, at: Int, group: Boolean, onTap: () -> Unit, onUnpin: () -> Unit) {
    val m = msgs[at]
    var menu by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier.fillMaxWidth().background(Color.White)
                .combinedClickable(onClick = onTap, onLongClick = { menu = true })
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (msgs.size > 1) {
                Column(Modifier.height(32.dp).width(3.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    msgs.indices.forEach { i ->
                        Box(Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(2.dp)).background(if (i == at) Blue else Hair))
                    }
                }
                Spacer(Modifier.width(10.dp))
            }
            Icon(Icons.Filled.PushPin, null, tint = Sub, modifier = Modifier.size(17.dp))
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    if (msgs.size > 1) "Pinned message ${at + 1} of ${msgs.size}" else "Pinned message",
                    color = Blue, fontSize = 12.sp, lineHeight = 15.sp, fontWeight = FontWeight.SemiBold,
                )
                Text(pinLine(m, group), color = Ink, fontSize = 14.sp, lineHeight = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        DropdownMenu(menu, onDismissRequest = { menu = false }, modifier = Modifier.background(Color.White)) {
            DropdownMenuItem(text = { Text("Go to message", color = Ink) }, onClick = { menu = false; onTap() })
            DropdownMenuItem(
                text = { Text("Unpin", color = Ink) },
                leadingIcon = { Icon(Icons.Outlined.PushPin, null, tint = Ink) },
                onClick = { menu = false; onUnpin() },
            )
        }
    }
    Box(Modifier.fillMaxWidth().height(1.dp).background(Hair))
}

@Composable
private fun Bubble(
    m: Msg,
    now: Long = 0L,
    pinned: Boolean = false,
    /** My identity: a quote of my own message says "You" (Respond.kt). */
    me: String = "",
    /** The quote tapped: go to the message it answers. */
    onQuote: (() -> Unit)? = null,
    /** The name this phone knows a quoted writer by. */
    nameOf: (String) -> String? = { null },
    /** A post to a circle, in Chat (Circles.kt): its circle ("Announcement", "Daily"), marked; "" = none. */
    tag: String = "",
    onDestroyed: () -> Unit = {},
) {
    val align = if (m.incoming) Alignment.Start else Alignment.End
    val bg = if (m.incoming) Incoming else Outgoing
    val shape = RoundedCornerShape(
        topStart = 18.dp, topEnd = 18.dp,
        bottomStart = if (m.incoming) 4.dp else 18.dp,
        bottomEnd = if (m.incoming) 18.dp else 4.dp,
    )
    // Self-destruct: the burn plays on both sides. The countdown shows on mine, and on theirs too
    // when it counts from opening (TimedMessage.kt): they should see it is going.
    val destroying = m.destroyAt > 0 && now > 0 && now >= m.destroyAt
    val showDestroyClock = (!m.incoming || m.burnAfter != 0L) && m.destroyAt > 0 && now > 0 && !destroying
    // Mine, not opened yet: it goes this long after they open it.
    val burnWaiting = !m.incoming && m.burnAfter != 0L && m.destroyAt == 0L && !m.viewed && m.state == State.OPENED
    // View once, seen: here until the chat is left.
    val onceSeen = m.viewed && m.burnAfter == BURN_VIEW_ONCE
    // The SENDER's own copy of an "opens later" item: they own the picture, but it must not
    // look like an ordinary sent photo — it is sealed shut for the recipient until revealAt.
    val stillSealed = !m.incoming && m.revealAt > 0 && now > 0 && now < m.revealAt
    // The sender watches the same countdown, so their own copy earns the halo the moment it
    // opens. Derived from the clock rather than a flag — there is no locked placeholder to
    // replace on this side, the bubble simply stops being sealed.
    val senderJustOpened = !m.incoming && m.revealAt > 0 && now > 0 &&
        now - m.revealAt in 0 until (REVEAL_GLOW_MILLIS / 1000)

    Column(Modifier.fillMaxWidth().padding(vertical = 3.dp), horizontalAlignment = align) {
        val body: @Composable () -> Unit = {
            Box(
                Modifier.widthIn(max = 300.dp).clip(shape).background(bg)
                    .then(if (tag.isNotBlank() && !m.deleted) Modifier.border(1.5.dp, Blue.copy(alpha = 0.45f), shape) else Modifier)
                    .padding(10.dp),
            ) {
              Column {
                // a post to a circle (Circles.kt): "📢 ANNOUNCEMENT", "DAILY"
                if (tag.isNotBlank() && !m.deleted) PostTag(tag, announcement = m.section == SEC_ANN)
                // In a group: who sent it, in their own colour.
                if (m.incoming && m.from.isNotBlank()) {
                    Text(
                        m.from, color = avatarColor(m.from), fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(bottom = 3.dp),
                    )
                }
                // a reply: the message it answers; a forwarded message: "Forwarded" (Respond.kt)
                if (m.kind == Kind.TEXT) m.quote?.let { QuoteBlock(it, me, m.incoming, onQuote, nameOf) }
                when {
                    m.deleted -> DeletedContent(m) // deleted for everyone (Edits.kt)
                    m.state == State.SEALING -> SealingContent(m)
                    m.state == State.LOCKED -> LockedContent(m, now)
                    // Sealed and not yet open: show the lock card on the SENDER's side too.
                    // A translucent scrim still let the picture read straight through it.
                    stillSealed && m.kind == Kind.IMAGE -> LockedContent(m, now, caption = m.text)
                    m.kind == Kind.IMAGE -> ImageContent(m, glow = m.justRevealed || senderJustOpened)
                    m.kind == Kind.FILE -> FileContent(m)
                    m.kind == Kind.VOICE -> VoiceContent(m)
                    else -> TextContent(m)
                }
              }
            }
        }
        if (destroying) SmokeDestroy(onFinished = onDestroyed, content = body) else body()

        // pinned in this chat (Pins.kt)
        if (pinned) {
            Row(Modifier.padding(top = 3.dp, start = 4.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.PushPin, null, tint = Sub, modifier = Modifier.size(12.dp))
                Spacer(Modifier.width(3.dp))
                Text("Pinned", color = Sub, fontSize = 11.sp)
            }
        }
        if (m.state == State.SEALING) {
            Row(Modifier.padding(top = 3.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Autorenew, null, tint = Sub, modifier = Modifier.size(12.dp))
                Spacer(Modifier.width(4.dp))
                Text(if (m.mode == "FAST") "Pre-confirming…" else "Sealing…", color = Sub, fontSize = 11.sp)
            }
        }
        if (stillSealed) {
            Row(Modifier.padding(top = 3.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Lock, null, tint = Blue, modifier = Modifier.size(12.dp))
                Spacer(Modifier.width(4.dp))
                Text("Sealed · opens in ${countdown(m.revealAt - now)}", color = Blue, fontSize = 11.sp)
            }
        }
        if (showDestroyClock) {
            Row(Modifier.padding(top = 3.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                BurstIcon(Modifier.size(13.dp))
                Spacer(Modifier.width(4.dp))
                Text("Disappears in ${countdown(m.destroyAt - now)}", color = Color(0xFFE0703A), fontSize = 11.sp)
            }
        }
        if (burnWaiting || onceSeen) {
            Row(Modifier.padding(top = 3.dp, end = 4.dp, start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                BurstIcon(Modifier.size(13.dp))
                Spacer(Modifier.width(4.dp))
                Text(
                    when {
                        onceSeen -> "View once · gone when you leave this chat"
                        m.burnAfter == BURN_VIEW_ONCE -> "View once · gone after it's opened"
                        else -> "Disappears ${burnShort(m.burnAfter)} after it's opened"
                    },
                    color = Color(0xFFE0703A), fontSize = 11.sp,
                )
            }
        }
    }
}

@Composable
private fun TextContent(m: Msg) {
    // Timestamp + read marker ride at the END of the message, on the same line as the last word
    // whenever there is room for them — the way every messenger does it. They only drop onto a
    // line of their own when the last line is too full to take them.
    //
    // A Column can't express that: it would always give the meta its own row. So this measures
    // both and decides. The width of the final rendered text line comes from the text's own
    // layout result; reading that state inside measure() re-runs this block when it arrives.
    var lastLineWidth by remember(m.text) { mutableStateOf(-1f) }
    val gapPx = with(LocalDensity.current) { 8.dp.toPx() }

    Layout(
        content = {
            Text(
                m.text, color = Ink, fontSize = 15.sp,
                onTextLayout = { r ->
                    val w = if (r.lineCount > 0) r.getLineRight(r.lineCount - 1) else 0f
                    if (w != lastLineWidth) lastLineWidth = w
                },
            )
            MetaRow(m)
        }
    ) { measurables, constraints ->
        val meta = measurables[1].measure(constraints.copy(minWidth = 0, minHeight = 0))
        val text = measurables[0].measure(constraints.copy(minWidth = 0, minHeight = 0))

        // -1 means the text hasn't reported its layout yet (first pass only). Assume the meta
        // needs its own line until we know better, so nothing ever renders overlapped.
        val trailing = lastLineWidth + gapPx + meta.width
        val inline = lastLineWidth >= 0f && trailing <= constraints.maxWidth

        val w = if (inline) max(text.width, trailing.roundToInt()) else max(text.width, meta.width)
        val h = if (inline) text.height else text.height + meta.height
        layout(w.coerceAtMost(constraints.maxWidth), h) {
            text.place(0, 0)
            // Bottom-aligned: the meta is smaller than the body type, so sitting it on the
            // text's baseline-ish bottom edge is what reads as "on the same line".
            meta.place(w - meta.width, h - meta.height)
        }
    }
}

/** Deleted for everyone (Edits.kt): a gap with its time, in the message's place. */
@Composable
private fun DeletedContent(m: Msg) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Outlined.Block, null, tint = Sub, modifier = Modifier.size(15.dp))
        Spacer(Modifier.width(6.dp))
        Text(
            if (m.incoming) "This message was deleted" else "You deleted this message",
            color = Sub, fontSize = 14.sp, fontStyle = FontStyle.Italic,
            modifier = Modifier.weight(1f, fill = false),
        )
        Spacer(Modifier.width(8.dp))
        Text(m.time, color = Sub, fontSize = 11.sp, maxLines = 1, softWrap = false)
    }
}

@Composable
private fun SealingContent(m: Msg) {
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.Lock, null, tint = Sub, modifier = Modifier.size(15.dp))
            Spacer(Modifier.width(8.dp))
            Text(
                if (m.mode == "FAST") "Waiting for pre-confirms" else "Waiting for finality",
                color = Sub, fontSize = 14.sp,
            )
        }
        Row(Modifier.align(Alignment.End).padding(top = 4.dp)) {
            Text(m.time, color = Sub, fontSize = 11.sp)
        }
    }
}

/** How long the reveal halo runs before fading out and stopping. */
private const val REVEAL_GLOW_MILLIS = 9_000L

/**
 * A band of colour that travels behind a photo for a few seconds after its timelock opens.
 *
 * It stops on its own. An infinite animation left running inside a scrolling list costs frames
 * for as long as the bubble exists, and there are potentially many of them in a transcript.
 */
@Composable
private fun RevealHalo(modifier: Modifier = Modifier) {
    var lit by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) { delay(REVEAL_GLOW_MILLIS); lit = false }
    val alpha by animateFloatAsState(
        targetValue = if (lit) 1f else 0f,
        animationSpec = tween(1400),
        label = "haloFade",
    )
    // Once faded, drop the whole thing so the transition stops ticking.
    if (alpha <= 0.02f) return

    val t = rememberInfiniteTransition(label = "halo")
    val shift by t.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(2600, easing = LinearEasing), RepeatMode.Restart),
        label = "haloShift",
    )
    Canvas(modifier) {
        // Mirror tiling makes the band seamless, so sliding the gradient's origin across one
        // full width reads as continuous travel rather than a jump at the wrap.
        val span = size.width
        drawRoundRect(
            brush = Brush.linearGradient(
                colors = listOf(
                    Color(0xFF2E9BF6), Color(0xFF7B61FF), Color(0xFFFF6FB5),
                    Color(0xFFFFC46B), Color(0xFF2E9BF6),
                ),
                start = androidx.compose.ui.geometry.Offset(-span + span * shift, 0f),
                end = androidx.compose.ui.geometry.Offset(span * shift, size.height),
                tileMode = androidx.compose.ui.graphics.TileMode.Mirror,
            ),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(18.dp.toPx()),
            alpha = alpha * 0.85f,
        )
    }
}

@Composable
private fun ImageContent(m: Msg, glow: Boolean = false) {
    val ctx = LocalContext.current
    val isVideo = m.mediaMime.startsWith("video")
    // Decode the DECRYPTED local file. Nothing here ever touches the network — by this
    // point the bytes exist in readable form only on this device.
    val bmp = remember(m.mediaPath) {
        if (m.mediaPath.isBlank()) null
        else runCatching {
            if (isVideo) {
                android.media.MediaMetadataRetriever().use { it.setDataSource(m.mediaPath); it.getFrameAtTime(0) }
            } else {
                android.graphics.BitmapFactory.decodeFile(m.mediaPath, android.graphics.BitmapFactory.Options().apply { inSampleSize = 2 })
            }
        }.getOrNull()
    }
    Column {
      Box(contentAlignment = Alignment.Center) {
        // The halo sits BEHIND the picture and slightly proud of it, so what you see is colour
        // moving around the edges rather than a tint laid over the photo itself.
        if (glow) {
            RevealHalo(Modifier.size(width = 238.dp, height = 178.dp).blur(18.dp))
        }
        Box(
            Modifier.size(width = 220.dp, height = 160.dp).clip(RoundedCornerShape(12.dp))
                .background(Color(0xFFDDE4EA))
                .then(if (isVideo && m.mediaPath.isNotBlank()) Modifier.clickable { openExternally(ctx, m.mediaPath, m.mediaMime) } else Modifier),
            contentAlignment = Alignment.Center,
        ) {
            if (bmp != null) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = if (isVideo) "Video" else "Photo",
                    modifier = Modifier.fillMaxSize(),
                    contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                )
            } else {
                // no decrypted file yet (placeholder / demo threads)
                Box(
                    Modifier.fillMaxSize()
                        .background(Brush.verticalGradient(listOf(Color(0xFFF6B26B), Color(0xFF6FA8DC), Color(0xFF2E5B8A))))
                )
            }
            if (isVideo) {
                Box(Modifier.size(46.dp).background(Color(0x99000000), CircleShape), contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.PlayArrow, "Play", tint = Color.White, modifier = Modifier.size(30.dp))
                }
            }
            Row(Modifier.align(Alignment.BottomEnd).padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(m.time, color = Color.White, fontSize = 11.sp)
                Spacer(Modifier.width(3.dp))
                // Photos overlay their own status corner rather than using MetaRow, so the read
                // indicator has to be added here too — otherwise a sent photo kept showing the
                // green "sealed" badge and never reported read, unlike every text message.
                if (!m.incoming) {
                    Text(
                        "R",
                        color = if (m.read) Blue else Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                    )
                } else {
                    SealBadge()
                }
            }
        }
      }
        // the caption travelled sealed inside the manifest, so it is as private as the pixels
        val caption = m.text
        if (caption.isNotBlank() && caption != "Photo" && caption != "Video") {
            Spacer(Modifier.height(6.dp))
            Text(caption, color = Ink, fontSize = 15.sp, modifier = Modifier.widthIn(max = 220.dp))
        }
    }
}

/** Hand a decrypted file to a player/viewer via a FileProvider-free content-less intent. */
internal fun openExternally(ctx: Context, path: String, mime: String) {
    runCatching {
        val f = java.io.File(path)
        val uri = androidx.core.content.FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f)
        ctx.startActivity(
            android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        )
    }
}

/** A document: name, size, and a tap that hands the DECRYPTED file to a viewer app. */
@Composable
private fun FileContent(m: Msg) {
    val ctx = LocalContext.current
    Column {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .then(if (m.mediaPath.isNotBlank()) Modifier.clickable { openExternally(ctx, m.mediaPath, m.mediaMime) } else Modifier)
                .widthIn(max = 240.dp),
        ) {
            Box(
                Modifier.size(38.dp).clip(RoundedCornerShape(10.dp)).background(Color(0xFFE3E9EF)),
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Filled.InsertDriveFile, null, tint = Blue, modifier = Modifier.size(21.dp)) }
            Spacer(Modifier.width(10.dp))
            Column {
                Text(m.text, color = Ink, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                val size = sizeLabel(m.mediaSize)
                if (size.isNotBlank()) Text(size, color = Sub, fontSize = 11.sp)
            }
        }
        MetaRow(m, Modifier.align(Alignment.End))
    }
}

@Composable
private fun VoiceContent(m: Msg) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Filled.PlayArrow, null, tint = Blue, modifier = Modifier.size(26.dp))
        Spacer(Modifier.width(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            listOf(8, 16, 11, 20, 13, 22, 9, 17, 12, 7, 15, 10).forEach { h ->
                Box(Modifier.padding(horizontal = 1.dp).size(width = 3.dp, height = h.dp).background(Blue, RoundedCornerShape(2.dp)))
            }
        }
        Spacer(Modifier.width(8.dp))
        Text("0:18", color = Sub, fontSize = 12.sp)
        Spacer(Modifier.width(8.dp))
        Text(m.time, color = Sub, fontSize = 11.sp)
        Spacer(Modifier.width(3.dp))
        SealBadge()
    }
}

@Composable
private fun MetaRow(m: Msg, modifier: Modifier = Modifier) {
    // Deliberately NOT fillMaxWidth: this row sits inside a bubble whose max width is 300.dp,
    // and filling stretched every bubble to that maximum — a three-letter message got the same
    // slab as a paragraph. Wrapping content lets the bubble size to its widest child instead.
    Row(modifier.padding(top = 2.dp), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
        // only while it is still sealed: once open there is nothing to wait for
        if (m.revealAt > System.currentTimeMillis() / 1000) {
            Icon(Icons.Filled.Schedule, null, tint = Blue, modifier = Modifier.size(11.dp))
            Spacer(Modifier.width(3.dp))
            Text("Opens in ${relLabel(m.revealAt)}", color = Blue, fontSize = 10.sp)
            Spacer(Modifier.width(6.dp))
        } else if (m.destroyAt > 0) {
            Text("💥 ${relLabel(m.destroyAt)}", color = Color(0xFFE0403A), fontSize = 10.sp)
            Spacer(Modifier.width(6.dp))
        }
        m.sealedFor?.let {
            Icon(Icons.Filled.Lock, null, tint = Blue, modifier = Modifier.size(11.dp))
            Spacer(Modifier.width(3.dp))
            Text("Sealed for $it", color = Blue, fontSize = 10.sp)
            Spacer(Modifier.width(6.dp))
        }
        // its writer changed its words (Edits.kt)
        if (m.edited) {
            Text("Edited", color = Sub, fontSize = 11.sp)
            Spacer(Modifier.width(5.dp))
        }
        Text(m.time, color = Sub, fontSize = 11.sp)
        // Read status on our own messages: a grey R once delivered, blue once the recipient has
        // opened it and sent a receipt back. An R rather than ticks, because ticks read as
        // "delivered" in every other messenger and this is specifically about being READ.
        //
        // This used to be gated on `sealedFor == null`, but every real sent message carries a
        // `sealedFor`, so the indicator only ever appeared on the demo thread — a real message
        // could never show read status at all.
        // Always on our own messages — including ones restored from the transcript, which come
        // back with sealedFor = null and state = OPENED and so used to fall into the green
        // "sealed" badge instead, hiding read status the moment the chat was reopened.
        if (!m.incoming) {
            Spacer(Modifier.width(4.dp))
            Text(
                "R",
                color = if (m.read) Blue else Sub,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}

@Composable
private fun SealBadge() {
    Box(Modifier.size(16.dp).background(Green, CircleShape), contentAlignment = Alignment.Center) {
        Icon(Icons.Filled.Check, "Sealed", tint = Color.White, modifier = Modifier.size(11.dp))
    }
}

@Composable
private fun Composer(
    value: String,
    onChange: (String) -> Unit,
    timerLabel: String?,
    onClock: () -> Unit,
    onClearTimer: () -> Unit,
    onPlus: () -> Unit,
    onAttach: () -> Unit,
    onSend: () -> Unit,
    attachment: android.net.Uri? = null,
    onClearAttachment: () -> Unit = {},
    /** What a staged video is doing right now ("Sending ahead · 4.2 MB"), or null. */
    attachmentNote: String? = null,
    /** The clock's panel is up, and what is in it (TimedPanel, TimedMessage.kt). */
    timerOpen: Boolean = false,
    timerPanel: @Composable () -> Unit = {},
    /** The + panel is open in place of the keyboard, what is in it (AttachPanel), and how it closes. */
    attachOpen: Boolean = false,
    attachPanel: @Composable () -> Unit = {},
    /** Puts the + panel or the folder away (whichever is open). */
    onCloseAttach: () -> Unit = {},
    /** The chat's folder, open in the same place (ChatFilesPanel). */
    filesOpen: Boolean = false,
    filesPanel: @Composable () -> Unit = {},
    /** Goes up by one to put the cursor in the message box with the keyboard up (Reply, Respond.kt). */
    focusTick: Int = 0,
    /** What the empty message box says: "Message", or in a circle "Announce to everyone…" (Circles.kt). */
    hint: String = "Message",
) {
  val ctx = LocalContext.current
  val keyboard = LocalSoftwareKeyboardController.current
  val focus = LocalFocusManager.current
  val field = remember { FocusRequester() }
  LaunchedEffect(focusTick) {
      if (focusTick > 0) {
          delay(60) // the menu closing first
          runCatching { field.requestFocus() }
          keyboard?.show()
      }
  }
  // With the clock's panel up, the message box becomes the bottom of a sheet: rounded on top,
  // lifted off the chat.
  val corner by animateDpAsState(if (timerOpen) 22.dp else 0.dp, label = "composerCorner")
  val lift by animateDpAsState(if (timerOpen) 18.dp else 0.dp, label = "composerLift")
  val sheet = RoundedCornerShape(topStart = corner, topEnd = corner)
  Column(Modifier.fillMaxWidth().shadow(lift, sheet).background(Color.White, sheet)) {
    AnimatedVisibility(
        visible = timerOpen,
        enter = expandVertically(spring(dampingRatio = 0.85f, stiffness = 420f), expandFrom = Alignment.Bottom) + fadeIn(),
        exit = shrinkVertically(shrinkTowards = Alignment.Bottom) + fadeOut(),
    ) {
        Column {
            timerPanel()
            Spacer(Modifier.height(4.dp))
        }
    }
    // A staged photo/video slides up into the composer and waits there. Whatever is typed
    // becomes its caption, sealed inside the manifest, and both go in ONE item.
    AnimatedVisibility(
        visible = attachment != null,
        enter = slideInVertically { it / 2 } + fadeIn() + expandVertically(),
        exit = slideOutVertically { it / 2 } + fadeOut() + shrinkVertically(),
    ) {
        val uri = attachment
        val thumb = remember(uri) {
            uri?.let {
                runCatching {
                    val mime = ctx.contentResolver.getType(it).orEmpty()
                    if (mime.startsWith("video")) {
                        android.media.MediaMetadataRetriever().use { r ->
                            ctx.contentResolver.openFileDescriptor(it, "r")?.use { fd ->
                                r.setDataSource(fd.fileDescriptor); r.getFrameAtTime(0)
                            }
                        }
                    } else {
                        ctx.contentResolver.openInputStream(it)?.use { ins ->
                            android.graphics.BitmapFactory.decodeStream(
                                ins, null,
                                android.graphics.BitmapFactory.Options().apply { inSampleSize = 4 },
                            )
                        }
                    }
                }.getOrNull()
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box {
                Box(Modifier.size(64.dp).clip(RoundedCornerShape(10.dp)).background(Hair)) {
                    thumb?.let {
                        Image(
                            bitmap = it.asImageBitmap(), contentDescription = "Attached",
                            modifier = Modifier.fillMaxSize(),
                            contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                        )
                    }
                }
                Box(
                    Modifier.align(Alignment.TopEnd).offset(x = 6.dp, y = (-6).dp)
                        .size(22.dp).clip(CircleShape).background(Ink.copy(alpha = 0.75f))
                        .clickable(onClick = onClearAttachment),
                    contentAlignment = Alignment.Center,
                ) { Icon(Icons.Filled.Close, "Remove", tint = Color.White, modifier = Modifier.size(14.dp)) }
            }
            Spacer(Modifier.width(12.dp))
            Column {
                Text("Ready to seal", color = Ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                Text(attachmentNote?.let { "$it · add a caption, then send" } ?: "Add a caption, then send", color = Sub, fontSize = 11.sp)
            }
        }
    }
    if (timerLabel != null && !timerOpen) {
        Row(
            Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.clip(RoundedCornerShape(12.dp)).background(Color(0xFFEAF3FF)).padding(horizontal = 10.dp, vertical = 5.dp),
            ) { Text(timerLabel, color = Blue, fontSize = 12.sp, fontWeight = FontWeight.SemiBold) }
            Spacer(Modifier.width(6.dp))
            Icon(Icons.Filled.Close, "Clear timer", tint = Sub, modifier = Modifier.size(16.dp).clickable(onClick = onClearTimer))
        }
    }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onClock) {
            Box {
                Icon(
                    Icons.Outlined.Schedule, "Timed message",
                    tint = if (timerLabel != null || timerOpen) Blue else Sub, modifier = Modifier.size(24.dp),
                )
                // a dot while the next message is set to open later or self-destruct
                if (timerLabel != null) {
                    Box(
                        Modifier.align(Alignment.TopEnd).offset(x = 2.dp, y = (-1).dp).size(9.dp)
                            .background(Color(0xFFE5483B), CircleShape).border(1.5.dp, Color.White, CircleShape),
                    )
                }
            }
        }
        // `+` opens everything that can be attached, in the keyboard's place (as WhatsApp does), so
        // the message box stays where it is. While it is open the + is a keyboard: back to typing.
        // The camera opens the camera; the gallery is under + (Photos).
        IconButton(onClick = {
            if (attachOpen) {
                onCloseAttach()
                runCatching { field.requestFocus() }
                keyboard?.show()
            } else {
                keyboard?.hide()
                focus.clearFocus()
                onPlus()
            }
        }) {
            if (attachOpen) Icon(Icons.Outlined.Keyboard, "Keyboard", tint = Blue, modifier = Modifier.size(25.dp))
            else Icon(Icons.Filled.Add, "Attach", tint = Sub, modifier = Modifier.size(26.dp))
        }
        IconButton(onClick = onAttach) {
            Icon(Icons.Filled.PhotoCamera, "Camera", tint = Sub, modifier = Modifier.size(23.dp))
        }
        OutlinedTextField(
            value = value,
            onValueChange = onChange,
            placeholder = {
                Text(if (attachment != null) "Add a caption…" else hint, color = Sub, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            },
            leadingIcon = { Icon(Icons.Outlined.EmojiEmotions, null, tint = Sub, modifier = Modifier.size(22.dp)) },
            maxLines = 5,
            shape = RoundedCornerShape(24.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = Color(0xFFF1F4F7),
                unfocusedContainerColor = Color(0xFFF1F4F7),
                focusedBorderColor = Color.Transparent,
                unfocusedBorderColor = Color.Transparent,
                cursorColor = Blue,
                focusedTextColor = Ink,
                unfocusedTextColor = Ink,
            ),
            // Tapping the message box while the + panel is open brings the keyboard instead.
            modifier = Modifier.weight(1f).focusRequester(field)
                .onFocusChanged { if (it.isFocused && (attachOpen || filesOpen)) onCloseAttach() },
        )
        Spacer(Modifier.width(8.dp))
        val active = value.isNotBlank() || attachment != null
        Box(
            Modifier.size(46.dp).background(Blue, CircleShape).clickable(enabled = active, onClick = onSend),
            contentAlignment = Alignment.Center,
        ) {
            Icon(if (active) Icons.Filled.Send else Icons.Filled.Mic, "Send", tint = Color.White, modifier = Modifier.size(22.dp))
        }
    }
    AnimatedVisibility(
        visible = attachOpen,
        enter = expandVertically(spring(dampingRatio = 0.9f, stiffness = 500f), expandFrom = Alignment.Top) + fadeIn(),
        exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut(),
    ) { attachPanel() }
    AnimatedVisibility(
        visible = filesOpen,
        enter = expandVertically(spring(dampingRatio = 0.9f, stiffness = 500f), expandFrom = Alignment.Top) + fadeIn(),
        exit = shrinkVertically(shrinkTowards = Alignment.Top) + fadeOut(),
    ) { filesPanel() }
  }
}

// ─────────────────────────────── avatar ─────────────────────────────────────
/** A round grey button in a chat's top bar (owner's design 2026-12-06). */
@Composable
private fun HeaderCircle(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) {
    Box(
        Modifier.padding(start = 6.dp).size(40.dp).clip(CircleShape).background(Color(0xFFF1F3F5)).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, label, tint = Color(0xFF334155), modifier = Modifier.size(21.dp)) }
}

@Composable
internal fun Avatar(name: String, size: androidx.compose.ui.unit.Dp) {
    Box(
        Modifier.size(size).background(avatarColor(name), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Text(initials(name), color = Color.White, fontSize = (size.value / 2.6f).sp, fontWeight = FontWeight.SemiBold)
    }
}

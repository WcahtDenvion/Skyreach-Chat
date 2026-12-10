package com.denvion.splitseal

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import android.content.Intent
import android.media.projection.MediaProjection
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

// ───────────────────────────── squad live ──────────────────────────────────────
//
// Live video to a group of friends, sealed end to end:
//
//   camera ──▶ ½-second segments (LiveMedia.kt) ──▶ encrypted, signed, chained (seal-ffi
//   live.rs) ──▶ one relay (copies to the other) ──▶ friends' phones follow the streamer's
//   piece list, check every signature and the chain, decrypt, play.
//
// * Only invited friends hold the key. Each gets it in a signed invite wrapped to their phone.
// * Remove someone and the key changes: everyone else gets the new one, the removed phone can
//   still download pieces but can never open them again.
// * Every segment is signed by the streamer and names the one before it. When the live ends,
//   its fingerprint (the last segment's name) goes out as an ordinary sealed message, which the
//   WCAHT chain records: proof of exactly what was streamed, and when.
// * The relays carry ciphertext and piece lists. They never see a key or a picture.
//
// Watchers tell the streamer they are there with the signed note "typing" uses (FastText.kt),
// under the stream's watch id: memory-only on the relays, gone after 15 s.
//
// Live chat: a viewer's message is signed by them and sealed under the live's key into a note in
// the streamer's mailbox (same 15-second store). The streamer's phone checks it (in the squad,
// not removed) and puts it into the next segment as a chat frame, so everyone sees it with the
// picture it was said over, and the live's fingerprint covers it. Viewers check each message's
// own signature as well. Someone removed can't read what is said after, and can't say anything.
//
// Who a live is for (LiveMode): friends you pick, all your contacts, or anyone on Denvion. A
// public live is the same stream, but its key goes into a card signed by the streamer on the
// relays' /lives list (seal-core public_live.rs), so anyone with the app can find and watch it,
// and contacts still get the usual invite. Not secret, but still signed: nobody can fake what
// was shown or said, or post a card for someone else's live.
//
// Kick out and ban. Kick out: off this live. In a live for friends the key changes and their
// phone can't open anything after (as before); in a public live, whose key is on the card, the
// streamer's signed "out" list in every segment (LiveMedia.kt track 4) makes their app close it
// and turn them away if they come back, and their messages and "watching" notes are dropped. Ban:
// the same, and for every later live too until lifted (LiveBans, on the streamer's phone): no
// invite, no key, and on the out list of public lives.
//
// Let back in (during the live; lifts a ban too): off the out list, and a signed notice ("back",
// with the current key) puts the live on their phone again. Someone in a public live who isn't
// my contact can't be sent a notice: the public card lists them under "back" instead. Kick and
// let-back-in notices carry the time they were sent ("at"), so the newest wins in any order.
//
// What a live shows: the camera, or the phone's screen (a game, say) with its sound mixed under
// the microphone (LiveCapture.kt). Either keeps going outside the app (LiveService.kt).

private const val TAG = "Live"

/** Who a live is for. `wire` travels in the live's meta. */
internal enum class LiveMode(val wire: String) {
    PUBLIC("public"),
    CONTACTS("contacts"),
    PICK("private");

    companion object {
        fun of(s: String): LiveMode = values().firstOrNull { it.wire == s } ?: PICK
    }
}

/** A public live's card is repeated this often; one not seen for [CARD_GONE_MS] is over. */
private const val CARD_EVERY_MS = 10_000L
private const val CARD_GONE_MS = 45_000L
/** Viewers from outside my contacts that one public live keeps track of. */
private const val MAX_STRANGERS = 500
/** Room in a public card for the app's meta (seal-core public_live.rs MAX_META). */
private const val CARD_META_MAX = 600

/** A contact who can be invited to (or stream) a live. */
internal data class LiveFriend(val name: String, val identityPub: String, val devicePub: String)

/**
 * A live or a meeting started from a group (by one of its admins): its name and the members to
 * invite, every one picked to start with (owner 2026-12-06), contacts or not.
 */
internal data class LiveGroup(val name: String, val members: List<LiveFriend>, val id: String = "")

/** Invites older than this are not shown: a live that never sent its end notice is long over. */
private const val INVITE_MAX_AGE_S = 6 * 3600L

private fun liveIds(stream: String, part: Int): JSONObject = JSONObject(SealCore.liveIds(stream, part))

private fun randomTag(): String {
    val b = ByteArray(6)
    java.security.SecureRandom().nextBytes(b)
    return b.joinToString("") { "%02x".format(it) }
}

private fun putBlob(relay: String, name: String, bytes: ByteArray): Boolean = try {
    val conn = (java.net.URL("$relay/blob/$name").openConnection() as java.net.HttpURLConnection).apply {
        requestMethod = "PUT"; doOutput = true
        connectTimeout = 4000; readTimeout = 8000
        setRequestProperty("Content-Type", "application/octet-stream")
        setFixedLengthStreamingMode(bytes.size)
    }
    conn.outputStream.use { it.write(bytes) }
    val code = conn.responseCode
    runCatching { (if (code < 400) conn.inputStream else conn.errorStream)?.use { it.readBytes() } }
    code in 200..299
} catch (_: Exception) {
    false
}

private fun getBlob(relay: String, name: String): ByteArray? = try {
    val conn = (java.net.URL("$relay/blob/$name").openConnection() as java.net.HttpURLConnection).apply {
        connectTimeout = 4000; readTimeout = 8000
    }
    if (conn.responseCode == 200) conn.inputStream.use { it.readBytes() } else null
} catch (_: Exception) {
    null
}

/** GET a relay piece list: (http code, body). */
private fun getList(relay: String, id: String): Pair<Int, JSONObject?> = try {
    val conn = (java.net.URL("$relay/pending/$id").openConnection() as java.net.HttpURLConnection).apply {
        connectTimeout = 3000; readTimeout = 4000
    }
    val code = conn.responseCode
    code to (if (code == 200) runCatching { JSONObject(conn.inputStream.bufferedReader().use { it.readText() }) }.getOrNull() else null)
} catch (_: Exception) {
    -1 to null
}

/** Who I am, and the contacts I may watch: set by the app (MainActivity) once known. */
internal object LiveMe {
    @Volatile var identitySeed = ""
    @Volatile var identityPub = ""
    @Volatile var deviceSeed = ""
    @Volatile var devicePub = ""
    @Volatile var tag = ""
    @Volatile var name = ""
    @Volatile var friends: List<LiveFriend> = emptyList()
    /** My groups: a group's admin may invite me to the group's live without being my contact. */
    @Volatile var groups: List<Group> = emptyList()
}

// ───────────────────────────── invites (viewer side) ─────────────────────────────

internal class LiveInvite(
    val stream: String,
    val from: String,
    val fromName: String,
    val fromDevicePub: String,
    val title: String,
    val started: Long,
    /** Listed on the relays for anyone (its key came from the card, or could have). */
    val public: Boolean = false,
    /** The streamer is one of my contacts. */
    val contact: Boolean = true,
    /**
     * Started from this group of mine (its id) by one of its admins, or "": the group's tab on the
     * bar shows the live (owner 2026-12-11). From the invite's signed group tag, checked against my copy of the group.
     */
    val group: String = "",
) {
    val keys = ConcurrentHashMap<Int, String>()
    @Volatile var ended = false
    /** The streamer removed me from this live (their signed notice said so). */
    @Volatile var removed = false
    /** A key came in an invite to me (not only from the public card). */
    @Volatile var invited = false
    /** When (SystemClock) the public card was last seen on a relay, and the viewer count on it. */
    @Volatile var cardAt = 0L
    @Volatile var viewers = -1

    fun keysJson(): String = JSONObject().apply { for ((e, k) in keys) put(e.toString(), k) }.toString()

    val fresh: Boolean
        get() = !ended && System.currentTimeMillis() / 1000 - started < INVITE_MAX_AGE_S &&
            (invited || SystemClock.elapsedRealtime() - cardAt < CARD_GONE_MS)
}

/**
 * One version of the lives list, equal only to itself. An invite changes in place (ended, removed,
 * a new key, the card's viewer count), so a new map holding the same invites compares equal to the
 * old one, and a StateFlow drops an equal value: the screens never heard that a live had ended and
 * its banner stayed up (2026-12-04). Every update is now a new version, so the screens redraw.
 */
private class LivesVersion(lives: Map<String, LiveInvite>) : Map<String, LiveInvite> by lives {
    override fun equals(other: Any?) = this === other
    override fun hashCode() = System.identityHashCode(this)
}

// ─────────────── the chat list's live tile (owner 2026-12-10: "live in square mode") ───────────────
//
// Each live in the row at the top of the chats is a square showing the live: a small picture of the
// streamer's camera (LiveMedia.kt thumbOf, 200 x 200, a ~10 KB JPEG) every 3 s. The streamer seals
// it (seal-ffi live segment: signed, under a key made from the live's key, so it can't pass for a
// segment) and puts it on the nearest relay's blob store; a tiny note, sealed and signed like a
// viewer's message, names the newest one on every relay's short-lived store
// (POST /typing/<tag>, the tag made from the live's id). The chat list looks every 3 s for each
// live it shows, checks the note and the picture are the streamer's, and shows it. Screen lives
// have no camera picture: their tile shows the streamer's initial. Nothing changes on the relays.

private fun liveTagged(domain: String, hex: String): String {
    val d = java.security.MessageDigest.getInstance("SHA-256")
    d.update(domain.toByteArray(Charsets.UTF_8))
    d.update(hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray())
    return d.digest().joinToString("") { "%02x".format(it) }
}

/** The relay tag a live's tile pictures are named under, and the key they're sealed with. */
internal fun liveThumbTag(stream: String) = liveTagged("DSCP-2/live-thumb", stream)

/**
 * What an invite says about the group a live was started from: not the group's id (an invite's
 * meta is signed, not sealed, so the relays read it) but SHA-256("DSCP-2/live-group" 0 id 0 stream),
 * different for every live. Only a member, who knows the id, can tell which group it is.
 */
internal fun liveGroupTag(groupId: String, stream: String): String {
    val d = java.security.MessageDigest.getInstance("SHA-256")
    d.update("DSCP-2/live-group\u0000$groupId\u0000$stream".toByteArray(Charsets.UTF_8))
    return d.digest().joinToString("") { "%02x".format(it) }
}
internal fun liveThumbKey(key: String) = liveTagged("DSCP-2/live-thumb-key", key)

/** The chat list's side: each live's newest tile picture, by stream. */
internal object LiveThumbs {
    val pics = MutableStateFlow<Map<String, ImageBitmap>>(emptyMap())
    /** stream -> the picture (its blob name) shown now. */
    private val shown = ConcurrentHashMap<String, String>()

    /**
     * Look once for these lives' newest pictures. Blocking: an IO thread. [prune]: pictures of lives
     * not in [lives] go (the row's look); the pinned group's tab looks at its one live without it.
     */
    fun poll(lives: List<LiveInvite>, dir: File, prune: Boolean = true) {
        dir.mkdirs()
        val relay = Pieces.relays().firstOrNull() ?: return
        for (inv in lives) {
            if (inv.keys.isEmpty()) continue
            val body = httpGet("$relay/inbox-since/${liveThumbTag(inv.stream)}/0") ?: continue
            val notes = runCatching { JSONObject(body).optJSONArray("typing") }.getOrNull() ?: continue
            var bestN = -1L
            var best = ""
            for (i in 0 until notes.length()) {
                val note = notes.optJSONObject(i)?.toString() ?: continue
                val r = runCatching { JSONObject(SealCore.liveOpenComment(inv.stream, inv.keysJson(), note)) }.getOrNull() ?: continue
                if (!r.optBoolean("ok") || r.optString("from") != inv.from || r.optString("name") != "thumb") continue
                val t = runCatching { JSONObject(r.optString("text")) }.getOrNull() ?: continue
                val name = t.optString("h")
                val n = t.optLong("n")
                if (name.length == 64 && n > bestN) {
                    bestN = n
                    best = name
                }
            }
            if (best.isEmpty() || shown[inv.stream] == best) continue
            if (!Pieces.fetchInto(dir, best, 0)) continue
            val sealed = File(dir, best)
            val out = File(dir, "t-${System.nanoTime()}")
            try {
                val keys = JSONObject().apply { for ((e, k) in inv.keys) put(e.toString(), liveThumbKey(k)) }.toString()
                val r = JSONObject(SealCore.liveOpenSegment(inv.stream, inv.from, keys, sealed.path, out.path))
                if (!r.optBoolean("ok") || r.optString("name") != best) continue
                val b = BitmapFactory.decodeFile(out.path) ?: continue
                shown[inv.stream] = best
                pics.update { it + (inv.stream to b.asImageBitmap()) }
            } catch (_: Exception) {
            } finally {
                sealed.delete()
                out.delete()
            }
        }
        // lives that ended go from the row and their pictures with them
        if (!prune) return
        val now = lives.map { it.stream }.toSet()
        if (pics.value.keys.any { it !in now }) pics.update { m -> m.filterKeys { it in now } }
        shown.keys.retainAll(now)
    }
}

internal object LiveInvites {
    /** stream id -> invite, for lives I was invited to. Set only through [publish]. */
    val active = MutableStateFlow<Map<String, LiveInvite>>(LivesVersion(emptyMap()))

    private fun publish(change: (Map<String, LiveInvite>) -> Map<String, LiveInvite>) {
        active.update { LivesVersion(change(it)) }
    }
    private val handled: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** A mailbox item with a "live" invite or notice. Only contacts' invites count. */
    fun consider(item: JSONObject) {
        val id = item.optString("seal_id")
        if (id.isEmpty() || id in handled || LiveMe.deviceSeed.isBlank()) return
        val live = item.optJSONObject("live") ?: return
        val a = runCatching { JSONObject(SealCore.liveAccept(LiveMe.deviceSeed, live.toString())) }.getOrNull() ?: return
        if (!a.optBoolean("ok")) {
            handled.add(id)
            Log.w(TAG, "invite refused: ${a.optString("reason")}")
            return
        }
        val from = a.optString("from")
        val meta = runCatching { JSONObject(a.optString("meta")) }.getOrDefault(JSONObject())
        // A live from one of my groups, by one of its admins (in my copy of the group): it lights the
        // group's tab, and its admin needn't be my contact (a company's live to all its people).
        val stream = a.optString("stream")
        val group = meta.optString("g").takeIf { it.length == 64 }
            ?.let { g -> LiveMe.groups.firstOrNull { !it.gone && it.isAdmin(from) && liveGroupTag(it.id, stream) == g } }
        // Not (yet) a contact or a group's admin: look again next time; the lists may still be loading.
        val friend = LiveMe.friends.firstOrNull { it.identityPub == from }
            ?: group?.members?.firstOrNull { it.identityPub == from }?.let { LiveFriend(it.name, it.identityPub, it.devicePub) }
            ?: return
        handled.add(id)
        val started = meta.optLong("started", a.optLong("ts"))
        if (System.currentTimeMillis() / 1000 - started > INVITE_MAX_AGE_S) return
        val removedNow = meta.optBoolean("removed")
        val back = meta.optBoolean("back") && !meta.optBoolean("ended")
        // Kicked out and let back in quickly: the two notices may come in either order.
        if ((removedNow || back) && !newestTurn(stream, meta)) {
            Log.i(TAG, "an older notice from ${friend.name} (${if (back) "let back in" else "removed"}): ignored")
            return
        }
        if (back) {
            // Let back in: this live counts again (watching it had marked it over), as a new invite.
            over.remove(stream)
            outOf.remove(stream)
        }
        val inv = active.value[stream]?.takeUnless { back && (it.removed || it.ended) }
            ?: LiveInvite(stream, from, friend.name, friend.devicePub, meta.optString("title"), started,
                public = meta.optString("mode") == LiveMode.PUBLIC.wire, group = group?.id ?: "")
        inv.invited = true
        val key = a.optString("key")
        if (key.isNotEmpty()) inv.keys[a.optInt("epoch")] = key
        if (meta.optBoolean("ended") || stream in over) inv.ended = true
        if (removedNow) {
            inv.removed = true
            inv.ended = true
            if (inv.public) outOf.add(stream)
        }
        if (back) Log.i(TAG, "${friend.name} let me back into their live")
        // One live at a time per person: their newer live ends any older one here, even if
        // that one's end notice never reached me (their app closed, or I was removed from it).
        if (active.value.values.any { it.from == from && it.stream != stream && it.started > started }) inv.ended = true
        if (!inv.ended) for (old in active.value.values) {
            if (old.from == from && old.stream != stream && old.started <= started) old.ended = true
        }
        val what = if (inv.removed) " (removed)" else if (inv.ended) " (ended)" else ""
        Log.i(TAG, "invite from ${friend.name}: stream ${stream.take(12)} epoch ${a.optInt("epoch")}$what")
        publish { it + (stream to inv) }
    }

    /** Lives found over by watching them (ended, or I was removed): no banner for them again. */
    private val over: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** Public lives that turned me away: their card may later say I'm let back in. */
    private val outOf: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** Per live: when (the streamer's clock, ms) the newest kick-out or let-back-in I acted on was sent. */
    private val turnAt = ConcurrentHashMap<String, Long>()

    /** A kick-out or let-back-in notice: true if it is the newest one so far for this live. */
    private fun newestTurn(stream: String, meta: JSONObject): Boolean {
        val at = meta.optLong("at", 0L)
        if (at == 0L) return true // from a build that doesn't say when
        var newest = true
        turnAt.compute(stream) { _, before ->
            if (before != null && at < before) {
                newest = false
                before
            } else at
        }
        return newest
    }

    /** A public live's out list named me (watching it): its card may let me back in later. */
    fun turnedAway(stream: String) {
        outOf.add(stream)
    }

    /** Watching this live found it over for me. Not if I've been let back in since (a newer invite took its place). */
    fun markOver(inv: LiveInvite) {
        inv.ended = true
        val now = active.value[inv.stream]
        if (now != null && now !== inv) return
        over.add(inv.stream)
        publish { it - inv.stream }
    }

    /** The live this contact is running right now, if I'm invited or it is public. */
    fun liveFrom(identityPub: String, all: Map<String, LiveInvite> = active.value): LiveInvite? =
        all.values.filter { it.from == identityPub && it.contact && it.fresh }.maxByOrNull { it.started }

    /** My contacts' lives I can watch now (the banners): invited, or public. */
    fun current(all: Map<String, LiveInvite> = active.value): List<LiveInvite> =
        all.values.filter { it.fresh && it.contact }.sortedByDescending { it.started }

    /** Public lives anyone can watch now ("Live now"): contacts first, then the most watched. */
    /** The live running now in this group of mine (its admin's), for the group's tab on the bar. */
    fun ofGroup(groupId: String, all: Map<String, LiveInvite> = active.value): LiveInvite? =
        if (groupId.isEmpty()) null else all.values.filter { it.group == groupId && it.fresh }.maxByOrNull { it.started }

    fun publicNow(all: Map<String, LiveInvite> = active.value): List<LiveInvite> =
        all.values.filter { it.public && it.fresh }
            .sortedWith(compareByDescending<LiveInvite> { it.contact }.thenByDescending { it.viewers }.thenByDescending { it.started })

    /**
     * Read the public lives on the relays (GET /lives: the nearest relay, the next if it fails).
     * Every card is checked (signed by its streamer) before it is shown. Blocking: IO thread.
     */
    fun pollPublic() {
        if (LiveMe.identityPub.isBlank()) return
        var body: String? = null
        for (r in Pieces.relays()) {
            body = httpGet("$r/lives")
            if (body != null) break
        }
        val cards = runCatching { JSONObject(body ?: return).optJSONArray("lives") }.getOrNull() ?: return
        publish { current ->
            val now = current.toMutableMap()
            for (i in 0 until cards.length()) {
                val inv = considerCard(cards.optJSONObject(i) ?: continue, now) ?: continue
                now[inv.stream] = inv
            }
            now // a new version even when no card is new: a card may say its live ended, or stop coming
        }
    }

    /** One card from /lives: the live it describes (new or updated), or null. */
    private fun considerCard(card: JSONObject, all: Map<String, LiveInvite>): LiveInvite? {
        val c = runCatching { JSONObject(SealCore.liveCheckPublic(card.toString())) }.getOrNull() ?: return null
        if (!c.optBoolean("ok")) return null
        val from = c.optString("from")
        val stream = c.optString("stream")
        if (from == LiveMe.identityPub) return null // mine
        if (kotlin.math.abs(System.currentTimeMillis() / 1000 - c.optLong("ts")) > 90) return null // a stale card
        val meta = runCatching { JSONObject(c.optString("meta")) }.getOrDefault(JSONObject())
        val letBack = stream in over
        if (letBack) {
            // One I saw end, or one that turned me away: unless its streamer has let me back in
            // since (their signed card lists me, how someone who isn't their contact hears it).
            val back = meta.optJSONArray("back")
            val me = outId(LiveMe.identityPub)
            if (c.optBoolean("ended") || stream !in outOf || back == null || (0 until back.length()).none { back.optString(it) == me }) return null
            over.remove(stream)
            outOf.remove(stream)
            Log.i(TAG, "let back into a public live: stream ${stream.take(12)}")
        }
        val friend = LiveMe.friends.firstOrNull { it.identityPub == from }
        val known = all[stream]?.takeUnless { letBack } // let back in: a new invite, not the one that turned me away
        if (all[stream]?.let { it.from != from } == true) return null
        val inv = known ?: LiveInvite(
            stream, from,
            // a stranger names themselves: the screens say they are not a contact
            friend?.name ?: meta.optString("name").trim().take(32).ifBlank { "Someone" },
            c.optString("device"), meta.optString("title").take(60), meta.optLong("started", c.optLong("ts")),
            public = true, contact = friend != null,
        )
        c.optString("key").takeIf { it.isNotEmpty() }?.let { inv.keys[c.optInt("epoch")] = it }
        inv.viewers = meta.optInt("watching", -1)
        inv.cardAt = SystemClock.elapsedRealtime()
        if (c.optBoolean("ended")) inv.ended = true
        if (known == null && !inv.ended) Log.i(TAG, "public live from ${inv.fromName}${if (friend == null) " (not a contact)" else ""}: stream ${stream.take(12)}")
        return inv
    }

    /** Read my mailbox now (a new key may be on its way after someone was removed). */
    suspend fun refresh() {
        if (LiveMe.tag.isBlank()) return
        for (item in InboxSync.fetch(LiveMe.tag, LiveMe.devicePub)) if (item.has("live")) consider(item)
    }
}

// ───────────────────────────── streaming (host side) ─────────────────────────────

/** The one live this phone is streaming, if any. */
internal object LiveHost {
    val current = MutableStateFlow<LiveSession?>(null)
    /** A live that just ended, for the app to send its fingerprint message (it may have ended outside the app). */
    val finished = MutableStateFlow<LiveSummary?>(null)

    /** End this live (blocking: IO thread). Null if it had already ended. */
    fun finish(session: LiveSession): LiveSummary? {
        val summary = session.end() ?: return null
        if (current.value === session) current.value = null
        finished.value = summary
        return summary
    }

    /** End my live from outside its screen (screen sharing stopped, say), saying why. */
    fun finishAsync(reason: String) {
        val s = current.value ?: return
        s.endReason = reason
        Thread({ finish(s) }, "live-end").start()
    }

    /** A signed note from my mailbox: true if it was someone watching my live (not typing). */
    fun onWatchNote(seal: String, from: String): Boolean = current.value?.onWatchNote(seal, from) == true

    /** A chat note ("lc") from my mailbox, for my live if I'm streaming. */
    fun onCommentNote(note: JSONObject) {
        current.value?.onCommentNote(note)
    }
}

/** One chat message on a live, as this phone shows it. */
internal data class LiveChat(
    /** The message's signature: the same on every phone. */
    val id: String,
    val from: String,
    val name: String,
    val text: String,
    val mine: Boolean = false,
    /** Said by the streamer. */
    val host: Boolean = false,
    val state: Int = SENT,
    val at: Long = SystemClock.elapsedRealtime(),
) {
    companion object {
        const val SENT = 0
        /** Mine, not yet back in the stream. */
        const val SENDING = 1
        /** Mine, and the stream never carried it. */
        const val FAILED = 2
        const val KEEP = 60
        /** The longest message the box takes (the note must stay under the relay's 1 KB). */
        const val MAX_CHARS = 150
    }
}

internal class LiveSummary(
    val seconds: Long,
    val segments: Long,
    val fingerprint: String,
    val audience: List<LiveFriend>,
    /** Why it ended, if not by my End (shown to me). */
    val reason: String? = null,
)

/**
 * One live I'm streaming: the camera, or with [sharing] the phone's screen.
 *
 * A screen live starts like a camera one, while the app is on screen (Android lets a service
 * start the microphone only then), and asks to share the screen after: with "a single app"
 * Android opens that app straight away, so the app is already in the background when the
 * permission comes back. Starting there left the live without its service and the microphone
 * (2026-12-04 20:01).
 */
internal class LiveSession(
    ctx: Context,
    audience: List<LiveFriend>,
    val title: String,
    val mode: LiveMode = LiveMode.PICK,
    val sharing: Boolean = false,
    /** Started from this group (its id), or "": the invites name it, so members' group tab shows the live. */
    val group: String = "",
) {
    /** Android's screen-sharing permission, waiting for LiveService to use it (once: it can't be used twice). */
    @Volatile private var grant: Intent? = null
    /** The screen-sharing question has been asked for this live (the screen asks once by itself). */
    @Volatile var screenAsked = false
    /**
     * A screen live not sharing right now: not yet allowed, or stopped while the live goes on (the
     * shared app closed, Android stopped it). Viewers keep the last picture and my voice meanwhile.
     */
    val screenPaused = MutableStateFlow(sharing)
    /** The screen has been shared at some point in this live. */
    val screenShared = MutableStateFlow(false)

    val stream: String
    private val token: String
    private val keys = ConcurrentHashMap<Int, String>()
    @Volatile private var epoch = 0
    val watchId: String
    private val startedAt = System.currentTimeMillis()
    /** How long I've been live (the screen's clock carries on from here when it is drawn again). */
    fun elapsedMs() = System.currentTimeMillis() - startedAt
    private val running = AtomicBoolean(true)
    private val begun = AtomicBoolean(false)
    private val ended = AtomicBoolean(false)
    private val app: Context = ctx.applicationContext
    /** Why the live ended, when it wasn't my End. */
    @Volatile var endReason: String? = null

    /** Friends who may watch (kicked and banned ones leave this list; banned ones never join it). */
    val audience = MutableStateFlow(audience.filter { !LiveBans.has(it.identityPub) })
    /** identity pub -> when (SystemClock) their last "watching" note arrived. */
    val watching = MutableStateFlow<Map<String, Long>>(emptyMap())
    /** Kicked out of this live, or banned from all of mine (those from the start). */
    val removed = MutableStateFlow<Set<String>>(LiveBans.list.value.map { it.identityPub }.toSet())
    /** Kicked out or banned during this live, newest last: the live's screen shows them, to let back in. */
    val outHere = MutableStateFlow<List<LiveFriend>>(emptyList())
    /** Let back in during this live and not kicked out again since, newest last: a public card lists them. */
    private val letBack = MutableStateFlow<List<String>>(emptyList())
    /** Key changes and kick / let-back-in notices, one at a time in the order I made them. */
    private val turns = Executors.newSingleThreadExecutor()
    /** Post the public card now, not at its next turn (someone was just let back in or kicked out). */
    @Volatile private var cardNow = false

    /** The live's folder (LiveShow.kt): things I can show viewers, newest last. */
    val folder = MutableStateFlow<List<ShowItem>>(emptyList())
    /** What I'm showing over the picture (null: just me). Viewers get it once [sendingShow] is done. */
    val showing = MutableStateFlow<ShowItem?>(null)
    /** A whiteboard or a note on show instead (LiveBoard.kt; null: none). */
    val extra = MutableStateFlow<LiveExtra?>(null)
    /** The board as I left it, so it's there again when I go back to it. */
    @Volatile var lastBoard: LiveExtra.Board? = null
    /** The board's quick path (LiveBoard.kt): sealed in order, then each relay in order. */
    private val fastSeal = Executors.newSingleThreadExecutor { r -> Thread(r, "live-fast-seal").apply { isDaemon = true } }
    private val fastPosters = ConcurrentHashMap<String, java.util.concurrent.ExecutorService>()
    /** The relay tag the quick notes go under (made from the live's id on first use). */
    @Volatile private var fastTag = ""
    /** Being sealed and sent: item id -> how much (0..1). */
    val sendingShow = MutableStateFlow<Map<String, Float>>(emptyMap())
    /** Something couldn't go out (shown once, then cleared by the screen). */
    val showError = MutableStateFlow<String?>(null)
    private val showSender = Executors.newSingleThreadExecutor()
    @Volatile private var showN = SHOW_N0
    /** Segments delivered so far, and how many wait to upload. */
    val sent = MutableStateFlow(0L)
    val backlog = MutableStateFlow(0)
    val error = MutableStateFlow<String?>(null)
    /** The live's chat, oldest first (the last [LiveChat.KEEP]). */
    val chat = MutableStateFlow<List<LiveChat>>(emptyList())
    private val notesSeen: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val chatIds: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** Everyone who watched at some point: in a contacts or public live, the end summary goes to them. */
    private val everWatched: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private var cardsPosted = 0
    @Volatile private var cardThread: Thread? = null

    private val dir = File(ctx.cacheDir, "live-out").apply { mkdirs() }
    private val queue = LinkedBlockingDeque<ByteArray>()
    private var n = 0L
    private var prev = ""
    private var partReady = -1
    /** One thread per relay, so each relay's piece list grows strictly in order. */
    private val listWriters = ConcurrentHashMap<String, java.util.concurrent.ExecutorService>()
    /** Pieces waiting to go onto each relay's list: (part id, piece name), oldest first. */
    private val listBacklog = ConcurrentHashMap<String, LinkedBlockingDeque<Pair<String, String>>>()
    /** Per relay: an update is already queued in its writer (at most one waits at a time). */
    private val listDue = ConcurrentHashMap<String, AtomicBoolean>()
    /** Per relay: pieces listed, updates sent. Touched only by that relay's writer thread. */
    private val listStats = ConcurrentHashMap<String, IntArray>()
    /** Segment uploads: a stuck one keeps its thread until it times out while the next relay takes over. */
    private val putPool = Executors.newCachedThreadPool()

    val encoder = LiveEncoder { seg -> enqueue(seg) }
    /** The camera (a camera live), or the screen (a screen live, once the service has the projection). */
    val camera: LiveCamera? = if (sharing) null else LiveCamera(app, encoder)
    /** The chat list's live tile: the camera's small picture, sealed and posted every few seconds (one at a time). */
    private val thumbWork = Executors.newSingleThreadExecutor { r -> Thread(r, "live-thumb").apply { isDaemon = true } }
    private val thumbPost = Executors.newSingleThreadExecutor { r -> Thread(r, "live-thumb-post").apply { isDaemon = true } }
    private val thumbBusy = AtomicBoolean(false)
    @Volatile private var thumbN = 0L

    /** A small picture of the camera (the encoder's, every 3 s): to the relays for the chat list's tile. */
    private fun postThumb(b: Bitmap) {
        if (!running.get() || !thumbBusy.compareAndSet(false, true)) return
        runCatching {
            thumbWork.execute {
                val dir = File(app.cacheDir, "live-thumb").apply { mkdirs() }
                val plain = File(dir, "p")
                val sealed = File(dir, "s")
                try {
                    val ep = epoch
                    val key = keys[ep] ?: return@execute
                    plain.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 72, it) }
                    thumbN += 1
                    val r = JSONObject(SealCore.liveSealSegment(LiveMe.identitySeed, stream, ep, thumbN, "", liveThumbKey(key), plain.path, sealed.path))
                    if (!r.optBoolean("ok")) return@execute
                    val name = r.optString("name")
                    if (!Pieces.upload(name, sealed, 0)) return@execute
                    val c = JSONObject(SealCore.liveComment(LiveMe.identitySeed, stream, ep, key, "thumb", JSONObject().put("h", name).put("n", thumbN).toString()))
                    if (!c.optBoolean("ok")) return@execute
                    val note = c.getJSONObject("note").toString()
                    val tag = liveThumbTag(stream)
                    for (relay in Server.relays) runCatching { thumbPost.execute { httpPost("$relay/typing/$tag", note) } }
                } catch (e: Exception) {
                    Log.w(TAG, "tile picture not sent: ${e.message}")
                } finally {
                    plain.delete()
                    sealed.delete()
                    thumbBusy.set(false)
                }
            }
        }.onFailure { thumbBusy.set(false) }
    }
    @Volatile private var screen: LiveScreenCapture? = null

    init {
        val s = JSONObject(SealCore.liveNew())
        stream = s.getString("stream")
        token = s.getString("token")
        keys[0] = s.getString("key")
        watchId = liveIds(stream, 0).getString("watch_id")
        updateOutList()
    }

    /**
     * Go: microphone and camera (or, for a screen live, the service that gets the screen), the
     * live itself, and the service that keeps all of it going outside the app. Once only, however
     * often the screen asks (it is drawn again when the phone turns).
     */
    fun begin(micOk: Boolean, cameraOk: Boolean) {
        if (!begun.compareAndSet(false, true)) return
        if (!sharing) {
            if (micOk) encoder.startAudio()
            if (cameraOk) camera?.start()
        }
        start()
        Thread({ followMailbox() }, "live-inbox").start()
        LiveService.start(app)
    }

    /** For LiveService: the screen-sharing permission to use now, once. */
    fun takeScreenGrant(): Intent? = synchronized(this) { grant.also { grant = null } }

    fun hasScreenGrant() = grant != null

    /** Share the screen into this live (first time or again), with the permission Android just gave. */
    fun shareScreen(newGrant: Intent) {
        grant = newGrant
        LiveService.useScreenGrant(app)
    }

    /** The service has the screen: mirror it into the encoder, with the phone's sound under my voice. */
    fun startScreen(ctx: Context, projection: MediaProjection, micOk: Boolean): Boolean {
        if (!running.get()) {
            runCatching { projection.stop() }
            return false
        }
        val cap = LiveScreenCapture(ctx, projection, encoder) { onScreenStopped() }
        if (!cap.start()) {
            cap.stop()
            onScreenStopped()
            return false
        }
        screen = cap
        screenPaused.value = false
        screenShared.value = true
        if (micOk) encoder.startAudio(projection)
        encoder.requestKeyFrame()
        return true
    }

    /**
     * Sharing stopped from outside (the one app I shared closed, or Android stopped it) or never
     * started. The live goes on: the encoder keeps repeating the last picture and my voice goes
     * out, until I share again or end it. Ending it here would end a kid's stream the moment the
     * game closed (seen 2026-12-04: one app shared, it closed 2.5 s later, the live ended).
     */
    fun onScreenStopped() {
        screen?.stop()
        screen = null
        encoder.usePhoneSound(null)
        if (running.get()) {
            screenPaused.value = true
            Log.i(TAG, "screen sharing stopped: live paused until shared again")
        }
    }

    /**
     * Chat and who's watching both arrive as notes with my mailbox reads (InboxSync): twice a
     * second, here rather than on the live's screen, so they keep coming while I'm in a game.
     */
    private fun followMailbox() {
        var lastPrune = 0L
        while (running.get()) {
            runCatching { kotlinx.coroutines.runBlocking { InboxSync.fetch(LiveMe.tag, LiveMe.devicePub) } }
            val now = SystemClock.elapsedRealtime()
            if (now - lastPrune > 2000) {
                lastPrune = now
                watching.update { m -> m.filterValues { now - it < 15_000 } }
            }
            runCatching { Thread.sleep(500) }
        }
    }

    /**
     * The out list in every segment of a public live: everyone kicked out or banned (the newest
     * 100), so their app turns them away. Not in a live for friends: the key already does that,
     * and the squad needn't learn whom I banned.
     */
    private fun updateOutList() {
        if (mode != LiveMode.PUBLIC) return
        val ids = removed.value.toList().takeLast(100).map { outId(it) }
        encoder.outList = if (ids.isEmpty()) null else JSONObject().put("out", JSONArray(ids)).toString().toByteArray(Charsets.UTF_8)
    }

    /** The live's meta. The group's tag (liveGroupTag) goes only in invites, never on a public card. */
    private fun meta(ended: Boolean = false, card: Boolean = false, extra: JSONObject.() -> Unit = {}): String =
        JSONObject().put("title", title).put("name", LiveMe.name.take(48)).put("started", startedAt / 1000)
            .put("seg_ms", LIVE_SEG_MS).put("part", LIVE_PART_SEGMENTS).put("mode", mode.wire)
            .apply { if (group.isNotEmpty() && !card) put("g", liveGroupTag(group, stream)) }
            .apply { if (ended) put("ended", true) }.apply(extra).toString()

    /** Signed invites (with the key of `ep`) or plain notices (empty key) to these friends. */
    private fun notify(friends: List<LiveFriend>, ep: Int, key: String, meta: String) {
        val relays = Pieces.relays()
        val later = ArrayList<Pair<String, String>>()
        for (f in friends) {
            val inv = runCatching { JSONObject(SealCore.liveInvite(LiveMe.identitySeed, stream, ep, key, f.devicePub, meta)) }.getOrNull()
            if (inv == null || !inv.optBoolean("ok")) continue
            val tag = inv.getString("mailbox_tag")
            val item = JSONObject()
                .put("seal_id", "live-${stream.take(16)}-$ep-${randomTag()}")
                .put("live", inv.getJSONObject("live"))
                .toString()
            // The nearest relay now (it copies to the others); the far one behind, as a backup.
            relays.firstOrNull()?.let { httpPost("$it/inbox/$tag", item) }
            for (r in relays.drop(1)) later += "$r/inbox/$tag" to item
        }
        if (later.isNotEmpty()) Thread({ for ((url, body) in later) httpPost(url, body) }, "live-notify").start()
    }

    private val uploader = Thread({ upload() }, "live-up")
    /** Parts whose piece list is on every relay. */
    private val made: MutableSet<Int> = ConcurrentHashMap.newKeySet()

    /**
     * Put a stored piece on these relays' lists. Each relay has one writer, so its list grows in
     * order and a slow update never holds the next segment; the writer sends everything queued for
     * its relay in one update per part, so a far relay stays one round trip behind at most. One
     * update per segment could not keep up with RPC2 from Sydney (~0.58 s a request, two segments
     * a second): its list fell further behind for as long as the live ran.
     */
    private fun addToLists(relays: List<String>, partId: String, name: String) {
        for (relay in relays) {
            listBacklog.getOrPut(relay) { LinkedBlockingDeque() }.add(partId to name)
            scheduleListUpdate(relay)
        }
    }

    private fun scheduleListUpdate(relay: String) {
        val due = listDue.getOrPut(relay) { AtomicBoolean(false) }
        if (!due.compareAndSet(false, true)) return // the queued update will take this piece too
        listWriters.getOrPut(relay) { Executors.newSingleThreadExecutor() }.execute {
            due.set(false) // pieces added from here on get an update of their own
            sendListUpdate(relay)
        }
    }

    /** On the relay's writer thread: everything queued, one request per part, in order. */
    private fun sendListUpdate(relay: String) {
        val queued = listBacklog[relay] ?: return
        val batch = ArrayList<Pair<String, String>>()
        queued.drainTo(batch)
        var i = 0
        while (i < batch.size) {
            val start = i
            val part = batch[i].first
            val names = JSONArray()
            while (i < batch.size && batch[i].first == part) names.put(batch[i++].second)
            val code = httpPost("$relay/pending/$part", JSONObject().put("token", token).put("add", names).toString())
            if (code == -1 || code >= 500) {
                // Not taken: back to the front, in order; the next update tries them again.
                for (p in batch.subList(start, batch.size).asReversed()) queued.addFirst(p)
                return
            }
            if (code in 200..299) listStats.getOrPut(relay) { IntArray(2) }.let { it[0] += names.length(); it[1]++ }
        }
    }

    private fun makeList(part: Int) {
        if (part in made) return
        val body = JSONObject().put("token", token).put("add", JSONArray()).toString()
        val id = liveIds(stream, part).getString("part_id")
        for (r in Server.relays) httpPost("$r/pending/$id", body)
        made.add(part)
    }

    private fun start() {
        encoder.onThumb = { b -> postThumb(b) }
        Thread({ makeList(0) }, "live-list").start() // ready before the first segment is
        uploader.start()
        Thread({ notify(audience.value, 0, keys[0]!!, meta()) }, "live-invite").start()
        if (mode == LiveMode.PUBLIC) cardThread = Thread({ postCards() }, "live-card").apply { start() }
        Log.i(TAG, "live ${stream.take(12)} (${mode.wire}) started for ${if (mode == LiveMode.PUBLIC) "anyone on Denvion, invites to " else ""}${audience.value.joinToString { it.name }}")
    }

    /** A public live: its signed card on every relay, repeated (with the viewer count) until the end. */
    private fun postCards() {
        while (running.get()) {
            cardNow = false
            postCard(ended = false)
            var waited = 0L
            while (running.get() && waited < CARD_EVERY_MS && !cardNow) {
                runCatching { Thread.sleep(250) }
                waited += 250
            }
        }
    }

    private fun postCard(ended: Boolean) {
        val meta = cardMeta(ended)
        val made = runCatching {
            JSONObject(SealCore.livePublicCard(LiveMe.identitySeed, stream, LiveMe.devicePub, 0, if (ended) "" else keys[0]!!, ended, meta))
        }.getOrNull() ?: return
        if (!made.optBoolean("ok")) {
            Log.w(TAG, "public card not made: ${made.optString("reason")}")
            return
        }
        val body = made.getJSONObject("card").toString()
        val ok = Server.relays.count { httpPost("$it/lives", body) == 200 }
        if (cardsPosted++ == 0 || ended || ok == 0) Log.i(TAG, "public card${if (ended) " (ended)" else ""} on $ok of ${Server.relays.size} relays")
    }

    /** The card's meta, with as many of the newest people let back in as fit. */
    private fun cardMeta(ended: Boolean): String {
        var back = if (ended) emptyList() else letBack.value.asReversed().map { outId(it) }
        while (true) {
            val m = meta(ended, card = true) {
                put("watching", watching.value.size)
                if (back.isNotEmpty()) put("back", JSONArray(back))
            }
            if (back.isEmpty() || m.toByteArray(Charsets.UTF_8).size <= CARD_META_MAX) return m
            back = back.dropLast(1)
        }
    }

    /** Someone outside my contacts, in a public live: known by their key, named as they say. */
    private fun stranger(from: String, name: String): LiveFriend? {
        if (mode != LiveMode.PUBLIC || from in removed.value) return null
        val given = name.trim().take(32)
        audience.value.firstOrNull { it.identityPub == from }?.let { known ->
            // Known so far as "Viewer ab12" (from a watching note): now they said who they are.
            if (known.devicePub.isNotBlank() || given.isEmpty() || known.name == given) return known
            val named = known.copy(name = given)
            audience.update { list -> list.map { if (it.identityPub == from) named else it } }
            return named
        }
        if (audience.value.size >= MAX_STRANGERS + LiveMe.friends.size) return null
        val f = LiveFriend(given.ifBlank { "Viewer ${from.take(4)}" }, from, "")
        audience.update { it + f }
        return f
    }

    private fun enqueue(seg: ByteArray) {
        if (!running.get()) return
        queue.addLast(seg)
        backlog.value = queue.size
    }

    private fun upload() {
        var slow = false
        while (running.get() || queue.isNotEmpty()) {
            val plain = queue.pollFirst(200, TimeUnit.MILLISECONDS) ?: continue
            // More than 3 s waiting: the upload can't keep up. Drop the backlog (the next key
            // frame restarts the picture) and spend fewer bits until it recovers.
            if (queue.size > 6) {
                Log.w(TAG, "upload behind by ${queue.size} segments: dropping them, lowering the bit rate")
                queue.clear()
                encoder.scaleBitrate(0.6)
                encoder.requestKeyFrame()
                slow = true
                continue
            }
            if (slow && queue.isEmpty()) {
                encoder.scaleBitrate(1.0)
                slow = false
            }
            backlog.value = queue.size
            val part = (n / LIVE_PART_SEGMENTS).toInt()
            val partId = liveIds(stream, part).getString("part_id")
            if (part != partReady) {
                // A part's list exists on every relay BEFORE its first piece (a relay deletes only
                // pieces stored after their list existed when the live is wiped at the end). The
                // next part's list is made now, in the background, so no part boundary waits on it.
                if (part !in made) makeList(part)
                partReady = part
                Thread({ makeList(part + 1) }, "live-list").start()
            }
            val inF = File(dir, "plain-$n")
            val outF = File(dir, "seg-$n")
            try {
                inF.writeBytes(plain)
                val ep = epoch
                val r = JSONObject(SealCore.liveSealSegment(LiveMe.identitySeed, stream, ep, n, prev, keys[ep]!!, inF.path, outF.path))
                if (!r.optBoolean("ok")) {
                    Log.w(TAG, "seal failed: ${r.optString("reason")}")
                    continue
                }
                val name = r.getString("name")
                val bytes = outF.readBytes()
                val t0 = SystemClock.elapsedRealtime()
                val relays = Pieces.relays()
                val seg = n
                // Nearest relay first; a stuck one hands the piece to the next after LIVE_HEDGE_MS
                // instead of holding the live for its whole timeout (LiveUpload.kt).
                val home = storeOnFirstRelay(relays, putPool, note = { Log.w(TAG, "segment $seg: $it") }) {
                    putBlob(it, name, bytes)
                }
                val took = SystemClock.elapsedRealtime() - t0
                if (home != null && took > LIVE_HEDGE_MS) Log.w(TAG, "segment $seg stored on $home after $took ms")
                if (home == null) {
                    // Not stored anywhere: skip it without breaking the chain (n and prev stay).
                    Log.w(TAG, "segment $n: no relay took it")
                    error.value = "Connection problem: some video didn't go out"
                    encoder.requestKeyFrame()
                    continue
                }
                error.value = null
                // The home relay's list first (most viewers read there), the rest behind it.
                addToLists(listOf(home) + relays.filter { it != home }, partId, name)
                if (n % 20 == 0L) Log.i(TAG, "segment $n (${bytes.size / 1000} KB, epoch $ep) out in ${SystemClock.elapsedRealtime() - t0} ms")
                prev = name
                n++
                sent.value = n
            } catch (e: Exception) {
                Log.w(TAG, "segment $n: ${e.message}")
            } finally {
                inF.delete()
                outF.delete()
            }
        }
    }

    private fun keysJson(): String = JSONObject().apply { for ((e, k) in keys) put(e.toString(), k) }.toString()

    private fun addChat(m: LiveChat) {
        chat.update { (it + m).takeLast(LiveChat.KEEP) }
    }

    /** A viewer's message: checked, then into the stream for everyone (and on my screen). */
    fun onCommentNote(note: JSONObject) {
        val boxed = note.optString("b")
        if (boxed.isEmpty() || !notesSeen.add(boxed)) return // the relay hands a note out for 15 s
        if (notesSeen.size > 512) notesSeen.clear()
        val o = runCatching { JSONObject(SealCore.liveOpenComment(stream, keysJson(), note.toString())) }.getOrNull() ?: return
        if (!o.optBoolean("ok")) {
            if (o.optString("reason") != "another live") Log.w(TAG, "message refused: ${o.optString("reason")}")
            return
        }
        val from = o.optString("from")
        val friend = if (mode == LiveMode.PUBLIC) stranger(from, o.optString("name")) ?: audience.value.firstOrNull { it.identityPub == from }
        else audience.value.firstOrNull { it.identityPub == from }
        if (friend == null || from in removed.value) {
            Log.i(TAG, "message from someone not in the squad: dropped")
            return
        }
        if (kotlin.math.abs(System.currentTimeMillis() / 1000 - o.optLong("ts")) > 120) return // an old one, replayed
        val comment = o.getJSONObject("comment")
        val id = comment.optString("sig")
        if (!chatIds.add(id)) return
        encoder.addChat(comment.toString())
        addChat(LiveChat(id, from, friend.name, o.optString("text")))
        Log.i(TAG, "message from ${friend.name}: into the stream")
    }

    /** My own message: straight into the stream. Null, or why it can't go. */
    fun say(text: String): String? {
        val ep = epoch
        val key = keys[ep] ?: return "Couldn't send"
        val r = runCatching { JSONObject(SealCore.liveComment(LiveMe.identitySeed, stream, ep, key, LiveMe.name, text)) }.getOrNull()
            ?: return "Couldn't send"
        if (!r.optBoolean("ok")) return if (r.optString("reason") == "too long") "Too long" else "Couldn't send"
        val comment = r.getJSONObject("comment")
        val id = comment.optString("sig")
        chatIds.add(id)
        encoder.addChat(comment.toString())
        addChat(LiveChat(id, LiveMe.identityPub, "You", comment.optString("t"), mine = true, host = true))
        return null
    }

    fun onWatchNote(seal: String, from: String): Boolean {
        if (seal != watchId) return false
        if (from in removed.value) return true
        if (audience.value.none { it.identityPub == from } && stranger(from, "") == null) return true
        val isNew = from !in watching.value
        watching.update { it + (from to SystemClock.elapsedRealtime()) }
        everWatched.add(from)
        if (isNew) {
            Log.i(TAG, "${audience.value.firstOrNull { it.identityPub == from }?.name} is watching")
            encoder.requestKeyFrame() // their picture starts now, not at the next scheduled key frame
        }
        return true
    }

    /** Ban: kicked out now, and kept out of every later live of mine until unbanned. */
    fun ban(f: LiveFriend) {
        LiveBans.ban(f)
        kick(f)
        Log.i(TAG, "banned ${f.name} from my lives")
    }

    /**
     * Kick a viewer out of this live. For friends: everyone left gets a new key first, then the
     * segments switch to it, and the kicked phone keeps nothing that opens them. Public: they go
     * on the signed out list in every segment, so their app closes the live and turns them away.
     */
    fun kick(f: LiveFriend) {
        val at = System.currentTimeMillis()
        removed.update { (it - f.identityPub) + f.identityPub } // newest last: the out list keeps the newest 100
        outHere.update { list -> list.filter { it.identityPub != f.identityPub } + f }
        letBack.update { it - f.identityPub }
        audience.update { list -> list.filter { it.identityPub != f.identityPub } }
        watching.update { it - f.identityPub }
        updateOutList()
        if (mode == LiveMode.PUBLIC) {
            // The key is on the public card: a new one would be there too. Their messages and
            // "watching" notes are dropped, the out list closes it on their phone, and a
            // contact's app is told at once as well.
            cardNow = true
            if (f.devicePub.isNotBlank()) turn { notify(listOf(f), epoch, "", meta(ended = true) { put("removed", true); put("at", at) }) }
            Log.i(TAG, "kicked ${f.name} out of this public live")
            return
        }
        turn {
            val key = JSONObject(SealCore.liveKey()).getString("key")
            val ep = epoch + 1
            keys[ep] = key
            notify(audience.value, ep, key, meta())
            epoch = ep
            encoder.requestKeyFrame()
            // Tell them too (no key in it): their phone stops at once and drops the banner.
            notify(listOf(f), ep, "", meta(ended = true) { put("removed", true); put("at", at) })
            Log.i(TAG, "removed ${f.name}: now on key $ep")
            // What I'm showing goes again under the new key (the old pieces stay up meanwhile),
            // so someone who joins or is let back in from now on can open it, and they can't.
            showing.value?.let { show(it) }
        }
    }

    // ── the folder: show a photo, a video or a file over the picture (LiveShow.kt) ──

    fun addToFolder(item: ShowItem) {
        folder.update { it + item }
    }

    /**
     * A quick board note (LiveBoard.kt): sealed under the live's key and signed like a message,
     * then to every relay, so viewers see a line as it's drawn instead of two seconds later.
     */
    fun fastInk(payload: String) {
        if (!running.get()) return
        val ep = epoch
        val key = keys[ep] ?: return
        runCatching {
            fastSeal.execute {
                val r = runCatching { JSONObject(SealCore.liveComment(LiveMe.identitySeed, stream, ep, key, "board", payload)) }.getOrNull()
                if (r == null || !r.optBoolean("ok")) return@execute
                val note = r.getJSONObject("note").toString()
                val tag = fastTag.ifEmpty { boardFastTag(stream).also { fastTag = it } }
                for (relay in Server.relays) {
                    val poster = fastPosters.getOrPut(relay) {
                        Executors.newSingleThreadExecutor { x -> Thread(x, "live-fast-post").apply { isDaemon = true } }
                    }
                    runCatching { poster.execute { httpPost("$relay/typing/$tag", note) } }
                }
            }
        }
    }

    /** Show a whiteboard or a note (LiveBoard.kt): it goes in the show frame itself, at once. */
    fun showExtra(x: LiveExtra) {
        if (!running.get()) return
        showing.value = null
        extra.value = x
        if (x is LiveExtra.Board) lastBoard = x
        encoder.showFrame = x.frame()
    }

    /** Show this to viewers: sealed and sent first, unless it already went under the key in use now. */
    fun show(item: ShowItem) {
        if (!running.get()) return
        extra.value = null
        val was = showing.value
        showing.value = item
        if (item.pieces.isNotEmpty() && item.epoch == epoch) {
            encoder.showFrame = item.meta().frame()
            Log.i(TAG, "showing ${item.kind.wire} ${item.name}")
            return
        }
        if (was !== item) encoder.showFrame = null // viewers keep the picture until this one is there
        sendingShow.update { it + (item.id to 0f) }
        runCatching { showSender.execute { send(item) } }
    }

    fun stopShowing() {
        showing.value = null
        extra.value = null
        encoder.showFrame = null
        Log.i(TAG, "showing nothing")
    }

    /** Out of the folder (and off the screen if shown). Viewers who saved it keep their copy. */
    fun removeFromFolder(item: ShowItem) {
        if (showing.value === item) stopShowing()
        folder.update { list -> list.filter { it !== item } }
        item.local.delete()
    }

    /** On the sender thread: seal and store the pieces, then (if still wanted) put it on screen. */
    private fun send(item: ShowItem) {
        val t0 = SystemClock.elapsedRealtime()
        try {
            while (item.pieces.isEmpty() || item.epoch != epoch) {
                val ep = epoch
                item.pieces = sealPieces(item, ep) ?: error("no relay took it")
                item.epoch = ep
            }
            Log.i(TAG, "${item.name} (${sizeText(item.size)}, ${item.pieces.size} piece(s)) sent in ${SystemClock.elapsedRealtime() - t0} ms")
            if (showing.value === item && running.get()) {
                encoder.showFrame = item.meta().frame()
                Log.i(TAG, "showing ${item.kind.wire} ${item.name}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "couldn't send ${item.name}: ${e.message}")
            if (showing.value === item) {
                showing.value = null
                encoder.showFrame = null
            }
            if (running.get() && item in folder.value) showError.value = "Couldn't send ${item.name} to your viewers"
        } finally {
            sendingShow.update { it - item.id }
        }
    }

    /** The file sealed under key `ep` in pieces, each stored on a relay and listed for the end wipe. */
    private fun sealPieces(item: ShowItem, ep: Int): List<String>? {
        val key = keys[ep] ?: return null
        if (SHOW_PART !in made) makeList(SHOW_PART)
        val partId = liveIds(stream, SHOW_PART).getString("part_id")
        val names = ArrayList<String>()
        val total = item.local.length().coerceAtLeast(1)
        var done = 0L
        val buf = ByteArray(SHOW_PIECE_BYTES)
        item.local.inputStream().use { input ->
            while (true) {
                val got = input.fill(buf)
                if (got <= 0) break
                val inF = File(dir, "show-in")
                val outF = File(dir, "show-out")
                try {
                    inF.writeBytes(if (got == buf.size) buf else buf.copyOf(got))
                    val r = JSONObject(SealCore.liveSealSegment(LiveMe.identitySeed, stream, ep, showN++, "", key, inF.path, outF.path))
                    if (!r.optBoolean("ok")) error(r.optString("reason"))
                    val name = r.getString("name")
                    val bytes = outF.readBytes()
                    val relays = Pieces.relays()
                    // A big piece takes a while to go up: no second copy to the far relay unless this one fails.
                    val home = storeOnFirstRelay(relays, putPool, hedgeMs = 30_000, note = { Log.w(TAG, "${item.name}: $it") }) {
                        putBlob(it, name, bytes)
                    } ?: return null
                    addToLists(listOf(home) + relays.filter { it != home }, partId, name)
                    names += name
                } finally {
                    inF.delete()
                    outF.delete()
                }
                done += got
                sendingShow.update { it + (item.id to done.toFloat() / total) }
                if (got < buf.size) break
            }
        }
        return names.ifEmpty { null }
    }

    /**
     * Let someone I kicked out or banned back into this live (a ban is lifted too). For friends:
     * back on the list, with the key in use now (after any change a kick-out made). Public: off
     * the out list, and the card names them, for someone who isn't my contact to hear it.
     */
    fun letBackIn(f: LiveFriend) {
        if (f.identityPub !in removed.value) return
        val at = System.currentTimeMillis()
        LiveBans.unban(f.identityPub)
        removed.update { it - f.identityPub }
        outHere.update { list -> list.filter { it.identityPub != f.identityPub } }
        updateOutList()
        if (mode == LiveMode.PUBLIC) {
            letBack.update { (it - f.identityPub) + f.identityPub }
            cardNow = true
        }
        // A contact is back on the list now, and told; anyone else joins it again when they watch.
        if (f.devicePub.isNotBlank()) {
            audience.update { list -> if (list.any { it.identityPub == f.identityPub }) list else list + f }
            turn {
                val ep = epoch
                val key = keys[ep] ?: return@turn
                notify(listOf(f), ep, key, meta { put("back", true); put("at", at) })
                Log.i(TAG, "${f.name} told they're back in (key $ep)")
            }
        }
        Log.i(TAG, "let ${f.name} back in")
    }

    private fun turn(block: () -> Unit) {
        runCatching { turns.execute(block) }.onFailure { Log.w(TAG, "too late: the live has ended") }
    }

    /**
     * End the live: last pieces out, everyone told, pieces wiped from the relays shortly after.
     * Null if it had already ended (my End and the system stopping screen sharing can both ask).
     */
    fun end(): LiveSummary? {
        if (!ended.compareAndSet(false, true)) return null
        showing.value = null
        extra.value = null
        encoder.showFrame = null
        fastSeal.shutdownNow()
        fastPosters.values.forEach { it.shutdownNow() }
        encoder.onThumb = null
        thumbWork.shutdownNow()
        thumbPost.shutdown()
        showSender.shutdownNow()
        screen?.stop() // the screen stops feeding the encoder before the encoder goes
        camera?.stop()
        encoder.stop()
        running.set(false)
        runCatching { uploader.join(4000) }
        // The last pieces' list updates go out before "done", so no viewer stops reading short
        // (one more update per relay, for pieces a failed update put back).
        for (relay in listWriters.keys) scheduleListUpdate(relay)
        listWriters.values.forEach { it.shutdown() }
        listWriters.values.forEach { runCatching { it.awaitTermination(4, TimeUnit.SECONDS) } }
        putPool.shutdown()
        turns.shutdown() // anything queued still goes out
        for (item in folder.value) item.local.delete()
        for ((relay, s) in listStats) Log.i(TAG, "list on $relay: ${s[0]} pieces in ${s[1]} updates, ${listBacklog[relay]?.size ?: 0} left")
        val parts = if (n == 0L) 0 else ((n - 1) / LIVE_PART_SEGMENTS).toInt() + 1
        val seconds = (System.currentTimeMillis() - startedAt) / 1000
        val lastPart = (parts - 1).coerceAtLeast(0)
        val done = JSONObject().put("token", token).put("done", true).toString()
        for (r in Server.relays) httpPost("$r/pending/${liveIds(stream, lastPart).getString("part_id")}", done)
        val friends = audience.value.filter { it.devicePub.isNotBlank() }
        notify(friends, epoch, "", meta(ended = true) { put("segments", n); put("fingerprint", prev) })
        if (mode == LiveMode.PUBLIC) {
            runCatching { cardThread?.join(9000) } // its last card must not land after the end card
            postCard(ended = true)
        }
        // The fingerprint message: to the squad I picked; for a contacts or public live, to the contacts who watched.
        val summaryTo = if (mode == LiveMode.PICK) friends else friends.filter { it.identityPub in everWatched }
        // Live means live: a minute later the pieces are deleted from the relays (viewers a few
        // seconds behind still get the end). Parts whose list expires first go with it anyway.
        val cancel = JSONObject().put("token", token).put("cancel", true).toString()
        Thread({
            runCatching { Thread.sleep(60_000) }
            // every list made, the empty one made ahead for the next part included
            for (p in made.sorted()) for (r in Server.relays) httpPost("$r/pending/${liveIds(stream, p).getString("part_id")}", cancel)
            Log.i(TAG, "live ${stream.take(12)}: ${made.size} piece list(s) wiped")
        }, "live-wipe").start()
        Log.i(TAG, "live ${stream.take(12)} ended after ${seconds}s, $n segments, fingerprint ${prev.take(16)}${endReason?.let { " ($it)" } ?: ""}")
        LiveService.stop(app)
        return LiveSummary(seconds, n, prev, summaryTo, endReason)
    }
}

// ───────────────────────────── watching (viewer side) ─────────────────────────────

internal enum class WatchState { CONNECTING, LIVE, REMOVED, ENDED }

internal class LiveWatch(ctx: Context, val inv: LiveInvite) {
    val state = MutableStateFlow(WatchState.CONNECTING)
    /** Every segment so far carried the streamer's signature and named the one before it. */
    val verified = MutableStateFlow(true)
    val delayMs = MutableStateFlow(-1L)
    val size = MutableStateFlow<Pair<Int, Int>?>(null)
    /** The live's chat since I joined, oldest first. */
    val chat = MutableStateFlow<List<LiveChat>>(emptyList())
    /** The streamer's mailbox, where my messages go. */
    private val streamerTag: String by lazy {
        runCatching { JSONObject(SealCore.mailboxTag(inv.fromDevicePub)).optString("mailbox_tag") }.getOrDefault("")
    }

    private val dir = File(ctx.cacheDir, "live-in").apply { mkdirs() }
    private val running = AtomicBoolean(true)
    @Volatile private var player: LivePlayer? = null

    /** What the streamer shows over the picture now (null: nothing), and the file once it's here. */
    val shown = MutableStateFlow<Shown?>(null)
    /** Or a whiteboard or a note (LiveBoard.kt), straight from the frame. */
    val extra = MutableStateFlow<LiveExtra?>(null)
    /** The last board / note frame, so an unchanged one isn't read again every segment. */
    @Volatile private var extraFrame: ByteArray? = null
    /** The quick path's lines and text for the board on show (LiveBoard.kt), newer than the live's. */
    val fast = MutableStateFlow<List<BoardItem>>(emptyList())
    private val fastInk = FastInk()
    init {
        Thread({ fastLoop() }, "live-fast-ink").apply { isDaemon = true }.start()
    }

    /**
     * While a board is on show: the nearest relay, several times a second, for the streamer's quick
     * notes. Each is opened with the live's key and must be signed by the streamer.
     */
    private fun fastLoop() {
        val tag = boardFastTag(inv.stream)
        val seen = HashSet<String>()
        var newest = 0L
        var lastBoard: String? = null
        while (running.get()) {
            val board = extra.value as? LiveExtra.Board
            if (board == null) {
                lastBoard = null
                if (fast.value.isNotEmpty()) fast.value = emptyList()
                runCatching { Thread.sleep(400) }
                continue
            }
            val body = runCatching { Pieces.relays().firstOrNull()?.let { httpGet("$it/inbox-since/$tag/0") } }.getOrNull()
            val notes = body?.let { runCatching { JSONObject(it).optJSONArray("typing") }.getOrNull() }
            val now = SystemClock.elapsedRealtime()
            var changed = board.id != lastBoard
            lastBoard = board.id
            if (notes != null) {
                val there = HashSet<String>()
                for (i in 0 until notes.length()) {
                    val obj = notes.optJSONObject(i) ?: continue
                    val n = obj.toString()
                    val box = obj.optString("b") // a note is told by its sealed box
                    there += box
                    if (!seen.add(box)) continue
                    val r = runCatching { JSONObject(SealCore.liveOpenComment(inv.stream, inv.keysJson(), n)) }.getOrNull() ?: continue
                    if (!r.optBoolean("ok") || r.optString("from") != inv.from || r.optString("name") != "board") continue
                    val ts = r.optLong("ts")
                    if (ts < newest - 4) continue // an old one the relay still holds
                    newest = maxOf(newest, ts)
                    if (fastInk.take(r.optString("text"), now)) changed = true
                }
                seen.retainAll(there) // the relay has forgotten the rest
            }
            if (fastInk.prune(now)) changed = true
            if (changed) fast.value = fastInk.items(board.id)
            runCatching { Thread.sleep(140) }
        }
    }
    internal data class Shown(val meta: ShowMeta, val file: File? = null, val progress: Float = 0f, val failed: Boolean = false)
    private val showDir = File(ctx.cacheDir, "live-show").apply { mkdirs() }
    /** Fetched already, by first piece: shown again, it's there at once. */
    private val fetched = ConcurrentHashMap<String, File>()
    private val fetching: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val watchId = liveIds(inv.stream, 0).getString("watch_id")

    fun attach(p: LivePlayer) {
        p.onChat = { onChatFrame(it) }
        player = p
    }

    private fun nameOf(from: String, given: String): String = when (from) {
        inv.from -> inv.fromName
        LiveMe.identityPub -> "You"
        else -> LiveMe.friends.firstOrNull { it.identityPub == from }?.name ?: given.ifBlank { "Someone" }
    }

    /** A message the stream carried, at its moment of the picture (player's video thread). */
    private fun onChatFrame(json: String) {
        val c = runCatching { JSONObject(SealCore.liveCheckComment(inv.stream, json)) }.getOrNull() ?: return
        if (!c.optBoolean("ok")) {
            Log.w(TAG, "message in the stream refused: ${c.optString("reason")}")
            verified.value = false
            return
        }
        val id = runCatching { JSONObject(json).optString("sig") }.getOrDefault("")
        val from = c.optString("from")
        chat.value.firstOrNull { it.id == id && it.state != LiveChat.SENT }?.let {
            Log.i(TAG, "my message is back in the stream ${SystemClock.elapsedRealtime() - it.at} ms after Send")
        }
        chat.update { list ->
            val i = list.indexOfFirst { it.id == id }
            if (i >= 0) {
                // one of mine, now in the stream: everyone has it
                list.toMutableList().also { it[i] = it[i].copy(state = LiveChat.SENT) }
            } else {
                val m = LiveChat(id, from, nameOf(from, c.optString("name")), c.optString("text"),
                    mine = from == LiveMe.identityPub, host = from == inv.from)
                (list + m).takeLast(LiveChat.KEEP)
            }
        }
    }

    /** Say something on this live. Null, or why it can't go. */
    fun say(text: String): String? {
        if (inv.removed || state.value != WatchState.LIVE) return "Not connected"
        val ep = inv.keys.keys.maxOrNull() ?: return "Not connected"
        val key = inv.keys[ep] ?: return "Not connected"
        val r = runCatching { JSONObject(SealCore.liveComment(LiveMe.identitySeed, inv.stream, ep, key, LiveMe.name, text)) }.getOrNull()
            ?: return "Couldn't send"
        if (!r.optBoolean("ok")) return if (r.optString("reason") == "too long") "Too long" else "Couldn't send"
        val comment = r.getJSONObject("comment")
        val note = r.getJSONObject("note").toString()
        val tag = streamerTag
        if (tag.isEmpty()) return "Couldn't send"
        chat.update { (it + LiveChat(comment.optString("sig"), LiveMe.identityPub, "You", comment.optString("t"), mine = true, state = LiveChat.SENDING)).takeLast(LiveChat.KEEP) }
        // Every relay at once: the streamer reads whichever is nearest to them.
        for (r2 in Server.relays) Thread({ httpPost("$r2/typing/$tag", note) }, "live-say").start()
        Log.i(TAG, "message sent to ${inv.fromName}")
        return null
    }

    fun stop() {
        running.set(false)
        player?.release()
        player = null
        // What was shown goes with the live (saving it, where allowed, made a copy).
        val mine = inv.stream.take(12) + "-"
        Thread({ showDir.listFiles()?.filter { it.name.startsWith(mine) }?.forEach { it.delete() } }, "live-show-clean").start()
    }

    private val loop = Thread({ follow() }, "live-watch").apply { start() }

    private fun follow() {
        var part = findPart()
        // nothing to show it on yet: don't use up segments (and the key frame) before the screen is ready
        while (running.get() && player == null) runCatching { Thread.sleep(20) }
        var cursor = -1 // -1: just joined, start near the end of the list
        var lastN = -1L
        var lastName = ""
        var lastNew = SystemClock.elapsedRealtime()
        var lastNote = 0L
        val relays = Pieces.relays()
        while (running.get()) {
            if (inv.removed) {
                state.value = WatchState.REMOVED
                break
            }
            val now = SystemClock.elapsedRealtime()
            if (now - lastNote > 4000) {
                lastNote = now
                Thread { sayWatching() }.start()
            }
            val id = liveIds(inv.stream, part).getString("part_id")
            var list: JSONObject? = null
            var code = -1
            for (r in relays) {
                val (c, body) = getList(r, id)
                code = c
                if (body != null) { list = body; break }
            }
            val hashes = list?.optJSONArray("hashes")
            if (list?.optBoolean("cancelled") == true || (code == 404 && state.value == WatchState.LIVE && inv.ended)) {
                state.value = WatchState.ENDED
                break
            }
            if (hashes != null) {
                // Joining: load the last few segments (a key frame is among them) before playing,
                // so the player can start right at the live edge instead of at the oldest one.
                val joining = cursor < 0
                if (joining) {
                    cursor = (hashes.length() - 3).coerceAtLeast(0)
                    player?.holding = true
                }
                while (cursor < hashes.length() && running.get()) {
                    val name = hashes.getString(cursor)
                    when (val r = take(name, relays)) {
                        is Took.Ok -> {
                            if (lastN >= 0 && r.n == lastN + 1 && r.prev != lastName) {
                                verified.value = false
                                Log.w(TAG, "segment ${r.n} does not follow ${lastN}: chain broken")
                            }
                            lastN = r.n
                            lastName = name
                            lastNew = SystemClock.elapsedRealtime()
                            if (state.value == WatchState.CONNECTING) state.value = WatchState.LIVE
                            cursor++
                        }
                        is Took.NoKey -> {
                            if (inv.keys.keys.any { it > r.epoch }) {
                                // An older key than any I hold (let back in just as the key changed): skip it.
                                cursor++
                                continue
                            }
                            // A new key after someone was removed: it is in my mailbox, or I am the one removed.
                            if (!waitForKey(r.epoch)) {
                                state.value = WatchState.REMOVED
                                running.set(false)
                            }
                        }
                        Took.Bad -> {
                            verified.value = false
                            cursor++
                        }
                        Took.Missing -> break // not reachable yet: try again next round
                    }
                }
                if (joining) player?.holding = false
                if (hashes.length() >= LIVE_PART_SEGMENTS && cursor >= hashes.length()) {
                    part++
                    cursor = 0
                    continue
                }
                if (list?.optBoolean("done") == true && cursor >= hashes.length()) {
                    state.value = WatchState.ENDED
                    break
                }
            }
            val quiet = SystemClock.elapsedRealtime() - lastNew
            if ((inv.ended && quiet > 3000) || quiet > 20_000) {
                state.value = WatchState.ENDED
                break
            }
            player?.let { p ->
                delayMs.value = p.delayMs()
                if (size.value == null) p.size?.let { size.value = it }
            }
            // My messages the stream never carried (the streamer's phone didn't get them): say so.
            val stale = SystemClock.elapsedRealtime() - 10_000
            if (chat.value.any { it.state == LiveChat.SENDING && it.at < stale }) {
                chat.update { l -> l.map { if (it.state == LiveChat.SENDING && it.at < stale) it.copy(state = LiveChat.FAILED) else it } }
            }
            // Segments come every LIVE_SEG_MS: rest until the next one is due, then look often
            // until it is there (a late one: back off). Few requests, little waiting.
            val since = SystemClock.elapsedRealtime() - lastNew
            val wait = when {
                since < LIVE_SEG_MS - 120 -> LIVE_SEG_MS - 120 - since
                since < LIVE_SEG_MS * 4 -> 50L
                else -> 250L
            }
            runCatching { Thread.sleep(wait) }
        }
        if (state.value == WatchState.ENDED || state.value == WatchState.REMOVED) LiveInvites.markOver(inv)
    }

    private sealed class Took {
        class Ok(val n: Long, val prev: String) : Took()
        class NoKey(val epoch: Int) : Took()
        object Bad : Took()
        object Missing : Took()
    }

    private fun take(name: String, relays: List<String>): Took {
        val bytes = relays.firstNotNullOfOrNull { getBlob(it, name) } ?: return Took.Missing
        val inF = File(dir, "in-$name")
        val outF = File(dir, "out-$name")
        try {
            inF.writeBytes(bytes)
            val r = JSONObject(SealCore.liveOpenSegment(inv.stream, inv.from, inv.keysJson(), inF.path, outF.path))
            if (!r.optBoolean("ok")) {
                return when (r.optString("reason")) {
                    "no key" -> Took.NoKey(r.optInt("epoch"))
                    else -> {
                        Log.w(TAG, "segment refused: ${r.optString("reason")}")
                        Took.Bad
                    }
                }
            }
            if (r.optString("name") != name) return Took.Bad // the relay handed back something else
            val parsed = LiveFormat.read(outF.readBytes()) ?: return Took.Bad
            parsed.second.lastOrNull { it.track == 4 }?.let { checkOut(it.data) }
            onShow(parsed.second.lastOrNull { it.track == 5 }?.data)
            player?.push(parsed.first, parsed.second)
            if (r.optLong("n") % 20 == 0L) parsed.second.lastOrNull { it.track == 1 }?.let { f ->
                val age = (System.currentTimeMillis() * 1000L - (parsed.first.wallAtPts0Us + f.ptsUs)) / 1000
                Log.i(TAG, "segment ${r.optLong("n")} here: newest picture $age ms old")
            }
            return Took.Ok(r.optLong("n"), r.optString("prev"))
        } finally {
            inF.delete()
            outF.delete()
        }
    }

    /** The segment's show frame (or none: nothing is shown). Something new is fetched on its own thread. */
    private fun onShow(data: ByteArray?) {
        // a whiteboard or a note: everything is in the frame
        if (data != null && extraFrame?.contentEquals(data) == true) return
        val x = data?.let { parseLiveExtra(it) }
        if (x != null) {
            extraFrame = data
            extra.value = x
            if (shown.value != null) shown.value = null
            return
        }
        extraFrame = null
        if (extra.value != null) extra.value = null
        val m = data?.let { ShowMeta.parse(it) }
        if (m == null) {
            if (shown.value != null) {
                shown.value = null
                Log.i(TAG, "${inv.fromName} stopped showing")
            }
            return
        }
        if (shown.value?.meta == m) return
        val first = m.pieces.first()
        fetched[first]?.let {
            shown.value = Shown(m, it, 1f)
            return
        }
        shown.value = Shown(m)
        Log.i(TAG, "${inv.fromName} is showing ${m.kind.wire} ${m.name} (${sizeText(m.size)})")
        if (fetching.add(first)) Thread({ fetchShow(m) }, "live-show").start()
    }

    /** Every piece: fetched, its signature checked, that it is the piece named, opened; in order. */
    private fun fetchShow(m: ShowMeta) {
        val first = m.pieces.first()
        val out = File(showDir, "${inv.stream.take(12)}-${first.take(16)}")
        val t0 = SystemClock.elapsedRealtime()
        val ok = runCatching {
            out.outputStream().use { sink ->
                for ((i, name) in m.pieces.withIndex()) {
                    if (!running.get()) error("closed")
                    var bytes: ByteArray? = null
                    for (attempt in 0 until 4) { // the far relay may not have its copy yet
                        bytes = Pieces.relays().firstNotNullOfOrNull { getBlob(it, name) }
                        if (bytes != null) break
                        Thread.sleep(700)
                    }
                    val inF = File(dir, "show-$name")
                    val plainF = File(dir, "show-plain-$name")
                    try {
                        inF.writeBytes(bytes ?: error("piece ${i + 1} isn't on the relays"))
                        val r = JSONObject(SealCore.liveOpenSegment(inv.stream, inv.from, inv.keysJson(), inF.path, plainF.path))
                        if (!r.optBoolean("ok")) error(r.optString("reason"))
                        if (r.optString("name") != name || r.optLong("n") < SHOW_N0) error("not the piece named")
                        plainF.inputStream().use { it.copyTo(sink) }
                    } finally {
                        inF.delete()
                        plainF.delete()
                    }
                    shown.update { s -> if (s?.meta == m) s.copy(progress = (i + 1f) / m.pieces.size) else s }
                }
            }
        }.onFailure { Log.w(TAG, "couldn't get ${m.name} from ${inv.fromName}: ${it.message}") }.isSuccess
        fetching.remove(first)
        if (ok) {
            fetched[first] = out
            Log.i(TAG, "${m.name} here in ${SystemClock.elapsedRealtime() - t0} ms")
        } else out.delete()
        shown.update { s -> if (s?.meta == m) s.copy(file = if (ok) out else null, failed = !ok) else s }
    }

    /** The streamer's signed out list (a public live): am I on it? Then this live is over for me. */
    private fun checkOut(data: ByteArray) {
        if (inv.removed) return
        val out = runCatching { JSONObject(String(data, Charsets.UTF_8)).optJSONArray("out") }.getOrNull() ?: return
        val me = outId(LiveMe.identityPub)
        if ((0 until out.length()).any { out.optString(it) == me }) {
            inv.removed = true
            LiveInvites.turnedAway(inv.stream)
            Log.i(TAG, "${inv.fromName} removed me from their live")
        }
    }

    /** Up to 8 s for the new key to reach my mailbox. */
    private fun waitForKey(epoch: Int): Boolean {
        val until = SystemClock.elapsedRealtime() + 8000
        while (running.get() && SystemClock.elapsedRealtime() < until) {
            if (inv.keys.containsKey(epoch)) return true
            runCatching { kotlinx.coroutines.runBlocking { LiveInvites.refresh() } }
            if (inv.keys.containsKey(epoch)) return true
            if (inv.removed) return false
            runCatching { Thread.sleep(700) }
        }
        return inv.keys.containsKey(epoch)
    }

    /** The streamer's list holds 30 s per part: find the one being written now. */
    private fun findPart(): Int {
        val relays = Pieces.relays()
        // A part counts once it holds pieces: the streamer makes the next part's list ahead, empty.
        fun exists(p: Int) = relays.any {
            (getList(it, liveIds(inv.stream, p).getString("part_id")).second?.optJSONArray("hashes")?.length() ?: 0) > 0
        }
        val elapsed = (System.currentTimeMillis() / 1000 - inv.started).coerceAtLeast(0)
        var p = (elapsed * 1000 / LIVE_SEG_MS / LIVE_PART_SEGMENTS).toInt()
        while (p > 0 && !exists(p)) p--
        while (exists(p + 1)) p++
        return p
    }

    /** "I'm watching": the same signed note as typing, under this live's watch id. */
    private fun sayWatching() {
        val note = runCatching { JSONObject(SealCore.prefetchNote(LiveMe.identitySeed, watchId, inv.fromDevicePub)) }.getOrNull() ?: return
        if (!note.optBoolean("ok")) return
        val tag = note.optString("mailbox_tag")
        val body = note.getJSONObject("note").toString()
        for (r in Server.relays) httpPost("$r/typing/$tag", body)
    }
}

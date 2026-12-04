package com.denvion.splitseal

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

// ──────────────────────────── send while you type ─────────────────────────────────
//
// A text message is a few hundred bytes; moving it costs nothing. What the recipient waits for
// is the chain: a message's signed leaf must be anchored and FINAL before either phone will
// open it (about 1-1.5 s), and then the recipient's next mailbox check. Both now happen while
// the sender is still typing:
//
//   typing  ──▶ a signed "is typing" note to the relays ──▶ the recipient's app shows
//               "typing…" and checks its mailbox every 0.4 s instead of every 1.5 s
//   a pause ──▶ the draft is sealed and its leaf goes to the batcher: the chain records
//               the exact leaf that Send will use
//   Send    ──▶ draft unchanged: only the ciphertext and the key shares go out. The anchor
//               is already final, so the gateways release the shares at once.
//
// Nothing is readable before Send: no key share and no ciphertext leave the phone until then.
// A draft changed after its pause is never sent; the chain holds only a hash of it (the leaf
// commits to hashes, never to text). Each pre-seal costs one anchor whenever the batcher has
// nothing else to send with it, so they are limited (see [PreSeal]).

private const val TAG = "FastText"

/** The sender repeats its typing note this often while the text keeps changing. */
internal const val TYPING_NOTE_EVERY_MS = 4_000L
/** "typing…" stays on screen this long after the last note. */
internal const val TYPING_SHOWN_MS = 6_000L
/** After a typing note the recipient checks its mailbox quickly for this long... */
internal const val HOT_WINDOW_MS = 15_000L
/** ...this often. */
internal const val HOT_POLL_MS = 400L
/** A pause this long in typing seals the draft ahead of Send. */
internal const val PRESEAL_PAUSE_MS = 700L

/** Tell the other phone we are typing. Posted to every relay: we cannot know which is theirs. */
internal fun sendTypingNote(myIdentitySeed: String, peerDevicePub: String) {
    if (myIdentitySeed.isBlank() || peerDevicePub.isBlank()) return
    // The note is the Send-before-Send note (signed, addressed to their device, timestamped)
    // with a random seal id: nothing is sent under that id, so it can only ever mean "typing".
    val note = runCatching {
        JSONObject(SealCore.prefetchNote(myIdentitySeed, hex32(), peerDevicePub))
    }.getOrNull() ?: return
    if (!note.optBoolean("ok")) return
    val tag = note.optString("mailbox_tag")
    val body = note.getJSONObject("note").toString()
    for (r in Server.relays) httpPost("$r/typing/$tag", body)
}

private fun hex32(): String {
    val b = ByteArray(32)
    java.security.SecureRandom().nextBytes(b)
    return b.joinToString("") { "%02x".format(it) }
}

/**
 * Mailbox reads that move only what is new.
 *
 * Before, every check downloaded the WHOLE mailbox (every message ever received) from EVERY
 * relay and waited for the slowest; from Sydney the European relay alone takes most of a second.
 * Now each relay is asked only for the items after the last one this phone has read there, the
 * nearest relay on every check and the others every few seconds (and at once if the nearest
 * fails). The relays copy messages to each other, and every sender posts to all of them.
 * Callers still get the full merged list, as before.
 */
internal object InboxSync {
    /** Ask the far relay(s) at least this often. */
    private const val FAR_EVERY_MS = 6_000L
    /** Read everything again from the start this often, in case a relay restarted. */
    private const val FULL_EVERY_MS = 120_000L

    private val lock = Mutex()
    private var tag = ""
    private val items = LinkedHashMap<String, JSONObject>()
    private val cursor = HashMap<String, Int>()
    private val legacy: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private var farAt = 0L
    private var fullAt = 0L
    private val notesSeen = LinkedHashSet<String>()
    /** seal id -> when (SystemClock) it first showed up; 0 = it was already there at startup. */
    private val arrived = ConcurrentHashMap<String, Long>()
    private var startupRead = true

    /** Did this item land in the mailbox while the app was running, within `ms`? */
    fun arrivedWithin(sealId: String, ms: Long): Boolean =
        arrived[sealId]?.let { it > 0L && SystemClock.elapsedRealtime() - it < ms } ?: true

    /** identity pub -> when (SystemClock) a verified typing note from them last arrived. */
    val typing = MutableStateFlow<Map<String, Long>>(emptyMap())

    fun isTyping(identityPub: String): Boolean =
        typing.value[identityPub]?.let { SystemClock.elapsedRealtime() - it < TYPING_SHOWN_MS } == true

    /** Recently typing to us: check the mailbox quickly. */
    fun isHot(identityPub: String): Boolean =
        typing.value[identityPub]?.let { SystemClock.elapsedRealtime() - it < HOT_WINDOW_MS } == true

    /** Their message has arrived: they are not typing any more. */
    fun stopTyping(identityPub: String) {
        if (typing.value.containsKey(identityPub)) typing.update { it - identityPub }
    }

    private class Read(val items: List<JSONObject>, val next: Int?, val total: Int, val notes: List<JSONObject>)

    suspend fun fetch(myTag: String, myDevicePub: String): List<JSONObject> = lock.withLock {
        if (myTag != tag) {
            tag = myTag
            items.clear(); cursor.clear(); farAt = 0L; fullAt = 0L
            arrived.clear(); startupRead = true
        }
        val now = SystemClock.elapsedRealtime()
        if (now - fullAt > FULL_EVERY_MS) {
            cursor.clear()
            fullAt = now
        }
        val ranked = withContext(Dispatchers.IO) { Pieces.relays() }
        val askAll = ranked.size <= 1 || now - farAt > FAR_EVERY_MS
        val first = if (askAll) ranked else ranked.take(1)
        if (askAll) farAt = now
        var reads = readAll(first, myTag)
        if (reads.none { it.second != null } && first.size < ranked.size) {
            reads = readAll(ranked - first.toSet(), myTag) // the nearest is down: ask the rest now
        }
        for ((r, read) in reads) {
            if (read == null) continue
            for (o in read.items) {
                val id = o.optString("seal_id")
                if (id.isNotEmpty() && !items.containsKey(id)) {
                    items[id] = o
                    arrived[id] = if (startupRead) 0L else now
                }
            }
            if (read.next != null) {
                val from = cursor[r] ?: 0
                // A relay that now holds fewer items than we had read restarted: read it all again.
                cursor[r] = if (read.total in 0 until from) 0 else read.next
            }
            for (n in read.notes) noteTyping(n, myDevicePub)
        }
        if (reads.any { it.second != null }) startupRead = false
        items.values.toList()
    }

    private suspend fun readAll(relays: List<String>, myTag: String): List<Pair<String, Read?>> = coroutineScope {
        relays.map { r ->
            val from = cursor[r] ?: 0
            async(Dispatchers.IO) { r to readRelay(r, myTag, from) }
        }.awaitAll()
    }

    private fun readRelay(r: String, myTag: String, from: Int): Read? {
        if (r !in legacy) {
            val (code, body) = getWithCode("$r/inbox-since/$myTag/$from")
            if (code == 200 && body != null) {
                val o = runCatching { JSONObject(body) }.getOrNull() ?: return null
                return Read(objects(o.optJSONArray("items")), o.optInt("next", from), o.optInt("total", -1), objects(o.optJSONArray("typing")))
            }
            if (code != 404) return null
            legacy += r // an older relay: whole-mailbox reads only
            Log.i(TAG, "$r has no /inbox-since; reading its whole mailbox")
        }
        val body = httpGet("$r/inbox/$myTag") ?: return null
        val arr = runCatching { JSONArray(body) }.getOrNull() ?: return null
        return Read(objects(arr), null, -1, emptyList())
    }

    private fun noteTyping(note: JSONObject, myDevicePub: String) {
        // A message for my live (Live.kt): sealed under the live's key, opened there.
        if (note.has("lc")) {
            LiveHost.onCommentNote(note)
            return
        }
        val sig = note.optString("sig")
        if (sig.isBlank() || !notesSeen.add(sig)) return
        if (notesSeen.size > 512) notesSeen.remove(notesSeen.first())
        val v = runCatching { JSONObject(SealCore.verifyPrefetchNote(note.toString(), myDevicePub)) }.getOrNull() ?: return
        if (!v.optBoolean("ok")) return
        // Signed by `from`, for this device. Old notes replayed by someone else are ignored.
        if (kotlin.math.abs(System.currentTimeMillis() / 1000L - v.optLong("ts")) > 60) return
        val from = v.optString("from")
        // Someone watching my live sends the same note under the live's watch id (Live.kt).
        if (LiveHost.onWatchNote(v.optString("seal"), from)) return
        val at = SystemClock.elapsedRealtime()
        typing.update { it + (from to at) }
    }

    private fun objects(a: JSONArray?): List<JSONObject> =
        if (a == null) emptyList() else (0 until a.length()).mapNotNull { a.optJSONObject(it) }

    private fun getWithCode(url: String): Pair<Int, String?> = try {
        val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
            connectTimeout = 4000; readTimeout = 4000
        }
        val code = conn.responseCode
        code to (if (code == 200) conn.inputStream.bufferedReader().use { it.readText() } else null)
    } catch (e: Exception) {
        -1 to null
    }
}

/**
 * The draft, sealed ahead of Send.
 *
 * After a pause in typing, [prepare] seals the current text and hands its leaf to the batcher,
 * so the leaf is anchored while the user reads over what they wrote. [take] gives that sealed
 * message to Send if the text and settings are still exactly the same; otherwise Send seals
 * as before.
 *
 * Cost: a pre-seal that is never sent still went to the batcher. When nobody else's leaf is
 * in the same batch, that is one anchor transaction (paid by the chat service, not the user).
 * So at most [MAX_PER_MESSAGE] per message, and not more often than every [MIN_GAP_MS].
 */
internal class PreSeal(
    private val scope: CoroutineScope,
    private val seal: suspend (text: String, fast: Boolean, destroyAt: Long) -> JSONObject?,
) {
    private data class Key(val text: String, val fast: Boolean, val destroyAt: Long)

    private var current: Pair<Key, Deferred<JSONObject?>>? = null
    private var made = 0
    private var lastAt = 0L
    private var startedAt = 0L

    /** How long to wait before another pre-seal is allowed (0 = now). */
    fun waitBeforeNext(): Long = (lastAt + MIN_GAP_MS - SystemClock.elapsedRealtime()).coerceAtLeast(0L)

    fun prepare(text: String, fast: Boolean, destroyAt: Long) {
        val key = Key(text, fast, destroyAt)
        if (text.isBlank() || current?.first == key || made >= MAX_PER_MESSAGE) return
        made++
        lastAt = SystemClock.elapsedRealtime()
        startedAt = lastAt
        current = key to scope.async(Dispatchers.IO) { runCatching { seal(text, fast, destroyAt) }.getOrNull() }
    }

    /** The message already sealed for exactly this text and settings, or null (seal it now). */
    fun take(text: String, fast: Boolean, destroyAt: Long): Pair<Deferred<JSONObject?>, Long>? {
        val c = current
        val ahead = SystemClock.elapsedRealtime() - startedAt
        reset()
        return if (c != null && c.first == Key(text, fast, destroyAt)) c.second to ahead else null
    }

    fun reset() {
        current = null
        made = 0
    }

    companion object {
        const val MAX_PER_MESSAGE = 3
        const val MIN_GAP_MS = 2_000L
    }
}

/**
 * Batch proofs fetched by the SENDER for messages sealed while typing, carried inside the
 * message so the recipient need not ask a batcher (often on another continent) for it.
 * The recipient checks a carried proof against the chain like any other.
 */
internal object CarriedProofs {
    private val proofs = ConcurrentHashMap<String, String>()

    /** Wait for the pre-sealed leaf's anchor, then keep its proof for Send. */
    fun fetchSoon(scope: CoroutineScope, sealId: String) {
        scope.launch(Dispatchers.IO) {
            val until = SystemClock.elapsedRealtime() + 10_000L
            while (SystemClock.elapsedRealtime() < until) {
                for (b in Server.batchersForSeal(sealId)) {
                    val body = httpGet("$b/proof/$sealId") ?: continue // 425 until anchored
                    val sig = runCatching { JSONObject(body).optString("anchor_signature") }.getOrNull().orEmpty()
                    if (sig.isNotBlank()) {
                        proofs[sealId] = body
                        if (proofs.size > 64) proofs.keys.firstOrNull()?.let { proofs.remove(it) }
                        Log.i(TAG, "proof for ${sealId.take(12)} is here, ready to travel with it")
                        return@launch
                    }
                }
                delay(400)
            }
        }
    }

    fun take(sealId: String): String? = proofs.remove(sealId)
}

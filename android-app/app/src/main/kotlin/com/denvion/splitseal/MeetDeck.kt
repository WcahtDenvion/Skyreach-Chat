package com.denvion.splitseal

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

// ─────────────── a presented document on everyone's phone (owner 2026-12-06: "pretty slow") ───────────────
//
// What the host presents goes out as video (MeetShare.kt), drawing and all, for every app. But video
// is as slow as its slowest part (encoder, the node in London, the decoder, a reconnect), so the
// document itself also goes to everyone, and each phone shows the pages itself, sharp:
//
//   * the PDF (or the photo) is sealed in pieces on the relays' blob store, as a meeting chat file is
//     (MeetFiles.kt, under the meeting's file key, signed by the host); a small description (what it
//     is, how many pages, the pieces) is one more sealed blob;
//   * where the host is (which document, page, the drawing on it) goes as a tiny note, sealed under a
//     key made from the meeting key and signed by the host (seal-ffi live_comment, as a live's quick
//     board notes), to every relay's short-lived store (POST /typing/<tag>), on every change and every
//     1.5 s; a page's drawing goes up as a sealed blob once the pen rests, its name in the note;
//   * lines and letters as they're drawn go as quick notes the same way (LiveBoard.kt fastStrokeNote).
//
// The others poll their nearest relay several times a second while the host presents, check every
// note and blob is the host's (the node's roster says who hosts), and draw the page and the ink
// themselves. A page turn or a line is then a few hundred bytes over plain HTTPS to a relay nearby:
// no video, no node, no WebRTC on the way. Until the document is on a phone, or if the host's notes
// stop for 6 s, that phone shows the video. Nothing changes on the node or the relays. The files are
// kept in the app's cache for the meeting only.

/** The host says where it is this often (someone joining, or who missed a note, is caught up this soon). */
private const val DECK_EVERY_MS = 1500L
/** A phone looks for the host's notes this often while a document is up. */
private const val DECK_POLL_MS = 140L
/** No word from the host this long: back to the video. */
private const val DECK_STALE_MS = 6000L
/** A page's drawing goes up once the pen has rested this long. */
private const val DECK_INK_SETTLE_MS = 250L
/** A page shown on a phone is at most this long (as the host's picture of it). */
private const val DECK_PAGE_SIDE = SHARE_DOC_SIDE

private val HEX64 = Regex("[0-9a-f]{64}")

private fun tagged(domain: String, hex: String): String {
    val d = MessageDigest.getInstance("SHA-256")
    d.update(domain.toByteArray(Charsets.UTF_8))
    d.update(hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray())
    return d.digest().joinToString("") { "%02x".format(it) }
}

/** The keys and the relay tag of a meeting's document: made from the meeting key and room, never them. */
private fun deckNoteKey(meetingKey: String) = tagged("DSCP-2/meet-deck-note", meetingKey)
private fun deckBlobKey(meetingKey: String) = tagged("DSCP-2/meet-deck-blob", meetingKey)
private fun deckTag(room: String) = tagged("DSCP-2/meet-deck", room)

/**
 * A meeting's document files: one folder per meeting under the app's cache, gone when the meeting
 * ends. Folders of other meetings (an app stopped mid-meeting never cleared its own) go now.
 */
private fun deckRoot(app: Context, room: String): File {
    val all = File(app.cacheDir, "meet-deck")
    runCatching { all.listFiles()?.forEach { if (it.name != room.take(16)) it.deleteRecursively() } }
    return File(all, room.take(16))
}

private fun kOf(i: BoardItem): Int = when (i) {
    is BoardStroke -> i.k
    is BoardLabel -> i.k
}

/**
 * Where the host is: the document (its description's blob; "" = stopped presenting), the page's
 * board id and number, how many pages, a number that grows with every note, the page's drawing
 * (its blob; "" = nothing drawn) and the highest line or text number the host had drawn on it.
 */
internal data class DeckState(
    val deck: String, val board: String, val page: Int, val pages: Int, val v: Long, val ink: String, val upTo: Int,
) {
    fun text(): String = JSONObject().put("d", deck).put("i", board).put("p", page).put("n", pages)
        .put("v", v).put("h", ink).put("q", upTo).toString()

    /** Same document, page and drawing (the heartbeat repeats them with a new number). */
    fun sameAs(o: DeckState?) = o != null && deck == o.deck && board == o.board && page == o.page && ink == o.ink

    companion object {
        fun of(text: String): DeckState? = runCatching {
            val o = JSONObject(text)
            val d = o.optString("d")
            val h = o.optString("h")
            if (d.isNotEmpty() && !HEX64.matches(d)) return null
            if (h.isNotEmpty() && !HEX64.matches(h)) return null
            val pages = o.optInt("n").coerceIn(0, 2000)
            DeckState(d, o.optString("i").take(16), o.optInt("p").coerceIn(0, maxOf(0, pages - 1)), pages, o.optLong("v"), h, o.optInt("q").coerceAtLeast(0))
        }.getOrNull()
    }
}

/** A page as this phone shows it: the picture, its shape, and the drawing the host put up for it. */
internal data class MeetDeckView(
    val deck: String, val board: String, val page: Int, val pages: Int, val paper: ImageBitmap, val ratio: Float, val items: List<BoardItem>,
)

/** Seal [plain] (signed by me, under [key], numbered [n]) and put it on the nearest relay: its name, or null. Blocking. */
private fun sealDeckBlob(dir: File, room: String, key: String, n: Long, plain: ByteArray): String? {
    dir.mkdirs()
    val p = File(dir, "b-${System.nanoTime()}")
    val s = File(dir, "s-${System.nanoTime()}")
    try {
        p.writeBytes(plain)
        val r = JSONObject(SealCore.liveSealSegment(LiveMe.identitySeed, room, 0, n, "", key, p.path, s.path))
        if (!r.optBoolean("ok")) return null
        val name = r.optString("name")
        return if (HEX64.matches(name) && Pieces.upload(name, s, 0)) name else null
    } catch (e: Exception) {
        Log.w("Meet", "deck blob not sealed: ${e.message}")
        return null
    } finally {
        p.delete()
        s.delete()
    }
}

/** Fetch the blob [name], check it was sealed by [from] under [key], and open it. Blocking. */
private fun openDeckBlob(dir: File, room: String, from: String, key: String, name: String): ByteArray? {
    dir.mkdirs()
    if (!Pieces.fetchInto(dir, name, 0)) return null
    val sealed = File(dir, name)
    val plain = File(dir, "o-${System.nanoTime()}")
    return try {
        val r = JSONObject(SealCore.liveOpenSegment(room, from, JSONObject().put("0", key).toString(), sealed.path, plain.path))
        if (r.optBoolean("ok") && r.optString("name") == name) plain.readBytes() else null
    } catch (_: Exception) {
        null
    } finally {
        sealed.delete()
        plain.delete()
    }
}

// ── the host ──

/** The host's side: the document goes up, then where the host is, as it changes. */
internal class DeckOut(app: Context, private val room: String, meetingKey: String, private val fileKey: String) {
    private val noteKey = deckNoteKey(meetingKey)
    private val blobKey = deckBlobKey(meetingKey)
    private val tag = deckTag(room)
    private val root = deckRoot(app, room)
    private val dir = File(root, "out")
    /** Notes and the heartbeat: one at a time, in order. */
    private val work = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "meet-deck") }
    /** A page's drawing going up (quick notes don't wait for it). */
    private val inkWork = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "meet-deck-ink") }
    /** The document itself (it can take a while; notes don't wait for it). */
    private val upload = Executors.newSingleThreadExecutor { r -> Thread(r, "meet-deck-up") }
    private val posters = ConcurrentHashMap<String, ExecutorService>()
    private val version = AtomicLong(System.currentTimeMillis())
    private val closed = AtomicBoolean(false)
    // under `this`
    private var serial = 0
    private var deck = ""
    private var board = ""
    private var page = 0
    private var pages = 0
    /** board -> its drawing's blob ("" = nothing) and the highest number in it. */
    private val inks = HashMap<String, Pair<String, Int>>()
    /** board -> the newest drawing not up yet. */
    private val pending = HashMap<String, List<BoardItem>>()
    /** board -> the highest line or text number seen on it. */
    private val upTo = HashMap<String, Int>()
    private var heartbeat: ScheduledFuture<*>? = null
    private var settle: ScheduledFuture<*>? = null

    /**
     * A new document or photo ([kind] "pdf" or "image", [pageCount] pages). [write] puts the file to
     * send in the file it's given (on the upload thread; false: it couldn't); until it's up,
     * everyone sees the video.
     */
    fun start(kind: String, name: String, mime: String, pageCount: Int, write: (File) -> Boolean) {
        if (closed.get()) return
        val s = synchronized(this) {
            serial += 1
            deck = ""
            pages = pageCount
            inks.clear()
            pending.clear()
            upTo.clear()
            serial
        }
        upload.execute {
            dir.mkdirs()
            val file = File(dir, "doc-${System.nanoTime()}")
            val ok = runCatching { write(file) }.getOrDefault(false)
            if (!ok || file.length() <= 0 || file.length() > MEET_FILE_MAX_BYTES) {
                Log.i("Meet", "deck: not sent (${file.length()} bytes); the video carries it")
                file.delete()
                return@execute
            }
            val t0 = SystemClock.elapsedRealtime()
            val pieces = sealAndUploadMeetFile(file, room, LiveMe.identitySeed, fileKey) {}
            val size = file.length()
            file.delete()
            if (pieces == null) {
                Log.w("Meet", "deck: the document didn't go up")
                return@execute
            }
            val info = JSONObject().put(
                "deck", JSONObject().put("k", kind).put("pg", pageCount).put("f", MeetFile(name, mime, size, pieces).toJson()),
            )
            val h = sealDeckBlob(dir, room, blobKey, 0, info.toString().toByteArray(Charsets.UTF_8)) ?: return@execute
            synchronized(this) {
                if (serial != s) return@execute
                deck = h
            }
            Log.i("Meet", "deck: $kind of $pageCount page(s), $size bytes, up in ${SystemClock.elapsedRealtime() - t0} ms")
            work.execute { postState() }
            synchronized(this) {
                heartbeat?.cancel(false)
                heartbeat = runCatching {
                    work.scheduleWithFixedDelay({ postState() }, DECK_EVERY_MS, DECK_EVERY_MS, TimeUnit.MILLISECONDS)
                }.getOrNull()
            }
        }
    }

    /** The host shows page [page] (board id [board]). */
    fun page(board: String, page: Int) {
        Log.i("Meet", "deck: page ${page + 1} on")
        synchronized(this) {
            this.board = board
            this.page = page
        }
        runCatching { work.execute { postState() } }
    }

    /** The host drew on [board]: it goes up once the pen rests. */
    fun ink(board: String, items: List<BoardItem>) {
        synchronized(this) {
            pending[board] = items
            upTo[board] = maxOf(upTo[board] ?: 0, items.maxOfOrNull { kOf(it) } ?: 0)
            settle?.cancel(false)
            settle = runCatching { inkWork.schedule({ flushInk() }, DECK_INK_SETTLE_MS, TimeUnit.MILLISECONDS) }.getOrNull()
        }
    }

    /** A quick note from the editor (a bit of a line, a letter): to everyone at once. */
    fun fast(payload: String) {
        if (synchronized(this) { deck.isEmpty() }) return
        runCatching { work.execute { note("board", payload) } }
    }

    /** Presenting stopped: everyone back to nothing on the stage. */
    fun stop() {
        val was = synchronized(this) {
            serial += 1
            val d = deck
            deck = ""
            heartbeat?.cancel(false)
            heartbeat = null
            settle?.cancel(false)
            inks.clear()
            pending.clear()
            d
        }
        if (was.isNotEmpty()) runCatching {
            work.execute { note("deck", DeckState("", "", 0, 0, version.incrementAndGet(), "", 0).text()) }
        }
    }

    fun close() {
        stop()
        closed.set(true)
        runCatching { work.execute { root.deleteRecursively() } }
        work.shutdown()
        inkWork.shutdown()
        upload.shutdownNow()
        posters.values.forEach { it.shutdown() }
    }

    private fun flushInk() {
        val todo = synchronized(this) { HashMap(pending).also { pending.clear() } }
        for ((b, items) in todo) {
            val h = if (items.isEmpty()) "" else {
                sealDeckBlob(dir, room, blobKey, version.incrementAndGet(), LiveExtra.Board(b, items).frame()) ?: continue
            }
            synchronized(this) { inks[b] = h to (upTo[b] ?: 0) }
        }
        runCatching { work.execute { postState() } }
    }

    private fun postState() {
        val st = synchronized(this) {
            if (deck.isEmpty()) return
            val ink = inks[board]
            DeckState(deck, board, page, pages, version.incrementAndGet(), ink?.first ?: "", ink?.second ?: 0)
        }
        note("deck", st.text())
    }

    /** Seal a note (signed by me) and send it to every relay. On [work]. */
    private fun note(name: String, text: String) {
        val r = runCatching { JSONObject(SealCore.liveComment(LiveMe.identitySeed, room, 0, noteKey, name, text)) }.getOrNull()
        if (r == null || !r.optBoolean("ok")) return
        val n = r.getJSONObject("note").toString()
        for (relay in Server.relays) {
            val p = posters.getOrPut(relay) { Executors.newSingleThreadExecutor { x -> Thread(x, "meet-deck-post").apply { isDaemon = true } } }
            runCatching { p.execute { httpPost("$relay/typing/$tag", n) } }
        }
    }
}

// ── everyone else ──

/**
 * The others' side: while the host presents a document or photo ([wanted]), the nearest relay
 * several times a second for the host's notes ([hostId] signs them); the document is fetched once,
 * and each page shown with its drawing ([view]) and the lines being drawn ([fast]).
 */
internal class DeckIn(
    private val app: Context,
    private val room: String,
    meetingKey: String,
    private val fileKey: String,
    private val hostId: () -> String?,
    private val wanted: () -> Boolean,
    private val view: MutableStateFlow<MeetDeckView?>,
    private val fast: MutableStateFlow<List<BoardItem>>,
) {
    private val noteKeys = JSONObject().put("0", deckNoteKey(meetingKey)).toString()
    private val blobKey = deckBlobKey(meetingKey)
    private val tag = deckTag(room)
    private val root = deckRoot(app, room)
    private val dir = File(root, "in")
    private val running = AtomicBoolean(true)
    private val ink = FastInk()
    /** The newest state from the host, and who signed it. */
    @Volatile private var want: DeckState? = null
    @Volatile private var from = ""
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "meet-deck-in") }
    private val queued = AtomicBoolean(false)
    // the worker's own
    private var loaded = ""
    private var failed = ""
    private var doc: MeetDoc? = null
    private var image: Bitmap? = null
    private var pageCount = 0
    private val pageCache = object : LinkedHashMap<Int, Bitmap>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, Bitmap>?) = size > 3
    }
    private val inkCache = object : LinkedHashMap<String, List<BoardItem>>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<BoardItem>>?) = size > 24
    }

    init {
        Thread({ loop() }, "meet-deck-poll").apply { isDaemon = true }.start()
    }

    fun close() {
        running.set(false)
        runCatching {
            worker.execute {
                runCatching { doc?.close() }
                doc = null
                root.deleteRecursively()
            }
        }
        worker.shutdown()
        view.value = null
        fast.value = emptyList()
    }

    private fun loop() {
        val seen = HashSet<String>()
        var lastState = 0L
        var lastPeek = 0L
        while (running.get()) {
            val now = SystemClock.elapsedRealtime()
            val host = hostId()
            if (host == null) {
                runCatching { Thread.sleep(400) }
                continue
            }
            // Several times a second while the host presents; otherwise a look now and then, as the
            // roster can be late saying so (the notes come straight from the relays).
            if (!wanted() && want == null && now - lastPeek < DECK_EVERY_MS) {
                runCatching { Thread.sleep(150) }
                continue
            }
            lastPeek = now
            val body = runCatching { Pieces.relays().firstOrNull()?.let { httpGet("$it/inbox-since/$tag/0") } }.getOrNull()
            val notes = body?.let { runCatching { JSONObject(it).optJSONArray("typing") }.getOrNull() }
            var changed = false
            var newest: DeckState? = null
            if (notes != null) {
                val there = HashSet<String>()
                for (i in 0 until notes.length()) {
                    val obj = notes.optJSONObject(i) ?: continue
                    val box = obj.optString("b")
                    there += box
                    if (!seen.add(box)) continue
                    val r = runCatching { JSONObject(SealCore.liveOpenComment(room, noteKeys, obj.toString())) }.getOrNull() ?: continue
                    if (!r.optBoolean("ok") || r.optString("from") != host) continue
                    when (r.optString("name")) {
                        "deck" -> DeckState.of(r.optString("text"))?.let { st -> if (st.v > (newest?.v ?: 0)) newest = st }
                        "board" -> if (ink.take(r.optString("text"), now)) changed = true
                    }
                }
                seen.retainAll(there)
            }
            val st = newest
            if (st != null && st.v > (want?.v ?: 0)) {
                lastState = now
                val before = want
                from = host
                want = st
                if (st.deck.isEmpty()) {
                    drop()
                } else if (!st.sameAs(before) || view.value == null) {
                    kick()
                }
            }
            if (want != null && now - lastState > DECK_STALE_MS) drop() // the host went quiet: the video
            if (ink.prune(now)) changed = true
            if (changed) fast.value = want?.let { ink.items(it.board) } ?: emptyList()
            runCatching { Thread.sleep(DECK_POLL_MS) }
        }
    }

    private fun drop() {
        want = null
        view.value = null
        fast.value = emptyList()
    }

    private fun kick() {
        if (queued.compareAndSet(false, true)) runCatching { worker.execute { sync() } }.onFailure { queued.set(false) }
    }

    /** Bring the page on show up to the newest state: the document, the page, its drawing. On the worker. */
    private fun sync() {
        queued.set(false)
        val st = want ?: return
        if (st.deck.isEmpty() || !running.get()) return
        val signer = from
        if (st.deck != loaded) {
            if (st.deck == failed) return
            view.value = null
            if (!load(st.deck, signer)) {
                failed = st.deck
                return
            }
            loaded = st.deck
        }
        if (want?.deck != st.deck) return kick()
        val paper = pageOf(st.page) ?: return
        val ratio = paper.width.toFloat() / paper.height
        val cur = view.value
        val known: List<BoardItem>? = when {
            st.ink.isEmpty() -> emptyList()
            else -> inkCache[st.ink]
        }
        if (known != null) {
            ink.dropAbsent(st.board, st.upTo, known.map { kOf(it) }.toSet())
            publish(st, paper, ratio, known)
        } else {
            // the page at once (with what was on it, if it's the same page), its drawing a moment later
            publish(st, paper, ratio, if (cur?.board == st.board) cur.items else emptyList())
            val bytes = openDeckBlob(dir, room, signer, blobKey, st.ink)
            val b = bytes?.let { parseLiveExtra(it) } as? LiveExtra.Board
            if (b != null) {
                inkCache[st.ink] = b.items
                ink.dropAbsent(st.board, st.upTo, b.items.map { kOf(it) }.toSet())
                if (want?.sameAs(st) == true) publish(st, paper, ratio, b.items)
            }
        }
        if (want?.sameAs(st) != true) return kick()
        // the next page, ready before it's asked for
        if (st.page + 1 < pageCount) pageOf(st.page + 1)
    }

    private fun publish(st: DeckState, paper: Bitmap, ratio: Float, items: List<BoardItem>) {
        val before = view.value
        if (before == null || before.board != st.board) Log.i("Meet", "deck: page ${st.page + 1} shown")
        view.value = MeetDeckView(st.deck, st.board, st.page, maxOf(st.pages, pageCount), paper.asImageBitmap(), ratio, items)
        fast.value = ink.items(st.board)
    }

    /** Fetch and open the document [deck] the host [signer] put up. */
    private fun load(deck: String, signer: String): Boolean {
        val t0 = SystemClock.elapsedRealtime()
        runCatching { doc?.close() }
        doc = null
        image = null
        pageCache.clear()
        val bytes = openDeckBlob(dir, room, signer, blobKey, deck) ?: return false
        val t1 = SystemClock.elapsedRealtime()
        val o = runCatching { JSONObject(String(bytes, Charsets.UTF_8)).getJSONObject("deck") }.getOrNull() ?: return false
        val f = o.optJSONObject("f")?.let { MeetFile.fromJson(it) } ?: return false
        val kind = o.optString("k")
        val out = File(dir, "deck-${deck.take(16)}" + if (kind == "pdf") ".pdf" else ".img")
        if (!out.exists() && !fetchMeetFile(f, room, signer, fileKey, out) {}) return false
        when (kind) {
            "pdf" -> {
                val d = runCatching { MeetDoc(app, Uri.fromFile(out)) }.getOrNull() ?: return false
                doc = d
                pageCount = d.pages
            }
            "image" -> {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(out.path, bounds)
                var sample = 1
                while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= DECK_PAGE_SIDE) sample *= 2
                image = BitmapFactory.decodeFile(out.path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return false
                pageCount = 1
            }
            else -> return false
        }
        Log.i("Meet", "deck: $kind of $pageCount page(s), ${f.size} bytes, here in ${SystemClock.elapsedRealtime() - t0} ms (description ${t1 - t0} ms)")
        return true
    }

    private fun pageOf(i: Int): Bitmap? {
        pageCache[i]?.let { return it }
        val b = image ?: doc?.let { d -> if (i in 0 until d.pages) runCatching { d.render(i) }.getOrNull() else null } ?: return null
        pageCache[i] = b
        return b
    }
}

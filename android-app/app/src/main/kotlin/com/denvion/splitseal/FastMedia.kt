package com.denvion.splitseal

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

// ───────────────────────────── fast media ─────────────────────────────────────
//
// Send-before-Send. A video's encrypted pieces travel BEFORE the user presses Send:
//
//   recording / shrinking ──▶ piece encrypted the moment it exists ──▶ uploaded to a relay
//                                                                    ──▶ the recipient's phone
//                                                                        pulls it down at once
//   Send ──▶ only the manifest + key shares go out (a few hundred bytes) ──▶ it opens at once
//
// The pieces are useless until Send: the key never leaves this phone until then, and it is
// only released after the chain records the send. Cancel, and nothing can ever open them.
//
// Each piece is uploaded ONCE, alternating between the relays; the relays copy pieces to each
// other over their own (much faster) links.

private const val TAG = "FastMedia"

/** Pieces are 1 MiB (seal-core DEFAULT_CHUNK_SIZE). */
internal const val PIECE_BYTES = 1024L * 1024L

/** Largest single item (seal-ffi MAX_STREAM_MEDIA_BYTES). */
internal const val MAX_STREAM_BYTES = 512L * 1024L * 1024L

internal fun mbLabel(bytes: Long): String =
    if (bytes < 1_000_000) "${bytes / 1000} KB" else String.format(java.util.Locale.US, "%.1f MB", bytes / 1_000_000.0)

private fun randomHex32(): String {
    val b = ByteArray(32)
    java.security.SecureRandom().nextBytes(b)
    return b.joinToString("") { "%02x".format(it) }
}

/** Upload and download of encrypted pieces. */
internal object Pieces {
    @Volatile private var ranked: List<String> = emptyList()
    @Volatile private var rankedAt = 0L

    /**
     * The relays, nearest first. The two relays are on opposite sides of the world (Sydney and
     * Europe): a 1 MiB piece takes a quarter of a second to the near one and several seconds to
     * the far one. Each phone talks to its nearest relay; the relays copy pieces between
     * themselves, so a sender in Sydney and a recipient in Europe each use their own.
     * Measured with one small request to each, remembered for ten minutes.
     */
    fun relays(): List<String> {
        val all = Server.relays
        val now = SystemClock.elapsedRealtime()
        if (ranked.size == all.size && ranked.toSet() == all.toSet() && now - rankedAt < 10 * 60_000L) return ranked
        val times = LongArray(all.size) { Long.MAX_VALUE }
        val probes = all.mapIndexed { i, r ->
            Thread {
                val t0 = SystemClock.elapsedRealtime()
                if (httpGet("$r/stats") != null) times[i] = SystemClock.elapsedRealtime() - t0
            }.apply { start() }
        }
        probes.forEach { it.join(4500) }
        val order = all.indices.sortedBy { times[it] }
        ranked = order.map { all[it] }
        rankedAt = now
        Log.i(TAG, "relays by distance: " + order.joinToString(", ") {
            "${all[it]} " + if (times[it] == Long.MAX_VALUE) "unreachable" else "${times[it]} ms"
        })
        return ranked
    }

    /** Upload one piece to ONE relay, the nearest that takes it. The relays copy it onward. */
    @Suppress("UNUSED_PARAMETER")
    fun upload(hash: String, file: File, index: Int): Boolean {
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return false
        for (r in relays()) {
            if (put(r, hash, bytes)) return true
        }
        return false
    }

    private fun put(relay: String, hash: String, bytes: ByteArray): Boolean = try {
        val conn = (java.net.URL("$relay/blob/$hash").openConnection() as java.net.HttpURLConnection).apply {
            requestMethod = "PUT"; doOutput = true
            connectTimeout = 8000; readTimeout = 60000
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

    private fun get(relay: String, hash: String): ByteArray? = try {
        val conn = (java.net.URL("$relay/blob/$hash").openConnection() as java.net.HttpURLConnection).apply {
            connectTimeout = 8000; readTimeout = 60000
        }
        if (conn.responseCode == 200) conn.inputStream.use { it.readBytes() } else null
    } catch (_: Exception) {
        null
    }

    /**
     * Download one piece into `dir/<hash>`. Written under a temporary name and renamed, so a
     * reader (the opener, or a second downloader) never sees half a piece.
     */
    @Suppress("UNUSED_PARAMETER")
    fun fetchInto(dir: File, hash: String, index: Int): Boolean {
        val dest = File(dir, hash)
        if (dest.exists()) return true
        for (r in relays()) {
            val bytes = get(r, hash) ?: continue
            if (!dir.exists()) return false // the item was opened (or cancelled) meanwhile
            val tmp = File(dir, "$hash.part-${System.nanoTime()}")
            return try {
                tmp.writeBytes(bytes)
                if (!tmp.renameTo(dest)) tmp.delete()
                dest.exists()
            } catch (_: Exception) {
                tmp.delete()
                dest.exists()
            }
        }
        return false
    }

    /** Download several pieces at once. True when every one of them is on disk. */
    suspend fun fetchAll(dir: File, hashes: List<String>, parallel: Int = 4): Boolean = coroutineScope {
        val gate = Semaphore(parallel)
        hashes.mapIndexed { i, h ->
            async(Dispatchers.IO) { gate.withPermit { fetchInto(dir, h, i) } }
        }.awaitAll().all { it }
    }
}

/**
 * One media item on its way out: encrypted and uploaded while it is still being made, sealed
 * and shipped when the user presses Send ([finish]), or forgotten ([cancel]).
 */
internal class PreSend(
    private val ctx: Context,
    private val peerDevicePub: String,
    private val myIdentitySeed: String,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val begun = runCatching { JSONObject(SealCore.mediaStreamBegin()) }.getOrDefault(JSONObject())
    private val stream = begun.optString("stream")
    val sealId: String = begun.optString("seal_id")
    /** Proves to the relays that this phone created the pending list (and may cancel it). */
    private val token = randomHex32()
    private val outDir = File(ctx.cacheDir, "presend-${stream.ifBlank { System.nanoTime().toString() }}")
    @Volatile private var source: File? = null
    @Volatile var mime: String = "application/octet-stream"
        private set
    /** true = the source file is final; false = making it failed. */
    private val sourceFinal = CompletableDeferred<Boolean>()
    private val queue = Channel<Triple<Int, String, File>>(Channel.UNLIMITED)
    private val uploaded = ConcurrentHashMap.newKeySet<String>()
    private val uploadedBytes = AtomicLong(0)
    private var announced: kotlinx.coroutines.Deferred<Unit>? = null
    private var pump: Job? = null
    private val workers = mutableListOf<Job>()
    @Volatile private var cancelled = false
    private val createdAt = SystemClock.elapsedRealtime()

    /** Why it failed, if it did ("too_big", "upload", ...). */
    @Volatile var failure: String? = null
        private set
    /** One line for the composer while the item is being prepared. */
    val status = MutableStateFlow("Preparing…")
    /** Stops whatever is producing the file (the video shrinker); set by that producer. */
    @Volatile var onCancel: (() -> Unit)? = null

    val ok: Boolean get() = stream.isNotBlank() && sealId.isNotBlank()

    /** Tell the recipient's phone a send has begun, and start the upload workers. */
    fun start(): PreSend {
        if (!ok) {
            failure = "start"
            return this
        }
        outDir.mkdirs()
        announced = scope.async { announce() }
        // Keep this send's batcher checked while the user composes, so Send only hands over
        // the leaf. Ends with the send (finish/cancel cancel the scope); 30 min at most.
        scope.launch { repeat(180) { warmBatcherFor(sealId); delay(10_000) } }
        repeat(3) {
            workers += scope.launch { for ((i, h, f) in queue) uploadOne(i, h, f) }
        }
        Log.i(TAG, "presend ${sealId.take(12)}: started")
        return this
    }

    /**
     * The pending list goes up FIRST: a relay only lets a cancel delete pieces stored after the
     * list existed. Then the signed note, so the recipient's phone starts following the list.
     */
    private fun announce() {
        val body = JSONObject().put("token", token).put("add", JSONArray()).toString()
        for (r in Server.relays) httpPost("$r/pending/$sealId", body)
        val note = runCatching { JSONObject(SealCore.prefetchNote(myIdentitySeed, sealId, peerDevicePub)) }.getOrNull()
        if (note?.optBoolean("ok") == true) {
            val item = JSONObject()
                .put("seal_id", "pre-$sealId") // unique, so the relay dedups it like any item
                .put("prefetch", note.getJSONObject("note"))
                .toString()
            val tag = note.optString("mailbox_tag")
            for (r in Server.relays) httpPost("$r/inbox/$tag", item)
        }
    }

    /** The file being made. It may still be growing; pieces are taken as soon as they exist. */
    fun attach(file: File, mimeType: String) {
        if (cancelled || source != null) return
        source = file
        mime = mimeType
        pump = scope.launch { pumpLoop(file) }
    }

    fun sourceReady() {
        sourceFinal.complete(true)
    }

    fun sourceFailed(why: String) {
        if (failure == null) failure = why
        sourceFinal.complete(false)
    }

    /** The final file, once there is one. */
    suspend fun awaitSource(): File? = if (sourceFinal.await()) source else null

    private suspend fun pumpLoop(file: File) {
        var next = 0L
        while (scope.isActive) {
            val finalNow = sourceFinal.isCompleted
            while (file.length() >= (next + 1) * PIECE_BYTES) {
                if ((next + 1) * PIECE_BYTES > MAX_STREAM_BYTES) {
                    sourceFailed("too_big")
                    return
                }
                val r = runCatching { JSONObject(SealCore.mediaStreamChunk(stream, file.path, next, outDir.path)) }.getOrNull()
                if (r == null || !r.optBoolean("ok")) break // not complete yet: next round
                if (!r.optBoolean("unchanged")) queue.send(Triple(next.toInt(), r.optString("hash"), File(r.optString("path"))))
                next++
            }
            if (finalNow) {
                // The file is complete: its last, short piece goes ahead too. A photo is usually
                // ONE such piece, so without this nothing of it left before Send.
                if (failure == null && file.length() > next * PIECE_BYTES) {
                    val r = runCatching {
                        JSONObject(SealCore.mediaStreamChunk(stream, file.path, next, outDir.path, last = true))
                    }.getOrNull()
                    if (r != null && r.optBoolean("ok") && !r.optBoolean("unchanged")) {
                        queue.send(Triple(next.toInt(), r.optString("hash"), File(r.optString("path"))))
                    }
                }
                return
            }
            delay(150)
        }
    }

    private suspend fun uploadOne(index: Int, hash: String, file: File) {
        announced?.await()
        if (cancelled) return
        for (attempt in 0 until 3) {
            if (Pieces.upload(hash, file, index)) {
                uploaded.add(hash)
                val total = uploadedBytes.addAndGet(file.length())
                file.delete()
                scope.launch { addToPending(listOf(hash)) }
                status.value = "Sending ahead · ${mbLabel(total)}"
                return
            }
            delay(1000L * (attempt + 1))
        }
        // Left on disk: finish() tries it once more.
    }

    private fun addToPending(hashes: List<String>, done: Boolean = false) {
        val body = JSONObject().put("token", token).put("add", JSONArray(hashes))
        if (done) body.put("done", true)
        for (r in Server.relays) httpPost("$r/pending/$sealId", body.toString())
    }

    /**
     * Send: wait for the file and the pieces already on their way, redo only the pieces that
     * changed (an MP4 writer patches its header at the end), seal, and ship. Returns the
     * sealed JSON, or null (see [failure]).
     */
    suspend fun finish(
        myCard: String, kind: String, caption: String, previewPath: String,
        fast: Boolean, revealAt: Long, destroyAt: Long, slot: Long,
    ): JSONObject? = withContext(Dispatchers.IO) {
        val pressed = SystemClock.elapsedRealtime()
        val src = awaitSource()
        if (src == null || cancelled) return@withContext fail()
        pump?.join()
        if (failure != null) return@withContext fail()
        queue.close()
        workers.joinAll()
        val ahead = uploadedBytes.get()
        val sealed = runCatching {
            JSONObject(
                SealCore.mediaStreamFinish(
                    stream, myIdentitySeed, myCard, peerDevicePub, src.path, mime, kind, caption,
                    previewPath, outDir.path, fast, revealAt, destroyAt, slot,
                )
            )
        }.getOrNull()
        if (sealed == null || !sealed.optBoolean("ok")) {
            failure = sealed?.optString("error")?.ifBlank { null } ?: "seal"
            return@withContext fail()
        }
        val chunks = sealed.optJSONArray("chunks") ?: JSONArray()
        val todo = (0 until chunks.length()).map { chunks.getJSONObject(it) }.filter { it.optString("hash") !in uploaded }
        status.value = "Sending…"
        val gate = Semaphore(4)
        val sent = coroutineScope {
            todo.map { c ->
                async {
                    gate.withPermit {
                        val h = c.optString("hash")
                        val f = File(outDir, h)
                        val up = f.exists() && Pieces.upload(h, f, c.optInt("index"))
                        if (up) {
                            uploaded.add(h)
                            f.delete()
                        }
                        up
                    }
                }
            }.awaitAll()
        }
        if (!sent.all { it }) {
            failure = "upload"
            return@withContext fail()
        }
        val piecesDone = SystemClock.elapsedRealtime()
        // "All pieces are in" goes to the relays alongside the message, not before it: posting
        // it to the far relay first held every Send up by a third of a second.
        val shipped = coroutineScope {
            val done = async { addToPending(todo.map { it.optString("hash") }, done = true) }
            val ok = shipSeal(sealed)
            done.await()
            ok
        }
        if (!shipped) {
            failure = "ship"
            return@withContext fail()
        }
        val end = SystemClock.elapsedRealtime()
        Log.i(
            TAG,
            "presend ${sealId.take(12)}: SENT ${sealed.optLong("bytes") / 1024} KB in ${sealed.optInt("chunk_count")} pieces; " +
                "${mbLabel(ahead)} went ahead before Send; after Send: ${todo.size} piece(s) in ${piecesDone - pressed} ms, " +
                "ship ${end - piecesDone} ms, total ${end - pressed} ms (item life ${end - createdAt} ms)",
        )
        outDir.deleteRecursively()
        scope.cancel()
        sealed
    }

    private fun fail(): JSONObject? {
        Log.w(TAG, "presend ${sealId.take(12)}: failed (${failure ?: "cancelled"})")
        cancel(keepSource = true)
        return null
    }

    /** Forget the item: the key is wiped, the relays drop its pieces, the recipient stops. */
    fun cancel(keepSource: Boolean = false) {
        if (cancelled) return
        cancelled = true
        runCatching { onCancel?.invoke() }
        sourceFinal.complete(false)
        scope.cancel()
        if (stream.isNotBlank()) runCatching { SealCore.mediaStreamAbort(stream) }
        val src = source
        CoroutineScope(Dispatchers.IO).launch {
            if (sealId.isNotBlank()) {
                val body = JSONObject().put("token", token).put("cancel", true).toString()
                for (r in Server.relays) httpPost("$r/pending/$sealId", body)
            }
            outDir.deleteRecursively()
            if (!keepSource) src?.delete()
        }
        Log.i(TAG, "presend ${sealId.take(12)}: cancelled")
    }

    /** After a successful send: move the source to `dest` (the sender's own copy). */
    fun keepSourceAs(dest: File): Boolean {
        val src = source ?: return false
        if (src.renameTo(dest)) return true
        return runCatching { src.copyTo(dest, overwrite = true); src.delete(); true }.getOrDefault(false)
    }
}

/**
 * The recipient's half of Send-before-Send: on an "on its way" note from a contact, follow
 * the sender's pending list and pull every piece down as soon as it lands on a relay. When
 * the message itself arrives, its pieces are already here.
 */
internal object Prefetch {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val handled = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var swept = false

    /** Sender identity -> bytes already here of a send still in progress (for the chat header). */
    val incoming = MutableStateFlow<Map<String, Long>>(emptyMap())

    /**
     * Look at one mailbox item. Only a note that is signed, addressed to this device, fresh,
     * and from someone in my contacts starts a download.
     */
    fun consider(
        ctx: Context,
        item: JSONObject,
        myDevicePub: String,
        contactIds: Set<String>,
        alreadyOpened: (String) -> Boolean,
    ) {
        val id = item.optString("seal_id")
        if (id.isBlank() || !handled.add(id)) return
        if (!swept) {
            swept = true
            scope.launch { sweepOld(ctx) }
        }
        val note = item.optJSONObject("prefetch") ?: return
        val v = runCatching { JSONObject(SealCore.verifyPrefetchNote(note.toString(), myDevicePub)) }.getOrNull() ?: return
        if (!v.optBoolean("ok")) return // stale, forged, or for another device
        val from = v.optString("from")
        val seal = v.optString("seal")
        if (from !in contactIds) {
            Log.i(TAG, "prefetch ${seal.take(12)}: ignored, sender is not a contact")
            return
        }
        if (alreadyOpened(seal)) return
        scope.launch { follow(ctx, seal, from) }
    }

    private suspend fun follow(ctx: Context, seal: String, from: String) {
        val dir = File(ctx.cacheDir, "chunks/$seal").apply { mkdirs() }
        val t0 = SystemClock.elapsedRealtime()
        var lastNews = t0
        var bytes = 0L
        Log.i(TAG, "prefetch ${seal.take(12)}: following a send from ${from.take(12)}")
        try {
            while (SystemClock.elapsedRealtime() - lastNews < 10 * 60_000L && SystemClock.elapsedRealtime() - t0 < 60 * 60_000L) {
                if (!dir.exists()) break // the message has arrived and opened
                val list = pendingList(seal)
                if (list == null) {
                    delay(1000)
                    continue
                }
                if (list.optBoolean("cancelled")) {
                    dir.deleteRecursively()
                    Log.i(TAG, "prefetch ${seal.take(12)}: sender cancelled")
                    break
                }
                val arr = list.optJSONArray("hashes") ?: JSONArray()
                val hashes = (0 until arr.length()).map { arr.getString(it) }
                val todo = hashes.filter { !File(dir, it).exists() }
                if (todo.isNotEmpty()) {
                    lastNews = SystemClock.elapsedRealtime()
                    Pieces.fetchAll(dir, todo)
                    bytes = dir.listFiles()?.filter { !it.name.contains(".part-") }?.sumOf { it.length() } ?: bytes
                    incoming.update { it + (from to bytes) }
                } else if (list.optBoolean("done")) {
                    break
                }
                delay(400)
            }
        } finally {
            incoming.update { it - from }
            Log.i(TAG, "prefetch ${seal.take(12)}: ${mbLabel(bytes)} here before the message, ${SystemClock.elapsedRealtime() - t0} ms")
        }
    }

    private fun pendingList(seal: String): JSONObject? {
        for (r in Pieces.relays()) {
            val body = httpGet("$r/pending/$seal") ?: continue
            return runCatching { JSONObject(body) }.getOrNull()
        }
        return null
    }

    /** Pieces of sends that never arrived (cancelled offline, or the sender's phone died). */
    private fun sweepOld(ctx: Context) {
        val cutoff = System.currentTimeMillis() - 24 * 3600_000L
        File(ctx.cacheDir, "chunks").listFiles()?.forEach { d ->
            if (d.isDirectory && d.lastModified() < cutoff) d.deleteRecursively()
        }
        ctx.cacheDir.listFiles()?.forEach { d ->
            if (d.isDirectory && d.name.startsWith("presend-") && d.lastModified() < cutoff) d.deleteRecursively()
        }
    }
}

/**
 * Shrink a picked video to 720p H.264 (about 2 Mbit/s) with Media3 Transformer, writing into a
 * file the [PreSend] reads WHILE it is being written, so pieces upload during the shrink.
 */
internal object VideoShrinker {
    private const val TARGET_SHORT_SIDE = 720
    private const val TARGET_BITRATE = 2_000_000
    /** Already this small and this lean: sent as it is. */
    private const val KEEP_BITRATE = 3_500_000

    private data class Probe(val width: Int, val height: Int, val bitrate: Int)

    private fun probe(ctx: Context, uri: Uri): Probe? = runCatching {
        android.media.MediaMetadataRetriever().use { r ->
            r.setDataSource(ctx, uri)
            var w = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            var h = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rot = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (rot == 90 || rot == 270) { val t = w; w = h; h = t }
            val br = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toIntOrNull() ?: 0
            Probe(w, h, br)
        }
    }.getOrNull()

    /**
     * Feed `pre` with the video at `uri`: shrunk while uploading when it is big, otherwise the
     * original. `original` = the user asked for full size.
     */
    fun feed(ctx: Context, uri: Uri, pre: PreSend, original: Boolean) {
        val mime = ctx.contentResolver.getType(uri) ?: "video/mp4"
        val p = probe(ctx, uri)
        val small = p != null && p.width > 0 && minOf(p.width, p.height) <= TARGET_SHORT_SIDE &&
            p.bitrate in 1..KEEP_BITRATE
        if (original || p == null || p.width <= 0 || small) {
            sendAsIs(ctx, uri, pre, mime)
            return
        }
        val out = File(ctx.cacheDir, "shrink-${System.nanoTime()}.mp4")
        // Presentation sizes by HEIGHT: 720 for landscape, and for portrait whatever height
        // makes the WIDTH 720. Never upscales (checked above: the short side is over 720).
        val targetHeight = if (p.width >= p.height) TARGET_SHORT_SIDE
        else ((p.height.toLong() * TARGET_SHORT_SIDE / p.width).toInt() + 1) and 1.inv()
        val main = Handler(Looper.getMainLooper())
        val started = SystemClock.elapsedRealtime()
        main.post {
            var transformer: androidx.media3.transformer.Transformer? = null
            val progress = androidx.media3.transformer.ProgressHolder()
            val tick = object : Runnable {
                override fun run() {
                    val t = transformer ?: return
                    if (t.getProgress(progress) == androidx.media3.transformer.Transformer.PROGRESS_STATE_AVAILABLE) {
                        pre.status.value = "Shrinking video · ${progress.progress}%"
                    }
                    main.postDelayed(this, 400)
                }
            }
            try {
                val encoders = androidx.media3.transformer.DefaultEncoderFactory.Builder(ctx)
                    .setRequestedVideoEncoderSettings(
                        androidx.media3.transformer.VideoEncoderSettings.Builder().setBitrate(TARGET_BITRATE).build()
                    )
                    .build()
                val t = androidx.media3.transformer.Transformer.Builder(ctx)
                    .setVideoMimeType(androidx.media3.common.MimeTypes.VIDEO_H264)
                    .setEncoderFactory(encoders)
                    .addListener(object : androidx.media3.transformer.Transformer.Listener {
                        override fun onCompleted(
                            composition: androidx.media3.transformer.Composition,
                            exportResult: androidx.media3.transformer.ExportResult,
                        ) {
                            main.removeCallbacks(tick)
                            Log.i(
                                TAG,
                                "shrunk ${p.width}x${p.height} -> ${mbLabel(out.length())} in ${SystemClock.elapsedRealtime() - started} ms",
                            )
                            pre.status.value = "Ready"
                            pre.sourceReady()
                        }

                        override fun onError(
                            composition: androidx.media3.transformer.Composition,
                            exportResult: androidx.media3.transformer.ExportResult,
                            exportException: androidx.media3.transformer.ExportException,
                        ) {
                            main.removeCallbacks(tick)
                            Log.w(TAG, "shrink failed: ${exportException.message}")
                            pre.sourceFailed("shrink")
                        }
                    })
                    .build()
                transformer = t
                pre.onCancel = { main.post { runCatching { t.cancel() }; out.delete() } }
                val item = androidx.media3.transformer.EditedMediaItem.Builder(androidx.media3.common.MediaItem.fromUri(uri))
                    .setEffects(
                        androidx.media3.transformer.Effects(
                            emptyList(),
                            listOf(androidx.media3.effect.Presentation.createForHeight(targetHeight)),
                        )
                    )
                    .build()
                pre.status.value = "Shrinking video…"
                t.start(item, out.path)
                pre.attach(out, "video/mp4") // pieces upload while the shrink is still writing
                main.postDelayed(tick, 400)
            } catch (e: Exception) {
                Log.w(TAG, "shrink could not start: ${e.message}")
                pre.sourceFailed("shrink")
            }
        }
    }

    /** Copy the original into our cache and send it untouched. */
    fun sendAsIs(ctx: Context, uri: Uri, pre: PreSend, mime: String) {
        CoroutineScope(Dispatchers.IO).launch {
            val f = File(ctx.cacheDir, "orig-${System.nanoTime()}")
            val ok = runCatching {
                ctx.contentResolver.openInputStream(uri)?.use { input -> f.outputStream().use { input.copyTo(it) } } != null
            }.getOrDefault(false)
            when {
                !ok || f.length() == 0L -> { f.delete(); pre.sourceFailed("unreadable") }
                f.length() > MAX_STREAM_BYTES -> { f.delete(); pre.sourceFailed("too_big") }
                else -> {
                    pre.attach(f, mime)
                    pre.status.value = "Ready"
                    pre.sourceReady()
                }
            }
        }
    }
}

package com.denvion.splitseal

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import android.webkit.MimeTypeMap
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

// ─────────────── photos, videos and files in a meeting's chat ───────────────
//
// The meeting's chat runs over the node's data channel, which takes short messages only. A file
// goes the way the apps' other media go: sealed in pieces of up to 3 MB (seal-ffi live.rs, the same
// signed piece a live uses for what it shows: sealed under a key made from the meeting key, signed
// by the sender's identity), each piece on the relays' blob store (named by its content hash, kept
// there 30 days), and the chat message, under the meeting key as always, names the pieces. Each
// phone fetches them, checks every piece was signed by the sender the node vouched for ("from")
// and is the piece named, in order, and opens them. The relays and the node see only ciphertext.
// Nothing changes on the node or the relays.

/** The most one file may be: everyone in the meeting downloads it. */
internal const val MEET_FILE_MAX_BYTES = 50L * 1024 * 1024
/** One sealed piece (seal-ffi takes up to 4 MB; the relays 8 MB). */
private const val MEET_FILE_PIECE = 3 * 1024 * 1024
private const val MEET_FILE_MAX_PIECES = 20
/** A photo goes out at most this size unless "full size" is on. */
private const val MEET_PHOTO_SIDE = 2048
/** The thumbnail inside the chat message: small, the message must stay under the node's limit. */
private const val MEET_THUMB_BYTES = 4_000

private val HEX64 = Regex("[0-9a-f]{64}")

/** A file in the meeting chat: what it is, its sealed pieces, and a small picture of it. */
internal data class MeetFile(
    val name: String,
    val mime: String,
    val size: Long,
    val pieces: List<String>,
    /** A tiny JPEG (base64) of a photo or a video's first frame; "" for other files. */
    val thumb: String = "",
    val w: Int = 0,
    val h: Int = 0,
) {
    val isImage: Boolean get() = mime.startsWith("image/")
    val isVideo: Boolean get() = mime.startsWith("video/")

    /** What it is, in a word (the chat line when there's no caption). */
    fun label(): String = when {
        isImage -> "📷 Photo"
        isVideo -> "🎥 Video"
        else -> "📄 $name"
    }

    fun toJson(): JSONObject = JSONObject().put("n", name).put("m", mime).put("s", size)
        .put("p", JSONArray(pieces)).put("t", thumb).put("w", w).put("h", h)

    companion object {
        fun fromJson(o: JSONObject): MeetFile? {
            val arr = o.optJSONArray("p") ?: return null
            if (arr.length() == 0 || arr.length() > MEET_FILE_MAX_PIECES) return null
            val pieces = (0 until arr.length()).map { arr.optString(it) }
            if (pieces.any { !HEX64.matches(it) }) return null
            val size = o.optLong("s")
            if (size <= 0 || size > MEET_FILE_MAX_BYTES) return null
            val mime = o.optString("m").take(100).ifBlank { "application/octet-stream" }
            return MeetFile(
                cleanName(o.optString("n")), mime, size, pieces,
                o.optString("t").take(MEET_THUMB_BYTES * 2), o.optInt("w").coerceIn(0, 20000), o.optInt("h").coerceIn(0, 20000),
            )
        }
    }
}

/** The key a meeting's files are sealed under: made from the meeting key, never the key itself. */
internal fun meetFileKey(meetingKeyHex: String): String {
    val d = MessageDigest.getInstance("SHA-256")
    d.update("DSCP-2/meet-file".toByteArray(Charsets.UTF_8))
    d.update(meetingKeyHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray())
    return d.digest().joinToString("") { "%02x".format(it) }
}

/** A picked photo, video or file, copied in and ready to seal. */
internal class MeetOutgoing(val file: File, val mime: String, val name: String, val thumb: String, val w: Int, val h: Int) {
    fun meta(pieces: List<String>) = MeetFile(name, mime, file.length(), pieces, thumb, w, h)
}

/** Where a meeting's files are kept: shareable with the phone's own apps (res/xml file paths "media/"). */
internal fun meetFileDir(ctx: Context, room: String): File =
    File(ctx.filesDir, "media/meet/${room.take(16)}").apply { mkdirs() }

/**
 * Copy a picked thing in. A photo goes out at most [MEET_PHOTO_SIDE] (upright) unless [fullSize].
 * [nameHint] / [mimeHint] for a file the system doesn't describe (the camera's capture). Blocking.
 */
internal fun prepareMeetFile(
    ctx: Context, uri: Uri, room: String, fullSize: Boolean, nameHint: String = "", mimeHint: String = "",
): Result<MeetOutgoing> = runCatching {
    val cr = ctx.contentResolver
    var name = nameHint
    var size = -1L
    runCatching {
        cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                if (name.isBlank()) c.getString(0)?.let { name = it }
                if (!c.isNull(1)) size = c.getLong(1)
            }
        }
    }
    if (size > MEET_FILE_MAX_BYTES) error("It's ${sizeText(size)}: a meeting takes ${sizeText(MEET_FILE_MAX_BYTES)} at most")
    if (name.isBlank()) name = "file"
    val ext = name.substringAfterLast('.', "").lowercase()
    val mime = mimeHint.ifBlank { cr.getType(uri) ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream" }
    val dir = meetFileDir(ctx, room)
    val out = File(dir, "out-${System.nanoTime()}-${cleanName(name)}")
    (cr.openInputStream(uri) ?: error("Couldn't open it")).use { input ->
        out.outputStream().use { o ->
            val buf = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val r = input.read(buf)
                if (r < 0) break
                total += r
                if (total > MEET_FILE_MAX_BYTES) {
                    o.close(); out.delete()
                    error("A meeting takes ${sizeText(MEET_FILE_MAX_BYTES)} at most")
                }
                o.write(buf, 0, r)
            }
        }
    }
    if (out.length() == 0L) {
        out.delete()
        error("It's empty")
    }
    when {
        mime.startsWith("image/") -> {
            // decoded at the size it goes out at (the thumbnail and the shape come from it too)
            val shown = decodeForScreen(out, MEET_PHOTO_SIDE) ?: return@runCatching MeetOutgoing(out, mime, cleanName(name), "", 0, 0)
            var file = out
            var outMime = mime
            var outName = cleanName(name)
            if (!fullSize) {
                val small = File(dir, out.name.substringBeforeLast('.') + "-s.jpg")
                small.outputStream().use { shown.compress(Bitmap.CompressFormat.JPEG, 85, it) }
                out.delete()
                file = small
                outMime = "image/jpeg"
                outName = cleanName(name.substringBeforeLast('.') + ".jpg")
            }
            MeetOutgoing(file, outMime, outName, thumbOf(shown), shown.width, shown.height)
        }
        mime.startsWith("video/") -> {
            val frame = runCatching {
                MediaMetadataRetriever().run {
                    setDataSource(out.path)
                    val b = getFrameAtTime(0)
                    release()
                    b
                }
            }.getOrNull()
            MeetOutgoing(out, mime, cleanName(name), frame?.let { thumbOf(it) }.orEmpty(), frame?.width ?: 0, frame?.height ?: 0)
        }
        else -> MeetOutgoing(out, mime, cleanName(name), "", 0, 0)
    }
}

/** A tiny JPEG of [b] for the chat message, under [MEET_THUMB_BYTES]. */
private fun thumbOf(b: Bitmap): String {
    for (side in intArrayOf(160, 120, 90)) {
        val scale = side.toFloat() / maxOf(b.width, b.height)
        val t = if (scale < 1f) Bitmap.createScaledBitmap(b, maxOf(1, (b.width * scale).toInt()), maxOf(1, (b.height * scale).toInt()), true) else b
        for (q in intArrayOf(60, 45, 30)) {
            val bytes = ByteArrayOutputStream().use { t.compress(Bitmap.CompressFormat.JPEG, q, it); it.toByteArray() }
            if (bytes.size <= MEET_THUMB_BYTES) return Base64.encodeToString(bytes, Base64.NO_WRAP)
        }
    }
    return ""
}

/**
 * Seal [file] in pieces (signed by me, under [fileKey]) and put each on the relays. The piece names
 * in order, or null if any didn't go. Blocking.
 */
internal fun sealAndUploadMeetFile(
    file: File, room: String, identitySeed: String, fileKey: String, onProgress: (Float) -> Unit,
): List<String>? {
    val total = file.length()
    val count = ((total + MEET_FILE_PIECE - 1) / MEET_FILE_PIECE).toInt()
    if (count == 0 || count > MEET_FILE_MAX_PIECES) return null
    val work = File(file.parentFile, "seal-${System.nanoTime()}").apply { mkdirs() }
    try {
        val names = ArrayList<String>()
        var prev = ""
        file.inputStream().use { input ->
            val buf = ByteArray(MEET_FILE_PIECE)
            for (i in 0 until count) {
                val got = input.fill(buf)
                if (got <= 0) return null
                val plain = File(work, "p$i").apply { writeBytes(if (got == buf.size) buf else buf.copyOf(got)) }
                val sealed = File(work, "s$i")
                val r = JSONObject(SealCore.liveSealSegment(identitySeed, room, 0, i.toLong(), prev, fileKey, plain.path, sealed.path))
                plain.delete()
                if (!r.optBoolean("ok")) return null
                val name = r.optString("name")
                if (!Pieces.upload(name, sealed, i)) return null
                sealed.delete()
                names += name
                prev = name
                onProgress((i + 1).toFloat() / count)
            }
        }
        return names
    } finally {
        work.deleteRecursively()
    }
}

/**
 * Fetch [f]'s pieces, check each was signed by [from] and is the piece named (in order), open them
 * into [out]. True when the whole file is there. Blocking.
 */
internal fun fetchMeetFile(
    f: MeetFile, room: String, from: String, fileKey: String, out: File, onProgress: (Float) -> Unit,
): Boolean {
    val work = File(out.parentFile, "open-${System.nanoTime()}").apply { mkdirs() }
    val part = File(out.path + ".part")
    try {
        val keys = JSONObject().put("0", fileKey).toString()
        var prev = "0".repeat(64)
        part.outputStream().use { o ->
            for ((i, name) in f.pieces.withIndex()) {
                if (!Pieces.fetchInto(work, name, i)) return false
                val sealed = File(work, name)
                val plain = File(work, "p$i")
                val r = JSONObject(SealCore.liveOpenSegment(room, from, keys, sealed.path, plain.path))
                sealed.delete()
                if (!r.optBoolean("ok") || r.optLong("n") != i.toLong() || r.optString("prev") != prev || r.optString("name") != name) {
                    plain.delete()
                    return false
                }
                plain.inputStream().use { it.copyTo(o) }
                plain.delete()
                prev = name
                onProgress((i + 1).toFloat() / f.pieces.size)
            }
        }
        if (part.length() != f.size) return false
        return part.renameTo(out)
    } finally {
        part.delete()
        work.deleteRecursively()
    }
}

/** Save a meeting file to the phone (LiveShow.kt saveShown): null, or why it couldn't. Blocking. */
internal fun saveMeetFile(ctx: Context, path: String, f: MeetFile): String? =
    saveShown(ctx, File(path), ShowMeta("", showKindOf(f.mime), f.mime, f.name, f.size, true, emptyList()))

/** Where [saveMeetFile] puts it, in words. */
internal fun savedWhere(f: MeetFile): String = when {
    f.isImage -> "Pictures › Soonloop"
    f.isVideo -> "Movies › Soonloop"
    else -> "Downloads › Soonloop"
}

/** Hand a meeting file to another app (the phone's share sheet: messages, mail, Drive…). */
internal fun shareMeetFile(ctx: Context, path: String, mime: String) {
    runCatching {
        val uri = androidx.core.content.FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", File(path))
        val send = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        ctx.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }
}

/** Hand some text to another app. */
internal fun shareText(ctx: Context, text: String) {
    runCatching {
        ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null))
    }
}

package com.denvion.splitseal

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.widget.VideoView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Draw
import androidx.compose.material.icons.filled.EditNote
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream

// ─────────────── the live's folder: show a photo, a video or a file ───────────────
//
// While live, the streamer opens the folder on the right of the screen and picks something to
// show. Viewers see it big, with the live picture small in the corner; the streamer closes it to
// go back to just the picture. Each thing is shown either to look at only, or so viewers can
// save it (a file other than a photo or video is always shared that way: there is nothing to
// look at but its name).
//
// How it travels: the file is sealed under the live's key in pieces of up to 3 MB, each signed by
// the streamer exactly as a video segment is (seal-ffi live.rs, numbered from SHOW_N0 so a piece
// can't pass for a segment), stored on the relays and put on a piece list of its own, wiped with
// the others when the live ends. The "show" frame in every segment (LiveMedia.kt track 5) names
// the pieces; viewers fetch them, check each signature and that it is the piece named, and open
// them with the key they hold. In a live for friends someone kicked out can't open what is shown
// after: a thing shown again under a new key is sealed again. The live's fingerprint covers the
// show frames, so what was shown, and when, is part of the proof.

/** The most one thing in the folder may be: every viewer downloads it. */
internal const val SHOW_MAX_BYTES = 50L * 1024 * 1024
/** One sealed piece (seal-ffi takes up to 4 MB a segment). */
internal const val SHOW_PIECE_BYTES = 3 * 1024 * 1024
/** A photo shown only is sent this size at most: the screen needs no more. */
private const val SHOW_IMAGE_SIDE = 2048
/** The relay piece list shown things go on: a part number no live reaches (600 parts = 5 hours). */
internal const val SHOW_PART = 1_000_000
/** Shown pieces' numbers: far above any segment's. */
internal const val SHOW_N0 = 1L shl 40

private val HEX64 = Regex("[0-9a-f]{64}")

internal enum class ShowKind(val wire: String) {
    IMAGE("image"),
    VIDEO("video"),
    FILE("file");

    companion object {
        fun of(s: String) = values().firstOrNull { it.wire == s } ?: FILE
    }
}

/** What a show frame says: the thing on screen, and its sealed pieces. */
internal data class ShowMeta(
    val id: String,
    val kind: ShowKind,
    val mime: String,
    val name: String,
    val size: Long,
    val save: Boolean,
    val pieces: List<String>,
) {
    fun frame(): ByteArray = JSONObject().put(
        "show",
        JSONObject().put("id", id).put("kind", kind.wire).put("mime", mime).put("file", name).put("size", size)
            .put("save", save).put("pieces", JSONArray(pieces)),
    ).toString().toByteArray(Charsets.UTF_8)

    companion object {
        /** A show frame from the stream (signed with its segment), or null if it isn't a sound one. */
        fun parse(data: ByteArray): ShowMeta? = runCatching {
            val o = JSONObject(String(data, Charsets.UTF_8)).optJSONObject("show") ?: return null
            val p = o.optJSONArray("pieces") ?: return null
            val pieces = (0 until p.length()).map { p.getString(it) }
            if (pieces.isEmpty() || pieces.size > SHOW_MAX_BYTES / SHOW_PIECE_BYTES + 1 || pieces.any { !HEX64.matches(it) }) return null
            ShowMeta(
                o.optString("id").take(32), ShowKind.of(o.optString("kind")), o.optString("mime").take(100),
                cleanName(o.optString("file")), o.optLong("size"), o.optBoolean("save"), pieces,
            )
        }.getOrNull()
    }
}

/** One thing in my live's folder: the file on this phone, and where it went sealed. */
internal class ShowItem(
    val id: String,
    val kind: ShowKind,
    val mime: String,
    val name: String,
    val size: Long,
    val save: Boolean,
    val local: File,
) {
    /** Its sealed pieces on the relays, and the key epoch they're sealed under (-1: not sent yet). */
    @Volatile var pieces: List<String> = emptyList()
    @Volatile var epoch = -1

    fun meta() = ShowMeta(id, kind, mime, name, size, save, pieces)
}

/** A file name from someone else: no folders, nothing odd, not too long. */
internal fun cleanName(s: String): String =
    s.substringAfterLast('/').substringAfterLast('\\').filter { it >= ' ' && it !in "<>:\"|?*" }.trim().take(80).ifBlank { "file" }

internal fun sizeText(n: Long): String = when {
    n >= 1024 * 1024 -> "%.1f MB".format(n / 1048576.0)
    n >= 1024 -> "${n / 1024} KB"
    else -> "$n bytes"
}

internal fun showKindOf(mime: String) = when {
    mime.startsWith("image/") -> ShowKind.IMAGE
    mime.startsWith("video/") -> ShowKind.VIDEO
    else -> ShowKind.FILE
}

/** The name a picked file goes by. */
internal fun pickedName(ctx: Context, uri: Uri): String = runCatching {
    ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) c.getString(0) else null
    }
}.getOrNull() ?: "file"

/** Read as much as fits in `buf` (less only at the end). */
internal fun InputStream.fill(buf: ByteArray): Int {
    var off = 0
    while (off < buf.size) {
        val r = read(buf, off, buf.size - off)
        if (r < 0) break
        off += r
    }
    return off
}

private fun randomId(): String {
    val b = ByteArray(8)
    java.security.SecureRandom().nextBytes(b)
    return b.joinToString("") { "%02x".format(it) }
}

/**
 * A picked photo, video or file, copied in for this live. A photo shown only goes out smaller
 * (and turned upright); one viewers may save goes out as it is. Blocking: IO thread.
 */
internal fun prepareShowItem(ctx: Context, uri: Uri, save: Boolean): Result<ShowItem> = runCatching {
    val cr = ctx.contentResolver
    var name = "file"
    var size = -1L
    cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
        if (c.moveToFirst()) {
            c.getString(0)?.let { name = it }
            if (!c.isNull(1)) size = c.getLong(1)
        }
    }
    if (size > SHOW_MAX_BYTES) error("It's ${sizeText(size)}: a live can show ${sizeText(SHOW_MAX_BYTES)} at most")
    val mime = cr.getType(uri) ?: "application/octet-stream"
    val kind = showKindOf(mime)
    val id = randomId()
    val dir = File(ctx.cacheDir, "live-folder").apply { mkdirs() }
    val raw = File(dir, id)
    (cr.openInputStream(uri) ?: error("Couldn't open it")).use { input ->
        raw.outputStream().use { out ->
            val buf = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val r = input.read(buf)
                if (r < 0) break
                total += r
                if (total > SHOW_MAX_BYTES) error("A live can show ${sizeText(SHOW_MAX_BYTES)} at most")
                out.write(buf, 0, r)
            }
        }
    }
    if (raw.length() == 0L) {
        raw.delete()
        error("It's empty")
    }
    if (kind == ShowKind.IMAGE && !save) {
        val bmp = decodeForScreen(raw, SHOW_IMAGE_SIDE) ?: run {
            raw.delete()
            error("Not a picture this phone can open")
        }
        val small = File(dir, "$id.jpg")
        small.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) }
        raw.delete()
        small.renameTo(raw)
        return@runCatching ShowItem(id, kind, "image/jpeg", cleanName(name.substringBeforeLast('.') + ".jpg"), raw.length(), false, raw)
    }
    // A file that isn't a photo or video has only its name to show: it's there to be saved.
    ShowItem(id, kind, mime, cleanName(name), raw.length(), save || kind == ShowKind.FILE, raw)
}

/** A photo at no more than `maxSide`, upright (as the camera held it). Null if it can't be opened. */
internal fun decodeForScreen(file: File, maxSide: Int): Bitmap? = runCatching {
    if (Build.VERSION.SDK_INT >= 28) {
        // ImageDecoder turns photos upright by itself (EXIF), and reads HEIC.
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { d, info, _ ->
            val w = info.size.width
            val h = info.size.height
            val scale = minOf(1f, maxSide.toFloat() / maxOf(w, h))
            if (scale < 1f) d.setTargetSize((w * scale).toInt().coerceAtLeast(1), (h * scale).toInt().coerceAtLeast(1))
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    } else {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
        val bmp = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        val deg = when (
            runCatching {
                android.media.ExifInterface(file.path).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)
            }.getOrDefault(1)
        ) {
            android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        if (deg == 0f) bmp else Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(deg) }, true)
    }
}.getOrNull()

/** A video's first picture, small, for the folder. */
private fun videoThumb(file: File): Bitmap? = runCatching {
    val r = MediaMetadataRetriever()
    try {
        r.setDataSource(file.path)
        r.getFrameAtTime(0)?.let { Bitmap.createScaledBitmap(it, 128, maxOf(1, 128 * it.height / maxOf(1, it.width)), true) }
    } finally {
        r.release()
    }
}.getOrNull()

/**
 * Save what was shown on this phone: Pictures, Movies or Download, in a Denvion folder. Null, or
 * why it couldn't. Before Android 10 this needs the storage permission (asked for by the screen).
 */
internal fun saveShown(ctx: Context, file: File, m: ShowMeta): String? = runCatching {
    val dirName = when (m.kind) {
        ShowKind.IMAGE -> Environment.DIRECTORY_PICTURES
        ShowKind.VIDEO -> Environment.DIRECTORY_MOVIES
        ShowKind.FILE -> Environment.DIRECTORY_DOWNLOADS
    }
    val mime = m.mime.ifBlank { "application/octet-stream" }
    if (Build.VERSION.SDK_INT >= 29) {
        val collection = when (m.kind) {
            ShowKind.IMAGE -> MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            ShowKind.VIDEO -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            ShowKind.FILE -> MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, m.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$dirName/Soonloop")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = ctx.contentResolver.insert(collection, values) ?: return "Couldn't save it"
        (ctx.contentResolver.openOutputStream(uri) ?: return "Couldn't save it").use { out -> file.inputStream().use { it.copyTo(out) } }
        ctx.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
    } else {
        @Suppress("DEPRECATION")
        val dir = File(Environment.getExternalStoragePublicDirectory(dirName), "Soonloop").apply { mkdirs() }
        var out = File(dir, m.name)
        var i = 1
        while (out.exists()) out = File(dir, "${m.name.substringBeforeLast('.')} (${i++}).${m.name.substringAfterLast('.', "bin")}")
        file.copyTo(out)
        MediaScannerConnection.scanFile(ctx, arrayOf(out.path), arrayOf(mime), null)
    }
    null
}.getOrElse { "Couldn't save it: ${it.message}" }

// ───────────────────────────── on screen ─────────────────────────────

/**
 * What's shown, filling the space behind the controls: a photo, a video (looping, sound off until
 * tapped on) or a file's name. `file` null: still on its way.
 */
@Composable
internal fun ShownContent(kind: ShowKind, name: String, size: Long, file: File?, progress: Float, failed: Boolean, modifier: Modifier = Modifier) {
    Box(modifier.background(Color(0xFF0B1118))) {
        when {
            failed -> Text(
                "Couldn't get $name", color = Color.White, fontSize = 15.sp, textAlign = TextAlign.Center,
                modifier = Modifier.align(Alignment.Center).padding(24.dp),
            )
            file == null -> Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator(color = Color.White, modifier = Modifier.size(36.dp))
                Spacer(Modifier.height(12.dp))
                Text(
                    "Loading $name" + if (progress > 0f) " · ${(progress * 100).toInt()}%" else "…",
                    color = Color(0xCCFFFFFF), fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 24.dp),
                )
            }
            kind == ShowKind.IMAGE -> {
                val bmp by produceState<Bitmap?>(null, file) { value = withContext(Dispatchers.IO) { decodeForScreen(file, SHOW_IMAGE_SIDE) } }
                bmp?.let { Image(it.asImageBitmap(), name, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize()) }
            }
            kind == ShowKind.VIDEO -> key(file.path) { ShownVideo(file, Modifier.fillMaxSize()) }
            else -> Column(
                Modifier.align(Alignment.Center).padding(32.dp).clip(RoundedCornerShape(16.dp)).background(Color(0x33FFFFFF))
                    .padding(horizontal = 28.dp, vertical = 22.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(Icons.Filled.Description, null, tint = Color.White, modifier = Modifier.size(48.dp))
                Spacer(Modifier.height(10.dp))
                Text(name, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center, maxLines = 3)
                Text(sizeText(size), color = Color(0xCCFFFFFF), fontSize = 13.sp)
            }
        }
    }
}

@Composable
private fun ShownVideo(file: File, modifier: Modifier) {
    var muted by remember { mutableStateOf(true) }
    var player by remember { mutableStateOf<MediaPlayer?>(null) }
    Box(modifier) {
        AndroidView(
            factory = { c ->
                VideoView(c).apply {
                    setOnPreparedListener { mp ->
                        mp.isLooping = true
                        mp.setVolume(0f, 0f)
                        player = mp
                        start()
                    }
                    setVideoPath(file.path)
                }
            },
            modifier = Modifier.align(Alignment.Center),
        )
        Icon(
            if (muted) Icons.AutoMirrored.Filled.VolumeOff else Icons.AutoMirrored.Filled.VolumeUp,
            if (muted) "Sound on" else "Sound off", tint = Color.White,
            modifier = Modifier.align(Alignment.CenterStart).padding(start = 12.dp).size(40.dp).clip(CircleShape)
                .background(Color(0x66000000)).clickable {
                    muted = !muted
                    val v = if (muted) 0f else 1f
                    runCatching { player?.setVolume(v, v) }
                }.padding(8.dp),
        )
    }
}

/** The folder button, on the right of my live. */
@Composable
internal fun LiveFolderButton(count: Int, modifier: Modifier, onOpen: () -> Unit) {
    Box(modifier) {
        Icon(
            Icons.Filled.Folder, "Show something to viewers", tint = Color.White,
            modifier = Modifier.size(48.dp).clip(CircleShape).background(Color(0x99000000)).clickable(onClick = onOpen).padding(11.dp),
        )
        if (count > 0) Text(
            "$count", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.align(Alignment.TopEnd).clip(CircleShape).background(Color(0xFF2F8CF0)).padding(horizontal = 6.dp, vertical = 1.dp),
        )
    }
}

/**
 * The folder, open on the right: add a photo, video or file; tap one to show it; delete. Or show a
 * whiteboard to draw on, or a note (LiveBoard.kt).
 */
@Composable
internal fun LiveFolderPanel(
    items: List<ShowItem>,
    showing: ShowItem?,
    sending: Map<String, Float>,
    busy: Boolean,
    modifier: Modifier,
    onAddMedia: () -> Unit,
    onAddFile: () -> Unit,
    /** A whiteboard or a note is on show now. */
    extraOn: Boolean = false,
    onBoard: () -> Unit = {},
    onNote: () -> Unit = {},
    onShow: (ShowItem) -> Unit,
    onStop: () -> Unit,
    onDelete: (ShowItem) -> Unit,
    onClose: () -> Unit,
) {
    Column(
        modifier.width(290.dp).heightIn(max = 470.dp).clip(RoundedCornerShape(18.dp)).background(Color(0xF0111827)).padding(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Show to viewers", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            Icon(Icons.Filled.Close, "Close the folder", tint = Color.White, modifier = Modifier.size(32.dp).clip(CircleShape).clickable(onClick = onClose).padding(5.dp))
        }
        Text("They see it big, with you small in the corner.", color = Color(0xAAFFFFFF), fontSize = 12.sp)
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FolderAction("Gallery", Icons.Filled.Image, Modifier.weight(1f), onAddMedia)
            FolderAction("File", Icons.Filled.Description, Modifier.weight(1f), onAddFile)
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FolderAction("Whiteboard", Icons.Filled.Draw, Modifier.weight(1f), onBoard)
            FolderAction("Note", Icons.Filled.EditNote, Modifier.weight(1f), onNote)
        }
        if (busy) Row(Modifier.padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(color = Color.White, strokeWidth = 2.dp, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(8.dp))
            Text("Getting it ready…", color = Color(0xCCFFFFFF), fontSize = 13.sp)
        }
        if (showing != null || extraOn) Text(
            "Stop showing", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 10.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(LiveRed)
                .clickable(onClick = onStop).padding(vertical = 9.dp),
        )
        Spacer(Modifier.height(8.dp))
        if (items.isEmpty()) Text(
            "Nothing in the folder yet.", color = Color(0x99FFFFFF), fontSize = 13.sp,
            modifier = Modifier.padding(vertical = 14.dp).fillMaxWidth(), textAlign = TextAlign.Center,
        )
        LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(items.asReversed(), key = { it.id }) { item ->
                val on = showing === item
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(if (on) Color(0x552F8CF0) else Color(0x22FFFFFF))
                        .clickable { onShow(item) }.padding(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FolderThumb(item)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(item.name, color = Color.White, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val sent = sending[item.id]
                        Text(
                            when {
                                sent != null -> "Sending · ${(sent * 100).toInt()}%"
                                on -> "Showing now"
                                else -> sizeText(item.size) + if (item.save) " · they can save it" else " · show only"
                            },
                            color = if (on || sent != null) Color(0xFF7CC4FF) else Color(0x99FFFFFF), fontSize = 12.sp, maxLines = 1,
                        )
                    }
                    Icon(
                        Icons.Filled.Delete, "Delete ${item.name}", tint = Color(0xCCFFFFFF),
                        modifier = Modifier.size(34.dp).clip(CircleShape).clickable { onDelete(item) }.padding(7.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun FolderAction(title: String, icon: androidx.compose.ui.graphics.vector.ImageVector, modifier: Modifier, onTap: () -> Unit) {
    Row(
        modifier.clip(RoundedCornerShape(12.dp)).background(Color.White).clickable(onClick = onTap).padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Icon(icon, null, tint = LiveInk, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(6.dp))
        Text(title, color = LiveInk, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Composable
private fun FolderThumb(item: ShowItem) {
    val thumb by produceState<Bitmap?>(null, item.id) {
        value = withContext(Dispatchers.IO) {
            when (item.kind) {
                ShowKind.IMAGE -> decodeForScreen(item.local, 128)
                ShowKind.VIDEO -> videoThumb(item.local)
                ShowKind.FILE -> null
            }
        }
    }
    Box(Modifier.size(44.dp).clip(RoundedCornerShape(8.dp)).background(Color(0x33FFFFFF)), contentAlignment = Alignment.Center) {
        val t = thumb
        if (t != null) Image(t.asImageBitmap(), null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        else Icon(
            when (item.kind) {
                ShowKind.IMAGE -> Icons.Filled.Image
                ShowKind.VIDEO -> Icons.Filled.Movie
                ShowKind.FILE -> Icons.Filled.Description
            },
            null, tint = Color.White, modifier = Modifier.size(22.dp),
        )
    }
}

/** One choice in the show-it sheet. */
@Composable
private fun ShowChoice(title: String, sub: String, onPick: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color(0xFFF6F8FA)).clickable(onClick = onPick)
            .padding(horizontal = 14.dp, vertical = 11.dp),
    ) {
        Text(title, color = LiveInk, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        Text(sub, color = LiveSub, fontSize = 12.sp)
    }
}

/** Just picked: show it only, or let viewers save it too (a file: shared to save). */
@Composable
internal fun ShowPickedDialog(name: String, kind: ShowKind, onPick: (save: Boolean) -> Unit, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("Show to your viewers?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(name, color = LiveSub, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (kind == ShowKind.FILE) {
                    ShowChoice("Share it", "Viewers see its name and can save it to their phone.") { onPick(true) }
                } else {
                    ShowChoice(
                        "Just show it",
                        "They see it during the live; their app doesn't keep it (a screenshot still could).",
                    ) { onPick(false) }
                    ShowChoice(
                        "Show it and let them save it",
                        "They can save the original to their phone (${sizeText(SHOW_MAX_BYTES)} at most).",
                    ) { onPick(true) }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onCancel) { Text("Cancel") } },
    )
}

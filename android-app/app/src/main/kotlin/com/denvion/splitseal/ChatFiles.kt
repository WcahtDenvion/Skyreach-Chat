package com.denvion.splitseal

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.Description as OutlinedDoc
import androidx.compose.material.icons.outlined.Photo as OutlinedPhoto
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/*
 A chat's folder: every photo, video and file sent or received in it that is still on this
 phone, newest first, in two tabs (mirrors iOS ChatFiles.swift). It is read from the chat's
 own stored messages: nothing is fetched, and the files are the decrypted copies already on
 the phone. A self-destructed item is gone from the phone, so it is gone from here too.
*/

/** One attachment in a chat's folder. */
internal data class ChatFile(
    val id: String,
    val path: String,
    val mime: String,
    /** A file's name, or a photo's caption. */
    val name: String,
    val size: Long,
    /** When it was sent or received (ms). */
    val ts: Long,
    /** "You", the other person, or the group member who sent it. */
    val by: String,
    val asFile: Boolean,
    /** A meeting recording (RoomFiles.kt): marked REC in the grid. */
    val rec: Boolean = false,
) {
    val isVideo: Boolean get() = mime.startsWith("video")
    /** In the grid (a photo or video) rather than in the list of files. */
    val isMedia: Boolean get() = !asFile && (mime.startsWith("image") || isVideo)
}

/**
 * The attachments of one stored conversation (`Store.thread`), with [fromMeetings] (what the
 * group's meetings left, RoomFiles.kt), newest first.
 */
internal fun chatFiles(thread: JSONArray, otherName: String, fromMeetings: List<ChatFile> = emptyList()): List<ChatFile> {
    val out = ArrayList<ChatFile>()
    for (i in 0 until thread.length()) {
        val o = thread.optJSONObject(i) ?: continue
        val path = o.optString("media")
        if (path.isBlank() || o.optBoolean("sys")) continue
        val f = File(path)
        if (!f.exists()) continue
        val mime = o.optString("mime")
        val incoming = o.optBoolean("incoming")
        out += ChatFile(
            id = o.optString("id").ifBlank { path },
            path = path,
            mime = mime,
            name = o.optString("text").ifBlank { f.name },
            size = f.length(),
            ts = o.optLong("ts"),
            by = if (!incoming) "You" else o.optString("from_name").ifBlank { otherName },
            asFile = o.optBoolean("file") || isFileMime(mime),
        )
    }
    out += fromMeetings
    return out.sortedByDescending { it.ts }
}

private fun monthOf(ts: Long): String =
    if (ts <= 0L) "Earlier" else SimpleDateFormat("MMMM yyyy", Locale.getDefault()).format(Date(ts))

private fun dayOf(ts: Long): String =
    if (ts <= 0L) "" else SimpleDateFormat("d MMM yyyy", Locale.getDefault()).format(Date(ts))

/** Grouped by month, newest month first: (month, items). */
private fun byMonth(files: List<ChatFile>): List<Pair<String, List<ChatFile>>> =
    files.groupBy { monthOf(it.ts) }.toList()

/**
 * The chat's folder: every photo, video and file in this chat, in the keyboard's place under the
 * message box, as the + panel is (the owner wants it there, not over the chat). A photo opens full
 * screen ([onView]: the chat draws it over everything); a video or a document opens in the phone's
 * own app ([onOpen]).
 */
@Composable
internal fun ChatFilesPanel(
    files: List<ChatFile>,
    onClose: () -> Unit,
    onView: (ChatFile) -> Unit,
    onOpen: (ChatFile) -> Unit,
) {
    val media = remember(files) { files.filter { it.isMedia } }
    val docs = remember(files) { files.filter { !it.isMedia } }
    // Open on whichever tab has something in it.
    var tab by remember { mutableStateOf(if (media.isEmpty() && docs.isNotEmpty()) 1 else 0) }
    // Pull the handle (or the title) down to put the panel away.
    val closeAfter = with(LocalDensity.current) { 56.dp.toPx() }
    var pulled by remember { mutableFloatStateOf(0f) }
    val pull = Modifier.draggable(
        rememberDraggableState { d -> pulled = (pulled + d).coerceAtLeast(0f) },
        Orientation.Vertical,
        onDragStopped = { if (pulled > closeAfter) onClose(); pulled = 0f },
    )

    Column(
        Modifier.fillMaxWidth().height(FOLDER_PANEL_HEIGHT)
            .clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)).background(Color(0xFFF2F3F5)),
    ) {
        // Just the handle and one line, like the + panel: no title and no close button (the folder
        // button, the message box, Back or the handle put it away).
        Box(Modifier.fillMaxWidth().then(pull).padding(top = 10.dp, bottom = 8.dp), contentAlignment = Alignment.Center) {
            Box(Modifier.size(width = 40.dp, height = 4.dp).clip(CircleShape).background(Color(0xFFCFD5DC)))
        }
        // One line, like the clock's strip: the two kinds as icons (the one shown in blue, the other
        // grey), then the month the newest of them is from. Older months follow in the list.
        val sections = remember(files, tab) { byMonth(if (tab == 0) media else docs) }
        Row(
            Modifier.fillMaxWidth().padding(start = 8.dp, end = 16.dp).height(46.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // thin outline icons: a photo, a page (the filled set looked heavy)
            FolderKind(Icons.Outlined.OutlinedPhoto, "Photos and videos, ${media.size}", tab == 0) { tab = 0 }
            FolderKind(Icons.Outlined.OutlinedDoc, "Files, ${docs.size}", tab == 1) { tab = 1 }
            // the month, when there is something to date (an empty chat shows just the two icons)
            sections.firstOrNull()?.first?.let { month ->
                Box(Modifier.padding(start = 4.dp, end = 12.dp).width(1.dp).height(22.dp).background(Color(0xFFDDE2E8)))
                Text(month, color = Sub, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
        }
        if (tab == 0) {
            if (media.isEmpty()) {
                FolderEmpty(Icons.Filled.PhotoLibrary, "No photos or videos yet", "Photos, videos and meeting recordings from this chat show up here.")
            } else {
                LazyVerticalGrid(
                    GridCells.Fixed(4),
                    Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 2.dp, end = 2.dp, bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    sections.forEachIndexed { i, (month, items) ->
                        // the newest month is on the line above
                        if (i > 0) item(key = "m-$month", span = { GridItemSpan(maxLineSpan) }) { MonthLabel(month) }
                        items(items, key = { it.id }) { f ->
                            Thumb(f, Modifier.fillMaxWidth().aspectRatio(1f).clickable {
                                if (f.isVideo) onOpen(f) else onView(f)
                            })
                        }
                    }
                }
            }
        } else {
            if (docs.isEmpty()) {
                FolderEmpty(Icons.Filled.FolderOpen, "No files yet", "Documents sent in this chat or its meetings show up here.")
            } else {
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 12.dp)) {
                    sections.forEachIndexed { i, (month, items) ->
                        if (i > 0) item(key = "m-$month") { MonthLabel(month) }
                        items(items, key = { it.id }) { f -> FileLine(f) { onOpen(f) } }
                    }
                }
            }
        }
    }
}

/** The folder panel's height: a little more than a keyboard's; the message box stays above it. */
private val FOLDER_PANEL_HEIGHT = 400.dp

/** One of the folder's two kinds: blue when it is the one shown, grey when not. */
@Composable
private fun FolderKind(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, on: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.size(44.dp).clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, label, tint = if (on) Blue else Color(0xFFA3ADB8), modifier = Modifier.size(24.dp)) }
}

@Composable
private fun MonthLabel(text: String) {
    Text(
        text, color = Sub, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.fillMaxWidth().padding(start = 14.dp, top = 14.dp, bottom = 8.dp),
    )
}

@Composable
private fun FolderEmpty(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, sub: String) {
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 40.dp, vertical = 70.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, null, tint = Color(0xFFC9D1DA), modifier = Modifier.size(52.dp))
        Spacer(Modifier.height(12.dp))
        Text(title, color = Ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(6.dp))
        Text(sub, color = Sub, fontSize = 14.sp, textAlign = TextAlign.Center)
    }
}

/** A small picture of a photo or a video's first frame, made off the main thread. */
@Composable
private fun Thumb(f: ChatFile, modifier: Modifier) {
    val bmp by produceState<ImageBitmap?>(null, f.path) {
        value = withContext(Dispatchers.IO) { runCatching { picture(f, 360) }.getOrNull() }
    }
    Box(modifier.background(Color(0xFFE3E9EF))) {
        bmp?.let { Image(it, f.name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
        if (f.isVideo) {
            Box(
                Modifier.align(Alignment.BottomStart).padding(6.dp).size(26.dp).background(Color(0x99000000), CircleShape),
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Filled.PlayArrow, "Video", tint = Color.White, modifier = Modifier.size(18.dp)) }
        }
        if (f.rec) {
            // a meeting recording: a small red REC, top left (whole word, never clipped)
            Row(
                Modifier.align(Alignment.TopStart).padding(5.dp).clip(RoundedCornerShape(6.dp))
                    .background(Color(0xCC000000)).padding(horizontal = 5.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(6.dp).clip(CircleShape).background(Color(0xFFFF4D4F)))
                Spacer(Modifier.width(3.dp))
                Text("REC", color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
            }
        }
    }
}

/** A photo (or a video's first frame) scaled so its longer side is about [max] pixels. */
private fun picture(f: ChatFile, max: Int): ImageBitmap? {
    val bmp = if (f.isVideo) {
        // a meeting recording can open on an empty frame (before the first pictures come): its middle
        val frame = android.media.MediaMetadataRetriever().use {
            it.setDataSource(f.path)
            val mid = if (f.rec) {
                (it.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) * 500L
            } else 0L
            (if (mid > 0) it.getFrameAtTime(mid, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC) else null) ?: it.getFrameAtTime(0)
        } ?: return null
        val scale = max.toFloat() / maxOf(frame.width, frame.height)
        if (scale < 1f) android.graphics.Bitmap.createScaledBitmap(frame, (frame.width * scale).toInt().coerceAtLeast(1), (frame.height * scale).toInt().coerceAtLeast(1), true)
        else frame
    } else {
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(f.path, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= max) sample *= 2
        android.graphics.BitmapFactory.decodeFile(f.path, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
    }
    return bmp?.asImageBitmap()
}

@Composable
private fun FileLine(f: ChatFile, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(46.dp).clip(RoundedCornerShape(12.dp)).background(Color(0xFFE3E9EF)),
            contentAlignment = Alignment.Center,
        ) { Icon(Icons.Filled.InsertDriveFile, null, tint = Blue, modifier = Modifier.size(24.dp)) }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(f.name, color = Ink, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                listOf(sizeText(f.size), f.by, dayOf(f.ts)).filter { it.isNotBlank() }.joinToString(" · "),
                color = Sub, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** A photo full screen, with who sent it and when; "Open" hands it to the phone's viewer. */
@Composable
internal fun ChatFilePhotoView(f: ChatFile, onClose: () -> Unit, onOpen: () -> Unit) {
    BackHandler(onBack = onClose)
    // Black bars while the photo is up, and back to what they were when it closes (the screen
    // underneath does not set them again on its own).
    val view = LocalView.current
    DisposableEffect(Unit) {
        val window = (view.context as android.app.Activity).window
        val bars = WindowCompat.getInsetsController(window, view)
        val color = window.statusBarColor
        val light = bars.isAppearanceLightStatusBars
        window.statusBarColor = android.graphics.Color.BLACK
        bars.isAppearanceLightStatusBars = false
        onDispose {
            window.statusBarColor = color
            bars.isAppearanceLightStatusBars = light
        }
    }
    val bmp by produceState<ImageBitmap?>(null, f.path) {
        value = withContext(Dispatchers.IO) { runCatching { picture(f, 2048) }.getOrNull() }
    }
    Box(Modifier.fillMaxSize().background(Color.Black).pointerInput(Unit) { detectTapGestures { } }) {
        bmp?.let { Image(it, f.name, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
        Row(
            Modifier.fillMaxWidth().background(Color(0x66000000)).padding(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onClose) {
                Icon(Icons.Filled.ArrowBackIosNew, "Back", tint = Color.White, modifier = Modifier.size(22.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(f.by, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                Text(dayOf(f.ts), color = Color(0xCCFFFFFF), fontSize = 12.sp)
            }
            TextButton(onClick = onOpen) { Text("Open", color = Color.White, fontWeight = FontWeight.SemiBold) }
        }
    }
}

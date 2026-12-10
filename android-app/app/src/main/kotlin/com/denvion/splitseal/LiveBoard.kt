package com.denvion.splitseal

import android.util.Base64
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Brush
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.LineWeight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.inset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.hypot
import kotlin.math.roundToInt

// ─────────────── a live's whiteboard and notes (owner 2026-12-06) ───────────────
//
// Besides a photo, video or file from the folder (LiveShow.kt), a streamer can show a whiteboard
// they draw and type on, or a note. Both travel in the live's own show frame (track 5,
// LiveMedia.kt), which rides in every segment, signed and sealed under the live's key with the
// rest: {"board": {...}} or {"note": {...}} where a file is {"show": {...}}. So they need no relay
// pieces of their own, someone who joins sees the whole board at once, and the live's fingerprint
// covers what was drawn and written, and when. Players older than this find no "show" in the frame
// and just show the picture.
//
// The board is a 3:4 page. A stroke is its ink, flags (1 thick, 2 highlighter, its number from
// bit 2 up) and points on a 4096 x 4096 grid (three bytes a point, base64): "ink,flags,points".
// Text typed on it ("x") is [ink, big, x, y, text, number], its top-left corner on the same grid.
// At most BOARD_MAX_POINTS points and BOARD_MAX_LABELS texts, so the frame stays small (up to
// ~20 KB, next to ~120 KB of picture a segment).
//
// The quick path (owner: "fast speed"): the live carries the board about two seconds behind, with
// the picture. So viewers see a line while it's drawn and letters as they're typed, each new bit
// also goes as a tiny note, sealed under the live's key and signed by the streamer (seal-ffi
// live_comment, as a viewer's message is), posted to every relay under a tag made from the live's
// id (POST /typing/<tag>: relay memory only, gone in 15 s). While a board is up, viewers poll their
// nearest relay several times a second, open each note, check it's the streamer's, and draw it at
// once. The board in the live catches up and takes over: a quick line or text it doesn't have a
// few seconds later (undone, say) goes. Lines and texts carry their numbers so the two agree.

internal const val BOARD_MAX_POINTS = 4000
internal const val BOARD_MAX_LABELS = 40
internal const val LABEL_MAX_CHARS = 120
internal const val NOTE_MAX_CHARS = 600
private const val GRID = 4095f
/** The board's shape: 3 wide by 4 high (a phone held upright). */
private const val BOARD_RATIO = 3f / 4f
/** Points in one quick note (a note holds 300 characters). */
private const val FAST_POINTS = 55
/** A quick line or text the live hasn't taken over this long after its last word is dropped. */
private const val FAST_KEEP_MS = 5000L

/** The inks: black, blue, red, green, and the highlighter's yellow. */
internal val BoardInks = listOf(Color(0xFF111827), Color(0xFF2E7CF6), Color(0xFFE0403A), Color(0xFF16A34A), Color(0xFFF5B400))
private const val MARKER_INK = 4
/** A note's paper: yellow, white, light blue, dark. */
internal val NoteColors = listOf(Color(0xFFFFF4B8), Color.White, Color(0xFFDCEEFD), Color(0xFF1F2937))

/** Something on the board: a line drawn, or text typed (in the order they were put there). */
internal sealed class BoardItem

/** One line drawn: its points from 0 to 1 across and down the board; [k] its number on the board. */
internal data class BoardStroke(val ink: Int, val wide: Boolean, val marker: Boolean, val points: List<Offset>, val k: Int = 0) : BoardItem()

/** Text typed on the board (the A tool): its top-left corner (0 to 1), its ink, big or not, its number. */
internal data class BoardLabel(val ink: Int, val big: Boolean, val at: Offset, val text: String, val k: Int = 0) : BoardItem()

private fun itemK(i: BoardItem): Int = when (i) {
    is BoardStroke -> i.k
    is BoardLabel -> i.k
}

private fun grid(v: Float): Int = (v.coerceIn(0f, 1f) * GRID).roundToInt()

private fun flagsOf(s: BoardStroke): Int = (if (s.wide) 1 else 0) or (if (s.marker) 2 else 0) or (s.k shl 2)

private fun encodePoints(pts: List<Offset>): String {
    val b = ByteArray(pts.size * 3)
    pts.forEachIndexed { k, p ->
        val x = grid(p.x)
        val y = grid(p.y)
        b[3 * k] = (x shr 4).toByte()
        b[3 * k + 1] = (((x and 0xF) shl 4) or (y shr 8)).toByte()
        b[3 * k + 2] = (y and 0xFF).toByte()
    }
    return Base64.encodeToString(b, Base64.NO_WRAP)
}

private fun decodePoints(b64: String): List<Offset>? {
    val bytes = runCatching { Base64.decode(b64, Base64.NO_WRAP) }.getOrNull() ?: return null
    return (0 until bytes.size / 3).map { k ->
        val b0 = bytes[3 * k].toInt() and 0xFF
        val b1 = bytes[3 * k + 1].toInt() and 0xFF
        val b2 = bytes[3 * k + 2].toInt() and 0xFF
        Offset(((b0 shl 4) or (b1 shr 4)) / GRID, (((b1 and 0xF) shl 8) or b2) / GRID)
    }
}

private fun labelJson(l: BoardLabel): JSONArray =
    JSONArray().put(l.ink).put(if (l.big) 1 else 0).put(grid(l.at.x)).put(grid(l.at.y)).put(l.text).put(l.k)

private fun labelOf(l: JSONArray, from: Int = 0): BoardLabel? {
    val text = l.optString(from + 4).take(LABEL_MAX_CHARS)
    return BoardLabel(
        l.optInt(from).coerceIn(0, MARKER_INK - 1), l.optInt(from + 1) == 1,
        Offset(l.optInt(from + 2).coerceIn(0, 4095) / GRID, l.optInt(from + 3).coerceIn(0, 4095) / GRID),
        text, l.optInt(from + 5),
    )
}

/** A whiteboard or a note on show in a live, instead of something from the folder. */
internal sealed class LiveExtra {
    abstract val id: String
    abstract fun frame(): ByteArray

    data class Board(override val id: String, val items: List<BoardItem>) : LiveExtra() {
        val points: Int get() = items.sumOf { if (it is BoardStroke) it.points.size else 0 }
        val labels: Int get() = items.count { it is BoardLabel }

        override fun frame(): ByteArray {
            val arr = JSONArray()
            val texts = JSONArray()
            for (i in items) when (i) {
                is BoardStroke -> arr.put("${i.ink},${flagsOf(i)},${encodePoints(i.points)}")
                is BoardLabel -> if (i.text.isNotBlank()) texts.put(labelJson(i))
            }
            val board = JSONObject().put("id", id).put("s", arr)
            if (texts.length() > 0) board.put("x", texts)
            return JSONObject().put("board", board).toString().toByteArray(Charsets.UTF_8)
        }
    }

    data class Note(override val id: String, val text: String, val color: Int) : LiveExtra() {
        override fun frame(): ByteArray =
            JSONObject().put("note", JSONObject().put("id", id).put("t", text).put("c", color)).toString().toByteArray(Charsets.UTF_8)
    }
}

internal fun newExtraId(): String {
    val b = ByteArray(6)
    java.security.SecureRandom().nextBytes(b)
    return b.joinToString("") { "%02x".format(it) }
}

/** A show frame that is a board or a note (else null: a file's frame, or nothing sound). */
internal fun parseLiveExtra(data: ByteArray): LiveExtra? = runCatching {
    val o = JSONObject(String(data, Charsets.UTF_8))
    o.optJSONObject("note")?.let { n ->
        val t = n.optString("t").take(NOTE_MAX_CHARS)
        if (t.isBlank()) return null
        return LiveExtra.Note(n.optString("id").take(16), t, n.optInt("c").coerceIn(0, NoteColors.lastIndex))
    }
    val b = o.optJSONObject("board") ?: return null
    val arr = b.optJSONArray("s") ?: JSONArray()
    var total = 0
    val items = ArrayList<BoardItem>()
    for (i in 0 until arr.length()) {
        val parts = arr.optString(i).split(',', limit = 3)
        if (parts.size != 3) continue
        val ink = parts[0].toIntOrNull()?.coerceIn(0, BoardInks.lastIndex) ?: continue
        val flags = parts[1].toIntOrNull() ?: 0
        val pts = decodePoints(parts[2]) ?: continue
        if (pts.isEmpty()) continue
        if (total + pts.size > BOARD_MAX_POINTS) break
        total += pts.size
        items += BoardStroke(ink, flags and 1 != 0, flags and 2 != 0, pts, flags shr 2)
    }
    val texts = b.optJSONArray("x")
    if (texts != null) for (i in 0 until minOf(texts.length(), BOARD_MAX_LABELS)) {
        val l = texts.optJSONArray(i)?.let { labelOf(it) } ?: continue
        if (l.text.isNotBlank()) items += l
    }
    LiveExtra.Board(b.optString("id").take(16), items)
}.getOrNull()

// ── the quick path ──

/** The relay tag a live's quick board notes go under. */
internal fun boardFastTag(stream: String): String {
    val d = java.security.MessageDigest.getInstance("SHA-256")
    d.update("DSCP-2/live-board-fast".toByteArray(Charsets.UTF_8))
    d.update(stream.chunked(2).map { it.toInt(16).toByte() }.toByteArray())
    return d.digest().joinToString("") { "%02x".format(it) }
}

/** A piece of a line being drawn: {"s": [board, number, piece, ink, flags, points]}. */
internal fun fastStrokeNote(boardId: String, s: BoardStroke, piece: Int, pts: List<Offset>): String =
    JSONObject().put("s", JSONArray().put(boardId).put(s.k).put(piece).put(s.ink).put(flagsOf(s)).put(encodePoints(pts))).toString()

/** Text being typed: {"l": [board, ink, big, x, y, text, number]}; null if it doesn't fit a note. */
internal fun fastLabelNote(boardId: String, l: BoardLabel): String? {
    val t = JSONObject().put("l", JSONArray().put(boardId).also { a -> labelJson(l).let { for (i in 0 until it.length()) a.put(it.get(i)) } }).toString()
    return t.takeIf { it.toByteArray(Charsets.UTF_8).size <= 300 }
}

/** What a viewer has from the quick path, newer than the board in the live. */
internal class FastInk {
    private class Line(val ink: Int, val flags: Int, val pieces: java.util.TreeMap<Int, List<Offset>>, var at: Long)
    private val lines = HashMap<Pair<String, Int>, Line>()
    private val texts = HashMap<Pair<String, Int>, Pair<BoardLabel, Long>>()

    /** One opened note. True if something changed. */
    @Synchronized
    fun take(text: String, now: Long): Boolean = runCatching {
        val o = JSONObject(text)
        o.optJSONArray("s")?.let { a ->
            val pts = decodePoints(a.optString(5)) ?: return false
            val key = a.optString(0) to a.optInt(1)
            val line = lines.getOrPut(key) { Line(a.optInt(3).coerceIn(0, BoardInks.lastIndex), a.optInt(4), java.util.TreeMap(), now) }
            if (line.pieces.size > BOARD_MAX_POINTS / FAST_POINTS) return false
            line.pieces[a.optInt(2)] = pts
            line.at = now
            return true
        }
        o.optJSONArray("l")?.let { a ->
            val l = labelOf(a, 1) ?: return false
            texts[a.optString(0) to l.k] = l to now
            return true
        }
        false
    }.getOrDefault(false)

    /** Drop what the live should have by now. True if something went. */
    @Synchronized
    fun prune(now: Long): Boolean {
        val before = lines.size + texts.size
        lines.entries.removeAll { now - it.value.at > FAST_KEEP_MS }
        texts.entries.removeAll { now - it.value.second > FAST_KEEP_MS }
        return lines.size + texts.size != before
    }

    /**
     * A board's drawing came from the streamer or host: its lines and texts numbered up to [upTo]
     * that aren't in it ([present]) were undone or cleared, so the quick ones go too. True if any went.
     */
    @Synchronized
    fun dropAbsent(boardId: String, upTo: Int, present: Set<Int>): Boolean {
        val before = lines.size + texts.size
        lines.keys.removeAll { it.first == boardId && it.second <= upTo && it.second !in present }
        texts.keys.removeAll { it.first == boardId && it.second <= upTo && it.second !in present }
        return lines.size + texts.size != before
    }

    @Synchronized
    fun items(boardId: String): List<BoardItem> {
        val out = ArrayList<BoardItem>()
        for ((key, line) in lines) if (key.first == boardId) {
            val f = line.flags
            out += BoardStroke(line.ink, f and 1 != 0, f and 2 != 0, line.pieces.values.flatten(), key.second)
        }
        for ((key, t) in texts) if (key.first == boardId) out += t.first
        return out
    }
}

/** The board in the live, with the quick path's newer lines and text over it. */
internal fun mergeFast(board: LiveExtra.Board, fast: List<BoardItem>): LiveExtra.Board {
    if (fast.isEmpty()) return board
    val out = ArrayList(board.items)
    for (f in fast) {
        val k = itemK(f)
        val i = if (k == 0) -1 else out.indexOfFirst { it::class == f::class && itemK(it) == k }
        when {
            i < 0 -> out += f
            // a line: whichever has more of it; text: the quick one is the newer
            f is BoardStroke -> if (f.points.size > (out[i] as BoardStroke).points.size) out[i] = f
            else -> out[i] = f
        }
    }
    return board.copy(items = out)
}

/**
 * The pen: its ink, highlighter, thick. An editor keeps its own unless given one that should outlive
 * it: a meeting's document gets a fresh editor for each page, and the pen stays as picked.
 */
internal class BoardTools {
    var ink by mutableIntStateOf(0)
    var marker by mutableStateOf(false)
    var wide by mutableStateOf(false)
}

/** The board's size inside a space: 3:4 (or `ratio`, width / height: a slide's), as big as fits. */
private fun boardFit(w: Dp, h: Dp, ratio: Float = BOARD_RATIO): Pair<Dp, Dp> = if (w / h > ratio) (h * ratio) to h else w to (w / ratio)

/**
 * The board's lines and text drawn onto a picture, sized by the picture as on screen: a meeting's
 * slide or photo the host draws on goes out to everyone like this (MeetSession.drawInk).
 * [b] must be mutable; [tm] measures at one pixel a point (`Density(1f)`).
 */
internal fun drawBoardOnto(b: android.graphics.Bitmap, items: List<BoardItem>, tm: TextMeasurer) {
    val canvas = androidx.compose.ui.graphics.Canvas(b.asImageBitmap())
    CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, canvas, Size(b.width.toFloat(), b.height.toFloat())) {
        drawBoard(items, tm)
    }
}

/** The size text is on the board, in pixels, for a board this wide. */
private fun labelPx(big: Boolean, boardWidthPx: Float) = boardWidthPx * (if (big) 0.075f else 0.05f)

/** Everything on the board: lines, then text over them. */
private fun DrawScope.drawBoard(items: List<BoardItem>, tm: TextMeasurer) {
    drawStrokes(items.filterIsInstance<BoardStroke>())
    for (l in items.filterIsInstance<BoardLabel>()) {
        if (l.text.isEmpty()) continue
        // sized by the board, so it sits the same on every screen
        val maxW = ((1f - l.at.x) * size.width).toInt().coerceAtLeast(1)
        val layout = tm.measure(
            l.text, TextStyle(color = BoardInks[l.ink], fontSize = labelPx(l.big, size.width).toSp(), fontWeight = FontWeight.SemiBold),
            constraints = Constraints(maxWidth = maxW),
        )
        drawText(layout, topLeft = Offset(l.at.x * size.width, l.at.y * size.height))
    }
}

private fun DrawScope.drawStrokes(strokes: List<BoardStroke>) {
    for (s in strokes) {
        if (s.points.isEmpty()) continue
        val color = if (s.marker) BoardInks[MARKER_INK].copy(alpha = 0.4f) else BoardInks[s.ink]
        val width = size.width * when {
            s.marker -> 0.04f
            s.wide -> 0.016f
            else -> 0.0065f
        }
        val first = s.points.first()
        if (s.points.size == 1) {
            drawCircle(color, width / 2f, Offset(first.x * size.width, first.y * size.height))
            continue
        }
        val path = Path().apply {
            moveTo(first.x * size.width, first.y * size.height)
            for (p in s.points.drop(1)) lineTo(p.x * size.width, p.y * size.height)
        }
        drawPath(path, color, style = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

/**
 * A meeting's page as the others see it on their own phone (MeetDeck.kt): the page's picture, as
 * big as fits in [modifier] at its shape ([ratio], width / height), with [items] drawn over it.
 */
@Composable
internal fun PageView(paper: ImageBitmap, ratio: Float, items: List<BoardItem>, modifier: Modifier) {
    val tm = rememberTextMeasurer()
    Canvas(modifier) {
        if (size.width <= 0f || size.height <= 0f || ratio <= 0f) return@Canvas
        val w = if (size.width / size.height > ratio) size.height * ratio else size.width
        val h = w / ratio
        inset((size.width - w) / 2f, (size.height - h) / 2f) {
            drawImage(paper, dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()), filterQuality = FilterQuality.Medium)
            drawBoard(items, tm)
        }
    }
}

/** The board as viewers see it: a white 3:4 page in the middle of [modifier]. */
@Composable
internal fun BoardView(board: LiveExtra.Board, modifier: Modifier) {
    val tm = rememberTextMeasurer()
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        val (w, h) = boardFit(maxWidth, maxHeight)
        Canvas(Modifier.size(w, h).clip(RoundedCornerShape(12.dp)).background(Color.White)) { drawBoard(board.items, tm) }
    }
}

/**
 * My whiteboard while I'm live: pick an ink and draw with a finger, or the A tool: tap the board
 * and type right there. Everything goes to viewers two ways: on the quick path ([onFast], about
 * a tenth of a second apart) and in the live itself ([onChange], a few times a second; what a
 * viewer who joins later sees). Undo (the last line or text) and clear.
 *
 * In a meeting the host draws on what they present with it (MeetScreens.kt): the board is then
 * the slide's or photo's shape ([ratio], width / height) with the picture under the ink ([paper]),
 * and [onChange] comes every [every] ms while drawing (a meeting's picture is live, not seconds behind).
 */
@Composable
internal fun BoardEditor(
    board: LiveExtra.Board,
    modifier: Modifier,
    ratio: Float = BOARD_RATIO,
    paper: ImageBitmap? = null,
    every: Long = 250L,
    tools: BoardTools? = null,
    onFast: (String) -> Unit = {},
    onChange: (LiveExtra.Board) -> Unit,
) {
    val pen = tools ?: remember { BoardTools() }
    var ink by pen::ink
    var marker by pen::marker
    var wide by pen::wide
    // the line being drawn, its number, and the board as it was when it started
    var current by remember { mutableStateOf<List<Offset>>(emptyList()) }
    var strokeK by remember { mutableIntStateOf(0) }
    var base by remember { mutableStateOf<LiveExtra.Board?>(null) }
    var lastSent by remember { mutableLongStateOf(0L) }
    // the quick path: how much of the line has gone, in how many pieces
    var fastSent by remember { mutableIntStateOf(0) }
    var fastPiece by remember { mutableIntStateOf(0) }
    var lastFast by remember { mutableLongStateOf(0L) }
    // the A tool: on, then a tap on the board starts text there, typed in place
    var texting by remember { mutableStateOf(false) }
    var typing by remember { mutableStateOf<BoardLabel?>(null) }
    val tm = rememberTextMeasurer()
    val density = LocalDensity.current
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    // The board as I draw it, kept here: a quick next line builds on the last one even before the
    // live has handed it back (it would otherwise start from the board as it was, and lose a line).
    var mine by remember(board.id) { mutableStateOf(board) }
    // every line and text gets a number of its own, never used twice on this board
    var serial by remember(board.id) { mutableIntStateOf(board.items.maxOfOrNull { itemK(it) } ?: 0) }
    val send by rememberUpdatedState(onChange)
    val fast by rememberUpdatedState(onFast)
    fun commit(b: LiveExtra.Board) {
        mine = b
        send(b)
    }
    fun nextK(): Int {
        serial += 1
        return serial
    }
    fun stroke() = BoardStroke(ink, wide, marker, current, strokeK)
    // the points of the line not sent yet (with the one before, so the pieces join), in notes
    fun flushFast(s: BoardStroke) {
        var from = fastSent
        while (from < s.points.size) {
            val start = (from - 1).coerceAtLeast(0)
            val end = minOf(s.points.size, start + FAST_POINTS)
            fast(fastStrokeNote(mine.id, s, fastPiece, s.points.subList(start, end)))
            fastPiece += 1
            from = end
        }
        fastSent = from
    }
    fun typed(t: String) {
        val l = typing ?: return
        val now = l.copy(text = t.take(LABEL_MAX_CHARS))
        typing = now
        fastLabelNote(mine.id, now)?.let { fast(it) } // every letter, on the quick path
        val clock = System.currentTimeMillis()
        if (clock - lastSent > every) {
            lastSent = clock
            send(mine.copy(items = mine.items + now))
        }
    }
    fun finishTyping() {
        val l = typing ?: return
        typing = null
        texting = false
        keyboard?.hide()
        if (l.text.isNotBlank()) {
            val done = l.copy(text = l.text.trim())
            commit(mine.copy(items = mine.items + done))
            fastLabelNote(mine.id, done)?.let { fast(it) }
        } else {
            send(mine) // the empty box goes from viewers' boards
        }
    }
    val full = mine.points >= BOARD_MAX_POINTS
    val canType = mine.labels < BOARD_MAX_LABELS

    Column(modifier) {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for (i in 0 until MARKER_INK) {
                val on = !marker && ink == i
                Box(
                    Modifier.size(30.dp).clip(CircleShape).background(BoardInks[i])
                        .border(if (on) 3.dp else 1.dp, if (on) Color.White else Color(0x66FFFFFF), CircleShape)
                        .clickable {
                            ink = i
                            marker = false
                            typing?.let { l -> typing = l.copy(ink = i) } // text being typed takes the ink too
                        },
                )
            }
            BoardTool(Icons.Filled.Brush, "Highlighter", on = marker) { marker = !marker }
            BoardTool(Icons.Filled.LineWeight, "Thick", on = wide && !marker) {
                wide = !wide
                marker = false
                typing?.let { l -> typing = l.copy(big = wide) }
            }
            // A: type on the board itself
            Box(
                Modifier.size(34.dp).clip(CircleShape).background(if (texting || typing != null) Color.White else Color(0x99000000))
                    .clickable(enabled = canType || typing != null) {
                        if (typing != null) finishTyping() else texting = !texting
                    },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "A", fontSize = 18.sp, fontWeight = FontWeight.Bold,
                    color = when {
                        texting || typing != null -> LiveInk
                        canType -> Color.White
                        else -> Color(0x66FFFFFF)
                    },
                )
            }
            BoardTool(Icons.AutoMirrored.Filled.Undo, "Undo", enabled = mine.items.isNotEmpty() && typing == null) {
                commit(mine.copy(items = mine.items.dropLast(1)))
            }
            BoardTool(Icons.Filled.DeleteSweep, "Clear the board", enabled = mine.items.isNotEmpty() && typing == null) {
                commit(mine.copy(items = emptyList()))
            }
            when {
                typing != null -> Text("Typing: tap the board or Done to finish", color = Color.White, fontSize = 12.sp)
                texting -> Text("Tap the board where the text goes", color = Color.White, fontSize = 12.sp)
                full -> Text("Board full: clear or undo to draw more", color = Color(0xFFFFC857), fontSize = 12.sp)
            }
        }
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
            val (w, h) = boardFit(maxWidth, maxHeight, ratio)
            Box(Modifier.size(w, h)) {
                Canvas(
                    Modifier.fillMaxSize().clip(RoundedCornerShape(if (paper != null) 4.dp else 12.dp)).background(Color.White)
                        .pointerInput(ink, marker, wide, texting, typing != null) {
                            fun norm(p: Offset) = Offset((p.x / size.width).coerceIn(0f, 1f), (p.y / size.height).coerceIn(0f, 1f))
                            if (texting || typing != null) {
                                detectTapGestures { p ->
                                    if (typing != null) {
                                        finishTyping() // a tap away from the text ends it
                                    } else {
                                        // text starts where tapped (kept a little in from the right and bottom)
                                        val n = norm(p)
                                        typing = BoardLabel(if (marker) 0 else ink, wide, Offset(n.x.coerceAtMost(0.9f), n.y.coerceAtMost(0.94f)), "", nextK())
                                    }
                                }
                                return@pointerInput
                            }
                            fun finish() {
                                val b = base
                                if (b != null && current.isNotEmpty()) {
                                    val s = stroke()
                                    flushFast(s)
                                    commit(b.copy(items = b.items + s))
                                }
                                current = emptyList()
                                base = null
                            }
                            detectDragGestures(
                                onDragStart = { p ->
                                    if (mine.points < BOARD_MAX_POINTS) {
                                        base = mine
                                        current = listOf(norm(p))
                                        strokeK = nextK()
                                        fastSent = 0
                                        fastPiece = 0
                                    }
                                },
                                onDrag = { change, _ ->
                                    change.consume()
                                    val b = base
                                    if (b != null) {
                                        val n = norm(change.position)
                                        val last = current.lastOrNull()
                                        // a point every few pixels: smooth enough, and the board stays small
                                        if (last == null || hypot((n.x - last.x).toDouble(), (n.y - last.y).toDouble()) > 0.006) {
                                            if (b.points + current.size < BOARD_MAX_POINTS) current = current + n
                                        }
                                        val now = System.currentTimeMillis()
                                        if (now - lastFast > 90) {
                                            lastFast = now
                                            flushFast(stroke()) // the quick path
                                        }
                                        if (now - lastSent > every) {
                                            lastSent = now
                                            send(b.copy(items = b.items + stroke())) // the live itself
                                        }
                                    }
                                },
                                onDragEnd = { finish() },
                                onDragCancel = { finish() },
                            )
                        },
                ) {
                    // a meeting's slide or photo, under the ink
                    paper?.let { p ->
                        drawImage(p, dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()), filterQuality = FilterQuality.Medium)
                    }
                    val b = base
                    drawBoard(if (b != null) b.items + stroke() else mine.items, tm)
                }
                // the text being typed: right on the board, as viewers see it
                typing?.let { l ->
                    val px = labelPx(l.big, with(density) { w.toPx() })
                    val fs = with(density) { px.toSp() }
                    val ink2 = BoardInks[l.ink]
                    BasicTextField(
                        value = l.text,
                        onValueChange = { typed(it) },
                        textStyle = TextStyle(color = ink2, fontSize = fs, fontWeight = FontWeight.SemiBold),
                        cursorBrush = SolidColor(ink2),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { finishTyping() }),
                        decorationBox = { inner ->
                            Box {
                                if (l.text.isEmpty()) Text("Type here", color = ink2.copy(alpha = 0.35f), fontSize = fs, fontWeight = FontWeight.SemiBold)
                                inner()
                            }
                        },
                        modifier = Modifier.offset(x = w * l.at.x, y = h * l.at.y).width(w * (1f - l.at.x))
                            .border(1.dp, Color(0x552E7CF6), RoundedCornerShape(4.dp)).focusRequester(focus),
                    )
                    LaunchedEffect(l.k) {
                        runCatching { focus.requestFocus() }
                        keyboard?.show()
                    }
                }
            }
        }
    }
}

@Composable
private fun BoardTool(icon: ImageVector, label: String, on: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        Modifier.size(34.dp).clip(CircleShape).background(if (on) Color.White else Color(0x99000000))
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, label, tint = when { on -> LiveInk; enabled -> Color.White; else -> Color(0x66FFFFFF) }, modifier = Modifier.size(19.dp))
    }
}

/** A note as viewers see it: big on its paper, smaller the longer it is. */
@Composable
internal fun NoteView(note: LiveExtra.Note, modifier: Modifier) {
    val short = note.text.length < 60
    val size = when {
        note.text.length < 40 -> 30.sp
        note.text.length < 120 -> 24.sp
        note.text.length < 300 -> 19.sp
        else -> 16.sp
    }
    val ink = if (note.color == NoteColors.lastIndex) Color.White else Color(0xFF111827)
    Box(modifier.padding(horizontal = 18.dp), contentAlignment = Alignment.Center) {
        Text(
            note.text, color = ink, fontSize = size, lineHeight = size * 1.25,
            fontWeight = if (short) FontWeight.Bold else FontWeight.Medium,
            textAlign = if (short) TextAlign.Center else TextAlign.Start,
            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(NoteColors[note.color])
                .verticalScroll(rememberScrollState()).padding(22.dp),
        )
    }
}

/** Write (or change) the note viewers see. */
@Composable
internal fun NoteEditorDialog(initial: LiveExtra.Note?, onShow: (String, Int) -> Unit, onCancel: () -> Unit) {
    var text by remember { mutableStateOf(initial?.text.orEmpty()) }
    var color by remember { mutableIntStateOf(initial?.color ?: 0) }
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(if (initial == null) "A note for viewers" else "Change the note") },
        text = {
            Column {
                OutlinedTextField(
                    text, { text = it.take(NOTE_MAX_CHARS) }, minLines = 3, maxLines = 8,
                    placeholder = { Text("An agenda, a question, the main points…") },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    for ((i, c) in NoteColors.withIndex()) {
                        Box(
                            Modifier.padding(end = 10.dp).size(30.dp).clip(CircleShape).background(c)
                                .border(if (color == i) 3.dp else 1.dp, if (color == i) LiveInk else Color(0x33000000), CircleShape)
                                .clickable { color = i },
                        )
                    }
                    Spacer(Modifier.width(4.dp))
                    Text("${text.length}/$NOTE_MAX_CHARS", color = LiveSub, fontSize = 12.sp)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onShow(text.trim(), color) }, enabled = text.isNotBlank()) { Text("Show", fontWeight = FontWeight.SemiBold) }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text("Cancel") } },
    )
}

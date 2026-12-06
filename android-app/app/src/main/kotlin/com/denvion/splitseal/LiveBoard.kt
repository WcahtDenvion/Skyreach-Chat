package com.denvion.splitseal

import android.util.Base64
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.hypot
import kotlin.math.roundToInt

// ─────────────── a live's whiteboard and notes (owner 2026-12-06) ───────────────
//
// Besides a photo, video or file from the folder (LiveShow.kt), a streamer can show a whiteboard
// they draw on, or a note they type. Both travel in the live's own show frame (track 5,
// LiveMedia.kt), which rides in every segment, signed and sealed under the live's key with the
// rest: {"board": {...}} or {"note": {...}} where a file is {"show": {...}}. So they need no relay
// or piece of their own, someone who joins sees the whole board at once, and the live's
// fingerprint covers what was drawn and written, and when. Players older than this find no "show"
// in the frame and just show the picture.
//
// The board is a 3:4 page. A stroke is its ink, whether it's thick or a highlighter, and its points
// on a 4096 x 4096 grid (three bytes a point, base64): "ink,flags,points". At most
// BOARD_MAX_POINTS points in all, so the frame stays small (up to ~16 KB, next to ~120 KB of
// picture in a segment).

internal const val BOARD_MAX_POINTS = 4000
internal const val NOTE_MAX_CHARS = 600
private const val GRID = 4095f
/** The board's shape: 3 wide by 4 high (a phone held upright). */
private const val BOARD_RATIO = 3f / 4f

/** The inks: black, blue, red, green, and the highlighter's yellow. */
internal val BoardInks = listOf(Color(0xFF111827), Color(0xFF2E7CF6), Color(0xFFE0403A), Color(0xFF16A34A), Color(0xFFF5B400))
private const val MARKER_INK = 4
/** A note's paper: yellow, white, light blue, dark. */
internal val NoteColors = listOf(Color(0xFFFFF4B8), Color.White, Color(0xFFDCEEFD), Color(0xFF1F2937))

/** One line drawn: its points from 0 to 1 across and down the board. */
internal data class BoardStroke(val ink: Int, val wide: Boolean, val marker: Boolean, val points: List<Offset>)

/** A whiteboard or a note on show in a live, instead of something from the folder. */
internal sealed class LiveExtra {
    abstract val id: String
    abstract fun frame(): ByteArray

    data class Board(override val id: String, val strokes: List<BoardStroke>) : LiveExtra() {
        val points: Int get() = strokes.sumOf { it.points.size }

        override fun frame(): ByteArray {
            val arr = JSONArray()
            for (s in strokes) {
                val b = ByteArray(s.points.size * 3)
                s.points.forEachIndexed { k, p ->
                    val x = (p.x.coerceIn(0f, 1f) * GRID).roundToInt()
                    val y = (p.y.coerceIn(0f, 1f) * GRID).roundToInt()
                    b[3 * k] = (x shr 4).toByte()
                    b[3 * k + 1] = (((x and 0xF) shl 4) or (y shr 8)).toByte()
                    b[3 * k + 2] = (y and 0xFF).toByte()
                }
                val flags = (if (s.wide) 1 else 0) or (if (s.marker) 2 else 0)
                arr.put("${s.ink},$flags,${Base64.encodeToString(b, Base64.NO_WRAP)}")
            }
            return JSONObject().put("board", JSONObject().put("id", id).put("s", arr)).toString().toByteArray(Charsets.UTF_8)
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
    val strokes = ArrayList<BoardStroke>()
    for (i in 0 until arr.length()) {
        val parts = arr.optString(i).split(',', limit = 3)
        if (parts.size != 3) continue
        val ink = parts[0].toIntOrNull()?.coerceIn(0, BoardInks.lastIndex) ?: continue
        val flags = parts[1].toIntOrNull() ?: 0
        val bytes = runCatching { Base64.decode(parts[2], Base64.NO_WRAP) }.getOrNull() ?: continue
        val n = bytes.size / 3
        if (n == 0) continue
        if (total + n > BOARD_MAX_POINTS) break
        val pts = (0 until n).map { k ->
            val b0 = bytes[3 * k].toInt() and 0xFF
            val b1 = bytes[3 * k + 1].toInt() and 0xFF
            val b2 = bytes[3 * k + 2].toInt() and 0xFF
            Offset(((b0 shl 4) or (b1 shr 4)) / GRID, (((b1 and 0xF) shl 8) or b2) / GRID)
        }
        total += n
        strokes += BoardStroke(ink, flags and 1 != 0, flags and 2 != 0, pts)
    }
    LiveExtra.Board(b.optString("id").take(16), strokes)
}.getOrNull()

/** The board's size inside a space: 3:4, as big as fits. */
private fun boardFit(w: Dp, h: Dp): Pair<Dp, Dp> = if (w / h > BOARD_RATIO) (h * BOARD_RATIO) to h else w to (w / BOARD_RATIO)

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

/** The board as viewers see it: a white 3:4 page in the middle of [modifier]. */
@Composable
internal fun BoardView(board: LiveExtra.Board, modifier: Modifier) {
    BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
        val (w, h) = boardFit(maxWidth, maxHeight)
        Canvas(Modifier.size(w, h).clip(RoundedCornerShape(12.dp)).background(Color.White)) { drawStrokes(board.strokes) }
    }
}

/**
 * My whiteboard while I'm live: pick an ink, draw with a finger, and each stroke goes to viewers
 * (while drawing too, a few times a second). Undo and clear.
 */
@Composable
internal fun BoardEditor(board: LiveExtra.Board, modifier: Modifier, onChange: (LiveExtra.Board) -> Unit) {
    var ink by remember { mutableIntStateOf(0) }
    var marker by remember { mutableStateOf(false) }
    var wide by remember { mutableStateOf(false) }
    // the stroke being drawn, and the board as it was when it started
    var current by remember { mutableStateOf<List<Offset>>(emptyList()) }
    var base by remember { mutableStateOf<LiveExtra.Board?>(null) }
    var lastSent by remember { mutableLongStateOf(0L) }
    // The board as I draw it, kept here: a quick next stroke builds on the last one even before the
    // live has handed it back (it would otherwise start from the board as it was, and lose a line).
    var mine by remember(board.id) { mutableStateOf(board) }
    val send by rememberUpdatedState(onChange)
    fun commit(b: LiveExtra.Board) {
        mine = b
        send(b)
    }
    val full = mine.points >= BOARD_MAX_POINTS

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
                        .clickable { ink = i; marker = false },
                )
            }
            BoardTool(Icons.Filled.Brush, "Highlighter", on = marker) { marker = !marker }
            BoardTool(Icons.Filled.LineWeight, "Thick", on = wide && !marker) { wide = !wide; marker = false }
            BoardTool(Icons.AutoMirrored.Filled.Undo, "Undo", enabled = mine.strokes.isNotEmpty()) {
                commit(mine.copy(strokes = mine.strokes.dropLast(1)))
            }
            BoardTool(Icons.Filled.DeleteSweep, "Clear the board", enabled = mine.strokes.isNotEmpty()) {
                commit(mine.copy(strokes = emptyList()))
            }
            if (full) Text("Board full: clear or undo to draw more", color = Color(0xFFFFC857), fontSize = 12.sp)
        }
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
            val (w, h) = boardFit(maxWidth, maxHeight)
            Canvas(
                Modifier.size(w, h).clip(RoundedCornerShape(12.dp)).background(Color.White)
                    .pointerInput(ink, marker, wide) {
                        fun norm(p: Offset) = Offset((p.x / size.width).coerceIn(0f, 1f), (p.y / size.height).coerceIn(0f, 1f))
                        fun stroke() = BoardStroke(ink, wide, marker, current)
                        fun finish() {
                            val b = base
                            if (b != null && current.isNotEmpty()) commit(b.copy(strokes = b.strokes + stroke()))
                            current = emptyList()
                            base = null
                        }
                        detectDragGestures(
                            onDragStart = { p ->
                                if (mine.points < BOARD_MAX_POINTS) {
                                    base = mine
                                    current = listOf(norm(p))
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
                                    if (now - lastSent > 250) {
                                        lastSent = now
                                        send(b.copy(strokes = b.strokes + stroke())) // what's drawn so far, to viewers
                                    }
                                }
                            },
                            onDragEnd = { finish() },
                            onDragCancel = { finish() },
                        )
                    },
            ) {
                val b = base
                drawStrokes(if (b != null) b.strokes + BoardStroke(ink, wide, marker, current) else mine.strokes)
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

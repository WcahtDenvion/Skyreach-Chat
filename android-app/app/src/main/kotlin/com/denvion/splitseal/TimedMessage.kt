package com.denvion.splitseal

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.LockClock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlinx.coroutines.flow.first

// ───────────────────── timed messages: opens later, or self-destructs after it's opened ─────────────────────
//
// "Opens later" is the seal's own timelock: reveal_at is signed into the seal and the gateways
// withhold the key until then, so it can't be opened early whatever app the other person runs.
// The time counts from Send (a preset) or is a picked date.
//
// "Self-destruct" counts from the moment the other person first SEES the message, not from Send,
// as in Telegram's secret chats. Only their phone knows that moment, so it can't be a gateway
// deadline: the time travels sealed inside the message, in front of its text ([BurnMark]), and the
// apps keep to it. In a 1:1 chat the sender's copy starts the same countdown when the read
// receipt comes back; in a group every copy, the sender's too, starts when it is first shown.
// (Until 2026-12-06 self-destruct was a deadline counted from Send, signed into the seal as
// destroy_at and kept by the gateways; anything sent that way still burns as it did.)
//
// Same on iOS (TimedMessage.swift).

/** Self-destruct "View once": shown until the reader leaves the chat, then gone. */
internal const val BURN_VIEW_ONCE = -1L

/** The longest burn the apps accept, so a silly number can't overflow a deadline. */
private const val MAX_BURN = 30L * 86_400L

/**
 * A message that burns a set time after it is first seen carries that time in front of its text,
 * sealed with it: DLE, the seconds (or -1 for view once), DLE, then the text. Inside a group
 * message it sits in front of the body, after the group envelope (Groups.kt), and in front of a
 * photo's caption or a document's packed name.
 */
internal object BurnMark {
    private const val MARK = '\u0010'

    fun wrap(after: Long, text: String): String = if (after == 0L) text else "$MARK$after$MARK$text"

    /** (seconds after it's opened, or [BURN_VIEW_ONCE], or 0 for none) to the text without the mark. */
    fun split(text: String): Pair<Long, String> {
        if (text.length < 3 || text[0] != MARK) return 0L to text
        val end = text.indexOf(MARK, 1)
        if (end < 0) return 0L to text
        val n = text.substring(1, end).toLongOrNull() ?: return 0L to text
        if (n != BURN_VIEW_ONCE && n <= 0L) return 0L to text
        return n.coerceAtMost(MAX_BURN) to text.substring(end + 1)
    }
}

/** A message whose time ran out off screen is dropped this long after it (its burn takes 1.5 s on screen). */
internal const val BURN_SWEEP_SECS = 3L

/** What the opened-message list keeps of a message's text (only its id is ever read): nothing, for one meant to disappear. */
internal fun keptText(text: String, burnAfter: Long, destroyAt: Long): String = if (burnAfter != 0L || destroyAt > 0L) "" else text

/** When a message that burns [after] seconds after it's opened, opened at [now], burns. View once: at once. */
internal fun burnDeadline(after: Long, now: Long): Long = if (after == BURN_VIEW_ONCE) now else now + after

/** "10 sec", "5 min", "1 hour", "24 hours", "7 days", "View once". */
internal fun burnShort(after: Long): String = when {
    after == BURN_VIEW_ONCE -> "View once"
    after < 60 -> "$after sec"
    after < 3600 -> "${after / 60} min"
    after <= 86_400 -> if (after == 3600L) "1 hour" else "${after / 3600} hours"
    else -> "${after / 86_400} days"
}

/** "today at 7:30 AM", "tomorrow at 9:00 AM", "Fri 12 Dec at 3:00 PM". */
internal fun opensLabel(at: Long, now: Long): String {
    val day = SimpleDateFormat("yyyyMMdd", Locale.getDefault())
    val time = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date(at * 1000))
    return when (day.format(Date(at * 1000))) {
        day.format(Date(now * 1000)) -> "today at $time"
        day.format(Date((now + 86_400) * 1000)) -> "tomorrow at $time"
        else -> SimpleDateFormat("EEE d MMM", Locale.getDefault()).format(Date(at * 1000)) + " at $time"
    }
}

/** What the clock in the message box is set to, for the NEXT message only. */
internal data class TimedState(
    /** The tab: false = opens later, true = self-destruct. The choice on the other tab is ignored. */
    val selfDestruct: Boolean = false,
    /** Opens later: this many seconds after Send (a preset), or 0. */
    val laterSecs: Long = 0,
    /** Opens later at a picked date and time (unix secs), or 0. */
    val laterAt: Long = 0,
    /** Self-destruct: seconds after it's opened, [BURN_VIEW_ONCE], or 0 for none. */
    val burnAfter: Long = 0,
) {
    val armed: Boolean get() = if (selfDestruct) burnAfter != 0L else laterSecs > 0L || laterAt > 0L

    /** The seal's reveal_at for a message sent at [now], or 0. */
    fun revealAt(now: Long): Long = when {
        selfDestruct -> 0L
        laterAt > 0L -> laterAt
        laterSecs > 0L -> now + laterSecs
        else -> 0L
    }

    /** What goes in the [BurnMark], or 0. */
    val burn: Long get() = if (selfDestruct) burnAfter else 0L

    /** After a send: nothing chosen, on the same tab. */
    fun cleared() = TimedState(selfDestruct = selfDestruct)

    /** The line above the message box while the panel is closed, or null. */
    fun label(now: Long): String? = when {
        !armed -> null
        selfDestruct && burnAfter == BURN_VIEW_ONCE -> "View once"
        selfDestruct -> "Disappears ${burnShort(burnAfter)} after opening"
        laterAt > 0L -> "Opens ${opensLabel(laterAt, now)}"
        else -> "Opens ${LaterPresets.firstOrNull { it.second == laterSecs }?.first ?: burnShort(laterSecs)} after sending"
    }
}

private val LaterPresets = listOf(
    "1 min" to 60L, "5 min" to 300L, "10 min" to 600L, "1 hour" to 3_600L,
    "1 day" to 86_400L, "3 days" to 259_200L, "1 week" to 604_800L,
)
private val BurnPresets = listOf(BURN_VIEW_ONCE, 10L, 30L, 60L, 300L, 3_600L, 86_400L, 604_800L)

private val LaterBlue = Color(0xFF0D4F8B)
private val ModeOff = Color(0xFFA3ADB8)
private val Picked = Color(0xFF111827)

/**
 * The clock's panel, above the message box: ONE line. The two kinds first (a clock with a lock:
 * opens later; a sun: self-destruct), the one in use lit and the other greyed out, then that
 * kind's times, which scroll sideways. A time is kept for the next message (the clock shows a dot)
 * until it is sent, or taken back by tapping it again.
 */
@Composable
internal fun TimedPanel(state: TimedState, onChange: (TimedState) -> Unit, now: Long) {
    var pickingDate by remember { mutableStateOf(false) }
    val sd = state.selfDestruct

    Row(
        Modifier.fillMaxWidth().padding(start = 8.dp, top = 8.dp).height(50.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ModeIcon("Opens later", { onChange(state.copy(selfDestruct = false)) }) {
            val tint by animateColorAsState(if (!sd) LaterBlue else ModeOff, tween(200), label = "laterTint")
            Icon(Icons.Outlined.LockClock, null, tint = tint, modifier = Modifier.size(27.dp))
        }
        ModeIcon("Self-destruct", { onChange(state.copy(selfDestruct = true)) }) { BurstIcon(Modifier.size(29.dp), on = sd) }
        Box(Modifier.padding(start = 4.dp).width(1.dp).height(24.dp).background(Color(0xFFDDE2E8)))
        // Each kind has a row of its own, so switching starts the row from the left.
        AnimatedContent(
            sd, Modifier.weight(1f), label = "timedRow",
            transitionSpec = { fadeIn(tween(200)) togetherWith fadeOut(tween(120)) },
        ) { s ->
            val picked = when {
                s -> BurnPresets.indexOf(state.burnAfter)
                state.laterAt > 0L -> LaterPresets.size // "Pick date", the last one
                else -> LaterPresets.indexOfFirst { it.second == state.laterSecs }
            }
            TimedRow(picked) {
                if (s) {
                    BurnPresets.forEach { secs ->
                        val on = state.burnAfter == secs
                        TimeWord(if (secs == 86_400L) "24 hours" else burnShort(secs), on) {
                            onChange(state.copy(burnAfter = if (on) 0L else secs))
                        }
                    }
                } else {
                    LaterPresets.forEach { (label, secs) ->
                        val on = state.laterAt == 0L && state.laterSecs == secs
                        TimeWord(label, on) { onChange(state.copy(laterSecs = if (on) 0L else secs, laterAt = 0L)) }
                    }
                    val at = state.laterAt
                    TimeWord(
                        if (at > 0L) SimpleDateFormat("d MMM, h:mm a", Locale.getDefault()).format(Date(at * 1000)) else "Pick date",
                        at > 0L, Icons.Outlined.CalendarMonth,
                    ) {
                        // A picked date is taken back like a time; otherwise pick one.
                        if (at > now) onChange(state.copy(laterAt = 0L)) else pickingDate = true
                    }
                }
            }
        }
    }

    if (pickingDate) PickDateTime(
        onDismiss = { pickingDate = false },
        onPicked = { at ->
            pickingDate = false
            onChange(state.copy(selfDestruct = false, laterAt = at, laterSecs = 0L))
        },
    )
}

/** One of the two kinds: in its colours when in use, grey when not (the [glyph] decides). */
@Composable
private fun ModeIcon(label: String, onClick: () -> Unit, glyph: @Composable () -> Unit) {
    Box(
        Modifier.size(46.dp).clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick)
            .semantics(mergeDescendants = true) { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) { glyph() }
}

// The self-destruct mark: an explosion, a comic "boom" (the icon sets have suns and flames, not
// this). Twelve spikes of uneven length, a little askew, orange outside and yellow inside.
private val BurstTips = floatArrayOf(1.00f, 0.80f, 0.95f, 0.76f, 1.00f, 0.84f, 0.93f, 0.78f, 0.98f, 0.82f, 0.90f, 0.79f)
private val BurstDips = floatArrayOf(0.52f, 0.57f, 0.49f, 0.58f, 0.53f, 0.50f, 0.57f, 0.51f, 0.55f, 0.49f, 0.58f, 0.53f)
private val BurstTwist = floatArrayOf(0f, 0.06f, -0.04f, 0.05f, -0.03f, 0.04f, 0.02f, -0.05f, 0.03f, -0.02f, 0.05f, -0.04f)

private fun burstPath(w: Float, h: Float, scale: Float, turn: Float): Path {
    val n = BurstTips.size
    val r = min(w, h) / 2 * scale
    return Path().apply {
        for (i in 0 until 2 * n) {
            val tip = i % 2 == 0
            val a = i * PI.toFloat() / n - PI.toFloat() / 2 + BurstTwist[i / 2] * (if (tip) 1f else 0.5f) + turn
            val rr = (if (tip) BurstTips else BurstDips)[i / 2] * r
            val x = w / 2 + cos(a) * rr
            val y = h / 2 + sin(a) * rr
            if (i == 0) moveTo(x, y) else lineTo(x, y)
        }
        close()
    }
}

/** The self-destruct mark: orange outside, yellow inside; all grey when [on] is false. */
@Composable
internal fun BurstIcon(modifier: Modifier, on: Boolean = true) {
    val outer by animateColorAsState(if (on) Color(0xFFF4511E) else ModeOff, tween(200), label = "burstOuter")
    val inner by animateColorAsState(if (on) Color(0xFFFFC107) else Color(0xFFD3D9E0), tween(200), label = "burstInner")
    Canvas(modifier) {
        drawPath(burstPath(size.width, size.height, 1f, 0f), outer)
        drawPath(burstPath(size.width, size.height, 0.55f, 0.13f), inner)
    }
}

/** The times of one kind, in a line that scrolls sideways. [picked]: the chosen one's place, or -1. */
@Composable
private fun TimedRow(picked: Int, content: @Composable RowScope.() -> Unit) {
    val scroll = rememberScrollState()
    // A choice further along than the screen shows (7 days, a picked date): bring it into view.
    LaunchedEffect(Unit) {
        if (picked >= 4) {
            val end = snapshotFlow { scroll.maxValue }.first { it != Int.MAX_VALUE }
            scroll.scrollTo(end)
        }
    }
    Row(
        Modifier.fillMaxWidth().horizontalScroll(scroll).padding(start = 4.dp, end = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

/** A time: plain bold text, dark and filled when chosen. */
@Composable
private fun TimeWord(label: String, on: Boolean, icon: ImageVector? = null, onClick: () -> Unit) {
    val fill by animateColorAsState(if (on) Picked else Color.Transparent, tween(160), label = "wordFill")
    val ink by animateColorAsState(if (on) Color.White else Ink, tween(160), label = "wordInk")
    Row(
        Modifier.clip(RoundedCornerShape(10.dp)).background(fill).clickable(onClick = onClick)
            .padding(horizontal = 11.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(icon, null, tint = ink, modifier = Modifier.size(17.dp))
            Spacer(Modifier.width(5.dp))
        }
        Text(label, color = ink, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
    }
}

/** "Pick date": a calendar, then a clock. Only a time in the future is accepted. */
@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun PickDateTime(onDismiss: () -> Unit, onPicked: (Long) -> Unit) {
    var clock by remember { mutableStateOf(false) }
    // The calendar counts days as UTC midnights. Today is the date where the user is: in Sydney on
    // a Sunday morning it is still Saturday in UTC, and "now" handed over as it is selected Saturday.
    val today = remember {
        val local = Calendar.getInstance()
        Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            clear()
            set(local.get(Calendar.YEAR), local.get(Calendar.MONTH), local.get(Calendar.DAY_OF_MONTH))
        }.timeInMillis
    }
    val dateState = rememberDatePickerState(
        initialSelectedDateMillis = today,
        // Only today and later can be picked.
        selectableDates = object : SelectableDates {
            override fun isSelectableDate(utcTimeMillis: Long): Boolean = utcTimeMillis >= today
        },
    )
    val nextHour = remember { (Calendar.getInstance().get(Calendar.HOUR_OF_DAY) + 1) % 24 }
    val timeState = rememberTimePickerState(initialHour = nextHour, initialMinute = 0, is24Hour = false)

    /** The picked day and time, where the user is, as unix secs. */
    fun chosen(): Long {
        val dayUtc = dateState.selectedDateMillis ?: return 0L
        // The calendar hands back UTC midnight: rebuild that day in the LOCAL calendar, so "3 PM"
        // means 3 PM here rather than in UTC.
        val utc = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = dayUtc }
        val local = Calendar.getInstance()
        local.set(utc.get(Calendar.YEAR), utc.get(Calendar.MONTH), utc.get(Calendar.DAY_OF_MONTH), timeState.hour, timeState.minute, 0)
        local.set(Calendar.MILLISECOND, 0)
        return local.timeInMillis / 1000
    }

    // Material's own DatePickerDialog: a DatePicker inside a plain AlertDialog is squeezed to its
    // width and clips the last weekday column.
    if (!clock) {
        DatePickerDialog(
            onDismissRequest = onDismiss,
            confirmButton = { TextButton(onClick = { clock = true }) { Text("Next", color = Blue, fontWeight = FontWeight.SemiBold) } },
            dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel", color = Sub) } },
        ) { DatePicker(state = dateState, showModeToggle = true) }
        return
    }
    val e = chosen()
    val future = e > System.currentTimeMillis() / 1000
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Pick a time") },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                TimePicker(state = timeState)
                Spacer(Modifier.height(6.dp))
                if (e > 0) {
                    Text(
                        "Opens " + SimpleDateFormat("EEE d MMM yyyy · h:mm a", Locale.getDefault()).format(Date(e * 1000)),
                        color = if (future) Ink else Color(0xFFE0403A), fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                    )
                    if (!future) Text("Pick a time in the future", color = Color(0xFFE0403A), fontSize = 11.sp)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onPicked(chosen()) }, enabled = future) { Text("Set", color = Blue, fontWeight = FontWeight.SemiBold) }
        },
        dismissButton = { TextButton(onClick = { clock = false }) { Text("Back", color = Sub) } },
    )
}

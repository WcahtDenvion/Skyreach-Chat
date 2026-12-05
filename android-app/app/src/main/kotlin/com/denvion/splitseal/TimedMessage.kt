package com.denvion.splitseal

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.Flare
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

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

/** "10 seconds", "5 minutes", "1 hour", "24 hours", "7 days". */
internal fun burnLong(after: Long): String {
    fun n(v: Long, unit: String) = if (v == 1L) "1 $unit" else "$v ${unit}s"
    return when {
        after < 60 -> n(after, "second")
        after < 3600 -> n(after / 60, "minute")
        after <= 86_400 -> n(after / 3600, "hour") // a day reads as "24 hours"
        else -> n(after / 86_400, "day")
    }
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
private val BurnPresets = listOf(
    listOf(BURN_VIEW_ONCE, 10L, 30L),
    listOf(60L, 300L, 3_600L),
    listOf(86_400L, 604_800L),
)

private val LaterBlue = Color(0xFF0D4F8B)
private val LaterTint = Color(0xFFE7F0FA)
private val BurnOrange = Color(0xFFC2410C)
private val BurnTint = Color(0xFFFDEEE6)
private val ChipPicked = Color(0xFF111827)
private val ChipEdge = Color(0xFFDCE1E7)
private val Body = Color(0xFF334155)
private val Faint = Color(0xFF6B7785)

/**
 * The clock's panel: slides up above the message box. Two tabs, Opens later and Self-destruct;
 * a choice is kept for the next message (the clock shows a dot) until it is sent or taken back
 * by tapping it again. [who] is the other person's name, null in a group.
 */
@Composable
internal fun TimedPanel(
    state: TimedState,
    onChange: (TimedState) -> Unit,
    who: String?,
    now: Long,
    onClose: () -> Unit,
) {
    var pickingDate by remember { mutableStateOf(false) }
    // Pull the handle (or the title) down to put the panel away.
    val closeAfter = with(LocalDensity.current) { 56.dp.toPx() }
    var pulled by remember { mutableFloatStateOf(0f) }
    val drag = Modifier.draggable(
        rememberDraggableState { d -> pulled = (pulled + d).coerceAtLeast(0f) },
        Orientation.Vertical,
        onDragStopped = { if (pulled > closeAfter) onClose(); pulled = 0f },
    )
    val sd = state.selfDestruct

    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(top = 8.dp, bottom = 4.dp)) {
        Box(Modifier.fillMaxWidth().then(drag).padding(bottom = 8.dp), contentAlignment = Alignment.Center) {
            Box(Modifier.size(width = 40.dp, height = 4.dp).clip(CircleShape).background(Color(0xFFD5DAE0)))
        }
        Row(Modifier.fillMaxWidth().then(drag), verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f).padding(top = 2.dp)) {
                Text("Timed message", color = Ink, fontSize = 19.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(2.dp))
                AnimatedContent(sd, label = "timedSub", transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(120)) }) { s ->
                    Text(
                        if (s) "The message erases itself once it's been read." else "Control when this message can be read.",
                        color = Faint, fontSize = 13.sp,
                    )
                }
            }
            IconButton(onClick = onClose, modifier = Modifier.offset(x = 10.dp, y = (-6).dp)) {
                Icon(Icons.Filled.Close, "Close", tint = Ink, modifier = Modifier.size(24.dp))
            }
        }
        Spacer(Modifier.height(12.dp))
        TimedTabs(sd) { onChange(state.copy(selfDestruct = it)) }
        Spacer(Modifier.height(14.dp))
        AnimatedContent(sd, label = "timedGrid", transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(140)) }) { s ->
            Column {
                Text(
                    buildAnnotatedString {
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold, letterSpacing = 0.6.sp)) {
                            append(if (s) "DISAPPEARS AFTER OPENING" else "OPENS AFTER")
                        }
                        withStyle(SpanStyle(color = Sub)) { append(if (s) "  ·  starts on first view" else "  ·  from when you send it") }
                    },
                    color = Faint, fontSize = 11.sp,
                )
                Spacer(Modifier.height(8.dp))
                if (s) BurnGrid(state, onChange) else LaterGrid(state, onChange, now) { pickingDate = true }
            }
        }
        Spacer(Modifier.height(12.dp))
        AnimatedVisibility(
            visible = state.armed,
            enter = expandVertically(spring(dampingRatio = Spring.DampingRatioLowBouncy)) + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            Column {
                TimedCard(state, who, now)
                Spacer(Modifier.height(10.dp))
            }
        }
        Text(
            if (sd) "Screenshots can't be blocked — self-destruct only removes the message itself."
            else if (who != null) "Works even if $who is offline — the timer runs on send."
            else "Works even if they're offline — the timer runs on send.",
            color = Sub, fontSize = 12.sp, textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp),
        )
    }

    if (pickingDate) PickDateTime(
        onDismiss = { pickingDate = false },
        onPicked = { at ->
            pickingDate = false
            onChange(state.copy(selfDestruct = false, laterAt = at, laterSecs = 0L))
        },
    )
}

/** The two tabs: the coloured half slides across to the one picked. */
@Composable
private fun TimedTabs(selfDestruct: Boolean, onPick: (Boolean) -> Unit) {
    BoxWithConstraints(
        Modifier.fillMaxWidth().height(50.dp).clip(RoundedCornerShape(14.dp)).background(Color(0xFFF3F5F8))
            .border(1.dp, Color(0xFFE4E8ED), RoundedCornerShape(14.dp)).padding(4.dp),
    ) {
        val half = maxWidth / 2
        val x by animateDpAsState(if (selfDestruct) half else 0.dp, spring(dampingRatio = 0.8f, stiffness = 500f), label = "tabX")
        val fill by animateColorAsState(if (selfDestruct) BurnOrange else LaterBlue, tween(220), label = "tabFill")
        Box(Modifier.offset(x = x).width(half).fillMaxHeight().clip(RoundedCornerShape(11.dp)).background(fill))
        Row(Modifier.fillMaxWidth().fillMaxHeight()) {
            TimedTab("Opens later", Icons.Outlined.Lock, !selfDestruct, Modifier.weight(1f)) { onPick(false) }
            TimedTab("Self-destruct", Icons.Outlined.Flare, selfDestruct, Modifier.weight(1f)) { onPick(true) }
        }
    }
}

@Composable
private fun TimedTab(label: String, icon: ImageVector, on: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val tint by animateColorAsState(if (on) Color.White else Sub, tween(200), label = "tabTint")
    Row(
        modifier.fillMaxHeight().clip(RoundedCornerShape(11.dp)).clickable(onClick = onClick),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = tint, modifier = Modifier.size(19.dp))
        Spacer(Modifier.width(8.dp))
        Text(label, color = tint, fontSize = 15.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.SemiBold)
    }
}

/** Opens later: seven presets and "Pick date", four to a row. */
@Composable
private fun LaterGrid(state: TimedState, onChange: (TimedState) -> Unit, now: Long, onPickDate: () -> Unit) {
    val picked = state.laterAt > 0L
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(LaterPresets.take(4), LaterPresets.drop(4)).forEachIndexed { row, items ->
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items.forEach { (label, secs) ->
                    val on = !picked && state.laterSecs == secs
                    TimedChip(label, on, Modifier.weight(1f)) {
                        onChange(state.copy(laterSecs = if (on) 0L else secs, laterAt = 0L))
                    }
                }
                if (row == 1) {
                    val at = state.laterAt
                    TimedChip(
                        if (picked) SimpleDateFormat("d MMM", Locale.getDefault()).format(Date(at * 1000)) else "Pick date",
                        picked, Modifier.weight(1f), icon = Icons.Outlined.CalendarMonth,
                    ) {
                        // A picked date is taken back like a preset; otherwise pick one.
                        if (picked && at > now) onChange(state.copy(laterAt = 0L)) else onPickDate()
                    }
                }
            }
        }
    }
}

/** Self-destruct: view once and seven times after it's opened, three to a row. */
@Composable
private fun BurnGrid(state: TimedState, onChange: (TimedState) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        BurnPresets.forEach { row ->
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { secs ->
                    val on = state.burnAfter == secs
                    TimedChip(
                        if (secs == 86_400L) "24 hours" else burnShort(secs), on, Modifier.weight(1f),
                        sub = if (secs == BURN_VIEW_ONCE) "gone after reading" else null,
                    ) { onChange(state.copy(burnAfter = if (on) 0L else secs)) }
                }
            }
        }
    }
}

@Composable
private fun TimedChip(
    label: String,
    on: Boolean,
    modifier: Modifier,
    sub: String? = null,
    icon: ImageVector? = null,
    onClick: () -> Unit,
) {
    val fill by animateColorAsState(if (on) ChipPicked else Color.White, tween(160), label = "chipFill")
    val ink by animateColorAsState(if (on) Color.White else Ink, tween(160), label = "chipInk")
    val shape = RoundedCornerShape(12.dp)
    Column(
        modifier.fillMaxHeight().heightIn(min = 46.dp).clip(shape).background(fill)
            .border(1.dp, if (on) ChipPicked else ChipEdge, shape)
            .clickable(onClick = onClick).padding(horizontal = 2.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) {
                Icon(icon, null, tint = ink, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(4.dp))
            }
            Text(
                label, color = ink, fontSize = if (icon != null) 13.sp else 14.sp,
                fontWeight = if (on) FontWeight.Bold else FontWeight.Medium, maxLines = 1, softWrap = false,
            )
        }
        if (sub != null) Text(sub, color = if (on) Color.White.copy(alpha = 0.75f) else Faint, fontSize = 10.sp, maxLines = 1)
    }
}

/** What the choice means, in words: when it opens, or when it goes. */
@Composable
private fun TimedCard(state: TimedState, who: String?, now: Long) {
    val sd = state.selfDestruct
    val title: String
    val body: String
    if (sd) {
        val once = state.burnAfter == BURN_VIEW_ONCE
        title = if (once) "Disappears after one view" else "Disappears ${burnLong(state.burnAfter)} after opening"
        body = when {
            once && who != null -> "$who can see it once — it's gone when they leave the chat."
            once -> "Each person can see it once — it's gone when they leave the chat."
            who != null -> "The countdown starts the moment $who opens it — not when you send it."
            else -> "Each person's countdown starts when they open it — not when you send it."
        }
    } else {
        title = "Opens ${opensLabel(state.revealAt(now), now)}"
        body = "${who ?: "Everyone"} sees a locked placeholder with a countdown until then."
    }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(if (sd) BurnTint else LaterTint)
            .animateContentSize().padding(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            Modifier.size(34.dp).clip(RoundedCornerShape(9.dp)).background(if (sd) BurnOrange else LaterBlue),
            contentAlignment = Alignment.Center,
        ) { Icon(if (sd) Icons.Outlined.Flare else Icons.Outlined.Lock, null, tint = Color.White, modifier = Modifier.size(19.dp)) }
        Spacer(Modifier.width(12.dp))
        Column {
            Text(title, color = Ink, fontSize = 15.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(2.dp))
            Text(body, color = Body, fontSize = 13.sp, lineHeight = 17.sp)
        }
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

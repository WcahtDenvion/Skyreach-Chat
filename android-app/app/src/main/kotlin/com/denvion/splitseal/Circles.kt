package com.denvion.splitseal

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Campaign
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/*
 * Circles: a row across the top of a group chat, for a company's group (owner 2026-12-19).
 *
 *   Chat           everything, as before; a post to a circle shows here too, as a marked card
 *   Announcements  posts from the group's admins ([SEC_ANN])
 *   Upcoming       posts set to open later: a card that counts down, until the post opens
 *   Pinned         the chat's pinned messages
 *   Files          the chat's folder (ChatFiles.kt)
 *   Daily, HR…     circles the admins add ([GroupCircle], Groups.kt), and "+" for a new one
 *
 * Only admins post in Announcements, Upcoming and the added circles; everyone can react and
 * reply privately. On the wire a post carries its circle in the group envelope (Groups.kt "s").
 */

/** The circles that are not a section a post can carry. */
internal const val CIRCLE_CHAT = "chat"
internal const val CIRCLE_PINS = "pins"
internal const val CIRCLE_FILES = "files"

/** How long an Upcoming notice stays in Upcoming after its time if its post never comes. */
internal const val SOON_GRACE_SECS = 6 * 3600L

/** A post's key: ties an Upcoming notice to the post it is for. */
internal fun newPostKey(): String = newGroupId().take(16)

/** The name of the circle a post is for ([section]), or "" for an ordinary message. */
internal fun circleName(section: String, g: Group?): String = when (section) {
    "", SEC_SOON -> ""
    SEC_ANN -> "Announcement"
    else -> g?.circles?.firstOrNull { it.id == section }?.name.orEmpty()
}

/** What an Upcoming notice says to a build from before circles, which shows it as a message. */
internal fun soonNoticeText(section: String, g: Group?, at: Long, now: Long): String {
    val whenText = opensLabel(at, now)
    return if (section == SEC_ANN) "📢 An announcement opens $whenText"
    else "🔔 A post in ${circleName(section, g).ifBlank { "the group" }} opens $whenText"
}

/** "in 2d 3h", "in 4h 10m", "in 12 min", "in 40 sec". */
internal fun circleCountdown(secs: Long): String {
    val s = secs.coerceAtLeast(0)
    return when {
        s >= 86_400 -> "in ${s / 86_400}d ${(s % 86_400) / 3600}h"
        s >= 3600 -> "in ${s / 3600}h ${(s % 3600) / 60}m"
        s >= 60 -> "in ${s / 60} min"
        else -> "in $s sec"
    }
}

/** One circle in the row. [custom]: an admin added it (it can be renamed or removed). */
internal data class CircleItem(
    val id: String, val label: String, val icon: ImageVector?, val unread: Int = 0, val custom: Boolean = false,
)

/** The circles a group shows, in order. */
internal fun circleItems(g: Group, unread: (String) -> Int): List<CircleItem> =
    listOf(
        CircleItem(CIRCLE_CHAT, "Chat", Icons.Outlined.ChatBubbleOutline),
        CircleItem(SEC_ANN, "Announcements", Icons.Outlined.Campaign, unread(SEC_ANN)),
        CircleItem(SEC_SOON, "Upcoming", Icons.Outlined.Schedule, unread(SEC_SOON)),
        CircleItem(CIRCLE_PINS, "Pinned", Icons.Outlined.PushPin),
        CircleItem(CIRCLE_FILES, "Files", Icons.Outlined.Folder),
    ) + g.circles.map { CircleItem(it.id, it.name, null, unread(it.id), custom = true) }

@Composable
internal fun CirclesRow(
    items: List<CircleItem>,
    selected: String,
    canAdd: Boolean,
    onPick: (String) -> Unit,
    /** Press and hold an added circle (admins): rename or remove it. */
    onHold: (String) -> Unit,
    onAdd: () -> Unit,
) {
    LazyRow(
        Modifier.fillMaxWidth().background(Color.White),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        items(items, key = { it.id }) { c ->
            CircleButton(c.label, c.icon, c.id == selected, c.unread, onTap = { onPick(c.id) }, onHold = if (c.custom && canAdd) ({ onHold(c.id) }) else null)
        }
        if (canAdd && items.count { it.custom } < GROUP_MAX_CIRCLES) item(key = "+") {
            CircleButton("New", Icons.Outlined.Add, false, 0, onTap = onAdd, onHold = null, faint = true)
        }
    }
}

@Composable
private fun CircleButton(
    label: String, icon: ImageVector?, selected: Boolean, unread: Int,
    onTap: () -> Unit, onHold: (() -> Unit)?, faint: Boolean = false,
) {
    // The chat redraws every second (its countdowns): the press must outlive that, so it reads the
    // newest actions rather than starting over with each (a hold was cut short).
    val tap by rememberUpdatedState(onTap)
    val hold by rememberUpdatedState(onHold)
    val holdable = onHold != null
    Column(
        // as wide as its name ("Announcements"), never narrower than the circle
        Modifier.widthIn(min = 62.dp).clip(RoundedCornerShape(10.dp))
            .pointerInput(holdable) { detectTapGestures(onTap = { tap() }, onLongPress = if (holdable) ({ hold?.invoke() }) else null) }
            .padding(vertical = 2.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.size(50.dp)) {
            Box(
                Modifier.size(46.dp).align(Alignment.Center).clip(CircleShape)
                    .background(if (selected) Blue else Color(0xFFF1F4F7))
                    .then(if (faint) Modifier.border(1.dp, Hair, CircleShape) else Modifier),
                contentAlignment = Alignment.Center,
            ) {
                val tint = if (selected) Color.White else if (faint) Sub else Ink
                if (icon != null) Icon(icon, label, tint = tint, modifier = Modifier.size(22.dp))
                else Text(label.take(1).uppercase(), color = tint, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            }
            if (unread > 0) {
                Box(
                    Modifier.align(Alignment.TopEnd).defaultMinSize(minWidth = 18.dp, minHeight = 18.dp)
                        .clip(CircleShape).background(Color.White).padding(2.dp)
                        .clip(CircleShape).background(Color(0xFFE0403A)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        if (unread > 9) "9+" else "$unread", color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                }
            }
        }
        Spacer(Modifier.height(3.dp))
        Text(
            label, color = if (selected) Blue else Sub, fontSize = 11.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
        )
    }
}

/** The line at the top of a post to a circle, in the chat: "📢 ANNOUNCEMENT", "DAILY". */
@Composable
internal fun PostTag(name: String, announcement: Boolean) {
    Row(Modifier.padding(bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(if (announcement) Icons.Outlined.Campaign else Icons.Outlined.ChatBubbleOutline, null, tint = Blue, modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(4.dp))
        Text(name.uppercase(), color = Blue, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.6.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/**
 * A post that opens later: who it is from and in which circle, when it opens, and how long until
 * then. [preview]: my own post's words (I wrote them); a post someone else wrote stays unseen.
 */
@Composable
internal fun UpcomingCard(from: String, circle: String, opensAt: Long, now: Long, preview: String = "") {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp).clip(RoundedCornerShape(14.dp)).background(Color.White)
            .border(1.dp, Blue.copy(alpha = 0.25f), RoundedCornerShape(14.dp)).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(40.dp).clip(CircleShape).background(Blue.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
            Icon(Icons.Outlined.Schedule, null, tint = Blue, modifier = Modifier.size(22.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                listOf(circle.ifBlank { "Post" }, from).filter { it.isNotBlank() }.joinToString(" · "),
                color = Sub, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Text("Opens " + opensLabel(opensAt, now), color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            if (preview.isNotBlank()) Text(preview, color = Ink, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(
                if (opensAt > now) circleCountdown(opensAt - now) else "Opening…",
                color = Blue, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

/** What a circle shows when there is nothing in it yet. */
@Composable
internal fun CircleEmpty(circle: String, name: String, admin: Boolean) {
    val (icon, title, line) = when (circle) {
        SEC_ANN -> Triple(Icons.Outlined.Campaign, "No announcements yet", if (admin) "Write one below: everyone in the group gets it." else "Announcements from the group's admins gather here.")
        SEC_SOON -> Triple(Icons.Outlined.Schedule, "Nothing coming up", if (admin) "Write an announcement and choose when it opens." else "Announcements set for later show here until they open.")
        CIRCLE_PINS -> Triple(Icons.Outlined.PushPin, "No pinned messages", "Press and hold a message in Chat to pin it.")
        else -> Triple(Icons.Outlined.ChatBubbleOutline, "Nothing in $name yet", if (admin) "Posts you write here gather in $name." else "Posts from the group's admins gather here.")
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 48.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(64.dp).clip(CircleShape).background(Color.White), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = Blue, modifier = Modifier.size(30.dp))
        }
        Spacer(Modifier.height(12.dp))
        Text(title, color = Ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
        Spacer(Modifier.height(4.dp))
        Text(line, color = Sub, fontSize = 13.sp, textAlign = TextAlign.Center)
    }
}

/** In place of the message box where I can't post: why, in one line. */
@Composable
internal fun CircleReadOnlyBar(text: String) {
    Text(
        text, color = Sub, fontSize = 13.sp, textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().background(Color.White).padding(horizontal = 28.dp, vertical = 16.dp),
    )
}

/** Name a new circle, or rename one. */
@Composable
internal fun CircleNameDialog(title: String, initial: String, onSave: (String) -> Unit, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf(initial) }
    val clean = cleanGroupText(name, GROUP_CIRCLE_NAME_MAX)
    val field = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { field.requestFocus() } } // the keyboard up, ready for the name
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color.White,
        title = { Text(title, color = Ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold) },
        text = {
            Column {
                Text("Its posts gather in a circle at the top of the chat. Only admins post there.", color = Sub, fontSize = 13.sp)
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    name, { name = it.take(GROUP_CIRCLE_NAME_MAX) }, singleLine = true,
                    placeholder = { Text("Daily, HR, Sales…", color = Sub) },
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words),
                    modifier = Modifier.fillMaxWidth().focusRequester(field),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(clean) }, enabled = clean.isNotBlank()) { Text("Save", color = if (clean.isNotBlank()) Blue else Sub, fontWeight = FontWeight.SemiBold) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel", color = Sub) } },
    )
}

/** An added circle, held: rename it or remove it (its posts stay in Chat). */
@Composable
internal fun CircleMenuDialog(name: String, onRename: () -> Unit, onRemove: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color.White,
        title = { Text(name, color = Ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold) },
        text = {
            Column {
                Text(
                    "Rename", color = Ink, fontSize = 16.sp,
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).pointerInput(Unit) { detectTapGestures { onRename() } }.padding(vertical = 12.dp),
                )
                Text(
                    "Remove circle", color = Color(0xFFE0403A), fontSize = 16.sp,
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).pointerInput(Unit) { detectTapGestures { onRemove() } }.padding(vertical = 12.dp),
                )
                Text("Its posts stay in Chat.", color = Sub, fontSize = 13.sp)
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel", color = Sub) } },
    )
}

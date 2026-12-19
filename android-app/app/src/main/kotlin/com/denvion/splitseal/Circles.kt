package com.denvion.splitseal

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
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
 *
 * The admins press and hold any circle to change it (owner 2026-12-19): the company's own picture,
 * a name ("Announcements" -> "Company news"), and Hide for a built-in one they don't use (never
 * Chat; Group info brings it back) or Remove for one they added. Everyone sees the change.
 */

/** How long an Upcoming notice stays in Upcoming after its time if its post never comes. */
internal const val SOON_GRACE_SECS = 6 * 3600L

/** A post's key: ties an Upcoming notice to the post it is for. */
internal fun newPostKey(): String = newGroupId().take(16)

/** A built-in circle's own name. */
internal fun builtinCircleLabel(id: String): String = when (id) {
    CIRCLE_CHAT -> "Chat"
    SEC_ANN -> "Announcements"
    SEC_SOON -> "Upcoming"
    CIRCLE_PINS -> "Pinned"
    CIRCLE_FILES -> "Files"
    else -> ""
}

/** A built-in circle's own icon (an added one shows its first letter). */
internal fun builtinCircleIcon(id: String): ImageVector? = when (id) {
    CIRCLE_CHAT -> Icons.Outlined.ChatBubbleOutline
    SEC_ANN -> Icons.Outlined.Campaign
    SEC_SOON -> Icons.Outlined.Schedule
    CIRCLE_PINS -> Icons.Outlined.PushPin
    CIRCLE_FILES -> Icons.Outlined.Folder
    else -> null
}

/** A circle's name in the row: the admins' name for it, or a built-in one's own. */
internal fun circleLabel(id: String, g: Group?): String =
    g?.circle(id)?.name?.takeIf { it.isNotBlank() } ?: builtinCircleLabel(id)

/** The admins renamed Announcements (its posts then go by that name, not "announcement"). */
private fun annRenamed(g: Group?) = g?.circle(SEC_ANN)?.name?.isNotBlank() == true

/** The name of the circle a post is for ([section]), or "" for an ordinary message. */
internal fun circleName(section: String, g: Group?): String = when (section) {
    "", SEC_SOON -> ""
    SEC_ANN -> if (annRenamed(g)) circleLabel(SEC_ANN, g) else "Announcement"
    else -> g?.circle(section)?.name.orEmpty()
}

/** What an Upcoming notice says to a build from before circles, which shows it as a message. */
internal fun soonNoticeText(section: String, g: Group?, at: Long, now: Long): String {
    val whenText = opensLabel(at, now)
    return if (section == SEC_ANN && !annRenamed(g)) "📢 An announcement opens $whenText"
    else "🔔 A post in ${circleName(section, g).ifBlank { "the group" }} opens $whenText"
}

private val circlePhotoCache = android.util.LruCache<String, ImageBitmap>(32)

/** A circle's picture on this phone ([hash] of group [groupId]), or null. */
internal fun circlePhotoBitmap(ctx: android.content.Context, groupId: String, hash: String): ImageBitmap? {
    if (groupId.isBlank() || hash.isBlank()) return null
    circlePhotoCache.get("$groupId-$hash")?.let { return it }
    val f = java.io.File(groupPhotoDir(ctx), "$groupId-$hash.jpg")
    if (!f.isFile) return null
    val b = runCatching { android.graphics.BitmapFactory.decodeFile(f.path)?.asImageBitmap() }.getOrNull() ?: return null
    circlePhotoCache.put("$groupId-$hash", b)
    return b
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

/**
 * One circle in the row. [custom]: an admin added it. [photo]: its picture's hash ("" = its icon).
 */
internal data class CircleItem(
    val id: String, val label: String, val icon: ImageVector?, val unread: Int = 0, val custom: Boolean = false,
    val photo: String = "",
)

/** The circles a group shows, in order: the built-in ones its admins haven't hidden, then theirs. */
internal fun circleItems(g: Group, unread: (String) -> Int): List<CircleItem> =
    BUILTIN_CIRCLES.filter { g.circle(it)?.hidden != true }.map { id ->
        CircleItem(
            id, circleLabel(id, g), builtinCircleIcon(id),
            if (id == SEC_ANN || id == SEC_SOON) unread(id) else 0,
            photo = g.circle(id)?.photo.orEmpty(),
        )
    } + g.added.map { CircleItem(it.id, it.name, null, unread(it.id), custom = true, photo = it.photo) }

@Composable
internal fun CirclesRow(
    items: List<CircleItem>,
    selected: String,
    /** An admin: adds circles, and changes any of them. */
    canAdd: Boolean,
    /** Whose circles (their pictures are kept by group). */
    groupId: String,
    onPick: (String) -> Unit,
    /** Press and hold a circle (admins): its picture, its name, Hide or Remove. */
    onHold: (String) -> Unit,
    onAdd: () -> Unit,
) {
    val ctx = LocalContext.current
    @Suppress("UNUSED_VARIABLE") val stamp = groupPhotoStamp.intValue // a picture written: draw again
    LazyRow(
        Modifier.fillMaxWidth().background(Color.White),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        items(items, key = { it.id }) { c ->
            CircleButton(
                c.label, c.icon, c.id == selected, c.unread, onTap = { onPick(c.id) },
                onHold = if (canAdd) ({ onHold(c.id) }) else null,
                photo = circlePhotoBitmap(ctx, groupId, c.photo),
            )
        }
        if (canAdd && items.count { it.custom } < GROUP_MAX_CIRCLES) item(key = "+") {
            CircleButton("New", Icons.Outlined.Add, false, 0, onTap = onAdd, onHold = null, faint = true)
        }
    }
}

/** A circle's face: its picture, or its icon (an added one without a picture: its first letter). */
@Composable
private fun CircleFace(label: String, icon: ImageVector?, photo: ImageBitmap?, size: androidx.compose.ui.unit.Dp, bg: Color, tint: Color) {
    if (photo != null) {
        Image(photo, label, contentScale = ContentScale.Crop, modifier = Modifier.size(size).clip(CircleShape))
        return
    }
    Box(Modifier.size(size).clip(CircleShape).background(bg), contentAlignment = Alignment.Center) {
        if (icon != null) Icon(icon, label, tint = tint, modifier = Modifier.size(size * 0.48f))
        else Text(label.take(1).uppercase(), color = tint, fontSize = (size.value * 0.4f).sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun CircleButton(
    label: String, icon: ImageVector?, selected: Boolean, unread: Int,
    onTap: () -> Unit, onHold: (() -> Unit)?, faint: Boolean = false, photo: ImageBitmap? = null,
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
            if (photo != null) {
                // the company's picture: a blue ring when it is the circle shown
                Box(
                    Modifier.size(50.dp).align(Alignment.Center)
                        .then(if (selected) Modifier.border(2.dp, Blue, CircleShape) else Modifier)
                        .padding(if (selected) 4.dp else 2.dp),
                ) { CircleFace(label, icon, photo, if (selected) 42.dp else 46.dp, Color.Transparent, Ink) }
            } else Box(
                Modifier.size(46.dp).align(Alignment.Center).clip(CircleShape)
                    .then(if (faint) Modifier.border(1.dp, Hair, CircleShape) else Modifier),
                contentAlignment = Alignment.Center,
            ) {
                CircleFace(
                    label, icon, null, 46.dp, if (selected) Blue else Color(0xFFF1F4F7),
                    if (selected) Color.White else if (faint) Sub else Ink,
                )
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

/** What a circle shows when there is nothing in it yet. [name]: its name in the row. */
@Composable
internal fun CircleEmpty(circle: String, name: String, admin: Boolean) {
    val (icon, title, line) = when {
        circle == SEC_ANN && name != builtinCircleLabel(SEC_ANN) -> Triple(Icons.Outlined.Campaign, "Nothing in $name yet", if (admin) "Write one below: everyone in the group gets it." else "Posts from the group's admins gather here.")
        circle == SEC_ANN -> Triple(Icons.Outlined.Campaign, "No announcements yet", if (admin) "Write one below: everyone in the group gets it." else "Announcements from the group's admins gather here.")
        circle == SEC_SOON -> Triple(Icons.Outlined.Schedule, "Nothing coming up", if (admin) "Write an announcement and choose when it opens." else "Announcements set for later show here until they open.")
        circle == CIRCLE_PINS -> Triple(Icons.Outlined.PushPin, "No pinned messages", "Press and hold a message in Chat to pin it.")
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

/**
 * A new circle, or an admin's change to one (press and hold it): the company's own picture, its
 * name, and Hide (a built-in one but Chat) or Remove (one they added). [defaultName]: a built-in
 * circle's own name (blank name = that); "" for an added one. [icon]: its face without a picture.
 * [photo]: the picture it has now. [onSave] gets the name, a new picture (or null), and whether
 * the picture was taken off.
 */
@Composable
internal fun CircleEditDialog(
    title: String,
    initialName: String,
    defaultName: String,
    icon: ImageVector?,
    photo: ImageBitmap?,
    canHide: Boolean,
    canRemove: Boolean,
    onSave: (name: String, newPhoto: ByteArray?, photoRemoved: Boolean) -> Unit,
    onHide: () -> Unit,
    onRemove: () -> Unit,
    onDismiss: () -> Unit,
) {
    val ctx = LocalContext.current
    var name by remember { mutableStateOf(initialName) }
    var picked by remember { mutableStateOf<ByteArray?>(null) }
    var pickedBitmap by remember { mutableStateOf<ImageBitmap?>(null) }
    var removed by remember { mutableStateOf(false) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            val b = circlePhotoFrom(ctx, uri)
            val bmp = b?.let { runCatching { android.graphics.BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() }.getOrNull() }
            if (b != null && bmp != null) { picked = b; pickedBitmap = bmp; removed = false }
            else android.widget.Toast.makeText(ctx, "That picture can't be used", android.widget.Toast.LENGTH_SHORT).show()
        }
    }
    fun choose() = runCatching { pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
    val clean = cleanGroupText(name, GROUP_CIRCLE_NAME_MAX)
    val canSave = clean.isNotBlank() || defaultName.isNotBlank()
    val shown = pickedBitmap ?: if (removed) null else photo
    val field = remember { FocusRequester() }
    // a new circle: the keyboard up, ready for its name
    if (initialName.isBlank() && defaultName.isBlank()) LaunchedEffect(Unit) { runCatching { field.requestFocus() } }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color.White,
        title = { Text(title, color = Ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                // its picture: tap to choose one
                Box(Modifier.size(84.dp).clip(CircleShape).clickable(onClickLabel = "Choose picture") { choose() }) {
                    CircleFace(clean.ifBlank { defaultName.ifBlank { "?" } }, icon, shown, 84.dp, Color(0xFFF1F4F7), Ink)
                }
                Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = { choose() }) {
                        Icon(Icons.Outlined.PhotoLibrary, null, tint = Blue, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (shown == null) "Choose picture" else "Change", color = Blue)
                    }
                    if (shown != null) TextButton(onClick = { picked = null; pickedBitmap = null; removed = true }) {
                        Text("Remove picture", color = Sub)
                    }
                }
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    name, { name = it.take(GROUP_CIRCLE_NAME_MAX) }, singleLine = true,
                    label = { Text("Name") },
                    placeholder = { Text(defaultName.ifBlank { "Daily, HR, Sales…" }, color = Sub) },
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words),
                    modifier = Modifier.fillMaxWidth().focusRequester(field),
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    if (canRemove || defaultName.isBlank()) "Its posts gather in this circle at the top of the chat. Only admins post there."
                    else "Everyone in the group sees the new name and picture.",
                    color = Sub, fontSize = 13.sp, modifier = Modifier.fillMaxWidth(),
                )
                if (canHide || canRemove) {
                    Spacer(Modifier.height(10.dp))
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                            .clickable { if (canRemove) onRemove() else onHide() }
                            .padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val tint = if (canRemove) Color(0xFFE0403A) else Ink
                        Icon(if (canRemove) Icons.Outlined.Delete else Icons.Outlined.VisibilityOff, null, tint = tint, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Text(if (canRemove) "Remove circle" else "Hide this circle", color = tint, fontSize = 15.sp)
                            Text(
                                if (canRemove) "Its posts stay in Chat." else "It goes from the row for everyone. Group info brings it back.",
                                color = Sub, fontSize = 12.sp,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(clean, picked, removed && picked == null) }, enabled = canSave) {
                Text("Save", color = if (canSave) Blue else Sub, fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel", color = Sub) } },
    )
}

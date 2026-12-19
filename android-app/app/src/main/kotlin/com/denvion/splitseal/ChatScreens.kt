package com.denvion.splitseal

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.automirrored.filled.CallMade
import androidx.compose.material.icons.automirrored.filled.CallMissed
import androidx.compose.material.icons.automirrored.filled.CallMissedOutgoing
import androidx.compose.material.icons.automirrored.filled.CallReceived
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.haze
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/*
 * The chat list, the "New chat" sheet and the group screens (picking members, naming the group,
 * group info). Groups themselves: Groups.kt.
 */

private val SheetBg = Color(0xFFF2F3F5)
private val FieldBg = Color(0xFFEFF1F4)
private val ChipLine = Color(0xFFD5DAE0)
private val ChipOn = Color(0xFFDCEEFD)
private val Danger = Color(0xFFE0403A)
private val StarGold = Color(0xFFF5B400)

/** "9:41 AM" today, "Yesterday", "Mon" within the week, then "4/12/26". */
internal fun chatTime(ts: Long): String {
    if (ts <= 0L) return ""
    val today = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis
    val day = 86_400_000L
    return when {
        ts >= today -> SimpleDateFormat("h:mm a", Locale.US).format(Date(ts))
        ts >= today - day -> "Yesterday"
        ts >= today - 6 * day -> SimpleDateFormat("EEE", Locale.US).format(Date(ts))
        else -> SimpleDateFormat("d/M/yy", Locale.US).format(Date(ts))
    }
}

/** What a contact row says under the name. */
internal fun contactLine(c: Contact): String = when {
    c.phone.isNotBlank() -> c.phone
    c.address.isNotBlank() -> c.address.take(14) + "…"
    else -> "SoonLoop"
}

/** Decoded group pictures, by file and when it was written: a list of chats draws them often. */
private val groupPhotoCache = android.util.LruCache<String, ImageBitmap>(48)

/** The group's picture on this phone (Groups.kt), or null. */
internal fun groupPhotoBitmap(ctx: android.content.Context, groupId: String): ImageBitmap? {
    val f = java.io.File(groupPhotoDir(ctx), "$groupId.jpg")
    if (groupId.isBlank() || !f.isFile) return null
    val key = "$groupId@${f.lastModified()}@${f.length()}"
    groupPhotoCache.get(key)?.let { return it }
    val b = runCatching { android.graphics.BitmapFactory.decodeFile(f.path)?.asImageBitmap() }.getOrNull() ?: return null
    groupPhotoCache.put(key, b)
    return b
}

/** A group's picture ([groupId]'s, or [picked] while one is being chosen), else its icon. */
@Composable
internal fun GroupAvatar(name: String, size: Dp, groupId: String = "", picked: ImageBitmap? = null) {
    val ctx = LocalContext.current
    @Suppress("UNUSED_VARIABLE") val stamp = groupPhotoStamp.intValue // a picture written: draw again
    val photo = picked ?: groupPhotoBitmap(ctx, groupId)
    if (photo != null) {
        Image(photo, name, contentScale = ContentScale.Crop, modifier = Modifier.size(size).clip(CircleShape))
        return
    }
    Box(
        Modifier.size(size).background(avatarColor(name).copy(alpha = 0.16f), CircleShape),
        contentAlignment = Alignment.Center,
    ) { Icon(Icons.Filled.Groups, null, tint = avatarColor(name), modifier = Modifier.size(size * 0.56f)) }
}

@Composable
private fun CircleButton(icon: ImageVector, label: String, filled: Boolean = false, onClick: () -> Unit) {
    Box(
        Modifier.size(44.dp).clip(CircleShape)
            .background(if (filled) Blue else Color(0xFFF1F3F5))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, label, tint = if (filled) Color.White else Ink, modifier = Modifier.size(if (filled) 28.dp else 22.dp))
    }
}

@Composable
internal fun SearchField(
    query: String,
    onQuery: (String) -> Unit,
    hint: String,
    modifier: Modifier = Modifier,
    bg: Color = FieldBg,
    /** The box has the cursor (and so the keyboard) or not. */
    onFocus: (Boolean) -> Unit = {},
) {
    val focus = LocalFocusManager.current
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(bg)
            .padding(horizontal = 14.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Filled.Search, null, tint = Sub, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(10.dp))
        Box(Modifier.weight(1f)) {
            if (query.isEmpty()) Text(hint, color = Sub, fontSize = 16.sp, maxLines = 1)
            BasicTextField(
                value = query,
                onValueChange = onQuery,
                singleLine = true,
                textStyle = TextStyle(color = Ink, fontSize = 16.sp),
                cursorBrush = Brush.verticalGradient(listOf(Blue, Blue)),
                // The keyboard's own key (search, or the tick on a hardware keyboard's bar) puts it away.
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }, onDone = { focus.clearFocus() }),
                modifier = Modifier.fillMaxWidth().onFocusChanged { onFocus(it.isFocused) },
            )
        }
        if (query.isNotEmpty()) {
            Icon(
                Icons.Filled.Close, "Clear", tint = Sub,
                modifier = Modifier.size(18.dp).clip(CircleShape).clickable { onQuery("") },
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ListChip(label: String, on: Boolean, onLongClick: (() -> Unit)? = null, onClick: () -> Unit) {
    Box(
        Modifier.clip(RoundedCornerShape(18.dp))
            .background(if (on) ChipOn else Color.White)
            .border(1.dp, if (on) ChipOn else ChipLine, RoundedCornerShape(18.dp))
            .combinedClickable(onLongClick = onLongClick, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Text(
            label, color = if (on) Blue else Color(0xFF3B4650), fontSize = 15.sp,
            fontWeight = if (on) FontWeight.SemiBold else FontWeight.Medium,
        )
    }
}

private enum class ListFilter(val label: String) { ALL("All"), UNREAD("Unread"), FAVOURITES("Favourites"), GROUPS("Groups") }

/**
 * One of my own lists on the chat list's top row, after Groups (owner: "not just groups", for
 * large organizations: "Sales team", "Head office" and so on). A name and the chats in it:
 * transcript keys, a person's identity or "g:<id>" for a group. Kept only on this phone, as
 * favourites are.
 */
internal data class CustomList(val id: String, val name: String, val keys: Set<String>)

/**
 * The home screen. Chats: every conversation and group, newest first, with filters along the
 * top; the "+" opens New chat. Contacts lists the people saved; Calls, the calls made and missed
 * (Calls.kt), then the contacts to call.
 */
@Composable
internal fun ChatListScreen(
    chats: List<Chat>,
    contacts: List<Contact>,
    tab: Int,
    onTab: (Int) -> Unit,
    onOpen: (Chat) -> Unit,
    onNewChat: () -> Unit,
    onNewGroup: () -> Unit,
    onDeleteChat: (Chat) -> Unit,
    onDeleteContact: (Chat) -> Unit,
    /** A saved person on the contact screen, to change (press and hold them: Edit contact). */
    onEditContact: (Chat) -> Unit = {},
    onFavourite: (Chat, Boolean) -> Unit,
    onReadAll: () -> Unit,
    onGoLive: () -> Unit,
    onWatchLive: (LiveInvite) -> Unit,
    onLiveNow: () -> Unit,
    /** My own lists (CustomList), and saving them all when one is made, changed or deleted. */
    lists: List<CustomList> = emptyList(),
    onSaveLists: (List<CustomList>) -> Unit = {},
    /** The group pinned to the tab bar (its id, or ""), and pinning (true) or unpinning a group. */
    pinnedGroup: String = "",
    onPin: (Chat, Boolean) -> Unit = { _, _ -> },
    /** The call history (Calls tab), ringing someone (their identity; video or not), and tidying it. */
    calls: List<CallEntry> = emptyList(),
    onCall: (String, Boolean) -> Unit = { _, _ -> },
    onDeleteCall: (CallEntry) -> Unit = {},
    onClearCalls: () -> Unit = {},
    /** A new phone (no chats, no contacts): restore a backup (Backup.kt). */
    onRestoreBackup: () -> Unit = {},
    /** My name: my picture by the title, with my status (tap it to pick one; Presence.kt). */
    myName: String = "",
) {
    SystemBars(Color.White, darkIcons = true)
    var statusSheet by remember { mutableStateOf(false) }
    if (statusSheet) StatusSheet(myName) { statusSheet = false }
    var filter by remember { mutableStateOf(ListFilter.ALL) }
    // One of my own lists, when that is the chosen filter (then [filter] is ALL).
    var listId by remember { mutableStateOf<String?>(null) }
    val custom = lists.firstOrNull { it.id == listId }
    // The list being made (id "") or changed: its screen covers the chat list.
    var editing by remember { mutableStateOf<CustomList?>(null) }
    // The filters scroll sideways; a list just made is at the end, so the row slides to show it.
    val chipScroll = rememberScrollState()
    var revealNew by remember { mutableStateOf(false) }
    LaunchedEffect(revealNew) {
        if (!revealNew) return@LaunchedEffect
        // Follow the row's end for a moment: the new chip is laid out a frame or two later (more
        // on a slow phone), and the row only grows then.
        kotlinx.coroutines.withTimeoutOrNull(1200) {
            androidx.compose.runtime.snapshotFlow { chipScroll.maxValue }.collect { chipScroll.animateScrollTo(it) }
        }
        revealNew = false
    }
    var query by remember { mutableStateOf("") }
    var menu by remember { mutableStateOf(false) }
    var pressed by remember { mutableStateOf<Chat?>(null) }
    var confirm by remember { mutableStateOf<Chat?>(null) }
    /** A call in the history, pressed and held: remove it. */
    var pressedCall by remember { mutableStateOf<CallEntry?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    val lives by LiveInvites.active.collectAsState()
    val meets by MeetInvites.active.collectAsState()
    val joinCtx = androidx.compose.ui.platform.LocalContext.current
    val focus = LocalFocusManager.current
    var searching by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    // Search belongs to the tab it was typed in, and a new tab starts without the keyboard:
    // left up, it (or a hardware keyboard's floating bar) sat over the list on every tab.
    LaunchedEffect(tab) { query = ""; focus.clearFocus() }
    // Scrolling the list means reading it: the keyboard goes.
    LaunchedEffect(listState.isScrollInProgress) { if (listState.isScrollInProgress) focus.clearFocus() }
    // The phone's back steps out one thing at a time, as other messengers do: the search,
    // then a filter, then Contacts / Calls back to Chats. Only on Chats does it leave the app.
    BackHandler(enabled = searching || query.isNotEmpty() || filter != ListFilter.ALL || custom != null || tab != TAB_CHATS) {
        when {
            searching || query.isNotEmpty() -> { query = ""; focus.clearFocus() }
            tab == TAB_CHATS && (filter != ListFilter.ALL || custom != null) -> { filter = ListFilter.ALL; listId = null }
            else -> onTab(TAB_CHATS)
        }
    }

    val contactRows = contacts.sortedBy { it.name.lowercase() }.map {
        Chat(it.name, contactLine(it), "", devicePub = it.devicePub, identityPub = it.identityPub, isContact = true)
    }
    val base = when (tab) {
        TAB_CONTACTS -> contactRows
        TAB_CALLS -> contactRows
        else -> if (custom != null) chats.filter { it.identityPub in custom.keys } else when (filter) {
            ListFilter.ALL -> chats
            ListFilter.UNREAD -> chats.filter { it.unread > 0 }
            ListFilter.FAVOURITES -> chats.filter { it.fav }
            ListFilter.GROUPS -> chats.filter { it.group.isNotBlank() }
        }
    }
    val q = query.trim()
    val rows = if (q.isEmpty()) base else base.filter { it.name.contains(q, true) || it.last.contains(q, true) }
    val title = when (tab) {
        TAB_CONTACTS -> "Contacts"
        TAB_CALLS -> "Calls"
        else -> "Chats"
    }
    val hazeState = remember { HazeState() }

    Box(Modifier.fillMaxSize()) {
        // The background belongs INSIDE the hazed node: haze blurs that node's own drawing.
        Column(Modifier.fillMaxSize().background(Color.White).haze(state = hazeState, style = Glass)) {
            Row(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box {
                    CircleButton(Icons.Filled.MoreHoriz, "More") { menu = true }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(
                            text = { Text("New group") },
                            leadingIcon = { Icon(Icons.Filled.GroupAdd, null) },
                            onClick = { menu = false; onNewGroup() },
                        )
                        DropdownMenuItem(
                            text = { Text("Read all") },
                            leadingIcon = { Icon(Icons.Filled.DoneAll, null) },
                            onClick = { menu = false; onReadAll() },
                        )
                        if (tab == TAB_CALLS && calls.isNotEmpty()) DropdownMenuItem(
                            text = { Text("Clear call log") },
                            leadingIcon = { Icon(Icons.Filled.DeleteSweep, null) },
                            onClick = { menu = false; confirmClear = true },
                        )
                        DropdownMenuItem(
                            text = { Text("Settings") },
                            leadingIcon = { Icon(Icons.Filled.Settings, null) },
                            onClick = { menu = false; onTab(TAB_SETTINGS) },
                        )
                    }
                }
                Spacer(Modifier.weight(1f))
                // Squad live: stream to the friends you pick (LiveScreens.kt)
                Row(
                    Modifier.height(44.dp).clip(RoundedCornerShape(22.dp)).background(Color(0xFFF1F3F5))
                        .clickable(onClick = onGoLive).padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Filled.Videocam, null, tint = Ink, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Go live", color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                }
                Spacer(Modifier.width(10.dp))
                CircleButton(Icons.Filled.Add, "New chat", filled = true, onClick = onNewChat)
            }
            LazyColumn(
                Modifier.weight(1f),
                state = listState,
                // clear the tab bar so the last row stays tappable
                contentPadding = PaddingValues(bottom = 100.dp),
            ) {
                item {
                    // my picture with my status, then the title (as in a work chat)
                    Row(
                        Modifier.padding(start = 16.dp, top = 6.dp, bottom = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        MyStatusAvatar(myName.ifBlank { "Me" }, 40.dp) { focus.clearFocus(); statusSheet = true }
                        Spacer(Modifier.width(12.dp))
                        Text(title, color = Ink, fontSize = 34.sp, fontWeight = FontWeight.Bold)
                    }
                }
                item {
                    SearchField(
                        query, { query = it },
                        if (tab == TAB_CHATS) "Search chats" else "Search name or number",
                        Modifier.padding(horizontal = 16.dp),
                        onFocus = { searching = it },
                    )
                }
                if (tab == TAB_CHATS) item {
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(chipScroll)
                            .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // Tapping the chosen filter again goes back to All.
                        for (f in ListFilter.values()) ListChip(f.label, custom == null && filter == f) {
                            focus.clearFocus()
                            filter = if (custom == null && filter == f) ListFilter.ALL else f
                            listId = null
                        }
                        // My own lists; press and hold one to change or delete it.
                        for (l in lists) ListChip(l.name, custom?.id == l.id, onLongClick = { focus.clearFocus(); editing = l }) {
                            focus.clearFocus()
                            filter = ListFilter.ALL
                            listId = if (custom?.id == l.id) null else l.id
                        }
                        // + makes a new list: a name and the people and groups in it.
                        Box(
                            Modifier.size(40.dp).clip(CircleShape).background(Color.White)
                                .border(1.dp, ChipLine, CircleShape)
                                .clickable { focus.clearFocus(); editing = CustomList("", "", emptySet()) },
                            contentAlignment = Alignment.Center,
                        ) { Icon(Icons.Filled.Add, "New list", tint = Color(0xFF3B4650), modifier = Modifier.size(22.dp)) }
                    }
                }
                // friends live right now, and you're invited; then public lives anyone can watch
                item {
                    Column(Modifier.padding(top = 6.dp)) {
                        // Who is live: one clean row of pictures (friends, then one "public" circle),
                        // not a banner each and no second bar (owner 2026-12-05).
                        LiveStrip(
                            LiveInvites.current(lives), LiveInvites.publicNow(lives),
                            onWatch = { focus.clearFocus(); onWatchLive(it) },
                            onPublic = { focus.clearFocus(); onLiveNow() },
                            meetings = MeetInvites.joinable(meets).filter { MeetHost.current.value?.room != it.room },
                            onJoinMeeting = { inv ->
                                focus.clearFocus()
                                if (MeetHost.join(joinCtx, inv) == null) android.widget.Toast.makeText(
                                    joinCtx, "End your live or meeting first", android.widget.Toast.LENGTH_SHORT,
                                ).show()
                            },
                        )
                    }
                }
                if (tab == TAB_CALLS) {
                    // Recent calls (who, in or out, missed in red, when), then everyone to call.
                    val shownCalls = if (q.isEmpty()) calls else calls.filter { it.name.contains(q, true) }
                    if (shownCalls.isNotEmpty()) {
                        item { CallsHeading("Recent") }
                        items(shownCalls, key = { it.id }) { e ->
                            CallRow(
                                e,
                                onCall = { focus.clearFocus(); onCall(e.peer, e.video) },
                                onLongClick = { focus.clearFocus(); pressedCall = e },
                            )
                        }
                    } else if (q.isEmpty()) item {
                        Text(
                            "No calls yet. Call someone from their chat, or from the list below.",
                            color = Sub, fontSize = 14.sp,
                            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 4.dp),
                        )
                    }
                    if (rows.isNotEmpty()) {
                        item { CallsHeading("Contacts") }
                        items(rows) { c ->
                            CallContactRow(
                                c,
                                onVoice = { focus.clearFocus(); onCall(c.identityPub, false) },
                                onVideo = { focus.clearFocus(); onCall(c.identityPub, true) },
                            )
                        }
                    }
                } else items(rows) { c ->
                    // Someone on the list who is live right now shows it on their row (owner 2026-12-05).
                    val live = if (c.group.isBlank() && c.identityPub.isNotBlank()) LiveInvites.liveFrom(c.identityPub, lives) else null
                    ChatListRow(
                        c, onClick = { focus.clearFocus(); onOpen(c) }, onLongClick = { focus.clearFocus(); pressed = c },
                        live = live, onWatchLive = { focus.clearFocus(); onWatchLive(it) },
                    )
                }
                if (rows.isEmpty() && (tab != TAB_CALLS || calls.isEmpty())) item {
                    EmptyList(
                        when {
                            q.isNotEmpty() -> "Nothing matches “$q”"
                            tab != TAB_CHATS -> "No contacts yet"
                            custom != null -> "No chats in “${custom.name}” yet"
                            filter == ListFilter.UNREAD -> "No unread chats"
                            filter == ListFilter.FAVOURITES -> "No favourites yet"
                            filter == ListFilter.GROUPS -> "No groups yet"
                            else -> "No chats yet"
                        },
                        when {
                            q.isNotEmpty() -> ""
                            custom != null && tab == TAB_CHATS -> "Add the people and groups this list is for."
                            filter == ListFilter.FAVOURITES && tab == TAB_CHATS -> "Press and hold a chat to add it."
                            else -> "Tap + to message someone or start a group."
                        },
                        action = when {
                            tab != TAB_CHATS || q.isNotEmpty() -> null
                            custom != null -> "Add chats" to { editing = custom }
                            filter == ListFilter.GROUPS -> "New group" to onNewGroup
                            // nothing here yet: maybe this is a new phone
                            filter == ListFilter.ALL && chats.isEmpty() && contacts.isEmpty() -> "Restore from a backup" to onRestoreBackup
                            else -> null
                        },
                    )
                }
            }
        }
        Box(Modifier.align(Alignment.BottomCenter)) {
            BottomBar(hazeState, tab, onTab, chatBadge = chats.sumOf { it.unread })
        }
        // Making or changing one of my lists: over the whole screen, bottom bar included.
        editing?.let { l ->
            EditListScreen(
                l, chats, contacts,
                onBack = { editing = null },
                onSave = { saved ->
                    val made = if (saved.id.isEmpty()) saved.copy(id = "l" + System.currentTimeMillis().toString(36)) else saved
                    if (saved.id.isEmpty()) revealNew = true
                    onSaveLists(if (lists.any { it.id == made.id }) lists.map { if (it.id == made.id) made else it } else lists + made)
                    // the list just made or changed is the one shown
                    filter = ListFilter.ALL
                    listId = made.id
                    editing = null
                },
                onDelete = if (l.id.isEmpty()) null else ({
                    onSaveLists(lists.filter { it.id != l.id })
                    if (listId == l.id) listId = null
                    editing = null
                }),
            )
        }
    }

    pressedCall?.let { e ->
        AlertDialog(
            onDismissRequest = { pressedCall = null },
            title = { Text(e.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            text = {
                Column {
                    MenuLine("Voice call", Icons.Filled.Call, Ink) { onCall(e.peer, false); pressedCall = null }
                    MenuLine("Video call", Icons.Filled.Videocam, Ink) { onCall(e.peer, true); pressedCall = null }
                    MenuLine("Remove from call log", Icons.Filled.Delete, Danger) { onDeleteCall(e); pressedCall = null }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { pressedCall = null }) { Text("Cancel", color = Sub) } },
        )
    }
    if (confirmClear) AlertDialog(
        onDismissRequest = { confirmClear = false },
        title = { Text("Clear call log?") },
        text = { Text("Every call is removed from this phone's list. Nothing else changes.") },
        confirmButton = {
            TextButton(onClick = { confirmClear = false; onClearCalls() }) {
                Text("Clear", color = Danger, fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel", color = Sub) } },
    )

    pressed?.let { c ->
        val inChats = tab == TAB_CHATS
        val real = c.isContact || c.group.isNotBlank()
        AlertDialog(
            onDismissRequest = { pressed = null },
            title = { Text(c.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            text = {
                Column {
                    if (inChats && real) {
                        MenuLine(
                            if (c.fav) "Remove from favourites" else "Add to favourites",
                            if (c.fav) Icons.Filled.StarOutline else Icons.Filled.Star, Ink,
                        ) { onFavourite(c, !c.fav); pressed = null }
                    }
                    // One group on the tab bar, between Chats and Settings: pinning another replaces it.
                    if (inChats && c.group.isNotBlank()) {
                        val pinned = pinnedGroup == c.group
                        MenuLine(if (pinned) "Unpin from bottom bar" else "Pin to bottom bar", Icons.Filled.PushPin, Ink) {
                            onPin(c, !pinned); pressed = null
                        }
                    }
                    // A saved person (not a group): their contact screen, to change their name, number or code.
                    if (c.isContact && c.group.isBlank()) {
                        MenuLine("Edit contact", Icons.Filled.Edit, Ink) { pressed = null; onEditContact(c) }
                    }
                    MenuLine(
                        when {
                            c.group.isNotBlank() -> "Leave and delete group"
                            !inChats && c.isContact -> "Delete contact"
                            else -> "Delete chat"
                        },
                        Icons.Filled.Delete, Danger,
                    ) { confirm = c; pressed = null }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { pressed = null }) { Text("Cancel", color = Sub) } },
        )
    }
    confirm?.let { c ->
        val inChats = tab == TAB_CHATS
        val group = c.group.isNotBlank()
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(if (group) "Leave “${c.name}”?" else if (!inChats && c.isContact) "Delete contact" else "Delete chat") },
            text = {
                Text(
                    when {
                        group -> "You'll stop getting its messages, and the chat is removed from this phone."
                        !inChats && c.isContact -> "Delete ${c.name} from your contacts? Your chat with them is removed from this phone too."
                        else -> "Delete your chat with ${c.name}? The messages are removed from this phone."
                    },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    if (c.isContact && !inChats) onDeleteContact(c) else if (c.isContact || group) onDeleteChat(c) else onDeleteContact(c)
                    confirm = null
                }) { Text(if (group) "Leave" else "Delete", color = Danger, fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel", color = Sub) } },
        )
    }
}

@Composable
private fun MenuLine(label: String, icon: ImageVector, tint: Color, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = tint, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(14.dp))
        Text(label, color = tint, fontSize = 16.sp)
    }
}

@Composable
private fun EmptyList(title: String, sub: String, action: Pair<String, () -> Unit>? = null) {
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 40.dp, vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(Icons.Filled.ChatBubbleOutline, null, tint = ChipLine, modifier = Modifier.size(48.dp))
        Spacer(Modifier.height(12.dp))
        Text(title, color = Ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
        if (sub.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(sub, color = Sub, fontSize = 14.sp, textAlign = TextAlign.Center)
        }
        action?.let { (label, go) ->
            Spacer(Modifier.height(16.dp))
            Button(onClick = go, colors = ButtonDefaults.buttonColors(containerColor = Blue)) { Text(label) }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ChatListRow(
    c: Chat,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    /** Their live right now (a person, not a group): a ring on the picture (tap it to watch), LIVE by the name. */
    live: LiveInvite? = null,
    onWatchLive: (LiveInvite) -> Unit = {},
) {
    Row(
        Modifier.fillMaxWidth()
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .padding(start = 16.dp, end = 16.dp, top = 12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        when {
            c.group.isNotBlank() -> GroupAvatar(c.name, 56.dp, c.group)
            // tapping the ringed picture watches; the rest of the row still opens the chat
            live != null -> Box(Modifier.clip(CircleShape).clickable { onWatchLive(live) }) {
                LiveAvatar(c.name, 56.dp, live = true, tag = false)
            }
            else -> StatusAvatar(c.name, 56.dp, c.identityPub)
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                // the name (and its star) take what the time leaves; the time sits at the right edge
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        c.name, color = Ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
                    )
                    if (c.fav) {
                        Spacer(Modifier.width(4.dp))
                        Icon(Icons.Filled.Star, "Favourite", tint = StarGold, modifier = Modifier.size(15.dp))
                    }
                    if (live != null) {
                        Spacer(Modifier.width(6.dp))
                        LiveTag()
                    }
                }
                Spacer(Modifier.width(8.dp))
                Text(c.time, color = if (c.unread > 0) Blue else Sub, fontSize = 13.sp)
            }
            Spacer(Modifier.height(3.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                Text(
                    c.last, color = Sub, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    lineHeight = 20.sp, modifier = Modifier.weight(1f),
                )
                if (c.unread > 0) {
                    Spacer(Modifier.width(8.dp))
                    Box(
                        Modifier.padding(top = 2.dp).defaultMinSize(minWidth = 22.dp, minHeight = 22.dp)
                            .clip(CircleShape).background(Blue).padding(horizontal = 6.dp),
                        contentAlignment = Alignment.Center,
                    ) { Text("${c.unread}", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold) }
                }
            }
            Spacer(Modifier.height(12.dp))
            Box(Modifier.fillMaxWidth().height(1.dp).background(Hair))
        }
    }
}

// ─────────────────────────────── Calls ──────────────────────────────────────

@Composable
private fun CallsHeading(text: String) {
    Text(
        text, color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 18.dp, bottom = 2.dp),
    )
}

/** "↗ Outgoing · 2:31", "↙ Missed", "No answer": how a call went, and how long. */
private fun callLine(e: CallEntry): String {
    val talk = if (e.secs > 0) " · ${callClock(e.secs)}" else ""
    return when (e.outcome) {
        "answered" -> (if (e.out) "Outgoing" else "Incoming") + talk
        "missed" -> "Missed"
        "declined" -> if (e.out) "Declined" else "You declined"
        "no_answer" -> "No answer"
        "busy" -> "Busy"
        else -> if (e.out) "Cancelled" else "Missed"
    }
}

/** One call: who, in or out (missed in red), when; the round button rings them back the same way. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CallRow(e: CallEntry, onCall: () -> Unit, onLongClick: () -> Unit) {
    val missed = e.missed
    val bad = missed || (!e.out && e.outcome == "declined")
    Row(
        Modifier.fillMaxWidth().combinedClickable(onClick = onCall, onLongClick = onLongClick)
            .padding(start = 16.dp, end = 10.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Avatar(e.name, 48.dp)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(
                e.name, color = if (missed) Danger else Ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    when {
                        e.out && e.outcome != "answered" -> Icons.AutoMirrored.Filled.CallMissedOutgoing
                        e.out -> Icons.AutoMirrored.Filled.CallMade
                        bad -> Icons.AutoMirrored.Filled.CallMissed
                        else -> Icons.AutoMirrored.Filled.CallReceived
                    },
                    null, tint = if (bad) Danger else if (e.outcome == "answered") Green else Sub, modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(5.dp))
                Text(callLine(e), color = Sub, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Text(chatTime(e.at), color = Sub, fontSize = 13.sp)
        Box(
            Modifier.padding(start = 6.dp).size(42.dp).clip(CircleShape).clickable(onClick = onCall),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                if (e.video) Icons.Filled.Videocam else Icons.Filled.Call,
                if (e.video) "Video call ${e.name}" else "Call ${e.name}", tint = Blue, modifier = Modifier.size(23.dp),
            )
        }
    }
}

/** A contact to call: a voice call, or a video call. */
@Composable
private fun CallContactRow(c: Chat, onVoice: () -> Unit, onVideo: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 10.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatusAvatar(c.name, 44.dp, c.identityPub)
        Spacer(Modifier.width(14.dp))
        Text(c.name, color = Ink, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        Box(Modifier.size(42.dp).clip(CircleShape).clickable(onClick = onVoice), contentAlignment = Alignment.Center) {
            Icon(Icons.Filled.Call, "Call ${c.name}", tint = Blue, modifier = Modifier.size(23.dp))
        }
        Box(Modifier.size(42.dp).clip(CircleShape).clickable(onClick = onVideo), contentAlignment = Alignment.Center) {
            Icon(Icons.Filled.Videocam, "Video call ${c.name}", tint = Blue, modifier = Modifier.size(24.dp))
        }
    }
}

// ─────────────────────────────── New chat ───────────────────────────────────

@Composable
private fun SectionLabel(text: String) {
    Text(
        text, color = Sub, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(start = 32.dp, top = 22.dp, bottom = 8.dp),
    )
}

@Composable
private fun InfoCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier.padding(horizontal = 16.dp).fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Color.White),
        content = content,
    )
}

@Composable
private fun CardDivider(start: Dp = 64.dp) {
    Box(Modifier.padding(start = start).fillMaxWidth().height(1.dp).background(Hair))
}

@Composable
private fun ActionRow(icon: ImageVector, label: String, tint: Color = Blue, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 18.dp, vertical = 15.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = tint, modifier = Modifier.size(26.dp))
        Spacer(Modifier.width(20.dp))
        Text(label, color = if (tint == Danger) Danger else Ink, fontSize = 17.sp)
    }
}

@Composable
private fun PersonRow(
    name: String, sub: String, trailing: @Composable () -> Unit = {},
    /** Their identity: their status at the picture's corner (Presence.kt). */
    identityPub: String = "",
    onClick: (() -> Unit)?,
) {
    Row(
        Modifier.fillMaxWidth().let { if (onClick != null) it.clickable(onClick = onClick) else it }
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatusAvatar(name, 46.dp, identityPub)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(name, color = Ink, fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (sub.isNotBlank()) Text(sub, color = Sub, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        trailing()
    }
}

/** "+" on the chat list: start a group, add a contact, or open a chat with someone saved. */
@Composable
internal fun NewChatScreen(
    contacts: List<Contact>,
    onClose: () -> Unit,
    onNewGroup: () -> Unit,
    onNewContact: () -> Unit,
    onScan: () -> Unit,
    onOpen: (Contact) -> Unit,
) {
    SystemBars(SheetBg, darkIcons = true)
    BackHandler(onBack = onClose)
    var query by remember { mutableStateOf("") }
    val q = query.trim()
    val shown = contacts.filter { q.isEmpty() || it.name.contains(q, true) || it.phone.contains(q) }
        .distinctBy { it.identityPub.ifBlank { it.name } }
        .sortedBy { it.name.lowercase() }
    val byLetter = shown.groupBy { c -> c.name.trim().firstOrNull()?.uppercaseChar()?.takeIf { it.isLetter() } ?: '#' }
        .toSortedMap(compareBy<Char> { if (it == '#') '￿' else it })
    LazyColumn(Modifier.fillMaxSize().background(SheetBg), contentPadding = PaddingValues(bottom = 40.dp)) {
        item {
            Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                Text(
                    "New chat", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.align(Alignment.Center),
                )
                Box(
                    Modifier.align(Alignment.CenterEnd).size(42.dp).clip(CircleShape).background(Color.White)
                        .clickable(onClick = onClose),
                    contentAlignment = Alignment.Center,
                ) { Icon(Icons.Filled.Close, "Close", tint = Ink, modifier = Modifier.size(22.dp)) }
            }
        }
        item { SearchField(query, { query = it }, "Name or number", Modifier.padding(horizontal = 16.dp), bg = Color.White) }
        if (q.isEmpty()) item {
            Spacer(Modifier.height(16.dp))
            InfoCard {
                ActionRow(Icons.Filled.GroupAdd, "New group", onClick = onNewGroup)
                CardDivider()
                ActionRow(Icons.Filled.PersonAdd, "New contact", onClick = onNewContact)
                CardDivider()
                ActionRow(Icons.Filled.QrCodeScanner, "Scan a contact code", onClick = onScan)
            }
        }
        item { SectionLabel("Contacts on SoonLoop") }
        if (shown.isEmpty()) item {
            Text(
                if (q.isEmpty()) "No contacts yet. Add someone with New contact." else "No contact matches “$q”.",
                color = Sub, fontSize = 15.sp, modifier = Modifier.padding(horizontal = 32.dp),
            )
        }
        for ((letter, people) in byLetter) {
            item {
                Text(
                    "$letter", color = Sub, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(start = 32.dp, top = 10.dp, bottom = 6.dp),
                )
                InfoCard {
                    people.forEachIndexed { i, c ->
                        PersonRow(c.name, contactLine(c)) { onOpen(c) }
                        if (i < people.lastIndex) CardDivider(76.dp)
                    }
                }
            }
        }
    }
}

// ─────────────────────────────── groups ─────────────────────────────────────

@Composable
private fun TickCircle(on: Boolean) {
    Box(
        Modifier.size(26.dp).clip(CircleShape)
            .background(if (on) Blue else Color.Transparent)
            .border(2.dp, if (on) Blue else ChipLine, CircleShape),
        contentAlignment = Alignment.Center,
    ) { if (on) Icon(Icons.Filled.Check, null, tint = Color.White, modifier = Modifier.size(18.dp)) }
}

/**
 * Pick people for a group: [exclude] are already in it, [max] is how many more fit. [done]
 * names the button ("Next" for a new group, "Add" for an existing one).
 */
@Composable
internal fun PickMembersScreen(
    title: String,
    contacts: List<Contact>,
    exclude: Set<String>,
    max: Int,
    done: String,
    onBack: () -> Unit,
    onDone: (List<Contact>) -> Unit,
) {
    SystemBars(Color.White, darkIcons = true)
    BackHandler(onBack = onBack)
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var query by remember { mutableStateOf("") }
    var picked by remember { mutableStateOf(listOf<Contact>()) }
    // Only people with keys can be in a group: every message is sealed to each one's device.
    val eligible = contacts
        .filter { it.devicePub.isNotBlank() && it.identityPub.isNotBlank() && it.identityPub !in exclude }
        .distinctBy { it.identityPub }
        .sortedBy { it.name.lowercase() }
    val q = query.trim()
    val shown = eligible.filter { q.isEmpty() || it.name.contains(q, true) || it.phone.contains(q) }
    Column(Modifier.fillMaxSize().background(Color.White)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("Cancel", color = Blue, fontSize = 16.sp) }
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(title, color = Ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                Text("${picked.size} of $max", color = Sub, fontSize = 12.sp)
            }
            TextButton(onClick = { onDone(picked) }, enabled = picked.isNotEmpty()) {
                Text(done, color = if (picked.isNotEmpty()) Blue else Sub, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            }
        }
        if (picked.isNotEmpty()) {
            LazyRow(
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(picked) { c ->
                    Column(
                        Modifier.width(64.dp).clip(RoundedCornerShape(10.dp))
                            .clickable { picked = picked.filter { it.identityPub != c.identityPub } },
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Box {
                            Avatar(c.name, 50.dp)
                            Box(
                                Modifier.align(Alignment.BottomEnd).size(20.dp).clip(CircleShape)
                                    .background(Color(0xFF9AA5B1)).border(2.dp, Color.White, CircleShape),
                                contentAlignment = Alignment.Center,
                            ) { Icon(Icons.Filled.Close, "Remove", tint = Color.White, modifier = Modifier.size(12.dp)) }
                        }
                        Text(
                            c.name.substringBefore(' '), color = Ink, fontSize = 12.sp, maxLines = 1,
                            overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 3.dp),
                        )
                    }
                }
            }
        }
        SearchField(query, { query = it }, "Search name or number", Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
        if (eligible.isEmpty()) {
            Text(
                if (exclude.isEmpty()) "No contacts yet. People you add as contacts show here."
                else "Everyone in your contacts is already in this group.",
                color = Sub, fontSize = 15.sp, textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(32.dp),
            )
        }
        LazyColumn(Modifier.weight(1f)) {
            items(shown) { c ->
                val on = picked.any { it.identityPub == c.identityPub }
                PersonRow(c.name, contactLine(c), trailing = { TickCircle(on) }) {
                    picked = when {
                        on -> picked.filter { it.identityPub != c.identityPub }
                        picked.size >= max -> {
                            android.widget.Toast.makeText(ctx, "A group holds up to $GROUP_MAX_MEMBERS people", android.widget.Toast.LENGTH_SHORT).show()
                            picked
                        }
                        else -> picked + c
                    }
                }
            }
        }
    }
}

/** Someone or a group that can go in one of my lists. */
private data class ListPick(val key: String, val name: String, val sub: String, val group: Boolean)

/**
 * Make or change one of my lists (CustomList): its name and the people and groups in it.
 * [onDelete] is null for a new list. Drawn over the chat list, so the filter chosen there stays.
 */
@Composable
private fun EditListScreen(
    list: CustomList,
    chats: List<Chat>,
    contacts: List<Contact>,
    onBack: () -> Unit,
    onSave: (CustomList) -> Unit,
    onDelete: (() -> Unit)?,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    val putAway = { focus.clearFocus(); keyboard?.hide() }
    BackHandler { putAway(); onBack() }
    val isNew = list.id.isEmpty()
    var name by remember { mutableStateOf(list.name) }
    var keys by remember { mutableStateOf(list.keys) }
    var query by remember { mutableStateOf("") }
    var confirmDelete by remember { mutableStateOf(false) }
    val nameField = remember { FocusRequester() }
    // A new list starts at its name.
    LaunchedEffect(Unit) { if (isNew) runCatching { nameField.requestFocus() } }
    // The chats first (groups and people, newest first), then contacts not talked to yet.
    val picks = remember(chats, contacts) {
        val fromChats = chats.filter { it.isContact || it.group.isNotBlank() }.map {
            ListPick(it.identityPub, it.name, if (it.group.isNotBlank()) "Group" else "", it.group.isNotBlank())
        }
        val seen = fromChats.map { it.key }.toSet()
        fromChats + contacts.filter { it.identityPub.isNotBlank() && it.identityPub !in seen }
            .distinctBy { it.identityPub }.sortedBy { it.name.lowercase() }
            .map { ListPick(it.identityPub, it.name, contactLine(it), false) }
    }
    val q = query.trim()
    val shown = picks.filter { q.isEmpty() || it.name.contains(q, true) }
    val ok = name.isNotBlank()
    // Over the chat list: a tap or a drag never reaches it.
    Column(Modifier.fillMaxSize().background(Color.White).pointerInput(Unit) { detectTapGestures { } }) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { putAway(); onBack() }) { Text("Cancel", color = Blue, fontSize = 16.sp) }
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(if (isNew) "New list" else "Edit list", color = Ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                Text(if (keys.size == 1) "1 chat" else "${keys.size} chats", color = Sub, fontSize = 12.sp)
            }
            TextButton(onClick = { putAway(); onSave(list.copy(name = name.trim(), keys = keys)) }, enabled = ok) {
                Text(if (isNew) "Create" else "Save", color = if (ok) Blue else Sub, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            }
        }
        Box(
            Modifier.padding(horizontal = 16.dp, vertical = 6.dp).fillMaxWidth().clip(RoundedCornerShape(14.dp))
                .background(SheetBg).padding(horizontal = 16.dp, vertical = 14.dp),
        ) {
            if (name.isEmpty()) Text("List name, like Sales team", color = Sub, fontSize = 17.sp)
            BasicTextField(
                value = name,
                onValueChange = { if (it.length <= 30) name = it },
                singleLine = true,
                textStyle = TextStyle(color = Ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold),
                cursorBrush = Brush.verticalGradient(listOf(Blue, Blue)),
                modifier = Modifier.fillMaxWidth().focusRequester(nameField),
            )
        }
        Text(
            "PEOPLE AND GROUPS IN IT", color = Sub, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(start = 20.dp, top = 16.dp, bottom = 2.dp),
        )
        SearchField(query, { query = it }, "Search", Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
        LazyColumn(Modifier.weight(1f)) {
            items(shown, key = { it.key }) { p ->
                val on = p.key in keys
                Row(
                    Modifier.fillMaxWidth().clickable { putAway(); keys = if (on) keys - p.key else keys + p.key }
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (p.group) GroupAvatar(p.name, 46.dp, p.key.removePrefix("g:")) else Avatar(p.name, 46.dp)
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(p.name, color = Ink, fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (p.sub.isNotBlank()) Text(p.sub, color = Sub, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    TickCircle(on)
                }
            }
            if (picks.isEmpty()) item {
                Text(
                    "No chats or contacts yet.", color = Sub, fontSize = 15.sp, textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(32.dp),
                )
            }
            if (onDelete != null) item {
                Text(
                    "Delete list", color = Danger, fontSize = 16.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.fillMaxWidth().clickable { putAway(); confirmDelete = true }.padding(horizontal = 20.dp, vertical = 18.dp),
                )
            }
            item { Spacer(Modifier.height(24.dp)) }
        }
    }
    if (confirmDelete && onDelete != null) AlertDialog(
        onDismissRequest = { confirmDelete = false },
        title = { Text("Delete “${list.name}”?") },
        text = { Text("Only the list goes. Its chats stay in All.") },
        confirmButton = {
            TextButton(onClick = { confirmDelete = false; onDelete() }) { Text("Delete", color = Danger, fontWeight = FontWeight.SemiBold) }
        },
        dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel", color = Sub) } },
    )
}

/** Second step of a new group: its name, and a picture if they like (tap the circle). */
@Composable
internal fun NameGroupScreen(
    myName: String,
    members: List<Contact>,
    onBack: () -> Unit,
    /** the name, and the picture (Groups.kt groupPhotoFrom) or null */
    onCreate: (String, ByteArray?) -> Unit,
) {
    SystemBars(SheetBg, darkIcons = true)
    BackHandler(onBack = onBack)
    val ctx = LocalContext.current
    var name by remember { mutableStateOf("") }
    var photo by remember { mutableStateOf<ByteArray?>(null) }
    val shown = remember(photo) { photo?.let { b -> android.graphics.BitmapFactory.decodeByteArray(b, 0, b.size)?.asImageBitmap() } }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            val b = groupPhotoFrom(ctx, uri)
            if (b != null) photo = b
            else android.widget.Toast.makeText(ctx, "That picture can't be used", android.widget.Toast.LENGTH_SHORT).show()
        }
    }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    val ok = name.isNotBlank()
    LazyColumn(Modifier.fillMaxSize().background(SheetBg), contentPadding = PaddingValues(bottom = 40.dp)) {
        item {
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onBack) { Text("Back", color = Blue, fontSize = 16.sp) }
                Text(
                    "New group", color = Ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center, modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { onCreate(name.trim(), photo) }, enabled = ok) {
                    Text("Create", color = if (ok) Blue else Sub, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        item {
            Spacer(Modifier.height(8.dp))
            InfoCard {
                Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    PhotoCircle(60.dp, "Add group picture", onClick = {
                        runCatching { pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
                    }) { GroupAvatar(name.ifBlank { "Group" }, 60.dp, picked = shown) }
                    Spacer(Modifier.width(14.dp))
                    Box(Modifier.weight(1f)) {
                        if (name.isEmpty()) Text("Group name", color = Sub, fontSize = 18.sp)
                        BasicTextField(
                            value = name,
                            onValueChange = { if (it.length <= 60) name = it },
                            singleLine = true,
                            textStyle = TextStyle(color = Ink, fontSize = 18.sp),
                            cursorBrush = Brush.verticalGradient(listOf(Blue, Blue)),
                            modifier = Modifier.fillMaxWidth().focusRequester(focus),
                        )
                    }
                }
            }
        }
        item { SectionLabel("MEMBERS: ${members.size + 1}") }
        item {
            InfoCard {
                PersonRow(myName.ifBlank { "You" }, "You", onClick = null)
                for (c in members) {
                    CardDivider(76.dp)
                    PersonRow(c.name, contactLine(c), onClick = null)
                }
            }
        }
        item {
            Text(
                "Each message is sealed separately for every member, so only their phones can open it.",
                color = Sub, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 32.dp, vertical = 14.dp),
            )
        }
    }
}

/** A group's picture to tap, with a small camera on it: choose or change the picture. */
@Composable
private fun PhotoCircle(size: Dp, label: String, onClick: () -> Unit, avatar: @Composable () -> Unit) {
    Box(Modifier.size(size)) {
        Box(Modifier.fillMaxSize().clip(CircleShape).clickable(onClickLabel = label, onClick = onClick)) { avatar() }
        Box(
            Modifier.align(Alignment.BottomEnd).size(size * 0.34f).clip(CircleShape).background(Color.White).padding(2.dp)
                .clip(CircleShape).background(Blue).clickable(onClick = onClick),
            contentAlignment = Alignment.Center,
        ) { Icon(Icons.Filled.PhotoCamera, label, tint = Color.White, modifier = Modifier.size(size * 0.18f)) }
    }
}

@Composable
private fun InfoButton(icon: ImageVector, label: String, onClick: () -> Unit) {
    Column(
        Modifier.width(96.dp).clip(RoundedCornerShape(16.dp)).background(Color.White).clickable(onClick = onClick)
            .padding(vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, null, tint = Blue, modifier = Modifier.size(24.dp))
        Spacer(Modifier.height(4.dp))
        Text(label, color = Ink, fontSize = 13.sp)
    }
}

/**
 * Tap a group chat's name: its members, and (for its admins) adding, removing, renaming, and
 * making someone an admin or dismissing them.
 */
@Composable
internal fun GroupInfoScreen(
    group: Group,
    me: String,
    nameOf: (GroupMember) -> String,
    onBack: () -> Unit,
    onAddMembers: () -> Unit,
    onRemove: (GroupMember) -> Unit,
    onRename: (String) -> Unit,
    onLeave: () -> Unit,
    onDelete: () -> Unit,
    onGoLive: () -> Unit,
    /** Make a member an admin (true) or dismiss them as one (false). */
    onSetAdmin: (GroupMember, Boolean) -> Unit = { _, _ -> },
    /** This group is the one on the tab bar; pinning it there (true) or taking it off. */
    pinned: Boolean = false,
    onPin: ((Boolean) -> Unit)? = null,
    /** An admin's new picture for the group (Groups.kt groupPhotoFrom), or null to take it off. */
    onSetPhoto: (ByteArray?) -> Unit = {},
    /** An admin brings back a circle hidden from the chat's row (Circles.kt). */
    onShowCircle: (String) -> Unit = {},
) {
    SystemBars(SheetBg, darkIcons = true)
    BackHandler(onBack = onBack)
    val ctx = LocalContext.current
    val admin = group.isAdmin(me) && !group.gone
    var photoMenu by remember { mutableStateOf(false) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) {
            val b = groupPhotoFrom(ctx, uri)
            if (b != null) onSetPhoto(b)
            else android.widget.Toast.makeText(ctx, "That picture can't be used", android.widget.Toast.LENGTH_SHORT).show()
        }
    }
    fun choosePhoto() = runCatching { pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
    var renaming by remember { mutableStateOf<String?>(null) }
    var removing by remember { mutableStateOf<GroupMember?>(null) }
    // a member tapped by an admin: make admin / dismiss, or remove
    var acting by remember { mutableStateOf<GroupMember?>(null) }
    var leaving by remember { mutableStateOf(false) }
    val ordered = group.members.sortedWith(compareBy({ it.identityPub != me }, { !group.isAdmin(it.identityPub) }, { nameOf(it).lowercase() }))
    LazyColumn(Modifier.fillMaxSize().background(SheetBg), contentPadding = PaddingValues(bottom = 40.dp)) {
        item {
            Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack) {
                    Icon(Icons.Filled.ArrowBackIosNew, "Back", tint = Blue, modifier = Modifier.size(22.dp))
                }
                Text("Group info", color = Ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            }
        }
        item {
            Column(Modifier.fillMaxWidth().padding(vertical = 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                // Its admins add or change the picture (owner 2026-12-19); everyone sees it.
                if (admin) {
                    PhotoCircle(100.dp, if (group.photo.isBlank()) "Add group picture" else "Change group picture", onClick = {
                        if (group.photo.isBlank()) choosePhoto() else photoMenu = true
                    }) { GroupAvatar(group.name, 100.dp, group.id) }
                } else {
                    GroupAvatar(group.name, 100.dp, group.id)
                }
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 24.dp)) {
                    Text(
                        group.name, color = Ink, fontSize = 24.sp, fontWeight = FontWeight.Bold,
                        maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (admin) {
                        Spacer(Modifier.width(8.dp))
                        Icon(
                            Icons.Filled.Edit, "Rename", tint = Blue,
                            modifier = Modifier.size(22.dp).clip(CircleShape).clickable { renaming = group.name },
                        )
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    if (group.gone) "You're no longer in this group"
                    else "Group · ${group.members.size} ${if (group.members.size == 1) "member" else "members"}",
                    color = Sub, fontSize = 15.sp,
                )
            }
        }
        // Going live to the group and adding people: its admins (owner 2026-12-06).
        if (admin) item {
            Row(
                Modifier.fillMaxWidth().padding(vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
            ) {
                InfoButton(Icons.Filled.Videocam, "Go live", onGoLive)
                InfoButton(Icons.Filled.PersonAdd, "Add", onAddMembers)
            }
        }
        // Circles its admins hid from the chat's row (Circles.kt): here to bring back.
        val hiddenCircles = group.circles.filter { it.hidden }
        if (admin && hiddenCircles.isNotEmpty()) {
            item { SectionLabel("HIDDEN CIRCLES") }
            item {
                InfoCard {
                    hiddenCircles.forEachIndexed { i, c ->
                        ActionRow(Icons.Filled.Visibility, "Show “${circleLabel(c.id, group)}” again") { onShowCircle(c.id) }
                        if (i < hiddenCircles.lastIndex) CardDivider()
                    }
                }
                Spacer(Modifier.height(20.dp))
            }
        }
        item { SectionLabel("${group.members.size} ${if (group.members.size == 1) "MEMBER" else "MEMBERS"}") }
        item {
            InfoCard {
                if (admin && group.members.size < GROUP_MAX_MEMBERS) {
                    ActionRow(Icons.Filled.PersonAdd, "Add members", onClick = onAddMembers)
                    CardDivider()
                }
                ordered.forEachIndexed { i, m ->
                    val mine = m.identityPub == me
                    PersonRow(
                        if (mine) "You" else nameOf(m), "",
                        trailing = {
                            if (group.isAdmin(m.identityPub)) {
                                Text(
                                    "Admin", color = Blue, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(ChipOn)
                                        .padding(horizontal = 8.dp, vertical = 3.dp),
                                )
                            }
                        },
                        identityPub = if (mine) "" else m.identityPub,
                        // The owner (who made the group) stays: no one else can dismiss or remove them.
                        onClick = if (admin && !mine && m.identityPub != group.admin) ({ acting = m }) else null,
                    )
                    if (i < ordered.lastIndex) CardDivider(76.dp)
                }
            }
        }
        item {
            Spacer(Modifier.height(20.dp))
            InfoCard {
                if (!group.gone && onPin != null) {
                    ActionRow(Icons.Filled.PushPin, if (pinned) "Unpin from bottom bar" else "Pin to bottom bar") { onPin(!pinned) }
                    CardDivider()
                }
                if (!group.gone) ActionRow(Icons.Filled.ExitToApp, "Leave group", Danger) { leaving = true }
                else ActionRow(Icons.Filled.Delete, "Delete group", Danger, onClick = onDelete)
            }
        }
        item {
            Text(
                "Messages here are sealed separately for each member, so only their phones can open them." +
                    if (admin) " Tap someone to make them an admin or remove them." else "",
                color = Sub, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 32.dp, vertical = 14.dp),
            )
        }
    }

    if (photoMenu) {
        AlertDialog(
            onDismissRequest = { photoMenu = false },
            title = { Text("Group picture") },
            text = {
                Column {
                    MenuLine("Choose a new picture", Icons.Filled.PhotoLibrary, Ink) { photoMenu = false; choosePhoto() }
                    MenuLine("Remove picture", Icons.Filled.Delete, Danger) { photoMenu = false; onSetPhoto(null) }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { photoMenu = false }) { Text("Cancel", color = Sub) } },
        )
    }
    renaming?.let { current ->
        var text by remember(current) { mutableStateOf(current) }
        AlertDialog(
            onDismissRequest = { renaming = null },
            title = { Text("Group name") },
            text = {
                OutlinedTextField(value = text, onValueChange = { if (it.length <= 60) text = it }, singleLine = true)
            },
            confirmButton = {
                TextButton(onClick = {
                    val n = text.trim()
                    if (n.isNotBlank() && n != group.name) onRename(n)
                    renaming = null
                }) { Text("Save", color = Blue, fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = { TextButton(onClick = { renaming = null }) { Text("Cancel", color = Sub) } },
        )
    }
    acting?.let { m ->
        val isAdmin = group.isAdmin(m.identityPub)
        AlertDialog(
            onDismissRequest = { acting = null },
            title = { Text(nameOf(m), maxLines = 1, overflow = TextOverflow.Ellipsis) },
            text = {
                Column {
                    MenuLine(
                        if (isAdmin) "Dismiss as admin" else "Make group admin",
                        if (isAdmin) Icons.Filled.RemoveModerator else Icons.Filled.AddModerator, Ink,
                    ) { onSetAdmin(m, !isAdmin); acting = null }
                    MenuLine("Remove from group", Icons.Filled.PersonRemove, Danger) { removing = m; acting = null }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { acting = null }) { Text("Cancel", color = Sub) } },
        )
    }
    removing?.let { m ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text("Remove ${nameOf(m)}?") },
            text = { Text("They stop getting this group's messages.") },
            confirmButton = {
                TextButton(onClick = { onRemove(m); removing = null }) {
                    Text("Remove", color = Danger, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = { TextButton(onClick = { removing = null }) { Text("Cancel", color = Sub) } },
        )
    }
    if (leaving) {
        AlertDialog(
            onDismissRequest = { leaving = false },
            title = { Text("Leave “${group.name}”?") },
            text = {
                Text(
                    "You'll stop getting its messages." +
                        if (group.admin == me && group.members.size > 1) {
                            if (group.admins.isNotEmpty()) " Another admin takes it over." else " Someone else in it becomes the admin."
                        } else "",
                )
            },
            confirmButton = {
                TextButton(onClick = { onLeave(); leaving = false }) {
                    Text("Leave", color = Danger, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = { TextButton(onClick = { leaving = false }) { Text("Cancel", color = Sub) } },
        )
    }
}

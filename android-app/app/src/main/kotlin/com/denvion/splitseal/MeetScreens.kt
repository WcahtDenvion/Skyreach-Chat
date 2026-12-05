package com.denvion.splitseal

import android.Manifest
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.ChatBubble
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.EmojiEmotions
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.PanTool
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.VideocamOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack

private val MeetBg = Color(0xFF0F1318)
private val TileBg = Color(0xFF1E242C)
private val MeetSub = Color(0xFF9AA5B1)
private val MeetBlue = Color(0xFF2F9BF0)
private val JoinGreen = Color(0xFF2FB463)
private val SheetScrim = Color(0x99000000)

/** Reactions offered in a meeting. */
private val REACTIONS = listOf("👍", "❤️", "😂", "👏", "🎉", "😮")

/** A reaction stays on the tile this long. */
private const val REACTION_MS = 3000L

private fun clock(seconds: Long) =
    if (seconds >= 3600) "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60)
    else "%d:%02d".format(seconds / 60, seconds % 60)

// ───────────────────────────── starting one ─────────────────────────────────────

/** "Go live" or "Meeting": the two things the Go live button starts, side by side at the top. */
@Composable
internal fun LiveMeetToggle(meeting: Boolean, onLive: () -> Unit, onMeeting: () -> Unit) {
    Row(Modifier.clip(RoundedCornerShape(20.dp)).background(Color(0xFFF1F4F7)).padding(3.dp)) {
        Segment("Go live", !meeting, onLive)
        Segment("Meeting", meeting, onMeeting)
    }
}

@Composable
private fun Segment(text: String, on: Boolean, onClick: () -> Unit) {
    Text(
        text, color = if (on) LiveInk else LiveSub, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.clip(RoundedCornerShape(17.dp)).background(if (on) Color.White else Color.Transparent)
            .clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 7.dp),
    )
}

/** A name (optional) and who to invite, then start the meeting. Nobody picked is fine: invite later. */
@Composable
internal fun MeetSetupScreen(
    friends: List<LiveFriend>,
    preselected: Set<String>,
    onCancel: () -> Unit,
    onLive: () -> Unit,
    onStart: (List<LiveFriend>, String) -> Unit,
) {
    var picked by remember { mutableStateOf(preselected) }
    var title by remember { mutableStateOf("") }
    BackHandler(onBack = onCancel)
    val room = MEET_MAX_PEOPLE - 1
    Column(Modifier.fillMaxSize().background(Color.White)) {
        Row(Modifier.fillMaxWidth().padding(top = 36.dp, start = 8.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onCancel) { Icon(Icons.Filled.Close, "Cancel", tint = LiveInk) }
            LiveMeetToggle(meeting = true, onLive = onLive, onMeeting = {})
        }
        Column(Modifier.padding(horizontal = 20.dp)) {
            Spacer(Modifier.height(12.dp))
            Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color(0xFFF1F4F7)).padding(14.dp)) {
                if (title.isEmpty()) Text("Meeting name (optional)", color = LiveSub, fontSize = 16.sp)
                BasicTextField(
                    title, { title = it.take(60) }, singleLine = true,
                    textStyle = TextStyle(color = LiveInk, fontSize = 16.sp), modifier = Modifier.fillMaxWidth(),
                )
            }
            Spacer(Modifier.height(18.dp))
            Text("INVITE", color = LiveSub, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            if (friends.isEmpty()) Text(
                "No contacts yet. Start it and share later, once you've added someone.",
                color = LiveSub, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp),
            )
        }
        LazyColumn(Modifier.weight(1f).padding(top = 6.dp)) {
            items(friends, key = { it.identityPub }) { f ->
                val on = f.identityPub in picked
                val full = !on && picked.size >= room
                Row(
                    Modifier.fillMaxWidth().clickable(enabled = !full) { picked = if (on) picked - f.identityPub else picked + f.identityPub }
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Avatar(f.name, 40.dp)
                    Spacer(Modifier.width(12.dp))
                    Text(f.name, color = if (full) LiveSub else LiveInk, fontSize = 16.sp, modifier = Modifier.weight(1f), maxLines = 1)
                    Icon(
                        if (on) Icons.Filled.CheckCircle else Icons.Filled.RadioButtonUnchecked, null,
                        tint = if (on) MeetBlue else LiveSub, modifier = Modifier.size(26.dp),
                    )
                }
            }
        }
        Column(Modifier.padding(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Lock, null, tint = LiveSub, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    "Only the people invited can join, up to $MEET_MAX_PEOPLE. Voices, video and chat are encrypted " +
                        "end to end: our servers pass them on but can't see or hear them.",
                    color = LiveSub, fontSize = 12.sp,
                )
            }
            Spacer(Modifier.height(12.dp))
            val squad = friends.filter { it.identityPub in picked }
            Text(
                if (squad.isEmpty()) "Start meeting" else "Start meeting with ${squad.size}",
                color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(MeetBlue)
                    .clickable { onStart(squad, title.trim()) }.padding(vertical = 14.dp),
            )
        }
    }
}

/** "Maya invited you to a meeting": Join, or Not now (it stays in the row at the top of Chats to join later). */
@Composable
internal fun MeetInviteCard(inv: MeetInvite, onJoin: () -> Unit, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().padding(horizontal = 12.dp)
            .shadow(12.dp, RoundedCornerShape(18.dp)).clip(RoundedCornerShape(18.dp))
            .background(Color.White).padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Avatar(inv.fromName, 44.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text("${inv.fromName} invited you to a meeting", color = LiveInk, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 2)
            Text(inv.title.ifBlank { "Video meeting · encrypted end to end" }, color = LiveSub, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.width(6.dp))
        Text(
            "Not now", color = LiveSub, fontSize = 14.sp,
            modifier = Modifier.clip(RoundedCornerShape(16.dp)).clickable(onClick = onDismiss).padding(horizontal = 8.dp, vertical = 6.dp),
        )
        Text(
            "Join", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.clip(RoundedCornerShape(16.dp)).background(JoinGreen).clickable(onClick = onJoin)
                .padding(horizontal = 16.dp, vertical = 7.dp),
        )
    }
}

// ───────────────────────────── in the meeting ─────────────────────────────────────

/**
 * The meeting: everyone's picture, my controls, chat and people. Full screen, or a small pill at
 * the top while the app is used underneath ([full] false).
 */
@Composable
internal fun MeetScreen(session: MeetSession, full: Boolean, onMinimize: () -> Unit, onExpand: () -> Unit) {
    val ctx = LocalContext.current
    fun granted(p: String) = ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        session.begin(
            micOk = res[Manifest.permission.RECORD_AUDIO] ?: granted(Manifest.permission.RECORD_AUDIO),
            camOk = res[Manifest.permission.CAMERA] ?: granted(Manifest.permission.CAMERA),
        )
    }
    LaunchedEffect(Unit) {
        val need = listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO).filter { !granted(it) }
        if (need.isEmpty()) session.begin(micOk = true, camOk = true) else ask.launch(need.toTypedArray())
    }
    val status by session.status.collectAsState()
    val notice by session.notice.collectAsState()
    LaunchedEffect(notice) {
        val n = notice ?: return@LaunchedEffect
        android.widget.Toast.makeText(ctx, n, android.widget.Toast.LENGTH_LONG).show()
        session.notice.value = null
    }
    val ended = status as? MeetStatus.Ended
    if (ended != null) {
        if (ended.reason != null) MeetEnded(ended.reason) { MeetHost.close(session) }
        return
    }
    if (!full) {
        MeetPill(session, onExpand)
        return
    }
    MeetFull(session, status, onMinimize)
}

@Composable
private fun MeetEnded(reason: String, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    Column(
        Modifier.fillMaxSize().background(MeetBg).padding(32.dp),
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(Icons.Filled.CallEnd, null, tint = MeetSub, modifier = Modifier.size(44.dp))
        Spacer(Modifier.height(16.dp))
        Text(reason, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
        Spacer(Modifier.height(28.dp))
        Text(
            "Close", color = LiveInk, fontSize = 16.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.clip(RoundedCornerShape(22.dp)).background(Color.White).clickable(onClick = onClose)
                .padding(horizontal = 36.dp, vertical = 12.dp),
        )
    }
}

/** Minimised: a small pill at the top; tap to go back in. */
@Composable
private fun MeetPill(session: MeetSession, onExpand: () -> Unit) {
    val people by session.people.collectAsState()
    val mic by session.mic.collectAsState()
    Box(Modifier.fillMaxWidth().padding(top = 40.dp, end = 12.dp), contentAlignment = Alignment.TopEnd) {
        Row(
            Modifier.shadow(8.dp, RoundedCornerShape(20.dp)).clip(RoundedCornerShape(20.dp)).background(MeetBg)
                .clickable(onClick = onExpand).padding(horizontal = 14.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(JoinGreen))
            Spacer(Modifier.width(8.dp))
            Text("Meeting · ${people.size.coerceAtLeast(1)}", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            if (!mic) {
                Spacer(Modifier.width(6.dp))
                Icon(Icons.Filled.MicOff, "Muted", tint = MeetSub, modifier = Modifier.size(16.dp))
            }
        }
    }
}

@Composable
private fun MeetFull(session: MeetSession, status: MeetStatus, onMinimize: () -> Unit) {
    BackHandler(onBack = onMinimize)
    // a video meeting keeps the screen on
    val view = LocalView.current
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
    val people by session.people.collectAsState()
    val videos by session.videos.collectAsState()
    val local by session.localVideo.collectAsState()
    val front by session.frontCamera.collectAsState()
    val speaker by session.speaker.collectAsState()
    val reactions by session.reactions.collectAsState()
    val mic by session.mic.collectAsState()
    val cam by session.cam.collectAsState()
    val hand by session.hand.collectAsState()
    val unread by session.unread.collectAsState()
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(500)
            now = SystemClock.elapsedRealtime()
        }
    }
    var sheet by remember { mutableStateOf<String?>(null) } // "chat", "people", "invite"
    var reacting by remember { mutableStateOf(false) }
    var confirmLeave by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<MeetPerson?>(null) }

    // Until the node's roster arrives, I'm the only one I know of.
    val me = people.firstOrNull { it.me }
        ?: MeetPerson(session.myId, "You", session.isHost, mic, cam, hand, me = true)
    val others = people.filter { !it.me }
    fun reactionOf(id: String) = reactions[id]?.takeIf { now - it.at < REACTION_MS }
    // keyed on the half-second tick, so the clock moves
    val elapsedS = remember(now) { (System.currentTimeMillis() - session.startedAt) / 1000 }

    @Composable
    fun tile(p: MeetPerson, modifier: Modifier, overlay: Boolean = false) {
        val track = if (p.me) local else videos[p.id]
        MeetTile(
            p.copy(cam = if (p.me) cam else p.cam, mic = if (p.me) mic else p.mic, hand = if (p.me) hand else p.hand),
            track, mirror = p.me && front, speaking = speaker == p.id && others.isNotEmpty(),
            reaction = reactionOf(p.id), overlay = overlay, modifier = modifier,
        )
    }

    Box(Modifier.fillMaxSize().background(MeetBg)) {
        Column(Modifier.fillMaxSize()) {
            // top: minimise, name and time, flip camera, people
            Row(Modifier.fillMaxWidth().padding(top = 32.dp, start = 4.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onMinimize) { Icon(Icons.Filled.KeyboardArrowDown, "Minimise", tint = Color.White) }
                Column(Modifier.weight(1f)) {
                    Text(
                        session.title.ifBlank { if (session.isHost) "Your meeting" else "${session.hostName}'s meeting" },
                        color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.Lock, null, tint = MeetSub, modifier = Modifier.size(11.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(
                            when (status) {
                                MeetStatus.Connecting -> "Joining…"
                                MeetStatus.Reconnecting -> "Reconnecting…"
                                else -> clock(elapsedS)
                            },
                            color = MeetSub, fontSize = 12.sp,
                        )
                    }
                }
                if (cam && local != null) IconButton(onClick = { session.flipCamera() }) {
                    Icon(Icons.Filled.Cameraswitch, "Switch camera", tint = Color.White)
                }
                Box {
                    IconButton(onClick = { sheet = "people" }) { Icon(Icons.Filled.People, "People", tint = Color.White) }
                    if (people.size > 1) Text(
                        "${people.size}", color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.align(Alignment.TopEnd).padding(top = 6.dp, end = 4.dp)
                            .clip(CircleShape).background(MeetBlue).padding(horizontal = 5.dp, vertical = 1.dp),
                    )
                }
            }

            // everyone's pictures
            Box(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)) {
                when {
                    others.isEmpty() -> {
                        tile(me, Modifier.fillMaxSize())
                        Column(
                            Modifier.align(Alignment.Center).clip(RoundedCornerShape(16.dp)).background(Color(0xB30F1318))
                                .padding(horizontal = 22.dp, vertical = 16.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text("Waiting for others to join", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(12.dp))
                            Row(
                                Modifier.clip(RoundedCornerShape(18.dp)).background(Color.White).clickable { sheet = "invite" }
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(Icons.Filled.PersonAdd, null, tint = LiveInk, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Invite people", color = LiveInk, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                    others.size == 1 -> {
                        tile(others[0], Modifier.fillMaxSize())
                        tile(me, Modifier.align(Alignment.BottomEnd).padding(10.dp).size(width = 104.dp, height = 156.dp), overlay = true)
                    }
                    people.size <= 6 -> {
                        val cols = if (people.size <= 2) 1 else 2
                        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            for (row in (others + me).chunked(cols)) {
                                Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    for (p in row) tile(p, Modifier.weight(1f).fillMaxHeight())
                                }
                            }
                        }
                    }
                    else -> LazyVerticalGrid(
                        GridCells.Fixed(2), Modifier.fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        gridItems(others + me, key = { it.id }) { p -> tile(p, Modifier.height(210.dp)) }
                    }
                }
            }

            if (reacting) Row(
                Modifier.align(Alignment.CenterHorizontally).padding(bottom = 6.dp).clip(RoundedCornerShape(24.dp))
                    .background(TileBg).padding(horizontal = 8.dp, vertical = 4.dp),
            ) {
                for (e in REACTIONS) Text(
                    e, fontSize = 28.sp,
                    modifier = Modifier.clip(CircleShape).clickable { session.react(e); reacting = false }.padding(6.dp),
                )
            }

            // my controls
            Row(
                Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 6.dp, bottom = 28.dp),
                horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically,
            ) {
                Control(if (mic) Icons.Filled.Mic else Icons.Filled.MicOff, if (mic) "Mute" else "Unmute", on = mic) { session.setMic(!mic) }
                Control(
                    if (cam) Icons.Filled.Videocam else Icons.Filled.VideocamOff, if (cam) "Camera off" else "Camera on",
                    on = cam, enabled = local != null || cam,
                ) { session.setCam(!cam) }
                Control(Icons.Filled.EmojiEmotions, "React", on = !reacting) { reacting = !reacting }
                Control(Icons.Filled.PanTool, if (hand) "Lower hand" else "Raise hand", on = !hand, lit = hand) { session.setHand(!hand) }
                Control(Icons.Filled.ChatBubble, "Chat", on = true, badge = unread) { sheet = "chat" }
                Box(
                    Modifier.size(52.dp).clip(CircleShape).background(LiveRed)
                        .clickable {
                            when {
                                // the host alone: nobody to carry on, so it ends (invites stop showing)
                                session.isHost -> if (others.isNotEmpty()) confirmLeave = true else session.leave(endForAll = true)
                                else -> session.leave()
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) { Icon(Icons.Filled.CallEnd, "Leave", tint = Color.White, modifier = Modifier.size(26.dp)) }
            }
        }

        when (sheet) {
            "chat" -> ChatSheet(session) { sheet = null }
            "people" -> PeopleSheet(session, people, onInvite = { sheet = "invite" }, onRemove = { removing = it }) { sheet = null }
            "invite" -> InviteSheet(session, people) { sheet = null }
        }
    }

    if (confirmLeave) AlertDialog(
        onDismissRequest = { confirmLeave = false },
        title = { Text("Leave the meeting?") },
        text = { Text("End it for everyone, or leave and let the others carry on without you.") },
        confirmButton = {
            TextButton(onClick = { confirmLeave = false; session.leave(endForAll = true) }) {
                Text("End for everyone", color = LiveRed, fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = { TextButton(onClick = { confirmLeave = false; session.leave() }) { Text("Leave") } },
    )
    removing?.let { p ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text("Remove ${p.name}?") },
            text = { Text("They leave the meeting at once and can't come back into it.") },
            confirmButton = {
                TextButton(onClick = { session.remove(p.id); removing = null }) { Text("Remove", color = LiveRed, fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = { TextButton(onClick = { removing = null }) { Text("Cancel") } },
        )
    }
}

/** One round control under the pictures: white when on, quiet when off. */
@Composable
private fun Control(
    icon: ImageVector,
    label: String,
    on: Boolean,
    enabled: Boolean = true,
    lit: Boolean = false,
    badge: Int = 0,
    onClick: () -> Unit,
) {
    Box {
        Box(
            Modifier.size(48.dp).clip(CircleShape)
                .background(if (lit) Color(0xFFFFC233) else if (on) TileBg else Color.White)
                .clickable(enabled = enabled, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                icon, label, modifier = Modifier.size(22.dp),
                tint = when {
                    !enabled -> MeetSub
                    lit -> LiveInk
                    on -> Color.White
                    else -> LiveInk
                },
            )
        }
        if (badge > 0) Text(
            if (badge > 9) "9+" else "$badge", color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.align(Alignment.TopEnd).clip(CircleShape).background(MeetBlue).padding(horizontal = 5.dp, vertical = 1.dp),
        )
    }
}

/** One person's picture (or their initials while their camera is off), name, mic, hand, reaction. */
@Composable
private fun MeetTile(
    p: MeetPerson,
    track: VideoTrack?,
    mirror: Boolean,
    speaking: Boolean,
    reaction: MeetReaction?,
    overlay: Boolean,
    modifier: Modifier,
) {
    val shape = RoundedCornerShape(14.dp)
    Box(
        modifier.clip(shape).background(TileBg)
            .then(if (speaking) Modifier.border(2.dp, MeetBlue, shape) else Modifier),
    ) {
        if (track != null && p.cam) {
            MeetVideo(track, mirror, overlay, Modifier.fillMaxSize())
        } else {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Avatar(p.name, if (overlay) 48.dp else 72.dp) }
        }
        Row(
            Modifier.align(Alignment.BottomStart).padding(8.dp).clip(RoundedCornerShape(8.dp))
                .background(Color(0x99000000)).padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!p.mic) {
                Icon(Icons.Filled.MicOff, "Muted", tint = Color.White, modifier = Modifier.size(13.dp))
                Spacer(Modifier.width(4.dp))
            }
            if (!overlay) Text(
                p.name + if (p.host && !p.me) " · host" else "", color = Color.White, fontSize = 12.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            ) else if (p.mic) Text("You", color = Color.White, fontSize = 11.sp)
        }
        if (p.hand) Box(
            Modifier.align(Alignment.TopStart).padding(8.dp).clip(CircleShape).background(Color(0xFFFFC233)).padding(6.dp),
        ) { Icon(Icons.Filled.PanTool, "Hand raised", tint = LiveInk, modifier = Modifier.size(15.dp)) }
        if (reaction != null) Text(reaction.emoji, fontSize = if (overlay) 30.sp else 48.sp, modifier = Modifier.align(Alignment.Center))
    }
}

/** A person's video, drawn by WebRTC straight onto a surface (no copies through Compose). */
@Composable
private fun MeetVideo(track: VideoTrack, mirror: Boolean, overlay: Boolean, modifier: Modifier) {
    val ctx = LocalContext.current
    val renderer = remember(overlay) {
        SurfaceViewRenderer(ctx).apply {
            init(MeetRtc.egl.eglBaseContext, null)
            setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
            setEnableHardwareScaler(true)
            // my small picture sits over someone else's: its surface goes on top of theirs
            if (overlay) setZOrderMediaOverlay(true)
        }
    }
    DisposableEffect(renderer) { onDispose { renderer.release() } }
    // added after the one above, so let go of first: the track stops drawing before the surface goes
    DisposableEffect(track, renderer) {
        runCatching { track.addSink(renderer) }
        onDispose { runCatching { track.removeSink(renderer) } }
    }
    AndroidView(factory = { renderer }, modifier = modifier, update = { it.setMirror(mirror) })
}

// ───────────────────────────── sheets ─────────────────────────────────────

@Composable
private fun Sheet(title: String, onClose: () -> Unit, actions: @Composable () -> Unit = {}, body: @Composable () -> Unit) {
    BackHandler(onBack = onClose)
    Box(Modifier.fillMaxSize().background(SheetScrim).clickable(onClick = onClose)) {
        Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().fillMaxHeight(0.72f)
                .clip(RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp)).background(Color.White)
                // a tap on the sheet stays on it (the dimmed area around it closes it)
                .pointerInput(Unit) { detectTapGestures { } },
        ) {
            Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 12.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(title, color = LiveInk, fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                actions()
                IconButton(onClick = onClose) { Icon(Icons.Filled.Close, "Close", tint = LiveInk) }
            }
            body()
        }
    }
}

@Composable
private fun ChatSheet(session: MeetSession, onClose: () -> Unit) {
    val chat by session.chat.collectAsState()
    val state = rememberLazyListState()
    var draft by remember { mutableStateOf("") }
    val ctx = LocalContext.current
    LaunchedEffect(chat.size) {
        session.chatSeen()
        if (chat.isNotEmpty()) state.animateScrollToItem(chat.size - 1)
    }
    fun send() {
        val why = session.say(draft)
        if (why != null) android.widget.Toast.makeText(ctx, why, android.widget.Toast.LENGTH_SHORT).show() else draft = ""
    }
    Sheet("Chat", onClose) {
        Column(Modifier.fillMaxSize()) {
            if (chat.isEmpty()) Text(
                "Messages here are only for the people in this meeting, encrypted end to end.",
                color = LiveSub, fontSize = 13.sp, textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().weight(1f).padding(32.dp),
            ) else LazyColumn(Modifier.weight(1f), state = state, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
                items(chat, key = { it.n }) { m ->
                    Column(
                        Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        horizontalAlignment = if (m.mine) Alignment.End else Alignment.Start,
                    ) {
                        if (!m.mine) Text(m.name, color = LiveSub, fontSize = 11.sp, modifier = Modifier.padding(start = 4.dp, bottom = 2.dp))
                        Text(
                            m.text, color = if (m.mine) Color.White else LiveInk, fontSize = 15.sp,
                            modifier = Modifier.clip(RoundedCornerShape(16.dp)).background(if (m.mine) MeetBlue else Color(0xFFF1F4F7))
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 20.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f).clip(RoundedCornerShape(20.dp)).background(Color(0xFFF1F4F7)).padding(horizontal = 14.dp, vertical = 10.dp)) {
                    if (draft.isEmpty()) Text("Message everyone", color = LiveSub, fontSize = 15.sp)
                    BasicTextField(
                        draft, { draft = it.take(MEET_CHAT_MAX) },
                        textStyle = TextStyle(color = LiveInk, fontSize = 15.sp), cursorBrush = SolidColor(MeetBlue), maxLines = 4,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send), keyboardActions = KeyboardActions(onSend = { send() }),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                IconButton(onClick = { send() }, enabled = draft.isNotBlank()) {
                    Icon(Icons.AutoMirrored.Filled.Send, "Send", tint = if (draft.isNotBlank()) MeetBlue else LiveSub)
                }
            }
        }
    }
}

@Composable
private fun PeopleSheet(
    session: MeetSession,
    people: List<MeetPerson>,
    onInvite: () -> Unit,
    onRemove: (MeetPerson) -> Unit,
    onClose: () -> Unit,
) {
    // raised hands first (in the order they came), then everyone else
    val sorted = people.sortedWith(compareByDescending<MeetPerson> { it.hand }.thenByDescending { it.me })
    Sheet(
        "People · ${people.size}", onClose,
        actions = {
            if (session.isHost && people.size > 1) TextButton(onClick = { session.muteAll() }) { Text("Mute all", color = LiveInk) }
            if (people.size < MEET_MAX_PEOPLE) TextButton(onClick = onInvite) { Text("Invite", color = MeetBlue, fontWeight = FontWeight.SemiBold) }
        },
    ) {
        LazyColumn(Modifier.fillMaxSize()) {
            items(sorted, key = { it.id }) { p ->
                Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Avatar(p.name, 40.dp)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(p.name, color = LiveInk, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (p.host) Text("Host", color = LiveSub, fontSize = 12.sp)
                    }
                    if (p.hand) Icon(Icons.Filled.PanTool, "Hand raised", tint = Color(0xFFE0A200), modifier = Modifier.size(18.dp).padding(end = 2.dp))
                    Spacer(Modifier.width(8.dp))
                    Icon(if (p.mic) Icons.Filled.Mic else Icons.Filled.MicOff, null, tint = if (p.mic) LiveInk else LiveSub, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Icon(if (p.cam) Icons.Filled.Videocam else Icons.Filled.VideocamOff, null, tint = if (p.cam) LiveInk else LiveSub, modifier = Modifier.size(18.dp))
                    if (session.isHost && !p.me) Text(
                        "Remove", color = LiveRed, fontSize = 13.sp,
                        modifier = Modifier.padding(start = 10.dp).clip(RoundedCornerShape(14.dp)).clickable { onRemove(p) }
                            .padding(horizontal = 8.dp, vertical = 5.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun InviteSheet(session: MeetSession, people: List<MeetPerson>, onClose: () -> Unit) {
    val inMeeting = people.map { it.id }.toSet()
    val open = LiveMe.friends.filter { it.identityPub !in inMeeting }
    var picked by remember { mutableStateOf(emptySet<String>()) }
    val room = (MEET_MAX_PEOPLE - people.size.coerceAtLeast(1)).coerceAtLeast(0)
    Sheet("Invite to the meeting", onClose) {
        Column(Modifier.fillMaxSize()) {
            if (open.isEmpty()) Text(
                "Everyone in your contacts is here already.", color = LiveSub, fontSize = 14.sp,
                textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().weight(1f).padding(32.dp),
            ) else LazyColumn(Modifier.weight(1f)) {
                items(open, key = { it.identityPub }) { f ->
                    val on = f.identityPub in picked
                    val full = !on && picked.size >= room
                    Row(
                        Modifier.fillMaxWidth().clickable(enabled = !full) { picked = if (on) picked - f.identityPub else picked + f.identityPub }
                            .padding(horizontal = 20.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Avatar(f.name, 40.dp)
                        Spacer(Modifier.width(12.dp))
                        Text(f.name, color = if (full) LiveSub else LiveInk, fontSize = 16.sp, modifier = Modifier.weight(1f), maxLines = 1)
                        Icon(
                            if (on) Icons.Filled.CheckCircle else Icons.Filled.RadioButtonUnchecked, null,
                            tint = if (on) MeetBlue else LiveSub, modifier = Modifier.size(26.dp),
                        )
                    }
                }
            }
            val chosen = open.filter { it.identityPub in picked }
            Text(
                if (chosen.isEmpty()) "Pick who to invite" else "Send ${chosen.size} invite${if (chosen.size == 1) "" else "s"}",
                color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 24.dp)
                    .clip(RoundedCornerShape(24.dp)).background(if (chosen.isEmpty()) LiveSub else MeetBlue)
                    .clickable(enabled = chosen.isNotEmpty()) {
                        Thread({ session.invite(chosen) }, "meet-invite").start()
                        onClose()
                    }
                    .padding(vertical = 14.dp),
            )
        }
    }
}

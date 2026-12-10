package com.denvion.splitseal

import android.Manifest
import android.util.Log
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.os.SystemClock
import android.view.Surface
import android.view.TextureView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.automirrored.filled.ScreenShare
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Verified
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Warning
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
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.animation.core.tween
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.animation.Crossfade
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlin.math.roundToInt
import androidx.compose.foundation.Canvas
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.drawscope.Stroke
import kotlinx.coroutines.Dispatchers
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal val LiveRed = Color(0xFFE0403A)
internal val LiveInk = Color(0xFF101720)
internal val LiveSub = Color(0xFF8C99A6)
private val LiveBlue = Color(0xFF2F9BF0)
private val LiveGreen = Color(0xFF34C759)
private val Scrim = Color(0x99000000)

/** The red of the chat's Go live button (the owner's design). */
private val GoLiveRed = Color(0xFFE11D23)

/**
 * The chat's Go live button (owner's design, 2026-12-06): a red pill with a record mark (a white
 * dot in a thin white ring) and LIVE, on a soft red glow.
 */
@Composable
internal fun GoLiveButton(onClick: () -> Unit) {
    Row(
        Modifier.height(36.dp)
            .shadow(8.dp, CircleShape, ambientColor = GoLiveRed, spotColor = GoLiveRed)
            .clip(CircleShape).background(GoLiveRed)
            .clickable(onClick = onClick)
            .padding(start = 8.dp, end = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Canvas(Modifier.size(15.dp)) {
            val r = size.minDimension / 2f
            drawCircle(Color.White.copy(alpha = 0.8f), r - 0.75.dp.toPx(), style = Stroke(1.5.dp.toPx()))
            drawCircle(Color.White, r * 0.56f)
        }
        Spacer(Modifier.width(5.dp))
        Text("LIVE", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.ExtraBold, letterSpacing = 0.3.sp)
    }
}

private fun clock(seconds: Long) = "%d:%02d".format(seconds / 60, seconds % 60)

@Composable
private fun LivePill(text: String = "LIVE") {
    Text(
        text, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold,
        modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(LiveRed).padding(horizontal = 8.dp, vertical = 3.dp),
    )
}

/** "Maya is live" with a Watch button: on the chat list and inside the chat. */
@Composable
internal fun LiveBanner(inv: LiveInvite, onWatch: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(Brush.horizontalGradient(listOf(Color(0xFFFFE9E7), Color(0xFFFFF5F4))))
            .clickable(onClick = onWatch)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LivePill()
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text("${inv.fromName} is live", color = LiveInk, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Text(
                inv.title.ifBlank { if (inv.public) "Public live: anyone can watch" else "Only you and their squad can watch" },
                color = LiveSub, fontSize = 12.sp, maxLines = 1,
            )
        }
        Text(
            "Watch", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.clip(RoundedCornerShape(16.dp)).background(LiveRed).padding(horizontal = 14.dp, vertical = 6.dp),
        )
    }
}

/** A meeting I can join: a calm blue ring, so it never reads as a live. */
private val MeetRing = Brush.linearGradient(listOf(Color(0xFF2F9BF0), Color(0xFF5AC8FA)))

/** The live ring: red into orange, the look people know a live by (steady, no blinking). */
private val LiveRing = Brush.linearGradient(listOf(Color(0xFFFF2D55), Color(0xFFFF7A2F)))

/** Public lives shown as tiles in the row; past this many, an "All lives" tile opens the rest. */
private const val STRIP_PUBLIC_MAX = 12
private val TileShape = RoundedCornerShape(18.dp)

/**
 * Who is live right now: one clean row under the search, scrolling sideways (owner 2026-12-05: a
 * clean look; 2026-12-10: "live in square mode ... more unique"). Each live is a rounded square
 * showing the live itself (its newest picture, LiveThumbs in Live.kt: every 3 s), LIVE in its
 * corner and the name under it: friends' lives first, then public ones anyone can watch. Meetings
 * I can join keep their round blue ring. Tap to watch.
 */
@Composable
internal fun LiveStrip(
    lives: List<LiveInvite>,
    publicLives: List<LiveInvite>,
    onWatch: (LiveInvite) -> Unit,
    onPublic: () -> Unit,
    /** Meetings I was invited to and can join (Meet.kt): a blue ring instead of the live one. */
    meetings: List<MeetInvite> = emptyList(),
    onJoinMeeting: (MeetInvite) -> Unit = {},
) {
    // friends' lives, then the public ones not already among them
    val friends = lives.map { it.stream }.toSet()
    val others = publicLives.filter { it.stream !in friends }
    val tiles = lives + others.take(STRIP_PUBLIC_MAX)
    if (tiles.isEmpty() && meetings.isEmpty()) return
    val pics by LiveThumbs.pics.collectAsState()
    val ctx = LocalContext.current
    val showing by rememberUpdatedState(tiles)
    LaunchedEffect(Unit) {
        val dir = File(ctx.cacheDir, "live-tiles")
        while (true) {
            withContext(Dispatchers.IO) { runCatching { LiveThumbs.poll(showing, dir) } }
            delay(3000)
        }
    }
    LazyRow(
        Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 2.dp),
        contentPadding = PaddingValues(horizontal = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        items(meetings, key = { "meet-" + it.room }) { inv ->
            StripItem("Join ${inv.fromName}", onClick = { onJoinMeeting(inv) }) {
                Box(contentAlignment = Alignment.BottomCenter) {
                    Box(
                        Modifier.size(64.dp).border(2.dp, MeetRing, CircleShape).padding(3.dp),
                        contentAlignment = Alignment.Center,
                    ) { Avatar(inv.fromName, 54.dp) }
                    Box(
                        Modifier.offset(y = 8.dp).clip(RoundedCornerShape(5.dp)).background(Color.White).padding(2.dp)
                            .clip(RoundedCornerShape(4.dp)).background(MeetRing).padding(horizontal = 5.dp, vertical = 1.dp),
                    ) { Icon(Icons.Filled.Videocam, "Meeting", tint = Color.White, modifier = Modifier.size(11.dp)) }
                }
            }
        }
        items(tiles, key = { it.stream }) { inv -> LiveTile(inv, pics[inv.stream]) { onWatch(inv) } }
        if (others.size > STRIP_PUBLIC_MAX) item(key = "all-lives") {
            StripItem("All lives", onClick = onPublic, width = 88.dp, gap = 8.dp) {
                Box(
                    Modifier.size(78.dp).clip(TileShape).background(Color(0xFFF1F3F5)),
                    contentAlignment = Alignment.Center,
                ) { Icon(Icons.Filled.Public, "All public lives", tint = LiveInk, modifier = Modifier.size(28.dp)) }
            }
        }
    }
}

/**
 * One live in the row: a rounded square in the red-orange live ring showing the live's newest
 * picture (fading in as each new one comes; the streamer's initial until the first, and for a
 * screen live), LIVE in the top corner and, for a public live, how many watch.
 */
@Composable
private fun LiveTile(inv: LiveInvite, pic: ImageBitmap?, onClick: () -> Unit) {
    StripItem(inv.fromName, onClick = onClick, width = 88.dp, gap = 8.dp) {
        Box(Modifier.size(78.dp).border(2.dp, LiveRing, TileShape).padding(3.dp).clip(RoundedCornerShape(15.dp))) {
            Crossfade(pic, animationSpec = tween(450), label = "live tile") { p ->
                if (p != null) {
                    Image(p, "${inv.fromName}'s live", contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                } else {
                    Box(Modifier.fillMaxSize().background(Color(0xFFF1F3F5)), contentAlignment = Alignment.Center) {
                        Avatar(inv.fromName, 44.dp)
                    }
                }
            }
            Text(
                "LIVE", color = Color.White, fontSize = 8.sp, lineHeight = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.6.sp,
                modifier = Modifier.align(Alignment.TopStart).padding(5.dp).clip(RoundedCornerShape(4.dp))
                    .background(LiveRing).padding(horizontal = 5.dp, vertical = 2.dp),
            )
            if (inv.viewers > 0) Row(
                Modifier.align(Alignment.BottomStart).padding(5.dp).clip(RoundedCornerShape(4.dp))
                    .background(Color(0x8C000000)).padding(horizontal = 4.dp, vertical = 1.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Filled.Visibility, null, tint = Color.White, modifier = Modifier.size(9.dp))
                Spacer(Modifier.width(2.dp))
                Text("${inv.viewers}", color = Color.White, fontSize = 8.sp, lineHeight = 10.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun StripItem(
    label: String,
    onClick: () -> Unit,
    width: Dp = 76.dp,
    gap: Dp = 12.dp,
    picture: @Composable () -> Unit,
) {
    Column(
        Modifier.width(width).clip(RoundedCornerShape(14.dp)).clickable(onClick = onClick)
            .padding(top = 4.dp, bottom = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        picture()
        Spacer(Modifier.height(gap))
        Text(
            label, color = Color(0xFF3B4650), fontSize = 12.sp, maxLines = 1,
            overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
    }
}

/**
 * A person's round picture: while they're live, inside a thin red-orange ring, with a small LIVE
 * label sitting on the ring's lower edge in the live row (`tag`); the list rows show the ring only.
 */
@Composable
internal fun LiveAvatar(name: String, size: Dp, live: Boolean, tag: Boolean = true) {
    if (!live) {
        Avatar(name, size)
        return
    }
    Box(contentAlignment = Alignment.BottomCenter) {
        Box(
            Modifier.size(size).border(2.dp, LiveRing, CircleShape).padding(3.dp),
            contentAlignment = Alignment.Center,
        ) { Avatar(name, size - 10.dp) }
        if (tag) Text(
            "LIVE", color = Color.White, fontSize = 8.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.6.sp,
            // centred on the ring's lower edge, clear of the initials
            modifier = Modifier.offset(y = 8.dp).clip(RoundedCornerShape(5.dp)).background(Color.White)
                .padding(2.dp).clip(RoundedCornerShape(4.dp)).background(LiveRing)
                .padding(horizontal = 6.dp, vertical = 1.dp),
        )
    }
}

/** A quiet LIVE tag next to a name on the Chats and Contacts lists. */
@Composable
internal fun LiveTag() {
    Text(
        "LIVE", color = LiveRed, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.6.sp,
        modifier = Modifier.clip(RoundedCornerShape(5.dp)).background(LiveRed.copy(alpha = 0.10f))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

/** One "who can watch" choice on the Go live screen. */
@Composable
private fun ModeRow(title: String, sub: String, icon: androidx.compose.ui.graphics.vector.ImageVector, on: Boolean, onPick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .background(if (on) Color(0xFFEAF4FE) else Color(0xFFF6F8FA))
            .clickable(onClick = onPick).padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = if (on) LiveBlue else LiveSub, modifier = Modifier.size(24.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = LiveInk, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            Text(sub, color = LiveSub, fontSize = 12.sp)
        }
        Icon(
            if (on) Icons.Filled.CheckCircle else Icons.Filled.RadioButtonUnchecked, null,
            tint = if (on) LiveBlue else LiveSub, modifier = Modifier.size(24.dp),
        )
    }
}

/** Camera or screen: one of the two "what to show" choices. */
@Composable
private fun SourceChip(title: String, icon: androidx.compose.ui.graphics.vector.ImageVector, on: Boolean, modifier: Modifier, onPick: () -> Unit) {
    Row(
        modifier.clip(RoundedCornerShape(12.dp)).background(if (on) Color(0xFFEAF4FE) else Color(0xFFF6F8FA))
            .clickable(onClick = onPick).padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Icon(icon, null, tint = if (on) LiveBlue else LiveSub, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(8.dp))
        Text(title, color = if (on) LiveBlue else LiveInk, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
    }
}

/** People I banned from my lives: unban them here. */
@Composable
private fun BannedScreen(onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    val bans by LiveBans.list.collectAsState()
    Column(Modifier.fillMaxSize().background(Color.White)) {
        Row(Modifier.fillMaxWidth().padding(top = 36.dp, start = 8.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) { Icon(Icons.Filled.Close, "Close", tint = LiveInk) }
            Text("Banned from your lives", color = LiveInk, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        }
        Text(
            "They get no invite and can't watch or chat, in lives for friends or public ones. Only this phone knows the list.",
            color = LiveSub, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
        )
        if (bans.isEmpty()) Text(
            "Nobody is banned", color = LiveSub, fontSize = 15.sp, textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(top = 60.dp),
        )
        LazyColumn(Modifier.weight(1f)) {
            items(bans, key = { it.identityPub }) { b ->
                Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(40.dp).clip(CircleShape).background(Color(0xFF9AA7B4)), contentAlignment = Alignment.Center) {
                        Text(b.name.take(1).uppercase(), color = Color.White, fontWeight = FontWeight.Bold)
                    }
                    Spacer(Modifier.width(12.dp))
                    Text(b.name, color = LiveInk, fontSize = 16.sp, modifier = Modifier.weight(1f), maxLines = 1)
                    Text(
                        "Unban", color = LiveBlue, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.clip(RoundedCornerShape(16.dp)).clickable { LiveBans.unban(b.identityPub) }
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            }
        }
    }
}

/**
 * A title, what to show (camera or screen), who can watch (anyone, all my contacts, or the
 * friends I pick), then go live. A screen live asks Android's screen-sharing permission here,
 * before anything starts: [onStart] gets what it granted.
 */
@Composable
internal fun LiveSetupScreen(
    friends: List<LiveFriend>,
    preselected: Set<String>,
    onCancel: () -> Unit,
    /** Switch this screen to starting a meeting instead (MeetScreens.kt); null: lives only. */
    onMeeting: (() -> Unit)? = null,
    /** Opened from a group: the friends to pick are its members, all picked. */
    group: LiveGroup? = null,
    onStart: (List<LiveFriend>, String, LiveMode, Boolean) -> Unit,
) {
    var showBanned by remember { mutableStateOf(false) }
    val bans by LiveBans.list.collectAsState()
    // Banned people aren't offered: unban them first (the Banned row below).
    val open = friends.filter { f -> bans.none { it.identityPub == f.identityPub } }
    // Who "pick" picks from: the group's members when it came from a group, else my contacts.
    val choices = group?.members?.filter { f -> bans.none { it.identityPub == f.identityPub } } ?: open
    var picked by remember { mutableStateOf(preselected) }
    var title by remember { mutableStateOf("") }
    // Never public unless chosen: a live starts as friends you pick.
    var mode by remember { mutableStateOf(LiveMode.PICK) }
    var screen by remember { mutableStateOf(false) }
    // The banned list over this screen: what was typed and picked here stays.
    if (showBanned) {
        BannedScreen { showBanned = false }
        return
    }
    BackHandler(onBack = onCancel)
    Column(Modifier.fillMaxSize().background(Color.White)) {
        Row(Modifier.fillMaxWidth().padding(top = 36.dp, start = 8.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onCancel) { Icon(Icons.Filled.Close, "Cancel", tint = LiveInk) }
            if (onMeeting != null) LiveMeetToggle(meeting = false, onLive = {}, onMeeting = onMeeting)
            else Text("Go live", color = LiveInk, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        }
        Column(Modifier.padding(horizontal = 20.dp)) {
            Spacer(Modifier.height(8.dp))
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color(0xFFF1F4F7)).padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f)) {
                    if (title.isEmpty()) Text("What are you streaming?", color = LiveSub, fontSize = 16.sp)
                    BasicTextField(title, { title = it.take(60) }, singleLine = true, textStyle = TextStyle(color = LiveInk, fontSize = 16.sp), modifier = Modifier.fillMaxWidth())
                }
            }
            Spacer(Modifier.height(18.dp))
            Text("WHAT TO SHOW", color = LiveSub, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SourceChip("Camera", Icons.Filled.Videocam, !screen, Modifier.weight(1f)) { screen = false }
                SourceChip("My screen", Icons.AutoMirrored.Filled.ScreenShare, screen, Modifier.weight(1f)) { screen = true }
            }
            if (screen) Text(
                "A game or any app" + (if (canCapturePhoneSound) ", with its sound" else "") + ". Your viewers see everything you share, notifications too.",
                color = LiveSub, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp),
            )
            Spacer(Modifier.height(18.dp))
            Text("WHO CAN WATCH", color = LiveSub, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            if (group != null) {
                // From a group: its members first, all picked.
                ModeRow(
                    "Everyone in “${group.name}”",
                    "Its ${choices.size} member${if (choices.size == 1) "" else "s"}, nobody else",
                    Icons.Filled.Groups, mode == LiveMode.PICK,
                ) { mode = LiveMode.PICK }
                Spacer(Modifier.height(8.dp))
            }
            ModeRow("Anyone on Denvion", "Listed under Live now for anyone with the app", Icons.Filled.Public, mode == LiveMode.PUBLIC) { mode = LiveMode.PUBLIC }
            Spacer(Modifier.height(8.dp))
            ModeRow("All my contacts", "Every contact (${open.size}) can watch, nobody else", Icons.Filled.Group, mode == LiveMode.CONTACTS) { mode = LiveMode.CONTACTS }
            if (group == null) {
                Spacer(Modifier.height(8.dp))
                ModeRow("Choose who", "Only the friends you tick", Icons.Filled.Lock, mode == LiveMode.PICK) { mode = LiveMode.PICK }
            }
        }
        if (bans.isNotEmpty()) Row(
            Modifier.fillMaxWidth().clickable { showBanned = true }.padding(horizontal = 20.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Filled.Block, null, tint = LiveSub, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Banned from your lives · ${bans.size}", color = LiveInk, fontSize = 14.sp, modifier = Modifier.weight(1f))
            Text("Manage", color = LiveBlue, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        }
        if (mode == LiveMode.PICK) {
            LazyColumn(Modifier.weight(1f).padding(top = 6.dp)) {
                items(choices, key = { it.identityPub }) { f ->
                    val on = f.identityPub in picked
                    Row(
                        Modifier.fillMaxWidth().clickable { picked = if (on) picked - f.identityPub else picked + f.identityPub }
                            .padding(horizontal = 20.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(Modifier.size(40.dp).clip(CircleShape).background(Color(0xFFF0A64A)), contentAlignment = Alignment.Center) {
                            Text(f.name.take(1).uppercase(), color = Color.White, fontWeight = FontWeight.Bold)
                        }
                        Spacer(Modifier.width(12.dp))
                        Text(f.name, color = LiveInk, fontSize = 16.sp, modifier = Modifier.weight(1f))
                        Icon(
                            if (on) Icons.Filled.CheckCircle else Icons.Filled.RadioButtonUnchecked, null,
                            tint = if (on) LiveBlue else LiveSub, modifier = Modifier.size(26.dp),
                        )
                    }
                }
            }
        } else {
            Spacer(Modifier.weight(1f))
        }
        Column(Modifier.padding(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(if (mode == LiveMode.PUBLIC) Icons.Filled.Public else Icons.Filled.Lock, null,
                    tint = if (mode == LiveMode.PUBLIC) LiveRed else LiveSub, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    when (mode) {
                        LiveMode.PUBLIC -> "Anyone can watch and chat, including people you don't know, and it isn't secret. " +
                            "It's still signed by you, and you can block people."
                        LiveMode.CONTACTS -> "Only your contacts can watch. Encrypted end to end: our servers can't see it."
                        LiveMode.PICK -> if (group != null) "Only the members you tick can watch. Encrypted end to end: our servers can't see it."
                            else "Only the friends you pick can watch. Encrypted end to end: our servers can't see it."
                    },
                    color = if (mode == LiveMode.PUBLIC) LiveRed else LiveSub, fontSize = 12.sp,
                )
            }
            Spacer(Modifier.height(12.dp))
            val squad = when (mode) {
                LiveMode.PICK -> choices.filter { it.identityPub in picked }
                else -> open
            }
            val ready = mode == LiveMode.PUBLIC || squad.isNotEmpty()
            Text(
                when {
                    mode == LiveMode.PUBLIC -> "Go live to anyone"
                    !ready && mode == LiveMode.CONTACTS -> "No contacts yet"
                    !ready -> "Pick at least one friend"
                    mode == LiveMode.CONTACTS -> "Go live to all ${squad.size} contact${if (squad.size == 1) "" else "s"}"
                    group != null && squad.size == choices.size -> "Go live to ${group.name}"
                    else -> "Go live to ${squad.size} friend${if (squad.size == 1) "" else "s"}"
                },
                color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(if (ready) LiveRed else LiveSub)
                    .clickable(enabled = ready) { onStart(squad, title.trim(), mode, screen) }
                    .padding(vertical = 14.dp),
            )
        }
    }
}

/** "Live now": a row on the chat list while public lives are on. */
@Composable
internal fun LiveNowRow(count: Int, onOpen: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp).clip(RoundedCornerShape(14.dp))
            .background(Color(0xFFF6F8FA)).clickable(onClick = onOpen).padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Filled.Public, null, tint = LiveRed, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(10.dp))
        Text("Live now", color = LiveInk, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.width(6.dp))
        Text("· $count public live${if (count == 1) "" else "s"}", color = LiveSub, fontSize = 14.sp, modifier = Modifier.weight(1f))
        Text("See all", color = LiveBlue, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    }
}

/** Every public live on right now, anyone's: watch one. */
@Composable
internal fun LiveNowScreen(onWatch: (LiveInvite) -> Unit, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    val all by LiveInvites.active.collectAsState()
    val lives = LiveInvites.publicNow(all)
    LaunchedEffect(Unit) {
        while (true) {
            withContext(Dispatchers.IO) { runCatching { LiveInvites.pollPublic() } }
            delay(3000)
        }
    }
    Column(Modifier.fillMaxSize().background(Color.White)) {
        Row(Modifier.fillMaxWidth().padding(top = 36.dp, start = 8.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) { Icon(Icons.Filled.Close, "Close", tint = LiveInk) }
            Text("Live now", color = LiveInk, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        }
        Text(
            "Public lives anyone on Denvion can watch. Lives only for friends never show here.",
            color = LiveSub, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
        )
        if (lives.isEmpty()) {
            Text(
                "No public lives right now", color = LiveSub, fontSize = 15.sp, textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(top = 60.dp),
            )
        }
        LazyColumn(Modifier.weight(1f)) {
            items(lives, key = { it.stream }) { inv ->
                Row(
                    Modifier.fillMaxWidth().clickable { onWatch(inv) }.padding(horizontal = 20.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(44.dp).clip(CircleShape).background(if (inv.contact) Color(0xFFF0A64A) else Color(0xFF9AA7B4)), contentAlignment = Alignment.Center) {
                        Text(inv.fromName.take(1).uppercase(), color = Color.White, fontWeight = FontWeight.Bold)
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(inv.fromName, color = LiveInk, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                        Text(
                            listOfNotNull(
                                inv.title.ifBlank { null },
                                if (inv.contact) null else "not in your contacts",
                                if (inv.viewers >= 0) "${inv.viewers} watching" else null,
                            ).joinToString(" · ").ifBlank { "Live" },
                            color = LiveSub, fontSize = 12.sp, maxLines = 1,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "Watch", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.clip(RoundedCornerShape(16.dp)).background(LiveRed).padding(horizontal = 14.dp, vertical = 6.dp),
                    )
                }
            }
        }
    }
}

/** The chat over the video: the last few messages, newest at the bottom. */
@Composable
private fun LiveChatList(items: List<LiveChat>, modifier: Modifier = Modifier, onTap: ((LiveChat) -> Unit)? = null) {
    Column(modifier.fillMaxWidth(0.82f).padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        for (m in items.takeLast(6)) key(m.id) {
            Row(
                Modifier.clip(RoundedCornerShape(12.dp)).background(Scrim)
                    .clickable(enabled = onTap != null && !m.mine) { onTap?.invoke(m) }
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    buildAnnotatedString {
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold, color = if (m.host) Color(0xFFFFC857) else Color(0xFF9AD0FF))) { append(m.name) }
                        append("  ")
                        append(m.text)
                    },
                    color = if (m.state == LiveChat.SENDING) Color(0xB3FFFFFF) else Color.White, fontSize = 14.sp,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (m.state == LiveChat.FAILED) {
                    Spacer(Modifier.width(6.dp))
                    Text("not sent", color = Color(0xFFFFB4A9), fontSize = 11.sp)
                }
            }
        }
    }
}

/** "Say something…" with Send. [onSend] returns null, or why the message can't go. */
@Composable
private fun LiveChatInput(enabled: Boolean, onSend: (String) -> String?, modifier: Modifier = Modifier) {
    var text by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }
    fun send() {
        val t = text.trim()
        if (t.isEmpty() || !enabled) return
        problem = onSend(t)
        if (problem == null) text = ""
    }
    Row(
        modifier.clip(RoundedCornerShape(22.dp)).background(Scrim).padding(start = 14.dp, end = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.weight(1f).padding(vertical = 11.dp)) {
            if (text.isEmpty()) Text(
                problem ?: "Say something…", fontSize = 15.sp,
                color = if (problem != null) Color(0xFFFFB4A9) else Color(0xB3FFFFFF),
            )
            BasicTextField(
                text, { text = it.take(LiveChat.MAX_CHARS); problem = null },
                enabled = enabled, singleLine = true,
                textStyle = TextStyle(color = Color.White, fontSize = 15.sp),
                cursorBrush = SolidColor(Color.White),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { send() }),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        IconButton(onClick = { send() }, enabled = enabled && text.isNotBlank()) {
            Icon(Icons.Filled.Send, "Send", tint = if (enabled && text.isNotBlank()) Color.White else Color(0x66FFFFFF), modifier = Modifier.size(22.dp))
        }
    }
}

/** Where the floating window sits (dragged from the bottom-right corner) and how it reacts. */
@Composable
private fun Modifier.floating(width: Dp, height: Dp, onTap: () -> Unit): Modifier {
    var drag by remember { mutableStateOf(Offset.Zero) }
    val tap by rememberUpdatedState(onTap)
    val conf = LocalConfiguration.current
    val density = LocalDensity.current
    val maxX = with(density) { (conf.screenWidthDp.dp - width - 24.dp).toPx() }.coerceAtLeast(0f)
    val maxY = with(density) { (conf.screenHeightDp.dp - height - 170.dp).toPx() }.coerceAtLeast(0f)
    return this
        .padding(end = 12.dp, bottom = 110.dp)
        .offset { IntOffset(drag.x.roundToInt(), drag.y.roundToInt()) }
        .size(width, height)
        .clip(RoundedCornerShape(14.dp))
        .background(Color.Black)
        .pointerInput(Unit) {
            detectDragGestures { change, amount ->
                change.consume()
                drag = Offset((drag.x + amount.x).coerceIn(-maxX, 0f), (drag.y + amount.y).coerceIn(-maxY, 0f))
            }
        }
        .pointerInput(Unit) { detectTapGestures(onTap = { tap() }) }
}

/** Full screen: blocks the app underneath. Floating: lets every touch through but its own. */
private fun Modifier.liveLayer(full: Boolean): Modifier =
    if (full) fillMaxSize().background(Color.Black).pointerInput(Unit) { detectTapGestures { } } else fillMaxSize()

/**
 * Streaming: the camera or the screen, chat, who's watching (kick out or ban), flip, mute, end.
 * [full] false shrinks it to a floating window over the app (the live keeps going): back or the
 * arrow does that. The live also keeps going outside the app (LiveService): this screen only
 * shows it, so it can come and go (the phone turning, the app in the background) without a gap.
 */
@Composable
internal fun LiveHostScreen(
    session: LiveSession,
    full: Boolean,
    onMinimize: () -> Unit,
    onExpand: () -> Unit,
) {
    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val sharing = session.sharing
    val paused by session.screenPaused.collectAsState()
    val shared by session.screenShared.collectAsState()
    // Android's "share your screen?" (one app or the whole screen): into this live, first time or again.
    val askScreen = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == android.app.Activity.RESULT_OK && res.data != null) session.shareScreen(res.data!!)
        else Log.i("Live", "screen sharing not allowed")
    }
    fun askToShare() {
        val mpm = ctx.getSystemService(android.content.Context.MEDIA_PROJECTION_SERVICE) as android.media.projection.MediaProjectionManager
        runCatching { askScreen.launch(mpm.createScreenCaptureIntent()) }
    }
    fun granted(p: String) = ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED
    var cameraOk by remember { mutableStateOf(granted(Manifest.permission.CAMERA)) }
    var micOk by remember { mutableStateOf(granted(Manifest.permission.RECORD_AUDIO)) }
    var asked by remember { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        cameraOk = res[Manifest.permission.CAMERA] ?: cameraOk
        micOk = res[Manifest.permission.RECORD_AUDIO] ?: micOk
        asked = true
    }
    LaunchedEffect(Unit) {
        val need = listOfNotNull(
            Manifest.permission.CAMERA.takeIf { !cameraOk && !sharing }, // a screen live needs no camera
            Manifest.permission.RECORD_AUDIO.takeIf { !micOk },
        )
        if (need.isNotEmpty()) ask.launch(need.toTypedArray()) else asked = true
    }
    val camera = session.camera
    val back by (camera?.back ?: remember { kotlinx.coroutines.flow.MutableStateFlow(false) }).collectAsState()
    val cameras by (camera?.cameras ?: remember { kotlinx.coroutines.flow.MutableStateFlow(0) }).collectAsState()
    var muted by remember { mutableStateOf(session.encoder.muted) }
    var confirmEnd by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<LiveFriend?>(null) }
    var lettingBack by remember { mutableStateOf<LiveFriend?>(null) }
    var ending by remember { mutableStateOf(false) }
    val startedAt = remember { SystemClock.elapsedRealtime() - session.elapsedMs() }
    var elapsed by remember { mutableLongStateOf(0L) }
    val watching by session.watching.collectAsState()
    val audience by session.audience.collectAsState()
    val outHere by session.outHere.collectAsState()
    val bans by LiveBans.list.collectAsState()
    val error by session.error.collectAsState()
    val chat by session.chat.collectAsState()
    // the live's folder: things to show over the picture (LiveShow.kt)
    val folder by session.folder.collectAsState()
    val showing by session.showing.collectAsState()
    // a whiteboard or a note on show instead (LiveBoard.kt)
    val extra by session.extra.collectAsState()
    var editingNote by remember { mutableStateOf<LiveExtra.Note?>(null) }
    val sendingShow by session.sendingShow.collectAsState()
    val showError by session.showError.collectAsState()
    var folderOpen by remember { mutableStateOf(false) }
    var picked by remember { mutableStateOf<android.net.Uri?>(null) }
    var preparing by remember { mutableStateOf(false) }
    val pickMedia = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> if (uri != null) picked = uri }
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) picked = uri }
    LaunchedEffect(showError) {
        val e = showError ?: return@LaunchedEffect
        android.widget.Toast.makeText(ctx, e, android.widget.Toast.LENGTH_LONG).show()
        session.showError.value = null
    }

    DisposableEffect(Unit) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
    // Once only (begin is): a screen drawn again after the phone turns doesn't start a second live.
    // A screen live begins here too, on screen, and asks to share the screen after (once by itself).
    LaunchedEffect(asked, cameraOk, micOk) {
        if (!asked) return@LaunchedEffect
        session.begin(micOk, cameraOk)
        if (sharing && !session.screenAsked) {
            session.screenAsked = true
            askToShare()
        }
    }
    LaunchedEffect(Unit) {
        while (true) {
            elapsed = (SystemClock.elapsedRealtime() - startedAt) / 1000
            delay(500)
        }
    }

    // The camera belongs to the live; this screen only lends it a preview while it is showing.
    val previewView = remember { PreviewView(ctx).apply { scaleType = PreviewView.ScaleType.FILL_CENTER } }
    DisposableEffect(camera, lifecycleOwner) {
        val watcher = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_START -> camera?.showPreview(previewView.surfaceProvider)
                Lifecycle.Event.ON_STOP -> camera?.showPreview(null) // to the background: the live goes on without it
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(watcher)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(watcher)
            camera?.showPreview(null)
        }
    }

    fun end() {
        if (ending) return
        ending = true
        scope.launch { withContext(Dispatchers.IO) { LiveHost.finish(session) } }
    }
    // Back shrinks the live to its floating window. Keyed on `full` so it registers again (and
    // so comes first) whenever the live is opened back up over whatever screen is underneath.
    key(full) { BackHandler(enabled = full) { onMinimize() } }

    Box(Modifier.liveLayer(full)) {
        // Something from the folder on show: between the controls at the top (and "Viewers see
        // this") and the chat at the bottom, never under them (a screenshot of a live, say, would
        // mix its own buttons with mine); I go small in the corner.
        val pip = full && (showing != null || extra != null)
        if (full) when (val x = extra) {
            // my whiteboard: I draw on it here, and viewers see each stroke
            is LiveExtra.Board -> BoardEditor(
                x, Modifier.fillMaxSize().padding(top = 128.dp, bottom = 132.dp),
                onFast = { session.fastInk(it) }, // the quick path, so viewers see it as it's drawn
            ) { session.showExtra(it) }
            // my note: tap it to change it
            is LiveExtra.Note -> NoteView(x, Modifier.fillMaxSize().padding(top = 136.dp, bottom = 132.dp).clickable { editingNote = x })
            null -> showing?.let { item ->
                ShownContent(item.kind, item.name, item.size, item.local, 1f, false, Modifier.fillMaxSize().padding(top = 136.dp, bottom = 132.dp))
            }
        }
        // The picture: full screen, small in the corner, or the floating window. Always this same
        // view, so the camera never restarts when it changes size.
        Box(
            when {
                pip -> Modifier.align(Alignment.BottomEnd).padding(end = 12.dp, bottom = 150.dp).size(96.dp, 170.dp).clip(RoundedCornerShape(12.dp))
                full -> Modifier.fillMaxSize()
                else -> Modifier.align(Alignment.BottomEnd).floating(108.dp, 192.dp, onExpand)
            },
        ) {
            if (sharing) {
                // My own screen: a picture of it here would only mirror itself.
                Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color(0xFF1B2533), Color(0xFF0B1118)))))
                if (full && !pip) Column(
                    Modifier.align(Alignment.Center).padding(horizontal = 32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(Icons.AutoMirrored.Filled.ScreenShare, null, tint = if (paused) Color(0xFFFFC857) else Color.White, modifier = Modifier.size(56.dp))
                    Spacer(Modifier.height(14.dp))
                    Text(
                        when {
                            !paused -> "You're sharing your screen"
                            shared -> "Screen sharing stopped"
                            else -> "Share your screen"
                        },
                        color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        when {
                            !paused -> "Open the game or app you want to show. Everything you share goes out, " +
                                "notifications too. Your live keeps going when you leave Denvion."
                            shared -> "The app you shared closed, or Android stopped sharing. You're still live: " +
                                "viewers see the last picture and hear you until you share again."
                            else -> "Android asks whether to share one app or the whole screen. " +
                                "Nothing from your screen goes out until you allow it."
                        },
                        color = Color(0xCCFFFFFF), fontSize = 14.sp, textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(18.dp))
                    Text(
                        when {
                            !paused -> "Go to my game"
                            shared -> "Share my screen again"
                            else -> "Share my screen"
                        },
                        color = LiveInk, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.clip(RoundedCornerShape(20.dp)).background(Color.White)
                            .clickable { if (paused) askToShare() else (ctx as? android.app.Activity)?.moveTaskToBack(true) }
                            .padding(horizontal = 20.dp, vertical = 10.dp),
                    )
                } else Icon(Icons.AutoMirrored.Filled.ScreenShare, null, tint = Color.White, modifier = Modifier.align(Alignment.Center).size(30.dp))
            } else if (cameraOk && cameras != 0) {
                AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
            } else if (full && !pip) {
                Text(
                    if (cameraOk) "This phone has no camera we can use" else "Camera permission is needed to go live", color = Color.White,
                    modifier = Modifier.align(Alignment.Center).padding(24.dp), textAlign = TextAlign.Center,
                )
            }
            if (!full) {
                Row(Modifier.align(Alignment.TopStart).padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    LivePill()
                }
                Row(
                    Modifier.align(Alignment.BottomStart).padding(6.dp).clip(RoundedCornerShape(6.dp)).background(Scrim)
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Filled.Visibility, null, tint = Color.White, modifier = Modifier.size(12.dp))
                    Spacer(Modifier.width(3.dp))
                    Text("${watching.size}", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }

        if (full) {
            // top: shrink, LIVE + time, viewers, end
            Row(Modifier.fillMaxWidth().padding(top = 36.dp, start = 4.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onMinimize, modifier = Modifier.padding(end = 4.dp).size(40.dp).clip(CircleShape).background(Scrim)) {
                    Icon(Icons.Filled.KeyboardArrowDown, "Shrink", tint = Color.White, modifier = Modifier.size(28.dp))
                }
                LivePill(if (ending) "ENDING" else if (session.mode == LiveMode.PUBLIC) "LIVE · PUBLIC" else "LIVE")
                Spacer(Modifier.width(8.dp))
                Text(clock(elapsed), color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(Scrim).padding(horizontal = 8.dp, vertical = 3.dp))
                Spacer(Modifier.width(8.dp))
                Row(
                    Modifier.clip(RoundedCornerShape(6.dp)).background(Scrim).padding(horizontal = 8.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Filled.Visibility, null, tint = Color.White, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("${watching.size}", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                }
                Spacer(Modifier.weight(1f))
                Text(
                    "End", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clip(RoundedCornerShape(16.dp)).background(LiveRed).clickable { confirmEnd = true }
                        .padding(horizontal = 16.dp, vertical = 7.dp),
                )
            }
            error?.let {
                Text(
                    it, color = Color.White, fontSize = 12.sp,
                    modifier = Modifier.align(Alignment.TopCenter).padding(top = 92.dp).clip(RoundedCornerShape(8.dp))
                        .background(Color(0xCCB3261E)).padding(horizontal = 10.dp, vertical = 5.dp),
                )
            }

            // bottom: chat (tap a message to kick out or ban who wrote it), the squad and who I
            // put out (tap to let them back in), then say / mute / flip
            Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(bottom = 28.dp)) {
                LiveChatList(chat, onTap = { m -> audience.firstOrNull { it.identityPub == m.from }?.let { removing = it } })
                Spacer(Modifier.height(10.dp))
                // the squad I picked; for a contacts or public live, whoever is watching now
                val chips = if (session.mode == LiveMode.PICK) audience else audience.filter { it.identityPub in watching }
                LazyRow(contentPadding = PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(chips, key = { it.identityPub }) { f ->
                        val here = f.identityPub in watching
                        Row(
                            Modifier.clip(RoundedCornerShape(18.dp)).background(Scrim).clickable { removing = f }
                                .padding(start = 10.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(Modifier.size(8.dp).clip(CircleShape).background(if (here) LiveGreen else LiveSub))
                            Spacer(Modifier.width(6.dp))
                            Text(f.name, color = Color.White, fontSize = 13.sp)
                            Spacer(Modifier.width(6.dp))
                            Icon(Icons.Filled.Close, "Kick out or ban ${f.name}", tint = Color(0xCCFFFFFF), modifier = Modifier.size(14.dp))
                        }
                    }
                    items(outHere, key = { "out-" + it.identityPub }) { f ->
                        val banned = bans.any { it.identityPub == f.identityPub }
                        Row(
                            Modifier.clip(RoundedCornerShape(18.dp)).background(Color(0x99B3261E)).clickable { lettingBack = f }
                                .padding(start = 9.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(Icons.Filled.Block, "Let ${f.name} back in", tint = Color.White, modifier = Modifier.size(14.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("${f.name} · ${if (banned) "banned" else "out"}", color = Color.White, fontSize = 13.sp)
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    LiveChatInput(enabled = !ending, onSend = { session.say(it) }, modifier = Modifier.weight(1f))
                    Spacer(Modifier.width(8.dp))
                    IconButton(onClick = { muted = !muted; session.encoder.muted = muted }, modifier = Modifier.size(46.dp).clip(CircleShape).background(Scrim)) {
                        Icon(if (muted) Icons.Filled.MicOff else Icons.Filled.Mic, if (muted) "Unmute" else "Mute", tint = Color.White)
                    }
                    if (!sharing && cameras > 1) {
                        Spacer(Modifier.width(8.dp))
                        IconButton(onClick = { camera?.flip() }, modifier = Modifier.size(46.dp).clip(CircleShape).background(Scrim)) {
                            Icon(Icons.Filled.Cameraswitch, if (back) "Front camera" else "Back camera", tint = Color.White)
                        }
                    }
                }
            }

            // what's on show: is it with the viewers yet, and stop showing it
            if (showing != null || extra != null) {
                val sent = showing?.let { sendingShow[it.id] }
                Row(
                    Modifier.align(Alignment.TopEnd).padding(top = 92.dp, end = 10.dp).clip(RoundedCornerShape(16.dp)).background(Scrim)
                        .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        if (sent != null) "Sending to viewers · ${(sent * 100).toInt()}%" else "Viewers see this",
                        color = Color.White, fontSize = 13.sp,
                    )
                    Spacer(Modifier.width(4.dp))
                    Icon(
                        Icons.Filled.Close, "Stop showing", tint = Color.White,
                        modifier = Modifier.size(30.dp).clip(CircleShape).clickable { session.stopShowing() }.padding(5.dp),
                    )
                }
            }
            // the folder, on the right
            if (folderOpen) LiveFolderPanel(
                folder, showing, sendingShow, preparing,
                modifier = Modifier.align(Alignment.CenterEnd).padding(end = 10.dp),
                onAddMedia = { runCatching { pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)) } },
                onAddFile = { runCatching { pickFile.launch(arrayOf("*/*")) } },
                extraOn = extra != null,
                onBoard = {
                    folderOpen = false
                    session.showExtra(session.lastBoard ?: LiveExtra.Board(newExtraId(), emptyList()))
                },
                onNote = {
                    folderOpen = false
                    editingNote = (extra as? LiveExtra.Note) ?: LiveExtra.Note("", "", 0)
                },
                onShow = { session.show(it); folderOpen = false },
                onStop = { session.stopShowing() },
                onDelete = { session.removeFromFolder(it) },
                onClose = { folderOpen = false },
            ) else LiveFolderButton(folder.size, Modifier.align(Alignment.CenterEnd).padding(end = 10.dp)) { folderOpen = true }
        }
    }

    picked?.let { uri ->
        val kind = remember(uri) { showKindOf(ctx.contentResolver.getType(uri) ?: "") }
        val name = remember(uri) { pickedName(ctx, uri) }
        ShowPickedDialog(
            name, kind,
            onPick = { save ->
                picked = null
                preparing = true
                scope.launch {
                    val made = withContext(Dispatchers.IO) { prepareShowItem(ctx, uri, save) }
                    preparing = false
                    made.onSuccess {
                        session.addToFolder(it)
                        session.show(it)
                        folderOpen = false
                    }.onFailure {
                        android.widget.Toast.makeText(ctx, it.message ?: "Couldn't add it", android.widget.Toast.LENGTH_LONG).show()
                    }
                }
            },
            onCancel = { picked = null },
        )
    }
    removing?.let { f ->
        KickOrBanDialog(
            f, public = session.mode == LiveMode.PUBLIC,
            onKick = { session.kick(f); removing = null },
            onBan = { session.ban(f); removing = null },
            onCancel = { removing = null },
        )
    }
    editingNote?.let { n ->
        NoteEditorDialog(
            n.takeIf { it.text.isNotEmpty() },
            onShow = { text, color ->
                session.showExtra(LiveExtra.Note(n.id.ifBlank { newExtraId() }, text, color))
                editingNote = null
            },
            onCancel = { editingNote = null },
        )
    }
    lettingBack?.let { f ->
        val banned = bans.any { it.identityPub == f.identityPub }
        AlertDialog(
            onDismissRequest = { lettingBack = null },
            title = { Text("Let ${f.name} back in?") },
            text = {
                Text(
                    when {
                        banned && session.mode == LiveMode.PUBLIC -> "This lifts the ban: they can watch this live again, and your next ones."
                        banned -> "This lifts the ban: this live shows on their phone again, and they're invited to your next ones."
                        session.mode == LiveMode.PUBLIC -> "They can watch this live again."
                        else -> "This live shows on their phone again, with the key in use now."
                    },
                )
            },
            confirmButton = { TextButton(onClick = { session.letBackIn(f); lettingBack = null }) { Text("Let back in") } },
            dismissButton = { TextButton(onClick = { lettingBack = null }) { Text("Cancel") } },
        )
    }
    if (confirmEnd) AlertDialog(
        onDismissRequest = { confirmEnd = false },
        title = { Text("End your live?") },
        text = {
            Text(
                if (session.mode == LiveMode.PICK) "Your squad gets a message with its fingerprint, recorded on the WCAHT chain as proof."
                else "Contacts who watched get a message with its fingerprint, recorded on the WCAHT chain as proof.",
            )
        },
        confirmButton = { TextButton(onClick = { confirmEnd = false; end() }) { Text("End live", color = LiveRed) } },
        dismissButton = { TextButton(onClick = { confirmEnd = false }) { Text("Keep going") } },
    )
}

/** One choice in the kick-out-or-ban sheet. */
@Composable
private fun RemoveChoice(title: String, sub: String, onPick: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color(0xFFF6F8FA))
            .clickable(onClick = onPick).padding(horizontal = 14.dp, vertical = 11.dp),
    ) {
        Text(title, color = LiveRed, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        Text(sub, color = LiveSub, fontSize = 12.sp)
    }
}

/** Tap a viewer or their message: kick them out of this live, or ban them from all my lives. */
@Composable
private fun KickOrBanDialog(f: LiveFriend, public: Boolean, onKick: () -> Unit, onBan: () -> Unit, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(f.name) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                RemoveChoice(
                    "Kick out",
                    if (public) "Their app closes this live and their messages stop. They can watch your next one."
                    else "Locked out of this live right away: the key changes. They can watch your next one.",
                    onKick,
                )
                RemoveChoice(
                    "Ban",
                    "Out of this live and every live of yours after it, until you lift it " +
                        "(Go live → Banned).",
                    onBan,
                )
                Text("Changed your mind? Tap their name at the bottom of your live to let them back in.", color = LiveSub, fontSize = 11.sp)
                if (public) Text(
                    "A public live isn't encrypted for one person: Denvion's app keeps them out, but a modified one could still watch.",
                    color = LiveSub, fontSize = 11.sp,
                )
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onCancel) { Text("Cancel") } },
    )
}

/** Watching a friend's live, with its chat. [full] false: a floating window over the app. */
@Composable
internal fun LiveWatchScreen(
    inv: LiveInvite,
    full: Boolean,
    onMinimize: () -> Unit,
    onExpand: () -> Unit,
    onClose: () -> Unit,
) {
    val ctx = LocalContext.current
    val view = LocalView.current
    val watch = remember(inv.stream) { LiveWatch(ctx, inv) }
    DisposableEffect(watch) {
        view.keepScreenOn = true
        onDispose {
            view.keepScreenOn = false
            watch.stop()
        }
    }
    key(full) { BackHandler(enabled = full) { onMinimize() } }
    val state by watch.state.collectAsState()
    val verified by watch.verified.collectAsState()
    val delayMs by watch.delayMs.collectAsState()
    val size by watch.size.collectAsState()
    val chat by watch.chat.collectAsState()
    val shown by watch.shown.collectAsState()
    // or a whiteboard or a note (LiveBoard.kt), and the board's quick path
    val extra by watch.extra.collectAsState()
    val fastInk by watch.fast.collectAsState()
    // Saving what the streamer shows (where they allow it): ids saved, or being saved.
    var saved by remember { mutableStateOf(setOf<String>()) }
    var saving by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    fun save(s: LiveWatch.Shown) {
        val f = s.file ?: return
        saving = s.meta.id
        scope.launch {
            val err = withContext(Dispatchers.IO) { saveShown(ctx, f, s.meta) }
            saving = null
            if (err == null) saved = saved + s.meta.id
            android.widget.Toast.makeText(ctx, err ?: "Saved to your phone", android.widget.Toast.LENGTH_SHORT).show()
        }
    }
    // Before Android 10 saving to the gallery needs the storage permission.
    var toSave by remember { mutableStateOf<LiveWatch.Shown?>(null) }
    val askStorage = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        toSave?.let { if (ok) save(it) else android.widget.Toast.makeText(ctx, "Saving needs storage permission", android.widget.Toast.LENGTH_SHORT).show() }
        toSave = null
    }
    val over = state == WatchState.ENDED || state == WatchState.REMOVED
    // Over (the live ended, or I was removed): the message shows for a moment, then the screen
    // closes by itself, full screen or floating. Full screen used to stay on the last picture until ✕.
    LaunchedEffect(over) {
        if (over) {
            delay(4000)
            onClose()
        }
    }

    Box(Modifier.liveLayer(full)) {
        val ratio = size?.let { (w, h) -> if (w > 0 && h > 0) w.toFloat() / h else null }
        val miniW = 110.dp
        val miniH = miniW / (ratio ?: (9f / 16f))
        // What the streamer is showing: between the name, signature and Save at the top and the
        // chat at the bottom, never under them; their picture goes small in the corner.
        val pip = full && (shown != null || extra != null)
        if (full) when (val x = extra) {
            is LiveExtra.Board -> BoardView(mergeFast(x, fastInk), Modifier.fillMaxSize().padding(top = 144.dp, bottom = 92.dp, start = 8.dp, end = 8.dp))
            is LiveExtra.Note -> NoteView(x, Modifier.fillMaxSize().padding(top = 144.dp, bottom = 92.dp))
            null -> shown?.let { s ->
                ShownContent(s.meta.kind, s.meta.name, s.meta.size, s.file, s.progress, s.failed, Modifier.fillMaxSize().padding(top = 144.dp, bottom = 92.dp))
            }
        }
        // The picture: full screen, small in the corner, or the floating window. Always this same view (and player).
        Box(
            when {
                pip -> Modifier.align(Alignment.BottomEnd).padding(end = 12.dp, bottom = 100.dp).size(miniW, miniH).clip(RoundedCornerShape(10.dp))
                full -> Modifier.fillMaxSize()
                else -> Modifier.align(Alignment.BottomEnd).floating(miniW, miniH, onExpand)
            },
        ) {
            AndroidView(
                factory = { c ->
                    TextureView(c).apply {
                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                                watch.attach(LivePlayer(Surface(st)))
                            }
                            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
                            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                watch.stop()
                                return true
                            }
                            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                        }
                    }
                },
                modifier = if (full) Modifier.align(Alignment.Center).let { if (ratio != null) it.fillMaxWidth().aspectRatio(ratio) else it.fillMaxSize() }
                else Modifier.fillMaxSize(),
            )
            if (!full) {
                Box(Modifier.align(Alignment.TopStart).padding(6.dp)) { LivePill(if (over) "ENDED" else "LIVE") }
                Icon(
                    Icons.Filled.Close, "Close", tint = Color.White,
                    modifier = Modifier.align(Alignment.TopEnd).padding(4.dp).size(26.dp).clip(CircleShape).background(Scrim)
                        .clickable(onClick = onClose).padding(4.dp),
                )
            }
        }

        if (full) {
            Column(Modifier.fillMaxWidth().padding(top = 36.dp, start = 4.dp, end = 8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onMinimize, modifier = Modifier.padding(end = 4.dp).size(40.dp).clip(CircleShape).background(Scrim)) {
                        Icon(Icons.Filled.KeyboardArrowDown, "Shrink", tint = Color.White, modifier = Modifier.size(28.dp))
                    }
                    LivePill(if (state == WatchState.LIVE || state == WatchState.CONNECTING) "LIVE" else "ENDED")
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text(inv.fromName, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                        if (inv.public) Text(
                            if (inv.contact) "Public live" else "Public live · not in your contacts",
                            color = Color(0xCCFFFFFF), fontSize = 11.sp, maxLines = 1,
                        )
                    }
                    IconButton(onClick = onClose, modifier = Modifier.size(40.dp).clip(CircleShape).background(Scrim)) {
                        Icon(Icons.Filled.Close, "Close", tint = Color.White, modifier = Modifier.size(24.dp))
                    }
                }
                Row(
                    Modifier.padding(start = 12.dp).clip(RoundedCornerShape(6.dp)).background(Scrim).padding(horizontal = 8.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        if (verified) Icons.Filled.Verified else Icons.Filled.Warning, null,
                        tint = if (verified) LiveGreen else Color(0xFFFFC107), modifier = Modifier.size(14.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        if (verified) "Signed by ${inv.fromName}" else "Couldn't verify all of it",
                        color = Color.White, fontSize = 12.sp,
                    )
                    if (state == WatchState.LIVE && delayMs in 0..60_000) {
                        Text("  ·  %.1f s behind".format(delayMs / 1000.0), color = Color(0xCCFFFFFF), fontSize = 12.sp)
                    }
                }
                if (inv.title.isNotBlank()) Text(
                    inv.title, color = Color.White, fontSize = 14.sp,
                    modifier = Modifier.padding(start = 12.dp, top = 6.dp).clip(RoundedCornerShape(10.dp))
                        .background(Scrim).padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
            // What's shown, if the streamer lets viewers keep it: save it to this phone.
            shown?.takeIf { it.meta.save && it.file != null }?.let { s ->
                val done = s.meta.id in saved
                Row(
                    Modifier.align(Alignment.TopEnd).padding(top = 100.dp, end = 12.dp).clip(RoundedCornerShape(18.dp))
                        .background(if (done) Scrim else Color.White)
                        .clickable(enabled = !done && saving == null) {
                            if (android.os.Build.VERSION.SDK_INT < 29 &&
                                ContextCompat.checkSelfPermission(ctx, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
                            ) {
                                toSave = s
                                askStorage.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                            } else save(s)
                        }
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(if (done) Icons.Filled.Check else Icons.Filled.Download, null, tint = if (done) Color.White else LiveInk, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        when {
                            done -> "Saved"
                            saving == s.meta.id -> "Saving…"
                            else -> "Save"
                        },
                        color = if (done) Color.White else LiveInk, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                    )
                }
            }
            val message = when (state) {
                WatchState.CONNECTING -> "Joining ${inv.fromName}'s live…"
                WatchState.REMOVED -> "You were removed from this live"
                WatchState.ENDED -> "${inv.fromName}'s live has ended"
                WatchState.LIVE -> null
            }
            message?.let {
                Text(
                    it, color = Color.White, fontSize = 16.sp, textAlign = TextAlign.Center,
                    modifier = Modifier.align(Alignment.Center).clip(RoundedCornerShape(12.dp)).background(Scrim)
                        .padding(horizontal = 18.dp, vertical = 12.dp),
                )
            }
            Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(bottom = 28.dp)) {
                LiveChatList(chat)
                Spacer(Modifier.height(10.dp))
                LiveChatInput(
                    enabled = state == WatchState.LIVE, onSend = { watch.say(it) },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                )
            }
        }
    }
}

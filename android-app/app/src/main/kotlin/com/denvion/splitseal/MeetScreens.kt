package com.denvion.splitseal

import android.Manifest
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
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
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.ScreenShare
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.ChatBubble
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Draw
import androidx.compose.material.icons.filled.EmojiEmotions
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.PersonRemove
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Delete
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import kotlinx.coroutines.launch
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.produceState
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.PanTool
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PresentToAll
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.VideocamOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.runtime.mutableFloatStateOf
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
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

/** While something is presented: its part of the height; the row of people has the rest. */
private const val STAGE_SHARE = 0.825f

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
    /** Opened from a group: invite its members (all picked, as many as a meeting holds). */
    group: LiveGroup? = null,
    onStart: (List<LiveFriend>, String) -> Unit,
) {
    val room = MEET_MAX_PEOPLE - 1
    val choices = group?.members ?: friends
    var picked by remember { mutableStateOf(preselected.take(room).toSet()) }
    var title by remember { mutableStateOf("") }
    BackHandler(onBack = onCancel)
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
            Text(
                if (group != null) "INVITE · EVERYONE IN “${group.name.uppercase()}”" else "INVITE",
                color = LiveSub, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            if (group != null && choices.size > room) Text(
                "A meeting holds $MEET_MAX_PEOPLE people: the first $room are picked.",
                color = LiveSub, fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp),
            )
            if (choices.isEmpty()) Text(
                "No contacts yet. Start it and share later, once you've added someone.",
                color = LiveSub, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp),
            )
        }
        LazyColumn(Modifier.weight(1f).padding(top = 6.dp)) {
            items(choices, key = { it.identityPub }) { f ->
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
            val squad = choices.filter { it.identityPub in picked }
            Text(
                when {
                    squad.isEmpty() -> "Start meeting"
                    group != null && squad.size == choices.size -> "Start meeting with ${group.name}"
                    else -> "Start meeting with ${squad.size}"
                },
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
        // a voice call asks only for the microphone (the camera, if already allowed, can be turned on in it)
        val want = if (session.call == CALL_VOICE) listOf(Manifest.permission.RECORD_AUDIO)
        else listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        val need = want.filter { !granted(it) }
        if (need.isEmpty()) {
            session.begin(micOk = granted(Manifest.permission.RECORD_AUDIO), camOk = granted(Manifest.permission.CAMERA))
        } else ask.launch(need.toTypedArray())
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
        if (ended.reason != null) {
            if (session.isCall) CallEnded(session, ended.reason) else MeetEnded(ended.reason) { MeetHost.close(session) }
        }
        return
    }
    // a call (Calls.kt) has its own screens: one other person, no chat, people or presenting
    if (!full) {
        // a call's bar is part of the app's own layout (MainActivity CallBar), not drawn over it
        if (!session.isCall) MeetPill(session, onExpand)
        return
    }
    if (session.isCall) CallFull(session, status, onMinimize) else MeetFull(session, status, onMinimize)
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
    val recSince by session.recording.collectAsState()
    val recBy by session.recordedBy.collectAsState()
    Box(Modifier.fillMaxWidth().padding(top = 40.dp, end = 12.dp), contentAlignment = Alignment.TopEnd) {
        Row(
            Modifier.shadow(8.dp, RoundedCornerShape(20.dp)).clip(RoundedCornerShape(20.dp)).background(MeetBg)
                .clickable(onClick = onExpand).padding(horizontal = 14.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(JoinGreen))
            Spacer(Modifier.width(8.dp))
            Text("Meeting · ${people.size.coerceAtLeast(1)}", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            if (recSince != null || recBy != null) {
                Spacer(Modifier.width(8.dp))
                RecBadge(null)
            }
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
    val presenting by session.presenting.collectAsState()
    val localShare by session.localShare.collectAsState()
    val shares by session.shares.collectAsState()
    val inkPage by session.inkPage.collectAsState()
    val deckView by session.deckView.collectAsState()
    val deckFast by session.deckFast.collectAsState()
    val chat by session.chat.collectAsState()
    val recSince by session.recording.collectAsState()
    val recBy by session.recordedBy.collectAsState()
    var confirmRecord by remember { mutableStateOf(false) }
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
    // someone the host tapped: mute them, or remove them
    var acting by remember { mutableStateOf<MeetPerson?>(null) }
    // a photo from the chat, full screen
    var viewing by remember { mutableStateOf<ChatFile?>(null) }
    var presentOpen by remember { mutableStateOf(false) }

    // The host's Present: Android's own pickers, then the meeting shows what was picked.
    val ctx = LocalContext.current
    val pickPhoto = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) session.presentPhoto(uri)
    }
    val pickVideo = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) session.presentVideo(uri)
    }
    val pickDoc = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val type = ctx.contentResolver.getType(uri).orEmpty()
        if (type == "application/pdf" || uri.toString().endsWith(".pdf", ignoreCase = true)) session.presentDoc(uri)
        else session.notice.value = "PowerPoint and Word files don't open here yet: save it as a PDF and present that, " +
            "or open it in its app and present Your screen"
    }
    val askScreen = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val grant = res.data
        if (res.resultCode == android.app.Activity.RESULT_OK && grant != null) session.askedForScreen(grant)
    }
    fun present(kind: MeetShareKind) {
        presentOpen = false
        runCatching {
            when (kind) {
                MeetShareKind.PHOTO -> pickPhoto.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                MeetShareKind.VIDEO -> pickVideo.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
                MeetShareKind.DOC -> pickDoc.launch(arrayOf("application/pdf", *OFFICE_TYPES))
                MeetShareKind.SCREEN -> {
                    val mpm = ctx.getSystemService(android.content.Context.MEDIA_PROJECTION_SERVICE) as android.media.projection.MediaProjectionManager
                    askScreen.launch(mpm.createScreenCaptureIntent())
                }
            }
        }.onFailure { session.notice.value = "Couldn't open that: ${it.message}" }
    }

    // Until the node's roster arrives, I'm the only one I know of.
    val me = people.firstOrNull { it.me }
        ?: MeetPerson(session.myId, "You", session.isHost, mic, cam, hand, me = true)
    val others = people.filter { !it.me }
    // Who presents (the host; me, if I do): the top three quarters show it, everyone else underneath.
    // (the host's document on this phone keeps the stage up through a reconnect's roster without them)
    val presenter = if (presenting != null) me else others.firstOrNull { it.share.isNotEmpty() }
        ?: deckView?.let { others.firstOrNull { it.host } }
    val stageKind = presenting?.kind ?: presenter?.let { MeetShareKind.of(it.share) } ?: deckView?.let { MeetShareKind.DOC }
    val stageTrack = if (presenting != null) localShare else presenter?.let { shares[it.id] }
    fun reactionOf(id: String) = reactions[id]?.takeIf { now - it.at < REACTION_MS }
    // keyed on the half-second tick, so the clock moves
    val elapsedS = remember(now) { (System.currentTimeMillis() - session.startedAt) / 1000 }

    @Composable
    fun tile(p: MeetPerson, modifier: Modifier, overlay: Boolean = false, small: Boolean = false) {
        val track = if (p.me) local else videos[p.id]
        MeetTile(
            p.copy(cam = if (p.me) cam else p.cam, mic = if (p.me) mic else p.mic, hand = if (p.me) hand else p.hand),
            track, mirror = p.me && front, speaking = speaker == p.id && others.isNotEmpty(),
            reaction = reactionOf(p.id), overlay = overlay, small = small,
            // the host taps someone's picture to mute or remove them
            modifier = if (session.isHost && !p.me) modifier.clickable { acting = p } else modifier,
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
                        // recorded: everyone sees it (the host also how long)
                        val since = recSince
                        if (since != null || recBy != null) {
                            Spacer(Modifier.width(8.dp))
                            RecBadge(since?.let { clock(((now - it) / 1000).coerceAtLeast(0)) })
                        }
                    }
                }
                // the host: everyone else muted in one tap (while presenting, say)
                if (session.isHost && others.any { it.mic }) Text(
                    "Mute all", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(end = 4.dp).clip(RoundedCornerShape(16.dp)).background(TileBg)
                        .clickable { session.muteAll() }.padding(horizontal = 12.dp, vertical = 7.dp),
                )
                // the host records the meeting (owner 2026-12-15); while it records, the same place stops it
                if (session.isHost) RecordButton(recording = recSince != null) {
                    if (recSince != null) session.stopRecording() else confirmRecord = true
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

            // what is presented, big on top; everyone in a slim row underneath (owner 12-05: the row a
            // third smaller than a quarter, so 17.5 % of the height, the rest for what is shown)
            if (presenter != null) Column(
                Modifier.weight(1f).fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                MeetStage(
                    presenter, stageKind, stageTrack, presenting, inkPage, deckView, deckFast,
                    onPage = { session.turnPage(it) }, onPlay = { session.playVideo(it) }, onStop = { session.stopPresenting() },
                    onInk = { id, items -> session.drawInk(id, items) }, inkItems = { session.inkItems(it) },
                    onInkFast = { session.inkFast(it) },
                    modifier = Modifier.weight(STAGE_SHARE).fillMaxWidth(),
                )
                LazyRow(Modifier.weight(1f - STAGE_SHARE).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(others + me, key = { it.id }) { p -> tile(p, Modifier.fillMaxHeight().aspectRatio(0.8f), small = true) }
                }
            }
            // everyone's pictures
            else Box(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)) {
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

            // my controls (the host has one more: Present, so they're a little smaller)
            val cs = if (session.isHost) 44.dp else 48.dp
            Row(
                Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 6.dp, bottom = 28.dp),
                horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically,
            ) {
                Control(if (mic) Icons.Filled.Mic else Icons.Filled.MicOff, if (mic) "Mute" else "Unmute", on = mic, size = cs) { session.setMic(!mic) }
                Control(
                    if (cam) Icons.Filled.Videocam else Icons.Filled.VideocamOff, if (cam) "Camera off" else "Camera on",
                    on = cam, enabled = local != null || cam, size = cs,
                ) { session.setCam(!cam) }
                Control(Icons.Filled.EmojiEmotions, "React", on = !reacting, size = cs) { reacting = !reacting }
                Control(Icons.Filled.PanTool, if (hand) "Lower hand" else "Raise hand", on = !hand, lit = hand, size = cs) { session.setHand(!hand) }
                Control(Icons.Filled.ChatBubble, "Chat", on = true, badge = unread, size = cs) { sheet = "chat" }
                if (session.isHost) Control(Icons.Filled.PresentToAll, "Present", on = true, lit = presenting != null, size = cs) {
                    presentOpen = !presentOpen
                }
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

        // A new chat message shows above the controls, on everyone's screen, for a few seconds
        // (owner 2026-12-06); a tap opens the chat.
        val wall = remember(now) { System.currentTimeMillis() }
        val recent = if (sheet == "chat") emptyList() else chat.filter { wall - it.at < CHAT_TICKER_MS }.takeLast(3)
        if (recent.isNotEmpty()) Column(
            // across the bottom of the pictures, just above the buttons (owner's sketch)
            Modifier.align(Alignment.BottomStart).fillMaxWidth()
                .padding(start = 14.dp, end = 14.dp, bottom = if (reacting) 160.dp else 100.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            for (m in recent) ChatTickerBubble(m) { sheet = "chat" }
        }

        when (sheet) {
            "chat" -> ChatSheet(session, onView = { viewing = it }) { sheet = null }
            "people" -> PeopleSheet(session, people, onInvite = { sheet = "invite" }, onRemove = { removing = it }) { sheet = null }
            "invite" -> InviteSheet(session, people) { sheet = null }
        }
        PresentSheet(presentOpen, presenting, onPick = { present(it) }, onStop = {
            presentOpen = false
            session.stopPresenting()
        }) { presentOpen = false }
        viewing?.let { f -> ChatFilePhotoView(f, onClose = { viewing = null }, onOpen = { openExternally(ctx, f.path, f.mime) }) }
    }

    if (confirmRecord) AlertDialog(
        onDismissRequest = { confirmRecord = false },
        title = { Text("Record this meeting?") },
        text = {
            Text(
                "Everyone in the meeting sees that it's being recorded. The recording stays on this phone " +
                    "until you save it, share it or delete it.",
            )
        },
        confirmButton = {
            TextButton(onClick = { confirmRecord = false; session.startRecording() }) {
                Text("Start recording", color = LiveRed, fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = { TextButton(onClick = { confirmRecord = false }) { Text("Cancel") } },
    )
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
    acting?.let { tapped ->
        val p = people.firstOrNull { it.id == tapped.id } ?: tapped
        AlertDialog(
            onDismissRequest = { acting = null },
            title = { Text(p.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            text = {
                Column {
                    HostAction(if (p.mic) "Mute" else "Muted", Icons.Filled.MicOff, LiveInk, enabled = p.mic) {
                        session.mute(p.id)
                        acting = null
                    }
                    HostAction("Remove from the meeting", Icons.Filled.PersonRemove, LiveRed) {
                        removing = p
                        acting = null
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { acting = null }) { Text("Cancel") } },
        )
    }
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

/** Red for "recording" on the dark meeting screen. */
private val RecRed = Color(0xFFFF4D4F)

/** "● REC", and how long when it's my recording. */
@Composable
private fun RecBadge(time: String?) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(7.dp).clip(CircleShape).background(RecRed))
        Spacer(Modifier.width(4.dp))
        Text(if (time != null) "REC $time" else "REC", color = RecRed, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

/** Record: a red dot in a white ring; while recording, a red square (stop). */
@Composable
private fun RecordButton(recording: Boolean, onClick: () -> Unit) {
    IconButton(
        onClick = onClick,
        modifier = Modifier.semantics { contentDescription = if (recording) "Stop recording" else "Record the meeting" },
    ) {
        Box(Modifier.size(24.dp).border(2.dp, Color.White, CircleShape), contentAlignment = Alignment.Center) {
            Box(Modifier.size(if (recording) 9.dp else 12.dp).clip(if (recording) RoundedCornerShape(2.dp) else CircleShape).background(RecRed))
        }
    }
}

/**
 * A finished meeting recording (owner 2026-12-15: "add option to record and save option too"):
 * Save to phone (Movies › Denvion), Share, or Delete. It shows over everything while one waits,
 * in the meeting or after it. "Later" keeps it in the app; the box comes back when the app next
 * starts, so a recording is never lost unseen.
 */
@Composable
internal fun MeetRecordingPrompt() {
    val ctx = LocalContext.current
    val waiting by MeetRecordings.waiting.collectAsState()
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { MeetRecordings.scan(ctx.applicationContext) } }
    var later by remember { mutableStateOf(emptySet<String>()) }
    var deleting by remember { mutableStateOf<java.io.File?>(null) }
    var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val f = waiting.firstOrNull { it.path !in later } ?: return
    val about by produceState<String?>(null, f) { value = withContext(Dispatchers.IO) { MeetRecordings.describe(f) } }
    fun toast(t: String) = android.widget.Toast.makeText(ctx, t, android.widget.Toast.LENGTH_SHORT).show()
    fun save() {
        saving = true
        scope.launch {
            var inGroup = false
            val why = withContext(Dispatchers.IO) {
                inGroup = RoomFiles.has(ctx, f.path)
                saveShown(ctx, f, ShowMeta("", ShowKind.VIDEO, "video/mp4", f.name, f.length(), true, emptyList()))
                    .also { if (it == null) MeetRecordings.saved(ctx.applicationContext, f) }
            }
            saving = false
            toast(why ?: if (inGroup) "Saved to Movies › Soonloop, and kept in the group's folder" else "Saved to Movies › Soonloop")
        }
    }
    // before Android 10 saving into the phone's folders needs the storage permission
    val askStorage = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) save() else toast("Saving needs permission to use the phone's storage")
    }
    AlertDialog(
        onDismissRequest = {}, // a choice, or Later
        title = { Text("Meeting recording") },
        text = {
            Column {
                Text(f.nameWithoutExtension, color = LiveInk, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                about?.let { Text(it, color = LiveSub, fontSize = 13.sp, modifier = Modifier.padding(top = 2.dp)) }
                Spacer(Modifier.height(10.dp))
                if (saving) Row(Modifier.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(12.dp))
                    Text("Saving to your phone…", color = LiveInk, fontSize = 15.sp)
                } else {
                    HostAction("Save to phone", Icons.Filled.Download, LiveInk) {
                        val need = android.os.Build.VERSION.SDK_INT < 29 &&
                            ContextCompat.checkSelfPermission(ctx, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
                        if (need) askStorage.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE) else save()
                    }
                    HostAction("Share", Icons.Filled.Share, LiveInk) { shareMeetFile(ctx, f.path, "video/mp4") }
                    HostAction("Delete", Icons.Filled.Delete, LiveRed) { deleting = f }
                }
            }
        },
        confirmButton = {},
        dismissButton = { if (!saving) TextButton(onClick = { later = later + f.path }) { Text("Later") } },
    )
    deleting?.let { d ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete this recording?") },
            text = { Text("It's only on this phone, so it can't be brought back.") },
            confirmButton = {
                TextButton(onClick = {
                    deleting = null
                    scope.launch { withContext(Dispatchers.IO) { MeetRecordings.forget(ctx.applicationContext, d) } }
                }) { Text("Delete", color = LiveRed, fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
        )
    }
}

/** How long a chat message shows above the controls. */
private const val CHAT_TICKER_MS = 6_000L

/** A chat message above the controls: who, the first two lines, and a photo or video small (owner 2026-12-06). */
@Composable
private fun ChatTickerBubble(m: MeetChat, onOpen: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Color(0xD91B222B))
            .clickable(onClick = onOpen).padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Avatar(m.name, 26.dp)
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(m.name, color = Color(0xFF8FC9FF), fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            Text(m.text, color = Color.White, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        m.file?.takeIf { it.isImage || it.isVideo }?.let { f ->
            Spacer(Modifier.width(8.dp))
            TickerThumb(m, f)
        }
    }
}

/** The photo (or the video's first frame) small: the picture the message carried, at once. */
@Composable
private fun TickerThumb(m: MeetChat, f: MeetFile) {
    val pic by produceState<ImageBitmap?>(null, f.thumb, m.path, m.progress >= 1f) {
        value = withContext(Dispatchers.IO) {
            val file = java.io.File(m.path)
            when {
                f.thumb.isNotBlank() -> runCatching {
                    val b = android.util.Base64.decode(f.thumb, android.util.Base64.NO_WRAP)
                    android.graphics.BitmapFactory.decodeByteArray(b, 0, b.size)?.asImageBitmap()
                }.getOrNull()
                f.isImage && m.path.isNotBlank() && file.exists() && (m.mine || m.progress >= 1f) -> decodeForScreen(file, 160)?.asImageBitmap()
                else -> null
            }
        }
    }
    Box(Modifier.size(46.dp).clip(RoundedCornerShape(8.dp)).background(Color(0xFF2A323C)), contentAlignment = Alignment.Center) {
        pic?.let { Image(it, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
        if (f.isVideo) Icon(Icons.Filled.PlayArrow, null, tint = Color.White, modifier = Modifier.size(20.dp))
    }
}

/** One line of the host's menu for someone in the meeting. */
@Composable
private fun HostAction(label: String, icon: ImageVector, tint: Color, enabled: Boolean = true, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = if (enabled) tint else LiveSub, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(14.dp))
        Text(label, color = if (enabled) tint else LiveSub, fontSize = 16.sp)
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
    size: Dp = 48.dp,
    onClick: () -> Unit,
) {
    Box {
        Box(
            Modifier.size(size).clip(CircleShape)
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
    /** In the row under what is presented: smaller name, initials and reaction. */
    small: Boolean = false,
) {
    val shape = RoundedCornerShape(if (small) 12.dp else 14.dp)
    Box(
        modifier.clip(shape).background(TileBg)
            .then(if (speaking) Modifier.border(2.dp, MeetBlue, shape) else Modifier),
    ) {
        if (track != null && p.cam) {
            MeetVideo(track, mirror, overlay, Modifier.fillMaxSize())
        } else {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Avatar(p.name, if (small) 40.dp else if (overlay) 48.dp else 72.dp) }
        }
        Row(
            Modifier.align(Alignment.BottomStart).padding(if (small) 5.dp else 8.dp).clip(RoundedCornerShape(8.dp))
                .background(Color(0x99000000)).padding(horizontal = if (small) 6.dp else 8.dp, vertical = if (small) 2.dp else 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!p.mic) {
                Icon(Icons.Filled.MicOff, "Muted", tint = Color.White, modifier = Modifier.size(13.dp))
                Spacer(Modifier.width(4.dp))
            }
            if (!overlay) Text(
                if (small) p.name else p.name + if (p.host && !p.me) " · host" else "", color = Color.White, fontSize = if (small) 11.sp else 12.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            ) else if (p.mic) Text("You", color = Color.White, fontSize = 11.sp)
        }
        if (p.hand) Box(
            Modifier.align(Alignment.TopStart).padding(8.dp).clip(CircleShape).background(Color(0xFFFFC233)).padding(6.dp),
        ) { Icon(Icons.Filled.PanTool, "Hand raised", tint = LiveInk, modifier = Modifier.size(15.dp)) }
        if (reaction != null) Text(reaction.emoji, fontSize = if (overlay || small) 30.sp else 48.sp, modifier = Modifier.align(Alignment.Center))
    }
}

private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

/** A person's video, drawn by WebRTC straight onto a surface (no copies through Compose). */
@Composable
internal fun MeetVideo(track: VideoTrack, mirror: Boolean, overlay: Boolean, modifier: Modifier, fit: Boolean = false) {
    val ctx = LocalContext.current
    // fit: the picture's shape (width / height), from its first frame
    var aspect by remember { mutableFloatStateOf(0f) }
    val renderer = remember(overlay, fit) {
        SurfaceViewRenderer(ctx).apply {
            val events = if (!fit) null else object : RendererCommon.RendererEvents {
                override fun onFirstFrameRendered() {}
                override fun onFrameResolutionChanged(w: Int, h: Int, rotation: Int) {
                    if (w <= 0 || h <= 0) return
                    val a = if (rotation % 180 == 0) w.toFloat() / h else h.toFloat() / w
                    // not post(): this view isn't attached until the shape is known, so its posts wait forever
                    mainHandler.post { aspect = a }
                }
            }
            init(MeetRtc.egl.eglBaseContext, events)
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
    if (!fit) {
        AndroidView(factory = { renderer }, modifier = modifier, update = { it.setMirror(mirror) })
        return
    }
    // What is presented is shown whole, centred on black. The renderer always fills (and crops to)
    // the size it is laid out at, and keeps the size of its first layout for its surface: so it is
    // laid out only once the picture's shape is known, at exactly that shape.
    Box(modifier, contentAlignment = Alignment.Center) {
        if (aspect > 0f) AndroidView(factory = { renderer }, modifier = Modifier.aspectRatio(aspect), update = { it.setMirror(mirror) })
    }
}

// ───────────────────────────── presenting ─────────────────────────────────────

/** Offered with Document: picked, they are explained (only a PDF opens here). */
private val OFFICE_TYPES = arrayOf(
    "application/vnd.ms-powerpoint",
    "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    "application/msword",
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
)

private fun shareIcon(kind: MeetShareKind?): ImageVector = when (kind) {
    MeetShareKind.PHOTO -> Icons.Filled.Image
    MeetShareKind.VIDEO -> Icons.Filled.Movie
    MeetShareKind.DOC -> Icons.Filled.Description
    MeetShareKind.SCREEN, null -> Icons.AutoMirrored.Filled.ScreenShare
}

/**
 * What is presented, big, on the top three quarters of the meeting. The presenter's own controls on
 * it; on a photo or a document page, Draw (owner 12-06): the whiteboard's tools over the picture, and
 * what's drawn goes onto it for everyone ([MeetSession.drawInk]).
 */
@Composable
private fun MeetStage(
    presenter: MeetPerson,
    kind: MeetShareKind?,
    track: VideoTrack?,
    mine: MeetPresenting?,
    ink: MeetInkPage?,
    /** The host's document on this phone (MeetDeck.kt), shown in place of the video once it's here. */
    deck: MeetDeckView?,
    deckFast: List<BoardItem>,
    onPage: (Int) -> Unit,
    onPlay: (Boolean) -> Unit,
    onStop: () -> Unit,
    onInk: (String, List<BoardItem>) -> Unit,
    inkItems: (String) -> List<BoardItem>,
    onInkFast: (String) -> Unit,
    modifier: Modifier,
) {
    val ownCopy = mine == null && deck != null && (kind == MeetShareKind.DOC || kind == MeetShareKind.PHOTO)
    val canDraw = ink != null && (mine?.kind == MeetShareKind.DOC || mine?.kind == MeetShareKind.PHOTO)
    var drawing by remember(mine?.kind) { mutableStateOf(false) }
    // the pen as picked stays from page to page
    val pen = remember { BoardTools() }

    @Composable
    fun controls(mine: MeetPresenting, modifier: Modifier) {
        Row(
            modifier.clip(RoundedCornerShape(24.dp)).background(Color(0xE61E242C)).padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (mine.kind == MeetShareKind.DOC) {
                IconButton(onClick = { onPage(-1) }, enabled = mine.page > 0) {
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, "Page before", tint = if (mine.page > 0) Color.White else MeetSub)
                }
                Text("${mine.page + 1} / ${mine.pages}", color = Color.White, fontSize = 13.sp, fontFamily = FontFamily.Monospace)
                IconButton(onClick = { onPage(1) }, enabled = mine.page < mine.pages - 1) {
                    Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, "Next page", tint = if (mine.page < mine.pages - 1) Color.White else MeetSub)
                }
            }
            if (mine.kind == MeetShareKind.VIDEO) IconButton(onClick = { onPlay(!mine.playing) }) {
                Icon(if (mine.playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, if (mine.playing) "Pause" else "Play", tint = Color.White)
            }
            // draw on it: the pen lit while the tools are up
            if (canDraw) Box(
                Modifier.padding(horizontal = 2.dp).size(38.dp).clip(CircleShape)
                    .background(if (drawing) Color.White else Color.Transparent).clickable { drawing = !drawing },
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Filled.Draw, if (drawing) "Done drawing" else "Draw on it", tint = if (drawing) LiveInk else Color.White, modifier = Modifier.size(21.dp))
            }
            Text(
                "Stop presenting", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(start = 4.dp).clip(RoundedCornerShape(18.dp)).background(LiveRed)
                    .clickable(onClick = onStop).padding(horizontal = 14.dp, vertical = 8.dp),
            )
        }
    }

    if (canDraw && drawing && ink != null && mine != null) {
        // drawing: the tools on top, the picture with its drawing under them (as everyone sees it), my controls under it
        Column(modifier.clip(RoundedCornerShape(14.dp)).background(Color.Black), horizontalAlignment = Alignment.CenterHorizontally) {
            // a fresh editor for each page (as iOS's .id): nothing of one page's drawing or typing lingers on the next
            key(ink.id) {
                BoardEditor(
                    LiveExtra.Board(ink.id, inkItems(ink.id)), Modifier.weight(1f).fillMaxWidth().padding(bottom = 4.dp),
                    ratio = ink.ratio, paper = ink.paper, every = 60L, tools = pen, onFast = onInkFast,
                ) { onInk(ink.id, it.items) }
            }
            controls(mine, Modifier.padding(bottom = 8.dp))
        }
    } else Box(modifier.clip(RoundedCornerShape(14.dp)).background(Color.Black)) {
        when {
            // my own screen inside my own screen would only repeat itself: say so instead
            mine?.kind == MeetShareKind.SCREEN -> Column(
                Modifier.align(Alignment.Center).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(Icons.AutoMirrored.Filled.ScreenShare, null, tint = Color.White, modifier = Modifier.size(52.dp))
                Spacer(Modifier.height(12.dp))
                Text("You're sharing your screen", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(4.dp))
                Text(
                    "Everyone sees what's on it. Open any app (PowerPoint too) to show it; come back here to stop.",
                    color = MeetSub, fontSize = 13.sp, textAlign = TextAlign.Center,
                )
            }
            // the document on this phone: the page drawn here, sharp, with the host's ink (no video on the way)
            ownCopy && deck != null -> PageView(
                deck.paper, deck.ratio, mergeFast(LiveExtra.Board(deck.board, deck.items), deckFast).items, Modifier.fillMaxSize(),
            )
            track != null -> MeetVideo(track, mirror = false, overlay = false, modifier = Modifier.fillMaxSize(), fit = true)
            else -> Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator(color = Color.White, strokeWidth = 2.dp, modifier = Modifier.size(26.dp))
                Spacer(Modifier.height(10.dp))
                Text("Getting ${presenter.name}'s ${kind?.label?.removePrefix("a ")?.removePrefix("their ") ?: "picture"}…", color = MeetSub, fontSize = 13.sp)
            }
        }
        // who presents what
        Row(
            Modifier.align(Alignment.TopStart).padding(8.dp).clip(RoundedCornerShape(8.dp))
                .background(Color(0x99000000)).padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(shareIcon(kind), null, tint = Color.White, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(6.dp))
            Text(
                if (mine != null) "You're presenting ${if (mine.kind == MeetShareKind.SCREEN) "your screen" else mine.kind.label}"
                else "${presenter.name} is presenting ${kind?.label ?: ""}".trim() +
                    if (ownCopy && deck != null && deck.pages > 1) " · ${deck.page + 1} / ${deck.pages}" else "",
                color = Color.White, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        if (mine != null) controls(mine, Modifier.align(Alignment.BottomCenter).padding(10.dp))
    }
}

/** The host's Present: slides up from the bottom with what can be shown to everyone. */
@Composable
private fun PresentSheet(
    open: Boolean,
    presenting: MeetPresenting?,
    onPick: (MeetShareKind) -> Unit,
    onStop: () -> Unit,
    onClose: () -> Unit,
) {
    if (open) BackHandler(onBack = onClose)
    Box(Modifier.fillMaxSize()) {
        AnimatedVisibility(open, enter = fadeIn(tween(220)), exit = fadeOut(tween(220))) {
            Box(
                Modifier.fillMaxSize().background(SheetScrim)
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClose),
            )
        }
        AnimatedVisibility(
            open, modifier = Modifier.align(Alignment.BottomCenter),
            enter = slideInVertically(spring(dampingRatio = 0.82f, stiffness = Spring.StiffnessMediumLow)) { it } + fadeIn(tween(160)),
            exit = slideOutVertically(tween(220)) { it } + fadeOut(tween(220)),
        ) {
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)).background(Color.White)
                    // a tap on the sheet stays on it (the dimmed area above closes it)
                    .pointerInput(Unit) { detectTapGestures { } }
                    .padding(bottom = 30.dp),
            ) {
                Box(
                    Modifier.align(Alignment.CenterHorizontally).padding(top = 10.dp).size(width = 40.dp, height = 4.dp)
                        .clip(CircleShape).background(Color(0xFFD5DBE1)),
                )
                Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Present to everyone", color = LiveInk, fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    IconButton(onClick = onClose) { Icon(Icons.Filled.Close, "Close", tint = LiveInk) }
                }
                Text(
                    "It fills the top of everyone's screen, with all of you in a row underneath.",
                    color = MeetSub, fontSize = 13.sp, modifier = Modifier.padding(start = 20.dp, end = 20.dp, bottom = 14.dp),
                )
                val kinds = MeetShareKind.values().toList()
                Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    kinds.chunked(2).forEachIndexed { row, pair ->
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            pair.forEachIndexed { col, k ->
                                PresentOption(k, row * 2 + col, on = presenting?.kind == k, modifier = Modifier.weight(1f)) { onPick(k) }
                            }
                        }
                    }
                }
                if (presenting != null) Row(
                    Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp).fillMaxWidth().clip(RoundedCornerShape(14.dp))
                        .border(1.5.dp, LiveRed, RoundedCornerShape(14.dp)).clickable(onClick = onStop).padding(vertical = 13.dp),
                    horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Filled.Close, null, tint = LiveRed, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Stop presenting", color = LiveRed, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

/** One thing to present: pops in after the sheet, one after another. */
@Composable
private fun PresentOption(kind: MeetShareKind, index: Int, on: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val (title, sub, colour) = when (kind) {
        MeetShareKind.PHOTO -> Triple("Photo", "From your gallery", Color(0xFF2F9BF0))
        MeetShareKind.VIDEO -> Triple("Video", "Plays for everyone", Color(0xFFE5484D))
        MeetShareKind.DOC -> Triple("Document", "A PDF, page by page (slides: save as PDF)", Color(0xFFF59E0B))
        MeetShareKind.SCREEN -> Triple("Your screen", "Any app, PowerPoint too", Color(0xFF2FB463))
    }
    val shown = remember { MutableTransitionState(false).apply { targetState = true } }
    val delay = 90 + 60 * index
    AnimatedVisibility(
        shown, modifier,
        enter = scaleIn(tween(280, delayMillis = delay), initialScale = 0.7f) + fadeIn(tween(280, delayMillis = delay)),
    ) {
        Column(
            Modifier.clip(RoundedCornerShape(18.dp)).background(if (on) colour.copy(alpha = 0.12f) else Color(0xFFF3F6F9))
                .then(if (on) Modifier.border(1.5.dp, colour, RoundedCornerShape(18.dp)) else Modifier)
                .clickable(onClick = onClick).padding(vertical = 16.dp, horizontal = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(Modifier.size(52.dp).clip(CircleShape).background(colour), contentAlignment = Alignment.Center) {
                Icon(shareIcon(kind), null, tint = Color.White, modifier = Modifier.size(26.dp))
            }
            Spacer(Modifier.height(10.dp))
            Text(title, color = LiveInk, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(2.dp))
            Text(
                if (on) "Showing now · tap to change" else sub, color = MeetSub, fontSize = 12.sp, textAlign = TextAlign.Center,
                minLines = 2, maxLines = 2, overflow = TextOverflow.Ellipsis, // every card the same height
            )
        }
    }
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

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ChatSheet(session: MeetSession, onView: (ChatFile) -> Unit, onClose: () -> Unit) {
    val chat by session.chat.collectAsState()
    // a message pressed and held (or a file's ⋮): open, save, share, copy
    var menuFor by remember { mutableStateOf<MeetChat?>(null) }
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val state = rememberLazyListState()
    var draft by remember { mutableStateOf("") }
    // The + panel (MainActivity's, as in a chat), in the keyboard's place under the message box.
    var attachOpen by remember { mutableStateOf(false) }
    var fullSize by remember { mutableStateOf(false) }
    val ctx = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    LaunchedEffect(chat.size) {
        session.chatSeen()
        if (chat.isNotEmpty()) state.animateScrollToItem(chat.size - 1)
    }
    fun send() {
        val why = session.say(draft)
        if (why != null) android.widget.Toast.makeText(ctx, why, android.widget.Toast.LENGTH_SHORT).show() else draft = ""
    }
    // What's picked goes at once, with what's typed as its caption.
    fun sendPicked(uri: android.net.Uri, nameHint: String = "", mimeHint: String = "", drop: java.io.File? = null) {
        attachOpen = false
        session.sendFile(uri, draft, fullSize, nameHint, mimeHint, drop)
        draft = ""
    }
    val pickMedia = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> if (uri != null) sendPicked(uri) }
    val pickDoc = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) sendPicked(uri) }
    // The camera: one app at a time can use it, so the meeting's camera pauses while the phone's
    // camera app takes the photo, and comes back after.
    var shot by remember { mutableStateOf<java.io.File?>(null) }
    var camWasOn by remember { mutableStateOf(false) }
    val takePicture = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        if (camWasOn) session.setCam(true)
        val f = shot
        shot = null
        if (ok && f != null && f.length() > 0) sendPicked(android.net.Uri.fromFile(f), "Photo.jpg", "image/jpeg", drop = f)
        else f?.delete()
    }
    fun openCamera() {
        attachOpen = false
        val f = java.io.File(java.io.File(ctx.filesDir, "capture").apply { mkdirs() }, "meet-${System.currentTimeMillis()}.jpg")
        shot = f
        camWasOn = session.cam.value
        if (camWasOn) session.setCam(false)
        runCatching {
            takePicture.launch(androidx.core.content.FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f))
        }.onFailure {
            if (camWasOn) session.setCam(true)
            session.notice.value = "There's no camera app to take it with"
        }
    }
    Sheet("Chat", onClose) {
        Column(Modifier.fillMaxSize()) {
            if (chat.isEmpty()) Text(
                "Messages, photos, videos and files here are only for the people in this meeting, encrypted end to end.",
                color = LiveSub, fontSize = 13.sp, textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().weight(1f).padding(32.dp),
            ) else LazyColumn(Modifier.weight(1f), state = state, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
                items(chat, key = { it.n }) { m ->
                    Column(
                        Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        horizontalAlignment = if (m.mine) Alignment.End else Alignment.Start,
                    ) {
                        if (!m.mine) Text(m.name, color = LiveSub, fontSize = 11.sp, modifier = Modifier.padding(start = 4.dp, bottom = 2.dp))
                        val f = m.file
                        if (f != null) MeetFileBubble(m, f, onMenu = { menuFor = m }) {
                            if (f.isImage) onView(ChatFile("meet-${m.n}", m.path, f.mime, f.name, f.size, m.at, m.name, asFile = false))
                            else openExternally(ctx, m.path, f.mime)
                        }
                        // the caption under a file (its label alone says nothing the picture doesn't)
                        if (f == null || m.text != f.label()) Text(
                            m.text, color = if (m.mine) Color.White else LiveInk, fontSize = 15.sp,
                            modifier = Modifier.padding(top = if (f != null) 4.dp else 0.dp).clip(RoundedCornerShape(16.dp))
                                .combinedClickable(onClick = {}, onLongClick = { menuFor = m })
                                .background(if (m.mine) MeetBlue else Color(0xFFF1F4F7)).padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, top = 6.dp, bottom = if (attachOpen) 6.dp else 20.dp), verticalAlignment = Alignment.CenterVertically) {
                // + : photos, the camera, documents… as in a chat. A keyboard while its panel is open.
                IconButton(onClick = {
                    if (attachOpen) attachOpen = false
                    else {
                        keyboard?.hide()
                        focus.clearFocus()
                        attachOpen = true
                    }
                }) {
                    if (attachOpen) Icon(Icons.Outlined.Keyboard, "Keyboard", tint = MeetBlue, modifier = Modifier.size(25.dp))
                    else Icon(Icons.Filled.Add, "Attach", tint = LiveSub, modifier = Modifier.size(26.dp))
                }
                Box(Modifier.weight(1f).clip(RoundedCornerShape(20.dp)).background(Color(0xFFF1F4F7)).padding(horizontal = 14.dp, vertical = 10.dp)) {
                    if (draft.isEmpty()) Text("Message everyone", color = LiveSub, fontSize = 15.sp)
                    BasicTextField(
                        draft, { draft = it.take(MEET_CHAT_MAX) },
                        textStyle = TextStyle(color = LiveInk, fontSize = 15.sp), cursorBrush = SolidColor(MeetBlue), maxLines = 4,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send), keyboardActions = KeyboardActions(onSend = { send() }),
                        // typing again puts the panel away
                        modifier = Modifier.fillMaxWidth().onFocusChanged { if (it.isFocused) attachOpen = false },
                    )
                }
                IconButton(onClick = { send() }, enabled = draft.isNotBlank()) {
                    Icon(Icons.AutoMirrored.Filled.Send, "Send", tint = if (draft.isNotBlank()) MeetBlue else LiveSub)
                }
            }
            if (attachOpen) AttachPanel(
                onPhotos = { pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)) },
                onCamera = { openCamera() },
                onDocument = { pickDoc.launch(arrayOf("*/*")) },
                onPickRecent = { sendPicked(it) },
                fullSize = fullSize,
                onFullSize = { fullSize = it },
                onDismiss = { attachOpen = false },
            )
        }
    }
    menuFor?.let { m ->
        val f = m.file
        val ready = f != null && m.path.isNotBlank() && m.progress >= 1f && !m.failed
        val words = if (f == null) m.text else m.text.takeIf { it != f.label() }.orEmpty()
        fun toast(t: String) = android.widget.Toast.makeText(ctx, t, android.widget.Toast.LENGTH_SHORT).show()
        AlertDialog(
            onDismissRequest = { menuFor = null },
            title = { Text(f?.name ?: m.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            text = {
                Column {
                    if (f != null && ready) {
                        HostAction("Open", Icons.AutoMirrored.Filled.OpenInNew, LiveInk) {
                            menuFor = null
                            if (f.isImage) onView(ChatFile("meet-${m.n}", m.path, f.mime, f.name, f.size, m.at, m.name, asFile = false))
                            else openExternally(ctx, m.path, f.mime)
                        }
                        HostAction("Save to phone", Icons.Filled.Download, LiveInk) {
                            menuFor = null
                            scope.launch {
                                val why = withContext(Dispatchers.IO) { saveMeetFile(ctx, m.path, f) }
                                toast(why ?: "Saved to ${savedWhere(f)}")
                            }
                        }
                        HostAction("Share", Icons.Filled.Share, LiveInk) {
                            menuFor = null
                            shareMeetFile(ctx, m.path, f.mime)
                        }
                    }
                    if (f != null && !ready) Text(
                        if (m.failed) "It didn't come through." else "Still on its way…",
                        color = LiveSub, fontSize = 14.sp, modifier = Modifier.padding(vertical = 8.dp),
                    )
                    if (words.isNotBlank()) {
                        HostAction("Copy text", Icons.Filled.ContentCopy, LiveInk) {
                            menuFor = null
                            clipboard.setText(AnnotatedString(words))
                            toast("Copied")
                        }
                        if (f == null) HostAction("Share text", Icons.Filled.Share, LiveInk) {
                            menuFor = null
                            shareText(ctx, words)
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { menuFor = null }) { Text("Cancel") } },
        )
    }
}

/**
 * A photo, video or file in the meeting chat: its picture (or name), and how far it is. Tap opens
 * it; press and hold, or its ⋮, for save / share ([onMenu]).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MeetFileBubble(m: MeetChat, f: MeetFile, onMenu: () -> Unit, onOpen: () -> Unit) {
    val ready = m.path.isNotBlank() && m.progress >= 1f && !m.failed
    val percent = "${(m.progress * 100).toInt().coerceIn(0, 99)} %"
    if (f.isImage || f.isVideo) {
        // the photo itself once it's here; until then the small picture the message carried
        val pic by produceState<ImageBitmap?>(null, m.path, ready, f.thumb) {
            value = withContext(Dispatchers.IO) {
                val file = java.io.File(m.path)
                when {
                    f.isImage && m.path.isNotBlank() && file.exists() && (ready || m.mine) -> decodeForScreen(file, 720)?.asImageBitmap()
                    f.thumb.isNotBlank() -> runCatching {
                        val b = android.util.Base64.decode(f.thumb, android.util.Base64.NO_WRAP)
                        android.graphics.BitmapFactory.decodeByteArray(b, 0, b.size)?.asImageBitmap()
                    }.getOrNull()
                    else -> null
                }
            }
        }
        val ratio = if (f.w > 0 && f.h > 0) (f.w.toFloat() / f.h).coerceIn(0.6f, 1.8f) else 1.33f
        Box(
            Modifier.width(220.dp).aspectRatio(ratio).clip(RoundedCornerShape(14.dp)).background(Color(0xFF1B222B))
                .combinedClickable(onClick = { if (ready) onOpen() }, onLongClick = onMenu),
            contentAlignment = Alignment.Center,
        ) {
            pic?.let { Image(it, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
            // save / share, without having to know to press and hold
            if (ready) Box(
                Modifier.align(Alignment.TopEnd).padding(6.dp).size(30.dp).clip(CircleShape).background(Color(0x8C000000))
                    .clickable(onClick = onMenu),
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Filled.MoreVert, "Save or share", tint = Color.White, modifier = Modifier.size(18.dp)) }
            when {
                m.failed -> Text(
                    if (m.mine) "Didn't send" else "Couldn't get it", color = Color.White, fontSize = 13.sp,
                    modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(Color(0x99000000)).padding(horizontal = 10.dp, vertical = 5.dp),
                )
                !ready -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(color = Color.White, strokeWidth = 2.5.dp, modifier = Modifier.size(34.dp))
                    Text(
                        percent, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(top = 6.dp).clip(RoundedCornerShape(8.dp)).background(Color(0x66000000)).padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
                f.isVideo -> Box(Modifier.size(46.dp).clip(CircleShape).background(Color(0x99000000)), contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.PlayArrow, "Play", tint = Color.White, modifier = Modifier.size(28.dp))
                }
            }
        }
    } else {
        Row(
            Modifier.widthIn(max = 290.dp).clip(RoundedCornerShape(14.dp)).background(if (m.mine) Color(0xFFDCEEFD) else Color(0xFFF1F4F7))
                .combinedClickable(onClick = { if (ready) onOpen() }, onLongClick = onMenu).padding(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(42.dp).clip(RoundedCornerShape(10.dp)).background(Color.White), contentAlignment = Alignment.Center) {
                if (!ready && !m.failed) CircularProgressIndicator(color = MeetBlue, strokeWidth = 2.5.dp, modifier = Modifier.size(24.dp))
                else Icon(Icons.Filled.InsertDriveFile, null, tint = if (m.failed) LiveSub else MeetBlue, modifier = Modifier.size(24.dp))
            }
            Spacer(Modifier.width(10.dp))
            Column {
                Text(f.name, color = LiveInk, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    when {
                        m.failed -> if (m.mine) "Didn't send" else "Couldn't get it"
                        !ready -> "$percent · ${sizeText(f.size)}"
                        else -> "${sizeText(f.size)} · tap to open"
                    },
                    color = LiveSub, fontSize = 12.sp,
                )
            }
            if (ready) Box(
                Modifier.padding(start = 6.dp).size(32.dp).clip(CircleShape).clickable(onClick = onMenu),
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Filled.MoreVert, "Save or share", tint = LiveSub, modifier = Modifier.size(20.dp)) }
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
                    if (session.isHost && !p.me && p.mic) Text(
                        "Mute", color = LiveInk, fontSize = 13.sp,
                        modifier = Modifier.padding(start = 10.dp).clip(RoundedCornerShape(14.dp)).clickable { session.mute(p.id) }
                            .padding(horizontal = 8.dp, vertical = 5.dp),
                    )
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

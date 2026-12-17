package com.denvion.splitseal

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.VideocamOff
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

// The call's screens (Calls.kt): ringing here, the call itself, its end, and the pill while the
// app is used during a call. Quiet and dark, one row of round controls, as phones' own calls are.

private val CallBg = Color(0xFF0F1318)
private val CallBgTop = Color(0xFF1E2B39)
private val CallSub = Color(0xFFA9B4C0)
private val CallGreen = Color(0xFF2FB463)
private val CallRed = Color(0xFFE5484D)
/** A control that is off: a light circle on the dark screen. */
private val CallKeyBg = Color(0x33FFFFFF)

private val callBackground = Brush.verticalGradient(listOf(CallBgTop, CallBg))

/** Who I'm talking to: as I saved them, else the name in their pass, else who rang. */
internal fun callPeerName(s: MeetSession, other: MeetPerson? = s.people.value.firstOrNull { !it.me }): String =
    LiveMe.friends.firstOrNull { it.identityPub == s.peer }?.name
        ?: other?.name
        ?: if (!s.isHost) s.hostName else "Call"

/** 0:07, 12:34, 1:02:03 */
internal fun callClock(secs: Long): String {
    val s = secs.coerceAtLeast(0)
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/**
 * A call shows over the lock screen (and wakes it) while this is on screen; minimised, the lock
 * screen comes back over the app.
 */
@Composable
private fun OverLockScreen() {
    val activity = LocalContext.current.findActivity() ?: return
    DisposableEffect(activity) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            activity.setShowWhenLocked(true)
            activity.setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        onDispose {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                activity.setShowWhenLocked(false)
                activity.setTurnScreenOn(false)
            } else {
                @Suppress("DEPRECATION")
                activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
            }
        }
    }
}

/** Taps on the call's screen stay on it (nothing underneath is pressed by accident). */
@Composable
private fun Modifier.swallowTaps(onTap: () -> Unit = {}): Modifier =
    clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onTap)

@Composable
private fun EncryptedLine(modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Filled.Lock, null, tint = CallSub, modifier = Modifier.size(13.dp))
        Spacer(Modifier.width(5.dp))
        Text("End-to-end encrypted", color = CallSub, fontSize = 13.sp)
    }
}

// ───────────────────────────── ringing here ─────────────────────────────────────

/** "Maya · Incoming voice call": Decline or Answer. */
@Composable
internal fun IncomingCallScreen(inv: MeetInvite, onAnswer: () -> Unit, onDecline: () -> Unit) {
    OverLockScreen()
    // a ringing call is answered or declined (or stops by itself): back does nothing
    BackHandler {}
    val video = inv.call == CALL_VIDEO
    val pulse = rememberInfiniteTransition(label = "ring")
    val grow by pulse.animateFloat(1f, 1.45f, infiniteRepeatable(tween(1500), RepeatMode.Restart), label = "grow")
    val fade by pulse.animateFloat(0.5f, 0f, infiniteRepeatable(tween(1500), RepeatMode.Restart), label = "fade")
    Box(Modifier.fillMaxSize().background(callBackground).swallowTaps()) {
        Column(
            Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(horizontal = 24.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            EncryptedLine()
            Spacer(Modifier.weight(0.55f))
            Box(contentAlignment = Alignment.Center) {
                Box(
                    Modifier.size(132.dp).graphicsLayer { scaleX = grow; scaleY = grow; alpha = fade }
                        .border(2.dp, Color.White, CircleShape),
                )
                Avatar(inv.fromName, 132.dp)
            }
            Spacer(Modifier.height(26.dp))
            Text(
                inv.fromName, color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(6.dp))
            Text(if (video) "Incoming video call" else "Incoming voice call", color = CallSub, fontSize = 16.sp)
            Spacer(Modifier.weight(1f))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                RoundAction(Icons.Filled.CallEnd, "Decline", CallRed, onDecline)
                RoundAction(if (video) Icons.Filled.Videocam else Icons.Filled.Call, "Answer", CallGreen, onAnswer)
            }
            Spacer(Modifier.height(20.dp))
        }
    }
}

@Composable
private fun RoundAction(icon: ImageVector, label: String, color: Color, onClick: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.size(72.dp).clip(CircleShape).background(color).clickable(onClick = onClick),
            contentAlignment = Alignment.Center,
        ) { Icon(icon, label, tint = Color.White, modifier = Modifier.size(32.dp)) }
        Spacer(Modifier.height(10.dp))
        Text(label, color = Color.White, fontSize = 14.sp)
    }
}

// ───────────────────────────── the call ─────────────────────────────────────────

/**
 * The call: their picture big (or their initials), mine in the corner, the time, and Camera, Flip,
 * Speaker, Mute and End. While it rings, my own camera fills the screen in a video call.
 */
@Composable
internal fun CallFull(session: MeetSession, status: MeetStatus, onMinimize: () -> Unit) {
    OverLockScreen()
    BackHandler(onBack = onMinimize)
    val ctx = LocalContext.current
    val view = LocalView.current
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
    val people by session.people.collectAsState()
    val videos by session.videos.collectAsState()
    val local by session.localVideo.collectAsState()
    val front by session.frontCamera.collectAsState()
    val mic by session.mic.collectAsState()
    val cam by session.cam.collectAsState()
    val speakerOn by session.speakerOn.collectAsState()
    val connectedAt by session.connectedAt.collectAsState()
    val ringingThere by session.ringingThere.collectAsState()
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(500)
            now = SystemClock.elapsedRealtime()
        }
    }
    val other = people.firstOrNull { !it.me }
    val name = callPeerName(session, other)
    val since = connectedAt
    val line = when {
        status == MeetStatus.Reconnecting && since != null -> "Reconnecting…"
        since != null -> callClock((now - since) / 1000)
        session.isHost -> if (ringingThere) "Ringing…" else "Calling…"
        else -> "Connecting…"
    }

    // the ringback tone while their phone rings (on the call's own sound path)
    if (session.isHost && since == null && ringingThere) {
        DisposableEffect(Unit) {
            val tone = runCatching { ToneGenerator(AudioManager.STREAM_VOICE_CALL, 70) }.getOrNull()
            runCatching { tone?.startTone(ToneGenerator.TONE_SUP_RINGTONE) }
            onDispose {
                runCatching { tone?.stopTone() }
                runCatching { tone?.release() }
            }
        }
    }
    // held to the ear (earpiece, no camera): the screen goes dark there, as in a phone call
    if (!speakerOn && !cam) {
        DisposableEffect(Unit) {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            val lock = runCatching {
                if (pm.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) {
                    pm.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "denvion:call").apply { acquire(4 * 3600_000L) }
                } else null
            }.getOrNull()
            onDispose { runCatching { if (lock?.isHeld == true) lock.release() } }
        }
    }

    val theirVideo = other?.let { p -> videos[p.id].takeIf { p.cam } }
    val myVideo = local.takeIf { cam }
    // big: theirs; while it rings, mine (a video call shows you yourself first)
    val big = theirVideo ?: if (since == null) myVideo else null
    val pip = if (big !== myVideo) myVideo else null

    Box(Modifier.fillMaxSize().background(CallBg).swallowTaps()) {
        if (big != null) {
            MeetVideo(big, mirror = big === myVideo && front, overlay = false, modifier = Modifier.fillMaxSize())
            // the name and time stay readable over a bright picture
            Box(
                Modifier.fillMaxWidth().height(180.dp)
                    .background(Brush.verticalGradient(listOf(Color(0x99000000), Color.Transparent))),
            )
        } else {
            Box(Modifier.fillMaxSize().background(callBackground))
        }
        if (big == null) {
            Column(
                Modifier.fillMaxSize().padding(horizontal = 24.dp),
                verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Spacer(Modifier.height(10.dp))
                Avatar(name, 120.dp)
                Spacer(Modifier.height(22.dp))
                Text(name, color = Color.White, fontSize = 28.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(6.dp))
                Text(line, color = CallSub, fontSize = 16.sp)
                if (other != null && !other.mic) {
                    Spacer(Modifier.height(10.dp))
                    MutedTag(name)
                }
                Spacer(Modifier.height(120.dp))
            }
        } else {
            val shade = TextStyle(shadow = Shadow(Color(0x80000000), blurRadius = 8f))
            Column(
                Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 52.dp, start = 24.dp, end = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(name, color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, style = shade)
                Spacer(Modifier.height(2.dp))
                Text(line, color = Color.White, fontSize = 14.sp, style = shade)
                if (other != null && !other.mic && since != null) {
                    Spacer(Modifier.height(8.dp))
                    MutedTag(name)
                }
            }
        }
        // back to the app (the call goes on in a pill), and the lock
        Row(
            Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.size(44.dp).clip(CircleShape).clickable(onClick = onMinimize),
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back to chats", tint = Color.White, modifier = Modifier.size(24.dp)) }
            Spacer(Modifier.weight(1f))
            EncryptedLine()
            Spacer(Modifier.weight(1f))
            Spacer(Modifier.width(44.dp))
        }
        // my picture in the corner
        if (pip != null) {
            Box(
                Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(top = 56.dp, end = 14.dp)
                    .size(width = 104.dp, height = 150.dp).clip(RoundedCornerShape(14.dp)).background(Color.Black),
            ) { MeetVideo(pip, mirror = front, overlay = true, modifier = Modifier.fillMaxSize()) }
        }
        // the controls
        Row(
            Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 28.dp)
                .clip(RoundedCornerShape(40.dp)).background(Color(0x66000000))
                .padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (local != null) CallKey(if (cam) Icons.Filled.Videocam else Icons.Filled.VideocamOff, if (cam) "Turn camera off" else "Turn camera on", lit = cam) { session.setCam(!cam) }
            if (cam) CallKey(Icons.Filled.Cameraswitch, "Flip camera", lit = false) { session.flipCamera() }
            CallKey(Icons.AutoMirrored.Filled.VolumeUp, if (speakerOn) "Speaker off" else "Speaker on", lit = speakerOn) { session.setSpeaker(!speakerOn) }
            CallKey(if (mic) Icons.Filled.Mic else Icons.Filled.MicOff, if (mic) "Mute" else "Unmute", lit = !mic) { session.setMic(!mic) }
            Box(
                Modifier.size(58.dp).clip(CircleShape).background(CallRed).clickable { session.hangUp() },
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Filled.CallEnd, "End call", tint = Color.White, modifier = Modifier.size(28.dp)) }
        }
    }
}

@Composable
private fun MutedTag(name: String) {
    Row(
        Modifier.clip(RoundedCornerShape(12.dp)).background(Color(0x59000000)).padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Filled.MicOff, null, tint = Color.White, modifier = Modifier.size(14.dp))
        Spacer(Modifier.width(5.dp))
        Text("$name muted", color = Color.White, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** One round control: white when it's on (mute on, speaker on, camera on), see-through when off. */
@Composable
private fun CallKey(icon: ImageVector, label: String, lit: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.size(50.dp).clip(CircleShape).background(if (lit) Color.White else CallKeyBg).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, label, tint = if (lit) CallBg else Color.White, modifier = Modifier.size(24.dp)) }
}

/** "Call ended · 2:31", "No answer", "Declined": for a moment, then the call's screen goes. */
@Composable
internal fun CallEnded(session: MeetSession, reason: String) {
    val endedAt = remember { SystemClock.elapsedRealtime() }
    val since = session.connectedAt.value
    val name = callPeerName(session)
    val close = { MeetHost.close(session) }
    BackHandler(onBack = close)
    LaunchedEffect(Unit) {
        delay(1800)
        close()
    }
    Box(Modifier.fillMaxSize().background(callBackground).swallowTaps(close), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
            Avatar(name, 96.dp)
            Spacer(Modifier.height(18.dp))
            Text(name, color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(6.dp))
            Text(
                if (since != null && reason == "Call ended") "Call ended · ${callClock((endedAt - since) / 1000)}" else reason,
                color = CallSub, fontSize = 16.sp, textAlign = TextAlign.Center,
            )
        }
    }
}

/**
 * The call goes on while the app is used: a green bar across the top, "📞 Maya · 1:23 · Tap to
 * return". It sits above the app's screen (pushing it down), so it covers nothing.
 */
@Composable
internal fun CallBar(session: MeetSession, onExpand: () -> Unit) {
    val status by session.status.collectAsState()
    val connectedAt by session.connectedAt.collectAsState()
    val ringingThere by session.ringingThere.collectAsState()
    val mic by session.mic.collectAsState()
    if (status is MeetStatus.Ended) return
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000)
            now = SystemClock.elapsedRealtime()
        }
    }
    val since = connectedAt
    val line = when {
        status == MeetStatus.Reconnecting && since != null -> "Reconnecting…"
        since != null -> callClock((now - since) / 1000)
        session.isHost -> if (ringingThere) "Ringing…" else "Calling…"
        else -> "Connecting…"
    }
    Row(
        Modifier.fillMaxWidth().background(CallGreen).clickable(onClick = onExpand)
            .padding(horizontal = 16.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Icon(if (session.call == CALL_VIDEO) Icons.Filled.Videocam else Icons.Filled.Call, null, tint = Color.White, modifier = Modifier.size(17.dp))
        Spacer(Modifier.width(8.dp))
        Text(
            callPeerName(session), color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
        )
        Text(" · $line", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        if (!mic) {
            Spacer(Modifier.width(6.dp))
            Icon(Icons.Filled.MicOff, "Muted", tint = Color.White, modifier = Modifier.size(16.dp))
        }
        Spacer(Modifier.width(12.dp))
        Text("Tap to return", color = Color(0xE6FFFFFF), fontSize = 13.sp, maxLines = 1)
    }
}

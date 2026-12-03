package com.denvion.splitseal

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.TextureView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Verified
import androidx.compose.material.icons.filled.Visibility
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
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors

private val LiveRed = Color(0xFFE0403A)
private val LiveInk = Color(0xFF101720)
private val LiveSub = Color(0xFF8C99A6)
private val LiveBlue = Color(0xFF2F9BF0)
private val LiveGreen = Color(0xFF34C759)
private val Scrim = Color(0x99000000)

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
            Text(inv.title.ifBlank { "Only you and their squad can watch" }, color = LiveSub, fontSize = 12.sp, maxLines = 1)
        }
        Text(
            "Watch", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.clip(RoundedCornerShape(16.dp)).background(LiveRed).padding(horizontal = 14.dp, vertical = 6.dp),
        )
    }
}

/** Pick the squad and a title, then go live. */
@Composable
internal fun LiveSetupScreen(
    friends: List<LiveFriend>,
    preselected: Set<String>,
    onCancel: () -> Unit,
    onStart: (List<LiveFriend>, String) -> Unit,
) {
    BackHandler(onBack = onCancel)
    var picked by remember { mutableStateOf(preselected) }
    var title by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize().background(Color.White)) {
        Row(Modifier.fillMaxWidth().padding(top = 36.dp, start = 8.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onCancel) { Icon(Icons.Filled.Close, "Cancel", tint = LiveInk) }
            Text("Go live", color = LiveInk, fontSize = 20.sp, fontWeight = FontWeight.Bold)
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
            Text("WHO CAN WATCH", color = LiveSub, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        }
        LazyColumn(Modifier.weight(1f).padding(top = 6.dp)) {
            items(friends) { f ->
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
        Column(Modifier.padding(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Lock, null, tint = LiveSub, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    "Only the friends you pick can watch. Encrypted end to end: our servers can't see it.",
                    color = LiveSub, fontSize = 12.sp,
                )
            }
            Spacer(Modifier.height(12.dp))
            val ready = picked.isNotEmpty()
            Text(
                if (ready) "Go live to ${picked.size} friend${if (picked.size == 1) "" else "s"}" else "Pick at least one friend",
                color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(if (ready) LiveRed else LiveSub)
                    .clickable(enabled = ready) { onStart(friends.filter { it.identityPub in picked }, title.trim()) }
                    .padding(vertical = 14.dp),
            )
        }
    }
}

/** Streaming: camera, who's watching (with Remove), flip, mute, end. */
@Composable
internal fun LiveHostScreen(session: LiveSession, onEnded: (LiveSummary) -> Unit) {
    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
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
            Manifest.permission.CAMERA.takeIf { !cameraOk },
            Manifest.permission.RECORD_AUDIO.takeIf { !micOk },
        )
        if (need.isNotEmpty()) ask.launch(need.toTypedArray()) else asked = true
    }
    var back by remember { mutableStateOf(false) } // a live starts on the front camera
    var cameras by remember { mutableStateOf(-1) } // -1 = not known yet
    var muted by remember { mutableStateOf(false) }
    var confirmEnd by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<LiveFriend?>(null) }
    var ending by remember { mutableStateOf(false) }
    var started by remember { mutableStateOf(false) }
    val startedAt = remember { SystemClock.elapsedRealtime() }
    var elapsed by remember { mutableLongStateOf(0L) }
    val watching by session.watching.collectAsState()
    val audience by session.audience.collectAsState()
    val error by session.error.collectAsState()

    DisposableEffect(Unit) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
    LaunchedEffect(asked, cameraOk, micOk) {
        if (!asked || started) return@LaunchedEffect
        if (micOk) session.encoder.startAudio()
        session.start()
        started = true
    }
    LaunchedEffect(Unit) {
        while (true) {
            elapsed = (SystemClock.elapsedRealtime() - startedAt) / 1000
            // Who's watching: their notes arrive with my mailbox reads (InboxSync), every 2 s here.
            withContext(Dispatchers.IO) { runCatching { InboxSync.fetch(LiveMe.tag, LiveMe.devicePub) } }
            val now = SystemClock.elapsedRealtime()
            session.watching.value = session.watching.value.filterValues { now - it < 15_000 }
            delay(2000)
        }
    }

    val previewView = remember { PreviewView(ctx).apply { scaleType = PreviewView.ScaleType.FILL_CENTER } }
    val analyzerThread = remember { Executors.newSingleThreadExecutor() }
    DisposableEffect(cameraOk, back) {
        var provider: ProcessCameraProvider? = null
        if (cameraOk) {
            val future = ProcessCameraProvider.getInstance(ctx)
            future.addListener({
                runCatching {
                    val p = future.get()
                    provider = p
                    p.unbindAll()
                    val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
                    val analysis = ImageAnalysis.Builder()
                        .setResolutionSelector(
                            ResolutionSelector.Builder().setResolutionStrategy(
                                ResolutionStrategy(Size(1280, 720), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER),
                            ).build(),
                        )
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                        .setOutputImageRotationEnabled(true) // upright frames: viewers need no rotation
                        .build()
                    analysis.setAnalyzer(analyzerThread) { img -> session.encoder.onImage(img) }
                    // Some phones, tablets and emulators have one camera only: use the one there is.
                    val has = { s: CameraSelector -> runCatching { p.hasCamera(s) }.getOrDefault(false) }
                    val front = has(CameraSelector.DEFAULT_FRONT_CAMERA)
                    val rear = has(CameraSelector.DEFAULT_BACK_CAMERA)
                    cameras = (if (front) 1 else 0) + (if (rear) 1 else 0)
                    val selector = when {
                        back && rear || !front && rear -> CameraSelector.DEFAULT_BACK_CAMERA
                        front -> CameraSelector.DEFAULT_FRONT_CAMERA
                        else -> null
                    }
                    if (selector == null) Log.w("Live", "no camera on this device")
                    else p.bindToLifecycle(lifecycleOwner, selector, preview, analysis)
                }.onFailure { Log.w("Live", "camera bind failed: ${it.message}") }
            }, ContextCompat.getMainExecutor(ctx))
        }
        onDispose { runCatching { provider?.unbindAll() } }
    }
    DisposableEffect(Unit) { onDispose { analyzerThread.shutdown() } }

    fun end() {
        if (ending) return
        ending = true
        scope.launch {
            val summary = withContext(Dispatchers.IO) { session.end() }
            onEnded(summary)
        }
    }
    BackHandler { confirmEnd = true }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (cameraOk && cameras != 0) AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
        else Text(
            if (cameraOk) "This phone has no camera we can use" else "Camera permission is needed to go live", color = Color.White,
            modifier = Modifier.align(Alignment.Center).padding(24.dp), textAlign = TextAlign.Center,
        )

        // top: LIVE + time, viewers, end
        Row(Modifier.fillMaxWidth().padding(top = 36.dp, start = 12.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            LivePill(if (ending) "ENDING" else "LIVE")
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
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 84.dp).clip(RoundedCornerShape(8.dp))
                    .background(Color(0xCCB3261E)).padding(horizontal = 10.dp, vertical = 5.dp),
            )
        }

        // bottom: the squad (watching or not) with Remove, then flip + mute
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(bottom = 36.dp)) {
            LazyRow(contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(audience) { f ->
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
                        Icon(Icons.Filled.Close, "Remove ${f.name}", tint = Color(0xCCFFFFFF), modifier = Modifier.size(14.dp))
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                IconButton(onClick = { muted = !muted; session.encoder.muted = muted }, modifier = Modifier.size(52.dp).clip(CircleShape).background(Scrim)) {
                    Icon(if (muted) Icons.Filled.MicOff else Icons.Filled.Mic, if (muted) "Unmute" else "Mute", tint = Color.White)
                }
                if (cameras > 1) {
                    Spacer(Modifier.width(24.dp))
                    IconButton(onClick = { back = !back }, modifier = Modifier.size(52.dp).clip(CircleShape).background(Scrim)) {
                        Icon(Icons.Filled.Cameraswitch, "Switch camera", tint = Color.White)
                    }
                }
            }
        }
    }

    removing?.let { f ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text("Remove ${f.name}?") },
            text = { Text("They're locked out of this live right away: the key changes and their phone can't open anything after this.") },
            confirmButton = { TextButton(onClick = { session.remove(f); removing = null }) { Text("Remove", color = LiveRed) } },
            dismissButton = { TextButton(onClick = { removing = null }) { Text("Cancel") } },
        )
    }
    if (confirmEnd) AlertDialog(
        onDismissRequest = { confirmEnd = false },
        title = { Text("End your live?") },
        text = { Text("Your squad gets a message with its fingerprint, recorded on the WCAHT chain as proof.") },
        confirmButton = { TextButton(onClick = { confirmEnd = false; end() }) { Text("End live", color = LiveRed) } },
        dismissButton = { TextButton(onClick = { confirmEnd = false }) { Text("Keep going") } },
    )
}

/** Watching a friend's live. */
@Composable
internal fun LiveWatchScreen(inv: LiveInvite, onClose: () -> Unit) {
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
    BackHandler(onBack = onClose)
    val state by watch.state.collectAsState()
    val verified by watch.verified.collectAsState()
    val delayMs by watch.delayMs.collectAsState()
    val size by watch.size.collectAsState()

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        val ratio = size?.let { (w, h) -> if (w > 0 && h > 0) w.toFloat() / h else null }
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
            modifier = Modifier.align(Alignment.Center).let { if (ratio != null) it.fillMaxWidth().aspectRatio(ratio) else it.fillMaxSize() },
        )

        Row(Modifier.fillMaxWidth().padding(top = 36.dp, start = 12.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    LivePill(if (state == WatchState.LIVE || state == WatchState.CONNECTING) "LIVE" else "ENDED")
                    Spacer(Modifier.width(8.dp))
                    Text(inv.fromName, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                }
                Spacer(Modifier.height(6.dp))
                Row(
                    Modifier.clip(RoundedCornerShape(6.dp)).background(Scrim).padding(horizontal = 8.dp, vertical = 3.dp),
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
            }
            IconButton(onClick = onClose) { Icon(Icons.Filled.Close, "Close", tint = Color.White, modifier = Modifier.size(28.dp)) }
        }
        if (inv.title.isNotBlank()) Text(
            inv.title, color = Color.White, fontSize = 14.sp,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 48.dp).clip(RoundedCornerShape(10.dp))
                .background(Scrim).padding(horizontal = 12.dp, vertical = 6.dp),
        )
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
    }
}

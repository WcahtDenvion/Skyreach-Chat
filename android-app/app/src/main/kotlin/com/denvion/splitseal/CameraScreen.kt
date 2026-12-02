package com.denvion.splitseal

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import java.io.File

/**
 * The in-app camera: tap for a photo, or switch to VIDEO and record.
 *
 * Video is recorded straight at 720p / about 2 Mbit/s, so it needs no shrinking afterwards,
 * and [onVideoStarted] hands the growing file to the caller the moment recording begins: its
 * encrypted pieces upload WHILE the user is still filming (Send-before-Send). When recording
 * stops, only the last piece and the patched file header are left to go.
 *
 * Files land in files/capture (the FileProvider path the composer previews from).
 */
@Composable
internal fun CameraScreen(
    onPhoto: (File) -> Unit,
    onVideoStarted: (File) -> Unit,
    onVideoStopped: (File, Boolean) -> Unit,
    onUnavailable: () -> Unit,
    onClose: () -> Unit,
) {
    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var cameraOk by remember { mutableStateOf(granted(ctx, Manifest.permission.CAMERA)) }
    var micOk by remember { mutableStateOf(granted(ctx, Manifest.permission.RECORD_AUDIO)) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        cameraOk = res[Manifest.permission.CAMERA] ?: cameraOk
        micOk = res[Manifest.permission.RECORD_AUDIO] ?: micOk
        if (!cameraOk) onClose()
    }
    LaunchedEffect(Unit) {
        val need = listOfNotNull(
            Manifest.permission.CAMERA.takeIf { !cameraOk },
            Manifest.permission.RECORD_AUDIO.takeIf { !micOk },
        )
        if (need.isNotEmpty()) ask.launch(need.toTypedArray())
    }

    var videoMode by remember { mutableStateOf(false) }
    var back by remember { mutableStateOf(true) }
    var recording by remember { mutableStateOf<Recording?>(null) }
    var recStarted by remember { mutableLongStateOf(0L) }
    var elapsed by remember { mutableLongStateOf(0L) }
    var busy by remember { mutableStateOf(false) }

    val previewView = remember { PreviewView(ctx).apply { scaleType = PreviewView.ScaleType.FILL_CENTER } }
    val imageCapture = remember {
        ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY).build()
    }
    val videoCapture = remember {
        val recorder = Recorder.Builder()
            .setQualitySelector(QualitySelector.from(Quality.HD, FallbackStrategy.lowerQualityOrHigherThan(Quality.HD)))
            .setTargetVideoEncodingBitRate(2_000_000)
            .build()
        VideoCapture.withOutput(recorder)
    }

    // Bind for the current mode only: preview + photo, or preview + video. Asking for all three
    // at once is refused by many camera HALs (the emulator's among them).
    DisposableEffect(cameraOk, videoMode, back) {
        var provider: ProcessCameraProvider? = null
        if (cameraOk) {
            val future = ProcessCameraProvider.getInstance(ctx)
            future.addListener({
                runCatching {
                    val p = future.get()
                    provider = p
                    p.unbindAll()
                    val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
                    val selector = if (back) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
                    if (videoMode) p.bindToLifecycle(lifecycleOwner, selector, preview, videoCapture)
                    else p.bindToLifecycle(lifecycleOwner, selector, preview, imageCapture)
                }.onFailure {
                    Log.w("Camera", "bind failed: ${it.message}")
                    onUnavailable()
                }
            }, ContextCompat.getMainExecutor(ctx))
        }
        onDispose { runCatching { provider?.unbindAll() } }
    }

    // Leaving mid-recording stops it (the caller cancels the half-made send).
    DisposableEffect(Unit) { onDispose { recording?.stop() } }

    LaunchedEffect(recording) {
        while (recording != null) {
            elapsed = SystemClock.elapsedRealtime() - recStarted
            delay(200)
        }
    }

    fun captureDir() = File(ctx.filesDir, "capture").apply { mkdirs() }

    fun takePhoto() {
        if (busy) return
        busy = true
        val f = File(captureDir(), "cam-${System.nanoTime()}.jpg")
        imageCapture.takePicture(
            ImageCapture.OutputFileOptions.Builder(f).build(),
            ContextCompat.getMainExecutor(ctx),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    busy = false
                    onPhoto(f)
                }

                override fun onError(exception: ImageCaptureException) {
                    busy = false
                    Log.w("Camera", "photo failed: ${exception.message}")
                    android.widget.Toast.makeText(ctx, "Couldn't take the photo", android.widget.Toast.LENGTH_SHORT).show()
                }
            },
        )
    }

    @SuppressLint("MissingPermission") // checked: audio only when RECORD_AUDIO is granted
    fun toggleRecording() {
        recording?.let {
            it.stop()
            return
        }
        val f = File(captureDir(), "rec-${System.nanoTime()}.mp4")
        var pending = videoCapture.output.prepareRecording(ctx, FileOutputOptions.Builder(f).build())
        if (micOk && granted(ctx, Manifest.permission.RECORD_AUDIO)) pending = pending.withAudioEnabled()
        recStarted = SystemClock.elapsedRealtime()
        recording = pending.start(ContextCompat.getMainExecutor(ctx)) { event ->
            when (event) {
                is VideoRecordEvent.Start -> onVideoStarted(f)
                is VideoRecordEvent.Finalize -> {
                    recording = null
                    val ok = !event.hasError() || event.error == VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE
                    if (event.hasError()) Log.w("Camera", "recording ended with error ${event.error}: ${event.cause?.message}")
                    onVideoStopped(f, ok && f.length() > 0)
                }
            }
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (cameraOk) AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())

        Row(
            Modifier.fillMaxWidth().padding(top = 36.dp, start = 8.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { recording?.stop(); onClose() }) {
                Icon(Icons.Filled.Close, "Close", tint = Color.White, modifier = Modifier.size(28.dp))
            }
            Spacer(Modifier.weight(1f))
            if (recording != null) {
                Box(
                    Modifier.clip(RoundedCornerShape(12.dp)).background(Color(0xCCE0403A))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    val s = elapsed / 1000
                    Text("● %d:%02d".format(s / 60, s % 60), color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                }
                Spacer(Modifier.weight(1f))
            }
            IconButton(onClick = { if (recording == null) back = !back }) {
                Icon(Icons.Filled.Cameraswitch, "Switch camera", tint = Color.White, modifier = Modifier.size(26.dp))
            }
        }

        Column(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(bottom = 40.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (recording != null) {
                Text(
                    "Sending ahead while you record",
                    color = Color.White, fontSize = 12.sp,
                    modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(Color(0x66000000))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                )
                Spacer(Modifier.height(14.dp))
            }
            val inner = when {
                recording != null -> Modifier.size(30.dp).clip(RoundedCornerShape(6.dp)).background(Color(0xFFE0403A))
                videoMode -> Modifier.size(58.dp).clip(CircleShape).background(Color(0xFFE0403A))
                else -> Modifier.size(58.dp).clip(CircleShape).background(Color.White)
            }
            Box(
                Modifier.size(76.dp).border(4.dp, Color.White, CircleShape).clip(CircleShape)
                    .clickable(enabled = cameraOk) { if (videoMode) toggleRecording() else takePhoto() },
                contentAlignment = Alignment.Center,
            ) { Box(inner) }
            Spacer(Modifier.height(18.dp))
            Row(horizontalArrangement = Arrangement.Center) {
                ModeLabel("PHOTO", !videoMode) { if (recording == null) videoMode = false }
                Spacer(Modifier.width(26.dp))
                ModeLabel("VIDEO", videoMode) { if (recording == null) videoMode = true }
            }
        }
    }
}

@Composable
private fun ModeLabel(text: String, selected: Boolean, onClick: () -> Unit) {
    Text(
        text,
        color = if (selected) Color(0xFFFFD60A) else Color.White,
        fontSize = 14.sp,
        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
        modifier = Modifier.clickable(onClick = onClick).padding(horizontal = 6.dp, vertical = 4.dp),
    )
}

private fun granted(ctx: Context, permission: String) =
    ContextCompat.checkSelfPermission(ctx, permission) == PackageManager.PERMISSION_GRANTED

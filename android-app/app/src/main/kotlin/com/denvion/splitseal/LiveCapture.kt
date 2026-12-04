package com.denvion.splitseal

import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Size
import android.view.Display
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

// ─────────────────── what a live shows: the camera, or the screen ───────────────────
//
// Both belong to the live, not to a screen of the app, so they keep going while the streamer is
// in another app or the phone is locked (LiveService keeps the app running and says so in a
// notification). The camera is bound to the live's own lifecycle; the app's screen only lends
// it a preview while it is showing.

private const val TAG = "Live"

private fun onMain(block: () -> Unit) {
    if (Looper.myLooper() == Looper.getMainLooper()) block() else Handler(Looper.getMainLooper()).post(block)
}

/** The camera for one live: on from [start] to [stop], whatever the app's screens do. */
internal class LiveCamera(private val ctx: Context, private val encoder: LiveEncoder) : LifecycleOwner {
    private val registry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = registry

    /** Cameras on this device (-1 = not known yet), and whether the back one is in use. */
    val cameras = MutableStateFlow(-1)
    val back = MutableStateFlow(false) // a live starts on the front camera

    private val analyzer = Executors.newSingleThreadExecutor()
    private var provider: ProcessCameraProvider? = null
    private var preview: Preview? = null
    private var previewTo: Preview.SurfaceProvider? = null
    private var stopped = false

    private val analysis = ImageAnalysis.Builder()
        .setResolutionSelector(
            ResolutionSelector.Builder().setResolutionStrategy(
                ResolutionStrategy(Size(1280, 720), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER),
            ).build(),
        )
        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
        .setOutputImageRotationEnabled(true) // upright frames: viewers need no rotation
        .build()
        .also { a -> a.setAnalyzer(analyzer) { img -> encoder.onImage(img) } }

    fun start() = onMain {
        if (stopped || provider != null) return@onMain
        registry.currentState = Lifecycle.State.RESUMED
        val future = ProcessCameraProvider.getInstance(ctx)
        future.addListener({
            runCatching {
                if (stopped) return@addListener
                provider = future.get()
                bind()
            }.onFailure { Log.w(TAG, "camera start failed: ${it.message}") }
        }, ContextCompat.getMainExecutor(ctx))
    }

    /** The app's screen shows the camera here (null: it isn't showing, keep streaming without it). */
    fun showPreview(to: Preview.SurfaceProvider?) = onMain {
        if (stopped || previewTo === to) return@onMain
        previewTo = to
        bind()
    }

    fun flip() = onMain {
        back.value = !back.value
        bind()
    }

    private fun bind() {
        val p = provider ?: return
        runCatching {
            p.unbindAll()
            // Some phones, tablets and emulators have one camera only: use the one there is.
            val has = { s: CameraSelector -> runCatching { p.hasCamera(s) }.getOrDefault(false) }
            val front = has(CameraSelector.DEFAULT_FRONT_CAMERA)
            val rear = has(CameraSelector.DEFAULT_BACK_CAMERA)
            cameras.value = (if (front) 1 else 0) + (if (rear) 1 else 0)
            val selector = when {
                back.value && rear || !front && rear -> CameraSelector.DEFAULT_BACK_CAMERA
                front -> CameraSelector.DEFAULT_FRONT_CAMERA
                else -> null
            }
            if (selector == null) {
                Log.w(TAG, "no camera on this device")
                return
            }
            // The preview only while the screen shows it: a preview surface that went away with
            // the app's window must not take the camera (and the live) down with it.
            val to = previewTo
            preview = if (to != null) Preview.Builder().build().also { it.setSurfaceProvider(to) } else null
            val cases = listOfNotNull(analysis, preview).toTypedArray()
            p.bindToLifecycle(this, selector, *cases)
        }.onFailure { Log.w(TAG, "camera bind failed: ${it.message}") }
    }

    fun stop() = onMain {
        if (stopped) return@onMain
        stopped = true
        runCatching { provider?.unbindAll() }
        registry.currentState = Lifecycle.State.DESTROYED
        analyzer.shutdown()
    }
}

/**
 * The phone's screen, mirrored into the live's encoder (MediaProjection). Follows the phone
 * turning, so a landscape game fills the picture instead of a sideways letterbox.
 */
internal class LiveScreenCapture(
    private val ctx: Context,
    private val projection: MediaProjection,
    private val encoder: LiveEncoder,
    onStopped: () -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val displays = ctx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private var vd: VirtualDisplay? = null
    private var size = Size(0, 0)
    @Volatile private var stopped = false

    private val stopCallback = object : MediaProjection.Callback() {
        // Sharing stopped from outside the app (the system's Stop, or the phone locking on newer Android).
        override fun onStop() {
            if (stopped) return
            Log.i(TAG, "screen sharing stopped by the system")
            onStopped()
        }
    }

    private val turned = object : DisplayManager.DisplayListener {
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) resizeIfTurned()
        }
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
    }

    /** The screen's shape at no more than 1280 on the long side, in steps of 16 (what encoders like). */
    @Suppress("DEPRECATION")
    private fun target(): Pair<Size, Int> {
        val d = displays.getDisplay(Display.DEFAULT_DISPLAY)
        val real = Point().also { d.getRealSize(it) }
        val dpi = ctx.resources.displayMetrics.densityDpi
        val scale = minOf(1f, 1280f / maxOf(real.x, real.y))
        fun r16(v: Float) = (Math.round(v / 16f) * 16).coerceAtLeast(16)
        return Size(r16(real.x * scale), r16(real.y * scale)) to dpi
    }

    fun start(): Boolean {
        val (s, dpi) = target()
        val surface = encoder.startSurfaceVideo(s.width, s.height) ?: return false
        size = s
        // Android 14+ refuses a virtual display unless a stop callback is registered first.
        projection.registerCallback(stopCallback, main)
        vd = runCatching {
            projection.createVirtualDisplay(
                "Denvion live", s.width, s.height, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, main,
            )
        }.onFailure { Log.w(TAG, "screen capture failed: ${it.message}") }.getOrNull() ?: return false
        displays.registerDisplayListener(turned, main)
        Log.i(TAG, "sharing the screen at ${s.width}x${s.height}")
        return true
    }

    private fun resizeIfTurned() {
        val v = vd ?: return
        if (stopped) return
        val (s, dpi) = target()
        if (s == size) return
        v.surface = null
        val surface = encoder.startSurfaceVideo(s.width, s.height) ?: return
        v.resize(s.width, s.height, dpi)
        v.surface = surface
        size = s
        encoder.requestKeyFrame()
        Log.i(TAG, "phone turned: screen now ${s.width}x${s.height}")
    }

    fun stop() {
        if (stopped) return
        stopped = true
        onMain {
            runCatching { displays.unregisterDisplayListener(turned) }
            runCatching { vd?.release() }
            vd = null
            runCatching { projection.unregisterCallback(stopCallback) }
            runCatching { projection.stop() }
        }
    }
}

/** Someone I banned from my lives: they get no invite, and are turned away from public ones. */
internal data class LiveBan(val identityPub: String, val name: String, val at: Long)

/**
 * Bans last across lives until lifted (kick-outs last one live). Kept on this phone only: the
 * streamer's phone is what enforces them, by never sending the key and by the signed out list.
 */
internal object LiveBans {
    private const val PREFS = "denvion_live"
    private const val KEY = "bans"
    val list = MutableStateFlow<List<LiveBan>>(emptyList())
    @Volatile private var app: Context? = null

    fun load(ctx: Context) {
        app = ctx.applicationContext
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "[]") ?: "[]"
        list.value = runCatching {
            val a = JSONArray(raw)
            (0 until a.length()).mapNotNull { i ->
                a.optJSONObject(i)?.let { LiveBan(it.optString("pub"), it.optString("name"), it.optLong("at")) }
            }.filter { it.identityPub.isNotBlank() }
        }.getOrDefault(emptyList())
    }

    fun has(identityPub: String) = list.value.any { it.identityPub == identityPub }

    fun ban(f: LiveFriend) {
        if (has(f.identityPub)) return
        save(list.value + LiveBan(f.identityPub, f.name, System.currentTimeMillis() / 1000))
    }

    fun unban(identityPub: String) = save(list.value.filter { it.identityPub != identityPub })

    private fun save(bans: List<LiveBan>) {
        list.value = bans
        val a = JSONArray()
        for (b in bans) a.put(JSONObject().put("pub", b.identityPub).put("name", b.name).put("at", b.at))
        app?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.putString(KEY, a.toString())?.apply()
    }
}

/** How the signed out list names someone: enough of their key to be unique, short enough to repeat. */
internal fun outId(identityPub: String) = identityPub.take(16)

/** Android 10+ can mix the phone's own sound (the game) into a screen live. */
internal val canCapturePhoneSound = Build.VERSION.SDK_INT >= 29

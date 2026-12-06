package com.denvion.splitseal

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.pdf.PdfRenderer
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import android.view.Surface
import androidx.compose.ui.graphics.ImageBitmap
import android.media.ExifInterface
import org.webrtc.CapturerObserver
import org.webrtc.JavaI420Buffer
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoFrame
import org.webrtc.YuvHelper
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

// ───────────────────── presenting in a meeting: a photo, a video, a document, the screen ─────────────────────
//
// The host presents to everyone on a video track of its own ("share"), next to their camera,
// encrypted with the meeting key like every other track. The node names each forwarded track
// "<the sender's name for it>-<their id>", so the others can tell "share-…" from "camera-…", and
// says in the roster what the host presents ("photo", "video", "doc", "screen"): everyone then
// shows it on the top three quarters of the screen, with all the people in a row underneath.
//
// A photo or a document page is a still picture sent a few times a second (it costs next to
// nothing once encoded, and someone joining late gets it at once); a video plays on the host's
// phone and its pictures go out as it plays; the screen is Android's screen capture. Same on iOS
// (MeetShare.swift), apart from the screen, which an iPhone shares only through a broadcast extension.

private const val TAG = "Meet"

/** What the host presents. `wire` is what the roster says. */
internal enum class MeetShareKind(val wire: String, val label: String) {
    PHOTO("photo", "a photo"),
    VIDEO("video", "a video"),
    DOC("doc", "a document"),
    SCREEN("screen", "their screen");

    companion object {
        fun of(s: String): MeetShareKind? = values().firstOrNull { it.wire == s }
    }
}

/** What I present: its kind and name, the page of a document, whether a video plays. */
internal data class MeetPresenting(
    val kind: MeetShareKind,
    val name: String,
    val page: Int = 0,
    val pages: Int = 0,
    val playing: Boolean = true,
)

/** Photos go out this big on their long side; document pages a little bigger, for small print. */
internal const val SHARE_PHOTO_SIDE = 1280
internal const val SHARE_DOC_SIDE = 1600
/** A still picture is sent this often: enough for someone joining to get it at once. */
internal const val SHARE_STILL_FPS = 5
/**
 * At most this many pictures a second of a still: while the host draws on it (owner 12-06), each
 * change goes out as a new picture at once, and lines move smoothly at this rate.
 */
internal const val SHARE_INK_FPS = 20

/**
 * The photo or document page I present, to draw on: [id] is "<presentation>-<page>" (each page
 * keeps its own drawing: MeetSession.inkItems), [paper] the clean picture, [ratio] its width / height.
 */
internal data class MeetInkPage(val id: String, val paper: ImageBitmap, val ratio: Float)

/** Width and height rounded down to a multiple of 16 (some hardware encoders want it), at most `side` long. */
private fun fit(w: Int, h: Int, side: Int): Pair<Int, Int> {
    val s = minOf(1f, side.toFloat() / maxOf(w, h))
    return maxOf(16, (w * s).toInt() and 15.inv()) to maxOf(16, (h * s).toInt() and 15.inv())
}

/** A picked photo, the right way up, at most `side` on its long side. Null if it can't be read. */
internal fun meetLoadPhoto(ctx: Context, uri: Uri, side: Int): Bitmap? = runCatching {
    if (Build.VERSION.SDK_INT >= 28) {
        val src = ImageDecoder.createSource(ctx.contentResolver, uri)
        ImageDecoder.decodeBitmap(src) { d, info, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE // its pixels are read for the encoder
            val (w, h) = fit(info.size.width, info.size.height, side)
            d.setTargetSize(w, h)
        }
    } else {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= side) sample *= 2
        val raw = ctx.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: return@runCatching null
        val turn = ctx.contentResolver.openInputStream(uri)?.use {
            when (ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
        } ?: 0f
        if (turn == 0f) raw
        else Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, Matrix().apply { postRotate(turn) }, true)
    }
}.onFailure { Log.w(TAG, "photo not read: ${it.message}") }.getOrNull()

/**
 * Sends one still picture (a photo, a document page) over and over, a few times a second. [show]
 * swaps the picture; the encoder sees the same frame again and sends almost nothing until it changes.
 */
internal class MeetStillFrames : VideoCapturer {
    private var observer: CapturerObserver? = null
    private var timer: ScheduledExecutorService? = null
    /** The picture, ready for the encoder. Guarded by `this`. */
    private var frame: JavaI420Buffer? = null
    /** The last picture's RGBA bytes, kept for the next of the same size (a drawing sends many a second). */
    private val rgbaLock = Any()
    private var rgba: ByteBuffer? = null
    /** When a picture last went (System.nanoTime), and whether this has stopped for good. Guarded by `this`. */
    private var lastTick = 0L
    private var gone = false

    /** Show this picture from now on (any size: it's scaled to a multiple of 16). */
    fun show(b: Bitmap) {
        val (w, h) = fit(b.width, b.height, maxOf(b.width, b.height))
        val sized = if (w == b.width && h == b.height && b.config == Bitmap.Config.ARGB_8888) b
        else Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { out ->
            Canvas(out).drawBitmap(b, null, android.graphics.Rect(0, 0, w, h), Paint(Paint.FILTER_BITMAP_FLAG))
        }
        val buf = JavaI420Buffer.allocate(w, h) // new each time: the encoder may still hold the last one
        synchronized(rgbaLock) {
            val bytes = rgba?.takeIf { it.capacity() == w * h * 4 } ?: ByteBuffer.allocateDirect(w * h * 4).also { rgba = it }
            bytes.clear()
            sized.copyPixelsToBuffer(bytes) // bytes R, G, B, A: what libyuv calls ABGR
            bytes.rewind()
            YuvHelper.ABGRToI420(bytes, w * 4, buf.dataY, buf.strideY, buf.dataU, buf.strideU, buf.dataV, buf.strideV, w, h)
        }
        if (sized !== b) sized.recycle()
        synchronized(this) {
            if (gone) { // a drawing that came after presenting stopped
                buf.release()
                return
            }
            frame?.release()
            frame = buf
        }
        tick() // at once, not up to 200 ms later
    }

    override fun initialize(helper: SurfaceTextureHelper?, ctx: Context?, obs: CapturerObserver?) {
        observer = obs
    }

    @Synchronized
    override fun startCapture(width: Int, height: Int, framerate: Int) {
        if (timer != null) return
        observer?.onCapturerStarted(true)
        timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "meet-still") }.also {
            it.scheduleAtFixedRate({ runCatching { tick(again = true) } }, 0, 1000L / SHARE_STILL_FPS, TimeUnit.MILLISECONDS)
        }
    }

    @Synchronized
    override fun stopCapture() {
        val t = timer ?: return
        timer = null
        t.shutdown()
        t.awaitTermination(1, TimeUnit.SECONDS)
        observer?.onCapturerStopped()
    }

    override fun changeCaptureFormat(width: Int, height: Int, framerate: Int) {}

    override fun dispose() {
        runCatching { stopCapture() }
        synchronized(this) {
            gone = true
            frame?.release()
            frame = null
        }
        synchronized(rgbaLock) { rgba = null }
    }

    override fun isScreencast() = true

    /** Send the picture. `again`: the timer's repeat, skipped while drawing sends new ones anyway. */
    private fun tick(again: Boolean = false) {
        val obs = observer ?: return
        val buf = synchronized(this) {
            val now = System.nanoTime()
            if (gone || (again && now - lastTick < 150_000_000L)) return
            lastTick = now
            frame?.also { it.retain() }
        } ?: return
        val f = VideoFrame(buf, 0, System.nanoTime()) // takes the reference retained above
        obs.onFrameCaptured(f)
        f.release()
    }
}

/** A picked PDF, a page at a time. */
internal class MeetDoc(ctx: Context, uri: Uri) : Closeable {
    private val fd: ParcelFileDescriptor = ctx.contentResolver.openFileDescriptor(uri, "r") ?: throw IOException("can't open it")
    private val pdf: PdfRenderer = try {
        PdfRenderer(fd)
    } catch (e: Exception) {
        fd.close()
        throw IOException("not a PDF this phone can open")
    }
    val pages: Int get() = pdf.pageCount

    /** Page `i` (from 0) on white, at most [SHARE_DOC_SIDE] on its long side. */
    @Synchronized
    fun render(i: Int): Bitmap {
        val p = pdf.openPage(i)
        try {
            val (w, h) = fit(p.width * 4, p.height * 4, SHARE_DOC_SIDE) // points are small: draw it big, then fit
            val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            b.eraseColor(Color.WHITE)
            p.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            return b
        } finally {
            p.close()
        }
    }

    @Synchronized
    override fun close() {
        runCatching { pdf.close() }
        runCatching { fd.close() }
    }
}

/**
 * A picked video, played on the host's phone (its sound too, from the loudspeaker) with its pictures
 * going into the meeting as it plays. Loops until the host stops presenting.
 */
internal class MeetVideoFile(
    private val ctx: Context,
    private val uri: Uri,
    /** Called once if the video can't be played. */
    private val onFailed: (String) -> Unit,
) : VideoCapturer {
    private var helper: SurfaceTextureHelper? = null
    private var observer: CapturerObserver? = null
    private var player: MediaPlayer? = null
    private var surface: Surface? = null

    override fun initialize(h: SurfaceTextureHelper?, c: Context?, obs: CapturerObserver?) {
        helper = h
        observer = obs
    }

    @Synchronized
    override fun startCapture(width: Int, height: Int, framerate: Int) {
        val hp = helper ?: throw IllegalStateException("no surface for the video")
        if (player != null) return
        // Its size the right way up, before any picture arrives (the helper insists on knowing it).
        val (w, h) = videoSize() ?: throw IOException("not a video this phone can play")
        hp.setTextureSize(w, h)
        hp.startListening { frame -> observer?.onFrameCaptured(frame) }
        observer?.onCapturerStarted(true)
        val s = Surface(hp.surfaceTexture)
        surface = s
        player = MediaPlayer().apply {
            setDataSource(ctx, uri)
            setSurface(s)
            isLooping = true
            setOnErrorListener { _, what, extra ->
                onFailed("the video stopped playing ($what/$extra)")
                true
            }
            setOnPreparedListener { it.start() }
            prepareAsync()
        }
    }

    /** Width and height as the video is watched (a phone's upright video is stored on its side). */
    private fun videoSize(): Pair<Int, Int>? = runCatching {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(ctx, uri)
            val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val turn = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (w <= 0 || h <= 0) null else if (turn == 90 || turn == 270) h to w else w to h
        } finally {
            runCatching { r.release() }
        }
    }.getOrNull()

    /** Pause or carry on. */
    @Synchronized
    fun setPlaying(on: Boolean) {
        val p = player ?: return
        runCatching { if (on) p.start() else p.pause() }
    }

    @Synchronized
    override fun stopCapture() {
        val p = player ?: return
        player = null
        runCatching { p.stop() }
        runCatching { p.release() }
        runCatching { helper?.stopListening() }
        runCatching { surface?.release() }
        surface = null
        observer?.onCapturerStopped()
    }

    override fun changeCaptureFormat(width: Int, height: Int, framerate: Int) {}
    override fun dispose() { runCatching { stopCapture() } }
    override fun isScreencast() = false
}

package com.denvion.splitseal

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.text.TextPaint
import android.text.TextUtils
import android.util.Log
import android.view.Surface
import androidx.compose.ui.graphics.toArgb
import kotlinx.coroutines.flow.MutableStateFlow
import org.webrtc.EglBase
import org.webrtc.GlRectDrawer
import org.webrtc.GlTextureFrameBuffer
import org.webrtc.GlUtil
import org.webrtc.VideoFrame
import org.webrtc.VideoFrameDrawer
import org.webrtc.VideoSink
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

// Recording a meeting on the host's phone (owner 2026-12-15: "no option to record? add option to
// record and save option too").
//
// The phone records the meeting itself, not its screen: everyone's video laid out as on the
// meeting's screen (what is presented big on top, the people underneath), names on the pictures,
// and the meeting's sound (what the phone plays, i.e. everyone else, mixed with my microphone
// while it's on). No buttons, chat or sheets. Pictures come from the same WebRTC tracks the screen
// shows, drawn with GL into the video encoder's surface; sound from the audio device's two taps.
// Nothing leaves the phone and nothing changes on the meeting node. Everyone in the meeting is
// told while it records (Meet.kt "rec").
//
// The file is made in the app's own storage and waits there ([MeetRecordings]) until the person
// saves it to the phone, shares it or deletes it.

private const val TAG = "MeetRec"

/** What the recording shows at one moment (made on the meeting's thread). */
internal class RecScene(val tiles: List<RecTile>, val stage: RecTile?, val pip: Boolean)

/** One picture in the recording: whose ([key]), the name on it, their video (null: off). */
internal class RecTile(val key: String, val name: String, val track: VideoTrack?, val hand: Boolean)

/** Meeting recordings on this phone that wait for Save / Share / Delete. */
internal object MeetRecordings {
    /** Finished recordings not yet saved to the phone or deleted, oldest first. */
    val waiting = MutableStateFlow<List<File>>(emptyList())

    /** Under files/media: the app's file provider can hand them to the share sheet; no other app sees them. */
    fun dir(ctx: Context): File = File(ctx.filesDir, "media/meet-rec").apply { mkdirs() }

    /** A new recording's name: the meeting's title and the time ("Meeting 2026-12-15 20.13.05.mp4"). */
    fun newFile(ctx: Context, title: String): File {
        val stamp = SimpleDateFormat("yyyy-MM-dd HH.mm.ss", Locale.US).format(Date())
        val name = title.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), " ").trim().take(40).ifBlank { "Meeting" }
        return File(dir(ctx), "$name $stamp.mp4")
    }

    /**
     * Look again: after a recording is finished, and when the app starts. A recording an app never
     * finished (closed mid-recording) can't be played (an MP4's index is written at the end): it goes.
     */
    fun scan(ctx: Context) {
        val d = dir(ctx)
        val busy = MeetRecorder.writing
        d.listFiles()?.forEach { if (it.name.endsWith(PART) && it.path != busy?.path) it.delete() }
        waiting.value = d.listFiles()?.filter { it.name.endsWith(".mp4") && it.length() > 0 }?.sortedBy { it.lastModified() }.orEmpty()
    }

    /** Deleted: the app's own copy goes, and out of the group's folder. */
    fun forget(ctx: Context, f: File) {
        f.delete()
        RoomFiles.dropped(ctx, f.path)
        scan(ctx)
    }

    /**
     * Saved to the phone. A recording from a group's meeting stays in the group's folder
     * (RoomFiles.kt): it moves out of the waiting ones into kept/ (the box doesn't come back).
     * Any other has nowhere to show in the app, so the app's copy goes.
     */
    fun saved(ctx: Context, f: File) {
        if (!RoomFiles.has(ctx, f.path)) return forget(ctx, f)
        val kept = File(dir(ctx), "kept").apply { mkdirs() }
        val to = File(kept, f.name)
        if (f.renameTo(to)) RoomFiles.moved(ctx, f.path, to.path) else f.delete()
        scan(ctx)
    }

    /** "2:31 · 18 MB" (blocking: reads the file's length of time). */
    fun describe(f: File): String {
        val ms = runCatching {
            val r = MediaMetadataRetriever()
            try {
                r.setDataSource(f.path)
                r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
            } finally {
                r.release()
            }
        }.getOrNull()
        val mb = f.length() / 1_000_000.0
        val size = if (mb >= 10) "%.0f MB".format(Locale.US, mb) else "%.1f MB".format(Locale.US, mb)
        val time = ms?.let {
            val s = it / 1000
            if (s >= 3600) "%d:%02d:%02d".format(Locale.US, s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(Locale.US, s / 60, s % 60)
        }
        return listOfNotNull(time, size).joinToString(" · ")
    }

    const val PART = ".part"
}

/**
 * One recording. [begin] on the meeting's thread; then that thread calls [show] a few times a
 * second with who and what to record, [letGo] before the meeting closes its videos (a reconnect,
 * the end), and [stop] once. Everything else runs on the recording's own threads.
 */
internal class MeetRecorder(private val app: Context, private val out: File) {
    private val part = File(out.path + MeetRecordings.PART)
    val startedAt: Long = SystemClock.elapsedRealtime()

    private val stopping = AtomicBoolean(false)
    private var w = 720
    private var h = 1280
    /** The common start of the pictures' and the sound's times. */
    private var t0 = 0L

    private var venc: MediaCodec? = null
    private var aenc: MediaCodec? = null
    private var surface: Surface? = null
    private var muxer: MediaMuxer? = null
    private val muxLock = Any()
    private var vTrack = -1
    private var aTrack = -1
    private var muxing = false
    private var wroteVideo = false
    /** Coded pieces that came before the file could start (it needs both kinds' formats first). */
    private val early = ArrayList<Triple<Boolean, ByteArray, MediaCodec.BufferInfo>>()

    private val glThread = HandlerThread("meet-rec-gl")
    private lateinit var gl: Handler
    private var egl: EglBase? = null
    private var drawer: GlRectDrawer? = null
    private var frames: VideoFrameDrawer? = null
    private var frameNo = 0L
    private val texts = HashMap<String, Tex>()

    /** track -> its feed (the meeting's thread only). */
    private val feeds = HashMap<VideoTrack, Feed>()
    @Volatile private var scene: GlScene? = null

    private val mic = Pcm()
    private val played = Pcm()
    @Volatile private var soundDone = false
    private var soundThread: Thread? = null
    private var videoThread: Thread? = null
    @Volatile private var videoEnding = false
    private var trouble: ((String) -> Unit)? = null

    /** Start. Null when recording, otherwise why not. [onTrouble]: it had to stop by itself (once). */
    fun begin(onTrouble: (String) -> Unit): String? {
        trouble = onTrouble
        val free = out.parentFile?.usableSpace ?: 0L
        if (free < MIN_FREE_START) return "There isn't enough space on this phone to record (${free / 1_000_000} MB free)"
        return try {
            val v = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            venc = v
            val caps = v.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).videoCapabilities
            SIZES.firstOrNull { (a, b) -> caps.isSizeSupported(a, b) }?.let { (a, b) -> w = a; h = b }
            v.configure(
                MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, VIDEO_BPS)
                    setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                },
                null, null, MediaCodec.CONFIGURE_FLAG_ENCODE,
            )
            val surf = v.createInputSurface()
            surface = surf
            v.start()
            aenc = runCatching {
                MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                    configure(
                        MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, 1).apply {
                            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                            setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BPS)
                            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, CHUNK * 2 * 4)
                        },
                        null, null, MediaCodec.CONFIGURE_FLAG_ENCODE,
                    )
                    start()
                }
            }.onFailure { Log.w(TAG, "no sound in this recording", it) }.getOrNull()
            writing = part
            muxer = MediaMuxer(part.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            t0 = System.nanoTime()

            glThread.start()
            gl = Handler(glThread.looper)
            val ready = CountDownLatch(1)
            var glWhy: Throwable? = null
            gl.post {
                try {
                    val e = EglBase.create(MeetRtc.egl.eglBaseContext, EglBase.CONFIG_RECORDABLE)
                    e.createSurface(surf)
                    e.makeCurrent()
                    egl = e
                    drawer = GlRectDrawer()
                    frames = VideoFrameDrawer()
                } catch (t: Throwable) {
                    glWhy = t
                }
                ready.countDown()
            }
            if (!ready.await(3, TimeUnit.SECONDS) || egl == null) throw IllegalStateException(glWhy?.message ?: "no picture surface")
            gl.post(tick)

            videoThread = Thread({ drainVideo() }, "meet-rec-video").also { it.start() }
            soundThread = Thread({ soundLoop() }, "meet-rec-sound").also { it.start() }
            Log.i(TAG, "recording ${w}x$h to ${out.name} (sound ${aenc != null})")
            null
        } catch (e: Exception) {
            Log.w(TAG, "recording didn't start", e)
            stopping.set(true)
            release()
            part.delete()
            writing = null
            "This phone couldn't start recording: ${e.message ?: "unknown error"}"
        }
    }

    // ── what to record (the meeting's thread) ──

    /** Who and what to record now. Puts this recording on new videos and takes it off gone ones. */
    fun show(s: RecScene) {
        if (stopping.get()) return
        val want = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<VideoTrack, Boolean>())
        s.tiles.mapNotNullTo(want) { it.track }
        s.stage?.track?.let { want.add(it) }
        for ((t, f) in feeds.entries.toList()) {
            if (t in want) continue
            runCatching { t.removeSink(f) }
            feeds.remove(t)
            post { f.free() }
        }
        for (t in want) {
            if (feeds.containsKey(t)) continue
            val f = Feed()
            if (runCatching { t.addSink(f) }.isSuccess) feeds[t] = f
        }
        fun tile(t: RecTile) = GlTile(t.key, t.name, t.track?.let { feeds[it] }, t.hand)
        scene = GlScene(s.tiles.map(::tile), s.stage?.let(::tile), s.pip)
    }

    /** Before the meeting closes its videos: off all of them (the last pictures stay until [show]). */
    fun letGo() {
        for ((t, f) in feeds) {
            runCatching { t.removeSink(f) }
            post { f.free() }
        }
        feeds.clear()
    }

    /** The meeting's sound: my microphone (only while it's on) and what the phone plays. */
    fun onMic(s: JavaAudioDeviceModule.AudioSamples, on: Boolean) {
        if (on && !stopping.get()) mic.put(s)
    }

    fun onPlayed(s: JavaAudioDeviceModule.AudioSamples) {
        if (!stopping.get()) played.put(s)
    }

    /**
     * Finish the file on the recording's own threads; [done] then gets it, or null if nothing
     * usable came of it. Once ([letGo] first, on the meeting's thread).
     */
    fun stop(done: (File?) -> Unit) {
        if (!stopping.compareAndSet(false, true)) return
        Thread({
            var result: File? = null
            try {
                // the last picture, then the end of the pictures (on the GL thread: after its last frame)
                val ended = CountDownLatch(1)
                if (!post { runCatching { venc?.signalEndOfInputStream() }; ended.countDown() }) ended.countDown()
                ended.await(2, TimeUnit.SECONDS)
                videoEnding = true
                soundDone = true
                soundThread?.join(5000)
                videoThread?.join(5000)
                val ok = synchronized(muxLock) {
                    muxing && wroteVideo && runCatching { muxer?.stop() }.onFailure { Log.w(TAG, "file not finished", it) }.isSuccess
                }
                release()
                if (ok && part.renameTo(out)) result = out else part.delete()
            } catch (e: Throwable) {
                Log.w(TAG, "recording didn't finish", e)
                release()
                part.delete()
            }
            writing = null
            Log.i(TAG, "recording ${out.name}: ${if (result != null) "${result.length()} bytes" else "nothing kept"}; sound in: mic ${mic.about()}, played ${played.about()}")
            done(result)
        }, "meet-rec-end").start()
    }

    private fun post(r: () -> Unit): Boolean = runCatching { glThread.isAlive && gl.post(r) }.getOrDefault(false)

    private fun release() {
        if (glThread.isAlive) {
            val freed = CountDownLatch(1)
            if (post {
                    runCatching {
                        scene?.let { s -> (s.tiles + listOfNotNull(s.stage)).forEach { it.feed?.free() } }
                        for (t in texts.values) GLES20.glDeleteTextures(1, intArrayOf(t.id), 0)
                        texts.clear()
                        drawer?.release()
                        frames?.release()
                        egl?.release()
                    }
                    egl = null
                    freed.countDown()
                }
            ) freed.await(2, TimeUnit.SECONDS)
            glThread.quitSafely()
        }
        runCatching { venc?.stop() }
        runCatching { venc?.release() }
        runCatching { aenc?.stop() }
        runCatching { aenc?.release() }
        runCatching { surface?.release() }
        runCatching { muxer?.release() }
        venc = null; aenc = null; surface = null; muxer = null
    }

    // ── pictures (the GL thread) ──

    private class GlScene(val tiles: List<GlTile>, val stage: GlTile?, val pip: Boolean)
    private class GlTile(val key: String, val name: String, val feed: Feed?, val hand: Boolean)
    private class Rect(val x: Int, val y: Int, val w: Int, val h: Int)
    private class Placed(val tile: GlTile, val r: Rect, val stage: Boolean = false, val small: Boolean = false)
    private class Tex(val id: Int, val w: Int, val h: Int, var used: Long)

    /**
     * One video: its newest picture copied into a texture of its own as it comes, so the camera or
     * decoder that made it can go on at once (they wait for each picture to be let go).
     */
    private inner class Feed : VideoSink {
        private val lock = Any()
        private var pending: VideoFrame? = null
        private var posted = false
        @Volatile var gone = false
        // the GL thread's
        var fbo: GlTextureFrameBuffer? = null
        var fw = 0
        var fh = 0

        override fun onFrame(frame: VideoFrame) {
            if (gone || stopping.get()) return
            synchronized(lock) {
                pending?.release()
                frame.retain()
                pending = frame
                if (posted) return
                posted = true
            }
            if (!post { grab() }) synchronized(lock) {
                pending?.release()
                pending = null
                posted = false
            }
        }

        fun grab() {
            val f = synchronized(lock) {
                posted = false
                pending.also { pending = null }
            } ?: return
            try {
                if (gone || egl == null) return
                var a = f.rotatedWidth
                var b = f.rotatedHeight
                if (a <= 0 || b <= 0) return
                val s = minOf(1f, FEED_SIDE / maxOf(a, b).toFloat())
                a = maxOf(2, (a * s).toInt())
                b = maxOf(2, (b * s).toInt())
                val buf = fbo ?: GlTextureFrameBuffer(GLES20.GL_RGBA).also { fbo = it }
                buf.setSize(a, b)
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, buf.frameBufferId)
                val d = drawer ?: return
                frames?.drawFrame(f, d, null, 0, 0, a, b)
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                fw = a
                fh = b
            } catch (e: Exception) {
                Log.w(TAG, "a picture wasn't taken", e)
            } finally {
                f.release()
            }
        }

        /** The GL thread. */
        fun free() {
            gone = true
            synchronized(lock) {
                pending?.release()
                pending = null
            }
            runCatching { fbo?.release() }
            fbo = null
            fw = 0
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (stopping.get()) return
            val e = egl ?: return
            try {
                draw()
                // the sound is mixed CUSHION late (Pcm), so the pictures are stamped as late
                e.swapBuffers(System.nanoTime() - t0 + CUSHION_NS)
            } catch (x: Exception) {
                Log.w(TAG, "a frame wasn't drawn", x)
            }
            frameNo++
            if (frameNo % 100 == 0L) dropOldTexts()
            val next = t0 + (((System.nanoTime() - t0) / FRAME_NS) + 1) * FRAME_NS
            gl.postDelayed(this, maxOf(1L, (next - System.nanoTime()) / 1_000_000))
        }
    }

    private fun draw() {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, w, h)
        fill(Rect(0, 0, w, h), BG)
        val s = scene ?: return
        for (p in layout(s)) {
            if (p.stage) drawStage(p) else drawTile(p)
        }
    }

    /** As the meeting's screen lays them out (MeetScreens.kt MeetFull), without its buttons. */
    private fun layout(s: GlScene): List<Placed> {
        val out = ArrayList<Placed>()
        val x0 = PAD
        val y0 = PAD
        val cw = w - 2 * PAD
        val ch = h - 2 * PAD
        val stage = s.stage
        if (stage != null) {
            val sh = (ch * STAGE_SHARE).toInt()
            out += Placed(stage, Rect(x0, y0, cw, sh), stage = true)
            val rowY = y0 + sh + GAP
            val rowH = ch - sh - GAP
            val tw = (rowH * 0.8f).toInt()
            var x = x0
            for (t in s.tiles) {
                if (x + tw > x0 + cw) break
                out += Placed(t, Rect(x, rowY, tw, rowH), small = true)
                x += tw + GAP
            }
            return out
        }
        val n = s.tiles.size
        when {
            n == 0 -> {}
            n == 1 -> out += Placed(s.tiles[0], Rect(x0, y0, cw, ch))
            s.pip && n == 2 -> {
                out += Placed(s.tiles[0], Rect(x0, y0, cw, ch))
                val pw = (w * 0.27f).toInt()
                val ph = pw * 3 / 2
                out += Placed(s.tiles[1], Rect(x0 + cw - pw - GAP, y0 + ch - ph - GAP, pw, ph), small = true)
            }
            else -> {
                val cols = if (n <= 2) 1 else 2
                val rows = s.tiles.chunked(cols)
                val cellH = (ch - (rows.size - 1) * GAP) / rows.size
                rows.forEachIndexed { r, row ->
                    val cellW = (cw - (row.size - 1) * GAP) / row.size
                    row.forEachIndexed { c, t -> out += Placed(t, Rect(x0 + c * (cellW + GAP), y0 + r * (cellH + GAP), cellW, cellH)) }
                }
            }
        }
        return out
    }

    private fun drawTile(p: Placed) {
        val r = p.r
        fill(r, TILE)
        val f = p.tile.feed?.takeIf { !it.gone && it.fw > 0 }
        val tex = f?.fbo
        if (f != null && tex != null) {
            cover(tex.textureId, f.fw, f.fh, r)
        } else {
            val d = (minOf(r.w, r.h) * if (p.small) 0.42f else 0.34f).toInt().coerceAtMost(220)
            val t = text("A|${p.tile.name}|$d") { avatarBitmap(p.tile.name, d) }
            blit(t, r.x + (r.w - t.w) / 2, r.y + (r.h - t.h) / 2)
        }
        val px = if (p.small) 19f else 26f
        val inset = if (p.small) 8 else 14
        val words = (if (p.tile.hand) "✋ " else "") + p.tile.name
        val avail = r.w - 2 * inset
        if (avail > 40) {
            val t = text("L|$words|$px|$avail") { labelBitmap(words, px, avail) }
            blit(t, r.x + inset, r.y + r.h - inset - t.h)
        }
    }

    private fun drawStage(p: Placed) {
        val r = p.r
        fill(r, STAGE)
        val f = p.tile.feed?.takeIf { !it.gone && it.fw > 0 }
        val tex = f?.fbo
        if (f != null && tex != null) {
            fit(tex.textureId, f.fw, f.fh, r)
        } else {
            val t = text("L|${p.tile.name}|28|${r.w - 40}") { labelBitmap(p.tile.name, 28f, r.w - 40) }
            blit(t, r.x + (r.w - t.w) / 2, r.y + (r.h - t.h) / 2)
        }
    }

    /** A plain rectangle, top-left coordinates. */
    private fun fill(r: Rect, argb: Int) {
        GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
        GLES20.glScissor(r.x, h - r.y - r.h, r.w, r.h)
        GLES20.glClearColor(((argb shr 16) and 255) / 255f, ((argb shr 8) and 255) / 255f, (argb and 255) / 255f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
    }

    /** A video filling [r], its middle kept (as on the screen's tiles). */
    private fun cover(tex: Int, tw: Int, th: Int, r: Rect) {
        val fa = tw / th.toFloat()
        val ra = r.w / r.h.toFloat()
        var sx = 1f
        var sy = 1f
        if (fa > ra) sx = ra / fa else sy = fa / ra
        val m = floatArrayOf(sx, 0f, 0f, 0f, 0f, sy, 0f, 0f, 0f, 0f, 1f, 0f, 0.5f - 0.5f * sx, 0.5f - 0.5f * sy, 0f, 1f)
        drawer?.drawRgb(tex, m, tw, th, r.x, h - r.y - r.h, r.w, r.h)
    }

    /** What is presented: all of it inside [r] (nothing cut off). */
    private fun fit(tex: Int, tw: Int, th: Int, r: Rect) {
        val fa = tw / th.toFloat()
        val vw: Int
        val vh: Int
        if (fa > r.w / r.h.toFloat()) {
            vw = r.w
            vh = (r.w / fa).toInt()
        } else {
            vh = r.h
            vw = (r.h * fa).toInt()
        }
        val vx = r.x + (r.w - vw) / 2
        val vy = r.y + (r.h - vh) / 2
        drawer?.drawRgb(tex, IDENTITY, tw, th, vx, h - vy - vh, vw, vh)
    }

    /** A picture made with Android's canvas (a name, an initial), drawn at x, y (its top-left). */
    private fun blit(t: Tex, x: Int, y: Int) {
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA) // the canvas's pixels are premultiplied
        drawer?.drawRgb(t.id, FLIP, t.w, t.h, x, h - y - t.h, t.w, t.h)
        GLES20.glDisable(GLES20.GL_BLEND)
    }

    private fun text(key: String, make: () -> Bitmap): Tex {
        texts[key]?.let {
            it.used = frameNo
            return it
        }
        val b = make()
        val id = GlUtil.generateTexture(GLES20.GL_TEXTURE_2D)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, id)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, b, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        val t = Tex(id, b.width, b.height, frameNo)
        b.recycle()
        texts[key] = t
        return t
    }

    private fun dropOldTexts() {
        val old = texts.filterValues { frameNo - it.used > 100 }
        for ((k, t) in old) {
            GLES20.glDeleteTextures(1, intArrayOf(t.id), 0)
            texts.remove(k)
        }
    }

    private fun labelBitmap(words: String, px: Float, maxW: Int): Bitmap {
        val p = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFFFFF.toInt()
            textSize = px
            typeface = Typeface.DEFAULT_BOLD
        }
        val padH = px * 0.5f
        val padV = px * 0.28f
        val shown = TextUtils.ellipsize(words, p, maxW - 2 * padH, TextUtils.TruncateAt.END).toString()
        val bw = (p.measureText(shown) + 2 * padH).toInt().coerceAtLeast(2)
        val bh = (p.descent() - p.ascent() + 2 * padV).toInt()
        val b = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        Canvas(b).apply {
            drawRoundRect(RectF(0f, 0f, bw.toFloat(), bh.toFloat()), px * 0.4f, px * 0.4f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x99000000.toInt() })
            drawText(shown, padH, padV - p.ascent(), p)
        }
        return b
    }

    private fun avatarBitmap(name: String, d: Int): Bitmap {
        val b = Bitmap.createBitmap(d, d, Bitmap.Config.ARGB_8888)
        Canvas(b).apply {
            drawCircle(d / 2f, d / 2f, d / 2f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = avatarColor(name).toArgb() })
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFFFFFFFF.toInt()
                textSize = d / 2.6f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                textAlign = Paint.Align.CENTER
            }
            drawText(initials(name).ifBlank { "?" }, d / 2f, d / 2f - (p.ascent() + p.descent()) / 2, p)
        }
        return b
    }

    // ── coded pictures and sound into the file ──

    private fun drainVideo() {
        val v = venc ?: return
        val info = MediaCodec.BufferInfo()
        var deadline = Long.MAX_VALUE
        try {
            while (true) {
                if (videoEnding && deadline == Long.MAX_VALUE) deadline = SystemClock.elapsedRealtime() + 3000
                if (SystemClock.elapsedRealtime() > deadline) break
                if (take(v, info, video = true, waitUs = 10_000) == END) break
            }
        } catch (e: Exception) {
            Log.w(TAG, "pictures stopped", e)
        }
    }

    /** One coded piece out of [c] into the file: [TOOK] one, [NONE] ready yet, or the stream's [END]. */
    private fun take(c: MediaCodec, info: MediaCodec.BufferInfo, video: Boolean, waitUs: Long): Int {
        val i = c.dequeueOutputBuffer(info, waitUs)
        when {
            i == MediaCodec.INFO_TRY_AGAIN_LATER -> return NONE
            i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> addTrack(video, c.outputFormat)
            i >= 0 -> {
                val buf = c.getOutputBuffer(i)
                if (buf != null && info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    write(video, buf, info)
                }
                c.releaseOutputBuffer(i, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return END
            }
        }
        return TOOK
    }

    private fun addTrack(video: Boolean, f: MediaFormat) = synchronized(muxLock) {
        val m = muxer ?: return@synchronized
        if (muxing) return@synchronized
        if (video) vTrack = m.addTrack(f) else aTrack = m.addTrack(f)
        if (vTrack >= 0 && (aTrack >= 0 || aenc == null)) {
            m.start()
            muxing = true
            for ((isVideo, bytes, info) in early) {
                m.writeSampleData(if (isVideo) vTrack else aTrack, ByteBuffer.wrap(bytes), info)
                if (isVideo) wroteVideo = true
            }
            early.clear()
        }
    }

    private fun write(video: Boolean, buf: ByteBuffer, info: MediaCodec.BufferInfo) = synchronized(muxLock) {
        if (!muxing) {
            if (early.size < 4000) {
                val bytes = ByteArray(info.size).also { buf.get(it) }
                early += Triple(video, bytes, MediaCodec.BufferInfo().apply { set(0, info.size, info.presentationTimeUs, info.flags) })
            }
            return@synchronized
        }
        muxer?.writeSampleData(if (video) vTrack else aTrack, buf, info)
        if (video) wroteVideo = true
    }

    /** Mixes the sound every 10 ms, in time with the clock the pictures use. */
    private fun soundLoop() {
        val a = aenc
        val info = MediaCodec.BufferInfo()
        val mix = IntArray(CHUNK)
        val pcm = ShortArray(CHUNK)
        var written = 0L
        var nextSpaceCheck = SystemClock.elapsedRealtime() + 5000
        try {
            while (!soundDone) {
                if (a != null) {
                    var due = (System.nanoTime() - t0) * RATE / 1_000_000_000L - written
                    while (due > 0) {
                        val n = minOf(due, CHUNK.toLong()).toInt()
                        java.util.Arrays.fill(mix, 0, n, 0)
                        mic.mixInto(mix, n)
                        played.mixInto(mix, n)
                        for (i in 0 until n) pcm[i] = mix[i].coerceIn(-32768, 32767).toShort()
                        feed(a, info, pcm, n, written * 1_000_000L / RATE)
                        written += n
                        due -= n
                    }
                    while (take(a, info, video = false, waitUs = 0) == TOOK) continue
                }
                if (SystemClock.elapsedRealtime() > nextSpaceCheck) {
                    nextSpaceCheck = SystemClock.elapsedRealtime() + 5000
                    if ((out.parentFile?.usableSpace ?: 0L) < MIN_FREE_RUN) {
                        trouble?.invoke("Recording stopped: this phone is nearly out of space")
                        trouble = null
                    }
                }
                Thread.sleep(10)
            }
            if (a != null) {
                var i = -1
                val until = SystemClock.elapsedRealtime() + 1000
                while (i < 0 && SystemClock.elapsedRealtime() < until) i = a.dequeueInputBuffer(10_000)
                if (i >= 0) a.queueInputBuffer(i, 0, 0, written * 1_000_000L / RATE, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                val end = SystemClock.elapsedRealtime() + 2000
                while (SystemClock.elapsedRealtime() < end) if (take(a, info, video = false, waitUs = 10_000) == END) break
            }
        } catch (e: Exception) {
            Log.w(TAG, "sound stopped", e)
        }
    }

    private fun feed(a: MediaCodec, info: MediaCodec.BufferInfo, pcm: ShortArray, n: Int, ptsUs: Long) {
        var off = 0
        var tries = 0
        while (off < n && tries < 50) {
            val i = a.dequeueInputBuffer(5_000)
            if (i < 0) {
                tries++
                while (take(a, info, video = false, waitUs = 0) == TOOK) continue
                continue
            }
            val b = a.getInputBuffer(i) ?: continue
            b.clear()
            val k = minOf(n - off, b.remaining() / 2)
            b.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(pcm, off, k)
            a.queueInputBuffer(i, 0, k * 2, ptsUs + off * 1_000_000L / RATE, 0)
            off += k
        }
    }

    /**
     * 48 kHz mono sound from one source, waiting to be mixed. It is let out only once [CUSHION]
     * has gathered (again after a gap, say a mute), so 10 ms pieces arriving a little unevenly
     * never leave holes; a backlog past [BACKLOG] (the two clocks drifting) is cut back.
     */
    private class Pcm {
        private val ring = ShortArray(RATE * 2)
        private var head = 0
        private var size = 0
        private var primed = false
        private var pos = 0.0
        private var last: Short = 0
        /** For the log: how much came in (48 kHz samples) and the loudest. */
        private var total = 0L
        private var peak = 0

        @Synchronized
        fun put(s: JavaAudioDeviceModule.AudioSamples) {
            if (s.audioFormat != AudioFormat.ENCODING_PCM_16BIT) return
            val ch = s.channelCount.coerceAtLeast(1)
            val d = s.data
            val n = d.size / (2 * ch)
            if (n == 0) return
            fun at(i: Int): Short {
                var sum = 0
                for (c in 0 until ch) {
                    val j = (i * ch + c) * 2
                    sum += ((d[j + 1].toInt() shl 8) or (d[j].toInt() and 0xFF)).toShort().toInt()
                }
                return (sum / ch).toShort()
            }
            if (s.sampleRate == RATE) {
                for (i in 0 until n) push(at(i))
            } else {
                // straight lines between the samples; index -1 is the previous piece's last
                val step = s.sampleRate.toDouble() / RATE
                while (pos < n - 1) {
                    val i = kotlin.math.floor(pos).toInt()
                    val f = pos - i
                    val a = if (i < 0) last.toInt() else at(i).toInt()
                    val b = at(i + 1).toInt()
                    push((a + (b - a) * f).toInt().toShort())
                    pos += step
                }
                pos -= n
                last = at(n - 1)
            }
        }

        @Synchronized
        fun about() = "%.1f s, peak %d".format(Locale.US, total / RATE.toDouble(), peak)

        private fun push(v: Short) {
            total++
            if (kotlin.math.abs(v.toInt()) > peak) peak = kotlin.math.abs(v.toInt())
            if (size == ring.size) {
                head = (head + 1) % ring.size
                size--
            }
            ring[(head + size) % ring.size] = v
            size++
        }

        @Synchronized
        fun mixInto(out: IntArray, n: Int) {
            if (size > BACKLOG) {
                val cut = size - CUSHION
                head = (head + cut) % ring.size
                size -= cut
            }
            if (!primed) {
                if (size < CUSHION) return
                primed = true
            }
            val k = minOf(n, size)
            for (i in 0 until k) out[i] += ring[(head + i) % ring.size].toInt()
            head = (head + k) % ring.size
            size -= k
            if (k < n) primed = false
        }
    }

    companion object {
        /** The recording being written now (its unfinished file), or null. */
        @Volatile var writing: File? = null
            private set

        /** Portrait, as the meeting is on the phone; smaller where an encoder can't do 720 x 1280. */
        private val SIZES = listOf(720 to 1280, 540 to 960, 480 to 848, 1280 to 720)
        private const val TOOK = 0
        private const val NONE = 1
        private const val END = 2
        private const val FPS = 20
        private const val FRAME_NS = 1_000_000_000L / FPS
        private const val VIDEO_BPS = 1_600_000
        private const val RATE = 48_000
        private const val AUDIO_BPS = 96_000
        private const val CHUNK = 1024
        private const val CUSHION = RATE / 10 // 100 ms
        private const val CUSHION_NS = 100_000_000L
        private const val BACKLOG = RATE * 3 / 10 // 300 ms
        /** A video's own copy is at most this on its long side. */
        private const val FEED_SIDE = 1280f
        private const val MIN_FREE_START = 300_000_000L
        private const val MIN_FREE_RUN = 120_000_000L
        private const val PAD = 16
        private const val GAP = 10
        /** As the screen (MeetScreens.kt STAGE_SHARE). */
        private const val STAGE_SHARE = 0.825f
        private const val BG = 0xFF0F1318.toInt()
        private const val TILE = 0xFF1E242C.toInt()
        private const val STAGE = 0xFF0A0D11.toInt()
        private val IDENTITY = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)
        /** A canvas picture's first row is its top; GL's is the bottom. */
        private val FLIP = floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 1f, 0f, 1f)
    }
}

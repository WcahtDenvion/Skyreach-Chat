package com.denvion.splitseal

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Surface
import androidx.camera.core.ImageProxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

// ───────────────────── squad live: camera → frames → screen ─────────────────────
//
// What one segment carries before seal-ffi (live.rs) encrypts, signs and chains it:
//
//   "DLV1" | i64 wall_at_pts0_us | u16 width | u16 height | u16 sps_len | sps | u16 pps_len | pps
//          | u32 audio_rate (0 = no audio) | u8 channels | u16 asc_len | asc
//          | u32 frames | per frame: u8 track (1 video, 2 audio, 3 chat, 4 out, 5 show) | u8 flags (1 = key frame)
//                                    | i64 pts_us | u32 len | bytes
//
// A chat frame is one signed message (UTF-8 JSON, seal-ffi live.rs "comment") at the moment of
// the stream it was said, so every viewer shows it with that picture, and the segment's
// signature and chain cover it. Players that predate chat skip track 3.
//
// An "out" frame (track 4, UTF-8 JSON {"out": [identity prefix, …]}) lists who the streamer
// kicked out or banned. It rides in every segment, signed like the rest, so a viewer's app can't
// be told it was removed by anyone but the streamer, and a removed viewer who comes back to a
// public live (whose key anyone can read) is turned away again. Older players skip it.
//
// A "show" frame (track 5, UTF-8 JSON {"show": {...}}, LiveShow.kt) says what the streamer is
// showing over the picture now: a photo, a video or a file from the live's folder, sealed under
// the live's key into pieces of its own on the relays, which the frame names. It rides in every
// segment while something is shown; a segment without one means nothing is. Older players skip it.
//
// Little-endian. Every segment repeats the codec setup, so a viewer can start at any segment
// holding a key frame. Video is H.264 (baseline, no B-frames), audio AAC-LC: both phones
// decode them in hardware. `wall_at_pts0_us` maps the streamer's timeline to wall time, which is
// how the viewer shows how far behind live it is.
//
// No video container (MP4, HLS) on purpose: the viewer feeds the frames straight into its
// decoders, so there is no per-file start-up between segments and nothing buffers seconds ahead.

private const val TAG = "Live"

/** One segment: about half a second. A key frame every second, so a new viewer starts fast. */
internal const val LIVE_SEG_MS = 500L
/** Segments per relay piece list (30 s). Small lists keep each viewer poll a few KB. */
internal const val LIVE_PART_SEGMENTS = 60
private const val FPS = 24
/** Screen lives: games move fast, and a still screen costs nothing (the encoder repeats frames). */
private const val SCREEN_FPS = 30
/** The chat list's live tile (Live.kt LiveThumbs): a square picture this many pixels a side, this often. */
internal const val LIVE_THUMB_SIDE = 200
private const val LIVE_THUMB_EVERY_US = 3_000_000L

/**
 * A small square picture of a camera frame (the middle of it, upright as viewers see it), for the
 * chat list's live tile. Reads the frame's planes directly, one source pixel per picture pixel, so
 * it takes a few milliseconds. Turns as [LiveEncoder]'s copyYuvTurned does.
 */
private fun thumbOf(img: ImageProxy, rot: Int): Bitmap {
    val sw = img.width
    val sh = img.height
    val sideways = rot == 90 || rot == 270
    val upW = if (sideways) sh else sw
    val upH = if (sideways) sw else sh
    val c = minOf(upW, upH)
    val ox = (upW - c) / 2
    val oy = (upH - c) / 2
    val yP = img.planes[0]
    val uP = img.planes[1]
    val vP = img.planes[2]
    val yB = yP.buffer
    val uB = uP.buffer
    val vB = vP.buffer
    val side = LIVE_THUMB_SIDE
    val px = IntArray(side * side)
    for (i in 0 until side) {
        val y = oy + ((i * 2 + 1) * c) / (2 * side)
        for (j in 0 until side) {
            val x = ox + ((j * 2 + 1) * c) / (2 * side)
            val sx: Int
            val sy: Int
            when (rot) {
                90 -> { sx = y; sy = sh - 1 - x }
                180 -> { sx = sw - 1 - x; sy = sh - 1 - y }
                270 -> { sx = sw - 1 - y; sy = x }
                else -> { sx = x; sy = y }
            }
            val lum = yB.get(sy * yP.rowStride + sx * yP.pixelStride).toInt() and 0xFF
            val u = (uB.get((sy / 2) * uP.rowStride + (sx / 2) * uP.pixelStride).toInt() and 0xFF) - 128
            val v = (vB.get((sy / 2) * vP.rowStride + (sx / 2) * vP.pixelStride).toInt() and 0xFF) - 128
            val r = (lum + 1.402f * v).toInt().coerceIn(0, 255)
            val g = (lum - 0.344f * u - 0.714f * v).toInt().coerceIn(0, 255)
            val b = (lum + 1.772f * u).toInt().coerceIn(0, 255)
            px[i * side + j] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
    }
    return Bitmap.createBitmap(px, side, side, Bitmap.Config.ARGB_8888)
}
private const val AUDIO_RATE = 44_100

internal class LiveFrame(val track: Int, val key: Boolean, val ptsUs: Long, val data: ByteArray)

internal class LiveConfig(
    val width: Int,
    val height: Int,
    val sps: ByteArray,
    val pps: ByteArray,
    val audioRate: Int,
    val channels: Int,
    val asc: ByteArray,
    val wallAtPts0Us: Long,
) {
    fun sameVideo(o: LiveConfig?) =
        o != null && o.width == width && o.height == height && o.sps.contentEquals(sps) && o.pps.contentEquals(pps)

    fun sameAudio(o: LiveConfig?) =
        o != null && o.audioRate == audioRate && o.channels == channels && o.asc.contentEquals(asc)
}

internal object LiveFormat {
    private val MAGIC = "DLV1".toByteArray()

    fun write(cfg: LiveConfig, frames: List<LiveFrame>): ByteArray {
        val size = 4 + 8 + 2 + 2 + 2 + cfg.sps.size + 2 + cfg.pps.size + 4 + 1 + 2 + cfg.asc.size + 4 +
            frames.sumOf { 1 + 1 + 8 + 4 + it.data.size }
        val b = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
        b.put(MAGIC).putLong(cfg.wallAtPts0Us)
        b.putShort(cfg.width.toShort()).putShort(cfg.height.toShort())
        b.putShort(cfg.sps.size.toShort()).put(cfg.sps)
        b.putShort(cfg.pps.size.toShort()).put(cfg.pps)
        b.putInt(cfg.audioRate).put(cfg.channels.toByte())
        b.putShort(cfg.asc.size.toShort()).put(cfg.asc)
        b.putInt(frames.size)
        for (f in frames) {
            b.put(f.track.toByte()).put((if (f.key) 1 else 0).toByte()).putLong(f.ptsUs).putInt(f.data.size).put(f.data)
        }
        return b.array()
    }

    /** null for anything malformed: a bad segment is skipped, never crashes the player. */
    fun read(bytes: ByteArray): Pair<LiveConfig, List<LiveFrame>>? = runCatching {
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val m = ByteArray(4).also { b.get(it) }
        require(m.contentEquals(MAGIC))
        val wall = b.long
        val w = b.short.toInt() and 0xffff
        val h = b.short.toInt() and 0xffff
        val sps = ByteArray(b.short.toInt() and 0xffff).also { b.get(it) }
        val pps = ByteArray(b.short.toInt() and 0xffff).also { b.get(it) }
        val rate = b.int
        val ch = b.get().toInt() and 0xff
        val asc = ByteArray(b.short.toInt() and 0xffff).also { b.get(it) }
        val n = b.int
        require(n in 0..10_000)
        val frames = ArrayList<LiveFrame>(n)
        repeat(n) {
            val track = b.get().toInt()
            val key = b.get().toInt() and 1 == 1
            val pts = b.long
            val len = b.int
            require(len in 0..b.remaining())
            frames += LiveFrame(track, key, pts, ByteArray(len).also { b.get(it) })
        }
        LiveConfig(w, h, sps, pps, rate, ch, asc, wall) to frames
    }.getOrNull()
}

private fun ByteBuffer.bytes(): ByteArray {
    val d = duplicate()
    return ByteArray(d.remaining()).also { d.get(it) }
}

/** Split an Annex-B codec-config buffer (SPS then PPS, each after a start code). */
private fun splitAnnexB(config: ByteArray): List<ByteArray> {
    val starts = ArrayList<Int>()
    var i = 0
    while (i + 3 <= config.size) {
        if (config[i] == 0.toByte() && config[i + 1] == 0.toByte() &&
            (config[i + 2] == 1.toByte() || (i + 4 <= config.size && config[i + 2] == 0.toByte() && config[i + 3] == 1.toByte()))
        ) {
            starts += i
            i += 3
        } else {
            i++
        }
    }
    return starts.mapIndexed { k, s -> config.copyOfRange(s, if (k + 1 < starts.size) starts[k + 1] else config.size) }
}

/**
 * The streamer's side: camera frames (from CameraX ImageAnalysis) and the microphone in,
 * half-second segments out ([onSegment], on its own thread).
 */
internal class LiveEncoder(private val onSegment: (ByteArray) -> Unit) {
    private val t0 = System.nanoTime()
    private fun nowUs() = (System.nanoTime() - t0) / 1000
    private val running = AtomicBoolean(true)
    private val lock = Object()
    private val pending = ArrayList<LiveFrame>()

    private var video: MediaCodec? = null
    private var vw = 0
    private var vh = 0
    @Volatile private var sps: ByteArray? = null
    @Volatile private var pps: ByteArray? = null
    @Volatile private var needKey = true
    private var lastFrameUs = -1_000_000L
    private var bitrate = 0

    /** Fed from a Surface (screen capture) instead of camera images: frame times come from the display clock. */
    @Volatile private var fromSurface = false

    /** Gets a small square picture of the camera every few seconds (the chat list's live tile); null: none. */
    @Volatile var onThumb: ((Bitmap) -> Unit)? = null
    private var thumbAtUs = -LIVE_THUMB_EVERY_US

    @Volatile private var asc: ByteArray? = null
    @Volatile private var audioOn = false
    /** Mutes my microphone only: a screen live keeps the game's own sound. */
    @Volatile var muted = false
    /** The signed "out" list (track 4) put into every segment; null while nobody is out. */
    @Volatile var outList: ByteArray? = null
    /** What I'm showing over the picture (track 5) in every segment; null while nothing is. */
    @Volatile var showFrame: ByteArray? = null
    /** Whose playing sound to mix in (a screen live's projection); swapped when sharing starts again. */
    @Volatile private var phoneSound: MediaProjection? = null

    /** Mix in the phone's sound from this screen-sharing session (null: microphone only). */
    fun usePhoneSound(projection: MediaProjection?) {
        phoneSound = projection
    }

    private var videoDrain: Thread? = null
    private var audioThread: Thread? = null
    private val cutter = Thread({
        while (running.get()) {
            try {
                Thread.sleep(LIVE_SEG_MS)
            } catch (_: InterruptedException) {
                break
            }
            cut()
        }
    }, "live-cut").apply { start() }

    // ── video ──

    /**
     * One camera frame (CameraX ImageAnalysis, as the sensor gives it), turned upright here while
     * it is copied into the encoder. Always closes the image. (CameraX can turn frames itself, but
     * that stopped the camera for good when the live's camera was re-bound: "Surface has been
     * abandoned" in its rotation step, 2026-12-04, after the streamer opened the file picker.)
     */
    fun onImage(image: ImageProxy) {
        try {
            if (!running.get()) return
            val t = nowUs()
            if (t - lastFrameUs < 1_000_000L / FPS - 8_000) return // keep to ~24 fps
            val rot = when (image.imageInfo.rotationDegrees) { 90 -> 90; 180 -> 180; 270 -> 270; else -> 0 }
            val sw = image.width and 1.inv()
            val sh = image.height and 1.inv()
            val sideways = rot == 90 || rot == 270
            val w = if (sideways) sh else sw
            val h = if (sideways) sw else sh
            onThumb?.let { give ->
                if (t - thumbAtUs >= LIVE_THUMB_EVERY_US) {
                    thumbAtUs = t
                    runCatching { thumbOf(image, rot) }.getOrNull()?.let(give)
                }
            }
            synchronized(lock) {
                if (video == null || w != vw || h != vh) startVideo(w, h) // first frame, or the camera flipped
            }
            val codec = video ?: return
            val idx = codec.dequeueInputBuffer(0)
            if (idx < 0) return // encoder busy: drop this frame rather than add delay
            val dst = codec.getInputImage(idx)
            if (dst == null) {
                codec.queueInputBuffer(idx, 0, 0, t, 0)
                return
            }
            if (rot == 0) copyYuv(image, dst, w, h) else copyYuvTurned(image, dst, sw, sh, rot)
            codec.queueInputBuffer(idx, 0, w * h * 3 / 2, t, 0)
            lastFrameUs = t
        } catch (e: Exception) {
            Log.w(TAG, "frame dropped: ${e.message}")
        } finally {
            image.close()
        }
    }

    private fun startVideo(w: Int, h: Int) {
        openVideo(w, h, surface = false)
    }

    /**
     * Screen lives: the encoder reads a Surface the screen is mirrored into (a VirtualDisplay).
     * Called again with the new size when the phone turns (a game going landscape): viewers get a
     * new picture size from the next key frame, as when the camera flips. Returns the new Surface.
     */
    fun startSurfaceVideo(w: Int, h: Int): Surface? = synchronized(lock) {
        if (!running.get()) return null
        openVideo(w, h, surface = true)
    }

    private fun openVideo(w: Int, h: Int, surface: Boolean): Surface? {
        stopVideo()
        vw = w
        vh = h
        sps = null
        pps = null
        needKey = true
        fromSurface = surface
        val fps = if (surface) SCREEN_FPS else FPS
        // 720x1280 camera ≈ 1.5 Mbit/s; a 576x1280 screen ≈ 1.8 (games are busier than faces)
        bitrate = (w * h * (if (surface) 2.4 else 1.6)).toInt().coerceIn(500_000, 2_500_000)
        fun format(baseline: Boolean) = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                if (surface) MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                else MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
            )
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_PRIORITY, 0) // real time
            if (surface) {
                // A still screen sends no frames: repeat the last one, so segments (and key
                // frames for new viewers) keep coming.
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 1_000_000L / fps * 3)
                if (Build.VERSION.SDK_INT >= 29) setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps.toFloat())
            }
            if (baseline) {
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
                setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel31)
            }
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            codec.configure(format(true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (_: Exception) {
            codec.reset() // some encoders refuse an explicit profile: let them pick
            codec.configure(format(false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        val input = if (surface) codec.createInputSurface() else null
        codec.start()
        video = codec
        Log.i(TAG, "video encoder ${codec.name} ${w}x$h${if (surface) " (screen)" else ""} at ${bitrate / 1000} kbit/s")
        videoDrain = Thread({ drainVideo(codec) }, "live-venc").apply { start() }
        return input
    }

    /**
     * A frame time from the encoder, on my clock. Camera frames carry the times I gave them; a
     * Surface's frames carry the display's (System.nanoTime), so they are moved onto mine. If a
     * phone's display clock is something else, the time it came out is close enough.
     */
    private fun framePts(raw: Long): Long {
        if (!fromSurface) return raw
        val mine = raw - t0 / 1000
        return if (kotlin.math.abs(mine - nowUs()) < 5_000_000L) mine else nowUs()
    }

    private fun drainVideo(codec: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (running.get() && video === codec) {
            val i = try {
                codec.dequeueOutputBuffer(info, 10_000)
            } catch (_: Exception) {
                break
            }
            when {
                i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val f = codec.outputFormat
                    f.getByteBuffer("csd-0")?.let { sps = it.bytes() }
                    f.getByteBuffer("csd-1")?.let { pps = it.bytes() }
                }
                i >= 0 -> {
                    val buf = codec.getOutputBuffer(i)
                    if (buf != null && info.size > 0) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        val data = ByteArray(info.size).also { buf.get(it) }
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                            if (sps == null || pps == null) {
                                val parts = splitAnnexB(data)
                                if (parts.size >= 2) { sps = parts[0]; pps = parts[1] }
                            }
                        } else {
                            val pts = framePts(info.presentationTimeUs)
                            encLatencyUs = nowUs() - pts
                            add(LiveFrame(1, info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0, pts, data))
                        }
                    }
                    runCatching { codec.releaseOutputBuffer(i, false) }
                }
            }
        }
    }

    private fun stopVideo() {
        val c = video ?: return
        video = null
        runCatching { videoDrain?.join(500) }
        runCatching { c.stop() }
        runCatching { c.release() }
    }

    /** A new viewer, or the key just changed: start a fresh picture now instead of within 1 s. */
    fun requestKeyFrame() {
        runCatching { video?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) }
    }

    /** Uploads falling behind: spend fewer bits (and back up again when they catch up). */
    fun scaleBitrate(factor: Double) {
        val target = (bitrate * factor).toInt().coerceAtLeast(250_000)
        runCatching { video?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, target) }) }
    }

    /**
     * Copy a YUV_420_888 camera frame into the encoder's input image, plane by plane. Whole
     * rows at a time where both sides are tightly packed, pixel by pixel otherwise (NV12/NV21).
     */
    private val row = ByteArray(4096)
    private fun copyYuv(src: ImageProxy, dst: Image, w: Int, h: Int) {
        for (p in 0 until 3) {
            val sp = src.planes[p]
            val dp = dst.planes[p]
            val pw = if (p == 0) w else w / 2
            val ph = if (p == 0) h else h / 2
            val s = sp.buffer
            val d = dp.buffer
            val sRow = sp.rowStride
            val sPix = sp.pixelStride
            val dRow = dp.rowStride
            val dPix = dp.pixelStride
            if (sPix == 1 && dPix == 1 && pw <= row.size) {
                for (r in 0 until ph) {
                    s.position(r * sRow)
                    s.get(row, 0, pw)
                    d.position(r * dRow)
                    d.put(row, 0, pw)
                }
            } else {
                for (r in 0 until ph) {
                    val so = r * sRow
                    val dO = r * dRow
                    for (c in 0 until pw) d.put(dO + c * dPix, s.get(so + c * sPix))
                }
            }
        }
    }

    private var plane = ByteArray(0)
    private var turnedRow = ByteArray(0)

    /**
     * [copyYuv] for a frame that needs turning [rot] degrees clockwise to stand upright: each
     * source plane is read in one go, and each row of the upright picture is gathered from it
     * (a column of the source) and written in one go. [sw] x [sh] is the frame as the sensor gave it.
     */
    private fun copyYuvTurned(src: ImageProxy, dst: Image, sw: Int, sh: Int, rot: Int) {
        for (p in 0 until 3) {
            val sp = src.planes[p]
            val dp = dst.planes[p]
            val pw = if (p == 0) sw else sw / 2 // this plane in the source
            val ph = if (p == 0) sh else sh / 2
            val s = sp.buffer
            val d = dp.buffer
            val sRow = sp.rowStride
            val sPix = sp.pixelStride
            val dRow = dp.rowStride
            val dPix = dp.pixelStride
            val len = s.limit()
            if (plane.size < len) plane = ByteArray(len)
            s.position(0)
            s.get(plane, 0, len)
            val dw = if (rot == 180) pw else ph // this plane upright
            val dh = if (rot == 180) ph else pw
            if (turnedRow.size < dw) turnedRow = ByteArray(dw)
            val out = turnedRow
            val buf = plane
            for (y in 0 until dh) {
                // Where row y of the upright picture starts in the source, and the step along it.
                val start: Int
                val step: Int
                when (rot) {
                    90 -> { start = (ph - 1) * sRow + y * sPix; step = -sRow }
                    180 -> { start = (ph - 1 - y) * sRow + (pw - 1) * sPix; step = -sPix }
                    else -> { start = (pw - 1 - y) * sPix; step = sRow } // 270
                }
                var i = start
                for (x in 0 until dw) {
                    out[x] = buf[i]
                    i += step
                }
                val o = y * dRow
                if (dPix == 1) {
                    d.position(o)
                    d.put(out, 0, dw)
                } else {
                    for (x in 0 until dw) d.put(o + x * dPix, out[x])
                }
            }
        }
    }

    // ── audio ──

    /**
     * The microphone, and with [projection] (a screen live, Android 10+) the sound the phone is
     * playing too: the game, mixed under my voice. Apps that refuse to be recorded stay silent.
     */
    @SuppressLint("MissingPermission") // the screen asks for RECORD_AUDIO before starting
    fun startAudio(projection: MediaProjection? = null) {
        phoneSound = projection
        if (audioThread != null) return
        audioThread = Thread({
            var rec: AudioRecord? = null
            var played: AudioRecord? = null
            var enc: MediaCodec? = null
            try {
                val minBuf = AudioRecord.getMinBufferSize(AUDIO_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                rec = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION, AUDIO_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, 8192) * 2,
                )
                if (rec.state != AudioRecord.STATE_INITIALIZED) error("microphone unavailable")
                fun capture(from: MediaProjection?): AudioRecord? = if (from == null || Build.VERSION.SDK_INT < 29) null else runCatching {
                    val cfg = android.media.AudioPlaybackCaptureConfiguration.Builder(from)
                        .addMatchingUsage(AudioAttributes.USAGE_GAME)
                        .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                        .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                        .build()
                    AudioRecord.Builder()
                        .setAudioPlaybackCaptureConfig(cfg)
                        .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(AUDIO_RATE).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
                        .setBufferSizeInBytes(maxOf(minBuf, 8192) * 2)
                        .build()
                        .takeIf { it.state == AudioRecord.STATE_INITIALIZED }
                        ?.also { it.startRecording() }
                }.onFailure { Log.w(TAG, "phone sound not captured: ${it.message}") }.getOrNull()
                var playedFrom = phoneSound
                played = capture(playedFrom)
                val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, AUDIO_RATE, 1).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, 64_000)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
                }
                enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                enc.start()
                rec.startRecording()
                if (played != null) Log.i(TAG, "phone sound mixed in with the microphone")
                audioOn = true
                val startUs = nowUs()
                var samples = 0L
                val info = MediaCodec.BufferInfo()
                val mic = ShortArray(2048)
                val game = ShortArray(2048)
                while (running.get()) {
                    val want = phoneSound
                    if (want !== playedFrom) {
                        // Screen sharing started again (a new projection): its sound replaces the old one's.
                        runCatching { played?.stop() }
                        runCatching { played?.release() }
                        playedFrom = want
                        played = capture(want)
                        if (played != null) Log.i(TAG, "phone sound mixed in with the microphone")
                    }
                    val ii = enc.dequeueInputBuffer(10_000)
                    if (ii >= 0) {
                        val buf = enc.getInputBuffer(ii)!!
                        buf.clear()
                        // The microphone sets the pace; the phone's sound is mixed in as it comes.
                        val n = rec.read(mic, 0, minOf(buf.capacity() / 2, mic.size))
                        if (n > 0) {
                            if (muted) mic.fill(0, 0, n)
                            val g = played?.read(game, 0, n, AudioRecord.READ_NON_BLOCKING) ?: 0
                            for (k in 0 until g.coerceAtMost(n)) mic[k] = (mic[k] + game[k]).coerceIn(-32768, 32767).toShort()
                            buf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(mic, 0, n)
                            enc.queueInputBuffer(ii, 0, n * 2, startUs + samples * 1_000_000L / AUDIO_RATE, 0)
                            samples += n
                        } else {
                            enc.queueInputBuffer(ii, 0, 0, nowUs(), 0)
                        }
                    }
                    while (true) {
                        val o = enc.dequeueOutputBuffer(info, 0)
                        if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            enc.outputFormat.getByteBuffer("csd-0")?.let { asc = it.bytes() }
                            continue
                        }
                        if (o < 0) break
                        val out = enc.getOutputBuffer(o)
                        if (out != null && info.size > 0) {
                            out.position(info.offset)
                            out.limit(info.offset + info.size)
                            val data = ByteArray(info.size).also { out.get(it) }
                            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                                if (asc == null) asc = data
                            } else {
                                add(LiveFrame(2, true, info.presentationTimeUs, data))
                            }
                        }
                        enc.releaseOutputBuffer(o, false)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "audio off: ${e.message}")
                audioOn = false
            } finally {
                runCatching { rec?.stop() }
                runCatching { rec?.release() }
                runCatching { played?.stop() }
                runCatching { played?.release() }
                runCatching { enc?.stop() }
                runCatching { enc?.release() }
            }
        }, "live-audio").apply { start() }
    }

    // ── segments ──

    /** A signed chat message (live.rs comment JSON): into the segment being filled now. */
    fun addChat(comment: String) {
        synchronized(lock) { pending += LiveFrame(3, false, nowUs(), comment.toByteArray(Charsets.UTF_8)) }
    }

    private fun add(f: LiveFrame) {
        synchronized(lock) {
            if (f.track == 1) {
                if (needKey && !f.key) return // a viewer can only start from a key frame
                if (f.key) needKey = false
            } else if (sps == null || needKey) {
                return // no picture yet: start the stream with one
            }
            pending += f
        }
    }

    private fun cut() {
        // no picture yet: keep what is waiting (a chat message, say) for the first segment
        val s = sps ?: return
        val p = pps ?: return
        val frames: List<LiveFrame>
        synchronized(lock) {
            if (pending.isEmpty()) return
            frames = pending.sortedBy { it.ptsUs }
            pending.clear()
        }
        val a = asc
        val withAudio = audioOn && a != null
        val cfg = LiveConfig(
            vw, vh, s, p,
            if (withAudio) AUDIO_RATE else 0, if (withAudio) 1 else 0, if (withAudio) a!! else ByteArray(0),
            System.currentTimeMillis() * 1000L - nowUs(),
        )
        val kept = if (withAudio) frames else frames.filter { it.track != 2 }
        if (kept.isNotEmpty()) {
            val at = kept.last().ptsUs
            val extra = listOfNotNull(outList?.let { LiveFrame(4, false, at, it) }, showFrame?.let { LiveFrame(5, false, at, it) })
            onSegment(LiveFormat.write(cfg, kept + extra))
        }
        val newest = frames.lastOrNull { it.track == 1 }?.ptsUs
        if (cuts++ % 20 == 0 && newest != null) {
            Log.i(TAG, "cut: ${kept.size} frames, newest picture ${(nowUs() - newest) / 1000} ms old, encoder ${encLatencyUs / 1000} ms")
        }
    }
    private var cuts = 0
    @Volatile private var encLatencyUs = 0L

    fun stop() {
        if (!running.getAndSet(false)) return
        cutter.interrupt()
        runCatching { audioThread?.join(1000) }
        synchronized(lock) { stopVideo() }
    }
}

/**
 * The viewer's side: segments in, picture and sound out. Frames go straight to the hardware
 * decoders; the picture is held to a clock that starts [JITTER_US] behind the first frame, sound
 * follows the same clock. Falling more than [MAX_BEHIND_US] behind live jumps to the newest key
 * frame instead of playing the backlog.
 */
internal class LivePlayer(private val surface: Surface) {
    private val lock = Object()
    private val vq = ArrayDeque<LiveFrame>()
    private val aq = ArrayDeque<LiveFrame>()
    /** Chat messages, handed to [onChat] when the picture reaches their moment. */
    private val cq = ArrayDeque<LiveFrame>()
    private val running = AtomicBoolean(true)
    @Volatile private var cfg: LiveConfig? = null

    /** A chat message (signed JSON) whose moment of the stream is on screen now. Video thread. */
    @Volatile var onChat: ((String) -> Unit)? = null
    @Volatile private var videoCfg: LiveConfig? = null
    @Volatile private var audioCfg: LiveConfig? = null
    private var vcodec: MediaCodec? = null
    private var acodec: MediaCodec? = null
    private var track: AudioTrack? = null

    // clock: media time = clockPts + (now - clockWall)
    @Volatile private var clockPts = Long.MIN_VALUE
    @Volatile private var clockWall = 0L
    @Volatile private var newestPts = Long.MIN_VALUE
    /** When (wallUs) the newest frame arrived: loading and decoding after that don't add delay. */
    @Volatile private var newestAt = 0L
    @Volatile private var shownPts = Long.MIN_VALUE
    /** Frames before this are decoded (later frames need them) but not shown: joining near live. */
    @Volatile private var dropBefore = Long.MIN_VALUE

    /** While true nothing starts playing: the viewer is still loading the segments it joins with. */
    @Volatile var holding = false

    /** Picture size once known (for the screen's aspect ratio). */
    @Volatile var size: Pair<Int, Int>? = null
        private set

    private fun wallUs() = System.nanoTime() / 1000

    private fun clock(): Long = if (clockPts == Long.MIN_VALUE) Long.MIN_VALUE else clockPts + (wallUs() - clockWall)

    /** Camera to screen, in ms, from the streamer's wall clock (phones keep network time). */
    fun delayMs(): Long {
        val c = cfg ?: return -1
        if (shownPts == Long.MIN_VALUE) return -1
        return (System.currentTimeMillis() * 1000L - (c.wallAtPts0Us + shownPts)) / 1000
    }

    fun push(c: LiveConfig, frames: List<LiveFrame>) {
        synchronized(lock) {
            cfg = c
            size = c.width to c.height
            for (f in frames) {
                when {
                    f.track == 1 -> vq.addLast(f)
                    f.track == 2 && c.audioRate > 0 -> aq.addLast(f)
                    f.track == 3 -> cq.addLast(f)
                }
                if (f.track == 1 && f.ptsUs > newestPts) {
                    newestPts = f.ptsUs
                    newestAt = wallUs()
                }
            }
            // Fell far behind (a stall, a slow phone): skip to the newest key frame.
            val now = clock()
            if (now != Long.MIN_VALUE && newestPts - now > MAX_BEHIND_US) {
                val lastKey = vq.indexOfLast { it.key }
                if (lastKey > 0) {
                    val keyPts = vq[lastKey].ptsUs
                    repeat(lastKey) { vq.removeFirst() }
                    while (aq.isNotEmpty() && aq.first().ptsUs < keyPts) aq.removeFirst()
                    clockPts = Long.MIN_VALUE // restart the clock at that frame
                    Log.i(TAG, "behind live: skipped ahead to the newest key frame")
                }
            }
        }
    }

    private val videoThread = Thread({ runVideo() }, "live-vdec").apply { start() }
    private val audioThread = Thread({ runAudio() }, "live-adec").apply { start() }

    private fun runVideo() {
        val info = MediaCodec.BufferInfo()
        var fed = false
        while (running.get()) {
            try {
                val c = cfg
                if (c == null || holding) {
                    Thread.sleep(10); continue
                }
                if (vcodec == null || !c.sameVideo(videoCfg)) {
                    // first segment, or the streamer's camera changed size: a new decoder, from a key frame
                    releaseVideo()
                    synchronized(lock) { while (vq.isNotEmpty() && !vq.first().key) vq.removeFirst() }
                    if (synchronized(lock) { vq.isEmpty() }) {
                        Thread.sleep(10); continue
                    }
                    val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, c.width, c.height).apply {
                        setByteBuffer("csd-0", ByteBuffer.wrap(c.sps))
                        setByteBuffer("csd-1", ByteBuffer.wrap(c.pps))
                        if (Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                    }
                    vcodec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
                        configure(fmt, surface, null, 0)
                        start()
                    }
                    videoCfg = c
                    fed = false
                }
                val codec = vcodec!!
                // feed everything that has arrived; decoding ahead costs nothing
                while (true) {
                    val f = synchronized(lock) { vq.firstOrNull() } ?: break
                    if (!fed && !f.key) { synchronized(lock) { vq.removeFirst() }; continue }
                    val ii = codec.dequeueInputBuffer(0)
                    if (ii < 0) break
                    codec.getInputBuffer(ii)!!.apply { clear(); put(f.data) }
                    codec.queueInputBuffer(ii, 0, f.data.size, f.ptsUs, if (f.key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                    synchronized(lock) { vq.removeFirst() }
                    fed = true
                }
                val o = codec.dequeueOutputBuffer(info, 5_000)
                if (o >= 0) {
                    val pts = info.presentationTimeUs
                    if (clockPts == Long.MIN_VALUE) {
                        // Start near live: BUFFER_US behind the newest frame as of when it arrived,
                        // however far back the key frame we had to start decoding from, and
                        // however long loading and decoding took since (never past the edge).
                        val rawSince = wallUs() - newestAt
                        val since = rawSince.coerceIn(0L, BUFFER_US - JITTER_US)
                        val start = maxOf(pts - JITTER_US, newestPts - BUFFER_US + since)
                        clockPts = start
                        clockWall = wallUs()
                        dropBefore = start
                        Log.i(TAG, "play from ${(newestPts - start) / 1000} ms behind the newest frame (it came ${rawSince / 1000} ms ago, first frame ${(start - pts) / 1000} ms in)")
                    }
                    if (pts < dropBefore) {
                        codec.releaseOutputBuffer(o, false)
                        chatUpTo(pts) // said just before I joined: shown at once
                        continue
                    }
                    // A frame that is already late after a stall: restart the clock there.
                    val late = clock() - pts
                    if (late > LATE_US) {
                        clockPts = pts - JITTER_US / 2
                        clockWall = wallUs()
                        Log.i(TAG, "frame ${late / 1000} ms late: clock moved back")
                    }
                    while (running.get() && clock() < pts && clockPts != Long.MIN_VALUE) Thread.sleep(2)
                    codec.releaseOutputBuffer(o, true)
                    shownPts = pts
                    chatUpTo(pts)
                }
            } catch (_: InterruptedException) {
                break
            } catch (e: Exception) {
                Log.w(TAG, "video decode: ${e.message}")
                releaseVideo()
                runCatching { Thread.sleep(50) }
            }
        }
        releaseVideo()
    }

    private fun chatUpTo(pts: Long) {
        val due = synchronized(lock) {
            if (cq.isEmpty() || cq.first().ptsUs > pts) return
            buildList { while (cq.isNotEmpty() && cq.first().ptsUs <= pts) add(cq.removeFirst()) }
        }
        val cb = onChat ?: return
        for (f in due) runCatching { cb(String(f.data, Charsets.UTF_8)) }
    }

    private fun releaseVideo() {
        val c = vcodec ?: return
        vcodec = null
        videoCfg = null
        runCatching { c.stop() }
        runCatching { c.release() }
    }

    private fun runAudio() {
        val info = MediaCodec.BufferInfo()
        while (running.get()) {
            try {
                val c = cfg
                if (c == null || c.audioRate <= 0 || clockPts == Long.MIN_VALUE) {
                    Thread.sleep(10); continue
                }
                if (acodec == null || !c.sameAudio(audioCfg)) {
                    releaseAudio()
                    val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, c.audioRate, c.channels.coerceAtLeast(1)).apply {
                        setByteBuffer("csd-0", ByteBuffer.wrap(c.asc))
                        setInteger(MediaFormat.KEY_IS_ADTS, 0)
                    }
                    acodec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                        configure(fmt, null, null, 0)
                        start()
                    }
                    val mask = if (c.channels >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
                    val minBuf = AudioTrack.getMinBufferSize(c.audioRate, mask, AudioFormat.ENCODING_PCM_16BIT)
                    track = AudioTrack.Builder()
                        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
                        .setAudioFormat(AudioFormat.Builder().setSampleRate(c.audioRate).setChannelMask(mask).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                        .setBufferSizeInBytes(maxOf(minBuf, c.audioRate / 5 * 2))
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build()
                        .apply { play() }
                    audioCfg = c
                }
                val codec = acodec!!
                val now = clock()
                if (now == Long.MIN_VALUE) { // a skip-ahead just reset the clock
                    Thread.sleep(5); continue
                }
                val f = synchronized(lock) { aq.firstOrNull() }
                when {
                    f == null -> Thread.sleep(5)
                    f.ptsUs < maxOf(now - 400_000, dropBefore) -> synchronized(lock) { aq.removeFirst() } // stale: drop
                    f.ptsUs > now + AUDIO_LEAD_US -> Thread.sleep(5) // not yet
                    else -> {
                        val ii = codec.dequeueInputBuffer(5_000)
                        if (ii >= 0) {
                            codec.getInputBuffer(ii)!!.apply { clear(); put(f.data) }
                            codec.queueInputBuffer(ii, 0, f.data.size, f.ptsUs, 0)
                            synchronized(lock) { aq.removeFirst() }
                        }
                    }
                }
                while (true) {
                    val o = codec.dequeueOutputBuffer(info, 0)
                    if (o < 0) break
                    val out = codec.getOutputBuffer(o)
                    if (out != null && info.size > 0) {
                        out.position(info.offset)
                        out.limit(info.offset + info.size)
                        track?.write(out, info.size, AudioTrack.WRITE_BLOCKING)
                    }
                    codec.releaseOutputBuffer(o, false)
                }
            } catch (_: InterruptedException) {
                break
            } catch (e: Exception) {
                Log.w(TAG, "audio decode: ${e.message}")
                releaseAudio()
                runCatching { Thread.sleep(50) }
            }
        }
        releaseAudio()
    }

    private fun releaseAudio() {
        acodec?.let { runCatching { it.stop() }; runCatching { it.release() } }
        acodec = null
        audioCfg = null
        track?.let { runCatching { it.pause(); it.flush() }; runCatching { it.release() } }
        track = null
    }

    fun release() {
        if (!running.getAndSet(false)) return
        videoThread.interrupt()
        audioThread.interrupt()
        runCatching { videoThread.join(500) }
        runCatching { audioThread.join(500) }
    }

    private companion object {
        /** Picture is held this far behind the first frame, to ride out network jitter. */
        const val JITTER_US = 300_000L
        /** A frame this late means the stream stalled: restart the clock at it. */
        const val LATE_US = 250_000L
        /**
         * How far behind the newest frame to play: one segment (they arrive whole, every
         * LIVE_SEG_MS) plus the jitter allowance. Camera to screen is this plus the trip.
         */
        const val BUFFER_US = LIVE_SEG_MS * 1000L + JITTER_US
        /**
         * More than this behind the newest frame: skip ahead (a stall, or late frames that pushed
         * the clock back). The skip lands BUFFER_US behind again, so the delay can't creep up.
         */
        const val MAX_BEHIND_US = BUFFER_US + 900_000L
        /** Sound is handed to the speaker this far ahead of its time (the track's own buffer). */
        const val AUDIO_LEAD_US = 60_000L
    }
}

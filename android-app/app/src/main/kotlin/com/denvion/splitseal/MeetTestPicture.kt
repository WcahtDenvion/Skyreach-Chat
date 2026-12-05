package com.denvion.splitseal

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import org.webrtc.CapturerObserver
import org.webrtc.JavaI420Buffer
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoFrame
import org.webrtc.YuvHelper
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

// ───────────────────── a test picture in place of an emulator's camera ─────────────────────
//
// Android Studio's emulators all film the same virtual room, so in a meeting between two of them
// you can't tell whose video is whose. On an emulator (MeetRtc.onEmulator) the meeting sends this
// instead: the emulator's own colour, its name, the Denvion name and a running clock, so it's plain
// at a glance who is on screen and that the video is live. Real phones always use their camera.
// Same on iOS (MeetTestPicture.swift, on the Simulator, which has no camera).

/** Distinct, bright enough for white text. Each emulator picks one from its name. */
private val TEST_COLOURS = intArrayOf(
    0xFF1E6FD9.toInt(), // blue
    0xFFE0701A.toInt(), // orange
    0xFF2E9E4F.toInt(), // green
    0xFF9B3FD1.toInt(), // purple
    0xFFD13F5B.toInt(), // red
    0xFF138A8A.toInt(), // teal
)

/** Portrait, as a phone held upright sends: it fills the tall tiles without cutting the words off. */
private const val TEST_W = 360
private const val TEST_H = 640
private const val TEST_FPS = 15

internal class MeetTestPicture(private val denvionName: String) : VideoCapturer {
    private var observer: CapturerObserver? = null
    private var timer: ScheduledExecutorService? = null

    /** The emulator's name as Android Studio shows it (Skyreach_C), else the model. */
    private val device: String = emulatorName()
    private val colour = TEST_COLOURS[Math.floorMod(device.hashCode(), TEST_COLOURS.size)]

    // Only the timer's thread touches these.
    private val bitmap: Bitmap by lazy { Bitmap.createBitmap(TEST_W, TEST_H, Bitmap.Config.ARGB_8888) }
    private val canvas: Canvas by lazy { Canvas(bitmap) }
    private val rgba: ByteBuffer by lazy { ByteBuffer.allocateDirect(TEST_W * TEST_H * 4) }
    private val clock = SimpleDateFormat("HH:mm:ss.S", Locale.US)
    private var n = 0L

    private val label = paint(20f, bold = true).apply { alpha = 200 }
    private val big = paint(46f, bold = true)
    private val small = paint(26f, bold = false)
    private val time = paint(34f, bold = true).apply { typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD) }
    private val bar = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }

    override fun initialize(helper: SurfaceTextureHelper?, ctx: Context?, obs: CapturerObserver?) {
        observer = obs
    }

    @Synchronized
    override fun startCapture(width: Int, height: Int, framerate: Int) {
        if (timer != null) return
        observer?.onCapturerStarted(true)
        timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "meet-test-picture") }.also {
            it.scheduleAtFixedRate({ runCatching { frame() } }, 0, 1000L / TEST_FPS, TimeUnit.MILLISECONDS)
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
    override fun dispose() { runCatching { stopCapture() } }
    override fun isScreencast() = false

    private fun frame() {
        val obs = observer ?: return
        val cx = TEST_W / 2f
        canvas.drawColor(colour)
        canvas.drawText("TEST PICTURE · EMULATOR", cx, 70f, label)
        canvas.drawText(device, cx, 270f, big)
        canvas.drawText(denvionName.ifBlank { "(no name)" }, cx, 320f, small)
        canvas.drawText(clock.format(Date()), cx, 400f, time)
        // A bar sliding to and fro: movement you can see at a glance, even if the clock is too small.
        val period = TEST_FPS * 3
        val step = (n++ % (2 * period)).toInt()
        val x = 30f + (TEST_W - 120f) * (if (step < period) step else 2 * period - step) / period
        canvas.drawRoundRect(x, 520f, x + 60f, 540f, 10f, 10f, bar)

        rgba.rewind()
        bitmap.copyPixelsToBuffer(rgba) // bytes R, G, B, A: what libyuv calls ABGR
        rgba.rewind()
        val buf = JavaI420Buffer.allocate(TEST_W, TEST_H)
        YuvHelper.ABGRToI420(rgba, TEST_W * 4, buf.dataY, buf.strideY, buf.dataU, buf.strideU, buf.dataV, buf.strideV, TEST_W, TEST_H)
        val f = VideoFrame(buf, 0, System.nanoTime())
        obs.onFrameCaptured(f)
        f.release()
    }

    private companion object {
        fun paint(size: Float, bold: Boolean) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = size
            textAlign = Paint.Align.CENTER
            typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }

        fun emulatorName(): String {
            val avd = runCatching {
                val p = Runtime.getRuntime().exec(arrayOf("getprop", "ro.boot.qemu.avd_name"))
                p.inputStream.bufferedReader().use { it.readText() }.trim().also { p.waitFor() }
            }.getOrNull().orEmpty()
            return avd.ifBlank { Build.MODEL }
        }
    }
}

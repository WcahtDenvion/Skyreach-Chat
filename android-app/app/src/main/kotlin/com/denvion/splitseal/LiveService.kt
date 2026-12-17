package com.denvion.splitseal

import android.Manifest
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

// ──────────────────────── a live keeps going outside the app ────────────────────────
//
// While I'm live, this foreground service keeps the app running when I switch to a game, go to
// the home screen or lock the phone, with a "You're live" notification that says so (and shows
// how many watch and the latest message, as the live's own screen would). Android lets the
// camera, microphone and screen capture carry on only from such a service. A screen live's
// MediaProjection also starts here: Android 14 hands one out only to a running service of that type.

private const val TAG = "Live"
private const val CHANNEL = "denvion_live"
private const val NOTE_ID = 4242

class LiveService : Service() {
    private var updater: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val session = LiveHost.current.value
        if (session == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        ensureChannel(this)
        if (!goForeground(session, withScreen = session.hasScreenGrant())) {
            stopSelf()
            return START_NOT_STICKY
        }
        running = this
        if (updater == null) updater = Thread({ keepNoteFresh() }, "live-note").apply { start() }
        useGrant(session)
        return START_NOT_STICKY
    }

    /**
     * Foreground with everything this live uses: camera or screen, and the microphone. Android
     * allows the camera and microphone types only to a service started while the app was on
     * screen; if that was missed, the screen alone (its permission was just given) rather than nothing.
     */
    private fun goForeground(session: LiveSession, withScreen: Boolean): Boolean {
        val mic = granted(this, Manifest.permission.RECORD_AUDIO)
        val cam = !session.sharing && granted(this, Manifest.permission.CAMERA)
        fun types(whileInUse: Boolean) = when {
            Build.VERSION.SDK_INT >= 30 ->
                (if (withScreen) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0) or
                    (if (whileInUse && cam) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0) or
                    (if (whileInUse && mic) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
            Build.VERSION.SDK_INT == 29 && withScreen -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            else -> 0
        }
        val what = (if (withScreen) "screen" else if (cam) "camera" else "live") + (if (mic) " + microphone" else "")
        try {
            ServiceCompat.startForeground(this, NOTE_ID, note(session), types(whileInUse = true))
            Log.i(TAG, "live kept going in the background ($what)")
            return true
        } catch (e: Exception) {
            Log.w(TAG, "can't keep the live going in the background with $what: ${e.message}")
        }
        if (!withScreen) return false
        return try {
            ServiceCompat.startForeground(this, NOTE_ID, note(session), types(whileInUse = false))
            Log.w(TAG, "live kept going in the background (screen only: the microphone stays off outside the app)")
            true
        } catch (e: Exception) {
            Log.w(TAG, "screen sharing can't run in the background: ${e.message}")
            false
        }
    }

    /** A screen live: the permission just given, used now (first time, or to share again). */
    private fun useGrant(session: LiveSession) {
        if (!session.hasScreenGrant()) return
        if (!goForeground(session, withScreen = true)) {
            session.takeScreenGrant()
            session.onScreenStopped()
            return
        }
        val grant = session.takeScreenGrant() ?: return
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = runCatching { mpm.getMediaProjection(Activity.RESULT_OK, grant) }
            .onFailure { Log.w(TAG, "screen sharing refused: ${it.message}") }.getOrNull()
        if (projection == null) session.onScreenStopped()
        else session.startScreen(applicationContext, projection, granted(this, Manifest.permission.RECORD_AUDIO))
    }

    /** Watchers and the latest message, on the notification: at most every 2 s, only when it changed. */
    private fun keepNoteFresh() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        var shown = ""
        while (true) {
            val s = LiveHost.current.value ?: break
            val text = noteText(s)
            if (text != shown) {
                shown = text
                runCatching { nm.notify(NOTE_ID, note(s)) }
            }
            try {
                Thread.sleep(2000)
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    private fun noteText(s: LiveSession): String {
        if (s.screenPaused.value) return if (s.screenShared.value) "Screen sharing stopped · open Soonloop to share again"
        else "Not sharing your screen yet · open Soonloop to share it"
        val n = s.watching.value.size
        val watching = if (n == 0) "Nobody watching yet" else "$n watching"
        val last = s.chat.value.lastOrNull { !it.mine && SystemClock.elapsedRealtime() - it.at < 60_000 }
        return if (last != null) "$watching · ${last.name}: ${last.text}" else watching
    }

    private fun note(s: LiveSession): Notification {
        val open = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        }
        val tap = open?.let { PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT) }
        val what = if (s.sharing) "sharing your screen" else "on camera"
        // The lock screen shows only that I'm live, never who said what.
        val public = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("You're live")
            .setContentText("Tap to open Soonloop")
            .build()
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("You're live · $what")
            .setContentText(noteText(s))
            .setStyle(NotificationCompat.BigTextStyle().bigText(noteText(s)))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(public)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .apply { if (tap != null) setContentIntent(tap) }
            .build()
    }

    override fun onDestroy() {
        if (running === this) running = null
        updater?.interrupt()
        updater = null
        super.onDestroy()
    }

    companion object {
        /** The running service (same process): handed a screen permission directly, from the background too. */
        @Volatile private var running: LiveService? = null

        /**
         * Screen-sharing permission just given (the app may already be behind the shared app):
         * the running service takes it. Starting the service again from the background isn't
         * allowed, and isn't needed: it is already running for this live.
         */
        fun useScreenGrant(ctx: Context) {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                val s = running
                val session = LiveHost.current.value ?: return@post
                if (s != null) s.useGrant(session) else start(ctx)
            }
        }

        private fun granted(ctx: Context, p: String) =
            ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED

        private fun ensureChannel(ctx: Context) {
            if (Build.VERSION.SDK_INT < 26) return
            val ch = NotificationChannel(CHANNEL, "Live", NotificationManager.IMPORTANCE_LOW)
            ch.description = "Shows while you're live, so the live keeps going outside the app"
            (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
        }

        /** Start keeping the current live going (call with the app on screen: Android requires it). */
        fun start(ctx: Context): Boolean = runCatching {
            ContextCompat.startForegroundService(ctx, Intent(ctx, LiveService::class.java))
            true
        }.onFailure { Log.w(TAG, "live service didn't start: ${it.message}") }.getOrDefault(false)

        fun stop(ctx: Context) {
            runCatching { ctx.stopService(Intent(ctx, LiveService::class.java)) }
        }
    }
}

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
        val screen = session.sharing
        val mic = granted(this, Manifest.permission.RECORD_AUDIO)
        val cam = !screen && granted(this, Manifest.permission.CAMERA)
        val type = when {
            Build.VERSION.SDK_INT >= 30 ->
                (if (screen) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0) or
                    (if (cam) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0) or
                    (if (mic) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
            Build.VERSION.SDK_INT == 29 && screen -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            else -> 0
        }
        try {
            ServiceCompat.startForeground(this, NOTE_ID, note(session), type)
        } catch (e: Exception) {
            Log.w(TAG, "can't keep the live going in the background: ${e.message}")
            if (screen) session.onScreenStopped()
            stopSelf()
            return START_NOT_STICKY
        }
        // A screen live: the projection the person allowed (first, or to share again), now that the service is running.
        session.takeScreenGrant()?.let { grant ->
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = runCatching { mpm.getMediaProjection(Activity.RESULT_OK, grant) }
                .onFailure { Log.w(TAG, "screen sharing refused: ${it.message}") }.getOrNull()
            if (projection == null) session.onScreenStopped()
            else session.startScreen(applicationContext, projection, mic)
        }
        if (updater == null) updater = Thread({ keepNoteFresh() }, "live-note").apply { start() }
        Log.i(TAG, "live kept going in the background (${if (screen) "screen" else "camera"}${if (mic) " + microphone" else ""})")
        return START_NOT_STICKY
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
        if (s.screenPaused.value) return "Screen sharing stopped · open Denvion to share again"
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
            .setContentText("Tap to open Denvion")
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
        updater?.interrupt()
        updater = null
        super.onDestroy()
    }

    companion object {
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

package com.denvion.splitseal

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

// ──────────────────────── a meeting keeps going outside the app ────────────────────────
//
// While I'm in a meeting, this foreground service keeps the microphone (and the camera, if on)
// running when I switch apps or lock the phone, with an "In a meeting" notification. Android
// lets them carry on only from such a service, started while the app is on screen (MeetSession.begin).

private const val TAG = "Meet"
private const val CHANNEL = "denvion_meet"
private const val NOTE_ID = 4343

class MeetService : Service() {
    private var updater: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val session = MeetHost.current.value
        if (session == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        ensureChannel(this)
        val mic = granted(this, Manifest.permission.RECORD_AUDIO)
        val cam = granted(this, Manifest.permission.CAMERA)
        // The host sharing the screen: Android 14 hands the screen out only to a service of that type.
        val screen = session.hasScreenGrant() || session.presenting.value?.kind == MeetShareKind.SCREEN
        fun types(withScreen: Boolean) = when {
            Build.VERSION.SDK_INT >= 30 ->
                (if (mic) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0) or
                    (if (cam) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0) or
                    (if (withScreen) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0)
            Build.VERSION.SDK_INT == 29 && withScreen -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            else -> 0
        }
        var withScreen = screen
        try {
            ServiceCompat.startForeground(this, NOTE_ID, note(session), types(withScreen))
        } catch (e: Exception) {
            Log.w(TAG, "the meeting can't keep going outside the app${if (screen) " sharing the screen" else ""}: ${e.message}")
            withScreen = false
            val ok = screen && runCatching { ServiceCompat.startForeground(this, NOTE_ID, note(session), types(false)) }.isSuccess
            if (!ok) {
                session.takeScreenGrant()
                stopSelf()
                return START_NOT_STICKY
            }
        }
        if (updater == null) updater = Thread({ keepNoteFresh() }, "meet-note").apply { start() }
        session.takeScreenGrant()?.let { grant ->
            if (withScreen) session.presentScreen(grant)
            else session.notice.value = "This phone wouldn't let the meeting share the screen"
        }
        return START_NOT_STICKY
    }

    /** How many are in, on the notification: every 3 s, only when it changed. */
    private fun keepNoteFresh() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        var shown = ""
        while (true) {
            val s = MeetHost.current.value ?: break
            if (s.status.value is MeetStatus.Ended) break
            val text = noteText(s)
            if (text != shown) {
                shown = text
                runCatching { nm.notify(NOTE_ID, note(s)) }
            }
            try {
                Thread.sleep(3000)
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    private fun noteText(s: MeetSession): String {
        if (s.isCall) {
            val since = s.connectedAt.value
            val line = when {
                s.status.value == MeetStatus.Reconnecting -> "Reconnecting…"
                since != null -> "Connected"
                s.isHost -> if (s.ringingThere.value) "Ringing…" else "Calling…"
                else -> "Connecting…"
            }
            return line + (if (!s.mic.value) " · muted" else "")
        }
        val others = s.people.value.count { !it.me }
        val who = when (s.status.value) {
            MeetStatus.Connecting -> "Joining…"
            MeetStatus.Reconnecting -> "Reconnecting…"
            else -> if (others == 0) "Waiting for others" else "With $others other${if (others == 1) "" else "s"}"
        }
        return who + (if (!s.mic.value) " · muted" else "")
    }

    private fun note(s: MeetSession): Notification {
        val open = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        }
        val tap = open?.let { PendingIntent.getActivity(this, 1, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT) }
        // The lock screen shows only that a meeting is on, never its name or who is in it.
        val public = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle(if (s.isCall) "On a call" else "In a meeting")
            .setContentText("Tap to open Soonloop")
            .build()
        // a call: "Voice call · Maya" (the lock screen still shows only "On a call")
        val title = when {
            s.isCall -> "${if (s.call == CALL_VIDEO) "Video call" else "Voice call"} · ${callPeerName(s)}"
            s.title.isNotBlank() -> "In a meeting · ${s.title}"
            else -> "In a meeting"
        }
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle(title)
            .setContentText(noteText(s))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_CALL)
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
            val ch = NotificationChannel(CHANNEL, "Meetings", NotificationManager.IMPORTANCE_LOW)
            ch.description = "Shows while you're in a meeting, so it keeps going outside the app"
            (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
        }

        /** Start keeping the meeting going (call with the app on screen: Android requires it). */
        fun start(ctx: Context): Boolean = runCatching {
            ContextCompat.startForegroundService(ctx, Intent(ctx, MeetService::class.java))
            true
        }.onFailure { Log.w(TAG, "meeting service didn't start: ${it.message}") }.getOrDefault(false)

        fun stop(ctx: Context) {
            runCatching { ctx.stopService(Intent(ctx, MeetService::class.java)) }
        }
    }
}

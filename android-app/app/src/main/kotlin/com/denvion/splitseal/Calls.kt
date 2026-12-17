package com.denvion.splitseal

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

// ───────────────────────────── Calls ──────────────────────────────────────────
//
// A call is a meeting with one other person (Meet.kt), plus ringing (owner 2026-12-17: the Call
// button did nothing, and the Calls tab only listed contacts).
//
//   Call ──▶ a meeting room of my own (MeetHost.start, call = "voice" / "video") ──▶ its invite,
//   sealed and signed, to the one contact (meta "call") ──▶ their phone rings full screen ──▶
//   Answer joins the room; Decline answers back.
//
// * The answers ("ringing", "declined", "busy") go back the same way, as signed notes with no key
//   (meta "re"): old apps drop them. An old app shows the call as a meeting invite it can join.
// * Hanging up tells the other phone ({"bye": 1} under the meeting key) and, from the caller, ends
//   the room; a call that is never answered ends after CALL_RING_S, and the callee's ring stops.
// * Audio and video are encrypted on the phone with the call's own key, as a meeting's are: the
//   node forwards frames it cannot open.
// * The app hears an invite on its own poll while it runs; while it's closed, the relay wakes it
//   (Push.kt, owner 2026-12-17) and RingService keeps it up while the call rings. A phone without
//   Google's services rings only while the app runs, as before.
// * The call history (the Calls tab) is only on this phone.

private const val TAG = "Calls"

internal const val CALL_VOICE = "voice"
internal const val CALL_VIDEO = "video"

/** How long a call rings (both ends: the caller gives up a little later). */
internal const val CALL_RING_S = 45L

/** One call in the history (the Calls tab). */
internal data class CallEntry(
    /** The call's room: one entry per call. */
    val id: String,
    /** The other person (their identity), and their name when the call was made. */
    val peer: String,
    val name: String,
    val video: Boolean,
    /** I rang them. */
    val out: Boolean,
    /** "answered", "missed", "declined", "no_answer", "busy" or "cancelled". */
    val outcome: String,
    /** When it rang (ms). */
    val at: Long,
    /** How long we talked (seconds), once answered and over. */
    val secs: Long = 0,
) {
    val missed: Boolean get() = !out && outcome == "missed"

    fun json(): JSONObject = JSONObject().put("id", id).put("p", peer).put("n", name).put("v", video)
        .put("o", out).put("r", outcome).put("t", at).put("s", secs)

    companion object {
        fun of(o: JSONObject): CallEntry? {
            val id = o.optString("id")
            if (id.isEmpty()) return null
            return CallEntry(
                id, o.optString("p"), o.optString("n"), o.optBoolean("v"), o.optBoolean("o"),
                o.optString("r", "missed"), o.optLong("t"), o.optLong("s"),
            )
        }
    }
}

/** The call history, newest first. Only on this phone. */
internal object CallLog {
    private const val PREFS = "calls"
    private const val KEY = "log"
    private const val MAX = 300
    val entries = MutableStateFlow<List<CallEntry>>(emptyList())
    private val lock = Any()
    @Volatile private var loaded = false

    fun load(ctx: Context) = synchronized(lock) {
        if (loaded) return@synchronized
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
        val arr = runCatching { JSONArray(raw ?: "[]") }.getOrDefault(JSONArray())
        entries.value = (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(CallEntry::of) }
        loaded = true
    }

    fun has(ctx: Context, id: String): Boolean {
        load(ctx)
        return entries.value.any { it.id == id }
    }

    /** Add a call, or replace the one with its id. */
    fun put(ctx: Context, e: CallEntry) = save(ctx) { list -> (listOf(e) + list.filter { it.id != e.id }).sortedByDescending { it.at } }

    fun update(ctx: Context, id: String, change: (CallEntry) -> CallEntry) = save(ctx) { list -> list.map { if (it.id == id) change(it) else it } }

    fun remove(ctx: Context, id: String) = save(ctx) { list -> list.filter { it.id != id } }

    fun clear(ctx: Context) = save(ctx) { emptyList() }

    private fun save(ctx: Context, change: (List<CallEntry>) -> List<CallEntry>) = synchronized(lock) {
        load(ctx)
        val next = change(entries.value).take(MAX)
        entries.value = next
        val arr = JSONArray()
        for (e in next) arr.put(e.json())
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, arr.toString()).apply()
    }
}

internal object Calls {
    @Volatile private var app: Context? = null
    /** The call ringing on this phone, or null. */
    val ringing = MutableStateFlow<MeetInvite?>(null)
    /** The app is on screen (MainActivity onStart / onStop): a ringing call then needs no notification. */
    val visible = MutableStateFlow(false)
    val appVisible: Boolean get() = visible.value

    private val ticker = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "calls").apply { isDaemon = true } }
    private val ticking = AtomicBoolean(false)

    fun init(ctx: Context) {
        val a = ctx.applicationContext
        app = a
        CallLog.load(a)
        ensureChannels(a)
    }

    // ── making a call ──

    /** Ring a contact. Null while a live or another call / meeting is on. */
    fun start(ctx: Context, friend: LiveFriend, video: Boolean): MeetSession? {
        val kind = if (video) CALL_VIDEO else CALL_VOICE
        val s = MeetHost.start(ctx, listOf(friend), if (video) "Video call" else "Voice call", call = kind) ?: return null
        CallLog.put(ctx, CallEntry(s.room, friend.identityPub, friend.name, video, out = true, outcome = "cancelled", at = System.currentTimeMillis()))
        Log.i(TAG, "calling ${friend.name} ($kind) in ${s.room.take(10)}")
        return s
    }

    /** Their answer to my call: their phone rings, or they declined, or they're busy. */
    fun reply(room: String, from: String, re: String) {
        val s = MeetHost.current.value?.takeIf { it.room == room && it.isCall && it.isHost && it.peer == from } ?: return
        Log.i(TAG, "call ${room.take(10)}: $re")
        when (re) {
            "ringing" -> if (s.connectedAt.value == null) s.ringingThere.value = true
            "declined", "busy" -> s.declined(re)
        }
    }

    /** The other person came in. */
    fun connected(s: MeetSession) {
        val ctx = app ?: return
        CallLog.update(ctx, s.room) { it.copy(outcome = "answered") }
    }

    /** Over (either end): how long it lasted, or why no one talked. */
    fun ended(s: MeetSession) {
        val ctx = app ?: return
        val since = s.connectedAt.value
        CallLog.update(ctx, s.room) { e ->
            when {
                since != null -> e.copy(outcome = "answered", secs = (SystemClock.elapsedRealtime() - since) / 1000)
                s.isHost -> e.copy(outcome = s.callOutcome ?: "cancelled")
                else -> e
            }
        }
    }

    // ── a call to me ──

    /** A call's invite came in (MeetInvites.consider). */
    fun incoming(inv: MeetInvite) {
        val ctx = app ?: return
        // seen before (the app was restarted and the mailbox still has it): nothing new
        if (CallLog.has(ctx, inv.room)) return
        CallLog.put(ctx, CallEntry(inv.room, inv.from, inv.fromName, inv.call == CALL_VIDEO, out = false, outcome = "missed", at = inv.invitedAt * 1000))
        val friend = LiveMe.friends.firstOrNull { it.identityPub == inv.from }
        if (!inv.ringing) {
            // it reached me after it had stopped ringing (the app wasn't running)
            MeetInvites.dismiss(inv)
            if (System.currentTimeMillis() / 1000 - inv.invitedAt < 600) notifyMissed(ctx, inv)
            return
        }
        val busy = MeetHost.current.value != null || LiveHost.current.value != null ||
            ringing.value.let { it != null && it.room != inv.room }
        if (busy) {
            Log.i(TAG, "${inv.fromName} called while I'm busy")
            MeetInvites.dismiss(inv)
            if (friend != null) Thread({ sendCallReply(friend, inv.room, inv.call, "busy") }, "call-reply").start()
            notifyMissed(ctx, inv)
            return
        }
        Log.i(TAG, "${inv.fromName} is calling (${inv.call})")
        ringing.value = inv
        CallRinger.start(ctx)
        if (!appVisible) ringOffScreen(ctx, inv)
        if (friend != null) Thread({ sendCallReply(friend, inv.room, inv.call, "ringing") }, "call-reply").start()
        if (ticking.compareAndSet(false, true)) ticker.scheduleWithFixedDelay({ runCatching { tick() } }, 2, 2, TimeUnit.SECONDS)
    }

    /** Answer the call ringing here. False when it can't be (a live is on, or it stopped). */
    fun answer(ctx: Context, inv: MeetInvite): Boolean {
        stopRinging(inv.room)
        if (inv.ended) return false
        CallLog.update(ctx, inv.room) { it.copy(outcome = "answered") }
        return MeetHost.join(ctx, inv) != null
    }

    fun decline(ctx: Context, inv: MeetInvite) {
        stopRinging(inv.room)
        MeetInvites.dismiss(inv)
        CallLog.update(ctx, inv.room) { it.copy(outcome = "declined") }
        val friend = LiveMe.friends.firstOrNull { it.identityPub == inv.from } ?: return
        Thread({ sendCallReply(friend, inv.room, inv.call, "declined") }, "call-reply").start()
    }

    /** The caller hung up (or gave up) before I answered. */
    fun cancelled(room: String) {
        val ctx = app ?: return
        val inv = ringing.value?.takeIf { it.room == room } ?: return
        stopRinging(room)
        notifyMissed(ctx, inv)
    }

    private fun tick() {
        val inv = ringing.value ?: return
        if (!inv.ringing) {
            // no answer here in time
            stopRinging(inv.room)
            MeetInvites.dismiss(inv)
            app?.let { notifyMissed(it, inv) }
            return
        }
        CallRinger.keepGoing()
    }

    private fun stopRinging(room: String) {
        val inv = ringing.value ?: return
        if (inv.room != room) return
        ringing.value = null
        CallRinger.stop()
        app?.let { runCatching { NotificationManagerCompat.from(it).cancel(INCOMING_ID) } }
    }

    // ── the app on screen or not (MainActivity) ──

    fun onAppVisible(on: Boolean) {
        visible.value = on
        val ctx = app ?: return
        val inv = ringing.value ?: return
        // leaving the app while it rings: the notification takes over (and back: the screen does;
        // RingService goes by itself)
        if (on) runCatching { NotificationManagerCompat.from(ctx).cancel(INCOMING_ID) } else ringOffScreen(ctx, inv)
    }

    /** Ringing with the app off screen: RingService keeps it up and shows the call; if Android won't, the notification alone. */
    private fun ringOffScreen(ctx: Context, inv: MeetInvite) {
        if (!canNotify(ctx) || !RingService.start(ctx)) showIncoming(ctx, inv)
    }

    /** The incoming call's notification was tapped: Answer, or just open the ringing screen. */
    fun fromIntent(ctx: Context, intent: Intent?) {
        if (intent?.action != ACTION_CALL) return
        val room = intent.getStringExtra(EXTRA_ROOM).orEmpty()
        val inv = ringing.value?.takeIf { it.room == room } ?: return
        if (intent.getStringExtra(EXTRA_DO) == "answer") answer(ctx, inv)
    }

    /** Decline from the notification, without opening the app. */
    fun declineRoom(ctx: Context, room: String) {
        val inv = ringing.value?.takeIf { it.room == room } ?: return
        decline(ctx, inv)
    }

    // ── notifications ──

    private const val CALL_CHANNEL = "denvion_calls"
    private const val MISSED_CHANNEL = "denvion_missed_calls"
    const val INCOMING_ID = 7101
    private var missedSeq = 7200
    const val ACTION_CALL = "com.denvion.splitseal.CALL"
    const val ACTION_DECLINE = "com.denvion.splitseal.CALL_DECLINE"
    const val EXTRA_ROOM = "room"
    const val EXTRA_DO = "do"

    private fun ensureChannels(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        // The ringtone and vibration are the app's own (CallRinger): the notification is silent.
        nm.createNotificationChannel(
            NotificationChannel(CALL_CHANNEL, "Incoming calls", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "A contact is calling you"
                setSound(null, null)
                enableVibration(false)
                lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
            },
        )
        nm.createNotificationChannel(
            NotificationChannel(MISSED_CHANNEL, "Missed calls", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Calls you didn't answer"
            },
        )
    }

    private fun canNotify(ctx: Context) = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun openIntent(ctx: Context, room: String, what: String): PendingIntent {
        val i = Intent(ctx, MainActivity::class.java).setAction(ACTION_CALL)
            .putExtra(EXTRA_ROOM, room).putExtra(EXTRA_DO, what)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(
            ctx, if (what == "answer") 2 else 1, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /** "Maya · Incoming voice call", with Decline and Answer; full screen on a locked phone. */
    fun showIncoming(ctx: Context, inv: MeetInvite) {
        if (!canNotify(ctx)) return
        runCatching { NotificationManagerCompat.from(ctx).notify(INCOMING_ID, incomingNotification(ctx, inv)) }
            .onFailure { Log.w(TAG, "no call notification: ${it.message}") }
    }

    /** RingService's notification: the call ringing now, or (it stopped meanwhile) a quiet one it removes at once. */
    fun ringNotification(ctx: Context): Notification = ringing.value?.let { incomingNotification(ctx, it) }
        ?: NotificationCompat.Builder(ctx, CALL_CHANNEL)
            .setSmallIcon(android.R.drawable.sym_call_incoming)
            .setContentTitle("Soonloop")
            .setSilent(true)
            .build()

    private fun incomingNotification(ctx: Context, inv: MeetInvite): Notification {
        val decline = PendingIntent.getBroadcast(
            ctx, 3,
            Intent(ctx, CallActionReceiver::class.java).setAction(ACTION_DECLINE).putExtra(EXTRA_ROOM, inv.room),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val open = openIntent(ctx, inv.room, "open")
        val video = inv.call == CALL_VIDEO
        val n = NotificationCompat.Builder(ctx, CALL_CHANNEL)
            .setSmallIcon(android.R.drawable.sym_call_incoming)
            .setContentTitle(inv.fromName)
            .setContentText(if (video) "Incoming video call" else "Incoming voice call")
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setAutoCancel(false)
            .setContentIntent(open)
            .setFullScreenIntent(open, true)
            .addAction(0, "Decline", decline)
            .addAction(0, "Answer", openIntent(ctx, inv.room, "answer"))
            .setTimeoutAfter(CALL_RING_S * 1000)
            .build()
        return n
    }

    private fun notifyMissed(ctx: Context, inv: MeetInvite) {
        if (!canNotify(ctx)) return
        val launch = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
        val open = launch?.let { PendingIntent.getActivity(ctx, 4, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE) }
        val n = NotificationCompat.Builder(ctx, MISSED_CHANNEL)
            .setSmallIcon(android.R.drawable.sym_call_missed)
            .setContentTitle(inv.fromName)
            .setContentText(if (inv.call == CALL_VIDEO) "Missed video call" else "Missed voice call")
            .setCategory(NotificationCompat.CATEGORY_MISSED_CALL)
            .setAutoCancel(true)
            .apply { if (open != null) setContentIntent(open) }
            .build()
        runCatching { NotificationManagerCompat.from(ctx).notify(missedSeq++, n) }
    }
}

/** Decline from the incoming call's notification. Not exported: only the app's own notification sends it. */
class CallActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Calls.ACTION_DECLINE) return
        Calls.declineRoom(context, intent.getStringExtra(Calls.EXTRA_ROOM).orEmpty())
    }
}

/** The phone's own ringtone and a ring vibration while a call rings here, as the phone's settings allow. */
internal object CallRinger {
    private var tone: Ringtone? = null
    private var vibrator: Vibrator? = null
    private val lock = Any()

    fun start(ctx: Context) = synchronized(lock) {
        stopNow()
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val mode = am.ringerMode
        if (mode == AudioManager.RINGER_MODE_NORMAL) {
            val uri = RingtoneManager.getActualDefaultRingtoneUri(ctx, RingtoneManager.TYPE_RINGTONE)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            tone = runCatching {
                RingtoneManager.getRingtone(ctx, uri)?.apply {
                    audioAttributes = AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) isLooping = true
                    play()
                }
            }.getOrNull()
        }
        if (mode != AudioManager.RINGER_MODE_SILENT) {
            val v = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                ctx.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            }
            runCatching {
                val pattern = longArrayOf(0, 900, 1100)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    v.vibrate(
                        VibrationEffect.createWaveform(pattern, 0),
                        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build(),
                    )
                } else {
                    @Suppress("DEPRECATION")
                    v.vibrate(pattern, 0)
                }
                vibrator = v
            }
        }
    }

    /** An older phone plays the ringtone once: start it again while the call still rings. */
    fun keepGoing() = synchronized(lock) {
        val t = tone ?: return@synchronized
        if (!t.isPlaying) runCatching { t.play() }
    }

    fun stop() = synchronized(lock) { stopNow() }

    private fun stopNow() {
        runCatching { tone?.stop() }
        tone = null
        runCatching { vibrator?.cancel() }
        vibrator = null
    }
}

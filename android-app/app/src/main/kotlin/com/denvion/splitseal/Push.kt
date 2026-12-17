package com.denvion.splitseal

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

// ─────────────── waking the app when it's closed (owner 2026-12-17: "go with b, same as WhatsApp and Signal") ───────────────
//
// Calls rang and messages came only while the app was running: Android freezes an app it isn't
// showing within seconds, so its mailbox poll stops. Now the relays wake it (wcaht-seal-sdk push.rs):
//
//   something lands in my mailbox ──▶ my home relay ──▶ Google (FCM): an EMPTY high-priority
//   message {"w":"1"} ──▶ PushService ──▶ PushWake: read the mailbox here, as the chat list does
//   (Mailbox in MainActivity.kt) ──▶ a call rings (RingService keeps the app up while it rings),
//   a message shows its notification with its name and words.
//
// Google never sees who wrote, who called or what was said: only that this phone got something.
// The relays learn where to wake me (PushReg): each one sends a challenge only my device key can
// open (the live-invite format, bound to a random stream I pick, so it can never be anyone's real
// key box), and takes my token with the proof. The first relay is my home relay; the other wakes
// me only while my home relay is down.
//
// Firebase is set up from app/google-services.json (see app/build.gradle.kts). A build without it
// has no push and works as before.

private const val TAG = "Push"

/** The meta of a relay's challenge (push.rs make_invite): anything else is not one. */
private const val PUSH_META = "{\"kind\":\"push\"}"

/** Where to wake this phone: told to every relay. */
internal object PushReg {
    private const val PREFS = "push"
    private const val DAY_MS = 24 * 3600 * 1000L

    /** Firebase is set up in this build (google-services.json was there when it was built). */
    fun available(ctx: Context): Boolean = runCatching {
        FirebaseApp.getApps(ctx).isNotEmpty() || FirebaseApp.initializeApp(ctx) != null
    }.getOrDefault(false)

    /** At start: get the token and tell the relays (at most once a day unless something changed). */
    fun refresh(ctx: Context) {
        val app = ctx.applicationContext
        if (!available(app)) {
            Log.i(TAG, "no push in this build (no google-services.json): the app is woken only while it runs")
            return
        }
        runCatching {
            FirebaseMessaging.getInstance().token.addOnCompleteListener { t ->
                val token = t.result
                if (t.isSuccessful && !token.isNullOrBlank()) register(app, token, force = false)
                else Log.w(TAG, "no push token: ${t.exception?.message}")
            }
        }.onFailure { Log.w(TAG, "push unavailable: ${it.message}") }
    }

    fun register(ctx: Context, token: String, force: Boolean) {
        val app = ctx.applicationContext
        Thread({ runCatching { registerNow(app, token, force) }.onFailure { Log.w(TAG, "register: ${it.message}") } }, "push-register").start()
    }

    @Synchronized
    private fun registerNow(ctx: Context, token: String, force: Boolean) {
        AppBoot.ensure(ctx)
        if (LiveMe.devicePub.isBlank() || LiveMe.deviceSeed.isBlank()) return
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val relays = Server.relays
        val stamp = "$token|${LiveMe.devicePub}|${relays.joinToString(",")}"
        if (!force && p.getString("stamp", null) == stamp && System.currentTimeMillis() - p.getLong("at", 0L) < DAY_MS) return
        var home = true
        var ok = 0
        for (r in relays) {
            if (registerAt(r, token, home)) {
                ok++
                home = false // the first relay that took it is my home relay
            }
        }
        // every relay told: nothing to do for a day; otherwise again at the next start
        if (ok == relays.size) p.edit().putString("stamp", stamp).putLong("at", System.currentTimeMillis()).apply()
        Log.i(TAG, "registered for wake-ups with $ok of ${relays.size} relay(s)")
    }

    private fun registerAt(relay: String, token: String, home: Boolean): Boolean {
        val stream = randomHex32()
        val (code, body) = postJson("$relay/push/challenge", JSONObject().put("device_pub", LiveMe.devicePub).put("stream", stream).toString())
        if (code != 200 || body == null) {
            Log.w(TAG, "$relay: no challenge ($code)")
            return false
        }
        val live = runCatching { JSONObject(body).getJSONObject("live") }.getOrNull() ?: return false
        // Only a box bound to the stream I just picked: it can't be anyone's live or meeting key.
        if (live.optString("stream") != stream || live.optString("meta") != PUSH_META) {
            Log.w(TAG, "$relay: not a challenge for me")
            return false
        }
        val a = runCatching { JSONObject(SealCore.liveAccept(LiveMe.deviceSeed, live.toString())) }.getOrNull() ?: return false
        val key = a.optString("key")
        if (!a.optBoolean("ok") || a.optString("stream") != stream || a.optString("meta") != PUSH_META || key.length != 64) {
            Log.w(TAG, "$relay: challenge didn't open: ${a.optString("reason")}")
            return false
        }
        val reg = JSONObject().put("device_pub", LiveMe.devicePub).put("proof", key).put("fcm", token).put("home", home)
        val (rc, _) = postJson("$relay/push/register", reg.toString())
        if (rc != 200) Log.w(TAG, "$relay: register refused ($rc)")
        return rc == 200
    }

    private fun randomHex32(): String {
        val b = ByteArray(32)
        java.security.SecureRandom().nextBytes(b)
        return b.joinToString("") { "%02x".format(it) }
    }

    private fun postJson(url: String, body: String): Pair<Int, String?> = try {
        val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
            requestMethod = "POST"; doOutput = true; connectTimeout = 5000; readTimeout = 8000
            setRequestProperty("Content-Type", "application/json")
        }
        conn.outputStream.use { it.write(body.toByteArray()) }
        val code = conn.responseCode
        val text = runCatching { (if (code < 400) conn.inputStream else conn.errorStream)?.use { it.bufferedReader().readText() } }.getOrNull()
        code to text
    } catch (e: Exception) {
        -1 to null
    }
}

/** Google's wake-ups: a new token, or "something came". */
class PushService : FirebaseMessagingService() {
    override fun onNewToken(token: String) {
        PushReg.register(applicationContext, token, force = true)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        PushWake.wake(applicationContext, "push")
    }
}

/** Something came for this phone while the app may be closed: read the mailbox now. */
internal object PushWake {
    /** Reading after a wake-up for at most this long (Android gives a wake-up about 20 s). */
    private const val READ_FOR_MS = 15_000L
    private const val READ_EVERY_MS = 1_500L
    private val running = AtomicBoolean(false)

    /** Blocks the caller (a background thread) while it reads. */
    fun wake(context: Context, why: String) {
        val ctx = context.applicationContext
        AppBoot.ensure(ctx)
        if (Calls.appVisible) return // on screen: the app's own polls are reading already
        if (!running.compareAndSet(false, true)) return // a read is already going
        val began = SystemClock.elapsedRealtime()
        try {
            runBlocking {
                var fresh = true
                var reads = 0
                var came = 0
                while (SystemClock.elapsedRealtime() - began < READ_FOR_MS) {
                    came += runCatching { Mailbox.readOnce(ctx, fresh) }.onFailure { Log.w(TAG, "read: ${it.message}") }.getOrDefault(0)
                    fresh = false
                    reads++
                    if (Calls.ringing.value != null) break // ringing: RingService keeps the app up from here
                    // A message opens once its chain record has landed (a few seconds after it was
                    // sent): read again while one waits, and a couple of times in case it's on its way.
                    if (!Mailbox.waiting && (came > 0 || reads >= 3)) break
                    delay(READ_EVERY_MS)
                }
                Log.i(TAG, "woken ($why): $reads read(s), $came message(s), ${SystemClock.elapsedRealtime() - began} ms" +
                    if (Calls.ringing.value != null) ", a call is ringing" else "")
            }
        } finally {
            running.set(false)
        }
    }
}

/**
 * Keeps the app running while a call rings and the app isn't on screen (Android would freeze it,
 * and the ring, the 45 s limit and "they hung up" with it). Holds the incoming call's
 * notification (Calls.kt). Type phoneCall: the app manages its own calls (MANAGE_OWN_CALLS).
 * It goes by itself once nothing rings or the app is on screen.
 */
class RingService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var watch: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Foreground first, always: Android stops an app whose service was started this way and didn't.
        val ok = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(Calls.INCOMING_ID, Calls.ringNotification(this), ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL)
            } else {
                startForeground(Calls.INCOMING_ID, Calls.ringNotification(this))
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "can't keep the app up while it rings: ${e.message}")
            false
        }
        if (!ok) {
            Calls.ringing.value?.let { Calls.showIncoming(this, it) }
            stopSelf()
            return START_NOT_STICKY
        }
        if (watch?.isActive != true) {
            watch = scope.launch {
                // "They hung up" is a mailbox item, and nothing wakes the phone for it: read the
                // mailbox while this rings (the app's own reads only run while it's on screen).
                val ctx = applicationContext
                val reader = launch(Dispatchers.IO) {
                    while (isActive) {
                        delay(RING_READ_EVERY_MS)
                        runCatching { Mailbox.readOnce(ctx) }.onFailure { if (it !is CancellationException) Log.w(TAG, "read while ringing: ${it.message}") }
                    }
                }
                Calls.ringing.combine(Calls.visible) { r, v -> r != null && !v }.first { !it }
                reader.cancel()
                done()
            }
        }
        return START_NOT_STICKY
    }

    private fun done() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE)
        else @Suppress("DEPRECATION") stopForeground(true)
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val RING_READ_EVERY_MS = 1_500L

        /** False when Android won't allow it (then the notification rings on its own). */
        fun start(ctx: Context): Boolean = try {
            ContextCompat.startForegroundService(ctx, Intent(ctx, RingService::class.java))
            true
        } catch (e: Exception) {
            Log.w(TAG, "ring service not started: ${e.message}")
            false
        }
    }
}

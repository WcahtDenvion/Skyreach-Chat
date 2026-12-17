package com.denvion.splitseal

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.AudioManager
import android.media.projection.MediaProjection
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.FrameCryptor
import org.webrtc.FrameCryptorAlgorithm
import org.webrtc.FrameCryptorFactory
import org.webrtc.FrameCryptorKeyDerivationAlgorithm
import org.webrtc.FrameCryptorKeyProvider
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpParameters
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SoftwareVideoDecoderFactory
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

// ───────────────────────────── Denvion Meet ──────────────────────────────────────
//
// Meetings: everyone talks and shows video at once, like a Teams call (a live is one person
// showing, the rest watching: Live.kt).
//
//   camera + mic ──▶ WebRTC (UDP, real time) ──▶ meeting node (meet-node, our own Rust SFU)
//   ──▶ everyone else in the same meeting, and nowhere else.
//
// * Every audio and video frame is encrypted on the phone (FrameCryptor, AES-GCM) with the
//   meeting key before it leaves; the node forwards frames it cannot open. Meeting chat is
//   encrypted with the same key (AES-GCM, below) and relayed unopened.
// * The room id and key travel only in sealed, signed invites: the same invite as a live
//   (seal-ffi live.rs live_invite) under the mailbox key "meet", meta kind "meet". Old apps
//   don't know "meet" and skip it.
// * To get in, a phone shows the node a pass signed with its identity (seal-core meet.rs), so
//   the names on the tiles are real Denvion identities. The room id is H(host || nonce) and only
//   the host's phone knows the nonce: the host's pass proves they made the room, which lets them
//   remove people, ask everyone to mute and end the meeting for all. Nothing for that is stored
//   on the node.
// * The node adds, over one data channel (meet-node protocol.rs): the roster (verified ids,
//   mic / camera / hand), who is speaking (from the audio level in each packet's header, which
//   stays readable), reactions, chat, and the host's controls.
//
// One media thing at a time on a phone: a meeting, my live, or a live I watch.

private const val TAG = "Meet"

/** At most this many people in one meeting (meet-node MEET_MAX_ROOM). */
internal const val MEET_MAX_PEOPLE = 12

/** An invite older than this is not offered: the meeting is long over. */
private const val MEET_INVITE_MAX_AGE_S = 8 * 3600L

/** A new invite shows as a card ("Maya invited you", Join / Not now) for this long; after that only in the row. */
private const val MEET_RING_S = 120L

/** Longest chat message (meet-node takes 12,000 characters of ciphertext). */
internal const val MEET_CHAT_MAX = 2000

/** The salt the frame key is derived with (HKDF in libwebrtc's FrameCryptor). Same on iOS. */
private val FRAME_SALT = "DSCP-2/meet-frames".toByteArray(Charsets.UTF_8)

/** Frames starting with these bytes pass unencrypted: none of ours do (never sent). */
private val FRAME_MAGIC = "DSCP-2/meet-none".toByteArray(Charsets.UTF_8)

/** Meeting nodes. RPC2 (London) only so far (owner OK 2026-12-05); more regions, linked, later. */
internal object MeetNodes {
    val urls: List<String> = listOf("http://51.89.43.171:7880")
}

private fun unhex(s: String): ByteArray {
    val t = s.trim()
    require(t.length % 2 == 0) { "odd hex" }
    return ByteArray(t.length / 2) { i -> t.substring(2 * i, 2 * i + 2).toInt(16).toByte() }
}

private fun randomHex(n: Int): String {
    val b = ByteArray(n)
    SecureRandom().nextBytes(b)
    return b.joinToString("") { "%02x".format(it) }
}

/** POST JSON: (http code, the JSON answer if there was one). -1 when the node can't be reached. */
private fun postJson(url: String, body: String, readTimeoutMs: Int = 8000): Pair<Int, JSONObject?> = try {
    val bytes = body.toByteArray(Charsets.UTF_8)
    val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
        requestMethod = "POST"; doOutput = true
        connectTimeout = 4000; readTimeout = readTimeoutMs
        setRequestProperty("Content-Type", "application/json")
        setFixedLengthStreamingMode(bytes.size)
    }
    conn.outputStream.use { it.write(bytes) }
    val code = conn.responseCode
    val text = runCatching { (if (code < 400) conn.inputStream else conn.errorStream)?.use { it.bufferedReader().readText() } }.getOrNull()
    code to text?.let { runCatching { JSONObject(it) }.getOrNull() }
} catch (_: Exception) {
    -1 to null
}

/** GET JSON: (http code, the JSON answer if there was one). -1 when the node can't be reached. */
private fun getJson(url: String): Pair<Int, JSONObject?> = try {
    val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
        connectTimeout = 4000; readTimeout = 6000
    }
    val code = conn.responseCode
    val text = runCatching { (if (code < 400) conn.inputStream else conn.errorStream)?.use { it.bufferedReader().readText() } }.getOrNull()
    code to text?.let { runCatching { JSONObject(it) }.getOrNull() }
} catch (_: Exception) {
    -1 to null
}

/** Whether anyone is in this meeting on any node; null when no node could tell (down, or too old to know). */
private fun meetRoomLive(room: String): Boolean? {
    var told = false
    for (node in MeetNodes.urls) {
        val (code, resp) = getJson("$node/meet/room/$room")
        if (code != 200 || resp?.optBoolean("ok") != true) continue
        if (resp.optBoolean("live")) return true
        told = true
    }
    return if (told) false else null
}

// ───────────────────────────── invites ─────────────────────────────────────────

/** A meeting a contact (or, for a group's meeting, one of the group's admins) invited me to. */
internal class MeetInvite(
    val room: String,
    val key: String,
    val from: String,
    val fromName: String,
    val title: String,
    /** When the meeting started (the inviter's clock, seconds). */
    val started: Long,
    /** When this invite was made (seconds): someone can be invited into a meeting that is already on. */
    val invitedAt: Long,
    /** The group whose meeting this is (an admin started it from the group), or "". */
    val group: String = "",
    /** A call (Calls.kt): CALL_VOICE or CALL_VIDEO; "" for a meeting. */
    val call: String = "",
) {
    @Volatile var ended = false
    /** "Not now", or I joined it: no card again for this invite (it stays in the row to join). */
    @Volatile var dismissed = false
    /**
     * The node says no one is in the meeting (its host's app was closed without an end notice):
     * hidden while so. MeetInvites asks the node now and then; someone joining brings it back.
     */
    @Volatile var empty = false
    @Volatile var checkedAt = 0L
    @Volatile var misses = 0

    val fresh: Boolean
        get() = !ended && !empty && System.currentTimeMillis() / 1000 - invitedAt < MEET_INVITE_MAX_AGE_S

    val ringing: Boolean
        get() = fresh && !dismissed &&
            System.currentTimeMillis() / 1000 - invitedAt < (if (call.isNotEmpty()) CALL_RING_S else MEET_RING_S)
}

/** One version of the invites, equal only to itself (invites change in place: see Live.kt LivesVersion). */
private class MeetsVersion(m: Map<String, MeetInvite>) : Map<String, MeetInvite> by m {
    override fun equals(other: Any?) = this === other
    override fun hashCode() = System.identityHashCode(this)
}

internal object MeetInvites {
    /** room -> the newest invite to it. Set only through [publish]. */
    val active = MutableStateFlow<Map<String, MeetInvite>>(MeetsVersion(emptyMap()))
    private val handled: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** Meetings whose end notice I've had: a late invite to one doesn't bring it back. */
    private val endedRooms: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private fun publish(change: (Map<String, MeetInvite>) -> Map<String, MeetInvite>) {
        active.update { MeetsVersion(change(it)) }
    }

    /**
     * A mailbox item with a "meet" invite or end notice. Contacts' invites count, and a group's
     * meeting from one of that group's admins (in my copy of the group), contact or not.
     */
    fun consider(item: JSONObject) {
        val id = item.optString("seal_id")
        if (id.isEmpty() || id in handled || LiveMe.deviceSeed.isBlank()) return
        val m = item.optJSONObject("meet") ?: return
        val a = runCatching { JSONObject(SealCore.liveAccept(LiveMe.deviceSeed, m.toString())) }.getOrNull() ?: return
        if (!a.optBoolean("ok")) {
            handled.add(id)
            Log.w(TAG, "invite refused: ${a.optString("reason")}")
            return
        }
        val meta = runCatching { JSONObject(a.optString("meta")) }.getOrDefault(JSONObject())
        if (meta.optString("kind") != "meet") {
            handled.add(id)
            return
        }
        val from = a.optString("from")
        val room = a.optString("stream")
        // A group's meeting (owner 2026-12-11: the pinned group's tab shows MEETING while it's on):
        // the tag is a hash of the group and this room (as a group's live, Live.kt liveGroupTag), so
        // the signed but readable invite doesn't name the group; only a member can match it.
        val group = meta.optString("g").takeIf { it.length == 64 }
            ?.let { g -> LiveMe.groups.firstOrNull { !it.gone && it.isAdmin(from) && liveGroupTag(it.id, room) == g } }
        // Not (yet) a contact or the group's admin: look again next time; the lists may still be loading.
        val fromName = LiveMe.friends.firstOrNull { it.identityPub == from }?.name
            ?: group?.members?.firstOrNull { it.identityPub == from }?.name
            ?: return
        handled.add(id)
        val ts = a.optLong("ts")
        if (System.currentTimeMillis() / 1000 - ts > MEET_INVITE_MAX_AGE_S) return
        val call = meta.optString("call").takeIf { it == CALL_VOICE || it == CALL_VIDEO }.orEmpty()
        // The answer to a call I made (Calls.kt): their phone rings, they declined, or they're busy.
        // It carries no key, so an older app drops it below.
        val re = meta.optString("re")
        if (call.isNotEmpty() && re.isNotEmpty()) {
            Calls.reply(room, from, re)
            return
        }
        if (meta.optBoolean("ended")) {
            endedRooms.add(room)
            active.value[room]?.ended = true
            publish { it - room }
            // a call still ringing here: the caller hung up first (missed)
            if (call.isNotEmpty()) Calls.cancelled(room)
            // I'm in it, and the host's end on the node didn't reach me (it closed first): end it
            // now. Only the host sends end notices; it counts only from whoever the node says hosts it.
            MeetHost.current.value?.let { s -> if (s.room == room && !s.isHost) s.endedByHost(from) }
            Log.i(TAG, "$fromName's ${if (call.isNotEmpty()) "call" else "meeting"} ${room.take(10)} ended")
            return
        }
        val key = a.optString("key")
        if (key.isEmpty() || room in endedRooms) return
        // a call comes only from a contact (not a group's admin)
        if (call.isNotEmpty() && LiveMe.friends.none { it.identityPub == from }) return
        val inv = MeetInvite(
            room, key, from, fromName, meta.optString("title"),
            started = meta.optLong("started", ts), invitedAt = ts, group = if (call.isNotEmpty()) "" else group?.id ?: "",
            call = call,
        )
        Log.i(TAG, "invite from $fromName to ${if (call.isNotEmpty()) "a $call call" else "meeting"} ${room.take(10)}${if (group != null) " (a group's)" else ""}")
        publish { it + (room to inv) }
        if (call.isNotEmpty()) Calls.incoming(inv)
        startChecking()
    }

    // An invite to a meeting whose host's app closed (or crashed) gets no end notice: the node's
    // count of people in it is what tells. Two "empty" answers 15 s apart hide it (one, if the
    // invite is old), and never in its first minute: a host reconnecting leaves it empty briefly.
    private val checker = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "meet-invites").apply { isDaemon = true } }
    private val checking = AtomicBoolean(false)

    private fun startChecking() {
        if (checking.compareAndSet(false, true)) {
            checker.scheduleWithFixedDelay({ runCatching { checkRooms() } }, 3, 5, TimeUnit.SECONDS)
        }
    }

    private fun checkRooms() {
        val now = System.currentTimeMillis() / 1000
        var changed = false
        for (inv in active.value.values) {
            if (inv.ended || now - inv.invitedAt >= MEET_INVITE_MAX_AGE_S || inv.room.length != 64) continue
            if (now - inv.checkedAt < (if (inv.empty) 60 else 15)) continue
            inv.checkedAt = now
            val live = meetRoomLive(inv.room) ?: continue // no node answered: leave it as it is
            if (live) {
                inv.misses = 0
                if (inv.empty) {
                    inv.empty = false
                    changed = true
                    Log.i(TAG, "${inv.fromName}'s meeting ${inv.room.take(10)} has people again")
                }
            } else {
                inv.misses++
                val age = now - inv.invitedAt
                if (!inv.empty && age >= 60 && inv.misses >= (if (age > 300) 1 else 2)) {
                    inv.empty = true
                    changed = true
                    Log.i(TAG, "${inv.fromName}'s meeting ${inv.room.take(10)} has no one in it: invite hidden")
                }
            }
        }
        if (changed) publish { it }
    }

    fun dismiss(inv: MeetInvite) {
        inv.dismissed = true
        publish { it }
    }

    /** Meetings I can join now, newest invite first. */
    fun joinable(all: Map<String, MeetInvite> = active.value): List<MeetInvite> =
        all.values.filter { it.fresh && it.call.isEmpty() }.sortedByDescending { it.invitedAt }

    /** The group's meeting I can join now (the newest), or null. */
    fun ofGroup(groupId: String, all: Map<String, MeetInvite> = active.value): MeetInvite? =
        if (groupId.isEmpty()) null else joinable(all).firstOrNull { it.group == groupId }

    /** New meeting invites to show as a card (a call rings full screen instead: Calls.kt). */
    fun ringing(all: Map<String, MeetInvite> = active.value): List<MeetInvite> =
        all.values.filter { it.ringing && it.call.isEmpty() }.sortedByDescending { it.invitedAt }
}

/** Signed invites (with the meeting key) or end notices (empty key) to these friends. */
private fun sendMeetInvites(friends: List<LiveFriend>, room: String, key: String, meta: String) {
    if (friends.isEmpty()) return
    val relays = Pieces.relays()
    for (f in friends) {
        val inv = runCatching { JSONObject(SealCore.liveInvite(LiveMe.identitySeed, room, 0, key, f.devicePub, meta)) }.getOrNull()
        if (inv == null || !inv.optBoolean("ok")) {
            Log.w(TAG, "no invite for ${f.name}: ${inv?.optString("reason")}")
            continue
        }
        val tag = inv.getString("mailbox_tag")
        val item = JSONObject()
            .put("seal_id", "meet-${room.take(16)}-${randomHex(6)}")
            .put("meet", inv.getJSONObject("live"))
            .toString()
        // Every relay: the nearest copies to the others, but a meeting invite must not wait.
        for (r in relays) httpPost("$r/inbox/$tag", item)
    }
}

/** A call's answer back to whoever rang (Calls.kt): "ringing", "declined" or "busy". No key: old apps drop it. */
internal fun sendCallReply(to: LiveFriend, room: String, call: String, re: String) {
    val meta = JSONObject().put("kind", "meet").put("call", call).put("re", re).put("name", LiveMe.name.take(48)).toString()
    sendMeetInvites(listOf(to), room, "", meta)
}

// ───────────────────────────── the meeting ─────────────────────────────────────

internal sealed class MeetStatus {
    object Connecting : MeetStatus()
    object InMeeting : MeetStatus()
    object Reconnecting : MeetStatus()
    /** Over for me. `reason` null: I left. */
    class Ended(val reason: String?) : MeetStatus()
}

/** One person in the meeting, as the node's roster says (ids are verified from their pass). */
internal data class MeetPerson(
    val id: String,
    val name: String,
    val host: Boolean,
    val mic: Boolean,
    val cam: Boolean,
    val hand: Boolean,
    val me: Boolean,
    /** What they present ("photo", "video", "doc", "screen"; only the host can), else "". */
    val share: String = "",
)

internal data class MeetChat(
    val n: Long, val from: String, val name: String, val text: String, val mine: Boolean, val at: Long,
    /** A photo, video or file (MeetFiles.kt); [text] is then its caption, or what it is. */
    val file: MeetFile? = null,
    /** Where the file is on this phone (being sent, or fetched). */
    val path: String = "",
    /** How far its sending or fetching is (1 = done). */
    val progress: Float = 1f,
    val failed: Boolean = false,
)

/** The longest chat message the node passes on (meet-node MAX_CHAT, 12,000), with room to spare. */
private const val MEET_CHAT_WIRE_MAX = 11_900

internal data class MeetReaction(val emoji: String, val at: Long)

/** WebRTC set up once per app run. */
internal object MeetRtc {
    @Volatile private var initialized = false
    /** The GL context every renderer and the camera share. Lives as long as the app. */
    val egl: EglBase by lazy { EglBase.create() }

    /** Android Studio's emulator (used for testing), not a real phone. */
    val onEmulator: Boolean by lazy {
        Build.FINGERPRINT.startsWith("generic") || Build.HARDWARE.contains("goldfish") ||
            Build.HARDWARE.contains("ranchu") || Build.PRODUCT.startsWith("sdk_gphone")
    }

    fun init(ctx: Context) = synchronized(this) {
        if (initialized) return@synchronized
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(ctx.applicationContext).createInitializationOptions()
        )
        initialized = true
    }
}

/** The meeting on this phone (mine or one I joined), or null. */
internal object MeetHost {
    val current = MutableStateFlow<MeetSession?>(null)

    /** Start a meeting I host, and invite these friends. Null while a live is on (one at a time). */
    fun start(ctx: Context, invitees: List<LiveFriend>, title: String, group: String = "", call: String = ""): MeetSession? {
        if (LiveHost.current.value != null || current.value != null) return null
        val m = JSONObject(SealCore.meetNew(LiveMe.identitySeed))
        if (!m.optBoolean("ok")) {
            Log.w(TAG, "no meeting: ${m.optString("reason")}")
            return null
        }
        val s = MeetSession(
            ctx, m.getString("room"), m.getString("key"), m.getString("nonce"), title, LiveMe.name, group,
            call = call, peer = if (call.isNotEmpty()) invitees.firstOrNull()?.identityPub.orEmpty() else "",
        )
        current.value = s
        Thread({ s.invite(invitees) }, "meet-invite").start()
        return s
    }

    /** Join a meeting I was invited to. Null while a live is on. */
    fun join(ctx: Context, inv: MeetInvite): MeetSession? {
        current.value?.let { if (it.room == inv.room) return it }
        if (LiveHost.current.value != null || current.value != null) return null
        inv.dismissed = true
        MeetInvites.dismiss(inv)
        val s = MeetSession(ctx, inv.room, inv.key, "", inv.title, inv.fromName, inv.group, call = inv.call, peer = inv.from)
        current.value = s
        return s
    }

    /** The meeting's screen is done with it (after it ended). */
    fun close(s: MeetSession) {
        current.compareAndSet(s, null)
    }
}

/**
 * One meeting on this phone. Created by [MeetHost]; [begin] (from the meeting's screen, once the
 * camera and microphone have been allowed) starts the media and joins the node.
 */
internal class MeetSession(
    ctx: Context,
    val room: String,
    private val key: String,
    /** "" unless I host it: proves to the node that I made the room. Only in this phone's memory. */
    private val nonce: String,
    val title: String,
    /** Who started it (shown while connecting). */
    val hostName: String,
    /** The group whose meeting this is (started from the group), or "": its tab shows MEETING. */
    val group: String = "",
    /** A call (Calls.kt): CALL_VOICE or CALL_VIDEO, with one other person; "" for a meeting. */
    val call: String = "",
    /** A call: the other person (their identity). */
    val peer: String = "",
) {
    private val app: Context = ctx.applicationContext
    val isHost: Boolean get() = nonce.isNotEmpty()
    val isCall: Boolean get() = call.isNotEmpty()
    val startedAt: Long = System.currentTimeMillis()
    /** A call: when the other person first came in (elapsedRealtime), or null while it rings. */
    val connectedAt = MutableStateFlow<Long?>(null)
    /** A call I made: their phone is ringing (it said so). */
    val ringingThere = MutableStateFlow(false)
    /** The loudspeaker: on for a meeting or a video call; a voice call starts on the earpiece. */
    val speakerOn = MutableStateFlow(call != CALL_VOICE)
    /** A call I made that ends unanswered: why, for the call log ("no_answer", "declined", "busy"). */
    @Volatile var callOutcome: String? = null
    /** A call: since when the other person has been gone (elapsedRealtime), or 0. */
    @Volatile private var aloneSince = 0L
    /** Who the node last said hosts this meeting (their id), kept after they've gone. */
    @Volatile private var hostId = ""

    val status = MutableStateFlow<MeetStatus>(MeetStatus.Connecting)
    val people = MutableStateFlow<List<MeetPerson>>(emptyList())
    /** Whoever spoke last (id), for the highlighted tile. */
    val speaker = MutableStateFlow<String?>(null)
    /** id -> their video, while they send it. */
    val videos = MutableStateFlow<Map<String, VideoTrack>>(emptyMap())
    val mic = MutableStateFlow(true)
    val cam = MutableStateFlow(true)
    val hand = MutableStateFlow(false)
    val chat = MutableStateFlow<List<MeetChat>>(emptyList())
    val unread = MutableStateFlow(0)
    /** id -> their latest reaction (shown on their tile for a few seconds). */
    val reactions = MutableStateFlow<Map<String, MeetReaction>>(emptyMap())
    /** Something to tell me once ("Maya asked everyone to mute"); the screen clears it. */
    val notice = MutableStateFlow<String?>(null)
    /** My own camera, for my tile. */
    val localVideo = MutableStateFlow<VideoTrack?>(null)
    val frontCamera = MutableStateFlow(true)
    /** What I present (the host only), or null. */
    val presenting = MutableStateFlow<MeetPresenting?>(null)
    /** What I present, for the stage on my own screen. */
    val localShare = MutableStateFlow<VideoTrack?>(null)
    /** id -> what they present, while the node forwards it (the roster says when it's on). */
    val shares = MutableStateFlow<Map<String, VideoTrack>>(emptyMap())
    /** The photo or document page I present, to draw on (the host's Draw), or null. */
    val inkPage = MutableStateFlow<MeetInkPage?>(null)
    /** The host's document as this phone shows it (MeetDeck.kt), and the lines being drawn on it. */
    val deckView = MutableStateFlow<MeetDeckView?>(null)
    val deckFast = MutableStateFlow<List<BoardItem>>(emptyList())
    /** I record this meeting (the host, MeetRecord.kt): since when (elapsedRealtime), or null. */
    val recording = MutableStateFlow<Long?>(null)
    /** Someone else (the host) records it: their name, or null. */
    val recordedBy = MutableStateFlow<String?>(null)
    @Volatile private var recorder: MeetRecorder? = null
    /** Who [recordedBy] is (their id), to forget it when they're gone. */
    private var recorderId: String? = null
    /** Friends invited to this meeting from this phone (they get the end notice when I end it). */
    private val invited: MutableSet<LiveFriend> = ConcurrentHashMap.newKeySet()

    @Volatile var myId: String = LiveMe.identityPub
        private set

    private val worker = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "meet") }
    private val begun = AtomicBoolean(false)
    private val over = AtomicBoolean(false)
    /** Each connection attempt's number: callbacks from an older connection are ignored. */
    private val generation = AtomicInteger(0)
    private var attempts = 0
    /** Each chat line's number (lines are added from the meeting's thread and from file threads). */
    private val chatSeq = java.util.concurrent.atomic.AtomicLong(0)

    // media (touched on the worker thread; the WebRTC objects are thread safe for these calls)
    private var factory: PeerConnectionFactory? = null
    private var keyProvider: FrameCryptorKeyProvider? = null
    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    /** The camera, or on an emulator a [MeetTestPicture]. */
    private var capturer: VideoCapturer? = null
    private var textures: SurfaceTextureHelper? = null
    // What the host presents: its own track, made at the start so presenting needs no renegotiation.
    private var shareSource: VideoSource? = null
    private var shareTrack: VideoTrack? = null
    private var shareCapturer: VideoCapturer? = null
    private var shareTextures: SurfaceTextureHelper? = null
    private var stills: MeetStillFrames? = null
    private var doc: MeetDoc? = null
    // Drawing on what I present (owner 12-06): the clean picture and what's drawn on each page, all
    // under inkLock; the picture with the drawing on it is made on its own thread, the latest only.
    private val inkLock = Any()
    private var inkStills: MeetStillFrames? = null
    private var inkClean: Bitmap? = null
    private var inkId = ""
    private var inkSerial = 0
    private val inkPages = HashMap<String, List<BoardItem>>()
    private var inkQueued = false
    private val inkWorker = Executors.newSingleThreadExecutor { r -> Thread(r, "meet-ink") }
    /** Text on the drawing, measured at one pixel a point, and the picture it's drawn on (the ink thread's own). */
    private var inkText: TextMeasurer? = null
    private var inkOut: Bitmap? = null
    /** Android's screen-share permission, from the screen until the meeting's service takes it. */
    @Volatile private var screenGrant: Intent? = null
    @Volatile private var pc: PeerConnection? = null
    @Volatile private var dc: DataChannel? = null
    /** Frame cryptors by sender / receiver id. */
    private val cryptors = ConcurrentHashMap<String, FrameCryptor>()
    /** receiver id -> whose video, to take it off when the node stops it. */
    private val receivers = ConcurrentHashMap<String, Rx>()
    /** A received video: whose, its track id, and whether it is what they present (not their camera). */
    private data class Rx(val who: String, val track: String, val share: Boolean)
    /** mid -> the node's name for the track there ("share-2cd9aa3d26"), from its latest offer. */
    private val trackNames = ConcurrentHashMap<String, String>()
    /** receiver id -> its mid (WebRTC tells the mid just before the track itself). */
    private val midOf = ConcurrentHashMap<String, String>()
    private var audioModeBefore = AudioManager.MODE_NORMAL
    private var speakerBefore = false

    // ── starting ──

    /** Start the camera and microphone (those allowed) and join. Once, however often the screen asks. */
    fun begin(micOk: Boolean, camOk: Boolean) {
        if (!begun.compareAndSet(false, true)) return
        // The service that keeps the meeting going outside the app: now, while the app is on screen.
        MeetService.start(app)
        // A call I make rings for as long as their phone does (and the invite's trip), then gives up.
        if (isCall && isHost) later(CALL_RING_S * 1000 + 5000) {
            if (connectedAt.value == null && !over.get()) {
                callOutcome = "no_answer"
                hangUp("No answer")
            }
        }
        onWorker {
            try {
                setUpMedia(micOk, camOk)
                connect()
            } catch (e: Exception) {
                Log.w(TAG, "meeting didn't start", e)
                end("The meeting couldn't start: ${e.message ?: "unknown error"}")
            }
        }
    }

    private fun setUpMedia(micOk: Boolean, camOk: Boolean) {
        MeetRtc.init(app)
        val eglCtx = MeetRtc.egl.eglBaseContext
        val adm = JavaAudioDeviceModule.builder(app)
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            // the meeting's sound for a recording: my microphone (while it's on) and what the phone plays
            .setSamplesReadyCallback { s -> recorder?.onMic(s, mic.value) }
            .setPlaybackSamplesReadyCallback { s -> recorder?.onPlayed(s) }
            .createAudioDeviceModule()
        val f = PeerConnectionFactory.builder()
            .setAudioDeviceModule(adm)
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(eglCtx, true, true))
            // An emulator's "hardware" decoder can take 20 s to start; libvpx in software starts at once.
            .setVideoDecoderFactory(if (MeetRtc.onEmulator) SoftwareVideoDecoderFactory() else DefaultVideoDecoderFactory(eglCtx))
            .createPeerConnectionFactory()
        adm.release() // the factory holds its own reference
        factory = f

        keyProvider = FrameCryptorFactory.createFrameCryptorKeyProvider(
            true, FRAME_SALT, 0, FRAME_MAGIC, -1, 16,
            true, // never send a frame unencrypted, even before the cryptor is ready
            FrameCryptorKeyDerivationAlgorithm.HKDF,
        ).also { it.setSharedKey(0, unhex(key)) }

        if (micOk) {
            audioSource = f.createAudioSource(MediaConstraints())
            audioTrack = f.createAudioTrack("mic", audioSource)
        } else {
            mic.value = false
        }
        // a voice call: the camera is made ready but stays off (and dark) until Camera is tapped
        if (camOk) startCamera(f, on = call != CALL_VOICE) else cam.value = false
        if (videoTrack == null || call == CALL_VOICE) cam.value = false
        if (isHost) {
            // a screencast source: kept sharp (fewer pictures a second rather than a blurred page)
            val src = f.createVideoSource(true)
            shareSource = src
            shareTrack = f.createVideoTrack("share", src)
        }

        // Call audio: the phone's voice path (echo cancelling), out of the loudspeaker as in a video call.
        val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audioModeBefore = am.mode
        @Suppress("DEPRECATION")
        speakerBefore = am.isSpeakerphoneOn
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        @Suppress("DEPRECATION")
        am.isSpeakerphoneOn = speakerOn.value
    }

    /** [on] false: ready, but not capturing (a voice call), until [setCam]. */
    private fun startCamera(f: PeerConnectionFactory, on: Boolean = true) {
        if (MeetRtc.onEmulator) {
            startTestPicture(f, on)
            return
        }
        val en = Camera2Enumerator(app)
        val names = en.deviceNames
        val name = names.firstOrNull { en.isFrontFacing(it) } ?: names.firstOrNull() ?: return
        frontCamera.value = en.isFrontFacing(name)
        val cap = en.createCapturer(name, null) ?: return
        val helper = SurfaceTextureHelper.create("meet-camera", MeetRtc.egl.eglBaseContext)
        val src = f.createVideoSource(false)
        cap.initialize(helper, app, src.capturerObserver)
        if (on) cap.startCapture(CAPTURE_W, CAPTURE_H, CAPTURE_FPS)
        capturer = cap
        textures = helper
        videoSource = src
        videoTrack = f.createVideoTrack("camera", src).also { it.setEnabled(on); localVideo.value = it }
    }

    /** On an emulator: a picture of its own in place of the camera, so testers can tell the videos apart. */
    private fun startTestPicture(f: PeerConnectionFactory, on: Boolean = true) {
        val cap = MeetTestPicture(LiveMe.name)
        val src = f.createVideoSource(false)
        cap.initialize(null, app, src.capturerObserver)
        if (on) cap.startCapture(CAPTURE_W, CAPTURE_H, CAPTURE_FPS)
        frontCamera.value = false // not mirrored in my own corner: the words read the right way round
        capturer = cap
        videoSource = src
        videoTrack = f.createVideoTrack("camera", src).also { it.setEnabled(on); localVideo.value = it }
        Log.i(TAG, "emulator: sending a test picture in place of the camera")
    }

    // ── joining the node ──

    private fun connect() {
        if (over.get()) return
        val f = factory ?: return
        val gen = generation.incrementAndGet()
        dropConnection()
        val cfg = PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
        }
        val gathered = CountDownLatch(1)
        val p = f.createPeerConnection(cfg, PcEvents(gen, gathered)) ?: throw IllegalStateException("no peer connection")
        pc = p
        audioTrack?.let { t ->
            val tr = p.addTransceiver(t, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, listOf(myId)))
            encrypt(tr.sender)
        }
        videoTrack?.let { t ->
            val tr = p.addTransceiver(t, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, listOf(myId)))
            limitVideo(tr.sender)
            encrypt(tr.sender)
        }
        // after the camera: a node that doesn't pass track names on still sees it second
        shareTrack?.let { t ->
            val tr = p.addTransceiver(t, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, listOf(myId)))
            limitShare(tr.sender)
            encrypt(tr.sender)
        }
        val ch = p.createDataChannel("meet", DataChannel.Init().apply { ordered = true })
        ch.registerObserver(ChannelEvents(gen, ch))
        dc = ch

        val offer = makeSdp(p, offer = true)
        applySdp(p, local = true, d = offer)
        // The node answers with its one public address; my candidates only help, so wait a moment for them.
        gathered.await(700, TimeUnit.MILLISECONDS)
        val sdp = p.localDescription ?: offer

        val passJson = JSONObject(SealCore.meetPass(LiveMe.identitySeed, room, nonce, LiveMe.name))
        if (!passJson.optBoolean("ok")) throw IllegalStateException(passJson.optString("reason", "no pass"))
        val body = JSONObject()
            .put("pass", passJson.getJSONObject("pass"))
            .put("offer", JSONObject().put("type", "offer").put("sdp", sdp.description))
            .toString()
        var answer: JSONObject? = null
        var refused: String? = null
        for (node in MeetNodes.urls) {
            val (code, resp) = postJson("$node/meet/join", body)
            if (code == 200 && resp?.optBoolean("ok") == true) {
                answer = resp.optJSONObject("answer")
                resp.optString("identity").takeIf { it.length == 64 }?.let { myId = it }
                break
            }
            // Refused for a reason that another try won't change: ended, removed, full, bad pass.
            if (code in 400..499) refused = resp?.optString("error")?.ifBlank { null } ?: "the meeting refused to let you in ($code)"
            Log.w(TAG, "join at $node: $code ${resp?.optString("error")}")
        }
        if (gen != generation.get() || over.get()) return
        if (answer == null) {
            if (refused != null) end(refused.replaceFirstChar { it.uppercase() }) else retry("no meeting node answered")
            return
        }
        applySdp(p, local = false, d = SessionDescription(SessionDescription.Type.ANSWER, answer.getString("sdp")))
        Log.i(TAG, "joined ${room.take(10)}${if (isHost) " (host)" else ""}")
    }

    /** Keep the video modest: up to 11 people each get every other person's picture. */
    private fun limitVideo(sender: RtpSender) = runCatching {
        val params = sender.parameters
        for (e in params.encodings) {
            e.maxBitrateBps = VIDEO_MAX_BPS
            e.maxFramerate = CAPTURE_FPS
        }
        if (!sender.setParameters(params)) Log.w(TAG, "video limit not taken")
    }.onFailure { Log.w(TAG, "video limit not set: ${it.message}") }

    /** What I present: sharp before smooth, and more of it than a camera (one at a time). */
    private fun limitShare(sender: RtpSender) = runCatching {
        val params = sender.parameters
        params.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
        for (e in params.encodings) {
            e.maxBitrateBps = SHARE_MAX_BPS
            e.maxFramerate = SHARE_FPS
        }
        if (!sender.setParameters(params)) Log.w(TAG, "share limit not taken")
    }.onFailure { Log.w(TAG, "share limit not set: ${it.message}") }

    private fun encrypt(sender: RtpSender) {
        val f = factory ?: return
        val kp = keyProvider ?: return
        val c = FrameCryptorFactory.createFrameCryptorForRtpSender(f, sender, myId, FrameCryptorAlgorithm.AES_GCM, kp)
        c.setKeyIndex(0)
        c.setEnabled(true)
        c.setObserver { who, state -> if (state != FrameCryptor.FrameCryptionState.OK) Log.w(TAG, "my frames ($who): $state") }
        cryptors[sender.id()]?.dispose()
        cryptors[sender.id()] = c
    }

    private fun decrypt(receiver: RtpReceiver, who: String) {
        val f = factory ?: return
        val kp = keyProvider ?: return
        val c = FrameCryptorFactory.createFrameCryptorForRtpReceiver(f, receiver, who, FrameCryptorAlgorithm.AES_GCM, kp)
        c.setKeyIndex(0)
        c.setEnabled(true)
        c.setObserver { id, state ->
            if (state != FrameCryptor.FrameCryptionState.OK) Log.w(TAG, "frames from ${id.take(10)}: $state")
        }
        cryptors[receiver.id()]?.dispose()
        cryptors[receiver.id()] = c
    }

    private fun makeSdp(p: PeerConnection, offer: Boolean): SessionDescription {
        val done = CountDownLatch(1)
        var out: SessionDescription? = null
        var err: String? = null
        val obs = object : SdpObserver {
            override fun onCreateSuccess(d: SessionDescription?) { out = d; done.countDown() }
            override fun onCreateFailure(e: String?) { err = e; done.countDown() }
            override fun onSetSuccess() {}
            override fun onSetFailure(e: String?) {}
        }
        if (offer) p.createOffer(obs, MediaConstraints()) else p.createAnswer(obs, MediaConstraints())
        if (!done.await(15, TimeUnit.SECONDS)) throw IllegalStateException("timed out making the ${if (offer) "offer" else "answer"}")
        return out ?: throw IllegalStateException(err ?: "no session description")
    }

    /**
     * Answer an offer from the node without waiting on WebRTC. Taking in a new person's video can take
     * seconds on a slow phone (starting a video decoder); that is not a lost connection, so there is no
     * time limit here: only a real refusal starts the meeting connection over. Each step runs on the
     * meeting's thread and stops if this connection has been replaced meanwhile.
     */
    private fun answerOffer(p: PeerConnection, gen: Int, sdp: String) {
        fun current() = gen == generation.get() && pc === p && !over.get()
        fun failed(why: String?) = onWorker {
            if (current()) {
                Log.w(TAG, "renegotiation failed: ${why ?: "unknown"}")
                retry("renegotiation failed")
            }
        }
        if (sdp.isBlank()) return
        val t0 = SystemClock.elapsedRealtime()
        Log.i(TAG, "node offer: ${sdpSummary(sdp)}")
        trackNames.putAll(msidNames(sdp))

        fun sendAnswer(answer: SessionDescription) = onWorker {
            if (!current()) return@onWorker
            val sent = send(JSONObject().put("type", "answer").put("sdp", answer.description))
            Log.i(TAG, "answer ${if (sent) "sent" else "NOT SENT (channel closed)"} after ${SystemClock.elapsedRealtime() - t0} ms: ${sdpSummary(answer.description)}")
        }

        fun setAnswer(answer: SessionDescription) = onWorker {
            if (!current()) return@onWorker
            p.setLocalDescription(object : SdpObserver {
                override fun onCreateSuccess(d: SessionDescription?) {}
                override fun onCreateFailure(e: String?) {}
                override fun onSetFailure(e: String?) = failed(e)
                override fun onSetSuccess() = sendAnswer(answer)
            }, answer)
        }

        fun makeAnswer() = onWorker {
            if (!current()) return@onWorker
            p.createAnswer(object : SdpObserver {
                override fun onSetSuccess() {}
                override fun onSetFailure(e: String?) {}
                override fun onCreateFailure(e: String?) = failed(e)
                override fun onCreateSuccess(answer: SessionDescription?) {
                    if (answer == null) failed("no answer") else setAnswer(answer)
                }
            }, MediaConstraints())
        }

        p.setRemoteDescription(object : SdpObserver {
            override fun onCreateSuccess(d: SessionDescription?) {}
            override fun onCreateFailure(e: String?) {}
            override fun onSetFailure(e: String?) = failed(e)
            override fun onSetSuccess() = makeAnswer()
        }, SessionDescription(SessionDescription.Type.OFFER, sdp))
    }

    /** "audio 111 recvonly | video 96,97 recvonly": enough to see a refused or one-way media line in the log. */
    private fun sdpSummary(sdp: String): String = sdp.split("\nm=").drop(1).joinToString(" | ") { sec ->
        val head = sec.lineSequence().first().trim().split(" ")
        val dir = sec.lineSequence().map { it.trim() }
            .firstOrNull { it in setOf("a=sendrecv", "a=sendonly", "a=recvonly", "a=inactive") }?.removePrefix("a=") ?: "?"
        "${head.getOrNull(0)} port ${head.getOrNull(1)} ${head.drop(3).joinToString(",")} $dir"
    }

    /** mid -> track name, from each media section's "a=msid:<stream> <track>". */
    private fun msidNames(sdp: String): Map<String, String> {
        val out = HashMap<String, String>()
        for (sec in sdp.split("\nm=").drop(1)) {
            var mid: String? = null
            var name: String? = null
            for (raw in sec.lineSequence()) {
                val l = raw.trim()
                if (l.startsWith("a=mid:")) mid = l.removePrefix("a=mid:")
                else if (l.startsWith("a=msid:")) name = l.removePrefix("a=msid:").split(" ").getOrNull(1)
            }
            if (mid != null && name != null) out[mid] = name
        }
        return out
    }

    private fun applySdp(p: PeerConnection, local: Boolean, d: SessionDescription) {
        val done = CountDownLatch(1)
        var err: String? = null
        val obs = object : SdpObserver {
            override fun onCreateSuccess(d: SessionDescription?) {}
            override fun onCreateFailure(e: String?) {}
            override fun onSetSuccess() { done.countDown() }
            override fun onSetFailure(e: String?) { err = e ?: "failed"; done.countDown() }
        }
        if (local) p.setLocalDescription(obs, d) else p.setRemoteDescription(obs, d)
        if (!done.await(15, TimeUnit.SECONDS)) throw IllegalStateException("timed out setting the session")
        err?.let { throw IllegalStateException(it) }
    }

    /** Lost the node (or never reached it): try again, a little later each time. */
    private fun retry(why: String) {
        if (over.get()) return
        attempts++
        if (attempts > MAX_ATTEMPTS) {
            end("Lost the connection to the meeting")
            return
        }
        Log.i(TAG, "reconnecting ($why), try $attempts")
        status.value = MeetStatus.Reconnecting
        val gen = generation.get()
        later(minOf(1000L * attempts, 8000L)) {
            if (gen == generation.get()) runCatching { connect() }.onFailure { retry(it.message ?: "error") }
        }
    }

    /** Run on the meeting's thread; nothing once the meeting has been closed down. */
    private fun onWorker(block: () -> Unit) {
        try {
            worker.execute(Runnable { block() })
        } catch (_: java.util.concurrent.RejectedExecutionException) {
        }
    }

    private fun later(ms: Long, block: () -> Unit) {
        try {
            worker.schedule(Runnable { block() }, ms, TimeUnit.MILLISECONDS)
        } catch (_: java.util.concurrent.RejectedExecutionException) {
        }
    }

    private inner class PcEvents(private val gen: Int, private val gathered: CountDownLatch) : PeerConnection.Observer {
        private fun mine() = gen == generation.get() && !over.get()
        override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
        override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {}
        override fun onIceConnectionReceivingChange(receiving: Boolean) {}
        override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {
            if (s == PeerConnection.IceGatheringState.COMPLETE) gathered.countDown()
        }
        override fun onIceCandidate(c: IceCandidate?) {}
        override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
        override fun onAddStream(s: MediaStream?) {}
        override fun onRemoveStream(s: MediaStream?) {}
        override fun onDataChannel(d: DataChannel?) {}
        override fun onRenegotiationNeeded() {} // the node offers every change; this phone only answers

        override fun onConnectionChange(s: PeerConnection.PeerConnectionState?) {
            if (!mine()) return
            when (s) {
                PeerConnection.PeerConnectionState.CONNECTED -> {
                    attempts = 0
                    if (status.value !is MeetStatus.Ended) status.value = MeetStatus.InMeeting
                }
                PeerConnection.PeerConnectionState.DISCONNECTED -> {
                    // A blip (a lift, Wi-Fi to mobile) often comes back by itself: give it a few seconds.
                    status.value = MeetStatus.Reconnecting
                    later(4000) {
                        if (mine() && pc?.connectionState() != PeerConnection.PeerConnectionState.CONNECTED) retry("disconnected")
                    }
                }
                PeerConnection.PeerConnectionState.FAILED -> onWorker { if (mine()) retry("connection failed") }
                else -> {}
            }
        }

        // Before onAddTrack, for the same track: which mid it came on (the track's name is in the offer by mid).
        override fun onTrack(transceiver: RtpTransceiver?) {
            val t = transceiver ?: return
            runCatching { t.mid?.let { midOf[t.receiver.id()] = it } }
        }

        override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {
            if (receiver == null || !mine()) return
            // The node names each track's stream after its owner's identity.
            val who = streams?.firstOrNull()?.id ?: return
            decrypt(receiver, who)
            val track = receiver.track()
            if (track is VideoTrack) {
                // ...and the track itself "<their name for it>-<their id>": "camera-…" or "share-…"
                val name = midOf.remove(receiver.id())?.let { trackNames[it] }.orEmpty()
                val share = when {
                    name.startsWith("share-") -> true
                    name.startsWith("camera-") -> false
                    // a node that doesn't name them: a second picture from one person is what they present
                    else -> receivers.values.any { it.who == who && !it.share }
                }
                receivers[receiver.id()] = Rx(who, track.id(), share)
                if (share) shares.update { it + (who to track) } else videos.update { it + (who to track) }
            }
        }

        override fun onRemoveTrack(receiver: RtpReceiver?) {
            if (receiver == null || !mine()) return
            cryptors.remove(receiver.id())?.dispose()
            midOf.remove(receiver.id())
            val rx = receivers.remove(receiver.id()) ?: return
            val drop = { m: Map<String, VideoTrack> -> if (m[rx.who]?.id() == rx.track) m - rx.who else m }
            if (rx.share) shares.update(drop) else videos.update(drop)
        }
    }

    private inner class ChannelEvents(private val gen: Int, private val ch: DataChannel) : DataChannel.Observer {
        override fun onBufferedAmountChange(previous: Long) {}
        override fun onStateChange() {
            if (gen == generation.get() && ch.state() == DataChannel.State.OPEN) onWorker {
                sendState()
                if (recorder != null) sayRecording(true) // back after a reconnect: still recording
            }
        }
        override fun onMessage(b: DataChannel.Buffer?) {
            if (b == null || gen != generation.get()) return
            val bytes = ByteArray(b.data.remaining())
            b.data.get(bytes)
            val text = String(bytes, Charsets.UTF_8)
            onWorker { if (gen == generation.get()) handle(text) }
        }
    }

    // ── the data channel ──

    private fun send(v: JSONObject): Boolean {
        val ch = dc ?: return false
        if (ch.state() != DataChannel.State.OPEN) return false
        return ch.send(DataChannel.Buffer(ByteBuffer.wrap(v.toString().toByteArray(Charsets.UTF_8)), false))
    }

    private fun sendState() {
        send(
            JSONObject().put("t", "state").put("mic", mic.value).put("cam", cam.value).put("hand", hand.value)
                .put("share", presenting.value?.kind?.wire ?: ""),
        )
    }

    /** A contact's name as I saved it; otherwise the name in their pass. */
    fun nameOf(id: String, given: String = ""): String = when (id) {
        myId -> "You"
        else -> LiveMe.friends.firstOrNull { it.identityPub == id }?.name
            ?: people.value.firstOrNull { it.id == id }?.name
            ?: given.ifBlank { id.take(8) }
    }

    /** One message from the node on the data channel. */
    private fun handle(text: String) {
        val v = runCatching { JSONObject(text) }.getOrNull() ?: return
        when (v.optString("type")) {
            "offer" -> {
                // Someone's camera or microphone came or went: the node offers the change, I answer.
                val p = pc ?: return
                answerOffer(p, generation.get(), v.optString("sdp"))
                return
            }
        }
        val from = v.optString("from")
        when (v.optString("t")) {
            "roster" -> {
                v.optString("me").takeIf { it.length == 64 }?.let { myId = it }
                val arr = v.optJSONArray("people") ?: return
                val list = (0 until arr.length()).mapNotNull { i ->
                    val o = arr.optJSONObject(i) ?: return@mapNotNull null
                    val id = o.optString("id")
                    MeetPerson(
                        id, LiveMe.friends.firstOrNull { it.identityPub == id }?.name ?: o.optString("name").ifBlank { id.take(8) },
                        o.optBoolean("host"), o.optBoolean("mic", true), o.optBoolean("cam", true), o.optBoolean("hand"),
                        me = id == myId,
                        share = o.optString("share").takeIf { MeetShareKind.of(it) != null }.orEmpty(),
                    )
                }
                val before = people.value.map { it.id }.toSet()
                people.value = list
                list.firstOrNull { it.host }?.let { hostId = it.id }
                if (status.value !is MeetStatus.Ended) status.value = MeetStatus.InMeeting
                if (isCall) callRoster(list)
                // someone new while I record: they're told too
                if (recorder != null && list.any { it.id !in before }) sayRecording(true)
                // whoever was recording has gone
                if (recorderId != null && list.none { it.id == recorderId }) {
                    recorderId = null
                    recordedBy.value = null
                }
            }
            "speaker" -> speaker.value = v.optString("id").takeIf { it.length == 64 }
            "react" -> {
                val e = v.optString("e")
                if (from.isNotEmpty() && e.isNotEmpty() && e.length <= 32) {
                    reactions.update { it + (from to MeetReaction(e, SystemClock.elapsedRealtime())) }
                }
            }
            "chat" -> {
                if (from.isEmpty()) return
                val o = openJson(v.optString("c")) ?: return
                // A call's other end hung up ({"bye": 1} under the meeting key; old apps drop it).
                if (o.has("bye")) {
                    if (isCall && from != myId) end("Call ended")
                    return
                }
                // The host recording the meeting (MeetRecord.kt): {"rec": 1} / {"rec": 0}, under the
                // meeting key like the mute below; it counts only from the host. Older apps drop it.
                if (o.has("rec")) {
                    val byHost = people.value.any { it.id == from && it.host }
                    if (byHost && from != myId) {
                        val on = o.optInt("rec") == 1
                        val was = recordedBy.value
                        recorderId = if (on) from else null
                        recordedBy.value = if (on) nameOf(from) else null
                        if (on && was == null) notice.value = "${nameOf(from)} is recording this meeting"
                        if (!on && was != null) notice.value = "${nameOf(from)} stopped recording"
                    }
                    return
                }
                // The host muting one person. The node has no such command, so it travels as a
                // chat message under the meeting key; it counts only from the host, by the node's
                // own word for who sent it ("from", from their verified pass). Older apps see an
                // empty message and drop it.
                val target = o.optString("mute")
                if (target.isNotEmpty()) {
                    val byHost = people.value.any { it.id == from && it.host }
                    if (byHost && target == myId) {
                        setMic(false)
                        notice.value = "${nameOf(from)} muted you"
                    }
                    return
                }
                // A photo, video or file: its pieces come from the relays (MeetFiles.kt).
                o.optJSONObject("f")?.let { fj ->
                    val f = MeetFile.fromJson(fj) ?: return
                    val cap = o.optString("cap").take(MEET_CHAT_MAX).trim()
                    val n = chatSeq.incrementAndGet()
                    chat.update {
                        (it + MeetChat(n, from, nameOf(from), cap.ifBlank { f.label() }, false, System.currentTimeMillis(), file = f, progress = 0f))
                            .takeLast(200)
                    }
                    unread.update { it + 1 }
                    fetchFile(n, from, f, cap)
                    return
                }
                val words = o.optString("x").take(MEET_CHAT_MAX).takeIf { it.isNotBlank() } ?: return
                chat.update { (it + MeetChat(chatSeq.incrementAndGet(), from, nameOf(from), words, false, System.currentTimeMillis())).takeLast(200) }
                unread.update { it + 1 }
            }
            "please_mute" -> {
                setMic(false)
                notice.value = "${v.optString("by").ifBlank { "The host" }} muted everyone"
            }
            "removed" -> end("${v.optString("by").ifBlank { "The host" }} removed you from the meeting")
            "ended" -> end(if (isCall) "Call ended" else "${v.optString("by").ifBlank { "The host" }} ended the meeting")
        }
    }

    // ── chat (encrypted with the meeting key; the node relays it unopened) ──

    private val chatKey: SecretKeySpec by lazy {
        val d = MessageDigest.getInstance("SHA-256")
        d.update("DSCP-2/meet-chat".toByteArray(Charsets.UTF_8))
        d.update(unhex(key))
        SecretKeySpec(d.digest(), "AES")
    }

    /** A chat message ({"x": text}) or a host's control ({"mute": id}), under the meeting key. */
    private fun sealJson(o: JSONObject): String {
        val n = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, chatKey, GCMParameterSpec(128, n))
        c.updateAAD(unhex(room))
        val ct = c.doFinal(o.toString().toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(n + ct, Base64.NO_WRAP)
    }

    private fun seal(text: String): String = sealJson(JSONObject().put("x", text))

    private fun openJson(sealed: String): JSONObject? = runCatching {
        val b = Base64.decode(sealed, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, chatKey, GCMParameterSpec(128, b, 0, 12))
        c.updateAAD(unhex(room))
        JSONObject(String(c.doFinal(b, 12, b.size - 12), Charsets.UTF_8))
    }.getOrNull()

    // ── what I can do ──

    fun setMic(on: Boolean) = onWorker {
        val t = audioTrack
        if (t == null) {
            mic.value = false
            return@onWorker
        }
        t.setEnabled(on)
        mic.value = on
        sendState()
    }

    fun setCam(on: Boolean) = onWorker {
        val t = videoTrack ?: return@onWorker
        val cap = capturer ?: return@onWorker
        if (on == cam.value) return@onWorker
        if (on) {
            runCatching { cap.startCapture(CAPTURE_W, CAPTURE_H, CAPTURE_FPS) }
            t.setEnabled(true)
            // a voice call turned to video: off the earpiece, as the phone is now held away
            if (isCall && !speakerOn.value) speakerNow(true)
        } else {
            t.setEnabled(false)
            runCatching { cap.stopCapture() } // the camera light goes off too
        }
        cam.value = on
        sendState()
    }

    /** The loudspeaker on or off (the earpiece). */
    fun setSpeaker(on: Boolean) = onWorker { speakerNow(on) }

    private fun speakerNow(on: Boolean) {
        val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        @Suppress("DEPRECATION")
        runCatching { am.isSpeakerphoneOn = on }
        speakerOn.value = on
    }

    /**
     * A call: hang up, for both ends. The other phone hears "bye" (and, if I rang, the node ends
     * the room and their ring stops). [reason] is what my screen says for a moment after.
     */
    fun hangUp(reason: String? = "Call ended") = onWorker {
        if (over.get()) return@onWorker
        send(JSONObject().put("t", "chat").put("c", sealJson(JSONObject().put("bye", 1))))
        if (isHost) {
            send(JSONObject().put("t", "end"))
            val all = invited.toList()
            Thread({ sendMeetInvites(all, room, "", meta(ended = true)) }, "meet-ended").start()
        }
        later(300) { end(reason) }
    }

    /** The host's signed end notice came by the relays (MeetInvites): over, if [from] hosts it. */
    fun endedByHost(from: String) = onWorker {
        if (over.get() || from.isEmpty() || from != hostId) return@onWorker
        end(if (isCall) "Call ended" else "${nameOf(from)} ended the meeting")
    }

    /** A call I made: they declined, or they're on another call (their phone said so). */
    fun declined(re: String) {
        if (!isCall || !isHost || connectedAt.value != null) return
        callOutcome = if (re == "busy") "busy" else "declined"
        hangUp(if (re == "busy") "On another call" else "Declined")
    }

    /** A call: the other person came in, or went (hung up without a word, or lost for good). */
    private fun callRoster(list: List<MeetPerson>) {
        if (list.any { !it.me }) {
            aloneSince = 0L
            if (connectedAt.value == null) {
                connectedAt.value = SystemClock.elapsedRealtime()
                ringingThere.value = false
                Calls.connected(this)
            }
        } else if (connectedAt.value != null && aloneSince == 0L) {
            val since = SystemClock.elapsedRealtime()
            aloneSince = since
            later(CALL_ALONE_MS) { if (aloneSince == since && !over.get()) hangUp("Call ended") }
        }
    }

    fun flipCamera() {
        val cap = capturer as? CameraVideoCapturer ?: return
        cap.switchCamera(object : CameraVideoCapturer.CameraSwitchHandler {
            override fun onCameraSwitchDone(front: Boolean) { frontCamera.value = front }
            override fun onCameraSwitchError(e: String?) { Log.w(TAG, "camera switch: $e") }
        })
    }

    fun setHand(up: Boolean) = onWorker {
        hand.value = up
        sendState()
    }

    fun react(emoji: String) = onWorker {
        reactions.update { it + (myId to MeetReaction(emoji, SystemClock.elapsedRealtime())) }
        send(JSONObject().put("t", "react").put("e", emoji))
    }

    /** Say something in the meeting chat. Null when it went, else why not. */
    fun say(text: String): String? {
        val t = text.trim().take(MEET_CHAT_MAX)
        if (t.isEmpty()) return null
        if (dc?.state() != DataChannel.State.OPEN) return "Not connected yet"
        onWorker {
            if (send(JSONObject().put("t", "chat").put("c", seal(t)))) {
                chat.update { (it + MeetChat(chatSeq.incrementAndGet(), myId, "You", t, true, System.currentTimeMillis())).takeLast(200) }
            } else {
                notice.value = "Your message didn't go: not connected"
            }
        }
        return null
    }

    fun chatSeen() {
        unread.value = 0
    }

    // ── photos, videos and files in the chat (MeetFiles.kt) ──

    /** The key the meeting's files are sealed under (made from the meeting key). */
    private val fileKey: String by lazy { meetFileKey(key) }

    /** The group's folder this meeting's files and recordings go in (RoomFiles.kt), or "". */
    private val roomKey: String = RoomFiles.keyOf(group)

    /** A file sent or received in this meeting, into the group's folder. */
    private fun keepForRoom(id: String, path: String, f: MeetFile, caption: String, by: String) {
        if (roomKey.isEmpty()) return
        val media = f.isImage || f.isVideo
        RoomFiles.add(
            app, roomKey,
            ChatFile(
                id = "meet-$room-$id", path = path, mime = f.mime, name = if (media) caption.ifBlank { f.name } else f.name,
                size = f.size, ts = System.currentTimeMillis(), by = by, asFile = !media,
            ),
        )
    }

    // ── what the host presents, on everyone's phone too (MeetDeck.kt) ──

    /** The host: the document goes up, then where it is. */
    private val deckOut: DeckOut? = if (isHost) DeckOut(app, room, key, fileKey) else null
    /** Who hosts (kept through a reconnect's roster without them). */
    @Volatile private var lastHost: String? = null
    /** The others: the host's document on this phone. */
    private val deckIn: DeckIn? = if (isHost) null else DeckIn(
        app, room, key, fileKey,
        hostId = { people.value.firstOrNull { it.host && !it.me }?.id?.also { lastHost = it } ?: lastHost },
        wanted = { people.value.any { it.host && !it.me && (it.share == MeetShareKind.DOC.wire || it.share == MeetShareKind.PHOTO.wire) } },
        view = deckView, fast = deckFast,
    )

    /** A quick note from my drawing (a bit of a line, a letter): to everyone's phone at once. */
    fun inkFast(payload: String) {
        deckOut?.fast(payload)
    }

    private fun updateChat(n: Long, change: (MeetChat) -> MeetChat) =
        chat.update { list -> list.map { if (it.n == n) change(it) else it } }

    /**
     * Send a photo, video or file to everyone, with [caption] if one was typed. It shows in the
     * chat at once and fills in as it goes. [dropSource]: a file of mine to delete once copied in
     * (the camera's capture).
     */
    fun sendFile(
        uri: Uri, caption: String = "", fullSize: Boolean = false,
        nameHint: String = "", mimeHint: String = "", dropSource: java.io.File? = null,
    ) {
        Thread({
            val prep = prepareMeetFile(app, uri, room, fullSize, nameHint, mimeHint)
            dropSource?.delete()
            val out = prep.getOrElse {
                notice.value = it.message ?: "Couldn't send that"
                return@Thread
            }
            val cap = caption.trim().take(MEET_CHAT_MAX)
            val local = out.meta(emptyList())
            val n = chatSeq.incrementAndGet()
            chat.update {
                (it + MeetChat(n, myId, "You", cap.ifBlank { local.label() }, true, System.currentTimeMillis(), file = local, path = out.file.path, progress = 0f))
                    .takeLast(200)
            }
            val pieces = sealAndUploadMeetFile(out.file, room, LiveMe.identitySeed, fileKey) { p -> updateChat(n) { it.copy(progress = p * 0.97f) } }
            if (pieces == null) {
                updateChat(n) { it.copy(failed = true) }
                notice.value = "${local.label()} didn't go: couldn't reach the server"
                return@Thread
            }
            val meta = out.meta(pieces)
            onWorker {
                // "x" is for older apps, which show only text
                fun body(m: MeetFile) = sealJson(
                    JSONObject().put("x", listOf(m.label(), cap.take(200)).filter { it.isNotBlank() }.joinToString(" · "))
                        .put("cap", cap).put("f", m.toJson()),
                )
                var c = body(meta)
                if (c.length > MEET_CHAT_WIRE_MAX) c = body(meta.copy(thumb = "")) // the node's limit: drop the little picture
                val ok = c.length <= MEET_CHAT_WIRE_MAX && send(JSONObject().put("t", "chat").put("c", c))
                updateChat(n) { it.copy(file = meta, progress = 1f, failed = !ok) }
                if (!ok) notice.value = "${meta.label()} didn't go: not connected"
                else keepForRoom("out-$n", out.file.path, meta, cap, "You")
            }
        }, "meet-file-out").start()
    }

    /** Fetch and open someone's file, showing how far it is. */
    private fun fetchFile(n: Long, from: String, f: MeetFile, caption: String) {
        Thread({
            val out = java.io.File(meetFileDir(app, room), "in-$n-${f.name}")
            val ok = fetchMeetFile(f, room, from, fileKey, out) { p -> updateChat(n) { it.copy(progress = p * 0.99f) } }
            updateChat(n) { if (ok) it.copy(path = out.path, progress = 1f) else it.copy(failed = true) }
            if (ok) keepForRoom("in-$n", out.path, f, caption, nameOf(from))
            if (!ok) Log.w(TAG, "a meeting file didn't come (${f.pieces.size} pieces)")
        }, "meet-file-in").start()
    }

    // ── presenting (the host): a photo, a video, a document or the screen, to everyone ──

    /** Present a photo from the phone. */
    fun presentPhoto(uri: Uri) = onWorker {
        if (!isHost || over.get()) return@onWorker
        val b = meetLoadPhoto(app, uri, SHARE_PHOTO_SIDE)
        if (b == null) {
            notice.value = "That photo couldn't be opened"
            return@onWorker
        }
        val st = MeetStillFrames()
        st.show(b)
        if (startShare(st, null, SHARE_INK_FPS)) {
            stills = st
            deckOut?.start("image", pickedName(app, uri), "image/jpeg", 1) { f ->
                f.outputStream().use { o -> b.compress(Bitmap.CompressFormat.JPEG, 90, o) }
            }
            inkOn(st, b, 0) // kept: the host may draw on it
            setPresenting(MeetPresenting(MeetShareKind.PHOTO, pickedName(app, uri)))
        }
    }

    /** Present a document (a PDF), from its first page. */
    fun presentDoc(uri: Uri) = onWorker {
        if (!isHost || over.get()) return@onWorker
        val d = runCatching { MeetDoc(app, uri) }.getOrElse {
            notice.value = "That document couldn't be opened: ${it.message}"
            return@onWorker
        }
        if (d.pages == 0) {
            d.close()
            notice.value = "That document has no pages"
            return@onWorker
        }
        val st = MeetStillFrames()
        val first = runCatching { d.render(0) }.getOrNull()
        if (first == null) {
            d.close()
            notice.value = "That document couldn't be shown"
            return@onWorker
        }
        st.show(first)
        if (startShare(st, null, SHARE_INK_FPS)) {
            stills = st
            doc = d
            deckOut?.start("pdf", pickedName(app, uri), "application/pdf", d.pages) { f -> copyAtMost(uri, f, MEET_FILE_MAX_BYTES + 1) }
            inkOn(st, first, 0)
            setPresenting(MeetPresenting(MeetShareKind.DOC, pickedName(app, uri), page = 0, pages = d.pages))
        } else {
            d.close()
        }
    }

    /** A document: the next page (+1) or the one before (-1). */
    fun turnPage(by: Int) = onWorker {
        val d = doc ?: return@onWorker
        val st = stills ?: return@onWorker
        val now = presenting.value ?: return@onWorker
        val to = (now.page + by).coerceIn(0, d.pages - 1)
        if (to == now.page) return@onWorker
        val b = runCatching { d.render(to) }.getOrNull() ?: return@onWorker
        inkOn(st, b, to) // with what was drawn on that page before
        presenting.value = now.copy(page = to)
    }

    // ── drawing on what I present (the host's Draw, owner 12-06) ──
    //
    // The host draws on a photo or a document page with the whiteboard's tools (LiveBoard.kt). The
    // drawing goes onto the picture itself, so everyone gets it in the presented video, live, as it
    // is drawn: nothing new on the wire, the node or other phones (older apps see it too). Each page
    // keeps its own drawing while the document is up; stopping presenting drops them all.

    /** Worker: present this clean picture (page [page]), with what was drawn on it. */
    private fun inkOn(st: MeetStillFrames, b: Bitmap, page: Int) {
        val p = synchronized(inkLock) {
            inkStills = st
            inkClean = b
            inkId = "$inkSerial-$page"
            MeetInkPage(inkId, b.asImageBitmap(), b.width.toFloat() / b.height)
        }
        inkPage.value = p
        deckOut?.page(p.id, page)
        paintInk()
    }

    /** Copy what [uri] holds into [to], at most [limit] bytes (more means too big to send). */
    private fun copyAtMost(uri: Uri, to: java.io.File, limit: Long): Boolean =
        app.contentResolver.openInputStream(uri)?.use { i ->
            to.outputStream().use { o ->
                val buf = ByteArray(64 * 1024)
                var total = 0L
                while (total < limit) {
                    val n = i.read(buf)
                    if (n < 0) break
                    o.write(buf, 0, n)
                    total += n
                }
            }
            true
        } ?: false

    /** The host drew on page [id] (from the editor): everyone sees it a moment later. */
    fun drawInk(id: String, items: List<BoardItem>) {
        synchronized(inkLock) {
            if (id != inkId || inkStills == null) return
            inkPages[id] = items
        }
        deckOut?.ink(id, items)
        paintInk()
    }

    /** What's drawn on page [id] so far (for the editor, when it opens). */
    fun inkItems(id: String): List<BoardItem> = synchronized(inkLock) { inkPages[id].orEmpty() }

    /** Make the picture with the drawing on it and send it; the newest drawing only, one at a time. */
    private fun paintInk() {
        synchronized(inkLock) {
            if (inkQueued) return
            inkQueued = true
        }
        runCatching {
            inkWorker.execute {
                val (st, clean, items) = synchronized(inkLock) {
                    inkQueued = false
                    Triple(inkStills, inkClean, inkPages[inkId].orEmpty())
                }
                if (st == null || clean == null) return@execute
                if (items.isEmpty()) {
                    st.show(clean)
                    return@execute
                }
                try {
                    // one picture, drawn over again each time (show() copies it out before returning)
                    val out = inkOut?.takeIf { it.width == clean.width && it.height == clean.height }
                        ?: Bitmap.createBitmap(clean.width, clean.height, Bitmap.Config.ARGB_8888).also { inkOut = it }
                    out.eraseColor(android.graphics.Color.BLACK)
                    android.graphics.Canvas(out).drawBitmap(clean, 0f, 0f, null)
                    val tm = inkText ?: TextMeasurer(createFontFamilyResolver(app), Density(1f), LayoutDirection.Ltr).also { inkText = it }
                    drawBoardOnto(out, items, tm)
                    st.show(out)
                } catch (e: Exception) {
                    Log.w(TAG, "drawing not sent: ${e.message}")
                }
            }
        }
    }

    private fun inkOff() {
        synchronized(inkLock) {
            inkStills = null
            inkClean = null // not recycled: the screen may still be drawing it
            inkId = ""
            inkSerial += 1
            inkPages.clear()
        }
        inkPage.value = null
        deckOut?.stop()
        runCatching { inkWorker.execute { inkOut = null } } // its picture goes too
    }

    /** Present a video from the phone (it plays here; its pictures go to everyone). */
    fun presentVideo(uri: Uri) = onWorker {
        if (!isHost || over.get()) return@onWorker
        val helper = SurfaceTextureHelper.create("meet-share-video", MeetRtc.egl.eglBaseContext)
        lateinit var cap: MeetVideoFile
        cap = MeetVideoFile(app, uri) { why ->
            onWorker {
                if (shareCapturer === cap) {
                    stopShareCapture()
                    setPresenting(null)
                    notice.value = "The video stopped: $why"
                }
            }
        }
        // a video can be any size: scaled to at most 1280 x 720's worth (either way up, never cropped)
        if (startShare(cap, helper, SHARE_FPS, maxPixels = 1280 * 720)) setPresenting(MeetPresenting(MeetShareKind.VIDEO, pickedName(app, uri)))
        else runCatching { helper.dispose() }
    }

    /** A video: pause it or play on. */
    fun playVideo(on: Boolean) = onWorker {
        val cap = shareCapturer as? MeetVideoFile ?: return@onWorker
        val now = presenting.value ?: return@onWorker
        cap.setPlaying(on)
        presenting.value = now.copy(playing = on)
    }

    /**
     * Android just let me share the screen (the screen asked): the meeting's service takes it from
     * here, since Android 14 hands the screen out only to a service running as a screen sharer.
     */
    fun askedForScreen(grant: Intent) {
        if (!isHost) return
        screenGrant = grant
        MeetService.start(app)
    }

    fun hasScreenGrant() = screenGrant != null
    fun takeScreenGrant(): Intent? = screenGrant.also { screenGrant = null }

    /** From [MeetService], running as a screen sharer now: share the screen. */
    fun presentScreen(grant: Intent) = onWorker {
        if (!isHost || over.get()) return@onWorker
        lateinit var cap: ScreenCapturerAndroid
        cap = ScreenCapturerAndroid(grant, object : MediaProjection.Callback() {
            // stopped from Android's own "stop sharing" (or by me): the stage goes
            override fun onStop() = onWorker {
                if (shareCapturer === cap) {
                    stopShareCapture()
                    setPresenting(null)
                }
            }
        })
        val dm = app.resources.displayMetrics
        val s = minOf(1f, SCREEN_SIDE.toFloat() / maxOf(dm.widthPixels, dm.heightPixels))
        val w = (dm.widthPixels * s).toInt() and 15.inv()
        val h = (dm.heightPixels * s).toInt() and 15.inv()
        val helper = SurfaceTextureHelper.create("meet-share-screen", MeetRtc.egl.eglBaseContext)
        if (startShare(cap, helper, SCREEN_FPS, w, h)) setPresenting(MeetPresenting(MeetShareKind.SCREEN, "Screen"))
        else runCatching { helper.dispose() }
    }

    /** Stop presenting: the stage goes from everyone's screen. */
    fun stopPresenting() = onWorker {
        stopShareCapture()
        setPresenting(null)
    }

    /** Swap in what I present (stopping what was before). False, with a notice, if it didn't start. */
    private fun startShare(
        cap: VideoCapturer, helper: SurfaceTextureHelper?, fps: Int, w: Int = 1280, h: Int = 720, maxPixels: Int? = null,
    ): Boolean {
        val src = shareSource ?: return false
        stopShareCapture()
        // never cropped to a shape; scaled down only to `maxPixels` (stills and the screen come sized already)
        src.adaptOutputFormat(VideoSource.AspectRatio.UNDEFINED, maxPixels, VideoSource.AspectRatio.UNDEFINED, maxPixels, fps)
        return try {
            cap.initialize(helper, app, src.capturerObserver)
            cap.startCapture(w, h, fps)
            shareCapturer = cap
            shareTextures = helper
            shareTrack?.setEnabled(true)
            true
        } catch (e: Exception) {
            Log.w(TAG, "presenting didn't start", e)
            runCatching { cap.dispose() }
            notice.value = "Couldn't present that: ${e.message ?: "unknown error"}"
            false
        }
    }

    private fun stopShareCapture() {
        val cap = shareCapturer
        shareCapturer = null
        runCatching { cap?.stopCapture() }
        runCatching { cap?.dispose() }
        runCatching { shareTextures?.dispose() }
        shareTextures = null
        stills = null
        doc?.close()
        doc = null
        inkOff()
    }

    private fun setPresenting(p: MeetPresenting?) {
        presenting.value = p
        localShare.value = if (p != null) shareTrack else null
        Log.i(TAG, if (p == null) "not presenting" else "presenting ${p.kind.wire}")
        sendState()
    }

    /** Invite more people (anyone in the meeting may: they hold the key). */
    fun invite(friends: List<LiveFriend>) {
        val fresh = friends.filter { f -> invited.none { it.identityPub == f.identityPub } }
        if (fresh.isEmpty()) return
        invited.addAll(fresh)
        sendMeetInvites(fresh, room, key, meta())
        Log.i(TAG, "invited ${fresh.joinToString { it.name }} to ${room.take(10)}")
    }

    // "g": a group's meeting, as a hash of the group and this room (Live.kt liveGroupTag): the
    // invitees who are in the group see it on the group's tab; the group isn't named.
    private fun meta(ended: Boolean = false): String =
        JSONObject().put("kind", "meet").put("title", title).put("name", LiveMe.name.take(48))
            .put("started", startedAt / 1000).apply {
                if (ended) put("ended", true)
                if (group.isNotEmpty()) put("g", liveGroupTag(group, room))
                if (isCall) put("call", call)
            }.toString()

    /** Host: out of this meeting, and they can't come back into it. */
    fun remove(id: String) = onWorker { if (isHost) send(JSONObject().put("t", "remove").put("id", id)) }

    /** Host: mute everyone else (they can unmute themselves again). */
    fun muteAll() = onWorker {
        if (isHost && send(JSONObject().put("t", "mute_all"))) notice.value = "Everyone else is muted"
    }

    /** Host: mute one person (a control under the meeting key, see "chat" in [handle]). */
    fun mute(id: String) = onWorker {
        if (!isHost || id == myId) return@onWorker
        if (send(JSONObject().put("t", "chat").put("c", sealJson(JSONObject().put("mute", id))))) {
            notice.value = "${nameOf(id)} is muted"
        }
    }

    // ── recording (the host; MeetRecord.kt) ──

    /** Host: record the meeting on this phone. Everyone in it is told while it records. */
    fun startRecording() = onWorker {
        if (!isHost || recorder != null || over.get()) return@onWorker
        // a group's meeting is named after the group ("board room 2026-12-16 22.18.22")
        val name = group.takeIf { it.isNotEmpty() }?.let { runCatching { GroupStore(app).get(it)?.name }.getOrNull() } ?: title
        val r = MeetRecorder(app, MeetRecordings.newFile(app, name))
        val why = r.begin { trouble -> onWorker { if (recorder === r) stopRecordingNow(trouble) } }
        if (why != null) {
            notice.value = why
            return@onWorker
        }
        recorder = r
        recording.value = r.startedAt
        r.show(recScene())
        sayRecording(true)
        notice.value = "Recording. Everyone in the meeting can see that."
        later(REC_SCENE_MS) { recTick(r) }
    }

    /** Host: stop recording; the finished file waits for Save / Share / Delete (MeetRecordings). */
    fun stopRecording() = onWorker { stopRecordingNow(null) }

    private fun stopRecordingNow(why: String?) {
        val r = recorder ?: return
        recorder = null
        recording.value = null
        sayRecording(false)
        r.letGo()
        r.stop { file ->
            // into the group's folder at once (still there after Save to phone; gone if deleted)
            if (file != null && roomKey.isNotEmpty()) {
                RoomFiles.add(
                    app, roomKey,
                    ChatFile(
                        id = "rec-${file.name}", path = file.path, mime = "video/mp4", name = file.nameWithoutExtension,
                        size = file.length(), ts = System.currentTimeMillis(), by = "You", asFile = false, rec = true,
                    ),
                )
            }
            MeetRecordings.scan(app)
            when {
                file == null -> notice.value = why ?: "The recording couldn't be saved"
                why != null -> notice.value = why
            }
        }
    }

    /** Who and what the recording shows, a few times a second (the meeting's thread). */
    private fun recTick(r: MeetRecorder) {
        if (recorder !== r) return
        r.show(recScene())
        later(REC_SCENE_MS) { recTick(r) }
    }

    /** As the meeting's screen lays it out (MeetScreens.kt MeetFull): what is presented, then others, then me. */
    private fun recScene(): RecScene {
        val all = people.value
        val me = all.firstOrNull { it.me } ?: MeetPerson(myId, LiveMe.name, isHost, mic.value, cam.value, hand.value, me = true)
        val others = all.filter { !it.me }
        val presenter = if (presenting.value != null) me else others.firstOrNull { it.share.isNotEmpty() }
        val stageTrack = if (presenting.value != null) localShare.value else presenter?.let { shares.value[it.id] }
        val myName = LiveMe.name.ifBlank { me.name }
        fun tile(p: MeetPerson) =
            if (p.me) RecTile(p.id, myName, localVideo.value.takeIf { cam.value }, hand.value)
            else RecTile(p.id, p.name, videos.value[p.id].takeIf { p.cam }, p.hand)
        return RecScene(
            tiles = (others + me).map(::tile),
            stage = presenter?.let { RecTile("stage", "${if (it.me) myName else it.name} is presenting", stageTrack, false) },
            pip = presenter == null && others.size == 1,
        )
    }

    /** Tell everyone the meeting is (no longer) being recorded: a control under the meeting key, as [mute]. */
    private fun sayRecording(on: Boolean) {
        send(JSONObject().put("t", "chat").put("c", sealJson(JSONObject().put("rec", if (on) 1 else 0))))
    }

    /** Leave; the host can end the meeting for everyone instead. */
    fun leave(endForAll: Boolean = false) {
        if (endForAll && isHost) {
            onWorker {
                send(JSONObject().put("t", "end"))
                val all = invited.toList()
                Thread({ sendMeetInvites(all, room, "", meta(ended = true)) }, "meet-ended").start()
            }
        }
        // a moment for "end" to leave before the connection closes
        later(if (endForAll) 400L else 0L) { end(null) }
    }

    /** Over for me (left, removed, ended, or lost). The screen shows why, then closes it. */
    fun end(reason: String?) {
        if (!over.compareAndSet(false, true)) return
        Log.i(TAG, "${if (isCall) "call" else "meeting"} ${room.take(10)} over for me: ${reason ?: "left"}")
        if (isCall) Calls.ended(this)
        status.value = MeetStatus.Ended(reason)
        MeetService.stop(app)
        // a recording ends with the meeting, before its videos close; the file then waits for Save / Share / Delete
        onWorker { stopRecordingNow(null) }
        // The screen lets go of the video first; then everything is closed.
        later(500) { teardown() }
        if (reason == null) MeetHost.close(this)
    }

    private fun dropConnection() {
        // off the videos before they're closed (the recording keeps going, and takes the new ones)
        recorder?.letGo()
        videos.value = emptyMap()
        shares.value = emptyMap()
        receivers.clear()
        midOf.clear()
        trackNames.clear()
        for (c in cryptors.values) runCatching { c.dispose() }
        cryptors.clear()
        dc?.let { runCatching { it.unregisterObserver(); it.close(); it.dispose() } }
        dc = null
        pc?.let { runCatching { it.close(); it.dispose() } }
        pc = null
    }

    private fun teardown() {
        generation.incrementAndGet()
        dropConnection()
        stopShareCapture()
        presenting.value = null
        localShare.value = null
        runCatching { shareTrack?.dispose() }
        runCatching { shareSource?.dispose() }
        shareTrack = null; shareSource = null
        runCatching { capturer?.stopCapture() }
        runCatching { capturer?.dispose() }
        capturer = null
        localVideo.value = null
        runCatching { videoTrack?.dispose() }
        runCatching { videoSource?.dispose() }
        runCatching { textures?.dispose() }
        runCatching { audioTrack?.dispose() }
        runCatching { audioSource?.dispose() }
        videoTrack = null; videoSource = null; textures = null; audioTrack = null; audioSource = null
        runCatching { keyProvider?.dispose() }
        keyProvider = null
        runCatching { factory?.dispose() }
        factory = null
        val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        runCatching {
            am.mode = audioModeBefore
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = speakerBefore
        }
        inkWorker.shutdown()
        deckOut?.close()
        deckIn?.close()
        worker.shutdown()
    }

    private companion object {
        const val CAPTURE_W = 960
        const val CAPTURE_H = 540
        const val CAPTURE_FPS = 24
        const val VIDEO_MAX_BPS = 700_000
        /** What the host presents: one track, so it can have more than a camera. */
        const val SHARE_MAX_BPS = 1_500_000
        const val SHARE_FPS = 24
        const val SCREEN_FPS = 15
        /** The long side of a shared screen. */
        const val SCREEN_SIDE = 1280
        const val MAX_ATTEMPTS = 8
        /** A call: the other person gone this long (after the node's own grace) ends it. */
        const val CALL_ALONE_MS = 2500L
        /** How often a recording is told who and what to show. */
        const val REC_SCENE_MS = 300L
    }
}

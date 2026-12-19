package com.denvion.splitseal

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/*
 Status ("presence", owner 2026-12-19, from a work chat's chat list): a small badge on each
 person's picture, as in a work chat.

   Set by the app   Available (the app is open), Away (not touched for 5 minutes, or just left
                    it), In a call (a call, a meeting, or my live), Offline (closed a while ago)
   Picked by me     Busy, Do not disturb (message alerts make no sound; calls still ring),
                    Be right back, Appear away, Out of office, Appear offline: tap my own picture
                    on Chats. Kept until I change it, even with the phone off.

 How: my phone signs a status card (seal-core presence.rs) and posts it to every relay
 (POST /presence), which keeps each person's newest card under a tag made from their identity
 key. A card the app chose is kept 5 minutes and signed again every minute while the app is on
 screen (or a call is on), so a closed app shows Offline within ~2.5 minutes; a picked one is kept
 a week and signed again every 6 hours while the app runs. Every phone asks the nearest relay for
 the cards of its contacts and group members every 15 s while the app is on screen
 (POST /presence/get, one request) and checks each signature. Only someone with my identity key
 (my code, or a group with me in it) can ask for mine; the relays can read a status (signed, not
 sealed). "Share my status" off (Settings) posts one Offline card and stops. Someone whose app is
 older shows no badge at all (no card), not Offline.
*/

internal const val ST_AVAILABLE = "available"
internal const val ST_AWAY = "away"
internal const val ST_BRB = "brb"
internal const val ST_BUSY = "busy"
internal const val ST_DND = "dnd"
internal const val ST_CALL = "call"
internal const val ST_OOO = "ooo"
internal const val ST_OFFLINE = "offline"

/** What I can pick, in the menu's order. Available = back to what the app sets. */
internal val PICKABLE = listOf(ST_AVAILABLE, ST_BUSY, ST_DND, ST_BRB, ST_AWAY, ST_OOO, ST_OFFLINE)

/** How long the relays keep a card the app chose, and one I picked. */
private const val AUTO_KEEP_S = 300
private const val PICKED_KEEP_S = 7 * 24 * 3600
/** A card the app chose, older than this, means the app has closed: Offline. */
private const val AUTO_STALE_S = 150L
private const val HEARTBEAT_MS = 60_000L
private const val PICKED_REPOST_MS = 6 * 3600_000L
private const val IDLE_AWAY_MS = 5 * 60_000L
private const val POLL_MS = 15_000L
/** A /presence/get asks for this many people at most (the relay's limit). */
private const val MAX_ASKED = 300

/** A status in words; `picked`: as the menu says it ("Appear away"). "" for a word this app doesn't know. */
internal fun statusLabel(s: String, picked: Boolean = false): String = when (s) {
    ST_AVAILABLE -> "Available"
    ST_AWAY -> if (picked) "Appear away" else "Away"
    ST_BRB -> "Be right back"
    ST_BUSY -> "Busy"
    ST_DND -> "Do not disturb"
    ST_CALL -> "In a call"
    ST_OOO -> "Out of office"
    ST_OFFLINE -> if (picked) "Appear offline" else "Offline"
    else -> ""
}

/** The badge's colour. */
internal fun statusColor(s: String): Color = when (s) {
    ST_AVAILABLE -> Color(0xFF13A10E)
    ST_AWAY, ST_BRB -> Color(0xFFF2A100)
    ST_BUSY, ST_DND, ST_CALL -> Color(0xFFD13438)
    ST_OOO -> Color(0xFFB4009E)
    else -> Color(0xFF8A8F98)
}

/** A status in words, coloured dark enough to read on white. */
internal fun statusTextColor(s: String): Color = when (s) {
    ST_AWAY, ST_BRB -> Color(0xFFB7791F)
    ST_OFFLINE -> Sub
    else -> statusColor(s)
}

/** Someone's newest checked card. */
internal data class PeerStatus(val status: String, val auto: Boolean, val ts: Long, val exp: Long)

/** What to show for a card now (seconds): null = no badge (no card, or a word this app doesn't know). */
internal fun shownStatus(p: PeerStatus?, nowS: Long): String? {
    if (p == null) return null
    if (p.exp <= nowS || (p.auto && nowS - p.ts > AUTO_STALE_S)) return ST_OFFLINE
    return p.status.takeIf { statusLabel(it).isNotEmpty() }
}

internal object Presence {
    private const val TAG = "Presence"
    private const val PREFS = "denvion_presence"
    @Volatile private var app: Context? = null

    /** What I picked ("" = what the app sets), and whether I share my status at all. */
    val picked = MutableStateFlow("")
    val share = MutableStateFlow(true)
    /** What others see of me now (my own badge). */
    val mine = MutableStateFlow(ST_AVAILABLE)
    /** My contacts and group members: identity pub -> their newest checked card. */
    val peers = MutableStateFlow<Map<String, PeerStatus>>(emptyMap())
    /** Now, in seconds, moved on with each look: an aging card turns Offline on screen. */
    val clock = MutableStateFlow(System.currentTimeMillis() / 1000)

    @Volatile private var lastTouch = SystemClock.elapsedRealtime()
    /** The app has been on screen in this process: only then does it speak for me (a push wake-up doesn't). */
    @Volatile private var seenOnScreen = false
    private var lastSent = ""
    private var lastSentAuto = true
    private var lastSentAt = 0L
    private var lastPoll = 0L
    private val tags = ConcurrentHashMap<String, String>()
    private val worker = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "presence").apply { isDaemon = true } }
    @Volatile private var started = false

    fun init(ctx: Context) = synchronized(this) {
        if (started) return@synchronized
        val a = ctx.applicationContext
        app = a
        val p = a.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        picked.value = p.getString("picked", "").orEmpty().takeIf { it in PICKABLE && it != ST_AVAILABLE }.orEmpty()
        share.value = p.getBoolean("share", true)
        started = true
        worker.scheduleWithFixedDelay({ runCatching { tick() }.onFailure { Log.w(TAG, "tick: $it") } }, 1, 5, TimeUnit.SECONDS)
    }

    /** The person touched the screen (MainActivity): not away. */
    fun touched() {
        lastTouch = SystemClock.elapsedRealtime()
        if (mine.value == ST_AWAY && picked.value.isEmpty()) worker.execute { runCatching { tick() } }
    }

    /** The app came on screen or went off it (MainActivity onStart / onStop): say so now, and look. */
    fun onScreen(on: Boolean) {
        if (on) { seenOnScreen = true; lastTouch = SystemClock.elapsedRealtime(); lastPoll = 0L }
        worker.execute { runCatching { tick() } }
    }

    /** I picked a status; Available = back to what the app sets. */
    fun pick(status: String) {
        val s = if (status == ST_AVAILABLE) "" else status
        picked.value = s
        app?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.putString("picked", s)?.apply()
        worker.execute { runCatching { tick() } }
    }

    fun setShare(on: Boolean) {
        share.value = on
        app?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)?.edit()?.putBoolean("share", on)?.apply()
        worker.execute { runCatching { tick() } }
    }

    /** Message alerts make no sound (Do not disturb). */
    fun quiet(): Boolean = picked.value == ST_DND

    private fun inCall() = MeetHost.current.value != null || LiveHost.current.value != null

    /** What others should see of me now, and whether the app chose it. */
    private fun now(): Pair<String, Boolean> {
        if (!share.value) return ST_OFFLINE to false
        val p = picked.value
        return when {
            p == ST_OFFLINE || p == ST_DND -> p to false
            inCall() -> ST_CALL to true
            p.isNotEmpty() -> p to false
            !Calls.appVisible -> ST_AWAY to true
            SystemClock.elapsedRealtime() - lastTouch > IDLE_AWAY_MS -> ST_AWAY to true
            else -> ST_AVAILABLE to true
        }
    }

    private fun tick() {
        val (s, auto) = now()
        mine.value = s
        val seed = LiveMe.identitySeed
        if (seed.isNotBlank() && seenOnScreen) {
            val alive = Calls.appVisible || inCall()
            val since = SystemClock.elapsedRealtime() - lastSentAt
            val due = s != lastSent || auto != lastSentAuto ||
                (auto && alive && since > HEARTBEAT_MS) || (!auto && since > PICKED_REPOST_MS)
            if (due) send(seed, s, auto)
        }
        if (Calls.appVisible && SystemClock.elapsedRealtime() - lastPoll >= POLL_MS) {
            lastPoll = SystemClock.elapsedRealtime()
            look()
        }
    }

    private fun send(seed: String, s: String, auto: Boolean) {
        val r = runCatching { JSONObject(SealCore.presenceCard(seed, s, auto, if (auto) AUTO_KEEP_S else PICKED_KEEP_S)) }.getOrNull()
        if (r == null || !r.optBoolean("ok")) { Log.w(TAG, "no card: ${r?.optString("reason")}"); return }
        val card = r.getJSONObject("card").toString()
        var ok = 0
        for (relay in Server.relays) if (httpPost("$relay/presence", card) in 200..299) ok++
        if (ok > 0) {
            if (s != lastSent || auto != lastSentAuto) Log.i(TAG, "my status: $s${if (auto) " (set by the app)" else ""} on $ok of ${Server.relays.size} relay(s)")
            lastSent = s; lastSentAuto = auto; lastSentAt = SystemClock.elapsedRealtime()
        }
    }

    /** Whose status I look for: my contacts, then the people in my groups (not me). */
    private fun watched(): List<String> {
        val me = LiveMe.identityPub
        val out = LinkedHashSet<String>()
        for (f in LiveMe.friends) out.add(f.identityPub)
        val groups = app?.let { runCatching { GroupStore(it).all() }.getOrNull() } ?: LiveMe.groups
        for (g in groups) if (!g.gone) for (m in g.members) out.add(m.identityPub)
        out.remove(me)
        return out.filter { it.length == 64 }.take(MAX_ASKED)
    }

    private fun tagOf(pub: String): String? = tags[pub] ?: runCatching {
        JSONObject(SealCore.presenceTag(pub)).optString("tag").takeIf { it.length == 64 }
    }.getOrNull()?.also { tags[pub] = it }

    private fun look() {
        val people = watched()
        clock.value = System.currentTimeMillis() / 1000
        if (people.isEmpty()) { peers.value = emptyMap(); return }
        val byTag = HashMap<String, String>()
        for (p in people) tagOf(p)?.let { byTag[it] = p }
        val body = JSONObject().put("tags", JSONArray(byTag.keys.toList())).toString()
        // the nearest relay that answers; every relay holds every card (the phone posts to all)
        val answer = Server.relays.firstNotNullOfOrNull { postForText("$it/presence/get", body) } ?: return
        val cards = runCatching { JSONObject(answer).optJSONArray("cards") }.getOrNull() ?: return
        val next = HashMap<String, PeerStatus>()
        for (i in 0 until cards.length()) {
            val card = cards.optJSONObject(i)?.toString() ?: continue
            val c = runCatching { JSONObject(SealCore.presenceCheck(card)) }.getOrNull() ?: continue
            val from = c.optString("from")
            if (!c.optBoolean("ok") || from !in people) continue
            val p = PeerStatus(c.optString("s"), c.optBoolean("auto"), c.optLong("ts"), c.optLong("exp"))
            if ((next[from]?.ts ?: -1) < p.ts) next[from] = p
        }
        peers.value = next
    }

    private fun postForText(url: String, body: String): String? = try {
        val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
            requestMethod = "POST"; doOutput = true; connectTimeout = 4000; readTimeout = 4000
            setRequestProperty("Content-Type", "application/json")
        }
        conn.outputStream.use { it.write(body.toByteArray()) }
        if (conn.responseCode == 200) conn.inputStream.bufferedReader().use { it.readText() } else null
    } catch (e: Exception) { null }
}

/** Someone's status to show now, or null (no badge). */
@Composable
internal fun peerStatus(identityPub: String): String? {
    val peers by Presence.peers.collectAsState()
    val now by Presence.clock.collectAsState()
    return if (identityPub.isBlank()) null else shownStatus(peers[identityPub], now)
}

/** The small round status mark: green tick, yellow clock, red, red bar, phone, purple arrow, grey ring. */
@Composable
internal fun StatusBadge(status: String, size: Dp, modifier: Modifier = Modifier) {
    val c = statusColor(status)
    val glyph = when (status) {
        ST_AVAILABLE -> Icons.Filled.Check
        ST_AWAY, ST_BRB -> Icons.Filled.Schedule
        ST_DND -> Icons.Filled.Remove
        ST_CALL -> Icons.Filled.Call
        ST_OOO -> Icons.AutoMirrored.Filled.ArrowBack
        ST_OFFLINE -> Icons.Filled.Close
        else -> null
    }
    Box(modifier.size(size).clip(CircleShape).background(Color.White).padding(size * 0.11f), contentAlignment = Alignment.Center) {
        val inner = Modifier.size(size * 0.78f).clip(CircleShape)
        Box(
            if (status == ST_OFFLINE) inner.background(Color.White).border(size * 0.1f, c, CircleShape) else inner.background(c),
            contentAlignment = Alignment.Center,
        ) {
            if (glyph != null) Icon(glyph, null, tint = if (status == ST_OFFLINE) c else Color.White, modifier = Modifier.size(size * 0.5f))
        }
    }
}

/** A person's picture with their status at its corner (none: no card from them). */
@Composable
internal fun StatusAvatar(name: String, size: Dp, identityPub: String) {
    val st = peerStatus(identityPub)
    Box(Modifier.size(size)) {
        Avatar(name, size)
        if (st != null) StatusBadge(st, size * 0.34f, Modifier.align(Alignment.BottomEnd).offset(x = 2.dp, y = 2.dp))
    }
}

/** My own picture with my status: tap it to pick one. */
@Composable
internal fun MyStatusAvatar(name: String, size: Dp, onClick: () -> Unit) {
    val mine by Presence.mine.collectAsState()
    Box(Modifier.size(size).clip(CircleShape).clickable(onClickLabel = "Your status", onClick = onClick)) {
        Avatar(name, size)
        StatusBadge(mine, size * 0.38f, Modifier.align(Alignment.BottomEnd))
    }
}

/** Picking my status (tap my picture on Chats). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun StatusSheet(myName: String, onDismiss: () -> Unit) {
    val picked by Presence.picked.collectAsState()
    val share by Presence.share.collectAsState()
    val mine by Presence.mine.collectAsState()
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Color.White) {
        Column(Modifier.fillMaxWidth().padding(bottom = 28.dp)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(52.dp)) {
                    Avatar(myName.ifBlank { "Me" }, 52.dp)
                    StatusBadge(mine, 19.dp, Modifier.align(Alignment.BottomEnd))
                }
                Spacer(Modifier.width(14.dp))
                Column {
                    Text(myName.ifBlank { "Me" }, color = Ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                    Text(statusLabel(mine), color = statusTextColor(mine), fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            HorizontalDivider(Modifier.padding(top = 12.dp, bottom = 4.dp), color = Color(0xFFEDEFF2))
            for (s in PICKABLE) {
                val chosen = if (s == ST_AVAILABLE) picked.isEmpty() else picked == s
                Row(
                    Modifier.fillMaxWidth().clickable { Presence.pick(s); onDismiss() }.padding(horizontal = 20.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    StatusBadge(s, 22.dp)
                    Spacer(Modifier.width(16.dp))
                    Column(Modifier.weight(1f)) {
                        Text(statusLabel(s, picked = true), color = Ink, fontSize = 16.sp)
                        val line = when (s) {
                            ST_AVAILABLE -> "Set for you: Away when you're not using the app, In a call during calls"
                            ST_DND -> "Message alerts make no sound. Calls still ring."
                            ST_OFFLINE -> "Others see you as offline"
                            else -> ""
                        }
                        if (line.isNotEmpty()) Text(line, color = Sub, fontSize = 12.sp)
                    }
                    if (chosen) Icon(Icons.Filled.Check, "Chosen", tint = Blue, modifier = Modifier.size(20.dp))
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                if (share) "Your contacts and the people in your groups see your status."
                else "Sharing is off in Settings: everyone sees you as offline.",
                color = Sub, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 20.dp),
            )
        }
    }
}

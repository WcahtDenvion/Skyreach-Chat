package com.denvion.splitseal

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/*
 * Group chats.
 *
 * A group is a member list kept on every member's phone. There is no group server. A message
 * to the group is sealed once FOR EACH member, exactly like a 1:1 message, so every copy is
 * chain-anchored and readable only by that member's device. Each copy carries the group's id,
 * name and member list in front of the text, so whichever copy arrives first tells the phone
 * everything it needs, even if the "created the group" message is still on its way.
 *
 * Who may change a group: only its admin (the creator, or whoever the admin handed it to on
 * leaving). A change is a list with a newer `version` from the admin. Anyone may leave.
 *
 * Wire format of a message's text (or of a photo/file caption):
 *     U+0002 {"g":id,"n":name,"a":admin,"v":version,"m":[[name,identityPub,devicePub],...],"e":event} U+0003 body
 * Events: "msg" (body = the message), "new" (the group was made), "upd" (body = what changed,
 * e.g. "added Maya"), "left" (the sender left).
 *
 * An app without groups shows such a message as raw text, so everyone in a group needs this
 * version.
 */

internal const val GROUP_MAX_MEMBERS = 50

private const val TAG = "Groups"
private const val START = '\u0002'
private const val END = '\u0003'

internal data class GroupMember(val name: String, val identityPub: String, val devicePub: String)

internal data class Group(
    val id: String,
    val name: String,
    val admin: String,
    val version: Long,
    val members: List<GroupMember>,
    /** I left, or the admin removed me: kept for its history; nothing more is sent. */
    val gone: Boolean = false,
) {
    /** Its transcript key in the message store (a person's key is their identity pub). */
    val key: String get() = "g:$id"

    fun has(identityPub: String) = members.any { it.identityPub == identityPub }

    fun member(identityPub: String) = members.firstOrNull { it.identityPub == identityPub }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("admin", admin).put("version", version).put("gone", gone)
        .put("members", membersJson(members))

    companion object {
        fun fromJson(o: JSONObject): Group? {
            val id = o.optString("id")
            if (!isGroupId(id)) return null
            val members = membersFrom(o.optJSONArray("members")) ?: return null
            return Group(id, o.optString("name"), o.optString("admin"), o.optLong("version"), members, o.optBoolean("gone"))
        }
    }
}

private fun membersJson(ms: List<GroupMember>) = JSONArray().apply {
    for (m in ms) put(JSONArray().put(m.name).put(m.identityPub).put(m.devicePub))
}

private fun membersFrom(a: JSONArray?): List<GroupMember>? {
    if (a == null || a.length() == 0 || a.length() > GROUP_MAX_MEMBERS) return null
    val out = ArrayList<GroupMember>()
    for (i in 0 until a.length()) {
        val m = a.optJSONArray(i) ?: return null
        val idp = m.optString(1)
        val dp = m.optString(2)
        if (idp.isBlank() || dp.isBlank() || idp.length > 100 || dp.length > 100) return null
        if (out.any { it.identityPub == idp }) continue
        out.add(GroupMember(cleanGroupText(m.optString(0), 60).ifBlank { "Member" }, idp, dp))
    }
    return out
}

private fun isGroupId(id: String) = id.length == 32 && id.all { it in '0'..'9' || it in 'a'..'f' }

/** Names travel inside other people's messages: no control characters, bounded length. */
internal fun cleanGroupText(s: String, max: Int): String =
    s.filter { !it.isISOControl() }.trim().take(max)

internal fun newGroupId(): String {
    val b = ByteArray(16)
    java.security.SecureRandom().nextBytes(b)
    return b.joinToString("") { "%02x".format(it) }
}

/** A version newer than [old]: the clock, but never going backwards. */
internal fun nextGroupVersion(old: Long) = maxOf(System.currentTimeMillis(), old + 1)

internal object GroupEnvelope {
    data class Parsed(val group: Group, val event: String, val body: String)

    private val EVENTS = setOf("msg", "new", "upd", "left")

    fun wrap(g: Group, event: String, body: String): String {
        val head = JSONObject()
            .put("g", g.id).put("n", g.name).put("a", g.admin).put("v", g.version)
            .put("m", membersJson(g.members)).put("e", event)
        return "$START$head$END$body"
    }

    fun parse(text: String): Parsed? {
        if (text.isEmpty() || text[0] != START) return null
        val end = text.indexOf(END)
        if (end < 0) return null
        val head = runCatching { JSONObject(text.substring(1, end)) }.getOrNull() ?: return null
        val id = head.optString("g")
        val event = head.optString("e")
        if (!isGroupId(id) || event !in EVENTS) return null
        val members = membersFrom(head.optJSONArray("m")) ?: return null
        val g = Group(
            id, cleanGroupText(head.optString("n"), 80).ifBlank { "Group" },
            head.optString("a"), head.optLong("v"), members,
        )
        return Parsed(g, event, text.substring(end + 1))
    }
}

internal class GroupStore(ctx: Context) {
    private val p = ctx.getSharedPreferences("denvion_groups", Context.MODE_PRIVATE)

    fun all(): List<Group> {
        val a = p.getString("groups", null)?.let { runCatching { JSONArray(it) }.getOrNull() } ?: return emptyList()
        return (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(Group::fromJson) }
    }

    fun get(id: String): Group? = all().firstOrNull { it.id == id }

    fun save(g: Group) = synchronized(LOCK) {
        val list = all().filter { it.id != g.id } + g
        p.edit().putString("groups", JSONArray().apply { list.forEach { put(it.toJson()) } }.toString()).apply()
    }

    /**
     * Forget a group. Its id and version stay behind: copies of its old messages can still be
     * on the relays, and must not bring it back. Only the admin adding me again (a newer list)
     * does.
     */
    fun remove(id: String) = synchronized(LOCK) {
        val g = get(id)
        val list = all().filter { it.id != id }
        val ed = p.edit().putString("groups", JSONArray().apply { list.forEach { put(it.toJson()) } }.toString())
        if (g != null) ed.putLong("deleted_$id", g.version)
        ed.apply()
    }

    /** The version a deleted group had, or -1 if it was never deleted here. */
    fun deletedAt(id: String): Long = p.getLong("deleted_$id", -1L)

    companion object {
        /** One lock for every GroupStore: the chat list and an open chat each make their own. */
        val LOCK = Any()
    }
}

/** What an incoming group message did: the group as it stands now, and the line to show. */
internal data class GroupUpdate(val group: Group, val line: String, val system: Boolean)

/** The group after [who] left: the admin role passes to the first member left. */
internal fun withoutMember(g: Group, who: String): Group {
    val rest = g.members.filter { it.identityPub != who }
    val admin = if (g.admin == who) rest.firstOrNull()?.identityPub ?: "" else g.admin
    return g.copy(members = rest, admin = admin)
}

/**
 * Apply a group message from [sender] (whose seal the chain and the signature already proved)
 * to what this phone knows. Returns null when it must be dropped: not from a member, or a group
 * I was never in.
 */
internal fun applyGroupEnvelope(
    store: GroupStore, env: GroupEnvelope.Parsed, sender: String, senderName: String, me: String,
): GroupUpdate? {
    synchronized(GroupStore.LOCK) { return applyLocked(store, env, sender, senderName, me) }
}

private fun applyLocked(
    store: GroupStore, env: GroupEnvelope.Parsed, sender: String, senderName: String, me: String,
): GroupUpdate? {
    val sent = env.group
    val known = store.get(sent.id)
    var g: Group
    if (known == null) {
        // First word of this group on this phone: it must name me, and the sender in it.
        if (!sent.has(me) || !sent.has(sender)) return null
        // A group I deleted comes back only with a newer list from its admin (added again).
        val deleted = store.deletedAt(sent.id)
        if (deleted >= 0 && (sent.version <= deleted || sender != sent.admin)) return null
        g = sent
    } else {
        g = known
        val fromAdmin = sender == known.admin
        if (fromAdmin && sent.version > known.version) {
            // The admin's newer list: names, members, and (on leaving) a new admin.
            g = known.copy(
                name = sent.name, admin = sent.admin, version = sent.version, members = sent.members,
                gone = !sent.has(me),
            )
        } else if (!known.has(sender)) {
            // Not in my list. Someone the admin added a moment ago (a newer list than mine,
            // same admin) is let through; anyone else, e.g. a removed member, is not.
            if (!(sent.version > known.version && sent.admin == known.admin && sent.has(sender))) return null
        }
    }
    if (env.event == "left" && g.has(sender)) {
        g = withoutMember(g, sender)
    }
    // Out of the group (left, or removed earlier): nothing more is shown, until the admin adds
    // me again. Being removed by THIS message is still shown, once.
    if (g.gone && (known == null || known.gone)) return null
    store.save(g)
    val name = senderName.ifBlank { "Someone" }
    val line = when (env.event) {
        "msg" -> env.body
        "new" -> "$name created the group “${g.name}”"
        "left" -> "$name left"
        else -> when {
            known == null -> "$name added you"
            !known.gone && g.gone -> "$name removed you"
            known.gone && !g.gone -> "$name added you"
            else -> "$name ${cleanGroupText(env.body, 200)}"
        }
    }
    return GroupUpdate(g, line, env.event != "msg")
}

/** Everyone a group message goes to: the members but me. */
internal fun groupRecipients(g: Group, me: String) = g.members.filter { it.identityPub != me }

/**
 * Seal [body] once for each member of [g] (plus [extra], e.g. someone just removed, so they
 * learn it) and ship every copy. Returns the seal ids that went out.
 */
internal suspend fun groupSendText(
    g: Group, me: String, seed: String, card: String, event: String, body: String,
    fast: Boolean = false, revealAt: Long = 0, destroyAt: Long = 0, slot: Long = 0,
    keyFor: (GroupMember) -> String = { it.devicePub },
    extra: List<GroupMember> = emptyList(),
): List<String> = coroutineScope {
    val text = GroupEnvelope.wrap(g, event, body)
    val gate = Semaphore(4)
    val to = (groupRecipients(g, me) + extra).distinctBy { it.identityPub }.filter { it.identityPub != me }
    val ids = to.map { m ->
        async(Dispatchers.IO) {
            gate.withPermit {
                val ship = runCatching {
                    JSONObject(SealCore.sealShippable(seed, card, keyFor(m), text, fast, revealAt, destroyAt, slot))
                }.getOrNull()
                if (ship == null || !ship.optBoolean("ok")) return@withPermit null
                if (runCatching { shipSeal(ship) }.getOrDefault(false)) ship.optString("seal_id") else null
            }
        }
    }.awaitAll().filterNotNull()
    Log.i(TAG, "group ${g.id.take(8)} $event: ${ids.size}/${to.size} sent")
    ids
}

/**
 * Send one photo, video or file to every member: [primary] (the first member's send, already
 * being fed by the photo resizer or the video shrinker) gives the finished file, which the other
 * members' sends then take as it is. Each member still gets their own sealed copy. Returns the
 * finished file (still on disk: the caller keeps its own copy and deletes it) and the seal ids
 * that went out.
 */
internal suspend fun groupSendMedia(
    ctx: Context, g: Group, me: String, seed: String, card: String,
    primary: Pair<GroupMember, PreSend>,
    kind: String, caption: String, makePreview: (File) -> String,
    fast: Boolean, revealAt: Long, destroyAt: Long, slot: Long,
    keyFor: (GroupMember) -> String = { it.devicePub },
): Pair<File?, List<String>> = coroutineScope {
    val first = primary.second
    val src = first.awaitSource() ?: run {
        first.cancel()
        return@coroutineScope null to emptyList()
    }
    val preview = runCatching { makePreview(src) }.getOrDefault("")
    val others = groupRecipients(g, me).filter { it.identityPub != primary.first.identityPub }
    val sends = listOf(first) + others.map { m ->
        PreSend(ctx, keyFor(m), seed).start().also { p ->
            if (p.ok) {
                p.attach(src, first.mime)
                p.sourceReady()
            }
        }
    }
    val wrapped = GroupEnvelope.wrap(g, "msg", caption)
    val gate = Semaphore(3)
    val ids = sends.map { p ->
        async(Dispatchers.IO) {
            gate.withPermit {
                if (!p.ok) null
                else p.finish(card, kind, wrapped, preview, fast, revealAt, destroyAt, slot)?.optString("seal_id")
            }
        }
    }.awaitAll().filterNotNull()
    if (preview.isNotBlank()) File(preview).delete()
    Log.i(TAG, "group ${g.id.take(8)} $kind: ${ids.size}/${sends.size} sent")
    src to ids
}

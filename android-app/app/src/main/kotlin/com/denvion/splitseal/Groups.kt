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
 * Who may change a group: its admins. The owner ("a": who made it, or who took it over when the
 * owner left) is always one; the owner or another admin can make any member an admin too ("x").
 * A change is a list with a newer `version` from an admin. An admin who is not the owner cannot
 * take the group from its owner: not remove them, not dismiss them. Anyone may leave.
 *
 * Wire format of a message's text (or of a photo/file caption):
 *     U+0002 {"g":id,"n":name,"a":owner,"x":[admin,...],"v":version,"m":[[name,identityPub,devicePub],...],"e":event} U+0003 body
 * ("x" only when there are admins besides the owner; a build from before 2026-12-06 ignores it,
 * so changes from those admins reach only phones with this version or newer.)
 * Events: "msg" (body = the message), "new" (the group was made), "upd" (body = what changed,
 * e.g. "added Maya"), "left" (the sender left).
 *
 * An app without groups shows such a message as raw text, so everyone in a group needs this
 * version.
 *
 * The group's picture (owner 2026-12-19): every message names it, "ph" (a short hash of the
 * picture; "" = none), and the changes ("new", "upd") carry the picture itself too, "p" (a small
 * JPEG, base64), so a member added later gets it with the "added you". Its admins change it, as
 * they rename. A phone keeps it in files/media/group-photos/<id>.jpg (backups take the media
 * folder already). A build from before this ignores both keys, and an admin's change from such
 * a build (no "ph") leaves the picture as it was.
 *
 * Circles (owner 2026-12-19, a group chat for a company): a row across the top of the chat —
 * Chat, Announcements, Upcoming, Pinned, Files, and circles its admins add ("c": [[id,name],...],
 * on every message, like "ph"). A post to Announcements or to an added circle carries "s" (the
 * circle: "ann", or the circle's id); only an admin's counts (anyone else's is shown as chat). A
 * post set to open later also sends an open notice now, "s":"soon", with "k" (the post's key, the
 * same on the post), "at" (when it opens) and "f" (its circle), so Upcoming can count down to a
 * post no one can read yet. Builds from before this show such posts as ordinary messages.
 *
 * Changing circles (owner 2026-12-19): its admins give any circle a name and the company's own
 * picture, and hide the built-in ones they don't use (never Chat). "c" then also lists the built-in
 * circles they changed, after the added ones: [id, name ("" = its own), picture hash ("" = its icon),
 * hidden 0/1], with "cv":2. The pictures ride along with a change ("new", "upd") as "cp"
 * {hash: base64 JPEG}, like the group's, and a phone keeps them as group-photos/<group>-<hash>.jpg.
 * The first circles build reads only the added ones (8-hex ids) and skips the rest; a change from
 * it (no "cv") renames and adds, and leaves the pictures and the built-in ones as they were.
 */

internal const val GROUP_MAX_MEMBERS = 50
/** The most a group picture may be: it rides inside each copy of a change. */
internal const val GROUP_PHOTO_MAX_BYTES = 64 * 1024

/** Goes up whenever a group picture is written or taken off here: every group picture on screen draws again. */
internal val groupPhotoStamp = androidx.compose.runtime.mutableIntStateOf(0)

/** A group picture's name on the wire: the first 8 bytes of its SHA-256, hex. */
internal fun groupPhotoHash(b: ByteArray): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(b).take(8).joinToString("") { "%02x".format(it) }

private fun isPhotoHash(h: String) = h.length == 16 && h.all { it in '0'..'9' || it in 'a'..'f' }

/**
 * A circle at the top of the group chat: one its admins added (an 8-hex id; its posts gather
 * there), or a built-in one ([BUILTIN_CIRCLES]) as its admins changed it. [name]: "" = a built-in
 * one's own name. [photo]: its picture's hash ([groupPhotoHash]), "" = its icon. [hidden]: a
 * built-in one taken off the row (never Chat).
 */
internal data class GroupCircle(val id: String, val name: String, val photo: String = "", val hidden: Boolean = false)

internal const val GROUP_MAX_CIRCLES = 8
internal const val GROUP_CIRCLE_NAME_MAX = 20
/** The most a circle's picture may be: every one rides inside each copy of a change. */
internal const val CIRCLE_PHOTO_MAX_BYTES = 16 * 1024
/** The Announcements circle. */
internal const val SEC_ANN = "ann"
/** An Upcoming notice: a post in a circle opens at its "at". */
internal const val SEC_SOON = "soon"
/** The built-in circles that are not a section a post can carry. */
internal const val CIRCLE_CHAT = "chat"
internal const val CIRCLE_PINS = "pins"
internal const val CIRCLE_FILES = "files"
/** The circles every group has, in the row's order. */
internal val BUILTIN_CIRCLES = listOf(CIRCLE_CHAT, SEC_ANN, SEC_SOON, CIRCLE_PINS, CIRCLE_FILES)

private fun isHex(s: String, n: Int) = s.length == n && s.all { it in '0'..'9' || it in 'a'..'f' }
internal fun newCircleId(): String = newGroupId().take(8)
/** A circle a post may name: Announcements, or one added (an 8-hex id). */
private fun isSectionId(s: String) = s == SEC_ANN || isHex(s, 8)

/** The circles its admins added (not the built-in ones they changed). */
internal val Group.added: List<GroupCircle> get() = circles.filter { isHex(it.id, 8) }
/** [id] as its admins left it: an added circle, or a built-in one they changed; null = as it comes. */
internal fun Group.circle(id: String): GroupCircle? = circles.firstOrNull { it.id == id }

/**
 * A row of circles fit to keep and send: the added ones first (at most [GROUP_MAX_CIRCLES]; the
 * first circles build reads only the first 8 entries), then the built-in ones that differ from
 * how they come.
 */
internal fun tidyCircles(cs: List<GroupCircle>): List<GroupCircle> {
    val added = cs.filter { isHex(it.id, 8) && it.name.isNotBlank() }.distinctBy { it.id }.take(GROUP_MAX_CIRCLES)
    val builtin = cs.filter { it.id in BUILTIN_CIRCLES }.distinctBy { it.id }
        .map { if (it.id == CIRCLE_CHAT) it.copy(hidden = false) else it }
        .filter { it.name.isNotBlank() || it.photo.isNotEmpty() || it.hidden }
    return added + builtin
}

private fun circlesJson(cs: List<GroupCircle>) = JSONArray().apply {
    for (c in tidyCircles(cs)) put(JSONArray().put(c.id).put(c.name).put(c.photo).put(if (c.hidden) 1 else 0))
}

private fun circlesFrom(a: JSONArray?): List<GroupCircle> {
    if (a == null) return emptyList()
    val out = ArrayList<GroupCircle>()
    for (i in 0 until minOf(a.length(), GROUP_MAX_CIRCLES + BUILTIN_CIRCLES.size + 4)) {
        val c = a.optJSONArray(i) ?: continue
        val id = c.optString(0)
        if (id !in BUILTIN_CIRCLES && !isHex(id, 8)) continue
        out.add(GroupCircle(
            id, cleanGroupText(c.optString(1), GROUP_CIRCLE_NAME_MAX),
            c.optString(2).takeIf(::isPhotoHash).orEmpty(), c.optInt(3) == 1,
        ))
    }
    return tidyCircles(out)
}

private const val TAG = "Groups"
private const val START = '\u0002'
private const val END = '\u0003'

internal data class GroupMember(val name: String, val identityPub: String, val devicePub: String)

internal data class Group(
    val id: String,
    val name: String,
    /** Its owner: who made it, or who took it over when the owner left. Always an admin. */
    val admin: String,
    val version: Long,
    val members: List<GroupMember>,
    /** I left, or an admin removed me: kept for its history; nothing more is sent. */
    val gone: Boolean = false,
    /** Members made admins too (never the owner): they can add, remove and rename as well. */
    val admins: List<String> = emptyList(),
    /** Its picture's hash ([groupPhotoHash]); "" = none. */
    val photo: String = "",
    /** Circles its admins added to the top of the chat (after Chat, Announcements, Upcoming…). */
    val circles: List<GroupCircle> = emptyList(),
) {
    /** Its transcript key in the message store (a person's key is their identity pub). */
    val key: String get() = "g:$id"

    fun has(identityPub: String) = members.any { it.identityPub == identityPub }

    /** The owner, or a member made an admin. */
    fun isAdmin(identityPub: String) = identityPub.isNotBlank() && (identityPub == admin || identityPub in admins)

    fun member(identityPub: String) = members.firstOrNull { it.identityPub == identityPub }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("admin", admin).put("version", version).put("gone", gone)
        .put("members", membersJson(members)).put("admins", JSONArray(admins)).put("photo", photo)
        .put("circles", circlesJson(circles))

    companion object {
        fun fromJson(o: JSONObject): Group? {
            val id = o.optString("id")
            if (!isGroupId(id)) return null
            val members = membersFrom(o.optJSONArray("members")) ?: return null
            val owner = o.optString("admin")
            return Group(
                id, o.optString("name"), owner, o.optLong("version"), members, o.optBoolean("gone"),
                adminsFrom(o.optJSONArray("admins"), members, owner),
                o.optString("photo").takeIf(::isPhotoHash).orEmpty(),
                circlesFrom(o.optJSONArray("circles")),
            )
        }
    }
}

/** The admins besides the owner in [a]: kept only if they are members, once each. */
private fun adminsFrom(a: JSONArray?, members: List<GroupMember>, owner: String): List<String> {
    if (a == null) return emptyList()
    val out = ArrayList<String>()
    for (i in 0 until minOf(a.length(), GROUP_MAX_MEMBERS)) {
        val id = a.optString(i)
        if (id.isNotBlank() && id != owner && id !in out && members.any { it.identityPub == id }) out.add(id)
    }
    return out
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
    /**
     * [photoSaid]: the sender named the group's picture ("ph"), so [group]'s photo is theirs to
     * give; a build from before group pictures does not. [photoBytes]: the picture itself, only
     * when it is the one named.
     */
    data class Parsed(
        val group: Group, val event: String, val body: String,
        val photoSaid: Boolean = false, val photoBytes: ByteArray? = null,
        /** The sender named the group's circles ("c"); a build from before circles does not. */
        val circlesSaid: Boolean = false,
        /** The circle a post is for ("s"): [SEC_ANN], an added circle's id, or [SEC_SOON]. */
        val section: String = "",
        /** A post's key ("k"), and for an Upcoming notice when it opens ("at") and its circle ("f"). */
        val key: String = "", val opensAt: Long = 0, val forSection: String = "",
        /** "c" names the built-in circles and the pictures too ("cv" 2); the first circles build's does not. */
        val circlesFull: Boolean = false,
        /** Circle pictures that came along with a change ("cp"), by hash; only the ones named. */
        val circlePhotos: Map<String, ByteArray> = emptyMap(),
    )

    private val EVENTS = setOf("msg", "new", "upd", "left")

    /**
     * [photo]: the picture's bytes, sent along with a change ("new", "upd"). [section]: the circle a
     * post is for, with its [key]; an Upcoming notice also says when it opens ([at]) and for which
     * circle ([forSection]). [circlePhotos]: the circles' pictures by hash, sent along with a change.
     */
    fun wrap(
        g: Group, event: String, body: String, photo: ByteArray? = null,
        section: String = "", key: String = "", at: Long = 0, forSection: String = "",
        circlePhotos: Map<String, ByteArray> = emptyMap(),
    ): String {
        val head = JSONObject()
            .put("g", g.id).put("n", g.name).put("a", g.admin).put("v", g.version)
            .put("m", membersJson(g.members)).put("e", event).put("ph", g.photo)
            .put("c", circlesJson(g.circles)).put("cv", 2)
        if ((event == "new" || event == "upd") && circlePhotos.isNotEmpty()) {
            val cp = JSONObject()
            for (c in tidyCircles(g.circles)) {
                val b = circlePhotos[c.photo] ?: continue
                if (c.photo.isNotEmpty() && b.size <= CIRCLE_PHOTO_MAX_BYTES && !cp.has(c.photo)) {
                    cp.put(c.photo, android.util.Base64.encodeToString(b, android.util.Base64.NO_WRAP))
                }
            }
            if (cp.length() > 0) head.put("cp", cp)
        }
        if (section.isNotEmpty()) head.put("s", section)
        if (key.isNotEmpty()) head.put("k", key)
        if (at > 0) head.put("at", at)
        if (forSection.isNotEmpty()) head.put("f", forSection)
        if (g.admins.isNotEmpty()) head.put("x", JSONArray(g.admins))
        if (photo != null && g.photo.isNotBlank() && (event == "new" || event == "upd") && photo.size <= GROUP_PHOTO_MAX_BYTES) {
            head.put("p", android.util.Base64.encodeToString(photo, android.util.Base64.NO_WRAP))
        }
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
        val owner = head.optString("a")
        val photoSaid = head.has("ph")
        val photo = head.optString("ph").takeIf(::isPhotoHash).orEmpty()
        // the picture itself: kept only if it is the one named
        val bytes = head.optString("p").takeIf { it.isNotEmpty() && photo.isNotEmpty() && it.length <= GROUP_PHOTO_MAX_BYTES * 4 / 3 + 8 }
            ?.let { runCatching { android.util.Base64.decode(it, android.util.Base64.DEFAULT) }.getOrNull() }
            ?.takeIf { it.size <= GROUP_PHOTO_MAX_BYTES && groupPhotoHash(it) == photo }
        val g = Group(
            id, cleanGroupText(head.optString("n"), 80).ifBlank { "Group" },
            owner, head.optLong("v"), members,
            admins = adminsFrom(head.optJSONArray("x"), members, owner),
            photo = photo,
            circles = circlesFrom(head.optJSONArray("c")),
        )
        // the circles' pictures: each kept only if it is one a circle names
        val circlePhotos = HashMap<String, ByteArray>()
        head.optJSONObject("cp")?.let { cp ->
            for (c in g.circles) {
                if (c.photo.isEmpty() || c.photo in circlePhotos) continue
                val b64 = cp.optString(c.photo)
                if (b64.isEmpty() || b64.length > CIRCLE_PHOTO_MAX_BYTES * 4 / 3 + 8) continue
                val b = runCatching { android.util.Base64.decode(b64, android.util.Base64.DEFAULT) }.getOrNull() ?: continue
                if (b.size <= CIRCLE_PHOTO_MAX_BYTES && groupPhotoHash(b) == c.photo) circlePhotos[c.photo] = b
            }
        }
        val section = head.optString("s").takeIf { it == SEC_SOON || isSectionId(it) }.orEmpty()
        return Parsed(
            g, event, text.substring(end + 1), photoSaid, bytes,
            circlesSaid = head.has("c"),
            section = section,
            key = head.optString("k").takeIf { isHex(it, 16) }.orEmpty(),
            opensAt = if (section == SEC_SOON) head.optLong("at").coerceAtLeast(0) else 0L,
            forSection = head.optString("f").takeIf(::isSectionId).orEmpty(),
            circlesFull = head.optInt("cv") >= 2,
            circlePhotos = circlePhotos,
        )
    }
}

internal class GroupStore(ctx: Context) {
    private val p = ctx.getSharedPreferences("denvion_groups", Context.MODE_PRIVATE)
    private val photos = groupPhotoDir(ctx)

    /** The group's picture on this phone, if it has it. */
    fun photoFile(id: String): File? = File(photos, "$id.jpg").takeIf { it.isFile }
    fun photoBytes(g: Group): ByteArray? =
        if (g.photo.isBlank()) null else photoFile(g.id)?.let { runCatching { it.readBytes() }.getOrNull() }

    /** Keep [bytes] as [id]'s picture (null = none). */
    fun writePhoto(id: String, bytes: ByteArray?) {
        val f = File(photos, "$id.jpg")
        if (bytes == null) {
            if (f.delete()) groupPhotoStamp.intValue++
            return
        }
        photos.mkdirs()
        val tmp = File(photos, "$id.jpg.tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        groupPhotoStamp.intValue++
    }

    /**
     * The picture file after [g] changed (it was [before]): [bytes] when they are the one [g]
     * names; none when [g] has none; and an old one is not shown as the new one while the new
     * one is still on its way.
     */
    fun syncPhoto(g: Group, before: String?, bytes: ByteArray?) {
        if (g.photo.isBlank()) { if (before != "") writePhoto(g.id, null); return }
        if (bytes != null) {
            val f = photoFile(g.id)
            if (f == null || before != g.photo || groupPhotoHash(f.readBytes()) != g.photo) writePhoto(g.id, bytes)
            return
        }
        if (before != g.photo) photoFile(g.id)?.let { if (groupPhotoHash(it.readBytes()) != g.photo) writePhoto(g.id, null) }
    }

    /** A circle's picture on this phone, if it has it. */
    fun circlePhotoFile(groupId: String, hash: String): File? =
        if (hash.isEmpty()) null else File(photos, "$groupId-$hash.jpg").takeIf { it.isFile }

    /** Keep [bytes] as the circle picture [hash] of group [groupId]. */
    fun writeCirclePhoto(groupId: String, hash: String, bytes: ByteArray) {
        if (hash.isEmpty() || circlePhotoFile(groupId, hash) != null) return
        photos.mkdirs()
        val f = File(photos, "$groupId-$hash.jpg")
        val tmp = File(photos, "$groupId-$hash.jpg.tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        groupPhotoStamp.intValue++
    }

    /** Every circle picture [g] names that this phone has: sent along with a change. */
    fun circlePhotoBytes(g: Group): Map<String, ByteArray> =
        g.circles.mapNotNull { c -> circlePhotoFile(g.id, c.photo)?.let { f -> runCatching { c.photo to f.readBytes() }.getOrNull() } }.toMap()

    /** After [g] changed: the circle pictures it names are kept ([bytes]: ones new here), the rest go. */
    fun syncCirclePhotos(g: Group, bytes: Map<String, ByteArray>) {
        val wanted = g.circles.map { it.photo }.filter { it.isNotEmpty() }.toSet()
        for (h in wanted) bytes[h]?.let { writeCirclePhoto(g.id, h, it) }
        photos.listFiles()?.forEach { f ->
            val n = f.name
            if (n.startsWith("${g.id}-") && n.endsWith(".jpg") && n.removePrefix("${g.id}-").removeSuffix(".jpg") !in wanted) {
                if (f.delete()) groupPhotoStamp.intValue++
            }
        }
    }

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

/**
 * What an incoming group message did: the group as it stands now, and the line to show. A post
 * to a circle: [section] (only an admin's), with its [key]; an Upcoming notice ([SEC_SOON]) also
 * [opensAt] and [forSection].
 */
internal data class GroupUpdate(
    val group: Group, val line: String, val system: Boolean,
    val section: String = "", val key: String = "", val opensAt: Long = 0, val forSection: String = "",
)

/**
 * The group after [who] left (or was removed). The owner leaving: the first admin left takes
 * the group over, or else the first member.
 */
internal fun withoutMember(g: Group, who: String): Group {
    val rest = g.members.filter { it.identityPub != who }
    val admins = g.admins.filter { a -> a != who && rest.any { it.identityPub == a } }
    val owner = if (g.admin == who) admins.firstOrNull() ?: rest.firstOrNull()?.identityPub ?: "" else g.admin
    return g.copy(members = rest, admin = owner, admins = admins.filter { it != owner })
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
        // A group I deleted comes back only with a newer list from an admin (added again).
        val deleted = store.deletedAt(sent.id)
        if (deleted >= 0 && (sent.version <= deleted || !sent.isAdmin(sender))) return null
        g = sent
    } else {
        g = known
        // A newer list from one of the admins this phone knows of. An admin who is not the owner
        // cannot take the group from its owner: their list must keep the owner, as the owner.
        val fromAdmin = known.isAdmin(sender) &&
            (sender == known.admin || (sent.admin == known.admin && sent.has(known.admin)))
        if (fromAdmin && sent.version > known.version) {
            // An admin's newer list: names, members, admins, and (on leaving) a new owner.
            g = known.copy(
                name = sent.name, admin = sent.admin, version = sent.version, members = sent.members,
                admins = sent.admins, gone = !sent.has(me),
                // a build from before group pictures says nothing of it: the picture stays
                photo = if (env.photoSaid) sent.photo else known.photo,
                // nor of circles: they stay
                circles = when {
                    !env.circlesSaid -> known.circles
                    env.circlesFull -> sent.circles
                    // the first circles build names only the added ones: pictures and built-in ones stay
                    else -> tidyCircles(
                        sent.added.map { s -> s.copy(photo = known.circle(s.id)?.photo.orEmpty()) } +
                            known.circles.filter { it.id in BUILTIN_CIRCLES },
                    )
                },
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
    runCatching { store.syncPhoto(g, known?.photo, env.photoBytes) }
    runCatching { store.syncCirclePhotos(g, env.circlePhotos) }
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
            !known.isAdmin(me) && g.isAdmin(me) -> "$name made you an admin"
            known.isAdmin(me) && !g.isAdmin(me) && g.has(me) -> "$name dismissed you as admin"
            else -> "$name ${cleanGroupText(env.body, 200)}"
        }
    }
    // A post to a circle counts from an admin only, and to a circle the group has; anyone else's
    // is an ordinary message in the chat.
    val section = env.section.takeIf { s ->
        env.event == "msg" && s.isNotEmpty() && g.isAdmin(sender) &&
            (s == SEC_ANN || s == SEC_SOON || g.circles.any { it.id == s })
    }.orEmpty()
    return GroupUpdate(
        g, line, env.event != "msg", section,
        if (section.isEmpty()) "" else env.key,
        if (section == SEC_SOON) env.opensAt else 0L,
        if (section == SEC_SOON) env.forSection else "",
    )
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
    /** The group's picture, sent along with a change. */
    photo: ByteArray? = null,
    /** A post to a circle (Circles.kt): which, its key, and for an Upcoming notice when and for which. */
    section: String = "", key: String = "", at: Long = 0, forSection: String = "",
    /** The circles' pictures, sent along with a change. */
    circlePhotos: Map<String, ByteArray> = emptyMap(),
): List<String> = coroutineScope {
    val text = GroupEnvelope.wrap(g, event, body, photo, section, key, at, forSection, circlePhotos)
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
    /** A post to a circle (Circles.kt), and its key. */
    section: String = "", key: String = "",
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
    val wrapped = GroupEnvelope.wrap(g, "msg", caption, section = section, key = key)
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

/** Where group pictures are kept: inside the media folder, so a backup takes them along. */
internal fun groupPhotoDir(ctx: Context) = File(File(ctx.filesDir, "media"), "group-photos")

/** A picked photo made into a circle's picture (Circles.kt): as a group picture, but 160 px. */
internal fun circlePhotoFrom(ctx: Context, uri: android.net.Uri): ByteArray? =
    groupPhotoFrom(ctx, uri, side = 160, aim = 10 * 1024, max = CIRCLE_PHOTO_MAX_BYTES)

/**
 * A picked photo made into a group picture: upright, cut square from its middle, 320 px ([side]),
 * JPEG, small enough to ride inside the group's messages ([aim] if it can, never over [max]).
 * null = not a picture this phone can read.
 */
internal fun groupPhotoFrom(
    ctx: Context, uri: android.net.Uri, side: Int = 320, aim: Int = 40 * 1024, max: Int = GROUP_PHOTO_MAX_BYTES,
): ByteArray? = runCatching {
    val cr = ctx.contentResolver
    val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
    cr.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it, null, bounds) }
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@runCatching null
    var sample = 1
    while (minOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 640) sample *= 2
    val decoded = cr.openInputStream(uri)?.use {
        android.graphics.BitmapFactory.decodeStream(it, null, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
    } ?: return@runCatching null
    val deg = runCatching {
        cr.openInputStream(uri)?.use {
            when (android.media.ExifInterface(it).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)) {
                android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
        } ?: 0f
    }.getOrDefault(0f)
    val cut = minOf(decoded.width, decoded.height)
    val m = android.graphics.Matrix().apply {
        val f = side.toFloat() / cut
        postScale(f, f)
        if (deg != 0f) postRotate(deg)
    }
    val square = android.graphics.Bitmap.createBitmap(
        decoded, (decoded.width - cut) / 2, (decoded.height - cut) / 2, cut, cut, m, true,
    )
    var q = 85
    var out: ByteArray
    do {
        out = java.io.ByteArrayOutputStream().also { square.compress(android.graphics.Bitmap.CompressFormat.JPEG, q, it) }.toByteArray()
        q -= 10
    } while (out.size > aim && q >= 35)
    out.takeIf { it.size <= max }
}.getOrNull()

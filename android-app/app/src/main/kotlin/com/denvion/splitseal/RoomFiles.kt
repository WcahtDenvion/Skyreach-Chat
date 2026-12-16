package com.denvion.splitseal

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/*
 What a group's meetings leave on this phone, in the group's folder (ChatFiles.kt) next to what was
 sent in its chat (owner 2026-12-16: "this file folder should show any image or activity in the
 room"): the host's meeting recordings (MeetRecord.kt), and the photos, videos and files sent in
 the meeting's chat (MeetFiles.kt), mine and the ones I received. Mirrors iOS RoomFiles.swift.

 Only a list of where those files already are: nothing is copied or sent, and it is only on this
 phone. A file deleted (a recording deleted from its box) drops out of the folder by itself.
*/
internal object RoomFiles {
    /** Bumped on every change, so an open folder reads the list again. */
    val rev = MutableStateFlow(0)

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences("room_files", Context.MODE_PRIVATE)

    /** A group's key, as its chat is stored ([Group.key]); "" for a meeting not started from a group. */
    fun keyOf(group: String): String = if (group.isBlank()) "" else "g:$group"

    private fun read(ctx: Context, room: String): JSONArray =
        prefs(ctx).getString(room, null)?.let { runCatching { JSONArray(it) }.getOrNull() } ?: JSONArray()

    /** Put [f] in [room]'s folder (once per id). */
    fun add(ctx: Context, room: String, f: ChatFile) {
        if (room.isBlank() || f.path.isBlank()) return
        synchronized(this) {
            val a = read(ctx, room)
            for (i in 0 until a.length()) if (a.optJSONObject(i)?.optString("id") == f.id) return
            a.put(
                JSONObject().put("id", f.id).put("path", f.path).put("mime", f.mime).put("name", f.name)
                    .put("ts", f.ts).put("by", f.by).put("file", f.asFile).put("rec", f.rec),
            )
            prefs(ctx).edit().putString(room, a.toString()).apply()
        }
        rev.value++
    }

    /** What [room]'s meetings left that is still on the phone. */
    fun list(ctx: Context, room: String): List<ChatFile> {
        if (room.isBlank()) return emptyList()
        val a = read(ctx, room)
        val out = ArrayList<ChatFile>()
        for (i in 0 until a.length()) {
            val o = a.optJSONObject(i) ?: continue
            val f = File(o.optString("path"))
            if (!f.exists()) continue
            out += ChatFile(
                id = o.optString("id"), path = f.path, mime = o.optString("mime"), name = o.optString("name").ifBlank { f.name },
                size = f.length(), ts = o.optLong("ts"), by = o.optString("by"), asFile = o.optBoolean("file"),
                rec = o.optBoolean("rec"),
            )
        }
        return out
    }

    /** Is this file in some group's folder? */
    fun has(ctx: Context, path: String): Boolean = prefs(ctx).all.values.any { v ->
        val a = (v as? String)?.let { runCatching { JSONArray(it) }.getOrNull() } ?: return@any false
        (0 until a.length()).any { a.optJSONObject(it)?.optString("path") == path }
    }

    /** A file moved (a saved recording kept for its group): every folder that had it follows. */
    fun moved(ctx: Context, from: String, to: String) {
        synchronized(this) {
            val p = prefs(ctx)
            val e = p.edit()
            for ((room, v) in p.all) {
                val s = v as? String ?: continue
                val a = runCatching { JSONArray(s) }.getOrNull() ?: continue
                var changed = false
                for (i in 0 until a.length()) {
                    val o = a.optJSONObject(i) ?: continue
                    if (o.optString("path") == from) { o.put("path", to); changed = true }
                }
                if (changed) e.putString(room, a.toString())
            }
            e.apply()
        }
        rev.value++
    }

    /** A file deleted: out of every folder. */
    fun dropped(ctx: Context, path: String) {
        synchronized(this) {
            val p = prefs(ctx)
            val e = p.edit()
            for ((room, v) in p.all) {
                val s = v as? String ?: continue
                val a = runCatching { JSONArray(s) }.getOrNull() ?: continue
                val keep = JSONArray()
                for (i in 0 until a.length()) a.optJSONObject(i)?.let { if (it.optString("path") != path) keep.put(it) }
                if (keep.length() != a.length()) e.putString(room, keep.toString())
            }
            e.apply()
        }
        rev.value++
    }
}

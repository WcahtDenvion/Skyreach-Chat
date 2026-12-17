package com.denvion.splitseal

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.outlined.Backup
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

// ───────────────────────────── backup + a new phone ─────────────────────────────
//
// Owner 2026-12-17 ("ok" to: calls, then backup / move to a new phone, then edit + delete for
// everyone). Everything this phone keeps (my ID, contacts, chats, groups, lists, pins, the call log,
// the photos, videos and files in the chats, meeting recordings) goes into ONE file, locked with a
// password, saved wherever the person picks (Google Drive, Downloads, a computer...). On the new
// phone, Restore reads it back and the app starts again as the old phone was. Nothing goes to our
// servers. The password can't be reset: without it the file can't be opened by anyone.
//
// The file (the iPhone app writes the same layout, ios-app/SplitSeal/Backup.swift):
//
//   "SKYBAK01" | u32 header length | header (JSON: v, kdf, rounds, salt, nonce, chunk)
//   then chunks: u32 (top bit = the last chunk; the rest = length) | AES-256-GCM ciphertext + tag
//     key   = PBKDF2-HMAC-SHA256(password, NFC, UTF-8; salt; rounds), 32 bytes
//     nonce = the header's 8 bytes + the chunk's number (u32, big-endian)
//     AAD   = the header bytes + one byte (1 on the last chunk, else 0)
//   Each chunk holds up to 1 MiB; cutting the file short or moving chunks fails to open.
//
//   Inside, entries: u8 kind (1 = an entry, 0 = the end) | u16 name length | name | u64 size | bytes
//     "manifest.json" first (who, when, which phone), then "prefs/<name>.json" (each preferences
//     file: key -> [type, value]), then "files/<path under the app's files folder>".
//
// A backup is restored on the same kind of phone (Android to Android); an iPhone backup is refused
// with a clear message, for now.

private const val MAGIC = "SKYBAK01"
private const val CHUNK = 1 shl 20
private const val LAST_BIT = 0x80000000.toInt()
private const val ROUNDS = 600_000
private const val TAG_BYTES = 16

/** Preferences that are only a cache: not worth carrying to another phone. */
private val SKIP_PREFS = setOf("wcaht_validator_discovery")

/** The folders under the app's files folder that hold the chats' things. */
private val FILE_DIRS = listOf("media", "capture")

internal class BackupError(message: String) : Exception(message)

/** What a backup says about itself, once it has opened with the password. */
internal data class BackupInfo(
    val name: String,
    val made: Long,
    val platform: String,
    val chats: Int,
    val contacts: Int,
    val files: Int,
    val bytes: Long,
)

internal sealed class BackupState {
    object Idle : BackupState()
    data class Working(val label: String, val fraction: Float) : BackupState()
    data class Done(val message: String) : BackupState()
    data class Failed(val message: String) : BackupState()
}

internal object Backup {
    val state = MutableStateFlow<BackupState>(BackupState.Idle)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private const val PREFS = "backup_info"

    /** When this phone last made a backup (ms) and how big it was, or null. */
    fun last(ctx: Context): Pair<Long, Long>? {
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val at = p.getLong("at", 0L)
        return if (at > 0) at to p.getLong("bytes", 0L) else null
    }

    val busy: Boolean get() = state.value is BackupState.Working

    // ── making one ──

    fun make(ctx: Context, to: Uri, password: String) {
        if (busy) return
        val app = ctx.applicationContext
        state.value = BackupState.Working("Getting ready…", 0f)
        scope.launch {
            state.value = try {
                val bytes = write(app, to, password)
                app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putLong("at", System.currentTimeMillis()).putLong("bytes", bytes).commit()
                BackupState.Done("Backup saved · ${backupSize(bytes)}")
            } catch (e: Throwable) {
                android.util.Log.w("Backup", "backup failed", e)
                runCatching { android.provider.DocumentsContract.deleteDocument(app.contentResolver, to) }
                BackupState.Failed((e as? BackupError)?.message ?: "The backup couldn't be saved. Try another place to save it.")
            }
        }
    }

    private fun write(ctx: Context, to: Uri, password: String): Long {
        val prefsDir = File(ctx.filesDir.parentFile, "shared_prefs")
        val prefNames = prefsDir.listFiles()?.filter { it.name.endsWith(".xml") }
            ?.map { it.name.removeSuffix(".xml") }?.filter { it !in SKIP_PREFS && it != PREFS }?.sorted().orEmpty()
        val files = FILE_DIRS.flatMap { d ->
            val dir = File(ctx.filesDir, d)
            if (!dir.isDirectory) emptyList()
            else dir.walkTopDown().filter { it.isFile }.map { "$d/" + it.relativeTo(dir).invariantSeparatorsPath to it }.toList()
        }
        val total = files.sumOf { it.second.length() }.coerceAtLeast(1)
        val main = ctx.getSharedPreferences("denvion", Context.MODE_PRIVATE)
        val identity = main.getString("identity", null)?.let { runCatching { JSONObject(it) }.getOrNull() }
        val contacts = main.getString("contacts", null)?.let { runCatching { JSONArray(it) }.getOrNull() } ?: JSONArray()
        val contactIds = (0 until contacts.length()).map { contacts.optJSONObject(it)?.optString("identity_pub").orEmpty() }.toSet()
        // the chats the list shows: a contact's or a group's, with something in it (not a stranger's one line)
        val chats = main.all.count { (k, v) ->
            k.startsWith("thread_") && (v as? String)?.let { it != "[]" && it.isNotBlank() } == true &&
                k.removePrefix("thread_").let { it.startsWith("g:") || it in contactIds }
        }
        val manifest = JSONObject()
            .put("v", 1).put("platform", "android").put("made", System.currentTimeMillis())
            .put("files_dir", ctx.filesDir.path)
            .put("name", identity?.optString("name").orEmpty())
            .put("chats", chats)
            .put("contacts", contacts.length())
            .put("files", files.size).put("bytes", total)

        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val prefix = ByteArray(8).also { SecureRandom().nextBytes(it) }
        val header = JSONObject()
            .put("v", 1).put("kdf", "pbkdf2-sha256").put("rounds", ROUNDS)
            .put("salt", b64(salt)).put("nonce", b64(prefix)).put("chunk", CHUNK)
            .toString().toByteArray(Charsets.UTF_8)
        state.value = BackupState.Working("Locking with your password…", 0f)
        val key = deriveKey(password, salt, ROUNDS)

        val raw = ctx.contentResolver.openOutputStream(to, "w") ?: throw BackupError("That place can't be written to. Pick another.")
        var written = 0L
        val counted = object : OutputStream() {
            override fun write(b: Int) { raw.write(b); written++ }
            override fun write(b: ByteArray, off: Int, len: Int) { raw.write(b, off, len); written += len }
            override fun flush() = raw.flush()
            override fun close() = raw.close()
        }
        BufferedOutputStream(counted, 1 shl 16).use { out ->
            out.write(MAGIC.toByteArray(Charsets.US_ASCII))
            writeU32(out, header.size)
            out.write(header)
            val sealed = SealedOut(out, key, prefix, header)
            entry(sealed, "manifest.json", manifest.toString().toByteArray(Charsets.UTF_8))
            for (name in prefNames) {
                entry(sealed, "prefs/$name.json", prefsJson(ctx, name).toString().toByteArray(Charsets.UTF_8))
            }
            var done = 0L
            val buf = ByteArray(1 shl 16)
            for ((rel, f) in files) {
                val size = f.length()
                entryHead(sealed, "files/$rel", size)
                var left = size
                f.inputStream().use { inp ->
                    while (left > 0) {
                        val k = inp.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                        if (k < 0) throw BackupError("A file changed while it was being backed up. Try again.")
                        sealed.write(buf, 0, k)
                        left -= k
                        done += k
                        state.value = BackupState.Working("Backing up… ${(done * 100 / total)}%", done.toFloat() / total)
                    }
                }
            }
            sealed.write(0) // the end
            sealed.finish()
        }
        return written
    }

    private fun prefsJson(ctx: Context, name: String): JSONObject {
        val o = JSONObject()
        for ((k, v) in ctx.getSharedPreferences(name, Context.MODE_PRIVATE).all) {
            val typed = when (v) {
                is String -> JSONArray().put("s").put(v)
                is Boolean -> JSONArray().put("b").put(v)
                is Int -> JSONArray().put("i").put(v)
                is Long -> JSONArray().put("l").put(v)
                is Float -> JSONArray().put("f").put(v.toDouble())
                is Set<*> -> JSONArray().put("ss").put(JSONArray(v.filterIsInstance<String>()))
                else -> null
            }
            if (typed != null) o.put(k, typed)
        }
        return o
    }

    // ── restoring one ──

    /** Open a backup with its password and read what it says about itself (nothing changes yet). */
    fun peek(ctx: Context, from: Uri, password: String, onResult: (Result<Pair<BackupInfo, ByteArray>>) -> Unit) {
        if (busy) return
        val app = ctx.applicationContext
        state.value = BackupState.Working("Opening the backup…", 0f)
        scope.launch {
            val r = runCatching {
                open(app, from).use { inp ->
                    val (header, prefix, salt, rounds) = readHeader(inp)
                    val key = deriveKey(password, salt, rounds)
                    val sealed = SealedIn(inp, key, prefix, header)
                    val (name, data) = readEntry(sealed) ?: throw damaged()
                    if (name != "manifest.json") throw damaged()
                    infoOf(JSONObject(String(data, Charsets.UTF_8))) to key
                }
            }
            state.value = BackupState.Idle
            withContext(Dispatchers.Main) { onResult(r) }
        }
    }

    /** Replace everything on this phone with the backup, then start the app again. */
    fun restore(ctx: Context, from: Uri, key: ByteArray) {
        if (busy) return
        val app = ctx.applicationContext
        state.value = BackupState.Working("Checking the backup…", 0f)
        scope.launch {
            val stage = File(app.filesDir.parentFile, "restore-tmp")
            try {
                stage.deleteRecursively()
                stage.mkdirs()
                val total = sizeOf(app, from).coerceAtLeast(1)
                var read = 0L
                val prefs = LinkedHashMap<String, JSONObject>()
                var manifest: JSONObject? = null
                open(app, from).use { raw ->
                    val counted = object : InputStream() {
                        override fun read(): Int = raw.read().also { if (it >= 0) read++ }
                        override fun read(b: ByteArray, off: Int, len: Int): Int = raw.read(b, off, len).also { if (it > 0) read += it }
                    }
                    val (header, prefix, _, _) = readHeader(counted)
                    val sealed = SealedIn(counted, key, prefix, header)
                    val buf = ByteArray(1 shl 16)
                    while (true) {
                        val kind = sealed.read()
                        if (kind == 0) break
                        if (kind != 1) throw damaged()
                        val name = String(readN(sealed, readU16(sealed)), Charsets.UTF_8)
                        val size = readU64(sealed)
                        when {
                            name == "manifest.json" || name.startsWith("prefs/") -> {
                                if (size > 256L shl 20) throw damaged()
                                val text = String(readN(sealed, size.toInt()), Charsets.UTF_8)
                                if (name == "manifest.json") {
                                    manifest = JSONObject(text)
                                    if (manifest?.optString("platform") != "android") throw BackupError(otherPhone(manifest))
                                } else {
                                    val pref = name.removePrefix("prefs/").removeSuffix(".json")
                                    if (!safeName(pref)) throw damaged()
                                    prefs[pref] = JSONObject(text)
                                }
                            }
                            name.startsWith("files/") -> {
                                val rel = name.removePrefix("files/")
                                if (!safePath(rel)) throw damaged()
                                val f = File(stage, "files/$rel")
                                f.parentFile?.mkdirs()
                                var left = size
                                f.outputStream().use { out ->
                                    while (left > 0) {
                                        val k = sealed.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                                        if (k < 0) throw cutShort()
                                        out.write(buf, 0, k)
                                        left -= k
                                        state.value = BackupState.Working("Restoring… ${(read * 100 / total).coerceAtMost(99)}%", read.toFloat() / total)
                                    }
                                }
                            }
                            else -> skip(sealed, size) // something a newer app wrote
                        }
                    }
                    sealed.finishRead()
                }
                val m = manifest ?: throw damaged()
                state.value = BackupState.Working("Putting it in place…", 1f)
                commit(app, stage, prefs, m.optString("files_dir"))
                stage.deleteRecursively()
                withContext(Dispatchers.Main) { restartApp(app) }
            } catch (e: Throwable) {
                android.util.Log.w("Backup", "restore failed", e)
                stage.deleteRecursively()
                state.value = BackupState.Failed((e as? BackupError)?.message ?: "The backup couldn't be restored. Nothing on this phone was changed.")
            }
        }
    }

    /** The backup has been read whole and checked: now (and only now) this phone's things are replaced. */
    private fun commit(ctx: Context, stage: File, prefs: Map<String, JSONObject>, oldFilesDir: String) {
        val newFilesDir = ctx.filesDir.path
        // paths to the chats' files are stored whole (and escaped in JSON): point them here
        fun fix(s: String): String =
            if (oldFilesDir.isEmpty() || oldFilesDir == newFilesDir) s
            else s.replace(oldFilesDir, newFilesDir).replace(oldFilesDir.replace("/", "\\/"), newFilesDir.replace("/", "\\/"))
        // the files first: the old folders aside, the backup's in, then the old ones gone
        val aside = ArrayList<Pair<File, File>>()
        for (d in FILE_DIRS) {
            val cur = File(ctx.filesDir, d)
            if (!cur.exists()) continue
            val old = File(ctx.filesDir, "$d.old-restore").also { it.deleteRecursively() }
            if (!cur.renameTo(old)) {
                aside.forEach { (was, moved) -> moved.renameTo(was) } // put back what had moved
                throw BackupError("This phone's files couldn't be moved aside. Nothing was changed.")
            }
            aside += cur to old
        }
        val staged = File(stage, "files")
        staged.listFiles()?.forEach { child ->
            val target = File(ctx.filesDir, child.name)
            target.deleteRecursively()
            if (!child.renameTo(target)) child.copyRecursively(target, overwrite = true)
        }
        aside.forEach { it.second.deleteRecursively() }
        // then every preferences file: emptied, and the backup's written in
        val current = File(ctx.filesDir.parentFile, "shared_prefs").listFiles()?.filter { it.name.endsWith(".xml") }
            ?.map { it.name.removeSuffix(".xml") }.orEmpty()
        for (name in (current + prefs.keys).toSet()) {
            if (name in SKIP_PREFS || name == PREFS) continue
            val e = ctx.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear()
            prefs[name]?.let { o ->
                for (k in o.keys()) {
                    val t = o.optJSONArray(k) ?: continue
                    when (t.optString(0)) {
                        "s" -> e.putString(k, fix(t.optString(1)))
                        "b" -> e.putBoolean(k, t.optBoolean(1))
                        "i" -> e.putInt(k, t.optInt(1))
                        "l" -> e.putLong(k, t.optLong(1))
                        "f" -> e.putFloat(k, t.optDouble(1).toFloat())
                        "ss" -> e.putStringSet(k, t.optJSONArray(1)?.let { a -> (0 until a.length()).map { fix(a.optString(it)) }.toSet() } ?: emptySet())
                    }
                }
            }
            e.commit()
        }
    }

    /** The app opens again from the start, reading everything restored. */
    private fun restartApp(ctx: Context) {
        val launch = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName) ?: return
        val again = Intent.makeRestartActivityTask(launch.component)
        ctx.startActivity(again)
        Runtime.getRuntime().exit(0)
    }

    // ── the file's layout ──

    private data class Header(val bytes: ByteArray, val prefix: ByteArray, val salt: ByteArray, val rounds: Int)

    private fun readHeader(inp: InputStream): Header {
        val magic = try { readN(inp, MAGIC.length) } catch (_: Throwable) { throw notBackup() }
        if (String(magic, Charsets.US_ASCII) != MAGIC) throw notBackup()
        val len = readU32(inp)
        if (len <= 0 || len > 4096) throw notBackup()
        val bytes = readN(inp, len)
        val h = runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull() ?: throw notBackup()
        if (h.optInt("v") != 1 || h.optString("kdf") != "pbkdf2-sha256") throw BackupError("This backup was made by a newer Soonloop. Update the app, then restore.")
        val salt = unb64(h.optString("salt"))
        val prefix = unb64(h.optString("nonce"))
        val rounds = h.optInt("rounds")
        if (salt.size < 16 || prefix.size != 8 || rounds < 100_000 || rounds > 10_000_000 || h.optInt("chunk") != CHUNK) throw notBackup()
        return Header(bytes, prefix, salt, rounds)
    }

    /** The plain bytes, sealed in chunks as they come. */
    private class SealedOut(
        private val out: OutputStream,
        key: ByteArray,
        private val prefix: ByteArray,
        private val header: ByteArray,
    ) : OutputStream() {
        private val key = SecretKeySpec(key, "AES")
        private val buf = ByteArray(CHUNK)
        private var n = 0
        private var counter = 0L

        override fun write(b: Int) {
            if (n == CHUNK) seal(false)
            buf[n++] = b.toByte()
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            var o = off
            var left = len
            while (left > 0) {
                if (n == CHUNK) seal(false)
                val k = minOf(left, CHUNK - n)
                System.arraycopy(b, o, buf, n, k)
                n += k
                o += k
                left -= k
            }
        }

        private fun seal(last: Boolean) {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, nonce(prefix, counter++)))
            c.updateAAD(header)
            c.updateAAD(byteArrayOf(if (last) 1 else 0))
            val ct = c.doFinal(buf, 0, n)
            writeU32(out, ct.size or (if (last) LAST_BIT else 0))
            out.write(ct)
            n = 0
        }

        /** The last chunk (it may be empty): without it the file reads as cut short. */
        fun finish() = seal(true)
    }

    /** The plain bytes back, a chunk at a time, each checked before any of it is used. */
    private class SealedIn(
        private val inp: InputStream,
        key: ByteArray,
        private val prefix: ByteArray,
        private val header: ByteArray,
    ) : InputStream() {
        private val key = SecretKeySpec(key, "AES")
        private var buf = ByteArray(0)
        private var pos = 0
        private var counter = 0L
        private var ended = false

        private fun next(): Boolean {
            if (ended) return false
            val word = try { readU32(inp) } catch (_: EOFException) { throw cutShort() }
            val last = word and LAST_BIT != 0
            val len = word and LAST_BIT.inv()
            if (len < TAG_BYTES || len > CHUNK + TAG_BYTES) throw damaged()
            val ct = try { readN(inp, len) } catch (_: EOFException) { throw cutShort() }
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, nonce(prefix, counter)))
            c.updateAAD(header)
            c.updateAAD(byteArrayOf(if (last) 1 else 0))
            buf = try {
                c.doFinal(ct)
            } catch (_: AEADBadTagException) {
                throw if (counter == 0L) BackupError("That password doesn't open this backup.") else damaged()
            }
            counter++
            pos = 0
            if (last) ended = true
            return true
        }

        override fun read(): Int {
            while (pos >= buf.size) if (!next()) return -1
            return buf[pos++].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            while (pos >= buf.size) if (!next()) return -1
            val k = minOf(len, buf.size - pos)
            System.arraycopy(buf, pos, b, off, k)
            pos += k
            return k
        }

        /** After the end entry: the last chunk must have come, with nothing after it. */
        fun finishRead() {
            while (!ended && pos >= buf.size) if (!next()) break
            if (!ended || pos < buf.size || inp.read() != -1) throw damaged()
        }
    }

    private fun entryHead(out: OutputStream, name: String, size: Long) {
        val n = name.toByteArray(Charsets.UTF_8)
        out.write(1)
        out.write(n.size shr 8 and 0xff)
        out.write(n.size and 0xff)
        out.write(n)
        for (i in 7 downTo 0) out.write((size shr (8 * i)).toInt() and 0xff)
    }

    private fun entry(out: OutputStream, name: String, data: ByteArray) {
        entryHead(out, name, data.size.toLong())
        out.write(data)
    }

    /** One small entry (the manifest), or null at the end. */
    private fun readEntry(inp: InputStream): Pair<String, ByteArray>? {
        val kind = inp.read()
        if (kind == 0 || kind < 0) return null
        if (kind != 1) throw damaged()
        val name = String(readN(inp, readU16(inp)), Charsets.UTF_8)
        val size = readU64(inp)
        if (size > 1L shl 20) throw damaged()
        return name to readN(inp, size.toInt())
    }

    // ── small helpers ──

    private fun infoOf(m: JSONObject) = BackupInfo(
        name = m.optString("name"), made = m.optLong("made"), platform = m.optString("platform"),
        chats = m.optInt("chats"), contacts = m.optInt("contacts"), files = m.optInt("files"), bytes = m.optLong("bytes"),
    )

    private fun otherPhone(m: JSONObject?) =
        if (m?.optString("platform") == "ios") "This backup was made on an iPhone. An Android phone can't restore it yet."
        else "This backup is from another kind of phone. It can't be restored here yet."

    private fun notBackup() = BackupError("This isn't a Soonloop backup file.")
    private fun damaged() = BackupError("This backup file is damaged. Nothing on this phone was changed.")
    private fun cutShort() = BackupError("This backup file is incomplete (cut short). Nothing on this phone was changed.")

    private fun safeName(s: String) = s.isNotEmpty() && s.length <= 128 && s.all { it.isLetterOrDigit() || it == '_' || it == '-' || it == '.' } && s != "." && s != ".."
    private fun safePath(p: String) = p.isNotEmpty() && p.length <= 1024 && !p.startsWith("/") && !p.contains('\\') &&
        p.split('/').all { it.isNotEmpty() && it != "." && it != ".." } && p.substringBefore('/') in FILE_DIRS

    private fun open(ctx: Context, uri: Uri): InputStream =
        BufferedInputStream(ctx.contentResolver.openInputStream(uri) ?: throw BackupError("That file can't be opened."), 1 shl 16)

    private fun sizeOf(ctx: Context, uri: Uri): Long = runCatching {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else 0L
        } ?: 0L
    }.getOrDefault(0L)

    private fun skip(inp: InputStream, size: Long) {
        val buf = ByteArray(1 shl 16)
        var left = size
        while (left > 0) {
            val k = inp.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (k < 0) throw cutShort()
            left -= k
        }
    }

    internal fun deriveKey(password: String, salt: ByteArray, rounds: Int): ByteArray {
        // PBKDF2-HMAC-SHA256, one 32-byte block (Android 7 has no PBKDF2WithHmacSHA256)
        val pw = Normalizer.normalize(password, Normalizer.Form.NFC).toByteArray(Charsets.UTF_8)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(pw, "HmacSHA256"))
        mac.update(salt)
        mac.update(byteArrayOf(0, 0, 0, 1))
        var u = mac.doFinal()
        val t = u.copyOf()
        for (r in 1 until rounds) {
            u = mac.doFinal(u)
            for (i in t.indices) t[i] = (t[i].toInt() xor u[i].toInt()).toByte()
        }
        return t
    }

    private fun nonce(prefix: ByteArray, counter: Long): ByteArray {
        val n = ByteArray(12)
        System.arraycopy(prefix, 0, n, 0, 8)
        for (i in 0 until 4) n[8 + i] = (counter shr (8 * (3 - i))).toByte()
        return n
    }

    private fun writeU32(out: OutputStream, v: Int) {
        out.write(v ushr 24 and 0xff)
        out.write(v ushr 16 and 0xff)
        out.write(v ushr 8 and 0xff)
        out.write(v and 0xff)
    }

    private fun readN(inp: InputStream, n: Int): ByteArray {
        val b = ByteArray(n)
        var off = 0
        while (off < n) {
            val k = inp.read(b, off, n - off)
            if (k < 0) throw EOFException()
            off += k
        }
        return b
    }

    private fun readU16(inp: InputStream): Int {
        val b = readN(inp, 2)
        return (b[0].toInt() and 0xff shl 8) or (b[1].toInt() and 0xff)
    }

    private fun readU32(inp: InputStream): Int {
        val b = readN(inp, 4)
        return (b[0].toInt() and 0xff shl 24) or (b[1].toInt() and 0xff shl 16) or (b[2].toInt() and 0xff shl 8) or (b[3].toInt() and 0xff)
    }

    private fun readU64(inp: InputStream): Long {
        val b = readN(inp, 8)
        var v = 0L
        for (x in b) v = (v shl 8) or (x.toLong() and 0xff)
        if (v < 0) throw damaged()
        return v
    }

    private fun b64(b: ByteArray) = android.util.Base64.encodeToString(b, android.util.Base64.NO_WRAP)
    private fun unb64(s: String) = runCatching { android.util.Base64.decode(s, android.util.Base64.NO_WRAP) }.getOrDefault(ByteArray(0))
}

/** "24 MB", "1.2 GB": a backup's size. */
private fun backupSize(bytes: Long): String = when {
    bytes >= 1L shl 30 -> String.format(Locale.US, "%.1f GB", bytes / (1L shl 30).toDouble())
    bytes >= 1L shl 20 -> String.format(Locale.US, "%.0f MB", bytes / (1L shl 20).toDouble())
    else -> "${(bytes / 1024).coerceAtLeast(1)} KB"
}

private fun backupWhen(ms: Long): String = SimpleDateFormat("EEE d MMM yyyy, h:mm a", Locale.UK).format(Date(ms))

// ───────────────────────────── the screen ─────────────────────────────────────

/** Settings → Backup: make a backup, or restore one (a new phone). */
@Composable
internal fun BackupScreen(onBack: () -> Unit, busyElsewhere: () -> String?, startWithRestore: Boolean = false) {
    SystemBars(ScreenBg, darkIcons = true)
    val ctx = LocalContext.current
    val state by Backup.state.collectAsState()
    var last by remember { mutableStateOf(Backup.last(ctx)) }
    // making one: the password, then where to save it
    var askNewPassword by remember { mutableStateOf(false) }
    var newPassword by remember { mutableStateOf("") }
    // restoring one: the file, its password, then what it is and "Restore?"
    var restoreFrom by remember { mutableStateOf<Uri?>(null) }
    var opened by remember { mutableStateOf<Pair<BackupInfo, ByteArray>?>(null) }
    var openError by remember { mutableStateOf<String?>(null) }

    val saveTo = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val pw = newPassword
        newPassword = ""
        if (uri != null && pw.isNotEmpty()) Backup.make(ctx, uri, pw)
    }
    val pickFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            openError = null
            restoreFrom = uri
        }
    }
    val working = state as? BackupState.Working
    BackHandler(enabled = working == null, onBack = onBack)
    // from "Restore from a backup" on a new phone's empty chat list: straight to picking the file
    androidx.compose.runtime.LaunchedEffect(Unit) {
        if (startWithRestore && working == null && busyElsewhere() == null) {
            Backup.state.value = BackupState.Idle
            pickFile.launch(arrayOf("*/*"))
        }
    }
    if (state is BackupState.Done) last = Backup.last(ctx)

    Column(Modifier.fillMaxSize().background(ScreenBg)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack, enabled = working == null) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = if (working == null) Ink else Sub)
            }
            Text("Backup", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = Ink)
        }
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 22.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.height(12.dp))
            Box(Modifier.size(76.dp).clip(CircleShape).background(Color(0xFFE8F3FE)), contentAlignment = Alignment.Center) {
                Icon(Icons.Outlined.Backup, null, tint = Blue, modifier = Modifier.size(38.dp))
            }
            Spacer(Modifier.height(16.dp))
            Text("Keep your chats safe", fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = Ink, textAlign = TextAlign.Center)
            Spacer(Modifier.height(8.dp))
            Text(
                "One file with everything on this phone: your ID, contacts, chats, groups, photos, videos and files. " +
                    "It is locked with a password you choose. Keep it in Google Drive, on a computer, or anywhere safe.",
                fontSize = 15.sp, color = Sub, textAlign = TextAlign.Center, lineHeight = 21.sp,
            )
            Spacer(Modifier.height(20.dp))
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Color(0xFFF4F6F8)).padding(16.dp),
            ) {
                Text("Last backup", fontSize = 13.sp, color = Sub)
                Spacer(Modifier.height(3.dp))
                Text(
                    last?.let { (at, bytes) -> "${backupWhen(at)} · ${backupSize(bytes)}" } ?: "No backup made on this phone yet",
                    fontSize = 16.sp, color = Ink,
                )
            }
            Spacer(Modifier.height(18.dp))

            if (working != null) {
                Text(working.label, fontSize = 15.sp, color = Ink)
                Spacer(Modifier.height(10.dp))
                if (working.fraction > 0f) {
                    LinearProgressIndicator(progress = { working.fraction }, modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)), color = Blue, trackColor = Hair)
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)), color = Blue, trackColor = Hair)
                }
                Spacer(Modifier.height(8.dp))
                Text("Keep Soonloop open until it finishes.", fontSize = 13.sp, color = Sub)
            } else {
                (state as? BackupState.Done)?.let {
                    Text(it.message, fontSize = 15.sp, color = Green, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(12.dp))
                }
                (state as? BackupState.Failed)?.let {
                    Text(it.message, fontSize = 15.sp, color = Color(0xFFE0403A), textAlign = TextAlign.Center)
                    Spacer(Modifier.height(12.dp))
                }
                BigButton("Back up now", filled = true) {
                    val why = busyElsewhere()
                    if (why != null) {
                        android.widget.Toast.makeText(ctx, why, android.widget.Toast.LENGTH_SHORT).show()
                    } else {
                        Backup.state.value = BackupState.Idle
                        askNewPassword = true
                    }
                }
                Spacer(Modifier.height(10.dp))
                BigButton("Restore from a backup", filled = false) {
                    val why = busyElsewhere()
                    if (why != null) {
                        android.widget.Toast.makeText(ctx, why, android.widget.Toast.LENGTH_SHORT).show()
                    } else {
                        Backup.state.value = BackupState.Idle
                        pickFile.launch(arrayOf("*/*"))
                    }
                }
            }
            Spacer(Modifier.height(26.dp))
            Note(Icons.Outlined.PhoneAndroid, "Moving to a new phone", "Back up here, install Soonloop on the new phone, then tap Restore there and pick this file. Use your ID on one phone at a time.")
            Spacer(Modifier.height(14.dp))
            Note(Icons.Outlined.Lock, "Only your password opens it", "The password can't be reset or recovered. Without it nobody can open the backup, not even us.")
            Spacer(Modifier.height(40.dp))
        }
    }

    if (askNewPassword) NewPasswordDialog(
        onCancel = { askNewPassword = false },
        onDone = { pw ->
            askNewPassword = false
            newPassword = pw
            val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
            saveTo.launch("Soonloop backup $day.skybak")
        },
    )
    restoreFrom?.let { uri ->
        if (opened == null) OpenPasswordDialog(
            error = openError,
            busy = working != null,
            onCancel = { restoreFrom = null; openError = null },
            onDone = { pw ->
                openError = null
                Backup.peek(ctx, uri, pw) { r ->
                    r.onSuccess { opened = it }.onFailure { e ->
                        openError = (e as? BackupError)?.message ?: "This file can't be opened."
                    }
                }
            },
        )
    }
    opened?.let { (info, key) ->
        val other = info.platform != "android"
        AlertDialog(
            onDismissRequest = { opened = null; restoreFrom = null },
            title = { Text(if (other) "Can't restore this backup" else "Restore this backup?") },
            text = {
                Text(
                    if (other) {
                        if (info.platform == "ios") "It was made on an iPhone. An Android phone can't restore it yet." else "It was made on another kind of phone."
                    } else {
                        "${info.name.ifBlank { "Your ID" }} · ${backupWhen(info.made)}\n" +
                            "${info.chats} chats · ${info.contacts} contacts · ${info.files} files (${backupSize(info.bytes)})\n\n" +
                            "Everything on this phone is replaced by the backup, including the ID it has now. Soonloop starts again when it's done."
                    },
                )
            },
            confirmButton = {
                if (!other) TextButton(onClick = {
                    val from = restoreFrom
                    opened = null
                    restoreFrom = null
                    if (from != null) Backup.restore(ctx, from, key)
                }) { Text("Restore", color = Color(0xFFE0403A), fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = {
                TextButton(onClick = { opened = null; restoreFrom = null }) { Text(if (other) "OK" else "Cancel", color = Sub) }
            },
        )
    }
}

@Composable
private fun BigButton(label: String, filled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
            .background(if (filled) Blue else Color.White)
            .border(1.dp, if (filled) Blue else Color(0xFFD5DAE0), RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 15.dp),
        contentAlignment = Alignment.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(if (filled) Icons.Outlined.Backup else Icons.Outlined.Restore, null, tint = if (filled) Color.White else Blue, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Text(label, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = if (filled) Color.White else Blue)
        }
    }
}

@Composable
private fun Note(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, body: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Icon(icon, null, tint = Sub, modifier = Modifier.size(22.dp).padding(top = 1.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Ink)
            Spacer(Modifier.height(2.dp))
            Text(body, fontSize = 14.sp, color = Sub, lineHeight = 19.sp)
        }
    }
}

private const val MIN_PASSWORD = 8

@Composable
private fun PasswordField(value: String, label: String, onChange: (String) -> Unit) {
    var show by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        visualTransformation = if (show) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        trailingIcon = {
            IconButton(onClick = { show = !show }) {
                Icon(if (show) Icons.Filled.VisibilityOff else Icons.Filled.Visibility, if (show) "Hide password" else "Show password", tint = Sub)
            }
        },
        colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = Blue, focusedLabelColor = Blue, cursorColor = Blue),
        modifier = Modifier.fillMaxWidth(),
    )
}

/** A new backup's password, typed twice. */
@Composable
private fun NewPasswordDialog(onCancel: () -> Unit, onDone: (String) -> Unit) {
    var a by remember { mutableStateOf("") }
    var b by remember { mutableStateOf("") }
    val ok = a.length >= MIN_PASSWORD && a == b
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("Choose a password") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("At least $MIN_PASSWORD characters. You'll need it to restore. It can't be reset.", fontSize = 14.sp, color = Sub)
                PasswordField(a, "Password") { a = it }
                PasswordField(b, "Type it again") { b = it }
                if (b.isNotEmpty() && a != b) Text("The two don't match yet.", fontSize = 13.sp, color = Color(0xFFE0403A))
            }
        },
        confirmButton = {
            TextButton(onClick = { onDone(a) }, enabled = ok) {
                Text("Next", color = if (ok) Blue else Sub, fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text("Cancel", color = Sub) } },
    )
}

/** The password of the backup being restored. */
@Composable
private fun OpenPasswordDialog(error: String?, busy: Boolean, onCancel: () -> Unit, onDone: (String) -> Unit) {
    var pw by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = { if (!busy) onCancel() },
        title = { Text("Backup password") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("The password chosen when this backup was made.", fontSize = 14.sp, color = Sub)
                PasswordField(pw, "Password") { pw = it }
                if (busy) Text("Opening…", fontSize = 13.sp, color = Sub)
                error?.let { Text(it, fontSize = 13.sp, color = Color(0xFFE0403A)) }
            }
        },
        confirmButton = {
            TextButton(onClick = { onDone(pw) }, enabled = pw.isNotEmpty() && !busy) {
                Text("Open", color = if (pw.isNotEmpty() && !busy) Blue else Sub, fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = { TextButton(onClick = onCancel, enabled = !busy) { Text("Cancel", color = Sub) } },
    )
}

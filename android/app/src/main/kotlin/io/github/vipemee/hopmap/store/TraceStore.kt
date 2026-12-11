package io.github.vipemee.hopmap.store

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Local store for the personal trace (filtered + raw), the diagnostic event log and the offline
 * queue (work plan A0-2). Replaces whole-JSON blobs in EncryptedSharedPreferences, which were
 * decrypted, parsed and rewritten in full on every fix, flushed on the main thread (ANRs) and
 * lost points under concurrent read-modify-write.
 *
 * - Plain framework SQLite (no extra dependency, no native blob: F-Droid friendly), one row per
 *   item, appended in a transaction: each point is written once.
 * - Confidentiality: every row's content is AES-256-GCM encrypted with a non-exportable
 *   Android Keystore key. What is stored readable is only: the row kind, the UTC day number
 *   (for retention purges) and a keyed HMAC of the timestamp (for de-duplication). Exact times
 *   and coordinates are never stored in clear.
 * - One SQLiteOpenHelper connection, transactions for every multi-step change: concurrent
 *   writers (service, alarm receiver, UI) no longer overwrite each other.
 */
class TraceStore private constructor(context: Context) :
    SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    companion object {
        private const val TAG = "TraceStore"
        private const val DB_NAME = "hopmap_store.db"
        private const val DB_VERSION = 1
        private const val ENC_KEY_ALIAS = "hopmap_store_enc_v1"
        private const val MAC_KEY_ALIAS = "hopmap_store_mac_v1"

        const val KIND_FILTERED = 0
        const val KIND_RAW = 1

        @Volatile private var instance: TraceStore? = null

        fun get(context: Context): TraceStore =
            instance ?: synchronized(this) {
                instance ?: TraceStore(context.applicationContext).also { instance = it }
            }

        private val TS_FORMAT = ThreadLocal.withInitial {
            java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US)
                .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
        }

        /** Epoch ms of an ISO timestamp as the app writes them, or null. */
        fun parseTs(ts: String): Long? =
            if (ts.isEmpty()) null else runCatching { TS_FORMAT.get()!!.parse(ts)?.time }.getOrNull()

        /** UTC day number (days since 1970-01-01) of an epoch ms. */
        fun dayOf(ms: Long): Long = Math.floorDiv(ms, 86_400_000L)

        fun timestampOf(feature: JSONObject): String =
            feature.optJSONObject("properties")?.optString("timestamp", "") ?: ""

        /**
         * F2-5: points in TIME order (stable). A point whose timestamp is missing or unparsable
         * keeps its place (it inherits the time of the point before it). Points inserted late
         * (drained continuous fixes, flushed queue) no longer zigzag the displayed trace.
         */
        fun sortedByTime(points: List<JSONObject>): List<JSONObject> {
            var key = Long.MIN_VALUE
            val keyed = points.map { f ->
                parseTs(timestampOf(f))?.let { key = it }
                key to f
            }
            return keyed.sortedBy { it.first }.map { it.second } // sortedBy is stable
        }
    }

    // ------------------------------------------------------------------ schema

    override fun onCreate(db: SQLiteDatabase) {
        // trace: kind 0 = filtered (displayed), 1 = raw (every measurement + events).
        // day = UTC day of the point (NULL if its timestamp is unparsable), tsh = HMAC(ts) for
        // de-duplication (NULL = never deduplicated), data = nonce || AES-GCM(json).
        db.execSQL(
            "CREATE TABLE trace (id INTEGER PRIMARY KEY AUTOINCREMENT, kind INTEGER NOT NULL, " +
                "day INTEGER, tsh BLOB, data BLOB NOT NULL)",
        )
        db.execSQL("CREATE INDEX trace_kind_tsh ON trace(kind, tsh)")
        db.execSQL("CREATE INDEX trace_kind_day ON trace(kind, day)")
        db.execSQL("CREATE TABLE events (id INTEGER PRIMARY KEY AUTOINCREMENT, data BLOB NOT NULL)")
        db.execSQL("CREATE TABLE pending (id INTEGER PRIMARY KEY AUTOINCREMENT, data BLOB NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // No later schema yet. Future versions migrate here, never drop user data.
    }

    override fun onConfigure(db: SQLiteDatabase) {
        db.enableWriteAheadLogging()
    }

    // ------------------------------------------------------------------ crypto

    private val keyStore: KeyStore by lazy { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } }

    private val encKey: SecretKey by lazy {
        (keyStore.getKey(ENC_KEY_ALIAS, null) as SecretKey?) ?: KeyGenerator
            .getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            .apply {
                init(
                    KeyGenParameterSpec.Builder(ENC_KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256)
                        .build(),
                )
            }.generateKey()
    }

    private val macKey: SecretKey by lazy {
        (keyStore.getKey(MAC_KEY_ALIAS, null) as SecretKey?) ?: KeyGenerator
            .getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, "AndroidKeyStore")
            .apply { init(KeyGenParameterSpec.Builder(MAC_KEY_ALIAS, KeyProperties.PURPOSE_SIGN).build()) }
            .generateKey()
    }

    private fun encrypt(plain: String): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, encKey) // Keystore picks a fresh random 12-byte IV
        return c.iv + c.doFinal(plain.toByteArray(Charsets.UTF_8))
    }

    private fun decrypt(blob: ByteArray): String? = runCatching {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, encKey, GCMParameterSpec(128, blob, 0, 12))
        String(c.doFinal(blob, 12, blob.size - 12), Charsets.UTF_8)
    }.onFailure { Log.e(TAG, "row decrypt failed (skipped)", it) }.getOrNull()

    private fun tsHash(kind: Int, ts: String): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            init(macKey)
            doFinal("$kind|$ts".toByteArray(Charsets.UTF_8))
        }.copyOf(16)

    // ------------------------------------------------------------------ trace

    /**
     * Appends a point to the trace [kind]. A point with the same timestamp replaces the previous
     * one, except points flagged reused_last_known (each reuse is a distinct recording event).
     * [retentionDays] > 0 purges older points in the same transaction.
     */
    fun appendTrace(kind: Int, geojson: String, retentionDays: Int, nowMs: Long = System.currentTimeMillis()) {
        val point = JSONObject(geojson)
        val ts = timestampOf(point)
        val keepDuplicates = point.optJSONObject("properties")?.optBoolean("reused_last_known", false) == true
        val tsMs = parseTs(ts)
        val tsh = if (ts.isNotEmpty() && !keepDuplicates) tsHash(kind, ts) else null
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (tsh != null) db.delete("trace", "kind = ? AND hex(tsh) = ?", arrayOf(kind.toString(), tsh.toHexArg()))
            db.insertOrThrow("trace", null, ContentValues().apply {
                put("kind", kind)
                if (tsMs != null) put("day", dayOf(tsMs)) else putNull("day")
                if (tsh != null) put("tsh", tsh) else putNull("tsh")
                put("data", encrypt(geojson))
            })
            if (retentionDays > 0) purgeLocked(db, kind, nowMs - retentionDays * 86_400_000L)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Deletes points of [kind] older than [cutoffMs]: whole days by index, the boundary day exactly. */
    private fun purgeLocked(db: SQLiteDatabase, kind: Int, cutoffMs: Long) {
        val cutoffDay = dayOf(cutoffMs)
        db.delete("trace", "kind = ? AND day IS NOT NULL AND day < ?", arrayOf(kind.toString(), cutoffDay.toString()))
        val stale = mutableListOf<Long>()
        db.query("trace", arrayOf("id", "data"), "kind = ? AND day = ?", arrayOf(kind.toString(), cutoffDay.toString()), null, null, null)
            .use { c ->
                while (c.moveToNext()) {
                    val json = decrypt(c.getBlob(1)) ?: continue
                    val t = parseTs(timestampOf(JSONObject(json))) ?: continue
                    if (t < cutoffMs) stale += c.getLong(0)
                }
            }
        for (id in stale) db.delete("trace", "id = ?", arrayOf(id.toString()))
    }

    /** The trace [kind] in TIME order (GeoJSON features; insertion order breaks ties, see [sortedByTime]). */
    fun loadTrace(kind: Int): JSONArray {
        val list = mutableListOf<JSONObject>()
        readableDatabase.query("trace", arrayOf("data"), "kind = ?", arrayOf(kind.toString()), null, null, "id")
            .use { c -> while (c.moveToNext()) decrypt(c.getBlob(0))?.let { runCatching { list.add(JSONObject(it)) } } }
        val out = JSONArray()
        for (f in sortedByTime(list)) out.put(f)
        return out
    }

    /** Replaces the whole trace [kind] (used once to rebuild the filtered trace from the raw one). */
    fun replaceTrace(kind: Int, points: JSONArray) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("trace", "kind = ?", arrayOf(kind.toString()))
            for (i in 0 until points.length()) {
                val f = points.optJSONObject(i) ?: continue
                val ts = timestampOf(f)
                val tsMs = parseTs(ts)
                val reused = f.optJSONObject("properties")?.optBoolean("reused_last_known", false) == true
                db.insertOrThrow("trace", null, ContentValues().apply {
                    put("kind", kind)
                    if (tsMs != null) put("day", dayOf(tsMs)) else putNull("day")
                    if (ts.isNotEmpty() && !reused) put("tsh", tsHash(kind, ts)) else putNull("tsh")
                    put("data", encrypt(f.toString()))
                })
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun clearTraces() {
        writableDatabase.delete("trace", null, null)
    }

    // ------------------------------------------------------------------ events

    /** Appends one event and keeps only the newest [cap]. */
    fun appendEvent(json: String, cap: Int) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val id = db.insertOrThrow("events", null, ContentValues().apply { put("data", encrypt(json)) })
            if (cap > 0) db.delete("events", "id <= ?", arrayOf((id - cap).toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun loadEvents(): JSONArray {
        val out = JSONArray()
        readableDatabase.query("events", arrayOf("data"), null, null, null, null, "id")
            .use { c -> while (c.moveToNext()) decrypt(c.getBlob(0))?.let { runCatching { out.put(JSONObject(it)) } } }
        return out
    }

    // ------------------------------------------------------------------ offline queue

    fun enqueuePending(geojson: String) {
        writableDatabase.insertOrThrow("pending", null, ContentValues().apply { put("data", encrypt(geojson)) })
    }

    /** Oldest queued position (row id, GeoJSON), or null when the queue is empty. */
    fun oldestPending(): Pair<Long, String>? {
        readableDatabase.query("pending", arrayOf("id", "data"), null, null, null, null, "id", "1").use { c ->
            if (!c.moveToNext()) return null
            val id = c.getLong(0)
            val json = decrypt(c.getBlob(1))
            if (json == null) { // undecryptable row (key lost): drop it instead of blocking the queue
                removePending(id)
                return oldestPending()
            }
            return id to json
        }
    }

    fun removePending(id: Long) {
        writableDatabase.delete("pending", "id = ?", arrayOf(id.toString()))
    }

    fun pendingCount(): Int =
        readableDatabase.rawQuery("SELECT COUNT(*) FROM pending", null).use { c -> if (c.moveToNext()) c.getInt(0) else 0 }

    fun loadPending(): JSONArray {
        val out = JSONArray()
        readableDatabase.query("pending", arrayOf("data"), null, null, null, null, "id")
            .use { c -> while (c.moveToNext()) decrypt(c.getBlob(0))?.let { runCatching { out.put(JSONObject(it)) } } }
        return out
    }

    /** Oldest-first (row id, geojson) of up to [limit] queued positions — for one batched upload. */
    fun pendingBatch(limit: Int): List<Pair<Long, String>> {
        val out = mutableListOf<Pair<Long, String>>()
        readableDatabase.query("pending", arrayOf("id", "data"), null, null, null, null, "id", limit.toString()).use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val json = decrypt(c.getBlob(1))
                if (json == null) removePending(id) else out += id to json
            }
        }
        return out
    }

    fun clearPending() {
        writableDatabase.delete("pending", null, null)
    }

    // ------------------------------------------------------------------ migration

    /**
     * One-time import of the legacy JSON blobs (all in one transaction). Returns true when the
     * import committed, so the caller can then delete the legacy keys.
     */
    fun importLegacy(filtered: JSONArray?, raw: JSONArray?, events: JSONArray?, pending: JSONArray?): Boolean {
        val db = writableDatabase
        db.beginTransaction()
        return try {
            fun addTrace(kind: Int, arr: JSONArray?) {
                if (arr == null) return
                for (i in 0 until arr.length()) {
                    val f = arr.optJSONObject(i) ?: continue
                    val ts = timestampOf(f)
                    val tsMs = parseTs(ts)
                    val reused = f.optJSONObject("properties")?.optBoolean("reused_last_known", false) == true
                    val tsh = if (ts.isNotEmpty() && !reused) tsHash(kind, ts) else null
                    if (tsh != null) db.delete("trace", "kind = ? AND hex(tsh) = ?", arrayOf(kind.toString(), tsh.toHexArg()))
                    db.insertOrThrow("trace", null, ContentValues().apply {
                        put("kind", kind)
                        if (tsMs != null) put("day", dayOf(tsMs)) else putNull("day")
                        if (tsh != null) put("tsh", tsh) else putNull("tsh")
                        put("data", encrypt(f.toString()))
                    })
                }
            }
            addTrace(KIND_FILTERED, filtered)
            addTrace(KIND_RAW, raw)
            events?.let { for (i in 0 until it.length()) it.optJSONObject(i)?.let { e -> db.insertOrThrow("events", null, ContentValues().apply { put("data", encrypt(e.toString())) }) } }
            pending?.let { for (i in 0 until it.length()) it.optJSONObject(i)?.let { p -> db.insertOrThrow("pending", null, ContentValues().apply { put("data", encrypt(p.toString())) }) } }
            db.setTransactionSuccessful()
            true
        } catch (e: Exception) {
            Log.e(TAG, "legacy import failed (legacy data kept, retried next start)", e)
            false
        } finally {
            db.endTransaction()
        }
    }

    // SQLite compares BLOB = BLOB; a hex literal argument would be TEXT, so match on hex(tsh).
    private fun ByteArray.toHexArg(): String = joinToString("") { "%02X".format(it) }
}

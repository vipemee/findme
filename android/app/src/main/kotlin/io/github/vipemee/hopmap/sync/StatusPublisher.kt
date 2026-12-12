package io.github.vipemee.hopmap.sync

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.BatteryManager
import android.os.PowerManager
import androidx.core.content.ContextCompat
import io.github.vipemee.hopmap.auth.SecureStore
import io.github.vipemee.hopmap.location.PositionPolicy
import io.github.vipemee.hopmap.util.LogFile
import io.github.vipemee.hopmap.webdav.DavCredentials
import io.github.vipemee.hopmap.webdav.WebDavClient
import org.json.JSONObject

/**
 * F10 / F6: builds the status from the phone's real state and writes it (docs/STATUS-REPORT.md).
 * Solo: `status.sealed` for the paired desktop viewer, only when something changed, the promise
 * ran out, or a watch answer carries a fresh fix. Group: [groupProperty] rides in the position payload.
 */
object StatusPublisher {

    private const val TAG = "StatusPublisher"
    const val FILE = "status.sealed"

    class Facts(
        val permissionMissing: Boolean, val locationOff: Boolean, val recordingDisabled: Boolean,
        val batterySaver: Boolean, val offlineSince: Long, val gasp: String?,
    )

    fun facts(context: Context): Facts {
        val perm = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val locOff = try { !lm.isLocationEnabled } catch (e: Exception) { false }
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        return Facts(perm, locOff, !SecureStore.loadSharingActive(context), pm.isPowerSaveMode, SecureStore.loadOfflineSince(context), SecureStore.loadGasp(context))
    }

    /** Builds the status now. [fix] is attached only for a watch answer. */
    fun build(context: Context, nowMs: Long, fix: StatusReport.Fix? = null): StatusReport.Status {
        val f = facts(context)
        val state = StatusReport.stateOf(SecureStore.loadMovementClass(context))
        val stillSince = SecureStore.loadStillSinceMs(context)
        val night = SecureStore.loadNightModeEnabled(context) && state == "still" && stillSince > 0L &&
            nowMs - stillSince >= SecureStore.loadNightAfterMs(context)
        val watch = WatchMode.state(context)
        val watched = WatchMode.active(context, nowMs)
        val reason = StatusReport.reasonOf(
            StatusReport.ReasonInput(
                lastGasp = f.gasp != null, permissionMissing = f.permissionMissing, locationOff = f.locationOff,
                recordingDisabled = f.recordingDisabled, batterySaver = f.batterySaver, noNetwork = f.offlineSince > 0L,
                nightMode = night, still = state == "still",
            ),
        )
        if (reason != SecureStore.loadReasonCode(context)) {
            SecureStore.saveReasonCode(context, reason)
            SecureStore.saveReasonSince(context, if (reason == StatusReport.NO_NETWORK) f.offlineSince else if (reason == StatusReport.STILL || reason == StatusReport.NIGHT_QUIET) stillSince.takeIf { it > 0L } ?: nowMs else nowMs)
        }
        val declared = when {
            watched -> SecureStore.loadWatchFixIntervalMs(context)
            state == "still" -> maxOf(SecureStore.loadStatusHeartbeatMs(context), if (night) SecureStore.loadNightIntervalMs(context) else 0L)
            else -> UploadPacer.intervalMs(context, nowMs)
        }
        val last = SecureStore.loadOwnLastPosition(context)
        val lastTs = last?.let { PositionPolicy.timestampMs(it) } ?: 0L
        val lastAcc = last?.let { runCatching { JSONObject(it).getJSONObject("properties").getDouble("accuracy_m") }.getOrNull() } ?: Double.NaN
        val w = when {
            watch.leaseUntil > nowMs && watched -> StatusReport.Watch(watch.leaseReq, "active", watch.leaseUntil, watch.answeredAt)
            watch.lastOutcome.isNotEmpty() -> StatusReport.Watch(watch.leaseReq, watch.lastOutcome, watch.leaseUntil, watch.answeredAt)
            watch.leaseUntil in 1 until nowMs -> StatusReport.Watch(watch.leaseReq, "expired", watch.leaseUntil, watch.answeredAt)
            else -> null
        }
        return StatusReport.Status(
            seq = SecureStore.loadStatusSeq(context) + 1, at = nowMs, app = appVersion(context), state = state,
            stillSince = if (state == "still") stillSince else 0L, lastFixAt = lastTs, lastFixAccM = lastAcc,
            declaredMs = declared,
            nextNewsBy = StatusReport.nextNewsBy(nowMs, declared, SecureStore.loadStatusSlackPercent(context), SecureStore.loadStatusMinSlackMs(context)),
            mode = if (watched) StatusReport.WATCHED else if (night) StatusReport.NIGHT else StatusReport.NORMAL,
            reason = reason, reasonSince = SecureStore.loadReasonSince(context), gasp = f.gasp,
            watch = w, fix = fix, battery = if (SecureStore.loadStatusBattery(context)) battery(context) else null,
        )
    }

    private fun appVersion(context: Context): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
    } catch (e: Exception) { "" }

    private fun battery(context: Context): StatusReport.Battery? {
        val i = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return null
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        if (level < 0 || scale <= 0) return null
        val st = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        return StatusReport.Battery(level * 100 / scale, st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL)
    }

    /** The fresh accepted fix of the last position, when it was not sent as an answer yet. */
    fun freshFix(context: Context): StatusReport.Fix? {
        val last = SecureStore.loadOwnLastPosition(context) ?: return null
        return try {
            val o = JSONObject(last)
            val ts = PositionPolicy.timestampMs(last)
            if (ts <= SecureStore.loadWatchLastAnswerFixTs(context)) return null
            val c = o.getJSONObject("geometry").getJSONArray("coordinates")
            StatusReport.Fix(ts, c.getDouble(1), c.getDouble(0), o.getJSONObject("properties").optDouble("accuracy_m", Double.NaN))
        } catch (e: Exception) { null }
    }

    /** Group mode: the status object to put in the position payload property `hopmap_status`, or null. */
    fun groupProperty(context: Context, nowMs: Long = System.currentTimeMillis()): JSONObject? = try {
        val s = build(context, nowMs)
        JSONObject(StatusReport.toJson(s, 0))
    } catch (e: Exception) { null }

    /**
     * Solo: writes `status.sealed` when [StatusReport.needsWrite] says so, or when [answerFix] is true
     * (a watch answer: the fix of the last position, once). Counts one PUT. Never throws.
     */
    fun publishSolo(context: Context, answerFix: Boolean = false, force: Boolean = false): Boolean {
        val pass = SecureStore.loadViewerPassphrase(context) ?: return false
        val account = SecureStore.loadAccount(context) ?: return false
        return try {
            val now = System.currentTimeMillis()
            val fix = if (answerFix) freshFix(context) else null
            val next = build(context, now, fix)
            val prev = SecureStore.loadLastStatusJson(context)?.let { StatusReport.fromJson(it) }
            if (!force && fix == null && !StatusReport.needsWrite(prev, next, now)) return false
            val dav = WebDavClient()
            val creds = DavCredentials.Account(account.loginName, account.appPassword)
            val base = dav.findAccountBase(account.server, creds)
            val id = SecureStore.getOrCreateMemberId(context)
            var toWrite = next
            if (fix != null) {
                val ws = WatchMode.state(context)
                val answered = if (ws.answeredAt > 0L) ws.answeredAt else now
                if (ws.answeredAt == 0L) WatchMode.save(context, WatchRequest.withAnswered(ws, answered))
                toWrite = build(context, now, fix)
            }
            val sealed = WatchSeal.seal(WatchSeal.KIND_STATUS, StatusReport.toJson(toWrite).toByteArray(Charsets.UTF_8), pass, id)
            dav.put("${SoloSync.soloBase(base, id)}/$FILE", sealed, creds)
            SecureStore.saveStatusSeq(context, toWrite.seq)
            SecureStore.saveLastStatusJson(context, StatusReport.toJson(toWrite, 0))
            if (fix != null) SecureStore.saveWatchLastAnswerFixTs(context, fix.t)
            LogFile.log(TAG, "status written (reason=${toWrite.reason}, mode=${toWrite.mode}, answer=${fix != null})")
            true
        } catch (e: Exception) {
            LogFile.log(TAG, "status not written: ${LogFile.brief(e)}")
            false
        }
    }

    /** Group: adds the optional property `hopmap_status` to a position feature (docs/STATUS-REPORT.md section 6). */
    fun stampStatus(context: Context, geojson: String): String {
        return try {
            val prop = groupProperty(context) ?: return geojson
            val o = JSONObject(geojson)
            val p = o.optJSONObject("properties") ?: JSONObject().also { o.put("properties", it) }
            p.put("hopmap_status", prop)
            o.toString()
        } catch (e: Exception) { geojson }
    }

    /**
     * After a recording cycle: while a watch lease is active, look for a renewal or deletion (at most every
     * `watch_check_ms`) and answer with the fresh fix, at once. When the lease just ended, one final status.
     */
    fun answerIfWatched(context: Context) {
        try {
            val st = WatchMode.state(context)
            if (st.leaseUntil <= 0L) return
            val wasActive = WatchMode.active(context)
            WatchChecker.run(context)
            if (WatchMode.active(context)) {
                publishSolo(context, answerFix = true)
                val session = SecureStore.loadGroupSession(context)
                val current = SecureStore.loadOwnLastPosition(context)
                if (session != null && current != null) {
                    val engine = io.github.vipemee.hopmap.mls.MlsEngines.forGroup(session.groupId)
                    GroupSync.forSession(WebDavClient(), engine, session, SecureStore.loadAccount(context)).publishSlot(context, current)
                }
            } else if (wasActive || SecureStore.loadWatchLastAnswerFixTs(context) > 0L) {
                publishSolo(context, force = true) // the lease ended: say so once
                SecureStore.saveWatchLastAnswerFixTs(context, 0L)
            }
        } catch (e: Exception) {
            LogFile.log(TAG, "watch answer skipped: ${LogFile.brief(e)}")
        }
    }

    /** A change that must be announced at once (last gasp, location switch): solo status and, in a group, the position file. */
    fun publishNow(context: Context) {
        publishSolo(context, force = true)
        val session = SecureStore.loadGroupSession(context) ?: return
        val current = SecureStore.loadOwnLastPosition(context) ?: return
        try {
            val engine = io.github.vipemee.hopmap.mls.MlsEngines.forGroup(session.groupId)
            GroupSync.forSession(WebDavClient(), engine, session, SecureStore.loadAccount(context)).publishSlot(context, current)
        } catch (e: Exception) {
            LogFile.log(TAG, "group status not sent: ${LogFile.brief(e)}")
        }
    }

    /** Deletes the status and the request files of this device (unpair, delete all my trace). Best effort. */
    fun deleteFiles(solo: SoloSync) {
        runCatching { solo.deleteFile(FILE) }
        runCatching { solo.deleteFile(WatchChecker.SOLO_FILE) }
    }

    /** Called after a slot or a cycle that reached the server (clears offline) or failed for lack of network (sets it). */
    fun noteNetwork(context: Context, ok: Boolean) {
        val since = SecureStore.loadOfflineSince(context)
        if (ok && since > 0L) SecureStore.saveOfflineSince(context, 0L)
        if (!ok && since == 0L) SecureStore.saveOfflineSince(context, System.currentTimeMillis())
    }


}

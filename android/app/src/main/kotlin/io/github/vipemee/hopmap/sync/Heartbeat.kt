package io.github.vipemee.hopmap.sync

import android.content.Context
import io.github.vipemee.hopmap.auth.MurenaClient
import io.github.vipemee.hopmap.auth.SecureStore
import io.github.vipemee.hopmap.location.PositionPolicy
import io.github.vipemee.hopmap.mls.MlsEngines
import io.github.vipemee.hopmap.util.LogFile
import io.github.vipemee.hopmap.webdav.DavCredentials
import io.github.vipemee.hopmap.webdav.WebDavClient
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Stopped-motion heartbeat: when the phone has not moved, taking a GPS fix is the
 * battery-costly part — re-publishing the last known point is only a small network PUT.
 * So the shared position's DATETIME can be refreshed much more often than a true GPS
 * fix (separate user setting, "stopped heartbeat" preset): the group sees a fresh
 * "last seen" timestamp while the coordinates stay the kept point.
 *
 * The kept point is re-stamped with the current time in [PositionPolicy.PROP_REPLACED_TIMESTAMP]
 * (exactly what PositionPolicy does when a fresh fix is rejected in favor of a kept point),
 * so receivers show "now" as the datetime. No new trace point is recorded — a heartbeat
 * is not a measurement.
 */
object Heartbeat {

    private const val TAG = "Heartbeat"

    private fun isoNowUtcMillis(): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(Date())

    /**
     * Re-publishes the displayed current position with a fresh replaced_timestamp,
     * to the group shared folder (pos/<memberId>.bin) and to the solo private folder
     * (pos.bin). Best effort — network errors are logged, not thrown.
     */
    fun publish(context: Context) {
        val current = SecureStore.loadOwnLastPosition(context) ?: return
        val stamped = try {
            val o = JSONObject(current)
            val p = o.optJSONObject("properties") ?: JSONObject().also { o.put("properties", it) }
            // A2-6: keep the real measurement time apart, so receivers can tell "phone alive"
            // from "position fresh" (a phone without a fix must not look fresh).
            p.put(PositionPolicy.PROP_LAST_FIX_TS, PositionPolicy.displayTimestamp(p))
            p.put(PositionPolicy.PROP_REPLACED_TIMESTAMP, isoNowUtcMillis())
            o.toString()
        } catch (e: Exception) {
            LogFile.log(TAG, "heartbeat: unparseable cached position: ${LogFile.brief(e)}")
            return
        }
        val account: MurenaClient.AppCredentials? = SecureStore.loadAccount(context)
        val session = SecureStore.loadGroupSession(context)
        if (session != null) {
            runCatching {
                GroupSync.forSession(WebDavClient(), MlsEngines.forGroup(session.groupId), session, account)
                    .publishHeartbeat(context, stamped)
            }.onFailure { LogFile.log(TAG, "heartbeat group failed: ${LogFile.brief(it)}") }
        }
        if (account != null) {
            runCatching {
                val base = WebDavClient().findAccountBase(
                    account.server,
                    DavCredentials.Account(account.loginName, account.appPassword),
                )
                SoloSync.prepare(context, WebDavClient(), account, base, SecureStore.getOrCreateMemberId(context))
                    .publishHeartbeat(context, stamped)
            }.onFailure { LogFile.log(TAG, "heartbeat solo failed: ${LogFile.brief(it)}") }
        }
        if (session != null || account != null) {
            LogFile.log(TAG, "heartbeat: shared position datetime refreshed (no GPS fix)")
        }
    }

    /**
     * True when a heartbeat is due and a full GPS cycle is not yet: stopped state,
     * heartbeat due timestamp reached, fix due timestamp still in the future, and a
     * displayed position exists to re-publish.
     */
    fun isDue(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        val state = io.github.vipemee.hopmap.location.MovementState.fromLabel(SecureStore.loadMovementClass(context))
        // A1-12: with the fixed upload schedule, every slot already re-uploads the position.
        if (UploadPacer.enabled(context)) return false
        return state == io.github.vipemee.hopmap.location.MovementState.STOPPED &&
            nowMs >= SecureStore.loadNextHbDueTs(context) &&
            nowMs < SecureStore.loadNextFixDueTs(context) &&
            SecureStore.loadOwnLastPosition(context) != null
    }
}

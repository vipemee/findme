package io.github.vipemee.hopmap.sync

import android.content.Context
import android.os.Build
import android.os.PowerManager
import io.github.vipemee.hopmap.auth.SecureStore
import io.github.vipemee.hopmap.location.GapReason
import io.github.vipemee.hopmap.location.MovementState
import io.github.vipemee.hopmap.location.ProcessClock
import io.github.vipemee.hopmap.util.LogFile

/**
 * F5-2: the notes a recording cycle leaves so a gap is explained, not just visible: why a cycle was
 * skipped, why a gap happened, and the declared quiet period ("stopped, check every a-b min"). Events go
 * to the diagnostic event log and the raw trace; the gap reason is also stamped on the first point after
 * the gap (property `gap_reason`). No coordinates, no personal data.
 */
object CycleNotes {

    private const val TAG = "CycleNotes"

    /** Which reason code a failed location request means. */
    fun reasonOf(e: Throwable): String = when {
        e is SecurityException -> GapReason.PERMISSION_MISSING
        e.message?.contains("No active location provider", ignoreCase = true) == true -> GapReason.LOCATION_OFF
        else -> GapReason.NO_FIX
    }

    /**
     * A cycle could not produce a position. The same reason is not logged again for [repeatMs]
     * (default one hour, setting `skip_repeat_ms`), so a night with location off is two lines, not a hundred.
     */
    fun skipped(context: Context, reason: String, nowMs: Long = System.currentTimeMillis()) {
        try {
            val sameRecently = SecureStore.loadSkipReason(context) == reason &&
                nowMs - SecureStore.loadSkipTs(context) < SecureStore.loadSkipRepeatMs(context)
            if (!sameRecently) {
                SecureStore.logEvent(context, "cycle_skipped", "reason=$reason")
                SecureStore.saveOwnTraceEvent(context, "cycle_skipped", "reason=$reason", SecureStore.loadUserRetentionDays(context))
                LogFile.log(TAG, "cycle skipped: $reason")
            }
            SecureStore.saveCycleSkip(context, reason, if (sameRecently) SecureStore.loadSkipTs(context) else nowMs)
        } catch (e: Exception) {
            LogFile.log(TAG, "skip note error: ${LogFile.brief(e)}")
        }
    }

    /**
     * Called at the START of a cycle, BEFORE the last-cycle time is overwritten. When the wait since the
     * previous cycle was more than factor x what it declared, classifies the gap, logs `recording_gap`
     * with the reason and the system's sleep state, and keeps the reason for the first point of this cycle.
     */
    fun beginCycle(
        context: Context,
        nowMs: Long,
        trigger: GapReason.Trigger,
        alarmLateMs: Long = 0L,
    ): String? {
        try {
            val last = SecureStore.loadLastCycleTs(context)
            if (last <= 0L) return null
            val declaredDue = SecureStore.loadNextFixDueTs(context)
            val expected = (declaredDue - last).takeIf { it > 0 } ?: SecureStore.loadLastIntervalMs(context)
            val skipTs = SecureStore.loadSkipTs(context)
            val reason = GapReason.classify(
                GapReason.Input(
                    gapMs = nowMs - last,
                    expectedMs = expected,
                    factor = SecureStore.loadGapDetectFactor(context),
                    trigger = trigger,
                    alarmLateMs = alarmLateMs,
                    alarmLateThresholdMs = SecureStore.loadAlarmLateMs(context),
                    processRestarted = ProcessClock.startedAtMs > last,
                    skipReason = if (skipTs > last) SecureStore.loadSkipReason(context) else null,
                ),
            )
            SecureStore.savePendingGapReason(context, reason)
            if (reason != null) {
                val gapS = (nowMs - last) / 1000
                val detail = "gap=${gapS}s expected=${expected / 1000}s reason=$reason ${dozeInfo(context)}"
                SecureStore.logEvent(context, "recording_gap", detail)
                LogFile.log(TAG, "recording gap: $detail")
            }
            return reason
        } catch (e: Exception) {
            LogFile.log(TAG, "gap check error: ${LogFile.brief(e)}")
            return null
        }
    }

    /** What the system says about this app's sleep state, in a few words (own package only, no permission needed). */
    fun dozeInfo(context: Context): String = try {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val bucket = if (Build.VERSION.SDK_INT >= 28) {
            val um = context.getSystemService(Context.USAGE_STATS_SERVICE) as android.app.usage.UsageStatsManager
            bucketName(um.appStandbyBucket)
        } else "n/a"
        "bucket=$bucket batteryOpt=${if (pm.isIgnoringBatteryOptimizations(context.packageName)) "ignored" else "on"} " +
            "idle=${pm.isDeviceIdleMode} saver=${pm.isPowerSaveMode}"
    } catch (e: Exception) {
        "sleepstate=unknown"
    }

    fun bucketName(b: Int): String = when {
        b <= 5 -> "exempted"
        b <= 10 -> "active"
        b <= 20 -> "working_set"
        b <= 30 -> "frequent"
        b <= 40 -> "rare"
        b <= 45 -> "restricted"
        else -> "never"
    }

    /**
     * Declared quiet period (F5-2): written when the phone enters "stopped" or the declaration changes,
     * never every cycle. Detail: "stopped, check every 15-30 min, upload slot 5 min".
     */
    fun noteQuiet(context: Context, state: MovementState) {
        try {
            if (state != MovementState.STOPPED) {
                if (SecureStore.loadQuietDeclared(context).isNotEmpty()) SecureStore.saveQuietDeclared(context, "")
                return
            }
            val range = SecureStore.loadIntervalPresets(context).stopped()
            val detail = "stopped, check every ${range.second / 60_000}-${range.third / 60_000} min, " +
                "upload slot ${UploadPacer.intervalMs(context) / 60_000} min"
            if (detail == SecureStore.loadQuietDeclared(context)) return
            SecureStore.saveQuietDeclared(context, detail)
            SecureStore.logEvent(context, "quiet_declared", detail)
            SecureStore.saveOwnTraceEvent(context, "quiet_declared", detail, SecureStore.loadUserRetentionDays(context))
        } catch (e: Exception) {
            LogFile.log(TAG, "quiet note error: ${LogFile.brief(e)}")
        }
    }
}

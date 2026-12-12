package io.github.vipemee.hopmap.sync

/**
 * F10-4: which sentence to show for a status, and with which values (pure, unit-tested). The texts are
 * PROPOSALS (owner decision q3 pending) and live in strings.xml under the keys below; the desktop viewer
 * implements the same rules (docs/STATUS-REPORT.md section 5). Never claims more certainty than the data gives.
 *
 * Argument order per key (positional, as in strings.xml):
 * - `status_still`, `status_night_quiet`: since (time), at (time), next (time)
 * - `status_moving`: ago (duration)
 * - `status_overdue`: at (time), every (duration), last state (text)
 * - `status_overdue_still`: at (time), every (duration), since (time)
 * - `status_location_off`, `status_permission_missing`, `status_recording_disabled`, `status_battery_saver`,
 *   `status_no_network`: since (time)
 * - `status_last_gasp_battery_low`: at (time), percent (number); the other `status_last_gasp_*`: at (time)
 * - `status_own_still`: since (time), minutes to the next check (number); `status_own_moving`: seconds (number)
 * - `status_unknown_old_phone`: at (time)
 */
object StatusSentence {

    sealed class Arg {
        class Time(val ms: Long) : Arg()
        class Duration(val ms: Long) : Arg()
        class Num(val n: Long) : Arg()
        class Text(val s: String) : Arg()
    }

    class Sentence(val key: String, val args: List<Arg>, val kind: Kind)

    /** Visible difference between "as announced", "overdue" and "reported problem". */
    enum class Kind { ANNOUNCED, OVERDUE, PROBLEM }

    private val PROBLEMS = setOf(
        StatusReport.LOCATION_OFF, StatusReport.PERMISSION_MISSING, StatusReport.RECORDING_DISABLED,
        StatusReport.BATTERY_SAVER, StatusReport.NO_NETWORK, StatusReport.LAST_GASP,
    )

    /**
     * [own] = the phone's own screen (it knows its next check, [nextCheckMs], and is never "overdue").
     * [lastNewsMs] = when the reader last got any news (the status `at`, or a newer position).
     */
    fun compose(st: StatusReport.Status, nowMs: Long, own: Boolean = false, nextCheckMs: Long = 0L): Sentence {
        val since = if (st.reasonSince > 0L) st.reasonSince else st.at
        if (st.reason in PROBLEMS) {
            return when (st.reason) {
                StatusReport.LAST_GASP -> {
                    val g = st.gasp ?: "shutdown"
                    val pct = st.battery?.pct
                    if (g == "battery_low" && pct != null) Sentence("status_last_gasp_battery_low", listOf(Arg.Time(st.at), Arg.Num(pct.toLong())), Kind.PROBLEM)
                    else if (g == "battery_low") Sentence("status_last_gasp_battery_low_nopct", listOf(Arg.Time(st.at)), Kind.PROBLEM)
                    else Sentence("status_last_gasp_$g", listOf(Arg.Time(st.at)), Kind.PROBLEM)
                }
                else -> Sentence("status_${st.reason}", listOf(Arg.Time(since)), Kind.PROBLEM)
            }
        }
        if (!own && nowMs > st.nextNewsBy) {
            return if (st.state == "still") {
                Sentence("status_overdue_still", listOf(Arg.Time(st.at), Arg.Duration(st.declaredMs), Arg.Time(st.stillSince.takeIf { it > 0L } ?: st.at)), Kind.OVERDUE)
            } else {
                Sentence("status_overdue", listOf(Arg.Time(st.at), Arg.Duration(st.declaredMs), Arg.Text(st.state)), Kind.OVERDUE)
            }
        }
        if (st.state == "still") {
            val still = st.stillSince.takeIf { it > 0L } ?: st.at
            if (own) return Sentence("status_own_still", listOf(Arg.Time(still), Arg.Num(((nextCheckMs - nowMs).coerceAtLeast(0L) + 59_999L) / 60_000L)), Kind.ANNOUNCED)
            val key = if (st.reason == StatusReport.NIGHT_QUIET) "status_night_quiet" else "status_still"
            return Sentence(key, listOf(Arg.Time(still), Arg.Time(st.at), Arg.Time(st.nextNewsBy)), Kind.ANNOUNCED)
        }
        if (own) return Sentence("status_own_moving", listOf(Arg.Num(((nextCheckMs - nowMs).coerceAtLeast(0L) + 999L) / 1000L)), Kind.ANNOUNCED)
        return Sentence("status_moving", listOf(Arg.Duration((nowMs - st.at).coerceAtLeast(0L))), Kind.ANNOUNCED)
    }

    /** A phone that announces nothing (older version): the reader falls back to "last seen". */
    fun unknownOldPhone(lastSeenMs: Long) = Sentence("status_unknown_old_phone", listOf(Arg.Time(lastSeenMs)), Kind.ANNOUNCED)

}

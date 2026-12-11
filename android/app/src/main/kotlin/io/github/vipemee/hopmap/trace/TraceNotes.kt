package io.github.vipemee.hopmap.trace

import io.github.vipemee.hopmap.store.TraceStore
import org.json.JSONObject

/**
 * F5-2: what a trace point can say about the time around it (pure, unit-tested): that the phone stayed
 * at this place (the stored point keeps its first time and gets the time of the latest confirming fix as
 * `replaced_timestamp`) and why a gap came before it (`gap_reason`, codes in `location/GapReason.kt`).
 */
object TraceNotes {

    class Stay(val fromMs: Long, val untilMs: Long)

    private fun parse(iso: String): Long? = TraceStore.parseTs(iso)

    /** The stay from the point's own time to its replaced time, when it lasted at least [minMs]; else null. */
    fun stay(props: JSONObject?, minMs: Long): Stay? {
        if (props == null) return null
        val from = parse(props.optString("timestamp", "")) ?: return null
        val until = parse(props.optString("replaced_timestamp", "")) ?: return null
        return if (until - from >= minMs) Stay(from, until) else null
    }

    /** The gap reason code of a point, or null. */
    fun gapReason(props: JSONObject?): String? = props?.optString("gap_reason", "")?.takeIf { it.isNotEmpty() }

    /** The string resource name of a gap reason (English text lives in strings.xml). */
    fun gapReasonKey(code: String): String = "gap_reason_$code"
}

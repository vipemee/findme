package io.github.vipemee.hopmap.sync

import org.json.JSONArray
import org.json.JSONObject

/**
 * F6: the watch request and the phone's rules for it (pure, unit-tested). Contract:
 * docs/WATCH-REQUEST.md. A requester (the paired desktop viewer, or a group member) asks for fast
 * updates for a short LEASE; the phone grants a lease that never outlasts its own limits.
 */
object WatchRequest {

    const val VERSION = 1
    const val KIND = "watch"

    class Request(val req: String, val issuedAt: Long, val expiresAt: Long, val from: String)

    /** The plaintext JSON of a request (the viewer builds the same). [pad] pads to a multiple of this many bytes (0 = no pad). */
    fun build(req: String, issuedAt: Long, expiresAt: Long, from: String, pad: Int = 256): String {
        val o = JSONObject().put("v", VERSION).put("kind", KIND).put("req", req)
            .put("issuedAt", issuedAt).put("expiresAt", expiresAt).put("from", from)
        return io.github.vipemee.hopmap.util.Padding.padJson(o.toString(), pad)
    }

    /** null for anything that is not a v1 watch request (newer versions and unknown kinds are ignored). */
    fun parse(plaintext: String): Request? = try {
        val o = JSONObject(plaintext)
        if (o.optInt("v", 0) != VERSION || o.optString("kind") != KIND) null
        else {
            val issued = o.getLong("issuedAt")
            val expires = o.getLong("expiresAt")
            val req = o.getString("req")
            if (req.isEmpty() || issued <= 0L || expires <= 0L) null else Request(req, issued, expires, o.optString("from", ""))
        }
    } catch (e: Exception) {
        null
    }

    /** Settings of the phone (AGENTS.md rule: all of them are user settings). */
    class Params(
        val enabled: Boolean = true,
        val clockSkewMs: Long = 5 * 60_000L,
        val leaseMaxMs: Long = 10 * 60_000L,
        val budgetPerHourMs: Long = 30 * 60_000L,
    )

    /** What the phone remembers (small, persisted as JSON). */
    class State(
        /** Last accepted issuedAt per requester ("viewer" in solo mode, the member id in a group). */
        val lastIssued: Map<String, Long> = emptyMap(),
        /** End of the current lease (epoch ms, 0 = none) and the id of the request that opened or renewed it. */
        val leaseUntil: Long = 0L,
        val leaseReq: String = "",
        /** Leases granted in the last hour: pairs (grantedAt, grantedMs). */
        val grants: List<Pair<Long, Long>> = emptyList(),
        /** When the first answer of the current lease was sent (0 = not yet). */
        val answeredAt: Long = 0L,
        /** How the last request of the current/last lease ended or was refused ("", "refused", "rate_limited", "expired", "ended"). */
        val lastOutcome: String = "",
        /** ETag of the request file last handled, so an unchanged file is not downloaded or decrypted again. */
        val etag: String = "",
    ) {
        fun toJson(): String = JSONObject()
            .put("issued", JSONObject(lastIssued))
            .put("until", leaseUntil).put("req", leaseReq)
            .put("grants", JSONArray(grants.map { JSONArray().put(it.first).put(it.second) }))
            .put("answeredAt", answeredAt).put("outcome", lastOutcome).put("etag", etag).toString()

        companion object {
            fun fromJson(s: String?): State = try {
                if (s.isNullOrEmpty()) State() else {
                    val o = JSONObject(s)
                    val iss = o.optJSONObject("issued")
                    val map = HashMap<String, Long>()
                    iss?.keys()?.forEach { map[it] = iss.optLong(it) }
                    val g = o.optJSONArray("grants")
                    val grants = (0 until (g?.length() ?: 0)).mapNotNull { i -> g?.optJSONArray(i)?.let { Pair(it.optLong(0), it.optLong(1)) } }
                    State(map, o.optLong("until"), o.optString("req"), grants, o.optLong("answeredAt"), o.optString("outcome"), o.optString("etag"))
                }
            } catch (e: Exception) {
                State()
            }
        }
    }

    sealed class Outcome {
        /** A lease until [until]; [extended] false = the request did not lengthen the current lease. */
        class Granted(val until: Long, val extended: Boolean, val state: State) : Outcome()
        /** Ignored for [reason] (`bad`, `refused`, `expired`, `future`, `replay`, `rate_limited`). */
        class Ignored(val reason: String, val state: State) : Outcome()
    }

    private const val HOUR_MS = 3_600_000L

    /** Applies the rules of docs/WATCH-REQUEST.md section 5 to a decrypted, parsed request. */
    fun evaluate(r: Request?, requester: String, nowMs: Long, p: Params, s: State): Outcome {
        if (r == null) return Outcome.Ignored("bad", s)
        val recent = s.grants.filter { nowMs - it.first < HOUR_MS }
        val base = State(s.lastIssued, s.leaseUntil, s.leaseReq, recent, s.answeredAt, s.lastOutcome, s.etag)
        if (nowMs > r.expiresAt) return Outcome.Ignored("expired", base)
        if (r.issuedAt > nowMs + p.clockSkewMs) return Outcome.Ignored("future", base)
        if (r.issuedAt <= (s.lastIssued[requester] ?: 0L)) return Outcome.Ignored("replay", base)
        // From here the request is genuine and new: remember it, whatever the answer is.
        val issued = HashMap(s.lastIssued).also { it[requester] = r.issuedAt }
        val idle = s.leaseUntil <= nowMs // no lease running: the refusal answers THIS request id
        if (!p.enabled) return Outcome.Ignored("refused", State(issued, s.leaseUntil, if (idle) r.req else s.leaseReq, recent, s.answeredAt, "refused", s.etag))
        val newEnd = minOf(r.expiresAt, nowMs + p.leaseMaxMs)
        val currentEnd = if (s.leaseUntil > nowMs) s.leaseUntil else nowMs
        val grantedMs = (newEnd - currentEnd).coerceAtLeast(0L)
        val used = recent.sumOf { it.second }
        if (grantedMs > 0L && used + grantedMs > p.budgetPerHourMs) {
            return Outcome.Ignored("rate_limited", State(issued, s.leaseUntil, if (idle) r.req else s.leaseReq, recent, s.answeredAt, "rate_limited", s.etag))
        }
        val active = s.leaseUntil > nowMs
        val until = if (newEnd > currentEnd) newEnd else s.leaseUntil
        val grants = if (grantedMs > 0L) recent + Pair(nowMs, grantedMs) else recent
        val st = State(issued, until, r.req, grants, if (active) s.answeredAt else 0L, "", s.etag)
        return Outcome.Granted(until, grantedMs > 0L, st)
    }

    /** The request file vanished: the lease ends now (the requester closed its view). */
    fun ended(s: State, nowMs: Long): State =
        if (s.leaseUntil > nowMs) State(s.lastIssued, nowMs, s.leaseReq, s.grants, s.answeredAt, "ended", s.etag) else s

    fun withEtag(s: State, etag: String): State = State(s.lastIssued, s.leaseUntil, s.leaseReq, s.grants, s.answeredAt, s.lastOutcome, etag)

    fun withAnswered(s: State, at: Long): State = State(s.lastIssued, s.leaseUntil, s.leaseReq, s.grants, at, s.lastOutcome, s.etag)
}

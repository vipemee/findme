package io.github.vipemee.hopmap.sync

import android.content.Context
import io.github.vipemee.hopmap.auth.SecureStore
import io.github.vipemee.hopmap.mls.MlsEngine
import io.github.vipemee.hopmap.util.LogFile
import io.github.vipemee.hopmap.webdav.DavCredentials
import io.github.vipemee.hopmap.webdav.WebDavClient

/**
 * F6: the cheap check for a watch request (docs/WATCH-REQUEST.md section 4). Pure functions on a
 * [WebDavClient] (unit-tested with an in-memory WebDAV) plus the Android glue [run].
 */
object WatchChecker {

    private const val TAG = "WatchCheck"
    const val SOLO_FILE = "watch.req"
    const val GROUP_FOLDER = "watch"

    class Result(val state: WatchRequest.State, val outcome: String, val granted: Boolean)

    /** Solo: one conditional GET of `<soloRoot>/watch.req`. outcome: none, unchanged, granted, or the ignore reason. */
    fun checkSolo(
        dav: WebDavClient, creds: DavCredentials, soloRoot: String, deviceId: String, passphrase: String,
        nowMs: Long, p: WatchRequest.Params, s: WatchRequest.State,
    ): Result {
        return when (val c = dav.getIfNoneMatch("$soloRoot/$SOLO_FILE", creds, s.etag.ifEmpty { null })) {
            is WebDavClient.Conditional.NotModified -> Result(s, "unchanged", false)
            is WebDavClient.Conditional.Missing -> Result(WatchRequest.ended(WatchRequest.withEtag(s, ""), nowMs), "none", false)
            is WebDavClient.Conditional.Body -> {
                val etag = c.etag ?: ""
                if (etag.isNotEmpty() && etag == s.etag) return Result(s, "unchanged", false)
                val plain = WatchSeal.open(c.data, WatchSeal.KIND_REQUEST, passphrase, deviceId)
                val req = plain?.let { WatchRequest.parse(String(it, Charsets.UTF_8)) }
                apply(req, "viewer", etag, nowMs, p, s)
            }
        }
    }

    /** Group: one PROPFIND of `<groupRoot>/watch/`, then a GET only for a file with a new ETag. Own file is skipped. */
    fun checkGroup(
        dav: WebDavClient, creds: DavCredentials, groupRoot: String, engine: MlsEngine, ownMemberId: String,
        nowMs: Long, p: WatchRequest.Params, s: WatchRequest.State, etags: MutableMap<String, String>,
    ): Result {
        val list = try { dav.list("$groupRoot/$GROUP_FOLDER", creds) } catch (e: java.io.IOException) {
            if (e.message?.contains("404") == true) return Result(s, "none", false) else throw e
        }
        var st = s
        var outcome = "none"
        var granted = false
        for (e in list) {
            if (e.isCollection || !e.href.endsWith(".bin")) continue
            val member = e.href.substringAfterLast('/').removeSuffix(".bin")
            if (member.equals(ownMemberId, ignoreCase = true)) continue
            val tag = e.etag ?: ""
            if (tag.isNotEmpty() && etags[member] == tag) continue
            etags[member] = tag
            val req = try {
                val dec = engine.decryptWithSender(dav.get(e.href, creds))
                // Anyone in the group can write any file: only the MLS sender proves who wrote it.
                if (dec.senderId == null || !dec.senderId.equals(member, ignoreCase = true)) null
                else WatchRequest.parse(String(dec.content, Charsets.UTF_8))
            } catch (ex: Exception) { null }
            val r = apply(req, member, "", nowMs, p, st)
            st = r.state
            outcome = r.outcome
            if (r.granted) granted = true
        }
        return Result(st, outcome, granted)
    }

    private fun apply(req: WatchRequest.Request?, requester: String, etag: String, nowMs: Long, p: WatchRequest.Params, s: WatchRequest.State): Result =
        when (val o = WatchRequest.evaluate(req, requester, nowMs, p, s)) {
            is WatchRequest.Outcome.Granted -> Result(if (etag.isNotEmpty()) WatchRequest.withEtag(o.state, etag) else o.state, "granted", o.extended)
            is WatchRequest.Outcome.Ignored -> Result(if (etag.isNotEmpty()) WatchRequest.withEtag(o.state, etag) else o.state, o.reason, false)
        }

    fun params(context: Context) = WatchRequest.Params(
        enabled = SecureStore.loadWatchEnabled(context),
        clockSkewMs = SecureStore.loadWatchClockSkewMs(context),
        leaseMaxMs = SecureStore.loadWatchLeaseMaxMs(context),
        budgetPerHourMs = SecureStore.loadWatchBudgetPerHourMs(context),
    )

    private val groupEtags = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Runs the check for this phone (solo and/or group). Never throws. */
    fun run(context: Context, force: Boolean = false) {
        val now = System.currentTimeMillis()
        try {
            val watched = WatchMode.active(context, now)
            if (!force && watched && now - SecureStore.loadWatchLastCheckTs(context) < SecureStore.loadWatchCheckMs(context)) return
            SecureStore.saveWatchLastCheckTs(context, now)
            val account = SecureStore.loadAccount(context)
            val dav = WebDavClient()
            var st = WatchMode.state(context)
            val before = st.leaseUntil
            var granted = false
            val p = params(context)
            val pass = SecureStore.loadViewerPassphrase(context)
            var requests = 0
            if (account != null && pass != null) {
                val creds = DavCredentials.Account(account.loginName, account.appPassword)
                val base = dav.findAccountBase(account.server, creds)
                val id = SecureStore.getOrCreateMemberId(context)
                val r = checkSolo(dav, creds, SoloSync.soloBase(base, id), id, pass, now, p, st)
                st = r.state; granted = granted || r.granted; requests++
                LogFile.log(TAG, "solo check: ${r.outcome}")
            }
            val session = SecureStore.loadGroupSession(context)
            if (session != null) {
                val engine = io.github.vipemee.hopmap.mls.MlsEngines.forGroup(session.groupId)
                val sync = GroupSync.forSession(dav, engine, session, account)
                val r = sync.checkWatch(context, engine, now, p, st, groupEtags)
                st = r.state; granted = granted || r.granted; requests++
                LogFile.log(TAG, "group check: ${r.outcome}")
            }
            WatchMode.save(context, st)
            if (requests > 0) io.github.vipemee.hopmap.util.UsageStats.global.check(0L, 0L)
            if (granted) {
                SecureStore.saveWatchJustGranted(context, true)
                SecureStore.saveNextFixDueTs(context, now) // a fresh fix at once
                SecureStore.logEvent(context, "watch_lease", "until=${st.leaseUntil}")
                SyncScheduler.enqueue(context)
            } else if (before > now && st.leaseUntil <= now) {
                SecureStore.logEvent(context, "watch_lease_ended", st.lastOutcome)
                SyncScheduler.enqueue(context)
            }
        } catch (e: Exception) {
            LogFile.log(TAG, "watch check skipped: ${LogFile.brief(e)}")
        }
    }
}

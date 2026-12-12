package io.github.vipemee.hopmap.sync

import io.github.vipemee.hopmap.mls.MlsKmpEngine
import io.github.vipemee.hopmap.webdav.DavCredentials
import io.github.vipemee.hopmap.webdav.WebDavClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** F6: seal, rules, and the check against an in-memory WebDAV (solo) and a real MLS group. Synthetic ids only. */
class WatchRequestTest {

    private val creds = DavCredentials.Account("user", "secret")
    private val pass = "A".repeat(43)
    private val dev = "0123456789abcdef0123456789abcdef"
    private val t0 = 1_797_000_000_000L
    private val min = 60_000L
    private val params = WatchRequest.Params()

    private fun req(issued: Long, ttl: Long = 10 * min, id: String = "r$issued") =
        WatchRequest.build(id, issued, issued + ttl, "viewer")

    private fun put(f: FakeDav, plain: String, key: String = pass, device: String = dev) =
        f.put("watch.req", "").also { f.files[f.path("watch.req")] = WatchSeal.seal(WatchSeal.KIND_REQUEST, plain.toByteArray(), key, device) }

    private fun check(f: FakeDav, now: Long, s: WatchRequest.State, p: WatchRequest.Params = params) =
        WatchChecker.checkSolo(WebDavClient(f.client()), creds, f.base, dev, pass, now, p, s)

    // ---- seal ----------------------------------------------------------------------------

    @Test fun sealRoundTripAndEveryBindingIsEnforced() {
        val f = WatchSeal.seal(WatchSeal.KIND_REQUEST, "hello".toByteArray(), pass, dev)
        assertEquals("hello", String(WatchSeal.open(f, WatchSeal.KIND_REQUEST, pass, dev)!!))
        assertNull("another device folder", WatchSeal.open(f, WatchSeal.KIND_REQUEST, pass, "f".repeat(32)))
        assertNull("another passphrase", WatchSeal.open(f, WatchSeal.KIND_REQUEST, "B".repeat(43), dev))
        assertNull("a request is not a status", WatchSeal.open(f, WatchSeal.KIND_STATUS, pass, dev))
        val bad = f.copyOf().also { it[it.size - 3] = (it[it.size - 3] + 1).toByte() }
        assertNull("tampered", WatchSeal.open(bad, WatchSeal.KIND_REQUEST, pass, dev))
        assertNull("garbage", WatchSeal.open(ByteArray(10), WatchSeal.KIND_REQUEST, pass, dev))
    }

    @Test fun hkdfMatchesRfc5869TestCase1() {
        val ikm = ByteArray(22) { 0x0b }
        val salt = ByteArray(13) { it.toByte() }
        val info = ByteArray(10) { (0xf0 + it).toByte() }
        val okm = WatchSeal.hkdfSha256(ikm, salt, info, 42)
        assertEquals("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865", okm.joinToString("") { "%02x".format(it) })
    }

    // ---- rules ---------------------------------------------------------------------------

    @Test fun aFreshRequestGetsALeaseCappedByTheSetting() {
        val o = WatchRequest.evaluate(WatchRequest.parse(req(t0, ttl = 60 * min)), "viewer", t0, params, WatchRequest.State())
        assertTrue(o is WatchRequest.Outcome.Granted)
        assertEquals(t0 + 10 * min, (o as WatchRequest.Outcome.Granted).until)
    }

    @Test fun expiredFutureAndReplayedRequestsAreIgnored() {
        val s = WatchRequest.State()
        assertEquals("expired", (WatchRequest.evaluate(WatchRequest.parse(req(t0 - 20 * min)), "viewer", t0, params, s) as WatchRequest.Outcome.Ignored).reason)
        assertEquals("future", (WatchRequest.evaluate(WatchRequest.parse(req(t0 + 30 * min)), "viewer", t0, params, s) as WatchRequest.Outcome.Ignored).reason)
        val g = WatchRequest.evaluate(WatchRequest.parse(req(t0)), "viewer", t0, params, s) as WatchRequest.Outcome.Granted
        val replay = WatchRequest.evaluate(WatchRequest.parse(req(t0)), "viewer", t0 + min, params, g.state)
        assertEquals("replay", (replay as WatchRequest.Outcome.Ignored).reason)
        val older = WatchRequest.evaluate(WatchRequest.parse(req(t0 - min)), "viewer", t0 + min, params, g.state)
        assertEquals("replay", (older as WatchRequest.Outcome.Ignored).reason)
    }

    @Test fun aReplayedStillValidRequestCannotExtendTheLease() {
        val g = WatchRequest.evaluate(WatchRequest.parse(req(t0)), "viewer", t0, params, WatchRequest.State()) as WatchRequest.Outcome.Granted
        val again = WatchRequest.evaluate(WatchRequest.parse(req(t0)), "viewer", t0 + 9 * min, params, g.state)
        assertTrue(again is WatchRequest.Outcome.Ignored)
        assertEquals(t0 + 10 * min, g.state.leaseUntil)
    }

    @Test fun aRenewalExtendsTheLeaseButNeverBeyondTheLimit() {
        val g = WatchRequest.evaluate(WatchRequest.parse(req(t0)), "viewer", t0, params, WatchRequest.State()) as WatchRequest.Outcome.Granted
        val r = WatchRequest.evaluate(WatchRequest.parse(req(t0 + 5 * min)), "viewer", t0 + 5 * min, params, g.state) as WatchRequest.Outcome.Granted
        assertEquals(t0 + 15 * min, r.until)
        assertTrue(r.extended)
    }

    @Test fun theHourBudgetLimitsHowLongThePhoneCanBeWatched() {
        val p = WatchRequest.Params(budgetPerHourMs = 15 * min)
        var s = WatchRequest.State()
        var now = t0
        val a = WatchRequest.evaluate(WatchRequest.parse(req(now)), "viewer", now, p, s) as WatchRequest.Outcome.Granted
        s = a.state
        now += 11 * min // lease over
        val b = WatchRequest.evaluate(WatchRequest.parse(req(now)), "viewer", now, p, s)
        assertEquals("rate_limited", (b as WatchRequest.Outcome.Ignored).reason)
        now += 60 * min // the hour has passed
        assertTrue(WatchRequest.evaluate(WatchRequest.parse(req(now)), "viewer", now, p, b.state) is WatchRequest.Outcome.Granted)
    }

    @Test fun theSwitchRefusesButRemembersTheRequestAndEchoesItsId() {
        val o = WatchRequest.evaluate(WatchRequest.parse(req(t0, id = "abc")), "viewer", t0, WatchRequest.Params(enabled = false), WatchRequest.State())
        assertEquals("refused", (o as WatchRequest.Outcome.Ignored).reason)
        assertEquals("abc", o.state.leaseReq)
        assertEquals("refused", o.state.lastOutcome)
    }

    @Test fun anUnknownVersionOrKindIsIgnored() {
        assertNull(WatchRequest.parse("""{"v":2,"kind":"watch","req":"a","issuedAt":1,"expiresAt":2}"""))
        assertNull(WatchRequest.parse("""{"v":1,"kind":"other","req":"a","issuedAt":1,"expiresAt":2}"""))
        assertNotNull(WatchRequest.parse("""{"v":1,"kind":"watch","req":"a","issuedAt":1,"expiresAt":2,"extra":true}"""))
    }

    // ---- solo check against the in-memory WebDAV ------------------------------------------

    @Test fun noRequestCostsOneSmallRequestAndNothingElse() {
        val f = FakeDav()
        val r = check(f, t0, WatchRequest.State())
        assertEquals("none", r.outcome)
        assertEquals(listOf("GET ${f.path("watch.req")} -> 404"), f.requests)
    }

    @Test fun aRequestIsGrantedThenAnUnchangedFileAnswers304WithoutABody() {
        val f = FakeDav()
        put(f, req(t0))
        val first = check(f, t0, WatchRequest.State())
        assertEquals("granted", first.outcome)
        assertEquals(t0 + 10 * min, first.state.leaseUntil)
        val second = check(f, t0 + min, first.state)
        assertEquals("unchanged", second.outcome)
        assertTrue(f.requests.last().endsWith("-> 304"))
    }

    @Test fun aRenewedFileExtendsAndADeletedFileEndsTheLease() {
        val f = FakeDav()
        put(f, req(t0))
        val a = check(f, t0, WatchRequest.State())
        put(f, req(t0 + 5 * min))
        val b = check(f, t0 + 5 * min, a.state)
        assertEquals(t0 + 15 * min, b.state.leaseUntil)
        f.files.remove(f.path("watch.req"))
        val c = check(f, t0 + 6 * min, b.state)
        assertEquals("none", c.outcome)
        assertEquals(t0 + 6 * min, c.state.leaseUntil)
        assertEquals("ended", c.state.lastOutcome)
    }

    @Test fun aFileFromAnotherKeyOrAnotherDeviceOrAnExpiredOneChangesNothing() {
        for (case in 0..2) {
            val f = FakeDav()
            when (case) {
                0 -> put(f, req(t0), key = "B".repeat(43))
                1 -> put(f, req(t0), device = "f".repeat(32))
                else -> put(f, req(t0 - 30 * min))
            }
            val r = check(f, t0, WatchRequest.State())
            assertFalse("case $case", r.granted)
            assertEquals("case $case", 0L, r.state.leaseUntil)
        }
    }

    // ---- group: a real MLS group, the sender must be the file's member --------------------

    private fun hex() = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

    private class Pair2(val alice: MlsKmpEngine, val bob: MlsKmpEngine, val aliceId: String, val bobId: String)

    private fun group(): Pair2 {
        val gid = hex(); val a = hex(); val b = hex()
        val alice = MlsKmpEngine(); alice.createGroup(gid, a)
        val bob = MlsKmpEngine(); val kp = bob.prepareJoin(b)
        bob.joinGroup(alice.addMember(kp).welcome)
        return Pair2(alice, bob, a, b)
    }

    @Test fun aGroupMembersRequestIsGrantedAndOnlyOnceUntilItsEtagChanges() {
        val g = group()
        val f = FakeDav()
        f.folders += f.path("watch")
        val dav = WebDavClient(f.client())
        f.put("watch/${g.bobId}.bin", "")
        f.files[f.path("watch/${g.bobId}.bin")] = g.bob.encryptApplicationMessage(req(t0).toByteArray())
        val etags = HashMap<String, String>()
        val r = WatchChecker.checkGroup(dav, creds, f.base, g.alice, g.aliceId, t0, params, WatchRequest.State(), etags)
        assertEquals("granted", r.outcome)
        assertEquals(t0 + 10 * min, r.state.leaseUntil)
        val gets = f.count("GET")
        val r2 = WatchChecker.checkGroup(dav, creds, f.base, g.alice, g.aliceId, t0 + min, params, r.state, etags)
        assertEquals("no download when the ETag is unchanged", gets, f.count("GET"))
        assertEquals(r.state.leaseUntil, r2.state.leaseUntil)
    }

    @Test fun aFileNamedAfterAnotherMemberIsRefusedBecauseTheMlsSenderDiffers() {
        val g = group()
        val f = FakeDav()
        f.folders += f.path("watch")
        val dav = WebDavClient(f.client())
        val forged = hex() // some third member id
        f.put("watch/$forged.bin", "")
        f.files[f.path("watch/$forged.bin")] = g.bob.encryptApplicationMessage(req(t0).toByteArray())
        val r = WatchChecker.checkGroup(dav, creds, f.base, g.alice, g.aliceId, t0, params, WatchRequest.State(), HashMap())
        assertFalse(r.granted)
        assertEquals(0L, r.state.leaseUntil)
    }

    @Test fun aGroupWithoutAWatchFolderCostsOneListing() {
        val g = group()
        val f = FakeDav()
        val r = WatchChecker.checkGroup(WebDavClient(f.client()), creds, f.base, g.alice, g.aliceId, t0, params, WatchRequest.State(), HashMap())
        assertEquals("none", r.outcome)
        assertEquals(1, f.requests.size)
    }
}

package io.github.vipemee.hopmap.pairing

import android.content.Context
import android.os.Build
import io.github.vipemee.hopmap.auth.SecureStore
import io.github.vipemee.hopmap.sync.SoloSync
import io.github.vipemee.hopmap.sync.StatusPublisher
import io.github.vipemee.hopmap.sync.ViewerCopyPlan
import io.github.vipemee.hopmap.util.LogFile
import io.github.vipemee.hopmap.webdav.DavCredentials
import io.github.vipemee.hopmap.webdav.WebDavClient
import org.json.JSONObject
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Desktop ↔ phone pairing, protocol v2 (spec: docs/PAIRING-V2.md).
 *
 * The trust anchor is the QR code the viewer shows on the user's screen: the phone reads it with
 * its in-app scanner, so the WebDAV server (an untrusted relay) never sees the viewer's key `vk`
 * nor the secret `s`. The phone answers with an ephemeral X25519 key and the viewer passphrase `P`
 * encrypted under keys derived from ECDH + `s`, bound to the whole transcript. Both screens then
 * show a short authentication string (SAS); the phone seals the trace for the viewer ONLY after the
 * user confirmed both codes match.
 *
 * v1 (phone-pub.json + 6-digit code) is gone: it let the server swap the phone's public key and
 * brute-force the code offline (work plan A1-1).
 *
 * Nothing secret (QR content, s, P, keys, SAS) is ever written to the log.
 */
object Pairing {

    private const val TAG = "Pairing"
    const val PAIRING_FOLDER = "pairing"
    const val VIEWER_SEALED_NAME = "keystore.sealed.viewer"
    const val QR_PREFIX = "hopmap-pair:v2?"

    private val LABEL = "HopMap-pair-v2".toByteArray(Charsets.US_ASCII)
    private val LABEL_KEYS = "HopMap-pair-v2 keys".toByteArray(Charsets.US_ASCII)
    private val LABEL_SAS = "HopMap-pair-v2 sas".toByteArray(Charsets.US_ASCII)

    // ---------------------------------------------------------------- QR

    /** Parsed viewer QR. [id] = 16 raw bytes, [idHex] = their lowercase hex (file name). */
    class Qr(val id: ByteArray, val idHex: String, val vk: ByteArray, val s: ByteArray, val exp: Long)

    /** True for anything that looks like a pairing QR / link, v1 or v2 (used to route deep links). */
    fun isPairingUri(raw: String): Boolean = raw.startsWith("hopmap-pair:")

    /** Parses `hopmap-pair:v2?id=<32 hex>&vk=<b64u>&s=<b64u>&exp=<unix s>`; throws on anything else. */
    fun parseQr(raw: String): Qr {
        require(raw.startsWith(QR_PREFIX)) {
            if (raw.startsWith("hopmap-pair:")) "This desktop app uses an old pairing method: update it"
            else "Not a HopMap pairing code"
        }
        val params = raw.removePrefix(QR_PREFIX).split('&').associate {
            val k = it.substringBefore('=')
            k to it.substringAfter('=', "")
        }
        val idHex = params["id"].orEmpty().lowercase()
        require(Regex("^[0-9a-f]{32}$").matches(idHex)) { "Invalid pairing code (id)" }
        val vk = b64uDecode(params["vk"]) ?: throw IllegalArgumentException("Invalid pairing code (key)")
        require(vk.size == 32) { "Invalid pairing code (key)" }
        val s = b64uDecode(params["s"]) ?: throw IllegalArgumentException("Invalid pairing code (secret)")
        require(s.size == 16) { "Invalid pairing code (secret)" }
        val exp = params["exp"]?.toLongOrNull() ?: throw IllegalArgumentException("Invalid pairing code (expiry)")
        return Qr(hexDecode(idHex), idHex, vk, s, exp)
    }

    /**
     * Refuses an expired QR, or one claiming to live longer than [maxTtlSec]. [skewSec] tolerates a
     * desktop clock that differs from the phone's.
     */
    fun checkExpiry(qr: Qr, nowSec: Long, maxTtlSec: Long, skewSec: Long) {
        if (nowSec > qr.exp + skewSec) throw IllegalStateException("This pairing code has expired: start again on the computer")
        if (qr.exp - nowSec > maxTtlSec + skewSec) throw IllegalStateException("This pairing code is valid for too long: refused")
    }

    // ---------------------------------------------------------------- crypto (pure, unit-tested)

    /** th = SHA-256("HopMap-pair-v2" || id || vk || pk || be64(exp)). */
    fun transcriptHash(qr: Qr, pk: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(LABEL); md.update(qr.id); md.update(qr.vk); md.update(pk); md.update(be64(qr.exp))
        return md.digest()
    }

    /** (K_enc, K_sas) = HKDF-SHA256(ikm = shared, salt = s, info = "HopMap-pair-v2 keys" || th, 64). */
    fun deriveKeys(shared: ByteArray, s: ByteArray, th: ByteArray): Pair<ByteArray, ByteArray> {
        val okm = hkdfSha256(shared, s, LABEL_KEYS + th, 64)
        return okm.copyOfRange(0, 32) to okm.copyOfRange(32, 64)
    }

    /** SAS = be32(HMAC-SHA256(K_sas, "HopMap-pair-v2 sas")[0..4)) mod 1 000 000, shown "123 456". */
    fun sas(kSas: ByteArray): String {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(kSas, "HmacSHA256")) }
        val h = mac.doFinal(LABEL_SAS)
        val v = ((h[0].toLong() and 0xff) shl 24) or ((h[1].toLong() and 0xff) shl 16) or
            ((h[2].toLong() and 0xff) shl 8) or (h[3].toLong() and 0xff)
        val n = "%06d".format(v % 1_000_000L)
        return n.substring(0, 3) + " " + n.substring(3)
    }

    /** The phone's answer: response-file JSON, the SAS to show, and the viewer passphrase P. */
    class Response(val json: JSONObject, val sas: String, val p: ByteArray)

    /**
     * Builds the response file from explicit inputs (deterministic, for test vectors);
     * [respond] is the production entry point with fresh randomness.
     */
    fun buildResponse(qr: Qr, phonePriv32: ByteArray, p: ByteArray, nonce: ByteArray, createdAtMs: Long): Response {
        require(p.size == 32 && nonce.size == 12)
        val pk = x25519Public(phonePriv32)
        val shared = x25519(phonePriv32, qr.vk)
        val th = transcriptHash(qr, pk)
        val (kEnc, kSas) = deriveKeys(shared, qr.s, th)
        val ct = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(kEnc, "AES"), GCMParameterSpec(128, nonce))
            updateAAD(th)
            doFinal(p)
        }
        val enc = Base64.getEncoder()
        val json = JSONObject()
            .put("v", 2)
            .put("pk", enc.encodeToString(pk))
            .put("nonce", enc.encodeToString(nonce))
            .put("ct", enc.encodeToString(ct))
            .put("createdAt", createdAtMs)
        return Response(json, sas(kSas), p)
    }

    /** Production: fresh ephemeral key, P and nonce from a CSPRNG. */
    fun respond(qr: Qr, nowMs: Long): Response {
        val rnd = SecureRandom()
        val priv = ByteArray(32).also { rnd.nextBytes(it) }
        val p = ByteArray(32).also { rnd.nextBytes(it) }
        val nonce = ByteArray(12).also { rnd.nextBytes(it) }
        return buildResponse(qr, priv, p, nonce, nowMs)
    }

    /**
     * Viewer side (kept here so the unit tests exercise both ends and produce the shared test
     * vectors): opens a response with the viewer's private key, returns (P, SAS).
     */
    fun viewerOpen(qr: Qr, viewerPriv32: ByteArray, resp: JSONObject): Pair<ByteArray, String> {
        require(resp.getInt("v") == 2) { "unsupported response version" }
        val dec = Base64.getDecoder()
        val pk = dec.decode(resp.getString("pk"))
        val th = transcriptHash(qr, pk)
        val (kEnc, kSas) = deriveKeys(x25519(viewerPriv32, pk), qr.s, th)
        val p = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(kEnc, "AES"), GCMParameterSpec(128, dec.decode(resp.getString("nonce"))))
            updateAAD(th)
            doFinal(dec.decode(resp.getString("ct")))
        }
        return p to sas(kSas)
    }

    /** SealedKey passphrase derived from P: base64url without padding (43 chars). */
    fun passphraseOf(p: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(p)

    // X25519 with raw 32-byte keys (wire format), wrapped for the JCA.
    private val X509_PREFIX = byteArrayOf(0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x6e, 0x03, 0x21, 0x00)
    private val PKCS8_PREFIX = byteArrayOf(
        0x30, 0x2e, 0x02, 0x01, 0x00, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x6e, 0x04, 0x22, 0x04, 0x20,
    )
    private val BASE_POINT = ByteArray(32).also { it[0] = 9 }

    private fun privateKey(raw32: ByteArray): PrivateKey =
        KeyFactory.getInstance("X25519").generatePrivate(PKCS8EncodedKeySpec(PKCS8_PREFIX + raw32))

    /** X25519(priv, peer); refuses an all-zero result (low-order peer key, spec §6). */
    fun x25519(priv32: ByteArray, peerPub32: ByteArray): ByteArray {
        require(peerPub32.size == 32) { "bad X25519 public key" }
        val pub = KeyFactory.getInstance("X25519").generatePublic(X509EncodedKeySpec(X509_PREFIX + peerPub32))
        val out = KeyAgreement.getInstance("X25519").run {
            init(privateKey(priv32))
            doPhase(pub, true)
            generateSecret()
        }
        if (out.all { it == 0.toByte() }) throw SecurityException("X25519: low-order key refused")
        return out
    }

    /** Public key of a raw private scalar = X25519(priv, 9). */
    fun x25519Public(priv32: ByteArray): ByteArray = x25519(priv32, BASE_POINT)

    /** HKDF-SHA256 (RFC 5869). */
    fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val prk = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(if (salt.isEmpty()) ByteArray(32) else salt, "HmacSHA256"))
            doFinal(ikm)
        }
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(prk, "HmacSHA256")) }
        val out = java.io.ByteArrayOutputStream()
        var t = ByteArray(0)
        var i = 1
        while (out.size() < length) {
            mac.update(t); mac.update(info); mac.update(i.toByte())
            t = mac.doFinal()
            out.write(t)
            i++
        }
        return out.toByteArray().copyOf(length)
    }

    private fun be64(v: Long) = ByteArray(8) { i -> (v ushr (56 - 8 * i)).toByte() }
    private fun hexDecode(h: String) = ByteArray(h.length / 2) { i -> h.substring(2 * i, 2 * i + 2).toInt(16).toByte() }
    private fun b64uDecode(v: String?): ByteArray? =
        v?.let { runCatching { Base64.getUrlDecoder().decode(it.trimEnd('=')) }.getOrNull() }

    // ---------------------------------------------------------------- phone flow

    /** A response written to the server, waiting for the user to compare the SAS. Holds P in memory only. */
    class Pending internal constructor(
        val sas: String,
        internal val respUrl: String,
        internal val p: ByteArray,
        internal val idHex: String,
    )

    private fun pairingRoot(dav: WebDavClient, creds: DavCredentials.Account, server: String): String =
        "${dav.findAccountBase(server, creds).trimEnd('/')}/HopMap/$PAIRING_FOLDER"

    /**
     * Step 1 (after the in-app scan and the user's confirmation): checks the QR, writes
     * `pairing/<id>.resp.json` (create-only) and returns the SAS to show. Nothing is sealed yet.
     */
    @Throws(Exception::class)
    fun start(context: Context, rawQr: String): Pending {
        if (Build.VERSION.SDK_INT < 33) throw Exception("Pairing needs Android 13 or newer (X25519)")
        val qr = parseQr(rawQr)
        checkExpiry(
            qr, System.currentTimeMillis() / 1000,
            SecureStore.loadPairingMaxTtlSec(context), SecureStore.loadPairingClockSkewMs(context) / 1000,
        )
        val account = SecureStore.loadAccount(context)
            ?: throw Exception("Sign in with a Murena account first (the WebDAV folder carries the pairing)")
        val dav = WebDavClient()
        val creds = DavCredentials.Account(account.loginName, account.appPassword)
        val root = pairingRoot(dav, creds, account.server)
        dav.mkcol("${root.substringBeforeLast('/')}", creds)
        dav.mkcol(root, creds)
        val resp = respond(qr, System.currentTimeMillis())
        val url = "$root/${qr.idHex}.resp.json"
        try {
            dav.putConditional(url, resp.json.toString().toByteArray(Charsets.UTF_8), creds, ifMatch = null)
        } catch (e: WebDavClient.PreconditionFailedException) {
            throw Exception("This pairing code was already used: start again on the computer")
        }
        LogFile.log(TAG, "pairing v2: response written (id ${qr.idHex.take(8)}…), waiting for the code check")
        return Pending(resp.sas, url, resp.p, qr.idHex)
    }

    /**
     * Step 2a, the user tapped "Matches": seals the trace for the viewer with P, publishes
     * keystore.sealed.viewer, keeps P for the periodic re-seal, deletes the response file.
     */
    @Throws(Exception::class)
    fun confirm(context: Context, pending: Pending) {
        val account = SecureStore.loadAccount(context) ?: throw Exception("Not signed in")
        val dav = WebDavClient()
        val creds = DavCredentials.Account(account.loginName, account.appPassword)
        val base = dav.findAccountBase(account.server, creds)
        val passphrase = passphraseOf(pending.p)
        val solo = SoloSync.prepare(context, dav, account, base, SecureStore.getOrCreateMemberId(context))
        solo.publishSealedTraceAs(context, passphrase, VIEWER_SEALED_NAME)
        SecureStore.saveViewerPassphrase(context, passphrase)
        SecureStore.saveViewerResealedAt(context, System.currentTimeMillis())
        runCatching { dav.delete(pending.respUrl, creds) }
        pending.p.fill(0)
        SecureStore.logEvent(context, "pairing_completed", "id=${pending.idHex.take(8)}…")
        LogFile.log(TAG, "pairing v2 completed (viewer copy published, response deleted)")
    }

    /** Step 2b, the user tapped "Doesn't match" (or cancelled): deletes the response, publishes nothing. */
    fun abort(context: Context, pending: Pending) {
        pending.p.fill(0)
        runCatching {
            val account = SecureStore.loadAccount(context) ?: return
            WebDavClient().delete(pending.respUrl, DavCredentials.Account(account.loginName, account.appPassword))
        }
        SecureStore.logEvent(context, "pairing_aborted", "id=${pending.idHex.take(8)}…")
        LogFile.log(TAG, "pairing v2 aborted by the user (response deleted, nothing published)")
    }

    fun isPaired(context: Context): Boolean = SecureStore.loadViewerPassphrase(context) != null

    /** Unpair: deletes keystore.sealed.viewer from the server and forgets P. */
    @Throws(Exception::class)
    fun unpair(context: Context) {
        SecureStore.loadAccount(context)?.let { account ->
            val dav = WebDavClient()
            val creds = DavCredentials.Account(account.loginName, account.appPassword)
            val base = dav.findAccountBase(account.server, creds)
            val solo = SoloSync.prepare(context, dav, account, base, SecureStore.getOrCreateMemberId(context))
            solo.deleteFile(VIEWER_SEALED_NAME)
            runCatching { StatusPublisher.deleteFiles(solo) } // F6/F10: no status or request for an unpaired viewer
        }
        SecureStore.clearViewerPassphrase(context)
        SecureStore.logEvent(context, "pairing_removed", "")
        LogFile.log(TAG, "desktop app unpaired (viewer copy deleted)")
    }

    /**
     * Called from the sync cycles: re-seals keystore.sealed.viewer when paired and the last
     * re-seal is older than the user setting, so the desktop app stays current (spec §9).
     */
    /** Which viewer-copy step is due now (see [ViewerCopyPlan]); cheap: no disk read of the trace. */
    private fun viewerStep(context: Context, nowMs: Long): ViewerCopyPlan.Step {
        val covered = SecureStore.loadViewerCoveredIso(context)
        val lastPos = SecureStore.loadOwnLastPosition(context)?.let {
            runCatching { JSONObject(it).optJSONObject("properties")?.optString("timestamp", "") }.getOrNull()
        } ?: ""
        return ViewerCopyPlan.next(
            paired = SecureStore.loadViewerPassphrase(context) != null,
            deltaEnabled = SecureStore.loadViewerDeltaEnabled(context),
            nowMs = nowMs,
            lastBaseMs = SecureStore.loadViewerResealedAt(context),
            lastUploadMs = maxOf(SecureStore.loadViewerResealedAt(context), SecureStore.loadViewerLastUploadAt(context)),
            baseId = SecureStore.loadViewerBaseId(context),
            newPoints = lastPos.isNotEmpty() && lastPos > covered,
            resealIntervalMs = SecureStore.loadViewerResealIntervalMs(context),
            baseIntervalMs = SecureStore.loadViewerBaseIntervalMs(context),
            deltaMinIntervalMs = SecureStore.loadViewerDeltaMinIntervalMs(context),
        )
    }

    /** Is a viewer-copy step due? (paired and the base or a delta is due). */
    fun viewerCopyDue(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean =
        viewerStep(context, nowMs) != ViewerCopyPlan.Step.NONE

    /**
     * Called from the upload slot. F9-4: the whole base is re-sealed rarely (hourly with deltas OFF,
     * daily with deltas ON), and with deltas ON new points go out as small delta files in between.
     * Neither carries the raw trace (F9-3).
     */
    fun resealViewerIfDue(context: Context, solo: SoloSync) {
        val passphrase = SecureStore.loadViewerPassphrase(context) ?: return
        val now = System.currentTimeMillis()
        val step = viewerStep(context, now)
        if (step == ViewerCopyPlan.Step.NONE) return
        runCatching {
            if (step == ViewerCopyPlan.Step.BASE) {
                val useDelta = SecureStore.loadViewerDeltaEnabled(context)
                val baseId = if (useDelta) now.toString() else null
                val covered = solo.publishSealedTraceAs(context, passphrase, VIEWER_SEALED_NAME, baseId)
                SecureStore.saveViewerResealedAt(context, now)
                SecureStore.saveViewerLastUploadAt(context, now)
                SecureStore.saveViewerCoveredIso(context, covered)
                if (useDelta) {
                    SecureStore.saveViewerBaseId(context, now)
                    SecureStore.saveViewerDeltaSeq(context, 0L)
                    solo.purgeOldViewerDeltas(baseId)
                }
            } else {
                val baseId = SecureStore.loadViewerBaseId(context).toString()
                val seq = SecureStore.loadViewerDeltaSeq(context)
                val covered = solo.publishViewerDelta(context, passphrase, baseId, seq, SecureStore.loadViewerCoveredIso(context))
                SecureStore.saveViewerLastUploadAt(context, now)
                if (covered != null) {
                    SecureStore.saveViewerCoveredIso(context, covered)
                    SecureStore.saveViewerDeltaSeq(context, seq + 1)
                }
            }
        }.onFailure { LogFile.log(TAG, "viewer copy step failed: ${LogFile.brief(it)}") }
    }
}
package io.github.vipemee.hopmap.pairing

import android.content.Context
import android.os.Build
// java.util.Base64 (API 26+, also works in JVM unit tests)
import io.github.vipemee.hopmap.auth.MurenaClient
import io.github.vipemee.hopmap.auth.SecureStore
import io.github.vipemee.hopmap.sync.SoloSync
import io.github.vipemee.hopmap.util.LogFile
import io.github.vipemee.hopmap.webdav.DavCredentials
import io.github.vipemee.hopmap.webdav.WebDavClient
import org.json.JSONObject
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Desktop↔phone pairing (APP side, Signal-style), bootstrapping the seal passphrase of the
 * PC webapp without typing it on the phone:
 *
 * - The viewer publishes `HopMap/pairing/<random-id>.json` containing ONLY public material
 *   (its ephemeral X25519 public key, nonce, salt, KDF iterations, creation time, TTL) plus
 *   the payload: a fresh random passphrase encrypted with key = KDF(ECDH(phone, viewer) || code6).
 * - The phone fetches the file (by id, or the single pending one), derives the same key from its
 *   ephemeral private key + the 6-digit code, decrypts the passphrase, and re-seals the trace as
 *   `keystore.sealed.viewer` with it — the phone's original keystore.sealed is never touched,
 *   so the original passphrase never leaves the phone.
 * - The pairing file is one-time: deleted right after use; files older than their TTL (clamped
 *   to a user setting) are refused.
 *
 * Hardening: the 6-digit code is never sent in clear and never logged; the payload key needs one
 * party's ECDH private key, so a WebDAV-only attacker cannot brute-force the code offline against
 * the payload. No secret (code, passphrase, keys) is ever written to the log.
 */
object Pairing {

    private const val TAG = "Pairing"
    const val PAIRING_FOLDER = "pairing"
    const val VIEWER_SEALED_NAME = "keystore.sealed.viewer"

    data class Result(val fileId: String, val fingerprint: String)

    // --- Pure crypto (unit-testable, no Android deps beyond Base64/JSON) ---

    /** Viewer side: encrypt [payload] for the phone holding [phonePub]. Returns the pairing-file fields. */
    fun encryptPayloadForPhone(phonePubRawB64: String, passphrase: String, code6: String, iter: Int, nowMs: Long, ttlSec: Long): JSONObject {
        val kpg = KeyPairGenerator.getInstance("X25519")
        val viewerKp = kpg.generateKeyPair()
        val shared = x25519(viewerKp.private, phonePubRawB64)
        val salt = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
        val nonce = ByteArray(12).also { java.security.SecureRandom().nextBytes(it) }
        val key = kdf(shared, code6, salt, iter)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        val payload = cipher.doFinal(passphrase.toByteArray(Charsets.UTF_8))
        return JSONObject()
            .put("v", 1)
            .put("createdAt", nowMs)
            .put("ttlSec", ttlSec)
            .put("viewerPub", java.util.Base64.getEncoder().encodeToString(rawPub(java.util.Base64.getEncoder().encodeToString(viewerKp.public.encoded))))
            .put("salt", java.util.Base64.getEncoder().encodeToString(salt))
            .put("nonce", java.util.Base64.getEncoder().encodeToString(nonce))
            .put("iter", iter)
            .put("payload", java.util.Base64.getEncoder().encodeToString(payload))
    }

    /** Phone side: decrypt the payload from [fileJson] with the phone identity private key + 6-digit code. */
    fun decryptPayload(fileJson: JSONObject, identityPrivB64: String, code6: String, maxIter: Int): String {
        val viewerPubB64 = fileJson.getString("viewerPub")
        val salt = java.util.Base64.getDecoder().decode(fileJson.getString("salt"))
        val nonce = java.util.Base64.getDecoder().decode(fileJson.getString("nonce"))
        val iter = fileJson.getInt("iter").coerceIn(1, maxIter)
        val payload = java.util.Base64.getDecoder().decode(fileJson.getString("payload"))
        val priv = KeyFactory.getInstance("X25519")
            .generatePrivate(java.security.spec.PKCS8EncodedKeySpec(java.util.Base64.getDecoder().decode(identityPrivB64)))
        val shared = x25519(priv, viewerPubB64)
        val key = kdf(shared, code6, salt, iter)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        return String(cipher.doFinal(payload), Charsets.UTF_8)
    }

    // X.509 SubjectPublicKeyInfo prefix for a raw X25519 public key (id-X25519).
    private val X25519_X509_PREFIX = byteArrayOf(
        0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x6e, 0x03, 0x21, 0x00,
    )

    /** Raw 32-byte X25519 public key from an X.509-encoded one (what Java's KeyPair gives). */
    private fun rawPub(x509B64: String): ByteArray {
        val enc = java.util.Base64.getDecoder().decode(x509B64)
        return enc.copyOfRange(enc.size - 32, enc.size)
    }

    private fun x25519(priv: java.security.PrivateKey, peerPubRawB64: String): ByteArray {
        // Wire format is the RAW 32-byte key (what the viewer's X25519 lib uses);
        // wrap it into X.509 for Java's KeyFactory.
        val raw = java.util.Base64.getDecoder().decode(peerPubRawB64)
        val pub = KeyFactory.getInstance("X25519")
            .generatePublic(X509EncodedKeySpec(X25519_X509_PREFIX + raw))
        val ka = KeyAgreement.getInstance("X25519")
        ka.init(priv)
        ka.doPhase(pub, true)
        return ka.generateSecret()
    }

    private fun kdf(shared: ByteArray, code6: String, salt: ByteArray, iter: Int): ByteArray {
        // PBKDF2-HMAC-SHA256 over the RAW bytes shared||code — must match the viewer's
        // WebCrypto PBKDF2 exactly. PBEKeySpec is NOT equivalent here: it re-encodes the
        // password chars as UTF-8, so any shared-secret byte > 0x7F changes the key
        // (that mismatch caused AEADBadTagException on decrypt).
        val password = shared + code6.toByteArray(Charsets.UTF_8)
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(password, "HmacSHA256"))
        var u = mac.doFinal(salt + byteArrayOf(0, 0, 0, 1))
        var out = u.copyOf()
        for (i in 2..iter) {
            u = mac.doFinal(u)
            for (j in out.indices) out[j] = (out[j].toInt() xor u[j].toInt()).toByte()
        }
        return out // 32 bytes = one PBKDF2 block = 256-bit key
    }

    /** Phone long-term X25519 identity keypair, generated once and persisted (privB64, pubB64). */
    fun identityKeyPair(context: Context): Pair<String, String> {
        val stored = SecureStore.loadPairingIdentity(context) ?: run {
            val kp = KeyPairGenerator.getInstance("X25519").generateKeyPair()
            val pub = java.util.Base64.getEncoder().encodeToString(kp.public.encoded)
            val priv = java.util.Base64.getEncoder().encodeToString(kp.private.encoded)
            SecureStore.savePairingIdentity(context, priv, pub)
            return Pair(priv, pub)
        }
        return Pair(stored.substringBefore(':'), stored.substringAfter(':'))
    }

    /** Phone identity PUBLIC key in wire format (raw 32-byte X25519, base64) — what the viewer expects. */
    fun identityPubRawB64(context: Context): String =
        java.util.Base64.getEncoder().encodeToString(rawPub(identityKeyPair(context).second))

    /** SHA-256 of the phone's long-term identity public key (raw bytes), grouped hex — the "safety number". */
    fun identityFingerprint(context: Context): String {
        if (Build.VERSION.SDK_INT < 33) return "unsupported (Android < 13)"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(rawPub(identityKeyPair(context).second))
        return digest.joinToString("") { "%02x".format(it) }
            .chunked(4).joinToString(" ")
    }

    /**
     * Publishes the phone's pairing identity PUBLIC key to `HopMap/pairing/phone-pub.json`
     * (public material only — no private key, no secret), so the viewer can fetch it
     * automatically instead of asking the user to paste it. The fingerprint stays the
     * verification value on both sides.
     */
    fun publishIdentityPub(context: Context) {
        runCatching {
            if (Build.VERSION.SDK_INT < 33) return
            val account = SecureStore.loadAccount(context) ?: return
            val dav = WebDavClient()
            val creds = DavCredentials.Account(account.loginName, account.appPassword)
            val base = dav.findAccountBase(account.server, creds)
            val root = "$base/HopMap/$PAIRING_FOLDER"
            dav.mkcol(root, creds) // 405 = already exists
            val f = JSONObject()
                .put("v", 1)
                .put("pub", identityPubRawB64(context))
                .put("fingerprint", identityFingerprint(context))
                .put("publishedAt", System.currentTimeMillis())
            dav.put("$root/phone-pub.json", f.toString().toByteArray(Charsets.UTF_8), creds)
            LogFile.log(TAG, "phone identity pub published to $PAIRING_FOLDER/phone-pub.json (public only)")
        }.onFailure { LogFile.log(TAG, "publish phone-pub failed: ${it.message}") }
    }

    /** Lists the pending pairing file ids in HopMap/pairing/ (empty when none/unreachable). */
    fun listPendingPairingIds(context: Context): List<String> {
        val account = SecureStore.loadAccount(context) ?: return emptyList()
        return runCatching {
            val dav = WebDavClient()
            val creds = DavCredentials.Account(account.loginName, account.appPassword)
            val base = dav.findAccountBase(account.server, creds)
            dav.list("$base/HopMap/$PAIRING_FOLDER", creds)
                .filter { !it.isCollection && it.href.endsWith(".json") && !it.href.endsWith("phone-pub.json") }
                .map { it.href.substringAfterLast('/').removeSuffix(".json") }
        }.getOrDefault(emptyList())
    }

    // --- Full flow (needs a Murena account: the WebDAV folder is the rendezvous channel) ---

    @Throws(Exception::class)
    fun completePairing(context: Context, code6: String, fileId: String?): Result {
        if (Build.VERSION.SDK_INT < 33) throw Exception("Pairing needs Android 13+ (X25519)")
        if (!Regex("^\\d{6}$").matches(code6)) throw Exception("The pairing code is the 6 digits shown by the desktop app")
        val account: MurenaClient.AppCredentials = SecureStore.loadAccount(context)
            ?: throw Exception("Sign in with a Murena account first (the WebDAV folder is the rendezvous channel)")
        val dav = WebDavClient()
        val creds = DavCredentials.Account(account.loginName, account.appPassword)
        val base = dav.findAccountBase(account.server, creds)
        val pairingRoot = "$base/HopMap/$PAIRING_FOLDER"
        // The viewer waits for phone-pub.json before it publishes its encrypted request: publish
        // it on EVERY path (the deep-link / scanner path never opened the dialog that did it,
        // so the viewer waited forever).
        publishIdentityPub(context)

        // Locate the pairing file: explicit id, or the single pending one (phone-pub.json is
        // our own public key, not a request).
        val id = fileId ?: run {
            val entries = try {
                dav.list(pairingRoot, creds).filter {
                    !it.isCollection && it.href.endsWith(".json") && !it.href.endsWith("phone-pub.json")
                }
            } catch (e: Exception) {
                throw Exception("No pairing request found (is the desktop app waiting?)")
            }
            if (entries.size != 1) throw Exception("${entries.size} pairing request(s) pending — give the file id")
            entries[0].href.substringAfterLast('/').removeSuffix(".json")
        }
        // The viewer shows the QR before it publishes the pairing file (it waits for our
        // phone-pub.json first, polling every ~3 s): poll the file instead of failing
        // instantly with 404. Wait budget = user setting.
        var fileBytes: ByteArray? = null
        val deadline = System.currentTimeMillis() + SecureStore.loadPairingFileWaitMs(context)
        while (fileBytes == null && System.currentTimeMillis() < deadline) {
            try {
                fileBytes = dav.get("$pairingRoot/$id.json", creds)
            } catch (e: java.io.IOException) {
                // 404 = not published yet; 423 = exists but locked by the viewer's upload.
                // Both are transient — keep waiting.
                if (!e.message.orEmpty().contains("404") && !e.message.orEmpty().contains("423")) throw e
                LogFile.log(TAG, "pairing file not ready yet (${e.message}), waiting…")
                Thread.sleep(1_000L)
            }
        }
        if (fileBytes == null) throw Exception("Pairing request not found on the server yet (is the desktop app waiting?)")
        val fileJson = JSONObject(String(fileBytes, Charsets.UTF_8))

        // TTL: refuse expired files; clamp the file's ttl to the user setting.
        val ttlSec = fileJson.optLong("ttlSec", 600L)
            .coerceAtMost(SecureStore.loadPairingMaxTtlSec(context))
        val createdAt = fileJson.optLong("createdAt", 0L)
        // A createdAt in the future (beyond the clock-skew allowance) would extend the TTL at will.
        val ageMs = System.currentTimeMillis() - createdAt
        if (createdAt <= 0 || ageMs > ttlSec * 1000L || ageMs < -SecureStore.loadPairingClockSkewMs(context)) {
            runCatching { dav.delete("$pairingRoot/$id.json", creds) }
            throw Exception("Pairing request expired")
        }

        // Decrypt the fresh passphrase (wrong code → GCM tag failure). The viewer encrypted to
        // the phone's long-term identity key (shown as fingerprint), so decrypt with its private half.
        val (identityPriv) = identityKeyPair(context)
        val passphrase = decryptPayload(fileJson, identityPriv, code6, SecureStore.loadPairingKdfMaxIterations(context).toInt())

        // Re-seal the trace for the viewer with that passphrase (original keystore.sealed untouched).
        val solo = SoloSync.prepare(context, dav, account, base, SecureStore.getOrCreateMemberId(context))
        solo.publishSealedTraceAs(context, passphrase, VIEWER_SEALED_NAME)

        // One-time use: delete the pairing file. Never log code/passphrase/keys.
        dav.delete("$pairingRoot/$id.json", creds)
        SecureStore.logEvent(context, "pairing_completed", "id=${id.take(8)}…")
        LogFile.log(TAG, "pairing completed (file $id…, viewer sealed copy published, file deleted)")
        return Result(id, identityFingerprint(context))
    }
}

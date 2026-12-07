package io.github.vipemee.hopmap.pairing

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.SecureRandom
import java.util.Base64

/** Pairing v2 (docs/PAIRING-V2.md): primitives against RFC vectors, protocol round trip, refusals. */
class PairingTest {

    private fun hex(s: String) = ByteArray(s.length / 2) { i -> s.substring(2 * i, 2 * i + 2).toInt(16).toByte() }
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
    private val b64u = Base64.getUrlEncoder().withoutPadding()

    private fun qrString(id: ByteArray, vk: ByteArray, s: ByteArray, exp: Long) =
        "hopmap-pair:v2?id=${id.hex()}&vk=${b64u.encodeToString(vk)}&s=${b64u.encodeToString(s)}&exp=$exp"

    private fun rnd(n: Int) = ByteArray(n).also { SecureRandom().nextBytes(it) }

    // ------------------------------------------------------------ primitives vs RFCs

    @Test
    fun `x25519 matches RFC 7748 section 6_1`() {
        val alicePriv = hex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        val bobPriv = hex("5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb")
        assertEquals("8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a", Pairing.x25519Public(alicePriv).hex())
        assertEquals("de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f", Pairing.x25519Public(bobPriv).hex())
        val shared = "4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742"
        assertEquals(shared, Pairing.x25519(alicePriv, Pairing.x25519Public(bobPriv)).hex())
        assertEquals(shared, Pairing.x25519(bobPriv, Pairing.x25519Public(alicePriv)).hex())
    }

    @Test
    fun `hkdf matches RFC 5869 test case 1`() {
        val okm = Pairing.hkdfSha256(
            ikm = ByteArray(22) { 0x0b },
            salt = hex("000102030405060708090a0b0c"),
            info = hex("f0f1f2f3f4f5f6f7f8f9"),
            length = 42,
        )
        assertEquals("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865", okm.hex())
    }

    @Test
    fun `low-order peer key is refused`() {
        try {
            Pairing.x25519(rnd(32), ByteArray(32)) // u = 0 → all-zero shared secret
            fail("an all-zero shared secret must be refused")
        } catch (expected: Exception) {
        }
    }

    // ------------------------------------------------------------ protocol

    @Test
    fun `round trip - viewer recovers P and both sides show the same SAS`() {
        val viewerPriv = rnd(32)
        val qr = Pairing.parseQr(qrString(rnd(16), Pairing.x25519Public(viewerPriv), rnd(16), 2_000_000_000L))
        val resp = Pairing.respond(qr, nowMs = 1_800_000_000_000L)
        val (p, viewerSas) = Pairing.viewerOpen(qr, viewerPriv, resp.json)
        assertArrayEquals(resp.p, p)
        assertEquals(resp.sas, viewerSas)
        assertTrue(Regex("^\\d{3} \\d{3}$").matches(resp.sas))
        // Nothing secret in the file the server stores.
        val file = resp.json.toString()
        assertTrue(!file.contains(Base64.getEncoder().encodeToString(resp.p)))
        assertTrue(!file.contains(Pairing.passphraseOf(resp.p)))
    }

    @Test
    fun `tampered response or wrong QR secret does not decrypt`() {
        val viewerPriv = rnd(32)
        val id = rnd(16); val s = rnd(16)
        val qr = Pairing.parseQr(qrString(id, Pairing.x25519Public(viewerPriv), s, 2_000_000_000L))
        val resp = Pairing.respond(qr, 0L)

        // Server swaps the phone key for its own (MITM attempt).
        val swapped = JSONObject(resp.json.toString())
            .put("pk", Base64.getEncoder().encodeToString(Pairing.x25519Public(rnd(32))))
        expectFailure { Pairing.viewerOpen(qr, viewerPriv, swapped) }

        // Ciphertext bit flip.
        val ct = Base64.getDecoder().decode(resp.json.getString("ct")).also { it[0] = (it[0].toInt() xor 1).toByte() }
        expectFailure { Pairing.viewerOpen(qr, viewerPriv, JSONObject(resp.json.toString()).put("ct", Base64.getEncoder().encodeToString(ct))) }

        // A viewer that does not hold s (the server never sees the QR) cannot open it.
        val qrWrongS = Pairing.parseQr(qrString(id, Pairing.x25519Public(viewerPriv), rnd(16), 2_000_000_000L))
        expectFailure { Pairing.viewerOpen(qrWrongS, viewerPriv, resp.json) }

        // Changing exp changes the transcript: refused too.
        val qrOtherExp = Pairing.parseQr(qrString(id, Pairing.x25519Public(viewerPriv), s, 2_000_000_001L))
        expectFailure { Pairing.viewerOpen(qrOtherExp, viewerPriv, resp.json) }

        // Version other than 2 is refused.
        expectFailure { Pairing.viewerOpen(qr, viewerPriv, JSONObject(resp.json.toString()).put("v", 1)) }
    }

    @Test
    fun `QR parsing refuses v1 and malformed codes`() {
        val vk = b64u.encodeToString(rnd(32)); val s = b64u.encodeToString(rnd(16)); val id = rnd(16).hex()
        for (bad in listOf(
            "hopmap-pair://0123456789abcdef0123456789abcdef",               // v1
            "hopmap-pair://0123456789abcdef0123456789abcdef?code=123456",   // v1 with code
            "https://example.org/?id=$id",
            "hopmap-pair:v2?id=xyz&vk=$vk&s=$s&exp=1",                       // bad id
            "hopmap-pair:v2?id=$id&vk=${b64u.encodeToString(rnd(31))}&s=$s&exp=1", // short key
            "hopmap-pair:v2?id=$id&vk=$vk&s=${b64u.encodeToString(rnd(8))}&exp=1",  // short secret
            "hopmap-pair:v2?id=$id&vk=$vk&s=$s",                             // no exp
        )) {
            try {
                Pairing.parseQr(bad)
                fail("must refuse: $bad")
            } catch (expected: IllegalArgumentException) {
            }
        }
        assertEquals(id, Pairing.parseQr("hopmap-pair:v2?id=$id&vk=$vk&s=$s&exp=5").idHex)
    }

    @Test
    fun `expiry - expired and too-long-lived codes are refused, skew tolerated`() {
        val qr = Pairing.parseQr(qrString(rnd(16), rnd(32), rnd(16), exp = 10_000L))
        Pairing.checkExpiry(qr, nowSec = 9_500L, maxTtlSec = 600, skewSec = 0)        // ok
        Pairing.checkExpiry(qr, nowSec = 10_050L, maxTtlSec = 600, skewSec = 120)     // late but within skew
        expectFailure { Pairing.checkExpiry(qr, nowSec = 10_200L, maxTtlSec = 600, skewSec = 120) } // expired
        expectFailure { Pairing.checkExpiry(qr, nowSec = 1_000L, maxTtlSec = 600, skewSec = 120) }  // 9000 s ahead
    }

    // ------------------------------------------------------------ shared test vectors

    /**
     * Fixed inputs → fixed outputs, copied byte for byte into docs/PAIRING-V2.md §13 so the viewer
     * (JavaScript) can prove it derives exactly the same values.
     */
    @Test
    fun `test vectors are stable`() {
        val viewerPriv = hex("a0a1a2a3a4a5a6a7a8a9aaabacadaeafb0b1b2b3b4b5b6b7b8b9babbbcbdbebf")
        val phonePriv = hex("c0c1c2c3c4c5c6c7c8c9cacbcccdcecfd0d1d2d3d4d5d6d7d8d9dadbdcdddedf")
        val id = hex("00112233445566778899aabbccddeeff")
        val s = hex("101112131415161718191a1b1c1d1e1f")
        val exp = 1_800_000_000L
        val p = hex("e0e1e2e3e4e5e6e7e8e9eaebecedeeeff0f1f2f3f4f5f6f7f8f9fafbfcfdfeff")
        val nonce = hex("202122232425262728292a2b")
        val qr = Pairing.parseQr(qrString(id, Pairing.x25519Public(viewerPriv), s, exp))
        val resp = Pairing.buildResponse(qr, phonePriv, p, nonce, createdAtMs = 1_799_999_990_000L)
        val pk = Pairing.x25519Public(phonePriv)
        val th = Pairing.transcriptHash(qr, pk)
        val (kEnc, kSas) = Pairing.deriveKeys(Pairing.x25519(phonePriv, qr.vk), s, th)
        val ct = Base64.getDecoder().decode(resp.json.getString("ct"))

        val actual = linkedMapOf(
            "vk" to qr.vk.hex(),
            "pk" to pk.hex(),
            "shared" to Pairing.x25519(phonePriv, qr.vk).hex(),
            "th" to th.hex(),
            "K_enc" to kEnc.hex(),
            "K_sas" to kSas.hex(),
            "ct" to ct.hex(),
            "SAS" to resp.sas,
            "passphrase" to Pairing.passphraseOf(p),
        )
        java.io.File("build/pairing-v2-vectors.txt").writeText(actual.entries.joinToString("\n") { "${it.key} = ${it.value}" })
        for ((k, v) in EXPECTED) assertEquals("vector $k", v, actual[k])
        // The viewer side opens it with the same result.
        val (p2, sas2) = Pairing.viewerOpen(qr, viewerPriv, resp.json)
        assertArrayEquals(p, p2)
        assertEquals(resp.sas, sas2)
    }

    private val EXPECTED = mapOf(
        "vk" to "605a725d2a4adfeeb1a29e17edd621c1b7593ee8cdbc44ac6c4ab6e2f805d23c",
        "pk" to "dc2cca31e8e43bbd91dff7e475cca3347eb478107d5bd765aba4ae4a30c35d44",
        "shared" to "3b87c5035cce13678dd93d2dbc3a3d42039ebec86444a1ff82cd61b84c6fe968",
        "th" to "87503fb55fafeb13964c61bf978ab63c6297d8c48685c44f46c71c93f8238735",
        "K_enc" to "c39c2b5b20a42b1e35f29b8daf2f4182752f3927d3dc24fd5e491e19fc5b13f8",
        "K_sas" to "787320e51a424768cc586c209570e86ee0fc959ce9d4248db17a97d3a8df00d5",
        "ct" to "b3a8f526b7c95db99d731a02a6975270f47cfda961c7d5ac9b0109c6a88476c36d081cce6fabe1d0d7bdf3e196f5d51c",
        "SAS" to "300 277",
        "passphrase" to "4OHi4-Tl5ufo6err7O3u7_Dx8vP09fb3-Pn6-_z9_v8",
    )

    private fun expectFailure(block: () -> Unit) {
        try {
            block()
            fail("expected a failure")
        } catch (e: AssertionError) {
            throw e
        } catch (expected: Exception) {
        }
    }
}

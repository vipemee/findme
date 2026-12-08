package io.github.vipemee.hopmap.util

import org.json.JSONObject

/**
 * A1-12: hides payload sizes. A ciphertext's size gives away its plaintext size (how many
 * points a day holds, whether a position carries extra fields). Before encryption, a JSON
 * object gets a `_pad` string of spaces so its UTF-8 size is a multiple of the bucket.
 * Readers parse JSON and ignore the unknown field, so the format stays compatible.
 */
object Padding {

    const val FIELD = "_pad"

    /** [json] padded to a multiple of [bucket] bytes; unchanged if [bucket] <= 0 or not an object. */
    fun padJson(json: String, bucket: Int): String {
        if (bucket <= 0) return json
        val o = try { JSONObject(json) } catch (e: Exception) { return json }
        o.remove(FIELD)
        o.put(FIELD, "")
        val base = o.toString().toByteArray(Charsets.UTF_8).size
        val target = ((base + bucket - 1) / bucket) * bucket
        o.put(FIELD, " ".repeat(target - base))
        return o.toString()
    }
}

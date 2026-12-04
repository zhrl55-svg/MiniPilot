package com.openminis.app.pocketagent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.security.MessageDigest

/**
 * Canonical JSON for pocket capability contracts (scheme `canonical-json-sha256`,
 * see D:/pocket-agent/contracts). The output is what the execution surface and
 * evidence signatures hash, so it must stay byte-for-byte reproducible:
 * - object keys sorted, arrays keep their order;
 * - no insignificant whitespace;
 * - numbers and booleans printed as their literal source text;
 * - strings JSON-escaped, but non-ASCII characters left as-is (no \uXXXX).
 */
object PocketContractCanonicalizer {

    fun canonicalJson(element: JsonElement): String = StringBuilder().also { appendCanonical(element, it) }.toString()

    fun sha256(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return buildString(digest.size * 2) {
            for (byte in digest) {
                val bits = byte.toInt() and 0xff
                append(HEX_DIGITS[bits ushr 4])
                append(HEX_DIGITS[bits and 0x0f])
            }
        }
    }

    private fun appendCanonical(element: JsonElement, out: StringBuilder) {
        when (element) {
            is JsonObject -> {
                out.append('{')
                var first = true
                for ((key, value) in element.entries.sortedBy { it.key }) {
                    if (!first) out.append(',')
                    first = false
                    appendQuoted(key, out)
                    out.append(':')
                    appendCanonical(value, out)
                }
                out.append('}')
            }

            is JsonArray -> {
                out.append('[')
                element.forEachIndexed { index, value ->
                    if (index > 0) out.append(',')
                    appendCanonical(value, out)
                }
                out.append(']')
            }

            // Covers JsonNull too: its content is the literal "null".
            is JsonPrimitive -> {
                if (element.isString) appendQuoted(element.content, out) else out.append(element.content)
            }
        }
    }

    private fun appendQuoted(value: String, out: StringBuilder) {
        out.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> if (ch < ' ') {
                    out.append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                } else {
                    out.append(ch)
                }
            }
        }
        out.append('"')
    }

    private const val HEX_DIGITS = "0123456789abcdef"
}
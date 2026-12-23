package com.lan.scanlink

import java.nio.charset.StandardCharsets

/**
 * WMS label codec: RC4 stream cipher over Base32 (RFC 4648 alphabet, unpadded).
 * Ported from http://driftlet.cn/obf.js - keep byte-for-byte compatible.
 */
object Label {
    private const val ALPHA = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
    private const val SALT = "wms-label-v1"
    const val DEFAULT_KEY = "wms-label-default"

    // Built from a code point so the source never carries a literal NUL byte.
    private val NUL: Char = 0.toChar()

    private val LABELS = mapOf(
        "S" to "序列号", "P" to "价格", "D" to "入库日期", "M" to "型号",
        "C" to "CPU", "G" to "显卡", "F" to "配置", "R" to "回收人", "N" to "备注"
    )

    private fun rc4Xor(data: ByteArray, key: ByteArray): ByteArray {
        val s = ByteArray(256) { it.toByte() }
        var j = 0
        for (i in 0..255) {
            j = (j + (s[i].toInt() and 0xff) + (key[i % key.size].toInt() and 0xff)) and 0xff
            val t = s[i]; s[i] = s[j]; s[j] = t
        }
        val out = ByteArray(data.size)
        var a = 0
        var b = 0
        for (k in data.indices) {
            a = (a + 1) and 0xff
            b = (b + (s[a].toInt() and 0xff)) and 0xff
            val t = s[a]; s[a] = s[b]; s[b] = t
            val kIdx = ((s[a].toInt() and 0xff) + (s[b].toInt() and 0xff)) and 0xff
            out[k] = ((data[k].toInt() and 0xff) xor (s[kIdx].toInt() and 0xff)).toByte()
        }
        return out
    }

    private fun keyBytes(key: String): ByteArray {
        val raw = (SALT + NUL + key).toByteArray(StandardCharsets.UTF_8)
        return rc4Xor(raw, raw)
    }

    fun b32(bytes: ByteArray): String {
        var bits = 0
        var acc = 0
        val out = StringBuilder()
        for (byte in bytes) {
            acc = (acc shl 8) or (byte.toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                out.append(ALPHA[(acc shr (bits - 5)) and 31])
                bits -= 5
            }
        }
        if (bits > 0) out.append(ALPHA[(acc shl (5 - bits)) and 31])
        return out.toString()
    }

    fun unb32(text: String): ByteArray {
        var bits = 0
        var acc = 0
        val out = ArrayList<Int>()
        for (ch in text.uppercase()) {
            val value = ALPHA.indexOf(ch)
            if (value < 0) continue
            acc = (acc shl 5) or value
            bits += 5
            if (bits >= 8) {
                out.add((acc shr (bits - 8)) and 0xff)
                bits -= 8
            }
        }
        return ByteArray(out.size) { out[it].toByte() }
    }

    fun encrypt(text: String, key: String): String =
        b32(rc4Xor(text.toByteArray(StandardCharsets.UTF_8), keyBytes(key)))

    fun decrypt(code: String, key: String): String =
        String(rc4Xor(unb32(code), keyBytes(key)), StandardCharsets.UTF_8)

    private val REPLACEMENT: Char = 0xFFFD.toChar()

    fun printable(text: String): Boolean {
        if (text.contains(REPLACEMENT)) return false
        return text.all { c ->
            val u = c.code
            (u in 0x20..0x7E) || (u in 0x3000..0x9FFF) || (u in 0xFF00..0xFFEF) ||
                c == '|' || c == ':'
        }
    }

    data class Field(val key: String, val label: String, val value: String)

    fun parseFields(text: String): List<Field>? {
        val parts = text.split('|').filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null
        val rows = parts.map { part ->
            val index = part.indexOf(':')
            if (index > 0 && index <= 2) {
                val key = part.substring(0, index).uppercase()
                Field(key, LABELS[key] ?: "字段 $key", part.substring(index + 1))
            } else {
                Field("?", "内容", part)
            }
        }
        return if (rows.all { it.key == "?" }) null else rows
    }

    sealed class Outcome {
        object Empty : Outcome()
        object BadFormat : Outcome()
        object WrongKey : Outcome()
        data class Plain(val rows: List<Field>) : Outcome()
        data class Decrypted(val rows: List<Field>) : Outcome()
    }

    fun decodeLabel(code: String, key: String): Outcome {
        val trimmed = code.trim()
        if (trimmed.isEmpty()) return Outcome.Empty
        parseFields(trimmed)?.let { return Outcome.Plain(it) }
        if (!trimmed.all { it.isAsciiLetter() || it in '2'..'7' || it == ' ' || it == '\t' || it == '\n' || it == '\r' }) {
            return Outcome.BadFormat
        }
        val text = decrypt(trimmed, key)
        val rows = parseFields(text)
        return if (rows != null && printable(text)) Outcome.Decrypted(rows) else Outcome.WrongKey
    }

    private val KNOWN_KEYS = setOf("S", "P", "D", "M", "C", "G", "F", "R", "N")

    /**
     * A payload only counts as a label when it carries a serial plus at least one
     * other known WMS key. The same gate guards the decrypted path: exhaustive probing
     * found 32 short base32 inputs (AWRA..AWRN) that decode to a bare "S:".
     */
    fun looksLikeWms(rows: List<Field>): Boolean =
        rows.any { it.key == "S" } && rows.count { it.key in KNOWN_KEYS } >= 2

    /**
     * The phone is the primary decoder: turns a label into its serial number.
     * Anything that is not a label passes through untouched.
     */
    fun serialOf(code: String): Pair<String, List<Field>?> {
        val rows = when (val outcome = decodeLabel(code, DEFAULT_KEY)) {
            is Outcome.Plain -> outcome.rows
            is Outcome.Decrypted -> outcome.rows
            else -> return code to null
        }
        if (!looksLikeWms(rows)) return code to null
        // Short ciphertexts can decode to a bare "S:" by chance; an empty serial must
        // fall back to the original code rather than type nothing.
        val serial = rows.firstOrNull { it.key == "S" }?.value.orEmpty()
        return (if (serial.isEmpty()) code else serial) to rows
    }

    private fun Char.isAsciiLetter() = this in 'A'..'Z' || this in 'a'..'z'
}

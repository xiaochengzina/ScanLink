package com.lan.scanlink

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Same fixture as the Rust suite: vectors generated from the upstream obf.js. */
class LabelTest {
    private val fixture: JSONObject by lazy {
        val text = javaClass.classLoader!!.getResourceAsStream("vectors.json")!!
            .bufferedReader(Charsets.UTF_8).use { it.readText() }
        JSONObject(text)
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    @Test
    fun encryptMatchesJs() {
        val cases = fixture.getJSONArray("vectors")
        assertTrue(cases.length() > 50)
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            assertEquals(
                "encrypt mismatch for ${c.getString("text")} / ${c.getString("key")}",
                c.getString("cipher"),
                Label.encrypt(c.getString("text"), c.getString("key"))
            )
        }
    }

    @Test
    fun decryptMatchesJsIncludingReplacementChars() {
        val cases = fixture.getJSONArray("vectors")
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            assertEquals(c.getString("text"), Label.decrypt(c.getString("cipher"), c.getString("key")))
            assertEquals(
                "wrong-key output differs at $i",
                c.getString("wrong_key"),
                Label.decrypt(c.getString("cipher"), "definitely-wrong")
            )
        }
    }

    @Test
    fun base32MatchesJs() {
        val cases = fixture.getJSONArray("b32")
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val n = c.getInt("n")
            val bytes = ByteArray(n) { ((it * 37 + 11) and 0xff).toByte() }
            assertEquals("b32 n=$n", c.getString("enc"), Label.b32(bytes))
            assertEquals(c.getString("back"), hex(Label.unb32(c.getString("enc"))))
        }
    }

    @Test
    fun unb32IgnoresNonAlphabet() {
        val cases = fixture.getJSONArray("strip")
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            assertEquals("strip ${c.getString("input")}", c.getString("output"), hex(Label.unb32(c.getString("input"))))
        }
    }

    @Test
    fun fieldParsingRules() {
        val rows = Label.parseFields("S:1|P:2")!!
        assertEquals("序列号", rows[0].label)
        assertEquals("价格", rows[1].label)
        assertNull(Label.parseFields("no colon here"))
        assertNull(Label.parseFields("ABC:1"))
        assertNull(Label.parseFields(""))
        assertEquals(2, Label.parseFields("S:1||P:2")!!.size)
        assertEquals("a:b", Label.parseFields("S:a:b")!![0].value)
    }

    @Test
    fun printableRules() {
        assertTrue(Label.printable("S:序列号|N:ok"))
        assertTrue(!Label.printable("N:tab\there"))
        assertTrue(!Label.printable("x" + 0xFFFD.toChar() + "y"))
    }

    @Test
    fun serialExtractionMatchesPc() {
        val cipher = Label.encrypt("S:SN42|P:9|M:x", Label.DEFAULT_KEY)
        val (fromCipher, rows) = Label.serialOf(cipher)
        assertEquals("SN42", fromCipher)
        assertEquals(3, rows!!.size)

        assertEquals("SN7", Label.serialOf("S:SN7|P:8").first)
        assertEquals("HELLO123", Label.serialOf("HELLO123").first)
        assertNull(Label.serialOf("HELLO123").second)
        // A label without S must not swallow the code.
        assertEquals("P:8|M:x", Label.serialOf("P:8|M:x").first)
    }

    @Test
    fun ordinaryCodesPassThrough() {
        val ordinary = arrayOf(
            "6941487207563",
            "123456789012",
            "ABC-1234",
            "https://xcz.me/p?id=7&t=2",
            "MAT:77|LOT:9|SN:12345",
            "SN:12345",
            "234567",
            "N:B2C3D4E5",
            "ME7Q====",
            "A1:B2|C3:D4"
        )
        for (code in ordinary) {
            val (text, rows) = Label.serialOf(code)
            assertEquals("must pass through: $code", code, text)
            assertNull("must not claim fields: $code", rows)
        }
        val (text, rows) = Label.serialOf("S:SN9|P:100|M:x")
        assertEquals("SN9", text)
        assertEquals(3, rows!!.size)
    }

    @Test
    fun serialsAreNeverRewritten() {
        var checked = 0
        for (len in 1..4) {
            val total = (0 until len).fold(1) { acc, _ -> acc * 32 }
            for (raw in 0 until total) {
                var value = raw
                val builder = StringBuilder()
                for (i in 0 until len) {
                    builder.insert(0, "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"[value and 31])
                    value = value shr 5
                }
                val code = builder.toString()
                assertEquals("rewritten: $code", code, Label.serialOf(code).first)
                checked++
            }
        }
        assertTrue(checked > 1000000)
        for (serial in arrayOf("30379", "7000", "SN20261223", "A2B3C4", "AWRA", "AWRN")) {
            assertEquals(serial, Label.serialOf(serial).first)
        }
    }

    @Test
    fun twoFieldLabelRoundtrips() {
        val cipher = Label.encrypt("S:30379|P:7000", Label.DEFAULT_KEY)
        val (text, rows) = Label.serialOf(cipher)
        assertEquals("30379", text)
        assertEquals(2, rows!!.size)
    }

    @Test
    fun outcomeOrderMatchesPage() {
        assertEquals(Label.Outcome.Empty, Label.decodeLabel("", "k"))
        val plain = Label.decodeLabel("S:SN1", "k")
        assertTrue(plain is Label.Outcome.Plain)
        assertEquals(Label.Outcome.BadFormat, Label.decodeLabel("zzz!", "k"))
        val cipher = Label.encrypt("S:SN1|P:9", Label.DEFAULT_KEY)
        val ok = Label.decodeLabel(cipher, Label.DEFAULT_KEY)
        assertTrue("expected Decrypted, got $ok", ok is Label.Outcome.Decrypted)
        assertEquals("9", (ok as Label.Outcome.Decrypted).rows[1].value)
        assertEquals(Label.Outcome.WrongKey, Label.decodeLabel(cipher, "wrong-key"))
        assertNotNull(Label.parseFields("中文:1"))
    }
}

package org.radare.r2pipe.kotlin

import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class R2JsonTest {
    @Test
    fun parsesNestedObjectsArraysPrimitivesAndPreservesKeyOrder() {
        val raw = """
            {
              "core": {
                "file": "malloc://512",
                "size": 512,
                "addr64": 18446744073709551615,
                "negative": -42,
                "ratio": 3.14e-2,
                "active": true,
                "stripped": false,
                "note": null
              },
              "items": [1, "two", {"three": [3]}]
            }
        """.trimIndent()

        val root = R2Json.parse(raw).asObject()
        assertEquals(listOf("core", "items"), root.keys.toList())

        val core = root["core"]!!.asObject()
        assertEquals("malloc://512", core["file"]!!.asString())
        assertEquals(512, core["size"]!!.asInt())
        assertEquals(512L, core["size"]!!.asLong())
        assertEquals(ULong.MAX_VALUE, core["addr64"]!!.asULong())
        assertNull(core["addr64"]!!.asLongOrNull())
        assertEquals("18446744073709551615", core["addr64"]!!.asNumber().raw)
        assertEquals(-42L, core["negative"]!!.asLong())
        assertNull(core["negative"]!!.asULongOrNull())
        assertEquals(0.0314, core["ratio"]!!.asDouble(), 1e-9)
        assertEquals(BigDecimal("3.14e-2"), core["ratio"]!!.asNumber().bigDecimal())
        assertTrue(core["active"]!!.asBoolean())
        assertFalse(core["stripped"]!!.asBoolean())
        assertTrue(core["note"]!!.isNull)

        val items = root["items"]!!.asArray()
        assertEquals(3, items.size)
        assertEquals(1, items[0].asInt())
        assertEquals("two", items[1].asString())
        assertEquals(3, items[2].asObject()["three"]!!.asArray()[0].asInt())
    }

    @Test
    fun parsesStringEscapesUnicodeAndSurrogatePairs() {
        val raw = """{"text":"\"\\\/\b\f\n\r\t\u0041\u4e2d\uD83D\uDE00"}"""
        val text = R2Json.parse(raw).asObject()["text"]!!.asString()
        assertEquals("\"\\/\b\u000C\n\r\tA中😀", text)
    }

    @Test
    fun parsesEmptyContainersAndTopLevelPrimitives() {
        assertEquals(0, R2Json.parse("{}").asObject().size)
        assertEquals(0, R2Json.parse("[]").asArray().size)
        assertEquals("hello", R2Json.parse("\"hello\"").asString())
        assertEquals(0, R2Json.parse("-0").asInt())
        assertTrue(R2Json.parse("true").asBoolean())
        assertFalse(R2Json.parse("false").asBoolean())
        assertTrue(R2Json.parse("null").isNull)
    }

    @Test
    fun toStringProducesValidCompactJson() {
        val original = """{"a":1,"b":"x\n\"y\"","c":[true,false,null,{}]}"""
        val parsed = R2Json.parse(original)
        assertEquals(original, parsed.toString())
        assertEquals(parsed, R2Json.parse(parsed.toString()))
    }

    @Test
    fun typeMismatchesThrowR2PipeJsonExceptionAndOrNullReturnsNull() {
        val value = R2Json.parse("\"text\"")
        assertNull(value.asObjectOrNull())
        assertNull(value.asArrayOrNull())
        assertNull(value.asNumberOrNull())
        assertNull(value.asLongOrNull())
        assertNull(value.asULongOrNull())
        assertNull(value.asBooleanOrNull())
        assertFailsWith<R2PipeJsonException> { value.asObject() }
        assertFailsWith<R2PipeJsonException> { value.asArray() }
        assertFailsWith<R2PipeJsonException> { value.asLong() }
        assertFailsWith<R2PipeJsonException> { value.asBoolean() }
    }

    @Test
    fun rejectsMalformedJsonInputs() {
        val invalid = listOf(
            "",
            "   ",
            "{",
            "[1,]",
            "{\"a\":1,}",
            "{a:1}",
            "{\"a\" 1}",
            "01",
            "-01",
            "-",
            "1.",
            "1e",
            "1e+",
            "\"unterminated",
            "\"raw\nnewline\"",
            "\"\\x\"",
            "\"\\u123\"",
            "\"\\u123g\"",
            "tru",
            "nul",
            "1 2",
            "{} trailing"
        )
        for (input in invalid) {
            assertFailsWith<R2PipeJsonException>("Expected failure for: $input") {
                R2Json.parse(input)
            }
        }
    }

    @Test
    fun rejectsExcessiveNestingDepth() {
        val deep = "[".repeat(600) + "]".repeat(600)
        assertFailsWith<R2PipeJsonException> {
            R2Json.parse(deep)
        }
    }
}

package org.radare.r2pipe.kotlin

import java.math.BigDecimal
import java.util.Collections

/**
 * Lightweight, dependency-free RFC 8259 JSON representation returned by [R2PipeSession.cmdj].
 *
 * Numeric values preserve their exact source representation via [R2JsonNumber.raw],
 * preventing precision loss for 64-bit unsigned addresses emitted by radare2.
 */
sealed interface R2JsonValue {
    val isNull: Boolean
        get() = this is R2JsonNull

    fun asObjectOrNull(): R2JsonObject? = this as? R2JsonObject
    fun asObject(): R2JsonObject = asObjectOrNull()
        ?: throw R2PipeJsonException("Expected JSON object, got ${typeName()}")

    fun asArrayOrNull(): R2JsonArray? = this as? R2JsonArray
    fun asArray(): R2JsonArray = asArrayOrNull()
        ?: throw R2PipeJsonException("Expected JSON array, got ${typeName()}")

    fun asStringOrNull(): String? = (this as? R2JsonString)?.value
    fun asString(): String = asStringOrNull()
        ?: throw R2PipeJsonException("Expected JSON string, got ${typeName()}")

    fun asNumberOrNull(): R2JsonNumber? = this as? R2JsonNumber
    fun asNumber(): R2JsonNumber = asNumberOrNull()
        ?: throw R2PipeJsonException("Expected JSON number, got ${typeName()}")

    fun asIntOrNull(): Int? = asNumberOrNull()?.intOrNull()
    fun asInt(): Int = asNumber().intValue()

    fun asLongOrNull(): Long? = asNumberOrNull()?.longOrNull()
    fun asLong(): Long = asNumber().longValue()

    fun asULongOrNull(): ULong? = asNumberOrNull()?.uLongOrNull()
    fun asULong(): ULong = asNumber().uLongValue()

    fun asDoubleOrNull(): Double? = asNumberOrNull()?.doubleOrNull()
    fun asDouble(): Double = asNumber().doubleValue()

    fun asBooleanOrNull(): Boolean? = (this as? R2JsonBoolean)?.value
    fun asBoolean(): Boolean = asBooleanOrNull()
        ?: throw R2PipeJsonException("Expected JSON boolean, got ${typeName()}")

    private fun typeName(): String = when (this) {
        is R2JsonObject -> "object"
        is R2JsonArray -> "array"
        is R2JsonString -> "string"
        is R2JsonNumber -> "number"
        is R2JsonBoolean -> "boolean"
        R2JsonNull -> "null"
    }
}

class R2JsonObject(
    members: Map<String, R2JsonValue>
) : R2JsonValue, Map<String, R2JsonValue> by Collections.unmodifiableMap(LinkedHashMap(members)) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is R2JsonObject && entries == other.entries)

    override fun hashCode(): Int = entries.hashCode()

    override fun toString(): String = entries.joinToString(separator = ",", prefix = "{", postfix = "}") { (k, v) ->
        "${quoteJsonString(k)}:$v"
    }
}

class R2JsonArray(
    items: List<R2JsonValue>
) : R2JsonValue, List<R2JsonValue> by Collections.unmodifiableList(ArrayList(items)) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is R2JsonArray && size == other.size && indices.all { this[it] == other[it] })

    override fun hashCode(): Int = fold(1) { acc, element -> 31 * acc + element.hashCode() }

    override fun toString(): String = joinToString(separator = ",", prefix = "[", postfix = "]") { it.toString() }
}

data class R2JsonString(val value: String) : R2JsonValue {
    override fun toString(): String = quoteJsonString(value)
}

data class R2JsonNumber(val raw: String) : R2JsonValue {
    fun intOrNull(): Int? = raw.toIntOrNull()
    fun intValue(): Int = intOrNull()
        ?: throw R2PipeJsonException("JSON number '$raw' cannot be represented as Int")

    fun longOrNull(): Long? = raw.toLongOrNull()
    fun longValue(): Long = longOrNull()
        ?: throw R2PipeJsonException("JSON number '$raw' cannot be represented as Long")

    fun uLongOrNull(): ULong? = raw.toULongOrNull()
    fun uLongValue(): ULong = uLongOrNull()
        ?: throw R2PipeJsonException("JSON number '$raw' cannot be represented as ULong")

    fun doubleOrNull(): Double? = raw.toDoubleOrNull()?.takeIf { it.isFinite() }
    fun doubleValue(): Double = doubleOrNull()
        ?: throw R2PipeJsonException("JSON number '$raw' cannot be represented as finite Double")

    fun bigDecimal(): BigDecimal = try {
        BigDecimal(raw)
    } catch (e: NumberFormatException) {
        throw R2PipeJsonException("Invalid JSON number '$raw'", e)
    }

    override fun toString(): String = raw
}

data class R2JsonBoolean(val value: Boolean) : R2JsonValue {
    override fun toString(): String = value.toString()
}

data object R2JsonNull : R2JsonValue {
    override fun toString(): String = "null"
}

/** RFC 8259 JSON parser for radare2 command output. */
object R2Json {
    private const val MAX_DEPTH = 512

    @JvmStatic
    fun parse(text: String): R2JsonValue {
        val parser = Parser(text)
        val value = parser.parseRoot()
        return value
    }

    private class Parser(private val source: String) {
        private var pos = 0
        private var depth = 0

        fun parseRoot(): R2JsonValue {
            skipWhitespace()
            if (pos >= source.length) {
                throw R2PipeJsonException("Expected JSON value, but input was empty")
            }
            val value = parseValue()
            skipWhitespace()
            if (pos < source.length) {
                fail("Unexpected trailing character '${source[pos]}'")
            }
            return value
        }

        private fun parseValue(): R2JsonValue {
            skipWhitespace()
            if (pos >= source.length) fail("Unexpected end of JSON input")
            return when (val ch = source[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> R2JsonString(parseString())
                't' -> parseLiteral("true", R2JsonBoolean(true))
                'f' -> parseLiteral("false", R2JsonBoolean(false))
                'n' -> parseLiteral("null", R2JsonNull)
                '-', in '0'..'9' -> parseNumber()
                else -> fail("Unexpected character '$ch'")
            }
        }

        private fun parseObject(): R2JsonObject {
            enterContainer()
            pos++ // '{'
            skipWhitespace()
            val members = LinkedHashMap<String, R2JsonValue>()
            if (pos < source.length && source[pos] == '}') {
                pos++
                leaveContainer()
                return R2JsonObject(members)
            }
            while (true) {
                skipWhitespace()
                if (pos >= source.length || source[pos] != '"') {
                    fail("Expected string key in JSON object")
                }
                val key = parseString()
                skipWhitespace()
                if (pos >= source.length || source[pos] != ':') {
                    fail("Expected ':' after object key")
                }
                pos++ // ':'
                members[key] = parseValue()
                skipWhitespace()
                if (pos >= source.length) fail("Unterminated JSON object")
                when (source[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        leaveContainer()
                        return R2JsonObject(members)
                    }
                    else -> fail("Expected ',' or '}' in JSON object, got '${source[pos]}'")
                }
            }
        }

        private fun parseArray(): R2JsonArray {
            enterContainer()
            pos++ // '['
            skipWhitespace()
            val elements = ArrayList<R2JsonValue>()
            if (pos < source.length && source[pos] == ']') {
                pos++
                leaveContainer()
                return R2JsonArray(elements)
            }
            while (true) {
                elements.add(parseValue())
                skipWhitespace()
                if (pos >= source.length) fail("Unterminated JSON array")
                when (source[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        leaveContainer()
                        return R2JsonArray(elements)
                    }
                    else -> fail("Expected ',' or ']' in JSON array, got '${source[pos]}'")
                }
            }
        }

        private fun parseString(): String {
            pos++ // opening '"'
            val sb = StringBuilder()
            var chunkStart = pos
            while (pos < source.length) {
                val ch = source[pos]
                when {
                    ch == '"' -> {
                        if (pos > chunkStart) sb.append(source, chunkStart, pos)
                        pos++
                        return sb.toString()
                    }
                    ch == '\\' -> {
                        if (pos > chunkStart) sb.append(source, chunkStart, pos)
                        pos++
                        if (pos >= source.length) fail("Unterminated escape sequence in JSON string")
                        val escaped = when (val esc = source[pos++]) {
                            '"' -> '"'
                            '\\' -> '\\'
                            '/' -> '/'
                            'b' -> '\b'
                            'f' -> '\u000C'
                            'n' -> '\n'
                            'r' -> '\r'
                            't' -> '\t'
                            'u' -> parseUnicodeEscape()
                            else -> fail("Invalid escape sequence '\\$esc'")
                        }
                        sb.append(escaped)
                        chunkStart = pos
                    }
                    ch.code < 0x20 -> fail("Unescaped control character U+${ch.code.toString(16).padStart(4, '0')} in JSON string")
                    else -> pos++
                }
            }
            fail("Unterminated JSON string")
        }

        private fun parseUnicodeEscape(): Char {
            if (pos + 4 > source.length) fail("Incomplete unicode escape sequence")
            var codeUnit = 0
            for (i in 0 until 4) {
                val c = source[pos++]
                val digit = when (c) {
                    in '0'..'9' -> c - '0'
                    in 'a'..'f' -> c - 'a' + 10
                    in 'A'..'F' -> c - 'A' + 10
                    else -> fail("Invalid hex digit '$c' in unicode escape")
                }
                codeUnit = (codeUnit shl 4) or digit
            }
            return codeUnit.toChar()
        }

        private fun parseNumber(): R2JsonNumber {
            val start = pos
            if (source[pos] == '-') {
                pos++
                if (pos >= source.length) fail("Expected digit after '-'")
            }
            when (val first = source[pos]) {
                '0' -> pos++
                in '1'..'9' -> {
                    pos++
                    while (pos < source.length && source[pos] in '0'..'9') pos++
                }
                else -> fail("Invalid number starting with '$first'")
            }
            if (pos < source.length && source[pos] == '.') {
                pos++
                if (pos >= source.length || source[pos] !in '0'..'9') {
                    fail("Expected digit after decimal point")
                }
                while (pos < source.length && source[pos] in '0'..'9') pos++
            }
            if (pos < source.length && (source[pos] == 'e' || source[pos] == 'E')) {
                pos++
                if (pos < source.length && (source[pos] == '+' || source[pos] == '-')) pos++
                if (pos >= source.length || source[pos] !in '0'..'9') {
                    fail("Expected digit in exponent")
                }
                while (pos < source.length && source[pos] in '0'..'9') pos++
            }
            return R2JsonNumber(source.substring(start, pos))
        }

        private fun parseLiteral(expected: String, result: R2JsonValue): R2JsonValue {
            if (!source.regionMatches(pos, expected, 0, expected.length)) {
                fail("Expected '$expected'")
            }
            pos += expected.length
            return result
        }

        private fun skipWhitespace() {
            while (pos < source.length) {
                when (source[pos]) {
                    ' ', '\t', '\r', '\n' -> pos++
                    else -> return
                }
            }
        }

        private fun enterContainer() {
            if (++depth > MAX_DEPTH) fail("JSON nesting exceeds maximum depth of $MAX_DEPTH")
        }

        private fun leaveContainer() {
            depth--
        }

        private fun fail(message: String): Nothing {
            throw R2PipeJsonException("$message at index $pos")
        }
    }
}

private fun quoteJsonString(value: String): String = buildString(value.length + 2) {
    append('"')
    for (ch in value) {
        when (ch) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\b' -> append("\\b")
            '\u000C' -> append("\\f")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (ch.code < 0x20) {
                append("\\u")
                append(ch.code.toString(16).padStart(4, '0'))
            } else {
                append(ch)
            }
        }
    }
    append('"')
}

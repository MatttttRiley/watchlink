package com.philbert.watchlink.protocol

sealed class JsonValue {
    data class Obj(val fields: Map<String, JsonValue>) : JsonValue()
    data class Arr(val items: List<JsonValue>) : JsonValue()
    data class Str(val value: String) : JsonValue()
    data class Num(val raw: String) : JsonValue()
    data class Bool(val value: Boolean) : JsonValue()
    data object Null : JsonValue()
}

class ProtocolException(message: String) : Exception(message)

object MiniJson {
    fun parse(text: String): JsonValue = Parser(text).parse()

    fun parseObject(text: String): Map<String, JsonValue> {
        val value = parse(text)
        return (value as? JsonValue.Obj)?.fields
            ?: throw ProtocolException("Expected a JSON object")
    }

    fun obj(vararg pairs: Pair<String, Any?>): String {
        val body = pairs.joinToString(",") { (key, value) ->
            string(key) + ":" + encode(value)
        }
        return "{$body}"
    }

    fun encode(value: Any?): String = when (value) {
        null -> "null"
        is String -> string(value)
        is Boolean -> if (value) "true" else "false"
        is Int, is Long -> value.toString()
        is JsonValue -> encodeValue(value)
        is Map<*, *> -> {
            val parts = value.entries.joinToString(",") { (k, v) ->
                string(k.toString()) + ":" + encode(v)
            }
            "{$parts}"
        }
        is List<*> -> value.joinToString(prefix = "[", postfix = "]") { encode(it) }
        else -> throw ProtocolException("Cannot encode ${value.javaClass.simpleName}")
    }

    private fun encodeValue(value: JsonValue): String = when (value) {
        is JsonValue.Obj -> encode(value.fields)
        is JsonValue.Arr -> encode(value.items)
        is JsonValue.Str -> string(value.value)
        is JsonValue.Num -> value.raw
        is JsonValue.Bool -> if (value.value) "true" else "false"
        JsonValue.Null -> "null"
    }

    fun string(value: String): String = buildString {
        append('"')
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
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
}

fun Map<String, JsonValue>.str(key: String): String? = (this[key] as? JsonValue.Str)?.value

fun Map<String, JsonValue>.int(key: String): Int? = long(key)?.toInt()

fun Map<String, JsonValue>.long(key: String): Long? {
    val raw = (this[key] as? JsonValue.Num)?.raw ?: return null
    return raw.toLongOrNull()
}

private class Parser(private val text: String) {
    private var i = 0

    fun parse(): JsonValue {
        val value = readValue()
        skip()
        if (i != text.length) fail("Trailing data")
        return value
    }

    private fun readValue(): JsonValue {
        skip()
        if (i >= text.length) fail("Unexpected end")
        return when (val ch = text[i]) {
            '{' -> readObject()
            '[' -> readArray()
            '"' -> JsonValue.Str(readString())
            't' -> {
                literal("true")
                JsonValue.Bool(true)
            }
            'f' -> {
                literal("false")
                JsonValue.Bool(false)
            }
            'n' -> {
                literal("null")
                JsonValue.Null
            }
            '-', in '0'..'9' -> JsonValue.Num(readNumber())
            else -> fail("Unexpected '$ch'")
        }
    }

    private fun readObject(): JsonValue.Obj {
        expect('{')
        val fields = linkedMapOf<String, JsonValue>()
        skip()
        if (peek('}')) {
            i++
            return JsonValue.Obj(fields)
        }
        while (true) {
            skip()
            if (i >= text.length || text[i] != '"') fail("Expected a key")
            val key = readString()
            skip()
            expect(':')
            fields[key] = readValue()
            skip()
            when {
                peek(',') -> i++
                peek('}') -> {
                    i++
                    return JsonValue.Obj(fields)
                }
                else -> fail("Expected ',' or '}'")
            }
        }
    }

    private fun readArray(): JsonValue.Arr {
        expect('[')
        val items = mutableListOf<JsonValue>()
        skip()
        if (peek(']')) {
            i++
            return JsonValue.Arr(items)
        }
        while (true) {
            items += readValue()
            skip()
            when {
                peek(',') -> i++
                peek(']') -> {
                    i++
                    return JsonValue.Arr(items)
                }
                else -> fail("Expected ',' or ']'")
            }
        }
    }

    private fun readString(): String {
        expect('"')
        val out = StringBuilder()
        while (i < text.length) {
            val ch = text[i++]
            when (ch) {
                '"' -> return out.toString()
                '\\' -> {
                    if (i >= text.length) fail("Bad escape")
                    when (val esc = text[i++]) {
                        '"', '\\', '/' -> out.append(esc)
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000C')
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        'u' -> {
                            if (i + 4 > text.length) fail("Bad unicode escape")
                            val hex = text.substring(i, i + 4)
                            i += 4
                            val code = hex.toIntOrNull(16) ?: fail("Bad unicode escape")
                            out.append(code.toChar())
                        }
                        else -> fail("Bad escape")
                    }
                }
                else -> {
                    if (ch.code < 0x20) fail("Raw control character")
                    out.append(ch)
                }
            }
        }
        fail("Unterminated string")
    }

    private fun readNumber(): String {
        val start = i
        if (peek('-')) i++
        if (i >= text.length || !text[i].isDigit()) fail("Bad number")
        if (text[i] == '0') {
            i++
        } else {
            while (i < text.length && text[i].isDigit()) i++
        }
        if (i < text.length && text[i] == '.') {
            i++
            if (i >= text.length || !text[i].isDigit()) fail("Bad number")
            while (i < text.length && text[i].isDigit()) i++
        }
        if (i < text.length && (text[i] == 'e' || text[i] == 'E')) {
            i++
            if (i < text.length && (text[i] == '+' || text[i] == '-')) i++
            if (i >= text.length || !text[i].isDigit()) fail("Bad number")
            while (i < text.length && text[i].isDigit()) i++
        }
        return text.substring(start, i)
    }

    private fun literal(word: String) {
        if (!text.startsWith(word, i)) fail("Expected $word")
        i += word.length
    }

    private fun expect(ch: Char) {
        if (i >= text.length || text[i] != ch) fail("Expected '$ch'")
        i++
    }

    private fun peek(ch: Char): Boolean = i < text.length && text[i] == ch

    private fun skip() {
        while (i < text.length && text[i].isWhitespace()) i++
    }

    private fun fail(message: String): Nothing {
        throw ProtocolException("$message at $i")
    }
}

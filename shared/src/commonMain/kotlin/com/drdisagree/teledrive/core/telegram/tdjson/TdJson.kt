package com.drdisagree.teledrive.core.telegram.tdjson

/**
 * Minimal JSON tree used by the TDLib JSON (tdjson) transport.
 *
 * Numbers keep their original textual form in [Num.raw]. Parsing a chat id, a file id or a
 * file size through [Double] would silently corrupt every value above 2^53, and TDLib
 * routinely reports ids well beyond that range.
 */
sealed interface TdJson {

    data class Obj(val fields: Map<String, TdJson>) : TdJson

    data class Arr(val items: List<TdJson>) : TdJson

    data class Str(val value: String) : TdJson

    data class Num(val raw: String) : TdJson

    data class Bool(val value: Boolean) : TdJson

    data object Null : TdJson
}

class TdJsonException(message: String) : Exception(message)

// ---------------------------------------------------------------------------------------------
// Readers
// ---------------------------------------------------------------------------------------------

fun TdJson.field(name: String): TdJson? = (this as? TdJson.Obj)?.fields?.get(name)

fun TdJson.objOrNull(name: String): TdJson.Obj? = field(name) as? TdJson.Obj

fun TdJson.arrayOrNull(name: String): TdJson.Arr? = field(name) as? TdJson.Arr

fun TdJson.stringOrNull(name: String): String? = (field(name) as? TdJson.Str)?.value

fun TdJson.longOrNull(name: String): Long? = field(name)?.asLong()

fun TdJson.intOrNull(name: String): Int? = field(name)?.asLong()?.toInt()

fun TdJson.boolOrNull(name: String): Boolean? = when (val v = field(name)) {
    is TdJson.Bool -> v.value
    is TdJson.Num -> v.raw == "1" || v.raw.equals("true", ignoreCase = true)
    else -> null
}

fun TdJson.asString(): String? = (this as? TdJson.Str)?.value

fun TdJson.asLong(): Long? = when (this) {
    is TdJson.Num -> raw.toLongOrNull() ?: raw.toDoubleOrNull()?.toLong()
    is TdJson.Str -> value.toLongOrNull()
    else -> null
}

fun TdJson.asInt(): Int? = asLong()?.toInt()

fun TdJson.asObjects(): List<TdJson.Obj> =
    (this as? TdJson.Arr)?.items?.filterIsInstance<TdJson.Obj>() ?: emptyList()

/** `@type` discriminator of a TDLib object. */
fun TdJson.typeName(): String? = stringOrNull("@type")

// ---------------------------------------------------------------------------------------------
// Builder
// ---------------------------------------------------------------------------------------------

/**
 * Builds a TDLib request object. Fields keep insertion order, which makes emitted requests
 * stable and easy to compare in logs.
 */
class TdRequestBuilder(val type: String) {

    private val fields = LinkedHashMap<String, TdJson>()

    fun str(key: String, value: String): TdRequestBuilder = apply { fields[key] = TdJson.Str(value) }

    fun strOrNull(key: String, value: String?): TdRequestBuilder = apply {
        if (value != null) fields[key] = TdJson.Str(value)
    }

    fun num(key: String, value: Long): TdRequestBuilder = apply { fields[key] = TdJson.Num(value.toString()) }

    fun int(key: String, value: Int): TdRequestBuilder = apply { fields[key] = TdJson.Num(value.toString()) }

    fun bool(key: String, value: Boolean): TdRequestBuilder = apply { fields[key] = TdJson.Bool(value) }

    fun obj(key: String, value: TdJson.Obj): TdRequestBuilder = apply { fields[key] = value }

    fun arr(key: String, value: TdJson.Arr): TdRequestBuilder = apply { fields[key] = value }

    fun nums(key: String, values: List<Long>): TdRequestBuilder = apply {
        fields[key] = TdJson.Arr(values.map { TdJson.Num(it.toString()) })
    }

    fun raw(key: String, value: TdJson): TdRequestBuilder = apply { fields[key] = value }

    fun build(): String = TdJsonWriter.write(Obj(type, fields))

    private fun Obj(type: String, fields: Map<String, TdJson>): TdJson.Obj {
        val merged = LinkedHashMap<String, TdJson>(fields.size + 1)
        merged["@type"] = TdJson.Str(type)
        merged.putAll(fields)
        return TdJson.Obj(merged)
    }
}

/** Convenience factory for building a nested TDLib object such as `fileTypeDocument`. */
fun tdObject(type: String, build: (TdRequestBuilder) -> Unit = {}): TdJson.Obj =
    TdJsonParser.parse(TdRequestBuilder(type).also(build).build()) as TdJson.Obj

// ---------------------------------------------------------------------------------------------
// Writer
// ---------------------------------------------------------------------------------------------

object TdJsonWriter {

    fun write(value: TdJson): String {
        val sb = StringBuilder(256)
        writeValue(value, sb)
        return sb.toString()
    }

    private fun writeValue(value: TdJson, sb: StringBuilder) {
        when (value) {
            is TdJson.Obj -> {
                sb.append('{')
                var first = true
                for ((key, child) in value.fields) {
                    if (!first) sb.append(',')
                    first = false
                    writeString(key, sb)
                    sb.append(':')
                    writeValue(child, sb)
                }
                sb.append('}')
            }

            is TdJson.Arr -> {
                sb.append('[')
                value.items.forEachIndexed { index, child ->
                    if (index > 0) sb.append(',')
                    writeValue(child, sb)
                }
                sb.append(']')
            }

            is TdJson.Str -> writeString(value.value, sb)

            is TdJson.Num -> {
                val parsed = value.raw.toLongOrNull() ?: value.raw.toDoubleOrNull()
                if (parsed == null) {
                    // Never emit an invalid token; fall back to the quoted original.
                    writeString(value.raw, sb)
                } else {
                    sb.append(value.raw)
                }
            }

            is TdJson.Bool -> sb.append(if (value.value) "true" else "false")

            TdJson.Null -> sb.append("null")
        }
    }

    fun writeString(value: String, sb: StringBuilder) {
        sb.append('"')
        var i = 0
        while (i < value.length) {
            val c = value[i]
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> {
                    if (c < ' ' || c == '\u007F') {
                        appendUnicodeEscape(c, sb)
                    } else {
                        sb.append(c)
                    }
                }
            }
            i++
        }
        sb.append('"')
    }

    private fun appendUnicodeEscape(c: Char, sb: StringBuilder) {
        val hex = "0123456789abcdef"
        val code = c.code
        sb.append("\\u")
        sb.append(hex[(code shr 12) and 0xF])
        sb.append(hex[(code shr 8) and 0xF])
        sb.append(hex[(code shr 4) and 0xF])
        sb.append(hex[code and 0xF])
    }
}

// ---------------------------------------------------------------------------------------------
// Parser
// ---------------------------------------------------------------------------------------------

object TdJsonParser {

    fun parse(text: String): TdJson {
        val cursor = Cursor(text)
        val value = cursor.readValue()
        cursor.skipWhitespace()
        if (!cursor.atEnd()) {
            throw TdJsonException("Trailing characters at offset ${cursor.index}")
        }
        return value
    }

    /** Returns null instead of throwing; used by the receive loop, which must never die. */
    fun parseOrNull(text: String): TdJson? = try {
        parse(text)
    } catch (_: TdJsonException) {
        null
    }

    private class Cursor(private val text: String) {

        var index: Int = 0
            private set

        fun atEnd(): Boolean = index >= text.length

        fun skipWhitespace() {
            while (index < text.length) {
                val c = text[index]
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') index++ else return
            }
        }

        fun readValue(): TdJson {
            skipWhitespace()
            if (atEnd()) throw TdJsonException("Unexpected end of input")
            return when (val c = text[index]) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> TdJson.Str(readString())
                't' -> {
                    expectLiteral("true")
                    TdJson.Bool(true)
                }

                'f' -> {
                    expectLiteral("false")
                    TdJson.Bool(false)
                }

                'n' -> {
                    expectLiteral("null")
                    TdJson.Null
                }

                else -> {
                    if (c == '-' || c in '0'..'9') {
                        readNumber()
                    } else {
                        throw TdJsonException("Unexpected character '$c' at offset $index")
                    }
                }
            }
        }

        private fun expectLiteral(literal: String) {
            if (index + literal.length > text.length) {
                throw TdJsonException("Truncated literal at offset $index")
            }
            val slice = text.substring(index, index + literal.length)
            if (slice != literal) {
                throw TdJsonException("Expected '$literal' at offset $index but found '$slice'")
            }
            index += literal.length
        }

        private fun readObject(): TdJson.Obj {
            index++ // consume '{'
            val fields = LinkedHashMap<String, TdJson>()
            skipWhitespace()
            if (!atEnd() && text[index] == '}') {
                index++
                return TdJson.Obj(fields)
            }
            while (true) {
                skipWhitespace()
                if (atEnd() || text[index] != '"') {
                    throw TdJsonException("Expected object key at offset $index")
                }
                val key = readString()
                skipWhitespace()
                if (atEnd() || text[index] != ':') {
                    throw TdJsonException("Expected ':' at offset $index")
                }
                index++
                fields[key] = readValue()
                skipWhitespace()
                if (atEnd()) throw TdJsonException("Unterminated object")
                when (text[index]) {
                    ',' -> index++
                    '}' -> {
                        index++
                        return TdJson.Obj(fields)
                    }

                    else -> throw TdJsonException("Expected ',' or '}' at offset $index")
                }
            }
        }

        private fun readArray(): TdJson.Arr {
            index++ // consume '['
            val items = ArrayList<TdJson>()
            skipWhitespace()
            if (!atEnd() && text[index] == ']') {
                index++
                return TdJson.Arr(items)
            }
            while (true) {
                items.add(readValue())
                skipWhitespace()
                if (atEnd()) throw TdJsonException("Unterminated array")
                when (text[index]) {
                    ',' -> index++
                    ']' -> {
                        index++
                        return TdJson.Arr(items)
                    }

                    else -> throw TdJsonException("Expected ',' or ']' at offset $index")
                }
            }
        }

        private fun readString(): String {
            index++ // consume opening quote
            val sb = StringBuilder(32)
            while (true) {
                if (atEnd()) throw TdJsonException("Unterminated string")
                val c = text[index]
                index++
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' -> {
                        if (atEnd()) throw TdJsonException("Unterminated escape")
                        val esc = text[index]
                        index++
                        when (esc) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (index + 4 > text.length) {
                                    throw TdJsonException("Truncated unicode escape at offset $index")
                                }
                                val hex = text.substring(index, index + 4)
                                val code = hex.toIntOrNull(16)
                                    ?: throw TdJsonException("Invalid unicode escape '$hex'")
                                sb.append(code.toChar())
                                index += 4
                            }

                            else -> throw TdJsonException("Invalid escape '\\$esc' at offset $index")
                        }
                    }

                    else -> sb.append(c)
                }
            }
        }

        private fun readNumber(): TdJson.Num {
            val start = index
            if (!atEnd() && text[index] == '-') index++
            while (!atEnd()) {
                val c = text[index]
                val isNumberChar = c in '0'..'9' || c == '.' || c == 'e' || c == 'E' || c == '+' || c == '-'
                if (!isNumberChar) break
                index++
            }
            if (index == start) throw TdJsonException("Malformed number at offset $start")
            return TdJson.Num(text.substring(start, index))
        }
    }
}

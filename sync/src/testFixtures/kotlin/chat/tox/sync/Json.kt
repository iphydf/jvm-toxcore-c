package chat.tox.sync

import java.math.BigDecimal
import java.math.BigInteger

/**
 * Enough JSON for the conformance cases: null, booleans, integers (as
 * [BigInteger]), other numbers (as [BigDecimal]), strings, lists and maps.
 */
object Json {
    fun parse(text: String): Any? {
        val p = Parser(text)
        val value = p.value()
        p.space()
        require(p.at == text.length) { "Trailing text at ${p.at}" }
        return value
    }

    /**
     * Encode compactly, with object keys sorted. The conformance cases order
     * unordered lists by this encoding, and so does [sorted].
     */
    fun encode(value: Any?): String = StringBuilder().also { write(it, value) }.toString()

    private fun write(
        out: StringBuilder,
        value: Any?,
    ) {
        when (value) {
            null -> {
                out.append("null")
            }

            is Boolean -> {
                out.append(value)
            }

            is BigInteger -> {
                out.append(value)
            }

            is BigDecimal -> {
                out.append(value.toPlainString())
            }

            is String -> {
                string(out, value)
            }

            is List<*> -> {
                out.append('[')
                value.forEachIndexed { i, v ->
                    if (i > 0) out.append(',')
                    write(out, v)
                }
                out.append(']')
            }

            is Map<*, *> -> {
                out.append('{')
                value.entries.sortedBy { it.key as String }.forEachIndexed { i, (k, v) ->
                    if (i > 0) out.append(',')
                    string(out, k as String)
                    out.append(':')
                    write(out, v)
                }
                out.append('}')
            }

            else -> {
                error("Not JSON: $value")
            }
        }
    }

    private fun string(
        out: StringBuilder,
        s: String,
    ) {
        out.append('"')
        for (c in s) {
            when {
                c == '"' -> out.append("\\\"")
                c == '\\' -> out.append("\\\\")
                c == '\n' -> out.append("\\n")
                c == '\r' -> out.append("\\r")
                c == '\t' -> out.append("\\t")
                c < ' ' -> out.append("\\u%04x".format(c.code))
                else -> out.append(c)
            }
        }
        out.append('"')
    }

    /** Sort values by their encodings, compared as UTF-8 bytes. */
    fun sorted(values: List<Any?>): List<Any?> = values.sortedWith(compareBy { Bytes.ofUtf8(encode(it)) })

    private class Parser(
        val text: String,
    ) {
        var at = 0

        fun space() {
            while (at < text.length && text[at].isWhitespace()) at++
        }

        fun value(): Any? {
            space()
            require(at < text.length) { "Cut short" }
            return when (val c = text[at]) {
                '{' -> obj()
                '[' -> list()
                '"' -> string()
                't' -> word("true", true)
                'f' -> word("false", false)
                'n' -> word("null", null)
                else -> if (c == '-' || c.isDigit()) number() else error("Not JSON at $at")
            }
        }

        private fun word(
            w: String,
            value: Any?,
        ): Any? {
            require(text.startsWith(w, at)) { "Not JSON at $at" }
            at += w.length
            return value
        }

        private fun number(): Number {
            val start = at
            if (text[at] == '-') at++
            while (at < text.length && (text[at].isDigit() || text[at] in ".eE+-")) at++
            val number = text.substring(start, at)
            return if (number.any { it in ".eE" }) BigDecimal(number) else BigInteger(number)
        }

        private fun string(): String {
            at++
            val out = StringBuilder()
            while (true) {
                val c = text[at++]
                when (c) {
                    '"' -> {
                        return out.toString()
                    }

                    '\\' -> {
                        when (val e = text[at++]) {
                            'n' -> {
                                out.append('\n')
                            }

                            'r' -> {
                                out.append('\r')
                            }

                            't' -> {
                                out.append('\t')
                            }

                            'b' -> {
                                out.append('\b')
                            }

                            'f' -> {
                                out.append('\u000c')
                            }

                            'u' -> {
                                out.append(text.substring(at, at + 4).toInt(16).toChar())
                                at += 4
                            }

                            else -> {
                                out.append(e)
                            }
                        }
                    }

                    else -> {
                        out.append(c)
                    }
                }
            }
        }

        private fun list(): List<Any?> {
            at++
            val out = mutableListOf<Any?>()
            space()
            if (text[at] == ']') {
                at++
                return out
            }
            while (true) {
                out.add(value())
                space()
                when (text[at++]) {
                    ',' -> continue
                    ']' -> return out
                    else -> error("Not JSON at ${at - 1}")
                }
            }
        }

        private fun obj(): Map<String, Any?> {
            at++
            val out = LinkedHashMap<String, Any?>()
            space()
            if (text[at] == '}') {
                at++
                return out
            }
            while (true) {
                space()
                val k = string()
                space()
                require(text[at++] == ':') { "Not JSON at ${at - 1}" }
                out[k] = value()
                space()
                when (text[at++]) {
                    ',' -> continue
                    '}' -> return out
                    else -> error("Not JSON at ${at - 1}")
                }
            }
        }
    }
}

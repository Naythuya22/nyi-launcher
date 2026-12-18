package com.kohtet.nyi

/**
 * A tiny JSON parser (objects, arrays, strings, numbers, booleans, null)
 * with zero dependencies.
 *
 * Why not org.json? It is an Android stub on the JVM, so unit tests
 * cannot run against it without Robolectric. The schedule payload is
 * small and well-formed; this parser handles exactly that shape and
 * returns null on anything malformed instead of throwing.
 */
object MiniJson {

    fun parse(text: String): Any? {
        val parser = Parser(text)
        val value = parser.value()
        parser.skipWhitespace()
        return if (parser.atEnd()) value else null
    }

    private class Parser(private val text: String) {
        private var pos = 0

        fun atEnd(): Boolean = pos >= text.length

        fun skipWhitespace() {
            while (pos < text.length && text[pos].isWhitespace()) pos++
        }

        fun value(): Any? {
            skipWhitespace()
            if (atEnd()) return null
            return when (text[pos]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> string()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> number()
            }
        }

        private fun obj(): Map<String, Any?>? {
            pos++ // {
            val map = mutableMapOf<String, Any?>()
            skipWhitespace()
            if (!atEnd() && text[pos] == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                val key = string() ?: return null
                skipWhitespace()
                if (atEnd() || text[pos] != ':') return null
                pos++
                // Distinguish "value is JSON null" from "parse failed" by
                // checking the raw text before consuming.
                skipWhitespace()
                val rawStart = pos
                val v = value()
                if (v == null && !text.startsWith("null", rawStart)) return null
                map[key] = v
                skipWhitespace()
                if (atEnd()) return null
                when (text[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> return null
                }
            }
        }

        private fun arr(): List<Any?>? {
            pos++ // [
            val list = mutableListOf<Any?>()
            skipWhitespace()
            if (!atEnd() && text[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                skipWhitespace()
                val rawStart = pos
                val v = value()
                if (v == null && !text.startsWith("null", rawStart)) return null
                list.add(v)
                skipWhitespace()
                if (atEnd()) return null
                when (text[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> return null
                }
            }
        }

        private fun string(): String? {
            if (atEnd() || text[pos] != '"') return null
            pos++
            val sb = StringBuilder()
            while (pos < text.length) {
                val c = text[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= text.length) return null
                        when (val esc = text[pos++]) {
                            '"', '\\', '/' -> sb.append(esc)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > text.length) return null
                                val hex = text.substring(pos, pos + 4)
                                val code = hex.toIntOrNull(16) ?: return null
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> return null
                        }
                    }
                    else -> sb.append(c)
                }
            }
            return null // unterminated
        }

        private fun literal(word: String, value: Any?): Any? =
            if (text.startsWith(word, pos)) {
                pos += word.length
                value
            } else {
                null
            }

        private fun number(): Double? {
            val start = pos
            if (!atEnd() && text[pos] == '-') pos++
            while (!atEnd() && (text[pos].isDigit() || text[pos] in ".eE+-")) pos++
            if (pos == start) return null
            return text.substring(start, pos).toDoubleOrNull()
        }
    }
}

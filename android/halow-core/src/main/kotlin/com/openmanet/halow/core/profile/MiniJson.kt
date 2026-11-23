// SPDX-License-Identifier: GPL-2.0-or-later
package com.openmanet.halow.core.profile

/**
 * A small strict JSON reader/writer (objects, arrays, strings, numbers, booleans, null). halow-core is a plain JVM
 * module with no JSON dependency, and the profile files are tiny.
 */
internal object MiniJson {
    class ParseException(message: String) : Exception(message)

    fun parse(text: String): Any? {
        val p = Parser(text)
        p.skipWs()
        val v = p.value()
        p.skipWs()
        if (p.pos != text.length) throw ParseException("trailing data at offset ${p.pos}")
        return v
    }

    private class Parser(val s: String) {
        var pos = 0
        fun skipWs() { while (pos < s.length && s[pos].isWhitespace()) pos++ }
        fun fail(msg: String): Nothing = throw ParseException("$msg at offset $pos")

        fun value(): Any? {
            if (pos >= s.length) fail("unexpected end")
            return when (val c = s[pos]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> str()
                't' -> lit("true", true)
                'f' -> lit("false", false)
                'n' -> lit("null", null)
                else -> if (c == '-' || c.isDigit()) num() else fail("unexpected '$c'")
            }
        }

        private fun lit(word: String, v: Any?): Any? {
            if (!s.startsWith(word, pos)) fail("bad literal")
            pos += word.length
            return v
        }

        private fun num(): Any {
            val start = pos
            if (s[pos] == '-') pos++
            while (pos < s.length && (s[pos].isDigit() || s[pos] in ".eE+-")) pos++
            val t = s.substring(start, pos)
            return t.toLongOrNull() ?: t.toDoubleOrNull() ?: fail("bad number '$t'")
        }

        private fun str(): String {
            pos++ // opening quote
            val sb = StringBuilder()
            while (true) {
                if (pos >= s.length) fail("unterminated string")
                val c = s[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= s.length) fail("bad escape")
                        when (val e = s[pos++]) {
                            '"', '\\', '/' -> sb.append(e)
                            'b' -> sb.append('\b'); 'f' -> sb.append('\u000C'); 'n' -> sb.append('\n')
                            'r' -> sb.append('\r'); 't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > s.length) fail("bad unicode escape")
                                sb.append(s.substring(pos, pos + 4).toIntOrNull(16)?.toChar() ?: fail("bad unicode escape"))
                                pos += 4
                            }
                            else -> fail("bad escape '\\$e'")
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }

        private fun arr(): List<Any?> {
            pos++
            val out = ArrayList<Any?>()
            skipWs()
            if (s.getOrNull(pos) == ']') { pos++; return out }
            while (true) {
                skipWs(); out += value(); skipWs()
                when (s.getOrNull(pos++)) { ',' -> continue; ']' -> return out; else -> fail("expected ',' or ']'") }
            }
        }

        private fun obj(): Map<String, Any?> {
            pos++
            val out = LinkedHashMap<String, Any?>()
            skipWs()
            if (s.getOrNull(pos) == '}') { pos++; return out }
            while (true) {
                skipWs()
                if (s.getOrNull(pos) != '"') fail("expected a key")
                val k = str(); skipWs()
                if (s.getOrNull(pos++) != ':') fail("expected ':'")
                skipWs(); out[k] = value(); skipWs()
                when (s.getOrNull(pos++)) { ',' -> continue; '}' -> return out; else -> fail("expected ',' or '}'") }
            }
        }
    }

    fun write(v: Any?, indent: Int = 0): String {
        val sb = StringBuilder()
        w(sb, v, indent, 0)
        return sb.toString()
    }

    private fun w(sb: StringBuilder, v: Any?, indent: Int, depth: Int) {
        val nl = if (indent > 0) "\n" + " ".repeat(indent * (depth + 1)) else ""
        val nlEnd = if (indent > 0) "\n" + " ".repeat(indent * depth) else ""
        when (v) {
            null -> sb.append("null")
            is Boolean, is Int, is Long -> sb.append(v)
            is Double -> sb.append(if (v % 1.0 == 0.0) v.toLong().toString() else v.toString())
            is String -> quote(sb, v)
            is Map<*, *> -> {
                if (v.isEmpty()) { sb.append("{}"); return }
                sb.append('{')
                var first = true
                for ((k, x) in v) {
                    if (!first) sb.append(',')
                    first = false
                    sb.append(nl); quote(sb, k.toString()); sb.append(if (indent > 0) ": " else ":"); w(sb, x, indent, depth + 1)
                }
                sb.append(nlEnd).append('}')
            }
            is List<*> -> {
                if (v.isEmpty()) { sb.append("[]"); return }
                sb.append('[')
                var first = true
                for (x in v) { if (!first) sb.append(','); first = false; sb.append(nl); w(sb, x, indent, depth + 1) }
                sb.append(nlEnd).append(']')
            }
            else -> throw IllegalArgumentException("cannot write ${v::class}")
        }
    }

    private fun quote(sb: StringBuilder, s: String) {
        sb.append('"')
        for (c in s) when {
            c == '"' -> sb.append("\\\""); c == '\\' -> sb.append("\\\\"); c == '\n' -> sb.append("\\n")
            c == '\r' -> sb.append("\\r"); c == '\t' -> sb.append("\\t")
            c.code < 0x20 -> sb.append("\\u%04x".format(c.code))
            else -> sb.append(c)
        }
        sb.append('"')
    }
}

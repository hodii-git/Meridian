package com.meridian.core

/** Minimal JSON reader: Map, List, String, Double, Boolean, null. Numbers are kept as Double. */
object Json {
    fun parse(s: String): Any? = P(s).run { val v = value(); ws(); require(i == s.length) { "trailing JSON" }; v }

    private class P(val s: String) {
        var i = 0
        fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
        fun eat(c: Char): Boolean { ws(); return if (i < s.length && s[i] == c) { i++; true } else false }
        fun need(c: Char) = require(eat(c)) { "expected $c at $i" }
        fun value(): Any? {
            ws()
            return when (s[i]) {
                '{' -> { i++; val m = LinkedHashMap<String, Any?>()
                    if (!eat('}')) { do { ws(); val k = str(); need(':'); m[k] = value() } while (eat(',')); need('}') }; m }
                '[' -> { i++; val l = ArrayList<Any?>()
                    if (!eat(']')) { do l.add(value()) while (eat(',')); need(']') }; l }
                '"' -> str()
                't' -> { i += 4; true }
                'f' -> { i += 5; false }
                'n' -> { i += 4; null }
                else -> { val a = i; while (i < s.length && s[i] in "+-.eE0123456789") i++; s.substring(a, i).toDouble() }
            }
        }
        fun str(): String {
            need('"'); val b = StringBuilder()
            while (s[i] != '"') {
                if (s[i] == '\\') {
                    i++
                    when (s[i]) {
                        'n' -> b.append('\n'); 't' -> b.append('\t'); 'r' -> b.append('\r'); 'b' -> b.append('\b'); 'f' -> b.append('\u000c')
                        'u' -> { b.append(s.substring(i + 1, i + 5).toInt(16).toChar()); i += 4 }
                        else -> b.append(s[i])
                    }
                } else b.append(s[i])
                i++
            }
            i++; return b.toString()
        }
    }
}

@Suppress("UNCHECKED_CAST") fun Any?.obj() = this as Map<String, Any?>
@Suppress("UNCHECKED_CAST") fun Any?.arr() = this as List<Any?>
fun Any?.num(): Double = when (this) { is Double -> this; is String -> toDouble(); else -> error("not a number: $this") }

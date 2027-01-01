package com.kitechsoftware.kivo

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive

data class Span(val start: Int, val end: Int)

class KivoException(
    val code: String,
    val phase: String,
    override val message: String,
    val span: Span? = null,
    val source: String? = null
) : RuntimeException(message)

data class Limits(
    val sourceBytes: Int = 1 shl 20,
    val nesting: Int = 128,
    val tokens: Int = 100_000,
    val visits: Int = 100_000,
    val expansionBytes: Int = 8 shl 20,
    val numericDigits: Int = 4096,
    val decimalExponent: Int = 10_000,
    val commentDepth: Int = 64,
    val importedDocuments: Int = 256,
    val importDepth: Int = 32,
    val aggregateBytes: Int = 8 shl 20,
    val aggregateTokens: Int = 800_000,
    val patternLength: Int = 4096,
    val patternRepetition: Int = 1000,
    val patternWork: Int = 1_000_000,
    val schemaApplications: Int = 100_000
) {
    init {
        val values = listOf(sourceBytes, nesting, tokens, visits, expansionBytes,
            numericDigits, decimalExponent, commentDepth, importedDocuments, importDepth, aggregateBytes,
            aggregateTokens, patternLength, patternRepetition, patternWork, schemaApplications)
        val maxima = listOf(16 shl 20, 128, 1_000_000, 1_000_000, 64 shl 20, 4096, 10_000, 256, 1024, 64, 128 shl 20, 8_000_000, 16384, 1000, 100_000_000, 1_000_000)
        require(values.zip(maxima).all { (n, max) -> n in 1..max }) { "Invalid resource limits" }
    }
}

internal fun fail(code: String, phase: String, message: String, token: Token? = null): Nothing =
    throw KivoException("KIVO_" + code, phase, message, token?.span, if (token == null) null else "<input>")

internal data class Token(val kind: String, val raw: String, val text: String, val span: Span)

internal object Identifiers {
    private val ranges: Map<String, List<IntRange>> by lazy {
        val text = checkNotNull(javaClass.getResourceAsStream("/xid-ranges.json")).bufferedReader().use { it.readText() }
        Json.parseToJsonElement(text).jsonObject.filterKeys { it == "XID_Start" || it == "XID_Continue" }.mapValues { (_, v) ->
            v.jsonArray.map { it.jsonArray[0].jsonPrimitive.int..it.jsonArray[1].jsonPrimitive.int }
        }
    }
    private fun contains(key: String, cp: Int): Boolean {
        val list = ranges.getValue(key)
        var low = 0
        var high = list.size
        while (low < high) {
            val mid = (low + high) ushr 1
            if (list[mid].last < cp) low = mid + 1 else high = mid
        }
        return low < list.size && cp >= list[low].first
    }
    fun start(cp: Int) = cp == '_'.code || contains("XID_Start", cp)
    fun continuation(cp: Int) = cp == '_'.code || cp == '-'.code || contains("XID_Continue", cp)
    fun name(s: String): Boolean {
        if (s.isEmpty()) return false
        val cps = s.codePoints().toArray()
        return start(cps[0]) && cps.drop(1).all(::continuation)
    }
}

internal val numberPattern = com.google.re2j.Pattern.compile("""[+-]?(?:0[xX][0-9a-fA-F](?:_?[0-9a-fA-F])*|0[bB][01](?:_?[01])*|0[oO][0-7](?:_?[0-7])*|(?:0|[1-9](?:_?[0-9])*)(?:\.[0-9](?:_?[0-9])*)?(?:[eE][+-]?[0-9](?:_?[0-9])*)?)""")

internal fun scan(source: String, limits: Limits): List<Token> {
    if (source.toByteArray(Charsets.UTF_8).size > limits.sourceBytes)
        fail("RESOURCE", "lex", "source limit exceeded")
    val offsets = IntArray(source.length + 1)
    var p = 0
    var bytes = 0
    while (p < source.length) {
        val cp = source.codePointAt(p)
        if (cp in 0xD800..0xDFFF) fail("SYNTAX", "lex", "invalid Unicode scalar")
        val width = Character.charCount(cp)
        offsets[p] = bytes
        if (width == 2) offsets[p + 1] = bytes
        bytes += String(Character.toChars(cp)).toByteArray(Charsets.UTF_8).size
        p += width
        offsets[p] = bytes
    }
    val out = mutableListOf<Token>()
    var i = if (source.startsWith('\uFEFF')) 1 else 0
    var count = 0
    fun token(kind: String, a: Int, b: Int, text: String = source.substring(a, b)): Token =
        Token(kind, source.substring(a, b), text, Span(offsets[a], offsets[b]))
    fun add(kind: String, a: Int, b: Int, text: String = source.substring(a, b)) {
        val t = token(kind, a, b, text)
        if (kind !in setOf("nl", "comment", "eof") && ++count > limits.tokens)
            fail("RESOURCE", "lex", "token limit exceeded", t)
        out.add(t)
    }
    fun error(a: Int, b: Int, msg: String): Nothing = fail("SYNTAX", "lex", msg, token("", a, b))
    while (i < source.length) {
        val a = i
        val c = source[i]
        when {
            c == ' ' || c == '\t' -> i++
            c == '\n' || source.startsWith("\r\n", i) -> {
                i += if (c == '\r') 2 else 1
                add("nl", a, i)
            }
            c == '#' || source.startsWith("//", i) -> {
                while (i < source.length && source[i] != '\r' && source[i] != '\n') i++
                add("comment", a, i)
            }
            source.startsWith("/*", i) -> {
                i += 2
                var depth = 1
                while (i < source.length && depth > 0) {
                    when {
                        source.startsWith("/*", i) -> {
                            i += 2
                            if (++depth > limits.commentDepth) fail("RESOURCE", "lex", "comment depth exceeded")
                        }
                        source.startsWith("*/", i) -> { depth--; i += 2 }
                        else -> i++
                    }
                }
                if (depth != 0) error(a, i, "unclosed comment")
                add("comment", a, i)
            }
            c == '"' || c == '\'' -> {
                val delimiter = if (source.startsWith(c.toString().repeat(3), i)) c.toString().repeat(3) else c.toString()
                i += delimiter.length
                val value = StringBuilder()
                while (i < source.length && !source.startsWith(delimiter, i)) {
                    val x = source[i++]
                    if (delimiter.length == 1 && x.code < 32) error(i - 1, i, "control in string")
                    if (c == '"' && x == '\\') {
                        if (i == source.length) error(a, i, "unclosed string")
                        val e = source[i++]
                        when (e) {
                            '"', '\\', '/' -> value.append(e)
                            'b' -> value.append('\b')
                            'f' -> value.append('\u000c')
                            'n' -> value.append('\n')
                            'r' -> value.append('\r')
                            't' -> value.append('\t')
                            'u' -> {
                                fun hex(): Int {
                                    if (i + 4 > source.length) error(a, i, "invalid Unicode escape")
                                    val n = source.substring(i, i + 4).toIntOrNull(16) ?: error(a, i, "invalid Unicode escape")
                                    i += 4
                                    return n
                                }
                                val n = hex()
                                if (n in 0xD800..0xDBFF) {
                                    if (!source.startsWith("\\u", i)) error(a, i, "unpaired surrogate")
                                    i += 2
                                    val m = hex()
                                    if (m !in 0xDC00..0xDFFF) error(a, i, "unpaired surrogate")
                                    value.append(n.toChar()).append(m.toChar())
                                } else {
                                    if (n in 0xDC00..0xDFFF) error(a, i, "unpaired surrogate")
                                    value.append(n.toChar())
                                }
                            }
                            else -> error(i - 2, i, "invalid escape")
                        }
                    } else value.append(x)
                }
                if (i == source.length) error(a, i, "unclosed string")
                i += delimiter.length
                add(if (delimiter.length == 3) "multi" else "str", a, i, value.toString())
            }
            source.startsWith(":=", i) -> { i += 2; add(":=", a, i) }
            source.startsWith("...", i) -> { i += 3; add("...", a, i) }
            c in "{}[]()=,;@$:\u002e" -> { i++; add(c.toString(), a, i) }
            Identifiers.start(source.codePointAt(i)) -> {
                i += Character.charCount(source.codePointAt(i))
                while (i < source.length && Identifiers.continuation(source.codePointAt(i)))
                    i += Character.charCount(source.codePointAt(i))
                add("id", a, i)
            }
            c in '0'..'9' || c == '+' || c == '-' -> {
                i++
                while (i < source.length && source[i] in "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_.+-") i++
                val raw = source.substring(a, i)
                if (!numberPattern.matcher(raw).matches()) error(a, i, "invalid number")
                val clean = raw.replace("_", "").removePrefix("+").removePrefix("-").lowercase()
                val radix = clean.startsWith("0x") || clean.startsWith("0o") || clean.startsWith("0b")
                val digits = if (radix) clean.length - 2 else clean.count { it in '0'..'9' }
                val exponent = if (!radix && 'e' in clean) clean.substringAfter('e').trimStart('+','-','0') else ""
                if (exponent.length > 5 || (exponent.toIntOrNull() ?: 0) > limits.decimalExponent)
                    fail("RESOURCE", "lex", "decimal exponent limit exceeded", token("num", a, i))
                if (digits > limits.numericDigits) fail("RESOURCE", "lex", "numeric digit limit exceeded", token("num", a, i))
                add("num", a, i, raw)
            }
            else -> error(i, i + Character.charCount(source.codePointAt(i)), "unexpected character")
        }
    }
    add("eof", i, i, "")
    return out
}

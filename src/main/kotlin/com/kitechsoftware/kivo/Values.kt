package com.kitechsoftware.kivo

import java.math.BigDecimal
import java.math.BigInteger
import kotlinx.serialization.json.*

sealed interface KivoValue {
    val attributes: Map<Name, KivoValue>
}
data class ObjectValue(val properties: Map<Name, KivoValue>, override val attributes: Map<Name, KivoValue> = emptyMap(), val namespaceBindings: Map<String, String> = emptyMap()) : KivoValue {
    operator fun get(name: String): KivoValue? = properties[Name(local = name)]
}
data class ArrayValue(val items: List<Pair<Name?, KivoValue>>, override val attributes: Map<Name, KivoValue> = emptyMap()) : KivoValue
data class StringValue(val value: String, override val attributes: Map<Name, KivoValue> = emptyMap()) : KivoValue
data class NumberValue(val value: String, override val attributes: Map<Name, KivoValue> = emptyMap()) : KivoValue
data class BooleanValue(val value: Boolean, override val attributes: Map<Name, KivoValue> = emptyMap()) : KivoValue
data class NullValue(override val attributes: Map<Name, KivoValue> = emptyMap()) : KivoValue

internal fun KivoValue.withAttrs(attrs: Map<Name, KivoValue>): KivoValue = when (this) {
    is ObjectValue -> copy(attributes = attrs)
    is ArrayValue -> copy(attributes = attrs)
    is StringValue -> copy(attributes = attrs)
    is NumberValue -> copy(attributes = attrs)
    is BooleanValue -> copy(attributes = attrs)
    is NullValue -> copy(attributes = attrs)
}

internal fun number(raw: String): String {
    var s = raw.replace("_", "").lowercase().removePrefix("+")
    val negative = s.startsWith("-")
    s = s.removePrefix("-")
    var digits: String
    var power: Int
    if (s.startsWith("0x") || s.startsWith("0o") || s.startsWith("0b")) {
        val radix = when (s[1]) { 'x' -> 16; 'o' -> 8; else -> 2 }
        digits = BigInteger(s.substring(2), radix).toString()
        power = 0
    } else {
        val mantissa = s.substringBefore('e')
        val fraction = mantissa.substringAfter('.', "")
        digits = mantissa.replace(".", "")
        val exponent = s.substringAfter('e', "0").trimStart('+', '-', '0').ifEmpty { "0" }.toInt()
        power = (if (s.substringAfter('e', "").startsWith("-")) -exponent else exponent) - fraction.length
    }
    digits = digits.trimStart('0')
    if (digits.isEmpty()) return "0"
    val trimmed = digits.trimEnd('0')
    power += digits.length - trimmed.length
    digits = trimmed
    val sign = if (negative) "-" else ""
    fun count(p: Int) = if (p >= 0) digits.length + p else if (digits.length + p > 0) digits.length else 1 - p
    fun plain(p: Int): String {
        if (p >= 0) return digits + "0".repeat(p)
        val split = digits.length + p
        return if (split > 0) digits.substring(0, split) + "." + digits.substring(split)
        else "0." + "0".repeat(-split) + digits
    }
    if (count(power) <= 4096) return sign + plain(power)
    val intervals = listOf(-10000..-10000, -9999..-1000, -999..-100, -99..-10, -9..-1, 0..0,
        1..9, 10..99, 100..999, 1000..9999, 10000..10000)
    val candidates = intervals.flatMap { r -> listOf(power, power + digits.length - 1, 0).map { it.coerceIn(r) } }.distinct()
    val e = candidates.filter { count(power - it) + kotlin.math.abs(it).toString().length <= 4096 }
        .minWithOrNull(compareBy<Int> { count(power - it) + kotlin.math.abs(it).toString().length }.thenBy { kotlin.math.abs(it) }.thenBy { it })
    if (e != null) return sign + plain(power - e) + "e" + e
    if (power >= 0) {
        val hex = BigInteger(digits).multiply(BigInteger.TEN.pow(power)).toString(16)
        if (hex.length <= 4096) return sign + "0x" + hex
    }
    fail("RESOURCE", "lex", "number outside canonical profile")
}

internal fun quote(s: String): String = buildString {
    append('"')
    for (c in s) when (c) {
        '"' -> append("\\\"")
        '\\' -> append("\\\\")
        '\b' -> append("\\b")
        '\u000c' -> append("\\f")
        '\n' -> append("\\n")
        '\r' -> append("\\r")
        '\t' -> append("\\t")
        else -> if (c.code < 32) append("\\u" + c.code.toString(16).padStart(4, '0')) else append(c)
    }
    append('"')
}

private fun namespaces(root: KivoValue): Map<String, String> {
    val found = sortedSetOf<String>(::compareUnicode)
    fun walk(v: KivoValue) {
        fun entry(n: Name, x: KivoValue) { if (n.namespace.isNotEmpty()) found.add(n.namespace); walk(x) }
        v.attributes.forEach(::entry)
        when (v) {
            is ObjectValue -> v.properties.forEach(::entry)
            is ArrayValue -> v.items.forEach { (n, x) -> if (n != null) entry(n, x) else walk(x) }
            else -> Unit
        }
    }
    walk(root)
    return found.mapIndexed { i, uri -> uri to "ns" + (i + 1) }.toMap()
}

fun envelope(root: KivoValue): JsonObject {
    val ns = namespaces(root)
    fun name(n: Name) = buildJsonObject {
        put("local", n.local)
        if (n.namespace.isNotEmpty()) put("namespace", ns.getValue(n.namespace))
    }
    fun node(v: KivoValue): JsonObject = buildJsonObject {
        val kind = when (v) {
            is ObjectValue -> "object"; is ArrayValue -> "array"; is StringValue -> "string"
            is NumberValue -> "number"; is BooleanValue -> "boolean"; is NullValue -> "null"
        }
        put("@type", kind)
        when (v) {
            is ObjectValue -> put("@value", buildJsonArray {
                v.properties.toSortedMap().forEach { (n, x) ->
                    add(buildJsonObject { put("@name", name(n)); put("@value", node(x)) })
                }
            })
            is ArrayValue -> put("@value", buildJsonArray {
                v.items.forEach { (n, x) ->
                    add(if (n == null) node(x) else buildJsonObject { put("@name", name(n)); put("@value", node(x)) })
                }
            })
            is StringValue -> put("@value", v.value)
            is NumberValue -> put("@value", v.value)
            is BooleanValue -> put("@value", v.value)
            is NullValue -> Unit
        }
        if (v.attributes.isNotEmpty()) put("@attributes", buildJsonArray {
            v.attributes.toSortedMap().forEach { (n, x) ->
                add(buildJsonObject { put("@name", name(n)); put("@value", node(x)) })
            }
        })
    }
    return buildJsonObject {
        put("@namespaces", buildJsonObject { ns.forEach { (uri, prefix) -> put(prefix, uri) } })
        put("@value", node(root))
    }
}

fun canonical(root: KivoValue, limits: Limits = Limits()): String {
    val ns = namespaces(root)
    fun indent(d: Int) = "    ".repeat(d)
    fun name(n: Name): String {
        val local = if (Identifiers.name(n.local)) n.local else quote(n.local)
        return (if (n.namespace.isEmpty()) "" else ns.getValue(n.namespace) + ":") + local
    }
    lateinit var value: (KivoValue, Int, Boolean) -> String
    fun attrs(v: KivoValue, d: Int): String {
        if (v.attributes.isEmpty()) return ""
        val rows = v.attributes.toSortedMap().map { (n, x) ->
            indent(d + 1) + "@" + name(n) + (if (x.attributes.isEmpty()) "" else " " + attrs(x, d + 1)) +
                " = " + value(x, d + 1, true)
        }
        return "(\n" + rows.joinToString(",\n") + "\n" + indent(d) + ")"
    }
    fun named(n: Name, v: KivoValue, d: Int, top: Boolean = false): String {
        val prefix = name(n) + if (v.attributes.isEmpty()) "" else " " + attrs(v, d)
        return prefix + (if (v is ObjectValue && !(top && n == Name(local = "schema"))) " " else " = ") + value(v, d, true)
    }
    value = fun(v: KivoValue, d: Int, omit: Boolean): String {
        if (d > limits.nesting) fail("RESOURCE", "format", "output nesting exceeded")
        val prefix = if (!omit && v.attributes.isNotEmpty()) attrs(v, d) + " " else ""
        val body = when (v) {
            is ObjectValue -> {
                val rows = v.properties.toSortedMap().map { (n, x) -> indent(d + 1) + named(n, x, d + 1) }
                if (rows.isEmpty()) "{}" else "{\n" + rows.joinToString(",\n") + "\n" + indent(d) + "}"
            }
            is ArrayValue -> {
                val rows = v.items.map { (n, x) -> indent(d + 1) + if (n == null) value(x, d + 1, false) else named(n, x, d + 1) }
                if (rows.isEmpty()) "[]" else "[\n" + rows.joinToString(",\n") + "\n" + indent(d) + "]"
            }
            is StringValue -> quote(v.value)
            is NumberValue -> v.value
            is BooleanValue -> v.value.toString()
            is NullValue -> "null"
        }
        return prefix + body
    }
    val result = buildString {
        ns.forEach { (uri, prefix) -> append("namespace ").append(prefix).append(" = ").append(quote(uri)).append('\n') }
        if (root is ObjectValue && root.attributes.isEmpty() && root.properties.isNotEmpty()) {
            root.properties.toSortedMap().forEach { (n, x) -> append(named(n, x, 0, true)).append('\n') }
        } else append(value(root, 0, false)).append('\n')
    }
    if (result.toByteArray().size > limits.expansionBytes) fail("RESOURCE", "format", "output budget exceeded")
    return result
}

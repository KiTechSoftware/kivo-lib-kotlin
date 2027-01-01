package com.kitechsoftware.kivo

import com.google.re2j.Pattern
import java.math.BigDecimal
import java.math.BigInteger

data class PathStep(val kind: String, val name: Name? = null, val index: Int? = null)
data class Diagnostic(val code: String, val phase: String, val path: List<PathStep>, val message: String, val constraint: String? = null)

private fun KivoValue.field(name: String) = (this as? ObjectValue)?.get(name)
private fun KivoValue.string() = (this as? StringValue)?.value
private fun KivoValue.bool() = (this as? BooleanValue)?.value
private fun KivoValue.numeric(): BigDecimal? = (this as? NumberValue)?.value?.let {
    if (it.removePrefix("-").startsWith("0x")) {
        val negative = it.startsWith("-")
        BigDecimal(BigInteger(it.removePrefix("-").removePrefix("0x"), 16)).let { n -> if (negative) n.negate() else n }
    } else BigDecimal(it)
}
private fun typeMatches(type: String, v: KivoValue): Boolean = when (type) {
    "object" -> v is ObjectValue
    "array" -> v is ArrayValue
    "string" -> v is StringValue
    "number" -> v is NumberValue
    "integer" -> v.numeric()?.stripTrailingZeros()?.scale()?.let { it <= 0 } ?: false
    "decimal" -> v.numeric()?.stripTrailingZeros()?.scale()?.let { it > 0 } ?: false
    "boolean" -> v is BooleanValue
    "null" -> v is NullValue
    else -> false
}
private val types = setOf("object", "array", "string", "number", "integer", "decimal", "boolean", "null")
private val keywords = setOf("type", "attributes", "additionalAttributes", "required", "enum", "default",
    "properties", "additionalProperties", "dependentRequired", "minimum", "maximum", "exclusiveMinimum",
    "exclusiveMaximum", "minLength", "maxLength", "pattern", "minItems", "maxItems", "uniqueItems",
    "items", "elementNames", "additionalElementNames")

/** Validate a document against native Kivo schemas. Invalid schemas raise KivoException. */
fun validate(document: Document, associations: List<KivoValue> = emptyList(), limits: Limits = Limits(),
             resolver: ResourceResolver? = null, identity: String = "<input>"): List<Diagnostic> {
    val schemas = document.schemas.map { a ->
        a.value ?: run {
            val path = a.location ?: fail("SCHEMA", "schema", "missing schema")
            val access = resolver ?: fail("AUTHORITY", "schema", "external access denied")
            val resource = try { access.resolve(identity, path, "schema") }
                catch (_: SecurityException) { fail("AUTHORITY", "schema", "resource access denied") }
                catch (_: java.io.IOException) { fail("IMPORT", "schema", "resource unavailable") }
            read(resource.content, limits, resolver, resource.identity).root
        }
    } + associations
    fun bad(message: String): Nothing = fail("SCHEMA", "schema", message)
    fun typeList(v: KivoValue): List<String> = when (v) {
        is StringValue -> listOf(v.value)
        is ArrayValue -> v.items.map { (n, a) -> if (n != null) bad("invalid type"); a.string() ?: bad("invalid type") }
        else -> bad("invalid type")
    }
    val defaults = mutableListOf<Pair<KivoValue, KivoValue>>()
    fun dependencyName(v: KivoValue, schema: ObjectValue): Name {
        val text = v.string() ?: bad("invalid dependency")
        if (":" !in text) return Name(local = text)
        val prefix = text.substringBefore(':')
        val uri = schema.namespaceBindings[prefix] ?: bad("unknown dependency namespace")
        return Name(uri, text.substringAfter(':'))
    }
    fun check(s: KivoValue, child: Boolean, depth: Int) {
        if (depth > limits.nesting) fail("RESOURCE", "schema", "schema nesting exceeded")
        val obj = s as? ObjectValue ?: bad("schema must be an object")
        val ts = obj["type"]?.let(::typeList)
        if (ts != null && (ts.isEmpty() || ts.distinct().size != ts.size || ts.any { it !in types })) bad("invalid type")
        for ((n, v) in obj.properties.toSortedMap()) {
            if (n.namespace.isNotEmpty() || n.local !in keywords) bad("unknown schema keyword")
            val groups = when (n.local) {
                "properties", "additionalProperties", "dependentRequired" -> setOf("object")
                "minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum" -> setOf("number", "integer", "decimal")
                "minLength", "maxLength", "pattern" -> setOf("string")
                "minItems", "maxItems", "uniqueItems", "items", "elementNames", "additionalElementNames" -> setOf("array")
                else -> emptySet()
            }
            if (ts != null && groups.isNotEmpty() && ts.none { it in groups }) bad("incompatible constraint")
            when (n.local) {
                "required" -> if (!child || v !is BooleanValue) bad("invalid required")
                "additionalProperties", "additionalAttributes", "additionalElementNames", "uniqueItems" ->
                    if (v !is BooleanValue) bad("expected boolean")
                "minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum" ->
                    if (v !is NumberValue) bad("expected number")
                "minLength", "maxLength", "minItems", "maxItems" ->
                    if (!typeMatches("integer", v) || v.numeric()!! < BigDecimal.ZERO) bad("invalid size")
                "pattern" -> {
                    val p = v.string() ?: bad("invalid pattern")
                    if (p.codePointCount(0, p.length) > limits.patternLength) fail("RESOURCE", "schema", "pattern length exceeded")
                    var escaped = false
                    var previous = '\u0000'
                    for (c in p) {
                        if (escaped) {
                            if (c !in """\.[](){}?*+|^\$-""") bad("invalid portable escape")
                            escaped = false
                        } else {
                            if (c == '\\') escaped = true
                            if (c == '|' && (previous == '\u0000' || previous == '(' || previous == '|')) bad("empty pattern branch")
                            if (c in "?*+{" && previous == '^') bad("quantified anchor")
                        }
                        previous = c
                    }
                    if (escaped || previous == '|') bad("invalid pattern")
                    val repetitions = Regex("""\{([0-9]+)(?:,([0-9]*))?}""").findAll(p)
                    for (m in repetitions) for (g in m.groupValues.drop(1)) {
                        val n = g.trimStart('0').ifEmpty { "0" }
                        if (n.length > 4 || n.toInt() > limits.patternRepetition)
                            fail("RESOURCE", "schema", "pattern repetition exceeded")
                    }
                    try { Pattern.compile(p) } catch (_: Exception) { bad("invalid pattern") }
                }
                "properties", "attributes", "elementNames" -> {
                    val map = v as? ObjectValue ?: bad("invalid schema map")
                    map.properties.values.forEach { check(it, n.local != "elementNames", depth + 1) }
                }
                "items" -> check(v, false, depth + 1)
                "enum" -> {
                    val a = v as? ArrayValue ?: bad("invalid enum")
                    if (a.items.isEmpty() || a.items.any { it.first != null } ||
                        a.items.map { canonical(it.second, limits) }.distinct().size != a.items.size) bad("invalid enum")
                }
                "dependentRequired" -> {
                    val m = v as? ObjectValue ?: bad("invalid dependency")
                    for (a in m.properties.values) {
                        val list = a as? ArrayValue ?: bad("invalid dependency")
                        if (list.items.any { it.first != null || it.second !is StringValue }) bad("invalid dependency")
                        val names = list.items.map { dependencyName(it.second, obj) }
                        if (names.distinct().size != names.size) bad("duplicate dependency")
                    }
                }
            }
        }
        for ((a, b) in listOf("minLength" to "maxLength", "minItems" to "maxItems",
            "minimum" to "maximum", "exclusiveMinimum" to "maximum",
            "minimum" to "exclusiveMaximum", "exclusiveMinimum" to "exclusiveMaximum")) {
            val x = s.field(a)?.numeric() ?: continue
            val y = s.field(b)?.numeric() ?: continue
            if (x > y || x == y && ("exclusive" in a || "exclusive" in b)) bad("inverted bounds")
        }
        obj["default"]?.let { defaults.add(it to s) }
    }
    schemas.forEach { check(it, false, 0) }
    val out = mutableListOf<Diagnostic>()
    var work = 0L
    var applications = 0L
    fun violation(p: List<PathStep>, k: String) {
        out.add(Diagnostic("KIVO_VALIDATION", "validate", p, "constraint failed: $k", k))
    }
    fun walk(v: KivoValue, s: KivoValue, p: List<PathStep>) {
        if (++applications > limits.schemaApplications) fail("RESOURCE", "validate", "validation budget exceeded")
        s.field("type")?.let { if (typeList(it).none { t -> typeMatches(t, v) }) violation(p, "type") }
        (s.field("enum") as? ArrayValue)?.let { en ->
            if (en.items.none { canonical(it.second, limits) == canonical(v, limits) }) violation(p, "enum")
        }
        for (k in listOf("minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum")) {
            val x = v.numeric() ?: continue
            val y = s.field(k)?.numeric() ?: continue
            val c = x.compareTo(y)
            if (when (k) { "minimum" -> c < 0; "maximum" -> c > 0; "exclusiveMinimum" -> c <= 0; else -> c >= 0 })
                violation(p, k)
        }
        for (k in listOf("minLength", "maxLength", "minItems", "maxItems")) {
            val bound = s.field(k)?.numeric() ?: continue
            val n = when {
                v is StringValue && k.endsWith("Length") -> v.value.codePointCount(0, v.value.length)
                v is ArrayValue && k.endsWith("Items") -> v.items.size
                else -> continue
            }.toBigDecimal()
            if (if (k.startsWith("min")) n < bound else n > bound) violation(p, k)
        }
        val pattern = s.field("pattern")?.string()
        if (pattern != null && v is StringValue) {
            work += (pattern.length.toLong() + 1) * (v.value.length + 1)
            if (work > limits.patternWork) fail("RESOURCE", "schema", "pattern work exceeded")
            if (!Pattern.compile(pattern).matcher(v.value).find()) violation(p, "pattern")
        }
        if (v is ArrayValue) {
            if (s.field("uniqueItems")?.bool() == true &&
                v.items.map { it.first to canonical(it.second, limits) }.distinct().size != v.items.size) violation(p, "uniqueItems")
            val item = s.field("items")
            val names = (s.field("elementNames") as? ObjectValue)?.properties ?: emptyMap()
            for ((i, pair) in v.items.withIndex()) {
                val q = p + PathStep("index", index = i)
                if (item != null) walk(pair.second, item, q)
                val named = pair.first?.let(names::get)
                if (named != null) walk(pair.second, named, q)
                else if (pair.first != null && s.field("additionalElementNames")?.bool() == false) violation(q, "additionalElementNames")
            }
        }
        for ((key, kind, extra, actual) in listOf(
            Quad("properties", "property", "additionalProperties", (v as? ObjectValue)?.properties),
            Quad("attributes", "attribute", "additionalAttributes", v.attributes)
        )) {
            if (actual == null) continue
            val declared = (s.field(key) as? ObjectValue)?.properties ?: emptyMap()
            for ((n, child) in declared.toSortedMap()) {
                val q = p + PathStep(kind, n)
                val value = actual[n]
                if (value != null) walk(value, child, q)
                else if (child.field("required")?.bool() == true) violation(q, "required")
            }
            if (s.field(extra)?.bool() == false)
                for (n in (actual.keys - declared.keys).sorted()) violation(p + PathStep(kind, n), extra)
        }
        val deps = (s.field("dependentRequired") as? ObjectValue)?.properties
        if (deps != null && v is ObjectValue) for ((n, list) in deps.toSortedMap()) {
            if (n !in v.properties) continue
            for ((_, x) in (list as ArrayValue).items) {
                val key = dependencyName(x, s as ObjectValue)
                if (key !in v.properties) violation(p + PathStep("property", key), "dependentRequired")
            }
        }
    }
    for ((default, schema) in defaults) {
        walk(default, schema, emptyList())
        if (out.isNotEmpty()) bad("default does not satisfy schema")
    }
    schemas.forEach { walk(document.root, it, emptyList()) }
    return out.sortedWith(compareBy<Diagnostic> { d -> d.path.joinToString("/") {
        it.kind + ":" + (it.name?.namespace ?: "") + ":" + (it.name?.local ?: "") + ":" + (it.index ?: 0).toString().padStart(10, '0')
    } }.thenBy { it.constraint })
}
private data class Quad(val key: String, val kind: String, val extra: String, val actual: Map<Name, KivoValue>?)

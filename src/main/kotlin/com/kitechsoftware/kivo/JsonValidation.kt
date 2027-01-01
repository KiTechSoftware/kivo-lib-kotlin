package com.kitechsoftware.kivo

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.google.re2j.Pattern
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SchemaValidatorsConfig
import com.networknt.schema.SpecVersion
import com.networknt.schema.resource.InputStreamSource
import com.networknt.schema.resource.SchemaLoader
import kotlinx.serialization.json.JsonElement
import java.math.BigDecimal
import java.math.BigInteger

private val mapper = ObjectMapper()
    .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
    .enable(DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)
private val nodes = JsonNodeFactory.instance

private fun jsonValue(v: KivoValue): JsonNode {
    if (v.attributes.isNotEmpty()) fail("REPRESENTATION", "validate", "attributes cannot map to JSON")
    return when (v) {
        is ObjectValue -> nodes.objectNode().also { out ->
            for ((n, x) in v.properties) {
                if (n.namespace.isNotEmpty()) fail("REPRESENTATION", "validate", "namespaces cannot map to JSON")
                out.set<JsonNode>(n.local, jsonValue(x))
            }
        }
        is ArrayValue -> nodes.arrayNode().also { out ->
            for ((n, x) in v.items) {
                if (n != null) fail("REPRESENTATION", "validate", "named elements cannot map to JSON")
                out.add(jsonValue(x))
            }
        }
        is StringValue -> nodes.textNode(v.value)
        is NumberValue -> {
            val s = v.value
            if (s.removePrefix("-").startsWith("0x")) {
                val n = BigInteger(s.removePrefix("-").removePrefix("0x"), 16)
                nodes.numberNode(if (s.startsWith("-")) n.negate() else n)
            } else nodes.numberNode(BigDecimal(s))
        }
        is BooleanValue -> nodes.booleanNode(v.value)
        is NullValue -> nodes.nullNode()
    }
}

/** Validate against a JSON Schema 2020-12 document using the explicit JSON mapping. */
fun validateJson(document: Document, schema: JsonElement, mapping: String,
                 limits: Limits = Limits(), resolver: ResourceResolver? = null,
                 identity: String = "inline.json"): List<Diagnostic> {
    if (mapping != "json-compatible") fail("REPRESENTATION", "validate", "explicit JSON mapping required")
    if (schema.toString().toByteArray().size > limits.sourceBytes) fail("RESOURCE", "schema", "schema source limit exceeded")
    val instance = jsonValue(document.root)
    val root = try { mapper.readTree(schema.toString()) } catch (_: Exception) { fail("SCHEMA", "schema", "invalid JSON schema") }
    val dialect = root.path("\$schema").asText("https://json-schema.org/draft/2020-12/schema").trimEnd('#')
    if (dialect != "https://json-schema.org/draft/2020-12/schema") fail("SCHEMA", "schema", "unsupported JSON schema dialect")
    fun checkShape(s: JsonNode, depth: Int) {
        if (depth > limits.nesting) fail("RESOURCE", "schema", "schema nesting exceeded")
        if (s.isBoolean) return
        if (!s.isObject) fail("SCHEMA", "schema", "invalid JSON schema")
        val type = s.get("type")
        val validTypes = setOf("null", "boolean", "object", "array", "number", "integer", "string")
        if (type != null) {
            val names = if (type.isArray) type.toList() else listOf(type)
            if (names.isEmpty() || names.any { !it.isTextual || it.asText() !in validTypes } ||
                names.map { it.asText() }.distinct().size != names.size) fail("SCHEMA", "schema", "invalid JSON schema type")
        }
        for (key in listOf("properties", "patternProperties", "dependentSchemas", "\$defs")) {
            val children = s.get(key) ?: continue
            if (!children.isObject) fail("SCHEMA", "schema", "invalid schema map")
            for (child in children) checkShape(child, depth + 1)
        }
        for (key in listOf("allOf", "anyOf", "oneOf", "prefixItems")) {
            val children = s.get(key) ?: continue
            if (!children.isArray || children.isEmpty) fail("SCHEMA", "schema", "invalid schema array")
            for (child in children) checkShape(child, depth + 1)
        }
        for (key in listOf("items", "contains", "not", "if", "then", "else", "additionalProperties",
            "unevaluatedProperties", "unevaluatedItems", "propertyNames")) {
            s.get(key)?.let { checkShape(it, depth + 1) }
        }
    }
    checkShape(root, 0)
    var applications = 0L
    var patternWork = 0L
    val active = mutableSetOf<Pair<JsonNode, JsonNode>>()
    fun preflight(s: JsonNode, v: JsonNode, depth: Int) {
        if (++applications > limits.schemaApplications || depth > limits.nesting)
            fail("RESOURCE", "validate", "schema application budget exceeded")
        if (!s.isObject) return
        val marker = s to v
        if (!active.add(marker)) fail("RESOURCE", "validate", "recursive schema application")
        try {
            for (refKey in listOf("\$ref", "\$dynamicRef")) {
                val ref = s.path(refKey).asText("")
                if (ref == "#") preflight(root, v, depth + 1)
                else if (ref.startsWith("#/")) {
                    val target = root.at(ref.substring(1))
                    if (!target.isMissingNode) preflight(target, v, depth + 1)
                } else if (ref.startsWith("#") && ref.length > 1) {
                    val anchor = ref.substring(1)
                    fun find(n: JsonNode): JsonNode? {
                        if (n.isObject && (n.path("\$anchor").asText("") == anchor ||
                                n.path("\$dynamicAnchor").asText("") == anchor)) return n
                        if (n.isContainerNode) for (c in n) find(c)?.let { return it }
                        return null
                    }
                    find(root)?.let { preflight(it, v, depth + 1) }
                }
            }
            for (key in listOf("allOf", "anyOf", "oneOf")) if (s.path(key).isArray)
                for (child in s.path(key)) preflight(child, v, depth + 1)
            for (key in listOf("not", "if", "then", "else")) if (s.has(key)) preflight(s.get(key), v, depth + 1)
            if (v.isObject) {
                val props = s.path("properties")
                if (props.isObject) props.fields().forEachRemaining { (k, child) ->
                    if (v.has(k)) preflight(child, v.get(k), depth + 1)
                }
            }
            if (v.isArray) {
                val prefix = s.path("prefixItems")
                for (i in 0 until v.size()) {
                    val child = if (prefix.isArray && i < prefix.size()) prefix.get(i) else s.get("items")
                    if (child != null) preflight(child, v.get(i), depth + 1)
                    if (s.has("contains")) preflight(s.get("contains"), v.get(i), depth + 1)
                }
            }
            if (v.isTextual && s.path("pattern").isTextual) {
                patternWork += (s.path("pattern").asText().length.toLong() + 1) * (v.asText().length + 1)
                if (patternWork > limits.patternWork) fail("RESOURCE", "validate", "pattern work exceeded")
            }
        } finally { active.remove(marker) }
    }
    preflight(root, instance, 0)
    val loader = SchemaLoader { iri ->
        val access = resolver ?: fail("AUTHORITY", "schema", "external schema access denied")
        val resource = try { access.resolve(identity, iri.toString(), "schema") }
            catch (_: SecurityException) { fail("AUTHORITY", "schema", "schema access denied") }
            catch (_: java.io.IOException) { fail("IMPORT", "schema", "schema unavailable") }
        InputStreamSource { resource.content.byteInputStream(Charsets.UTF_8) }
    }
    val factory = JsonSchemaFactory.builder(JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012))
        .schemaLoaders { it.add(loader) }.build()
    val config = SchemaValidatorsConfig.builder().regularExpressionFactory { expression ->
        val pattern = Pattern.compile(expression)
        com.networknt.schema.regex.RegularExpression { text -> pattern.matcher(text).find() }
    }.build()
    val errors = try { factory.getSchema(root, config).validate(instance) }
    catch (e: Exception) {
        var cause: Throwable? = e
        while (cause != null) {
            if (cause is KivoException) throw cause
            cause = cause.cause
        }
        fail("SCHEMA", "schema", "JSON schema evaluation failed")
    }
    return errors.map { e ->
        val path = mutableListOf<PathStep>()
        val location = e.instanceLocation
        for (i in 0 until location.nameCount) when (val segment = location.getElement(i)) {
            is Int -> path.add(PathStep("index", index = segment))
            else -> path.add(PathStep("property", Name(local = segment.toString())))
        }
        if (e.type == "required" && e.property != null) path.add(PathStep("property", Name(local = e.property)))
        Diagnostic("KIVO_VALIDATION", "validate", path, "constraint failed: " + e.type, e.type)
    }.sortedWith(compareBy<Diagnostic> { it.path.joinToString("/") { s -> s.kind + ":" + (s.name?.local ?: "") + ":" + (s.index ?: 0) } }
        .thenBy { it.constraint })
}

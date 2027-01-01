package com.kitechsoftware.kivo

import java.net.URI

data class Resource(val identity: String, val content: String)
fun interface ResourceResolver {
    /** Resolve only resources explicitly authorized by the caller. */
    fun resolve(from: String, path: String, kind: String): Resource
}
data class SchemaAssociation(val value: KivoValue? = null, val location: String? = null)
data class Document(val root: KivoValue, val schemas: List<SchemaAssociation>)
class Source internal constructor(internal val text: String, internal val limits: Limits)

/** Check syntax without accessing resources. */
fun parseSource(source: String, limits: Limits = Limits()): Source {
    Parser(scan(source, limits), limits).statements()
    return Source(source, limits)
}

fun read(source: String, limits: Limits = Limits(), resolver: ResourceResolver? = null,
         identity: String = "<input>", version: String = "1.0"): Document {
    if (version != "1.0") fail("VERSION", "resolve", "unsupported specification version")
    return Reader(limits, resolver).read(source, identity)
}
fun resolveSource(source: Source, resolver: ResourceResolver? = null, identity: String = "<input>"): Document =
    read(source.text, source.limits, resolver, identity)

private class Binding(val expr: Expr, val scope: Scope) {
    var state = 0
    var value: KivoValue? = null
}
private class Scope(val parent: Scope?, val identity: String, val depth: Int) {
    val definitions = mutableMapOf<String, Binding>()
    val namespaces = mutableMapOf<String, String>()
    val aliases = mutableMapOf<String, Map<String, Binding>>()
    fun definition(n: String): Binding? = definitions[n] ?: parent?.definition(n)
    fun namespace(n: String): String? = namespaces[n] ?: parent?.namespace(n)
    fun alias(n: String): Map<String, Binding>? = aliases[n] ?: parent?.alias(n)
    fun name(n: Name): Name = if (n.namespace.isEmpty()) n else
        Name(namespace(n.namespace) ?: fail("NAMESPACE", "resolve", "unknown namespace prefix"), n.local)
}
private class Reader(val limits: Limits, val resolver: ResourceResolver?) {
    private var visits = 0L
    private var expanded = 0L
    private var evaluationDepth = 0
    private val schemas = mutableListOf<SchemaAssociation>()
    private val active = mutableSetOf<String>()
    private val cache = mutableMapOf<String, Map<String, Binding>>()
    private var imports = 0
    private var aggregateBytes = 0L
    private var aggregateTokens = 0L
    private val heights = mutableMapOf<String, Int>()
    private fun charge(n: Long = 1, size: Long = 0) {
        visits += n; expanded += size
        if (visits > limits.visits || expanded > limits.expansionBytes)
            fail("RESOURCE", "resolve", "resolution budget exceeded")
    }
    private fun locate(e: KivoException, scope: Scope, token: Token): KivoException =
        if (e.span == null) KivoException(e.code, e.phase, e.message ?: "", token.span, scope.identity)
        else if (e.source == "<input>" && scope.identity != "<input>")
            KivoException(e.code, e.phase, e.message ?: "", e.span, scope.identity) else e
    fun read(text: String, identity: String): Document {
        active.add(identity)
        val (root, _) = document(text, identity, 0)
        charge(0, canonical(root, limits).toByteArray().size.toLong())
        return Document(root, schemas.toList())
    }
    private fun document(text: String, identity: String, depth: Int): Pair<KivoValue, Map<String, Binding>> {
        if (depth > limits.importDepth) fail("RESOURCE", "resolve", "import depth exceeded")
        val tokens = scan(text, limits)
        aggregateBytes += text.toByteArray().size
        aggregateTokens += tokens.count { it.kind !in setOf("nl", "comment", "eof") }
        if (aggregateBytes > limits.aggregateBytes || aggregateTokens > limits.aggregateTokens)
            fail("RESOURCE", "resolve", "aggregate source budget exceeded")
        val statements = Parser(tokens, limits).statements()
        val s = Scope(null, identity, depth)
        collect(statements, s)
        val root = members(statements, s, true)
        val public = mutableMapOf<String, Binding>()
        for (st in statements) if (st.public) {
            if (st.kind == "define") public[st.name!!.local] = s.definitions.getValue(st.name.local)
            if (st.kind == "import") for (n in st.names) public[n] = s.definitions.getValue(n)
        }
        return root to public
    }
    private fun imported(s: Scope, raw: String): Map<String, Binding> {
        if (raw.isEmpty()) fail("AUTHORITY", "resolve", "empty import path")
        val access = resolver ?: fail("AUTHORITY", "resolve", "external access denied")
        val path = if (raw.endsWith(".kivo")) raw else "$raw.kivo"
        val resource = try { access.resolve(s.identity, path, "import") }
        catch (_: SecurityException) { fail("AUTHORITY", "resolve", "resource access denied") }
        catch (_: java.io.IOException) { fail("IMPORT", "resolve", "resource unavailable") }
        if (resource.identity.isEmpty()) fail("IMPORT", "resolve", "missing canonical identity")
        if (resource.identity in active) fail("CYCLE", "resolve", "circular import")
        heights[s.identity] = maxOf(heights[s.identity] ?: 0, 1)
        cache[resource.identity]?.let {
            if (s.depth + 1 + (heights[resource.identity] ?: 0) > limits.importDepth)
                fail("RESOURCE", "resolve", "import depth exceeded")
            heights[s.identity] = maxOf(heights[s.identity] ?: 0, 1 + (heights[resource.identity] ?: 0))
            return it
        }
        if (++imports > limits.importedDocuments) fail("RESOURCE", "resolve", "import limit exceeded")
        active.add(resource.identity)
        val count = schemas.size
        try {
            val (_, public) = document(resource.content, resource.identity, s.depth + 1)
            cache[resource.identity] = public
            heights[s.identity] = maxOf(heights[s.identity] ?: 0, 1 + (heights[resource.identity] ?: 0))
            return public
        } finally {
            active.remove(resource.identity)
            while (schemas.size > count) schemas.removeAt(schemas.lastIndex)
        }
    }
    private fun collect(sts: List<Statement>, s: Scope) {
        for (st in sts) try {
            when (st.kind) {
                "namespace" -> {
                    val n = st.name!!.local
                    if (n in s.namespaces) fail("DUPLICATE", "resolve", "duplicate namespace")
                    val valid = try { URI(st.path).isAbsolute && st.path.all { it.code < 128 } } catch (_: Exception) { false }
                    if (!valid) fail("NAMESPACE", "resolve", "namespace must be absolute URI")
                    s.namespaces[n] = st.path
                }
                "define" -> {
                    val n = st.name!!.local
                    if (n in s.definitions) fail("DUPLICATE", "resolve", "duplicate definition")
                    s.definitions[n] = Binding(st.expr!!, s)
                }
            }
        } catch (e: KivoException) { throw locate(e, s, st.token) }
        for (st in sts) if (st.kind == "import") try {
            val public = imported(s, st.path)
            if (st.alias.isNotEmpty()) {
                if (st.alias in s.aliases) fail("DUPLICATE", "resolve", "duplicate import alias")
                s.aliases[st.alias] = public
            }
            for (n in st.names) {
                val b = public[n] ?: fail("IMPORT", "resolve", "definition is not public")
                if (n in s.definitions) fail("DUPLICATE", "resolve", "import name collision")
                s.definitions[n] = b
            }
        } catch (e: KivoException) { throw locate(e, s, st.token) }
    }
    private fun binding(b: Binding?): KivoValue {
        if (b == null) fail("REFERENCE", "resolve", "missing definition")
        if (b.state == 1) fail("CYCLE", "resolve", "circular reference")
        if (b.state == 2) return b.value!!
        b.state = 1
        val v = eval(b.expr, b.scope)
        b.value = v; b.state = 2
        return v
    }
    private fun copied(v: KivoValue) {
        fun walk(x: KivoValue) {
            charge()
            x.attributes.values.forEach(::walk)
            when (x) {
                is ObjectValue -> x.properties.values.forEach(::walk)
                is ArrayValue -> x.items.forEach { walk(it.second) }
                else -> Unit
            }
        }
        walk(v)
        charge(0, canonical(v, limits).toByteArray().size.toLong())
    }
    private fun reference(r: Ref, s: Scope, spread: Boolean = false): KivoValue {
        var v = binding(if (r.alias.isEmpty()) s.definition(r.name) else s.alias(r.alias)?.get(r.name))
        for ((kind, key) in r.steps) {
            v = when (kind) {
                "index" -> {
                    val items = (v as? ArrayValue)?.items ?: fail("REFERENCE", "resolve", "invalid index")
                    val index = key as Long
                    if (index >= items.size) fail("REFERENCE", "resolve", "invalid index")
                    items[index.toInt()].second
                }
                else -> {
                    val n = s.name(key as Name)
                    val table = if (kind == "attribute") v.attributes else (v as? ObjectValue)?.properties ?: emptyMap()
                    table[n] ?: fail("REFERENCE", "resolve", "missing selector")
                }
            }
        }
        if (!spread) copied(v)
        else when (v) {
            is ObjectValue -> v.properties.values.forEach(::copied)
            is ArrayValue -> v.items.forEach { copied(it.second) }
            else -> Unit
        }
        return v
    }
    @Suppress("UNCHECKED_CAST")
    private fun eval(e: Expr, s: Scope): KivoValue {
        if (++evaluationDepth > 256) fail("RESOURCE", "resolve", "evaluation depth exceeded", e.token)
        try {
            charge()
            val v: KivoValue = when (e.kind) {
                "scalar" -> {
                    val t = e.data as Token
                    when (t.kind) {
                        "str", "multi" -> StringValue(t.text)
                        "num" -> NumberValue(number(t.text))
                        else -> when (t.text) { "null" -> NullValue(); else -> BooleanValue(t.text == "true") }
                    }
                }
                "ref" -> reference(e.data as Ref, s)
                "object" -> {
                    val stmts = e.data as List<Statement>
                    val child = Scope(s, s.identity, s.depth)
                    collect(stmts, child)
                    members(stmts, child, false)
                }
                "array" -> {
                    val items = mutableListOf<Pair<Name?, KivoValue>>()
                    for ((name, item) in e.data as List<Pair<Name?, Expr>>) {
                        if (item.kind == "spread") {
                            charge()
                            val a = reference(item.data as Ref, s, true) as? ArrayValue
                                ?: fail("REFERENCE", "resolve", "spread requires array")
                            items.addAll(a.items)
                        } else items.add(name?.let(s::name) to eval(item, s))
                    }
                    ArrayValue(items)
                }
                else -> fail("REFERENCE", "resolve", "missing expression")
            }
            if (e.attributes.isEmpty()) return v
            val attrs = v.attributes.toMutableMap()
            for ((name, item) in e.attributes) {
                val n = s.name(name)
                if (n in attrs) fail("DUPLICATE", "resolve", "duplicate attribute")
                attrs[n] = eval(item, s)
            }
            return v.withAttrs(attrs)
        } catch (ex: KivoException) { throw locate(ex, s, e.token) }
        finally { evaluationDepth-- }
    }
    private fun members(sts: List<Statement>, s: Scope, root: Boolean): KivoValue {
        val props = mutableMapOf<Name, KivoValue>()
        val attrs = mutableMapOf<Name, KivoValue>()
        for (st in sts) try {
            when (st.kind) {
                "define" -> binding(s.definitions[st.name!!.local])
                "schema" -> if (root) schemas.add(if (st.expr != null) SchemaAssociation(value = eval(st.expr, s))
                    else SchemaAssociation(location = st.path))
                "root" -> return eval(st.expr!!, s)
                "property", "attribute", "override" -> {
                    val n = s.name(st.name!!)
                    val table = if (st.kind == "attribute") attrs else props
                    if (n in table && st.kind != "override") fail("DUPLICATE", "resolve", "duplicate name")
                    if (n !in table && st.kind == "override") fail("REFERENCE", "resolve", "override target missing")
                    table[n] = eval(st.expr!!, s)
                }
                "spread" -> {
                    charge()
                    val v = reference(st.ref!!, s, true) as? ObjectValue
                        ?: fail("REFERENCE", "resolve", "spread requires object")
                    for ((n, x) in v.properties) {
                        if (n in props) fail("DUPLICATE", "resolve", "duplicate spread property")
                        props[n] = x
                    }
                }
            }
        } catch (e: KivoException) { throw locate(e, s, st.token) }
        val bindings = mutableMapOf<String, String>()
        var current: Scope? = s
        while (current != null) {
            current.namespaces.forEach { (k, v) -> bindings.putIfAbsent(k, v) }
            current = current.parent
        }
        return ObjectValue(props, attrs, bindings)
    }
}

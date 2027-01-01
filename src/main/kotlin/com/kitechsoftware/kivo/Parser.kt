package com.kitechsoftware.kivo

internal fun compareUnicode(a: String, b: String): Int {
    val x = a.codePoints().toArray()
    val y = b.codePoints().toArray()
    for (i in 0 until minOf(x.size, y.size)) if (x[i] != y[i]) return x[i].compareTo(y[i])
    return x.size.compareTo(y.size)
}

data class Name(val namespace: String = "", val local: String) : Comparable<Name> {
    override fun compareTo(other: Name): Int =
        compareUnicode(namespace, other.namespace).takeIf { it != 0 } ?: compareUnicode(local, other.local)
}

internal data class Ref(val alias: String, val name: String, val steps: List<Pair<String, Any>>)
internal data class Expr(
    val kind: String, val data: Any?, val token: Token,
    val attributes: List<Pair<Name, Expr>> = emptyList()
)
internal data class Statement(
    val kind: String, val token: Token, val name: Name? = null,
    val expr: Expr? = null, val ref: Ref? = null, val path: String = "",
    val alias: String = "", val names: List<String> = emptyList(), val public: Boolean = false
)

internal class Parser(tokens: List<Token>, private val limits: Limits) {
    private val ts = tokens.filter { it.kind != "comment" }
    private var i = 0
    private var depth = 0
    private fun peek(n: Int = 0) = ts[(i + n).coerceAtMost(ts.lastIndex)]
    private fun take(): Token = peek().also { if (it.kind != "eof") i++ }
    private fun isKind(k: String) = peek().kind == k
    private fun word(w: String, n: Int = 0) = peek(n).kind == "id" && peek(n).text == w
    private fun accept(k: String): Boolean = if (isKind(k)) { take(); true } else false
    private fun need(k: String) {
        if (!accept(k)) fail("SYNTAX", "parse", "expected " + k, peek())
    }
    private fun enter() {
        if (++depth > limits.nesting) fail("RESOURCE", "parse", "nesting limit exceeded", peek())
    }
    private fun lines() { while (accept("nl")) Unit }
    private fun boundary(punctuation: Set<String>) {
        var found = false
        while (accept("nl")) found = true
        if (peek().kind in punctuation) { take(); lines(); found = true }
        if (!found) fail("SYNTAX", "parse", "expected separator", peek())
    }
    private fun name(): Name {
        val t = take()
        if (t.kind !in setOf("id", "str")) fail("SYNTAX", "parse", "expected name", t)
        if (t.kind == "id" && accept(":")) {
            val u = take()
            if (u.kind !in setOf("id", "str")) fail("SYNTAX", "parse", "expected qualified name", u)
            return Name(t.text, u.text)
        }
        return Name(local = t.text)
    }
    private fun reference(start: Token): Ref {
        val t = take()
        if (t.kind != "id" || t.span.start != start.span.end)
            fail("SYNTAX", "parse", "reference must be contiguous", t)
        var alias = ""
        var n = t.text
        var end = t.span.end
        val steps = mutableListOf<Pair<String, Any>>()
        if (isKind(":") && peek().span.start == end) {
            take()
            val u = take()
            if (u.kind != "id" || u.span.start != end + 1)
                fail("SYNTAX", "parse", "invalid imported reference", u)
            alias = n; n = u.text; end = u.span.end
        }
        while (peek().span.start == end && peek().kind in setOf(".", "[")) {
            val p = take()
            if (p.kind == ".") {
                val attr = accept("@")
                val u = take()
                if (u.kind != "id") fail("SYNTAX", "parse", "invalid selector", u)
                var key = Name(local = u.text)
                end = u.span.end
                if (isKind(":") && peek().span.start == end) {
                    take()
                    val v = take()
                    if (v.kind !in setOf("id", "str") || v.span.start != end + 1)
                        fail("SYNTAX", "parse", "invalid selector", v)
                    key = Name(u.text, v.text); end = v.span.end
                }
                steps.add((if (attr) "attribute" else "property") to key)
            } else {
                val attr = accept("@")
                val u = take()
                if (u.span.start != p.span.end + if (attr) 1 else 0)
                    fail("SYNTAX", "parse", "selector must be contiguous", u)
                when {
                    u.kind == "str" -> steps.add((if (attr) "attribute" else "property") to Name(local = u.text))
                    !attr && u.kind == "num" && u.raw.matches(Regex("0|[1-9][0-9]{0,18}")) ->
                        steps.add("index" to u.raw.toLongOrNull().let { it ?: Long.MAX_VALUE })
                    else -> fail("SYNTAX", "parse", "invalid selector", u)
                }
                val close = take()
                if (close.kind != "]" || close.span.start != u.span.end)
                    fail("SYNTAX", "parse", "invalid selector closing", close)
                end = close.span.end
            }
        }
        return Ref(alias, n, steps)
    }
    private fun attrs(): List<Pair<Name, Expr>> {
        need("("); enter()
        try {
            lines()
            val out = mutableListOf<Pair<Name, Expr>>()
            while (!isKind(")")) {
                need("@")
                val n = name()
                val nested = if (isKind("(")) attrs() else emptyList()
                need("=")
                val v = value()
                out.add(n to v.copy(attributes = nested + v.attributes))
                if (!isKind(")")) boundary(setOf(","))
            }
            if (out.isEmpty()) fail("SYNTAX", "parse", "empty attributes", peek())
            take()
            return out
        } finally { depth-- }
    }
    private fun namedAhead(): Boolean {
        var n = 0
        if (peek(n++).kind !in setOf("id", "str")) return false
        if (peek(n).kind == ":") {
            n++
            if (peek(n++).kind !in setOf("id", "str")) return false
        }
        if (peek(n).kind == "(") {
            var d = 0
            do {
                val k = peek(n++).kind
                if (k == "eof") return false
                if (k == "(") d++ else if (k == ")") d--
            } while (d != 0)
        }
        return peek(n).kind in setOf("=", ":=", "{")
    }
    private fun selective(): Boolean {
        if (peek(1).kind != "{") return false
        var n = 1
        var d = 0
        while (peek(n).kind != "eof") {
            val k = peek(n++).kind
            if (k == "{") d++ else if (k == "}") d--
            if (d == 0) return word("from", n)
        }
        return false
    }
    private fun value(): Expr {
        val attributes = if (isKind("(")) attrs() else emptyList()
        val t = peek()
        if (accept("{")) {
            enter()
            try {
                val stmts = statements("}", false)
                need("}")
                return Expr("object", stmts, t, attributes)
            } finally { depth-- }
        }
        if (accept("[")) {
            enter()
            try {
                lines()
                val items = mutableListOf<Pair<Name?, Expr>>()
                while (!isKind("]")) {
                    if (isKind("...")) {
                        val p = take()
                        items.add(null to Expr("spread", reference(p), p))
                    } else if (namedAhead()) {
                        val n = name()
                        val a = if (isKind("(")) attrs() else emptyList()
                        if (isKind(":=")) fail("SYNTAX", "parse", "override requires an object member", peek())
                        accept("=")
                        val v = value()
                        items.add(n to v.copy(attributes = a + v.attributes))
                    } else items.add(null to value())
                    if (!isKind("]")) boundary(setOf(","))
                }
                take()
                return Expr("array", items, t, attributes)
            } finally { depth-- }
        }
        if (accept("$")) return Expr("ref", reference(t), t, attributes)
        if (t.kind in setOf("str", "multi", "num") ||
            t.kind == "id" && t.text in setOf("true", "false", "null")) {
            take()
            return Expr("scalar", t, t, attributes)
        }
        fail("SYNTAX", "parse", "expected value", t)
    }
    fun statements(end: String = "eof", root: Boolean = true): List<Statement> {
        val out = mutableListOf<Statement>()
        lines()
        while (!isKind(end)) {
            val first = peek()
            var public = false
            if (word("pub") && root && (word("define", 1) || word("import", 1))) {
                take(); public = true
                if (word("import") && !selective())
                    fail("SYNTAX", "parse", "only selective imports may be re-exported", first)
            }
            val t = peek()
            val s: Statement = when {
                t.kind == "eof" -> fail("SYNTAX", "parse", "unexpected end", t)
                word("define") && peek(1).kind == "id" -> {
                    take(); val n = take().text
                    if (!accept("=") && !isKind("{"))
                        fail("SYNTAX", "parse", "expected definition value", peek())
                    Statement("define", t, Name(local = n), value(), public = public)
                }
                word("namespace") && peek(1).kind == "id" -> {
                    take(); val n = take().text; need("="); val uri = take()
                    if (uri.kind != "str") fail("SYNTAX", "parse", "expected URI string", uri)
                    Statement("namespace", t, Name(local = n), path = uri.text)
                }
                word("import") && (peek(1).kind == "str" || selective()) -> {
                    take()
                    val names = mutableListOf<String>()
                    var alias = ""
                    if (accept("{")) {
                        do {
                            val u = take()
                            if (u.kind != "id") fail("SYNTAX", "parse", "expected imported name", u)
                            names.add(u.text)
                        } while (accept(","))
                        need("}")
                        if (!word("from")) fail("SYNTAX", "parse", "expected from", peek())
                        take()
                    }
                    val u = take()
                    if (u.kind != "str") fail("SYNTAX", "parse", "expected import path", u)
                    if (names.isEmpty()) {
                        if (!word("as")) fail("SYNTAX", "parse", "expected import alias", peek())
                        take()
                        val a = take()
                        if (a.kind != "id") fail("SYNTAX", "parse", "expected alias", a)
                        alias = a.text
                    }
                    Statement("import", t, path = u.text, alias = alias, names = names, public = public)
                }
                root && word("schema") && peek(1).kind in setOf("{", "str") -> {
                    take()
                    if (isKind("str")) Statement("schema", t, path = take().text)
                    else Statement("schema", t, expr = value())
                }
                accept("...") -> Statement("spread", t, ref = reference(t))
                !root && accept("@") -> {
                    val n = name()
                    val a = if (isKind("(")) attrs() else emptyList()
                    need("=")
                    val v = value()
                    Statement("attribute", t, n, v.copy(attributes = a + v.attributes))
                }
                word("override") && peek(1).kind in setOf("id", "str") -> {
                    take(); val n = name(); need("=")
                    Statement("override", t, n, value())
                }
                namedAhead() -> {
                    val n = name()
                    val a = if (isKind("(")) attrs() else emptyList()
                    if (isKind(":=") && a.isNotEmpty()) fail("SYNTAX", "parse", "override cannot have header attributes", peek())
                    val override = accept(":=")
                    if (!override) accept("=")
                    val v = value()
                    Statement(if (override) "override" else "property", t, n, v.copy(attributes = a + v.attributes))
                }
                root && out.none { it.kind in setOf("property", "spread", "override") } ->
                    Statement("root", t, expr = value())
                else -> fail("SYNTAX", "parse", "expected declaration", t)
            }
            out.add(s)
            if (s.kind == "root") {
                lines()
                if (!isKind(end)) fail("SYNTAX", "parse", "unexpected root content", peek())
                break
            }
            if (!isKind(end)) boundary(if (root) setOf(";") else setOf(",", ";"))
        }
        return out
    }
}

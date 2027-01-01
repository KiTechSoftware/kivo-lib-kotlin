package com.kitechsoftware.kivo

enum class FormatMode { STANDARD, INLINE, COMPACT }

/** Reformat source while retaining comments and literal spellings. */
fun formatSource(source: String, mode: FormatMode = FormatMode.STANDARD, limits: Limits = Limits()): String {
    val ts = scan(source, limits)
    Parser(ts, limits).statements()
    val bytes = source.toByteArray()
    fun open(k: String) = k in setOf("{", "[", "(")
    fun close(k: String) = k in setOf("}", "]", ")")
    fun lineComment(t: Token) = t.kind == "comment" && (t.raw.startsWith("//") || t.raw.startsWith("#"))
    val sig = ts.indices.filter { ts[it].kind !in setOf("nl", "eof", "comment", ",", ";") }
    val selector = mutableSetOf<Int>()
    var path = false
    for ((j, index) in sig.withIndex()) {
        val t = ts[index]
        if (j > 0 && ts[sig[j - 1]].span.end != t.span.start) path = false
        if (t.kind in setOf("$", "...")) { path = true; continue }
        if (path) {
            if (t.kind == "[") selector.add(j)
            else if (t.kind !in setOf("]", ".", "@", ":", "id", "str", "num")) path = false
        }
    }
    val multi = mutableMapOf<Int, Boolean>()
    val opens = mutableListOf<Int>()
    for ((j, index) in sig.withIndex()) {
        val t = ts[index]
        if (open(t.kind)) opens.add(j)
        else if (close(t.kind) && opens.isNotEmpty()) {
            val k = opens.removeAt(opens.lastIndex)
            val inner = ts.subList(sig[k] + 1, index)
            multi[k] = k !in selector && (mode == FormatMode.STANDARD ||
                mode == FormatMode.INLINE && inner.any { it.kind == "multi" || lineComment(it) ||
                    it.kind == "comment" && '\n' in it.raw })
        }
    }
    val out = StringBuilder()
    val stack = mutableListOf<Boolean>()
    fun newline(depth: Int, n: Int) { out.append("\n".repeat(n)).append("    ".repeat(depth.coerceAtLeast(0))) }
    fun lines(a: Int, b: Int): Int = (a until b).count { bytes[it] == 10.toByte() }
    fun comments(start: Int, end: Int, first: Int, last: Int, depth: Int, force: Boolean) {
        var cursor = start
        var wrote = false
        for (c in ts.subList(first, last)) {
            if (c.kind != "comment") continue
            val n = lines(cursor, c.span.start)
            if (n > 0) { if (cursor != start || out.isNotEmpty()) newline(depth, n) }
            else if (out.isNotEmpty() && (c.span.start > cursor || mode != FormatMode.COMPACT)) out.append(' ')
            out.append(c.raw); cursor = c.span.end; wrote = true
        }
        if (!wrote) return
        val n = lines(cursor, end)
        if (n > 0 || force) newline(depth, if (n > 0) n else 1)
        else if (end < bytes.size) out.append(' ')
    }
    if (sig.isEmpty()) comments(0, bytes.size, 0, ts.size, 0, false)
    else {
        comments(0, ts[sig.first()].span.start, 0, sig.first(), 0, false)
        for ((j, index) in sig.withIndex()) {
            val t = ts[index]
            if (j > 0) {
                val pi = sig[j - 1]
                val p = ts[pi]
                val gap = ts.subList(pi + 1, index)
                val boundary = gap.any { it.kind in setOf("nl", ",", ";") }
                val hasComments = gap.any { it.kind == "comment" }
                val depth = stack.size - if (close(t.kind) && stack.isNotEmpty()) 1 else 0
                val m = stack.lastOrNull() ?: false
                val items = !open(p.kind) && !close(t.kind)
                when {
                    hasComments -> {
                        if (boundary && items) {
                            if (stack.isNotEmpty()) out.append(',')
                            else if (mode == FormatMode.COMPACT && gap.none(::lineComment)) out.append(';')
                        }
                        val force = m && (open(p.kind) || close(t.kind) || boundary) ||
                            stack.isEmpty() && boundary && mode != FormatMode.COMPACT
                        comments(p.span.end, t.span.start, pi + 1, index, depth, force)
                    }
                    close(t.kind) -> if (!open(p.kind) && m) newline(depth, 1)
                    open(p.kind) -> if (m) newline(depth, 1)
                    boundary -> {
                        if (depth == 0) {
                            if (mode == FormatMode.COMPACT) out.append(';') else newline(0, 1)
                        } else if (m) { out.append(','); newline(depth, 1) }
                        else { out.append(','); if (mode != FormatMode.COMPACT) out.append(' ') }
                    }
                    else -> {
                        val space = when {
                            t.kind == "[" && j in selector -> false
                            t.kind in setOf("=", ":=") || p.kind in setOf("=", ":=") || t.kind in setOf("(", "{", "[") -> mode != FormatMode.COMPACT
                            t.kind in setOf(":", ".") || p.kind in setOf(":", ".", "@", "$", "...") -> false
                            else -> true
                        }
                        if (space) out.append(' ')
                    }
                }
            }
            if (close(t.kind) && stack.isNotEmpty()) stack.removeAt(stack.lastIndex)
            out.append(t.raw)
            if (open(t.kind)) stack.add(multi[j] ?: false)
        }
        val i = sig.last()
        comments(ts[i].span.end, bytes.size, i + 1, ts.size, 0, false)
    }
    if (!out.endsWith("\n")) out.append('\n')
    if (out.toString().toByteArray().size > limits.expansionBytes) fail("RESOURCE", "format", "output budget exceeded")
    return out.toString()
}

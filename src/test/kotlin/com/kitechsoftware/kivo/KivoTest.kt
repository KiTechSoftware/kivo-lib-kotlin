package com.kitechsoftware.kivo

import kotlin.test.*

class KivoTest {
    @Test fun readsAndCanonicalizes() {
        val doc = read("server { port = 0x1f90, enabled = true }")
        val server = (doc.root as ObjectValue)["server"] as ObjectValue
        assertEquals(NumberValue("8080"), server["port"])
        val text = canonical(doc.root)
        assertEquals(envelope(doc.root), envelope(read(text).root))
    }
    @Test fun definitionsAndSpreads() {
        val doc = read("""
            define base { a = 1 }
            ...base
            override a = 2
            copy = ${'$'}base.a
        """.trimIndent())
        val root = doc.root as ObjectValue
        assertEquals(NumberValue("2"), root["a"])
        assertEquals(NumberValue("1"), root["copy"])
    }
    @Test fun colonOverrides() {
        val root = read("x = 1\nx := (@tag = true) 2").root as ObjectValue
        assertEquals(NumberValue("2", mapOf(Name(local = "tag") to BooleanValue(true))), root["x"])
        for (source in listOf("x := 2", "a = [x := 2]", "x = 1\nx (@tag = true) := 2")) {
            assertFails { read(source) }
        }
    }
    @Test fun attributesNamespacesAndArrays() {
        val doc = read("""
            namespace n = "urn:example"
            n:service (@tag = "prod") { ports = [80, 443] }
        """.trimIndent())
        val root = doc.root as ObjectValue
        val service = root.properties[Name("urn:example", "service")] as ObjectValue
        assertEquals(StringValue("prod"), service.attributes[Name(local = "tag")])
        assertEquals(envelope(doc.root), envelope(read(canonical(doc.root)).root))
    }
    @Test fun importsRequireAuthority() {
        val source = """import { host } from "config"
            value = ${'$'}host
        """.trimIndent()
        assertEquals("KIVO_AUTHORITY", assertFailsWith<KivoException> { read(source) }.code)
        val resolver = ResourceResolver { _, path, _ ->
            assertEquals("config.kivo", path)
            Resource(path, """pub define host = "localhost"""".trimIndent())
        }
        assertEquals(StringValue("localhost"), (read(source, resolver = resolver).root as ObjectValue)["value"])
    }
    @Test fun cyclesAndLimits() {
        assertEquals("KIVO_CYCLE", assertFailsWith<KivoException> { read("define x = \$x\na = \$x") }.code)
        assertEquals("KIVO_RESOURCE", assertFailsWith<KivoException> { read("a = 1", Limits(tokens = 2)) }.code)
        assertEquals("KIVO_SYNTAX", assertFailsWith<KivoException> { read("a = [") }.code)
    }
    @Test fun schemas() {
        val doc = read("""
            schema { properties { port { type = "integer"; required = true } } }
            port = "bad"
        """.trimIndent())
        val errors = validate(doc)
        assertEquals("type", errors.single().constraint)
        assertEquals(Name(local = "port"), errors.single().path.single().name)
    }
    @Test fun formattingPreservesComments() {
        val source = "# comment\nserver { port=8080, enabled=true }"
        val formatted = formatSource(source, FormatMode.STANDARD)
        assertTrue(formatted.contains("# comment"))
        assertEquals(envelope(read(source).root), envelope(read(formatted).root))
        assertEquals("port=8080\n", formatSource("port = 8080", FormatMode.COMPACT))
    }
}

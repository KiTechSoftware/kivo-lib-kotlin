package com.kitechsoftware.kivo

import kotlin.test.*
import kotlinx.serialization.json.Json

class JsonValidationTest {
    @Test fun validatesWithExplicitMapping() {
        val doc = read("port = 8080")
        val schema = Json.parseToJsonElement("""{"type":"object","properties":{"port":{"type":"integer","minimum":9000}}}""")
        val errors = validateJson(doc, schema, "json-compatible")
        assertEquals("minimum", errors.single().constraint)
        assertEquals(Name(local = "port"), errors.single().path.single().name)
        assertEquals("KIVO_REPRESENTATION", assertFailsWith<KivoException> { validateJson(doc, schema, "") }.code)
    }
    @Test fun deniesExternalReferences() {
        val schema = Json.parseToJsonElement("""{"%s":"https://example.invalid/schema"}""".format(36.toChar().toString() + "ref"))
        assertEquals("KIVO_AUTHORITY", assertFailsWith<KivoException> {
            validateJson(read("1"), schema, "json-compatible")
        }.code)
    }
    @Test fun checksSchemaAndBudgets() {
        assertEquals("KIVO_SCHEMA", assertFailsWith<KivoException> {
            validateJson(read("1"), Json.parseToJsonElement("""{"type":"invalid"}"""), "json-compatible")
        }.code)
        assertEquals("KIVO_RESOURCE", assertFailsWith<KivoException> {
            validateJson(read("[1, 2]"), Json.parseToJsonElement("""{"items":true}"""),
                "json-compatible", Limits(schemaApplications = 2))
        }.code)
    }
}

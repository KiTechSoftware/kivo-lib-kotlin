# Kivo for Kotlin

A Kotlin/JVM implementation of Kivo 1.0. Parsing, resolution, canonical
serialization and formatting run in Kotlin without a Rust engine. The
library targets Java 21.

## Build

Install JDK 21 and run the Gradle wrapper

```sh
bash ./gradlew test build
```

On Windows use `gradlew.bat test build`. To install the library into your
local Maven repository, run `bash ./gradlew publishToMavenLocal`. The coordinates
are `com.kitechsoftware:kivo-kotlin:0.1.0`.

## Usage

```kotlin
import com.kitechsoftware.kivo.*

val document = read("server { port = 8080 }")
val server = (document.root as ObjectValue)["server"] as ObjectValue
println((server["port"] as NumberValue).value)
println(canonical(document.root))
println(formatSource("port = 8080", FormatMode.COMPACT))
```

`read` returns a document containing the resolved value and declared schema
associations. Values retain exact number spelling in canonical form, names,
attributes and named array entries. Use `parseSource` for syntax checking
without resource access and `resolveSource` to resolve it later. `envelope`
returns the lossless JSON representation.

Imports are denied by default. Supply a `ResourceResolver` to explicitly
authorize resources. It receives the source identity, path and resource kind
and returns a `Resource` with a canonical identity and content. Throw
`SecurityException` to deny access. Resource limits are configurable through
`Limits`.

## Validation

```kotlin
val document = read("port = \"bad\"")
val schema = read("""properties { port { type = "integer"; required = true } }""").root
val diagnostics = validate(document, listOf(schema))
println(diagnostics)
```

Native schema validation returns diagnostics. Processing and invalid-schema
errors raise `KivoException` with a code, phase and optional byte span.
JSON Schema 2020-12 validation is available through `validateJson` with
an explicit `json-compatible` mapping. JSON mapping rejects attributes,
namespaced names and named array entries.


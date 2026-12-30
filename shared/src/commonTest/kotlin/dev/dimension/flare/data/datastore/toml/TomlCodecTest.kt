package dev.dimension.flare.data.datastore.toml

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TomlCodecTest {
    private val codec: TomlCodec = DefaultTomlCodec

    @Test
    fun emptyAndWhitespaceParseToEmptyObject() {
        assertEquals(JsonObject(emptyMap()), codec.parse(""))
        assertEquals(JsonObject(emptyMap()), codec.parse("   \n\t\r\n  "))
        assertEquals(JsonObject(emptyMap()), codec.parse("# comment\n"))
    }

    @Test
    fun roundTripsNestedTablesArraysAndPrimitives() {
        val multilinePrompt = "Line 1 with \"quotes\"\nLine 2 with \\slash\\\nLine 3"
        val input =
            buildJsonObject {
                put("schema_version", 1L)
                put("title", "Flare \"quoted\"")
                put("prompt", multilinePrompt)
                put("enabled", true)
                put("disabled", false)
                put("count", 42L)
                put("ratio", 3.25)
                putJsonArray("tags") {
                    add("alpha")
                    add("beta")
                }
                putJsonArray("numbers") {
                    add(1L)
                    add(2L)
                    add(3L)
                }
                putJsonObject("nested") {
                    put("flag", false)
                    putJsonObject("deep") {
                        put("value", "ok")
                    }
                }
                putJsonArray("items") {
                    add(
                        buildJsonObject {
                            put("id", "first")
                            put("weight", 10L)
                        },
                    )
                    add(
                        buildJsonObject {
                            put("id", "second")
                            put("weight", 20L)
                        },
                    )
                }
            }

        val encoded = codec.encode(input)
        val decoded = codec.parse(encoded)

        assertEquals(input, decoded)

        val title = decoded.getValue("title").jsonPrimitive
        assertTrue(title.isString)
        assertEquals("Flare \"quoted\"", title.content)

        val prompt = decoded.getValue("prompt").jsonPrimitive
        assertTrue(prompt.isString)
        assertEquals(multilinePrompt, prompt.content)

        val enabled = decoded.getValue("enabled").jsonPrimitive
        assertFalse(enabled.isString)
        assertEquals(true, enabled.booleanOrNull)

        val disabled = decoded.getValue("disabled").jsonPrimitive
        assertFalse(disabled.isString)
        assertEquals(false, disabled.booleanOrNull)

        val count = decoded.getValue("count").jsonPrimitive
        assertFalse(count.isString)
        assertEquals(42L, count.longOrNull)

        val ratio = decoded.getValue("ratio").jsonPrimitive
        assertFalse(ratio.isString)
        assertEquals(3.25, ratio.doubleOrNull)

        val items = decoded.getValue("items").jsonArray
        assertEquals(2, items.size)
        assertEquals(
            "first",
            items[0]
                .jsonObject
                .getValue("id")
                .jsonPrimitive
                .content,
        )
        assertEquals(
            20L,
            items[1]
                .jsonObject
                .getValue("weight")
                .jsonPrimitive
                .longOrNull,
        )
    }

    @Test
    fun preservesLiteralKeysContainingDotsColonsAndAtSigns() {
        val input =
            buildJsonObject {
                put("schema_version", 1L)
                putJsonObject("accounts") {
                    putJsonObject("alice@example.com") {
                        put("enabled", true)
                    }
                }
                putJsonObject("plugins") {
                    putJsonObject("dev.plugin.foo") {
                        put("version", "1.0.0")
                    }
                }
                putJsonObject("layouts") {
                    put("common.home:alice@example.com", "compact")
                }
            }

        val encoded = codec.encode(input)
        val decoded = codec.parse(encoded)

        assertEquals(input, decoded)
        assertEquals(
            setOf("alice@example.com"),
            decoded.getValue("accounts").jsonObject.keys,
        )
        assertEquals(
            setOf("dev.plugin.foo"),
            decoded.getValue("plugins").jsonObject.keys,
        )
        assertEquals(
            setOf("common.home:alice@example.com"),
            decoded.getValue("layouts").jsonObject.keys,
        )
    }

    @Test
    fun handlesUtf8BomAndWindowsCrlfLineEndings() {
        val text = "\uFEFFschema_version = 1\r\n[app]\r\nlanguage = \"zh-CN\"\r\n"
        val decoded = codec.parse(text)

        assertEquals(
            buildJsonObject {
                put("schema_version", 1L)
                putJsonObject("app") {
                    put("language", "zh-CN")
                }
            },
            decoded,
        )
    }

    @Test
    fun omitsJsonNullEntriesAndSkipsNullArrayElements() {
        val input =
            buildJsonObject {
                put("keep", "ok")
                put("drop", JsonNull)
                putJsonArray("arr") {
                    add("a")
                    add(JsonNull)
                    add("b")
                }
            }

        val encoded = codec.encode(input)
        val decoded = codec.parse(encoded)

        assertEquals(
            buildJsonObject {
                put("schema_version", 1L)
                put("keep", "ok")
                putJsonArray("arr") {
                    add("a")
                    add("b")
                }
            },
            decoded,
        )
        assertFalse("drop" in decoded)
        assertEquals(
            JsonArray(listOf(JsonPrimitive("a"), JsonPrimitive("b"))),
            decoded.getValue("arr"),
        )
    }

    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun guardsOutOfRangeLongNumbersAsStrings() {
        val hugeNumber = "18446744073709551615"
        val input =
            buildJsonObject {
                put("big", JsonUnquotedLiteral(hugeNumber))
            }

        val encoded = codec.encode(input)
        val decoded = codec.parse(encoded)

        val big = decoded.getValue("big").jsonPrimitive
        assertTrue(big.isString)
        assertEquals(hugeNumber, big.content)
    }

    @Test
    fun preservesSchemaVersionWhenGreaterThanOneAndDefaultsToOne() {
        val withoutVersion =
            buildJsonObject {
                put("name", "flare")
            }
        val decodedDefault = codec.parse(codec.encode(withoutVersion))
        assertEquals(1L, decodedDefault.getValue("schema_version").jsonPrimitive.longOrNull)
        assertFalse(decodedDefault.getValue("schema_version").jsonPrimitive.isString)

        val withHigherVersion =
            buildJsonObject {
                put("schema_version", 3L)
                put("name", "flare")
            }
        val decodedHigher = codec.parse(codec.encode(withHigherVersion))
        assertEquals(3L, decodedHigher.getValue("schema_version").jsonPrimitive.longOrNull)
        assertFalse(decodedHigher.getValue("schema_version").jsonPrimitive.isString)
    }

    @Test
    fun preservesTomlDateTimeLiteralsAsStrings() {
        val decoded = codec.parse("updated = 2026-12-26T22:00:00Z\n")

        val updated = decoded.getValue("updated").jsonPrimitive
        assertTrue(updated.isString)
        assertEquals("2026-12-26T22:00:00Z", updated.content)
    }

    @Test
    fun parsesNonFiniteFloatsAsStringsAndRoundTripsSymmetrically() {
        val decoded = codec.parse("schema_version = 1\na = nan\nb = inf\nc = -inf\n")

        assertEquals(JsonPrimitive("nan"), decoded.getValue("a"))
        assertTrue(decoded.getValue("a").jsonPrimitive.isString)
        assertEquals(JsonPrimitive("inf"), decoded.getValue("b"))
        assertTrue(decoded.getValue("b").jsonPrimitive.isString)
        assertEquals(JsonPrimitive("-inf"), decoded.getValue("c"))
        assertTrue(decoded.getValue("c").jsonPrimitive.isString)

        val reencoded = codec.encode(decoded)
        val roundTripped = codec.parse(reencoded)
        assertEquals(decoded, roundTripped)
    }

    @Test
    fun encodesRootAndNestedNonTableEntriesBeforeTablesRegardlessOfInsertionOrder() {
        val input =
            buildJsonObject {
                putJsonObject("app") {
                    putJsonObject("sub") {
                        put("enabled", true)
                    }
                    put("language", "ja")
                }
                putJsonArray("migrated_legacy_files") {
                    add("app_settings.pb")
                    add("proxy_settings.pb")
                }
                put("flag", true)
            }

        val encoded = codec.encode(input)
        val decoded = codec.parse(encoded)

        assertEquals(
            buildJsonObject {
                put("schema_version", 1L)
                putJsonArray("migrated_legacy_files") {
                    add("app_settings.pb")
                    add("proxy_settings.pb")
                }
                put("flag", true)
                putJsonObject("app") {
                    put("language", "ja")
                    putJsonObject("sub") {
                        put("enabled", true)
                    }
                }
            },
            decoded,
        )
    }

    @Test
    fun throwsTomlParseExceptionOnMalformedSyntax() {
        assertFailsWith<TomlParseException> { codec.parse("[unclosed") }
        assertFailsWith<TomlParseException> { codec.parse("key = \"unterminated") }
        assertFailsWith<TomlParseException> { codec.parse("= missing_key") }
    }
}

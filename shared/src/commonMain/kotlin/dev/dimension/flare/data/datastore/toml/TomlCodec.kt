package dev.dimension.flare.data.datastore.toml

import dev.eav.tomlkt.Toml
import dev.eav.tomlkt.TomlArray
import dev.eav.tomlkt.TomlElement
import dev.eav.tomlkt.TomlLiteral
import dev.eav.tomlkt.TomlNull
import dev.eav.tomlkt.TomlTable
import dev.eav.tomlkt.toBoolean
import dev.eav.tomlkt.toDoubleOrNull
import dev.eav.tomlkt.toLongOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

internal class TomlParseException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

internal interface TomlCodec {
    @Throws(TomlParseException::class)
    fun parse(text: String): JsonObject

    fun encode(root: JsonObject): String
}

internal object DefaultTomlCodec : TomlCodec {
    private const val UTF8_BOM = "\uFEFF"
    private const val SCHEMA_VERSION_KEY = "schema_version"
    private const val DEFAULT_SCHEMA_VERSION = 1L

    private val toml =
        Toml {
            explicitNulls = false
        }

    @Throws(TomlParseException::class)
    override fun parse(text: String): JsonObject {
        val withoutBom = text.removePrefix(UTF8_BOM)
        if (withoutBom.isBlankOrCommentOnly()) {
            return JsonObject(emptyMap())
        }
        return try {
            toml.parseToTomlTable(withoutBom).toJsonObject()
        } catch (e: Exception) {
            throw TomlParseException(e.message ?: "Failed to parse TOML", e)
        }
    }

    override fun encode(root: JsonObject): String {
        val table = root.toRootTomlTable()
        return toml.encodeToString(TomlTable.serializer(), table)
    }

    private fun String.isBlankOrCommentOnly(): Boolean =
        lineSequence().all { line ->
            val trimmed = line.trimStart()
            trimmed.isEmpty() || trimmed.startsWith('#')
        }

    private fun TomlTable.toJsonObject(): JsonObject = JsonObject(mapValues { (_, value) -> value.toJsonElement() })

    private fun TomlElement.toJsonElement(): JsonElement =
        when (this) {
            is TomlTable -> {
                toJsonObject()
            }

            is TomlArray -> {
                JsonArray(map { it.toJsonElement() })
            }

            is TomlLiteral -> {
                toJsonPrimitive()
            }

            TomlNull -> {
                JsonNull
            }
        }

    private fun TomlLiteral.toJsonPrimitive(): JsonPrimitive =
        when (type) {
            TomlLiteral.Type.String -> JsonPrimitive(content)

            TomlLiteral.Type.Boolean -> JsonPrimitive(toBoolean())

            TomlLiteral.Type.Integer -> toLongOrNull()?.let(::JsonPrimitive) ?: JsonPrimitive(content)

            TomlLiteral.Type.Float -> toDoubleOrNull()?.takeIf(Double::isFinite)?.let(::JsonPrimitive) ?: JsonPrimitive(content)

            TomlLiteral.Type.LocalDateTime,
            TomlLiteral.Type.OffsetDateTime,
            TomlLiteral.Type.LocalDate,
            TomlLiteral.Type.LocalTime,
            -> JsonPrimitive(content)
        }

    private fun JsonObject.toRootTomlTable(): TomlTable {
        val existingVersion =
            (this[SCHEMA_VERSION_KEY] as? JsonPrimitive)
                ?.takeIf { !it.isString }
                ?.longOrNull
        val schemaVersion =
            if (existingVersion != null && existingVersion > DEFAULT_SCHEMA_VERSION) {
                existingVersion
            } else {
                DEFAULT_SCHEMA_VERSION
            }
        val source = this
        val content =
            buildMap<String, TomlElement>(source.size + 1) {
                put(SCHEMA_VERSION_KEY, TomlLiteral(schemaVersion))
                val deferredTables = ArrayList<Pair<String, TomlElement>>()
                for ((key, value) in source.entries) {
                    if (key == SCHEMA_VERSION_KEY) continue
                    val element = value.toTomlElementOrNull() ?: continue
                    if (element.isTableHeaderEntry()) {
                        deferredTables += key to element
                    } else {
                        put(key, element)
                    }
                }
                for ((key, element) in deferredTables) {
                    put(key, element)
                }
            }
        return TomlTable(content)
    }

    private fun JsonObject.toTomlTable(): TomlTable {
        val source = this
        val content =
            buildMap<String, TomlElement>(source.size) {
                val deferredTables = ArrayList<Pair<String, TomlElement>>()
                for ((key, value) in source.entries) {
                    val element = value.toTomlElementOrNull() ?: continue
                    if (element.isTableHeaderEntry()) {
                        deferredTables += key to element
                    } else {
                        put(key, element)
                    }
                }
                for ((key, element) in deferredTables) {
                    put(key, element)
                }
            }
        return TomlTable(content)
    }

    private fun TomlElement.isTableHeaderEntry(): Boolean =
        when (this) {
            is TomlTable -> true
            is TomlArray -> isNotEmpty() && all { it is TomlTable }
            else -> false
        }

    private fun JsonElement.toTomlElementOrNull(): TomlElement? =
        when (this) {
            JsonNull -> null
            is JsonObject -> toTomlTable()
            is JsonArray -> TomlArray(mapNotNull { it.toTomlElementOrNull() })
            is JsonPrimitive -> toTomlLiteral()
        }

    private fun JsonPrimitive.toTomlLiteral(): TomlLiteral {
        if (isString) return TomlLiteral(content)
        booleanOrNull?.let { return TomlLiteral(it) }
        if (content.isIntegerLiteral()) {
            return longOrNull?.let(::TomlLiteral) ?: TomlLiteral(content)
        }
        val doubleValue = doubleOrNull
        return if (doubleValue != null && doubleValue.isFinite()) {
            TomlLiteral(doubleValue)
        } else {
            TomlLiteral(content)
        }
    }

    private fun String.isIntegerLiteral(): Boolean {
        if (isEmpty()) return false
        val start = if (this[0] == '-' || this[0] == '+') 1 else 0
        if (start == length) return false
        for (i in start until length) {
            if (this[i] !in '0'..'9') return false
        }
        return true
    }
}

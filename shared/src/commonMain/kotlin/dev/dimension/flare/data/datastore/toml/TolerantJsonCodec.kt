package dev.dimension.flare.data.datastore.toml

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PolymorphicKind
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

@OptIn(ExperimentalSerializationApi::class)
internal object TolerantJsonCodec {
    val json: Json =
        Json {
            ignoreUnknownKeys = true
            isLenient = false
            coerceInputValues = true
            encodeDefaults = false
            explicitNulls = false
        }

    fun <T> decodeTolerant(
        serializer: KSerializer<T>,
        element: JsonElement?,
        defaultValue: () -> T,
    ): T {
        if (element == null || element is JsonNull) {
            return defaultValue()
        }
        return when (val sanitized = sanitize(serializer.descriptor, element)) {
            Sanitized.Invalid -> defaultValue()
            is Sanitized.Valid -> runCatching { json.decodeFromJsonElement(serializer, sanitized.element) }.getOrElse { defaultValue() }
        }
    }

    fun <T> encodeSparse(
        serializer: KSerializer<T>,
        value: T,
    ): JsonObject = json.encodeToJsonElement(serializer, value).jsonObject

    fun mergePreservingUnknownKeys(
        existing: JsonElement?,
        encoded: JsonObject,
        descriptor: SerialDescriptor,
    ): JsonObject {
        val resolvedDescriptor = descriptor.unwrapInline()
        return when (resolvedDescriptor.kind) {
            StructureKind.MAP -> {
                encoded
            }

            PolymorphicKind.SEALED -> {
                val existingObject = existing as? JsonObject ?: return encoded
                val discriminator = json.configuration.classDiscriminator
                val existingType = (existingObject[discriminator] as? JsonPrimitive)?.takeIf { it.isString }?.content
                val encodedType = (encoded[discriminator] as? JsonPrimitive)?.takeIf { it.isString }?.content
                if (existingType != null && existingType == encodedType) {
                    val subtypeDescriptor = findSealedSubtypeDescriptor(resolvedDescriptor, encodedType)
                    if (subtypeDescriptor != null) {
                        mergeObject(existingObject, encoded, subtypeDescriptor, preserveKey = discriminator)
                    } else {
                        encoded
                    }
                } else {
                    encoded
                }
            }

            StructureKind.CLASS,
            StructureKind.OBJECT,
            -> {
                mergeObject(existing as? JsonObject, encoded, resolvedDescriptor)
            }

            else -> {
                encoded
            }
        }
    }

    private sealed interface Sanitized {
        data class Valid(
            val element: JsonElement,
        ) : Sanitized

        data object Invalid : Sanitized
    }

    private fun sanitize(
        descriptor: SerialDescriptor,
        element: JsonElement,
    ): Sanitized {
        if (element is JsonNull) {
            return if (descriptor.isNullable) Sanitized.Valid(JsonNull) else Sanitized.Invalid
        }
        if (descriptor.isInline) {
            return sanitize(descriptor.getElementDescriptor(0), element)
        }
        return when (descriptor.kind) {
            StructureKind.CLASS,
            StructureKind.OBJECT,
            -> sanitizeObject(descriptor, element)

            PolymorphicKind.SEALED -> sanitizeSealed(descriptor, element)

            StructureKind.LIST -> sanitizeList(descriptor, element)

            StructureKind.MAP -> sanitizeMap(descriptor, element)

            SerialKind.ENUM -> sanitizeEnum(descriptor, element)

            is PrimitiveKind -> sanitizePrimitive(descriptor, element)

            SerialKind.CONTEXTUAL -> Sanitized.Valid(element)

            else -> Sanitized.Invalid
        }
    }

    private fun sanitizeObject(
        descriptor: SerialDescriptor,
        element: JsonElement,
    ): Sanitized {
        if (element !is JsonObject) return Sanitized.Invalid
        val result = element.toMutableMap()
        for (index in 0 until descriptor.elementsCount) {
            val name = descriptor.getElementName(index)
            val childDescriptor = descriptor.getElementDescriptor(index)
            val isOptional = descriptor.isElementOptional(index)
            if (!element.containsKey(name)) {
                if (isOptional || childDescriptor.isNullable) {
                    continue
                }
                return Sanitized.Invalid
            }
            when (val sanitizedChild = sanitize(childDescriptor, element.getValue(name))) {
                is Sanitized.Valid -> {
                    result[name] = sanitizedChild.element
                }

                Sanitized.Invalid -> {
                    when {
                        isOptional -> result.remove(name)
                        childDescriptor.isNullable -> result[name] = JsonNull
                        else -> return Sanitized.Invalid
                    }
                }
            }
        }
        return Sanitized.Valid(JsonObject(result))
    }

    private fun sanitizeSealed(
        descriptor: SerialDescriptor,
        element: JsonElement,
    ): Sanitized {
        if (element !is JsonObject) return Sanitized.Invalid
        val discriminator = json.configuration.classDiscriminator
        val typePrimitive = (element[discriminator] as? JsonPrimitive)?.takeIf { it.isString } ?: return Sanitized.Invalid
        val subtypeDescriptor = findSealedSubtypeDescriptor(descriptor, typePrimitive.content) ?: return Sanitized.Invalid
        return sanitize(subtypeDescriptor, element)
    }

    private fun sanitizeList(
        descriptor: SerialDescriptor,
        element: JsonElement,
    ): Sanitized {
        if (element !is JsonArray) return Sanitized.Invalid
        val itemDescriptor = descriptor.getElementDescriptor(0)
        val validItems =
            buildList(element.size) {
                for (item in element) {
                    val sanitizedItem = sanitize(itemDescriptor, item)
                    if (sanitizedItem is Sanitized.Valid) {
                        add(sanitizedItem.element)
                    }
                }
            }
        return Sanitized.Valid(JsonArray(validItems))
    }

    private fun sanitizeMap(
        descriptor: SerialDescriptor,
        element: JsonElement,
    ): Sanitized {
        if (element !is JsonObject) return Sanitized.Invalid
        val keyDescriptor = descriptor.getElementDescriptor(0)
        val valueDescriptor = descriptor.getElementDescriptor(1)
        val validEntries = linkedMapOf<String, JsonElement>()
        for ((key, value) in element) {
            if (!isValidMapKey(keyDescriptor, key)) continue
            val sanitizedValue = sanitize(valueDescriptor, value)
            if (sanitizedValue is Sanitized.Valid) {
                validEntries[key] = sanitizedValue.element
            }
        }
        return Sanitized.Valid(JsonObject(validEntries))
    }

    private fun sanitizeEnum(
        descriptor: SerialDescriptor,
        element: JsonElement,
    ): Sanitized {
        val primitive = element as? JsonPrimitive ?: return Sanitized.Invalid
        if (!primitive.isString) return Sanitized.Invalid
        return if (descriptor.hasEnumEntry(primitive.content)) {
            Sanitized.Valid(primitive)
        } else {
            Sanitized.Invalid
        }
    }

    private fun sanitizePrimitive(
        descriptor: SerialDescriptor,
        element: JsonElement,
    ): Sanitized {
        val primitive = element as? JsonPrimitive ?: return Sanitized.Invalid
        val valid =
            when (descriptor.kind) {
                PrimitiveKind.BOOLEAN -> !primitive.isString && primitive.booleanOrNull != null
                PrimitiveKind.BYTE -> !primitive.isString && primitive.intOrNull?.let { it in Byte.MIN_VALUE..Byte.MAX_VALUE } == true
                PrimitiveKind.SHORT -> !primitive.isString && primitive.intOrNull?.let { it in Short.MIN_VALUE..Short.MAX_VALUE } == true
                PrimitiveKind.INT -> !primitive.isString && primitive.intOrNull != null
                PrimitiveKind.LONG -> !primitive.isString && primitive.longOrNull != null
                PrimitiveKind.FLOAT -> !primitive.isString && primitive.floatOrNull?.isFinite() == true
                PrimitiveKind.DOUBLE -> !primitive.isString && primitive.doubleOrNull?.isFinite() == true
                PrimitiveKind.CHAR -> primitive.isString && primitive.content.length == 1
                PrimitiveKind.STRING -> primitive.isString
                else -> false
            }
        return if (valid) Sanitized.Valid(primitive) else Sanitized.Invalid
    }

    private fun isValidMapKey(
        descriptor: SerialDescriptor,
        key: String,
    ): Boolean {
        val resolved = descriptor.unwrapInline()
        return when (resolved.kind) {
            PrimitiveKind.STRING -> true
            PrimitiveKind.CHAR -> key.length == 1
            PrimitiveKind.BOOLEAN -> key == "true" || key == "false"
            PrimitiveKind.BYTE -> key.toByteOrNull() != null
            PrimitiveKind.SHORT -> key.toShortOrNull() != null
            PrimitiveKind.INT -> key.toIntOrNull() != null
            PrimitiveKind.LONG -> key.toLongOrNull() != null
            PrimitiveKind.FLOAT -> key.toFloatOrNull()?.isFinite() == true
            PrimitiveKind.DOUBLE -> key.toDoubleOrNull()?.isFinite() == true
            SerialKind.ENUM -> resolved.hasEnumEntry(key)
            else -> true
        }
    }

    private fun mergeObject(
        existing: JsonObject?,
        encoded: JsonObject,
        descriptor: SerialDescriptor,
        preserveKey: String? = null,
    ): JsonObject {
        val knownNames =
            buildSet(descriptor.elementsCount + if (preserveKey != null) 1 else 0) {
                if (preserveKey != null) add(preserveKey)
                for (index in 0 until descriptor.elementsCount) {
                    add(descriptor.getElementName(index))
                }
            }
        val result = linkedMapOf<String, JsonElement>()
        if (existing != null) {
            for ((key, value) in existing) {
                if (key !in knownNames) {
                    result[key] = value
                }
            }
        }
        if (preserveKey != null) {
            encoded[preserveKey]?.let { result[preserveKey] = it }
        }
        for (index in 0 until descriptor.elementsCount) {
            val name = descriptor.getElementName(index)
            val rawChildDescriptor = descriptor.getElementDescriptor(index)
            val childDescriptor = rawChildDescriptor.unwrapInline()
            val isChildNullable = rawChildDescriptor.isNullable || childDescriptor.isNullable
            val existingValue = existing?.get(name)

            if (encoded.containsKey(name)) {
                val encodedValue = encoded.getValue(name)
                result[name] =
                    when {
                        encodedValue is JsonObject &&
                            (
                                childDescriptor.kind == StructureKind.CLASS ||
                                    childDescriptor.kind == StructureKind.OBJECT ||
                                    childDescriptor.kind == PolymorphicKind.SEALED
                            ) -> {
                            mergePreservingUnknownKeys(existingValue, encodedValue, childDescriptor)
                        }

                        else -> {
                            encodedValue
                        }
                    }
            } else if (!isChildNullable && childDescriptor.kind == StructureKind.CLASS && existingValue is JsonObject) {
                val mergedChild = mergePreservingUnknownKeys(existingValue, JsonObject(emptyMap()), childDescriptor)
                if (mergedChild.isNotEmpty()) {
                    result[name] = mergedChild
                }
            }
        }
        return JsonObject(result)
    }

    private fun findSealedSubtypeDescriptor(
        descriptor: SerialDescriptor,
        typeName: String,
    ): SerialDescriptor? {
        if (descriptor.elementsCount < 2) return null
        val subtypes = descriptor.getElementDescriptor(1)
        for (index in 0 until subtypes.elementsCount) {
            val candidate = subtypes.getElementDescriptor(index)
            if (candidate.serialName == typeName) {
                return candidate
            }
        }
        return null
    }

    private fun SerialDescriptor.hasEnumEntry(name: String): Boolean {
        for (index in 0 until elementsCount) {
            if (getElementName(index) == name) return true
        }
        return false
    }

    private fun SerialDescriptor.unwrapInline(): SerialDescriptor {
        var current = this
        while (current.isInline) {
            current = current.getElementDescriptor(0)
        }
        return current
    }
}

package dev.dimension.flare.data.datastore.toml

import dev.dimension.flare.common.JSON
import dev.dimension.flare.common.JSON_WITH_ENCODE_DEFAULT
import dev.dimension.flare.data.datastore.model.AccountSelectionPreferences
import dev.dimension.flare.data.datastore.model.AppSettings
import dev.dimension.flare.data.datastore.model.ComposeConfigData
import dev.dimension.flare.data.datastore.model.HomeTimelinePreferences
import dev.dimension.flare.data.datastore.model.PlatformOAuthPendingData
import dev.dimension.flare.data.model.ProxyMode
import dev.dimension.flare.data.model.ProxyPolicy
import dev.dimension.flare.data.model.ProxySettings
import dev.dimension.flare.data.model.appearance.AppearanceBag
import dev.dimension.flare.data.model.appearance.AppearanceKey
import dev.dimension.flare.data.model.appearance.AppearanceKeys
import dev.dimension.flare.data.model.appearance.AppearancePatch
import dev.dimension.flare.data.model.appearance.toBag
import dev.dimension.flare.data.model.appearance.toPatch
import dev.dimension.flare.data.model.tab.TabSettingsV2
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

internal interface SectionCodec<T> {
    val sectionKey: String

    fun decode(section: JsonElement?): T

    fun encodeAndMerge(
        existing: JsonElement?,
        value: T,
    ): JsonObject
}

internal class StandardSectionCodec<T>(
    override val sectionKey: String,
    private val serializer: KSerializer<T>,
    private val defaultValue: () -> T,
) : SectionCodec<T> {
    override fun decode(section: JsonElement?): T = TolerantJsonCodec.decodeTolerant(serializer, section, defaultValue)

    override fun encodeAndMerge(
        existing: JsonElement?,
        value: T,
    ): JsonObject {
        val encoded = TolerantJsonCodec.encodeSparse(serializer, value)
        return TolerantJsonCodec.mergePreservingUnknownKeys(existing, encoded, serializer.descriptor)
    }
}

internal object StateSectionCodecs {
    val homeTimeline: SectionCodec<HomeTimelinePreferences> =
        StandardSectionCodec("home_timeline", HomeTimelinePreferences.serializer()) {
            HomeTimelinePreferences()
        }

    val notification: SectionCodec<AccountSelectionPreferences> =
        StandardSectionCodec("notification", AccountSelectionPreferences.serializer()) {
            AccountSelectionPreferences()
        }

    val discover: SectionCodec<AccountSelectionPreferences> =
        StandardSectionCodec("discover", AccountSelectionPreferences.serializer()) {
            AccountSelectionPreferences()
        }

    val compose: SectionCodec<ComposeConfigData> =
        StandardSectionCodec("compose", ComposeConfigData.serializer()) {
            ComposeConfigData()
        }

    val oauthPending: SectionCodec<PlatformOAuthPendingData> =
        StandardSectionCodec("oauth_pending", PlatformOAuthPendingData.serializer()) {
            PlatformOAuthPendingData()
        }
}

internal object AppSettingsSectionCodec : SectionCodec<AppSettings> {
    private const val AI_CONFIG_KEY = "aiConfig"
    private val DEPRECATED_AI_CONFIG_KEYS = setOf("translation", "preTranslation")
    private val delegate = StandardSectionCodec("app", AppSettings.serializer()) { AppSettings() }

    override val sectionKey: String = delegate.sectionKey

    override fun decode(section: JsonElement?): AppSettings = delegate.decode(section)

    override fun encodeAndMerge(
        existing: JsonElement?,
        value: AppSettings,
    ): JsonObject = delegate.encodeAndMerge(existing, value).stripDeprecatedAiConfigTombstones()

    private fun JsonObject.stripDeprecatedAiConfigTombstones(): JsonObject {
        val aiConfig = this[AI_CONFIG_KEY] as? JsonObject ?: return this
        val cleanedAiConfig = aiConfig.filterKeys { it !in DEPRECATED_AI_CONFIG_KEYS }
        if (cleanedAiConfig.size == aiConfig.size) return this
        val updated = toMutableMap()
        if (cleanedAiConfig.isEmpty()) {
            updated.remove(AI_CONFIG_KEY)
        } else {
            updated[AI_CONFIG_KEY] = JsonObject(cleanedAiConfig)
        }
        return JsonObject(updated)
    }
}

internal object AppearanceSectionCodec : SectionCodec<AppearanceBag> {
    override val sectionKey: String = "appearance"

    private val splitKeys: Map<String, Pair<String, String>> =
        AppearanceKeys.all.associate { key -> key.id to key.splitId() }

    private val knownByNamespace: Map<String, Map<String, AppearanceKey<*>>> =
        buildMap<String, MutableMap<String, AppearanceKey<*>>> {
            for (key in AppearanceKeys.all) {
                val (namespace, name) = splitKeys.getValue(key.id)
                getOrPut(namespace) { linkedMapOf() }[name] = key
            }
        }

    private val knownFlatIds: Set<String> = splitKeys.keys

    override fun decode(section: JsonElement?): AppearanceBag {
        val root = section as? JsonObject ?: return AppearancePatch.EMPTY.toBag()
        var patch = AppearancePatch.EMPTY
        for (key in AppearanceKeys.all) {
            val (namespace, name) = splitKeys.getValue(key.id)
            val raw = (root[namespace] as? JsonObject)?.get(name) ?: root[key.id]
            if (raw == null || raw is JsonNull) continue
            if (key == AppearanceKeys.ColorSeed) {
                decodeColorSeed(raw)?.let { colorSeed ->
                    patch = patch.set(AppearanceKeys.ColorSeed, colorSeed)
                }
            } else {
                var fellBack = false

                @Suppress("UNCHECKED_CAST")
                val typedKey = key as AppearanceKey<Any>
                val decoded =
                    TolerantJsonCodec.decodeTolerant(typedKey.serializer, raw) {
                        fellBack = true
                        typedKey.default
                    }
                if (!fellBack) {
                    patch = patch.set(typedKey, decoded)
                }
            }
        }
        return patch.toBag()
    }

    override fun encodeAndMerge(
        existing: JsonElement?,
        value: AppearanceBag,
    ): JsonObject {
        val existingObj = existing as? JsonObject
        val encodedByNamespace = linkedMapOf<String, MutableMap<String, JsonElement>>()
        for ((id, entryValue) in value.toPatch().explicitEntries) {
            val key = AppearanceKeys[id] ?: continue
            val (namespace, name) = splitKeys.getValue(id)
            val encodedValue = encodeEntry(key, entryValue)
            encodedByNamespace.getOrPut(namespace) { linkedMapOf() }[name] = encodedValue
        }

        val result = linkedMapOf<String, JsonElement>()
        if (existingObj != null) {
            for ((topKey, topValue) in existingObj) {
                if (topKey !in knownFlatIds && topKey !in knownByNamespace) {
                    result[topKey] = topValue
                }
            }
        }
        for ((namespace, knownEntries) in knownByNamespace) {
            val existingNs = existingObj?.get(namespace) as? JsonObject
            val encodedNs = encodedByNamespace[namespace]
            val mergedNs = linkedMapOf<String, JsonElement>()
            if (existingNs != null) {
                for ((childKey, childValue) in existingNs) {
                    if (childKey !in knownEntries) {
                        mergedNs[childKey] = childValue
                    }
                }
            }
            if (encodedNs != null) {
                for ((childKey, encodedValue) in encodedNs) {
                    val key = knownEntries.getValue(childKey)
                    val existingChild = existingNs?.get(childKey)
                    mergedNs[childKey] =
                        if (encodedValue is JsonObject && existingChild is JsonObject) {
                            TolerantJsonCodec.mergePreservingUnknownKeys(existingChild, encodedValue, key.serializer.descriptor)
                        } else {
                            encodedValue
                        }
                }
            }
            if (mergedNs.isNotEmpty()) {
                result[namespace] = JsonObject(mergedNs)
            }
        }
        return JsonObject(result)
    }

    private fun encodeEntry(
        key: AppearanceKey<*>,
        value: Any,
    ): JsonElement =
        if (key == AppearanceKeys.ColorSeed) {
            val colorSeed = value as ULong
            JsonPrimitive("0x${colorSeed.toString(16).uppercase().padStart(16, '0')}")
        } else {
            @Suppress("UNCHECKED_CAST")
            JSON_WITH_ENCODE_DEFAULT.encodeToJsonElement(key.serializer as KSerializer<Any>, value)
        }

    private fun decodeColorSeed(raw: JsonElement): ULong? {
        val primitive = raw as? JsonPrimitive ?: return null
        if (!primitive.isString) {
            return primitive.longOrNull?.takeIf { it >= 0L }?.toULong()
        }
        val trimmed = primitive.content.trim()
        if (trimmed.isEmpty()) return null
        return when {
            trimmed.startsWith("0x", ignoreCase = true) -> {
                trimmed.substring(2).parseUnsignedHexOrNull()
            }

            trimmed.startsWith("#") -> {
                trimmed.substring(1).parseUnsignedHexOrNull()
            }

            trimmed.all { it in '0'..'9' } -> {
                trimmed.toULongOrNull(10)
            }

            else -> {
                null
            }
        }
    }

    private fun String.parseUnsignedHexOrNull(): ULong? {
        if (isEmpty() || !all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
        return toULongOrNull(16)
    }

    private fun AppearanceKey<*>.splitId(): Pair<String, String> {
        val dotIndex = id.indexOf('.')
        require(dotIndex > 0 && dotIndex < id.lastIndex) { "Invalid appearance key id: $id" }
        return id.substring(0, dotIndex) to id.substring(dotIndex + 1)
    }
}

internal object TabSettingsSectionCodec : SectionCodec<TabSettingsV2> {
    override val sectionKey: String = "tabs"

    private const val HOME_SLOTS_KEY = "homeSlots"
    private const val CONTENT_KEY = "content"
    private const val TYPE_KEY = "type"
    private const val SOURCE_TYPE = "source"
    private const val GROUP_TYPE = "group"
    private const val TARGET_KEY = "target"
    private const val DATA_KEY = "data"
    private const val CHILDREN_KEY = "children"
    private const val PRESENTATION_KEY = "presentation"
    private const val APPEARANCE_OVERRIDE_KEY = "appearanceOverride"
    private const val SCHEMA_VERSION_KEY = "schemaVersion"
    private const val ENTRIES_KEY = "entries"

    override fun decode(section: JsonElement?): TabSettingsV2 {
        val root = section as? JsonObject ?: return TabSettingsV2()
        val slots = root[HOME_SLOTS_KEY] as? JsonArray
        val normalized =
            if (slots != null) {
                JsonObject(root + (HOME_SLOTS_KEY to JsonArray(slots.map(::decodeSlotFromToml))))
            } else {
                root
            }
        return TolerantJsonCodec.decodeTolerant(TabSettingsV2.serializer(), normalized, ::TabSettingsV2)
    }

    override fun encodeAndMerge(
        existing: JsonElement?,
        value: TabSettingsV2,
    ): JsonObject {
        val encoded = TolerantJsonCodec.encodeSparse(TabSettingsV2.serializer(), value)
        val slots = encoded[HOME_SLOTS_KEY] as? JsonArray
        val transformed =
            if (slots != null) {
                JsonObject(
                    encoded + (
                        HOME_SLOTS_KEY to
                            JsonArray(
                                slots.map { item ->
                                    if (item is JsonObject) encodeSlotForToml(item) else item
                                },
                            )
                    ),
                )
            } else {
                encoded
            }
        return TolerantJsonCodec.mergePreservingUnknownKeys(existing, transformed, TabSettingsV2.serializer().descriptor)
    }

    private fun encodeSlotForToml(slot: JsonObject): JsonObject {
        val result = slot.toMutableMap()
        val content = slot[CONTENT_KEY] as? JsonObject
        if (content != null) {
            result[CONTENT_KEY] = encodeContentForToml(content)
        }
        val presentation = slot[PRESENTATION_KEY] as? JsonObject
        if (presentation != null && presentation.containsKey(APPEARANCE_OVERRIDE_KEY)) {
            val encodedPresentation = encodePresentationForToml(presentation)
            if (encodedPresentation.isEmpty()) {
                result.remove(PRESENTATION_KEY)
            } else {
                result[PRESENTATION_KEY] = encodedPresentation
            }
        }
        return JsonObject(result)
    }

    private fun encodeContentForToml(content: JsonObject): JsonObject =
        when ((content[TYPE_KEY] as? JsonPrimitive)?.takeIf { it.isString }?.content) {
            SOURCE_TYPE -> {
                val target = content[TARGET_KEY] as? JsonObject ?: return content
                val dataPrimitive = (target[DATA_KEY] as? JsonPrimitive)?.takeIf { it.isString } ?: return content
                val rawData = dataPrimitive.content
                if (!rawData.trimStart().startsWith("{")) return content
                val parsedData = runCatching { JSON.parseToJsonElement(rawData) as? JsonObject }.getOrNull() ?: return content
                JsonObject(content + (TARGET_KEY to JsonObject(target + (DATA_KEY to parsedData))))
            }

            GROUP_TYPE -> {
                val children = content[CHILDREN_KEY] as? JsonArray ?: return content
                val transformedChildren =
                    children.map { child ->
                        if (child is JsonObject) encodeSlotForToml(child) else child
                    }
                JsonObject(content + (CHILDREN_KEY to JsonArray(transformedChildren)))
            }

            else -> {
                content
            }
        }

    private fun encodePresentationForToml(presentation: JsonObject): JsonObject {
        val overrideElement = presentation[APPEARANCE_OVERRIDE_KEY] ?: return presentation
        val bag =
            runCatching {
                TolerantJsonCodec.json.decodeFromJsonElement(AppearanceBag.serializer(), overrideElement)
            }.getOrNull()
        val encodedOverride = bag?.let { AppearanceSectionCodec.encodeAndMerge(existing = null, value = it) }
        val result = presentation.toMutableMap()
        if (encodedOverride == null || encodedOverride.isEmpty()) {
            result.remove(APPEARANCE_OVERRIDE_KEY)
        } else {
            result[APPEARANCE_OVERRIDE_KEY] = encodedOverride
        }
        return JsonObject(result)
    }

    private fun decodeSlotFromToml(element: JsonElement): JsonElement {
        if (element !is JsonObject) return element
        val result = element.toMutableMap()
        val content = element[CONTENT_KEY] as? JsonObject
        if (content != null) {
            result[CONTENT_KEY] = decodeContentFromToml(content)
        }
        val presentation = element[PRESENTATION_KEY] as? JsonObject
        if (presentation != null) {
            val overrideObj = presentation[APPEARANCE_OVERRIDE_KEY] as? JsonObject
            if (overrideObj != null && !isLegacyHexAppearanceBag(overrideObj)) {
                val bag = AppearanceSectionCodec.decode(overrideObj)
                val updatedPresentation = presentation.toMutableMap()
                if (bag.entries.isEmpty()) {
                    updatedPresentation.remove(APPEARANCE_OVERRIDE_KEY)
                } else {
                    updatedPresentation[APPEARANCE_OVERRIDE_KEY] =
                        TolerantJsonCodec.json.encodeToJsonElement(AppearanceBag.serializer(), bag)
                }
                result[PRESENTATION_KEY] = JsonObject(updatedPresentation)
            }
        }
        return JsonObject(result)
    }

    private fun decodeContentFromToml(content: JsonObject): JsonObject =
        when ((content[TYPE_KEY] as? JsonPrimitive)?.takeIf { it.isString }?.content) {
            SOURCE_TYPE -> {
                val target = content[TARGET_KEY] as? JsonObject ?: return content
                val dataObj = target[DATA_KEY] as? JsonObject ?: return content
                val canonical = JSON.encodeToString(JsonObject.serializer(), dataObj)
                JsonObject(content + (TARGET_KEY to JsonObject(target + (DATA_KEY to JsonPrimitive(canonical)))))
            }

            GROUP_TYPE -> {
                val children = content[CHILDREN_KEY] as? JsonArray ?: return content
                JsonObject(content + (CHILDREN_KEY to JsonArray(children.map(::decodeSlotFromToml))))
            }

            else -> {
                content
            }
        }

    private fun isLegacyHexAppearanceBag(obj: JsonObject): Boolean {
        val hasSchemaVersion = obj.containsKey(SCHEMA_VERSION_KEY)
        val entries = obj[ENTRIES_KEY] as? JsonObject
        if (!hasSchemaVersion && entries == null) return false
        if (obj.keys.any { it != SCHEMA_VERSION_KEY && it != ENTRIES_KEY }) return false
        val schemaVersionValid = !hasSchemaVersion || obj[SCHEMA_VERSION_KEY] is JsonPrimitive
        val entriesValid = entries == null || entries.values.all { it is JsonPrimitive && it.isString }
        return schemaVersionValid && entriesValid
    }
}

internal object ProxySettingsSectionCodec : SectionCodec<ProxySettings> {
    private val delegate = StandardSectionCodec("proxy", ProxySettings.serializer()) { ProxySettings() }

    override val sectionKey: String = delegate.sectionKey

    override fun decode(section: JsonElement?): ProxySettings {
        val raw = delegate.decode(section)
        val validProfiles = raw.profiles.filter { profile -> runCatching { profile.validate() }.isSuccess }
        val validIds = validProfiles.mapTo(mutableSetOf()) { it.id }

        val normalizedGlobal =
            when {
                raw.global.mode == ProxyMode.INHERIT -> ProxyPolicy(ProxyMode.SYSTEM)
                raw.global.mode == ProxyMode.PROXY && raw.global.proxyId !in validIds -> ProxyPolicy(ProxyMode.SYSTEM)
                raw.global.mode != ProxyMode.PROXY && raw.global.proxyId != null -> raw.global.copy(proxyId = null)
                else -> raw.global
            }

        val normalizedAccounts =
            buildMap<String, ProxyPolicy> {
                for ((account, policy) in raw.accounts) {
                    val normalizedPolicy =
                        when {
                            policy.mode == ProxyMode.SYSTEM -> ProxyPolicy(ProxyMode.INHERIT)
                            policy.mode == ProxyMode.PROXY && policy.proxyId !in validIds -> ProxyPolicy(ProxyMode.INHERIT)
                            policy.mode != ProxyMode.PROXY && policy.proxyId != null -> policy.copy(proxyId = null)
                            else -> policy
                        }
                    put(account, normalizedPolicy)
                }
            }

        return raw.copy(
            profiles = validProfiles,
            global = normalizedGlobal,
            accounts = normalizedAccounts,
        )
    }

    override fun encodeAndMerge(
        existing: JsonElement?,
        value: ProxySettings,
    ): JsonObject {
        val merged = delegate.encodeAndMerge(existing, value)
        val globalObj = merged["global"] as? JsonObject
        return if (globalObj != null && !globalObj.containsKey("mode")) {
            JsonObject(
                merged + (
                    "global" to JsonObject(globalObj + ("mode" to JsonPrimitive(value.global.mode.name)))
                ),
            )
        } else {
            merged
        }
    }
}

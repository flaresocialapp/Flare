package dev.dimension.flare.data.datastore

import androidx.datastore.core.DataMigration
import dev.dimension.flare.data.datastore.model.AccountSelectionPreferences
import dev.dimension.flare.data.datastore.model.AppSettings
import dev.dimension.flare.data.datastore.model.ComposeConfigData
import dev.dimension.flare.data.datastore.model.HomeTimelinePreferences
import dev.dimension.flare.data.datastore.model.PlatformOAuthPendingData
import dev.dimension.flare.data.datastore.toml.AppearanceSectionCodec
import dev.dimension.flare.data.datastore.toml.ProxySettingsSectionCodec
import dev.dimension.flare.data.datastore.toml.SectionCodec
import dev.dimension.flare.data.datastore.toml.StandardSectionCodec
import dev.dimension.flare.data.datastore.toml.TabSettingsSectionCodec
import dev.dimension.flare.data.model.AppearanceSettings
import dev.dimension.flare.data.model.ProxySettings
import dev.dimension.flare.data.model.TabSettings
import dev.dimension.flare.data.model.appearance.AppearanceBag
import dev.dimension.flare.data.model.appearance.toBag
import dev.dimension.flare.data.model.appearance.toPatch
import dev.dimension.flare.data.model.tab.TabSettingsV2
import dev.dimension.flare.data.model.tab.toTabSettingsV2
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.protobuf.ProtoBuf

private const val SCHEMA_VERSION_KEY = "schema_version"
private const val DEFAULT_SCHEMA_VERSION = 1L

@OptIn(ExperimentalSerializationApi::class)
internal class SettingsLegacyMigration(
    private val bridge: LegacyDataStoreBridge,
) : DataMigration<TomlDocument> {
    private val appCodec = StandardSectionCodec("app", AppSettings.serializer()) { AppSettings() }

    override suspend fun shouldMigrate(currentData: TomlDocument): Boolean = WATCHED_FILES.any { bridge.exists(it) }

    override suspend fun migrate(currentData: TomlDocument): TomlDocument {
        val merged = currentData.root.toMutableMap()

        if (!merged.hasPopulatedSection(appCodec.sectionKey)) {
            decodeLegacy<AppSettings>(bridge, APP_SETTINGS_FILE)?.let { app ->
                val encoded =
                    appCodec
                        .encodeAndMerge(existing = null, value = app)
                        .stripDeprecatedAiConfigTombstones()
                if (encoded.isNotEmpty()) {
                    merged[appCodec.sectionKey] = encoded
                }
            }
        }

        if (!merged.hasPopulatedSection(AppearanceSectionCodec.sectionKey)) {
            val appearanceBag =
                decodeLegacy<AppearanceBag>(bridge, APPEARANCE_BAG_FILE)
                    ?.takeIf { it.entries.isNotEmpty() }
                    ?: decodeLegacy<AppearanceSettings>(bridge, APPEARANCE_SETTINGS_V1_FILE)
                        ?.toPatch()
                        ?.toBag()
            appearanceBag?.takeIf { it.entries.isNotEmpty() }?.let { bag ->
                merged.putEncoded(AppearanceSectionCodec, bag)
            }
        }

        if (!merged.hasPopulatedSection(TabSettingsSectionCodec.sectionKey)) {
            val tabSettings =
                decodeLegacy<TabSettingsV2>(bridge, TAB_SETTINGS_V2_FILE)
                    ?.takeIf { it.homeSlots.isNotEmpty() }
                    ?: decodeLegacy<TabSettings>(bridge, TAB_SETTINGS_V1_FILE)
                        ?.toTabSettingsV2()
            tabSettings?.takeIf { it.homeSlots.isNotEmpty() }?.let { tabs ->
                merged.putEncoded(TabSettingsSectionCodec, tabs)
            }
        }

        merged.migrateSection(bridge, PROXY_SETTINGS_FILE, ProxySettingsSectionCodec)

        merged.ensureSchemaVersion()
        return TomlDocument(JsonObject(merged))
    }

    override suspend fun cleanUp() {
        for (file in WATCHED_FILES) {
            runCatching { bridge.delete(file) }
        }
    }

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

    private companion object {
        private const val APP_SETTINGS_FILE = "app_settings.pb"
        private const val APPEARANCE_BAG_FILE = "appearance_bag.pb"
        private const val APPEARANCE_SETTINGS_V1_FILE = "appearance_settings.pb"
        private const val TAB_SETTINGS_V2_FILE = "tab_settings_v2.pb"
        private const val TAB_SETTINGS_V1_FILE = "tab_settings.pb"
        private const val PROXY_SETTINGS_FILE = "proxy_settings.pb"
        private const val FLARE_CONFIG_FILE = "flare_config.pb"
        private const val AI_CONFIG_KEY = "aiConfig"
        private val DEPRECATED_AI_CONFIG_KEYS = setOf("translation", "preTranslation")

        private val WATCHED_FILES =
            listOf(
                APP_SETTINGS_FILE,
                APPEARANCE_BAG_FILE,
                APPEARANCE_SETTINGS_V1_FILE,
                TAB_SETTINGS_V2_FILE,
                TAB_SETTINGS_V1_FILE,
                PROXY_SETTINGS_FILE,
                FLARE_CONFIG_FILE,
            )
    }
}

@OptIn(ExperimentalSerializationApi::class)
internal class StateLegacyMigration(
    private val bridge: LegacyDataStoreBridge,
) : DataMigration<TomlDocument> {
    private val homeTimelineCodec =
        StandardSectionCodec("home_timeline", HomeTimelinePreferences.serializer()) {
            HomeTimelinePreferences()
        }
    private val notificationCodec =
        StandardSectionCodec("notification", AccountSelectionPreferences.serializer()) {
            AccountSelectionPreferences()
        }
    private val discoverCodec =
        StandardSectionCodec("discover", AccountSelectionPreferences.serializer()) {
            AccountSelectionPreferences()
        }
    private val composeCodec =
        StandardSectionCodec("compose", ComposeConfigData.serializer()) {
            ComposeConfigData()
        }
    private val oauthPendingCodec =
        StandardSectionCodec("oauth_pending", PlatformOAuthPendingData.serializer()) {
            PlatformOAuthPendingData()
        }

    override suspend fun shouldMigrate(currentData: TomlDocument): Boolean = WATCHED_FILES.any { bridge.exists(it) }

    override suspend fun migrate(currentData: TomlDocument): TomlDocument {
        val merged = currentData.root.toMutableMap()

        merged.migrateSection(bridge, HOME_TIMELINE_PREFERENCES_FILE, homeTimelineCodec)
        merged.migrateSection(bridge, NOTIFICATION_PREFERENCES_FILE, notificationCodec)
        merged.migrateSection(bridge, DISCOVER_PREFERENCES_FILE, discoverCodec)
        merged.migrateSection(bridge, COMPOSE_CONFIG_FILE, composeCodec)
        merged.migrateSection(bridge, PLATFORM_OAUTH_PENDING_V2_FILE, oauthPendingCodec)

        merged.ensureSchemaVersion()
        return TomlDocument(JsonObject(merged))
    }

    override suspend fun cleanUp() {
        for (file in WATCHED_FILES) {
            runCatching { bridge.delete(file) }
        }
    }

    private companion object {
        private const val HOME_TIMELINE_PREFERENCES_FILE = "home_timeline_preferences.pb"
        private const val NOTIFICATION_PREFERENCES_FILE = "notification_preferences.pb"
        private const val DISCOVER_PREFERENCES_FILE = "discover_preferences.pb"
        private const val COMPOSE_CONFIG_FILE = "compose_config.pb"
        private const val PLATFORM_OAUTH_PENDING_V2_FILE = "platform_oauth_pending_v2.pb"

        // Do NOT touch legacy v1 platform_oauth_pending.pb.
        private val WATCHED_FILES =
            listOf(
                HOME_TIMELINE_PREFERENCES_FILE,
                NOTIFICATION_PREFERENCES_FILE,
                DISCOVER_PREFERENCES_FILE,
                COMPOSE_CONFIG_FILE,
                PLATFORM_OAUTH_PENDING_V2_FILE,
            )
    }
}

private fun Map<String, JsonElement>.hasPopulatedSection(key: String): Boolean {
    val obj = this[key] as? JsonObject ?: return false
    return obj.isNotEmpty()
}

private fun <T> MutableMap<String, JsonElement>.putEncoded(
    codec: SectionCodec<T>,
    value: T,
) {
    val encoded = codec.encodeAndMerge(existing = null, value = value)
    if (encoded.isNotEmpty()) {
        this[codec.sectionKey] = encoded
    }
}

private suspend inline fun <reified T> MutableMap<String, JsonElement>.migrateSection(
    bridge: LegacyDataStoreBridge,
    fileName: String,
    codec: SectionCodec<T>,
) {
    if (!hasPopulatedSection(codec.sectionKey)) {
        decodeLegacy<T>(bridge, fileName)?.let { value ->
            putEncoded(codec, value)
        }
    }
}

private fun MutableMap<String, JsonElement>.ensureSchemaVersion() {
    val existingVersion =
        (this[SCHEMA_VERSION_KEY] as? JsonPrimitive)
            ?.takeIf { !it.isString }
            ?.longOrNull
    val version =
        if (existingVersion != null && existingVersion > DEFAULT_SCHEMA_VERSION) {
            existingVersion
        } else {
            DEFAULT_SCHEMA_VERSION
        }
    this[SCHEMA_VERSION_KEY] = JsonPrimitive(version)
}

@OptIn(ExperimentalSerializationApi::class)
private suspend inline fun <reified T> decodeLegacy(
    bridge: LegacyDataStoreBridge,
    fileName: String,
): T? {
    val bytes = bridge.readBytes(fileName)?.takeIf { it.isNotEmpty() } ?: return null
    return runCatching { ProtoBuf.decodeFromByteArray<T>(bytes) }.getOrNull()
}

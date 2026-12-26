package dev.dimension.flare.data.datastore

import androidx.datastore.core.DataMigration
import dev.dimension.flare.data.datastore.toml.AppSettingsSectionCodec
import dev.dimension.flare.data.datastore.toml.AppearanceSectionCodec
import dev.dimension.flare.data.datastore.toml.ProxySettingsSectionCodec
import dev.dimension.flare.data.datastore.toml.SectionCodec
import dev.dimension.flare.data.datastore.toml.StateSectionCodecs
import dev.dimension.flare.data.datastore.toml.TabSettingsSectionCodec
import dev.dimension.flare.data.model.AppearanceSettings
import dev.dimension.flare.data.model.TabSettings
import dev.dimension.flare.data.model.appearance.AppearanceBag
import dev.dimension.flare.data.model.appearance.toBag
import dev.dimension.flare.data.model.appearance.toPatch
import dev.dimension.flare.data.model.tab.TabSettingsV2
import dev.dimension.flare.data.model.tab.toTabSettingsV2
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.protobuf.ProtoBuf

private const val SCHEMA_VERSION_KEY = "schema_version"
private const val DEFAULT_SCHEMA_VERSION = 1L
private const val MIGRATED_LEGACY_FILES_KEY = "migrated_legacy_files"

internal class SettingsLegacyMigration(
    private val bridge: LegacyDataStoreBridge,
) : DataMigration<TomlDocument> {
    override suspend fun shouldMigrate(currentData: TomlDocument): Boolean = WATCHED_FILES.any { bridge.exists(it) }

    override suspend fun migrate(currentData: TomlDocument): TomlDocument {
        val merged = currentData.root.toMutableMap()
        val migratedFiles = merged.readMigratedLegacyFiles()

        merged.migrateSection(bridge, APP_SETTINGS_FILE, AppSettingsSectionCodec, migratedFiles)

        merged.migratePairedSection<AppearanceBag, AppearanceSettings>(
            bridge = bridge,
            v2FileName = APPEARANCE_BAG_FILE,
            v1FileName = APPEARANCE_SETTINGS_V1_FILE,
            codec = AppearanceSectionCodec,
            migratedFiles = migratedFiles,
            isPopulated = { it.entries.isNotEmpty() },
            convertV1 = { it.toPatch().toBag() },
        )

        merged.migratePairedSection<TabSettingsV2, TabSettings>(
            bridge = bridge,
            v2FileName = TAB_SETTINGS_V2_FILE,
            v1FileName = TAB_SETTINGS_V1_FILE,
            codec = TabSettingsSectionCodec,
            migratedFiles = migratedFiles,
            isPopulated = { it.homeSlots.isNotEmpty() },
            convertV1 = { it.toTabSettingsV2() },
        )

        merged.migrateSection(bridge, PROXY_SETTINGS_FILE, ProxySettingsSectionCodec, migratedFiles)

        merged.writeMigratedLegacyFiles(migratedFiles)
        merged.ensureSchemaVersion()
        return TomlDocument(JsonObject(merged))
    }

    override suspend fun cleanUp() {
        cleanupLegacyFiles(bridge, WATCHED_FILES)
    }

    private companion object {
        private const val APP_SETTINGS_FILE = "app_settings.pb"
        private const val APPEARANCE_BAG_FILE = "appearance_bag.pb"
        private const val APPEARANCE_SETTINGS_V1_FILE = "appearance_settings.pb"
        private const val TAB_SETTINGS_V2_FILE = "tab_settings_v2.pb"
        private const val TAB_SETTINGS_V1_FILE = "tab_settings.pb"
        private const val PROXY_SETTINGS_FILE = "proxy_settings.pb"
        private const val FLARE_CONFIG_FILE = "flare_config.pb"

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

internal class StateLegacyMigration(
    private val bridge: LegacyDataStoreBridge,
) : DataMigration<TomlDocument> {
    override suspend fun shouldMigrate(currentData: TomlDocument): Boolean = WATCHED_FILES.any { bridge.exists(it) }

    override suspend fun migrate(currentData: TomlDocument): TomlDocument {
        val merged = currentData.root.toMutableMap()
        val migratedFiles = merged.readMigratedLegacyFiles()

        merged.migrateSection(bridge, HOME_TIMELINE_PREFERENCES_FILE, StateSectionCodecs.homeTimeline, migratedFiles)
        merged.migrateSection(bridge, NOTIFICATION_PREFERENCES_FILE, StateSectionCodecs.notification, migratedFiles)
        merged.migrateSection(bridge, DISCOVER_PREFERENCES_FILE, StateSectionCodecs.discover, migratedFiles)
        merged.migrateSection(bridge, COMPOSE_CONFIG_FILE, StateSectionCodecs.compose, migratedFiles)
        merged.migrateSection(bridge, PLATFORM_OAUTH_PENDING_V2_FILE, StateSectionCodecs.oauthPending, migratedFiles)

        merged.writeMigratedLegacyFiles(migratedFiles)
        merged.ensureSchemaVersion()
        return TomlDocument(JsonObject(merged))
    }

    override suspend fun cleanUp() {
        cleanupLegacyFiles(bridge, WATCHED_FILES)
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

private suspend fun cleanupLegacyFiles(
    bridge: LegacyDataStoreBridge,
    files: List<String>,
) {
    for (file in files) {
        try {
            bridge.delete(file)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }
}

private fun Map<String, JsonElement>.readMigratedLegacyFiles(): MutableSet<String> =
    (this[MIGRATED_LEGACY_FILES_KEY] as? JsonArray)
        ?.mapNotNull { element ->
            (element as? JsonPrimitive)?.takeIf { it.isString }?.content
        }?.toMutableSet()
        ?: mutableSetOf()

private fun MutableMap<String, JsonElement>.writeMigratedLegacyFiles(migratedFiles: Set<String>) {
    if (migratedFiles.isNotEmpty()) {
        this[MIGRATED_LEGACY_FILES_KEY] = JsonArray(migratedFiles.sorted().map(::JsonPrimitive))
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
    migratedFiles: MutableSet<String>,
) {
    if (fileName in migratedFiles || !bridge.exists(fileName)) return
    if (!hasPopulatedSection(codec.sectionKey)) {
        decodeLegacy<T>(bridge, fileName)?.let { value ->
            putEncoded(codec, value)
        }
    }
    migratedFiles += fileName
}

private suspend inline fun <reified V2, reified V1> MutableMap<String, JsonElement>.migratePairedSection(
    bridge: LegacyDataStoreBridge,
    v2FileName: String,
    v1FileName: String,
    codec: SectionCodec<V2>,
    migratedFiles: MutableSet<String>,
    isPopulated: (V2) -> Boolean,
    convertV1: (V1) -> V2,
) {
    val v2Exists = v2FileName !in migratedFiles && bridge.exists(v2FileName)
    val v1Exists = v1FileName !in migratedFiles && bridge.exists(v1FileName)
    if (!v2Exists && !v1Exists) return

    val alreadyMigrated = v2FileName in migratedFiles || v1FileName in migratedFiles
    if (!alreadyMigrated && !hasPopulatedSection(codec.sectionKey)) {
        val migratedValue =
            (if (v2Exists) decodeLegacy<V2>(bridge, v2FileName)?.takeIf(isPopulated) else null)
                ?: (if (v1Exists) decodeLegacy<V1>(bridge, v1FileName)?.let(convertV1) else null)
        migratedValue?.takeIf(isPopulated)?.let { value ->
            putEncoded(codec, value)
        }
    }

    if (v2Exists) migratedFiles += v2FileName
    if (v1Exists) migratedFiles += v1FileName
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
    return try {
        ProtoBuf.decodeFromByteArray<T>(bytes)
    } catch (e: CancellationException) {
        throw e
    } catch (error: Exception) {
        error.printStackTrace()
        bridge.backupCorrupt(fileName)
        null
    }
}

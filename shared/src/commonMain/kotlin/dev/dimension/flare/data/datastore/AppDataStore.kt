package dev.dimension.flare.data.datastore

import androidx.datastore.core.DataMigration
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import dev.dimension.flare.data.datastore.model.AccountSelectionPreferences
import dev.dimension.flare.data.datastore.model.AppSettings
import dev.dimension.flare.data.datastore.model.ComposeConfigData
import dev.dimension.flare.data.datastore.model.HomeTimelinePreferences
import dev.dimension.flare.data.datastore.model.PlatformOAuthPendingData
import dev.dimension.flare.data.datastore.toml.AppSettingsSectionCodec
import dev.dimension.flare.data.datastore.toml.AppearanceSectionCodec
import dev.dimension.flare.data.datastore.toml.ProxySettingsSectionCodec
import dev.dimension.flare.data.datastore.toml.StateSectionCodecs
import dev.dimension.flare.data.datastore.toml.TabSettingsSectionCodec
import dev.dimension.flare.data.io.FileStorage
import dev.dimension.flare.data.model.ProxySettings
import dev.dimension.flare.data.model.appearance.AppearanceBag
import dev.dimension.flare.data.model.tab.TabSettingsV2
import org.koin.core.annotation.Single

@Single
internal class AppDataStore(
    private val fileStorage: FileStorage,
) {
    private val legacyBridge: LegacyDataStoreBridge by lazy {
        createLegacyDataStoreBridge(fileStorage)
    }

    private val settingsDocumentStore: DataStore<TomlDocument> by lazy {
        createDocumentDataStore(SETTINGS_FILE_NAME, SettingsLegacyMigration(legacyBridge))
    }

    private val stateDocumentStore: DataStore<TomlDocument> by lazy {
        createDocumentDataStore(STATE_FILE_NAME, StateLegacyMigration(legacyBridge))
    }

    val appSettingsStore: DataStore<AppSettings> by lazy {
        SectionDataStore(settingsDocumentStore, AppSettingsSectionCodec)
    }

    val appearanceBagStore: DataStore<AppearanceBag> by lazy {
        SectionDataStore(settingsDocumentStore, AppearanceSectionCodec)
    }

    val tabSettingsV2Store: DataStore<TabSettingsV2> by lazy {
        SectionDataStore(settingsDocumentStore, TabSettingsSectionCodec)
    }

    val proxySettingsStore: DataStore<ProxySettings> by lazy {
        SectionDataStore(settingsDocumentStore, ProxySettingsSectionCodec)
    }

    val homeTimelinePreferences: DataStore<HomeTimelinePreferences> by lazy {
        SectionDataStore(stateDocumentStore, StateSectionCodecs.homeTimeline)
    }

    val notificationPreferences: DataStore<AccountSelectionPreferences> by lazy {
        SectionDataStore(stateDocumentStore, StateSectionCodecs.notification)
    }

    val discoverPreferences: DataStore<AccountSelectionPreferences> by lazy {
        SectionDataStore(stateDocumentStore, StateSectionCodecs.discover)
    }

    val composeConfigData: DataStore<ComposeConfigData> by lazy {
        SectionDataStore(stateDocumentStore, StateSectionCodecs.compose)
    }

    val platformOAuthPendingStore: DataStore<PlatformOAuthPendingData> by lazy {
        SectionDataStore(stateDocumentStore, StateSectionCodecs.oauthPending)
    }

    private fun createDocumentDataStore(
        fileName: String,
        migration: DataMigration<TomlDocument>,
    ): DataStore<TomlDocument> =
        DataStoreFactory.create(
            storage =
                createDataStoreStorage(
                    name = fileName,
                    serializer = TomlDocumentSerializer(),
                    fileStorage = fileStorage,
                ),
            corruptionHandler =
                ReplaceFileCorruptionHandler {
                    legacyBridge.backupCorrupt(fileName)
                    TomlDocument()
                },
            migrations = listOf(migration),
        )

    private companion object {
        const val SETTINGS_FILE_NAME = "settings.toml"
        const val STATE_FILE_NAME = "state.toml"
    }
}

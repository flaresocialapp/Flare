package dev.dimension.flare.data.datastore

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
import dev.dimension.flare.data.datastore.toml.StandardSectionCodec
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
        DataStoreFactory.create(
            storage =
                createDataStoreStorage(
                    name = SETTINGS_FILE_NAME,
                    serializer = TomlDocumentSerializer(),
                    fileStorage = fileStorage,
                ),
            corruptionHandler =
                ReplaceFileCorruptionHandler {
                    legacyBridge.backupCorrupt(SETTINGS_FILE_NAME)
                    TomlDocument()
                },
            migrations = listOf(SettingsLegacyMigration(legacyBridge)),
        )
    }

    private val stateDocumentStore: DataStore<TomlDocument> by lazy {
        DataStoreFactory.create(
            storage =
                createDataStoreStorage(
                    name = STATE_FILE_NAME,
                    serializer = TomlDocumentSerializer(),
                    fileStorage = fileStorage,
                ),
            corruptionHandler =
                ReplaceFileCorruptionHandler {
                    legacyBridge.backupCorrupt(STATE_FILE_NAME)
                    TomlDocument()
                },
            migrations = listOf(StateLegacyMigration(legacyBridge)),
        )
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
        SectionDataStore(
            stateDocumentStore,
            StandardSectionCodec("home_timeline", HomeTimelinePreferences.serializer()) {
                HomeTimelinePreferences()
            },
        )
    }

    val notificationPreferences: DataStore<AccountSelectionPreferences> by lazy {
        SectionDataStore(
            stateDocumentStore,
            StandardSectionCodec("notification", AccountSelectionPreferences.serializer()) {
                AccountSelectionPreferences()
            },
        )
    }

    val discoverPreferences: DataStore<AccountSelectionPreferences> by lazy {
        SectionDataStore(
            stateDocumentStore,
            StandardSectionCodec("discover", AccountSelectionPreferences.serializer()) {
                AccountSelectionPreferences()
            },
        )
    }

    val composeConfigData: DataStore<ComposeConfigData> by lazy {
        SectionDataStore(
            stateDocumentStore,
            StandardSectionCodec("compose", ComposeConfigData.serializer()) {
                ComposeConfigData()
            },
        )
    }

    val platformOAuthPendingStore: DataStore<PlatformOAuthPendingData> by lazy {
        SectionDataStore(
            stateDocumentStore,
            StandardSectionCodec("oauth_pending", PlatformOAuthPendingData.serializer()) {
                PlatformOAuthPendingData()
            },
        )
    }

    private companion object {
        const val SETTINGS_FILE_NAME = "settings.toml"
        const val STATE_FILE_NAME = "state.toml"
    }
}

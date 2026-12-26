package dev.dimension.flare.data.datastore

import androidx.datastore.core.DataMigration
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import dev.dimension.flare.common.PlatformDispatchers
import dev.dimension.flare.createTestFileSystem
import dev.dimension.flare.createTestRootPath
import dev.dimension.flare.data.datastore.model.AccountSelectionPreferences
import dev.dimension.flare.data.datastore.model.AppSettings
import dev.dimension.flare.data.datastore.model.ComposeConfigData
import dev.dimension.flare.data.datastore.model.HomeTimelinePosition
import dev.dimension.flare.data.datastore.model.HomeTimelinePreferences
import dev.dimension.flare.data.datastore.model.PlatformOAuthPendingData
import dev.dimension.flare.data.datastore.model.TimelineAutoRefreshInterval
import dev.dimension.flare.data.datastore.toml.AppSettingsSectionCodec
import dev.dimension.flare.data.datastore.toml.AppearanceSectionCodec
import dev.dimension.flare.data.datastore.toml.ProxySettingsSectionCodec
import dev.dimension.flare.data.datastore.toml.StandardSectionCodec
import dev.dimension.flare.data.datastore.toml.TabSettingsSectionCodec
import dev.dimension.flare.data.io.OkioFileStorage
import dev.dimension.flare.data.model.AppearanceSettings
import dev.dimension.flare.data.model.IconType
import dev.dimension.flare.data.model.Mastodon
import dev.dimension.flare.data.model.PostActionStyle
import dev.dimension.flare.data.model.ProxyMode
import dev.dimension.flare.data.model.ProxyPolicy
import dev.dimension.flare.data.model.ProxyProfile
import dev.dimension.flare.data.model.ProxyProtocol
import dev.dimension.flare.data.model.ProxySettings
import dev.dimension.flare.data.model.RssTimelineTabItem
import dev.dimension.flare.data.model.TabMetaData
import dev.dimension.flare.data.model.TabSettings
import dev.dimension.flare.data.model.Theme
import dev.dimension.flare.data.model.TitleType
import dev.dimension.flare.data.model.VideoAutoplay
import dev.dimension.flare.data.model.appearance.AppearanceKeys
import dev.dimension.flare.data.model.appearance.AppearancePatch
import dev.dimension.flare.data.model.appearance.toAppearanceSettings
import dev.dimension.flare.data.model.appearance.toBag
import dev.dimension.flare.data.model.appearance.toPatch
import dev.dimension.flare.data.model.tab.SYSTEM_HOME_MIXED_TIMELINE_ID
import dev.dimension.flare.data.model.tab.TabSettingsV2
import dev.dimension.flare.data.model.tab.TimelineSlot
import dev.dimension.flare.data.model.tab.TimelineSlotContent
import dev.dimension.flare.data.model.tab.TimelineSourceRef
import dev.dimension.flare.data.model.tab.TimelineSpecIds
import dev.dimension.flare.data.model.tab.toSlot
import dev.dimension.flare.deleteTestRootPath
import dev.dimension.flare.model.AccountType
import dev.dimension.flare.model.MicroBlogKey
import dev.dimension.flare.ui.model.TimelineReadingPosition
import dev.dimension.flare.ui.model.UiIcon
import dev.dimension.flare.ui.model.UiText
import dev.dimension.flare.ui.model.UiTimelineV2
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToByteArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.protobuf.ProtoNumber
import okio.ForwardingFileSystem
import okio.IOException
import okio.Path
import okio.Source
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalSerializationApi::class)
class LegacyProtoMigrationsTest {
    private lateinit var root: Path
    private lateinit var fileStorage: OkioFileStorage
    private lateinit var bridge: LegacyDataStoreBridge
    private lateinit var storeScope: CoroutineScope

    private val accountKey = MicroBlogKey(id = "alice", host = "example.social")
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

    @BeforeTest
    fun setup() {
        root = createTestRootPath()
        fileStorage =
            OkioFileStorage(
                fileSystem = createTestFileSystem(),
                root = root,
            )
        bridge = createLegacyDataStoreBridge(fileStorage)
        storeScope = CoroutineScope(PlatformDispatchers.IO + SupervisorJob())
    }

    @AfterTest
    fun tearDown() =
        runTest {
            if (::storeScope.isInitialized) {
                storeScope.coroutineContext.job.cancelAndJoin()
            }
            if (::root.isInitialized) {
                deleteTestRootPath(root)
            }
        }

    @Test
    fun migratesAllSettingsV2PbFilesToNativeTomlAndCleansUpIncludingFlareConfig() =
        runTest {
            val appSettings =
                AppSettings(
                    version = "2.5.0",
                    language = "ja",
                    mxgaEnabled = true,
                    homeTimelineAutoRefreshInterval = TimelineAutoRefreshInterval.FIFTEEN_MINUTES,
                    videoPlaybackSpeed = 1.5f,
                )
            val appearancePatch =
                AppearancePatch.EMPTY
                    .set(AppearanceKeys.Theme, Theme.DARK)
                    .set(AppearanceKeys.ColorSeed, 0xFF02EBD200000000u)
                    .set(AppearanceKeys.ShowMedia, false)
            val appearanceBag = appearancePatch.toBag()
            val tabSettings =
                TabSettingsV2(
                    homeSlots =
                        listOf(
                            TimelineSourceRef(
                                id = "${TimelineSpecIds.MASTODON_LOCAL}:$accountKey",
                                specId = TimelineSpecIds.MASTODON_LOCAL,
                                title = UiText.Raw("Local"),
                                icon = IconType.Material(UiIcon.Local),
                                data = """{"accountKey":{"id":"alice","host":"example.social"}}""",
                            ).toSlot(),
                        ),
                )
            val proxySettings =
                ProxySettings(
                    profiles =
                        listOf(
                            ProxyProfile(
                                id = "p1",
                                name = "Local SOCKS",
                                protocol = ProxyProtocol.SOCKS5,
                                host = "127.0.0.1",
                                port = 1080,
                            ),
                        ),
                    global = ProxyPolicy(mode = ProxyMode.PROXY, proxyId = "p1"),
                    accounts = mapOf("alice@example.social" to ProxyPolicy(mode = ProxyMode.DIRECT)),
                )

            seedPb("app_settings.pb", ProtoBuf.encodeToByteArray(appSettings))
            seedPb("appearance_bag.pb", ProtoBuf.encodeToByteArray(appearanceBag))
            seedPb("tab_settings_v2.pb", ProtoBuf.encodeToByteArray(tabSettings))
            seedPb("proxy_settings.pb", ProtoBuf.encodeToByteArray(proxySettings))
            seedPb("flare_config.pb", ProtoBuf.encodeToByteArray(LegacyFlareConfig(serverUrl = "https://legacy.example")))

            val documentStore =
                createDocumentStore(
                    fileName = "settings.toml",
                    migrations = listOf(SettingsLegacyMigration(bridge)),
                )
            val doc = documentStore.data.first()

            assertEquals(appSettings, SectionDataStore(documentStore, AppSettingsSectionCodec).data.first())
            assertEquals(
                appearancePatch,
                SectionDataStore(documentStore, AppearanceSectionCodec)
                    .data
                    .first()
                    .toPatch(),
            )
            assertEquals(tabSettings, SectionDataStore(documentStore, TabSettingsSectionCodec).data.first())
            assertEquals(proxySettings, SectionDataStore(documentStore, ProxySettingsSectionCodec).data.first())

            val appearanceObj = assertIs<JsonObject>(doc.root["appearance"])
            assertEquals(JsonPrimitive("DARK"), appearanceObj["app"]?.jsonObject?.get("theme"))
            assertEquals(JsonPrimitive("0xFF02EBD200000000"), appearanceObj["app"]?.jsonObject?.get("color_seed"))
            assertEquals(JsonPrimitive(false), appearanceObj["timeline"]?.jsonObject?.get("show_media"))
            assertFalse("entries" in appearanceObj)

            val rawToml = fileStorage.read(fileStorage.dataStoreFile("settings.toml")).decodeToString()
            assertTrue(rawToml.contains("[appearance.app]"))
            assertTrue(rawToml.contains("theme = \"DARK\""))
            assertFalse(rawToml.contains("0801"))

            listOf(
                "app_settings.pb",
                "appearance_bag.pb",
                "tab_settings_v2.pb",
                "proxy_settings.pb",
                "flare_config.pb",
            ).forEach { name ->
                assertFalse(bridge.exists(name), "Expected $name to be deleted after migration")
            }
        }

    @Test
    fun fallsBackToV1AppearanceAndTabPbWhenV2MissingOrEmpty() =
        runTest {
            val v1Appearance =
                AppearanceSettings(
                    theme = Theme.DARK,
                    showMedia = false,
                    videoAutoplay = VideoAutoplay.ALWAYS,
                    postActionStyle = PostActionStyle.Stretch,
                )
            val v1Tabs =
                TabSettings(
                    mainTabs =
                        listOf(
                            Mastodon.LocalTimelineTabItem(
                                account = AccountType.Specific(accountKey),
                                metaData =
                                    TabMetaData(
                                        title = TitleType.Text("Local"),
                                        icon = IconType.Material(UiIcon.Local),
                                    ),
                            ),
                            RssTimelineTabItem(
                                feedUrl = "https://example.com/rss.xml",
                                metaData =
                                    TabMetaData(
                                        title = TitleType.Text("RSS"),
                                        icon = IconType.Material(UiIcon.Rss),
                                    ),
                            ),
                        ),
                )

            seedPb("appearance_settings.pb", ProtoBuf.encodeToByteArray(v1Appearance))
            seedPb("tab_settings.pb", ProtoBuf.encodeToByteArray(v1Tabs))
            // Also seed empty v2 files to ensure empty v2 triggers v1 fallback
            seedPb("appearance_bag.pb", ProtoBuf.encodeToByteArray(AppearancePatch.EMPTY.toBag()))
            seedPb("tab_settings_v2.pb", ProtoBuf.encodeToByteArray(TabSettingsV2()))

            val documentStore =
                createDocumentStore(
                    fileName = "settings.toml",
                    migrations = listOf(SettingsLegacyMigration(bridge)),
                )

            assertEquals(
                v1Appearance,
                SectionDataStore(documentStore, AppearanceSectionCodec)
                    .data
                    .first()
                    .toPatch()
                    .toAppearanceSettings(),
            )
            assertEquals(
                listOf(
                    SYSTEM_HOME_MIXED_TIMELINE_ID,
                    "${TimelineSpecIds.MASTODON_LOCAL}:$accountKey",
                    "${TimelineSpecIds.RSS_FEED}:https://example.com/rss.xml",
                ),
                SectionDataStore(documentStore, TabSettingsSectionCodec)
                    .data
                    .first()
                    .homeSlots
                    .map { it.id },
            )

            assertFalse(bridge.exists("appearance_settings.pb"))
            assertFalse(bridge.exists("appearance_bag.pb"))
            assertFalse(bridge.exists("tab_settings.pb"))
            assertFalse(bridge.exists("tab_settings_v2.pb"))
        }

    @Test
    fun prefersV2OverV1WhenBothExistAndPreservesExistingTomlOnCrashRecovery() =
        runTest {
            val preExistingToml =
                """
                schema_version = 3

                [appearance.app]
                theme = "LIGHT"
                """.trimIndent()
            fileStorage.write(
                fileStorage.dataStoreFile("settings.toml"),
                preExistingToml.encodeToByteArray(),
            )

            val staleV2Appearance =
                AppearancePatch.EMPTY
                    .set(AppearanceKeys.Theme, Theme.DARK)
                    .toBag()
            val staleV1Appearance = AppearanceSettings(theme = Theme.SYSTEM)
            val proxySettings =
                ProxySettings(
                    profiles =
                        listOf(
                            ProxyProfile(
                                id = "recover-1",
                                name = "Recovery Proxy",
                                protocol = ProxyProtocol.HTTPS,
                                host = "127.0.0.1",
                                port = 8888,
                            ),
                        ),
                    global = ProxyPolicy(mode = ProxyMode.PROXY, proxyId = "recover-1"),
                )
            seedPb("appearance_bag.pb", ProtoBuf.encodeToByteArray(staleV2Appearance))
            seedPb("appearance_settings.pb", ProtoBuf.encodeToByteArray(staleV1Appearance))
            seedPb("proxy_settings.pb", ProtoBuf.encodeToByteArray(proxySettings))

            val documentStore =
                createDocumentStore(
                    fileName = "settings.toml",
                    migrations = listOf(SettingsLegacyMigration(bridge)),
                )

            assertEquals(JsonPrimitive(3L), documentStore.data.first().root["schema_version"])
            assertEquals(
                Theme.LIGHT,
                SectionDataStore(documentStore, AppearanceSectionCodec)
                    .data
                    .first()
                    .toPatch()[AppearanceKeys.Theme],
            )
            assertEquals(proxySettings, SectionDataStore(documentStore, ProxySettingsSectionCodec).data.first())

            assertFalse(bridge.exists("appearance_bag.pb"))
            assertFalse(bridge.exists("appearance_settings.pb"))
            assertFalse(bridge.exists("proxy_settings.pb"))
        }

    @Test
    fun prefersV2OverV1WhenBothExistAndTomlIsEmpty() =
        runTest {
            val v2Appearance =
                AppearancePatch.EMPTY
                    .set(AppearanceKeys.Theme, Theme.DARK)
                    .toBag()
            val v1Appearance = AppearanceSettings(theme = Theme.LIGHT)
            val v2Tabs =
                TabSettingsV2(
                    homeSlots =
                        listOf(
                            TimelineSourceRef(
                                id = "v2-slot",
                                specId = TimelineSpecIds.MASTODON_LOCAL,
                                title = UiText.Raw("V2"),
                                icon = IconType.Material(UiIcon.Local),
                                data = """{"accountKey":{"id":"alice","host":"example.social"}}""",
                            ).toSlot(),
                        ),
                )
            val v1Tabs =
                TabSettings(
                    mainTabs =
                        listOf(
                            RssTimelineTabItem(
                                feedUrl = "https://example.com/v1.xml",
                                metaData =
                                    TabMetaData(
                                        title = TitleType.Text("V1"),
                                        icon = IconType.Material(UiIcon.Rss),
                                    ),
                            ),
                        ),
                )
            seedPb("appearance_bag.pb", ProtoBuf.encodeToByteArray(v2Appearance))
            seedPb("appearance_settings.pb", ProtoBuf.encodeToByteArray(v1Appearance))
            seedPb("tab_settings_v2.pb", ProtoBuf.encodeToByteArray(v2Tabs))
            seedPb("tab_settings.pb", ProtoBuf.encodeToByteArray(v1Tabs))

            val documentStore =
                createDocumentStore(
                    fileName = "settings.toml",
                    migrations = listOf(SettingsLegacyMigration(bridge)),
                )

            assertEquals(
                Theme.DARK,
                SectionDataStore(documentStore, AppearanceSectionCodec)
                    .data
                    .first()
                    .toPatch()[AppearanceKeys.Theme],
            )
            assertEquals(
                listOf("v2-slot"),
                SectionDataStore(documentStore, TabSettingsSectionCodec)
                    .data
                    .first()
                    .homeSlots
                    .map { it.id },
            )
            assertFalse(bridge.exists("appearance_bag.pb"))
            assertFalse(bridge.exists("appearance_settings.pb"))
            assertFalse(bridge.exists("tab_settings_v2.pb"))
            assertFalse(bridge.exists("tab_settings.pb"))
        }

    @Test
    fun corruptSingleLegacyPbDoesNotAbortSiblingMigrations() =
        runTest {
            val appearanceBag =
                AppearancePatch.EMPTY
                    .set(AppearanceKeys.Theme, Theme.DARK)
                    .toBag()
            val proxySettings =
                ProxySettings(
                    profiles =
                        listOf(
                            ProxyProfile(
                                id = "p-ok",
                                name = "Healthy Proxy",
                                protocol = ProxyProtocol.SOCKS5,
                                host = "127.0.0.1",
                                port = 1088,
                            ),
                        ),
                    global = ProxyPolicy(mode = ProxyMode.PROXY, proxyId = "p-ok"),
                )

            val corruptBytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x7F.toByte(), 0x01.toByte())
            seedPb("app_settings.pb", corruptBytes)
            seedPb("appearance_bag.pb", ProtoBuf.encodeToByteArray(appearanceBag))
            seedPb("proxy_settings.pb", ProtoBuf.encodeToByteArray(proxySettings))

            val documentStore =
                createDocumentStore(
                    fileName = "settings.toml",
                    migrations = listOf(SettingsLegacyMigration(bridge)),
                )

            assertEquals(AppSettings(), SectionDataStore(documentStore, AppSettingsSectionCodec).data.first())
            assertEquals(
                Theme.DARK,
                SectionDataStore(documentStore, AppearanceSectionCodec)
                    .data
                    .first()
                    .toPatch()[AppearanceKeys.Theme],
            )
            assertEquals(proxySettings, SectionDataStore(documentStore, ProxySettingsSectionCodec).data.first())

            assertFalse(bridge.exists("app_settings.pb"))
            assertTrue(bridge.exists("app_settings.pb.corrupt"))
            assertContentEquals(corruptBytes, bridge.readBytes("app_settings.pb.corrupt"))
            assertFalse(bridge.exists("appearance_bag.pb"))
            assertFalse(bridge.exists("proxy_settings.pb"))
        }

    @Test
    fun unloadedPluginTabHexDataSurvivesMigration() =
        runTest {
            val pluginSlot =
                TimelineSlot(
                    id = "plugin-slot-1",
                    content =
                        TimelineSlotContent.Source(
                            source =
                                TimelineSourceRef(
                                    id = "plugin-source-1",
                                    specId = "plugin:missing:feed",
                                    title = UiText.Raw("Missing Plugin Feed"),
                                    icon = IconType.Material(UiIcon.Rss),
                                    data = "0a0568656c6c6f",
                                ),
                        ),
                )
            seedPb("tab_settings_v2.pb", ProtoBuf.encodeToByteArray(TabSettingsV2(homeSlots = listOf(pluginSlot))))

            val scope1 = CoroutineScope(PlatformDispatchers.IO + SupervisorJob())
            try {
                val store1 =
                    createDocumentStore(
                        fileName = "settings.toml",
                        migrations = listOf(SettingsLegacyMigration(bridge)),
                        scope = scope1,
                    )
                assertEquals(
                    listOf(pluginSlot),
                    SectionDataStore(store1, TabSettingsSectionCodec)
                        .data
                        .first()
                        .homeSlots,
                )
            } finally {
                scope1.coroutineContext.job.cancelAndJoin()
            }

            val scope2 = CoroutineScope(PlatformDispatchers.IO + SupervisorJob())
            try {
                val store2 =
                    createDocumentStore(
                        fileName = "settings.toml",
                        migrations = listOf(SettingsLegacyMigration(bridge)),
                        scope = scope2,
                    )
                val reloadedSlot =
                    SectionDataStore(store2, TabSettingsSectionCodec)
                        .data
                        .first()
                        .homeSlots
                        .single()
                assertEquals(pluginSlot, reloadedSlot)
                val source = assertIs<TimelineSlotContent.Source>(reloadedSlot.content).source
                assertEquals("plugin:missing:feed", source.specId)
                assertEquals("0a0568656c6c6f", source.data)
            } finally {
                scope2.coroutineContext.job.cancelAndJoin()
            }

            assertFalse(bridge.exists("tab_settings_v2.pb"))
        }

    @Test
    fun migratesAllFiveStatePbFilesToStateTomlAndIgnoresV1OAuthPending() =
        runTest {
            val homePrefs =
                HomeTimelinePreferences(
                    selectedTabId = "tab-1",
                    positions =
                        mapOf(
                            "common.home:$accountKey" to
                                HomeTimelinePosition(
                                    sourceKey = "common.home:$accountKey",
                                    position = TimelineReadingPosition(index = 4, offset = -12.5, itemKey = "post-42"),
                                    updatedAt = 1_700_000_000_000L,
                                ),
                        ),
                )
            val notificationPrefs = AccountSelectionPreferences(selectedAccountKey = accountKey)
            val discoverPrefs =
                AccountSelectionPreferences(
                    selectedAccountKey = MicroBlogKey(id = "bob", host = "misskey.example"),
                )
            val composeConfig =
                ComposeConfigData(
                    visibility = UiTimelineV2.Post.Visibility.Followers,
                    lastAccounts = listOf(accountKey),
                )
            val oauthPending =
                PlatformOAuthPendingData(
                    entries =
                        listOf(
                            PlatformOAuthPendingData.Entry(
                                platformId = "Mastodon",
                                host = "mastodon.social",
                                flowId = "OAuth",
                                createdAtEpochMillis = 123456L,
                                attributes = listOf(PlatformOAuthPendingData.Attribute("client_id", "abc")),
                            ),
                        ),
                )
            val v1OAuthBytes = byteArrayOf(0x01, 0x02, 0x03)

            seedPb("home_timeline_preferences.pb", ProtoBuf.encodeToByteArray(homePrefs))
            seedPb("notification_preferences.pb", ProtoBuf.encodeToByteArray(notificationPrefs))
            seedPb("discover_preferences.pb", ProtoBuf.encodeToByteArray(discoverPrefs))
            seedPb("compose_config.pb", ProtoBuf.encodeToByteArray(composeConfig))
            seedPb("platform_oauth_pending_v2.pb", ProtoBuf.encodeToByteArray(oauthPending))
            seedPb("platform_oauth_pending.pb", v1OAuthBytes)

            val stateStore =
                createDocumentStore(
                    fileName = "state.toml",
                    migrations = listOf(StateLegacyMigration(bridge)),
                )

            assertEquals(homePrefs, SectionDataStore(stateStore, homeTimelineCodec).data.first())
            assertEquals(notificationPrefs, SectionDataStore(stateStore, notificationCodec).data.first())
            assertEquals(discoverPrefs, SectionDataStore(stateStore, discoverCodec).data.first())
            assertEquals(composeConfig, SectionDataStore(stateStore, composeCodec).data.first())
            assertEquals(oauthPending, SectionDataStore(stateStore, oauthPendingCodec).data.first())

            listOf(
                "home_timeline_preferences.pb",
                "notification_preferences.pb",
                "discover_preferences.pb",
                "compose_config.pb",
                "platform_oauth_pending_v2.pb",
            ).forEach { name ->
                assertFalse(bridge.exists(name), "Expected $name to be deleted after migration")
            }
            assertTrue(bridge.exists("platform_oauth_pending.pb"))
        }

    @Test
    fun stripsDeprecatedAiConfigTombstonesAndPrunesEmptyAiConfig() =
        runTest {
            val legacyApp =
                LegacyAppSettingsWithTombstones(
                    aiConfig =
                        LegacyAiConfigWithTombstones(
                            translation = true,
                            tldr = false,
                            preTranslation = true,
                        ),
                    language = "ja",
                )
            seedPb("app_settings.pb", ProtoBuf.encodeToByteArray(legacyApp))

            val documentStore =
                createDocumentStore(
                    fileName = "settings.toml",
                    migrations = listOf(SettingsLegacyMigration(bridge)),
                )
            val doc = documentStore.data.first()
            val appObj = assertIs<JsonObject>(doc.root["app"])
            assertEquals(JsonPrimitive("ja"), appObj["language"])
            assertFalse("aiConfig" in appObj)

            val rawToml = fileStorage.read(fileStorage.dataStoreFile("settings.toml")).decodeToString()
            assertFalse(rawToml.contains("[app.aiConfig]"))
            assertFalse(rawToml.contains("translation"))
            assertFalse(rawToml.contains("preTranslation"))
            assertFalse(bridge.exists("app_settings.pb"))
        }

    @Test
    fun stripsDeprecatedAiConfigTombstonesWhileKeepingActiveAiConfigFields() =
        runTest {
            val legacyApp =
                LegacyAppSettingsWithTombstones(
                    aiConfig =
                        LegacyAiConfigWithTombstones(
                            translation = true,
                            tldr = true,
                            preTranslation = true,
                        ),
                )
            seedPb("app_settings.pb", ProtoBuf.encodeToByteArray(legacyApp))

            val documentStore =
                createDocumentStore(
                    fileName = "settings.toml",
                    migrations = listOf(SettingsLegacyMigration(bridge)),
                )
            val doc = documentStore.data.first()
            val aiConfigObj = assertIs<JsonObject>(doc.root["app"]?.jsonObject?.get("aiConfig"))
            assertEquals(JsonPrimitive(true), aiConfigObj["tldr"])
            assertFalse("translation" in aiConfigObj)
            assertFalse("preTranslation" in aiConfigObj)
            assertTrue(
                SectionDataStore(documentStore, AppSettingsSectionCodec)
                    .data
                    .first()
                    .aiConfig
                    .tldr,
            )

            val rawToml = fileStorage.read(fileStorage.dataStoreFile("settings.toml")).decodeToString()
            assertFalse(rawToml.contains("translation"))
            assertFalse(rawToml.contains("preTranslation"))
            assertFalse(bridge.exists("app_settings.pb"))
        }

    @Test
    fun transientReadFailureDuringMigrationAbortsWithoutDeletingLegacyFilesAndRetriesCleanly() =
        runTest {
            val appSettings = AppSettings(version = "2.5.0", language = "ko", mxgaEnabled = true)
            val proxySettings = ProxySettings(global = ProxyPolicy(mode = ProxyMode.DIRECT))
            seedPb("app_settings.pb", ProtoBuf.encodeToByteArray(appSettings))
            seedPb("proxy_settings.pb", ProtoBuf.encodeToByteArray(proxySettings))

            var failReads = true
            val flakyFs =
                object : ForwardingFileSystem(fileStorage.fileSystem) {
                    override fun source(file: Path): Source {
                        if (failReads && file.name == "app_settings.pb") {
                            throw IOException("transient lock")
                        }
                        return super.source(file)
                    }
                }
            val flakyStorage = OkioFileStorage(flakyFs, root)
            val flakyBridge = createLegacyDataStoreBridge(flakyStorage)
            val documentStore =
                DataStoreFactory.create(
                    storage = createDataStoreStorage("settings.toml", TomlDocumentSerializer(), flakyStorage),
                    migrations = listOf(SettingsLegacyMigration(flakyBridge)),
                    scope = storeScope,
                )

            assertFailsWith<IOException> {
                documentStore.data.first()
            }
            assertTrue(fileStorage.exists(fileStorage.dataStoreFile("app_settings.pb")))
            assertTrue(fileStorage.exists(fileStorage.dataStoreFile("proxy_settings.pb")))
            assertFalse(fileStorage.exists(fileStorage.dataStoreFile("settings.toml")))

            failReads = false

            assertEquals(appSettings, SectionDataStore(documentStore, AppSettingsSectionCodec).data.first())
            assertEquals(proxySettings, SectionDataStore(documentStore, ProxySettingsSectionCodec).data.first())
            assertFalse(fileStorage.exists(fileStorage.dataStoreFile("app_settings.pb")))
            assertFalse(fileStorage.exists(fileStorage.dataStoreFile("proxy_settings.pb")))
            assertTrue(fileStorage.exists(fileStorage.dataStoreFile("settings.toml")))
        }

    @Test
    fun undeletedStatePbDoesNotResurrectClearedOAuthPendingOnRestartAndRetriesCleanup() =
        runTest {
            val oauthPending =
                PlatformOAuthPendingData(
                    entries =
                        listOf(
                            PlatformOAuthPendingData.Entry(
                                platformId = "Mastodon",
                                host = "mastodon.social",
                                flowId = "OAuth",
                                createdAtEpochMillis = 123456L,
                                attributes = listOf(PlatformOAuthPendingData.Attribute("client_id", "abc")),
                            ),
                        ),
                )
            seedPb("platform_oauth_pending_v2.pb", ProtoBuf.encodeToByteArray(oauthPending))

            var failDelete = true
            val lockedDeleteFs =
                object : ForwardingFileSystem(fileStorage.fileSystem) {
                    override fun delete(
                        path: Path,
                        mustExist: Boolean,
                    ) {
                        if (failDelete && path.name == "platform_oauth_pending_v2.pb") {
                            throw IOException("cannot delete locked file")
                        }
                        super.delete(path, mustExist)
                    }
                }
            val lockedStorage = OkioFileStorage(lockedDeleteFs, root)
            val lockedBridge = createLegacyDataStoreBridge(lockedStorage)

            val scope1 = CoroutineScope(PlatformDispatchers.IO + SupervisorJob())
            try {
                val store1 =
                    DataStoreFactory.create(
                        storage = createDataStoreStorage("state.toml", TomlDocumentSerializer(), lockedStorage),
                        migrations = listOf(StateLegacyMigration(lockedBridge)),
                        scope = scope1,
                    )
                val oauthStore1 = SectionDataStore(store1, oauthPendingCodec)
                assertEquals(oauthPending, oauthStore1.data.first())
                assertTrue(fileStorage.exists(fileStorage.dataStoreFile("platform_oauth_pending_v2.pb")))

                // Complete OAuth flow and clear pending entries so sparse encoding removes [oauth_pending].
                oauthStore1.updateData { PlatformOAuthPendingData() }
                assertEquals(PlatformOAuthPendingData(), oauthStore1.data.first())
                assertFalse("oauth_pending" in store1.data.first().root)
            } finally {
                scope1.coroutineContext.job.cancelAndJoin()
            }

            // Restart while deletion is still failing: cleared state must stay empty.
            val scope2 = CoroutineScope(PlatformDispatchers.IO + SupervisorJob())
            try {
                val store2 =
                    DataStoreFactory.create(
                        storage = createDataStoreStorage("state.toml", TomlDocumentSerializer(), lockedStorage),
                        migrations = listOf(StateLegacyMigration(lockedBridge)),
                        scope = scope2,
                    )
                assertEquals(PlatformOAuthPendingData(), SectionDataStore(store2, oauthPendingCodec).data.first())
                assertTrue(fileStorage.exists(fileStorage.dataStoreFile("platform_oauth_pending_v2.pb")))
            } finally {
                scope2.coroutineContext.job.cancelAndJoin()
            }

            // Restart after lock clears: cleared state stays empty and cleanup deletes the stale .pb file.
            failDelete = false
            val scope3 = CoroutineScope(PlatformDispatchers.IO + SupervisorJob())
            try {
                val store3 =
                    DataStoreFactory.create(
                        storage = createDataStoreStorage("state.toml", TomlDocumentSerializer(), lockedStorage),
                        migrations = listOf(StateLegacyMigration(lockedBridge)),
                        scope = scope3,
                    )
                assertEquals(PlatformOAuthPendingData(), SectionDataStore(store3, oauthPendingCodec).data.first())
                assertFalse(fileStorage.exists(fileStorage.dataStoreFile("platform_oauth_pending_v2.pb")))
            } finally {
                scope3.coroutineContext.job.cancelAndJoin()
            }
        }

    @Test
    fun undeletedSettingsPbFilesIncludingV1FallbackDoNotResurrectClearedSectionsOnRestart() =
        runTest {
            val v2Appearance =
                AppearancePatch.EMPTY
                    .set(AppearanceKeys.Theme, Theme.DARK)
                    .toBag()
            val v1Appearance = AppearanceSettings(theme = Theme.LIGHT)
            val proxySettings = ProxySettings(global = ProxyPolicy(mode = ProxyMode.DIRECT))

            seedPb("appearance_bag.pb", ProtoBuf.encodeToByteArray(v2Appearance))
            seedPb("appearance_settings.pb", ProtoBuf.encodeToByteArray(v1Appearance))
            seedPb("proxy_settings.pb", ProtoBuf.encodeToByteArray(proxySettings))

            var failDelete = true
            val blockedNames = setOf("appearance_settings.pb", "proxy_settings.pb")
            val lockedDeleteFs =
                object : ForwardingFileSystem(fileStorage.fileSystem) {
                    override fun delete(
                        path: Path,
                        mustExist: Boolean,
                    ) {
                        if (failDelete && path.name in blockedNames) {
                            throw IOException("cannot delete ${path.name}")
                        }
                        super.delete(path, mustExist)
                    }
                }
            val lockedStorage = OkioFileStorage(lockedDeleteFs, root)
            val lockedBridge = createLegacyDataStoreBridge(lockedStorage)

            val scope1 = CoroutineScope(PlatformDispatchers.IO + SupervisorJob())
            try {
                val store1 =
                    DataStoreFactory.create(
                        storage = createDataStoreStorage("settings.toml", TomlDocumentSerializer(), lockedStorage),
                        migrations = listOf(SettingsLegacyMigration(lockedBridge)),
                        scope = scope1,
                    )
                val appearanceStore1 = SectionDataStore(store1, AppearanceSectionCodec)
                val proxyStore1 = SectionDataStore(store1, ProxySettingsSectionCodec)

                assertEquals(Theme.DARK, appearanceStore1.data.first().toPatch()[AppearanceKeys.Theme])
                assertEquals(proxySettings, proxyStore1.data.first())
                assertFalse(fileStorage.exists(fileStorage.dataStoreFile("appearance_bag.pb")))
                assertTrue(fileStorage.exists(fileStorage.dataStoreFile("appearance_settings.pb")))
                assertTrue(fileStorage.exists(fileStorage.dataStoreFile("proxy_settings.pb")))

                // Clear both sections back to defaults so sparse encoding removes [appearance] and [proxy].
                appearanceStore1.updateData { AppearancePatch.EMPTY.toBag() }
                proxyStore1.updateData { ProxySettings() }
                assertFalse("appearance" in store1.data.first().root)
                assertFalse("proxy" in store1.data.first().root)
            } finally {
                scope1.coroutineContext.job.cancelAndJoin()
            }

            // Restart while v1 appearance and proxy .pb files still cannot be deleted: neither may resurrect.
            val scope2 = CoroutineScope(PlatformDispatchers.IO + SupervisorJob())
            try {
                val store2 =
                    DataStoreFactory.create(
                        storage = createDataStoreStorage("settings.toml", TomlDocumentSerializer(), lockedStorage),
                        migrations = listOf(SettingsLegacyMigration(lockedBridge)),
                        scope = scope2,
                    )
                assertEquals(
                    AppearancePatch.EMPTY,
                    SectionDataStore(store2, AppearanceSectionCodec)
                        .data
                        .first()
                        .toPatch(),
                )
                assertEquals(ProxySettings(), SectionDataStore(store2, ProxySettingsSectionCodec).data.first())
                assertTrue(fileStorage.exists(fileStorage.dataStoreFile("appearance_settings.pb")))
                assertTrue(fileStorage.exists(fileStorage.dataStoreFile("proxy_settings.pb")))
            } finally {
                scope2.coroutineContext.job.cancelAndJoin()
            }

            // Once deletion succeeds on a subsequent launch, cleanup removes the remaining stale .pb files.
            failDelete = false
            val scope3 = CoroutineScope(PlatformDispatchers.IO + SupervisorJob())
            try {
                val store3 =
                    DataStoreFactory.create(
                        storage = createDataStoreStorage("settings.toml", TomlDocumentSerializer(), lockedStorage),
                        migrations = listOf(SettingsLegacyMigration(lockedBridge)),
                        scope = scope3,
                    )
                assertEquals(
                    AppearancePatch.EMPTY,
                    SectionDataStore(store3, AppearanceSectionCodec)
                        .data
                        .first()
                        .toPatch(),
                )
                assertEquals(ProxySettings(), SectionDataStore(store3, ProxySettingsSectionCodec).data.first())
                assertFalse(fileStorage.exists(fileStorage.dataStoreFile("appearance_settings.pb")))
                assertFalse(fileStorage.exists(fileStorage.dataStoreFile("proxy_settings.pb")))
            } finally {
                scope3.coroutineContext.job.cancelAndJoin()
            }
        }

    @Serializable
    private data class LegacyFlareConfig(
        val serverUrl: String = "https://api.flareapp.moe",
    )

    @Serializable
    private data class LegacyAppSettingsWithTombstones(
        @ProtoNumber(2)
        val aiConfig: LegacyAiConfigWithTombstones = LegacyAiConfigWithTombstones(),
        @ProtoNumber(3)
        val language: String = "",
    )

    @Serializable
    private data class LegacyAiConfigWithTombstones(
        @ProtoNumber(1)
        val translation: Boolean = false,
        @ProtoNumber(2)
        val tldr: Boolean = false,
        @ProtoNumber(6)
        val preTranslation: Boolean = false,
    )

    private suspend fun seedPb(
        name: String,
        bytes: ByteArray,
    ) {
        fileStorage.write(fileStorage.dataStoreFile(name), bytes)
    }

    private fun createDocumentStore(
        fileName: String,
        migrations: List<DataMigration<TomlDocument>>,
        scope: CoroutineScope = storeScope,
    ): DataStore<TomlDocument> =
        DataStoreFactory.create(
            storage = createDataStoreStorage(fileName, TomlDocumentSerializer(), fileStorage),
            migrations = migrations,
            scope = scope,
        )
}

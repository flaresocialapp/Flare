package dev.dimension.flare.data.datastore

import androidx.room3.Room
import dev.dimension.flare.RobolectricTest
import dev.dimension.flare.common.PlatformDispatchers
import dev.dimension.flare.createTestFileSystem
import dev.dimension.flare.createTestRootPath
import dev.dimension.flare.data.database.cache.CacheDatabase
import dev.dimension.flare.data.database.createDatabaseDriver
import dev.dimension.flare.data.datasource.microblog.PostActionFamily
import dev.dimension.flare.data.datasource.microblog.PostActionLayoutConfig
import dev.dimension.flare.data.datastore.model.AccountSelectionPreferences
import dev.dimension.flare.data.datastore.model.AgentOpenAIApi
import dev.dimension.flare.data.datastore.model.AiPromptDefaults
import dev.dimension.flare.data.datastore.model.AiRequestHeader
import dev.dimension.flare.data.datastore.model.AppSettings
import dev.dimension.flare.data.datastore.model.ComposeConfigData
import dev.dimension.flare.data.datastore.model.HomeTimelinePosition
import dev.dimension.flare.data.datastore.model.HomeTimelinePreferences
import dev.dimension.flare.data.datastore.model.ImageTranslationConfig
import dev.dimension.flare.data.datastore.model.ImageTranslationProvider
import dev.dimension.flare.data.datastore.model.ImageTranslationProviderSettings
import dev.dimension.flare.data.datastore.model.TimelineAutoRefreshInterval
import dev.dimension.flare.data.datastore.toml.DefaultTomlCodec
import dev.dimension.flare.data.io.OkioFileStorage
import dev.dimension.flare.data.model.AppearanceSettings
import dev.dimension.flare.data.model.AvatarShape
import dev.dimension.flare.data.model.IconType
import dev.dimension.flare.data.model.LegacyAppearanceSettingsExport
import dev.dimension.flare.data.model.ProxyMode
import dev.dimension.flare.data.model.ProxyPolicy
import dev.dimension.flare.data.model.ProxyProfile
import dev.dimension.flare.data.model.ProxyProtocol
import dev.dimension.flare.data.model.ProxySettings
import dev.dimension.flare.data.model.SettingsExport
import dev.dimension.flare.data.model.Theme
import dev.dimension.flare.data.model.appearance.AppearanceKeys
import dev.dimension.flare.data.model.appearance.AppearancePatch
import dev.dimension.flare.data.model.appearance.PostLineSpacing
import dev.dimension.flare.data.model.appearance.toBag
import dev.dimension.flare.data.model.appearance.toPatch
import dev.dimension.flare.data.model.tab.GroupSource
import dev.dimension.flare.data.model.tab.TabSettingsV2
import dev.dimension.flare.data.model.tab.TimelineMergePolicy
import dev.dimension.flare.data.model.tab.TimelinePresentation
import dev.dimension.flare.data.model.tab.TimelineResolver
import dev.dimension.flare.data.model.tab.TimelineSlot
import dev.dimension.flare.data.model.tab.TimelineSlotContent
import dev.dimension.flare.data.model.tab.TimelineSourceRef
import dev.dimension.flare.data.model.tab.TimelineSpec
import dev.dimension.flare.data.platform.CommonTimelineSpecs
import dev.dimension.flare.data.repository.ProxyRepository
import dev.dimension.flare.data.repository.SettingsRepository
import dev.dimension.flare.deleteTestRootPath
import dev.dimension.flare.di.startKoin
import dev.dimension.flare.di.testSingle
import dev.dimension.flare.memoryDatabaseBuilder
import dev.dimension.flare.model.MicroBlogKey
import dev.dimension.flare.testPlatformRuntimeData
import dev.dimension.flare.ui.model.MangaReadingDirection
import dev.dimension.flare.ui.model.TimelineReadingPosition
import dev.dimension.flare.ui.model.UiIcon
import dev.dimension.flare.ui.model.UiText
import dev.dimension.flare.ui.model.UiTimelineV2
import dev.dimension.flare.ui.presenter.ExportSettingsPresenter
import dev.dimension.flare.ui.presenter.ImportSettingsPresenter
import dev.dimension.flare.unavailableAccountService
import kotlinx.collections.immutable.persistentListOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okio.Path
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UnifiedTomlSettingsIntegrationTest : RobolectricTest() {
    private val aliceKey = MicroBlogKey(id = "alice", host = "example.social")
    private val bobKey = MicroBlogKey(id = "bob", host = "example.social")
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun persistsAllSectionsIntoTwoCleanTomlFilesWithoutHexProtobuf() =
        runTest {
            val env = createEnvironment()
            val restartedRoots = mutableListOf<Path>()
            val restartedDbs = mutableListOf<CacheDatabase>()

            try {
                val expectedAppSettings = sampleAppSettings()
                val expectedAppearance = sampleAppearancePatch()
                val expectedTabs = sampleTabSettings()
                val proxyProfile =
                    ProxyProfile(
                        id = "work",
                        name = "Work Proxy",
                        protocol = ProxyProtocol.SOCKS5,
                        host = "127.0.0.1",
                        port = 1080,
                    )
                val expectedHomePrefs =
                    HomeTimelinePreferences(
                        selectedTabId = "slot-home",
                        positions =
                            mapOf(
                                "slot-home" to
                                    HomeTimelinePosition(
                                        sourceKey = "alice-home",
                                        position = TimelineReadingPosition(index = 12, offset = -18.5, itemKey = "post-42"),
                                        updatedAt = 1_700_000_000_123L,
                                    ),
                            ),
                    )
                val expectedNotificationPrefs = AccountSelectionPreferences(selectedAccountKey = aliceKey)
                val expectedDiscoverPrefs = AccountSelectionPreferences(selectedAccountKey = bobKey)
                val expectedComposeConfig =
                    ComposeConfigData(
                        visibility = UiTimelineV2.Post.Visibility.Followers,
                        lastAccounts = listOf(aliceKey, bobKey),
                    )
                val expectedOAuthPending =
                    PlatformOAuthPending(
                        platformId = "mastodon",
                        host = "example.social",
                        flowId = PlatformOAuthPending.DEFAULT_FLOW_ID,
                        createdAtEpochMillis = 1_700_000_005_000L,
                        attributes = mapOf("state" to "nonce-123", "pkce" to "verifier-456"),
                    )

                env.settingsRepository.updateAppSettings { expectedAppSettings }
                env.settingsRepository.replaceAppearance(expectedAppearance)
                env.settingsRepository.updateTabSettingsV2 { expectedTabs }
                env.proxyRepository.save(proxyProfile)
                env.proxyRepository.selectGlobal(ProxyPolicy(ProxyMode.PROXY, proxyProfile.id))
                env.proxyRepository.selectAccount(aliceKey, ProxyPolicy(ProxyMode.DIRECT))
                val expectedProxySettings = env.proxyRepository.settings.first()

                env.appDataStore.homeTimelinePreferences.updateData { expectedHomePrefs }
                env.appDataStore.notificationPreferences.updateData { expectedNotificationPrefs }
                env.appDataStore.discoverPreferences.updateData { expectedDiscoverPrefs }
                env.appDataStore.composeConfigData.updateData { expectedComposeConfig }
                env.oauthPendingRepository.save(expectedOAuthPending)

                val fileNames =
                    env.storage
                        .list(env.root)
                        .map { it.name }
                        .sorted()
                assertEquals(listOf("settings.toml", "state.toml"), fileNames)
                assertTrue(fileNames.none { it.endsWith(".pb") })

                val rawSettingsToml = env.readText("settings.toml")
                val rawStateToml = env.readText("state.toml")

                assertTrue(rawSettingsToml.contains("schema_version = 1"))
                assertTrue(rawSettingsToml.contains("[app]"))
                assertTrue(rawSettingsToml.contains("[appearance.app]"))
                assertTrue(rawSettingsToml.contains("[appearance.timeline]"))
                assertTrue(rawSettingsToml.contains("[tabs]"))
                assertTrue(rawSettingsToml.contains("[proxy]"))
                assertTrue(rawSettingsToml.contains("\"0xFF02EBD200000000\""))
                assertFalse(rawSettingsToml.contains("translation ="))
                assertFalse(rawSettingsToml.contains("preTranslation ="))
                assertFalse(rawSettingsToml.contains(AiPromptDefaults.TRANSLATE_PROMPT))

                val parsedSettings = DefaultTomlCodec.parse(rawSettingsToml)
                assertEquals(1L, parsedSettings["schema_version"]?.jsonPrimitive?.long)
                val appTable = assertIs<JsonObject>(parsedSettings["app"])
                val aiConfigTable = assertIs<JsonObject>(appTable["aiConfig"])
                assertFalse("translation" in aiConfigTable)
                assertFalse("preTranslation" in aiConfigTable)
                assertFalse("translatePrompt" in aiConfigTable)
                assertFalse("tldrPrompt" in aiConfigTable)
                assertIs<JsonObject>(appTable["translateConfig"])
                assertIs<JsonObject>(appTable["imageTranslationConfig"])
                assertIs<JsonObject>(appTable["mangaReaderConfig"])
                assertIs<JsonObject>(appTable["enabledTimelineProcessorPlugins"])

                val appearanceTable = assertIs<JsonObject>(parsedSettings["appearance"])
                val appearanceApp = assertIs<JsonObject>(appearanceTable["app"])
                val appearanceTimeline = assertIs<JsonObject>(appearanceTable["timeline"])
                assertEquals(JsonPrimitive("0xFF02EBD200000000"), appearanceApp["color_seed"])
                assertIs<JsonObject>(appearanceTimeline["post_action_layout"])

                val tabsTable = assertIs<JsonObject>(parsedSettings["tabs"])
                val outerSlots = assertIs<JsonArray>(tabsTable["homeSlots"])
                val outerGroup = outerSlots.single().jsonObject
                val innerChildren = outerGroup["content"]!!.jsonObject["children"]!!.jsonArray
                val nestedGroup = innerChildren.first().jsonObject
                val homeChild =
                    nestedGroup["content"]!!
                        .jsonObject["children"]!!
                        .jsonArray
                        .single()
                        .jsonObject
                val targetData =
                    assertIs<JsonObject>(
                        homeChild["content"]
                            ?.jsonObject
                            ?.get("target")
                            ?.jsonObject
                            ?.get("data"),
                    )
                val targetAccountKey = assertIs<JsonObject>(targetData["accountKey"])
                assertEquals(JsonPrimitive("alice"), targetAccountKey["id"])
                assertEquals(JsonPrimitive("example.social"), targetAccountKey["host"])
                val tabOverride = assertIs<JsonObject>(homeChild["presentation"]?.jsonObject?.get("appearanceOverride"))
                assertFalse("schemaVersion" in tabOverride)
                assertFalse("entries" in tabOverride)
                assertEquals(JsonPrimitive(false), tabOverride["timeline"]?.jsonObject?.get("show_media"))
                assertEquals(JsonPrimitive("0xFF02EBD200000000"), tabOverride["app"]?.jsonObject?.get("color_seed"))

                val proxyTable = assertIs<JsonObject>(parsedSettings["proxy"])
                val proxyAccounts = assertIs<JsonObject>(proxyTable["accounts"])
                val alicePolicy = assertIs<JsonObject>(proxyAccounts[aliceKey.toString()])
                assertEquals(JsonPrimitive("DIRECT"), alicePolicy["mode"])

                val parsedState = DefaultTomlCodec.parse(rawStateToml)
                assertEquals(1L, parsedState["schema_version"]?.jsonPrimitive?.long)
                assertIs<JsonObject>(parsedState["home_timeline"])
                assertIs<JsonObject>(parsedState["notification"])
                assertIs<JsonObject>(parsedState["discover"])
                assertIs<JsonObject>(parsedState["compose"])
                assertIs<JsonObject>(parsedState["oauth_pending"])

                val restarted = createRestartedEnvironment(env, restartedRoots, restartedDbs)
                assertEquals(expectedAppSettings, restarted.settingsRepository.appSettings.first())
                assertEquals(
                    expectedAppearance,
                    restarted.settingsRepository.appearanceBag
                        .first()
                        .toPatch(),
                )
                assertEquals(expectedTabs, restarted.settingsRepository.tabSettingsV2.first())
                assertEquals(expectedProxySettings, restarted.proxyRepository.settings.first())
                assertEquals(
                    expectedHomePrefs,
                    restarted.appDataStore.homeTimelinePreferences.data
                        .first(),
                )
                assertEquals(
                    expectedNotificationPrefs,
                    restarted.appDataStore.notificationPreferences.data
                        .first(),
                )
                assertEquals(
                    expectedDiscoverPrefs,
                    restarted.appDataStore.discoverPreferences.data
                        .first(),
                )
                assertEquals(
                    expectedComposeConfig,
                    restarted.appDataStore.composeConfigData.data
                        .first(),
                )
                assertEquals(
                    expectedOAuthPending,
                    restarted.oauthPendingRepository.get(
                        platformId = expectedOAuthPending.platformId,
                        host = expectedOAuthPending.host,
                        flowId = expectedOAuthPending.flowId,
                    ),
                )
            } finally {
                env.close()
                restartedDbs.forEach { it.close() }
                restartedRoots.forEach(::deleteTestRootPath)
            }
        }

    @Test
    fun handEditedCorruptFieldAndUnknownSectionRecoverCleanlyAcrossRestart() =
        runTest {
            val env = createEnvironment()
            val restartedRoots = mutableListOf<Path>()
            val restartedDbs = mutableListOf<CacheDatabase>()

            try {
                val validSlot = homeSlot("slot-valid")
                val initialSettings =
                    AppSettings(
                        language = "ja",
                        videoPlaybackSpeed = 1.5f,
                        homeTimelineAutoRefreshInterval = TimelineAutoRefreshInterval.FIFTEEN_MINUTES,
                        translateConfig =
                            AppSettings.TranslateConfig(
                                preTranslate = true,
                                provider = AppSettings.TranslateConfig.Provider.DeepL(apiKey = "deepl-key", usePro = true),
                            ),
                    )
                env.settingsRepository.updateAppSettings { initialSettings }
                env.settingsRepository.updateTabSettingsV2 { TabSettingsV2(homeSlots = listOf(validSlot)) }

                val originalRoot = DefaultTomlCodec.parse(env.readText("settings.toml"))
                val originalApp = originalRoot["app"]?.jsonObject ?: JsonObject(emptyMap())
                val originalTabs = originalRoot["tabs"]?.jsonObject ?: JsonObject(emptyMap())
                val originalSlots = originalTabs["homeSlots"]?.jsonArray ?: JsonArray(emptyList())

                val corruptSlot =
                    buildJsonObject {
                        put("id", "corrupt-slot")
                        putJsonObject("content") {
                            put("type", "unknown_type")
                        }
                    }
                val mutatedRoot =
                    JsonObject(
                        originalRoot +
                            mapOf(
                                "future_plugin" to buildJsonObject { put("flag", true) },
                                "app" to
                                    JsonObject(
                                        originalApp +
                                            mapOf(
                                                "futureFlag" to JsonPrimitive(42L),
                                                "videoPlaybackSpeed" to JsonPrimitive("broken"),
                                                "homeTimelineAutoRefreshInterval" to JsonPrimitive("INVALID"),
                                            ),
                                    ),
                                "tabs" to
                                    JsonObject(
                                        originalTabs + ("homeSlots" to JsonArray(originalSlots + corruptSlot)),
                                    ),
                            ),
                    )
                val injectedToml = DefaultTomlCodec.encode(mutatedRoot)
                assertTrue(injectedToml.contains("[future_plugin]"))
                assertTrue(injectedToml.contains("flag = true"))
                assertTrue(injectedToml.contains("futureFlag = 42"))

                val restartRoot1 = createTestRootPath()
                restartedRoots += restartRoot1
                val restartStorage1 = OkioFileStorage(createTestFileSystem(), restartRoot1)
                restartStorage1.write(restartStorage1.dataStoreFile("settings.toml"), injectedToml.encodeToByteArray())
                val restartDb1 = inMemoryCacheDatabase()
                restartedDbs += restartDb1
                val restartAppData1 = AppDataStore(restartStorage1)
                val restartSettingsRepo1 =
                    SettingsRepository(
                        fileStorage = restartStorage1,
                        appDataStore = restartAppData1,
                        timelineResolver = TimelineResolver(testPlatformRuntimeData(), unavailableAccountService()),
                        cacheDatabase = restartDb1,
                    )

                val recoveredApp = restartSettingsRepo1.appSettings.first()
                assertEquals("ja", recoveredApp.language)
                assertEquals(initialSettings.translateConfig, recoveredApp.translateConfig)
                assertEquals(1f, recoveredApp.videoPlaybackSpeed)
                assertEquals(TimelineAutoRefreshInterval.DISABLED, recoveredApp.homeTimelineAutoRefreshInterval)
                assertFalse(recoveredApp.mxgaEnabled)

                val recoveredTabs = restartSettingsRepo1.tabSettingsV2.first()
                assertEquals(listOf("slot-valid"), recoveredTabs.homeSlots.map { it.id })

                restartSettingsRepo1.updateAppSettings { copy(mxgaEnabled = true) }

                val afterWriteRaw = restartStorage1.read(restartStorage1.dataStoreFile("settings.toml")).decodeToString()
                assertTrue(afterWriteRaw.contains("[future_plugin]"))
                assertTrue(afterWriteRaw.contains("flag = true"))
                assertTrue(afterWriteRaw.contains("futureFlag = 42"))

                val afterWriteParsed = DefaultTomlCodec.parse(afterWriteRaw)
                assertEquals(
                    JsonPrimitive(true),
                    afterWriteParsed["future_plugin"]?.jsonObject?.get("flag"),
                )
                assertEquals(
                    JsonPrimitive(42L),
                    afterWriteParsed["app"]?.jsonObject?.get("futureFlag"),
                )
                assertEquals(
                    JsonPrimitive(true),
                    afterWriteParsed["app"]?.jsonObject?.get("mxgaEnabled"),
                )
            } finally {
                env.close()
                restartedDbs.forEach { it.close() }
                restartedRoots.forEach(::deleteTestRootPath)
            }
        }

    @Test
    fun syntaxCorruptSettingsTomlBacksUpAndRecoversWithoutAffectingStateToml() =
        runTest {
            val env = createEnvironment()
            val restartedRoots = mutableListOf<Path>()
            val restartedDbs = mutableListOf<CacheDatabase>()

            try {
                val savedHomePrefs =
                    HomeTimelinePreferences(
                        selectedTabId = "slot-home",
                        positions =
                            mapOf(
                                "slot-home" to
                                    HomeTimelinePosition(
                                        sourceKey = "alice-home",
                                        position = TimelineReadingPosition(index = 4, offset = -12.0, itemKey = "post-4"),
                                        updatedAt = 1_700_000_000_999L,
                                    ),
                            ),
                    )
                val savedNotificationPrefs = AccountSelectionPreferences(selectedAccountKey = aliceKey)
                val savedOAuth =
                    PlatformOAuthPending(
                        platformId = "mastodon",
                        host = "example.social",
                        createdAtEpochMillis = 1_700_000_010_000L,
                        attributes = mapOf("state" to "keep-me"),
                    )

                env.settingsRepository.updateAppSettings { copy(language = "ja") }
                env.appDataStore.homeTimelinePreferences.updateData { savedHomePrefs }
                env.appDataStore.notificationPreferences.updateData { savedNotificationPrefs }
                env.oauthPendingRepository.save(savedOAuth)

                val originalStateRaw = env.readText("state.toml")
                val corruptToml = "broken = \"unterminated"

                val restartRoot = createTestRootPath()
                restartedRoots += restartRoot
                val restartStorage = OkioFileStorage(createTestFileSystem(), restartRoot)
                restartStorage.write(restartStorage.dataStoreFile("settings.toml"), corruptToml.encodeToByteArray())
                restartStorage.write(restartStorage.dataStoreFile("state.toml"), originalStateRaw.encodeToByteArray())
                val restartDb = inMemoryCacheDatabase()
                restartedDbs += restartDb

                val restartAppData = AppDataStore(restartStorage)
                val restartSettingsRepo =
                    SettingsRepository(
                        fileStorage = restartStorage,
                        appDataStore = restartAppData,
                        timelineResolver = TimelineResolver(testPlatformRuntimeData(), unavailableAccountService()),
                        cacheDatabase = restartDb,
                    )
                val restartProxyRepo = ProxyRepository(restartAppData)
                val restartOAuthRepo = PlatformOAuthPendingRepository(restartAppData)

                assertEquals(AppSettings(), restartSettingsRepo.appSettings.first())
                assertEquals(
                    AppearancePatch.EMPTY,
                    restartSettingsRepo.appearanceBag
                        .first()
                        .toPatch(),
                )
                assertEquals(ProxySettings(), restartProxyRepo.settings.first())
                assertEquals(TabSettingsV2(), restartSettingsRepo.tabSettingsV2.first())

                val corruptBackupPath = restartStorage.dataStoreFile("settings.toml.corrupt")
                assertTrue(restartStorage.exists(corruptBackupPath))
                assertEquals(corruptToml, restartStorage.read(corruptBackupPath).decodeToString())

                assertEquals(originalStateRaw, restartStorage.read(restartStorage.dataStoreFile("state.toml")).decodeToString())
                assertEquals(savedHomePrefs, restartAppData.homeTimelinePreferences.data.first())
                assertEquals(savedNotificationPrefs, restartAppData.notificationPreferences.data.first())
                assertEquals(
                    savedOAuth,
                    restartOAuthRepo.get(savedOAuth.platformId, savedOAuth.host, savedOAuth.flowId),
                )

                restartSettingsRepo.updateAppSettings { copy(language = "fr") }
                val recoveredParsed =
                    DefaultTomlCodec.parse(
                        restartStorage
                            .read(restartStorage.dataStoreFile("settings.toml"))
                            .decodeToString(),
                    )
                assertEquals(JsonPrimitive("fr"), recoveredParsed["app"]?.jsonObject?.get("language"))
            } finally {
                env.close()
                restartedDbs.forEach { it.close() }
                restartedRoots.forEach(::deleteTestRootPath)
            }
        }

    @Test
    fun exportAndImportRoundTripWithLegacyAndNewJsonFormats() =
        runTest {
            val env = createEnvironment()

            try {
                startKoin {
                    modules(
                        module {
                            testSingle { env.settingsRepository }
                        },
                    )
                }
                val originalAppSettings = sampleAppSettings()
                val originalAppearance = sampleAppearancePatch()
                val originalTabs = sampleTabSettings()
                val proxyProfile =
                    ProxyProfile(
                        id = "home-proxy",
                        name = "Home",
                        protocol = ProxyProtocol.HTTPS,
                        host = "proxy.example.com",
                        port = 8443,
                    )
                val savedHomePrefs =
                    HomeTimelinePreferences(
                        selectedTabId = "slot-home",
                        positions =
                            mapOf(
                                "slot-home" to
                                    HomeTimelinePosition(
                                        sourceKey = "alice-home",
                                        position = TimelineReadingPosition(index = 3, offset = -6.0, itemKey = "post-3"),
                                        updatedAt = 1_700_000_020_000L,
                                    ),
                            ),
                    )

                env.settingsRepository.updateAppSettings { originalAppSettings }
                env.settingsRepository.replaceAppearance(originalAppearance)
                env.settingsRepository.updateTabSettingsV2 { originalTabs }
                env.proxyRepository.save(proxyProfile)
                env.proxyRepository.selectAccount(aliceKey, ProxyPolicy(ProxyMode.PROXY, proxyProfile.id))
                val expectedProxy = env.proxyRepository.settings.first()
                env.appDataStore.homeTimelinePreferences.updateData { savedHomePrefs }

                val stateTomlBefore = env.readText("state.toml")

                val exportedJson = ExportSettingsPresenter().export()
                assertFalse(exportedJson.contains("secret-main-header"))
                assertFalse(exportedJson.contains("secret-agent-header"))
                assertFalse(exportedJson.contains("secret-image-header"))
                val decodedExport = json.decodeFromString(SettingsExport.serializer(), exportedJson)
                val exportedMainOpenAi = assertIs<AppSettings.AiConfig.Type.OpenAI>(decodedExport.appSettings.aiConfig.type)
                assertTrue(exportedMainOpenAi.customHeaders.isEmpty())
                val exportedAgentOpenAi = assertNotNull(decodedExport.appSettings.aiConfig.agentType)
                assertTrue(exportedAgentOpenAi.customHeaders.isEmpty())
                val exportedImageConfig = decodedExport.appSettings.imageTranslationConfig
                assertTrue(exportedImageConfig.openAIHeaders.isEmpty())

                // Mutate importable settings while keeping rememberHomeTimelinePosition enabled so state.toml stays untouched.
                env.settingsRepository.updateAppSettings {
                    copy(
                        language = "de",
                        mxgaEnabled = false,
                        videoPlaybackSpeed = 1f,
                    )
                }
                env.settingsRepository.replaceAppearance(AppearancePatch.EMPTY)
                env.settingsRepository.updateTabSettingsV2 { TabSettingsV2() }

                ImportSettingsPresenter(exportedJson).import()

                val expectedAfterImport =
                    originalAppSettings.copy(
                        aiConfig =
                            originalAppSettings.aiConfig.copy(
                                type =
                                    (originalAppSettings.aiConfig.type as AppSettings.AiConfig.Type.OpenAI)
                                        .copy(customHeaders = emptyList()),
                                agentType = originalAppSettings.aiConfig.agentType?.copy(customHeaders = emptyList()),
                            ),
                        imageTranslationConfig = originalAppSettings.imageTranslationConfig.copy(openAIHeaders = emptyList()),
                    )
                assertEquals(expectedAfterImport, env.settingsRepository.appSettings.first())
                assertEquals(
                    originalAppearance,
                    env.settingsRepository.appearanceBag
                        .first()
                        .toPatch(),
                )
                assertEquals(originalTabs, env.settingsRepository.tabSettingsV2.first())
                assertEquals(expectedProxy, env.proxyRepository.settings.first())
                assertEquals(stateTomlBefore, env.readText("state.toml"))

                val rawSettingsAfterNewImport = env.readText("settings.toml")
                assertFalse(rawSettingsAfterNewImport.contains("translation ="))
                assertFalse(rawSettingsAfterNewImport.contains("preTranslation ="))
                assertFalse(rawSettingsAfterNewImport.contains(AiPromptDefaults.TRANSLATE_PROMPT))
                val parsedAfterNewImport = DefaultTomlCodec.parse(rawSettingsAfterNewImport)
                assertEquals(
                    JsonPrimitive("0xFF02EBD200000000"),
                    parsedAfterNewImport["appearance"]
                        ?.jsonObject
                        ?.get("app")
                        ?.jsonObject
                        ?.get("color_seed"),
                )
                assertIs<JsonObject>(parsedAfterNewImport["proxy"])

                // Legacy JSON import format (appearanceSettings + tabSettingsV2) with deprecated aiConfig tombstones.
                val legacyExport =
                    LegacyAppearanceSettingsExport(
                        appearanceSettings =
                            AppearanceSettings(
                                theme = Theme.LIGHT,
                                showNumbers = false,
                            ),
                        appSettings =
                            AppSettings(
                                version = "legacy-json",
                                language = "es",
                                rememberHomeTimelinePosition = true,
                            ),
                        tabSettingsV2 = TabSettingsV2(homeSlots = listOf(homeSlot("legacy-slot"))),
                    )
                val legacyJsonObj = json.encodeToJsonElement(LegacyAppearanceSettingsExport.serializer(), legacyExport).jsonObject
                val legacyAppSettingsObj = legacyJsonObj["appSettings"]!!.jsonObject
                val legacyWithTombstones =
                    JsonObject(
                        legacyJsonObj + (
                            "appSettings" to
                                JsonObject(
                                    legacyAppSettingsObj + (
                                        "aiConfig" to
                                            buildJsonObject {
                                                put("translation", true)
                                                put("preTranslation", true)
                                            }
                                    ),
                                )
                        ),
                    )

                ImportSettingsPresenter(json.encodeToString(JsonObject.serializer(), legacyWithTombstones)).import()

                assertEquals(
                    "legacy-json",
                    env.settingsRepository.appSettings
                        .first()
                        .version,
                )
                assertEquals(
                    "es",
                    env.settingsRepository.appSettings
                        .first()
                        .language,
                )
                assertEquals(
                    Theme.LIGHT,
                    env.settingsRepository.globalAppearance
                        .first()
                        .theme,
                )
                assertEquals(
                    false,
                    env.settingsRepository.timelineAppearance
                        .first()
                        .showNumbers,
                )
                assertEquals(
                    listOf("legacy-slot"),
                    env.settingsRepository.tabSettingsV2
                        .first()
                        .homeSlots
                        .map { it.id },
                )
                assertEquals(expectedProxy, env.proxyRepository.settings.first())
                assertEquals(stateTomlBefore, env.readText("state.toml"))

                val rawSettingsAfterLegacyImport = env.readText("settings.toml")
                assertFalse(rawSettingsAfterLegacyImport.contains("translation ="))
                assertFalse(rawSettingsAfterLegacyImport.contains("preTranslation ="))
                assertFalse(rawSettingsAfterLegacyImport.contains(AiPromptDefaults.TRANSLATE_PROMPT))
                val parsedAfterLegacyImport = DefaultTomlCodec.parse(rawSettingsAfterLegacyImport)
                assertEquals(
                    JsonPrimitive("LIGHT"),
                    parsedAfterLegacyImport["appearance"]
                        ?.jsonObject
                        ?.get("app")
                        ?.jsonObject
                        ?.get("theme"),
                )
                assertEquals(
                    JsonPrimitive(false),
                    parsedAfterLegacyImport["appearance"]
                        ?.jsonObject
                        ?.get("timeline")
                        ?.jsonObject
                        ?.get("show_numbers"),
                )
                val legacySlotTargetData =
                    parsedAfterLegacyImport["tabs"]
                        ?.jsonObject
                        ?.get("homeSlots")
                        ?.jsonArray
                        ?.single()
                        ?.jsonObject
                        ?.get("content")
                        ?.jsonObject
                        ?.get("target")
                        ?.jsonObject
                        ?.get("data")
                assertIs<JsonObject>(legacySlotTargetData)
                assertNull(
                    parsedAfterLegacyImport["app"]
                        ?.jsonObject
                        ?.get("aiConfig")
                        ?.jsonObject
                        ?.get("translation"),
                )
                assertNull(
                    parsedAfterLegacyImport["app"]
                        ?.jsonObject
                        ?.get("aiConfig")
                        ?.jsonObject
                        ?.get("preTranslation"),
                )
            } finally {
                stopKoin()
                env.close()
            }
        }

    private fun sampleAppSettings(): AppSettings =
        AppSettings(
            version = "2.5.0",
            language = "ja",
            aiConfig =
                AppSettings.AiConfig(
                    tldr = true,
                    type =
                        AppSettings.AiConfig.Type.OpenAI(
                            serverUrl = "https://ai.example.com/v1",
                            apiKey = "sk-main",
                            model = "gpt-test",
                            reasoningEffort = "medium",
                            extraBody = "{\"temperature\":0.2}",
                            contextWindow = 128_000,
                            customHeaders = listOf(AiRequestHeader(name = "X-Main-Auth", value = "secret-main-header")),
                        ),
                    agent = true,
                    agentType =
                        AppSettings.AiConfig.Type.OpenAI(
                            serverUrl = "https://agent.example.com/v1",
                            apiKey = "sk-agent",
                            model = "gpt-agent",
                            customHeaders = listOf(AiRequestHeader(name = "X-Agent-Auth", value = "secret-agent-header")),
                        ),
                    agentOpenAIApi = AgentOpenAIApi.Responses,
                ),
            translateConfig =
                AppSettings.TranslateConfig(
                    preTranslate = true,
                    provider = AppSettings.TranslateConfig.Provider.DeepL(apiKey = "deepl-key", usePro = true),
                    autoTranslateExcludedLanguages = listOf("ja", "en"),
                    preferPlatformTranslation = true,
                    showOriginalWithTranslation = true,
                ),
            mxgaEnabled = true,
            refreshHomeTimelineOnLaunch = false,
            homeTimelineAutoRefreshInterval = TimelineAutoRefreshInterval.THIRTY_MINUTES,
            rememberHomeTimelinePosition = true,
            imageTranslationConfig =
                ImageTranslationConfig(
                    provider = ImageTranslationProvider.OpenAIImages,
                    settings =
                        listOf(
                            ImageTranslationProviderSettings(
                                provider = ImageTranslationProvider.OpenAIImages,
                                values =
                                    mapOf(
                                        "baseUrl" to "https://images.example.com/v1",
                                        "apiKey" to "sk-image",
                                        "model" to "gpt-image-test",
                                    ),
                            ),
                        ),
                    useSharedAIConfig = false,
                    openAIHeaders = listOf(AiRequestHeader(name = "X-Image-Auth", value = "secret-image-header")),
                ),
            videoPlaybackSpeed = 1.5f,
            enabledTimelineProcessorPlugins =
                mapOf(
                    "plugin.example.filter" to setOf("https://plugin.example.com", "mediaNetwork"),
                ),
            mangaReaderConfig =
                AppSettings.MangaReaderConfig(
                    defaultDirection = MangaReadingDirection.Webtoon,
                    doublePageSpreadOnWideScreen = true,
                    spreadCoverSinglePage = false,
                    webtoonConstrainWidthOnWideScreen = false,
                    volumeKeysNavigation = true,
                ),
        )

    private fun sampleAppearancePatch(): AppearancePatch {
        val layout =
            PostActionLayoutConfig(
                enabled = true,
                primary = persistentListOf(PostActionFamily.Reply, PostActionFamily.Like),
                overflow = persistentListOf(PostActionFamily.Share),
                hidden = persistentListOf(PostActionFamily.Report),
            )
        return AppearancePatch.EMPTY
            .set(AppearanceKeys.Theme, Theme.DARK)
            .set(AppearanceKeys.ColorSeed, 0xFF02EBD200000000u)
            .set(AppearanceKeys.PostLineSpacing, PostLineSpacing.Wide)
            .set(AppearanceKeys.AvatarShape, AvatarShape.SQUARE)
            .set(AppearanceKeys.ShowMedia, false)
            .set(AppearanceKeys.PostActionLayout, layout)
    }

    private fun sampleTabSettings(): TabSettingsV2 {
        val overridePatch =
            AppearancePatch.EMPTY
                .set(AppearanceKeys.ShowMedia, false)
                .set(AppearanceKeys.ColorSeed, 0xFF02EBD200000000u)
        val homeSource = CommonTimelineSpecs.home.source(TimelineSpec.AccountBasedData(aliceKey))
        val homeChild =
            TimelineSlot(
                id = "slot-home",
                content = TimelineSlotContent.Source(homeSource),
                presentation =
                    TimelinePresentation(
                        titleOverride = "Alice Home",
                        appearanceOverride = overridePatch.toBag(),
                    ),
            )
        val innerGroup =
            TimelineSlot(
                id = "slot-inner-group",
                content =
                    TimelineSlotContent.Group(
                        children = listOf(homeChild),
                        source = GroupSource.Manual,
                        mergePolicy = TimelineMergePolicy.TimePerPage,
                    ),
            )
        val pluginChild =
            TimelineSlot(
                id = "slot-plugin",
                content =
                    TimelineSlotContent.Source(
                        TimelineSourceRef(
                            id = "plugin:example:feed:1",
                            specId = "plugin:example:feed",
                            title = UiText.Raw("Plugin Feed"),
                            icon = IconType.Material(UiIcon.Rss),
                            data = "0a0474657374",
                        ),
                    ),
            )
        val outerGroup =
            TimelineSlot(
                id = "slot-outer-group",
                content =
                    TimelineSlotContent.Group(
                        children = listOf(innerGroup, pluginChild),
                        source = GroupSource.Manual,
                        mergePolicy = TimelineMergePolicy.TimePerPage,
                    ),
            )
        return TabSettingsV2(homeSlots = listOf(outerGroup))
    }

    private fun homeSlot(id: String): TimelineSlot =
        TimelineSlot(
            id = id,
            content =
                TimelineSlotContent.Source(
                    CommonTimelineSpecs.home.source(TimelineSpec.AccountBasedData(aliceKey)),
                ),
        )

    private fun createEnvironment(): TestEnvironment {
        val root = createTestRootPath()
        val storage = OkioFileStorage(createTestFileSystem(), root)
        val cacheDb = inMemoryCacheDatabase()
        val appDataStore = AppDataStore(storage)
        val settingsRepository =
            SettingsRepository(
                fileStorage = storage,
                appDataStore = appDataStore,
                timelineResolver = TimelineResolver(testPlatformRuntimeData(), unavailableAccountService()),
                cacheDatabase = cacheDb,
            )
        val proxyRepository = ProxyRepository(appDataStore)
        val oauthPendingRepository = PlatformOAuthPendingRepository(appDataStore)
        return TestEnvironment(
            root = root,
            storage = storage,
            cacheDb = cacheDb,
            appDataStore = appDataStore,
            settingsRepository = settingsRepository,
            proxyRepository = proxyRepository,
            oauthPendingRepository = oauthPendingRepository,
        )
    }

    private fun createRestartedEnvironment(
        source: TestEnvironment,
        restartedRoots: MutableList<Path>,
        restartedDbs: MutableList<CacheDatabase>,
    ): TestEnvironment {
        val restartRoot = createTestRootPath()
        restartedRoots += restartRoot
        val restartStorage = OkioFileStorage(createTestFileSystem(), restartRoot)
        for (file in source.storage.list(source.root)) {
            restartStorage.write(
                restartStorage.dataStoreFile(file.name),
                source.storage.read(file),
            )
        }
        val restartDb = inMemoryCacheDatabase()
        restartedDbs += restartDb
        val restartAppDataStore = AppDataStore(restartStorage)
        return TestEnvironment(
            root = restartRoot,
            storage = restartStorage,
            cacheDb = restartDb,
            appDataStore = restartAppDataStore,
            settingsRepository =
                SettingsRepository(
                    fileStorage = restartStorage,
                    appDataStore = restartAppDataStore,
                    timelineResolver = TimelineResolver(testPlatformRuntimeData(), unavailableAccountService()),
                    cacheDatabase = restartDb,
                ),
            proxyRepository = ProxyRepository(restartAppDataStore),
            oauthPendingRepository = PlatformOAuthPendingRepository(restartAppDataStore),
        )
    }

    private fun inMemoryCacheDatabase(): CacheDatabase =
        Room
            .memoryDatabaseBuilder<CacheDatabase>()
            .setDriver(createDatabaseDriver())
            .setQueryCoroutineContext(PlatformDispatchers.IO)
            .build()

    private class TestEnvironment(
        val root: Path,
        val storage: OkioFileStorage,
        val cacheDb: CacheDatabase,
        val appDataStore: AppDataStore,
        val settingsRepository: SettingsRepository,
        val proxyRepository: ProxyRepository,
        val oauthPendingRepository: PlatformOAuthPendingRepository,
    ) {
        fun readText(fileName: String): String = storage.read(storage.dataStoreFile(fileName)).decodeToString()

        fun close() {
            cacheDb.close()
            deleteTestRootPath(root)
        }
    }
}

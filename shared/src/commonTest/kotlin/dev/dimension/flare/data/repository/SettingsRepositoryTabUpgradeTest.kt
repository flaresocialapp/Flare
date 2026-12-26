package dev.dimension.flare.data.repository

import androidx.room3.Room
import dev.dimension.flare.RobolectricTest
import dev.dimension.flare.common.PlatformDispatchers
import dev.dimension.flare.createTestFileSystem
import dev.dimension.flare.createTestRootPath
import dev.dimension.flare.data.database.cache.CacheDatabase
import dev.dimension.flare.data.database.createDatabaseDriver
import dev.dimension.flare.data.datastore.AppDataStore
import dev.dimension.flare.data.datastore.model.HomeTimelinePosition
import dev.dimension.flare.data.datastore.model.HomeTimelinePreferences
import dev.dimension.flare.data.datastore.toml.DefaultTomlCodec
import dev.dimension.flare.data.datastore.toml.StandardSectionCodec
import dev.dimension.flare.data.io.OkioFileStorage
import dev.dimension.flare.data.model.IconType
import dev.dimension.flare.data.model.tab.TabSettingsV2
import dev.dimension.flare.data.model.tab.TimelineResolver
import dev.dimension.flare.data.model.tab.TimelineSourceRef
import dev.dimension.flare.data.model.tab.TimelineSpec
import dev.dimension.flare.data.model.tab.TimelineSpecIds
import dev.dimension.flare.data.model.tab.toSlot
import dev.dimension.flare.deleteTestRootPath
import dev.dimension.flare.memoryDatabaseBuilder
import dev.dimension.flare.model.MicroBlogKey
import dev.dimension.flare.testPlatformRuntimeData
import dev.dimension.flare.ui.model.TimelineReadingPosition
import dev.dimension.flare.ui.model.UiIcon
import dev.dimension.flare.ui.model.UiText
import dev.dimension.flare.unavailableAccountService
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.encodeToByteArray
import kotlinx.serialization.encodeToHexString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.protobuf.ProtoBuf
import okio.FileHandle
import okio.FileMetadata
import okio.ForwardingFileSystem
import okio.Path
import okio.Sink
import okio.Source
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalSerializationApi::class)
class SettingsRepositoryTabUpgradeTest : RobolectricTest() {
    private val accountKey = MicroBlogKey(id = "alice", host = "example.social")

    @Test
    fun legacyHexTimelineSourceDataUpgradesToNativeTomlWithoutOpeningStateTomlOrClearingPositions() =
        runTest {
            val root = createTestRootPath()
            val baseFs = createTestFileSystem()
            val cacheDb = inMemoryCacheDatabase()
            var stateTomlOpens = 0
            val countingFs =
                object : ForwardingFileSystem(baseFs) {
                    private fun recordIfStateToml(file: Path) {
                        if (file.name == "state.toml") {
                            stateTomlOpens++
                        }
                    }

                    override fun source(file: Path): Source {
                        recordIfStateToml(file)
                        return super.source(file)
                    }

                    override fun sink(
                        file: Path,
                        mustCreate: Boolean,
                    ): Sink {
                        recordIfStateToml(file)
                        return super.sink(file, mustCreate)
                    }

                    override fun appendingSink(
                        file: Path,
                        mustExist: Boolean,
                    ): Sink {
                        recordIfStateToml(file)
                        return super.appendingSink(file, mustExist)
                    }

                    override fun openReadOnly(file: Path): FileHandle {
                        recordIfStateToml(file)
                        return super.openReadOnly(file)
                    }

                    override fun openReadWrite(
                        file: Path,
                        mustCreate: Boolean,
                        mustExist: Boolean,
                    ): FileHandle {
                        recordIfStateToml(file)
                        return super.openReadWrite(file, mustCreate, mustExist)
                    }

                    override fun metadataOrNull(path: Path): FileMetadata? {
                        recordIfStateToml(path)
                        return super.metadataOrNull(path)
                    }
                }
            val baseStorage = OkioFileStorage(baseFs, root)
            val storage = OkioFileStorage(countingFs, root)

            try {
                val homeData = TimelineSpec.AccountBasedData(accountKey)
                val legacyHex = ProtoBuf.encodeToHexString(TimelineSpec.AccountBasedData.serializer(), homeData)
                val tabId = "${TimelineSpecIds.COMMON_HOME}:$accountKey"
                val legacyTabs =
                    TabSettingsV2(
                        homeSlots =
                            listOf(
                                TimelineSourceRef(
                                    id = tabId,
                                    specId = TimelineSpecIds.COMMON_HOME,
                                    title = UiText.Raw("Home"),
                                    icon = IconType.Material(UiIcon.Home),
                                    data = legacyHex,
                                ).toSlot(),
                            ),
                    )
                baseStorage.write(
                    baseStorage.dataStoreFile("tab_settings_v2.pb"),
                    ProtoBuf.encodeToByteArray(legacyTabs),
                )

                val savedPosition =
                    HomeTimelinePosition(
                        sourceKey = "legacy-key",
                        position = TimelineReadingPosition(index = 7, offset = -24.5, itemKey = "post-77"),
                        updatedAt = 1_700_000_000_123L,
                    )
                val savedPrefs = HomeTimelinePreferences(positions = mapOf(tabId to savedPosition))
                val homeCodec =
                    StandardSectionCodec("home_timeline", HomeTimelinePreferences.serializer()) {
                        HomeTimelinePreferences()
                    }
                val stateDoc =
                    JsonObject(
                        mapOf(
                            "schema_version" to JsonPrimitive(1L),
                            homeCodec.sectionKey to homeCodec.encodeAndMerge(null, savedPrefs),
                        ),
                    )
                baseStorage.write(
                    baseStorage.dataStoreFile("state.toml"),
                    DefaultTomlCodec.encode(stateDoc).encodeToByteArray(),
                )

                val appDataStore = AppDataStore(storage)
                val resolver = TimelineResolver(testPlatformRuntimeData(), unavailableAccountService())
                val settingsRepository = SettingsRepository(storage, appDataStore, resolver, cacheDb)

                val tabs = settingsRepository.homeTimelineTabs.first()
                assertEquals(listOf(tabId), tabs.map { it.id })
                assertEquals(0, stateTomlOpens, "Reading homeTimelineTabs must never open state.toml")

                val rawSettingsToml = baseStorage.read(baseStorage.dataStoreFile("settings.toml")).decodeToString()
                assertFalse(rawSettingsToml.contains(legacyHex), "Expected legacy hex ProtoBuf data to be upgraded")
                val parsedSettingsToml = DefaultTomlCodec.parse(rawSettingsToml)
                val targetData = assertIs<JsonObject>(tomlSlotTargetData(parsedSettingsToml, tabId))
                val targetAccountKey = assertIs<JsonObject>(targetData["accountKey"])
                assertEquals(JsonPrimitive("alice"), targetAccountKey["id"])
                assertEquals(JsonPrimitive("example.social"), targetAccountKey["host"])

                assertEquals(
                    savedPrefs,
                    appDataStore.homeTimelinePreferences.data.first(),
                    "Saved scroll position in state.toml must remain untouched",
                )
            } finally {
                cacheDb.close()
                deleteTestRootPath(root)
            }
        }

    @Test
    fun unloadedPluginTabRemainsIntactDuringHexUpgrade() =
        runTest {
            val root = createTestRootPath()
            val storage = OkioFileStorage(createTestFileSystem(), root)
            val cacheDb = inMemoryCacheDatabase()

            try {
                val homeData = TimelineSpec.AccountBasedData(accountKey)
                val homeHex = ProtoBuf.encodeToHexString(TimelineSpec.AccountBasedData.serializer(), homeData)
                val homeTabId = "${TimelineSpecIds.COMMON_HOME}:$accountKey"
                val pluginHex = "0a0568656c6c6f"
                val pluginSource =
                    TimelineSourceRef(
                        id = "plugin-tab-1",
                        specId = "plugin:unknown:feed",
                        title = UiText.Raw("Plugin Feed"),
                        icon = IconType.Material(UiIcon.Rss),
                        data = pluginHex,
                    )
                val legacyTabs =
                    TabSettingsV2(
                        homeSlots =
                            listOf(
                                TimelineSourceRef(
                                    id = homeTabId,
                                    specId = TimelineSpecIds.COMMON_HOME,
                                    title = UiText.Raw("Home"),
                                    icon = IconType.Material(UiIcon.Home),
                                    data = homeHex,
                                ).toSlot(),
                                pluginSource.toSlot(),
                            ),
                    )
                storage.write(
                    storage.dataStoreFile("tab_settings_v2.pb"),
                    ProtoBuf.encodeToByteArray(legacyTabs),
                )

                val appDataStore = AppDataStore(storage)
                val resolver = TimelineResolver(testPlatformRuntimeData(), unavailableAccountService())
                val settingsRepository = SettingsRepository(storage, appDataStore, resolver, cacheDb)

                val tabs = settingsRepository.homeTimelineTabs.first()
                assertEquals(listOf(homeTabId, "plugin-tab-1"), tabs.map { it.id })

                val rawSettingsToml = storage.read(storage.dataStoreFile("settings.toml")).decodeToString()
                assertFalse(rawSettingsToml.contains(homeHex), "Built-in tab hex data should be upgraded")
                val parsedSettingsToml = DefaultTomlCodec.parse(rawSettingsToml)
                val homeTargetData = assertIs<JsonObject>(tomlSlotTargetData(parsedSettingsToml, homeTabId))
                val homeTargetAccountKey = assertIs<JsonObject>(homeTargetData["accountKey"])
                assertEquals(JsonPrimitive("alice"), homeTargetAccountKey["id"])
                assertEquals(JsonPrimitive("example.social"), homeTargetAccountKey["host"])
                val pluginTargetData = assertIs<JsonPrimitive>(tomlSlotTargetData(parsedSettingsToml, "plugin-tab-1"))
                assertTrue(pluginTargetData.isString, "Unregistered plugin tab data must remain a string")
                assertEquals(pluginHex, pluginTargetData.content)

                val persistedSlots = settingsRepository.tabSettingsV2.first().homeSlots
                val upgradedHome = persistedSlots.first { it.id == homeTabId }
                val preservedPlugin = persistedSlots.first { it.id == "plugin-tab-1" }
                val homeContent = upgradedHome.content as dev.dimension.flare.data.model.tab.TimelineSlotContent.Source
                val pluginContent = preservedPlugin.content as dev.dimension.flare.data.model.tab.TimelineSlotContent.Source
                assertTrue(
                    homeContent.source.data
                        .trimStart()
                        .startsWith("{"),
                )
                assertEquals(pluginSource, pluginContent.source)
            } finally {
                cacheDb.close()
                deleteTestRootPath(root)
            }
        }

    private fun tomlSlotTargetData(
        document: JsonObject,
        slotId: String,
    ): JsonElement? {
        val slots = assertIs<JsonArray>(document["tabs"]?.jsonObject?.get("homeSlots"))
        val slot =
            slots
                .map { it.jsonObject }
                .first { (it["id"] as? JsonPrimitive)?.content == slotId }
        return slot["content"]
            ?.jsonObject
            ?.get("target")
            ?.jsonObject
            ?.get("data")
    }

    private fun inMemoryCacheDatabase(): CacheDatabase =
        Room
            .memoryDatabaseBuilder<CacheDatabase>()
            .setDriver(createDatabaseDriver())
            .setQueryCoroutineContext(PlatformDispatchers.IO)
            .build()
}

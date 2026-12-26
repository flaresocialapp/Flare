package dev.dimension.flare.data.datastore.toml

import dev.dimension.flare.data.database.app.model.SubscriptionType
import dev.dimension.flare.data.datasource.microblog.PostActionFamily
import dev.dimension.flare.data.datasource.microblog.PostActionLayoutConfig
import dev.dimension.flare.data.datastore.model.AppSettings
import dev.dimension.flare.data.model.AllRssTimelineTabItem
import dev.dimension.flare.data.model.IconType
import dev.dimension.flare.data.model.ListTimelineTabItem
import dev.dimension.flare.data.model.Mastodon
import dev.dimension.flare.data.model.ProxyMode
import dev.dimension.flare.data.model.ProxyPolicy
import dev.dimension.flare.data.model.ProxyProfile
import dev.dimension.flare.data.model.ProxyProtocol
import dev.dimension.flare.data.model.ProxyRef
import dev.dimension.flare.data.model.ProxySettings
import dev.dimension.flare.data.model.RssTimelineTabItem
import dev.dimension.flare.data.model.SubscriptionTimelineTabItem
import dev.dimension.flare.data.model.TabMetaData
import dev.dimension.flare.data.model.Theme
import dev.dimension.flare.data.model.TitleType
import dev.dimension.flare.data.model.appearance.AppearanceBag
import dev.dimension.flare.data.model.appearance.AppearanceKeys
import dev.dimension.flare.data.model.appearance.AppearancePatch
import dev.dimension.flare.data.model.appearance.toBag
import dev.dimension.flare.data.model.appearance.toPatch
import dev.dimension.flare.data.model.tab.GroupSource
import dev.dimension.flare.data.model.tab.TabSettingsV2
import dev.dimension.flare.data.model.tab.TimelineMergePolicy
import dev.dimension.flare.data.model.tab.TimelinePresentation
import dev.dimension.flare.data.model.tab.TimelineSlot
import dev.dimension.flare.data.model.tab.TimelineSlotContent
import dev.dimension.flare.data.model.tab.TimelineSourceRef
import dev.dimension.flare.data.model.tab.TimelineSpec
import dev.dimension.flare.data.model.tab.toTimelineSlots
import dev.dimension.flare.data.platform.CommonTimelineSpecs
import dev.dimension.flare.model.AccountType
import dev.dimension.flare.model.MicroBlogKey
import dev.dimension.flare.ui.model.UiIcon
import dev.dimension.flare.ui.model.UiText
import dev.dimension.flare.ui.model.asType
import kotlinx.collections.immutable.persistentListOf
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.encodeToHexString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.protobuf.ProtoBuf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SectionCodecsTest {
    @Test
    fun appearanceSectionCodecEncodesNativeNestedTablesAndNoHexProtobuf() {
        val layout =
            PostActionLayoutConfig(
                enabled = true,
                primary = persistentListOf(PostActionFamily.Reply, PostActionFamily.Like),
                overflow = persistentListOf(PostActionFamily.Share),
                hidden = persistentListOf(PostActionFamily.Report),
            )
        val patch =
            AppearancePatch.EMPTY
                .set(AppearanceKeys.Theme, Theme.DARK)
                .set(AppearanceKeys.ColorSeed, 0xFF02EBD200000000u)
                .set(AppearanceKeys.ShowMedia, false)
                .set(AppearanceKeys.PostActionLayout, layout)

        val encoded = AppearanceSectionCodec.encodeAndMerge(existing = null, value = patch.toBag())

        assertEquals(JsonPrimitive("DARK"), encoded["app"]?.jsonObject?.get("theme"))
        assertEquals(JsonPrimitive("0xFF02EBD200000000"), encoded["app"]?.jsonObject?.get("color_seed"))
        assertEquals(JsonPrimitive(false), encoded["timeline"]?.jsonObject?.get("show_media"))
        assertIs<JsonObject>(encoded["timeline"]?.jsonObject?.get("post_action_layout"))

        val tomlText = DefaultTomlCodec.encode(buildJsonObject { put(AppearanceSectionCodec.sectionKey, encoded) })
        val parsed = DefaultTomlCodec.parse(tomlText)
        val roundTripped = AppearanceSectionCodec.decode(parsed[AppearanceSectionCodec.sectionKey]).toPatch()

        assertEquals(patch, roundTripped)
    }

    @Test
    fun appearanceColorSeedAcceptsHexHashDecimalAndIntegerAndFallsBackOnInvalid() {
        val validCases =
            listOf(
                JsonPrimitive("0xFF02EBD200000000") to 0xFF02EBD200000000uL,
                JsonPrimitive("#02ebd2") to 0x02EBD2uL,
                JsonPrimitive("191442") to 191442uL,
                JsonPrimitive(191442L) to 191442uL,
            )
        for ((input, expected) in validCases) {
            val section =
                buildJsonObject {
                    putJsonObject("app") {
                        put("theme", "DARK")
                        put("color_seed", input)
                    }
                }
            val patch = AppearanceSectionCodec.decode(section).toPatch()
            assertEquals(expected, patch[AppearanceKeys.ColorSeed], "Failed for $input")
            assertTrue(patch.contains(AppearanceKeys.ColorSeed), "Expected explicit entry for $input")
            assertEquals(Theme.DARK, patch[AppearanceKeys.Theme])
        }

        val invalidCases = listOf(JsonPrimitive("-5"), JsonPrimitive("not-a-color"))
        for (input in invalidCases) {
            val section =
                buildJsonObject {
                    putJsonObject("app") {
                        put("theme", "DARK")
                        put("color_seed", input)
                    }
                }
            val patch = AppearanceSectionCodec.decode(section).toPatch()
            assertEquals(AppearanceKeys.ColorSeed.default, patch[AppearanceKeys.ColorSeed], "Failed fallback for $input")
            assertFalse(patch.contains(AppearanceKeys.ColorSeed), "Invalid value $input should not be pinned as explicit")
            assertEquals(Theme.DARK, patch[AppearanceKeys.Theme])
        }
    }

    @Test
    fun appearanceSectionCodecSupportsFlatHandEditedKeysAndPreservesUnknownKeys() {
        val flatSection =
            buildJsonObject {
                put("app.theme", "LIGHT")
            }
        val flatDecoded = AppearanceSectionCodec.decode(flatSection).toPatch()
        assertEquals(Theme.LIGHT, flatDecoded[AppearanceKeys.Theme])

        val existing =
            buildJsonObject {
                putJsonObject("app") {
                    put("theme", "DARK")
                    put("future_app_key", "keep-app")
                }
                putJsonObject("timeline") {
                    put("show_media", false)
                    put("future_timeline_key", 42)
                }
                putJsonObject("future") {
                    put("nested_flag", true)
                }
            }

        val clearedPatch = AppearancePatch.EMPTY
        val merged = AppearanceSectionCodec.encodeAndMerge(existing = existing, value = clearedPatch.toBag())
        assertEquals(
            buildJsonObject {
                putJsonObject("app") {
                    put("future_app_key", "keep-app")
                }
                putJsonObject("timeline") {
                    put("future_timeline_key", 42)
                }
                putJsonObject("future") {
                    put("nested_flag", true)
                }
            },
            merged,
        )

        val existingOnlyKnown =
            buildJsonObject {
                putJsonObject("app") {
                    put("theme", "DARK")
                }
            }
        assertEquals(
            JsonObject(emptyMap()),
            AppearanceSectionCodec.encodeAndMerge(existing = existingOnlyKnown, value = clearedPatch.toBag()),
        )
    }

    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun timelineSpecSourceEncodesJsonAndDecodeAcceptsBothJsonAndLegacyHex() {
        val key = MicroBlogKey("alice", "example.social")
        val data = TimelineSpec.AccountBasedData(key)
        val source = CommonTimelineSpecs.home.source(data)

        assertTrue(source.data.trimStart().startsWith("{"), "Expected JSON payload, got: ${source.data}")
        assertEquals(key, CommonTimelineSpecs.home.decode(source.data).accountKey)

        val legacyHex = ProtoBuf.encodeToHexString(TimelineSpec.AccountBasedData.serializer(), data)
        assertFalse(legacyHex.trimStart().startsWith("{"))
        assertEquals(key, CommonTimelineSpecs.home.decode(legacyHex).accountKey)

        val migratedSlots =
            listOf(
                Mastodon.LocalTimelineTabItem(
                    account = AccountType.Specific(key),
                    metaData = TabMetaData(title = TitleType.Text("Local"), icon = UiIcon.Local.asType()),
                ),
                ListTimelineTabItem(
                    account = AccountType.Specific(key),
                    listId = "list-1",
                    metaData = TabMetaData(title = TitleType.Text("List"), icon = UiIcon.List.asType()),
                ),
                RssTimelineTabItem(
                    feedUrl = "https://example.com/feed.xml",
                    metaData = TabMetaData(title = TitleType.Text("RSS"), icon = UiIcon.Rss.asType()),
                ),
                AllRssTimelineTabItem(),
                SubscriptionTimelineTabItem(
                    subscriptionUrl = "https://example.social/public",
                    subscriptionType = SubscriptionType.MASTODON_PUBLIC,
                    favIcon = null,
                    metaData = TabMetaData(title = TitleType.Text("Sub"), icon = UiIcon.World.asType()),
                ),
            ).toTimelineSlots()

        assertEquals(5, migratedSlots.size)
        for (slot in migratedSlots) {
            val migratedSource = assertIs<TimelineSlotContent.Source>(slot.content).source
            assertTrue(
                migratedSource.data.trimStart().startsWith("{"),
                "Expected migrated JSON payload for ${migratedSource.specId}, got: ${migratedSource.data}",
            )
        }
    }

    @Test
    fun tabSettingsSectionCodecStoresSourceDataAndAppearanceOverrideAsNativeTables() {
        val key = MicroBlogKey("alice", "example.social")
        val homeSource = CommonTimelineSpecs.home.source(TimelineSpec.AccountBasedData(key))
        val overridePatch =
            AppearancePatch.EMPTY
                .set(AppearanceKeys.ShowMedia, false)
                .set(AppearanceKeys.ColorSeed, 0x02EBD2u)
        val childSourceSlot =
            TimelineSlot(
                id = "slot-home",
                content = TimelineSlotContent.Source(homeSource),
                presentation =
                    TimelinePresentation(
                        titleOverride = "Alice Home",
                        appearanceOverride = overridePatch.toBag(),
                    ),
            )
        val legacyPluginSlot =
            TimelineSlot(
                id = "slot-legacy-plugin",
                content =
                    TimelineSlotContent.Source(
                        TimelineSourceRef(
                            id = "plugin:example:feed:1",
                            specId = "plugin:example:feed",
                            title = UiText.Raw("Plugin"),
                            icon = IconType.Material(UiIcon.Rss),
                            data = "0a0474657374",
                        ),
                    ),
            )
        val groupSlot =
            TimelineSlot(
                id = "slot-group",
                content =
                    TimelineSlotContent.Group(
                        children = listOf(childSourceSlot, legacyPluginSlot),
                        source = GroupSource.Manual,
                        mergePolicy = TimelineMergePolicy.TimePerPage,
                    ),
            )
        val settings = TabSettingsV2(homeSlots = listOf(groupSlot))

        val encoded = TabSettingsSectionCodec.encodeAndMerge(existing = null, value = settings)
        val encodedGroup = (encoded["homeSlots"] as JsonArray)[0].jsonObject
        val encodedChildren = encodedGroup["content"]!!.jsonObject["children"] as JsonArray
        val encodedHomeSlot = encodedChildren[0].jsonObject
        val encodedLegacySlot = encodedChildren[1].jsonObject

        val encodedHomeData =
            encodedHomeSlot["content"]
                ?.jsonObject
                ?.get("target")
                ?.jsonObject
                ?.get("data")
        assertIs<JsonObject>(encodedHomeData)
        val encodedOverride = encodedHomeSlot["presentation"]?.jsonObject?.get("appearanceOverride")
        assertIs<JsonObject>(encodedOverride)
        assertEquals(JsonPrimitive(false), encodedOverride["timeline"]?.jsonObject?.get("show_media"))
        assertEquals(JsonPrimitive("0x000000000002EBD2"), encodedOverride["app"]?.jsonObject?.get("color_seed"))
        val encodedLegacyData =
            encodedLegacySlot["content"]
                ?.jsonObject
                ?.get("target")
                ?.jsonObject
                ?.get("data")
        assertEquals(
            JsonPrimitive("0a0474657374"),
            encodedLegacyData,
        )

        val tomlText = DefaultTomlCodec.encode(buildJsonObject { put(TabSettingsSectionCodec.sectionKey, encoded) })
        val parsed = DefaultTomlCodec.parse(tomlText)
        val decoded = TabSettingsSectionCodec.decode(parsed[TabSettingsSectionCodec.sectionKey])

        assertEquals(1, decoded.homeSlots.size)
        val decodedGroup = assertIs<TimelineSlotContent.Group>(decoded.homeSlots[0].content)
        assertEquals(2, decodedGroup.children.size)

        val decodedHome = decodedGroup.children[0]
        val decodedHomeSource = assertIs<TimelineSlotContent.Source>(decodedHome.content).source
        assertEquals(key, CommonTimelineSpecs.home.decode(decodedHomeSource.data).accountKey)
        assertEquals(overridePatch, decodedHome.presentation.appearance)

        val decodedLegacy = assertIs<TimelineSlotContent.Source>(decodedGroup.children[1].content).source
        assertEquals("0a0474657374", decodedLegacy.data)

        // Corrupt slot is dropped individually while valid sibling survives.
        val withCorruptSlot =
            buildJsonObject {
                putJsonArray("homeSlots") {
                    add(encodedGroup)
                    add(
                        buildJsonObject {
                            put("id", "corrupt")
                            putJsonObject("content") {
                                put("type", "unknown_type")
                            }
                        },
                    )
                }
            }
        val decodedWithCorrupt = TabSettingsSectionCodec.decode(withCorruptSlot)
        assertEquals(listOf("slot-group"), decodedWithCorrupt.homeSlots.map { it.id })

        // Legacy {"schemaVersion":2,"entries":{...}} hex AppearanceBag still decodes.
        val legacyBagJson = TolerantJsonCodec.json.encodeToJsonElement(AppearanceBag.serializer(), overridePatch.toBag())
        val legacyOverrideSlot =
            buildJsonObject {
                putJsonArray("homeSlots") {
                    add(
                        JsonObject(
                            encodedHomeSlot + (
                                "presentation" to
                                    JsonObject(
                                        encodedHomeSlot["presentation"]!!.jsonObject + ("appearanceOverride" to legacyBagJson),
                                    )
                            ),
                        ),
                    )
                }
            }
        val decodedLegacyOverride = TabSettingsSectionCodec.decode(legacyOverrideSlot)
        val decodedLegacySlot = decodedLegacyOverride.homeSlots.single()
        assertEquals(overridePatch, decodedLegacySlot.presentation.appearance)
    }

    @Test
    fun proxySettingsSectionCodecPreservesDottedAtAccountKeysAndNormalizesDanglingProxyIds() {
        val aliceKey = MicroBlogKey("alice", "example.social")
        val bobKey = MicroBlogKey("bob", "example.social")
        val validProfile = ProxyProfile("valid", "Work", ProxyProtocol.SOCKS5, "127.0.0.1", 1080)
        val settings =
            ProxySettings(
                profiles = listOf(validProfile),
                global = ProxyPolicy(ProxyMode.PROXY, validProfile.id),
                accounts =
                    mapOf(
                        aliceKey.toString() to ProxyPolicy(ProxyMode.DIRECT),
                        bobKey.toString() to ProxyPolicy(ProxyMode.PROXY, validProfile.id),
                    ),
            )

        val encoded = ProxySettingsSectionCodec.encodeAndMerge(existing = null, value = settings)
        val tomlText = DefaultTomlCodec.encode(buildJsonObject { put(ProxySettingsSectionCodec.sectionKey, encoded) })
        val parsed = DefaultTomlCodec.parse(tomlText)
        val roundTripped = ProxySettingsSectionCodec.decode(parsed[ProxySettingsSectionCodec.sectionKey])

        assertEquals(settings, roundTripped)
        assertEquals(ProxyMode.DIRECT, roundTripped.resolve(ProxyRef.Account(aliceKey)).mode)
        assertEquals(validProfile.connection(), roundTripped.resolve(ProxyRef.Account(bobKey)))

        val corruptProfileSection =
            buildJsonObject {
                putJsonArray("profiles") {
                    add(
                        buildJsonObject {
                            put("id", "bad")
                            put("name", "Broken")
                            put("protocol", "HTTPS")
                            put("host", "https://not-a-bare-host")
                            put("port", 8080)
                        },
                    )
                    add(
                        buildJsonObject {
                            put("id", "good")
                            put("name", "Good")
                            put("protocol", "SOCKS5")
                            put("host", "127.0.0.1")
                            put("port", 1080)
                        },
                    )
                }
                putJsonObject("global") {
                    put("mode", "PROXY")
                    put("proxyId", "bad")
                }
                putJsonObject("accounts") {
                    putJsonObject(aliceKey.toString()) {
                        put("mode", "PROXY")
                        put("proxyId", "bad")
                    }
                    putJsonObject(bobKey.toString()) {
                        put("mode", "PROXY")
                        put("proxyId", "good")
                    }
                }
            }

        val normalized = ProxySettingsSectionCodec.decode(corruptProfileSection)
        assertEquals(listOf("good"), normalized.profiles.map { it.id })
        assertEquals(ProxyPolicy(ProxyMode.SYSTEM), normalized.global)
        assertEquals(ProxyPolicy(ProxyMode.INHERIT), normalized.policy(aliceKey))
        assertEquals(ProxyMode.SYSTEM, normalized.resolve(ProxyRef.Account(aliceKey)).mode)
        assertEquals(ProxyMode.PROXY, normalized.resolve(ProxyRef.Account(bobKey)).mode)
    }

    @Test
    fun proxySettingsSectionCodecNormalizesInvalidModesAndPreservesGlobalModeWithUnknownNestedKey() {
        val aliceKey = MicroBlogKey("alice", "example.social")
        val bobKey = MicroBlogKey("bob", "example.social")

        // Illegal modes and stray proxyId are normalized.
        val illegalSection =
            buildJsonObject {
                putJsonObject("global") {
                    put("mode", "INHERIT")
                    put("proxyId", "stray")
                }
                putJsonObject("accounts") {
                    putJsonObject(aliceKey.toString()) {
                        put("mode", "SYSTEM")
                        put("proxyId", "stray")
                    }
                    putJsonObject(bobKey.toString()) {
                        put("mode", "DIRECT")
                        put("proxyId", "stray")
                    }
                }
            }

        val normalized = ProxySettingsSectionCodec.decode(illegalSection)
        assertEquals(ProxyPolicy(ProxyMode.SYSTEM), normalized.global)
        assertNull(normalized.global.proxyId)
        assertEquals(ProxyPolicy(ProxyMode.INHERIT), normalized.policy(aliceKey))
        assertNull(normalized.policy(aliceKey).proxyId)
        assertEquals(ProxyPolicy(ProxyMode.DIRECT), normalized.policy(bobKey))
        assertNull(normalized.policy(bobKey).proxyId)
        assertEquals(ProxyMode.SYSTEM, normalized.resolve(ProxyRef.Account(aliceKey)).mode)
        assertEquals(ProxyMode.DIRECT, normalized.resolve(ProxyRef.Account(bobKey)).mode)

        // Unknown nested key inside [proxy.global] when global is default SYSTEM keeps mode = "SYSTEM".
        val existingWithGlobalUnknown =
            buildJsonObject {
                putJsonObject("global") {
                    put("mode", "DIRECT")
                    put("future_global_key", "keep")
                }
            }
        val merged = ProxySettingsSectionCodec.encodeAndMerge(existingWithGlobalUnknown, ProxySettings())
        val mergedGlobal = assertNotNull(merged["global"]?.jsonObject)
        assertEquals(JsonPrimitive("keep"), mergedGlobal["future_global_key"])
        assertEquals(JsonPrimitive("SYSTEM"), mergedGlobal["mode"])

        val tomlText = DefaultTomlCodec.encode(buildJsonObject { put(ProxySettingsSectionCodec.sectionKey, merged) })
        val reparsed = DefaultTomlCodec.parse(tomlText)
        assertEquals(ProxyPolicy(ProxyMode.SYSTEM), ProxySettingsSectionCodec.decode(reparsed[ProxySettingsSectionCodec.sectionKey]).global)
        // Raw decoding via StandardSectionCodec also sees SYSTEM instead of INHERIT.
        val rawDecoded =
            StandardSectionCodec("proxy", ProxySettings.serializer()) { ProxySettings() }
                .decode(reparsed[ProxySettingsSectionCodec.sectionKey])
        assertEquals(ProxyPolicy(ProxyMode.SYSTEM), rawDecoded.global)
    }

    @Test
    fun appSettingsSectionCodecStripsDeprecatedAiConfigTombstonesAndPrunesEmptyAiConfig() {
        val existingOnlyTombstones =
            buildJsonObject {
                putJsonObject("aiConfig") {
                    put("translation", true)
                    put("preTranslation", true)
                }
                put("future_flag", true)
            }
        val pruned = AppSettingsSectionCodec.encodeAndMerge(existingOnlyTombstones, AppSettings(language = "ja"))
        assertFalse("aiConfig" in pruned)
        assertEquals(JsonPrimitive(true), pruned["future_flag"])
        assertEquals(JsonPrimitive("ja"), pruned["language"])

        val existingMixed =
            buildJsonObject {
                putJsonObject("aiConfig") {
                    put("translation", true)
                    put("preTranslation", true)
                    put("tldr", true)
                }
            }
        val keptActive = AppSettingsSectionCodec.encodeAndMerge(existingMixed, AppSettings(aiConfig = AppSettings.AiConfig(tldr = true)))
        val aiConfig = assertNotNull(keptActive["aiConfig"]?.jsonObject)
        assertEquals(JsonPrimitive(true), aiConfig["tldr"])
        assertFalse("translation" in aiConfig)
        assertFalse("preTranslation" in aiConfig)
    }
}

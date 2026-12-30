package dev.dimension.flare.data.datastore.toml

import dev.dimension.flare.common.ImmutableListSerializer
import dev.dimension.flare.common.ImmutableMapSerializer
import dev.dimension.flare.common.SerializableImmutableMap
import dev.dimension.flare.data.datasource.microblog.PostActionFamily
import dev.dimension.flare.data.datasource.microblog.PostActionLayoutConfig
import dev.dimension.flare.data.datastore.model.AppSettings
import dev.dimension.flare.data.datastore.model.HomeTimelinePosition
import dev.dimension.flare.data.datastore.model.HomeTimelinePreferences
import dev.dimension.flare.data.datastore.model.TimelineAutoRefreshInterval
import dev.dimension.flare.data.model.IconType
import dev.dimension.flare.data.model.ProxyMode
import dev.dimension.flare.data.model.ProxyPolicy
import dev.dimension.flare.data.model.ProxyProfile
import dev.dimension.flare.data.model.ProxyProtocol
import dev.dimension.flare.data.model.ProxySettings
import dev.dimension.flare.data.model.tab.GroupSource
import dev.dimension.flare.data.model.tab.TabSettingsV2
import dev.dimension.flare.data.model.tab.TimelineSlot
import dev.dimension.flare.data.model.tab.TimelineSlotContent
import dev.dimension.flare.data.model.tab.TimelineSourceRef
import dev.dimension.flare.model.MicroBlogKey
import dev.dimension.flare.ui.model.TimelineReadingPosition
import dev.dimension.flare.ui.model.UiIcon
import dev.dimension.flare.ui.model.UiText
import dev.dimension.flare.ui.model.asType
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlin.jvm.JvmInline
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TolerantJsonCodecTest {
    @Test
    fun missingOrCorruptAppSettingsVersionFallsBackToEmptyString() {
        val missingVersion =
            buildJsonObject {
                put("language", "ja")
            }
        val corruptVersion =
            buildJsonObject {
                put("version", 123)
                put("language", "ja")
            }

        val decodedMissing =
            TolerantJsonCodec.decodeTolerant(
                serializer = AppSettings.serializer(),
                element = missingVersion,
                defaultValue = { AppSettings() },
            )
        val decodedCorrupt =
            TolerantJsonCodec.decodeTolerant(
                serializer = AppSettings.serializer(),
                element = corruptVersion,
                defaultValue = { AppSettings() },
            )

        assertEquals("", decodedMissing.version)
        assertEquals("ja", decodedMissing.language)
        assertEquals("", decodedCorrupt.version)
        assertEquals("ja", decodedCorrupt.language)
    }

    @Test
    fun corruptPrimitiveAndRemovedEnumFallBackPerFieldOnly() {
        val element =
            buildJsonObject {
                put("videoPlaybackSpeed", "fast")
                put("homeTimelineAutoRefreshInterval", "TEN_YEARS")
                put("language", "zh-CN")
                put("mxgaEnabled", true)
            }

        val decoded =
            TolerantJsonCodec.decodeTolerant(
                serializer = AppSettings.serializer(),
                element = element,
                defaultValue = { AppSettings() },
            )

        assertEquals(1f, decoded.videoPlaybackSpeed)
        assertEquals(TimelineAutoRefreshInterval.DISABLED, decoded.homeTimelineAutoRefreshInterval)
        assertEquals("zh-CN", decoded.language)
        assertTrue(decoded.mxgaEnabled)
    }

    @Test
    fun strictPrimitiveValidationRejectsStringifiedNumbersAndBooleans() {
        val element =
            buildJsonObject {
                put("videoPlaybackSpeed", "1.5")
                put("mxgaEnabled", "true")
                put("refreshHomeTimelineOnLaunch", 1)
                put("language", "fr")
            }

        val decoded =
            TolerantJsonCodec.decodeTolerant(
                serializer = AppSettings.serializer(),
                element = element,
                defaultValue = { AppSettings() },
            )

        assertEquals(1f, decoded.videoPlaybackSpeed)
        assertFalse(decoded.mxgaEnabled)
        assertTrue(decoded.refreshHomeTimelineOnLaunch)
        assertEquals("fr", decoded.language)
    }

    @Test
    fun corruptPolymorphicFieldFallsBackWithoutLosingSiblingFields() {
        val element =
            buildJsonObject {
                putJsonObject("aiConfig") {
                    put("tldr", true)
                    put("translatePrompt", "custom")
                    putJsonObject("type") {
                        put("type", "UnknownProvider")
                    }
                }
            }

        val decoded =
            TolerantJsonCodec.decodeTolerant(
                serializer = AppSettings.serializer(),
                element = element,
                defaultValue = { AppSettings() },
            )

        assertEquals(AppSettings.AiConfig.Type.OpenAI("", "", ""), decoded.aiConfig.type)
        assertTrue(decoded.aiConfig.tldr)
        assertEquals("custom", decoded.aiConfig.translatePrompt)
    }

    @Test
    fun corruptListItemIsDroppedIndividually() {
        val linkDefaults =
            buildJsonObject {
                putJsonArray("rules") {
                    add(
                        buildJsonObject {
                            put("host", "example.com")
                            putJsonObject("method") {
                                put("type", "Browser")
                            }
                        },
                    )
                    add(
                        buildJsonObject {
                            put("host", "broken.example")
                            putJsonObject("method") {
                                put("type", "RemovedMethod")
                            }
                        },
                    )
                }
            }
        val decodedLinks =
            TolerantJsonCodec.decodeTolerant(
                serializer = AppSettings.LinkOpenDefaults.serializer(),
                element = linkDefaults,
                defaultValue = { AppSettings.LinkOpenDefaults() },
            )
        assertEquals(
            listOf(
                AppSettings.LinkOpenDefaults.Rule(
                    host = "example.com",
                    method = AppSettings.LinkOpenDefaults.Method.Browser,
                ),
            ),
            decodedLinks.rules,
        )

        val actionLayout =
            buildJsonObject {
                putJsonArray("primary") {
                    add(JsonPrimitive("Like"))
                    add(JsonPrimitive("REMOVED_ACTION"))
                    add(JsonPrimitive("Share"))
                }
            }
        val decodedLayout =
            TolerantJsonCodec.decodeTolerant(
                serializer = PostActionLayoutConfig.serializer(),
                element = actionLayout,
                defaultValue = { PostActionLayoutConfig.Default },
            )
        assertEquals(
            persistentListOf(PostActionFamily.Like, PostActionFamily.Share),
            decodedLayout.primary,
        )
    }

    @Test
    fun immutableDescriptorsExposeElementDescriptors() {
        val listDescriptor = ImmutableListSerializer(PostActionFamily.serializer()).descriptor
        assertEquals("kotlinx.serialization.immutable.ImmutableList", listDescriptor.serialName)
        assertEquals(StructureKind.LIST, listDescriptor.kind)
        assertEquals(SerialKind.ENUM, listDescriptor.getElementDescriptor(0).kind)

        val mapDescriptor =
            ImmutableMapSerializer(
                keySerializer = PostActionFamily.serializer(),
                valueSerializer = HomeTimelinePosition.serializer(),
            ).descriptor
        assertEquals("kotlinx.serialization.immutable.ImmutableMap", mapDescriptor.serialName)
        assertEquals(StructureKind.MAP, mapDescriptor.kind)
        assertEquals(SerialKind.ENUM, mapDescriptor.getElementDescriptor(0).kind)
        assertEquals(StructureKind.CLASS, mapDescriptor.getElementDescriptor(1).kind)
    }

    @Test
    fun corruptMapEntryIsDroppedIndividually() {
        val element =
            buildJsonObject {
                put("selectedTabId", "tab-1")
                putJsonObject("positions") {
                    putJsonObject("valid") {
                        put("sourceKey", "home")
                        putJsonObject("position") {
                            put("index", 5)
                            put("offset", 12.5)
                        }
                        put("updatedAt", 100L)
                    }
                    putJsonObject("corrupt") {
                        put("sourceKey", "broken")
                        putJsonObject("position") {
                            put("offset", 4.0)
                        }
                        put("updatedAt", 200L)
                    }
                }
            }

        val decoded =
            TolerantJsonCodec.decodeTolerant(
                serializer = HomeTimelinePreferences.serializer(),
                element = element,
                defaultValue = { HomeTimelinePreferences() },
            )

        assertEquals("tab-1", decoded.selectedTabId)
        assertEquals(
            mapOf(
                "valid" to
                    HomeTimelinePosition(
                        sourceKey = "home",
                        position = TimelineReadingPosition(index = 5, offset = 12.5),
                        updatedAt = 100L,
                    ),
            ),
            decoded.positions,
        )
    }

    @Test
    fun corruptImmutableMapEntryIsDroppedIndividually() {
        val element =
            buildJsonObject {
                putJsonObject("entries") {
                    put("Like", 1)
                    put("REMOVED_ACTION", 2)
                    put("Share", "bad")
                }
            }

        val decoded =
            TolerantJsonCodec.decodeTolerant(
                serializer = ImmutableMapHolder.serializer(),
                element = element,
                defaultValue = { ImmutableMapHolder() },
            )

        assertEquals(persistentMapOf(PostActionFamily.Like to 1), decoded.entries)
    }

    @Test
    fun inlineValueClassFieldIsValidatedAndIsolated() {
        val valid = buildJsonObject { put("tag", "hello") }
        val invalid = buildJsonObject { put("tag", 42) }

        val decodedValid =
            TolerantJsonCodec.decodeTolerant(
                serializer = InlineHolder.serializer(),
                element = valid,
                defaultValue = { InlineHolder() },
            )
        val decodedInvalid =
            TolerantJsonCodec.decodeTolerant(
                serializer = InlineHolder.serializer(),
                element = invalid,
                defaultValue = { InlineHolder() },
            )

        assertEquals(InlineTag("hello"), decodedValid.tag)
        assertEquals(InlineTag("default"), decodedInvalid.tag)
    }

    @Test
    fun recursiveTimelineSlotDropsOnlyCorruptChild() {
        val validChild =
            TimelineSlot(
                id = "child-valid",
                content =
                    TimelineSlotContent.Source(
                        source =
                            TimelineSourceRef(
                                id = "src-1",
                                specId = "home",
                                title = UiText.Raw("Home"),
                                icon = UiIcon.Home.asType(),
                                data = "{}",
                            ),
                    ),
            )
        val group =
            TimelineSlot(
                id = "group-1",
                content =
                    TimelineSlotContent.Group(
                        children = listOf(validChild),
                        source = GroupSource.Manual,
                    ),
            )
        val baseJson = TolerantJsonCodec.encodeSparse(TabSettingsV2.serializer(), TabSettingsV2(homeSlots = listOf(group)))
        val slots = baseJson["homeSlots"] as JsonArray
        val groupObj = slots[0].jsonObject
        val contentObj = groupObj["content"]!!.jsonObject
        val children = contentObj["children"] as JsonArray
        val corruptedSlotJson =
            buildJsonObject {
                putJsonArray("homeSlots") {
                    add(
                        JsonObject(
                            groupObj + (
                                "content" to
                                    JsonObject(
                                        contentObj + (
                                            "children" to
                                                JsonArray(
                                                    children +
                                                        buildJsonObject {
                                                            put("id", "child-corrupt")
                                                            putJsonObject("content") {
                                                                put("type", "nonexistent")
                                                            }
                                                        },
                                                )
                                        ),
                                    )
                            ),
                        ),
                    )
                }
            }

        val decoded =
            TolerantJsonCodec.decodeTolerant(
                serializer = TabSettingsV2.serializer(),
                element = corruptedSlotJson,
                defaultValue = { TabSettingsV2() },
            )

        assertEquals(1, decoded.homeSlots.size)
        val decodedGroup = assertIs<TimelineSlotContent.Group>(decoded.homeSlots[0].content)
        assertEquals(listOf("child-valid"), decodedGroup.children.map { it.id })
    }

    @Test
    fun encodeSparseOmitsDefaultsDeprecatedTombstonesAndDefaultPrompts() {
        val encoded = TolerantJsonCodec.encodeSparse(AppSettings.serializer(), AppSettings(language = "en"))

        assertEquals(buildJsonObject { put("language", "en") }, encoded)
        assertFalse(encoded.containsKey("version"))
        assertFalse(encoded.containsKey("aiConfig"))
        assertFalse(encoded.containsKey("translation"))
        assertFalse(encoded.containsKey("preTranslation"))
        assertFalse(encoded.containsKey("translatePrompt"))
        assertFalse(encoded.containsKey("tldrPrompt"))

        val withAiFlag =
            TolerantJsonCodec.encodeSparse(
                AppSettings.serializer(),
                AppSettings(aiConfig = AppSettings.AiConfig(tldr = true)),
            )
        assertEquals(
            buildJsonObject {
                putJsonObject("aiConfig") {
                    put("tldr", true)
                }
            },
            withAiFlag,
        )
    }

    @Test
    fun mergePreservingUnknownKeysRetainsUnknownTopLevelNestedAndDefaultSubtableKeys() {
        // 1. Unknown keys survive at root, inside [app.aiConfig], and when all known aiConfig fields revert to defaults.
        val existingWithUnknowns =
            buildJsonObject {
                put("futureRootKey", "keep-root")
                put("language", "ja")
                putJsonObject("aiConfig") {
                    put("tldr", true)
                    put("futureAiKey", "keep-ai")
                }
            }
        val encodedDefaultAi = TolerantJsonCodec.encodeSparse(AppSettings.serializer(), AppSettings(language = "en"))
        val mergedWithUnknowns =
            TolerantJsonCodec.mergePreservingUnknownKeys(
                existing = existingWithUnknowns,
                encoded = encodedDefaultAi,
                descriptor = AppSettings.serializer().descriptor,
            )
        assertEquals(
            buildJsonObject {
                put("futureRootKey", "keep-root")
                put("language", "en")
                putJsonObject("aiConfig") {
                    put("futureAiKey", "keep-ai")
                }
            },
            mergedWithUnknowns,
        )

        // 2. Drops a nested sub-table completely once it has neither non-default known keys nor unknown keys.
        val existingWithoutUnknowns =
            buildJsonObject {
                putJsonObject("aiConfig") {
                    put("tldr", true)
                }
            }
        val mergedEmpty =
            TolerantJsonCodec.mergePreservingUnknownKeys(
                existing = existingWithoutUnknowns,
                encoded = TolerantJsonCodec.encodeSparse(AppSettings.serializer(), AppSettings()),
                descriptor = AppSettings.serializer().descriptor,
            )
        assertEquals(JsonObject(emptyMap()), mergedEmpty)

        // 3. Clears explicitly nulled optional fields (agentType = null, selectedTabId = null).
        val agentOpenAi = AppSettings.AiConfig.Type.OpenAI("https://example.com", "key", "model")
        val existingAgent =
            TolerantJsonCodec.encodeSparse(
                AppSettings.serializer(),
                AppSettings(aiConfig = AppSettings.AiConfig(agentType = agentOpenAi)),
            )
        val mergedClearedAgent =
            TolerantJsonCodec.mergePreservingUnknownKeys(
                existing = existingAgent,
                encoded = TolerantJsonCodec.encodeSparse(AppSettings.serializer(), AppSettings()),
                descriptor = AppSettings.serializer().descriptor,
            )
        assertFalse(mergedClearedAgent.containsKey("aiConfig"))

        val existingHome =
            buildJsonObject {
                put("selectedTabId", "tab-1")
                put("futureHomeKey", 7)
            }
        val mergedClearedTab =
            TolerantJsonCodec.mergePreservingUnknownKeys(
                existing = existingHome,
                encoded = TolerantJsonCodec.encodeSparse(HomeTimelinePreferences.serializer(), HomeTimelinePreferences()),
                descriptor = HomeTimelinePreferences.serializer().descriptor,
            )
        assertEquals(buildJsonObject { put("futureHomeKey", 7) }, mergedClearedTab)
        assertNull(mergedClearedTab["selectedTabId"])

        // 4. Replaces dynamic MAP and LIST cleanly so intentional deletions persist.
        val existingProxy =
            buildJsonObject {
                putJsonArray("profiles") {
                    add(
                        TolerantJsonCodec.encodeSparse(
                            ProxyProfile.serializer(),
                            ProxyProfile("p1", "One", ProxyProtocol.HTTPS, "127.0.0.1", 8080),
                        ),
                    )
                    add(
                        TolerantJsonCodec.encodeSparse(
                            ProxyProfile.serializer(),
                            ProxyProfile("p2", "Two", ProxyProtocol.SOCKS5, "127.0.0.1", 1080),
                        ),
                    )
                }
                putJsonObject("accounts") {
                    put(
                        "a@host",
                        TolerantJsonCodec.encodeSparse(
                            ProxyPolicy.serializer(),
                            ProxyPolicy(ProxyMode.PROXY, "p1"),
                        ),
                    )
                    put(
                        "b@host",
                        TolerantJsonCodec.encodeSparse(
                            ProxyPolicy.serializer(),
                            ProxyPolicy(ProxyMode.DIRECT),
                        ),
                    )
                }
            }
        val updatedProxy =
            ProxySettings(
                profiles = listOf(ProxyProfile("p2", "Two", ProxyProtocol.SOCKS5, "127.0.0.1", 1080)),
                accounts = mapOf("b@host" to ProxyPolicy(ProxyMode.DIRECT)),
            )
        val mergedProxy =
            TolerantJsonCodec.mergePreservingUnknownKeys(
                existing = existingProxy,
                encoded = TolerantJsonCodec.encodeSparse(ProxySettings.serializer(), updatedProxy),
                descriptor = ProxySettings.serializer().descriptor,
            )
        assertEquals(
            updatedProxy,
            TolerantJsonCodec.decodeTolerant(ProxySettings.serializer(), mergedProxy) { ProxySettings() },
        )

        val existingAppWithPluginsAndPositions =
            buildJsonObject {
                putJsonObject("enabledTimelineProcessorPlugins") {
                    putJsonArray("plugin.a") { add(JsonPrimitive("https://a.example")) }
                    putJsonArray("plugin.b") { add(JsonPrimitive("https://b.example")) }
                }
            }
        val mergedPlugins =
            TolerantJsonCodec.mergePreservingUnknownKeys(
                existing = existingAppWithPluginsAndPositions,
                encoded =
                    TolerantJsonCodec.encodeSparse(
                        AppSettings.serializer(),
                        AppSettings(enabledTimelineProcessorPlugins = mapOf("plugin.b" to setOf("https://b.example"))),
                    ),
                descriptor = AppSettings.serializer().descriptor,
            )
        assertEquals(
            mapOf("plugin.b" to setOf("https://b.example")),
            TolerantJsonCodec.decodeTolerant(AppSettings.serializer(), mergedPlugins) { AppSettings() }.enabledTimelineProcessorPlugins,
        )

        val existingPositions =
            buildJsonObject {
                putJsonObject("positions") {
                    put(
                        "slot-a",
                        TolerantJsonCodec.encodeSparse(
                            HomeTimelinePosition.serializer(),
                            HomeTimelinePosition("a", TimelineReadingPosition(1, 0.0), 1L),
                        ),
                    )
                    put(
                        "slot-b",
                        TolerantJsonCodec.encodeSparse(
                            HomeTimelinePosition.serializer(),
                            HomeTimelinePosition("b", TimelineReadingPosition(2, 0.0), 2L),
                        ),
                    )
                }
            }
        val mergedPositions =
            TolerantJsonCodec.mergePreservingUnknownKeys(
                existing = existingPositions,
                encoded =
                    TolerantJsonCodec.encodeSparse(
                        HomeTimelinePreferences.serializer(),
                        HomeTimelinePreferences(
                            positions = mapOf("slot-b" to HomeTimelinePosition("b", TimelineReadingPosition(2, 0.0), 2L)),
                        ),
                    ),
                descriptor = HomeTimelinePreferences.serializer().descriptor,
            )
        assertEquals(
            setOf("slot-b"),
            mergedPositions["positions"]!!.jsonObject.keys,
        )

        val slotA =
            TimelineSlot(
                id = "slot-a",
                content =
                    TimelineSlotContent.Source(
                        TimelineSourceRef("src-a", "home", UiText.Raw("A"), IconType.Url("https://a.example/i.png"), "{}"),
                    ),
            )
        val slotB =
            TimelineSlot(
                id = "slot-b",
                content =
                    TimelineSlotContent.Source(
                        TimelineSourceRef("src-b", "local", UiText.Raw("B"), UiIcon.Home.asType(), "{}"),
                    ),
            )
        val existingTabs = TolerantJsonCodec.encodeSparse(TabSettingsV2.serializer(), TabSettingsV2(listOf(slotA, slotB)))
        val mergedTabs =
            TolerantJsonCodec.mergePreservingUnknownKeys(
                existing = existingTabs,
                encoded = TolerantJsonCodec.encodeSparse(TabSettingsV2.serializer(), TabSettingsV2(listOf(slotB))),
                descriptor = TabSettingsV2.serializer().descriptor,
            )
        assertEquals(
            listOf("slot-b"),
            TolerantJsonCodec.decodeTolerant(TabSettingsV2.serializer(), mergedTabs) { TabSettingsV2() }.homeSlots.map { it.id },
        )

        // 5. PolymorphicKind.SEALED replaces cleanly when discriminator changes, preserves unknown keys when unchanged.
        val deepL = AppSettings.TranslateConfig.Provider.DeepL(apiKey = "dl-key", usePro = true)
        val googleCloud = AppSettings.TranslateConfig.Provider.GoogleCloud(apiKey = "gc-key")
        val deepLJson =
            TolerantJsonCodec.encodeSparse(
                AppSettings.serializer(),
                AppSettings(translateConfig = AppSettings.TranslateConfig(provider = deepL)),
            )
        val deepLProviderWithUnknown =
            JsonObject(deepLJson["translateConfig"]!!.jsonObject["provider"]!!.jsonObject + ("futureProviderKey" to JsonPrimitive("keep")))
        val existingDeepL =
            buildJsonObject {
                putJsonObject("translateConfig") {
                    put("provider", deepLProviderWithUnknown)
                }
            }

        val mergedSameProvider =
            TolerantJsonCodec.mergePreservingUnknownKeys(
                existing = existingDeepL,
                encoded =
                    TolerantJsonCodec.encodeSparse(
                        AppSettings.serializer(),
                        AppSettings(
                            translateConfig =
                                AppSettings.TranslateConfig(
                                    provider = AppSettings.TranslateConfig.Provider.DeepL(apiKey = "dl-key-2", usePro = false),
                                ),
                        ),
                    ),
                descriptor = AppSettings.serializer().descriptor,
            )
        val sameProviderObj = mergedSameProvider["translateConfig"]!!.jsonObject["provider"]!!.jsonObject
        assertEquals("keep", sameProviderObj["futureProviderKey"]?.jsonPrimitive?.content)
        assertEquals("dl-key-2", sameProviderObj["apiKey"]?.jsonPrimitive?.content)
        assertFalse(sameProviderObj.containsKey("usePro"))

        val mergedSwitchedProvider =
            TolerantJsonCodec.mergePreservingUnknownKeys(
                existing = existingDeepL,
                encoded =
                    TolerantJsonCodec.encodeSparse(
                        AppSettings.serializer(),
                        AppSettings(translateConfig = AppSettings.TranslateConfig(provider = googleCloud)),
                    ),
                descriptor = AppSettings.serializer().descriptor,
            )
        val switchedProviderObj = mergedSwitchedProvider["translateConfig"]!!.jsonObject["provider"]!!.jsonObject
        val googleCloudSerialName =
            AppSettings.TranslateConfig.Provider.GoogleCloud
                .serializer()
                .descriptor
                .serialName
        assertEquals(
            googleCloudSerialName,
            switchedProviderObj["type"]?.jsonPrimitive?.content,
        )
        assertEquals("gc-key", switchedProviderObj["apiKey"]?.jsonPrimitive?.content)
        assertFalse(switchedProviderObj.containsKey("usePro"))
        assertFalse(switchedProviderObj.containsKey("futureProviderKey"))
    }

    @Test
    fun switchingSealedFieldBackToDefaultClearsOldSubtypeCleanly() {
        val onDeviceEncoded =
            TolerantJsonCodec.encodeSparse(
                AppSettings.serializer(),
                AppSettings(aiConfig = AppSettings.AiConfig(type = AppSettings.AiConfig.Type.OnDevice)),
            )
        val existingAiConfig = onDeviceEncoded["aiConfig"]!!.jsonObject
        val existing =
            buildJsonObject {
                putJsonObject("aiConfig") {
                    for ((key, value) in existingAiConfig) {
                        if (key == "type") {
                            put("type", JsonObject(value.jsonObject + ("futureOnDeviceKey" to JsonPrimitive("stale"))))
                        } else {
                            put(key, value)
                        }
                    }
                    put("futureAiKey", "keep-me")
                }
            }

        val merged =
            TolerantJsonCodec.mergePreservingUnknownKeys(
                existing = existing,
                encoded = TolerantJsonCodec.encodeSparse(AppSettings.serializer(), AppSettings()),
                descriptor = AppSettings.serializer().descriptor,
            )

        assertEquals(
            buildJsonObject {
                putJsonObject("aiConfig") {
                    put("futureAiKey", "keep-me")
                }
            },
            merged,
        )
        assertFalse(merged["aiConfig"]!!.jsonObject.containsKey("type"))
        val decoded = TolerantJsonCodec.decodeTolerant(AppSettings.serializer(), merged) { AppSettings() }
        assertEquals(AppSettings.AiConfig.Type.OpenAI("", "", ""), decoded.aiConfig.type)
    }

    @Test
    fun requiredNullableCorruptFieldSubstitutesNull() {
        val element =
            buildJsonObject {
                put("requiredNullable", 123)
            }
        val decoded =
            TolerantJsonCodec.decodeTolerant(
                serializer = RequiredNullableHolder.serializer(),
                element = element,
                defaultValue = { RequiredNullableHolder("fallback") },
            )
        assertNull(decoded.requiredNullable)
    }

    @Test
    fun nullRootElementFallsBackToDefault() {
        val decoded =
            TolerantJsonCodec.decodeTolerant(
                serializer = AppSettings.serializer(),
                element = JsonNull,
                defaultValue = { AppSettings(language = "fallback") },
            )
        assertEquals("fallback", decoded.language)
    }

    @Serializable
    private data class ImmutableMapHolder(
        val entries: SerializableImmutableMap<PostActionFamily, Int> = persistentMapOf(),
    )

    @JvmInline
    @Serializable
    private value class InlineTag(
        val value: String,
    )

    @Serializable
    private data class InlineHolder(
        val tag: InlineTag = InlineTag("default"),
    )

    @Serializable
    private data class RequiredNullableHolder(
        val requiredNullable: String?,
    )
}

package dev.dimension.flare.data.datastore

import dev.dimension.flare.data.datastore.model.AppSettings
import dev.dimension.flare.data.datastore.model.TimelineAutoRefreshInterval
import dev.dimension.flare.data.datastore.toml.DefaultTomlCodec
import dev.dimension.flare.data.io.WebFileStorage
import kotlinx.browser.window
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.encodeToByteArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.protobuf.ProtoBuf
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LegacyDataStoreBridgeWasmTest {
    @Test
    fun readsBase64LegacyEntriesDeletesMigratedKeysAndBacksUpCorruptEntries() =
        runTest {
            val bridge = createLegacyDataStoreBridge(WebFileStorage())
            val validKey = "test_legacy_settings.pb"
            val corruptKey = "test_corrupt_settings.pb"
            val missingKey = "test_missing_settings.pb"
            val keysToClean =
                listOf(
                    validKey,
                    "$validKey.corrupt",
                    corruptKey,
                    "$corruptKey.corrupt",
                    missingKey,
                    "$missingKey.corrupt",
                )

            try {
                keysToClean.forEach(window.localStorage::removeItem)

                // Missing entry behaves cleanly.
                assertFalse(bridge.exists(missingKey))
                assertNull(bridge.readBytes(missingKey))
                bridge.backupCorrupt(missingKey)
                assertNull(window.localStorage.getItem("$missingKey.corrupt"))
                bridge.delete(missingKey)

                // Base64-encoded legacy .pb entry round-trips identically and deletes cleanly.
                val payload = byteArrayOf(0x0A, 0x05, 0x66, 0x6C, 0x61, 0x72, 0x65, 0x10, 0x2A)
                window.localStorage.setItem(validKey, Base64.encode(payload))

                assertTrue(bridge.exists(validKey))
                assertContentEquals(payload, bridge.readBytes(validKey))

                bridge.delete(validKey)
                assertFalse(bridge.exists(validKey))
                assertNull(bridge.readBytes(validKey))

                // Corrupt entry returns null on decode and backs up raw value to "$name.corrupt".
                val rawCorrupt = "%%%not-valid-base64%%%"
                window.localStorage.setItem(corruptKey, rawCorrupt)

                assertTrue(bridge.exists(corruptKey))
                assertNull(bridge.readBytes(corruptKey))

                bridge.backupCorrupt(corruptKey)
                assertEquals(rawCorrupt, window.localStorage.getItem("$corruptKey.corrupt"))
                assertEquals(rawCorrupt, window.localStorage.getItem(corruptKey))
            } finally {
                keysToClean.forEach(window.localStorage::removeItem)
            }
        }

    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun appDataStoreMigratesLegacyAppSettingsPbAndPersistsUpdatesInLocalStorage() =
        runTest {
            val keysToClean =
                listOf(
                    "settings.toml",
                    "settings.toml.corrupt",
                    "datastore_settings.toml__version",
                    "app_settings.pb",
                    "app_settings.pb.corrupt",
                    "datastore_app_settings.pb__version",
                )

            try {
                keysToClean.forEach(window.localStorage::removeItem)

                val legacySettings =
                    AppSettings(
                        version = "2.5.0",
                        language = "ja",
                        mxgaEnabled = true,
                        homeTimelineAutoRefreshInterval = TimelineAutoRefreshInterval.FIFTEEN_MINUTES,
                    )
                window.localStorage.setItem(
                    "app_settings.pb",
                    Base64.encode(ProtoBuf.encodeToByteArray(legacySettings)),
                )

                val appDataStore = AppDataStore(WebFileStorage())
                assertEquals(legacySettings, appDataStore.appSettingsStore.data.first())
                assertNull(window.localStorage.getItem("app_settings.pb"))

                val migratedRaw = assertNotNull(window.localStorage.getItem("settings.toml"))
                val migratedToml = Base64.decode(migratedRaw).decodeToString()
                val migratedDoc = DefaultTomlCodec.parse(migratedToml)
                assertEquals(JsonPrimitive("ja"), migratedDoc["app"]?.jsonObject?.get("language"))
                assertEquals(JsonPrimitive(true), migratedDoc["app"]?.jsonObject?.get("mxgaEnabled"))

                val updated = appDataStore.appSettingsStore.updateData { it.copy(language = "fr") }
                assertEquals(legacySettings.copy(language = "fr"), updated)
                assertEquals(updated, appDataStore.appSettingsStore.data.first())

                val updatedRaw = assertNotNull(window.localStorage.getItem("settings.toml"))
                val updatedToml = Base64.decode(updatedRaw).decodeToString()
                val updatedDoc = DefaultTomlCodec.parse(updatedToml)
                assertEquals(JsonPrimitive("fr"), updatedDoc["app"]?.jsonObject?.get("language"))
                assertEquals(JsonPrimitive(true), updatedDoc["app"]?.jsonObject?.get("mxgaEnabled"))
            } finally {
                keysToClean.forEach(window.localStorage::removeItem)
            }
        }
}

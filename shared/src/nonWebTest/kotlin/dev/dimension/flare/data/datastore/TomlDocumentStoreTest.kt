package dev.dimension.flare.data.datastore

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.core.okio.OkioSerializer
import dev.dimension.flare.common.PlatformDispatchers
import dev.dimension.flare.createTestFileSystem
import dev.dimension.flare.createTestRootPath
import dev.dimension.flare.data.datastore.model.AppSettings
import dev.dimension.flare.data.datastore.toml.ProxySettingsSectionCodec
import dev.dimension.flare.data.datastore.toml.StandardSectionCodec
import dev.dimension.flare.data.io.OkioFileStorage
import dev.dimension.flare.data.model.ProxyProfile
import dev.dimension.flare.data.model.ProxyProtocol
import dev.dimension.flare.deleteTestRootPath
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okio.Buffer
import okio.BufferedSink
import okio.BufferedSource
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TomlDocumentStoreTest {
    private lateinit var root: Path
    private lateinit var fileStorage: OkioFileStorage
    private lateinit var storeScope: CoroutineScope

    @BeforeTest
    fun setup() {
        root = createTestRootPath()
        fileStorage =
            OkioFileStorage(
                fileSystem = createTestFileSystem(),
                root = root,
            )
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
    fun serializerThrowsCorruptionExceptionOnMalformedToml() =
        runTest {
            val serializer = TomlDocumentSerializer()
            val malformed = Buffer().writeUtf8("broken = \"unterminated")

            assertFailsWith<CorruptionException> {
                serializer.readFrom(malformed)
            }
        }

    @Test
    fun serializerThrowsCorruptionExceptionOnInvalidUtf8Bytes() =
        runTest {
            val serializer = TomlDocumentSerializer()
            val invalidUtf8 = Buffer().write(byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x80.toByte()))

            assertFailsWith<CorruptionException> {
                serializer.readFrom(invalidUtf8)
            }
        }

    @Test
    fun corruptFileTriggersBackupAndRecoversWithDefaults() =
        runTest {
            val fileName = "settings.toml"
            val corruptFileName = "$fileName.corrupt"
            val settingsPath = fileStorage.dataStoreFile(fileName)
            val corruptPath = fileStorage.dataStoreFile(corruptFileName)
            val bridge = createLegacyDataStoreBridge(fileStorage)

            val firstMalformed = "broken = \"unterminated"
            fileStorage.write(settingsPath, firstMalformed.encodeToByteArray())

            val scope1 = CoroutineScope(PlatformDispatchers.IO + SupervisorJob())
            try {
                val store1 = createDocumentStore(fileName, bridge, scope1)
                assertEquals(TomlDocument(), store1.data.first())
                assertTrue(fileStorage.exists(corruptPath))
                assertEquals(firstMalformed, fileStorage.read(corruptPath).decodeToString())
            } finally {
                scope1.coroutineContext.job.cancelAndJoin()
            }

            val secondMalformed = "second = [1, 2"
            fileStorage.write(settingsPath, secondMalformed.encodeToByteArray())

            val scope2 = CoroutineScope(PlatformDispatchers.IO + SupervisorJob())
            try {
                val store2 = createDocumentStore(fileName, bridge, scope2)
                assertEquals(TomlDocument(), store2.data.first())
                assertTrue(fileStorage.exists(corruptPath))
                assertEquals(secondMalformed, fileStorage.read(corruptPath).decodeToString())
                assertEquals(1, fileStorage.list(root).count { it.name.endsWith(".corrupt") })

                val appStore = SectionDataStore(store2, appSectionCodec())
                appStore.updateData { it.copy(language = "ja") }
                assertEquals("ja", appStore.data.first().language)
            } finally {
                scope2.coroutineContext.job.cancelAndJoin()
            }

            val scope3 = CoroutineScope(PlatformDispatchers.IO + SupervisorJob())
            try {
                val store3 = createDocumentStore(fileName, bridge, scope3)
                val reloadedAppStore = SectionDataStore(store3, appSectionCodec())
                assertEquals("ja", reloadedAppStore.data.first().language)
            } finally {
                scope3.coroutineContext.job.cancelAndJoin()
            }
        }

    @Test
    fun concurrentCrossSectionUpdatesNeverLoseWrites() =
        runTest {
            val documentStore =
                createDocumentStore(
                    fileName = "concurrent.toml",
                    bridge = createLegacyDataStoreBridge(fileStorage),
                    scope = storeScope,
                )
            documentStore.updateData {
                TomlDocument(
                    buildJsonObject {
                        put("future_root", "keep")
                        putJsonObject("app") {
                            put("future_app", "keep-app")
                        }
                        putJsonObject("proxy") {
                            put("future_proxy", "keep-proxy")
                        }
                    },
                )
            }

            val appStore = SectionDataStore(documentStore, appSectionCodec())
            val proxyStore = SectionDataStore(documentStore, ProxySettingsSectionCodec)

            coroutineScope {
                repeat(20) { index ->
                    launch(PlatformDispatchers.IO) {
                        appStore.updateData { current ->
                            current.copy(
                                translateConfig =
                                    current.translateConfig.copy(
                                        autoTranslateExcludedLanguages =
                                            current.translateConfig.autoTranslateExcludedLanguages + "step-$index",
                                    ),
                            )
                        }
                    }
                    launch(PlatformDispatchers.IO) {
                        proxyStore.updateData { current ->
                            current.copy(
                                profiles =
                                    current.profiles +
                                        ProxyProfile(
                                            id = "p-$index",
                                            name = "Proxy $index",
                                            protocol = ProxyProtocol.SOCKS5,
                                            host = "127.0.0.1",
                                            port = 1080 + index,
                                        ),
                            )
                        }
                    }
                }
            }

            val expectedSteps = (0 until 20).map { "step-$it" }.toSet()
            val expectedProfileIds = (0 until 20).map { "p-$it" }.toSet()
            val actualSteps =
                appStore.data
                    .first()
                    .translateConfig
                    .autoTranslateExcludedLanguages
            val actualProfileIds =
                proxyStore.data
                    .first()
                    .profiles
                    .map { it.id }
            assertEquals(20, actualSteps.size)
            assertEquals(expectedSteps, actualSteps.toSet())
            assertEquals(20, actualProfileIds.size)
            assertEquals(expectedProfileIds, actualProfileIds.toSet())

            val finalRoot = documentStore.data.first().root
            assertEquals(JsonPrimitive("keep"), finalRoot["future_root"])
            assertEquals(JsonPrimitive("keep-app"), finalRoot["app"]?.jsonObject?.get("future_app"))
            assertEquals(JsonPrimitive("keep-proxy"), finalRoot["proxy"]?.jsonObject?.get("future_proxy"))
        }

    @Test
    fun noopUpdateDoesNotRewriteDocument() =
        runTest {
            val countingSerializer = CountingTomlDocumentSerializer(TomlDocumentSerializer())
            val documentStore =
                DataStoreFactory.create(
                    storage = createDataStoreStorage("noop.toml", countingSerializer, fileStorage),
                    scope = storeScope,
                )
            val appStore = SectionDataStore(documentStore, appSectionCodec())

            appStore.updateData { it.copy(language = "en") }
            val writesBefore = countingSerializer.writeCount
            val docBefore = documentStore.data.first()

            val returned = appStore.updateData { it }

            assertEquals(AppSettings(language = "en"), returned)
            assertEquals(docBefore, documentStore.data.first())
            assertEquals(writesBefore, countingSerializer.writeCount)
        }

    @Test
    fun noopUpdateOnMissingSectionDoesNotWriteEmptySectionTable() =
        runTest {
            val countingSerializer = CountingTomlDocumentSerializer(TomlDocumentSerializer())
            val documentStore =
                DataStoreFactory.create(
                    storage = createDataStoreStorage("missing-noop.toml", countingSerializer, fileStorage),
                    scope = storeScope,
                )
            val appStore = SectionDataStore(documentStore, appSectionCodec())

            val returned = appStore.updateData { it }

            assertEquals(AppSettings(), returned)
            assertFalse("app" in documentStore.data.first().root)
            assertEquals(0, countingSerializer.writeCount)
        }

    @Test
    fun clearingSectionRemovesEmptySectionKeyAndHealsCorruptEntry() =
        runTest {
            val fileName = "clear-section.toml"
            val countingSerializer = CountingTomlDocumentSerializer(TomlDocumentSerializer())
            val documentStore =
                DataStoreFactory.create(
                    storage = createDataStoreStorage(fileName, countingSerializer, fileStorage),
                    scope = storeScope,
                )
            val appStore = SectionDataStore(documentStore, appSectionCodec())

            appStore.updateData { it.copy(language = "ja") }
            assertTrue("app" in documentStore.data.first().root)

            val cleared = appStore.updateData { AppSettings() }
            assertEquals(AppSettings(), cleared)
            assertFalse("app" in documentStore.data.first().root)
            val clearedRaw = fileStorage.read(fileStorage.dataStoreFile(fileName)).decodeToString()
            assertFalse(clearedRaw.contains("[app]"))

            val healFileName = "heal-section.toml"
            fileStorage.write(
                fileStorage.dataStoreFile(healFileName),
                "[app]\nvideoPlaybackSpeed = \"broken\"\n".encodeToByteArray(),
            )
            val healSerializer = CountingTomlDocumentSerializer(TomlDocumentSerializer())
            val healStore =
                DataStoreFactory.create(
                    storage = createDataStoreStorage(healFileName, healSerializer, fileStorage),
                    scope = storeScope,
                )
            val healAppStore = SectionDataStore(healStore, appSectionCodec())
            assertTrue("app" in healStore.data.first().root)
            val writesBeforeHeal = healSerializer.writeCount

            val healed = healAppStore.updateData { it }
            assertEquals(AppSettings(), healed)
            assertFalse("app" in healStore.data.first().root)
            assertEquals(writesBeforeHeal + 1, healSerializer.writeCount)
            val healedRaw = fileStorage.read(fileStorage.dataStoreFile(healFileName)).decodeToString()
            assertFalse(healedRaw.contains("[app]"))
        }

    @Test
    fun sectionDataFlowEmitsOnlyWhenOwnSectionChanges() =
        runTest {
            val documentStore =
                createDocumentStore(
                    fileName = "distinct.toml",
                    bridge = createLegacyDataStoreBridge(fileStorage),
                    scope = storeScope,
                )
            val appStore = SectionDataStore(documentStore, appSectionCodec())
            val proxyStore = SectionDataStore(documentStore, ProxySettingsSectionCodec)

            val emissions = mutableListOf<AppSettings>()
            val firstEmitted = CompletableDeferred<Unit>()
            val secondEmitted = CompletableDeferred<Unit>()
            val collector =
                launch(PlatformDispatchers.IO) {
                    appStore.data.collect { value ->
                        emissions += value
                        if (emissions.size == 1) firstEmitted.complete(Unit)
                        if (emissions.size == 2) secondEmitted.complete(Unit)
                    }
                }

            withContext(PlatformDispatchers.IO) { withTimeout(5_000) { firstEmitted.await() } }

            proxyStore.updateData { current ->
                current.copy(
                    profiles =
                        listOf(
                            ProxyProfile(
                                id = "p1",
                                name = "One",
                                protocol = ProxyProtocol.SOCKS5,
                                host = "127.0.0.1",
                                port = 8080,
                            ),
                        ),
                )
            }
            appStore.updateData { it.copy(language = "ja") }

            withContext(PlatformDispatchers.IO) { withTimeout(5_000) { secondEmitted.await() } }
            collector.cancelAndJoin()

            assertEquals(listOf(AppSettings(), AppSettings(language = "ja")), emissions)
        }

    @Test
    fun legacyDataStoreBridgeSupportsExistsReadDeleteAndMissingBackup() =
        runTest {
            val bridge = createLegacyDataStoreBridge(fileStorage)
            val name = "legacy.pb"
            val payload = byteArrayOf(0x01, 0x02, 0x03)

            assertFalse(bridge.exists(name))
            assertNull(bridge.readBytes(name))
            bridge.backupCorrupt(name)
            assertFalse(bridge.exists("$name.corrupt"))
            bridge.delete(name)

            fileStorage.write(fileStorage.dataStoreFile(name), payload)
            assertTrue(bridge.exists(name))
            assertContentEquals(payload, bridge.readBytes(name))

            bridge.backupCorrupt(name)
            assertTrue(bridge.exists("$name.corrupt"))
            assertContentEquals(payload, bridge.readBytes("$name.corrupt"))

            bridge.delete(name)
            assertFalse(bridge.exists(name))
            assertNull(bridge.readBytes(name))
        }

    @Test
    fun legacyDataStoreBridgePropagatesReadIoFailures() =
        runTest {
            val name = "locked_legacy.pb"
            fileStorage.write(fileStorage.dataStoreFile(name), byteArrayOf(0x01, 0x02))
            val failingFs =
                object : ForwardingFileSystem(fileStorage.fileSystem) {
                    override fun source(file: Path): Source {
                        if (file.name == name) {
                            throw IOException("transient read error")
                        }
                        return super.source(file)
                    }
                }
            val failingBridge = createLegacyDataStoreBridge(OkioFileStorage(failingFs, root))

            assertTrue(failingBridge.exists(name))
            assertFailsWith<IOException> {
                failingBridge.readBytes(name)
            }
        }

    private fun appSectionCodec() = StandardSectionCodec("app", AppSettings.serializer()) { AppSettings() }

    private fun createDocumentStore(
        fileName: String,
        bridge: LegacyDataStoreBridge,
        scope: CoroutineScope,
    ): DataStore<TomlDocument> =
        DataStoreFactory.create(
            storage = createDataStoreStorage(fileName, TomlDocumentSerializer(), fileStorage),
            corruptionHandler =
                ReplaceFileCorruptionHandler {
                    bridge.backupCorrupt(fileName)
                    TomlDocument()
                },
            scope = scope,
        )

    private class CountingTomlDocumentSerializer(
        private val delegate: OkioSerializer<TomlDocument>,
    ) : OkioSerializer<TomlDocument> {
        var writeCount: Int = 0
            private set

        override val defaultValue: TomlDocument
            get() = delegate.defaultValue

        override suspend fun readFrom(source: BufferedSource): TomlDocument = delegate.readFrom(source)

        override suspend fun writeTo(
            t: TomlDocument,
            sink: BufferedSink,
        ) {
            writeCount++
            delegate.writeTo(t, sink)
        }
    }
}

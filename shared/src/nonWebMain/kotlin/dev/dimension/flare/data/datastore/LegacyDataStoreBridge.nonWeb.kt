package dev.dimension.flare.data.datastore

import dev.dimension.flare.common.PlatformDispatchers
import dev.dimension.flare.data.io.FileStorage
import kotlinx.coroutines.withContext
import okio.FileNotFoundException

internal actual fun createLegacyDataStoreBridge(fileStorage: FileStorage): LegacyDataStoreBridge = NonWebLegacyDataStoreBridge(fileStorage)

private class NonWebLegacyDataStoreBridge(
    private val fileStorage: FileStorage,
) : LegacyDataStoreBridge {
    override suspend fun exists(name: String): Boolean =
        withContext(PlatformDispatchers.IO) {
            fileStorage.exists(fileStorage.dataStoreFile(name))
        }

    override suspend fun readBytes(name: String): ByteArray? =
        withContext(PlatformDispatchers.IO) {
            val path = fileStorage.dataStoreFile(name)
            if (!fileStorage.exists(path)) return@withContext null
            try {
                fileStorage.read(path)
            } catch (_: FileNotFoundException) {
                null
            }
        }

    override suspend fun delete(name: String) {
        withContext(PlatformDispatchers.IO) {
            val path = fileStorage.dataStoreFile(name)
            try {
                if (fileStorage.exists(path)) {
                    fileStorage.delete(path)
                }
            } catch (_: FileNotFoundException) {
            }
        }
    }

    override fun backupCorrupt(name: String) {
        runCatching {
            val source = fileStorage.dataStoreFile(name)
            if (!fileStorage.exists(source)) return
            val backup = fileStorage.dataStoreFile("$name.corrupt")
            backup.parent?.let(fileStorage::createDirectories)
            fileStorage.write(backup, fileStorage.read(source))
        }
    }
}

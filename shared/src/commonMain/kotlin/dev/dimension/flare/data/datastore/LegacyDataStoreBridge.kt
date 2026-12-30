package dev.dimension.flare.data.datastore

import dev.dimension.flare.data.io.FileStorage

internal interface LegacyDataStoreBridge {
    suspend fun exists(name: String): Boolean

    suspend fun readBytes(name: String): ByteArray?

    suspend fun delete(name: String)

    /** Synchronous so it can be called directly from DataStore's ReplaceFileCorruptionHandler. */
    fun backupCorrupt(name: String)
}

internal expect fun createLegacyDataStoreBridge(fileStorage: FileStorage): LegacyDataStoreBridge

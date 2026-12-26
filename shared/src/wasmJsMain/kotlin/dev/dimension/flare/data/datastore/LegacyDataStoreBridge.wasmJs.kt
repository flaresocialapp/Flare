package dev.dimension.flare.data.datastore

import dev.dimension.flare.data.io.FileStorage
import kotlinx.browser.window
import kotlin.io.encoding.Base64

internal actual fun createLegacyDataStoreBridge(
    @Suppress("UNUSED_PARAMETER") fileStorage: FileStorage,
): LegacyDataStoreBridge = WebLegacyDataStoreBridge

private object WebLegacyDataStoreBridge : LegacyDataStoreBridge {
    override suspend fun exists(name: String): Boolean = window.localStorage.getItem(name) != null

    override suspend fun readBytes(name: String): ByteArray? =
        window.localStorage.getItem(name)?.let { encoded ->
            runCatching { Base64.decode(encoded) }.getOrNull()
        }

    override suspend fun delete(name: String) {
        window.localStorage.removeItem(name)
    }

    override fun backupCorrupt(name: String) {
        runCatching {
            val raw = window.localStorage.getItem(name) ?: return
            window.localStorage.setItem("$name.corrupt", raw)
        }
    }
}

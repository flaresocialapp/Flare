package dev.dimension.flare.data.datastore

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.okio.OkioSerializer
import dev.dimension.flare.common.PlatformDispatchers
import dev.dimension.flare.data.datastore.toml.DefaultTomlCodec
import dev.dimension.flare.data.datastore.toml.SectionCodec
import dev.dimension.flare.data.datastore.toml.TomlCodec
import dev.dimension.flare.data.datastore.toml.TomlParseException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import okio.BufferedSink
import okio.BufferedSource

internal data class TomlDocument(
    val root: JsonObject = JsonObject(emptyMap()),
)

internal class TomlDocumentSerializer(
    private val codec: TomlCodec = DefaultTomlCodec,
) : OkioSerializer<TomlDocument> {
    override val defaultValue: TomlDocument = TomlDocument()

    override suspend fun readFrom(source: BufferedSource): TomlDocument =
        withContext(PlatformDispatchers.IO) {
            val bytes = source.readByteArray()
            try {
                val text = bytes.decodeToString(throwOnInvalidSequence = true)
                TomlDocument(codec.parse(text))
            } catch (e: CharacterCodingException) {
                throw CorruptionException("Cannot decode UTF-8 TOML settings.", e)
            } catch (e: TomlParseException) {
                throw CorruptionException("Cannot read TOML settings.", e)
            }
        }

    override suspend fun writeTo(
        t: TomlDocument,
        sink: BufferedSink,
    ) {
        sink.writeUtf8(codec.encode(t.root))
    }
}

internal class SectionDataStore<T>(
    private val documentStore: DataStore<TomlDocument>,
    private val codec: SectionCodec<T>,
) : DataStore<T> {
    override val data: Flow<T> =
        documentStore.data
            .map { doc -> codec.decode(doc.root[codec.sectionKey]) }
            .distinctUntilChanged()

    override suspend fun updateData(transform: suspend (t: T) -> T): T {
        val updatedDoc =
            documentStore.updateData { doc ->
                val existing = doc.root[codec.sectionKey]
                val current = codec.decode(existing)
                val updated = transform(current)
                val merged = codec.encodeAndMerge(existing, updated)
                val nextRoot = if (merged.isEmpty()) doc.root - codec.sectionKey else doc.root + (codec.sectionKey to merged)
                if (updated == current && nextRoot == doc.root) doc else TomlDocument(JsonObject(nextRoot))
            }
        return codec.decode(updatedDoc.root[codec.sectionKey])
    }
}

# Unified TOML Settings Storage Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Consolidate Flare's 10 binary ProtoBuf settings/state DataStore files into two fault-tolerant TOML documents (`settings.toml` and `state.toml`) with three-tier fault tolerance, native TOML encoding for appearance & timeline source payloads, and crash-safe one-time legacy `.pb` migration across all five KMP targets.

**Architecture:** `AppDataStore` owns two lazy `androidx.datastore.core.DataStore<TomlDocument>` instances (`settings.toml` and `state.toml`), reusing `SerializedIoStorage` (nonWeb) and `WebLocalStorage` (WasmJS). `TomlCodec` (backed by `dev.eav.tomlkt:tomlkt:0.6.1`, isolated behind an internal interface) translates TOML text ↔ immutable `JsonObject`, while `TolerantJsonCodec` and domain `SectionCodec`s provide per-section/per-field/per-item fault isolation, sparse `encodeDefaults = false` encoding, and schema-aware unknown-key merging. `SectionDataStore<T>` projects typed `DataStore<T>` views onto `SettingsRepository`, `ProxyRepository`, and existing presenters with minimal caller churn.

**Tech Stack:** Kotlin Multiplatform (`Kotlin 2.4.21`), `kotlinx.serialization-json` (`1.13.0`), `kotlinx.serialization-protobuf` (`1.13.0`, legacy migration & deeplinks only), `dev.eav.tomlkt:tomlkt` (`0.6.1`), `androidx.datastore:datastore-core` & `datastore-core-okio` (`1.3.0`), Okio (`3.19.0`), Koin (`4.2.2`).

**Spec:** `docs/superpowers/specs/2026-12-26-unified-toml-settings-design.md`

---

## Global Constraints

- **KMP Targets:** Android, JVM Desktop, iOS, macOS, and WasmJS (`Kotlin 2.4.21`, `kotlinx.serialization 1.13.0`, `datastore-core` / `datastore-core-okio 1.3.0`).
- **Storage Roots Unchanged:** Non-web uses `fileStorage.dataStoreFile("settings.toml")` and `fileStorage.dataStoreFile("state.toml")`; WasmJS uses `window.localStorage`.
- **Single DataStore Per File:** `AppDataStore`, `SettingsRepository`, and `ProxyRepository` MUST share the single `settings.toml` `DataStore` instance (never construct a second `DataStore` for the same path).
- **DI Acyclicity:** `AppDataStore` MUST NOT depend on `TimelineResolver` or `PlatformRuntimeData` (would cycle through `AccountRepository` → `AccountService` → `TimelineResolver`).
- **Lazy State Store:** Reading or updating `settings.toml` MUST NOT open `state.toml` (`HomeSelectionTest.unreadableOptionalPreferencesDoNotBlockHome`).
- **Windows NTFS Safety:** Keep `SerializedIoStorage` and `RetryingAtomicMoveFileSystem` intact (`DataStoreStorageWindowsSafetyTest`).
- **Backward Compatibility:** Keep existing `@Serializable` / `@SerialName` discriminators on domain models unchanged; keep `ProxyRepository(store: DataStore<ProxySettings>)` public constructor; keep `flare_data_export.json` JSON export/import contracts (forward-only for `TimelineSourceRef.data` JSON); keep `DeeplinkRoute` / `DeeplinkEvent` / `encodeTimelineLoaderKey` outer ProtoBuf hex encoding unchanged.
- **No `tomlkt` Leakage:** Only `TomlCodec.kt` may import `dev.eav.tomlkt.*`. If `tomlkt:0.6.1` fails to compile/link on any target in Task 1, implement an in-repo TOML 1.0 `TomlCodec` behind the same interface without altering Tasks 2–7.
- **Sparse Encoding:** Non-`[appearance]` sections use `encodeDefaults = false` and never persist `@Deprecated` tombstones (`translation`, `preTranslation`) or unmodified `AiPromptDefaults` strings.

## Review Focus

1. **Map keys containing dots, colons, or `@` (e.g., `alice@example.com` in `proxy.accounts`, `dev.plugin.foo` in `app.enabledTimelineProcessorPlugins`, `common.home:alice@example.com` in `home_timeline.positions`):** TOML treats unquoted dotted keys as nested tables; `TomlCodec` MUST preserve literal map keys verbatim across write/read round-trips without splitting on `.` (pinned in Task 1 & Task 3).
2. **`ColorSeed: ULong` values exceeding `Long.MAX_VALUE` (Compose `Color.value`, e.g., `0xFF02EBD200000000u`) and hand-edited variations:** Must encode as `"0xFF02EBD200000000"` string (never overflow TOML signed 64-bit integer), decode `"0x..."`, `"#..."`, decimal string, and non-negative TOML integer, and fall back cleanly on negative/malformed input without breaking sibling `[appearance]` keys (pinned in Task 3).
3. **UTF-8 BOM / Windows CRLF (`\r\n`) vs. truncated/malformed TOML syntax:** Files edited on Windows with BOM + CRLF must parse cleanly without triggering corruption recovery; truncated or syntactically invalid TOML must back up the raw bytes to `$name.corrupt` (overwriting any previous single `.corrupt` backup) and recover with defaults without throwing (pinned in Task 1 & Task 4).
4. **Mixed v1 + v2 legacy `.pb` files alongside partially populated `settings.toml` (crash between commit and cleanup):** Migration MUST preserve already-populated TOML sections (never overwrite newer user edits with stale `.pb` data), still migrate unpopulated sections, tolerate a corrupt `.pb` without aborting sibling `.pb` migrations, and delete all legacy `.pb` files including `flare_config.pb` in `cleanUp()` (pinned in Task 5).
5. **Concurrent cross-section writes on `settings.toml` & startup hex→JSON tab upgrade isolation:** Simultaneous updates to `[app]`, `[appearance]`, `[tabs]`, and `[proxy]` must serialize cleanly with zero lost writes; startup hex→JSON upgrade of `TimelineSourceRef.data` inside `ensureTabSettingsMigrated()` must NOT call `updateTabSettingsV2`, must NOT open `state.toml`, and must NOT clear saved home scroll positions (pinned in Task 4 & Task 6).

---

## File Structure Overview

- **Dependencies:** `gradle/libs.versions.toml`, `shared/build.gradle.kts`
- **Model & Serialization Prerequisites:**
  - `shared/src/commonMain/kotlin/dev/dimension/flare/common/SerializableImmutableList.kt`
  - `shared/src/commonMain/kotlin/dev/dimension/flare/data/datastore/model/AppSettings.kt`
  - `shared/src/commonMain/kotlin/dev/dimension/flare/data/model/tab/Timeline.kt`
  - `shared/src/commonMain/kotlin/dev/dimension/flare/data/model/tab/TabSettingsMigration.kt`
- **TOML Codec & Fault-Tolerance (`shared/src/commonMain/kotlin/dev/dimension/flare/data/datastore/toml/`):**
  - `TomlCodec.kt` — `TomlCodec` interface, `TomlParseException`, `TomlktCodec` (`TomlTable` ↔ `JsonObject`, `schema_version` handling)
  - `TolerantJsonCodec.kt` — descriptor-driven `decodeTolerant`, `encodeSparse`, `mergePreservingUnknownKeys`
  - `SectionCodecs.kt` — `SectionCodec<T>`, `StandardSectionCodec<T>`, `AppearanceSectionCodec`, `TabSettingsSectionCodec`, `ProxySettingsSectionCodec`
- **Document Store, Platform Bridge & Legacy Migrations (`shared/src/*/kotlin/dev/dimension/flare/data/datastore/`):**
  - `TomlDocument.kt` — `TomlDocument`, `TomlDocumentSerializer`, `SectionDataStore<T>`
  - `LegacyDataStoreBridge.kt` (`commonMain`), `LegacyDataStoreBridge.nonWeb.kt` (`nonWebMain`), `LegacyDataStoreBridge.wasmJs.kt` (`wasmJsMain`)
  - `LegacyProtoMigrations.kt` — `SettingsLegacyMigration`, `StateLegacyMigration`
- **Repository, DI & Cleanup:**
  - `shared/src/commonMain/kotlin/dev/dimension/flare/data/datastore/AppDataStore.kt`
  - Delete `shared/src/commonMain/kotlin/dev/dimension/flare/data/datastore/model/FlareConfig.kt`
  - `shared/src/commonMain/kotlin/dev/dimension/flare/ui/presenter/server/AiTLDRPresenter.kt`
  - `shared/src/commonMain/kotlin/dev/dimension/flare/data/repository/SettingsRepository.kt`
  - `shared/src/commonMain/kotlin/dev/dimension/flare/data/repository/ProxyRepository.kt`
  - `shared/src/commonMain/kotlin/dev/dimension/flare/di/SharedKoinModule.kt`
  - Update internal test call sites passing `FileStorage` to `ProxyRepository` and `.pb` filename assertions in `HomeSelectionTest.kt` and `PlatformOAuthPendingRepositoryTest.kt`.

---

### Task 1: Add `tomlkt` Dependency and Implement `TomlCodec`

**Files:**
- Modify: `gradle/libs.versions.toml` (add `tomlkt = "0.6.1"` in `[versions]` and `tomlkt = { module = "dev.eav.tomlkt:tomlkt", version.ref = "tomlkt" }` in `[libraries]`)
- Modify: `shared/build.gradle.kts` (add `implementation(libs.tomlkt)` to `commonMain.dependencies`)
- Create: `shared/src/commonMain/kotlin/dev/dimension/flare/data/datastore/toml/TomlCodec.kt`
- Test: `shared/src/commonTest/kotlin/dev/dimension/flare/data/datastore/toml/TomlCodecTest.kt`

**Interfaces:**
- Consumes: `kotlinx.serialization.json.*`, `dev.eav.tomlkt.*`
- Produces:
  ```kotlin
  package dev.dimension.flare.data.datastore.toml

  internal class TomlParseException(message: String, cause: Throwable? = null) : Exception(message, cause)

  internal interface TomlCodec {
      @Throws(TomlParseException::class)
      fun parse(text: String): JsonObject
      fun encode(root: JsonObject): String
  }

  internal object DefaultTomlCodec : TomlCodec
  ```

- [ ] **Step 1: Add `tomlkt` dependency to version catalog and `:shared`**

Add `tomlkt = "0.6.1"` in `gradle/libs.versions.toml` under `[versions]`, `tomlkt = { module = "dev.eav.tomlkt:tomlkt", version.ref = "tomlkt" }` under `[libraries]`, and `implementation(libs.tomlkt)` in `shared/build.gradle.kts` `commonMain.dependencies`.

Verify dependency resolves and compiles across JVM + WasmJS before writing code:
Run: `./gradlew :shared:compileKotlinJvm :shared:compileKotlinWasmJs`
Expected: BUILD SUCCESSFUL. (If `tomlkt:0.6.1` fails KLIB/target resolution against Kotlin `2.4.21`, remove `tomlkt` from `libs.versions.toml` / `shared/build.gradle.kts` and implement `DefaultTomlCodec` as a pure-Kotlin TOML 1.0 parser/writer behind the exact same `TomlCodec` interface.)

- [ ] **Step 2: Write the failing tests in `TomlCodecTest.kt`**

Create `shared/src/commonTest/kotlin/dev/dimension/flare/data/datastore/toml/TomlCodecTest.kt` covering:
- `emptyAndWhitespaceParseToEmptyObject`: `""`, `"   \n\t\r\n  "`, and comment-only `"# comment\n"` parse to `JsonObject(emptyMap())`.
- `roundTripsNestedTablesArraysAndPrimitives`: verifies strings (including multiline prompts & escaped quotes), booleans, `Long` integers, `Double` floats, arrays of primitives, arrays of tables, and nested tables preserve exact JSON types (`isString`, numeric/boolean values).
- `preservesLiteralKeysContainingDotsColonsAndAtSigns` *(Review Focus #1)*: encodes a `JsonObject` containing nested map entries `"alice@example.com"`, `"dev.plugin.foo"`, and `"common.home:alice@example.com"`, verifies the encoded TOML round-trips back to the exact same literal keys without splitting on `.`.
- `handlesUtf8BomAndWindowsCrlfLineEndings` *(Review Focus #3)*: parses `"\uFEFFschema_version = 1\r\n[app]\r\nlanguage = \"zh-CN\"\r\n"` cleanly without throwing.
- `omitsJsonNullEntriesAndSkipsNullArrayElements`: encodes `buildJsonObject { put("keep", "ok"); put("drop", JsonNull); putJsonArray("arr") { add("a"); add(JsonNull); add("b") } }` and verifies round-trip yields `{"keep":"ok","arr":["a","b"]}` (plus `schema_version = 1`).
- `guardsOutOfRangeLongNumbersAsStrings`: encodes a `JsonPrimitive` numeric value exceeding `Long.MAX_VALUE` (e.g., `JsonUnquotedLiteral("18446744073709551615")`) without crashing and preserves its string representation on round-trip.
- `preservesSchemaVersionWhenGreaterThanOneAndDefaultsToOne`: encoding without `schema_version` emits `schema_version = 1`; encoding with `schema_version = 3` keeps `schema_version = 3`.
- `preservesTomlDateTimeLiteralsAsStrings`: parses `updated = 2026-12-26T22:00:00Z` into a `JsonPrimitive` string without crashing.
- `throwsTomlParseExceptionOnMalformedSyntax` *(Review Focus #3)*: invalid inputs (`"[unclosed"`, `"key = \"unterminated"`, `"= missing_key"`) throw `TomlParseException`.

- [ ] **Step 3: Run test to verify it fails**

Run: `./gradlew :shared:jvmTest --tests "dev.dimension.flare.data.datastore.toml.TomlCodecTest"`
Expected: FAIL (unresolved `DefaultTomlCodec` / `TomlParseException`).

- [ ] **Step 4: Implement `TomlCodec.kt`**

Create `shared/src/commonMain/kotlin/dev/dimension/flare/data/datastore/toml/TomlCodec.kt`:
- Strip leading UTF-8 BOM (`\uFEFF`) before parsing; normalize blank/comment-only input to `JsonObject(emptyMap())`.
- Wrap `Toml.parseToTomlTable(normalized)` in `try/catch` throwing `TomlParseException`.
- Convert `TomlTable` → `JsonObject` recursively:
  - `TomlTable` → `JsonObject`
  - `TomlArray` → `JsonArray`
  - `TomlLiteral` → inspect `TomlLiteral.type`: `String` → `JsonPrimitive(content)`, `Boolean` → `JsonPrimitive(toBoolean())`, `Integer` → `JsonPrimitive(toLong())`, `Float` → `JsonPrimitive(toDouble())`, datetime types → `JsonPrimitive(content)`, `TomlNull` → `JsonNull`.
- Convert `JsonObject` → `TomlTable` recursively:
  - Ensure root `schema_version`: keep existing integer `> 1`, otherwise emit `TomlLiteral(1)`.
  - Omit `JsonNull` map entries and skip `JsonNull` array elements.
  - For `JsonPrimitive`: strings → `TomlLiteral(content)`; booleans → `TomlLiteral(boolean)`; integers fitting `Long` → `TomlLiteral(long)`; finite doubles → `TomlLiteral(double)`; out-of-range integers / non-finite numbers → `TomlLiteral(content)` as string.
  - Ensure `tomlkt` encodes keys containing `.`, `:`, `@`, spaces, etc. as quoted TOML keys (verify `TomlTable` key quoting in `tomlkt:0.6.1`).
- Emit via `Toml { ... }.encodeToString(TomlTable.serializer(), tomlTable)`.

- [ ] **Step 5: Run tests to verify they pass**

Run: `./gradlew :shared:jvmTest --tests "dev.dimension.flare.data.datastore.toml.TomlCodecTest"`
Expected: PASS (all tests green).

- [ ] **Step 6: Commit**

```bash
git add gradle/libs.versions.toml shared/build.gradle.kts \
  shared/src/commonMain/kotlin/dev/dimension/flare/data/datastore/toml/TomlCodec.kt \
  shared/src/commonTest/kotlin/dev/dimension/flare/data/datastore/toml/TomlCodecTest.kt
git commit -m "feat(settings): add tomlkt dependency and TomlCodec AST bridge"
```

---

### Task 2: Fix Serialization Prerequisites & Implement `TolerantJsonCodec` (Tier 2 & Tier 3)

**Files:**
- Modify: `shared/src/commonMain/kotlin/dev/dimension/flare/common/SerializableImmutableList.kt:24-64`
- Modify: `shared/src/commonMain/kotlin/dev/dimension/flare/data/datastore/model/AppSettings.kt:8-12`
- Create: `shared/src/commonMain/kotlin/dev/dimension/flare/data/datastore/toml/TolerantJsonCodec.kt`
- Test: `shared/src/commonTest/kotlin/dev/dimension/flare/data/datastore/toml/TolerantJsonCodecTest.kt`

**Interfaces:**
- Consumes: `kotlinx.serialization.KSerializer`, `kotlinx.serialization.descriptors.*`, `kotlinx.serialization.json.*`
- Produces:
  ```kotlin
  package dev.dimension.flare.data.datastore.toml

  internal object TolerantJsonCodec {
      val json: Json // ignoreUnknownKeys = true, isLenient = false, coerceInputValues = true, encodeDefaults = false, explicitNulls = false

      fun <T> decodeTolerant(
          serializer: KSerializer<T>,
          element: JsonElement?,
          defaultValue: () -> T,
      ): T

      fun <T> encodeSparse(
          serializer: KSerializer<T>,
          value: T,
      ): JsonObject

      fun mergePreservingUnknownKeys(
          existing: JsonElement?,
          encoded: JsonObject,
          descriptor: SerialDescriptor,
      ): JsonObject
  }
  ```

- [ ] **Step 1: Write failing tests in `TolerantJsonCodecTest.kt`**

Create `shared/src/commonTest/kotlin/dev/dimension/flare/data/datastore/toml/TolerantJsonCodecTest.kt` covering:
- `missingOrCorruptAppSettingsVersionFallsBackToEmptyString`: decoding `{"language":"ja"}` and `{"version":123,"language":"ja"}` into `AppSettings` succeeds with `version == ""` and `language == "ja"`.
- `corruptPrimitiveAndRemovedEnumFallBackPerFieldOnly`: in `AppSettings` JSON with `"videoPlaybackSpeed": "fast"`, `"homeTimelineAutoRefreshInterval": "TEN_YEARS"`, `"language": "zh-CN"`, `"mxgaEnabled": true`, only `videoPlaybackSpeed` (`1f`) and `homeTimelineAutoRefreshInterval` (`DISABLED`) reset to defaults while `language` and `mxgaEnabled` survive.
- `corruptPolymorphicFieldFallsBackWithoutLosingSiblingFields`: in `AppSettings` with `aiConfig = {"tldr": true, "translatePrompt": "custom", "type": {"type": "UnknownProvider"}}`, `aiConfig.type` resets to default `OpenAI("", "", "")` while `tldr == true` and `translatePrompt == "custom"` survive.
- `corruptListItemIsDroppedIndividually`: in `AppSettings.LinkOpenDefaults(rules = [validRule, corruptRule])` and `PostActionLayoutConfig(primary = ["Like", "REMOVED_ACTION", "Share"])` (verifying `ImmutableListSerializer` descriptor fix!), only the invalid list element is dropped and valid elements survive.
- `corruptMapEntryIsDroppedIndividually`: in `HomeTimelinePreferences.positions` with one valid entry and one entry missing required `index`, only the corrupt map entry is dropped.
- `encodeSparseOmitsDefaultsDeprecatedTombstonesAndDefaultPrompts`: `encodeSparse(AppSettings.serializer(), AppSettings(language = "en"))` emits ONLY `"language": "en"` (no `"translation"`, no `"preTranslation"`, no `"translatePrompt"`, no `"tldrPrompt"`, no empty default sub-objects).
- `mergePreservingUnknownKeysRetainsUnknownTopLevelNestedAndDefaultSubtableKeys`:
  - Preserves unknown keys at section root, inside `[app.aiConfig]`, and inside a non-nullable nested class (`aiConfig`) even when `encoded` omits `aiConfig` because all known `aiConfig` fields reverted to defaults!
  - Drops a nested sub-table completely once it has neither non-default known keys nor unknown keys.
  - Clears explicitly nulled optional fields (`agentType = null`, `selectedTabId = null`).
  - Replaces dynamic `MAP` (`accounts`, `positions`, `enabledTimelineProcessorPlugins`) and `LIST` (`profiles`, `homeSlots`) cleanly so intentional deletions persist.
  - Replaces `PolymorphicKind.SEALED` sub-table cleanly when `type` discriminator changes (e.g., `DeepL` → `GoogleCloud` does not leak `usePro`), while preserving unknown keys when `type` stays the same.

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :shared:jvmTest --tests "dev.dimension.flare.data.datastore.toml.TolerantJsonCodecTest"`
Expected: FAIL (unresolved `TolerantJsonCodec` / `AppSettings()` requires `version`).

- [ ] **Step 3: Apply prerequisite fixes to `SerializableImmutableList.kt` and `AppSettings.kt`**

1. In `shared/src/commonMain/kotlin/dev/dimension/flare/common/SerializableImmutableList.kt`:
   - Change `PersistentListDescriptor` to wrap `ListSerializer(dataSerializer).descriptor` (preserving `serialName = "kotlinx.serialization.immutable.ImmutableList"`).
   - Change `PersistentMapDescriptor` to wrap `MapSerializer(keySerializer, valueSerializer).descriptor` (preserving `serialName = "kotlinx.serialization.immutable.ImmutableMap"`).
2. In `shared/src/commonMain/kotlin/dev/dimension/flare/data/datastore/model/AppSettings.kt`:
   - Change `val version: String,` to `val version: String = "",`.

- [ ] **Step 4: Implement `TolerantJsonCodec.kt`**

Create `shared/src/commonMain/kotlin/dev/dimension/flare/data/datastore/toml/TolerantJsonCodec.kt`:
- Configure `json = Json { ignoreUnknownKeys = true; isLenient = false; coerceInputValues = true; encodeDefaults = false; explicitNulls = false }`.
- Implement recursive descriptor sanitizer returning a sealed result (`Sanitized.Valid(element)` vs `Sanitized.Invalid`):
  - `StructureKind.CLASS` / `StructureKind.OBJECT`: requires `JsonObject`. For each declared element `i`:
    - If missing: valid only if `descriptor.isElementOptional(i)` (or nullable); otherwise class is `Invalid`.
    - If present: sanitize recursively. If `Invalid`, omit key if `isElementOptional(i)` (letting Kotlin default apply), substitute `JsonNull` if nullable, else propagate `Invalid` upward.
  - `PolymorphicKind.SEALED`: requires `JsonObject` with string `type` discriminator matching one of the sealed subclass descriptors in `descriptor.getElementDescriptor(1)` (checking `serialName` of each subtype descriptor); sanitize the `JsonObject` against that subtype descriptor (preserving `"type"`). If unmatched or subtype returns `Invalid`, return `Invalid`. (Handle recursive descriptors like `TimelineSlot` without infinite recursion because traversal follows the finite `JsonElement` tree.)
  - `StructureKind.LIST`: requires `JsonArray`; sanitize each element against `descriptor.getElementDescriptor(0)` and keep only `Sanitized.Valid` elements.
  - `StructureKind.MAP`: requires `JsonObject`; sanitize each value against `descriptor.getElementDescriptor(1)` and keep only entries whose key matches `getElementDescriptor(0)` and value is `Sanitized.Valid`.
  - `SerialKind.ENUM`: requires string `JsonPrimitive` matching `(0 until elementsCount).any { getElementName(it) == content }`.
  - Primitives: strict type checks matching `PrimitiveKind` (`BOOLEAN` requires boolean non-string primitive, `INT`/`LONG`/`BYTE`/`SHORT` require integer non-string primitive in range, `FLOAT`/`DOUBLE` require numeric non-string primitive, `STRING` requires `isString`, `CHAR` requires length-1 string; also handle inline value classes via `descriptor.isInline` delegating to `descriptor.getElementDescriptor(0)`).
- Implement `mergePreservingUnknownKeys(existing, encoded, descriptor)` following Spec §5.3 Tier 3 exactly:
  - Keep keys from `existing` not declared in `descriptor`.
  - For each declared property `i`:
    - When present in `encoded`: recurse on `StructureKind.CLASS`; recurse on `PolymorphicKind.SEALED` only when `existing["type"] == encoded["type"]` using the active subtype descriptor; replace directly on `MAP`/`LIST`/primitives/enums.
    - When omitted from `encoded`: if `!childDescriptor.isNullable && childDescriptor.kind == StructureKind.CLASS` and `existing[name] is JsonObject`, recurse with `JsonObject(emptyMap())` and keep the sub-table only if non-empty; if `!childDescriptor.isNullable && childDescriptor.kind == PolymorphicKind.SEALED` and `existing[name] is JsonObject`, check if the default instance's subtype matches `existing["type"]` (or recurse with matching subtype descriptor and empty encoded object when keeping unknown keys, dropping known keys and omitting if empty); otherwise remove the key.

- [ ] **Step 5: Run tests to verify they pass**

Run: `./gradlew :shared:jvmTest --tests "dev.dimension.flare.data.datastore.toml.TolerantJsonCodecTest" --tests "dev.dimension.flare.data.datastore.model.*"`
Expected: PASS.

- [ ] **Step 6: Commit**

```bash
git add shared/src/commonMain/kotlin/dev/dimension/flare/common/SerializableImmutableList.kt \
  shared/src/commonMain/kotlin/dev/dimension/flare/data/datastore/model/AppSettings.kt \
  shared/src/commonMain/kotlin/dev/dimension/flare/data/datastore/toml/TolerantJsonCodec.kt \
  shared/src/commonTest/kotlin/dev/dimension/flare/data/datastore/toml/TolerantJsonCodecTest.kt
git commit -m "feat(settings): add TolerantJsonCodec and fix descriptor prerequisites"
```

---

### Task 3: Domain `SectionCodecs` & Canonical JSON for `TimelineSourceRef.data`

**Files:**
- Modify: `shared/src/commonMain/kotlin/dev/dimension/flare/data/model/tab/Timeline.kt:565-585`
- Modify: `shared/src/commonMain/kotlin/dev/dimension/flare/data/model/tab/TabSettingsMigration.kt:340-440`
- Create: `shared/src/commonMain/kotlin/dev/dimension/flare/data/datastore/toml/SectionCodecs.kt`
- Test: `shared/src/commonTest/kotlin/dev/dimension/flare/data/datastore/toml/SectionCodecsTest.kt`

**Interfaces:**
- Consumes: `TolerantJsonCodec`, `AppearanceKeys`, `AppearanceBag`, `AppearancePatch`, `TabSettingsV2`, `ProxySettings`, `TimelineSpec`
- Produces:
  ```kotlin
  package dev.dimension.flare.data.datastore.toml

  internal interface SectionCodec<T> {
      val sectionKey: String
      fun decode(section: JsonElement?): T
      fun encodeAndMerge(existing: JsonElement?, value: T): JsonObject
  }

  internal class StandardSectionCodec<T>(
      override val sectionKey: String,
      private val serializer: KSerializer<T>,
      private val defaultValue: () -> T,
  ) : SectionCodec<T>

  internal object AppearanceSectionCodec : SectionCodec<AppearanceBag> {
      override val sectionKey: String = "appearance"
  }

  internal object TabSettingsSectionCodec : SectionCodec<TabSettingsV2> {
      override val sectionKey: String = "tabs"
  }

  internal object ProxySettingsSectionCodec : SectionCodec<ProxySettings> {
      override val sectionKey: String = "proxy"
  }
  ```

- [ ] **Step 1: Write failing tests in `SectionCodecsTest.kt`**

Create `shared/src/commonTest/kotlin/dev/dimension/flare/data/datastore/toml/SectionCodecsTest.kt` covering:
- `appearanceSectionCodecEncodesNativeNestedTablesAndNoHexProtobuf`: encodes `AppearancePatch` with `Theme.DARK`, `ColorSeed = 0xFF02EBD200000000u`, `ShowMedia = false`, `PostActionLayout = PostActionLayoutConfig(...)`; asserts `encoded["app"]["theme"] == JsonPrimitive("DARK")`, `encoded["app"]["color_seed"] == JsonPrimitive("0xFF02EBD200000000")`, `encoded["timeline"]["show_media"] == JsonPrimitive(false)`, `encoded["timeline"]["post_action_layout"]` is a `JsonObject` (NOT hex ProtoBuf), and round-trip through `TomlCodec` reproduces identical `AppearancePatch`.
- `appearanceColorSeedAcceptsHexHashDecimalAndIntegerAndFallsBackOnInvalid` *(Review Focus #2)*: verifies decoding `"0xFF02EBD200000000"`, `"#02ebd2"`, `"191442"`, integer `191442L` all succeed, while `"-5"` and `"not-a-color"` fall back to `AppearanceKeys.ColorSeed.default` without losing sibling `"app.theme" = "DARK"`.
- `appearanceSectionCodecSupportsFlatHandEditedKeysAndPreservesUnknownKeys`: flat `"app.theme" = "LIGHT"` decodes; unknown keys under `[appearance.app]`, `[appearance.timeline]`, and `[appearance.future]` survive updates while cleared known keys are removed.
- `timelineSpecSourceEncodesJsonAndDecodeAcceptsBothJsonAndLegacyHex`: verifies `CommonTimelineSpecs.home.source(AccountBasedData(key))` produces JSON starting with `{`, `decode` parses both JSON and legacy `ProtoBuf.encodeToHexString(...)`, and `TabSettingsMigration` produces JSON in `TimelineSourceRef.data`.
- `tabSettingsSectionCodecStoresSourceDataAndAppearanceOverrideAsNativeTables`: verifies `TabSettingsV2` with recursive `TimelineSlotContent.Group`, per-tab `appearanceOverride`, and JSON `source.data` encodes `target["data"]` and `presentation["appearanceOverride"]` as `JsonObject` (native TOML tables), round-trips cleanly through `TomlCodec`, preserves an un-upgraded legacy hex string for an unloaded plugin `specId`, and drops only a single corrupt slot while keeping valid slots.
- `proxySettingsSectionCodecPreservesDottedAtAccountKeysAndNormalizesDanglingProxyIds` *(Review Focus #1)*: round-trips `ProxySettings` with account key `"alice@example.social"` through `TomlCodec`; verifies that when a corrupt `ProxyProfile` is dropped during decode, any `global` policy pointing to its `proxyId` resets to `ProxyMode.SYSTEM` (with `proxyId = null`) and any account policy pointing to it resets to `ProxyMode.INHERIT` (with `proxyId = null`) so `ProxySettings.resolve` never throws.

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :shared:jvmTest --tests "dev.dimension.flare.data.datastore.toml.SectionCodecsTest"`
Expected: FAIL.

- [ ] **Step 3: Switch `TimelineSpec` and `TabSettingsMigration` to canonical JSON**

1. In `shared/src/commonMain/kotlin/dev/dimension/flare/data/model/tab/Timeline.kt`:
   - `TimelineSpec.source(...)`: replace `ProtoBuf.encodeToHexString(serializer, data)` with `JSON.encodeToString(serializer, data)`.
   - `TimelineSpec.decode(encodedData: String)`: if `encodedData.trimStart().startsWith("{")` decode with `JSON.decodeFromString(serializer, encodedData)`, else fall back to `ProtoBuf.decodeFromHexString(serializer, encodedData)`.
2. In `shared/src/commonMain/kotlin/dev/dimension/flare/data/model/tab/TabSettingsMigration.kt` (lines 340–440):
   - Replace the 5 `ProtoBuf.encodeToHexString(...)` calls in `accountBasedSource`, `accountResourceSource`, `rssSlot`, `allRssSlot`, `subscriptionSlot` with `JSON.encodeToString(...)`.

- [ ] **Step 4: Implement `SectionCodecs.kt`**

Create `shared/src/commonMain/kotlin/dev/dimension/flare/data/datastore/toml/SectionCodecs.kt`:
- `StandardSectionCodec<T>`: delegates `decode` to `TolerantJsonCodec.decodeTolerant`, and `encodeAndMerge` to `TolerantJsonCodec.encodeSparse` + `TolerantJsonCodec.mergePreservingUnknownKeys`.
- `AppearanceSectionCodec`:
  - Splits each `AppearanceKey.id` on first `.` (`namespace`, `name`).
  - Encodes `AppearanceKeys.ColorSeed` as `"0x${value.toString(16).uppercase().padStart(16, '0')}"`; other keys via `JSON_WITH_ENCODE_DEFAULT.encodeToJsonElement(key.serializer, value)` (sparse because only `patch.explicitEntries` are written).
  - Decodes each known key from `root[namespace][name]` with fallback to flat `root[key.id]`; parses `ColorSeed` accepting `"0x..."` / `"#..."` hex, decimal string, or non-negative `Long`; decodes all other keys with `TolerantJsonCodec.decodeTolerant`.
  - Preserves unknown keys/sub-tables under `[appearance]` across updates while removing cleared known keys and pruning now-empty known namespace sub-tables.
- `TabSettingsSectionCodec`:
  - On encode: encodes `TabSettingsV2` via `TolerantJsonCodec.encodeSparse`, then recursively transforms every `TimelineSlot` node in the JSON tree:
    - `content.target.data`: if string starts with `{` and parses to `JsonObject`, replace with that `JsonObject` (native TOML table); otherwise keep string (unloaded plugin legacy hex passthrough).
    - `presentation.appearanceOverride`: replace `AppearanceBag` JSON with `AppearanceSectionCodec.encodeAndMerge(null, bag)` (omitting if empty).
  - On decode: before passing to `TolerantJsonCodec.decodeTolerant(TabSettingsV2.serializer(), ...)`, recursively normalizes every `TimelineSlot` node:
    - If `content.target.data` is `JsonObject`, stringify to canonical JSON string (`JSON.encodeToString(JsonObject.serializer(), obj)`).
    - If `presentation.appearanceOverride` is `JsonObject` and does NOT look like a legacy `{"schemaVersion":...,"entries":...}` hex bag, decode with `AppearanceSectionCodec.decode(obj)` and re-wrap as `AppearanceBag` `JsonObject` for `TimelinePresentation`.
  - Merges top-level unknown keys in `[tabs]` via `TolerantJsonCodec.mergePreservingUnknownKeys`.
- `ProxySettingsSectionCodec`:
  - Uses `StandardSectionCodec("proxy", ProxySettings.serializer(), ::ProxySettings)` for encode/decode, then post-normalizes decoded `ProxySettings`: drop any profile failing `runCatching { it.validate() }`; collect surviving profile IDs; if `global.mode == ProxyMode.PROXY && global.proxyId !in validIds`, reset `global` to `ProxyPolicy(ProxyMode.SYSTEM)`; for each `(account, policy)` in `accounts`, if `policy.mode == ProxyMode.PROXY && policy.proxyId !in validIds`, replace with `ProxyPolicy(ProxyMode.INHERIT)` (or omit).

- [ ] **Step 5: Run tests to verify they pass**

Run: `./gradlew :shared:jvmTest --tests "dev.dimension.flare.data.datastore.toml.SectionCodecsTest" --tests "dev.dimension.flare.data.model.tab.*" --tests "dev.dimension.flare.data.model.appearance.*"`
Expected: PASS.

- [ ] **Step 6: Commit**

```bash
git add shared/src/commonMain/kotlin/dev/dimension/flare/data/model/tab/Timeline.kt \
  shared/src/commonMain/kotlin/dev/dimension/flare/data/model/tab/TabSettingsMigration.kt \
  shared/src/commonMain/kotlin/dev/dimension/flare/data/datastore/toml/SectionCodecs.kt \
  shared/src/commonTest/kotlin/dev/dimension/flare/data/datastore/toml/SectionCodecsTest.kt
git commit -m "feat(settings): add native TOML section codecs and JSON TimelineSourceRef payload"
```

---

### Task 4: Implement `TomlDocument`, `SectionDataStore<T>`, and Cross-Platform `LegacyDataStoreBridge`

**Files:**
- Create: `shared/src/commonMain/kotlin/dev/dimension/flare/data/datastore/TomlDocument.kt`
- Create: `shared/src/commonMain/kotlin/dev/dimension/flare/data/datastore/LegacyDataStoreBridge.kt`
- Create: `shared/src/nonWebMain/kotlin/dev/dimension/flare/data/datastore/LegacyDataStoreBridge.nonWeb.kt`
- Create: `shared/src/wasmJsMain/kotlin/dev/dimension/flare/data/datastore/LegacyDataStoreBridge.wasmJs.kt`
- Test: `shared/src/commonTest/kotlin/dev/dimension/flare/data/datastore/TomlDocumentStoreTest.kt`

**Interfaces:**
- Consumes: `TomlCodec`, `DefaultTomlCodec`, `SectionCodec<T>`, `FileStorage`, `createDataStoreStorage`
- Produces:
  ```kotlin
  package dev.dimension.flare.data.datastore

  internal data class TomlDocument(
      val root: JsonObject = JsonObject(emptyMap()),
  )

  internal class TomlDocumentSerializer(
      private val codec: TomlCodec = DefaultTomlCodec,
  ) : OkioSerializer<TomlDocument>

  internal class SectionDataStore<T>(
      private val documentStore: DataStore<TomlDocument>,
      private val codec: SectionCodec<T>,
  ) : DataStore<T>

  internal interface LegacyDataStoreBridge {
      suspend fun exists(name: String): Boolean
      suspend fun readBytes(name: String): ByteArray?
      suspend fun delete(name: String)
      /** Synchronous so it can be called directly from DataStore's ReplaceFileCorruptionHandler. */
      fun backupCorrupt(name: String)
  }

  internal expect fun createLegacyDataStoreBridge(fileStorage: FileStorage): LegacyDataStoreBridge
  ```

- [ ] **Step 1: Write failing tests in `TomlDocumentStoreTest.kt`**

Create `shared/src/commonTest/kotlin/dev/dimension/flare/data/datastore/TomlDocumentStoreTest.kt` covering:
- `serializerThrowsCorruptionExceptionOnMalformedToml`: feeds invalid TOML bytes to `TomlDocumentSerializer.readFrom`, asserts `CorruptionException`.
- `corruptFileTriggersBackupAndRecoversWithDefaults` *(Review Focus #3)*: writes malformed TOML `"broken = \"unterminated"` to `settings.toml`, opens `DataStore<TomlDocument>` with `ReplaceFileCorruptionHandler` calling `bridge.backupCorrupt("settings.toml")`, verifies read succeeds with defaults, `settings.toml.corrupt` exists with the original malformed content, a second corruption overwrites the single `.corrupt` file cleanly, and subsequent updates persist normally.
- `concurrentCrossSectionUpdatesNeverLoseWrites` *(Review Focus #5)*: launches parallel coroutines updating `[app]` (20 times) and `[proxy]` (20 times) via two `SectionDataStore` views over the same `DataStore<TomlDocument>`, asserts final document retains all updates from both sections without lost writes or unknown-key loss.
- `noopUpdateDoesNotRewriteDocument`: verifies when `transform` returns the equal value and the section already exists, `SectionDataStore.updateData` leaves `TomlDocument` identical (does not write unnecessarily).
- `sectionDataFlowEmitsOnlyWhenOwnSectionChanges`: updating `[proxy]` does not cause `[app]` `SectionDataStore.data` to re-emit an identical `AppSettings`.

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :shared:jvmTest --tests "dev.dimension.flare.data.datastore.TomlDocumentStoreTest"`
Expected: FAIL.

- [ ] **Step 3: Implement `TomlDocument.kt` and `LegacyDataStoreBridge` (`commonMain`, `nonWebMain`, `wasmJsMain`)**

1. `TomlDocument.kt`:
   - `TomlDocumentSerializer`: `readFrom` reads UTF-8 string (`withContext(PlatformDispatchers.IO)`), calls `codec.parse(text)` wrapping `TomlParseException` / `IOException` decoding errors as `CorruptionException`; `writeTo` encodes `codec.encode(t.root)` as UTF-8 bytes.
   - `SectionDataStore<T>`: implements `DataStore<T>`. `data` maps `documentStore.data` via `codec.decode(doc.root[codec.sectionKey])` with `.distinctUntilChanged()`. `updateData` runs inside `documentStore.updateData`, decodes `current`, computes `updated = transform(current)`, encodes `merged = codec.encodeAndMerge(doc.root[codec.sectionKey], updated)`, and returns unchanged `doc` if `updated == current && doc.root[codec.sectionKey] == merged`, else `TomlDocument(JsonObject(doc.root + (codec.sectionKey to merged)))`.
2. `LegacyDataStoreBridge.nonWeb.kt`:
   - `exists`: `withContext(PlatformDispatchers.IO) { fileStorage.exists(fileStorage.dataStoreFile(name)) }`.
   - `readBytes`: returns `runCatching { fileStorage.read(path) }.getOrNull()` if exists.
   - `delete`: `runCatching { if (fileStorage.exists(path)) fileStorage.delete(path) }`.
   - `backupCorrupt`: if `fileStorage.exists(path)`, copies raw bytes to `fileStorage.dataStoreFile("$name.corrupt")` inside `runCatching` (ensuring parent directory exists).
3. `LegacyDataStoreBridge.wasmJs.kt`:
   - Uses `kotlinx.browser.window.localStorage` and `kotlin.io.encoding.Base64`:
     - `exists(name)`: `window.localStorage.getItem(name) != null`.
     - `readBytes(name)`: `window.localStorage.getItem(name)?.let { runCatching { Base64.decode(it) }.getOrNull() }`.
     - `delete(name)`: `window.localStorage.removeItem(name)`.
     - `backupCorrupt(name)`: copies `window.localStorage.getItem(name)` to `"$name.corrupt"` inside `runCatching`.

- [ ] **Step 4: Run tests and verify WasmJS compiles**

Run: `./gradlew :shared:jvmTest --tests "dev.dimension.flare.data.datastore.TomlDocumentStoreTest" :shared:compileKotlinWasmJs`
Expected: PASS & BUILD SUCCESSFUL.

- [ ] **Step 5: Commit**

```bash
git add shared/src/commonMain/kotlin/dev/dimension/flare/data/datastore/TomlDocument.kt \
  shared/src/commonMain/kotlin/dev/dimension/flare/data/datastore/LegacyDataStoreBridge.kt \
  shared/src/nonWebMain/kotlin/dev/dimension/flare/data/datastore/LegacyDataStoreBridge.nonWeb.kt \
  shared/src/wasmJsMain/kotlin/dev/dimension/flare/data/datastore/LegacyDataStoreBridge.wasmJs.kt \
  shared/src/commonTest/kotlin/dev/dimension/flare/data/datastore/TomlDocumentStoreTest.kt
git commit -m "feat(settings): add TomlDocumentStore, SectionDataStore, and LegacyDataStoreBridge"
```

---

### Task 5: Implement Crash-Safe `SettingsLegacyMigration` & `StateLegacyMigration`

**Files:**
- Create: `shared/src/commonMain/kotlin/dev/dimension/flare/data/datastore/LegacyProtoMigrations.kt`
- Test: `shared/src/commonTest/kotlin/dev/dimension/flare/data/datastore/LegacyProtoMigrationsTest.kt`

**Interfaces:**
- Consumes: `TomlDocument`, `LegacyDataStoreBridge`, `SectionCodecs` (`StandardSectionCodec`, `AppearanceSectionCodec`, `TabSettingsSectionCodec`, `ProxySettingsSectionCodec`), `AppearanceSettings.toPatch`, `TabSettings.toTabSettingsV2`
- Produces:
  ```kotlin
  package dev.dimension.flare.data.datastore

  internal class SettingsLegacyMigration(
      private val bridge: LegacyDataStoreBridge,
  ) : DataMigration<TomlDocument>

  internal class StateLegacyMigration(
      private val bridge: LegacyDataStoreBridge,
  ) : DataMigration<TomlDocument>
  ```

- [ ] **Step 1: Write failing tests in `LegacyProtoMigrationsTest.kt`**

Create `shared/src/commonTest/kotlin/dev/dimension/flare/data/datastore/LegacyProtoMigrationsTest.kt` covering:
- `migratesAllSettingsV2PbFilesToNativeTomlAndCleansUpIncludingFlareConfig`: seeds `app_settings.pb`, `appearance_bag.pb`, `tab_settings_v2.pb`, `proxy_settings.pb`, and `flare_config.pb`; runs `DataStoreFactory.create(..., migrations = listOf(SettingsLegacyMigration(bridge)))`; asserts all 4 sections match original values, `[appearance]` is stored as native TOML (not hex), and all 5 `.pb` files are deleted after commit.
- `fallsBackToV1AppearanceAndTabPbWhenV2MissingOrEmpty`: seeds `appearance_settings.pb` (v1) and `tab_settings.pb` (v1); verifies migration converts both into `[appearance]` and `[tabs]` and deletes the v1 files.
- `prefersV2OverV1WhenBothExistAndPreservesExistingTomlOnCrashRecovery` *(Review Focus #4)*: seeds pre-existing `settings.toml` with `[appearance]` (`theme = "LIGHT"`) alongside leftover `appearance_bag.pb` (`theme = "DARK"`), `appearance_settings.pb`, and unmigrated `proxy_settings.pb`; asserts `[appearance]` keeps `Theme.LIGHT` (does NOT overwrite!), `[proxy]` IS migrated from `proxy_settings.pb`, and all `.pb` files are cleaned up.
- `corruptSingleLegacyPbDoesNotAbortSiblingMigrations` *(Review Focus #4)*: seeds garbage bytes in `app_settings.pb` alongside valid `proxy_settings.pb` and `appearance_bag.pb`; asserts `proxy` and `appearance` still migrate cleanly, `[app]` defaults safely, and cleanup removes the `.pb` files.
- `unloadedPluginTabHexDataSurvivesMigration`: seeds `tab_settings_v2.pb` containing a `TimelineSlot` with `specId = "plugin:missing:feed"` and hex `data = "0a0568656c6c6f"`; asserts the slot survives migration and round-trips through `settings.toml` untouched.
- `migratesAllFiveStatePbFilesToStateTomlAndIgnoresV1OAuthPending`: seeds `home_timeline_preferences.pb`, `notification_preferences.pb`, `discover_preferences.pb`, `compose_config.pb`, `platform_oauth_pending_v2.pb`, plus legacy v1 `platform_oauth_pending.pb`; verifies all 5 v2 stores migrate into `state.toml` and are deleted, while untouched v1 `platform_oauth_pending.pb` is ignored (preserving `PlatformOAuthPendingRepositoryTest` contract).

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :shared:jvmTest --tests "dev.dimension.flare.data.datastore.LegacyProtoMigrationsTest"`
Expected: FAIL.

- [ ] **Step 3: Implement `LegacyProtoMigrations.kt`**

Create `shared/src/commonMain/kotlin/dev/dimension/flare/data/datastore/LegacyProtoMigrations.kt`:
- `SettingsLegacyMigration`:
  - Watched files: `app_settings.pb`, `appearance_bag.pb`, `appearance_settings.pb`, `tab_settings_v2.pb`, `tab_settings.pb`, `proxy_settings.pb`, `flare_config.pb`.
  - `shouldMigrate`: true if any watched file exists via `bridge.exists(...)`.
  - `migrate(currentData)`:
    - Start with `merged = currentData.root.toMutableMap()`.
    - For each section only if `sectionKey !in merged` (or empty):
      - `app`: decode `app_settings.pb` via `runCatching { ProtoBuf.decodeFromByteArray<AppSettings>(bytes) }`.
      - `appearance`: decode `appearance_bag.pb` (if non-empty), else fallback `appearance_settings.pb` → `.toPatch().toBag()`; encode with `AppearanceSectionCodec.encodeAndMerge(null, bag)`.
      - `tabs`: decode `tab_settings_v2.pb` (if `homeSlots.isNotEmpty()`), else fallback `tab_settings.pb` → `.toTabSettingsV2()`; encode with `TabSettingsSectionCodec.encodeAndMerge(null, tabs)`.
      - `proxy`: decode `proxy_settings.pb`, encode with `ProxySettingsSectionCodec.encodeAndMerge(null, proxy)`.
    - Ensure `"schema_version"` is present (keep if `> 1`, else `1`).
  - `cleanUp()`: delete all 7 watched files via `bridge.delete(...)`.
- `StateLegacyMigration`:
  - Watched files: `home_timeline_preferences.pb`, `notification_preferences.pb`, `discover_preferences.pb`, `compose_config.pb`, `platform_oauth_pending_v2.pb`. (Do NOT touch `platform_oauth_pending.pb` v1.)
  - Same idempotent per-section `if (sectionKey !in merged)` + `runCatching` decode + post-commit `cleanUp()`.

- [ ] **Step 4: Run tests to verify they pass**

Run: `./gradlew :shared:jvmTest --tests "dev.dimension.flare.data.datastore.LegacyProtoMigrationsTest"`
Expected: PASS.

- [ ] **Step 5: Commit**

```bash
git add shared/src/commonMain/kotlin/dev/dimension/flare/data/datastore/LegacyProtoMigrations.kt \
  shared/src/commonTest/kotlin/dev/dimension/flare/data/datastore/LegacyProtoMigrationsTest.kt
git commit -m "feat(settings): implement crash-safe legacy ProtoBuf DataMigrations"
```

---

### Task 6: Wire `AppDataStore`, `SettingsRepository`, `ProxyRepository`, and Remove `FlareConfig`

**Files:**
- Modify: `shared/src/commonMain/kotlin/dev/dimension/flare/data/datastore/AppDataStore.kt`
- Delete: `shared/src/commonMain/kotlin/dev/dimension/flare/data/datastore/model/FlareConfig.kt`
- Modify: `shared/src/commonMain/kotlin/dev/dimension/flare/ui/presenter/server/AiTLDRPresenter.kt:50-56`
- Modify: `shared/src/commonMain/kotlin/dev/dimension/flare/data/model/tab/Timeline.kt` (add `TimelineResolver.upgradeLegacySourceData(slot: TimelineSlot): TimelineSlot`)
- Modify: `shared/src/commonMain/kotlin/dev/dimension/flare/data/repository/SettingsRepository.kt`
- Modify: `shared/src/commonMain/kotlin/dev/dimension/flare/data/repository/ProxyRepository.kt`
- Modify: `shared/src/commonMain/kotlin/dev/dimension/flare/di/SharedKoinModule.kt`
- Modify: `shared/src/jvmTest/kotlin/dev/dimension/flare/ui/presenter/HomeSelectionTest.kt:90-96`
- Modify: `shared/src/commonTest/kotlin/dev/dimension/flare/data/datastore/PlatformOAuthPendingRepositoryTest.kt:168-171`
- Modify internal test fixtures passing `FileStorage` to `ProxyRepository(storage)` → `ProxyRepository(appDataStore)` (in `shared/src/commonTest` and `shared/src/jvmTest`, ~25 call sites identified via `rg "ProxyRepository\("`).
- Test: `shared/src/commonTest/kotlin/dev/dimension/flare/data/repository/SettingsRepositoryTabUpgradeTest.kt`

**Interfaces:**
- Consumes: `TomlDocument`, `TomlDocumentSerializer`, `SectionDataStore<T>`, `SectionCodecs`, `createLegacyDataStoreBridge`, `SettingsLegacyMigration`, `StateLegacyMigration`
- Produces:
  - `AppDataStore(fileStorage: FileStorage)` exposing:
    - `appSettingsStore: DataStore<AppSettings>`
    - `appearanceBagStore: DataStore<AppearanceBag>`
    - `tabSettingsV2Store: DataStore<TabSettingsV2>`
    - `proxySettingsStore: DataStore<ProxySettings>`
    - `homeTimelinePreferences: DataStore<HomeTimelinePreferences>`
    - `notificationPreferences: DataStore<AccountSelectionPreferences>`
    - `discoverPreferences: DataStore<AccountSelectionPreferences>`
    - `composeConfigData: DataStore<ComposeConfigData>`
    - `platformOAuthPendingStore: DataStore<PlatformOAuthPendingData>`
  - `ProxyRepository`: public `ProxyRepository(store: DataStore<ProxySettings>)` + internal `ProxyRepository(appDataStore: AppDataStore)` (replacing `ProxyRepository(fileStorage: FileStorage)`).

- [ ] **Step 1: Write failing test in `SettingsRepositoryTabUpgradeTest.kt`**

Create `shared/src/commonTest/kotlin/dev/dimension/flare/data/repository/SettingsRepositoryTabUpgradeTest.kt` covering:
- `legacyHexTimelineSourceDataUpgradesToNativeTomlWithoutOpeningStateTomlOrClearingPositions` *(Review Focus #5)*:
  - Seeds a legacy `tab_settings_v2.pb` whose `TimelineSourceRef.data` is hex-encoded ProtoBuf for `CommonTimelineSpecs.home`, PLUS seeds `state.toml` (or legacy `home_timeline_preferences.pb`) with a saved scroll position for that tab ID, and wraps `FileSystem` to count opens of `state.toml`.
  - Reads `settingsRepository.homeTimelineTabs.first()` while `rememberHomeTimelinePosition = false`.
  - Asserts:
    1. `state.toml` was NEVER opened (0 accesses).
    2. `settings.toml` on disk now contains a structured native TOML table for `target.data` (no hex ProtoBuf string).
    3. Reading `appDataStore.homeTimelinePreferences.data.first()` afterward still contains the saved scroll position untouched!
- `unloadedPluginTabRemainsIntactDuringHexUpgrade`: seeds a legacy `tab_settings_v2.pb` with one registered built-in tab and one unregistered plugin tab (`specId = "plugin:unknown:feed"`, hex `data`); verifies built-in tab upgrades to native TOML table while the plugin tab remains preserved losslessly.

- [ ] **Step 2: Update `AppDataStore.kt`, remove `FlareConfig.kt`, clean `AiTLDRPresenter.kt`**

1. Delete `shared/src/commonMain/kotlin/dev/dimension/flare/data/datastore/model/FlareConfig.kt`.
2. Remove the commented `flareDataStore` line in `AiTLDRPresenter.kt:53`.
3. Rewrite `AppDataStore.kt`:
   - Holds `private val legacyBridge by lazy { createLegacyDataStoreBridge(fileStorage) }`.
   - `private val settingsDocumentStore: DataStore<TomlDocument> by lazy { ... }` pointing at `"settings.toml"`, with `TomlDocumentSerializer()`, `ReplaceFileCorruptionHandler { legacyBridge.backupCorrupt("settings.toml"); TomlDocument() }`, and `migrations = listOf(SettingsLegacyMigration(legacyBridge))`.
   - `private val stateDocumentStore: DataStore<TomlDocument> by lazy { ... }` pointing at `"state.toml"`, with `ReplaceFileCorruptionHandler { legacyBridge.backupCorrupt("state.toml"); TomlDocument() }`, and `migrations = listOf(StateLegacyMigration(legacyBridge))`.
   - Exposes all 9 `SectionDataStore<T>` properties lazily (`appSettingsStore`, `appearanceBagStore`, `tabSettingsV2Store`, `proxySettingsStore` on `settingsDocumentStore`; `homeTimelinePreferences`, `notificationPreferences`, `discoverPreferences`, `composeConfigData`, `platformOAuthPendingStore` on `stateDocumentStore`).

- [ ] **Step 3: Update `SettingsRepository.kt`, `ProxyRepository.kt`, and `SharedKoinModule.kt`**

1. `Timeline.kt` & `SettingsRepository.kt`:
   - In `Timeline.kt`, add `internal fun upgradeLegacySourceData(slot: TimelineSlot): TimelineSlot` on `TimelineResolver` (plus `internal fun reencodeAsJson(encodedData: String): String` on `TimelineSpec<T>`): for `TimelineSlotContent.Source`, if `!source.data.trimStart().startsWith("{")` and `specs[source.specId]` is registered, decode via `spec.decode(source.data)` and re-encode via `JSON.encodeToString(spec.serializer, decoded)` inside `runCatching`; for `TimelineSlotContent.Group`, recurse on `children`.
   - In `SettingsRepository.kt`, delegate `appearanceBagStore` to `appDataStore.appearanceBagStore` and `tabSettingsV2Store` to `appDataStore.tabSettingsV2Store`. Remove unused `createDataStore` helper.
   - `ensureAppearanceMigrated()`: triggers reading/completing `appearanceBagStore` migration idempotently (`appearanceBagStore.data.first()`).
   - `ensureTabSettingsMigrated()`: guarded by `tabSettingsMigrationMutex`; reads `tabSettingsV2Store.data.first()`, computes `upgraded = current.homeSlots.map(timelineResolver::upgradeLegacySourceData)`, and only if `upgraded != current.homeSlots` persists it directly via `tabSettingsV2Store.updateData { it.copy(homeSlots = it.homeSlots.map(timelineResolver::upgradeLegacySourceData)) }` (bypassing `updateTabSettingsV2` so `homeTimelinePreferences` / `state.toml` is NEVER touched!).
2. `ProxyRepository.kt`:
   - Replace `internal constructor(fileStorage: FileStorage)` with `internal constructor(appDataStore: AppDataStore) : this(appDataStore.proxySettingsStore)`.
   - Keep `public constructor(store: DataStore<ProxySettings>)` intact.
3. `SharedKoinModule.kt`:
   - Change `fun proxyRepository(fileStorage: FileStorage)` to `fun proxyRepository(appDataStore: AppDataStore): ProxyRepository = ProxyRepository(appDataStore)`.

- [ ] **Step 4: Update internal test call sites & `.pb` filename assertions**

- Update all internal test files in `shared/src/commonTest` and `shared/src/jvmTest` that called `ProxyRepository(storage)` / `ProxyRepository(fileStorage)` to pass the test's existing `appDataStore` (or `AppDataStore(fileStorage)` in standalone proxy tests where no `AppDataStore` existed).
- Update `HomeSelectionTest.kt:91`: change `"home_timeline_preferences.pb"` to `"state.toml"`.
- Update `PlatformOAuthPendingRepositoryTest.kt:170`: change `"platform_oauth_pending_v2.pb"` to `"state.toml"`.

- [ ] **Step 5: Run targeted tests**

Run:
```bash
./gradlew :shared:jvmTest \
  --tests "dev.dimension.flare.data.repository.SettingsRepositoryTabUpgradeTest" \
  --tests "dev.dimension.flare.ui.presenter.HomeSelectionTest" \
  --tests "dev.dimension.flare.ui.presenter.DiscoverAccountRestorationTest" \
  --tests "dev.dimension.flare.ui.presenter.SettingsImportExportPresenterTest" \
  --tests "dev.dimension.flare.data.datastore.*" \
  --tests "dev.dimension.flare.data.model.appearance.*" \
  --tests "dev.dimension.flare.data.model.tab.*"
```
Expected: PASS (all green).

- [ ] **Step 6: Commit**

```bash
git add -A
git commit -m "feat(settings): unify AppDataStore, SettingsRepository, and ProxyRepository onto TOML"
```

---

### Task 7: End-to-End Integration Tests & Cross-Platform Verification

**Files:**
- Create: `shared/src/commonTest/kotlin/dev/dimension/flare/data/datastore/UnifiedTomlSettingsIntegrationTest.kt`
- Create: `shared/src/wasmJsTest/kotlin/dev/dimension/flare/data/datastore/LegacyDataStoreBridgeWasmTest.kt`

**Interfaces:**
- Consumes: `AppDataStore`, `SettingsRepository`, `ProxyRepository`, `PlatformOAuthPendingRepository`, `ExportSettingsPresenter`, `ImportSettingsPresenter`, `LegacyDataStoreBridge`
- Produces: Complete regression & cross-platform verification suite proving every spec requirement.

- [ ] **Step 1: Write end-to-end integration tests in `UnifiedTomlSettingsIntegrationTest.kt` and `LegacyDataStoreBridgeWasmTest.kt`**

In `UnifiedTomlSettingsIntegrationTest.kt`:
- `persistsAllSectionsIntoTwoCleanTomlFilesWithoutHexProtobuf`: updates `AppSettings` (with OpenAI config, DeepL translate config, image translation, manga reader config, plugin origins), `AppearanceKeys` (including `ColorSeed = 0xFF02EBD200000000u` and `PostActionLayout`), `TabSettingsV2` (recursive group + per-tab appearance override), `ProxySettings` (profiles + `"alice@example.social"` policy), and all 5 `state.toml` slices; reads raw UTF-8 text of `settings.toml` and `state.toml` from `FileStorage` and asserts:
  - Only `settings.toml` and `state.toml` exist (zero `.pb` files).
  - `settings.toml` contains `schema_version = 1`, `[app]`, `[appearance.app]`, `[appearance.timeline]`, `[tabs]`, `[proxy]`, `"0xFF02EBD200000000"`, and does NOT contain `"translation ="`, `"preTranslation ="`, or `AiPromptDefaults.TRANSLATE_PROMPT`.
  - Fresh `AppDataStore` + `SettingsRepository` + `ProxyRepository` pointed at the same directory restores every single value identically.
- `handEditedCorruptFieldAndUnknownSectionRecoverCleanlyAcrossRestart`: modifies `settings.toml` on disk to inject `[future_plugin]\nflag = true`, `[app]\nfutureFlag = 42\nvideoPlaybackSpeed = "broken"\nhomeTimelineAutoRefreshInterval = "INVALID"`, and a corrupt `[[tabs.homeSlots]]` entry; re-opens fresh `AppDataStore`, verifies only the corrupt fields/slot fall back while all valid settings survive, writes an unrelated setting (`mxgaEnabled = true`), and confirms `[future_plugin]` and `futureFlag = 42` are still preserved on disk.
- `syntaxCorruptSettingsTomlBacksUpAndRecoversWithoutAffectingStateToml`: overwrites `settings.toml` with invalid TOML while `state.toml` has valid saved data; re-opens fresh `AppDataStore`, asserts `settings.toml.corrupt` is created, `settingsRepository` recovers cleanly with defaults, and `state.toml` data remains intact.
- `exportAndImportRoundTripWithLegacyAndNewJsonFormats`: verifies `ExportSettingsPresenter` → `ImportSettingsPresenter` round-trip writes cleanly into `settings.toml`, strips custom AI headers, and leaves `proxy` and `state.toml` untouched.

In `LegacyDataStoreBridgeWasmTest.kt`:
- Verifies `createLegacyDataStoreBridge(WebFileStorage())` reads Base64-encoded legacy `.pb` entries from `window.localStorage`, deletes migrated keys, and backs up corrupt entries to `"$name.corrupt"`.

- [ ] **Step 2: Run full test & cross-platform compile verification matrix**

Run:
1. Full JVM unit test suite (including `DataStoreStorageWindowsSafetyTest`):
   `./gradlew :shared:jvmTest`
2. Android host tests:
   `./gradlew :shared:testAndroidHostTest`
3. WasmJS compilation & tests:
   `./gradlew :shared:compileKotlinWasmJs :shared:wasmJsBrowserTest` (if headless Chrome is unavailable in the environment, report it explicitly and verify `:shared:compileKotlinWasmJs :shared:compileTestKotlinWasmJs`)
4. Apple KLIB compilation check (on macOS host, confirming `tomlkt:0.6.1` links cleanly with Kotlin `2.4.21` and Apple targets):
   `./gradlew :shared:compileKotlinIosSimulatorArm64 :shared:compileKotlinMacosArm64`
5. Dependent modules compilation sanity check (`:app`, `:desktopApp`, `:feature:plugin`, `:feature:agent`, `:feature:tab`):
   `./gradlew :desktopApp:compileKotlin :feature:plugin:compileKotlinJvm :feature:tab:compileKotlinJvm`
6. Check code style (`ktlintCheck` on `:shared`):
   `./gradlew :shared:ktlintCheck`

Expected: All verification commands exit 0 with zero failures.

- [ ] **Step 3: Commit**

```bash
git add shared/src/commonTest/kotlin/dev/dimension/flare/data/datastore/UnifiedTomlSettingsIntegrationTest.kt \
  shared/src/wasmJsTest/kotlin/dev/dimension/flare/data/datastore/LegacyDataStoreBridgeWasmTest.kt
git commit -m "test(settings): add unified TOML end-to-end integration and WasmJS bridge tests"
```

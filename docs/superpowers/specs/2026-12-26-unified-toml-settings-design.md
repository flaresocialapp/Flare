# Unified TOML Settings Storage Design

Date: 2026-12-26
Status: Ready for approval (builder check completed)

## 1. Intent & Why

Flare currently persists settings and UI preferences across **10 separate binary ProtoBuf `DataStore` files** (`app_settings.pb`, `appearance_bag.pb`, `tab_settings_v2.pb`, `proxy_settings.pb`, `home_timeline_preferences.pb`, `notification_preferences.pb`, `discover_preferences.pb`, `compose_config.pb`, `platform_oauth_pending_v2.pb`, and unused `flare_config.pb`), plus legacy v1 migration leftovers (`appearance_settings.pb`, `tab_settings.pb`).

This causes two concrete problems:
1. **Scattered, hard-to-manage storage**: Settings ownership is fragmented across `AppDataStore`, `SettingsRepository`, and `ProxyRepository`, with ten separate files to manage, inspect, and migrate across Android, Desktop JVM, iOS, macOS, and WasmJS.
2. **Low fault tolerance of binary ProtoBuf**: `kotlinx.serialization.protobuf.ProtoBuf` relies on positional wire numbers (requiring permanent `@Deprecated` field tombstones in `AppSettings` and `AppearanceSettings` to prevent silent corruption), has no `corruptionHandler` wired in Flare, and fails whole-file deserialization whenever a single field drifts in type, an enum entry is removed, or bytes are corrupted. Even inside `AppearanceBag` and `TabSettingsV2`, nested values are still hex-encoded ProtoBuf strings.

This design unifies settings persistence into **two human-readable, fault-tolerant TOML documents**—`settings.toml` for explicit user configuration and `state.toml` for automatic UI memory and transient flow state—completely eliminating `.pb` settings files and adding three-tier fault tolerance (syntax corruption recovery with backup, per-section/per-field/per-item isolation, and forward-compatible unknown-key preservation).

---

## 2. Goals, Non-Goals, and Anti-Goals

### Goals
- **Converge 10 `.pb` DataStores into 2 TOML documents (`settings.toml` + `state.toml`)** and remove dead `flare_config.pb` / `FlareConfig`.
- **Three-tier fault tolerance**:
  1. **File syntax corruption**: Unparseable TOML never crashes the app; backs up the corrupt document (e.g., `settings.toml.corrupt` on nonWeb, `settings.toml.corrupt` key on Web) and recovers with defaults.
  2. **Section, field, and collection-item isolation**: Invalid/mismatched field types, removed enum values, or corrupted individual items (a single tab slot, proxy profile/account policy, appearance entry, OAuth pending entry, or timeline position) fall back to their default or are dropped in isolation without losing other valid settings.
  3. **Forward compatibility**: Updating one section merges only known keys back into the preserved `TomlTable`, retaining unknown sections and unknown keys written by newer versions or extensions.
- **Eliminate nested hex-ProtoBuf in persisted TOML**:
  - Persist `AppearanceBag` (both top-level `[appearance]` and per-tab `appearanceOverride`) as native typed TOML values rather than hex-encoded ProtoBuf strings.
  - Persist `TimelineSourceRef.data` as structured native TOML tables (via canonical JSON payload in `TimelineSourceRef.data`) while keeping decode fallback for legacy hex ProtoBuf from old `.pb` files and old JSON exports.
- **Zero-loss automatic one-time migration**: Seamlessly migrate all existing `.pb` stores (including v1 `appearance_settings.pb` and `tab_settings.pb`) across both non-Web (Okio files) and WasmJS (`window.localStorage`), deleting legacy `.pb` entries only after the migrated TOML document is durably committed.
- **Low-invasion integration**: Expose `SectionDataStore<T>` projections implementing `androidx.datastore.core.DataStore<T>` so existing Presenters and tests require minimal changes and concurrent writes serialize cleanly.

### Non-Goals
- **Not migrating non-settings storage**: Room `AppDatabase` (`DbAccount`, drafts, keyword filters, search history, RSS sources), `CacheDatabase`, `mxga_snapshot.pb` (network cache), `ugoira_cache/`, `draft_media/`, plugin subsystem directories (`AppFileStore`), and platform-native OS storage (`AndroidMediaSaveLocationRepository` `SharedPreferences`, `MacMediaSaveLocationStore` `UserDefaults` security-scoped bookmark, iOS `MediaCacheMaintenance` `UserDefaults`, Web Paraglide locale / OAuth `sessionStorage`).
- **Not supporting live external editing**: No file watchers / runtime hot-reload when the file is edited externally while Flare is running, and no preservation of user-authored `#` comments or custom whitespace/formatting on rewrite. (Offline inspection and manual repair while Flare is closed are naturally supported.)
- **Not changing deeplink URL wrapper format**: `DeeplinkRoute`, `DeeplinkEvent`, and `TimelineDeepLinkRouteResolver` (`encodeTimelineLoaderKey`) keep their existing compact hex-ProtoBuf outer URL encoding. Forward-only compatibility applies to `TimelineSourceRef.data` inside newly created timeline deeplinks (new Flare decodes both legacy hex and new JSON payloads; older Flare builds do not need to open newly minted timeline deeplinks).
- **Not changing the user-facing export/import envelope format**: `ExportDataPresenter` / `ExportSettingsPresenter` / `ImportSettingsPresenter` continue using `flare_data_export.json` (`SettingsExport` JSON + all legacy JSON import variants, stripping custom AI headers and excluding device-local state and proxy settings). Compatibility is **forward-only** (new Flare imports both legacy and new `flare_data_export.json` backups; older Flare builds do not need to import backups exported by this version, matching Flare's prior `tabSettings v1 → v2` and `appearanceSettings → appearanceBag` precedent).
- **Not changing secret storage model**: API keys in `AppSettings` (`aiConfig`, `translateConfig`, `imageTranslationConfig`) remain in `settings.toml` under the same local file permissions as the current `app_settings.pb`.

### Anti-Goals
- **Breaking Windows NTFS safety**: Must keep `SerializedIoStorage` read/write serialization and `RetryingAtomicMoveFileSystem` intact (`DataStoreStorageWindowsSafetyTest` must pass).
- **Opening multiple `DataStore` instances for the same file**: `SettingsRepository`, `ProxyRepository`, and `AppDataStore` must all route through the single `settings.toml` `DataStore` instance (never construct a second `DataStore` pointing at `settings.toml`).
- **Eagerly opening `state.toml` when unused**: `state.toml` must stay lazily initialized and independent of `settings.toml` so disabling `rememberHomeTimelinePosition` never opens `state.toml` (`HomeSelectionTest.unreadableOptionalPreferencesDoNotBlockHome` must pass).
- **Truncating or failing on `ColorSeed: ULong`**: Compose `Color.value` sets the top byte (e.g. `0xFF02EBD200000000u`), exceeding TOML's signed 64-bit integer max (`Long.MAX_VALUE`). Encoding it as a raw TOML integer would fail or corrupt colors.
- **Dropping unloaded/uninstalled plugin tabs on rewrite**: Loading and saving `settings.toml` before plugins register their `TimelineSpec`s must preserve plugin tabs losslessly.
- **Whole-document deserialization failure**: Any single corrupt field or removed enum entry must never wipe unrelated sections or sibling fields.

---

## 3. Constraints

- **Targets & Toolchain**: Kotlin Multiplatform targeting **Android, JVM Desktop, iOS, macOS, and WasmJS** (`Kotlin 2.4.21`, `kotlinx.serialization 1.13.0`, `androidx.datastore:datastore-core` & `datastore-core-okio 1.3.0`).
- **Per-platform storage roots remain unchanged**:
  - Android: `context.filesDir/datastore/{settings.toml,state.toml}`
  - JVM Desktop & macOS: `~/.flare/{settings.toml,state.toml}`
  - iOS: `NSDocumentDirectory/{settings.toml,state.toml}`
  - WasmJS: `window.localStorage` via DataStore web storage
- **DI Acyclicity**: `AppDataStore` is injected into `AccountRepository`, and `AccountRepository` implements `AccountService` which is injected into `TimelineResolver`. Therefore, **`AppDataStore` must NOT depend on `TimelineResolver` or `PlatformRuntimeData`**.
- **Existing Model Serialization Compatibility**:
  - Several sealed hierarchies (`AppSettings.AiConfig.Type`, `AppSettings.TranslateConfig.Provider.Plugin/DeepL/GoogleCloud/LibreTranslate`, `IconType`, `ProxyRef`, `UiText`, `UiTextArgument`) do not carry short `@SerialName` annotations and are already persisted/exported with their Kotlin FQCN discriminators (covered by `TranslateConfigSerializationTest` and `SettingsImportExportPresenterTest`). Existing `@Serializable` annotations on domain models must remain backward-compatible with legacy ProtoBuf and `SettingsExport` JSON.
  - `AppearanceBag` and `AppearancePatchTest` contracts must continue passing (`AppearanceBag.toPatch()` decodes legacy hex-ProtoBuf entries for `SettingsExport` JSON and legacy `.pb` migration).
  - `ProxyRepository` keeps its public constructor `ProxyRepository(store: DataStore<ProxySettings>)` so existing unit/UI tests with fake `DataStore<ProxySettings>` continue compiling and passing.

---

## 4. Approaches Considered

### Dropped: Direct Whole-File `Toml.decodeFromString<AllSettings>`
Deserializing one monolithic `@Serializable` root class directly from TOML text fails the core fault-tolerance requirement: a single invalid field type, removed enum variant, or malformed list item causes `decodeFromString` to throw and lose the entire document, and writing back strips unknown keys from newer app versions.

### Approach 1 (Selected): Dual `DataStore` + `tomlkt` AST + Tolerant `JsonElement` Bridge + `SectionDataStore` Projection
- Keep `androidx.datastore.core.DataStore` (reusing `SerializedIoStorage` + `RetryingAtomicMoveFileSystem` on non-Web and `WebLocalStorage` on WasmJS) with exactly **2 physical documents**: `settings.toml` and `state.toml`.
- Add `dev.eav.tomlkt:tomlkt:0.6.1` (KMP including `wasmJs`) strictly behind an internal `TomlCodec` interface to parse/emit `TomlTable` AST.
- Bridge `TomlTable` ↔ `JsonElement` at the section layer so object deserialization reuses first-party `kotlinx-serialization-json` (1.13.0) with a descriptor-driven tolerant sanitizer (extending the pattern already proven in `shared/src/commonMain/kotlin/dev/dimension/flare/common/Json.kt`).
- Expose `SectionDataStore<T>` projections implementing `DataStore<T>` for minimal caller churn and single-DataStore concurrency safety.
- **Trade-offs**: Avoids writing/maintaining a TOML 1.0 grammar parser from scratch, reuses battle-tested cross-platform I/O and first-party JSON polymorphism, and isolates `tomlkt` behind an internal interface. Only risk is verifying `tomlkt:0.6.1` builds cleanly against Kotlin `2.4.21` + all 5 targets (especially WasmJS and Apple KLIBs); if it fails verification during implementation, the internal `TomlCodec` boundary allows swapping in Approach 2's in-repo parser without redesigning upper layers.

### Approach 2 (Not Selected — Fallback): Dual `DataStore` + In-Repo Pure-Kotlin TOML 1.0 Parser/Writer ↔ `JsonElement`
- Identical storage, fault-tolerance, and `SectionDataStore` architecture as Approach 1, but replaces `tomlkt` with a custom in-repo TOML 1.0 lexer/parser/writer (~500–800 LOC).
- **Trade-offs**: Zero third-party KMP dependency risk, at the cost of implementing and maintaining full TOML 1.0 syntax edge cases ourselves. Retained as the clean fallback behind `TomlCodec` only if `tomlkt` fails target verification.

### Approach 3 (Not Selected): Replace `androidx.datastore` with a Custom `UnifiedTomlStore`
- Drop `datastore-core` entirely and build custom `Mutex` + `MutableStateFlow` + atomic file I/O + optional debounced writes for `state.toml`, refactoring all `DataStore<T>` consumers into custom slice APIs.
- **Trade-offs**: Enables custom write debouncing and removes `datastore-core`, but forces re-implementing/re-verifying Windows NTFS locking, WasmJS storage, and refactoring 30+ presenters and test fakes unrelated to the goal.

---

## 5. Detailed Design

### 5.1 Document Split & Section Ownership

#### File 1: `settings.toml` (Explicit User Configuration)
Owned by `AppDataStore.settingsDocumentStore` (lazy).

| TOML Section | Domain Model | Consumer / Repository | Exported in `flare_data_export.json`? |
|---|---|---|---|
| `schema_version` | `Int` (`1`) | Document metadata | No |
| `[app]` | `AppSettings` | `AppDataStore.appSettingsStore`, `SettingsRepository.appSettings` | Yes (with custom AI headers stripped) |
| `[appearance]` | `AppearanceBag` / `AppearancePatch` | `SettingsRepository` (via `AppDataStore.appearanceBagStore`) | Yes |
| `[tabs]` | `TabSettingsV2` | `SettingsRepository` (via `AppDataStore.tabSettingsV2Store`) | Yes |
| `[proxy]` | `ProxySettings` | `ProxyRepository` (via `AppDataStore.proxySettingsStore`) | No (device-local) |

#### File 2: `state.toml` (Automatic UI Memory & Transient Flow State)
Owned by `AppDataStore.stateDocumentStore` (lazy — never opened until a state section is read or written).

| TOML Section | Domain Model | Consumer / Repository | Exported? |
|---|---|---|---|
| `schema_version` | `Int` (`1`) | Document metadata | No |
| `[home_timeline]` | `HomeTimelinePreferences` | `AppDataStore.homeTimelinePreferences` | No |
| `[notification]` | `AccountSelectionPreferences` | `AppDataStore.notificationPreferences` | No |
| `[discover]` | `AccountSelectionPreferences` | `AppDataStore.discoverPreferences` | No |
| `[compose]` | `ComposeConfigData` | `AppDataStore.composeConfigData` | No |
| `[oauth_pending]` | `PlatformOAuthPendingData` | `PlatformOAuthPendingRepository` (via `AppDataStore.platformOAuthPendingStore`) | No |

#### Removed Dead Store
- `flare_config.pb` / `FlareConfig` / `AppDataStore.flareDataStore` has no live usages (only one commented-out line in `AiTLDRPresenter.kt:53`). Remove `FlareConfig` and `flareDataStore`, and delete any leftover `flare_config.pb` during `settings.toml` legacy cleanup.

---

### 5.2 Document Model, `TomlCodec`, and `SectionDataStore<T>`

#### Document Representation
Each `DataStore` persists a `TomlDocument`:
```kotlin
internal data class TomlDocument(
    val root: JsonObject = JsonObject(emptyMap()),
)
```
*(Builder note / my call: holding the canonical parsed tree as an immutable `JsonObject`—converted from/to `TomlTable` inside `TomlCodec`—keeps `TomlDocument`, `SectionDataStore`, merge logic, and descriptor-based tolerant decoding 100% decoupled from `tomlkt` types! Only `TomlCodec` imports `dev.eav.tomlkt.*`.)*

Wait—check TOML type fidelity across `TomlTable` ↔ `JsonObject`:
- **TOML Table** ↔ `JsonObject`
- **TOML Array** ↔ `JsonArray`
- **TOML Boolean / Integer (`Long`) / Float (`Double`) / String** ↔ `JsonPrimitive` (preserving string vs non-string distinction via `JsonPrimitive(string)` vs `JsonPrimitive(boolean/number)`).
- **TOML `null` omission rule**: TOML 1.0 has no `null`. When encoding `JsonObject` → `TomlTable`:
  - Any object entry whose value is `JsonNull` is omitted.
  - Any `JsonNull` element inside a `JsonArray` is skipped (none of Flare's settings models store nullable list items; if ever encountered, skipping prevents encoding crashes).
- **TOML integer range rule**: TOML integers are signed 64-bit (`Long`).
  - `JsonPrimitive` numeric values outside `Long.MIN_VALUE..Long.MAX_VALUE` (such as `ULong` > `Long.MAX_VALUE`) must be serialized as strings before reaching `TomlTable` (handled explicitly for `ColorSeed`, and guarded in `JsonToToml` converter by emitting out-of-range integer primitives as strings rather than crashing).
- **Non-finite floats (`NaN`, `Infinity`)**: TOML 1.0 supports `nan`/`inf`, or guard finite defaults for settings floats (`videoPlaybackSpeed`, `fontSizeDiff`, `lineHeightDiff`).
- **TOML DateTime literals** (if ever present from unknown/hand-edited keys): preserve as string literal in `JsonPrimitive` so round-trip does not crash.
- **Sparse encoding (`encodeDefaults = false`) for non-`[appearance]` sections**: `[app]`, `[tabs]`, `[proxy]`, and all `state.toml` sections omit Kotlin default values on write (matching existing `ProtoBuf.Default` semantics). This keeps `settings.toml` concise, prevents `@Deprecated(level = DeprecationLevel.ERROR)` tombstones in `AppSettings.AiConfig` (`translation`, `preTranslation`) from being written to disk, and ensures future updates to default values (such as `AiPromptDefaults`) continue applying to users who have not customized them.
- **Always emit `schema_version = 1`** at the root on write (my call: if an existing file already carries a higher `schema_version > 1`, preserve that integer instead of downgrading it; otherwise write `1`).

#### `SectionDataStore<T>` Projection
`AppDataStore` creates lightweight `SectionDataStore<T>` views over `settingsDocumentStore` and `stateDocumentStore`:
- Implements `androidx.datastore.core.DataStore<T>`.
- `override val data: Flow<T>`:
  ```kotlin
  documentStore.data
      .map { doc -> codec.decodeSection(doc.root[sectionKey]) }
      .distinctUntilChanged()
  ```
- `override suspend fun updateData(transform: suspend (t: T) -> T): T`:
  - Calls `documentStore.updateData { doc -> ... }`.
  - Decodes `current = codec.decodeSection(doc.root[sectionKey])`, invokes `updated = transform(current)`.
  - Encodes `encoded = codec.encodeSection(updated)`.
  - **Merges** `encoded` into `doc.root[sectionKey]` (retaining unknown keys — see §5.3) and returns updated `TomlDocument`.
  - Returns `updated` to the caller.
- **No-op write avoidance**: If `updated == current` and the section already exists in `doc.root` with no structural changes, `updateData` returns `doc` unchanged (avoids unnecessary disk rewrites when `transform` is a no-op, e.g., `PlatformOAuthPendingRepository.consume` when entry is absent).

---

### 5.3 Three-Tier Fault Tolerance Specification

#### Tier 1: File-Level Syntax Corruption Recovery + Backup
- On read (`TomlDocumentSerializer.readFrom`):
  - If input is empty/whitespace-only, return `TomlDocument()` (empty root -> all sections use defaults).
  - Parse UTF-8 text via `TomlCodec.parse(text)`.
  - If parsing throws (malformed TOML syntax, truncated write, invalid UTF-8), throw `androidx.datastore.core.CorruptionException`.
- Wire `ReplaceFileCorruptionHandler` into `DataStoreFactory.create(...)`:
  - Before returning `TomlDocument()`, invoke platform backup helper `LegacyAndCorruptFileBridge.backupCorrupt(name)`:
    - **nonWeb**: Copy/move existing `fileStorage.dataStoreFile(name)` to `fileStorage.dataStoreFile("$name.corrupt")` (overwriting any previous single `.corrupt` backup so disk usage stays bounded — my call).
    - **wasmJs**: Copy existing `localStorage` entry under `name` to `"$name.corrupt"` (best-effort `runCatching` so quota errors never block recovery).
  - Return `TomlDocument()` so DataStore replaces the corrupt file with a clean default document and the app boots cleanly.

#### Tier 2: Section-, Field-, and Item-Level Tolerant Decoding
Every section is decoded independently from `doc.root[sectionKey]` inside `runCatching` (falling back to section default only if the section value itself is not a table/object or unexpected catastrophic error occurs).

Inside each section, build a **reusable descriptor-driven tolerant `JsonElement` sanitizer** (`TolerantJsonDecoder`, generalizing the existing `sanitizeNullableMismatches` / `isDeeplyCompatibleWith` logic in `shared/src/commonMain/kotlin/dev/dimension/flare/common/Json.kt`):
1. **Object (`StructureKind.CLASS`) field isolation**:
   - Unknown keys are ignored during decoding (`ignoreUnknownKeys = true`).
   - *(My call — codebase prerequisite)*: Give `AppSettings.version` a Kotlin default value `= ""` (matching `AppSettings.default = AppSettings(version = "")`) so omitting or corrupting `version` in sparse TOML never fails the entire `[app]` section due to `isElementOptional == false`.
   - For each declared property `index`:
     - Recursively sanitize the property's `JsonElement` against `descriptor.getElementDescriptor(index)`.
     - If the property value is incompatible with its descriptor (wrong primitive type, invalid enum value, malformed nested object/polymorphic discriminator):
       - If the property is **optional** (`descriptor.isElementOptional(index)` — has a Kotlin default value, which covers nearly every field in `AppSettings`, `ProxySettings`, `TabSettingsV2`, `TimelinePresentation`, `HomeTimelinePreferences`, etc.): **omit the key from the sanitized object** so `kotlinx.serialization` uses its Kotlin default value!
       - Else if the property is **nullable**: replace with `JsonNull`.
       - Else (required non-optional, non-nullable field is corrupt): the enclosing object itself is incompatible and propagates up to its parent (where either the parent field falls back to default, or if inside a list/map, that single item/entry is dropped!).
2. **Enum (`SerialKind.ENUM`) validation**:
   - Accept only valid enum entry names (matches `descriptor.getElementName(i)`). Invalid/removed enum names fail compatibility for *that field only* -> omitted -> falls back to field's Kotlin default (or dropped if inside a `List<Enum>`, e.g., `TimelineFilterConfig.excludedKinds`).
3. **Polymorphic (`PolymorphicKind.SEALED`) validation**:
   - Verify discriminator (`type`) matches a known sealed subtype descriptor and validate against that subtype's descriptor (recursively handling nested fields and recursive structures like `TimelineSlot` → `TimelineSlotContent.Group.children`).
   - If the discriminator is unknown or required subtype fields are corrupt (e.g., an invalid `AiConfig.Type` or removed `TranslateConfig.Provider` or corrupt `TimelineSlotContent`): the polymorphic field is marked incompatible -> omitted so `AiConfig.type` falls back to `Type.OpenAI("", "", "")`, `TranslateConfig.provider` falls back to `Provider.GoogleWeb`, or the single corrupt `TimelineSlot` is dropped from `homeSlots` while all healthy tabs survive!
4. **Collection (`StructureKind.LIST`) item isolation**:
   - Sanitize each list element independently. If an element is incompatible (e.g., one corrupted `TimelineSlot`, one corrupted `ProxyProfile`, one corrupted `LinkOpenDefaults.Rule`, one corrupted `PlatformOAuthPendingData.Entry`, one removed enum in `excludedKinds`), **skip only that corrupt element** and keep all valid elements!
   - *(My call — codebase prerequisite)*: Fix `ImmutableListSerializer` and `ImmutableMapSerializer` in `shared/src/commonMain/kotlin/dev/dimension/flare/common/SerializableImmutableList.kt` to delegate their `SerialDescriptor` to `ListSerializer(dataSerializer).descriptor` and `MapSerializer(keySerializer, valueSerializer).descriptor` instead of hardcoded `List<String>` / `Map<String, String>`. This ensures `TolerantJsonDecoder` sees actual element descriptors (e.g., `PostActionFamily` enum inside `PostActionLayoutConfig`) and drops individual invalid enum entries instead of passing them through as strings.
   - *(Note on `TimelineSlotContent.Group.children`: invalid child slots are dropped individually without dropping the parent group!)*
5. **Map (`StructureKind.MAP`) entry isolation**:
   - Sanitize each map value independently; drop only entries whose key or value is incompatible (e.g., one corrupt `ProxyPolicy` in `ProxySettings.accounts`, one corrupt `HomeTimelinePosition` in `HomeTimelinePreferences.positions`, one corrupt plugin entry in `enabledTimelineProcessorPlugins`).
6. **Domain post-validation** (specifically `ProxySettings`):
   - After decoding `ProxySettings`, sanitize dangling references safely if needed (e.g., if a referenced `proxyId` profile was dropped due to corruption, reset that dangling policy to `SYSTEM` for `global` or `INHERIT` for an account rather than crashing later on `ProxySettings.resolve`).

#### Tier 3: Unknown-Key Preservation (Merge-on-Write with Sparse Encoding)
When writing an updated section back to `TomlDocument.root` under `encodeDefaults = false`:
- Maintain a **schema-aware recursive merge** `mergePreservingUnknownKeys(existing: JsonElement?, encoded: JsonObject, descriptor: SerialDescriptor): JsonObject`:
  - Start from all entries in `existing` (if `existing is JsonObject`) whose key is **NOT** in the set of known property names declared by `descriptor` (preserving unknown/future keys!).
  - For each known property declared by `descriptor`:
    - **If `encoded` contains the key**:
      - If the property is a nested `StructureKind.CLASS` (not a user-edited dynamic `MAP` or `LIST`!) and both existing and encoded are `JsonObject`, recurse `mergePreservingUnknownKeys` so unknown keys inside nested sub-tables (like `[app.aiConfig]` or `[app.mangaReaderConfig]`) are also preserved.
      - If the property is a `PolymorphicKind.SEALED` and the `type` discriminator matches the existing `type`, recurse using the active subtype's descriptor; if the user switched `type` (e.g., `GoogleWeb` → `DeepL`), replace the polymorphic sub-table cleanly with `encoded` (do not leak old subtype fields into the new subtype!).
      - For dynamic `MAP` (e.g. `proxy.accounts`, `home_timeline.positions`, `app.enabledTimelineProcessorPlugins`) and `LIST` (e.g. `tabs.homeSlots`, `proxy.profiles`), replace with `encoded` directly so intentional user deletions (removing a tab, proxy, or account rule) persist properly.
    - **If `encoded` omitted the key** (either because a nullable field was cleared to `null`, OR because a field/nested class equals its Kotlin default under `encodeDefaults = false`):
      - If the property is a **non-nullable `StructureKind.CLASS`** and `existing[key]` is a `JsonObject`, recurse `mergePreservingUnknownKeys(existing[key], JsonObject(emptyMap()), childDescriptor)`: this strips all known keys (which reverted to defaults) while preserving any unknown nested keys inside that sub-table; keep the sub-table **only if** the merged result is non-empty, otherwise omit it!
      - If the property is a **non-nullable `PolymorphicKind.SEALED`** whose default subtype matches `existing[key]["type"]`, recurse with the default subtype's descriptor and an empty encoded object (retaining any unknown nested keys inside that default polymorphic sub-table; omit only if empty afterward).
      - Otherwise (primitive, enum, list, map, or nullable property cleared to `null` such as `aiConfig.agentType = null` or `selectedTabId = null`), remove the known key from the merged result.
- At the root level of `settings.toml` / `state.toml`, updating `[app]` touches ONLY `root["app"]`; all other known sections AND any unknown top-level sections/keys in `root` remain completely untouched.
- For `[appearance]`, unknown keys under `[appearance]` (keys not in `AppearanceKeys`) are likewise preserved across updates, while explicitly cleared known `AppearanceKey`s are removed from `[appearance]`.

---

### 5.4 Unwrapping Nested Hex-ProtoBuf (`AppearanceBag` & `TimelineSourceRef.data`)

#### 5.4.1 `[appearance]` Native TOML Representation
Currently `AppearanceBag` stores `entries: Map<String, String>` with hex-encoded ProtoBuf values (`"app.theme" -> "0801"`).

In `settings.toml`:
- `AppearanceKeys` IDs all follow `<namespace>.<name>` (currently `app.*` and `timeline.*`).
- Persist `[appearance]` as nested tables matching those dotted paths:
  ```toml
  [appearance.app]
  theme = "DARK"
  dynamic_theme = true
  color_seed = "0xFF02EBD200000000"
  post_line_spacing = "Standard"

  [appearance.timeline]
  show_media = true
  media_layout = "Auto"

  [appearance.timeline.post_action_layout]
  enabled = true
  primary = ["Reply", "Comment", "Repost", "Like", "React"]
  overflow = ["Translate", "Bookmark", "Favorite", "Share", "Delete", "Report", "MuteUser", "BlockUser"]
  hidden = []
  ```
- **Codec rules (`AppearanceTomlCodec`)**:
  - Mapping between `AppearancePatch` / `AppearanceBag` and `JsonObject` for `[appearance]` (reused for BOTH top-level `[appearance]` AND per-tab `TimelinePresentation.appearanceOverride`!):
  - **Encode (`AppearanceBag` → `JsonObject`)**:
    - Convert `bag.toPatch()`. For each `(id, value)` in `patch.explicitEntries`:
      - Look up `key = AppearanceKeys[id]`.
      - Encode `value`:
        - Special case **`AppearanceKeys.ColorSeed` (`ULong`)**: encode as `"0x${value.toString(16).uppercase().padStart(16, '0')}"` (a `JsonPrimitive` string — avoids TOML signed `Long` overflow for Compose `Color.value`!).
        - All other keys: encode with `JSON_WITH_ENCODE_DEFAULT.encodeToJsonElement(key.serializer, value)`.
      - Place under `root[namespace][name]` (splitting `id` on the first `.`; if an ID has no dot, place directly at `root[id]`).
    - When updating `[appearance]`, preserve any unknown keys/sub-tables in existing `[appearance]` that do not match any known `AppearanceKeys` ID, while removing any known `AppearanceKey` that was cleared from `patch`.
  - **Decode (`JsonObject` → `AppearanceBag`)**:
    - For each known `key` in `AppearanceKeys.all`:
      - Look up `element = root[namespace][name]` (also check flat `root[key.id]` as a lenient fallback if someone hand-wrote `"app.theme" = "DARK"` at `[appearance]` root!).
      - If absent, skip (default applies via `AppearancePatch`).
      - Decode tolerantly per-key (`runCatching`):
        - Special case **`AppearanceKeys.ColorSeed`**: accept hex string (`"0x..."` / `"#..."`), decimal string (`"191442"`), or non-negative integer (`Long`)!
        - All other keys: run `TolerantJsonDecoder` against `key.serializer` (so even a single invalid enum inside `PostActionLayoutConfig.primary` drops just that enum rather than losing the entire layout!).
      - If decoding a key fails, skip that key alone (falls back to default); other appearance keys remain intact.
    - Convert the decoded `AppearancePatch` to `AppearanceBag` (keeping `SettingsRepository.appearanceBag` and `SettingsExport` JSON 100% compatible with existing callers and tests).

#### 5.4.2 `[tabs]` & `TimelineSourceRef.data` Native TOML Representation
Currently `TimelineSpec.source(...)` sets `TimelineSourceRef.data = ProtoBuf.encodeToHexString(serializer, data)` and `TimelineSpec.decode(encodedData)` calls `ProtoBuf.decodeFromHexString(serializer, encodedData)`.

To eliminate hex-ProtoBuf in `settings.toml` **without** creating a DI cycle between `AppDataStore` and `TimelineResolver` and **without** dropping tabs belonging to unloaded plugins:
1. **Canonical JSON in `TimelineSpec.source(...)` + Dual Decode in `TimelineSpec.decode(...)`**:
   - Change `TimelineSpec.source(...)` to encode `data` using `JSON.encodeToString(serializer, data)` (a JSON object string like `{"accountKey":{"id":"alice","host":"mastodon.social"}}`; for `AllRssTimelineData` `data object`, `{}`).
   - Change `TimelineSpec.decode(encodedData: String)`:
     - If `encodedData.trimStart().startsWith("{")`: decode via `JSON.decodeFromString(serializer, encodedData)` (with `ignoreUnknownKeys = true; coerceInputValues = true`).
     - Else: fall back to `ProtoBuf.decodeFromHexString(serializer, encodedData)` (transparently handles legacy `.pb` files, legacy `flare_data_export.json` imports, and existing deeplinks!).
   - Also update `TabSettingsMigration.kt` (v1 → v2 slot builders) to encode `TimelineSourceRef.data` with `JSON.encodeToString` instead of `ProtoBuf.encodeToHexString`.
2. **Native TOML Table in `settings.toml` (`TabSettingsTomlCodec`)**:
   - In `[tabs]`, serialize `TabSettingsV2` (`homeSlots: List<TimelineSlot>`) using `TolerantJsonDecoder` with two targeted tree transformations:
     - **`TimelineSourceRef.data`**:
       - **On write**: If `source.data` starts with `{` and parses as a `JsonObject`, emit it directly as a **nested TOML table** (`data = { accountKey = { id = "...", host = "..." } }`)! If `source.data` is still an un-upgraded legacy hex string (e.g., from an unloaded plugin migrated from `.pb`), emit it as a TOML string (`data = "<hex>"`) so it is preserved losslessly.
       - **On read**: If `target["data"]` is a `JsonObject` (native TOML table), stringify it back to canonical JSON (`JSON.encodeToString(JsonObject.serializer(), obj)`) for `TimelineSourceRef.data`. If `target["data"]` is a `JsonPrimitive` string (legacy hex string or JSON string), pass it through directly.
     - **`TimelinePresentation.appearanceOverride`**:
       - **On write**: Encode using `AppearanceTomlCodec.encode(bag)` so per-tab appearance overrides are ALSO native TOML sub-tables (no hex ProtoBuf inside `[tabs]` either!).
       - **On read**: Decode using `AppearanceTomlCodec.decode(obj)` (if a legacy `entries` hex map is somehow present, fall back to `AppearanceBag` decoding).
3. **Automatic Upgrade of Legacy Hex `TimelineSourceRef.data` After Migration**:
   - When `tab_settings_v2.pb` is migrated into `settings.toml` by `AppDataStore`, its `TimelineSourceRef.data` initially holds legacy hex strings (because `AppDataStore` has no dependency on `TimelineResolver`).
   - *(My call — avoiding scroll-reset & `sourceActive` churn)*: In `SettingsRepository.ensureTabSettingsMigrated()` (which runs **before** `tabSettingsV2` / `homeTimelineTabs` emits its first value, and ALREADY has `timelineResolver: TimelineResolver`), run a one-time idempotent normalization pass directly against `tabSettingsV2Store.updateData { ... }` (bypassing `updateTabSettingsV2`, which would diff `contentSourceKey`, touch `state.toml`, and wipe saved home scroll positions!). For any `TimelineSourceRef.data` that is still non-JSON hex and whose `specId` is registered in `timelineResolver`, decode with `spec.decode(hex)` and re-encode as canonical JSON → persisted as a native TOML table. Unloaded/uninstalled plugin tabs safely remain as hex strings until their plugin loads.
   - *(Note: `TimelineDeepLinkRouteResolver` / `encodeTimelineLoaderKey` continues wrapping `TimelineSlot` in ProtoBuf hex for compact URLs; forward-only compatibility applies to newly minted deeplinks whose inner `TimelineSourceRef.data` is JSON.)*

---

### 5.5 One-Time Automatic Migration from Legacy `.pb` Files (nonWeb & WasmJS)

#### Platform Bridge: `DataStoreFileBridge` (`expect`/`actual`)
Because `WebFileStorage` is an in-memory stub and WasmJS `DataStore` uses `window.localStorage` (Base64-encoded by `WebLocalStorage` in `datastore-core-okio 1.3.0`), define a narrow internal platform bridge:
```kotlin
internal interface LegacyDataStoreBridge {
    suspend fun exists(name: String): Boolean
    suspend fun readBytes(name: String): ByteArray?
    suspend fun delete(name: String)
    suspend fun backupCorrupt(name: String)
}
```
- **`nonWebMain` implementation**: Operates on `fileStorage.dataStoreFile(name)` using `fileStorage` (`exists`, `read`, `delete`; `backupCorrupt` copies existing file bytes to `fileStorage.dataStoreFile("$name.corrupt")` before recovery).
- **`wasmJsMain` implementation**:
  - `exists(name)` / `readBytes(name)`: Reads `window.localStorage.getItem(name)` and Base64-decodes it (matching `androidx.datastore.core.okio.WebLocalStorage` encoding in DataStore 1.3.0; if Base64 decode fails, returns `null`).
  - `delete(name)`: `window.localStorage.removeItem(name)`.
  - `backupCorrupt(name)`: Copies raw `window.localStorage.getItem(name)` to `window.localStorage.setItem("$name.corrupt", raw)` inside `runCatching`.
  - *(Note: on WasmJS, `settings.toml` and `state.toml` themselves can continue using `WebLocalStorage` in `DataStoreStorage.wasmJs.kt`, OR use a tiny UTF-8 `WebUtf8LocalStorage` so DevTools shows raw TOML text — my call: keep `WebLocalStorage` for consistency with `DataStore` 1.3.0 unless raw DevTools readability is desired, and `backupCorrupt` copies the stored value either way. Left as a builder call whether to keep `WebLocalStorage` or store raw UTF-8 strings on Web, as long as round-trip and legacy Base64 migration both work cleanly.)*

#### Atomic Crash-Safe Migration via `androidx.datastore.core.DataMigration<TomlDocument>`
Attach a `DataMigration<TomlDocument>` to each of the two `DataStore` instances in `DataStoreFactory.create(migrations = listOf(...))`:

1. **`SettingsLegacyMigration` (on `settings.toml`)**:
   - **Legacy files watched**:
     - `app_settings.pb` → `[app]`
     - `appearance_bag.pb` (and v1 fallback `appearance_settings.pb`) → `[appearance]`
     - `tab_settings_v2.pb` (and v1 fallback `tab_settings.pb`) → `[tabs]`
     - `proxy_settings.pb` → `[proxy]`
     - `flare_config.pb` → deleted only (dead store)
   - **`shouldMigrate(currentData)`**: Returns `true` if ANY of the above legacy files exists via `bridge.exists(...)`.
   - **`migrate(currentData)`**:
     - For each section **not already present** in `currentData.root` (so a crash between commit and cleanup never overwrites already-migrated user edits!):
       - `[app]`: decode `app_settings.pb` (`ProtoBuf.decodeFromByteArray<AppSettings>`), wrapped in `runCatching` (a corrupt legacy `.pb` is logged/skipped without aborting migration of other `.pb` files!).
       - `[appearance]`: prefer `appearance_bag.pb` (`AppearanceBag`) if present and non-empty; otherwise fall back to `appearance_settings.pb` (`AppearanceSettings.toPatch().toBag()`). Encode into native `[appearance]` TOML structure via `AppearanceTomlCodec`.
       - `[tabs]`: prefer `tab_settings_v2.pb` (`TabSettingsV2`) if present and non-empty; otherwise fall back to `tab_settings.pb` (`TabSettings.toTabSettingsV2()`). Encode into `[tabs]`.
       - `[proxy]`: decode `proxy_settings.pb` (`ProxySettings`), encode into `[proxy]`.
     - Ensure `schema_version = 1` is set.
   - **`cleanUp()`**: Invoked by `DataStore` **strictly after** the migrated `settings.toml` is durably written. Deletes all migrated legacy `.pb` files (including `appearance_settings.pb`, `tab_settings.pb`, and dead `flare_config.pb`) via `runCatching { bridge.delete(...) }`.

2. **`StateLegacyMigration` (on `state.toml`)**:
   - **Legacy files watched**:
     - `home_timeline_preferences.pb` → `[home_timeline]`
     - `notification_preferences.pb` → `[notification]`
     - `discover_preferences.pb` → `[discover]`
     - `compose_config.pb` → `[compose]`
     - `platform_oauth_pending_v2.pb` → `[oauth_pending]`
   - Same idempotent `shouldMigrate` / per-file `runCatching` `migrate` / post-commit `cleanUp` guarantees as `SettingsLegacyMigration`.
   - Because `stateDocumentStore` is lazy, `StateLegacyMigration` does **not** run until a state preference is actually accessed—preserving `HomeSelectionTest.unreadableOptionalPreferencesDoNotBlockHome`.

3. **Legacy Migration Helpers Kept Compatible**:
   - `SettingsRepository.ensureAppearanceMigrated()` and `SettingsRepository.ensureTabSettingsMigrated()` become lightweight/no-op (or trigger reading the migrated section + optional hex→JSON `TimelineSourceRef.data` upgrade for tabs), keeping public method signatures intact so existing callers and `SettingsImportExportPresenterTest` don't break.
   - `AppearanceMigration.kt` and `TabSettingsMigration.kt` conversion helpers (`AppearanceSettings.toPatch()`, `TabSettings.toTabSettingsV2()`, `toTimelineSlotOrNull()`) remain intact because `ImportSettingsPresenter` and `SettingsLegacyMigration` still need them.

---

### 5.6 Dependency Injection & Repository Wiring

- **`AppDataStore`** (`@Single`):
  - Owns `private val settingsDocumentStore: DataStore<TomlDocument>` (file: `settings.toml`) and `private val stateDocumentStore: DataStore<TomlDocument>` (file: `state.toml`), both `by lazy`.
  - Exposes `SectionDataStore<T>` properties:
    - Settings (`settings.toml`):
      - `appSettingsStore: DataStore<AppSettings>`
      - `appearanceBagStore: DataStore<AppearanceBag>`
      - `tabSettingsV2Store: DataStore<TabSettingsV2>`
      - `proxySettingsStore: DataStore<ProxySettings>`
    - State (`state.toml`):
      - `homeTimelinePreferences: DataStore<HomeTimelinePreferences>`
      - `notificationPreferences: DataStore<AccountSelectionPreferences>`
      - `discoverPreferences: DataStore<AccountSelectionPreferences>`
      - `composeConfigData: DataStore<ComposeConfigData>`
      - `platformOAuthPendingStore: DataStore<PlatformOAuthPendingData>`
  - Removes `flareDataStore`.
- **`SettingsRepository`**:
  - Stops creating its own `appearanceBagStore` and `tabSettingsV2Store`; delegates to `appDataStore.appearanceBagStore` and `appDataStore.tabSettingsV2Store` (alongside existing `appDataStore.appSettingsStore`).
- **`ProxyRepository`**:
  - Keeps `public constructor(store: DataStore<ProxySettings>)` intact.
  - Changes internal convenience constructor and `SharedKoinModule.proxyRepository` to accept `AppDataStore` (`ProxyRepository(appDataStore.proxySettingsStore)`), eliminating the duplicate `DataStore` instance!
  - Updates internal test call sites that used `ProxyRepository(storage)` to pass `appDataStore` (or `ProxyRepository(appDataStore.proxySettingsStore)`).
- **`SettingsExport` / `ExportSettingsPresenter` / `ImportSettingsPresenter`**:
  - Unchanged external JSON contract (`flare_data_export.json`): reads from `SettingsRepository` (`appearanceBag`, `appSettings` stripped of custom AI headers, `tabSettingsV2`) and writes back via `SettingsRepository` (which updates `settings.toml` atomically per section).
  - `ImportSettingsPresenter` continues supporting all 4 JSON formats (`SettingsExport`, `LegacyAppearanceSettingsExport`, `LegacySettingsExport`, `LegacyAppearanceSettingsAndTabsExport`).

---

### 5.7 Verification & Test Plan

The implementation must verify:
1. **TOML Codec & Round-Trip Tests (`commonTest`)**:
   - Every section model (`AppSettings` with all `AiConfig.Type` and `TranslateConfig.Provider` variants + `ImageTranslationConfig` + `LinkOpenDefaults` + `MangaReaderConfig` + `enabledTimelineProcessorPlugins`, `AppearanceBag` with all 35 `AppearanceKeys` including `ColorSeed = 0xFF02EBD200000000u` and `PostActionLayoutConfig`, `TabSettingsV2` with nested recursive `Group` slots, `TimelineSourceRef.data`, per-tab `appearanceOverride`, `ProxySettings`, and all 5 `state.toml` models) round-trips cleanly through `settings.toml` / `state.toml`.
   - Verify no hex-ProtoBuf appears in `settings.toml` for `[appearance]`, per-tab `appearanceOverride`, or newly created / upgraded `TimelineSourceRef.data`.
2. **Three-Tier Fault-Tolerance Tests (`commonTest` & `jvmTest`)**:
   - **Tier 1**: Broken TOML syntax (e.g., unclosed quote / invalid header) -> backs up to `settings.toml.corrupt`, recovers cleanly with defaults, app does not throw.
   - **Tier 2**:
     - Wrong primitive type on one `AppSettings` field (e.g., `videoPlaybackSpeed = "fast"`) -> only `videoPlaybackSpeed` resets to `1f`; all other fields (`language`, `aiConfig`, `proxy`, `tabs`, `appearance`) remain intact.
     - Unknown/removed enum value (e.g., `theme = "NEON_FUTURE"`, `homeTimelineAutoRefreshInterval = "TEN_YEARS"`) -> only that field resets to default.
     - Corrupt `AiConfig.type` discriminator -> only `aiConfig.type` resets to default while `tldr`, `translatePrompt`, and other sections survive.
     - Corrupt single `TimelineSlot` in `tabs.homeSlots` -> only that slot is skipped; healthy tabs remain intact.
     - Corrupt single `ProxyProfile` or `ProxySettings.accounts` entry -> only the corrupt item is dropped, and dangling `proxyId` references safely normalize instead of crashing `ProxySettings.resolve`.
   - **Tier 3**: Unknown top-level section `[future_feature]`, unknown keys inside `[app]`, `[app.aiConfig]`, and `[appearance]` survive round-trip writes to unrelated or sibling fields; explicitly clearing a nullable field (`agentType = null`, `selectedTabId = null`) or deleting a map/list item actually removes it.
3. **Migration Tests (`commonTest` & `jvmTest`)**:
   - Full legacy `.pb` set (including v1 `appearance_settings.pb` and `tab_settings.pb`, v2 `appearance_bag.pb` and `tab_settings_v2.pb`, `proxy_settings.pb`, `flare_config.pb`, and all 5 state `.pb` files) migrates to `settings.toml` and `state.toml` with zero data loss and cleans up old `.pb` files.
   - Partial corruption during migration (one `.pb` file has garbage bytes) migrates all healthy `.pb` files instead of failing the whole migration.
   - Crash-resilience test: leftover `.pb` file when `settings.toml` already contains the migrated section does not overwrite newer TOML data and still cleans up the `.pb` file.
   - Unloaded plugin tab (unknown `specId` with hex `data`) survives migration and subsequent `settings.toml` writes without loss.
4. **Regression & Cross-Platform Tests**:
   - Existing `DataStoreStorageWindowsSafetyTest`, `HomeSelectionTest`, `DiscoverAccountRestorationTest`, `SettingsImportExportPresenterTest`, `AppearancePatchTest`, `AppearanceMigrationTest`, `TabSettingsMigrationTest`, `ProxySettingsPresenterTest`, `PlatformOAuthPendingRepositoryTest`.
   - *(My call — test filename updates)*: Update the hardcoded `.pb` filename assertions in `HomeSelectionTest` (intercept `state.toml` rather than `home_timeline_preferences.pb` when verifying unreadable optional preferences do not block Home) and `PlatformOAuthPendingRepositoryTest` (assert `state.toml` is created while legacy v1 `platform_oauth_pending.pb` remains ignored).
   - Build & test verification across KMP targets (JVM, Android host tests, WasmJS compile/test, and Apple compile/link check to confirm `tomlkt:0.6.1` compatibility with `Kotlin 2.4.21`).

---

## 6. Decisions Made vs. Left to the Builder

### Decided (Fixed by User)
- Dual-file layout: `settings.toml` (user configuration: `app`, `appearance`, `tabs`, `proxy`) and `state.toml` (UI memory & transient flow state: `home_timeline`, `notification`, `discover`, `compose`, `oauth_pending`); dead `flare_config.pb` removed.
- Flare-managed storage (no live external hot-reload, no user comment preservation); offline readable/repairable.
- Architecture: Approach 1 (Dual `DataStore` + `tomlkt` behind internal `TomlCodec` + descriptor-driven `JsonElement` tolerant decoding + `SectionDataStore<T>` projection).
- Native TOML encoding for `[appearance]` (including `ColorSeed` hex string) and `TimelineSourceRef.data` (via canonical JSON payload + dual decode fallback).
- Forward-only compatibility for `flare_data_export.json` and timeline deeplinks: new Flare reads both legacy hex-ProtoBuf and new JSON formats; older Flare builds do not need to import exports created by this version.
- Sparse TOML encoding (`encodeDefaults = false`) for non-`[appearance]` sections (`[app]`, `[tabs]`, `[proxy]`, and `state.toml`) with unknown-key preservation on omitted default sub-tables.
- Automatic one-time migration via `DataMigration` + post-commit cleanup.

### Designer Calls (Settled for Builder — Confirm While Reading)
- Keep `TomlDocument.root` as immutable `JsonObject` internally so only `TomlCodec` imports `dev.eav.tomlkt.*`.
- Overwrite a single bounded `$name.corrupt` backup file on syntax corruption (instead of accumulating timestamped backups) and preserve `schema_version` if `> 1`.
- Give `AppSettings.version` default value `= ""` so missing/corrupt `version` in sparse TOML never invalidates the whole `[app]` section.
- Fix `ImmutableListSerializer` / `ImmutableMapSerializer` descriptors to delegate to `ListSerializer(dataSerializer).descriptor` / `MapSerializer(keySerializer, valueSerializer).descriptor` so `PostActionLayoutConfig` gets real element-level enum validation.
- Perform hex→JSON `TimelineSourceRef.data` upgrade directly on `tabSettingsV2Store` inside `ensureTabSettingsMigrated()` before `homeTimelineTabs` emits, avoiding `updateTabSettingsV2` scroll-position clears and keeping `state.toml` closed when unused.
- Update hardcoded `.pb` filename assertions in `HomeSelectionTest` and `PlatformOAuthPendingRepositoryTest` to `state.toml`.

### Left to the Builder
- Exact package/file names and internal class organization under `shared/src/*/kotlin/dev/dimension/flare/data/datastore/` (and `toml/` subpackage if preferred).
- Exact implementation of `TomlCodec` (`tomlkt:0.6.1` configuration flags such as indentation, multiline string formatting, and `TomlTable` ↔ `JsonObject` conversion helper) — and exercising the fallback to an in-repo TOML 1.0 codec behind `TomlCodec` if `tomlkt:0.6.1` fails to compile/link on any of Flare's 5 KMP targets.
- Whether `DataStoreStorage.wasmJs.kt` keeps `WebLocalStorage` (Base64) or wraps `window.localStorage` as plain UTF-8 text for `settings.toml` / `state.toml` (both satisfy the design; plain UTF-8 is a nice DevTools bonus if clean).
- Exact TOML key casing for `[app]` / `[tabs]` / `[proxy]` / `state.toml` sections (recommended: match Kotlin `@Serializable` property names directly so `TolerantJsonDecoder` and `SettingsExport` require zero field-by-field mapping and avoid acronym mangling like `openAIHeaders` → `open_a_i_headers`, while `[appearance]` uses the existing `AppearanceKeys` `snake_case` names).
- Exact helper APIs on `AppDataStore` for testing (e.g., optional custom `CoroutineScope` or `LegacyDataStoreBridge` injection in tests).

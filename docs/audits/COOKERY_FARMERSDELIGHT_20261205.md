# Cookery / Farmer's Delight upstream audit

Source audit began on 2026-12-05 and continued after local midnight on 2026-12-06
(Asia/Shanghai). The revisions below are immutable audit inputs, not a claim that
they will remain default-branch HEAD after the audit.

## Exact source revisions

| Repository | Audited default-branch revision | Commit time (UTC) | Declared version |
| --- | --- | --- | --- |
| `Nicoppara/KaleidoscopeCookery_Plugin` | `17673fae390df445ba315fb0bb46fe50b2be5535` | `2026-12-05T14:48:45Z` | `1.3.0` |
| `Nodemc-developing/Farmersdelight-Plugin-Pro` | `624f5f239fdd9a0d9d5a21d5ec6fc9a7af00c492` | `2026-12-05T15:40:15Z` | `1.2.11` |
| Existing StarGenesis Cookery provider source | `7aca215fca067314d1593dd287621f96fb8913e4` in `addxiaoyi/SenLuo_Plugin` | Existing lock | `1.3.0` |

Public source was inspected using GitHub commit/tree endpoints and raw files at
those exact SHAs. No upstream implementation or resource pack was imported. This
audit does not change `scripts/cookery-api-lock.json`, the Cookery Maven version,
`CookeryBridge.SOURCE_REVISION`, or the existing seven-family provider contract.

## Cookery compatibility findings

Local authority:

- `scripts/cookery-api-lock.json`: `addxiaoyi/SenLuo_Plugin` at the revision above,
  artifact `1.3.0-sg7aca215fca06`, expected upstream recipe-test total 28;
- `stargenesis-cookery/pom.xml`: that Cookery artifact and locked CraftEngine
  `26.9.1` APIs;
- `stargenesis-cookery/src/main/java/dev/stargenesis/cookery/CookeryAccess.java`:
  public API owner identity, configuration-loading state, CE readiness and lease;
- `stargenesis-cookery/src/main/java/dev/stargenesis/cookery/RecipeCopies.java`:
  Accurate/Flex/Pot/Stockpot/Chopping/Teapot/BambooTray metadata;
- `scripts/prepare_cookery_api.py`: locked raw Git blob validation and API build.

Official source at `17673fae390df445ba315fb0bb46fe50b2be5535`:

- `src/main/java/net/kaleidoscope/cookery/recipe/FoodRecipeRegistry.java` exposes
  Accurate/Flex/Chopping/Teapot lists and counts. Its `totalRecipeCount()` sums only
  those four families. It has public `readSnapshot(Supplier<T>)`, `generation()`,
  and `isConfigurationLoading()`;
- that file does not expose the current bridge's `potRecipes()`,
  `stockpotRecipes()`, or `bambooTrayRecipes()` calls;
- `gradle.properties` declares plugin `1.3.0` and minimum CE compile version `26.9`.

Changing only the repository and source revision would break the current typed
adapter and weaken its seven-family promise. The official and fork provider must
be treated as separate audited capability sets, or the required features must
first be reconciled upstream. Missing families must not silently appear as complete
support. Keeping the current Cookery pin is intentional.

`scripts/prepare_cookery_api.py` has an additional preparation defect for a future
repository switch: ZIP entries are addressed through the hard-coded
`SenLuo_Plugin-{revision}/{path}` root even though the download URL comes from
`lock['repository']`. A future generalized preparer must derive and validate the
archive root from the locked repository name, while retaining path traversal,
symlink, maximum-member-size, and blob-hash checks. This audit does not alter it.

### Official extension points added by PR 62

Entry point: `src/main/java/net/kaleidoscope/cookery/api/KaleidoscopeCookeryAPI.java`.

```text
static HeatSourceRegistry heatSources()
static FoodGroups foodGroups()
static ApplianceFoodRegistry applianceFoods()
```

`api/HeatSourceRegistry.java`:

```text
static HeatSourceRegistry instance()
void register(Key blockId)
void register(Key blockId, String property, boolean expected)
void unregister(Key blockId)
void clear()
```

An unqualified registration makes a CE block always hot; a property rule tests
one boolean state. Per-ID registration replaces a previous rule. There is no
per-plugin owner token; `clear()` is global and is unsuitable for removing only
StarGenesis declarations. The `rule(Key)` accessor is explicitly internal and is
not an integration call surface.

`recipe/FoodGroups.java`:

```text
static FoodGroups instance()
List<Key> equivalentTags()
List<Key> seasoningTags()
List<Key> tags()
Kind kindOf(Key tag)
void put(Key tag, Kind kind)
void remove(Key tag)
boolean hasEquivalents()
boolean hasSeasonings()
int equivalentTagCount()
int seasoningTagCount()
boolean isSeasoning(Key itemId)
Key canonical(Key itemId)
```

`recipe/ApplianceFoodRegistry.java`:

```text
static ApplianceFoodRegistry instance()
void register(ApplianceType type, Key key)
void register(ApplianceType type, String key)
void registerAll(ApplianceType type, Collection<Key> keys)
void unregister(ApplianceType type, Key key)
void unregisterAll(ApplianceType type, Collection<Key> keys)
void clear(ApplianceType type)
boolean isAllowed(ApplianceType type, Key key)
boolean isAllowed(ApplianceType type, String key)
```

These are useful future shared-food/heat contracts, but writing them changes
runtime gameplay registries and requires ownership/reload/disable handling. Their
presence does not prove the existing StarGenesis pinned provider exposes them.

## Farmer's Delight public contract

`src/main/java/com/huidu/farmersdelight/api/FarmersDelightApi.java` declares
`API_VERSION = 4`; `get()` returns its static singleton. `hasFeature(String)`
normalizes the name and advertises `recipes`, `station-query`, `harvest-event`,
`cook-start-event`, `buff-change-event`, `cooking-experience-location`, `common-tags`,
and other capability IDs. Capability presence does not prove StarGenesis acceptance.

`isAvailable()` checks the running plugin and enabled flag.
`isContentLoaded()` checks whether any custom item has loaded; it is not a recipe
publication guard. Public API facades do not expose a recipe-manager token,
generation, configuration-loading flag, or atomic read lease.

The API exposes no Bukkit ServicesManager registration for a recipe catalog in
the inspected main/API source. Integrations use the public singleton/facades,
resolved through the registered plugin owner's class loader. `api/PluginAccess`
is marked internal and explicitly says addons must not call it.

### Immediately implementable two-family metadata directory

`api/recipe/FarmersDelightRecipes.java` exports the following public static methods:

```text
List<String> cookingPotRecipeIds()
RecipeInfo cookingPotRecipe(String id)
List<String> cuttingBoardRecipeIds()
RecipeInfo cuttingBoardRecipe(String id)
```

`api/recipe/RecipeInfo.java` is the public record:

```text
RecipeInfo(String id, String type, List<String> ingredients, List<String> tools,
           ItemStack container, List<ItemStack> results, int cookTimeTicks,
           double experience, String category)
```

The constructor and stack accessors defensively clone result/container stacks.
Ingredient text flattens `Item`, `Tag`, `AdvancedTag`, and `Choice` variants.
Output chance entries and full NBT/quantity matching semantics are not represented.
The recipe IDs call returns the managers' default recipe map IDs; it is not proof
of all custom/group-specific recipes. The directory must describe exactly those
public families, not every internal FD recipe group.

`api/item/FarmersDelightItems.idOf(ItemStack)` resolves an existing stack's ID.
`create`, `buildIcon`, `damage`, and other mutation/build helpers are outside the
read-only directory scope.

`FarmersDelightApi.recipeTypes()` / `recipeType(String)` expose addon display types.
The built-in two-family manager lists are not registered through that API map.
`ViewableRecipe.inputs()` and `result()` are display projections, and cannot serve
as full input matching semantics or identify the internal managers.

StarGenesis implements this first scope in `FarmersDelightController` and
`ReflectiveFarmersDelightCatalog`; see `docs/FARMERSDELIGHT_CATALOG.md` for the exact
admission and non-atomic-read limitations. It does not replace `RecipeCatalog` or
change the Cookery provider's `senluo.cookery` identity.

### Further public functionality available for later bounded adapters

- `api/block/FarmersDelightBlocks` (experimental): station identification and
  `cookingPot(Block)`, `cuttingBoard(Block)`, `skillet(Block)`, `stove(Block)` snapshots.
  `CookingPotSnapshot` defensively copies stacks/location and reports recipe ID,
  progress, duration, remaining time, and heat state. Access needs region ownership;
  upstream Folia support does not automatically validate StarGenesis Folia use.
- `api/block/HeatSources.of(Plugin)`: `addVanillaBlock(String)`,
  `addConductor(String)`, `addCustomBlock(String): boolean`, `addCustomTag(String)`,
  `remove(String): boolean`, `clear()`, `size(): int`. Declarations replay on reload.
  `remove` and `clear` stop future replay but the current effective heat table
  retains entries until reload. Custom state filters constrain strict station heat;
  handheld skillet proximity deliberately accepts registered sources even when
  the state filter is off. Those semantics differ from a universal heat predicate.
- `FarmersDelightApi.registerCommonTags(String, Map<String,List<String>>)` and
  `unregisterCommonTags(String)` have source ownership and are possible future
  cross-plugin-tag integration points, but are mutations rather than metadata reads.
- Recipe registration, discovery, UI, item-display, buff, advancement, villager,
  and scheduler APIs exist; no such capability is implemented by the directory.

### Events inspected

All paths below are under `src/main/java/com/huidu/farmersdelight/api/event/`.

| Public event | Relevant contract | Directory consequence |
| --- | --- | --- |
| `FarmersDelightWarmupEvent` | `getReason(): String` | Notification only; no begin/end lock |
| `FarmersDelightReloadEvent` | `getReason(): String` | Notification only; no generation token |
| `FarmersDelightCleanupEvent` | `addRemoved(int)`, `getRemoved(): int` | Cleanup accounting, not unload identity |
| `FarmersDelightProduceEvent` | UUID, source, cloned result stack and location | Observation of production, no transaction ID or cancellation |

The event tree also contains harvest, cook-start, buff-change, recipe-discovery,
migrate, and profession-experience events; their full behavioral contracts were
not validated here. No FD production event can by itself establish settlement
idempotency or authorize repeated payouts.

## Platform, build, and license differences

`src/main/resources/paper-plugin.yml` declares:

- name `Farmersdelight-Plugin-Pro`, provides alias `FarmersDelight`;
- `api-version: '1.21'`, `folia-supported: true`;
- required CraftEngine `load: BEFORE`, `join-classpath: true`;
- optional KaleidoscopeCookeryPlugin and numerous other integrations.

`build.gradle.kts` declares version `1.2.11`, default CE dependency `26.9`, Java
toolchain 25 with `options.release=21`, compile Paper API `1.21` and test Paper API
`1.21.4`. It produces an API-classifier jar, plugin jar, and a separate content-pack
ZIP. Those build settings do not establish runtime acceptance for StarGenesis's
Paper `1.21.11` / CE `26.9.1` envelope. Reflection against exact owner APIs avoids a
base compile/shade dependency, but runtime class-loader behavior still needs testing.

Upstream `LICENSE` contains GNU AGPLv3. `src/main/resources/NOTICE.txt` explicitly
states plugin code is AGPL-3.0-only, records original Farmer's Delight MIT assets,
VillagersDelight AGPL integration, and bundled-library notices. Do not mistake the
original mod's MIT license for the plugin's code license. This source review is not
a legal determination about combined distribution; no upstream code or assets are
copied into StarGenesis by this work.

## Validation boundary

This audit and implementation subtask did not start Java, Maven, Gradle, Python,
Paper, or any server. Resource-intensive validation is delegated to the root task's
bounded serial runner. Focused command tests and isolated exact-name provider/CE
reflection fixtures exist as source, but have not been compiled or executed in this
subtask. They are not a successful test result. Provider-loaded signature checks,
class-loader ownership, readiness,
reload/disable behavior, non-atomic recipe changes, and actual Paper behavior are
still pending acceptance.

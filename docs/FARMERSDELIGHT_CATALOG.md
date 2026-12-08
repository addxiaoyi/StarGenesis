# Farmer's Delight read-only catalog

The public command and completion entry points capture at most four arguments
before host or permission callbacks. Later catalog lookup and read callbacks use
the same captured request. Null or oversized arrays retain their existing
invalid-input behavior. See the [request snapshot review](audits/PUBLIC_REQUEST_SNAPSHOTS_20261206.md)
for the regression sources and current verification limits.

## Provider contract

The optional `/genesis farmers` command reads the two public metadata families
exported by `Nodemc-developing/Farmersdelight-Plugin-Pro` at source revision
`624f5f239fdd9a0d9d5a21d5ec6fc9a7af00c492` (release version `1.2.11`, API version `4`).
The installed plugin must have the exact name `Farmersdelight-Plugin-Pro`.
Its `provides: [FarmersDelight]` alias does not substitute for the verified owner.

Implementation lives in
`stargenesis-paper/src/main/java/dev/stargenesis/paper/farmersdelight/`.
The base plugin has no upstream Java imports, compile dependency, bundled upstream
classes, or copied upstream resources. It resolves exact public API signatures
through the installed provider's own class loader. Version checks are compatibility
admission checks, not proof that the installed jar was built from that source SHA.

The current admission envelope is Paper `1.21.11`, the primary server thread,
CraftEngine `26.9.1`, and an enabled original StarGenesis instance. Upstream advertises
Folia support, but this StarGenesis catalog does not admit Folia. No background worker,
timer, process, persistent cache, or new resource-pack content is created.

## Commands and permission

Permission: `stargenesis.farmersdelight` (operator access in the root plugin descriptor).

```text
/genesis farmers status
/genesis farmers list cooking_pot [page]
/genesis farmers list cutting_board [page]
/genesis farmers inspect cooking_pot <id>
/genesis farmers inspect cutting_board <id>
```

Recipe IDs may be bare upstream IDs or namespaced IDs. They must be at most 256
characters and contain only letters, digits, underscore, period, colon, slash, and
hyphen. List pages contain at most 16 sorted IDs; the accepted maximum page is 128.
Tab completion is static and never queries a provider. Output is sanitized through
the existing plain-command-text formatter with a 512-code-point line budget.

`status` reports the two loaded metadata counts and explicitly states that the API
does not provide an atomic recipe snapshot guarantee. `inspect` copies only:

- ID, family, ingredient text, and tool text;
- container/result item ID, vanilla material ID, and amount;
- cooking duration in ticks, experience, and category.

The input/tool strings are the upstream `RecipeInfo` projection. They are not a
complete ingredient matcher: NBT, ingredient counts, advanced conditions, and
cutting-board output probabilities are not represented by that DTO. The catalog
does not calculate chances, choose outputs, create items, consume inputs, run a
recipe, register a recipe, award experience, or deliver items. `ViewableRecipe`
display examples are not promoted to matching semantics.

## Public calls and guards

The facade surface used is limited to:

```text
FarmersDelightApi.get(): FarmersDelightApi
FarmersDelightApi.apiVersion(): int
FarmersDelightApi.hasFeature(String): boolean
FarmersDelightApi.isAvailable(): boolean
FarmersDelightApi.isContentLoaded(): boolean
FarmersDelightApi.isFolia(): boolean
FarmersDelightRecipes.cookingPotRecipeIds(): List<String>
FarmersDelightRecipes.cuttingBoardRecipeIds(): List<String>
FarmersDelightRecipes.cookingPotRecipe(String): RecipeInfo
FarmersDelightRecipes.cuttingBoardRecipe(String): RecipeInfo
RecipeInfo.id/type/category(): String
RecipeInfo.ingredients/tools(): List<String>
RecipeInfo.container(): ItemStack
RecipeInfo.results(): List<ItemStack>
RecipeInfo.cookTimeTicks(): int
RecipeInfo.experience(): double
FarmersDelightItems.idOf(ItemStack): String
```

CraftEngine's installed public `BukkitCraftEngine.instance()` and `javaPlugin()`
associate its singleton with the registered owner. `isFullyLoaded()` must be true;
`isEnabling()`, `isReloading()`, `isStopping()`, and `isDisabled()` must be false.
The catalog does not call the resource coordinator's acquire/release methods.

Before and after a read, the catalog repeats admission and compares the registered
plugin instances, exact API class ownership, API singleton, and CraftEngine singleton
by object identity. It repeats bounded sorted ID lists to detect membership changes.
Per-family list sizes are capped at 2,048; `status` caps their combined size at 2,048.
Each recipe has at most 128 ingredient/tool/result members. Provider callbacks are
not retried after failure within a query.

These checks do **not** constitute an atomic lease. FD has no public recipe-manager
identity token, generation counter, configuration-loading flag, or read-snapshot
operation on these facades. `isContentLoaded()` only means that some custom content
has loaded; it is not a recipe-publication lock. A recipe can change without its ID
set changing, and a sequence can change away and back between checks. The command
therefore labels results as public metadata, not a stable or execution-ready snapshot.
It does not call `PluginAccess` (internal), `getCookingPotRecipes()`,
`getCuttingBoardRecipes()`, internal publication windows, or reflective private fields.

Because every command acquires the provider again and retains no provider object
between invocations, plugin reload/disable and warmup/reload events require no
background cache invalidation. The public `FarmersDelightWarmupEvent` and
`FarmersDelightReloadEvent` describe completed notifications and carry only a reason;
they do not provide a begin/end lock. Original-player connection, permission, host
enabled state, primary thread, and platform are rechecked before and after provider
work and before every response. Each response also revalidates the exact captured
provider and CraftEngine singletons and their public ready states; a change after
the first line stops the remaining output. This does not establish an atomic
recipe snapshot. The final command-delivery gate validates the provider, checks
the original context, validates the provider again, then checks only the local
invocation, close and invalidation flags. Provider replacement, reentry or close
observed in the last context callback therefore cancels delivery. This remains
a bounded observation rather than an atomic provider or connection lease.
A thread-local invocation guard rejects reentrant commands and
completions, invalidates the outer invocation, and is removed in `finally`.
Direct catalog reentry likewise invalidates its outer read. `close()` permanently
disables the controller.

## Shared culinary source

The same detached reader is now exposed to trusted plugin consumers through
`dev.stargenesis.integrations.CulinaryCatalog`, registered by StarGenesis as a
Bukkit service. This does not add a player command or grant a player permission.
Consumers must authorize their own player-facing requests and document access.
The common contract, DTO budgets, and the separate official Cookery source are
described in [CULINARY_CATALOG.md](CULINARY_CATALOG.md).

The FD source descriptor is exactly:

```text
id: farmersdelight
revision: 624f5f239fdd9a0d9d5a21d5ec6fc9a7af00c492
consistency: OBSERVED_READ
```

Its two groups retain source-native enum tokens:

```text
Group("farmersdelight", "COOKING_POT", "COOKING_POT")
Group("farmersdelight", "CUTTING_BOARD", "CUTTING_BOARD")
```

`summary` reports these groups, `list` returns their bounded sorted IDs, and
`inspect` returns a provider-qualified `Key` plus the following fields. The key
contains recipe identity; no alternate global recipe namespace is invented.

| Field | Detached value |
| --- | --- |
| `ingredients`, `tools` | Ordered upstream descriptive string lists, at most 128 members each and 512 UTF-16 code units per member. |
| `container` | Nullable item map with `id`, vanilla `material`, and integer `amount`. |
| `results` | Ordered list of at most 128 non-null item maps with the same fields. |
| `cookTimeTicks` | Integer from 0 through 1,728,000. |
| `experience` | Finite double from 0 through 1,000,000,000. |
| `category` | Nullable string of at most 256 UTF-16 code units. |

Each item amount is 1–1,000,000 and its ID uses the existing 256-character
recipe/item-ID admission rule. The source retains its 2,048-recipe limit; the
summary also caps the combined family count at 2,048. Common definition copying
adds a total budget of 2,048 value nodes, depth 8, 128 members per map/list,
1,024 UTF-16 code units per string, and 32,768 combined string/key code units.
An upstream-legal DTO can therefore still be rejected when its aggregate copied
metadata exceeds the shared contract's budget.

The shared source reacquires the catalog for each read, repeats provider ready
state and identity checks, and rejects observed direct or shared-service reentry.
`sources()` omits an unavailable optional source; explicit reads do not invent
empty successful snapshots when the provider is unavailable. As with the command,
this is `OBSERVED_READ`: no lease, generation, atomic snapshot guarantee, or
freshness token is supplied. No `ItemStack`, provider, live registry, or lease
object leaves the service. It remains public metadata rather than an ingredient
matcher or authorization to execute a recipe.

## Source and license boundaries

The upstream plugin code declares **AGPL-3.0-only** in `src/main/resources/NOTICE.txt`.
The original mod's MIT assets and the integrated VillagersDelight attribution are
separate notices. StarGenesis's MIT license does not grant rights over copied FD
code or assets. This integration adds original call-site code and does not copy or
shade FD implementation code, redistribute its jar, or install its content pack.
Any later distribution or source integration needs a specific license review.

Relevant exact-source files at the audited revision:

- `src/main/resources/paper-plugin.yml`;
- `src/main/java/com/huidu/farmersdelight/api/FarmersDelightApi.java`;
- `src/main/java/com/huidu/farmersdelight/api/recipe/FarmersDelightRecipes.java`;
- `src/main/java/com/huidu/farmersdelight/api/recipe/RecipeInfo.java`;
- `src/main/java/com/huidu/farmersdelight/api/item/FarmersDelightItems.java`;
- `src/main/java/com/huidu/farmersdelight/api/PluginAccess.java`;
- `src/main/resources/NOTICE.txt` and `LICENSE`.

## Validation status

The 2026-12-06 implementation includes focused command tests covering authorization,
connection replacement, shutdown, output bounds, pagination, malformed arguments,
completion, and repeated provider discovery. Isolated provider/CE class-loader test
fixtures also exercise the actual reflection reader: family listing, detached recipe
metadata, container/output identity-material-count projection, invalid item metadata,
exact API version, public readiness flags, changing recipe identities,
singleton replacement, unregistration, reentrancy, and foreign API ownership.
These are original, minimal test fixtures rather than upstream implementation code.
At authoring handoff, these tests have
not been compiled or run: this subtask was explicitly prohibited from starting a
JVM, Maven, or Python to preserve device memory. An actual provider-loaded Paper
run, binary signature check, and lifecycle acceptance remain pending. Source
inspection is not a substitute for those checks.

The 2026-12-06 shared-service increment adds source discovery, native groups,
nullable detached DTO fields, budgets, provider changes, close, and reentry test
cases. This documentation subtask did not execute Java or activate the service
against an installed FD/CE Paper server; new source and test files are not runtime
acceptance evidence.

The subsequent command-delivery regression source additionally covers provider
revocation, reentry and close during the last context callback. The matching
provider/context/provider/local gate change and these tests remain uncompiled
and unexecuted pending the existing bounded Java admission process.

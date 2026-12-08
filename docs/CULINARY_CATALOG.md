# Shared read-only culinary catalog

The command consumer captures at most six arguments before access callbacks;
commands and completion keep the captured action, source, group, ID, page and
prefix throughout the invocation. Null or oversized arrays follow the existing
invalid-input path. This protects direct controller callers as well as root
command dispatch. See the [request snapshot review](audits/PUBLIC_REQUEST_SNAPSHOTS_20261206.md)
for the regression sources and current verification limits.

`dev.stargenesis.integrations.CulinaryCatalog` is a provider-qualified metadata
contract for trusted plugin consumers. The base Paper plugin registers a
`CulinaryCatalogService` with Bukkit's services manager and routes each explicit
source ID to its own adapter. It does not merge recipe identities, translate
families into a universal matcher, execute recipes, create items, move inventory,
or authorize settlement.

Implementation boundaries:

- Contract and detached records: `stargenesis-integrations/src/main/java/dev/stargenesis/integrations/CulinaryCatalog.java`.
- Router: `stargenesis-paper/src/main/java/dev/stargenesis/paper/integration/CulinaryCatalogService.java`.
- Shared command consumer: `stargenesis-paper/src/main/java/dev/stargenesis/paper/integration/CulinaryCatalogController.java`.
- Official source: `stargenesis-paper/src/main/java/dev/stargenesis/paper/cookery/CookeryCulinaryCatalog.java`.
- FD source: `stargenesis-paper/src/main/java/dev/stargenesis/paper/farmersdelight/FarmersDelightCulinaryCatalog.java`.

## Four read methods

```java
List<Source> sources();
Summary summary(String sourceId);
List<String> list(Group group);
Optional<Definition> inspect(Key key);
```

| Method | Meaning |
| --- | --- |
| `sources()` | Discover admitted optional sources by checking their current summary read boundary. Missing or unsupported providers can be omitted; this is not an installed-plugin list or a promise that a later read will succeed. |
| `summary(sourceId)` | Return one source descriptor and counts for its declared native groups. `total()` sums only those counts. |
| `list(group)` | Return copied, validated recipe IDs for one exact source/appliance/family group. Current source adapters return sorted IDs. |
| `inspect(key)` | Return one copied definition, or `Optional.empty()` when that identity is absent from an admitted read. Provider failure or invalid context is not converted into a successful missing-recipe result. |

Unknown sources, unsupported native groups, invalid IDs, exceeded budgets, and
changed read contexts are rejected. The router verifies returned source and recipe
identities, enforces its list budget and uniqueness, serializes calls, and cancels
an outer call when it observes reentry. Closing it rejects subsequent calls and
invalidates an in-progress call. Source adapters have their own lifecycle guards.

Calls return separately: `sources`, `summary`, `list`, and `inspect` do not share
one lease, generation, or transaction. Reading both providers does not establish a
cross-provider snapshot. Consumers must handle unavailable sources and changed
metadata on each call rather than retrying a failed callback inside one query.

## Sources and consistency

| Source ID | Exact reviewed source revision | Consistency |
| --- | --- | --- |
| `cookery.official` with official `1.3.0` | `648f69025a1defce3d4754917691a565af6c1a67` | `LEASED_GENERATION` |
| `cookery.official` with reviewed `1.4.0` | `a93297f271af3a1acfb28384d2db9a27d8214c06` | `LEASED_GENERATION` |
| `farmersdelight` | `624f5f239fdd9a0d9d5a21d5ec6fc9a7af00c492` | `OBSERVED_READ` |

These revisions identify the reviewed API shape. Exact plugin/API/version checks
admit compatible installed owners; they do not prove an installed JAR's source SHA
or hash. The current adapters require an enabled original StarGenesis instance,
Paper `1.21.11`, and the primary server thread; Folia is not admitted for these
culinary reads.

`cookery.official` targets `KaleidoscopeCookeryPlugin` `1.3.0` or `1.4.0` and
CraftEngine `26.9` or `26.9.1`. It requires the exact twelve- or thirteen-component
FLEX record for the declared version and seven official appliances. The source ID
does not change between versions; `sources()` and `summary()` report the matching
review revision. Each copy uses the installed resource coordinator's real lease,
one `FoodRecipeRegistry.readSnapshot(Supplier)`, and recipe generation checks. The
lease is closed in `finally`; provider identity, readiness, configuration-loading
state, generation, and source ownership are checked around the read and before
return. A bounded entry check rejects any synchronous active frame of the exact
provider-loaded registry class, including callers inside an upstream
`atomicUpdate` or outer `readSnapshot`; a call stack beyond 256 frames also rejects
entry. This prevents uncommitted writer state from passing unchanged-generation
checks. The bridge's own snapshot retains its ordinary lifecycle checks. This
describes the read boundary, not freshness after return or a cross-thread
transaction. It is separate from the SenLuo-fork `stargenesis-cookery` module.

`farmersdelight` targets the exact `Farmersdelight-Plugin-Pro` owner, release
`1.2.11`, public API version `4`, and CraftEngine `26.9.1`. It rechecks public
readiness, plugin/API/CE singleton identities, and bounded sorted ID membership.
FD's public facades expose no recipe generation, manager identity, configuration
writer flag, or snapshot/lease operation. A same-ID definition can change between
checks, including changing away and back. `OBSERVED_READ` explicitly retains that
limitation.

Provider-specific admission, public-call, licensing, and upstream-source details
remain in [COOKERY_UPSTREAM.md](COOKERY_UPSTREAM.md) and
[FARMERSDELIGHT_CATALOG.md](FARMERSDELIGHT_CATALOG.md).

## Native groups and identities

`Source` contains `id`, the exact 40-character lowercase hexadecimal `revision`,
and `consistency`. Source IDs match `[a-z][a-z0-9_.-]{0,63}`. `Group` contains
`sourceId`, `appliance`, and `family`; native tokens match
`[A-Za-z][A-Za-z0-9_.-]{0,63}`. Generic token syntax does not make an unsupported
provider group valid. `Key` adds a nonempty recipe ID of at most 256 characters
matching `[A-Za-z0-9_.:/-]+`; each source can impose a stricter native ID rule.

Official Cookery preserves seven appliance enum names: `POT`, `STEAMER`,
`STOCKPOT`, `SHAWARMA`, `MILLSTONE`, `CHOPPING_BOARD`, and `TEAPOT`. `ACCURATE`
is admitted for each appliance, `FLEX` only for `POT` and `STOCKPOT`, `CHOPPING`
only for `CHOPPING_BOARD`, and family `TEAPOT` only for appliance `TEAPOT`.
These are eleven declared groups. Official recipe IDs must be explicit lowercase
namespaced keys. No fork-only `BAMBOO_TRAY` or family is invented.

FD declares exactly two groups, retaining its native enum tokens in both slots:

```text
Group("farmersdelight", "COOKING_POT", "COOKING_POT")
Group("farmersdelight", "CUTTING_BOARD", "CUTTING_BOARD")
```

The FD command's lowercase argument spelling does not change these API tokens.
FD IDs can retain their admitted bare or namespaced upstream spelling. The same
recipe ID in two groups or sources remains two distinct `Key` values.

## Detached definition fields

`Definition` contains its exact `Key` and an immutable copied `fields` map.
Supported values are `String`, `Integer`, finite `Double`, `Boolean`, null,
string-keyed maps, and lists of those values. Unsupported Java types and non-finite
numbers are rejected. Nullable fields remain null; no empty string, invented
default, or substituted item is used. Declared list order and audited native field
names remain intact. Maps are detached and unmodifiable; consumers must not rely
on map iteration as a universal provider ordering.

Official field sets preserve the source's raw metadata:

In `1.4.0` FLEX, `allowExtraIngredients=false` excludes additional ingredient kinds; it
does not impose exact `perfect` amounts. A null carrier makes no statement about
empty-hand collection. Sugar syrup remains its one registered `STOCKPOT/FLEX`
definition if installed: upstream's five dynamic candied-skewer outputs are not
additional registered definitions, and these fields are not an execution plan.
Restored `1.3.0` has no `allowExtraIngredients` component: its definition omits
that key rather than substituting false or null. Its restored upstream source
also removes the optional fruit-skewer content; recipe visibility is always
determined by the installed registry.

| Family | Fields |
| --- | --- |
| `ACCURATE` | `id`, `input`, `cook`, `results`, `rotations`, `resultCount`, `lore`, `cookingTime`. Each result contains `key` and raw `weight`; `lore` is the bounded native string list. |
| `FLEX` | `id`, `result`, `cook`, `perfect`, `liquids`, nullable `carrier`, `useEquivalentFoods`, `useSeasonings`, `norm`, `totalWeight`, `cookingTime`, `stirFryCount`. Only `1.4.0` additionally includes `allowExtraIngredients`. `perfect` maps native ingredient keys to integer weights. |
| `CHOPPING` | `id`, `input`, `stage`, `values`, `mode`, `results`, `extras`. Result/extra members contain `key`, `count`, and raw `weight`; mode remains `SINGLE`, `SINGLE_EXTRA`, or `MULTI_RANDOM`. |
| `TEAPOT` | `id`, `input`, `fluid`, `ingredientCount`, `result`, `resultCount`, `time`. |

FD fields are `ingredients`, `tools`, nullable `container`, `results`,
`cookTimeTicks`, `experience`, and nullable `category`. Item members contain only
`id`, vanilla `material`, and `amount`. Recipe identity and family are in the key.
Ingredient and tool strings retain the upstream descriptive projection; they do
not contain a full matcher, NBT conditions, ingredient counts, or output chances.

The common service does not normalize ticks or other source-specific time/count
semantics, convert raw weights to probabilities, parse lore or templates, resolve
world state, or manufacture missing ingredient semantics. Official command output
can show a lore-line count while this trusted metadata DTO preserves the bounded
native lore lines. The service has no live `ItemStack`, registry, provider, lease
object, generation token, or freshness handle in its results.

## Budgets

| Boundary | Maximum |
| --- | --- |
| Shared summary | 128 declared groups and 4,096 total recipes; counts are nonnegative and source-qualified. |
| Shared list | 4,096 unique, valid recipe IDs. |
| One definition | 2,048 value nodes including the root counter, depth 8, and 128 members in each map or list. |
| Definition text | 1,024 UTF-16 code units per string; 32,768 combined code units across field keys and string values. |
| Official source | 4,096 recipes; copied collections/maps/results are capped at 128 members. Native chopping model strings are at most 512 code units; lore lines at most 1,024. |
| FD source | 2,048 recipes per family list and 2,048 combined in a summary; ingredients/tools/results at most 128 members each. Ingredient/tool text is at most 512 code units, nullable category at most 256. |

FD copied item amounts are 1–1,000,000, cooking ticks are 0–1,728,000, and
experience is finite and 0–1,000,000,000. Official numeric fields retain their
native minimums and a 1,000,000,000 ceiling; ingredient weights are 1–1,000,000 and
`norm` is finite and 0–1,000,000,000. Shared aggregate budgets also apply after
provider-specific checks: a definition whose individual fields are admissible can
still exceed the total text or node budget and be rejected.

## Trusted consumers and permissions

The service has no `CommandSender` or player parameter. Bukkit service access is a
trusted in-process plugin boundary, not a user authentication mechanism. Each
consumer must enforce its own player permission, original connection/context,
document ownership, and intended read scope before exposing metadata. Command
permissions `stargenesis.cookery` and `stargenesis.farmersdelight` still belong to
their existing player-facing commands; service lookup does not grant them.

Calls must run within the admitted main-thread/platform context. Consumers should
look up the current registered service rather than retaining an installed provider
or assuming data stays fresh. StarGenesis closes its router and source adapters
and unregisters its services on cleanup. No resource lease is transferred to a
consumer and no release protocol is required after receiving a DTO. Metadata alone
never authorizes recipe execution, inventory movement, or a settlement mutation.

## Shared command consumer

The root command now routes `/genesis culinary` to `CulinaryCatalogController`,
which receives the shared catalog service by constructor injection. Its independent
permission is `stargenesis.culinary`, declared with `default: op`; it does not reuse
the provider-specific command permissions. The consumer adds no provider discovery
or reflection and reads only the shared contract's detached results.

| Command after `/genesis culinary` | Read result |
| --- | --- |
| `sources` | Admitted source IDs, reviewed revisions, and consistency labels. |
| `groups <source> [page]` | Native appliance/family groups and their counts from one source summary. |
| `list <source> <appliance> <family> [page]` | Recipe IDs for one exact provider-qualified native group. |
| `inspect <source> <appliance> <family> <id> [page]` | One detached definition's top-level fields, or an admitted absent-recipe result. |

Pages default to 1 and contain at most 16 entries, in addition to the command's
header. `groups` and `inspect` admit page numbers 1–8; `list` admits 1–256, matching
the shared group/member and recipe budgets. `inspect` paginates top-level field
entries rather than recursively expanding nested values. All displayed lines pass
through the common 512-code-point plain-text boundary. Authorization, original
player connection, region ownership, host lifecycle, and invocation state are
checked around catalog reads and each delivery; a failed delivery stops the
remaining response.

Completion offers only the fixed action tokens `sources`, `groups`, `list`, and
`inspect`, plus fixed source tokens `cookery.official` and `farmersdelight` in the
source position. It does not query the catalog, discover providers, or complete
native groups, recipe IDs, or pages. These source suggestions are not an assertion
that a provider is currently admitted. The consumer displays detached metadata and
does not simulate a freshness token, retain a lease, or promise that a definition
remains current after its service call returns.

## Development and verification status

The 2026-12-06 increment adds the shared contract, detached copy budgets, source
adapters, service registration/cleanup, the wired shared command consumer, and
focused source/router/consumer test cases. The consumer and its root routing,
permission, bounded output, and static completion are implemented in source; this
does not establish compilation, command execution, or end-to-end acceptance. The
official reader's bounded registry-entry guard is now implemented in source, with
seven additional focused test cases for nested upstream transactions and
snapshots, rollback, exact class identity, stack depth, and caught recursive
rejection. The guard and these tests await Java compilation and execution. Do not
treat the hardening as verified until its exact focused tests and build results
are recorded.

This documentation task did not start Java, Maven, or a provider-loaded server.
The new service has not been activated or accepted against actual installed
upstream and CE JARs in a Paper server. Source inspection and minimal API-shaped
fixtures do not prove installed binary signatures, real resource reload behavior,
or end-to-end consumer acceptance. Record exact JAR hashes and bounded validation
results separately before promoting this catalog as runtime-accepted functionality.

# Official Kaleidoscope Cookery catalog

The public controller captures a bounded copy of at most four arguments before
calling host, permission, provider or registry callbacks. Commands and completion
read that copy throughout the invocation. Null or oversized arrays retain their
existing invalid-input behavior; callbacks cannot change the selected appliance,
family, recipe ID, page or completion prefix. The regression sources and current
verification limits are recorded in the [request snapshot review](audits/PUBLIC_REQUEST_SNAPSHOTS_20261206.md).

The base Paper plugin supplies a read-only, optional catalog for the official
`Nicoppara/KaleidoscopeCookery_Plugin` API. The current reviewed `main` is
`648f69025a1defce3d4754917691a565af6c1a67`, version `1.3.0`; the previously
reviewed `a93297f271af3a1acfb28384d2db9a27d8214c06`, version `1.4.0`, remains
supported separately. The plugin name is `KaleidoscopeCookeryPlugin`.
It requires CraftEngine `26.9` or
`26.9.1`, Paper `1.21.11`, and the primary server thread. Folia is refused before
provider discovery. Source/API review does not establish runtime acceptance for
either CraftEngine version.

This catalog is separate from the `stargenesis-cookery` module, which targets the
SenLuo fork. The official revision has seven appliances but only four recipe
families: `ACCURATE`, `FLEX`, `CHOPPING`, and `TEAPOT`. It has no `BAMBOO_TRAY`
appliance or fork-only recipe family. Do not use the fork's compatibility evidence
as proof for this adapter.

On 2026-12-06 at 14:36:55 +08:00, upstream explicitly restored `1.3.0` on `main`.
The adapter admits its twelve-component FLEX record and the previously reviewed
thirteen-component `1.4.0` record under their respective version labels. Both
require the exact seven official appliance enum values; the seven-family SenLuo
fork remains under its separate pin and is not admitted by this catalog. A
version/record-shape mismatch is rejected before registry or lease access. The
shared source descriptor reports the revision for the admitted version, while
the capability registry's review revision identifies current `main`. Neither
descriptor authenticates an installed JAR's origin. See the
[restoration review](audits/COOKERY_RESTORE_130_20261206.md).

## Commands

Permission: `stargenesis.cookery`.

| Command after `/genesis cookery` | Read result |
| --- | --- |
| `status` | Total and per-appliance recipe counts |
| `list <appliance> <family> [page]` | Sorted recipe IDs, eight per page |
| `inspect <appliance> <family> <namespace:id>` | Copied public recipe-definition metadata |
| `groups` | Equivalent-food and seasoning tags in declared order |
| `allowed <appliance> <namespace:id>` | The public appliance-food allow predicate |
| `heat <namespace:id>` | A configured heat-source rule, without reading a world block |

Appliances are `POT`, `STEAMER`, `STOCKPOT`, `SHAWARMA`, `MILLSTONE`,
`CHOPPING_BOARD`, and `TEAPOT`. `FLEX` is accepted for `POT` and `STOCKPOT`;
`CHOPPING` only for `CHOPPING_BOARD`; the `TEAPOT` family only for `TEAPOT`.
Names are case-insensitive; IDs must be explicit lowercase namespaced keys.

Inspect copies inputs, outputs with raw weights, processing counts/times,
appliance identity, and family-specific ingredient, liquid, carrier, chopping,
and tea fields. Accurate recipe lore is represented only by its bounded line
count. Metadata is displayed as plain text; no lore/template/JSON parsing or
item creation occurs. Weights retain upstream meaning: chopping modes can use
percentages or relative weights, so the adapter does not invent probabilities.

For `1.4.0`, FLEX includes the upstream `allowExtraIngredients` boolean in both
command output and shared definitions. For restored `1.3.0`, the accessor and
field are absent: the adapter neither calls it nor invents a boolean default.
For `1.4.0`, false excludes additional ingredient kinds; it does not
require amounts to equal the `perfect` weights. Nullable `carrier` is copied as
null and printed as `carrier=null`, without asserting that empty-hand collection
is allowed.

The reviewed `1.4.0` update supplies an optional `fruit_skewers.yml` content file with a
`STOCKPOT/FLEX` sugar-syrup recipe. It appears only if that file is installed and
registered; the adapter does not hard-code a new recipe count. The registered
`result=sugar_syrup` and original carrier remain metadata. Upstream stockpot code
uses raw skewers to select five corresponding candied outputs; those outputs are
not five separately registered Cookery recipes. Raw-skewer shaped recipes belong
to CraftEngine's workbench and do not add a Cookery family. This catalog does not
turn these definitions into a complete execution or collection plan. The current
`1.3.0` restoration removes that upstream content; this adapter does not reinstall
it or assume the installed registry contains it.

`HeatSourceRegistry.rule(Key)` is public but marked `@ApiStatus.Internal` by the
upstream revision. It is therefore explicitly tied to the audited version and
source commit. A missing rule means upstream built-in heat detection, not a cold
block. A null rule property means an always-hot configured rule; other rules
report the boolean property and expected value. The command never resolves an
item, loads a chunk, reads a block, or declares that an actual block is hot.

## Read boundary

Only public provider-loaded classes and exact reflected signatures are used;
the base module has no compile-time Cookery/CraftEngine imports. The installed
plugin, API singleton, registry, appliance-food registry, groups, heat registry,
CraftEngine root, and resource coordinator are captured and rechecked. The
CraftEngine root must belong to the installed engine plugin and be fully loaded,
with enabling/reloading/stopping/disabled flags clear. Configuration loading or
an active configuration writer rejects a read.

Each query acquires the real `ResourceOperationCoordinator.Lease`, invokes one
`FoodRecipeRegistry.readSnapshot(Supplier)`, and checks the registry generation
before and after the operation and before delivery. The captured lease is closed in `finally`, even
if permission, player connection, region ownership, plugin identity, or host
lifecycle changes. Delayed or repeated supplier calls are rejected. A repeated
call permanently invalidates that snapshot, even when the provider catches the
callback exception and returns the first result. A nested
command or completion invalidates the outer invocation across all senders.

Discovery checks entry after resolving the exact provider-loaded
`FoodRecipeRegistry` class and before reading provider singletons. Every metadata
operation checks entry again before acquiring its lease or entering its own
snapshot. The check uses `StackWalker` with `RETAIN_CLASS_REFERENCE`: any active
frame declared by that exact registry class rejects the synchronous call. The
walk has a 256-frame budget; an incomplete walk also rejects the call. A same-named
class from another loader is not treated as the installed registry.

This prevents callers inside an upstream `atomicUpdate` or an outer
`readSnapshot` from supplying a writer or reader state to the catalog. Upstream
prefers its thread-local writer state, including edits that may later roll back
without publishing or advancing generation, so generation checks alone cannot
admit these nested entries. The entry guard does not run inside ordinary
`requireCurrent` checks: the bridge's own admitted snapshot remains readable.
It is a synchronous call-stack boundary, not a cross-thread transaction guarantee.

Recipe counts are bounded to 4,096 before provider list allocation. Collections,
ingredient maps, tag lists, lore, and recipe result entries have bounded copies;
nested metadata collections are limited to 128 members. IDs are unique where
the source defines identity sets. Recipe IDs are sorted; tag order is preserved.
Output uses the common 512-code-point plain-text boundary. Authorization and
connection identities are rechecked before each delivery.

The final delivery and dynamic-completion gate checks permission first, then runs
provider validation, a connection/context check, final provider validation, and a
local invocation check in that order. The final provider pass uses only local
access checks around its reflected reads; it does not call permission, player,
host, or server context callbacks again. After its last plugin check, the bridge
rechecks resource singleton identities, readiness/loading/writer flags, and the
completed recipe generation. The final local check admits only a still-active,
non-invalidated invocation. This rejects changes observed in the final permission
or context callbacks without adding another context callback after the final
provider pass. It remains a bounded synchronous guard, not an atomic transaction
over arbitrary third-party lifecycle or connection callbacks.

The heat registry has a separate concurrent rule map and does not promise to
advance recipe generation when changed. The adapter reads the copied rule twice
and rejects observed disagreement; this does not turn upstream heat metadata
into a transactional recipe snapshot. Likewise, `allowed` reports the public
metadata predicate, not a simulated cooking result.

## Verification scope

`CookeryUpstreamControllerTest` uses isolated provider/engine class loaders and
minimal API-shaped fixtures. It covers all four families, declared groups,
allowed/heat semantics, exact versions and class identities, lifecycle checks,
real lease acquisition/release in the fixture, generation changes, budgets,
provider failure, cross-sender reentry, revocation, close, and bounded completion.
The entry-guard regressions cover temporary atomic-update edits followed by
rollback, outer snapshots, every metadata entry point, exact registry class
identity, excessive stack depth, and a caught recursive read inside a provider
atomic update. The fixture models pending-writer preference and exception rollback;
these additional tests and the guard are source changes awaiting Java validation.
Restoration regressions cover all four families using a real twelve-component
record fixture, its source descriptor and absent extra-ingredient field,
version/shape mismatches in both directions, and version-label changes during a
snapshot. The existing thirteen-component fixture remains the `1.4.0` contract.
Additional source regressions cover a provider swallowing a repeated snapshot
callback exception: command and shared reads still reject that invocation,
release the lease, and allow a later independent read. These changes have not
been compiled or executed.
The final-gate regressions also exercise changes in the last context or plugin
checks; the provider/context/provider/local ordering and resource tail recheck
remain uncompiled and unexecuted source changes pending bounded Java validation.
The shared CE root fixture lives with the Farmer's Delight fixtures; the CE core
coordinator and key fixtures live with the Cookery tests.

These fixtures verify the adapter's behavior against the copied API shape. They
are not the upstream plugin, an actual CraftEngine resource workflow, or a
Paper-server acceptance run. Compilation, unit-test results, and live upstream
acceptance must be recorded separately with exact artifact hashes. No provider
or world mutations are part of these commands.

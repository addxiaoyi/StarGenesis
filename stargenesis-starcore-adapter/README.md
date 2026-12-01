# StarCore settlement adapter

This optional Paper plugin connects StarGenesis settlement sagas to StarCore's native national resource authority. StarCore owns nation permissions, stockpiles, atomic transfers and durable terminal receipts. The bridge translates requests and receipt lookups through `NationResourceSettlementGateway`.

The current StarCore dependency supports Paper. Extending this adapter's deployment scope to Folia requires the native dependency to complete its Folia compatibility work first.

## Build and installation

The default StarGenesis reactor retains its five modules. Enable the `starcore-adapter` Maven profile to include this module, with the current native transfer API available as `dev.starcore:starcore:1.0.0`:

```sh
sh mvnw -Pstarcore-adapter -Dmaven.test.skip=true package
```

Deploy the adapter JAR alongside StarGenesis and the supported StarCore 1.0.0 build containing `NationResourceTransferService`. Both plugin dependencies are required. All Maven dependencies use `provided` scope; the adapter JAR contains only the bridge implementation and its configuration.

## Configuration

The adapter starts with an empty `authority-domain-id`, reads and logs the current StarCore resource authority ID, and keeps its extension services unregistered. Set the pin to that exact existing ledger authority ID. Select the permitted resource types explicitly:

```yaml
authority-domain-id: '<existing StarCore resource authority ID>'
allowed-resources:
  - mineral
  - agricultural
  - energy
  - luxury
  - industrial
  - chemical
  - strategic
```

StarCore independently defaults real transfers to disabled. Configure its existing resource authority before enabling execution:

```yaml
resource-transfers:
  enabled: true
  server-id: 'resource-authority'
  authority-server: 'resource-authority'
```

The native service enforces this fixed execution owner during the actual transfer. It authorizes the saved initiator for the source nation's `RESOURCE_TRADE_MANAGE` permission under the existing political owner and national rank rules. StarGenesis command permission controls the command entry point; StarCore retains the national authorization decision. Compensation references the successful original APPLY decision and follows the native service's exact reversal and original-authorization rules.

StarGenesis continues to default real settlement and extension discovery to disabled. Set `integrations.extensions.enabled: true` and configure its existing `integrations.extensions.providers` grants separately for observation and execution. Both entries use plugin `StarGenesisStarCoreAdapter`, the deployed adapter version and the administrator's existing artifact pin:

| Extension ID | Capability |
| --- | --- |
| `extension.starcore-nation-resource.observe` | `settlement.observe` |
| `extension.starcore-nation-resource.execute` | `settlement.execute` |

Each service advertises only its own capability, so the observer grant can be enabled independently. For execution, set `integrations.allow-real-settlement: true`, `integrations.settlement-authority-server: 'resource-authority'` and `protocol-relay.server-id: 'resource-authority'` on the designated StarGenesis authority. Keep other servers' execution disabled. Existing settlement command permissions continue to apply.

## Runtime binding and requests

Adapter verification checks the current enabled bridge and StarCore plugin instances, the supported StarCore version, the registered typed native service instance and the configured authority ID. Its API/platform verification flags cover these current runtime binding checks.

Identity-aware execution and observation require the saga's saved initiator UUID. Legacy entry points require the identity-aware path. APPLY sends an empty original transaction ID. COMPENSATE maps the saga's compensation step to the original `:apply:<index>` key. Later compensation attempts append `:<attempt>` to their own key, while continuing to reference that same original APPLY. The native service checks the original receipt and exact reversed terms, and permits one successful compensation per original transfer. Each compensation ID retains its own terminal decision.

After resolving a rejected compensation's business cause, inspect its current revision, run `settlement reconcile` with the observation extension, then use `settlement advance` with the execution extension. A proven `NOT_APPLIED` saves the next compensation attempt before execution can resume. `UNKNOWN` retains the original attempt for further observation. This preserves terminal native decisions while allowing recovery after resources become available again.

The gateway validates every plan's static terms before its first checkpoint and before `PREPARED` starts execution: canonical nation UUIDs, different parsed nations and the configured resource allowlist. Input errors preserve the prepared plan's cancellation path. Current nation permissions, availability and balances are evaluated by the native atomic operation.

Receipt lookup is read-only. An applied native receipt is translated with its initiator, direction and complete transfer terms; the shared gateway compares those terms to the expected saga step. The native API's authoritative absent or rejected decisions produce `NOT_APPLIED`; service or authority failures propagate as unavailable observations. Retries use the original native transaction ID and request.

For SQL storage, the native state read first synchronizes on the existing revision row, waiting for an earlier uncertain commit to finish while retaining the original business values and revision. A synchronization failure propagates as an unavailable observation. This behavior uses the initialized resource authority and fixed single-writer deployment described above.

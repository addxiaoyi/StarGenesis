# Integration Extension SDK

StarGenesis integration providers are ordinary Bukkit plugins. They register an `IntegrationExtension` service from `stargenesis-integrations` during their `onEnable`; StarGenesis does not load extension JARs or execute package contents itself. The current service contract is `IntegrationExtension.API_VERSION = 1`.

An administrator must enable `integrations.extensions.enabled` and add an exact provider grant to `plugins/StarGenesis/config.yml`. Each grant binds an `extension.*` ID to one plugin name, exact plugin version, SHA-256 of its JAR, and up to 64 capability names. The provider's service implementation must be packaged in that same JAR. `CapabilityRegistry` rejects the entire verification result if the provider claims any capability absent from the grant (`UNDECLARED_CAPABILITY_REJECTED`); even an otherwise allowed capability stays inactive in that result.

```yaml
integrations:
  extensions:
    enabled: true
    providers:
      - id: extension.example
        plugin: ExampleAdapter
        version: 1.2.3
        sha256: 64-lowercase-hex-characters-from-the-installed-jar
        capabilities:
          - items.read
```

Replace the sample digest with the exact installed artifact digest. For example, administrators can calculate it on Windows with `Get-FileHash plugins/ExampleAdapter.jar -Algorithm SHA256`. Add a grant only after reviewing the provider artifact and requested capabilities. Restart the server after changing the grant.

Provider plugins should declare `depend: [StarGenesis]` so the SDK interface is available from the StarGenesis plugin class loader. Compile against the matching `StarGenesis-Integrations-SDK.jar` release asset and Paper API with provided scope. Register the service from the provider's `onEnable`, with the provider plugin as owner and a stable `extension.*` ID.

```java
getServer().getServicesManager().register(
        IntegrationExtension.class,
        new ExampleIntegrationExtension(),
        this,
        ServicePriority.Normal
);
```

StarGenesis discovers a provider after its enable event, validates its grant, and refreshes `/genesis debug capabilities`. Service registrations may also be added, replaced or removed while the provider is enabled. Runtime service events are coalesced on the next global scheduler tick. Removing the selected service, introducing a second matching service, or exceeding the 128-service discovery limit withdraws its adapter and capabilities. Replacing it with one uniquely matching service creates a new adapter after closing the previous one. Every refresh repeats the artifact, version, API and ID checks. Disabling the provider also unregisters its adapter and calls `close`; a cleanup exception is logged and does not preserve the old capability or cause the same adapter to close twice. `IntegrationAdapter.verify` must be bounded, read-only and idempotent, and `close` must release provider resources.

For modern Paper/Folia artifacts, compile against Mojang-mapped API names and include `paperweight-mappings-namespace: mojang` in the JAR manifest, as the example fixture does. The grant is compared with the provider's actual loaded code-source JAR. A server-remapped artifact may have different bytes from the originally installed JAR; a mismatching digest is rejected.

`scripts/extension_provider_smoke.mjs` builds `scripts/fixtures/extension-provider/` as a separate plugin against the public SDK. It exercises disabled extensions; mismatched hashes, versions, API and IDs; duplicate services; exceptions; capability overclaims; and dynamic registration, withdrawal, replacement and restart. This synthetic diagnostic provider is not independent publisher attestation. Runtime evidence must identify the exact tested plugin and provider hashes.

The [2026-11-25 SDK runtime evidence](evidence/p10/extension-lifecycle-20261125.json) records 117 passing checks on each of Paper 1.21.11-132 and Folia 1.21.11-14, across 17 server lifecycles per engine. Both use frozen plugin `ac0058c845c2c9531a94062abc8422fa269d4dd035a9d370f2eb4136f725a974`; all owned JVMs exited normally. The optional recovery facet added afterward has its own artifact-specific evidence in the transaction documentation.

The [2026-11-27 current-candidate service evidence](evidence/p11/candidate-services-20261127.json) repeats all 117 SDK checks and 17 normal lifecycles on each server with frozen plugin `c5c6a02af6820af44e655241350907ba805bdcca1dc4990e18ab53f929682cc9`. All 29 classes in the Java 21 integration SDK are byte-identical to the plugin. An independent log review reconstructs 34 cases, 62 counter observations and 64 capability observations; each server records 17 adapter creations, 16 verifications and 16 closes. The construction-failure case creates no closeable adapter. These remain trusted synthetic providers, with real settlement disabled and all owned servers exited; no production code changed.

An optional `SettlementRecoveryExtension` can expose a read-only `SettlementObserver` through the same service registration. It requires an explicit `settlement.observe` grant and a currently verified capability, plus an exact provider ID matching the persisted saga. The operator supplies the saga's expected revision. The host performs journal I/O on one bounded storage worker; selection, every identity check and the receipt query run on the global scheduler. Withdrawal, replacement or permission loss before commit admission prevents an update. After admission the worker preserves decision-before-cursor ordering, including during shutdown. Provider callbacks must return promptly: the five-second dispatch timeout discards late results but cannot preempt running provider code. Shutdown explicitly reports a worker or callback whose exit is unconfirmed. This facet has no transfer/compensation methods and the SDK contract is unchanged. See [TRANSACTION_SAGAS.md](TRANSACTION_SAGAS.md) for commands, audit semantics and thread requirements. The independent synthetic fixture and runtime harness are `scripts/fixtures/settlement-observer/` and `scripts/settlement_recovery_smoke.mjs`.

## Settlement execution

`SettlementExecutionExtension` exposes a `SettlementExecutionGateway` under the explicit `settlement.execute` grant. The execution gateway implements identity-aware observation, transfer and compensation using the saved plan initiator. Its provider performs business authorization and persists the complete request-bound receipt with the atomic effect. Read-only reconciliation independently uses a `settlement.observe` grant. The optional [StarCore adapter](../stargenesis-starcore-adapter/README.md) registers these capabilities as separate services against the native resource authority.

Compensation keys identify a persisted attempt. Attempt zero keeps the original per-step key; after an explicit reconciliation proves that attempt `NOT_APPLIED`, a later attempt appends `:<attempt>` to the same step key. Providers treat each key as opaque and retain its terminal decision. Normal retries and uncertain results use the saved attempt key. `SettlementCheckpoint` adds `compensationAttempt` while retaining its five-argument constructor with attempt zero; custom checkpoint persistence includes the new component to preserve restart behavior. The native StarCore bridge maps every attempt to the same original APPLY, whose refund authorization permits one successful compensation.

Providers with static account or asset restrictions override `SettlementGateway.validatePlan(SettlementPlan)`. This pure hook checks the entire immutable plan and reports invalid terms with `IllegalArgumentException`; current business authority and ledger state remain part of the actual atomic operation. The coordinator calls it before a plan's first save and before `PREPARED` enters `APPLYING`. Existing identical-plan retries retain their persisted result. The default accepts the existing generic plan contract. Host execution wrappers run validation on the global scheduler with the current session, switch, authority and service checks; validation is followed by the existing commit admission.

The JAR digest and version pin control whether StarGenesis will call the provider adapter. They do not sandbox code. Bukkit has already loaded and enabled the provider plugin, which runs with the server's process privileges. Providers must be installed and reviewed as trusted server code. Real settlement remains separately disabled by default.

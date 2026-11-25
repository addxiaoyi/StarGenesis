# Release Process

The release workflow runs when a GitHub Release is published. Its tag must be `v<version>` and exactly match the root Maven project version. Snapshot versions are rejected.

The workflow runs `clean verify` on Java 21 and Java 25, checks module boundaries, then builds the Java 21 plugin and aggregate CycloneDX SBOM. It also runs the Node signing-tool, real mTLS organization signer and Java interoperability tests against each packaged JAR. It publishes `StarGenesis.jar`, `StarGenesis-Integrations-SDK.jar`, `design_exchange.mjs`, `arena_review_sign.mjs`, `organization_signer.mjs`, `organization_signer.example.json`, `DESIGN_EXCHANGE.md`, `EXTENSION_SDK.md`, `ORGANIZATION_SIGNER.md`, `TRANSACTION_SAGAS.md`, `bom.json`, `bom.xml` and `SHA256SUMS.txt` to the release. GitHub Artifact Attestations bind each asset digest to the workflow identity and source revision.

Verify an asset checksum with `sha256sum -c SHA256SUMS.txt`. Verify its provenance from a checkout with GitHub CLI using `gh attestation verify StarGenesis.jar --repo addxiaoyi/StarGenesis`.

This workflow has not yet run against a non-SNAPSHOT project version or a published GitHub Release.

The reviewer signer imports the adjacent `design_exchange.mjs` key-file helper. Distribute both scripts together; the Node recovery test also executes them from a copied release-style directory.

The organization signer imports both signing scripts; distribute all three together. Its example configuration contains explicit placeholders and does not start until privately provisioned. Keys, certificates, audit receipts and secret environment values are never release assets. See [ORGANIZATION_SIGNER.md](ORGANIZATION_SIGNER.md) for provisioning, scope revocation, backup verification and stale-lock recovery.

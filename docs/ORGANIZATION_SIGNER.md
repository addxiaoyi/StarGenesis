# Organization signing service

`scripts/organization_signer.mjs` holds organization author and reviewer keys outside Minecraft. It accepts TLS 1.3 connections with client certificates, grants each exact certificate fingerprint specific UUIDs, roles, design namespaces and kinds, validates the complete design using the packaged Java validator, and commits an audit receipt before returning a signature. It runs as a separate Node 22 process; it is not enabled by installing the plugin.

The service produces the existing `.sgdesign` artifacts and P7 review signatures. Minecraft administrators still pin the author/reviewer public keys, and imported arena rules still pass the existing review and publication checks. A TLS client certificate identifies an authorized operator or automation account; it does not independently verify a human identity. Keep author and reviewer keys separate. Self-approval is rejected by author UUID.

## Provisioning

Use an organization-controlled account and a private directory outside the server/plugins tree. Restrict the directory to its owner (`0700`) and the configuration and private keys to `0600` on POSIX. On Windows, set equivalent ACLs. Final file symlinks are rejected on POSIX. Parent directories and the service account remain part of the trust boundary.

Configuration, keys, certificates, validator JARs, receipts and lock records must be regular files. On POSIX, reads open without waiting for a named-pipe writer, then inspect the opened file type before reading. A named pipe is rejected; it cannot block startup, replay or shutdown while waiting for a writer. This does not impose a general deadline on slow disks or network filesystems.

1. Generate distinct author and reviewer Ed25519 keys using the encrypted PKCS#8 workflow in [DESIGN_EXCHANGE.md](DESIGN_EXCHANGE.md). The service requires encrypted PKCS#8 for every signing and TLS private key. Supply passphrases through the named environment variables or the process supervisor's secret mechanism; do not put passphrases in configuration files or command arguments.
2. Obtain a server certificate with the service's DNS name/IP in its SAN and `serverAuth` usage, and a separate `clientAuth` certificate for each caller from the configured client CA. Store the certificate chain and the client CA's public certificate in the private directory. Provisioning your organizational CA and verifying operators are administrative steps; the service creates neither identities nor certificates.
3. Copy [organization_signer.example.json](../scripts/organization_signer.example.json) to a private configuration file, replace the example UUIDs and every `REPLACE_...` value, and set the Java 21/25 executable and packaged plugin JAR paths. Relative paths resolve against the configuration file. The listener uses an explicit IP; the example binds only `127.0.0.1`.
4. Set signing fingerprints to SHA-256 of the Ed25519 SPKI DER public keys (`keyFingerprint` from the offline key tool). Set each client fingerprint to SHA-256 of its complete certificate DER, not its public key or display name. For example, `openssl x509 -in client.crt -outform DER | openssl dgst -sha256`. Pin the JAR's independently checked SHA-256; both startup and every new validation check the pin. Keep the Java executable and JAR directory writable only by the operator. The pin is a consistency check, not protection against an operator replacing executable files.
5. Start `node scripts/organization_signer.mjs --config /private/path/config.json`. Startup prints only the listen address, configuration digest, receipt count and chain head. Keep `organization_signer.mjs`, `design_exchange.mjs` and `arena_review_sign.mjs` adjacent when using release assets. The example configuration deliberately cannot start before its placeholders are replaced.

The service loads configuration once. Change grants, client certificates, keys or CA trust by stopping it, editing the private configuration, then restarting. An old certificate loses access when its fingerprint is removed even if its CA still trusts it. Shrinking namespace/kind grants also restricts replay of previously signed requests. Key rotation changes the required signing pin; requests carrying the previous pin fail with `SIGNING_KEY_CHANGED`. Existing receipts retain their original public keys for verification. Update Minecraft's pinned public keys through its existing admin workflow.

## Requests

All routes require a CA-valid client certificate whose SHA-256 appears in configuration. `GET /v1/keys` returns only that client's granted signing identities, public keys and fingerprints, plus the loaded configuration digest. It never returns private keys. Check fingerprints against your independently provisioned records.

`POST /v1/sign/design` expects `Content-Type: application/json` and this exact shape:

```json
{
  "requestId": "a8a18f3b-849d-46d4-9742-9b1e3f3c6c13",
  "subject": "00000000-0000-0000-0000-000000000001",
  "expectedFingerprint": "<64 lowercase hex characters from the author trust record>",
  "documentBase64": "<canonical Base64 of the complete sealed design JSON>"
}
```

Create a fresh request UUID once for a new operation and persist the request before sending. On timeouts, disconnects or retriable storage errors, resend the identical request with the same ID. ID reuse with different input is rejected. IDs are scoped to the exact client certificate; migrating a client certificate starts a new request-ID scope. The document must already have a valid hash; use `design_exchange.mjs seal` when preparing a modified design. Its author UUID must equal `subject`.

For a request file, a TLS client can use:

```sh
curl --fail-with-body --cacert server-ca.crt --cert client.crt --key client-private.pem \
  --header 'Content-Type: application/json' --data-binary @request.json \
  https://signer.example.org:8443/v1/sign/design --output response.json
```

Replace the hostname with the name in the server certificate. Check the command's success before consuming the response; do not disable certificate or hostname verification. The client private key belongs to its caller, not the signing service.

A successful response contains `sequence`, `previous`, `client`, `requestId`, `requestHash`, `signedAt`, `configurationSha256`, `result` and `receiptSha256`. `result` contains the signing role/UUID, public key, fingerprint, design kind/ID/hash and `artifactBase64`. Decode the artifact only after a successful response, then verify it using the offline Java-backed tool with the independently established author/fingerprint:

```sh
python3 - <<'PY'
import base64, json
from pathlib import Path
reply = json.loads(Path('response.json').read_text())
with open('signed.sgdesign', 'xb') as artifact:
    artifact.write(base64.b64decode(reply['result']['artifactBase64'], validate=True))
PY
node scripts/design_exchange.mjs verify --java /absolute/path/to/java \
  --validator-jar /absolute/path/to/StarGenesis.jar --input signed.sgdesign \
  --author <author-uuid> --fingerprint <independently-pinned-fingerprint>
```

`POST /v1/sign/review` uses the same request fields, with the reviewer UUID/pin, the complete candidate document, `decision` (`approve` or `reject`) and optional `reason`. Reviews require `ARENA_RULESET`; approval requires an empty reason. Rejection uses the existing 240 UTF-16-unit printable reason limit. The response has `signatureBase64`, `decision` and `reason` instead of an artifact. Verify the exact hash, reviewer, decision, Unicode reason and fingerprint with `arena_review_sign.mjs verify`, then use the existing in-game approve/reject command. Signing a review does not publish a rule or bypass reviewer permissions.

## Audit and recovery

The service serializes signing operations and exclusively creates `.signer.lock` in the audit directory. A second instance fails to start. Each complete receipt is file-synced and published without overwriting an existing path. POSIX also syncs the containing directory before replying. A failure after file publication still returns no signature; retry syncs and returns the already recorded result. Windows has file sync and atomic publication but no directory-sync guarantee through Node. Real machine power-loss acceptance remains pending on both platforms.

The running ledger pins the audit directory's device and inode and checks its type, identity and private POSIX permissions before access, writes and directory synchronization. Moving that directory and substituting another directory is rejected even if all receipt and lock bytes were copied. Restore the original directory at its configured path to resume the process; a planned move to a new directory requires stopping, checking the complete backup against the external anchor and restarting. Missing or invalid directories are never recreated by a running ledger.

The service also requires the exact lock bytes it created before replay or new validation and again after Java validation before committing. Missing, unreadable, linked or changed locks withhold signing while key discovery remains available. Restoring the original owned lock permits exact retry. Lock release checks the same directory identity and owned bytes before deletion. These checks detect observed path/ownership changes; ancestor directories and the service account remain trusted, and the pathname-based operations do not provide general isolation from hostile concurrent filesystem replacements.

Receipts contain the client's certificate fingerprint, request digest, loaded configuration digest and signed result. Their checksum is SHA-256 of compact UTF-8 JSON with recursively sorted object keys and ordered arrays. `previous` links each checksum to the preceding one, starting from 64 zeroes. Startup checks every receipt's checksum, identity, signature and contiguous chain before listening. It verifies one complete receipt at a time and retains only its identity, sequence, predecessor, request digest and checksum in memory; signed artifact bodies remain in the immutable files. The complete index becomes visible only after verification succeeds. Receipts cannot be individually pruned or evicted: reaching the configured capacity rejects new operations while retaining permitted retries. Raising capacity requires a controlled restart, up to the hard maximum of 4,096; do not create a fresh empty ledger to evade deduplication.

Retries read and verify the original receipt again and require its checksum to match the loaded index. A missing, unreadable, linked, directory-shaped, damaged or changed receipt returns `SIGNING_UNAVAILABLE` without a signed result or a replacement receipt. Even a changed receipt with a recomputed valid outer checksum is rejected against that index. Restoring the original file permits the same request to return its exact original response, including timestamp and receipt checksum. Request-ID conflicts and full-ledger deduplication still apply.

Reload after a failed commit must preserve every receipt already indexed by the running process. An empty ledger, shorter prefix or otherwise valid rewritten chain cannot replace that index. The service keeps the original index and head, and signing requests return `SIGNING_UNAVAILABLE` until the known receipts are restored. Repairing directory write permissions alone does not release a missing request identity. An unchanged chain or valid extension is accepted, including a new receipt published before directory synchronization failed; retries synchronize and return that original result.

The checksum chain detects corruption and missing interior records. It is not an authenticated append-only store against the service account or an operator who can rewrite files. The running process's index protects its own reloads; detecting tail truncation or rollback across a fresh process requires independently retaining the latest response's `receiptSha256` and `sequence` outside that directory. Preserve the corresponding private configuration versions for authorization review; their digests are recorded in receipts.

Set the optional `audit.anchor` in the independently controlled service configuration to enforce that retained checkpoint at every startup and ledger reload:

```json
{
  "directory": "audit",
  "maxRecords": 4096,
  "anchor": {
    "sequence": 42,
    "receiptSha256": "<independently-retained receiptSha256 at sequence 42>"
  }
}
```

Replace the digest placeholder with exactly 64 lowercase hexadecimal characters. Before listening or creating its lock, the service verifies the complete ledger and requires that checksum at the specified sequence. It rejects empty or truncated backups, a different valid chain, and a checksum associated with the wrong sequence. A nonempty anchor never initializes a missing audit directory. Rejection leaves existing receipts unchanged; restore the complete intended ledger and retry startup. The check runs again after acquiring the exclusive lock and during recovery reloads.

The anchor pins a minimum prefix: a valid extension can start and append without editing configuration for each signature. It cannot detect rollback of receipts newer than the pinned sequence across a restart. Retain newer responses independently and advance the configured anchor to the latest independently verified receipt during controlled restarts. Never obtain the expected value from the backup being checked, or roll back the configuration alongside the ledger. The service does not automatically update the anchor or provide remote audit custody. Removing the optional field retains legacy startup behavior, so protect the configuration as part of the trust boundary.

The example uses sequence `0` and an all-zero digest for initial empty provisioning. That genesis anchor permits any valid chain and offers no rollback protection until advanced. Zero is the only sequence allowed an all-zero digest; sequences must be integers within the configured record capacity. Existing configurations without an anchor remain compatible.

Use the read-only audit command against a stopped service or a consistent backup:

```sh
node scripts/organization_signer.mjs --audit-directory /private/backup/audit \
  --expected-head <independently-retained-receiptSha256> --expected-records <sequence>
```

This command needs no service configuration, TLS connection or private keys. It verifies every record and requires an exact match to the external head/count. It rejects missing directories and never creates them. A response chain head is meaningful only when retained through an independently trusted channel; reading the expected head from the same backup defeats rollback detection.

Stop normally with SIGTERM/SIGINT. The service stops accepting new signing work, drains the current operation and removes its owned lock. After SIGKILL or a machine failure, it deliberately retains the lock and refuses automatic takeover. Before removing a stale lock, identify its recorded PID/token and confirm the owning process is stopped, accounting for PID reuse and the actual host. Back up the complete audit directory and validate its chain against the external head/count; only then remove that specific stale `.signer.lock` and restart. Do not delete receipts to repair a startup error. Restore an intact backup plus any later receipts with the same identity and chain when needed.

Graceful shutdown refuses queued signing operations with `SERVICE_STOPPING` and lets the currently running operation finish. Once the signing queue has settled, accepted response streams get up to one second to finish, then the service destroys remaining TCP/TLS connections before releasing its lock. Idle TLS sessions, incomplete headers and continuously uploaded partial bodies cannot keep that final connection cleanup waiting for the client. A request body that completes after shutdown begins cannot enter the signing queue. The one-second response window starts after the current operation settles; it is not a total shutdown deadline. If a committed response is lost while a connection closes, resend the same request after restart to recover its durable original receipt.

If the lock path is replaced with a named pipe, normal shutdown closes the listener and exits with an error, preserving the unexpected path. Restore the original lock and follow the explicit stale-lock procedure after confirming that process has exited. A changed lock is never treated as permission to remove another owner's record.

Back up encrypted keys, private configuration versions, audit receipts and external audit anchors. Keep decryption secrets under the organization's separate custody process. Restoring the same encrypted author/reviewer key preserves its public fingerprint. A replacement key requires deliberate rotation, not silent substitution. Hardware keystores/HSMs, automatic failover, remote append-only audit custody and a human recovery drill are not implemented.

## Bounds and local validation

The service permits 1–256 signing identities and 1–128 clients; a signing key cannot be reused for another role/UUID. Each grant has 1–64 namespaces and explicit design kinds. Client rates are 1–600 requests/minute, including key queries and retries. A maximum of eight signing jobs and 32 connections are admitted. Headers, bodies, artifacts, private keys and receipt counts have fixed bounds. Design validation uses a 128 MiB Java subprocess with a 30-second timeout, limited output and an environment that excludes service secrets and injected JVM options. Audit data and filesystem permissions still need operational monitoring.

On validator timeout or excessive combined stdout/stderr, the service records the first failure, discards captured output and requests termination once. It waits for the child process and its output streams to close before returning the error or starting queued validation. Graceful shutdown also keeps its audit lock until that closure. Launch failures return `VALIDATOR_UNAVAILABLE`; timeout/output failures keep their original error even if termination reports a later error. Failed requests create no receipt and can be retried after repair. The 30-second timer initiates termination; it is not an operating-system process-reaping deadline. The configured Java executable and any wrapper remain trusted deployment components.

Run `node --test scripts/organization_signer.test.mjs` after Maven `verify`; select a JDK with `SGDESIGN_JAVA` and a release JAR with `SGDESIGN_VALIDATOR_JAR`. Tests create temporary certificates/keys, exercise actual TLS and the packaged Java validator, and remove their credentials afterward. They cover restricted identities/scope, Unicode review proof, unknown clients, retries, changed requests, capacity, storage failure, restart/corruption, external audit anchors, rotation/revocation, validator pins and process cleanup, queue bounds, concurrent-instance exclusion and owned-process SIGKILL recovery. POSIX permission tests are skipped on Windows or when running as root. These are local synthetic identities; organizational rollout, independent publishers and human identity/custody validation remain separate acceptance work.

The [audit-memory evidence](evidence/p10/signer-audit-memory-20261125.json) records nine added regressions and 37 signing/interoperability checks on each of Java 21 and 25. A Java-validated 114,767-byte program demonstrates the retained-memory change: the same 512-receipt ledger used 79.6 MiB of heap after GC with the old reload and 5.4 MiB with the index. A separate 4,096-receipt ledger completed commits and reload under a 64 MiB V8 old-space test limit, with about 7.2/6.0 MiB of heap after GC. RSS and peak RSS are recorded separately; these observations are from a shared host.

The full-ledger mTLS test creates one result through the real service, seeds 4,095 valid receipts through the production commit API, restarts, and exactly replays sequences 1, 2,048 and 4,096 over mTLS. New requests at capacity fail. Anchored offline verification also runs under the 64 MiB test limit and rejects a damaged middle signature with a recomputed outer checksum. Independent Python reconstructs all 4,608 diagnostic receipt byte sequences from metadata and two shared signed artifacts, matches original file hashes, verifies both chains and signatures, and recomputes the program content hash. This does not establish signer throughput or organizational identity/custody acceptance. The Java plugin is unchanged; its prior 740-test builds and functional server evidence remain separate.

The subsequent [recovery-anchor evidence](evidence/p10/signer-audit-anchor-20261125.json) records three additional mTLS tests and a strengthened directory-sync recovery test. Java 21 and 25 each pass 40 signer/interoperability checks, including the existing bounded-memory and full-capacity cases. Three production-ledger probes reproduce the old empty-ledger, prefix and rewritten-chain rollback; all reject and recover with the fix. Independent Python verifies 19 raw receipts and their eight distinct signed artifacts, including the valid rewritten chains. The index remains an anchor within one process only; a fresh process still needs the independently retained head/count.

The [named-pipe evidence](evidence/p10/signer-special-files-20261125.json) records five additional tests, 50 Node checks and 44 signer/interoperability checks on each JDK. Three old-reader probes time out on actual Linux FIFOs without writers; all reject with the revised reader. Separate service processes exercise six provisioning inputs, receipt/JAR replacement with responsive mTLS queries and exact retries, and lock replacement with failed shutdown plus explicit recovery. All temporary credentials and owned processes are cleaned up. These tests cover POSIX FIFO handling, not Windows named pipes or a general bound on filesystem latency.

The [directory and lock evidence](evidence/p10/signer-audit-directory-20261125.json) adds 17 mTLS regressions and strengthens the FIFO-lock case. Each JDK passes 61 signer/interoperability checks; the unchanged 50 independent Node results are reused after source/log verification. Eight directory faults, six lock faults, two changes during a real Java validation subprocess and directory-link shutdown preserve original data and recover exact retries. Baseline tests retain two expected failures where the old service returns signed replays after a directory or lock change. Independent Python verifies nine raw probe receipts, six signed artifacts and their original/appended chains. This validates observed changes within one process, not general protection from hostile concurrent path replacements or rollback across a fresh process.

The [shutdown evidence](evidence/p10/signer-shutdown-20261125.json) records six added tests and 67 signer/interoperability checks per JDK. An identical before/after probe checks idle TLS, partial headers and a trickled partial body; the old close operation still waits after two seconds, while the revised one finishes before client cleanup. Tests cover pre-handshake TCP, SIGTERM with incomplete connections, and an actual Java validation held across shutdown: the active signature commits and returns, two queued requests are refused, and restart returns the exact stored result. This establishes the tested connection cleanup and recovery behavior; it does not establish a total shutdown-time bound or independently benchmark the response-drain fallback under adverse backpressure.

The [validator lifecycle evidence](evidence/p10/signer-validator-lifecycle-20261125.json) records nine added tests and 76 signer/interoperability checks per JDK. The same before/after probe observes old validators starting before the preceding child emits exit/close after output overflow; the revised service waits for closure. Four output-bound regressions fail as expected against the old module. Tests exercise combined stdout/stderr bounds, failure during artifact verification, an actual 30-second timeout, nonzero/signal exits, executable repair, and shutdown with a failed validator. Rejected identities have no receipt, repaired requests sign once, and restart returns the exact stored response. Instrumentation forwards actual spawn/kill calls; event logs establish lifecycle ordering, not OS scheduling or a process-reaping deadline.

The [2026-11-27 startup-anchor evidence](evidence/p10/signer-startup-anchor-20261127.json) records nine new regressions and 85 signer/interoperability checks per JDK. Fresh processes reject empty, truncated and valid divergent backups before listening, leave files unchanged, and recover exact mTLS retries after restoration. Tests cover valid prefix extension, deliberate anchor advancement, sequence/checksum binding, configuration bounds and the existing in-process recovery boundary. Full 4,096-record recovery now uses a nonempty startup anchor. Java 21/25 `clean verify` each passes 740 tests; both plugin hashes match the prior artifacts. Fifty independent Node tests and 18 Python auditor tests pass. These logs establish the tested behavior with synthetic identities; they do not supply independently retained operational anchors or remote audit custody.

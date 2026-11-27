# Signed Design Exchange

`DesignExchange` signs canonical design JSON with Java 21 Ed25519. The `.sgdesign` v1 package contains the declared author UUID, public-key fingerprint, Ed25519 X.509 public key, canonical JSON and signature. The signature binds the domain `StarGenesis/DesignSignature/1`, author UUID, SHA-256 fingerprint and SHA-256 digest of the complete canonical design. `DesignCodec` verifies the design's own content hash and schema before signing or after reading.

`SignedDesignArtifact.decode` rejects unknown formats, malformed UTF-8, truncated fields, trailing bytes and artifacts larger than the design byte budget plus 512 bytes. Public keys and signatures use defensive copies. Verification requires the package author to match `DesignMetadata.author` and the exact public-key bytes returned by the server-owned `DesignSigningTrust` for that author UUID. A public key carried only in the package is not trusted.

Paper persists up to 256 author keys under `plugins/StarGenesis/design-trust/`. Each `.key` record binds the author UUID, Ed25519 key bytes and a checksum, and replaces keys atomically. OP commands manage the trust pins:

| Command | Operation |
|---|---|
| `/genesis design keys` | List pinned author UUIDs and SHA-256 public-key fingerprints |
| `/genesis design trust <author-uuid> <base64-ed25519-key>` | Add or rotate an author's X.509-encoded Ed25519 public key |
| `/genesis design revoke <author-uuid>` | Remove trust for future imports and new player clones from the author |
| `/genesis design reviewers list` | List pinned arena reviewer UUIDs and public-key fingerprints |
| `/genesis design reviewers trust <reviewer-uuid> <base64-ed25519-key>` | Add or rotate a reviewer's X.509-encoded Ed25519 public key |
| `/genesis design reviewers revoke <reviewer-uuid>` | Remove trust for new arena decisions from the reviewer |
| `/genesis arena review [page]` | Read 20 pending records per page with author/submitter and recorded author-key provenance; requires `stargenesis.arena.review` |
| `/genesis arena candidate <sha256> [page]` | Inspect all candidate fields before signing a decision, from player or console; requires `stargenesis.arena.review` |
| `/genesis arena decisions [page]` | Read 20 immutable arena decisions per page; requires `stargenesis.arena.review` |
| `/genesis arena decision <sha256>` | Inspect the recorded statement, signature and actual publication state; requires `stargenesis.arena.review` |
| `/genesis arena recover <sha256> <reviewer-uuid> <original-signature>` | Explicitly resume an existing signed approval, from console or an authorized player; requires `stargenesis.arena.review` |
| `/genesis design import <file-key>` | Verify `design-imports/<file-key>.sgdesign`; submit an arena ruleset for moderation or archive another design kind |
| `/genesis design imports [page]` | List archived blueprints, programs, protocols and contracts |
| `/genesis design inspect <artifact-sha256>` | Inspect an archived package by its complete artifact hash |

Players with `stargenesis.blueprint` or `stargenesis.program` can use `/genesis blueprint clone <artifact-sha256>` or `/genesis program clone <artifact-sha256>` after an administrator shares the exact archive hash. These player commands do not require the administrator import permission.

The signed import directory is `plugins/StarGenesis/design-imports/`. The file key is limited to 64 lowercase ASCII letters, digits, dots, underscores and dashes. Imports must be regular files within this directory and are size-bounded during reading. The administrator provisions publisher public keys out-of-band. The signing private key belongs to the author and must never be placed on the Minecraft server.

Publisher and reviewer trust commands treat a missing record separately from a filesystem access failure. An inaccessible directory or record produces an error instead of an empty list or a “No trusted key” reply. An access failure before deletion leaves the existing pin in place; repair access and retry, then confirm the revocation response. Import and new approve/reject decisions also report key-read failures. Trust rotation and revocation reject symlink or directory targets, while an ordinary corrupt or unreadable key file can still be revoked. Existing signed decisions retain their recorded verification proof after revocation. [The earlier trust storage evidence](evidence/p7/trust-storage-access-20261125.json) records 63 checks on each of Paper and Folia, both JDK builds, and independent record/signature verification for that build.

## Trust storage pause and recovery

On POSIX filesystems, adding or rotating a pin forces the temporary file, atomically replaces the record, and forces the registry directory before reporting success. Revocation forces the directory after deleting the record. Creating directories forces their parents; reads and retries also force the existing directories before using a pin or reporting its absence. The plugin data directory and registry directory must be ordinary directories, not symlinks. Record formats are unchanged.

If replacement, deletion or its final directory sync has an uncertain outcome, that registry pauses until restart. The error explicitly says that the result is uncertain. Its list, count, lookup, pin and revoke operations all stop, including operations on other identities. Publisher and reviewer registries pause independently. Paused publisher trust blocks new imports, relevant player library queries and clone confirmations; paused reviewer trust blocks new signed approvals and rejections. Historical archive inspection and recovery of an already-persisted signed decision retain their existing proof-based behavior.

Repair the filesystem, restart the plugin, then inspect the original identity's key fingerprint or absence before retrying rotation or revocation. Do not assume that the old pin remains effective or that the attempted change was rolled back. Errors before replacement/deletion, including unsupported atomic moves and precommit sync failures, remain retryable after repair. Non-POSIX providers retain atomic replacement but do not receive the POSIX directory-sync guarantee. This does not certify physical power-loss behavior or the durability of publication, review decisions or signed archive files themselves.

Paper submits signed arena rulesets to the existing moderation queue and persists their verified key fingerprints with review submissions and immutable review decisions. Before signing, reviewers can use `arena candidate <sha256> [page]` to inspect the exact full map, victory conditions, sharing/editors and dependencies, together with the recorded author fingerprint and any persisted decision. Candidate inspection is read-only and does not recover an interrupted approval. Reviewers still validate current author permissions and published dependencies. The design author cannot approve their own rule. Signed blueprints, programs, protocols and contracts are archived as their original `.sgdesign` packages under `plugins/StarGenesis/design-library/`. The archive is bounded to 256 packages, keyed by the SHA-256 of the complete signed package, written with atomic replacement, and revalidates each package signature and strict design schema when listed or inspected. Import requires the author's currently pinned key. Existing archived packages remain inspectable after a trust rotation or revocation because archive reads validate the signature without treating the embedded key as new authorization.

Archive listing and exact lookup distinguish an explicitly missing package from an access error. An inaccessible archive or package reports a failure; archive-directory and package symlinks are rejected. Repair access and retry without replacing the existing package. [Archive access evidence](evidence/p7/design-archive-access-20261125.json) records 36 console checks on each server, exact package preservation, independent Ed25519 verification, and revocation behavior across normal restarts.

Signed archive imports now force their file, atomically publish it and force the archive directory on POSIX before returning success. Parent-directory creation and reads also complete directory barriers. An uncertain publication or final sync pauses archive reads and imports until restart, including historical inspection, player discovery and open clone confirmations. Repair storage, restart, and inspect the original artifact hash before retrying import; an already visible package may have committed. Recovery revalidates original signed bytes without rewriting them. Archive and trust pauses are independent. The plugin data directory must also be an ordinary directory. Physical power-loss behavior and non-POSIX directory durability remain outside this guarantee; [review and publication recovery](ARENA_RULESETS.md#review-and-publication-storage-recovery) covers the separate arena stores.

Archive import itself does not activate designs, execute their contents or load classes from packages. Blueprint and program reuse requires an explicit player clone confirmation. Opening and confirming each reverify the same package bytes against the author's currently pinned key, then require both read access (author, public read or listed editor) and `allowClone`. Authors also need `allowClone`. Revoked or rotated keys cannot authorize new clones; historical inspection remains available. A later revocation does not retroactively remove an already created private draft or saved copy.

Players discover these sources with `/genesis blueprint library [page]` and `/genesis program library [page]`, using the corresponding editor permission. Each page contains up to 20 entries, covering the archive's 256-artifact limit in at most 13 pages. Entries must have the requested kind, grant the player read access, and match the author's current trusted key. A missing, revoked or changed pin hides the old artifact, including from its author. Read-only designs remain visible to permitted readers without a clone link. The administrator's existing archive commands retain historical inspection access.

The directory sorts by design ID, then numeric version descending, author UUID and complete artifact hash. Different authors or signed contents with the same ID/version remain distinct; the archive does not claim a single latest release. Rows show the author and full artifact hash, with the content hash in hover text. Clone links suggest the existing confirmation command; pagination links perform read-only queries. The catalog does not preflight editor budgets, so a visible cloneable design may still be rejected by the confirmation's normal physical or instruction limits.

Counts and page bounds include only entries visible to that player. The entire bounded archive is validated before any output; a corrupt or unreadable record, even on another page or of another kind, rejects the whole query. Relevant author-pin read failures also fail the query instead of pretending trust was revoked. Directory/record symlinks are refused. Queries do not create draft records, modify stored designs or change an open editor. Each page is a fresh read; new imports and trust changes may move rows between pages, and cloning rechecks current trust and ACL again.

The confirmation displays source identity, version, author, content hash and signing fingerprint. It replaces only the player's draft and undo history, leaving the separately saved design intact until the player previews and saves normally. The clone is private, owned by that player, and records the exact source ID, version and content hash as a dependency. It does not inherit source editors or cloning permission. If either the draft or saved design changes after the dialog opens, confirmation is rejected. Failed writes can be retried in the same dialog; a successful confirmation cannot run twice. Closing or restarting discards an unconfirmed dialog; a confirmed draft uses the existing durable player checkpoint.

Clones must fit the normal blueprint physical budget and the existing schema coordinates (each axis −16..16), or the program format's 256-node limit and configured laboratory instruction budget. The blueprint component browser and `/genesis blueprint view <x> <y> <z>` reach the complete coordinate space; a source does not need to fit within the initial 9×5 view. Unsupported kinds, missing packages, trust/archive read errors and incompatible budgets leave the current draft intact. After saving a different blueprint, use `/genesis assemble reset` to bind the assembly exercise to it. Programs run only through the usual explicit run or debugger application. Source packages remain unchanged; the archive grants no additional publication or gameplay permissions.

Validation and retained failure evidence: [design-cloning-20261127.json](evidence/p10/design-cloning-20261127.json).

The design module supplies a signed-data SDK rather than a Java plugin class loader. Design packages do not load third-party bytecode or activate capabilities. Encrypted offline author keys and interoperability tooling are described below; external publisher coordination remains outstanding.

Player-library acceptance: [library-20261127.json](evidence/p10/library-20261127.json) records both server implementations, independent signature/ACL/page/checkpoint verification, retained harness failures and the capacity/performance limits.

## Export a player's saved blueprint, program or arena ruleset

Use `/genesis blueprint export <design-id> <version> [private|cloneable]`, `/genesis program export <design-id> <version> [private|cloneable]` or `/genesis arena export <design-id> <version> [private|cloneable]`. The existing player editor permission is sufficient. IDs follow the bounded `namespace:path` design syntax; versions use three bounded nonnegative integers, for example `2.0.0`. A confirmation shows the requested identity and version, author, saved content hash, new export hash and sharing choice. The default is `private` (no public read, cloning or editors). `cloneable` explicitly enables public read and cloning, with no editors.

Export reads only the player's separately saved design. It preserves its components, graph or complete arena map/victory rules, author UUID, source and exact dependencies, validates its schema and physical/compiled/arena constraints, replaces only the requested identity/version/ACL and recomputes the content hash. The player's saved document, pending editor draft, undo history, assembly and laboratory remain unchanged. At confirmation the server rechecks the player permission, owner and exact saved bytes. A draft-only edit can proceed while the dialog is open; a change to the saved bytes requires a new confirmation. Closing or cancelling creates no export.

Only the saved design's author can export it. An arena collaborator may edit and save under the original author, but cannot export that author's design. To create an independently owned export, first copy a public, cloneable published version using `arena clone`, then preview and save that personal draft. Arena export preserves schema 1 or 2 without upgrading it.

The resulting canonical JSON is unsigned. Editor saving seals the content hash; neither saving nor exporting proves possession of an author key. The administrator retrieves the displayed filename from `plugins/StarGenesis/design-exports/`, gives it to the author for offline signing using the tooling below, then imports the resulting `.sgdesign` through the existing trust boundary. Keep author private keys outside the Minecraft server. Blueprint/program imports use the signed archive and its current-key, read-access and clone-permission checks. An arena import enters the moderation queue with the verified author fingerprint; it still requires a separately trusted reviewer signature and ordinary author/version/dependency checks before publication. Only published arenas with both public reading and cloning can be copied through `arena clone`. Public play requires a published schema-2 arena with public reading enabled. A private export remains unavailable for public cloning/play after approval. Exported editor grants are always empty, including when the saved source had collaborators. Export does not publish or reserve a version; different export drafts may use the same requested ID/version.

The flat export directory contains at most 256 completed files and 16 per author, across all three kinds. Names bind the author UUID, kind and canonical content hash. An exact existing file is reused even at capacity; a different file at that path is rejected without replacement. Administrators retrieve and archive/remove completed files to free quota. Up to 32 orphan temporary files are tolerated; excessive temporary files or unknown entries require administrator inspection. No player deletion or download service is provided.

New POSIX export directories use mode `0700`, files `0600`; existing directory modes are preserved. Creation forces each parent directory, and both new exports and exact-file retries confirm the plugin/export directory entries before using them. The writer forces a temporary file, creates an exclusive hard link to publish it without overwriting another file, removes the temporary name, then forces the export directory on POSIX. The filesystem must support hard links. Missing paths are distinguished from access errors; the plugin data directory, export directory and target cannot be symlinks.

Failures before publication leave confirmation available for retry after storage repair. An uncertain hard-link operation, temporary-name cleanup or final directory sync pauses all blueprint/program/arena exports in that store until restart, including attempts to reuse an existing file. The pause is independent of player editing, signed imports and moderation. Repair storage, restart, then inspect the original export filename and bytes before retrying: a file may already have been published. A restarted store completes directory barriers and reuses only the identical canonical file without replacing it. Non-POSIX filesystems retain exclusive publication but have no POSIX directory-sync guarantee. These guarantees do not certify physical power-loss durability.

Earlier blueprint/program export validation and retained harness failure evidence: [design-export-20261127.json](evidence/p10/design-export-20261127.json). Both JDK builds passed 798 tests; each Paper/Folia run passed 25 functional checks. Independent review verified eight exported canonical documents, twelve signed packages and thirty-six player records. These shared-host offline-client checks do not constitute human, physical power-loss or performance acceptance.

Arena export validation: [export-20261127.json](evidence/p7/export-20261127.json). Each JDK passed 849 repository tests and 85 signing/interoperability checks, and each server passed 25 runtime checks. Independent review verified six exported author signatures, ten reviewer decisions (including the verified author fingerprint) and sixteen player checkpoints. The initial fixture omitted a save before granting an editor; the corrected three-team-map runs and initial evidence are retained. These functional checks have the same offline-client/shared-host limits.

## Offline author tooling

`scripts/design_exchange.mjs` provides `keygen`, `public-key`, `canonicalize`, `seal`, `sign` and `verify`. It requires Node 22 and the packaged plugin JAR on Java 21 or 25; key generation also requires OpenSSL 3. The JAR is used as an offline library and does not start Minecraft. The release workflow packages the script and this guide. Run `node scripts/design_exchange.mjs --help` to list the options. In an extracted release bundle, use `node design_exchange.mjs` in place of `node scripts/design_exchange.mjs`.

Generate an author key outside the server, in a private directory. Read the passphrase without placing its value in shell history or a command argument:

```sh
read -r -s -p 'Author key passphrase: ' SGDESIGN_KEY_PASSPHRASE
export SGDESIGN_KEY_PASSPHRASE
node scripts/design_exchange.mjs keygen --private-key author-private.pem
```

New passphrases require at least 16 characters. The private file uses standard encrypted PKCS#8: PBES2, AES-256-CBC and PBKDF2-HMAC-SHA256 with 600,000 iterations. On POSIX the file is created with mode 0600; private-key reads reject permissions granted to group or other users. On Windows, restrict the directory ACL separately. No plaintext private key is written to disk. Files are published completely using a temporary file and an exclusive hard link; existing files and target symlinks are never replaced. A filesystem without this facility reports an error. Parent directory power-loss durability is not certified.

Input and private-key reads inspect the opened file and require a regular file within the byte budget. On POSIX they also open without waiting for a named-pipe writer, so a named pipe is rejected instead of hanging the tool. The author, reviewer and organization signing tools share this reader.

The JSON output contains the public X.509 key in `publicKeyBase64` and its `keyFingerprint`. Confirm the fingerprint through an independent channel before an operator pins the author UUID using `genesis design trust`. `public-key --private-key author-private.pem` re-derives this public information. Both commands read the passphrase from `SGDESIGN_KEY_PASSPHRASE`; `--passphrase-env NAME` selects a secret supplied by another environment variable. Environment variables and decrypted keys still exist in the local signing process, so this is an offline encrypted-file workflow, not an HSM or multi-party key service.

Sign an existing, correctly hashed design with its actual author UUID. Set `SGDESIGN_AUTHOR_UUID` and use the downloaded `StarGenesis.jar`, or replace that path with the locally built shaded plugin:

```sh
node scripts/design_exchange.mjs sign --validator-jar StarGenesis.jar \
  --input blueprint.json --private-key author-private.pem \
  --author "$SGDESIGN_AUTHOR_UUID" --out blueprint.sgdesign
unset SGDESIGN_KEY_PASSPHRASE
```

The command first runs the production Java `DesignCodec`, then signs its canonical bytes in Node, independently checks the signature in Node, and runs the production Java verifier before creating the output. The Java child does not receive the signing passphrase environment variable or private key. A stale content hash, wrong author, invalid schema, wrong passphrase or failed verification creates no artifact. JSON numbers are never reserialized through JavaScript while signing. `canonicalize --validator-jar StarGenesis.jar --input design.json --out canonical.json` validates existing designs. `seal` has the same options and only accepts a new document whose metadata hash is explicitly empty; it cannot silently repair a changed signed design.

Verify using the expected author and a separately established public-key fingerprint, with no private key:

```sh
node scripts/design_exchange.mjs verify --validator-jar StarGenesis.jar \
  --input blueprint.sgdesign --author "$SGDESIGN_AUTHOR_UUID" \
  --fingerprint "$SGDESIGN_EXPECTED_FINGERPRINT"
```

The CLI returns `valid: true` only after both Node signature verification and Java schema, content-hash, author and canonical-encoding checks. Its exported JavaScript `verifyDesignSignature` helper reports only `signatureValid`; applications must also run the Java validation boundary. Verification alone does not authorize publishing, importing, editing or executing the design. Unit tests use public Java-generated vectors for all five kinds plus schema-2 arenas, including Unicode. Integration tests sign in Node and verify in Java, reject correctly signed invalid/noncanonical JSON, and independently inspect the encrypted key with OpenSSL.

For rotation, generate a new encrypted file, verify a test artifact against its new fingerprint, have the operator confirm and replace the author pin, then test a new import. Retain the old public fingerprint with historical artifacts. Existing archives remain inspectable after rotation or revocation; a revoked or replaced key cannot authorize new imports or new player clones. Keep an encrypted backup and its passphrase separately and verify that the backup can derive the expected public fingerprint before relying on it. Author and reviewer trust stores remain distinct. Organizational secret-manager/HSM integration, operator recovery drills and third-party publisher acceptance are still outstanding.

Arena review decisions use a separate UUID-to-key trust store under `plugins/StarGenesis/arena-review-trust/`. Generate a separate encrypted reviewer key outside the server, using the same offline key-generation facility:

```sh
read -r -s -p 'Reviewer key passphrase: ' SGREVIEW_KEY_PASSPHRASE
export SGREVIEW_KEY_PASSPHRASE
node scripts/design_exchange.mjs keygen --private-key reviewer-private.pem \
  --passphrase-env SGREVIEW_KEY_PASSPHRASE
node scripts/arena_review_sign.mjs public-key --private-key reviewer-private.pem
```

Confirm the public fingerprint independently, then have an OP pin `publicKeyBase64` with `/genesis design reviewers trust <reviewer-uuid> <base64-ed25519-key>`. Sign using `node scripts/arena_review_sign.mjs --private-key reviewer-private.pem --hash <sha256> --reviewer <uuid> --decision approve`; for rejection add `--reason "<reason>"`. Copy `signatureBase64` into `/genesis arena approve <sha256> <signature>` or `/genesis arena reject <sha256> <signature> <reason>`, then unset `SGREVIEW_KEY_PASSPHRASE` when finished.

The reviewer CLI reads encrypted PKCS#8 passphrases from `SGREVIEW_KEY_PASSPHRASE`, or the variable selected by `--passphrase-env NAME`. Passphrases are never CLI argument values. Missing or incorrect passphrases produce no proof. Existing unencrypted reviewer PEM files remain readable for compatibility; new keys should use the encrypted workflow above. CLI private-key reads are bounded to 16 KiB and require a regular file. On POSIX, group/other permissions and symlinks are rejected; on Windows, restrict the directory ACL separately. The exported in-memory signing functions accept an optional passphrase without changing the signature payload or trust semantics. In an extracted release, keep `arena_review_sign.mjs` and `design_exchange.mjs` together and omit the `scripts/` prefix.

Automated tests derive the same fingerprint and signature from an encrypted backup after removing the working key, reject missing/wrong passphrases, verify the result without a private key, and run the two scripts together as release assets. These tests do not establish an organization's backup custody, identity verification or human recovery drill. Keep reviewer and author keys separate and preserve the established public fingerprint when testing a backup.

The signature covers `StarGenesis/ArenaReviewDecision/1`, the candidate hash, reviewer UUID, decision and exact rejection reason. The server timestamp is recorded separately. New v3 decision records retain the reviewer public key, fingerprint and signature so they remain verifiable after trust revocation. Existing v1/v2 decisions remain readable; their unsigned retry commands only recover or repeat the same already-persisted decision and cannot create new decisions. A signature proves possession of the key pinned to the account UUID; it does not establish a real-world identity or server/operator trustworthiness.

Read the stored proof with `/genesis arena decision <sha256>`, available to authorized players and the server console. When it reports `APPROVED_AWAITING_PUBLICATION`, use the stored reviewer UUID and original signature with `/genesis arena recover <sha256> <reviewer-uuid> <original-signature>` to explicitly resume publication. The command requires an existing signed approval and cannot approve a new candidate. It rechecks the latest author/editor authorization and exact release dependencies, keeps the immutable decision and supports retry after write failures. Existing signed approvals remain recoverable after reviewer-key rotation or revocation. Unsigned legacy approvals require their original reviewer's in-game retry.

Unreadable pending submissions or decision records cause query, resubmission and recovery errors. Only an explicitly missing record is reported as unknown; an access failure cannot produce an empty queue or a “No persisted arena approval” result. Reads remain bounded and reject record symlinks. Repair access and retry with the original signature. [Review storage evidence](evidence/p7/review-storage-access-20261125.json) records 95 checks on each server, preserved before/after approval records, and independent signature verification.

Independently verify an approval without any private key:

```sh
node scripts/arena_review_sign.mjs verify --hash <sha256> --reviewer <uuid> --decision approve --public-key <publicKeyBase64> --signature <signatureBase64> --fingerprint <expected-reviewer-fingerprint>
```

For a rejection, use `--decision reject --reason "<exact reason>"`. Obtain the expected fingerprint from the independently established reviewer trust record, rather than trusting an unknown public key carried with a signature. Verification returns JSON with `valid` and exits with status 0 only for a valid statement and matching fingerprint. A mismatched fingerprint or statement returns `valid: false` and status 1; malformed input also exits with status 1. Neither the verifier nor archive queries authorize new decisions. Reasons use at most 240 UTF-16 code units; malformed surrogate sequences are rejected before signing. Do not normalize Unicode or change spaces when copying a reason.

2026-11-25 local validation: Java 21 and 25 each passed 404 repository tests; 46 Node script tests passed, plus 10 interoperability tests on each JDK. See [offline-tools-20261125.json](evidence/p10/offline-tools-20261125.json) for exact artifact hashes, logs and remaining limits.

Encrypted reviewer tooling validation on 2026-11-25: 49 Node tests passed, including 11 reviewer tests. [Reviewer evidence](evidence/p10/reviewer-encrypted-20261125.json) records the scope, source hashes and the corrected initial test syntax failure. The Java plugin artifact did not change.

For organization-managed author/reviewer keys, [ORGANIZATION_SIGNER.md](ORGANIZATION_SIGNER.md) describes the separate mTLS signing service. It pins client certificate fingerprints, restricts roles/UUIDs/namespaces/kinds, validates full documents using a pinned Java JAR and commits a bounded audit receipt before releasing a signature. It includes request deduplication, controlled rotation/revocation, a single-instance lock and offline audit verification against an independently retained chain head. Its in-memory ledger retains bounded receipt indexes; retries reread and verify the immutable receipt against that index before returning the original result. Recovery reloads preserve all receipts already known to that process and reject a shortened or rewritten chain; a fresh process still needs the external audit anchor. The running service requires the original audit directory identity and owned lock before signing, including after Java validation; moving to a replacement directory requires a controlled restart. Minecraft's author/reviewer trust and publication checks still apply; organizational identity/custody and human recovery acceptance remain pending.

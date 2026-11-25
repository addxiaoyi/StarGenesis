# Arena Rulesets

`/genesis arena` opens the player's private editor. The bundled schema-1 release remains readable. New arenas start from schema 2, which adds obstacle cells, team spawn cells, objectives, and victory conditions. The editor adjusts dimensions, duration, unit budget, the `ANY`/`ALL` victory combination, controlled-objective threshold and objective-point threshold. Authors can toggle public reading and cloning separately. Each permission change increments the patch version, and collaborators cannot change these permissions. The map inventory edits a 5 × 3 viewport of obstacle, objective, red spawn and blue spawn cells. `/genesis arena reset` starts a new draft from the bundled schema-2 release. `/genesis arena upgrade` is available through the editor control for a saved schema-1 draft and creates schema 2 at the next patch version.

Preview uses the same checks that run again on save, review submission, approval and match start. `/genesis arena publish` saves the candidate in a bounded server review queue. Reviewers with `stargenesis.arena.review` use `/genesis arena review`, `/genesis arena approve <sha256> <signature>` and `/genesis arena reject <sha256> <signature> <reason>`. The server accepts new decisions only from UUIDs with pinned reviewer keys and valid Ed25519 signatures. Approval durably writes its immutable signed decision before publishing the release. If release writing fails, the same reviewer can retry the same hash and signature after a server restart to resume publication; the candidate is not exposed as a release before its decision exists. Rejection retains its reviewer, timestamp, reason, public-key fingerprint and signature. The author or an authorized editor must still pass the latest published ACL checks when submitting and again when a reviewer approves. See `DESIGN_EXCHANGE.md` for key management and the offline signing command.

`/genesis arena releases` lists the published catalog. `/genesis arena play <design-id> <version>` creates a lobby from that exact published schema-2 version when it has public-read permission. Bare `/genesis arena play` uses the player's saved version. `/genesis arena rooms [page]` lists 20 active or completed matches per page, up to the 256-room storage limit. `/genesis arena spectate <room-uuid>` displays a read-only map viewport and match state to a player who is not seated. A player joins one named slot, for example `/genesis arena join <room-uuid> red:1`. Each slot is assigned to one player UUID. The host must take a slot, every unit slot must be filled, and at least one human must represent each team before the host can start with `/genesis arena ready <room-uuid>`.

Each seated player submits exactly one action for their own slot and the current tick with `/genesis arena act <room-uuid> <tick> <action>`. Actions are `wait`, `north`, `east`, `south` and `west`. Identical retries are idempotent; an action cannot be changed after submission. All actions resolve together. Out-of-bounds and obstacle actions are rejected. When destinations collide, all units in the collision wait at their starting cells. Every turn, including the first turn, resolves after 30 seconds when actions are missing, treating those actions as waits. Late actions are rejected. A player can reconnect with the same account UUID and retain the assigned slot. `/genesis arena match <room-uuid>` reports the public room state. A host can remove a player before the match starts, or stop and delete a room, including its completed checkpoint. The room limit includes completed matches, which remain listed by page until the host stops them.

Reviewers and the server console can run `/genesis arena decisions [page]` to list 20 decisions per page in ascending candidate-hash order, or `/genesis arena decision <sha256>` to inspect a complete decision. The same `stargenesis.arena.review` permission guards both commands. Each displayed record is freshly read and checksum-validated; v3 signatures are verified with the recorded key. Listing validates at most 20 decision bodies per request, within the 8,192-file archive limit. A malformed record on the requested page fails the whole response without returning cached or partial results. Legacy unsigned records are explicitly labeled `legacy-unsigned`.

Inspection includes the exact rejection reason, submitter, reviewer, timestamp, author-key provenance, reviewer fingerprint, Base64 public key and signature. Publication is checked separately against the release catalog: `PUBLISHED`, `APPROVED_AWAITING_PUBLICATION`, or `NOT_PUBLISHED`. A durable approval is not by itself proof that publication completed. Queries never retry publication, delete pending candidates or alter trust. A rejection does not revoke an already existing release. The timestamp, submitter, author-key provenance and publication state are server records, outside the review signature's scope.

Decision records are bounded to 2 KiB on both write and read, including bounded stream reads. Rejection reasons remain limited to 240 UTF-16 code units, with no control characters or malformed Unicode. This accommodates full-length Chinese text and valid surrogate pairs without writing records that cannot be reopened. Valid previously written records larger than the former 1 KiB read limit can be read without migration. The offline signer and Java implementation share multilingual payload/signature test vectors. `arena_review_sign.mjs verify` independently checks a statement against an explicitly supplied reviewer fingerprint; see `DESIGN_EXCHANGE.md`.

If an approval exists but its release write did not complete, an authorized operator can run `/genesis arena recover <sha256> <reviewer-uuid> <original-signature>` from the server console or in-game. The reviewer UUID and signature must exactly match an existing signed approval. This command cannot create decisions, recover unsigned legacy approvals or reverse rejections. Recovery verifies the persisted signature with its recorded key, then checks the candidate's submitter and author-key provenance, latest editor ACL, version constraints and exact dependencies before publication. It retains the original decision bytes and removes the pending candidate only after publication succeeds. A failed write leaves the candidate and approval available for retry. Repeating a successful recovery returns the same release. Reviewer trust rotation or revocation affects new decisions; it does not invalidate replay of a verified, already-persisted approval. Unsigned v1/v2 approvals retain their original reviewer's in-game recovery path.

## Validation

Schema 1 remains a separate wire contract with its existing width, height, duration and unit budget fields. The schema-2 definition is `arena_ruleset-v2.schema.json`; the v1 schema, example and content hash are retained. The global design schema version remains 1 because other design kinds have not changed.

Both formats keep width and height within 4..128, duration within 1..72,000 logical steps, and unit budget within 1..64. Schema 2 bounds obstacles to 512, teams to 2..8, spawn cells per team to 1..16, and objectives to 1..16. The sum of spawn slots cannot exceed the unit budget.

The validator models work as `width × height × unitBudget × durationSteps`, with a maximum of 16,777,216 units. Schema-2 preview also checks cell bounds and overlaps, four-direction connectivity between teams and objectives, each team's optimistic victory threshold feasibility, and round limits. This is bounded geometry validation. It does not prove a competitive balance.

The deterministic `arena/1` simulation accepts one simultaneous cardinal move or wait action per unit. Units capture an objective while standing on it. Each controlled objective adds one point per step. Victory conditions combine current controlled objectives and cumulative objective points with `ANY` or `ALL`. A unique qualifying team wins immediately. At the duration limit, points rank first and current controlled objectives break a points tie. Equal final ranks draw. Room schema `arena-room/2` checksums a bounded roster, actions, tick, scores, simulation state hash and monotonic room revision. Legacy `arena-room/1` records retain their exact seats, inputs and world state with initial revision zero; the next mutation writes v2. In local/static modes, every room mutation is applied to a copy, flushed to a same-directory temporary file, and committed through an atomic move before becoming visible in memory. A room pins the exact immutable release it uses. At startup, a room resumes only if that release, roster and state hash validate. Active room count is capped at 256.

Strict JSON loading rejects unknown fields and executable content. Review submissions and decisions use bounded binary envelopes with checksums and immutable decision files. New decision signatures bind the candidate hash, reviewer UUID, outcome and exact rejection reason; the server records the timestamp separately. v1/v2 unsigned decisions remain readable and can only be retried by their original reviewer for recovery. Pinned keys authenticate possession of an account-bound key, not a real-world identity, and do not provide cross-server synchronization. The arena simulation does not read or change Minecraft blocks, inventory, land claims, or real currencies. Human workflow, competitive balance, comprehensive anti-cheat and long-duration fault acceptance remain outstanding. Optional quorum replication and automatic takeover are described in [ARENA_CLUSTER.md](ARENA_CLUSTER.md). Offline spectator and peer-command flows are tested separately.

## Releases, Permissions, and Dependencies

The bundled arena template is seeded at startup into the server's `published-designs/` directory. Release paths use a SHA-256 digest of the design ID as the directory name, followed by the semantic version and document hash. The ID is never used as a filesystem path.

Submission requires the actor to be the design author or an editor listed in the latest server-published version. The latest published ACL is checked when opening or resuming the editor, on review submission and again when a reviewer approves, so a stale player checkpoint or pending queue item cannot preserve a revoked grant. Only the author can grant or revoke editors. `/genesis arena grant <uuid>` and `/genesis arena revoke <uuid>` update the local draft, increment its patch version, validate and save it. The permission change becomes authoritative after that version passes review and is published. Editors can change arena parameters and submit newer versions while the ACL remains unchanged.

Every dependency is resolved by exact ID, version, and hash from an already published release. Its metadata must grant both `publicRead` and `allowClone`. Hashes prove content identity within this local store and do not prove an author's cryptographic identity.

An existing ID/version is immutable. Republishing identical content is idempotent. Different content under the same version fails, and the editor offers a patch-version increment. Files are size-bounded, schema/hash-validated when loaded, written to a same-directory temporary file, flushed, and atomically moved into place. Filesystems without atomic-move support reject publication.

Player editor checkpoints and saved designs share a player-owned atomic record; legacy Paper persistent data is imported once. See [PLAYER_STATE_STORAGE.md](PLAYER_STATE_STORAGE.md). The release catalog and arena room checkpoints are server-owned and validated on read. Arena room checkpoint writes require atomic-move support. Peer commands below operate on one authoritative room store; they do not replicate rooms or supply cryptographic player identity.

## Cross-server room commands

Enable `arena-relay.enabled: true` and the [P4 peer configuration](PROTOCOL_ENGINE.md#跨服务器代理) on both backends. Arena relay is disabled by default and requires `protocol-relay` with peer-specific HMAC keys. The existing BungeeCord-compatible proxy carries packets; both backends need online player carriers. No protocol chip is required. Create the room on its owning server with the existing `play` command. Players on a trusted backend can discover rooms, join, play, spectate and perform authorized host actions:

```text
/genesis arena remote hub_b rooms [page]
/genesis arena remote hub_b match <room>
/genesis arena remote hub_b spectate <room>
/genesis arena remote hub_b join <room> <revision> <team:slot>
/genesis arena remote hub_b leave <room> <revision>
/genesis arena remote hub_b ready <room> <revision>
/genesis arena remote hub_b kick <room> <revision> <player-uuid>
/genesis arena remote hub_b stop <room> <revision>
/genesis arena remote hub_b act <room> <tick> <wait|north|east|south|west>
```

`rooms` and `match` display the current room revision. `match` also reports the caller's own seat and locked action so a lost response can be reconciled. Roster and host mutations require the revision observed by the caller. Every accepted state change, including local actions and timeouts, advances the persisted revision. A delayed join cannot restore a seat after a leave, and a delayed kick cannot remove a subsequently rejoined player. Stale revisions return the current revision without changing the room. Actions use the existing tick and immutable per-seat input rules, allowing several players to submit concurrently. Identical pending-action retries are idempotent; a completed tick rejects old actions. Room creation and rule publication remain local to the owning server.

The source atomically stores requests under `arena-relay/outbox/<request-id>.bin`, with a 4,096-record limit and an 8 KiB packet limit. HMAC covers the separate arena wire format, source, destination, request UUID, actor UUID, arguments and a maximum 30-second lifetime. The source permits one new request per player per second and dispatches at most 32 packets per second; the receiver admits at most 32 requests per trusted peer per second. Invalid, changed, wrongly addressed or unauthenticated packets cannot authorize a room operation. The receiver repeats its command, player-seat, host, tick/revision and deadline checks before saving.

Failed room writes send no terminal response, retaining the request for retry until its signed expiry. On expiry the source stops retrying and reports that the result is unknown: a commit may have succeeded while its response was lost. Query `match` before submitting a new operation. A lost response can return a stale-revision or old-tick rejection on retry; the transport does not cache an exactly-once response. Replay safety comes from the durable room revision and tick/input rules. Expired requests never mutate rooms, including after server downtime. Backends must keep their clocks synchronized; packets dated more than five seconds into the receiver's future are rejected. Key rotation can leave unauthenticated outbox records for operator review rather than silently dropping them.

In local/static modes, room changes and outbox handling stay on the global scheduler; player feedback uses the player's scheduler. Recent remote participants receive start, turn and stop notices through their last authenticated peer route. Routes expire after five minutes and are rebuilt by a command after restart; notices are best-effort and public state can always be queried. The source checks `stargenesis.arena`, and the destination treats the trusted peer's player UUID assertion as identity. Administrators of trusted peers remain inside this trust boundary. Independent mode enforces one active room per UUID on each room server. The optional authority mode below extends that constraint to participating backends. The relay alone has no live room migration or replica failover. Optional [etcd cluster mode](ARENA_CLUSTER.md) adds replicated room state, fenced automatic takeover, a dedicated IO worker and `remote auto` routing. The relay does not enable real settlement.

## Optional network room authority

Set `arena-relay.authority-server: 'hub_b'` on **every** participating backend, including `hub_b`, with both `arena-relay` and `protocol-relay` enabled. The authority must be the local protocol server ID or one of its configured trusted peers. The default empty string preserves independent room servers and the original v1 relay encoding.

Only `hub_b` may create, restore, advance or delete network rooms. Create and publish rules there; players on other backends use `/genesis arena remote hub_b ...`. A gateway refuses local room commands, so changing backends cannot create a second local membership. The authority applies its existing durable one-active-room-per-UUID rule to both local and remote entry. The entire network depends on this one room server; an unreachable authority leaves requests subject to the existing 30-second timeout without creating a fallback room.

Coordinated packets use v2 and bind the authority ID into the HMAC for requests, responses and notices. Both ends require the same mode and ID; independent v1 requests cannot enter a coordinated room network. Outstanding requests from a different prior configuration stay on disk for operator review and are not dispatched. Room checkpoints remain `arena-room/2`.

Configure the role while all affected servers are stopped. A gateway with existing room checkpoints refuses room restoration and preserves those files. Restore its prior configuration to close the rooms, or perform a controlled offline move of the authoritative data and exact published dependencies. Changing this option does not copy rooms or transfer authority, and two independently running copies of the authority's data are not supported. Runtime coverage is provided by the proxy harness's `--arena-only --arena-authority` scenario; an unexecuted scenario is not an acceptance result.

## Room commit and crash verification

Room requests share an admission limit per player UUID on the hosting backend, including local commands,
spectator queries and authenticated peer requests. Each player has a burst of eight requests, refilling
one request every 250 ms, and at most four queued or running operations. The service admits at most
256 unfinished requests and retains at most 4,096 player quotas. Idle quotas expire after 60 seconds
only when their operations have finished. These limits apply before scheduling room work or accessing
room storage; rejected actions leave the checkpoint unchanged. Accepted operations release capacity
on completion or failure, and queued work expires after 30 seconds.

Local callers receive a retry message when admission is denied. Peer denial sends no terminal response,
so the original outbox request can retry within its existing 30-second lifetime. The limits are held
in memory and reset on restart or takeover. They bound this room service's work; authentication,
Minecraft's command limits, peer transport limits and match rules still apply. This is not complete
anti-cheat protection. To exercise admission on Paper/Folia, add `--admission-checks` to the recovery
script below. Its console-only diagnostic plugin calls the production service before the next global
tick; ordinary client commands remain subject to Minecraft's normal throttling.

The admission build `1173b8e10591520e3493a561e5b072a970532817e7b0b831063ed3c90d759d94`
passed 50 local checks and 20 cluster regression checks on each of Paper and Folia. Both JDKs
passed 452 tests and reproduced their frozen artifact hashes; all runtime test processes exited.
See [input-admission-20261125.json](evidence/p8/input-admission-20261125.json) for source snapshots,
build results, command logs and the exact scope. These are functional results, with no performance claim.

The same production JAR subsequently passed 29 cluster checks on each server, including actual signed
relay requests under admission pressure. A console-only test fixture holds four permits for one UUID
while the client sends commands through Velocity. Three observed retries reach that UUID's quota and
retain the identical outbox packet and committed checkpoint; another player can query the room.
Releasing the permits commits the join once, and replay is rejected by the room revision. A separate
leave request expires after its original 30 seconds; releasing capacity and replaying it cannot remove
the player. The four original packets were independently decoded and HMAC-checked against the temporary
test configuration before archiving. See [relay-admission-20261125.json](evidence/p8/relay-admission-20261125.json).
Reproduce with the proxy harness's `--arena-only --arena-cluster --arena-admission --etcd ...` options.
This extra flag compiles and installs the diagnostic plugin only in fresh test backend directories.

On 2026-11-25, Paper 1.21.11-132 and Folia 1.21.11-14 each passed 43 checks with five non-operator offline clients and the Java 21 JAR `529042eb08fa11befbaa580cc606cdfea3502be221950ed1913357fa78fac84d`. Real commands exercise UUID seats, host-only operations, locked rosters, spectator rejection, tick validation, invalid actions and immutable submissions. POSIX directory write faults cover lobby start, partial input, the final input that advances a whole turn, repeated timeout commits and room deletion. Failed writes preserve both the last checkpoint bytes and the public in-memory state; repaired writes can retry.

Three intentional SIGKILLs per server cover a partial turn, a committed turn and three consecutive failed timeout commits. All five clients remain connected at each crash. Reconnected UUIDs recover their seats and exact committed data. A pending east movement survives timeout failures and the third crash, then applies once when the remaining players submit. Old-tick replays cannot advance the match again. The final server lifecycle stops normally. Results, command transcripts and every lifecycle are archived in [commit-recovery-20261125.json](evidence/p8/commit-recovery-20261125.json), including the initial harness failure caused by unpaced commands hitting Minecraft's normal rate limit.

To reproduce, run `node scripts/arena_match_recovery_smoke.mjs --help` and supply the server/plugin JARs, bootstrapped runtime libraries, an accepted EULA file, an empty test directory and a new result path. Write faults require a non-root POSIX user. The script keeps the normal command limit and paces requests. Restoring a room restarts its 30-second turn deadline. These are local functional and process-crash checks; human play, long-duration faults, machine power loss, complete anti-cheat and cross-server behavior remain separate acceptance work.


The current peer-relay build passed Java 21/25 `clean verify` with 410 tests each, 46 Node script tests and 10 design-exchange interoperability tests per JDK. Paper/Folia each passed 26 proxy checks using the same Java 21 JAR `f678534100992763d0e29dd1af04a6f4c2aaec1233f1358e754b4751a5cf440d`: remote seats, host/spectator restrictions, notifications, stale roster replay, failed final-turn write retry, crash recovery, offline expiry, private action status and a host switching backends before stopping the room. Both servers also repeated the 43 local commit/crash checks with v2 checkpoints; the shared outbox refactor passed the 22-check Paper factory fault scenario. See [peer-relay-20261125.json](evidence/p8/peer-relay-20261125.json) for raw logs, exact hashes, intermediate attempts and limits. Reproduce the proxy scenario with the normal proxy harness arguments plus `--arena-only` on a non-root POSIX host. All owned test JVMs exited; no release or remote CI run is implied.

2026-11-25 统一房间模式已完成本机实服验证：在同一冻结 `ac0058c845c2c9531a94062abc8422fa269d4dd035a9d370f2eb4136f725a974` 构件上，Paper/Folia 普通 peer 各 26 项、统一 authority 模式各 32 项通过。包含网关本地操作拒绝、跨后端切换后单一入场、写入失败重试、进程崩溃、过期请求、网络标识不一致拒绝，以及错误角色配置保留已有房间和恢复原配置后的恢复。测试 JVM 均已退出，证据见 [network-authority-20261125.json](evidence/p8/network-authority-20261125.json)。这是受信 peer 的静态单一房间服务器，不提供复制或自动接管；离线客户端不计作真人验收。

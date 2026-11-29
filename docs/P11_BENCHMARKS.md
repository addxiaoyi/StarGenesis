# P11 Server Benchmarks

## Format-3 millisecond workload boundary: 2026-11-29

The driver records `benchmark_started_at`, `benchmark_finished_at`, `measured_duration_milliseconds` and `cleanup_started_at`. Endpoints use UTC milliseconds; `measured_duration_seconds` and periodic sample elapsed times retain fractions. The completed workload boundary is captured before final record inspection and cleanup; failures also capture it before cleanup. Completed GC summaries are selected within the inclusive start/end interval at millisecond resolution.

Whole-second rounding previously missed a valid peak at 1800.200 seconds when work ended at 1800.400, and included a shutdown peak at 1800.800 when work ended at 1800.600. Both errors reproduce with the original driver calculation. Independent auditing validates endpoint/duration agreement, sample bounds and cleanup order. Formats 1/2 retain their original recorded-window semantics; historical integer durations cannot supply missing millisecond precision.

Node34 and Python17 checks pass; 35 boundary cases agree across JavaScript/Python, and four historical reports produce identical old/new audit results. The unchanged prior Java21 artifact completed Paper/Folia short lifecycle verification with 472 six-domain transactions and 236 matching transaction records. Default 512 MiB configuration and the 480 MiB heap threshold remain unchanged. Paper's 484 MiB GC peak fails; Folia's 464 MiB short-run peak passes that run. The full default heap gate remains open: the preceding Folia 508 MiB observation occurred 5.392 seconds into its workload and remains a genuine failure. These checks establish measurement correctness, not plugin speed or new 30-minute acceptance. [Evidence](evidence/p11/benchmark-window-20261129.json), [portable audit](evidence/p11/benchmark-window-20261129-audit.json).

## UTF-8 document budget allocation: 2026-11-29

`DesignCodec` now checks the existing 262,144-byte UTF-8 budget without encoding a temporary byte array. Inputs whose UTF-16 length is at most one third of the byte limit use a safe upper bound; larger inputs count UTF-8 bytes directly. The JDK's one-byte replacement size for isolated surrogates is retained for budget ordering; parsing still rejects invalid Unicode. No format, hash or permission rule changes.

Both JDKs pass 1,487 tests. A separate JDK-encoder oracle exercises 515 boundary cases, including every UTF-16 code unit, malformed sequences, paired surrogates and the exact limit. Baseline/new21/new25 outcomes agree, as do 142 complete document cases; independent review recomputes 135 canonical documents and hashes. The initial probe fixture incorrectly assumed repeated malformed-surrogate sizes were additive; its failure and partial output are retained.

Eighteen fresh Java21 JVMs alternate old/new, new/old, old/new using 477, 9,891 and 262,144-byte inputs. Each operation warms up for at least four seconds and 500 operations, then collects five samples of at least one second and 100 operations. Values compare medians of three JVM medians. Negative time reductions mean slower execution; all pairs remain available. The shared-host measurement uses 256 MiB G1 and two active processors, with no task-owned concurrent build/test/server.

| Input | Operation | Old bytes/op | New bytes/op | Allocation reduction | Time reduction |
|---|---|---:|---:|---:|---:|
| at-limit | freshLoad | 5988464 | 5003681 | 16.4% | 2.5% |
| at-limit | freshWriteEdited | 11210960 | 9177232 | 18.1% | -6.0% |
| at-limit | reusedWriteEdited | 11210944 | 9176912 | 18.1% | 6.5% |
| program | freshLoad | 16448 | 15984 | 2.8% | 11.3% |
| program | freshWriteEdited | 27608 | 26712 | 3.2% | 4.5% |
| program | reusedWriteEdited | 27592 | 26696 | 3.2% | 13.4% |
| program-64 | editorResumeChangePreviewCheckpoint | 8789184 | 7880152 | 10.3% | 18.4% |
| program-64 | freshLoad | 382488 | 342880 | 10.4% | 14.1% |
| program-64 | freshWriteEdited | 624528 | 545584 | 12.6% | 11.1% |
| program-64 | reusedWriteEdited | 624512 | 545568 | 12.6% | 15.4% |

These are cumulative allocations, not retained/peak heap or general server speed. The exact new Java21 artifact `75fc9dfb952c01584d325ee50efbcc2a637166651bd0e4d8b9b7b4e29c3f8aca` subsequently completes Paper/Folia 180-second explicit-reserve20 checks (360/332 transactions), independent record/field/replay/conservation audits and all 48 normal-restart record/menu checks. Those short runs do not inherit the preceding artifact's 30-minute acceptance. Default heap failures and external acceptance remain open. [Evidence](evidence/p11/utf8-budget-20261129.json), [portable audit](evidence/p11/utf8-budget-20261129-audit.json).

## Format-2 GC gate and latest personal reserve20 profiles: 2026-11-29

The final benchmark outcome now includes GC observations when logging is requested. A 120-second default Folia reproduction completed 228 transactions and passed periodic sampling, but its 489 MiB pre-GC observation correctly produced `passed:false` and exit 1. A 120-second explicit reserve20 pilot completed 232 transactions with a 439 MiB pre-GC peak. Neither short check is long-run acceptance.

The unchanged codec-sharing Java21 artifact `d8cd595b7211240d69d425f49713e569db4cd0af6c93cc5b24529052512caa65` then completed two sequential 30-minute personal-storage profiles with `-XX:G1ReservePercent=20`. The original 512 MiB maximum heap, 480 MiB threshold, four offline clients, two-second work interval and 15-second metric/heap sampling remain fixed. These are shared-host runs; task-owned builds/services/tests did not overlap them.

| Configuration | Seconds | Transactions | TPS P50 | RSS peak MiB | Periodic heap peak MiB | GC peak MiB |
|---|---:|---:|---:|---:|---:|---:|
| Paper reserve20 | 1801 | 3568 | 20.0 | 1080.21 | 433.52 | 433 |
| Folia reserve20 | 1802 | 3424 | 20.0 | 1024.07 | 432.34 | 437 |

Both full-workload, periodic and GC gates pass; neither measured workload has a full GC. Independent review validates all records, transaction chains, document changes, laboratory replay and ecology hashes/conservation. The 3424 common long-run transactions match byte-for-byte; all 48 normal-restart record/menu reopenings preserve saved bytes. Paper and Folia tick metrics keep their different definitions.

Default failures remain failures. These profiles cover six personal domains on this shared host, not maximum records, factories, shared groups, inbox delivery, matches, all systems together, target hardware or humans. No Java production code changed or was rebuilt; the exact prior tested artifact/source/report binding is archived. Node36, Python13 and module-boundary checks pass. The [evidence](evidence/p11/personal-heap-gate-20261129.json), [portable audit](evidence/p11/personal-heap-gate-20261129-audit.json) and [heap plot](evidence/p11/personal-heap-gate-20261129/heap-observations.png) preserve failures and all observations.

## Design codec cache reuse: 2026-11-29

The private mapper now completes configuration once and shares type bindings across codec instances. Per-operation document trees, input validation and authorization remain independent. Java21/25 each pass 1,484 tests; all 142 compatibility cases match the baseline, including bytes and exception outcomes. The measured Java21 candidate is `d8cd595b7211240d69d425f49713e569db4cd0af6c93cc5b24529052512caa65`.

Eighteen fresh Java21 JVMs alternate old/new, new/old, old/new across 477, 9,891 and 262,144-byte inputs. Each operation warms up for at least 4 seconds and 500 operations, then collects five samples of at least 1 second and 100 operations. The heap is 256 MiB G1 with two active processors. This is a shared host with no concurrent task-owned build/server; JFR and runtime checks run separately. Values below compare medians of the three per-JVM medians; negative reductions mean an increase. Every pair is preserved in the evidence.

| Input | Operation | Allocation reduction | Time reduction |
|---|---|---:|---:|
| program | freshLoad | 92.2% | 94.6% |
| program | freshWriteEdited | 95.1% | 96.2% |
| program | reusedWriteEdited | -0.6% | 1.3% |
| program-64 | freshLoad | 33.7% | 40.6% |
| program-64 | freshWriteEdited | 46.0% | 51.7% |
| program-64 | reusedWriteEdited | 0.2% | -2.6% |
| program-64 | editorResumeChangePreviewCheckpoint | 15.5% | 21.8% |
| at-limit | freshLoad | 3.1% | 7.3% |
| at-limit | freshWriteEdited | 4.9% | 12.7% |
| at-limit | reusedWriteEdited | 0.1% | 1.8% |

The 64-node editor cycle executes real checkpoint restore, parameter change, preview and checkpoint encoding. The reused path is a control; this change does not establish a speedup for every workload or reduced peak/resident heap. Paper JFR observations sample 120 seconds after preparation: the baseline has 4,450 allocation samples, with binding-cache construction accounting for 36.2% of estimated weight attributed to plugin stacks; none of the candidate's 3,260 samples has that cache-construction stack. Sample weights are estimates, not exact allocation percentages or timing comparisons; absence of a sampled stack does not prove zero allocations.

Candidate Paper/Folia each complete a 180-second six-domain functional run (712 combined transactions), followed by normal restart and all 48 unchanged record/menu reopenings. Common 352 transaction records match across baseline Paper and both candidate servers. Candidate Folia still fails the unchanged 480 MiB periodic heap gate at 481.96 MiB; its driver exit code 1 is retained. Candidate Paper/Folia pre-GC peaks are 483/490 MiB. These bounded runs are not 30-minute acceptance; default heap failures remain open. No real settlement, human or target-hardware acceptance is claimed. [Evidence](evidence/p11/codec-sharing-20261129.json), [portable audit](evidence/p11/codec-sharing-20261129-audit.json).

## Previous-artifact personal-storage runtime evidence: 2026-11-29

The latest frozen Java 21 plugin (`1b5bc2e7efe326b8d5aefb8fc651d73aaf6e237f9392ec06bed050ba78d985c6`, production source `45e9c07`) completed two sequential default-G1 profiles on the shared host. Production code did not change in this batch. The final Java21 clean verify passed 1,483 tests in 142 suites and reproduced the exact measured JAR; 52 Node tests, 33 Python tests and module boundaries also passed.

| Default profile | Seconds / transactions | Samples / heap samples | TPS P50 | Tick metric P95 | RSS peak MiB | Periodic heap peak MiB | Pre-GC peak MiB |
|---|---:|---:|---:|---:|---:|---:|---:|
| Paper | 1,801 / 3,568 | 120 / 120 | 20 | 1.30 ms | 1,099.18 | **480.91** | **484** |
| Folia | 1,800 / 3,468 | 119 / 119 | 20 | 0.89 ms | 1,098.85 | **480.68** | **484** |

Both profiles fail the unchanged 480 MiB periodic and supplemental GC heap checks; the other metric gates pass. Paper uses the sample P95 of reported tick P95, while Folia uses the sample P95 of regional average MSPT. No full GC occurred. The [heap plot](evidence/p11/personal-server-load-20261129/heap-observations.png) retains both periodic and pre/post-GC observations. No reserve20 profile was run in this batch.

All **7,036 transactions** completed and both servers exited normally. Independent review validates 4,773 distinct long-run checkpoints, all transaction chains and final records, 3,516 document-field transitions, laboratory replay, and ecology hashes/conservation. The **3,468 common transactions** have identical persisted bytes across Paper and Folia. Both measured directories then passed normal JVM restart: all **48 record/menu reopenings** preserve file bytes and complete views, ignoring only order within capability sets. This is not crash or machine-power-loss evidence.

Two pilot-driver failures are retained: a first edit reused the initial constant and a laboratory text predicate expected a nonexistent newline; a later blueprint preview ran before client refresh after durable commit. The corrected 90-second pilot completed 176 transactions. Before any recovery server started, two waiting coordinators were terminated to correct the immutable-set display-order assumption; original plans and process results remain. Measurements were not interrupted. Seven forged-record/journal cases are rejected with recomputed journal hashes.

The [summary](evidence/p11/personal-server-load-20261129.json) and [portable audit](evidence/p11/personal-server-load-20261129-audit.json) cover 126 archive files and 5,241 runtime payloads, verified from cwd `/`; 32 recorded processes exited. The read-only review entry point is `python3 -B docs/evidence/p11/personal-server-load-20261129/audit_evidence.py docs/evidence/p11/personal-server-load-20261129`. Completed runs must not be restarted. This workload covers six personal domains with four offline clients; shared groups, factory work, inbox delivery, maximum documents, all systems together, humans, target hardware and real settlement remain outside scope.

## Personal-storage workload

Use `--workload personal-storage` with the same `server_benchmark.mjs` server, runtime, Java, output and EULA arguments. Omitting the option retains the factory workload. Four non-operator offline clients rotate the actual program, blueprint, laboratory, ecology, arena-draft and protocol-chip menus. They edit and save documents, advance simulation steps and toggle equipped chips using the normal permission, queue and persistence paths. No fixture plugin is installed.

Preparation creates 24 records before the measured window. Each measured round completes one transaction per client, with domains staggered across clients. `personal-transactions.jsonl` records initial/final identities, before/after record SHA-256, expected state, client view and transaction latency. `personal-checkpoints/` preserves the referenced records by content hash. Command pacing, disk completion and refreshed client state are observed before the next action; latency therefore includes client pacing and menu navigation, not just storage service time. The workload does not measure assembly, inbox delivery, shared groups, factories, multiplayer matches or real settlement.

The metric auditor recognizes this explicit workload separately. Its full-duration counter checks require at least 360 complete rounds (1,440 transactions), all six domain counts in the prescribed rotation, 24 prepared records, four clean clients and the existing duration, heap and telemetry gates. These are personal-workload checks and do not satisfy the factory's 72,000-tick criterion. Counter/metric review alone does not validate saved records; the run's independent record audit must also verify the journal, actual checkpoints and final files. The original 480 MiB observed-heap limit remains in force, including supplemental GC observations.

The 2026-11-29 [personal-record allocation evidence](evidence/p11/player-state-allocation-20261129.json) changes only `PlayerStateFileStore` encoding/decoding. Eighteen independent Java 21 JVMs compare two-field records with 256, 16,384 and 1,048,576 bytes per field, using three alternating old/new pairs. Each operation has four seconds of warmup (at least 500 operations), then five one-second samples (at least 100 operations), with 256 MiB G1 and `ActiveProcessorCount=2`. The median of each JVM's sample medians gives these aggregate results:

| Field bytes | Operation | Allocated bytes/op, old → new | Allocation reduction | Time reduction |
|---:|---|---:|---:|---:|
| 256 | Encode | 7,376 → 2,624 | 64.4% | 45.3% |
| 256 | Decode | 5,048 → 1,864 | 63.1% | 29.3% |
| 16,384 | Encode | 120,296 → 67,136 | 44.2% | 19.3% |
| 16,384 | Decode | 69,560 → 34,120 | 50.9% | 7.8% |
| 1,048,576 | Encode | 7,345,952 → 4,196,208 | 42.9% | 16.1% |
| 1,048,576 | Decode | 6,299,560 → 2,098,504.5 | 66.7% | 20.4% |

One large-record encode pair was 4.8% slower; all raw samples and paired medians are retained. This shared-host microbenchmark excludes I/O, worker scheduling and Minecraft. Allocation is cumulative, not resident or peak heap. Subsequent paced file-store checks used six threads and four synthetic owners on each JDK, completing 2,880 durable writes and 2,904 reads per JDK; these validate file-store consistency with synthetic fields, not feature payloads or server performance. The Java 21 artifact is `1b5bc2e7efe326b8d5aefb8fc651d73aaf6e237f9392ec06bed050ba78d985c6`. That codec batch ran no server benchmark; the later personal-storage profiles above bind the same Java 21 artifact and also fail the default heap gates. [Portable review](evidence/p11/player-state-allocation-20261129-audit.json) independently verifies 728 cases per artifact and 64 final records, including syscall fault cases.

The 2026-11-28 [factory query/retry evidence](evidence/p6/factory-query-retry-20261128.json) removes whole-world restoration and hashing from read-only status commands. The subsequent [ledger/retry evidence](evidence/p6/factory-ledger-20261128.json) fixes contribution retries after delivery and reduces mutation validation/copying overhead; its Java 21 plugin SHA-256 is `fd2030c5e9d466da24eac15df53301c9ce7ff9cc03d5e36d6d44c1edaff4456b`. Both use bounded shared-host session microbenchmarks, exclude scheduling, persistence, network and relay transport, and do not rerun or supersede the archived 30-minute server profiles below. Historical server heap failures remain recorded against their original artifacts.

`scripts/server_benchmark.mjs` runs a Paper or Folia server with the current StarGenesis plugin and four offline Mineflayer clients. By default it requires an isolated Java host; explicitly pass `--allow-concurrent-java` to measure on a shared developer host. The clients create a four-member virtual factory, query its persisted status concurrently, and advance the deterministic simulation in bounded batches. The factory has no orders, transfers or station jobs in this workload. It reaches 72,000 ticks around minute 24, then continues status queries through minute 30. The server uses the same view distance, simulation distance, JVM heap, processor count, and workload for either server kind.

The benchmark records server-reported TPS windows, tick-time distributions, process CPU time, system available memory, resident/private memory, JVM heap usage, client command latency, artifact hashes, basic OS and hardware information, an operator-supplied note about other server workloads, and the server log. It prefers Spark output and also queries native `/tps` and `/mspt` commands. For Folia, it parses median region TPS and highest-utilization-region MSPT from the native health report when global TPS output is unavailable. Each sample records its metric source and window. JVM heap is sampled at the configured memory interval. System available memory is recorded at startup and every metric sample. Results include Java process descriptions at startup, newly observed process descriptions with PIDs and first observation times, five-second observation counts, plus benchmark server PID and lifecycle times. The default monitor uses the Linux OS process inventory (`ps -ww -eo pid=,comm=,args=`), the Windows `Win32_Process` inventory, and `jcmd -l` on other platforms; a failed query is an error, never an empty baseline. By default startup refuses any pre-existing Java process and any newly observed Java process stops the run; `--allow-concurrent-java` records concurrent processes and continues while preserving process-probe failure handling and all performance thresholds. Linux process discovery includes other users and Java processes with `-XX:+PerfDisableSharedMem`, which `jcmd -l` can miss; `jcmd` remains necessary for heap sampling. An empty or malformed Linux inventory fails closed. Results mark shared-host runs explicitly; their numbers are not isolated-host comparisons. Windows exit codes above `0x7fffffff` are reported in signed form with the original value retained. Failure JSON includes elapsed time, recent client chat messages, and disconnect or error events. Measurements do not establish human usability or behavior under machine power loss.

Use an empty, unique `--directory` for every run. `--runtime-directory` must contain Paper's bootstrapped `cache`, `libraries`, and `versions` directories plus `config/paper-global.yml`. The script copies those runtime inputs, copies the Paper global configuration, and refuses to reuse a non-empty server directory. It also checks the local port before startup. The default run lasts 30 minutes, samples server metrics every 15 seconds, and samples JVM heap every 60 seconds.

Pass `--detach` to launch the benchmark worker in a detached process group. The launcher prints the worker PID and result path, then exits. Before starting Java, the worker saves a snapshot with `lifecycle: "running"` and `passed: false`; the running snapshot includes worker/server PIDs, workload start time, and is refreshed after every metric sample. After cleanup it writes `lifecycle: "completed"` with the final outcome. Each JSON replacement uses a same-directory temporary file and rename. A result file's existence is not proof of completion: if the host terminates the worker, the initial snapshot can remain. Confirm the actual worker/server process state before treating an incomplete snapshot as stopped. This keeps server lifecycle independent of the launching terminal session.

Log-write exceptions and asynchronous pipe errors are routed through the main failure and cleanup path. Every created client is registered before connection finishes, so partial connection failure still cleans up those clients. A client end, kick or runtime error before intentional cleanup aborts the run, including during idle intervals between commands; the initial connected-client count alone is not treated as sustained participation. A client cleanup exception does not prevent attempts to stop the owned server; stop timeout triggers termination and a bounded wait for process closure. The result retains the primary error and `cleanup_errors`. A cleanup failure keeps `passed` false. The regression suite uses short Node child processes and real filesystem failures to exercise these paths; it does not substitute for a Paper/Folia runtime benchmark.

```powershell
node scripts/server_benchmark.mjs `
  --kind paper `
  --server-jar .work/paper-1.21.11-132.jar `
  --plugin-jar stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar `
  --runtime-directory .work/factory-paper-cached `
  --directory .work/p11-paper-run-01 `
  --result docs/evidence/p11/paper-run-01.json `
  --java C:/path/to/java.exe `
  --port 25601 `
  --environment-note "No other Java servers were running" `
  --accept-eula
```

Run Folia separately with its matching server jar and bootstrapped runtime directory, a new empty `--directory`, another port, and a distinct result path. Do not run Paper and Folia benchmarks simultaneously when comparing measurements. Record the machine, OS, Java version, server build, plugin SHA-256, heap arguments, duration, workload, and other server activity when interpreting a comparison.

On a shared host, add `--allow-concurrent-java` and an accurate `--environment-note`. The result records the full JVM baseline and every newly observed JVM, continues to sample the original server, and applies the same TPS, tick, system memory, RSS, heap, duration, and coverage gates. A shared-host pass meets those numeric limits under the recorded activity; it does not provide an isolated Paper/Folia comparison.

A shorter `--duration-seconds` run validates the harness but does not satisfy the P11 duration gate. Folia does not expose bundled Spark commands in every configuration, so the harness falls back to native metrics and fails collection if neither path returns TPS and tick-time data.

Folia fallback TPS is the median across regions, while MSPT comes from the highest-utilization region. These aggregates differ from Paper's Spark distributions and are interpreted separately.

The initial release gate assumes the supplied four-core, 8 GiB host, four offline clients, and `-Xmx512M`. At least 80% of expected TPS, tick-time, available-memory, RSS, and heap samples must be present. TPS P50 must be at least 19, tick-time P95 at most 50 ms, available system memory at least 1,024 MiB, server RSS at most 1,536 MiB, and observed JVM heap at most 480 MiB. Paper uses server-reported tick P95 when available. Folia does not provide a region MSPT P95 distribution, so the gate uses sampled highest-utilization-region MSPT values and identifies that source in the result. These are initial project targets and can be revised when a production hardware profile is adopted.

If a run stops after collecting samples, the result still includes summary statistics and individual gate outcomes. `passed` remains false unless the requested duration, workload, sample coverage, performance and memory gates, and normal server exit all complete.

New results use `benchmark_format_version: 2`. With `--gc-log`, the final `passed` also requires
`gc_heap_gate.passed`: at least one valid completed collection summary in the measured window,
with no observed pre-collection heap above the unchanged 480 MiB limit. A missing, malformed,
duplicated or oversized GC log cannot pass. GC summaries use rounded MiB values and exclude
startup and shutdown; they supplement periodic samples. Without `--gc-log`, `gc_heap_gate` is
explicitly null and the outcome covers periodic samples only. `performance_gate` always retains
the independent periodic-sample result, including when the GC gate makes the final outcome fail.

## Export-durability candidate: completed 2026-11-28

Production source `bd88108`, Java 21 plugin SHA-256 `e3c58a28a76a6df31f7ab1b6b1001e9c3d01166169fc53179ab068de7dadd176`, completed four sequential 1,800-second profiles at **2026-11-28 00:56:34 UTC** and archive review at **00:56:35 UTC**. The queue started automatically on November 27 at 22:55:49 UTC after the preceding asynchronous-settlement measurements, archive, relocation audit and associated process exits. All scheduled queues are now complete.

The [queue plan](evidence/p11/export-candidate-benchmarks-20261127-plan.json) fixed the plugin, benchmark/numerical tools, final-state decoder and queue scripts before execution. Input checks at each stage/profile bound the run to the completed 1,171-test build, 28 native scenarios, 100 runtime checks and their archive/checkout audits. Each profile collected 119 regular samples and 30 heap samples. Four offline clients completed 720 advances and 72,000 ticks in every profile. Folia default recorded **3,596** status queries; the other three recorded **3,600** each. All satisfy the unchanged independent review threshold of at least 3,500 queries. All four servers exited normally; no profile recorded a full GC. The nine measurement processes and queue coordinator have exited.

| Profile | TPS P50 | Sampled tick metric P95 | RSS peak MiB | Periodic heap peak MiB | GC peak MiB (rounded) | Outcome |
|---|---:|---:|---:|---:|---:|---|
| Paper default | 20 | 7.3 ms | 1,013.77 | 467.67 | 485 | Periodic gate passes; supplemental heap check fails |
| Folia default | 20 | 0.22 ms | 1,003.59 | 474.93 | 484 | Periodic gate passes; supplemental heap check fails |
| Paper reserve20 | 20 | 8.0 ms | 1,019.61 | 432.95 | 434 | Periodic gate and supplemental heap check pass |
| Folia reserve20 | 20 | 0.30 ms | 959.99 | 429.67 | 437 | Periodic gate and supplemental heap check pass |

The four recorded passes apply to periodic sampling and the existing workload gates. Both default profiles exceed 480 MiB in rounded pre-GC observations, so they fail the supplemental check that all observed heap remains below the limit. The [PNG](evidence/p11/export-candidate-benchmarks-20261127/heap-observations.png) and [SVG](evidence/p11/export-candidate-benchmarks-20261127/heap-observations.svg) retain those observations. Paper uses the sample P95 of reported tick P95, while Folia uses the sample P95 of regional mean MSPT; they are different measurements. Tuned results do not replace default outcomes, and periodic passes do not erase earlier candidates' heap failures.

The [71-file archive](evidence/p11/export-candidate-benchmarks-20261127.json) and [relocation audit](evidence/p11/export-candidate-benchmarks-20261127-audit.json) preserve raw results, logs, configurations, frozen tools and overlap records. Independent review verified four final factory states and four organization rosters: 72,000 ticks, 1,000 virtual credits and 224 material mass per profile. Default/reserve20 checkpoint and roster bytes match within each server kind. Four altered-state fixtures were rejected. A relocated copy passed from cwd `/`; fabricated heap statistics and a shortened checkpoint with a recomputed valid hash were rejected after outer file hashes were recomputed.

These shared-host results bind only the recorded snapshot artifact and idle factory workload. They do not measure export writes, active factory jobs, all systems together, a real settlement provider or the differently hashed local release packages. Target hardware, human acceptance and formal release remain open; real settlement stayed disabled. Do not rerun the completed sequence, archive, figure generation or relocation scripts. The archived `portable_archive_audit.py` is the read-only review entry point.

## Asynchronous-settlement candidate: 2026-11-27

Production source `41534b0`, Java 21 plugin SHA-256 `f25f9c4799b4ca2d055b8936f6b10592bc8db217b0e5ac969567e2b7cc9a68c0`, completed four sequential 1,800-second profiles and archive review at **22:55:45 UTC**. Each recorded 119 regular samples and 30 heap samples. Four offline clients completed 720 advances, 72,000 ticks and 3,600 status queries per profile. All four servers exited normally; no profile recorded a full GC. The nine measurement processes and the queue coordinator have exited.

| Profile | TPS P50 | Sampled tick metric P95 | RSS peak MiB | Periodic heap peak MiB | GC peak MiB (rounded) | Outcome |
|---|---:|---:|---:|---:|---:|---|
| Paper default | 20 | 7.8 ms | 1,028.61 | 482.26 | 485 | Periodic and supplemental heap checks fail |
| Folia default | 20 | 0.26 ms | 990.59 | 480.16 | 484 | Periodic and supplemental heap checks fail |
| Paper reserve20 | 20 | 8.4 ms | 1,036.68 | 417.46 | 434 | Periodic gate and supplemental heap check pass |
| Folia reserve20 | 20 | 0.24 ms | 985.72 | 427.78 | 434 | Periodic gate and supplemental heap check pass |

Both default profiles exceed the unchanged 480 MiB periodic gate and supplemental heap check. All other numeric and workload gates pass. The [PNG](evidence/p11/async-candidate-benchmarks-20261127/heap-observations.png) and [SVG](evidence/p11/async-candidate-benchmarks-20261127/heap-observations.svg) preserve those observations. Paper uses the sample P95 of reported tick P95, while Folia uses the sample P95 of regional mean MSPT; they are different measurements. Tuned results do not replace default failures.

The [69-file archive](evidence/p11/async-candidate-benchmarks-20261127.json) and [relocation audit](evidence/p11/async-candidate-benchmarks-20261127-audit.json) preserve the raw results, logs, configurations, frozen tools and overlap records. Independent review verified four final factory states and four organization rosters: 72,000 ticks, 1,000 virtual credits and 224 material mass per profile. Default/reserve20 checkpoint and roster bytes match within each server kind. Four altered-state fixtures were rejected. A relocated copy passed from cwd `/`; fabricated heap statistics and a shortened checkpoint with a recomputed valid hash were rejected after outer file hashes were recomputed.

The original queue began automatically at 20:53:08 UTC, after durable-settlement review. Its tool session and the waiting export queue's session then returned exit code 143; the cause is unconfirmed. The asynchronous snapshot retained one sample at 15 measured seconds. All five associated queue/sequence/worker/JVM PIDs were confirmed absent before the two incomplete queues resumed at **20:54:59 UTC**, with unchanged frozen scripts and artifacts, independent process sessions and file-backed output. Original snapshots, logs and state remain in the [interruption record](evidence/p11/benchmark-queue-interruption-20261127-2053.json). No completed durable profile was repeated.

These results bind only the recorded asynchronous-settlement artifact and idle factory workload on the shared host. They do not measure maximum settlement-journal reads, real provider latency, the later export artifact, target hardware or human acceptance. Real settlement stayed disabled. Do not rerun the completed sequence, archive or relocation scripts; the archived `portable_archive_audit.py` is the read-only review entry point.

## Durable-settlement candidate: 2026-11-27

Production source `517c602`, Java 21 plugin SHA-256 `35b7d40222afbdc1b651bbd97e84dcaac0f5e1c00e077282b0a55364a5402512`, completed four sequential 1,800-second profiles at **20:52:57 UTC**. Each has 119 regular samples and 30 heap samples. Four offline clients completed 720 advances, 72,000 ticks and 3,600 status queries per profile. All four servers exited normally; no profile recorded a full GC. The nine measurement processes and the archive coordinator have exited.

| Profile | TPS P50 | Sampled tick metric P95 | RSS peak MiB | Periodic heap peak MiB | GC peak MiB (rounded) | Outcome |
|---|---:|---:|---:|---:|---:|---|
| Paper default | 20 | 7.7 ms | 1,027.62 | 466.24 | 485 | Periodic gate passes; GC observation exceeds 480 MiB |
| Folia default | 20 | 0.40 ms | 995.73 | 470.36 | 484 | Periodic gate passes; GC observation exceeds 480 MiB |
| Paper reserve20 | 20 | 8.1 ms | 1,024.16 | 428.35 | 434 | Periodic gate and supplemental heap check pass |
| Folia reserve20 | 20 | 0.26 ms | 977.02 | 431.83 | 438 | Periodic gate and supplemental heap check pass |

The periodic gates pass for all four profiles; both default profiles fail the supplemental check that all observed heap remains at or below 480 MiB. Those observations remain in the raw evidence and [PNG](evidence/p11/durable-candidate-benchmarks-20261127/heap-observations.png)/[SVG](evidence/p11/durable-candidate-benchmarks-20261127/heap-observations.svg) figures. Paper uses the sample P95 of reported tick P95, while Folia uses the sample P95 of regional mean MSPT; they are different measurements. The reserve20 results do not replace default outcomes.

The [74-file archive](evidence/p11/durable-candidate-benchmarks-20261127.json) and [relocation audit](evidence/p11/durable-candidate-benchmarks-20261127-audit.json) preserve raw results, logs, configurations, frozen tools and overlap records. Independent review verified four final factory states and four organization rosters. Each final factory has 72,000 ticks, 1,000 virtual credits and 224 material mass. Default/reserve20 checkpoint and roster bytes match within each server kind. Four altered-state fixtures were rejected. A relocated copy passed from cwd `/`; fabricated heap statistics and a shortened checkpoint with a recomputed valid hash were rejected after outer file hashes were recomputed.

These results apply only to the recorded durable-settlement artifact and idle factory workload on the shared host. They do not measure the later asynchronous-settlement or export artifacts, target hardware, active factory jobs, physical power loss or human acceptance. Real settlement stayed disabled. The completed sequence and archive scripts must not be restarted.

## Previous frozen candidate: 2026-11-27

The previous frozen production candidate `f1fc750`, Java 21 plugin SHA-256 `c5c6a02af6820af44e655241350907ba805bdcca1dc4990e18ab53f929682cc9`, completed all four sequential 1,800-second profiles at **16:18:34 UTC**. Each recorded **119** regular samples and **30** heap samples, with four offline clients completing **720** advances, **72,000** ticks and **3,600** status queries. Every server exited normally; the coordinator, four workers and four servers have exited. No profile recorded a full GC. The later `9af3dd3` personal-state and `f17a7f4` relay-outbox durability changes have no performance result; these factory runs do not measure their additional synchronous directory flushes, including source outbox reads, retries and response cleanup.

| Profile | TPS P50 | Sampled tick metric P95 | RSS peak MiB | Periodic heap peak MiB | GC peak MiB (rounded) | Outcome |
|---|---:|---:|---:|---:|---:|---|
| Paper default | 20 | 1.1 ms | 1,028.25 | 482.25 | 484 | Periodic heap gate fails; original failure retained |
| Folia default | 20 | 0.58 ms | 1,001.66 | 468.01 | 484 | Periodic gate passes; GC observation exceeds 480 MiB |
| Paper reserve20 | 20 | 1.2 ms | 1,032.63 | 430.27 | 433 | Periodic gate and supplemental heap check pass |
| Folia reserve20 | 20 | 0.47 ms | 986.49 | 427.87 | 436 | Periodic gate and supplemental heap check pass |

All other numeric and coverage gates pass. Paper uses the sample P95 of reported tick-duration P95; Folia uses the sample P95 of regional mean MSPT. These are different measurements. Periodic heap observations and rounded pre-GC observations are reported separately: Folia's default periodic pass does not establish that all observed heap remained below 480 MiB. Explicit reserve20 results do not replace default outcomes or change the unchanged 512 MiB heap ceiling and acceptance limits.

The [77-file archive](evidence/p11/candidate-benchmarks-20261127.json) contains raw results, worker/server/GC logs, configurations, frozen tools, the [PNG heap figure](evidence/p11/candidate-benchmarks-20261127/heap-observations.png) and [SVG figure](evidence/p11/candidate-benchmarks-20261127/heap-observations.svg). The portable audit independently recomputes all metrics and verifies the summary against the raw files, sequence, frozen tool hashes and manifest.

An independent Python decoder also verifies four final factory states and four organization rosters: exact offline members, 72,000 ticks, canonical state hashes, 1,000 total virtual credits and 224 total material mass. Default and reserve20 checkpoint/roster bytes match within each server kind; Paper and Folia use different client UUIDs. Four altered copies are rejected, including shortened progress or extra credit with a recomputed valid hash. This verifies final persisted state, not an intermediate command replay. The benchmark measures idle factory restoration/persistence and queries; production orders, active stations and simultaneous load on all other systems are outside its scope.

The shared Linux host retained other services and development jobs. Runtime JVM observations and supplemental overlap records include release builds, mTLS tests, the 120-round storage endurance run, Java 25 console smoke checks, local audits and Git operations. `ActiveProcessorCount=4` is not a four-core resource limit, and this host is not the target four-core/8 GiB machine. Isolation, target hardware, human usability, physical power loss and long-term leak freedom remain unverified. Real settlement stayed disabled. Separate [Java 25 runtime evidence](evidence/p11/candidate-java25-runtime-20261127.json) covers console lifecycle only and adds no Java 25 performance result.

The sequence is complete; do not restart it or rerun its fresh-destination archive script. Read-only portable review, including from a relocated copy, uses:

```sh
python3 docs/evidence/p11/candidate-benchmarks-20261127/portable_archive_audit.py \
  docs/evidence/p11/candidate-benchmarks-20261127.json
```

The sections below preserve older artifact measurements and diagnostics. Their results apply to their recorded hashes.

## Linux validation on 2026-11-25

Paper and Folia each completed a 90-second shared-host pilot with four clients and all numeric/coverage checks passing for that requested interval. These pilots validate collection only. See `docs/evidence/p11/linux-shared-pilots-20261125.json`. The Linux OS inventory also passed a real default-mode preflight: it detected concurrent Java workloads, including JVMs with disabled performance shared memory, and rejected startup with no benchmark JVM, clients or samples. See `docs/evidence/p11/linux-process-isolation-20261125.json`. The operator requested local-only measurements and deferred isolated-host acceptance; shared-host measurements must retain that distinction.

## Linux 30-minute shared-host results

Three runs completed sequentially on 2026-11-25. [Default-profile results and file hashes](evidence/p11/linux-shared-long-20261125.json) retain both original outcomes. The [Folia G1 reserve 20% result](evidence/p11/linux-shared-g1-reserve20-20261125.json) separately records the subsequent pass, full samples, server and GC logs, actual JVM flags and an independent audit. Folia's default heap failure is preserved.

| Profile | Duration | TPS P50 | Tick gate value | RSS maximum | Observed heap maximum | Outcome |
|---|---:|---:|---:|---:|---:|---|
| Paper 1.21.11-132, default G1 | 1,800 s | 20 | 1.3 ms | 1,041.3 MiB | 469.7 MiB | Pass on shared host |
| Folia 1.21.11-14, default G1 | 1,800 s | 20 | 0.5 ms | 1,015.9 MiB | 483.8 MiB | Fail: heap exceeds 480 MiB |
| Folia 1.21.11-14, G1 reserve 20% + GC log | 1,800 s | 20 | 0.39 ms | 957.7 MiB | 432.1 MiB | Pass on shared host |

Each run collected 119 of 120 expected regular samples and all 30 expected heap samples, exceeding the 80% coverage requirement. All four clients remained connected until intentional cleanup; each run completed 3,600 status queries, 720 persisted advances and 72,000 simulation ticks, then shut down normally with exit code 0 and no cleanup errors. Advances stop at the existing 72,000-tick simulation limit (about minute 24); status queries continue for the full 30 minutes. This exercises the P6 factory workload, not all plugin features simultaneously.

![Heap observations for the three completed shared-host runs, with the unchanged 480 MiB gate](evidence/p11/linux-shared-heap-20261125.png)

The machine is an AMD Ryzen 9 9950X with 32 logical processors and 98,710,425,600 bytes of RAM, running Linux 7.0.0-28 and Ubuntu OpenJDK 21.0.10. The JVM uses `-Xms128M -Xmx512M -XX:ActiveProcessorCount=4 -XX:+UseG1GC`; `ActiveProcessorCount` controls JVM sizing, not CPU affinity or a four-core resource quota. Other Minecraft services and builds remained active. This larger shared machine does not validate the initial four-core, 8 GiB release host. The common plugin SHA-256 is `488a187473743e2ea07524d770ad05158ba1ee8696dd2cc73f040b710c822e7f`; the default-run harness is the version in commit `162049d` (SHA-256 `66bb12553907d57d2da734b38f9bfff6812f2854146beda1f080071b52b1d9ee`).

Paper's table value is the nearest-rank P95 of the sampled Spark window P95 values. Folia's value is the nearest-rank P95 of sampled highest-utilization-region mean MSPT; it is not a per-tick P95 distribution. These sources and the shared-host activity prevent a direct speed comparison. Heap values are the original periodic `jcmd GC.heap_info` observations; no forced GC or post-GC substitution is used for the gate. The system-memory field uses Node's `os.freemem()` (free RAM on Linux), without adding reclaimable filesystem cache. Isolated-host acceptance, human acceptance and formal release remain open; real settlement remains disabled.

To recheck the archived sample summaries and gate decisions without starting a server:

```sh
node --input-type=module - <<'JS'
import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { summarizeBenchmarkSamples, evaluatePerformanceGate } from './scripts/server_benchmark.mjs'
for (const path of [
  'docs/evidence/p11/linux-shared-long-20261125/paper.json',
  'docs/evidence/p11/linux-shared-long-20261125/folia.json',
  'docs/evidence/p11/linux-shared-g1-reserve20-20261125/folia.json'
]) {
  const result = JSON.parse(readFileSync(path))
  const summary = summarizeBenchmarkSamples(result.samples)
  assert.deepEqual(summary.performance, result.performance)
  assert.deepEqual(evaluatePerformanceGate(summary.performance, {
    durationSeconds: result.requested_duration_seconds,
    sampleSeconds: result.sample_interval_seconds,
    memorySampleSeconds: result.memory_sample_interval_seconds
  }), result.performance_gate)
  console.log(path, 'recorded outcome:', result.passed)
}
JS
```

Matching the recorded failure is a successful evidence check; it does not turn that run into a pass. The accompanying audit also independently recomputed the nearest-rank statistics and checked continuous client participation, workload completion, normal exit and disabled settlement.

## Portable offline audit

The later frozen P5 artifact `79b6418712a451baebb3b768915fb8686056b1918cbe96b38d5589e8363959f2` completed all four sequential 1,800-second profiles. The [complete P5 baseline archive](evidence/p11/p5-baseline-shared-20261125.json) contains raw results, server/GC logs, independent recomputation, portable audits and heap plots. Every run has 119 regular samples, 30 heap samples, the complete four-client workload and normal server shutdown.

| Frozen P5 profile | TPS P50 | Tick gate value | RSS maximum | Sampled heap maximum | GC heap peak (rounded) | Outcome |
|---|---:|---:|---:|---:|---:|---|
| Paper default | 20 | 1.2 ms | 1,010.3 MiB | 479.9 MiB | 485 MiB | Periodic gate passes; supplemental GC observation exceeds 480 MiB |
| Folia default | 20 | 0.51 ms | 980.5 MiB | 483.2 MiB | 484 MiB | Heap gate fails |
| Paper reserve20 | 20 | 1.3 ms | 1,025.0 MiB | 424.0 MiB | 434 MiB | Periodic gate and supplemental heap check pass |
| Folia reserve20 | 20 | 0.75 ms | 1,010.6 MiB | 429.0 MiB | 438 MiB | Periodic gate and supplemental heap check pass |

These remain shared-host results. Other Minecraft services were retained; short-lived organization-signer validation overlapped Folia reserve20, and P9 Maven verification overlapped Paper reserve20. The archive records this additional activity explicitly. The two tuned runs had no full GC. Their numerical outcomes do not certify the subsequent P8/P10 or P9 recovery artifacts, target hardware, isolation or long-term leak freedom. Paper/Folia tick metrics retain the different definitions above. Isolated acceptance remains deferred as requested.

The frozen P9 recovery artifact `7fb11563d7a38cb42828380fd362d2249968b6c4a39611a31f5f01035b37cec8` subsequently completed its four sequential 1,800-second profiles. The [P9 recovery archive](evidence/p11/recovery-build-shared-20261125.json) preserves the two default failures and two tuned passes, independent recomputation and portable audits. Each run has 119 regular samples, 30 heap samples, four clients, 3,600 queries, 720 advances and 72,000 simulated ticks; all server JVMs exited normally, and all owned worker processes have exited.

| Frozen P9 profile | TPS P50 | Tick gate value | RSS maximum | Sampled heap maximum | GC heap peak (rounded) | Outcome |
|---|---:|---:|---:|---:|---:|---|
| Paper default | 20 | 1.2 ms | 1,044.8 MiB | 483.9 MiB | 484 MiB | Heap gate fails |
| Folia default | 20 | 0.53 ms | 973.6 MiB | 481.9 MiB | 506 MiB | Heap gate fails |
| Paper reserve20 | 20 | 1.5 ms | 1,021.1 MiB | 432.7 MiB | 434 MiB | Periodic gate and supplemental heap check pass |
| Folia reserve20 | 20 | 0.56 ms | 988.9 MiB | 433.0 MiB | 439 MiB | Periodic gate and supplemental heap check pass |

Only the heap gate fails in the default profiles; the original outcomes remain unchanged. None of the four measured workloads recorded a full GC. Unrelated Minecraft services, development Maven/signing JVMs, the before/after ledger JFR diagnostics and relay-ingress runtime checks overlapped this queue. The [supplemental activity and process review](evidence/p11/recovery-build-shared-20261125/completion-review.json) records these overlaps. This shared-host evidence applies only to the P9 artifact above; it does not certify the later ledger or ingress builds, isolation, target hardware or leak freedom.

`scripts/audit_benchmark_evidence.py` independently recomputes the current harness's summaries and fixed numeric/coverage limits using Python's standard library. It checks sample ordering, recorded outcomes, the four clients' cleanup events, normal exit and the original full workload. It reads only the explicitly supplied files, so it can audit an archived run on another machine without using absolute paths embedded in its JSON or checking unrelated local PIDs.

```sh
python3 scripts/audit_benchmark_evidence.py \
  --result docs/evidence/p11/linux-shared-g1-reserve20-20261125/folia.json \
  --gc-log docs/evidence/p11/linux-shared-g1-reserve20-20261125/folia-gc.log \
  --expected-plugin-sha256 488a187473743e2ea07524d770ad05158ba1ee8696dd2cc73f040b710c822e7f \
  --output folia-offline-audit.json
```

Select the actual archived GC filename; `--gc-log` is optional. `--expected-result-sha256` can additionally pin the raw JSON against an independently retained manifest. The output path must be new. Exit code 0 means the supplied evidence is internally consistent, including when its recorded performance outcome is a failure. It does not certify hardware isolation, a live process state or authentic provenance by itself.

The report separately exposes `recorded_run_passed`, `full_workload_sample_gate_passed` and `all_observed_heap_at_most_480_mib`. The last field includes GC heap summaries during the measured interval; it is null when no GC log was supplied. A passing periodic sample gate can coexist with a GC observation above 480 MiB. For format 2 with GC logging, the auditor requires the explicitly supplied log, recomputes `gc_heap_gate`, checks its agreement with the recorded JVM arguments and requires both heap checks for the final outcome. Historical results without a format marker retain their original periodic-only outcome semantics. A supplied GC log with no matching measured-window summaries fails the audit instead of silently claiming a clean heap. Rounded GC values remain supplementary observations, not replacements for periodic samples or a changed threshold.

The [offline audit evidence](evidence/p11/offline-auditor-20261125.json) records eight passing tests and six consistent historical/current run reviews, preserving the default-profile failures and the distinction between periodic heap samples and GC peaks. Its newer P5 runs use frozen JAR `79b6418712a451baebb3b768915fb8686056b1918cbe96b38d5589e8363959f2`; they do not certify the later P8/P10 plugin build.

Run its regression checks with `python3 -m unittest discover -s scripts -p test_audit_benchmark_evidence.py -v`. The tests include recorded failures, tampered limits/summaries, missing samples, wrong artifact pins, client failures and GC events outside the measurement window. The CI and release verification jobs include these checks.

## Explicit G1 memory tuning

`--g1-reserve-percent 20` sets `-XX:G1ReservePercent=20` for a recorded tuning run. The default omits this flag and retains the JVM default. Allowed explicit values are 10..50. `--gc-log` writes JVM GC events to `benchmark-gc.log` in the new server directory. Neither option changes `-Xmx512M`, workload, duration, sampling or any performance threshold. Keep default failures and tuned results separately; a tuned pass does not retroactively pass the default profile. JVM arguments and the explicit reserve percentage are recorded in every result.

The first Linux Folia 30-minute default run observed 483.8 MiB of heap at 1,155 seconds, above the unchanged 480 MiB gate. Later samples returned to lower heap usage; that alone does not establish a memory leak or its absence. The subsequent explicit reserve-space run with GC logging passed the same gates with a 432.1 MiB observed heap peak. It ran from `2026-11-25T09:42:38.807Z` for 1,800 seconds and exited normally at `10:12:39.541Z`. Its harness is commit `5827955`, SHA-256 `61319f02ef7752b496bc53109e6d522cf146bc55b474748dc539afbcec1a2f92`.

During the measured workload, the GC log contains 109 young-collection summaries, no full collections, and no `To-space exhausted` messages. The largest rounded pre-collection heap in those summaries is 434 MiB; young-collection pause P95 is 3.051 ms. These supplementary GC observations do not replace the periodic heap gate and do not establish long-term leak freedom. See [GC review](evidence/p11/linux-shared-g1-reserve20-20261125/gc-review.json). The two Folia runs used different explicit JVM settings and encountered different shared-host activity; this single tuned pass establishes only the recorded local outcome.

To reproduce that explicit profile, use the normal Folia command with `--duration-seconds 1800 --g1-reserve-percent 20 --gc-log`, a new directory and result path. Add `--allow-concurrent-java` only when intentionally recording a shared-host result, with an accurate environment note. Keep the default and tuned profiles distinct during later isolated acceptance; the script's default remains unchanged. Node regression tests covering the new options pass all 39 cases; their log is included with the tuned evidence.

## Ledger identifier allocation diagnostic (2026-11-25)

Repeated `String.matches` calls compiled the same identifier pattern during ledger reads, initialization and checkpoint copies. The current implementation checks the same bounded ASCII grammar directly. Grammar equivalence, Unicode and length boundaries, invalid-transfer atomicity and restore/replay behavior are covered; Java 21/25 each pass 454 tests and 28 signing/interoperability checks. Each JDK's old/new JAR entry comparison changes only `ConservingResourceLedger.class`.

The [diagnostic archive](evidence/p11/ledger-name-allocation-20261125.json) pairs frozen Java 21 JAR `1173b8e10591520e3493a561e5b072a970532817e7b0b831063ed3c90d759d94` with optimized JAR `b535b3985e64a96ff75248a0815d853d2edd03bd24c3bfddbcdf0912cbfc22a4`. Each Paper run lasts 300 seconds with the same four clients, 150 advances, 15,000 ticks, 600 status requests, JVM settings, server/backend and JFR profile. Only allocation events within the measured workload are analyzed. Extraction prints up to 128 frames; the JFR tool's default five-frame display hides deeper plugin callers.

| Observation | Before | After |
|---|---:|---:|
| Allocation samples | 10,856 | 3,716 |
| All sampled allocation weight | 4,425,331,216 bytes | 1,701,180,640 bytes |
| Weight with a plugin stack frame | 3,039,336,280 bytes | 404,711,112 bytes |
| Weight first attributed to ledger name validation | 2,680,431,856 bytes | 0 bytes |
| Periodic heap maximum | 464.8 MiB | 414.6 MiB |
| Rounded pre-GC heap maximum | 484 MiB | 484 MiB |

These weights are JFR sampling estimates, not exact allocated bytes or retained heap. The observed plugin-frame weight drops by about 86.7%, and the replaced validation hotspot no longer appears in the after sample. This is one short pair on a shared host with different background activity, including the ongoing frozen P9 benchmark; it does not establish a general performance percentage, a fixed default heap gate, leak freedom or isolated acceptance. Both runs exit normally and pass their periodic numeric checks, while the independent auditor rejects full-duration acceptance and reports GC observations above 480 MiB.

The archive preserves build/signing logs, source files, JAR hashes and entry differences, JFR settings/launchers, measured allocation CSVs, server/GC logs and independent audits. Original recordings and full JFR JSON remain local. The initial diagnostic analyzer incorrectly expected 120 advances; its failure and correction to the actual 150-advance workload are retained. The benchmark and recorded workload were unchanged. The archived `audit-allocation-csv.py` accepts explicit `--csv`, `--analysis`, `--result` and new `--output` paths and independently recomputes the allocation totals without JFR or the original host. It also rejects a deliberately altered aggregate.

The optimized Java 21 JAR completed its separate four-profile 30-minute queue at 18:03 UTC. Every profile has 119 regular samples, 30 heap samples, four clients, 72,000 simulated ticks and a normal server exit. The sequence worker and all four owned server JVMs have exited; all four portable audits agree with the raw evidence. The [completed archive](evidence/p11/ledger-name-build-shared-20261125.json) contains 44 files, including the frozen auditor, raw samples, GC logs, heap plots and completion review.

| Profile | Periodic heap peak (MiB) | GC peak (MiB, rounded) | Original sample gate | All observed heap ≤480 MiB |
|---|---:|---:|---|---|
| Paper default | 476.7 | 484 | Pass | No |
| Folia default | 482.4 | 484 | Fail: heap | No |
| Paper reserve20 | 430.2 | 434 | Pass | Yes |
| Folia reserve20 | 428.8 | 440 | Pass | Yes |

The default heap-margin issue remains. The reserve20 results are specific to frozen artifact `b535b3985e64a96ff75248a0815d853d2edd03bd24c3bfddbcdf0912cbfc22a4` and the recorded configuration. Thirteen archived activity snapshots document overlapping ingress/source-admission work, quorum-read builds and runtime, 60-round takeover endurance, factory/ecology admission and the latest protocol queue regressions. Other Minecraft services remained active. This is a shared-host result, with no isolated-hardware or human acceptance.

The archived auditor can recompute a profile without the original absolute paths or a running server:

```sh
python3 docs/evidence/p11/ledger-name-build-shared-20261125/portable-auditor.py \
  --result docs/evidence/p11/ledger-name-build-shared-20261125/folia-reserve20.json \
  --gc-log docs/evidence/p11/ledger-name-build-shared-20261125/folia-reserve20-gc.log \
  --expected-plugin-sha256 b535b3985e64a96ff75248a0815d853d2edd03bd24c3bfddbcdf0912cbfc22a4
```

The newer ingress, source-admission, quorum-read, factory target, shared ecology and protocol task queue artifacts are outside this performance queue. Current protocol JAR `eccf5e615a6f2a1a0289a1dfd985f058b96a05d396119a401c44b4a5ce70bc19` passes 492 tests and 28 signing/interoperability checks on each JDK, plus 236 Paper/Folia runtime checks; these do not establish performance acceptance.

The frozen protocol-task queue completed all four sequential 30-minute profiles at 20:05:45 UTC on 2026-11-25. It used JAR `eccf5e615a6f2a1a0289a1dfd985f058b96a05d396119a401c44b4a5ce70bc19`, after checking its 236 runtime checks and the preceding ledger queue archive. Every profile recorded 119 regular samples, 30 heap samples and four clients completing 72,000 factory ticks. All four portable audits agree with the raw outcomes; the coordinator, workers and server JVMs have exited.

| Profile | TPS P50 | Sampled tick metric P95 | RSS peak MiB | Periodic heap peak MiB | GC peak MiB (rounded) | Outcome |
|---|---:|---:|---:|---:|---:|---|
| Paper default | 20 | 0.9 ms | 1,020.22 | 474.50 | 484 | Periodic gate passes; GC peak exceeds 480 MiB |
| Folia default | 20 | 0.51 ms | 1,018.02 | 482.17 | 485 | Periodic heap gate fails; original failure retained |
| Paper reserve20 | 20 | 1.2 ms | 1,032.27 | 428.17 | 433 | Periodic gate and supplemental heap check pass |
| Folia reserve20 | 20 | 0.47 ms | 1,019.06 | 432.80 | 433 | Periodic gate and supplemental heap check pass |

Paper uses the sample P95 of the server's reported tick-duration P95. Folia uses the sample P95 of the reported regional mean MSPT; it is not a tick-level P95. GC peaks are rounded pre-collection observations within the measured interval. None of the four runs recorded a full GC. Passing the periodic gate does not imply that every observed heap value stayed below 480 MiB, as Paper default demonstrates.

The [42-file archive](evidence/p11/protocol-task-build-shared-20261125.json) includes the original samples, server/GC logs, independent summaries, [heap curves](evidence/p11/protocol-task-build-shared-20261125/heap-observations.png), frozen scripts, portable auditors and post-run completion review. Eleven supplemental activity records cover factory, settlement, protocol, arena, trust, review, published-design, signed-archive, ecology, arena-directory and factory-path work overlapping this queue. Other Minecraft services also remained running. This is a shared-host offline-client result, with real settlement disabled; it does not certify later storage artifacts, isolated target hardware, human usability or long-term leak freedom.

`.work/p11-protocol-tasks-sequence-20261125.json` is complete. Do not restart the completed queue or modify its frozen runner, tools or JAR. Reproduce an individual numerical audit from the archive without starting a server:

```sh
python3 docs/evidence/p11/protocol-task-build-shared-20261125/portable-auditor.py \
  --result docs/evidence/p11/protocol-task-build-shared-20261125/folia-reserve20.json \
  --gc-log docs/evidence/p11/protocol-task-build-shared-20261125/folia-reserve20-gc.log \
  --expected-plugin-sha256 eccf5e615a6f2a1a0289a1dfd985f058b96a05d396119a401c44b4a5ce70bc19
```

The later shared-outbox path artifact `1ef1ed79b576116ccc63e4463b8449347033a42b6d9043d5e846adf60ee33608` passes 699 repository tests per JDK and 396 functional Paper/Folia checks across protocol, factory and standalone arena. Its [path-recovery evidence](evidence/p4/relay-storage-paths-20261125.json) is separate from the completed frozen performance queue. No benchmark outcome is transferred to this newer artifact.

The later review-path artifact `1190f247a064c376f879d4e63eb50b25f12783fbdcc9c4c662de03a1c569cdca` passes 740 repository tests per JDK and 416 functional Paper/Folia checks. Its [review-path evidence](evidence/p7/review-storage-paths-20261125.json) covers preserved submissions/decisions and retry after directory or record replacement, with six normal server lifecycles. The frozen P11 runs had already completed; this artifact has no performance result.

import json
from run import ROOT, WORK

r = json.loads((WORK / 'portable-audit-result.json').read_text()); assert r['evidence_consistent']
evidence = ROOT / 'docs/evidence/p11'
paper, folia = r['profiles']['paper-reserve20'], r['profiles']['folia-reserve20']
total = paper['transactions'] + folia['transactions']
summary = dict(date='2026-11-29', phase='P11', artifact=r['artifact'],
    production_source='548902ec76731df0258ed4e6f08166c81fe81b8c',
    change='Benchmark format 2 includes the optional GC heap gate in the final outcome; fixed 480 MiB threshold.',
    status='Latest plugin passes the recorded explicit reserve20 personal workload on a shared host; default failure retained.',
    runtime=r['profiles'], common_transactions_identical=r['common_transactions_identical'],
    common_long_transactions_identical=r['common_long_transactions_identical'], restart_records_verified=48,
    validation=dict(node_tests=36, python_audit_tests=13, existing_java_tests=1484,
                    java_build_reused=True, new_java_build=False, module_boundaries=True),
    archive='personal-heap-gate-20261129/', audit='personal-heap-gate-20261129-audit.json',
    audit_command='python3 -B docs/evidence/p11/personal-heap-gate-20261129/audit_evidence.py docs/evidence/p11/personal-heap-gate-20261129',
    limitations=['Shared host, four offline clients, six personal storage domains; no target hardware or human acceptance.',
                'Default G1 still exceeds 480 MiB; explicit reserve20 results do not replace default results.',
                'No shared-factory, inbox, match, maximum-payload or all-systems-concurrent workload in these profiles.',
                'No real settlement, deployment, push or publication. P9 released API and external identities remain unavailable.'])
(evidence / 'personal-heap-gate-20261129.json').write_text(json.dumps(summary, ensure_ascii=False, indent=2) + '\n')
(evidence / 'personal-heap-gate-20261129-audit.json').write_text(json.dumps(r, ensure_ascii=False, indent=2) + '\n')
rows = '\n'.join(f"| {kind} reserve20 | {d['duration_seconds']} | {d['transactions']} | {d['tps_p50']} | {d['rss_peak_mib']:.2f} | {d['periodic_heap_peak_mib']:.2f} | {d['gc_peak_mib']} |"
                 for kind, d in [('Paper', paper), ('Folia', folia)])
status = f'''## 当前验证：GC 最终判定与显式 reserve20 长测

2026-11-29 修复基准只按周期采样决定最终 `passed` 的缺口。新结果格式2启用 `--gc-log` 时，原480MiB门同时约束周期采样和测量窗口内GC峰值；缺失/损坏/重复/超预算日志不放行。离线Python审计独立重算并兼容历史格式。新增3项Node与4项Python回归，相关36/13项通过。生产Java未改，沿用上轮精确JAR `{r['artifact']}` 及双JDK各1,484项结果。

默认Folia120秒228事务复现“周期通过、GC489MiB超限”，最终正确失败；reserve20试跑120秒232事务、GC439MiB通过。随后最新构件以 `-XX:G1ReservePercent=20`、原512MiB堆、原480MiB门完成以下顺序长测：

| 配置 | 秒 | 事务 | TPS P50 | RSS峰值MiB | 周期堆峰值MiB | GC峰值MiB |
|---|---:|---:|---:|---:|---:|---:|
{rows}

两端完整负载、周期和GC门全部通过，无Full GC。独立核验全部事务链、文档字段、实验室重放及生态hash/守恒，长测共同{r['common_long_transactions_identical']}事务字节一致；正常重启48记录/菜单不改存档。默认配置仍失败，调优结果不覆盖默认结论；共享主机结果不等于目标硬件、最大载荷或真人验收。见[证据](evidence/p11/personal-heap-gate-20261129.json)、[审计](evidence/p11/personal-heap-gate-20261129-audit.json)和[堆曲线](evidence/p11/personal-heap-gate-20261129/heap-observations.png)。

StarCore GitHub main/releases/tags再次只读复核未变，仍无固定发布API。真实结算继续关闭；全部阶段尚未完成。

'''
p = ROOT / 'docs/PHASE_STATUS.md'; value = p.read_text(); marker = '## 当前验证：设计编解码器共享类型缓存'; assert marker in value
p.write_text(value.replace(marker, status + '## 前一代码改进：设计编解码器共享类型缓存', 1))

handoff = f'''## 当前已完成的GC门与个人reserve20长测

工作目录 `.work/personal-heap-gate-20261129`，基线 `548902e`，生产未改。最新Java21 JAR `{r['artifact']}` 固定；生产399份源码和上一轮1,484项/142套构建报告重新按hash绑定，没有重复构建。只改benchmark和独立auditor及对应测试/文档。

新 `benchmark_format_version:2`：启用GC日志则最终passed同时依赖周期与GC原480MiB门。`performance_gate`保留周期结论，`gc_heap_gate`给出有效摘要数/Full GC数/四舍五入峰值。缺失、损坏、重复、超64MiB日志拒绝放行。未启用日志明确null，只计周期范围。Python独立核验格式/参数/摘要和最终结果；无格式历史维持原语义。历史三份上一轮结果在内存转换为格式2并与Node计算对照，原文件未改。相关Node36、Python13及模块边界通过。

已完成默认Folia短测120秒/228事务：周期通过但GC489MiB，因此exit1。reserve20试跑120秒/232事务GC439MiB通过。后续Paper/Folia各30分钟显式reserve20合计{total}事务，周期/GC/完整负载全部通过，无Full GC。Paper周期/GC峰值{paper['periodic_heap_peak_mib']:.2f}/{paper['gc_peak_mib']}MiB，Folia{folia['periodic_heap_peak_mib']:.2f}/{folia['gc_peak_mib']}MiB。TPS P50均20，tick定义不同见证据。没有任务自身并发构建/服务/测试，其他共享主机活动仍记录。

独立审计核对全部四次运行，两个长测共同{r['common_long_transactions_identical']}事务字节相同、四次共同{r['common_transactions_identical']}事务相同；真实记录/文档hash/字段/实验室重放/生态守恒均复核。两端正常重启各24记录/菜单字节不变。短测、长期、重启不替代机器断电/最大载荷/真人或目标硬件。默认配置失败仍开放，调优结果不转授默认或工厂/共享生态/对局全系统。

归档{r['files']}文件、runtime tar {r['runtime_files']}载荷，便携审计cwd `/`通过；{r['recorded_processes_exited']}个归档进程及归档/审计均退出，工具会话全部收取。无待观察任务，**不要重启已完成sequence/finalize或重跑测量**。只读复核：`{summary['audit_command']}`。见[证据](evidence/p11/personal-heap-gate-20261129.json)、[审计](evidence/p11/personal-heap-gate-20261129-audit.json)。

本轮StarCore GitHub main仍 `f769e62799e769a18fe51305b545869a17f80cd1`、releases空、tags仅latest，见[p9复核](evidence/p9/upstream-release-recheck-20261129.json)。用户已确认外部资源暂缺，不重复索要；生产adapter、业务授权、真实审核身份/真人/目标硬件及正式发布仍开放，真实结算关闭。没有推送、部署或发布，整体goal active。

'''
p = ROOT / 'docs/DEVELOPMENT_HANDOFF.md'; value = p.read_text(); marker = '## 当前已完成的设计映射器复用'; assert marker in value
pending = '## 正在执行：个人reserve20长期验证'
if pending in value:
    before, tail = value.split(pending, 1)
    value = before + marker + tail.split(marker, 1)[1]
p.write_text(value.replace(marker, handoff + '## 前一批已完成的设计映射器复用', 1))

benchmark = f'''## Format-2 GC gate and latest personal reserve20 profiles: 2026-11-29

The final benchmark outcome now includes GC observations when logging is requested. A 120-second default Folia reproduction completed 228 transactions and passed periodic sampling, but its 489 MiB pre-GC observation correctly produced `passed:false` and exit 1. A 120-second explicit reserve20 pilot completed 232 transactions with a 439 MiB pre-GC peak. Neither short check is long-run acceptance.

The unchanged codec-sharing Java21 artifact `{r['artifact']}` then completed two sequential 30-minute personal-storage profiles with `-XX:G1ReservePercent=20`. The original 512 MiB maximum heap, 480 MiB threshold, four offline clients, two-second work interval and 15-second metric/heap sampling remain fixed. These are shared-host runs; task-owned builds/services/tests did not overlap them.

| Configuration | Seconds | Transactions | TPS P50 | RSS peak MiB | Periodic heap peak MiB | GC peak MiB |
|---|---:|---:|---:|---:|---:|---:|
{rows}

Both full-workload, periodic and GC gates pass; neither measured workload has a full GC. Independent review validates all records, transaction chains, document changes, laboratory replay and ecology hashes/conservation. The {r['common_long_transactions_identical']} common long-run transactions match byte-for-byte; all 48 normal-restart record/menu reopenings preserve saved bytes. Paper and Folia tick metrics keep their different definitions.

Default failures remain failures. These profiles cover six personal domains on this shared host, not maximum records, factories, shared groups, inbox delivery, matches, all systems together, target hardware or humans. No Java production code changed or was rebuilt; the exact prior tested artifact/source/report binding is archived. Node36, Python13 and module-boundary checks pass. The [evidence](evidence/p11/personal-heap-gate-20261129.json), [portable audit](evidence/p11/personal-heap-gate-20261129-audit.json) and [heap plot](evidence/p11/personal-heap-gate-20261129/heap-observations.png) preserve failures and all observations.

'''
p = ROOT / 'docs/P11_BENCHMARKS.md'; value = p.read_text(); marker = '## Design codec cache reuse: 2026-11-29'; assert marker in value
p.write_text(value.replace(marker, benchmark + marker, 1))
print('Summary and current phase/handoff/benchmark records written.')

import hashlib
import json
from pathlib import Path
import shutil
from run import ROOT, WORK

audit = json.loads((WORK / 'portable-audit-result.json').read_text())
command = json.loads((WORK / 'portable-audit-command.json').read_text())
assert audit['evidence_consistent'] and command['exit_code'] == 0
assert (WORK / 'portable-audit-error.log').read_bytes() == b''
evidence = ROOT / 'docs/evidence/p11'
for source, destination in [('portable-audit-result.json', 'utf8-budget-20261129-audit.json'),
                            ('portable-audit-command.json', 'utf8-budget-20261129-audit-command.json')]:
    shutil.copyfile(WORK / source, evidence / destination)
groups = audit['performance']; runtime = audit['runtime']
low = min(row['reductions_percent']['bytes_per_op'] for row in groups)
high = max(row['reductions_percent']['bytes_per_op'] for row in groups)
editor = next(row for row in groups if row['operation'] == 'editorResumeChangePreviewCheckpoint')
summary = dict(date='2026-11-29', phase='P11', baseline_commit='bc2506f', artifacts=audit['artifacts'],
    change='DesignCodec counts UTF-8 size without transient document byte arrays; unchanged 262144-byte limit and malformed-surrogate budget behavior.',
    validation=dict(java_tests_per_jdk=1487, suites_per_jdk=142, utf8_cases_per_artifact=515,
                    codec_cases_per_artifact=142, canonical_documents=135, interop_per_jdk=10,
                    organization_signing=75, module_boundaries=True),
    measurement=dict(fresh_jvms=18, performance=groups, scope='Shared-host allocation counters; five one-second samples after four-second warmup; all pairs retained.'),
    runtime=runtime, common_runtime_transactions_identical=audit['common_runtime_transactions_identical'],
    restart_records_verified=48, failed_attempts=['Initial UTF-8 probe fixture incorrectly assumed malformed-surrogate repeated lengths were additive; source, command, failure and partial results retained.'],
    archive='utf8-budget-20261129/', audit='utf8-budget-20261129-audit.json',
    audit_command='python3 -B docs/evidence/p11/utf8-budget-20261129/audit_evidence.py docs/evidence/p11/utf8-budget-20261129',
    limitations=['Allocation counters are cumulative; no peak/resident-heap or leak claim.',
                'At-limit freshWriteEdited time median is 6.0% slower; individual pairs vary in both directions. No stable all-path speedup claim.',
                'New artifact has bounded 180-second explicit-reserve20 runtime checks, not new 30-minute acceptance.',
                'Earlier default heap failures remain open and bind earlier artifacts.',
                'External acceptance resources and released P9 production API remain unavailable; real settlement disabled.'])
(evidence / 'utf8-budget-20261129.json').write_text(json.dumps(summary, ensure_ascii=False, indent=2) + '\n')
status = f'''## 当前代码改进：UTF-8 文档预算无临时数组

2026-11-29 依据前一构件JFR中 `requireDocumentBudget` 的重复UTF-8数组分配，修改该私有方法：常见小文档以每UTF-16码元至多三字节的安全上界直接判断，大文档逐字符计数；原262144字节限制、非法代理项预算/拒绝顺序、内容hash、权限与格式保持不变。新增三项公开入口边界回归。

Java21/25正式clean verify各 **1,487项 / 142套**；旧21/新21/新25各 **515** 个JDK编码器边界案例和 **142** 个完整文档案例结果一致，含输出字节、异常类型/消息。独立重算135份文档的canonical字节与hash；互操作每JDK10项、组织签名75项及模块边界通过。初次探针的重复代理项夹具错误已修正，原失败和部分结果保留，生产未因此修改。

18个新Java21 JVM按旧新/新旧/旧新交替，固定477/9891/262144字节输入，4秒预热、五个1秒样本；各组累计分配中位数下降 **{low:.1f}%–{high:.1f}%**，64节点恢复→修改→预览→checkpoint下降 **{editor['reductions_percent']['bytes_per_op']:.1f}%**。新建codec写入上限文档的耗时中位数慢6.0%，其余组中位数更快，逐对结果仍有正负波动。所有样本保留，本批只确认分配收益，不据此推断常驻/峰值内存、稳定全路径提速或目标硬件结论。

新Java21构件 `{audit['artifacts']['java21']}` 在计时完成后运行Paper/Folia各180秒显式reserve20，分别完成{runtime['paper']['transactions']}/{runtime['folia']['transactions']}事务；独立核验记录、字段、实验室重放和生态hash/守恒，两端共同{audit['common_runtime_transactions_identical']}事务字节一致。正常重启48份记录/菜单通过。本批短测不转授此前构件30分钟结果，默认堆门及外部验收继续开放，真实结算关闭。见[证据](evidence/p11/utf8-budget-20261129.json)、[审计](evidence/p11/utf8-budget-20261129-audit.json)。

'''
p = ROOT / 'docs/PHASE_STATUS.md'; text = p.read_text(); marker = '## 当前验证：GC 最终判定与显式 reserve20 长测'
assert marker in text; p.write_text(text.replace(marker, status + '## 前一构件验证：GC 最终判定与显式 reserve20 长测', 1))
handoff = f'''## 当前已完成的UTF-8预算分配优化

工作目录 `.work/utf8-budget-20261129`，基线 `bc2506f`。生产仅 `DesignCodec.requireDocumentBudget`；小文档安全上界、大文档无分配UTF-8计数，孤立代理项按JDK编码器一字节替换计预算，解析仍拒绝非法Unicode。原262144字节上限、hash/ACL/格式保持。现有JFR归属该方法的6531568字节估算权重是诊断抽样，未宣称精确分配或CPU比例。

新增三项边界回归，双JDK clean verify各1487项/142套。旧21/新21/新25各515边界案例（359预算内/156拒绝）、142文档案例（45接受/97拒绝）一致；135文档独立核验canonical/hash。两个JDK互操作各10项、组织签名75项和边界通过。399份源码/资源/POM构建前冻结；Java21 JAR仅codec及其内部类条目变化，内部类方法及公开API一致。

首次UTF-8独立探针dense-16夹具把重复低/高代理项当成可按单段长度相加，跨段配对导致生成内容超限而断言失败。原源码、命令、日志及部分结果在`first-utf8-probe/`，原因在`probe-preparation-failure.json`。仅修正夹具，随后全部515案例通过；没有丢弃生产失败或调整预算。

18个新JVM，三种输入、三对旧新/新旧/旧新，4秒预热至少500次，五个1秒样本至少100次，256MiB G1/ActiveProcessorCount2。分配中位数降低{low:.1f}%–{high:.1f}%；64节点真实编辑周期降低{editor['reductions_percent']['bytes_per_op']:.1f}%。上限文档freshWriteEdited耗时中位数慢6.0%，其他组中位数更快；逐对结果有正负波动。所有逐对耗时和分配保留；共享主机，计时期间本任务无构建/测试/服务。本批只确认分配收益，不推断常驻/峰值堆或全路径稳定提速。

计时后新构件Paper/Folia各180秒reserve20，共{sum(row['transactions'] for row in runtime.values())}事务。独立记录/文档字段/实验室重放/生态hash和守恒均通过；共同{audit['common_runtime_transactions_identical']}事务字节一致；两端正常重启共48记录/菜单不改存档。周期/GC门通过，但短测不计新30分钟性能验收、不转授上一构件长测，也不覆盖机器断电/目标硬件/真人。默认堆门问题仍开放。

归档{audit['files']}份载荷及清单、runtime tar {audit['runtime_files']}载荷，cwd `/`便携审计通过。{audit['recorded_processes_exited']}个归档PID均退出；外层会话已收取，归档/审计/finalizer退出另见完成记录。**不要重启已完成build/validation/measurement/finalize或重跑测量**。只读复核：`{summary['audit_command']}`。见[证据](evidence/p11/utf8-budget-20261129.json)、[审计](evidence/p11/utf8-budget-20261129-audit.json)。

Java21 `{audit['artifacts']['java21']}`；Java25 `{audit['artifacts']['java25']}`，target已恢复Java21。外部资源暂缺已经确认，P9已发布API/生产adapter及真实授权、真人/组织/目标硬件和正式发布仍未完成。真实结算关闭，总目标active；无推送、部署或发布。

'''
p = ROOT / 'docs/DEVELOPMENT_HANDOFF.md'; text = p.read_text()
pending = '## 正在执行：UTF-8 文档预算分配优化'; previous = '## 当前已完成的GC门与个人reserve20长测'
assert pending in text and previous in text
before, tail = text.split(pending, 1)
text = before + previous + tail.split(previous, 1)[1]
p.write_text(text.replace(previous, handoff + '## 前一批已完成的GC门与个人reserve20长测', 1))
table = '\n'.join(f"| {row['input']} | {row['operation']} | {row['baseline']['bytes_per_op']:.0f} | {row['candidate']['bytes_per_op']:.0f} | {row['reductions_percent']['bytes_per_op']:.1f}% | {row['reductions_percent']['ns_per_op']:.1f}% |" for row in groups)
benchmark = f'''## UTF-8 document budget allocation: 2026-11-29

`DesignCodec` now checks the existing 262,144-byte UTF-8 budget without encoding a temporary byte array. Inputs whose UTF-16 length is at most one third of the byte limit use a safe upper bound; larger inputs count UTF-8 bytes directly. The JDK's one-byte replacement size for isolated surrogates is retained for budget ordering; parsing still rejects invalid Unicode. No format, hash or permission rule changes.

Both JDKs pass 1,487 tests. A separate JDK-encoder oracle exercises 515 boundary cases, including every UTF-16 code unit, malformed sequences, paired surrogates and the exact limit. Baseline/new21/new25 outcomes agree, as do 142 complete document cases; independent review recomputes 135 canonical documents and hashes. The initial probe fixture incorrectly assumed repeated malformed-surrogate sizes were additive; its failure and partial output are retained.

Eighteen fresh Java21 JVMs alternate old/new, new/old, old/new using 477, 9,891 and 262,144-byte inputs. Each operation warms up for at least four seconds and 500 operations, then collects five samples of at least one second and 100 operations. Values compare medians of three JVM medians. Negative time reductions mean slower execution; all pairs remain available. The shared-host measurement uses 256 MiB G1 and two active processors, with no task-owned concurrent build/test/server.

| Input | Operation | Old bytes/op | New bytes/op | Allocation reduction | Time reduction |
|---|---|---:|---:|---:|---:|
{table}

These are cumulative allocations, not retained/peak heap or general server speed. The exact new Java21 artifact `{audit['artifacts']['java21']}` subsequently completes Paper/Folia 180-second explicit-reserve20 checks ({runtime['paper']['transactions']}/{runtime['folia']['transactions']} transactions), independent record/field/replay/conservation audits and all 48 normal-restart record/menu checks. Those short runs do not inherit the preceding artifact's 30-minute acceptance. Default heap failures and external acceptance remain open. [Evidence](evidence/p11/utf8-budget-20261129.json), [portable audit](evidence/p11/utf8-budget-20261129-audit.json).

'''
p = ROOT / 'docs/P11_BENCHMARKS.md'; text = p.read_text(); marker = '## Format-2 GC gate and latest personal reserve20 profiles: 2026-11-29'
assert marker in text; p.write_text(text.replace(marker, benchmark + marker, 1))
print('Summary, phase status, handoff and benchmark results written.')

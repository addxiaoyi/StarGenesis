import json
from run import WORK, ROOT

report = json.loads((WORK / 'portable-audit-result.json').read_text())
assert report['evidence_consistent']
evidence = ROOT / 'docs/evidence/p11'
summary = dict(phase='P11', date='2026-11-29', change='Share the privately configured DesignCodec mapper across short-lived instances.',
    source_baseline=json.loads((WORK / 'plan.json').read_text())['source_commit'],
    status='Code and bounded runtime regression complete; whole-project acceptance remains open.',
    artifacts=report['artifacts'], junit_per_jdk=report['junit_per_jdk'], compatibility_cases_per_artifact=142,
    independent_documents=report['independent_documents'], performance=report['performance'],
    allocation_profiles=report['allocation_profiles'], runtime=report['runtime'],
    common_transactions_identical=report['common_transactions_identical'], restart_records_verified=48,
    external_resources='Unavailable, as confirmed by the user. No repeated request.',
    limitations=['JFR allocation weights are sampled estimates.', 'Paired probes run on a shared host; no task-owned concurrent build/server.',
                'Runtime runs are 180-second diagnostic/functional checks, not the 30-minute acceptance profile.',
                'Prior default heap gate failures remain open; no lowering or changing gates.',
                'No real settlement, production deployment, human acceptance or target-hardware acceptance.'],
    archive='codec-sharing-20261129/', audit='codec-sharing-20261129-audit.json',
    audit_command='python3 -B docs/evidence/p11/codec-sharing-20261129/audit_evidence.py docs/evidence/p11/codec-sharing-20261129',
    recorded_processes_exited=report['recorded_processes_exited'])
(evidence / 'codec-sharing-20261129.json').write_text(json.dumps(summary, ensure_ascii=False, indent=2) + '\n')
(evidence / 'codec-sharing-20261129-audit.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')

fresh = [row for row in report['performance'] if row['operation'].startswith('fresh')]
control = [row for row in report['performance'] if row['operation'] == 'reusedWriteEdited']
editor = next(row for row in report['performance'] if row['operation'] == 'editorResumeChangePreviewCheckpoint')
candidate_transactions = sum(report['runtime'][label]['transactions'] for label in ['paper-candidate', 'folia-candidate'])
low, high = min(r['allocation_reduction_percent'] for r in fresh), max(r['allocation_reduction_percent'] for r in fresh)
handoff = f'''## 当前已完成的设计映射器复用

工作目录 `.work/personal-allocation-profile-20261129`，基线 `c1bfccd`，生产仅修改 `DesignCodec`：私有 static mapper 在类初始化时完成全部配置，随后只读配置并复用类型缓存。文档树仍每次独立创建；权限、输入预算、hash校验、格式和持久化均不变。固定模型解码、受限编码，无用户类解析。Jackson缓存边界及相关字节码保留在 `scope.json` 与 `jackson-cache-contract.log`。

基线Paper实服180秒/352事务，准备完成后JFR采样120秒，4,450个分配样本中类型绑定缓存创建占插件归属估算权重36.2%。此为诊断抽样，不能当精确分配量或CPU比例。新版Paper补相同120秒采样，3,260个样本未观察到该缓存创建栈，不代表精确零分配。原始JFR仅本地权限600；归档完整allocation事件导出及hash，不含环境事件。

新增一项多实例并发回归，四线程混合六种文档及非法输入/权限拒绝。双JDK clean verify各 **1,484 / 142套**；旧21/新21/新25各142兼容场景（45接受/97拒绝），结果字节及异常类型/消息相同，独立复算135份canonical文档/hash。互操作各10，组织签名75，Node工具52、Python33及模块边界通过。399份源码构建前冻结，生产之后未改。Java21 JAR仅codec及三个内部类条目变化，内部类方法反汇编/公开API一致；跨JDK编译差异单独保留。

18个新Java21 JVM，477/9,891/262,144字节固定输入，三对顺序旧新/新旧/旧新。每操作预热4秒至少500次，五个1秒样本至少100次，256MiB G1、ActiveProcessorCount2。新建codec的六组分配降低{low:.1f}%–{high:.1f}%；64节点真实恢复→修改→预览→checkpoint流程分配降低{editor['allocation_reduction_percent']:.1f}%，耗时中位数降低{editor['time_reduction_percent']:.1f}%。持续复用控制组所有波动在证据中保留，不概括为全部路径加速；不代表服务器峰值、常驻内存或目标硬件性能。计时期间本任务无其他构建/服务/测试。

计时结束后新版Paper/Folia各运行180秒，合计{candidate_transactions}事务，均正常退出。独立审计包括全部基线/新版事务、快照、文档字段、实验室重放、生态hash/守恒；三次运行共同{report['common_transactions_identical']}事务字节相同。新版两端正常重启重开48记录/菜单，文件字节不变。新版Folia周期堆{report['runtime']['folia-candidate']['periodic_heap_peak_mib']:.2f}MiB，超过原480MiB门，驱动exit1明确保留；不是菜单或恢复故障。两端GC峰值分别{report['runtime']['paper-candidate']['gc_peak_mib']}/{report['runtime']['folia-candidate']['gc_peak_mib']}MiB。短测不是30分钟性能验收，默认堆门失败仍开放，不转授或放宽门槛。真实结算关闭。

归档{report['files']}载荷，便携审计从cwd `/`通过，{report['recorded_processes_exited']}个归档记录进程退出；构建、签名、测量、实服、导出和审计工具句柄全部收取，无待观察任务。**不要重跑已完成驱动/测量。** 见[证据](evidence/p11/codec-sharing-20261129.json)与[审计](evidence/p11/codec-sharing-20261129-audit.json)。只读复核：`{summary['audit_command']}`。

Java21 `{report['artifacts']['java21']}`；Java25 `{report['artifacts']['java25']}`，target已恢复Java21。没有部署、推送或发布。下一步依据本轮profile与实际逻辑问题推进；不能将采样估算的下降声称为解决默认堆门。外部资源已确认暂缺，不重复索要。P9已发布原子API/生产适配及真实授权、真人/组织/目标硬件验收继续开放，整体goal active。

'''
p = ROOT / 'docs/DEVELOPMENT_HANDOFF.md'; value = p.read_text()
needle = '## 当前已完成的个人存储实服长测'; assert needle in value
p.write_text(value.replace(needle, handoff + '## 前一批已完成的个人存储实服长测', 1))

status = f'''## 当前验证：设计编解码器共享类型缓存

2026-11-29 从真实个人菜单JFR定位反复构建JSON类型绑定，生产仅改 `DesignCodec` 的私有映射器生命周期。保持原校验、权限和wire格式，新增四线程多实例有效/非法输入混合回归。Java21/25各 **1,484** 测试通过；旧/新21/新25各142文档场景字节和异常相同，独立核验135份文档。

18个交替新JVM的固定输入测量：新建codec分配降低{low:.1f}%–{high:.1f}%；64节点编辑器恢复→修改→预览→checkpoint分配降低{editor['allocation_reduction_percent']:.1f}%。持续复用路径存在小幅波动，完整结果保留。共享主机微基准不代表服务器峰值或目标硬件。

新版Paper/Folia各180秒合计{candidate_transactions}事务及正常重启48记录通过；三次基线/新版运行共同{report['common_transactions_identical']}事务字节相同。新版Folia周期堆{report['runtime']['folia-candidate']['periodic_heap_peak_mib']:.2f}MiB，仍超过原480MiB门。短测不能替代此前30分钟负载；默认堆门和外部验收仍开放，真实结算关闭。见[本批证据](evidence/p11/codec-sharing-20261129.json)与[独立审计](evidence/p11/codec-sharing-20261129-audit.json)。

'''
p = ROOT / 'docs/PHASE_STATUS.md'; value = p.read_text(); needle = '## 当前验证：个人存储持续负载与正常恢复'; assert needle in value
p.write_text(value.replace(needle, status + '## 前一构件验证：个人存储持续负载与正常恢复', 1))

rows = '\n'.join(f"| {r['input']} | {r['operation']} | {r['allocation_reduction_percent']:.1f}% | {r['time_reduction_percent']:.1f}% |"
                 for r in report['performance'])
benchmark = f'''## Design codec cache reuse: 2026-11-29

The private mapper now completes configuration once and shares type bindings across codec instances. Per-operation document trees, input validation and authorization remain independent. Java21/25 each pass 1,484 tests; all 142 compatibility cases match the baseline, including bytes and exception outcomes. The measured Java21 candidate is `{report['artifacts']['java21']}`.

Eighteen fresh Java21 JVMs alternate old/new, new/old, old/new across 477, 9,891 and 262,144-byte inputs. Each operation warms up for at least 4 seconds and 500 operations, then collects five samples of at least 1 second and 100 operations. The heap is 256 MiB G1 with two active processors. This is a shared host with no concurrent task-owned build/server; JFR and runtime checks run separately. Values below compare medians of the three per-JVM medians; negative reductions mean an increase. Every pair is preserved in the evidence.

| Input | Operation | Allocation reduction | Time reduction |
|---|---|---:|---:|
{rows}

The 64-node editor cycle executes real checkpoint restore, parameter change, preview and checkpoint encoding. The reused path is a control; this change does not establish a speedup for every workload or reduced peak/resident heap. Paper JFR observations sample 120 seconds after preparation: the baseline has 4,450 allocation samples, with binding-cache construction accounting for 36.2% of estimated weight attributed to plugin stacks; none of the candidate's 3,260 samples has that cache-construction stack. Sample weights are estimates, not exact allocation percentages or timing comparisons; absence of a sampled stack does not prove zero allocations.

Candidate Paper/Folia each complete a 180-second six-domain functional run ({candidate_transactions} combined transactions), followed by normal restart and all 48 unchanged record/menu reopenings. Common {report['common_transactions_identical']} transaction records match across baseline Paper and both candidate servers. Candidate Folia still fails the unchanged 480 MiB periodic heap gate at {report['runtime']['folia-candidate']['periodic_heap_peak_mib']:.2f} MiB; its driver exit code 1 is retained. Candidate Paper/Folia pre-GC peaks are {report['runtime']['paper-candidate']['gc_peak_mib']}/{report['runtime']['folia-candidate']['gc_peak_mib']} MiB. These bounded runs are not 30-minute acceptance; default heap failures remain open. No real settlement, human or target-hardware acceptance is claimed. [Evidence](evidence/p11/codec-sharing-20261129.json), [portable audit](evidence/p11/codec-sharing-20261129-audit.json).

'''
p = ROOT / 'docs/P11_BENCHMARKS.md'; value = p.read_text(); needle = '## Personal-storage runtime evidence: 2026-11-29'; assert needle in value
p.write_text(value.replace(needle, benchmark + '## Previous-artifact personal-storage runtime evidence: 2026-11-29', 1))
print('Evidence summary, phase status, benchmark notes and handoff written.')

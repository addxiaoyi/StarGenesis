import json
from run import ROOT,WORK

base=ROOT/'docs/evidence/p11/benchmark-window-20261129'
review=json.loads(base.with_name(base.name+'-audit.json').read_text());assert review['evidence_consistent']
runtime=review['runtime'];total=sum(row['transactions'] for row in runtime.values())
rows=['| 运行 | 实测秒数 | 事务 | 负载内 / 结束后 GC 次数 | 定期堆峰值 MiB | 负载内 GC 峰值 MiB | 定期门 / GC 门 |',
      '|---|---:|---:|---:|---:|---:|---|']
for label,r in runtime.items():rows.append(f"| {label} | {r['duration_milliseconds']/1000:.3f} | {r['transactions']} | {r['measured_gc_summaries']} / {r['post_window_gc_summaries']} | {r['periodic_heap_peak_mib']:.3f} | {r['gc_peak_mib']} | {'通过' if r['periodic_gate'] else '失败'} / {'通过' if r['gc_gate'] else '失败'} |")
table='\n'.join(rows)
section=f'''## 当前已完成的性能测量时间边界修复

工作目录 `.work/benchmark-window-20261129`，基线 `d2c94ae5`。发现旧驱动对负载持续时间四舍五入到整秒：1800.400秒结束时会漏掉1800.200秒的有效GC峰值，1800.600秒结束时会误计1800.800秒的停服GC。原脚本复现两种相反误判；前一生态构件Folia的508MiB峰值发生在负载开始后5.392秒，是真实失败，不因本次修复改判。

生产Java与插件成品未变。驱动改为format 3，保存毫秒起止时间、整数毫秒持续时间及单独的清理开始时间；秒数和周期采样时间保留小数。成功路径在最后检查与清理前固定边界，异常路径也在清理前捕获边界。独立审计核对时间字段、持续时间、采样范围及清理顺序，并拒绝携带新时间字段却降级版本的结果。format 1/2仍按原记录边界解释，不能从旧整数秒结果补造精确结束时间。

Node **34** 项、Python **17** 项通过，模块边界和脚本语法通过；35组毫秒边界用例经Node/Python独立复核，旧舍入方式在其中{review['old_window_misclassifications']}组误判。涵盖负载结束前1毫秒、边界、结束后1毫秒与499/500/501毫秒舍入点；四份历史报告的新旧审计完整结果一致，原默认失败与reserve20通过保留。首次复现工具遗漏一个本地helper依赖，模块加载失败；补齐后执行，空输出和失败说明保留。

使用前批已测试的同一Java21构件`0c9c0651bdb4464d5a46b9d7401be52f0ecaa69a6d7ede0268eb9808ded2f7dd`运行Paper/Folia，四非OP自动客户端、六域，共{total}事务。存档、文档字段、实验室重放与生态hash/守恒核对通过，{review['common_transactions_identical']}次共同事务字节相同。两个服务正常退出；新证据直接核对GC绝对时间与毫秒边界，结束后事件保留在日志中但不计入负载门：

{table}

原512MiB配置和480MiB门不变，本次Paper失败、Folia短测通过，默认完整堆门继续开放；本次没有性能加速或新30分钟验收结论，Folia短测不替换前一失败。{review['files']}份文件归档，便携审计从cwd `/`通过，{review['recorded_processes_exited']}个记录进程结束。见[证据](evidence/p11/benchmark-window-20261129.json)、[审计](evidence/p11/benchmark-window-20261129-audit.json)与[完成记录](evidence/p11/benchmark-window-20261129-completion.json)。复核：`python3 -B docs/evidence/p11/benchmark-window-20261129/audit_evidence.py docs/evidence/p11/benchmark-window-20261129`。本批运行全部结束，不重启已完成队列。

Java构件路径仍为上一批生态优化目录与target，本批不重跑Java构建。P9已发布原子API/生产adapter/授权、真人/组织/目标硬件和正式发布仍开放；用户已确认外部资源暂缺，不重复索要。真实结算关闭，总目标active，无推送/部署/发布。

'''
p=ROOT/'docs/DEVELOPMENT_HANDOFF.md';text=p.read_text();marker='## 当前已完成的生态状态哈希分配优化';assert marker in text
p.write_text(text.replace(marker,section+'## 前一批已完成的生态状态哈希分配优化',1))
phase=f'''## 当前工程改进：性能测量毫秒边界

2026-11-29 修复基准驱动把结束时间四舍五入到整秒造成的两种误判：漏掉最后不足半秒的GC，或把停服GC计入负载。format 3记录毫秒起止、持续时间与清理开始时间，独立审计核对边界；旧format 1/2原结果保留。

Node34、Python17通过，35组边界用例独立复核，四份历史报告的审计结果完全一致。同一前批Java21构件无需重建；Paper/Folia各约120秒、六域共{total}事务及{review['common_transactions_identical']}次共同事务字节核对通过，两个服务正常退出。本次Paper GC峰值484MiB失败，Folia短测464MiB通过；默认完整堆门继续开放。480MiB门和512MiB配置未变，前一508MiB峰值属于实际负载，不被短测通过替换。

见[证据](evidence/p11/benchmark-window-20261129.json)、[审计](evidence/p11/benchmark-window-20261129-audit.json)与[开发交接](DEVELOPMENT_HANDOFF.md)。本批只修复测量正确性，不计插件加速、新30分钟或外部验收；P9生产接入及其他阶段缺口继续开放。

'''
p=ROOT/'docs/PHASE_STATUS.md';text=p.read_text();marker='## 当前代码改进：生态状态哈希固定缓冲';assert marker in text
p.write_text(text.replace(marker,phase+'## 前一代码改进：生态状态哈希固定缓冲',1))
p=ROOT/'docs/P11_BENCHMARKS.md';text=p.read_text();marker='## UTF-8 document budget allocation: 2026-11-29';assert marker in text
note=f'''## Format-3 millisecond workload boundary: 2026-11-29

The driver records `benchmark_started_at`, `benchmark_finished_at`, `measured_duration_milliseconds` and `cleanup_started_at`. Endpoints use UTC milliseconds; `measured_duration_seconds` and periodic sample elapsed times retain fractions. The completed workload boundary is captured before final record inspection and cleanup; failures also capture it before cleanup. Completed GC summaries are selected within the inclusive start/end interval at millisecond resolution.

Whole-second rounding previously missed a valid peak at 1800.200 seconds when work ended at 1800.400, and included a shutdown peak at 1800.800 when work ended at 1800.600. Both errors reproduce with the original driver calculation. Independent auditing validates endpoint/duration agreement, sample bounds and cleanup order. Formats 1/2 retain their original recorded-window semantics; historical integer durations cannot supply missing millisecond precision.

Node34 and Python17 checks pass; 35 boundary cases agree across JavaScript/Python, and four historical reports produce identical old/new audit results. The unchanged prior Java21 artifact completed Paper/Folia short lifecycle verification with {total} six-domain transactions and {review['common_transactions_identical']} matching transaction records. Default 512 MiB configuration and the 480 MiB heap threshold remain unchanged. Paper's 484 MiB GC peak fails; Folia's 464 MiB short-run peak passes that run. The full default heap gate remains open: the preceding Folia 508 MiB observation occurred 5.392 seconds into its workload and remains a genuine failure. These checks establish measurement correctness, not plugin speed or new 30-minute acceptance. [Evidence](evidence/p11/benchmark-window-20261129.json), [portable audit](evidence/p11/benchmark-window-20261129-audit.json).

'''
p.write_text(text.replace(marker,note+marker,1))
print('Recorded audited millisecond-window results')

import json
from run import ROOT,WORK
read=lambda n:json.loads((WORK/n).read_text())
audit=json.loads((ROOT/'docs/evidence/p5/ecology-digest-buffer-20261129-audit.json').read_text());assert audit['evidence_consistent']
a=read('artifacts.json');summary=read('measurement-summary.json');personal=audit['personal']
rows=['| 输入 / 操作 | 旧 bytes/op | 新 bytes/op | 分配减少 | 样本耗时减少 |','|---|---:|---:|---:|---:|']
for g in summary['groups']:rows.append(f"| {g['input']} / {g['operation']} | {g['baseline']['bytes_per_op']:.1f} | {g['candidate']['bytes_per_op']:.1f} | {g['reductions_percent']['bytes_per_op']:.2f}% | {g['reductions_percent']['ns_per_op']:.2f}% |")
table='\n'.join(rows)
rows=['| 运行 | 事务 | 快照 | 定期堆峰值 MiB | GC 峰值 MiB | 定期门 / GC 门 |','|---|---:|---:|---:|---:|---|']
for label,r in personal.items():rows.append(f"| {label} | {r['transactions']} | {r['checkpoints']} | {r['heap_sample_max_mib']:.3f} | {r['gc_max_mib']} | {'通过' if r['periodic_gate'] else '失败'} / {'通过' if r['gc_gate'] else '失败'} |")
runtime_table='\n'.join(rows)
section=f'''## 当前已完成的生态状态哈希分配优化

工作目录 `.work/ecology-digest-buffer-20261129`，基线 `1caf92e3`。前一批JFR中生态状态哈希栈估算分配16,741,432字节，主要来自完整字节流的`toByteArray`复制；该批旧/新与本批基线的EcologyWorld类SHA相同，归档保留原采样投影和类哈希核对，没有重复采样。抽样权重不是精确累计分配。

生产仅修改`EcologyWorld`：以单次操作私有1KiB缓冲向SHA-256写入原始有序字段，关闭流后计算摘要，省去完整状态字节数组及末次复制。没有缓存、共享可变摘要器、引擎版本、哈希格式、模拟规则或存档格式变更。旧v1/v2/v3迁移和v4恢复仍经过原校验。

421份源码/资源/构建文件冻结。定向15项、双JDK clean verify各**1551项/148套**通过；含原100000步恢复测试。Java21成品新增私有StateHashOutput，仅改变EcologyWorld及其MutableOrganism类条目，公共API与内部类方法反汇编相同，其他全部包条目不变。三份成品各21组输入、246个状态/拒绝结果一致，检查点与步骤事件字节相同，含每步事件文本、基因编辑、反应删除/恢复、灭绝与终态。独立Python复核{audit['compatibility']['checkpoints']}份检查点的哈希及物质/能量守恒；固定2047/2048/2049字节哈希边界，本批最大哈希输入为261312字节，覆盖64物种、48反应、每侧16物种及256个体的网络。

首次最大名称夹具超过DesignId路径95字符限制，被旧构件拒绝；改为32字符namespace和95字符path。随后复制资源因父目录不存在而失败，四项新测试缺文件；补齐父目录后15项通过。两次夹具准备错误的原源码/部分输入/classes/报告/日志/退出均保留，生产没有因此改动。首次独立审核把诊断results.json的Map.of字段随机顺序误当成字节兼容性；唯一差异为汇总字段顺序，改为结构化比较诊断结果，检查点与事件仍逐字节；原审核失败保留，没有重跑构建或探针。基线验证后只在探针添加真实personalResumeStepSave测量操作，prepare/verify体保持；原探针与范围说明已归档。

初版使用JDK BufferedOutputStream，双JDK和字节兼容性均通过，但18JVM完整测量出现个人恢复/保存耗时回退；全部300样本、构件哈希、构建/夹具失败记录及48个进程退出保存在first-candidate.tar.gz。未对该中间候选运行实服。最终改为单次操作私有缓冲，避免通用流每字段锁开销；重新构建、对照和测量，原数据未删除或替换。

预先固定18个独立JVM：旧/新、新/旧、旧/新三轮，个人历史、256个体、最大网络三输入；每操作预热3秒且至少300次，五个1秒样本且至少50次，共300样本。ThreadMXBean统计当前线程累计分配，volatile保留结果；本任务构建与实服不和测量重叠，共享主机已有进程照常运行。下表为每JVM中位数再跨三JVM取中位数，负值表示回退，全部配对结果保留：

{table}

这些结果只覆盖真实哈希、恢复、推进/检查点及个人会话恢复/推进/保存操作，不能推断整服速度、常驻/峰值堆或目标硬件表现。

新构件Paper/Folia各180秒默认G1/512MiB，四非OP离线客户端、六域个人负载；独立核对存档、文档变化、实验室重放和生态哈希/守恒。两端共有{audit['common_personal_transactions_identical']}次事务字节相同，两个服务JVM正常退出。未新增30分钟/真人/硬件验收：

{runtime_table}

见[证据](evidence/p5/ecology-digest-buffer-20261129.json)、[审计](evidence/p5/ecology-digest-buffer-20261129-audit.json)、[完成记录](evidence/p5/ecology-digest-buffer-20261129-completion.json)。{audit['files']}份归档文件、{audit['recorded_processes_exited']}个记录进程已退出，便携审计cwd `/`通过。只读复核：`python3 -B docs/evidence/p5/ecology-digest-buffer-20261129/audit_evidence.py docs/evidence/p5/ecology-digest-buffer-20261129`。本批构建、测量和实服运行均已结束；**不要重启已完成build/测量/runtime**。

Java21 `{a['java21']['sha256']}`；Java25 `{a['java25']['sha256']}`；target恢复Java21。默认480MiB完整堆门、P9发布原子API/adapter/授权、真人/组织/目标硬件与正式发布仍开放。用户已确认外部资源暂缺，不重复索要；真实结算关闭，总目标active，无推送/部署/发布。

'''
p=ROOT/'docs/DEVELOPMENT_HANDOFF.md';text=p.read_text();pos=text.index('## 当前已完成的设计规范编码分配优化');text=text[:pos]+section+text[pos:].replace('## 当前已完成的设计规范编码分配优化','## 前一批已完成的设计规范编码分配优化',1);text=text.replace('最新插件在 `.work/design-canonical-stream-20261129/java21|java25/plugin.jar`','最新插件在 `.work/ecology-digest-buffer-20261129/java21|java25/plugin.jar`');p.write_text(text)
alloc=[g['reductions_percent']['bytes_per_op'] for g in summary['groups']]
phase=f'''## 当前代码改进：生态状态哈希固定缓冲

2026-11-29 依据未变化EcologyWorld类的既有分配栈，将完整状态字节数组及复制改为1KiB缓冲直接计算SHA-256。字段顺序、原状态hash、检查点、引擎版本和模拟规则保持，不引入哈希缓存。

双JDK各**1551项/148套**通过，新增四个基线快照回归；三份构件各21组输入、246个状态/拒绝结果一致，检查点与步骤事件字节相同，含基因/反应修改、每步事件、灭绝和终态。独立复核{audit['compatibility']['checkpoints']}份检查点的hash与守恒，涵盖2047/2048/2049字节缓冲边界和本批最大261312字节哈希输入。夹具名称/目录准备错误与首次失败报告保留，修正只涉及夹具。

18个独立JVM、三轮交替顺序、300样本：所测哈希/恢复/推进保存操作累计分配中位数减少**{min(alloc):.2f}%–{max(alloc):.2f}%**。完整耗时与每对结果见[开发交接](DEVELOPMENT_HANDOFF.md)，不推断整服性能或默认堆收益。

当前Paper/Folia各180秒、四非OP自动客户端、六域，共{sum(r['transactions'] for r in personal.values())}事务通过独立存档/字段/重放/守恒核对，{audit['common_personal_transactions_identical']}次共同事务字节相同。默认512MiB及480MiB门原样保留：

{runtime_table}

两服务正常退出，归档便携审计通过，见[证据](evidence/p5/ecology-digest-buffer-20261129.json)和[审计](evidence/p5/ecology-digest-buffer-20261129-audit.json)。未新增30分钟验收；默认完整堆门、P9生产接入、真人/组织/硬件与正式发布仍开放，真实结算关闭。

'''
p=ROOT/'docs/PHASE_STATUS.md';text=p.read_text();pos=text.index('## 当前代码改进：设计规范编码分配');p.write_text(text[:pos]+phase+text[pos:].replace('## 当前代码改进：设计规范编码分配','## 前一代码改进：设计规范编码分配',1))
print('Updated docs with audited results')

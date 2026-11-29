import json
from pathlib import Path
from run import ROOT,WORK
read=lambda name:json.loads((WORK/name).read_text())
audit=json.loads((ROOT/'docs/evidence/p11/design-canonical-stream-20261129-audit.json').read_text())
assert audit['evidence_consistent']
artifact=read('artifacts.json');summary=read('measurement-summary.json');profile=read('baseline-profile-analysis.json')
rows=['| 输入 / 操作 | 旧 bytes/op | 新 bytes/op | 分配减少 | 样本耗时减少 |','|---|---:|---:|---:|---:|']
for g in summary['groups']:
 rows.append(f"| {g['input']} / {g['operation']} | {g['baseline']['bytes_per_op']:.1f} | {g['candidate']['bytes_per_op']:.1f} | {g['reductions_percent']['bytes_per_op']:.2f}% | {g['reductions_percent']['ns_per_op']:.2f}% |")
table='\n'.join(rows)
personal=audit['personal'];runtime_rows=[]
for label,r in personal.items():
 runtime_rows.append(f"| {label} | {r['transactions']} | {r['checkpoints']} | {r['heap_sample_max_mib']:.3f} | {r['gc_max_mib']} | {'通过' if r['periodic_gate'] else '失败'} / {'通过' if r['gc_gate'] else '失败'} |")
runtime_table='| 运行 | 事务 | 快照 | 定期堆峰值 MiB | GC 峰值 MiB | 定期门 / GC 门 |\n|---|---:|---:|---:|---:|---|\n'+'\n'.join(runtime_rows)
section=f'''## 当前已完成的设计规范编码分配优化

工作目录 `.work/design-canonical-stream-20261129`，基线 `e942200`。先对当前旧构件运行180秒个人负载，并在准备完成后采样120秒JFR：{profile['events']}条分配事件，`DesignCodec.canonical` 最近插件调用方权重29,829,680字节；完整栈确认主要为JSON树复制的映射和容器。抽样权重不是精确分配总量。原始JFR留在忽略目录、权限600；归档仅保留分配事件的权重、类和栈投影。

生产仅修改`DesignCodec`：按Java字符串顺序直接输出字段，用原Jackson字符生成器及标量序列化规则，省去规范化时整棵ObjectNode/ArrayNode复制。编辑者集合排序、普通数组顺序、Unicode/控制字符转义、严格解码和预算检查保持；摘要只省略根metadata.hash，嵌套依赖hash仍覆盖。没有格式迁移、权限放宽、自动重签旧hash或跨操作共享文档。

412份源码/资源/构建文件冻结。定向51项、Java21/25各**1547项/147套**，无失败/错误/跳过；两JDK各10项签名互通、75项组织签名及模块边界通过。旧21/新21/新25各212个兼容性用例（81接受/131拒绝），逐字节及异常类型/消息一致；独立Python复算243份有效输出的规范字节和hash。包括迁移、旧hash拒绝、权限、262144字节边界、控制字符、Unicode、无效字段名及畸形editors。Java21仅四个DesignCodec类条目改变，公共API和三个内部类方法反汇编相同。

第一轮新增夹具签名使用小写控制字符转义且漏依赖version，第二轮替换了合约必需的协议依赖，均被旧构件拒绝。修正仅限夹具；两轮脚本、原结果、日志、退出记录与用确定性原脚本重建的输入保留，重建未重跑验证。最终夹具先经旧构件通过，才用于新构件对照。

预先固定18个独立JVM：三轮旧/新、新/旧、旧/新，3种输入；每操作预热4秒且至少500次，5个1秒样本且至少100次。ThreadMXBean统计当前线程累计分配，volatile保留结果；构建/签名已结束，实服在测量结束后运行。共享主机，全部300样本和每轮配对保留。以下为每JVM中位数再跨三JVM取中位数，负值表示回退：

{table}

不能从单线程编码/编辑器分配和耗时推断整服速度、常驻堆或默认堆门。64节点编辑恢复、改参数、预览和检查点均为真实路径。

当前新构件Paper/Folia各180秒默认G1/512MiB个人负载，四名非OP离线客户端、六个域；两端和基线的存档、字段变更、实验室重放和生态hash/守恒独立复核，共有{audit['common_personal_transactions_identical']}次事务字节相同。三个JVM正常退出；无新30分钟长测、真人或目标硬件验收，带JFR的旧基线不能用于整服速度对照。

{runtime_table}

见[证据](evidence/p11/design-canonical-stream-20261129.json)、[审计](evidence/p11/design-canonical-stream-20261129-audit.json)及[完成记录](evidence/p11/design-canonical-stream-20261129-completion.json)。{audit['files']}份归档文件、{audit['recorded_processes_exited']}个已记录进程退出；便携审计从cwd `/`通过。只读复核：`python3 -B docs/evidence/p11/design-canonical-stream-20261129/audit_evidence.py docs/evidence/p11/design-canonical-stream-20261129`。测量与运行全部结束，**不要重启已完成构建/测量/实服**。

Java21 `{artifact['java21']['sha256']}`；Java25 `{artifact['java25']['sha256']}`；`target`恢复Java21。默认480MiB完整堆门、P9已发布原子API/生产adapter/授权、真人/组织/目标硬件及正式发布仍开放。用户已确认外部资源暂缺，不重复索要；真实结算关闭，总目标active，无推送/部署/发布。

'''
p=ROOT/'docs/DEVELOPMENT_HANDOFF.md';text=p.read_text();pos=text.index('## 当前已完成的跨服请求与回执绑定');text=text[:pos]+section+text[pos:].replace('## 当前已完成的跨服请求与回执绑定','## 前一批已完成的跨服请求与回执绑定',1)
text=text.replace('最新插件在 `.work/player-state-allocation-20261129/java21|java25/plugin.jar`','最新插件在 `.work/design-canonical-stream-20261129/java21|java25/plugin.jar`');p.write_text(text)
reductions=[g['reductions_percent']['bytes_per_op'] for g in summary['groups']]
phase=f'''## 当前代码改进：设计规范编码分配

2026-11-29 依据当前构件JFR确认的JSON树复制热点，将`DesignCodec`改为按排序字段直接编码。原始规范字节、hash、签名、迁移、严格解析和权限语义保持；摘要只省略根metadata.hash，依赖hash仍覆盖。

Java21/25各**1547项/147套**、各10项设计签名互通、75项组织签名及边界检查通过。三份构件各212个兼容性用例，81接受/131拒绝结果相同；独立复核243份输出字节和hash。新增夹具前两次生成错误由旧构件拒绝，修正及原始失败全部保留。

三轮交替顺序、18个新JVM、300样本的真实编码/编辑器操作，累计分配中位数减少**{min(reductions):.2f}%–{max(reductions):.2f}%**；不同文档收益不同，完整配对与耗时（含回退）见[开发交接](DEVELOPMENT_HANDOFF.md)。这是共享主机单线程操作测量，不能推断整服或峰值堆改善。

当前Paper/Folia各180秒，四非OP自动客户端、六类个人状态，共{personal['paper-personal']['transactions']+personal['folia-personal']['transactions']}事务。独立存档/字段/重放/守恒复核通过，与旧基线共有{audit['common_personal_transactions_identical']}次事务字节一致。保留默认G1/512MiB和480MiB门槛，各运行结果如下；不计新的30分钟验收：

{runtime_table}

三个自有服务JVM正常退出，便携审计从cwd `/`通过。见[证据](evidence/p11/design-canonical-stream-20261129.json)和[审计](evidence/p11/design-canonical-stream-20261129-audit.json)。默认完整堆门、P9生产接入、真人/组织/目标硬件和正式发布继续开放，真实结算关闭。

'''
p=ROOT/'docs/PHASE_STATUS.md';text=p.read_text();pos=text.index('## 当前代码改进：跨服请求与回执精确对应');p.write_text(text[:pos]+phase+text[pos:].replace('## 当前代码改进：跨服请求与回执精确对应','## 前一代码改进：跨服请求与回执精确对应',1))
print('Updated current handoff and phase status using audited results',flush=True)

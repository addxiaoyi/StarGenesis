import json
from run import ROOT,WORK
read=lambda n:json.loads((WORK/n).read_text())
measurements=read('measurements-summary.json');runtime=read('runtime-summary.json');java21=read('java21/build.json');java25=read('java25/build.json')
assert json.loads((ROOT/'docs/evidence/p11/identifier-validation-20261129-audit.json').read_text())['evidence_consistent']
rows=['| 操作 | 旧 B/op | 新 B/op | 分配减少 | 样本耗时减少 |','|---|---:|---:|---:|---:|']
for row in measurements['groups']:
 old,new=row['medians']['baseline'],row['medians']['java21'];reduction=row['reduction_percent']
 rows.append(f"| {row['operation']} | {old['bytes_per_op']:.1f} | {new['bytes_per_op']:.1f} | {reduction['bytes_per_op']:.2f}% | {reduction['ns_per_op']:.2f}% |")
table='\n'.join(rows)
runtime_rows=['| 运行 | 毫秒 | 事务 | 快照 | 定期堆峰值 MiB | GC 峰值 MiB | 定期门 / GC 门 |','|---|---:|---:|---:|---:|---:|---|']
for name,row in runtime['runs'].items():
 gates=' / '.join('通过' if row[key] else '失败' for key in ['periodic_gate','gc_gate'])
 runtime_rows.append(f"| {name} | {row['duration_milliseconds']} | {row['transactions']} | {row['checkpoints']} | {row['periodic_peak_mib']:.3f} | {row['gc_peak_mib']} | {gates} |")
runtime_table='\n'.join(runtime_rows)
status='''## 当前代码改进：标识符校验减少临时分配

2026-11-29 依据当前构件完整JFR分配栈，将 `DesignId` 与设计模型 token 的正则匹配器改为直接字符校验。ASCII字符集、namespace/path长度、连续点/尾斜杠限制、null异常、原消息与公开接口保持；不改变格式、hash、签名及权限。

双JDK各 **1556项/150套**通过，新增五项合同测试用原正则独立核对所有65536个UTF-16码元在各位置的行为，以及边界/混合输入。旧21、新21、新25各2383个模型案例和212个文档案例的接受/拒绝、异常及字节一致；独立复核243份规范文档/hash。两JDK各10项签名互通、75项组织签名及模块边界通过，Java21成品仅两个预期类变化。

三轮交替顺序、12个独立JVM、240样本：所测合法DesignId分配224→16 B/op，token 208→0 B/op；64节点程序加载/编码/完整编辑操作分配减少 **4.96%–7.87%**。耗时中位数下降，但完整编辑的一轮配对慢3.69%；完整数据见[开发交接](DEVELOPMENT_HANDOFF.md)，不推断整服或峰值堆收益。

'''+runtime_table+f'''

两端各约120秒、四非OP自动客户端、六域，存档/字段/实验室重放/生态hash与守恒独立核验通过；{runtime['common_transactions_identical']}次共同事务字节相同，两个服务正常退出。见[证据](evidence/p11/identifier-validation-20261129.json)与[审计](evidence/p11/identifier-validation-20261129-audit.json)。默认512MiB/480MiB门不变；短测不构成新的30分钟或外部验收，默认完整堆门继续开放。

此前对同一基线构件的240秒诊断已归档：3467条完整分配栈，约67.02%抽样权重经过自然刷怪，13.33%经过插件；一次显式GC后对象浅大小合计251.66MiB。浅大小不代表引用归属，一次快照不能排除泄漏；显式GC扰动了测量，GC峰值484MiB仍失败。该诊断完成456事务/344快照复核，详见[诊断证据](evidence/p11/personal-heap-diagnosis-20261129.json)与[审计](evidence/p11/personal-heap-diagnosis-20261129-audit.json)。

P9生产原子API/adapter/授权、真人/组织/目标硬件及正式发布仍开放；用户已确认外部资源暂缺，真实结算关闭，全部阶段尚未完成。

'''
handoff='''## 当前已完成的标识符校验分配优化与堆诊断

工作目录 `.work/identifier-validation-20261129`，基线 `06218c4d`。先接续 `.work/personal-heap-diagnosis-20261129` 的当前构件诊断：旧录制默认五层导出遗漏插件调用；同一录制展开后经过插件栈的抽样权重15.40%。新基线录制使用stackdepth128、120秒，3467条事件、无截断、最大75层，插件栈13.33%、自然刷怪67.02%。两份不同录制不能当作受控改善对照。原始JFR与直方图仅保留在忽略目录，归档是类/计数/调用栈投影。

诊断运行240378毫秒，四离线非OP客户端、六域，456事务/344快照/24最终记录独立核验通过。150秒时显式live histogram触发Full GC，263884312字节浅对象总和（251.66MiB），插件命名类浅对象160520字节；这不包括被插件引用的数组/集合归属，不是retained size，也不能用一次快照排除泄漏。定期475.012MiB、GC峰值484MiB，原480MiB门失败。自有服务正常结束。41份归档文件便携审计通过：[证据](evidence/p11/personal-heap-diagnosis-20261129.json)、[审计](evidence/p11/personal-heap-diagnosis-20261129-audit.json)。没有修改刷怪/世界配置或宣称自然堆验收。

依据本次栈中的DesignId和Checks.token匹配器分配，生产仅修改这两个类。使用长度有界的ASCII字符扫描；原namespace32/path95/token64上限、连续点与尾斜杠规则、空值异常与消息、公开接口不变。无缓存、schema/存档/hash/签名/权限变化。

新增五项合同测试先在旧实现通过，再对新实现通过。独立原正则覆盖全部65536 UTF-16码元的不同字符位置、边界及确定性混合输入。冻结421份源码/资源/POM，Java21/25正式clean verify各1556项/150套，无失败/错误/跳过；两JDK各10项签名互通、75项组织签名、模块边界通过。旧21/新21/新25各2383模型案例（405接受）、212文档案例（81接受/131拒绝）结果相同，异常类型/消息相同；独立复算243份规范文档字节和hash。Java21成品全条目对照仅DesignId.class与Checks.class改变，DesignId公开签名完全相同。

测量预先固定三轮旧/新、新/旧、旧/新顺序，共12个独立Java21 JVM、240样本。每操作预热2秒、五个500毫秒样本；标识符至少10000次，文档操作采用既有probe的最低次数约束。ThreadMXBean统计当前线程累计分配，volatile保留输出，G1/256MiB；本任务构建/签名完成后测量，实服在测量结束后启动，共享主机原有任务照常运行。以下每JVM中位数再跨三JVM取中位数：

'''+table+'''

完整编辑的三轮配对耗时减少分别15.48%、-3.69%、0.66%，全部原样保留；本批确认操作分配下降，不将中位数或单轮结果推广成整服速度/常驻/峰值堆收益。标识符仅测成功输入；非法输入异常继续分配。

Java21成品Paper/Folia各约120秒，默认G1/512MiB、原480MiB门，无JFR或显式GC。四离线非OP客户端六域个人菜单操作，独立复核SGPS字节/字段链、实验室动作重放、生态hash/守恒；两个服务正常退出。

'''+runtime_table+f'''

两端{runtime['common_transactions_identical']}次共同事务完全相同。归档及cwd `/`便携审计通过：[证据](evidence/p11/identifier-validation-20261129.json)、[审计](evidence/p11/identifier-validation-20261129-audit.json)。复核命令：`python3 -B docs/evidence/p11/identifier-validation-20261129/audit_evidence.py docs/evidence/p11/identifier-validation-20261129`。本批全部构建、测量和实服已结束，**不要重启已完成队列**。

Java21 `{java21['plugin_sha256']}`；Java25 `{java25['plugin_sha256']}`；target恢复Java21。默认完整堆门保持开放，没有新30分钟验收；P9发布原子API/生产adapter/业务授权、真人/组织/目标硬件和正式发布仍待条件。用户已确认外部资源暂缺，不重复索要；真实结算关闭，总目标active，无推送/部署/发布。

'''
for path,section in [('docs/PHASE_STATUS.md',status),('docs/DEVELOPMENT_HANDOFF.md',handoff)]:
 p=ROOT/path;text=p.read_text();index=text.index('## ');p.write_text(text[:index]+section+text[index:])
print('Updated status and handoff from verified evidence',flush=True)

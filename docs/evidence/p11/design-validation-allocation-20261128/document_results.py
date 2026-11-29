import datetime,json,shutil
from pathlib import Path
from run import ROOT,WORK
r=json.loads((WORK/'audit-result.json').read_text());dest=ROOT/'docs/evidence/p11'
for src,name in [('audit-result.json','design-validation-allocation-20261128-audit.json'),('audit-command.json','design-validation-allocation-20261128-audit-command.json')]:
 assert not (dest/name).exists();shutil.copyfile(WORK/src,dest/name)
summary={'batch_started_date':'2026-11-28','recorded_utc':datetime.datetime.now(datetime.timezone.utc).isoformat(),
         'phase':'P11 / bounded design model validation allocation','base_commit':r['base_commit'],
         'change':'Precompile the unchanged fixed patterns for node tokens, design IDs, semantic versions, metadata hashes and dependency hashes. Matchers remain local to each call; no validation, format, exception or public API changes.',
         'validation':{k:v for k,v in r.items() if k not in ['performance','limitations']},
         'measurement':{'audit':'design-validation-allocation-20261128-audit.json','order':'Three pairs: baseline/candidate, candidate/baseline, baseline/candidate for each input.',
                        'inputs_bytes':[477,9891,262144],'jvms':18,'warmup_seconds_per_operation':4,'samples_per_jvm_per_operation':5,'sample_seconds':1,
                        'allocation_reduction_percent_range':r['allocation_reduction_percent_range'],'elapsed_time_reduction_percent_range':r['time_reduction_percent_range'],
                        'jfr_compilation_sample_weight_percent':r['baseline_pattern_compilation_weight_percent'],'scope':'Shared-host Java21 microbenchmark; diagnostic JFR excluded. Cumulative allocation, not retained heap. All raw samples retained.'},
         'attribution':{'source_files_per_snapshot':399,'production_files_changed':4,'test_files_changed':2,'java_tests_added':4,'public_api_signatures_unchanged':True,
                        'source_frozen_before_build':True,'immutable_jars_used_for_all_probes':True,'target_matches_java21':True,'new_paper_folia_runtime_runs':0},
         'limitations':r['limitations'],'audit_executed_from':'/','audit_first_attempt':True,
         'audit_command':'python3 -B docs/evidence/p11/design-validation-allocation-20261128/audit_evidence.py docs/evidence/p11/design-validation-allocation-20261128',
         'goal_status':'active'}
with (dest/'design-validation-allocation-20261128.json').open('x') as out:json.dump(summary,out,ensure_ascii=False,indent=2);out.write('\n')
low,high=r['allocation_reduction_percent_range'];slow,fast=r['time_reduction_percent_range']
rows=[]
for name,label in [('program','477 字节'),('program-64','9,891 字节'),('at-limit','262,144 字节')]:
 group=[p for p in r['performance'] if p['input']==name]
 rows.append(f"| {label} | {min(p['allocation_reduction_percent'] for p in group):.1f}%–{max(p['allocation_reduction_percent'] for p in group):.1f}% | {min(p['time_reduction_percent'] for p in group):.1f}%–{max(p['time_reduction_percent'] for p in group):.1f}% |")
table='\n'.join(['| 文档 | 累计分配降幅 | 耗时降幅（负值表示更慢） |','|---|---|---|']+rows)
status=f'''## 当前代码改进：模型格式校验分配

2026-11-28–29 本批先对冻结旧构件采集 JFR：4,948 个分配样本中，节点标识、版本、设计 ID 和依赖哈希的重复正则编译占样本权重约 **16.5%**（包含预热，并非精确分配比例）。据此只调整 `Checks`、`DesignId`、`DesignMetadata`、`DesignDependency`，把固定正则改为不可变 `Pattern`；每次匹配仍独立，原格式、路径约束、空值/异常、权限和语义检查全部保留。三个公开 API 的方法签名与旧版相同。

新增四项边界合同测试；Java21/25 全仓各 **1,480** 项 / **142** 套通过。基于明确 ASCII 字符集合、长度和路径规则独立判定的 **2,707** 个模型输入（1,367 接受 / 1,340 拒绝）在旧构件与两新版上结果及异常信息一致；**142** 个 codec 场景同样一致，独立重算 **135** 份成功输出的规范字节和 SHA-256。每 JDK 签名互操作10、Java21组织签名/mTLS75、独立Node工具19、Python32及模块边界均通过。

三种大小、四种操作使用 **18** 个独立 Java21 JVM，按旧新/新旧/旧新交替，每操作预热4秒并采五个1秒样本，固定256MiB G1、ActiveProcessorCount=2，测量期间本任务无构建或服务并发。按每JVM样本中位数再取三JVM中位数，结果如下：

{table}

本批总体累计分配减少 **{low:.1f}%–{high:.1f}%**；耗时和逐对波动详见原始结果。这是共享主机微基准，不证明常驻/峰值内存、目标服务器性能或默认堆门通过。诊断JFR不计入性能对照。

源码在构建前冻结，成品仅四个预期类变化。主归档 **{r['payload_files']}** 份载荷，完整基线/候选源码和输入/结果压缩保存并按文件哈希审计；完整分配事件导出也保留，含环境信息的原始JFR只留在本地。独立审计首次在cwd `/`通过，**{r['recorded_processes_exited']}** 个记录进程退出，本批构建和测试无失败。见[证据摘要](evidence/p11/design-validation-allocation-20261128.json)与[审计结果](evidence/p11/design-validation-allocation-20261128-audit.json)。

本批无新Paper/Folia实服运行，历史结果仍绑定历史构件。外部资源暂缺已确认，真实结算关闭，全部阶段仍未完成。

'''
p=ROOT/'docs/PHASE_STATUS.md';text=p.read_text();needle='## 当前代码改进：设计文档分配量';assert needle in text;p.write_text(text.replace(needle,status+'## 前一代码改进：设计文档分配量',1))
handoff=f'''## 当前已完成的模型校验分配批次

工作目录 `.work/design-validation-allocation-20261128`，基线 `78421d4`。JFR先确认 `Checks.token`、`DesignMetadata.requireVersion`、`DesignId`及`DesignDependency`的重复Pattern.compile热点，占4,948个分配样本总权重16.5%，包含预热。生产只改这四类的固定Pattern，共五个格式；matcher局部创建，原正则文本、null、ID路径、空hash及异常语义保持。三个公开API的javap -public输出一致，JAR只四类变化，无新增/删除类。

新增4项合同测试（API3、程序节点1）。旧/新JDK21/新JDK25各2,707模型场景、142文档场景全部通过，接受/拒绝、异常类型/消息、canonical输出一致。模型oracle不使用正则，明确验证字符、长度、版本分段和路径；135份输出独立重算内容hash。双JDK clean verify各 **1,480** / **142套**；互操作各10、Java21组织签名75、Node工具19、Python32和边界通过。所有依赖JAR的检查固定到已保存构件，本批没有构建/测试/审计失败。

性能固定计划18个新JVM，477/9,891/262,144字节文档的load/seal/write/writeEdited，每大小三对旧新/新旧/旧新，4秒预热（至少500次）、五个1秒样本（至少100次），256MiB G1、ActiveProcessorCount=2。累计分配减少{low:.1f}%–{high:.1f}%；耗时降幅范围{slow:.1f}%–{fast:.1f}%（负值表示更慢），详细逐对数据保留。JFR诊断进程不计比较。仅共享主机微基准，不代表目标服务器、常驻/峰值内存或默认堆门验收。

399个模块源码/资源/POM在构建前冻结；基线/候选完整树分别压缩、每文件hash核验。{r['payload_files']}份归档载荷首次cwd `/`通过审计，{r['recorded_processes_exited']}个记录PID退出，全部外层句柄已收取。原始JFR包含环境信息，仅留本地且权限600；已归档完整ObjectAllocationSample导出及hash/投影，不发布环境值。无新实服运行，不将旧实服结果转授本JAR。复核：`python3 -B docs/evidence/p11/design-validation-allocation-20261128/audit_evidence.py docs/evidence/p11/design-validation-allocation-20261128`。**不要重跑已完成驱动或测量。**

Java21 SHA-256 `{r['artifacts']['java21']}`；Java25 `{r['artifacts']['java25']}`。target已恢复相同Java21构件。见[证据](evidence/p11/design-validation-allocation-20261128.json)和[审计](evidence/p11/design-validation-allocation-20261128-audit.json)。没有部署、推送或发布。

继续根据实际profile和阶段门推进。新个人后台存储的长期负载与最新成品默认堆门仍需本地新批次测量，不能借用历史构件结论；专用硬件/真人/组织身份和P9发布API仍不可代替。用户已确认暂缺外部资源，不重复追问；真实结算关闭，总目标active。

'''
p=ROOT/'docs/DEVELOPMENT_HANDOFF.md';text=p.read_text();needle='## 当前已完成的设计 codec 分配批次';assert needle in text;p.write_text(text.replace(needle,handoff+'## 前一批已完成的设计 codec 分配',1))
print('Evidence summary and phase/handoff records written')

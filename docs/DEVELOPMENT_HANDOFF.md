# StarGenesis 开发交接 · 2026-11-29

总目标为“继续开发完所有阶段”。版本 **4.0.0-SNAPSHOT**，分支 `main`，仓库 `addxiaoyi/StarGenesis`。**全部阶段尚未完成**；当前结论和外部验收门槛见 [阶段状态](PHASE_STATUS.md) 与 [验收操作表](ACCEPTANCE_RUNBOOK.md)。

## 当前已完成的蓝图图校验优化

工作目录 `.work/blueprint-graph-20261129`，基线 `82ee9e56`。`Blueprint`原来执行V次全连接扫描，现在用组件ID索引与单个有界int数组合并连通分组，按大小合并并压缩路径。所有端点/重复边仍逐条校验，最后才检查连通性；输入列表与失败优先级保持。`BlueprintAnalyzer`在组件分析时建立端点索引，未知模块也加入索引，保留未知类型及预算/距离问题的原顺序；无连接的单组件使用空映射。没有新增状态缓存、API、格式、hash或签名算法。

新增六项合同测试先在旧实现通过，旧/新定向各76项：独立BFS穷举1,099图×4种排列，最大128组件逆序链、256边连通图与孤立节点、已连通后的未知端点/重复边、报错优先级、不可变列表、未知模块与物理预算问题顺序，以及最大草稿断连失败后的检查点/预览/撤销不变。冻结429份源码/资源/POM，Java25再Java21 clean verify各 **1,602项 / 155套**，零失败/错误/跳过，模块边界通过。target及最后编译输出保持Java21。

同一探针只对旧Java21成品编译一次，运行旧21/新21/新25：各16组完整编辑流程涵盖1/2/8/32/128组件、链/稠密图、正反边序和方向、拒绝越权恢复与断连、旋转、撤销、预览、保存。每组来源、三份检查点、保存文件及结果总计81份输出，各构件逐字节一致。独立Python解析576个规范设计文档、144份检查点，重算240个形态哈希。Java21仅Blueprint、Analyzer及两个嵌套record共四个类条目变化；嵌套record的指令/常量完全一致，其他类字节不变。

性能使用三个配对轮次（旧/新、新/旧、旧/新）、四种输入、24个独立Java21 JVM和360样本。G1/256MiB、两个活跃处理器；每操作400ms且至少128次预热，五个200ms且至少64次样本。ThreadMXBean记录当前线程累计分配，包含完整形态分析及实际检查点编解码；每JVM取样本中位数，再跨三JVM取中位数。所有构建先结束，实服在全部测量后启动。

| 输入 | 构造分配减少 | 分析分配减少 | 完整编辑分配减少 | 完整编辑耗时中位数减少 |
|---|---:|---:|---:|---:|
| 1组件/0边 | 21.60% | 0.00% | 1.52% | 15.83% |
| 32组件/64边 | 11.21% | 50.77% | 3.99% | 14.91% |
| 128组件/256边 | 11.54% | 50.46% | 4.03% | 71.01% |
| 128组件逆序链 | 14.97% | 40.57% | 3.67% | 46.30% |

32组件分析约51866→25536 B/op，128组件分析194488→96344 B/op；完整编辑分别约3435195→3298274和13371461→12832138 B/op。共享主机耗时有波动：单组件分析总体中位数回退2.79%，第一配对回退106.60%；单组件完整编辑第一配对回退18.17%，32组件完整编辑第一配对回退2.75%。所有配对与样本保留于`benchmark-results.json`及压缩原始记录。没有整服、常驻/峰值堆或长测收益结论。

最终Java21在隔离loopback Paper/Folia上各25项实际菜单检查通过：两名非OP自动客户端、九种拒写重试、每端30次保持文件内容/inode/mtime/ctime的视图操作、自有JVM SIGKILL后恢复预览并保存。独立复核28份玩家记录、124个设计文档实例，核对旋转只提交一次、连接/断开、删除/撤销、保存清空历史及崩溃前后检查点一致。两JVM按场景终止、两JVM正常退出，全部进程已退出，无剩余测试队列。没有新增生产或夹具失败。

证据含原始构建报告、冻结源码、基线、全部字节对照及样本、实服日志/命令/快照和便携审计，压缩约1.30MB。见[证据索引](evidence/p2/blueprint-graph-20261129.json)与[审计](evidence/p2/blueprint-graph-20261129-audit.json)。复核命令：`python3 -B docs/evidence/p2/blueprint-graph-20261129/audit_evidence.py docs/evidence/p2/blueprint-graph-20261129`；只在临时目录解包，不运行服务器或修改已有记录。

Java21 SHA-256 `bdea937e391dea4fddf9ff038deff3597560093958c1ef5ba5a480a21b9cd85d`；Java25 `5ab956f7d3c16e02dda6b6894fa6eec490baf30aebcb0d7f6460ce6aef8eaddb`。本批没有默认堆门/30分钟/真人/组织/目标硬件/物理断电验收，默认512MiB与480MiB门保持。P9已发布原子API/生产adapter/业务授权及正式发布继续开放；用户暂无外部验收资源，不重复索要，真实结算关闭，总目标尚未完成。无需重跑本批已通过的构建或实服，后续从新的代码或测量证据继续。

## 前一已完成的跨服单调计时修复

工作目录 `.work/relay-monotonic-20261129`，基线 `4f36b45b`。已完成三个源发件箱的重试间隔、派发优先级，以及竞技玩家命令间隔/派发窗口的单调计时修复。新增内部 `RelayRetryTiming` 用差值计算经过时间；未发送使用null标记，兼容nanoTime负数起点及有符号回绕。工厂不再依赖墙钟；协议/竞技仍校验原签名里的绝对期限。计时状态只在内存中，重启立即重投原持久包，目标按原ID及内容去重。常量更名明确32次预算属于1秒窗口。

旧代码四项反例及原测试/XML保留；现定向67项通过。四项新增测试加三套公平性测试扩展为三种起点，共增加10项执行案例；包括差一纳秒未到期、恰好到期、40请求的窗口预算和三请求九轮派发。冻结428份源码/资源/POM，Java25再Java21 clean verify各1596项/154套，全部通过且无跳过；模块边界通过。Java21成品仅三个服务及其嵌套类共11个条目变化、增加一个helper；四种wire codec类字节相同。

最终Java21成品在隔离loopback目录通过六组实服验证：Paper/Folia协议各34、工厂各37、竞技各35，共212项。包括实际31.5秒存储延迟、排队超过期限且尚未开始的任务拒绝、ACK删除持久化、过期原包清理、工厂断线保包/重连、源提交中正常停服与重启。首次Paper协议脚本误报重启ACK超时；客户端诊断已收到成功消息、发件箱为空，独立解析目标最终文件证实原请求及摘要只提交一次。现connectBot允许在spawn前安装场景监听器；协议/工厂重连及竞技重启使用这一方式后通过实服。仅补跑失败的Paper协议，原通过Folia协议保持其初始脚本hash。最终复核另把竞技普通断线重连改为同一监听方式；该两行夹具补丁单独归档并通过语法检查，未重复已通过实服。Node五项和四个脚本语法检查通过，生产构件未因夹具修复重建。

独立Python解析最终24个原始请求包并现场验证HMAC（测试密钥不归档）；18份消息快照逐项复核请求摘要、期限及仅90/91/92/94四次投递，18份竞技快照重算arena/1哈希且前后一致，工厂两份账本质量总量224并核对领取/停服请求回执。最终六组24个服务加首轮四个服务均正常退出；**没有剩余运行队列，不重跑已经通过的构建或实服**。归档保存冻结源码、双JDK报告、两版实服脚本、全部原始服务日志/快照、首轮误报及审核脚本；[证据](evidence/p11/relay-monotonic-20261129.json)、[审计](evidence/p11/relay-monotonic-20261129-audit.json)。只读复核：`python3 -B docs/evidence/p11/relay-monotonic-20261129/audit_evidence.py docs/evidence/p11/relay-monotonic-20261129`。

Java21 SHA-256 `2e298c510fdaba02ae7343914daced9db2866b8200ef2b14d28bd45db03fa1b9`；Java25 `3a4ca1ac44b0fbf45dfa73069927300ed74dab742a5502ad42eeaeadaf8f4692`。target及最后编译输出均为Java21。本批无新性能/默认堆门/长测/真人/组织/目标硬件/物理断电验收；时间跳变只由单元测试注入，没有调整共享主机时钟。P9生产API/adapter/授权与正式发布继续开放，用户暂无外部资源，不重复索要。真实结算关闭，总目标尚未完成。

## 前一已完成的协议标识符修复与分配优化

工作目录 `.work/protocol-identifiers-20261129`，基线 `c826175e`。新增公共 `ProtocolIds`，用ASCII字符检查统一127字节上限；接入Protocol定义、Contract协议引用、芯片、许可、消息、跨服包及四个codec常量。协议与契约schema同步限制相应字段，通用设计ID/依赖和载荷资源ID仍为128。旧模型的128字符状态实际无法编码，基线探针保留了四种编码失败及登记已变更的反例。现在入口拒绝且不消耗序号/额度；已有合法信封的连续点、尾斜杠规则保持。历史128字符定义需作者缩短ID并更新引用、hash/签名，不会自动改写。

server ID和sender name也改为直接字符检查，原大小写、字符和长度行为保持。新增13项合同回归，穷举全部65536个UTF-16码元在相关位置，对照独立旧正则，并检查边界与随机混合值；覆盖登记/发送拒绝前不变性、127字节恢复续投、收件回执与清空后重放、协议schema和其他128字符用途。冻结427份源码/资源/POM，Java21/25 clean verify各 **1586项/154套**，无失败/错误/跳过，模块边界通过。

同一组仅对旧JAR编译的探针运行旧21/新21/新25。各31组合法案例的芯片、队列、收件箱、清空回执、请求、ACK和定义字节一致；独立Python解析372份状态、认证186个包、复核90份定义hash。90行边界输出证实128字符现在提前拒绝，两端新JDK结果相同。Java21成品新增一个类、改变14个类及两个schema资源；其中四种codec与两个嵌套类的指令/常量不变，仅类引用、调试行等元数据变化。

性能比较使用本批基线的既有按peer选钥实现，不再使用更早的逐peer尝试方案。三轮旧/新、新/旧、旧/新，12个独立Java21 JVM、840样本，1/8 peer、七条路径、合法与错误HMAC。G1/256MiB/两个活跃处理器，每操作400ms预热、五个200ms样本，每批均匀访问所有peer；ThreadMXBean计当前线程累计分配，完整认证与异常计入。下表为每JVM中位数再跨三JVM取中位数：

| 输入 | 1 peer 分配减少 | 8 peer 分配减少 |
|---|---:|---:|
| 七条合法验签路径 | 62.52%–77.47% | 61.35%–76.65% |
| 六条错误HMAC路径 | 60.77%–61.50% | 58.60%–59.13% |
| 错误HMAC的ACK路径 | 0% | 0% |

单peer合法消息入/出包12888→2904 B/op；八peer12848→3000 B/op。共享主机，少量独立解析和六对javap检查与测量重叠；全部原始样本/配对保留，耗时仅作诊断。合法路径耗时中位数下降29.36%–52.18%，错误ACK两组分别回退8.40%与1.52%；不计整服、常驻或峰值堆收益。

实服在测量全部结束后启动，Java21最终构件在隔离loopback目录运行Paper/Folia + Velocity，各 **70项**通过，共140项。复核84份玩家存档与50个实际ACK，临时测试密钥下HMAC独立通过；便携归档不包含密钥，重新核对原始字节/摘要/状态及现场HMAC审计记录。实服使用内置starter协议；127字节和路径语法边界由合同测试及构件探针覆盖。六个自有服务JVM正常退出，没有剩余运行队列。

首轮测试夹具将17字符名误作合法边界，已修正为16字符，保留原源码/XML/失败日志。另一次候选探针与测量驱动误在完整构建结束前启动，候选classpath失败、测量主动终止；全部作废样本单独保留。最终840样本均来自完成构建后的新序列，未重跑已通过构建或实服。归档见[证据](evidence/p4/protocol-identifiers-20261129.json)与[审计](evidence/p4/protocol-identifiers-20261129-audit.json)；只读复核：`python3 -B docs/evidence/p4/protocol-identifiers-20261129/audit_evidence.py docs/evidence/p4/protocol-identifiers-20261129`。

Java21 SHA-256 `c6a0afa7ec91992f809203867a118904911723a6737db9282bb91572a90cf9ec`；Java25 `3dc84f95c78b4758918fe431b28c1910409e23c3eb4670907e5423fcbde6eeed`；target已恢复Java21。本批无新的默认堆门/30分钟/真人/组织/目标硬件/物理断电验收。P9发布原子API/生产adapter/业务授权及正式发布继续开放；用户已确认外部资源暂缺，不重复索要。真实结算关闭，无推送/部署/发布，总目标尚未完成。

## 前一已完成的跨服验签路由优化

工作目录 `.work/relay-peer-routing-20261129/final`，基线 `24eb1692`。生产新增 `RelayPacketAuthentication`，接入消息收包/ACK、工厂与竞技收包，以及三个持久发件箱重试，共七条路径。多 peer 从有界、尚未认证的路由字段选择配置密钥，再调用原完整解码器；只有完整 HMAC、路由和格式检查通过才返回包。一个 peer 时无需读取包头，直接使用唯一密钥。竞技响应v4的额外路由版本字节已覆盖；编码、密钥防御复制、期限、响应绑定、权限、持久化和清理规则保持。

冻结427份源码/资源/构建文件，Java21/25 clean verify各 **1,573项 / 152套**，无失败/错误/跳过，模块边界通过。新增七项回归以原逐peer完整解码作为对照，覆盖1/8/32 peer中的每个成员、双向路径、三类竞技路由、旧/绑定响应、所有字节翻转与截断、已签名非法源/目标头、共享密钥/错误密钥、时间窗口及1–32字节标识。Java21只新增两个helper类条目、改变六个服务及其13个嵌套类；后者的指令和常量不变，四个wire codec及settings类字节相同。

最终性能测量采用旧/新、新/旧、旧/新三轮，18个独立Java21 JVM、42个操作组合、1,260个样本。G1/256MiB、两个活跃处理器；每操作预热400ms，五个200ms样本，每次至少128操作，每批均匀访问所有peer。测量完整认证和拒绝异常，使用当前线程累计分配计数；不包含磁盘、worker或Minecraft。构建先完成，实服在测量后启动；共享主机既有任务保持。下表为每JVM中位数再跨三JVM取中位数，范围涵盖七条路径，负值代表回退：

| peer数 / 包类型 | 分配减少 | 样本耗时减少 |
|---|---:|---:|
| 1 / 合法 | 0.00%–1.42% | -0.69%–16.86% |
| 1 / 错误HMAC | 1.20%–2.68% | -11.25%–16.95% |
| 8 / 合法 | 56.02%–66.34% | 70.09%–75.87% |
| 8 / 错误HMAC | 82.87%–85.78% | 82.35%–84.44% |
| 32 / 合法 | 85.09%–89.71% | 91.41%–93.49% |
| 32 / 错误HMAC | 95.56%–96.40% | 95.49%–96.34% |

单peer竞技收包拒绝、竞技出包拒绝、工厂出包拒绝的耗时分别回退11.25%、7.34%、6.37%，合法竞技出包回退0.69%。全部配对结果保留在 `benchmark-results.json`，不将操作测量推广为整服、常驻或峰值堆收益。首版单peer也预读包头，出现较大耗时回退，已替换；首版双JDK、1,260样本及Paper消息70检查单独保留于 `first-candidate.tar.gz`，不转授最终构件。

最终Java21构件实服检查如下；全部使用隔离目录与loopback端口、离线自动客户端。Paper/Folia功能检查可并行，性能测量期间没有本任务实服运行。

| 场景 | Paper | Folia |
|---|---:|---:|
| 消息/冲突ACK/旧回执/时钟/损坏存档 | 70 | 70 |
| 工厂请求/响应绑定与重放 | 19 | 19 |
| 独立竞技 / 静态权威竞技 | 34 | 40 |
| 三节点mTLS etcd集群接管与崩溃恢复 | 21 | — |
| 工厂WAL、目录故障、崩溃和重启后重放 | 32 | 32 |

共 **337项**通过。独立审计解码84份消息存档、50个实际ACK，复核工厂/竞技快照、请求摘要与HMAC、集群8份检查点及设计hash；集群夹具未导出临时密钥，不宣称离线重新验其HMAC。最终工厂两端各9个原始请求包、重启后各4个请求包的HMAC独立通过，领取原包和重放字节一致，最终tick5且无未完成任务。最新完整行捕获器还在这26个实际包上复核，拒绝无换行的不完整观察结果。

两项测试竞态已修复并保留原失败：`first-runtime`中的Paper完整19项有一项观察失败，正确绑定响应后来出现在原日志且请求已完成；`second-runtime`中的Paper在4检查后按排队聊天读取已被正确确认删除的outbox，产生ENOENT。现在等待完整观察行，按请求ID捕获目标实际收到的原始包，并在每次命令前开启目标观察器以覆盖重启。Node五项包括逐字符分段日志、错误请求ID/响应/截断包。初次定向夹具误用竞技期限、两次错误清理Set import导致的编译失败也原样保留；生产最终源码未因实服夹具修复重建。

578份归档载荷从cwd `/`便携审计通过：[证据](evidence/p11/relay-peer-routing-20261129.json)、[审计](evidence/p11/relay-peer-routing-20261129-audit.json)、[完成记录](evidence/p11/relay-peer-routing-20261129-completion.json)。复核：`python3 -B docs/evidence/p11/relay-peer-routing-20261129/audit_evidence.py docs/evidence/p11/relay-peer-routing-20261129`。最终工作目录记录的100个进程均退出，其中49个服务JVM含五次主动SIGKILL；其余正常退出，三个etcd成员按夹具流程终止。首版另三个服务正常退出。没有剩余运行队列，**不要重启已完成构建或实服**。

Java21 SHA-256 `010d8a321cfcf028249dafe81502852ee5fed16b545c9d9419744f365cf996f4`；Java25 `a584a06566401ed4c9cf08432340b5562d30a4b945c127a43e7c19b0fc2ab319`；target已恢复Java21。本批没有新的默认堆门/30分钟/真人/目标硬件验收。默认完整堆门、P9发布原子API/生产adapter/授权、组织及正式发布仍开放；用户已确认外部资源暂缺，不重复索要。真实结算关闭，总目标仍未完成，无推送/部署/发布。

## 前一已完成的玩家状态读取分配优化

工作目录 `.work/player-state-load-20261129`，基线 `bef8ffc2`。此前完整JFR中100条选取事件包含 `PlayerStateStore.load` 的迁移Supplier与嵌套字段流；lambda约32972208字节为抽样权重，不是精确累计分配或保留内存。被分析的包装层源码与本批基线字节相同，profile/source哈希和事件投影保留在 `profile-evidence.json`。

生产只改 `PlayerStateStore`：注册时建立最多8个不同字段名的不可变集合，直接循环检查已有记录和快照提交；玩家接口仍核对完整NamespacedKey。先读实际文件再进入缺失记录的迁移分支，省去已有文件读取的捕获Supplier。没有缓存或省略目录屏障，空记录仍首次提交，未知字段拒绝、异常类/消息/原因和存储不确定暂停规则保持；文件格式、权限与提交边界不变。

两项新增合同测试先在旧实现通过，旧包装层12项、定向31项通过。冻结422份源码/资源/POM，最终Java21/25 clean verify各 **1566项/151套**，无失败/错误/跳过，模块边界通过。Java21成品仅包装层及两个嵌套类共三个条目变化。成品探针只对旧JAR编译一次，同一class运行旧21/新21/新25：每份286案例，含1/2/8字段的全部262种子集、21项拒绝和3项采集后旧PDC变化的迁移。四次权威读共16个目录屏障，零写入、零旧PDC访问；返回数组改变后重读仍恢复磁盘内容。795份合法记录独立解码，字节及异常链均相同。

测量固定旧/新、新/旧、旧/新三轮顺序，18个独立Java21 JVM、270样本，每字段256字节，每操作预热1500毫秒，五个500毫秒样本且每次至少20次。G1/256MiB、两个活跃处理器，ThreadMXBean统计当前线程累计分配，实际文件和目录刷盘包括在内；不含worker或Minecraft。以下为每JVM中位数再跨三JVM取中位数：

| 字段数 / 操作 | 旧 B/op | 新 B/op | 分配减少 | 旧 μs/op | 新 μs/op |
|---|---:|---:|---:|---:|---:|
| 1 / read-all | 9256 | 8856 | 4.32% | 516.44 | 22.71 |
| 1 / read-player | 9256 | 8856 | 4.32% | 23.54 | 18.62 |
| 1 / read-snapshot | 9256 | 8856 | 4.32% | 558.67 | 19.32 |
| 2 / read-all | 10168 | 9768 | 3.93% | 42.60 | 391.61 |
| 2 / read-player | 10176 | 9768 | 4.01% | 210.50 | 63.82 |
| 2 / read-snapshot | 10168 | 9768 | 3.93% | 41.91 | 70.41 |
| 8 / read-all | 16208 | 14912 | 8.00% | 51.22 | 493.81 |
| 8 / read-player | 16232 | 14912 | 8.13% | 247.81 | 39.85 |
| 8 / read-snapshot | 16208 | 14912 | 8.00% | 41.22 | 381.55 |

共享主机耗时变化很大，2/8字段多组变慢；第二轮2字段三种操作的配对分配分别增加5.35%、1.71%、6.92%。这些样本全部保留，不删除异常点，也不归因为已证明的主机干扰。本批只确认上述所测分配中位数下降，不宣称延迟、整服、常驻或峰值堆改善。

Java21成品Paper/Folia四离线非OP客户端、六域短测，默认G1/512MiB、原480MiB门，无JFR或显式GC。独立核对394份快照、48份最终记录、字段链、实验室动作重放和生态hash/守恒；232次共同事务字节相同，两个服务正常退出。

| 运行 | 毫秒 | 事务 | 快照 | 定期堆峰值 MiB | GC 峰值 MiB | 定期门 / GC 门 |
|---|---:|---:|---:|---:|---:|---|
| paper-personal | 120001 | 236 | 198 | 469.980 | 483 | 通过 / 失败 |
| folia-personal | 120000 | 232 | 196 | 415.813 | 471 | 通过 / 通过 |

125份归档载荷、459份运行文件从cwd `/`首次便携审计通过，见[证据](evidence/p11/player-state-load-20261129.json)、[审计](evidence/p11/player-state-load-20261129-audit.json)、[完成记录](evidence/p11/player-state-load-20261129-completion.json)。只读复核：`python3 -B docs/evidence/p11/player-state-load-20261129/audit_evidence.py docs/evidence/p11/player-state-load-20261129`。39个记录进程均退出，含两个服务JVM；全部会话已收取，**没有运行队列，不重启已完成构建或实服**。

Java21 `0a6bd6a2ce79977c0e56dedcecd62a9244ca936b847b5df812b2609c22c1b0c0`，Java25 `0df57251026d2e6ccb836b94850ea82627afa7db7f5453f8fdc70aedc08067c6`，target恢复Java21。本批没有新30分钟、重启、目标硬件或外部验收；默认完整堆门、P9生产API/adapter/授权、真人/组织及正式发布仍开放。用户已确认外部资源暂缺，不重复索要；真实结算关闭，总目标active，无推送/部署/发布。

## 前一批已完成的工厂与竞技响应绑定修复

工作目录 `.work/peer-response-binding-20261129`，基线 `2da296c8`。旧源端只核对 UUID、玩家和 peer 等头字段；同身份不同命令的成功/拒绝响应会删除原包。两项新回归先在旧生产代码实际触发 `NoSuchFileException`，原源码、失败 XML 和日志保留。已有“读后文件被替换”的保护无法覆盖响应读入前就内容不同的情况。

工厂响应使用 v2、竞技响应使用 v4，HMAC覆盖完整请求正文SHA-256（不含请求HMAC）。源端读取持久原包后核对摘要，随后保留原有删除前字节复核、刷盘和在线状态检查。集群持久包保留首次目的地，比较时按响应成员重建实际转发包；本机接管仍用完整请求相等。请求/通知仍是原v1/v2/v3，工厂WAL/回执和房间存档格式保持。两类packet模型在签名前拒绝孤立UTF-16代理项，避免不同字符串均编码成问号。编码、摘要工作有既有字节上限；本批未测量性能收益。

冻结422份源码/资源/POM，定向最终67项、Java21/25 clean verify各 **1564项/151套**，无失败/错误/跳过；模块边界、Node四项helper检查及脚本语法通过。新增八项回归含全部65536个UTF-16码元、4096字节响应预算、旧响应保留、错误命令和集群目的地。旧21/新21/新25成品各56组wire探针：旧40接受、新32接受，八组有损代理项输入现在拒绝；32组合规请求字节完全相同。独立Python核对128个新响应摘要及HMAC，两新JDK输出一致。Java21只有八个预期生产类及其嵌套类共18个条目变化，摘要值类仅注释变更。

实服均为隔离目录的自动离线客户端，经Velocity和生产载体通信。测试夹具只经控制台占用目标准入额度、投递测试签名响应和记录wire；错内容/旧响应必须保留原包且不反馈，释放额度后的真实目标响应才完成原请求。

| 运行 | 检查 | 秒数 | 结果 |
|---|---:|---:|---|
| baseline-factory / Paper | 19 | 56.0 | 三项预期失败 |
| baseline-arena / Paper独立模式 | 34 | 135.7 | 三项预期失败 |
| paper-factory | 19 | 57.8 | 通过 |
| folia-factory | 19 | 59.5 | 通过 |
| paper-arena / 独立模式 | 34 | 134.9 | 通过 |
| folia-arena / 静态权威 | 40 | 168.8 | 通过 |
| paper-cluster / 三节点mTLS etcd | 21 | 184.7 | 通过 |

旧实服失败均为旧成功/拒绝响应误删原包，以及实际回复无请求摘要；其他原流程通过。当前构件共133项通过。独立审核36个请求/响应wire包、六组前后快照及八个集群快照，共20份；工厂状态hash/资源守恒、竞技state hash、集群规范设计hash均复算。三份工厂运行快照字节相同。接管前后、已提交未确认请求的重试/重放/进程崩溃恢复字节一致。集群运行未导出测试peer密钥，因此独立审核该排队包的字段及hash，不宣称重新验HMAC；其他六组运行只归档显式标注的隔离夹具密钥，无生产密钥或etcd TLS私钥。

首次独立审计错误地把竞技尾部校验规则套用于工厂SGFC格式，原脚本、错误及说明保留在`first-audit/`及`full-audit.*`；改用已有独立工厂解码器复算语义hash/守恒后通过，未改生产或重跑构建/实服。133份载荷（含422文件源码压缩包、197文件脚本压缩包）从cwd `/`便携审计通过。54个归档进程记录均退出，后续归档及便携审计也已结束；30个服务JVM含四次主动SIGKILL、其余退出0，三个etcd成员由夹具SIGTERM关闭，helper退出0。工具会话62469、65152均已收取，**无运行队列，不重启已完成构建/实服**。

见[证据](evidence/p11/peer-response-binding-20261129.json)、[审计](evidence/p11/peer-response-binding-20261129-audit.json)、[完成记录](evidence/p11/peer-response-binding-20261129-completion.json)。只读复核：`python3 -B docs/evidence/p11/peer-response-binding-20261129/audit_evidence.py docs/evidence/p11/peer-response-binding-20261129`。

**所有参与工厂/竞技relay的后端须同步升级。** 先排空旧请求、停服备份，再更换插件；混跑可能目标已执行但无法确认。保留原ID并查询结果，竞技原期限不延长；回退恢复旧确认规则。详见[工厂](FACTORY_ENGINE.md)、[竞技](ARENA_RULESETS.md#cross-server-room-commands)与[集群](ARENA_CLUSTER.md)。Java21 `775ef9fdba2c7b2474d6136957231fe9affe78a5c34a3e2fa1fdf192b1ab944e`，Java25 `df208522bae27400e354236bb22f9ad87511836ccf04044bb254ae9f5d7685dd`，target已恢复Java21。

本批无性能/默认堆/新30分钟或外部验收结论，不转授旧构件测量。默认完整堆门、P9发布原子API/生产adapter/业务授权、真人/组织/目标硬件及正式发布仍开放。用户已确认外部资源暂缺，不重复索要；真实结算关闭，总目标active，无推送/部署/发布。

## 前一批已完成的标识符校验分配优化与堆诊断

工作目录 `.work/identifier-validation-20261129`，基线 `06218c4d`。先接续 `.work/personal-heap-diagnosis-20261129` 的当前构件诊断：旧录制默认五层导出遗漏插件调用；同一录制展开后经过插件栈的抽样权重15.40%。新基线录制使用stackdepth128、120秒，3467条事件、无截断、最大75层，插件栈13.33%、自然刷怪67.02%。两份不同录制不能当作受控改善对照。原始JFR与直方图仅保留在忽略目录，归档是类/计数/调用栈投影。

诊断运行240378毫秒，四离线非OP客户端、六域，456事务/344快照/24最终记录独立核验通过。150秒时显式live histogram触发Full GC，263884312字节浅对象总和（251.66MiB），插件命名类浅对象160520字节；这不包括被插件引用的数组/集合归属，不是retained size，也不能用一次快照排除泄漏。定期475.012MiB、GC峰值484MiB，原480MiB门失败。自有服务正常结束。41份归档文件便携审计通过：[证据](evidence/p11/personal-heap-diagnosis-20261129.json)、[审计](evidence/p11/personal-heap-diagnosis-20261129-audit.json)。没有修改刷怪/世界配置或宣称自然堆验收。

依据本次栈中的DesignId和Checks.token匹配器分配，生产仅修改这两个类。使用长度有界的ASCII字符扫描；原namespace32/path95/token64上限、连续点与尾斜杠规则、空值异常与消息、公开接口不变。无缓存、schema/存档/hash/签名/权限变化。

新增五项合同测试先在旧实现通过，再对新实现通过。独立原正则覆盖全部65536 UTF-16码元的不同字符位置、边界及确定性混合输入。冻结421份源码/资源/POM，Java21/25正式clean verify各1556项/150套，无失败/错误/跳过；两JDK各10项签名互通、75项组织签名、模块边界通过。旧21/新21/新25各2383模型案例（405接受）、212文档案例（81接受/131拒绝）结果相同，异常类型/消息相同；独立复算243份规范文档字节和hash。Java21成品全条目对照仅DesignId.class与Checks.class改变，DesignId公开签名完全相同。

测量预先固定三轮旧/新、新/旧、旧/新顺序，共12个独立Java21 JVM、240样本。每操作预热2秒、五个500毫秒样本；标识符至少10000次，文档操作采用既有probe的最低次数约束。ThreadMXBean统计当前线程累计分配，volatile保留输出，G1/256MiB；本任务构建/签名完成后测量，实服在测量结束后启动，共享主机原有任务照常运行。以下每JVM中位数再跨三JVM取中位数：

| 操作 | 旧 B/op | 新 B/op | 分配减少 | 样本耗时减少 |
|---|---:|---:|---:|---:|
| designIdLimit | 224.0 | 16.0 | 92.86% | 82.44% |
| designIdShort | 224.0 | 16.0 | 92.86% | 64.95% |
| tokenLimit | 208.0 | 0.0 | 100.00% | 73.32% |
| tokenShort | 208.0 | 0.0 | 100.00% | 51.63% |
| editorResumeChangePreviewCheckpoint | 7825143.5 | 7368906.7 | 5.83% | 5.32% |
| freshLoad | 340504.0 | 313704.0 | 7.87% | 6.98% |
| freshWriteEdited | 540680.0 | 513848.0 | 4.96% | 9.75% |
| reusedWriteEdited | 540664.0 | 513832.0 | 4.96% | 7.32% |

完整编辑的三轮配对耗时减少分别15.48%、-3.69%、0.66%，全部原样保留；本批确认操作分配下降，不将中位数或单轮结果推广成整服速度/常驻/峰值堆收益。标识符仅测成功输入；非法输入异常继续分配。

Java21成品Paper/Folia各约120秒，默认G1/512MiB、原480MiB门，无JFR或显式GC。四离线非OP客户端六域个人菜单操作，独立复核SGPS字节/字段链、实验室动作重放、生态hash/守恒；两个服务正常退出。

| 运行 | 毫秒 | 事务 | 快照 | 定期堆峰值 MiB | GC 峰值 MiB | 定期门 / GC 门 |
|---|---:|---:|---:|---:|---:|---|
| paper-personal | 120000 | 236 | 198 | 461.646 | 483 | 通过 / 失败 |
| folia-personal | 120000 | 232 | 196 | 447.522 | 481 | 通过 / 失败 |

两端232次共同事务完全相同。归档及cwd `/`便携审计通过：[证据](evidence/p11/identifier-validation-20261129.json)、[审计](evidence/p11/identifier-validation-20261129-audit.json)。复核命令：`python3 -B docs/evidence/p11/identifier-validation-20261129/audit_evidence.py docs/evidence/p11/identifier-validation-20261129`。本批全部构建、测量和实服已结束，**不要重启已完成队列**。

Java21 `eab42fa80e94e2954e161bc661f1279a64ba55561bb17933f6044fa99296f21f`；Java25 `72bff29fa221ebba29326d8319301f9c789378f842bb6af0e6d774ad03d7f0d4`；target恢复Java21。默认完整堆门保持开放，没有新30分钟验收；P9发布原子API/生产adapter/业务授权、真人/组织/目标硬件和正式发布仍待条件。用户已确认外部资源暂缺，不重复索要；真实结算关闭，总目标active，无推送/部署/发布。

## 前一批已完成的性能测量时间边界修复

工作目录 `.work/benchmark-window-20261129`，基线 `d2c94ae5`。发现旧驱动对负载持续时间四舍五入到整秒：1800.400秒结束时会漏掉1800.200秒的有效GC峰值，1800.600秒结束时会误计1800.800秒的停服GC。原脚本复现两种相反误判；前一生态构件Folia的508MiB峰值发生在负载开始后5.392秒，是真实失败，不因本次修复改判。

生产Java与插件成品未变。驱动改为format 3，保存毫秒起止时间、整数毫秒持续时间及单独的清理开始时间；秒数和周期采样时间保留小数。成功路径在最后检查与清理前固定边界，异常路径也在清理前捕获边界。独立审计核对时间字段、持续时间、采样范围及清理顺序，并拒绝携带新时间字段却降级版本的结果。format 1/2仍按原记录边界解释，不能从旧整数秒结果补造精确结束时间。

Node **34** 项、Python **17** 项通过，模块边界和脚本语法通过；35组毫秒边界用例经Node/Python独立复核，旧舍入方式在其中13组误判。涵盖负载结束前1毫秒、边界、结束后1毫秒与499/500/501毫秒舍入点；四份历史报告的新旧审计完整结果一致，原默认失败与reserve20通过保留。首次复现工具遗漏一个本地helper依赖，模块加载失败；补齐后执行，空输出和失败说明保留。

使用前批已测试的同一Java21构件`0c9c0651bdb4464d5a46b9d7401be52f0ecaa69a6d7ede0268eb9808ded2f7dd`运行Paper/Folia，四非OP自动客户端、六域，共472事务。存档、文档字段、实验室重放与生态hash/守恒核对通过，236次共同事务字节相同。两个服务正常退出；新证据直接核对GC绝对时间与毫秒边界，结束后事件保留在日志中但不计入负载门：

| 运行 | 实测秒数 | 事务 | 负载内 / 结束后 GC 次数 | 定期堆峰值 MiB | 负载内 GC 峰值 MiB | 定期门 / GC 门 |
|---|---:|---:|---:|---:|---:|---|
| paper-personal | 120.001 | 236 | 8 / 3 | 475.516 | 484 | 通过 / 失败 |
| folia-personal | 120.000 | 236 | 8 / 3 | 443.994 | 464 | 通过 / 通过 |

原512MiB配置和480MiB门不变，本次Paper失败、Folia短测通过，默认完整堆门继续开放；本次没有性能加速或新30分钟验收结论，Folia短测不替换前一失败。71份文件归档，便携审计从cwd `/`通过，9个记录进程结束。见[证据](evidence/p11/benchmark-window-20261129.json)、[审计](evidence/p11/benchmark-window-20261129-audit.json)与[完成记录](evidence/p11/benchmark-window-20261129-completion.json)。复核：`python3 -B docs/evidence/p11/benchmark-window-20261129/audit_evidence.py docs/evidence/p11/benchmark-window-20261129`。本批运行全部结束，不重启已完成队列。

Java构件路径仍为上一批生态优化目录与target，本批不重跑Java构建。P9已发布原子API/生产adapter/授权、真人/组织/目标硬件和正式发布仍开放；用户已确认外部资源暂缺，不重复索要。真实结算关闭，总目标active，无推送/部署/发布。

## 前一批已完成的生态状态哈希分配优化

工作目录 `.work/ecology-digest-buffer-20261129`，基线 `1caf92e3`。前一批JFR中生态状态哈希栈估算分配16,741,432字节，主要来自完整字节流的`toByteArray`复制；该批旧/新与本批基线的EcologyWorld类SHA相同，归档保留原采样投影和类哈希核对，没有重复采样。抽样权重不是精确累计分配。

生产仅修改`EcologyWorld`：以单次操作私有1KiB缓冲向SHA-256写入原始有序字段，关闭流后计算摘要，省去完整状态字节数组及末次复制。没有缓存、共享可变摘要器、引擎版本、哈希格式、模拟规则或存档格式变更。旧v1/v2/v3迁移和v4恢复仍经过原校验。

421份源码/资源/构建文件冻结。定向15项、双JDK clean verify各**1551项/148套**通过；含原100000步恢复测试。Java21成品新增私有StateHashOutput，仅改变EcologyWorld及其MutableOrganism类条目，公共API与内部类方法反汇编相同，其他全部包条目不变。三份成品各21组输入、246个状态/拒绝结果一致，检查点与步骤事件字节相同，含每步事件文本、基因编辑、反应删除/恢复、灭绝与终态。独立Python复核753份检查点的哈希及物质/能量守恒；固定2047/2048/2049字节哈希边界，本批最大哈希输入为261312字节，覆盖64物种、48反应、每侧16物种及256个体的网络。

首次最大名称夹具超过DesignId路径95字符限制，被旧构件拒绝；改为32字符namespace和95字符path。随后复制资源因父目录不存在而失败，四项新测试缺文件；补齐父目录后15项通过。两次夹具准备错误的原源码/部分输入/classes/报告/日志/退出均保留，生产没有因此改动。首次独立审核把诊断results.json的Map.of字段随机顺序误当成字节兼容性；唯一差异为汇总字段顺序，改为结构化比较诊断结果，检查点与事件仍逐字节；原审核失败保留，没有重跑构建或探针。基线验证后只在探针添加真实personalResumeStepSave测量操作，prepare/verify体保持；原探针与范围说明已归档。

初版使用JDK BufferedOutputStream，双JDK和字节兼容性均通过，但18JVM完整测量出现个人恢复/保存耗时回退；全部300样本、构件哈希、构建/夹具失败记录及48个进程退出保存在first-candidate.tar.gz。未对该中间候选运行实服。最终改为单次操作私有缓冲，避免通用流每字段锁开销；重新构建、对照和测量，原数据未删除或替换。

预先固定18个独立JVM：旧/新、新/旧、旧/新三轮，个人历史、256个体、最大网络三输入；每操作预热3秒且至少300次，五个1秒样本且至少50次，共300样本。ThreadMXBean统计当前线程累计分配，volatile保留结果；本任务构建与实服不和测量重叠，共享主机已有进程照常运行。下表为每JVM中位数再跨三JVM取中位数，负值表示回退，全部配对结果保留：

| 输入 / 操作 | 旧 bytes/op | 新 bytes/op | 分配减少 | 样本耗时减少 |
|---|---:|---:|---:|---:|
| full-population / restore | 113632.0 | 30264.0 | 73.37% | 41.44% |
| full-population / restoreStepCheckpoint | 565576.0 | 232208.0 | 58.94% | 37.20% |
| full-population / stateHash | 85000.0 | 1720.0 | 97.98% | 50.61% |
| max-network / restore | 1095496.0 | 310936.0 | 71.62% | 22.09% |
| max-network / restoreStepCheckpoint | 4829288.0 | 1693032.0 | 64.94% | 12.54% |
| max-network / stateHash | 1043256.0 | 258584.0 | 75.21% | 35.12% |
| personal-history / personalResumeStepSave | 165472.0 | 104736.0 | 36.70% | 18.06% |
| personal-history / restore | 19168.0 | 9056.0 | 52.75% | 32.99% |
| personal-history / restoreStepCheckpoint | 92112.0 | 51672.0 | 43.90% | 22.87% |
| personal-history / stateHash | 12456.0 | 2376.0 | 80.92% | 31.69% |

这些结果只覆盖真实哈希、恢复、推进/检查点及个人会话恢复/推进/保存操作，不能推断整服速度、常驻/峰值堆或目标硬件表现。

新构件Paper/Folia各181秒默认G1/512MiB，四非OP离线客户端、六域个人负载；独立核对存档、文档变化、实验室重放和生态哈希/守恒。两端共有344次事务字节相同，两个服务JVM正常退出。未新增30分钟/真人/硬件验收：

| 运行 | 事务 | 快照 | 定期堆峰值 MiB | GC 峰值 MiB | 定期门 / GC 门 |
|---|---:|---:|---:|---:|---|
| paper-personal | 348 | 273 | 481.558 | 484 | 失败 / 失败 |
| folia-personal | 344 | 270 | 436.646 | 508 | 通过 / 失败 |

见[证据](evidence/p5/ecology-digest-buffer-20261129.json)、[审计](evidence/p5/ecology-digest-buffer-20261129-audit.json)、[完成记录](evidence/p5/ecology-digest-buffer-20261129-completion.json)。150份归档文件、42个记录进程已退出，便携审计cwd `/`通过。只读复核：`python3 -B docs/evidence/p5/ecology-digest-buffer-20261129/audit_evidence.py docs/evidence/p5/ecology-digest-buffer-20261129`。本批构建、测量和实服运行均已结束；**不要重启已完成build/测量/runtime**。

Java21 `0c9c0651bdb4464d5a46b9d7401be52f0ecaa69a6d7ede0268eb9808ded2f7dd`；Java25 `821b63c167c01c0c882fdaff8b49301f11457f3ee71fdd2fbdc8b4c4ae99bcae`；target恢复Java21。默认480MiB完整堆门、P9发布原子API/adapter/授权、真人/组织/目标硬件与正式发布仍开放。用户已确认外部资源暂缺，不重复索要；真实结算关闭，总目标active，无推送/部署/发布。

## 前一批已完成的设计规范编码分配优化

工作目录 `.work/design-canonical-stream-20261129`，基线 `e942200`。先对当前旧构件运行180秒个人负载，并在准备完成后采样120秒JFR：4498条分配事件，`DesignCodec.canonical` 最近插件调用方权重29,829,680字节；完整栈确认主要为JSON树复制的映射和容器。抽样权重不是精确分配总量。原始JFR留在忽略目录、权限600；归档仅保留分配事件的权重、类和栈投影。

生产仅修改`DesignCodec`：按Java字符串顺序直接输出字段，用原Jackson字符生成器及标量序列化规则，省去规范化时整棵ObjectNode/ArrayNode复制。编辑者集合排序、普通数组顺序、Unicode/控制字符转义、严格解码和预算检查保持；摘要只省略根metadata.hash，嵌套依赖hash仍覆盖。没有格式迁移、权限放宽、自动重签旧hash或跨操作共享文档。

412份源码/资源/构建文件冻结。定向51项、Java21/25各**1547项/147套**，无失败/错误/跳过；两JDK各10项签名互通、75项组织签名及模块边界通过。旧21/新21/新25各212个兼容性用例（81接受/131拒绝），逐字节及异常类型/消息一致；独立Python复算243份有效输出的规范字节和hash。包括迁移、旧hash拒绝、权限、262144字节边界、控制字符、Unicode、无效字段名及畸形editors。Java21仅四个DesignCodec类条目改变，公共API和三个内部类方法反汇编相同。

第一轮新增夹具签名使用小写控制字符转义且漏依赖version，第二轮替换了合约必需的协议依赖，均被旧构件拒绝。修正仅限夹具；两轮脚本、原结果、日志、退出记录与用确定性原脚本重建的输入保留，重建未重跑验证。最终夹具先经旧构件通过，才用于新构件对照。

预先固定18个独立JVM：三轮旧/新、新/旧、旧/新，3种输入；每操作预热4秒且至少500次，5个1秒样本且至少100次。ThreadMXBean统计当前线程累计分配，volatile保留结果；构建/签名已结束，实服在测量结束后运行。共享主机，全部300样本和每轮配对保留。以下为每JVM中位数再跨三JVM取中位数，负值表示回退：

| 输入 / 操作 | 旧 bytes/op | 新 bytes/op | 分配减少 | 样本耗时减少 |
|---|---:|---:|---:|---:|
| at-limit / freshLoad | 5003680.0 | 4567984.3 | 8.71% | 4.26% |
| at-limit / freshWriteEdited | 9241901.2 | 8305345.6 | 10.13% | -0.28% |
| at-limit / reusedWriteEdited | 9241632.0 | 8305280.0 | 10.13% | -1.29% |
| program / freshLoad | 15976.0 | 13856.0 | 13.27% | 7.04% |
| program / freshWriteEdited | 26680.0 | 22112.0 | 17.12% | 2.86% |
| program / reusedWriteEdited | 26664.0 | 22096.0 | 17.13% | 13.09% |
| program-64 / editorResumeChangePreviewCheckpoint | 7880937.8 | 7824914.9 | 0.71% | 1.02% |
| program-64 / freshLoad | 342880.0 | 340472.0 | 0.70% | 9.25% |
| program-64 / freshWriteEdited | 545584.0 | 540648.0 | 0.90% | 6.85% |
| program-64 / reusedWriteEdited | 545568.0 | 540632.0 | 0.90% | 0.71% |

不能从单线程编码/编辑器分配和耗时推断整服速度、常驻堆或默认堆门。64节点编辑恢复、改参数、预览和检查点均为真实路径。

当前新构件Paper/Folia各180秒默认G1/512MiB个人负载，四名非OP离线客户端、六个域；两端和基线的存档、字段变更、实验室重放和生态hash/守恒独立复核，共有344次事务字节相同。三个JVM正常退出；无新30分钟长测、真人或目标硬件验收，带JFR的旧基线不能用于整服速度对照。

| 运行 | 事务 | 快照 | 定期堆峰值 MiB | GC 峰值 MiB | 定期门 / GC 门 |
|---|---:|---:|---:|---:|---|
| baseline-profile | 352 | 276 | 476.330 | 484 | 通过 / 失败 |
| paper-personal | 344 | 270 | 483.032 | 484 | 失败 / 失败 |
| folia-personal | 344 | 270 | 475.459 | 490 | 通过 / 失败 |

见[证据](evidence/p11/design-canonical-stream-20261129.json)、[审计](evidence/p11/design-canonical-stream-20261129-audit.json)及[完成记录](evidence/p11/design-canonical-stream-20261129-completion.json)。187份归档文件、62个已记录进程退出；便携审计从cwd `/`通过。只读复核：`python3 -B docs/evidence/p11/design-canonical-stream-20261129/audit_evidence.py docs/evidence/p11/design-canonical-stream-20261129`。测量与运行全部结束，**不要重启已完成构建/测量/实服**。

Java21 `79580519e1ae9998876e6dd296b466167b10657b598762bcffff3de8854b3aa2`；Java25 `510c0f9404ce3565a941a76801c3c4ca4a7444ec6894387af38fed4215b5ccbb`；`target`恢复Java21。默认480MiB完整堆门、P9已发布原子API/生产adapter/授权、真人/组织/目标硬件及正式发布仍开放。用户已确认外部资源暂缺，不重复索要；真实结算关闭，总目标active，无推送/部署/发布。

## 前一批已完成的跨服请求与回执绑定

工作目录 `.work/protocol-request-binding-20261129`，基线 `551c752`。旧实现仅按消息 ID 确认成功：同 ID 改载荷的回归实际返回 `[true,true]`，构件探针也复现改来源/到期时间被误确认。生产现在对规范 v1 包正文（含全部字段、不含 HMAC）计算 SHA-256；inbox v3 与消息一同原子保存摘要，ACK v2 认证同一摘要，源端核对原持久包再删除 outbox。同 ID 冲突返回该冲突请求的负 ACK，原回执不变。新 helper 使用四个 long 的不可变值保存摘要，不暴露可变数组。

精确原请求重试保持一次 inbox 读取、零写入，清空消息/重置芯片/撤权/损坏无关芯片及重开 worker 后仍确认旧成功。v1/v2 可读取；v2 无法证明原请求，活跃旧回执保持未知，不发终止 ACK、不补写摘要或重复投递。普通变更编码 v3 并保存未知标记；过期后按既有新投递清理规则回收。最大128消息+1700绑定回执实测650276字节，编码/捕获上限655360字节；外层SGPS和字段名不变。

**ACK v2 需要跨服后端配套升级，旧插件不读 inbox v3。** 升级前停止新增发送、等待原包排空/到期、正常停服备份；混跑可能落盘但无法确认，不能据此重新发新 ID。回退须使用升级前备份并评估之后的新消息。详见 [协议文档](PROTOCOL_ENGINE.md)。本批未部署或触碰现有服务。

408份源码/资源/POM在构建前冻结，Java21/25 clean verify各 **1544项/147套**，无失败/错误/跳过，边界通过。新增21项回归；旧构件及新双JDK各13个文件探针，独立解码72份有效记录并核对原包/尝试包；6份故意损坏记录保留。Java21新增2类、17个既有class条目变化，均在P4实现范围；请求v1包字节对照不变。

最终Paper/Folia+Velocity各 **70项**通过，含8个投递/冲突、4种错误/旧ACK、未知旧回执原包保留及恢复、资格变化、40秒离线重试、合法时钟偏差、四种内部存档故障恢复。控制台夹具只在隔离服务捕获实际wire ACK、占用生产准入额度或注入签名测试包；自动客户端不是真人。独立Python复核50个实际ACK、84份有效运行存档及8份故意损坏存档，摘要/原期限/不改写关系正确；临时peer密钥用于现场HMAC核验，未归档密钥。

首轮Paper/Folia均因fixture改发送人UUID后仍等待原玩家反馈而超时。真实负ACK已到源端且冲突包已删除；保留两轮完整日志、原脚本和快照于`first-runtime/`。曾尝试重开Folia源stdin以停掉已接续的同错测试，ENXIO未写入；随后进程已正常退出，未发送终止信号。只修正观察点，改直接核对wire摘要及outbox；生产和已通过构建未重跑。

394文件归档、便携审计cwd `/`通过；39个归档进程记录及后续归档/审计退出，12个自有服务JVM均正常结束。所有工具会话已收取，无运行任务。**不要重启已完成build/probe/runtime或重跑测量。** 只读复核：`python3 -B docs/evidence/p4/protocol-request-binding-20261129/audit_evidence.py docs/evidence/p4/protocol-request-binding-20261129`。见[证据](evidence/p4/protocol-request-binding-20261129.json)、[审计](evidence/p4/protocol-request-binding-20261129-audit.json)、[完成记录](evidence/p4/protocol-request-binding-20261129-completion.json)。

Java21 `3ba7b24d9eb721c93ac135d0d4f43ffda86b54bbb1d668bb7eb5dfc504057675`；Java25 `17f63c7e12dae4a04832fcb20b5b494c53adb03f8c6d6448b1004edb402022a2`；target已恢复Java21。本批无性能测量，不转授旧构件长测；默认480MiB堆门、P9生产原子API/adapter/授权、真人/组织/目标硬件及正式发布仍开放。用户已确认外部资源暂缺，不重复索要；真实结算关闭，总目标active，无推送/部署/发布。

## 前一批已完成的菜单物品分配优化

工作目录 `.work/menu-item-allocation-20261129`，基线 `c2ea1b1`。生产新增package-private `MenuItems`，14个菜单的私有item方法委托给它；直接设置CUSTOM_NAME/LORE，省去完整ItemMeta快照/转换。四个原有空行过滤策略不变，空说明不新增LORE组件，每次返回独立物品。当前固定Paper/Folia1.21.11组件API已实测，未来升级须复验。没有持久格式、授权、请求/事务和模拟逻辑修改。

先复核旧JFR完整栈，排除类加载/方法句柄初始化误归属；使用当前旧构件先验原型。旧Paper原型、新Paper、新Folia各5628组完整序列化字节对照、42项输入/物品/克隆修改隔离通过；14菜单×67材质×6组说明，含Unicode与256行。独立Python gzip/NBT解析全部16884组，逐字段和完整组件集合符合预期，三运行对应字节相同。原始原型驱动/夹具与正式夹具均保留；正式比较基线为c2ea1b1精确方法体，审核逐字核对来源。

404份源码/资源/POM在构建前冻结；另一个原有二进制测试fixture `arena-room-v1.match` 在构建期间与基线git blob核对并单独归档。双JDK clean verify各1523项/146套，边界通过。本批无新增Java单测，真实物品检查由新console-only实服夹具执行。Java21仅新增MenuItems，14菜单主类和21内部类变化；21内部类方法反汇编一致。

正式实服四种物品每组预热4秒、15对交替顺序、每样本1024次。ThreadMXBean累计分配中位数降37.8%–64.8%，样本耗时中位数降62.0%–72.6%；同JVM原方法/新实际工厂都经MethodHandle调用，volatile保留结果。全部样本保留，共享主机，不推断全服稳定速度、常驻/峰值堆。构建在测量前已结束。

新构件Paper180秒/Folia181秒个人工作负载，四非OP离线客户端、六域，共348+344=692事务。独立核验543快照、48最终记录，文档变更、实验室重放、生态hash/守恒及344共同事务字节一致。reserve20短测周期/GC门通过，不计新30分钟/默认堆验收；本批不重跑正常重启。全部五个服务JVM正常退出。

首次归档审计错误地将含process_id/observed_at/elapsed_seconds的server_exit整体与仅code/signal对象比较，原脚本/清单/错误在`first-audit/`。修正为检查exit code、signal和真实pid匹配后，先在仓库复核，再从cwd `/`通过便携审计；没有重跑构建/运行。99载荷、632运行载荷，归档28个记录进程（含失败审核）和最终root审核1个均退出。全部工具会话已收取：原型85136、双构建34800、运行27485、初审17997失败、修正审核61583、root审核6230。**无遗留运行，不重跑已完成build/runtime。**

Java21 `92fb9ccc705d4eebd0718b6ebf463a9bdeacfb8d816488235d006bec1e8983b8`；Java25 `23b07fb55a25d1f489227ae1c8e96c39257bfeecd1a4af589c707009da1381f1`，target为Java21。见[证据](evidence/p11/menu-item-allocation-20261129.json)、[审计](evidence/p11/menu-item-allocation-20261129-audit.json)、[完成记录](evidence/p11/menu-item-allocation-20261129-completion.json)。只读复核：`python3 -B docs/evidence/p11/menu-item-allocation-20261129/audit_evidence.py docs/evidence/p11/menu-item-allocation-20261129`。

外部资源暂缺已确认，不重复索要。默认堆门、P9已发布原子API/生产adapter及真实授权、真人/组织/目标硬件和正式发布仍开放。真实结算关闭，总目标active；无推送/部署/发布。后续依据新的性能证据或可复现逻辑缺陷推进，当前批次已完整结束。

## 前一批已完成的同服消息期限修复

工作目录 `.work/protocol-local-expiry-20261129`，基线 `8dffa17`。生产新增 `ProtocolDeliveryTracker`，并修改 `ProtocolNetworkService` / `ProtocolPlayerStore`。全局线程在hub推进前发布下一逻辑步；worker在权威收件箱读取后、构造变更前准入仍在原期限内的消息。未准入的过期消息不入箱；已准入事务可跨期限完成，批次未决时推迟过期反馈，成功仅ACK仍待处理的子集。已准入保存未确认则保守记为不确定，跨未准入重试保留直到确认或到期，避免把可能已rename的消息说成确定过期。批次token保护迟到回调，进行中的收件人暂不退休。纯sim/checkpoint合同及原timestamps不变；首次PDC读取仍可迁移已有状态。

新增tracker10项+store2项，定向52通过；404份源码/资源/POM冻结后，双JDK clean verify各 **1523项/146套**，Node helper4、两个脚本语法和模块边界通过。Java21只新增tracker四个class，network/store及六内部类变化；六内部类方法反汇编相同，sim和codec条目未变。

旧Paper完整21项8失败，覆盖读期间过期仍写入、提交期间过期误反馈/ACK失败、不确定rename误报。新Paper/Folia各21项期限场景全通过，又分别通过上一批7项断线/清空完成回归。控制台一次性夹具最多15秒扣留真实read/pre-rename/post-rename，真实命令触发；全局线程调用真实tick至原expiry，未修改包时间。独立解析15最终记录+36快照，以及首次夹具失败10记录；保留期限1200，前期限未准入为空，准入后仅9，不确定rename保留10且不报成功。新版语义相同，session及逻辑入队秒数按进程核验。

首次baseline诊断在finish后查询已退休recipient，得到Unknown recipient并超时，JVM正常退出。原源码/日志/全部文件在`first-runtime-fixture`。仅把诊断改为先查participants，再在新目录跑完整baseline；没有丢弃生产失败。全部六个服务JVM正常退出。Java21 `9f30df1054de378128815c17aec6ddaabbf94a63cb893afbb7c91544fab4bcdf`；Java25 `c8732cf0452d91dcec0efaecc32ac5e9b76db94edd14a2401083daa1a00ea19d`，target恢复Java21。

225份载荷首次cwd `/`便携审计通过，43归档记录进程退出，archive退出另见completion。全部会话已收取：初次baseline6489、完整baseline9458、定向57672、双构建43899、Paper期限19491、Folia期限38062、Paper完成28469、Folia完成78259、反汇编89118。**无遗留运行，不重跑已完成build/runtime。** [证据](evidence/p4/protocol-local-expiry-20261129.json)、[审计](evidence/p4/protocol-local-expiry-20261129-audit.json)、[完成记录](evidence/p4/protocol-local-expiry-20261129-completion.json)。复核：`python3 -B docs/evidence/p4/protocol-local-expiry-20261129/audit_evidence.py docs/evidence/p4/protocol-local-expiry-20261129`。

这是逻辑时序验收，不是20分钟自然计时、延迟/分配/吞吐或堆测量；build和部分功能实服重叠。默认堆门仍开放，旧调优结果不转授本构件。用户确认外部资源暂缺，不重复索要；P9发布API/生产adapter、真实授权、真人/组织/目标硬件及正式发布仍缺。真实结算关闭，总目标active；无推送/部署/发布。

## 前一批已完成的同服投递完成修复

工作目录 `.work/protocol-local-completion-20261129`，基线 `0606d67`。生产 `PlayerStorageWorker` 新增事务完成入口，仍在I/O前检查连接，结果直接回报事务所属队列；普通界面提交保留原实体回调。`ProtocolPlayerStore.append` 采用该入口，调用方继续只调度global完成。修复已落盘消息在收件人断线、旧实体回调不可达后仍留内存队列的问题；真实重连/清空后不会被旧消息重放。格式、额度、原期限、最终目录刷盘、存储不确定屏障及停服关闭不变。

新增6测试。旧版首次6项4失败，其中3项结果丢失、1项shutdown夹具从错误线程调用玩家；首次候选33项仅同一夹具失败。把测试断线处理放回实体线程后33项全通过；原源码/日志/报告保留。402份源码/资源/POM冻结后双JDK clean verify各 **1511项/145套**；Node helper4、语法、模块边界通过。Java21成品仅worker/store主类及六内部类变化，其中五内部类方法反汇编一致，Job新增完成连接策略。

旧Paper完成7检查、两项失败；新Paper/Folia各7全通过。console-only夹具最多30秒扣留真实收件提交后那一次实体回调，真实命令投递、断线、重连、清空，再交回原实体scheduler；新版不走该回调。独立解码9最终记录/18快照，旧版清空后复活8，新版保持空并只接收新9。两端语义相同，session/逻辑入队秒数不作跨进程字节等同。第一次运行hook重复捕获clear，驱动超时，服务正常停服；保留在`first-runtime-fixture`，改为一次性hook后新目录重跑。全部四个服务JVM正常退出。

Java21 `6032f43d140fb9cf8cf1df84142216fe1107b1d4db4f1267e12744187577ae5f`；Java25 `c7b262b203b501bf6ce0b88f0e662e1b0f9344e297a84460a2be0ee836a44e19`；target已恢复Java21。省一次实体完成调度属于路径计数，无本批延迟/分配/吞吐/堆门结论；build与功能实服有重叠。

179份载荷首次cwd `/`便携审计通过；34个归档记录进程退出，archive退出另见completion。会话全部收取：旧测试15874、初次定向49749、修正定向65660、初次实服95863、基线实服71588、双构建27393、Paper81080、Folia35770、反汇编40771。**无遗留运行，不重跑已完成build/runtime。** [证据](evidence/p4/protocol-local-completion-20261129.json)、[审计](evidence/p4/protocol-local-completion-20261129-audit.json)、[完成记录](evidence/p4/protocol-local-completion-20261129-completion.json)。复核：`python3 -B docs/evidence/p4/protocol-local-completion-20261129/audit_evidence.py docs/evidence/p4/protocol-local-completion-20261129`。

用户已确认外部资源暂缺，不重复索要。默认堆门、P9发布API/生产adapter与授权、真人/组织/目标硬件及正式发布仍开放；真实结算关闭，总目标active，无推送/部署/发布。后续根据新证据继续本地工作；这批不宣称解决所有同服TTL与异步提交交叉边界。

## 前一批已完成的持久回执优先修复

工作目录 `.work/protocol-receipt-precedence-20261129`，基线 `33db6a7`。生产仅 `ProtocolPlayerStore`：先验证原包期限/准入并读取持久回执，再检查新消息资格。原回执成功不被后续芯片重置、权限撤销、消息清空或无关芯片损坏改成失败。收件箱不可读/损坏仍返回不确定；新消息继续权限/协议/当前芯片/载荷校验。首次读取含旧PDC迁移，撤权后旧回执也须迁移提交后才能确认；原expiry/排队期限不变。

新增6测试，基线14项4失败（两项旧同步拒绝先于测试预期worker回调，因此另用构件和实服确定实际ACK）。首轮定向30通过后补2项过期/迁移回归，再冻结401份源码/资源/POM。双JDK clean verify各1505项/144套；Node helper4、语法、模块边界通过。旧21/新21/新25各9个独立文件场景，新JDK输出一致，全部最终存档字节跨旧新一致；48合法记录解码、6损坏记录原样保留。已成功装备状态重试从2次成功文件恢复读取降到1次、零写入；这是操作计数证据，没有性能计时/堆收益结论。

旧Paper全部20检查18通过、reset/revoke两次原包返回负ACK；新Paper/Folia各20通过，资格不足的新消息仍拒绝，恢复后仅收到新94。真实玩家命令reset/新发送，权限由console-only夹具在实体线程设置，原包走真实outbox/Velocity/目标/ACK。独立解码9最终记录/42快照及本地测试密钥HMAC3包，密钥未归档。九个服务JVM正常退出；40归档记录进程退出，archive-final退出另记completion。

Java21 `dd359e4846c21953249029ea6b46eb678e9e906f6032cede85374f31dae9a205`；Java25 `7738180943bb098179a52cb3d914af78869d0dfa3e3859655d7facb3cf356a2f`；target恢复Java21。Java21成品仅主类及四内部类变化，四内部类方法反汇编相同（调试行号变化），codec条目未变。生产与脚本冻结后未变，构建与部分功能运行重叠；默认堆门结果不转授。

首次baseline运行遇端口25870被占用，在创建任何测试服务器前退出；原脚本/命令/日志/结果在`first-runtime-port/`，实际改用检查空闲的26910/26920/26930，各实际服务运行一次。没有停止别人的进程。全部会话已收取：baseline8454、focused57785、port81735、baseline-runtime60746、build14111、probe43604、Paper25328、javap90081、Folia98254。**无遗留运行，不重跑已完成build/runtime。**

212份载荷，首次cwd `/`便携审计通过。[证据](evidence/p4/protocol-receipt-precedence-20261129.json)、[审计](evidence/p4/protocol-receipt-precedence-20261129-audit.json)、[完成记录](evidence/p4/protocol-receipt-precedence-20261129-completion.json)。复核：`python3 -B docs/evidence/p4/protocol-receipt-precedence-20261129/audit_evidence.py docs/evidence/p4/protocol-receipt-precedence-20261129`。

用户已确认外部资源暂缺，不重复索要；根据实际profile和可复现问题继续推进。默认堆门、P9已发布原子API/生产adapter与真实授权、真人/组织/目标硬件和正式发布仍开放。真实结算关闭，总目标active；无推送/部署/发布。

## 前一批已完成的跨服时钟偏差修复

工作目录 `.work/protocol-clock-skew-20261129`，基线 `bcf52be`。旧包验签允许创建时间领先30秒，但收件回执只允许距本地时间剩余120秒，合法满生命周期包会得到负ACK。生产仅 `ProtocolInboxCheckpoint.appendRelay`：剩余窗口上限使用原120秒生命周期加30秒偏差，保留原始expiry、格式及其他校验；负目标时间在减法前拒绝。没有扩大包自身生命周期或续期。

新增4项、定向27项；401份源码/资源/POM构建前冻结。Java21/25 clean verify各1499项/144套，Node helper4、语法与模块边界通过。旧21/新21/新25各11个时间边界探针，新版修复+1/+29999/+30000毫秒的落盘/恢复/重放，其余结果相同。Java21构件仅收件箱与内部类变化，内部类方法反汇编相同（行号变化）。

旧Paper实服12正常检查通过，时钟偏差夹具得到终止拒绝，原失败保留。新Paper/Folia+Velocity各15检查全通过，正常40秒断线重试外，签名夹具从隔离源发件箱经真实代理、持久入箱、ACK、源删除，再清空重放，原到期时间不变。独立解码9最终记录/10快照并用本地测试peer密钥核验3签名；不归档密钥，不修改主机时钟，不冒充玩家发起或真人验收。九个服务JVM正常退出；27归档进程退出，归档final进程另记完成文件。

Java21 `320b5e477e4c9c528c7a140b9a0ab42e838dcb3709eb5bdaa87fa3303426ddbf`；Java25 `e4d19fe2c00e6076500979e29670a892dbc6cafacd7f4002385c11f5d68acc56`；target已恢复Java21。构建与部分功能实服重叠，无性能或默认堆门结论。全部工具会话已收取（focused30923、build38376、baseline80885、Paper11019、Folia19187）。**无遗留运行，不重跑已完成build/runtime。**

保留两类准备错误：源码冻结超过首次等待，两个提前启动尝试因脚本尚未生成而未启动任何构建/服务器；收取冻结后实际各运行一次。首次归档错误把自身未完成命令记录当作已结束，KeyError原脚本/日志/退出记录/部分输出清单在`first-archive/`，完整部分目录仅在本地。修正归档排除自身记录，final退出记录在completion。生产和新实服没有失败。

107份归档载荷，首次cwd `/`便携审计通过。[证据](evidence/p4/protocol-clock-skew-20261129.json)、[审计](evidence/p4/protocol-clock-skew-20261129-audit.json)、[完成记录](evidence/p4/protocol-clock-skew-20261129-completion.json)。只读复核：`python3 -B docs/evidence/p4/protocol-clock-skew-20261129/audit_evidence.py docs/evidence/p4/protocol-clock-skew-20261129`。

用户已确认外部资源暂缺，不重复索要。继续根据实际profile或可复现逻辑问题推进；默认堆门、P9发布API/生产adapter与真实授权、真人/组织/目标硬件及正式发布仍开放。真实结算关闭，总目标active；没有推送、部署或发布。

## 前一批已完成的通信 Unicode 载荷修复

工作目录 `.work/protocol-unicode-20261129`，基线 `51908da`。生产仅修改 `ProtocolMessage` 和 `ProtocolRelayPacket`：同服/跨服共用 `ProtocolMessage.isValidPayload`，拒绝孤立代理项，直接计算UTF-8字节数并保留4096字节/非空白/C0控制字符规则。旧模型接受非法字符串，三种现有wire格式编码为`?`后恢复内容不同；旧构件复现保存在`baseline-reproduction.log`。原格式不变，已落盘的替换字符无法还原。

新增8项回归，定向31项通过；新增公共纯函数由严格JDK编码器枚举65536码元、合法代理对、4096边界、空白/控制字符和无状态变更测试覆盖。400份源码/资源/POM在正式构建前冻结，双JDK clean verify各1495项/143套。95案例跨旧21/新21/新25：51合法的两种存档和HMAC包字节一致，31原拒绝不变，13原有损输入改为拒绝。两新版完整输出相同，JDK21成品仅两预期生产类变化。

Java21 `63a7d4282fb52eb2ab7377a877fc6f2c5c0daab885c6555c543758c7a5fd941d`；Java25 `b28abaf0f252983fac8af6561a35fe455d47428c7d1dcb9491bd9e49ff11ab02`。target已恢复Java21。模块边界通过。实服使用保存的JDK21构件，不依赖构建中的target目录；Java25构建与Paper功能回归有并行，不作性能结论。

Paper/Folia + Velocity各12项流程通过，共24项；两非OP离线客户端覆盖跨服确认、断线40秒以上原包重试及清空后去重。独立解码6份最终个人记录，检查两份收件箱为空但各保留2回执。实服使用现有整数协议，没有声称向Minecraft客户端发送孤立代理项。6个服务JVM正常退出、15个归档记录进程退出；构建会话89356、实服52867均已收取，定向72577已收取。**没有遗留运行，不重跑已完成build/runtime。**

归档72份载荷及清单，首次cwd `/`便携审计通过；[证据](evidence/p4/protocol-unicode-20261129.json)、[审计](evidence/p4/protocol-unicode-20261129-audit.json)。复核：`python3 -B docs/evidence/p4/protocol-unicode-20261129/audit_evidence.py docs/evidence/p4/protocol-unicode-20261129`。本批无服务器性能结论或新长测，不转授上一构件默认/调优堆结果；默认堆门仍开放。P9发布API/生产adapter、真实授权、真人/组织/目标硬件及正式发布仍缺条件。用户已确认外部资源暂缺，不重复索要；真实结算关闭，总目标active。

## 前一批已完成的UTF-8预算分配优化

工作目录 `.work/utf8-budget-20261129`，基线 `bc2506f`。生产仅 `DesignCodec.requireDocumentBudget`；小文档安全上界、大文档无分配UTF-8计数，孤立代理项按JDK编码器一字节替换计预算，解析仍拒绝非法Unicode。原262144字节上限、hash/ACL/格式保持。现有JFR归属该方法的6531568字节估算权重是诊断抽样，未宣称精确分配或CPU比例。

新增三项边界回归，双JDK clean verify各1487项/142套。旧21/新21/新25各515边界案例（359预算内/156拒绝）、142文档案例（45接受/97拒绝）一致；135文档独立核验canonical/hash。两个JDK互操作各10项、组织签名75项和边界通过。399份源码/资源/POM构建前冻结；Java21 JAR仅codec及其内部类条目变化，内部类方法及公开API一致。

首次UTF-8独立探针dense-16夹具把重复低/高代理项当成可按单段长度相加，跨段配对导致生成内容超限而断言失败。原源码、命令、日志及部分结果在`first-utf8-probe/`，原因在`probe-preparation-failure.json`。仅修正夹具，随后全部515案例通过；没有丢弃生产失败或调整预算。

18个新JVM，三种输入、三对旧新/新旧/旧新，4秒预热至少500次，五个1秒样本至少100次，256MiB G1/ActiveProcessorCount2。分配中位数降低2.8%–18.1%；64节点真实编辑周期降低10.3%。上限文档freshWriteEdited耗时中位数慢6.0%，其他组中位数更快；逐对结果有正负波动。所有逐对耗时和分配保留；共享主机，计时期间本任务无构建/测试/服务。本批只确认分配收益，不推断常驻/峰值堆或全路径稳定提速。

计时后新构件Paper/Folia各180秒reserve20，共692事务。独立记录/文档字段/实验室重放/生态hash和守恒均通过；共同332事务字节一致；两端正常重启共48记录/菜单不改存档。周期/GC门通过，但短测不计新30分钟性能验收、不转授上一构件长测，也不覆盖机器断电/目标硬件/真人。默认堆门问题仍开放。

归档179份载荷及清单、runtime tar 609载荷，cwd `/`便携审计通过。53个归档PID均退出；外层会话已收取，归档/审计/finalizer退出另见完成记录。**不要重启已完成build/validation/measurement/finalize或重跑测量**。只读复核：`python3 -B docs/evidence/p11/utf8-budget-20261129/audit_evidence.py docs/evidence/p11/utf8-budget-20261129`。见[证据](evidence/p11/utf8-budget-20261129.json)、[审计](evidence/p11/utf8-budget-20261129-audit.json)。

Java21 `75fc9dfb952c01584d325ee50efbcc2a637166651bd0e4d8b9b7b4e29c3f8aca`；Java25 `e853277cd435ffa0c5eaf574d1c0719e3861286a77ee2abe4bbeb8626565d2b6`，target已恢复Java21。外部资源暂缺已经确认，P9已发布API/生产adapter及真实授权、真人/组织/目标硬件和正式发布仍未完成。真实结算关闭，总目标active；无推送、部署或发布。

## 前一批已完成的GC门与个人reserve20长测

工作目录 `.work/personal-heap-gate-20261129`，基线 `548902e`，生产未改。最新Java21 JAR `d8cd595b7211240d69d425f49713e569db4cd0af6c93cc5b24529052512caa65` 固定；生产399份源码和上一轮1,484项/142套构建报告重新按hash绑定，没有重复构建。只改benchmark和独立auditor及对应测试/文档。

新 `benchmark_format_version:2`：启用GC日志则最终passed同时依赖周期与GC原480MiB门。`performance_gate`保留周期结论，`gc_heap_gate`给出有效摘要数/Full GC数/以整数MiB记录的峰值。缺失、损坏、重复、超64MiB日志拒绝放行。未启用日志明确null，只计周期范围。Python独立核验格式/参数/摘要和最终结果；无格式历史维持原语义。历史三份上一轮结果在内存转换为格式2并与Node计算对照，原文件未改。相关Node36、Python13及模块边界通过。

已完成默认Folia短测120秒/228事务：周期通过但GC489MiB，因此exit1。reserve20试跑120秒/232事务GC439MiB通过。后续Paper/Folia各30分钟显式reserve20合计6992事务，周期/GC/完整负载全部通过，无Full GC。Paper周期/GC峰值433.52/433MiB，Folia432.34/437MiB。TPS P50均20，tick定义不同见证据。没有任务自身并发构建/服务/测试，其他共享主机活动仍记录。

独立审计核对全部四次运行，两个长测共同3424事务字节相同、四次共同228事务相同；真实记录/文档hash/字段/实验室重放/生态守恒均复核。两端正常重启各24记录/菜单字节不变。短测、长期、重启不替代机器断电/最大载荷/真人或目标硬件。默认配置失败仍开放，调优结果不转授默认或工厂/共享生态/对局全系统。

归档87份载荷及清单、runtime tar 5268载荷，便携审计cwd `/`通过；25个归档进程及归档/审计均退出，工具会话全部收取。无待观察任务，**不要重启已完成sequence/finalize或重跑测量**。只读复核：`python3 -B docs/evidence/p11/personal-heap-gate-20261129/audit_evidence.py docs/evidence/p11/personal-heap-gate-20261129`。见[证据](evidence/p11/personal-heap-gate-20261129.json)、[审计](evidence/p11/personal-heap-gate-20261129-audit.json)及[完成记录](evidence/p11/personal-heap-gate-20261129-completion.json)。

本轮StarCore GitHub main仍 `f769e62799e769a18fe51305b545869a17f80cd1`、releases空、tags仅latest，见[p9复核](evidence/p9/upstream-release-recheck-20261129.json)。用户已确认外部资源暂缺，不重复索要；生产adapter、业务授权、真实审核身份/真人/目标硬件及正式发布仍开放，真实结算关闭。没有推送、部署或发布，整体goal active。

## 前一批已完成的设计映射器复用

工作目录 `.work/personal-allocation-profile-20261129`，基线 `c1bfccd`，生产仅修改 `DesignCodec`：私有 static mapper 在类初始化时完成全部配置，随后只读配置并复用类型缓存。文档树仍每次独立创建；权限、输入预算、hash校验、格式和持久化均不变。固定模型解码、受限编码，无用户类解析。Jackson缓存边界及相关字节码保留在 `scope.json` 与 `jackson-cache-contract.log`。

基线Paper实服180秒/352事务，准备完成后JFR采样120秒，4,450个分配样本中类型绑定缓存创建占插件归属估算权重36.2%。此为诊断抽样，不能当精确分配量或CPU比例。新版Paper补相同120秒采样，3,260个样本未观察到该缓存创建栈，不代表精确零分配。原始JFR仅本地权限600；归档完整allocation事件导出及hash，不含环境事件。

新增一项多实例并发回归，四线程混合六种文档及非法输入/权限拒绝。双JDK clean verify各 **1,484 / 142套**；旧21/新21/新25各142兼容场景（45接受/97拒绝），结果字节及异常类型/消息相同，独立复算135份canonical文档/hash。互操作各10，组织签名75，Node工具52、Python33及模块边界通过。399份源码构建前冻结，生产之后未改。Java21 JAR仅codec及三个内部类条目变化，内部类方法反汇编/公开API一致；跨JDK编译差异单独保留。

18个新Java21 JVM，477/9,891/262,144字节固定输入，三对顺序旧新/新旧/旧新。每操作预热4秒至少500次，五个1秒样本至少100次，256MiB G1、ActiveProcessorCount2。新建codec的六组分配降低3.1%–95.1%；64节点真实恢复→修改→预览→checkpoint流程分配降低15.5%，耗时中位数降低21.8%。持续复用控制组所有波动在证据中保留，不概括为全部路径加速；不代表服务器峰值、常驻内存或目标硬件性能。计时期间本任务无其他构建/服务/测试。

计时结束后新版Paper/Folia各运行180秒，合计712事务，均正常退出。独立审计包括全部基线/新版事务、快照、文档字段、实验室重放、生态hash/守恒；三次运行共同352事务字节相同。新版两端正常重启重开48记录/菜单，文件字节不变。新版Folia周期堆481.96MiB，超过原480MiB门，驱动exit1明确保留；不是菜单或恢复故障。两端GC峰值分别483/490MiB。短测不是30分钟性能验收，默认堆门失败仍开放，不转授或放宽门槛。真实结算关闭。

归档182载荷，便携审计从cwd `/`通过，62个归档记录进程退出；构建、签名、测量、实服、导出和审计工具句柄全部收取，无待观察任务。**不要重跑已完成驱动/测量。** 见[证据](evidence/p11/codec-sharing-20261129.json)与[审计](evidence/p11/codec-sharing-20261129-audit.json)。只读复核：`python3 -B docs/evidence/p11/codec-sharing-20261129/audit_evidence.py docs/evidence/p11/codec-sharing-20261129`。

Java21 `d8cd595b7211240d69d425f49713e569db4cd0af6c93cc5b24529052512caa65`；Java25 `4c787bc5fd706adf0e0472634b2ef09723d9c93dce67d09d9541f76b4ba1c2fd`，target已恢复Java21。没有部署、推送或发布。下一步依据本轮profile与实际逻辑问题推进；不能将采样估算的下降声称为解决默认堆门。外部资源已确认暂缺，不重复索要。P9已发布原子API/生产适配及真实授权、真人/组织/目标硬件验收继续开放，整体goal active。

## 前一批已完成的个人存储实服长测

工作目录 `.work/personal-server-load-20261129`，生产仍为 `45e9c07`。本批只增加/完善测试驱动、独立审计、CI和文档；真实结算关闭。显式 `--workload personal-storage` 轮换六个个人域，原工厂模式保留。使用Java21 JAR `1b5bc2e7efe326b8d5aefb8fc651d73aaf6e237f9392ec06bed050ba78d985c6`，最终clean verify重建的JAR哈希及条目完全相同。

Paper默认1801秒/892轮/3568事务/120采样；Folia默认1800秒/867轮/3468事务/119采样，均四个非OP离线客户端。两端TPS P50均20，tick指标分别1.30ms报告P95 / 0.89ms区域平均MSPT样本P95，不直接等同。RSS峰值1099.18/1098.85MiB；周期堆480.91/480.68MiB、GC峰值均484MiB，**默认两种堆门失败**，原480MiB门不变。无Full GC、无长测运行错误。

独立审计核验全部7036事务、4773个长测快照、3516次文档字段变化；3468组共同事务跨两端字节一致。实验室重放，生态状态hash/物质能量守恒复核。两端正常重启后各重开24记录，文件未变，完整菜单只忽略不可变能力Set显示顺序。不能称机器断电、最大载荷、真人或目标硬件验收。

保留失败：pilot01用初始CONSTANT值1导致最终状态未变，且实验室lore拼接不是换行；pilot02在磁盘提交后过早点预览，尚未等客户端刷新。pilot03改等撤销提示后90秒176事务通过。两个只等待的恢复/验证协调器在任何恢复服务器启动前主动SIGTERM，以修正Set.copyOf集合显示顺序假设；原脚本/计划/退出记录保留，既定长测未变。v2恢复首次通过。

最终Java21正式verify1483项/142套，Node52、Python33、模块边界通过。原本已完成的相同生产源码Java25回归没有重复跑。驱动29项、指标审计9项，7类篡改拒绝；测试接入verify/release CI。无推送/部署/发布。

归档126文件、运行tar内5241载荷，便携审计首次cwd `/`通过。32个归档记录进程及归档/审计PID退出；工具会话10917、87462、66886、92760、27688已收取，原等待会话66438/77780也已收取。**不要重启已完成的sequence/recovery/validation或重跑本批测量。** 只读复核：`python3 -B docs/evidence/p11/personal-server-load-20261129/audit_evidence.py docs/evidence/p11/personal-server-load-20261129`。见[证据](evidence/p11/personal-server-load-20261129.json)、[审计](evidence/p11/personal-server-load-20261129-audit.json)与[堆曲线](evidence/p11/personal-server-load-20261129/heap-observations.png)。

下一项应针对实际profile继续定位高分配/驻留热点或明确验证单独的运行配置；本批未跑reserve20，不转授旧工厂调优结果。原默认堆失败保持开放。外部资源已确认暂缺，不重复索要真人、组织身份或目标硬件；P9固定发布API和真实授权仍未具备，全部阶段尚未完成。

## 前一批已完成的个人存档分配

工作目录 `.work/player-state-allocation-20261129`，基线 `70a62cb`。生产仅改 `PlayerStateFileStore`：按现有有限预算预留缓冲，直接对载荷hash，解码保留payload边界、字段数组只分配一次，名称Pattern固定复用。文件v1、原大小限制、异常、刷盘顺序、原子提交及不确定提交暂停均不变。JAR新增私有 `RecordBuffer`，主类改变；嵌套异常类仅行号变化，反汇编指令/常量一致。

新增3项回归、定向17。双JDK clean verify各 **1,483 / 142套**；旧/新21/新25各728合同场景（142接受/586拒绝），字节/字段及异常类型/消息一致。独立Python oracle不用正则验证字符、大小和wire格式；两个JDK各8个syscall、10互操作；Node125、Python32和边界通过。399份模块源码/资源/POM构建前冻结，之后未改。

18个新Java21 JVM，字段256/16384/1048576字节，各含draft+saved；三轮顺序旧新/新旧/旧新。每操作预热4秒且至少500次，五个1秒样本且至少100次；256MiB G1、ActiveProcessorCount=2。累计分配下降42.9%–66.7%，六组耗时中位数下降7.8%–45.3%；最大记录encode第一对慢4.8%，各轮全保留。测量期间本任务无并发构建/服务/测试；共享主机，codec不含I/O/调度/Minecraft，不代表峰值或驻留堆。

正式计时结束后，两个JDK分别六个实际存储线程、四个合成owner、500ms间隔120轮，各2,880写/2,904读，真实fsync/rename。独立解码每端24份持续负载最终记录及8份故障最终记录，共64；跨JDK持续负载字节相同。字段是确定性合成数据，不声称验证各功能的payload或PlayerStorageWorker。

保留失败：首次inline语料生成器漏右括号，Python执行前退出，没有创建输入；`preparation-failure.json`记录。首次`validation-driver`误以为只有主类字节变化，因异常类行号表断言失败；原工具在`validation-initial.tar.gz`，反汇编核对后只修正审计假设，接续为`validation-driver-02`，没有改生产或重复已通过测试。所有其他构建/测试/基准通过。

138份归档载荷首次cwd `/`审计通过，93个归档记录PID及归档/审计PID均退出，所有外层句柄已收取。原始JFR仅本地、权限600；归档包含完整allocation事件导出、投影和hash，不包含环境事件。无新实服运行，不把旧实服或默认堆门结果转授本构件。复核：`python3 -B docs/evidence/p11/player-state-allocation-20261129/audit_evidence.py docs/evidence/p11/player-state-allocation-20261129`。**不要重跑完成驱动或测量。**

Java21 SHA-256 `1b5bc2e7efe326b8d5aefb8fc651d73aaf6e237f9392ec06bed050ba78d985c6`；Java25 `2e6549da9773846a03846f88bc686119c1ca414758c1a7f1162bbbac2ad6c6b2`。target已恢复对应Java21。见[证据](evidence/p11/player-state-allocation-20261129.json)与[审计](evidence/p11/player-state-allocation-20261129-audit.json)。没有部署、推送或发布。

后续针对最新冻结成品补个人worker在服务器内的持续负载，并按原门槛审视默认堆问题；本批先确认并消除了存储codec的实际分配热点，没有启动新的30分钟工厂队列。旧工厂负载不能覆盖个人存储或全部系统。外部资源已确认暂缺，P9发布API/真人/组织/目标硬件仍开放，真实结算关闭，总目标active。

## 前一批已完成的模型校验分配

工作目录 `.work/design-validation-allocation-20261128`，基线 `78421d4`。JFR先确认 `Checks.token`、`DesignMetadata.requireVersion`、`DesignId`及`DesignDependency`的重复Pattern.compile热点，占4,948个分配样本总权重16.5%，包含预热。生产只改这四类的五个固定Pattern；matcher局部创建，原正则文本、null、ID路径、空hash及异常语义保持。三个公开API的javap -public输出一致，JAR只四类变化，无新增/删除类。

新增4项合同测试（API3、程序节点1）。旧/新JDK21/新JDK25各2,707模型场景、142文档场景全部通过，接受/拒绝、异常类型/消息、canonical输出一致。模型oracle不使用正则，明确验证字符、长度、版本分段和路径；135份输出独立重算内容hash。双JDK clean verify各 **1,480** / **142套**；互操作各10、Java21组织签名75、Node工具19、Python32和边界通过。所有依赖JAR的检查固定到已保存构件，本批没有构建/测试/审计失败。

性能固定计划18个新JVM，477/9,891/262,144字节文档的load/seal/write/writeEdited，每大小三对旧新/新旧/旧新，4秒预热（至少500次）、五个1秒样本（至少100次），256MiB G1、ActiveProcessorCount=2。累计分配减少20.0%–32.3%；耗时降幅范围-2.3%–15.3%（负值表示更慢），详细逐对数据保留。JFR诊断进程不计比较。仅共享主机微基准，不代表目标服务器、常驻/峰值内存或默认堆门验收。

399个模块源码/资源/POM在构建前冻结；基线/候选完整树分别压缩、每文件hash核验。132份归档载荷首次cwd `/`通过审计，40个记录PID退出，全部外层句柄已收取。原始JFR包含环境信息，仅留本地且权限600；已归档完整ObjectAllocationSample导出及hash/投影，不发布环境值。无新实服运行，不将旧实服结果转授本JAR。复核：`python3 -B docs/evidence/p11/design-validation-allocation-20261128/audit_evidence.py docs/evidence/p11/design-validation-allocation-20261128`。**不要重跑已完成驱动或测量。**

Java21 SHA-256 `552100ce49238f456a4fe5ed2ee6ebcb16306f207ee4ba002fc39e51607760dc`；Java25 `fcb755248d0cf1f6fd4b42c1306d9130fac1d97f093fbf94c4fc96af808cb284`。target已恢复相同Java21构件。见[证据](evidence/p11/design-validation-allocation-20261128.json)和[审计](evidence/p11/design-validation-allocation-20261128-audit.json)。没有部署、推送或发布。

继续根据实际profile和阶段门推进。新个人后台存储的长期负载与最新成品默认堆门仍需本地新批次测量，不能借用历史构件结论；专用硬件/真人/组织身份和P9发布API仍不可代替。用户已确认暂缺外部资源，不重复追问；真实结算关闭，总目标active。

## 前一批已完成的设计 codec 分配

工作目录 `.work/design-codec-allocation-20261128`，基线 `6463bb7`。生产只改 `DesignCodec`：哈希直接使用 canonical 创建的新容器，解码只复制顶层，预编译 UUID/hash Pattern；没有跳过解析、预算、权限或语义校验。共享 codec 的并发回归新增一项。两份源码各399文件在构建前冻结；全部测量使用冻结的同一探针、固定输入和 JAR，之后未改生产。构件四条目改变（codec及三个内部类），内部类方法反汇编完全相同。

双 JDK clean verify 各 **1,476** 项 / **142** 套；旧版及两个新版各142兼容性场景，45接受/97拒绝，结果字节、异常类型和消息一致。两个迁移路径、全部设计类型/竞技v2、编辑者集合、Unicode、重复字段及262,144字节边界均覆盖。独立重算135份输出的内容hash和canonical字节。Node互操作每JDK10，Java21组织签名75、独立工具19、Python32和边界通过。本批无新实服运行，不把旧菜单回归转授此JAR。

性能：首轮18个新JVM，三种大小、四操作、每种/每构件3个JVM，每JVM预热2秒（至少500次）、五个400毫秒样本（至少100次），固定256MiB G1、ActiveProcessorCount=2。累计分配降低4.9%–33.2%；上限write/writeEdited中位耗时原本慢4.2%/9.3%。据此预先固定追加计划，6个新JVM以旧新/新旧/旧新顺序、4秒预热和五个1秒样本重验上限文档。追加分配降低4.6%–8.1%；load/seal中位耗时慢4.6%/4.2%，write/writeEdited快3.1%/2.6%，各对存在明显波动。仅确认分配收益，没有稳定整体提速结论，不代表目标服务器性能、峰值或常驻内存改善。原计时全保留，不挑选更快样本。

保留失败：`first-corpus/`保留不能排序故意错误 editor 对象的原脚本及输入，`prepare-cases`和随后`baseline-compatibility`日志保留；修正后的142场景一次通过。`node-design-tools`误把组织签名与clean构建并发，默认target JAR被删除，94项中29通过/65失败；只计前19个独立工具结果，前10个组织测试不计新版验证。随后仅75项组织套件通过 `signing.py` 固定 `SGDESIGN_VALIDATOR_JAR` 到保存的java21/plugin.jar，全部通过。没有生产或Java测试失败。

主归档1,502载荷、补充计时归档19载荷，两个审计均首次cwd `/`通过；35+6个记录实验PID均退出，全部构建/签名/基准外层句柄已收取，无待观察任务。主证据、初次审计、补充实验与其审计分别存放，不改初次计时归档。复核命令见[证据摘要](evidence/p11/design-codec-allocation-20261128.json)。**不要重跑已完成驱动/测量**。

Java21 SHA-256 `c841812e2fa9c00b1d63e80876edea292cda6e3e6de37d36aa6be0197d485b92`；Java25 `2bd5ae7272f7f12680c9ee1d899e5f0ef4de9e53ecf975a31bfeb52a4de8fe74`。target已恢复相同Java21构件。没有部署、推送或发布。

下一步可先测量 `Checks.token` 及 `DesignMetadata` / `DesignId` / `DesignDependency` 的重复正则编译成本，再决定是否改动；本批未改这些类。继续保留输入/语义/授权和磁盘权威边界。外部资源暂缺已确认，不重复追问，真实结算关闭，整体goal active。

## 前一批已完成的权限撤销回调

工作目录 `.work/menu-permission-completion-20261128`，基线 `98da86f`。生产12个菜单改动：程序/蓝图编辑、装配、实验室、调试、生态及配方、协议芯片及收件箱的操作保留 beginView/takeView 身份；复制、导出、竞技确认在权限撤销时仅 current 才关窗。busy 始终释放，调试已提交标记仍更新；权限已撤销时不反馈操作结果。只控制完成 UI，未改存储准入、权限和持久事务边界。

新 `scripts/menu_permission_smoke.mjs` 覆盖19种操作，有/无后续请求各一次。console-only fixture 在玩家所属调度器设置临时权限。旧 Paper 完整 **116** 项中54项顺序失败，其余无运行错误；竞技预览已在上批保护，不计入复现的18类。之后追加19种恢复权限后的正常完成检查，基线脚本保留 baseline-script/，之前38个场景不变。两端新专项各 **154**，既有确认专项各 **37**，合计 **382** 项首次通过。

双 JDK clean verify 各 **1,475** 项 / **142** 套，无新增 Java 单测。Python32、Node helper4、边界/语法通过。399文件在构建前冻结，之后生产未改；所有实服使用同一 Java21 JAR。构件仅12个菜单及其内部类共25条目变化，无新增/删除类。独立审计首次 cwd `/` 通过：1,421载荷、390玩家记录、全部39最终文件、926文档哈希、10签名包、15导出、67生态记录哈希/守恒、74网格哈希及104帧重放。共同场景的基线/新存档相同，Paper/Folia对应记录相同。

生态同化率的第一次增加从3到4，第二次及正常重试达到原上限4不改存档，仍实际执行异步回调；scope-notes和审计明确验证此边界。没有编译或实服驱动故障；未重跑已完成运行。见[证据](evidence/p11/menu-permission-completion-20261128.json)与[审计结果](evidence/p11/menu-permission-completion-20261128-audit.json)。

Java21 SHA-256 `e96a4aed6044290d693f57b276c6c37e68120635f7f663e440b5c63b2b1cae81`；Java25 `aec9185c1aac45df0f9f60a4b253f1e350ffb7a004121cab139bdb3d5672c9ca`。target 已恢复相同Java21构件，40个记录PID退出，全部构建、实服外层句柄已收取，无待观察任务。不要重跑已完成驱动。没有部署、推送或发布。

后续继续依据代码和可复现证据推进性能/逻辑审查，不将这批门控结果当成目标硬件性能。暂无外部资源已由用户确认，不再追问；真实结算关闭，整体 goal active。

## 前一批已完成的确认完成请求

工作目录 `.work/menu-completion-20261128`，基线 `da0a4af`。生产只改 `DesignCloneMenu`、`DesignExportMenu`、`ArenaRulesetMenu`：确认开始时 beginView，提交回调 takeView。旧请求仍释放 busy、在原页面反馈已提交结果，但只有 current 才自动关窗/跳编辑器。竞技常规修改也保留 token，防止地图撤销升级后的自动返回覆盖新请求。

新增 `scripts/menu_completion_smoke.mjs`，console-only fixture 新增已发布竞技夹具 seed。首轮 `baseline-paper` 反射 `publishedDesigns` 失败，原 Java 在 first-fixture/；`baseline-seeded-paper` 期待错误预览文字，原脚本在 first-script/。`baseline-preview-paper` 完整37项中19项预期顺序失败，无运行错误。之后只澄清夹具范围并删除无用 helper/import，原完整基线脚本在 baseline-script/；场景及断言不变。

`source/` 与 baseline/source/ 各399文件，仅3个生产菜单不同。双 JDK clean verify 各 **1,475** 项 / **142** 套，无新增 Java 单测。Python32、Node helper4、边界/语法通过。Paper/Folia 各确认专项37、导出25、竞技交互31、协作22，共 **230**；全部使用同一个 Java21 JAR。双 JDK 构件比较仅三类菜单及其内部类改变。生产在构建后未改。

最终便携审计从 cwd `/` 通过：**1,524** 载荷、**228** 玩家记录（其中2个明确故障夹具）、全部 **67** 最终玩家文件；**888** 文档哈希、**22** Ed25519包、**17** 导出、**12** 审核签名；26网格哈希、4帧独立重放。Paper/Folia对应记录一致。前两次审计分别遗漏装配解码、误按有效设计处理故意损坏的 saved 字段，修正后严格验证注入字节和错误哈希；原审计/清单/失败日志在 evidence 的 audit-history/。见[证据](evidence/p11/menu-completion-20261128.json)与[审计结果](evidence/p11/menu-completion-20261128-audit.json)。

Java21 SHA-256 `5482dad9090705020591fddf5950ab05711f5ed36bc454e0074a71b9c1a24435`；Java25 `73062e78e5f7c088ca88bea3035bce558cf716e53a46259cf608de483f6c7274`。target 已恢复相同 Java21 构件。所有构建、实服、回归外层句柄均已收取，**59** 个记录 PID 退出，无待观察任务；不要重跑已完成驱动。没有部署、推送或发布。

后续继续审查真实可复现的逻辑/性能问题；本批不声称覆盖所有权限撤销或所有界面操作的交错。队列门控不代表目标硬件性能。用户已确认暂无外部资源，不重复追问；真实结算关闭，整体 goal active。

## 前一批已完成的跨功能菜单请求

工作目录 `.work/menu-request-coordination-20261128`，基线 `aeb5117`。插件注入同一个 `PlayerMenuRequests` 到六个个人 store 与共享生态/工厂组织菜单。请求绑定精确连接和原 Inventory，最新有效意图替换旧意图；关闭/退出/停服取消。两阶段 debug 和 shared/factory mutation→refresh 使用原 token；失效回调复位 busy，不重新 begin。移除六个重复 close 监听及旧 ViewRequest 类。独立存储队列和事务格式保持原边界。

新增 `PlayerMenuRequestsTest` 14 项，含所有六域成对竞争的两种完成顺序、共享/个人交叉、同 UUID 重连、关闭同 origin、两阶段 debug；定向 95。终稿 Java21/25 各 **1,475** 项 / **142** 套，Python32、Node helper4、边界和新脚本语法通过。`source/` 与 `final-source/` 各 399 文件，唯一差别为测试使用当前 PlayerQuitEvent 构造器。初轮 Java25 及一次 -e 重试在诊断格式化出现 UnsharedNameTable NPE；fork 编译揭示弃用警告，修复测试后默认全量双构建通过。首次定向5错来自夹具所有权，完整报告与原测试在 focused-failure/。

旧 Paper 菜单完整95项、40预期失败；新 Java21 Paper/Folia 各95菜单+18调试+27克隆，共 **280** 项。诊断插件仅在独立实服，通过15秒有界 worker queue gate 控制先后，调用真实玩家命令，不替换存储/回调。Java21 `e355f6a51153c86861c43575d68e70e8013e421381e2e46b688020d258670d7a` 初轮与终稿字节相同，所有实服都归属该构件；Java25终稿 `f16473c623eea956eec86093b3463eaeeac2b837952f6517ba5ca96c0fdfb83f`。target 已恢复 Java21；JAR 新增2类、移除6个旧 ViewRequest、改变70条目，无诊断夹具。

归档 `docs/evidence/p11/menu-request-coordination-20261128/`，cwd `/` 便携审计通过：1,564份payload、85玩家记录、49最终玩家文件、179文档哈希、66网格哈希、42帧重放、10签名包、3组织/3共享生态组。首次审计把 tick 当采集量，实际首步采集后资源耗尽，后续空动作已独立重放；原审计/日志/清单保存在 audit-history/，第二次仓库cwd通过、第三次cwd `/`通过，未重跑实服。42个记录PID退出，全部外层会话已收取。**不要重跑已完成驱动。**

本批解决先前已复现的跨功能待打开竞争。后续继续从代码/运行证据识别剩余逻辑和性能问题；不要把队列门控结果当作硬件性能验收。外部资源仍缺，真实结算关闭，整体 goal active。用户无须再次提供或确认不存在的资源。

## 前一共享设计命令批次

工作目录 `.work/design-command-worker-20261128`，基线 `ce5dc4e`。新增 `DesignCommandWorker` / `DesignAdminCommands`，信任、导入、归档、玩家目录、审核、发布目录及显式版本 play 查询统一有界后台执行。入口/执行/回复权限检查在所属调度器；精确连接身份、30 秒期限、512 行 / 128 KiB 响应与 256 参数 / 4096 字符预算，关闭等待 worker 和已开始权限回调。已开始存储操作可完成，排队/断线旧请求不再执行。

既有目录回归暴露拒绝复制也先创建空迁移标记的问题；`ProgramPlayerStore` / `BlueprintPlayerStore` 现在先验证来源再读取个人记录。四项新测试先在旧流程全部失败，修复后 43 项定向通过。共享命令 11 项新测试、定向 73；终稿双 JDK 各 **1,461** 项 / 141 套。`final-java21` 完整运行有一个旧 relay 测试的回调结束竞态，给测试增加全局队列屏障后 `verified-java21|java25` 均通过；没有改 relay 生产代码。

源码分 `source`（共享命令初轮）、`final-source`（复制边界修复）、`verified-source`（仅增加测试屏障），每份 397 个实际模块源码/POM。初轮 Java21 `fd710317e5ecae47fa0f385bd923908ec3577a0a333d9cfe4dfdf10fe8acf7c8` 用于共享命令两端各 127、归档两端各 36，共 **326** 项。终稿 Java21 `08cb6bcd38c6f0fd140a160eee33bb2742f164533b4ced4dd1d4010464b9b709`、Java25 `f62c8b4766fc9cc84fdb20cd8daab5796c93bea1d575f04bdaa5fee6b1f0de5a`；终稿两端目录各 22、候选各 21、导出各 25、协作各 22，共 **180** 项。target 已恢复终稿 Java21；初轮到终稿仅两个个人 store 及其嵌套类变化，无诊断夹具混入。

失败记录均保留：`baseline-paper` 未清空改元数据后的 hash；`baseline-sealed-paper` / `fixed-paper` 将决定和发布误当成一次提交；`fixed-boundaries-paper` 混淆 decision/decisions 前缀，并在退出后迟到追加一行命令；`library-paper` 实际拒绝路径创建空记录；`library-final-folia` 将异步登录芯片初始化误归入目录写入。终稿只补跑失败的 Folia 目录为 `library-joined-folia`，通过的 Paper 保留。旧基线 `baseline-boundaries-paper` 完整 110 项、63 隔离失败，独立审计按精确标记重新核对所有真实慢存储事件。

归档及 cwd `/` 审计通过：5,586 份载荷，139 玩家记录、全部 73 最终文件，目录每端 104 签名包、候选 735 行/37 页、审核决定/发布/房间状态均独立核验，两个平台对应结果一致。两次审计修正保存在 `audit-history/`。122 个构建/运行 PID 均退出，全部外层会话已收取；**不要重跑已完成驱动**。复核：`python3 -B docs/evidence/p7/design-command-worker-20261128/audit_evidence.py docs/evidence/p7/design-command-worker-20261128`，需 cryptography。见[摘要](evidence/p7/design-command-worker-20261128.json)和[审计结果](evidence/p7/design-command-worker-20261128-audit.json)。没有部署、推送或发布。

下一批目录 `.work/menu-request-coordination-20261128` 已有只读状态探针和设计笔记。冻结终稿 JAR 上程序→蓝图、蓝图→程序两项均复现：较早请求仍 current。探针只调用 begin/current/cancel，无存储提交。待实现插件共享 `PlayerMenuRequests`，统一六个个人 store 与共享生态/组织菜单的待打开身份；`ProgramEditorMenu.debugSaved` 的程序+实验室两阶段必须传递同一个请求，不能各自重新 begin。保留各域存储队列、原 Inventory 和具体连接检查。当前尚未改这部分生产代码。用户已确认外部资源暂缺，不重复追问，真实结算关闭，总目标 active。

## 前一竞技个人共享后台事务批次

工作目录 `.work/arena-player-worker-20261128`，基线 `c245c05`。新增 `ArenaPlayerStore`，全部竞技个人域路径统一串行执行：读取/迁移/reset、编辑/地图/出生位、grant/revoke、预览/保存、已发布 edit/clone 确认、提交审核、开局前 saved 读取及 export。每次事务读取一次记录，checkpoint/saved 双重比较防止旧操作覆盖；相同字节跳过替换。当前发布 ACL 在恢复会话时再次检查。保存后审核失败保留已提交视图，直接重试不需预览或改写个人记录。

不可变 State 与捕获的 map tool/cell 跨线程；确认 applied 标志只由 worker 访问。竞技各入口共享 view token，原 Inventory、具体连接及当前权限保护回调。保留 256 全局 / 4 每玩家、32 MiB、8 burst / 250 ms、30 秒排队与五秒关闭。插件关闭结果包含竞技个人 worker。

新增 18 项单测，定向 82；双 JDK 全仓各 1,446 项 / 140 套，Python 32、Node helper 4、边界/语法通过。`focused-01` 漏 Metric 导入；`focused-02` 四项测试比较/夹具错误（canonical hash、已有障碍、非法宽度）；原源码、日志与失败 XML 保留，`focused-03` 通过。构建前冻结 465 份源码/POM，之后无生产 Java 变更。旧 Paper 完整 62 项、42 个预期隔离失败；新 Paper/Folia 后台各 90、交互各 31、协作各 22、授权各 18、复制各 27、导出各 25、出生位各 22，共 470 项。六个既有驱动同步改为真实提交/反馈等待与 carried item 同步，全部实服首次通过。

专项每端三次正常退出，六类既有场景每端各一次自有 SIGKILL 和一次正常恢复退出。31.5 秒排队过期、断线、提交中关闭与重启均核验；最后竞技宽度 22，队列 reset 未执行。归档在最外层 driver 退出后生成；独立审计 1371 份载荷，290 竞技 / 48 协议记录，全部 86 最终玩家文件；58 审核签名、作者导出签名、规范导出与发布文件、64 出生位房间哈希均独立核验，Paper/Folia 对应字节一致。62 个记录 PID 均退出。见[证据摘要](evidence/p7/arena-player-worker-20261128.json)及[审计结果](evidence/p7/arena-player-worker-20261128-audit.json)。复核：`python3 -B docs/evidence/p7/arena-player-worker-20261128/audit_evidence.py docs/evidence/p7/arena-player-worker-20261128`，需 cryptography。

构件 `.work/arena-player-worker-20261128/java21|java25/plugin.jar`：Java 21 `608389aa1acb6b0e92e4ffe7de0031d8d28e9ea68beb4fb920a5325faa3abf69`；Java 25 `c833090b4a4af210fe781e24ab77579b97c5c6d245b4e19c18ecee62f85bc0ac`。target 恢复相同 Java 21 JAR。各包新增 12 类，改变 10 条目，无移除；诊断夹具不在生产 JAR。所有构建和实服驱动均已退出，**不要重跑已完成驱动**。无部署、推送或发布。

下一批：`DesignLibraryCommands`、发布目录和显式版本 play、`ArenaReviewCommands` / recovery、审核 approve/reject 及 `StarGenesisPlugin` design 管理/信任/导入仍同步。采用有界共享命令 worker，在正确的玩家/全局调度器检查当前权限，后台操作只使用不可变 actor/参数及消息收集器，保留服务验签、版本和恢复边界。`.work/design-command-worker-20261128/draft/DesignCommandWorker.java` 是未编译草稿，尚未接入生产，不具有本批验证结论；检查后继续。更完整设计见本批 `next-area-notes.json`。跨域 pending view 另行复现和协调，当前不能声称全局最新请求保护。用户已确认无外部资源，不重复追问，真实结算关闭，总目标 active。

## 已完成的前一蓝图共享后台事务批次

工作目录 `.work/blueprint-player-worker-20261128`，基线 `1857e87`。新增 `BlueprintPlayerStore`，蓝图编辑、克隆、导出和装配共用串行 worker；每次只读一次所涉域，相同字节不写。编辑同时 compare draft/saved；每次装配重新核对已保存蓝图和当前装配字节，旧进度只刷新，保存版本变化拒绝放置，reset 明确绑定最新保存。单次操作只写一个域，未声称跨记录原子提交。

返回 `State` / `AssemblyState` 仅提供不可变文档和属性，坐标索引及形态摘要在后台建立。确认 applied 标志仅 worker 访问；原信任/来源/内容检查及安全失败重试继续经 service。蓝图编辑/装配/克隆/导出共享 view token，原 Inventory 与具体连接保护迟到回调；程序/蓝图 clone/export 入口互相取消待开视图，但不是所有功能共用全局身份。保留 256 全局 / 4 每玩家、32 MiB 捕获预算、8 次突发 / 每 250 ms 补一 token、30 秒排队期限和五秒关闭等待。插件关闭汇总包含蓝图 worker。

新增 `BlueprintPlayerStoreTest` **17** 项，定向 **72** 通过；Java 21/25 全仓各 **1,428** 项、139 套；Python 32、Node helper 4、边界与语法通过。Java 源码和测试构建前冻结至 `source/`，之后未修改。终稿 Java 21 Paper/Folia 后台各 84、装配各 22、宽蓝图克隆/分页各 41、导出各 25、编辑交互各 40、大检查点各 18，共 **460** 项。旧 Paper `baseline-verified` 完整 54 项、36 个预期隔离失败，正常退出。

保留的失败：`focused-01` lambda 引用被重新赋值的测试变量；`baseline-paper` 在距离过远处放置，正确无法保存，修正为相邻坐标后另跑对照；`clone-paper` 批量点击触发限流，37 个组件；`clone-paced-paper` 消除限流后仍把库存 ACK 当完成，33 个组件。最终 `clone-committed` 等待文件变化和居中视图并同步 carried item，两端通过。`interactions-folia` 提前捕获旧三组件记录，随后实际最终文件多出 (2,1,0) 的 module_3，说明前一提交未完成时后续工具操作发生偏移；修正驱动等待后，仅补跑 Folia，`interactions-committed-folia` 通过，与已通过 Paper 的 27 份快照一致。原脚本在 `first-runtime-source/`、`first-clone-source/`、`paced-clone-source/`、`first-interactions-source/`，失败源码/结果均归档。

首份归档早于最后外层驱动退出约 0.18 秒，原产物完整保留于 `early-archive/`；所有句柄终结后重新打包，未重跑测试。最终 cwd `/` 便携审计首次通过：857 份载荷，197 蓝图 / 67 装配 / 20 竞技 / 78 程序 / 34 协议 / 28 实验室记录，40 个 Ed25519 包、11 份导出；重算 56 网格哈希并重放 12 帧动作。全部 119 最终玩家文件独立解析；失败 Folia 最终状态与提前快照的差异单独验证。95 个已记录 PID 均退出。见[证据摘要](evidence/p2/blueprint-player-worker-20261128.json)和[审计结果](evidence/p2/blueprint-player-worker-20261128-audit.json)。复核命令：`python3 -B docs/evidence/p2/blueprint-player-worker-20261128/audit_evidence.py docs/evidence/p2/blueprint-player-worker-20261128`，需 cryptography。

终稿 `.work/blueprint-player-worker-20261128/java21|java25/plugin.jar`：Java 21 SHA-256 `4b3bcbfcde973bce9eb4652677693b08b9e2abd143ce957583a707a3f069f7d0`，Java 25 `3399cefdb3bbf3e50e66c0c12f331ecda88bca3e66dd718db0435f819c7c45f0`。target 已恢复相同 Java 21 JAR；新增 15 类、移除零类、改变 12 条目，诊断夹具不在生产 JAR。全部构建/运行/审计句柄已收取，**不要重跑已完成驱动**。无部署、推送或发布。

下一项：协调 `ArenaRulesetMenu` 与 `DesignExportMenu` arena 域。已检查同步路径：load/reset、已发布编辑/克隆确认、出生位命令、地图、预览/保存、编辑授权、读取保存规则后审核/开局及导出。需要保留当前发布权限复核、协作者草稿身份，以及“本地保存成功但审核提交失败”时的重试边界。地图工具/视图输入须捕获为不可变值；`ArenaMatchService` 调用前回到玩家线程核对身份/权限。详细笔记在 `next-area-notes.json`。共享归档/信任/发布/审核锁及跨域 pending view 后续继续检查。外部验收资源已确认缺失，不重复追问；真实结算关闭，总目标 active。

## 已完成的前一程序共享后台事务批次

工作目录 `.work/program-player-worker-20261128`，基线 `41f45bd`。新增 `ProgramPlayerStore`，`ProgramEditorMenu`、`DesignCloneMenu`、`DesignExportMenu` 的全部程序域操作共享同一 worker：读取、迁移、重置、命令编辑、图修改、编译预览/保存、已保存程序加载、克隆和导出。每次读一份权威记录，相关字段一起提交，相同字节跳过写入。菜单修改同时比较 draft/saved 原字节，冲突只刷新；当前文件优先，损坏不回退旧 PDC，不确定提交继续暂停访问。

`State` 封装编辑器，仅提供不可变文档与只读属性。克隆/导出 token 内的确认状态只在 worker 访问；当前信任、内容身份、重复应用及安全拒写重试仍经原 service 校验。玩家线程采集限量 PDC、检查权限、操作 Inventory。编辑/克隆/导出共享 view token；调试从已保存程序读取到实验室创建保留两域身份，在最终回调消费，避免较早调试请求覆盖较新编辑器。普通运行捕获原实验室 Inventory。每个 worker 仍全局 256 / 每玩家 4、32 MiB 捕获预算、30 秒排队期限、五秒关闭等待；跨两域操作的期限分别按请求计算。

新增 `ProgramPlayerStoreTest` 13 项，定向 **53** 通过；Java 21/25 全仓各 **1,411** 项、138 套通过，Python 32、Node helper 4、边界和语法通过。构建前冻结生产和测试源码至 `source/`，之后无生产 Java 变更。早期保留：`compile` 漏掉仍用于节点上限常量的导入；`focused` / `focused-fixed` 是签名夹具 API 与编码类型错误；`focused-complete` 实际运行 53 项中两项因假时钟一直为零耗尽八次突发额度。`focused-verified` 在每次完成回调后推进一个 token 时间，过期测试从当前时间推进，全部通过，生产准入未改。原源码/测试、日志、失败 XML 在 `first-compile-source/`、`*-focused-test.java` 和 `first-focused-reports.tar.gz`。

旧 Paper 完整 51 项、33 项隔离失败，无运行错误，正常退出。终稿 Paper/Folia 各通过后台专项 82、克隆 27、导出 25、分页 21、调试 18，共 **346** 项。专项含 11 类慢程序读写、程序/导出最新打开、调试两阶段迟到防护、关闭后提交、31.5 秒排队过期、断线与停服取消排队 reset，参数索引最终 0 → 1 → 2 → 3 → 4，重启后到 5；每端三次正常 JVM 退出。四类既有菜单脚本每端各一次自有 SIGKILL 与正常恢复退出。所有运行首次通过。基线实际脚本和夹具保存在 `baseline-script/`；终稿额外允许 laboratory 探针并增加只用于修复版的第二阶段界面检查，共同 11 操作未改。

独立审计首次从 cwd `/` 通过：562 份载荷，125 份程序记录/391 个程序文档哈希、28 份蓝图、14 份装配、22 份协议和 46 份实验室记录；重算 92 个网格哈希并重放 40 帧已记录动作。29 个签名包用保留公钥独立验 Ed25519，13 份规范导出文件与来源内容核对；另校验两个故意改变已保存版本字节、使内部哈希无效的夹具。全部 75 份最终玩家文件已解析并与可用的末次快照绑定，Paper/Folia 对应记录一致。见[证据摘要](evidence/p3/program-player-worker-20261128.json)和[审计结果](evidence/p3/program-player-worker-20261128-audit.json)。复核：`python3 -B docs/evidence/p3/program-player-worker-20261128/audit_evidence.py docs/evidence/p3/program-player-worker-20261128`，需 Python cryptography。

终稿 `.work/program-player-worker-20261128/java21|java25/plugin.jar`：Java 21 SHA-256 `18d9ae9cab12a4243f1aeabe2ee160928d5ccde994aad2ef8f7351f1972b553c`，Java 25 `0e84ba0b78f2900379aa1282c58ffcdc9ce564a8b64cdd3c6f46f4b9ce9e5ccb`。target 已恢复相同 Java 21 JAR；比较新增 11 类、移除零类、改变 14 条目，诊断夹具不在生产 JAR 内。57 个记录 PID 已退出，所有构建、定向测试和运行驱动句柄已收取，无待观察任务，**不要重跑已完成驱动**。没有部署、推送或发布。

下一项应协调 `BlueprintEditorMenu`、`DesignCloneMenu` / `DesignExportMenu` 的 blueprint 域和 `BlueprintAssemblyMenu` 的 assembly 域。装配还通过编辑器读取已保存蓝图；不要只迁移一处，须保持读取顺序与原界面身份。之后处理 `ArenaRulesetMenu` 及导出菜单的 arena 域。共享归档/信任/导出 service 的锁仍可能阻塞这些同步调用者。本批慢导出检查延迟的是程序记录读取，未注入导出文件写延迟。用户已确认无外部验收资源，不重复追问；合成延迟不代表目标硬件性能，真实结算关闭，总目标 active。

## 已完成的前一实验室后台存储批次

工作目录 `.work/laboratory-player-worker-20261128`，基线 `972f181`。新增 `LaboratoryPlayerStore`，将读取、重放校验、迁移、重置、手动动作、程序运行及调试创建/应用统一串行执行。每次只读一次权威记录，内容不变不重写；手动动作核对完整旧检查点。玩家线程只采集限量 PDC、检查权限和操作 Inventory，返回不可变已提交视图。沿用全局 256 / 每玩家 4 个请求、32 MiB 快照预算、30 秒期限和五秒关闭等待。

`ProgramDebugSession.Application` 捕获 owner、克隆基线和不可变结果；后台不访问可变调试器。`LaboratorySession` 核对最新基线，持久成功才在玩家线程标记 applied，拒写保留重试。共享 lab/debug 打开标识及原 Inventory 身份防止迟到回调覆盖，忙碌仍允许关闭。按具体连接取消未开始请求，已开始提交可完成，停服汇总包含实验室 worker。`PlayerStorageWorker` 将 SecurityException 视为单次请求失败，私有程序拒绝不暂停其他玩家。

新增 Java 回归 13：`LaboratoryPlayerStoreTest` 11、调试器和 worker 各 1。首轮定向 67 项中一个错误：故障夹具在原子替换抛普通 IOException，生产正确暂停不确定提交；改用保证未移动的 AtomicMoveNotSupportedException 后 67 项通过。最后两项 store 测试加入后，Java 21/25 全仓各 **1,398** 项、137 套通过。Python 32、Node helper 4、边界和语法通过。源码在双构建前冻结于 `source/`，之后无 Java 变更；失败源码、报告和日志保留于 `first-focused-*`。

旧 Paper 同脚本完整 35 项、21 项隔离失败，无运行错误，正常退出。新 Paper/Folia 后台专项各 65 项，覆盖七类慢存储、菜单切换/关闭、共享最新打开、普通运行后拒绝旧调试、31.5 秒实际排队过期、断线及停服取消排队 reset。已开始动作仍提交，重启保留 tick 6，下一动作到 tick 7，每端三次正常 JVM 退出。既有 debugger 菜单各 18 项（各一次自有 SIGKILL 和一次正常恢复退出），验证拒写重试、重复应用、旧预览、分页/错误与崩溃恢复。共 **166** 项成功运行，均为同一 Java 21 构件。

归档第一次拒绝 `design_exchange.mjs` 的私钥头字符串字面量，随后的审计因归档未产出而失败；首次修正又匹配自身保留源码字面量。`first-archive/`、`second-archive/`、失败命令和日志均保留。终版仅允许两个已审查源码的精确摘要，真实 PEM 及未知标记仍拒绝。最终归档和 cwd `/` 便携审计通过：221 份载荷，独立核验 68 份实验室记录、136 个网格哈希、149 帧已记录单智能体动作、11 份程序记录/37 个文档哈希和 10 份协议记录；全部 25 份最终玩家文件与末次捕获绑定。Paper/Folia 对应记录字节一致，旧基线共同检查点一致。见[证据摘要](evidence/p3/laboratory-player-worker-20261128.json)和[审计结果](evidence/p3/laboratory-player-worker-20261128-audit.json)。

终稿 `.work/laboratory-player-worker-20261128/java21|java25/plugin.jar`：Java 21 SHA-256 `9ea5d1d28a7652405a42f1d0109689a0063869f37cf18a8c030c16cc61acb4aa`，Java 25 `802f3df687b7d5eec7a91456cb0dd37b94e12458f9e9d3394c493f6112ff17a6`。target 已恢复相同 Java 21 JAR，见 `target-artifact.json`。JAR 比较新增八类、移除零类，十个既有条目改变；诊断夹具不在生产构件内。34 个记录 PID 已退出，全部构建/驱动句柄已收取，无待观察任务，**不要重跑已完成驱动**。便携复核：`python3 -B docs/evidence/p3/laboratory-player-worker-20261128/audit_evidence.py docs/evidence/p3/laboratory-player-worker-20261128`。没有部署、推送或发布。

下一项应统一程序域访问：`ProgramEditorMenu` 的 draft/saved 读写、`runSaved/debugSaved` 的程序读取、`DesignCloneMenu` 的草稿覆盖与 `DesignExportMenu` 的保存程序读取目前各持独立 `PlayerStateStore`，必须共享提交顺序，不能只改编辑器。实验室延迟夹具仅匹配实验室栈，未将程序文档读取冒称后台化。蓝图/工坊/装配及竞技规则个人域仍需处理。用户已确认无外部验收资源，不重复追问；合成延迟不代表专用硬件性能，真实结算关闭，总目标 active。

## 已完成的前一个人生态后台存储批次

工作目录 `.work/ecology-player-worker-20261128`，基线 `8a95292`。新增 `EcologyPlayerStore`，读取、迁移、重置、步进、基因编辑和配方增删统一串行执行；玩家线程只采集限量 PDC、检查权限和操作 Inventory。提取 `PlayerStorageWorker` 供协议与生态分别实例化，保持原准入/期限/关闭逻辑；每个 worker 全局 256 / 每玩家 4 个请求、32 MiB 快照预算，额度覆盖回调。共享执行器改名及配置差异见 `worker-source-diff.txt`，协议线程名未变。

`PlayerStateStore` 新增整记录快照读写，每次生态事务只读一次权威记录。操作核对完整 canonical checkpoint，冲突只刷新；相同字节不重写。当前字段优先，损坏不回退；显式 reset 不越过损坏外层或不确定提交的暂停保护。不可变视图、复制后的配方草稿、原 Inventory 与最新打开标识共同防止迟到覆盖。断线核对具体连接；已开始提交可完成，过期/断线/停服的排队变更不执行，关闭最多五秒等待并汇总结果。

新增九项 `EcologyPlayerStoreTest`，定向 48；Java 21/25 全仓各 **1,385** 项、136 套；Python 32、Node helper 4、边界和语法通过。源码在双构建前冻结于 `source/`，之后未改 Java。旧 Paper 同初版脚本完整 34 项、21 项隔离失败，正常退出。最终慢存储 Paper/Folia 各 62 项；既有生态菜单各 39 项（各含一次自有 SIGKILL 与恢复）；协议后台回归各 40 项，共 **282** 项成功检查，均使用本批 Java 21 构件。

保留的脚本问题：`fixed-paper` 29 项后因空窗口标题 TypeError 退出，源码/夹具/driver 在 `first-worker-script/`。随后将队列场景加强为“延迟真实步进，排队 reset”，令错误执行可通过 tick/配方识别。`fixed-v2-paper` 57 项中只有末次重启步进断言失败：通用 Inventory ACK 到达后过早捕获 tick 4，实际最终文件已到 tick 5，内部状态哈希 `c2ec6b69dc8af4f009bbf7cc3b45fd3e80301515821ebbb56ab238958ce7691a`，文件 SHA-256 `5cfe3a76d7e5b742b9a09ebe4bbfd0c1de9729bf53d556acafd4bd95d54606f7`。`second-worker-script/` 保存原脚本。终版按具体 tick/标题/选择等待，并应用服务器 cursor 更新；两端均通过。三轮生产源码与 JAR 相同，未覆盖失败结果，未重跑旧基线或已经成功的菜单/协议回归。

独立审计核验 144 份生态和 46 份协议记录，重算 134 个当前及 16 个历史检查点，单独核验 16 个故意损坏的内部字段；全部 36 份最终玩家文件均解码并与最后快照绑定，提前捕获的失败场景单独验证实际 tick 5。校验群体、栖息格、物质及能量守恒，不宣称重新演算整个生态。349 份载荷首次在 cwd `/` 通过审计，56 个记录 PID 均退出。复核：`python3 -B docs/evidence/p5/ecology-player-worker-20261128/audit_evidence.py docs/evidence/p5/ecology-player-worker-20261128`；见[证据摘要](evidence/p5/ecology-player-worker-20261128.json)。

终稿 `.work/ecology-player-worker-20261128/java21|java25/plugin.jar`：Java 21 SHA-256 `26c67ec7aa33d2ffe6bfc6611904e7292ad3c9ac40207263afe1ace480e0d3b7`，Java 25 `7730e46438afb5526786be8e0711de3ec787c4524dbcde1ee70648baf05f29f6`。target 已放回同一 Java 21 JAR，见 `target-artifact.json`。全部构建和驱动均结束，最后 `fixed-v3-driver` 已收取退出 0，无待观察句柄，**不要重跑已完成驱动**。没有部署、推送或发布。

下一项可检查 `ProgramEditorMenu` 与 `LaboratoryMenu` 的个人存储，再处理蓝图/工坊/装配及 `ArenaRulesetMenu`。这些仍同步调用 `PlayerStateStore.get/set(Player, ...)`，涉及跨菜单状态、设计文档和编译/调试，不能机械替换为后台调用。每个域须明确线程归属、最新状态与持久后发布。用户已确认无外部验收资源，不重复追问；合成延迟不代表专用硬件性能，真实结算关闭，总目标 active。

## 已完成的前一协议玩家存储批次

工作目录 `.work/protocol-player-worker-20261128`，基线 `d06898a`。新增 `ProtocolStorageWorker` 与 `ProtocolPlayerStore`，协议芯片、收件箱及目标跨服提交统一串行后台执行。玩家线程采集限量 PDC、检查权限并更新 Inventory；全局 256 / 每玩家 4 个请求、32 MiB 快照预算，额度持有到回调结束。保留原 30 秒准入和 120 秒包期限，慢读取后重新判定过期；存储故障不发终态 ACK，持久成功后才确认。

芯片 compare-current 更新、最新收件箱按消息身份删除、清空保留去重、菜单共享打开标识和原 Inventory 校验均已实现。断线按具体连接身份取消未开始任务，已开始提交继续完成。关闭最多五秒等待 I/O 与执行中回调，无法确认时报告不完整。Player 按 UUID 相等的反汇编证据保留，因此 map 删除使用对象身份。旧 PDC 类型错误或超限不阻止权威文件读取；无文件时拒绝错误导入。

慢存储 Paper/Folia 各 **40**、收件箱各 **46**、芯片各 **26** 项通过，属于菜单构件；终稿 Paper/Folia + Velocity 各 **78** 项通过，含准入、内部损坏重试、拒写、离线/重连、目标崩溃及真实跨服慢读写时的回执顺序。主要运行共 **380** 项，较早构件另有 **236** 项，不转授终稿。新增 Java 回归 **30**，终稿 Java 21/25 全仓各 **1,376** 项、**135** 套通过；Python **32**、Node helper **4**、模块边界和语法检查通过。旧 Paper 四种慢读写完整 20 项中 12 项隔离失败；没有将合成延迟换算为目标硬件性能。

构件阶段严格分开：初轮 `java21|java25` 各 1,371 项，精确源码未冻结；`final-*` 为原准入期限和菜单/worker 构件，各 1,374 项。`release-*` 仅修正接收方满额反馈，各 1,374 项、两端代理共 156 项；`verified-*` 加连接身份回归，各 1,375 项；最终 `complete-*` 加旧 PDC 类型容错，各 1,376 项并运行终稿两端代理。四个后续源码快照分别在构建前冻结。增量 JAR、源码和嵌套类反汇编核对保存，菜单/worker 结果不冒称终稿重跑。

原两次测试编译错误、第一次代理在 22 项后等待忙碌反馈超时，以及错类型 PDC 旧实现 10 项中 1 个错误均保留。便携审计独立核验 331 有效、24 损坏记录；32 包在本地临时密钥下核验 HMAC 后脱敏。793 份载荷在 cwd `/` 通过，104 个记录 PID 退出。见[证据摘要](evidence/p4/protocol-player-worker-20261128.json)；复核：`python3 -B docs/evidence/p4/protocol-player-worker-20261128/audit_evidence.py docs/evidence/p4/protocol-player-worker-20261128`。

终稿 Java 21 SHA-256 `f836fe8fedb3134798e74ee418eebca15c3f8aa6d3011c7a6e465f2f08acb522`，Java 25 `f92ae28305ce0ccbcb1aeb3c7f28b5db27560f1dfac4e3e7a0198867104b9713`。target 已放回相同终稿 Java 21 JAR，见 `target-artifact.json`。本批全部构建、专项、菜单和代理驱动均结束，无待观察句柄，**不要重跑已完成驱动**。没有部署、推送或发布。

后续可针对 `EcosystemMenu` / `EcologyRecipeMenu` 的个人生态读写继续设计线程隔离；目前 `PlayerStateStore.get/set(Player, ...)` 仍同步执行。程序、蓝图与其他个人域也需分别核对，不能把协议迁移说成全部个人存储已后台化。先保持玩家对象只在所属线程访问，候选计算/持久提交串行，界面更新核对请求身份，再用具体回归证明。用户已确认无外部验收资源，不重复追问；真实结算关闭，总目标 active。

## 已完成的前一协议内部存档重试批次

工作目录 `.work/protocol-checkpoint-retry-20261128`，基线 `4883070`。生产只改 `PlayerStateStore`、`ProtocolInboxStore`、`ProtocolMenu`：新增带解码器的存储读取，将持久检查点解码错误包装为 `UnavailableException`，芯片与收件箱使用该路径。原接收器已有“存储错误不发终态 ACK”处理，因此损坏存档不再被误当成不合法新消息而删除源包。保留解码原因，正常容量/协议拒绝与全部格式不变。修复必须发生在原协议包 120 秒有效期内；不续期、不保证聊天反馈 exactly-once。

旧 Paper 完整 45 项，四种版本/owner 损坏均出现提前拒绝和源包删除，12 项失败，无运行错误。脚本先设读权限故障捕获真实签名包，再开放读取测试内部损坏；记录故障原文、外层有效校验和、原/损坏/投递/清空快照。旧版为了完成后续修复与重放观测，四次明确记录由夹具放回已丢失原包；修复版不需要此干预。新 Paper/Folia + Velocity 各 45 项通过，包含既有拒写、40 秒离线、重连、清空重放及自有目标 SIGKILL。

新增六项存储测试；最初定向实际 12 项，其两个 codec 模式遗漏 Codec 后缀，没有选择对应套件，说明在 `test-selection.txt`。双 JDK 全仓各 1,346 项、132 套通过，已覆盖真实 codec 套件。初次收件箱菜单 `inbox-paper` 完成 36 项后因等待原解码错误提示超时，存档已恢复且正常退出。提示修正保留原原因，既有损坏单测加上诊断保留断言；`pre-diagnostic/` 保存全仓/代理构件对应源码与测试，原失败日志与结果保持原样。

提示终稿另构建 `final-java21|final-java25/plugin.jar`，各运行四套共 21 项定向测试。两个 JAR 相较全套构件只改变 `PlayerStateStore` 及其嵌套异常类编译信息；反汇编确认仅带解码器的 get 方法改变，其他方法和嵌套类指令/常量相同。最终 Paper/Folia 收件箱各 46、芯片各 26 项通过，全部成功场景合计 234 项、12 次正常 JVM 退出和六次自有 SIGKILL。代理结果属于提示修正前的构件，不把终稿说成重新执行全套或跨服。

便携审计独立核验 179 有效玩家记录、21 损坏记录，12 包 HMAC 在本地临时密钥下核验后脱敏；原包字段和持久去重回执独立绑定。首次审计把九份刻意损坏的菜单快照当作正常记录，原源码/失败保留。修正后验证外层校验和、零魔数、独立解码拒绝及剩余字节与已知初态完全相同，连同十二份代理损坏样本单独计数。389 份载荷在 cwd `/` 通过审计，45 个记录 PID 均退出。

复核：`python3 -B docs/evidence/p4/protocol-checkpoint-retry-20261128/audit_evidence.py docs/evidence/p4/protocol-checkpoint-retry-20261128`，见[证据摘要](evidence/p4/protocol-checkpoint-retry-20261128.json)。全套/代理 Java 21 SHA-256 `8be57b3d3f31edf0735347b7904fafcc29522e312ddd4b23a643d75c37d3513b`，Java 25 `5876e5740d1f26bb671d9e7398df8e845f36d3348e4be5c641ed69292b819017`。终稿 Java 21 `e74533c26720d629af6508e00a2dce48547fcab46712df671163e1d6849b5763`，Java 25 `21700caabb2968f152bc6bcc5b7e356ec0d281a59b3d13eee355e88e9c11fc63`；target 已放回同一终稿 Java 21 JAR，见 `target-artifact.json`。全部驱动结束，无待观察句柄，**不要重跑已完成场景**。没有部署、推送或发布。

下一步仍可检查玩家持久存储和协议收件的线程边界。本批只修复存储错误分类，不能宣称这些 I/O 已后台化；PDC、Inventory、权限与玩家线程归属需要一并设计，所有收件箱变更也必须保持顺序以免覆盖新消息。三个源发件箱的后台化已完成。用户已确认没有外部验收资源，不重复追问；真实结算关闭，总目标 active。

## 已完成的前一竞技源发件箱批次

工作目录 `.work/arena-outbox-worker-20261128`，基线 `da3fffb`。新增 `ArenaRelayOutboxService`；`ArenaCommandRelayService` 保留入口验签、路由及接收限流，将源保存/扫描/验签/响应删除/过期清理交给有界单线程。传输与反馈使用全局调度器，共享配额覆盖回调与直接本地执行。扫描和重复响应合并，优先最久未尝试包，维持每秒 32 次上限。重定向只签署发送副本，持久原包、身份和期限不变；本地接管合并执行，确认结果走相同后台删除路径。响应核对完整身份、authority、peer、时间、原字节与连接快照；删除后的掉线窗口不保证聊天反馈。

关闭取消排队变更、抑制迟到回调，最多五秒等待已开始存储和运行中的回调，插件汇总关闭结果。JAR 新增 worker 和 transport adapter，改变 relay 与 plugin；已有 Route/ReceiveWindow 指令及常量相同，诊断类未进入生产构件。

新增并发测试最终 20 项。Java 21 全仓构建先编译 19 项，共 1,339 项；此后新增正在执行回调的关闭等待测试并加强本地接管同步。Java 25 全仓 1,340 项已包含全部 20 项，最终 Java 21 单独再跑 20 项通过。原 19 项测试源码由两处明确修改逆向恢复，存于 `initial-test-source/`，说明在 `test-review.txt`。生产源码在全套构建开始后未再修改。定向 128、Python 32、Node helper 4、边界和脚本语法通过。

旧 Paper 完整 22 项中八项隔离检查失败，正常退出。新 Paper/Folia 各通过 worker 专项 35、peer 组合 74、cluster 组合 41，共 300 项；六次成功场景合计 26 次正常 JVM 退出和四次自有 SIGKILL。peer 含九种源路径故障、共享准入、完整房间生命周期、256 房间分页及 64 席位名册；cluster 含 mTLS etcd 故障、准入/过期、接管、不确定提交、原包本地重试和重启。worker 含保存/扫描/删除/清理慢存储、离线重试、31.5 秒保存及真实队列过期、源停服与恢复。

保留的失败：初次线程工厂生成误写 `.arena()` 导致编译失败，测试前已修正。首版过期诊断包假定所有版本均有三个字符串，二版又误用 32 位长度；实际 v1 两段、v2/v3 三段且均为 16 位前缀，三次不完整运行各达 15 项后 RangeError。保留 `first-fixture/`、`second-fixture/` 与原日志，正式重跑前已独立核对原 UUID 和 30,000 ms 期限。`worker-final-paper` 的全部 35 项及四次正常退出通过，但共享汇总误要求目标崩溃。原结果仍 `passed:false`，`worker-paper-summary-review.json` 单独复核；`pre-summary/` 保留当时脚本。Folia 用修正汇总条件通过，未重跑 Paper。

独立审计重算 666 本地和 16 复制检查点，核对 64 查询页与 26 名册视图；本地 43 包 HMAC 验证后脱敏临时配置。969 份载荷在 cwd `/` 首次审计通过，79 个记录 PID 均退出。复核：`python3 -B docs/evidence/p8/arena-outbox-worker-20261128/audit_evidence.py docs/evidence/p8/arena-outbox-worker-20261128`。见[证据摘要](evidence/p8/arena-outbox-worker-20261128.json)。

最新构件 `.work/arena-outbox-worker-20261128/java21|java25/plugin.jar`：Java 21 SHA-256 `ae6dec79040d38c37a41124b8f96e92f891fec10c7a27989e2d9d656c3acad28`，Java 25 `c6b5eceef55df6b3270efc0313c40fe6ed53a0aeb1acb29948d33d28ed929b2a`。最终 Java 21 定向 clean test 后，target 已放回同一已验证 Java 21 JAR，见 `target-artifact.json`。所有驱动结束，无待观察句柄，**不要重跑已完成的驱动**。没有部署、推送或发布。归档保留已执行脚本；提交整理仅删除新场景脚本末尾一个空白行，前后哈希及差异见证据摘要。

三个源发件箱均已后台化。下一项先检查玩家持久存储和协议目标收件的线程边界；PDC 迁移、Inventory 及玩家线程归属须明确处理，不能直接把 Bukkit 操作搬进 worker。用户已确认暂时没有外部验收资源，不重复追问。合成延迟只证明调度隔离；真人、专用硬件、组织身份、机器故障、StarCore 已发布原子 API 仍待验收。真实结算保持关闭，总目标 active。

## 已完成的前一协议源发件箱批次

工作目录 `.work/protocol-outbox-worker-20261128`，基线 `023d06a`。新增 `ProtocolRelayOutboxService`，`ProtocolNetworkService` 将保存、扫描、验签、回执删除和过期清理交给有界 worker；传输与反馈在全局调度器执行，最多 256 个未结束任务，共享准入保留至回调结束。合并扫描与重复 ACK，优先最久未尝试包，删除前核对原身份、peer 和字节。协议收件回执不要求发送者仍在线；删除后的掉线或故障仍可能丢失聊天反馈，不宣称聊天 exactly-once。关闭等待已开始的提交，取消排队操作，抑制迟到回调，并汇总 worker/callback 退出结果。

新增并发测试 17，定向 133；Java 21/25 全仓各 1,320；Python 32、边界与脚本语法通过。旧 Paper 同脚本完整 30 项，保存/扫描/ACK 删除/过期清理的八项隔离检查失败，正常退出。初次新 Paper 组合完成 95 项后等待成功 ACK 超时，原因是诊断 pair 的载荷漏写 `8:` 字段长度前缀，目标正确拒绝。保留 `first-source/`、原包、日志及结果；修正后专项 Paper 34 项和组合 Paper/Folia 各 104 项均通过，共 242 项。组合每端各一次自有目标 SIGKILL、一次源正常重启；三次成功运行共有 12 次正常 JVM 退出与两次受控崩溃。

终稿另修正关闭中断日志误写的 factory 通道名。保留全套回归构件 `java21|java25/plugin.jar` 和 `verified-source/`；终稿构件在 `final-java21|final-java25/plugin.jar`，两端重新打包并各跑 17 项并发测试。包条目与反汇编比较确认只改变 `ProtocolRelayOutboxService` 的该日志常量；没有重跑已成功的全仓或实服流程，不能声称终稿具有独立实跑记录。

独立解码 236 份收件箱记录，核对保存/删除时序、回执绑定、重复投递去重、队列过期无新消息及重启只恢复已提交包；58 个包的 HMAC 在临时配置下本地验证，公开配置已脱敏。410 份载荷在 cwd `/` 首次审计通过，44 个记录进程退出，诊断插件不在生产 JAR 中。所有驱动均结束，无待观察句柄，**不要重跑已完成驱动**。复核：`python3 -B docs/evidence/p4/protocol-outbox-worker-20261128/audit_evidence.py docs/evidence/p4/protocol-outbox-worker-20261128`，见[证据摘要](evidence/p4/protocol-outbox-worker-20261128.json)。

终稿 Java 21 SHA-256 `b3fd966b2c97f08f99c1a91a02dd40296820f8079396021a3ed23aa53bc2339f`，Java 25 `67d430a1a5b3f85c7e3cdacd9a6b88f992a336bb9e570af08223fba6eda04634`。完整回归构件摘要分别为 `9925e1faa690f7977df0d6b5d4f1302c873ec72451d89064cf1ffb8eadc98f4a`、`e8f19fc891d8d0232909b0e7c916af627846c54b2bd6862c1143648e4a7f3021`。没有部署、推送或发布；真实结算保持关闭。

下一项可核查 `ArenaCommandRelayService` 的源保存/扫描/响应删除：这些仍访问全局线程磁盘，且包含集群重定向与本地接管逻辑，不能机械照搬协议 worker。玩家收件存储也未在本批迁移。用户已经确认没有外部验收资源，不重复追问；合成慢存储证明调度隔离，不能替代目标硬件性能或真人、组织身份、机器故障、上游原子 API 验收。总目标仍 active。

## 已完成的前一工厂源发件箱批次

工作目录 `.work/factory-outbox-worker-20261128`，基线 `1abff3c`。新增 `FactoryRelayOutboxService`；`FactoryCommandRelayService` 将保存、扫描与回执删除委派给它。`ProtocolNetworkService` 提供共享准入和事件更新的连接快照；`PeerCommandOutboxStore` 的暂停检查不再锁住文件操作，`RelayStoragePaths` 暂停标记为 volatile。插件汇总源 worker 的关闭结果。最多 256 个未结束回调任务，扫描合并与响应去重，配额覆盖回调；最久未尝试优先派发，避免饥饿。删除前核对源包字节、peer、玩家和连接，保持持久删除后才反馈。

15 项新并发测试，定向 125；Java 21/25 各 1,303；Python 32、边界/语法通过。旧 Paper 三种慢操作均在全局线程，25 项中六项隔离断言失败，正常退出。新 Paper/Folia + Velocity 各 109 项通过，含源/目标路径矩阵、2000 次共享和目标准入、目标缓存慢锁、31.5 秒源保存与真实排队过期、离线保包、重连、源提交中停服与重启。每端一个自有目标 SIGKILL、两个预期拒绝启动、最终目标恢复和一次源正常重启；六次正常 JVM 退出、一次受控崩溃。

初次 baseline 路径少写 plugin.jar，未启动服务即被预检拒绝；初次辅助检查把已消费的 stdin 传给 python，实际零检查。均保留日志，修正后的辅助脚本确实运行 32 项测试。旧脚本快照按后续只增加源停服场景的差异恢复，SHA-256 与旧运行记录一致。目标故障启动时两个诊断插件也拒绝安装，属预期依赖失败。

独立审计 103 工厂、6 名册、13 回执表、4 WAL；本地 29 包 HMAC 验证后脱敏临时配置。283 份载荷，39 个记录 PID 均退出。两份 JAR 只增加源 worker 及 transport adapter，并改变五个相关生产类；两个已有嵌套记录的指令/常量相同，诊断类未混入生产 JAR。真实结算关闭，没有部署、推送或发布。

最新构件 `.work/factory-outbox-worker-20261128/java21|java25/plugin.jar`：Java 21 `40be3148f85998e640d254d9674bed782e6c05fefbfe86a4a14cf64cabf61bdf`；Java 25 `1a3fe9cbb633a1a8bfcba608bb9b94ddb379a5a17b2102e6f0a38a712c0d71a6`。本批全部驱动和实服已结束，无待观察句柄，**不要重跑完成的驱动**。便携复核：`python3 -B docs/evidence/p6/factory-outbox-worker-20261128/audit_evidence.py docs/evidence/p6/factory-outbox-worker-20261128`。见[证据摘要](evidence/p6/factory-outbox-worker-20261128.json)。

下一批先检查 `ProtocolNetworkService` 的协议源发件箱，或 `ArenaCommandRelayService` 的竞技源保存/扫描/响应删除；这两处仍有全局线程磁盘访问。不要误称本批已迁移三类通道，也不要把源端持久删除后的断线窗口宣称为聊天 exactly-once。用户已确认没有外部验收资源，不重复追问；总目标仍 active。

## 已完成的前一工厂后台存储批次

工作目录 `.work/factory-worker-20261128`，基线 `cdc0002`。生产仅 `FactoryService`、`FactoryCommandRelayService`、`StarGenesisPlugin`。工厂命令/存档/WAL/回执/名册快照由有界单线程执行；线上玩家读取及回复通过全局调度器，配额持续到回调完成或被拒绝。目标接收器取消直接读回执，缓存重试也走统一准入。意外 worker 故障暂停服务；关闭取消排队操作、抑制迟到回复，最多等待五秒确认进行中提交/回调退出并汇总关闭结果。启动恢复仍同步拒绝损坏存储。

新增 `FactoryWorkerTest` **11** 项，既有同步服务测试使用分离调度器；真实并发测试始终用生产 worker。定向 **102**、Java 21/25 各 **1,288**、Python **32**、边界/语法通过。每端新后台场景 **16**、原菜单首次打开 **37**、Velocity 工厂组合 **52** 项全部通过，总 **210**。代理组合含缓存回执慢锁、2000 次准入、路径链接故障、一次自有 JVM SIGKILL、两次预期启动拒绝和最终恢复。专用后台场景含真实 30 秒排队超时、关闭时提交、重启后的下一次推进。

旧三项单测分别有两项断言失败和一次重复请求超时；旧 Paper 在后台线程断言处失败，日志显示 global=true 且心跳晚于释放，正常退出。首轮定向单测仅一处 status 文本断言写成 tick=1，修正为现有 tick 1 后通过。初次本地包审计遗漏 Base64 解码，初次便携审计误把领取算成生产动作；原脚本及失败日志保留。最终是两次排队生产动作、六次账本转移。代理故障启动时诊断插件也无法安装，属预期依赖拒绝，已明确审计。

独立核验 **32** 工厂存档、**27** 名册、**12** 回执表和 **4** WAL；六个包的 HMAC 在本地临时密钥下验证，公开包体与回执绑定可复核，临时凭据已脱敏。归档 **288** 份载荷、**50** 个记录 PID 均退出。两个 JAR 各仅三种生产类及其三个嵌套记录的编译字节变化，嵌套记录指令/常量一致；诊断类不在生产 JAR。

最新构件 `.work/factory-worker-20261128/java21|java25/plugin.jar`：Java 21 SHA-256 `8b12118cef6f0158f7db37e16c685b568a1afe2620e121d20b762514d50f5f88`；Java 25 `5e98d5f72b79c7e18558617f4c6788f2161ff7f2f2181ce4bca739133cb94216`。所有构建、复现与实服已经结束，无待观察句柄，**不要重启已完成驱动**。便携复核：`python3 -B docs/evidence/p6/factory-worker-20261128/audit_evidence.py docs/evidence/p6/factory-worker-20261128`，见[证据摘要](evidence/p6/factory-worker-20261128.json)。

后续如继续性能闭环，应先独立检查源发件箱和传输服务的存储线程边界；本批只完成工厂所属服务器与目标回执的隔离，不把已有同步启动恢复或其他域宣称异步。用户已确认暂时没有外部验收资源，不要重复追问。真人、专用硬件、机器故障、组织签名与 StarCore 生产原子转移依赖仍未验收；真实结算关闭，总目标仍 active。

## 已完成的前一共享生态后台存储批次

工作目录 `.work/shared-ecology-worker-20261128`，基线 `760d445`。生产改动为 `SharedEcologyService`、`EcologyGroupStore`、`StarGenesisPlugin`。运行命令、存档和组快照由一个有界 worker 串行处理，在线玩家采集与回复回到全局调度器。持久成功后才发布状态，配额保留到回调完成或不能调度。关闭取消排队变更、抑制迟到回调，等待已开始提交和正在执行回调，五秒内不能确认退出则记录关闭不完整。意外工作故障暂停后续访问直至重启。启动恢复仍同步校验，损坏存档仍拒绝启用。

`EcologyGroupStore.requireAvailable` 改为读取 volatile 暂停异常，不再等待文件操作持有的 monitor；菜单在慢存储期间可继续响应，实际文件操作仍同步校验同一暂停标记。组和生态检查点不可变，运行中的 EcologyWorld 仍在同一个 worker 内创建、推进和关闭。新增十项真实并发测试，原准入/持久化/查询测试用独立 dispatcher 保留确定性调度；定向 56、双 JDK 各 1,277、Python 32、边界和语法通过。

同脚本旧 Paper 完成七项，三项明确失败：存储仍在全局线程、心跳与可用性检查等待写入；随后 31.5 秒延迟中成员菜单反馈超时，正常退出。旧三项服务测试为两项断言失败、一项锁等待 TimeoutException，原源码和报告保留。新 `shared_ecology_recovery_smoke.mjs --worker-only` 在 Java 21 Paper/Folia 各首次通过 19 项；控制台诊断门延迟 2 / 31.5 / 2 秒，实际文件操作不变，证明菜单和心跳继续运行、成员移除排队超时、提交后回复与停服中步进恢复。每端三名非 OP 离线客户端、两次正常退出，存档 tick 0 → 1 → 2 → 3，重启仍为 3，最终删除。

同构件恢复回归 `--input-admission --query-refresh --fault-seconds 30` 在 Paper/Folia 各首次通过 63 项，每端三名离线客户端、四次自有 SIGKILL、一次正常退出；覆盖旧步数拒绝、成员撤权、拒写重试、响应对账及重启删除。未改动的共享菜单脚本各首次通过 35 项，每端两名客户端、一次正常退出，保留 12 次控制台暂存任务与两次真实过期。成功实服检查合计 234 项，没有重跑以前已完成的测量批次。

独立审计重算 51 份生态组记录，复核成员与物质/能量守恒，包含旧版失败的残留检查点；不宣称重执行整个生态演化。JAR 仅三类及四个嵌套类不同，嵌套类反汇编指令/常量一致，诊断类不在生产构件中。归档脚本初次把字典字段判断插入列表遍历，未生成载荷；后续审计也因文件缺失退出，均留记录。首次实际审计错误要求精简菜单配置必须含 relay 段，修正为允许默认关闭后通过。202 份载荷在 cwd `/` 审计通过，35 个记录进程退出。

最新构件 `.work/shared-ecology-worker-20261128/java21|java25/plugin.jar`，Java 21 SHA-256 `119e8ef19cb1a7b630d6c1bc951624d28531c3035882e1034e3389a49e8460c4`，Java 25 `5d44030102c3f81ac85c4e177ae645c9fa8fb521ceee417988e668ed3100e13f`。所有构建和实服已结束，无待观察句柄，不重跑。复核：`python3 -B docs/evidence/p5/shared-ecology-worker-20261128/audit_evidence.py docs/evidence/p5/shared-ecology-worker-20261128`；见[证据摘要](evidence/p5/shared-ecology-worker-20261128.json)。本批未跑路径故障矩阵、跨服/集群、新长测或外部验收；合成延迟不代表目标硬件性能，真实结算关闭，总目标未完成。

## 已完成的前一竞技后台存储批次

工作目录 `.work/arena-worker-20261128`，基线 `d2a0c14`。生产改动为 `ArenaMatchService` 和 `StarGenesisPlugin`：本地与集群的恢复、查询、变更和超时共用有界工作线程，维护任务合并；房间世界始终由同一线程访问。持久提交后才更新内存并回到全局调度器回复。准入配额直到回复完成或调度拒绝才释放，参与者通知携带不可变集合。关闭后排队变更不执行、迟到回调不投递；已开始的提交不被中断，最多等五秒确认工作线程和正在执行的回调退出。未确认退出记录关闭不完整；意外运行时/链接故障暂停服务直到重启，避免更换线程破坏房间所有权。

新增 `ArenaMatchWorkerTest` 九项，原持久化与入座重试用例适配异步完成；定向 70、Java 21/25 全仓各 1,267、Python 32、边界及语法通过。两个 JAR 新增匿名 executor 类，改变服务与插件；Environment/PendingRoom 的指令与常量反汇编相同。诊断类不在生产 JAR 中。

`arena_match_recovery_smoke.mjs --worker-only` 在 Java 21 Paper/Folia 各通过 17 项。受信控制台夹具通过生产类加载器安装有界 FileOperations 延迟门，实际写入仍委托文件系统，延迟 2 / 31.5 / 2 秒。每端五名非 OP 离线客户端，记录 revision 0 → 1 → 2 → 3，正常停服等待提交后重启仍为 3，最终删除；全局心跳先于存储释放，回复在全局线程，过期换座不改变房间。慢存储仍会延迟后续竞技请求，这不是目标硬件性能验收。

同一 Java 21 构件另完成 Paper/Folia 恢复与准入各 50 项（每端三次自有 SIGKILL、一次正常退出）、入座重试各 24 项（两次正常退出）、Velocity 普通查询各 37 项及 mTLS etcd 集群各 30 项，成功场景合计 316 项。普通查询使用 256 个合成房间、64 席位名册和真实代理命令；集群覆盖分区接管、限额/过期、提交结果不确定、原请求重试和重启。仅操作自有 JVM/etcd，全部已退出。

保留的失败：旧代码两项服务回归失败。首轮旧 Paper 的 `.class` 诊断资源不可用，零项检查；改为 `.bin` 后，旧构件同最终脚本完成五项、两项明确失败，31.5 秒全局阻塞导致真实客户端 30 秒超时，不能计作完整 17 项基线。首次普通 Folia 跨服在第 12 页触发一秒限流，并因未观察的响应 rejection 缺少最终结果 JSON；日志、命令退出 1 和检查点保留，进程核查无匹配遗留 JVM。`arena_proxy_smoke_scenario.mjs` 改为回复后计时并用 Promise.all 同时观察排队与响应错误，新目录 `peer-final-folia` 的 37 项通过。Paper 使用 `pre-pacing/` 快照，集群实际使用独立 `arena_cluster_runtime.mjs`；生产 JAR 未因脚本修正改变。

便携审计重算 846 份本地和 16 份复制房间记录，核对 64 页查询、26 份名册及六个集群请求字段。计数包含失败运行和合成房间；临时凭据已脱敏，不把离线字段解码说成独立 HMAC 验证。初次审计误用普通跨服脚本摘要比较集群，原源码/错误保留，按实际 runner 引用修正后通过。1,139 份载荷在 cwd `/` 审计通过，66 个记录进程退出。

最新构件 `.work/arena-worker-20261128/java21|java25/plugin.jar`，Java 21 SHA-256 `7270adbdfc0a778a50d22af04f6e9b4effce1d7598b6751f1dd7009efe841830`，Java 25 `6b8213d4c31be910d3ad4cbd32d1ee341e15f0c4a739d0d2fb5002b3e151f822`。所有构建、实服和代理任务均结束，无待观察句柄，不重跑成功场景。复核：`python3 -B docs/evidence/p8/arena-worker-20261128/audit_evidence.py docs/evidence/p8/arena-worker-20261128`；见[证据摘要](evidence/p8/arena-worker-20261128.json)。本批未做新长测、真实玩家、机器断电或正式发布；真实结算关闭，全部阶段仍未完成。

## 已完成的前一竞技入座重试批次

工作目录 `.work/arena-join-retry-20261128`，基线 `80cee47`。生产仅 `ArenaMatchService.joinNow`：调用原有入座校验与候选变更后，只在房间版本变化时持久保存。重复加入同席位不再重写存档；真实换座继续先提交后发布。候选复制仍保留，未宣称分配或延迟优化。

新增 `ArenaJoinRetryTest` 六个参数化用例，覆盖本地/直接转发服务入口、拒绝同步时的相同席位重试、失败换座保留旧席位、恢复后版本只增加一次、占用/未知席位、过期版本、存储不确定提交暂停及开始后的名册锁定。旧源码针对性 50 项中两项失败；其余 48 项通过。修改后双 JDK 全仓各 1,258、Python 32、边界及语法通过。

现有 `arena_match_recovery_smoke.mjs` 增加独立 `--lobby-retry-only` 场景。旧 Java 21 Paper 完整 24 项出现五项产品失败；新 Java 21 Paper/Folia 各首次通过全部 24 项。三次运行脚本完全相同，没有脚本修正或运行重试。每次五名非 OP 离线客户端、两次正常退出，没有诊断插件或 SIGKILL。两个普通重复入座的文件重写从 2 次降到 0 次；拒写、实际换座失败后重试、正常重启、重复准备/动作以及删除都已验证。

独立解码和重算 30 份检查点哈希 `b6556a61aadb521f18e0f52c79e677a54a080f8ca69fd681cf9f8c2d1280a0da`，最终删除前为 tick 0/revision 8、一个待定等待动作。各运行房间 UUID 随机，排除此字段后十组对应状态一致，不宣称跨运行字节相同。两版 JAR 只改变 `ArenaMatchService.class`。101 份载荷在 cwd `/` 审计通过，15 个记录进程退出。

最新构件 `.work/arena-join-retry-20261128/java21|java25/plugin.jar`，Java 21 SHA-256 `5e63cffca80ce4c1f4643a6594c3de388c53c7b322dcaa3a62830b86d88d8d33`，Java 25 `936bc4b808a56a07b9533d8714704ff8f88ed2c986e4a0df414de19464de0824`。本批构建、旧版复现和实服已结束，不重跑。复核：`python3 -B docs/evidence/p8/arena-join-retry-20261128/audit_evidence.py docs/evidence/p8/arena-join-retry-20261128`；见[证据摘要](evidence/p8/arena-join-retry-20261128.json)。没有新跑完整崩溃恢复、跨服/集群、签名或长测；转发路径仅为服务入口回归，不算传输验收。真实结算保持关闭，外部资源仍缺，总目标未完成。

## 已完成的前一工厂菜单首次打开批次

工作目录 `.work/factory-menu-open-20261128`，基线 `3257096`。生产仅 `FactoryOrganizationMenu`：所有 inspect 回调统一捕获原 Inventory，在玩家调度器上核对同一实例。首次打开现在也拒绝把旧成功、权限关闭或错误反馈施加到后来界面；成员操作后的刷新继续在相同 holder 对应的 Inventory 上完成。正常从默认背包打开、当前请求超时反馈、权限复核以及独立成员操作的 busy 归属保持有效。

现有 `factory_menu_lifecycle_smoke.mjs` 增加 `--initial-open`，总计 37 项。首轮旧 Java 21 Paper 完整运行后有五项产品失败和一项测试误报：原有成员操作拒绝的消息观察区间包含了更早的首次打开拒绝。实际脚本留作 `baseline-script.mjs`；最终脚本只把两处观察起点移到首次打开拒绝之后。使用未修改旧 JAR 和最终脚本在新目录复核，五项产品失败仍在，原有回调检查通过。便携审计验证精确脚本差异和各回复区间，不把误报计为缺陷。

双 JDK 全仓各 1,252、Python 32、边界及语法通过。新 Java 21 Paper/Folia 各首次通过 37 项，包括正常首次打开、关闭/切换/重开、当前及过期权限检查、两类请求四次真实超时、拒写重试、所有者保护和名册冻结。仍使用既有受信控制台诊断插件，最多暂存四个任务，每次运行共暂存/释放 17 个，不修改准入或真实期限。每端两名非 OP 离线客户端，另外两个固定离线 UUID 只用于开厂冻结场景；四台自有服务均正常退出，没有本轮 SIGKILL、重启或长测。

独立审计解码 36 份名册和 8 份初始工厂存档，重算哈希 `5c72edb04cbcdafa3aad5f0bbe00b6e4a56b436d70ac9b175b7d5a33dc35a4ec`，九组对应存档在两次旧版、新 Paper/Folia 四次运行中完全相同。JAR 仅菜单和 holder 不同，holder 指令/常量一致。122 份载荷在 cwd `/` 审计通过，21 个记录进程退出。

最新构件 `.work/factory-menu-open-20261128/java21|java25/plugin.jar`，Java 21 SHA-256 `122555eeee773a36881f2422f249f0614275ecd6f50867892669b6c54c43051f`，Java 25 `baf9825a01f613b22c7a866c5727b6a0d116af139d7c320202736f44dd443cd8`。本批构建、复现和实服已结束，不重启。复核：`python3 -B docs/evidence/p6/factory-menu-open-20261128/audit_evidence.py docs/evidence/p6/factory-menu-open-20261128`；见[证据摘要](evidence/p6/factory-menu-open-20261128.json)。没有耗时/分配、签名/mTLS、跨服/集群、真人或机器故障验收；真实结算保持关闭，总目标未完成。

## 已完成的前一共享生态菜单生命周期批次

工作目录 `.work/shared-menu-lifecycle-20261128`，基线 `b950bab`。生产仅 `SharedEcologyMenu`：首次打开和后续刷新都捕获原 Inventory，在玩家调度器上核对它是否仍打开；过期成功/失败不影响后来界面。刷新前若已离开原菜单则不提交查询，当前导航请求设置 busy，失败解除等待。关闭统一在忙碌拦截前处理，权限检查仍先执行。提交给服务的命令继续完成并向玩家反馈，不因关闭而撤销。

旧 Java 21 Paper 完整执行 35 项，汇总 13 项产品行为失败。新 Java 21 Paper/Folia 各首次通过 35 项，三次使用完全相同的脚本和诊断源码，没有运行重试或脚本修正。新 `shared_menu_lifecycle_smoke.mjs` 验证初次打开覆盖、旧错误反馈、三条导航路径、关闭/权限撤销、两次真实超时、拒写重试、成员移除与旧步数拒绝。受信控制台夹具包装生产 scheduler，最多暂存四个任务，每次运行实际暂存/释放 12 个，保留原调度器、准入与 30 秒期限。

双 JDK 全仓各 1,252、Python 32、边界和语法通过。三次重复导航点击和两次已离开菜单的命令回调，其额外查询分别由旧版 1 次降至新两端 0 次；这些是实际调度计数，没有耗时或分配结论。每端两名非 OP 离线客户端，各正常退出一次；没有本轮 SIGKILL、重启或长测。

独立审计解码 33 份共享组并重算全部 v4 生态哈希，核对组 UUID/seed、成员列表、物质和能量守恒及只读/拒写保留。各运行最后为第 5 步、物质 227、能量 124；组 ID 和种子由正常创建分别产生，未宣称跨运行存档相同。JAR 仅菜单、Screen、SharedHolder 不同，两个嵌套类指令/常量一致。106 份载荷在 cwd `/` 审计通过，17 个记录进程退出。

最新构件 `.work/shared-menu-lifecycle-20261128/java21|java25/plugin.jar`，Java 21 SHA-256 `b67194a56e22e2a2088282878a11f2d229928d8fbf16a406f540489759dba1f9`，Java 25 `abbd8e61f6d6fc3ea68a9e5e2c485de6f64368801e4d44e4b93fbc741ac826a6`。本批构建、复现和实服均结束，不重启。复核：`python3 -B docs/evidence/p5/shared-menu-lifecycle-20261128/audit_evidence.py docs/evidence/p5/shared-menu-lifecycle-20261128`；见[证据摘要](evidence/p5/shared-menu-lifecycle-20261128.json)。本轮未覆盖工厂菜单首次打开回调，后续可用独立复现继续检查。没有签名/mTLS、跨服/集群或外部验收；真实结算关闭，总目标未完成。

## 已完成的前一工厂组织菜单生命周期批次

工作目录 `.work/factory-menu-lifecycle-20261128`，基线 `50dab86`。生产仅 `FactoryOrganizationMenu`：成员操作后的刷新携带原 holder，成功与拒绝回调都在玩家调度器上核对它是否仍打开；旧结果不再打开/关闭后来的界面，旧拒绝不解锁新 holder。当前拒绝仍解除等待并提示重试。权限检查和关闭按钮先于忙碌拦截；关闭不取消工厂服务中的操作。显式首次打开语义保持原状。

旧 Java 21 Paper 跑完 26 项后汇总失败，7 项均为产品行为；新 Java 21 Paper/Folia 各首次通过 26 项。三次使用完全相同的脚本和诊断源码，没有运行重试；提交时仅去掉脚本末尾空白行，实际执行文本另存 `executed-script.mjs`，审计验证差异仅此一处。受信控制台测试插件用反射包装生产 scheduler，最多暂存四个任务；每次运行实际暂存/释放九个任务，释放仍进入原全局调度器和准入规则。两次真实等待超过 30 秒，分别验证旧 holder 不受理超时和当前 holder 可恢复重试。另验证权限撤销、拒写重试、所有者保护、重复成员和名册冻结；不向生产构件加入诊断接口。

双 JDK 全仓各 1,252、Python 32、边界和语法通过；新增实服脚本 `factory_menu_lifecycle_smoke.mjs` 已加入 CI 语法检查。每端两名非 OP 离线客户端；另外两个固定离线 UUID 通过命令加入名册，仅用于开厂冻结检查，不代表四名真人。三台自有服务均正常退出，本轮没有 SIGKILL 或重启验证。

独立审计复核 24 份名册和 6 份初始工厂存档，重算工厂状态哈希 `5c72edb04cbcdafa3aad5f0bbe00b6e4a56b436d70ac9b175b7d5a33dc35a4ec`，确认 96 组件、32 矿石、64 聚合物和 1,000 虚拟信用。八组对应存档在三次运行中字节相同。JAR 仅菜单及 holder 不同，holder 指令/常量一致；102 份载荷在 cwd `/` 审计通过，18 个记录进程退出。

最新构件 `.work/factory-menu-lifecycle-20261128/java21|java25/plugin.jar`，Java 21 SHA-256 `4991394b295de0104d1f202c0839b5b3c9d1775e88c5c861704c319d4f677d8b`，Java 25 `ad79b50217836f80bd117de720f6bc19303c81b4b5666741a9935d8040b782d4`。本批构建、旧版复现与实服均结束，不重启。复核：`python3 -B docs/evidence/p6/factory-menu-lifecycle-20261128/audit_evidence.py docs/evidence/p6/factory-menu-lifecycle-20261128`；见[证据摘要](evidence/p6/factory-menu-lifecycle-20261128.json)。没有耗时/分配、签名/mTLS、跨服/集群或长测；真实结算关闭，外部资源仍缺，总目标未完成。

## 已完成的前一生态菜单存储批次

工作目录 `.work/ecology-menu-storage-20261128`，基线 `f29538f`。生产仅 `EcosystemMenu`、`EcologyRecipeMenu`：读取当前字段后不再查询旧字段，恢复并规范编码后只在与当前字段不同时保存。旧字段/旧格式/缺少反应目录仍须持久迁移，当前字段损坏不回退；PDC 首次迁移规则未变。基因边界按完整检查点比较跳过无变更保存，真实编辑在候选保存后才更新 holder。配方返回捕获读写异常并保留草稿，配方增删的错误消息复用不确定提交保护。

旧 Java 21 Paper 完成 39 项检查后汇总失败：12 项为重新打开/返回/基因边界的产品问题，另有 `real_gene_edit_retry_commits` 将按钮文字“代谢成本 2”误写为“代谢 2”。原脚本保留 `baseline-script.mjs`，最终脚本只修正该文字；独立存档审计确认旧版真实基因重试的代谢值为 2，不把该误报计作产品缺陷。旧版一次自有 SIGKILL、一次正常退出均已结束。

Java 21/25 全仓各 1,252、Python 32、边界及语法通过。`ecology_menu_storage_smoke.mjs` 在 Java 21 Paper/Folia 各首次通过 39 项，每端两名非 OP 离线客户端、11 次无变更操作元数据观测；五次基因/步进/配方拒写、配方返回读失败、重置拒写及四次迁移拒写均保留状态并可重试。新生态、编辑、步进、配方由菜单产生；v1/v2/v3 与无目录 v4 由明确的有效历史格式夹具构造，迁移后零库存目录保留既有 131 单位物质和 4 单位初始能量。当前有效字段优先于损坏旧字段，损坏当前字段拒绝回退。每端一次自有 SIGKILL、一次正常退出，恢复后配方可删除并继续步进。

独立审计解码 84 份玩家记录，重算 69 份有效 v4 及 24 份旧格式检查点哈希，并复核守恒、基因、配方及迁移空间分配；另明确保留 24 个故意损坏内部字段。28 组对应玩家记录在旧 Paper、新 Paper/Folia 三次运行中完全相同。JAR 只改变两个菜单及两个 holder，holder 的指令/常量反汇编一致。没有新增 Java 单元测试；新回归在真实服务器执行。

最新构件 `.work/ecology-menu-storage-20261128/java21|java25/plugin.jar`，Java 21 SHA-256 `c2eff3a355da0bf77a317ed445f02202c9ca62a63251513efb7964081fb7a4e1`，Java 25 `8582edd1bf86f92a9c9a803ea9eaa87eaa9c8376fe190c30f7a00425a5af7d15`。156 份载荷证据在 cwd `/` 审计通过，14 个记录进程退出，构建/实服均结束，不重跑。复核命令：`python3 -B docs/evidence/p5/ecology-menu-storage-20261128/audit_evidence.py docs/evidence/p5/ecology-menu-storage-20261128`；摘要见[生态菜单证据](evidence/p5/ecology-menu-storage-20261128.json)。本轮只证明减少无必要读写，没有耗时/分配、Node 签名/mTLS、跨服/集群或长测；真实结算关闭，外部资源仍缺，总目标未完成。

## 已完成的前一收件箱交互批次

工作目录 `.work/protocol-inbox-interactions-20261128`，基线 `ee78b86`。生产源码仅 `ProtocolInboxMenu`、`ProtocolInboxStore`：翻页在读取/绘制成功后发布页码和消息列表；关闭、空白、说明、背包及窗口外点击不读盘。删除和清空读取最新状态，只在内容变化时保存，返回确认的检查点供界面使用，去掉后续重复读取。删除仍按消息身份，保留新到消息；旧条目已消失时只刷新。空清理继续校验当前存档，首次 PDC 导入规则未变；去重回执始终保留。异常提示不再断言“未保存”，不确定提交沿用原有存储暂停消息。

首轮旧 Java 21 Paper 完成 46 项检查，出现两项客户端光标误报：Mineflayer 未消费服务器的 carried-item / set_cursor_item 更新。原脚本保存为 `baseline-script.mjs`；补齐被动接收后，在新目录用未修改的旧 JAR 与最终脚本复核，两项误报消失，15 项产品回归仍失败。两份完整旧结果均保留，各一次自有 SIGKILL、一次正常退出。不得把客户端误报计作产品缺陷。

新 Java 21/25 全仓各 1,252、Python 32、边界和语法通过。新增 `protocol_inbox_interactions_smoke.mjs` 在 Java 21 Paper/Folia 各首次通过 46 项：20 次无变更操作观测，含拒读时不活跃格/关闭、拒写时空清理及过期删除；两次翻页读取失败和六次删除/清空读写失败可直接重试。新消息合并、末页收缩、损坏检查点拒绝、失败清空后的崩溃恢复均通过。每端两名非 OP 离线客户端、一次自有 JVM SIGKILL、一次正常退出。

分页用 100/46 条确定性消息，三个固定回执和外部删除/内部损坏均为明确夹具；每次运行另有四条真实命令消息 9001–9004，经生产队列和文件保存。回执只证明保留，不证明新跨服验签/重放。独立审计解码 100 份玩家记录、6,196 个消息实例、288 个回执实例，其中八份内部 magic 故意损坏而外部校验和有效。16 份存档跨 Paper/Folia 字节相同；真实消息分别保留各运行的 tick 和 session UUID。只读拒绝用 chmod，相关比较排除 chmod 自身改变的 ctime，其余无变更操作比较完整文件元数据。

最新构件为 `.work/protocol-inbox-interactions-20261128/java21|java25/plugin.jar`，Java 21 SHA-256 `603480724bb5c26f7b0b9f23eb363f03b7c8cc7e273cf4ad884ac0d64a55273b`，Java 25 `07bec93c64aaed5c03da09a5825f6710920b9936b92e9d5e2779285f5580470b`。JAR 仅上述两类及 holder 不同，holder 改为 `List.of()` 初始空列表。180 份载荷已在 cwd `/` 通过便携审计，17 个记录进程退出，构建与实服均结束，不重跑。复核：`python3 -B docs/evidence/p4/protocol-inbox-interactions-20261128/audit_evidence.py docs/evidence/p4/protocol-inbox-interactions-20261128`；摘要见[收件箱交互证据](evidence/p4/protocol-inbox-interactions-20261128.json)。没有耗时/分配、签名/mTLS、跨服/集群或长测；真实结算关闭，用户暂无外部资源，全部阶段仍未完成。

## 已完成的前一竞技编辑交互批次

工作目录 `.work/arena-editor-interactions-20261128`，基线 `b555c23`。生产源码仅 `ArenaRulesetMenu`：空白/说明/空撤销、当前格式、越界格和同位置出生位走只读路径；不改变草稿的阈值操作保留预览和历史且不写存档。实际变更保存独立候选后更新当前会话。提交审核先比较当前草稿、会话 saved 与玩家独立保存内容；完全相同可直接重试，否则仍须预览保存。保存成功而审核失败明确提示部分成功；最新 ACL 和审核提交的验证继续执行，正式发布仍需签名审核。

旧 Java 21 Paper 两场景分别复现五次无变更文件替换，以及审核目录拒写后保存成功但同按钮重试被预览要求拦截。两次旧版失败正常停服。原脚本保留为 `baseline-script.mjs`；新实服前为阈值无操作检查先把阈值升到上限，并补充从未保存的草稿与发布目录读取失败的拒绝检查。新脚本 `arena_editor_interactions_smoke.mjs` 在 Java 21 Paper/Folia 各首次通过 31 项：44 次视图/无变更点击保持文件元数据和内容；7 次个人存档拒写、2 次本地保存后审核拒写；直接/重复/重启后提交均正确。每端两名非 OP 离线客户端、一次自有 SIGKILL、一次正常退出。队列最终各三份候选，未审批或发布新版本。

Java 21/25 全仓各 1,252、Python 32、边界及语法通过。独立 Python 复核 46 份玩家记录、174 个设计实例及六份待审 envelope，验证内容哈希、预览、历史、地图连通、输入预算、提交者、无签名来源与候选内容。Paper/Folia 对应 16 份玩家存档相同、三份待审设计相同，提交时间不同；每端只有两份自带发布模板，没有新决议。JAR 仅菜单和三个嵌套类不同，嵌套类指令/常量一致。

最新构件在 `.work/arena-editor-interactions-20261128/java21|java25/plugin.jar`，Java 21 SHA-256 `3fcae614b7d4cb2dd5314c00271a62076dc79c99717ced63bb00492055861f8e`，Java 25 `c28621f395a66039b7d153d4cd51c745e68e40a38d30108a9ad7e89d3603b056`。143 份载荷证据已在 cwd `/` 通过便携审计，16 个记录进程退出，构建与实服已结束，不重跑。复核：`python3 -B docs/evidence/p7/arena-editor-interactions-20261128/audit_evidence.py docs/evidence/p7/arena-editor-interactions-20261128`，摘要见[竞技编辑交互证据](evidence/p7/arena-editor-interactions-20261128.json)。没有菜单耗时/分配测量、签名/mTLS、跨服/集群或长测，不转授历史构件结论。真实结算关闭，用户暂无外部验收资源，全部阶段仍未完成。

## 已完成的前一编辑交互批次

工作目录 `.work/editor-interactions-20261128`，基线 `945afa8`。生产源码只改 `BlueprintEditorMenu` 和 `ProgramEditorMenu`：视图选择/提示直接处理；真正变更先在候选 holder 中操作并保存，再公开编辑器与瞬时界面状态。拒写保留蓝图选择和中心、程序输入顺序/删除模式/页码；预览成功提示在持久化之后发送。模板选择仍是持久状态，一元/零输入添加逻辑仍有效。

旧 Java 21 Paper 的蓝图和程序独立场景分别复现拒写后丢失选择/中心与有序输入；此前 4+16 次视图操作均替换内容相同的文件。两次失败流程的服务均正常退出。原脚本保留为 `baseline-script.mjs`；正式复验前纠正 `info()` 对程序检查点中撤销数/参数模板字段的顺序，旧失败先发生于 `deniedClick`，不涉及此解析器。最终脚本另补充蓝图移动、连线、断开、删除及撤销的拒写重试。

Java 21/25 全仓各 1,252、Python 32、模块边界与脚本语法通过。新增 `editor_interactions_smoke.mjs` 在 Java 21 Paper/Folia 各 40 项通过，每端两名非 OP 离线客户端，73 次视图操作字节/inode/mtime/ctime 全同，14 次拒写保留完整视图与原存档，重试只提交一次；参数模板继续持久保存。一次自有 JVM SIGKILL 后，两种预览均可直接保存，程序有序减法仍得到 13；随后正常退出。新构件两端均首次运行通过，没有第二轮实服重跑。

独立 Python 复核 70 份玩家记录、36 份蓝图及 34 份程序检查点，276 个设计文档内容哈希，以及形态预览、程序预览、历史长度和有序依赖。Paper/Folia 对应 27 份存档相同，四份初态与旧构件相同；另外保留最终两名玩家的设计存档并核对隔离。JAR 差异限两个菜单与五个嵌套类，两个 holder 有逻辑改动，其余三个的指令/常量反汇编一致。

最终构件为 `.work/editor-interactions-20261128/java21|java25/plugin.jar`，Java 21 SHA-256 `b4787ae388b63f1dd06d0aad6786c85f5715415ff34ae9ebf6575b4f1573ba10`，Java 25 `9f4bdf7a18027e13b516aca0c479003ee04f4f8c387316831b98ca3e064c4357`。157 份载荷证据已在 cwd `/` 通过便携审计，16 个记录进程退出，所有构建/实服结束，不重启。复核命令：`python3 -B docs/evidence/p11/editor-interactions-20261128/audit_evidence.py docs/evidence/p11/editor-interactions-20261128`；摘要见[编辑交互证据](evidence/p11/editor-interactions-20261128.json)。本轮性能结论只涉及文件替换消除，没有菜单耗时/分配测量、Node 签名套件、跨服/集群或长测，不转授历史结论。真实结算关闭，用户无外部验收资源，总目标继续开放。

## 已完成的前一装配导航批次

工作目录 `.work/assembly-navigation-20261128`，基线 `19b92e4`。生产源码仅 `BlueprintAssemblyMenu`：翻层、空按钮、说明、错误坐标、完成后点击和关闭直接处理视图或提示，省去会话重建、编码及进度写入；到达层边界时不重绘。放置和明确重启使用候选会话，持久化成功后才更新 holder 和下一组件视图，拒写保持当前视图与进度。

旧 Java 21 Paper 的相同流程记录五次内容不变的文件替换，拒写时翻层报错并回到原层，作为原缺陷失败保留。首次调用误指向 `/home/add/StarGenesis/.work/arena-e2e`，依赖在小写源码目录的 `.work/arena-e2e`；该次在服务启动前退出，保留命令和日志，正确参数另行运行。旧构件所用测试脚本原样存为 `baseline-script.mjs`；后续仅增强拒写后的完整视图观测，生产复验使用最终脚本。

Java 21/25 全仓各 1,252、Python 32、模块边界和脚本语法通过，没有新增 Java 测试；新增实服回归 `blueprint_assembly_smoke.mjs` 在 Java 21 Paper/Folia 各通过 22 项。每端两名非 OP 离线客户端，82 次只读/无操作点击的字节、inode、mtime、ctime 全相同；放置与重启各一次拒写后可重试，完整视图保持。每端一次自有 JVM SIGKILL、一次正常退出，恢复只保留已提交进度并定位下一组件；修改已保存蓝图后显式 reset 重绑再完成。

独立审计解码 28 份玩家记录、20 份装配检查点，重算 44 个绑定/保存/编辑设计的内容哈希，核对装配顺序及进度。Paper/Folia 各 12 份相应存档字节一致，四份初态与旧构件相同。文件替换减少已有直接观测；本批没有耗时/分配微基准、Node 签名套件、跨服/集群或长测，不转授前批性能结论。

最终构件在本目录 `java21|java25/plugin.jar`，Java 21 SHA-256 `7961f09b7249ed7ac344c321eb8ee031e4ce1ae5132a305e47355a25bf81d369`，Java 25 `a81e296c8ce25f85ee1c9f9494eb2611ee1925a2d767fbec549d583019ca5e7f`。JAR 只有装配菜单及 holder 嵌套类不同，后者指令/常量反汇编一致。85 份载荷证据已在 cwd `/` 通过便携审计，14 个记录进程退出，构建和实服均结束，不重跑。复核命令：`python3 -B docs/evidence/p2/assembly-navigation-20261128/audit_evidence.py docs/evidence/p2/assembly-navigation-20261128`；摘要见[装配导航证据](evidence/p2/assembly-navigation-20261128.json)。真实结算关闭，外部资源仍缺，总目标未完成。

## 已完成的前一程序执行批次

工作目录 `.work/program-execution-20261128`，基线为 `a1c899b`。生产改动仅 `ProgramExecutionSession`：用已验证索引直接读取数组中间值，去掉逐指令输入流/列表及 ID 查询；当前不可变结果按执行状态变化失效，断点设置、重复读取和重复终态调用复用结果。旧视图保持原命令与跟踪，失败只清空当前待提交命令；会话各自保存中间值与缓存，格式、操作语义和调试状态未变。

新增 `ProgramExecutionSnapshotTest` 五项，旧版四项失败均为新增对象复用契约的断言，不代表原有语义缺陷。定向 42、Java 21/25 各 1,252 全仓、各 85 Node 签名互操作/mTLS、Python 32 和模块边界通过。Node 每条命令明确记录正确的 `SGDESIGN_JAVA` 与 `SGDESIGN_VALIDATOR_JAR`，对应两个构件。`ProgramExecutionProbe` 由旧 JAR 编译和生成 12 份夹具，覆盖全部 25 种操作、64/256 节点链、预算失败、七种算术失败，以及继续/单步/逐节点断点；旧/新双 JDK 的 48 份执行 JSON 完全相同。审计另检查固定期望值及每构件对应的 1,416 份中间结果视图。

既有 `program_debug_smoke.mjs` 原样运行，未带 `--node-edits`：Java 21 Paper/Folia 各 18 项，两名非 OP 离线客户端，每端一次自有 JVM SIGKILL 和一次正常退出。覆盖分页、断点、除零清空命令、拒写保留预览、重试、过期预览和恢复；10 份检查点跨端相同，独立 Python 重算 20 个网格哈希并重放 16 帧。它不是本批新跑节点编辑、真人或物理断电验收。

48 个独立测量 JVM、240 轮，新旧双 JDK 顺序交替；执行预热 8,000 次、五轮各 2,000 次，结果查询预热 50,000 次、五轮各 20,000 次。Java 21 64/256 节点执行 5.27/17.35 → 3.01/7.95 μs、35.22/135.59 → 16.12/58.85 KB；完成后的重复结果查询 648/2,184 → 0 B。Java 25 256 节点执行 15.64 → 7.61 μs、129.42 → 58.78 KB。统计为轮均值中位数，构建、Node、实服完成后测量；共享主机，不含编译、世界创建、菜单、持久化、回放、调度或网络。预热后缓存查询约 8–19 ns 包含循环和 volatile 观测开销，不能外推为整服延迟。

构件位于 `java21|java25/plugin.jar`，Java 21 SHA-256 `70154312ca30f71f92d22add0e182feb9423a4dfbb810b774ab14712e8b031b2`，Java 25 `028d4553e47c3ae65f118c2b1d4698ff081aaf7a160a4d41c63fd6d6de32781c`；旧构件在 `baseline/java21|java25/plugin.jar`。JAR 只改变执行会话及一个 switch 嵌套类，后者指令/常量反汇编一致。237 份载荷证据、两套完整 JUnit 报告与所有原始样本已归档，69 个记录进程均退出。复核：`python3 -B docs/evidence/p3/program-execution-20261128/audit_evidence.py docs/evidence/p3/program-execution-20261128`，已在 cwd `/` 通过。摘要见[执行引擎证据](evidence/p3/program-execution-20261128.json)。所有构建、Node、实服和测量均结束，不重跑；跨服/集群和长测未重跑，真实结算关闭，外部验收仍缺，总目标未完成。

## 已完成的前一编辑器检查点批次

蓝图和竞技规则编辑现按 1 MiB 检查点预算保留最近连续历史，最多 32 步。预览占用的空间也会纳入预算；三个编辑器共用 `EditorCheckpointBudget`，只缓存仍保留的不可变文档长度。候选验证完成后才更新草稿、预览与历史，实际检查点编码仍完整校验。竞技重复设置相同值保留预览及条件顺序。无效物理/地图草稿仍能保存检查点、恢复、修正和撤销，正式保存继续要求有效预览；线格式未改。

新增七项回归，旧版先行六项中四项失败；修复后定向 38、双 JDK 各 1,247 全仓、各 85 Node 签名互操作/mTLS、Python 32 和模块边界通过。旧/新双 JDK 打包探针确认大设计溢出修复，10 份小设计输出跨四构件一致；程序编辑器共用工具重构的 78 份输出与上批参考完全一致。JAR 新增预算类，改动三个编辑器及两个程序嵌套类，后两者指令/常量反汇编一致。

Node 构件归属纠正：该批 `node-checks.py` 误设置 `STARGENESIS_PLUGIN_JAR`，测试实际读取 `SGDESIGN_VALIDATOR_JAR`。两个 Java 运行时各 85 项通过仍有效，但原命令不能证明分别覆盖两个 JAR；默认环境下两次均使用最后的 Java 25 target 构件。旧脚本和日志未改，证据摘要已补充限制。本轮程序执行批次显式固定正确变量；前一程序文档边界批次已使用正确变量，不受影响。

`scripts/editor_checkpoints_smoke.mjs` 在 Java 21 Paper/Folia 各通过 18 项，每端两名非 OP 离线客户端、一次自有 JVM SIGKILL 和一次正常退出；两类大设计各编辑 40 次，覆盖拒写保留原预览、恢复及撤销。30 份玩家记录跨端相同。首轮夹具误写 `arena-saved-v1`，生产正确拒绝未知字段；改为已注册的 `arena-ruleset-saved-v1` 后重跑通过，生产构件未改。原失败测试、脚本及运行记录均归档。独立 Python 审计复核 172 份编辑检查点、30 份玩家记录、3,483 个设计文档实例。

最终构件在 `.work/editor-checkpoints-20261128/java21|java25/plugin.jar`，基线在 `baseline/`；完整证据见 [editor-checkpoints-20261128.json](evidence/p11/editor-checkpoints-20261128.json)。便携复核：`python3 -B docs/evidence/p11/editor-checkpoints-20261128/audit_evidence.py docs/evidence/p11/editor-checkpoints-20261128`。构建、签名互操作、实服均已结束，不重跑；本批没有性能测量、跨服/集群或长测，不转授前批性能结论。真实结算继续关闭，用户暂无外部验收资源，总目标仍未完成。

## 已完成的前一程序文档边界批次

生产改动为 `DesignCodec` 与 `ProgramEditorSession`。封装后检查含内容哈希的最终 UTF-8 大小；程序编辑先验证候选文档与历史预算，成功后才更新草稿、预览和撤销。拒绝后可恢复原检查点或直接保存原预览。字节预算缓存仅保存当前 saved/draft/undo 所引用不可变文档的整数长度；恢复后冷填充，撤销/保存/裁剪后清理，实际编码仍完整验证输出。未更改 JSON 或编辑检查点格式。

新增 `DesignOutputBudgetTest` 七项，旧版六项失败，修复后定向 69、双 JDK 各 1,240 全仓、各 85 Node 签名互操作/mTLS、Python 32 和模块边界全部通过。`ProgramBoundaryProbe` 由旧构件生成近上限和 64/256 节点历史夹具，旧/新双 JDK 的 48 份有效编辑检查点及 96 份程序文档一致。旧版接受 262,145/262,176/262,208 字节结果但不能再次加载，超限编辑会丢失可恢复草稿与预览；新双 JDK 均拒绝并保留原状态。Node CLI 旧版创建三份超限文件，新双 JDK 六次拒绝且不产生文件。独立审计 58 份编辑记录、963 个文档实例，其中八个为明确保留的旧版超限结果。

Java 21 Paper/Folia 沿用 `program_pages_smoke.mjs` 各 21 项，每端两名非 OP 离线客户端、一次自有 JVM SIGKILL 与一次正常退出；四签名包、28 玩家检查点、102 设计哈希和两导出独立核验，相应存档/导出跨端相同。近 256 KiB 极限场景在打包探针及 CLI 执行，实服沿用分页夹具。不是组织身份、真人或物理断电验收。

`.work/program-boundaries-20261128/java21|java25/plugin.jar` 为最终构件；基线在 `baseline/`。24 个独立测量 JVM、120 轮，新旧顺序交替，每个预热 500、五轮各 100。Java 21 64/256 节点连续参数编辑 5.82/19.42 ms → 1.04/1.74 ms，24.17/70.42 MB → 1.55/4.34 MB。共享主机且仅计持续会话内编辑、类型校验和历史预算，加载、检查点编码、磁盘、调度与网络不计时；冷缓存在预热内，不能外推为整个菜单或整服提速。JAR 仅上述两类及五个嵌套类变化，后者指令/常量反汇编相同。

构建、签名、实服和测量均已结束，不重跑；55 个记录进程退出。[100 文件归档](evidence/p3/program-boundaries-20261128.json)（其中 payload 压缩包 247 文件，另含双 JDK 测试报告压缩包）已在 cwd `/` 通过[便携审计](evidence/p3/program-boundaries-20261128-audit.json)。命令：`python3 -B docs/evidence/p3/program-boundaries-20261128/audit_evidence.py docs/evidence/p3/program-boundaries-20261128`。首轮独立审计误认为近上限文档可以保留两条撤销记录；按 1 MiB 预算更正为一条并核对内容，原始失败说明保留。没有重跑集群、传输套件或长测，真实结算继续关闭，外部验收仍缺，总目标保持未完成。

## 已完成的前一共享生态查询批次

修复共享生态状态按钮读取旧视图：通过命令服务读取最新已提交状态并刷新页面，成员撤权和解散后返回当前组列表。命令查询复用已验证不可变快照；创建/步进移除提前重复编码，完整校验仍在存储层执行，内存只在保存成功后更新。生产改动仅 `SharedEcologyCommands`、`SharedEcologyMenu`。

旧构件 Paper 菜单确实在实际步数 2 时返回 1。新增 `SharedEcologyQueryTest` 三项，定向 48、双 JDK 各 1,233 全仓、Python 32 与模块边界通过。已有 `shared_ecology_recovery_smoke.mjs` 增加可选 `--query-refresh`，Java 21 Paper/Folia 各 56 项通过；各约 30 秒拒写（39/36 次失败）、四次自有 JVM SIGKILL、一次正常退出。状态刷新、移除后拒绝与解散后返回列表均实际操作验证，三名非 OP 离线客户端不是真人。

`SharedEcologyQueryProbe` 使用旧构件生成三个体初态与 24 个体/20 步输入；旧/新双 JDK 共 40 份输出检查点、40 份完整快照和八份命令记录相同。独立 Python 重算 60 份组检查点并检查人口、物质与能量守恒。JAR 只有上述两类及两个菜单嵌套类变化，嵌套类指令/常量反汇编完全相同。

`.work/shared-ecology-query-20261128/java21|java25/plugin.jar` 为本批构件，旧构件在 `baseline/`。24 个独立 JVM、120 轮查询测量，旧/新顺序交替，构建与实服完成后执行；各 JVM 预热 30,000、五轮各 10,000。Java 21 三/24 个体状态查询分配 27.34/41.50 KB → 504 B，耗时 10.76/15.14 μs → 0.287/0.292 μs（轮均值中位数）。包含命令身份检查、UUID 解析和回复字符串，不含准入/调度、磁盘初始化、网络、菜单绘制；共享主机诊断不是目标硬件性能验收。

构建、实服、测量全部结束，不重跑。52 个记录进程已退出，681 文件归档已在 cwd `/` 通过便携审计：[证据清单](evidence/p5/shared-ecology-query-20261128.json)、[结果](evidence/p5/shared-ecology-query-20261128-audit.json)。复核命令 `python3 -B docs/evidence/p5/shared-ecology-query-20261128/audit_evidence.py docs/evidence/p5/shared-ecology-query-20261128`。首轮审计误把末次失败请求的 elapsed_seconds 当作整个循环时长，已按脚本最后 600 ms 等待修正，原记录保留。没有重跑可选准入/路径矩阵、跨服、etcd、Node 全套或长测。真实结算继续关闭；用户暂无外部验收资源，总目标未完成。

## 已完成的前一竞技快照批次

生产改动仅 `ArenaMatchWorld` 的当前不可变快照复用。首次查询懒构建，步进成功后替换，关闭时清理；副本共享旧快照但独立推进。每个世界最多保留一个当前快照。线程/关闭检查、恢复哈希验证及房间提交顺序仍执行。没有修改格式、规则、修订号或命令语义，也不把性能改动描述成旧版行为测试失败。

新增 8 项测试，覆盖查询前后复制、独立推进、失败动作、冲突等待、胜利终态、恢复、关闭、跨线程及待定动作/超时候选。定向 36 项、双 JDK 各 1,230 项全仓、Python 32 和模块边界通过。`ArenaSnapshotProbe` 用旧 JAR 生成四席位和 64 席位（八队、512 障碍、16 目标）夹具；旧、新双 JDK 各 20 份输出检查点、12 份快照视图相同。含实服在内，独立 Python 重算 78 份检查点哈希并检查 36 份视图。

Java 21 Paper/Folia 各 43 项现有 `arena_match_recovery_smoke.mjs` 流程通过，每端三次自有 JVM SIGKILL、一次正常退出。保存失败的部分动作、完整回合和重复超时均保留旧状态，恢复后重试只推进一次；四名离线参与客户端和第五名观察客户端不计真人验收。每端六份实服检查点、最终 tick 2/revision 13 与删除结果已独立验证；没有新跑可选准入/路径矩阵、跨服、etcd、Node 全套或长测。

工作目录 `.work/arena-snapshot-20261128`，构件在 `java21|java25/plugin.jar`。JAR 实际有竞技世界及九个嵌套类字节差异；首次清单断言误以为只有外部类变化，已保留该假设失败，九个嵌套类各 JDK 的 `javap -c -p -constants` 输出完全相同。源码只增加快照引用及其生命周期管理。

四/64 席位快照单次分配 6,528/35,200 B → 0 B。64 席位候选复制、单个待定动作和检查点组合 95.06 → 28.16 μs、139.33 → 34.44 KB；超时组合 142.83 → 92.28 μs。48 个独立测量 JVM、240 个原始轮次全部保存；快照预热 30,000、五轮各 10,000，其余预热 1,500、五轮各 500，新旧顺序交替。共享主机、纯内存诊断，不是实服性能验收。

构建、测量、实服均结束，不重跑；68 个记录进程已退出，335 文件归档已在 cwd `/` 通过便携审计：[证据清单](evidence/p8/arena-snapshot-20261128.json)。复核命令 `python3 -B docs/evidence/p8/arena-snapshot-20261128/audit_evidence.py docs/evidence/p8/arena-snapshot-20261128`。真实结算继续关闭，外部验收仍缺，总目标保持未完成。

## 已完成的前一通信队列批次

生产改动仅 `ProtocolMailboxHub`：累加授权超过 64 项时原样拒绝；总容量满时不留下空收件箱，空闲参与者可以退休。批量确认仍先验证全批，随后一次压缩移除；投递直接释放整箱，推进按箱清理过期消息并保留稳定输出顺序。编码、线程归属和拒绝发送消耗预算的语义未改。

新增 7 项回归；旧代码最初 6 项中 2 项失败，后补同箱交替过期/补入场景。定向 19 项、双 JDK 各 1,222 项、Python 32 与模块边界通过。打包旧版直接复现超额授权后不可恢复、满队列拒绝留下空收件箱；新双 JDK 均修复。相同三份旧版输入的新旧 21 份状态和三份完整投递记录一致，独立 Python 校验 66 份队列检查点与 35,136 条投递。

Java 21 Paper/Folia 沿用 `scripts/protocol_chip_menu_smoke.mjs` 各 26 项通过，各一次自有 JVM SIGKILL、两次正常退出。每端 28 份玩家存档独立解码（含两份故意损坏的内部检查点）；25 对芯片状态跨端相同，收件消息按身份、运行标识和载荷独立检查，不要求随机运行标识字节相同。没有新跑代理、集群或 Node 全套。

`.work/protocol-mailbox-20261128/java21|java25/plugin.jar` 为本批构件；相对上一批对应 JAR，只有 `ProtocolMailboxHub.class` 不同。4,096 条消息的整批确认 1.094 → 0.139 ms、混合过期清理 0.434 → 0.144 ms；无过期推进 13.08 → 5.00 μs、3,600 → 896 B，确认分配约增加 0.8 KB。30 个独立测量 JVM（每种操作/输入/构件三个），各预热 1,000 次、五轮各 300 次；恢复不计时，合成恢复队列、共享主机，不是整服验收。

构建、实服与测量已结束，不重跑。52 个记录进程已退出，[证据清单](evidence/p4/protocol-mailbox-20261128.json)已在 cwd `/` 通过便携审计：`python3 -B docs/evidence/p4/protocol-mailbox-20261128/audit_evidence.py docs/evidence/p4/protocol-mailbox-20261128`。真实结算仍关闭，用户暂无外部验收资源，总目标保持未完成。

## 已完成的前一生态编辑边界批次

生产改动为 `EcologyWorld` 与 `EcosystemMenu`：寿命编辑在当前年龄加一处夹断，不生成无法恢复的存活个体；菜单显示年龄/成熟期形成的动态下限。缺失反应目录的终态会话允许安装零库存目录，保留全部人口、栖息地及能量计数，终态推进和普通编辑仍拒绝。上一批记录的两个代码审查候选已复现并修复。

新增 6 项回归；旧代码模拟模块 4 项有 2 个断言失败、1 个错误，Paper 模块未执行，保留原始记录。修复后定向 27 项、双 JDK 各 1,215 项、Python 32、边界及脚本语法通过。`EcologyEditingProbe` 使用相同旧 JAR 生成的输入直接对照：旧版在寿命越界后拒绝检查点、在终态恢复时拒绝目录安装，新双 JDK 均通过；原有有效缩短结果和新双 JDK 的迁移结果逐字节一致。

已有 `scripts/ecology_population_smoke.mjs` 增加可选 `--editing-boundaries`，继续执行前批种群场景，再用明确的私有夹具验证年龄 6/寿命 8 的边界以及无目录的 3,000 步终态。Java 21 Paper/Folia 各 27 项通过，每端两次自有 JVM SIGKILL 和一次正常退出。16 对实服检查点跨端相同；独立 Python 重算 49 份检查点，确认迁移不改变全部人口/能量/物质计数、边界重试不变、下一步正常死亡。夹具是 v4 空目录状态，不宣称本批实服执行了所有旧格式 PDC 导入。

本批工作目录 `.work/ecology-editing-20261128`，最终插件在 `java21|java25/plugin.jar`；旧插件保存在 `baseline/`。构建、实服、独立夹具和审计已结束，不重跑。生产 JAR 只有上述两类和各自嵌套类不同；未新跑性能测量或 Node 全套。可复核归档见[证据清单](evidence/p5/ecology-editing-20261128.json)，真实结算保持关闭，外部阶段验收仍未完成。

106 文件归档已在 cwd `/` 完成便携审计，24 个记录进程均已退出。复核命令：`python3 -B docs/evidence/p5/ecology-editing-20261128/audit_evidence.py docs/evidence/p5/ecology-editing-20261128`。

## 已完成的前一生态人口恢复批次

生产修改为 `EcologyWorld`、`EcologyCheckpointCodec` 和 `EcologySession`：当前格式及 v1–v3 迁移的总个体数包含创始种群，死亡数可超过后续出生数，合法下降/灭绝状态可以保存。人口不匹配、负数/溢出、计数预算、守恒与哈希仍拒绝。个人面板查询复用已验证不可变快照并保留身份检查，步骤与哈希布局不变。

新增 9 项回归，定向首轮 6 项有 4 项在旧代码上复现，修复后定向 25 项通过，随后补充共享组灭绝恢复测试；最终双 JDK 全仓各 1,209 项、Python 32、边界与脚本语法全部通过。新 `scripts/ecology_population_smoke.mjs` 在 Java 21 Paper/Folia 各通过 15 项实际菜单流程：编辑基因导致种群减少，拒写时保持旧状态、重试成功，灭绝后反复推进拒绝，在线自有进程 SIGKILL 后终态保留，随后重置与推进成功。两端各一次 SIGKILL 和一次正常退出。

`.work/ecology-population-20261128/java21|java25/plugin.jar` 为本批构件。基线旧 JAR 在 `baseline/java21.jar|java25.jar`。`EcologyLifecycleProbe` 保存新旧相同的完整 4 快照/3 步骤，并验证新构件的全部 v4 检查点；独立旧格式编码器另生成 v1–v3 的初态、下降和灭绝共 9 份输入，旧版仅接受 3 份初态，新双 JDK 均接受 9 份。Python 独立复核 46 份 v4 哈希/守恒，实服检查点两端字节一致。

快照查询分配从初态 27.4 KB、24 个体 41.0 KB 降至 0 B。原始连续操作诊断存在预热不对等且与实服重叠，保留在 `initial-diagnostic/`；最终 `measurement-isolated.json` 是每操作独立 JVM，含新旧交替顺序、三个 JVM/操作/输入及更长预热，名字不表示主机隔离。恢复/推进分配保持同量级，未声称性能改善。构建、实服、测量和审计都已结束，不重跑；所有原始失败、对照及审核源见[证据清单](evidence/p5/ecology-population-20261128.json)。真实结算关闭，外部验收和已发布原子 API 仍缺，目标保持未完成。

该批留下的年龄编辑和终态目录迁移候选已在上方后续批次验证并修复。

本批 219 文件归档审计已通过，72 个记录进程均已退出。归档脚本首次因字符串引号错误在执行前退出，修正后才创建归档；记录于 `archive-preflight.json`，未重跑构建、实服或测量。便携复核命令：`python3 -B docs/evidence/p5/ecology-population-20261128/audit_archive.py docs/evidence/p5/ecology-population-20261128.json`。

## 已完成的前一网格状态哈希批次

生产修改限于 `GridSimulationWorld`：保留 grid/1 编码顺序与 UUID ASCII 排序，每个世界复用有界字节缓冲区及 SHA-256 实例；静态设置只编码一次，同一步的重复读取复用哈希。每次推进在修改前清除缓存，包含空步和拒绝动作。恢复重新计算，不信任存档所带哈希；公开查询仍检查所属线程和关闭状态。

新增 4 项回归、定向 35 项通过。双 JDK 最终各 1,200 项全仓、Python 32 和边界通过。Java 25 首轮失败来自已有 `SettlementCommandExecutorTest` 在线程池终止后立即断言底层线程死亡；本机 JDK 源码确认线程池先通知终止、随后线程完成退出。两处测试增加有界 join，保留断言，生产执行器未改。`java25-failed` 保存原始 1 次失败及全部报告，`java21-initial` 保存首次通过构件；双 JDK 修正后复验完成，最终 Java 21 插件字节与实服使用的首次构件完全一致。

新增 `scripts/fixtures/GridHashCompatibilityProbe.java` 在 1×1/16×16/64×64、1/16/256 个代理的混合动作场景中，输出全量检查点与事件、终止状态。195 检查点和 192 完整步骤输出在旧版、新 Java 21/25 中逐字节相同，另用独立 Python 重算哈希与资源总量。Java 21 Paper/Folia 各 18 项、10 份存档独立解码及 16 帧重放通过，两端字节一致；各一次自有 JVM SIGKILL 恢复和一次正常退出。

工作目录 `.work/grid-hashing-20261128`，最终构件在 `java21/plugin.jar`、`java25/plugin.jar`。同一 4,096 动作输入的恢复耗时 22.531→9.149 ms、分配 58.57→32.79 MB；三个 JVM、60 次预热、五轮各 40 次，统计为每轮均值中位数。快照/调试对照、JFR 原始记录和初次测试失败均保留在[103 文件归档](evidence/p1/grid-hashing-20261128.json)。首个实服启动预检在构件未冻结时退出，未启动服务；后续使用已完成构件，全部结果经核验。

构建、实服、兼容性、性能测量与归档均完成，29 个记录进程已退出，不重跑旧任务。生产 JAR 只涉及 GridSimulationWorld 及其嵌套类的变化；真实结算继续关闭。专用环境、真人/组织验收及已发布的 StarCore 原子 API 仍缺，目标未完成。

提交前已逐一核对 103 份证据的暂存区字节与清单哈希。JFR 启动诊断原有行尾空格，仅为 `jfr-probe.ndjson` 增加 Git 空白检查例外，原始记录字节保持不变。

## 已完成的前一实验室回放优化批次

生产修改限于 `LaboratorySession`：回放解码已经完成完整重放验证，会话恢复不再执行第二次；旧格式仍恢复验证后再使用不可变快照。查询和调试器不再为了读取快照重建世界。新增 6 项回归覆盖旧存档迁移、哈希/守恒/地形拒绝、有效但不匹配的终态或输入、不可变快照、保存失败重试及 4,096 动作上限。首轮上限测试误用耗尽资源后的 HARVEST，未生成动作；修正为 WAIT，原失败日志保留。

Java 21/25 各 1,196 项 Maven、Java 21 Node/签名互操作 135 项、Python 32 和模块边界通过；Paper/Folia 各 18 项实际调试菜单流程，10 份存档独立解码并重放 16 帧，两端字节一致。各一次自有 JVM SIGKILL 恢复和一次正常退出，记录的 15 个进程均已结束。两份 JAR 相比各自前一工厂账本构件，只有 `LaboratorySession.class` 变化。

工作目录 `.work/laboratory-replay-20261128`，构件在 `java21/plugin.jar` 与 `java25/plugin.jar`，哈希见[75 文件证据](evidence/p3/laboratory-replay-20261128.json)。新夹具 `scripts/fixtures/LaboratoryReplayProbe.java` 在相同输入、三个独立 JVM 下测得 4,096 动作恢复 43.180→22.669 ms，分配 106.92→58.57 MB，快照读取零分配。统计为每轮均值中位数，恢复/调试预热 60 次、五轮各 40 次，快照预热/迭代乘 100；不包含磁盘、网络和调度开销，不计 P11 门。新旧状态哈希、读后重新编码字节保持一致。

构建、Node、实服和基准均已完成，归档 SHA-256、JUnit 原始报告计数、测量中位数及进程退出已复核；无需重跑。外部验收资源仍缺，继续推进有具体依据的本地代码工作，保持真实结算关闭。

## 已完成的前一工厂账本与交付重试批次

后续代码检查修复交付后同 tick 贡献重试被订单终态拒绝的问题：现在回传原账本成功/失败回执，保留参数冲突与新请求拒绝。优化三处整本复制、容量/序号查重、交叉历史校验和哈希排序中的重复字符串转换，存档格式与哈希顺序不变。生产修改限于 `ConservingResourceLedger`、`FactoryWorld`、`FactoryCheckpoint`；新增 10 项测试。

双 JDK 各 1,190 项、Python 32、边界通过。Java 21 Paper/Folia 各 28 项，28 份存档独立解码、16 对重试前后字节一致，两端最终 owner 44 组件/1 矿石/6 聚合物/5 信用，treasury 995 信用，customer 4 组件，1 已交付订单、27 账本尝试、9 生产动作。两端各两次正常退出和一次自有进程终止恢复，全部本轮测试进程退出。

工作目录 `.work/factory-ledger-20261128`，最终 JAR 在 `java21/plugin.jar`、`java25/plugin.jar`，哈希与全部检查见[94 文件证据](evidence/p6/factory-ledger-20261128.json)。原空指针修复构件作为本轮微基准 baseline；初次优化的完整构件/报告/样本保留在 `java21-initial`，未混入最终统计。最终三 JVM 微基准中 64 订单取消耗时 3.708→2.687 ms，单步推进 4.661→3.560 ms，六种操作的新旧结果存档 SHA-256 一致；不含持久化和服务端调度。实服脚本增加 `--contribution-checks true`，与 `--retry-checks true` 同用。不重跑已完成批次，不转授早期 P11 长测到新构件。

## 已完成的前一工厂查询与重试批次

用户确认暂时没有外部验收资源，并要求优先完善代码、优化性能和闭环逻辑。继续在已授权的本地开发范围推进，无需再次询问同样的外部资源。当前修复工位取消后的排产重试空指针、替换任务后的错误时间提示；同 tick 排产/取消重试显示历史结果。状态查询从不可变且已校验的检查点读取，旧版恢复规范化为 v2，写入与共享存储暂停边界保持原有校验。

新增 9 项回归，双 JDK 各 1,180 Maven、Python 32、模块边界通过。Java 21 Paper/Folia 各 24 项，14 份中间检查点和 2 份终态独立解码，8 对重试字节相同；两端各正常停服两次、自有进程终止一次并恢复。所有本轮测试进程已退出。工作目录 `.work/factory-closed-loop-20261128`，两个 JAR 位于其 `java21/plugin.jar`、`java25/plugin.jar`；各 SHA 及构建记录见[74 文件证据](evidence/p6/factory-query-retry-20261128.json)。没有远程推送、发布或新 P11 长测。

同一份 64 订单、256 竞价、516 生产记录、1,096 账本尝试的存档上，Java 21 状态查询每轮均值中位数从 1.643 ms / 5.57 MB 分配降至 0.001711 ms / 3.92 KB；工位查询 0.916 ms / 3.22 MB 降至 0.001346 ms / 2.232 KB。三个 JVM、预热 300 次、五轮各 500 次；共享主机、有限预热，只测会话查询。保留 idle/history 两种输入及 orders 对照。查询夹具 `scripts/fixtures/FactoryQueryProbe.java` 可对新旧 JAR 运行；实服脚本增加 `--retry-checks true`，通过已有接受的 EULA 文件启用，类路径使用平台分隔符。

## 已完成的前一导出存储批次

生产 `bd88108`，原生工具 `6b1e377`。导出数据目录拒绝符号链接，新建目录和复用文件均完成父目录刷盘；保持独占硬链接发布。链接、临时名清理或最终刷盘不确定时，三类导出共同暂停至重启。新增 18 项回归，定向 42 项；双 JDK 各 1,171 Maven、135 Node/签名/mTLS，Python 32。每 JDK 14 个 syscall 场景及恢复，共 28 份规范导出独立复核。保留旧 JAR 在最终刷盘失败后错误接受重试的直接对照，以及符号链接回归在旧源码上的失败。

工作目录 `.work/export-storage-durability-20261127`；构建会话 `79941`、实服 `99242`、原生 `26584/23154` 和回归 `37433` 均已完成。Paper/Folia 蓝图/程序和竞技导出共 100 项通过，四次自有 JVM SIGKILL 和四次正常退出。独立复核 52 份玩家检查点、18 份作者签名包及 10 份审核决议。1,192 文件归档为 `docs/evidence/p10/export-durability-20261127.json`，229 个记录 PID 均退出。cwd `/` 迁移、三种重算哈希篡改和两种 autocrlf 实际 Git 检出审计均通过，见同名 `-audit.json` 和 `-checkout-audit.json`。

首轮便携审计误把包含夹具文件名的 javac 编译命令当成运行命令；保留 `audit-failure01/`，改为精确 main-class 参数匹配，直接重审已有字节。成功迁移工作目录为 `relocation-02/`；不重跑构建、原生、实服、暂存、归档或迁移脚本。

当前 JAR 在本目录 `java21|java25/plugin.jar`；Java 21 SHA `e3c58a28a76a6df31f7ab1b6b1001e9c3d01166169fc53179ab068de7dadd176`，Java 25 SHA `65251890531e68f5e79dbf849632ef41fadd1a89e79408c7dcc8bbd000746ab0`。与结算后台执行 JAR 各仅四个导出存储类条目不同，SDK 未变。持久化、结算后台执行及新导出性能队列均已完成，使用各自冻结 JAR；导出候选定期采样门通过，但默认 GC 峰值仍超限。完整指标与适用范围见下文，尚无正式发布结论。

## 已完成的共享生态批次

源码 `8afbe49`：共享组保存/删除的目录持久化，不确定提交暂停所有共享组，缓存命令和菜单均受保护。双 JDK 各 982 Maven、135 Node/签名/mTLS，Python 32；Linux 各 17 场景、独立解码共 68 份记录与 34 次恢复。Java 21 Paper/Folia 各 76 项，三分钟持续拒写 227/215 次，每端六次启动拒绝、四次自有 JVM SIGKILL；独立解码 20 份实服检查点并复核状态哈希、成员和守恒。

[660 文件归档](evidence/p5/ecology-durability-20261127.json)和[迁移审计](evidence/p5/ecology-durability-20261127-audit.json)已完成，137 个记录 PID 均退出。工作目录 `.work/ecology-storage-durability-20261127`；会话 `44218`、`12666` 已结束，不重跑已通过批次或归档脚本。Java 21 第 17 个原生场景路径比较修正后接续，保留前 16 个通过场景及原失败记录。此前完整交接保存在本归档 `previous/` 中。

```sh
python3 -B docs/evidence/p5/ecology-durability-20261127/portable_audit.py \
  docs/evidence/p5/ecology-durability-20261127.json
```

## 已完成的竞技房间批次

生产 `abba5b1`，原生审计工具修正 `7806ad3`。双 JDK 各 1,020 Maven、135 Node，Python 32；各 17 syscall，独立解码共 68 份记录、34 次恢复。Paper/Folia 本地房间各 68 项、集群各 41 项，共 218 项；独立解码 40 份实服快照、8 个签名包。735 文件归档和 cwd `/` 迁移审计均通过，146 个记录 PID 均退出，两种重算哈希的篡改副本被拒绝。

工作目录 `.work/arena-storage-durability-20261127`；协调器会话 `62929` 已结束，四个 worker 均已通过独立审计。不要重启批次或归档脚本。初始定向测试夹具和 Java 25 syscall 审计失败及接续均保留；Java 21 结果仍绑定修正前脚本。证据见 `docs/evidence/p8/room-durability-20261127.json` 及其 `-audit.json`。

## 已完成的信任存储批次

生产 `e3d64b1`，原生工具 `09bf31e`。作者与审核人注册表共用目录持久化实现，各自独立暂停；轮换/撤销不确定时，所有查询和新授权停用至重启，已有签名决议的历史恢复契约保留。新增 48 项回归，定向 110；双 JDK 各 1,068 Maven、135 Node；Python 32。各 JDK 两类信任各 14 syscall，共 56 场景，独立解码 112 份公钥记录和 56 次恢复。Paper/Folia 各 63 项，八份公钥快照、八个审核签名、六个设计签名独立复核。

工作目录 `.work/trust-storage-durability-20261127`；会话 `50588` 实服协调器已结束，构建/原生/Node 也全部退出。924 文件证据在 `docs/evidence/p10/trust-durability-20261127.json`，189 个记录 PID 均退出，cwd `/` 迁移审计和三种篡改负例通过。不要重跑批次或归档脚本。首轮测试用了不存在的归档 API、归档扫描误判源码 PEM 头字符串，均保留记录；归档 `.key` 是公钥，没有私钥。

## 已完成的发布、审核与签名归档批次

生产 `70c823f`，工具 `f84bc56`。发布、审核队列和签名归档分别暂停；批准按决议、发布、待审清理依次刷目录。新增 32 项回归，定向 182；双 JDK 各 1,100 Maven、135 Node，Python 32。各 JDK 26 syscall，共 492 记录、170 次签名验证、52 恢复。Paper/Folia 审核各 140 项、归档各 36 项，共 352 项、十次正常生命周期；独立核验八个审核签名和十四份设计签名副本。

工作目录 `.work/design-storage-durability-20261127`；实服协调器 `65286` 和全部 worker、构建、原生检查已结束。1,424 文件归档为 `docs/evidence/p7/design-durability-20261127.json`，182 个记录 PID 均退出；cwd `/` 迁移和三种重算哈希篡改检验通过，结果见同名 `-audit.json`。不要重跑已通过批次、`stage_runtime.py`、`archive_completed.py` 或 `relocate_audit.py`。

保留首轮 Paper 的 86 项通过和旧列表标题超时、原生解码器误把拒绝理由当 Base64、便携审计器误用旧中文队列文案。脚本已修正，前两类独立审计只重审既有字节；Paper 新一轮使用同一构件通过。审计器修正保留原检查强度。

## 已完成的结算存储批次

生产 `517c602` 为 saga 和恢复决议共用提交保护，命令共享存储实例；决议和目录持久化先于游标。不确定 move 或最终目录刷盘使两种存储共同暂停到重启，所有查询及新的 provider 调用受保护。新增 32 项回归、定向 80；双 JDK 各 1,132 Maven、135 Node，Python 32。每 JDK 32 syscall，独立解码共 406 saga、186 决议、176 合成回执及 64 恢复。Paper/Folia 各 31 项、共八次正常生命周期；独立复核 16 最终 saga、18 决议，两个服务端最终状态相同。

工作目录 `.work/settlement-storage-durability-20261127`；构建 `51201`、原生 Java 21 `38580`（失败后 `3679` 接续）、Java 25 `51272`、Node `87448/27572`、实服协调器 `43302` 均结束。1,906 文件归档在 `docs/evidence/p9/settlement-durability-20261127.json`，211 个记录 PID 均退出。cwd `/` 迁移和三种篡改负例通过，结果见同名 `-audit.json`。不要重跑已通过批次、归档、暂存或迁移脚本。

首个原生启动早于冻结 JAR，未创建场景。Java 21 正式原生运行完成 11 项后，工具误比较随机决议 UUID；保留原脚本和结果，改为验证准确目录与规范 UUID，再复用已完成场景和已成功注入的命令接续。实服证据暂存最初缺父目录，修正 `mkdir(parents=True)` 后直接处理已完成数据。

## 已完成的结算后台执行批次

生产 `41534b0`，实服记录工具 `5adde94`。四类结算日志命令共享单请求后台执行器；provider 回调保持全局线程，提交准入同步复核权限、服务身份与生命周期。已准入提交可在停服时完成决议/游标顺序；未准入请求取消，迟到观察不能写入。超时或未退出的 worker/callback 不再误报干净停服。存储格式和 SDK 不变。

21 项新并发测试、定向 68 项；双 JDK 各 1,153 Maven、135 Node，Python 32。Paper/Folia 各 34 项、八次正常生命周期；独立核验 16 saga、18 决议及每端 87 个全局 provider 回调。761 文件归档在 `docs/evidence/p9/settlement-async-20261127.json`，83 个记录 PID 退出；cwd `/` 迁移与三种篡改负例通过，同名 `-audit.json` 已记录。工作目录 `.work/settlement-command-async-20261127`；构建 `35158`、实服 `35450`、Node `55774/24365` 均已完成。不要重跑构建、实服、归档、暂存或迁移脚本。

该批构件位于该目录 `java21|java25/plugin.jar`；Java 21 SHA `f25f9c4799b4ca2d055b8936f6b10592bc8db217b0e5ac969567e2b7cc9a68c0`，Java 25 SHA `5c3dd38439a84a3b5ee08c4f5c3b6af309ca170ba249d0d5e4718ce9dc9b6e9e`。SDK SHA 未变，29 个类与各自插件一致。

原始诊断工作目录 `.work/durable-storage-latency-20261127` 已结束；会话 `66400/50909` 无需重启。随新证据归档全部 2,475 样本和 8,930 个持久化夹具文件（压缩保存），其中 8,925 份决议逐条独立解码。最大记录页查询 P50 335.33 ms、P95 631.01 ms，绑定旧 `35b7d4…` 构件，不能当作新构件性能。

Java 25 实服补充工作目录 `.work/settlement-async-java25-20261127` 已结束，会话 `94805` 退出。同一 `5c3dd384…` 冻结构件在 Paper/Folia 各通过 34 项，八次正常生命周期；独立复核 16 saga、18 决议、每端 87 个全局回调，最终 saga 与 Java 21 归档一致。75 文件归档和 cwd `/` 迁移及三种篡改负例均通过，11 个记录 PID 退出，见 `docs/evidence/p9/settlement-async-java25-20261127.json` 及同名 `-audit.json`。没有重建构件、重复 Java 21 批次或增加性能结论，不重跑实服、暂存和归档。

最大审核日志实服诊断 `.work/settlement-journal-load-20261127` 已结束。工具为 `scripts/settlement_journal_load.py`，绑定该 Java 21 `f25f9c47…` 插件；每端 4,096 条、38,529 字节记录，五次完整扫描，每端 20,480 次 `openat` 均属于 `StarGenesis-settlement-storage`。四次非预热扫描期间状态命令回复，并发结算查询拒绝，所有记录字节不变。带追踪扫描 644–1,547 ms、状态回复 14–42 ms，不计性能门。

初始会话 `34672` 在一次成功预热后因 JDK 21 输出十进制 nid 而解析失败，正常停服；保留 `paper/`、原 `plan.json`、`sequence.json` 和初始脚本。修正只接受十六进制的工具假设后，会话 `12966` 在新 `paper-02/` 和 `folia/` 完成，计划/状态为 `plan-02.json`、`sequence-02.json`。14 个记录 PID 均退出。356 文件归档 `docs/evidence/p9/settlement-journal-load-20261127.json` 及同名 `-audit.json` 已完成，会话 `72577` 退出；cwd `/` 迁移和改线程、伪造响应时间、校验和合法但身份错误的记录三种负例被拒绝。不重跑实服或归档。

归档之后只修正工具与当前文档对夹具大小的表述：38,529 字节使用最大转移计划，但审核人/扩展/版本元数据为固定样例，因此不是所有合法记录的绝对最大值。归档保留实际运行时的脚本哈希和原始字节；执行逻辑未变。

## 已完成的旧构件整合回归

绑定 `517c602` 的 Java 21 插件 `35b7d40222afbdc1b651bbd97e84dcaac0f5e1c00e077282b0a55364a5402512` 和 Java 25 插件 `175c84f31d6c71bee281459c3ab6451cc410f526eb586c5160cf255b3d6906f6`。后台执行改动之后的构件不能继承其通过结果。

22 组、1,428 项检查全部通过：双 JDK etcd，Paper/Folia 个人恢复、协议、工厂、集群、房间、生态、SDK、审核和签名归档。独立复核 50 份个人检查点、22 对跨服务端字节相同记录、8 份 etcd 快照、260 份代理状态及 56 个本机 HMAC 验签包。归档不含 HMAC 密钥，便携审计复核结构、哈希和保留的本机验签记录，不声称再次独立验签。

19:20:52 UTC 完成 [1,240 文件归档](evidence/p11/durable-candidate-regression-20261127.json)和[迁移审计](evidence/p11/durable-candidate-regression-20261127-audit.json)，167 个记录 PID 均退出。cwd `/` 迁移通过；虚增 etcd 检查、替换校验和合法的旧个人检查点、将多数派 GUARD 拒绝改为成功三个重算哈希负例均被拒绝。353 份原生产/测试/POM 输入固定于 `517c602`。

工作目录 `.work/durable-candidate-regression-20261127`。原执行会话 `28493/79365/85014`、剩余审计 `63937`、归档 `54925` 均已完成，`pending-reviews.json`、`finalization.json` 为通过。不要重启实服、暂存、归档或迁移脚本。只读便携复核入口为归档目录内的 `portable_audit.py`，参数为同名清单 JSON。

## 已完成的结算持久化构件性能批次

`.work/durable-candidate-benchmarks-20261127` 绑定 `517c602` 的 Java 21 `35b7d402…` 构件，不能转授后台执行或导出构件。四组各 1,800 秒于 **20:52:57 UTC** 完成，各 119 常规/30 堆样本、四离线客户端、720 次推进、72,000 tick 和 3,600 次状态查询；全部正常停服，无 full GC。

Paper/Folia 默认定期采样门通过，堆峰值 466.24/470.36 MiB；GC 峰值 485/484 MiB，补充堆检查均失败。reserve20 两端定期门与补充堆检查通过，堆峰值 428.35/431.83 MiB、GC 峰值 434/438 MiB。四组 TPS P50 均为 20；Paper 调优组采样 tick P95 的 P95 为 8.1 ms，Folia 调优组采样区域平均 MSPT 的 P95 为 0.26 ms，不混用指标定义。

**20:53:00 UTC** 完成 [74 文件归档](evidence/p11/durable-candidate-benchmarks-20261127.json)和[迁移审计](evidence/p11/durable-candidate-benchmarks-20261127-audit.json)，清单 SHA `da1f1e9f568262c96cfbb689cc2d8c7a9033611442e2affac5b85d8f685405d6`。独立验证四份最终工厂状态和四份名册，同端默认/调优字节一致；四种状态篡改及两种重算外层哈希归档篡改被拒绝。PNG/SVG 已核对，默认超限观测、共享主机重叠记录及原始数据均保留。

原会话 `32192` / 协调器 `3388545`、四 worker、四 JVM 全部退出；归档会话 `67076` / PID `3445276` 也已退出，`finalization.json` 为 `completed/passed`。不重跑测量、归档、绘图或迁移脚本。只读入口为归档目录 `portable_archive_audit.py`，参数为同名清单 JSON。

## 已完成的结算后台执行构件性能队列

`.work/async-candidate-benchmarks-20261127` 冻结 `41534b0` 的 Java 21 `f25f9c47…` 插件、原性能工具及独立审计器。原队列在前批归档完成后于 20:53:08 UTC 自动接续；随后会话 `69780` 返回 143。原队列 `3452813`、序列 `3563182`、worker `3563183` 和 JVM `3563209` 均确认退出，15 秒/一个常规样本的快照及服务端后续日志原样保存在 `interruption-01/`，不能作为完成结果。

**20:54:59 UTC** 用相同冻结脚本和 JAR 恢复未完成队列，队列 PID **`3564697`**、序列 PID **`3564699`** 均已退出，`queue.json` 为 `completed/passed`，表示测量流程和归档审计完成，不表示四组数值门均通过。Paper 默认组于 **21:25:10 UTC** 完成 1,800 秒并正常停服，worker `3564700`、JVM `3564730` 已退出。119 常规/30 堆样本，堆峰值 **482.263671875 MiB** 超过 480 MiB，定期门失败；GC 峰值 **485 MiB**，补充堆检查失败。其余门通过：TPS P50 20、采样 tick P95 的 P95 7.8 ms、RSS 峰值 1,028.60546875 MiB，无 full GC。`paper-default.json` 和 `paper-default-audit.json` 的结果/GC 哈希及完整负载核对一致，最终工厂 72,000 tick、四人名册、1,000 虚拟信用和 224 物质质量独立解码通过。

Folia 默认组于 **21:55:22 UTC** 完成 1,800 秒并正常停服，worker `3588037`、JVM `3588063` 已退出。119 常规/30 堆样本，堆峰值 **480.1640625 MiB** 超过 480 MiB，定期门失败；GC 峰值 **484 MiB**，补充堆检查失败。其余门通过：TPS P50 20、采样区域平均 MSPT 的 P95 为 0.26 ms、RSS 峰值 990.59375 MiB，无 full GC。`folia-default.json` 与 `folia-default-audit.json` 的结果/GC 哈希、完整负载及最终工厂/名册独立解码均一致。

Paper reserve20 于 **22:25:33 UTC** 完成 1,800 秒并正常退出，worker `3611568`、JVM `3611594` 均退出。119 常规/30 堆样本，定期门和补充堆检查均通过；堆峰值 **417.4599609375 MiB**、GC 峰值 **434 MiB**，TPS P50 20、采样 tick P95 的 P95 8.4 ms、RSS 峰值 1,036.6796875 MiB，无 full GC。`paper-reserve20.json` 与 `paper-reserve20-audit.json` 的结果/GC 哈希及完整负载核对一致；最终工厂/名册独立解码通过，且与 Paper 默认组字节相同。

Folia reserve20 于 **22:55:45 UTC** 完成 1,800 秒，119 常规/30 堆样本，完整负载与正常退出均通过；worker **`3634824`**、JVM **`3634854`** 已退出。堆峰值 **427.7763671875 MiB**、GC 峰值 **434 MiB**，定期门和补充堆检查均通过；TPS P50 为 20、采样区域平均 MSPT 的 P95 为 0.24 ms、RSS 峰值 985.72265625 MiB，无 full GC。两端默认/调优最终工厂和名册字节一致。

**22:55:45 UTC** 自动完成 [69 文件归档](evidence/p11/async-candidate-benchmarks-20261127.json)及[迁移审计](evidence/p11/async-candidate-benchmarks-20261127-audit.json)，清单 SHA `eafdf8a47b9169c7daeb38a90e94746a3d468463564bdc130c79cb911e4f71c6`。四份最终工厂状态和四份名册通过独立解码，四种状态篡改及两种重算外层哈希归档篡改被拒绝；PNG 已检查，SVG 和两个默认堆门失败原样保留。九个测量 PID 及队列 PID 均退出。日志为 `resume-01-worker.log` 和各脚本同名 `*-worker.log`；不重跑序列、归档、绘图或迁移脚本，不再轮询旧工具会话。只读入口为归档内 `portable_archive_audit.py`，参数为同名清单 JSON。此批是空闲工厂负载，不包含最大结算日志或真实 provider 负载。

## 已完成的最新导出构件性能队列

`.work/export-candidate-benchmarks-20261127` 冻结 `bd88108` 的 Java 21 `e3c58a28…` 插件。原会话 `26520` 返回 143，原 PID `3526303` 已退出，原队列尚未开始任何测量；原 `queue.json` 保存在 `interruption-01/`。11 月 27 日 20:54:59 UTC 以未改动的冻结脚本恢复，队列 PID **`3564698`** 已退出，`queue.json` 为 `completed/passed`，日志为 `resume-01-worker.log`。不再轮询旧工具会话或重启队列。

上一异步结算队列全部测量、归档、审计和进程退出后，本队列于 **11 月 27 日 22:55:49 UTC** 自动启动，并于 **11 月 28 日 00:56:34 UTC** 完成四组各 1,800 秒。各 119 常规/30 堆样本、四客户端、720 次推进及 72,000 tick；Folia 默认组 3,596 次状态查询，其余各 3,600 次，均满足冻结审计器的至少 3,500 次门槛。四组定期采样门通过，正常停服且无 full GC。

| 组 | 完成时间 UTC | 堆样本峰值 MiB | GC 峰值 MiB | TPS P50 | tick 指标 P95 ms | RSS 峰值 MiB | 补充堆检查 |
|---|---|---:|---:|---:|---:|---:|---|
| Paper 默认 | 11-27 23:26:00 | 467.6748046875 | 485 | 20 | 7.3 | 1013.76953125 | 失败 |
| Folia 默认 | 11-27 23:56:11 | 474.9326171875 | 484 | 20 | 0.22 | 1003.58984375 | 失败 |
| Paper reserve20 | 11-28 00:26:22 | 432.9453125 | 434 | 20 | 8.0 | 1019.61328125 | 通过 |
| Folia reserve20 | 11-28 00:56:34 | 429.6748046875 | 437 | 20 | 0.30 | 959.98828125 | 通过 |

Paper 为采样 tick P95 的 P95，Folia 为采样区域平均 MSPT 的 P95，指标定义不同。序列协调器 **`3658587`**，workers **`3658588/3681518/3704557/3727324`**，JVMs **`3658618/3681548/3704583/3727350`** 及队列 PID 均确认退出。

`verify_inputs.py` 已通过，只读核对冻结 JAR、工具、源构件的 1,171 项 Maven/28 原生/100 实服结果，以及完整归档、迁移和 Git 检出审计。协调器在每一阶段、序列在每组之前重新核对输入，不从当前 `target/` 取构件。[23 文件准备归档](evidence/p11/export-candidate-benchmarks-20261127-plan.json)保留脚本、冻结哈希、423 个生产类清单、预检和排队观察；不含二进制或任何性能通过声明。

**11 月 28 日 00:56:35 UTC** 自动完成 [71 文件归档](evidence/p11/export-candidate-benchmarks-20261127.json)和[迁移审计](evidence/p11/export-candidate-benchmarks-20261127-audit.json)，清单 SHA `30585673f8d3608b23946077143525a08a0de355f32629ed10930f9461481135`。四份工厂状态及四份名册独立复核，同端默认/调优字节相同；四种状态篡改和两种重算哈希归档篡改被拒绝。PNG 已检查，SVG、原始采样及默认 GC 超限均保留。只读入口为归档内 `portable_archive_audit.py`，参数为同名清单 JSON；不重跑测量、归档、绘图或迁移脚本。四客户端空闲工厂负载不测导出写入延迟或所有系统并发，不能代表目标硬件/真人验收，也不转授不同哈希的发布包。

两队列中断原因未确认；[47 文件中断与恢复记录](evidence/p11/benchmark-queue-interruption-20261127-2053.json)保留原状态、日志、输入哈希、启动器及恢复后的进程观察。工作目录 `.work/benchmark-queue-interruption-20261127-2053`；`launch.json` 已存在，禁止重跑一次性启动器。归档预检曾两次因恢复采样不足 60 秒退出，原脚本/失败记录保留；之后仅重读既有数据完成归档，没有为此重启测量。两队列的 `overlap/interruption-01.json` 均引用该清单。已完成的持久化四组未重复。

## 已完成的前一结算源码发布演练

`.work/async-release-rehearsal-20261127` 从 `bf985d1` 的两个隔离副本构建本地 `4.0.0`，仅替换六份 POM 的版本；生产源码仍为 `41534b0`，主工作区和性能候选不变。双 JDK 各 1,153 Maven、135 Node/签名/mTLS、32 Python 和 23 etcd 检查通过，421 个生产类逐字节匹配对应冻结候选；八份 etcd 快照独立解码并跨 JDK 核对。14 件资产通过发布资产门，XML/JSON SBOM 各含 61 组件。

实际 `java21/dist` 的六类设计签名/验签及审核篡改拒绝已完成，共 18 条命令，结果为 `distribution-exercise.json`；会话 `26481` 已退出，不重复运行 `exercise_distribution.py`。

19:46:44 UTC 完成首次归档及迁移审计；随后完成下述 Git 换行修正，当前为 [818 文件归档](evidence/p11/async-release-rehearsal-20261127.json)及[迁移审计](evidence/p11/async-release-rehearsal-20261127-audit.json)。128 个记录 PID 均退出，构建协调器 `3464051` 与归档会话 `37041` / PID `3479966` 已结束；状态为 `state.json`、`finalization.json`。cwd `/` 迁移通过；伪造生产类匹配、将多数派拒绝改为成功、修改设计签名三个重算哈希副本均被拒绝。首次准备与启动的工具修正保留在相邻 `async-release-rehearsal-20261127-preparation01/failure.json`、`state-launch01.json` 和 `launch-correction.json`。不重跑构建、分发工具验证、暂存或归档。

提交后的真实 Git 检出发现归档源码 `.gitattributes` 将 `mvnw.cmd` 转为 CRLF；只保护 `.cmd` 后，`core.autocrlf=true` 又暴露七份无固定换行文本。原文件字节和失败记录保留，源码属性改存 `source/recorded-gitattributes.txt`，根属性对整个 `docs/evidence/**` 禁用文本转换。更新清单及便携审计的精确路径映射，两种 autocrlf 的完整 [Git 检出审计](evidence/p11/async-release-rehearsal-20261127-checkout-audit.json)与迁移/三种篡改复核通过。仅重审证据，没有重跑构建或实服；Windows 行尾转换在 Linux 上模拟，不计 Windows 程序运行验收。

本地发布演练 Java 21 插件 SHA 为 `338c06b2583aefa502863fdd8d18f21aaa6733b5ca5bb53c62f87c848eb932ee`，Java 25 为 `fb7fb8af16e565658d92187d578913f07647d2ab18deec1579bbbf33ea0d9a9b`；原 SDK、冻结候选与演练 SDK/插件不得混用哈希结论。JAR 保留在本目录各 JDK 的 `target/` 和 Java 21 `dist/`，证据归档保留哈希/类清单而不含二进制或测试私钥。未创建远端 tag、Release、上传或来源证明，主版本仍为 `4.0.0-SNAPSHOT`。

## 已完成的最新源码候选打包

`.work/export-release-candidate-20261127` 从 `37a8c39` 的两个隔离副本打包本地 `4.0.0`，生产源码为 `bd88108`；仅修改六份 POM 版本。会话 `1365` 已结束。每个 JDK 用 `clean package -DskipTests`，未重复全仓测试；独立核对各 423 个生产类与对应已测试导出快照相同，各 29 个 SDK 类与插件相同。测试引用 `docs/evidence/p10/export-durability-20261127.json`，不能把既有 1,171 项标作本批新运行。

实际 `java21/dist` 的 14 件资产和 61 组件 XML/JSON SBOM 通过发布资产门。会话 `99641` 的 18 条实际分发 CLI 命令通过，独立复核六类设计签名和一个审核签名。537 文件证据在 `docs/evidence/p11/export-release-candidate-20261127.json`，29 个记录 coordinator/command PID 均退出；cwd `/` 迁移、伪造类匹配/测试执行/设计签名三种负例及两种 autocrlf 检出均通过，见同名 `-audit.json`、`-checkout-audit.json`。

Java 21 成品插件 SHA `89d43807e989ad4d96d68f93fda7481c93217c80afe44285f7e9522b94fa2592`、SDK `0b209eaec6b793a474c463a3ef7d2bc1b380b3d69cc9ddd4a6c032c3b5d36bff`；Java 25 插件 SHA `f22ea1d7f727ea71072417b63d824bf447fd955a9a9f271fb586ea0e77493005`、SDK `118982518d92af234be2ae4822cf4ee3e5d013e93fe7dd02dfd9478a2406a115`。完整 Java 21 分发包在上述工作目录 `java21/dist/`；Java 25 在各模块 `target/`。证据不含二进制或私钥。

提交前保留 `precommit-whitespace.log` 和 `precommit-review/`：`git archive` 提取的 Windows wrapper 已带 CRLF，根属性只调整该类证据的空白诊断，未改写原字节；另移除审计脚本结尾多余空行。最终迁移目录 `relocation-final/`，检出日志 `checkout-audit-final.log`。不重跑打包、CLI、归档或迁移。此批不执行完整远端工作流、组织 mTLS、etcd 或性能测试，没有 tag/Release/上传；主版本和三条性能队列仍原样。

## 本机环境与约束

- 源码目录小写 `/home/add/stargenesis`；原有运行缓存大写 `/home/add/StarGenesis/.work`。
- JDK 21：`/usr/lib/jvm/java-21-openjdk-amd64`；JDK 25：`/opt/java/zulu25`。
- Paper `paper-1.21.11-132.jar`、Folia `folia-1.21.11-14.jar` 在原有缓存 `server-artifacts/`；运行库为 `workshop-final-console-paper` / `workshop-final-console-folia`，已接受 EULA。
- Velocity `.work/server-artifacts/velocity-3.5.1-615.jar`；Mineflayer `.work/arena-e2e`；etcd `.work/etcd-tools-validated/etcd` 3.7.4；`strace` 6.8。
- 最新插件在 `.work/relay-monotonic-20261129/java21|java25/plugin.jar`，SHA 见本页顶部；历史构件保留在各自工作目录，不能混用结论。
- 使用 `sh mvnw`；wrapper 无执行位。SDK 模块为 `stargenesis-integrations`。`.work/`、`target/`、运行配置与密钥不随 Git 迁移。
- 仅操作本任务创建的进程与测试目录，不结束无关服务，不在共享主机做整机断电。离线客户端不是真人，SIGKILL 不是物理断电。

## 后续工作与开放门槛

本地存储持久化系列、结算后台执行、导出存储修复、旧构件整合回归，以及持久化/后台结算/导出构件各四组长测归档已完成。当前没有待观察的性能队列，不因旧文档或观测中断重启它们。最新导出构件的共享主机定期门通过，默认 GC 超限保留；目标硬件及全部堆观测门仍待验收。更早的 `f1fc750` 候选四组 1,800 秒长测已经结束，Paper 默认堆门失败，勿重复或转授后来构件。

P9 仍缺固定已发布的双国家、同权威域原子转移 API 与生产 adapter；最近上游只读复核为 **2026-11-29 08:07:22 UTC**（`docs/evidence/p9/upstream-release-recheck-20261129-0807.json`），main `f769e62799e769a18fe51305b545869a17f80cd1`，releases 为空。保持 `integrations.allow-real-settlement: false`，不得用独立 consume/grant 拼接原子转移。真人、真实组织身份/密钥恢复、独立第三方发布者、完整反作弊、机器级故障与正式发布仍开放，不能凭自动化结果签署。

2026-11-28 用户明确回复“暂时没有外部验收资源”。该回复针对专用测试环境、至少四名真实玩家、组织签名负责人及已发布的 StarCore 原子转移 API。继续沿用这一事实，待资源或依赖发生变化后执行 [验收操作表](ACCEPTANCE_RUNBOOK.md)；不要重复询问同一资源问题或新建无缺陷依据的测量批次。当前目标未完成；全部旧性能队列已归档，后续代码改进和本地验证见本页顶部。

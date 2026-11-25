# StarGenesis 开发交接 · 2026-11-25

当前版本为 **4.0.0-SNAPSHOT**，代码同步目标为 `addxiaoyi/StarGenesis` 的 `main`。P0 基础验收已通过；P1–P8 已有主要实现及不同程度的自动化验证；P9、P10、P11 仍有生产接入或阶段验收缺口。当前没有正式稳定版发布。

本轮新增八类个人原子存档，Paper/Folia 各通过 59 项迁移和进程崩溃检查；跨服存储故障重试与崩溃去重各 21 项通过。Java 21/25 各 401 项、Node 39 项通过，证据见 [个人状态摘要](evidence/player-state/summary-20261125.json) 与 [存储说明](PLAYER_STATE_STORAGE.md)。已实服验证的 Java 21 构件 SHA-256 为 `648f3c46925a2a5606ed7c89b1dba38676892ee6f3a1be22391c32b385750427`，是该组实服证据对应的历史构件；同源 Java 25 构件只做了全仓验证。

P10 又补齐了离线作者加密密钥、封装/签名/验证工具及 Node/Java/OpenSSL 互操作。该批 Java 21/25 `clean verify` 各 404 项，Node 46 项及每个 JDK 各 10 项互操作测试通过；该批 target 为 Java 21 构件 `529042eb08fa11befbaa580cc606cdfea3502be221950ed1913357fa78fac84d`。证据见 [offline-tools-20261125.json](evidence/p10/offline-tools-20261125.json)。该构件不继承前述精确 JAR 的实服或性能验收声明。P6 已在该构件上补齐两处提交边界验证：Paper/Folia 各 22 项通过，含账本写入失败、账本已提交但回执失败、进程崩溃和重放去重，详见 [commit-boundaries-20261125.json](evidence/p6/commit-boundaries-20261125.json)。

P8 在同一 Java 21 构件上各通过 43 项检查，覆盖非 OP 五客户端权限、保存失败回滚、三次进程崩溃、连续超时写入失败和删除重试。证据见 [commit-recovery-20261125.json](evidence/p8/commit-recovery-20261125.json)。

P8 跨服房间命令与 `arena-room/2` 已完成本机验证：该批 Java 21/25 全仓各 410 项、Node 46 项、每 JDK 各 10 项互操作测试通过；Paper/Folia 代理各 26 项、v2 本机故障恢复各 43 项通过，P6 共用发件箱回归 22 项通过。该批 target 为 Java 21 构件 `f678534100992763d0e29dd1af04a6f4c2aaec1233f1358e754b4751a5cf440d`。详细证据及失败记录见 [peer-relay-20261125.json](evidence/p8/peer-relay-20261125.json)。仅本机验证、未推送发布；这些结果不构成新构件性能验收。

P5 已补当前步数校验和目录访问失败处理：Java 21/25 各 414 项、Node 46 项通过；Paper/Folia 非 OP 三客户端各 50 项提交失败、旧菜单、权限及四次进程崩溃检查通过。最新 Java 21 构件为 `79b6418712a451baebb3b768915fb8686056b1918cbe96b38d5589e8363959f2`，见 [commit-recovery-20261125.json](evidence/p5/commit-recovery-20261125.json)。旧 `share step <group-id>` 命令须增加已观察到的当前步数；存档格式不变。已启动该构件的共享主机 P11 串行长测，结果完成前不算性能通过。

审核签名工具现支持加密 PKCS#8 密钥、独立 `SGREVIEW_KEY_PASSPHRASE` 和受限私钥读取；自动化验证删除工作密钥后从加密备份恢复同一指纹/签名，最新 Node 49 项通过。证据见 [reviewer-encrypted-20261125.json](evidence/p10/reviewer-encrypted-20261125.json)。插件 Java 构件未变，组织密钥托管与真人恢复演练仍待做。

此前已补齐 P7 已签名批准的 Paper/Folia 实服成功恢复，各 19 项检查通过。P11 本机共享主机 30 分钟结果为：Paper 默认配置通过；Folia 默认堆门失败，显式 G1 reserve 20% 加 GC 日志的复测通过，原失败证据保留。用户确认仅使用当前主机，隔离长测保留待办。换设备后先阅读本文和 [PHASE_STATUS.md](PHASE_STATUS.md)，再接着完成下列优先事项。本文于 2026-11-25 更新。

## 阶段进度

| 阶段 | 已实现与已验证 | 剩余工作 |
|---|---|---|
| P0 基础 | 五模块、设计格式、API、配置权限与上游源码审计；基础实服启停通过 | 本阶段基础验收已通过 |
| P1 实验室 | 确定性网格、动作、检查点、回放、玩家 Inventory | 真人流程、长时负载与机器断电验收 |
| P2 蓝图 | 编辑、连接、预算、撤销、权限、私有虚拟装配与进度保存 | 真人操作体验、长时负载与机器断电验收 |
| P3 程序 | 25 个 typed IR 操作、编译、有界解释器、编辑菜单、跟踪和实验室运行 | 真人可用性与实服玩家验收 |
| P4 通信 | 协议芯片、同服消息、HMAC peer relay、持久 outbox 与去重；Paper/Folia 代理流程各 12 项通过 | 真人多玩家、长期故障与机器断电验收 |
| P5 生态 | 8×8 空间生态、物质/能量守恒、复合反应、v4 迁移、共享组；100,000 步恢复测试、当前步数防重及两端各 50 项保存故障/崩溃检查通过 | 真人协作、共享组长期故障与机器断电验收 |
| P6 工厂 | 四人名册、订单竞价交付、生产工位、唯一账本、远程成员命令；72,000 tick 恢复与两端代理各 22 项提交边界故障检查通过 | 真人四人体验、断电及更长时间故障验证 |
| P7 竞技规则 | schema-2 地图、胜利条件、预算、ACL、不可变发布、Ed25519 审核、历史查询、显式恢复；Paper/Folia 已签名批准恢复各 19 项通过 | 真人审核、内容策略与身份核验 |
| P8 多人竞技 | 固定规则版本、UUID 席位、锁步回合、超时、只读观战、v2 原子检查点、受信 peer 命令；Paper/Folia 各 26 项代理检查及各 43 项输入权限/提交/超时/崩溃检查通过 | 真人体验、完整反作弊、网络级协调与房间复制、长时间故障测试 |
| P9 结算 | 有界 saga、分步幂等键、逆序补偿、UNKNOWN 复核、持久日志；nation-resource bridge 合同测试 | 稳定上游依赖、生产 adapter、授权、人工恢复与实服故障验收；真实结算关闭 |
| P10 交换与扩展 | Ed25519 `.sgdesign`、作者信任表、签名归档、按精确版本和 JAR 哈希授权的扩展 SDK | 组织密钥服务、第三方发布者及真人验收；离线加密作者密钥和 Node/Java/OpenSSL 互操作已实现；扩展默认关闭 |
| P11 工程与发布 | Java 21/25 构建、性能采样脚本、CI、SBOM 与发布流程；Paper 默认与 Folia 显式调参各通过本机 30 分钟门 | 隔离主机与目标硬件验收、Folia 默认堆门、正式发布及真人留存数据 |

阶段中的“离线客户端”指自动化 Minecraft 客户端，不等同于真人验收；模拟 provider 测试不等同于真实经济适配器。

## 最近完成的代码

- 个人状态从平台 PDC 保存周期迁移到独立文件；设计与编辑草稿同次提交。写入失败恢复界面会话，腐损文件不静默回退旧 PDC。
- 跨服协议存储错误不发送拒收 ACK，保留源端 outbox 重试；消息与去重回执原子提交，清空后崩溃重放保持去重。
- 新增 Paper/Folia 旧插件升级、写入故障及 SIGKILL 实服脚本，保留两次测试脚本自身的失败记录；修正文档中行为图编辑尚未实现的过时说明。

- 审核签名绑定候选 SHA-256、reviewer UUID、结果和准确拒绝理由；决议保留公钥、指纹和签名。新决议必须有受信 Ed25519 签名；旧 v1/v2 决议保留原审核者恢复路径。
- `/genesis arena decisions [page]` 每页读取 20 条决议；`decision <sha256>` 展示签名及 `PUBLISHED`、`APPROVED_AWAITING_PUBLICATION`、`NOT_PUBLISHED` 状态。查询本身不执行恢复。
- `/genesis arena recover <sha256> <reviewer-uuid> <original-signature>` 可由授权玩家或控制台调用，只重放已有的签名批准。恢复前复核候选来源、当前编辑 ACL、版本和依赖；写入失败保留候选，成功重试不重复发布。
- 修复 240 字中文拒绝理由写入后无法重读，决议读写上限统一为 2 KiB；Java/Node 拒绝非法 Unicode，并共用多语言签名向量。Node `verify` 模式要求预先核对的公钥指纹。
- `server_smoke.py` 增加审核查询和恢复拒绝路径检查，并修复 Windows 下 263 字符发布文件路径造成的误报。

关键实现：`ArenaReviewQueue`、`ArenaReviewCommands`、`ArenaReviewRecoveryCommands`、`PublishedDesignStore`、`StarGenesisPlugin`；签名工具为 `scripts/arena_review_sign.mjs`。命令和信任语义见 [ARENA_RULESETS.md](ARENA_RULESETS.md) 与 [DESIGN_EXCHANGE.md](DESIGN_EXCHANGE.md)。

## 上次交接的验证结果

| 验证 | 结果 | 范围 |
|---|---|---|
| Java 21 `clean verify` | 392 项，0 失败/错误/跳过 | 全仓测试与插件打包 |
| Java 25 `clean verify` | 392 项，0 失败/错误/跳过 | 全仓测试与插件打包，类文件目标 Java 21 |
| 审核/发布定向测试 | 39 项通过 | 成功恢复、重复恢复、撤销信任、权限/依赖/来源复核、非法恢复拒绝、写入失败重试 |
| Node 脚本测试 | 36 项通过 | benchmark、代理 helper、审核签名工具 |
| Paper 1.21.11-132 | 31 项控制台检查通过 | 插件生命周期、查询、恢复用法、拒绝新建批准 |
| Folia 1.21.11-14 | 31 项控制台检查通过 | 同上 |

上次交接的摘要与构件哈希：[review-recovery-20261125.json](evidence/p7/review-recovery-20261125.json)。换设备可读取的原始日志与哈希索引见 [handoff-log-index-20261125.json](evidence/p7/handoff-log-index-20261125.json)。此前阶段证据保留在 `docs/evidence/`；失败记录也保留。

此前 Linux 环境 Java 21/25 全仓验证各 392 项通过，Node 回归为 39 项。当时构建的插件 SHA-256（Java 25 构建、Java 21 目标）：`488a187473743e2ea07524d770ad05158ba1ee8696dd2cc73f040b710c822e7f`；Paper/Folia P7 实服恢复使用此同一构件。JAR 位于本机 `stargenesis-paper/target/`，新设备应重新构建；它不是已发布的稳定版本。

## 本次 P11 长测结果

Paper 共享主机 30 分钟长测已经完成并通过：负载开始于 `2026-11-25T08:41:37.994Z`，测量时长 1,800 秒，服务端退出码 0；119 组常规指标、30 组堆指标满足覆盖门。TPS P50 为 20，tick P95 为 1.3 ms，RSS 峰值 1,041.3 MiB，堆峰值 469.7 MiB。证据已归档到 `docs/evidence/p11/linux-shared-long-20261125/`。

Folia 默认配置的 30 分钟长测也已完成，119 组常规指标与 30 组堆指标齐全，正常退出码 0；仅 heap 峰值 483.8 MiB 超过 480 MiB 门槛，其余门通过。两端默认结果与日志均在 `docs/evidence/p11/linux-shared-long-20261125/`，不能把 Folia 默认运行记为通过。

Folia 显式 G1 reserve 20% 加 GC 日志的复测已完成并通过：测量时长 1,800 秒，TPS P50 20、最高利用率区域 MSPT 采样 P95 0.39 ms、RSS 峰值 957.7 MiB、heap 峰值 432.1 MiB；119 组常规样本和 30 组堆样本，正常退出码 0。四客户端完成 3,600 次状态查询、720 次持久化推进及 72,000 tick，退出事件仅为测试结束。完整证据、实际 JVM 参数、GC 日志和独立复算见 [linux-shared-g1-reserve20-20261125.json](evidence/p11/linux-shared-g1-reserve20-20261125.json)。新的 `--g1-reserve-percent`、`--gc-log` 仅影响显式调参运行，默认参数、512 MiB 堆上限、原负载和验收阈值不变。

三次历史长测进程均已退出。这些数据对应旧构件，不证明新增个人文件 IO 的性能。测试主机为 Ryzen 9 9950X、32 逻辑处理器、约 91.9 GiB RAM 的共享 Linux 主机；`ActiveProcessorCount=4` 不是四核资源限额，不能据此声称已验证四核/8 GiB 目标机器。Paper 与 Folia 的 tick 指标来源也不同。负载范围、可复核命令与堆曲线见 [P11_BENCHMARKS.md](P11_BENCHMARKS.md)。

本轮代码已在本地提交：`162049d` 为 P7 实服恢复与 Linux 进程监测，`5827955` 为显式 G1/GC 日志参数。本轮没有推送 GitHub，也没有新的远端 CI 通过声明；推送前应核对 `git status` 与提交记录。

## 新设备继续开发

安装 Git、JDK 21（另用 JDK 25 验证矩阵）、Python 3.12、Node 22。设置 `JAVA_HOME` 并把 Java 加入 PATH。Maven Wrapper 会下载固定 Maven 3.9.11；纯 Java/Node 单元测试不需要 Minecraft 服务器或 Mineflayer。

```sh
git clone https://github.com/addxiaoyi/StarGenesis.git
cd StarGenesis
git switch main
git pull --ff-only
python scripts/check_boundaries.py
sh mvnw -B -ntp clean verify
node --test scripts/server_benchmark.test.mjs scripts/protocol_proxy_smoke_helpers.test.mjs scripts/arena_review_sign.test.mjs
```

Windows 将 Maven 命令改成 `mvnw.cmd -B -ntp clean verify`。上次 Windows 主机内存紧张时使用以下参数完成两套 JDK 的验证：

```powershell
$env:MAVEN_OPTS='-Xmx384m -XX:MaxMetaspaceSize=192m -XX:ActiveProcessorCount=2'
.\mvnw.cmd -T1 '-DargLine=-Xmx192m -XX:ActiveProcessorCount=2' clean verify
```

插件产物为 `stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar`。安装 shaded JAR；`original-*` 和各库模块 JAR 不作为独立插件安装。

`.work/`、本机 JDK、服务器 JAR/世界、代理、Mineflayer 依赖、私钥、运行时信任文件和 `target/` 不通过 Git 迁移。需要实服测试时按 README 与各 engine 文档重新准备隔离目录；只在已接受 EULA 的前提下启服。自动客户端脚本使用 `.work/arena-e2e` 中的 Mineflayer，benchmark 另支持客户端模块目录参数。旧证据中的绝对路径属于原 Windows 主机，不能直接当作新设备路径使用。

## 下一步优先事项

当前总目标仍为完成各阶段，不能把本轮存储改动当作 P1–P11 全部完成。P6 两处提交边界故障和 P8 本机提交/超时/进程崩溃检查已完成；P8 受信 peer 命令与 revision 防重已实现；P5 本机持续写入故障与崩溃检查已完成，继续推进更长周期耐久性、P8 网络级协调与进一步输入安全、P10 组织密钥与外部发布者验证；离线工具已完成。P9 生产适配依赖仍未固定，真实结算保持关闭。

1. P7 实服成功恢复已完成：Paper/Folia 各 19 项检查、每端三次正常启停通过。真实审核命令先持久化签名批准，POSIX 目录权限故障阻止发布；重启后控制台恢复验证原决议字节不变、候选清理、唯一发布、两次重启幂等，并覆盖错误 reviewer/签名、ACL 撤销、缺失依赖及写入失败重试。复现方法与边界见 [P7_RECOVERY_ACCEPTANCE.md](P7_RECOVERY_ACCEPTANCE.md)，证据见 [signed-recovery-runtime-20261125.json](evidence/p7/signed-recovery-runtime-20261125.json)。这是离线客户端和正常重启验收，真人与断电验收仍待做。
2. 用户已确认本轮仅使用当前 Linux 共享主机；上述三次 30 分钟结果已归档，隔离性能验收保留待办。后续具备环境时，在无其他 Java 工作负载的目标硬件分别运行 P11 30 分钟门；保留默认配置与显式调参配置的区别，继续调查 Folia 默认堆峰值超限。两端都要满足 TPS P50≥19、tick P95≤50 ms、可用内存≥1,024 MiB、RSS≤1,536 MiB、heap≤480 MiB、五类指标样本覆盖率≥80%；不能用共享主机结果、短测或失败记录代替隔离验收。见 [P11_BENCHMARKS.md](P11_BENCHMARKS.md)。
3. 按 P1–P8 的缺口补真人多人可用性和异常保存流程；若继续 P9，先固定已发布上游 API，再实现生产 adapter 与授权/处置流程。此前 StarCore nation-resource 候选 API 不是稳定依赖，不应直接接入生产。

继续保持 `integrations.allow-real-settlement: false`；模拟资源不兑付真实物品或货币。保留历史 codec/决议读取兼容、固定版本/哈希依赖、原子保存与去重记录。每次有行为变更时完成相应测试与正式 verify，再更新阶段证据。

可在新设备直接交给 Codex：

> 继续 StarGenesis 代码开发。先读 docs/DEVELOPMENT_HANDOFF.md、docs/PHASE_STATUS.md 和 docs/PRODUCT_CONTRACT.md，确认 Git 状态。P7 已签名批准的 Paper/Folia 实服恢复各 19 项通过。P11 三次本机 30 分钟长测已结束：Paper 默认通过，Folia 默认 heap 483.8 MiB 超限，Folia 显式 G1 reserve 20% 加 GC 日志复测通过；失败证据保留。用户当前仅使用本机，隔离验收保留待办。按阶段缺口推进真人体验、持久化与故障验收，不要把离线客户端或共享主机结果当作完整阶段验收。真实结算保持关闭。

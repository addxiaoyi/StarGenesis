# StarGenesis 开发交接 · 2026-11-27

总目标仍为“继续开发完所有阶段”。当前版本 **4.0.0-SNAPSHOT**，分支 `main`，仓库 `addxiaoyi/StarGenesis`。当前结论、构件哈希和证据统一见 [阶段状态](PHASE_STATUS.md)。旧的逐批交接原文保存在 [开发历史](DEVELOPMENT_HISTORY_20261127.md)，其中“正在运行”“下一步”和并行分工属于当时状态。

## 本轮自有任务均已结束

四组候选性能测试已于 **2026-11-27 16:18:34 UTC** 全部完成，协调进程、四个 worker 和四个服务器共九个进程均退出，原执行会话 `51551` 已结束。

工作目录 `.work/candidate-benchmarks-20261127` 与 `sequence.json` 保留原运行状态，不再有待接续的进程。四组各 1,800 秒，均有 119 常规/30 堆样本、四客户端 720 次推进/72,000 tick/3,600 次查询，原始结果与独立数值审计一致。

Paper 默认周期堆门失败（482.25 MiB）；Folia 默认周期门通过（468.01 MiB），两端默认 GC 舍入峰值均为 484 MiB。Paper/Folia reserve20 均通过，周期堆峰值分别 430.27/427.87 MiB，GC 峰值 433/436 MiB。两种配置分别保留，默认的失败和 GC 超限观测不被调参结果覆盖。

[77 文件归档](evidence/p11/candidate-benchmarks-20261127.json)包含原始日志/数值、配置、堆曲线、最终工厂/名册及便携审计。独立检查最终状态哈希、72,000 tick、四人身份及未改变的初始余额，同端默认/调参存档字节相同，四种篡改拒绝。负载为没有订单/转账/工位任务的空闲工厂；不代表全部系统同时运行。详见 [P11 基准说明](P11_BENCHMARKS.md)。

不要重新运行 `run_sequence.py` 或已执行的 `archive_completed.py`，不要修改冻结工具/JAR。只读复核入口：

```sh
python3 docs/evidence/p11/candidate-benchmarks-20261127/portable_archive_audit.py \
  docs/evidence/p11/candidate-benchmarks-20261127.json
```

## 当前源码与本机构件

生产源码冻结于 `f1fc7503c8119aa78b242f1235992cc958e5b242`；后续自动化、CI 和证据提交不改变候选 Java 行为。最近已完成的本地提交：

| 提交 | 内容 |
|---|---|
| `e945236` | Java 25 当前候选的 Paper/Folia 控制台启停与正常恢复 |
| `2ec3b24` | 分离当前状态与完整历史，补充剩余验收操作表 |
| `16364df` | 当前候选 120 轮 etcd 接管耐久与独立状态/轨迹复核 |
| `5a36c68` | 发布资产一致性检查及八项回归 |
| `0b409d5` | 两套 JDK 的真实非 SNAPSHOT 发布构建与分发工具演练 |
| `d26886d` | CI 从 POM 解析插件/SDK/校验器路径 |
| `2c7bd6b` | 当前候选生态、只读结算和 SDK 实服复核 |
| `c47f5d4` | 当前候选协议、工厂和竞技的真实代理矩阵 |
| `aad7183` | 当前候选个人迁移/恢复与双 JDK etcd 故障矩阵 |

| 项目 | 本机路径 |
|---|---|
| 工作区 | `/home/add/stargenesis` |
| Java 21 / 25 候选插件 | `.work/design-library-20261127/java21.jar`、`java25.jar` |
| 主工作区插件 | `stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar`，匹配冻结 Java 21 候选 |
| Java 21 SDK | `.work/candidate-services-20261127/sdk-java21.jar`；模块是 `stargenesis-integrations` |
| Java 21 / 25 | `/usr/lib/jvm/java-21-openjdk-amd64/bin/java`、`/opt/java/zulu25/bin/java` |
| Paper / Folia | `/home/add/StarGenesis/.work/server-artifacts/paper-1.21.11-132.jar`、`folia-1.21.11-14.jar` |
| 运行库缓存 | `/home/add/StarGenesis/.work/workshop-final-console-paper`、`workshop-final-console-folia` |
| Mineflayer | `.work/arena-e2e` |
| etcd 3.7.4 | `.work/etcd-tools-validated/etcd`，SHA-256 `6fcf4a133e477a2340c59a287461b4988f0ed5c7559ff4750a8695ac41ae5a2a` |
| actionlint 1.7.7 | `.work/project-artifacts-20261127/bin/actionlint` |

路径大小写有意区分：源码在小写 `stargenesis`，已有服务端缓存位于大写 `StarGenesis`。`.work/`、`target/`、依赖缓存、私钥、证书及运行时配置不随 Git 迁移。

## 已完成批次不要重启

个人恢复、代理、服务、120 轮耐久、发布演练、成品门和 Java 25 控制台启停均已经结束，原执行会话也已结束。阶段状态表链接到各自清单，生产构件未重建。不要因为历史文件保留“运行中”文字而再启动这些批次。

Java 25 实服补测：Paper/Folia 各首次建厂和正常重启，四次各 31 项检查标志通过，四份工厂存档与独立编码的初始状态完全相同，11 个记录进程退出。纯控制台范围不替代 Java 21 的完整离线玩家矩阵。首轮协调器在运行成功后因空命令行覆盖记录而停止；原记录保留，修正后从重启步骤继续，首个 PID 的原命令行无法恢复。见 [34 文件归档](evidence/p11/candidate-java25-runtime-20261127.json)，其 `portable_audit.py` 接收同名清单作只读复核；本机工作目录 `.work/candidate-java25-runtime-20261127` 已完成。

连续耐久：单次 2,470.9 秒，120 轮、241 份检查点，19 个自有进程退出。独立审计验证设计/状态哈希和全部动作、拒绝、轮询顺序，三种篡改副本被拒绝。12 次崩溃只覆盖逻辑 `hub_b` 的不同 JVM；没有独立 HTTP 捕获。它验证存储探针，不替代 Minecraft 玩家流程或整机断电。

发布演练：独立副本从 `d26886d` 读取 436 个已提交文件，仅把六份 POM 版本改为临时 4.0.0。各 JDK 的 393 个生产类匹配对应候选，版本元数据和 JAR 哈希不同。全部测试、14 成品、61 组件 SBOM 与分发后签名工具通过；54 个记录进程退出。主工作区未升版，无标签、推送、远端 CI、来源证明或发布。Windows wrapper 换行的准备失败和独立审计修正已保留。

两个大归档已在临时路径且工作目录为 `/` 时成功复核，不依赖原运行目录：

```sh
python3 docs/evidence/p8/candidate-endurance-20261127/portable_audit.py \
  docs/evidence/p8/candidate-endurance-20261127.json
python3 docs/evidence/p11/release-rehearsal-20261127/portable_audit.py \
  docs/evidence/p11/release-rehearsal-20261127.json
```

这些是只读复核入口；归档中的 `archive_completed.py` 依赖首次创建条件，不作为复核入口。没有新改动或疑点时，不重复运行已通过的整批验证。

## 后续工作

1. 按 [剩余验收操作表](ACCEPTANCE_RUNBOOK.md)组织真实玩家任务并记录原始观察；有缺陷再修复和做对应回归。仅在当前 Linux 共享主机继续已授权工作，不结束无关 JVM，不把 `ActiveProcessorCount=4` 当作四核资源隔离。
2. P11 当前共享主机队列已完成，不需要重复运行。默认堆门、真实目标硬件和隔离性能仍待验收；保留默认失败和周期采样/GC 峰值的差别，调参通过不覆盖默认配置结果。
3. P9 等待可固定的已发布原子转移契约与生产 provider。最近上游只读复核在 2026-11-27 15:58:07 UTC，见 [原始记录](evidence/p11/candidate-benchmarks-20261127/upstream-release-recheck.json)。已审计的单国家 consume/grant 不能替代双国家、域绑定的原子转移。生产 adapter、业务授权、真实处置和经济故障验收仍未完成。
4. 组织身份/密钥保管、第三方发布者、完整反作弊、机器级故障、隔离目标硬件和正式发布均保留开放状态；本地自动化不能替这些参与者或环境签署验收。

持续保持 `integrations.allow-real-settlement: false`。保留历史 codec/决议兼容、原子保存、去重记录及失败证据；不把模拟资产兑付为真实物品或货币。新的生产行为改动须有相关回归与正式 verify，并重新界定哪些实服/性能证据适用于新构件。

## 新设备构建与验证

环境为 JDK 21（另以 JDK 25 验证）、Node 22、Python 3.12；Maven Wrapper 使用项目固定版本。先同步仓库并检查工作区，再在需要重新构建时执行：

```sh
python3 scripts/check_boundaries.py
python3 -m unittest discover -s scripts -p 'test_*.py' -v
sh mvnw -B -ntp clean verify
node --test scripts/server_benchmark.test.mjs scripts/protocol_proxy_smoke_helpers.test.mjs \
  scripts/arena_review_sign.test.mjs scripts/design_exchange.test.mjs \
  scripts/design_exchange_interop.test.mjs scripts/organization_signer.test.mjs
python3 scripts/project_artifacts.py
```

签名/组织服务检查使用打包的生产校验器；切换 JDK/产物时设置 `SGDESIGN_JAVA` 和 `SGDESIGN_VALIDATOR_JAR`。构件路径由最后一条命令从 POM 读取。Windows 使用 `mvnw.cmd`。安装 shaded 插件，不安装 `original-*` 或单独库模块 JAR。

实服复现须另行准备 Paper/Folia、Velocity、Mineflayer、已接受 EULA 的运行库、隔离测试目录和配置。当前共享主机结果不能移植成新设备性能结论。CI 的固定 etcd 下载及实际故障命令见 [工作流](../.github/workflows/verify.yml)；发布版本、SBOM、成品检查和来源证明要求见 [RELEASING.md](RELEASING.md)。

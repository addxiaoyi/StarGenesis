# StarGenesis 开发交接 · 2026-11-27

接续中的共享生态批次位于 `.work/ecology-storage-durability-20261127`：双 JDK 各 982 项 Maven 已通过，原生故障各 17 场景及独立解码各 34 份记录已完成；Paper/Folia 实服队列会话 `44218` 正在执行，每端含 180 秒持续拒写，勿重复启动。Java 25 Node 会话 `12666` 尚待最终收尾。生态生产提交见当前 Git 历史；下文仍为已经归档的工厂批次。生态日志、构件、恢复脚本和未完成结果均保留，最终验收未完成前不记通过。

总目标仍为“继续开发完所有阶段”。当前版本 **4.0.0-SNAPSHOT**，分支 `main`，仓库 `addxiaoyi/StarGenesis`。P0 基础验收通过；**全部阶段尚未完成**，当前结论与剩余门槛见 [阶段状态](PHASE_STATUS.md)。此前完整交接保留在 [本批归档](evidence/p6/factory-durability-20261127/previous/DEVELOPMENT_HANDOFF.md)，更早记录在 [开发历史](DEVELOPMENT_HISTORY_20261127.md)。历史“运行中”记录不代表当前状态。

## 当前生产改动已完成

生产源码 **`88468e6`** 为 P6 目标工厂补齐 POSIX 目录持久化。账本、名册、回执和事务日志共用 `FactoryStorage`；成功提交要求临时文件刷盘、原子替换、目标目录刷盘全部完成。父目录先落盘再创建子目录。事务严格保持日志、PENDING 回执、账本、DONE 回执、删除日志的顺序，每一步提交后才继续。

提交前路径、权限、临时文件或目录故障可重试，明确不支持原子移动时不降级。移动/删除结果不确定或变更后目录刷盘失败时，共同暂停四种存储：本地命令、名册菜单、缓存回执及后续事务均被阻止，保留可见记录；远程不发送终止响应，源端继续保留原请求。管理员修复并重启后先核对原状态。格式、预算、请求身份、SDK 和真实结算开关未变。详细步骤见 [工厂存储](FACTORY_ENGINE.md#工厂存储暂停与恢复)。

本轮验证全部结束：

- Java 21/25 各 **955** 项 Maven、**135** 项 Node/签名/mTLS；Python **32** 项。新增 **32** 项工厂测试；Java 21 定向为 Paper 模块 **115** 项及依赖模拟模块 **12** 项。
- 每 JDK **20** 个真实 Linux syscall 场景；独立解码共 **238** 份记录，复核提交顺序、状态哈希、质量/信用守恒及 **40** 次重启。单元测试另覆盖操作已生效后抛异常。
- Java 21 Paper/Folia 工厂代理各 **77** 项，共 **154** 项；真实双后端、Velocity 和自动离线客户端，包含准入、路径/权限故障、未完成事务、自有目标 JVM SIGKILL 与重复请求。
- 独立解码 **118** 份快照和 **24** 个原包，用本机测试密钥验签；两端最终工厂状态相同。密钥不归档，便携审计复核包身份/哈希及落盘状态。
- [984 文件归档](evidence/p6/factory-durability-20261127.json)保留日志、轨迹、记录、源码和便携审计；**141** 个记录 PID 均已退出。迁移后在 cwd `/` 通过审计；虚增场景、删除最终刷盘和替换旧有效账本的重算哈希副本均拒绝。

第一次定向调用 `./mvnw` 因文件不可执行退出，改用 `sh mvnw` 后通过。Paper 的独立审计首次因未使用的集群模块导入缺少依赖而停止；将该导入改为延迟加载后审计原有结果，失败日志保留。所有构建、原生故障场景和服务端回归均首轮通过，没有重跑已通过批次。

工作目录 `.work/factory-storage-durability-20261127`。定向会话 `85503`，构建 `69579`/`8598`，原生故障 `1413`/`3853`，Node `95083`/`11355`，代理协调器 `30326` 均已结束；不要重新运行这些批次或 `archive_completed.py`。只读入口：

```sh
python3 -B docs/evidence/p6/factory-durability-20261127/portable_audit.py \
  docs/evidence/p6/factory-durability-20261127.json
```

此批不包含 Minecraft 内直接注入不确定 fsync、物理断电、非 POSIX 目录持久性、当前性能或 Java 25 实服。共享生态、竞技房间、发布/信任目录和其他存储仍须逐族评估，不能扩大工厂的保证。源端 outbox 与目标工厂各有独立暂停状态。

## 构件与本机环境

| 项目 | 路径 / SHA-256 |
|---|---|
| 当前 Java 21 插件 | `.work/factory-storage-durability-20261127/java21/plugin.jar`；`807ed99692088efc586c3a008cc94b4843c7a39038cd57b24c4ae8d606baddf7` |
| 当前 Java 25 插件 | `.work/factory-storage-durability-20261127/java25/plugin.jar`；`442eb033c7d914971dc0bdc4558af0dfcec83ab6a95d0b6811a9f4d928b40991` |
| 主工作区 target 插件 | `stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar`，匹配当前 Java 25 构建 |
| 当前 Java 21 SDK | `.work/factory-storage-durability-20261127/java21/sdk.jar`；`de9dcb58d2f62f5f86a0f26a89751007c69844f7ae8388bd5c2e3ebe67475f35` |
| 当前 Java 25 SDK | `.work/factory-storage-durability-20261127/java25/sdk.jar`；`bb3bbe6504c2aa2c15255fbf43e0f73d67365a987f3ef83a1b70a8250e096f90` |
| Java 21 / 25 | `/usr/lib/jvm/java-21-openjdk-amd64/bin/java`、`/opt/java/zulu25/bin/java` |
| Paper / Folia | `/home/add/StarGenesis/.work/server-artifacts/paper-1.21.11-132.jar`、`folia-1.21.11-14.jar` |
| 服务端运行库缓存 | `/home/add/StarGenesis/.work/workshop-final-console-paper`、`workshop-final-console-folia` |
| Velocity | `.work/server-artifacts/velocity-3.5.1-615.jar` |
| Mineflayer / strace | `.work/arena-e2e`；`/usr/bin/strace` 6.8 |
| etcd | `.work/etcd-tools-validated/etcd`，3.7.4；SHA-256 `6fcf4a133e477a2340c59a287461b4988f0ed5c7559ff4750a8695ac41ae5a2a` |
| actionlint | `.work/project-artifacts-20261127/bin/actionlint` |

源码目录为小写 `/home/add/stargenesis`，原有服务端缓存为大写 `/home/add/StarGenesis`。SDK 模块是 `stargenesis-integrations`。`.work/`、`target/`、依赖缓存、私钥、证书和运行配置不随 Git 迁移。

两套新 JAR 各有 **401** 个项目生产类，另有 1,073 个重定位依赖类。相对各自 `f17a7f4` 构件新增四个工厂内部类型、13 个已有类变化，其余 384 个项目类及所有重定位依赖类字节相同；SDK 与各自前一 JDK 构建相同。该比较不把旧实服或性能结果自动转授新构件。

## 前一构件的已完成证据

`f17a7f4` 的[源端 outbox 证据](evidence/p4/relay-durability-20261127.json)已完成双 JDK 各 923 Maven、135 Node、30 syscall 场景和 Java 21 六组完整代理矩阵共 390 项；1,036 文件、240 个记录 PID 已退出，工作目录 `.work/relay-outbox-durability-20261127`。旧构件 JAR 仍在其 `java21`/`java25` 目录，该批勿重启。

`9af3dd3` 的[个人状态证据](evidence/player-state/durability-20261127.json)含双 JDK 各 881 Maven、135 Node、8 syscall 和 Paper/Folia 八域恢复各 59 项；242 文件、62 个记录 PID 已退出。本轮没有重做其完整个人迁移场景。

`f1fc750` 及更早的设计目录、个人恢复、真实代理、生态/结算/SDK、120 轮 etcd 耐久、非 SNAPSHOT 发布演练、Java 25 实服启停和四组 1,800 秒长测均已结束，清单见 [阶段状态](PHASE_STATUS.md)。长测 Paper 默认堆峰值 **482.25 MiB**，未通过原 480 MiB 门；reserve20 通过不覆盖默认失败。负载为空闲工厂，不能代表新同步刷盘开销或隔离目标硬件。正式 tag、远端 CI、来源证明与正式发布均未执行。

## 后续工作

1. 继续补齐共享生态存储、竞技房间与发布/信任目录的持久化边界。先识别缓存、授权和多记录提交之间的恢复关系，再加入目录刷盘和不确定提交暂停，避免旧状态覆盖已经可见的新记录。工厂四种目标存储及三类源端 outbox 的本轮加固已完成，不重复启动其验证批次。
2. 按 [验收操作表](ACCEPTANCE_RUNBOOK.md)推进真人任务、真实组织身份/密钥恢复和独立发布者，记录原话、时间和实际构件哈希。自动离线客户端不计真人。
3. 个人、outbox 和工厂仍在拥有线程同步 I/O；新增刷盘的延迟、默认堆门和隔离目标硬件尚未解决。仅使用当前授权的共享 Linux 主机，不结束无关进程，不把 `ActiveProcessorCount=4` 当作隔离四核。
4. P9 仍缺可固定的已发布双国家/权威域绑定原子转移 API 和生产 adapter。最近只读复核为 2026-11-27 15:58:07 UTC，main `f769e62799e769a18fe51305b545869a17f80cd1`、releases 为空；单国家 consume/grant 不能拼成原子转移。
5. 完整反作弊、长期多人/集群故障、机器级故障及正式发布仍开放。当前没有本轮任务留在后台；达到参与者和环境条件后才能签署外部验收。

持续保持 `integrations.allow-real-settlement: false`。后续生产行为改动需相关回归和整仓 verify，并重新说明旧实服、性能及发布证据适用的构件范围。

## 新设备验证

需要 JDK 21（另测 25）、Node 22、Python 3.12。按需构建时执行：

```sh
python3 scripts/check_boundaries.py
python3 -m unittest discover -s scripts -p 'test_*.py' -v
sh mvnw -B -ntp clean verify
node --test scripts/server_benchmark.test.mjs scripts/protocol_proxy_smoke_helpers.test.mjs \
  scripts/arena_review_sign.test.mjs scripts/design_exchange.test.mjs \
  scripts/design_exchange_interop.test.mjs scripts/organization_signer.test.mjs
python3 scripts/project_artifacts.py
```

签名工具使用打包插件中的校验器，切换构件时设置 `SGDESIGN_JAVA` / `SGDESIGN_VALIDATOR_JAR`。Windows 使用 `mvnw.cmd`；仅安装 shaded 插件。Linux 原生故障验证见 [工厂存储](FACTORY_ENGINE.md#工厂存储暂停与恢复)。实服复现另需服务端/代理、运行库、Mineflayer、已接受的 EULA 和空测试目录；固定 etcd CI 与发布检查见 [verify.yml](../.github/workflows/verify.yml) 和 [发布流程](RELEASING.md)。

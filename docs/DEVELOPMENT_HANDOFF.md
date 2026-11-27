# StarGenesis 开发交接 · 2026-11-27

总目标仍为“继续开发完所有阶段”。当前版本 **4.0.0-SNAPSHOT**，分支 `main`，仓库 `addxiaoyi/StarGenesis`。当前结论与验收边界见 [阶段状态](PHASE_STATUS.md)。完整旧记录在 [开发历史](DEVELOPMENT_HISTORY_20261127.md)；其中的“运行中”和分工属于历史状态。

## 当前生产改动已完成

生产源码 **`f17a7f4`** 为 P4 协议、P6 工厂和 P8 竞技源端发件箱补充 POSIX 目录持久化。首次创建按父目录先落盘、再创建子目录的顺序处理；读取/列举/相同 ID 重试也先刷写目录。临时包刷盘、原子重命名、最终 outbox 目录刷盘全部完成才报告排队成功；确认/过期/本机接管后的删除同样完成目录刷盘。

提交前故障可重试；明确不支持原子移动时不降级。重命名/删除不确定或变更后的目录刷盘失败时，该类型发件箱暂停所有后续存储访问和新派发，直至管理员修复并重启。已排队/传输中的包仍可能完成，玩家须先核对原请求状态。成功通知与持久化异常捕获分开，避免通知故障误报“未排队”。格式、容量、身份/期限、SDK 及真实结算开关不变。完整步骤见 [协议存储](PROTOCOL_ENGINE.md#投递)。

本轮全部自有测试已结束：

- Java 21/25 各 **923** Maven、**135** Node/签名/mTLS，Python **32**；新增 **42** 项 Java 回归，发件箱定向 **92** 项。
- 每 JDK **30** 个真实 Linux syscall 场景，涵盖三个打包生产 outbox；独立复核共 **96** 份固定原始记录和 **60** 次重启刷盘。单元测试另覆盖 rename/delete 已生效后抛异常。
- Java 21 Paper/Folia 的协议每端 **77**、工厂每端 **77**、竞技集群每端 **41**，六组共 **390** 项。真实双后端、Velocity、三成员 mTLS etcd 和离线客户端。
- 独立核对 **260** 快照和 **56** 原包的身份/期限/HMAC、工厂守恒与竞技状态哈希，两端最终工厂状态及集群快照语义相同。
- [1036 文件归档](evidence/p4/relay-durability-20261127.json)迁移路径、cwd `/` 审计通过；虚增计数、删除最终刷盘、替换成另一条有效包三种重算哈希后的副本被拒绝；240 个记录 PID 已退出。

Java 21 syscall 首轮完成七个场景后，审计把 JVM 清理 `/tmp/hsperfdata` 误当作发件箱改写。已限定目标路径，从未完成场景接续；旧脚本、初次结果、未完成尝试均保留，通过场景未重跑。双 JDK 全仓构建均一次通过。Paper 集群首次运行因固定 1.2 秒观测窗口未看到新重试而退出（已过 13 项），测试夹具 `61431aa` 改为六秒内等待实际重试，并在每次轮询确认额度、原包和房间不变；失败日志保留，四组已通过协议/工厂不重跑。

工作目录 `.work/relay-outbox-durability-20261127`；构建 `37365`、原生探针 `73386`（夹具审计错误后退出）/`61881`（接续）/`2793`、初次代理队列 `22843`（Paper 集群观测失败后退出）及接续 `51811`、只读进程观察 `36425`/`20173` 均已结束。不要重新运行这些批次或 `archive_completed.py`。只读入口：

```sh
python3 -B docs/evidence/p4/relay-durability-20261127/portable_audit.py \
  docs/evidence/p4/relay-durability-20261127.json
```

此批不包含 Minecraft 内直接注入不确定 fsync、真实机器断电、非 POSIX 目录保证、当前构件性能或 Java 25 实服。共享生态、工厂账本/名册/回执/WAL、竞技房间及发布目录等存储仍须按各自说明处理，不得把源端发件箱的保证扩展过去。

## 构件与本机环境

| 项目 | 路径 / SHA-256 |
|---|---|
| 当前 Java 21 插件 | `.work/relay-outbox-durability-20261127/java21/plugin.jar`；`6d04c6dc2a1dbbbe0fe5b16414201a1de53e74f4eeb4a7a8cc030c5f36ea70d9` |
| 当前 Java 25 插件 | `.work/relay-outbox-durability-20261127/java25/plugin.jar`；`f1ab35c2d4de4a2ff317aece6be70dc879f9c74e7668ded2b2006ed23404d8b2` |
| 主工作区 target 插件 | `stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar`，当前匹配新 Java 25 构建 |
| 当前 Java 21 SDK | `.work/relay-outbox-durability-20261127/java21/sdk.jar`；`de9dcb58d2f62f5f86a0f26a89751007c69844f7ae8388bd5c2e3ebe67475f35`，与前一候选相同 |
| Java 21 / 25 | `/usr/lib/jvm/java-21-openjdk-amd64/bin/java`、`/opt/java/zulu25/bin/java` |
| Paper / Folia | `/home/add/StarGenesis/.work/server-artifacts/paper-1.21.11-132.jar`、`folia-1.21.11-14.jar` |
| 服务端运行库缓存 | `/home/add/StarGenesis/.work/workshop-final-console-paper`、`workshop-final-console-folia` |
| Mineflayer / strace | `.work/arena-e2e`；`/usr/bin/strace` 6.8 |
| etcd | `.work/etcd-tools-validated/etcd`，3.7.4；SHA-256 `6fcf4a133e477a2340c59a287461b4988f0ed5c7559ff4750a8695ac41ae5a2a` |
| actionlint | `.work/project-artifacts-20261127/bin/actionlint` |

源码目录为小写 `/home/add/stargenesis`，原有服务端缓存为大写 `/home/add/StarGenesis`。SDK 模块是 `stargenesis-integrations`。`.work/`、`target/`、依赖缓存、私钥、证书和运行配置不随 Git 迁移。

两套新 JAR 都有 397 个生产类；相对各自 `9af3dd3` 构件增加两个 outbox 内部类型，13 个已有类变化，其他生产类字节相同。该比较不把旧实服或性能结果自动转授新构件。

## 前一构件的已完成证据

`9af3dd3` 的[个人状态目录持久化](evidence/player-state/durability-20261127.json)已完成双 JDK 各 881 Maven、135 Node、8 syscall 和 Paper/Folia 八域恢复各 59 项；242 文件、50 份独立解码存档、两端 22 对相同记录和 62 个已退出 PID。旧 JAR 在 `.work/player-state-durability-20261127/java21/plugin.jar` 与 `java25/plugin.jar`，该批不重跑。此次没有重做它的整套个人迁移场景。

此前生产源码 `f1fc7503c8119aa78b242f1235992cc958e5b242` 的 Java 21/25 插件仍保存在 `.work/design-library-20261127/java21.jar`、`java25.jar`，哈希分别为 `c5c6a02af6820af44e655241350907ba805bdcca1dc4990e18ab53f929682cc9` 与 `b6f71f12621ae5f7ed91f18dc6f7d4b0fc4380dc490111e917ffd9366147ccf4`。

个人恢复、真实代理、生态/结算/SDK 服务、120 轮集群耐久、非 SNAPSHOT 发布演练、发布成品检查和 Java 25 实服启停都已结束。所有清单在 [阶段状态](PHASE_STATUS.md)；旧构件双 JDK 各 870 项 Maven，不能与后来 881/923 项混记。原批次勿重启。

四组共享主机长测也已于 **16:18:34 UTC** 结束，原会话 `51551` 和九个相关进程退出。每组 1,800 秒、119 常规/30 堆样本、72,000 tick 与 3,600 查询完整。Paper 默认周期堆峰值 482.25 MiB，未通过原 480 MiB 门；Folia 默认周期样本通过，但两端默认 GC 舍入峰值均 484 MiB。reserve20 两端通过，不能覆盖默认失败。负载是空闲工厂，无订单、转账或工位任务。[77 文件归档](evidence/p11/candidate-benchmarks-20261127.json)保留全部原结果；不包含后来个人状态和发件箱目录刷盘的性能。

120 轮 etcd 故障共 2,470.9 秒、241 份检查点；机器断电、真人和更长故障仍开放。发布演练只在独立副本改六份 POM 为 4.0.0，未发布 tag、推送、远端 CI、来源证明或正式成品。详见各原始清单及 [发布流程](RELEASING.md)。

## 后续工作

1. 按 [验收操作表](ACCEPTANCE_RUNBOOK.md)推进真人任务、真实组织身份/密钥恢复和独立发布者，保留原话、时间及实际构件哈希。自动离线客户端不计真人。
2. 个人存储及源端 outbox 仍在各自拥有线程同步 IO；新增目录刷盘在读写、重试和清理中的延迟尚未评估。前一空闲工厂长测不能覆盖它，默认堆门和隔离目标硬件仍未解决。仅使用当前授权的共享 Linux 主机，不结束无关进程，不把 `ActiveProcessorCount=4` 当作隔离四核。
3. 源端 outbox 已完成本轮加固；共享生态、工厂账本/名册/回执/WAL、竞技房间和发布目录等尚未统一补齐。工厂需联合考虑事务准备、账本提交、DONE 回执及 WAL 删除的刷盘顺序和跨实例暂停；不能简单在 rename 后抛错，让旧缓存覆盖已可见的新记录。先为一个存储族设计恢复边界，再做故障回归。
4. P9 仍缺可固定的已发布双国家/权威域绑定原子转移 API 和生产 adapter。上游最近只读复核为 2026-11-27 15:58:07 UTC，main `f769e62799e769a18fe51305b545869a17f80cd1`、releases 为空。单国家 consume/grant 不满足契约，不能拼成原子转移。
5. 完整反作弊、长期多人/集群故障、机器级故障及正式发布仍开放。当前没有新任务留在后台运行；只有满足相应参与者和环境条件后才能签署这些验收。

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

签名工具使用打包插件中的校验器，切换构件时设置 `SGDESIGN_JAVA` / `SGDESIGN_VALIDATOR_JAR`。Windows 使用 `mvnw.cmd`；仅安装 shaded 插件。Linux syscall 故障验证命令见 [个人存储](PLAYER_STATE_STORAGE.md)及[发件箱存储](PROTOCOL_ENGINE.md#投递)。实服复现另需对应服务端/代理、运行库、Mineflayer、已接受的 EULA 和空测试目录。CI 的固定 etcd 验证及发布检查见 [verify.yml](../.github/workflows/verify.yml) 和 [RELEASING.md](RELEASING.md)。

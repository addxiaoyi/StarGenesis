# StarGenesis 开发交接 · 2026-11-27

总目标仍为“继续开发完所有阶段”。当前版本 **4.0.0-SNAPSHOT**，分支 `main`，仓库 `addxiaoyi/StarGenesis`。当前结论与验收边界见 [阶段状态](PHASE_STATUS.md)。完整旧记录在 [开发历史](DEVELOPMENT_HISTORY_20261127.md)；其中的“运行中”和分工属于历史状态。

## 当前生产改动已完成

生产源码 **`9af3dd3`** 为个人状态补充 POSIX 目录持久化。首次创建及已有目录逐层刷写父目录，临时文件刷盘、原子替换之后再刷写玩家目录；恢复读取同样检查目录刷盘。替换结果不确定或替换后刷盘失败时，共享个人存储实例暂停所有玩家/个人功能的后续读写，直到管理员修复存储并重启，避免旧会话覆盖已可见的新记录。菜单准确提示结果不确定。

提交前失败仍可重试；明确不支持原子移动时不会降级为普通覆盖。格式、旧 PDC 迁移和 SDK 契约不变。此次只改个人存储和相关错误提示，不扩大其他共享存储、outbox 或非 POSIX 文件系统的持久化保证。运行步骤见 [个人状态存储](PLAYER_STATE_STORAGE.md)。

本轮全部自有测试已结束：

- 双 JDK 各 **881** 项 Maven、**135** 项 Node/签名/mTLS，Python **32** 项通过；新增 11 项 Java 回归。
- 打包的生产存储类在 Java 21/25 各通过 **8** 个真实 Linux syscall 故障场景；实际 `EIO` 由 strace 注入自己启动的 JVM，检查提交前重试、重命名及目录刷盘失败、后续读写拒绝和重新启动恢复。
- 新 Java 21 构件的 Paper/Folia 八类个人状态各 **59** 项通过，每端两名离线客户端、三次生命周期，含旧 PDC 迁移、写入失败、一次自有 JVM SIGKILL、旧玩家 NBT 恢复后新存档优先。
- 独立解码 **50** 份存档，比较每端 **12** 个旧 PDC 字段，复算实验室回放、设计/生态哈希和守恒；两端 **22** 对检查点相同，八类提交/重启记录一致。
- [242 文件归档](evidence/player-state/durability-20261127.json)在迁移路径且 cwd 为 `/` 时通过便携审计。虚增测试数、删除最终刷盘轨迹、用完整旧记录伪造替换后状态三种副本均被拒绝。62 个记录 PID 均已退出。

构建协调器在首次 Java 21 verify 成功后误用了不存在的独立校验器 JAR 路径。已按 `project_artifacts.py` 使用 shaded 插件中的校验器，从后续步骤接续；通过的 verify 未重跑。此准备错误保留在 `builds.json`。

工作目录 `.work/player-state-durability-20261127`，构建会话 `19584`（路径错误后退出）与接续 `30951`、系统调用会话 `12698`/`5943`、实服会话 `81215`/`53814` 均已结束。不要重启这些批次，也不要重新调用 `archive_completed.py`。只读入口：

```sh
python3 -B docs/evidence/player-state/durability-20261127/portable_audit.py \
  docs/evidence/player-state/durability-20261127.json
```

## 构件与本机环境

| 项目 | 路径 / SHA-256 |
|---|---|
| 当前 Java 21 插件 | `.work/player-state-durability-20261127/java21/plugin.jar`；`e57a7a8bc70317a180ccb5976975a24d7b3b668e2f7fdd5ac44e669c28314b0e` |
| 当前 Java 25 插件 | `.work/player-state-durability-20261127/java25/plugin.jar`；`a65ff49cbc58b4363ea1be1fdd4c05669f22719fcab3ef7783469c1d5f3fa6f8` |
| 主工作区 target 插件 | `stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar`，当前匹配新 Java 25 构建 |
| 当前 Java 21 SDK | `.work/player-state-durability-20261127/java21/sdk.jar`；`de9dcb58d2f62f5f86a0f26a89751007c69844f7ae8388bd5c2e3ebe67475f35`，与前一候选相同 |
| Java 21 / 25 | `/usr/lib/jvm/java-21-openjdk-amd64/bin/java`、`/opt/java/zulu25/bin/java` |
| Paper / Folia | `/home/add/StarGenesis/.work/server-artifacts/paper-1.21.11-132.jar`、`folia-1.21.11-14.jar` |
| 服务端运行库缓存 | `/home/add/StarGenesis/.work/workshop-final-console-paper`、`workshop-final-console-folia` |
| Mineflayer / strace | `.work/arena-e2e`；`/usr/bin/strace` 6.8 |
| etcd | `.work/etcd-tools-validated/etcd`，3.7.4；SHA-256 `6fcf4a133e477a2340c59a287461b4988f0ed5c7559ff4750a8695ac41ae5a2a` |
| actionlint | `.work/project-artifacts-20261127/bin/actionlint` |

源码目录为小写 `/home/add/stargenesis`，原有服务端缓存为大写 `/home/add/StarGenesis`。SDK 模块是 `stargenesis-integrations`。`.work/`、`target/`、依赖缓存、私钥、证书和运行配置不随 Git 迁移。

两套新 JAR 都有 395 个生产类；相对各自旧构件增加两个个人存储内部类型，11 个已有类变化，其他生产类字节相同。该比较不把旧实服或性能结果自动转授新构件。

## 前一构件的已完成证据

此前生产源码 `f1fc7503c8119aa78b242f1235992cc958e5b242` 的 Java 21/25 插件仍保存在 `.work/design-library-20261127/java21.jar`、`java25.jar`，哈希分别为 `c5c6a02af6820af44e655241350907ba805bdcca1dc4990e18ab53f929682cc9` 与 `b6f71f12621ae5f7ed91f18dc6f7d4b0fc4380dc490111e917ffd9366147ccf4`。

个人恢复、真实代理、生态/结算/SDK 服务、120 轮集群耐久、非 SNAPSHOT 发布演练、发布成品检查和 Java 25 实服启停都已结束。所有清单在 [阶段状态](PHASE_STATUS.md)；旧构件双 JDK 各 870 项 Maven，不能与新构件 881 项混记。原批次勿重启。

四组共享主机长测也已于 **16:18:34 UTC** 结束，原会话 `51551` 和九个相关进程退出。每组 1,800 秒、119 常规/30 堆样本、72,000 tick 与 3,600 查询完整。Paper 默认周期堆峰值 482.25 MiB，未通过原 480 MiB 门；Folia 默认周期样本通过，但两端默认 GC 舍入峰值均 484 MiB。reserve20 两端通过，不能覆盖默认失败。负载是空闲工厂，无订单、转账或工位任务。[77 文件归档](evidence/p11/candidate-benchmarks-20261127.json)保留全部原结果；不包含此次新增个人目录刷盘的性能。

120 轮 etcd 故障共 2,470.9 秒、241 份检查点；机器断电、真人和更长故障仍开放。发布演练只在独立副本改六份 POM 为 4.0.0，未发布 tag、推送、远端 CI、来源证明或正式成品。详见各原始清单及 [发布流程](RELEASING.md)。

## 后续工作

1. 按 [验收操作表](ACCEPTANCE_RUNBOOK.md)推进真人任务、真实组织身份/密钥恢复和独立发布者，保留原话、时间及实际构件哈希。自动离线客户端不计真人。
2. 新个人存储仍是玩家线程同步 IO；新增目录刷盘的负载延迟尚未评估。前一空闲工厂长测不能覆盖它，默认堆门和隔离目标硬件仍未解决。仅使用当前授权的共享 Linux 主机，不结束无关进程，不把 `ActiveProcessorCount=4` 当作隔离四核。
3. 其他共享状态和源端 outbox 尚未统一补齐目录刷盘。后续调整必须同时设计已替换后出错的提交/重试语义，以及新建父目录的持久化；不能简单在 rename 后抛错让旧缓存覆盖新记录。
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

签名工具使用打包插件中的校验器，切换构件时设置 `SGDESIGN_JAVA` / `SGDESIGN_VALIDATOR_JAR`。Windows 使用 `mvnw.cmd`；仅安装 shaded 插件。Linux syscall 故障验证命令见 [个人存储](PLAYER_STATE_STORAGE.md)。实服复现另需对应服务端/代理、运行库、Mineflayer、已接受的 EULA 和空测试目录。CI 的固定 etcd 验证及发布检查见 [verify.yml](../.github/workflows/verify.yml) 和 [RELEASING.md](RELEASING.md)。

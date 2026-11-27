# StarGenesis 开发交接 · 2026-11-27

总目标为“继续开发完所有阶段”。版本 **4.0.0-SNAPSHOT**，分支 `main`，仓库 `addxiaoyi/StarGenesis`。**全部阶段尚未完成**；当前结论和外部验收门槛见 [阶段状态](PHASE_STATUS.md) 与 [验收操作表](ACCEPTANCE_RUNBOOK.md)。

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

## 下一批

继续补齐 `SettlementSagaFileStore` 和 `SettlementRecoveryAuditStore` 的父目录、读盘恢复屏障和不确定提交暂停，并检查复核决议先于 saga 游标的顺序、provider 调用及命令共享实例。当前已验证发布/审核候选在上述工作目录 `java21|java25/plugin.jar`，SHA 见阶段状态。全部已验证批次结束，不沿用其结果认证后续构件。

## 本机环境与约束

- 源码目录小写 `/home/add/stargenesis`；原有运行缓存大写 `/home/add/StarGenesis/.work`。
- JDK 21：`/usr/lib/jvm/java-21-openjdk-amd64`；JDK 25：`/opt/java/zulu25`。
- Paper `paper-1.21.11-132.jar`、Folia `folia-1.21.11-14.jar` 在原有缓存 `server-artifacts/`；运行库为 `workshop-final-console-paper` / `workshop-final-console-folia`，已接受 EULA。
- Velocity `.work/server-artifacts/velocity-3.5.1-615.jar`；Mineflayer `.work/arena-e2e`；etcd `.work/etcd-tools-validated/etcd` 3.7.4；`strace` 6.8。
- 当前生态插件在 `.work/ecology-storage-durability-20261127/java21|java25/plugin.jar`，SHA 见阶段状态；竞技候选构件在对应新工作目录，不能混用历史结论。
- 使用 `sh mvnw`；wrapper 无执行位。SDK 模块为 `stargenesis-integrations`。`.work/`、`target/`、运行配置与密钥不随 Git 迁移。
- 仅操作本任务创建的进程与测试目录，不结束无关服务，不在共享主机做整机断电。离线客户端不是真人，SIGKILL 不是物理断电。

## 后续工作与开放门槛

继续实现结算存储的目录持久化、多记录顺序与恢复。新增同步 I/O 的延迟、当前候选性能、默认堆门及目标硬件仍待验证。前一候选四组 1,800 秒长测已经结束，Paper 默认堆门失败，勿重复或转授后来构件。

P9 仍缺固定已发布的双国家、同权威域原子转移 API 与生产 adapter；最近上游只读复核为 15:58:07 UTC，main `f769e62799e769a18fe51305b545869a17f80cd1`，releases 为空。保持 `integrations.allow-real-settlement: false`，不得用独立 consume/grant 拼接原子转移。真人、真实组织身份/密钥恢复、独立第三方发布者、完整反作弊、机器级故障与正式发布仍开放，不能凭自动化结果签署。

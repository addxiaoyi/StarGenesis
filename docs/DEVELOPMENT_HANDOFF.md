# StarGenesis 开发交接 · 2026-11-27

总目标为“继续开发完所有阶段”。版本 **4.0.0-SNAPSHOT**，分支 `main`，仓库 `addxiaoyi/StarGenesis`。**全部阶段尚未完成**；当前结论和外部验收门槛见 [阶段状态](PHASE_STATUS.md) 与 [验收操作表](ACCEPTANCE_RUNBOOK.md)。

## 已完成的共享生态批次

源码 `8afbe49`：共享组保存/删除的目录持久化，不确定提交暂停所有共享组，缓存命令和菜单均受保护。双 JDK 各 982 Maven、135 Node/签名/mTLS，Python 32；Linux 各 17 场景、独立解码共 68 份记录与 34 次恢复。Java 21 Paper/Folia 各 76 项，三分钟持续拒写 227/215 次，每端六次启动拒绝、四次自有 JVM SIGKILL；独立解码 20 份实服检查点并复核状态哈希、成员和守恒。

[660 文件归档](evidence/p5/ecology-durability-20261127.json)和[迁移审计](evidence/p5/ecology-durability-20261127-audit.json)已完成，137 个记录 PID 均退出。工作目录 `.work/ecology-storage-durability-20261127`；会话 `44218`、`12666` 已结束，不重跑已通过批次或归档脚本。Java 21 第 17 个原生场景路径比较修正后接续，保留前 16 个通过场景及原失败记录。此前完整交接保存在本归档 `previous/` 中。

```sh
python3 -B docs/evidence/p5/ecology-durability-20261127/portable_audit.py \
  docs/evidence/p5/ecology-durability-20261127.json
```

## 正在接续的竞技房间批次

工作目录 `.work/arena-storage-durability-20261127`。`ArenaRoomStore` 已加入目录刷盘、父目录提交、数据目录链接拒绝及不确定提交暂停；`ArenaMatchService` 对缓存查询、所有本地命令、peer 请求和自动超时统一检查暂停。调度、时钟和通知通过可注入环境保持原 Paper/Folia 线程路由。新增 38 项故障回归，定向 73 项通过。首轮测试夹具动作时间超过回合期限且旧 tick 异常类型断言错误，修正夹具后通过，原日志保留。

双 JDK 整仓构建会话 `61037`，Java 21 原生 syscall 会话 `14573`，Node 会话 `50388`。实服协调器会话 `62929` 按 `plan.json` 串行运行 `room-paper-01`、`room-folia-01`、`cluster-paper-01`、`cluster-folia-01`，勿重复启动。每个 worker JSON、日志和结果文件持续落盘，最终结果必须等待退出及独立复核后才能记通过。当前生产改动和完整回归仍待本批收尾。

## 本机环境与约束

- 源码目录小写 `/home/add/stargenesis`；原有运行缓存大写 `/home/add/StarGenesis/.work`。
- JDK 21：`/usr/lib/jvm/java-21-openjdk-amd64`；JDK 25：`/opt/java/zulu25`。
- Paper `paper-1.21.11-132.jar`、Folia `folia-1.21.11-14.jar` 在原有缓存 `server-artifacts/`；运行库为 `workshop-final-console-paper` / `workshop-final-console-folia`，已接受 EULA。
- Velocity `.work/server-artifacts/velocity-3.5.1-615.jar`；Mineflayer `.work/arena-e2e`；etcd `.work/etcd-tools-validated/etcd` 3.7.4；`strace` 6.8。
- 当前生态插件在 `.work/ecology-storage-durability-20261127/java21|java25/plugin.jar`，SHA 见阶段状态；竞技候选构件在对应新工作目录，不能混用历史结论。
- 使用 `sh mvnw`；wrapper 无执行位。SDK 模块为 `stargenesis-integrations`。`.work/`、`target/`、运行配置与密钥不随 Git 迁移。
- 仅操作本任务创建的进程与测试目录，不结束无关服务，不在共享主机做整机断电。离线客户端不是真人，SIGKILL 不是物理断电。

## 后续工作与开放门槛

先完成竞技房间当前批次，再评估发布、审核/作者信任和结算存储的目录持久化、多记录顺序与缓存恢复。新增同步 I/O 的延迟、当前候选性能、默认堆门及目标硬件仍待验证。前一候选四组 1,800 秒长测已经结束，Paper 默认堆门失败，勿重复或转授后来构件。

P9 仍缺固定已发布的双国家、同权威域原子转移 API 与生产 adapter；最近上游只读复核为 15:58:07 UTC，main `f769e62799e769a18fe51305b545869a17f80cd1`，releases 为空。保持 `integrations.allow-real-settlement: false`，不得用独立 consume/grant 拼接原子转移。真人、真实组织身份/密钥恢复、独立第三方发布者、完整反作弊、机器级故障与正式发布仍开放，不能凭自动化结果签署。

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

## 已完成的结算存储批次

生产 `517c602` 为 saga 和恢复决议共用提交保护，命令共享存储实例；决议和目录持久化先于游标。不确定 move 或最终目录刷盘使两种存储共同暂停到重启，所有查询及新的 provider 调用受保护。新增 32 项回归、定向 80；双 JDK 各 1,132 Maven、135 Node，Python 32。每 JDK 32 syscall，独立解码共 406 saga、186 决议、176 合成回执及 64 恢复。Paper/Folia 各 31 项、共八次正常生命周期；独立复核 16 最终 saga、18 决议，两个服务端最终状态相同。

工作目录 `.work/settlement-storage-durability-20261127`；构建 `51201`、原生 Java 21 `38580`（失败后 `3679` 接续）、Java 25 `51272`、Node `87448/27572`、实服协调器 `43302` 均结束。1,906 文件归档在 `docs/evidence/p9/settlement-durability-20261127.json`，211 个记录 PID 均退出。cwd `/` 迁移和三种篡改负例通过，结果见同名 `-audit.json`。不要重跑已通过批次、归档、暂存或迁移脚本。

首个原生启动早于冻结 JAR，未创建场景。Java 21 正式原生运行完成 11 项后，工具误比较随机决议 UUID；保留原脚本和结果，改为验证准确目录与规范 UUID，再复用已完成场景和已成功注入的命令接续。实服证据暂存最初缺父目录，修正 `mkdir(parents=True)` 后直接处理已完成数据。

## 已完成的结算后台执行批次

生产 `41534b0`，实服记录工具 `5adde94`。四类结算日志命令共享单请求后台执行器；provider 回调保持全局线程，提交准入同步复核权限、服务身份与生命周期。已准入提交可在停服时完成决议/游标顺序；未准入请求取消，迟到观察不能写入。超时或未退出的 worker/callback 不再误报干净停服。存储格式和 SDK 不变。

21 项新并发测试、定向 68 项；双 JDK 各 1,153 Maven、135 Node，Python 32。Paper/Folia 各 34 项、八次正常生命周期；独立核验 16 saga、18 决议及每端 87 个全局 provider 回调。761 文件归档在 `docs/evidence/p9/settlement-async-20261127.json`，83 个记录 PID 退出；cwd `/` 迁移与三种篡改负例通过，同名 `-audit.json` 已记录。工作目录 `.work/settlement-command-async-20261127`；构建 `35158`、实服 `35450`、Node `55774/24365` 均已完成。不要重跑构建、实服、归档、暂存或迁移脚本。

当前构件位于该目录 `java21|java25/plugin.jar`；Java 21 SHA `f25f9c4799b4ca2d055b8936f6b10592bc8db217b0e5ac969567e2b7cc9a68c0`，Java 25 SHA `5c3dd38439a84a3b5ee08c4f5c3b6af309ca170ba249d0d5e4718ce9dc9b6e9e`。SDK SHA 未变，29 个类与各自插件一致。

原始诊断工作目录 `.work/durable-storage-latency-20261127` 已结束；会话 `66400/50909` 无需重启。随新证据归档全部 2,475 样本和 8,930 个持久化夹具文件（压缩保存），其中 8,925 份决议逐条独立解码。最大记录页查询 P50 335.33 ms、P95 631.01 ms，绑定旧 `35b7d4…` 构件，不能当作新构件性能。

## 正在接续的旧构件队列

以下均绑定 `517c602` 的冻结插件 `35b7d40222afbdc1b651bbd97e84dcaac0f5e1c00e077282b0a55364a5402512`。后台执行改动之后的构件不能继承其通过结果。不要重复启动。

- `.work/durable-candidate-benchmarks-20261127`：协调器 PID `3388545`，会话 `32192`，`sequence.json` 和 `sequence-worker.log`；18:52:08 UTC 启动。按 Paper 默认、Folia 默认、Paper reserve20、Folia reserve20 串行各 1,800 秒，四离线工厂客户端、GC 日志和 72,000 模拟 tick。第一组尚在进行。共享主机同期回归和诊断已明确记录。
- `.work/durable-candidate-regression-20261127`：`plan.json` 冻结 22 个任务、命令、脚本源码和构件；会话 `28493` 跑 protocol/factory/cluster，`79365` 跑 player/room/ecology/sdk/review/archive，`85014` 跑双 JDK etcd。四组 etcd、两端 protocol/factory/player/room/cluster/ecology、Paper SDK 已通过并独立审计；Folia SDK 在进行，随后接续两端 review/archive。各任务均有 `*-worker.json/log` 和结果 JSON。

剩余审计协调器为会话 `63937`，状态 `pending-reviews.json`，日志 `pending-reviews-worker.log`。整合归档协调器会话 `54925` / PID `3443216`，状态 `finalization.json`；等待所有审计通过后只执行一次 `archive_completed.py` 和 `relocate_audit.py`，产物预定 `docs/evidence/p11/durable-candidate-regression-20261127.json` 及同名 `-audit.json`。目前尚未生成，须查看完成结果，不要重复运行暂存或归档。

性能归档协调器会话 `67076` / PID `3445276`，状态 `.work/durable-candidate-benchmarks-20261127/finalization.json`；只在原四组队列完成且协调器退出后归档、绘图及迁移审计，预定 `docs/evidence/p11/durable-candidate-benchmarks-20261127.json` 及同名 `-audit.json`。等待期间不重建或修改冻结构件。

整合审计器按组隔离在 `review/recovery`、`review/proxy`、`review/room`、`review/services`、`review/design`，已准备可迁移总审计器。个人/etcd、房间、代理、生态已完成的暂存不重跑。353 份原生产/测试输入已按 `517c602` 从 Git 固定，与后来后台实现分开。后续遇到审计失败先保留失败数据，再修正工具并只复核已有字节。可复用 `.work/candidate-acceptance-20261127` 的个人恢复与 etcd 审计器、`.work/candidate-proxy-20261127` 的代理审计器、`.work/arena-storage-durability-20261127` 的房间审计器、`docs/evidence/p11/candidate-services-20261127` 的生态/SDK 审计器和 `.work/design-storage-durability-20261127` 的审核/归档审计器。旧工具有旧构件 SHA 或首次失败批次的特殊断言，须按本次固定原始证据调整；不得降低校验或重跑已通过实服。代理 HMAC 审计可读取本机配置，归档不能包含密钥。

## 本机环境与约束

- 源码目录小写 `/home/add/stargenesis`；原有运行缓存大写 `/home/add/StarGenesis/.work`。
- JDK 21：`/usr/lib/jvm/java-21-openjdk-amd64`；JDK 25：`/opt/java/zulu25`。
- Paper `paper-1.21.11-132.jar`、Folia `folia-1.21.11-14.jar` 在原有缓存 `server-artifacts/`；运行库为 `workshop-final-console-paper` / `workshop-final-console-folia`，已接受 EULA。
- Velocity `.work/server-artifacts/velocity-3.5.1-615.jar`；Mineflayer `.work/arena-e2e`；etcd `.work/etcd-tools-validated/etcd` 3.7.4；`strace` 6.8。
- 当前生态插件在 `.work/ecology-storage-durability-20261127/java21|java25/plugin.jar`，SHA 见阶段状态；竞技候选构件在对应新工作目录，不能混用历史结论。
- 使用 `sh mvnw`；wrapper 无执行位。SDK 模块为 `stargenesis-integrations`。`.work/`、`target/`、运行配置与密钥不随 Git 迁移。
- 仅操作本任务创建的进程与测试目录，不结束无关服务，不在共享主机做整机断电。离线客户端不是真人，SIGKILL 不是物理断电。

## 后续工作与开放门槛

本地存储持久化系列和结算后台执行已完成；继续既有冻结构件队列的独立审计与归档。当前后台执行构件的完整性能、默认堆门及目标硬件仍待验证。前一候选四组 1,800 秒长测已经结束，Paper 默认堆门失败，勿重复或转授后来构件。

P9 仍缺固定已发布的双国家、同权威域原子转移 API 与生产 adapter；最近上游只读复核为 19:18:10 UTC（`docs/evidence/p9/upstream-release-recheck-20261127-1918.json`），main `f769e62799e769a18fe51305b545869a17f80cd1`，releases 为空。保持 `integrations.allow-real-settlement: false`，不得用独立 consume/grant 拼接原子转移。真人、真实组织身份/密钥恢复、独立第三方发布者、完整反作弊、机器级故障与正式发布仍开放，不能凭自动化结果签署。

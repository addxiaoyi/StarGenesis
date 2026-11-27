# P7 已签名批准的实服恢复验收

后续审核路径构件（`7ca8196`）已完成 Paper/Folia 各 **208** 项检查，详见 [审核路径证据](evidence/p7/review-storage-paths-20261125.json)。启用 `--trust-storage-access-checks --review-storage-access-checks --published-storage-access-checks --review-path-checks` 可运行本批场景：原 140 项回归加每端 68 项路径检查，覆盖插件数据/审核根/pending/decisions 目录的可读链接、悬空链接、普通文件，以及批准和拒绝终态清理时的记录链接、悬空链接、空目录。每种故障期间命令明确失败，原始记录和决议不变，修复后原签名重试成功；新增候选首次批准与拒绝同样可恢复。

清理场景将实服收到的原始待审文件恢复到原路径，模拟已持久化决议后尚未完成清理。它不声称实际在该指令处崩溃。决议均由真实审核命令生成；两端 304 份路径快照、16 条签名决议、14 个作者签名包和 18 个发布路径/内容哈希通过独立 Python 解码及 Ed25519 验签，六个服务 JVM 正常退出。41 项新增回归也覆盖旧版批准/拒绝清理和明确缺失目录；双 JDK 各 740 项全仓测试、各 28 项签名互操作/mTLS 通过。本批无真人、机器断电或性能结论。以下保留最初 19 项恢复流程的说明。

2026-11-25，Paper 1.21.11-132 与 Folia 1.21.11-14 分别通过 19 项检查，每端包含三次真实 JVM 正常启停。结果与原始日志见 [运行证据摘要](evidence/p7/signed-recovery-runtime-20261125.json)。插件的真实结算始终关闭。

## 流程与证据边界

`scripts/arena_recovery_smoke.mjs` 使用一个离线 Mineflayer 审核者。作者签名包经真实 `design trust`、`design import` 命令进入审核队列，审核者使用一次性 Ed25519 私钥签名，经玩家 `arena approve` 命令产生 v3 批准决议。私钥仅在运行内存中使用，不写入仓库或证据。

测试将候选对应的发布目录改为不可写。批准前的只读校验仍能成功；决议通过生产原子写入路径保存，而随后的发布写入遇到权限错误。脚本检查真实决议的校验和、审核者、候选 hash、公钥指纹和签名，并由 Node 签名工具独立验签。它不伪造批准文件，也不先成功发布再删除发布文件。

恢复后必须同时满足：原决议字节不变、候选文件清理、精确 hash 的发布文件唯一、相同调用幂等、第二次重启后仍幂等。`decision` 查询前后文件哈希相同，查询和启动都不会自行恢复批准。

拒绝与重试覆盖：

- 错误 reviewer UUID 和另一签名不能恢复；原决议与候选保持不变。
- 作者先通过真实签名审核发布撤销编辑者的版本；原编辑者较新候选的批准在重启后因最新 ACL 拒绝恢复。
- 已批准候选的精确依赖在停服时移走，恢复因依赖缺失失败；还原同一依赖后可重试成功。
- 控制台恢复再次遇到发布目录不可写时，仍保留可重试状态。
- reviewer 信任撤销后，新启动的服务器仍可用已持久化决议中的原公钥验证并恢复该批准。

`scripts/fixtures/ArenaRecoveryFixtures.java` 通过实际 `DesignCodec`、发布存储和审核队列 API 准备基线依赖、基线 ACL 及编辑者提交。该历史运行时尚无打开其他作者草稿的菜单入口，因此编辑者提交在启服前生成；这不计作多人编辑 UI 验收。后续已实现 `arena edit` 授权协作，最新候选查询场景也通过实际协作者保存、提交和签名拒绝验证，见 [候选查询证据](evidence/p7/candidates-20261127.json)。作者的新候选、撤销版本、审核签名、故障和恢复均通过真实运行服务器验证。

这是本机 POSIX 文件权限故障和正常重启验收。它不证明真人可用性、实际身份、机器断电、磁盘损坏或跨服恢复；P7 的这些阶段缺口保留。

## 复现

要求非 root Linux/POSIX 用户、JDK 21、Node 22、官方服务器 JAR、已接受的 `eula.txt`、匹配服务器版本的已引导运行目录。运行目录需包含 `cache/`、`libraries/`、`versions/` 与 `config/paper-global.yml`。测试只复制运行时输入，新服务器绑定 `127.0.0.1` 的空闲端口。

```sh
sh mvnw -B -ntp verify
npm install --prefix .work/arena-e2e --save-exact mineflayer@4.37.1
node scripts/arena_recovery_smoke.mjs \
  --kind paper --java /path/to/jdk21/bin/java \
  --server-jar /path/to/paper-1.21.11-132.jar \
  --plugin-jar stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar \
  --runtime-directory /path/to/bootstrapped-paper \
  --directory .work/p7-paper-new-run \
  --result .work/p7-paper-new-run.json \
  --eula /path/to/accepted/eula.txt
```

Folia 使用 `--kind folia`、对应的 Folia JAR 与运行目录，并选择新的空目录和结果文件。脚本会编译离线 fixture、拒绝复用非空目录、验证权限故障确实产生 `EACCES`，在失败时保留结果和日志并尝试关闭它启动的进程。Windows 目录权限语义不同，当前脚本明确拒绝运行；此前控制台验收脚本仍支持 Windows。

结果中的 `lifecycle: completed`、`passed: true`、全部检查、三次退出码和日志哈希共同构成证据；运行中的快照始终为 `passed: false`。

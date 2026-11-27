# 个人状态存储

个人操作的成功提示现在发生在插件独立存档提交之后，不再等待 Minecraft 保存玩家数据。旧 `PersistentDataContainer`（PDC）只在某个功能首次访问时导入；现有二进制检查点和设计 JSON 的格式保持兼容。

## 文件与提交边界

文件位于 `plugins/StarGenesis/player-state/<player-uuid>/<domain>.state`。

| domain | 同次提交的内容 |
|---|---|
| `laboratory` | 实验室回放基线、当前检查点和有界输入日志 |
| `blueprint` | 编辑草稿、撤销历史、已保存蓝图 |
| `assembly` | 绑定已保存蓝图哈希的虚拟装配进度 |
| `program` | 编辑草稿、撤销历史、已保存行为图 |
| `protocol-chips` | 已解锁和装备的协议芯片 |
| `protocol-inbox` | 收件消息及跨服 UUID 去重回执 |
| `ecology` | 个人生态检查点、基因和反应配方；兼容 v1–v4 |
| `arena` | 竞技规则草稿、撤销历史、已保存规则集 |

每次写入先在同目录生成临时文件，写完并执行 `FileChannel.force(true)`，再要求 `ATOMIC_MOVE` 原子替换。文件系统不支持原子替换时操作失败，不能退回普通覆盖。界面在成功提交后更新；失败时恢复原会话，允许重试。三个设计编辑器把“已保存设计”和“编辑草稿”放在同一记录内提交，防止只保存一半。

协议芯片菜单在每次解锁、装备、卸下前重读当前存档。存档与打开菜单时的状态不同时，只刷新界面并提示重新选择，避免旧按钮恢复已清除的芯片或丢失其他解锁记录。`protocol reset` 提交成功后同步刷新本人已打开的芯片菜单；失败时保留界面，其他菜单不受影响。

外层记录使用大端 `SGPS` magic、版本 1、玩家 UUID、功能名、按键排序的字段及 SHA-256 校验和。最多 8 个字段、每字段 1 MiB、整个记录 4 MiB；内部 codec 仍执行自己的更小预算和语义校验。读写拒绝非普通文件、被检测到的符号链接、错误所有者或功能、损坏校验和及未知字段。校验和不认证管理员身份，也不能防止拥有目录写权限的人主动伪造数据。

读写在对应玩家的拥有线程内串行执行。各功能独立提交；一次蓝图保存和之后的装配重置不是跨功能事务。共享生态、工厂、竞技房间、审核和发布继续使用各自的服务器存储。

## 一次性迁移和恢复

首次访问时，先把该功能注册的全部旧 PDC 字段原样提交到新文件，再由原 codec 校验和恢复。没有旧值也会提交空记录，避免后续从过时的 PDC 复活已不存在的字段。新文件存在后始终以它为准，读取失败不回退到 PDC，也不自动清空；旧 PDC 原样保留。生态在恢复旧格式后写入当前 v4 字段，保留迁移来源。

备份和迁移服务器时应包含整个 `plugins/StarGenesis` 数据目录及玩家数据。停服后恢复已核对的同一玩家、同一功能文件；损坏记录应先留存，再由管理员从备份修复。不要通过删除 `.state` 文件解决读错，因为删除会重新触发旧 PDC 导入。直接降级到只认识 PDC 的旧插件只能看到迁移前的数据，不能读取新操作。

跨服协议仅在消息与去重回执都提交后回 ACK。收件端存储故障不发成功或拒收 ACK，发送端保留 outbox 并按既有期限重试；权限、芯片或载荷不满足要求仍可拒收。清空收件箱保留回执。收件端进程崩溃后重放同一签名包不会复活已清空的消息。同服发送队列仍在内存，只有收件箱已提交的消息具备此恢复边界。

## 验证与限制

2026-11-25 Java 21/25 全仓各 401 项测试、Node 39 项通过；Paper/Folia 个人恢复各 59 项、跨服存储故障与崩溃去重各 21 项通过。可迁移的摘要、日志及构件哈希见 [summary-20261125.json](evidence/player-state/summary-20261125.json)。

文件存储和迁移单测覆盖提交失败、完整性、所有者/功能隔离、有界读取、链接拒绝、一次性迁移、空记录迁移和损坏时拒绝回退。

`scripts/player_state_recovery_smoke.mjs` 用真实旧插件生成八类 PDC，通过客户端菜单升级和迁移，注入 POSIX 目录写入故障，然后在客户端在线时对自己启动的测试 JVM 执行 `SIGKILL`。停服状态下还会恢复迁移前的旧玩家 NBT，再启动新插件验证每个文件和 UI 状态，以排除平台自动保存恰好发生的影响。此脚本要求空测试目录、已有接受 EULA 的文件和非 root POSIX 用户：

```sh
node scripts/player_state_recovery_smoke.mjs --kind paper --java /path/to/java \
  --server-jar /path/to/paper.jar --plugin-jar /path/to/new-StarGenesis.jar \
  --legacy-plugin-jar /path/to/legacy-StarGenesis.jar \
  --runtime-directory /path/to/bootstrap --eula /path/to/accepted/eula.txt \
  --directory .work/player-state-paper --result .work/player-state-paper/result.json
```

Folia 使用相应 `--kind folia`、服务器 JAR 和运行库。`scripts/protocol_proxy_smoke.mjs --player-state-faults` 在既有代理烟测参数上增加收件端写入拒绝、重试、强制终止目标 JVM、重启及重复包去重检查；不会终止其他服务。

这些检查验证进程崩溃和原子可见性。当前实现没有对父目录做 fsync，尚无整机断电验收。文件 IO 在玩家线程同步执行，新的写入负载需要单独性能评估；之前构件的 P11 长测不能当作本构件的性能证明。离线客户端不是真人体验验收，隔离主机验收仍按用户要求保留待办。真实结算保持关闭。

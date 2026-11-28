# 旧结算存档的受控绑定迁移

P9 的旧 schema-v1/v2 可以读取，但不能从当前 provider 推断原资产权威或幂等历史。此入口将独立核验的原始绑定和审计原子保存为 schema-v4，保留原交易、permit、状态、revision 和全部复核历史；不创建交易、不推进状态，也不查询或移动外部资产。原协议及旧版本/64 KiB 边界见 [SETTLEMENT_PROVIDER_CONTRACT.md](SETTLEMENT_PROVIDER_CONTRACT.md)。

## 配置与独立授权

```yaml
integrations:
  enable-settlement-migration: false
  settlement-migration-policy: ''
```

默认关闭。启用需要严格布尔值、一个精确外部插件名以及该插件注册的唯一 `SettlementBindingMigrationPolicy` 服务。该策略必须验证原文件全部字节、完整交易/历史与双方原始资产权威、幂等历史域之间的可信证据。用户输入的标识、现有资产 provider 的声明、普通交易 permit 或 review 权限都不构成这项证明。本仓库没有提供或注册默认迁移策略。

新权限 `stargenesis.settlement.migrate` 默认 `false`，独立于 inspect、review 和 execute。只接受当前在线玩家所属区域上的命令，审核员 UUID 取自该连接，不能代填。交易 actor、buyer、seller 均不能自审迁移。控制台和 RCON 只能继续使用原只读诊断入口。

策略的 `currentTick()` 必须使用与已保存复核/迁移审计一致、跨重启连续的可信时间域。命令不接受调用者提供的当前时间。策略 `authorize` 收到审计起始 tick，`verify` 收到新读取的当前 tick；需要验证原 grant 的当前效力，不应把当前 tick 自动当成重新签发授权。主机拒绝负数、同一请求内倒退、早于原复核或已有迁移审计的时间。跨请求、跨重启连续性仍由部署策略保证。

## 命令

所有命令使用 `/genesis settlement` 前缀。

| 命令 | 行为 |
|---|---|
| `migration-status` | 报告迁移入口是否配置启用，不发现策略服务 |
| `migrate <saga-uuid> <migration-uuid> <revision> <source-sha256> <credits-authority> <credits-history> <item-authority> <item-history> <case>` | 对固定原文件和完整绑定申请迁移，后台核验授权后保存审计 |
| `migrate-result <receipt-uuid>` | 领取原连接的结果，不重复授权或提交 |
| `migrate-cancel <receipt-uuid>` | 请求取消；已经进入原子保存的迁移仍可能完成 |
| `migration <saga-uuid>` | 原只读诊断命令，使用 inspect 权限查看已有迁移审计 |

准备迁移时，运营方通过独立证据确认四个原始权威/历史标识，并保留 `plugins/StarGenesis/settlements/<saga-uuid>.settlement.json` 的原文件。`source-sha256` 是该文件**原始字节**的小写 SHA-256，不能对解析后重写的 JSON 或 request hash 计算。revision 使用原快照值，migration ID 由发起方固定生成。主机不自动把在线 provider 的标识作为参数，也不自动忽略哈希差异。

请求最多 1024 个参数字符。UUID 必须完整，revision 为非负整数，SHA-256 为 64 个小写十六进制字符；每个权威/历史 ID 最长 128 个规范 ASCII 字符，case 为 1–256 个非控制字符。结果最多三行，仅显示 saga/迁移 UUID、原文件哈希、原 revision 和保存含义；不输出原 permit、策略证据或原始错误路径。

相同迁移 ID 与完整请求重试会重新核对当前玩家权限、取得并校验当前策略授权，再返回原已保存审计，不改变审计时间或重复写入。已有迁移请求中任一字段不同都拒绝，schema-v3 原生绑定不能改绑。策略离线不能通过精确重试重新取得审计；已有审计仍可经独立 inspect 权限读取。

## 原档、调度与生命周期

后台任务从读原档、查原审计、独立策略授权、重验到原子提交，始终持有同一 saga 的跨实例 JVM/OS 排他锁。先校验审核员独立性、原 hash/revision 和完整源，再发现策略；提交前再次核验同一策略 grant，仓库重新比对原字节哈希和完整原快照/复核历史。即使另一写入者仅更改 JSON 空白，仍拒绝使用旧哈希。原档变大超过 64 KiB、完整 v4 审计超预算或原子写失败时不截断历史。

一次请求固定唯一启用的策略注册。发现停用、缺失、歧义或注册替换后，该请求不可恢复使用原句柄。策略和磁盘调用在串行 worker；区域权限通过捕获的 EntityScheduler 重核，拒绝断线、连接替换、错误区域、撤权、退役、重复/迟到回调。策略若需世界数据，必须自行调度至正确区域。

生产队列为 32；命令总请求/结果上限 32，每玩家 UUID 上限 8，重新连接不重置额度。结果绑定原 Player，完成后保留 60 秒；取消结果仍要等 runnable 实际排空才释放额度。每行领取前核对当前权限和连接，领取本身不重新执行迁移。排队及 saga 锁等待共用 30 秒启动期限，每次权限等待最多 5 秒。

迁移 worker 持有 `settlements/.migration/.worker.lock`，与执行、复核、诊断 worker 独立。统一控制器处理四种命令及启动失败清理，关闭依次停止迁移、执行、复核、诊断。在途策略/磁盘不响应中断时，旧 worker 与目录 lease 保留到真实退出，禁止新实例抢占。取消发生在保存内部时报告实际已保存结果；提交成功但响应丢失时，可以用完全相同请求重新授权后取回原审计。

权限/服务注册的前后检查不是跨插件原子 lease，无法检测两个检查间发生又完全恢复的变化，也不保证文件提交前的最后检查后权限绝不改变。已经进入保存的操作可能完成；主机不伪报回滚。原档结构校验和迁移审计不构成对恶意磁盘重写的签名证明。

## 单元测试范围

新增 39 项测试覆盖精确原字节/v2 历史、原 permit 和状态保留、独立审核员/权限、指定策略/注册替换、fresh tick、授权撤销、写失败与丢失响应、取消/超时/关闭、结果隔离/配额及四 worker 生命周期。Java 21、25 各自独立编译五个默认模块并通过相同 399 项相关测试、29 份报告；此前 360 项用例保留。证据见 [migration-entry](evidence/p9/migration-entry/summary.json)。

测试使用真实临时文件和严格 Bukkit/策略代理；未启用实际迁移、安装运营策略、查询真实 provider、运行服务器或候选验收。当前全套默认/可选测试数量仅作为清单预期，本批不宣称完成全套 Maven verify 或阶段验收。

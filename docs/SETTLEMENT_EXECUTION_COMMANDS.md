# 受控结算执行入口

P9 已提供可选的玩家交易执行主机。默认关闭；本仓库没有实现或注册真实资产 provider、卖方同意/土地/库存授权策略。本次开发只使用真实临时文件、后台 worker 和严格 Bukkit 代理做单元测试，没有启用服务器结算。

## 配置与服务

```yaml
integrations:
  allow-real-settlement: false
  settlement-execution-provider: ''
  settlement-execution-policy: ''
```

启用需要严格布尔值及两个精确插件名，不能选择 StarGenesis 自身。指定插件分别通过 Bukkit ServicesManager 注册 `IdempotentSettlementPort` 和 `SettlementExecutionPolicy`；主机不自动寻找替代 provider、不按服务优先级消除歧义。未找到、重复注册、插件停用或已观察到注册替换时拒绝相关操作。每项后台请求独立固定注册，观察到失效后同一请求不可恢复使用该句柄；新请求须重新检查。

`SettlementExecutionPolicy` 继承 `SettlementAuthorizer`，另提供 `currentTick()`。它负责验证完整交易、原始 permit、双方身份及当前卖方同意、土地、库存和部署策略。所有方法在结算 worker 调用；策略/资产插件需自行正确调度世界访问，不可在 worker 直接访问 Bukkit 玩家库存。时间必须与持久请求和 permit 共用可跨重启的可信时间域；不能采用玩家输入的当前 tick 或随服务器重启归零的 uptime。`expires-at` 是该域中的截止值，由策略审核，命令不接受“当前时间”参数。主机拒绝负数及同一次请求内倒退的策略时间，并在新副作用/首次保存前复查有效期；跨请求、跨重启的时间连续性仍是策略合同。

独立权限 `stargenesis.settlement.execute` 默认 `false`。OP、inspect、review 权限不能替代它；玩家拥有该权限仅允许提交，不代替交易授权。仅接收当前在线玩家所属区域上的命令，actor/buyer 固定为该连接 UUID。推进仅限原交易 actor。控制台和 RCON 不执行资产操作。

配置启用不证明 provider 就绪或已验收：`execution-status` 和诊断 `status` 只报告配置状态。实际服务检查发生于后台请求；关闭配置不创建执行 worker 或执行仓库，也不发现服务。既有独立诊断仓库仍按其生命周期初始化。

## 命令与重试

下表命令前缀均为 `/genesis settlement`。

| 命令 | 行为 |
|---|---|
| `execution-status` | 查看入口是否配置启用，不探测资产服务 |
| `begin <saga-uuid> <seller-uuid> <credits> <item-id> <count> <expires-at>` | 校验授权后原子保存 PREPARED 和原始资产/历史绑定，不扣款 |
| `advance <saga-uuid> <revision>` | 对该持久 revision 至多推进一个阶段；先查幂等记录再考虑外部副作用 |
| `execute-result <receipt-uuid>` | 领取该连接的结果快照，不重做交易 |
| `execute-cancel <receipt-uuid>` | 请求取消排队/运行中的工作，不回滚已发生的外部操作或保存 |

credits 为 1–1,000,000,000 的整数单位，count 为 1–64；物品 ID 使用已有有界 namespace:item 合同。UUID 必须完整，revision 为非负整数，命令总参数字符数至多 1024。不从模拟分数或虚拟库存推导真实资产。

相同 begin ID 和完整参数可返回原快照；修改参数复用 ID 拒绝。advance 必须携带调用者看到的 revision：小于当前 revision 只返回当前已保存快照，不执行下一阶段；大于当前 revision 拒绝；相等时才推进。**丢失响应或不确定结果时，保留原 saga ID、请求参数和原 revision 重试。** 明确继续下一阶段时才采用新快照中的 revision。终局、精确 begin 重试及旧 revision 读取仍须核对当前权限和 actor，但不发现资产/策略服务。

新建保存原始 permit/request 和 schema-v3 绑定；既有 v4 迁移审计由仓库继续保留。没有绑定的 v1/v2 不允许执行，不根据在线 provider 补认历史。查询 APPLIED 恢复已发生的结果，即使原授权过期或当前策略离线也不会再扣款；查询 UNKNOWN 进入人工复核，调用 INDETERMINATE 保持原快照。交付失败后以原交易与绑定执行补偿，不需要新的交易许可或策略时钟。缺少当前策略时，不允许新增付款或交付。

外部副作用成功后响应丢失、本地保存失败、权限撤销或 provider 注册变化，会保留可按原幂等键查询的状态；下一次先查询，不能盲目重试资产动作。读到已保存快照不证明尚在运行的外部操作已结束。原有恢复合同见 [SETTLEMENT_PROVIDER_CONTRACT.md](SETTLEMENT_PROVIDER_CONTRACT.md)。

## 队列、权限与关闭

执行服务使用一个串行后台 worker，生产队列容量 32；命令另限制 32 项请求/结果、每玩家 UUID 8 项。完成的结果保留 60 秒，并且 runnable 已真正排空后才释放额度；取消结果不提前释放尚占队列的任务。重新连接不能绕开 UUID 额度，结果领取仍绑定原 Player 连接。每行回复重新检查权限、在线身份和所属区域，不回显策略错误、文件路径、permit 或外部 provider 文本。

排队及 saga 锁等待计入 30 秒启动期限。每次区域权限等待最多 5 秒，迟到、重复、退役回调不能发布新许可。磁盘、provider 和可信策略调用均在 worker；玩家权限在捕获的 EntityScheduler 上检查。服务取消和关闭唤醒等待，已进入保存步骤的成功仍返回实际已保存结果。服务结果的 CompletionStage 不具有 Bukkit 线程归属，不得在区域线程 join；取消结果副本不取消工作，使用 Submission.cancel。

执行 worker 持有 `settlements/.execution/.worker.lock`，与复核的根目录 lease、诊断的 `.diagnostics` lease 并存；实际结算仍共享同一个根仓库、相同 saga JVM/OS 排他锁。锁覆盖读取、授权、外部查询/操作和保存。启动失败清理已打开的 worker，关闭依次停止执行、复核、诊断。外部调用不响应中断时，其 worker 与目录 lease 保持至真实退出；取消不能强制中断或回滚外部系统。

这些权限/注册/时间前后检查没有建立跨插件原子授权 lease，无法检测检查之间发生又完全恢复的变化。资产 provider 必须遵守原子持久幂等、完整 payload 绑定、操作 lease、权威与历史连续性的完整合同；可信策略必须自行保证其授权语义。实际 provider、Paper/Folia 调度和部署环境故障验收仍暂缓。

## 开发验证

新增 49 项测试：真实文件/worker 验证逐阶段推进、旧 revision 重试、离线历史恢复、交易授权与时钟、取消/关闭/超时、权限和连接撤销、服务注册与绑定变化、写盘失败及外部成功后丢失响应；控制器验证严格配置、默认关闭、命令、结果隔离、逐行回复、配额和三 worker 生命周期。最终 Java 21/25 分别独立编译五个默认模块，各运行同一 360 项相关测试、27 份报告，保留此前 311 项用例。首轮异常包装断言失败和中间修正误配的失败均保留，详见 [证据](evidence/p9/execution-entry/summary.json)。此处为相关单元测试，不是当前全套 Maven verify、真实服务器或阶段验收。

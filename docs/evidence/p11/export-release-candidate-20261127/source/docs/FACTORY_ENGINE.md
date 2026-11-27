# P6 四人虚拟工厂核心 v2

`FactoryWorld` 位于 `stargenesis-sim`，固定四个不同 `AgentId`，所有状态归构造线程拥有。它提供模拟订单竞价、共同贡献组件、赢家交付、生产配方和虚拟工位，不读取 Bukkit、Minecraft 世界、玩家真实背包或经济插件。

## 订单与账本

每个成员以有限初始库存加入，团队 treasury 持有有限模拟信用。创建订单时，创建者指定所需组件数、最高奖励、竞价时长和交付窗口；奖励先从 treasury 转入订单 escrow。订单最多 64 个，交付需求不超过四名成员的初始组件总量。

每位成员对一个订单只能提交一个总价，价格不能超过托管奖励。四人都竞价时立即结算，否则在竞价截止步结算。最低价格中标，同价按 `AgentId` 的稳定字典序决胜。无人竞价的订单取消，奖励退回 treasury。

授标后，任一成员可以把组件转入订单共享缓冲区。只有中标者能交付；缓冲量达到订单需求后，所需组件转入虚拟客户账户，中标者获得报价，奖励余款退回 treasury。超出需求的组件按成员 ID 顺序分配消耗量并退回贡献者。交付窗口结束仍未交付时，订单失败，托管奖励和全部组件贡献返还。

模拟信用与组件/原料分别由账本和工厂质量平衡校验。每名成员初始获得 24 个组件、8 个矿石和 16 个聚合物。矿石质量权重为 2，聚合物和组件权重为 1。配方构造时验证输入质量等于输出组件量；生产完成在单个检查点状态变更中转化原料，不额外铸造物质。订单创建不铸造奖励，贡献/交付只在虚拟账户间转移。玩家输入使用 `(world, tick, member-index, action-sequence)` 生成证据键；重复贡献和生产操作不会重复扣款或排队，证据历史不会逐出。竞价平局、订单遍历、退款和库存分配都使用稳定顺序。

## 配方与工位

每名成员有一个持久虚拟工位，同一时刻最多运行一个有限批次任务。`factory:frame` 每批消耗 1 矿石和 2 聚合物，经过 2 tick 产出 4 组件；`factory:plate` 每批消耗 1 矿石和 1 聚合物，经过 1 tick 产出 3 组件。每条配方最多排入 8 批。排队会先把原料移入工位，取消会退回原料，完成后组件留在工位库存，领取时才转入成员虚拟库存。

```text
/genesis factory station status
/genesis factory station queue <recipe-id> <action-sequence> <batches>
/genesis factory station cancel <action-sequence>
/genesis factory station collect <action-sequence> <amount>
```

`station status` 显示成员原料、工位库存、运行配方和完成 tick。排队/取消结果按成员动作证据持久化；失败材料检查同样占用动作序号，重试必须复用原参数。逻辑步完成配方后再推进工厂状态，工位任务在检查点内恢复。

## 检查点

`FactoryCheckpoint` 包含四人场景设置、tick、订单与竞价状态、每位贡献者的数量、完整资源账本、转账幂等历史、竞价与生产证据、工位任务和状态哈希。`FactoryCheckpointCodec` 使用 magic、格式版本 2、严格有界字段及 UTF-8 编码，最大 2 MiB；恢复会验证成员、订单 escrow、共享缓冲区、原料质量平衡、工位任务和证据归属。v1 文件先用旧字段计算 SHA-256 状态哈希，再迁移成 v2；迁移工厂不会获得新版本的初始原料。

Paper 命令服务只维护编码后的恢复值，每个变更先恢复到临时 `FactoryWorld` 执行，再编码校验并写入 `<plugin-data>/factory-v1.checkpoint`。账本、组织名册、目标回执和事务日志共用一个 `FactoryStorage`。POSIX 文件系统上先确认父目录和存储目录持久化，再强制刷新同目录临时文件、原子替换目标、强制刷新目标所在目录，全部成功后才更新内存状态和报告成功。首次创建目录遵循父目录先落盘、再创建子目录的顺序。服务启动时拒绝超限、截断或哈希无效的检查点，不会自动创建替代工厂。所有命令动作在 Paper/Folia 全局调度器上串行处理，检查点 I/O 同步执行且单文件上限为 2 MiB。

路径检查、权限、临时文件写入或提交前目录刷盘失败时，记录未提交，修复后可在同一服务中重试。明确不支持原子移动时拒绝提交，不降级为普通移动。原子移动/日志删除抛出其他异常，或变更后的目录刷盘失败时，磁盘上可能已经出现新记录；四种存储共同暂停，禁止旧缓存继续读取或覆盖记录。具体恢复流程见下文。非 POSIX 文件系统跳过目录刷盘，不承诺同等目录持久性；故障注入与进程恢复均不能替代机器断电验证。

工厂服务在提交全局调度前统一检查玩家准入：本地命令、组织菜单查询和已验签的远程操作共享同一 UUID 额度，每人最多 4 个、整个服务最多 256 个未完成请求；每人突发 8 次、每秒补充 4 次。最多保留 4,096 个身份桶，空闲 60 秒且没有未完成请求时才回收，控制台命令也受有界队列约束。等待满 30 秒仍未开始的任务不读取菜单、不恢复事务、不写入账本或回执；停服后跳过尚未开始的任务。本地操作显示重试提示，菜单查询被拒绝后仍可重新打开。

目标工厂准入独立于源服务器的新提交额度和传输载体额度。远程请求被目标准入拒绝或排队超时时，不产生终止响应或去重回执，源端继续携带原请求 ID、原参数重试；工厂存储可用时，已经完成的回执仍可直接返回。工厂包没有竞技包的 30 秒有效期，此处限制的是单次目标排队时间，不改变既有持久重试、动作序号或预期 tick 的语义。这些节点内额度不构成跨服务器反作弊身份保证。

玩家通过 `/genesis factory identity` 查看 UUID。组织所有者可先创建开厂前名册并管理成员：

```text
/genesis factory org create <name>
/genesis factory org menu
/genesis factory org status
/genesis factory org add <uuid>
/genesis factory org remove <uuid>
/genesis factory create
```

组织名是最多 32 个字符的小写 ID。创建者自动成为所有者，名册最多四人，所有者不能移除成员资格。只有所有者可以调整名册或从完整名册创建工厂。`org menu` 显示成员和在线可邀请玩家，开厂前所有者可点击加入或移除；命令仍可按 UUID 管理离线成员。Paper/Folia 上的菜单操作经过服务器服务复核所有者身份，并使用与命令相同的全局串行调度和原子保存。名册以 SHA-256 校验的有界二进制检查点原子保存到 `factory-organization-v1.checkpoint`，启动时拒绝损坏文件。工厂创建后名册冻结，避免替换成员破坏账本账户、订单历史和恢复哈希。原有 `/genesis factory create <uuid-1> <uuid-2> <uuid-3> <uuid-4>` 仍可在没有组织名册时使用。每个服务器只允许一个工厂。默认每名成员有 24 个虚拟组件，treasury 有 1,000 虚拟信用，场景最多运行 72,000 tick 并保存最多 64 个订单。

```text
/genesis factory status
/genesis factory orders [page]
/genesis factory order <id> <components> <reward> <auction-ticks> <delivery-ticks>
/genesis factory bid <id> <action-sequence> <price>
/genesis factory contribute <id> <action-sequence> <amount>
/genesis factory fulfill <id>
/genesis factory advance <expected-tick> <1-100>
```

## 跨服成员操作

一个服务器持有组织名册和唯一的 `factory-v1.checkpoint`。受信 peer 上的四人名册成员可以用 `/genesis factory remote <server-id> <factory-command...>` 在目标服务器查询或操作该工厂，例如：

```text
/genesis factory remote hub_a status
/genesis factory remote hub_a orders 2
/genesis factory remote hub_a bid factory:frame 12 20
/genesis factory remote hub_a station queue factory:plate 13 2
```

远程允许 `status`、`orders [page]`、`bid`、`contribute`、`fulfill`、`advance` 和 `station` 操作。工厂创建、订单创建及组织名册管理仍须在工厂所属服务器执行。目标服务器再次核对玩家 UUID 是否属于四人名册，所有虚拟资源仍只存在该工厂的唯一账本中。

此通道复用 [P4 代理配置](PROTOCOL_ENGINE.md#跨服务器代理) 的 BungeeCord 兼容转发和 peer 专属 HMAC 密钥。两端须启用 `protocol-relay`、互相列为受信 peer，并单独设置 `factory-relay.enabled: true`；协议私信 relay 保持关闭时，不能启动工厂 relay。客户端不需要协议芯片。源服务器持久保存请求并每 5 秒重试，目标服务器在执行前持久登记请求 ID，执行后保存响应。重复请求会返回已保存响应；相同请求 ID 携带不同命令会被拒绝。源发件箱和目标回执各有 4,096 条上限，容量耗尽时拒绝新请求且不逐出旧去重记录。插件消息通过在线玩家承载，因此两端都需要在线玩家以发送请求和响应。

`f17a7f4` 的源端 `factory-relay/outbox` 增加 POSIX 父目录及提交后目录刷盘，收到响应后删除原包也须完成目录刷盘才能向玩家报告结果。创建/删除结果不确定时暂停工厂发件箱，阻止继续派发和清理，提示管理员修复存储并重启后先查询原请求结果；已排队的传输仍可能完成。提交前故障保持可重试。详细恢复步骤及非 POSIX 边界见 [共用发件箱存储](PROTOCOL_ENGINE.md#投递)。源端发件箱与本次补齐的目标工厂存储各自拥有暂停状态；两者都不构成整机断电或性能验收。

HMAC 证明数据包来自配置的 peer 服务器，不提供个人玩家签名。源端只从有 `stargenesis.factory` 权限的在线玩家命令生成请求，目标端再次核对该 UUID 属于工厂名册；配置 peer 的管理员仍位于跨服身份信任边界内。

```yaml
factory-relay:
  enabled: true
```

每个远程请求先在临时模拟副本执行，再将请求 ID、命令摘要、原检查点摘要、完整目标检查点和响应写入 `factory-relay/transaction-v1.checkpoint`。事务日志有大小上限和 SHA-256 校验。提交顺序为事务日志、`PENDING` 回执、工厂检查点、`DONE` 回执、删除事务日志；POSIX 上每一步均在对应目录刷盘完成后才执行下一步。启动及每个后续工厂命令首先恢复未完成事务，读取前完成目录刷盘。恢复只接受原检查点或已提交目标检查点，状态冲突会阻止继续修改。完成回执按请求 ID 返回原响应，工厂 tick 后续变化也不会重放已完成的资源操作。

## 工厂存储暂停与恢复

同一工厂服务内任一账本、名册、回执或日志提交结果不确定时，四者共同暂停，直至重启。后续本地命令和名册菜单显示“工厂存储已暂停，操作结果待确认”；菜单不返回旧名册，已缓存的远程完成回执也不绕过暂停。远程目标不发送终止响应，源端保留原请求并继续重试。暂停不回滚已经可见的磁盘记录。

管理员应按以下顺序恢复：

1. 保留 `factory-v1.checkpoint`、`factory-organization-v1.checkpoint`、`factory-relay/inbox-v1.checkpoint` 和 `factory-relay/transaction-v1.checkpoint`，以及源端原请求和错误日志。先停止服务器，再修复存储空间、权限、路径或底层 I/O 故障；不要删除回执或事务日志来解除暂停。
2. 重启服务器。启动会先刷写可见目录、读取回执并恢复事务；已提交账本只补全回执和日志清理，未提交账本按日志提交一次。恢复遇到损坏、冲突或仍不可用的存储会拒绝启用，不会自动重建工厂。
3. 恢复后先查询原工厂状态、tick、工位与原请求结果。远程重试保留原请求 ID 和参数；本地操作结合原预期 tick 和动作证据核对，不能把“结果待确认”当作“未执行”。

`FactoryStorageDurabilityTest` 覆盖五个事务提交点在操作前抛错、操作完成后抛错和目录刷盘失败，以及本地账本/名册写入后跨存储、缓存回执和菜单的暂停。真实 Linux syscall 验证使用打包插件，另外检查提交顺序、提交前重试、明确不支持原子移动及重新启动恢复：

```sh
python3 -B scripts/factory_storage_durability_faults.py \
  --java /path/to/jdk/bin/java \
  --plugin-jar stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar \
  --directory .work/factory-durability-new-run
```

该脚本需要 Linux、`strace` 和全新的测试目录，只操作自身 JVM 和目录。脚本在正常轨迹中定位待注入的提交点，并复核实际注入位置；它不验证 Minecraft 内直接发生 fsync 故障时的提示、非 POSIX 系统或物理断电。存储 I/O 仍同步执行，新增目录刷盘的延迟须另行测量。

## 历史故障与代理验证

2026-11-25 后续路径检查覆盖运行中的写入口：账本、组织名册和回执保存前要求已有目标是普通文件，拒绝可读/悬空链接及目录替代；读取、保存和 WAL 准备/恢复先校验插件数据目录与 `factory-relay` 是普通目录。明确缺失仍允许首次初始化，访问错误继续向上传播。目录或记录检查失败不发布缓存变更，回执失败保留 WAL 与源请求，路径修复后可完成原事务并去重。检查的是这些应用拥有的目录及记录，未声称抵御任意祖先目录篡改或全部并发文件系统竞态。

新增 17 项、定向 63 项、Java 21/25 各 654 项和每 JDK 28 项签名互操作/mTLS 检查通过。`protocol_proxy_smoke.mjs --factory-path-checks --factory-state-faults --factory-admission --relay-submissions` 在 Paper/Folia 各通过 50 项检查：13 项名册/账本/relay/回执链接与修复重放检查，加原 37 项准入和提交故障回归。两端 28 份快照和 24 条最终回执独立解码、工厂状态哈希与物质/信用守恒复核通过；最终 tick 5、源成员 28 组件，与正常七步命令重放及前一实服场景字节相同。协调、worker 和 12 个服务 JVM 全部退出，100 文件与便携审计见 [storage-paths-20261125.json](evidence/p6/storage-paths-20261125.json)。该构件没有性能结论；共享主机、离线客户端和目标进程 SIGKILL 不计真人、隔离性能或物理断电验收。

共用的工厂/竞技命令发件箱及协议发件箱又补齐三层目录类型检查：插件数据目录、relay 目录和 outbox 均拒绝可读/悬空链接，删除拒绝记录链接与目录替代物。故障不会把原请求当作已确认；恢复后仍重试原包，不修改请求身份或期限。实现 `46e7569`，新增 45 项、双 JDK 各 699 项通过；两端工厂各 64 项，38 条最终回执独立复核，最终存档与历史正常重放一致。跨三类 relay 的证据统一记录在 [relay-storage-paths-20261125.json](evidence/p4/relay-storage-paths-20261125.json)。

2026-11-24 故障注入测试覆盖工厂检查点写入失败、检查点成功但回执写入失败、恢复后推进 tick、状态冲突和日志损坏。已有 v1 工厂、组织和回执格式继续读取。旧版 `PENDING` 回执缺少事务日志时无法判定副作用是否已提交，自动重试返回需要管理员核查的请求 ID。

2026-11-25 修复读取边界：旧实现使用 `Files.exists`，目录不可遍历时会把已有账本、名册、回执和事务日志误判为不存在；空回执缓存随后写入会丢失原去重记录。现在仅首次元数据查询的 `NoSuchFileException` 表示缺失，其余读取错误向上传播，阻止工厂服务启动或继续操作。记录必须是普通文件，读取时拒绝末级符号链接；文件大小、打开后的大小和实际读取字节数均有上限，检查后文件消失也作为错误处理。工厂及竞技共用的命令发件箱采用相同读取规则。原子替换、存档格式和事务恢复顺序保持兼容；此修复不增加机器断电耐久性保证。

新增 26 项回归覆盖五类记录的目录权限、文件权限、可读及悬空符号链接和目录替代，并验证服务拒绝启动、权限恢复后完成原事务且后续写入仍保留旧回执，以及检查后增长、替换为链接和消失。Java 21/25 各 518 项全仓测试和各 28 项签名互操作/mTLS 检查通过，Node 49 项通过。实服脚本的 `--factory-state-faults` 另加入事务已准备时移除 relay 目录遍历权限的启动拒绝检查，再继续原有回执写入故障和精确恢复流程。

该修复构件已通过 Paper/Folia 工厂各 37 项及共用发件箱的竞技各 41 项实服回归，共 156 项。两端工厂最终字节与七步正常命令重放及修复前同场景一致：tick 5、源成员 28 组件、无未完成工位。2 个准入原包、20 条最终 DONE 回执及 6 个竞技原包独立复核通过；全部相关测试进程已退出，86 个源码、日志、存档与构建记录及便携审计见 [storage-access-20261125.json](evidence/p6/storage-access-20261125.json)。该构件没有性能结论。

2026-11-25 在本机 Paper/Folia 双后端、Velocity 3.5.1-615、四名工厂成员和一名非成员离线客户端上，各通过 22 项检查。真实远程生产命令先持久化事务和 `PENDING` 回执，再用 POSIX 目录权限阻止工厂检查点写入；连续重试没有提前响应成功，旧账本、事务和源端发件箱保持不变。保持故障时仅对测试目标 JVM 执行 SIGKILL。第一次重启改为阻止回执目录写入，使目标账本提交成功而回执完成失败；插件按预期拒绝启用，原事务和 `PENDING` 回执保留。解除故障再次启动，恢复接受已经提交的目标账本、补全原回执并清除事务。随后推进 tick、领取产物、重放原生产与领取包，检查点字节不变，没有重复扣料或领取。摘要及全部生命周期日志见 [commit-boundaries-20261125.json](evidence/p6/commit-boundaries-20261125.json)。

复现时给 `scripts/protocol_proxy_smoke.mjs` 提供正常的 server/Velocity/plugin JAR、已引导运行库目录、空测试目录、结果路径和空闲端口，并加 `--factory-only --factory-state-faults --accept-eula`；`--kind paper|folia` 选择服务端。写权限故障要求非 root POSIX 用户。测试仅使用本机独立目录和自身启动的 JVM，保留默认关闭的真实结算。该证据覆盖进程崩溃及两处提交边界，不证明机器断电耐久性，也不代替真人或隔离性能验收。

`--factory-admission` 在同一工厂代理场景中增加目标准入验证：受信控制台夹具混合提交 2,000 次本地、peer 与菜单请求；随后占用目标玩家额度，让真实客户端发送的签名生产包经过 Velocity 多次重试，检查原发件箱、账本和回执保持不变，并在释放后完成原请求。也检查本地推进与菜单的拒绝提示、其他成员查询及菜单重新打开。该选项可与 `--factory-state-faults` 同用；夹具仅用于测试服务器。

2026-11-25 目标准入构件 Java 21/25 全仓各 474 项、每 JDK 28 项签名互操作/mTLS、Node 49 项通过。Paper/Folia 各 35 项检查同时覆盖发送端准入、目标准入及上述持久化故障恢复；两个原始生产包独立验签，最终回执的请求摘要和 DONE 状态独立解码复核通过，全部自有测试进程退出。构件、源码、日志和 44 个文件的哈希清单见 [target-admission-20261125.json](evidence/p6/target-admission-20261125.json)。该共享主机证据不含此构件的性能结论。

`fulfill` 本身也支持恢复后重复调用：已交付且调用者仍是中标者时返回成功，不再执行账本转账。`FactorySessionTest.fulfillmentRetryAfterCheckpointRecoveryDoesNotChangeTheLedgerAgain` 覆盖了检查点恢复、重放交付和检查点不变断言。该单元测试验证模型层恢复行为，不能替代进程在 Paper 持久写入与 relay 回执写入之间被强制终止的验收。

竞价/贡献/工位操作命令要求每个成员提供 0 到 250,000,000 范围内的未使用 `action-sequence`。同一 tick 使用相同序号和参数可安全重试，参数冲突会被拒绝；推进 tick 后相同序号代表新动作。推进命令要求填写当前预期 tick，保存成功后的重试会因 tick 不匹配而拒绝，避免重复推进。逻辑步由成员手动推进，不依赖后台计时任务。

最多保存 64 个订单、每个工厂最多 4,096 条账本尝试、4,096 条首次生产证据及 256 条首次竞价证据。自动结算、原料转移和取消会在写入前检查完整证据容量与序号预算，容量耗尽时操作失败且不留下部分退款或付款。

## P6 尚缺

当前纵向实现覆盖开厂前组织创建/成员变更与持久名册、开厂后冻结、共享订单竞价、虚拟组件交付、生产配方与工位、组织 Inventory 管理菜单、Paper/Folia 命令入口、单服务器原子检查点及经受信 peer 转发的跨服成员操作。离线 Mineflayer 客户端已在 Paper/Folia 验证组织菜单的权限、成员加入/移除、所有者保护和名册冻结，也验证两种配方、手动推进、工位领取、正常停服重启和确认保存后的强制进程终止恢复，证据见 `docs/evidence/p6/paper-production-result.json` 与 `folia-production-result.json`。Java 21 测试覆盖完整 72,000 tick 场景并每 10,000 tick 及终点执行编码/恢复，共 8 次，状态哈希和质量账本一致。2026-11-24 两端各 11 项 peer relay 检查保留为历史证据；2026-11-25 两端各 22 项检查补齐上述提交前后故障、重试和进程崩溃恢复。仍缺真人四人联机、机器断电和更长时间故障验收。模拟信用、组件与原料不能兑换真实库存或经济余额，P6 仍处于开发中。

2026-11-27 发件箱持久化构件 `f17a7f4` 的双 JDK 构建、原生 syscall 故障及六组 Java 21 代理回归均已完成；原始证据、独立解码和限制见 [relay-durability-20261127.json](evidence/p4/relay-durability-20261127.json)。

2026-11-27 目标工厂持久化构件 `88468e6` 已完成双 JDK 各 955 Maven、135 Node/签名/mTLS、20 syscall 场景，以及 Java 21 Paper/Folia 工厂代理各 77 项。独立复核 238 份原生记录、40 次重启、118 份代理快照和 24 个包；141 个记录 PID 均已退出。984 文件清单与便携审计见 [factory-durability-20261127.json](evidence/p6/factory-durability-20261127.json)。此批不包含直接游戏内不确定 fsync、物理断电或当前构件性能验收。

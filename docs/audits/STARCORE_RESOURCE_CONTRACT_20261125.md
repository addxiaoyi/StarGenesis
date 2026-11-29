# StarCore 国家资源结算契约复核

2026-11-25 对固定提交 `f1ffcf83473c6d3c3eb1e03fd76d8d5cdb7e0524` 的源码复核结论：新增持久资源回执有助于单国家扣减恢复，但仍不能直接实现 StarGenesis 当前的双国家原子转移 SPI。`integrations.allow-real-settlement` 继续关闭。

本次通过 `git show <commit>:<path>` 读取 Git 对象，保留上游工作区中正在进行的开发。没有构建、运行上游测试、固定发布 JAR 或执行第三方实服联调。证据中的 8 个源码记录包含 Git blob ID、完整源码 SHA-256 和有原行号的摘录，见 [源码证据](../evidence/p9/starcore-resource-contract-20261125.json)。StarGenesis 比较基准为实现提交 `547e273`；原 [P0 审计](STARCORE.md) 仍对应其历史提交。

## 已有契约与缺口

| 边界 | 固定上游源码 | StarGenesis 当前要求与结论 |
|---|---|---|
| 原子范围 | `NationResourceTransactionService.TransactionRequest` 只有一个 `nationId`、资源数量映射、category 和 description；操作为 `CONSUME` / `GRANT` | 一次请求绑定源国家、目标国家、资源、数量、类别、描述和权威域，并原子提交两侧变化及回执。当前接口没有对应操作 |
| 持久不足决议 | `settle` 默认拒绝；原生 `ResourceModule` 以 `CONSUME` 和 terminal-decline 路径保存成功或库存不足决议。`supportsDurableSettlements` 默认 false | 能力需逐提供者确认。该能力声明不能推导为跨国家原子转移能力 |
| 回执读取 | `settlementReceipt` 包括库存不足决议；原生 `transactionReceipt` 只保留 `APPLIED` | 回执存在不等于成功。只能按准确参数、方向及终态判定；单侧扣减回执不能证明目标已入账 |
| 未执行证明 | 返回 `Optional.empty()` 没有承诺“之前的请求不会稍后完成” | `NOT_APPLIED` 必须证明没有副作用且旧请求不能再完成；单纯缺失回执、断连或超时只能保持 `UNKNOWN` |
| 权威域 | 请求/回执没有 `authorityDomainId` | StarGenesis 持久 provider ID 包含权威域摘要；域检查必须与两侧变化原子执行，不能只在调用前读取一次 |
| ABI | 根入口保留 `service(Class)` 与 `resourceService()`；提交的 ABI 表包含 `ResourceService`，不含 `NationResourceTransactionService` | 上游兼容文档明确动态服务需单独审查。根 ABI 检查通过不能代替这个服务的版本与语义保证 |
| 业务授权 | `TransactionRequest` 没有 initiator 参数 | 需要另行实现和验证发起人、来源国家及目标操作的授权边界；成员身份不是任意库存操作许可 |

上游接口位于 `src/main/java/dev/starcore/starcore/module/resource/NationResourceTransactionService.java`：请求与回执在 41–105 行，能力和查询方法在 118–144 行。原生提交/查询路径位于 `ResourceModule.java:795–935`；服务注册/注销在 522/555 行。所有行号只对应上述固定提交，便携摘录保留原行号。

例如从 A 向 B 转移 10 单位资源，依次调用 `settle(A, 10)` 和 `grant(B, 10)`，在第一次持久提交后崩溃会留下 A 已扣减、B 尚未入账的状态。现有 saga 把一笔 transfer 当作一次原子 provider 操作；把这两个调用藏在 adapter 内会引入没有被现有状态机表示的中间状态。反向补偿也不能只依据第一笔回执直接认定整笔转移已成功。

`settle` 持久保存不足决议与旧 `consume` 路径不同。旧 `consume` 在资源不足时可直接返回而不保存该失败；后续补足资源可能改变同一 ID 的结果。即使未来改造为分步协议，也必须逐操作确认查询语义，不能把这两个方法当作等价实现。

## 后续实现边界

沿用现有 SPI 时，需要先取得明确支持双国家原子转移、参数绑定的持久回执、权威域固定和无迟到副作用证明的上游公开契约，再固定发布构件与哈希。当前 POM 的 `1.0.0` 和本地“该提交无 tag”结果都不能证明发布状态；本次没有查询发布服务。

若选择在 StarGenesis 内编排单侧扣减与发放，必须先重新设计显式保管/待入账状态、每步幂等键、拒绝与补偿决议、查询不明时的处置及总量守恒，再建立新存档迁移和故障证据。这属于新的结算协议，不能作为现有 provider 的薄封装接入。

生产 adapter 的验收至少需覆盖：相同 ID 不同参数冲突、库存不足后补足仍保持原终态、提交成功但响应丢失、查询期间停用/切换提供者、权威域变化、源或目标权限撤销，以及两侧与回执的崩溃恢复。Paper/Folia 的线程和服务生命周期证据须分别获得；本次源码复核没有完成这些验证。

2026-11-27 10:24:31 UTC 再次通过 GitHub 连接器只读复核 `main`、releases 和 tags，结果仍为同一 main、空发布列表及仅有 `latest`。未找到满足原子双国/领域绑定契约的固定发布版本，真实结算继续关闭。见 [复核证据](../evidence/p9/upstream-release-recheck-20261127-1024.json)。

2026-11-27 13:03:17 UTC 再次只读复核，`main` 仍为 `f769e62799e769a18fe51305b545869a17f80cd1`，releases 为空，tags 仅有原 `latest`。与 10:24 的记录一致；未取得新的生产 API 或发布构件，其他分发渠道不在本次查询范围。见 [13:03 复核证据](../evidence/p9/upstream-release-recheck-20261127-1303.json)。

2026-11-29 通过 GitHub 连接器再次只读复核上述三个端点，`main`、空 releases 和唯一 `latest` tag 均未变。尚未找到满足 P9 契约的固定发布构件；其他分发渠道不在查询范围，真实结算继续关闭。见[本次证据](../evidence/p9/upstream-release-recheck-20261129.json)。

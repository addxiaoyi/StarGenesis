# 结算复核命令

复核对已保存的`MANUAL_REVIEW`交易查询付款、交付、补偿三项外部历史，并原子保存复核记录与后续状态。它不调用外部`apply`，不会扣款、发物品、退款或创建交易。若结果要求补偿，只记录`COMPENSATION_REQUIRED`；资产执行另由默认关闭的 [执行主机](SETTLEMENT_EXECUTION_COMMANDS.md) 处理。

## 配置和提供方

默认配置为：

```yaml
integrations:
  allow-real-settlement: false
  enable-settlement-review: false
  settlement-review-provider: ''
```

`enable-settlement-review`必须是布尔值。显式设为true时，还需填写精确、区分大小写的provider插件名（1–64个ASCII字母/数字/下划线/点/连字符，不能选择StarGenesis自身）。该插件须通过Bukkit `ServicesManager`注册共享的`IdempotentSettlementPort`类型，并满足`SETTLEMENT_PROVIDER_CONTRACT.md`的后台查询、幂等历史、权威连续性与操作lease合同。插件名只是管理员的选择条件，不是来源认证或已通过审计的证明。本次没有实现真实StarCore资产provider或改变部署中的配置。

未启用复核时不打开复核worker、不发现provider。启用后启动worker，provider在每项实际复核需要外部查询时才解析，因此provider暂缺不阻止只读诊断或已保存审核的幂等重试。只接受指定插件的唯一启用注册，忽略其他插件的优先级；缺失、重名多注册、停用或旧adapter缺少连续性声明时拒绝新复核。实际提供方需依赖StarGenesis提供的共享API，不能把另一类加载器中的私有接口副本当作注册类型。

每项请求固定一个精确注册对象，查询和descriptor回调前后检查它仍存在且启用。观察到撤销或替换后，本请求永久失效，即使随后恢复原对象；新请求重新解析。替换为同一个provider对象的新注册也拒绝。前后检查不能检测两次检查之间发生且恢复的变化，真实adapter内部仍须持有操作lease。原coordinator另外检查整个`RecoveryDescriptor`和存档中的原始绑定，不能用新provider接管旧资产或丢失的历史。

## 玩家命令

仅在线玩家可用，必须显式取得`stargenesis.settlement.review`，默认false；OP和`stargenesis.settlement.inspect`不自动授予复核权。使用者还必须独立于交易的actor、buyer和seller。控制台/RCON没有可绑定的独立玩家审核身份，本入口不接纳它们。

```text
/genesis settlement review-status
/genesis settlement reconcile <saga-uuid> <review-uuid> <revision> <logical-tick> <case>
/genesis settlement reconcile-result <receipt-uuid>
/genesis settlement reconcile-cancel <receipt-uuid>
```

`review-status`只报告是否配置了入口，不查询provider，也不证明provider当前可用。审核员先用诊断信息确认saga和预期revision，选择新的完整review UUID并记录case；逻辑tick是显式审计输入，不是自动推断的当前服务器tick或墙上时间。它须为非负long，不能小于该saga已有审核的最后tick。case为1–256个不含控制字符的UTF-16字符，可以含空格。命令参数合计最多1024个UTF-16字符，UUID、revision、tick与参数长度均先校验。

提交使用实际Player的UUID，不接受指定其他审核员或期望资产结果。它立即返回随机receipt UUID，不等待磁盘或provider；玩家用`reconcile-result`领取进度/结果，没有异步消息写入旧连接。领取在玩家所属区域执行，逐行核对插件、在线连接和当前权限。结果最多3行，只包含固定文本、UUID、revision和状态；底层异常与磁盘路径不直接展示。补全只显示四个固定命令，不枚举saga、审核、结果编号或provider。

每服务最多32项请求/结果，每玩家UUID最多8项；重连不重置额度，检查和占槽处于同一临界区。正在排队/运行的请求持续占槽；完成或取消后结果至少保留60秒，领取不提前释放。取消结果可以先完成，但对应任务仍可能留在队列；只有任务实际被worker处理、完成回调返回，或worker完全停止后，后续提交/领取/取消才清理已过期结果。原连接之外的Player（包括重连后的同UUID）不能领取或取消旧receipt。关闭清空结果索引，不能由结果编号丢失推断持久写入失败。

请求从准入起有30秒开始期限，使用单调时钟，包含排队和等待saga锁的时间。worker取出请求后、取得锁前及取得锁后读取记录前都检查期限；达到30秒即拒绝开始，包括返回已保存审核的幂等重试。没有独立计时器提前移除阻塞队列中的请求，超时结果须等worker到达检查点才产生，期间继续占用额度。已经开始读取/查询/保存的请求不因这30秒期限中断；每次权限等待仍独立受5秒上限约束，慢provider和磁盘调用不承诺强制超时。

`reconcile-cancel`只接受原玩家连接且重新检查当前复核权限；无效、过期和其他连接的编号得到相同回复。它请求撤销后续操作，重复调用不会重新执行复核或延长结果保留期，也不等待worker。排队任务立即得到失败结果；已运行请求在退出前仍显示处理中，已进入保存步骤的复核可能完成。无论取消何时发生，都用原receipt领取真实结果，不能将“已请求取消”当成回滚成功；已保存的成功结果不会被取消覆盖。

重复领取只读该次内存结果。需要重试原复核时，保留相同saga、review UUID、revision和case；原coordinator重新核验当前审核权限后返回已有记录，不重新查询provider或写盘，provider离线时也可重试。修改原请求复用review ID会拒绝。新review仍须匹配当前待审revision、原资产绑定和单saga最多16条/64 KiB预算。结果是操作完成时保存的快照，不能当作当前资产状态。

## 关闭和失败

`SettlementController`拥有诊断与复核两个控制器。复核初始化失败会关闭已打开的诊断worker；插件关闭先停止复核、再停止诊断，任一关闭异常仍尝试另一项清理。诊断持有`settlements/.diagnostics/.worker.lock`，复核持有`settlements/.worker.lock`，在途写入另持每saga锁。工作线程未实际退出前不能重开同一复核目录。

执行前和执行中的权限通过玩家EntityScheduler多次检查。撤权、断线、连接替换、调度退役和权限等待超时中止后续步骤；最终检查与文件提交并非原子lease，已经进入提交的写入可能在撤权或关闭后成功。服务返回真实已提交结果，不把它伪报为回滚。provider或磁盘调用不一定能响应中断；关闭有界等待，旧worker及目录lease持续至其实际退出。没有新请求时，已过期的内存结果可能保留至下次清理，但总量受上述额度限制。

命令显示“未确认完成”时，先核对诊断中的已保存审核；不能据此删除记录、改review ID重复猜测结果或启用自动退款。schema-v1/v2缺少原资产绑定，仍拒绝新复核，不能通过此命令自动迁移或补认。

## 单元验证

上述复核相关274项已纳入同一源码的完整默认单元验证：Java21/25独立编译输出各通过989项/111类，原917项完整用例保留，详细范围见`evidence/p11/default-unit-closure/summary.json`。实服和真实provider验收继续暂缓。

2026-11-28继续补齐取消和开始期限：旧代码的两项回归均失败，修复后新增11项命令回归和5项服务回归。Windows Java21/25分别独立编译，各通过274项相关测试/23个类，原258项用例完整保留，失败/错误/跳过均0。327份输入及两JDK的用例身份一致；47份原始XML、旧版本负向回归和前后源码见`evidence/p9/review-cancellation/summary.json`。覆盖排队/运行中/完成后取消、重连/其他玩家/撤权隔离、期限边界与单调时钟溢出、锁等待到期、任务排空前保持额度，以及关闭丢弃任务和完成回调。原有提交内取消仍返回真实成功的回归保持通过。

2026-11-28新增31项测试：命令控制器21项、注册绑定7项、路由与生命周期3项。Windows Java21/25分别独立编译，各通过258项相关测试/22个类，原227项用例完整保留，失败/错误/跳过均0。两JDK的326份源码输入和具体用例身份一致；首轮62项中间测试与最终结果分别保存，49份原始XML、父版本及前后源码见`evidence/p9/review-entry/summary.json`。

测试使用真实临时文件、worker和严格线程代理，涵盖默认关闭、参数、权限/会话撤销、provider注册替换、原审核离线重试、旧未绑定拒绝、配额、结果过期/隔离、错误提示与启动/关闭lease。插件主入口已编译，实际控制器路由和启停通过代理执行；未运行JavaPlugin实服初始化、Linux、真实提供方或阶段验收，也没有重跑整仓默认测试或构建候选包。

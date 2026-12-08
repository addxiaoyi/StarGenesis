# 三方集成差异审计

2026-12-06 当前公开入口批次修复五个controller在权限、宿主及provider回调后重读调用方参数数组的问题；命令/补全均在外部回调前生成有界副本。新增10项回归源码，最新清单 **472项/18类/484份输入**，旧462项全部保留，只有10份构建输入改变。当前Java仍未编译执行，未启动JVM/Maven或重试原生准入；具体合同、方法身份与静态证据见[入口快照审查](audits/PUBLIC_REQUEST_SNAPSHOTS_20261206.md)。下文462项及更早记录属于历史批次。

2026-12-06 最新源码批次分别适配官方Cookery恢复版1.3.0/已审1.4.0，按实际版本返回共享source，不伪造缺失字段；乐器入口和补全增加 `qlinstruments.use`，保持双权限与永久取消语义。相对453项准备新增9项，最新清单 **462项/18类/484份输入**；Java仍未编译执行，未启动JVM/Maven。详见[恢复版与权限审查](audits/COOKERY_RESTORE_130_20261206.md)。以下CI、453/439项及其更早证据均只对应各自历史输入，不提升当前集成状态。

2026-12-06 CI 续开发补齐九个固定 Java/Maven 阶段的守卫入口、结算锁多进程清理与两项签名局部 JVM 限额。25项 wrapper、14项清理和11项签名纯 mock回归通过，旧Windows TEMP别名夹具失败另存；未执行真实Java、新共享守卫原生或CI。439项Java输入未变，后续脚本和workflow另存[CI保护证据](evidence/p11/ci-process-guard-20261206/summary.json)，不覆盖先前归档或提升集成兼容状态。

2026-12-06 补充四个上游的独立公开能力接入，见[集成范围与验证边界](UPSTREAM_INTEGRATIONS_20261206.md)。新增官方料理、农夫乐事、乐器与文字特效命令，不替换原七类料理桥；后续新增[共享 CulinaryCatalog](CULINARY_CATALOG.md) 四方法服务，分开保留官方 `cookery.official` 的 `LEASED_GENERATION` 与 FD `farmersdelight` 的 `OBSERVED_READ`，原生组/字段和 nullable 有界 DTO 不提升为执行合同。可信消费方自行执行玩家权限与文档授权，结果不包含 provider、ItemStack、租约或新鲜度 token。

TextFX 现通过实际根命令接入可选帮助品牌行/状态首行，默认配置停用并沿用根权限；`FALLBACK`、`SENT`、`CANCELLED` 三态使发送失败、失权、关闭或重入等取消终止整次正文读取/输出，详见[文字特效合同](NODEMC_TEXT_EFFECTS.md)。共享服务真实消费入口 `/genesis culinary sources|groups|list|inspect` 已在源码接线，独立 `stargenesis.culinary` 默认 OP，注入同一共享 service；16 条分页、512 码点纯文本和固定 action/source 补全不新增 provider 反射或模拟新鲜度。关闭 consumer 先于 router/source。新增消费者 32 项、Cookery 最终 provider 闸门 4 项及生命周期 1 项测试均待编译；Cookery 末 plugin 后再检查资源 identity/readiness/generation，最终 provider→context→final provider→local 闸门仍不宣称原子性。

乐器 `InstrumentAccess` 的永久 `invalid` 闩锁已在源码修复：执行/回复路径观察到短暂失权、检查异常或原连接变化后，即使状态恢复也不能复活同次调用；send/denied 投递失败永久取消，不能重发错误或重试效果。`InstrumentControllerTest` 现有 31 项、相对前批新增 5 项，Java 仍未编译/执行。

官方料理进一步跟进 `a93297f` / `1.4.0`：实际 `allowExtraIngredients` 进入命令及共享 DTO；false仅限制额外食材种类，nullable carrier 不表示空手盛取，保留 `result=sugar_syrup`，不生成不存在的五条裹糖配方。当前 `cookery140-guard-frozen-21/prepared.json` 为 **439项简单 `@Test` / 18类 / 483份输入**，`passed=false`、`jvmStarted=false`、`sourceSnapshotCreated=false`，尚未编译/执行Java。driver为 `e425cdc99be4a50cea18229bfa5bd470e3cf8692f8d4a5667a970cbec92785c4`，manifest为 `dce36a5d29bfda35f005754fecb8efd5a99bbe2af5b7170d845a4baf1eeaebf7`。独立driver的11/11通过（5逻辑、6 Windows原生小进程，peak Python=3、console=2）仅认证该driver；新版共享守卫66项、候选构建器28项、证据刷新16项仅为纯mock/临时文件验证，新模块原生平台与真实CI未验证。最新15秒准入四样本物理1,267、1,249、1,271、1,272 MiB，commit 393、368、387、390 MiB，其他Java均0，仍未满足两者各1,000 MiB、连续三次稳定门槛；`resource-blocked`且无JVM/编译快照，见[本轮证据](evidence/p11/upstream-cookery140-guard-20261206/summary.json)。续跑仍按既定门槛，不降低要求或终止其他任务进程。

此前 **435/18/482**、旧 driver `336804c8…` 的11项通过和准入物理809–831 MiB/commit256–287 MiB仅为[乐器投递安全批次历史](evidence/p11/upstream-instrument-safety-20261206/summary.json)。当前driver的首轮原生失败、修复前脚本及最终结果分别保留，不以通过结果覆盖失败；签名探针javac的120秒超时与11项纯mock通过也不等同真实Java编译或签名验收。

前一 **430/18/482** 批次的 guard 5 项通过/6 项 `not-run-resource-guard`、整体 false 已另存 `culinary430-test_run-resource-blocked.json`；当时准入的物理 764、779、778、801 MiB、commit 132、150、157、185 MiB、无其他 Java、无 JVM/编译快照仍是[430 批原归档](evidence/p11/upstream-culinary-20261206/summary.json)的历史边界，不以本轮 11/11 改写。

旧 **393/17/480** 批次及其 driver 的 11/11 通过仅为历史，`culinary393-test_run-result.json` 与 `culinary393-run.py` 原样保留；该批 Java 未编译/未执行、准入资源拒绝也不改变。更早 **291/14/473** 归档保留[原证据路径](evidence/p11/upstream-integration-20261206/summary.json)，不据新清单改写其历史。所有功能与验收仍未完成：真实共享消费者源码已有，但不能据命令/服务实现或历史进程驱动回归宣称实际 provider/consumer 执行、Paper/Folia 或客户端兼容已验收。下文保留各历史审计的固定提交与语境。

审计日期：2026-11-19。以固定提交源码为准，不将公开类存在、插件安装、上游测试文档或 Mock 适配器等同于 StarGenesis 实机兼容。完整文件/行号与语义证据见三份分项审计。

| 仓库 | 本次实际读取提交 | 详细证据 |
|---|---|---|
| addxiaoyi/starcore | f769e62799e769a18fe51305b545869a17f80cd1 | [audits/STARCORE.md](audits/STARCORE.md) |
| addxiaoyi/helsteraMobs | 9298292538dc9d7c5ee800ff7e03f4c10e34ba97 + 锁定清理补丁（2026-11-26） | [audits/HELSTERA.md](audits/HELSTERA.md)、[只读桥接](HELSTERA_MODEL_CATALOG.md) |
| addxiaoyi/SenLuo_Plugin | 系列初审 6a432fe54097a3ebf22ba5757e016b602c711f28；料理桥接 7aca215fca067314d1593dd287621f96fb8913e4（2026-11-26） | [audits/SENLUO.md](audits/SENLUO.md)、[配方合同](COOKERY_RECIPE_CATALOG.md) |

StarCore 经机器现有 Git 认证只读取得；匿名 HTTP 404 不代表不存在。SenLuo 使用独立 main 克隆，没有改动旁边用户已有其他分支和未提交修改。

## StarCore

真实入口 `dev.starcore.starcore.api.StarCoreApi`，由 `StarCorePlugin.java:1630–1641` 注册到 Bukkit ServicesManager；`service(Class)` 返回 Optional，各模块可能未启用。国家/领土/科技以服务快照查询，不能把成员身份或 claimAt 直接当作库存操作许可。

`foundation/economy/EconomyService.java:10–61` 的真实余额/转账方法无外部幂等参数；`foundation/economy/transaction/TransactionFabric.java:91–182` 有持久 begin/transition/findByIdempotencyKey，但只协调记录，不原子执行钱包与背包副作用。P9 必须实现持久 saga/outbox 与补偿证据，不盲目重试扣款。

事件总线、事件历史服务和两套领土服务语义不同。`StarCoreApi` 没有 typed eventBus getter；文档提到的 WarDeclarationExtensionPoint/WarConclusionExtensionPoint 在本次源代码未实现。内部 service 可取得不等于稳定 ABI，不能直接依赖数据库或推测方法。

## helsteraMobs

已增加Paper限定的被动实验室投影，要求实际提供方包含固定清理补丁，见[当前投影合同](HELSTERA_LAB_PROJECTION.md)。模型目录与实体投影分别验证；下面旧API行号/风险描述保留其审计语境，不能据此宣称资源包外观、动画或Folia已验收。

`helstera-api/.../HelsteraApi.java:14–32` 已有 get/isAvailable；`Helstera.java:18–43` 暴露模型/实例/行为/事件等服务。API ready 不等于指定模型已加载。`InstanceManager.java:10–40` 要求全部方法主线程，spawn/bind/despawn 实际访问 Bukkit/render；`BehaviorRegistry` 注册允许任意线程，但动作/条件执行主线程，且缺通用注销能力。

EventBus 同步在派发线程调用监听器并吞 listener Throwable；不得以事件名推断线程。模型生成不自动等于完整 AI 生物生成；引擎实例 int ID 不等于稳定 AgentId。

原始审计的 Maven 基线为Paper1.21.1，plugin.yml无Folia支持声明；实际运行与AI使用Bukkit scheduler。后续固定源码加清理补丁已在Paper1.21.11验证目录与被动投影的创建/移动/销毁，具体工件见[兼容性矩阵](COMPATIBILITY_MATRIX.md)。动画、资源包外观与真人体验仍待验证。Folia必须另行解决引擎线程约束；不能仅由StarGenesis调度器包装就宣称支持。

## SenLuo / CraftEngine

真实五插件名为 KaleidoscopeCookeryPlugin、KaleidoscopeDollPlugin、KaleidoscopeTavernPlugin、KaleidoscopeDecoPlugin、KaleidoscopeMusicPlugin，依赖 CraftEngine26.9.1。Cookery 公开入口 `net.kaleidoscope.cookery.api.KaleidoscopeCookeryAPI` 提供配方/条件/内容注册表；其余 series/common 实现被 shade/relocate，源码 public 不代表外部 SDK。

Cookery 导出 ID 使用 `kaleidoscopecookery:*`，不能与源模型 `kaleidoscope_cookery` 混淆；Doll/Tavern/Deco/Music 有各自命名空间。目录中的 ID 仍需目标服 CraftEngine 实际注册后逐项验证。物品识别依赖 CE API，库存转移必须保留 PDC/组件/完整栈，重载后失效缓存。

2026-11-26增加独立CraftEngine物品桥接，官方Maven API/source/POM以完整SHA-256锁定，来源字段改为该锁文件哈希。Paper实服验证当前目录、原生脱离背包创建、完整有界NBT快照、两次进程恢复、删除/替换定义和资源操作互斥；两名客户端验证权限和查询不改变任何库存槽位。`items.resolve`与`items.create`只在当前提供方就绪时激活，后者表示脱离背包创建。实际提供方工件与官方API有已披露类差异，结论限于证据中的哈希；见 `CRAFTENGINE_ITEM_BRIDGE.md`。SenLuo系列的完整物品/配方、视觉和生产交付仍须分别验收。

未发现 StarCore/Vault 经济结算接口。创造模式不扣物品的 consumeItem、可能掉落满包余量的 give 以及内部 InventoryTrade 都不能当作幂等跨插件交付接口。

## P0 能力策略和下一步

CapabilityRegistry 独立呈现 installed/enabled、versionCompatible、apiVerified、paperVerified 和逐项能力。启动保留诊断，debug命令重新检查当前提供方。可选Helstera扩展验证`model.inspect`与`entity.project`；投影只对支持固定清理契约的提供方激活，清理未完成时降级为查询。可选CraftEngine扩展检查实际资源锁与加载状态后验证`items.resolve`与脱离背包的`items.create`。料理扩展按当前提供方状态验证 `cookery.read`。其他真实能力保持inactive；缺失依赖返回NOT_INSTALLED，已安装但未配置验证扩展为ADAPTER_NOT_VERIFIED，不反射猜方法。

2026-11-26首次执行真实Helstera只读目录桥接：固定源码、实际API编译、Paper1.21.11-132模型解析/注册/卸载/重载、提供方停用与旧引用拒绝通过。该历史批次不包含显示实体、资源包、动画或Folia；上游实例创建失败未回滚已用实际运行时复现。后续投影批次以固定依赖补丁修复创建与清理契约，证据见`docs/evidence/p10/lab-projection/summary.json`。StarCore真实结算和SenLuo物品桥接仍未验收。

2026-11-26料理续审固定 main 提交 `7aca215fca067314d1593dd287621f96fb8913e4`，从邻近只读 checkout 的 Git 对象提取原始 blob，并用 GitHub exact-commit ZIP 独立核对 558 个文件。邻近 checkout 的 HEAD 为 `35f5fbe99e5d846a50e63063562d2875d79273eb`，不是本次 main，未修改该工作树。桥接使用 `KaleidoscopeCookeryAPI.foodRecipes()` 和公开元数据列表/record accessor，覆盖七类配方及八种器具；未使用会随机抽样或创建物品的 `planAccurate`、`planChopping`、`cookFlex` 或 `buildOutputs`。

`readSnapshot` 继承已有 reader/writer，`generation()` 独立读取全局计数，因此接口不把 generation 作为版本或新鲜度证明。实际资源 lease 排斥配置重载，读前后 generation 检查捕获独立 atomicUpdate 发布；插件停用、API替换、回调关闭、重入与超限拒绝结果。上游 registry.close 仍允许读取，桥接另外校验插件生命周期。注册表中的标签/等效食物引用、器具默认值与产物权重只作为元数据保留，不授权制作。详细字段、预算和验证边界见 `COOKERY_RECIPE_CATALOG.md`。

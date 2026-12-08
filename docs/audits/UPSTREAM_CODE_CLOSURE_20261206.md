# 四上游代码级闭环复核

2026-12-06 按“先代码级别完成”推进。本批范围是四个已固定上游的集成源码、共享料理消费链路和根命令接线；完成下列源码修复与回归用例编写。没有编译或执行本批 Java，不将源码完成记为测试通过、实服验收或 P0–P11 全阶段完成。

## 需求到实现

| 范围 | 当前代码入口与实现 | 本批结果 |
| --- | --- | --- |
| 官方 Cookery 1.4.0 | `cookery/CookeryUpstreamController`、`ReflectiveCookeryUpstream`、`CookeryCulinaryCatalog`；独立命令、实际 lease/snapshot、四类原生配方与共享 DTO | 保留真实 `allowExtraIngredients`、nullable carrier 和原始 result；补上被提供方吞异常的重复 snapshot 回调拒绝 |
| FarmersDelight | `farmersdelight/FarmersDelightController`、`ReflectiveFarmersDelightCatalog`、`FarmersDelightCulinaryCatalog`；锅/砧板命令和 `OBSERVED_READ` 共享元数据 | 补齐最终上下文回调后的 provider 复核与本地取消检查 |
| QLInstruments | `instrument/InstrumentController`、`InstrumentAccess`、`QlInstrumentsBridge`；本人手持曲谱与播放控制 | 最终插件/服务检查后复核纯连接上下文，不增加权限回调；保留现有同线程重入拒绝和不同玩家并发合同 |
| NodeMCTextEffects | `textfx/TextEffectsController`、`TextEffectsCommandAccess`、`NodeTextEffectsBridge`；预览及 help/status 首行 | 未启用/控制台快速回退也先进入调用保护；预览 ID 与补全前缀在 provider 回调前固定 |
| 共享料理消费者 | `integration/CulinaryCatalogController`、`CulinaryCatalogService` 及 `stargenesis-integrations/CulinaryCatalog` | 复核 source-qualified 路由、四种共享读取、不可变 DTO、分页、独立权限与 borrowed provider 生命周期，未发现本批必须修改的缺口 |
| 根接线 | `GenesisCommands`、`StarGenesisPlugin`、`GenesisShutdown`、`GenesisConfiguration` 与配置/权限描述符 | 根命令和补全在任何宿主/权限回调前复制参数；权限、路由、补全过滤沿用同一快照；子命令只接收独立子数组 |

固定提交和各自 API/许可合同继续见[四上游总览](../UPSTREAM_INTEGRATIONS_20261206.md)。没有改变原七类 SenLuo fork 的 pin、制作/交付/结算权限，也没有扩展新的上游能力。

## 本批六处修复

1. Cookery：第二次或已结束的 reader 调用将本次 snapshot 永久置为 invalid；提供方捕获第二次异常后返回第一次结果仍被拒绝。租约在 `finally` 释放，后续独立调用可恢复。
2. FarmersDelight：投递闸门为 provider → context → provider → local，末尾 context 中发生提供方替换、重入或关闭后不能再发旧结果。
3. 乐器：桥接最终 raw provider/service 检查之后追加不触发权限回调的连接检查，离线、区域变化、同 UUID 重连、宿主变化或关闭时拒绝继续调用 API 和回复。
4. 文字特效回退：停用/空配置和控制台回退先进入 invocation 保护；它们在同线程重入时也取消外层，并在退出后清理保护状态。
5. 文字特效请求：provider 改写调用者参数数组不能把已验证的预览 ID 或补全前缀换成其他值。
6. 根命令请求：在所有宿主/权限回调前固定请求数组，阻止授权一路命令后被回调切换到另一路；委派回调也不能改写根补全前缀。

这些检查均是有界生命周期检查，不声称消除所有外部回调间的并发窗口。特别是 FD 没有配方 generation/lease；乐器异步加载的演奏仍不能由 `stop(UUID)` 保证取消。

## 新增回归源码

| 测试类 | 新增简单 `@Test` 数 | 覆盖 |
| --- | ---: | --- |
| `CookeryUpstreamControllerTest` | 2 | 命令与四种共享读拒绝吞异常的重复 snapshot 回调，lease 释放与下次恢复 |
| `FarmersDelightControllerTest` | 3 | 最终 context 的提供方替换、重入和关闭 |
| `InstrumentControllerTest` | 2 | 最终插件/服务查询各覆盖六类上下文变化，且无额外权限回调 |
| `TextEffectsControllerTest` | 4 | 两种回退重入、预览选择和补全前缀快照 |
| `GenesisCommandsTest` | 3 | 授权回调改写命令、补全路由/前缀，委派修改原数组及子数组 |
| 合计 | 14 | 原 439 项身份全部保留，无删除或重复 |

新准备标签为 `.work/upstream-integration-20261206/code-closure-review-21-20261206a/`，北京时间 2026-12-06 18:56:26 生成，**453 项简单 `@Test` / 18 类 / 483 份构建输入**。相对原 `cookery140-guard-frozen-21`，13 份构建输入改变（7 份生产源码、5 份测试类和 1 份夹具），文件数未增加。driver 仍为 `e425cdc99be4a50cea18229bfa5bd470e3cf8692f8d4a5667a970cbec92785c4`。

本批执行了 metadata-only `--prepare`、模块边界扫描、`git diff --check`、改变输入的尾随空白/冲突标记检查和精确方法清单对比。前述 453 是待执行清单，`passed=false`、`jvmStarted=false`、`sourceSnapshotCreated=false`；没有生成编译快照、运行 JVM/Maven 或再次尝试原生准入。静态记录见[本批元数据](../evidence/p11/upstream-code-review-20261206/summary.json)。

此前 178 项 Python mock 回归、各旧 Java 批次和所有失败记录仍只绑定各自当时的输入；不能覆盖这次源码变化。下一阶段依次为当前输入的受控编译/定向测试、双 JDK 完整矩阵及另行授权的实际验收。实际 provider、客户端资源包、运营信任根、真实资产与发行验收继续保持原边界。

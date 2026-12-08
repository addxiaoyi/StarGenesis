# 公开控制器请求快照增量

2026-12-06 按“先代码级别完成”继续四上游同步。本批基线为 `126ee83c6dcd41b8185c2db6a8f9d9bde263f739` 的现有工作树，上一输入为[462项恢复版与权限记录](../evidence/p11/upstream-restore-permission-20261206/summary.json)。本批只完成源码、回归源码及静态核验，没有编译或执行Java，没有启动JVM/Maven，没有重试原生准入或提升阶段门。

## 缺陷与最小修复

根命令已有参数快照，但五个公开controller仍可直接调用。它们在宿主、权限、provider发现或目录回调之后读取调用方持有的 `String[]`；回调可以在校验之前改动作，也可以在校验之后更换目标、ID、页码或补全前缀。根分派的保护不构成公开controller自身的调用合同。

每个公开命令/补全入口现于首次外部回调前生成有界浅副本，后续解析及lambda只读副本。String不可变，因此无需复制字符内容；在检查数组长度后才clone，避免为超预算输入分配无界数组。没有重赋被lambda捕获的原局部变量，没有改变既有授权/错误投递顺序。

| 控制器 | 命令最大参数数 | 补全最大参数数 | 新增回归后的类内@Test数 |
| --- | --- | --- | --- |
| CookeryUpstreamController | 4 | 4 | 74 |
| FarmersDelightController | 4 | 4 | 27 |
| InstrumentController | 2 | 1 | 41 |
| TextEffectsController | 2 | 2 | 43 |
| CulinaryCatalogController | 6 | 6 | 34 |

null或超限数组记为无效请求，沿用原拒绝路径；乐器补全仍在构造Access前拒绝无效形状。命令不会因为该快照变化而提前绕过原授权、发现provider或执行额外操作。此快照约束同次调用中的回调修改，不承诺与另一个线程同时写数组时获得原子快照；支持的平台/线程检查仍适用。

## 新增十项回归源码

以下身份均来自当前源码清单，每类各新增命令和补全两项；每项中循环的场景不额外计为JUnit测试项。

| 测试类 | 新增方法 | 回调及关键断言 |
| --- | --- | --- |
| CookeryUpstreamControllerTest | `commandRetainsItsRequestWhenHostPermissionOrDiscoveryRewritesTheOriginalArguments` | host/permission/discovery改写原数组，仍inspect原POT/ACCURATE/test:rice并释放一次租约 |
| CookeryUpstreamControllerTest | `completionRetainsItsTargetAndPrefixWhenHostPermissionDiscoveryOrRegistryRewritesTheArguments` | host/permission/discovery/registry改写，仍只补全test:rice，无消息 |
| FarmersDelightControllerTest | `commandRetainsItsRequestWhenContextPermissionOrCatalogLookupRewritesTheOriginalArguments` | context/permission/catalog supplier改写，inspect仍接收原family/ID |
| FarmersDelightControllerTest | `completionRetainsItsOriginalPrefixWhenContextOrPermissionRewritesTheArguments` | context/permission改写，仍补全cooking_pot，零provider lookup |
| InstrumentControllerTest | `commandArgumentsAreCapturedBeforeAccessCallbacks` | player lookup/本地权限/上游权限改写为seek，仍play原track_1 |
| InstrumentControllerTest | `completionPrefixIsCapturedBeforeAccessCallbacks` | 同三阶段将前缀改为st，仍补全play/playing，零provider/API/消息 |
| TextEffectsControllerTest | `accessCallbacksCannotChangeTheCapturedPreviewRequest` | permission/context改写，仍输出原tremor颜色一次 |
| TextEffectsControllerTest | `accessCallbacksCannotChangeTheCapturedCompletionPrefix` | permission/context改写，仍只补全tremor |
| CulinaryCatalogControllerTest | `accessCallbacksCannotChangeTheCapturedInspectionRequest` | permission/context改写action/source/ID/page，仍查原key并输出原第2页16字段 |
| CulinaryCatalogControllerTest | `accessCallbacksCannotChangeTheCapturedCompletionPrefix` | permission/context改写，仍按原FARM前缀补全，无目录读取/消息 |

Instrument与TextFX/Culinary均经另一名成员只读窄审；根代理定向核对Cookery/FD的快照、lambda、回调触发位置及断言。未发现确定的编译或断言问题；只读复核不能代替编译或测试执行。

## 精确输入与验证边界

新唯一标签 `.work/upstream-integration-20261206/upstream-request-snapshot-21-20261206a/` 仅运行 `--prepare --jdk 21` 元数据准备：**472项简单@Test /18类/484份构建输入**。上一462项全部保留，新增10项、无删除或重复；五份controller及五份对应test改变，无新增或删除构建输入。相对更早439项累计新增33项。JDK21在此只是后续目标标签，没有探测、编译或执行Java。

[本批静态证据](../evidence/p11/upstream-request-snapshot-20261206/summary.json)绑定完整输入哈希、方法身份对比、当前合同、边界/空白/冲突检查、本地文档链接及review ZIP。未跟踪源码同样逐文件检查，不能仅凭 `git diff --check` 覆盖它们。`passed=false`、`jvmStarted=false`、`sourceSnapshotCreated=false`；ZIP是本批审查输入，不是完整构建或执行快照。旧证据不被覆盖，也不认证本批输入。

北京时间2026-12-06 19:47:11的只读资源观察：物理空闲815 MiB，可用提交余量481 MiB，Java进程0；该次单样本观察不是资源准入。两项都低于既定Java准入的1,000 MiB，故本批没有启动JVM/Maven、重试原生准入、降低门槛或停止其他任务的进程。

下一步仍为资源满足原门槛后的串行当前输入编译与精确回归、独立JDK25及完整矩阵。真实provider、服务端/客户端资源包、运营信任根与发行验收按既有范围继续暂缓；本批不声明所有功能或P0–P11已经完成。

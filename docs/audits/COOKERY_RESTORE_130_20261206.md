# 官方料理恢复版与乐器权限增量

2026-12-06 继续按“先代码级别完成”同步四上游。当前本地基线为 `126ee83c6dcd41b8185c2db6a8f9d9bde263f739`；本批仅完成源码、回归源码及静态复核，未编译或执行Java，未启动JVM/Maven，未重复原生资源准入，也未变更任何阶段门。

## 上游恢复与合同

官方Cookery的main在北京时间2026-12-06 14:36:55新增 `648f69025a1defce3d4754917691a565af6c1a67`，提交标题为 `revert: restore version 1.3.0 on main`，明确撤销父提交 `b0e8f27d1082cb59d68df195ea35deb2c346a9d5`。固定来源为[恢复提交](https://github.com/Nicoppara/KaleidoscopeCookery_Plugin/commit/648f69025a1defce3d4754917691a565af6c1a67)。GitHub REST API受限时，使用提交网页、patch和固定revision raw文件复核，没有将空的compare响应当作无差异证据。

只读审查对照了恢复版与此前1.3.0基线 `17673fae390df445ba315fb0bb46fe50b2be5535` 的8份文件：`gradle.properties`、`FoodRecipeRegistry`、`ApplianceType`、`HeatSourceRegistry`、`AccurateFoodRecipe`、`ChoppingBoardRecipe`、`TeapotRecipe`、`FlexFoodRecipe`，文本一致。当前恢复版移除了 `allowExtraIngredients` 以及果串内容；先前1.4.0审查仍以 `a93297f271af3a1acfb28384d2db9a27d8214c06` 为独立基线，不用恢复记录改写该历史审查。

适配器现按实际声明版本校验FLEX record：1.3为12个component，1.4为13个component；名称、顺序和原始类型均须匹配。两版均要求精确七种官方器具，七类配方的SenLuo fork不因同名同版本而获准。版本或形状错配在获取注册表及租约前拒绝；进行中的版本标签变化也取消旧结果。1.3命令和共享DTO省略不存在的 `allowExtraIngredients`，不填false/null；1.4保留真实值、nullable carrier和原始result。

共享source ID仍为 `cookery.official`，1.3的source revision为648f690，1.4为a93297f。能力发现描述符的sourceRevision记录当前main审查基线，并允许两版声明；它本身不是两版实际运行的认证。任何版本/API检查或source descriptor都不能证明部署JAR来源。

## 乐器双权限

QLInstruments固定审查revision仍为 `15c2ec6b528528e6bf0e12d58f65dd2e01d57b4b`。其公开API要求玩家具备使用权；上游原生命令使用 `qlinstruments.use`，按UUID控制的公开方法不能替代调用方的权限检查。独立桥接现在同时要求 `stargenesis.instruments` 与 `qlinstruments.use`，覆盖每个操作、status、补全和控制台提示。两次权限回调之间及之后复核原连接；中途观察到撤权或检查异常后永久取消当前调用，即使权限随后恢复，也不重试副作用或补发成功结果。

最终provider/service复核后的纯上下文检查继续不触发权限回调。乐器运行依赖与界面后端说明同步于[乐器合同](../QLINSTRUMENTS.md)。异步play请求和stop的既有能力边界未改变。

FarmersDelight与NodeMCTextEffects的main分别核实为 `624f5f239fdd9a0d9d5a21d5ec6fc9a7af00c492` 与 `f42096f363963ad0429a442438404fe60b7b33b6`，本批没有新的确定API差异或需要扩展的公开调用。此结论限已审公开合同，不代表服务端或客户端兼容验收。

## 新增回归源码与静态证据

Cookery新增3项：恢复版四类共享读取及字段/source/租约语义、旧形状冒充1.4的拒绝、快照期间在受支持版本标签之间切换的拒绝。原 `previousOfficialVersionIsRejectedBeforeRegistryOrLeaseAccess` 保留原身份，现在验证13字段形状冒充1.3的拒绝，不能解读为拒绝所有1.3。

乐器新增6项，覆盖上游权限初始拒绝和异常、发现期间撤权、各API操作后撤权、短暂失权或检查异常后恢复、补全末次检查失权后恢复。权限夹具独立记录两个节点，保留原先动态终检定位与纯上下文计数断言。

当前 `.work/upstream-integration-20261206/upstream-restore-permission-21-20261206a/` 为metadata-only记录：**462项简单@Test /18类/484份构建输入**。旧453项全部保留，新增9项；与更早439项基线相比累计新增23项。新增legacy夹具使用独立真实12字段record，测试类加载器对等长内部类名作替换以复用原注册表字节，没有运行时编译器。双版本/source/租约和乐器计数分别进行了独立只读复核，未发现确定缺陷；源码复核不等于测试通过。

本批[静态证据](../evidence/p11/upstream-restore-permission-20261206/summary.json)绑定准备元数据、精确方法身份与输入哈希。`passed=false`、`jvmStarted=false`、`sourceSnapshotCreated=false`。所有旧失败、故障转储、先前mock回归与资源拒绝记录保留，不能用来认证本批输入。后续依次为资源满足既定门槛后的串行编译/定向单元、双JDK完整矩阵；真实provider、服务端、客户端资源、运营信任根和发行验收继续暂缓。

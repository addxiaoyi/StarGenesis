# 当前工程与单元测试覆盖

2026-12-06 当前四上游定向源码清单为 **472项简单@Test/18类/484份构建输入**。相对462项增加五个公开controller各两项参数改写回归，原方法身份全部保留；命令和补全均在首次外部回调前捕获有界参数快照。静态检查及只读复核不替代编译/测试，当前Java仍未编译或执行，未启动JVM/Maven。详见[入口快照审查](audits/PUBLIC_REQUEST_SNAPSHOTS_20261206.md)；以下462项及各通过/资源数字均为历史批次，不认证当前输入。

2026-12-06 最新四上游源码清单为 **462项简单@Test/18类/484份构建输入**。在前批453项基础上新增Cookery恢复版3项与乐器上游权限6项；原身份全部保留。官方料理分别校验1.3/1.4精确字段形状，乐器要求本地与上游双节点。已完成独立只读复核及metadata-only准备，**尚未编译或执行当前Java**，未启动JVM/Maven；详见[本批审查](audits/COOKERY_RESTORE_130_20261206.md)。下文439项与各通过/资源记录均为历史批次，不认证当前输入。

2026-12-06 后续新增 CI 九阶段 wrapper 25项、结算锁清理14项及更新后的签名分类/命令11项纯 mock/临时文件回归，均串行通过；本批未启动Java/Maven、原生守卫或真实CI。439项Java清单及483份构建输入未变，先前归档保留其原身份；后续脚本、workflow和首轮Windows短路径夹具失败另见[CI保护证据](evidence/p11/ci-process-guard-20261206/summary.json)。

2026-12-06 四上游增量已有官方料理、农夫乐事、乐器、文字特效及共享料理目录消费者的源码接线；官方料理已更新到 `a93297f` / `1.4.0`，当前439项/18类/483份输入仍未编译或执行 Java。共享进程守卫66项、候选构建器28项、证据刷新16项纯 mock/临时文件回归通过；独立定向 driver 的11项（含6项 Windows原生小进程）不认证新版共享守卫。最新准入提交余量368–393 MiB，未达到既定门槛。精确清单、证据适用范围与续跑条件见[四上游集成总览](UPSTREAM_INTEGRATIONS_20261206.md)及[本轮证据](evidence/p11/upstream-cookery140-guard-20261206/summary.json)。下表的 2026-11-29 数字是对应批次的历史统计，不代表当前工作树的完整矩阵。

本表主体对应 2026-11-29 的代码开发与单元测试范围。按用户要求，实际服务器、真人、真实资产提供方、运营公钥和正式发行验收暂缓；阶段门状态继续由 [阶段状态](PHASE_STATUS.md) 记录。

上一版完整矩阵的 416 份构建输入包含五个基础模块及 Helstera、CraftEngine、Cookery 三个可选桥接。测试清单按标准 Java 测试类枚举，再核对原始报告内的具体用例、结果及跨 JDK 一致性。JDK 21、25 各 1,809 项、141 类均已通过，失败、错误、跳过为 0，均有该次执行记录；此前 1,568 项完整矩阵仅提供用例基线与依赖解析来源。P1 批次的 743 项在该次矩阵只计入一次，其余 1,066 项分 21 个串行进程补齐。

2026-11-29 启动批次代码为 427 份构建输入：真实插件初始化和配置校验新增40项，JDK21/25各通过741项相关测试、37类，保留此前701项；见[启动证据](evidence/p11/plugin-bootstrap/summary.json)及[启动合同](PLUGIN_BOOTSTRAP_CONFIGURATION.md)。此前根命令/名字缓存/关闭新增85项的[入口证据](evidence/p11/plugin-entrypoint/summary.json)继续保留。这两次是定向回归，当时预计1,934项、146类尚未全量重跑。

下列分组保留上述 416 份输入的完整矩阵统计，将每个测试类归入一个主要阶段，避免重复计数。共享 worker、目录锁及命令队列归 P0，签名无线配置归 P4；它们也支撑其他阶段。完整类名、源码路径、原始报告与实际结果见 [阶段映射](evidence/p11/unit-closure-20261129/phase-map.json) 和 [完整矩阵结果](evidence/p11/unit-closure-20261129/summary.json)。这张表不声称每个方法或所有可能需求均已覆盖。

| 阶段 | 实现与单元验证合同 | 上版完整矩阵用例 / 类 | 主要实现入口 |
|---|---|---:|---|
| P0 | 模块/标识、不可变输入、整数守恒、幂等、线程与目录所有权、共享关闭和命令队列 | 121 / 9 | api、sim 的基础合同及 paper/runtime |
| P1 | 启动/停止/恢复/只读回放、4 MiB 证据与容量准入、原连接授权、菜单失效和清理重试 | 199 / 8 | [实验室合同](LAB_COMMAND_LIFECYCLE.md)、LabController、LabExperiment、LabPersistence |
| P2 | 蓝图评估、私有编辑/保存、协作/许可克隆、撤权与冲突处理 | 68 / 7 | BlueprintController、BlueprintSessions、BlueprintStore |
| P3 | 有限程序编译/解释、调试预算、沙盒回放、上下文隔离和持久化 | 108 / 11 | ProgramController、ProgramSessions、ProgramStore |
| P4 | 协议/契约、投递/确认、去重、日志轮换/容量、命名签名配置及排队授权 | 164 / 19 | RadioController、RadioService、RadioPersistence、ContractRuntime |
| P5 | 生态守恒、v1/v2 恢复、成熟/繁殖/储量规则及区域命令授权 | 70 / 8 | EcologyController、EcologyService、EcologyWorld |
| P6 | 工厂订单补偿、比赛容量预留、恢复/清理、成员与管理授权 | 76 / 7 | FactoryController、FactoryService、FactoryWorld |
| P7 | 规则草稿、许可依赖、独立审核/发布、并发写入与命令工作流 | 96 / 8 | ArenaController 的草稿/审核入口、ArenaRulesetStore |
| P8 | 多人邀请、回合提交/结算、观战/回放、恢复/容量及原连接通知 | 98 / 9 | ArenaController 的比赛入口、ArenaMatchService、ArenaMatchWorld |
| P9 | 持久 saga、权威绑定、查询/补偿/复核、显式迁移、默认关闭的执行入口 | 385 / 27 | SettlementSagaCoordinator、FileSettlementSagaRepository、SettlementController 及子入口 |
| P10 | 签名/信任生命周期、私有导入与许可克隆、目录查询、可选模型/物品/配方桥接 | 424 / 28 | DesignImportController、PublisherTrustController、三个可选模块 |
| P11 | 候选输入/报告校验、签名自检结果判定、验证脚本与模块边界 | 112 项 Python、10 项 Node | scripts、[CI](../.github/workflows/verify.yml) |

基础模块在这次八模块运行中占 1,692 项、136 类，可选桥接占 117 项、5 类；不是另跑一次基础模块 Maven。每个 JDK 独立编译，剩余批次使用对应 JDK 的编译产物和逐文件校验的依赖。测试使用低堆、串行批次及资源余量检查；具体限制和运行时最低余量保存在验证结果中。

P1–P8 的真人体验、长期负载、公平性和生态的更广范围稳定性继续待验收。P9 当前提供协议、持久仓库与受控主机，真实经济/库存 provider、可信部署和迁移策略仍是未完成的外部集成；不能用测试替身代替实现。P10 尚需真实运营信任根、资源包外观、授权资产交付与完整系列插件集成。P11 还需刷新候选工件、完整 Maven verify/打包、候选自身实服与生产容量验证及正式签名。

本轮没有把历史 RC、实服或完整矩阵记录换成当前源码的验证结果。各批单元证据与旧候选的身份分别保留，后续候选必须重新构建并验证。

插件根入口和初始化接线的已知疑点已完成直接复现与修复。最新测试实例化实际JavaPlugin及生产控制器，受控类加载器和服务器替身仍不能证明真实平台线程、监听器分发或打包后加载。下一步刷新当前完整单元矩阵，并继续按各阶段合同检查未闭合的实现要求；现有测试通过不等于所有阶段开发闭环。

# 兼容性与证据矩阵

更新：2026-11-27。源码基线、能力激活条件、实际运行工件与验收状态分别记录。用户已暂缓真人、真实资产provider、运营公钥和正式发行验收；下列自动化开发证据不改变这些阶段门。

| 对象 | 固定输入与实现 | 当前可激活能力 | 已有实际运行证据 | 尚未覆盖 |
|---|---|---|---|---|
| StarGenesis基础插件 | Java21、Paper API 1.21.11；实验室、蓝图、程序、无线/契约、生态、物流、创作、竞技及签署包工作流已实现 | 无可选桥接也能运行基础工作流；生产资产结算保持关闭 | 多批Paper/Folia自动流程见[阶段状态](PHASE_STATUS.md)。最新无线worker工件仅Paper三次启动/三客户端完成；Folia待复测，见下表 | 当前工件Folia无线worker流程、长期容量、真人与正式发行 |
| StarCore | 1.0.0，审计`f769e627`；公开服务及经济/事务接口见[源码审计](audits/STARCORE.md) | 无真实adapter；国家/领土/科技读取、真实经济/库存能力均未激活 | 没有StarGenesis真实provider联调证据。P9的saga、复核、持久权威绑定及替身故障回归不等于真实结算 | 有幂等历史和操作lease的真实资产provider、可信迁移、审核授权及操作入口；Paper/Folia均待验证 |
| helsteraMobs | 1.0.0，`9298292538dc9d7c5ee800ff7e03f4c10e34ba97`及[固定输入锁](../scripts/helstera-api-lock.json)；投影要求`helstera-owned-visuals.patch`清理契约 | 可选`stargenesis-helstera`仅Paper 1.21.11；`model.inspect`，满足清理能力时另启用被动`entity.project` | 固定提供方的目录、创建失败清理和实验室投影见[投影合同](HELSTERA_LAB_PROJECTION.md)；RC5另通过47项实体投影检查 | 资源包实际外观、动画、完整AI/行为集成、真人体验；Folia被桥接入口明确拒绝 |
| CraftEngine | 26.9.1，官方core/bukkit JAR、source JAR、POM六份字节由[输入锁](../scripts/craftengine-api-lock.json)固定 | 可选`stargenesis-craftengine`仅Paper 1.21.11；`items.resolve`、脱离背包的`items.create`，完整有界NBT/PDC快照与恢复 | 实际工厂、资源lease、定义重载/删除、跨进程恢复与两客户端权限/库存不变检查见[物品合同](CRAFTENGINE_ITEM_BRIDGE.md)；RC5两次启动各46项检查 | 实际提供方与官方API存在已披露类差异，结论仅覆盖所记录哈希；无背包交付、生产结算、资源包外观或Folia证明 |
| Cookery | 1.3.0，`7aca215fca067314d1593dd287621f96fb8913e4`；[输入锁](../scripts/cookery-api-lock.json)固定558份原始文件，使用公开配方API | 可选`stargenesis-cookery`仅Paper 1.21.11；`cookery.read`读取七类配方、八类器具元数据，不激活料理`items.resolve` | 481条实际配置配方、重载/删除/停用及两次进程读取见[配方合同](COOKERY_RECIPE_CATALOG.md)；RC5两次启动分别40/42项检查 | 配方查询不执行匹配、抽样、制作或物品交付；完整玩法、资源包与Folia未验证 |
| Doll/Tavern/Deco/Music | 0.1.0-dev，原始`6a432fe5`审计仅确认插件名、目录ID与shade边界，见[集成审计](INTEGRATION_AUDIT.md) | 无独立adapter；能力未激活 | 没有这些系列插件的实际联调证据；其他CraftEngine物品测试不能代替系列验证 | 完整系列适配、运行时ID与玩法；上游`folia-supported`声明不等于实测 |
| WorldGuard/PlaceholderAPI/BlueMap及其他可选插件 | 尚未审计 | 无已验证adapter | 未执行 | 需先确认公开API与线程/生命周期合同，再分别验证 |

`CapabilityRegistry`的`versionCompatible`只表示版本白名单匹配，不认证运行时JAR或保证ABI。`apiVerified`、`paperVerified`及逐项能力另由adapter探针决定；归档实服结果不能代替当前provider检查。未审计版本返回`VERSION_NOT_AUDITED`，没有验证扩展返回`ADAPTER_NOT_VERIFIED`，缺失依赖返回`NOT_INSTALLED`。三个可选桥接均显式限定Paper 1.21.11，基础插件的Folia声明不向第三方传递。

## 工件与证据对应

| 工件/批次 | 已验证内容 | 适用边界 |
|---|---|---|
| [RC5模块化候选](RELEASE_CANDIDATE_RC5.md)，基线`db15f374`，`4.0.0-rc.5` | 两次独立Java21构建各634项/85份报告，四个插件JAR及SBOM逐字节一致；上述Paper桥接检查及Folia基础插件22项控制台检查通过 | [原始摘要](evidence/p11/rc5-modular-build/summary.json)记录完整工件哈希；不包含后续P4 worker/P9权威绑定/P11输入复核修改，不能作为最新源码的运行结论 |
| [无线worker开发批次](evidence/p4/radio-worker/summary.json)，`4.0.0-SNAPSHOT` | Java21/25三个profile各738项/93份报告及SBOM；Paper三次启动、三自动客户端、两次轮换、每次硬断线和五个worker锁释放通过 | Paper基础JAR SHA-256为`a9281b3ca0ee44e13743addfecd56b7fbd2592fd86d262807429b49ae36a7a5a`。Folia服务端正常启停，但Node客户端原生内存分配失败；后续资源准入未满足，客户端流程未通过。构建全部桥接不等于重跑桥接实服 |
| [候选输入完整性修复](evidence/p11/candidate-input-integrity/summary.json) | 构建器13项、全Python85项回归；依赖准备后和编译后重新枚举并核对选定输入 | 仅修改构建驱动及其测试，不产生新候选。RC6的两次三扩展重编译/可复现比较尚未开始，缓存输入预检不是候选交付 |

## 复现与后续检查

- 编译目标Java21，验证矩阵Java21/25；本地日志和远端CI分别取证，CI文件存在不表示workflow已执行。
- 本表实际服务器基线为Paper1.21.11 build132，SHA-256 `5ffef465eeeb5f2a3c23a24419d97c51afd7dbb4923ff42df9a3f58bba1ccfba`，及Folia1.21.11 build14，SHA-256 `f52c408490a0225611e67907a3ca19f7e6da2c6bc899e715d5f46844e7103c39`；其他构建需重新验证。
- `scripts/server_smoke.py`仅验证真实服务器控制台生命周期。客户端、重启、桥接及负载由各自脚本和原始日志证明，不能相互替代；具体入口见上述合同与[开发清单](DEVELOPMENT_PLAN.md)。
- 新候选需绑定其自身的JAR、SBOM、选定输入和运行日志。现有自动客户端证据不是人类资源包外观、交互体验或运营授权验收。

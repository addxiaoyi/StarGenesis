# 四个上游的独立集成

本轮工程目标是将四个新上游的相关公开能力接入 StarGenesis。固定提交是源码审查基线，插件名称、版本与反射签名检查不认证部署 JAR 的来源或哈希。没有复制上游实现、shader、录音或资源包，也没有将新能力自动加入资产结算。

2026-12-07 再次通过 GitHub `commits/main` API 核对四个仓库：Cookery `648f69025a1defce3d4754917691a565af6c1a67`、FarmersDelight `624f5f239fdd9a0d9d5a21d5ec6fc9a7af00c492`、QLInstruments `15c2ec6b528528e6bf0e12d58f65dd2e01d57b4b`、NodeMCTextEffects `f42096f363963ad0429a442438404fe60b7b33b6`，均与下表当前审查基线一致。本地两个 JDK、Maven 缓存及三个 profile 所需四对 API JAR/POM 均存在，坐标一致；存在性核对不证明工具链可执行或全部传递依赖可离线解析。

2026-12-07 北京时间18:55:46–18:56:01，当前 **472项/18类/484份输入** 的 Java21 受控续跑被准入拒绝：四次采样的物理余量904–927 MiB、可用提交余量856–891 MiB，未满足两者各至少1,000 MiB连续三样本的既定门槛。终止收据为 `resource-blocked`；未启动 JVM/Maven、未创建编译快照或执行当前 Java 编译/测试，未降低门槛、终止其他任务进程或改变阶段门。详见[当前准入收据](evidence/p11/upstream-current-admission-20261207/summary.json)。以下采样与测试数字仍仅认证各自历史批次。

2026-12-07 收尾核对发现本页续跑段落仍写旧462项，现修正为472项；本批484份构建输入和精确用例身份未因此改变。北京时间18:42:31只读观察物理空闲893 MiB、可用提交余量794 MiB、Java进程0，仍低于既定准入，未启动JVM/Maven。12月6日原归档保留原字节；本次文档修正及输入一致性核验另见[收尾记录](evidence/p11/upstream-request-snapshot-followup-20261207/summary.json)，不认证Java执行。

2026-12-06 公开控制器增量：五个controller的命令/补全在首次外部回调前生成有界参数副本，覆盖根命令之外的直接调用；宿主、权限、发现或目录回调无法改写本次目标、ID、页码或前缀。新增10项回归源码，最新metadata-only清单 **472项/18类/484份输入**，旧462项全部保留，10份输入改变。仍未编译或执行当前Java，未启动JVM/Maven或重试原生准入。详见[入口快照审查](audits/PUBLIC_REQUEST_SNAPSHOTS_20261206.md)及[本批静态证据](evidence/p11/upstream-request-snapshot-20261206/summary.json)；以下462项及更早记录均为历史批次。

2026-12-06 后续源码增量：官方 Cookery 在北京时间14:36:55以 `648f690` 主动恢复1.3.0，现分别校验1.3的12字段与已审1.4的13字段 FLEX record，并按实际版本返回共享 source revision；1.3不补造 `allowExtraIngredients`。乐器所有入口与补全增加上游 `qlinstruments.use` 检查，和本地节点共同授权；中途失权继续永久取消该次调用。新增9项待执行回归，最新 metadata-only 清单为 **462项 / 18类 / 484份输入**。独立源码复核未发现确定的双版本或权限计数缺陷；**当前Java仍未编译或执行**，没有启动JVM/Maven或重复原生准入。详见[恢复版与权限审查](audits/COOKERY_RESTORE_130_20261206.md)及[本批静态证据](evidence/p11/upstream-restore-permission-20261206/summary.json)。下段453项及其后各批数字保留为历史输入。

2026-12-06 按“先代码级别完成”收拢本批实现：四个独立命令、共享料理 API/消费者、help/status 首行、权限、配置和关闭接线已逐项复核；补齐 Cookery 重复 snapshot 回调、FD 最终投递、乐器最终连接、TextFX 回退重入及请求快照、根命令授权/分派快照六处缺陷。新增 14 项回归源码，metadata-only 准备清单现为 **453 项 / 18 类 / 483 份输入**，原 439 项全部保留，13 份构建输入改变。**本批源码与测试尚未编译或执行**，没有启动 JVM/Maven 或重复原生准入。实现清单、具体修复和静态验证见[代码级闭环复核](audits/UPSTREAM_CODE_CLOSURE_20261206.md)；以下旧 439 项及资源采样按原批次保留，不代表本批输入。

| 上游 | 固定提交 | 本轮入口 | 合同 |
| --- | --- | --- | --- |
| Nicoppara/KaleidoscopeCookery_Plugin | 当前1.3.0 `648f69025a1defce3d4754917691a565af6c1a67`；另支持已审1.4.0 `a93297f271af3a1acfb28384d2db9a27d8214c06` | `/genesis cookery`，官方料理只读元数据及扩展查询 | [官方料理](COOKERY_UPSTREAM.md) |
| Nodemc-developing/Farmersdelight-Plugin-Pro | `624f5f239fdd9a0d9d5a21d5ec6fc9a7af00c492` | `/genesis farmers`，烹饪锅/砧板公开目录 | [农夫乐事](FARMERSDELIGHT_CATALOG.md) |
| Ydxc20091/QLInstruments | `15c2ec6b528528e6bf0e12d58f65dd2e01d57b4b` | `/genesis instrument`，本人手持曲谱与演奏控制 | [乐器](QLINSTRUMENTS.md) |
| Ydxc20091/NodeMCTextEffects | `f42096f363963ad0429a442438404fe60b7b33b6` | `/genesis textfx` 固定预览；可选现有帮助品牌行/状态首行渲染 | [文字特效](NODEMC_TEXT_EFFECTS.md) |

## 料理的两条合同

现有 `stargenesis-cookery` 使用 `addxiaoyi/SenLuo_Plugin@7aca215fca067314d1593dd287621f96fb8913e4` 的七类配方、八种器具 API。官方分支的四类配方 API 与它不同，不能只替换依赖 revision。原 `/genesis recipe` 和锁文件保持原合同；新的官方入口独立探测实际提供方公开 API。

两个提供方的插件名相同，不能并排安装；官方与 fork 现均可为 `1.3.0`，版本号不能认证源码分支。2026-12-06 先审查官方 `a93297f` / `1.4.0`，随后核实 `648f690` 将main恢复到1.3.0。官方适配分别校验两版精确FLEX形状与七种器具；旧七类fork继续保持原1.3.0 pin。官方发现描述符允许两版、sourceRevision指向当前main基线；共享料理source按实际版本返回对应已审revision。发现模块分别保留两个描述符；未经过对应适配验证的描述符继续inactive。旧七类桥对四类官方API的拒绝不表示新的官方查询也必须不可用。

已审1.4.0增加FLEX字段 `allowExtraIngredients`，命令与共享DTO均按实际值复制；false限制额外食材种类，不等同配方数量精确匹配。该版糖浆内容继续沿用 `STOCKPOT/FLEX`，是否出现取决于配置实际注册，不写死配方数；保留原始 `result=sugar_syrup` 和nullable carrier，不把上游五种动态裹糖输出伪造为五条注册配方。当前1.3.0恢复版删除该字段和果串内容，适配器不伪造字段或重新安装内容。原1.4.0差异见[历史增量审查](audits/COOKERY_140_20261206.md)。

`prepare_cookery_api.py` 已改为从受校验的锁定仓库名推导 GitHub ZIP 根目录，仍要求完整固定 revision 与逐文件 Git blob 校验。该修正不会更改现有 fork pin 或把官方源冒充七类配方 API。

## 共享料理元数据与实际首行接入

新增 `CulinaryCatalog` 四方法共享合同：`sources()`、`summary(sourceId)`、`list(Group)`、`inspect(Key)`。基础插件以 Bukkit 服务注册 router，分别接入 `cookery.official` 与 `farmersdelight`；前者保留实际资源租约/配方 generation 的 `LEASED_GENERATION` 读边界，后者明确为公共 API 观察检查的 `OBSERVED_READ`。两源保留各自原生器具、family、recipe ID、字段和 nullable 语义；有界不可变 DTO 不暴露 provider、注册表、`ItemStack`、租约对象或新鲜度 token。trusted 消费方须自行执行玩家权限、连接和文档授权检查，跨方法或跨源调用不组成原子快照，见[共享料理合同](CULINARY_CATALOG.md)。

现已写入并接线真实共享服务消费者 `/genesis culinary sources`、`groups <source> [page]`、`list <source> <appliance> <family> [page]`、`inspect <source> <appliance> <family> <id> [page]`，控制器注入同一共享 service，不新增 provider 反射。独立 `stargenesis.culinary` 默认 OP；每页最多 16 条，groups/inspect 最多 8 页、list 最多 256 页，输出统一 512 码点纯文本。补全仅返回固定 action/source token，不调 catalog、不模拟新鲜度。官方 Cookery 最终投递/补全闸门也已在源码加强为 provider→context→final provider→local，末尾 plugin 检查后复核资源 identity/readiness/generation；该有界检查不宣称原子性。新增消费者 32 项、Cookery 最终闸门 4 项与生命周期 1 项测试均仅为待编译源码，真实消费代码存在不等于实际 provider/consumer 执行验收通过。

文字特效除独立预览外，已通过实际根命令 Host hook 接到 `/genesis help` 品牌行和 `/genesis status` 第一行。`text-effects.enabled` 默认 `false`，启用时必须指定合法的 `notification-effect`；沿用根命令原有 `stargenesis.help`/`stargenesis.status` 权限，不额外要求 OP 的 `stargenesis.textfx`。结果分为 `FALLBACK`、`SENT`、`CANCELLED`：仅未发送且授权有效时允许普通文本回退；已发送不补发；失权、上下文变化、关闭、重入、发送失败、hook 异常或空返回会终止整次响应，停止后续正文读取和输出。现有正文和上游原生效果 ID 保留，仍只创建有界纯文本 Component，不解析模板，见[文字特效合同](NODEMC_TEXT_EFFECTS.md)。

## 权限与生命周期

四个上游命令和共享消费命令使用独立权限；`stargenesis.cookery`、`stargenesis.farmersdelight`、`stargenesis.textfx`、`stargenesis.culinary` 默认OP，`stargenesis.instruments` 默认false，必须显式授权。乐器同时要求上游 `qlinstruments.use`，包括status、控制台提示和补全；逐次检查中任一节点失效都拒绝继续调用或回复。上游都是软依赖。关闭先撤销根命令，再分别关闭四个上游控制器和共享料理消费者；消费者先于共享料理router与各source关闭，随后注销本插件服务，单个关闭失败不能阻止其他服务释放。共享服务本身不具有玩家权限入口，不能把可信插件调用等同玩家授权。

基础 Paper 模块没有上游类型 import 或新的编译依赖。提供方从其自身 classloader 与公开服务/API 取得，拒绝错误版本、替换实例及失效上下文。查询与消息投递前后复核权限、原连接、区域和宿主状态。查询结果不授权制作、库存交付、经济奖励或自动执行签名文档中的依赖声明。

农夫乐事公开 API 没有配方代际与读租约；重复检查 ID 列表和 API 状态仍不是原子配方快照。乐器的 `playHeld` 是异步请求，`stop(UUID)` 不能取消尚在加载的演奏。文字颜色输出不证明客户端已经显示动画；资源包确认和视觉验收另行记录。

乐器 `InstrumentAccess` 已增加永久 `invalid` 闩锁：执行/回复路径一旦观察到失权、检查异常或原连接变化，即使随后权限或原连接恢复，也不能复活同一次调用；普通回复和拒绝提示的投递失败同样永久取消，不能补发操作错误或重试演奏效果。`InstrumentControllerTest` 现有 31 项简单 `@Test`，相对前批新增 5 项；该修复与新增 Java 测试尚未编译或执行。

## 当前验证边界

2026-12-06 北京时间05:19:28–05:19:55，当前料理准备、共享守卫、候选构建器、报告覆盖、证据刷新、签名辅助、CI wrapper及结算锁清理8个模块在同一Python进程串行执行，**178项唯一mock/临时文件回归全部通过，失败、错误、跳过均0**。139项旧集合与50项后续集合共享11项签名测试，此处是去重后的当前组合回归，不是189项或新增178项。执行前后539份输入及483份Java构建输入一致，三批旧归档完整保留；独立[组合证据](evidence/p11/combined-mocks-178-20261206/summary.json)绑定测试时输入，后续文档记录不改写该快照。本次没有执行原生场景、Java、Maven或CI，当前439项Java及阶段门状态不变。收尾只读观察物理余量约1,146 MiB、可用提交余量约464 MiB，不满足既定准入；没有重复原生准入、降低门槛或处理其他任务进程。

2026-12-06 北京时间05:04:00–05:04:15，后续最小public共享守卫验证在首场景即被固定准入拒绝。四样本物理余量1,097/1,115/1,108/1,142 MiB、可用提交余量390/418/407/444 MiB，磁盘52,021 MiB、其他Java均0；未满足物理与预算各1,400 MiB连续三样本门槛。`admission-resource-blocked`、`process.started=false`，受测子进程0、通过原生场景0，后续非零/超时场景未调用，没有启动Java/Maven或重试降门槛。该次[独立public准入记录](evidence/p11/public-guard-admission-20261206/summary.json)晚于下述旧driver准入，但不替代439项Java执行，也不认证Job清理、Linux、CI或阶段门。采样只代表上述时段。

2026-12-06 官方料理1.4.0与共享进程守卫接入后的 `.work/upstream-integration-20261206/cookery140-guard-frozen-21/prepared.json` 准备元数据为 **439项简单 `@Test` / 18类 / 483份构建输入**，与 selection 的精确方法清单对应。该记录为 `passed=false`、`jvmStarted=false`、`sourceSnapshotCreated=false`；“frozen”标签不表示已创建编译快照。**这439项尚未编译或运行Java。** 当前 driver SHA-256 为 `e425cdc99be4a50cea18229bfa5bd470e3cf8692f8d4a5667a970cbec92785c4`，准入输入 manifest 为 `dce36a5d29bfda35f005754fecb8efd5a99bbe2af5b7170d845a4baf1eeaebf7`。当前独立归档见[料理1.4.0与进程守卫证据](evidence/p11/upstream-cookery140-guard-20261206/summary.json)，旧报告不覆盖新输入。

最新 `cookery140-guard-admission-21-admission.json` 的15秒准入采样共四次：物理余量依次 **1,267、1,249、1,271、1,272 MiB**，提交余量依次 **393、368、387、390 MiB**，其他Java进程均为0。未满足物理与提交余量各至少1,000 MiB、连续三次稳定的既定门槛，终止收据为 `resource-blocked`，`jvmStarted=false`、`sourceSnapshotCreated=false`；没有启动JVM/Maven或创建编译快照。采样时间为北京时间2026-12-06 04:26:28–04:26:43，不将该历史采样当作后续时刻的实时资源状态。

### 进程驱动回归

当前 `.work/upstream-integration-20261206/test_run-result.json` 绑定上述 `run.py` 哈希与 `test_run.py` SHA-256 `b003241a73ee245b52a2ee02b243fb28be6698a7512a41eb2e1262531ecf19a4`，**完整11/11项通过**：5项逻辑替身与6项Windows原生小进程均实际完成，`passed=true`、`logicOnly=false`、两脚本unchanged，且 `javaOrMavenStarted=false`。最多3个归属Python进程（含测试驱动）和2个控制台宿主，合计观测峰值5；这只认证独立定向driver，不是439项Java通过，也不认证下述新版共享守卫。driver以Windows Job Object先挂起创建、归入job再恢复，父进程退出不能代表后代清理完成。

本轮原生首轮曾因根进程先退出、job短暂只剩直属conhost而误判失败，原结果保存在 `cookery140-driver-native-attempt1.json`，修复前脚本另存 `before-cookery140-test_run.py`。修复仅容忍已由句柄确认退出的根进程留下单个直属conhost，额外或未知后代仍拒绝；正常退出测试继续等待root退出且job active归零。旧完整通过结果另存 `before-cookery140-test_run-result.json`，不覆盖首轮失败。后续脚本变化仍须重获绑定新哈希的完整11项通过。

### 正式构建与证据脚本的共享守卫

新增 `scripts/process_guard.py` 并接入 `build_release_candidate.py` 与 `refresh_p11_evidence.py` 的依赖准备、构建、版本、签名/边界和smoke命令边界。候选快照必须包含并hash共享模块；依赖准备、构建和Java版本检查后三次复核输入。成功输出要求日志及guard sidecar为有效正规文件、收据通过且归属清理验证完成，并将路径/哈希写入证据，见[候选构建合同](RELEASE_CANDIDATE_BUILD.md)。

共享模块准入要求连续3次、间隔5秒的物理和可用预算各1,400 MiB、磁盘2,048 MiB、无其他Java，最多等待15秒；启动前重验，运行中每0.5秒检查资源、超时和归属进程，清理只针对本次归属。Windows使用Job Object；Linux只覆盖可见cgroup v2与未逃离session的可信后代。这不是全进程硬上限、资源预留或无OOM保证。随后 workflow 的三项依赖准备、主 verify、三项进程锁和两项签名探针已改走固定九阶段 `run_ci_stage.py`；候选构建器继续使用内部守卫，不套非重入的第二层。阶段外工具和手动底层脚本不因此受控。完整预算与边界见[共享进程守卫](PROCESS_GUARD.md)。

本轮共享守卫66项、候选构建器28项、证据刷新16项纯mock/临时文件回归已通过；这些检查没有启动原生子进程、Java或Maven。**新版共享守卫尚无Windows原生、Linux或真实CI验证。** 定向driver的原生11项不能作为该模块的替代证据。

归档首轮在轻量suite后执行Git检查时失败：测试用 `patch.dict(os.environ, ...)` 恢复环境会改变Windows原生空值变量的继承，导致Git报告缺少 `GIT_CONFIG_VALUE_0`。已将三处测试环境mock改为仅替换Python属性中的独立字典，保持被测逻辑不变；首轮失败记录独立保留，归档必须从新进程重跑全部轻量suite和后续Git检查。该修复不改变439项生产输入清单，也不证明Java已执行。

### 签名探针辅助脚本

签名设计包自检的 `javac` 调用已补上 120 秒超时；两个签名探针的局部 java/javac 命令新增明确 heap、metaspace、codecache、SerialGC 与 CPU2 限额，不注入全局 Java 环境选项。`test_signer_probe_results` 整类 11 项纯 mock 回归通过，包括完整 launcher/compiler 参数位置、编译超时不启动后续探针或发布成功结果。该项没有启动真实 javac/JVM，尚未证明这些限额足够真实任务，也不能当作实际签名、候选构建或 Java 编译验收。

九阶段 wrapper 的25项与结算锁清理14项也已在 Windows 串行通过。结算锁探针先停止全部登记进程，再各自限时 drain，聚合清理失败并保留主异常；不让首进程清理超时漏掉第二 JVM或输出成功。wrapper 的 Windows TEMP 别名首轮失败与修复前源码已独立保留，修复只统一测试 fixture 的 canonical 路径。上述后续工程输入与日志另见[CI 保护证据](evidence/p11/ci-process-guard-20261206/summary.json)，不修改料理1.4.0旧归档；当前439项Java清单未变，真实共享守卫、九阶段与CI仍未执行认证。

## 较早归档与未完成事项

此前 `instrument-delivery-frozen-21/prepared.json` 为 **435/18/482**，driver为 `336804c8838163656e5c01a4bbc6bef9aea594fb8080079cc50357af41705131`、manifest为 `b32a95b8405ffa2dbcd1a888d451091b4ad4fc9736b0c71ecd05973ea7e93e68`。该批driver11/11及准入物理828、831、809、816 MiB/commit285、287、256、267 MiB属于[乐器安全批次历史](evidence/p11/upstream-instrument-safety-20261206/summary.json)，Java未编译/执行、无编译快照状态不变。它不覆盖本轮料理升级或新增共享守卫。

前一共享消费者批次 `culinary-consumer-frozen-21/prepared.json` 为 **430 项 / 18 类 / 482 份输入**，manifest 为 `bfafec366d293d3e8fc43fbd8400d29863ddabefb2607f73a083636b24df721d`，未编译、未执行 Java、未创建编译快照。当时同一 driver 的守卫报告只有 5 项逻辑通过、6 项原生 `not-run-resource-guard`，整体 `passed=false`；原报告另存 `culinary430-test_run-resource-blocked.json`。该批 `culinary-consumer-admission-21-admission.json` 的四样本物理 764、779、778、801 MiB、commit 132、150、157、185 MiB，其他 Java 均 0，资源拒绝收据原样保留于[共享料理续开发证据](evidence/p11/upstream-culinary-20261206/summary.json)，不以本轮驱动通过覆盖其历史。

以下291/393批次原记述保持其当时语境；其中“当前”等相对措辞均指该批记录，不是本轮439项准备或最新驱动结果。

同日较早归档的定向源码清单是四桥 124 项、命令/配置/发现/关闭等共享入口 121 项，以及既有可选插件生命周期 46 项，合计 **291 项 / 14 类 / 473 份构建输入**。其料理准备脚本 6 项 Python 回归、模块边界、文本空白/冲突标记、Paper 源文件类名冲突及本地文档链接检查结果保留为该批历史；不将这些数值改写为后续 393 项或当前 430 项，也不把该归档当作当前输入的通过证据。

该旧批 15 秒四次准入的物理余量为 1,008–1,058 MiB、提交余量 330–394 MiB、其他 Java 进程均为 0，因资源不足没有创建编译快照或启动 JVM/Maven。其完整输入、原始采样与 `resource-blocked` 收据仍见[较早四上游证据](evidence/p11/upstream-integration-20261206/summary.json)。

同日随后共享料理/TextFX 批次的 `culinary-frozen-21/prepared.json` 为 **393 项 / 17 类 / 480 份构建输入**，同样未编译、未执行 Java、未创建编译快照。该批 `culinary-admission-21-admission.json` 四次样本物理余量 879–900 MiB、commit 266–299 MiB，仍被资源门槛拒绝。其旧 driver `29c34c93052fad44a4b6a2327f683187833da02a3e559145c9ff29c2059504fc` 的 **11/11 实际通过**仅为历史进程约束回归，保存在 `.work/upstream-integration-20261206/culinary393-test_run-result.json` 和 `culinary393-run.py`，不覆盖也不认证当前驱动。

驱动原生回归首次曾因真实物理余量仅 53 MiB 而未启动，当时仅逻辑部分通过；这一历史失败/未执行边界、393 批旧脚本 11/11、430 批 5 项通过/6 项未执行和本轮当前脚本 11/11 分开记录。脚本任一变化后，仍须重新获得绑定新哈希的完整 11 项通过结果，不能以 `--logic-only` 替代。

本批约定的四上游代码链路已实现并完成源码复核，整个工程与验收尚未完成：仍缺当前 Java 编译/定向测试、双 JDK 完整矩阵、真实 Paper/Folia、实际四个提供方及 provider/consumer 执行、客户端资源包、生产资产和发行签名验收。新发现描述符继续 `ADAPTER_NOT_VERIFIED`，不能把命令实现、API 形状 fixture 或进程驱动回归等同阶段门通过。既有生命周期未执行用例和故障转储原样保留。

## 受控续跑

续跑先确认 `.work/upstream-integration-20261206/test_run-result.json` 当前完整11项通过仍绑定两份脚本的实际哈希；任一脚本变化后，在资源允许时重新执行 `.work/python-3.12.10/python.exe -S -B .work/upstream-integration-20261206/test_run.py`，`--logic-only` 不满足Java启动条件。资源恢复时使用 `.work/upstream-integration-20261206/run.py --run --jdk 21 --label <新标签>`，从当前输入重新准备并准入，串行编译八模块，按selection核对全部精确用例身份和原始XML；当前清单为472项，后续源码变化须刷新。成功后再独立运行JDK25、完整矩阵及后续验收。正式候选/证据刷新还需独立验证共享守卫原生平台路径；资源不足或归属清理未验证时停止，不降低门槛或终止其他任务进程。

归档中的 `run.py`、测试脚本和 `source.zip` 用于复核证据；运行脚本仍放在 `.work/upstream-integration-20261206/`，不能直接从证据目录执行其相对路径。已用标签和部分输出不覆盖，新的修改也必须重新冻结输入。

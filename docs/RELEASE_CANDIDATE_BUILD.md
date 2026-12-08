# 隔离候选构建

`scripts/build_release_candidate.py` 在新的 `.work/release-build-*` 目录复制实际构建输入，只修改副本里的 Maven reactor 版本。原工作树保持 `4.0.0-SNAPSHOT`。输出与证据路径已存在时会在构建前拒绝，失败不会覆盖历史成功证据。

默认只构建基础插件。需要选定扩展时，重复传入 `--profile`：

```sh
python scripts/build_release_candidate.py --version 4.0.0-rc.5 --java java \
  --profile helstera-bridge \
  --profile craftengine-bridge \
  --profile cookery-bridge
```

仅允许这三种 profile，按固定顺序去重。`cookery-bridge` 会准备其所需的 CraftEngine 编译 API，但不会隐式安装或打包 `StarGenesisCraftEngine` 扩展。是否选择某个扩展不影响其真实运行时依赖：部署者仍须提供对应的实际第三方插件及已验证资源。

可指定新的 `--output-directory` 和 `--evidence-file` 来进行独立重复构建。默认输出 `.work/releases/<version>`，证据为 `docs/evidence/p11/release-candidate-<version>.json`。未显式设置 `MAVEN_OPTS` 时，构建器默认使用 `-Xms16m -Xmx384m -XX:MaxMetaspaceSize=192m -XX:+UseSerialGC -XX:ActiveProcessorCount=2`；已有的显式环境值保持不变，证据记录实际生效值。内存受限主机可显式设置 `--fork-count 0` 和合适的 `MAVEN_OPTS`，不把受限内存测试当作生产性能结论。

若当前环境没有 Paper/Folia 服务端或不能承担实服启动，可只生成工程证据，不伪造实服结果：

```sh
python scripts/refresh_p11_evidence.py --java java --build-only --fork-count 0 \
  --evidence-directory .work/p11-build-only-evidence
```

该模式仍执行 `clean verify`、边界检查、CycloneDX SBOM 校验、Ed25519/设计包签名自检和有界 Arena 容量探针，并在 `summary.json` 写入工件哈希、测试计数与明确的 `serverSmoke.skipped` 范围。它不需要服务端 JAR，也不代表 Paper/Folia 生命周期、生产容量、真人留存或正式发行签名；需要实服证据时，去掉 `--build-only` 并同时提供两个服务端 JAR。

`--build-only` 与玩家工作流、持续实服负载参数互斥。`--fork-count 0` 在 Maven 进程内运行测试，可配合受限的 `MAVEN_OPTS`；默认 `1` 使用测试子进程。证据目录必须尚不存在，省略时会在 `docs/evidence/p11/runs/` 下创建独立时间戳目录。汇总只统计本轮构建的基础模块，拒绝空、失败或跳过的测试以及模块或版本不符的 SBOM。

CycloneDX 的聚合目标要求 Maven 在线模式；`-o` 即使完成全部测试也会跳过 SBOM。缺少 SBOM 时证据生成失败，不能将测试成功记作完整构建流水线成功。2026-11-27 已实际运行build-only：683项基础模块测试、61组件SBOM、边界/容量探针及两项临时密钥签名自检通过；未选中的三个扩展旧报告未计入。

## 来源与依赖

候选构建和P11证据刷新共用测试报告校验：按本轮所选模块的 `src/test/java` 清点采用Surefire默认命名（`Test*`、`*Test`、`*Tests`、`*TestCase`）的有包名Java测试类，每个类必须有实际执行记录。逐条核对suite/classname/用例名、非负整数计数与真实testcase数量和结果，拒绝缺类、重复报告/用例、空报告、失败、错误、跳过和flaky/rerun记录；未选模块的旧报告不计入。非空的 `$` 内部类报告归属外层源码类，参数化用例按报告中的独立名称计数。不符合当前仓库约定的默认包、生成测试、自定义命名或空suite结构需要先扩展校验合同，不能直接当作通过。

此校验防止整类漏测和报告内部矛盾，不静态枚举每个方法或参数，也不证明报告来自刚刚执行的测试，不能识别有意伪造的一致报告。构建仍需成功执行隔离目录内的 `clean verify`，且来源完整性检查继续生效。2026-11-29新增12项回归、完整Python102项通过；新解析器另接受此前JDK21/25各1568项/134类原始报告并拒绝缺失一整类的副本。后者是既有报告重校验，没有新跑Java/Maven，见 `evidence/p11/builder-test-coverage/summary.json`。

签名自检的负向场景必须同时得到退出码1和签名CLI对应的完整stderr诊断行；JVM启动失败、OOM、超时、类加载失败及其他签名错误不能作为“篡改被拒绝”的通过证据。每次签名CLI调用最多120秒。发行工件检查绑定具体被改文件的摘要不符诊断；设计包检查分别绑定不可信公钥与签名不匹配诊断，后者把另一个key ID下已验证的有效签名放入原包，避免损坏签名编码后只测到加密库解析失败。`scripts/probe_results.py`是两项自检的共同依赖；诊断合同改变时须同时更新自检和回归。

本地RC6验证辅助脚本已改为逐项启动受监控的子进程，包含可选四JAR与SBOM签名集合；父进程管理临时目录、保存每项开始/失败/结束结果，先复核工件/源码，再在步骤边界复核。每项准入需连续3次满足物理/commit各1000 MiB、1024 MiB磁盘余量和无其他Java；每0.25秒监测384 MiB内存、256 MiB磁盘及600秒上限，只终止自身进程树。资源采样不是预留，不能保证完全避免OOM或操作系统清理失败。辅助脚本源码及独立32项本地回归见 `evidence/p11/probe-result-safety/summary.json`，不属于正式CI测试清单；正式Python112项已通过。JDK21/25另通过临时单位测试文件与当前已编译设计类的签名接口检查，无候选构建、完整reactor重跑、实服或正式签名。

源码树哈希覆盖基础模块、显式选择的扩展模块、Maven Wrapper、`.gitattributes`、构建脚本和本次需要的 API 准备脚本/源码锁/补丁。`scripts/build_release_candidate.py` 与 `scripts/process_guard.py` 均必须是非符号链接的普通文件，必须复制到隔离快照并计入源码树及逐文件输入哈希；缺少共享守卫不能继续。复制时排除旧 `target` 与 Python bytecode。全部所选模块的 reactor parent 版本在隔离副本内统一改写。

所选模块根目录中的历史 JVM 诊断普通文件也不复制：仅匹配 `hs_err_pid[0-9]+.log`、`hs_err_pid[0-9]+.mdmp`、`replay_pid[0-9]+.log` 和 `java_pid[0-9]+.hprof`，数字部分必须全部为 ASCII 数字。原文件保留。嵌套资源、`.mvn` 中的同名文件、同名目录、普通日志和近似名称仍计入输入，不按 `*.log` 一概排除。符号链接不会作为历史诊断被静默忽略；它在隔离副本中形成诊断路径时会拒绝构建。

候选版本写入后，构建器固定这组输入的逐文件SHA-256，在依赖准备完成、`clean verify`结束和受守卫的Java版本检查结束后三次重新枚举并校验；Java版本检查及第三次复核也在创建产物输出目录前完成。输入新增、删除、修改或无法读取均在产物输出前失败；正常生成的`target`和Python bytecode不计入来源。证据的`inputVerification.checkedAfter`记录`dependencyPreparation`、`build`、`javaVersion`，`inputVerification.versionedInputHashes`保留实际候选版本输入，原`sourceTreeSha256`仍对应改版本前的源文件。检查证明三个边界时观测到相同输入，不是操作系统写锁，不能检测检查之间改动后又还原的文件。

这三次复核另检查隔离构建根目录和所选模块根目录的新诊断文件：即使准备、编译或Java版本命令返回成功，也在产物与证据输出前失败，保留诊断现场。此检查限定上述名称与目录，不检测自定义错误输出位置或依赖准备的独立目录。2026-11-28 新增5项构建器回归，构建器18项及完整Python90项通过；五种实际源码选择探针仅移除两份已知历史诊断，其他输入逐字节一致，见`evidence/p11/builder-diagnostics/summary.json`。这些是该历史批次的结果，不认证当前输入；该批未构建候选包。

构建在所选 JDK 环境下顺序准备真实 API：

| 依赖 | 准备方法 |
|---|---|
| Helstera | 校验固定源码、应用固定清理补丁；运行 API 和 core/runtime/render-paper 相关上游测试 |
| CraftEngine | 校验官方 API JAR/source/POM 的锁定字节，安装独立固定坐标 |
| Cookery | 校验固定 Git blob，在新目录编译未修改上游源码并运行配方测试 |

准备过程不以 Maven 缓存中存在某个坐标作为通过依据。每次实际调用准备脚本，并要求其 `preparation.json` 的 `sourceLockSha256` 与隔离副本的锁文件一致。相关日志、测试报告、依赖清单、准备结果和锁文件复制到输出中的 `dependency-evidence/<provider>/` 并记录逐文件 SHA-256。每个提供方的 `preparation-launch.log` 和 `preparation-launch.log.guard.json` 在创建输出目录前校验，复制后再校验；`dependencyPreparation.<provider>.guardedCommand` 绑定复制后日志与守卫收据的路径和各自 SHA-256，原有 `files` 哈希同时保留。它证明本次编译输入，不验证生产服务器安装的任意同版本 JAR。

已有精确下载包时，可传 `--dependency-inputs <directory>`，目录结构如下：

```text
helstera.zip             # 锁定提交的 GitHub 源码 ZIP
cookery.zip              # 锁定提交的 GitHub 源码 ZIP
craftengine/             # craftengine-api-lock.json 中列出的全部原始文件
```

只需提供被选择扩展所需的依赖。缓存仅省去源码/发布 API 的重新下载，仍执行原始字节校验、真实源码构建与测试。上游其他 Maven/Gradle 依赖可能仍需网络。

## 验证和产物

Windows 调用 `mvnw.cmd`；Linux 显式调用 `sh mvnw`，不依赖 checkout 的可执行位。依赖准备、候选 Maven 构建与Java版本检查均通过共享 `process_guard.py` 执行；资源准入、归属清理、调用方预算及平台限制见[共享构建进程守卫](PROCESS_GUARD.md)。守卫采用采样与失败拒绝规则，不提供资源预留、全进程硬限制或无OOM保证。`clean verify` 必须成功，并且每个所选模块都必须有执行过的 Surefire 测试；没有报告、零测试、失败、错误和跳过均拒绝候选产出。

构建检查每个插件的 `plugin.yml` 版本与候选版本一致，有实际 class，且未打包 Helstera、CraftEngine 或 Cookery 的第三方 class。可选桥接还限定只包含自身包中的 class。SBOM 必须为 CycloneDX 1.6。

输出是各自独立的 `StarGenesis-<version>.jar`、`StarGenesisHelstera-<version>.jar`、`StarGenesisCraftEngine-<version>.jar`、`StarGenesisCookery-<version>.jar`，只包含选中的扩展；另附 `sbom.json`、构建日志和依赖证据。证据保留原 `artifact` 基础插件字段，并新增全部 `artifacts`、`profiles`、`modules` 与 `dependencyPreparation` 字段。

顶层 `guardedCommands.build` 与 `guardedCommands.javaVersion` 分别绑定输出中的 `release-verify.log`、`java-version.log` 及各自的 `.guard.json` 收据，每项记录日志路径/`logSha256`和收据路径/`guardSha256`。构建、Java版本与各依赖准备的日志/收据必须都是非符号链接的普通文件；收据必须明确为 `passed=true`、`status=passed`、整数退出码0、`cleanup.emptyVerified=true`和整数`activeProcessesBeforeCleanup=0`。缺失、失败或不完整收据不能形成成功候选输出或成功证据，命令退出码0本身不够。

2026-12-06，本轮构建器28项、P11刷新16项及共享守卫66项回归通过，范围仅为纯mock和临时文件检查，没有启动Java/Maven，也不证明Java测试通过。后续 workflow 的三项依赖准备、主 verify、三项进程锁和两项签名自检改为 `run_ci_stage.py` 的固定九阶段；25项 wrapper、14项结算锁清理与11项 signer 回归通过，命令的局部 JVM 限额、失败收据与覆盖拒绝边界见[进程守卫](PROCESS_GUARD.md)。已有内部守卫的候选构建器不重复套 wrapper。当前新版共享守卫仍无Windows原生、Linux实机或CI真实执行验证，旧定向驱动的原生回归不认证这个新模块；阶段外工具也不因这些接线受控。新增[CI保护独立归档](evidence/p11/ci-process-guard-20261206/summary.json)保留输入、日志与首轮夹具失败，不覆盖既有料理归档。

两次独立构建需比较源码树、四个所选 JAR 和 SBOM 的 SHA-256；日志路径和耗时不要求相同。真实服务端、第三方运行时、客户端及权限验证必须使用所交付候选的实际字节，并独立记录。候选脚本不会生成正式签名，也不会把自动构建标记成真人、生产容量或运营验收。

已完成的本地三扩展候选为 [RC5](RELEASE_CANDIDATE_RC5.md)：两次各634项测试，四个独立插件包和SBOM逐字节一致；依赖准备、签名/锁与实际Paper/Folia探针的范围和证据分别记录。

后续CI按workflow run number使用`4.0.0-ci.<run number>`，避免新的源码仍生成同名RC5。首次接入候选构建的run `45793130651`保留当时`4.0.0-rc.5`的独立证据；正式候选版本仍由调用者显式指定。

2026-11-27 新构建器从隔离副本实际生成未签署的基础开发验证包`4.0.0-validation.20261127`，683项测试、88份报告通过，并复核原始输入树哈希。该包未选择扩展，未进行第二次可复现构建或该候选的服务器回归；P4开发服务器使用另存的SNAPSHOT工件。输入副本、测试报告、包/SBOM哈希与dirty工作树来源记录见`evidence/p11/closure-hardening-20261127/p11-candidate/candidate-evidence.json`，不替换历史RC5或代表正式发行。

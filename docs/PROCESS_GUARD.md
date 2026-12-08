# 共享构建进程守卫

`scripts/process_guard.py` 为发布候选构建、P11 证据刷新与固定 CI 阶段提供统一的资源准入、运行期观察和归属进程清理。它只允许 Windows 与具有所需 `/proc`、cgroup v2 资源接口的 Linux；无法取得完整必需观察值时拒绝运行。资源门槛固定在模块中，没有命令行或环境变量降档接口。

## 接口与调用方预算

`run_checked(command, cwd, env, log_path, *, max_java_processes=1, timeout=3600)` 仅在命令返回 0、清理验证完成且根进程结束时没有遗留归属后代的情况下返回 JSON 兼容报告。其他情况抛出 `GuardError`，异常的 `report` 保存失败报告。`max_java_processes` 必须为 1–8 的整数，不能是布尔值；`timeout` 必须为有限正数秒。

当前正式接入点如下。预算用于每次采样观察到的归属 Java 数量，不是同时允许多少个不受控构建。

| 调用方 | 归属 Java 采样预算 | 运行超时 |
| --- | --- | --- |
| `build_release_candidate.py` 的 Java 版本检查 | 1 | 30 秒 |
| 发布候选 Maven 构建 | `1 + fork_count` | 3,600 秒 |
| 发布候选 Helstera 依赖准备 | 2 | 3,600 秒 |
| 发布候选 CraftEngine 依赖准备 | 1 | 3,600 秒 |
| 发布候选 Cookery 依赖准备 | 4 | 3,600 秒 |
| `refresh_p11_evidence.py` 的普通命令 | 2 | 3,600 秒 |
| P11 Paper/Folia smoke 启动包装器 | 2 | 14,400 秒 |
| CI `prepare-helstera` / `prepare-craftengine` / `prepare-cookery` | 2 / 1 / 4 | 各 3,600 秒 |
| CI `verify` | 2 | 3,600 秒 |
| CI `settlement-lock` / `worker-lock` / `radio-lock` | 各 2 | 各 300 秒 |
| CI `release-signer` / `design-signer` | 各 1 | 各 1,200 秒 |

调用方仍负责 JVM 堆、Metaspace、Maven fork 数与其他工具的自身参数。这里的 Java 数量不包括 Python、Node、控制台宿主或其他非 Java 可执行文件。Java 名称识别仅覆盖通常的 `java`、`javaw`、`java.exe`、`javaw.exe`；重命名的可执行文件与主动规避归属的恶意子进程不在协作边界内。

`scripts/run_ci_stage.py <stage>` 只接纳表中九个固定阶段，不接纳任意命令或额外 JVM 参数。它在启动前校验绝对 `JAVA_HOME`、java/javac、阶段必需输入与固定输出路径，拒绝仓库内路径的符号链接/junction、现存阶段日志、收据及探针结果。拒覆盖仅针对这些 wrapper 日志、收据与探针结果；正常既有 `.work/<provider>-api` 目录允许复用，目录内准备产物仍按原准备脚本的合同写入。每个阶段只调用一次守卫，日志为 `target/ci-guards/<stage>.log`，随后复核成功收据；重新执行需使用保留旧证据后的干净工作区。准备脚本与签名/锁探针由外层包住整个 Python 场景，不能直接把签名负例预期的 Java 退出码 1 当成守卫成功。已有内部守卫的候选构建器不再嵌套包装。

CI job 明确设置 Maven `Xmx384m / MaxMetaspaceSize192m / SerialGC / CPU2`；主 verify 使用 `-T1`、一个 Surefire fork、测试 JVM `Xmx256m / MaxMetaspaceSize128m`。两个签名探针分别为 source launcher `Xmx128m / metaspace96m`、设计包 javac `-J-Xmx128m / -J-XX:MaxMetaspaceSize=96m` 与运行 Java `Xmx64m / metaspace64m`，均设置 codecache32m、SerialGC、CPU2；单次调用上限 120 秒。source launcher 的编译也在该 VM 中。这些数值尚未由真实 JDK 验证为足够完成任务。

wrapper 复用构建器的 `java_environment`，保留显式 `MAVEN_OPTS` 及继承的 `JAVA_TOOL_OPTIONS`、`JDK_JAVA_OPTIONS`、`_JAVA_OPTIONS`，不是环境清洗器；继承选项仍可能影响有效内存配置。`javac` 不计入上述 Java 名称预算，但仍在归属清理及资源采样范围内。手动直接运行底层脚本仍可绕过 wrapper，不能把这一固定 workflow 的接线宣称为任意启动入口受控。

## 固定资源规则

准入要求物理可用内存至少 **1,400 MiB**、可用内存预算至少 **1,400 MiB**、工作目录所在磁盘可用空间至少 **2,048 MiB**，且系统观察中没有现存 Java 进程。需要连续三个合格样本，样本相隔 5 秒，准入等待上限 15 秒；启动前再独立复核一次同样门槛与 Java 清单。任何必需探测失败立即拒绝，不把未知值当成充足。

Windows 的可用内存预算来自 `GlobalMemoryStatusEx` 的可用提交余量；Linux 使用主机 `MemAvailable` 与剩余 swap，并分别收窄到可见 cgroup v2 层级的 memory/swap 余量。Linux 数值不是内核 `CommitLimit` 的替代名称。

运行期每 0.5 秒观察一次，物理可用内存或可用内存预算低于 **384 MiB**、磁盘可用空间低于 **256 MiB**、出现非本次归属的 Java、归属 Java 超过调用方预算、超时或必需探测失败，都会使本次运行失败并清理归属范围。运行样本只保存计数、最低资源、峰值 Java 与最后样本，避免日志随命令时长无限增长。

这些是采样与拒绝规则，**不是全进程硬限制、资源预留或无 OOM 保证**。其他应用可以在两次采样之间分配内存或启动进程，命令也可能在观察前突增资源。准入门槛与运行阈值不能替代设备资源评估。

## 串行锁与归属

模块以进程内锁和用户临时目录中的操作系统文件锁防止同一用户的协作守卫调用重叠。锁文件保持原路径且不会删除，避免不同 inode 形成两套互不相见的锁。锁只约束使用本模块的调用方，不阻止其他脚本、IDE、CI job 或其他用户启动工具。

Windows 先创建带 `JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE` 的 Job Object，再以挂起状态创建根进程；成功将根进程分配到 job 后才恢复其线程，不允许 breakaway。归属清单与清理依据该 job，而不是仅根据仍存活的父子关系。`.cmd`/`.bat` 经系统 `cmd.exe /d /s /c` 启动；任何命令参数（包括 wrapper 路径）含 `& | < > ^ ( ) % !` 或回车换行都会在原生进程创建前拒绝，以避免 CRT 参数引用被命令解释器再次解释。

Linux 以 `start_new_session=True` 创建新的 session/process group，并用 `/proc` 验证根 PID、进程组、session 与启动身份。清理只对已验证的本次进程组发送信号，不对其他组或其他任务 Java 发信号。根启动身份未知而清单中仍有该根或同组成员时，归属记账与信号操作拒绝执行；清单确认该组为空时可报告 0，但不发送信号。PID 复用或 session 变化同样失败。

Linux 的归属边界是进程组，不能泛称任意完整进程树。受信任命令及后代不得主动调用 `setsid`/`setpgid` 逃离。Linux 也没有 Windows job 的父进程死亡后 kill-on-close 保证。僵尸进程仍算活动，可能导致保守拒绝清理成功。

cgroup 解析保留实际挂载 root，多个覆盖当前 membership 的可见挂载优先选择最浅层级，以便纳入更多可见祖先限制。真正层级 root 的四项 non-root memory/swap 接口均缺失、且 root 控制器清单确认支持 memory 时，才按无额外 root 限制处理；delegated mount root 仍必须读取限制，部分缺失或层级在探测中变化均拒绝。隐藏祖先限制无法由本模块完整枚举，不能将可见层级观察宣称为所有宿主约束的完整认证。

## 报告与清理结果

命令输出写入 `log_path`，守卫报告写入 `str(log_path) + ".guard.json"`。报告包含准入样本、启动前复核、运行最低资源与峰值 Java、归属方式、根退出码、清理前后活动数、清理错误和最终状态；不写入完整环境变量或完整命令参数。初始、运行中和最终收据写入失败均不算成功。

清理只操作本次归属范围；必要时请求终止，根进程等待上限为 30 秒，随后归属活动数轮询另有最多 30 秒观察窗口；这些边界不包含操作系统调用自身延迟，不能宣称整个清理严格只需 30 秒。`emptyVerified` 只有在最终活动数为 0、句柄关闭完成且整个清理没有错误时才为 true。初次记账失败不会被之后的 0 覆盖；已清掉遗留后代也仍使本次命令失败，不把修复后的空 job/group 冒充正常退出。错误、超时或无法证明清理完成的运行不会返回成功。

## 当前验证范围

2026-12-06 北京时间05:19:28–05:19:55，已在单一 Python 进程内串行运行当前8个显式模块的 **178项唯一 mock/临时文件测试，失败、错误、跳过均0**。集合包括料理准备6、共享守卫66、候选构建器28、报告覆盖12、证据刷新16、签名辅助11、CI wrapper25和结算锁清理14；历史139项与50项共享11项签名测试，因此合并为178项，不是189项或新增178项。执行前后539份输入哈希一致、483份Java构建输入及三批旧归档未变，结果与精确测试身份见[组合回归证据](evidence/p11/combined-mocks-178-20261206/summary.json)。本次没有执行原生场景、Java或Maven，不认证真实平台、CI、439项Java或阶段门。

2026-12-06 北京时间05:04:00–05:04:15，已从独立小型 harness 实际调用未改动的 public `run_checked`，准备按 fast-exit、带空格 batch 非零退出、timeout 顺序串行验证。首场景在原固定1,400/1,400/2,048 MiB准入处被拒绝：四次物理余量为1,097、1,115、1,108、1,142 MiB，可用提交余量390、418、407、444 MiB，磁盘52,021 MiB，现存Java均0。收据为 `admission-resource-blocked`，`process.started=false`，受测子进程与通过场景均0；后两场景未调用，没有重试、降门槛或启动Java/Maven。这只验证了此次真实资源拒绝，不认证原生Job启动/清理路径。脚本、原始收据及输入哈希另存[public准入证据](evidence/p11/public-guard-admission-20261206/summary.json)，旧归档保持原样；下列mock和旧driver结果保留各自范围。

2026-12-06，根代理本轮在 Windows 串行运行当前 **66 项纯 mock 测试，全部通过（0.645 秒）**，包括未知 Linux 启动身份与多挂载可见祖先回归。子代理没有启动 Python、Java、Maven、Linux 实机或原生子进程。

mock 覆盖准入、运行期阈值、预算、超时、失败收据、归属清理、Linux cgroup/proc 解析、Windows 挂起→归属→恢复顺序与 batch 拒绝规则；它不证明 Windows Job Object 原生执行、Linux 真实进程组/cgroup 行为或 JVM 构建通过。共享模块当前没有这两类真实平台验收结果，旧 `.work` 驱动的原生结果也不自动认证本模块。

CI workflow 已将上述九个原直接 Java/Maven 启动阶段接到固定 wrapper，并在 `always()` 工件上传中保留 `target/ci-guards/**`。本轮九阶段 wrapper 的25项、结算锁清理14项、签名分类及命令参数11项纯 mock/临时文件检查通过。结算锁先尝试停止全部登记进程，再各自限时 drain；单个清理异常不跳过后续进程，原主异常附加清理诊断，清理失败不能输出成功结果。Windows TEMP 短名/长名导致的首轮25项测试失败记录与修复前两份脚本单独保留；修复仅把测试 fixture 的目录 canonicalize，未放宽生产路径检查。

这些是代码接线与替身回归，没有执行九阶段真实命令或 GitHub CI；新版共享守卫仍无 Windows 原生、Linux 实机认证。阶段外的 Python/Node 单元检查、工具 setup 和 artifact action 不因此受共享守卫保护，也不代表双 JDK 或所有功能完成。本批独立输入、日志及失败历史见[CI 保护证据](evidence/p11/ci-process-guard-20261206/summary.json)，此前料理1.4.0归档保持原样。

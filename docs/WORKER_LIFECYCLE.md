# 工作线程关闭与目录所有权

P1实验室、P4无线、P5生态、P6工厂和P8竞技场比赛通过`PersistentWorker`运行。每个服务先取得自己的持久目录所有权，再读取服务状态；构造失败时释放已取得的所有权。四个命令服务各保持一个工作线程和128条待执行任务预算，实验室保持一个定时工作线程。P4启动加载仍同步完成；运行中的命令、tick和保存都交给无线工作线程。

## 停止顺序

1. 控制器标记关闭，停止接受新操作和投递玩家响应。已经进入实体/全局调度器的响应在执行时再次检查关闭状态。
2. 工作线程停止准入，最多等待5秒处理已接受任务。实验室和无线把最终保存排在已有工作之后，仍由服务所属线程执行；之后的周期tick不继续运行。命令执行器额外预留一个只供关闭使用的最终检查点槽，普通任务仍限制为128条。最终检查点入队和停止准入在同一锁内执行，重复关闭不会重复入队。
3. 超时或调用方被中断时取消尚未执行的任务，中断当前任务，再等待最多1秒。取消不是完成确认；已开始的操作可能尚未结束，也可能已经原子提交。
4. 只有执行器终止才释放目录锁。未响应中断的任务仍持有目录，新实例启动被拒绝，避免旧操作与新实例覆盖彼此的文件。晚到写入结束后可重新启动；进程退出由OS释放锁。

`ShutdownResult`记录终止、目录释放、是否请求强制中断、取消数量和调用方中断。调用方中断标记保留。插件逐服务清理，单个运行时异常不阻止其余服务关闭；只有所有服务成功停止且实验室/radio最终保存成功才记录`StarGenesis stopped cleanly`。未完成时记录明确错误，不能把`shutdownNow()`返回当作线程已经退出。

排队但未开始的命令只存在于内存，关闭超时或进程崩溃后不恢复。重启读取最后成功原子提交的文件；用户可从dashboard/replay核对结果。实验室/无线最终保存失败或最终任务被取消时保留最后有效检查点，仍可能丢失其后的未保存步骤，不能报告干净退出。P4无线/P5生态/P6工厂/P8比赛将命令绑定玩家连接，断线、重连和关闭时跳过尚未开始的旧连接命令，已开始的操作可继续提交。生态、工厂和Arena关闭还先取消当前区域授权等待；持久生态舱、组织和比赛不因断线删除，见[生态命令授权](ECOLOGY_COMMAND_AUTHORIZATION.md)、[工厂命令授权](FACTORY_COMMAND_AUTHORIZATION.md)及[竞技场比赛授权](ARENA_COMMAND_AUTHORIZATION.md)。关闭后的玩家通知不影响已提交结果；满队列退出清理和恢复规则见`PLAYER_COMMAND_LIFECYCLE.md`。

## 目录锁合同

显式启用的P9复核worker持有`settlements/.worker.lock`，由`SettlementController`与诊断worker统一启停；默认关闭时不创建它。初始化复核失败会清理已打开的诊断worker，关闭时先复核再诊断，二者异常清理独立。复核在途provider或磁盘调用未退出时继续持有lease，新实例不能重开同目录；命令结果及取消边界见`SETTLEMENT_REVIEW_COMMANDS.md`。这一新增开发路径未经过实际服务器验收，不改变历史启停证据范围。

复核另有30秒开始期限，覆盖排队和saga锁等待，在读取记录前检查；已开始的存储动作不受此开始期限中断。玩家可按原receipt请求取消，取消与实际提交竞争时仍返回真实落盘结果。取消的排队任务不会立即从worker队列移除，结果保留期结束也须等该任务实际消费或worker完全停止才释放命令额度。

| 服务 | 相对插件数据目录 |
|---|---|
| Lab | `labs/lab/.worker.lock` |
| Radio | `radio-runtime/.worker.lock` |
| Ecology | `ecology/.worker.lock` |
| Factory | `factory/.worker.lock` |
| Arena比赛 | `arena-matches/.worker.lock` |
| Publisher命令 | `.publisher-commands/.worker.lock` |
| 私有导入命令 | `.import-commands/.worker.lock` |

P10命令各有一个32项请求/结果预算的worker，启动打开仓库、运行期后台存储，执行前通过玩家/全局调度器或RCON当前领取调用复核权限。关闭时取消未开始请求并唤醒权限等待，已进入存储的操作仍可能提交；实际退出前继续持有上表目录锁。结果编号仅在内存保留，完整规则与单测范围见`DESIGN_COMMAND_WORKER.md`。它们不改变历史四锁/五锁实服证据的覆盖范围。

文件保持存在，不删除、不改成存档，也不计入比赛JSON目录容量。真实路径用于归一化身份，目录或锁文件的直接符号链接拒绝。OS文件锁排除不同进程；同一JVM还使用`dev.stargenesis.runtime.workerLease:<real lock path>`字符串系统属性预留，值为本次运行的随机token，按token释放。它跨插件类加载器共享，避免POSIX上“打开再关闭一个重复文件句柄”可能释放当前进程原有锁的问题。不能清除这些内部属性、删除持有中的锁文件，或让不遵守该协议的旧版本并行使用同一目录。

这不是存档格式迁移。原有schema、引擎版本、身份、回放hash和保存预算保持不变。无线worker锁目录只保存所有权标记，日志仍位于原`radio-state.json`和归档目录；原文件锁/CAS继续校验每次持久化。单测仍可独立构造持久层；生产控制器必须先取得worker所有权。锁只保护上述后台服务，不能据此推断蓝图/程序同步编辑、真实结算provider、第三方插件、网络文件系统或多主机集群已通过验收。

## 验证范围

单元回归覆盖顺序排空、准入与队列上限、取消未运行任务、调用方中断、忽略中断、独立类加载器竞争、失败任务后续执行、最终实验检查点和真实生态存档恢复。`scripts/test_worker_directory_lock.py`使用独立JVM验证正常释放、关闭超时仍占用、同JVM/类加载器拒绝后OS锁仍有效，以及终止持锁进程后的重新获取。CI在Linux Java21/25运行探针。

```sh
python scripts/test_worker_directory_lock.py --java-home /path/to/jdk --plugin-jar stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar --output .work/worker-directory-lock.json
```

这些测试不等于Paper/Folia实服插件重载、玩家断线或关服验收。后续仍须在目标服务器验证关闭日志、实体调度回调和存档续跑；未响应中断的任务不能被Java安全强制终止，当前行为是隔离目录并明确报告未完成。

2026-11-26新增Paper/Folia各三次启动的正常关服/重启实服证据：四个worker锁每次退出后均由宿主独立获取，实验室运行中关闭保存并恢复同一场次，生态/工厂/Arena保留已提交状态。最后只读启动和关闭不改写六份存档。见`SERVER_LIFECYCLE_TEST.md`和`docs/evidence/p11/server-lifecycle/summary.json`；这不扩展为插件热重载、强制崩溃或不同region验收。

2026-11-27无线worker批次在Java21/25各通过738项测试，包含满队列最终槽、忽略中断、最终保存失败和取消的新增回归。Paper三次启动均正常关闭，五个目录锁逐一重新取得，三个自动客户端验证归档和硬断线重连。Folia服务端正常启停，但客户端原生内存分配失败，未完成玩家流程；后续内存准入未满足。原始结果见`evidence/p4/radio-worker/summary.json`，不能将旧四锁或本批Paper结果作为新工件Folia流程通过的证据。

P9默认关闭的执行worker另持有 `settlements/.execution/.worker.lock`，与根目录复核及 `.diagnostics` 诊断worker并存，共用根仓库的saga排他锁。统一控制器依次关闭执行、复核、诊断，后续启动失败清理已打开实例；运行调用未退出不释放执行lease。启动期限、权限调度、取消和真实提交边界见 `SETTLEMENT_EXECUTION_COMMANDS.md`。

P9默认关闭的迁移worker另持有 `settlements/.migration/.worker.lock`，与执行、复核、诊断worker并存；完整迁移在共享saga锁下进行。统一控制器支持四worker失败清理，关闭顺序为迁移、执行、复核、诊断。不可中断策略仍保持lease至实际退出，原子提交中取消返回真实结果。见 `SETTLEMENT_MIGRATION_COMMANDS.md`。

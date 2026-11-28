# 结算接入与恢复合同

真实交易入口默认关闭；已实现的可选执行主机见 [SETTLEMENT_EXECUTION_COMMANDS.md](SETTLEMENT_EXECUTION_COMMANDS.md)。以下是P9 adapter的接入条件，不代表任何真实provider已通过验收。现有StarCore公开转账没有外部幂等键，不能用本地文件记录代替外部资产系统的原子幂等机制。

## 外部结果与幂等键

付款、交付、补偿各使用一个由saga UUID与phase固定派生的key。相同key必须持久绑定完全相同的source、target、asset、assetId和amount；不同payload不得复用。去重记录与资产变化必须由provider原子执行并在重启后可查。不能先转账、再另写本地“已执行”标记。

| API结果 | 必须保证的事实 |
|---|---|
| inspect: APPLIED | 相同完整operation已生效，结果已持久记录 |
| inspect: NOT_APPLIED | 权威确认没有生效，且没有仍可能随后生效的在途调用 |
| inspect: UNKNOWN | pending、查询不可用、结果冲突、记录保留期不足或其他无法证明结果的情况 |
| apply: APPLIED | 完整操作及其幂等结果均已持久提交 |
| apply: NO_EFFECT | 本次操作确定未产生副作用，也不会在返回后晚到生效 |
| apply: INDETERMINATE | 无法确认结果；后续须先查询，不能盲重试 |

coordinator把查询异常/null当作UNKNOWN，把调用异常/null当作INDETERMINATE。未知查询进入MANUAL_REVIEW，不确定调用保留可查询的原状态。查询到已应用的历史操作时，即使授权已过期也恢复该结果；过期仅阻止新副作用。交付未发生而付款已发生时进入补偿，已确认交付完成后不能因授权过期再次退款。

Capability的两个布尔值和evidenceId只是adapter声明，不能替代上述行为的真实故障验收。不能把最终一致的“暂时查不到”映射为NOT_APPLIED。

## 运行期间能力失效

`SettlementSagaCoordinator`固定构造时的完整`RecoveryDescriptor`值，包括Capability与资产权威/幂等历史域。`recoveryDescriptor()`必须从同一个provider快照返回这些声明；不能把分别读取的版本拼接成快照。`capability()`单独返回的旧声明不足以取得恢复资格，未实现新快照合同的旧adapter默认拒绝。新建交易在授权前后复查，非终局推进在查询、调用provider及状态保存边界复查；能力撤销、null、查询能力本身异常/LinkageError或快照任一字段变化均抛出`IllegalStateException`，不保存新的saga状态。相同请求的幂等begin与终局读取不依赖provider在线。

如果外部操作已提交，而返回时能力失效，本地仍保留原状态；原能力恢复后先按完整原操作查询，查到APPLIED才推进，不能再扣款/交付/退款。能力仍有效时，原有查询UNKNOWN、调用INDETERMINATE和授权过期语义保持。返回NO_EFFECT也须在能力仍有效时才能进入失败或补偿分支。

显式复核在一次reconcile内固定声明，三项查询各自前后和原子提交前复查，期间失效或更换证据不能保存混合记录。已有同一review请求在重新核对审核权限后仍可读取原记录，不要求provider在线；新复核可以在能力恢复后重试。

这些前后检查不是上游原子lease，不能检测两个检查之间发生且完全恢复的变化。真实adapter必须在`inspect/apply`内部持有正确操作lease，并保证停用、替换和在途调用满足前述合同。evidenceId是本次能力审计声明，不是资产权威域；正式接入仍须另外证明历史连续性，不能用相同字符串冒充。

单元回归覆盖五类能力失效、三个结算阶段、授权回调、查询/提交回调撤销或替换、NO_EFFECT、复核混合结果与恢复。真实文件仓库验证复核中断及付款已提交后能力撤销的原字节保留、重开仓库后只查不重复付款；外部资产提供方仍为测试替身。原始失败回归和最终结果见`evidence/p9/provider-capability/summary.json`。

## 原始资产权威与幂等历史绑定

`SettlementAuthorityBinding`分别保留credits与item的`assetAuthorityId`和`idempotencyHistoryId`。它们是精确、区分大小写的1–128字符ASCII标识，首字符为字母或数字，其余允许字母、数字及`._:/-`；不修剪、改大小写或按部署版本自动替换。相同经济系统丢失原幂等历史，也必须使用不同history域。声明相等不是provider身份认证、逐笔资产证明或历史仍存在的证明。

新建交易通过`createBound`把PREPARED/revision=0与原始绑定原子写入同一个schema-v3 envelope；后续普通状态替换和复核必须保留它。文件同时存储`reviewCount`与完整reviews，保持16条/64 KiB上限；部分写入、缺失字段、错误类型或不一致计数拒绝读取。不能先保存未绑定交易再补第二个文件。旧仓库默认拒绝新合同，不回退到`create`。

非终局自动推进和每次新复核，在外部查询前及保存前检查持久绑定与当前快照完全相等。协调器重建后即使接受了新的evidenceId，仍必须核对原始credits/item两个权威与历史域；替换任一域均不能继续旧交易。旧schema-v1/v2文件仍可按原结构读取与校验，但没有绑定；新coordinator拒绝对它们执行自动推进或新复核，不按当前provider补认绑定。现有幂等begin、终局读取及重新授权后的同一review重试仅返回已有记录，不接触外部资产。独立的显式迁移协议见下节；不会自动迁移或更换已绑定权威。

这些持久声明仅增加恢复前提，不使生产交易具备启用条件。真实资产provider、操作lease、原子幂等历史、独立审核授权与实际故障证据仍须分别通过验收。

绑定合同、真实文件失败/重开、运行期间替换和严格JSON类型拒绝的原始回归及构建证据见`evidence/p9/authority-binding/summary.json`。数字不能经字符串强制转换成为权威标识；schema-v3解析在record构造前检查四个ID的原始JSON类型。

## 显式旧档绑定迁移 API

`SettlementBindingMigrationCoordinator`提供代码级迁移协议。它要求单独注入`SettlementBindingMigrationAuthorizer`，没有默认实现、玩家权限映射、Bukkit服务自动发现、配置开关或迁移命令。现有复核权限和交易permit不能直接当作迁移授权。部署策略必须认证外部证据，把指定旧文件中的完整交易与两种资产的原始权威、仍保留的幂等历史逐一关联；当前provider的声明、操作者填写的字符串或测试替身的授权均不能替代这项证明。协议和存储机制已有默认关闭的 [迁移命令主机](SETTLEMENT_MIGRATION_COMMANDS.md)，真实可信迁移策略仍待接入。

调用方先用`repository.bindingMigrationSource(sagaId)`读取经过现有完整性校验的未绑定v1/v2文件。返回的不可变source包含文件格式版本、完整saga、完整复核历史，以及对同一次有界读取所得原始字节计算的SHA-256；空白变化也会改变此哈希。随后显式构造`SettlementBindingMigrationRequest`，固定migration UUID、saga UUID、独立审核员UUID、预期revision、原始文件哈希、credits/item的四个权威/历史标识和1–256字符case reference。交易参与者不能审核，已绑定的v3/v4文件不能再次认领绑定。

`migrate(request, logicalTick)`在整段saga排他锁内加载原始source，核对请求，再调用独立策略授权和重核同一grant。新迁移时逻辑tick不得早于已有最后一次复核。默认`verify`要求相同输入得到相同policy/evidence；一次性签发策略须覆写它来验证原凭据。授权拒绝、null、运行时异常、LinkageError和证据替换均在发布前拒绝。仓库提交入口重新读取源文件，同时比较原始哈希和完整source，防止批准期间的文件替换或保留哈希而改写快照。仓库方法与`commitReview`一样是受信内部API；调用方负责通过对应协调器执行独立授权。

一次成功提交把原saga、原permit、原revision、全部复核历史、获准绑定和完整迁移审计写入同一个schema-v4 envelope，原子替换原文件。迁移不推进交易状态，不调用provider，也不创建新的扣款、交付或退款授权。后续自动恢复仍检查该绑定与provider的恢复快照完全相等；历史结果、授权过期和退款规则保持原义。普通replace和新复核必须保留原迁移审计、原复核前缀及从迁移快照合法推进的状态，新复核时间不得早于迁移记录。

同一请求重试先重新取得并验证当前迁移授权，再返回原审计，不改写原授权证据和迁移时间；当前策略可签发新的审核证据，但不能修改已保存记录。不同请求、migration ID、绑定、审核员或case均不能替换原迁移。仓库直接重试只接受完全相同的审计对象。写入前失败保持原旧档；写入已完成但响应丢失时可按原请求重试。该协议只协调遵守相同锁协议的写入者，不提供跨外部策略和文件提交的原子授权lease，也不证明SHA-256声明本身可信。

v4保留完整迁移时快照和历史，因此审计本身也占用原有64 KiB文件预算；迁移后历史增长同样受16条复核/64 KiB上限约束。空间不足时在写入前拒绝，不截断历史、不分开提交绑定，也不放宽文件读取限制。调用方应保存原文件用于外部证据核验。旧版本不能读取v4；不能通过删除迁移字段或改schema编号降级。新的迁移API未改变普通新交易使用v3、未迁移v1/v2保持可读的规则。

## 仓库和线程范围

`SettlementSagaRepository.withExclusiveSaga`同步执行整个begin/advance。在同一范围内读取当前状态、查询外部结果、检查授权、调用provider并提交新revision。实现必须协调所有共享同一存储的实例与进程；只在最终replace时做CAS无法阻止并发过期分支抢先提交。

Paper按真实目录与完整saga UUID共享JVM监视器，并在整个操作期间持有原有`<UUID>.lock`文件锁。不同类加载器的并发调用等待同一交易释放；不同UUID或不同目录不再因UUID哈希相同而互相阻塞。同一运行时的相同saga可重入读写，嵌套不同saga或不同目录拒绝。跨类加载器的同线程嵌套在获取其他监视器、打开第二个文件描述符之前拒绝，并统一报告仓库存储错误，避免锁顺序死锁及关闭描述符影响既有锁。正常返回、运行时异常和Error均清理线程占用；缺失目录或非法锁文件不会执行回调。

仓库记录创建时的真实目录，读写与锁文件都使用该路径；原入口解析到不同目录时拒绝继续。该协议要求合作写入者保留锁文件和目录，并保持JVM共享状态有效；新旧锁实现混用未得到保证。同步等待没有硬时限，外部调用必须有有限超时，任何异步外部工作仍须满足上表的在途查询语义。文件锁不替代provider端幂等性，也不保证网络文件系统或跨主机部署已验收。

2026-11-27新增12项锁回归，旧实现复现5项失败；最终136项结算/Arena定向测试与Java21/25各755项五基础模块测试通过。真实文件及独立JVM验证正常/异常退出释放、跨类加载器拒绝后仍持有OS锁，Windows路径大小写别名可重入。Windows旧实现的OS锁保持测试也通过，因此这些结果不证明曾发生POSIX锁丢失；非Windows父目录符号链接分支、本轮Paper/Folia热重载及网络存储均未运行。首次完整运行的磁盘错误及后续稀疏夹具修正保留在[结算锁开发证据](evidence/p9/file-lock/summary.json)。

新写入只能从PREPARED/revision=0开始。普通替换固定原请求与permit，保留现有状态图和revision竞争检查，终局及MANUAL_REVIEW不能由普通replace重开。

## 显式复核与对账

`SettlementReviewCoordinator.reconcile`提供可测试的复核协议，现由默认关闭的玩家复核命令调用，配置与权限见`SETTLEMENT_REVIEW_COMMANDS.md`；下述诊断命令只读取已有记录。调用方提交review UUID、saga UUID、独立审核员UUID、预期revision和1–256字符case reference，不提交想要的资产结果。买方、卖方和原actor不能审核本交易；独立的`SettlementReviewAuthorizer`必须按实际部署策略授权，并返回绑定本次审核的policy/evidence ID。交易原permit保持不变，旧交易授权过期不阻止查询历史事实。

整个复核在相同saga的JVM/OS排他锁内完成。先核对身份、revision、历史预算及原始绑定，再核对审核授权，并以原有完整payload和幂等key查询付款、交付、退款。复核不调用`apply`。只有以下一致组合能够离开MANUAL_REVIEW：

| 付款 | 交付 | 退款 | 保存后的状态 |
|---|---|---|---|
| NOT_APPLIED | NOT_APPLIED | NOT_APPLIED | FAILED |
| APPLIED | APPLIED | NOT_APPLIED | COMPLETED |
| APPLIED | NOT_APPLIED | APPLIED | COMPENSATED |
| APPLIED | NOT_APPLIED | NOT_APPLIED | COMPENSATION_REQUIRED，后续由原coordinator执行幂等退款 |

一次复核固定最初取得的审核授权，并通过`SettlementReviewAuthorizer.verify`在每项资产查询前后及最终绑定检查后、提交前重新核验。查询边界的核验位于provider能力回调之后，且不在“provider异常转UNKNOWN”的catch内：权限失效、验证异常或LinkageError直接中止，保留原记录，不追加“未解决”审核。默认verify用同一snapshot/request/tick重新授权并要求policy/evidence完全相同；会签发一次性凭据的策略须覆写verify来验证原凭据，不能把每次重签当成原授权仍有效的证明。已提交review的重试取得并验证当前授权，然后返回原历史，旧审核证据不改写，也不要求provider在线。

Paper已提供`PlayerSettlementReviewAuthorizer`作为玩家权限策略组件。它绑定实际Player对象、UUID和独立请求会话，不能由调用者指定另一个审核员；构造时和每次核验都要求插件启用、当前线程拥有该玩家区域、玩家在线且Server按UUID返回同一个Player对象，并检查`stargenesis.settlement.review`。该权限默认false，OP与诊断权限均不自动赋予它。权限解析回调后再次检查插件和会话；`close()`永久关闭该策略实例。授权摘要用带长度的UTF-16字段编码，绑定review/saga/reviewer、revision、完整case、逻辑tick、原交易hash与permit、待审状态和本实例会话；它是审计关联摘要，不是签名或可独立使用的访问令牌。

`PlayerSettlementReviewService`实现权限调度与后台复核的交接；插件现通过默认关闭的`SettlementReviewController`接入命令和生命周期，运营方未被自动赋权。启动时`open`创建仓库并取得worker目录lease；`submit`必须在玩家所属区域调用，先检查当前会话与显式权限，再捕获EntityScheduler、请求与逻辑tick，返回`Submission`，不读写交易文件或调用provider。无权限、离线/替换会话、满队列和已关闭服务同步拒绝。一个专用串行worker执行原coordinator，队列可配置1–128项；每次权限核验通过捕获的EntityScheduler运行回调，只有worker等待结果。每次等待时限必须大于0且不超过5秒，包含调度与回调耗时；超时、线程中断、调度拒绝/退役、权限错误均中止复核。重复、取消后迟到及超时后返回的回调不能被接纳为有效授权。调度器自身仍须遵循非阻塞的Paper API合同，以上时限不是对任意第三方回调的强制终止。

请求有从准入起30秒的开始期限，包含worker队列和saga锁等待，使用单调时钟。worker开始时、等待锁前和取得锁后读取记录前检查，达到期限以取消异常结束，连已保存审核的重试也不能绕过。此期限不是执行超时：进入saga动作后的查询、授权和保存不再检查开始期限；也不由独立计时器移除队列任务，阻塞请求仍需等待worker检查。

`Submission.cancel()`撤销请求并唤醒权限等待；尚未开始的任务立即以取消结束，已运行的任务等实际退出后完成。`Submission.isDrained()`在任务被worker实际消费并返回worker侧完成回调后才为true；若关闭丢弃了排队任务，则须等worker完全停止才为true。调用者不能仅凭取消结果完成便释放排队额度；命令的`reconcile-cancel`、结果和额度规则见`SETTLEMENT_REVIEW_COMMANDS.md`。关闭服务先停止准入、逐项撤销请求，再有界等待worker退出和尝试中断。阻塞的provider或文件操作不一定响应中断；结果保持待定，目录lease直到worker实际终止才释放，其他服务无法提前重开。同一saga锁等待后的回调再次检查请求有效性，等待期间已经取消的任务在取得锁后拒绝读取。最终提交入口也检查取消，但检查与实际调用并非原子操作，取消仍可能与检查后开始的提交竞争；成功落盘时返回真实成功，不能把已提交结果伪报为取消，也不承诺取消可以回滚文件。

结果以只读`CompletionStage`视图交付，取消其`toCompletableFuture()`副本不等于取消工作，须显式调用`Submission.cancel()`。完成回调没有Bukkit线程归属，可能在worker或取消/关闭调用线程内同步运行；回调应短小，玩家消息须重新调度到所属区域，不能在区域线程join结果，也不能在worker回调里等待自身关闭。实际provider必须支持后台调用、有界外部超时及既有幂等/连续性合同；不能从后台直接访问玩家背包。

这些前后检查不是跨权限系统、provider和文件仓库的原子lease；不能证明最后检查与实际提交间没有撤权，也不能发现两次检查间短暂撤销后恢复的权限。真实启用仍须可信provider、运营策略和实际故障证据；命令接入本身不证明这些条件。

本批新增25项单元回归，实际文件验证撤权/证据替换/权限错误不改写状态与历史，恢复权限后同一review ID可重试；Bukkit代理验证玩家身份、区域线程与权限策略。原实现先复现8项失败，后续检查顺序再复现1项；最终156项结算定向测试与Java21/25各780项基础模块测试、98份报告通过。原始失败、最终日志、源码和219份报告见[审核授权开发证据](evidence/p9/review-authorization/summary.json)，不代表Paper/Folia实际权限插件、线程调度或生产运营验收。

后续调度服务批次新增23项回归，使用真实文件与独立线程验证权限和阻塞操作分离、队列容量、取消/关闭、超时/中断、退役/重复/迟到回调、连接替换、目录lease以及提交中取消。新增回归分别复现了首版服务的退役后授权接纳和无权限请求提前入队；修复后最终179项结算定向测试与Java21/25各803项基础模块测试通过，各99份报告、零失败/错误/跳过。两JDK的308个输入文件相同；原始失败、修改前的802项中间全套结果、最终报告和源码见[后台复核开发证据](evidence/p9/review-worker/summary.json)。调度器和Bukkit对象使用受控代理，没有实际Paper/Folia、生产provider、候选或正式发行验收。

任一UNKNOWN、异常/null结果或矛盾组合继续保持MANUAL_REVIEW并保存此次未解决的复核记录。此前已确认APPLIED的操作不能因后来的NOT_APPLIED而被抹除。历史结构校验仍只承认原coordinator可能产生的旧v1停止来源：revision 1/2的EXTERNAL_OUTCOME_UNKNOWN，以及revision 3的COMPENSATION_OUTCOME_UNKNOWN或COMPENSATION_REJECTED；后两条路径都已经确认付款。符合旧结构也不会赋予未绑定记录新复核资格；来源不明的旧文件同样拒绝，不能仅凭人工填写“成功”或“失败”放行。

每条记录保留前后完整snapshot、审核请求/授权、provider capability evidence、逻辑tick、之前确认的操作与三项新查询结果。新绑定交易的状态、原始绑定与有序记录写入同一个schema-v3 envelope，一次原子替换发布；旧schema-v2复核文件保持读兼容及未绑定身份。后续普通退款恢复必须保留记录。最多16条复核且总文件仍限64 KiB，合法旧permit较大时可能更早达到字节上限，失败不截断历史。相同review ID/相同请求重试重新检查审核权限，然后返回原记录，不重复查询或改写；复用ID修改请求或过期revision拒绝。

记录中的provider evidence是adapter的能力声明，审核授权证据由部署策略提供；它们都不是provider签署的逐笔收据，也不独立证明真实资产变化。磁盘历史进行结构、身份、状态和顺序校验，不是对恶意文件重写的数字签名证明。执行/迁移主机已提供默认关闭入口，生产启用仍需要实际provider审计、独立授权策略接入及运营流程验收。

## 已保存记录的诊断命令

默认关闭的主动复核入口另见`SETTLEMENT_REVIEW_COMMANDS.md`。下述`status/inspect/reviews/review`始终只读取持久快照，使用独立的inspect权限；`review`查看已有记录，不是`reconcile`执行入口。

`/genesis settlement`注册以下只读入口，使用`stargenesis.settlement.inspect`权限，默认仅OP；控制台及明确取得该权限的玩家可用。每次命令和补全都重新检查权限，拒绝或参数无效时不读盘。补全只提供命令词及页码，不枚举交易或审核ID。

| 命令 | 输出 |
|---|---|
| `status` | 当前执行配置状态，可查看持久记录；启用配置不证明 provider 就绪 |
| `inspect <saga-uuid>` | 同一快照的状态、revision、交易双方、数量、request hash、审核数量、原始资产/历史绑定及已有迁移编号 |
| `reviews <saga-uuid> [1-4]` | 每页4条审核，最多16条，显示审核人、前后revision、结果与case reference |
| `review <saga-uuid> <review-uuid>` | 指定审核的授权证据、provider声明、已知操作和三阶段历史观察结果 |
| `migration <saga-uuid>` | 已保存的绑定迁移编号、审核员、时间、case、原文件哈希、原格式/状态/revision/审核数量、迁移授权证据及绑定 |

记录来自`plugins/StarGenesis/settlements/<完整UUID>.settlement.json`。仓库在插件初始化时创建目录；查询不存在的UUID不会创建交易、saga锁或临时文件。`FileSettlementSagaRepository.inspect`只打开一次有界文件，把已有完整性检查通过的状态、审核、绑定和可选迁移审计一起返回。合作写入者以原子替换发布时，诊断返回读取到的整份旧或新记录，不混合不同读取的版本；它不等待操作锁，也不证明在途资产操作已完成。根目录被移除或替换为非目录、记录超64 KiB、身份/历史/JSON校验失败时报告不可读，不输出半份结果。

schema-v1/v2没有原始绑定，显示`UNBOUND_LEGACY`并保持原字节；v3/v4显示`RECORDED`，表示已记录声明，不代表当前provider已认证或可恢复。v4的`inspect`另列迁移编号与原格式/revision；`migration`最多9行，区分“交易不存在”“记录没有迁移审计”与“已有迁移审计”，不重验当前迁移策略或重新签发授权，不输出原交易permit证据。所有结果注明是持久快照、未查询外部资产。这些只读诊断命令没有交易执行、复核提交或迁移写入路径；查看记录不授予审核或迁移权限，真实交易启用条件保持原合同。

诊断控制器现通过`SettlementDiagnosticsRuntime`后台读取和格式化，插件启动时建立专用串行worker并持有`settlements/.diagnostics/.worker.lock`，关闭时显式停止。独立子目录lease不占用未来复核worker的目录lease；诊断只观察原子发布的整份快照，不持有saga排他锁。最多32项请求/结果槽，额度包含排队、正在读取、待回复及待领取结果；满额立即提示繁忙，不扩展队列。同一玩家UUID、本地控制台和全部轮询sender分别最多占8项，玩家重连及RCON更换sender不能重置额度，检查与占槽使用同一临界区。所有无专属调度器的sender共享轮询额度；该限制不声称识别各RCON操作者，也不保证严格公平调度。

每项从受理起有效10秒，权限等待、读取完成、回复和领取都检查有效期。过期使结果失效，但排队/运行中的任务继续占名额，直到worker实际排空或读取返回；同一过期轮询查询尚未退出时返回繁忙，不再排队读取。已完成的待回复/待领取结果在回复、领取或过期清理时释放名额，重复回调不能多释放；领取已有有效结果优先于新请求额度检查。没有新请求时，已过期待回复/待领取对象可能留到回调、下次请求或关闭才清理，但总量仍受限。关闭永久停止准入后可清空结果索引，被阻塞的磁盘调用仍由worker及目录lease保持生命周期约束。

玩家提交和返回在其所属区域执行，捕获实际Player对象与UUID；排队后的读前权限通过EntityScheduler重新核验，发送每一行前再次检查权限、在线状态、同一Player身份和插件状态。本地控制台对应global region scheduler。未授权、错误区域、断线/替换会话、停用、超时、调度拒绝或退役都会停止后续处理；重复回调不重复读盘或发送。撤权发生于读取期间或已发送一行后，剩余内容被抑制。检查与后续操作之间没有跨权限系统的原子lease，已发送内容无法撤回，也不能证明最后检查之后没有权限变化。

RCON及其他非玩家、非本地控制台sender只在其命令调用线程读取权限和写回复，避免命令已返回后写入失效的响应缓冲。第一次有效查询返回“查询处理中”，再次执行完全相同的查询领取已有结果；未完成的同查询合并，不重复读盘，领取后下一次重新读取。结果按解析后的action/saga/review/page共享，当前持有inspect权限的调用者可领取；该权限本来允许读取全部saga，结果不按原sender身份隔离。原sender不被后台任务保留；受理时的权限允许这次只读任务，领取时和每行发送前重新核验当前调用者权限。

关闭先失效所有请求并唤醒权限等待，再有界等待worker。被阻塞的文件读取可能不响应中断，其目录lease直到线程实际终止才释放，并阻止新诊断worker提前重开；关闭后的迟到结果不发送。10秒是结果有效期和权限等待上限，不能强制终止底层磁盘调用。Bukkit调度方法和权限插件须遵守其线程/非阻塞合同。

case、reason和证据文本按160个Unicode码点截断，控制字符、格式控制符和Minecraft颜色前缀转为空格；每次响应最多9行，审核分页最多5行。读取与格式化失败使用固定提示，不泄漏解析器错误或本地路径。64 KiB、队列及输出限制不是生产性能验收。

## 可执行验证与剩余验收

2026-11-28诊断worker新增23项回归，真实文件与独立player/global/worker线程验证权限撤销、身份替换、队列容量、结果过期、RCON同步领取、关闭及目录lease。修改前控制器复现2项撤权后仍发送记录的失败，修复后202项结算定向回归通过。Java21完整运行826项/100份报告通过；Java25最初在全部报告写完后发生原生内存提交失败，不视为完整成功，随后4个192 MiB堆批次正常退出，逐项覆盖同一826项用例。两JDK使用相同310个构建输入，原始失败、320份报告与源码见[诊断后台读取证据](evidence/p9/diagnostic-worker/summary.json)。当前运行路径已接插件启停并通过编译和代理测试；实际Paper/Folia、RCON生命周期及阶段验收仍暂缓。

同日补齐请求准入与过期处理。原实现先复现3项失败：单调用者可继续占满全局槽、慢查询过期后提前释放槽、同一过期轮询查询再次入队。新增11项回归覆盖玩家/控制台/轮询额度隔离、重连UUID、并发最后名额、32项总上限、满额领取、逐项过期、排队任务排空、重复回复及慢读取返回前保留名额。Java21/25分别从隔离源码重新编译五个基础模块，各执行64项相关测试（诊断运行时32、控制器14、worker12、目录锁6），失败/错误/跳过均0，原53项相关用例完整保留，具体用例一致；模块边界通过。316份输入与9份原始报告见[诊断准入证据](evidence/p9/diagnostic-admission/summary.json)。本批未重跑整仓默认测试、可选桥接或实际服务器，真实结算执行与复核服务注册未改变。

2026-11-27诊断入口新增20项单元测试：控制器直接接收`CommandSender`代理验证权限、分页、参数和文本边界，真实文件验证v1/v2/v3读兼容、16条历史、持锁时读取、读取后原子替换和无写入副作用。119项结算定向测试通过；最终Java21/25各743项五基础模块测试、95份报告通过，失败/错误/跳过均为0。日志兼容调整前的Java21结果也保留，最终两个JDK的源码输入一致。完整日志、源码、报告和边界检查见[诊断开发证据](evidence/p9/diagnostics/summary.json)。插件注册与命令路由经过编译，本批未在Paper/Folia执行新命令，也未构建候选包或验证真实资产。

单元测试覆盖付款/交付在途时的过期恢复、同请求并发begin、其他saga推进、真实文件写盘失败后付款/交付/补偿重试，以及旧v1已付款记录恢复。provider为内存测试替身，不是真实资产验收。

2026-11-27 的故障回归在付款、交付和补偿三个阶段实际注入查询 null/异常，以及外部提交前后丢失返回值或抛异常。查询不确定时进入复核且不调用 apply；调用结果不确定时保留原状态，后续先查询，已提交副作用不会重复执行，原请求、permit 和权威绑定保持。修复了测试替身未接入故障开关的问题；本批不修改生产协调器，也不证明真实资产系统的持久幂等性。

本地跨进程文件锁探针使用临时目录和两个受限JVM，分别测试正常释放与终止持锁进程后等待者继续：

```sh
python scripts/test_settlement_process_lock.py --java-home <JDK> --plugin-jar stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar --output .work/settlement-process-lock.json
```

实际接入还须记录provider/API版本、授权策略、幂等保留期与查询一致性证据，并在其测试环境验证重复/并发key、payload冲突、进程重启、超时后晚到、三条腿的提交后本地写盘失败、退款失败和人工复核。只有实际API和故障证据满足合同，才能提出启用真实交易的变更。

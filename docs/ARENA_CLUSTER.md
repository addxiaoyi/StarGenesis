# P8 房间复制与自动接管

`arena-cluster` 提供可选的 etcd 多数派存储。一个网络在任一时刻只有持有效租约的房间服务器可以提交修改；其余后端查询当前服务器并转发玩家请求。默认关闭。旧的独立房间和 `arena-relay.authority-server` 静态模式继续可用。

2026-11-30，认证远程竞技请求更新玩家通知路由时，仅在当前玩家尚无条目且4096项路由表已满时清理过期条目。已有玩家直接刷新其来源peer及五分钟期限，未满时直接加入新玩家，省去每条请求的全表扫描。通知入口继续逐次检查过期时间及本地在线状态；路由容量、请求期限检查、命令解析和后台执行顺序保持。交叉源码复核及13:42 UTC跳过测试的Java21五模块生产编译通过，耗时及内存数值继续待量化。

2026-11-30，自动超时推进在每个房间的关闭检查后、到期判断前读取当前单调时间，再以同一值推进该房间。前面房间的同步保存耗时反映到后面房间的当前时间，消除整批复用旧时间造成的新回合窗口缩短。本地及集群模式保留原遍历、保存、内存替换与通知顺序；本房间自身提交和后续排队耗时继续原调度语义。交叉源码复核及12:39 UTC跳过测试的Java21五模块生产编译通过。

2026-11-30，竞技worker意外故障时，服务释放本机所有权状态并撤销托管路由，保持原故障状态与本地重启提示。此前已入队的集群远程请求在恢复错误分支返回`null`，结束本次尝试并释放准入；源端已有持久发件箱记录按原始期限发现当前所有者并重试。新远程请求沿现有托管检查处理，旧租约按原期限到期，维护及最终清理沿原顺序执行。本地与静态托管模式保留原错误反馈。交叉源码复核及12:33 UTC跳过测试的Java21五模块生产编译通过。

## 状态与接管

- 每个房间独立存储完整检查点、固定发布规则及其精确传递依赖。恢复时重新验证设计哈希、依赖权限、房间校验和、模拟状态哈希、席位及跨房间玩家唯一性。复制数据只供现有房间恢复，不写入接管服务器的发布目录，也不能代替审核发布。
- 多个候选后端竞争一个 20 秒 etcd 租约。持有者每约 5 秒续租，并在每次读操作前、每次状态提交中校验租约、不可重用的进程令牌、所有权修改版本和网络配置。房间写入还比较此前读取的 etcd 修改版本。旧进程即使仍在运行或恢复联网，也无法以过期所有权写入。
- 网络超时、失去多数派、比较失败或提交结果不明确时，立即丢弃内存写入权及缓存。不能声称失败请求一定未提交。后续持有者重新读取全部已提交房间后才开放操作；不会从本地旧文件回退，也不自动重放未确认的房间创建。
- 接管保留已经提交的本回合私有动作，并重新给予当前回合 30 秒。这个期限与当前单机重启恢复一致；频繁故障会延长比赛，应纳入实际竞技运营规则。
- 删除也经过相同的所有权及房间版本比较。已删除的房间不会因旧节点重连而恢复。

所有权检查在比较事务中包含默认线性一致性的 owner 读取。etcd 会把只有比较、空 success/failure 分支的事务视为成员本地读取；它能在失去多数派后返回旧状态，也可能因成员落后而误拒绝刚取得的所有权。因此，不能以空事务成功代替当前多数派确认。读取超时按现有规则撤销本地所有权，重新接管后才恢复查询。房间写入本身仍以多数派事务比较所有权和版本。

集群拥有最多 256 个房间；每个房间的规则闭包最多 32 个设计，完整复制记录最多 512 KiB。超出预算时拒绝创建，不截断依赖。所有集群 HTTP 和房间操作在单独的有界工作线程执行，不在 Paper/Folia tick 线程等待网络。请求队列最多 256 项、等待最多 30 秒；单次 HTTP 包括响应体读取最多 2 秒，响应最多 800,000 字节。接管逐个读取房间并在读取期间续租。

2026-11-30，成功接管复用本次已完整恢复并通过跨房间名册检查的房间映射，省去发布前再次构造同一批房间、世界及名册集合。逐条复制记录仍先执行原完整验证，跨房间校验仍先于最后一次所有权确认及`ready=true`。服务收到成功结果后读取一次当前时钟，为全部返回房间重置30秒期限，再发布同一映射；网络读取及确认耗时保持在回合窗口之前，已提交私有动作、tick、revision及存储格式保持。本地恢复继续原列表恢复路径，读取或校验异常继续原所有权撤销流程。交叉源码复核及10:53 UTC跳过测试的Java21五模块生产编译通过，收益说明限于成功接管时省去的一遍整批恢复，耗时和峰值内存继续待量化。

## 配置

先准备由管理员管理的 etcd v3 集群及备份。正式容错需要在独立故障域部署至少三个成员；本仓库的本机三进程测试只验证进程和网络故障语义，不验证整机故障可用性。

每个 Minecraft 后端必须：

1. 启用 `protocol-relay` 和 `arena-relay`，为其他候选后端配置独立 peer HMAC 密钥，并保持 `arena-relay.authority-server: ''`。
2. 使用相同的 `network-id`、完整 `members` 名单和固定十进制 `etcd-cluster-id`。etcd v3 JSON 响应的 `header.cluster_id` 是该值；YAML 中必须用引号保存。不同网络使用不同 ID，对应 `/stargenesis/arena/<network-id>/` 前缀。
3. 通过 HTTPS 和双向 TLS 访问 etcd JSON gateway。客户端 PKCS#12 文件须含私钥和证书链；信任库须含专用 CA。两个库的密码从指定环境变量读取，不写入配置或日志。服务器证书必须包含配置地址对应的 DNS/IP SAN。
4. 清空旧模式中的活动房间后再启用。检测到本地 `arena-matches` 文件会拒绝接入并保留原文件。本版本没有在线迁移已有单机房间的入口。

示例（后端的 `protocol-relay.server-id` 分别为 `hub_a` 和 `hub_b`）：

```yaml
arena-cluster:
  enabled: true
  network-id: arena_prod
  etcd-cluster-id: '由管理员核对的十进制集群ID'
  endpoints:
    - 'https://etcd-a.example:2379'
    - 'https://etcd-b.example:2379'
    - 'https://etcd-c.example:2379'
  members: [hub_a, hub_b]
  allow-insecure-loopback: false
  tls:
    key-store: 'cluster/hub-a.p12'
    trust-store: 'cluster/trust.p12'
    password-env: SG_ARENA_TLS_PASSWORD
```

每个 HTTPS endpoint 必须是包含端口且不含路径、查询参数或凭据的 origin。客户端不跟随 HTTP 重定向。首次向 endpoint 写入前验证实际 etcd 集群 ID；之后每个响应继续复核。网络配置会以不可变 manifest 保存，成员列表和格式不同会拒绝接入。成员变更、etcd snapshot 恢复造成集群 ID 改变等操作需要显式停服迁移，不能直接覆盖 manifest。

etcd、其 CA/客户端证书和所有 Minecraft 后端管理员属于同一受信边界。JSON gateway 的 TLS 客户端验证不应被误认为按证书 CN 自动施加前缀 RBAC。本实现没有用户名密码认证或逐成员数据库权限隔离；使用专用 etcd/CA 与受限网络访问，所有获准客户端都须可信。恶意已安装插件或拥有 etcd 写权限的管理员不在隔离边界内。

`allow-insecure-loopback: true` 仅供显式本机实验；此时只接受 `http://127.0.0.1:<port>` 或 IPv6 字面 loopback，拒绝远程地址、`localhost` DNS、HTTPS 混用和带路径的地址。默认配置始终要求 TLS。

## 玩家命令与重试

竞技命令解析将席位与非负整数的固定表达式在类初始化时编译一次，周期重试、响应核对及目标接收复用`Pattern`。表达式、整串匹配、`join`短路判断，以及数字格式、解析、范围检查的顺序保持。2026-11-30 11:48 UTC交叉源码复核与跳过测试的Java21五模块生产编译通过，收益说明限于省去固定正则的重复编译，运行耗时及峰值内存继续待量化。

在任意成员后端使用：

```text
/genesis arena remote auto rooms
/genesis arena remote auto match <room-uuid>
/genesis arena remote auto join <room-uuid> <revision> <slot>
/genesis arena remote auto act <room-uuid> <tick> wait
```

其余 `remote` 子命令及 revision/tick 校验与现有竞技命令相同。指定某个成员 ID 也会选择当前房间服务器。房间创建仍须在当前持有者上执行 `arena play` 或对应菜单；网关会给出当前服务器提示。

集群使用带 HMAC 的 v3 竞技包，签名包含网络 ID、源/目标后端、玩家 UUID、原请求 ID、参数和过期时间。v1 独立包、v2 静态包不能进入集群模式。持久 outbox 保留原始请求字节，重发时重新发现当前持有者并用目标 peer 密钥签名；本机接管后可直接执行仍未过期的排队请求。更换持有者不会延长请求的 30 秒有效期。

2026-11-29 起，以上请求及通知仍使用 v3，响应改为 v4，并签署实际收到的完整请求正文 SHA-256。源端按响应服务器重建转发目的地后核对摘要，拒绝同 ID 不同命令、不同目标或无摘要的旧响应；原始 outbox 字节和期限不变。所有集群成员及网关须同步升级，混跑可能导致已执行但未确认。停服前排空请求并备份房间/etcd 与源发件箱；恢复后先查询房间状态，不延长旧请求期限。兼容与回退步骤见 [竞技代理说明](ARENA_RULESETS.md#cross-server-room-commands)。

`f17a7f4` 为源端竞技 outbox 补齐 POSIX 目录刷盘及不确定提交保护，集群派发、超时删除与本机接管响应清理都遵循该边界。出现不确定创建/删除时暂停该发件箱直到重启；已进入传输队列的包仍可能完成，须先查询原房间现状。此机制独立于 etcd 的租约和多数派提交，不扩大房间存储的机器故障保证。恢复操作见 [共用发件箱存储](PROTOCOL_ENGINE.md#投递)。

版本和动作校验防止重复修改，不承诺向客户端返回“恰好一次”的成功回复。已成功提交的管理请求在重放时可能收到当前 revision 已改变；过期请求明确返回结果未知，玩家应先查询现状。请求的原创建时间、期限、玩家和网络身份须与回包一致，才删除 outbox。房间通知使用短期路由缓存，接管后的远程玩家可先查询房间以重新建立通知路径；查询结果才是当前状态依据。

房间入口的本地和 peer 请求共用玩家 UUID 配额。临时限流不返回终止回包，原始 outbox 保持原字节及
30 秒期限；恢复容量后继续重试，到期则按原规则停止。`--arena-admission` 可在实服集群测试中验证该行为，
包括另一 UUID 正常查询、成功后重放的 revision 拒绝、持续限流到期及过期重放。冻结 `1173b8...` 构件在
Paper/Folia 上各通过 29 项，原始包、独立 HMAC/期限复核和日志见
[relay-admission-20261125.json](evidence/p8/relay-admission-20261125.json)。

代理消息还受调度前的传输准入约束：全服务 128 个、每个载体连接 16 个未完成任务，64 帧/秒每载体、
256 帧/秒全服务，等待 5 秒后丢弃。该限制与房间玩家配额独立；被丢弃的请求不收到终止回包，仍由原
outbox 按原期限重试。`--relay-ingress` 在此集群夹具中增加伪造 HMAC 帧批量回调和传输槽位耗尽时的真实重试
检查；详见 [代理入口说明](PROTOCOL_ENGINE.md#跨服务器代理)。两端各 36 项通过，六个原始请求另经独立
验签及期限复核，见 [relay-ingress-20261125.json](evidence/p8/relay-ingress-20261125.json)。夹具直接调用生产
消息回调，此结果不代表网络或代理层洪泛测试。

## 可复现验证

测试工具固定使用 etcd 3.7.4 Linux/amd64，下载地址及归档/二进制 SHA-256 固定在 `scripts/fetch_test_etcd.py`；运行 `python3 scripts/fetch_test_etcd.py --directory .work/etcd-tools` 只下载并校验，不启动服务。其他平台由管理员提供已经核验的二进制。

先运行全仓 Maven 测试以生成编译依赖路径，再构建插件。`scripts/arena_cluster_faults.py` 编译测试 probe，并通过指定的完整插件 JAR 调用生产存储实现：

```bash
python3 scripts/arena_cluster_faults.py \
  --etcd /path/to/etcd --tls \
  --java /path/to/jdk/bin/java \
  --plugin-jar /path/to/StarGenesis.jar \
  --directory .work/arena-store-fresh \
  --result .work/arena-store-fresh.json
```

测试自行生成短期测试 CA、双向 TLS 证书及 PKCS#12；只监听本机，停止的均是本次创建的进程。覆盖唯一持有者、精确依赖恢复、网络分区、旧节点 fencing、提交成功后响应丢失、多数派丢失与恢复、单个 etcd 成员退出、删除及再次接管。测试私钥和数据库目录不应进入证据归档。

`scripts/arena_cluster_read_fence.py` 使用同一套 `--etcd`、`--java`、`--plugin-jar`、`--directory` 和 `--result` 参数，始终启用 mTLS。它直连唯一存活成员，在续租间隔到达前暂停另外两个成员：先确认成员仍能返回旧 owner、空比较事务仍成功，再验证生产读取检查拒绝、撤销本地所有权以及恢复多数派后重新取得令牌和租约。这样可以区分所有权检查失败与请求碰到停机成员或续租失败。CI 和发布验证均包含此场景。 两套 JDK 各 7 项定向读取与 16 项既有存储故障检查、当前构件两端各 41 项竞技回归均通过；修复前反例、原始日志、精确构件与签名包复核见 [linearizable-read-fence-20261125.json](evidence/p8/linearizable-read-fence-20261125.json)。

实际 Paper/Folia、Velocity 和离线客户端验收复用 `scripts/protocol_proxy_smoke.mjs`，增加 `--arena-only --arena-cluster --etcd /path/to/etcd`。该模式使用真实双向 TLS etcd 集群；结果分别记录插件 SHA-256、服务器/代理版本、故障和进程退出状态。自动客户端、共享主机测试、实际组织密钥配置和真人竞技体验是不同验收范围。

脚本另保存 `cluster-checkpoints/` 下的八份原始复制记录：待提交动作、分区接管、完成回合、响应丢失后的已提交状态、重路由重试、重复包、进程崩溃前后。`cluster_checkpoints` 记录路径、长度与 SHA-256，`uncertain_request` 保存原始持久请求及摘要，供独立解码检查房间、固定设计和请求期限；测试 HMAC 密钥和 TLS 私钥仍只留本地。

2026-11-27 当前 `f1fc750` 冻结候选在 Paper/Folia 各通过 **41** 项真实后端集群检查，包含源端准入、目标玩家准入和传输准入，分区/响应丢失/自有房主 JVM SIGKILL 接管，删除与多数派恢复。两端 **16** 份复制记录和 **8** 个签名请求独立核验，按原规则复算状态哈希，八对快照除运行时房间 UUID 外语义一致；六个 etcd 成员、两个控制进程及相关 JVM 均已退出。见 [candidate-proxy-20261127.json](evidence/p11/candidate-proxy-20261127.json)，同批另有 P4/P6 双后端代理故障检查。此前各 JDK 16 项存储故障及 7 项读取检查的当前候选结果见 [candidate-recovery-20261127.json](evidence/p11/candidate-recovery-20261127.json)。这些有界共享主机检查不替代连续耐久、真人、物理断电或目标硬件验收。

当前验证进度及证据以 [PHASE_STATUS.md](PHASE_STATUS.md) 为准；运行中或失败的检查不计作通过。

重复接管可运行 `scripts/arena_cluster_endurance.py`，使用相同的 `--etcd`、`--java`、
`--plugin-jar`、`--directory`、`--result` 参数和 `--rounds 60`。该脚本始终启用双向 TLS，
依次注入网络分区、提交响应丢失和自有 probe JVM 崩溃。每轮记录接管前的待提交动作检查点、
完成回合后的检查点、所有权变化和耗时。SIGTERM/SIGINT 会把结果标为失败并清理自有进程；
SIGKILL 或整机中断仍可能留下 `running` 文件，须核对其中 PID，不能据文件状态认定进程还活着。
中断后保留原证据，在新的目录和结果路径从头运行，不拼接两次运行冒充连续 60 轮。

完成后可在没有服务器或私钥的设备上复核结果：

```bash
python3 scripts/audit_arena_endurance.py \
  --result /path/to/endurance.json \
  --expected-plugin-sha256 已核对的插件SHA256 \
  --output /path/to/new-audit.json
```

复核默认要求至少 60 轮，逐轮核对检查点校验和、待提交动作、tick/revision 连续性、固定规则/名册、
故障计划以及进程退出记录。它验证已记录的证据，不重新运行模拟或证明整机故障、真人及性能验收。

2026-11-27 当前候选 `c5c6a02a...` 完成单次连续 **120** 轮，见 [candidate-endurance-20261127.json](evidence/p8/candidate-endurance-20261127.json)。运行 **2,470.9 秒**，含 72 次普通分区、36 次丢失提交响应后分区和 12 次自有探针 JVM 崩溃，最终 tick 120/revision 485，最长接管观测 21.16 秒。固定故障顺序使崩溃均发生在逻辑 `hub_b` 的不同进程，分区覆盖两端；19 个相关进程全部退出。

本批额外独立重算 241 份检查点的固定地图 WAIT 状态哈希、三份设计哈希，并把全部快照、480 次动作和 228 次拒绝与原始探针日志逐条对应。三种篡改副本被拒绝；准备阶段对新待机探针尚未加载房间的解释修正已留档。通用连续性审计和此专项状态/轨迹审计范围不同，均已通过。最终 etcd 删除和事务字节比较仍由运行夹具检查，没有独立 HTTP 捕获。当前源码、候选 JAR 与 68 个依赖没有改变；共享主机与 P11/发布演练重叠，不构成 Minecraft 客户端、真人、物理断电或隔离性能验收。

```bash
python3 docs/evidence/p8/candidate-endurance-20261127/portable_audit.py \
  docs/evidence/p8/candidate-endurance-20261127.json
```

2026-11-25 首次长测在 50/60 轮后中断，原因未能确定，全部相关 PID 已确认退出。保留的原始结果与
新增 SIGTERM 清理验证见 [endurance-interruption-20261125.json](evidence/p8/endurance-interruption-20261125.json)。
后者确认脚本记录失败且两个 probe、三个 etcd 均退出；这两次记录均不作为成功的 60 轮验收。

后续在冻结 `276636543e2edfdecfba0aa2b956e43b615c44b90eeec398d821c42b77e4c793` 构件上的
一次连续 60 轮运行已完成并通过便携复核，见 [cluster-endurance-20261125.json](evidence/p8/cluster-endurance-20261125.json)。
其中包含 36 次分区、18 次提交响应丢失后分区和 6 次 probe JVM 崩溃；最终 tick 60、revision 245。

每轮恢复原已提交的待执行动作，拒绝旧持有者写入，并完成一个回合。运行用时 1,239.1 秒，最长接管观测
为 20.61 秒，全部相关进程已退出。这是该冻结构件的共享本机存储故障验证，不是新构件、真人或性能结论。


所有权读取修复构件 `ac1f57...` 又完成一次独立、连续的 60 轮运行，见 [read-fence-endurance-20261125.json](evidence/p8/read-fence-endurance-20261125.json)。同样覆盖 36 次分区、18 次响应丢失后分区和 6 次 probe 崩溃，最终 tick 60/revision 245；总时长 1,237.8 秒，最长接管 20.62 秒。检查点连续性与校验和已重新独立复核，worker、8 个 probe 历史进程和 3 个 etcd 均已退出。此结果对应该精确冻结 JAR，属于共享本机存储正确性证据；后续工厂/共享生态准入构件另行验证。

2026-11-27 发件箱持久化构件 `f17a7f4` 的双 JDK 构建、原生 syscall 故障及六组 Java 21 代理回归均已完成；原始证据、独立解码和限制见 [relay-durability-20261127.json](evidence/p4/relay-durability-20261127.json)。

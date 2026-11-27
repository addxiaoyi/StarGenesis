# StarGenesis 开发交接 · 2026-11-27

当前版本为 **4.0.0-SNAPSHOT**，代码同步目标为 `addxiaoyi/StarGenesis` 的 `main`。P0 基础验收已通过；P1–P8 已有主要实现及不同程度的自动化验证；P9、P10、P11 仍有生产接入或阶段验收缺口。当前没有正式稳定版发布。

## 当前继续开发状态

2026-11-27 完成 P8 **公开席位名册**：`/genesis arena roster <room> [page]` 与 `remote <server> roster` 共用每页 8 席位、最多 8 页的查询。显示空闲位、已入座玩家 UUID、房主、房间阶段及当前 revision，便于加入和房主管理；页码按实际房间检查。名册不含待提交动作或个人提交状态，沿用原权限/准入与 4 KiB 回包上限，不写房间文件。存档与传输格式不变，新命令须两端更新。

新增 **4** 项回归；Java 21/25 `clean verify` 各 **806** 项、每 JDK 签名/互操作 **85** 项、Node **50** 项及 Python **18** 项通过。Java 21 首次全量通过后补充命令用法提示，最终重新构建验证。Paper 独立模式 **37** 项、Folia 静态 authority 模式 **43** 项真实 Velocity/非 OP 离线客户端检查全部通过，含空闲席位、四客户端 UUID 对应、私有动作不泄露、SIGKILL 后原名册恢复；独立控制台夹具准备 256 个大厅及其中一个 64 席位名册，只读目录下八页可查。独立 Python 复核 **538** 份存档、**26** 份名册视图、64 页房间列表、4 个角落视图和 4 个设计哈希；实际名册单页最多 **685** 字节。两端对应名册存档除房间 UUID 外一致，256 对合成大厅字节相同。

证据见 [roster-20261127.json](evidence/p8/roster-20261127.json)。Java 21 JAR `d10dcd9f3c778693d155ec7be5c256546dc706f370cbde94f9d3a7c4f2a5e1b5`，Java 25 `a3ef3ac853c02fabc8ec425499edd011cb3760db51fe8fcde755e45c9adb45ab`，冻结于 `.work/arena-roster-20261127/`；target 为 Java 21。12 个服务/代理 JVM、两个 worker 和记录的签名子进程均退出。没有 64/256 玩家、真人、物理断电、集群接管或新 P11 性能结论；P9 依赖与全部阶段验收门禁继续保留，真实结算关闭。

2026-11-27 完成 P3 **完整行为图分页编辑**。原单页 42 节点限制移除，节点格式上限为 256，编辑器每页 42 项、最多 7 页。页码/箭头、空节点槽及关闭不再写检查点，翻页保留当前操作、删除模式、输入选择和编译预览。右键/删除正确解析当前页的节点，跨页选择保持输入顺序，添加节点自动跳到末页，级联删除后的页码限制在剩余范围，撤销恢复图和边。`ProgramEditorSession` 保持原 1 MiB 检查点与 32 步上限，修改/预览时按字节预算保留最近的连续撤销历史；当前设计和预览完整保留。新增节点仍受程序自身指令预算限制，默认新图为 64；复制仍检查服务器预算，默认配置仍为 128。设计和存档格式未变。

新增 **4** 项测试并更新原节点预算/复制检查；Java 21/25 `clean verify` 各 **802** 项、每 JDK 签名/互操作 **85** 项、Node **50** 项及 Python **18** 项通过。首次定向检查中的两项旧假设按格式节点数循环，遇到未变的 64 指令预算；测试现分别验证格式和指令预算。Paper/Folia 各 **21** 项检查显式设置 256 指令预算，拒绝 257 指令来源；从 254 节点签名图出发，用真实菜单跨页选取 `n000` 和 `n210`，新增 ADD 与 ABS 到 256 节点，结果为 212。覆盖只读目录下七页浏览、预览保留、末页右键、写入故障、级联删除与末页收缩、撤销、草稿崩溃恢复、调试应用和完整 JSON 导出。首轮脚本将操作名后的换行误匹配为空格，修正匹配后通过；生产代码未因此改变，失败脚本和日志保留。

独立 Python/Ed25519 复核 **4** 份签名包、**28** 份存档、14 页节点覆盖、两份 256 节点/3 边导出和两帧 WAIT 回放；两端对应存档和导出字节相同。证据见 [program-pages-20261127.json](evidence/p3/program-pages-20261127.json)。Java 21 JAR `88e1769a21e9d3c0a0693f2294be5b71726c4fa94ef3cc302904a369c76c21b2`，Java 25 `370b4f090d0e8db608f668f233d24735a2c1394dd09531f4702f8f36fc7d17e4`，冻结于 `.work/program-pages-20261127/`；target 为 Java 21。5 个自有测试 JVM、3 个 worker 和记录到的签名子进程均退出。阶段真人、物理断电、组织身份/密钥保管、目标硬件性能和 P9 上游生产 API 等缺口仍保留，真实结算关闭；没有新增 P11 性能结论。

2026-11-27 完成 P2/P3/P10 **已保存设计 JSON 导出与离线作者签名衔接**。`/genesis blueprint export <id> <version> [private|cloneable]` 与 `program export` 显示身份、版本、原保存/新导出哈希及 ACL，默认私有。确认重查权限、作者和精确保存字节，仅草稿变化不会使确认过期；保存变化拒绝，故障恢复可重试，重复导出复用相同文件。输出保留设计正文、作者、source 和 dependencies，原编辑检查点与保存内容不变。文件位于 `plugins/StarGenesis/design-exports/`，每作者 16 份、全服 256 份，最多容忍 32 份孤立临时文件；未知项、访问失败、链接及内容冲突都拒绝。新 POSIX 目录/文件分别 0700/0600，经文件 force 和独占硬链接发布，POSIX 目录 force；容量满后由管理员取走归档。导出不构成 Ed25519 签名或发布，作者私钥留在服务器外。详见 [DESIGN_EXCHANGE.md](DESIGN_EXCHANGE.md)。

新增 **18** 项 Java 测试；Java 21/25 `clean verify` 各 **798** 项、每 JDK 签名/互操作 **85** 项、Node **50** 项及 Python **18** 项通过。Paper/Folia 各 **25** 项实服检查确认默认私有/显式可复制、不同未保存草稿不混入导出、保存字节变化拒绝、读写故障与同界面重试、相同文件不替换、已确认文件恢复/未确认丢弃，以及在 JVM 外用临时作者密钥签名、真实控制台导入、另一玩家复制保存后运行和两组件完整装配。保存变化测试使用隔离的检查点夹具，只改已保存 JSON 的版本字节且不重封哈希，旧确认在解码前拒绝。首轮 Paper 脚本把 `Map.size` 属性当方法调用，修正后通过，原脚本与失败日志已归档；定向单测开发中的夹具错误也保留在日志中。

独立 Python/Ed25519 复核 **8** 份导出 JSON、**12** 份签名包、**36** 份存档、**108** 个设计哈希、**12** 个网格哈希和 **2** 帧 WAIT 回放；来源依赖与权限正确，两端对应存档和 JSON 字节相同。证据见 [design-export-20261127.json](evidence/p10/design-export-20261127.json)。Java 21 JAR `ac409d9f81cd1c4d19ce33c92b89f0e768057d972d0558c61501723f48c5baa9`，Java 25 `7971b86a6c0992c729058f3b9b7eb44bd19ded095443c12f50b4261815b2975c`，冻结于 `.work/design-export-20261127/`；target 恢复为 Java 21。5 个测试 JVM、3 个 worker 和记录到的签名子进程均已退出。P9 于 10:24 UTC 再次只读复核上游 main/releases/tags，无变化，见 [复核证据](evidence/p9/upstream-release-recheck-20261127-1024.json)。P1–P11 尚未全部验收；真人、组织身份/密钥保管、机器断电、目标硬件性能和上游生产 API 缺口仍保留，真实结算关闭。以下历史构件证据独立保留。

2026-11-27 完成 P2 **蓝图完整空间导航**。右键模式按钮可打开每页 45 项的组件浏览与三轴导航，点击组件定位而保留当前工具/选择；`/genesis blueprint view <x> <y> <z>` 可直接定位，各轴 −16..16。视图越界停止，范围外格子显示不可编辑；导航不写当前草稿、不清空撤销或预览。蓝图复制不再要求来源落在核心周围的初始 9×5 视窗，但保留原物理预算及信任/ACL 复核。说明见 [BLUEPRINT_EDITOR.md](BLUEPRINT_EDITOR.md)。

新增 **3** 项 Java 测试并更新蓝图复制预算测试；模型测试覆盖全部 **35,937** 个合法中心坐标。Java 21/25 全量各 **780** 项、每 JDK 签名/互操作 **85** 项、Node **50** 项及 Python **18** 项通过。Paper/Folia 各 **41** 项检查含原复制流程，另验证跨三轴 13 组件签名蓝图的定位、移动、旋转、预览保存及逐件装配；导航在存储只读时仍可使用，保留工具和预览；48 组件临时草稿的两页访问和预算拒绝、已有 32 步撤销上限、进程崩溃后的草稿与撤销恢复通过。首轮脚本向 x 方向移动末端组件，使曼哈顿连接距离从 8 增到 9，按设计被拒绝；改成沿 z 方向靠近前驱后通过，生产代码未因此改变，原脚本和失败日志保留。

独立 Python/Ed25519 复核 **12** 份签名包、**42** 份存档、**200** 个设计哈希、**8** 个网格哈希及 **2** 帧 WAIT 回放；成品为 13 组件、12 连接、质量 44、能量 28，连接范围全部有效；两端对应存档逐字节相同。证据见 [blueprint-navigation-20261127.json](evidence/p2/blueprint-navigation-20261127.json)。Java 21 JAR `e42f0deb8425efa1de03464449086ea633f1bd136b6b7b71c68d2b6f30166663`，Java 25 `565a97c5699e91b4f9d0915f950bac5820f0c7942fae9acd8ab85cec1bb7daf0`，冻结在 `.work/blueprint-navigation-20261127/`；target 为 Java 21。10 个实服 JVM、4 个 worker 及记录到的签名子进程均退出。P1–P11 仍未全部验收；P9 上游发布 API、真人、组织身份/密钥保管、物理断电及目标硬件性能等缺口仍保留，真实结算关闭。以下旧构件证据独立保留。

2026-11-27 完成 P2/P3/P10 **签名设计复制到个人草稿**。新增 `/genesis blueprint clone <artifact-sha256>` 与 `/genesis program clone <artifact-sha256>`；来源须先由管理员导入，玩家确认界面显示来源及完整哈希，打开和确认都复验当前作者密钥与读取/复制 ACL。成功仅替换个人草稿和撤销历史，复制品为私有且记录准确来源依赖；已保存设计保留，重新预览保存后才能运行或装配。确认期间原草稿/已保存设计改变则拒绝；失败写入可重试，确认后的草稿可恢复。蓝图物理预算和 9×5/z±16 编辑范围、程序 42 节点和实验室指令预算均先行检查。后续撤销不追溯删除已有私人副本。

新增 **9** 项 Java 测试，Java 21/25 `clean verify` 各 **777** 项、每 JDK 签名/互操作 **85** 项、Node **50** 项及 Python **18** 项通过。Paper/Folia 各 **27** 项非 OP 离线客户端实服检查通过，含当前信任撤销/轮换、读写故障重试、旧确认、取消、保存前分离、确认草稿恢复、未确认界面丢弃及保存后的实际调试应用/装配。两端首轮脚本未显式重置旧蓝图绑定，第二轮误认为核心已放置；生产代码无需修改，第三轮按实际流程通过，所有失败日志和脚本版本保留。独立 Python/Ed25519 复核 **10** 份签名包、**26** 份存档、**80** 个设计哈希、**8** 个网格哈希和 **2** 帧 WAIT 回放；两端对应存档字节相同。证据见 [design-cloning-20261127.json](evidence/p10/design-cloning-20261127.json)。

本批 Java 21 JAR 为 `9672e4148fdb715fd6f078af4056f372fc9ae789ba7533e3d502321a25681144`，Java 25 为 `a2a2dec046494a2bb26fe510fc180a2b7a26dbc5072bdecc446ab8026851555d`，冻结于 `.work/design-clone-20261127/`；target 为 Java 21。全部 12 个测试 JVM、6 个 worker 和记录到的签名子进程已退出。P1–P11 仍未全部验收；真人、组织身份/密钥保管、物理断电、目标硬件隔离性能和正式发布仍待完成。P9 仍依赖尚不可用的上游原子双国/领域绑定发布 API，真实结算继续关闭。以下旧构件证据独立保留。

2026-11-27 完成 P3 **已有节点编辑与有序输入重连**。编辑器右键节点给出当前参数/输入的可点击命令；`program params <节点> <参数=值>...` 一次修改关联参数，`program inputs <节点> [输入...]` 按操作数顺序替换输入。保留节点 ID、操作、类型和下游；完整图验证通过后才原子保存草稿，打开的菜单同步刷新。非法值、重复参数/输入、类型错误和环路整次拒绝；改动纳入撤销历史，重新预览保存后才改变运行程序。

新增 **11** 项 Java 回归；Java 21/25 各 **768** 项、每 JDK 签名/互操作 **85** 项、Node **50** 项及 Python **18** 项通过。Paper/Folia 各 **35** 项调试及节点编辑检查通过，覆盖真实编辑构建、参数写入故障/重试、重连后 `6−19=−13` 与下游绝对值 13、保存故障、草稿崩溃恢复和恢复后撤销；18 份编辑存档、10 份实验室存档独立复核。首轮脚本命令发送过快被原版防刷屏踢出，第二轮漏计单槽更新，Paper 第三轮立即断言菜单更新存在时序差；均保留失败证据并仅修正脚本。Folia 第三轮已通过，Paper 第四轮增加等待目标节点内容后通过；两份实际脚本均归档。详见 [node-editing-20261127.json](evidence/p3/node-editing-20261127.json)。

本批 Java 21 JAR 为 `0cc368587e31950d009c479b542836c74d1ff86ca5298abca05016af909e5b0a`，Java 25 为 `6e64bcc307bbba707c06632fc6c8743aa28399eee1c3db9ce04c6888c3f76ee8`，冻结于 `.work/program-node-edit-20261127/`，target 为 Java 21。旧存档和设计格式兼容；新构件无新的 P11、真人或物理断电验收结论，真实结算关闭。以下旧批次构件和证据独立保留。

2026-11-27 完成 P3 **玩家单步调试器**：`/genesis program debug` 捕获已保存程序与个人实验室快照，支持节点断点、单步/继续、45 节点分页与显式应用。预览不写实验室；应用前检查完整原回放仍一致，原子保存成功后才标记已应用。保存失败可原地重试，旧预览和重复应用拒绝；关闭、断线或重启丢弃未应用预览。使用方法见 [PROGRAM_ENGINE.md](PROGRAM_ENGINE.md)。

新增 **8** 项 Java 回归，Java 21/25 `clean verify` 各 **757** 项、每 JDK 签名/互操作 **85** 项、Node **50** 项、Python **18** 项通过。Paper/Folia 两名非 OP 离线客户端各 **18** 项检查通过，涵盖真实编辑保存、断点单步、第二页节点、执行失败清空动作、POSIX 写入失败重试、旧预览拒绝和每端一次 JVM 强制终止后的恢复。独立 Python 对 **10** 份玩家存档校验身份/摘要、重算 **20** 个网格哈希并回放 **16** 帧，两端对应存档逐字节相同。四个服务 JVM、两个 worker 与记录到的签名进程已退出。证据见 [player-debugger-20261127.json](evidence/p3/player-debugger-20261127.json)。

当前 Java 21 JAR 为 `7ab4341c2a3b865d5a892162cc8005b097ce77087e247be1e2cbf40682aab96f`，Java 25 为 `accb8d6d4601fa93797f261b7e688f2ab8247a5ef3eb1b04b7679a9076bfb334`，冻结在 `.work/program-debug-20261127/`，target 为 Java 21。新构件仅有上述功能证据；P1–P11 尚未全部验收，真人体验、组织身份/密钥保管、物理断电、目标硬件隔离性能及正式发布仍待完成。P9 生产 API/发布构件依赖未解决，真实结算保持关闭。下述旧构件证据独立保留。

2026-11-27 完成 P8 查询可用性改进：房间列表按 UUID 排序，每页 **8** 项、最多 **32** 页，结束房间使用紧凑摘要，避免跨服 4 KiB 响应截断后续房间。`spectate <room> [x y]` 在本地与 peer 命令中支持地图坐标、边缘钳制的 5×3 视窗及完整八队图例；保留红/蓝队符号，查询不显示其他玩家待提交动作。旧观战命令、存档和 wire 编码兼容，坐标参数与第 14–32 页须两端升级。

新增 **9** 项 Java 回归，Java 21/25 `clean verify` 各 **749** 项、每 JDK 签名/互操作 **85** 项、独立 Node **50** 项和 Python 审计器 **18** 项通过。真实 Velocity 加离线客户端验证 Paper 独立模式 **31** 项、Folia 静态 authority 模式 **37** 项，含原有写入失败、进程崩溃、过期及重放流程。每端用控制台测试夹具准备 256 个持久房间、最大名称规则和 64 单位；32 页全部可达，实际每页最多 1,914 UTF-8 字节。独立 Python 解码 **512** 份存档、重算状态哈希并核对 **64** 页与 **4** 个角落视窗；查询前后字节一致。12 个服务 JVM、两个运行 worker 和记录到的签名进程均退出。归档见 [query-views-20261127.json](evidence/p8/query-views-20261127.json)。

本批 Java 21 JAR 为 `128b248e6ff9026f68c339417850292766b15eb047e6f9f97a150987c15c88c0`，Java 25 为 `72292e5860c06661874f7ac6797f901d2f73629d893ff4592dd9e372ae2b41ba`，冻结在 `.work/arena-query-views-20261127/`，target 保留 Java 21。共享主机功能验证不代表 256 玩家、真人、集群接管、物理断电或新构件性能验收；P9 生产 API/发布构件仍缺，真实结算关闭，P1–P11 阶段门禁继续保留。

2026-11-27 新增 P10 **跨进程启动审计锚点**。可在独立保管的配置中设置 `audit.anchor.sequence` 与 `receiptSha256`；服务在监听及创建锁之前验证完整链，要求指定序号对应指定摘要，并在取得锁后和恢复重载时再检查。空备份、短前缀及校验和/签名有效的分叉链均拒绝；非空锚点不会初始化缺失目录。完整备份恢复后，原请求精确重放，正常追加可继续。锚点是已确认的最小前缀，须由管理员根据独立保存的新回执在受控重启时推进；配置与回执一起回退、未推进锚点之后的记录，以及远程审计保管不在此保证内。旧配置兼容，示例中的零锚点仅供首次初始化。

新增 **9** 项回归，Java 21/25 的正式 `clean verify` 各 **740** 项、每 JDK 签名/互操作各 **85** 项（服务 75 + 互操作 10）、独立 Node **50** 项、Python 审计器 **18** 项均通过。三种备份故障在新 Node 进程中拒绝启动且文件不变，恢复后真实 mTLS 精确重试；满 4,096 条回执恢复也启用了非空锚点。18 个源码/日志文件及摘要见 [signer-startup-anchor-20261127.json](evidence/p10/signer-startup-anchor-20261127.json)。两个完整测试会话退出码 0，94 个记录进程已退出；临时凭据由测试清理。两份重新构建的 Java JAR 与前一审核路径构件哈希完全相同，target 保留 Java 21。未运行新的 Minecraft 或 P11 性能测试，合成身份仍不替代组织密钥保管、真人及物理断电验收。

同日重新查询 StarCore 的远端 main、GitHub releases 和 tags，仍为 `f769e62799e769a18fe51305b545869a17f80cd1`、空发布列表及原 `latest` tag；见 [upstream-release-recheck-20261127.json](evidence/p9/upstream-release-recheck-20261127.json)。P9 生产 API/构件缺口未解除，真实结算继续关闭。总目标仍是完成全部阶段，当前不构成 P1–P11 全部验收通过。

此前 P10 签名校验子进程生命周期修复（`ef16ecf`）已完成。同一真实 mTLS probe 记录到旧实现因 stdout/stderr 超限发出终止信号后，在前一个子进程的 exit/close 事件之前启动下一次校验；修复后两个场景均先观察到关闭，再启动排队校验。校验器现在保留首个错误、清理计时器及捕获输出，只请求一次终止，并在进程及输出流关闭后返回失败；停服锁也保留至关闭。30 秒计时器仅发起终止，不是操作系统回收期限；受信 Java 执行器/包装器仍属部署边界。

新增 **9** 项、定向 **9** 项与 Java 21/25 各 **76** 项签名/互操作（服务 66 + 互操作 10）通过，覆盖分别/合并输出超限、真实 Java canonicalize 后 verify 阶段故障、实际 30 秒超时、非零退出、信号退出、执行器修复及故障期间停服。失败请求无回执，后续请求成功，原请求恢复后一次落盘且重启精确重放。旧模块运行四项新输出边界测试均预期失败，日志与精确测试源码保留。52 文件、前后事件 probe 与便携核对器见 [signer-validator-lifecycle-20261125.json](evidence/p10/signer-validator-lifecycle-20261125.json)；核对器验证事件顺序、来源和断言，不声称独立解码回执。定向测试后仅增加 Windows 跳过标记，两个完整 Linux 回归使用最终源码。`.work/signer-validator-lifecycle-20261125/verification.json` 已完成勿重跑，自有记录进程和临时凭据已清理。50 项独立 Node 哈希未变复用；307 个 Java 文件及两份 JAR 未变，沿用各 740 项构建和既有实服证据，target 仍为 Java 21。未运行 Maven/Minecraft/P11，真实组织身份、真人及物理断电验收仍待完成，真实结算关闭。

前一 P10 签名服务停服连接清理修复（`9cea55f`）已完成。同一真实 mTLS probe 在旧代码下发现空闲 TLS、未完成请求头和持续慢传请求体均让 `close()` 在两秒观察窗结束时仍等待、锁仍存在；夹具随后自行断开客户端完成清理。新实现记录原始 TCP 连接和已准入响应，停服先拒绝新完成请求体及排队签名，等待当前签名结束，再给已准入响应至多一秒完成发送，随后清理剩余连接并释放自有锁。三个 probe 在客户端清理前均已完成关闭。响应等待从当前工作结束后开始，不是总停服时限，也未单独测量恶劣响应背压下的一秒回退。

新增 **6** 项、定向 **6** 项及 Java 21/25 各 **67** 项签名/互操作（服务 57 + 互操作 10）通过。覆盖 TLS 握手前 TCP、空闲 TLS、部分请求头/请求体、并发 close、CLI SIGTERM，以及真实 Java 校验暂缓时的当前签名完成、两个排队请求拒绝、锁保留到提交结束和重启精确重试。50 个文件、前后 probe 与便携核对器见 [signer-shutdown-20261125.json](evidence/p10/signer-shutdown-20261125.json)；核对器校验来源和观测/断言，不声称独立解码回执。`.work/signer-shutdown-20261125/verification.json` 已完成勿重跑，自有进程与临时凭据均已清理。50 项独立 Node 哈希未变复用；307 个 Java 文件及两份 JAR 未变，沿用各 740 项构建和此前实服证据，target 仍为 Java 21。未运行 Maven/Minecraft/P11，真实组织身份、真人和物理断电验收仍待完成，真实结算关闭。

前一 P10 审计目录身份和运行中锁所有权修复（`726114e`）已完成。旧生产账本 probe 复现目录链接下先写入回执后同步失败、空替代目录接受缺少前序文件的序号 2 回执，以及目录权限放宽后仍接受读写。新实现绑定本进程加载的目录设备号/inode，访问、重载、提交、同步及锁创建/释放都检查目录类型、身份和私有权限。服务在重试/校验前和 Java 异步校验后再次核对原锁字节，拒绝目录或锁变化，保留原索引和记录；恢复原目录/锁可精确重试，计划迁移目录须受控重启。这不覆盖任意上层目录或所有并发文件系统替换竞态。

新增 **17** 项、强化 **1** 项，定向 **18** 项及 Java 21/25 各 **61** 项签名/互操作（服务 51 + 互操作 10）通过，含 8 种目录故障、6 种锁故障、真实 Java 子进程校验期间两种替换和链接目录下停服。旧代码运行两项新 mTLS 回归时仍返回带签名的 200，而非拒绝；两项预期失败完整保留，不计通过。三个旧错误写入 probe 在修复后均拒绝且无新文件；**9 份回执、6 份不同签名包**独立验签、重算设计 hash 并验证链。58 文件、冻结源码与便携审计见 [signer-audit-directory-20261125.json](evidence/p10/signer-audit-directory-20261125.json)。`.work/signer-audit-directory-20261125/verification.json` 已完成勿重跑，自有进程、临时凭据和夹具均清理。50 项独立 Node 源码/日志哈希未变复用前轮结果；307 个 Java 文件与两份 JAR 未变，沿用各 740 项构建，target 仍是审核路径 Java 21 JAR。本轮未运行 Maven/Minecraft/P11；真实组织身份、真人和物理断电验收仍待完成，真实结算关闭。

前一 P10 签名工具命名管道阻塞修复（`bf9191c`）已完成。旧共享文件读取器先阻塞打开再检查类型，真实 FIFO 无写端时会阻塞通用读取、签名服务配置和离线回执审计；三个受控 probe 均到 2 秒截止仍未返回，由夹具终止并回收自有子进程。共享 `readBoundedFile` 和独立 JAR 摘要读取现在加入 `O_NONBLOCK`，仍保留 `O_NOFOLLOW`、打开后普通文件类型与字节预算检查；三个场景均立即拒绝且保留 FIFO。此修复不承诺普通磁盘/网络文件系统的通用延迟上限。

新增 **5** 项、定向 **6** 项通过：共享读取、六类配置输入、运行中回执/JAR 替换及停服锁替换。真实子进程 mTLS 故障请求返回 503、密钥查询仍 200，恢复原文件后精确重放原结果并正常追加序号 2；FIFO 锁让停服退出码为 1、原锁保留，观察自有进程退出后才由夹具显式清理并恢复，生产不自动删除陈旧锁。**50** 项独立 Node 测试已重跑，Java 21/25 各 **44** 项签名/互操作（签名服务 34 + 互操作 10）通过，保留先前重载锚点、512 条小堆与 4,096 条满容量验证。43 文件归档、源码和便携核对器见 [signer-special-files-20261125.json](evidence/p10/signer-special-files-20261125.json)；核对器验证日志/来源/进程观测，不声称重新执行请求或独立解码回执。`.work/signer-special-files-20261125/verification.json` 已完成勿重跑，自有进程和临时凭据均清理。307 个 Java 文件与精确 JAR 未变，沿用各 740 项构建及前一审核实服证据；target 仍为 Java 21。未运行 Maven/Minecraft/P11，Linux 合成测试不替代组织身份、真人、Windows FIFO 或物理断电验收，真实结算关闭。

前一 P10 签名审计恢复锚点修复（`2a9d0be`）已完成。旧实现的生产 API probe 复现三种重载回退：失败提交后接受空目录并允许原请求编号配冲突摘要重新提交为序号 1 回执；两条链退到单条前缀；接受校验和及设计签名都有效的重算分叉。`reload()` 现在要求新索引保留本进程所有已知身份及校验和，失败时保留原索引/链头并持续拒绝签名，恢复原回执后精确重试。相同链和合法追加仍允许，包括已有成功回执后发布新文件但目录 fsync 失败的恢复。此约束仅作用于本进程重载；新进程检测回退仍需独立保存的外部链头/条数。

新增 **3** 项实际 mTLS 回归，强化 **1** 项同步失败测试；定向 **4** 项、Java 21/25 各 **40** 项签名/互操作（签名服务 30 + 互操作 10）全部通过，包含 512 条大回执小堆与 4,096 条满容量重启/重放/离线锚点审计。独立 Python 复核 **19 份原始回执、8 份不同的 Ed25519 签名包**、设计内容 hash 和分叉链。56 个证据文件及便携审计见 [signer-audit-anchor-20261125.json](evidence/p10/signer-audit-anchor-20261125.json)，其中保留首次 probe 因恢复文件权限错误而停止的脚本/空报告/四份样本，以及 Java 文件枚举漏项的准备失败记录；二者均未算测试通过。`.work/signer-audit-anchor-20261125/verification.json` 已完成勿重跑，协调与两个回归 worker 均退出、临时凭据清理。307 个 Java 文件与两份精确 JAR 未变，复用各 740 项构建证据；49 项独立 Node 源码/日志哈希未变。未重跑 Maven/Minecraft，target 仍是审核路径 Java 21 JAR，冻结 P11 不重启；真实组织身份、真人和物理断电验收仍待完成，真实结算关闭。

前一 P10 组织签名服务审计内存修复（`c05ec33`）已完成。旧实现长期缓存每条回执的完整 Base64 签名包；以 Java 校验通过的 114,767 字节 PROGRAM 写入 512 条真实格式回执，旧重载 GC 后堆约 **79.6 MiB**，新实现对同一账本约 **5.4 MiB**，链头与原结果一致。`SigningAuditLedger` 逐条验签后仅保留身份/序号/前序/请求摘要/校验和索引，完整索引校验成功后才替换；重试重新读验原回执并比对已索引校验和，访问失败或变更时不返回签名、不重建回执，恢复原文件后精确重试。

新增 **9** 项测试：七类运行中回执故障、512 条独立大结果的小堆提交/恢复，以及 4,096 条满容量重启/mTLS/离线锚点审计。最终 Java 21/25 各 **37** 项签名互操作/mTLS 检查通过（签名服务 27 + 互操作 10）；49 项独立 Node 源码/日志哈希未变复用既有结果。满容量 HTTP 场景经真实签名请求取得结果后，通过生产 commit API 准备其余 4,095 条回执，再以真实 mTLS 重放第 1/2,048/4,096 条，不声称执行了 4,096 次 HTTP 签名。单独的 4,096 条提交/重载 probe 在 **64 MiB old-space** 限额下通过，GC 后堆约 **7.2/6.0 MiB**，索引 JSON 1,338,286 字节；RSS/峰值另记，不把 GC 后堆当作峰值或进程内存上限。

**4,608 条诊断回执**已独立重建原始字节、逐文件核对哈希、验证完整链与两份共享 Ed25519 包，并重算设计内容 hash。44 个证据文件、六份首/中/末原始回执样本与便携审计见 [signer-audit-memory-20261125.json](evidence/p10/signer-audit-memory-20261125.json)。`.work/signer-audit-memory-20261125/verification.json` 已完成勿重跑；协调、两个回归 worker 和诊断进程均退出，临时 TLS 凭据已清理。Java 模块 **307** 个受控文件与 JAR 未变，沿用前一审核构件 Java 21/25 各 740 项证据；target 仍为 `1190f247a064c376f879d4e63eb50b25f12783fbdcc9c4c662de03a1c569cdca` 的 Java 21 JAR。本轮未重跑 Maven/Minecraft 长测，不产生新的 P11 结论；真实组织身份、密钥保管、真人与物理断电验收仍待完成，真实结算关闭。

前一 P7 审核队列路径修复（`7ca8196`）已完成。旧发件箱路径构件的七项临时 probe 复现父目录链接被查询/重提/决议读取接受，以及已发布批准恢复删除链接目录中的记录、记录链接或空目录。夹具已清理，未涉及真实审核数据。`ArenaReviewQueue` 现在逐层检查 plugin-data、arena-reviews 与 pending/decisions，清理只接受普通文件或明确缺失，首次写入拒绝已占用目标，遍历 IO 异常转为 IOException。新增 **41** 项、定向 **90** 项、Java 21/25 各 **740** 项及每 JDK **28** 项签名互操作/mTLS 通过；49 项 Node 源码与日志哈希不变复用既有结果。Java 21 `.work/review-storage-paths-java21.jar` 为 `1190f247a064c376f879d4e63eb50b25f12783fbdcc9c4c662de03a1c569cdca`，Java 25 为 `cd23fbab6d819f9d6f99d7239cb63a6fc0bba5524f3af733ccf340839c852b27`；仅审核队列及内部类字节码变化，target 已恢复 Java 21 版。

Paper/Folia 各 **208** 项实服检查通过，共 **416** 项。每端新增 18 种路径故障、68 项检查，覆盖实际导入、首次批准/拒绝、已有批准恢复和终态清理；原 140 项信任表/审核/发布访问与正常重启检查同时通过。清理场景恢复真实提交的原字节来模拟待清理记录，所有决议由实服签名审核命令产生。两端 **304 份路径快照、16 条签名决议、14 个作者签名包、18 个发布路径/内容哈希**已独立复核，另含 8 份审核、12 份发布及 8 份信任表快照。两个 worker、六个服务 JVM 和协调均退出。468 文件、便携审计与冻结源码（`911a312`）见 [review-storage-paths-20261125.json](evidence/p7/review-storage-paths-20261125.json)。`.work/review-storage-paths-runtime-sequence-20261125.json` 已完成勿重跑。目录校验范围是插件自有组件，不声称覆盖任意上层目录或所有并发 TOCTOU。此构件无性能结果；冻结 P11 已结束，真人/物理断电和组织身份验收仍待完成，真实结算关闭。

前一 P4/P6/P8 发件箱路径修复（`46e7569`）已完成。旧工厂路径构件的临时 probe 复现三类 relay 上级目录链接仍会被读取、写入和删除，删除入口也会直接移除记录链接；夹具恢复并清理，未涉及真实数据。新增 `RelayStoragePaths` 逐层检查插件数据目录、relay 目录和 outbox，删除只接受普通文件或明确缺失。原包在故障期间保留，修复后按原身份和期限重试；满额仍允许相同原包重试。新增 **45** 项、定向 **101** 项、Java 21/25 各 **699** 项及每 JDK **28** 项签名互操作/mTLS 通过；49 项 Node 源码哈希未变，复用既有结果。Java 21 `.work/relay-storage-paths-java21.jar` 为 `1ef1ed79b576116ccc63e4463b8449347033a42b6d9043d5e846adf60ee33608`，Java 25 为 `dd976f39f3224340bbf9b4272c3121d98dbc44aa9d4c5270f7b1b175cac030b6`；target 已恢复 Java 21 版。

Paper/Folia 协议各 **77** 项、工厂各 **64** 项、独立竞技各 **57** 项通过，共 **396** 项。六组各注入九种源端目录/记录替换故障，通过生产载体和 Velocity 发送原签名包，使真实目标回执抵达故障源端；原包保留、无提前终止反馈，修复及重放保持目标状态。独立复核 **306 份快照、60 个原包**，含协议清空后去重、120 秒消息期限、竞技原 30 秒期限和状态哈希；工厂另核对 **38 条最终 DONE 回执**与物质/信用守恒，两端最终 tick 5、源成员 28 组件，与历史七步重放字节相同。六组 worker、协调和 **30 个服务 JVM**均退出。413 文件、便携审计及原始记录见 [relay-storage-paths-20261125.json](evidence/p4/relay-storage-paths-20261125.json)。初次参数拼接错误发生在启动服务前；随后发现测试转发夹具的 100 字节下限不适合 96 字节工厂查询包，`20db591` 将其改为 peer 编码器的 64 字节下限。已完成的 Paper 协议保留原夹具；源码哈希守卫停住队列后，仅续跑剩余五组，生产 JAR 不变。`.work/relay-storage-paths-runtime-v3-sequence-20261125.json` 已完成勿重跑。此为共享主机离线客户端与自有进程崩溃验证，无该构件性能、集群接管、真人或物理断电结论；真实结算关闭。

前一工厂存储路径修复（`bd403ae`）已完成。旧竞技目录构件的临时 probe 复现账本/名册/回执保存会替换记录链接、relay 目录链接会被读取并写入事务；夹具恢复并清理，未涉及真实数据。新的 `FactoryStoragePaths` 在账本、名册、回执和事务入口校验 plugin-data 与 factory-relay 目录类型，保存拒绝非普通目标。拒绝时缓存保留，原 WAL 可在修复后恢复，重复请求仍返回原回执。新增 **17** 项、定向 **63** 项、Java 21/25 各 **654** 项及每 JDK **28** 项签名互操作/mTLS 通过；49 项 Node 源码哈希未变复用既有结果。Java 21 `.work/factory-storage-paths-java21.jar` 为 `73508c2dd52643973b840af5e6a8ff43c21c0c7743eb2aa4b4f5b70644d203db`，Java 25 为 `7715577fd93be87eeeca69c12a907e03a7744880cbd75e75943741a759b2b886`；仅四个工厂存储类及新增路径检查类变化，target 已恢复 Java 21 版。

Paper/Folia 各 **50** 项实服检查通过，包含 13 项新路径检查和原 37 项准入/提交/崩溃恢复。可读/悬空名册、账本、relay 目录及回执链接均被拒绝；两端共 **28 份故障快照、24 条最终 DONE 回执**独立解码，重算工厂状态哈希并核对物质/信用守恒。4 个路径故障原包另经本地 HMAC 复核，失败时原包和 WAL 保留，修复后一次确认、重放无状态变化。最终 tick 5、源成员 28 组件，与七步正常重放和前一存储场景逐字节一致。每端五名离线客户端、六个服务 JVM 生命周期（含一次目标 SIGKILL、两次预期插件拒绝启动）；协调、两个 worker 和十二个服务 JVM 均退出。100 文件、独立复核器及便携审计见 [storage-paths-20261125.json](evidence/p6/storage-paths-20261125.json)。`.work/factory-storage-paths-runtime-sequence-20261125.json` 已完成勿重跑。本轮开发与冻结 P11 最后一组重叠已记录；新构件无性能结论，真实结算关闭，真人和物理断电验收仍待完成。

前一竞技房间目录删除修复（`93b5547`）已完成：生态构件的临时 probe 复现 `arena-matches` 目录链接下删除会触及目标记录；原 fixture 已恢复和清理，未涉及真实房间。`ArenaRoomStore.delete` 先确认目录明确缺失或为普通目录，再处理记录，拒绝可读/悬空目录链接及目录位置的普通文件。新增 3 项、定向 29 项、Java 21/25 各 **637** 项及每 JDK 28 项签名互操作/mTLS 通过；49 项 Node 源码哈希不变复用前次结果。Java 21 `.work/arena-directory-delete-java21.jar` 为 `65ca027ff14ede7018347005b051ee723a756078daa9eed040bbf53ec7c273a9`，Java 25 为 `1454965ca20a2ae96477b69058dd60291bde57a9879b3afc96c8c5b158e62ea1`，仅 ArenaRoomStore 字节码变化，target 恢复 Java 21 版。

Paper/Folia 各 **68** 项竞技实服检查通过。目录链接下房主 stop 与大厅 leave 都明确拒绝，目标存档及内存房间保留；此前准入、存档访问、动作/超时写入失败、旧 tick 重放和每端三次进程崩溃同时通过。两端 **24 个房间检查点**独立重算 `arena/1` 哈希，除房间 UUID 外状态相同，最终 tick 2/revision 13 后成功删除。协调、两个 worker 与 16 个 JVM 均退出；证据及便携审计见 [arena-directory-delete-20261125.json](evidence/p8/arena-directory-delete-20261125.json)。`.work/arena-directory-delete-runtime-sequence-20261125.json` 已完成勿重跑；P11 重叠记录 `.work/p11-protocol-tasks-overlap-arena-directory-delete-20261125.json` 已纳入最终 P11 归档。

本轮共享生态存档修复（`7fc7eac`）已完成：旧构件保存会替换记录链接，直接读取/删除会跟随目录链接，临时 probe 可删除其目标记录。新 `EcologyGroupStore` 在直接读取和删除前校验目录，保存拒绝非普通文件目标，读取有界且不跟随末级链接，访问/解码/列举错误统一为 IOException。失败提交保留缓存的步数与名册。新增 18 项、定向 43 项、双 JDK 各 **634** 项及每 JDK 28 项签名互操作/mTLS 通过。Java 21 `.work/ecology-storage-access-java21.jar` 为 `9c44668a6dc4eb75047a819ff66e41263772cf49b4eca4b09a13ef0cac459543`，Java 25 为 `d7f844e3c157cce1c00ab4ca36472a3b748c34535a8edf0b9ecd9987d50eb7cc`；仅 EcologyGroupStore 字节码变化。

Paper/Folia 生态各 **76** 项检查通过：四种运行中目录/记录链接故障保留原包与缓存状态，六种权限/链接故障拒绝插件启动，修复后精确恢复；同时覆盖 2,000 次混合入口准入、三分钟持续写失败、旧菜单与旧步数重放及每端四次进程崩溃。**20 个生态检查点**独立校验组/所有者/名册、重算 `ecology/4` 状态哈希并核对物质/能量守恒；复核器还用 16 份历史检查点及修改 tick 的反例校验。协调、两个 worker 与 24 个 JVM 已退出，含 12 次预期插件启动拒绝和 8 次自有 JVM 崩溃；证据见 [ecology-storage-access-20261125.json](evidence/p5/ecology-storage-access-20261125.json)。`.work/ecology-storage-access-runtime-sequence-20261125.json` 已完成勿重跑；P11 重叠记录 `.work/p11-protocol-tasks-overlap-ecology-storage-access-20261125.json` 已纳入最终 P11 归档。两项均为共享主机离线客户端验证，不计真人、物理断电、集群接管或性能验收；真实结算关闭。

前一非竞技签名设计归档访问修复（`e87b297`）已完成：旧发布目录构件在父目录或归档目录不可遍历时误报空归档/记录缺失，精确查询还会跟随归档目录链接；本地 probe 中原包完整，未观察到不可信导入或外部攻击。`SignedDesignArchiveStore` 仅把明确缺失视为空状态，精确查询先校验目录类型并拒绝链接，列表在排序前限制条数；原有有界读取与当前发布者信任要求保留。新增 12 项回归，定向 37 项、Java 21/25 各 **616** 项、每 JDK 28 项签名互操作/mTLS 通过；49 项 Node 检查源码精确哈希不变，复用前次通过记录。Java 21 `.work/design-archive-access-java21.jar` 为 `8589df10c0b970e75ae089255ff3ef36926293d37961157daba9627538e7f5c6`，Java 25 为 `299ec2ec8335ec5bb21883e927b81893871a73cc20c195a4f7084d6235a315a6`；仅归档类及内部记录类变化，target 已恢复 Java 21 版。

Paper/Folia 各 **36** 项控制台实服检查通过，覆盖首次/重复导入、父/归档/记录权限故障、目录/记录可读及悬空链接、错误文件名、损坏包、精确恢复和撤销信任后的重启读取。两端共 **8 份包副本** 经独立 Ed25519 验签、规范 JSON 与内容哈希复核；撤销不隐藏旧归档，也不允许再次导入。协调、两个 Node worker、四个 JVM 均正常结束。61 个文件及便携审计见 [design-archive-access-20261125.json](evidence/p7/design-archive-access-20261125.json)。`.work/design-archive-access-runtime-sequence-20261125.json` 已完成勿重跑；P11 重叠补记 `.work/p11-protocol-tasks-overlap-design-archive-access-20261125.json` 已纳入最终 P11 归档。仅本地控制台与共享主机检查，无玩家客户端，不计真人、物理断电或性能验收；真实结算关闭。

前一发布目录访问/路径修复（`3126ffa`）已完成：旧审核队列构件在父目录不可遍历时误报空目录/缺失依赖；身份目录不可读抛出命令层未处理的 `UncheckedIOException`；根目录替换为普通文件或身份目录替换为链接后列表误报空，精确依赖读取会跟随身份链接，改错文件名的有效记录仍被列表接受。以上由本地临时 fixture probe 复现，原内容保留，未观察到外部攻击或未授权发布。新 `PublishedDesignStore` 校验目录类型、不跟随根/身份链接、使用有界读取并验证 ID/version/hash 与路径一致，遍历异常转换为 IOException；身份目录列举有上限。256 版本满额时仍允许加载相同 seed，新增版本拒绝。新增 19 项，定向 73 项、Java 21/25 全仓各 **604** 项、每 JDK 28 项签名互操作/mTLS 通过；49 项 Node 源码不变，精确哈希确认后复用前次结果。Java 21 `.work/published-storage-access-java21.jar` 为 `5c1f4f2ceb000072751e9f9a45552b2dc031298ffbd07bc3d3a0c887d3d9631f`，Java 25 为 `8de5cdc5b6f5740513e61641a45875fae8ddbecf7f31e841a2f5a724d36d60e8`；仅 `PublishedDesignStore` 和内部 Publication 类变化，target 已恢复 Java 21 版，真实结算关闭。

Paper/Folia 各 **140** 项实服检查通过，含 45 项发布目录故障和此前 95 项信任/审核/恢复检查。目录/身份/文件不可读、可读或悬空链接下，发布列表、决议状态、精确依赖导入和原签名恢复明确报错；错误文件名拒绝，修复后依赖与原批准精确保留，随后恢复发布和正常重启通过。协调、两个 Node worker、六个 JVM 均退出。独立复核 **12 份发布快照、8 份审核快照、8 份公钥、8 份决议、6 份签名包**，另对 **14 个最终发布记录**重算内容哈希并核对身份/版本/哈希路径。119 文件及便携审计见 [published-storage-access-20261125.json](evidence/p7/published-storage-access-20261125.json)。`.work/published-storage-access-runtime-sequence-20261125.json` 已完成勿重跑；P11 重叠补记 `.work/p11-protocol-tasks-overlap-published-storage-access-20261125.json` 已纳入最终 P11 归档。共享主机、离线审核者不计真人、物理断电或性能验收，新构件没有性能结果。

前一审核队列访问修复（`e3dab6e`）已完成：旧信任表构件在 `arena-reviews` 不可遍历时将待审/决议列表误报为空、单项决议误报不存在，恢复命令回复“没有持久化批准”；原文件完整，未观察到覆盖或未授权批准。`ArenaReviewQueue` 改为明确缺失检查，待审与决议都使用有界、不跟随末级链接的读取；必需或已列举记录消失报错。新增 15 项回归，定向 74 项、Java 21/25 全仓各 **585** 项、每 JDK 28 项签名互操作/mTLS 通过。49 项 Node 检查的测试和实现源码与前次相同，记录精确哈希后复用已有结果。Java 21 `.work/review-storage-access-java21.jar` 为 `f83417c5259bc0f98dbaa22518eab757cbb8fc08cd2dc9c26dc9730fcb45653b`，Java 25 为 `c171bc1461395d4889bb7f479506ae8d116e4604751717a59d6c760e1886cbeb`；仅 `ArenaReviewQueue` 及内部类变化，target 已恢复 Java 21 版。该构件无性能结果，真实结算关闭。

Paper/Folia 各 **95** 项实服检查通过：32 项审核存储故障检查加此前 63 项信任表/签名发布恢复回归。父目录、待审/决议目录和文件不可读、可读/悬空链接下，列表、查询、重新提交及恢复均明确报错，权限修复后仍精确恢复原批准。**8 份审核快照、8 份公钥快照、8 份签名决议和 6 份签名包**已独立解码、校验和及验签；106 文件和便携审计见 [review-storage-access-20261125.json](evidence/p7/review-storage-access-20261125.json)。协调、两个 Node worker、六个正常退出 JVM 均已确认结束，`.work/review-storage-access-runtime-sequence-20261125.json` 勿重复运行。与冻结 P11 重叠补记 `.work/p11-protocol-tasks-overlap-review-storage-access-20261125.json` 已纳入最终 P11 归档。共享主机与离线审核者不计真人、物理断电或性能验收。

前一发布者/审核者信任表访问修复（`873e9a7`）已完成：旧竞技存储构件在父目录不可遍历时把列表和 key 查询误报为空、把撤销误报为不存在；权限恢复后原 key 仍在，未观察到不可信签名通过。新构件只接受明确缺失，访问错误向上传播，信任/撤销拒绝非普通文件目标；损坏或不可读的普通记录仍可撤销。审核“拒绝”命令也会正常回复 key 读取失败。新增 20 项回归，定向 46 项、Java 21/25 全仓各 **570** 项、每 JDK 28 项签名互操作/mTLS、Node 49 项通过。最终 Java 21 `.work/trust-storage-access-final-java21.jar` 为 `c9356dbc9476eba8801839787e215c4f1f1f9b31e12c705e8a982e258b53658f`，Java 25 为 `9658cbba36c9b15a901a1cfd365fb1897445e2899e11b441462207c0c5859f5f`；仅两类 trust store、内部记录类和 `ArenaRulesetMenu` 变化，target 已恢复最终 Java 21 版。早先仅两类 store 的中间构建也已通过并保留，实服使用最终构件。该构件无性能结果，真实结算关闭。

Paper/Folia 各 **63** 项实服检查通过：父目录/信任表目录权限故障、记录不可读、写入失败、可读及悬空链接均获得明确错误；签名导入和审核批准/拒绝不产生新决议或发布。权限修复后撤销、再次撤销、重新信任以及原有签名决议的发布失败/两次重启恢复通过。每端一名离线审核者、三次正常启停，协调、两个 Node worker 和六个 JVM 均已退出。**8 份公钥快照、8 份审核决议、6 份签名设计包**已独立解码、校验和及 Ed25519 验签；110 文件及便携审计见 [trust-storage-access-20261125.json](evidence/p7/trust-storage-access-20261125.json)。运行队列 `.work/trust-storage-access-runtime-sequence-20261125.json` 已完成，勿重复启动。与冻结 P11 的重叠补记为 `.work/p11-protocol-tasks-overlap-trust-storage-access-20261125.json`，已纳入最终 P11 归档。共享主机、离线客户端和正常重启不计真人、物理断电或性能验收。

前一竞技本地存档访问修复（`b5b3dd1`）已完成：旧协议存储构件的 POSIX probe 在父目录不可遍历时返回空房间列表，让“已有本地房间不得切换为网关”的守卫错误放行；原存档未变，未观察到实际迁移或覆盖。新构件只把明确缺失视作空状态，读取有界且拒绝末级链接；保存/删除同样拒绝非普通文件目标。新增 12 项回归，定向 51 项、Java 21/25 全仓各 **550** 项、每 JDK 28 项签名互操作/mTLS、Node 49 项通过。Java 21 `.work/arena-storage-access-java21.jar` 为 `5dc0597e568842941be469e2c621bc0589636f34a1649789b96743b07070371f`，Java 25 为 `52a93125f4cb9909d6764a2dc97ed86b5fdd9d2d0f79c99b97274cb703b1c148`；与前一构件相比仅 `ArenaRoomStore` 类变化，target 已恢复 Java 21 版。该构件无性能结果，真实结算关闭。

Paper/Folia 各 **64** 项实服检查通过：目录/文件读取故障下重启拒绝房间查询、开赛及删除，权限修复后精确恢复大厅；运行中的可读/悬空链接均拒绝开赛及删除。原有准入、动作/整回合/超时/删除写入故障及每端三次自有 JVM 崩溃恢复同时通过。每端八次生命周期完成，协调及两个 Node worker、16 个 JVM 均已退出。两端共 **20 个房间存档** 通过独立解码、校验和、名册/动作/revision 检查及 `arena/1` 状态哈希重算，最终 tick 2/revision 13，除随机房间 UUID 外状态相同，随后房间删除成功。76 文件及便携审计见 [storage-access-20261125.json](evidence/p8/storage-access-20261125.json)。父目录与网关守卫问题由本地 probe 覆盖，未声明集群实服接管验收。首轮 Paper 在大厅回复上误用已开赛的动作数字断言，失败脚本、日志及三个正常退出 JVM 均保留；`3f83598` 只改测试断言，生产 JAR 未变。成功重跑状态 `.work/arena-storage-access-runtime-retry-sequence-20261125.json` 已完成，原失败队列和成功队列均勿重复启动。与冻结 P11 长测的重叠补记为 `.work/p11-protocol-tasks-overlap-arena-storage-access-20261125.json`，已纳入最终 P11 归档；这是共享主机离线客户端与进程崩溃检查，不计真人、隔离性能或物理断电验收。

前一协议发件箱访问修复（`33049be`）已完成：旧冻结构件在 outbox 目录不可遍历时把回执查询当作缺失，静默忽略回执；未观察到丢包或覆盖。新构件复用有界读取，查询、列举和同 ID 保存仅接受明确缺失，访问失败向上传播；末级符号链接、无效大小及读取中消失均拒绝。新增 11 项回归，定向 50 项、Java 21/25 全仓各 **538** 项、每 JDK 28 项签名互操作/mTLS、Node 49 项通过。Java 21 `.work/protocol-storage-access-java21.jar` 为 `3ecfb561bdd2369bd8c46e654182dff72f27723b681beeac5a9f8d1fc80c6dc2`，Java 25 为 `76fffcc3c42074136a110eafc624a93f092daf521ff38550d6e2c4232ee94d83`；与前一结算构件相比仅 `ProtocolRelayOutboxStore` 及内部 `PendingRelay` 类变化，该轮当时将 target 恢复为 Java 21 版。该构件无性能结果，真实结算关闭。

Paper/Folia 各 **50** 项实服检查通过，协调 worker、两个 Node worker 和八个 JVM（含两次自有目标 JVM 崩溃）均已退出。三种权限故障期间，受信控制台夹具通过生产载体与 Velocity 重发捕获的原签名包，使真实目标回执到达不可读源端；源端记录读取错误且不发终止玩家提示，原包保持不变。目标只写入一次；修复后自动确认，清空后重放不恢复旧消息。两端共 **36 个存档、6 个原包** 经独立二进制解码、校验和、HMAC、UUID 和期限复核；便携审计复查公开内容与哈希，临时 HMAC 密钥未归档。91 个文件见 [storage-access-20261125.json](evidence/p4/storage-access-20261125.json)。首次误把依赖构建目录内 JAR 的全部 Node 检查与 clean 构建并行，出现两项失败（含 JAR 暂时缺失），原日志和更正说明已保留；49 项独立 Node 与每 JDK 构建后的 28 项签名检查均通过。队列 `.work/protocol-storage-access-runtime-sequence-20261125.json` 已完成，勿重复启动。与冻结 P11 的重叠补记位于 `.work/p11-protocol-tasks-overlap-protocol-storage-access-20261125.json`，已纳入最终 P11 归档；共享主机、离线玩家和受信夹具不计真人、隔离性能或机器断电验收。

前一结算日志访问修复（`6b8bb95`）已完成：旧构件的 POSIX probe 确认日志目录无法遍历时单条查询返回缺失、父目录无法访问时列表返回空；未观察到记录覆盖。现在仅明确缺失返回空，访问错误向上传播；查询、启动、保存和复核均拒绝不可读日志，文件读取复用有界及末级链接检查。新增 9 项测试确认故障期间 provider 查询/查找为零、无游标或审计变化，修复后只推进一次。定向 59 项、Java 21/25 全仓各 527 项、每 JDK 28 项签名互操作/mTLS、Node 49 项通过。Java 21 `.work/settlement-storage-access-java21.jar` 为 `596cf41adcda4abed8640744defb9e1a5de0f2c691d444636a42ae2daba4580f`，Java 25 为 `8aa3c735df2f19cd468d5f24cadcdc9160a0ad6e3524a9b57a152a71ffb98f60`，该轮当时将 target 恢复为 Java 21 版。该构件无性能结果，真实结算关闭。

该修复 Paper/Folia 实服回归已于 **18:34:50 UTC** 完成，两端各 **31** 项通过，各四次正常启停，协调 worker、两个 Node worker 和八个 JVM 均已退出。两种目录读取故障期间 provider 查询数、saga 和审计文件哈希均不变；原有权限、精确回执、两处写入失败、修复和服务撤销流程通过。独立解码确认 16 条最终 saga 与 18 条审计决议的前后绑定、操作员和构件哈希，两端最终状态相同。82 个文件及便携审计见 [storage-access-20261125.json](evidence/p9/storage-access-20261125.json)。实服故障在成功启动后注入，启动拒绝由本地服务测试覆盖；合成只读 provider 与离线玩家不构成真实经济验收。队列 `.work/settlement-storage-access-runtime-sequence-20261125.json` 已完成，勿重复启动。构建、probe 和实服负载与冻结协议 P11 长测重叠，补记位于 `.work/p11-protocol-tasks-overlap-settlement-storage-access-20261125.json`，已纳入最终 P11 归档。

前一工厂存储修复（`b9c64ee`）已确认并消除目录不可遍历被误判为缺失的问题：账本、名册、回执、WAL 和工厂/竞技共用发件箱改为传播访问错误、拒绝末级符号链接并有界读取；事务准备也须确认原 WAL 真正不存在。旧冻结 JAR 的 POSIX probe 复现空缓存随后覆盖旧回执，新构件同一 probe 拒绝读取并保留旧回执。新增 26 项回归，定向 48 项、Java 21/25 全仓各 518 项、每 JDK 28 项签名互操作/mTLS、Node 49 项通过。Java 21 `.work/factory-storage-access-java21.jar` 为 `4c3ed258e3eaf270fba54e0301ed4216535970b3404587dc4674d3ba7e92ec46`，Java 25 为 `c99dfcad737cc9e0e2f3eeefa14404c8b9fa9e4517f28f1b5abe5c32c9926e5a`，该构件没有性能结果。

此修复的四组实服回归已完成：Paper/Folia 工厂各 **37** 项、竞技各 **41** 项，共 **156** 项通过，worker、全部后端/代理与 etcd 均已退出。工厂在持有 WAL 时拒绝遍历 relay 目录，插件按预期拒绝启用且原账本、回执、WAL 和源包不变；随后回执写入故障、恢复及生产/领取包重放通过。两端最终工厂存档均与七步正常命令重放及修复前同场景完全一致（tick 5，源成员 28 组件）；2 个准入原包、20 条最终 DONE 回执和 6 个竞技原包另经独立复核。86 个文件及便携审计见 [storage-access-20261125.json](evidence/p6/storage-access-20261125.json)。队列 `.work/factory-storage-access-runtime-sequence-20261125.json` 已完成，勿重复启动。其构建、probe 和实服负载与下面冻结协议构件长测重叠；补记位于 `.work/p11-protocol-tasks-overlap-factory-storage-access-20261125.json`，已纳入最终 P11 归档。共享主机和离线客户端不计为隔离性能、真人或机器断电验收。

前一协议队列构件已补同服发送、收件人、载体和反馈通知的调度前准入。同服发送者额度一直保留到全局入队完成；同服状态读取与已认证 peer 投递共用收件人额度。实体调度拒绝、retired 和执行结束释放额度，过期和停服跳过未开始任务；未执行的 peer 包不产生终止回执。Java 21/25 全仓各 492 项、每 JDK 28 项签名互操作/mTLS、Node 49 项及 21 项定向测试通过；实现提交 `547e273`。Java 21 `.work/protocol-tasks-java21.jar` 为 `eccf5e615a6f2a1a0289a1dfd985f058b96a05d396119a401c44b4a5ce70bc19`，Java 25 为 `44f6464894cfc83143591b352b66d65ee4496ea8525c5be3bd8c15263d1c7a5c`；该批冻结 Java 21 构件的四组共享主机长测已完成，见下段。Paper/Folia 协议各 42 项、工厂各 35 项、竞技各 41 项，共 236 项实服检查通过，相关 worker、后端、代理和 etcd 均已退出。协议两端共 24 个存档及 4 个原始 HMAC 包、工厂 2 个原包/最终回执、竞技 6 个重试包分别独立复核通过；100 个源码、日志与证据文件归档见 [task-queues-20261125.json](evidence/p4/task-queues-20261125.json)。实服检查使用共享主机、离线客户端和受信控制台夹具，不是网络洪泛、真人、物理断电或性能验收。

冻结协议队列构件 `eccf5e...` 的四组独立 30 分钟长测已于 **20:05:45 UTC** 全部完成，证据见 [protocol-task-build-shared-20261125.json](evidence/p11/protocol-task-build-shared-20261125.json)。每组均取得 119 个常规/30 个堆样本、四客户端 72,000 tick 完整负载，测试 JVM 正常退出；四份便携审计一致，协调、四个 worker 和四个 JVM 均已退出。Paper/Folia 默认周期堆峰分别为 **474.50/482.17 MiB**，Paper 原采样门通过，Folia 堆门失败；GC 峰值分别为 **484/485 MiB**，默认堆裕量问题仍保留。Paper/Folia reserve20 均通过，周期堆峰 **428.17/432.80 MiB**，GC 峰均 **433 MiB**；TPS P50 均为 20。42 个文件含冻结脚本、原始样本、GC 日志、曲线、便携审计、完成复核及 **11 份重叠活动记录**。最新工厂路径修复的构建、probe 和 Paper/Folia 功能回归也已补记。所有结果仅属于冻结协议构件；后续存储构件无性能结果，共享主机和离线客户端不构成隔离、目标硬件或真人验收。`.work/p11-protocol-tasks-sequence-20261125.json` 已完成，勿重新启动或改写冻结 runner、工具和 JAR。

前一共享生态构件已补命令与菜单的调度前准入：每人 4 个、全服务 256 个未完成请求，突发 8、每秒补 4，排队 30 秒过期不执行；同时修复操作和刷新都被拒绝时菜单一直忙碌的问题。Java 21/25 全仓各 481 项、每 JDK 28 项签名互操作/mTLS、Node 49 项通过。该 Java 21 冻结构件 `.work/ecology-admission-java21.jar` 为 `d5a3c2d3e78bb8c471cc9abc7b44c3b6966be3c5dff4bf92c03a7eff656bcf63`，Java 25 为 `54711073611db78877283f24c30032b78fd83009adc5050401ac1e466cbcc7c7`；无该构件性能结果。Paper/Folia 准入及保存故障回归各 57 项通过，包含两千次混合入口请求、同一菜单连续拒绝后的恢复、三分钟写入失败和四次自有 JVM 崩溃。两端共 16 个快照经独立解码、校验和及物质/能量守恒复核，相关进程均已退出；源码、日志与证据见 [input-admission-20261125.json](evidence/p5/input-admission-20261125.json)。

前一工厂目标准入构件 Java 21 为 `d3ccfc58a4f795b566384aed688a3d686fd84e01bfe893eac193b0fdc4c7522e`，Java 25 为 `7238e9d0d000f7127a27fc2af76f822cac3a58952f4cc6979d0850c2c4850f0d`。本地命令、组织菜单与已验签 peer 请求共享目标 UUID 额度；过载或排队过期不写回执，保留原请求重试。工厂包没有竞技包的 30 秒有效期，此处只限制单次排队时间。两套 JDK 各 474 项、每 JDK 28 项签名检查、Node 49 项通过；Paper/Folia 各 35 项同时覆盖源端准入、目标准入、两处保存故障及崩溃恢复。两个原包独立 HMAC/UUID/参数复核、最终回执摘要/DONE 状态独立解码通过，全部自有测试进程退出，44 文件清单见 [target-admission-20261125.json](evidence/p6/target-admission-20261125.json)。

所有权读取修复构件 `ac1f57...` 的新 60 轮连续接管已完成并独立复核通过：36 次分区、18 次响应丢失后分区、6 次 probe 崩溃，最终 tick 60/revision 245，最长接管 20.62 秒，总时长 1,237.8 秒。worker、8 个 probe 历史进程和 3 个 etcd 均已退出；30 个 manifest 文件已从 Git 提交逐个重新验 SHA。证据见 [read-fence-endurance-20261125.json](evidence/p8/read-fence-endurance-20261125.json)。该测试与冻结 P11、工厂及共享生态构建/回归重叠，只验证该精确构件的存储正确性。

P8 所有权读取已修复一个真实的多数派边界缺口：etcd 把仅比较、空 success/failure 分支的事务视为本地读取；旧构件在暂停两个成员后、续租尚未到期时仍返回 GUARD 成功。现在同一比较事务包含默认线性一致性的 owner 读取，无多数派则拒绝并撤销本地所有权，恢复后重新取得令牌与租约。Java 21/25 各 466 项测试、28 项签名互操作/mTLS、各 7 项定向多数派读取及 16 项存储故障检查通过，Node 49 项、Python 审计器 18 项通过。两套 JAR 仅 `ArenaClusterStore` 及内部 Stored 类变化；该多数派读取 Java 21 冻结构件 `.work/arena-read-fence-java21.jar` 为 `ac1f57a506c683e9534b534a1be15b1955a46b6ee331b38c40dd3ccf89ee9df2`，Java 25 为 `b974b009d81b65b50642a005e749101f18eeb2316e1b1bcae458e62f4f0b60fa`；该构件暂无性能结果。

该多数派读取构件的 Paper/Folia 竞技回归各 41 项全部通过；六个重试请求另经独立 HMAC、UUID、参数及期限复核。所有构建/存储探针/竞技回归的 worker、后端、代理和 etcd 已退出，83 个文件及精确来源有 SHA-256 清单，见 [linearizable-read-fence-20261125.json](evidence/p8/linearizable-read-fence-20261125.json)。归档保留旧构件直连唯一存活成员时 GUARD 仍成功的反例，新版两套 JDK 都约 2 秒超时、撤销所有权并在恢复后取得新租约；定向读取检查已加入 CI/发布工作流配置，远端未执行。原 Minecraft 初始选主异常缺乏逐请求记录，不能断定就是本缺陷触发。

发送端已补 P4/P6/P8 新跨服请求的调度前准入，三类命令共享玩家 UUID 额度：每人最多 4 个、全服务 256 个未完成提交，突发 8 次、每秒补 4 次；等待 30 秒仍未开始的请求不创建发件箱记录。既有持久请求重试保持原行为。房间与发送端复用 `PlayerRequestGate` 实现，但各有独立实例；传输入口仍按载体计量。Java 21/25 各 466 项测试、各 28 项签名互操作/mTLS、49 项 Node 和结构边界检查通过。上一批发送端 Java 21 冻结构件 `.work/relay-submissions-java21.jar` 为 `b68dbafda2713ef0f7c45921a4d56cd35fffca91282d554c9ef09adc61a94539`，Java 25 为 `8308b1a4b182f861ec69d246f53987b1b423c9d3517c296f4c58f920cb974549`；该发送端构件尚无性能结果。

本批发送端准入运行验证已完成，见 [relay-submissions-20261125.json](evidence/p4/relay-submissions-20261125.json)：Paper/Folia 协议各 16 项、工厂各 15 项、竞技各 41 项，共 144 项通过。每组对同一 UUID 提交 2,000 次，只有 4 次进入全局队列，另一个 UUID 可进入 1 次；占满额度后真实命令被拒绝且三类 outbox 均未变化，释放后原代理流程完成。六个重试原包独立验签与期限复核通过，全部相关 worker、后端、代理及 etcd 进程已退出，110 个文件有 SHA-256 清单。

初次 Paper 竞技运行在房间创建前失败：hub_a 所有权校验失败，随后 hub_b 接管，但场景仍假定 hub_a 先取得所有权。脚本现等待 hub_a 接管并读取 etcd owner 后才启动 hub_b；首次补跑中的未导入 assert 错误也已修正。两次失败和精确脚本均保留在上述归档。单独通过同一生产 JAR、mTLS 三节点 etcd 与轮转代理的 64 次初始选主全部成功（192 次 fenced 事务），未复现首次异常；其底层原因仍待调查，不能归因于限流或共享主机负载。

跨服消息入口已增加验签/调度前的有界准入：P4/P6/P8 共用全服务 128 个、每个传输载体 16 个未完成任务，载体/全服务令牌桶分别为 64/256 帧每秒，等待 5 秒后丢弃；拒绝日志统一每 10 秒最多一条。传输载体 UUID 不等于签名操作玩家，房间的 actor 配额继续独立检查。过载不发送终止回执，原发件箱仍按原期限重试；通知可能丢失。说明见 [PROTOCOL_ENGINE.md](PROTOCOL_ENGINE.md)。Java 21/25 各 462 项、每 JDK 28 项签名互操作/mTLS、Node 49 项和结构边界检查通过。上一批入口限流 Java 21 冻结构件 `.work/p8-relay-ingress-java21.jar` 为 `deb6b69295102eec15e9dbbab5ed19948133bd7e6a9ceabe2d8fe48594b583e8`，Java 25 为 `97db8d849683a8a74aea16463071f8013bace98b1e08e72a239076f42b6fba04`。该入口限流构件尚无性能结果，下面正在运行的长测仍只对应冻结的账本优化构件。

上一批入口限流实服验证与独立复核已完成，见 [relay-ingress-20261125.json](evidence/p8/relay-ingress-20261125.json)：Paper/Folia 各 36 项竞技集群检查、各 12 项 P4 消息回归、各 11 项 P6 工厂回归通过。受信控制台夹具向生产回调注入 2,000 个无效 HMAC 帧，单载体仅保留 16 项，另一载体仍获准，总量 17，执行后归零且只产生一条拒绝告警；房间未变化。占满四个载体的 64 个槽位时，真实 Velocity 转发的原签名包多次重试保持 outbox 和房间不变，本地查询仍可用，释放后原请求完成。六个原始包已独立复核 HMAC、UUID、参数及 30 秒期限。测试 worker、后端、代理与 etcd 进程均已退出，61 个归档文件有 SHA-256 清单；此为共享主机合成客户端/回调验证，不是网络洪泛或真人验收。

账本名称校验已移除每次读取/复制时重复编译正则的分配热点，改为等价的 1–128 字符 ASCII 校验。新增语法边界、恢复及非法名称不占用转账证据检查，Java 21/25 全仓各 454 项、每 JDK 28 项签名互操作/mTLS 检查通过。两套 JDK 的新旧 JAR 解包后均只有 `ConservingResourceLedger.class` 内容变化。前一批账本优化 Java 21 冻结构件 `.work/p11-ledger-names-java21.jar` 为 `b535b3985e64a96ff75248a0815d853d2edd03bd24c3bfddbcdf0912cbfc22a4`，Java 25 构件 `.work/p11-ledger-names-java25.jar` 为 `2753c7d149a84615de5082f885e2ffce6f51aded544c3cdd68644f46c94870c0`。

同配置 Paper 五分钟 JFR 前后诊断各完成四客户端、150 次推进、15,000 tick 和 600 次查询。完整栈分析中，名称校验的分配采样权重由 2,680,431,856 降至 0 字节，带插件帧的权重下降约 86.7%；采样权重不是精确分配量。两次均正常退出并通过独立复核，但 GC 均观察到 484 MiB，默认 480 MiB 堆裕量问题仍在；不构成长测、泄漏或隔离验收。脱敏 CSV、完整构建日志、修正过的诊断分析器及便携复核见 [ledger-name-allocation-20261125.json](evidence/p11/ledger-name-allocation-20261125.json)，原始 JFR 只留本机 `.work`。该账本优化构件不继承下列旧 P8/P9 JAR 的实服或性能声明。

冻结账本优化构件 `b535b3...` 的四组串行 30 分钟长测已全部完成，原始数据、GC 日志、曲线与便携审计见 [ledger-name-build-shared-20261125.json](evidence/p11/ledger-name-build-shared-20261125.json)。每组均有 119 个常规/30 个堆样本、四客户端 72,000 tick 完整负载及正常退出；队列 worker 和测试 JVM 均退出。Paper/Folia 默认周期堆峰值分别为 476.7/482.4 MiB，前者原采样门通过、后者仅堆门失败；两端 GC 都为 484 MiB，默认裕量问题仍保留。Paper/Folia reserve20 均通过，周期堆峰值 430.2/428.8 MiB，GC 峰值 434/440 MiB。44 个文件含冻结审计器、完成复核和 13 份重叠活动状态；工厂/生态/协议构建与实服回归、所有权读取修复及连续接管均已补记。共享主机结果不构成隔离或目标硬件验收，后续协议队列等构件不继承该性能结论。不要重新启动已结束的 `.work/p11-ledger-names-sequence-20261125.json`。

P8 已补齐房间请求入口限流：同一 UUID 的本地、观战和受信 peer 请求共享突发 8 次、每 250 ms 补 1 次的额度；每人最多 4 个、全服务最多 256 个未完成请求。被拒绝的动作不进入房间调度或存储；peer 拒绝保持原 outbox 可重试，期限仍为 30 秒。配额有界且仅存于当前承载节点内存，不构成完整反作弊。Java 21/25 各 452 项全仓测试、Node 49 项、每 JDK 28 项签名互操作/mTLS 检查通过；两端各 50 项本地提交/崩溃/限流及各 29 项集群接管/真实转发限流检查通过，测试 JVM 均已退出。构建和原本地检查见 [input-admission-20261125.json](evidence/p8/input-admission-20261125.json)；最新 [relay-admission-20261125.json](evidence/p8/relay-admission-20261125.json) 验证了原包保留、多次签名重试、另一玩家查询、释放配额后单次提交、过期及重放拒绝。四个原始请求另经独立 HMAC、UUID、参数与 30 秒期限复核；该轮仅扩展诊断夹具和测试脚本，生产 JAR 未变。

前一批 P8 Java 21 构件 `.work/p8-input-java21.jar` SHA-256 为 `1173b8e10591520e3493a561e5b072a970532817e7b0b831063ed3c90d759d94`，Java 25 构件 `.work/p8-input-java25.jar` 为 `c09edb77d066b12905c70a3bbebf7b6633f8b3ca21ab2dbcf44812b55bbec055`。该批两套 JDK 当时重新构建均复现原哈希；旧构件的五分钟基线见上文，仍无其长测性能验收结果。

P8 现已实现默认关闭的 etcd 房间复制与自动接管：完整规则依赖随房间提交，事务同时比较租约/令牌/所有权与房间版本，结果不明立即暂停并重新恢复。`remote auto` 跟随当前服务器，持久请求不延长原 30 秒期限。默认双向 TLS，集群网络 IO 在有界专用线程；已有本地房间和不同 manifest 均拒绝隐式迁移。配置和信任边界见 [ARENA_CLUSTER.md](ARENA_CLUSTER.md)。

前一批集群 Java 21 构件 `.work/p8-cluster-v2-java21.jar` SHA-256 为 `276636543e2edfdecfba0aa2b956e43b615c44b90eeec398d821c42b77e4c793`，Java 25 构件 `.work/p8-cluster-v2-java25.jar` 为 `45fde4728abcfb9036e916270ba2300cbbb347f6b31d74e292ed892417b0a126`。两套 JDK 各 446 项全仓测试通过；Node 49 项、每 JDK 28 项签名互操作/mTLS 检查通过；真实 mTLS/三节点 etcd 存储故障各 16 项、Paper/Folia 实服接管各 20 项通过。旧模式回归 Paper 静态 32 项、Folia 独立 26 项通过。已完成测试的 JVM 和 etcd 进程均退出，证据与源码归档见 [cluster-takeover-20261125.json](evidence/p8/cluster-takeover-20261125.json)。尚无这个构件的性能结论。

60 轮连续接管重跑已完成，独立复核通过：36 次分区、18 次提交响应丢失后分区、6 次自有 probe JVM 崩溃，逐轮恢复待提交动作并只推进一个回合，最终 tick 60/revision 245，观察到的最长接管为 20.61 秒。总时长 1,239.1 秒，worker、8 个 probe 历史进程和 3 个 etcd 均已退出。完整检查点、日志、源码及便携复核见 [cluster-endurance-20261125.json](evidence/p8/cluster-endurance-20261125.json)。此结果对应冻结 `276636...` 集群构件，属于共享本机真实 etcd/生产存储 probe 验证，不是较新 `1173b8...` 构件、Minecraft 真人或整机故障验收。

首次 `.work/p8-cluster-endurance-20261125.json` 在 50/60 轮后中断，原因不明，不能计为通过；原始记录、进程消失观察和新增 SIGTERM 清理验证保留在 [endurance-interruption-20261125.json](evidence/p8/endurance-interruption-20261125.json)。新脚本保留逐轮检查点，SIGTERM/SIGINT 记录失败并清理自有进程；便携工具 `scripts/audit_arena_endurance.py` 的 10 项回归通过。CI 已加入复核器测试及固定 SHA-256 的 etcd 检查，未推送或运行远端 CI。

此前 P9 已补齐只读 provider 复核入口与不可变复核记录：`/genesis settlement reconcile <saga-uuid> <revision> <extension-id>` 使用独立 OP 权限、当前 revision、固定 provider ID 和精确扩展授权。复核只查询回执并推进本地恢复游标，不执行转账或补偿。审计逐条校验、每页最多保留 20 条完整记录，页外损坏也拒绝读取；审计先写入后再保存游标；UNKNOWN、服务撤销或重新注册、身份变化、损坏审计与写入失败均有验证。`reviews <saga-uuid> [page]` 可查询操作员和前后状态。Java 21/25 `clean verify` 各 436 项，Paper/Folia 各 25 项实服检查及四次正常启停通过，见 [operator-reconciliation-bounded-20261125.json](evidence/p9/operator-reconciliation-bounded-20261125.json)。两个测试 provider 和离线玩家不构成真实经济或真人验收。

此前 P9 Java 21 插件为 `7fb11563d7a38cb42828380fd362d2249968b6c4a39611a31f5f01035b37cec8`，Java 25 构件为 `498be3064e287062b737181bd7913269a60041ed0de343ecccb161dee53bc3b6`；该批冻结构件分别保存在 `.work/p9-recovery-v3-java21.jar` 和 `p9-recovery-v3-java25.jar`。最终构件另通过 49 项 Node 回归、每 JDK 各 10 项设计互操作及 18 项实际 mTLS 签名验证。P9 八个测试 JVM 已确认退出；真实结算继续关闭。

冻结 P5 构件的四组 30 分钟长测现已全部结束并归档到 [p5-baseline-shared-20261125.json](evidence/p11/p5-baseline-shared-20261125.json)。Paper/Folia reserve20 均通过，堆采样峰值分别为 424.0/429.0 MiB，GC 日志峰值 434/438 MiB；Paper 默认采样门通过但 GC 485 MiB 超限，Folia 默认采样 483.2 MiB 超限，原记录保留。四组均为 119 常规/30 堆样本、完整四客户端负载、正常退出；便携审计全部一致。共享主机还运行其他 Minecraft 服务与短时开发 JVM，额外重叠活动已写入证据。用户只用本机，隔离/目标硬件验收继续待办；这些性能结果不属于较新的 P8/P10/P9 构件。

前一批 `ac0058...` 构件的队列已全部完成：Paper/Folia SDK 各 117 项、各 17 次正常启停；普通代理各 26 项，统一房间模式各 32 项；测试 JVM 均已退出。证据已归档到 [extension-lifecycle-20261125.json](evidence/p10/extension-lifecycle-20261125.json) 与 [network-authority-20261125.json](evidence/p8/network-authority-20261125.json)。这些结果验证了跨后端单一入场、网关拒绝本地房间、错误角色配置保留存档、动态服务失效、崩溃/过期/写入失败恢复；仍不构成自动复制接管或真人验收。

冻结 P9 `7fb115...` 构件四组本机 30 分钟长测已完成并归档到 [recovery-build-shared-20261125.json](evidence/p11/recovery-build-shared-20261125.json)。Paper/Folia 默认组仅 heap 峰值 483.9/481.9 MiB 超过 480 MiB，GC 补充峰值为 484/506 MiB；两端 reserve20 均通过，周期堆峰值 432.7/433.0 MiB、GC 峰值 434/439 MiB。四组各 119 常规/30 堆样本、四客户端 72,000 tick 完整，全部便携审计一致，队列 worker 和测试 JVM 已退出。共享主机的其他 Minecraft 服务、Maven/签名检查、账本 JFR 诊断与入口限流实服检查存在重叠，已补充记录；本批不能替代隔离验收，也不适用于后来的账本优化或入口限流构件。

## 历史开发记录

本轮新增八类个人原子存档，Paper/Folia 各通过 59 项迁移和进程崩溃检查；跨服存储故障重试与崩溃去重各 21 项通过。Java 21/25 各 401 项、Node 39 项通过，证据见 [个人状态摘要](evidence/player-state/summary-20261125.json) 与 [存储说明](PLAYER_STATE_STORAGE.md)。已实服验证的 Java 21 构件 SHA-256 为 `648f3c46925a2a5606ed7c89b1dba38676892ee6f3a1be22391c32b385750427`，是该组实服证据对应的历史构件；同源 Java 25 构件只做了全仓验证。

P10 又补齐了离线作者加密密钥、封装/签名/验证工具及 Node/Java/OpenSSL 互操作。该批 Java 21/25 `clean verify` 各 404 项，Node 46 项及每个 JDK 各 10 项互操作测试通过；该批 target 为 Java 21 构件 `529042eb08fa11befbaa580cc606cdfea3502be221950ed1913357fa78fac84d`。证据见 [offline-tools-20261125.json](evidence/p10/offline-tools-20261125.json)。该构件不继承前述精确 JAR 的实服或性能验收声明。P6 已在该构件上补齐两处提交边界验证：Paper/Folia 各 22 项通过，含账本写入失败、账本已提交但回执失败、进程崩溃和重放去重，详见 [commit-boundaries-20261125.json](evidence/p6/commit-boundaries-20261125.json)。

P8 在同一 Java 21 构件上各通过 43 项检查，覆盖非 OP 五客户端权限、保存失败回滚、三次进程崩溃、连续超时写入失败和删除重试。证据见 [commit-recovery-20261125.json](evidence/p8/commit-recovery-20261125.json)。

P8 跨服房间命令与 `arena-room/2` 已完成本机验证：该批 Java 21/25 全仓各 410 项、Node 46 项、每 JDK 各 10 项互操作测试通过；Paper/Folia 代理各 26 项、v2 本机故障恢复各 43 项通过，P6 共用发件箱回归 22 项通过。该批 target 为 Java 21 构件 `f678534100992763d0e29dd1af04a6f4c2aaec1233f1358e754b4751a5cf440d`。详细证据及失败记录见 [peer-relay-20261125.json](evidence/p8/peer-relay-20261125.json)。仅本机验证、未推送发布；这些结果不构成新构件性能验收。

P5 已补当前步数校验和目录访问失败处理：Java 21/25 各 414 项、Node 46 项通过；Paper/Folia 非 OP 三客户端各 50 项提交失败、旧菜单、权限及四次进程崩溃检查通过。该批 Java 21 构件为 `79b6418712a451baebb3b768915fb8686056b1918cbe96b38d5589e8363959f2`，见 [commit-recovery-20261125.json](evidence/p5/commit-recovery-20261125.json)。旧 `share step <group-id>` 命令须增加已观察到的当前步数；存档格式不变。该构件的共享主机 P11 串行长测已完成，四组结果见当前状态与 P11 文档。

审核签名工具现支持加密 PKCS#8 密钥、独立 `SGREVIEW_KEY_PASSPHRASE` 和受限私钥读取；自动化验证删除工作密钥后从加密备份恢复同一指纹/签名，最新 Node 49 项通过。证据见 [reviewer-encrypted-20261125.json](evidence/p10/reviewer-encrypted-20261125.json)。插件 Java 构件未变；后续独立组织签名服务见下文，真实组织密钥保管与真人恢复演练仍待做。

P10 独立组织签名服务已实现：TLS 1.3 双向证书验证、按指纹固定客户端，限制签名角色/UUID/命名空间/设计类型；固定 Java 校验器验证完整设计；审计回执落盘并同步后才返回签名。支持相同请求幂等重试、范围收缩后的重试权限复核、容量限制、单实例锁、轮换撤销及外部摘要锚定的备份验证。Java 21/25 各 18 项实际 TLS/Java 检查、49 项原有 Node 回归全部通过；详见 [组织签名说明](ORGANIZATION_SIGNER.md) 与 [测试证据](evidence/p10/organization-signer-20261125.json)。尚未部署真实组织身份或托管生产密钥；Java 插件构件未变。

本轮继续实现了 P8 可选统一房间服务器：各后端配置同一 `arena-relay.authority-server`，网关禁止本地承载房间，v2 HMAC 包绑定该网络标识，旧独立模式保留 v1 编码；已有房间的网关拒绝恢复并保留存档。P10 扩展生命周期现在响应服务注册、撤销、替换和重复服务；清理异常也撤销能力，运行时刷新在全局调度器合并执行。说明见 [ARENA_RULESETS.md](ARENA_RULESETS.md) 和 [EXTENSION_SDK.md](EXTENSION_SDK.md)。

这批 Java 21/25 `clean verify` 各 420 项、Node 49 项、每 JDK 各 10 项互操作测试通过。该批 Java 21 构件 SHA-256 为 `ac0058c845c2c9531a94062abc8422fa269d4dd035a9d370f2eb4136f725a974`，Java 25 构件为 `78091879ca3048c99125251ca18388105180e2b2104192942807c2c85f643256`。该批 P8/P10 实服队列现已完成，结果见下方“当前继续开发状态”；不继承旧构件的性能结果。

该批本机后台队列已完成冻结 P5 构件的四组长测，并以 `ac0058...` 构件验证 Paper/Folia SDK、普通代理及统一房间模式。完整结果与构件区分见下方“当前继续开发状态”；原运行状态保留在 `.work/final-validation-sequence-20261125.json`，不是待重启的任务。

此前已补齐 P7 已签名批准的 Paper/Folia 实服成功恢复，各 19 项检查通过。P11 本机共享主机 30 分钟结果为：Paper 默认配置通过；Folia 默认堆门失败，显式 G1 reserve 20% 加 GC 日志的复测通过，原失败证据保留。用户确认仅使用当前主机，隔离长测保留待办。换设备后先阅读本文和 [PHASE_STATUS.md](PHASE_STATUS.md)，再接着完成下列优先事项。本文于 2026-11-25 更新。

## 阶段进度

| 阶段 | 已实现与已验证 | 剩余工作 |
|---|---|---|
| P0 基础 | 五模块、设计格式、API、配置权限与上游源码审计；基础实服启停通过 | 本阶段基础验收已通过 |
| P1 实验室 | 确定性网格、动作、检查点、回放、玩家 Inventory | 真人流程、长时负载与机器断电验收 |
| P2 蓝图 | 编辑、连接、预算、撤销、权限、私有虚拟装配与进度保存 | 真人操作体验、长时负载与机器断电验收 |
| P3 程序 | 完整 256 节点分页、跨页输入及字节预算内撤销；25 个 typed IR 操作、编译、有界解释器、编辑菜单、已有节点参数/输入编辑、实验室运行及玩家单步/断点调试；当前两端各 35 项故障/恢复检查、18 份编辑及 10 份实验室存档独立复核通过 | 真人可用性与实服玩家验收 |
| P4 通信 | 协议芯片、同服消息、HMAC peer relay、持久 outbox 与去重；提交、收件人、载体和反馈均有调度前额度；发件箱访问/路径故障拒绝且保留原包，当前 Paper/Folia 协议各 77 项通过 | 真人多玩家、长期故障与机器断电验收 |
| P5 生态 | 8×8 空间生态、物质/能量守恒、复合反应、v4 迁移、共享组；100,000 步恢复测试、当前步数防重、命令/菜单统一准入及两端各 57 项保存故障/崩溃检查通过 | 真人协作、共享组长期故障与机器断电验收 |
| P6 工厂 | 四人名册、订单竞价交付、工位、唯一账本、远程命令及 72,000 tick 恢复；准入、存储边界、WAL 提交恢复已验证；当前两端各 64 项，发件箱路径修复后原包重试与最终存档重放一致 | 真人四人体验、断电及更长时间故障验证 |
| P7 竞技规则 | schema-2 地图、胜利条件、预算、ACL、不可变发布、Ed25519 审核、历史查询、显式恢复；签名批准恢复及存储访问已验证，当前两端各 208 项路径/恢复检查、304 份路径快照独立复核通过 | 真人审核、内容策略与身份核验 |
| P8 多人竞技 | 新增本地/跨服公开席位分页、UUID/空闲位/房主查询，Paper 37/Folia 43 项及 538 份存档独立复核通过；固定规则、UUID 席位、锁步、观战、检查点、peer 命令、etcd 多数派复制与自动接管；发送端玩家、传输载体及目标 actor 配额已实现；所有权读取修复构件两端各 41 项集群检查通过，双 JDK 各 7 项读取故障和 16 项存储故障通过；上一批发送端构件各 16 项 P4 和 15 项 P6 回归通过；读取修复构件 60 轮连续接管及便携复核通过；工厂存储修复涉及的共用发件箱在两端各 41 项回归通过；本地存档访问故障和链接替换拒绝两端各 64 项、20 存档独立复核通过；当前发件箱路径构件两端独立竞技各 57 项通过，不继承旧集群结果 | 真人体验、完整反作弊、更长时间及机器级故障测试 |
| P9 结算 | 有界 saga、精确回执 bridge、只读 provider 复核、操作员审计；不可访问日志拒绝读取，两端各 31 项实服故障/恢复检查及 16 条 saga/18 条决议独立复核通过 | 稳定上游依赖、生产 adapter、业务授权、真实 provider 处置和经济故障验收；真实结算关闭 |
| P10 交换与扩展 | Ed25519 `.sgdesign`、作者信任表、签名归档、mTLS 组织签名服务、离线加密工具；精确授权 SDK 两端各 117 项验证通过；组织签名审计改为索引，满 4,096 条记录的小堆恢复与真实 mTLS 重试通过；同进程重载保留已知回执；命名管道、目录身份和锁所有权变化均拒绝，原记录保留及精确恢复通过；停服结束当前签名并清理未完成连接；校验失败等待进程关闭后释放队列及锁，原请求恢复可精确重试 | 组织身份/密钥保管验收、第三方发布者及真人验收；扩展默认关闭 |
| P11 工程与发布 | 名册构件双 JDK 各 806 项、每 JDK 签名互操作 85 项、Node 50 项、Python 18 项及 Paper 37/Folia 43 项功能检查通过，无新性能结果；程序分页构件双 JDK 各 802 项、每 JDK 签名互操作 85 项、Node 50 项、Python 18 项及两端各 21 项功能检查通过，无新性能结果；前一导出构件双 JDK 各 798 项、两端各 25 项功能检查独立保留；前一蓝图导航构件双 JDK 各 780 项、每 JDK 85 项签名互操作、Node 50 项、Python 18 项及两端各 41 项检查通过，无新性能结果；前一复制构件双 JDK 各 777 项、每 JDK 85 项签名互操作、Node 50 项、Python 18 项及两端各 27 项功能检查通过，无新性能结果；前一节点编辑构件双 JDK 各 768 项、每 JDK 85 项签名互操作、Node 50 项、Python 18 项及两端各 35 项功能检查通过，无新 P11 性能结果；前一调试构件 757 项/实服 36 项独立保留；前一查询构件 749 项/实服 68 项、审核路径构件 740 项/实服 416 项独立保留；前一发件箱构件 699 项/实服 396 项独立保留；冻结协议构件四组长测已完成，默认 Paper 周期门通过/Folia 失败，GC 484/485 MiB，两端 reserve20 通过；冻结账本优化及 P5/P9 历史结果独立保留，CI、SBOM、发布流程已实现 | 隔离主机与目标硬件验收、默认堆门、正式发布及真人留存数据 |

阶段中的“离线客户端”指自动化 Minecraft 客户端，不等同于真人验收；模拟 provider 测试不等同于真实经济适配器。

## 最近完成的代码

- 个人状态从平台 PDC 保存周期迁移到独立文件；设计与编辑草稿同次提交。写入失败恢复界面会话，腐损文件不静默回退旧 PDC。
- 跨服协议存储错误不发送拒收 ACK，保留源端 outbox 重试；消息与去重回执原子提交，清空后崩溃重放保持去重。
- 新增 Paper/Folia 旧插件升级、写入故障及 SIGKILL 实服脚本，保留两次测试脚本自身的失败记录；修正文档中行为图编辑尚未实现的过时说明。

- 审核签名绑定候选 SHA-256、reviewer UUID、结果和准确拒绝理由；决议保留公钥、指纹和签名。新决议必须有受信 Ed25519 签名；旧 v1/v2 决议保留原审核者恢复路径。
- `/genesis arena decisions [page]` 每页读取 20 条决议；`decision <sha256>` 展示签名及 `PUBLISHED`、`APPROVED_AWAITING_PUBLICATION`、`NOT_PUBLISHED` 状态。查询本身不执行恢复。
- `/genesis arena recover <sha256> <reviewer-uuid> <original-signature>` 可由授权玩家或控制台调用，只重放已有的签名批准。恢复前复核候选来源、当前编辑 ACL、版本和依赖；写入失败保留候选，成功重试不重复发布。
- 修复 240 字中文拒绝理由写入后无法重读，决议读写上限统一为 2 KiB；Java/Node 拒绝非法 Unicode，并共用多语言签名向量。Node `verify` 模式要求预先核对的公钥指纹。
- `server_smoke.py` 增加审核查询和恢复拒绝路径检查，并修复 Windows 下 263 字符发布文件路径造成的误报。

关键实现：`ArenaReviewQueue`、`ArenaReviewCommands`、`ArenaReviewRecoveryCommands`、`PublishedDesignStore`、`StarGenesisPlugin`；签名工具为 `scripts/arena_review_sign.mjs`。命令和信任语义见 [ARENA_RULESETS.md](ARENA_RULESETS.md) 与 [DESIGN_EXCHANGE.md](DESIGN_EXCHANGE.md)。

## 上次交接的验证结果

| 验证 | 结果 | 范围 |
|---|---|---|
| Java 21 `clean verify` | 392 项，0 失败/错误/跳过 | 全仓测试与插件打包 |
| Java 25 `clean verify` | 392 项，0 失败/错误/跳过 | 全仓测试与插件打包，类文件目标 Java 21 |
| 审核/发布定向测试 | 39 项通过 | 成功恢复、重复恢复、撤销信任、权限/依赖/来源复核、非法恢复拒绝、写入失败重试 |
| Node 脚本测试 | 36 项通过 | benchmark、代理 helper、审核签名工具 |
| Paper 1.21.11-132 | 31 项控制台检查通过 | 插件生命周期、查询、恢复用法、拒绝新建批准 |
| Folia 1.21.11-14 | 31 项控制台检查通过 | 同上 |

上次交接的摘要与构件哈希：[review-recovery-20261125.json](evidence/p7/review-recovery-20261125.json)。换设备可读取的原始日志与哈希索引见 [handoff-log-index-20261125.json](evidence/p7/handoff-log-index-20261125.json)。此前阶段证据保留在 `docs/evidence/`；失败记录也保留。

此前 Linux 环境 Java 21/25 全仓验证各 392 项通过，Node 回归为 39 项。当时构建的插件 SHA-256（Java 25 构建、Java 21 目标）：`488a187473743e2ea07524d770ad05158ba1ee8696dd2cc73f040b710c822e7f`；Paper/Folia P7 实服恢复使用此同一构件。JAR 位于本机 `stargenesis-paper/target/`，新设备应重新构建；它不是已发布的稳定版本。

## 本次 P11 长测结果

Paper 共享主机 30 分钟长测已经完成并通过：负载开始于 `2026-11-25T08:41:37.994Z`，测量时长 1,800 秒，服务端退出码 0；119 组常规指标、30 组堆指标满足覆盖门。TPS P50 为 20，tick P95 为 1.3 ms，RSS 峰值 1,041.3 MiB，堆峰值 469.7 MiB。证据已归档到 `docs/evidence/p11/linux-shared-long-20261125/`。

Folia 默认配置的 30 分钟长测也已完成，119 组常规指标与 30 组堆指标齐全，正常退出码 0；仅 heap 峰值 483.8 MiB 超过 480 MiB 门槛，其余门通过。两端默认结果与日志均在 `docs/evidence/p11/linux-shared-long-20261125/`，不能把 Folia 默认运行记为通过。

Folia 显式 G1 reserve 20% 加 GC 日志的复测已完成并通过：测量时长 1,800 秒，TPS P50 20、最高利用率区域 MSPT 采样 P95 0.39 ms、RSS 峰值 957.7 MiB、heap 峰值 432.1 MiB；119 组常规样本和 30 组堆样本，正常退出码 0。四客户端完成 3,600 次状态查询、720 次持久化推进及 72,000 tick，退出事件仅为测试结束。完整证据、实际 JVM 参数、GC 日志和独立复算见 [linux-shared-g1-reserve20-20261125.json](evidence/p11/linux-shared-g1-reserve20-20261125.json)。新的 `--g1-reserve-percent`、`--gc-log` 仅影响显式调参运行，默认参数、512 MiB 堆上限、原负载和验收阈值不变。

三次历史长测进程均已退出。这些数据对应旧构件，不证明新增个人文件 IO 的性能。测试主机为 Ryzen 9 9950X、32 逻辑处理器、约 91.9 GiB RAM 的共享 Linux 主机；`ActiveProcessorCount=4` 不是四核资源限额，不能据此声称已验证四核/8 GiB 目标机器。Paper 与 Folia 的 tick 指标来源也不同。负载范围、可复核命令与堆曲线见 [P11_BENCHMARKS.md](P11_BENCHMARKS.md)。

本轮代码已在本地提交：`162049d` 为 P7 实服恢复与 Linux 进程监测，`5827955` 为显式 G1/GC 日志参数。本轮没有推送 GitHub，也没有新的远端 CI 通过声明；推送前应核对 `git status` 与提交记录。

## 新设备继续开发

安装 Git、JDK 21（另用 JDK 25 验证矩阵）、Python 3.12、Node 22。设置 `JAVA_HOME` 并把 Java 加入 PATH。Maven Wrapper 会下载固定 Maven 3.9.11；纯 Java/Node 单元测试不需要 Minecraft 服务器或 Mineflayer。

```sh
git clone https://github.com/addxiaoyi/StarGenesis.git
cd StarGenesis
git switch main
git pull --ff-only
python scripts/check_boundaries.py
sh mvnw -B -ntp clean verify
node --test scripts/server_benchmark.test.mjs scripts/protocol_proxy_smoke_helpers.test.mjs scripts/arena_review_sign.test.mjs
```

Windows 将 Maven 命令改成 `mvnw.cmd -B -ntp clean verify`。上次 Windows 主机内存紧张时使用以下参数完成两套 JDK 的验证：

```powershell
$env:MAVEN_OPTS='-Xmx384m -XX:MaxMetaspaceSize=192m -XX:ActiveProcessorCount=2'
.\mvnw.cmd -T1 '-DargLine=-Xmx192m -XX:ActiveProcessorCount=2' clean verify
```

插件产物为 `stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar`。安装 shaded JAR；`original-*` 和各库模块 JAR 不作为独立插件安装。

`.work/`、本机 JDK、服务器 JAR/世界、代理、Mineflayer 依赖、私钥、运行时信任文件和 `target/` 不通过 Git 迁移。需要实服测试时按 README 与各 engine 文档重新准备隔离目录；只在已接受 EULA 的前提下启服。自动客户端脚本使用 `.work/arena-e2e` 中的 Mineflayer，benchmark 另支持客户端模块目录参数。旧证据中的绝对路径属于原 Windows 主机，不能直接当作新设备路径使用。

## 下一步优先事项

当前总目标仍为完成各阶段，不能把本轮存储改动当作 P1–P11 全部完成。P6 两处提交边界故障和 P8 本机提交/超时/进程崩溃检查已完成；P8 受信 peer 命令与 revision 防重已实现；P5 本机持续写入故障与崩溃检查已完成，长测、P8 统一房间与 P10 SDK 队列已完成并归档，房间复制与接管、输入限流和冻结构件 60 轮耐久测试现已完成；下一步推进更长/机器级故障、进一步输入安全及 P10 组织身份/密钥保管与外部发布者验证；组织签名服务和离线工具已完成。P9 只读人工复核已实现并通过合成 provider 实服验证；生产适配依赖仍未固定，真实结算保持关闭。

1. P7 审核路径修复已完成：当前 Paper/Folia 各 208 项检查通过，含每端三次正常启停与 18 种目录/记录替换故障；原始提交、签名决议、已发布内容保持不变，修复后首次决议和终态清理重试成功。复现方法与边界见 [P7_RECOVERY_ACCEPTANCE.md](P7_RECOVERY_ACCEPTANCE.md)，最新证据见 [review-storage-paths-20261125.json](evidence/p7/review-storage-paths-20261125.json)。此前 19 项成功恢复及各批存储访问证据独立保留；离线客户端、恢复待审字节的故障模型和正常重启不替代真人与断电验收。
2. 用户已确认本轮仅使用当前 Linux 共享主机；多批冻结构件的 30 分钟结果已分别归档，隔离性能验收保留待办。后续具备环境时，在无其他 Java 工作负载的目标硬件分别运行 P11 30 分钟门；保留默认配置与显式调参配置的区别，继续调查 Folia 默认堆峰值超限。两端都要满足 TPS P50≥19、tick P95≤50 ms、可用内存≥1,024 MiB、RSS≤1,536 MiB、heap≤480 MiB、五类指标样本覆盖率≥80%；不能用共享主机结果、短测或失败记录代替隔离验收。见 [P11_BENCHMARKS.md](P11_BENCHMARKS.md)。
3. 按 P1–P8 的缺口补真人多人可用性和异常保存流程；若继续 P9，先固定已发布上游 API，再实现生产 adapter 与授权/处置流程。已按固定 StarCore `f1ffcf83473c6d3c3eb1e03fd76d8d5cdb7e0524` 复核 nation-resource 接口：其持久单国家扣减/发放没有当前 SPI 所需的双国家原子转移与权威域绑定，动态服务也不在根 ABI 表中。8 份 Git 源码与摘录已核对，见 [专项审计](audits/STARCORE_RESOURCE_CONTRACT_20261125.md)；没有构建上游或改动其开发工作区。后续须先确定公开事务契约和发布构件，不能用两个单侧调用直接接入。

继续保持 `integrations.allow-real-settlement: false`；模拟资源不兑付真实物品或货币。保留历史 codec/决议读取兼容、固定版本/哈希依赖、原子保存与去重记录。每次有行为变更时完成相应测试与正式 verify，再更新阶段证据。

可在新设备直接交给 Codex：

> 继续 StarGenesis 代码开发。先读 docs/DEVELOPMENT_HANDOFF.md、docs/PHASE_STATUS.md 和 docs/PRODUCT_CONTRACT.md，确认 Git 状态。最新 P8 已完成本地/跨服公开席位名册：每页 8 项、最多 8 页，显示玩家 UUID、空闲位、房主和 revision；不泄露个人待提交动作。双 JDK 各 806 项 Maven / 85 项签名互操作、Node 50 项、Python 18 项及 Paper 37/Folia 43 项功能检查通过，538 份存档独立复核；证据在 roster-20261127.json，target 为冻结 Java 21 构件。此前程序完整 256 节点分页及设计 JSON 导出证据独立保留，勿重复运行已完成验证。下一步可补 P7 地图编辑入口只能修改红蓝各两个出生位、未开放模型支持的八队/64 席位的功能缺口。P9 生产 adapter 的公开原子 API 与发布构件依赖未解决，真实结算关闭。继续按全部阶段缺口推进；真人、组织身份、物理断电、目标硬件隔离性能和正式发布仍未验收。当前只使用 Linux 共享主机，不把合成或历史冻结构件证据冒充新的阶段通过。

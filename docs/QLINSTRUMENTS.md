# QLInstruments 可选乐器桥接

审查基线为 `Ydxc20091/QLInstruments` 的 `main` 提交
[`15c2ec6b528528e6bf0e12d58f65dd2e01d57b4b`](https://github.com/Ydxc20091/QLInstruments/tree/15c2ec6b528528e6bf0e12d58f65dd2e01d57b4b)，版本 `0.2.0-rc.3`，审查日期为 2026-12-05。
上游插件名为 `QLInstruments`，主类为 `net.ydxc.qlinstruments.InstrumentsPlugin`。

StarGenesis 提供当前玩家范围的可选命令桥接。QLInstruments 未安装、停用、版本不同或 API 契约不符时，命令关闭本次访问；其余 StarGenesis 功能不依赖乐器提供方。

## 命令与权限

所有子命令和 Tab 补全同时要求 `stargenesis.instruments` 与上游的 `qlinstruments.use`。仅用于当前在线玩家，并在玩家所属区域执行；不接受目标 UUID、其他玩家名或作品 ID。桥接会自行检查上游使用权，避免按 UUID 控制演奏的公开 API 绕过上游原生命令的权限要求；任一节点中途失效均取消当前调用后续结果。

| 命令 | 上游调用与含义 |
| --- | --- |
| `/genesis instrument status` | 校验插件和完整 API 签名，不读取曲库，不调用演奏 API |
| `/genesis instrument open` | `openHeld(Player)`，请求打开当前主手曲谱的上游界面 |
| `/genesis instrument play` | `playHeld(Player)`，请求当前手持演奏 |
| `/genesis instrument play <part>` | `playHeld(Player, String)`，请求指定声部 |
| `/genesis instrument playing` | `playing(UUID)`，查询当前玩家是否在演奏 |
| `/genesis instrument pause` | `pause(UUID)`，请求暂停或恢复当前玩家演奏 |
| `/genesis instrument seek <measure>` | `seek(UUID, int)`，请求跳转到从零开始计数的小节 |
| `/genesis instrument stop` | `stop(UUID)`，请求停止当前已启动的演奏 |

`seek` 接受十进制整数 `0..9999`，单位是 **zero-based measure（从零开始计数的小节）**，不是 tick 或秒；曲内范围和合奏控制者仍由上游校验。声部参数限定为 1..64 个 ASCII 字母、数字、`_`、`.`、`:` 或 `-`。无效参数不会查找或调用提供方，也不会回显原始参数。

公开命令入口在首次宿主/权限回调前捕获最多两个参数，补全最多一个；后续解析只读副本，null或超限数组沿用原拒绝路径。新增两项直接调用回归分别覆盖玩家查询、本地权限及上游权限回调对原数组的改写，`InstrumentControllerTest` 当前为41项简单 `@Test`，均待当前输入的编译/执行，见[入口快照审查](audits/PUBLIC_REQUEST_SNAPSHOTS_20261206.md)。

`open` 交给上游继续检查手持物品、谱面和作者权限。没有 `scores` 子命令：上游 `API.md` 明确禁止将 `listOwn` 或任意作品 ID 读取包装成普通玩家曲库。没有直接 `edit` 子命令：`edit(Player, Score)` 需要经过安全来源取得的谱面对象，当前桥接不接收作品 ID；编辑入口使用 `open` 的上游 GUI。

## 异步演奏与停止限制

上游 `playHeld` 在仓储加载后异步启动演奏，方法返回 `void`。桥接回复 `REQUESTED` 只表示调用已提交且当次访问检查通过，**不表示演奏已经开始或必定成功**。`open` 的回复同样表示请求已提交。

当前上游 `InstrumentsAPI.stop(UUID)` 只停止已启动的演奏，没有递增 pending play request ticket。若先调用 `play`，再在仓储加载完成前调用 `stop`，该加载中的请求仍可能随后开始。上游自身 `/qli stop` 还执行请求票据失效，语义更强；StarGenesis 不反射私有实现、不伪造上游命令，明确保留并提示此限制。

唯一公开的演奏事件 `PerformanceStartEvent` 用于取消开始或加入，没有确认完成事件。因此桥接不虚构完成事件、加载取消能力或演奏完成回执。

## 运行时信任边界

生产代码不导入、打包或复制上游 API。每次命令从当前服务端重新取得 `QLInstruments` 插件，再使用该插件自身 classloader 加载 `net.ydxc.qlinstruments.api.InstrumentsAPI`，并检查：

- 插件启用、名称与审查版本精确匹配，且属于同一 `Server`。
- API 是提供方 classloader 定义的公开 `final` 类。
- Bukkit ServicesManager 注册的 service class、注册 owner 和 provider 精确身份一致；provider 的运行时类必须就是该 API 类。
- `openHeld(Player)`、两个 `playHeld` 重载、`playing(UUID)`、`pause(UUID)`、`seek(UUID,int)`、`stop(UUID)` 的声明类、公开实例方法形态、参数和返回类型全部精确匹配。
- 调用前后重新检查插件、管理器、服务注册和 provider 身份，拒绝卸载或重注册期间的旧结果。
- 最后一次权限检查后追加一遍有界的提供方身份复核，防止该权限回调期间卸载、禁用或重新注册后调用旧实例；随后复核玩家连接、区域和宿主上下文，避免提供方终检回调期间退出、重连或关闭后继续调用。两步均不再次触发权限回调。

版本字符串和 API 身份检查**不能证明安装 JAR 与审查提交字节一致**。部署者仍须确认取得的构建源和依赖；状态输出中的 source 是审查基线，不是运行中 JAR 的哈希证明。

所有调用前后检查 StarGenesis 启用状态、两项权限、玩家所属区域、在线状态、UUID、原始 `Player` 连接实例和服务端归属；两次权限回调之间也复核连接上下文。同 UUID 的重连不继承旧调用结果。同次调用观察到失权、授权检查异常、连接/区域/宿主失效后永久取消，即使后续恢复授权或原连接也不再投递。消息发送异常同样取消余下输出，包括用法第二行与拒绝消息失败后的错误回复；提供方业务异常本身不撤销仍有效的访问，仅在原授权仍有效时返回有界异常类型，不回显其消息。已经发生的上游副作用不会因检查失败而重试。

控制器和桥接均拒绝同线程重入，并在每次调用结束后移除线程局部守卫；Folia 不同区域线程的独立玩家可以并行调用。关闭标记仍为全局原子状态，关闭后永久拒绝新访问。桥接不创建线程、调度任务、future 或仓储连接，不跨命令缓存 provider，也不会关闭由上游所有的服务。Tab 补全只返回固定子命令，不访问曲库或提供方。

## 部署、授权与兼容状态

上游当前源码以 Java 21、Paper API 1.21.8 和 CraftEngine 26.9 编译。QLInstruments 硬依赖 CraftEngine；其插件描述还列出 DialogEngine、ArcMenu、nodes 为软依赖。运行时仍须安装 Dialog Engine 0.8.4 或 ArcMenu Premium 4.0.5 至少一项作为界面后端。在 `plugins/QLInstruments/config.yml` 设置 `dialog.backend` 后重启：`auto` 自动选择已启用后端，两者都有时优先 Dialog Engine；`dialog-engine` 要求 Dialog Engine；`arc-menu` 要求 ArcMenu Premium。上游构建目前需要本地 DialogEngine 0.8.4 JAR。README 的兼容声明不等于 StarGenesis 已完成实际服务端验证。

上游许可证为 GPL v3；`THIRD_PARTY_NOTICES` 另列录音 CC0 及 SQLite、Sparrow 等第三方声明。StarGenesis 的 MIT 主体只包含独立编写的反射适配和测试，不包含上游源码、录音、资源包、依赖 JAR 或 GPL 插件构建物。使用者独立取得并安装 QLInstruments、CraftEngine 及需要的依赖，遵守各自分发条款。

本次实现附带代理夹具测试源码，覆盖命令路由、精确 API 契约、权限与连接变化、服务替换、重入、关闭、异常隔离和输入边界。**尚未执行这些测试或构建，也尚未完成真实 Paper / Folia 实服验收。** 本文不将纯反射夹具通过、上游 README 或版本匹配当作实服兼容证明。

2026-12-06 较早批次复核新增13项回归源码，覆盖短暂撤权后恢复、授权检查暂时抛错、原连接恢复、用法首行投递失败及拒绝消息失败后权限恢复，以及最终插件/服务查询回调期间的离线、区域变化、重连、服务端变化、宿主停用和关闭；两项终检用例各覆盖6种变化，且断言不增加权限回调。另以独立的上游权限夹具覆盖全部命令和补全的拒绝、权限检查异常、发现期间撤权、各演奏操作后撤权、短暂失权或检查异常后恢复，以及补全末次检查失权后恢复。该批 `InstrumentControllerTest` 为39项简单 `@Test`。这13项同样尚未编译或执行，不将源码断言或进程守卫通过当作Java结果。当前增量清单与资源收据见[四上游集成总览](UPSTREAM_INTEGRATIONS_20261206.md)。

实服验收应至少包括：

1. 使用明确来源的审查版本，分别验证未安装、错误版本、禁用和正确安装时的行为。
2. 在目标 Paper / Folia 与对应 CraftEngine 版本上，验证玩家所属区域和上游自身线程检查。
3. 验证有权/无权玩家、控制台、退出与同 UUID 重连、提供方重载和 StarGenesis 关闭。
4. 使用合法与非法手持曲谱，验证 `open`、整谱演奏和声部演奏；不得将 `REQUESTED` 记录为已启动。
5. 验证暂停、恢复、零号小节、最后合法小节、越界小节和合奏非控制者；曲内校验由上游负责。
6. 在仓储加载期间及演奏开始后分别执行 `stop`，保留 pending request 不被公开 API 取消的已知限制证据。

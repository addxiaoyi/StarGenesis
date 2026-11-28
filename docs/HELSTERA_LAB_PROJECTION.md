# Helstera 实验室模型投影

可选扩展将自己的 P1 资源实验映射为 Paper 世界中的临时模型。位置、AgentId、资源、得分和回放由实验室 worker 决定；显示实体不会回写模拟。仅支持 Paper 1.21.11，不是 Folia 桥接、模型外观验收或 P10 阶段通过声明。

## 使用

安装基础 StarGenesis、StarGenesisHelstera，以及下文的修补版 helsteraMobs。提供方须事先加载模型；StarGenesis 不自动加载模型、创建资源包或注册行为。

```text
/genesis model inspect <model-id>
/genesis lab start 42 2 commands
/genesisprojection start <model-id>
/genesisprojection status
/genesisprojection stop
/genesis lab stop
/genesis lab resume commands
```

`stargenesis.projection` 默认 OP，仅能预览自己的运行中实验。预览固定于启动位置附近，一个模拟格对应一方块，附近玩家可见。commands 模式与 status 不打开菜单；Paper默认仍使用菜单，Folia保持命令模式。

实验结束/停止、断线、权限撤销、切换世界、服务失效、模型卸载/替换和插件停用会停止预览。重新开始、恢复和回放都有新的投影会话身份；不跨重启自动恢复。

2026-11-28入口补强：每场绑定原Player连接对象、世界UUID和精确LabProjectionSource服务注册，快照读取与投影调用前后重验权限、在线状态和绑定。相同UUID的新连接或相同provider重新注册也会使旧场次失效；旧连接的退出事件不会停止新连接的预览。重复start和回调重入不覆盖已跟踪场次，最多保留4个场次（含清理未完成项）。失效后尝试清理，只有原连接仍获授权且留在原世界时才发送响应；错误提示不直接显示提供方异常文本。

控制器关闭后拒绝命令和tick；取消定时任务失败仍尝试projection.close，双重失败保留异常并可再次close。清理或状态查询失败保留跟踪，下一tick/stop/事件可重试；卸载世界时仍有追踪项则取消卸载。这些是同步边界检查，不构成原子权限或服务撤销租约，已开始的投影操作仍依赖下述实体清理合同。

## 预算与失败处理

最多4场、每场1–4个Agent、每模型1–16个骨骼，总计128个实体。每Agent预留“骨骼数量+1载体”，首项创建前完成全场准入。scale不超过4，静态骨骼变换的保守半径不超过16格；每次检查完整覆盖范围的区块、世界边界和高度，不为显示加载区块或修改方块。这不是资源包纹理/多边形复杂度或生产性能保证。

载体不碰撞、无重力、不可受伤、不拾取物品；全部显示不持久保存，不生成Interaction、名称牌或血条，关闭自动动画，不启用AI、挂接物和行为注册。稳定Agent UUID映射到临时ModelInstance；新帧会话、模拟世界、尺寸和Agent集合必须一致，tick不倒退，同tick不可改变位置。重复帧不重复创建。所有实体操作限主线程。

创建/移动失败清理整场显示。部分创建异常携带失效实例的清理句柄；清理尝试全部对象，仅保留失败项，成功才释放整场额度。未完成清理阻止新场次，tick/stop/close可重试。提供方违反契约，抛出不带句柄的创建异常时不能证明没有副作用，保留预算并阻止新创建直到重启，不报告清理成功。VM崩溃、进程终止与永久失败不承诺内存恢复。

2026-11-28补强：每场固定API根对象、模型注册表、实例管理器、模型对象及元数据/半径；获取服务及每次创建、有效性读取和移动回调后重新核对，发现变化时停止后续实体操作，拒绝发布新帧成功。先保留创建返回的句柄，再检查回调后状态；清理只调用原管理器，失败项和预算保留。若主线程条件失效，暂停实体清理，直到主线程的tick/stop/close重试；成功清理前保留旧tick。能力验证与创建/更新共用重入保护。

这些检查是有界观察，不是原子插件生命周期、区块或世界租约，不能检测两次观察之间发生后又恢复的变化。已发生的创建/移动依赖原句柄执行尽力清理，不提供事务回滚；没有句柄的未知创建副作用和永久清理失败仍按原规则保留预算。

## 固定依赖

基于 [helsteraMobs 92982925](https://github.com/addxiaoyi/helsteraMobs/tree/9298292538dc9d7c5ee800ff7e03f4c10e34ba97) 加 `scripts/patches/helstera-owned-visuals.patch`，MIT许可随补丁保留。这是StarGenesis维护的依赖补丁，未声称上游main已合并。

补丁把实例发布推迟到渲染成功后，从spawn初始化回调开始记录归属；失败实例退出活动列表，失败清理保留句柄。移除直接使用拥有的实体对象，涵盖UUID查询失效的卸载对象，不移除调用方绑定的基础实体。创建回调重入清理时延后到World.spawn返回/抛错后回滚。另修复展示载体移动、同步传送拒绝，并增加关闭自动动画选项。

新API `supportsOwnedVisualCleanup()` 默认false。旧提供方没有方法时仅保留只读目录，不注册投影。版本/API/能力检查不是JAR密码学认证；替代构建须重新验证。绑定实体属性、动画事件、其他上游功能、行为注销、资源包和其他Paper版本不在保证内。

```text
python scripts/prepare_helstera_api.py --verify-runtime
./mvnw -B -ntp -Phelstera-bridge verify
```

准备脚本验证固定Git blob与补丁SHA-256，在全新目录应用补丁，实际编译API，并以commit+补丁hash作为本地Maven版本。`--verify-runtime` 测试API224、core47、runtime45、renderer14，共330项；不替换服务器插件。

完整提供方从相同提交的干净checkout执行 `git apply <absolute-path-to-patch>` 后运行Maven `clean package`。本机完整package使用 `-Dmaven.test.skip=true`，四个相关模块另行测试；没有整套上游测试/SpotBugs通过声明。Java21编译大型插件使用 `-Xss1m`，首轮256KiB栈失败日志保留。

必须使用clean构建：本轮发现增量package虽返回成功，最终JAR仍带旧renderer。`scripts/verify_helstera_provider.py`将实际打包的161个相关类与四个模块编译输出逐字节比较，并检查重入清理标记；三个被上游exp4j重定位改写的NumericExpression类单独记录编译/打包hash，不能称为字节一致。最终服务器测试使用通过核对的提供方，旧工件的历史结果不作为最终补丁验收。

## 证据

单测覆盖生成/传送异常、清理重试、重入关闭、模型替换、预算/坐标/线程与快照身份。实际上游回归先复现12项失败；日志、源码和工件hash见 `evidence/p10/lab-projection/summary.json`。

`server_helstera_catalog_smoke.py --probe projection` 用实际Paper、解析器、manager和renderer，以合成不可变帧检查实体；`--probe lab-projection` 进一步使用真实worker与固定离线客户端命令。它们不能证明资源包外观、动画、真人体验、长期负载、热重载或Folia第三方兼容。旧只读证据保留于 `HELSTERA_MODEL_CATALOG.md`。

2026-11-28 Helstera 投影生命周期补强：会话固定API根、注册表、实例管理器及模型身份，创建/移动每个实体前后重验；回调中的替换、停用、关闭和模型变化会拒绝结果，并使用原管理器清理已取得的句柄。验证加入重入保护；线程失效或清理失败时保留句柄、旧tick和预算，回到主线程后重试。旧实现复现7项失败；新增15项回归后，JDK 21/25各独立编译八模块并通过152项相关测试/14类，保留原137项具体用例。其中三个可选桥接全部96项通过；默认365份输入与1,272项/124类证据逐字节相同，合并覆盖每个JDK的1,368项/128类，具体用例跨JDK一致，失败/错误/跳过均0。395份输入、编译输出、29份原始XML和依赖哈希见 [本次证据](evidence/p10/projection-lifecycle/summary.json)。这是同源分批单元覆盖，未重新执行整次Maven verify/打包、候选构建、上游重建或实际Paper实体/验收。

2026-11-28 投影命令与调度生命周期补强：预览固定原玩家连接、世界和实验室快照服务注册，快照读取及投影调用前后重验；权限撤销、断线、同UUID重连或服务替换会停止旧预览，失效响应不发送。关闭先拒绝新命令/tick，取消任务失败仍尝试实体清理；清理或status失败保留追踪，世界卸载在清理不确定时取消。新增21项控制器回归，JDK 21/25各独立编译八模块并通过173项相关测试/15类，保留原152项用例。旧业务逻辑加入仅用于注入的构造器/字段类型/方法可见性调整后先复现7项失败，原源码和该补丁均保留，不称为未经修改的HEAD。三个可选桥接全部117项通过；默认365份输入与1,272项/124类证据逐字节相同，合并覆盖每个JDK的1,389项/129类，失败/错误/跳过均0。初次JDK 25及同源重试在格式化过时构造器警告时失败，保留56项/10类部分结果；独立javac编译通过并报removal警告后，测试改用当前三参数退出事件构造器。再新增1项读取前权限回归先复现失败、补检查后通过；最终两种JDK重新编译验证。396份输入、编译输出、67份原始XML和依赖哈希见 [本次证据](evidence/p10/projection-controller/summary.json)。这是同源分批单元覆盖，未重新执行整次Maven verify/打包、候选、实际调度/实体或真人验收。

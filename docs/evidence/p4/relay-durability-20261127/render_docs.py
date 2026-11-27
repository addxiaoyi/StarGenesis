"""Update the current candidate summary only after the completed archive passes review."""
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
manifest = json.loads((ROOT / 'docs/evidence/p4/relay-durability-20261127.json').read_text())
negative = json.loads((ROOT / 'docs/evidence/p4/relay-durability-20261127/negative-review.json').read_text())
assert negative['passed'] and manifest['proxy_checks'] == 390
count = len(manifest['files'])
pids = len(manifest['cleanup']['recorded_pids'])
java21 = manifest['builds']['21']['plugin_sha256']
java25 = manifest['builds']['25']['plugin_sha256']
sdk21 = manifest['builds']['21']['sdk_sha256']

path = ROOT / 'docs/PHASE_STATUS.md'
text = path.read_text()
start = text.index('当前生产源码为 **`9af3dd3`**')
end = text.index('| `f1fc750` 及相关工具证据 |')
text = text[:start] + f'''当前生产源码为 **`f17a7f4`**：P4/P6/P8 三类源端发件箱补齐 POSIX 父目录、创建/删除后的目录刷盘，以及读取和幂等重试前的恢复刷盘。提交前错误可重试；重命名/删除结果不确定时暂停该类型发件箱直到重启，反馈“结果待确认”。新派发停止，已进入载体队列或传输中的包仍可能完成。继承此前个人存储保护，但不扩大共享生态、工厂账本/回执/WAL 或竞技房间存储的持久化保证。

| 构件 | SHA-256 |
|---|---|
| Java 21 插件 | `{java21}` |
| Java 25 插件 | `{java25}` |
| Java 21 扩展 SDK | `{sdk21}` |

两套 JDK 各 **923** 项 Maven、**135** 项 Node/签名/组织 mTLS 检查通过，Python 工具 **32** 项通过。新增 **42** 项回归；打包生产类在两套 JDK 各通过 **30** 个真实 Linux syscall 场景，独立核对共 **96** 份落盘记录及 **60** 次重启目录刷盘。原生探针使用有界夹具字节；单元测试另覆盖操作实际完成后才抛异常。

新 Java 21 构件在真实 Paper/Folia、Velocity 和 mTLS etcd 上通过六组代理回归：协议每端 **77** 项、工厂每端 **77** 项、竞技集群每端 **41** 项，共 **390** 项。独立解码 **260** 份快照和 **56** 个签名包，复核身份、期限、HMAC、守恒与竞技状态哈希；两端最终工厂状态和集群快照语义相同。

[{count} 文件证据归档](evidence/p4/relay-durability-20261127.json)包含构建日志、syscall 轨迹、存档、源码及便携审计；{pids} 个记录 PID 均已退出。归档迁移后在 cwd `/` 通过审计，三种重算文件哈希后的篡改副本被拒绝。首轮 Java 21 原生探针误将 JVM 自身性能文件清理计入 outbox 改写，限定到 outbox 路径后接续；已通过七个场景未重跑，未完成尝试及旧脚本保留。首轮 Paper 集群在固定 1.2 秒观测处失败；已保留 13 项检查及日志，夹具改为六秒内等待真实重试后完成新批次，生产 JAR 不变。

游戏内不确定 fsync 故障提示尚未直接注入验证；上述实服覆盖既有路径、权限、目标写入及进程崩溃恢复场景。机器断电、非 POSIX 目录保证、此构件的性能/Java 25 实服及完整生态/结算/SDK 服务矩阵仍开放。真实结算保持关闭。

此前 **`9af3dd3`** 的[个人状态证据](evidence/player-state/durability-20261127.json)另含双 JDK 各 881 Maven、8 syscall 场景，Paper/Folia 八类个人迁移与恢复各 59 项；独立解码 50 份检查点、比较每端 12 个旧 PDC 字段和两端 22 对记录。242 文件、62 个退出 PID 及原构建协调器路径修正保留，该批勿重启，也不将其全套实服结论自动转授后来构件。更早结果如下：

''' + text[end:]
text = text.replace('新构件的个人状态同步刷盘开销不在此负载和构件范围内。',
                    '后来个人状态及源端发件箱的同步目录刷盘开销不在此负载和构件范围内。')
text = text.replace('HMAC、持久 outbox/去重、发送/传输/收件准入、恢复',
                    'HMAC、持久 outbox/去重、POSIX 目录刷盘及不确定提交保护、发送/传输/收件准入')
text = text.replace('唯一账本、peer 命令、WAL 恢复', '唯一账本、peer 命令、源发件箱目录持久化、WAL 恢复')
text = text.replace('固定发布版本、peer 命令、etcd 复制与接管、120 轮耐久',
                    '固定发布版本、peer 命令、源发件箱目录持久化、etcd 复制与接管、120 轮耐久')
text = text.replace('新构件双 JDK 构建与存储故障验证', '新构件双 JDK 构建、存储故障与完整代理矩阵')
path.write_text(text)

path = ROOT / 'docs/COMPATIBILITY_MATRIX.md'
text = path.read_text()
old, = [line for line in text.splitlines() if line.startswith('| StarGenesis |')]
new = '| StarGenesis | Java 21/25、固定 Paper API 1.21.11 时间戳构件，生产源码 `f17a7f4` | P1–P10 模拟/设计/通信/扩展契约；个人状态及 P4/P6/P8 源发件箱的 POSIX 目录刷盘和不确定提交保护；P9 生产 adapter 尚缺 | 自身模拟、设计及显式启用的 peer/集群/SDK；真实结算关闭 | 双 JDK 各 923 Maven、135 Node/签名、30 syscall 场景；Java 21 Paper/Folia 协议各 77、工厂各 77、竞技集群各 41 项，共 390。当前构件无性能或 Java 25 实服结论。见 [阶段状态](PHASE_STATUS.md) 与 [发件箱证据](evidence/p4/relay-durability-20261127.json) |'
path.write_text(text.replace(old, new))

path = ROOT / 'docs/DEVELOPMENT_HANDOFF.md'
text = path.read_text()
start = text.index('生产源码 **`9af3dd3`**')
end = text.index('## 构件与本机环境')
text = text[:start] + f'''生产源码 **`f17a7f4`** 为 P4 协议、P6 工厂和 P8 竞技源端发件箱补充 POSIX 目录持久化。首次创建按父目录先落盘、再创建子目录的顺序处理；读取/列举/相同 ID 重试也先刷写目录。临时包刷盘、原子重命名、最终 outbox 目录刷盘全部完成才报告排队成功；确认/过期/本机接管后的删除同样完成目录刷盘。

提交前故障可重试；明确不支持原子移动时不降级。重命名/删除不确定或变更后的目录刷盘失败时，该类型发件箱暂停所有后续存储访问和新派发，直至管理员修复并重启。已排队/传输中的包仍可能完成，玩家须先核对原请求状态。成功通知与持久化异常捕获分开，避免通知故障误报“未排队”。格式、容量、身份/期限、SDK 及真实结算开关不变。完整步骤见 [协议存储](PROTOCOL_ENGINE.md#投递)。

本轮全部自有测试已结束：

- Java 21/25 各 **923** Maven、**135** Node/签名/mTLS，Python **32**；新增 **42** 项 Java 回归，发件箱定向 **92** 项。
- 每 JDK **30** 个真实 Linux syscall 场景，涵盖三个打包生产 outbox；独立复核共 **96** 份固定原始记录和 **60** 次重启刷盘。单元测试另覆盖 rename/delete 已生效后抛异常。
- Java 21 Paper/Folia 的协议每端 **77**、工厂每端 **77**、竞技集群每端 **41**，六组共 **390** 项。真实双后端、Velocity、三成员 mTLS etcd 和离线客户端。
- 独立核对 **260** 快照和 **56** 原包的身份/期限/HMAC、工厂守恒与竞技状态哈希，两端最终工厂状态及集群快照语义相同。
- [{count} 文件归档](evidence/p4/relay-durability-20261127.json)迁移路径、cwd `/` 审计通过；虚增计数、删除最终刷盘、替换成另一条有效包三种重算哈希后的副本被拒绝；{pids} 个记录 PID 已退出。

Java 21 syscall 首轮完成七个场景后，审计把 JVM 清理 `/tmp/hsperfdata` 误当作发件箱改写。已限定目标路径，从未完成场景接续；旧脚本、初次结果、未完成尝试均保留，通过场景未重跑。双 JDK 全仓构建均一次通过。Paper 集群首次运行因固定 1.2 秒观测窗口未看到新重试而退出（已过 13 项），测试夹具 `61431aa` 改为六秒内等待实际重试，并在每次轮询确认额度、原包和房间不变；失败日志保留，四组已通过协议/工厂不重跑。

工作目录 `.work/relay-outbox-durability-20261127`；构建 `37365`、原生探针 `73386`（夹具审计错误后退出）/`61881`（接续）/`2793`、初次代理队列 `22843`（Paper 集群观测失败后退出）及接续 `51811`、只读进程观察 `36425`/`20173` 均已结束。不要重新运行这些批次或 `archive_completed.py`。只读入口：

```sh
python3 -B docs/evidence/p4/relay-durability-20261127/portable_audit.py \\
  docs/evidence/p4/relay-durability-20261127.json
```

此批不包含 Minecraft 内直接注入不确定 fsync、真实机器断电、非 POSIX 目录保证、当前构件性能或 Java 25 实服。共享生态、工厂账本/名册/回执/WAL、竞技房间及发布目录等存储仍须按各自说明处理，不得把源端发件箱的保证扩展过去。

''' + text[end:]
text = text.replace('.work/player-state-durability-20261127/java21/plugin.jar', '.work/relay-outbox-durability-20261127/java21/plugin.jar')
text = text.replace('.work/player-state-durability-20261127/java25/plugin.jar', '.work/relay-outbox-durability-20261127/java25/plugin.jar')
text = text.replace('.work/player-state-durability-20261127/java21/sdk.jar', '.work/relay-outbox-durability-20261127/java21/sdk.jar')
text = text.replace('e57a7a8bc70317a180ccb5976975a24d7b3b668e2f7fdd5ac44e669c28314b0e', java21)
text = text.replace('a65ff49cbc58b4363ea1be1fdd4c05669f22719fcab3ef7783469c1d5f3fa6f8', java25)
text = text.replace('两套新 JAR 都有 395 个生产类；相对各自旧构件增加两个个人存储内部类型，11 个已有类变化，其他生产类字节相同。',
    '两套新 JAR 都有 397 个生产类；相对各自 `9af3dd3` 构件增加两个 outbox 内部类型，13 个已有类变化，其他生产类字节相同。')
text = text.replace('## 前一构件的已完成证据\n\n', '''## 前一构件的已完成证据

`9af3dd3` 的[个人状态目录持久化](evidence/player-state/durability-20261127.json)已完成双 JDK 各 881 Maven、135 Node、8 syscall 和 Paper/Folia 八域恢复各 59 项；242 文件、50 份独立解码存档、两端 22 对相同记录和 62 个已退出 PID。旧 JAR 在 `.work/player-state-durability-20261127/java21/plugin.jar` 与 `java25/plugin.jar`，该批不重跑。此次没有重做它的整套个人迁移场景。

''')
text = text.replace('不能与新构件 881 项混记', '不能与后来 881/923 项混记')
text = text.replace('不包含此次新增个人目录刷盘的性能', '不包含后来个人状态和发件箱目录刷盘的性能')
text = text.replace('新个人存储仍是玩家线程同步 IO；新增目录刷盘的负载延迟尚未评估。',
                    '个人存储及源端 outbox 仍在各自拥有线程同步 IO；新增目录刷盘在读写、重试和清理中的延迟尚未评估。')
text = text.replace('其他共享状态和源端 outbox 尚未统一补齐目录刷盘。后续调整必须同时设计已替换后出错的提交/重试语义，以及新建父目录的持久化；不能简单在 rename 后抛错让旧缓存覆盖新记录。',
    '源端 outbox 已完成本轮加固；共享生态、工厂账本/名册/回执/WAL、竞技房间和发布目录等尚未统一补齐。工厂需联合考虑事务准备、账本提交、DONE 回执及 WAL 删除的刷盘顺序和跨实例暂停；不能简单在 rename 后抛错，让旧缓存覆盖已可见的新记录。先为一个存储族设计恢复边界，再做故障回归。')
text = text.replace('Linux syscall 故障验证命令见 [个人存储](PLAYER_STATE_STORAGE.md)。',
                    'Linux syscall 故障验证命令见 [个人存储](PLAYER_STATE_STORAGE.md)及[发件箱存储](PROTOCOL_ENGINE.md#投递)。')
path.write_text(text)

for name in ['PROTOCOL_ENGINE.md', 'FACTORY_ENGINE.md', 'ARENA_RULESETS.md', 'ARENA_CLUSTER.md']:
    path = ROOT / 'docs' / name
    text = path.read_text()
    text += '\n2026-11-27 发件箱持久化构件 `f17a7f4` 的双 JDK 构建、原生 syscall 故障及六组 Java 21 代理回归均已完成；原始证据、独立解码和限制见 [relay-durability-20261127.json](evidence/p4/relay-durability-20261127.json)。\n'
    path.write_text(text)
print(json.dumps({'docs_updated': True, 'evidence_files': count, 'recorded_pids_exited': pids}))

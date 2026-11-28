# 从签名包创建私有蓝图

已安装的签名蓝图可以显式复制到当前玩家的蓝图编辑库：

```text
/genesis design install starter_pack
/genesis design result <install-receipt>
/genesis design inspect publisher:starter
/genesis design clone-blueprint publisher:starter player:my-blueprint
/genesis design result <clone-receipt>
/genesis blueprint open player:my-blueprint
```

安装和克隆各自返回结果编号，先确认安装完成再提交克隆。克隆成功只保存新蓝图；打开编辑器仍使用现有 `blueprint open`，已有工作区和未保存修改继续由编辑器管理。克隆不占用编辑会话，也不会自动关闭或替换当前工作区。

## 权限和许可

命令只允许玩家，要求同时持有 `stargenesis.import` 和 `stargenesis.blueprint`。提交及后台任务进入存储前均检查两项权限，后台复核在玩家所属区域线程执行，同时核对在线状态、原连接和服务器实例。结果归属于导入命令，仍要求当前 `stargenesis.import`；即使之后失去蓝图编辑权限，玩家也能在原连接领取先前操作的结果。

只有玩家自己私有导入库中的 `BLUEPRINT` 可作为来源。每次克隆重新验证保存的 envelope、manifest、设计路径、签名和当前 publisher 信任状态，再执行签名文档的许可：

| 来源许可 | 克隆规则 |
| --- | --- |
| 原作者本人 | 可复制自己的私有蓝图 |
| 其他玩家，公开可读 | 还须 `allowClone=true` |
| 其他玩家，非公开可读 | 须列入 `editors`，且 `allowClone=true` |

持有包、导入权限、受信签名或编辑者身份本身均不足以替其他作者授予克隆许可。程序、竞技规则和其他设计类型不能通过此入口转换；签名不授予世界修改、资产交付或竞技规则发布权。

## 持久化和来源

目标必须使用与来源不同的新设计 ID，作者为当前玩家、版本为 `1.0.0`，初始权限为私有、不可克隆、无共享编辑者。组件、连接和原依赖的 ID/版本/哈希声明原样保留；不读取或下载依赖、不替换依赖 pin、不解析或激活任何依赖。

`metadata.source` 记录 `signed-clone:<publisher-key-id>:<original-author>:<original-id>@<original-version>#<original-hash>`。该字段是编辑副本的来源说明；原签名保留在个人导入库，不冒充新副本的签名。副本经普通蓝图库验证并重新生成完整性哈希，此后使用原有编辑、保存和分享规则。

读取签名来源时持有 `imports/.documents.lock`，获取不可变快照后释放，再进入 `blueprints/.documents.lock`。不会跨目录嵌套文档锁。目的库在锁内检查目标不存在、每玩家64项额度并原子写入，因此两个导入请求或普通编辑器创建同一目标时最多一个成功。不会覆盖既有蓝图，即使其内容恰好相同；原导入包保持不变。

## 重试和观察边界

克隆复用导入 worker 的32项总量、每玩家UUID 8项、30秒排队期限、5秒权限等待及完成后60秒结果保留规则。重复 `result` 返回原结果，不重新读盘或克隆；完整线程、关闭和结果隐私规则见 [签名设计命令后台执行](DESIGN_COMMAND_WORKER.md)。

提交前失败且目标尚不存在时，可重试原克隆命令。原子写入后发生错误或响应丢失时，先领取结果或用 `blueprint list/open` 检查目标；重复克隆会因目标已经存在而拒绝，不重写原文件。没有结果编号或出现“未确认完成”不能证明写入失败。

权限及 publisher 信任检查都是观察时的快照，未提供横跨信任库、导入库、目的库和玩家权限系统的原子撤销租约。已经进入存储或取得有效来源快照的请求，可能在随后撤权、撤销公钥或关闭期间完成。已完成副本是独立蓝图，不因未来撤销公钥自动删除或禁用；后续新克隆仍重验当前信任。来源说明不构成不可篡改审计账本，蓝图作者仍受原编辑规则约束。

本入口只交付声明式蓝图到玩家私有编辑库。临时密钥、真实临时文件和严格线程代理的单元测试不能代替运营信任根、Paper/Folia实服、外部资产交付或真人验收。

2026-11-28新增31项单元测试，Windows Java21/25各独立编译五个默认模块并通过257项相关测试、22个测试类，失败/错误/跳过均为0。原226项相关测试身份保留；350份构建输入、44份原始XML、每次运行68份依赖JAR哈希和原始日志见 [开发证据](evidence/p10/signed-blueprint-entry/summary.json)。本批没有运行当前完整默认或可选模块测试套件，也没有构建候选包或执行实服验收。

/** Upgrade real legacy PDC, deny writes, kill the owned JVM, and recover against stale playerdata. */
import assert from 'node:assert/strict'
import { spawn, spawnSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { appendFileSync, chmodSync, copyFileSync, cpSync, existsSync, mkdirSync,
  readFileSync, readdirSync, statSync, writeFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import net from 'node:net'
import { dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { parseArgs } from 'node:util'
import { captureBenchmarkServerIo, cleanupBenchmarkResources, monitorBenchmarkBot,
  waitForBenchmarkBot, writeBenchmarkResult } from './server_benchmark.mjs'
import { inventoryItemText, offlinePlayerUuid } from './protocol_proxy_smoke_helpers.mjs'

const { values: args } = parseArgs({ options: {
  kind: { type: 'string' }, java: { type: 'string', default: 'java' },
  'server-jar': { type: 'string' }, 'plugin-jar': { type: 'string' }, 'legacy-plugin-jar': { type: 'string' },
  'runtime-directory': { type: 'string' }, directory: { type: 'string' },
  result: { type: 'string' }, eula: { type: 'string' },
  'client-module-directory': { type: 'string', default: '.work/arena-e2e' }, help: { type: 'boolean' }
} })
if (args.help) {
  console.log('node scripts/player_state_recovery_smoke.mjs --kind paper|folia --java JAVA '
    + '--server-jar JAR --plugin-jar JAR --legacy-plugin-jar OLD_JAR --runtime-directory BOOTSTRAPPED_DIR '
    + '--directory EMPTY_DIR --result JSON --eula ACCEPTED_FILE [--client-module-directory DIR]')
  process.exit(0)
}
for (const name of ['kind', 'server-jar', 'plugin-jar', 'legacy-plugin-jar', 'runtime-directory', 'directory', 'result', 'eula'])
  assert.ok(args[name], `Missing --${name}`)
assert.ok(['paper', 'folia'].includes(args.kind))
assert.ok(process.platform !== 'win32' && process.getuid?.() !== 0, 'Write faults require a non-root POSIX user')
assert.match(readFileSync(resolve(args.eula), 'utf8'), /^eula=true\s*$/m, 'Supply an accepted eula.txt')
const directory = resolve(args.directory)
assert.ok(!existsSync(directory) || readdirSync(directory).length === 0, 'Use an empty test directory')
const runtime = resolve(args['runtime-directory'])
const pluginJar = resolve(args['plugin-jar'])
const legacyJar = resolve(args['legacy-plugin-jar'])
const serverJar = resolve(args['server-jar'])
const java = /[/\\]/.test(args.java) ? resolve(args.java) : args.java
const data = join(directory, 'plugins', 'StarGenesis')
const installedJar = join(directory, 'plugins', 'StarGenesis.jar')
const resultPath = resolve(args.result)
const serverLog = join(directory, 'server.log')
const commandLog = join(directory, 'commands.log')
const require = createRequire(join(resolve(args['client-module-directory']), 'package.json'))
const { createBot } = require('mineflayer')
const nbt = require('prismarine-nbt')
const sha = bytes => createHash('sha256').update(bytes).digest('hex')
const fileHash = path => sha(readFileSync(path))
const names = ['SgStateOwner', 'SgStatePeer']
const owners = names.map(offlinePlayerUuid)
const domains = {
  laboratory: ['laboratory-checkpoint-v1'], blueprint: ['blueprint-editor-checkpoint-v1', 'blueprint-saved-v1'],
  assembly: ['blueprint-assembly-checkpoint-v1'], program: ['program-editor-checkpoint-v1', 'program-saved-v1'],
  'protocol-chips': ['protocol-chips-v1'], 'protocol-inbox': ['protocol-inbox-v1'],
  ecology: ['ecosystem-checkpoint-v4'], arena: ['arena-editor-checkpoint-v1', 'arena-ruleset-saved-v1']
}
const menus = {
  laboratory: ['lab', '创世实验室'], blueprint: ['blueprint', '星舰蓝图编辑器'],
  assembly: ['assemble', '蓝图虚拟装配台'], program: ['program', '行为图编辑器'],
  'protocol-chips': ['protocol', '协议芯片'], 'protocol-inbox': ['protocol inbox', '协议收件箱'],
  ecology: ['ecosystem', '封闭生态实验室'], arena: ['arena', '竞技规则集编辑器']
}
const version = spawnSync(java, ['-version'], { encoding: 'utf8' })
assert.equal(version.status, 0)
const checks = {}
const result = {
  phase: 'P1-P5/P7 player checkpoint migration and process-crash recovery', kind: args.kind,
  lifecycle: 'running', passed: false, started_at: new Date().toISOString(), checks, lifecycles: [],
  plugin_sha256: fileHash(pluginJar), legacy_plugin_sha256: fileHash(legacyJar), server_sha256: fileHash(serverJar),
  script_sha256: fileHash(fileURLToPath(import.meta.url)), java: `${version.stdout}${version.stderr}`.trim(),
  owners, state: {}, views: {}, checkpoints: {},
  scope: 'Two offline Minecraft clients on a shared local host. Legacy plugin creates genuine PDC; '
    + 'current plugin imports it. POSIX directory write faults precede retries. Only the owned test JVM '
    + 'is killed, with clients online; old playerdata is then restored before restart. '
    + 'No human, power-loss, isolated-performance or real-settlement acceptance.'
}
let server, monitor, port, output = '', bots = [], closing = false, asynchronousFailure
const permissions = new Map()
const fail = error => { asynchronousFailure ??= error }
const sleep = ms => new Promise(resolvePromise => setTimeout(resolvePromise, ms))
const statePath = (domain, index = 0) => join(data, 'player-state', owners[index], `${domain}.state`)
const stateHash = (domain, index = 0) => fileHash(statePath(domain, index))
const textAt = (bot, slot) => inventoryItemText(bot.currentWindow?.slots[slot])
const view = bot => bot.currentWindow.slots.slice(0, bot.currentWindow.inventoryStart)
  .map(item => inventoryItemText(item).replace(/能力 \[([^\]]*)\]/g, (_, names) =>
    `能力 [${names.split(', ').sort().join(', ')}]`))
function capture(stage, domain, index = 0) {
  const bytes = readFileSync(statePath(domain, index)), name = `${stage}-${index}-${domain}.state`
  writeFileSync(join(directory, 'checkpoints', name), bytes)
  result.checkpoints[name] = { owner: owners[index], domain, sha256: sha(bytes) }
}
function compareMigratedView(domain, before, after, fields) {
  const expected = [...before]
  // These explicitly verified UI additions do not change the migrated field bytes.
  if (domain === 'blueprint') expected[48] = expected[48].replace('再次点击切换模式', '左键切换模式；右键打开组件与视图')
  if (domain === 'program') {
    const nodeCount = JSON.parse(fields['program-saved-v1'].toString('utf8')).nodes.length
    assert.equal(nodeCount, 2, 'Legacy fixture has its original two-node starter')
    for (let slot = 0; slot < 42; slot++) expected[slot] = expected[slot]
      .replace(`当前节点 ${nodeCount}/42`, `当前节点 ${nodeCount}/256`)
      .replace('点击作为类型化输入', '左键作为类型化输入；右键编辑此节点')
    for (const [slot, title, material] of [[42, '上一页', 'Arrow'], [43, '行为图节点', 'Book'], [44, '下一页', 'Arrow']]) {
      assert.equal(before[slot], 'Gray Stained Glass Pane')
      expected[slot] = `${title}\n${material}\n节点页 1/1当前节点 ${nodeCount}/256翻页保留当前操作与输入选择`
    }
  }
  if (domain === 'arena') {
    expected[2] = expected[2].replace('启用并通过审核后，此版本可用于公开房间',
      '启用并通过审核后，此版本可用于公开房间后续关闭不撤回历史版本的公开许可')
    expected[5] = expected[5].replace('允许有读取权限的玩家复制此版本',
      '同时开启公开读取并通过审核后，此版本可复制后续关闭不撤回历史版本的复制许可')
  }
  assert.deepEqual(after, expected, `${domain} migration UI, with only documented navigation/sharing additions`)
}
function check(name, value = true) {
  checks[name] = Boolean(value)
  writeBenchmarkResult(resultPath, result)
  assert.ok(value, name)
}
async function until(predicate, label, timeout = 20_000) {
  const deadline = Date.now() + timeout
  while (!predicate()) {
    if (asynchronousFailure) throw asynchronousFailure
    if (server && (server.exitCode !== null || server.signalCode !== null))
      throw new Error(`Server exited waiting for ${label}: ${server.exitCode}/${server.signalCode}`)
    if (Date.now() > deadline) throw new Error(`Timed out: ${label}; chats=${JSON.stringify(bots.map(bot => bot.messages.slice(-6)))}`)
    await sleep(40)
  }
  if (asynchronousFailure) throw asynchronousFailure
}
async function consoleCommand(command, expected) {
  const start = output.length
  appendFileSync(commandLog, `CONSOLE > ${command}\n`)
  server.stdin.write(`${command}\n`)
  await until(() => output.slice(start).includes(expected), expected)
}
async function command(bot, commandText, expected) {
  await sleep(1100)
  const start = bot.messages.length
  bot.chat(`/genesis ${commandText}`)
  await until(() => bot.messages.slice(start).some(message => message.includes(expected)), expected)
}
async function open(bot, domain, reset = false) {
  if (bot.currentWindow) bot.closeWindow(bot.currentWindow)
  await sleep(1100)
  const before = bot.windows
  bot.chat(`/genesis ${menus[domain][0]}${reset ? ' reset' : ''}`)
  await until(() => bot.windows > before && bot.currentWindow?.slots.some(item => item != null), `${domain} menu`)
  // Packet handlers update slots synchronously; one event-loop turn lets all listeners finish.
  await sleep(50)
  assert.ok(JSON.stringify(bot.currentWindow.title).includes(menus[domain][1]), `${domain} title: ${bot.currentWindow.title}`)
}
async function click(bot, slot, expected) {
  const packets = bot.contents
  const start = bot.messages.length
  appendFileSync(commandLog, `${bot.username} > slot ${slot}\n`)
  await bot.clickWindow(slot, 0, 0)
  await until(() => expected ? bot.messages.slice(start).some(message => message.includes(expected))
    : bot.contents > packets, expected ?? `slot ${slot} refresh`)
  await sleep(80)
}
function denyWrites() {
  const path = dirname(statePath('laboratory'))
  permissions.set(path, statSync(path).mode & 0o777)
  chmodSync(path, 0o555)
  assert.throws(() => writeFileSync(join(path, 'write-probe.tmp'), ''), { code: 'EACCES' })
}
function restoreWrites() {
  for (const [path, mode] of permissions) chmodSync(path, mode)
  permissions.clear()
}
async function failedWrite(bot, domain, slot, failureText, successText) {
  const before = stateHash(domain)
  const start = bot.messages.length
  denyWrites()
  try { await click(bot, slot, failureText) } finally { restoreWrites() }
  check(`${domain}_${slot}_write_fault_preserves_record`, stateHash(domain) === before)
  if (successText) check(`${domain}_${slot}_no_false_success`, !bot.messages.slice(start).some(message => message.includes(successText)))
}
function decodeRecord(domain, index = 0) {
  const encoded = readFileSync(statePath(domain, index))
  const payload = encoded.subarray(0, -32)
  assert.equal(sha(payload), encoded.subarray(-32).toString('hex'))
  let offset = 0
  const take = count => { assert.ok(offset + count <= payload.length); const value = payload.subarray(offset, offset + count); offset += count; return value }
  const int = () => take(4).readUInt32BE()
  const utf = () => take(take(2).readUInt16BE()).toString('utf8') // Names are restricted to ASCII.
  assert.equal(int(), 0x53475053)
  assert.equal(int(), 1)
  assert.equal(take(16).toString('hex'), owners[index].replaceAll('-', ''))
  assert.equal(utf(), domain)
  const fields = {}
  const count = int()
  assert.ok(count <= 8)
  for (let i = 0; i < count; i++) {
    const key = utf()
    assert.ok(!(key in fields))
    fields[key] = take(int())
  }
  assert.equal(offset, payload.length)
  return fields
}
async function startServer(legacy = false) {
  copyFileSync(legacy ? legacyJar : pluginJar, installedJar)
  output = ''; bots = []; closing = false
  const run = { legacy, pid: null, ready: false, exit_code: null, signal: null }
  result.lifecycles.push(run)
  appendFileSync(serverLog, `\n--- start ${result.lifecycles.length} legacy=${legacy} ---\n`)
  server = spawn(java, ['-Xms128M', '-Xmx512M', '-XX:ActiveProcessorCount=4', '-jar', serverJar, '--nogui'],
    { cwd: directory, stdio: ['pipe', 'pipe', 'pipe'] })
  run.pid = server.pid
  server.on('error', fail)
  server.on('exit', (code, signal) => { run.exit_code = code; run.signal = signal })
  monitor = captureBenchmarkServerIo(server, chunk => {
    const text = chunk.toString('utf8').replace(/\u001b\[[0-?]*[ -/]*[@-~]/g, '')
    output += text; appendFileSync(serverLog, text)
  }, fail)
  await until(() => output.includes('Done ('), 'startup', 180_000)
  const identity = output.match(/This server is running (Paper|Folia) version (\S+)/)
  assert.equal(identity?.[1].toLowerCase(), args.kind)
  result.server_version = identity[2]
  assert.ok(output.includes('StarGenesis ready | phases='))
  assert.ok(output.includes('real-settlement=disabled'))
  run.ready = true
  for (const [index, name] of names.entries()) {
    const bot = createBot({ host: '127.0.0.1', port, username: name, auth: 'offline', version: '1.21.11' })
    bots.push(bot); bot.messages = []; bot.windows = 0; bot.contents = 0
    monitorBenchmarkBot(bot, name, { events: [] }, () => closing, fail)
    bot.on('messagestr', message => { bot.messages.push(message); appendFileSync(commandLog, `${name} < ${message}\n`) })
    bot.on('windowOpen', () => bot.windows++)
    bot._client.on('window_items', () => bot.contents++)
    await waitForBenchmarkBot(bot, name)
    assert.equal(bot.player.uuid, owners[index])
    if (legacy) await consoleCommand(`op ${name}`, `Made ${name} a server operator`)
  }
  writeBenchmarkResult(resultPath, result)
}
async function stopServer(kill = false) {
  closing = true
  if (kill && server && monitor && !monitor.isClosed()) {
    check('clients_online_at_process_kill', bots.length === 2 && bots.every(bot => !bot._client.ended))
    server.kill('SIGKILL')
    await Promise.race([monitor.completion, sleep(10_000)])
    assert.ok(monitor.isClosed(), 'Owned server must exit before stale NBT is restored')
    assert.equal(server.signalCode, 'SIGKILL')
    await sleep(250)
  }
  const errors = await cleanupBenchmarkResources(bots, server, monitor)
  if (server && monitor && !monitor.isClosed()) {
    server.kill('SIGKILL')
    await Promise.race([monitor.completion, sleep(5_000)])
  }
  if (server && !kill) assert.equal(server.exitCode, 0)
  assert.deepEqual(errors, [])
  bots = []; server = null; monitor = null
}
async function equip(bot) {
  await open(bot, 'protocol-chips')
  await click(bot, 15, '已解锁公开入门协议芯片')
  await click(bot, 15, '已装备协议芯片')
}
async function deliver(sequence) {
  await sleep(1100)
  const start = bots[0].messages.length
  bots[1].chat(`/genesis protocol send ${names[0]} ${sequence}`)
  await until(() => bots[0].messages.slice(start).some(message => message.includes('收件箱新增 1 条')), 'durable inbox delivery')
}

try {
  mkdirSync(data, { recursive: true })
  mkdirSync(join(directory, 'checkpoints'))
  mkdirSync(join(directory, 'legacy-playerdata'))
  writeBenchmarkResult(resultPath, result)
  copyFileSync(resolve(args.eula), join(directory, 'eula.txt'))
  for (const name of ['cache', 'libraries', 'versions']) cpSync(join(runtime, name), join(directory, name), { recursive: true })
  mkdirSync(join(directory, 'config'))
  copyFileSync(join(runtime, 'config', 'paper-global.yml'), join(directory, 'config', 'paper-global.yml'))
  const socket = net.createServer()
  await new Promise((resolvePromise, reject) => { socket.once('error', reject); socket.listen(0, '127.0.0.1', resolvePromise) })
  port = socket.address().port
  await new Promise(resolvePromise => socket.close(resolvePromise))
  writeFileSync(join(directory, 'server.properties'), [
    'server-ip=127.0.0.1', `server-port=${port}`, 'online-mode=false', 'enable-rcon=false',
    'view-distance=2', 'simulation-distance=2', 'spawn-protection=0', 'max-players=4',
    'level-type=minecraft:flat', 'generate-structures=false', 'max-tick-time=60000',
    'generator-settings={"layers":[{"block":"minecraft:bedrock","height":1}],"biome":"minecraft:plains"}', ''
  ].join('\n'))
  if (args.kind === 'folia') writeFileSync(join(directory, 'config', 'folia-global.yml'), '_version: 1\nthreaded-regions:\n  threads: 2\n')

  await startServer(true)
  let owner = bots[0]
  await open(owner, 'laboratory'); await click(owner, 49, '实验步 1')
  await open(owner, 'blueprint'); await click(owner, 52, '蓝图预览 可保存'); await click(owner, 53, '蓝图已验证并保存')
  await open(owner, 'assembly') // Leave the one-component starter unassembled.
  await open(owner, 'program'); await click(owner, 51, '编译成功'); await click(owner, 52, '行为图已编译验证并保存')
  for (const bot of bots) await equip(bot)
  await deliver('41')
  await open(owner, 'ecology'); await click(owner, 49); assert.ok(textAt(owner, 0).includes('生态步 1'))
  await open(owner, 'arena'); await click(owner, 19, '规则预览 可保存'); await click(owner, 22, '竞技规则集已保存')
  await open(bots[1], 'laboratory')
  const legacyViews = {}
  for (const domain of Object.keys(domains)) { await open(owner, domain); legacyViews[domain] = view(owner) }
  result.views.legacy = legacyViews
  await stopServer()
  check('legacy_plugin_did_not_create_atomic_records', !existsSync(join(data, 'player-state')))
  const playerdata = join(directory, 'world', 'playerdata')
  const legacyPlayerdata = owners.map(id => readFileSync(join(playerdata, `${id}.dat`)))
  owners.forEach((id, index) => writeFileSync(join(directory, 'legacy-playerdata', `${id}.dat`), legacyPlayerdata[index]))
  const legacyNbt = nbt.simplify((await nbt.parse(legacyPlayerdata[0])).parsed).BukkitValues
  for (const [domain, keys] of Object.entries(domains)) {
    for (const key of keys) assert.ok(legacyNbt[`stargenesis:${key}`]?.length > 0, `Genuine legacy PDC ${key}`)
    check(`${domain}_legacy_pdc_created`)
  }
  result.legacy_playerdata_sha256 = legacyPlayerdata.map(sha)

  await startServer()
  owner = bots[0]
  result.views.migrated = {}
  for (const [domain, keys] of Object.entries(domains)) {
    await open(owner, domain)
    result.views.migrated[domain] = view(owner)
    const fields = decodeRecord(domain)
    for (const key of keys) assert.deepEqual(fields[key], Buffer.from(legacyNbt[`stargenesis:${key}`]))
    compareMigratedView(domain, legacyViews[domain], result.views.migrated[domain], fields)
    result.state[domain] = { migrated_sha256: stateHash(domain) }
    capture('migrated', domain)
    check(`${domain}_migration_preserves_all_fields_and_ui`)
  }
  await open(bots[1], 'laboratory')
  const peerLaboratory = stateHash('laboratory', 1)
  capture('migrated', 'laboratory', 1)

  await open(owner, 'laboratory')
  await failedWrite(owner, 'laboratory', 49, '实验室操作未保存', '实验步 2')
  assert.ok(textAt(owner, 52).includes('逻辑 tick 1'))
  await click(owner, 49, '实验步 2')
  await open(owner, 'blueprint'); await click(owner, 22)
  await failedWrite(owner, 'blueprint', 49, '蓝图操作未应用')
  await click(owner, 22); await click(owner, 49); await click(owner, 52, '蓝图预览 可保存')
  await failedWrite(owner, 'blueprint', 53, '蓝图操作未应用', '蓝图已验证并保存')
  await click(owner, 53, '蓝图已验证并保存') // Also proves failed save retained the preview for retry.
  await open(owner, 'assembly', true)
  const nextSlot = owner.currentWindow.slots.findIndex(item => inventoryItemText(item).includes('下一组件 genesis:core'))
  assert.ok(nextSlot >= 0 && nextSlot < 45)
  await failedWrite(owner, 'assembly', nextSlot, '装配步骤未完成', '虚拟装配完成')
  await click(owner, nextSlot, '虚拟装配完成')
  await open(owner, 'program')
  await failedWrite(owner, 'program', 48, '行为图操作未应用')
  await click(owner, 48); await click(owner, 51, '编译成功')
  await failedWrite(owner, 'program', 52, '行为图操作未应用', '行为图已编译验证并保存')
  await click(owner, 52, '行为图已编译验证并保存')
  await open(owner, 'protocol-inbox')
  await failedWrite(owner, 'protocol-inbox', 47, '收件箱操作未保存', '协议收件箱已清空')
  await click(owner, 47, '协议收件箱已清空')
  await deliver('42')
  await open(owner, 'protocol-chips')
  await failedWrite(owner, 'protocol-chips', 15, '协议芯片状态未更改', '已卸下协议芯片')
  await click(owner, 15, '已卸下协议芯片')
  await open(owner, 'ecology')
  await failedWrite(owner, 'ecology', 49, '生态步未保存')
  assert.ok(textAt(owner, 0).includes('生态步 1'))
  await click(owner, 49); assert.ok(textAt(owner, 0).includes('生态步 2'))
  await open(owner, 'arena')
  await failedWrite(owner, 'arena', 15, '竞技规则集操作未应用')
  await click(owner, 15); await click(owner, 19, '规则预览 可保存')
  await failedWrite(owner, 'arena', 22, '竞技规则集操作未应用', '竞技规则集已保存')
  await click(owner, 22, '竞技规则集已保存')

  const finalViews = {}
  for (const domain of Object.keys(domains)) {
    await open(owner, domain); finalViews[domain] = view(owner)
    result.state[domain].committed_sha256 = stateHash(domain)
    capture('committed', domain)
    check(`${domain}_retry_committed_new_state`, result.state[domain].committed_sha256 !== result.state[domain].migrated_sha256)
  }
  result.views.committed = finalViews
  check('other_player_state_unchanged', peerLaboratory === stateHash('laboratory', 1))
  await stopServer(true)
  for (const [index, id] of owners.entries()) writeFileSync(join(playerdata, `${id}.dat`), legacyPlayerdata[index])
  check('stale_legacy_playerdata_restored_before_restart', owners.every((id, index) =>
    fileHash(join(playerdata, `${id}.dat`)) === result.legacy_playerdata_sha256[index]))
  await startServer()
  owner = bots[0]
  result.views.recovered = {}
  for (const domain of Object.keys(domains)) {
    await open(owner, domain)
    result.views.recovered[domain] = view(owner)
    assert.deepEqual(result.views.recovered[domain], finalViews[domain], `${domain} recovered UI`)
    check(`${domain}_recovered_after_sigkill_and_stale_pdc`, stateHash(domain) === result.state[domain].committed_sha256)
    capture('recovered', domain)
  }
  // Storage corruption must block access and preserve the evidence, even with valid stale PDC present.
  owner.closeWindow(owner.currentWindow)
  const labPath = statePath('laboratory')
  const good = readFileSync(labPath)
  const corrupt = Buffer.from(good); corrupt[corrupt.length - 1] ^= 1
  try {
    writeFileSync(labPath, corrupt)
    await command(owner, 'lab', '无法保存或读取玩家状态')
    check('corruption_never_falls_back_to_legacy_pdc', readFileSync(labPath).equals(corrupt) && !owner.currentWindow)
  } finally { writeFileSync(labPath, good) }
  await open(owner, 'laboratory'); assert.deepEqual(view(owner), finalViews.laboratory)
  const peerPath = statePath('laboratory', 1)
  const peerGood = readFileSync(peerPath)
  try {
    writeFileSync(peerPath, good)
    await command(bots[1], 'lab', '无法保存或读取玩家状态')
    check('cross_player_record_rejected', readFileSync(peerPath).equals(good) && stateHash('laboratory') === sha(good))
  } finally { writeFileSync(peerPath, peerGood) }
  await open(bots[1], 'laboratory')
  check('peer_can_reopen_after_record_repair', textAt(bots[1], 52).includes('逻辑 tick 0'))
  await command(owner, 'status', 'player-checkpoints=atomic-files')
  check('real_settlement_disabled', /allow-real-settlement:\s*false/.test(readFileSync(join(data, 'config.yml'), 'utf8')))
  await stopServer()
  check('expected_lifecycles_completed', result.lifecycles.length === 3 && result.lifecycles.every(run => run.ready)
    && result.lifecycles[0].exit_code === 0 && result.lifecycles[1].signal === 'SIGKILL'
    && result.lifecycles[2].exit_code === 0)
  result.passed = Object.values(checks).every(Boolean)
} catch (error) {
  result.error = error.stack ?? String(error)
  process.exitCode = 1
} finally {
  try { restoreWrites() } catch (error) { result.cleanup_error = String(error); result.passed = false; process.exitCode = 1 }
  try { await stopServer() } catch (error) { result.cleanup_error = String(error); result.passed = false; process.exitCode = 1 }
  result.lifecycle = 'completed'; result.completed_at = new Date().toISOString()
  result.server_log_sha256 = existsSync(serverLog) ? fileHash(serverLog) : null
  result.command_log_sha256 = existsSync(commandLog) ? fileHash(commandLog) : null
  writeBenchmarkResult(resultPath, result)
  console.log(JSON.stringify({ passed: result.passed, checks: Object.keys(checks).length, result: resultPath,
    error: result.error, cleanup_error: result.cleanup_error }, null, 2))
}

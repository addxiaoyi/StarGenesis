/** Real private debugger menus, immutable preview, atomic retry and owned-process recovery. */
import assert from 'node:assert/strict'
import { spawn, spawnSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { appendFileSync, chmodSync, copyFileSync, cpSync, existsSync, mkdirSync, readFileSync, readdirSync, statSync, writeFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import net from 'node:net'
import { dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { parseArgs } from 'node:util'
import { captureBenchmarkServerIo, cleanupBenchmarkResources, monitorBenchmarkBot, waitForBenchmarkBot, writeBenchmarkResult } from './server_benchmark.mjs'
import { inventoryItemText, offlinePlayerUuid } from './protocol_proxy_smoke_helpers.mjs'
import { main as designTool } from './design_exchange.mjs'

const { values: args } = parseArgs({ options: {
  kind: { type: 'string' }, java: { type: 'string' }, 'server-jar': { type: 'string' },
  'plugin-jar': { type: 'string' }, 'runtime-directory': { type: 'string' }, directory: { type: 'string' },
  result: { type: 'string' }, 'node-edits': { type: 'boolean', default: false }, eula: { type: 'string' }, 'client-module-directory': { type: 'string', default: '.work/arena-e2e' }
} })
for (const key of ['kind', 'java', 'server-jar', 'plugin-jar', 'runtime-directory', 'directory', 'result', 'eula']) assert.ok(args[key], `Missing --${key}`)
assert.ok(['paper', 'folia'].includes(args.kind))
assert.ok(process.platform !== 'win32' && process.getuid?.() !== 0, 'Write faults require non-root POSIX')
assert.match(readFileSync(resolve(args.eula), 'utf8'), /^eula=true\s*$/m)
const directory = resolve(args.directory), runtime = resolve(args['runtime-directory'])
assert.ok(!existsSync(directory) || readdirSync(directory).length === 0, 'Use an empty test directory')
const java = resolve(args.java), pluginJar = resolve(args['plugin-jar']), serverJar = resolve(args['server-jar'])
const resultPath = resolve(args.result), data = join(directory, 'plugins', 'StarGenesis')
const serverLog = join(directory, 'server.log'), commandLog = join(directory, 'commands.log')
const require = createRequire(join(resolve(args['client-module-directory']), 'package.json'))
const { createBot } = require('mineflayer')
const sha = bytes => createHash('sha256').update(bytes).digest('hex')
const names = ['SgDebugOwner', 'SgDebugPeer'], owners = names.map(offlinePlayerUuid)
const recordPath = (domain = 'laboratory', who = 0) => join(data, 'player-state', owners[who], `${domain}.state`)
const recordHash = (domain = 'laboratory', who = 0) => sha(readFileSync(recordPath(domain, who)))
const result = { phase: args['node-edits'] ? 'P3 player program node editing and debugger' : 'P3 player program debugger', kind: args.kind, lifecycle: 'running', passed: false,
  started_at: new Date().toISOString(), checks: {}, lifecycles: [], owners, checkpoints: {}, views: {},
  script_sha256: sha(readFileSync(fileURLToPath(import.meta.url))), plugin_sha256: sha(readFileSync(pluginJar)), node_edits: args['node-edits'], program_checkpoints: {},
  server_sha256: sha(readFileSync(serverJar)), scope: 'Two non-operator offline clients on a shared Linux host. '
    + 'The starter is created/saved with real editor clicks. Synthetic sealed 47-node and error programs are installed in the isolated owner record for paging/error checks. '
    + 'Only this test JVM is killed. No human, physical power-loss or performance acceptance.' }
const sleep = ms => new Promise(resolvePromise => setTimeout(resolvePromise, ms))
let server, monitor, bots = [], output = '', closing = false, failure, port, deniedMode
function fail(error) { if (!closing) failure ??= error }
function check(name, condition = true) { result.checks[name] = Boolean(condition); assert.ok(condition, name); writeBenchmarkResult(resultPath, result) }
async function until(predicate, label, timeout = 20000) {
  const deadline = Date.now() + timeout
  while (!predicate()) {
    if (failure) throw failure
    if (server && (server.exitCode !== null || server.signalCode !== null)) throw new Error(`Server exited: ${label}`)
    if (Date.now() > deadline) throw new Error(`Timeout ${label}; ${JSON.stringify(bots.map(b => b.messages.slice(-5)))}`)
    await sleep(40)
  }
}
const textAt = (bot, slot) => inventoryItemText(bot.currentWindow?.slots[slot])
function capture(name) {
  const bytes = readFileSync(recordPath()); result.checkpoints[name] = sha(bytes)
  writeFileSync(join(directory, 'checkpoints', `${name}.state`), bytes)
}
function captureView(name, bot) { result.views[name] = bot.currentWindow.slots.slice(0, 54).map(inventoryItemText) }
async function open(bot, command, title) {
  if (bot.currentWindow) bot.closeWindow(bot.currentWindow)
  const before = bot.windows; bot.chat(`/genesis ${command}`)
  await until(() => bot.windows > before && bot.currentWindow?.slots.some(Boolean), command)
  await sleep(80); assert.ok(JSON.stringify(bot.currentWindow.title).includes(title))
}
async function command(bot, command, expected) {
  if (args['node-edits']) await sleep(1100) // Respect the server's normal command-spam limit.
  const before = bot.messages.length; bot.chat(`/genesis ${command}`)
  await until(() => bot.messages.slice(before).some(text => text.includes(expected)), command)
}
async function click(bot, slot, expected) {
  const before = bot.contents, messages = bot.messages.length
  appendFileSync(commandLog, `${bot.username} > slot ${slot}\n`)
  await bot.clickWindow(slot, 0, 0)
  await until(() => expected ? bot.messages.slice(messages).some(text => text.includes(expected)) : bot.contents > before, expected ?? `slot ${slot}`)
  await sleep(80)
}
async function startServer() {
  output = ''; bots = []; closing = false; failure = null
  const run = { pid: null, ready: false, exit_code: null, signal: null }; result.lifecycles.push(run)
  appendFileSync(serverLog, `\n--- lifecycle ${result.lifecycles.length} ---\n`)
  server = spawn(java, ['-Xms128M', '-Xmx512M', '-XX:ActiveProcessorCount=4', '-jar', serverJar, '--nogui'], { cwd: directory, stdio: ['pipe', 'pipe', 'pipe'] })
  run.pid = server.pid; server.on('error', fail); server.on('exit', (code, signal) => { run.exit_code = code; run.signal = signal })
  monitor = captureBenchmarkServerIo(server, chunk => {
    const text = chunk.toString('utf8').replace(/\u001b\[[0-?]*[ -/]*[@-~]/g, '')
    output += text; appendFileSync(serverLog, text)
  }, fail)
  await until(() => output.includes('Done ('), 'startup', 180000)
  assert.ok(output.includes('StarGenesis ready') && output.includes('real-settlement=disabled'))
  result.server_version = output.match(/This server is running (Paper|Folia) version (\S+)/)?.[2]; run.ready = true
  for (const name of names) {
    const bot = createBot({ host: '127.0.0.1', port, username: name, auth: 'offline', version: '1.21.11' })
    bots.push(bot); bot.messages = []; bot.windows = 0; bot.contents = 0
    monitorBenchmarkBot(bot, name, { events: [] }, () => closing, fail)
    bot.on('message', message => { if (args['node-edits']) appendFileSync(join(directory, 'chat-components.ndjson'), JSON.stringify({ player: name, message: message.json }) + '\n') });
    bot.on('messagestr', message => { bot.messages.push(message); appendFileSync(commandLog, `${name} < ${message}\n`) })
    bot.on('windowOpen', () => bot.windows++); bot._client.on('window_items', () => bot.contents++); bot._client.on('set_slot', () => bot.contents++)
    await waitForBenchmarkBot(bot, name)
    assert.equal(bot.player.uuid, offlinePlayerUuid(name))
  }
}
async function stopServer(kill = false) {
  closing = true
  if (kill && monitor && !monitor.isClosed()) {
    check('clients_online_at_debug_crash', bots.length === 2 && bots.every(b => !b._client.ended))
    server.kill('SIGKILL'); await Promise.race([monitor.completion, sleep(10000)])
    assert.ok(monitor.isClosed()); assert.equal(server.signalCode, 'SIGKILL')
  }
  const errors = await cleanupBenchmarkResources(bots, server, monitor)
  if (server && monitor && !monitor.isClosed()) { server.kill('SIGKILL'); await Promise.race([monitor.completion, sleep(5000)]) }
  assert.deepEqual(errors, []); if (server && !kill) assert.equal(server.exitCode, 0)
  bots = []; server = null; monitor = null
}
function restoreWrites() {
  if (deniedMode !== undefined) { chmodSync(dirname(recordPath()), deniedMode); deniedMode = undefined }
}
// Only ASCII field names are decoded here. Keep the genuine editor checkpoint byte-for-byte.
function fields() {
  const bytes = readFileSync(recordPath('program')), payload = bytes.subarray(0, -32)
  assert.equal(sha(payload), bytes.subarray(-32).toString('hex'))
  let offset = 24
  const utf = () => { const n = payload.readUInt16BE(offset); offset += 2; const v = payload.subarray(offset, offset + n).toString(); offset += n; return v }
  assert.equal(payload.readInt32BE(0), 0x53475053); assert.equal(payload.readInt32BE(4), 1)
  assert.equal(utf(), 'program'); const count = payload.readInt32BE(offset); offset += 4
  const map = new Map()
  for (let i = 0; i < count; i++) { const key = utf(), length = payload.readInt32BE(offset); offset += 4; map.set(key, payload.subarray(offset, offset + length)); offset += length }
  assert.equal(offset, payload.length); return map
}
function installProgram(name, nodes, edges, budget = 64) {
  const map = fields(), document = JSON.parse(map.get('program-saved-v1').toString())
  document.nodes = nodes; document.edges = edges; document.maxInstructionsPerStep = budget; document.metadata.hash = ''
  const input = join(directory, `${name}-input.json`), sealed = join(directory, `${name}.json`)
  writeFileSync(input, JSON.stringify(document))
  designTool(['seal', '--java', java, '--validator-jar', pluginJar, '--input', input, '--out', sealed])
  map.set('program-saved-v1', readFileSync(sealed))
  const parts = []
  const int = n => { const b = Buffer.alloc(4); b.writeInt32BE(n); parts.push(b) }
  const utf = s => { const b = Buffer.from(s), n = Buffer.alloc(2); n.writeUInt16BE(b.length); parts.push(n, b) }
  int(0x53475053); int(1); parts.push(Buffer.from(owners[0].replaceAll('-', ''), 'hex')); utf('program'); int(map.size)
  for (const [key, value] of [...map].sort(([a], [b]) => a.localeCompare(b))) { utf(key); int(value.length); parts.push(value) }
  const payload = Buffer.concat(parts); writeFileSync(recordPath('program'), Buffer.concat([payload, createHash('sha256').update(payload).digest()]))
}
function captureProgram(name) {
  const bytes = readFileSync(recordPath('program')); result.program_checkpoints[name] = sha(bytes)
  mkdirSync(join(directory, 'program-checkpoints'), { recursive: true })
  writeFileSync(join(directory, 'program-checkpoints', `${name}.state`), bytes)
}
const savedProgram = () => fields().get('program-saved-v1')
async function nodeEditing() {
  let owner = bots[0]
  const labHash = recordHash(), initialSaved = savedProgram()
  await open(owner, 'program', '有限行为图编辑器'); captureProgram('initial')
  await botRightClick(owner, 0)
  await until(() => !owner.currentWindow, 'right-click closes inventory')
  check('node_edit_right_click_suggests_current_parameters', owner.messages.some(s => s.includes('program params sense_resource field=resource_here')))
  await command(owner, 'program params sense_resource field=inventory', '行为图草稿已更新')
  captureProgram('parameters')
  check('node_edit_changes_draft_preserving_saved_program_and_lab', savedProgram().equals(initialSaved) && recordHash() === labHash)
  await open(owner, 'program', '有限行为图编辑器')
  assert.ok(textAt(owner, 0).includes('inventory')); assert.ok(textAt(owner, 1).includes('sense_resource'))
  const beforeInvalid = recordHash('program')
  for (const suffix of ['params sense_resource field=x', 'params sense_resource field=missing',
    'params sense_resource field=inventory field=shared_stock', 'params sense_resource field=',
    'params sense_resource command=op', 'params missing field=inventory', 'inputs harvest harvest', 'inputs harvest']) {
    await command(owner, `program ${suffix}`, '行为图操作未应用')
    assert.equal(recordHash('program'), beforeInvalid)
  }
  check('node_edit_invalid_parameters_types_keys_arity_keep_record')
  deniedMode = statSync(dirname(recordPath())).mode & 0o777; chmodSync(dirname(recordPath()), 0o555)
  try { await command(owner, 'program params sense_resource field=shared_stock', '行为图操作未应用') } finally { restoreWrites() }
  check('node_edit_write_failure_keeps_draft_and_open_menu', recordHash('program') === beforeInvalid && textAt(owner, 0).includes('inventory'))
  await command(owner, 'program params sense_resource field=shared_stock', '行为图草稿已更新')
  await until(() => textAt(owner, 0).includes('shared_stock'), 'parameter menu refresh')
  check('node_edit_retry_refreshes_open_inventory', textAt(owner, 0).includes('shared_stock')); captureProgram('retry')
  await click(owner, 50)
  check('node_edit_undo_restores_previous_parameter', textAt(owner, 0).includes('inventory'))
  async function operation(name) {
    for (let i = 0; i < 26 && !textAt(owner, 45).startsWith(`操作 ${name}\n`); i++) await click(owner, 45)
    assert.ok(textAt(owner, 45).startsWith(`操作 ${name}\n`))
  }
  await operation('CONSTANT'); await click(owner, 46); await click(owner, 46)
  assert.ok(textAt(owner, 2).includes('node_1')); assert.ok(textAt(owner, 3).includes('node_2'))
  await command(owner, 'program params node_1 value=19', '行为图草稿已更新')
  await command(owner, 'program params node_2 value=6', '行为图草稿已更新')
  await operation('SUBTRACT'); await click(owner, 2); await click(owner, 3); await click(owner, 47)
  await operation('ABS'); await click(owner, 4)
  check('node_edit_builds_arithmetic_with_existing_editor', textAt(owner, 4).includes('SUBTRACT') && textAt(owner, 5).includes('ABS'))
  await command(owner, 'program inputs node_3 node_2 node_1', '行为图草稿已更新')
  await until(() => textAt(owner, 4).includes('[node_2, node_1]'), 'rewired menu refresh')
  check('node_edit_rewire_retains_downstream_and_operand_order', textAt(owner, 4).includes('[node_2, node_1]') && textAt(owner, 5).includes('[node_3]'))
  captureProgram('rewired')
  const validDraft = recordHash('program')
  for (const suffix of ['inputs node_3 node_1 node_1', 'inputs node_3 node_4 node_1',
    'inputs node_3 node_3 node_1', 'inputs node_3 sense_resource node_1', 'inputs node_3 missing node_1']) {
    await command(owner, `program ${suffix}`, '行为图操作未应用'); assert.equal(recordHash('program'), validDraft)
  }
  check('node_edit_cycles_duplicate_unknown_and_wrong_type_rejected')
  await click(owner, 52, 'Compile preview the current program before saving')
  check('node_edit_requires_new_preview_before_save', recordHash('program') === validDraft && savedProgram().equals(initialSaved))
  await click(owner, 51, '编译成功')
  const previewed = recordHash('program')
  deniedMode = statSync(dirname(recordPath())).mode & 0o777; chmodSync(dirname(recordPath()), 0o555)
  try { await click(owner, 52, '行为图操作未应用') } finally { restoreWrites() }
  check('node_edit_failed_save_keeps_preview_and_original_saved', recordHash('program') === previewed && savedProgram().equals(initialSaved))
  await click(owner, 52, '行为图已编译验证并保存'); captureProgram('committed')
  check('node_edit_retry_saves_complete_graph', !savedProgram().equals(initialSaved) && JSON.parse(savedProgram()).nodes.length === 6)
  await open(owner, 'program debug', '行为图单步调试器'); await click(owner, 47)
  const nodes = owner.currentWindow.slots.slice(0, 45).map(inventoryItemText)
  check('node_edit_debugger_executes_reversed_subtraction', nodes.some(s => s.includes('node_3') && s.includes('IntegerValue[value=-13]'))
    && nodes.some(s => s.includes('node_4') && s.includes('IntegerValue[value=13]')))
  captureView('edited-program', owner)
  await open(owner, 'program', '有限行为图编辑器')
  await command(owner, 'program params node_1 value=30', '行为图草稿已更新')
  captureProgram('before-edit-crash'); const beforeCrash = recordHash('program')
  await stopServer(true); await startServer(); owner = bots[0]
  check('node_edit_crash_preserves_saved_draft_and_undo', recordHash('program') === beforeCrash)
  captureProgram('recovered'); await open(owner, 'program', '有限行为图编辑器')
  assert.ok(textAt(owner, 2).includes('30'))
  await click(owner, 50); captureProgram('undone')
  check('node_edit_undo_after_restart_restores_committed_value', textAt(owner, 2).includes('19'))
  await click(owner, 51, '编译成功'); await click(owner, 52, '行为图已编译验证并保存'); captureProgram('final')
  await open(bots[1], 'program', '有限行为图编辑器')
  const peerBefore = recordHash('program', 1), ownerBefore = recordHash('program')
  await command(bots[1], 'program params node_1 value=99', '行为图操作未应用')
  check('node_edit_peer_cannot_target_owners_nodes', recordHash('program', 1) === peerBefore && recordHash('program') === ownerBefore)
  check('node_edit_never_changes_laboratory', recordHash() === labHash)
}
async function botRightClick(bot, slot) {
  appendFileSync(commandLog, `${bot.username} > right-click ${slot}\n`)
  await bot.clickWindow(slot, 1, 0)
}
try {
  mkdirSync(data, { recursive: true }); mkdirSync(join(directory, 'checkpoints')); writeBenchmarkResult(resultPath, result)
  copyFileSync(resolve(args.eula), join(directory, 'eula.txt'))
  for (const name of ['cache', 'libraries', 'versions']) cpSync(join(runtime, name), join(directory, name), { recursive: true })
  mkdirSync(join(directory, 'config')); copyFileSync(join(runtime, 'config', 'paper-global.yml'), join(directory, 'config', 'paper-global.yml'))
  copyFileSync(pluginJar, join(directory, 'plugins', 'StarGenesis.jar'))
  const socket = net.createServer(); await new Promise(resolvePromise => socket.listen(0, '127.0.0.1', resolvePromise)); port = socket.address().port
  await new Promise(resolvePromise => socket.close(resolvePromise))
  writeFileSync(join(directory, 'server.properties'), ['server-ip=127.0.0.1', `server-port=${port}`, 'online-mode=false', 'enable-rcon=false',
    'view-distance=2', 'simulation-distance=2', 'spawn-protection=0', 'max-players=4', 'level-type=minecraft:flat', 'generate-structures=false',
    'generator-settings={"layers":[{"block":"minecraft:bedrock","height":1}],"biome":"minecraft:plains"}', ''].join('\n'))
  if (args.kind === 'folia') writeFileSync(join(directory, 'config', 'folia-global.yml'), '_version: 1\nthreaded-regions:\n  threads: 2\n')
  await startServer(); let owner = bots[0]
  await command(owner, 'program debug', '请先'); check('missing_saved_program_has_no_debugger', !owner.currentWindow)
  await open(owner, 'program', '有限行为图编辑器'); await click(owner, 51, '编译成功'); await click(owner, 52, '行为图已编译验证并保存')
  const saved = readFileSync(recordPath('program'))
  await open(owner, 'lab', '创世实验室'); await open(bots[1], 'lab', '创世实验室')
  const peer = recordHash('laboratory', 1), before = recordHash(); capture('before')
  await open(owner, 'program debug', '行为图单步调试器'); captureView('ready', owner)
  await click(owner, 49, '请先成功运行完整行为图'); check('unfinished_result_cannot_commit', recordHash() === before)
  await click(owner, 1); assert.ok(textAt(owner, 1).includes('断点已设置'))
  await click(owner, 47); assert.ok(textAt(owner, 51).includes('断点 harvest')); assert.ok(textAt(owner, 0).includes('输出'))
  check('breakpoint_stops_before_action_and_preserves_checkpoint', recordHash() === before); captureView('breakpoint', owner)
  await click(owner, 46); assert.ok(textAt(owner, 51).includes('已完成，等待应用')); captureView('complete', owner)
  check('stepping_completes_without_writing', recordHash() === before)
  deniedMode = statSync(dirname(recordPath())).mode & 0o777; chmodSync(dirname(recordPath()), 0o555)
  try { await click(owner, 49, '无法保存或读取玩家状态') } finally { restoreWrites() }
  check('failed_apply_preserves_snapshot_and_retry', recordHash() === before && textAt(owner, 51).includes('等待应用'))
  await click(owner, 49, '调试动作已保存 | 实验步 1'); capture('applied'); const applied = recordHash()
  await click(owner, 49, '已经应用'); check('repeat_apply_cannot_duplicate_actions', recordHash() === applied)
  await open(owner, 'program debug', '行为图单步调试器'); await click(owner, 47)
  await command(owner, 'program run', '行为图 COMPLETED'); const advanced = recordHash(); capture('advanced')
  await click(owner, 49, '实验室状态已变化'); check('old_preview_cannot_overwrite_normal_run', recordHash() === advanced)
  await open(owner, 'program debug', '行为图单步调试器'); await click(owner, 47)
  owner.closeWindow(owner.currentWindow); await open(owner, 'program debug', '行为图单步调试器')
  check('closing_discards_preview_and_breakpoints', textAt(owner, 51).includes('已执行 0/2') && textAt(owner, 48).includes('当前断点 0') && recordHash() === advanced)
  owner.closeWindow(owner.currentWindow)
  const node = (id, operation, inputType = 'NONE', outputType = 'NONE', parameters = {}) => ({ id, operation, inputType, outputType, parameters })
  installProgram('long-program', Array.from({ length: 47 }, (_, i) => node(`n${i.toString().padStart(2, '0')}`, 'WAIT')), [])
  await open(owner, 'program debug', '行为图单步调试器'); assert.ok(textAt(owner, 45).includes('1/2'))
  await click(owner, 50); assert.ok(textAt(owner, 0).includes('n45')); assert.ok(textAt(owner, 1).includes('n46'))
  await click(owner, 0); await click(owner, 47); assert.ok(textAt(owner, 51).includes('断点 n45')); captureView('page-two-breakpoint', owner)
  check('second_page_nodes_reachable_and_breakpoint_is_effective', textAt(owner, 51).includes('已执行 45/47'))
  await click(owner, 48); await click(owner, 47); assert.ok(textAt(owner, 51).includes('已执行 47/47'))
  check('long_preview_keeps_all_commands_without_mutating_world', textAt(owner, 51).includes('拟执行动作 47') && recordHash() === advanced)
  owner.closeWindow(owner.currentWindow)
  installProgram('error-program', [node('a', 'WAIT'), node('b', 'CONSTANT', 'NONE', 'INTEGER', { value: '1' }),
    node('c', 'CONSTANT', 'NONE', 'INTEGER', { value: '0' }), node('d', 'DIVIDE', 'INTEGER', 'INTEGER')], [{ from: 'b', to: 'd' }, { from: 'c', to: 'd' }])
  await open(owner, 'program debug', '行为图单步调试器'); await click(owner, 47); captureView('arithmetic-error', owner)
  assert.ok(textAt(owner, 51).includes('ARITHMETIC_ERROR')); assert.ok(textAt(owner, 51).includes('拟执行动作 0'))
  await click(owner, 49, '请先成功运行完整行为图'); check('failed_program_discards_partial_actions', recordHash() === advanced)
  owner.closeWindow(owner.currentWindow); writeFileSync(recordPath('program'), saved)
  await open(owner, 'program debug', '行为图单步调试器'); await click(owner, 0); await click(owner, 46)
  capture('before-crash'); await stopServer(true); await startServer(); owner = bots[0]
  check('crash_keeps_applied_replay_and_discards_uncommitted_preview', recordHash() === advanced && !owner.currentWindow)
  await open(owner, 'program debug', '行为图单步调试器'); captureView('restarted', owner)
  assert.ok(textAt(owner, 51).includes('已执行 0/2')); assert.ok(textAt(owner, 48).includes('当前断点 0'))
  await click(owner, 47); await click(owner, 49, '调试动作已保存 | 实验步 3'); capture('recovered-applied')
  check('new_debugger_can_commit_after_crash'); check('peer_laboratory_is_unchanged', recordHash('laboratory', 1) === peer)
  check('saved_program_is_unchanged', readFileSync(recordPath('program')).equals(saved))
  check('real_settlement_remains_disabled', /allow-real-settlement:\s*false/.test(readFileSync(join(data, 'config.yml'), 'utf8')))
  if (args['node-edits']) await nodeEditing()
  await stopServer(); check('owned_lifecycles_exit', result.lifecycles.length === (args['node-edits'] ? 3 : 2)
    && result.lifecycles.slice(0, -1).every(run => run.signal === 'SIGKILL') && result.lifecycles.at(-1).exit_code === 0)
  result.passed = Object.values(result.checks).every(Boolean)
} catch (error) { result.error = error.stack ?? String(error); process.exitCode = 1 }
finally {
  try { restoreWrites(); await stopServer() } catch (error) { result.cleanup_error = String(error); result.passed = false; process.exitCode = 1 }
  result.lifecycle = 'completed'; result.completed_at = new Date().toISOString()
  result.server_log_sha256 = existsSync(serverLog) ? sha(readFileSync(serverLog)) : null
  result.command_log_sha256 = existsSync(commandLog) ? sha(readFileSync(commandLog)) : null
  writeBenchmarkResult(resultPath, result); console.log(JSON.stringify({ passed: result.passed, checks: Object.keys(result.checks).length, error: result.error, cleanup_error: result.cleanup_error, result: resultPath }, null, 2))
}

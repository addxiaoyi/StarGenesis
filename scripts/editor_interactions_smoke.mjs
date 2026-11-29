/** Editor view controls and complete view rollback after denied persistence, on Paper/Folia. */
import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { createHash } from 'node:crypto'
import { appendFileSync, chmodSync, copyFileSync, cpSync, existsSync, mkdirSync, readFileSync, readdirSync, statSync, writeFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import net from 'node:net'
import { dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { parseArgs } from 'node:util'
import { captureBenchmarkServerIo, cleanupBenchmarkResources, monitorBenchmarkBot, waitForBenchmarkBot, writeBenchmarkResult } from './server_benchmark.mjs'
import { inventoryItemText, offlinePlayerUuid } from './protocol_proxy_smoke_helpers.mjs'

const { values: args } = parseArgs({ options: {
  scenario: { type: 'string', default: 'all' }, kind: { type: 'string' }, java: { type: 'string' }, 'server-jar': { type: 'string' },
  'plugin-jar': { type: 'string' }, 'runtime-directory': { type: 'string' }, directory: { type: 'string' },
  result: { type: 'string' }, eula: { type: 'string' }, 'client-module-directory': { type: 'string', default: '.work/arena-e2e' }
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
const names = ['SgViewOwner', 'SgViewPeer'], owners = names.map(offlinePlayerUuid)
const recordPath = (domain = 'blueprint', who = 0) => join(data, 'player-state', owners[who], `${domain}.state`)
const recordHash = (domain = 'blueprint', who = 0) => sha(readFileSync(recordPath(domain, who)))
const result = { phase: 'P2/P3 editor view controls and mutation retry', kind: args.kind, lifecycle: 'running', passed: false,
  started_at: new Date().toISOString(), checks: {}, lifecycles: [], owners, checkpoints: {}, views: {},
  script_sha256: sha(readFileSync(fileURLToPath(import.meta.url))), plugin_sha256: sha(readFileSync(pluginJar)),
  server_sha256: sha(readFileSync(serverJar)), scope: 'Two non-operator offline clients on a shared Linux host. '
    + 'Blueprints and programs are created using player menus and commands; no prepared player state. '
    + 'One owned JVM SIGKILL. No human, physical power-loss or performance acceptance.' }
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
function capture(name, domain, who = 0) {
  const bytes = readFileSync(recordPath(domain, who)); result.checkpoints[name] = { domain, owner: owners[who], sha256: sha(bytes) }
  writeFileSync(join(directory, 'checkpoints', `${name}.state`), bytes)
}
function captureView(name, bot) { result.views[name] = bot.currentWindow.slots.slice(0, 54).map(inventoryItemText) }
async function open(bot, command, title) {
  if (bot.currentWindow) bot.closeWindow(bot.currentWindow)
  await sleep(1100)
  const before = bot.windows; bot.chat(`/genesis ${command}`)
  await until(() => bot.windows > before && bot.currentWindow?.slots.some(Boolean), command)
  await sleep(80); assert.ok(JSON.stringify(bot.currentWindow.title).includes(title))
}
async function command(bot, command, expected) {
  await sleep(1100) // Respect the server's normal command-spam limit.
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
    bot.on('messagestr', message => { bot.messages.push(message); appendFileSync(commandLog, `${name} < ${message}\n`) })
    bot.on('windowOpen', () => bot.windows++); bot._client.on('window_items', () => bot.contents++); bot._client.on('set_slot', () => bot.contents++)
    const Item = require('prismarine-item')(bot.registry)
    bot._client.on('window_items', packet => {
      const window = packet.windowId === 0 ? bot.inventory : bot.currentWindow
      if (window?.id === packet.windowId) window.selectedItem = Item.fromNotch(packet.carriedItem)
    })
    bot._client.on('set_cursor_item', packet => {
      const window = bot.currentWindow ?? bot.inventory
      window.selectedItem = Item.fromNotch(packet.contents)
    })
    await waitForBenchmarkBot(bot, name)
    assert.equal(bot.player.uuid, offlinePlayerUuid(name))
  }
}
async function stopServer(kill = false) {
  closing = true
  if (kill && monitor && !monitor.isClosed()) {
    check('clients_online_at_editor_crash', bots.length === 2 && bots.every(b => !b._client.ended))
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
assert.ok(['all', 'blueprint', 'program'].includes(args.scenario))
result.scenario = args.scenario
const domains = args.scenario === 'all' ? ['blueprint', 'program'] : [args.scenario]
const views = bot => bot.currentWindow.slots.slice(0, 54).map(inventoryItemText)
function observation(domain) {
  const file = recordPath(domain), stat = statSync(file, { bigint: true })
  return { sha256: sha(readFileSync(file)), inode: String(stat.ino), mtime_ns: String(stat.mtimeNs), ctime_ns: String(stat.ctimeNs), bytes: Number(stat.size) }
}
function info(domain) {
  const bytes = readFileSync(recordPath(domain)), payload = bytes.subarray(0, -32)
  assert.equal(sha(payload), bytes.subarray(-32).toString('hex'))
  let offset = 24
  const utf = () => { const n = payload.readUInt16BE(offset); offset += 2; const value = payload.subarray(offset, offset + n).toString(); offset += n; return value }
  assert.equal(utf(), domain); const count = payload.readInt32BE(offset); offset += 4
  const map = new Map()
  for (let i = 0; i < count; i++) { const key = utf(), n = payload.readInt32BE(offset); offset += 4; map.set(key, payload.subarray(offset, offset + n)); offset += n }
  assert.equal(offset, payload.length)
  const encoded = map.get(`${domain}-editor-checkpoint-v1`)
  offset = domain === 'blueprint' ? 44 : 24
  const undo = encoded.readInt32BE(offset); offset += 4
  const parameter = domain === 'program' ? encoded.readInt32BE(offset) : null
  if (domain === 'program') offset += 4
  const text = () => { const n = encoded.readInt32BE(offset); offset += 4; const value = encoded.subarray(offset, offset + n).toString(); offset += n; return value }
  const saved = JSON.parse(text()), draft = JSON.parse(text()), preview = encoded[offset++] ? text() : null
  const history = Array.from({ length: undo }, () => JSON.parse(text()))
  assert.equal(offset, encoded.length)
  return { saved, draft, preview, history, parameter }
}
async function viewAction(bot, domain, name, slot, button = 0) {
  const before = observation(domain), messages = bot.messages.length
  appendFileSync(commandLog, `${bot.username} > ${name} slot ${slot} button ${button}\n`)
  await bot.clickWindow(slot, button, 0); await sleep(150)
  const after = observation(domain)
  result.view_actions.push({ domain, name, slot, before, after, messages: bot.messages.slice(messages), view: bot.currentWindow ? views(bot) : null })
  writeBenchmarkResult(resultPath, result)
}
function denyWrites() {
  assert.equal(deniedMode, undefined); deniedMode = statSync(dirname(recordPath())).mode & 0o777
  chmodSync(dirname(recordPath()), 0o500)
}
async function deniedClick(bot, domain, slot, label, forbiddenSuccess) {
  const before = observation(domain), view = views(bot), messages = bot.messages.length
  denyWrites()
  try { await click(bot, slot, '无法保存或读取玩家状态') } finally { restoreWrites() }
  const after = observation(domain), afterView = views(bot), replies = bot.messages.slice(messages)
  result.mutation_failures.push({ domain, name: label, slot, before, after, view, after_view: afterView, messages: replies })
  check(label, JSON.stringify(before) === JSON.stringify(after) && JSON.stringify(view) === JSON.stringify(afterView)
    && (!forbiddenSuccess || !replies.some(m => m.includes(forbiddenSuccess))))
}
async function operation(bot, name, record = false) {
  for (let i = 0; i < 26 && !textAt(bot, 45).startsWith(`操作 ${name}\n`); i++) {
    const before = textAt(bot, 45)
    if (record) await viewAction(bot, 'program', `operation-to-${name}-${i}`, 45)
    else await click(bot, 45)
    await until(() => textAt(bot, 45) !== before, 'program operation render')
  }
  assert.ok(textAt(bot, 45).startsWith(`操作 ${name}\n`))
}
async function committedProgramClick(bot, slot) {
  const before = recordHash('program'), window = bot.currentWindow
  await click(bot, slot)
  await until(() => recordHash('program') !== before, `committed program slot ${slot}`)
  const state = info('program')
  // A cancelled click also sends inventory packets. Wait for the persisted edit's entity render.
  await until(() => bot.currentWindow === window
    && textAt(bot, 43).includes(`当前节点 ${state.draft.nodes.length}/256`)
    && state.draft.nodes.every((node, index) => textAt(bot, index).startsWith(`${node.id} · ${node.operation}\n`))
    && textAt(bot, 48).includes(`当前模板索引 ${state.parameter}`)
    && textAt(bot, 50).includes(state.history.length ? '撤销最近编辑' : '没有可撤销编辑'), `rendered program slot ${slot}`)
}
async function committedClick(bot, domain, slot) {
  const before = recordHash(domain)
  await click(bot, slot)
  await until(() => recordHash(domain) !== before, `committed ${domain} slot ${slot}`)
  // Persistence precedes the entity callback; let its scheduled render arrive before selecting tools.
  await sleep(260)
}
async function blueprintScenario(owner) {
  await open(owner, 'blueprint', '星舰蓝图编辑器')
  for (const [name, slot] of [['layer-up', 46], ['layer-down', 45], ['module-choice', 47], ['select-core', 22]])
    await viewAction(owner, 'blueprint', name, slot)
  await deniedClick(owner, 'blueprint', 24, 'blueprint_failed_placement_preserves_selection_and_center')
  await committedClick(owner, 'blueprint', 24); capture('blueprint-placed', 'blueprint')
  check('blueprint_placement_retry_uses_the_same_coordinate', info('blueprint').draft.components.length === 3 && info('blueprint').draft.components.some(c => c.x === 2 && c.y === 0 && c.z === 0))
  await deniedClick(owner, 'blueprint', 49, 'blueprint_failed_rotation_preserves_selected_component')
  await committedClick(owner, 'blueprint', 49); capture('blueprint-rotated', 'blueprint')
  check('blueprint_rotation_retry_changes_only_once', info('blueprint').draft.components.find(c => c.x === 2).rotation === 1)
  await committedClick(owner, 'blueprint', 51); await committedClick(owner, 'blueprint', 51)
  check('blueprint_undo_restores_saved_shape', info('blueprint').draft.components.length === 2 && info('blueprint').history.length === 0)
  denyWrites()
  try {
    for (const [name, slot] of [['denied-layer-up', 46], ['denied-layer-down', 45], ['denied-select-core', 20], ['denied-module', 47],
      ['denied-move-mode', 48], ['denied-empty-move-hint', 0], ['denied-move-selection', 22],
      ['denied-connect-mode', 48], ['denied-empty-connect-hint', 0], ['denied-connect-selection', 22],
      ['denied-disconnect-mode', 48], ['denied-empty-disconnect-hint', 0], ['denied-disconnect-selection', 22],
      ['denied-place-mode', 48], ['denied-rotate-hint', 49], ['denied-remove-hint', 50], ['denied-empty-undo', 51]])
      await viewAction(owner, 'blueprint', name, slot)
  } finally { restoreWrites() }
  check('blueprint_view_controls_work_without_storage_writes', result.view_actions.filter(a => a.domain === 'blueprint').every(a => JSON.stringify(a.before) === JSON.stringify(a.after) && !a.messages.some(m => m.includes('操作未应用'))))
  await viewAction(owner, 'blueprint', 'select-core-after-tools', 22)
  await deniedClick(owner, 'blueprint', 52, 'blueprint_failed_preview_has_no_success_message', '蓝图预览')
  await committedClick(owner, 'blueprint', 24)
  await viewAction(owner, 'blueprint', 'move-mode', 48); await viewAction(owner, 'blueprint', 'select-move-target', 22)
  await deniedClick(owner, 'blueprint', 31, 'blueprint_failed_move_keeps_target_and_center')
  await committedClick(owner, 'blueprint', 31); capture('blueprint-moved', 'blueprint')
  check('blueprint_move_retry_uses_the_same_coordinate', info('blueprint').draft.components.some(c => c.x === 2 && c.y === 1))
  await committedClick(owner, 'blueprint', 51)
  await viewAction(owner, 'blueprint', 'connect-mode', 48); await viewAction(owner, 'blueprint', 'select-connect-source', 13)
  await deniedClick(owner, 'blueprint', 20, 'blueprint_failed_connect_keeps_source')
  await committedClick(owner, 'blueprint', 20); capture('blueprint-connected', 'blueprint')
  check('blueprint_connect_retry_adds_one_connection', info('blueprint').draft.connections.length === 3)
  await viewAction(owner, 'blueprint', 'disconnect-mode', 48); await viewAction(owner, 'blueprint', 'select-disconnect-source', 22)
  await deniedClick(owner, 'blueprint', 20, 'blueprint_failed_disconnect_keeps_source')
  await committedClick(owner, 'blueprint', 20); capture('blueprint-disconnected', 'blueprint')
  check('blueprint_disconnect_retry_removes_one_connection', info('blueprint').draft.connections.length === 2)
  await viewAction(owner, 'blueprint', 'place-mode', 48); await viewAction(owner, 'blueprint', 'select-removal-target', 22)
  await deniedClick(owner, 'blueprint', 50, 'blueprint_failed_remove_keeps_selection')
  await committedClick(owner, 'blueprint', 50); capture('blueprint-removed', 'blueprint')
  check('blueprint_remove_retry_removes_only_target', info('blueprint').draft.components.length === 2)
  await deniedClick(owner, 'blueprint', 51, 'blueprint_failed_undo_keeps_draft_and_history')
  await committedClick(owner, 'blueprint', 51); capture('blueprint-undone', 'blueprint')
  check('blueprint_undo_retry_restores_removed_component', info('blueprint').draft.components.length === 3)
  await click(owner, 52, '蓝图预览'); capture('blueprint-preview', 'blueprint')
  await deniedClick(owner, 'blueprint', 53, 'blueprint_failed_save_keeps_current_preview', '蓝图已验证并保存')
  await click(owner, 53, '蓝图已验证并保存'); capture('blueprint-saved', 'blueprint')
  check('blueprint_save_retry_preserves_three_components', info('blueprint').saved.components.length === 3 && info('blueprint').history.length === 0)
  await click(owner, 52, '蓝图预览'); capture('blueprint-before-crash', 'blueprint')
}
async function programScenario(owner) {
  await open(owner, 'program', '有限行为图编辑器')
  await operation(owner, 'SUBTRACT', true)
  await viewAction(owner, 'program', 'select-first', 2); await viewAction(owner, 'program', 'select-second', 3)
  await deniedClick(owner, 'program', 47, 'program_failed_append_keeps_ordered_inputs')
  await committedProgramClick(owner, 47); capture('program-appended', 'program')
  check('program_append_retry_uses_both_inputs_once', info('program').draft.nodes.length === 5 && JSON.stringify(info('program').draft.edges.filter(e => e.to === 'node_3').map(e => e.from)) === JSON.stringify(['node_1', 'node_2']))
  await viewAction(owner, 'program', 'enable-removal', 49)
  await deniedClick(owner, 'program', 4, 'program_failed_delete_keeps_removal_mode')
  await committedProgramClick(owner, 4); capture('program-deleted', 'program')
  check('program_delete_retry_removes_only_target', info('program').draft.nodes.length === 4)
  await committedProgramClick(owner, 50); capture('program-undone', 'program')
  check('program_undo_restores_ordered_graph', info('program').draft.nodes.length === 5)
  await deniedClick(owner, 'program', 48, 'program_failed_template_keeps_selection_and_preview')
  await committedProgramClick(owner, 48); capture('program-template', 'program')
  check('parameter_template_remains_a_persistent_edit', info('program').parameter === 1)
  denyWrites()
  try {
    for (const [name, slot] of [['denied-mismatch', 0], ['denied-first-hint', 46], ['denied-second-hint', 47],
      ['denied-first-selection', 2], ['denied-first-display', 46], ['denied-second-selection', 3],
      ['denied-clear-first', 2], ['denied-incomplete-second', 47], ['denied-removal-on', 49], ['denied-removal-off', 49],
      ['denied-page-info', 43], ['denied-previous-bound', 42], ['denied-next-bound', 44], ['denied-empty-node', 40]])
      await viewAction(owner, 'program', name, slot)
    await operation(owner, 'NEGATE', true)
  } finally { restoreWrites() }
  check('program_view_controls_work_without_storage_writes', result.view_actions.filter(a => a.domain === 'program').every(a => JSON.stringify(a.before) === JSON.stringify(a.after) && !a.messages.some(m => m.includes('操作未应用'))))
  await committedProgramClick(owner, 2); capture('program-unary', 'program')
  check('one_input_selection_still_appends_a_node', info('program').draft.nodes.length === 6)
  await committedProgramClick(owner, 50)
  await operation(owner, 'SENSE', true); await committedProgramClick(owner, 0); capture('program-zero-input', 'program')
  check('zero_input_node_click_still_appends_a_node', info('program').draft.nodes.length === 6)
  await committedProgramClick(owner, 50)
  await deniedClick(owner, 'program', 51, 'program_failed_preview_has_no_success_message', '编译成功')
  await click(owner, 51, '编译成功'); capture('program-preview', 'program')
  await deniedClick(owner, 'program', 52, 'program_failed_save_keeps_current_preview', '行为图已编译验证并保存')
  await click(owner, 52, '行为图已编译验证并保存'); capture('program-saved', 'program')
  await viewAction(owner, 'program', 'empty-undo-after-save', 50)
  check('program_save_retry_preserves_five_nodes', info('program').saved.nodes.length === 5 && info('program').history.length === 0)
  await click(owner, 51, '编译成功'); capture('program-before-crash', 'program')
}
try {
  mkdirSync(data, { recursive: true }); mkdirSync(join(directory, 'checkpoints'))
  copyFileSync(resolve(args.eula), join(directory, 'eula.txt'))
  for (const name of ['cache', 'libraries', 'versions']) cpSync(join(runtime, name), join(directory, name), { recursive: true })
  mkdirSync(join(directory, 'config')); copyFileSync(join(runtime, 'config', 'paper-global.yml'), join(directory, 'config', 'paper-global.yml'))
  copyFileSync(pluginJar, join(directory, 'plugins', 'StarGenesis.jar'))
  writeFileSync(join(data, 'config.yml'), 'config-version: 1\nintegrations:\n  allow-real-settlement: false\n')
  const socket = net.createServer(); await new Promise(r => socket.listen(0, '127.0.0.1', r)); port = socket.address().port; await new Promise(r => socket.close(r))
  writeFileSync(join(directory, 'server.properties'), ['server-ip=127.0.0.1', `server-port=${port}`, 'online-mode=false', 'enable-rcon=false', 'view-distance=2', 'simulation-distance=2', 'spawn-protection=0', 'max-players=4', 'level-type=minecraft:flat', 'generate-structures=false', 'generator-settings={"layers":[{"block":"minecraft:bedrock","height":1}],"biome":"minecraft:plains"}', ''].join('\n'))
  if (args.kind === 'folia') writeFileSync(join(directory, 'config', 'folia-global.yml'), '_version: 1\nthreaded-regions:\n  threads: 2\n')
  result.view_actions = []; result.mutation_failures = []
  await startServer(); let owner = bots[0]
  for (let i = 0; i < bots.length; i++) {
    if (domains.includes('blueprint')) {
      await open(bots[i], 'blueprint', '星舰蓝图编辑器')
      if (i === 0) await click(bots[i], 23)
      await click(bots[i], 52, '蓝图预览'); await click(bots[i], 53, '蓝图已验证并保存')
      capture(`blueprint-initial-${i}`, 'blueprint', i)
    }
    if (domains.includes('program')) {
      await open(bots[i], 'program', '有限行为图编辑器')
      if (i === 0) {
        await operation(bots[i], 'CONSTANT'); await committedProgramClick(bots[i], 46); await committedProgramClick(bots[i], 46)
        await command(bots[i], 'program params node_1 value=19', '行为图草稿已更新')
        await command(bots[i], 'program params node_2 value=6', '行为图草稿已更新')
      }
      await click(bots[i], 51, '编译成功'); await click(bots[i], 52, '行为图已编译验证并保存')
      capture(`program-initial-${i}`, 'program', i)
    }
  }
  const peer = Object.fromEntries(domains.map(d => [d, recordHash(d, 1)]))
  if (domains.includes('blueprint')) await blueprintScenario(owner)
  if (domains.includes('program')) await programScenario(owner)
  check('all_view_actions_keep_file_content_and_metadata', result.view_actions.every(a => JSON.stringify(a.before) === JSON.stringify(a.after)))
  check('peer_designs_are_unchanged', domains.every(d => recordHash(d, 1) === peer[d]))
  const beforeCrash = Object.fromEntries(domains.map(d => [d, recordHash(d)]))
  await stopServer(true); await startServer(); owner = bots[0]
  for (const domain of domains) {
    await open(owner, domain, domain === 'blueprint' ? '星舰蓝图编辑器' : '有限行为图编辑器')
    capture(`${domain}-recovered`, domain)
    check(`${domain}_checkpoint_and_preview_survive_crash`, recordHash(domain) === beforeCrash[domain] && info(domain).preview !== null)
    await click(owner, domain === 'blueprint' ? 53 : 52, domain === 'blueprint' ? '蓝图已验证并保存' : '行为图已编译验证并保存')
    capture(`${domain}-saved-after-crash`, domain)
  }
  if (domains.includes('program')) {
    await open(owner, 'program debug', '行为图单步调试器'); await click(owner, 47)
    captureView('program-debug-result', owner)
    check('ordered_subtraction_runs_as_thirteen_after_recovery', views(owner).some(text => text.includes('IntegerValue[value=13]')))
  }
  check('real_settlement_remains_disabled', /allow-real-settlement: false/.test(readFileSync(join(data, 'config.yml'), 'utf8')))
  await stopServer()
  check('owned_lifecycles_exit', result.lifecycles.length === 2 && result.lifecycles[0].signal === 'SIGKILL' && result.lifecycles[1].exit_code === 0)
  result.passed = true; result.lifecycle = 'completed'
} catch (error) {
  result.lifecycle = 'failed'; result.error = error.stack ?? String(error); process.exitCode = 1
} finally {
  restoreWrites()
  if (server) {
    try { await stopServer() } catch (error) { result.cleanup_error = error.stack ?? String(error); process.exitCode = 1 }
  }
  result.completed_at = new Date().toISOString()
  for (const [file, key] of [[serverLog, 'server_log_sha256'], [commandLog, 'command_log_sha256']]) if (existsSync(file)) result[key] = sha(readFileSync(file))
  writeBenchmarkResult(resultPath, result)
  console.log(JSON.stringify({ result: resultPath, passed: result.passed, checks: Object.keys(result.checks).length, error: result.error }))
}

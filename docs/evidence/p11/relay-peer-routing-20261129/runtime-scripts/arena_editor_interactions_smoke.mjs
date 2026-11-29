/** Arena view controls and retry of saved review submissions on Paper/Folia. */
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
const names = ['SgArenaView', 'SgArenaPeer'], owners = names.map(offlinePlayerUuid)
const recordPath = (domain = 'arena', who = 0) => join(data, 'player-state', owners[who], `${domain}.state`)
const recordHash = (domain = 'arena', who = 0) => sha(readFileSync(recordPath(domain, who)))
const result = { phase: 'P7 arena view controls and review retry', kind: args.kind, lifecycle: 'running', passed: false,
  started_at: new Date().toISOString(), checks: {}, lifecycles: [], owners, checkpoints: {}, views: {},
  script_sha256: sha(readFileSync(fileURLToPath(import.meta.url))), plugin_sha256: sha(readFileSync(pluginJar)),
  server_sha256: sha(readFileSync(serverJar)), scope: 'Two non-operator offline clients on a shared Linux host. '
    + 'Rulesets are created using player menus and commands; no prepared player state. No review approval or publication. '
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
function captureView(name, bot) { result.views[name] = bot.currentWindow.slots.slice(0, bot.currentWindow.inventoryStart).map(inventoryItemText) }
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
  await sleep(260) // Respect the unchanged worker admission rate.
  const before = bot.contents, messages = bot.messages.length
  const title = JSON.stringify(bot.currentWindow?.title), who = names.indexOf(bot.username)
  const mutation = title.includes('竞技规则集编辑器') && slot >= 2 && slot <= 24 && ![3, 4].includes(slot)
    || title.includes('竞技地图编辑器') && [10, 11, 12, 13, 14, 19, 20, 21, 22, 23, 28, 29, 30, 31, 32, 36, 37, 38, 39].includes(slot)
  const prior = !expected && mutation ? recordHash('arena', who) : null
  appendFileSync(commandLog, `${bot.username} > slot ${slot}\n`)
  await bot.clickWindow(slot, 0, 0)
  await until(() => expected ? bot.messages.slice(messages).some(text => text.includes(expected))
    : mutation ? recordHash('arena', who) !== prior || bot.messages.length > messages : bot.contents > before, expected ?? `slot ${slot}`)
  // A durable checkpoint precedes the player callback and its inventory packet.
  await sleep(140)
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
assert.ok(['all', 'view', 'submit'].includes(args.scenario))
result.scenario = args.scenario
const pendingDirectory = join(data, 'arena-reviews', 'pending')
const views = bot => bot.currentWindow.slots.slice(0, bot.currentWindow.inventoryStart).map(inventoryItemText)
function observation(domain) {
  const file = recordPath(domain), stat = statSync(file, { bigint: true })
  return { sha256: sha(readFileSync(file)), inode: String(stat.ino), mtime_ns: String(stat.mtimeNs), ctime_ns: String(stat.ctimeNs), bytes: Number(stat.size) }
}
function info(domain = 'arena') {
  const bytes = readFileSync(recordPath(domain)), payload = bytes.subarray(0, -32)
  assert.equal(sha(payload), bytes.subarray(-32).toString('hex'))
  let offset = 24
  const utf = () => { const n = payload.readUInt16BE(offset); offset += 2; const value = payload.subarray(offset, offset + n).toString(); offset += n; return value }
  assert.equal(utf(), domain); const count = payload.readInt32BE(offset); offset += 4
  const map = new Map()
  for (let i = 0; i < count; i++) { const key = utf(), n = payload.readInt32BE(offset); offset += 4; map.set(key, payload.subarray(offset, offset + n)); offset += n }
  assert.equal(offset, payload.length)
  const encoded = map.get(`${domain}-editor-checkpoint-v1`)
  offset = 24
  const undo = encoded.readInt32BE(offset); offset += 4
  const text = () => { const n = encoded.readInt32BE(offset); offset += 4; const value = encoded.subarray(offset, offset + n).toString(); offset += n; return value }
  const saved = JSON.parse(text()), draft = JSON.parse(text()), preview = encoded[offset++] ? text() : null
  const history = Array.from({ length: undo }, () => JSON.parse(text()))
  assert.equal(offset, encoded.length)
  return { saved, draft, preview, history }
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
const observeFile = file => {
  const bytes = readFileSync(file), stat = statSync(file, { bigint: true })
  return { sha256: sha(bytes), inode: String(stat.ino), mtime_ns: String(stat.mtimeNs), ctime_ns: String(stat.ctimeNs), bytes: Number(stat.size) }
}
const pendingFiles = () => readdirSync(pendingDirectory).filter(n => n.endsWith('.submission')).sort()
const pendingObservations = () => Object.fromEntries(pendingFiles().map(n => [n, observeFile(join(pendingDirectory, n))]))
async function viewScenario(owner) {
  await open(owner, 'arena', '竞技规则集编辑器')
  for (const [name, slot] of [['blank-0', 0], ['blank-1', 1], ['blank-3', 3], ['rule-info', 4], ['empty-undo', 20]])
    await viewAction(owner, 'arena', name, slot)
  denyWrites()
  try {
    await viewAction(owner, 'arena', 'denied-blank', 0)
    check('non_editing_clicks_do_not_write_or_fail', result.view_actions.every(a => JSON.stringify(a.before) === JSON.stringify(a.after) && !a.messages.some(m => m.includes('操作未应用'))))
    for (const [name, slot] of [['denied-info', 4], ['denied-empty-undo', 20], ['denied-current-format', 24], ['denied-open-map', 26], ['denied-map-blank', 2], ['denied-map-undo', 37]])
      await viewAction(owner, 'arena', name, slot)
    for (let i = 0; i < 9; i++) await viewAction(owner, 'arena', `denied-west-${i}`, 0)
    for (let i = 0; i < 9; i++) await viewAction(owner, 'arena', `denied-north-${i}`, 1)
    for (const [name, slot] of [['denied-outside-cell', 10], ['denied-next-tool', 26], ['denied-previous-tool', 24],
      ['denied-palette', 35], ['denied-palette-prev', 45], ['denied-palette-next', 53], ['denied-palette-info', 49],
      ['denied-palette-empty', 44], ['denied-palette-back', 48], ['denied-rule-back', 41], ['denied-close', 25]])
      await viewAction(owner, 'arena', name, slot)
  } finally { restoreWrites() }
  check('all_view_controls_work_under_denied_storage', result.view_actions.every(a => JSON.stringify(a.before) === JSON.stringify(a.after) && !a.messages.some(m => m.includes('操作未应用'))))
  await open(owner, 'arena', '竞技规则集编辑器')
  await deniedClick(owner, 'arena', 11, 'failed_dimension_keeps_view_and_draft')
  await click(owner, 11); capture('width-edited', 'arena')
  check('dimension_retry_applies_once', info().draft.width === 17 && info().history.length === 1)
  await click(owner, 20)
  await click(owner, 8)
  await deniedClick(owner, 'arena', 19, 'failed_preview_has_no_success_message', '规则预览')
  await click(owner, 19, '规则预览'); capture('preview-before-noops', 'arena')
  await viewAction(owner, 'arena', 'bounded-controlled-threshold', 8)
  check('unchanged_threshold_preserves_preview_without_write', info().preview !== null && result.view_actions.at(-1).before.sha256 === result.view_actions.at(-1).after.sha256)
  await click(owner, 26)
  await deniedClick(owner, 'arena', 10, 'failed_map_edit_keeps_view_and_tool')
  await click(owner, 10); capture('map-edited', 'arena')
  check('map_retry_adds_obstacle_once', info().draft.layout.obstacles.some(c => c.x === 6 && c.y === 7))
  await deniedClick(owner, 'arena', 37, 'failed_map_undo_keeps_history')
  await click(owner, 37)
  await click(owner, 35); await click(owner, 2)
  await deniedClick(owner, 'arena', 22, 'failed_spawn_move_keeps_selected_slot')
  await click(owner, 22); capture('spawn-moved', 'arena')
  check('spawn_retry_moves_selected_slot_once', info().draft.layout.teams.find(t => t.id === 'red').spawns[0].x === 1)
  await viewAction(owner, 'arena', 'same-spawn-cell', 22)
  await viewAction(owner, 'arena', 'outside-after-spawn', 10)
  await click(owner, 36, '规则预览')
  await deniedClick(owner, 'arena', 38, 'failed_map_save_keeps_preview', '竞技规则集已保存')
  await click(owner, 38, '竞技规则集已保存'); capture('view-saved', 'arena')
  check('map_save_commits_current_spawn', info().saved.layout.teams.find(t => t.id === 'red').spawns[0].x === 1 && info().history.length === 0)
}
async function failReview(owner, name, slot) {
  const before = observation('arena'), messages = owner.messages.length, queue = pendingObservations()
  const mode = statSync(pendingDirectory).mode & 0o777
  chmodSync(pendingDirectory, 0o500)
  try {
    await click(owner, slot, '竞技规则集已保存到玩家数据')
    await until(() => owner.messages.slice(messages).some(m => m.includes('操作未应用') || m.includes('提交审核失败')), 'review fault')
  } finally { chmodSync(pendingDirectory, mode) }
  const after = observation('arena'), replies = owner.messages.slice(messages)
  result.submission_failures.push({ name, before, after, messages: replies, queue_before: queue, queue_after: pendingObservations() })
  capture(name, 'arena')
  check(`${name}_commits_local_save_only`, before.sha256 !== after.sha256 && JSON.stringify(info().saved) === JSON.stringify(info().draft)
    && info().preview === null && info().history.length === 0 && JSON.stringify(queue) === JSON.stringify(pendingObservations()))
}
async function submitScenario(owner) {
  await open(owner, 'arena', '竞技规则集编辑器')
  await click(owner, 21); await click(owner, 19, '规则预览'); capture('before-review-fault', 'arena')
  await failReview(owner, 'saved-before-review-retry', 23)
  let before = observation('arena'), messages = owner.messages.length
  await click(owner, 23)
  check('saved_review_can_retry_without_repreview', owner.messages.slice(messages).some(m => m.includes('规则集已提交审核'))
    && pendingFiles().length === 1 && JSON.stringify(before) === JSON.stringify(observation('arena')))
  capture('review-submitted', 'arena')
  result.queue_snapshots.first = pendingObservations()
  before = observation('arena'); const queue = pendingObservations()
  await click(owner, 23, '规则集已提交审核')
  check('repeat_review_submission_is_idempotent', JSON.stringify(before) === JSON.stringify(observation('arena')) && JSON.stringify(queue) === JSON.stringify(pendingObservations()))
  const catalog = join(data, 'published-designs'), catalogMode = statSync(catalog).mode & 0o777
  messages = owner.messages.length; chmodSync(catalog, 0)
  try { await click(owner, 23) } finally { chmodSync(catalog, catalogMode) }
  const replies = owner.messages.slice(messages)
  result.review_gates.push({ name: 'catalog-unavailable', before, after: observation('arena'), messages: replies,
    queue_before: queue, queue_after: pendingObservations() })
  check('saved_retry_rechecks_authoritative_catalog', replies.some(m => m.includes('竞技规则集操作未应用'))
    && !replies.some(m => m.includes('规则集已提交审核')) && JSON.stringify(before) === JSON.stringify(observation('arena'))
    && JSON.stringify(queue) === JSON.stringify(pendingObservations()))
  await click(owner, 21); capture('unpreviewed-draft', 'arena')
  before = observation('arena')
  await click(owner, 23, 'Preview the current arena ruleset before saving')
  check('dirty_rules_still_require_preview', JSON.stringify(before) === JSON.stringify(observation('arena')) && pendingFiles().length === 1)
  await click(owner, 19, '规则预览')
  await deniedClick(owner, 'arena', 23, 'save_failure_does_not_submit_review', '竞技规则集已保存')
  check('save_failure_does_not_add_pending_candidate', pendingFiles().length === 1)
  await click(owner, 23, '规则集已提交审核'); capture('second-review-submitted', 'arena')
  check('successful_new_candidate_saves_and_submits', pendingFiles().length === 2)
  await click(owner, 21); await click(owner, 19, '规则预览')
  await failReview(owner, 'saved-before-crash', 23)
  check('partial_submission_failure_reports_saved_state', result.submission_failures.every(f => f.messages.some(m => m.includes('规则集已保存，但提交审核失败'))
    && !f.messages.some(m => m.includes('竞技规则集操作未应用'))))
}
try {
  mkdirSync(data, { recursive: true }); mkdirSync(join(directory, 'checkpoints')); mkdirSync(pendingDirectory, { recursive: true })
  copyFileSync(resolve(args.eula), join(directory, 'eula.txt'))
  for (const name of ['cache', 'libraries', 'versions']) cpSync(join(runtime, name), join(directory, name), { recursive: true })
  mkdirSync(join(directory, 'config')); copyFileSync(join(runtime, 'config', 'paper-global.yml'), join(directory, 'config', 'paper-global.yml'))
  copyFileSync(pluginJar, join(directory, 'plugins', 'StarGenesis.jar'))
  writeFileSync(join(data, 'config.yml'), 'config-version: 1\nintegrations:\n  allow-real-settlement: false\n')
  const socket = net.createServer(); await new Promise(r => socket.listen(0, '127.0.0.1', r)); port = socket.address().port; await new Promise(r => socket.close(r))
  writeFileSync(join(directory, 'server.properties'), ['server-ip=127.0.0.1', `server-port=${port}`, 'online-mode=false', 'enable-rcon=false', 'view-distance=2', 'simulation-distance=2', 'spawn-protection=0', 'max-players=4', 'level-type=minecraft:flat', 'generate-structures=false', 'generator-settings={"layers":[{"block":"minecraft:bedrock","height":1}],"biome":"minecraft:plains"}', ''].join('\n'))
  if (args.kind === 'folia') writeFileSync(join(directory, 'config', 'folia-global.yml'), '_version: 1\nthreaded-regions:\n  threads: 2\n')
  result.view_actions = []; result.mutation_failures = []; result.submission_failures = []; result.queue_snapshots = {}; result.review_gates = []
  await startServer(); let owner = bots[0]
  for (let i = 0; i < bots.length; i++) {
    await open(bots[i], 'arena', '竞技规则集编辑器')
    if (i === 0) {
      const before = observation('arena'), messages = owner.messages.length
      await click(owner, 23, 'Preview the current arena ruleset before saving')
      result.review_gates.push({ name: 'never-saved', before, after: observation('arena'), messages: owner.messages.slice(messages) })
      check('new_unsaved_rules_cannot_bypass_preview', JSON.stringify(before) === JSON.stringify(observation('arena')) && pendingFiles().length === 0)
    }
    await click(bots[i], 19, '规则预览'); await click(bots[i], 22, '竞技规则集已保存')
    capture(`initial-${i}`, 'arena', i)
  }
  const peer = recordHash('arena', 1)
  if (args.scenario !== 'submit') await viewScenario(owner)
  if (args.scenario !== 'view') await submitScenario(owner)
  check('all_observed_view_actions_preserve_file_metadata', result.view_actions.every(a => JSON.stringify(a.before) === JSON.stringify(a.after)))
  check('peer_rules_are_unchanged', recordHash('arena', 1) === peer)
  const beforeCrash = recordHash('arena'), queue = pendingObservations()
  capture('before-crash', 'arena')
  await stopServer(true); await startServer(); owner = bots[0]
  await open(owner, 'arena', '竞技规则集编辑器'); capture('recovered', 'arena')
  check('committed_editor_and_pending_reviews_survive_crash', beforeCrash === recordHash('arena') && JSON.stringify(queue) === JSON.stringify(pendingObservations()))
  if (args.scenario !== 'view') {
    await click(owner, 26)
    const before = observation('arena')
    await click(owner, 39, '规则集已提交审核')
    check('map_submission_after_restart_uses_saved_rules_without_preview', pendingFiles().length === 3 && JSON.stringify(before) === JSON.stringify(observation('arena')))
    capture('final', 'arena'); result.queue_snapshots.final = pendingObservations()
    for (const name of pendingFiles()) copyFileSync(join(pendingDirectory, name), join(directory, 'checkpoints', name))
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

/** Private assembly navigation, unchanged progress, denied mutation retry and owned-process recovery. */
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
  kind: { type: 'string' }, java: { type: 'string' }, 'server-jar': { type: 'string' },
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
const names = ['SgAssemblyOwner', 'SgAssemblyPeer'], owners = names.map(offlinePlayerUuid)
const recordPath = (domain = 'assembly', who = 0) => join(data, 'player-state', owners[who], `${domain}.state`)
const recordHash = (domain = 'assembly', who = 0) => sha(readFileSync(recordPath(domain, who)))
const result = { phase: 'P2 assembly navigation and mutation retry', kind: args.kind, lifecycle: 'running', passed: false,
  started_at: new Date().toISOString(), checks: {}, lifecycles: [], owners, checkpoints: {}, views: {},
  script_sha256: sha(readFileSync(fileURLToPath(import.meta.url))), plugin_sha256: sha(readFileSync(pluginJar)),
  server_sha256: sha(readFileSync(serverJar)), scope: 'Two non-operator offline clients on a shared Linux host. '
    + 'Blueprints are created and saved using actual player menus; no prepared player state. '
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
    await waitForBenchmarkBot(bot, name)
    assert.equal(bot.player.uuid, offlinePlayerUuid(name))
  }
}
async function stopServer(kill = false) {
  closing = true
  if (kill && monitor && !monitor.isClosed()) {
    check('clients_online_at_assembly_crash', bots.length === 2 && bots.every(b => !b._client.ended))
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
function observation() {
  const file = recordPath(), stat = statSync(file, { bigint: true })
  return { sha256: sha(readFileSync(file)), inode: String(stat.ino), mtime_ns: String(stat.mtimeNs),
    ctime_ns: String(stat.ctimeNs), bytes: Number(stat.size) }
}
async function viewAction(bot, name, slot, expected) {
  const before = observation(), messages = bot.messages.length
  appendFileSync(commandLog, `${bot.username} > ${name} slot ${slot}\n`)
  await bot.clickWindow(slot, 0, 0)
  if (expected) await until(() => expected() || bot.messages.slice(messages).some(m => m.includes('装配步骤未完成')), name)
  await sleep(150)
  const after = observation()
  result.view_actions.push({ name, slot, before, after, messages: bot.messages.slice(messages),
    view: bot.currentWindow ? bot.currentWindow.slots.slice(0, 54).map(inventoryItemText) : null })
  writeBenchmarkResult(resultPath, result)
  return before.sha256 === after.sha256 && before.inode === after.inode && before.mtime_ns === after.mtime_ns
}
function denyWrites() {
  assert.equal(deniedMode, undefined)
  deniedMode = statSync(dirname(recordPath())).mode & 0o777
  chmodSync(dirname(recordPath()), 0o500)
}
async function deniedMutation(bot, slot, label) {
  const before = observation(), view = bot.currentWindow.slots.slice(0, 54).map(inventoryItemText)
  denyWrites()
  try { await click(bot, slot, '无法保存或读取玩家状态') } finally { restoreWrites() }
  const after = observation(), afterView = bot.currentWindow.slots.slice(0, 54).map(inventoryItemText)
  result.mutation_failures.push({ name: label, slot, before, after, view, after_view: afterView })
  check(label, JSON.stringify(after) === JSON.stringify(before) && JSON.stringify(view) === JSON.stringify(afterView))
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
    await open(bots[i], 'blueprint', '星舰蓝图编辑器')
    if (i === 0) await click(bots[i], 23)
    await click(bots[i], 52, '蓝图预览'); await click(bots[i], 53, '蓝图已验证并保存')
    capture(`blueprint-${i}`, 'blueprint', i)
    await open(bots[i], 'assemble', '蓝图虚拟装配台'); capture(`assembly-${i}`, 'assembly', i)
  }
  const peerHash = recordHash('assembly', 1), blueprintHash = recordHash('blueprint')
  check('two_non_operator_players_have_private_assembly', textAt(owner, 49).includes('0/2') && textAt(bots[1], 49).includes('0/1'))
  await viewAction(owner, 'writable-layer-up', 46, () => textAt(owner, 45).includes('下层 z=0'))
  await viewAction(owner, 'writable-layer-down', 45, () => textAt(owner, 45).includes('下层 z=-1'))
  await viewAction(owner, 'writable-status', 49)
  await viewAction(owner, 'writable-empty-toolbar', 47)
  await viewAction(owner, 'writable-wrong-cell', 0)
  denyWrites()
  try {
    await viewAction(owner, 'denied-layer-up', 46, () => textAt(owner, 45).includes('下层 z=0'))
    captureView('denied-navigation', owner)
    check('navigation_remains_available_when_storage_is_read_only', textAt(owner, 45).includes('下层 z=0') && !result.view_actions.at(-1).messages.some(m => m.includes('装配步骤未完成')))
    await viewAction(owner, 'denied-layer-down', 45, () => textAt(owner, 45).includes('下层 z=-1'))
    await viewAction(owner, 'denied-status', 49)
    await viewAction(owner, 'denied-details', 52)
    await viewAction(owner, 'denied-empty-toolbar', 48)
    await viewAction(owner, 'denied-wrong-cell', 0)
    await viewAction(owner, 'denied-close', 53, () => !owner.currentWindow)
    check('close_and_hints_do_not_report_storage_errors', !owner.currentWindow && result.view_actions.every(a => !a.messages.some(m => m.includes('装配步骤未完成'))))
    await open(owner, 'assemble', '蓝图虚拟装配台')
    check('existing_progress_opens_with_read_only_storage', textAt(owner, 49).includes('0/2'))
  } finally { restoreWrites() }
  check('view_actions_never_replace_or_rewrite_the_record', result.view_actions.every(a => JSON.stringify(a.before) === JSON.stringify(a.after)))
  // Exercise both layer bounds, including repeated clicks at the bounds.
  for (let i = 0; i < 17; i++) await viewAction(owner, `lower-bound-${i}`, 45)
  check('lower_layer_bound_is_stable', textAt(owner, 45).includes('下层 z=-16') && textAt(owner, 46).includes('上层 z=-15'))
  for (let i = 0; i < 33; i++) await viewAction(owner, `upper-bound-${i}`, 46)
  check('upper_layer_bound_is_stable', textAt(owner, 45).includes('下层 z=15') && textAt(owner, 46).includes('上层 z=16'))
  for (let i = 0; i < 16; i++) await viewAction(owner, `return-to-target-${i}`, 45)
  check('bound_navigation_keeps_progress_bytes_and_file_metadata', result.view_actions.every(a => JSON.stringify(a.before) === JSON.stringify(a.after)))
  await deniedMutation(owner, 22, 'failed_placement_keeps_progress_and_view')
  await click(owner, 22, '已装配 1/2'); capture('placed-core', 'assembly')
  check('placement_retry_commits_one_component', textAt(owner, 49).includes('1/2'))
  await viewAction(owner, 'view-before-failed-restart', 46)
  await deniedMutation(owner, 51, 'failed_restart_keeps_progress_and_view')
  await click(owner, 51, '已从蓝图核心重新开始'); capture('restarted', 'assembly')
  check('restart_retry_returns_to_zero', textAt(owner, 49).includes('0/2'))
  await click(owner, 22, '已装配 1/2'); capture('before-crash', 'assembly')
  const beforeCrash = recordHash()
  await viewAction(owner, 'uncommitted-view-before-crash', 46)
  await stopServer(true); await startServer(); owner = bots[0]
  await open(owner, 'assemble', '蓝图虚拟装配台'); capture('recovered', 'assembly')
  captureView('recovered', owner)
  check('crash_recovers_only_committed_progress_and_centers_next', recordHash() === beforeCrash && textAt(owner, 49).includes('1/2') && textAt(owner, 22).includes('下一组件') && textAt(owner, 45).includes('下层 z=-1'))
  await click(owner, 22, '虚拟装配完成'); capture('completed', 'assembly')
  check('completion_counts_all_components_and_connections', textAt(owner, 49).includes('2/2') && textAt(owner, 49).includes('已形成连接 1'))
  await viewAction(owner, 'completed-cell', 22)
  await viewAction(owner, 'completed-close', 53, () => !owner.currentWindow)
  check('completion_and_close_do_not_rewrite_progress', result.view_actions.every(a => JSON.stringify(a.before) === JSON.stringify(a.after)))
  check('assembly_keeps_peer_and_saved_blueprint_unchanged', recordHash('assembly', 1) === peerHash && recordHash('blueprint') === blueprintHash)
  // A new saved shape still requires an explicit reset of the bound assembly.
  await open(owner, 'blueprint', '星舰蓝图编辑器'); await click(owner, 22); await click(owner, 49)
  await click(owner, 52, '蓝图预览'); await click(owner, 53, '蓝图已验证并保存')
  capture('blueprint-updated', 'blueprint')
  if (owner.currentWindow) owner.closeWindow(owner.currentWindow)
  await command(owner, 'assemble', '保存的蓝图已变化')
  check('new_saved_blueprint_requires_explicit_restart', !owner.currentWindow)
  await open(owner, 'assemble reset', '蓝图虚拟装配台'); capture('new-blueprint-reset', 'assembly')
  check('explicit_reset_binds_the_new_saved_blueprint', textAt(owner, 49).includes('0/2'))
  await click(owner, 22, '已装配 1/2'); await click(owner, 22, '虚拟装配完成'); capture('new-blueprint-completed', 'assembly')
  check('new_blueprint_can_complete_after_reset', textAt(owner, 49).includes('2/2'))
  check('real_settlement_remains_disabled', /allow-real-settlement: false/.test(readFileSync(join(data, 'config.yml'), 'utf8')))
  await stopServer()
  check('owned_lifecycles_exit', result.lifecycles.length === 2 && result.lifecycles[0].signal === 'SIGKILL' && result.lifecycles[1].exit_code === 0)
  result.passed = true; result.lifecycle = 'completed'
} catch (error) {
  result.lifecycle = 'failed'; result.error = error.stack ?? String(error)
  process.exitCode = 1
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

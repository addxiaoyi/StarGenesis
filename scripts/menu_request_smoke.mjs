/** Cross-feature pending menu order on isolated Paper/Folia. Queue gates never replace storage or menu handlers. */
import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { createHash } from 'node:crypto'
import { appendFileSync, copyFileSync, cpSync, existsSync, mkdirSync, readFileSync, readdirSync, writeFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import net from 'node:net'
import { join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { parseArgs } from 'node:util'
import { captureBenchmarkServerIo, cleanupBenchmarkResources, monitorBenchmarkBot, waitForBenchmarkBot, writeBenchmarkResult } from './server_benchmark.mjs'
import { buildMenuRequestFixture } from './menu_request_fixture.mjs'
import { inventoryItemText, offlinePlayerUuid } from './protocol_proxy_smoke_helpers.mjs'

const { values: args } = parseArgs({ options: {
  kind: { type: 'string' }, java: { type: 'string' }, 'server-jar': { type: 'string' },
  'plugin-jar': { type: 'string' }, 'runtime-directory': { type: 'string' }, directory: { type: 'string' },
  baseline: { type: 'boolean', default: false }, result: { type: 'string' }, eula: { type: 'string' },
  'client-module-directory': { type: 'string', default: '.work/arena-e2e' }
} })
for (const key of ['kind', 'java', 'server-jar', 'plugin-jar', 'runtime-directory', 'directory', 'result', 'eula']) assert.ok(args[key], `Missing --${key}`)
assert.ok(['paper', 'folia'].includes(args.kind))
assert.match(readFileSync(resolve(args.eula), 'utf8'), /^eula=true\s*$/m)
const directory = resolve(args.directory), runtime = resolve(args['runtime-directory']), resultPath = resolve(args.result)
assert.ok(!existsSync(directory) || readdirSync(directory).length === 0, 'Use an empty test directory')
const java = resolve(args.java), pluginJar = resolve(args['plugin-jar']), serverJar = resolve(args['server-jar'])
const data = join(directory, 'plugins', 'StarGenesis'), serverLog = join(directory, 'server.log'), commandLog = join(directory, 'commands.log')
const require = createRequire(join(resolve(args['client-module-directory']), 'package.json'))
const { createBot } = require('mineflayer'), sha = bytes => createHash('sha256').update(bytes).digest('hex')
const names = ['SgMenuOwner', 'SgMenuPeer'], owners = names.map(offlinePlayerUuid)
const result = { phase: 'P11 shared menu request identity', baseline: args.baseline, kind: args.kind, lifecycle: 'running', passed: false,
  started_at: new Date().toISOString(), checks: {}, lifecycles: [], owners, fences: {}, windows: [], cursor_updates: 0,
  script_sha256: sha(readFileSync(fileURLToPath(import.meta.url))), plugin_sha256: sha(readFileSync(pluginJar)), server_sha256: sha(readFileSync(serverJar)),
  scope: 'Two non-operator offline clients on disposable loopback servers. Console-only fixture gates production worker queues for at most 15 seconds and dispatches real player commands on their owning scheduler. No filesystem operation or production callback is replaced. Tests ordering, not dedicated-hardware performance or human acceptance.' }
const sleep = ms => new Promise(r => setTimeout(r, ms))
let server, monitor, bots = [], output = '', closing = false, failure, port, sequence = 0
function fail(error) { if (!closing) failure ??= error }
function check(name, condition = true, regression = false) {
  result.checks[name] = Boolean(condition); writeBenchmarkResult(resultPath, result)
  if (!args.baseline || !regression) assert.ok(condition, name)
}
async function until(predicate, label, timeout = 20000) {
  const deadline = Date.now() + timeout
  while (!predicate()) {
    if (failure) throw failure
    if (server && (server.exitCode !== null || server.signalCode !== null)) throw new Error(`Server exited: ${label}`)
    if (Date.now() > deadline) throw new Error(`Timeout ${label}; ${JSON.stringify(bots.map(b => b.messages.slice(-5)))}`)
    await sleep(30)
  }
}
const title = bot => JSON.stringify(bot.currentWindow?.title ?? '')
function consoleCommand(text) { appendFileSync(commandLog, `CONSOLE > menurequest ${text}\n`); server.stdin.write(`menurequest ${text}\n`) }
async function dispatch(command, bot = bots[0]) {
  const label = `dispatch-${++sequence}`; consoleCommand(`dispatch ${label} ${bot.player.uuid} ${command}`)
  await until(() => output.includes(`SGMENUREQUEST DISPATCHED ${label}\n`), label)
}
async function hold(label, domain) {
  consoleCommand(`hold ${label} ${domain}`); await until(() => output.includes(`SGMENUREQUEST HELD ${label} `), label)
}
async function release(label) {
  consoleCommand(`release ${label}`); await until(() => output.includes(`SGMENUREQUEST RELEASED ${label}\n`), label)
}
async function fence(label, domain, bot = bots[0]) {
  consoleCommand(`fence ${label} ${bot.player.uuid} ${domain}`)
  const pattern = new RegExp(`SGMENUREQUEST FENCE ${label} title=(\\S+) busy=(\\S+) owned=(\\S+)`)
  await until(() => pattern.test(output), label)
  const match = output.match(pattern)
  const value = { title: Buffer.from(match[1], 'base64').toString(), busy: match[2], owned: match[3] === 'true' }
  result.fences[label] = value; assert.ok(value.owned)
  await sleep(100) // Let already-sent inventory packets arrive before inspecting the client.
  return value
}
async function close() {
  const label = `close-${++sequence}`; consoleCommand(`close ${label} ${owners[0]}`)
  await until(() => output.includes(`SGMENUREQUEST CLOSED ${label}\n`), label)
  await until(() => !bots[0].currentWindow, label)
}
async function open(command, expected) {
  await close(); await dispatch(command); await until(() => title(bots[0]).includes(expected) && bots[0].currentWindow.slots.some(Boolean), command)
}
async function tap(slot) {
  appendFileSync(commandLog, `${names[0]} > slot ${slot}\n`)
  await bots[0].clickWindow(slot, 0, 0); await sleep(150)
}
async function pair(label, older, newer, newestFirst = false) {
  await close(); const before = bots[0].windows
  await hold(`${label}-old`, older[0]); await hold(`${label}-new`, newer[0])
  await dispatch(older[1]); await dispatch(newer[1])
  check(`${label}_both_pending`, bots[0].windows === before && !bots[0].currentWindow)
  if (newestFirst) {
    await release(`${label}-new`); await fence(`${label}-first`, newer[0])
    check(`${label}_newer_opens_first`, title(bots[0]).includes(newer[2]), true)
    await release(`${label}-old`); await fence(`${label}-last`, older[0])
  } else {
    await release(`${label}-old`); await fence(`${label}-first`, older[0])
    check(`${label}_older_suppressed_while_new_pending`, bots[0].windows === before && !bots[0].currentWindow, true)
    await release(`${label}-new`); await fence(`${label}-last`, newer[0])
  }
  check(`${label}_final_is_newest`, title(bots[0]).includes(newer[2]), true)
  check(`${label}_one_window_only`, bots[0].windows === before + 1, true)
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
    bots.push(bot); bot.messages = []; bot.components = []; bot.windows = 0; bot.contents = 0
    monitorBenchmarkBot(bot, name, { events: [] }, () => closing, fail)
    bot.on('messagestr', message => { bot.messages.push(message); appendFileSync(commandLog, `${name} < ${message}\n`) })
    bot.on('message', message => bot.components.push(message.json))
    bot.on('windowOpen', () => { bot.windows++; result.windows.push({ owner: bot.player.uuid, title: title(bot), at: new Date().toISOString() }) }); bot._client.on('window_items', () => bot.contents++); bot._client.on('set_slot', () => bot.contents++)
    // Apply the actual carried item; cancelled menu clicks cannot leave optimistic cursor state.
    const Item = require('prismarine-item')(bot.registry)
    bot._client.on('window_items', packet => {
      const window = packet.windowId === 0 ? bot.inventory : bot.currentWindow
      if (window?.id === packet.windowId) { window.selectedItem = Item.fromNotch(packet.carriedItem); result.cursor_updates++ }
    })
    bot._client.on('set_cursor_item', packet => {
      const window = bot.currentWindow ?? bot.inventory
      window.selectedItem = Item.fromNotch(packet.contents); result.cursor_updates++
    })
    await waitForBenchmarkBot(bot, name)
    assert.equal(bot.player.uuid, offlinePlayerUuid(name))
  }
}
async function stopServer(kill = false) {
  closing = true
  if (kill && monitor && !monitor.isClosed()) {
    check('clients_online_at_chip_crash', bots.length === 2 && bots.every(b => !b._client.ended))
    server.kill('SIGKILL'); await Promise.race([monitor.completion, sleep(10000)])
    assert.ok(monitor.isClosed()); assert.equal(server.signalCode, 'SIGKILL')
  }
  const errors = await cleanupBenchmarkResources(bots, server, monitor)
  if (server && monitor && !monitor.isClosed()) { server.kill('SIGKILL'); await Promise.race([monitor.completion, sleep(5000)]) }
  assert.deepEqual(errors, []); if (server && !kill) assert.equal(server.exitCode, 0)
  bots = []; server = null; monitor = null
}
try {
  mkdirSync(data, { recursive: true }); copyFileSync(resolve(args.eula), join(directory, 'eula.txt'))
  for (const name of ['cache', 'libraries', 'versions']) cpSync(join(runtime, name), join(directory, name), { recursive: true })
  mkdirSync(join(directory, 'config')); copyFileSync(join(runtime, 'config', 'paper-global.yml'), join(directory, 'config', 'paper-global.yml'))
  copyFileSync(pluginJar, join(directory, 'plugins', 'StarGenesis.jar'))
  result.fixture = buildMenuRequestFixture({ java, pluginJar, runtime, directory })
  copyFileSync(result.fixture.path, join(directory, 'plugins', 'SgMenuRequestFixture.jar'))
  writeFileSync(join(data, 'config.yml'), 'config-version: 1\nintegrations:\n  allow-real-settlement: false\n')
  writeFileSync(join(directory, 'ops.json'), '[]\n')
  const socket = net.createServer(); await new Promise(r => socket.listen(0, '127.0.0.1', r)); port = socket.address().port; await new Promise(r => socket.close(r))
  writeFileSync(join(directory, 'server.properties'), ['server-ip=127.0.0.1', `server-port=${port}`, 'online-mode=false', 'enable-rcon=false', 'view-distance=2', 'simulation-distance=2', 'spawn-protection=0', 'max-players=4', 'level-type=minecraft:flat', 'generate-structures=false', 'generator-settings={"layers":[{"block":"minecraft:bedrock","height":1}],"biome":"minecraft:plains"}', ''].join('\n'))
  if (args.kind === 'folia') writeFileSync(join(directory, 'config', 'folia-global.yml'), '_version: 1\nthreaded-regions:\n  threads: 2\n')
  await startServer()
  const domains = [
    ['program', 'program', '有限行为图编辑器'], ['blueprint', 'blueprint', '星舰蓝图编辑器'],
    ['laboratory', 'lab', '创世实验室'], ['ecology', 'ecosystem', '封闭生态实验室'],
    ['protocol', 'protocol', '协议芯片'], ['arena', 'arena', '竞技规则集编辑器'],
    ['shared', 'ecosystem share menu', '共享生态组'], ['factory', 'factory org menu', '工厂组织名册']
  ]
  for (let i = 0; i < domains.length; i++) {
    const old = domains[i], next = domains[(i + 1) % domains.length]
    await pair(`forward-${i}`, old, next)
    await pair(`reverse-${i}`, next, old)
  }
  await pair('new-first-personal', domains[0], domains[1], true)
  await pair('new-first-shared', domains[6], domains[7], true)
  // A shared worker processes same-domain requests FIFO; only the last may open.
  await close(); const sameBefore = bots[0].windows
  await hold('same-domain', 'program'); await dispatch('program'); await dispatch('program')
  await release('same-domain'); await fence('same-domain-done', 'program')
  check('same_domain_opens_once', bots[0].windows === sameBefore + 1 && title(bots[0]).includes('有限行为图编辑器'))
  // Save a real program and carry one open identity from saved-program load into laboratory debug creation.
  let messages = bots[0].messages.length
  await tap(51); await until(() => bots[0].messages.slice(messages).some(t => t.includes('编译成功')), 'program preview')
  messages = bots[0].messages.length
  await tap(52); await until(() => bots[0].messages.slice(messages).some(t => t.includes('行为图已编译验证并保存')), 'program save')
  await open('program debug', '行为图单步调试器'); check('debug_two_stage_opens')
  await close(); const debugBefore = bots[0].windows
  await hold('debug-lab', 'laboratory'); await dispatch('program debug'); await fence('debug-program-read', 'program')
  await hold('debug-new-blueprint', 'blueprint'); await dispatch('blueprint')
  await release('debug-lab'); await fence('debug-old-done', 'laboratory')
  check('debug_second_stage_cannot_open_before_newer', bots[0].windows === debugBefore && !bots[0].currentWindow, true)
  await release('debug-new-blueprint'); await fence('debug-new-done', 'blueprint')
  check('debug_superseded_by_blueprint', title(bots[0]).includes('星舰蓝图编辑器'), true)
  await pair('program-export', ['program', 'program export fixture:export 1.0.0 private', '确认导出已保存设计'], domains[1])
  await pair('new-export', domains[1], ['program', 'program export fixture:export 1.0.0 private', '确认导出已保存设计'])
  // Closing the origin while a different menu is pending cancels that menu.
  await open('program', '有限行为图编辑器'); await hold('close-pending', 'blueprint'); await dispatch('blueprint')
  await close(); const closedBefore = bots[0].windows
  await release('close-pending'); await fence('close-pending-done', 'blueprint')
  check('closed_origin_does_not_reopen', bots[0].windows === closedBefore && !bots[0].currentWindow)
  // A late mutation must not create a fresh refresh intent after a newer open.
  await open('ecosystem share menu', '共享生态组')
  await hold('shared-mutation', 'shared'); await tap(49)
  await hold('shared-new-blueprint', 'blueprint'); await dispatch('blueprint')
  const sharedBefore = bots[0].windows
  await release('shared-mutation'); const sharedView = await fence('shared-mutation-done', 'shared')
  check('shared_mutation_releases_busy', sharedView.busy === 'false')
  check('shared_mutation_does_not_refresh_over_pending', bots[0].windows === sharedBefore, true)
  await release('shared-new-blueprint'); await fence('shared-new-done', 'blueprint')
  check('shared_mutation_preserves_newer_menu', title(bots[0]).includes('星舰蓝图编辑器'), true)
  await close(); messages = bots[0].messages.length; await dispatch('factory org create request-test')
  await until(() => bots[0].messages.slice(messages).some(t => t.includes('已创建，你是所有者')), 'factory org create')
  await open('factory org menu', '工厂组织 · request-test')
  assert.ok(inventoryItemText(bots[0].currentWindow.slots[28]).includes(names[1]))
  await hold('factory-mutation', 'factory'); await tap(28)
  await hold('factory-new-blueprint', 'blueprint'); await dispatch('blueprint')
  const factoryBefore = bots[0].windows
  await release('factory-mutation'); const factoryView = await fence('factory-mutation-done', 'factory')
  check('factory_mutation_releases_busy', factoryView.busy === 'false')
  check('factory_mutation_does_not_refresh_over_pending', bots[0].windows === factoryBefore, true)
  await release('factory-new-blueprint'); await fence('factory-new-done', 'blueprint')
  check('factory_mutation_preserves_newer_menu', title(bots[0]).includes('星舰蓝图编辑器'), true)
  await open('factory org menu', '工厂组织 · request-test')
  check('factory_member_committed', [10, 11].some(slot => inventoryItemText(bots[0].currentWindow.slots[slot]).includes(names[1])))
  await open('ecosystem share menu', '共享生态组')
  check('shared_group_committed', inventoryItemText(bots[0].currentWindow.slots[10]).length > 0)
  check('no_runtime_errors', !/SGMENUREQUEST ERROR|Gate timed out|Could not pass event|Thread failed main thread check|Exception in thread/.test(output))
  await stopServer()
  check('clean_server_exit', result.lifecycles.every(run => run.exit_code === 0 && run.signal === null))
  result.lifecycle = 'finished'; result.passed = Object.values(result.checks).every(Boolean)
} catch (error) {
  result.error = error.stack ?? String(error); process.exitCode = 1
} finally {
  closing = true
  if (server) {
    try { await stopServer() } catch (error) { result.cleanup_error = error.stack ?? String(error); process.exitCode = 1 }
  }
  result.finished_at = new Date().toISOString(); writeBenchmarkResult(resultPath, result)
  console.log(JSON.stringify({ result: resultPath, passed: result.passed, checks: Object.keys(result.checks).length, error: result.error }))
}

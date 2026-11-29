/** Personal laboratory storage isolation, menu lifecycle, expiry and shutdown on Paper/Folia. */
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
import { buildLaboratoryPlayerFixture } from './laboratory_player_worker_fixture.mjs'
import { inventoryItemText, offlinePlayerUuid } from './protocol_proxy_smoke_helpers.mjs'

const { values: args } = parseArgs({ options: {
  kind: { type: 'string' }, java: { type: 'string' }, 'server-jar': { type: 'string' },
  'plugin-jar': { type: 'string' }, 'runtime-directory': { type: 'string' }, directory: { type: 'string' },
  baseline: { type: 'boolean', default: false }, result: { type: 'string' }, eula: { type: 'string' }, 'client-module-directory': { type: 'string', default: '.work/arena-e2e' }
} })
for (const key of ['kind', 'java', 'server-jar', 'plugin-jar', 'runtime-directory', 'directory', 'result', 'eula']) assert.ok(args[key], `Missing --${key}`)
assert.ok(['paper', 'folia'].includes(args.kind))
assert.match(readFileSync(resolve(args.eula), 'utf8'), /^eula=true\s*$/m)
const directory = resolve(args.directory), runtime = resolve(args['runtime-directory'])
assert.ok(!existsSync(directory) || readdirSync(directory).length === 0, 'Use an empty test directory')
const java = resolve(args.java), pluginJar = resolve(args['plugin-jar']), serverJar = resolve(args['server-jar'])
const resultPath = resolve(args.result), data = join(directory, 'plugins', 'StarGenesis')
const serverLog = join(directory, 'server.log'), commandLog = join(directory, 'commands.log')
const require = createRequire(join(resolve(args['client-module-directory']), 'package.json'))
const { createBot } = require('mineflayer')
const sha = bytes => createHash('sha256').update(bytes).digest('hex')
const names = ['SgLabWorker', 'SgLabWorkPeer'], owners = names.map(offlinePlayerUuid)
const recordPath = (domain = 'laboratory', who = 0) => join(data, 'player-state', owners[who], `${domain}.state`)
const recordHash = (domain = 'laboratory', who = 0) => sha(readFileSync(recordPath(domain, who)))
const result = { phase: 'P3 laboratory player storage worker', baseline: args.baseline, kind: args.kind, lifecycle: 'running', passed: false,
  started_at: new Date().toISOString(), checks: {}, lifecycles: [], owners, checkpoints: {}, views: {}, cursor_updates: 0,
  script_sha256: sha(readFileSync(fileURLToPath(import.meta.url))), plugin_sha256: sha(readFileSync(pluginJar)),
  server_sha256: sha(readFileSync(serverJar)), scope: 'Two non-operator offline clients on isolated Paper/Folia on a shared Linux host. Console fixture delays real file reads/writes. Read delays target only LaboratoryMenu/LaboratoryPlayerStore call stacks; saved-program reads remain outside this scope. Baseline covers seven isolation operations; fixed run also covers menus, queue expiry, disconnect and shutdown. Synthetic delays are not dedicated-hardware performance or external acceptance.' }
const sleep = ms => new Promise(resolvePromise => setTimeout(resolvePromise, ms))
let server, monitor, bots = [], output = '', closing = false, failure, port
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
  const before = bot.windows; appendFileSync(commandLog, `${bot.username} > /genesis ${command}\n`); bot.chat(`/genesis ${command}`)
  await until(() => bot.windows > before && bot.currentWindow?.slots.some(Boolean), command)
  await sleep(80); assert.ok(JSON.stringify(bot.currentWindow.title).includes(title))
}
async function command(bot, command, expected) {
  await sleep(1100) // Respect the server's normal command-spam limit.
  const before = bot.messages.length; appendFileSync(commandLog, `${bot.username} > /genesis ${command}\n`); bot.chat(`/genesis ${command}`)
  await until(() => bot.messages.slice(before).some(text => text.includes(expected)), command)
  await sleep(120) // Inventory changes are delivered on the next server tick after chat feedback.
}
async function click(bot, slot, expected) {
  const before = bot.contents, messages = bot.messages.length
  appendFileSync(commandLog, `${bot.username} > slot ${slot}\n`)
  await bot.clickWindow(slot, 0, 0)
  await until(() => expected ? bot.messages.slice(messages).some(text => text.includes(expected)) : bot.contents > before, expected ?? `slot ${slot}`)
  await sleep(100)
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
    bot.on('windowOpen', () => bot.windows++); bot._client.on('window_items', () => bot.contents++); bot._client.on('set_slot', () => bot.contents++)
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
function consoleCommand(text) { appendFileSync(commandLog, `CONSOLE > labworker ${text}\n`); server.stdin.write(`labworker ${text}\n`) }
async function arm(label, stage, domain, delay = 2500) {
  consoleCommand(`arm ${label} ${delay} ${stage} ${owners[0]} ${domain}`)
  await until(() => output.includes(`SGLABWORKER ARMED ${label}`), `arm ${label}`)
}
async function held(label) { await until(() => output.includes(`SGLABWORKER HELD ${label}`), `hold ${label}`) }
async function finished(label) {
  await until(() => output.includes(`SGLABWORKER RELEASED ${label}`) && output.includes(`SGLABWORKER ENTITY ${label}`)
    && output.includes(`SGLABWORKER HEARTBEAT ${label}`), `release ${label}`, 40000)
  check(`${label}_storage_on_worker`, output.includes(`SGLABWORKER HELD ${label} global=false thread=StarGenesis-laboratory-player-storage`), true)
  check(`${label}_global_heartbeat_before_release`, output.indexOf(`SGLABWORKER HEARTBEAT ${label}`) < output.indexOf(`SGLABWORKER RELEASED ${label}`), true)
  check(`${label}_player_heartbeat_before_release`, output.indexOf(`SGLABWORKER ENTITY ${label}`) < output.indexOf(`SGLABWORKER RELEASED ${label}`)
    && output.includes(`SGLABWORKER ENTITY ${label} owned=true`), true)
}
async function tap(bot, slot) {
  appendFileSync(commandLog, `${bot.username} > tap ${slot}\n`)
  await bot.clickWindow(slot, 0, 0)
}
async function delayed(label, stage, action, ready, snapshotName) {
  const before = readFileSync(recordPath()), inventory = bots[0].currentWindow, messages = bots[0].messages.length
  await arm(label, stage, 'laboratory')
  await action(); await held(label)
  check(`${label}_no_early_state_or_view`, before.equals(readFileSync(recordPath())) && bots[0].currentWindow === inventory
    && !bots[0].messages.slice(messages).some(text => /实验步 |行为图 COMPLETED|调试动作已保存/.test(text)))
  await finished(label); await until(ready, `${label} completion`); await sleep(120)
  capture(snapshotName, 'laboratory')
}
try {
  mkdirSync(data, { recursive: true }); mkdirSync(join(directory, 'checkpoints'))
  copyFileSync(resolve(args.eula), join(directory, 'eula.txt'))
  for (const name of ['cache', 'libraries', 'versions']) cpSync(join(runtime, name), join(directory, name), { recursive: true })
  mkdirSync(join(directory, 'config')); copyFileSync(join(runtime, 'config', 'paper-global.yml'), join(directory, 'config', 'paper-global.yml'))
  copyFileSync(pluginJar, join(directory, 'plugins', 'StarGenesis.jar'))
  result.fixture = buildLaboratoryPlayerFixture({ java, pluginJar, runtime, directory })
  copyFileSync(result.fixture.path, join(directory, 'plugins', 'SgLaboratoryPlayerFixture.jar'))
  writeFileSync(join(data, 'config.yml'), 'config-version: 1\nintegrations:\n  allow-real-settlement: false\n')
  writeFileSync(join(directory, 'ops.json'), '[]\n')
  const socket = net.createServer(); await new Promise(r => socket.listen(0, '127.0.0.1', r)); port = socket.address().port; await new Promise(r => socket.close(r))
  writeFileSync(join(directory, 'server.properties'), ['server-ip=127.0.0.1', `server-port=${port}`, 'online-mode=false', 'enable-rcon=false', 'view-distance=2', 'simulation-distance=2', 'spawn-protection=0', 'max-players=4', 'level-type=minecraft:flat', 'generate-structures=false', 'generator-settings={"layers":[{"block":"minecraft:bedrock","height":1}],"biome":"minecraft:plains"}', ''].join('\n'))
  if (args.kind === 'folia') writeFileSync(join(directory, 'config', 'folia-global.yml'), '_version: 1\nthreaded-regions:\n  threads: 2\n')
  await startServer(); let owner = bots[0]
  await open(owner, 'program', '有限行为图编辑器')
  await click(owner, 51, '编译成功'); await click(owner, 52, '行为图已编译验证并保存')
  capture('initial_program', 'program'); const programHash = recordHash('program')
  for (const bot of bots) await open(bot, 'lab', '创世实验室')
  capture('initial', 'laboratory'); capture('peer_initial', 'laboratory', 1)
  const peerHash = recordHash('laboratory', 1), initial = readFileSync(recordPath())
  owner.closeWindow(owner.currentWindow); await sleep(1100)
  await delayed('open-read', 'read', async () => owner.chat('/genesis lab'), () => !!owner.currentWindow, 'after_read')
  await delayed('action-write', 'write', () => tap(owner, 49), () => textAt(owner, 52).includes('逻辑 tick 1'), 'after_action')
  await delayed('run-read', 'read', async () => owner.chat('/genesis program run'), () => textAt(owner, 52).includes('逻辑 tick 2'), 'after_run_read')
  await delayed('run-write', 'write', async () => owner.chat('/genesis program run'), () => textAt(owner, 52).includes('逻辑 tick 3'), 'after_run_write')
  await delayed('debug-read', 'read', async () => owner.chat('/genesis program debug'), () => JSON.stringify(owner.currentWindow?.title ?? '').includes('行为图单步调试器'), 'after_debug_read')
  await click(owner, 47); await until(() => textAt(owner, 51).includes('等待应用'), 'completed preview')
  const applyMessages = owner.messages.length
  await delayed('debug-write', 'write', () => tap(owner, 49), () => owner.messages.slice(applyMessages).some(text => text.includes('调试动作已保存 | 实验步 4')), 'after_debug_write')
  const resetWindows = owner.windows
  await delayed('reset-write', 'write', async () => owner.chat('/genesis lab reset'), () => owner.windows > resetWindows && textAt(owner, 52).includes('逻辑 tick 0'), 'after_reset')
  check('reset_recovers_exact_initial_state', initial.equals(readFileSync(recordPath())))

  if (!args.baseline) {
    owner.closeWindow(owner.currentWindow); await sleep(1100)
    await arm('new-view', 'read', 'laboratory'); owner.chat('/genesis lab'); await held('new-view')
    owner.chat('/genesis protocol')
    await until(() => JSON.stringify(owner.currentWindow?.title ?? '').includes('协议芯片'), 'unrelated protocol menu', 2000)
    const unrelated = owner.currentWindow.id
    check('unrelated_menu_during_slow_read', !output.includes('SGLABWORKER RELEASED new-view'))
    await finished('new-view'); await sleep(250)
    check('late_laboratory_open_does_not_replace_new_menu', owner.currentWindow?.id === unrelated)
    captureView('unrelated_view_preserved', owner)

    await open(owner, 'lab', '创世实验室')
    const windows = owner.windows
    await arm('latest-open', 'read', 'laboratory'); owner.chat('/genesis lab'); await held('latest-open')
    await sleep(1100); owner.chat('/genesis program debug')
    await finished('latest-open')
    await until(() => JSON.stringify(owner.currentWindow?.title ?? '').includes('行为图单步调试器'), 'latest debugger view'); await sleep(250)
    check('latest_lab_or_debug_open_wins_once', owner.windows === windows + 1)

    await open(owner, 'lab', '创世实验室')
    await arm('closed-action', 'write', 'laboratory'); await tap(owner, 49); await held('closed-action')
    await tap(owner, 53); await until(() => !owner.currentWindow, 'close while busy', 1500)
    await finished('closed-action'); await sleep(250)
    check('late_action_does_not_reopen_closed_menu', !owner.currentWindow)
    capture('closed_action', 'laboratory')
    await open(owner, 'lab', '创世实验室'); check('closed_action_committed', textAt(owner, 52).includes('逻辑 tick 1'))

    await open(owner, 'program debug', '行为图单步调试器'); await click(owner, 47)
    await until(() => textAt(owner, 51).includes('等待应用'), 'preview before close')
    await arm('closed-debug', 'write', 'laboratory'); await tap(owner, 49); await held('closed-debug')
    check('debug_not_applied_before_commit', textAt(owner, 51).includes('等待应用') && !textAt(owner, 49).includes('已经应用'))
    await tap(owner, 53); await until(() => !owner.currentWindow, 'close applying debugger', 1500)
    await finished('closed-debug'); await sleep(250)
    check('late_debug_does_not_reopen_closed_menu', !owner.currentWindow); capture('closed_debug', 'laboratory')
    await open(owner, 'lab', '创世实验室'); check('closed_debug_committed', textAt(owner, 52).includes('逻辑 tick 2'))

    await open(owner, 'program debug', '行为图单步调试器'); await click(owner, 47)
    await command(owner, 'program run', '行为图 COMPLETED'); const advanced = recordHash()
    await click(owner, 49, '实验室状态已变化')
    check('stale_debug_does_not_overwrite_run', recordHash() === advanced && textAt(owner, 51).includes('等待应用'))
    capture('stale_debug', 'laboratory'); await open(owner, 'lab', '创世实验室')
    capture('before_expiry', 'laboratory')
    await arm('expiry', 'write', 'laboratory', 31500)
    const beforeExpiry = owner.messages.length, expiryWindows = owner.windows
    await tap(owner, 49); await held('expiry'); owner.chat('/genesis lab reset'); await finished('expiry')
    await until(() => owner.messages.slice(beforeExpiry).some(text => text.includes('超过 30 秒')), 'expired reset')
    check('admitted_action_commits_after_deadline', textAt(owner, 52).includes('逻辑 tick 4'))
    capture('after_expiry', 'laboratory')
    check('expired_reset_does_not_open_old_view', owner.windows === expiryWindows)

    await arm('disconnect', 'write', 'laboratory'); await tap(owner, 49); await held('disconnect')
    let commandStart = output.length; owner.chat('/genesis lab reset')
    await until(() => output.slice(commandStart).includes(`${names[0]} issued server command: /genesis lab reset`), 'reset queued before disconnect')
    await sleep(100); closing = true; owner.quit('Intentional disconnect during laboratory commit')
    await until(() => output.includes('SGLABWORKER RELEASED disconnect'), 'disconnect release'); await sleep(250)
    capture('after_disconnect', 'laboratory')
    await stopServer(); await startServer(); owner = bots[0]
    await open(owner, 'lab', '创世实验室'); check('disconnect_skips_queued_reset', textAt(owner, 52).includes('逻辑 tick 5'))
    await arm('shutdown', 'write', 'laboratory'); await tap(owner, 49); await held('shutdown')
    commandStart = output.length; owner.chat('/genesis lab reset')
    await until(() => output.slice(commandStart).includes(`${names[0]} issued server command: /genesis lab reset`), 'reset queued before shutdown')
    await sleep(100); await stopServer(); capture('after_shutdown', 'laboratory')
    const stopped = readFileSync(recordPath()), log = readFileSync(serverLog, 'utf8')
    check('shutdown_waits_for_admitted_io', log.lastIndexOf('StarGenesis stopped cleanly') > log.indexOf('SGLABWORKER RELEASED shutdown'))
    await startServer(); owner = bots[0]; await open(owner, 'lab', '创世实验室')
    check('shutdown_skips_queued_reset_and_restart_preserves_commit', stopped.equals(readFileSync(recordPath())) && textAt(owner, 52).includes('逻辑 tick 6'))
    capture('recovered', 'laboratory'); await click(owner, 49, '实验步 7'); capture('after_restart_action', 'laboratory')
    check('restart_accepts_next_mutation', textAt(owner, 52).includes('逻辑 tick 7'))
  }
  check('peer_state_unchanged', peerHash === recordHash('laboratory', 1)); capture('peer_final', 'laboratory', 1)
  check('saved_program_unchanged', programHash === recordHash('program')); capture('final_program', 'program')
  check('clients_non_operators', readFileSync(join(directory, 'ops.json'), 'utf8').trim() === '[]')
  check('real_settlement_disabled', /allow-real-settlement: false/.test(readFileSync(join(data, 'config.yml'), 'utf8')))
  check('no_fixture_or_callback_errors', !/Cannot install laboratory player diagnostic|Could not pass event|laboratory-player storage worker failed|Could not schedule laboratory-player storage completion/.test(readFileSync(serverLog, 'utf8')))
  await stopServer()
  check('normal_lifecycles', result.lifecycles.length === (args.baseline ? 1 : 3) && result.lifecycles.every(run => run.ready && run.exit_code === 0 && run.signal === null))
  result.passed = Object.values(result.checks).every(Boolean); result.lifecycle = 'completed'
} catch (error) {
  result.lifecycle = 'failed'; result.error = error.stack ?? String(error); process.exitCode = 1
} finally {
  if (server) {
    try { await stopServer() } catch (error) { result.cleanup_error = error.stack ?? String(error); result.passed = false; process.exitCode = 1 }
  }
  result.completed_at = new Date().toISOString()
  for (const [file, key] of [[serverLog, 'server_log_sha256'], [commandLog, 'command_log_sha256']]) if (existsSync(file)) result[key] = sha(readFileSync(file))
  writeBenchmarkResult(resultPath, result)
  console.log(JSON.stringify({ result: resultPath, passed: result.passed, checks: Object.keys(result.checks).length, error: result.error }))
}

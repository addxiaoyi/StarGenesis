/** Personal ecology storage isolation, menu lifecycle, expiry and shutdown on Paper/Folia. */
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
import { buildEcologyPlayerFixture } from './ecology_player_worker_fixture.mjs'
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
const names = ['SgEcoWorker', 'SgEcoWorkPeer'], owners = names.map(offlinePlayerUuid)
const recordPath = (domain = 'ecology', who = 0) => join(data, 'player-state', owners[who], `${domain}.state`)
const recordHash = (domain = 'ecology', who = 0) => sha(readFileSync(recordPath(domain, who)))
const result = { phase: 'P5 ecology player storage worker', baseline: args.baseline, kind: args.kind, lifecycle: 'running', passed: false,
  started_at: new Date().toISOString(), checks: {}, lifecycles: [], owners, checkpoints: {}, views: {}, cursor_updates: 0,
  script_sha256: sha(readFileSync(fileURLToPath(import.meta.url))), plugin_sha256: sha(readFileSync(pluginJar)),
  server_sha256: sha(readFileSync(serverJar)), scope: 'Two non-operator offline clients on isolated Paper/Folia on a shared Linux host. Console fixture delays real file reads/writes. Baseline covers seven isolation operations; fixed run also covers menus, actual queue expiry, disconnect and shutdown. Synthetic delays are not dedicated-hardware performance or external acceptance.' }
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
  const before = bot.contents, messages = bot.messages.length, previousWindow = bot.currentWindow?.id
  const title = JSON.stringify(bot.currentWindow?.title ?? '')
  const tick = Number(textAt(bot, 0).match(/生态步 (\d+)/)?.[1])
  const ready = expected ? () => bot.messages.slice(messages).some(text => text.includes(expected))
    : slot === 49 && title.includes('封闭生态实验室') ? () => textAt(bot, 0).includes(`生态步 ${tick + 1}`)
      : slot === 50 ? () => JSON.stringify(bot.currentWindow?.title ?? '').includes('生态配方工坊')
        : slot === 53 ? () => bot.currentWindow?.id !== previousWindow && JSON.stringify(bot.currentWindow?.title ?? '').includes('封闭生态实验室')
          : slot === 9 ? () => textAt(bot, 9).includes('当前已选中') : () => bot.contents > before
  appendFileSync(commandLog, `${bot.username} > slot ${slot}\n`)
  await bot.clickWindow(slot, 0, 0)
  await until(ready, expected ?? `slot ${slot}`)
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
function consoleCommand(text) { appendFileSync(commandLog, `CONSOLE > ecoworker ${text}\n`); server.stdin.write(`ecoworker ${text}\n`) }
async function arm(label, stage, domain, delay = 2500) {
  consoleCommand(`arm ${label} ${delay} ${stage} ${owners[0]} ${domain}`)
  await until(() => output.includes(`SGECOWORKER ARMED ${label}`), `arm ${label}`)
}
async function held(label) { await until(() => output.includes(`SGECOWORKER HELD ${label}`), `hold ${label}`) }
async function finished(label) {
  await until(() => output.includes(`SGECOWORKER RELEASED ${label}`) && output.includes(`SGECOWORKER ENTITY ${label}`)
    && output.includes(`SGECOWORKER HEARTBEAT ${label}`), `release ${label}`, 40000)
  check(`${label}_storage_on_worker`, output.includes(`SGECOWORKER HELD ${label} global=false thread=StarGenesis-ecology-player-storage`), true)
  check(`${label}_global_heartbeat_before_release`, output.indexOf(`SGECOWORKER HEARTBEAT ${label}`) < output.indexOf(`SGECOWORKER RELEASED ${label}`), true)
  check(`${label}_player_heartbeat_before_release`, output.indexOf(`SGECOWORKER ENTITY ${label}`) < output.indexOf(`SGECOWORKER RELEASED ${label}`)
    && output.includes(`SGECOWORKER ENTITY ${label} owned=true`), true)
}
async function tap(bot, slot) {
  appendFileSync(commandLog, `${bot.username} > tap ${slot}\n`)
  await bot.clickWindow(slot, 0, 0)
}
async function delayed(label, stage, action, ready, snapshotName) {
  const before = readFileSync(recordPath()), inventory = bots[0].currentWindow, messages = bots[0].messages.length
  await arm(label, stage, 'ecology')
  await action(); await held(label)
  check(`${label}_no_early_state_or_view`, before.equals(readFileSync(recordPath())) && bots[0].currentWindow === inventory
    && !bots[0].messages.slice(messages).some(text => /已保存配方|已删除配方/.test(text)))
  await finished(label); await until(ready, `${label} completion`); await sleep(120)
  capture(snapshotName, 'ecology')
}
try {
  mkdirSync(data, { recursive: true }); mkdirSync(join(directory, 'checkpoints'))
  copyFileSync(resolve(args.eula), join(directory, 'eula.txt'))
  for (const name of ['cache', 'libraries', 'versions']) cpSync(join(runtime, name), join(directory, name), { recursive: true })
  mkdirSync(join(directory, 'config')); copyFileSync(join(runtime, 'config', 'paper-global.yml'), join(directory, 'config', 'paper-global.yml'))
  copyFileSync(pluginJar, join(directory, 'plugins', 'StarGenesis.jar'))
  result.fixture = buildEcologyPlayerFixture({ java, pluginJar, runtime, directory })
  copyFileSync(result.fixture.path, join(directory, 'plugins', 'SgEcologyPlayerFixture.jar'))
  writeFileSync(join(data, 'config.yml'), 'config-version: 1\nintegrations:\n  allow-real-settlement: false\n')
  writeFileSync(join(directory, 'ops.json'), '[]\n')
  const socket = net.createServer(); await new Promise(r => socket.listen(0, '127.0.0.1', r)); port = socket.address().port; await new Promise(r => socket.close(r))
  writeFileSync(join(directory, 'server.properties'), ['server-ip=127.0.0.1', `server-port=${port}`, 'online-mode=false', 'enable-rcon=false', 'view-distance=2', 'simulation-distance=2', 'spawn-protection=0', 'max-players=4', 'level-type=minecraft:flat', 'generate-structures=false', 'generator-settings={"layers":[{"block":"minecraft:bedrock","height":1}],"biome":"minecraft:plains"}', ''].join('\n'))
  if (args.kind === 'folia') writeFileSync(join(directory, 'config', 'folia-global.yml'), '_version: 1\nthreaded-regions:\n  threads: 2\n')
  await startServer()
  for (const bot of bots) await open(bot, 'ecosystem', '封闭生态实验室')
  let owner = bots[0]
  capture('initial', 'ecology'); capture('peer_initial', 'ecology', 1)
  const peerHash = recordHash('ecology', 1)
  owner.closeWindow(owner.currentWindow); await sleep(1100)
  await delayed('open-read', 'read', async () => owner.chat('/genesis ecosystem'), () => !!owner.currentWindow, 'after_read')
  const initial = readFileSync(recordPath())
  await delayed('step-write', 'write', () => tap(owner, 49), () => textAt(owner, 0).includes('生态步 1'), 'after_step')
  await click(owner, 9)
  await delayed('gene-write', 'write', () => tap(owner, 46), () => textAt(owner, 46).includes('代谢成本 2'), 'after_gene')
  await click(owner, 50)
  const addStart = owner.messages.length
  await delayed('recipe-write', 'write', () => tap(owner, 49), () => owner.messages.slice(addStart).some(text => text.includes('已保存配方')), 'after_recipe')
  const deleteStart = owner.messages.length
  await delayed('recipe-delete', 'write', () => tap(owner, 47), () => owner.messages.slice(deleteStart).some(text => text.includes('已删除配方')), 'after_delete')
  await delayed('return-read', 'read', () => tap(owner, 53), () => JSON.stringify(owner.currentWindow?.title ?? "").includes('封闭生态实验室'), 'after_return')
  const beforeResetWindows = owner.windows; await sleep(1100)
  await delayed('reset-write', 'write', async () => owner.chat('/genesis ecosystem reset'), () => owner.windows > beforeResetWindows, 'after_reset')
  check('reset_recovers_exact_initial_state', initial.equals(readFileSync(recordPath())))

  if (!args.baseline) {
    owner.closeWindow(owner.currentWindow); await sleep(1100)
    await arm('new-view', 'read', 'ecology'); owner.chat('/genesis ecosystem'); await held('new-view')
    owner.chat('/genesis protocol')
    await until(() => JSON.stringify(owner.currentWindow?.title ?? "").includes('协议芯片'), 'unrelated protocol menu', 2000)
    const unrelated = owner.currentWindow.id
    check('unrelated_menu_during_slow_read', !output.includes('SGECOWORKER RELEASED new-view'))
    await finished('new-view'); await sleep(250)
    check('late_ecology_open_does_not_replace_new_menu', owner.currentWindow?.id === unrelated)
    captureView('unrelated_view_preserved', owner)

    await open(owner, 'ecosystem', '封闭生态实验室')
    const windows = owner.windows
    await arm('latest-open', 'read', 'ecology'); owner.chat('/genesis ecosystem'); await held('latest-open')
    await sleep(1100); owner.chat('/genesis ecosystem reset')
    await finished('latest-open'); await until(() => owner.windows > windows, 'latest reset view'); await sleep(250)
    check('latest_open_wins_once', owner.windows === windows + 1 && textAt(owner, 0).includes('生态步 0'))

    await arm('closed-step', 'write', 'ecology'); await tap(owner, 49); await held('closed-step')
    await tap(owner, 53); await until(() => !owner.currentWindow, 'close while busy', 1500)
    await finished('closed-step'); await sleep(250)
    check('late_step_does_not_reopen_closed_menu', !owner.currentWindow)
    capture('closed_step', 'ecology')
    await open(owner, 'ecosystem', '封闭生态实验室'); check('closed_step_committed', textAt(owner, 0).includes('生态步 1'))

    await click(owner, 50)
    await arm('recipe-switch', 'write', 'ecology'); await tap(owner, 49); await held('recipe-switch')
    await open(owner, 'protocol', '协议芯片')
    const switched = owner.currentWindow.id
    await finished('recipe-switch'); await sleep(250)
    check('late_recipe_does_not_replace_new_menu', owner.currentWindow?.id === switched)
    capture('switched_recipe', 'ecology')
    await open(owner, 'ecosystem', '封闭生态实验室'); await click(owner, 50)
    check('switched_recipe_committed', textAt(owner, 46).includes('player:recipe-01'))
    await click(owner, 53)

    capture('before_expiry', 'ecology')
    await arm('expiry', 'write', 'ecology', 31500)
    const beforeExpiry = owner.messages.length, expiryWindows = owner.windows
    await tap(owner, 49); await held('expiry'); owner.chat('/genesis ecosystem reset'); await finished('expiry')
    await until(() => owner.messages.slice(beforeExpiry).some(text => text.includes('超过 30 秒')), 'expired reset')
    check('admitted_step_commits_after_deadline', textAt(owner, 0).includes('生态步 2'))
    capture('after_expiry', 'ecology')
    check('expired_reset_does_not_open_old_view', owner.windows === expiryWindows)

    await arm('disconnect', 'write', 'ecology'); await tap(owner, 49); await held('disconnect')
    let commandStart = output.length
    owner.chat('/genesis ecosystem reset')
    await until(() => output.slice(commandStart).includes(`${names[0]} issued server command: /genesis ecosystem reset`), 'reset queued before disconnect')
    await sleep(100); closing = true; owner.quit('Intentional disconnect during ecology commit')
    await until(() => output.includes('SGECOWORKER RELEASED disconnect'), 'disconnect release'); await sleep(250)
    capture('after_disconnect', 'ecology')
    await stopServer(); await startServer(); owner = bots[0]
    await open(owner, 'ecosystem', '封闭生态实验室'); check('disconnect_skips_queued_reset', textAt(owner, 0).includes('生态步 3'))
    await arm('shutdown', 'write', 'ecology'); await tap(owner, 49); await held('shutdown')
    commandStart = output.length; owner.chat('/genesis ecosystem reset')
    await until(() => output.slice(commandStart).includes(`${names[0]} issued server command: /genesis ecosystem reset`), 'reset queued before shutdown')
    await sleep(100); await stopServer(); capture('after_shutdown', 'ecology')
    const stopped = readFileSync(recordPath()), log = readFileSync(serverLog, 'utf8')
    check('shutdown_waits_for_admitted_io', log.lastIndexOf('StarGenesis stopped cleanly') > log.indexOf('SGECOWORKER RELEASED shutdown'))
    await startServer(); owner = bots[0]; await open(owner, 'ecosystem', '封闭生态实验室')
    check('shutdown_skips_queued_reset_and_restart_preserves_commit', stopped.equals(readFileSync(recordPath())) && textAt(owner, 0).includes('生态步 4'))
    capture('recovered', 'ecology'); await click(owner, 49); capture('after_restart_step', 'ecology')
    check('restart_accepts_next_mutation', textAt(owner, 0).includes('生态步 5'))
  }
  check('peer_state_unchanged', peerHash === recordHash('ecology', 1)); capture('peer_final', 'ecology', 1)
  check('clients_non_operators', readFileSync(join(directory, 'ops.json'), 'utf8').trim() === '[]')
  check('real_settlement_disabled', /allow-real-settlement: false/.test(readFileSync(join(data, 'config.yml'), 'utf8')))
  check('no_fixture_or_callback_errors', !/Cannot install ecology player diagnostic|Could not pass event|ecology-player storage worker failed|Could not schedule ecology-player storage completion/.test(readFileSync(serverLog, 'utf8')))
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

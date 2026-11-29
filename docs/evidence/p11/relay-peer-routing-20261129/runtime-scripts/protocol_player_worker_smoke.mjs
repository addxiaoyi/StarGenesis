/** Personal protocol storage isolation, menu lifecycle, expiry and shutdown on Paper/Folia. */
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
import { buildProtocolPlayerFixture } from './protocol_player_worker_fixture.mjs'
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
const names = ['SgWorkerOwner', 'SgWorkerPeer'], owners = names.map(offlinePlayerUuid)
const recordPath = (domain = 'protocol-chips', who = 0) => join(data, 'player-state', owners[who], `${domain}.state`)
const recordHash = (domain = 'protocol-chips', who = 0) => sha(readFileSync(recordPath(domain, who)))
const result = { phase: 'P4 protocol player storage worker', baseline: args.baseline, kind: args.kind, lifecycle: 'running', passed: false,
  started_at: new Date().toISOString(), checks: {}, lifecycles: [], owners, checkpoints: {}, views: {},
  script_sha256: sha(readFileSync(fileURLToPath(import.meta.url))), plugin_sha256: sha(readFileSync(pluginJar)),
  server_sha256: sha(readFileSync(serverJar)), scope: 'Two non-operator offline clients on isolated Paper/Folia on a shared Linux host. Console fixture delays real file reads/writes. Baseline covers four isolation operations; fixed run also covers menus, actual queue expiry, disconnect and shutdown. Synthetic delays are not dedicated-hardware performance or external acceptance.' }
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
function consoleCommand(text) { appendFileSync(commandLog, `CONSOLE > playerworker ${text}\n`); server.stdin.write(`playerworker ${text}\n`) }
async function arm(label, stage, domain, delay = 2500) {
  consoleCommand(`arm ${label} ${delay} ${stage} ${owners[0]} ${domain}`)
  await until(() => output.includes(`SGPLAYERWORKER ARMED ${label}`), `arm ${label}`)
}
async function held(label) { await until(() => output.includes(`SGPLAYERWORKER HELD ${label}`), `hold ${label}`) }
async function finished(label) {
  await until(() => output.includes(`SGPLAYERWORKER RELEASED ${label}`) && output.includes(`SGPLAYERWORKER ENTITY ${label}`)
    && output.includes(`SGPLAYERWORKER HEARTBEAT ${label}`), `release ${label}`, 40000)
  check(`${label}_storage_on_worker`, output.includes(`SGPLAYERWORKER HELD ${label} global=false thread=StarGenesis-protocol-player-storage`), true)
  check(`${label}_global_heartbeat_before_release`, output.indexOf(`SGPLAYERWORKER HEARTBEAT ${label}`) < output.indexOf(`SGPLAYERWORKER RELEASED ${label}`), true)
  check(`${label}_player_heartbeat_before_release`, output.indexOf(`SGPLAYERWORKER ENTITY ${label}`) < output.indexOf(`SGPLAYERWORKER RELEASED ${label}`)
    && output.includes(`SGPLAYERWORKER ENTITY ${label} owned=true`), true)
}
async function equip(bot) {
  await open(bot, 'protocol', '协议芯片')
  if (textAt(bot, 15).includes('解锁')) await click(bot, 15, '已解锁')
  if (textAt(bot, 15).includes('装备芯片')) await click(bot, 15, '已装备')
  assert.ok(textAt(bot, 15).includes('卸下芯片')); bot.closeWindow(bot.currentWindow)
}
async function deliver(sequence) {
  const before = bots[0].messages.length
  await command(bots[1], `protocol send ${names[0]} ${sequence}`, '消息已排队')
  await until(() => bots[0].messages.slice(before).some(text => text.includes('收件箱新增')), `deliver ${sequence}`)
}
try {
  mkdirSync(data, { recursive: true }); mkdirSync(join(directory, 'checkpoints'))
  copyFileSync(resolve(args.eula), join(directory, 'eula.txt'))
  for (const name of ['cache', 'libraries', 'versions']) cpSync(join(runtime, name), join(directory, name), { recursive: true })
  mkdirSync(join(directory, 'config')); copyFileSync(join(runtime, 'config', 'paper-global.yml'), join(directory, 'config', 'paper-global.yml'))
  copyFileSync(pluginJar, join(directory, 'plugins', 'StarGenesis.jar'))
  result.fixture = buildProtocolPlayerFixture({ java, pluginJar, runtime, directory })
  copyFileSync(result.fixture.path, join(directory, 'plugins', 'SgProtocolPlayerFixture.jar'))
  writeFileSync(join(data, 'config.yml'), 'config-version: 1\nintegrations:\n  allow-real-settlement: false\n')
  writeFileSync(join(directory, 'ops.json'), '[]\n')
  const socket = net.createServer(); await new Promise(r => socket.listen(0, '127.0.0.1', r)); port = socket.address().port; await new Promise(r => socket.close(r))
  writeFileSync(join(directory, 'server.properties'), ['server-ip=127.0.0.1', `server-port=${port}`, 'online-mode=false', 'enable-rcon=false', 'view-distance=2', 'simulation-distance=2', 'spawn-protection=0', 'max-players=4', 'level-type=minecraft:flat', 'generate-structures=false', 'generator-settings={"layers":[{"block":"minecraft:bedrock","height":1}],"biome":"minecraft:plains"}', ''].join('\n'))
  if (args.kind === 'folia') writeFileSync(join(directory, 'config', 'folia-global.yml'), '_version: 1\nthreaded-regions:\n  threads: 2\n')
  await startServer()
  for (const bot of bots) await equip(bot)
  await deliver(1); capture('initial_inbox', 'protocol-inbox'); capture('initial_chip', 'protocol-chips')

  await arm('chip-read', 'read', 'protocol-chips')
  const opened = bots[0].windows
  bots[0].chat('/genesis protocol'); await held('chip-read')
  check('chip_open_waits_for_read', bots[0].windows === opened)
  await finished('chip-read'); await until(() => bots[0].currentWindow, 'chip menu')
  captureView('after_chip_read', bots[0])
  const chipBefore = readFileSync(recordPath()), count = bots[0].messages.length
  await arm('chip-write', 'write', 'protocol-chips'); bots[0].chat('/genesis protocol reset'); await held('chip-write')
  check('chip_reset_waits_for_commit', chipBefore.equals(readFileSync(recordPath())) && !bots[0].messages.slice(count).some(text => text.includes('已重置')))
  await finished('chip-write'); await until(() => bots[0].messages.slice(count).some(text => text.includes('已重置')), 'reset reply')
  capture('after_reset', 'protocol-chips'); bots[0].closeWindow(bots[0].currentWindow)
  await sleep(1100)
  await arm('inbox-read', 'read', 'protocol-inbox'); bots[0].chat('/genesis protocol inbox'); await held('inbox-read')
  check('inbox_open_waits_for_read', !bots[0].currentWindow)
  await finished('inbox-read'); await until(() => bots[0].currentWindow, 'inbox menu')
  const inboxBefore = readFileSync(recordPath('protocol-inbox')), clearStart = bots[0].messages.length
  await arm('inbox-write', 'write', 'protocol-inbox'); bots[0].chat('/genesis protocol inbox clear'); await held('inbox-write')
  check('inbox_clear_waits_for_commit', inboxBefore.equals(readFileSync(recordPath('protocol-inbox')))
    && !bots[0].messages.slice(clearStart).some(text => text.includes('已清空')))
  await finished('inbox-write'); await until(() => bots[0].messages.slice(clearStart).some(text => text.includes('已清空')), 'clear reply')
  capture('after_clear', 'protocol-inbox'); bots[0].closeWindow(bots[0].currentWindow)

  if (!args.baseline) {
    await sleep(1100)
    await arm('new-view', 'read', 'protocol-chips'); bots[0].chat('/genesis protocol'); await held('new-view')
    bots[0].chat('/genesis ecosystem')
    await until(() => bots[0].currentWindow, 'unrelated ecosystem menu during storage', 2000)
    const unrelated = bots[0].currentWindow.id
    check('unrelated_menu_during_slow_read', !output.includes('SGPLAYERWORKER RELEASED new-view'))
    await finished('new-view'); await sleep(250)
    check('late_chip_open_does_not_replace_new_menu', bots[0].currentWindow?.id === unrelated)
    captureView('unrelated_view_preserved', bots[0]); bots[0].closeWindow(bots[0].currentWindow)

    await sleep(1100)
    await arm('latest-open', 'read', 'protocol-chips'); bots[0].chat('/genesis protocol'); await held('latest-open')
    const priorWindows = bots[0].windows; bots[0].chat('/genesis protocol inbox')
    await finished('latest-open'); await until(() => bots[0].currentWindow, 'latest inbox open')
    check('latest_requested_menu_wins_once', bots[0].windows === priorWindows + 1 && JSON.stringify(bots[0].currentWindow.title).includes('协议收件箱'))
    bots[0].closeWindow(bots[0].currentWindow)
    await equip(bots[0]); await deliver(2); capture('before_expiry', 'protocol-inbox')
    const savedInbox = readFileSync(recordPath('protocol-inbox'))
    await arm('expiry', 'write', 'protocol-chips', 31500)
    const before = bots[0].messages.length
    consoleCommand(`pair ${owners[0]}`); await held('expiry'); await finished('expiry')
    await until(() => bots[0].messages.slice(before).some(text => text.includes('超过 30 秒')), 'expired queued clear')
    check('queued_clear_expires_without_erasing_messages', savedInbox.equals(readFileSync(recordPath('protocol-inbox'))))
    check('active_reset_commits_after_queue_deadline', bots[0].messages.slice(before).some(text => text.includes('已重置')))
    capture('after_expiry_inbox', 'protocol-inbox'); capture('after_expiry_chip', 'protocol-chips')

    await arm('disconnect', 'write', 'protocol-chips')
    const old = bots[0]; consoleCommand(`pair ${owners[0]}`); await held('disconnect')
    closing = true; old.quit('Intentional disconnect during storage')
    await until(() => output.includes('SGPLAYERWORKER RELEASED disconnect'), 'disconnect storage release')
    await sleep(300)
    check('disconnect_skips_queued_inbox_clear', savedInbox.equals(readFileSync(recordPath('protocol-inbox'))))
    capture('after_disconnect', 'protocol-inbox'); closing = false
    const bot = createBot({ host: '127.0.0.1', port, username: names[0], auth: 'offline', version: '1.21.11' })
    bots[0] = bot; bot.messages = []; bot.components = []; bot.windows = 0; bot.contents = 0
    monitorBenchmarkBot(bot, names[0], { events: [] }, () => closing, fail)
    bot.on('messagestr', message => { bot.messages.push(message); appendFileSync(commandLog, `${bot.username} < ${message}\n`) })
    bot.on('windowOpen', () => bot.windows++); bot._client.on('window_items', () => bot.contents++); bot._client.on('set_slot', () => bot.contents++)
    await waitForBenchmarkBot(bot, names[0]); await open(bot, 'protocol inbox', '协议收件箱')
    check('reconnect_reads_committed_inbox', textAt(bot, 0).includes('载荷 8:sequence=1:2'))
    bot.closeWindow(bot.currentWindow)

    await arm('shutdown', 'write', 'protocol-chips'); consoleCommand(`pair ${owners[0]}`); await held('shutdown')
    await stopServer(); capture('after_shutdown_chip', 'protocol-chips'); capture('after_shutdown_inbox', 'protocol-inbox')
    const stoppedChip = readFileSync(recordPath()), log = readFileSync(serverLog, 'utf8')
    check('shutdown_waits_for_admitted_io', log.lastIndexOf('StarGenesis stopped cleanly') > log.indexOf('SGPLAYERWORKER RELEASED shutdown'))
    check('shutdown_skips_queued_clear', savedInbox.equals(readFileSync(recordPath('protocol-inbox'))))
    await startServer(); await open(bots[0], 'protocol inbox', '协议收件箱')
    check('restart_preserves_durable_chip_and_inbox', stoppedChip.equals(readFileSync(recordPath())) && savedInbox.equals(readFileSync(recordPath('protocol-inbox'))))
    capture('recovered_inbox', 'protocol-inbox'); capture('recovered_chip', 'protocol-chips')
    await command(bots[0], 'protocol inbox clear', '已清空'); capture('after_restart_clear', 'protocol-inbox')
    check('restart_accepts_next_mutation', !savedInbox.equals(readFileSync(recordPath('protocol-inbox'))))
  }
  check('clients_non_operators', readFileSync(join(directory, 'ops.json'), 'utf8').trim() === '[]')
  check('real_settlement_disabled', /allow-real-settlement: false/.test(readFileSync(join(data, 'config.yml'), 'utf8')))
  check('no_fixture_or_callback_errors', !/Cannot install protocol player diagnostic|Could not pass event|(?:Protocol player|protocol-player) storage worker failed|Could not schedule (?:protocol player|protocol-player) storage completion/.test(readFileSync(serverLog, 'utf8')))
  await stopServer()
  check('normal_lifecycles', result.lifecycles.length === (args.baseline ? 1 : 2) && result.lifecycles.every(run => run.ready && run.exit_code === 0 && run.signal === null))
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

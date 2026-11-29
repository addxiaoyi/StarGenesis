/** Real local delivery, disconnect, clear and retry with a bounded console-only completion fixture. */
import assert from 'node:assert/strict'
import { spawn, spawnSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { appendFileSync, chmodSync, copyFileSync, cpSync, existsSync, mkdirSync, readFileSync, readdirSync, statSync, writeFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import net from 'node:net'
import { delimiter, dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { parseArgs } from 'node:util'
import { captureBenchmarkServerIo, cleanupBenchmarkResources, libraryJars, monitorBenchmarkBot, waitForBenchmarkBot, writeBenchmarkResult } from './server_benchmark.mjs'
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
const names = ['SgLocalOwner', 'SgLocalPeer'], owners = names.map(offlinePlayerUuid)
const recordPath = (domain = 'protocol-chips', who = 0) => join(data, 'player-state', owners[who], `${domain}.state`)
const recordHash = (domain = 'protocol-chips', who = 0) => sha(readFileSync(recordPath(domain, who)))
const result = { phase: 'P4 local delivery completion', baseline: args.baseline, kind: args.kind, lifecycle: 'running', passed: false,
  started_at: new Date().toISOString(), checks: {}, lifecycles: [], owners, checkpoints: {}, views: {},
  script_sha256: sha(readFileSync(fileURLToPath(import.meta.url))), plugin_sha256: sha(readFileSync(pluginJar)),
  server_sha256: sha(readFileSync(serverJar)), scope: 'Two non-operator offline clients on an isolated real server. A console fixture holds only the entity completion after a real inbox commit for at most 30 seconds; newer transaction completion may bypass that scheduler. Real player reconnect, clear and send commands exercise queue acknowledgement and replay. Functional checks, not real-player or performance acceptance.' }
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
  for (let index = 0; index < names.length; index++) await login(index)
}
async function login(index) {
  const name = names[index]
  const bot = createBot({ host: '127.0.0.1', port, username: name, auth: 'offline', version: '1.21.11' })
  bots[index] = bot; bot.messages = []; bot.components = []; bot.windows = 0; bot.contents = 0
  monitorBenchmarkBot(bot, name, { events: [] }, () => closing || bot.expectedQuit, fail)
  bot.on('messagestr', message => { bot.messages.push(message); appendFileSync(commandLog, `${name} < ${message}\n`) })
  bot.on('message', message => bot.components.push(message.json))
  bot.on('windowOpen', () => bot.windows++); bot._client.on('window_items', () => bot.contents++); bot._client.on('set_slot', () => bot.contents++)
  await waitForBenchmarkBot(bot, name); assert.equal(bot.player.uuid, owners[index])
  return bot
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
function consoleCommand(text) { appendFileSync(commandLog, `CONSOLE > localcompletion ${text}\n`); server.stdin.write(`localcompletion ${text}\n`) }
async function status(label) {
  consoleCommand(`status ${label} ${owners[0]}`)
  await until(() => output.includes(`SGLOCAL STATUS ${label} `), `status ${label}`)
  const match = output.match(new RegExp(`SGLOCAL STATUS ${label} pending=(\\d+) flushing=(true|false)`))
  assert.ok(match); result[label] = { pending: Number(match[1]), flushing: match[2] === 'true' }
  return result[label]
}
function buildFixture() {
  const sources = resolve('scripts/fixtures/protocol-local-completion'), classes = join(directory, 'fixture-classes')
  mkdirSync(classes)
  const compile = spawnSync(join(dirname(java), 'javac'), ['--release', '21', '-proc:none', '-cp',
    [pluginJar, ...libraryJars(join(runtime, 'libraries'))].join(delimiter), '-d', classes,
    join(sources, 'ProtocolLocalFixture.java')], { encoding: 'utf8' })
  assert.equal(compile.status, 0, compile.stderr)
  copyFileSync(join(sources, 'plugin.yml'), join(classes, 'plugin.yml'))
  const path = join(directory, 'SgProtocolLocalFixture.jar')
  const archive = spawnSync(join(dirname(java), 'jar'), ['--create', '--file', path, '-C', classes, '.'], { encoding: 'utf8' })
  assert.equal(archive.status, 0, archive.stderr)
  return { path, compile_pid: compile.pid, compile_exit: compile.status, archive_pid: archive.pid, archive_exit: archive.status,
    jar_sha256: sha(readFileSync(path)), sources: Object.fromEntries(['ProtocolLocalFixture.java', 'plugin.yml'].map(name => [name, sha(readFileSync(join(sources, name)))])) }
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
  result.fixture = buildFixture()
  copyFileSync(result.fixture.path, join(directory, 'plugins', 'SgProtocolLocalFixture.jar'))
  writeFileSync(join(data, 'config.yml'), 'config-version: 1\nintegrations:\n  allow-real-settlement: false\n')
  writeFileSync(join(directory, 'ops.json'), '[]\n')
  const socket = net.createServer(); await new Promise(r => socket.listen(0, '127.0.0.1', r)); port = socket.address().port; await new Promise(r => socket.close(r))
  writeFileSync(join(directory, 'server.properties'), ['server-ip=127.0.0.1', `server-port=${port}`, 'online-mode=false', 'enable-rcon=false', 'view-distance=2', 'simulation-distance=2', 'spawn-protection=0', 'max-players=4', 'level-type=minecraft:flat', 'generate-structures=false', 'generator-settings={"layers":[{"block":"minecraft:bedrock","height":1}],"biome":"minecraft:plains"}', ''].join('\n'))
  if (args.kind === 'folia') writeFileSync(join(directory, 'config', 'folia-global.yml'), '_version: 1\nthreaded-regions:\n  threads: 2\n')
  await startServer()
  for (const bot of bots) await equip(bot)
  await deliver(1); capture('initial_inbox', 'protocol-inbox'); capture('initial_chip', 'protocol-chips')

  check('normal_delivery_and_chip_ready')
  consoleCommand(`arm ${owners[0]}`)
  await until(() => output.includes(`SGLOCAL ARMED ${owners[0]}`), 'arm local completion')
  await command(bots[1], `protocol send ${names[0]} 8`, '消息已排队')
  await until(() => output.includes(`SGLOCAL COMMITTED ${owners[0]}`), 'durable local commit')
  await sleep(500)
  capture('committed_before_disconnect', 'protocol-inbox')
  const committed = await status('committed')
  result.fixture_held_player_completion = output.includes(`SGLOCAL HELD ${owners[0]}`)
  check('durable_result_reaches_global_queue_without_player_completion', committed.pending === 0 && !committed.flushing, true)
  const old = bots[0]; old.expectedQuit = true; old.quit()
  await until(() => old._client.ended && output.includes(`${names[0]} lost connection`), 'recipient disconnect')
  await sleep(300); await login(0)
  await command(bots[0], 'protocol inbox clear', '已清空')
  capture('cleared_after_reconnect', 'protocol-inbox')
  const cleared = recordHash('protocol-inbox')
  check('clear_after_reconnect_changes_record', cleared !== result.checkpoints.committed_before_disconnect.sha256)
  consoleCommand('release')
  await until(() => output.includes(`SGLOCAL RELEASED ${owners[0]}`), 'release old callback')
  await sleep(2500)
  await status('after-release')
  check('old_callback_cannot_resurrect_cleared_delivery', recordHash('protocol-inbox') === cleared, true)
  capture('after_old_callback', 'protocol-inbox')
  await open(bots[0], 'protocol inbox', '协议收件箱'); captureView('after_old_callback', bots[0]); bots[0].closeWindow(bots[0].currentWindow)
  await deliver(9); capture('new_delivery_after_reconnect', 'protocol-inbox')
  check('new_delivery_completes_after_reconnect', recordHash('protocol-inbox') !== result.checkpoints.after_old_callback.sha256)
  const final = await status('final')
  check('queue_drained_after_new_delivery', final.pending === 0 && !final.flushing)
  check('no_storage_or_acknowledgement_warnings', !output.includes('Could not acknowledge persisted protocol') && !output.includes('Could not persist protocol inbox'))
} catch (error) {
  result.error = error.stack; failure = error
} finally {
  try { await stopServer() } catch (error) { result.cleanup_error = error.stack; failure ??= error }
  result.finished_at = new Date().toISOString(); result.lifecycle = 'finished'
  result.passed = !failure && !result.error && !result.cleanup_error && Object.values(result.checks).every(Boolean)
  writeBenchmarkResult(resultPath, result)
}
console.log(JSON.stringify({ passed: result.passed, checks: result.checks, error: result.error, cleanup_error: result.cleanup_error }))
if (!result.passed) process.exitCode = 1

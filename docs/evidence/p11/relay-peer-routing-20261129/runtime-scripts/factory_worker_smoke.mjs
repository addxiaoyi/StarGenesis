/** Factory storage scheduling, actual queue expiry, shutdown and restart on Paper/Folia. */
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
import { offlinePlayerUuid } from './protocol_proxy_smoke_helpers.mjs'
import { buildFactoryWorkerFixture } from './factory_worker_fixture.mjs'

const { values: args } = parseArgs({ options: {
  kind: { type: 'string' }, java: { type: 'string' }, 'server-jar': { type: 'string' },
  'plugin-jar': { type: 'string' }, 'runtime-directory': { type: 'string' }, directory: { type: 'string' },
  result: { type: 'string' }, eula: { type: 'string' },
  'client-module-directory': { type: 'string', default: '.work/arena-e2e' }
} })
for (const key of ['kind', 'java', 'server-jar', 'plugin-jar', 'runtime-directory', 'directory', 'result', 'eula']) assert.ok(args[key], `Missing --${key}`)
assert.ok(['paper', 'folia'].includes(args.kind))
assert.match(readFileSync(resolve(args.eula), 'utf8'), /^eula=true\s*$/m)
const directory = resolve(args.directory), runtime = resolve(args['runtime-directory'])
assert.ok(!existsSync(directory) || readdirSync(directory).length === 0, 'Use an empty test directory')
const java = resolve(args.java), pluginJar = resolve(args['plugin-jar']), serverJar = resolve(args['server-jar'])
assert.ok(!existsSync(resolve(args.result)), 'Do not overwrite a previous result')
const resultPath = resolve(args.result), data = join(directory, 'plugins', 'StarGenesis')
const serverLog = join(directory, 'server.log'), commandLog = join(directory, 'commands.log')
const require = createRequire(join(resolve(args['client-module-directory']), 'package.json'))
const { createBot } = require('mineflayer')
const sha = bytes => createHash('sha256').update(bytes).digest('hex')
const names = ['SgFactoryOwner', 'SgFactoryPeer'], owners = names.map(offlinePlayerUuid)
const seeded = ['00000000-0000-0000-0000-000000001234', '00000000-0000-0000-0000-000000005678']
const checkpoint = join(data, 'factory-v1.checkpoint')
const result = { phase: 'P6 factory storage worker', kind: args.kind, lifecycle: 'running', passed: false,
  started_at: new Date().toISOString(), checks: {}, lifecycles: [], owners, seeded_members: seeded, checkpoints: {},
  script_sha256: sha(readFileSync(fileURLToPath(import.meta.url))), plugin_sha256: sha(readFileSync(pluginJar)),
  server_sha256: sha(readFileSync(serverJar)), scope: 'Two non-operator offline clients and two seeded roster identities on a shared Linux host. Trusted console-only fixture injects bounded delays into real filesystem operations. Checks global heartbeat, actual 30-second queue expiry, close during commit and restart. Synthetic delays do not establish dedicated-hardware performance or external acceptance.' }
const sleep = ms => new Promise(resolvePromise => setTimeout(resolvePromise, ms))
let server, monitor, bots = [], output = '', closing = false, failure, port
function fail(error) { if (!closing) failure ??= error }
function check(name, condition = true) {
  result.checks[name] = Boolean(condition); writeBenchmarkResult(resultPath, result); assert.ok(condition, name)
}
async function until(predicate, label, timeout = 20000) {
  const deadline = Date.now() + timeout
  while (!predicate()) {
    if (failure) throw failure
    if (server && (server.exitCode !== null || server.signalCode !== null)) throw new Error(`Server exited: ${label}`)
    if (Date.now() > deadline) throw new Error(`Timeout ${label}`)
    await sleep(40)
  }
}
function capture(label) {
  const bytes = readFileSync(checkpoint)
  result.checkpoints[label] = { sha256: sha(bytes) }
  writeFileSync(join(directory, 'checkpoints', `${label}.checkpoint`), bytes)
}
async function command(bot, command, expected) {
  await sleep(1100)
  const before = bot.messages.length; appendFileSync(commandLog, `${bot.username} > /genesis ${command}\n`); bot.chat(`/genesis ${command}`)
  await until(() => bot.messages.slice(before).some(text => text.includes(expected)), command)
}
function consoleCommand(text) { appendFileSync(commandLog, `CONSOLE > factoryworker ${text}\n`); server.stdin.write(`factoryworker ${text}\n`) }
async function arm(label, delay, stage = 'ledger') {
  consoleCommand(`arm ${label} ${delay} ${stage}`)
  await until(() => output.includes(`SGFACTORYWORKER ARMED ${label}`), `arm ${label}`)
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
    bots.push(bot); bot.messages = []; bot.windows = 0
    monitorBenchmarkBot(bot, name, { events: [] }, () => closing, fail)
    bot.on('messagestr', message => { bot.messages.push(message); appendFileSync(commandLog, `${name} < ${message}\n`) })
    await waitForBenchmarkBot(bot, name)
    assert.equal(bot.player.uuid, offlinePlayerUuid(name))
  }
}
async function stopServer() {
  closing = true
  const errors = await cleanupBenchmarkResources(bots, server, monitor)
  if (server && monitor && !monitor.isClosed()) { server.kill('SIGKILL'); await Promise.race([monitor.completion, sleep(5000)]) }
  assert.deepEqual(errors, []); if (server) assert.equal(server.exitCode, 0)
  bots = []; server = null; monitor = null
}


try {
  mkdirSync(data, { recursive: true }); mkdirSync(join(directory, 'checkpoints'))
  copyFileSync(resolve(args.eula), join(directory, 'eula.txt'))
  for (const name of ['cache', 'libraries', 'versions']) cpSync(join(runtime, name), join(directory, name), { recursive: true })
  mkdirSync(join(directory, 'config')); copyFileSync(join(runtime, 'config', 'paper-global.yml'), join(directory, 'config', 'paper-global.yml'))
  copyFileSync(pluginJar, join(directory, 'plugins', 'StarGenesis.jar'))
  result.fixture = buildFactoryWorkerFixture({ java, pluginJar, runtime, directory })
  copyFileSync(result.fixture.path, join(directory, 'plugins', 'SgFactoryWorkerFixture.jar'))
  writeFileSync(join(data, 'config.yml'), 'config-version: 1\nintegrations:\n  allow-real-settlement: false\n')
  writeFileSync(join(directory, 'ops.json'), '[]\n')
  const socket = net.createServer(); await new Promise(r => socket.listen(0, '127.0.0.1', r)); port = socket.address().port; await new Promise(r => socket.close(r))
  writeFileSync(join(directory, 'server.properties'), ['server-ip=127.0.0.1', `server-port=${port}`, 'online-mode=false', 'enable-rcon=false', 'view-distance=2', 'simulation-distance=2', 'spawn-protection=0', 'max-players=4', 'level-type=minecraft:flat', 'generate-structures=false', 'generator-settings={"layers":[{"block":"minecraft:bedrock","height":1}],"biome":"minecraft:plains"}', ''].join('\n'))
  if (args.kind === 'folia') writeFileSync(join(directory, 'config', 'folia-global.yml'), '_version: 1\nthreaded-regions:\n  threads: 2\n')
  await startServer()
  await command(bots[0], 'factory org create worker', '已创建，你是所有者')
  for (const member of [owners[1], ...seeded]) await command(bots[0], `factory org add ${member}`, '加入组织')
  await command(bots[0], 'factory create', '四人虚拟工厂已创建并保存')
  capture('initial'); const initial = readFileSync(checkpoint)

  await arm('slow', 2500)
  consoleCommand(`execute slow ${owners[0]} advance 0 1`)
  await until(() => output.includes('SGFACTORYWORKER HELD slow'), 'slow commit entered')
  check('no_publication_before_commit', initial.equals(readFileSync(checkpoint)) && !output.includes('SGFACTORYWORKER REPLY slow'))
  consoleCommand('heartbeat slow')
  await until(() => output.includes('SGFACTORYWORKER REPLY slow') && output.includes('SGFACTORYWORKER HEARTBEAT slow'), 'slow commit reply')
  check('storage_uses_worker', output.includes('SGFACTORYWORKER HELD slow global=false thread=StarGenesis-factory-storage'))
  check('global_heartbeat_during_commit', output.indexOf('SGFACTORYWORKER HEARTBEAT slow') < output.indexOf('SGFACTORYWORKER RELEASED slow'))
  check('reply_returns_on_global', /SGFACTORYWORKER REPLY slow global=true \| .*当前 tick 1/.test(output))
  await command(bots[1], 'factory status', 'tick 1/'); capture('after_slow')

  await arm('expiry', 31500)
  consoleCommand(`pair expiry ${owners[0]} 1`)
  await until(() => output.includes('SGFACTORYWORKER HELD expiry'), 'expiry commit entered')
  consoleCommand('heartbeat expiry')
  const opened = new Promise(resolvePromise => bots[1].once('windowOpen', resolvePromise))
  bots[1].chat('/genesis ecosystem')
  await Promise.race([opened, sleep(5000).then(() => { throw new Error('Unrelated menu blocked by factory storage') })])
  check('unrelated_menu_opens_during_factory_commit', !output.includes('SGFACTORYWORKER RELEASED expiry'))
  bots[1].closeWindow(bots[1].currentWindow)
  await until(() => output.includes('SGFACTORYWORKER REPLY expiry-second'), 'actual queue expiry', 40000)
  check('long_commit_keeps_global_free', output.indexOf('SGFACTORYWORKER HEARTBEAT expiry') < output.indexOf('SGFACTORYWORKER RELEASED expiry'))
  check('admitted_commit_completes_after_deadline', /SGFACTORYWORKER REPLY expiry-first global=true \| .*当前 tick 2/.test(output))
  check('queued_second_advance_expires', output.includes('SGFACTORYWORKER REPLY expiry-second global=true | 工厂请求在队列中已过期'))
  await command(bots[1], 'factory status', 'tick 2/'); capture('after_expiry')

  await arm('shutdown', 2500)
  consoleCommand(`pair shutdown ${owners[0]} 2`)
  await until(() => output.includes('SGFACTORYWORKER HELD shutdown'), 'shutdown commit entered')
  await stopServer(); capture('after_shutdown')
  const stopped = readFileSync(checkpoint), log = readFileSync(serverLog, 'utf8')
  check('shutdown_waits_for_active_commit', log.indexOf('StarGenesis stopped cleanly') > log.indexOf('SGFACTORYWORKER RELEASED shutdown'))
  check('shutdown_suppresses_active_and_queued_replies', !log.includes('SGFACTORYWORKER REPLY shutdown'))
  await startServer()
  await command(bots[0], 'factory status', 'tick 3/'); capture('recovered')
  check('restart_restores_committed_advance_without_queued_advance', stopped.equals(readFileSync(checkpoint)))
  await command(bots[0], 'factory advance 3 1', '当前 tick 4'); capture('after_restart_advance')
  check('restart_accepts_next_valid_advance', true)
  check('no_fixture_or_callback_errors', !/SGFACTORYWORKER ERROR|Could not pass event|Factory worker failed/.test(readFileSync(serverLog, 'utf8')))
  check('clients_remain_non_operators', readFileSync(join(directory, 'ops.json'), 'utf8').trim() === '[]')
  check('real_settlement_disabled', /allow-real-settlement: false/.test(readFileSync(join(data, 'config.yml'), 'utf8')))
  await stopServer()
  check('two_normal_lifecycles', result.lifecycles.length === 2 && result.lifecycles.every(run => run.ready && run.exit_code === 0 && run.signal === null))
  result.passed = true; result.lifecycle = 'completed'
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

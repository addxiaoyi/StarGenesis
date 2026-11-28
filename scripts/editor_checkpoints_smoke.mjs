/** Large legacy editor checkpoints, no-op previews, denied writes and owned-process recovery on Paper/Folia. */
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

const { values: args } = parseArgs({ options: {
  kind: { type: 'string' }, java: { type: 'string' }, 'server-jar': { type: 'string' },
  'plugin-jar': { type: 'string' }, 'fixture-jar': { type: 'string' }, 'runtime-directory': { type: 'string' }, directory: { type: 'string' },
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
const names = ['SgBudgetOwner', 'SgBudgetPeer'], owners = names.map(offlinePlayerUuid)
const recordPath = (domain = 'blueprint', who = 0) => join(data, 'player-state', owners[who], `${domain}.state`)
const recordHash = (domain = 'blueprint', who = 0) => sha(readFileSync(recordPath(domain, who)))
const result = { phase: 'P2/P7 large editor checkpoint recovery', kind: args.kind, lifecycle: 'running', passed: false,
  started_at: new Date().toISOString(), checks: {}, lifecycles: [], owners, checkpoints: {}, views: {},
  script_sha256: sha(readFileSync(fileURLToPath(import.meta.url))), plugin_sha256: sha(readFileSync(pluginJar)),
  server_sha256: sha(readFileSync(serverJar)), scope: 'Two non-operator offline clients on a shared Linux host. '
    + 'Legacy editor histories prepared offline with the specified fixture JAR; actual player menu edits. '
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
  await sleep(260) // Keep the forty-edit history exercise within the shared worker admission rate.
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
// Decode the outer state envelope without reserializing editor checkpoints.
function fields(domain, who = 0) {
  const bytes = readFileSync(recordPath(domain, who)), payload = bytes.subarray(0, -32)
  assert.equal(sha(payload), bytes.subarray(-32).toString('hex'))
  let offset = 24
  const utf = () => { const n = payload.readUInt16BE(offset); offset += 2; const v = payload.subarray(offset, offset + n).toString(); offset += n; return v }
  assert.equal(payload.readInt32BE(0), 0x53475053); assert.equal(payload.readInt32BE(4), 1)
  assert.equal(utf(), domain); const count = payload.readInt32BE(offset); offset += 4
  const map = new Map()
  for (let i = 0; i < count; i++) { const key = utf(), length = payload.readInt32BE(offset); offset += 4; map.set(key, payload.subarray(offset, offset + length)); offset += length }
  assert.equal(offset, payload.length); return map
}
const saved = (domain, who = 0) => fields(domain, who).get(domain === 'arena' ? 'arena-ruleset-saved-v1' : 'blueprint-saved-v1')
async function consoleCommand(command, expected) {
  const before = output.length; appendFileSync(commandLog, `console > ${command}\n`)
  server.stdin.write(`genesis ${command}\n`)
  await until(() => output.slice(before).includes(expected), command)
}

function info(domain, who = 0) {
  const encoded = fields(domain, who).get(`${domain}-editor-checkpoint-v1`)
  assert.ok(encoded.length <= 1048576)
  let offset = domain === 'blueprint' ? 44 : 24
  const count = encoded.readInt32BE(offset); offset += 4
  assert.ok(count >= 0 && count <= 32)
  const read = () => { const n = encoded.readInt32BE(offset); offset += 4; const value = encoded.subarray(offset, offset + n).toString('utf8'); offset += n; return value }
  const saved = JSON.parse(read()), draft = JSON.parse(read())
  const preview = encoded[offset++] ? read() : null
  const history = Array.from({ length: count }, () => JSON.parse(read()))
  assert.equal(offset, encoded.length)
  return { saved, draft, preview, history, bytes: encoded.length }
}
function fixtureCommand(command, parameters) {
  const started = new Date().toISOString()
  const outcome = spawnSync(command, parameters, { encoding: 'utf8', timeout: 60000 })
  result.fixture_processes.push({ command: [command, ...parameters], pid: outcome.pid, started_at: started,
    completed_at: new Date().toISOString(), exit_code: outcome.status, signal: outcome.signal })
  appendFileSync(commandLog, `${command} ${parameters.join(' ')}\n${outcome.stdout ?? ''}${outcome.stderr ?? ''}`)
  assert.equal(outcome.status, 0, outcome.stderr || outcome.error?.message)
}
async function verifyWriteFailure(owner, domain, mutate, saveSlot, saveMessage) {
  const before = recordHash(domain)
  deniedMode = statSync(dirname(recordPath())).mode & 0o777
  chmodSync(dirname(recordPath()), 0o500)
  try { await click(owner, mutate, '无法保存或读取玩家状态') } finally { restoreWrites() }
  check(`${domain}_failed_write_preserves_record`, recordHash(domain) === before)
  await click(owner, saveSlot, saveMessage)
  check(`${domain}_failed_write_preserves_preview`, info(domain).history.length === 0)
  capture(`${domain}-saved-after-failure`, domain)
}
try {
  mkdirSync(data, { recursive: true }); mkdirSync(join(directory, 'checkpoints')); mkdirSync(join(directory, 'fixtures')); mkdirSync(join(data, 'design-imports'))
  copyFileSync(resolve(args.eula), join(directory, 'eula.txt'))
  for (const name of ['cache', 'libraries', 'versions']) cpSync(join(runtime, name), join(directory, name), { recursive: true })
  mkdirSync(join(directory, 'config')); copyFileSync(join(runtime, 'config', 'paper-global.yml'), join(directory, 'config', 'paper-global.yml'))
  copyFileSync(pluginJar, join(directory, 'plugins', 'StarGenesis.jar'))
  writeFileSync(join(data, 'config.yml'), 'config-version: 1\nsimulation:\n  nodes-per-agent-step: 256\nintegrations:\n  allow-real-settlement: false\n')
  const socket = net.createServer(); await new Promise(r => socket.listen(0, '127.0.0.1', r)); port = socket.address().port; await new Promise(r => socket.close(r))
  writeFileSync(join(directory, 'server.properties'), ['server-ip=127.0.0.1', `server-port=${port}`, 'online-mode=false', 'enable-rcon=false', 'view-distance=2', 'simulation-distance=2', 'spawn-protection=0', 'max-players=4', 'level-type=minecraft:flat', 'generate-structures=false', 'generator-settings={"layers":[{"block":"minecraft:bedrock","height":1}],"biome":"minecraft:plains"}', ''].join('\n'))
  if (args.kind === 'folia') writeFileSync(join(directory, 'config', 'folia-global.yml'), '_version: 1\nthreaded-regions:\n  threads: 2\n')

  result.fixture_processes = []
  const fixtureJar = resolve(args['fixture-jar'] ?? pluginJar)
  result.fixture_jar_sha256 = sha(readFileSync(fixtureJar))
  const classes = join(directory, 'fixture-classes'), source = join(dirname(fileURLToPath(import.meta.url)), 'fixtures', 'EditorCheckpointProbe.java')
  result.fixture_source_sha256 = sha(readFileSync(source))
  fixtureCommand(join(dirname(java), 'javac'), ['-cp', fixtureJar, '-d', classes, source])
  for (let i = 0; i < owners.length; i++) {
    const prepared = join(directory, 'fixtures', names[i])
    fixtureCommand(java, ['-Xmx256m', '-cp', `${classes}:${fixtureJar}`, 'dev.stargenesis.paper.EditorCheckpointProbe', 'prepare', prepared, owners[i]])
    fixtureCommand(java, ['-Xmx256m', '-cp', `${classes}:${pluginJar}`, 'dev.stargenesis.paper.EditorCheckpointProbe', 'seed', prepared, owners[i], data])
    for (const domain of ['blueprint', 'arena']) capture(`${domain}-initial-${i}`, domain, i)
  }
  check('legacy_histories_start_near_limit', ['blueprint', 'arena'].every(d => info(d).bytes > 1000000 && info(d).history.length > 20))
  const peerHashes = ['blueprint', 'arena'].map(d => recordHash(d, 1))
  await startServer(); let owner = bots[0]
  await open(owner, 'blueprint', '星舰蓝图编辑器'); await click(owner, 22)
  assert.ok(textAt(owner, 22).includes('genesis:core'))
  const originalRotation = info('blueprint').draft.components[0].rotation
  for (let i = 0; i < 40; i++) {
    const before = recordHash('blueprint'); await click(owner, 49)
    await until(() => recordHash('blueprint') !== before && info('blueprint').draft.components[0].rotation === (originalRotation + i + 1) % 4, `blueprint edit ${i} persists`)
    assert.equal(info('blueprint').draft.components[0].rotation, (originalRotation + i + 1) % 4)
  }
  capture('blueprint-full-history', 'blueprint')
  check('forty_blueprint_edits_remain_persistable', info('blueprint').history.length < 32)
  await click(owner, 52, '蓝图预览')
  await verifyWriteFailure(owner, 'blueprint', 49, 53, '蓝图已验证并保存')
  await click(owner, 22); await click(owner, 49); await click(owner, 49); await click(owner, 52, '蓝图预览')
  capture('blueprint-before-crash', 'blueprint')
  const pendingBlueprint = recordHash('blueprint'), expectedRotation = info('blueprint').history[0].components[0].rotation

  await open(owner, 'arena', '竞技规则集编辑器')
  const originalVersion = Number(info('arena').draft.metadata.version.split('.')[2])
  for (let i = 0; i < 40; i++) {
    const before = recordHash('arena'); await click(owner, 21)
    assert.notEqual(recordHash('arena'), before, `arena edit ${i} persists`)
    assert.equal(info('arena').draft.metadata.version, `1.0.${originalVersion + i + 1}`)
  }
  const beforePreviewHistory = info('arena').history.length
  capture('arena-full-history', 'arena')
  check('forty_arena_edits_remain_persistable', beforePreviewHistory < 32)
  await click(owner, 19, '规则预览 可保存')
  check('arena_preview_keeps_recent_history_in_budget', info('arena').history.length === beforePreviewHistory - 1)
  capture('arena-preview', 'arena')
  const beforeNoop = recordHash('arena')
  await command(owner, 'arena spawn team0 1 0 0', '竞技出生位草稿已更新')
  check('identical_spawn_keeps_preview_and_undo', recordHash('arena') === beforeNoop)
  await verifyWriteFailure(owner, 'arena', 21, 22, '竞技规则集已保存到玩家数据')
  await click(owner, 21); await click(owner, 21); await click(owner, 19, '规则预览 可保存')
  capture('arena-before-crash', 'arena')
  const pendingArena = recordHash('arena'), expectedVersion = info('arena').history[0].metadata.version
  await stopServer(true); await startServer(); owner = bots[0]
  check('both_editors_survive_owned_jvm_kill', recordHash('blueprint') === pendingBlueprint && recordHash('arena') === pendingArena)
  for (const domain of ['blueprint', 'arena']) capture(`${domain}-recovered`, domain)
  await open(owner, 'blueprint', '星舰蓝图编辑器'); await click(owner, 51)
  check('blueprint_undo_resumes_exact_previous_draft', info('blueprint').draft.components[0].rotation === expectedRotation)
  const undoneBlueprint = recordHash('blueprint')
  await click(owner, 53, 'Preview the current blueprint before saving')
  check('blueprint_undo_invalidates_preview', recordHash('blueprint') === undoneBlueprint)
  await click(owner, 52, '蓝图预览'); await click(owner, 53, '蓝图已验证并保存')
  capture('blueprint-final', 'blueprint')
  await open(owner, 'arena', '竞技规则集编辑器'); await click(owner, 20)
  check('arena_undo_resumes_exact_previous_version', info('arena').draft.metadata.version === expectedVersion)
  const undoneArena = recordHash('arena')
  await click(owner, 22, 'Preview the current arena ruleset before saving')
  check('arena_undo_invalidates_preview', recordHash('arena') === undoneArena)
  await click(owner, 19, '规则预览 可保存'); await click(owner, 22, '竞技规则集已保存到玩家数据')
  capture('arena-final', 'arena')
  check('saved_designs_match_committed_editors', ['blueprint', 'arena'].every(d => JSON.parse(saved(d)).metadata.hash === info(d).saved.metadata.hash))
  check('peer_records_are_unchanged', ['blueprint', 'arena'].every((d, i) => recordHash(d, 1) === peerHashes[i]))
  await stopServer(); check('owned_lifecycles_exit', result.lifecycles.length === 2 && result.lifecycles[0].signal === 'SIGKILL' && result.lifecycles[1].exit_code === 0)
  result.passed = Object.values(result.checks).every(Boolean)
} catch (error) { result.error = error.stack ?? String(error); process.exitCode = 1 }
finally {
  try { restoreWrites(); await stopServer() } catch (error) { result.cleanup_error = String(error); result.passed = false; process.exitCode = 1 }
  result.lifecycle = 'completed'; result.completed_at = new Date().toISOString()
  result.server_log_sha256 = existsSync(serverLog) ? sha(readFileSync(serverLog)) : null
  result.command_log_sha256 = existsSync(commandLog) ? sha(readFileSync(commandLog)) : null
  writeBenchmarkResult(resultPath, result); console.log(JSON.stringify({ passed: result.passed, checks: Object.keys(result.checks).length, error: result.error, cleanup_error: result.cleanup_error, result: resultPath }, null, 2))
}

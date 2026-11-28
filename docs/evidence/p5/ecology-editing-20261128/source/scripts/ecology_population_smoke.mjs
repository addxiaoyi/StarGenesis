/** Real ecology editing, population decline, failed-save retry and owned-process recovery. */
import assert from 'node:assert/strict'
import { spawn, spawnSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { appendFileSync, chmodSync, copyFileSync, cpSync, existsSync, mkdirSync, readFileSync, readdirSync, statSync, writeFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import net from 'node:net'
import { delimiter, dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { parseArgs } from 'node:util'
import { captureBenchmarkServerIo, cleanupBenchmarkResources, monitorBenchmarkBot, waitForBenchmarkBot, writeBenchmarkResult } from './server_benchmark.mjs'
import { inventoryItemText, offlinePlayerUuid } from './protocol_proxy_smoke_helpers.mjs'

const { values: args } = parseArgs({ options: {
  kind: { type: 'string' }, java: { type: 'string' }, 'server-jar': { type: 'string' },
  'plugin-jar': { type: 'string' }, 'runtime-directory': { type: 'string' }, directory: { type: 'string' },
  result: { type: 'string' }, eula: { type: 'string' }, 'editing-boundaries': { type: 'boolean', default: false },
  'client-module-directory': { type: 'string', default: '.work/arena-e2e' }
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
const names = ['SgEcoOwner', 'SgEcoPeer'], owners = names.map(offlinePlayerUuid)
const recordPath = (domain = 'ecology', who = 0) => join(data, 'player-state', owners[who], `${domain}.state`)
const recordHash = (domain = 'ecology', who = 0) => sha(readFileSync(recordPath(domain, who)))
const javaVersion = spawnSync(java, ['-version'], { encoding: 'utf8' }); assert.equal(javaVersion.status, 0)
const result = { phase: 'P5 ecology population decline and terminal recovery', kind: args.kind, lifecycle: 'running', passed: false,
  started_at: new Date().toISOString(), checks: {}, lifecycles: [], owners, checkpoints: {}, views: {},
  script_sha256: sha(readFileSync(fileURLToPath(import.meta.url))), plugin_sha256: sha(readFileSync(pluginJar)),
  server_sha256: sha(readFileSync(serverJar)), scope: 'Two non-operator offline clients on a shared Linux host. '
    + 'Real ecology menu edits induce founder deaths; write failure precedes retry and terminal persistence. '
    + 'Only the owned test JVM is killed. No human, physical power-loss or performance acceptance.' }
result.java = `${javaVersion.stdout}${javaVersion.stderr}`.trim()
result.editing_boundaries = args['editing-boundaries']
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
function capture(name) {
  const bytes = readFileSync(recordPath()); result.checkpoints[name] = sha(bytes)
  writeFileSync(join(directory, 'checkpoints', `${name}.state`), bytes)
}
function captureView(name, bot) { result.views[name] = bot.currentWindow.slots.slice(0, 54).map(inventoryItemText) }
async function open(bot, command, title) {
  if (bot.currentWindow) bot.closeWindow(bot.currentWindow)
  const before = bot.windows; bot.chat(`/genesis ${command}`)
  await until(() => bot.windows > before && bot.currentWindow?.slots.some(Boolean), command)
  await sleep(80); assert.ok(JSON.stringify(bot.currentWindow.title).includes(title))
}
async function command(bot, command, expected) {
  await sleep(1100) // Respect the server's normal command-spam limit.
  const before = bot.messages.length; bot.chat(`/genesis ${command}`)
  await until(() => bot.messages.slice(before).some(text => text.includes(expected)), command)
}
async function click(bot, slot, expected, button = 0) {
  const before = bot.contents, messages = bot.messages.length
  appendFileSync(commandLog, `${bot.username} > slot ${slot}, button ${button}\n`)
  await bot.clickWindow(slot, button, 0)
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
    check('clients_online_at_ecology_crash', bots.length === 2 && bots.every(b => !b._client.ended))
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

async function weaken(bot, organismSlot) {
  await click(bot, organismSlot)
  for (let i = 0; i < 3; i++) {
    await click(bot, 45, undefined, 1) // assimilation down to one
    await click(bot, 46) // maintenance up to four
  }
}

function installEcologyCheckpoint(who, encoded) {
  const parts = []
  const int = value => { const bytes = Buffer.alloc(4); bytes.writeInt32BE(value); parts.push(bytes) }
  const utf = value => { const bytes = Buffer.from(value), length = Buffer.alloc(2); length.writeUInt16BE(bytes.length); parts.push(length, bytes) }
  int(0x53475053); int(1); parts.push(Buffer.from(owners[who].replaceAll('-', ''), 'hex'))
  utf('ecology'); int(1); utf('ecosystem-checkpoint-v4'); int(encoded.length); parts.push(encoded)
  const payload = Buffer.concat(parts)
  writeFileSync(recordPath('ecology', who), Buffer.concat([payload, createHash('sha256').update(payload).digest()]))
}

function captureEditing(name, who) {
  const bytes = readFileSync(recordPath('ecology', who))
  result.editing_checkpoints[name] = { owner: owners[who], sha256: sha(bytes) }
  writeFileSync(join(directory, 'editing-checkpoints', `${name}.state`), bytes)
}

async function editingBoundaries() {
  result.editing_checkpoints = {}; result.fixture_processes = []
  result.scope += ' Optional editing checks seed an aged organism and a v4 checkpoint with a legacy empty reaction catalog in private test records.'
  const fixtures = join(directory, 'editing-fixtures'), classes = join(directory, 'editing-classes')
  mkdirSync(fixtures); mkdirSync(classes); mkdirSync(join(directory, 'editing-checkpoints'))
  const source = resolve(dirname(fileURLToPath(import.meta.url)), 'fixtures', 'EcologyEditingProbe.java')
  for (const [executable, arguments_] of [
    [join(dirname(java), 'javac'), ['-cp', pluginJar, '-d', classes, source]],
    [java, ['-cp', `${classes}${delimiter}${pluginJar}`, 'dev.stargenesis.paper.EcologyEditingProbe', 'prepare', ...owners, fixtures]]
  ]) {
    const run = spawnSync(executable, arguments_, { encoding: 'utf8', timeout: 30000 })
    result.fixture_processes.push({ command: [executable, ...arguments_], pid: run.pid, exit_code: run.status })
    appendFileSync(join(directory, 'editing-fixtures.log'), `${run.stdout ?? ''}${run.stderr ?? ''}`)
    assert.equal(run.status, 0, String(run.error ?? run.stderr))
  }
  for (const bot of bots) if (bot.currentWindow) bot.closeWindow(bot.currentWindow)
  installEcologyCheckpoint(0, readFileSync(join(fixtures, 'aged.checkpoint'))); captureEditing('aged-input', 0)
  installEcologyCheckpoint(1, readFileSync(join(fixtures, 'terminal-legacy.checkpoint'))); captureEditing('terminal-input', 1)
  let owner = bots[0], peer = bots[1]
  await open(owner, 'ecosystem', '封闭生态实验室'); await click(owner, 9)
  check('lifespan_menu_explains_age_floor', textAt(owner, 47).includes('寿命 8') && textAt(owner, 47).includes('当前寿命下限 7'))
  const aged = recordHash()
  deniedMode = statSync(dirname(recordPath())).mode & 0o777; chmodSync(dirname(recordPath()), 0o555)
  try { await click(owner, 47, '基因编辑未应用', 1) } finally { restoreWrites() }
  check('failed_lifespan_save_preserves_previous_genome', recordHash() === aged && textAt(owner, 47).includes('寿命 8'))
  await click(owner, 47, undefined, 1); captureEditing('lifespan-floor', 0)
  const floor = recordHash()
  check('lifespan_retry_commits_valid_shortening', textAt(owner, 47).includes('寿命 7') && floor !== aged)
  const beforeMessages = owner.messages.length
  for (let i = 0; i < 3; i++) await click(owner, 47, undefined, 1)
  captureEditing('lifespan-repeat', 0)
  check('lifespan_floor_is_noop_without_save_errors', recordHash() === floor
    && !owner.messages.slice(beforeMessages).some(message => message.includes('未应用')))
  await click(owner, 47); assert.ok(textAt(owner, 47).includes('寿命 8'))
  await click(owner, 47, undefined, 1)
  check('lifespan_can_be_increased_and_returned_to_floor', recordHash() === floor)
  await open(peer, 'ecosystem', '封闭生态实验室'); captureEditing('terminal-migrated', 1)
  const terminal = recordHash('ecology', 1)
  check('terminal_legacy_opens_and_installs_catalog', textAt(peer, 0).includes('生态步 3000') && textAt(peer, 49).includes('生态已结束'))
  await click(peer, 49, '生态步未保存')
  check('migrated_terminal_cannot_advance', recordHash('ecology', 1) === terminal)
  await click(peer, 50)
  check('migrated_terminal_recipe_catalog_is_visible', JSON.stringify(peer.currentWindow.title).includes('生态配方工坊')
    && textAt(peer, 0).includes('ecology:biomass') && textAt(peer, 27).includes('ecology:nutrient'))
  await click(peer, 49, '配方未保存')
  check('migrated_terminal_cannot_add_recipe', recordHash('ecology', 1) === terminal)
  await stopServer(true); await startServer(); owner = bots[0]; peer = bots[1]
  await open(owner, 'ecosystem', '封闭生态实验室'); await click(owner, 9); captureEditing('lifespan-recovered', 0)
  await open(peer, 'ecosystem', '封闭生态实验室'); captureEditing('terminal-recovered', 1)
  check('age_floor_and_terminal_migration_survive_crash', recordHash() === floor
    && recordHash('ecology', 1) === terminal && textAt(owner, 47).includes('寿命 7') && textAt(peer, 0).includes('生态步 3000'))
  await click(owner, 49); captureEditing('aged-next-step', 0)
  check('natural_death_happens_on_next_step', textAt(owner, 0).includes('生态步 7')
    && !owner.currentWindow.slots.slice(9, 45).some(item => inventoryItemText(item).startsWith('个体 0\n')))
  check('peer_terminal_stays_unchanged_after_owner_step', recordHash('ecology', 1) === terminal)
}

try {
  mkdirSync(data, { recursive: true }); mkdirSync(join(directory, 'checkpoints')); writeBenchmarkResult(resultPath, result)
  copyFileSync(resolve(args.eula), join(directory, 'eula.txt'))
  for (const name of ['cache', 'libraries', 'versions']) cpSync(join(runtime, name), join(directory, name), { recursive: true })
  mkdirSync(join(directory, 'config')); copyFileSync(join(runtime, 'config', 'paper-global.yml'), join(directory, 'config', 'paper-global.yml'))
  copyFileSync(pluginJar, join(directory, 'plugins', 'StarGenesis.jar'))
  const socket = net.createServer(); await new Promise(resolvePromise => socket.listen(0, '127.0.0.1', resolvePromise)); port = socket.address().port
  await new Promise(resolvePromise => socket.close(resolvePromise))
  writeFileSync(join(directory, 'server.properties'), ['server-ip=127.0.0.1', `server-port=${port}`, 'online-mode=false', 'enable-rcon=false',
    'view-distance=2', 'simulation-distance=2', 'spawn-protection=0', 'max-players=4', 'level-type=minecraft:flat', 'generate-structures=false',
    'generator-settings={"layers":[{"block":"minecraft:bedrock","height":1}],"biome":"minecraft:plains"}', ''].join('\n'))
  if (args.kind === 'folia') writeFileSync(join(directory, 'config', 'folia-global.yml'), '_version: 1\nthreaded-regions:\n  threads: 2\n')
  await startServer(); let owner = bots[0]
  await open(owner, 'ecosystem', '封闭生态实验室'); capture('initial'); captureView('initial', owner)
  await open(bots[1], 'ecosystem', '封闭生态实验室'); const peer = recordHash('ecology', 1)
  check('initial_population_has_three_founders', textAt(owner, 6).includes('种群 3'))
  await weaken(owner, 9); capture('edited'); const beforeStep = recordHash()
  deniedMode = statSync(dirname(recordPath())).mode & 0o777; chmodSync(dirname(recordPath()), 0o555)
  try { await click(owner, 49, '生态步未保存') } finally { restoreWrites() }
  check('failed_step_preserves_population_and_saved_bytes', recordHash() === beforeStep
    && textAt(owner, 0).includes('生态步 0') && textAt(owner, 6).includes('种群 3'))
  await click(owner, 49); capture('declined'); captureView('declined', owner)
  check('retry_commits_founder_death_without_any_birth', textAt(owner, 0).includes('生态步 1')
    && textAt(owner, 6).includes('种群 2') && textAt(owner, 8).includes('出生 0 / 死亡 1'))
  const declined = recordHash()
  await open(owner, 'ecosystem', '封闭生态实验室')
  check('declining_population_reopens_without_changing_state', recordHash() === declined && textAt(owner, 6).includes('种群 2'))
  await weaken(owner, 9); await weaken(owner, 10); capture('before-extinction')
  await click(owner, 49, 'EXTINCT'); capture('extinct'); captureView('extinct', owner)
  check('extinction_is_persisted_with_correct_totals', textAt(owner, 0).includes('生态步 2')
    && textAt(owner, 6).includes('种群 0') && textAt(owner, 8).includes('出生 0 / 死亡 3')
    && textAt(owner, 49).includes('生态已结束'))
  const extinct = recordHash()
  await click(owner, 49, '生态步未保存')
  check('terminal_retry_cannot_change_checkpoint', recordHash() === extinct)
  await stopServer(true); await startServer(); owner = bots[0]
  check('owned_process_crash_preserves_terminal_bytes', recordHash() === extinct)
  await open(owner, 'ecosystem', '封闭生态实验室'); capture('recovered'); captureView('recovered', owner)
  check('terminal_state_is_readable_after_restart', textAt(owner, 0).includes('生态步 2')
    && textAt(owner, 6).includes('种群 0') && textAt(owner, 49).includes('生态已结束') && recordHash() === extinct)
  await click(owner, 49, '生态步未保存')
  check('recovered_terminal_retry_is_unchanged', recordHash() === extinct)
  await open(owner, 'ecosystem reset', '封闭生态实验室'); capture('reset')
  check('reset_starts_a_fresh_ecosystem', textAt(owner, 0).includes('生态步 0') && textAt(owner, 6).includes('种群 3'))
  await click(owner, 49); capture('reset-step')
  check('reset_can_advance_and_save', textAt(owner, 0).includes('生态步 1'))
  check('peer_state_is_unchanged', recordHash('ecology', 1) === peer)
  check('real_settlement_remains_disabled', /allow-real-settlement:\s*false/.test(readFileSync(join(data, 'config.yml'), 'utf8')))
  if (args['editing-boundaries']) await editingBoundaries()
  await stopServer(); check('owned_lifecycles_exit', result.lifecycles.length === (args['editing-boundaries'] ? 3 : 2)
    && result.lifecycles.slice(0, -1).every(run => run.signal === 'SIGKILL') && result.lifecycles.at(-1).exit_code === 0)
  result.passed = Object.values(result.checks).every(Boolean)
} catch (error) { result.error = error.stack ?? String(error); process.exitCode = 1 }
finally {
  try { restoreWrites(); await stopServer() } catch (error) { result.cleanup_error = String(error); result.passed = false; process.exitCode = 1 }
  result.lifecycle = 'completed'; result.completed_at = new Date().toISOString()
  result.server_log_sha256 = existsSync(serverLog) ? sha(readFileSync(serverLog)) : null
  result.command_log_sha256 = existsSync(commandLog) ? sha(readFileSync(commandLog)) : null
  writeBenchmarkResult(resultPath, result); console.log(JSON.stringify({ passed: result.passed, checks: Object.keys(result.checks).length, error: result.error, cleanup_error: result.cleanup_error, result: resultPath }, null, 2))
}

/** Ecology reopen, bounded edits, migration and recipe-return storage failures on Paper/Folia. */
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
const names = ['SgEcoRead', 'SgEcoPeer'], owners = names.map(offlinePlayerUuid)
const recordPath = (domain = 'ecology', who = 0) => join(data, 'player-state', owners[who], `${domain}.state`)
const recordHash = (domain = 'ecology', who = 0) => sha(readFileSync(recordPath(domain, who)))
const result = { phase: 'P5 ecology menu storage consistency', kind: args.kind, lifecycle: 'running', passed: false,
  started_at: new Date().toISOString(), checks: {}, lifecycles: [], owners, checkpoints: {}, views: {}, observations: [], failures: [], migrations: [], cursor_updates: 0,
  script_sha256: sha(readFileSync(fileURLToPath(import.meta.url))), plugin_sha256: sha(readFileSync(pluginJar)),
  server_sha256: sha(readFileSync(serverJar)), scope: 'Two non-operator offline clients on a shared Linux host. Player-created current ecosystems; explicitly prepared valid v1/v2/v3 and empty-catalog v4 records for migration. One owned JVM SIGKILL and normal restart; no human, machine power-loss or timing acceptance.' }
const sleep = ms => new Promise(resolvePromise => setTimeout(resolvePromise, ms))
let server, monitor, bots = [], output = '', closing = false, failure, port
function fail(error) { if (!closing) failure ??= error }
function check(name, condition = true) { result.checks[name] = Boolean(condition); writeBenchmarkResult(resultPath, result) }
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
    // Mineflayer does not consume the 1.21.11 cursor updates. Apply the server's actual
    // carried item so cancelled clicks cannot leave an optimistic item on the next empty slot.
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
    check('clients_online_at_ecology_crash', bots.length === 2 && bots.every(b => !b._client.ended))
    server.kill('SIGKILL'); await Promise.race([monitor.completion, sleep(10000)])
    assert.ok(monitor.isClosed()); assert.equal(server.signalCode, 'SIGKILL')
  }
  const errors = await cleanupBenchmarkResources(bots, server, monitor)
  if (server && monitor && !monitor.isClosed()) { server.kill('SIGKILL'); await Promise.race([monitor.completion, sleep(5000)]) }
  assert.deepEqual(errors, []); if (server && !kill) assert.equal(server.exitCode, 0)
  bots = []; server = null; monitor = null
}

const int = n => { const b = Buffer.alloc(4); b.writeInt32BE(n); return b }
const long = n => { const b = Buffer.alloc(8); b.writeBigInt64BE(BigInt(n)); return b }
const string = value => Buffer.concat([int(Buffer.byteLength(value)), Buffer.from(value)])
const utf = value => { const b = Buffer.alloc(2); b.writeUInt16BE(Buffer.byteLength(value)); return Buffer.concat([b, Buffer.from(value)]) }
const currentKey = 'ecosystem-checkpoint-v4'
function fields() {
  const bytes = readFileSync(recordPath()), payload = bytes.subarray(0, -32)
  assert.equal(sha(payload), bytes.subarray(-32).toString('hex'))
  assert.equal(payload.readInt32BE(0), 0x53475053); assert.equal(payload.readInt32BE(4), 1)
  assert.equal(payload.subarray(8, 24).toString('hex'), owners[0].replaceAll('-', ''))
  let at = 24
  const readUtf = () => { const size = payload.readUInt16BE(at); at += 2; const value = payload.subarray(at, at + size).toString(); at += size; return value }
  assert.equal(readUtf(), 'ecology'); const count = payload.readInt32BE(at); at += 4
  const entries = []
  for (let i = 0; i < count; i++) { const key = readUtf(), size = payload.readInt32BE(at); at += 4; entries.push([key, payload.subarray(at, at + size)]); at += size }
  assert.equal(at, payload.length); return new Map(entries)
}
function install(entries) {
  const ordered = [...entries].sort(([a], [b]) => a.localeCompare(b))
  const payload = Buffer.concat([int(0x53475053), int(1), Buffer.from(owners[0].replaceAll('-', ''), 'hex'), utf('ecology'), int(ordered.length),
    ...ordered.flatMap(([key, value]) => [utf(key), int(value.length), value])])
  writeFileSync(recordPath(), Buffer.concat([payload, createHash('sha256').update(payload).digest()]))
}
// Fixed, valid initial states in all historical wire formats. The v4 fixture has
// an empty reaction catalog, so opening it must still perform a real migration.
function legacy(version) {
  const ownerBytes = Buffer.from(owners[0].replaceAll('-', ''), 'hex')
  const seed = BigInt.asIntN(64, ownerBytes.readBigUInt64BE(0) ^ ownerBytes.readBigUInt64BE(8))
  const world = 'eco-' + owners[0].replaceAll('-', ''), engine = `ecology/${version}`
  const founders = [[3, 1, 48, 4, 1], [2, 1, 72, 6, 1], [1, 1, 96, 8, 2]]
  const founderBytes = Buffer.concat([int(3), ...founders.flatMap(row => [...row.slice(0, 4).map(int), long(row[4])])])
  const settings = Buffer.concat([string(world), long(seed), int(24), long(3000), long(128), int(8), int(6),
    ...(version >= 2 ? [int(24)] : []), int(180), founderBytes, ...(version >= 3 ? [int(0), int(0), int(0)] : [])])
  const organisms = Buffer.concat([int(3), ...founders.flatMap((row, n) => [long(n), ...row.slice(0, 4).map(int), long(0), long(row[4]), ...(version === 4 ? [int(0)] : [])])])
  const stateCells = Buffer.concat([int(64), ...Array.from({ length: 64 }, (_, i) => [long(i === 0 ? 128 : 0), long(0)]).flat()])
  const wireCells = Buffer.concat([int(64), ...Array.from({ length: 64 }, (_, i) => [int(i), long(i === 0 ? 128 : 0), long(0)]).flat()])
  const hash = sha(Buffer.concat([string(engine), settings, long(0), long(128), long(0), ...(version >= 3 ? [int(0)] : []),
    ...(version === 4 ? [stateCells] : []), ...(version >= 2 ? [long(4), long(0), long(0), long(0)] : []),
    long(3), long(0), long(0), long(0), long(0), organisms]))
  const statistics = Buffer.concat([int(3), int(3), long(1), int(2000), long(0), long(0), long(0), long(0), long(131),
    ...(version >= 2 ? [long(0), long(0), long(4), long(0), long(4)] : [])])
  return Buffer.concat([int(0x53474543), int(version), settings, ...(version >= 2 ? [long(4)] : []),
    string(engine), string(world), long(seed), long(0), long(128), long(0), ...(version >= 3 ? [int(0)] : []),
    ...(version === 4 ? [wireCells] : []), statistics, string(hash), organisms])
}
const same = (a, b) => JSON.stringify(a) === JSON.stringify(b)
const view = bot => bot.currentWindow ? { id: bot.currentWindow.id, title: bot.currentWindow.title,
  slots: bot.currentWindow.slots.slice(0, bot.currentWindow.inventoryStart).map(inventoryItemText) } : null
function observation() {
  const stat = statSync(recordPath(), { bigint: true })
  return { sha256: recordHash(), inode: String(stat.ino), mtime_ns: String(stat.mtimeNs), ctime_ns: String(stat.ctimeNs), bytes: Number(stat.size) }
}
async function withMode(path, mode, action) {
  const original = statSync(path).mode & 0o777
  try { chmodSync(path, mode); await action() } finally { chmodSync(path, original) }
}
async function observeClick(bot, slot, button = 0) {
  const messages = bot.messages.length, log = output.length
  appendFileSync(commandLog, `${bot.username} > observed slot ${slot} button ${button}\n`)
  await bot.clickWindow(slot, button, 0); await sleep(250)
  if (failure) throw failure
  return { messages: bot.messages.slice(messages), server_output: output.slice(log) }
}
async function openOutcome(bot, commandText = 'ecosystem', close = true) {
  if (close && bot.currentWindow) bot.closeWindow(bot.currentWindow)
  await sleep(1100)
  const windows = bot.windows, messages = bot.messages.length
  appendFileSync(commandLog, `${bot.username} > /genesis ${commandText}\n`); bot.chat(`/genesis ${commandText}`)
  await until(() => bot.windows > windows || bot.messages.slice(messages).some(m => /无法|无效|未保存|未完成/.test(m)), commandText)
  await sleep(120)
  return { opened: bot.windows > windows, messages: bot.messages.slice(messages), view: view(bot) }
}
async function unchangedOpen(bot, label, denyWrite = false) {
  const before = observation(); let attempt
  if (denyWrite) await withMode(dirname(recordPath()), 0o500, async () => { attempt = await openOutcome(bot) })
  else attempt = await openOutcome(bot)
  const after = observation(); result.observations.push({ label, before, after, ...attempt })
  check(label, attempt.opened && same(before, after))
  if (!attempt.opened) await open(bot, 'ecosystem', '封闭生态实验室')
}
async function failedMutation(bot, label, slot, expected, mode = 0o500) {
  const before = readFileSync(recordPath()), beforeView = view(bot), messages = bot.messages.length
  await withMode(mode === 0 ? recordPath() : dirname(recordPath()), mode, async () => { await click(bot, slot, expected) })
  const afterView = view(bot), replies = bot.messages.slice(messages)
  capture(label, 'ecology'); result.failures.push({ label, before_view: beforeView, after_view: afterView, messages: replies })
  check(label, before.equals(readFileSync(recordPath())) && same(beforeView, afterView))
}
try {
  mkdirSync(data, { recursive: true }); mkdirSync(join(directory, 'checkpoints'))
  copyFileSync(resolve(args.eula), join(directory, 'eula.txt'))
  for (const name of ['cache', 'libraries', 'versions']) cpSync(join(runtime, name), join(directory, name), { recursive: true })
  mkdirSync(join(directory, 'config')); copyFileSync(join(runtime, 'config', 'paper-global.yml'), join(directory, 'config', 'paper-global.yml'))
  copyFileSync(pluginJar, join(directory, 'plugins', 'StarGenesis.jar'))
  writeFileSync(join(data, 'config.yml'), 'config-version: 1\nintegrations:\n  allow-real-settlement: false\n')
  writeFileSync(join(directory, 'ops.json'), '[]\n')
  const socket = net.createServer(); await new Promise(r => socket.listen(0, '127.0.0.1', r)); port = socket.address().port; await new Promise(r => socket.close(r))
  writeFileSync(join(directory, 'server.properties'), ['server-ip=127.0.0.1', `server-port=${port}`, 'online-mode=false', 'enable-rcon=false', 'view-distance=2', 'simulation-distance=2', 'spawn-protection=0', 'max-players=4', 'level-type=minecraft:flat', 'generate-structures=false', 'generator-settings={"layers":[{"block":"minecraft:bedrock","height":1}],"biome":"minecraft:plains"}', ''].join('\n'))
  if (args.kind === 'folia') writeFileSync(join(directory, 'config', 'folia-global.yml'), '_version: 1\nthreaded-regions:\n  threads: 2\n')
  await startServer(); let owner = bots[0]
  for (const bot of bots) await open(bot, 'ecosystem', '封闭生态实验室')
  capture('initial', 'ecology'); const peer = recordHash('ecology', 1), initial = fields().get(currentKey)
  await unchangedOpen(owner, 'reopen_current_does_not_replace_file')
  await unchangedOpen(owner, 'reopen_current_with_denied_writes', true)
  await click(owner, 50)
  const recipeView = view(owner), beforeReturn = observation()
  let attempt
  await withMode(dirname(recordPath()), 0o500, async () => { attempt = await observeClick(owner, 53) })
  result.observations.push({ label: 'return_with_denied_writes', before: beforeReturn, after: observation(), ...attempt, view: view(owner) })
  check('recipe_return_with_denied_writes_opens_existing_ecosystem', same(beforeReturn, observation()) && JSON.stringify(owner.currentWindow?.title).includes('封闭生态实验室')
    && !attempt.server_output.includes('Could not pass event'))
  if (!JSON.stringify(owner.currentWindow?.title).includes('生态配方工坊')) await click(owner, 50)
  const beforeReadReturn = view(owner), bytesBeforeRead = readFileSync(recordPath())
  await withMode(recordPath(), 0, async () => { attempt = await observeClick(owner, 53) })
  result.failures.push({ label: 'recipe_return_read_failure', before_view: beforeReadReturn, after_view: view(owner), ...attempt })
  check('recipe_return_read_failure_is_reported_and_keeps_draft', same(beforeReadReturn, view(owner)) && bytesBeforeRead.equals(readFileSync(recordPath()))
    && attempt.messages.some(m => m.includes('无法保存或读取玩家状态')) && !attempt.server_output.includes('Could not pass event'))
  await click(owner, 53); assert.ok(JSON.stringify(owner.currentWindow.title).includes('封闭生态实验室'))
  check('recipe_return_read_retry_succeeds')
  await click(owner, 9); await click(owner, 45) // founder assimilation reaches its upper bound of four
  capture('gene-bound', 'ecology')
  const bounded = observation()
  await withMode(dirname(recordPath()), 0o500, async () => { attempt = await observeClick(owner, 45) })
  result.observations.push({ label: 'bounded_gene_denied', before: bounded, after: observation(), ...attempt })
  check('bounded_gene_click_does_not_write_or_report_save_failure', same(bounded, observation()) && !attempt.messages.some(m => m.includes('未应用')))
  const beforeRepeat = observation(); await click(owner, 45)
  result.observations.push({ label: 'bounded_gene_normal', before: beforeRepeat, after: observation() })
  check('bounded_gene_click_does_not_replace_identical_file', same(beforeRepeat, observation()))
  await failedMutation(owner, 'gene-write-denied', 46, '基因编辑未应用')
  await click(owner, 46); capture('gene-retry', 'ecology')
  check('real_gene_edit_retry_commits', textAt(owner, 46).includes('代谢成本 2'))
  await failedMutation(owner, 'step-write-denied', 49, '生态步未保存')
  await click(owner, 49); capture('step-retry', 'ecology')
  check('step_retry_advances_once', textAt(owner, 0).includes('生态步 1'))
  await click(owner, 50)
  await failedMutation(owner, 'recipe-add-denied', 49, '配方未保存')
  await click(owner, 49, '已保存配方'); capture('recipe-added', 'ecology')
  await failedMutation(owner, 'recipe-remove-denied', 47, '配方未删除')
  await click(owner, 47, '已删除配方'); capture('recipe-removed', 'ecology')
  check('recipe_remove_retry_commits', textAt(owner, 46).includes('暂无已保存配方'))
  await click(owner, 53)
  // A reset is a real mutation and still requires durable storage.
  const resetBytes = readFileSync(recordPath()), resetView = view(owner)
  await withMode(dirname(recordPath()), 0o500, async () => { attempt = await openOutcome(owner, 'ecosystem reset', false) })
  check('reset_failure_preserves_committed_state_and_open_view', !attempt.opened && resetBytes.equals(readFileSync(recordPath())) && same(resetView, view(owner)))
  await open(owner, 'ecosystem reset', '封闭生态实验室'); capture('reset-retry', 'ecology')
  check('reset_retry_recreates_initial_ecosystem', fields().get(currentKey).equals(initial))
  for (const version of [1, 2, 3, 4]) {
    const key = `ecosystem-checkpoint-v${version}`
    install(new Map([[key, legacy(version)]])); capture(`v${version}-input`, 'ecology')
    const migrationBefore = observation()
    await withMode(dirname(recordPath()), 0o500, async () => { attempt = await openOutcome(owner) })
    check(`v${version}_migration_requires_successful_save`, !attempt.opened && same(migrationBefore, observation()))
    await open(owner, 'ecosystem', '封闭生态实验室'); capture(`v${version}-migrated`, 'ecology')
    assert.ok(fields().has(currentKey)); assert.equal(fields().get(currentKey).readInt32BE(4), 4)
    check(`v${version}_migration_preserves_population_and_energy`, textAt(owner, 0).includes('生态步 0') && textAt(owner, 6).includes('种群 3')
      && textAt(owner, 8).includes('守恒总能量 4') && textAt(owner, 8).includes('总物质 131'))
    result.migrations.push({ version, source_key: key, current_sha256: sha(fields().get(currentKey)) })
    await unchangedOpen(owner, `v${version}_migrated_reopen_does_not_write`, true)
  }
  // Existing valid current bytes win over retained invalid older fields; damaged current bytes never fall back.
  const migrated = fields().get(currentKey), oldFields = new Map([[currentKey, migrated], ['ecosystem-checkpoint-v3', Buffer.from([0])],
    ['ecosystem-checkpoint-v2', Buffer.from([0])], ['ecosystem-checkpoint-v1', Buffer.from([0])]])
  install(oldFields); capture('current-priority-input', 'ecology')
  await unchangedOpen(owner, 'current_field_ignores_obsolete_invalid_inner_fields', true)
  capture('current-priority', 'ecology')
  const corrupt = Buffer.from(migrated); corrupt[0] = 0
  install(new Map([[currentKey, corrupt], ['ecosystem-checkpoint-v3', legacy(3)]])); capture('corrupt-current-input', 'ecology')
  const damagedBytes = readFileSync(recordPath()); attempt = await openOutcome(owner)
  check('damaged_current_never_falls_back_or_overwrites', !attempt.opened && damagedBytes.equals(readFileSync(recordPath())) && attempt.messages.some(m => m.includes('生态实验存档无效')))
  capture('corrupt-current-after', 'ecology')
  install(new Map([[currentKey, migrated]])); await open(owner, 'ecosystem', '封闭生态实验室')
  await click(owner, 50); await click(owner, 49, '已保存配方'); await click(owner, 53); await click(owner, 49)
  capture('before-crash', 'ecology'); const committed = recordHash()
  await failedMutation(owner, 'precrash-step-denied', 49, '生态步未保存')
  await stopServer(true); await startServer(); owner = bots[0]
  await unchangedOpen(owner, 'recovered_current_opens_without_write', true); capture('recovered', 'ecology')
  check('crash_recovers_exact_committed_ecosystem', recordHash() === committed && textAt(owner, 0).includes('生态步 1'))
  await click(owner, 50)
  check('crash_recovers_saved_recipe', textAt(owner, 46).includes('player:recipe-01'))
  await click(owner, 47, '已删除配方'); await click(owner, 53); await click(owner, 49)
  capture('final', 'ecology'); check('recovered_ecosystem_can_continue', textAt(owner, 0).includes('生态步 2'))
  check('peer_ecosystem_unchanged', recordHash('ecology', 1) === peer); capture('peer-final', 'ecology', 1)
  check('real_settlement_disabled', /allow-real-settlement: false/.test(readFileSync(join(data, 'config.yml'), 'utf8')))
  await stopServer(); check('owned_lifecycles_exit', result.lifecycles.length === 2 && result.lifecycles[0].signal === 'SIGKILL' && result.lifecycles[1].exit_code === 0)
  assert.deepEqual(Object.entries(result.checks).filter(([, passed]) => !passed).map(([name]) => name), [], 'All ecology menu checks must pass')
  result.passed = true; result.lifecycle = 'completed'
} catch (error) {
  result.lifecycle = 'failed'; result.error = error.stack ?? String(error); process.exitCode = 1
} finally {
  if (server) {
    try { await stopServer() } catch (error) { result.cleanup_error = error.stack ?? String(error); process.exitCode = 1 }
  }
  result.completed_at = new Date().toISOString()
  for (const [file, key] of [[serverLog, 'server_log_sha256'], [commandLog, 'command_log_sha256']]) if (existsSync(file)) result[key] = sha(readFileSync(file))
  writeBenchmarkResult(resultPath, result)
  console.log(JSON.stringify({ result: resultPath, passed: result.passed, checks: Object.keys(result.checks).length, error: result.error }))
}

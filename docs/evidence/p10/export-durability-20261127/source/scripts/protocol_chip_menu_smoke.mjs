/** Real chip-menu reset, stale-state and storage-failure regression on Paper/Folia. */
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
const names = ['SgChipOwner', 'SgChipPeer'], owners = names.map(offlinePlayerUuid)
const recordPath = (domain = 'protocol-chips', who = 0) => join(data, 'player-state', owners[who], `${domain}.state`)
const recordHash = (domain = 'protocol-chips', who = 0) => sha(readFileSync(recordPath(domain, who)))
const result = { phase: 'P4 current protocol chip menu state', kind: args.kind, lifecycle: 'running', passed: false,
  started_at: new Date().toISOString(), checks: {}, lifecycles: [], owners, checkpoints: {}, views: {},
  script_sha256: sha(readFileSync(fileURLToPath(import.meta.url))), plugin_sha256: sha(readFileSync(pluginJar)),
  server_sha256: sha(readFileSync(serverJar)), scope: 'Two non-operator offline players on a shared Linux host. One owned JVM SIGKILL and normal restart. No human, physical power-loss or performance acceptance.' }
const sleep = ms => new Promise(resolvePromise => setTimeout(resolvePromise, ms))
let server, monitor, bots = [], output = '', closing = false, failure, port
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
function envelope(domain = 'protocol-chips', who = 0) {
  const bytes = readFileSync(recordPath(domain, who)), payload = bytes.subarray(0, -32)
  assert.equal(sha(payload), bytes.subarray(-32).toString('hex'))
  assert.equal(payload.readInt32BE(0), 0x53475053); assert.equal(payload.readInt32BE(4), 1)
  assert.equal(payload.subarray(8, 24).toString('hex'), owners[who].replaceAll('-', ''))
  let offset = 24
  const utf = () => { const n = payload.readUInt16BE(offset); offset += 2; const value = payload.subarray(offset, offset + n).toString('utf8'); offset += n; return value }
  assert.equal(utf(), domain); const count = payload.readInt32BE(offset); offset += 4
  const fields = new Map()
  for (let i = 0; i < count; i++) {
    const key = utf(), length = payload.readInt32BE(offset); offset += 4
    fields.set(key, { value: payload.subarray(offset, offset + length), offset }); offset += length
  }
  assert.equal(offset, payload.length); return { payload, fields }
}
const starter = 'genesis:protocol'
function chip(who = 0) {
  const bytes = envelope('protocol-chips', who).fields.get('protocol-chips-v1').value
  assert.equal(bytes.readInt32BE(0), 0x53475043); assert.equal(bytes.readInt32BE(4), 1)
  assert.equal(bytes.subarray(8, 24).toString('hex'), owners[who].replaceAll('-', ''))
  let offset = 28
  const string = () => { const n = bytes.readInt32BE(offset); offset += 4; const value = bytes.subarray(offset, offset + n).toString('utf8'); offset += n; return value }
  const unlocked = Array.from({ length: bytes.readInt32BE(24) }, string), equipped = string()
  assert.equal(offset, bytes.length); return { unlocked, equipped }
}
const empty = { unlocked: [], equipped: '' }
const unlocked = { unlocked: [starter], equipped: '' }
const equipped = { unlocked: [starter], equipped: starter }
function replaceChip(state, corrupt = false) {
  const current = envelope(), field = current.fields.get('protocol-chips-v1')
  const int = n => { const value = Buffer.alloc(4); value.writeInt32BE(n); return value }
  const string = value => Buffer.concat([int(Buffer.byteLength(value)), Buffer.from(value)])
  const inner = Buffer.concat([int(corrupt ? 0 : 0x53475043), int(1), Buffer.from(owners[0].replaceAll('-', ''), 'hex'),
    int(state.unlocked.length), ...[...state.unlocked].sort().map(string), string(state.equipped)])
  const payload = Buffer.concat([current.payload.subarray(0, field.offset - 4), int(inner.length), inner])
  assert.equal(current.fields.size, 1)
  writeFileSync(recordPath(), Buffer.concat([payload, createHash('sha256').update(payload).digest()]))
}
async function withMode(path, mode, action) {
  const original = statSync(path).mode & 0o777
  try { chmodSync(path, mode); await action() } finally { chmodSync(path, original) }
}
async function action(bot, expected, title) {
  await click(bot, 15, expected)
  if (title) await until(() => textAt(bot, 15).includes(title), `action title ${title}`)
}
async function deliver(from, to, sequence) {
  const start = bots[to].messages.length
  await command(bots[from], `protocol send ${names[to]} ${sequence}`, '消息已排队')
  await until(() => bots[to].messages.slice(start).some(text => text.includes('收件箱新增 1 条')), `durable delivery ${sequence}`)
}
function held(bot) { return { id: bot.currentWindow.id, title: bot.currentWindow.title, action: textAt(bot, 15) } }
async function failedAction(label, path, mode, state) {
  const bytes = readFileSync(recordPath()), view = held(bots[0])
  await withMode(path, mode, async () => {
    await action(bots[0], '协议芯片状态未更改')
    assert.deepEqual(held(bots[0]), view)
  })
  assert.ok(readFileSync(recordPath()).equals(bytes)); assert.deepEqual(chip(), state)
  capture(label, 'protocol-chips'); captureView(label, bots[0]); check(label)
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
  await open(owner, 'protocol', '协议芯片')
  await action(owner, '已解锁公开入门协议芯片', '装备芯片')
  assert.deepEqual(chip(), unlocked); capture('before-reset-unlocked', 'protocol-chips'); captureView('before-reset-unlocked', owner)
  await command(owner, 'protocol reset', '协议芯片已重置')
  assert.deepEqual(chip(), empty); capture('reset-empty', 'protocol-chips'); captureView('reset-empty', owner)
  // The old JAR still displays equip here. Click it and test the durable state, not feedback wording.
  await action(owner, '协议芯片')
  capture('after-reset-click', 'protocol-chips'); captureView('after-reset-click', owner)
  check('reset_open_menu_next_click_unlocks_without_resurrecting_equipment', JSON.stringify(chip()) === JSON.stringify(unlocked))
  await until(() => textAt(owner, 15).includes('装备芯片'), 'unlock action after reset')
  await action(owner, '已装备协议芯片', '卸下芯片')
  await command(owner, 'protocol reset', '协议芯片已重置')
  assert.deepEqual(chip(), empty); await until(() => textAt(owner, 15).includes('解锁公开芯片'), 'reset equipped menu')
  capture('reset-equipped-empty', 'protocol-chips')
  await action(owner, '已解锁公开入门协议芯片', '装备芯片')
  assert.deepEqual(chip(), unlocked); check('reset_equipped_menu_refreshes_to_unlock')
  await action(owner, '已装备协议芯片', '卸下芯片')
  await open(bots[1], 'protocol', '协议芯片')
  await action(bots[1], '已解锁公开入门协议芯片', '装备芯片')
  await action(bots[1], '已装备协议芯片', '卸下芯片')
  await deliver(0, 1, 101); capture('peer-received-101', 'protocol-inbox', 1)
  check('equipped_sender_delivers_to_equipped_peer')
  await action(owner, '已卸下协议芯片', '装备芯片'); assert.deepEqual(chip(), unlocked)
  const peerInbox = recordHash('protocol-inbox', 1)
  await command(owner, `protocol send ${names[1]} 102`, '请先在 /genesis protocol 中解锁并装备')
  check('unequipped_sender_is_rejected_without_delivery', peerInbox === recordHash('protocol-inbox', 1))
  await action(owner, '已装备协议芯片', '卸下芯片'); await deliver(1, 0, 103)
  await open(owner, 'protocol inbox', '协议收件箱'); const inboxView = held(owner), inboxHash = recordHash('protocol-inbox')
  captureView('inbox-before-reset', owner)
  await command(owner, 'protocol reset', '协议芯片已重置')
  assert.deepEqual(held(owner), inboxView); assert.deepEqual(chip(), empty); captureView('inbox-after-reset', owner)
  check('reset_preserves_unrelated_inbox_window_and_messages', recordHash('protocol-inbox') === inboxHash)
  await command(bots[1], `protocol send ${names[0]} 104`, '目标玩家尚未装备兼容的协议芯片')
  check('reset_recipient_is_rejected_without_delivery', recordHash('protocol-inbox') === inboxHash)
  owner.closeWindow(owner.currentWindow); await command(owner, 'protocol reset', '协议芯片已重置')
  check('reset_with_no_menu_does_not_open_one', owner.currentWindow === null)
  await open(owner, 'protocol', '协议芯片')
  await failedAction('unlock_write_failure_preserves_empty_state_and_menu', dirname(recordPath()), 0o500, empty)
  await action(owner, '已解锁公开入门协议芯片', '装备芯片'); assert.deepEqual(chip(), unlocked)
  capture('unlock-write-retry', 'protocol-chips'); check('unlock_write_retry_commits_once')
  await failedAction('equip_read_failure_preserves_unlocked_state_and_menu', recordPath(), 0, unlocked)
  await action(owner, '已装备协议芯片', '卸下芯片'); assert.deepEqual(chip(), equipped)
  capture('equip-read-retry', 'protocol-chips'); check('equip_read_retry_commits_once')
  const valid = readFileSync(recordPath()), corruptView = held(owner)
  replaceChip(equipped, true); const corrupt = readFileSync(recordPath()); capture('corrupt-inner-before', 'protocol-chips')
  try {
    await action(owner, '协议芯片状态未更改'); assert.deepEqual(held(owner), corruptView)
    assert.ok(readFileSync(recordPath()).equals(corrupt)); capture('corrupt-inner-after', 'protocol-chips')
    check('invalid_inner_checkpoint_is_not_overwritten_by_cached_menu')
  } finally { writeFileSync(recordPath(), valid) }
  await action(owner, '已卸下协议芯片', '装备芯片'); assert.deepEqual(chip(), unlocked)
  capture('corrupt-inner-retry', 'protocol-chips'); check('repaired_inner_checkpoint_retries_displayed_action')
  const resetView = held(owner), resetBytes = readFileSync(recordPath())
  await withMode(dirname(recordPath()), 0o500, async () => {
    await command(owner, 'protocol reset', '无法保存或读取玩家状态'); assert.deepEqual(held(owner), resetView)
  })
  assert.ok(readFileSync(recordPath()).equals(resetBytes)); capture('reset-write-denied', 'protocol-chips')
  check('reset_write_failure_preserves_committed_state_and_menu')
  await command(owner, 'protocol reset', '协议芯片已重置'); assert.deepEqual(chip(), empty)
  await until(() => textAt(owner, 15).includes('解锁公开芯片'), 'reset write retry menu')
  capture('reset-write-retry', 'protocol-chips'); check('reset_write_retry_refreshes_menu_after_commit')
  await action(owner, '已解锁公开入门协议芯片', '装备芯片'); await action(owner, '已装备协议芯片', '卸下芯片')
  const readResetView = held(owner), readResetBytes = readFileSync(recordPath())
  await withMode(recordPath(), 0, async () => {
    await command(owner, 'protocol reset', '无法保存或读取玩家状态'); assert.deepEqual(held(owner), readResetView)
  })
  assert.ok(readFileSync(recordPath()).equals(readResetBytes)); capture('reset-read-denied', 'protocol-chips')
  check('reset_read_failure_preserves_equipped_state_and_menu')
  await command(owner, 'protocol reset', '协议芯片已重置'); assert.deepEqual(chip(), empty)
  await until(() => textAt(owner, 15).includes('解锁公开芯片'), 'reset read retry menu')
  capture('reset-read-retry', 'protocol-chips'); check('reset_read_retry_refreshes_menu_after_commit')
  const external = { unlocked: [starter, 'test:external'], equipped: '' }
  replaceChip(external); const externalHash = recordHash(), externalMtime = statSync(recordPath()).mtimeMs
  capture('external-before-click', 'protocol-chips'); captureView('external-before-click', owner)
  await withMode(dirname(recordPath()), 0o500, async () => {
    await action(owner, '协议芯片状态已变化', '装备芯片')
  })
  assert.deepEqual(chip(), external); assert.equal(recordHash(), externalHash); assert.equal(statSync(recordPath()).mtimeMs, externalMtime)
  capture('external-refreshed', 'protocol-chips'); captureView('external-refreshed', owner)
  check('stale_menu_refreshes_without_writing_or_executing_changed_action')
  await action(owner, '已装备协议芯片', '卸下芯片'); assert.deepEqual(chip(), { ...external, equipped: starter })
  capture('external-equipped', 'protocol-chips'); check('second_click_equips_current_state_and_keeps_other_unlocks')
  const sameAction = { unlocked: [...external.unlocked, 'test:second'], equipped: starter }
  replaceChip(sameAction); const sameActionHash = recordHash()
  await action(owner, '协议芯片状态已变化', '卸下芯片'); assert.equal(recordHash(), sameActionHash)
  capture('same-action-refreshed', 'protocol-chips'); check('stale_state_is_detected_even_when_button_action_matches')
  await action(owner, '已卸下协议芯片', '装备芯片'); assert.deepEqual(chip(), { ...sameAction, equipped: '' })
  await action(owner, '已装备协议芯片', '卸下芯片'); assert.deepEqual(chip(), sameAction)
  capture('before-normal-restart', 'protocol-chips'); const normalHash = recordHash()
  await stopServer(); await startServer(); owner = bots[0]
  assert.equal(recordHash(), normalHash); await open(owner, 'protocol', '协议芯片')
  assert.ok(textAt(owner, 15).includes('卸下芯片')); await deliver(0, 1, 201)
  capture('after-normal-restart', 'protocol-chips'); check('normal_restart_preserves_equipped_state_and_delivery')
  await command(owner, 'protocol reset', '协议芯片已重置'); assert.deepEqual(chip(), empty)
  await until(() => textAt(owner, 15).includes('解锁公开芯片'), 'pre-crash reset menu')
  capture('before-crash-reset', 'protocol-chips'); const crashHash = recordHash()
  await stopServer(true); await startServer(); owner = bots[0]
  assert.equal(recordHash(), crashHash); assert.deepEqual(chip(), empty); capture('after-crash-reset', 'protocol-chips')
  await command(owner, `protocol send ${names[1]} 202`, '请先在 /genesis protocol 中解锁并装备')
  await open(owner, 'protocol', '协议芯片'); assert.ok(textAt(owner, 15).includes('解锁公开芯片'))
  check('confirmed_reset_survives_owned_jvm_crash_and_blocks_send')
  await action(owner, '已解锁公开入门协议芯片', '装备芯片'); await action(owner, '已装备协议芯片', '卸下芯片')
  await deliver(0, 1, 203); capture('final-owner-chips', 'protocol-chips'); capture('final-peer-chips', 'protocol-chips', 1)
  capture('final-owner-inbox', 'protocol-inbox'); capture('final-peer-inbox', 'protocol-inbox', 1)
  check('reunlock_and_equip_after_crash_delivers_again')
  check('real_settlement_stays_disabled', /allow-real-settlement:\s*false/.test(readFileSync(join(data, 'config.yml'), 'utf8')))
  await stopServer(); check('owned_lifecycles_exit', result.lifecycles.length === 3 && result.lifecycles[0].exit_code === 0 && result.lifecycles[1].signal === 'SIGKILL' && result.lifecycles[2].exit_code === 0)
  result.passed = Object.values(result.checks).every(Boolean)
} catch (error) { result.error = error.stack ?? String(error); process.exitCode = 1 }
finally {
  try { await stopServer() } catch (error) { result.cleanup_error = String(error); result.passed = false; process.exitCode = 1 }
  result.lifecycle = 'completed'; result.completed_at = new Date().toISOString()
  result.server_log_sha256 = existsSync(serverLog) ? sha(readFileSync(serverLog)) : null
  result.command_log_sha256 = existsSync(commandLog) ? sha(readFileSync(commandLog)) : null
  writeBenchmarkResult(resultPath, result); console.log(JSON.stringify({ passed: result.passed, checks: Object.keys(result.checks).length, error: result.error, cleanup_error: result.cleanup_error, result: resultPath }, null, 2))
}

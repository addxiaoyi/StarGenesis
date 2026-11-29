/** Inbox navigation, identity deletion, no-op writes, receipts and recovery on Paper/Folia. */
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
const names = ['SgInboxOwner', 'SgInboxPeer'], owners = names.map(offlinePlayerUuid)
const recordPath = (domain = 'protocol-inbox', who = 0) => join(data, 'player-state', owners[who], `${domain}.state`)
const recordHash = (domain = 'protocol-inbox', who = 0) => sha(readFileSync(recordPath(domain, who)))
const result = { phase: 'P4 inbox interaction consistency', kind: args.kind, lifecycle: 'running', passed: false,
  started_at: new Date().toISOString(), checks: {}, lifecycles: [], owners, checkpoints: {}, views: {}, no_op_actions: [], navigation_failures: [], mutation_failures: [], cursor_updates: 0,
  script_sha256: sha(readFileSync(fileURLToPath(import.meta.url))), plugin_sha256: sha(readFileSync(pluginJar)),
  server_sha256: sha(readFileSync(serverJar)), scope: 'Two non-operator offline clients on a shared Linux host. Deterministic prepared inbox messages/receipts for pagination and stale-view tests; separately identified real same-server command deliveries. One owned JVM SIGKILL and normal restart. No proxy, real cross-server receipt, human, physical power-loss or performance acceptance.' }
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
    check('clients_online_at_inbox_crash', bots.length === 2 && bots.every(b => !b._client.ended))
    server.kill('SIGKILL'); await Promise.race([monitor.completion, sleep(10000)])
    assert.ok(monitor.isClosed()); assert.equal(server.signalCode, 'SIGKILL')
  }
  const errors = await cleanupBenchmarkResources(bots, server, monitor)
  if (server && monitor && !monitor.isClosed()) { server.kill('SIGKILL'); await Promise.race([monitor.completion, sleep(5000)]) }
  assert.deepEqual(errors, []); if (server && !kill) assert.equal(server.exitCode, 0)
  bots = []; server = null; monitor = null
}

const int = n => { const bytes = Buffer.alloc(4); bytes.writeInt32BE(n); return bytes }
const long = n => { const bytes = Buffer.alloc(8); bytes.writeBigInt64BE(BigInt(n)); return bytes }
const uuid = value => Buffer.from(value.replaceAll('-', ''), 'hex')
const string = value => Buffer.concat([int(Buffer.byteLength(value)), Buffer.from(value)])
const utf = value => { const size = Buffer.alloc(2); size.writeUInt16BE(Buffer.byteLength(value)); return Buffer.concat([size, Buffer.from(value)]) }
const fixtureSession = '10000000-0000-0000-0000-000000000001'
const receipts = [1, 2, 3].map(n => [`20000000-0000-0000-0000-${String(n).padStart(12, '0')}`, 1893456000000 + n])
const fixtureEntry = n => ({ sequence: n, sentAt: 1, expiresAt: 72001, sender: owners[1], recipient: owners[0],
  protocol: 'genesis:protocol', payload: `8:sequence=${String(n).length}:${n}`, senderName: names[1], session: fixtureSession })
const identity = entry => [entry.session, entry.sender, entry.sentAt, entry.sequence].join('/')
function replaceInbox(entries, receiptEntries = receipts, corrupt = false) {
  const inner = Buffer.concat([int(corrupt ? 0 : 0x53475049), int(2), uuid(owners[0]), int(entries.length),
    ...entries.map(e => Buffer.concat([long(e.sequence), long(e.sentAt), long(e.expiresAt), uuid(e.sender), uuid(e.recipient),
      string(e.protocol), string(e.payload), string(e.senderName), uuid(e.session)])),
    int(receiptEntries.length), ...receiptEntries.map(([id, expiry]) => Buffer.concat([uuid(id), long(expiry)]))])
  const payload = Buffer.concat([int(0x53475053), int(1), uuid(owners[0]), utf('protocol-inbox'), int(1), utf('protocol-inbox-v1'), int(inner.length), inner])
  writeFileSync(recordPath(), Buffer.concat([payload, createHash('sha256').update(payload).digest()]))
}
function inbox(who = 0) {
  const bytes = readFileSync(recordPath('protocol-inbox', who)), payload = bytes.subarray(0, -32)
  assert.equal(sha(payload), bytes.subarray(-32).toString('hex'))
  let offset = 0, input = payload
  const readInt = () => { const v = input.readInt32BE(offset); offset += 4; return v }
  const readLong = () => { const v = Number(input.readBigInt64BE(offset)); offset += 8; return v }
  const readUuid = () => { const h = input.subarray(offset, offset + 16).toString('hex'); offset += 16; return `${h.slice(0, 8)}-${h.slice(8, 12)}-${h.slice(12, 16)}-${h.slice(16, 20)}-${h.slice(20)}` }
  const readString = () => { const n = readInt(), v = input.subarray(offset, offset + n).toString(); offset += n; return v }
  const readUtf = () => { const n = input.readUInt16BE(offset); offset += 2; const v = input.subarray(offset, offset + n).toString(); offset += n; return v }
  assert.equal(readInt(), 0x53475053); assert.equal(readInt(), 1); assert.equal(readUuid(), owners[who])
  assert.equal(readUtf(), 'protocol-inbox'); const count = readInt()
  if (count === 0) { assert.equal(offset, input.length); return { entries: [], receipts: [] } }
  assert.equal(count, 1); assert.equal(readUtf(), 'protocol-inbox-v1'); const size = readInt()
  input = payload.subarray(offset, offset + size); assert.equal(offset + size, payload.length); offset = 0
  assert.equal(readInt(), 0x53475049); const version = readInt(); assert.ok([2, 3].includes(version)); assert.equal(readUuid(), owners[who])
  const entries = Array.from({ length: readInt() }, () => ({ sequence: readLong(), sentAt: readLong(), expiresAt: readLong(),
    sender: readUuid(), recipient: readUuid(), protocol: readString(), payload: readString(), senderName: readString(), session: readUuid() }))
  const receiptEntries = Array.from({ length: readInt() }, () => {
    const id = readUuid(), expiry = readLong()
    // These menu fixtures intentionally use unbound v2 receipts; a rewrite must retain that distinction.
    if (version === 3) { assert.equal(input.readUInt8(offset), 0); offset++ }
    return [id, expiry]
  })
  assert.equal(offset, input.length); return { entries, receipts: receiptEntries }
}
const view = bot => bot.currentWindow ? { id: bot.currentWindow.id, title: bot.currentWindow.title,
  slots: bot.currentWindow.slots.slice(0, bot.currentWindow.inventoryStart).map(inventoryItemText) } : null
function observation() {
  const bytes = readFileSync(recordPath()), stat = statSync(recordPath(), { bigint: true })
  return { sha256: sha(bytes), inode: String(stat.ino), mtime_ns: String(stat.mtimeNs), ctime_ns: String(stat.ctimeNs), bytes: Number(stat.size) }
}
const same = (a, b) => JSON.stringify(a) === JSON.stringify(b)
async function withMode(path, mode, action) {
  const original = statSync(path).mode & 0o777
  try { chmodSync(path, mode); await action() } finally { chmodSync(path, original) }
}
async function observeClick(bot, slot) {
  const messages = bot.messages.length
  appendFileSync(commandLog, `${bot.username} > observed slot ${slot}\n`)
  await bot.clickWindow(slot, 0, 0); await sleep(250)
  if (failure) throw failure
  return bot.messages.slice(messages)
}
async function noOp(bot, slot, label, unreadable = false) {
  const before = observation(), beforeView = view(bot)
  let messages
  if (unreadable) await withMode(recordPath(), 0, async () => { messages = await observeClick(bot, slot) })
  else messages = await observeClick(bot, slot)
  const after = observation(), afterView = view(bot)
  // chmod deliberately changes ctime, so read-fault cases compare content, inode and mtime only.
  if (unreadable) { delete before.ctime_ns; delete after.ctime_ns }
  result.no_op_actions.push({ label, slot, unreadable, before, after, before_view: beforeView, after_view: afterView, messages })
  check(label, same(before, after) && (slot === 51 ? afterView === null : same(beforeView, afterView))
    && !messages.some(m => m.includes('收件箱操作') || m.includes('无法保存或读取')))
}
async function navigationFailure(bot, from, slot, label) {
  await open(bot, 'protocol inbox', '协议收件箱')
  for (let page = 1; page < from; page++) await click(bot, 53)
  const beforeView = view(bot), before = readFileSync(recordPath())
  await withMode(recordPath(), 0, async () => { await click(bot, slot, '无法保存或读取玩家状态') })
  check(`${label}_read_failure_preserves_display`, same(beforeView, view(bot)) && before.equals(readFileSync(recordPath())))
  await click(bot, slot)
  result.navigation_failures.push({ label, from, slot, before_view: beforeView, retry_view: view(bot) })
  capture(`${label}-retry`, 'protocol-inbox'); captureView(`${label}-retry`, bot)
  check(`${label}_retry_moves_one_page`, textAt(bot, 49).includes('第 2 / 3 页'))
}
async function failedMutation(bot, label, slot, mode, commandClear = false) {
  const before = readFileSync(recordPath()), beforeView = view(bot), start = bot.messages.length
  await withMode(mode === 0 ? recordPath() : dirname(recordPath()), mode, async () => {
    if (commandClear) await command(bot, 'protocol inbox clear', '无法保存或读取玩家状态')
    else await click(bot, slot, '无法保存或读取玩家状态')
  })
  const replies = bot.messages.slice(start)
  result.mutation_failures.push({ label, slot, mode, command_clear: commandClear, before_view: beforeView, after_view: view(bot), messages: replies })
  capture(label, 'protocol-inbox')
  check(label, same(beforeView, view(bot)) && before.equals(readFileSync(recordPath())) && !replies.some(m => m.includes('已清空')))
}
async function deliver(from, to, sequence) {
  const start = bots[to].messages.length
  await command(bots[from], `protocol send ${names[to]} ${sequence}`, '消息已排队')
  await until(() => bots[to].messages.slice(start).some(text => text.includes('收件箱新增 1 条')), `delivery ${sequence}`)
  assert.ok(inbox(to).entries.some(e => e.payload === `8:sequence=${String(sequence).length}:${sequence}` && e.session !== fixtureSession))
}
async function noopClear(bot, label, useCommand) {
  const before = observation(), start = bot.messages.length
  await withMode(dirname(recordPath()), 0o500, async () => {
    if (useCommand) {
      await sleep(1100); bot.chat('/genesis protocol inbox clear')
      await until(() => bot.messages.length > start, 'empty command clear response'); await sleep(150)
    } else await observeClick(bot, 47)
  })
  const after = observation(), messages = bot.messages.slice(start)
  result.no_op_actions.push({ label, before, after, messages })
  check(label, same(before, after) && messages.some(m => m.includes('协议收件箱已清空'))
    && !messages.some(m => m.includes('无法保存或读取')) && same(inbox().receipts, receipts))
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
  for (const bot of bots) {
    await open(bot, 'protocol', '协议芯片')
    await click(bot, 15, '已解锁公开入门协议芯片'); await click(bot, 15, '已装备协议芯片')
    await open(bot, 'protocol inbox', '协议收件箱')
  }
  const peer = recordHash('protocol-inbox', 1)
  replaceInbox(Array.from({ length: 100 }, (_, n) => fixtureEntry(n)))
  capture('fixture-100', 'protocol-inbox')
  await navigationFailure(owner, 1, 53, 'next')
  await navigationFailure(owner, 3, 45, 'previous')
  await open(owner, 'protocol inbox', '协议收件箱')
  await click(owner, 53); await click(owner, 53)
  for (const unreadable of [false, true]) {
    for (const slot of [10, 46, 48, 49, 50, 52, 54, -999]) await noOp(owner, slot, `inactive_${slot}_${unreadable ? 'read_denied' : 'normal'}`, unreadable)
  }
  await noOp(owner, 51, 'close_does_not_read_inbox', true)
  await open(owner, 'protocol inbox', '协议收件箱')
  await failedMutation(owner, 'delete_read_denied', 0, 0)
  await failedMutation(owner, 'delete_write_denied', 0, 0o500)
  const beforeDelete = inbox(); await click(owner, 0); const afterDelete = inbox()
  check('delete_retry_removes_displayed_identity_once', same(afterDelete.entries, beforeDelete.entries.slice(1)) && same(afterDelete.receipts, receipts))
  capture('delete-retry', 'protocol-inbox')
  // A separate writer has already removed the displayed message. Clicking that stale item must not rewrite or remove its successor.
  const displayed = inbox().entries[0], remaining = inbox().entries.slice(1)
  replaceInbox(remaining); capture('stale-delete-before', 'protocol-inbox')
  const staleBefore = observation(); let replies
  await withMode(dirname(recordPath()), 0o500, async () => { replies = await observeClick(owner, 0) })
  result.no_op_actions.push({ label: 'stale-delete', before: staleBefore, after: observation(), messages: replies })
  check('stale_delete_refreshes_without_rewriting_or_removing_successor', same(staleBefore, observation()) && same(inbox().entries, remaining)
    && !replies.some(m => m.includes('无法保存或读取')) && textAt(owner, 0).includes(remaining[0].payload))
  capture('stale-delete-after', 'protocol-inbox'); captureView('stale-delete-after', owner)
  assert.ok(!inbox().entries.some(e => identity(e) === identity(displayed)))
  // A real delivery arrives after the menu snapshot; deletion must merge against the latest durable inbox.
  await open(owner, 'protocol inbox', '协议收件箱')
  const beforeArrival = inbox(), arrivalView = view(owner)
  await deliver(1, 0, 9001); capture('arrival-9001', 'protocol-inbox')
  check('new_delivery_keeps_displayed_selection_stable', same(arrivalView, view(owner)))
  await click(owner, 0)
  check('delete_preserves_new_delivery_and_receipts', same(inbox().entries.slice(0, -1), beforeArrival.entries.slice(1))
    && inbox().entries.at(-1).payload === '8:sequence=4:9001' && same(inbox().receipts, receipts))
  capture('arrival-delete', 'protocol-inbox')
  await failedMutation(owner, 'clear_write_denied', 47, 0o500)
  await failedMutation(owner, 'clear_read_denied', 47, 0)
  await click(owner, 47, '协议收件箱已清空')
  check('clear_retry_preserves_receipts', inbox().entries.length === 0 && same(inbox().receipts, receipts))
  capture('clear-retry', 'protocol-inbox')
  await noopClear(owner, 'empty_menu_clear_succeeds_without_write', false)
  await noopClear(owner, 'empty_command_clear_succeeds_without_write', true)
  // Normal empty clears must also leave the file's inode and timestamps unchanged.
  const emptyBefore = observation(); await click(owner, 47, '协议收件箱已清空')
  check('empty_clear_does_not_replace_identical_file', same(emptyBefore, observation()))
  result.empty_clear = { before: emptyBefore, after: observation() }
  await deliver(1, 0, 9002); await open(owner, 'protocol inbox', '协议收件箱')
  await failedMutation(owner, 'command_clear_write_denied', 47, 0o500, true)
  await command(owner, 'protocol inbox clear', '协议收件箱已清空'); await sleep(100)
  check('command_clear_retry_refreshes_open_inbox', inbox().entries.length === 0 && textAt(owner, 49).includes('消息 0 / 128') && same(inbox().receipts, receipts))
  capture('command-clear-retry', 'protocol-inbox')
  // A last-page deletion must clamp the visible page without losing or reordering other entries.
  replaceInbox(Array.from({ length: 46 }, (_, n) => fixtureEntry(n)))
  await open(owner, 'protocol inbox', '协议收件箱'); await click(owner, 53); await click(owner, 0)
  check('last_page_delete_clamps_to_previous_page', textAt(owner, 49).includes('第 1 / 1 页') && same(inbox().entries, Array.from({ length: 45 }, (_, n) => fixtureEntry(n))))
  capture('page-clamped', 'protocol-inbox')
  // Corrupt inner bytes with a valid outer checksum must never be overwritten by a cached view.
  const valid = readFileSync(recordPath()), corruptView = view(owner)
  replaceInbox(inbox().entries, receipts, true); const corrupt = readFileSync(recordPath()); capture('corrupt-before', 'protocol-inbox')
  try {
    await click(owner, 0, 'Unsupported protocol inbox checkpoint format')
    check('corrupt_inner_state_is_rejected_without_overwrite', corrupt.equals(readFileSync(recordPath())) && same(corruptView, view(owner)))
    capture('corrupt-after', 'protocol-inbox')
  } finally { writeFileSync(recordPath(), valid) }
  await click(owner, 0); capture('corrupt-retry', 'protocol-inbox')
  check('repaired_state_retries_same_displayed_identity', same(inbox().entries, Array.from({ length: 44 }, (_, n) => fixtureEntry(n + 1))) && same(inbox().receipts, receipts))
  await deliver(1, 0, 9003); capture('before-crash', 'protocol-inbox')
  const committed = recordHash()
  await failedMutation(owner, 'precrash_clear_write_denied', 47, 0o500)
  await stopServer(true); await startServer(); owner = bots[0]
  await open(owner, 'protocol inbox', '协议收件箱'); capture('recovered', 'protocol-inbox')
  check('crash_recovers_only_committed_messages_and_all_receipts', recordHash() === committed && same(inbox().receipts, receipts))
  await deliver(1, 0, 9004); capture('postrestart-arrival', 'protocol-inbox')
  check('new_service_session_can_deliver_after_recovery', inbox().entries.slice(-2).map(e => e.session).every(s => s !== fixtureSession)
    && inbox().entries.at(-1).session !== inbox().entries.at(-2).session)
  await command(owner, 'protocol inbox clear', '协议收件箱已清空')
  check('postrestart_clear_preserves_receipts', inbox().entries.length === 0 && same(inbox().receipts, receipts))
  capture('final', 'protocol-inbox')
  check('peer_inbox_unchanged', recordHash('protocol-inbox', 1) === peer)
  capture('peer-final', 'protocol-inbox', 1)
  check('real_settlement_disabled', /allow-real-settlement: false/.test(readFileSync(join(data, 'config.yml'), 'utf8')))
  await stopServer()
  check('owned_lifecycles_exit', result.lifecycles.length === 2 && result.lifecycles[0].signal === 'SIGKILL' && result.lifecycles[1].exit_code === 0)
  const failed = Object.entries(result.checks).filter(([, passed]) => !passed).map(([name]) => name)
  assert.deepEqual(failed, [], 'All inbox interaction checks must pass')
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

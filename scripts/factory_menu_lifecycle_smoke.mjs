/** Factory organization menu callback ownership and retry checks on Paper/Folia. */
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
  result: { type: 'string' }, eula: { type: 'string' }, 'initial-open': { type: 'boolean' },
  'client-module-directory': { type: 'string', default: '.work/arena-e2e' }
} })
for (const key of ['kind', 'java', 'server-jar', 'plugin-jar', 'runtime-directory', 'directory', 'result', 'eula']) assert.ok(args[key], `Missing --${key}`)
assert.ok(['paper', 'folia'].includes(args.kind))
assert.ok(process.platform !== 'win32' && process.getuid?.() !== 0, 'Write faults require non-root POSIX')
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
const rosterPath = join(data, 'factory-organization-v1.checkpoint')
const result = { phase: 'P6 factory organization menu lifecycle', kind: args.kind, lifecycle: 'running', passed: false,
  started_at: new Date().toISOString(), initial_open_checks: Boolean(args['initial-open']),
  checks: {}, lifecycles: [], owners, checkpoints: {}, views: {}, observations: [], diagnostics: [], cursor_updates: 0,
  script_sha256: sha(readFileSync(fileURLToPath(import.meta.url))), plugin_sha256: sha(readFileSync(pluginJar)),
  server_sha256: sha(readFileSync(serverJar)), scope: 'Two non-operator offline clients on a shared Linux host. Console-only trusted fixture wraps the production factory scheduler and holds selected bounded tasks; releases still use the original service dispatcher, real admission and the real 30-second expiry. Permission attachments are diagnostic. Roster mutations use normal commands and menu clicks. No human, physical power-loss, timing or external settlement acceptance.' }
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
function capture(name) {
  const bytes = readFileSync(rosterPath); result.checkpoints[name] = { sha256: sha(bytes) }
  writeFileSync(join(directory, 'checkpoints', `${name}.checkpoint`), bytes)
}
function captureView(name, bot) { result.views[name] = bot.currentWindow ? { id: bot.currentWindow.id, title: bot.currentWindow.title,
  slots: bot.currentWindow.slots.slice(0, bot.currentWindow.inventoryStart).map(inventoryItemText) } : null }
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
async function stopServer() {
  closing = true
  const errors = await cleanupBenchmarkResources(bots, server, monitor)
  if (server && monitor && !monitor.isClosed()) { server.kill('SIGKILL'); await Promise.race([monitor.completion, sleep(5000)]) }
  assert.deepEqual(errors, []); if (server) assert.equal(server.exitCode, 0)
  bots = []; server = null; monitor = null
}

async function diagnostic(command, expected) {
  const before = output.length
  appendFileSync(commandLog, `CONSOLE > factorymenudiag ${command}\n`)
  server.stdin.write(`factorymenudiag ${command}\n`)
  await until(() => output.slice(before).includes(expected), `diagnostic ${command}`)
  const reply = output.slice(before).split('\n').find(line => line.includes(expected))
  result.diagnostics.push({ command, reply }); return reply
}
async function status(bot, tag) {
  const line = await diagnostic(`view ${bot.player.uuid} ${tag}`, `SGFACTORYMENU VIEW ${tag} `)
  const match = line.match(/organization=(true|false) busy=(true|false) holder=(\d+)/)
  assert.ok(match); return { organization: match[1] === 'true', busy: match[2] === 'true', holder: match[3] }
}
async function permission(bot, allowed) {
  await diagnostic(`permission ${bot.player.uuid} ${allowed}`, `SGFACTORYMENU PERMISSION ${bot.player.uuid}=${allowed}`)
}
async function arm(id, pass = 1) { await diagnostic(`arm ${id} ${pass}`, `SGFACTORYMENU ARMED ${id}`) }
async function held(id) { await until(() => output.includes(`SGFACTORYMENU HELD ${id}\n`), `held ${id}`) }
async function release(id) {
  await diagnostic(`release ${id}`, `SGFACTORYMENU RELEASED ${id}`)
  await until(() => output.includes(`SGFACTORYMENU FINISHED ${id}\n`), `completed task ${id}`)
  // The service task has finished; allow its global/entity callbacks and network updates to arrive.
  await sleep(350)
}
async function clickObserved(bot, slot) {
  const messages = bot.messages.length
  appendFileSync(commandLog, `${bot.username} > observed slot ${slot}\n`)
  await bot.clickWindow(slot, 0, 0); await sleep(250)
  if (failure) throw failure
  return bot.messages.slice(messages)
}
function memberSlot(bot, member) {
  for (let slot = 10; slot < 14; slot++) if (textAt(bot, slot).includes(member)) return slot
  throw new Error(`No member slot for ${member}`)
}
async function roster(bot) { await open(bot, 'factory org menu', '工厂组织') }
async function delayedOpen(bot, label) {
  await arm(label, 0); await sleep(1100)
  appendFileSync(commandLog, `${bot.username} > /genesis factory org menu (delayed)\n`)
  bot.chat('/genesis factory org menu'); await held(label)
}
async function addWithHeldRefresh(bot, label) {
  await roster(bot); assert.ok(textAt(bot, 28).includes(names[1]))
  await arm(label); await click(bot, 28, '加入组织'); await held(label)
  assert.ok((await status(bot, `${label}-busy`)).busy)
}
async function removePeer(bot) { await command(bot, `factory org remove ${owners[1]}`, '移除') }
function observation() {
  const stat = statSync(rosterPath, { bigint: true })
  return { sha256: sha(readFileSync(rosterPath)), inode: String(stat.ino), mtime_ns: String(stat.mtimeNs), ctime_ns: String(stat.ctimeNs) }
}
const same = (a, b) => JSON.stringify(a) === JSON.stringify(b)
function libraryJars(path) {
  return readdirSync(path, { withFileTypes: true }).flatMap(entry => entry.isDirectory()
    ? libraryJars(join(path, entry.name)) : entry.name.endsWith('.jar') ? [join(path, entry.name)] : [])
}
function compileFixture() {
  const sources = resolve('scripts/fixtures/factory-menu'), classes = join(directory, 'fixture-classes')
  mkdirSync(classes)
  const compile = spawnSync(join(dirname(java), 'javac'), ['--release', '21', '-proc:none', '-cp',
    [pluginJar, ...libraryJars(join(runtime, 'libraries'))].join(delimiter), '-d', classes,
    join(sources, 'FactoryMenuFixture.java')], { encoding: 'utf8' })
  assert.equal(compile.status, 0, compile.stderr)
  copyFileSync(join(sources, 'plugin.yml'), join(classes, 'plugin.yml'))
  const fixture = join(directory, 'plugins', 'SgFactoryMenuFixture.jar')
  const archive = spawnSync(join(dirname(java), 'jar'), ['--create', '--file', fixture, '-C', classes, '.'], { encoding: 'utf8' })
  assert.equal(archive.status, 0, archive.stderr)
  result.fixture = { compile_pid: compile.pid, compile_exit: compile.status, archive_pid: archive.pid, archive_exit: archive.status,
    jar_sha256: sha(readFileSync(fixture)), sources: Object.fromEntries(
    ['FactoryMenuFixture.java', 'plugin.yml'].map(name => [name, sha(readFileSync(join(sources, name)))])) }
}

try {
  mkdirSync(data, { recursive: true }); mkdirSync(join(directory, 'checkpoints'))
  copyFileSync(resolve(args.eula), join(directory, 'eula.txt'))
  for (const name of ['cache', 'libraries', 'versions']) cpSync(join(runtime, name), join(directory, name), { recursive: true })
  mkdirSync(join(directory, 'config')); copyFileSync(join(runtime, 'config', 'paper-global.yml'), join(directory, 'config', 'paper-global.yml'))
  copyFileSync(pluginJar, join(directory, 'plugins', 'StarGenesis.jar')); compileFixture()
  writeFileSync(join(data, 'config.yml'), 'config-version: 1\nintegrations:\n  allow-real-settlement: false\n')
  writeFileSync(join(directory, 'ops.json'), '[]\n')
  const socket = net.createServer(); await new Promise(r => socket.listen(0, '127.0.0.1', r)); port = socket.address().port; await new Promise(r => socket.close(r))
  writeFileSync(join(directory, 'server.properties'), ['server-ip=127.0.0.1', `server-port=${port}`, 'online-mode=false', 'enable-rcon=false', 'view-distance=2', 'simulation-distance=2', 'spawn-protection=0', 'max-players=4', 'level-type=minecraft:flat', 'generate-structures=false', 'generator-settings={"layers":[{"block":"minecraft:bedrock","height":1}],"biome":"minecraft:plains"}', ''].join('\n'))
  if (args.kind === 'folia') writeFileSync(join(directory, 'config', 'folia-global.yml'), '_version: 1\nthreaded-regions:\n  threads: 2\n')
  await startServer(); const [owner, peer] = bots
  await command(owner, 'factory org create lifecycle', '已创建，你是所有者')
  capture('initial'); await roster(owner); await roster(peer)
  const initial = observation(), peerDenied = await clickObserved(peer, 28)
  check('guest_menu_cannot_edit_roster', same(initial, observation()) && peerDenied.some(m => m.includes('只有组织所有者')))
  const selfDenied = await clickObserved(owner, memberSlot(owner, owners[0]))
  check('owner_cannot_remove_self', same(initial, observation()) && selfDenied.some(m => m.includes('所有者不能')))

  if (args['initial-open']) {
    await delayedOpen(owner, 'initial-switch')
    await open(owner, 'ecosystem', '封闭生态实验室'); const switched = owner.currentWindow.id
    await release('initial-switch'); captureView('initial-switch', owner)
    check('initial_success_does_not_replace_later_menu', owner.currentWindow?.id === switched)

    await open(owner, 'ecosystem', '封闭生态实验室')
    await delayedOpen(owner, 'initial-close')
    owner.closeWindow(owner.currentWindow); await sleep(150)
    const closedWindows = owner.windows
    await release('initial-close'); captureView('initial-close', owner)
    check('initial_success_does_not_reopen_closed_view', !owner.currentWindow && owner.windows === closedWindows)

    await delayedOpen(owner, 'initial-reopen')
    await roster(owner); const reopened = await status(owner, 'initial-new-roster')
    await release('initial-reopen'); const afterReopen = await status(owner, 'initial-after-old-success')
    check('initial_success_preserves_new_roster_holder', same(reopened, afterReopen))

    await delayedOpen(owner, 'initial-permission-switch')
    await open(owner, 'ecosystem', '封闭生态实验室'); const otherWindow = owner.currentWindow.id
    await permission(owner, false); await release('initial-permission-switch'); captureView('initial-permission-switch', owner)
    check('initial_stale_permission_check_preserves_other_menu', owner.currentWindow?.id === otherWindow)
    await permission(owner, true)

    await open(owner, 'ecosystem', '封闭生态实验室')
    await delayedOpen(owner, 'initial-current-permission')
    await permission(owner, false); await release('initial-current-permission')
    check('initial_current_permission_loss_closes_original_view', !owner.currentWindow)
    await permission(owner, true)

    await delayedOpen(owner, 'initial-current-success'); await release('initial-current-success')
    check('initial_current_success_opens_from_player_inventory', Boolean(owner.currentWindow)
      && JSON.stringify(owner.currentWindow.title).includes('工厂组织') && textAt(owner, 4).includes('1/4'))
    check('initial_open_scenarios_preserve_committed_roster', same(initial, observation()))
    capture('after-initial-open')
  }

  // A successful mutation is committed even when its later view refresh is abandoned.
  await addWithHeldRefresh(owner, 'after-close'); capture('close-committed')
  owner.closeWindow(owner.currentWindow); await sleep(150)
  const closedWindows = owner.windows, committed = observation()
  await release('after-close'); captureView('after-close', owner)
  check('delayed_success_does_not_reopen_closed_menu', !owner.currentWindow && owner.windows === closedWindows)
  check('closing_menu_does_not_undo_committed_member', same(committed, observation()))
  await removePeer(owner)

  await addWithHeldRefresh(owner, 'after-switch')
  await open(owner, 'ecosystem', '封闭生态实验室')
  const ecosystemWindow = owner.currentWindow.id, switchedWindows = owner.windows
  await release('after-switch'); captureView('after-switch', owner)
  check('delayed_success_does_not_replace_other_menu', owner.currentWindow?.id === ecosystemWindow && owner.windows === switchedWindows)
  await removePeer(owner)

  await addWithHeldRefresh(owner, 'after-reopen')
  await roster(owner); const reopened = await status(owner, 'new-roster'), reopenWindows = owner.windows
  await release('after-reopen'); const afterReopen = await status(owner, 'after-old-success')
  check('delayed_success_does_not_replace_new_roster_holder', same(reopened, afterReopen) && owner.windows === reopenWindows)
  await removePeer(owner)

  await addWithHeldRefresh(owner, 'after-permission-switch')
  await open(owner, 'ecosystem', '封闭生态实验室'); const permissionWindow = owner.currentWindow.id
  await permission(owner, false); await release('after-permission-switch'); captureView('after-permission-switch', owner)
  check('stale_permission_check_does_not_close_other_menu', owner.currentWindow?.id === permissionWindow)
  await permission(owner, true); await removePeer(owner)

  await addWithHeldRefresh(owner, 'same-permission')
  await permission(owner, false); await release('same-permission')
  check('current_refresh_rechecks_permission_and_closes', !owner.currentWindow)
  await permission(owner, true); await removePeer(owner)

  await addWithHeldRefresh(owner, 'busy-close')
  const busyCloseState = observation()
  await clickObserved(owner, 49); check('close_button_works_while_refresh_pending', !owner.currentWindow)
  // Keep the baseline on the same subsequent path if its Close button did nothing.
  if (owner.currentWindow) owner.closeWindow(owner.currentWindow)
  await release('busy-close')
  check('close_button_does_not_undo_member_change', same(busyCloseState, observation()))
  await removePeer(owner)

  // An expired result from the old holder must not release a newer in-flight mutation.
  await addWithHeldRefresh(owner, 'expired-old')
  if (args['initial-open']) await delayedOpen(owner, 'initial-expired-old')
  const expiryStart = Date.now(); await until(() => Date.now() - expiryStart >= 31000, 'real old request expiry', 35000)
  await roster(owner); await arm('new-mutation', 0)
  await clickObserved(owner, memberSlot(owner, owners[1])); await held('new-mutation')
  const newBusy = await status(owner, 'new-busy')
  assert.ok(newBusy.busy)
  if (args['initial-open']) {
    const messages = owner.messages.length
    await release('initial-expired-old'); const current = await status(owner, 'after-initial-old-rejection')
    check('initial_stale_rejection_does_not_unlock_new_holder', same(newBusy, current) && current.busy)
    check('initial_stale_rejection_does_not_send_obsolete_retry', !owner.messages.slice(messages).some(m => m.includes('已过期')))
  }
  const oldMessages = owner.messages.length
  await release('expired-old'); const stillBusy = await status(owner, 'after-old-rejection')
  check('stale_rejection_does_not_unlock_new_holder', same(newBusy, stillBusy) && stillBusy.busy)
  check('stale_rejection_does_not_send_obsolete_retry', !owner.messages.slice(oldMessages).some(m => m.includes('已过期')))
  await release('new-mutation')
  await until(() => textAt(owner, 4).includes('1/4'), 'new mutation refresh')
  check('new_mutation_commits_and_refreshes', !(await status(owner, 'new-complete')).busy)
  capture('after-expired-old')

  // The same rejection still releases its own holder and permits a direct retry.
  await addWithHeldRefresh(owner, 'expired-current')
  if (args['initial-open']) await delayedOpen(owner, 'initial-expired-current')
  const currentExpiry = Date.now(); await until(() => Date.now() - currentExpiry >= 31000, 'real current request expiry', 35000)
  const sameBusy = await status(owner, 'same-busy')
  if (args['initial-open']) {
    const messages = owner.messages.length
    await release('initial-expired-current'); const current = await status(owner, 'after-initial-current-rejection')
    check('initial_current_rejection_preserves_pending_mutation_holder', same(sameBusy, current) && current.busy)
    check('initial_current_rejection_reports_retry', owner.messages.slice(messages).some(m => m.includes('已过期')))
  }
  const sameMessages = owner.messages.length
  await release('expired-current'); const sameReleased = await status(owner, 'same-released')
  check('current_rejection_unlocks_own_holder', sameBusy.holder === sameReleased.holder && !sameReleased.busy)
  check('current_rejection_reports_retry', owner.messages.slice(sameMessages).some(m => m.includes('已过期')))
  // Cached candidate was already added. The service rechecks state and returns a duplicate error.
  await click(owner, 28, '工厂操作未完成')
  await until(() => textAt(owner, 4).includes('2/4'), 'retry refreshes actual roster')
  check('retry_from_stale_candidate_does_not_add_duplicate', !(await status(owner, 'retry-current')).busy)
  capture('after-expired-current'); await removePeer(owner)

  // A failed durable write must leave the old roster visible and immediately retryable.
  await roster(owner); const beforeDenied = observation(), mode = statSync(data).mode & 0o777
  try {
    chmodSync(data, 0o500); await click(owner, 28, '工厂操作等待持久化恢复')
    await until(() => textAt(owner, 4).includes('1/4'), 'write failure refresh')
  } finally { chmodSync(data, mode) }
  check('write_failure_preserves_roster_and_releases_menu', same(beforeDenied, observation()) && !(await status(owner, 'write-denied')).busy)
  capture('write-denied'); await click(owner, 28, '加入组织')
  await until(() => textAt(owner, 4).includes('2/4'), 'write retry')
  check('write_failure_can_retry_same_menu', !(await status(owner, 'write-retried')).busy)
  capture('write-retried')

  // A cached editable view cannot bypass the freeze after a factory starts.
  const offlineMembers = ['00000000-0000-0000-0000-000000001234', '00000000-0000-0000-0000-000000005678']
  result.offline_fixture_members = offlineMembers
  for (const id of offlineMembers) await command(owner, `factory org add ${id}`, '加入组织')
  await roster(owner); const beforeFreeze = observation()
  await command(owner, 'factory create', '四人虚拟工厂已创建并保存')
  const factoryPath = join(data, 'factory-v1.checkpoint'), factory = readFileSync(factoryPath)
  await click(owner, memberSlot(owner, owners[1]), '工厂操作未完成')
  await until(() => textAt(owner, 4).includes('名册已冻结'), 'frozen refresh')
  check('cached_editable_view_cannot_change_frozen_roster', same(beforeFreeze, observation()) && factory.equals(readFileSync(factoryPath)))
  check('freeze_failure_refreshes_current_menu', !(await status(owner, 'frozen')).busy)
  capture('frozen'); writeFileSync(join(directory, 'checkpoints', 'factory-created.checkpoint'), factory)
  const frozenBefore = observation(), frozenMessages = await clickObserved(owner, memberSlot(owner, owners[1]))
  check('frozen_menu_prevents_further_edits', same(frozenBefore, observation()) && frozenMessages.some(m => m.includes('名册已冻结')))

  const drained = await diagnostic('drained', 'SGFACTORYMENU DRAINED')
  const expectedHeld = args['initial-open'] ? 17 : 9
  check('all_held_production_tasks_released', drained.includes(`captured=${expectedHeld} released=${expectedHeld}`))
  check('no_event_or_fixture_errors', !/Could not pass event|SGFACTORYMENU ERROR/.test(output))
  check('clients_remain_non_operators', readFileSync(join(directory, 'ops.json'), 'utf8').trim() === '[]')
  check('real_settlement_disabled', /allow-real-settlement: false/.test(readFileSync(join(data, 'config.yml'), 'utf8')))
  await stopServer(); check('owned_server_exits_normally', result.lifecycles.length === 1 && result.lifecycles[0].exit_code === 0)
  assert.deepEqual(Object.entries(result.checks).filter(([, passed]) => !passed).map(([name]) => name), [], 'All factory menu lifecycle checks must pass')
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

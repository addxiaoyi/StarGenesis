/** Shared ecology menu request ownership and retry checks on Paper/Folia. */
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
  result: { type: 'string' }, eula: { type: 'string' }, 'client-module-directory': { type: 'string', default: '.work/arena-e2e' }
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
const names = ['SgShareOwner', 'SgSharePeer'], owners = names.map(offlinePlayerUuid)
const groupDirectory = join(data, 'ecology-groups')
let groupId, groupPath
const result = { phase: 'P5 shared ecology menu lifecycle', kind: args.kind, lifecycle: 'running', passed: false,
  started_at: new Date().toISOString(), checks: {}, lifecycles: [], owners, checkpoints: {}, views: {}, observations: [], diagnostics: [], cursor_updates: 0,
  script_sha256: sha(readFileSync(fileURLToPath(import.meta.url))), plugin_sha256: sha(readFileSync(pluginJar)),
  server_sha256: sha(readFileSync(serverJar)), scope: 'Two non-operator offline clients on a shared Linux host. Console-only trusted fixture wraps the production shared ecology scheduler and holds selected bounded tasks; releases still use the original global scheduler, real admission and the real 30-second expiry. Permission attachments are diagnostic. Group mutations use normal commands and menu clicks. No human, physical power-loss, timing or external settlement acceptance.' }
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
  const bytes = readFileSync(groupPath); result.checkpoints[name] = { sha256: sha(bytes) }
  writeFileSync(join(directory, 'checkpoints', `${name}.eco`), bytes)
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
  appendFileSync(commandLog, `CONSOLE > sharedmenudiag ${command}\n`)
  server.stdin.write(`sharedmenudiag ${command}\n`)
  await until(() => output.slice(before).includes(expected), `diagnostic ${command}`)
  const reply = output.slice(before).split('\n').find(line => line.includes(expected))
  result.diagnostics.push({ command, reply }); return reply
}
async function status(bot, tag) {
  const line = await diagnostic(`view ${bot.player.uuid} ${tag}`, `SGSHAREDMENU VIEW ${tag} `)
  const match = line.match(/shared=(true|false) busy=(true|false) holder=(\d+)/)
  assert.ok(match); return { shared: match[1] === 'true', busy: match[2] === 'true', holder: match[3] }
}
async function permission(bot, allowed) {
  await diagnostic(`permission ${bot.player.uuid} ${allowed}`, `SGSHAREDMENU PERMISSION ${bot.player.uuid}=${allowed}`)
}
async function arm(id, pass = 1) { await diagnostic(`arm ${id} ${pass}`, `SGSHAREDMENU ARMED ${id}`) }
async function held(id) { await until(() => output.includes(`SGSHAREDMENU HELD ${id}\n`), `held ${id}`) }
async function release(id) {
  await diagnostic(`release ${id}`, `SGSHAREDMENU RELEASED ${id}`)
  await until(() => output.includes(`SGSHAREDMENU FINISHED ${id}\n`), `completed task ${id}`)
  // The global task has finished; allow its entity callback and network updates a tick.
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
  for (let slot = 10; slot < 18; slot++) if (textAt(bot, slot).includes(member)) return slot
  throw new Error(`No member slot for ${member}`)
}
function libraryJars(path) {
  return readdirSync(path, { withFileTypes: true }).flatMap(entry => entry.isDirectory()
    ? libraryJars(join(path, entry.name)) : entry.name.endsWith('.jar') ? [join(path, entry.name)] : [])
}
function compileFixture() {
  const sources = resolve('scripts/fixtures/shared-menu'), classes = join(directory, 'fixture-classes')
  mkdirSync(classes)
  const compile = spawnSync(join(dirname(java), 'javac'), ['--release', '21', '-proc:none', '-cp',
    [pluginJar, ...libraryJars(join(runtime, 'libraries'))].join(delimiter), '-d', classes,
    join(sources, 'SharedMenuFixture.java')], { encoding: 'utf8' })
  assert.equal(compile.status, 0, compile.stderr)
  copyFileSync(join(sources, 'plugin.yml'), join(classes, 'plugin.yml'))
  const fixture = join(directory, 'plugins', 'SgSharedMenuFixture.jar')
  const archive = spawnSync(join(dirname(java), 'jar'), ['--create', '--file', fixture, '-C', classes, '.'], { encoding: 'utf8' })
  assert.equal(archive.status, 0, archive.stderr)
  result.fixture = { compile_pid: compile.pid, compile_exit: compile.status, archive_pid: archive.pid, archive_exit: archive.status,
    jar_sha256: sha(readFileSync(fixture)), sources: Object.fromEntries(
    ['SharedMenuFixture.java', 'plugin.yml'].map(name => [name, sha(readFileSync(join(sources, name)))])) }
}

async function scheduled() {
  const line = await diagnostic('count', 'SGSHAREDMENU COUNT ')
  return Number(line.match(/COUNT (\d+)/)[1])
}
function observation() {
  const stat = statSync(groupPath, { bigint: true })
  return { sha256: sha(readFileSync(groupPath)), inode: String(stat.ino), mtime_ns: String(stat.mtimeNs), ctime_ns: String(stat.ctimeNs) }
}
const same = (a, b) => JSON.stringify(a) === JSON.stringify(b)
const title = bot => JSON.stringify(bot.currentWindow?.title ?? '')
async function groups(bot) { await open(bot, 'ecosystem share menu', '共享生态组') }
async function detail(bot) {
  await groups(bot); const before = bot.windows
  await clickObserved(bot, 10)
  await until(() => bot.windows > before && title(bot).includes('共享生态详情'), 'group details')
}
async function rawSharedOpen(bot) {
  await sleep(1100)
  appendFileSync(commandLog, `${bot.username} > /genesis ecosystem share menu (delayed)\n`)
  bot.chat('/genesis ecosystem share menu')
}
async function navigation(bot, label, slot, destination) {
  const before = observation()
  await arm(label, 0); await clickObserved(bot, slot); await held(label)
  const pending = await status(bot, label + '-pending'), beforeCount = await scheduled()
  check(label + '_locks_while_loading', pending.busy)
  await clickObserved(bot, slot)
  const afterCount = await scheduled()
  result.observations.push({ label, before, after: observation(), before_count: beforeCount, after_count: afterCount })
  check(label + '_duplicate_click_does_not_schedule', beforeCount === afterCount)
  await release(label)
  await until(() => title(bot).includes(destination), label + ' destination')
  check(label + '_opens_destination_without_storage_change', same(before, observation()) && !(await status(bot, label + '-complete')).busy)
}
async function expire(label) {
  const start = Date.now()
  await until(() => Date.now() - start >= 31000, label + ' real 30-second expiry', 35000)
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
  await command(owner, 'ecosystem share create', '共享生态组已创建')
  groupId = owner.messages.find(message => message.includes('共享生态组已创建')).match(/组 ID ([0-9a-f-]{36})/)[1]
  groupPath = join(groupDirectory, `${groupId}.eco`); result.group_id = groupId
  capture('created')
  await command(owner, `ecosystem share add ${groupId} ${owners[1]}`, '成员数 2/8')
  capture('initial')

  await arm('initial-switch', 0); await rawSharedOpen(owner); await held('initial-switch')
  await open(owner, 'ecosystem', '封闭生态实验室'); const switched = owner.currentWindow.id
  await release('initial-switch'); captureView('initial-switch', owner)
  check('initial_success_does_not_replace_later_menu', owner.currentWindow?.id === switched)

  await arm('initial-permission', 0); await rawSharedOpen(owner); await held('initial-permission')
  await open(owner, 'factory org menu', '工厂组织'); const permissionWindow = owner.currentWindow.id
  await permission(owner, false); await release('initial-permission'); captureView('initial-permission', owner)
  check('initial_stale_permission_check_does_not_close_later_menu', owner.currentWindow?.id === permissionWindow)
  await permission(owner, true)

  await arm('initial-expired', 0); await rawSharedOpen(owner); await held('initial-expired')
  await open(owner, 'ecosystem', '封闭生态实验室'); await expire('initial-expired')
  const oldMessages = owner.messages.length, expiredWindow = owner.currentWindow.id
  await release('initial-expired')
  check('initial_stale_rejection_does_not_send_retry', !owner.messages.slice(oldMessages).some(m => m.includes('已过期')))
  check('initial_stale_rejection_preserves_current_menu', owner.currentWindow?.id === expiredWindow)

  await groups(owner)
  await navigation(owner, 'select', 10, '共享生态详情')
  await navigation(owner, 'back', 49, '共享生态组')
  await detail(owner); await clickObserved(owner, 47)
  assert.ok(title(owner).includes('确认解散共享生态'))
  await navigation(owner, 'cancel-disband', 49, '共享生态详情')
  capture('after-navigation')

  await arm('busy-navigation', 0); await clickObserved(owner, 49); await held('busy-navigation')
  await clickObserved(owner, 50); check('close_button_works_during_navigation', !owner.currentWindow)
  if (owner.currentWindow) owner.closeWindow(owner.currentWindow)
  await release('busy-navigation')
  check('abandoned_navigation_does_not_reopen', !owner.currentWindow)

  await detail(owner); await arm('navigation-permission', 0)
  await clickObserved(owner, 49); await held('navigation-permission'); await permission(owner, false)
  await clickObserved(owner, 4)
  check('pending_navigation_click_rechecks_permission', !owner.currentWindow)
  if (owner.currentWindow) owner.closeWindow(owner.currentWindow)
  await release('navigation-permission'); await permission(owner, true)

  let tick = 0
  for (const kind of ['close', 'switch']) {
    await detail(owner); await arm('command-' + kind, 0)
    await clickObserved(owner, 24); await held('command-' + kind)
    if (kind === 'close') {
      await clickObserved(owner, 50); check('close_button_works_during_command', !owner.currentWindow)
      if (owner.currentWindow) owner.closeWindow(owner.currentWindow)
    } else await open(owner, 'ecosystem', '封闭生态实验室')
    const before = await scheduled(), beforeWindow = owner.currentWindow?.id
    const replyStart = owner.messages.length
    await release('command-' + kind); tick++
    await until(() => owner.messages.slice(replyStart).some(m => m.includes(`第 ${tick} 步`)), 'committed detached step')
    const after = await scheduled(); capture('command-' + kind)
    result.observations.push({ label: 'command-' + kind, before_count: before, after_count: after })
    check('detached_' + kind + '_does_not_schedule_unused_inspection', before === after)
    check('detached_' + kind + '_reports_commit_without_replacing_view', owner.currentWindow?.id === beforeWindow)
  }

  await detail(owner); await arm('refresh-close', 1)
  await click(owner, 24, `第 ${++tick} 步`); await held('refresh-close')
  const committed = observation(); await clickObserved(owner, 50)
  check('close_button_works_during_post_command_refresh', !owner.currentWindow)
  if (owner.currentWindow) owner.closeWindow(owner.currentWindow)
  await release('refresh-close'); capture('refresh-close')
  check('closed_refresh_keeps_committed_step_and_stays_closed', !owner.currentWindow && same(committed, observation()))

  await detail(owner); await arm('navigation-expired', 0)
  await clickObserved(owner, 49); await held('navigation-expired'); await expire('navigation-expired')
  const pending = await status(owner, 'expire-before'), messages = owner.messages.length, beforeExpire = observation()
  await release('navigation-expired'); const recovered = await status(owner, 'expire-after')
  check('current_navigation_expiry_releases_same_holder', pending.holder === recovered.holder && !recovered.busy)
  check('current_navigation_expiry_reports_retry_and_preserves_state', owner.messages.slice(messages).some(m => m.includes('已过期')) && same(beforeExpire, observation()))
  await clickObserved(owner, 49); await until(() => title(owner).includes('共享生态组'), 'navigation retry')
  check('expired_navigation_can_retry_directly')

  // A true write failure remains retryable, and membership is rechecked by the service.
  await detail(owner); const beforeWrite = observation(), mode = statSync(groupDirectory).mode & 0o777
  try {
    chmodSync(groupDirectory, 0o500); await click(owner, 24, '共享生态未保存，旧状态仍有效')
  } finally { chmodSync(groupDirectory, mode) }
  await until(() => textAt(owner, 4).includes(`步数 ${tick}`), 'write failure refresh')
  check('write_failure_preserves_group_and_unblocks', same(beforeWrite, observation()) && !(await status(owner, 'write-failed')).busy)
  capture('write-failed'); await click(owner, 24, `第 ${++tick} 步`)
  await until(() => textAt(owner, 4).includes(`步数 ${tick}`), 'write retry refresh')
  check('write_failure_can_retry_same_menu', !(await status(owner, 'write-retry')).busy); capture('write-retry')

  await detail(peer)
  await command(owner, `ecosystem share remove ${groupId} ${owners[1]}`, '成员数 1/8')
  const beforeRemoved = observation()
  await click(peer, 24, '你不是该共享生态组成员')
  await until(() => title(peer).includes('共享生态组'), 'removed member returns to list')
  check('removed_member_cannot_advance_from_stale_view', same(beforeRemoved, observation()))
  capture('member-removed')
  await command(owner, `ecosystem share add ${groupId} ${owners[1]}`, '成员数 2/8')
  await detail(peer); await detail(owner)
  const beforeStep = observation(); await click(owner, 24, `第 ${++tick} 步`)
  await until(() => textAt(owner, 4).includes(`步数 ${tick}`), 'owner step refresh')
  const afterStep = observation(); await click(peer, 24, '旧步数请求未执行')
  await until(() => textAt(peer, 4).includes(`步数 ${tick}`), 'stale tick refresh')
  check('stale_tick_retry_does_not_advance_twice', !same(beforeStep, afterStep) && same(afterStep, observation()))
  capture('final')

  const drained = await diagnostic('drained', 'SGSHAREDMENU DRAINED')
  check('all_held_production_tasks_released', /captured=12 released=12/.test(drained))
  check('no_event_or_fixture_errors', !/Could not pass event|SGSHAREDMENU ERROR/.test(output))
  check('clients_remain_non_operators', readFileSync(join(directory, 'ops.json'), 'utf8').trim() === '[]')
  check('real_settlement_disabled', /allow-real-settlement: false/.test(readFileSync(join(data, 'config.yml'), 'utf8')))
  await stopServer(); check('owned_server_exits_normally', result.lifecycles.length === 1 && result.lifecycles[0].exit_code === 0)
  assert.deepEqual(Object.entries(result.checks).filter(([, passed]) => !passed).map(([name]) => name), [], 'All shared menu lifecycle checks must pass')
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

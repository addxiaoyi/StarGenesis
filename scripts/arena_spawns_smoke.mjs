/** Full arena team/spawn editing, read-only navigation, review and owned-process recovery. */
import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { createHash, generateKeyPairSync } from 'node:crypto'
import { appendFileSync, chmodSync, copyFileSync, cpSync, existsSync, mkdirSync, readFileSync, readdirSync, statSync, writeFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import net from 'node:net'
import { dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { parseArgs } from 'node:util'
import { captureBenchmarkServerIo, cleanupBenchmarkResources, monitorBenchmarkBot, waitForBenchmarkBot, writeBenchmarkResult } from './server_benchmark.mjs'
import { inventoryItemText, offlinePlayerUuid } from './protocol_proxy_smoke_helpers.mjs'
import { arenaReviewerKeyInfo, signArenaReview, verifyArenaReview } from './arena_review_sign.mjs'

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
const names = ['SgSpawnsOwner', 'SgSpawnsPeer', 'SgSpawnsJudge'], owners = names.map(offlinePlayerUuid)
const recordPath = (domain = 'arena', who = 0) => join(data, 'player-state', owners[who], `${domain}.state`)
const recordHash = (domain = 'arena', who = 0) => sha(readFileSync(recordPath(domain, who)))
const result = { phase: 'P7 complete arena team/spawn editing', kind: args.kind, lifecycle: 'running', passed: false,
  started_at: new Date().toISOString(), checks: {}, lifecycles: [], owners, checkpoints: {}, views: {},
  script_sha256: sha(readFileSync(fileURLToPath(import.meta.url))), plugin_sha256: sha(readFileSync(pluginJar)),
  server_sha256: sha(readFileSync(serverJar)), scope: 'Two non-operator offline players and one offline operator reviewer on a shared Linux host. '
    + 'Ephemeral in-memory reviewer key; actual console trust, signed approval and player draft commands/menu clicks. '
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
  const before = bot.messages.length; appendFileSync(commandLog, `${bot.username} > /genesis ${command}\n`); bot.chat(`/genesis ${command}`)
  await until(() => bot.messages.slice(before).some(text => text.includes(expected)), command)
  await sleep(120) // Inventory changes are delivered on the next server tick after chat feedback.
}
async function click(bot, slot, expected) {
  await sleep(260) // Respect the unchanged worker admission rate.
  const before = bot.contents, messages = bot.messages.length
  const title = JSON.stringify(bot.currentWindow?.title), who = names.indexOf(bot.username)
  const mutation = title.includes('竞技规则集编辑器') && slot >= 2 && slot <= 24 && ![3, 4].includes(slot)
    || title.includes('竞技地图编辑器') && [10, 11, 12, 13, 14, 19, 20, 21, 22, 23, 28, 29, 30, 31, 32, 36, 37, 38, 39].includes(slot)
  const prior = !expected && mutation ? recordHash('arena', who) : null
  appendFileSync(commandLog, `${bot.username} > slot ${slot}\n`)
  await bot.clickWindow(slot, 0, 0)
  await until(() => expected ? bot.messages.slice(messages).some(text => text.includes(expected))
    : mutation ? recordHash('arena', who) !== prior || bot.messages.length > messages : bot.contents > before, expected ?? `slot ${slot}`)
  // A durable checkpoint precedes the player callback and its inventory packet.
  await sleep(140)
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
    const Item = require('prismarine-item')(bot.registry)
    bot._client.on('window_items', packet => {
      const window = packet.windowId === 0 ? bot.inventory : bot.currentWindow
      if (window?.id === packet.windowId) window.selectedItem = Item.fromNotch(packet.carriedItem)
    })
    bot._client.on('set_cursor_item', packet => {
      const window = bot.currentWindow ?? bot.inventory
      window.selectedItem = Item.fromNotch(packet.contents)
    })
    await waitForBenchmarkBot(bot, name)
    assert.equal(bot.player.uuid, offlinePlayerUuid(name))
  }
}
async function stopServer(kill = false) {
  closing = true
  if (kill && monitor && !monitor.isClosed()) {
    check('clients_online_at_arena_crash', bots.length === 3 && bots.every(b => !b._client.ended))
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
const saved = (domain = 'arena', who = 0) => fields(domain, who).get('arena-ruleset-saved-v1')
async function consoleCommand(command, expected) {
  const before = output.length; appendFileSync(commandLog, `console > ${command}\n`)
  server.stdin.write(`genesis ${command}\n`)
  await until(() => output.slice(before).includes(expected), command)
}
const reviewerPem = generateKeyPairSync('ed25519').privateKey.export({ type: 'pkcs8', format: 'pem' })
const reviewerKey = arenaReviewerKeyInfo(reviewerPem), reviewer = owners[2]
const teams = ['red', 'blue', 'green', 'yellow', 'cyan', 'white', 'orange', 'purple']
function editor() {
  const bytes = fields('arena').get('arena-editor-checkpoint-v1'); let offset = 28
  assert.equal(bytes.readInt32BE(0), 0x53474131); assert.equal(bytes.readInt32BE(4), 1)
  const doc = () => { const n = bytes.readInt32BE(offset); offset += 4; const value = JSON.parse(bytes.subarray(offset, offset + n)); offset += n; return value }
  const saved = doc(), draft = doc(), hasPreview = bytes[offset++] !== 0, preview = hasPreview ? doc() : null
  return { saved, draft, preview, undo: bytes.readInt32BE(24) }
}
const spawnCell = (team, slot) => editor().draft.layout.teams.find(t => t.id === team)?.spawns[slot - 1]
const count = () => editor().draft.layout.teams.reduce((n, team) => n + team.spawns.length, 0)
async function put(bot, team, slot, x, y) { await command(bot, `arena spawn ${team} ${slot} ${x} ${y}`, '竞技出生位草稿已更新') }
async function previewSave(bot) { await click(bot, 36, '规则预览 可保存'); await click(bot, 38, '竞技规则集已保存到玩家数据') }
async function palette(bot, page) {
  await click(bot, 35)
  await until(() => JSON.stringify(bot.currentWindow?.title).includes('竞技地图元素'), 'palette')
  for (let i = 0; i < 4 && !textAt(bot, 49).includes(`元素页 ${page}/`); i++) await click(bot, 53)
  assert.ok(textAt(bot, 49).includes(`元素页 ${page}/`))
}
async function select(bot, label) {
  for (let page = 0; page < 3; page++) {
    const slot = bot.currentWindow.slots.slice(0, 45).findIndex(item => inventoryItemText(item).startsWith(`${label}\n`))
    if (slot >= 0) { await click(bot, slot); return }
    await click(bot, 53)
  }
  assert.fail(`Missing tool ${label}`)
}
async function withMode(path, mode, action) {
  const original = statSync(path).mode & 0o777
  try { chmodSync(path, mode); await action() } finally { chmodSync(path, original) }
}
try {
  mkdirSync(data, { recursive: true }); mkdirSync(join(directory, 'checkpoints')); mkdirSync(join(directory, 'fixtures'))
  copyFileSync(resolve(args.eula), join(directory, 'eula.txt'))
  for (const name of ['cache', 'libraries', 'versions']) cpSync(join(runtime, name), join(directory, name), { recursive: true })
  mkdirSync(join(directory, 'config')); copyFileSync(join(runtime, 'config', 'paper-global.yml'), join(directory, 'config', 'paper-global.yml'))
  copyFileSync(pluginJar, join(directory, 'plugins', 'StarGenesis.jar'))
  writeFileSync(join(data, 'config.yml'), 'config-version: 1\nintegrations:\n  allow-real-settlement: false\n')
  writeFileSync(join(directory, 'ops.json'), JSON.stringify([{ uuid: reviewer, name: names[2], level: 4, bypassesPlayerLimit: false }]))
  const socket = net.createServer(); await new Promise(r => socket.listen(0, '127.0.0.1', r)); port = socket.address().port; await new Promise(r => socket.close(r))
  writeFileSync(join(directory, 'server.properties'), ['server-ip=127.0.0.1', `server-port=${port}`, 'online-mode=false', 'enable-rcon=false', 'view-distance=2', 'simulation-distance=2', 'spawn-protection=0', 'max-players=4', 'level-type=minecraft:flat', 'generate-structures=false', 'generator-settings={"layers":[{"block":"minecraft:bedrock","height":1}],"biome":"minecraft:plains"}', ''].join('\n'))
  if (args.kind === 'folia') writeFileSync(join(directory, 'config', 'folia-global.yml'), '_version: 1\nthreaded-regions:\n  threads: 2\n')
  writeFileSync(join(directory, 'fixtures', 'reviewer.json'), JSON.stringify({ reviewer, ...reviewerKey }, null, 2))
  await startServer(); let owner = bots[0]
  for (const bot of bots.slice(0, 2)) {
    await open(bot, 'arena', '竞技规则集编辑器'); await click(bot, 19, '规则预览 可保存'); await click(bot, 22, '竞技规则集已保存到玩家数据')
  }
  const originalSaved = saved(), peerHash = recordHash('arena', 1)
  capture('initial', 'arena'); capture('peer-initial', 'arena', 1)
  await put(owner, 'green', 1, 2, 2); capture('budget-draft', 'arena')
  await click(owner, 19, '规则预览 超出预算'); await click(owner, 22, 'Arena spawn count exceeds the unit budget')
  check('over_budget_draft_cannot_replace_saved_ruleset', saved().equals(originalSaved))
  await click(owner, 20)
  await command(owner, 'arena spawn remove red 2', '后续编号已顺移')
  const minimum = recordHash()
  await command(owner, 'arena spawn remove red 1', '竞技出生位操作未应用')
  check('removing_last_spawn_cannot_leave_one_team', recordHash() === minimum)
  await click(owner, 20)
  for (let i = 0; i < 60; i++) await click(owner, 17)
  for (let i = 0; i < 11; i++) await click(owner, 14)
  for (let t = 0; t < teams.length; t++) for (let s = 1; s <= 8; s++) {
    const n = t * 8 + s - 1; await put(owner, teams[t], s, n % 16, Math.floor(n / 16))
  }
  capture('full-draft', 'arena')
  check('commands_create_eight_named_teams_and_64_seats', count() === 64 && saved().equals(originalSaved))
  const full = recordHash()
  for (const cmd of ['arena spawn ninth 1 10 10', 'arena spawn green 10 10 10', 'arena spawn green 3 16 0',
    'arena spawn green 3 0 1', 'arena spawn Green 1 1 1', 'arena spawn purple 17 10 10', 'arena spawn purple 1 -1 0'])
    await command(owner, cmd, '竞技出生位操作未应用')
  check('invalid_team_gap_duplicate_bounds_and_slot_commands_leave_checkpoint_unchanged', recordHash() === full)
  await click(owner, 26)
  await until(() => JSON.stringify(owner.currentWindow?.title).includes('竞技地图编辑器'), 'map')
  const beforePreviewFault = recordHash(), previewMessages = owner.messages.length
  await withMode(dirname(recordPath()), 0o555, async () => { await click(owner, 36, '竞技规则集操作未应用') })
  check('failed_preview_does_not_report_success_or_change_draft', recordHash() === beforePreviewFault && !owner.messages.slice(previewMessages).some(text => text.includes('规则预览 可保存')))
  await click(owner, 36, '规则预览 可保存'); await until(() => editor().preview !== null, 'preview committed'); capture('preview', 'arena')
  const previewHash = recordHash()
  deniedMode = statSync(dirname(recordPath())).mode & 0o777; chmodSync(dirname(recordPath()), 0o555)
  try {
    await palette(owner, 1); captureView('palette-1', owner)
    await click(owner, 45); await owner.clickWindow(49, 0, 0); await sleep(120); await click(owner, 53); captureView('palette-2', owner)
    await click(owner, 53); await select(owner, 'purple 出生位 8')
    captureView('selected-purple-8', owner)
    assert.ok(textAt(owner, 4).includes('X 15 / 15') && textAt(owner, 4).includes('Y 3 / 15'))
    await click(owner, 0); await click(owner, 8); await click(owner, 1); await click(owner, 7)
    await click(owner, 24); await click(owner, 26)
  } finally { restoreWrites() }
  check('all_tools_pages_selection_and_navigation_are_read_only_and_preserve_preview', recordHash() === previewHash)
  await click(owner, 38, '竞技规则集已保存到玩家数据'); capture('full-saved', 'arena')
  check('64_seat_preview_still_saves_after_read_only_navigation', JSON.parse(saved()).unitBudget === 64)
  const beforeFailure = recordHash()
  await withMode(dirname(recordPath()), 0o555, async () => {
    await putFailure('arena spawn purple 8 14 4')
    await click(owner, 29, '竞技规则集操作未应用')
    assert.ok(textAt(owner, 4).includes('purple 出生位 8'))
  })
  check('command_and_selected_tool_write_failure_preserve_committed_draft', recordHash() === beforeFailure && spawnCell('purple', 8).x === 15)
  await withMode(recordPath(), 0o000, async () => { await putFailure('arena spawn purple 8 14 4') })
  check('unreadable_checkpoint_rejects_command_without_reset', recordHash() === beforeFailure)
  await withMode(join(data, 'published-designs'), 0o000, async () => {
    await putFailure('arena spawn purple 8 14 4'); await click(owner, 29, '竞技规则集操作未应用')
  })
  check('latest_release_acl_read_failure_blocks_commands_and_open_menu_edits', recordHash() === beforeFailure)
  await click(owner, 29); capture('moved', 'arena')
  check('second_page_tool_moves_actual_eighth_spawn_of_eighth_team', spawnCell('purple', 8).x === 14 && spawnCell('purple', 8).y === 4 && spawnCell('red', 1).x === 0)
  await command(owner, 'arena spawn remove purple 3', '后续编号已顺移'); await until(() => textAt(owner, 4).includes('元素 障碍'), 'selection resets after removal'); capture('removed', 'arena')
  check('removal_renumbers_following_slots_and_resets_map_selection', spawnCell('purple', 3).x === 11 && !spawnCell('purple', 8) && textAt(owner, 4).includes('元素 障碍'))
  await click(owner, 37); capture('undo', 'arena')
  assert.deepEqual(spawnCell('purple', 8), { x: 14, y: 4 })
  await palette(owner, 2); await select(owner, 'purple 出生位 8'); await palette(owner, 2)
  const beforeHelp = recordHash(); await click(owner, 47, 'arena spawn remove purple 8')
  check('spawn_command_suggestions_address_selected_team_slot_without_writing', recordHash() === beforeHelp)
  await open(owner, 'arena map', '竞技地图编辑器'); await previewSave(owner); capture('moved-saved', 'arena')
  await put(owner, 'purple', 8, 8, 0); await click(owner, 36, '规则预览 超出预算'); await click(owner, 38, 'overlaps')
  check('cross_team_overlap_cannot_replace_saved_ruleset', JSON.parse(saved()).layout.teams.at(-1).spawns[7].x === 14)
  await click(owner, 37)
  await put(owner, 'purple', 8, 13, 4); capture('pending', 'arena')
  const pendingHash = recordHash(), savedBeforeCrash = saved()
  await stopServer(true); await startServer(); owner = bots[0]
  check('saved_map_unsaved_spawn_and_undo_survive_owned_jvm_crash', recordHash() === pendingHash && saved().equals(savedBeforeCrash))
  capture('recovered', 'arena'); await open(owner, 'arena map', '竞技地图编辑器'); await click(owner, 37)
  capture('recovered-undo', 'arena'); check('recovered_undo_restores_last_saved_spawn', spawnCell('purple', 8).x === 14 && spawnCell('purple', 8).y === 4)
  await command(bots[1], 'arena spawn purple 8 10 10', '竞技出生位操作未应用')
  check('peer_draft_is_independent_and_cannot_address_owners_team', recordHash('arena', 1) === peerHash)
  await click(owner, 41); await click(owner, 2); await click(owner, 19, '规则预览 可保存'); await click(owner, 22, '竞技规则集已保存到玩家数据')
  capture('public-saved', 'arena'); const published = JSON.parse(saved()), hash = published.metadata.hash
  await consoleCommand(`design reviewers trust ${reviewer} ${reviewerKey.publicKeyBase64}`, 'Trusted arena reviewer')
  await command(owner, 'arena publish', '规则集已提交审核')
  const signed = signArenaReview({ privateKeyPem: reviewerPem, hash, reviewer, decision: 'approve' })
  assert.equal(verifyArenaReview({ ...signed, hash, expectedFingerprint: reviewerKey.keyFingerprint }).valid, true)
  writeFileSync(join(directory, 'fixtures', 'approval.json'), JSON.stringify({ hash, ...signed }, null, 2))
  await command(bots[2], `arena approve ${hash} ${signed.signatureBase64}`, '已审核并发布')
  const release = join(data, 'published-designs', sha(published.metadata.id.value), `${published.metadata.version}-${hash}.json`)
  assert.ok(readFileSync(release).equals(saved())); copyFileSync(release, join(directory, 'published.json'))
  copyFileSync(join(data, 'arena-reviews', 'decisions', `${hash}.decision`), join(directory, 'approval.decision'))
  check('edited_64_seat_map_passes_pinned_reviewer_signature_and_publication')
  const beforePlay = owner.messages.length; await command(owner, 'arena play', '竞技房间已创建')
  const room = owner.messages.slice(beforePlay).join('\n').match(/竞技房间已创建 ([0-9a-f-]{36})/)[1]
  result.room = room; result.rosters = []
  for (let page = 1; page <= 8; page++) {
    const before = owner.messages.length; await command(owner, `arena roster ${room} ${page}`, `竞技席位 ${page}/8`)
    result.rosters.push(owner.messages.slice(before).find(text => text.includes(`竞技席位 ${page}/8`)))
  }
  copyFileSync(join(data, 'arena-matches', `${room}.match`), join(directory, 'published-room.match'))
  check('published_map_creates_room_with_all_64_custom_slots', result.rosters.every(text => text.includes('已入座 0/64')))
  await command(owner, `arena stop ${room}`, '竞技房间已停止并删除')
  check('real_settlement_stays_disabled', /allow-real-settlement:\s*false/.test(readFileSync(join(data, 'config.yml'), 'utf8')))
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
async function putFailure(commandText) { await command(bots[0], commandText, '竞技出生位操作未应用') }

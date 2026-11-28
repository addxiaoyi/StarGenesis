/** Authorized published arena editing, confirmation, ACL revocation and player-state recovery. */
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
const names = ['SgEditOwner', 'SgEditPeer', 'SgEditOther', 'SgEditJudge'], owners = names.map(offlinePlayerUuid)
const recordPath = (domain = 'arena', who = 0) => join(data, 'player-state', owners[who], `${domain}.state`)
const recordHash = (domain = 'arena', who = 0) => sha(readFileSync(recordPath(domain, who)))
const result = { phase: 'P7 authorized published arena editor', kind: args.kind, lifecycle: 'running', passed: false,
  started_at: new Date().toISOString(), checks: {}, lifecycles: [], owners, checkpoints: {}, views: {},
  script_sha256: sha(readFileSync(fileURLToPath(import.meta.url))), plugin_sha256: sha(readFileSync(pluginJar)),
  server_sha256: sha(readFileSync(serverJar)), scope: 'Three non-operator offline players and one offline operator reviewer on a shared Linux host. '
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
    check('clients_online_at_arena_crash', bots.length === 4 && bots.every(b => !b._client.ended))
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
const reviewerKey = arenaReviewerKeyInfo(reviewerPem), reviewer = owners[3]
function editor(who) {
  const bytes = fields('arena', who).get('arena-editor-checkpoint-v1'); let offset = 28
  assert.equal(bytes.readInt32BE(0), 0x53474131); assert.equal(bytes.readInt32BE(4), 1)
  const doc = () => { const n = bytes.readInt32BE(offset); offset += 4; const value = JSON.parse(bytes.subarray(offset, offset + n)); offset += n; return value }
  const saved = doc(), draft = doc(), preview = bytes[offset++] ? doc() : null
  return { saved, draft, preview, undo: bytes.readInt32BE(24) }
}
const ownSaved = who => saved('arena', who)
const personalId = who => `genesis:arena/player/${owners[who].replaceAll('-', '')}`
async function withMode(path, mode, action) {
  const original = statSync(path).mode & 0o777
  try { chmodSync(path, mode); await action() } finally { chmodSync(path, original) }
}
async function previewSave(bot) { await click(bot, 19, '规则预览 可保存'); await click(bot, 22, '竞技规则集已保存到玩家数据') }
async function prepare(bot, source) { await open(bot, `arena edit ${source.metadata.id.value} ${source.metadata.version}`, '确认编辑已发布规则') }
async function confirm(bot) {
  await click(bot, 11, '已发布规则已打开为竞技草稿')
  await until(() => JSON.stringify(bot.currentWindow?.title).includes('竞技规则集编辑器') && textAt(bot, 4).includes('竞技规则集'), 'editor after confirmation')
}
async function publish(who, label) {
  const doc = JSON.parse(ownSaved(who)), hash = doc.metadata.hash
  await command(bots[who], 'arena publish', '规则集已提交审核')
  const signed = signArenaReview({ privateKeyPem: reviewerPem, hash, reviewer, decision: 'approve' })
  assert.equal(verifyArenaReview({ ...signed, hash, expectedFingerprint: reviewerKey.keyFingerprint }).valid, true)
  await command(bots[3], `arena approve ${hash} ${signed.signatureBase64}`, '已审核并发布')
  const release = join(data, 'published-designs', sha(doc.metadata.id.value), `${doc.metadata.version}-${hash}.json`)
  assert.ok(readFileSync(release).equals(ownSaved(who)))
  copyFileSync(release, join(directory, 'fixtures', `${label}.json`))
  copyFileSync(join(data, 'arena-reviews', 'decisions', `${hash}.decision`), join(directory, 'fixtures', `${label}.decision`))
  writeFileSync(join(directory, 'fixtures', `${label}-approval.json`), JSON.stringify({ hash, ...signed }, null, 2))
  result.releases.push({ label, hash, version: doc.metadata.version, submitter: owners[who], author: doc.metadata.author, file_sha256: sha(readFileSync(release)) })
  return doc
}
try {
  mkdirSync(data, { recursive: true }); mkdirSync(join(directory, 'checkpoints')); mkdirSync(join(directory, 'fixtures'))
  copyFileSync(resolve(args.eula), join(directory, 'eula.txt'))
  for (const name of ['cache', 'libraries', 'versions']) cpSync(join(runtime, name), join(directory, name), { recursive: true })
  mkdirSync(join(directory, 'config')); copyFileSync(join(runtime, 'config', 'paper-global.yml'), join(directory, 'config', 'paper-global.yml'))
  copyFileSync(pluginJar, join(directory, 'plugins', 'StarGenesis.jar'))
  writeFileSync(join(data, 'config.yml'), 'config-version: 1\nintegrations:\n  allow-real-settlement: false\n')
  writeFileSync(join(directory, 'ops.json'), JSON.stringify([{ uuid: reviewer, name: names[3], level: 4, bypassesPlayerLimit: false }]))
  const socket = net.createServer(); await new Promise(r => socket.listen(0, '127.0.0.1', r)); port = socket.address().port; await new Promise(r => socket.close(r))
  writeFileSync(join(directory, 'server.properties'), ['server-ip=127.0.0.1', `server-port=${port}`, 'online-mode=false', 'enable-rcon=false', 'view-distance=2', 'simulation-distance=2', 'spawn-protection=0', 'max-players=6', 'level-type=minecraft:flat', 'generate-structures=false', 'generator-settings={"layers":[{"block":"minecraft:bedrock","height":1}],"biome":"minecraft:plains"}', ''].join('\n'))
  if (args.kind === 'folia') writeFileSync(join(directory, 'config', 'folia-global.yml'), '_version: 1\nthreaded-regions:\n  threads: 2\n')
  writeFileSync(join(directory, 'fixtures', 'reviewer.json'), JSON.stringify({ reviewer, ...reviewerKey }, null, 2))
  result.releases = []
  await startServer(); let owner = bots[0], peer = bots[1], other = bots[2]
  for (const bot of bots.slice(0, 3)) { await open(bot, 'arena', '竞技规则集编辑器'); await previewSave(bot) }
  for (const [i, label] of ['owner-initial', 'peer-initial', 'other-initial'].entries()) capture(label, 'arena', i)
  const otherInitial = recordHash('arena', 2)
  await consoleCommand(`design reviewers trust ${reviewer} ${reviewerKey.publicKeyBase64}`, 'Trusted arena reviewer')
  const personal = await publish(1, 'personal-0'), originalPersonal = ownSaved(1)
  await command(owner, `arena grant ${owners[1]}`, '规则集草稿已授权')
  const source = await publish(0, 'granted-1'); capture('owner-granted', 'arena')
  assert.equal(source.metadata.version, '1.0.1')
  await command(other, `arena edit ${source.metadata.id.value} ${source.metadata.version}`, '最新发布版本未授权你编辑')
  check('outsider_cannot_open_private_published_ruleset', recordHash('arena', 2) === otherInitial)
  await command(peer, `arena edit ${source.metadata.id.value} 1.0.0`, '请从最新发布版本')
  await command(peer, 'arena edit ../outside 1.0.0', '无法打开已发布规则')
  await command(peer, `arena edit ${source.metadata.id.value} 1.00.0`, '无法打开已发布规则')
  check('stale_version_and_malformed_identity_rejected_before_draft_change', ownSaved(1).equals(originalPersonal))
  await click(peer, 11); capture('peer-personal-pending', 'arena', 1)
  const beforeConfirm = recordHash('arena', 1)
  await prepare(peer, source); captureView('confirmation', peer)
  check('confirmation_shows_exact_source_author_and_next_version', textAt(peer, 4).includes(source.metadata.hash) && textAt(peer, 4).includes(owners[0]) && textAt(peer, 4).includes('1.0.1 → 草稿 1.0.2') && recordHash('arena', 1) === beforeConfirm)
  await peer.clickWindow(15, 0, 0); await until(() => !peer.currentWindow, 'cancelled')
  check('cancel_preserves_personal_draft_and_saved_bytes', recordHash('arena', 1) === beforeConfirm)
  await prepare(peer, source); await command(peer, 'arena spawn red 1 1 0', '竞技出生位草稿已更新')
  const changed = recordHash('arena', 1); await click(peer, 11, '草稿或已保存规则已变化')
  check('stale_confirmation_cannot_overwrite_newer_personal_draft', recordHash('arena', 1) === changed)
  capture('peer-before-confirm', 'arena', 1)
  await prepare(peer, source)
  await withMode(recordPath('arena', 1), 0o000, async () => { await click(peer, 11, '竞技编辑未应用') })
  await withMode(dirname(recordPath('arena', 1)), 0o555, async () => { await click(peer, 11, '竞技编辑未应用') })
  await withMode(join(data, 'published-designs'), 0o000, async () => { await click(peer, 11, '竞技编辑未应用') })
  check('read_write_and_published_catalog_faults_preserve_confirmation_and_checkpoint', recordHash('arena', 1) === changed)
  await confirm(peer); capture('peer-collaboration-draft', 'arena', 1)
  check('repaired_confirmation_opens_authorized_new_version_without_replacing_saved_design', ownSaved(1).equals(originalPersonal) && editor(1).draft.metadata.author === owners[0] && editor(1).draft.metadata.version === '1.0.2')
  check('collaborator_menu_hides_author_only_sharing_controls', !textAt(peer, 2).includes('公开读取') && !textAt(peer, 5).includes('允许克隆'))
  await command(peer, 'arena spawn red 1 2 0', '竞技出生位草稿已更新'); await previewSave(peer)
  capture('peer-collaboration-saved', 'arena', 1)
  const peerSaved = ownSaved(1), ownerOriginal = ownSaved(0)
  await command(peer, `arena grant ${owners[2]}`, 'Only the arena author can change permissions')
  check('collaborator_cannot_grant_permissions_and_owner_local_saved_design_is_unchanged', ownSaved(1).equals(peerSaved) && ownSaved(0).equals(ownerOriginal))
  const collaboration = await publish(1, 'collaboration-2')
  check('collaborator_can_publish_reviewed_new_version_with_original_author', collaboration.metadata.author === owners[0] && collaboration.metadata.version === '1.0.2' && collaboration.layout.teams[0].spawns[0].x === 2)
  await prepare(peer, collaboration); const beforeRevoke = recordHash('arena', 1)
  await prepare(owner, collaboration); await confirm(owner); await previewSave(owner)
  capture('owner-adopted', 'arena')
  await command(owner, `arena revoke ${owners[1]}`, '规则集草稿已撤销')
  const revoked = await publish(0, 'revoked-4')
  await click(peer, 11, '最新发布版本未授权你编辑')
  check('published_revocation_invalidates_pending_confirmation_without_overwrite', recordHash('arena', 1) === beforeRevoke)
  await command(owner, `arena grant ${owners[1]}`, '规则集草稿已授权')
  const regranted = await publish(0, 'regranted-5')
  await click(peer, 11, '请从最新发布版本')
  check('regrant_does_not_revive_confirmation_for_an_older_version', recordHash('arena', 1) === beforeRevoke)
  await prepare(peer, regranted); await confirm(peer); await click(peer, 26)
  await until(() => JSON.stringify(peer.currentWindow?.title).includes('竞技地图编辑器'), 'peer map')
  capture('peer-before-live-revoke', 'arena', 1); const liveDraft = recordHash('arena', 1)
  await command(owner, `arena revoke ${owners[1]}`, '规则集草稿已撤销')
  const finalSource = await publish(0, 'revoked-6')
  await click(peer, 21, '规则集编辑存档无效')
  await click(peer, 38, '规则集编辑存档无效')
  await command(peer, 'arena spawn red 1 3 0', '竞技出生位操作未应用')
  check('latest_acl_blocks_held_menu_save_and_spawn_command_after_revocation', recordHash('arena', 1) === liveDraft && ownSaved(1).equals(peerSaved))
  await open(peer, 'arena reset', '竞技规则集编辑器'); capture('peer-personal-reset-draft', 'arena', 1)
  check('reset_after_revoked_collaborative_save_recovers_own_identity_and_published_version', editor(1).draft.metadata.id.value === personalId(1) && editor(1).draft.metadata.version === '1.0.1' && ownSaved(1).equals(peerSaved))
  await previewSave(peer); capture('peer-personal-reset-saved', 'arena', 1)
  check('personal_reset_save_replaces_foreign_saved_design_only_after_preview', JSON.parse(ownSaved(1)).metadata.author === owners[1] && JSON.parse(ownSaved(1)).metadata.version === '1.0.1')
  await click(peer, 11); capture('peer-pending-crash', 'arena', 1)
  await prepare(owner, finalSource); const beforeCrash = [recordHash('arena', 0), recordHash('arena', 1)]
  capture('owner-unconfirmed-crash', 'arena')
  await stopServer(true); await startServer(); owner = bots[0]; peer = bots[1]; other = bots[2]
  check('restart_preserves_personal_saved_and_unsaved_draft_and_discards_unconfirmed_switch', beforeCrash.every((hash, i) => recordHash('arena', i) === hash))
  capture('owner-recovered', 'arena'); capture('peer-recovered', 'arena', 1)
  await open(peer, 'arena', '竞技规则集编辑器'); await click(peer, 20)
  await until(() => editor(1).draft.width === 16, 'recovered undo'); capture('peer-recovered-undo', 'arena', 1)
  check('undo_after_recovery_restores_reset_saved_design', editor(1).draft.metadata.id.value === personalId(1) && editor(1).draft.width === 16)
  const recoveredPersonal = recordHash('arena', 1)
  await command(peer, `arena edit ${finalSource.metadata.id.value} ${finalSource.metadata.version}`, '最新发布版本未授权你编辑')
  check('revoked_editor_cannot_reopen_source_after_restart', recordHash('arena', 1) === recoveredPersonal && recordHash('arena', 2) === otherInitial)
  for (const release of result.releases) {
    const doc = JSON.parse(readFileSync(join(directory, 'fixtures', `${release.label}.json`)))
    assert.equal(sha(readFileSync(join(data, 'published-designs', sha(doc.metadata.id.value), `${doc.metadata.version}-${doc.metadata.hash}.json`))), release.file_sha256)
  }
  check('all_six_immutable_releases_remain_unchanged', result.releases.length === 6)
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

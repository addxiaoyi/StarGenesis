/** Arena grant/revoke preserve the current draft, authorize its author, and commit only after validation. */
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
const names = ['SgGrantOwner', 'SgGrantPeer', 'SgGrantOther', 'SgGrantJudge'], owners = names.map(offlinePlayerUuid)
const recordPath = (domain = 'arena', who = 0) => join(data, 'player-state', owners[who], `${domain}.state`)
const recordHash = (domain = 'arena', who = 0) => sha(readFileSync(recordPath(domain, who)))
const result = { phase: 'P7 draft-preserving arena permissions', kind: args.kind, lifecycle: 'running', passed: false,
  started_at: new Date().toISOString(), checks: {}, lifecycles: [], owners, checkpoints: {}, views: {},
  script_sha256: sha(readFileSync(fileURLToPath(import.meta.url))), plugin_sha256: sha(readFileSync(pluginJar)),
  server_sha256: sha(readFileSync(serverJar)), scope: 'Three non-operator offline players and one offline operator reviewer on a shared Linux host. '
    + 'Ephemeral in-memory reviewer key; actual console trust, signed approvals and player permissions/clone commands/menu clicks. '
    + 'One owned JVM SIGKILL. No human, physical power-loss or performance acceptance.' }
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
    bots.push(bot); bot.messages = []; bot.components = []; bot.windows = 0; bot.contents = 0
    monitorBenchmarkBot(bot, name, { events: [] }, () => closing, fail)
    bot.on('messagestr', message => { bot.messages.push(message); appendFileSync(commandLog, `${name} < ${message}\n`) })
    bot.on('message', message => bot.components.push(message.json))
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
async function prepareEdit(bot, source) { await open(bot, `arena edit ${source.metadata.id.value} ${source.metadata.version}`, '确认编辑已发布规则') }
async function confirmEdit(bot) {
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
const sourcePath = source => join(data, 'published-designs', sha(source.metadata.id.value), `${source.metadata.version}-${source.metadata.hash}.json`)
const reference = source => ({ id: source.metadata.id, version: source.metadata.version, hash: source.metadata.hash })
function hasSource(doc, source) {
  const dependencies = doc.metadata.dependencies
  return dependencies.length === 1 && dependencies[0].id.value === source.metadata.id.value
    && dependencies[0].version === source.metadata.version && dependencies[0].hash === source.metadata.hash
}
function assertClone(who, source, version) {
  const draft = editor(who).draft
  assert.equal(draft.metadata.id.value, personalId(who)); assert.equal(draft.metadata.author, owners[who]); assert.equal(draft.metadata.version, version)
  assert.deepEqual(draft.metadata.permissions, { publicRead: false, allowClone: false, editors: [] })
  assert.deepEqual(draft.metadata.dependencies, [reference(source)])
  const body = doc => Object.fromEntries(Object.entries(doc).filter(([key]) => key !== 'metadata'))
  assert.deepEqual(body(draft), body(source)); assert.equal(editor(who).preview, null); assert.equal(editor(who).undo, 0)
}
async function prepareClone(bot, source) { await open(bot, `arena clone ${source.metadata.id.value} ${source.metadata.version}`, '确认复制竞技规则') }
async function confirmClone(bot) {
  await click(bot, 11, '规则已复制为你的私有竞技草稿')
  await until(() => JSON.stringify(bot.currentWindow?.title).includes('竞技规则集编辑器') && textAt(bot, 4).includes('竞技规则集'), 'editor after clone')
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
  const body = doc => Object.fromEntries(Object.entries(doc).filter(([key]) => key !== 'metadata'))
  const next = version => { const [a, b, c] = version.split('.').map(Number); return `${a}.${b}.${c + 1}` }
  function assertPermissionSave(who, draft, editors) {
    const current = JSON.parse(ownSaved(who)), m = current.metadata, before = draft.metadata
    assert.deepEqual(body(current), body(draft)); assert.equal(m.id.value, before.id.value); assert.equal(m.author, before.author)
    assert.equal(m.version, next(before.version)); assert.deepEqual(m.dependencies, before.dependencies)
    assert.equal(m.permissions.publicRead, before.permissions.publicRead); assert.equal(m.permissions.allowClone, before.permissions.allowClone)
    assert.deepEqual(m.permissions.editors, [...editors].sort()); assert.deepEqual(editor(who).draft, current); assert.deepEqual(editor(who).saved, current)
    assert.equal(editor(who).undo, 0); assert.equal(editor(who).preview, null)
    return current
  }
  await startServer(); let owner = bots[0], peer = bots[1], other = bots[2]
  await command(owner, `arena grant ${owners[2]}`, '请先保存你的竞技规则集草稿')
  check('permission_command_still_requires_a_saved_baseline')
  for (const bot of bots.slice(0, 3)) { await open(bot, 'arena', '竞技规则集编辑器'); await previewSave(bot) }
  await consoleCommand(`design reviewers trust ${reviewer} ${reviewerKey.publicKeyBase64}`, 'Trusted arena reviewer')
  await click(owner, 11); await click(owner, 2); await click(owner, 5)
  await command(owner, 'arena spawn red 1 2 0', '竞技出生位草稿已更新')
  const grantDraft = editor(0).draft; capture('owner-before-grant', 'arena')
  assert.notDeepEqual(grantDraft, JSON.parse(ownSaved(0)))
  await command(owner, `arena grant ${owners[2]}`, '规则集草稿已授权')
  const granted = assertPermissionSave(0, grantDraft, [owners[2]]); capture('owner-granted', 'arena')
  check('grant_saves_current_map_dimensions_sharing_and_version_without_resetting_draft', granted.width === 17 && granted.metadata.permissions.publicRead && granted.metadata.permissions.allowClone)
  await publish(0, 'source-granted')
  await prepareEdit(other, granted); await confirmEdit(other); await previewSave(other); capture('other-foreign-saved', 'arena', 2)
  const foreign = recordHash('arena', 2)
  await command(other, `arena grant ${owners[1]}`, '编辑者权限未更改')
  await command(other, `arena revoke ${owners[2]}`, '编辑者权限未更改')
  check('authorized_collaborator_cannot_grant_or_revoke', recordHash('arena', 2) === foreign)
  await command(owner, 'arena spawn red 1 3 0', '竞技出生位草稿已更新')
  const revokeDraft = editor(0).draft; capture('owner-before-revoke', 'arena')
  await command(owner, `arena revoke ${owners[2]}`, '规则集草稿已撤销')
  assertPermissionSave(0, revokeDraft, []); capture('owner-revoked', 'arena')
  check('revoke_saves_current_map_and_only_removes_target_editor')
  await publish(0, 'source-revoked')
  await command(other, `arena grant ${owners[1]}`, '编辑者权限未更改')
  check('revoked_foreign_draft_cannot_change_permissions', recordHash('arena', 2) === foreign)
  await prepareClone(other, granted); await confirmClone(other); capture('other-personal-pending', 'arena', 2)
  const personalDraft = editor(2).draft, oldForeign = ownSaved(2)
  assert.equal(JSON.parse(oldForeign).metadata.author, owners[0])
  await command(other, `arena grant ${owners[1]}`, '规则集草稿已授权')
  const personal = assertPermissionSave(2, personalDraft, [owners[1]]); capture('other-personal-granted', 'arena', 2)
  check('grant_uses_new_personal_clone_even_when_outer_save_is_revoked_foreign_design', personal.metadata.author === owners[2]
    && personal.metadata.id.value === personalId(2) && hasSource(personal, granted) && !ownSaved(2).equals(oldForeign))
  await publish(2, 'other-personal')
  await command(owner, 'arena spawn red 1 15 15', '竞技出生位草稿已更新')
  const invalid = recordHash(); capture('owner-invalid-draft', 'arena')
  await command(owner, `arena grant ${owners[1]}`, '编辑者权限未更改')
  check('invalid_current_map_rejects_without_saving_old_valid_baseline_or_erasing_draft', recordHash() === invalid)
  await click(owner, 20); const beforeFaults = recordHash(); capture('owner-valid-before-faults', 'arena')
  for (const path of [recordPath(), join(data, 'published-designs')]) await withMode(path, 0o000, async () => {
    await command(owner, `arena grant ${owners[1]}`, '编辑者权限未更改')
  })
  check('saved_and_current_acl_read_faults_preserve_player_bytes', recordHash() === beforeFaults)
  const heldView = textAt(owner, 4)
  await withMode(dirname(recordPath()), 0o500, async () => {
    const from = owner.messages.length
    await command(owner, `arena grant ${owners[1]}`, '编辑者权限未更改')
    assert.ok(owner.messages.slice(from).every(line => !line.includes('规则集草稿已授权')))
  })
  check('permission_write_failure_preserves_draft_and_held_editor_without_success_feedback', recordHash() === beforeFaults && textAt(owner, 4) === heldView)
  await click(owner, 11); const retryDraft = editor(0).draft; capture('owner-before-retry', 'arena')
  await command(owner, `arena grant ${owners[1]}`, '规则集草稿已授权')
  assertPermissionSave(0, retryDraft, [owners[1]]); capture('owner-retry-saved', 'arena')
  check('repaired_store_retries_from_held_current_draft')
  await publish(0, 'source-retry')
  const duplicate = recordHash()
  await command(owner, `arena grant ${owners[1]}`, '编辑者权限未更改')
  await command(owner, `arena revoke ${owners[2]}`, '编辑者权限未更改')
  check('duplicate_grant_and_absent_revoke_preserve_saved_and_editor_state', recordHash() === duplicate)
  await command(owner, 'arena spawn red 1 4 0', '竞技出生位草稿已更新')
  const crashDraft = editor(0).draft, crashHash = recordHash(); capture('owner-before-crash', 'arena')
  await withMode(dirname(recordPath()), 0o500, async () => { await command(owner, `arena grant ${owners[2]}`, '编辑者权限未更改') })
  assert.equal(recordHash(), crashHash)
  await stopServer(true); await startServer(); owner = bots[0]; peer = bots[1]; other = bots[2]
  assert.equal(recordHash(), crashHash); capture('owner-recovered', 'arena')
  await command(owner, `arena grant ${owners[2]}`, '规则集草稿已授权')
  assertPermissionSave(0, crashDraft, [owners[1], owners[2]]); capture('owner-recovered-grant', 'arena')
  check('grant_recovers_unsaved_checkpoint_after_owned_process_crash_without_open_menu')
  await publish(0, 'source-recovered')
  await command(other, 'arena spawn red 1 5 0', '竞技出生位草稿已更新')
  const personalRevoke = editor(2).draft; capture('other-before-revoke', 'arena', 2)
  await command(other, `arena revoke ${owners[1]}`, '规则集草稿已撤销')
  assertPermissionSave(2, personalRevoke, []); capture('other-personal-revoked', 'arena', 2)
  check('revoke_preserves_personal_copy_and_exact_historical_dependency_after_restart')
  await publish(2, 'other-revoked')
  const legacy = JSON.parse(readFileSync(join(data, 'published-designs', sha('genesis:arena_ruleset'), '1.0.0-f6c427b6933bc200208842d84a649a5532d6fa51e4c40de3588774517bfde7c1.json')))
  await prepareClone(peer, legacy); await confirmClone(peer); const legacyDraft = editor(1).draft; capture('peer-legacy-pending', 'arena', 1)
  await command(peer, `arena grant ${owners[2]}`, '规则集草稿已授权')
  const savedLegacy = assertPermissionSave(1, legacyDraft, [owners[2]]); capture('peer-legacy-granted', 'arena', 1)
  check('grant_preserves_legacy_schema_and_uses_selected_copy_instead_of_old_saved_map', savedLegacy.metadata.schemaVersion === 1 && !savedLegacy.layout && hasSource(savedLegacy, legacy))
  await publish(1, 'peer-legacy')
  for (const release of result.releases) {
    const doc = JSON.parse(readFileSync(join(directory, 'fixtures', `${release.label}.json`)))
    assert.equal(sha(readFileSync(sourcePath(doc))), release.file_sha256)
  }
  check('all_seven_signed_releases_remain_immutable', result.releases.length === 7)
  check('real_settlement_stays_disabled', /allow-real-settlement:\s*false/.test(readFileSync(join(data, 'config.yml'), 'utf8')))
  await stopServer(); check('owned_lifecycles_exit', result.lifecycles.length === 2 && result.lifecycles[0].signal === 'SIGKILL' && result.lifecycles[1].exit_code === 0)
  result.passed = Object.values(result.checks).every(Boolean)
} catch (error) { result.error = error.stack ?? String(error); process.exitCode = 1 }
finally {
  try { await stopServer() } catch (error) { result.cleanup_error = String(error); result.passed = false; process.exitCode = 1 }
  result.lifecycle = 'completed'; result.completed_at = new Date().toISOString()
  result.server_log_sha256 = existsSync(serverLog) ? sha(readFileSync(serverLog)) : null
  result.command_log_sha256 = existsSync(commandLog) ? sha(readFileSync(commandLog)) : null
  writeBenchmarkResult(resultPath, result); console.log(JSON.stringify({ passed: result.passed, checks: Object.keys(result.checks).length, error: result.error, cleanup_error: result.cleanup_error, result: resultPath }, null, 2))
}

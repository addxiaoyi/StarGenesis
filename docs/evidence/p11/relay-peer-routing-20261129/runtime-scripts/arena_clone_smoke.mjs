/** Exact public arena cloning, personal version confirmation, provenance, publication and recovery. */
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
const names = ['SgCopyOwner', 'SgCopyPeer', 'SgCopyOther', 'SgCopyJudge'], owners = names.map(offlinePlayerUuid)
const recordPath = (domain = 'arena', who = 0) => join(data, 'player-state', owners[who], `${domain}.state`)
const recordHash = (domain = 'arena', who = 0) => sha(readFileSync(recordPath(domain, who)))
const result = { phase: 'P7 personal arena cloning', kind: args.kind, lifecycle: 'running', passed: false,
  started_at: new Date().toISOString(), checks: {}, lifecycles: [], owners, checkpoints: {}, views: {},
  script_sha256: sha(readFileSync(fileURLToPath(import.meta.url))), plugin_sha256: sha(readFileSync(pluginJar)),
  server_sha256: sha(readFileSync(serverJar)), scope: 'Three non-operator offline players and one offline operator reviewer on a shared Linux host. '
    + 'Ephemeral in-memory reviewer key; actual console trust, signed approval and player draft commands/menu clicks. '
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
async function catalog(bot, label) {
  const start = bot.messages.length, from = bot.components.length
  await command(bot, 'arena releases', '已发布竞技规则集')
  result.catalog[label] = { actor: bot.player.uuid, lines: bot.messages.slice(start), components: bot.components.slice(from) }
  return result.catalog[label]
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
  result.catalog = {}
  await startServer(); let owner = bots[0], peer = bots[1], other = bots[2]
  for (const bot of bots.slice(0, 3)) { await open(bot, 'arena', '竞技规则集编辑器'); await previewSave(bot) }
  for (const [i, label] of ['owner-initial', 'peer-initial', 'other-initial'].entries()) capture(label, 'arena', i)
  const initialPeerSaved = ownSaved(1)
  await consoleCommand(`design reviewers trust ${reviewer} ${reviewerKey.publicKeyBase64}`, 'Trusted arena reviewer')
  await publish(1, 'peer-personal-0'); await publish(2, 'other-personal-0')
  await command(owner, `arena grant ${owners[2]}`, '规则集草稿已授权')
  const privateSource = await publish(0, 'source-private-1')
  const initialPeers = [recordHash('arena', 1), recordHash('arena', 2)]
  for (const bot of [peer, other]) await command(bot, `arena clone ${personalId(0)} ${privateSource.metadata.version}`, '此发布版本未开放公开读取和复制')
  check('private_source_rejects_outsider_and_current_editor_without_changes', initialPeers.every((hash, i) => recordHash('arena', i + 1) === hash))
  await click(owner, 2); await previewSave(owner)
  const readonly = await publish(0, 'source-readonly-2')
  for (const bot of [owner, peer]) await command(bot, `arena clone ${personalId(0)} ${readonly.metadata.version}`, '此发布版本未开放公开读取和复制')
  check('public_read_without_clone_permission_rejects_even_the_author', recordHash('arena', 1) === initialPeers[0])
  await click(owner, 5); await click(owner, 11); await command(owner, 'arena spawn red 1 2 0', '竞技出生位草稿已更新')
  await previewSave(owner); const source = await publish(0, 'source-cloneable-3'); capture('owner-source', 'arena')
  const list = await catalog(peer, 'before-clone')
  const row = list.lines.find(line => line.startsWith(`${personalId(0)}@${source.metadata.version} `))
  const readOnlyRow = list.lines.find(line => line.startsWith(`${personalId(0)}@${readonly.metadata.version} `))
  check('catalog_suggests_exact_clone_only_for_public_cloneable_versions', row.includes('[复制]') && !row.includes('[编辑]') && !readOnlyRow.includes('[复制]')
    && JSON.stringify(list.components).includes(`/genesis arena clone ${personalId(0)} ${source.metadata.version}`))
  const completion = await peer.tabComplete('/genesis arena cl')
  check('clone_command_is_discoverable', completion.some(item => item.match === 'clone'))
  for (const commandText of ['arena clone ../outside 1.0.0', `arena clone ${personalId(0)} 1.00.0`, 'arena clone missing:arena 1.0.0'])
    await command(peer, commandText, '无法复制竞技规则')
  check('malformed_and_missing_sources_preserve_personal_data', recordHash('arena', 1) === initialPeers[0])
  await open(peer, 'arena', '竞技规则集编辑器'); await click(peer, 11); capture('peer-pending', 'arena', 1)
  const pending = recordHash('arena', 1)
  await prepareClone(peer, source); captureView('confirmation', peer)
  check('confirmation_shows_source_author_hash_and_exact_personal_target', textAt(peer, 4).includes(source.metadata.hash)
    && textAt(peer, 4).includes(owners[0]) && textAt(peer, 4).includes(`${personalId(1)}@1.0.1`) && recordHash('arena', 1) === pending)
  await peer.clickWindow(15, 0, 0); await until(() => !peer.currentWindow, 'cancel clone')
  check('cancel_preserves_saved_and_unsaved_personal_state', recordHash('arena', 1) === pending)
  await prepareClone(peer, source); await command(peer, 'arena spawn red 1 1 0', '竞技出生位草稿已更新')
  const changedDraft = recordHash('arena', 1); await click(peer, 11, '草稿或已保存规则已变化')
  check('old_confirmation_cannot_replace_a_newer_draft', recordHash('arena', 1) === changedDraft)
  await prepareClone(peer, source); await command(peer, `arena grant ${owners[2]}`, '规则集草稿已授权')
  const changedSaved = recordHash('arena', 1); await click(peer, 11, '草稿或已保存规则已变化')
  check('old_confirmation_cannot_replace_a_newer_save', recordHash('arena', 1) === changedSaved)
  const personalGranted = await publish(1, 'peer-granted-1'); capture('peer-granted', 'arena', 1)
  await prepareEdit(other, personalGranted); await confirmEdit(other); await previewSave(other)
  await prepareClone(peer, source); const beforeConcurrent = recordHash('arena', 1)
  const newerPersonal = await publish(2, 'peer-collaborated-2'); capture('other-foreign-saved', 'arena', 2)
  await click(peer, 11, '个人发布版本已变化')
  check('collaborator_publication_invalidates_displayed_target_version', recordHash('arena', 1) === beforeConcurrent && newerPersonal.metadata.author === owners[1])
  await prepareClone(peer, source)
  check('fresh_confirmation_uses_latest_personal_published_patch', textAt(peer, 4).includes(`${personalId(1)}@1.0.3`))
  await withMode(recordPath('arena', 1), 0o000, async () => { await click(peer, 11, '竞技复制未应用') })
  check('player_state_read_fault_preserves_confirmation_and_draft', recordHash('arena', 1) === beforeConcurrent)
  await withMode(sourcePath(source), 0o000, async () => { await click(peer, 11, '竞技复制未应用') })
  check('source_read_fault_preserves_confirmation_and_draft', recordHash('arena', 1) === beforeConcurrent)
  await withMode(dirname(recordPath('arena', 1)), 0o500, async () => {
    const start = peer.messages.length; await click(peer, 11, '竞技复制未应用')
    assert.ok(peer.messages.slice(start).every(line => !line.includes('规则已复制为你的私有竞技草稿')))
  })
  check('write_fault_does_not_commit_or_report_copy_success', recordHash('arena', 1) === beforeConcurrent)
  const beforeCloneSaved = ownSaved(1); await confirmClone(peer); capture('peer-clone-draft', 'arena', 1)
  assertClone(1, source, '1.0.3')
  check('retry_clones_exact_content_to_private_personal_draft_and_keeps_saved_bytes', ownSaved(1).equals(beforeCloneSaved))
  const beforePreview = recordHash('arena', 1); await click(peer, 22, '竞技规则集操作未应用')
  check('cloned_draft_requires_fresh_preview_before_save', recordHash('arena', 1) === beforePreview && ownSaved(1).equals(beforeCloneSaved))
  await previewSave(peer); capture('peer-clone-saved', 'arena', 1)
  const clone = await publish(1, 'peer-clone-3')
  check('copied_design_can_be_saved_reviewed_and_published_under_new_author', clone.metadata.author === owners[1] && clone.metadata.id.value === personalId(1)
    && hasSource(clone, source) && clone.metadata.permissions.editors.length === 0)
  await click(owner, 2); await click(owner, 5); await previewSave(owner)
  const withdrawn = await publish(0, 'source-private-5'); capture('owner-private-latest', 'arena')
  const historic = await catalog(peer, 'private-latest')
  check('historical_public_clone_license_remains_discoverable_after_new_private_release', historic.lines.some(line => line.startsWith(`${personalId(0)}@${source.metadata.version} `) && line.includes('历史') && line.includes('[复制]'))
    && !historic.lines.some(line => line.startsWith(`${personalId(0)}@${withdrawn.metadata.version} `)))
  await command(other, `arena clone ${personalId(0)} ${withdrawn.metadata.version}`, '此发布版本未开放公开读取和复制')
  await command(other, 'arena', '规则集编辑存档无效')
  const foreignSaved = ownSaved(2)
  await prepareClone(other, source); await confirmClone(other); capture('other-clone-draft', 'arena', 2)
  assertClone(2, source, '1.0.1')
  check('revoked_collaborative_save_can_clone_historical_source_using_own_latest_version', ownSaved(2).equals(foreignSaved))
  await click(peer, 11); capture('peer-pending-crash', 'arena', 1)
  await prepareClone(peer, source); const beforeCrash = [recordHash('arena', 1), recordHash('arena', 2)]
  captureView('unconfirmed-crash', peer)
  await stopServer(true); await startServer(); owner = bots[0]; peer = bots[1]; other = bots[2]
  check('confirmed_copy_and_unsaved_edit_recover_while_unconfirmed_copy_is_discarded', beforeCrash.every((hash, i) => recordHash('arena', i + 1) === hash))
  capture('peer-recovered', 'arena', 1); capture('other-recovered', 'arena', 2)
  await open(peer, 'arena', '竞技规则集编辑器'); await click(peer, 20)
  await until(() => editor(1).draft.width === source.width, 'restored undo'); capture('peer-recovered-undo', 'arena', 1)
  check('recovered_undo_keeps_clone_identity_and_provenance', editor(1).draft.metadata.author === owners[1]
    && hasSource(editor(1).draft, source))
  await open(other, 'arena', '竞技规则集编辑器'); await previewSave(other); capture('other-clone-saved', 'arena', 2)
  await publish(2, 'other-clone-1')
  check('recovered_historical_copy_can_still_pass_signed_publication')
  const legacy = JSON.parse(readFileSync(join(data, 'published-designs', sha('genesis:arena_ruleset'), '1.0.0-f6c427b6933bc200208842d84a649a5532d6fa51e4c40de3588774517bfde7c1.json')))
  await prepareClone(other, legacy); await confirmClone(other); capture('other-legacy-draft', 'arena', 2)
  assertClone(2, legacy, '1.0.2')
  await click(other, 24); await previewSave(other); capture('other-legacy-upgraded', 'arena', 2)
  check('legacy_copy_uses_explicit_upgrade_and_keeps_legacy_dependency', editor(2).draft.metadata.schemaVersion === 2 && editor(2).draft.metadata.version === '1.0.3'
    && hasSource(editor(2).draft, legacy))
  for (const release of result.releases) {
    const doc = JSON.parse(readFileSync(join(directory, 'fixtures', `${release.label}.json`)))
    assert.equal(sha(readFileSync(sourcePath(doc))), release.file_sha256)
  }
  check('every_source_and_previous_personal_release_remains_immutable', result.releases.length === 10 && !ownSaved(1).equals(initialPeerSaved))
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

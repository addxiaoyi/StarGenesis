/** Saved arena JSON export, offline author signatures, moderation and public reuse. */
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
import { signDesignArtifact, signingKeyInfo } from './design_exchange.mjs'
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
const names = ['SgExportOwner', 'SgExportPeer', 'SgExportOther', 'SgExportJudge'], owners = names.map(offlinePlayerUuid)
const recordPath = (domain = 'arena', who = 0) => join(data, 'player-state', owners[who], `${domain}.state`)
const recordHash = (domain = 'arena', who = 0) => sha(readFileSync(recordPath(domain, who)))
const result = { phase: 'P7/P10 arena export and signed review', kind: args.kind, lifecycle: 'running', passed: false,
  started_at: new Date().toISOString(), checks: {}, lifecycles: [], owners, checkpoints: {}, views: {},
  script_sha256: sha(readFileSync(fileURLToPath(import.meta.url))), plugin_sha256: sha(readFileSync(pluginJar)),
  server_sha256: sha(readFileSync(serverJar)), scope: 'Three non-operator offline players and one offline operator reviewer on a shared Linux host. '
    + 'Ephemeral in-memory author and reviewer keys; actual console trust, signed imports/approvals and player export/clone commands/menu clicks. '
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
const authorKeys = [0, 2].map(() => generateKeyPairSync('ed25519').privateKey)
const authorInfo = authorKeys.map(signingKeyInfo)
const exports = {}, signedExports = {}, exportDir = join(data, 'design-exports')
result.exports = exports; result.signed_exports = signedExports; result.releases = []
const exportedNames = () => existsSync(exportDir) ? readdirSync(exportDir).sort() : []
const body = doc => Object.fromEntries(Object.entries(doc).filter(([key]) => key !== 'metadata'))
async function exportOpen(bot, label, sharing = '') {
  await open(bot, `arena export export:${label} 2.0.0${sharing ? ' ' + sharing : ''}`, '确认导出已保存设计')
}
async function exportAccept(bot, label, existing = false) {
  const before = bot.messages.length
  await click(bot, 11, existing ? '已有相同文件' : '设计 JSON 已导出')
  await until(() => !bot.currentWindow && bot.messages.slice(before).some(s => s.endsWith('.json')), 'export completed')
  const file = bot.messages.slice(before).find(s => /^[0-9a-f-]+-arena_ruleset-[0-9a-f]{64}\.json$/.test(s))
  assert.ok(file); const raw = readFileSync(join(exportDir, file)), doc = JSON.parse(raw)
  exports[label] = { file, sha256: sha(raw), hash: doc.metadata.hash, author: bot.player.uuid }
  writeFileSync(join(directory, 'exports', `${label}.json`), raw)
  return doc
}
async function approveImported(doc, label) {
  const hash = doc.metadata.hash
  const signed = signArenaReview({ privateKeyPem: reviewerPem, hash, reviewer, decision: 'approve' })
  assert.equal(verifyArenaReview({ ...signed, hash, expectedFingerprint: reviewerKey.keyFingerprint }).valid, true)
  await command(bots[3], `arena approve ${hash} ${signed.signatureBase64}`, '已审核并发布')
  const release = sourcePath(doc)
  assert.ok(readFileSync(release).equals(readFileSync(join(directory, 'exports', `${label}.json`))))
  copyFileSync(release, join(directory, 'fixtures', `${label}.json`))
  copyFileSync(join(data, 'arena-reviews', 'decisions', `${hash}.decision`), join(directory, 'fixtures', `${label}.decision`))
  writeFileSync(join(directory, 'fixtures', `${label}-approval.json`), JSON.stringify({ hash, ...signed }, null, 2))
  result.releases.push({ label, hash, version: doc.metadata.version, submitter: doc.metadata.author, author: doc.metadata.author, file_sha256: sha(readFileSync(release)) })
}
try {
  mkdirSync(data, { recursive: true }); mkdirSync(join(directory, 'checkpoints')); mkdirSync(join(directory, 'fixtures')); mkdirSync(join(directory, 'exports'))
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
  for (const [i, who] of [0, 2].entries()) writeFileSync(join(directory, 'fixtures', `publisher-${who}.json`), JSON.stringify({ author: owners[who], ...authorInfo[i] }, null, 2))
  await startServer(); let owner = bots[0], peer = bots[1], other = bots[2]
  await command(owner, 'arena export export:empty 1.0.0', '请先预览并保存')
  check('missing_saved_rule_rejected_without_export', exportedNames().length === 0)
  for (const bot of bots.slice(0, 3)) { await open(bot, 'arena', '竞技规则集编辑器'); await previewSave(bot) }
  const peerBefore = recordHash('arena', 1)
  const completion = await peer.tabComplete('/genesis arena ex')
  const sharing = await peer.tabComplete('/genesis arena export export:private 2.0.0 ')
  check('export_and_sharing_choices_are_discoverable', completion.some(item => item.match === 'export')
    && ['private', 'cloneable'].every(choice => sharing.some(item => item.match === choice)))
  await consoleCommand(`design reviewers trust ${reviewer} ${reviewerKey.publicKeyBase64}`, 'Trusted arena reviewer')
  await click(owner, 2); await click(owner, 5)
  await command(owner, 'arena spawn red 1 2 0', '竞技出生位草稿已更新')
  await command(owner, 'arena spawn remove blue 2', '竞技出生位草稿已更新')
  await command(owner, 'arena spawn green 1 0 14', '竞技出生位草稿已更新')
  await previewSave(owner)
  assert.equal(JSON.parse(ownSaved(0)).layout.teams.length, 3)
  await command(owner, `arena grant ${owners[2]}`, '规则集草稿已授权')
  const source = await publish(0, 'source')
  await prepareEdit(other, source); await confirmEdit(other); await previewSave(other); capture('collaborator-saved', 'arena', 2)
  const collaborator = recordHash('arena', 2)
  await command(other, 'arena export export:impersonation 2.0.0 cloneable', '只能导出自己创作的设计')
  check('authorized_collaborator_cannot_export_as_original_author', recordHash('arena', 2) === collaborator && exportedNames().length === 0)
  await exportOpen(owner, 'stale', 'cloneable')
  await command(owner, `arena grant ${owners[1]}`, '规则集草稿已授权')
  const stale = recordHash()
  await click(owner, 11, '已保存设计发生变化')
  check('real_saved_change_invalidates_old_confirmation', recordHash() === stale && exportedNames().length === 0)
  const originalSaved = ownSaved(0); capture('owner-saved', 'arena')
  await exportOpen(owner, 'private'); captureView('private-confirmation', owner)
  assert.ok(textAt(owner, 4).includes(JSON.parse(originalSaved).metadata.hash) && textAt(owner, 4).includes(owners[0]) && textAt(owner, 11).includes('私有'))
  await owner.clickWindow(15, 0, 0); await until(() => !owner.currentWindow, 'cancel export')
  check('cancel_preserves_state_and_creates_no_export', recordHash() === stale && exportedNames().length === 0)
  for (const text of ['bad 1.0.0', 'export:bad 1.00.0', 'export:bad 1.0.0 public']) await command(owner, `arena export ${text}`, '无法导出设计')
  await command(owner, 'arena export', 'Usage:')
  check('malformed_export_requests_preserve_state', recordHash() === stale && exportedNames().length === 0)
  await exportOpen(owner, 'private')
  await command(owner, 'arena spawn red 1 3 0', '竞技出生位草稿已更新')
  const pendingOwner = recordHash(); capture('owner-pending', 'arena')
  const privateDoc = await exportAccept(owner, 'private')
  assert.deepEqual(body(privateDoc), body(JSON.parse(originalSaved)))
  check('draft_only_edit_preserves_saved_confirmation_and_exports_saved_body', recordHash() === pendingOwner && ownSaved(0).equals(originalSaved))
  await exportOpen(owner, 'cloneable', 'cloneable'); captureView('cloneable-confirmation', owner)
  const beforeFaults = exportedNames()
  for (const path of [recordPath(), exportDir]) await withMode(path, 0o000, async () => { await click(owner, 11, '导出未完成') })
  check('saved_and_export_read_faults_preserve_confirmation', recordHash() === pendingOwner && JSON.stringify(exportedNames()) === JSON.stringify(beforeFaults))
  await withMode(exportDir, 0o500, async () => {
    const from = owner.messages.length; await click(owner, 11, '导出未完成')
    assert.ok(owner.messages.slice(from).every(line => !line.includes('设计 JSON 已导出')))
  })
  const publicDoc = await exportAccept(owner, 'cloneable')
  check('write_failure_retries_same_confirmation_without_changing_player_state', recordHash() === pendingOwner)
  for (const [doc, shared] of [[privateDoc, false], [publicDoc, true]]) {
    assert.deepEqual(body(doc), body(JSON.parse(originalSaved)))
    assert.deepEqual(doc.metadata.permissions, { publicRead: shared, allowClone: shared, editors: [] })
    for (const key of ['author', 'source', 'schemaVersion', 'dependencies']) assert.deepEqual(doc.metadata[key], JSON.parse(originalSaved).metadata[key])
  }
  check('exports_preserve_map_victory_and_dependencies_but_reset_editor_grants')
  const legacy = JSON.parse(readFileSync(join(data, 'published-designs', sha('genesis:arena_ruleset'), '1.0.0-f6c427b6933bc200208842d84a649a5532d6fa51e4c40de3588774517bfde7c1.json')))
  await prepareClone(other, legacy); await confirmClone(other); await previewSave(other); capture('legacy-saved', 'arena', 2)
  await exportOpen(other, 'legacy', 'cloneable'); const legacyDoc = await exportAccept(other, 'legacy')
  check('legacy_export_keeps_schema_one_and_exact_legacy_source', legacyDoc.metadata.schemaVersion === 1 && !legacyDoc.layout && !legacyDoc.victory
    && hasSource(legacyDoc, legacy) && recordHash('arena', 1) === peerBefore)
  for (const doc of [privateDoc, publicDoc, legacyDoc]) assert.equal(existsSync(sourcePath(doc)), false)
  await command(peer, 'arena clone export:cloneable 2.0.0', '无法复制竞技规则')
  await command(peer, 'arena play export:cloneable 2.0.0', '找不到指定的已发布规则版本')
  check('export_alone_never_publishes_or_allows_clone_and_play', recordHash('arena', 1) === peerBefore)
  const originalFiles = Object.fromEntries(exportedNames().map(file => [file, { sha256: sha(readFileSync(join(exportDir, file))), mtime: statSync(join(exportDir, file)).mtimeMs }]))
  await exportOpen(owner, 'private'); await exportAccept(owner, 'private', true)
  await exportOpen(owner, 'unconfirmed')
  const beforeCrash = [0, 1, 2].map(who => recordHash('arena', who))
  await stopServer(true); await startServer(); owner = bots[0]; peer = bots[1]; other = bots[2]
  check('crash_recovers_saved_draft_and_completed_exports_but_discards_unconfirmed_dialog', beforeCrash.every((hash, i) => recordHash('arena', i) === hash)
    && exportedNames().length === 3 && !owner.currentWindow)
  capture('owner-recovered', 'arena'); capture('legacy-recovered', 'arena', 2)
  for (const [bot, label, acl] of [[owner, 'private', ''], [owner, 'cloneable', 'cloneable'], [other, 'legacy', 'cloneable']]) {
    await exportOpen(bot, label, acl); await exportAccept(bot, label, true)
  }
  check('completed_exports_reuse_exact_bytes_and_mtimes_after_restart', Object.entries(originalFiles).every(([file, meta]) =>
    sha(readFileSync(join(exportDir, file))) === meta.sha256 && statSync(join(exportDir, file)).mtimeMs === meta.mtime))
  for (const [label, meta] of Object.entries(exports)) {
    const i = meta.author === owners[0] ? 0 : 1
    const artifact = signDesignArtifact(readFileSync(join(exportDir, meta.file)), authorKeys[i], meta.author)
    signedExports[label] = sha(artifact)
    writeFileSync(join(directory, 'exports', `${label}.sgdesign`), artifact)
    writeFileSync(join(data, 'design-imports', `${label}.sgdesign`), artifact)
  }
  await consoleCommand('design import cloneable', 'Design signing operation failed:')
  check('untrusted_offline_author_signature_cannot_enter_review_or_publish', !existsSync(sourcePath(publicDoc)))
  for (const [i, who] of [0, 2].entries()) await consoleCommand(`design trust ${owners[who]} ${authorInfo[i].publicKeyBase64}`, 'Trusted Ed25519 publisher')
  for (const label of Object.keys(exports)) {
    await consoleCommand(`design import ${label}`, `规则集已提交审核，SHA-256 ${exports[label].hash}`)
    const doc = JSON.parse(readFileSync(join(directory, 'exports', `${label}.json`)))
    assert.equal(existsSync(sourcePath(doc)), false)
  }
  await command(peer, 'arena play export:cloneable 2.0.0', '找不到指定的已发布规则版本')
  check('trusted_signed_imports_wait_for_moderation_without_publication')
  for (const [doc, label] of [[privateDoc, 'private'], [publicDoc, 'cloneable'], [legacyDoc, 'legacy']]) await approveImported(doc, label)
  check('signed_reviewer_approval_publishes_the_exact_exported_documents')
  await command(peer, 'arena clone export:private 2.0.0', '此发布版本未开放公开读取和复制')
  await command(peer, 'arena play export:private 2.0.0', '此竞技版本不允许加入公开对局')
  check('private_export_stays_unavailable_for_public_clone_and_play', recordHash('arena', 1) === peerBefore)
  await prepareClone(peer, publicDoc); await confirmClone(peer); capture('peer-clone-draft', 'arena', 1)
  assertClone(1, publicDoc, '1.0.1'); await previewSave(peer); capture('peer-clone-saved', 'arena', 1)
  await publish(1, 'peer-copy')
  check('public_export_becomes_private_peer_copy_with_exact_export_dependency_and_separate_review')
  const start = peer.messages.length
  await command(peer, 'arena play export:cloneable 2.0.0', '竞技房间已创建')
  const room = peer.messages.slice(start).join('\n').match(/竞技房间已创建 ([0-9a-f-]{36})/)[1]
  await command(peer, `arena join ${room} red:1`, '已加入竞技房间')
  await command(other, `arena join ${room} blue:1`, '已加入竞技房间')
  await command(peer, `arena stop ${room}`, '竞技房间已停止并删除')
  check('other_players_can_create_and_join_room_from_approved_export')
  await command(peer, 'arena play export:legacy 2.0.0', '创建房间需要 schema 2')
  check('export_does_not_silently_upgrade_legacy_rules_for_play')
  assert.equal(recordHash(), pendingOwner)
  for (const [file, meta] of Object.entries(originalFiles)) assert.equal(sha(readFileSync(join(exportDir, file))), meta.sha256)
  for (const release of result.releases) {
    const doc = JSON.parse(readFileSync(join(directory, 'fixtures', `${release.label}.json`)))
    assert.equal(sha(readFileSync(sourcePath(doc))), release.file_sha256)
  }
  check('owner_state_export_files_and_all_five_releases_stay_immutable', result.releases.length === 5)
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

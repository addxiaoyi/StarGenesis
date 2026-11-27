/** Published arena catalog pages, current visibility, exact actions and read-only storage behavior. */
import assert from 'node:assert/strict'
import { spawn, spawnSync } from 'node:child_process'
import { createHash, generateKeyPairSync } from 'node:crypto'
import { appendFileSync, chmodSync, copyFileSync, cpSync, existsSync, mkdirSync, readFileSync, readdirSync, renameSync, statSync, symlinkSync, unlinkSync, writeFileSync } from 'node:fs'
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
  'fixture-classes': { type: 'string' }, result: { type: 'string' }, eula: { type: 'string' }, 'client-module-directory': { type: 'string', default: '.work/arena-e2e' }
} })
for (const key of ['kind', 'java', 'server-jar', 'plugin-jar', 'runtime-directory', 'directory', 'result', 'eula', 'fixture-classes']) assert.ok(args[key], `Missing --${key}`)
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
const names = ['SgListOwner', 'SgListPeer', 'SgListOther', 'SgListJudge'], owners = names.map(offlinePlayerUuid)
const recordPath = (domain = 'arena', who = 0) => join(data, 'player-state', owners[who], `${domain}.state`)
const recordHash = (domain = 'arena', who = 0) => sha(readFileSync(recordPath(domain, who)))
const result = { phase: 'P7 published arena catalog', kind: args.kind, lifecycle: 'running', passed: false,
  started_at: new Date().toISOString(), checks: {}, lifecycles: [], owners, checkpoints: {}, views: {},
  script_sha256: sha(readFileSync(fileURLToPath(import.meta.url))), plugin_sha256: sha(readFileSync(pluginJar)),
  server_sha256: sha(readFileSync(serverJar)), scope: 'Three non-operator offline players and one offline operator reviewer on a shared Linux host. '
    + 'Ephemeral in-memory reviewer key; actual console trust, signed approval and player draft commands/menu clicks. '
    + '55 baseline releases seeded by an offline Java fixture; four live signed publications. No human or performance acceptance.' }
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
async function stopServer() {
  closing = true
  const errors = await cleanupBenchmarkResources(bots, server, monitor)
  if (server && monitor && !monitor.isClosed()) { server.kill('SIGKILL'); await Promise.race([monitor.completion, sleep(5000)]) }
  assert.deepEqual(errors, []); if (server) assert.equal(server.exitCode, 0)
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
const ownSaved = who => saved('arena', who)
const personalId = who => `genesis:arena/player/${owners[who].replaceAll('-', '')}`
async function withMode(path, mode, action) {
  const original = statSync(path).mode & 0o777
  try { chmodSync(path, mode); await action() } finally { chmodSync(path, original) }
}
async function previewSave(bot) { await click(bot, 19, '规则预览 可保存'); await click(bot, 22, '竞技规则集已保存到玩家数据') }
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
function snapshot() {
  const records = {}
  function walk(path, relative) {
    if (!existsSync(path)) return
    for (const name of readdirSync(path).sort()) {
      const child = join(path, name), key = `${relative}/${name}`, stat = statSync(child)
      if (stat.isDirectory()) walk(child, key)
      else records[key] = { sha256: sha(readFileSync(child)), bytes: stat.size, mtime_ms: stat.mtimeMs }
    }
  }
  for (const name of ['published-designs', 'player-state', 'arena-reviews', 'arena-matches']) walk(join(data, name), name)
  return records
}
function documents() {
  const root = join(data, 'published-designs')
  return readdirSync(root).flatMap(id => readdirSync(join(root, id)).filter(name => name.endsWith('.json'))
    .map(name => JSON.parse(readFileSync(join(root, id, name)))))
}
function versionOrder(left, right) {
  const a = left.split('.').map(Number), b = right.split('.').map(Number)
  return b[0] - a[0] || b[1] - a[1] || b[2] - a[2]
}
function visible(actor) {
  const sorted = documents().sort((a, b) => (a.metadata.id.value < b.metadata.id.value ? -1 : a.metadata.id.value > b.metadata.id.value ? 1 : 0)
    || versionOrder(a.metadata.version, b.metadata.version))
  const latest = new Map()
  for (const doc of sorted) if (!latest.has(doc.metadata.id.value)) latest.set(doc.metadata.id.value, doc)
  return sorted.flatMap(doc => {
    const current = latest.get(doc.metadata.id.value), acl = current.metadata.permissions
    const editor = current.metadata.author === actor || acl.editors.includes(actor)
    return doc.metadata.permissions.publicRead || editor ? [{ doc, latest: current === doc, editable: current === doc && editor }] : []
  })
}
async function query(bot, label, page = 1, bare = false) {
  const before = snapshot(), start = bot.messages.length, componentStart = bot.components.length
  const list = visible(bot.player.uuid), pages = Math.max(1, Math.ceil(list.length / 20)), rows = list.slice((page - 1) * 20, page * 20)
  await command(bot, `arena releases${bare ? '' : ' ' + page}`, `已发布竞技规则集 ${page}/${pages} | 可见版本 ${list.length}`)
  await until(() => bot.messages.slice(start).filter(line => line.includes(' #')).length === rows.length, label)
  const lines = bot.messages.slice(start), actual = lines.filter(line => line.includes(' #'))
  const expected = rows.map(({ doc, latest, editable }) => `${doc.metadata.id.value}@${doc.metadata.version} #${doc.metadata.hash.slice(0, 12)}`
    + ` | ${doc.metadata.permissions.publicRead ? '公开' : '私有'} | ${latest ? '最新' : '历史'}`
    + `${doc.layout ? '' : ' | 需升级地图'}${doc.metadata.permissions.publicRead && doc.layout ? ' [游玩]' : ''}${editable ? ' [编辑]' : ''}${doc.metadata.permissions.publicRead && doc.metadata.permissions.allowClone ? ' [复制]' : ''}`)
  assert.deepEqual(actual, expected)
  const after = snapshot(); assert.deepEqual(after, before)
  const components = bot.components.slice(componentStart)
  if (page > 1) assert.ok(JSON.stringify(components).includes(`/genesis arena releases ${page - 1}`))
  if (page < pages) assert.ok(JSON.stringify(components).includes(`/genesis arena releases ${page + 1}`))
  result.queries[label] = { actor: bot.player.uuid, page, total: list.length, pages, lines, components, before, after }
  writeBenchmarkResult(resultPath, result)
  return { rows, lines, components }
}
async function rejectedQuery(bot, label, suffix, expected) {
  const start = bot.messages.length
  await command(bot, `arena releases ${suffix}`, expected)
  const lines = bot.messages.slice(start)
  assert.ok(lines.every(line => !line.includes(' #') && !line.includes('已发布竞技规则集 ')))
  result.rejected_queries[label] = { actor: bot.player.uuid, suffix, lines }
}
async function allPages(bot, label) {
  const pages = Math.max(1, Math.ceil(visible(bot.player.uuid).length / 20))
  const result = []
  for (let page = 1; page <= pages; page++) result.push(await query(bot, `${label}-${page}`, page))
  return result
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
  result.queries = {}; result.rejected_queries = {}
  const fixture = spawnSync(java, ['-cp', `${resolve(args['fixture-classes'])}:${pluginJar}`, 'dev.stargenesis.paper.ArenaCatalogFixtures', data, owners[0], owners[1]], { encoding: 'utf8', timeout: 20000 })
  result.fixture_process = { pid: fixture.pid, exit_code: fixture.status, signal: fixture.signal, stdout: fixture.stdout, stderr: fixture.stderr }
  assert.equal(fixture.status, 0, fixture.stderr)
  assert.equal(documents().length, 55)
  cpSync(join(data, 'published-designs'), join(directory, 'baseline-published'), { recursive: true })
  await startServer(); let owner = bots[0], peer = bots[1], other = bots[2]
  for (const bot of bots.slice(0, 3)) { await open(bot, 'arena', '竞技规则集编辑器'); await previewSave(bot) }
  for (const [i, label] of ['owner-initial', 'peer-initial', 'other-initial'].entries()) capture(label, 'arena', i)
  await consoleCommand(`design reviewers trust ${reviewer} ${reviewerKey.publicKeyBase64}`, 'Trusted arena reviewer')
  const initial = await allPages(other, 'baseline-other')
  check('complete_three_page_public_catalog_no_duplicates', initial.flatMap(page => page.rows).length === 57)
  await query(other, 'default-page', 1, true)
  check('default_and_explicit_first_page_match', JSON.stringify(result.queries['default-page'].lines) === JSON.stringify(result.queries['baseline-other-1'].lines))
  const third = await query(peer, 'baseline-peer-third', 3)
  const numeric = third.rows.filter(row => row.doc.metadata.id.value === 'catalog:versioned').map(row => row.doc.metadata.version)
  check('numeric_versions_descend_from_12_to_0', JSON.stringify(numeric) === JSON.stringify(Array.from({ length: 13 }, (_, i) => `1.0.${12 - i}`)))
  const legacy = third.lines.find(line => line.startsWith('catalog:legacy@'))
  check('legacy_visible_and_editable_without_play_action', legacy.includes('需升级地图') && legacy.includes('[编辑]') && !legacy.includes('[游玩]'))
  check('exact_play_edit_suggestions_and_page_navigation', JSON.stringify(third.components).includes('/genesis arena edit catalog:arena/040 1.0.0')
    && JSON.stringify(third.components).includes('/genesis arena play catalog:arena/040 1.0.0') && JSON.stringify(third.components).includes('suggest_command')
    && JSON.stringify(third.components).includes('run_command'))
  const peerBefore = recordHash('arena', 1)
  await open(peer, 'arena edit catalog:arena/040 1.0.0', '确认编辑已发布规则')
  await peer.clickWindow(15, 0, 0); await until(() => !peer.currentWindow, 'cancel later page editing')
  check('later_page_edit_opens_exact_confirmation_without_replacing_draft', recordHash('arena', 1) === peerBefore)
  await command(other, 'arena play catalog:arena/040 1.0.0', '竞技房间已创建')
  const room = other.messages.map(line => line.match(/竞技房间已创建\s+([0-9a-f-]{36})/)).filter(Boolean).at(-1)?.[1]
  assert.ok(room)
  await command(other, `arena stop ${room}`, '已停止')
  check('later_page_public_version_creates_real_room')
  const queryBefore = snapshot()
  for (const suffix of ['0', '01', '-1', '1.0', '501', '99999999999999999999'])
    await rejectedQuery(other, `invalid-${suffix}`, suffix, '规则目录页码须为 1..500 的整数')
  await rejectedQuery(other, 'actual-page-bound', '4', '规则目录页码须在 1..3 之间')
  await rejectedQuery(other, 'extra-argument', '1 extra', 'Usage: /genesis arena')
  check('invalid_and_unavailable_pages_return_no_partial_catalog_or_writes', JSON.stringify(queryBefore) === JSON.stringify(snapshot()))
  const completion = await other.tabComplete('/genesis arena releases 50')
  check('bounded_static_page_completion', completion.map(item => item.match).includes('500') && completion.map(item => item.match).every(value => ['50', '500'].includes(value)))
  await command(owner, `arena grant ${owners[1]}`, '规则集草稿已授权')
  const granted = await publish(0, 'private-granted'); capture('owner-granted', 'arena')
  await query(owner, 'private-owner', 3); await query(peer, 'private-peer', 3); await query(other, 'private-other', 3)
  check('private_release_visible_only_to_current_author_and_editor', result.queries['private-owner'].total === 58 && result.queries['private-peer'].total === 58 && result.queries['private-other'].total === 57)
  await open(owner, 'arena', '竞技规则集编辑器'); await click(owner, 2); await previewSave(owner)
  const publicVersion = await publish(0, 'public-granted'); capture('owner-public', 'arena')
  await query(other, 'public-other', 3)
  check('new_public_release_is_discoverable_to_outsider', result.queries['public-other'].total === 58)
  await click(owner, 2); await previewSave(owner)
  await command(owner, `arena revoke ${owners[1]}`, '规则集草稿已撤销')
  const revoked = await publish(0, 'private-revoked'); capture('owner-revoked', 'arena')
  await query(owner, 'revoked-owner', 3); const peerRevoked = await query(peer, 'revoked-peer', 3); await query(other, 'revoked-other', 3)
  check('live_revocation_hides_private_history_and_preserves_public_history', result.queries['revoked-owner'].total === 60
    && result.queries['revoked-peer'].total === 58 && result.queries['revoked-other'].total === 58
    && peerRevoked.lines.filter(line => line.startsWith(personalId(0) + '@')).every(line => line.includes(publicVersion.metadata.version + ' #') && line.includes('历史') && !line.includes('[编辑]')))
  await command(peer, `arena edit ${personalId(0)} ${granted.metadata.version}`, '最新发布版本未授权你编辑')
  check('old_discovery_action_cannot_bypass_current_acl', recordHash('arena', 1) === peerBefore)
  const hidden = join(data, 'published-designs', sha(personalId(0)), `${revoked.metadata.version}-${revoked.metadata.hash}.json`)
  const beforeFaults = snapshot()
  await withMode(hidden, 0o000, async () => { await rejectedQuery(other, 'hidden-record-unreadable', '1', '无法读取竞技规则集发布目录') })
  await withMode(join(data, 'published-designs'), 0o000, async () => { await rejectedQuery(other, 'catalog-unreadable', '1', '无法读取竞技规则集发布目录') })
  const backup = join(directory, 'hidden-identity-backup'), identity = dirname(hidden)
  renameSync(identity, backup); symlinkSync(backup, identity)
  try { await rejectedQuery(other, 'hidden-identity-symlink', '1', '无法读取竞技规则集发布目录') }
  finally { unlinkSync(identity); renameSync(backup, identity) }
  check('storage_faults_fail_before_header_and_preserve_every_record', JSON.stringify(beforeFaults) === JSON.stringify(snapshot()))
  await query(other, 'storage-repaired', 3)
  check('repaired_catalog_retries_without_cached_private_results', JSON.stringify(result.queries['storage-repaired'].lines) === JSON.stringify(result.queries['revoked-other'].lines))
  await command(owner, `arena grant ${owners[1]}`, '规则集草稿已授权')
  await publish(0, 'private-regranted'); capture('owner-regranted', 'arena')
  await query(owner, 'regranted-owner', 4); await query(peer, 'regranted-peer', 4); await query(peer, 'regranted-peer-history', 3)
  await rejectedQuery(other, 'hidden-fourth-page', '4', '规则目录页码须在 1..3 之间')
  check('regrant_reveals_private_history_and_expands_only_authorized_page_bounds', result.queries['regranted-owner'].total === 61 && result.queries['regranted-peer'].total === 61)
  const beforeRestart = snapshot()
  await stopServer(); await startServer(); owner = bots[0]; peer = bots[1]; other = bots[2]
  check('normal_restart_preserves_published_and_player_records', JSON.stringify(beforeRestart) === JSON.stringify(snapshot()))
  await query(peer, 'restarted-peer', 4); await query(other, 'restarted-other', 3)
  check('restart_recomputes_current_visibility', result.queries['restarted-peer'].total === 61 && result.queries['restarted-other'].total === 58)
  for (const [i, label] of ['owner-final', 'peer-final', 'other-final'].entries()) capture(label, 'arena', i)
  cpSync(join(data, 'published-designs'), join(directory, 'final-published'), { recursive: true })
  check('every_catalog_query_preserves_record_bytes_and_mtimes', Object.values(result.queries).every(query => JSON.stringify(query.before) === JSON.stringify(query.after)))
  check('real_settlement_stays_disabled', /allow-real-settlement:\s*false/.test(readFileSync(join(data, 'config.yml'), 'utf8')))
  await stopServer(); check('owned_lifecycles_exit', result.lifecycles.length === 2 && result.lifecycles.every(run => run.exit_code === 0))
  result.passed = Object.values(result.checks).every(Boolean)
} catch (error) { result.error = error.stack ?? String(error); process.exitCode = 1 }
finally {
  try { await stopServer() } catch (error) { result.cleanup_error = String(error); result.passed = false; process.exitCode = 1 }
  result.lifecycle = 'completed'; result.completed_at = new Date().toISOString()
  result.server_log_sha256 = existsSync(serverLog) ? sha(readFileSync(serverLog)) : null
  result.command_log_sha256 = existsSync(commandLog) ? sha(readFileSync(commandLog)) : null
  writeBenchmarkResult(resultPath, result); console.log(JSON.stringify({ passed: result.passed, checks: Object.keys(result.checks).length, error: result.error, cleanup_error: result.cleanup_error, result: resultPath }, null, 2))
}

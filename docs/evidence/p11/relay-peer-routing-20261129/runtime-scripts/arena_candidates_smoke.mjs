/** Pending arena pages and exact read-only candidate inspection on Paper/Folia. */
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
import { signDesignArtifact, signingKeyInfo } from './design_exchange.mjs'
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
const names = ['SgViewOwner', 'SgViewPeer', 'SgViewOther', 'SgViewJudge'], owners = names.map(offlinePlayerUuid)
const recordPath = (domain = 'arena', who = 0) => join(data, 'player-state', owners[who], `${domain}.state`)
const recordHash = (domain = 'arena', who = 0) => sha(readFileSync(recordPath(domain, who)))
const result = { phase: 'P7 pending pages and exact candidate inspection', kind: args.kind, lifecycle: 'running', passed: false,
  started_at: new Date().toISOString(), checks: {}, lifecycles: [], owners, checkpoints: {}, views: {},
  script_sha256: sha(readFileSync(fileURLToPath(import.meta.url))), plugin_sha256: sha(readFileSync(pluginJar)),
  server_sha256: sha(readFileSync(serverJar)), scope: 'Three non-operator offline players and one offline operator reviewer on a shared Linux host. '
    + 'Ephemeral in-memory reviewer key; actual console trust, signed approval and player draft commands/menu clicks. '
    + '43 pending baselines and 64 dependency releases seeded by an offline Java fixture; two actual player submissions, a signed author import and three signed reviewer decisions. No human or performance acceptance.' }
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
  await sleep(160) // Inventory changes are delivered on the next server tick after chat feedback.
}
async function click(bot, slot, expected) {
  await sleep(260) // Respect per-player storage admission.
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
    bots.push(bot); bot.messages = []; bot.components = []; bot.rawChat = []; bot.windows = 0; bot.contents = 0
    monitorBenchmarkBot(bot, name, { events: [] }, () => closing, fail)
    bot.on('messagestr', message => { bot.messages.push(message); appendFileSync(commandLog, `${name} < ${message}\n`) })
    bot.on('message', message => bot.components.push(message.json))
    bot._client.on('raw.system_chat', packet => bot.rawChat.push(Buffer.from(packet)))
    bot.on('windowOpen', () => bot.windows++); bot._client.on('window_items', () => bot.contents++); bot._client.on('set_slot', () => bot.contents++)
    const Item = require('prismarine-item')(bot.registry)
    bot._client.on('window_items', packet => {
      const window = packet.windowId === 0 ? bot.inventory : bot.currentWindow
      if (window?.id === packet.windowId) window.selectedItem = Item.fromNotch(packet.carriedItem)
    })
    bot._client.on('set_cursor_item', packet => { (bot.currentWindow ?? bot.inventory).selectedItem = Item.fromNotch(packet.contents) })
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
  await sleep(300) // Preserve shared command admission limits.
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

const pendingDir = join(data, 'arena-reviews', 'pending'), decisionsDir = join(data, 'arena-reviews', 'decisions')
const pendingPath = hash => join(pendingDir, `${hash}.submission`)
const decisionPath = hash => join(decisionsDir, `${hash}.decision`)
const releasePath = doc => join(data, 'published-designs', sha(doc.metadata.id.value), `${doc.metadata.version}-${doc.metadata.hash}.json`)
function uuid(bytes) {
  const hex = bytes.toString('hex')
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`
}
function submission(hash) {
  const bytes = readFileSync(pendingPath(hash)), payload = bytes.subarray(0, -32)
  assert.equal(sha(payload), bytes.subarray(-32).toString('hex'))
  assert.equal(payload.readInt32BE(0), 0x53475231); assert.equal(payload.readInt32BE(4), 3)
  const submitter = uuid(payload.subarray(8, 24)), size = payload.readUInt16BE(24)
  const fingerprint = payload.subarray(26, 26 + size).toString(), timestamp = Number(payload.readBigInt64BE(26 + size))
  const length = payload.readInt32BE(34 + size), json = payload.subarray(38 + size)
  assert.equal(length, json.length)
  const doc = JSON.parse(json); assert.equal(doc.metadata.hash, hash)
  return { hash, submitter, fingerprint, timestamp, doc }
}
function pending() {
  return readdirSync(pendingDir).filter(name => name.endsWith('.submission')).map(name => submission(name.slice(0, 64)))
    .sort((a, b) => a.timestamp - b.timestamp || (a.hash < b.hash ? -1 : a.hash > b.hash ? 1 : 0))
}
function archivePending(label) { cpSync(pendingDir, join(directory, label), { recursive: true }) }
// Expectations are derived from exact stored documents, independently of the Java formatter.
function detailRows(doc) {
  const m = doc.metadata, acl = m.permissions
  const source = Array.from(m.source).map(c => {
    const n = c.codePointAt(0)
    return c === '\\' ? '\\\\' : /[\p{Cc}\p{Cf}\u2028\u2029]/u.test(c) ? `\\u${n.toString(16).padStart(4, '0')}` : c
  }).join('')
  const rows = [`schema=${m.schemaVersion} | width=${doc.width} | height=${doc.height} | durationSteps=${doc.durationSteps} | unitBudget=${doc.unitBudget}`,
    `source=${source}`, `publicRead=${acl.publicRead} | allowClone=${acl.allowClone} | editors=${acl.editors.length} | dependencies=${m.dependencies.length}`]
  rows.push(...[...acl.editors].sort().map(e => `editor=${e}`), ...m.dependencies.map(d => `dependency=${d.id.value}@${d.version} #${d.hash}`))
  if (!doc.layout) rows.push('layout=none | victory=none | schema-2 upgrade is explicit')
  else {
    const l = doc.layout
    rows.push(`layout | teams=${l.teams.length} | spawns=${l.teams.reduce((n, t) => n + t.spawns.length, 0)} | obstacles=${l.obstacles.length} | objectives=${l.objectives.length}`,
      `victory=${doc.victory.combination}`, ...doc.victory.conditions.map(c => `condition=${c.metric} >= ${c.threshold}`))
    for (const t of l.teams) rows.push(`team=${t.id} | spawns=${t.spawns.length}`, ...t.spawns.map((c, i) => `spawn=${t.id}:${i + 1} x=${c.x} y=${c.y}`))
    for (const kind of ['obstacle', 'objective']) rows.push(...l[`${kind}s`].map((c, i) => `${kind}=${i + 1} x=${c.x} y=${c.y}`))
  }
  return rows
}
async function query(bot, label, suffix, expected, { writableFault = false } = {}) {
  const before = writableFault ? null : snapshot(), start = bot?.messages.length, componentsAt = bot?.components.length, rawAt = bot?.rawChat.length, consoleAt = output.length
  if (bot) await command(bot, suffix, expected)
  else { await consoleCommand(suffix, expected); await sleep(160) }
  const lines = bot ? bot.messages.slice(start) : output.slice(consoleAt).split('\n').filter(l => /^\[\d\d:\d\d:\d\d INFO\]: /.test(l)).map(l => l.replace(/^\[\d\d:\d\d:\d\d INFO\]: /, ''))
  const after = writableFault ? null : snapshot()
  if (before) assert.deepEqual(after, before)
  const components = bot ? bot.components.slice(componentsAt) : []
  result.queries[label] = { actor: bot?.player.uuid ?? 'console', suffix, lines, components, before, after }
  writeBenchmarkResult(resultPath, result)
  return { lines, components, raw: bot ? bot.rawChat.slice(rawAt) : [] }
}
// Minecraft NBT uses Java modified UTF-8; this Mineflayer version treats surrogate pairs as ordinary UTF-8.
// Decode only a plain source component from the captured packet and retain the exact bytes for independent review.
function sourcePacket(packet) {
  let at = 0
  assert.equal(packet[at++], 0x77) // system_chat packet ID for the pinned 1.21.11 protocol
  const text = () => {
    const size = packet.readUInt16BE(at); at += 2; const end = at + size, chars = []
    assert.ok(end <= packet.length)
    while (at < end) {
      const first = packet[at++]
      if (first < 0x80) chars.push(first)
      else if ((first & 0xe0) === 0xc0) {
        const second = packet[at++]; assert.equal(second & 0xc0, 0x80); chars.push(((first & 31) << 6) | (second & 63))
      } else {
        assert.equal(first & 0xf0, 0xe0); const second = packet[at++], third = packet[at++]
        assert.equal(second & 0xc0, 0x80); assert.equal(third & 0xc0, 0x80)
        chars.push(((first & 15) << 12) | ((second & 63) << 6) | (third & 63))
      }
    }
    assert.equal(at, end); return String.fromCharCode(...chars)
  }
  const kind = packet[at++]; let value
  if (kind === 8) value = text()
  else if (kind === 10 && packet[at++] === 8) {
    if (text() !== 'text') return null
    value = text(); if (packet[at++] !== 0) return null
  } else return null
  if (!value.startsWith('source=')) return null
  assert.equal(packet[at++], 0); assert.equal(at, packet.length)
  return { text: value, frame_base64: packet.toString('base64') }
}
async function listQuery(bot, label, page = 1, bare = false) {
  const all = pending(), pages = Math.max(1, Math.ceil(all.length / 20)), expected = all.slice((page - 1) * 20, page * 20)
  const response = await query(bot, label, `arena review${bare ? '' : ' ' + page}`, `待审核竞技规则集 | records=${all.length} | page=${page}/${pages}`)
  const rows = response.lines.filter(l => /^[0-9a-f]{64} \| /.test(l))
  assert.deepEqual(rows, expected.map(s => `${s.hash} | ${s.doc.metadata.id.value}@${s.doc.metadata.version} | author=${s.doc.metadata.author} | submitter=${s.submitter}`
    + (s.fingerprint ? ` | Ed25519=${s.fingerprint}` : ' | unsigned') + ' [详情]'))
  if (bot) for (const s of expected) assert.ok(JSON.stringify(response.components).includes(`/genesis arena candidate ${s.hash}`))
  if (bot && page < pages) assert.ok(JSON.stringify(response.components).includes(`/genesis arena review ${page + 1}`))
  if (bot && page > 1) assert.ok(JSON.stringify(response.components).includes(`/genesis arena review ${page - 1}`))
  result.queries[label].hashes = expected.map(s => s.hash)
  return response
}
async function candidateQuery(bot, label, doc, page = 1, decision = 'NONE') {
  const hash = doc.metadata.hash, s = submission(hash), rows = detailRows(doc), pages = Math.ceil(rows.length / 20)
  const response = await query(bot, label, `arena candidate ${hash} ${page}`, `Arena review candidate | ${hash}`)
  assert.equal(response.lines[0], `Arena review candidate | ${hash} | ${doc.metadata.id.value}@${doc.metadata.version} | rows=${rows.length} | page=${page}/${pages}`)
  const provenance = `author=${doc.metadata.author} | submitter=${s.submitter} | submitted=`
  assert.ok(response.lines[1].startsWith(provenance)); assert.equal(Date.parse(response.lines[1].slice(provenance.length)), s.timestamp)
  assert.equal(response.lines[2], `author-key=${s.fingerprint || 'unsigned-submission'} | decision=${decision}`)
  const expected = rows.slice((page - 1) * 20, page * 20)
  const actual = response.lines.slice(3, 3 + expected.length)
  if (bot && expected.some(row => row.startsWith('source='))) {
    const sources = response.raw.map(sourcePacket).filter(Boolean); assert.equal(sources.length, 1)
    const sourceAt = actual.findIndex(row => row.startsWith('source=')); assert.ok(sourceAt >= 0)
    actual[sourceAt] = sources[0].text; result.queries[label].source_wire = sources[0]
  }
  assert.deepEqual(actual, expected)
  if (bot) {
    if (page < pages) assert.ok(JSON.stringify(response.components).includes(`/genesis arena candidate ${hash} ${page + 1}`))
    if (page > 1) assert.ok(JSON.stringify(response.components).includes(`/genesis arena candidate ${hash} ${page - 1}`))
    // Authored source cannot create a command or extra chat row.
    const source = response.components.find(c => JSON.stringify(c).includes('source='))
    if (source) assert.ok(!JSON.stringify(source).includes('clickEvent') && !JSON.stringify(source).includes('click_event'))
  }
  result.queries[label].detail_rows = expected
  return response
}
async function failureQuery(bot, label, suffix, expected, storageFault = false) {
  const response = await query(bot, label, suffix, expected, { writableFault: storageFault })
  assert.equal(response.lines.length, 1)
  assert.ok(!response.lines[0].startsWith('Arena review candidate |') && !response.lines[0].startsWith('待审核竞技规则集 |'))
  return response
}
function signDecision(doc, outcome, reason = '') {
  const hash = doc.metadata.hash, signed = signArenaReview({ privateKeyPem: reviewerPem, hash, reviewer, decision: outcome, reason })
  assert.equal(verifyArenaReview({ ...signed, hash, reason, expectedFingerprint: reviewerKey.keyFingerprint }).valid, true)
  writeFileSync(join(directory, 'fixtures', `${hash}-signature.json`), JSON.stringify({ hash, reason, ...signed }, null, 2))
  return signed.signatureBase64
}
function captureDecision(doc) {
  copyFileSync(decisionPath(doc.metadata.hash), join(directory, 'fixtures', `${doc.metadata.hash}.decision`))
}
const authorPrivateKey = generateKeyPairSync('ed25519').privateKey
const authorKey = signingKeyInfo(authorPrivateKey)
const readFailure = 'Arena review queue could not be read; no candidate state is available.'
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
  result.queries = {}
  const fixture = spawnSync(java, ['-cp', `${resolve(args['fixture-classes'])}:${pluginJar}`, 'dev.stargenesis.paper.ArenaCandidateFixtures', data, owners[0], owners[1], join(directory, 'fixtures')], { encoding: 'utf8', timeout: 30000 })
  result.fixture_process = { pid: fixture.pid, exit_code: fixture.status, signal: fixture.signal, stdout: fixture.stdout, stderr: fixture.stderr }
  assert.equal(fixture.status, 0, fixture.stderr)
  assert.equal(pending().length, 43); archivePending('baseline-pending')
  cpSync(join(data, 'published-designs'), join(directory, 'baseline-published'), { recursive: true })
  const large = JSON.parse(readFileSync(join(directory, 'fixtures', 'large.json'))), legacy = JSON.parse(readFileSync(join(directory, 'fixtures', 'legacy.json')))
  await startServer(); let owner = bots[0], peer = bots[1], judge = bots[3]
  await open(owner, 'arena', '竞技规则集编辑器'); await previewSave(owner)
  await command(owner, `arena grant ${owners[1]}`, '规则集草稿已授权')
  const own = JSON.parse(ownSaved(0)); capture('owner-submitted', 'arena', 0)
  await command(owner, 'arena publish', '规则集已提交审核')
  await consoleCommand(`design reviewers trust ${reviewer} ${reviewerKey.publicKeyBase64}`, 'Trusted arena reviewer')
  await consoleCommand(`design trust ${owners[0]} ${authorKey.publicKeyBase64}`, 'Trusted Ed25519 publisher')
  mkdirSync(join(data, 'design-imports'), { recursive: true })
  const artifact = signDesignArtifact(readFileSync(join(directory, 'fixtures', 'large.json')), authorPrivateKey, owners[0])
  writeFileSync(join(data, 'design-imports', 'large.sgdesign'), artifact)
  writeFileSync(join(directory, 'fixtures', 'large.sgdesign'), artifact)
  writeFileSync(join(directory, 'fixtures', 'author.json'), JSON.stringify({ author: owners[0], ...authorKey }, null, 2))
  await consoleCommand('design import large', `规则集已提交审核，SHA-256 ${large.metadata.hash}`)
  check('actual_player_and_author_signed_import_stay_pending', pending().length === 45 && !existsSync(releasePath(own)) && !existsSync(releasePath(large)))
  archivePending('queried-pending')
  for (let page = 1; page <= 3; page++) await listQuery(judge, `pending-${page}`, page)
  await listQuery(judge, 'pending-default', 1, true)
  check('all_three_pending_pages_preserve_time_hash_order_and_links', [1, 2, 3].flatMap(page => result.queries[`pending-${page}`].hashes).length === 45)
  const consoleList = await listQuery(null, 'console-pending', 3)
  check('console_and_reviewer_pending_rows_match', JSON.stringify(consoleList.lines) === JSON.stringify(result.queries['pending-3'].lines))
  await failureQuery(owner, 'denied-list', 'arena review', 'permission denied (stargenesis.arena.review)')
  await failureQuery(peer, 'denied-candidate', `arena candidate ${large.metadata.hash}`, 'permission denied (stargenesis.arena.review)')
  const deniedCompletion = await peer.tabComplete('/genesis arena ')
  const enabledCompletion = await judge.tabComplete('/genesis arena can')
  const listPages = await judge.tabComplete('/genesis arena review 2')
  const detailPages = await judge.tabComplete(`/genesis arena candidate ${large.metadata.hash} 4`)
  check('review_permission_hides_commands_and_bounds_completion', deniedCompletion.length > 0 && !deniedCompletion.some(x => x.match === 'candidate' || x.match === 'review') && enabledCompletion.some(x => x.match === 'candidate')
    && listPages.some(x => x.match === '26') && listPages.every(x => ['2', '20', '21', '22', '23', '24', '25', '26'].includes(x.match))
    && detailPages.some(x => x.match === '40') && detailPages.every(x => ['4', '40'].includes(x.match)))
  const full = detailRows(large), pageCount = Math.ceil(full.length / 20)
  assert.equal(full.length, 735); assert.equal(pageCount, 37)
  for (let page = 1; page <= pageCount; page++) await candidateQuery(judge, `large-${page}`, large, page)
  check('all_large_candidate_fields_accessible_without_truncation', full.includes('obstacle=512 x=31 y=31') && full.includes('spawn=team0:16 x=15 y=0')
    && full.filter(r => r.startsWith('editor=')).length === 64 && full.filter(r => r.startsWith('dependency=')).length === 64)
  const consoleCandidate = await candidateQuery(null, 'console-large-last', large, pageCount)
  check('console_and_reviewer_candidate_rows_match', JSON.stringify(consoleCandidate.lines) === JSON.stringify(result.queries[`large-${pageCount}`].lines))
  await candidateQuery(judge, 'legacy', legacy); await candidateQuery(judge, 'player-submission', own)
  check('legacy_and_unsigned_submission_report_exact_format_and_provenance', result.queries.legacy.lines.includes('layout=none | victory=none | schema-2 upgrade is explicit')
    && result.queries['player-submission'].lines.includes('author-key=unsigned-submission | decision=NONE'))
  check('source_markup_controls_are_inert_and_losslessly_escaped', result.queries['large-1'].source_wire.text === "source=<click:run_command:'/op nobody'>来源🌍</click>\\u000a尾页\\u202e")
  for (const [suffix, expected] of [['0', 'positive integer'], ['01', 'positive integer'], ['-1', 'positive integer'], ['27', 'outside the queue limit'], ['4', 'within 1..3'], ['99999999999999', 'positive integer'], ['1 extra', 'Usage:']])
    await failureQuery(judge, `invalid-review-${suffix}`, `arena review ${suffix}`, expected)
  for (const [suffix, expected] of [['0', 'positive integer'], ['41', 'outside the detail limit'], ['38', 'within 1..37'], ['1 extra', 'Usage:']])
    await failureQuery(judge, `invalid-detail-${suffix}`, `arena candidate ${large.metadata.hash} ${suffix}`, expected)
  await failureQuery(judge, 'invalid-hash', `arena candidate ${'A'.repeat(64)}`, 'full lowercase SHA-256')
  await failureQuery(judge, 'missing-hash', `arena candidate ${'f'.repeat(64)}`, 'Unknown arena review candidate.')
  check('invalid_and_unavailable_queries_do_not_leak_partial_results')
  const offpage = pending().at(-1), badPath = pendingPath(offpage.hash), original = readFileSync(badPath), damaged = Buffer.from(original)
  damaged[damaged.length - 1] ^= 1; writeFileSync(badPath, damaged)
  try {
    await failureQuery(judge, 'corrupt-off-page', 'arena review 1', readFailure)
    await candidateQuery(judge, 'unrelated-exact-query', legacy)
  } finally { writeFileSync(badPath, original) }
  check('off_page_corruption_blocks_list_but_not_unrelated_exact_query')
  const beforeModes = snapshot()
  await withMode(pendingPath(legacy.metadata.hash), 0o000, async () => {
    await failureQuery(judge, 'unreadable-record', `arena candidate ${legacy.metadata.hash}`, readFailure, true)
    await failureQuery(owner, 'denied-before-unreadable-storage', `arena candidate ${legacy.metadata.hash}`, 'permission denied', true)
  })
  await withMode(pendingDir, 0o000, async () => { await failureQuery(null, 'unreadable-directory', 'arena review', readFailure, true) })
  assert.deepEqual(snapshot(), beforeModes)
  const backup = join(directory, 'linked-submission'), linked = pendingPath(legacy.metadata.hash)
  renameSync(linked, backup); symlinkSync(backup, linked)
  try { await failureQuery(judge, 'linked-candidate', `arena candidate ${legacy.metadata.hash}`, readFailure) }
  finally { unlinkSync(linked); renameSync(backup, linked) }
  assert.deepEqual(snapshot(), beforeModes)
  await listQuery(judge, 'repaired-list', 3); await candidateQuery(judge, 'repaired-candidate', legacy)
  check('unreadable_and_linked_records_fail_before_output_then_retry')
  const ownSignature = signDecision(own, 'approve')
  await command(judge, `arena approve ${own.metadata.hash} ${ownSignature}`, '已审核并发布'); captureDecision(own)
  await failureQuery(judge, 'approved-removed', `arena candidate ${own.metadata.hash}`, 'Unknown arena review candidate.')
  await query(judge, 'approved-decision', `arena decision ${own.metadata.hash}`, 'publication=PUBLISHED')
  check('signed_approval_removes_candidate_and_preserves_decision', existsSync(releasePath(own)) && !existsSync(pendingPath(own.metadata.hash)))
  await open(peer, `arena edit ${own.metadata.id.value} ${own.metadata.version}`, '确认编辑已发布规则')
  await click(peer, 11, '已发布规则已打开为竞技草稿'); await previewSave(peer)
  const collaborative = JSON.parse(ownSaved(1)); capture('collaborator-submitted', 'arena', 1)
  await command(peer, 'arena publish', '规则集已提交审核'); archivePending('collaborative-pending')
  await candidateQuery(judge, 'collaborator-candidate', collaborative)
  check('live_collaborator_submission_preserves_distinct_author_and_submitter', submission(collaborative.metadata.hash).submitter === owners[1] && collaborative.metadata.author === owners[0])
  const reason = 'Runtime review rejected', rejected = signDecision(collaborative, 'reject', reason)
  await command(judge, `arena reject ${collaborative.metadata.hash} ${rejected} ${reason}`, '已拒绝该规则集'); captureDecision(collaborative)
  await failureQuery(null, 'rejected-removed', `arena candidate ${collaborative.metadata.hash}`, 'Unknown arena review candidate.')
  await query(judge, 'rejected-decision', `arena decision ${collaborative.metadata.hash}`, 'publication=NOT_PUBLISHED')
  check('signed_rejection_removes_candidate_without_publishing', !existsSync(releasePath(collaborative)))
  const largeSignature = signDecision(large, 'approve')
  await withMode(join(data, 'published-designs'), 0o555, async () => {
    await command(judge, `arena approve ${large.metadata.hash} ${largeSignature}`, '竞技规则集审核未通过：')
  })
  assert.ok(existsSync(decisionPath(large.metadata.hash)) && existsSync(pendingPath(large.metadata.hash)) && !existsSync(releasePath(large)))
  captureDecision(large); archivePending('awaiting-pending')
  await candidateQuery(judge, 'awaiting-approval', large, 37, 'APPROVE')
  await query(null, 'awaiting-decision', `arena decision ${large.metadata.hash}`, 'publication=APPROVED_AWAITING_PUBLICATION')
  check('durable_approval_is_explicit_and_query_does_not_recover')
  const decisionBytes = readFileSync(decisionPath(large.metadata.hash)), brokenDecision = Buffer.from(decisionBytes)
  brokenDecision[brokenDecision.length - 1] ^= 1; writeFileSync(decisionPath(large.metadata.hash), brokenDecision)
  try { await failureQuery(judge, 'corrupt-decision', `arena candidate ${large.metadata.hash}`, readFailure) }
  finally { writeFileSync(decisionPath(large.metadata.hash), decisionBytes) }
  check('corrupt_existing_decision_hides_candidate_before_any_partial_output')
  const beforeRestart = snapshot()
  await stopServer(); await startServer(); owner = bots[0]; peer = bots[1]; judge = bots[3]
  assert.deepEqual(snapshot(), beforeRestart)
  await candidateQuery(judge, 'restarted-awaiting', large, 37, 'APPROVE'); await listQuery(null, 'restarted-list', 3)
  check('normal_restart_preserves_pending_views_and_does_not_recover_approval', !existsSync(releasePath(large)))
  await consoleCommand(`arena recover ${large.metadata.hash} ${reviewer} ${largeSignature}`, 'Recovered approved arena release')
  assert.ok(readFileSync(releasePath(large)).equals(readFileSync(join(directory, 'fixtures', 'large.json'))))
  await failureQuery(judge, 'recovered-removed', `arena candidate ${large.metadata.hash}`, 'Unknown arena review candidate.')
  await query(judge, 'recovered-decision', `arena decision ${large.metadata.hash}`, 'publication=PUBLISHED'); await listQuery(judge, 'final-list', 3)
  check('explicit_signed_recovery_removes_candidate_and_keeps_exact_import')
  archivePending('final-pending'); cpSync(decisionsDir, join(directory, 'final-decisions'), { recursive: true })
  cpSync(join(data, 'published-designs'), join(directory, 'final-published'), { recursive: true })
  check('all_successful_queries_preserve_record_bytes_and_mtimes', Object.values(result.queries).every(q => q.before === null || JSON.stringify(q.before) === JSON.stringify(q.after)))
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

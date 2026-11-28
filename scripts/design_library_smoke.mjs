/** Player discovery of currently trusted, readable signed designs on real Paper/Folia. */
import assert from 'node:assert/strict'
import { spawn, spawnSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { appendFileSync, chmodSync, copyFileSync, cpSync, existsSync, mkdirSync, readFileSync, readdirSync, renameSync, statSync, symlinkSync, unlinkSync, writeFileSync } from 'node:fs'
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
  result: { type: 'string' }, 'fixture-classes': { type: 'string' }, eula: { type: 'string' }, 'client-module-directory': { type: 'string', default: '.work/arena-e2e' }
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
const names = ['SgLibraryOwner', 'SgLibraryPeer', 'SgLibraryOther'], owners = names.map(offlinePlayerUuid)
const recordPath = (domain = 'program', who = 0) => join(data, 'player-state', owners[who], `${domain}.state`)
const recordHash = (domain = 'program', who = 0) => sha(readFileSync(recordPath(domain, who)))
const result = { phase: 'P2/P3/P10 player signed design library', kind: args.kind, lifecycle: 'running', passed: false,
  started_at: new Date().toISOString(), checks: {}, lifecycles: [], owners, checkpoints: {}, views: {},
  script_sha256: sha(readFileSync(fileURLToPath(import.meta.url))), plugin_sha256: sha(readFileSync(pluginJar)),
  server_sha256: sha(readFileSync(serverJar)), queries: {}, scope: 'Three non-operator offline clients on a shared Linux host. Offline Java fixture signs 104 designs; real console imports and player library/clone menus, normal restart. No human, physical power-loss or performance acceptance.' }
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
    bot._client.on('set_cursor_item', packet => { (bot.currentWindow ?? bot.inventory).selectedItem = Item.fromNotch(packet.contents) })
    await waitForBenchmarkBot(bot, name)
    assert.equal(bot.player.uuid, offlinePlayerUuid(name))
  }
  // Join initializes protocol state asynchronously; finish that unrelated write before read-only snapshots.
  await until(() => owners.every((_, who) => {
    const path = recordPath('protocol-chips', who)
    return existsSync(path) && readFileSync(path).includes(Buffer.from('protocol-chips-v1'))
  }), 'all join checkpoints committed')
}
async function stopServer(kill = false) {
  closing = true
  if (kill && monitor && !monitor.isClosed()) {
    check('clients_online_at_crash', bots.length === 3 && bots.every(b => !b._client.ended))
    server.kill('SIGKILL'); await Promise.race([monitor.completion, sleep(10000)])
    assert.ok(monitor.isClosed()); assert.equal(server.signalCode, 'SIGKILL')
  }
  const errors = await cleanupBenchmarkResources(bots, server, monitor)
  if (server && monitor && !monitor.isClosed()) { server.kill('SIGKILL'); await Promise.race([monitor.completion, sleep(5000)]) }
  assert.deepEqual(errors, []); if (server && !kill) assert.equal(server.exitCode, 0)
  bots = []; server = null; monitor = null
}
const fixtures = [], allowed = new Set(), publishersPath = join(directory, 'fixtures', 'publishers.json')
let publishers
const archivePath = fixture => join(data, 'design-library', `${fixture.hash}.sgdesign`)
function snapshot() {
  const result = {}
  function walk(path) {
    if (!existsSync(path)) return
    for (const item of readdirSync(path, { withFileTypes: true }).sort((a, b) => a.name < b.name ? -1 : 1)) {
      const child = join(path, item.name)
      if (item.isDirectory()) walk(child)
      else if (item.isFile()) result[child.slice(data.length + 1)] = { sha256: sha(readFileSync(child)), mtime_ns: statSync(child, { bigint: true }).mtimeNs.toString() }
      else throw new Error(`Unexpected entry in snapshot: ${child}`)
    }
  }
  for (const name of ['design-library', 'design-trust', 'player-state']) walk(join(data, name))
  return result
}
async function consoleCommand(command, expected) {
  await sleep(300) // Preserve shared command admission limits.
  const before = output.length; appendFileSync(commandLog, `console > ${command}\n`)
  server.stdin.write(`genesis ${command}\n`)
  await until(() => output.slice(before).includes(expected), command)
}
async function pin(author, key = publishers.publicKeyBase64) {
  await consoleCommand(`design trust ${author} ${key}`, 'Trusted Ed25519 publisher')
  if (key === publishers.publicKeyBase64) allowed.add(author); else allowed.delete(author)
}
async function revoke(author) {
  await consoleCommand(`design revoke ${author}`, 'Revoked design signing trust')
  allowed.delete(author)
}
function expected(bot, domain) {
  return fixtures.filter(f => {
    const m = f.document.metadata, p = m.permissions
    return f.document.kind.toLowerCase() === domain && allowed.has(m.author)
      && (p.publicRead || m.author === bot.player.uuid || p.editors.includes(bot.player.uuid))
  }).sort((a, b) => {
    const m = a.document.metadata, n = b.document.metadata
    const cmp = (a, b) => a < b ? -1 : a > b ? 1 : 0
    if (m.id.value !== n.id.value) return cmp(m.id.value, n.id.value)
    const x = m.version.split('.').map(Number), y = n.version.split('.').map(Number)
    for (let i = 0; i < 3; i++) if (x[i] !== y[i]) return y[i] - x[i]
    return cmp(m.author, n.author) || cmp(a.hash, b.hash)
  })
}
async function query(bot, suffix, marker, label, snapshots = true) {
  const before = snapshots ? snapshot() : null, at = bot.messages.length, componentsAt = bot.components.length
  await command(bot, suffix, marker); await sleep(180)
  const after = snapshots ? snapshot() : null
  if (snapshots) assert.deepEqual(after, before, `read-only ${label}`)
  const response = { actor: bot.player.uuid, suffix, lines: bot.messages.slice(at), components: bot.components.slice(componentsAt), before, after }
  result.queries[label] = response; return response
}
async function library(bot, domain, page, label, bare = false) {
  const all = expected(bot, domain), pages = Math.max(1, Math.ceil(all.length / 20)), rows = all.slice((page - 1) * 20, page * 20)
  const marker = `${domain === 'blueprint' ? '蓝图' : '行为图'}设计目录 ${page}/${pages} | 可见设计 ${all.length}`
  const response = await query(bot, `${domain} library${bare ? '' : ' ' + page}`, marker, label)
  assert.equal(response.lines[0], marker)
  const entries = response.lines.filter(line => line.includes(' | artifact='))
  assert.deepEqual(entries.map(line => /artifact=([0-9a-f]{64})/.exec(line)[1]), rows.map(f => f.hash))
  for (const fixture of rows) {
    const m = fixture.document.metadata, p = m.permissions
    const line = entries.find(line => line.includes(fixture.hash))
    assert.equal(line, `${m.id.value}@${m.version} | author=${m.author} | artifact=${fixture.hash} | ${p.publicRead ? '公开' : '私有'} | ${p.allowClone ? '允许复制 [复制到草稿]' : '只读'}`)
    const row = response.components.find(c => JSON.stringify(c).includes(fixture.hash))
    assert.ok(JSON.stringify(row).includes(m.hash))
    assert.equal(JSON.stringify(row).includes(`/genesis ${domain} clone ${fixture.hash}`), p.allowClone)
  }
  if (page > 1) assert.ok(JSON.stringify(response.components).includes(`/genesis ${domain} library ${page - 1}`))
  if (page < pages) assert.ok(JSON.stringify(response.components).includes(`/genesis ${domain} library ${page + 1}`))
  return response
}
async function deniedQuery(bot, suffix, marker, label, snapshots = true) {
  const response = await query(bot, suffix, marker, label, snapshots)
  assert.equal(response.lines.length, 1); assert.ok(!response.lines[0].includes(' | artifact='))
}
async function withMode(path, mode, action) {
  const original = statSync(path).mode & 0o777
  try { chmodSync(path, mode); await action() } finally { chmodSync(path, original) }
}
async function fault(label, path, mode) {
  const before = snapshot()
  await withMode(path, mode, () => deniedQuery(bots[2], 'program library', '设计目录暂不可用', label, false))
  assert.deepEqual(snapshot(), before); await library(bots[2], 'program', 3, `${label}-repaired`)
  check(label)
}
function saved(domain, who) {
  const bytes = readFileSync(recordPath(domain, who)), payload = bytes.subarray(0, -32)
  assert.equal(sha(payload), bytes.subarray(-32).toString('hex'))
  let offset = 24
  const utf = () => { const n = payload.readUInt16BE(offset); offset += 2; const s = payload.subarray(offset, offset + n).toString(); offset += n; return s }
  assert.equal(utf(), domain); const count = payload.readInt32BE(offset); offset += 4
  for (let i = 0; i < count; i++) {
    const key = utf(), length = payload.readInt32BE(offset); offset += 4
    const value = payload.subarray(offset, offset + length); offset += length
    if (key === `${domain}-saved-v1`) return JSON.parse(value)
  }
  throw new Error(`No saved ${domain}`)
}
async function accept(bot, domain) {
  await click(bot, 11, '设计已复制为个人草稿')
  await until(() => JSON.stringify(bot.currentWindow?.title).includes(domain === 'blueprint' ? '星舰蓝图编辑器' : '有限行为图编辑器'), 'cloned editor')
  if (domain === 'blueprint') { await click(bot, 52, '蓝图预览 可保存'); await click(bot, 53, '蓝图已验证并保存') }
  else { await click(bot, 51, '编译成功'); await click(bot, 52, '行为图已编译验证并保存') }
}
try {
  mkdirSync(data, { recursive: true }); mkdirSync(join(directory, 'checkpoints')); mkdirSync(join(directory, 'fixtures'))
  mkdirSync(join(data, 'design-imports'))
  copyFileSync(resolve(args.eula), join(directory, 'eula.txt'))
  for (const name of ['cache', 'libraries', 'versions']) cpSync(join(runtime, name), join(directory, name), { recursive: true })
  mkdirSync(join(directory, 'config')); copyFileSync(join(runtime, 'config', 'paper-global.yml'), join(directory, 'config', 'paper-global.yml'))
  copyFileSync(pluginJar, join(directory, 'plugins', 'StarGenesis.jar'))
  writeFileSync(join(data, 'config.yml'), 'config-version: 1\nintegrations:\n  allow-real-settlement: false\n')
  writeFileSync(join(directory, 'ops.json'), '[]\n')
  const socket = net.createServer(); await new Promise(r => socket.listen(0, '127.0.0.1', r)); port = socket.address().port; await new Promise(r => socket.close(r))
  writeFileSync(join(directory, 'server.properties'), ['server-ip=127.0.0.1', `server-port=${port}`, 'online-mode=false', 'enable-rcon=false', 'view-distance=2', 'simulation-distance=2', 'spawn-protection=0', 'max-players=4', 'level-type=minecraft:flat', 'generate-structures=false', 'generator-settings={"layers":[{"block":"minecraft:bedrock","height":1}],"biome":"minecraft:plains"}', ''].join('\n'))
  if (args.kind === 'folia') writeFileSync(join(directory, 'config', 'folia-global.yml'), '_version: 1\nthreaded-regions:\n  threads: 2\n')
  const generated = spawnSync(java, ['-XX:ActiveProcessorCount=2', '-cp', `${resolve(args['fixture-classes'])}:${pluginJar}`, 'DesignLibraryFixtures', join(directory, 'fixtures'), owners[0], owners[1]], { encoding: 'utf8', timeout: 30000 })
  result.fixture_process = { pid: generated.pid, exit_code: generated.status, signal: generated.signal }
  writeFileSync(join(directory, 'fixtures.log'), generated.stdout + generated.stderr); assert.equal(generated.status, 0, generated.stderr)
  publishers = JSON.parse(readFileSync(publishersPath))
  for (const name of readdirSync(join(directory, 'fixtures')).filter(n => n.endsWith('.sgdesign')).sort()) {
    const key = name.slice(0, -9), bytes = readFileSync(join(directory, 'fixtures', name)), document = JSON.parse(readFileSync(join(directory, 'fixtures', `${key}.json`)))
    fixtures.push({ name: key, hash: sha(bytes), document }); copyFileSync(join(directory, 'fixtures', name), join(data, 'design-imports', name))
  }
  result.fixtures = fixtures.map(f => ({ name: f.name, artifact_hash: f.hash, content_hash: f.document.metadata.hash }))
  await startServer()
  await library(bots[2], 'blueprint', 1, 'empty-blueprints', true); await library(bots[2], 'program', 1, 'empty-programs', true)
  check('empty_queries_do_not_initialize_archive_or_player_drafts', !existsSync(join(data, 'design-library')) && !existsSync(recordPath('program', 2)) && !existsSync(recordPath('blueprint', 2)))
  for (const author of new Set(fixtures.map(f => f.document.metadata.author))) await pin(author)
  for (const fixture of fixtures) await consoleCommand(`design import ${fixture.name}`, `artifact-sha256=${fixture.hash}`)
  await revoke(publishers.revoked); await pin(publishers.rotated, publishers.rotatedKeyBase64)
  for (const bot of bots) for (const domain of ['blueprint', 'program']) for (let page = 1; page <= 3; page++)
    await library(bot, domain, page, `${bot.username}-${domain}-${page}`, page === 1)
  check('all_pages_filter_acl_current_trust_and_kind_with_exact_sorted_rows', fixtures.length === 104)
  check('public_read_only_and_distinct_same_id_authors_are_visible_without_unsafe_clone_links')
  const completion = await bots[2].tabComplete('/genesis blueprint '), pageCompletion = await bots[2].tabComplete('/genesis program library ')
  result.completions = { completion, pageCompletion }
  assert.deepEqual(pageCompletion.map(x => x.match).sort(), Array.from({ length: 13 }, (_, i) => String(i + 1)).sort())
  check('static_completion_exposes_command_and_bounded_pages_without_artifact_lookup', completion.some(x => x.match === 'library'))
  for (const page of ['0', '01', '14', '2147483648']) await deniedQuery(bots[2], `program library ${page}`, '设计目录页码须为 1..13', `invalid-${page}`)
  await deniedQuery(bots[2], 'blueprint library 4', '设计目录页码须在 1..3', 'out-of-visible-range')
  await deniedQuery(bots[2], 'program library 1 extra', 'Usage:', 'extra-arguments')
  await deniedQuery(bots[2], 'design imports', 'permission denied', 'admin-archive-stays-protected')
  check('invalid_pages_and_admin_permission_emit_no_catalog_rows')
  await withMode(join(data, 'design-library'), 0o500, () => library(bots[2], 'blueprint', 3, 'read-only-archive'))
  check('catalog_works_without_write_permission')
  await fault('archive-directory-read-denied', join(data, 'design-library'), 0)
  const hidden = fixtures.find(f => f.name === 'blueprint-author'), bytes = readFileSync(archivePath(hidden))
  await fault('hidden-other-kind-record-read-denied', archivePath(hidden), 0)
  const beforeCorrupt = snapshot()
  try {
    writeFileSync(archivePath(hidden), Buffer.from('corrupt'))
    await deniedQuery(bots[2], 'program library', '设计目录暂不可用', 'corrupt-hidden-artifact', false)
    assert.equal(readFileSync(archivePath(hidden)).toString(), 'corrupt')
  } finally { writeFileSync(archivePath(hidden), bytes) }
  assert.equal(sha(readFileSync(archivePath(hidden))), beforeCorrupt[`design-library/${hidden.hash}.sgdesign`].sha256)
  await library(bots[2], 'program', 3, 'corrupt-artifact-repaired'); check('corrupt_hidden_artifact_rejects_before_output_and_recovers')
  const target = archivePath(hidden), backup = join(directory, 'artifact-backup.sgdesign'), beforeLink = snapshot()
  renameSync(target, backup); symlinkSync(backup, target)
  try { await deniedQuery(bots[2], 'program library', '设计目录暂不可用', 'archive-record-symlink', false); assert.ok(readFileSync(backup).equals(bytes)) }
  finally { unlinkSync(target); renameSync(backup, target) }
  assert.deepEqual(snapshot(), beforeLink); await library(bots[2], 'program', 3, 'record-link-repaired'); check('record_link_is_rejected_without_writing_target')
  const libraryDir = join(data, 'design-library'), movedDir = join(directory, 'library-backup'), beforeDirectoryLink = snapshot()
  renameSync(libraryDir, movedDir); symlinkSync(movedDir, libraryDir)
  try { await deniedQuery(bots[2], 'blueprint library', '设计目录暂不可用', 'archive-directory-symlink', false) }
  finally { unlinkSync(libraryDir); renameSync(movedDir, libraryDir) }
  assert.deepEqual(snapshot(), beforeDirectoryLink); check('archive_directory_link_is_rejected')
  await fault('author-pin-read-denied', join(data, 'design-trust', `${owners[0]}.key`), 0)
  await fault('trust-directory-read-denied', join(data, 'design-trust'), 0)
  const privateProgram = fixtures.find(f => f.name === 'program-editor'), readOnly = fixtures.find(f => f.name === 'blueprint-readonly')
  await deniedQuery(bots[2], `program clone ${privateProgram.hash}`, '此设计未授权你读取并复制', 'hidden-clone-denied')
  await deniedQuery(bots[2], `blueprint clone ${readOnly.hash}`, '此设计未授权你读取并复制', 'read-only-clone-denied')
  check('discovery_does_not_bypass_read_or_clone_permissions')
  const source = fixtures.find(f => f.name === 'program-042')
  await open(bots[2], `program clone ${source.hash}`, '确认复制设计到草稿')
  await revoke(owners[0]); await library(bots[2], 'program', 1, 'owner-revoked')
  const before = recordHash('program', 2); await click(bots[2], 11, '复制未应用'); assert.equal(recordHash('program', 2), before)
  await consoleCommand(`design inspect ${source.hash}`, `artifact-sha256=${source.hash}`)
  check('revocation_hides_entries_and_rejects_pending_clone_but_admin_history_remains')
  await pin(owners[0]); await accept(bots[2], 'program'); capture('other-program-cloned-saved', 'program', 2)
  let clone = saved('program', 2); assert.equal(clone.metadata.author, owners[2]); assert.deepEqual(clone.metadata.dependencies, [{ id: source.document.metadata.id, version: source.document.metadata.version, hash: source.document.metadata.hash }])
  await command(bots[2], 'program run', '行为图 COMPLETED'); capture('other-program-run', 'laboratory', 2)
  check('restored_trust_retries_confirmation_and_runs_exact_private_copy')
  const blueprint = fixtures.find(f => f.name === 'blueprint-editor')
  await open(bots[1], `blueprint clone ${blueprint.hash}`, '确认复制设计到草稿'); await accept(bots[1], 'blueprint')
  capture('editor-blueprint-cloned-saved', 'blueprint', 1); clone = saved('blueprint', 1)
  assert.equal(clone.metadata.author, owners[1]); assert.deepEqual(clone.metadata.permissions, { publicRead: false, allowClone: false, editors: [] })
  await open(bots[1], 'assemble', '蓝图虚拟装配台'); await click(bots[1], 22, '虚拟装配完成'); capture('editor-blueprint-assembled', 'assembly', 1)
  check('authorized_private_blueprint_can_be_discovered_cloned_and_assembled')
  await pin(owners[0], publishers.rotatedKeyBase64); await library(bots[2], 'blueprint', 1, 'owner-rotated')
  check('key_rotation_hides_previously_signed_artifacts')
  await pin(owners[0]); await library(bots[2], 'program', 3, 'owner-restored')
  const beforeRestart = snapshot(); await stopServer(); await startServer(); assert.deepEqual(snapshot(), beforeRestart)
  for (const domain of ['blueprint', 'program']) await library(bots[2], domain, 3, `restart-${domain}`)
  capture('other-program-after-restart', 'program', 2); capture('editor-blueprint-after-restart', 'blueprint', 1)
  check('normal_restart_preserves_archive_trust_player_copies_and_query_results')
  for (const f of fixtures) assert.equal(sha(readFileSync(archivePath(f))), f.hash)
  check('all_104_signed_artifacts_remain_byte_identical')
  check('real_settlement_stays_disabled', /allow-real-settlement:\s*false/.test(readFileSync(join(data, 'config.yml'), 'utf8')))
  await stopServer(); check('owned_servers_exit_cleanly', result.lifecycles.length === 2 && result.lifecycles.every(x => x.exit_code === 0))
  result.passed = Object.values(result.checks).every(Boolean)
} catch (error) { result.error = error.stack ?? String(error); process.exitCode = 1 }
finally {
  try { await stopServer() } catch (error) { result.cleanup_error = String(error); result.passed = false; process.exitCode = 1 }
  result.lifecycle = 'completed'; result.completed_at = new Date().toISOString()
  result.server_log_sha256 = existsSync(serverLog) ? sha(readFileSync(serverLog)) : null
  result.command_log_sha256 = existsSync(commandLog) ? sha(readFileSync(commandLog)) : null
  writeBenchmarkResult(resultPath, result); console.log(JSON.stringify({ passed: result.passed, checks: Object.keys(result.checks).length, error: result.error, cleanup_error: result.cleanup_error, result: resultPath }, null, 2))
}

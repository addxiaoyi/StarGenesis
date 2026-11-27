/** Player saved-design export, offline signing and trusted cloning through real player menus and owned-process recovery. */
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
import { main as designTool, signDesignArtifact, signingKeyInfo } from './design_exchange.mjs'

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
const names = ['SgExportOwner', 'SgExportPeer'], owners = names.map(offlinePlayerUuid)
const recordPath = (domain = 'laboratory', who = 0) => join(data, 'player-state', owners[who], `${domain}.state`)
const recordHash = (domain = 'laboratory', who = 0) => sha(readFileSync(recordPath(domain, who)))
const result = { phase: 'P2/P3/P10 saved design export and offline author signing', kind: args.kind, lifecycle: 'running', passed: false,
  started_at: new Date().toISOString(), checks: {}, lifecycles: [], owners, checkpoints: {}, views: {},
  script_sha256: sha(readFileSync(fileURLToPath(import.meta.url))), plugin_sha256: sha(readFileSync(pluginJar)),
  server_sha256: sha(readFileSync(serverJar)), scope: 'Two non-operator offline clients on a shared Linux host. '
    + 'Ephemeral in-memory test publisher; actual console trust/import and player confirmation/editor clicks. '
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
  const before = bot.messages.length; bot.chat(`/genesis ${command}`)
  await until(() => bot.messages.slice(before).some(text => text.includes(expected)), command)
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
    bots.push(bot); bot.messages = []; bot.windows = 0; bot.contents = 0
    monitorBenchmarkBot(bot, name, { events: [] }, () => closing, fail)
    bot.on('messagestr', message => { bot.messages.push(message); appendFileSync(commandLog, `${name} < ${message}\n`) })
    bot.on('windowOpen', () => bot.windows++); bot._client.on('window_items', () => bot.contents++); bot._client.on('set_slot', () => bot.contents++)
    await waitForBenchmarkBot(bot, name)
    assert.equal(bot.player.uuid, offlinePlayerUuid(name))
  }
}
async function stopServer(kill = false) {
  closing = true
  if (kill && monitor && !monitor.isClosed()) {
    check('clients_online_at_export_crash', bots.length === 2 && bots.every(b => !b._client.ended))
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
const saved = (domain, who = 0) => fields(domain, who).get(`${domain}-saved-v1`)
async function consoleCommand(command, expected) {
  const before = output.length; appendFileSync(commandLog, `console > ${command}\n`)
  server.stdin.write(`genesis ${command}\n`)
  await until(() => output.slice(before).includes(expected), command)
}
const author = '00000000-0000-0000-0000-000000000001'
const signingKey = generateKeyPairSync('ed25519').privateKey, ownerKey = generateKeyPairSync('ed25519').privateKey
const publicInfo = signingKeyInfo(signingKey), ownerPublic = signingKeyInfo(ownerKey)
const fixtures = {}, exports = {}, signedExports = {}
const exportDir = join(data, 'design-exports')
const exportedNames = () => existsSync(exportDir) ? readdirSync(exportDir).sort() : []
const title = domain => domain === 'program' ? '有限行为图编辑器' : '星舰蓝图编辑器'
async function previewSave(bot, d) {
  await click(bot, d === 'program' ? 51 : 52, d === 'program' ? '编译成功' : '蓝图预览')
  await click(bot, d === 'program' ? 52 : 53, d === 'program' ? '行为图已编译验证并保存' : '蓝图已验证并保存')
}
function fixture(d) {
  const doc = JSON.parse(readFileSync(`stargenesis-design/src/main/resources/examples/${d}.json`))
  doc.metadata.hash = ''; doc.metadata.id.value = `export:source-${d}`
  if (d === 'blueprint') {
    doc.components.push({ id: 'frame', type: 'genesis:frame', x: 1, y: 0, z: 0, rotation: 0 })
    doc.connections.push({ from: 'core', to: 'frame' })
  } else doc.nodes.push({ id: 'sense_resource', operation: 'SENSE', inputType: 'NONE', outputType: 'RESOURCE', parameters: { field: 'resource_here' } })
  const input = join(directory, 'fixtures', `${d}-input.json`), sealed = join(directory, 'fixtures', `${d}.json`)
  writeFileSync(input, JSON.stringify(doc))
  designTool(['seal', '--java', java, '--validator-jar', pluginJar, '--input', input, '--out', sealed])
  const artifact = signDesignArtifact(readFileSync(sealed), signingKey, author)
  fixtures[d] = sha(artifact)
  writeFileSync(join(directory, 'fixtures', `${d}.sgdesign`), artifact)
  writeFileSync(join(data, 'design-imports', `${d}.sgdesign`), artifact)
}
async function exportOpen(bot, d, sharing = '', suffix = sharing || 'private') {
  await open(bot, `${d} export author:${d}-${suffix} 2.0.0${sharing ? ' ' + sharing : ''}`, '确认导出已保存设计')
}
async function exportAccept(bot, key, existing = false) {
  const before = bot.messages.length
  await click(bot, 11, existing ? '已有相同文件' : '设计 JSON 已导出')
  await until(() => !bot.currentWindow && bot.messages.slice(before).some(s => s.endsWith('.json')), 'export completed')
  const file = bot.messages.slice(before).find(s => /^[0-9a-f-]+-(blueprint|program)-[0-9a-f]{64}\.json$/.test(s))
  assert.ok(file); const raw = readFileSync(join(exportDir, file))
  exports[key] = { file, sha256: sha(raw), hash: JSON.parse(raw).metadata.hash }
  writeFileSync(join(directory, 'exports', `${key}.json`), raw)
}
async function cloneAccept(bot, d, hash) {
  await open(bot, `${d} clone ${hash}`, '确认复制设计到草稿'); await click(bot, 11, '设计已复制为个人草稿')
  await until(() => JSON.stringify(bot.currentWindow?.title).includes(title(d)), 'clone editor'); await sleep(80)
}
// Trusted isolated-file fixture: change only saved JSON bytes inside a checksummed player envelope.
function replaceSaved(domain, bytes) {
  const original = readFileSync(recordPath(domain)), map = fields(domain)
  map.set(`${domain}-saved-v1`, bytes)
  const utf = s => { const b = Buffer.from(s), n = Buffer.alloc(2); n.writeUInt16BE(b.length); return Buffer.concat([n, b]) }
  const integer = i => { const b = Buffer.alloc(4); b.writeInt32BE(i); return b }
  const payload = Buffer.concat([original.subarray(0, 24), utf(domain), integer(map.size()), ...[...map].sort().flatMap(([k, v]) => [utf(k), integer(v.length), v])])
  writeFileSync(recordPath(domain), Buffer.concat([payload, Buffer.from(sha(payload), 'hex')]))
}
try {
  mkdirSync(data, { recursive: true }); mkdirSync(join(directory, 'checkpoints')); mkdirSync(join(directory, 'exports')); writeBenchmarkResult(resultPath, result)
  copyFileSync(resolve(args.eula), join(directory, 'eula.txt'))
  for (const name of ['cache', 'libraries', 'versions']) cpSync(join(runtime, name), join(directory, name), { recursive: true })
  mkdirSync(join(directory, 'config')); copyFileSync(join(runtime, 'config', 'paper-global.yml'), join(directory, 'config', 'paper-global.yml'))
  copyFileSync(pluginJar, join(directory, 'plugins', 'StarGenesis.jar'))
  const socket = net.createServer(); await new Promise(resolvePromise => socket.listen(0, '127.0.0.1', resolvePromise)); port = socket.address().port
  await new Promise(resolvePromise => socket.close(resolvePromise))
  writeFileSync(join(directory, 'server.properties'), ['server-ip=127.0.0.1', `server-port=${port}`, 'online-mode=false', 'enable-rcon=false',
    'view-distance=2', 'simulation-distance=2', 'spawn-protection=0', 'max-players=4', 'level-type=minecraft:flat', 'generate-structures=false',
    'generator-settings={"layers":[{"block":"minecraft:bedrock","height":1}],"biome":"minecraft:plains"}', ''].join('\n'))
  if (args.kind === 'folia') writeFileSync(join(directory, 'config', 'folia-global.yml'), '_version: 1\nthreaded-regions:\n  threads: 2\n')
  mkdirSync(join(directory, 'fixtures')); mkdirSync(join(data, 'design-imports'))
  writeFileSync(join(directory, 'fixtures', 'publisher.json'), JSON.stringify({ author, ...publicInfo }, null, 2))
  writeFileSync(join(directory, 'fixtures', 'owner-publisher.json'), JSON.stringify({ author: owners[0], ...ownerPublic }, null, 2))
  fixture('blueprint'); fixture('program'); result.fixtures = fixtures; result.exports = exports; result.signed_exports = signedExports
  await startServer(); let owner = bots[0]
  for (const d of ['blueprint', 'program']) await command(owner, `${d} export author:empty 1.0.0`, '请先预览并保存')
  check('missing_saved_design_refused_without_export', exportedNames().length === 0)
  for (const bot of bots) {
    for (const d of ['blueprint', 'program']) { await open(bot, d, title(d)); await previewSave(bot, d) }
    await open(bot, 'lab', '创世实验室')
  }
  const peerBefore = Object.fromEntries(['blueprint', 'program', 'laboratory'].map(d => [d, recordHash(d, 1)]))
  await consoleCommand(`design trust ${author} ${publicInfo.publicKeyBase64}`, 'Trusted Ed25519 publisher')
  for (const d of ['blueprint', 'program']) {
    await consoleCommand(`design import ${d}`, `artifact-sha256=${fixtures[d]}`)
    await cloneAccept(owner, d, fixtures[d]); await previewSave(owner, d); capture(`saved-${d}`, d)
  }
  await open(owner, 'assemble', '蓝图虚拟装配台'); await click(owner, 22, '已装配 1/2'); await click(owner, 22, '虚拟装配完成')
  const labHash = recordHash(), assemblyHash = recordHash('assembly')
  const originalSaved = Object.fromEntries(['blueprint', 'program'].map(d => [d, saved(d)]))
  const originalState = Object.fromEntries(['blueprint', 'program'].map(d => [d, recordHash(d)]))
  capture('owner-initial-laboratory', 'laboratory'); capture('owner-initial-assembly', 'assembly')
  for (const d of ['blueprint', 'program']) {
    await exportOpen(owner, d); captureView(`${d}-private-confirmation`, owner)
    assert.ok(textAt(owner, 11).includes('私有'))
    await owner.clickWindow(15, 0, 0); await until(() => !owner.currentWindow, 'cancel export')
    check(`${d}_cancel_preserves_all_records`, recordHash(d) === originalState[d] && exportedNames().length === 0)
  }
  for (const args of ['bad 1.0.0', 'author:bad 1.0', 'author:bad 1.0.0 public']) {
    await command(owner, `program export ${args}`, '无法导出设计'); assert.equal(recordHash('program'), originalState.program)
  }
  await command(owner, 'program export', 'Usage:'); check('invalid_requests_do_not_create_exports', exportedNames().length === 0)
  await exportOpen(owner, 'program')
  await command(owner, 'program params sense_resource field=inventory', '行为图草稿已更新')
  const pendingProgram = recordHash('program'); capture('pending-program', 'program')
  await exportAccept(owner, 'program-private')
  check('draft_edit_does_not_invalidate_saved_only_confirmation', recordHash('program') === pendingProgram && saved('program').equals(originalSaved.program))
  await open(owner, 'blueprint', title('blueprint')); await click(owner, 24)
  const pendingBlueprint = recordHash('blueprint'); assert.notEqual(pendingBlueprint, originalState.blueprint); capture('pending-blueprint', 'blueprint')
  await exportOpen(owner, 'blueprint'); await exportAccept(owner, 'blueprint-private')
  check('blueprint_export_preserves_different_unsaved_draft', recordHash('blueprint') === pendingBlueprint && saved('blueprint').equals(originalSaved.blueprint))
  for (const d of ['blueprint', 'program']) {
    const doc = JSON.parse(readFileSync(join(exportDir, exports[`${d}-private`].file)))
    const savedDoc = JSON.parse(originalSaved[d])
    assert.deepEqual(Object.fromEntries(Object.entries(doc).filter(([k]) => k !== 'metadata')), Object.fromEntries(Object.entries(savedDoc).filter(([k]) => k !== 'metadata')))
    assert.deepEqual(doc.metadata.permissions, { publicRead: false, allowClone: false, editors: [] })
    assert.deepEqual(doc.metadata.dependencies, savedDoc.metadata.dependencies)
  }
  check('default_private_exports_contain_saved_bodies_and_exact_provenance')
  await exportOpen(owner, 'program', 'cloneable'); const filesBefore = exportedNames()
  const preserved = readFileSync(recordPath('program'))
  try {
    replaceSaved('program', Buffer.from(originalSaved.program.toString().replace('1.0.0', '1.0.1')))
    capture('stale-fixture-program', 'program')
    const fixtureHash = recordHash('program')
    await click(owner, 11, '已保存设计发生变化'); assert.equal(recordHash('program'), fixtureHash); assert.deepEqual(exportedNames(), filesBefore)
  } finally { writeFileSync(recordPath('program'), preserved) }
  check('changed_saved_bytes_reject_confirmation_without_overwrite')
  for (const path of [dirname(recordPath()), exportDir]) {
    const mode = statSync(path).mode & 0o777; chmodSync(path, 0)
    try { await click(owner, 11, '导出未完成') } finally { chmodSync(path, mode) }
    assert.equal(recordHash('program'), pendingProgram); assert.deepEqual(exportedNames(), filesBefore)
  }
  check('saved_read_and_export_directory_access_faults_preserve_confirmation')
  const mode = statSync(exportDir).mode & 0o777; chmodSync(exportDir, 0o500)
  try { await click(owner, 11, '导出未完成') } finally { chmodSync(exportDir, mode) }
  assert.deepEqual(exportedNames(), filesBefore)
  await exportAccept(owner, 'program-cloneable')
  check('failed_export_write_can_retry_same_confirmation', recordHash('program') === pendingProgram)
  await exportOpen(owner, 'blueprint', 'cloneable'); captureView('blueprint-cloneable-confirmation', owner); await exportAccept(owner, 'blueprint-cloneable')
  check('explicit_cloneable_export_grants_read_and_clone', ['blueprint', 'program'].every(d => {
    const doc = JSON.parse(readFileSync(join(exportDir, exports[`${d}-cloneable`].file)))
    return doc.metadata.permissions.publicRead && doc.metadata.permissions.allowClone
  }))
  const beforeRetry = Object.fromEntries(exportedNames().map(f => [f, { sha256: sha(readFileSync(join(exportDir, f))), mtime: statSync(join(exportDir, f)).mtimeMs }]))
  for (const d of ['blueprint', 'program']) { await exportOpen(owner, d, 'cloneable'); await exportAccept(owner, `${d}-cloneable`, true) }
  check('identical_export_reuses_files_without_replacement', exportedNames().length === 4 && Object.entries(beforeRetry).every(([f, v]) => sha(readFileSync(join(exportDir, f))) === v.sha256 && statSync(join(exportDir, f)).mtimeMs === v.mtime))
  await exportOpen(owner, 'program', 'private', 'unconfirmed')
  await stopServer(true); await startServer(); owner = bots[0]
  check('confirmed_exports_survive_owned_jvm_sigkill', Object.values(exports).every(e => sha(readFileSync(join(exportDir, e.file))) === e.sha256))
  check('unconfirmed_export_creates_nothing_after_restart', exportedNames().length === 4 && !owner.currentWindow)
  check('export_and_restart_preserve_owner_designs_lab_and_assembly', recordHash('program') === pendingProgram && recordHash('blueprint') === pendingBlueprint && recordHash() === labHash && recordHash('assembly') === assemblyHash)
  capture('recovered-program', 'program'); capture('recovered-blueprint', 'blueprint')
  check('peer_records_unchanged_before_explicit_clone', Object.entries(peerBefore).every(([d, h]) => recordHash(d, 1) === h))
  await consoleCommand(`design trust ${owners[0]} ${ownerPublic.publicKeyBase64}`, 'Trusted Ed25519 publisher')
  for (const [name, e] of Object.entries(exports)) {
    const artifact = signDesignArtifact(readFileSync(join(exportDir, e.file)), ownerKey, owners[0])
    signedExports[name] = sha(artifact)
    writeFileSync(join(directory, 'exports', `${name}.sgdesign`), artifact)
    writeFileSync(join(data, 'design-imports', `${name}.sgdesign`), artifact)
    await consoleCommand(`design import ${name}`, `artifact-sha256=${signedExports[name]}`)
  }
  check('offline_author_signs_export_bytes_and_console_imports_all_four')
  for (const d of ['blueprint', 'program']) {
    await command(bots[1], `${d} clone ${signedExports[`${d}-private`]}`, '无法复制设计')
    assert.equal(recordHash(d, 1), peerBefore[d])
  }
  check('private_export_denies_peer_cloning')
  for (const d of ['blueprint', 'program']) {
    capture(`peer-initial-${d}`, d, 1)
    await cloneAccept(bots[1], d, signedExports[`${d}-cloneable`]); capture(`peer-cloned-${d}`, d, 1)
    await previewSave(bots[1], d); capture(`peer-saved-${d}`, d, 1)
    const doc = JSON.parse(saved(d, 1)), source = JSON.parse(readFileSync(join(exportDir, exports[`${d}-cloneable`].file)))
    assert.equal(doc.metadata.author, owners[1]); assert.deepEqual(doc.metadata.dependencies, [{ id: source.metadata.id, version: source.metadata.version, hash: source.metadata.hash }])
  }
  check('cloneable_export_becomes_peer_private_saved_design_with_exact_dependency')
  capture('peer-initial-laboratory', 'laboratory', 1)
  await command(bots[1], 'program run', '生成动作 1'); capture('peer-applied-laboratory', 'laboratory', 1)
  await open(bots[1], 'assemble', '蓝图虚拟装配台'); await click(bots[1], 22, '已装配 1/2'); await click(bots[1], 22, '虚拟装配完成'); capture('peer-applied-assembly', 'assembly', 1)
  check('peer_can_run_and_fully_assemble_saved_exports')
  check('peer_actions_keep_owner_records_and_export_bytes', recordHash('program') === pendingProgram && recordHash('blueprint') === pendingBlueprint && recordHash() === labHash && recordHash('assembly') === assemblyHash && Object.values(exports).every(e => sha(readFileSync(join(exportDir, e.file))) === e.sha256))
  for (const hash of [...Object.values(fixtures), ...Object.values(signedExports)]) assert.equal(sha(readFileSync(join(data, 'design-library', `${hash}.sgdesign`))), hash)
  check('source_signed_archives_unchanged')
  check('real_settlement_remains_disabled', /allow-real-settlement:\s*false/.test(readFileSync(join(data, 'config.yml'), 'utf8')))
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

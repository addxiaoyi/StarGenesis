/** Full program editing, cross-page inputs and bounded recovery through real player menus and owned-process recovery. */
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
const names = ['SgPagesOwner', 'SgPagesPeer'], owners = names.map(offlinePlayerUuid)
const recordPath = (domain = 'laboratory', who = 0) => join(data, 'player-state', owners[who], `${domain}.state`)
const recordHash = (domain = 'laboratory', who = 0) => sha(readFileSync(recordPath(domain, who)))
const result = { phase: 'P3 complete paged program editing', kind: args.kind, lifecycle: 'running', passed: false,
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
    check('clients_online_at_program_crash', bots.length === 2 && bots.every(b => !b._client.ended))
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
const signingKey = generateKeyPairSync('ed25519').privateKey, publicInfo = signingKeyInfo(signingKey)
const fixtures = {}
function fixture(name, budget) {
  const doc = JSON.parse(readFileSync('stargenesis-design/src/main/resources/examples/program.json'))
  doc.metadata.hash = ''; doc.metadata.id.value = `pages:${name}`
  doc.nodes = Array.from({ length: 253 }, (_, i) => ({ id: `n${String(i).padStart(3, '0')}`, operation: 'CONSTANT', inputType: 'NONE', outputType: 'INTEGER', parameters: { value: String(i + 1) } }))
  doc.nodes.push({ id: 'z_wait', operation: 'WAIT', inputType: 'NONE', outputType: 'NONE', parameters: {} })
  doc.maxInstructionsPerStep = budget
  const input = join(directory, 'fixtures', `${name}-input.json`), sealed = join(directory, 'fixtures', `${name}.json`)
  writeFileSync(input, JSON.stringify(doc)); designTool(['seal', '--java', java, '--validator-jar', pluginJar, '--input', input, '--out', sealed])
  const artifact = signDesignArtifact(readFileSync(sealed), signingKey, author)
  fixtures[name] = sha(artifact); writeFileSync(join(directory, 'fixtures', `${name}.sgdesign`), artifact)
  writeFileSync(join(data, 'design-imports', `${name}.sgdesign`), artifact)
}
async function page(bot, target) {
  for (let n = 0; !textAt(bot, 43).includes(`节点页 ${target + 1}/`); n++) {
    assert.ok(n < 8, 'page reachable')
    const current = Number(textAt(bot, 43).match(/节点页 (\d+)\//)[1]) - 1
    await click(bot, current < target ? 44 : 42)
  }
}
async function operation(bot, name) {
  for (let n = 0; !textAt(bot, 45).startsWith(`操作 ${name}\n`); n++) {
    assert.ok(n < 26, 'operation reachable'); await click(bot, 45)
  }
}
async function previewSave(bot) {
  await click(bot, 51, '编译成功'); await click(bot, 52, '行为图已编译验证并保存')
}
try {
  mkdirSync(data, { recursive: true }); mkdirSync(join(directory, 'checkpoints')); mkdirSync(join(directory, 'fixtures')); mkdirSync(join(data, 'design-imports'))
  copyFileSync(resolve(args.eula), join(directory, 'eula.txt'))
  for (const name of ['cache', 'libraries', 'versions']) cpSync(join(runtime, name), join(directory, name), { recursive: true })
  mkdirSync(join(directory, 'config')); copyFileSync(join(runtime, 'config', 'paper-global.yml'), join(directory, 'config', 'paper-global.yml'))
  copyFileSync(pluginJar, join(directory, 'plugins', 'StarGenesis.jar'))
  writeFileSync(join(data, 'config.yml'), 'config-version: 1\nsimulation:\n  nodes-per-agent-step: 256\nintegrations:\n  allow-real-settlement: false\n')
  const socket = net.createServer(); await new Promise(r => socket.listen(0, '127.0.0.1', r)); port = socket.address().port; await new Promise(r => socket.close(r))
  writeFileSync(join(directory, 'server.properties'), ['server-ip=127.0.0.1', `server-port=${port}`, 'online-mode=false', 'enable-rcon=false', 'view-distance=2', 'simulation-distance=2', 'spawn-protection=0', 'max-players=4', 'level-type=minecraft:flat', 'generate-structures=false', 'generator-settings={"layers":[{"block":"minecraft:bedrock","height":1}],"biome":"minecraft:plains"}', ''].join('\n'))
  if (args.kind === 'folia') writeFileSync(join(directory, 'config', 'folia-global.yml'), '_version: 1\nthreaded-regions:\n  threads: 2\n')
  writeFileSync(join(directory, 'fixtures', 'publisher.json'), JSON.stringify({ author, ...publicInfo }, null, 2))
  fixture('full', 256); fixture('over-budget', 257); result.fixtures = fixtures; result.instruction_budget = 256
  await startServer(); let owner = bots[0]
  for (const bot of bots) {
    await open(bot, 'program', '有限行为图编辑器'); await previewSave(bot); await open(bot, 'lab', '创世实验室')
  }
  const labHash = recordHash(), originalSaved = saved('program'), peerHashes = ['program', 'laboratory'].map(d => recordHash(d, 1))
  capture('initial-program', 'program'); capture('initial-laboratory', 'laboratory'); capture('peer-initial-program', 'program', 1)
  await consoleCommand(`design trust ${author} ${publicInfo.publicKeyBase64}`, 'Trusted Ed25519 publisher')
  for (const name of Object.keys(fixtures)) await consoleCommand(`design import ${name}`, `artifact-sha256=${fixtures[name]}`)
  await command(owner, `program clone ${fixtures['over-budget']}`, '指令预算超过当前实验室上限')
  check('clone_still_enforces_configured_instruction_budget', saved('program').equals(originalSaved))
  await open(owner, `program clone ${fixtures.full}`, '确认复制设计到草稿'); await click(owner, 11, '设计已复制为个人草稿')
  await until(() => JSON.stringify(owner.currentWindow?.title).includes('有限行为图编辑器'), 'cloned editor')
  await until(() => textAt(owner, 43).includes('254/256'), 'full graph rendered'); capture('cloned-program', 'program')
  check('trusted_254_node_source_clones_to_private_editable_draft', textAt(owner, 43).includes('1/7') && saved('program').equals(originalSaved))
  await click(owner, 51, '编译成功'); const beforePaging = recordHash('program'); capture('preview-program', 'program')
  deniedMode = statSync(dirname(recordPath())).mode & 0o777; chmodSync(dirname(recordPath()), 0o555)
  try {
    for (let n = 0; n < 7; n++) { await page(owner, n); captureView(`page-${n + 1}`, owner) }
    await click(owner, 44); assert.ok(textAt(owner, 43).includes('7/7')); await click(owner, 41); await click(owner, 43)
    await page(owner, 0); await click(owner, 42); assert.ok(textAt(owner, 43).includes('1/7'))
  } finally { restoreWrites() }
  check('all_seven_pages_empty_slots_and_clamped_arrows_are_read_only', recordHash('program') === beforePaging)
  await click(owner, 52, '行为图已编译验证并保存'); capture('source-saved-program', 'program')
  check('paging_preserves_compile_preview', JSON.parse(saved('program')).nodes.length === 254)
  await page(owner, 6); const rightBefore = owner.messages.length; await owner.clickWindow(0, 1, 0)
  await until(() => !owner.currentWindow && owner.messages.slice(rightBefore).some(s => s.includes('program params n252 value=253')), 'last-page parameter suggestion')
  check('right_click_addresses_actual_node_on_last_page')
  await open(owner, 'program', '有限行为图编辑器'); await operation(owner, 'ADD'); await click(owner, 0)
  const selected = recordHash('program'); await page(owner, 5)
  check('cross_page_selection_keeps_first_input_and_draft', recordHash('program') === selected && textAt(owner, 46).includes('n000'))
  await click(owner, 0); assert.ok(textAt(owner, 47).includes('n210')); await click(owner, 47)
  await until(() => textAt(owner, 43).includes('255/256') && textAt(owner, 2).includes('node_1'), 'appended ADD on last page')
  assert.ok(textAt(owner, 2).includes('[n000, n210]')); capture('cross-page-program', 'program')
  check('two_inputs_from_different_pages_append_in_selected_order')
  await operation(owner, 'ABS'); await click(owner, 2)
  await until(() => textAt(owner, 3).includes('node_2') && textAt(owner, 43).includes('256/256'), 'last node appended')
  capture('full-program', 'program'); check('appending_navigates_to_new_node_at_format_limit', textAt(owner, 3).includes('[node_1]'))
  await operation(owner, 'SENSE'); const fullState = recordHash('program')
  await click(owner, 46, 'node budget exhausted'); check('257th_node_rejected_without_draft_change', recordHash('program') === fullState)
  await click(owner, 49); deniedMode = statSync(dirname(recordPath())).mode & 0o777; chmodSync(dirname(recordPath()), 0o555)
  const beforeFault = recordHash('program')
  try { await click(owner, 2, '行为图操作未应用') } finally { restoreWrites() }
  check('failed_last_page_delete_preserves_graph_and_page', recordHash('program') === beforeFault && textAt(owner, 2).includes('node_1') && textAt(owner, 43).includes('7/7'))
  // Re-select delete after the failed action; then remove a source and its two derived nodes.
  await page(owner, 0); if (!textAt(owner, 49).includes('取消删除')) await click(owner, 49)
  await click(owner, 0); await page(owner, 6); assert.ok(textAt(owner, 0).includes('z_wait'))
  await click(owner, 49); await click(owner, 0)
  await until(() => textAt(owner, 43).includes('6/6') && textAt(owner, 43).includes('252/256'), 'page clamps after deleting final page')
  capture('removed-program', 'program'); check('cascade_delete_and_final_page_removal_clamp_view')
  await click(owner, 50); await click(owner, 50); await page(owner, 6)
  await until(() => textAt(owner, 3).includes('node_2') && textAt(owner, 43).includes('256/256'), 'undo restores full graph')
  check('undo_restores_nodes_and_cross_page_edges')
  await previewSave(owner); capture('saved-program', 'program')
  await command(owner, 'program params n210 value=999', '行为图草稿已更新'); capture('pending-program', 'program')
  const pending = recordHash('program'), fullSaved = saved('program')
  await stopServer(true); await startServer(); owner = bots[0]
  check('full_saved_graph_and_unsaved_edit_survive_owned_jvm_crash', recordHash('program') === pending && saved('program').equals(fullSaved)); capture('recovered-program', 'program')
  await open(owner, 'program', '有限行为图编辑器'); assert.ok(textAt(owner, 43).includes('1/7')); await page(owner, 5)
  assert.ok(textAt(owner, 0).includes('999')); await click(owner, 50); await until(() => textAt(owner, 0).includes('211'), 'recovered undo')
  capture('restored-program', 'program'); check('recovered_edit_undo_keeps_view_and_original_saved_program', saved('program').equals(fullSaved))
  await open(owner, 'program debug', '行为图单步调试器'); await click(owner, 47)
  for (let i = 0; i < 5; i++) await click(owner, 50)
  captureView('full-debug', owner)
  check('full_saved_graph_executes_cross_page_sum_and_abs', textAt(owner, 51).includes('已执行 256/256') && textAt(owner, 28).includes('value=212') && textAt(owner, 29).includes('value=212') && recordHash() === labHash)
  await click(owner, 49, '调试动作已保存 | 实验步 1'); capture('applied-laboratory', 'laboratory')
  await open(owner, 'program export author:full 2.0.0 cloneable', '确认导出已保存设计'); await click(owner, 11, '设计 JSON 已导出')
  await until(() => !owner.currentWindow, 'export closes')
  const exportDir = join(data, 'design-exports'), exported = readdirSync(exportDir); assert.equal(exported.length, 1)
  const json = readFileSync(join(exportDir, exported[0])); result.export_file = exported[0]; result.export_sha256 = sha(json)
  writeFileSync(join(directory, 'full-export.json'), json)
  check('full_saved_graph_exports_with_body_and_provenance', JSON.parse(json).nodes.length === 256 && JSON.parse(json).edges.length === 3)
  await command(bots[1], 'program params n210 value=7', '行为图操作未应用')
  check('peer_cannot_edit_owners_graph', ['program', 'laboratory'].every((d, i) => recordHash(d, 1) === peerHashes[i]))
  check('real_settlement_disabled_and_explicit_test_budget_retained', /allow-real-settlement:\s*false/.test(readFileSync(join(data, 'config.yml'), 'utf8')) && /nodes-per-agent-step:\s*256/.test(readFileSync(join(data, 'config.yml'), 'utf8')))
  for (const hash of Object.values(fixtures)) assert.equal(sha(readFileSync(join(data, 'design-library', `${hash}.sgdesign`))), hash)
  check('source_archives_unchanged')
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

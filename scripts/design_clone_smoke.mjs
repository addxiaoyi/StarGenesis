/** Trusted signed-design cloning through real player menus and owned-process recovery. */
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
  result: { type: 'string' }, 'blueprint-navigation': { type: 'boolean', default: false }, eula: { type: 'string' }, 'client-module-directory': { type: 'string', default: '.work/arena-e2e' }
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
const names = ['SgCloneOwner', 'SgClonePeer'], owners = names.map(offlinePlayerUuid)
const recordPath = (domain = 'laboratory', who = 0) => join(data, 'player-state', owners[who], `${domain}.state`)
const recordHash = (domain = 'laboratory', who = 0) => sha(readFileSync(recordPath(domain, who)))
const result = { phase: args['blueprint-navigation'] ? 'P2 complete blueprint viewport and trusted cloning' : 'P2/P3/P10 trusted archive cloning', kind: args.kind, lifecycle: 'running', passed: false,
  blueprint_navigation: args['blueprint-navigation'], started_at: new Date().toISOString(), checks: {}, lifecycles: [], owners, checkpoints: {}, views: {},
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
  await sleep(260) // Keep large draft construction within the shared worker admission rate.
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
    // Apply server carried-item updates after cancelled inventory clicks.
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
    check('clients_online_at_clone_crash', bots.length === 2 && bots.every(b => !b._client.ended))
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
const saved = domain => fields(domain).get(`${domain}-saved-v1`)
async function consoleCommand(command, expected) {
  const before = output.length; appendFileSync(commandLog, `console > ${command}\n`)
  server.stdin.write(`genesis ${command}\n`)
  await until(() => output.slice(before).includes(expected), command)
}
const author = '00000000-0000-0000-0000-000000000001'
const signingKey = generateKeyPairSync('ed25519').privateKey
const publicInfo = signingKeyInfo(signingKey)
const rotatedInfo = signingKeyInfo(generateKeyPairSync('ed25519').privateKey)
const fixtures = {}
function fixture(name, kind, permission) {
  const doc = JSON.parse(readFileSync(`stargenesis-design/src/main/resources/examples/${kind}.json`))
  doc.metadata.hash = ''; doc.metadata.id.value = `clone:${name}`
  if (permission) doc.metadata.permissions = permission
  if (kind === 'blueprint') {
    doc.components.push({ id: 'frame', type: 'genesis:frame', x: 1, y: 0, z: 0, rotation: 0 })
    doc.connections.push({ from: 'core', to: 'frame' })
  }
  if (name === 'wide-blueprint') {
    doc.components = [{ id: 'core', type: 'genesis:core', x: -16, y: -16, z: -16, rotation: 0 }]
    doc.connections = []
    let previous = 'core', index = 0
    const point = { x: -16, y: -16, z: -16 }
    for (const axis of ['x', 'y', 'z']) {
      for (const value of [-8, 0, 8, 16]) {
        point[axis] = value
        const id = `relay_${String(++index).padStart(2, '0')}`
        doc.components.push({ id, type: 'genesis:relay', ...point, rotation: 0 })
        doc.connections.push({ from: previous, to: id }); previous = id
      }
    }
  }
  const input = join(directory, 'fixtures', `${name}-input.json`), sealed = join(directory, 'fixtures', `${name}.json`)
  writeFileSync(input, JSON.stringify(doc))
  designTool(['seal', '--java', java, '--validator-jar', pluginJar, '--input', input, '--out', sealed])
  const artifact = signDesignArtifact(readFileSync(sealed), signingKey, author)
  fixtures[name] = sha(artifact)
  writeFileSync(join(directory, 'fixtures', `${name}.sgdesign`), artifact)
  writeFileSync(join(data, 'design-imports', `${name}.sgdesign`), artifact)
}
const title = domain => domain === 'program' ? '有限行为图编辑器' : '星舰蓝图编辑器'
async function confirmOpen(bot, domain, fixtureName = domain) {
  await open(bot, `${domain} clone ${fixtures[fixtureName]}`, '确认复制设计到草稿')
}
async function cancel(bot) {
  await bot.clickWindow(15, 0, 0); await until(() => !bot.currentWindow, 'cancel clone')
}
async function accept(bot, domain) {
  await click(bot, 11, '设计已复制为个人草稿')
  await until(() => JSON.stringify(bot.currentWindow?.title).includes(title(domain)), 'cloned editor opens')
}
async function navigation(bot) {
  const before = bot.windows
  appendFileSync(commandLog, `${bot.username} > right-click mode 48\n`)
  await bot.clickWindow(48, 1, 0)
  await until(() => bot.windows > before && JSON.stringify(bot.currentWindow?.title).includes('蓝图组件与视图'), 'navigation menu')
  await sleep(80)
}
async function focus(bot, slot) {
  const before = bot.windows
  await bot.clickWindow(slot, 0, 0)
  await until(() => bot.windows > before && JSON.stringify(bot.currentWindow?.title).includes(title('blueprint')), 'focus editor')
  await sleep(80)
}
async function blueprintNavigation() {
  let owner = bots[0]
  const lab = recordHash(), assembly = recordHash('assembly'), previousSaved = saved('blueprint')
  await confirmOpen(owner, 'blueprint', 'wide-blueprint'); await accept(owner, 'blueprint')
  capture('navigation-cloned', 'blueprint')
  check('navigation_accepts_valid_blueprint_spanning_all_axes', saved('blueprint').equals(previousSaved) && textAt(owner, 22).includes('genesis:core'))
  const original = recordHash('blueprint')
  await navigation(owner); captureView('navigation-list', owner)
  assert.ok(textAt(owner, 12).includes('relay_12') && textAt(owner, 12).includes('16, 16, 16'))
  deniedMode = statSync(dirname(recordPath())).mode & 0o777; chmodSync(dirname(recordPath()), 0o555)
  try {
    await click(owner, 45); await click(owner, 47); await click(owner, 49)
    assert.ok(textAt(owner, 52).includes('-16, -16, -16'))
    await focus(owner, 12)
    await command(owner, 'blueprint view 16 16 16', '蓝图视图已定位')
    await navigation(owner); await click(owner, 46); await click(owner, 48); await click(owner, 50)
    assert.ok(textAt(owner, 52).includes('16, 16, 16'))
    await focus(owner, 52)
  } finally { restoreWrites() }
  check('navigation_is_read_only_and_clamps_all_axes', recordHash('blueprint') === original && textAt(owner, 22).includes('genesis:relay'))
  for (const coordinates of ['17 0 0', '0 -17 0', '0 0 17', 'x 0 0', '2147483648 0 0']) {
    await command(owner, `blueprint view ${coordinates}`, '无法定位蓝图视图')
    assert.equal(recordHash('blueprint'), original); assert.ok(textAt(owner, 22).includes('genesis:relay'))
  }
  check('invalid_view_coordinates_keep_record_and_current_view')
  for (const x of [-16, 16]) for (const y of [-16, 16]) for (const z of [-16, 16]) {
    await command(owner, `blueprint view ${x} ${y} ${z}`, '蓝图视图已定位')
    await until(() => textAt(owner, 22).includes(`坐标 ${x}, ${y}, ${z}`), 'corner viewport slot update')
    const visible = owner.currentWindow.slots.slice(0, 45).map(inventoryItemText)
    assert.equal(visible.filter(t => t.includes('范围之外')).length, 30)
  }
  check('all_eight_coordinate_corners_are_reachable_and_clipped', recordHash('blueprint') === original)
  await click(owner, 44); check('out_of_bounds_cell_cannot_edit', recordHash('blueprint') === original)
  await click(owner, 48); await click(owner, 22) // MOVE mode, select relay_12.
  await navigation(owner); await click(owner, 51); await focus(owner, 52)
  assert.ok(textAt(owner, 22).includes('genesis:core')); assert.ok(textAt(owner, 48).includes('移动组件'))
  await navigation(owner); await focus(owner, 12)
  await click(owner, 45); await click(owner, 22) // Move the end relay from z=16 to z=15, toward its predecessor.
  await click(owner, 22); await click(owner, 49) // Select and rotate it.
  capture('navigation-edited', 'blueprint')
  check('navigation_retains_tool_and_selection_for_distant_move', textAt(owner, 22).includes('16, 16, 15') && textAt(owner, 48).includes('移动组件'))
  const edited = recordHash('blueprint')
  await click(owner, 53, 'Preview the current blueprint before saving')
  check('spatial_edits_require_new_preview', recordHash('blueprint') === edited && saved('blueprint').equals(previousSaved))
  await click(owner, 52, '蓝图预览 可保存')
  const previewed = recordHash('blueprint')
  await navigation(owner); await click(owner, 51); await focus(owner, 52)
  check('navigation_preserves_compiled_shape_preview', recordHash('blueprint') === previewed)
  await click(owner, 53, '蓝图已验证并保存'); capture('navigation-saved', 'blueprint')
  const savedWide = saved('blueprint')
  await open(owner, 'assemble reset', '蓝图虚拟装配台')
  for (let i = 1; i <= 13; i++) await click(owner, 22, i === 13 ? '虚拟装配完成' : `已装配 ${i}/13`)
  capture('navigation-assembly', 'assembly')
  check('wide_blueprint_is_fully_assembled_across_all_axes', recordHash('assembly') !== assembly)
  await open(owner, 'blueprint', title('blueprint'))
  await command(owner, 'blueprint view 0 0 0', '蓝图视图已定位')
  let cx = 0, cy = 0
  for (let row = -2; row <= 2; row++) {
    const xs = row % 2 === 0 ? [-3, -2, -1, 0, 1, 2, 3] : [3, 2, 1, 0, -1, -2, -3]
    for (const x of xs) {
      const slot = (row - cy + 2) * 9 + x - cx + 4
      assert.ok(slot >= 0 && slot < 45)
      const before = recordHash('blueprint')
      await click(owner, slot)
      await until(() => recordHash('blueprint') !== before && textAt(owner, 22).includes(`坐标 ${x}, ${row}, 0`), 'committed draft component and centered view')
      cx = x; cy = row
    }
  }
  capture('navigation-paged-draft', 'blueprint')
  const many = recordHash('blueprint')
  await navigation(owner); assert.ok(textAt(owner, 53).includes('1/2'))
  await click(owner, 53); assert.ok(textAt(owner, 53).includes('2/2')); assert.ok(textAt(owner, 2).includes('relay_12'))
  captureView('navigation-page-two', owner)
  const beforeContents = owner.contents; await owner.clickWindow(53, 1, 0)
  await until(() => owner.contents > beforeContents && textAt(owner, 53).includes('1/2'), 'previous component page')
  await click(owner, 53); await focus(owner, 2)
  check('component_browser_pages_reach_every_draft_component', recordHash('blueprint') === many && textAt(owner, 22).includes('16, 16, 15'))
  await click(owner, 52, '蓝图预览 存在问题'); await click(owner, 53, '蓝图操作未应用')
  check('navigation_does_not_bypass_physical_budget', saved('blueprint').equals(savedWide))
  // The existing undo limit is 32, so retain a 48-component draft only for paging,
  // then explicitly replace it with a fresh source clone before testing undo recovery.
  await confirmOpen(owner, 'blueprint', 'wide-blueprint'); await accept(owner, 'blueprint')
  await navigation(owner); await focus(owner, 12); await click(owner, 22); await click(owner, 49)
  capture('navigation-before-crash', 'blueprint'); const pending = recordHash('blueprint')
  await navigation(owner); await click(owner, 51)
  await stopServer(true); await startServer(); owner = bots[0]
  check('navigation_crash_keeps_draft_and_discards_transient_view', recordHash('blueprint') === pending && !owner.currentWindow)
  capture('navigation-recovered', 'blueprint')
  await open(owner, 'blueprint', title('blueprint')); assert.ok(textAt(owner, 22).includes('genesis:core'))
  await click(owner, 51); capture('navigation-undone', 'blueprint')
  check('navigation_draft_undo_survives_restart', saved('blueprint').equals(savedWide))
  await navigation(owner); await focus(owner, 12); assert.ok(textAt(owner, 22).includes('16, 16, 16'))
  check('navigation_never_changes_laboratory', recordHash() === lab)
}
try {
  mkdirSync(data, { recursive: true }); mkdirSync(join(directory, 'checkpoints')); writeBenchmarkResult(resultPath, result)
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
  writeFileSync(join(directory, 'fixtures', 'publisher.json'), JSON.stringify({ author, ...publicInfo, rotated: rotatedInfo }, null, 2))
  fixture('blueprint', 'blueprint'); fixture('program', 'program')
  fixture('private', 'program', { publicRead: false, allowClone: true, editors: [] })
  fixture('no-clone', 'program', { publicRead: true, allowClone: false, editors: [] })
  fixture('editor', 'program', { publicRead: false, allowClone: true, editors: [owners[0]] })
  if (args['blueprint-navigation']) fixture('wide-blueprint', 'blueprint')
  result.fixtures = fixtures
  await startServer(); let owner = bots[0]
  await consoleCommand(`design trust ${author} ${publicInfo.publicKeyBase64}`, 'Trusted Ed25519 publisher')
  for (const name of Object.keys(fixtures)) await consoleCommand(`design import ${name}`, `artifact-sha256=${fixtures[name]}`)
  check('console_imports_signed_fixtures')
  for (const bot of bots) {
    await open(bot, 'blueprint', title('blueprint')); await click(bot, 52, '蓝图预览'); await click(bot, 53, '蓝图已验证并保存')
    await open(bot, 'program', title('program')); await click(bot, 51, '编译成功'); await click(bot, 52, '行为图已编译验证并保存')
    await open(bot, 'lab', '创世实验室')
  }
  await open(owner, 'assemble', '蓝图虚拟装配台'); await click(owner, 22, '虚拟装配完成')
  const original = Object.fromEntries(['blueprint', 'program'].map(d => [d, saved(d)]))
  const labHash = recordHash(), assemblyHash = recordHash('assembly')
  const peer = Object.fromEntries(['blueprint', 'program', 'laboratory'].map(d => [d, recordHash(d, 1)]))
  for (const d of ['blueprint', 'program', 'laboratory', 'assembly']) capture(`initial-${d}`, d)
  for (const d of ['blueprint', 'program']) {
    const before = recordHash(d)
    await confirmOpen(owner, d); captureView(`${d}-confirmation`, owner)
    check(`${d}_opening_preserves_record`, recordHash(d) === before && textAt(owner, 4).includes('来源将按'))
    await cancel(owner); check(`${d}_cancel_preserves_record`, recordHash(d) === before)
  }
  const deniedBefore = recordHash('program')
  for (const hash of [fixtures.private, fixtures['no-clone'], fixtures.blueprint, '0'.repeat(64), '../bad']) {
    await command(owner, `program clone ${hash}`, '无法复制设计')
    assert.equal(recordHash('program'), deniedBefore)
  }
  check('acl_kind_missing_and_malformed_hash_rejected')
  await confirmOpen(owner, 'program', 'editor'); await cancel(owner)
  await command(bots[1], `program clone ${fixtures.editor}`, '无法复制设计')
  check('explicit_reader_clone_permission_is_owner_scoped', recordHash('program', 1) === peer.program)
  await confirmOpen(owner, 'program')
  await command(owner, 'program params sense_resource field=inventory', '行为图草稿已更新')
  const changedDraft = recordHash('program')
  await click(owner, 11, '草稿或已保存设计已变化')
  check('stale_confirmation_keeps_newer_draft', recordHash('program') === changedDraft)
  capture('stale-program', 'program')
  await confirmOpen(owner, 'program')
  await consoleCommand(`design revoke ${author}`, 'Revoked design signing trust')
  await consoleCommand(`design inspect ${fixtures.program}`, 'Signed design |')
  await click(owner, 11, '复制未应用')
  check('revoked_key_denies_confirmation_but_history_remains_readable', recordHash('program') === changedDraft)
  await consoleCommand(`design trust ${author} ${rotatedInfo.publicKeyBase64}`, 'Trusted Ed25519 publisher')
  await click(owner, 11, '复制未应用')
  check('rotated_key_denies_old_artifact', recordHash('program') === changedDraft)
  await consoleCommand(`design trust ${author} ${publicInfo.publicKeyBase64}`, 'Trusted Ed25519 publisher')
  for (const path of [join(data, 'design-trust'), join(data, 'design-library')]) {
    const mode = statSync(path).mode & 0o777; chmodSync(path, 0)
    try { await click(owner, 11, '复制未应用') } finally { chmodSync(path, mode) }
    assert.equal(recordHash('program'), changedDraft)
  }
  check('trust_and_archive_read_failures_preserve_draft')
  deniedMode = statSync(dirname(recordPath())).mode & 0o777; chmodSync(dirname(recordPath()), 0o555)
  try { await click(owner, 11, '复制未应用') } finally { restoreWrites() }
  check('failed_persistence_preserves_retry_confirmation', recordHash('program') === changedDraft)
  await accept(owner, 'program'); capture('cloned-program', 'program')
  check('retry_commits_private_program_draft_only', saved('program').equals(original.program) && recordHash() === labHash && recordHash('assembly') === assemblyHash)
  const clonedProgram = recordHash('program')
  await click(owner, 52, 'Compile preview the current program before saving')
  check('cloned_program_requires_fresh_preview', recordHash('program') === clonedProgram)
  await confirmOpen(owner, 'blueprint'); await accept(owner, 'blueprint'); capture('cloned-blueprint', 'blueprint')
  const clonedBlueprint = recordHash('blueprint')
  await click(owner, 53, '蓝图操作未应用')
  check('cloned_blueprint_requires_fresh_preview_and_keeps_saved', recordHash('blueprint') === clonedBlueprint && saved('blueprint').equals(original.blueprint))
  await click(owner, 52, '蓝图预览'); await click(owner, 53, '蓝图已验证并保存'); capture('saved-blueprint', 'blueprint')
  check('explicit_preview_save_promotes_blueprint', !saved('blueprint').equals(original.blueprint) && JSON.parse(saved('blueprint')).components.length === 2)
  await confirmOpen(owner, 'blueprint'); const beforeCrashBlueprint = recordHash('blueprint')
  await stopServer(true); await startServer(); owner = bots[0]
  check('confirmed_program_draft_survives_crash', recordHash('program') === clonedProgram)
  check('unconfirmed_blueprint_copy_disappears_on_crash', recordHash('blueprint') === beforeCrashBlueprint && !owner.currentWindow)
  capture('recovered-program', 'program'); capture('recovered-blueprint', 'blueprint')
  await open(owner, 'program', title('program')); assert.ok(textAt(owner, 0).includes('WAIT'))
  await click(owner, 51, '编译成功'); await click(owner, 52, '行为图已编译验证并保存'); capture('saved-program', 'program')
  check('recovered_program_can_preview_and_save', JSON.parse(saved('program')).nodes.length === 1 && !saved('program').equals(original.program))
  check('clone_and_save_never_execute_or_assemble', recordHash() === labHash && recordHash('assembly') === assemblyHash)
  await open(owner, 'program debug', '行为图单步调试器'); await click(owner, 47); captureView('cloned-program-debug', owner)
  check('saved_clone_debug_preview_is_not_applied', recordHash() === labHash && textAt(owner, 51).includes('已执行 1/1'))
  await click(owner, 49, '调试动作已保存 | 实验步 1'); capture('applied-laboratory', 'laboratory')
  await command(owner, 'assemble', '保存的蓝图已变化')
  await open(owner, 'assemble reset', '蓝图虚拟装配台'); captureView('cloned-blueprint-assembly', owner)
  await click(owner, 22, '已装配 1/2'); await click(owner, 22, '虚拟装配完成'); capture('applied-assembly', 'assembly')
  check('saved_blueprint_can_be_explicitly_assembled', recordHash('assembly') !== assemblyHash && owner.messages.some(s => s.includes('装配完成')))
  if (args['blueprint-navigation']) await blueprintNavigation()
  for (const [d, hash] of Object.entries(peer)) assert.equal(recordHash(d, 1), hash)
  check('peer_records_unchanged')
  for (const [name, hash] of Object.entries(fixtures)) assert.equal(sha(readFileSync(join(data, 'design-library', `${hash}.sgdesign`))), hash)
  check('source_archives_unchanged')
  check('real_settlement_remains_disabled', /allow-real-settlement:\s*false/.test(readFileSync(join(data, 'config.yml'), 'utf8')))
  await stopServer(); check('owned_lifecycles_exit', result.lifecycles.length === (args['blueprint-navigation'] ? 3 : 2) && result.lifecycles.slice(0, -1).every(run => run.signal === 'SIGKILL') && result.lifecycles.at(-1).exit_code === 0)
  result.passed = Object.values(result.checks).every(Boolean)
} catch (error) { result.error = error.stack ?? String(error); process.exitCode = 1 }
finally {
  try { restoreWrites(); await stopServer() } catch (error) { result.cleanup_error = String(error); result.passed = false; process.exitCode = 1 }
  result.lifecycle = 'completed'; result.completed_at = new Date().toISOString()
  result.server_log_sha256 = existsSync(serverLog) ? sha(readFileSync(serverLog)) : null
  result.command_log_sha256 = existsSync(commandLog) ? sha(readFileSync(commandLog)) : null
  writeBenchmarkResult(resultPath, result); console.log(JSON.stringify({ passed: result.passed, checks: Object.keys(result.checks).length, error: result.error, cleanup_error: result.cleanup_error, result: resultPath }, null, 2))
}

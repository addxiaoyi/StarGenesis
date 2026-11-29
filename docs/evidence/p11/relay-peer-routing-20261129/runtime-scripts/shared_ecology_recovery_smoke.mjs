/** Shared ecology stale views, sustained denied writes, and crashes of only the owned test JVM. */
import assert from 'node:assert/strict'
import { spawn, spawnSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { appendFileSync, chmodSync, copyFileSync, cpSync, existsSync, mkdirSync,
  lstatSync, readFileSync, readdirSync, renameSync, statSync, symlinkSync, unlinkSync, writeFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import net from 'node:net'
import { delimiter, dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { parseArgs } from 'node:util'
import { captureBenchmarkServerIo, cleanupBenchmarkResources, monitorBenchmarkBot,
  waitForBenchmarkBot, writeBenchmarkResult, libraryJars } from './server_benchmark.mjs'
import { offlinePlayerUuid } from './protocol_proxy_smoke_helpers.mjs'

const { values: args } = parseArgs({ options: {
  kind: { type: 'string' }, java: { type: 'string', default: 'java' },
  'server-jar': { type: 'string' }, 'plugin-jar': { type: 'string' },
  'runtime-directory': { type: 'string' }, directory: { type: 'string' },
  result: { type: 'string' }, eula: { type: 'string' },
  'input-admission': { type: 'boolean' },
  'storage-access-checks': { type: 'boolean' },
  'query-refresh': { type: 'boolean' },
  'worker-only': { type: 'boolean' },
  'fault-seconds': { type: 'string', default: '180' },
  'client-module-directory': { type: 'string', default: '.work/arena-e2e' }, help: { type: 'boolean' }
} })
if (args.help) {
  console.log('node scripts/shared_ecology_recovery_smoke.mjs --kind paper|folia --java JAVA '
    + '--server-jar JAR --plugin-jar JAR --runtime-directory BOOTSTRAPPED_DIR '
    + '--directory EMPTY_DIR --result JSON --eula ACCEPTED_FILE [--client-module-directory DIR] [--fault-seconds 180] [--input-admission] [--storage-access-checks] [--query-refresh] [--worker-only]')
  process.exit(0)
}
for (const name of ['kind', 'server-jar', 'plugin-jar', 'runtime-directory', 'directory', 'result', 'eula'])
  assert.ok(args[name], `Missing --${name}`)
assert.ok(['paper', 'folia'].includes(args.kind))
assert.ok(!args['worker-only'] || (!args['input-admission'] && !args['storage-access-checks'] && !args['query-refresh']),
  'The worker scenario runs separately from other optional checks')
assert.ok(process.platform !== 'win32' && process.getuid?.() !== 0, 'Write faults require a non-root POSIX user')
assert.match(readFileSync(resolve(args.eula), 'utf8'), /^eula=true\s*$/m, 'Supply an accepted eula.txt')
const directory = resolve(args.directory)
const resultPath = resolve(args.result)
assert.ok(!existsSync(directory) || readdirSync(directory).length === 0, 'Use an empty test directory')
assert.ok(!existsSync(resultPath), 'Do not overwrite a previous result')
const runtime = resolve(args['runtime-directory'])
const pluginJar = resolve(args['plugin-jar'])
const serverJar = resolve(args['server-jar'])
const java = /[/\\]/.test(args.java) ? resolve(args.java) : args.java
const data = join(directory, 'plugins', 'StarGenesis')
const groupDirectory = join(data, 'ecology-groups')
const faultSeconds = Number(args['fault-seconds'])
assert.ok(Number.isInteger(faultSeconds) && faultSeconds >= 30 && faultSeconds <= 3600)
const serverLog = join(directory, 'server.log')
const commandLog = join(directory, 'commands.log')
const { createBot } = createRequire(join(resolve(args['client-module-directory']), 'package.json'))('mineflayer')
const sha = bytes => createHash('sha256').update(bytes).digest('hex')
const fileHash = path => sha(readFileSync(path))
const names = ['SgEcoOwner', 'SgEcoMember', 'SgEcoGuest']
const players = names.map(offlinePlayerUuid)
const version = spawnSync(java, ['-version'], { encoding: 'utf8' })
assert.equal(version.status, 0)
const checks = {}
const result = {
  phase: 'P5 shared ecology commit recovery and stale step guards', kind: args.kind,
  lifecycle: 'running', passed: false, started_at: new Date().toISOString(), checks, lifecycles: [],
  plugin_sha256: fileHash(pluginJar), server_sha256: fileHash(serverJar),
  script_sha256: fileHash(fileURLToPath(import.meta.url)), java: `${version.stdout}${version.stderr}`.trim(),
  players, checkpoints: {},
  storage_access_checks: Boolean(args['storage-access-checks']),
  query_refresh: Boolean(args['query-refresh']),
  requested_fault_seconds: faultSeconds,
  scope: 'Three non-OP offline Minecraft clients on a shared local host. Real commands and Inventory '
    + 'exercise membership, concurrent stale views and step guards. Sustained POSIX directory write denial '
    + 'covers creation, roster, steps and deletion. Four SIGKILLs target only the owned JVM. '
    + 'No human, machine power-loss, isolated-performance or long-term durability acceptance.'
}
let server, monitor, port, groupId, groupPath, output = '', bots = [], closing = false, asynchronousFailure
const permissions = new Map()
const fail = error => { asynchronousFailure ??= error }
const sleep = ms => new Promise(resolvePromise => setTimeout(resolvePromise, ms))
function check(name, value = true) {
  checks[name] = Boolean(value)
  writeBenchmarkResult(resultPath, result)
  assert.ok(value, name)
}
async function until(predicate, label, timeout = 20_000) {
  const deadline = Date.now() + timeout
  while (!predicate()) {
    if (asynchronousFailure) throw asynchronousFailure
    if (server && (server.exitCode !== null || server.signalCode !== null))
      throw new Error(`Server exited waiting for ${label}: ${server.exitCode}/${server.signalCode}`)
    if (Date.now() > deadline) throw new Error(`Timed out: ${label}; chats=${JSON.stringify(bots.map(bot => bot.messages.slice(-5)))}`)
    await sleep(40)
  }
  if (asynchronousFailure) throw asynchronousFailure
}
async function command(index, commandText, expected) {
  const bot = bots[index]
  // Respect the server's normal player command rate limit, including rejected inputs.
  const delay = 1_100 - (Date.now() - (bot.lastCommandAt ?? 0))
  if (delay > 0) await sleep(delay)
  bot.lastCommandAt = Date.now()
  const start = bot.messages.length
  appendFileSync(commandLog, `${bot.username} > /genesis ecosystem share ${commandText}\n`)
  bot.chat(`/genesis ecosystem share ${commandText}`)
  const matches = typeof expected === 'function' ? expected : message => message.includes(expected)
  await until(() => bot.messages.slice(start).some(matches), commandText)
  return bot.messages.slice(start).find(matches)
}

async function status(index, tick, members = 2) {
  return command(index, `status ${groupId}`, message => message.includes(`步数=${tick} |`)
    && message.includes(`成员=${members}/8`))
}
async function unchangedCommand(name, index, commandText, expected) {
  const before = fileHash(groupPath)
  await command(index, commandText, expected)
  check(name, fileHash(groupPath) === before)
}
function denyWrites() {
  assert.equal(permissions.size, 0)
  permissions.set(groupDirectory, statSync(groupDirectory).mode & 0o777)
  chmodSync(groupDirectory, 0o555)
  assert.throws(() => writeFileSync(join(groupDirectory, 'write-probe.tmp'), ''), { code: 'EACCES' })
}
function restoreWrites() {
  for (const [path, mode] of permissions) chmodSync(path, mode)
  permissions.clear()
}
function decodeGroup() {
  const encoded = readFileSync(groupPath)
  const payload = encoded.subarray(0, -32)
  assert.equal(sha(payload), encoded.subarray(-32).toString('hex'))
  let offset = 0
  const take = count => { assert.ok(offset + count <= payload.length); const bytes = payload.subarray(offset, offset + count); offset += count; return bytes }
  const int = () => take(4).readInt32BE()
  const uuid = () => take(16).toString('hex').replace(/(.{8})(.{4})(.{4})(.{4})(.{12})/, '$1-$2-$3-$4-$5')
  assert.equal(int(), 0x53474547)
  assert.equal(int(), 1)
  assert.equal(uuid(), groupId)
  assert.equal(uuid(), players[0])
  const members = []
  for (let count = take(1)[0]; count > 0; count--) members.push(uuid())
  const checkpoint = take(int())
  assert.equal(checkpoint.readInt32BE(0), 0x53474543)
  assert.equal(checkpoint.readInt32BE(4), 4)
  assert.equal(offset, payload.length)
  return { file_sha256: sha(encoded), ecology_sha256: sha(checkpoint), members }
}
async function checkpoint(name, tick, members = players.slice(0, 2)) {
  const decoded = decodeGroup()
  assert.deepEqual(decoded.members, [...members].sort())
  const message = await status(0, tick, members.length)
  decoded.tick = tick
  decoded.state_hash = message.match(/哈希=([0-9a-f]{64})/)[1]
  assert.equal(fileHash(groupPath), decoded.file_sha256)
  result.checkpoints[name] = decoded
  mkdirSync(join(directory, 'checkpoints'), { recursive: true })
  copyFileSync(groupPath, join(directory, 'checkpoints', `${name}.eco`))
  return decoded
}
async function openGroup(index) {
  const bot = bots[index]
  const previous = bot.currentWindow
  const delay = 1100 - (Date.now() - (bot.lastCommandAt ?? 0))
  if (delay > 0) await sleep(delay)
  bot.lastCommandAt = Date.now()
  bot.chat('/genesis ecosystem share menu')
  await until(() => bot.currentWindow && bot.currentWindow !== previous && bot.currentWindow.slots[10], 'group list')
  const list = bot.currentWindow
  await bot.clickWindow(10, 0, 0)
  await until(() => bot.currentWindow && bot.currentWindow !== list && bot.currentWindow.slots[24], 'group details')
}
async function clickStep(index, expected) {
  const bot = bots[index]
  const previous = bot.currentWindow
  const start = bot.messages.length
  appendFileSync(commandLog, `${bot.username} > Inventory slot 24\n`)
  await bot.clickWindow(24, 0, 0)
  await until(() => bot.currentWindow && bot.currentWindow !== previous
    && bot.messages.slice(start).some(message => message.includes(expected)), 'menu step and refresh')
}

async function clickStatus(index, expected) {
  const bot = bots[index]
  const previous = bot.currentWindow
  const start = bot.messages.length
  appendFileSync(commandLog, `${bot.username} > Inventory slot 22 (refresh status)\n`)
  await bot.clickWindow(22, 0, 0)
  await until(() => bot.currentWindow && bot.currentWindow !== previous
    && bot.messages.slice(start).some(message => message.includes(expected)), 'current status and refreshed menu')
  return bot.messages.slice(start).find(message => message.includes(expected))
}

async function inputAdmission() {
  async function control(verb, identities = players[0]) {
    const start = output.length
    appendFileSync(commandLog, `console > ecologyinputquota ${verb} ${identities}\n`)
    server.stdin.write(`ecologyinputquota ${verb} ${identities}\n`)
    const marker = verb === 'flood' ? 'SGECOLOGY flood |' : `SGECOLOGY QUOTA ${identities} |`
    await until(() => output.slice(start).includes(marker), `ecology quota ${verb}`)
    return output.slice(start)
  }
  await sleep(2_100)
  const before = fileHash(groupPath), window = bots[0].currentWindow
  const flooded = await control('flood', `${players[0]} ${players[1]}`)
  check('ecology_mixed_entries_bounded_before_scheduling',
    flooded.includes('firstPending 4 | totalPending 5 | rejected 1996 | completed 0'))
  await until(() => output.includes('SGECOLOGY drained | pending 0 | completed 5'), 'ecology admission drain')
  check('ecology_other_actor_progress_and_permits_released', fileHash(groupPath) === before)
  await sleep(1_200)
  assert.ok((await control('hold')).includes('HOLD 4'))
  try {
    await unchangedCommand('ecology_local_command_rejected_without_mutation', 0,
      `step ${groupId} 0`, '共享生态请求过于频繁或队列繁忙')
    await command(0, 'menu', '共享生态请求过于频繁或队列繁忙')
    check('ecology_menu_open_reports_backpressure', bots[0].currentWindow === window && fileHash(groupPath) === before)
    await status(1, 0)
    check('ecology_other_member_query_during_overload')
    // The rejected mutation also tries to refresh its menu while the quota is still full.
    // Both clicks must get a reply from that same menu, proving its busy flag was released.
    for (let attempt = 0; attempt < 2; attempt++) {
      const start = bots[0].messages.length
      appendFileSync(commandLog, 'SgEcoOwner > Inventory slot 24 with held quota\n')
      await bots[0].clickWindow(24, 0, 0)
      await until(() => bots[0].messages.slice(start)
        .filter(message => message.includes('共享生态请求过于频繁或队列繁忙')).length >= 2,
      'rejected ecology mutation and refresh')
      assert.equal(bots[0].currentWindow, window)
    }
    check('ecology_busy_menu_unlocked_after_rejected_refresh', fileHash(groupPath) === before)
  } finally { assert.ok((await control('release')).includes('RELEASE 4')) }
  result.input_admission = { actor_id: players[0], other_actor_id: players[1], attempts: 2000,
    first_actor_pending: 4, total_pending_with_other_actor: 5, rejected: 1996, completed_after_drain: 5,
    checkpoint_before: before, checkpoint_after_rejections: fileHash(groupPath), rejected_clicks: 2 }
}

async function startServer(expectRejected = false) {
  output = ''; bots = []; closing = false
  const run = { pid: null, ready: false, exit_code: null, signal: null, clients: {} }
  result.lifecycles.push(run)
  appendFileSync(serverLog, `\n--- start ${result.lifecycles.length} ---\n`)
  server = spawn(java, ['-Xms128M', '-Xmx512M', '-XX:ActiveProcessorCount=4', '-jar', serverJar, '--nogui'],
    { cwd: directory, stdio: ['pipe', 'pipe', 'pipe'] })
  run.pid = server.pid
  server.on('error', fail)
  server.on('exit', (code, signal) => { run.exit_code = code; run.signal = signal })
  monitor = captureBenchmarkServerIo(server, chunk => {
    const text = chunk.toString('utf8').replace(/\u001b\[[0-?]*[ -/]*[@-~]/g, '')
    output += text; appendFileSync(serverLog, text)
  }, fail)
  await until(() => output.includes('Done ('), 'startup', 180_000)
  const identity = output.match(/This server is running (Paper|Folia) version (\S+)/)
  assert.equal(identity?.[1].toLowerCase(), args.kind)
  result.server_version = identity[2]
  if (expectRejected) {
    assert.ok(output.includes('StarGenesis startup rejected: Cannot restore shared ecology checkpoints'))
    assert.ok(!output.includes('StarGenesis ready |'))
    run.plugin_rejected = true
    writeBenchmarkResult(resultPath, result)
    return
  }
  assert.ok(output.includes('StarGenesis ready | phases='))
  assert.ok(output.includes('real-settlement=disabled'))
  run.ready = true
  for (const [index, name] of names.entries()) {
    const bot = createBot({ host: '127.0.0.1', port, username: name, auth: 'offline', version: '1.21.11' })
    bots.push(bot); bot.messages = []
    const diagnostics = { events: [] }
    run.clients[name] = diagnostics
    monitorBenchmarkBot(bot, name, diagnostics, () => closing, fail)
    bot.on('messagestr', message => { bot.messages.push(message); appendFileSync(commandLog, `${name} < ${message}\n`) })
    await waitForBenchmarkBot(bot, name)
    assert.equal(bot.player.uuid, players[index])
  }
  writeBenchmarkResult(resultPath, result)
}
async function stopServer(kill = false) {
  closing = true
  if (kill && server && monitor && !monitor.isClosed()) {
    check(`all_clients_online_at_crash_${result.lifecycles.length}`, bots.length === 3 && bots.every(bot => !bot._client.ended))
    server.kill('SIGKILL')
    let timer
    try {
      await Promise.race([monitor.completion, new Promise((_, reject) => {
        timer = setTimeout(() => reject(new Error('Owned server did not exit after SIGKILL')), 10_000)
      })])
    } finally { clearTimeout(timer) }
    assert.equal(server.signalCode, 'SIGKILL')
    await sleep(200)
  }
  const errors = await cleanupBenchmarkResources(bots, server, monitor)
  if (server && monitor && !monitor.isClosed()) {
    server.kill('SIGKILL')
    await monitor.completion
  }
  if (server && !kill) assert.equal(server.exitCode, 0)
  assert.deepEqual(errors, [])
  bots = []; server = null; monitor = null
}

async function storageAccessChecks() {
  const original = readFileSync(groupPath)
  async function withLink(root, dangling, operation) {
    const target = root ? groupDirectory : groupPath, saved = join(directory, 'ecology-link-backup')
    renameSync(target, saved)
    try {
      symlinkSync(dangling ? join(directory, 'missing-ecology-target') : saved, target)
      await operation()
      assert.ok(lstatSync(target).isSymbolicLink())
      assert.ok(readFileSync(root ? join(saved, `${groupId}.eco`) : saved).equals(original))
    } finally { unlinkSync(target); renameSync(saved, target) }
  }
  for (const root of [true, false]) {
    for (const dangling of [false, true]) {
      const label = `storage_${root ? 'directory' : 'record'}_${dangling ? 'dangling' : 'readable'}_link`
      await withLink(root, dangling, async () => {
        for (const [index, text] of [[0, `step ${groupId} 0`], [0, `add ${groupId} ${players[2]}`],
          [0, `remove ${groupId} ${players[1]}`], [1, `leave ${groupId}`], [0, `disband ${groupId}`]])
          await command(index, text, '共享生态未保存，旧状态仍有效')
        check(`${label}_rejects_mutations`)
        await status(0, 0); await status(1, 0)
        await command(2, `status ${groupId}`, '你不是该共享生态组成员')
        check(`${label}_cached_state_and_roster_preserved`)
      })
      check(`${label}_target_bytes_preserved`, readFileSync(groupPath).equals(original))
    }
  }
  await checkpoint('storage_after_live_faults', 0)
  await stopServer()
  for (const [name, path] of [['directory', groupDirectory], ['record', groupPath]]) {
    const mode = statSync(path).mode & 0o777
    try {
      chmodSync(path, 0o000)
      assert.throws(() => readFileSync(groupPath), { code: 'EACCES' })
      await startServer(true); await stopServer()
    } finally { chmodSync(path, mode) }
    check(`storage_${name}_permission_failure_rejects_startup`, readFileSync(groupPath).equals(original))
  }
  for (const root of [true, false]) {
    for (const dangling of [false, true]) {
      await withLink(root, dangling, async () => { await startServer(true); await stopServer() })
      check(`storage_${root ? 'directory' : 'record'}_${dangling ? 'dangling' : 'readable'}_link_rejects_startup`,
        readFileSync(groupPath).equals(original))
    }
  }
  await startServer()
  await status(1, 0)
  const recovered = await checkpoint('storage_after_startup_faults', 0)
  check('storage_repairs_restore_exact_checkpoint', recovered.file_sha256 === sha(original))
}

async function workerChecks() {
  result.phase = 'P5 shared ecology storage worker, nonblocking availability and shutdown'
  result.scope = 'Three non-OP offline clients and a trusted console-only bounded storage delay fixture. '
    + 'Real filesystem commits, global heartbeats and availability probes, actual 30-second request expiry, '
    + 'normal shutdown during commit and restart. Synthetic delays do not establish target-hardware performance.'
  const consoleCommand = text => { appendFileSync(commandLog, `CONSOLE > ${text}\n`); server.stdin.write(text + '\n') }
  const observe = (name, value) => { checks[name] = Boolean(value); writeBenchmarkResult(resultPath, result) }
  const arm = async (label, delay) => {
    consoleCommand(`sharedworker arm ${label} ${delay}`)
    await until(() => output.includes(`SGSHAREDWORKER ARMED ${label}`), 'armed ' + label)
  }
  const initial = fileHash(groupPath)
  await arm('slow', 2_000)
  consoleCommand(`sharedworker step slow ${players[0]} ${groupId} 0`)
  await until(() => output.includes('SGSHAREDWORKER HELD slow'), 'slow storage entered')
  check('admitted_step_not_visible_before_commit', fileHash(groupPath) === initial
    && !output.includes('SGSHAREDWORKER REPLY slow'))
  consoleCommand('sharedworker heartbeat slow')
  consoleCommand('sharedworker available slow')
  await until(() => output.includes('SGSHAREDWORKER REPLY slow') && output.includes('SGSHAREDWORKER AVAILABLE slow'), 'slow commit reply')
  observe('slow_storage_uses_worker', output.includes('SGSHAREDWORKER HELD slow global=false thread=StarGenesis-shared-ecology-storage'))
  observe('global_heartbeat_during_storage', output.indexOf('SGSHAREDWORKER HEARTBEAT slow') < output.indexOf('SGSHAREDWORKER RELEASED slow'))
  observe('availability_probe_does_not_wait_for_storage', output.indexOf('SGSHAREDWORKER AVAILABLE slow') < output.indexOf('SGSHAREDWORKER RELEASED slow'))
  check('step_reply_on_global_scheduler', output.includes('SGSHAREDWORKER REPLY slow global=true | 共享生态已推进到第 1 步'))
  await checkpoint('first_step', 1)
  await openGroup(1)
  await arm('expiry', 31_500)
  consoleCommand(`sharedworker pair expiry ${players[0]} ${groupId} 1 ${players[1]}`)
  await until(() => output.includes('SGSHAREDWORKER HELD expiry'), 'expiry storage entered')
  consoleCommand('sharedworker heartbeat expiry')
  consoleCommand('sharedworker available expiry')
  const previous = bots[1].currentWindow
  await bots[1].clickWindow(47, 0, 0)
  await until(() => bots[1].messages.some(message => message.includes('只有共享生态组所有者可以解散')), 'member menu feedback during storage', 5_000)
  observe('menu_available_during_storage', bots[1].currentWindow === previous
    && !output.includes('SGSHAREDWORKER RELEASED expiry'))
  await until(() => output.includes('SGSHAREDWORKER REPLY expiry-second'), 'expired member change', 40_000)
  observe('expiry_storage_uses_worker', output.includes('SGSHAREDWORKER HELD expiry global=false thread=StarGenesis-shared-ecology-storage'))
  observe('global_heartbeat_during_expiry_wait', output.indexOf('SGSHAREDWORKER HEARTBEAT expiry') < output.indexOf('SGSHAREDWORKER RELEASED expiry'))
  check('admitted_step_completes_after_long_storage', output.includes('SGSHAREDWORKER REPLY expiry-first global=true | 共享生态已推进到第 2 步'))
  check('queued_member_removal_expires', output.includes('SGSHAREDWORKER REPLY expiry-second global=true | 共享生态请求在队列中已过期'))
  await checkpoint('after_expiry', 2)
  await arm('shutdown', 2_000)
  consoleCommand(`sharedworker step shutdown ${players[0]} ${groupId} 2`)
  await until(() => output.includes('SGSHAREDWORKER HELD shutdown'), 'shutdown storage entered')
  await stopServer()
  const stopped = decodeGroup()
  result.checkpoints.after_shutdown = stopped
  copyFileSync(groupPath, join(directory, 'checkpoints/after_shutdown.eco'))
  const log = readFileSync(serverLog, 'utf8')
  check('shutdown_waits_for_commit', log.indexOf('StarGenesis stopped cleanly') > log.indexOf('SGSHAREDWORKER RELEASED shutdown'))
  check('shutdown_suppresses_late_reply', !log.includes('SGSHAREDWORKER REPLY shutdown'))
  await startServer()
  const recovered = await checkpoint('recovered', 3)
  check('shutdown_commit_restored', recovered.file_sha256 === stopped.file_sha256)
  await command(0, `remove ${groupId} ${players[1]}`, '成员数 1/8')
  await unchangedCommand('removed_member_cannot_read', 1, `status ${groupId}`, '你不是该共享生态组成员')
  await command(0, `disband ${groupId}`, '共享生态组及其检查点已删除')
  check('delete_removes_record', !existsSync(groupPath))
  check('real_settlement_disabled', /allow-real-settlement:\s*false/.test(readFileSync(join(data, 'config.yml'), 'utf8')))
  await stopServer()
  check('two_normal_lifecycles', result.lifecycles.length === 2
    && result.lifecycles.every(run => run.ready && run.exit_code === 0 && run.signal === null))
  result.passed = Object.values(checks).every(Boolean)
  if (!result.passed) process.exitCode = 1
}

async function runScenario() {
  mkdirSync(data, { recursive: true })
  writeBenchmarkResult(resultPath, result)
  copyFileSync(pluginJar, join(directory, 'plugins', 'StarGenesis.jar'))
  copyFileSync(resolve(args.eula), join(directory, 'eula.txt'))
  for (const name of ['cache', 'libraries', 'versions']) cpSync(join(runtime, name), join(directory, name), { recursive: true })
  if (args['worker-only']) {
    const sources = resolve('scripts/fixtures/shared-worker'), classes = join(directory, 'worker-fixture-classes')
    mkdirSync(classes)
    const compile = spawnSync(join(dirname(java), 'javac'), ['--release', '21', '-proc:none', '-cp',
      [pluginJar, ...libraryJars(join(runtime, 'libraries'))].join(delimiter), '-d', classes,
      join(sources, 'SharedWorkerFixture.java'), join(sources, 'EcologyStorageGate.java')], { encoding: 'utf8' })
    assert.equal(compile.status, 0, compile.stderr)
    mkdirSync(join(classes, 'gate'))
    renameSync(join(classes, 'dev/stargenesis/paper/EcologyStorageGate.class'), join(classes, 'gate/EcologyStorageGate.bin'))
    copyFileSync(join(sources, 'plugin.yml'), join(classes, 'plugin.yml'))
    const fixture = join(directory, 'plugins/SgSharedWorkerFixture.jar')
    const archive = spawnSync(join(dirname(java), 'jar'), ['--create', '--file', fixture, '-C', classes, '.'], { encoding: 'utf8' })
    assert.equal(archive.status, 0, archive.stderr)
    result.worker_fixture = { jar_sha256: fileHash(fixture), sources: Object.fromEntries(
      ['SharedWorkerFixture.java', 'EcologyStorageGate.java', 'plugin.yml'].map(name => [name, fileHash(join(sources, name))])) }
  }
  if (args['input-admission']) {
    const sources = resolve('scripts/fixtures/arena-input'), classes = join(directory, 'input-fixture-classes')
    mkdirSync(classes)
    const compile = spawnSync(join(dirname(java), 'javac'), ['--release', '21', '-proc:none', '-cp',
      [pluginJar, ...libraryJars(join(runtime, 'libraries'))].join(delimiter), '-d', classes,
      join(sources, 'ArenaInputFixture.java')], { encoding: 'utf8' })
    assert.equal(compile.status, 0, compile.stderr)
    copyFileSync(join(sources, 'plugin.yml'), join(classes, 'plugin.yml'))
    const fixture = join(directory, 'plugins', 'SgArenaInputFixture.jar')
    const archive = spawnSync(join(dirname(java), 'jar'), ['--create', '--file', fixture, '-C', classes, '.'], { encoding: 'utf8' })
    assert.equal(archive.status, 0, archive.stderr)
    result.admission_fixture = { jar_sha256: fileHash(fixture), sources: Object.fromEntries(
      ['ArenaInputFixture.java', 'plugin.yml'].map(name => [name, fileHash(join(sources, name))])) }
    result.scope += ' Console-only trusted admission diagnostics mix command/menu calls and hold production actor quotas; '
      + 'real client commands and Inventory clicks verify rejection and continued interaction. Not a network flood.'
  }
  mkdirSync(join(directory, 'config'))
  copyFileSync(join(runtime, 'config', 'paper-global.yml'), join(directory, 'config', 'paper-global.yml'))
  const socket = net.createServer()
  await new Promise((resolvePromise, reject) => { socket.once('error', reject); socket.listen(0, '127.0.0.1', resolvePromise) })
  port = socket.address().port
  await new Promise(resolvePromise => socket.close(resolvePromise))
  writeFileSync(join(directory, 'server.properties'), [
    'server-ip=127.0.0.1', `server-port=${port}`, 'online-mode=false', 'enable-rcon=false',
    'view-distance=2', 'simulation-distance=2', 'spawn-protection=0', 'max-players=8',
    'level-type=minecraft:flat', 'generate-structures=false', 'max-tick-time=60000',
    'generator-settings={"layers":[{"block":"minecraft:bedrock","height":1}],"biome":"minecraft:plains"}', ''
  ].join('\n'))
  if (args.kind === 'folia') writeFileSync(join(directory, 'config', 'folia-global.yml'), '_version: 1\nthreaded-regions:\n  threads: 2\n')

  await startServer()
  const creation = await command(0, 'create', '组 ID ')
  groupId = creation.match(/组 ID ([0-9a-f-]{36})/)[1]
  groupPath = join(groupDirectory, `${groupId}.eco`)
  result.group_id = groupId
  check('players_are_not_operators', JSON.parse(readFileSync(join(directory, 'ops.json'), 'utf8')).length === 0)
  await command(0, `add ${groupId} ${players[1]}`, '成员数 2/8')
  const initial = await checkpoint('initial', 0)
  check('uuid_roster_and_v4_checkpoint_persist', initial.members.length === 2)
  if (args['worker-only']) return workerChecks()
  if (args['storage-access-checks']) await storageAccessChecks()
  await unchangedCommand('guest_cannot_read', 2, `status ${groupId}`, '你不是该共享生态组成员')
  await unchangedCommand('guest_cannot_step', 2, `step ${groupId} 0`, '你不是该共享生态组成员')
  await unchangedCommand('member_cannot_invite', 1, `add ${groupId} ${players[2]}`, 'Only the ecology group owner')
  await unchangedCommand('member_cannot_remove', 1, `remove ${groupId} ${players[0]}`, 'Only the ecology group owner')
  await unchangedCommand('member_cannot_disband', 1, `disband ${groupId}`, 'Only the ecology group owner')
  await unchangedCommand('owner_cannot_leave', 0, `leave ${groupId}`, 'Ecology group owner cannot leave')
  await unchangedCommand('owner_cannot_remove_self', 0, `remove ${groupId} ${players[0]}`, 'Ecology group owner cannot be removed')
  await unchangedCommand('missing_tick_rejected', 0, `step ${groupId}`, '<expected-tick>')
  await unchangedCommand('negative_tick_rejected', 0, `step ${groupId} -1`, '步数须为')
  await unchangedCommand('overflow_tick_rejected', 0, `step ${groupId} 9223372036854775808`, '步数须为')
  await unchangedCommand('future_tick_rejected', 0, `step ${groupId} 1`, '当前步数为 0')
  await openGroup(0)
  await openGroup(1)
  if (args['input-admission']) await inputAdmission()
  await clickStep(0, '第 1 步')
  if (args['input-admission']) check('ecology_same_menu_commits_after_quota_release')
  const first = await checkpoint('first_menu_step', 1)
  await clickStep(1, '当前步数为 1')
  check('stale_member_menu_does_not_advance', fileHash(groupPath) === first.file_sha256)
  await clickStep(1, '第 2 步')
  await status(0, 2)
  check('refreshed_member_menu_advances_once')
  if (args['query-refresh']) {
    const before = fileHash(groupPath)
    const current = await status(0, 2)
    check('status_button_reads_current_tick_and_hash', await clickStatus(0, '步数=2 |') === current)
    check('status_button_does_not_write_checkpoint', fileHash(groupPath) === before)
  }
  for (const bot of bots) if (bot.currentWindow) bot.closeWindow(bot.currentWindow)
  const beforeFault = await checkpoint('before_write_fault', 2)
  denyWrites()
  await unchangedCommand('failed_create_keeps_existing_state', 0, 'create', '共享生态未保存，旧状态仍有效')
  check('failed_create_does_not_leave_a_group_file', readdirSync(groupDirectory).filter(name => name.endsWith('.eco')).length === 1)
  await command(0, 'list', '已加入 1 个')
  check('failed_create_not_visible_in_memory')
  await unchangedCommand('failed_add_preserves_roster', 0, `add ${groupId} ${players[2]}`, '共享生态未保存，旧状态仍有效')
  await unchangedCommand('failed_add_does_not_grant_access', 2, `status ${groupId}`, '你不是该共享生态组成员')
  await unchangedCommand('failed_remove_preserves_roster', 0, `remove ${groupId} ${players[1]}`, '共享生态未保存，旧状态仍有效')
  await unchangedCommand('failed_leave_preserves_roster', 1, `leave ${groupId}`, '共享生态未保存，旧状态仍有效')
  await status(1, 2)
  check('failed_roster_changes_preserve_member_access')
  await unchangedCommand('failed_disband_preserves_group', 0, `disband ${groupId}`, '共享生态未保存，旧状态仍有效')
  const started = Date.now()
  let attempts = 0
  const logStart = output.length
  result.sustained_fault = { started_at: new Date(started).toISOString(), attempts: 0, elapsed_seconds: 0 }
  while (Date.now() - started < faultSeconds * 1000) {
    await command(attempts % 2, `step ${groupId} 2`, '共享生态未保存，旧状态仍有效')
    attempts++
    assert.equal(fileHash(groupPath), beforeFault.file_sha256)
    if (attempts % 10 === 0) await status(1, 2)
    result.sustained_fault.attempts = attempts
    result.sustained_fault.elapsed_seconds = (Date.now() - started) / 1000
    writeBenchmarkResult(resultPath, result)
    await sleep(600)
  }
  result.sustained_fault.failed_commits_logged = (output.slice(logStart).match(/Shared ecology state was not committed:/g) ?? []).length
  check('sustained_write_failures_preserve_exact_checkpoint', attempts >= 20
    && result.sustained_fault.failed_commits_logged >= attempts && fileHash(groupPath) === beforeFault.file_sha256)
  await status(0, 2)
  check('sustained_write_failures_preserve_visible_tick')
  await stopServer(true)
  // Keep the directory denied through restart to verify recovery only needs reads.
  await startServer()
  await status(1, 2)
  check('failed_steps_and_roster_changes_survive_crash_without_advancement', fileHash(groupPath) === beforeFault.file_sha256)
  await unchangedCommand('fault_still_active_after_restart', 1, `step ${groupId} 2`, '共享生态未保存，旧状态仍有效')
  restoreWrites()
  await command(1, `step ${groupId} 2`, '第 3 步')
  const recovered = await checkpoint('recovered_step', 3)
  check('same_tick_retry_commits_after_repair', recovered.state_hash !== beforeFault.state_hash)
  await unchangedCommand('committed_tick_retry_cannot_advance', 0, `step ${groupId} 2`, '当前步数为 3')

  // Do not consume a success response as a precondition for this crash.
  const bot = bots[1]
  const delay = 1100 - (Date.now() - (bot.lastCommandAt ?? 0))
  if (delay > 0) await sleep(delay)
  appendFileSync(commandLog, `${bot.username} > step ${groupId} 3 (response not used)\n`)
  bot.chat(`/genesis ecosystem share step ${groupId} 3`)
  await until(() => fileHash(groupPath) !== recovered.file_sha256, 'durable step before response reconciliation')
  const withoutResponse = decodeGroup()
  result.checkpoints.before_response_reconciliation = withoutResponse
  copyFileSync(groupPath, join(directory, 'checkpoints', 'before_response_reconciliation.eco'))
  await stopServer(true)
  await startServer()
  const reconciled = await checkpoint('response_reconciled', 4)
  check('committed_step_survives_crash_before_using_response', reconciled.file_sha256 === withoutResponse.file_sha256)
  await unchangedCommand('replay_after_crash_does_not_advance', 1, `step ${groupId} 3`, '当前步数为 4')
  if (args['query-refresh']) await openGroup(1)
  await command(0, `remove ${groupId} ${players[1]}`, '成员数 1/8')
  const removed = await checkpoint('member_removed', 4, [players[0]])
  check('roster_change_preserves_ecology', removed.ecology_sha256 === reconciled.ecology_sha256)
  if (args['query-refresh']) {
    await clickStatus(1, '你不是该共享生态组成员')
    check('removed_member_status_returns_to_group_list', !bots[1].currentWindow.slots[24])
    check('removed_member_status_preserves_checkpoint', fileHash(groupPath) === removed.file_sha256)
  }
  await stopServer(true)
  await startServer()
  await status(0, 4, 1)
  check('roster_removal_survives_crash', fileHash(groupPath) === removed.file_sha256)
  await unchangedCommand('removed_member_cannot_read_after_restart', 1, `status ${groupId}`, '你不是该共享生态组成员')
  await unchangedCommand('removed_member_cannot_step_after_restart', 1, `step ${groupId} 4`, '你不是该共享生态组成员')
  await command(0, `add ${groupId} ${players[1]}`, '成员数 2/8')
  await status(1, 4)
  check('owner_can_restore_member_access')
  for (let tick = 4; tick < 16; tick++) {
    await command(tick % 2, `step ${groupId} ${tick}`, `第 ${tick + 1} 步`)
    const committed = fileHash(groupPath)
    await command((tick + 1) % 2, `step ${groupId} ${tick}`, `当前步数为 ${tick + 1}`)
    assert.equal(fileHash(groupPath), committed)
  }
  await checkpoint('final_steps', 16)
  await status(1, 16)
  check('alternating_members_and_replays_advance_exactly_twelve_steps')
  await command(1, `leave ${groupId}`, '你已离开')
  await unchangedCommand('successful_leave_revokes_access', 1, `status ${groupId}`, '你不是该共享生态组成员')
  if (args['query-refresh']) await openGroup(0)
  denyWrites()
  await unchangedCommand('failed_delete_preserves_group_after_restarts', 0, `disband ${groupId}`, '共享生态未保存，旧状态仍有效')
  await status(0, 16, 1)
  const beforeHiddenDelete = fileHash(groupPath)
  chmodSync(groupDirectory, 0o000)
  assert.throws(() => readFileSync(groupPath), { code: 'EACCES' })
  await command(0, `disband ${groupId}`, '共享生态未保存，旧状态仍有效')
  await status(0, 16, 1)
  restoreWrites()
  check('unsearchable_directory_does_not_fake_successful_deletion', fileHash(groupPath) === beforeHiddenDelete)
  await command(0, `disband ${groupId}`, '共享生态组及其检查点已删除')
  check('delete_retry_removes_file', !existsSync(groupPath))
  if (args['query-refresh']) {
    await clickStatus(0, '共享生态组不存在')
    check('deleted_group_status_returns_to_group_list', !bots[0].currentWindow.slots[24])
    check('status_does_not_recreate_deleted_group', !existsSync(groupPath))
  }
  await stopServer(true)
  await startServer()
  await command(0, 'list', '你还没有加入')
  await command(0, `status ${groupId}`, '共享生态组不存在')
  check('deleted_group_stays_deleted_after_crash', !existsSync(groupPath))
  check('no_temporary_files_left', readdirSync(groupDirectory).length === 0)
  check('real_settlement_disabled', /allow-real-settlement:\s*false/.test(readFileSync(join(data, 'config.yml'), 'utf8')))
  await stopServer()
  const ready = result.lifecycles.filter(run => run.ready), rejected = result.lifecycles.filter(run => run.plugin_rejected)
  check('expected_lifecycles_completed', result.lifecycles.length === (args['storage-access-checks'] ? 12 : 5)
    && ready.length === (args['storage-access-checks'] ? 6 : 5)
    && rejected.length === (args['storage-access-checks'] ? 6 : 0)
    && rejected.every(run => run.exit_code === 0 && !run.signal)
    && ready.slice(-5, -1).every(run => run.signal === 'SIGKILL') && ready.at(-1).exit_code === 0
    && (!args['storage-access-checks'] || ready[0].exit_code === 0))
  result.passed = Object.values(checks).every(Boolean)
}

try {
  await runScenario()
} catch (error) {
  result.error = error.stack ?? String(error)
  process.exitCode = 1
} finally {
  try { restoreWrites() } catch (error) { result.cleanup_error = String(error); result.passed = false; process.exitCode = 1 }
  try { await stopServer() } catch (error) { result.cleanup_error = String(error); result.passed = false; process.exitCode = 1 }
  result.lifecycle = 'completed'; result.completed_at = new Date().toISOString()
  result.server_log_sha256 = existsSync(serverLog) ? fileHash(serverLog) : null
  result.command_log_sha256 = existsSync(commandLog) ? fileHash(commandLog) : null
  writeBenchmarkResult(resultPath, result)
  console.log(JSON.stringify({ passed: result.passed, checks: Object.keys(checks).length, result: resultPath,
    error: result.error, cleanup_error: result.cleanup_error }, null, 2))
}

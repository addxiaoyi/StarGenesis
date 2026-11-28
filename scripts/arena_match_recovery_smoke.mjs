/** Real room commands, denied commits, timeout retries, and crashes of only the owned test JVM. */
import assert from 'node:assert/strict'
import { spawn, spawnSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { appendFileSync, chmodSync, copyFileSync, cpSync, existsSync, lstatSync, mkdirSync,
  readFileSync, readdirSync, renameSync, statSync, symlinkSync, unlinkSync, writeFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import net from 'node:net'
import { dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { parseArgs } from 'node:util'
import { captureBenchmarkServerIo, cleanupBenchmarkResources, monitorBenchmarkBot,
  waitForBenchmarkBot, writeBenchmarkResult } from './server_benchmark.mjs'
import { offlinePlayerUuid } from './protocol_proxy_smoke_helpers.mjs'

const { values: args } = parseArgs({ options: {
  kind: { type: 'string' }, java: { type: 'string', default: 'java' },
  'server-jar': { type: 'string' }, 'plugin-jar': { type: 'string' },
  'runtime-directory': { type: 'string' }, directory: { type: 'string' },
  result: { type: 'string' }, eula: { type: 'string' },
  'admission-checks': { type: 'boolean', default: false },
  'storage-access-checks': { type: 'boolean', default: false },
  'lobby-retry-only': { type: 'boolean', default: false },
  'worker-only': { type: 'boolean', default: false },
  'client-module-directory': { type: 'string', default: '.work/arena-e2e' }, help: { type: 'boolean' }
} })
if (args.help) {
  console.log('node scripts/arena_match_recovery_smoke.mjs --kind paper|folia --java JAVA '
    + '--server-jar JAR --plugin-jar JAR --runtime-directory BOOTSTRAPPED_DIR '
    + '--directory EMPTY_DIR --result JSON --eula ACCEPTED_FILE [--client-module-directory DIR] [--admission-checks] [--storage-access-checks] [--lobby-retry-only | --worker-only]')
  process.exit(0)
}
for (const name of ['kind', 'server-jar', 'plugin-jar', 'runtime-directory', 'directory', 'result', 'eula'])
  assert.ok(args[name], `Missing --${name}`)
assert.ok(['paper', 'folia'].includes(args.kind))
assert.ok(!args['lobby-retry-only'] || (!args['admission-checks'] && !args['storage-access-checks']),
  'The lobby retry scenario runs separately from admission and storage-access scenarios')
assert.ok(!args['worker-only'] || (!args['admission-checks'] && !args['storage-access-checks'] && !args['lobby-retry-only']),
  'The storage-worker scenario runs separately')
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
const roomDirectory = join(data, 'arena-matches')
const serverLog = join(directory, 'server.log')
const commandLog = join(directory, 'commands.log')
const { createBot } = createRequire(join(resolve(args['client-module-directory']), 'package.json'))('mineflayer')
const sha = bytes => createHash('sha256').update(bytes).digest('hex')
const fileHash = path => sha(readFileSync(path))
const names = ['SgMatchHost', 'SgMatchRed', 'SgMatchBlue', 'SgMatchPeer', 'SgMatchWatch']
const players = names.map(offlinePlayerUuid)
const slots = ['red:1', 'red:2', 'blue:1', 'blue:2']
const releaseHash = '1d8da37a1ee1155b5dbabb14f5b281cbf1f09de2f74cf136141ea4c3bd9e4ada'
const version = spawnSync(java, ['-version'], { encoding: 'utf8' })
assert.equal(version.status, 0)
const checks = {}
const result = {
  phase: 'P8 room commit boundaries and input authorization', kind: args.kind,
  lifecycle: 'running', passed: false, started_at: new Date().toISOString(), checks, lifecycles: [],
  plugin_sha256: fileHash(pluginJar), server_sha256: fileHash(serverJar),
  script_sha256: fileHash(fileURLToPath(import.meta.url)), java: `${version.stdout}${version.stderr}`.trim(),
  players, checkpoints: {},
  scope: 'Five offline Minecraft clients on a shared local host. Real commands create and mutate a room '
    + 'using the bundled published ruleset. POSIX directory write denial covers pending actions, complete '
    + 'turns, repeated timeout commits and deletion. Three SIGKILLs target only the owned JVM. '
    + 'No human, machine power-loss, isolated-performance, cross-server or complete anti-cheat acceptance.'
}
let server, monitor, port, roomId, roomPath, output = '', bots = [], closing = false, asynchronousFailure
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
  appendFileSync(commandLog, `${bot.username} > /genesis arena ${commandText}\n`)
  bot.chat(`/genesis arena ${commandText}`)
  const matches = typeof expected === 'function' ? expected : message => message.includes(expected)
  await until(() => bot.messages.slice(start).some(matches), commandText)
  return bot.messages.slice(start).find(matches)
}
async function status(tick, pending) {
  return command(4, `match ${roomId}`, message => message.includes(`tick ${tick}/`) && message.includes(`动作 ${pending}/4`))
}
async function unchangedCommand(name, index, commandText, expected) {
  const before = fileHash(roomPath)
  await command(index, commandText, expected)
  check(name, fileHash(roomPath) === before)
}
function denyWrites() {
  permissions.set(roomDirectory, statSync(roomDirectory).mode & 0o777)
  chmodSync(roomDirectory, 0o555)
  assert.throws(() => writeFileSync(join(roomDirectory, 'write-probe.tmp'), ''), { code: 'EACCES' })
}
function restoreWrites() {
  for (const [path, mode] of permissions) chmodSync(path, mode)
  permissions.clear()
}
function decodeRoom() {
  const encoded = readFileSync(roomPath)
  const payload = encoded.subarray(0, -32)
  assert.equal(sha(payload), encoded.subarray(-32).toString('hex'))
  let offset = 0
  const take = count => { assert.ok(offset + count <= payload.length); const bytes = payload.subarray(offset, offset + count); offset += count; return bytes }
  const int = () => take(4).readInt32BE()
  const byte = () => take(1)[0]
  const long = () => Number(take(8).readBigInt64BE())
  const utf = () => take(take(2).readUInt16BE()).toString('utf8') // IDs and versions are ASCII.
  const uuid = () => take(16).toString('hex').replace(/(.{8})(.{4})(.{4})(.{4})(.{12})/, '$1-$2-$3-$4-$5')
  const format = int()
  assert.ok(format === 1 || format === 2)
  assert.equal(uuid(), roomId)
  assert.equal(uuid(), players[0])
  assert.equal(utf(), 'genesis:arena_ruleset')
  assert.equal(utf(), '1.1.0')
  assert.equal(take(32).toString('hex'), releaseHash)
  const started = byte() === 1
  const seats = {}, pending = {}, positions = {}, points = {}
  for (let count = byte(); count > 0; count--) seats[utf()] = uuid()
  for (let count = byte(); count > 0; count--) pending[utf()] = byte()
  const tick = long()
  const stateHash = take(32).toString('hex')
  for (let count = byte(); count > 0; count--) positions[utf()] = [int(), int()]
  for (let count = byte(); count > 0; count--) points[utf()] = long()
  const revision = format === 2 ? long() : 0
  assert.equal(offset, payload.length)
  return { file_sha256: sha(encoded), format, revision, started, seats, pending, tick, stateHash, positions, points }
}
function checkpoint(name, tick, pending) {
  const decoded = decodeRoom()
  assert.equal(decoded.tick, tick)
  assert.deepEqual(Object.keys(decoded.pending).sort(), [...pending].sort())
  assert.deepEqual(decoded.seats, Object.fromEntries(slots.map((slot, index) => [slot, players[index]])))
  result.checkpoints[name] = decoded
  const snapshots = join(directory, 'room-checkpoints')
  mkdirSync(snapshots, { recursive: true })
  copyFileSync(roomPath, join(snapshots, `${name}.match`))
  return decoded
}
async function storageAccessChecks() {
  const original = fileHash(roomPath)
  const lobbyStatus = () => command(4, `match ${roomId}`, message => message.includes('tick 0/')
    && message.includes('revision 4') && message.includes('你的待提交动作 无'))
  const faults = []
  result.storage_access = { original_checkpoint: original, faults }
  for (const [name, path, mode] of [['room-directory', roomDirectory, 0o600], ['room-file', roomPath, 0o000]]) {
    await stopServer()
    permissions.set(path, statSync(path).mode & 0o777)
    chmodSync(path, mode)
    try {
      assert.throws(() => readFileSync(roomPath), { code: 'EACCES' })
      await startServer()
      await until(() => output.includes('Cannot restore arena rooms:'), `${name} restoration rejected`)
      for (const [operation, text] of [['list', 'rooms'], ['start', `ready ${roomId}`], ['delete', `stop ${roomId}`]]) {
        await command(0, text, '竞技房间未能恢复')
        check(`storage_${name}_${operation}_rejected`)
      }
      await stopServer()
    } finally { restoreWrites() }
    check(`storage_${name}_preserves_checkpoint`, fileHash(roomPath) === original
      && readdirSync(roomDirectory).filter(name => name.endsWith('.match')).length === 1)
    await startServer()
    await lobbyStatus()
    const repaired = checkpoint(`storage_${name}_repaired`, 0, [])
    check(`storage_${name}_repair_restores_exact_lobby`, repaired.file_sha256 === original && !repaired.started)
    faults.push({ name, mode: mode.toString(8), checkpoint_after: repaired.file_sha256 })
  }
  const saved = join(directory, 'original-room.saved')
  for (const dangling of [false, true]) {
    const name = dangling ? 'dangling-link' : 'readable-link'
    renameSync(roomPath, saved)
    try {
      symlinkSync(dangling ? join(directory, 'missing-room') : saved, roomPath)
      await command(0, `ready ${roomId}`, '竞技房间未保存，旧状态仍有效')
      await command(0, `stop ${roomId}`, '竞技房间未保存，旧状态仍有效')
      await lobbyStatus()
      check(`storage_${name}_start_and_delete_rejected`, lstatSync(roomPath).isSymbolicLink()
        && fileHash(saved) === original)
    } finally {
      unlinkSync(roomPath)
      renameSync(saved, roomPath)
    }
    const repaired = checkpoint(`storage_${name}_repaired`, 0, [])
    check(`storage_${name}_preserves_exact_lobby`, repaired.file_sha256 === original && !repaired.started)
  }
  const savedDirectory = join(directory, 'original-rooms.saved')
  for (const dangling of [false, true]) {
    const name = dangling ? 'dangling-directory-link' : 'readable-directory-link'
    renameSync(roomDirectory, savedDirectory)
    try {
      symlinkSync(dangling ? join(directory, 'missing-rooms') : savedDirectory, roomDirectory)
      await command(0, `stop ${roomId}`, '竞技房间未保存，旧状态仍有效')
      await command(0, `leave ${roomId}`, '竞技房间未保存，旧状态仍有效')
      await lobbyStatus()
      check(`storage_${name}_stop_and_host_leave_rejected`, lstatSync(roomDirectory).isSymbolicLink()
        && fileHash(join(savedDirectory, `${roomId}.match`)) === original)
    } finally { unlinkSync(roomDirectory); renameSync(savedDirectory, roomDirectory) }
    const repaired = checkpoint(`storage_${name}_repaired`, 0, [])
    check(`storage_${name}_preserves_exact_lobby`, repaired.file_sha256 === original && !repaired.started)
  }
}
async function startServer() {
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
    check(`all_clients_online_at_crash_${result.lifecycles.length}`, bots.length === 5 && bots.every(bot => !bot._client.ended))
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

async function lobbyRetryChecks() {
  result.phase = 'P8 idempotent lobby joins and durable seat changes'
  result.scope = 'Five offline Minecraft clients on a shared local host. Production commands test same-seat joins, '
    + 'POSIX write denial, seat changes, normal restart, roster locking and repeated actions. Two normal server exits; '
    + 'no injected fixture plugin, SIGKILL, cross-server, cluster, human or dedicated-hardware acceptance.'
  result.join_retries = []
  const metadata = () => {
    const stat = statSync(roomPath, { bigint: true })
    return Object.fromEntries(['ino', 'size', 'mode', 'mtimeNs', 'ctimeNs'].map(key => [key, String(stat[key])]))
  }
  const save = name => {
    const decoded = decodeRoom()
    result.checkpoints[name] = decoded
    mkdirSync(join(directory, 'room-checkpoints'), { recursive: true })
    copyFileSync(roomPath, join(directory, 'room-checkpoints', `${name}.match`))
    return decoded
  }
  const retry = async (name, index, verb, success) => {
    const before = { metadata: metadata(), sha256: fileHash(roomPath) }
    const response = await command(index, `${verb} ${roomId} ${verb === 'join' ? slots[index] : '0 wait'}`,
      message => message.includes(success) || message.includes('竞技房间未保存，旧状态仍有效'))
    const after = { metadata: metadata(), sha256: fileHash(roomPath) }
    result.join_retries.push({ name, before, after, response })
    // Collect baseline behavior failures so the entire scenario can still be inspected.
    checks[name] = response.includes(success) && JSON.stringify(before) === JSON.stringify(after)
    writeBenchmarkResult(resultPath, result)
  }
  await command(0, `join ${roomId} red:1`, '已加入竞技房间')
  await command(1, `join ${roomId} red:2`, '已加入竞技房间')
  const lobby = save('lobby')
  check('initial_two_seats_revision', lobby.revision === 2 && !lobby.started && Object.keys(lobby.seats).length === 2)
  await retry('host_same_seat_does_not_rewrite', 0, 'join', '已加入竞技房间')
  await retry('member_same_seat_does_not_rewrite', 1, 'join', '已加入竞技房间')
  save('after_normal_retries')
  denyWrites()
  try {
    await retry('host_same_seat_succeeds_when_writes_denied', 0, 'join', '已加入竞技房间')
    await retry('member_same_seat_succeeds_when_writes_denied', 1, 'join', '已加入竞技房间')
    await unchangedCommand('occupied_seat_still_rejected', 0, `join ${roomId} red:2`, 'Slot is already taken')
    await unchangedCommand('unknown_seat_still_rejected', 0, `join ${roomId} red:9`, 'Unknown slot')
    await unchangedCommand('changed_seat_requires_storage', 0, `join ${roomId} blue:1`, '竞技房间未保存，旧状态仍有效')
    await command(0, `match ${roomId}`, message => message.includes('你的座位 red:1') && message.includes('revision 2'))
    check('failed_seat_change_keeps_memory_and_disk', save('after_denied_move').file_sha256 === lobby.file_sha256)
  } finally { restoreWrites() }
  await command(0, `join ${roomId} blue:1`, '已加入竞技房间')
  const moved = save('moved')
  check('seat_change_commits_once', moved.revision === 3 && moved.seats['blue:1'] === players[0]
    && !('red:1' in moved.seats) && Object.keys(moved.seats).length === 2 && moved.stateHash === lobby.stateHash)
  await stopServer()
  await startServer()
  await command(0, `match ${roomId}`, message => message.includes('你的座位 blue:1') && message.includes('revision 3'))
  check('seat_change_survives_normal_restart', save('recovered').file_sha256 === moved.file_sha256)
  // The second player's unchanged seat also proves retries use the restored lobby.
  denyWrites()
  try { await retry('restored_same_seat_succeeds_when_writes_denied', 1, 'join', '已加入竞技房间') }
  finally { restoreWrites() }
  save('after_recovered_retry')
  await command(0, `join ${roomId} red:1`, '已加入竞技房间')
  for (let index = 2; index < 4; index++) await command(index, `join ${roomId} ${slots[index]}`, '已加入竞技房间')
  check('roster_fills_without_duplicate_uuid', checkpoint('full_lobby', 0, []).revision === 6)
  await command(0, `ready ${roomId}`, '竞技对局开始')
  check('start_commits_once', checkpoint('started', 0, []).revision === 7)
  await unchangedCommand('same_seat_cannot_bypass_started_lock', 0, `join ${roomId} red:1`, 'The roster is locked after the match starts')
  await unchangedCommand('duplicate_start_still_rejected', 0, `ready ${roomId}`, 'The roster is locked after the match starts')
  await command(0, `act ${roomId} 0 wait`, '已提交本回合动作 1/4')
  const pending = checkpoint('pending', 0, ['red:1'])
  check('first_action_commits_once', pending.revision === 8)
  denyWrites()
  try {
    await retry('same_action_still_succeeds_without_rewrite', 0, 'act', '已提交本回合动作 1/4')
    await unchangedCommand('conflicting_action_still_rejected', 0, `act ${roomId} 0 east`, 'An action is already locked')
  } finally { restoreWrites() }
  check('pending_action_preserved', checkpoint('after_action_retry', 0, ['red:1']).file_sha256 === pending.file_sha256)
  await command(0, `stop ${roomId}`, '竞技房间已停止并删除')
  check('stop_removes_checkpoint', !existsSync(roomPath))
  await command(4, `match ${roomId}`, '找不到该竞技房间')
  check('stop_removes_memory')
  check('real_settlement_disabled', /allow-real-settlement:\s*false/.test(readFileSync(join(data, 'config.yml'), 'utf8')))
  await stopServer()
  check('two_normal_lifecycles_completed', result.lifecycles.length === 2
    && result.lifecycles.every(run => run.ready && run.exit_code === 0 && run.signal === null))
  result.passed = Object.values(checks).every(Boolean)
  if (!result.passed) process.exitCode = 1
}

async function workerChecks() {
  result.phase = 'P8 arena storage worker isolation, expiry and shutdown'
  result.scope = 'Five offline clients, an isolated console-only storage-delay fixture, real filesystem commits and '
    + 'global scheduler heartbeats. Delays are synthetic and bounded to 31.5 seconds. No target-hardware performance '
    + 'or physical fault acceptance. One normal stop during an admitted seat change and one normal restart/stop.'
  const save = name => {
    const decoded = decodeRoom()
    result.checkpoints[name] = decoded
    mkdirSync(join(directory, 'room-checkpoints'), { recursive: true })
    copyFileSync(roomPath, join(directory, 'room-checkpoints', `${name}.match`))
    return decoded
  }
  const consoleCommand = text => { appendFileSync(commandLog, `CONSOLE > ${text}\n`); server.stdin.write(text + '\n') }
  const observe = (name, value) => { checks[name] = Boolean(value); writeBenchmarkResult(resultPath, result) }
  const arm = async (label, millis) => {
    consoleCommand(`arenaworker arm ${label} ${millis}`)
    await until(() => output.includes(`SGARENAWORKER ARMED ${label}`), 'armed ' + label)
  }
  const created = save('created')
  await arm('slow', 2_000)
  consoleCommand(`arenaworker join slow ${roomId} ${players[0]} red:1`)
  await until(() => output.includes('SGARENAWORKER HELD slow'), 'slow storage entered')
  check('admitted_change_not_visible_before_commit', fileHash(roomPath) === created.file_sha256
    && !output.includes('SGARENAWORKER REPLY slow'))
  consoleCommand('arenaworker heartbeat slow')
  await until(() => output.includes('SGARENAWORKER REPLY slow') && output.includes('SGARENAWORKER HEARTBEAT slow'), 'slow commit reply')
  observe('slow_storage_uses_worker', output.includes('SGARENAWORKER HELD slow global=false thread=StarGenesis-arena-storage'))
  observe('global_heartbeat_runs_during_slow_storage', output.indexOf('SGARENAWORKER HEARTBEAT slow') < output.indexOf('SGARENAWORKER RELEASED slow'))
  check('slow_commit_reply_uses_global_scheduler', output.includes('SGARENAWORKER REPLY slow global=true | 已加入竞技房间'))
  check('slow_commit_applies_once', save('first_join').revision === 1)
  await arm('expiry', 31_500)
  consoleCommand(`arenaworker pair expiry ${roomId} ${players[1]} red:2 ${players[0]} blue:1`)
  await until(() => output.includes('SGARENAWORKER HELD expiry'), 'expiry storage entered')
  consoleCommand('arenaworker heartbeat expiry')
  await until(() => output.includes('SGARENAWORKER REPLY expiry-second'), 'expired queued join', 40_000)
  observe('expiry_storage_uses_worker', output.includes('SGARENAWORKER HELD expiry global=false thread=StarGenesis-arena-storage'))
  observe('global_heartbeat_runs_during_expiry_wait', output.indexOf('SGARENAWORKER HEARTBEAT expiry') < output.indexOf('SGARENAWORKER RELEASED expiry')
    && output.includes('SGARENAWORKER HEARTBEAT expiry global=true'))
  check('admitted_change_finishes_after_long_storage', output.includes('SGARENAWORKER REPLY expiry-first global=true | 已加入竞技房间'))
  check('queued_change_expires_before_mutation', output.includes('SGARENAWORKER REPLY expiry-second global=true | 竞技请求在队列中已过期'))
  const expired = save('after_expiry')
  check('expiry_preserves_first_commit_and_original_host_seat', expired.revision === 2 && expired.seats['red:1'] === players[0]
    && expired.seats['red:2'] === players[1] && !('blue:1' in expired.seats))
  await arm('shutdown', 2_000)
  consoleCommand(`arenaworker join shutdown ${roomId} ${players[0]} blue:1`)
  await until(() => output.includes('SGARENAWORKER HELD shutdown'), 'shutdown storage entered')
  await stopServer()
  const stopped = save('after_shutdown')
  check('shutdown_waits_for_committed_seat', stopped.revision === 3 && stopped.seats['blue:1'] === players[0] && !('red:1' in stopped.seats))
  const log = readFileSync(serverLog, 'utf8')
  check('clean_shutdown_follows_storage_release', log.indexOf('StarGenesis stopped cleanly') > log.indexOf('SGARENAWORKER RELEASED shutdown'))
  observe('shutdown_suppresses_late_reply', !log.includes('SGARENAWORKER REPLY shutdown'))
  await startServer()
  await command(0, `match ${roomId}`, message => message.includes('你的座位 blue:1') && message.includes('revision 3'))
  check('shutdown_commit_restores_on_its_worker', save('recovered').file_sha256 === stopped.file_sha256)
  await command(0, `stop ${roomId}`, '竞技房间已停止并删除')
  check('delete_removes_record', !existsSync(roomPath))
  check('real_settlement_disabled', /allow-real-settlement:\s*false/.test(readFileSync(join(data, 'config.yml'), 'utf8')))
  await stopServer()
  check('two_normal_lifecycles_completed', result.lifecycles.length === 2
    && result.lifecycles.every(run => run.ready && run.exit_code === 0 && run.signal === null))
  result.passed = Object.values(checks).every(Boolean)
  if (!result.passed) process.exitCode = 1
}

async function runScenario() {
  mkdirSync(data, { recursive: true })
  writeBenchmarkResult(resultPath, result)
  copyFileSync(pluginJar, join(directory, 'plugins', 'StarGenesis.jar'))
  if (args['worker-only']) {
    const sources = fileURLToPath(new URL('./fixtures/arena-worker/', import.meta.url))
    const classes = join(directory, 'worker-fixture-classes')
    mkdirSync(classes)
    const libraries = []
    function jars(path) {
      for (const entry of readdirSync(path, { withFileTypes: true })) {
        const child = join(path, entry.name)
        if (entry.isDirectory()) jars(child)
        else if (entry.name.endsWith('.jar')) libraries.push(child)
      }
    }
    jars(join(runtime, 'libraries'))
    const compile = spawnSync(join(dirname(java), 'javac'), ['--release', '21', '-proc:none', '-cp',
      [pluginJar, ...libraries].join(':'), '-d', classes, join(sources, 'ArenaWorkerFixture.java'),
      join(sources, 'ArenaStorageGate.java')], { encoding: 'utf8' })
    assert.equal(compile.status, 0, compile.stderr)
    mkdirSync(join(classes, 'gate'))
    renameSync(join(classes, 'dev/stargenesis/paper/ArenaStorageGate.class'), join(classes, 'gate/ArenaStorageGate.bin'))
    copyFileSync(join(sources, 'plugin.yml'), join(classes, 'plugin.yml'))
    const fixture = join(directory, 'plugins/SgArenaWorkerFixture.jar')
    const archive = spawnSync(join(dirname(java), 'jar'), ['--create', '--file', fixture, '-C', classes, '.'], { encoding: 'utf8' })
    assert.equal(archive.status, 0, archive.stderr)
    result.worker_fixture = { jar_sha256: fileHash(fixture), sources: Object.fromEntries(
      ['ArenaStorageGate.java', 'ArenaWorkerFixture.java', 'plugin.yml'].map(name => [name, fileHash(join(sources, name))])) }
  }
  if (args['admission-checks']) {
    const sources = fileURLToPath(new URL('./fixtures/arena-input/', import.meta.url))
    const classes = join(directory, 'input-fixture-classes')
    mkdirSync(classes)
    const libraries = []
    function jars(path) {
      for (const entry of readdirSync(path, { withFileTypes: true })) {
        const child = join(path, entry.name)
        if (entry.isDirectory()) jars(child)
        else if (entry.name.endsWith('.jar')) libraries.push(child)
      }
    }
    jars(join(runtime, 'libraries'))
    const compile = spawnSync(join(dirname(java), 'javac'), ['--release', '21', '-proc:none', '-cp',
      [pluginJar, ...libraries].join(process.platform === 'win32' ? ';' : ':'), '-d', classes,
      join(sources, 'ArenaInputFixture.java')], { encoding: 'utf8' })
    assert.equal(compile.status, 0, compile.stderr)
    copyFileSync(join(sources, 'plugin.yml'), join(classes, 'plugin.yml'))
    const fixture = join(directory, 'plugins', 'SgArenaInputFixture.jar')
    const archive = spawnSync(join(dirname(java), 'jar'), ['--create', '--file', fixture, '-C', classes, '.'], { encoding: 'utf8' })
    assert.equal(archive.status, 0, archive.stderr)
    result.admission_fixture = { jar_sha256: fileHash(fixture), sources: Object.fromEntries(
      ['ArenaInputFixture.java', 'plugin.yml'].map(name => [name, fileHash(join(sources, name))])) }
    result.scope += ' Admission checks use a console-only trusted diagnostic plugin to call the production service '
      + 'before the next scheduler tick; this bypasses Minecraft chat throttling without changing it.'
  }
  copyFileSync(resolve(args.eula), join(directory, 'eula.txt'))
  for (const name of ['cache', 'libraries', 'versions']) cpSync(join(runtime, name), join(directory, name), { recursive: true })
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
  const creation = await command(0, 'play genesis:arena_ruleset 1.1.0', '竞技房间已创建')
  roomId = creation.match(/竞技房间已创建 ([0-9a-f-]{36})/)[1]
  roomPath = join(roomDirectory, `${roomId}.match`)
  result.room_id = roomId
  if (args['lobby-retry-only']) return lobbyRetryChecks()
  if (args['worker-only']) return workerChecks()
  await unchangedCommand('incomplete_roster_cannot_start', 0, `ready ${roomId}`, 'All slots, including one for the host, must be filled')
  for (let index = 0; index < slots.length; index++) await command(index, `join ${roomId} ${slots[index]}`, '已加入竞技房间')
  check('uuid_seats_and_published_release_persist', checkpoint('lobby', 0, []).started === false)
  await unchangedCommand('occupied_seat_rejected', 4, `join ${roomId} red:1`, 'Slot is already taken')
  await unchangedCommand('non_host_start_rejected', 1, `ready ${roomId}`, 'Only the match host can do this')
  await unchangedCommand('non_host_kick_rejected', 4, `kick ${roomId} ${players[1]}`, 'Only the match host can do this')
  if (args['storage-access-checks']) {
    result.scope += ' Read-access checks restart with an unsearchable room directory or unreadable record, '
      + 'reject list/start/delete until repaired, and preserve the exact lobby. Live readable/dangling record '
      + 'symlinks reject start and delete without replacing the original. Live readable/dangling room-directory '
      + 'links reject stop and host leave while preserving the target checkpoint and cached room. Parent-directory false absence '
      + 'and the gateway migration guard are covered by a separate local probe, not these server startups.'
    await storageAccessChecks()
  }
  denyWrites()
  try { await unchangedCommand('failed_start_preserves_lobby', 0, `ready ${roomId}`, '竞技房间未保存，旧状态仍有效') }
  finally { restoreWrites() }
  await command(0, `ready ${roomId}`, '竞技对局开始')
  check('retry_starts_room', checkpoint('started', 0, []).started)
  if (args['admission-checks']) {
    const before = fileHash(roomPath), start = output.length
    server.stdin.write(`arenainputfixture ${roomId} ${players[0]} ${players[4]} 0\n`)
    await until(() => (output.slice(start).match(/SGINPUT [a-z-]+(?:-\d)? \|/g) ?? []).length === 8,
      'production admission checks')
    const responses = output.slice(start)
    check('admission_four_queued_queries_complete', [0, 1, 2, 3].every(index =>
      responses.includes(`SGINPUT accepted-${index} | 你的座位 red:1`)))
    check('admission_local_action_rejected_before_queue', responses.includes('SGINPUT blocked-local-action | 竞技请求过于频繁或队列繁忙'))
    check('admission_peer_uses_same_actor_quota_and_remains_retryable', responses.includes('SGINPUT blocked-peer-action | RETRY'))
    check('admission_other_player_can_query', responses.includes('SGINPUT other-player | 你的座位 未入座'))
    check('admission_invalid_room_returns_error', responses.includes('SGINPUT invalid-room | 竞技操作未完成：找不到该竞技房间'))
    check('admission_rejected_actions_do_not_touch_checkpoint', fileHash(roomPath) === before)
    await command(0, `match ${roomId}`, '你的待提交动作 无')
    check('admission_completed_queries_release_capacity')
  }
  await unchangedCommand('spectator_action_rejected', 4, `act ${roomId} 0 wait`, 'Spectators cannot submit match actions')
  await unchangedCommand('non_host_stop_rejected', 1, `stop ${roomId}`, 'Only the match host can do this')
  await unchangedCommand('roster_locked_after_start', 4, `join ${roomId} red:1`, 'The roster is locked after the match starts')
  await unchangedCommand('future_tick_rejected', 0, `act ${roomId} 1 wait`, 'Current match tick is 0')
  await unchangedCommand('negative_tick_rejected', 0, `act ${roomId} -1 wait`, '回合号须为')
  await unchangedCommand('unknown_action_rejected', 0, `act ${roomId} 0 teleport`, '动作须为')
  await unchangedCommand('outside_map_action_rejected', 0, `act ${roomId} 0 north`, '竞技操作未完成')
  denyWrites()
  try { await unchangedCommand('pending_action_write_failure_preserves_state', 0, `act ${roomId} 0 wait`, '竞技房间未保存，旧状态仍有效') }
  finally { restoreWrites() }
  await status(0, 0)
  check('failed_pending_action_not_visible_in_memory')
  await command(0, `act ${roomId} 0 wait`, '已提交本回合动作 1/4')
  await unchangedCommand('same_action_retry_does_not_rewrite', 0, `act ${roomId} 0 wait`, '已提交本回合动作 1/4')
  await unchangedCommand('locked_action_cannot_change', 0, `act ${roomId} 0 east`, 'An action is already locked')
  await command(1, `act ${roomId} 0 wait`, '已提交本回合动作 2/4')
  const pending = checkpoint('before_partial_crash', 0, ['red:1', 'red:2'])
  denyWrites()
  try {
    await unchangedCommand('third_pending_failure_preserves_first_two', 2, `act ${roomId} 0 wait`, '竞技房间未保存，旧状态仍有效')
    await stopServer(true)
  } finally { restoreWrites() }
  await startServer()
  await status(0, 2)
  check('partial_turn_survives_process_crash', fileHash(roomPath) === pending.file_sha256)
  await unchangedCommand('partial_action_retry_after_restart_is_idempotent', 0, `act ${roomId} 0 wait`, '已提交本回合动作 2/4')
  await command(2, `act ${roomId} 0 wait`, '已提交本回合动作 3/4')
  denyWrites()
  try {
    await unchangedCommand('full_turn_write_failure_preserves_three_actions', 3, `act ${roomId} 0 wait`, '竞技房间未保存，旧状态仍有效')
    await status(0, 3)
    check('failed_full_turn_not_visible_in_memory')
  } finally { restoreWrites() }
  await command(3, `act ${roomId} 0 wait`, message => message.includes('tick 1/') && message.includes('已提交本回合动作 0/4'))
  const committed = checkpoint('committed_turn', 1, [])
  check('full_turn_retry_advances_exactly_once', committed.stateHash !== pending.stateHash
    && JSON.stringify(committed.positions) === JSON.stringify(pending.positions))
  await unchangedCommand('old_tick_replay_rejected_after_commit', 3, `act ${roomId} 0 wait`, 'Current match tick is 1')
  await stopServer(true)
  await startServer()
  await status(1, 0)
  check('committed_turn_survives_process_crash', fileHash(roomPath) === committed.file_sha256)
  await unchangedCommand('old_tick_replay_rejected_after_restart', 3, `act ${roomId} 0 wait`, 'Current match tick is 1')
  await unchangedCommand('spectator_view_is_read_only', 4, `spectate ${roomId}`, '观战 | genesis:arena_ruleset@1.1.0')
  await command(0, `act ${roomId} 1 east`, '已提交本回合动作 1/4')
  const timeoutPending = checkpoint('before_timeout_fault', 1, ['red:1'])
  denyWrites()
  try {
    const start = output.length
    await until(() => (output.slice(start).match(/Arena turn timeout was not committed for/g) ?? []).length >= 3,
      'repeated timeout write failures', 40_000)
    result.timeout_write_failures = (output.slice(start).match(/Arena turn timeout was not committed for/g) ?? []).length
    check('repeated_timeout_failure_preserves_checkpoint', fileHash(roomPath) === timeoutPending.file_sha256)
    await status(1, 1)
    check('repeated_timeout_failure_preserves_memory')
    await unchangedCommand('late_action_rejected_during_failed_timeout', 1, `act ${roomId} 1 wait`, "The current turn's deadline has elapsed")
    await stopServer(true)
  } finally { restoreWrites() }
  await startServer()
  await status(1, 1)
  check('timeout_failure_and_partial_action_survive_crash', fileHash(roomPath) === timeoutPending.file_sha256)
  await unchangedCommand('pending_move_retry_after_timeout_crash_is_idempotent', 0, `act ${roomId} 1 east`, '已提交本回合动作 1/4')
  for (let index = 1; index < 4; index++) await command(index, `act ${roomId} 1 wait`,
    index === 3 ? message => message.includes('tick 2/') && message.includes('动作 0/4') : `已提交本回合动作 ${index + 1}/4`)
  const recovered = checkpoint('recovered_after_timeout_fault', 2, [])
  check('recovered_pending_move_applied_once', recovered.positions['red:1'][0] === pending.positions['red:1'][0] + 1
    && recovered.positions['red:1'][1] === pending.positions['red:1'][1])
  await unchangedCommand('completed_move_cannot_replay', 0, `act ${roomId} 1 east`, 'Current match tick is 2')
  denyWrites()
  try {
    await unchangedCommand('failed_delete_keeps_room', 0, `stop ${roomId}`, '竞技房间未保存，旧状态仍有效')
    await status(2, 0)
  } finally { restoreWrites() }
  await command(0, `stop ${roomId}`, '竞技房间已停止并删除')
  check('delete_retry_removes_room_file', !existsSync(roomPath))
  await command(4, `match ${roomId}`, '找不到该竞技房间')
  check('delete_retry_removes_room_from_memory')
  check('real_settlement_disabled', /allow-real-settlement:\s*false/.test(readFileSync(join(data, 'config.yml'), 'utf8')))
  await stopServer()
  check('expected_lifecycles_completed', result.lifecycles.length === (args['storage-access-checks'] ? 8 : 4)
    && result.lifecycles.every(run => run.ready)
    && result.lifecycles.filter(run => run.signal === 'SIGKILL').length === 3
    && result.lifecycles.every(run => run.signal === 'SIGKILL' || run.exit_code === 0))
  result.passed = Object.values(checks).every(Boolean)
}

try { await runScenario() } catch (error) {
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

/** Real owned Paper/Folia runtime checks using a synthetic receipt-only extension. */
import assert from 'node:assert/strict'
import { spawn, spawnSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { appendFileSync, chmodSync, copyFileSync, cpSync, existsSync, mkdirSync, readFileSync,
  readdirSync, statSync, writeFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import net from 'node:net'
import { delimiter, dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { parseArgs } from 'node:util'
import { captureBenchmarkServerIo, cleanupBenchmarkResources, libraryJars, writeBenchmarkResult } from './server_benchmark.mjs'

const { values: args } = parseArgs({ options: Object.fromEntries([
  ...['kind', 'java', 'server-jar', 'plugin-jar', 'sdk-jar', 'runtime-directory', 'directory', 'result', 'eula']
    .map(key => [key, { type: 'string' }]), ['help', { type: 'boolean' }]
]) })
if (args.help) {
  console.log('node scripts/settlement_recovery_smoke.mjs --kind paper|folia --java JDK/bin/java '
    + '--server-jar JAR --plugin-jar JAR --sdk-jar JAR --runtime-directory DIR '
    + '--directory EMPTY_DIR --result JSON --eula ACCEPTED_FILE (Linux POSIX fault injection)')
  process.exit(0)
}
for (const key of ['kind', 'java', 'server-jar', 'plugin-jar', 'sdk-jar', 'runtime-directory', 'directory', 'result', 'eula'])
  assert.ok(args[key], `Missing --${key}`)
assert.ok(['paper', 'folia'].includes(args.kind))
assert.equal(process.platform, 'linux')
assert.notEqual(process.getuid(), 0, 'Permission-failure checks require an unprivileged user')
assert.match(readFileSync(resolve(args.eula), 'utf8'), /^eula=true\s*$/m)
const directory = resolve(args.directory), resultPath = resolve(args.result)
assert.ok(!existsSync(directory) || readdirSync(directory).length === 0)
assert.ok(!existsSync(resultPath))
const java = resolve(args.java), runtime = resolve(args['runtime-directory'])
const pluginJar = resolve(args['plugin-jar']), sdkJar = resolve(args['sdk-jar']), serverJar = resolve(args['server-jar'])
const source = fileURLToPath(new URL('./fixtures/settlement-observer/', import.meta.url))
const data = join(directory, 'plugins', 'StarGenesis'), audit = join(data, 'settlement-recovery')
const sagaDirectory = join(data, 'settlement-sagas'), serverLog = join(directory, 'server.log')
const providerJar = join(directory, 'plugins', 'SgSettlementFixture.jar')
const sha = path => createHash('sha256').update(readFileSync(path)).digest('hex')
const saga = number => `00000000-0000-0000-0000-${number.toString(16).padStart(12, '0')}`
const sagaPath = number => join(sagaDirectory, `${saga(number)}.saga`)
const result = { phase: 'P9 read-only authenticated provider reconciliation', kind: args.kind,
  lifecycle: 'running', passed: false, started_at: new Date().toISOString(), checks: {}, lifecycles: [],
  plugin_sha256: sha(pluginJar), sdk_sha256: sha(sdkJar), server_sha256: sha(serverJar),
  script_sha256: sha(fileURLToPath(import.meta.url)), fixture_sources: {},
  scope: 'Shared local Linux host; synthetic receipt-only extension, offline client and seeded saga files. '
    + 'No real economic adapter, transfers, power loss, organizational identity or human acceptance.' }
let server, monitor, output = '', asynchronousFailure, port, bot
const sleep = ms => new Promise(resolvePromise => setTimeout(resolvePromise, ms))
const fail = error => { asynchronousFailure ??= error }
function check(name, value) { result.checks[name] = Boolean(value); writeBenchmarkResult(resultPath, result); assert.ok(value, name) }
async function until(predicate, label, timeout = 20_000) {
  const end = Date.now() + timeout
  while (!predicate()) {
    if (asynchronousFailure) throw asynchronousFailure
    if (server && (server.exitCode !== null || server.signalCode !== null)) throw new Error(`Server exited during ${label}`)
    if (Date.now() > end) throw new Error(`Timed out: ${label}; tail=${output.slice(-2500)}`)
    await sleep(40)
  }
}
async function command(text, expected) {
  const start = output.length; server.stdin.write(`${text}\n`)
  await until(() => output.slice(start).includes(expected), text)
  return output.slice(start)
}
async function fixture(text) { return command(`settlementfixture ${text}`, `SGRECOVERY OK ${text}`) }
async function reconcile(number, revision = 10, expected = 'Settlement reconciled') {
  return command(`genesis settlement reconcile ${saga(number)} ${revision} extension.recoveryfixture`, expected)
}
function state(number) {
  const bytes = readFileSync(sagaPath(number)), body = bytes.subarray(0, -32)
  assert.equal(createHash('sha256').update(body).digest('hex'), bytes.subarray(-32).toString('hex'))
  let at = 40
  function utf() { const size = bytes.readUInt16BE(at); at += 2; const text = bytes.toString('utf8', at, at + size); at += size; return text }
  utf(); const count = bytes.readUInt32BE(at); at += 4
  for (let i = 0; i < count; i++) { utf(); utf(); utf(); at += 8 }
  return { code: bytes[at], cursor: bytes.readUInt32BE(at + 1), revision: Number(bytes.readBigUInt64BE(at + 5)) }
}
function reviewFiles() { return existsSync(audit) ? readdirSync(audit).filter(name => name.endsWith('.review')) : [] }
async function testSagaReadFault(blockedDirectory, label, number) {
  const snapshot = (path, suffix) => existsSync(path) ? Object.fromEntries(readdirSync(path)
    .filter(name => name.endsWith(suffix)).sort().map(name => [name, sha(join(path, name))])) : {}
  const beforeSagas = snapshot(sagaDirectory, '.saga'), beforeAudits = snapshot(audit, '.review')
  const beforeQueries = Number((await fixture('stats')).match(/queries=(\d+)/)[1])
  const mode = statSync(blockedDirectory).mode & 0o777
  let listReply, inspectReply, reconcileReply, afterQueries
  chmodSync(blockedDirectory, 0o600)
  try {
    let denied = false
    try { readFileSync(sagaPath(number)) }
    catch (error) { if (error.code !== 'EACCES') throw error; denied = true }
    assert.ok(denied, 'Host did not enforce saga search denial')
    listReply = await command('genesis settlement list', 'Settlement journal could not be read')
    inspectReply = await command(`genesis settlement inspect ${saga(number)}`, 'Settlement journal could not be read')
    reconcileReply = await reconcile(number, 10, 'could not complete')
    afterQueries = Number((await fixture('stats')).match(/queries=(\d+)/)[1])
  } finally { chmodSync(blockedDirectory, mode) }
  const afterSagas = snapshot(sagaDirectory, '.saga'), afterAudits = snapshot(audit, '.review')
  check(`${label}_reports_unavailable`, [listReply, inspectReply].every(reply => reply.includes('no record state is available'))
    && reconcileReply.includes('Settlement reconciliation could not complete') && !reconcileReply.includes('Unknown settlement saga'))
  check(`${label}_does_not_query_observer`, beforeQueries === afterQueries)
  check(`${label}_preserves_journal_and_audit`, JSON.stringify(beforeSagas) === JSON.stringify(afterSagas)
    && JSON.stringify(beforeAudits) === JSON.stringify(afterAudits))
  result.storage_read_faults ??= {}
  result.storage_read_faults[label] = { mode: '0600', saga_id: saga(number),
    queries_before: beforeQueries, queries_after: afterQueries, sagas_before: beforeSagas, sagas_after: afterSagas,
    audits_before: beforeAudits, audits_after: afterAudits }
}
async function stop() {
  if (bot) { bot.quit(); bot = null }
  const errors = await cleanupBenchmarkResources([], server, monitor)
  if (server && monitor && !monitor.isClosed()) { server.kill('SIGKILL'); await monitor.completion }
  assert.deepEqual(errors, [])
  if (server) assert.equal(server.exitCode, 0)
  server = null; monitor = null
}
async function start(profile) {
  output = ''; asynchronousFailure = null
  const config = readFileSync(new URL('../stargenesis-paper/src/main/resources/config.yml', import.meta.url), 'utf8')
  const grant = ['    enabled: true', '    providers:', '      - id: extension.recoveryfixture',
    '        plugin: SgSettlementFixture', "        version: '1.0.0'",
    `        sha256: '${profile === 'wrong-hash' ? '0'.repeat(64) : result.provider_sha256}'`,
    '        capabilities:', `          - ${profile === 'no-grant' ? 'fixture.read' : 'settlement.observe'}`].join('\n')
  assert.ok(config.includes('    enabled: false\n    providers: []'))
  writeFileSync(join(data, 'config.yml'), config.replace('    enabled: false\n    providers: []', grant))
  const run = { profile, pid: null, ready: false, exit_code: null, signal: null }
  result.lifecycles.push(run)
  appendFileSync(serverLog, `\n--- profile ${profile} ---\n`)
  server = spawn(java, ['-Xms128M', '-Xmx512M', '-XX:ActiveProcessorCount=4', '-jar', serverJar, '--nogui'],
    { cwd: directory, stdio: ['pipe', 'pipe', 'pipe'] })
  run.pid = server.pid
  server.on('error', fail); server.on('exit', (code, signal) => { run.exit_code = code; run.signal = signal })
  monitor = captureBenchmarkServerIo(server, chunk => {
    const text = chunk.toString('utf8').replace(/\u001b\[[0-?]*[ -/]*[@-~]/g, '')
    output += text; appendFileSync(serverLog, text)
  }, fail)
  await until(() => output.includes('Done ('), 'startup', 180_000)
  assert.ok(output.includes('StarGenesis ready | phases='))
  assert.ok(output.includes('real-settlement=disabled'))
  const identity = output.match(/This server is running (Paper|Folia) version (\S+)/)
  assert.equal(identity?.[1].toLowerCase(), args.kind); result.server_version = identity[2]
  run.ready = true; writeBenchmarkResult(resultPath, result)
}

try {
  mkdirSync(data, { recursive: true }); writeBenchmarkResult(resultPath, result)
  copyFileSync(pluginJar, join(directory, 'plugins', 'StarGenesis.jar'))
  copyFileSync(resolve(args.eula), join(directory, 'eula.txt'))
  for (const name of ['cache', 'libraries', 'versions']) cpSync(join(runtime, name), join(directory, name), { recursive: true })
  mkdirSync(join(directory, 'config'))
  copyFileSync(join(runtime, 'config', 'paper-global.yml'), join(directory, 'config', 'paper-global.yml'))
  if (args.kind === 'folia') writeFileSync(join(directory, 'config', 'folia-global.yml'), '_version: 1\nthreaded-regions:\n  threads: 2\n')
  const socket = net.createServer()
  await new Promise((done, reject) => { socket.once('error', reject); socket.listen(0, '127.0.0.1', done) })
  port = socket.address().port; await new Promise(done => socket.close(done))
  writeFileSync(join(directory, 'server.properties'), ['server-ip=127.0.0.1', `server-port=${port}`,
    'online-mode=false', 'enable-rcon=false', 'view-distance=2', 'simulation-distance=2', 'spawn-protection=0',
    'max-players=4', 'level-type=minecraft:flat', 'generate-structures=false', 'max-tick-time=60000',
    'generator-settings={"layers":[{"block":"minecraft:bedrock","height":1}],"biome":"minecraft:plains"}', ''].join('\n'))
  for (const name of ['SettlementFixture.java', 'plugin.yml', 'MANIFEST.MF']) result.fixture_sources[name] = sha(join(source, name))
  const classes = join(directory, 'fixture-classes'); mkdirSync(classes)
  const compile = spawnSync(join(dirname(java), 'javac'), ['-J-Xmx128m', '-J-XX:ActiveProcessorCount=2',
    '--release', '21', '-proc:none', '-encoding', 'UTF-8', '-cp', [sdkJar, ...libraryJars(join(runtime, 'libraries'))].join(delimiter),
    '-d', classes, join(source, 'SettlementFixture.java')], { encoding: 'utf8', timeout: 60_000 })
  writeFileSync(join(directory, 'fixture-build.log'), `${compile.stdout ?? ''}${compile.stderr ?? ''}`)
  assert.equal(compile.status, 0, compile.stderr)
  const pack = spawnSync(join(dirname(java), 'jar'), ['--create', '--file', providerJar, '--manifest', join(source, 'MANIFEST.MF'),
    '-C', classes, '.', '-C', source, 'plugin.yml'], { encoding: 'utf8', timeout: 30_000 })
  assert.equal(pack.status, 0, pack.stderr); result.provider_sha256 = sha(providerJar)
  await start('granted')
  await fixture('seed 1 apply 0')
  const { createBot } = createRequire(resolve('.work/arena-e2e/package.json'))('mineflayer')
  const messages = []
  bot = createBot({ host: '127.0.0.1', port, username: 'ReceiptTester', auth: 'offline', version: '1.21.11' })
  bot.on('error', fail); bot.on('messagestr', message => messages.push(message))
  await new Promise((done, reject) => { bot.once('spawn', done); bot.once('error', reject); setTimeout(() => reject(new Error('client timeout')), 45_000).unref() })
  result.client_uuid = bot._client.uuid
  assert.match(result.client_uuid, /^[0-9a-f-]{36}$/)
  bot.chat(`/genesis settlement reconcile ${saga(1)} 10 extension.recoveryfixture`)
  await until(() => messages.some(text => text.includes('permission denied (stargenesis.settlement.reconcile)')), 'non-OP denial')
  check('non_op_denied_before_receipt_query', (await fixture('stats')).includes('queries=0') && state(1).revision === 10)
  for (const mode of ['unknown', 'throw']) {
    await fixture(`mode ${mode}`); const before = sha(sagaPath(1))
    await reconcile(1, 10, 'evidence remains UNKNOWN')
    check(`${mode}_preserves_journal`, sha(sagaPath(1)) === before && reviewFiles().length === 0)
  }
  await fixture('mode applied')
  await command('op ReceiptTester', 'Made ReceiptTester a server operator')
  bot.chat(`/genesis settlement reconcile ${saga(1)} 10 extension.recoveryfixture`)
  await until(() => messages.some(text => text.includes('Settlement reconciled')), 'player reconciliation')
  check('authorized_player_reconciles_once', state(1).code === 0x20 && state(1).cursor === 1 && state(1).revision === 11)
  const reviews = await command(`genesis settlement reviews ${saga(1)}`, ' | from=APPLY_REVIEW:10 | to=APPLYING:11')
  check('player_identity_and_artifact_retained', reviews.includes(`reviewer=${result.client_uuid}`) && reviews.includes(result.provider_sha256))
  const statsBefore = await fixture('stats')
  await reconcile(1, 10, 'revision changed')
  check('stale_request_does_not_query', (await fixture('stats')).match(/queries=(\d+)/)[1] === statsBefore.match(/queries=(\d+)/)[1])
  await reconcile(1, 11, 'not awaiting provider review')
  check('reconciled_cursor_is_not_automatically_advanced', state(1).revision === 11)
  await fixture('seed 2 apply 1'); await fixture('mode not-applied'); await reconcile(2)
  check('known_missing_apply_starts_compensation_without_transfers', state(2).code === 0x30 && state(2).cursor === 1)
  await fixture('seed 3 compensation 1'); await fixture('mode applied'); await reconcile(3)
  check('known_applied_compensation_finishes_abort', state(3).code === 0x70 && state(3).cursor === 0)
  await fixture('seed 4 compensation 2'); await fixture('mode not-applied'); await reconcile(4)
  check('missing_compensation_remains_pending_without_execution', state(4).code === 0x30 && state(4).cursor === 2)
  await fixture('seed 5 apply 0'); await fixture('mode applied')
  await testSagaReadFault(sagaDirectory, 'journal_search_fault', 5)
  await testSagaReadFault(data, 'data_search_fault', 5)
  const preserved = sha(sagaPath(5)); const priorAudits = reviewFiles().length
  chmodSync(sagaDirectory, 0o555)
  try { await reconcile(5, 10, 'could not complete') } finally { chmodSync(sagaDirectory, 0o755) }
  check('cursor_write_failure_retains_old_cursor_and_audit', sha(sagaPath(5)) === preserved && reviewFiles().length === priorAudits + 1)
  await reconcile(5)
  check('cursor_write_repair_rechecks_and_commits_once', state(5).revision === 11 && reviewFiles().length === priorAudits + 2)
  await fixture('seed 6 apply 0'); const original = sha(sagaPath(6))
  chmodSync(audit, 0o555)
  try { await reconcile(6, 10, 'could not complete') } finally { chmodSync(audit, 0o755) }
  check('audit_write_failure_does_not_advance', sha(sagaPath(6)) === original)
  await reconcile(6)
  check('audit_repair_retries_successfully', state(6).revision === 11)
  await fixture('seed 7 apply 0')
  await fixture('mode slow-applied')
  const slowSaga = sha(sagaPath(7)), slowAudits = reviewFiles().length
  const slowStart = output.length
  server.stdin.write(`genesis settlement reconcile ${saga(7)} 10 extension.recoveryfixture\ngenesis settlement list\n`)
  await until(() => output.slice(slowStart).includes('Settlement request could not complete'), 'provider timeout')
  check('concurrent_journal_command_is_rejected_without_backlog',
    output.slice(slowStart).includes('Settlement journal is busy; retry after the pending request.'))
  check('late_applied_observation_cannot_commit_after_timeout', sha(sagaPath(7)) === slowSaga
    && reviewFiles().length === slowAudits)
  result.timed_out_observation = { saga_id: saga(7), before_sha256: slowSaga, after_sha256: sha(sagaPath(7)),
    audit_count_before: slowAudits, audit_count_after: reviewFiles().length,
    provider_delay_ms: 5500, dispatch_timeout_ms: 5000, log: output.slice(slowStart) }
  for (const mode of ['inactive', 'drift', 'replace-during-query', 'withdraw']) {
    await fixture(`mode ${mode}`)
    await reconcile(7, 10, mode === 'inactive' ? 'No verified settlement observer' : 'could not complete')
    check(`${mode}_cannot_advance`, state(7).revision === 10)
  }
  await fixture('mode applied'); await reconcile(7, 10, 'No verified settlement observer')
  check('withdrawn_service_is_not_reused', state(7).revision === 10)
  await fixture('register'); await reconcile(7)
  check('fresh_registration_can_reconcile', state(7).revision === 11)
  await fixture('seed 8 apply 0')
  const firstAudit = join(audit, reviewFiles()[0]), savedAudit = readFileSync(firstAudit)
  const corrupt = Buffer.from(savedAudit); corrupt[corrupt.length - 1] ^= 1; writeFileSync(firstAudit, corrupt)
  await reconcile(8, 10, 'could not complete')
  check('corrupt_prior_audit_blocks_reconciliation', state(8).revision === 10)
  writeFileSync(firstAudit, savedAudit)
  await stop()
  for (const profile of ['no-grant', 'wrong-hash']) {
    await start(profile); await fixture('mode applied')
    await reconcile(8, 10, 'No verified settlement observer')
    check(`${profile}_prevents_observer_invocation`, (await fixture('stats')).includes('queries=0') && state(8).revision === 10)
    await stop()
  }
  await start('restarted')
  await fixture('mode applied'); await reconcile(8)
  check('restart_restores_reviews_and_can_reconcile', state(8).revision === 11 && reviewFiles().length === 9)
  await command(`genesis settlement reviews ${saga(1)}`, `reviewer=${result.client_uuid}`)
  check('old_player_audit_is_unchanged_after_restarts', readFileSync(firstAudit).equals(savedAudit))
  await stop()
  const threadCalls = [...readFileSync(serverLog, 'utf8').matchAll(/SGRECOVERY THREAD callback=(selection|identity|observation) global=(true|false) thread=([^\r\n]+)/g)]
  result.callback_threads = threadCalls.map(match => ({ callback: match[1], global: match[2] === 'true', thread: match[3] }))
  check('observer_callbacks_stay_on_global_scheduler', threadCalls.length > 0 && threadCalls.every(match => match[2] === 'true')
    && ['selection', 'identity', 'observation'].every(callback => threadCalls.some(match => match[1] === callback)))
  result.passed = Object.values(result.checks).every(Boolean)
} catch (error) {
  result.error = error.stack ?? String(error); process.exitCode = 1
} finally {
  for (const path of [sagaDirectory, audit]) if (existsSync(path)) chmodSync(path, 0o755)
  try { await stop() } catch (error) { result.cleanup_error = error.stack; result.passed = false; process.exitCode = 1 }
  result.lifecycle = 'completed'; result.completed_at = new Date().toISOString()
  if (existsSync(serverLog)) result.server_log_sha256 = sha(serverLog)
  result.audit_files = reviewFiles().map(name => ({ name, sha256: sha(join(audit, name)) }))
  writeBenchmarkResult(resultPath, result)
  console.log(JSON.stringify({ passed: result.passed, checks: Object.keys(result.checks).length,
    result: resultPath, error: result.error, cleanup_error: result.cleanup_error }, null, 2))
}

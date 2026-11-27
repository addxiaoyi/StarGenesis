/** Compile an external synthetic SDK plugin and verify grants/lifecycle on an owned server. */
import assert from 'node:assert/strict'
import { spawn, spawnSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { appendFileSync, copyFileSync, cpSync, existsSync, mkdirSync, readFileSync,
  readdirSync, writeFileSync } from 'node:fs'
import net from 'node:net'
import { delimiter, dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { parseArgs } from 'node:util'
import { captureBenchmarkServerIo, cleanupBenchmarkResources, libraryJars, writeBenchmarkResult } from './server_benchmark.mjs'

const { values: args } = parseArgs({ options: {
  kind: { type: 'string' }, java: { type: 'string' }, 'server-jar': { type: 'string' },
  'plugin-jar': { type: 'string' }, 'sdk-jar': { type: 'string' },
  'runtime-directory': { type: 'string' }, directory: { type: 'string' },
  result: { type: 'string' }, eula: { type: 'string' }, help: { type: 'boolean' }
} })
if (args.help) {
  console.log('node scripts/extension_provider_smoke.mjs --kind paper|folia --java JDK/bin/java '
    + '--server-jar JAR --plugin-jar JAR --sdk-jar JAR --runtime-directory DIR '
    + '--directory EMPTY_DIR --result JSON --eula ACCEPTED_FILE')
  process.exit(0)
}
for (const key of ['kind', 'java', 'server-jar', 'plugin-jar', 'sdk-jar', 'runtime-directory', 'directory', 'result', 'eula'])
  assert.ok(args[key], `Missing --${key}`)
assert.ok(['paper', 'folia'].includes(args.kind))
assert.match(readFileSync(resolve(args.eula), 'utf8'), /^eula=true\s*$/m)
const directory = resolve(args.directory)
const resultPath = resolve(args.result)
assert.ok(!existsSync(directory) || readdirSync(directory).length === 0)
assert.ok(!existsSync(resultPath), 'Do not overwrite results')
const java = resolve(args.java)
const runtime = resolve(args['runtime-directory'])
const pluginJar = resolve(args['plugin-jar'])
const sdkJar = resolve(args['sdk-jar'])
const serverJar = resolve(args['server-jar'])
const fixtureSource = fileURLToPath(new URL('./fixtures/extension-provider/', import.meta.url))
const data = join(directory, 'plugins', 'StarGenesis')
const serverLog = join(directory, 'server.log')
const providerJar = join(directory, 'plugins', 'SgSdkFixture.jar')
const hash = path => createHash('sha256').update(readFileSync(path)).digest('hex')
const cases = [
  { name: 'disabled', mode: 'normal', created: 0, verified: 0 },
  { name: 'wrong-hash', mode: 'normal', created: 0, verified: 0, reason: 'ADAPTER_NOT_VERIFIED' },
  { name: 'wrong-version', mode: 'normal', created: 0, verified: 0, reason: 'VERSION_NOT_AUDITED' },
  { name: 'wrong-api', created: 0, verified: 0, reason: 'ADAPTER_NOT_VERIFIED' },
  { name: 'wrong-id', created: 0, verified: 0, reason: 'ADAPTER_NOT_VERIFIED' },
  { name: 'duplicate', created: 0, verified: 0, reason: 'ADAPTER_NOT_VERIFIED' },
  { name: 'throw-adapter', created: 1, verified: 0, reason: 'ADAPTER_NOT_VERIFIED' },
  { name: 'throw-verify', created: 1, verified: 1, reason: 'ADAPTER_FAILED:IllegalStateException' },
  { name: 'overclaim', created: 1, verified: 1, reason: 'UNDECLARED_CAPABILITY_REJECTED' },
  { name: 'normal', created: 1, verified: 1, reason: 'ACTIVE', disable: true },
  { name: 'throw-close', created: 1, verified: 1, reason: 'ACTIVE', disable: true },
  { name: 'late-register', created: 0, verified: 0, reason: 'ADAPTER_NOT_VERIFIED', dynamic: true },
  { name: 'dynamic-duplicate', created: 1, verified: 1, reason: 'ACTIVE', dynamic: true },
  { name: 'dynamic-replacement', created: 1, verified: 1, reason: 'ACTIVE', dynamic: true },
  { name: 'dynamic-limit', created: 1, verified: 1, reason: 'ACTIVE', dynamic: true },
  { name: 'throw-close-service', created: 1, verified: 1, reason: 'ACTIVE', dynamic: true },
  { name: 'normal-after-restarts', mode: 'normal', created: 1, verified: 1, reason: 'ACTIVE' }
]
const result = {
  phase: 'P10 external SDK provider artifact grants and lifecycle', kind: args.kind,
  lifecycle: 'running', passed: false, started_at: new Date().toISOString(), checks: {}, lifecycles: [],
  plugin_sha256: hash(pluginJar), sdk_sha256: hash(sdkJar), server_sha256: hash(serverJar),
  script_sha256: hash(fileURLToPath(import.meta.url)), fixture_sources: {},
  scope: 'An external synthetic read-only Bukkit provider compiled against the public IntegrationExtension SDK. '
    + 'Console-only local Paper/Folia checks; no real settlement, human acceptance or independent publisher attestation. '
    + 'The fixture is diagnostic trusted server code, not a sandboxed design package.'
}
let server, monitor, output = '', asynchronousFailure, port
const fail = error => { asynchronousFailure ??= error }
const sleep = ms => new Promise(resolvePromise => setTimeout(resolvePromise, ms))
function check(name, value) {
  result.checks[name] = Boolean(value)
  writeBenchmarkResult(resultPath, result)
  assert.ok(value, name)
}
async function until(predicate, label, timeout = 20_000) {
  const deadline = Date.now() + timeout
  while (!predicate()) {
    if (asynchronousFailure) throw asynchronousFailure
    if (server && (server.exitCode !== null || server.signalCode !== null)) throw new Error(`Server exited during ${label}`)
    if (Date.now() > deadline) throw new Error(`Timed out: ${label}; tail=${output.slice(-3000)}`)
    await sleep(40)
  }
}
async function consoleCommand(text, expected) {
  const start = output.length
  server.stdin.write(`${text}\n`)
  await until(() => output.slice(start).includes(expected), text)
  return output.slice(start)
}
async function mutateService(operation) {
  await consoleCommand(`sdkfixture ${operation}`, `SGSDK MUTATION ${operation}`)
  await consoleCommand('sdkfixture sync', 'SGSDK SYNC')
}
async function checkProviderState(label, created, verified, closed, active) {
  const stats = await consoleCommand('sdkfixture stats', 'SGSDK STATS')
  check(`${label}_counts`, stats.includes(`created=${created} verified=${verified} closed=${closed}`))
  const capabilities = await consoleCommand('genesis debug capabilities', 'IntegrationStatus[id=starcore,')
  const line = capabilities.split('\n').find(line => line.includes('IntegrationStatus[id=extension.fixture,'))
  check(`${label}_capability`, line?.includes(`capabilities={fixture.read=${active}},`))
  check(`${label}_reason`, line?.includes(`reason=${active ? 'ACTIVE' : 'ADAPTER_NOT_VERIFIED'},`))
}
async function stopServer() {
  const errors = await cleanupBenchmarkResources([], server, monitor)
  if (server && monitor && !monitor.isClosed()) {
    server.kill('SIGKILL')
    await monitor.completion
  }
  assert.deepEqual(errors, [])
  if (server) assert.equal(server.exitCode, 0)
  server = null; monitor = null
}
async function startServer(testCase) {
  output = ''; asynchronousFailure = null
  const run = { case: testCase.name, ready: false, pid: null, exit_code: null, signal: null }
  result.lifecycles.push(run)
  appendFileSync(serverLog, `\n--- case ${testCase.name} ---\n`)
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
  assert.ok(output.includes(`SGSDK ENABLE mode=${testCase.mode ?? testCase.name}`))
  assert.ok(output.includes('real-settlement=disabled'))
  run.ready = true
  writeBenchmarkResult(resultPath, result)
}

try {
  mkdirSync(data, { recursive: true })
  mkdirSync(join(directory, 'plugins', 'SgSdkFixture'), { recursive: true })
  writeBenchmarkResult(resultPath, result)
  copyFileSync(pluginJar, join(directory, 'plugins', 'StarGenesis.jar'))
  copyFileSync(resolve(args.eula), join(directory, 'eula.txt'))
  for (const name of ['cache', 'libraries', 'versions']) cpSync(join(runtime, name), join(directory, name), { recursive: true })
  mkdirSync(join(directory, 'config'))
  copyFileSync(join(runtime, 'config', 'paper-global.yml'), join(directory, 'config', 'paper-global.yml'))
  if (args.kind === 'folia') writeFileSync(join(directory, 'config', 'folia-global.yml'), '_version: 1\nthreaded-regions:\n  threads: 2\n')
  const socket = net.createServer()
  await new Promise((resolvePromise, reject) => { socket.once('error', reject); socket.listen(0, '127.0.0.1', resolvePromise) })
  port = socket.address().port
  await new Promise(resolvePromise => socket.close(resolvePromise))
  writeFileSync(join(directory, 'server.properties'), [
    'server-ip=127.0.0.1', `server-port=${port}`, 'online-mode=false', 'enable-rcon=false',
    'view-distance=2', 'simulation-distance=2', 'spawn-protection=0', 'max-players=4',
    'level-type=minecraft:flat', 'generate-structures=false', 'max-tick-time=60000',
    'generator-settings={"layers":[{"block":"minecraft:bedrock","height":1}],"biome":"minecraft:plains"}', ''
  ].join('\n'))
  for (const name of ['FixtureProvider.java', 'plugin.yml', 'MANIFEST.MF']) result.fixture_sources[name] = hash(join(fixtureSource, name))
  const classes = join(directory, 'fixture-classes')
  mkdirSync(classes)
  const compile = spawnSync(join(dirname(java), 'javac'), ['-J-Xmx128m', '-J-XX:ActiveProcessorCount=2',
    '--release', '21', '-proc:none', '-encoding', 'UTF-8', '-cp',
    [sdkJar, ...libraryJars(join(runtime, 'libraries'))].join(delimiter), '-d', classes, join(fixtureSource, 'FixtureProvider.java')],
  { encoding: 'utf8', timeout: 60_000 })
  writeFileSync(join(directory, 'fixture-build.log'), `${compile.stdout ?? ''}${compile.stderr ?? ''}`)
  assert.equal(compile.status, 0, compile.stderr)
  const pack = spawnSync(join(dirname(java), 'jar'), ['--create', '--file', providerJar,
    '--manifest', join(fixtureSource, 'MANIFEST.MF'), '-C', classes, '.', '-C', fixtureSource, 'plugin.yml'],
  { encoding: 'utf8', timeout: 30_000 })
  assert.equal(pack.status, 0, pack.stderr)
  result.provider_sha256 = hash(providerJar)
  const defaultConfig = readFileSync(new URL('../stargenesis-paper/src/main/resources/config.yml', import.meta.url), 'utf8')
  assert.ok(defaultConfig.includes('    enabled: false\n    providers: []'))
  for (const testCase of cases) {
    const grant = testCase.name === 'disabled' ? '    enabled: false\n    providers: []' : [
      '    enabled: true', '    providers:', '      - id: extension.fixture', '        plugin: SgSdkFixture',
      `        version: '${testCase.name === 'wrong-version' ? '2.0.0' : '1.0.0'}'`,
      `        sha256: '${testCase.name === 'wrong-hash' ? '0'.repeat(64) : result.provider_sha256}'`,
      '        capabilities:', '          - fixture.read'
    ].join('\n')
    writeFileSync(join(data, 'config.yml'), defaultConfig.replace('    enabled: false\n    providers: []', grant))
    writeFileSync(join(directory, 'plugins', 'SgSdkFixture', 'config.yml'), `mode: ${testCase.mode ?? testCase.name}\n`)
    await startServer(testCase)
    await consoleCommand('sdkfixture sync', 'SGSDK SYNC')
    const stats = await consoleCommand('sdkfixture stats', 'SGSDK STATS')
    check(`${testCase.name}_adapter_invocation_counts`, stats.includes(
      `created=${testCase.created} verified=${testCase.verified} closed=0`))
    const capabilities = await consoleCommand('genesis debug capabilities', 'IntegrationStatus[id=starcore,')
    const line = capabilities.split('\n').find(line => line.includes('IntegrationStatus[id=extension.fixture,'))
    if (testCase.name === 'disabled') check('disabled_extension_has_no_descriptor_or_active_capability', !line)
    else {
      check(`${testCase.name}_reason`, line?.includes(`reason=${testCase.reason},`))
      check(`${testCase.name}_capability_grant`, line?.includes(`capabilities={fixture.read=${testCase.reason === 'ACTIVE'}},`))
    }
    if (testCase.disable) {
      await consoleCommand('sdkfixture disable', 'SGSDK DISABLED')
      const withdrawn = await consoleCommand('genesis debug capabilities', 'IntegrationStatus[id=starcore,')
      const withdrawnLine = withdrawn.split('\n').find(line => line.includes('IntegrationStatus[id=extension.fixture,'))
      check(`${testCase.name}_disable_withdraws_capability`, withdrawnLine?.includes('capabilities={fixture.read=false},'))
      check(`${testCase.name}_closed_once_at_disable`, (output.match(/SGSDK CLOSE /g) ?? []).length === 1)
      if (testCase.name === 'throw-close') check('cleanup_exception_is_reported', output.includes('Integration adapter cleanup failed:'))
    }
    let finalCloses = testCase.verified ? 1 : 0
    if (testCase.dynamic) {
      if (testCase.name === 'late-register') {
        await mutateService('register')
        await checkProviderState('late_registration', 1, 1, 0, true)
      } else if (testCase.name === 'dynamic-replacement') {
        await mutateService('replace')
        await checkProviderState('replacement_has_new_adapter', 2, 2, 1, true)
      } else if (testCase.name === 'dynamic-duplicate' || testCase.name === 'dynamic-limit') {
        await mutateService(testCase.name === 'dynamic-duplicate' ? 'register' : 'overflow')
        await checkProviderState(`${testCase.name}_withdrawn`, 1, 1, 1, false)
      }
      await mutateService('unregister')
      const replacement = testCase.name === 'dynamic-replacement'
      await checkProviderState(`${testCase.name}_unregistered`, replacement ? 2 : 1, replacement ? 2 : 1,
        replacement ? 2 : 1, false)
      if (testCase.name === 'throw-close-service')
        check('service_cleanup_exception_is_reported', output.includes('Integration adapter cleanup failed:'))
      await mutateService('register')
      await checkProviderState(`${testCase.name}_reactivated`, replacement ? 3 : 2, replacement ? 3 : 2,
        replacement ? 2 : 1, true)
      finalCloses = replacement ? 3 : 2
    }
    await stopServer()
    check(`${testCase.name}_cleanup_count_after_shutdown`, (output.match(/SGSDK CLOSE /g) ?? []).length === finalCloses)
  }
  check('all_owned_server_lifecycles_exit_normally', result.lifecycles.length === cases.length
    && result.lifecycles.every(run => run.ready && run.exit_code === 0 && run.signal === null))
  check('real_settlement_remains_disabled', /allow-real-settlement:\s*false/.test(readFileSync(join(data, 'config.yml'), 'utf8')))
  result.passed = Object.values(result.checks).every(Boolean)
} catch (error) {
  result.error = error.stack ?? String(error)
  process.exitCode = 1
} finally {
  try { await stopServer() } catch (error) { result.cleanup_error = String(error); result.passed = false; process.exitCode = 1 }
  result.lifecycle = 'completed'; result.completed_at = new Date().toISOString()
  result.server_log_sha256 = existsSync(serverLog) ? hash(serverLog) : null
  writeBenchmarkResult(resultPath, result)
  console.log(JSON.stringify({ passed: result.passed, checks: Object.keys(result.checks).length,
    result: resultPath, error: result.error, cleanup_error: result.cleanup_error }, null, 2))
}

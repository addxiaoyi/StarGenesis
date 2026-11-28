/** Owned Paper/Folia console checks for signed archive access failures and trust revocation. */
import assert from 'node:assert/strict'
import { spawn, spawnSync } from 'node:child_process'
import { createHash, generateKeyPairSync } from 'node:crypto'
import { appendFileSync, chmodSync, copyFileSync, cpSync, existsSync, lstatSync, mkdirSync,
  readFileSync, readdirSync, renameSync, statSync, symlinkSync, unlinkSync, writeFileSync } from 'node:fs'
import net from 'node:net'
import { join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { parseArgs } from 'node:util'
import { signDesignArtifact, signingKeyInfo, verifyDesignSignature } from './design_exchange.mjs'
import { captureBenchmarkServerIo, cleanupBenchmarkResources, writeBenchmarkResult } from './server_benchmark.mjs'

const { values: args } = parseArgs({ options: {
  kind: { type: 'string' }, java: { type: 'string' }, 'server-jar': { type: 'string' },
  'plugin-jar': { type: 'string' }, 'runtime-directory': { type: 'string' },
  directory: { type: 'string' }, result: { type: 'string' }, eula: { type: 'string' }, help: { type: 'boolean' }
} })
if (args.help) {
  console.log('node scripts/design_archive_smoke.mjs --kind paper|folia --java JAVA --server-jar JAR '
    + '--plugin-jar JAR --runtime-directory DIR --directory EMPTY_DIR --result JSON --eula ACCEPTED_FILE')
  process.exit(0)
}
for (const key of ['kind', 'java', 'server-jar', 'plugin-jar', 'runtime-directory', 'directory', 'result', 'eula'])
  assert.ok(args[key], `Missing --${key}`)
assert.ok(['paper', 'folia'].includes(args.kind))
assert.ok(process.platform !== 'win32' && process.getuid?.() !== 0, 'Requires enforced non-root POSIX permissions')
assert.match(readFileSync(resolve(args.eula), 'utf8'), /^eula=true\s*$/m)
const directory = resolve(args.directory), resultPath = resolve(args.result)
assert.ok(!existsSync(directory) || readdirSync(directory).length === 0, 'Use an empty test directory')
assert.ok(!existsSync(resultPath), 'Do not overwrite results')
const runtime = resolve(args['runtime-directory']), java = resolve(args.java)
const pluginJar = resolve(args['plugin-jar']), serverJar = resolve(args['server-jar'])
const data = join(directory, 'plugins', 'StarGenesis'), fixtures = join(directory, 'fixtures')
const archive = join(data, 'design-library'), serverLog = join(directory, 'server.log')
const commandLog = join(directory, 'commands.log')
const sha = bytes => createHash('sha256').update(bytes).digest('hex')
const fileHash = path => sha(readFileSync(path))
const result = { phase: 'Signed design archive storage access', kind: args.kind, lifecycle: 'running', passed: false,
  started_at: new Date().toISOString(), checks: {}, lifecycles: [], plugin_sha256: fileHash(pluginJar),
  server_sha256: fileHash(serverJar), script_sha256: fileHash(fileURLToPath(import.meta.url)),
  scope: 'Local console operations on an owned Paper/Folia server, generated Ed25519 blueprint and POSIX faults. '
    + 'Two normal JVM lifecycles. No human, offline player, real settlement, machine power-loss or performance acceptance.' }
let server, monitor, output = '', asynchronousFailure
const fail = error => { asynchronousFailure ??= error }
const check = (name, value) => {
  result.checks[name] = Boolean(value); writeBenchmarkResult(resultPath, result); assert.ok(value, name)
}
async function until(predicate, label, timeout = 20_000) {
  const deadline = Date.now() + timeout
  while (!predicate()) {
    if (asynchronousFailure) throw asynchronousFailure
    if (server && (server.exitCode !== null || server.signalCode !== null)) throw new Error(`Server exited during ${label}`)
    if (Date.now() > deadline) throw new Error(`Timed out: ${label}; tail=${output.slice(-2500)}`)
    await new Promise(resolvePromise => setTimeout(resolvePromise, 40))
  }
}
async function command(text, expected) {
  await new Promise(resolvePromise => setTimeout(resolvePromise, 300)) // Preserve shared command admission limits.
  const start = output.length; appendFileSync(commandLog, `CONSOLE > ${text}\n`)
  server.stdin.write(`${text}\n`)
  await until(() => output.slice(start).includes(expected), text)
  return output.slice(start)
}
async function startServer() {
  output = ''; asynchronousFailure = null
  const run = { pid: null, ready: false, exit_code: null, signal: null }; result.lifecycles.push(run)
  appendFileSync(serverLog, `\n--- lifecycle ${result.lifecycles.length} ---\n`)
  server = spawn(java, ['-Xms128M', '-Xmx512M', '-XX:ActiveProcessorCount=4', '-jar', serverJar, '--nogui'],
    { cwd: directory, stdio: ['pipe', 'pipe', 'pipe'] })
  run.pid = server.pid; server.on('error', fail)
  server.on('exit', (code, signal) => { run.exit_code = code; run.signal = signal })
  monitor = captureBenchmarkServerIo(server, chunk => {
    const text = chunk.toString('utf8').replace(/\u001b\[[0-?]*[ -/]*[@-~]/g, '')
    output += text; appendFileSync(serverLog, text)
  }, fail)
  await until(() => output.includes('Done ('), 'startup', 180_000)
  const identity = output.match(/This server is running (Paper|Folia) version (\S+)/)
  assert.equal(identity?.[1].toLowerCase(), args.kind); result.server_version = identity[2]
  assert.ok(output.includes('StarGenesis ready | phases=') && output.includes('real-settlement=disabled'))
  run.ready = true; writeBenchmarkResult(resultPath, result)
}
async function stopServer() {
  const errors = await cleanupBenchmarkResources([], server, monitor)
  if (server && monitor && !monitor.isClosed()) { server.kill('SIGKILL'); await monitor.completion }
  assert.deepEqual(errors, [])
  if (server) assert.equal(server.exitCode, 0)
  server = null; monitor = null
}

try {
  mkdirSync(data, { recursive: true }); mkdirSync(fixtures)
  writeBenchmarkResult(resultPath, result)
  copyFileSync(pluginJar, join(directory, 'plugins', 'StarGenesis.jar'))
  copyFileSync(resolve(args.eula), join(directory, 'eula.txt'))
  for (const name of ['cache', 'libraries', 'versions']) cpSync(join(runtime, name), join(directory, name), { recursive: true })
  mkdirSync(join(directory, 'config'))
  copyFileSync(join(runtime, 'config', 'paper-global.yml'), join(directory, 'config', 'paper-global.yml'))
  if (args.kind === 'folia') writeFileSync(join(directory, 'config', 'folia-global.yml'), '_version: 1\nthreaded-regions:\n  threads: 2\n')
  const socket = net.createServer()
  await new Promise((resolvePromise, reject) => { socket.once('error', reject); socket.listen(0, '127.0.0.1', resolvePromise) })
  const port = socket.address().port; await new Promise(resolvePromise => socket.close(resolvePromise))
  writeFileSync(join(directory, 'server.properties'), [
    'server-ip=127.0.0.1', `server-port=${port}`, 'online-mode=false', 'enable-rcon=false',
    'view-distance=2', 'simulation-distance=2', 'spawn-protection=0', 'max-players=4',
    'level-type=minecraft:flat', 'generate-structures=false', 'max-tick-time=60000',
    'generator-settings={"layers":[{"block":"minecraft:bedrock","height":1}],"biome":"minecraft:plains"}', ''
  ].join('\n'))
  const example = readFileSync(new URL('../stargenesis-design/src/main/resources/examples/blueprint.json', import.meta.url))
  const canonicalized = spawnSync(java, ['-Xmx128m', '-XX:ActiveProcessorCount=2', '-cp', pluginJar,
    'dev.stargenesis.design.DesignExchangeCli', 'canonicalize'], { input: example, timeout: 30_000 })
  assert.equal(canonicalized.status, 0, canonicalized.stderr?.toString())
  const document = canonicalized.stdout, author = JSON.parse(document).metadata.author
  const { privateKey } = generateKeyPairSync('ed25519'), key = signingKeyInfo(privateKey)
  const encoded = signDesignArtifact(document, privateKey, author), hash = sha(encoded)
  assert.equal(verifyDesignSignature(encoded, author, key.keyFingerprint).signatureValid, true)
  result.artifact = { hash, author, ...key, document_sha256: sha(document), example_sha256: sha(example) }
  writeFileSync(join(fixtures, 'blueprint.json'), document)
  writeFileSync(join(fixtures, 'blueprint.sgdesign'), encoded)
  mkdirSync(join(data, 'design-imports'))
  copyFileSync(join(fixtures, 'blueprint.sgdesign'), join(data, 'design-imports', 'blueprint.sgdesign'))
  const record = join(archive, `${hash}.sgdesign`), failure = 'Design signing operation failed:'
  const importCommand = 'genesis design import blueprint', inspectCommand = `genesis design inspect ${hash}`
  async function failedReads(label, includeImport = true) {
    const list = await command('genesis design imports', failure)
    const inspect = await command(inspectCommand, failure)
    check(`${label}_read_errors`, !list.includes('Signed design archive | records=0')
      && !inspect.includes('No signed design matches that artifact hash.') && !inspect.includes('Signed design |'))
    if (includeImport) {
      const imported = await command(importCommand, failure)
      check(`${label}_import_error`, !imported.includes('签名已验证，设计已归档'))
    }
  }
  async function preserved(label) {
    await command('genesis design imports', 'Signed design archive | records=1')
    await command(inspectCommand, `Ed25519=${key.keyFingerprint}`)
    check(`${label}_exact_archive_restored`, readFileSync(record).equals(encoded)
      && readdirSync(archive).filter(name => name.endsWith('.sgdesign')).length === 1)
  }
  await startServer()
  await command('genesis design imports', 'Signed design archive | records=0')
  await command(inspectCommand, 'No signed design matches that artifact hash.')
  check('genuinely_absent_archive_is_empty', !existsSync(record))
  await command(`genesis design trust ${author} ${key.publicKeyBase64}`, `Trusted Ed25519 publisher ${author}`)
  await command(importCommand, `artifact-sha256=${hash}`)
  await command(importCommand, `artifact-sha256=${hash}`)
  await preserved('initial_duplicate_import')
  copyFileSync(record, join(fixtures, 'archive-before.sgdesign'))
  for (const [name, path, mode] of [['parent', data, 0o600], ['archive', archive, 0o600], ['record', record, 0o000]]) {
    const originalMode = statSync(path).mode & 0o777
    try {
      chmodSync(path, mode); assert.throws(() => readFileSync(record), { code: 'EACCES' })
      await failedReads(`${name}_denied`)
    } finally { chmodSync(path, originalMode) }
    await preserved(`${name}_repaired`)
  }
  for (const [name, path] of [['archive', archive], ['record', record]]) {
    for (const dangling of [false, true]) {
      const label = `${name}_${dangling ? 'dangling' : 'readable'}_link`, saved = join(fixtures, 'link-backup')
      renameSync(path, saved)
      try {
        symlinkSync(dangling ? join(fixtures, 'missing') : saved, path)
        await failedReads(label)
        check(`${label}_preserved`, lstatSync(path).isSymbolicLink()
          && readFileSync(name === 'archive' ? join(saved, `${hash}.sgdesign`) : saved).equals(encoded))
      } finally { unlinkSync(path); renameSync(saved, path) }
      await preserved(`${label}_repaired`)
    }
  }
  const renamed = join(archive, `${'0'.repeat(64)}.sgdesign`)
  renameSync(record, renamed)
  try {
    await command('genesis design imports', failure)
    await command(`genesis design inspect ${'0'.repeat(64)}`, failure)
    check('wrong_artifact_filename_rejected', readFileSync(renamed).equals(encoded))
  } finally { renameSync(renamed, record) }
  const damaged = Buffer.from(encoded); damaged[damaged.length - 1] ^= 1
  try { writeFileSync(record, damaged); await failedReads('corrupted_package') }
  finally { writeFileSync(record, encoded) }
  await preserved('corruption_repaired')
  await command(`genesis design revoke ${author}`, `Revoked design signing trust for ${author}`)
  await command(importCommand, 'Design signing operation failed: Design signing key is not trusted for this author')
  await preserved('revoked_publisher_archive')
  check('revocation_does_not_authorize_reimport', !existsSync(join(data, 'design-trust', `${author}.key`)))
  await stopServer()
  await startServer()
  await command('genesis design keys', 'Trusted design publishers | count=0')
  await command(importCommand, 'Design signing operation failed: Design signing key is not trusted for this author')
  await preserved('restart_with_revoked_publisher')
  copyFileSync(record, join(fixtures, 'archive-after.sgdesign'))
  check('real_settlement_disabled', /allow-real-settlement:\s*false/.test(readFileSync(join(data, 'config.yml'), 'utf8')))
  await stopServer()
  check('two_clean_server_lifecycles', result.lifecycles.length === 2 && result.lifecycles.every(r => r.ready && r.exit_code === 0))
  result.passed = Object.values(result.checks).every(Boolean)
} catch (error) {
  result.error = error.stack ?? String(error); process.exitCode = 1
} finally {
  try { await stopServer() } catch (error) { result.cleanup_error = String(error); result.passed = false; process.exitCode = 1 }
  result.lifecycle = 'completed'; result.completed_at = new Date().toISOString()
  result.server_log_sha256 = existsSync(serverLog) ? fileHash(serverLog) : null
  result.command_log_sha256 = existsSync(commandLog) ? fileHash(commandLog) : null
  writeBenchmarkResult(resultPath, result)
  console.log(JSON.stringify({ passed: result.passed, checks: Object.keys(result.checks).length,
    result: resultPath, error: result.error, cleanup_error: result.cleanup_error }, null, 2))
}

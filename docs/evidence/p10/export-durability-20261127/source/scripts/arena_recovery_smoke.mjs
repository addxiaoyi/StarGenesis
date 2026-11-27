/** Real Paper/Folia signed-approval recovery, with a POSIX publication write fault. */
import assert from 'node:assert/strict'
import { spawn, spawnSync, execFileSync } from 'node:child_process'
import { createHash, generateKeyPairSync } from 'node:crypto'
import { appendFileSync, chmodSync, copyFileSync, cpSync, existsSync, lstatSync, mkdirSync,
  readFileSync, readdirSync, renameSync, statSync, symlinkSync, unlinkSync, writeFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import net from 'node:net'
import { delimiter, dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { parseArgs } from 'node:util'
import { arenaReviewerKeyInfo, signArenaReview, verifyArenaReview } from './arena_review_sign.mjs'
import { verifyArenaReviewPaths } from './arena_review_path_scenario.mjs'
import { captureBenchmarkServerIo, cleanupBenchmarkResources, monitorBenchmarkBot,
  waitForBenchmarkBot, writeBenchmarkResult } from './server_benchmark.mjs'

const { values: args } = parseArgs({ options: {
  kind: { type: 'string' }, java: { type: 'string', default: 'java' },
  'server-jar': { type: 'string' }, 'plugin-jar': { type: 'string' },
  'runtime-directory': { type: 'string' }, directory: { type: 'string' },
  result: { type: 'string' }, eula: { type: 'string' },
  'client-module-directory': { type: 'string', default: '.work/arena-e2e' },
  'trust-storage-access-checks': { type: 'boolean', default: false },
  'review-storage-access-checks': { type: 'boolean', default: false },
  'review-path-checks': { type: 'boolean', default: false },
  'published-storage-access-checks': { type: 'boolean', default: false }, help: { type: 'boolean' }
} })
if (args.help) {
  console.log('node scripts/arena_recovery_smoke.mjs --kind paper|folia --java JAVA '
    + '--server-jar JAR --plugin-jar JAR --runtime-directory BOOTSTRAPPED_DIR '
    + '--directory EMPTY_DIR --result JSON --eula ACCEPTED_FILE [--client-module-directory DIR] '
    + '[--trust-storage-access-checks] [--review-storage-access-checks] [--published-storage-access-checks] '
    + '[--review-path-checks]')
  process.exit(0)
}
for (const name of ['kind', 'server-jar', 'plugin-jar', 'runtime-directory', 'directory', 'result', 'eula'])
  assert.ok(args[name], `Missing --${name}`)
assert.ok(['paper', 'folia'].includes(args.kind), 'Expected --kind paper or folia')
assert.ok(process.platform !== 'win32' && process.getuid?.() !== 0,
  'Publication fault requires a non-root POSIX user whose directory write permissions are enforced')
assert.match(readFileSync(resolve(args.eula), 'utf8'), /^eula=true\s*$/m,
  'Supply an existing accepted eula.txt')

const directory = resolve(args.directory)
assert.ok(!existsSync(directory) || readdirSync(directory).length === 0, 'Use an empty test directory')
const runtime = resolve(args['runtime-directory'])
const pluginJar = resolve(args['plugin-jar'])
const serverJar = resolve(args['server-jar'])
const java = /[/\\]/.test(args.java) ? resolve(args.java) : args.java
const javac = /[/\\]/.test(java) ? join(dirname(java), 'javac') : 'javac'
const scriptDirectory = dirname(fileURLToPath(import.meta.url))
const data = join(directory, 'plugins', 'StarGenesis')
const fixtures = join(directory, 'fixtures')
const serverLog = join(directory, 'server.log')
const commandLog = join(directory, 'commands.log')
const resultPath = resolve(args.result)
const { createBot } = createRequire(join(resolve(args['client-module-directory']), 'package.json'))('mineflayer')
const sha = bytes => createHash('sha256').update(bytes).digest('hex')
const fileHash = path => sha(readFileSync(path))
function offlineUuid(name) {
  const bytes = createHash('md5').update(`OfflinePlayer:${name}`).digest()
  bytes[6] = (bytes[6] & 15) | 48
  bytes[8] = (bytes[8] & 63) | 128
  return uuid(bytes)
}
function uuid(bytes) {
  const hex = bytes.toString('hex')
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`
}
const author = offlineUuid('SgRecoveryAuthor')
const editor = offlineUuid('SgRecoveryEditor')
const reviewerName = 'SgRecoveryJudge'
const reviewer = offlineUuid(reviewerName)
const reviewerPem = generateKeyPairSync('ed25519').privateKey.export({ type: 'pkcs8', format: 'pem' })
const reviewerKey = arenaReviewerKeyInfo(reviewerPem)
const javaVersion = spawnSync(java, ['-version'], { encoding: 'utf8' })
assert.equal(javaVersion.status, 0, 'Java runtime is unavailable')
const checks = {}
const result = {
  phase: 'P7 signed approval recovery on a real server', lifecycle: 'running', passed: false,
  kind: args.kind, started_at: new Date().toISOString(), checks, restarts: [], approvals: {},
  plugin_sha256: fileHash(pluginJar), server_sha256: fileHash(serverJar),
  script_sha256: fileHash(fileURLToPath(import.meta.url)),
  trust_storage_access_checks: args['trust-storage-access-checks'],
  review_storage_access_checks: args['review-storage-access-checks'],
  review_path_checks: args['review-path-checks'],
  published_storage_access_checks: args['published-storage-access-checks'],
  fixture_source_sha256: fileHash(join(scriptDirectory, 'fixtures', 'ArenaRecoveryFixtures.java')),
  java: `${javaVersion.stdout}${javaVersion.stderr}`.trim(),
  reviewer, reviewer_fingerprint: reviewerKey.keyFingerprint,
  scope: 'Real approve/import/query/recover commands, one offline Minecraft reviewer, POSIX write denial '
    + 'after decision persistence, and two normal restarts. Baseline releases and the editor submission '
    + 'are prepared offline through production storage APIs. No human, power-loss or real-settlement acceptance.'
}
let server, monitor, bot, closing = false, asynchronousFailure
let output = '', messages = [], port
const permissions = new Map()
const fail = error => { asynchronousFailure ??= error }
const check = (name, condition) => {
  checks[name] = Boolean(condition)
  assert.ok(condition, name)
  writeBenchmarkResult(resultPath, result)
}
async function until(predicate, label, timeout = 20_000) {
  const deadline = Date.now() + timeout
  while (!predicate()) {
    if (asynchronousFailure) throw asynchronousFailure
    if (server && (server.exitCode !== null || server.signalCode !== null))
      throw new Error(`Server exited while waiting for ${label}: ${server.exitCode}/${server.signalCode}`)
    if (Date.now() > deadline) throw new Error(`Timed out: ${label}; chat=${JSON.stringify(messages.slice(-8))}`)
    await new Promise(resolvePromise => setTimeout(resolvePromise, 50))
  }
  if (asynchronousFailure) throw asynchronousFailure
}
async function consoleCommand(command, expected) {
  const start = output.length
  appendFileSync(commandLog, `CONSOLE > ${command}\n`)
  server.stdin.write(`${command}\n`)
  await until(() => output.slice(start).includes(expected), expected)
  return output.slice(start)
}
async function playerCommand(command, expected) {
  const start = messages.length
  appendFileSync(commandLog, `PLAYER > ${command}\n`)
  bot.chat(`/${command}`)
  await until(() => messages.slice(start).some(message => message.includes(expected)), expected)
  return messages.slice(start)
}

async function verifyTrustStorageAccess(document) {
  const snapshotDirectory = join(fixtures, 'trust-snapshots')
  mkdirSync(snapshotDirectory)
  const publisherKey = readFileSync(join(fixtures, 'author-public-key.txt'), 'utf8')
  const stores = [
    { name: 'publisher', id: author, directory: 'design-trust', key: publisherKey,
      list: 'genesis design keys', count: 'Trusted design publishers | count=',
      trust: `genesis design trust ${author} ${publisherKey}`, trusted: `Trusted Ed25519 publisher ${author}`,
      revoke: `genesis design revoke ${author}`, revoked: `Revoked design signing trust for ${author}`,
      missing: `No trusted design key for ${author}` },
    { name: 'reviewer', id: reviewer, directory: 'arena-review-trust', key: reviewerKey.publicKeyBase64,
      list: 'genesis design reviewers list', count: 'Trusted arena reviewers | count=',
      trust: `genesis design reviewers trust ${reviewer} ${reviewerKey.publicKeyBase64}`,
      trusted: `Trusted arena reviewer ${reviewer}`,
      revoke: `genesis design reviewers revoke ${reviewer}`, revoked: `Revoked arena reviewer signing trust for ${reviewer}`,
      missing: `No trusted arena reviewer key for ${reviewer}` }
  ]
  const hash = document.metadata.hash
  const pendingBytes = readFileSync(pendingPath(hash))
  result.trust_records = []
  for (const store of stores) {
    store.path = join(data, store.directory, `${store.id}.key`)
    store.original = readFileSync(store.path)
    const snapshot = join(snapshotDirectory, `${store.name}-original.key`)
    copyFileSync(store.path, snapshot)
    result.trust_records.push({ name: store.name, id: store.id, public_key_base64: store.key,
      record_sha256: sha(store.original), snapshot })
  }
  const failure = 'Design signing operation failed:'
  async function failedMutation(store, label) {
    const listed = await consoleCommand(store.list, failure)
    const revoked = await consoleCommand(store.revoke, failure)
    const trusted = await consoleCommand(store.trust, failure)
    check(`${label}_reported_errors`, !listed.includes(`${store.count}0`)
      && !revoked.includes(store.missing) && !revoked.includes(store.revoked) && !trusted.includes(store.trusted))
  }
  async function verifySignatureFailure(store, label, missing = false) {
    if (store.name === 'publisher') {
      const response = await consoleCommand('genesis design import success', failure)
      check(`${label}_signed_import_rejected`, response.includes(missing
        ? 'Design signing key is not trusted for this author' : 'Cannot read trusted publisher key'))
    } else {
      const reason = 'Trust access check'
      const reject = signArenaReview({ privateKeyPem: reviewerPem, hash, reviewer, decision: 'reject', reason }).signatureBase64
      const expected = missing ? 'No trusted Ed25519 key is pinned for this reviewer'
        : 'Cannot read trusted arena reviewer key'
      await playerCommand(`genesis arena approve ${hash} ${signature(document)}`,
        `竞技规则集审核未通过：${expected}`)
      await playerCommand(`genesis arena reject ${hash} ${reject} ${reason}`,
        `竞技规则集审核未完成：${expected}`)
      check(`${label}_approve_and_reject_reported_errors`, true)
    }
    check(`${label}_no_decision_or_release`, !existsSync(decisionPath(hash))
      && !existsSync(releasePath(document)) && readFileSync(pendingPath(hash)).equals(pendingBytes))
  }
  function preserve(store, label) {
    check(`${label}_record_preserved`, readFileSync(store.path).equals(store.original))
  }
  async function withMode(path, mode, operation) {
    const original = statSync(path).mode & 0o777
    try { chmodSync(path, mode); await operation() }
    finally { chmodSync(path, original) }
  }

  await withMode(data, 0o600, async () => {
    for (const store of stores) {
      assert.throws(() => readFileSync(store.path), { code: 'EACCES' })
      await failedMutation(store, `${store.name}_parent_search_denied`)
    }
  })
  for (const store of stores) {
    preserve(store, `${store.name}_parent_repaired`)
    await withMode(dirname(store.path), 0o600, async () => {
      assert.throws(() => readFileSync(store.path), { code: 'EACCES' })
      await failedMutation(store, `${store.name}_directory_search_denied`)
      await verifySignatureFailure(store, `${store.name}_directory_search_denied`)
    })
    preserve(store, `${store.name}_directory_repaired`)
    await withMode(store.path, 0o000, async () => {
      assert.throws(() => readFileSync(store.path), { code: 'EACCES' })
      await consoleCommand(store.list, failure)
      await verifySignatureFailure(store, `${store.name}_record_read_denied`)
    })
    preserve(store, `${store.name}_record_repaired`)
    await withMode(dirname(store.path), 0o555, async () => {
      assert.throws(() => writeFileSync(join(dirname(store.path), 'write-probe.tmp'), ''), { code: 'EACCES' })
      await consoleCommand(store.revoke, failure)
      await consoleCommand(store.trust, failure)
    })
    preserve(store, `${store.name}_write_failure`)
    for (const dangling of [false, true]) {
      const saved = join(snapshotDirectory, `${store.name}-link-backup.key`)
      renameSync(store.path, saved)
      try {
        symlinkSync(dangling ? join(snapshotDirectory, 'missing.key') : saved, store.path)
        await failedMutation(store, `${store.name}_${dangling ? 'dangling' : 'readable'}_link`)
        await verifySignatureFailure(store, `${store.name}_${dangling ? 'dangling' : 'readable'}_link`)
        check(`${store.name}_${dangling ? 'dangling' : 'readable'}_link_preserved`,
          lstatSync(store.path).isSymbolicLink() && readFileSync(saved).equals(store.original))
      } finally { unlinkSync(store.path); renameSync(saved, store.path) }
    }
    await consoleCommand(store.revoke, store.revoked)
    check(`${store.name}_revoked_after_repair`, !existsSync(store.path))
    await consoleCommand(store.list, `${store.count}0`)
    await consoleCommand(store.revoke, store.missing)
    await verifySignatureFailure(store, `${store.name}_revoked`, true)
    await consoleCommand(store.trust, store.trusted)
    await consoleCommand(store.list, `${store.count}1`)
    preserve(store, `${store.name}_retrusted`)
    copyFileSync(store.path, join(snapshotDirectory, `${store.name}-restored.key`))
  }
}

async function verifyReviewStorageAccess(document) {
  const snapshots = join(fixtures, 'review-snapshots')
  mkdirSync(snapshots)
  const hash = document.metadata.hash
  const decision = decisionPath(hash), pending = pendingPath(hash)
  const originals = { decision: readFileSync(decision), pending: readFileSync(pending) }
  copyFileSync(decision, join(snapshots, 'approved.decision'))
  copyFileSync(pending, join(snapshots, 'approved.submission'))
  const archiveFailure = 'Arena review archive could not be read; no decision state is available.'
  async function failedRecovery(label) {
    const response = await consoleCommand(`genesis arena recover ${hash} ${reviewer} ${signature(document)}`,
      'Arena approval recovery failed:')
    check(`${label}_recovery_reports_access_error`, !response.includes('No persisted arena approval exists')
      && !response.includes('Recovered approved arena release'))
  }
  async function decisionQueries(label) {
    const listed = await consoleCommand('genesis arena decisions', archiveFailure)
    const inspected = await consoleCommand(`genesis arena decision ${hash}`, archiveFailure)
    check(`${label}_queries_report_errors`, !listed.includes('Arena review decisions | records=0')
      && !inspected.includes('Unknown arena review decision.'))
  }
  async function pendingQueries(label) {
    await playerCommand('genesis arena review', 'Arena review queue could not be read; no candidate state is available.')
    const imported = await consoleCommand('genesis design import success', 'Design signing operation failed:')
    check(`${label}_pending_read_and_resubmit_rejected`, !imported.includes('已提交'))
  }
  async function preserved(label) {
    check(`${label}_review_bytes_preserved`, readFileSync(decision).equals(originals.decision)
      && readFileSync(pending).equals(originals.pending) && !existsSync(releasePath(document)))
    await consoleCommand(`genesis arena decision ${hash}`, 'publication=APPROVED_AWAITING_PUBLICATION')
    await playerCommand('genesis arena review', '待审核竞技规则集 | records=3 | page=1/1')
  }
  async function withMode(path, mode, unreadable, operation) {
    const original = statSync(path).mode & 0o777
    try {
      chmodSync(path, mode)
      assert.throws(() => readFileSync(unreadable), { code: 'EACCES' })
      await operation()
    } finally { chmodSync(path, original) }
  }
  await withMode(join(data, 'arena-reviews'), 0o600, decision, async () => {
    await decisionQueries('review_parent_denied')
    await pendingQueries('review_parent_denied')
    await failedRecovery('review_parent_denied')
  })
  await preserved('review_parent_repaired')
  for (const [name, path] of [['decision', decision], ['pending', pending]]) {
    for (const file of [false, true]) {
      const label = `review_${name}_${file ? 'file' : 'directory'}_denied`
      await withMode(file ? path : dirname(path), file ? 0o000 : 0o600, path, async () => {
        if (name === 'decision') await decisionQueries(label)
        else await pendingQueries(label)
        await failedRecovery(label)
      })
      await preserved(label + '_repaired')
    }
    for (const dangling of [false, true]) {
      const label = `review_${name}_${dangling ? 'dangling' : 'readable'}_link`
      const saved = join(snapshots, `${name}-backup`)
      renameSync(path, saved)
      try {
        symlinkSync(dangling ? join(snapshots, 'missing-record') : saved, path)
        if (name === 'decision') await decisionQueries(label)
        else await pendingQueries(label)
        await failedRecovery(label)
        check(`${label}_preserved`, lstatSync(path).isSymbolicLink() && readFileSync(saved).equals(originals[name]))
      } finally { unlinkSync(path); renameSync(saved, path) }
      await preserved(label + '_repaired')
    }
  }
  copyFileSync(decision, join(snapshots, 'restored.decision'))
  copyFileSync(pending, join(snapshots, 'restored.submission'))
}

async function verifyPublishedStorageAccess(document, dependency) {
  const snapshots = join(fixtures, 'published-snapshots')
  mkdirSync(snapshots)
  const catalog = join(data, 'published-designs'), dependencyPath = releasePath(dependency)
  const identity = dirname(dependencyPath), hash = document.metadata.hash
  const original = readFileSync(dependencyPath)
  copyFileSync(dependencyPath, join(snapshots, 'dependency-before.json'))
  copyFileSync(decisionPath(hash), join(snapshots, 'approved.decision'))
  copyFileSync(pendingPath(hash), join(snapshots, 'approved.submission'))
  async function denied(label) {
    const listed = await playerCommand('genesis arena releases', '无法读取竞技规则集发布目录：')
    const inspected = await consoleCommand(`genesis arena decision ${hash}`,
      'Arena review archive could not be read; no decision state is available.')
    const recovered = await consoleCommand(`genesis arena recover ${hash} ${reviewer} ${signature(document)}`,
      'Arena approval recovery failed:')
    check(`${label}_queries_and_recovery_report_errors`,
      !listed.some(line => line.startsWith('已发布竞技规则集 '))
      && !inspected.includes('publication=') && !recovered.includes('Recovered approved arena release'))
    const imported = await consoleCommand('genesis design import dependent', 'Design signing operation failed:')
    check(`${label}_exact_dependency_import_rejected`, !imported.includes('规则集已提交审核')
      && !imported.includes('Missing exact published dependency'))
  }
  async function preserved(label) {
    check(`${label}_original_dependency_preserved`, readFileSync(dependencyPath).equals(original))
    check(`${label}_original_approval_preserved`, fileHash(decisionPath(hash)) === result.approvals.dependent.decision_sha256
      && fileHash(pendingPath(hash)) === result.approvals.dependent.pending_sha256
      && !existsSync(releasePath(document)))
    await playerCommand('genesis arena releases', '已发布竞技规则集 1/1 | 可见版本 4')
    await consoleCommand(`genesis arena decision ${hash}`, 'publication=APPROVED_AWAITING_PUBLICATION')
  }
  for (const [name, path, mode] of [['catalog', catalog, 0o600], ['identity', identity, 0o000],
    ['record', dependencyPath, 0o000]]) {
    const originalMode = statSync(path).mode & 0o777
    try {
      chmodSync(path, mode)
      assert.throws(() => readFileSync(dependencyPath), { code: 'EACCES' })
      await denied(`published_${name}_denied`)
    } finally { chmodSync(path, originalMode) }
    await preserved(`published_${name}_repaired`)
  }
  for (const [name, path] of [['catalog', catalog], ['identity', identity], ['record', dependencyPath]]) {
    for (const dangling of [false, true]) {
      const label = `published_${name}_${dangling ? 'dangling' : 'readable'}_link`
      const saved = join(snapshots, `${name}-backup`)
      renameSync(path, saved)
      try {
        symlinkSync(dangling ? join(snapshots, 'missing-path') : saved, path)
        await denied(label)
        check(`${label}_kept_as_link`, lstatSync(path).isSymbolicLink())
      } finally { unlinkSync(path); renameSync(saved, path) }
      await preserved(`${label}_repaired`)
    }
  }
  const wrongName = join(identity, `0.0.0-${'0'.repeat(64)}.json`)
  renameSync(dependencyPath, wrongName)
  try {
    await playerCommand('genesis arena releases', '无法读取竞技规则集发布目录：Published release identity does not match its path')
    await consoleCommand(`genesis arena decision ${hash}`, 'Arena review archive could not be read; no decision state is available.')
    await consoleCommand(`genesis arena recover ${hash} ${reviewer} ${signature(document)}`,
      'Arena approval recovery failed: Published release identity does not match its path')
    check('published_renamed_record_rejected', readFileSync(wrongName).equals(original))
  } finally { renameSync(wrongName, dependencyPath) }
  await preserved('published_name_repaired')
  copyFileSync(dependencyPath, join(snapshots, 'dependency-after.json'))
  copyFileSync(decisionPath(hash), join(snapshots, 'restored.decision'))
  copyFileSync(pendingPath(hash), join(snapshots, 'restored.submission'))
}
function releasePath(document) {
  const metadata = document.metadata
  return join(data, 'published-designs', sha(metadata.id.value), `${metadata.version}-${metadata.hash}.json`)
}
const pendingPath = hash => join(data, 'arena-reviews', 'pending', `${hash}.submission`)
const decisionPath = hash => join(data, 'arena-reviews', 'decisions', `${hash}.decision`)
function signature(document) {
  return signArenaReview({ privateKeyPem: reviewerPem, hash: document.metadata.hash,
    reviewer, decision: 'approve' }).signatureBase64
}
function verifyApproval(document, expectedSubmitter) {
  const hash = document.metadata.hash
  const encoded = readFileSync(decisionPath(hash))
  assert.ok(encoded.length <= 2048)
  const payload = encoded.subarray(0, -32)
  assert.equal(sha(payload), encoded.subarray(-32).toString('hex'))
  let offset = 0
  const take = count => { const value = payload.subarray(offset, offset + count); offset += count; return value }
  const int = () => take(4).readUInt32BE()
  const short = () => take(2).readUInt16BE()
  const utf = () => take(short()).toString('utf8') // Approval strings are empty or ASCII fingerprints.
  assert.equal(int(), 0x53475231)
  assert.equal(int(), 3)
  assert.equal(take(32).toString('hex'), hash)
  assert.equal(take(1)[0], 1)
  assert.equal(uuid(take(16)), expectedSubmitter)
  assert.equal(uuid(take(16)), reviewer)
  take(8) // Server timestamp is outside the signed statement.
  assert.equal(utf(), '')
  const authorFingerprint = utf()
  assert.equal(utf(), reviewerKey.keyFingerprint)
  const publicKeyBase64 = take(short()).toString('base64')
  const signatureBase64 = take(short()).toString('base64')
  assert.equal(offset, payload.length)
  assert.equal(publicKeyBase64, reviewerKey.publicKeyBase64)
  assert.equal(signatureBase64, signature(document))
  assert.equal(verifyArenaReview({ hash, reviewer, decision: 'approve', publicKeyBase64,
    signatureBase64, expectedFingerprint: reviewerKey.keyFingerprint }).valid, true)
  return { decision_sha256: sha(encoded), pending_sha256: fileHash(pendingPath(hash)),
    candidate_hash: hash, author_fingerprint: authorFingerprint, signature: signatureBase64 }
}
function preservePending(name, document) {
  const previous = result.approvals[name]
  check(`${name}_pending_and_decision_unchanged`,
    fileHash(pendingPath(document.metadata.hash)) === previous.pending_sha256
      && fileHash(decisionPath(document.metadata.hash)) === previous.decision_sha256
      && !existsSync(releasePath(document)))
}
function denyWrites(document) {
  const path = dirname(releasePath(document))
  mkdirSync(path, { recursive: true })
  permissions.set(path, statSync(path).mode & 0o777)
  chmodSync(path, 0o555)
  // Fail before approval if the host ignores the fault (root/ACL/filesystem behavior).
  assert.throws(() => writeFileSync(join(path, 'write-probe.tmp'), ''), { code: 'EACCES' })
}
function restoreWrites() {
  for (const [path, mode] of permissions) chmodSync(path, mode)
  permissions.clear()
}
async function startServer(connectReviewer) {
  output = ''; messages = []; closing = false
  const run = { pid: null, ready: false, exit_code: null }
  result.restarts.push(run)
  const logStart = `\n--- server start ${result.restarts.length} ---\n`
  appendFileSync(serverLog, logStart)
  server = spawn(java, ['-Xms128M', '-Xmx512M', '-XX:ActiveProcessorCount=4', '-jar', serverJar, '--nogui'],
    { cwd: directory, stdio: ['pipe', 'pipe', 'pipe'] })
  run.pid = server.pid
  server.on('error', fail)
  server.on('exit', (code, signal) => { run.exit_code = code; run.signal = signal })
  monitor = captureBenchmarkServerIo(server, chunk => {
    const text = chunk.toString('utf8').replace(/\u001b\[[0-?]*[ -/]*[@-~]/g, '')
    output += text
    appendFileSync(serverLog, text)
  }, fail)
  await until(() => output.includes('Done ('), 'server startup', 180_000)
  const identity = output.match(/This server is running (Paper|Folia) version (\S+)/)
  assert.equal(identity?.[1].toLowerCase(), args.kind)
  result.server_version = identity[2]
  assert.ok(output.includes('StarGenesis ready | phases=P1-P10 development'))
  assert.ok(output.includes('real-settlement=disabled'))
  run.ready = true
  if (connectReviewer) {
    bot = createBot({ host: '127.0.0.1', port, username: reviewerName, auth: 'offline', version: '1.21.11' })
    monitorBenchmarkBot(bot, reviewerName, { events: [] }, () => closing, fail)
    bot.on('messagestr', message => {
      messages.push(message)
      try { appendFileSync(commandLog, `PLAYER < ${message}\n`) } catch (error) { fail(error) }
    })
    await waitForBenchmarkBot(bot, reviewerName)
    assert.equal(bot.player.uuid, reviewer)
    await consoleCommand(`op ${reviewerName}`, `Made ${reviewerName} a server operator`)
  }
  writeBenchmarkResult(resultPath, result)
}
async function stopServer() {
  closing = true
  const errors = await cleanupBenchmarkResources(bot ? [bot] : [], server, monitor)
  // Bound cleanup even if SIGTERM cannot stop the owned JVM.
  if (server && monitor && !monitor.isClosed()) {
    server.kill('SIGKILL')
    await Promise.race([monitor.completion, new Promise(resolvePromise => setTimeout(resolvePromise, 5000))])
  }
  bot = null
  if (server) assert.equal(server.exitCode, 0, `Expected normal stop; errors=${JSON.stringify(errors)}`)
  assert.deepEqual(errors, [])
  server = null
  monitor = null
}
async function recover(document, expected, reviewerId = reviewer, proof = signature(document)) {
  await consoleCommand(`genesis arena recover ${document.metadata.hash} ${reviewerId} ${proof}`, expected)
}
async function inspect(document, state) {
  await consoleCommand(`genesis arena decision ${document.metadata.hash}`, `publication=${state}`)
}
function assertPublished(name, document) {
  const path = releasePath(document)
  check(`${name}_published_exactly_once`, existsSync(path)
    && JSON.parse(readFileSync(path, 'utf8')).metadata.hash === document.metadata.hash
    && readdirSync(dirname(path)).filter(file => file.endsWith(`-${document.metadata.hash}.json`)).length === 1
    && !existsSync(pendingPath(document.metadata.hash))
    && fileHash(decisionPath(document.metadata.hash)) === result.approvals[name].decision_sha256)
}

try {
  mkdirSync(data, { recursive: true })
  writeBenchmarkResult(resultPath, result)
  copyFileSync(resolve(args.eula), join(directory, 'eula.txt'))
  copyFileSync(pluginJar, join(directory, 'plugins', 'StarGenesis.jar'))
  for (const name of ['cache', 'libraries', 'versions']) cpSync(join(runtime, name), join(directory, name), { recursive: true })
  mkdirSync(join(directory, 'config'))
  copyFileSync(join(runtime, 'config', 'paper-global.yml'), join(directory, 'config', 'paper-global.yml'))
  const socket = net.createServer()
  await new Promise((resolvePromise, reject) => {
    socket.once('error', reject)
    socket.listen(0, '127.0.0.1', resolvePromise)
  })
  port = socket.address().port
  await new Promise(resolvePromise => socket.close(resolvePromise))
  writeFileSync(join(directory, 'server.properties'), [
    'server-ip=127.0.0.1', `server-port=${port}`, 'online-mode=false', 'enable-rcon=false',
    'view-distance=2', 'simulation-distance=2', 'spawn-protection=0', 'max-players=4',
    'level-type=minecraft:flat', 'generate-structures=false', 'max-tick-time=60000',
    'generator-settings={"layers":[{"block":"minecraft:bedrock","height":1}],"biome":"minecraft:plains"}', ''
  ].join('\n'))
  if (args.kind === 'folia') writeFileSync(join(directory, 'config', 'folia-global.yml'),
    '_version: 1\nthreaded-regions:\n  threads: 2\n')
  const classes = join(directory, 'fixture-classes')
  execFileSync(javac, ['-cp', pluginJar, '-d', classes, join(scriptDirectory, 'fixtures', 'ArenaRecoveryFixtures.java')])
  execFileSync(java, ['-Xmx128M', '-XX:ActiveProcessorCount=2', '-cp', [classes, pluginJar].join(delimiter),
    'dev.stargenesis.paper.ArenaRecoveryFixtures', data, fixtures, author, editor,
    ...(args['review-path-checks'] ? ['review-paths'] : [])])
  const documents = Object.fromEntries(['success', 'dependent', 'acl', 'revoked', 'dependency'].map(name =>
    [name, JSON.parse(readFileSync(join(fixtures, `${name}.json`), 'utf8'))]))
  const { success, dependent, acl, revoked, dependency } = documents
  mkdirSync(join(data, 'design-imports'), { recursive: true })
  for (const name of ['success', 'dependent', 'revoked'])
    copyFileSync(join(fixtures, `${name}.sgdesign`), join(data, 'design-imports', `${name}.sgdesign`))

  await startServer(true)
  await consoleCommand(`genesis design trust ${author} ${readFileSync(join(fixtures, 'author-public-key.txt'), 'utf8')}`,
    `Trusted Ed25519 publisher ${author}`)
  await consoleCommand(`genesis design reviewers trust ${reviewer} ${reviewerKey.publicKeyBase64}`,
    `Trusted arena reviewer ${reviewer}`)
  for (const name of ['success', 'dependent'])
    await consoleCommand(`genesis design import ${name}`, documents[name].metadata.hash)
  if (args['trust-storage-access-checks']) await verifyTrustStorageAccess(success)
  for (const name of ['success', 'dependent', 'acl']) {
    const document = documents[name]
    denyWrites(document)
    await playerCommand(`genesis arena approve ${document.metadata.hash} ${signature(document)}`, '竞技规则集审核未通过：')
    result.approvals[name] = verifyApproval(document, name === 'acl' ? editor : author)
    check(`${name}_signed_decision_persisted_before_failed_publication`,
      !existsSync(releasePath(document)) && existsSync(pendingPath(document.metadata.hash)))
    await inspect(document, 'APPROVED_AWAITING_PUBLICATION')
    preservePending(name, document)
  }
  restoreWrites()
  if (args['review-storage-access-checks']) await verifyReviewStorageAccess(success)
  if (args['published-storage-access-checks']) await verifyPublishedStorageAccess(dependent, dependency)
  if (args['review-path-checks']) await verifyArenaReviewPaths({ data, fixtures, consoleCommand, playerCommand,
    check, result, reviewer, reviewerPem, pendingPath, decisionPath, releasePath, document: success })
  // Publish the author's revocation through the same real import and signed approval path.
  await consoleCommand('genesis design import revoked', revoked.metadata.hash)
  await playerCommand(`genesis arena approve ${revoked.metadata.hash} ${signature(revoked)}`, '已审核并发布')
  check('author_revocation_published', existsSync(releasePath(revoked)))
  await consoleCommand(`genesis design reviewers revoke ${reviewer}`, 'Revoked arena reviewer signing trust')
  await stopServer()
  const dependencyPath = releasePath(dependency)
  const dependencyBackup = join(fixtures, 'dependency-release.backup')
  renameSync(dependencyPath, dependencyBackup)

  await startServer(false)
  for (const name of ['success', 'dependent', 'acl']) {
    await inspect(documents[name], 'APPROVED_AWAITING_PUBLICATION')
    preservePending(name, documents[name])
  }
  await recover(success, 'Recovery reviewer does not match the immutable arena approval', editor)
  preservePending('success', success)
  const wrongProof = Buffer.from(signature(success), 'base64'); wrongProof[0] ^= 1
  await recover(success, 'Retry signature does not match the immutable arena review decision', reviewer,
    wrongProof.toString('base64'))
  preservePending('success', success)
  check('wrong_reviewer_and_signature_rejected', true)
  await recover(acl, 'Actor is not authorized by the latest published arena release')
  preservePending('acl', acl)
  check('revoked_editor_recovery_rejected', true)
  await recover(dependent, 'Missing exact published dependency recovery:dependency@1.0.0')
  preservePending('dependent', dependent)
  check('missing_dependency_recovery_rejected', true)
  // A second write failure on the console recovery path must also remain retryable.
  denyWrites(success)
  await recover(success, 'Arena approval recovery failed:')
  preservePending('success', success)
  check('recovery_write_failure_retryable', true)
  restoreWrites()
  await recover(success, `Recovered approved arena release ${success.metadata.id.value}@${success.metadata.version}`)
  assertPublished('success', success)
  const publishedBytes = readFileSync(releasePath(success))
  await inspect(success, 'PUBLISHED')
  await recover(success, 'Recovered approved arena release')
  assertPublished('success', success)
  check('same_boot_recovery_idempotent', readFileSync(releasePath(success)).equals(publishedBytes))
  renameSync(dependencyBackup, dependencyPath)
  await recover(dependent, 'Recovered approved arena release')
  assertPublished('dependent', dependent)
  check('restored_dependency_allows_retry', true)
  await stopServer()

  await startServer(false)
  await recover(success, 'Recovered approved arena release')
  assertPublished('success', success)
  check('second_restart_recovery_idempotent', readFileSync(releasePath(success)).equals(publishedBytes))
  await recover(acl, 'Actor is not authorized by the latest published arena release')
  preservePending('acl', acl)
  await consoleCommand('genesis design reviewers list', 'Trusted arena reviewers | count=0')
  check('persisted_approval_survives_reviewer_trust_revocation', true)
  check('real_settlement_disabled', /allow-real-settlement:\s*false/.test(readFileSync(join(data, 'config.yml'), 'utf8')))
  await stopServer()
  check('three_clean_server_lifecycles', result.restarts.length === 3 && result.restarts.every(run => run.ready && run.exit_code === 0))
  result.passed = Object.values(checks).every(Boolean)
} catch (error) {
  result.error = error.stack ?? String(error)
  process.exitCode = 1
} finally {
  try { restoreWrites() } catch (error) { result.cleanup_error = String(error); result.passed = false; process.exitCode = 1 }
  try { await stopServer() } catch (error) { result.cleanup_error = String(error); result.passed = false; process.exitCode = 1 }
  result.lifecycle = 'completed'
  result.completed_at = new Date().toISOString()
  result.server_log_sha256 = existsSync(serverLog) ? fileHash(serverLog) : null
  result.command_log_sha256 = existsSync(commandLog) ? fileHash(commandLog) : null
  writeBenchmarkResult(resultPath, result)
  console.log(JSON.stringify({ passed: result.passed, checks: Object.keys(checks).length, result: resultPath,
    error: result.error, cleanup_error: result.cleanup_error }, null, 2))
}

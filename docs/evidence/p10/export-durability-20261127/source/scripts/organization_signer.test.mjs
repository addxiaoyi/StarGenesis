/** Real mTLS and packaged-Java interoperability; run after Maven verify. */
import assert from 'node:assert/strict'
import { after, before, test } from 'node:test'
import childProcess, { spawn, spawnSync } from 'node:child_process'
import { createHash, generateKeyPairSync, randomUUID, X509Certificate } from 'node:crypto'
import { chmodSync, copyFileSync, existsSync, lstatSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, renameSync, rmSync, rmdirSync, symlinkSync, unlinkSync, writeFileSync } from 'node:fs'
import { request as httpsRequest } from 'node:https'
import { connect as tcpConnect } from 'node:net'
import { connect as tlsConnect } from 'node:tls'
import { tmpdir } from 'node:os'
import { syncBuiltinESMExports } from 'node:module'
import { join, resolve } from 'node:path'
import { once } from 'node:events'
import { canonicalReceiptJson, SigningAuditLedger, startSigningService } from './organization_signer.mjs'
import { MAX_ARTIFACT_BYTES, signingKeyInfo, verifyDesignSignature } from './design_exchange.mjs'
import { verifyArenaReview } from './arena_review_sign.mjs'

const root = mkdtempSync(join(tmpdir(), 'sg-organization-signing-'))
const password = 'synthetic organization fixture secret only'
const secretName = 'SG_ORG_FIXTURE_PASSPHRASE'
const previousSecret = process.env[secretName]
process.env[secretName] = password
const author = '00000000-0000-0000-0000-000000000001'
const reviewer = '00000000-0000-0000-0000-000000000002'
const jar = resolve(process.env.SGDESIGN_VALIDATOR_JAR ?? 'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar')
const java = resolve(process.env.SGDESIGN_JAVA ?? join(process.env.JAVA_HOME ?? '/usr/lib/jvm/java-21-openjdk-amd64',
  'bin', process.platform === 'win32' ? 'java.exe' : 'java'))
const sha = bytes => createHash('sha256').update(bytes).digest('hex')
const privateWrite = (path, bytes) => writeFileSync(path, bytes, { mode: 0o600 })
let tls, authorKey, reviewerKey, blueprint, arena

function openssl(args) {
  const result = spawnSync('openssl', args, { encoding: 'utf8', timeout: 20_000 })
  assert.equal(result.status, 0, result.stderr)
}
function signingKey(name) {
  const { privateKey } = generateKeyPairSync('ed25519')
  const path = join(root, `${name}.pem`)
  privateWrite(path, privateKey.export({ type: 'pkcs8', format: 'pem', cipher: 'aes-256-cbc', passphrase: password }))
  return { path, ...signingKeyInfo(privateKey) }
}
function leaf(name, usage, caKey, caCert) {
  const key = join(root, `${name}-tls.key`), csr = join(root, `${name}.csr`), cert = join(root, `${name}.crt`)
  const { privateKey } = generateKeyPairSync('rsa', { modulusLength: 2048 })
  privateWrite(key, privateKey.export({ type: 'pkcs8', format: 'pem',
    ...(name === 'server' ? { cipher: 'aes-256-cbc', passphrase: password } : {}) }))
  openssl(['req', '-new', '-key', key, ...(name === 'server' ? ['-passin', `env:${secretName}`] : []),
    '-subj', `/CN=${name}`, '-out', csr])
  const ext = join(root, `${name}.ext`)
  privateWrite(ext, `basicConstraints=critical,CA:FALSE\nkeyUsage=critical,digitalSignature,keyEncipherment\nextendedKeyUsage=${usage}\nsubjectAltName=IP:127.0.0.1\n`)
  openssl(['x509', '-req', '-in', csr, '-CA', caCert, '-CAkey', caKey, '-set_serial', `0x${sha(Buffer.from(name)).slice(0, 16)}`,
    '-days', '2', '-extfile', ext, '-out', cert])
  return { key: readFileSync(key), cert: readFileSync(cert), keyFile: key, certificateFile: cert,
    fingerprint: sha(new X509Certificate(readFileSync(cert)).raw) }
}
before(() => {
  assert.ok(existsSync(jar), 'Build the plugin first')
  const caKey = join(root, 'ca.key'), caCert = join(root, 'ca.crt')
  privateWrite(caKey, generateKeyPairSync('rsa', { modulusLength: 2048 }).privateKey.export({ type: 'pkcs8', format: 'pem' }))
  openssl(['req', '-x509', '-new', '-key', caKey, '-subj', '/CN=StarGenesis fixture CA', '-days', '2', '-out', caCert])
  tls = { caCert, ca: readFileSync(caCert), server: leaf('server', 'serverAuth', caKey, caCert),
    author: leaf('author-client', 'clientAuth', caKey, caCert), reviewer: leaf('reviewer-client', 'clientAuth', caKey, caCert),
    outsider: leaf('ungranted-client', 'clientAuth', caKey, caCert) }
  authorKey = signingKey('author'); reviewerKey = signingKey('reviewer')
  blueprint = readFileSync('stargenesis-design/src/main/resources/examples/blueprint.json')
  arena = readFileSync('stargenesis-design/src/main/resources/examples/arena_ruleset-v2.json')
})
after(() => {
  if (previousSecret === undefined) delete process.env[secretName]; else process.env[secretName] = previousSecret
  rmSync(root, { recursive: true, force: true })
})
function configuration(change = () => {}) {
  const directory = mkdtempSync(join(root, 'case-'))
  const config = { version: 1, listen: { host: '127.0.0.1', port: 0 },
    tls: { keyFile: tls.server.keyFile, passphraseEnv: secretName, certificateFile: tls.server.certificateFile, clientCaFile: tls.caCert },
    validator: { java, jar, sha256: sha(readFileSync(jar)) }, audit: { directory: join(directory, 'audit'), maxRecords: 64 },
    keys: [{ role: 'author', subject: author, privateKeyFile: authorKey.path, passphraseEnv: secretName, fingerprint: authorKey.keyFingerprint },
      { role: 'reviewer', subject: reviewer, privateKeyFile: reviewerKey.path, passphraseEnv: secretName, fingerprint: reviewerKey.keyFingerprint }],
    clients: [{ certificateSha256: tls.author.fingerprint, requestsPerMinute: 600,
      grants: [{ role: 'author', subject: author, namespaces: ['genesis'], kinds: ['BLUEPRINT', 'ARENA_RULESET'] }] },
    { certificateSha256: tls.reviewer.fingerprint, requestsPerMinute: 600,
      grants: [{ role: 'reviewer', subject: reviewer, namespaces: ['genesis'], kinds: ['ARENA_RULESET'] }] }] }
  change(config)
  const path = join(directory, 'config.json'); privateWrite(path, JSON.stringify(config))
  return { config, path, directory }
}
async function fixture(t, change) {
  const setup = configuration(change), service = await startSigningService(setup.path)
  t.after(() => service.close())
  return { ...setup, ...service, service }
}
async function childService(t, configPath, entry = resolve('scripts/organization_signer.mjs')) {
  const child = spawn(process.execPath, [entry, '--config', configPath], { stdio: ['ignore', 'pipe', 'pipe'] })
  t.after(async () => {
    if (child.exitCode === null && child.signalCode === null) {
      const exit = once(child, 'exit'); child.kill('SIGKILL'); await exit
    }
  })
  let output = '', errors = ''
  child.stderr.on('data', chunk => { errors += chunk })
  const port = await new Promise((resolvePromise, rejectPromise) => {
    const timer = setTimeout(() => rejectPromise(new Error(`Signer child startup timeout: ${errors}`)), 10_000)
    child.once('error', error => { clearTimeout(timer); rejectPromise(error) })
    child.stdout.on('data', chunk => {
      output += chunk
      if (output.includes('\n')) { clearTimeout(timer); resolvePromise(JSON.parse(output.split('\n')[0]).address.port) }
    })
    child.once('exit', code => { clearTimeout(timer); rejectPromise(new Error(`Signer child exited ${code}: ${errors}`)) })
  })
  return { child, port }
}
function namedPipe(path) {
  const made = spawnSync('mkfifo', [path], { encoding: 'utf8', timeout: 5_000 })
  assert.equal(made.status, 0, made.stderr); chmodSync(path, 0o600)
}
async function stopChild(child, expected = 0) {
  const exit = once(child, 'exit', { signal: AbortSignal.timeout(5_000) })
  child.kill('SIGTERM')
  assert.deepEqual(await exit, [expected, null])
}
async function incompleteConnection(port, kind, server) {
  const connected = server ? once(server, kind === 'tcp' ? 'connection' : 'secureConnection') : undefined
  const socket = kind === 'tcp' ? tcpConnect({ host: '127.0.0.1', port })
    : tlsConnect({ host: '127.0.0.1', port, ca: tls.ca, key: tls.author.key, cert: tls.author.cert })
  socket.on('error', () => {})
  try {
    await once(socket, kind === 'tcp' ? 'connect' : 'secureConnect')
    if (connected) await connected
    let ticker
    if (kind === 'partial-headers') socket.write('POST /v1/sign/design HTTP/1.1\r\nHost: localhost\r\n')
    if (kind === 'partial-body') {
      const requestStarted = server ? once(server, 'request') : undefined
      socket.write('POST /v1/sign/design HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\nContent-Length: 100000\r\n\r\n{')
      if (requestStarted) await requestStarted
      ticker = setInterval(() => { if (!socket.destroyed) socket.write(' ') }, 50)
    }
    return { socket, cleanup: () => { clearInterval(ticker); socket.destroy() } }
  } catch (error) { socket.destroy(); throw error }
}
function call(service, identity, endpoint = '/v1/sign/design', body, headers = {}, timeoutMs = 20_000) {
  const port = typeof service === 'number' ? service : service.server.address().port
  return new Promise((resolvePromise, rejectPromise) => {
    const encoded = body === undefined ? undefined : Buffer.from(JSON.stringify(body))
    const req = httpsRequest({ host: '127.0.0.1', port, path: endpoint, method: encoded ? 'POST' : 'GET',
      ca: tls.ca, ...(identity ? { key: identity.key, cert: identity.cert } : {}), agent: false,
      headers: { ...(encoded ? { 'Content-Type': 'application/json', 'Content-Length': encoded.length } : {}), ...headers } }, res => {
      const chunks = []
      res.on('data', chunk => chunks.push(chunk))
      res.on('end', () => resolvePromise({ status: res.statusCode, body: JSON.parse(Buffer.concat(chunks).toString()),
        noStore: res.headers['cache-control'] }))
    })
    req.on('error', rejectPromise); req.setTimeout(timeoutMs, () => req.destroy(new Error('Test request timeout')))
    req.end(encoded)
  })
}
const designRequest = (document = blueprint) => ({ requestId: randomUUID(), subject: author,
  expectedFingerprint: authorKey.keyFingerprint, documentBase64: document.toString('base64') })
const reviewRequest = (document = arena) => ({ requestId: randomUUID(), subject: reviewer,
  expectedFingerprint: reviewerKey.keyFingerprint, documentBase64: document.toString('base64'), decision: 'approve', reason: '' })
function seal(change, source = blueprint) {
  const document = JSON.parse(source); change(document); document.metadata.hash = ''
  const result = spawnSync(java, ['-Xmx128m', '-XX:ActiveProcessorCount=2', '-cp', jar,
    'dev.stargenesis.design.DesignExchangeCli', 'seal'], { input: JSON.stringify(document), timeout: 20_000 })
  assert.equal(result.status, 0, result.stderr.toString())
  return result.stdout
}

function largeProgram() {
  const names = Array.from({ length: 256 }, (_, i) => `n${String(i).padStart(3, '0')}${'x'.repeat(60)}`)
  return seal(value => {
    value.nodes = names.map((id, i) => ({ id, operation: i < 2 ? 'CONSTANT' : 'ADD',
      inputType: i < 2 ? 'NONE' : 'INTEGER', outputType: 'INTEGER', parameters: i < 2 ? { value: '1' } : {} }))
    value.edges = names.slice(2).flatMap((_, i) => [i, i + 1].map(from => ({ from: names[from], to: names[i + 2] })))
    value.maxInstructionsPerStep = 4096
  }, readFileSync('stargenesis-design/src/main/resources/examples/program.json'))
}

async function validatorFailureFixture(t, fault, stage = 'canonicalize') {
  const directory = mkdtempSync(join(root, 'validator-failure-')), wrapper = join(directory, 'java')
  const faultPath = join(directory, 'fault'), marker = join(directory, 'waiting'), gate = join(directory, 'continue')
  privateWrite(faultPath, fault)
  // Only the first selected phase fails. Subsequent phases run the actual pinned Java validator.
  privateWrite(wrapper, `#!/usr/bin/env node
import { existsSync, unlinkSync, writeFileSync } from 'node:fs'
import { spawn } from 'node:child_process'
if (existsSync(${JSON.stringify(faultPath)}) && process.argv.includes(${JSON.stringify(stage)})) {
  unlinkSync(${JSON.stringify(faultPath)})
  process.stdin.resume()
  writeFileSync(${JSON.stringify(marker)}, String(process.pid))
  const timer = setInterval(() => {
    if (!existsSync(${JSON.stringify(gate)}) || ${JSON.stringify(fault)} === 'timeout') return
    clearInterval(timer)
    if (${JSON.stringify(fault)} === 'exit') process.exit(23)
    else if (${JSON.stringify(fault)} === 'signal') process.kill(process.pid, 'SIGTERM')
    else {
      if (${JSON.stringify(fault)} === 'combined') {
        process.stdout.write(Buffer.alloc(${Math.floor((MAX_ARTIFACT_BYTES + 8192) / 2) + 1}, 120))
        process.stderr.write(Buffer.alloc(${Math.floor((MAX_ARTIFACT_BYTES + 8192) / 2) + 1}, 120))
      } else process[${JSON.stringify(fault)}].write(Buffer.alloc(${MAX_ARTIFACT_BYTES + 8192 + 65536}, 120))
      setInterval(() => {}, 1000)
    }
  }, 10)
} else {
  const child = spawn(${JSON.stringify(java)}, process.argv.slice(2), { stdio: 'inherit' })
  child.once('error', () => { process.exitCode = 1 })
  child.once('exit', code => { process.exitCode = code ?? 1 })
}
`)
  chmodSync(wrapper, 0o700)
  const events = [], children = [], actualSpawn = childProcess.spawn
  const observedSpawn = t.mock.method(childProcess, 'spawn', (...args) => {
    const child = actualSpawn(...args)
    if (args[0] === wrapper) {
      children.push(child); events.push({ event: 'spawn', pid: child.pid })
      const kill = child.kill.bind(child)
      t.mock.method(child, 'kill', signal => {
        events.push({ event: 'kill', pid: child.pid, signal }); return kill(signal)
      })
      child.once('exit', (code, signal) => events.push({ event: 'exit', pid: child.pid, code, signal }))
      child.once('close', (code, signal) => events.push({ event: 'close', pid: child.pid, code, signal }))
    }
    return child
  })
  syncBuiltinESMExports()
  t.after(() => { observedSpawn.mock.restore(); syncBuiltinESMExports() })
  const f = await fixture(t, config => { config.validator.java = wrapper })
  return { ...f, events, children, gate,
    async waitForFault() {
      const deadline = Date.now() + 5_000
      while (!existsSync(marker) && Date.now() < deadline) await new Promise(done => setTimeout(done, 10))
      assert.equal(existsSync(marker), true)
      return Number(readFileSync(marker, 'utf8'))
    } }
}

test('mTLS author signing returns a Java-verified artifact only with a durable receipt', async t => {
  const f = await fixture(t), request = designRequest()
  const info = await call(f, tls.author, '/v1/keys')
  assert.equal(info.status, 200); assert.equal(info.body.keys.length, 1)
  assert.equal(info.body.keys[0].role, 'author'); assert.ok(!JSON.stringify(info).includes('PRIVATE KEY'))
  const first = await call(f, tls.author, '/v1/sign/design', request)
  assert.equal(first.status, 200); assert.equal(first.noStore, 'no-store'); assert.equal(first.body.sequence, 1)
  const artifact = Buffer.from(first.body.result.artifactBase64, 'base64')
  assert.equal(verifyDesignSignature(artifact, author, authorKey.keyFingerprint).signatureValid, true)
  assert.equal(f.audit.head, first.body.receiptSha256)
  assert.equal(first.body.configurationSha256, f.configurationSha256)
  assert.equal(first.body.result.designId, JSON.parse(blueprint).metadata.id.value)
  assert.equal(first.body.result.kind, 'BLUEPRINT')
  assert.equal(readdirSync(f.config.audit.directory).filter(name => name.endsWith('.receipt')).length, 1)
  assert.deepEqual(await call(f, tls.author, '/v1/sign/design', request), first)
  assert.equal(f.audit.records.size, 1)
})
test('review signatures bind the validated candidate and exact Unicode reason', async t => {
  const f = await fixture(t), request = { ...reviewRequest(), decision: 'reject', reason: '缺少路径 / café 🌌' }
  const result = await call(f, tls.reviewer, '/v1/sign/review', request)
  assert.equal(result.status, 200)
  const signed = result.body.result
  assert.equal(signed.documentHash, JSON.parse(arena).metadata.hash)
  assert.equal(verifyArenaReview({ ...signed, hash: signed.documentHash, reviewer,
    expectedFingerprint: reviewerKey.keyFingerprint }).valid, true)
  assert.equal((await call(f, tls.author, '/v1/sign/review', request)).status, 403)
})
test('no certificate fails TLS and a CA-issued but ungranted client gets no key access', async t => {
  const f = await fixture(t)
  await assert.rejects(call(f, null, '/v1/keys'))
  assert.equal((await call(f, tls.outsider, '/v1/keys')).status, 403)
  assert.equal(f.audit.records.size, 0)
})
test('author identity, design namespace and kind grants are enforced after schema validation', async t => {
  const f = await fixture(t, config => { config.clients[0].grants[0].kinds = ['BLUEPRINT'] })
  for (const [document, error] of [
    [seal(d => { d.metadata.author = reviewer }), 'DESIGN_AUTHOR_MISMATCH'],
    [seal(d => { d.metadata.id.value = 'outside:draft' }), 'DESIGN_SCOPE_NOT_GRANTED'],
    [arena, 'DESIGN_SCOPE_NOT_GRANTED']
  ]) {
    const result = await call(f, tls.author, '/v1/sign/design', designRequest(document))
    assert.equal(result.status, 403); assert.equal(result.body.error, error)
  }
  assert.equal(f.audit.records.size, 0)
})
test('self approval, changed signing pins and invalid design hashes produce no signature', async t => {
  const f = await fixture(t, config => {
    config.keys[1].subject = author; config.clients[1].grants[0].subject = author
  })
  assert.equal((await call(f, tls.reviewer, '/v1/sign/review', { ...reviewRequest(), subject: author })).body.error, 'SELF_APPROVAL_FORBIDDEN')
  assert.equal((await call(f, tls.author, '/v1/sign/design', { ...designRequest(), expectedFingerprint: '0'.repeat(64) })).status, 409)
  const damaged = JSON.parse(blueprint); damaged.metadata.source = 'modified without resealing'
  assert.equal((await call(f, tls.author, '/v1/sign/design', designRequest(Buffer.from(JSON.stringify(damaged))))).status, 422)
  assert.equal(f.audit.records.size, 0)
})
test('concurrent retries share one receipt and conflicting reuse of its ID is refused', async t => {
  const f = await fixture(t), request = designRequest()
  const results = await Promise.all(Array.from({ length: 4 }, () => call(f, tls.author, '/v1/sign/design', request)))
  results.forEach(result => { assert.equal(result.status, 200); assert.deepEqual(result, results[0]) })
  const conflict = await call(f, tls.author, '/v1/sign/design', { ...designRequest(arena), requestId: request.requestId })
  assert.equal(conflict.status, 409); assert.equal(conflict.body.error, 'REQUEST_ID_CONFLICT')
  assert.equal(f.audit.records.size, 1)
})
test('capacity preserves replay records and never evicts a signature receipt', async t => {
  const f = await fixture(t, config => { config.audit.maxRecords = 1 }), request = designRequest()
  const first = await call(f, tls.author, '/v1/sign/design', request)
  assert.equal(first.status, 200)
  const full = await call(f, tls.author, '/v1/sign/design', designRequest())
  assert.equal(full.body.error, 'AUDIT_CAPACITY_REACHED')
  assert.deepEqual(await call(f, tls.author, '/v1/sign/design', request), first)
})
test('an unwritable audit directory withholds signatures and repaired storage can retry',
  { skip: process.platform === 'win32' || process.getuid?.() === 0 }, async t => {
  const f = await fixture(t), request = designRequest()
  chmodSync(f.config.audit.directory, 0o500)
  try {
    const rejected = await call(f, tls.author, '/v1/sign/design', request)
    assert.equal(rejected.status, 503); assert.equal(rejected.body.error, 'AUDIT_COMMIT_FAILED')
    assert.ok(!JSON.stringify(rejected).includes('artifactBase64')); assert.equal(f.audit.records.size, 0)
  } finally { chmodSync(f.config.audit.directory, 0o700) }
  const retried = await call(f, tls.author, '/v1/sign/design', request)
  assert.equal(retried.status, 200); assert.equal(retried.body.sequence, 1)
})
test('restart replays exact receipts and corruption blocks startup', async t => {
  const f = await fixture(t), request = designRequest()
  const first = await call(f, tls.author, '/v1/sign/design', request)
  await f.close()
  const restored = await startSigningService(f.path); t.after(() => restored.close())
  assert.deepEqual(await call(restored, tls.author, '/v1/sign/design', request), first)
  await restored.close()
  const receipt = join(f.config.audit.directory, readdirSync(f.config.audit.directory).find(name => name.endsWith('.receipt')))
  const bytes = readFileSync(receipt); bytes[30] ^= 1; privateWrite(receipt, bytes)
  await assert.rejects(startSigningService(f.path))
})
test('failure after receipt publication returns no signature and retry synchronizes the original record', async t => {
  const f = await fixture(t), request = designRequest(), synchronize = f.audit.synchronize.bind(f.audit)
  const earlierRequest = designRequest(), earlier = await call(f, tls.author, '/v1/sign/design', earlierRequest)
  assert.equal(earlier.status, 200)
  f.audit.reload()
  assert.equal(f.audit.head, earlier.body.receiptSha256)
  f.audit.synchronize = () => { throw new Error('Injected directory fsync failure') }
  for (let attempt = 0; attempt < 2; attempt++) {
    const result = await call(f, tls.author, '/v1/sign/design', request)
    assert.equal(result.status, 503); assert.equal(result.body.error, 'AUDIT_COMMIT_FAILED')
    assert.ok(!Object.hasOwn(result.body, 'result'))
    assert.equal(f.audit.records.size, 2)
  }
  const entry = f.audit.records.get(f.audit.id(tls.author.fingerprint, request.requestId))
  const original = f.audit.find(tls.author.fingerprint, request.requestId, entry.requestHash)
  assert.equal(original.payload.previous, earlier.body.receiptSha256)
  f.audit.synchronize = synchronize
  f.audit.reload()
  const recovered = await call(f, tls.author, '/v1/sign/design', request)
  assert.equal(recovered.status, 200)
  assert.deepEqual(recovered.body, { ...original.payload, receiptSha256: original.checksum })
  assert.deepEqual(await call(f, tls.author, '/v1/sign/design', earlierRequest), earlier)
  assert.equal(f.audit.records.size, 2)
})
test('a failed commit cannot forget an earlier receipt missing from disk',
  { skip: process.platform === 'win32' || process.getuid?.() === 0 }, async t => {
    const f = await fixture(t), request = designRequest(), next = designRequest()
    const first = await call(f, tls.author, '/v1/sign/design', request)
    assert.equal(first.status, 200)
    const receipt = join(f.config.audit.directory, `${f.audit.id(tls.author.fingerprint, request.requestId)}.receipt`)
    const saved = join(f.directory, 'original.receipt'), index = f.audit.records
    renameSync(receipt, saved)
    try {
      chmodSync(f.config.audit.directory, 0o500)
      const failed = await call(f, tls.author, '/v1/sign/design', next)
      assert.deepEqual(failed, { status: 503, body: { error: 'AUDIT_COMMIT_FAILED' }, noStore: 'no-store' })
      chmodSync(f.config.audit.directory, 0o700)
      // Even after write access is repaired, the original identity must remain reserved.
      for (const retry of [request, { ...request, documentBase64: arena.toString('base64') }, next]) {
        assert.deepEqual(await call(f, tls.author, '/v1/sign/design', retry),
          { status: 503, body: { error: 'SIGNING_UNAVAILABLE' }, noStore: 'no-store' })
        assert.equal(f.audit.unavailable, true); assert.equal(f.audit.records, index)
        assert.equal(f.audit.head, first.body.receiptSha256); assert.equal(f.audit.records.size, 1)
      }
      assert.equal(readdirSync(f.config.audit.directory).filter(name => name.endsWith('.receipt')).length, 0)
    } finally {
      chmodSync(f.config.audit.directory, 0o700)
      renameSync(saved, receipt)
    }
    assert.deepEqual(await call(f, tls.author, '/v1/sign/design', request), first)
    const conflict = await call(f, tls.author, '/v1/sign/design', { ...request, documentBase64: arena.toString('base64') })
    assert.equal(conflict.status, 409); assert.equal(conflict.body.error, 'REQUEST_ID_CONFLICT')
    const recovered = await call(f, tls.author, '/v1/sign/design', next)
    assert.equal(recovered.status, 200); assert.equal(recovered.body.sequence, 2)
    assert.equal(recovered.body.previous, first.body.receiptSha256)
  })
for (const fault of ['shorter-prefix', 'valid-divergent-chain']) {
  test(`reload refuses a ${fault} until the known receipts are restored`, async t => {
    const f = await fixture(t), requests = [designRequest(), designRequest()]
    const responses = []
    for (const request of requests) responses.push(await call(f, tls.author, '/v1/sign/design', request))
    for (const response of responses) assert.equal(response.status, 200)
    const paths = requests.map(request => join(f.config.audit.directory,
      `${f.audit.id(tls.author.fingerprint, request.requestId)}.receipt`))
    const originals = paths.map(path => readFileSync(path)), index = f.audit.records, head = f.audit.head
    try {
      if (fault === 'shorter-prefix') unlinkSync(paths[1])
      else {
        const changed = originals.map(bytes => JSON.parse(bytes))
        changed[0].payload.signedAt++
        changed[0].checksum = sha(canonicalReceiptJson(changed[0].payload))
        changed[1].payload.previous = changed[0].checksum
        changed[1].checksum = sha(canonicalReceiptJson(changed[1].payload))
        changed.forEach((record, i) => privateWrite(paths[i], JSON.stringify(record)))
      }
      // The alternate chain is valid by itself: startup without an external anchor cannot detect rollback.
      const unanchored = new SigningAuditLedger(f.config.audit.directory, f.config.audit.maxRecords, { create: false })
      assert.notEqual(unanchored.head, head)
      for (let attempt = 0; attempt < 2; attempt++) {
        assert.throws(() => f.audit.reload(), /remove or change an indexed receipt/)
        for (const request of [...requests, { ...requests[1], documentBase64: arena.toString('base64') }, designRequest()])
          assert.deepEqual(await call(f, tls.author, '/v1/sign/design', request),
            { status: 503, body: { error: 'SIGNING_UNAVAILABLE' }, noStore: 'no-store' })
        assert.equal(f.audit.unavailable, true); assert.equal(f.audit.records, index)
        assert.equal(f.audit.records.size, 2); assert.equal(f.audit.head, head)
      }
    } finally { originals.forEach((bytes, i) => privateWrite(paths[i], bytes)) }
    for (let i = 0; i < requests.length; i++)
      assert.deepEqual(await call(f, tls.author, '/v1/sign/design', requests[i]), responses[i])
    const next = await call(f, tls.author, '/v1/sign/design', designRequest())
    assert.equal(next.status, 200); assert.equal(next.body.sequence, 3); assert.equal(next.body.previous, head)
    assert.equal(f.audit.unavailable, false)
  })
}
test('narrowing namespace or kind grants also revokes access to earlier receipts', async t => {
  const f = await fixture(t), request = designRequest()
  assert.equal((await call(f, tls.author, '/v1/sign/design', request)).status, 200)
  await f.close()
  for (const grant of [
    { namespaces: ['restricted'], kinds: ['BLUEPRINT'] },
    { namespaces: ['genesis'], kinds: ['ARENA_RULESET'] }
  ]) {
    Object.assign(f.config.clients[0].grants[0], grant)
    privateWrite(f.path, JSON.stringify(f.config))
    const restricted = await startSigningService(f.path); t.after(() => restricted.close())
    const result = await call(restricted, tls.author, '/v1/sign/design', request)
    assert.equal(result.status, 403); assert.equal(result.body.error, 'DESIGN_SCOPE_NOT_GRANTED')
    assert.equal(restricted.audit.records.size, 1)
    await restricted.close()
  }
})
test('offline audit verification needs an external anchor and detects a truncated backup', async t => {
  const f = await fixture(t)
  assert.equal((await call(f, tls.author, '/v1/sign/design', designRequest())).status, 200)
  const second = await call(f, tls.reviewer, '/v1/sign/review', reviewRequest())
  assert.equal(second.status, 200)
  await f.close()
  const args = ['scripts/organization_signer.mjs', '--audit-directory', f.config.audit.directory,
    '--expected-head', second.body.receiptSha256, '--expected-records', '2']
  const run = spawnSync(process.execPath, args, { encoding: 'utf8', timeout: 10_000 })
  assert.equal(run.status, 0, run.stderr); assert.equal(JSON.parse(run.stdout).valid, true)
  const last = readdirSync(f.config.audit.directory).find(name => JSON.parse(readFileSync(join(f.config.audit.directory, name))).payload.sequence === 2)
  unlinkSync(join(f.config.audit.directory, last))
  const truncated = spawnSync(process.execPath, args, { encoding: 'utf8', timeout: 10_000 })
  assert.notEqual(truncated.status, 0); assert.match(truncated.stderr, /independently retained/)
  const missing = join(f.directory, 'absent-audit')
  const absent = spawnSync(process.execPath, [args[0], '--audit-directory', missing,
    '--expected-head', '0'.repeat(64), '--expected-records', '0'], { encoding: 'utf8', timeout: 10_000 })
  assert.notEqual(absent.status, 0); assert.equal(existsSync(missing), false)
})
test('startup audit anchors reject malformed or out-of-capacity pins before creating storage', async () => {
  for (const anchor of [null, {}, [], { sequence: 1 }, { receiptSha256: 'a'.repeat(64) },
    ...[-1, 1.5, '1', 65].map(sequence => ({ sequence, receiptSha256: 'a'.repeat(64) })),
    { sequence: 1, receiptSha256: 'A'.repeat(64) }, { sequence: 1, receiptSha256: 'a'.repeat(63) },
    { sequence: 1, receiptSha256: '0'.repeat(64) }, { sequence: 0, receiptSha256: 'a'.repeat(64) },
    { sequence: 1, receiptSha256: 'a'.repeat(64), ignored: true }]) {
    const f = configuration(config => { config.audit.anchor = anchor })
    await assert.rejects(startSigningService(f.path))
    assert.equal(existsSync(f.config.audit.directory), false)
  }
})
test('a nonempty startup audit anchor never initializes a missing ledger', async () => {
  const f = configuration(config => { config.audit.anchor = { sequence: 1, receiptSha256: 'a'.repeat(64) } })
  const run = spawnSync(process.execPath, ['scripts/organization_signer.mjs', '--config', f.path],
    { encoding: 'utf8', timeout: 10_000 })
  assert.equal(run.status, 1); assert.equal(run.stdout, '')
  assert.equal(existsSync(f.config.audit.directory), false)
})
test('an explicit genesis anchor permits initial provisioning and later valid receipts', async t => {
  const f = await fixture(t, config => { config.audit.anchor = { sequence: 0, receiptSha256: '0'.repeat(64) } })
  const request = designRequest(), first = await call(f, tls.author, '/v1/sign/design', request)
  assert.equal(first.status, 200)
  await f.close()
  const restarted = await childService(t, f.path)
  assert.deepEqual(await call(restarted.port, tls.author, '/v1/sign/design', request), first)
  await stopChild(restarted.child)
})
for (const fault of ['empty-backup', 'shorter-prefix', 'valid-divergent-chain']) {
  test(`a startup audit anchor rejects a ${fault} in a fresh process and permits intact recovery`, async t => {
    const f = await fixture(t), requests = [designRequest(), designRequest()], responses = []
    for (const request of requests) {
      const response = await call(f, tls.author, '/v1/sign/design', request)
      assert.equal(response.status, 200); responses.push(response)
    }
    await f.close()
    const paths = requests.map(request => join(f.config.audit.directory,
      `${f.audit.id(tls.author.fingerprint, request.requestId)}.receipt`))
    const originals = paths.map(path => readFileSync(path)), last = responses[1].body
    f.config.audit.anchor = { sequence: last.sequence, receiptSha256: last.receiptSha256 }
    privateWrite(f.path, JSON.stringify(f.config))
    try {
      if (fault === 'empty-backup') paths.forEach(path => unlinkSync(path))
      else if (fault === 'shorter-prefix') unlinkSync(paths[1])
      else {
        const changed = originals.map(bytes => JSON.parse(bytes))
        changed[0].payload.signedAt++
        changed[0].checksum = sha(canonicalReceiptJson(changed[0].payload))
        changed[1].payload.previous = changed[0].checksum
        changed[1].checksum = sha(canonicalReceiptJson(changed[1].payload))
        changed.forEach((record, i) => privateWrite(paths[i], JSON.stringify(record)))
      }
      // Establish that checksum/signature/chain checks alone accept this alternate backup.
      const unanchored = new SigningAuditLedger(f.config.audit.directory, f.config.audit.maxRecords, { create: false })
      assert.notEqual(unanchored.head, last.receiptSha256)
      const before = new Map(readdirSync(f.config.audit.directory).map(name => [name, readFileSync(join(f.config.audit.directory, name))]))
      const run = spawnSync(process.execPath, ['scripts/organization_signer.mjs', '--config', f.path],
        { encoding: 'utf8', timeout: 10_000 })
      assert.equal(run.status, 1); assert.equal(run.stdout, '')
      assert.match(run.stderr, /does not contain the independently retained anchor/)
      assert.deepEqual(readdirSync(f.config.audit.directory).sort(), [...before.keys()].sort())
      for (const [name, bytes] of before) assert.deepEqual(readFileSync(join(f.config.audit.directory, name)), bytes)
    } finally { originals.forEach((bytes, i) => privateWrite(paths[i], bytes)) }
    const recovered = await childService(t, f.path)
    for (let i = 0; i < requests.length; i++)
      assert.deepEqual(await call(recovered.port, tls.author, '/v1/sign/design', requests[i]), responses[i])
    const next = await call(recovered.port, tls.author, '/v1/sign/design', designRequest())
    assert.equal(next.status, 200); assert.equal(next.body.sequence, 3)
    assert.equal(next.body.previous, last.receiptSha256)
    await stopChild(recovered.child)
    t.diagnostic(JSON.stringify({ startupAnchorFault: fault, sequence: 2, rejectedBeforeListening: true,
      failedStartupFilesUnchanged: true, exactRetries: 2, resumedSequence: 3 }))
  })
}
test('a startup audit anchor accepts a verified prefix and can advance at a controlled restart', async t => {
  const f = await fixture(t), request = designRequest(), first = await call(f, tls.author, '/v1/sign/design', request)
  assert.equal(first.status, 200); await f.close()
  f.config.audit.anchor = { sequence: 1, receiptSha256: first.body.receiptSha256 }
  privateWrite(f.path, JSON.stringify(f.config))
  const pinned = await childService(t, f.path)
  const nextRequest = designRequest(), second = await call(pinned.port, tls.author, '/v1/sign/design', nextRequest)
  assert.equal(second.status, 200); assert.equal(second.body.sequence, 2)
  await stopChild(pinned.child)
  // The configured anchor is a minimum prefix, not an exact-head cap on future commits.
  const extended = await childService(t, f.path)
  assert.deepEqual(await call(extended.port, tls.author, '/v1/sign/design', request), first)
  assert.deepEqual(await call(extended.port, tls.author, '/v1/sign/design', nextRequest), second)
  await stopChild(extended.child)
  f.config.audit.anchor = { sequence: 2, receiptSha256: second.body.receiptSha256 }
  privateWrite(f.path, JSON.stringify(f.config))
  const advanced = await childService(t, f.path)
  assert.deepEqual(await call(advanced.port, tls.author, '/v1/sign/design', nextRequest), second)
  const third = await call(advanced.port, tls.author, '/v1/sign/design', designRequest())
  assert.equal(third.status, 200); assert.equal(third.body.sequence, 3)
  assert.equal(third.body.previous, second.body.receiptSha256)
  await stopChild(advanced.child)
})
test('a startup audit anchor must match the checksum at its exact sequence', async t => {
  const f = await fixture(t), first = await call(f, tls.author, '/v1/sign/design', designRequest())
  const second = await call(f, tls.author, '/v1/sign/design', designRequest())
  assert.equal(first.status, 200); assert.equal(second.status, 200); await f.close()
  for (const anchor of [
    { sequence: 1, receiptSha256: second.body.receiptSha256 },
    { sequence: 2, receiptSha256: first.body.receiptSha256 },
    { sequence: 3, receiptSha256: second.body.receiptSha256 }
  ]) {
    f.config.audit.anchor = anchor; privateWrite(f.path, JSON.stringify(f.config))
    await assert.rejects(startSigningService(f.path), /does not contain the independently retained anchor/)
    assert.equal(existsSync(join(f.config.audit.directory, '.signer.lock')), false)
  }
})
test('a startup audit anchor is copied and does not weaken the running ledger recovery boundary', async t => {
  const f = await fixture(t), request = designRequest(), first = await call(f, tls.author, '/v1/sign/design', request)
  assert.equal(first.status, 200)
  const second = await call(f, tls.author, '/v1/sign/design', designRequest())
  assert.equal(second.status, 200); await f.close()
  const anchor = { sequence: 1, receiptSha256: first.body.receiptSha256 }
  const audit = new SigningAuditLedger(f.config.audit.directory, f.config.audit.maxRecords, { create: false, anchor })
  anchor.sequence = 0; anchor.receiptSha256 = '0'.repeat(64)
  const path = readdirSync(f.config.audit.directory).map(name => join(f.config.audit.directory, name))
    .find(path => JSON.parse(readFileSync(path)).payload.sequence === 2)
  const original = readFileSync(path), index = audit.records
  unlinkSync(path)
  try {
    assert.throws(() => audit.reload(), /remove or change an indexed receipt/)
    assert.equal(audit.unavailable, true); assert.equal(audit.records, index)
    assert.equal(audit.head, second.body.receiptSha256)
    assert.deepEqual(audit.anchor, { sequence: 1, receiptSha256: first.body.receiptSha256 })
  } finally { privateWrite(path, original) }
  audit.reload(); assert.equal(audit.unavailable, false); assert.equal(audit.records.size, 2)
})
test('client revocation and key rotation take effect at a controlled restart', async t => {
  const f = await fixture(t), request = designRequest()
  assert.equal((await call(f, tls.author, '/v1/sign/design', request)).status, 200)
  await f.close()
  const rotated = signingKey('rotated-author')
  f.config.keys[0].privateKeyFile = rotated.path; f.config.keys[0].fingerprint = rotated.keyFingerprint
  privateWrite(f.path, JSON.stringify(f.config))
  const next = await startSigningService(f.path); t.after(() => next.close())
  assert.equal((await call(next, tls.author, '/v1/sign/design', request)).body.error, 'SIGNING_KEY_CHANGED')
  const signed = await call(next, tls.author, '/v1/sign/design', { ...designRequest(), expectedFingerprint: rotated.keyFingerprint })
  assert.equal(signed.status, 200); assert.equal(signed.body.sequence, 2)
  await next.close()
  f.config.clients.shift(); privateWrite(f.path, JSON.stringify(f.config))
  const revoked = await startSigningService(f.path); t.after(() => revoked.close())
  assert.equal((await call(revoked, tls.author, '/v1/sign/design', request)).status, 403)
})
test('bounded requests, fixed endpoints and client rate limits reject excess input', async t => {
  const f = await fixture(t)
  assert.equal((await call(f, tls.author, '/v1/sign/raw', designRequest())).status, 404)
  assert.equal((await call(f, tls.author, '/v1/sign/design', { ...designRequest(), privateKeyFile: '/secret' })).status, 400)
  assert.equal((await call(f, tls.author, '/v1/sign/design', designRequest(), { 'Content-Type': 'text/plain' })).status, 415)
  assert.equal((await call(f, tls.author, '/v1/sign/design', designRequest(), { 'Content-Length': 999999 })).status, 413)
  const limited = await fixture(t, config => { config.clients[0].requestsPerMinute = 1 })
  assert.equal((await call(limited, tls.author, '/v1/keys')).status, 200)
  assert.equal((await call(limited, tls.author, '/v1/keys')).status, 429)
})
test('a second service cannot concurrently use the same audit ledger', async t => {
  const f = await fixture(t)
  await assert.rejects(startSigningService(f.path), /lock exists/)
  assert.equal((await call(f, tls.author, '/v1/sign/design', designRequest())).status, 200)
})
test('validator pinning rejects changed JARs at startup and before new signing', async t => {
  const copy = join(root, 'pinned-validator.jar'); copyFileSync(jar, copy)
  const f = await fixture(t, config => { config.validator.jar = copy })
  privateWrite(copy, Buffer.from('changed validator'))
  assert.equal((await call(f, tls.author, '/v1/sign/design', designRequest())).body.error, 'VALIDATOR_CHANGED')
  assert.equal(f.audit.records.size, 0)
  await f.close()
  await assert.rejects(startSigningService(f.path), /digest mismatch/)
})
test('the signing queue is bounded under concurrent authorized submissions', async t => {
  const f = await fixture(t)
  const results = await Promise.all(Array.from({ length: 12 }, () => call(f, tls.author, '/v1/sign/design', designRequest())))
  assert.ok(results.some(result => result.status === 503 && result.body.error === 'SIGNING_QUEUE_FULL'))
  assert.ok(results.some(result => result.status === 200))
  results.forEach(result => assert.ok(result.status === 200 || (result.status === 503 && result.body.error === 'SIGNING_QUEUE_FULL')))
  assert.equal(f.audit.records.size, results.filter(result => result.status === 200).length)
})
for (const [fault, stage] of [['stdout', 'canonicalize'], ['stderr', 'canonicalize'], ['combined', 'canonicalize'],
  ['stdout', 'verify'], ['timeout', 'canonicalize'], ['exit', 'canonicalize'], ['signal', 'canonicalize']]) {
  test(`validator ${fault} failure during ${stage} closes before queued work and permits exact recovery`,
    { skip: process.platform === 'win32', timeout: 65_000 }, async t => {
      const f = await validatorFailureFixture(t, fault, stage), request = designRequest()
      const current = call(f, tls.author, '/v1/sign/design', request, {}, 45_000)
      let queued
      try {
        const failedPid = await f.waitForFault()
        const received = once(f.server, 'request')
        queued = call(f, tls.author, '/v1/sign/design', designRequest(), {}, 45_000)
        await received
        assert.equal((await call(f, tls.author, '/v1/keys')).status, 200)
        privateWrite(f.gate, 'continue')
        const rejected = await current
        f.events.push({ event: 'response', pid: failedPid })
        const error = fault === 'timeout' ? 'VALIDATOR_TIMEOUT'
          : ['exit', 'signal'].includes(fault) ? 'DESIGN_VALIDATION_FAILED' : 'VALIDATOR_OUTPUT_LIMIT'
        assert.deepEqual(rejected, { status: 422, body: { error }, noStore: 'no-store' })
        const accepted = await queued
        assert.equal(accepted.status, 200); assert.equal(accepted.body.sequence, 1)
        assert.equal(f.audit.records.size, 1)
        const failedId = f.audit.id(tls.author.fingerprint, request.requestId)
        assert.equal(f.audit.records.has(failedId), false)
        assert.equal(existsSync(join(f.config.audit.directory, `${failedId}.receipt`)), false)
        const failedSpawn = f.events.findIndex(e => e.event === 'spawn' && e.pid === failedPid)
        const failedClose = f.events.findIndex(e => e.event === 'close' && e.pid === failedPid)
        const nextSpawn = f.events.findIndex((e, i) => i > failedSpawn && e.event === 'spawn')
        assert.ok(failedClose > failedSpawn && failedClose < nextSpawn, JSON.stringify(f.events))
        assert.ok(failedClose < f.events.findIndex(e => e.event === 'response' && e.pid === failedPid))
        const killed = !['exit', 'signal'].includes(fault)
        assert.equal(f.events.filter(e => e.event === 'kill' && e.pid === failedPid).length, killed ? 1 : 0)
        assert.deepEqual(f.events.find(e => e.event === 'exit' && e.pid === failedPid),
          { event: 'exit', pid: failedPid, code: fault === 'exit' ? 23 : null,
            signal: killed ? 'SIGKILL' : fault === 'signal' ? 'SIGTERM' : null })
        const recovered = await call(f, tls.author, '/v1/sign/design', request)
        assert.equal(recovered.status, 200); assert.equal(recovered.body.sequence, 2)
        assert.equal(verifyDesignSignature(Buffer.from(recovered.body.result.artifactBase64, 'base64'),
          author, authorKey.keyFingerprint).signatureValid, true)
        assert.deepEqual(await call(f, tls.author, '/v1/sign/design', request), recovered)
        await f.close()
        const restored = await startSigningService(f.path)
        try { assert.deepEqual(await call(restored, tls.author, '/v1/sign/design', request), recovered) }
        finally { await restored.close() }
        assert.ok(f.children.every(child => child.exitCode !== null || child.signalCode !== null))
        t.diagnostic(JSON.stringify({ validatorFailure: fault, stage, failedPid, error, events: f.events,
          failedRequestAbsentBeforeRetry: true, durableRecords: 2, exactRestartReplay: true }))
      } finally {
        privateWrite(f.gate, 'continue')
        await Promise.allSettled([current, queued])
        await f.close()
      }
    })
}
test('validator launch failure leaves no receipt and recovers the same request after executable repair',
  { skip: process.platform === 'win32' }, async t => {
  const executable = join(root, 'missing-java-executable')
  const f = await fixture(t, config => { config.validator.java = executable }), request = designRequest()
  assert.deepEqual(await call(f, tls.author, '/v1/sign/design', request),
    { status: 503, body: { error: 'VALIDATOR_UNAVAILABLE' }, noStore: 'no-store' })
  assert.equal(f.audit.records.size, 0)
  // A link to the installed JDK preserves its runtime lookup relative to the real executable.
  symlinkSync(java, executable)
  const recovered = await call(f, tls.author, '/v1/sign/design', request)
  assert.equal(recovered.status, 200); assert.equal(recovered.body.sequence, 1)
  await f.close()
  const restored = await startSigningService(f.path)
  try { assert.deepEqual(await call(restored, tls.author, '/v1/sign/design', request), recovered) }
  finally { await restored.close() }
  t.diagnostic(JSON.stringify({ validatorLaunchFailure: true, failedRecords: 0, exactRestartReplay: true }))
})
test('shutdown waits for a failed validator to close before releasing its audit lock',
  { skip: process.platform === 'win32', timeout: 15_000 }, async t => {
    const f = await validatorFailureFixture(t, 'stdout'), request = designRequest()
    const current = call(f, tls.author, '/v1/sign/design', request)
    let closing, closed = false
    try {
      const failedPid = await f.waitForFault()
      closing = f.close().then(() => { closed = true; f.events.push({ event: 'service-close', pid: failedPid }) })
      await new Promise(done => setTimeout(done, 50))
      assert.equal(closed, false); assert.equal(existsSync(join(f.config.audit.directory, '.signer.lock')), true)
      privateWrite(f.gate, 'continue')
      assert.deepEqual(await current, { status: 422, body: { error: 'VALIDATOR_OUTPUT_LIMIT' }, noStore: 'no-store' })
      await closing
      const failedClose = f.events.findIndex(e => e.event === 'close' && e.pid === failedPid)
      assert.ok(failedClose >= 0 && failedClose < f.events.findIndex(e => e.event === 'service-close'), JSON.stringify(f.events))
      assert.equal(existsSync(join(f.config.audit.directory, '.signer.lock')), false)
      assert.equal(f.audit.records.size, 0)
      const restored = await startSigningService(f.path)
      try {
        const recovered = await call(restored, tls.author, '/v1/sign/design', request)
        assert.equal(recovered.status, 200); assert.equal(recovered.body.sequence, 1)
      } finally { await restored.close() }
      t.diagnostic(JSON.stringify({ validatorFailureShutdown: true, failedPid, events: f.events,
        failedRecords: 0, lockReleasedAfterChildClose: true, restartRecovered: true }))
    } finally {
      privateWrite(f.gate, 'continue')
      await current.catch(() => {})
      if (closing) await closing
    }
  })
for (const kind of ['tcp', 'idle-tls', 'partial-headers', 'partial-body']) {
  test(`shutdown closes a ${kind} connection and releases its lock without client cooperation`,
    { timeout: 10_000 }, async t => {
      const f = await fixture(t), connection = await incompleteConnection(f.server.address().port, kind, f.server)
      let timer, closing
      const began = performance.now()
      try {
        closing = f.close()
        await Promise.race([Promise.all([closing, f.close()]),
          new Promise((_, rejectPromise) => { timer = setTimeout(() => rejectPromise(new Error('Shutdown waited for an incomplete client')), 2_000) })])
        assert.equal(existsSync(join(f.config.audit.directory, '.signer.lock')), false)
        assert.equal(f.audit.records.size, 0)
        t.diagnostic(JSON.stringify({ incompleteShutdown: kind, shutdownMs: performance.now() - began,
          lockReleased: true, auditRecords: 0 }))
      } finally { clearTimeout(timer); connection.cleanup(); if (closing) await closing }
      const restarted = await startSigningService(f.path)
      await restarted.close()
    })
}
test('SIGTERM closes incomplete transports and exits without stale lock cleanup',
  { timeout: 15_000 }, async t => {
    const f = configuration(), { child, port } = await childService(t, f.path), connections = []
    try {
      for (const kind of ['tcp', 'idle-tls', 'partial-headers', 'partial-body'])
        connections.push(await incompleteConnection(port, kind))
      await stopChild(child)
      assert.equal(existsSync(join(f.config.audit.directory, '.signer.lock')), false)
      assert.equal(readdirSync(f.config.audit.directory).filter(name => name.endsWith('.receipt')).length, 0)
      t.diagnostic(JSON.stringify({ signalShutdown: true, processPid: child.pid, exitCode: child.exitCode,
        incompleteTransports: 4, lockReleased: true }))
    } finally { connections.forEach(connection => connection.cleanup()) }
    const restarted = await startSigningService(f.path)
    await restarted.close()
  })
test('shutdown drains the current Java-validated signature and refuses queued work before releasing its lock',
  { skip: process.platform === 'win32', timeout: 15_000 }, async t => {
    const directory = mkdtempSync(join(root, 'shutdown-validation-')), wrapper = join(directory, 'java')
    const marker = join(directory, 'waiting'), gate = join(directory, 'continue')
    privateWrite(wrapper, `#!/usr/bin/env node
import { existsSync, writeFileSync } from 'node:fs'
import { spawn } from 'node:child_process'
const start = () => {
  const child = spawn(${JSON.stringify(java)}, process.argv.slice(2), { stdio: 'inherit' })
  child.once('error', () => { process.exitCode = 1 })
  child.once('exit', code => { process.exitCode = code ?? 1 })
}
if (existsSync(${JSON.stringify(gate)})) start()
else {
  writeFileSync(${JSON.stringify(marker)}, 'waiting')
  const timer = setInterval(() => {
    if (existsSync(${JSON.stringify(gate)})) { clearInterval(timer); start() }
  }, 10)
}
`)
    chmodSync(wrapper, 0o700)
    const f = await fixture(t, config => { config.validator.java = wrapper })
    const request = designRequest(), current = call(f, tls.author, '/v1/sign/design', request)
    const queued = [], connections = []
    let closing, closed = false, first
    try {
      const deadline = Date.now() + 3_000
      while (!existsSync(marker) && Date.now() < deadline) await new Promise(resolvePromise => setTimeout(resolvePromise, 10))
      assert.equal(existsSync(marker), true)
      for (let i = 0; i < 2; i++) {
        const received = once(f.server, 'request')
        queued.push(call(f, tls.author, '/v1/sign/design', designRequest()))
        await received
      }
      // A later completed request establishes that the server handled the earlier request events.
      assert.equal((await call(f, tls.author, '/v1/keys')).status, 200)
      connections.push(await incompleteConnection(f.server.address().port, 'partial-body', f.server))
      closing = f.close().then(() => { closed = true })
      await new Promise(resolvePromise => setTimeout(resolvePromise, 50))
      assert.equal(closed, false)
      assert.equal(existsSync(join(f.config.audit.directory, '.signer.lock')), true)
      privateWrite(gate, 'continue')
      first = await current
      assert.equal(first.status, 200); assert.equal(first.body.sequence, 1)
      for (const response of await Promise.all(queued))
        assert.deepEqual(response, { status: 503, body: { error: 'SERVICE_STOPPING' }, noStore: 'no-store' })
      await closing
      assert.equal(f.audit.records.size, 1)
      assert.equal(existsSync(join(f.config.audit.directory, '.signer.lock')), false)
    } finally {
      privateWrite(gate, 'continue')
      connections.forEach(connection => connection.cleanup())
      await Promise.allSettled([current, ...queued])
      if (closing) await closing
    }
    const restored = await startSigningService(f.path)
    try { assert.deepEqual(await call(restored, tls.author, '/v1/sign/design', request), first) }
    finally { await restored.close() }
    t.diagnostic(JSON.stringify({ shutdownDrainedSignature: true, queuedRefused: 2,
      incompleteBodyClosed: true, durableRecords: 1, exactRestartReplay: true }))
  })
test('a killed owned process retains its lock and its durable receipt can be explicitly recovered', async t => {
  const f = configuration()
  for (const script of ['organization_signer.mjs', 'design_exchange.mjs', 'arena_review_sign.mjs'])
    copyFileSync(join('scripts', script), join(f.directory, script))
  const { child, port } = await childService(t, f.path, join(f.directory, 'organization_signer.mjs'))
  const request = designRequest(), first = await call(port, tls.author, '/v1/sign/design', request)
  assert.equal(first.status, 200)
  const exit = once(child, 'exit'); child.kill('SIGKILL'); await exit
  assert.equal(child.signalCode, 'SIGKILL')
  await assert.rejects(startSigningService(f.path), /lock exists/)
  const lock = join(f.config.audit.directory, '.signer.lock')
  assert.equal(JSON.parse(readFileSync(lock)).pid, child.pid)
  // This fixture owns the terminated process. The production service never removes stale locks automatically.
  unlinkSync(lock)
  const restored = await startSigningService(f.path); t.after(() => restored.close())
  assert.deepEqual(await call(restored, tls.author, '/v1/sign/design', request), first)
})

test('named pipes in provisioned inputs reject startup without waiting for a writer',
  { skip: process.platform === 'win32' }, t => {
    const inputs = ['configuration', 'tls-key', 'tls-certificate', 'client-ca', 'author-key', 'validator']
    for (const input of inputs) {
      const f = configuration(), pipe = join(f.directory, 'input.pipe')
      namedPipe(pipe)
      if (input === 'tls-key') f.config.tls.keyFile = pipe
      else if (input === 'tls-certificate') f.config.tls.certificateFile = pipe
      else if (input === 'client-ca') f.config.tls.clientCaFile = pipe
      else if (input === 'author-key') f.config.keys[0].privateKeyFile = pipe
      else if (input === 'validator') f.config.validator.jar = pipe
      privateWrite(f.path, JSON.stringify(f.config))
      const child = spawnSync(process.execPath, ['scripts/organization_signer.mjs', '--config',
        input === 'configuration' ? pipe : f.path], { encoding: 'utf8', timeout: 3_000, killSignal: 'SIGKILL' })
      assert.equal(child.error, undefined, input); assert.equal(child.status, 1, input)
      assert.match(child.stderr, input === 'validator' ? /Validator JAR is outside its bounds/ : /regular file/)
      assert.equal(child.stdout, ''); assert.equal(lstatSync(pipe).isFIFO(), true)
      assert.equal(existsSync(join(f.config.audit.directory, '.signer.lock')), false)
    }
    t.diagnostic(JSON.stringify({ namedPipeStartupInputs: inputs, allRejectedWithoutTimeout: true }))
  })
for (const fault of ['receipt', 'validator']) {
  test(`a named-pipe ${fault} withholds signing while mTLS stays responsive and exact retry recovers`,
    { skip: process.platform === 'win32', timeout: 15_000 }, async t => {
      const copy = join(root, `fifo-validator-${fault}.jar`); copyFileSync(jar, copy)
      const f = configuration(config => { config.validator.jar = copy })
      const { child, port } = await childService(t, f.path)
      const request = designRequest(), next = designRequest()
      const first = await call(port, tls.author, '/v1/sign/design', request)
      assert.equal(first.status, 200)
      const receipt = join(f.config.audit.directory, `${sha(Buffer.from(`${tls.author.fingerprint}\n${request.requestId}`))}.receipt`)
      const path = fault === 'receipt' ? receipt : copy, original = readFileSync(path)
      const saved = join(f.directory, 'original')
      renameSync(path, saved)
      try {
        namedPipe(path)
        assert.deepEqual(await call(port, tls.author, '/v1/sign/design', fault === 'receipt' ? request : next),
          { status: 503, body: { error: 'SIGNING_UNAVAILABLE' }, noStore: 'no-store' })
        assert.equal((await call(port, tls.author, '/v1/keys')).status, 200)
        assert.equal(lstatSync(path).isFIFO(), true); assert.deepEqual(readFileSync(saved), original)
      } finally { unlinkSync(path); renameSync(saved, path) }
      assert.deepEqual(await call(port, tls.author, '/v1/sign/design', request), first)
      const recovered = await call(port, tls.author, '/v1/sign/design', next)
      assert.equal(recovered.status, 200); assert.equal(recovered.body.sequence, 2)
      assert.equal(recovered.body.previous, first.body.receiptSha256)
      await stopChild(child)
      assert.equal(existsSync(join(f.config.audit.directory, '.signer.lock')), false)
      t.diagnostic(JSON.stringify({ namedPipeFault: fault, processPid: child.pid, rejectedStatus: 503,
        keysStatusDuringFault: 200, exactRetryRecovered: true, nextSequence: 2, exitCode: child.exitCode }))
    })
}
test('a named-pipe lock fails shutdown without blocking and permits explicit owned recovery',
  { skip: process.platform === 'win32', timeout: 15_000 }, async t => {
    const f = configuration(), { child, port } = await childService(t, f.path)
    const request = designRequest(), first = await call(port, tls.author, '/v1/sign/design', request)
    assert.equal(first.status, 200)
    const lock = join(f.config.audit.directory, '.signer.lock'), saved = join(f.directory, 'original.lock')
    const original = readFileSync(lock)
    renameSync(lock, saved)
    try {
      namedPipe(lock)
      assert.deepEqual(await call(port, tls.author, '/v1/sign/design', request),
        { status: 503, body: { error: 'SIGNING_UNAVAILABLE' }, noStore: 'no-store' })
      assert.equal((await call(port, tls.author, '/v1/keys')).status, 200)
      await stopChild(child, 1)
      assert.equal(lstatSync(lock).isFIFO(), true); assert.deepEqual(readFileSync(saved), original)
    } finally { unlinkSync(lock); renameSync(saved, lock) }
    assert.equal(JSON.parse(readFileSync(lock)).pid, child.pid)
    await assert.rejects(startSigningService(f.path), /lock exists/)
    // The test owns and has observed the old process exit; production never clears stale locks itself.
    unlinkSync(lock)
    const recovered = await childService(t, f.path)
    assert.deepEqual(await call(recovered.port, tls.author, '/v1/sign/design', request), first)
    await stopChild(recovered.child)
    t.diagnostic(JSON.stringify({ namedPipeFault: 'lock', processPid: child.pid, exitCode: child.exitCode,
      originalLockPreserved: true, explicitOwnedRecovery: true, recoveryProcessPid: recovered.child.pid }))
  })

for (const fault of ['readable-link', 'dangling-link', 'file', 'missing', 'empty-replacement',
  'copied-replacement', 'relaxed-permissions', 'unreadable']) {
  test(`a ${fault} audit directory refuses access until its original identity is restored`,
    { skip: process.platform === 'win32' && ['readable-link', 'dangling-link', 'relaxed-permissions', 'unreadable'].includes(fault)
      || fault === 'unreadable' && process.getuid?.() === 0 }, async t => {
      const f = await fixture(t), request = designRequest(), next = designRequest()
      const first = await call(f, tls.author, '/v1/sign/design', request)
      assert.equal(first.status, 200)
      const path = f.config.audit.directory, saved = join(f.directory, 'original-audit')
      const originals = new Map(readdirSync(path).map(name => [name, readFileSync(join(path, name))]))
      const index = f.audit.records
      const modeFault = ['relaxed-permissions', 'unreadable'].includes(fault)
      if (modeFault) chmodSync(path, fault === 'unreadable' ? 0o000 : 0o755)
      else {
        renameSync(path, saved)
        if (fault.endsWith('link')) symlinkSync(fault === 'readable-link' ? saved : join(f.directory, 'missing'), path)
        else if (fault === 'file') privateWrite(path, 'directory replacement')
        else if (fault.endsWith('replacement')) {
          mkdirSync(path, { mode: 0o700 })
          if (fault === 'copied-replacement')
            for (const [name, bytes] of originals) privateWrite(join(path, name), bytes)
        }
      }
      try {
        for (const body of [request, next, { ...request, documentBase64: arena.toString('base64') }]) {
          assert.deepEqual(await call(f, tls.author, '/v1/sign/design', body),
            { status: 503, body: { error: 'SIGNING_UNAVAILABLE' }, noStore: 'no-store' })
          assert.equal(f.audit.records, index); assert.equal(f.audit.records.size, 1)
          assert.equal(f.audit.head, first.body.receiptSha256)
        }
        assert.equal((await call(f, tls.author, '/v1/keys')).status, 200)
        if (fault.endsWith('replacement')) {
          assert.deepEqual(readdirSync(path).sort(), fault === 'copied-replacement' ? [...originals.keys()].sort() : [])
          for (const name of readdirSync(path)) assert.deepEqual(readFileSync(join(path, name)), originals.get(name))
        } else if (fault === 'file') assert.equal(readFileSync(path, 'utf8'), 'directory replacement')
        else if (fault.endsWith('link')) assert.equal(lstatSync(path).isSymbolicLink(), true)
        else if (fault === 'missing') assert.equal(existsSync(path), false)
      } finally {
        if (modeFault) chmodSync(path, 0o700)
        else {
          if (fault.endsWith('replacement')) rmSync(path, { recursive: true })
          else if (fault !== 'missing') unlinkSync(path)
          renameSync(saved, path)
        }
      }
      assert.deepEqual(readdirSync(path).sort(), [...originals.keys()].sort())
      for (const [name, bytes] of originals) assert.deepEqual(readFileSync(join(path, name)), bytes)
      assert.deepEqual(await call(f, tls.author, '/v1/sign/design', request), first)
      const conflict = await call(f, tls.author, '/v1/sign/design', { ...request, documentBase64: arena.toString('base64') })
      assert.equal(conflict.status, 409); assert.equal(conflict.body.error, 'REQUEST_ID_CONFLICT')
      const recovered = await call(f, tls.author, '/v1/sign/design', next)
      assert.equal(recovered.status, 200); assert.equal(recovered.body.sequence, 2)
      assert.equal(recovered.body.previous, first.body.receiptSha256)
      t.diagnostic(JSON.stringify({ auditDirectoryFault: fault, filesUnchanged: true, exactRetryRecovered: true, nextSequence: 2 }))
    })
}
for (const fault of ['absent', 'readable-link', 'dangling-link', 'directory', 'changed', 'unreadable']) {
  test(`a ${fault} signing lock refuses requests until the original owned lock returns`,
    { skip: process.platform === 'win32' && ['readable-link', 'dangling-link', 'unreadable'].includes(fault)
      || fault === 'unreadable' && process.getuid?.() === 0 }, async t => {
      const f = await fixture(t), request = designRequest(), next = designRequest()
      const first = await call(f, tls.author, '/v1/sign/design', request)
      assert.equal(first.status, 200)
      const path = join(f.config.audit.directory, '.signer.lock'), saved = join(f.directory, 'original.lock')
      const bytes = readFileSync(path), index = f.audit.records
      const receipt = join(f.config.audit.directory, `${f.audit.id(tls.author.fingerprint, request.requestId)}.receipt`)
      const originalReceipt = readFileSync(receipt)
      renameSync(path, saved)
      try {
        if (fault.endsWith('link')) symlinkSync(fault === 'readable-link' ? saved : join(f.directory, 'missing'), path)
        else if (fault === 'directory') mkdirSync(path)
        else if (fault === 'changed') privateWrite(path, JSON.stringify({ ...JSON.parse(bytes), token: randomUUID() }))
        else if (fault === 'unreadable') { privateWrite(path, bytes); chmodSync(path, 0o000) }
        for (const body of [request, next])
          assert.deepEqual(await call(f, tls.author, '/v1/sign/design', body),
            { status: 503, body: { error: 'SIGNING_UNAVAILABLE' }, noStore: 'no-store' })
        assert.equal((await call(f, tls.author, '/v1/keys')).status, 200)
        assert.equal(f.audit.records, index); assert.equal(f.audit.records.size, 1)
        assert.equal(f.audit.head, first.body.receiptSha256)
        assert.deepEqual(readFileSync(saved), bytes); assert.deepEqual(readFileSync(receipt), originalReceipt)
        assert.equal(readdirSync(f.config.audit.directory).filter(name => name.endsWith('.receipt')).length, 1)
      } finally {
        if (fault === 'directory') rmdirSync(path)
        else if (fault !== 'absent') unlinkSync(path)
        renameSync(saved, path)
      }
      assert.deepEqual(await call(f, tls.author, '/v1/sign/design', request), first)
      const recovered = await call(f, tls.author, '/v1/sign/design', next)
      assert.equal(recovered.status, 200); assert.equal(recovered.body.sequence, 2)
      assert.equal(recovered.body.previous, first.body.receiptSha256)
      t.diagnostic(JSON.stringify({ auditLockFault: fault, originalReceiptUnchanged: true, exactRetryRecovered: true, nextSequence: 2 }))
    })
}
for (const fault of ['directory', 'lock']) {
  test(`a ${fault} change while Java validation is running is checked again before commit`,
    { skip: process.platform === 'win32', timeout: 15_000 }, async t => {
      const directory = mkdtempSync(join(root, 'validation-gate-')), wrapper = join(directory, 'java')
      const marker = join(directory, 'waiting'), gate = join(directory, 'continue')
      privateWrite(gate, 'continue')
      privateWrite(wrapper, `#!/usr/bin/env node
import { existsSync, writeFileSync } from 'node:fs'
import { spawn } from 'node:child_process'
const start = () => {
  const child = spawn(${JSON.stringify(java)}, process.argv.slice(2), { stdio: 'inherit' })
  child.once('error', () => { process.exitCode = 1 })
  child.once('exit', code => { process.exitCode = code ?? 1 })
}
if (existsSync(${JSON.stringify(gate)})) start()
else {
  writeFileSync(${JSON.stringify(marker)}, 'waiting')
  const timer = setInterval(() => {
    if (existsSync(${JSON.stringify(gate)})) { clearInterval(timer); start() }
  }, 10)
}
`)
      chmodSync(wrapper, 0o700)
      const f = await fixture(t, config => { config.validator.java = wrapper })
      const request = designRequest(), next = designRequest(), first = await call(f, tls.author, '/v1/sign/design', request)
      assert.equal(first.status, 200)
      unlinkSync(gate)
      const pending = call(f, tls.author, '/v1/sign/design', next)
      const saved = join(f.directory, 'original-audit'), path = f.config.audit.directory
      const lock = join(path, '.signer.lock'), originalLock = readFileSync(lock)
      let changed = false
      try {
        const deadline = Date.now() + 3_000
        while (!existsSync(marker) && Date.now() < deadline) await new Promise(resolvePromise => setTimeout(resolvePromise, 10))
        assert.equal(existsSync(marker), true)
        if (fault === 'directory') { renameSync(path, saved); mkdirSync(path, { mode: 0o700 }) }
        else privateWrite(lock, JSON.stringify({ ...JSON.parse(originalLock), token: randomUUID() }))
        changed = true
        privateWrite(gate, 'continue')
        assert.deepEqual(await pending, { status: 503, body: { error: 'SIGNING_UNAVAILABLE' }, noStore: 'no-store' })
        assert.equal(f.audit.records.size, 1); assert.equal(f.audit.head, first.body.receiptSha256)
        if (fault === 'directory') assert.deepEqual(readdirSync(path), [])
        else assert.equal(readdirSync(path).filter(name => name.endsWith('.receipt')).length, 1)
      } finally {
        privateWrite(gate, 'continue')
        await pending.catch(() => {})
        if (changed) {
          if (fault === 'directory') { rmSync(path, { recursive: true }); renameSync(saved, path) }
          else privateWrite(lock, originalLock)
        }
      }
      assert.deepEqual(await call(f, tls.author, '/v1/sign/design', request), first)
      const recovered = await call(f, tls.author, '/v1/sign/design', next)
      assert.equal(recovered.status, 200); assert.equal(recovered.body.sequence, 2)
      assert.equal(recovered.body.previous, first.body.receiptSha256)
      t.diagnostic(JSON.stringify({ validationOwnershipFault: fault, originalHeadRetained: true, nextSequence: 2 }))
    })
}
test('shutdown through an audit-directory link preserves the original lock and receipts',
  { skip: process.platform === 'win32', timeout: 15_000 }, async t => {
    const f = configuration(), { child, port } = await childService(t, f.path)
    const request = designRequest(), first = await call(port, tls.author, '/v1/sign/design', request)
    assert.equal(first.status, 200)
    const path = f.config.audit.directory, saved = join(f.directory, 'original-audit')
    const originals = new Map(readdirSync(path).map(name => [name, readFileSync(join(path, name))]))
    renameSync(path, saved)
    try {
      symlinkSync(saved, path)
      await stopChild(child, 1)
      assert.equal(lstatSync(path).isSymbolicLink(), true)
      assert.deepEqual(readdirSync(saved).sort(), [...originals.keys()].sort())
      for (const [name, bytes] of originals) assert.deepEqual(readFileSync(join(saved, name)), bytes)
    } finally { unlinkSync(path); renameSync(saved, path) }
    const lock = join(path, '.signer.lock')
    assert.equal(JSON.parse(readFileSync(lock)).pid, child.pid)
    await assert.rejects(startSigningService(f.path), /lock exists/)
    unlinkSync(lock)
    const recovered = await childService(t, f.path)
    assert.deepEqual(await call(recovered.port, tls.author, '/v1/sign/design', request), first)
    await stopChild(recovered.child)
    t.diagnostic(JSON.stringify({ auditDirectoryShutdown: true, originalFilesPreserved: true,
      processPid: child.pid, exitCode: child.exitCode, recoveryProcessPid: recovered.child.pid, exactRetryRecovered: true }))
  })

for (const fault of ['absent', 'unreadable', 'readable-link', 'dangling-link', 'directory', 'checksum', 'resealed']) {
  test(`a ${fault} receipt withholds replay and restoring it returns the original result`,
    { skip: fault === 'unreadable' && (process.platform === 'win32' || process.getuid?.() === 0)
      || fault.endsWith('link') && process.platform === 'win32' }, async t => {
      const f = await fixture(t), request = designRequest()
      const first = await call(f, tls.author, '/v1/sign/design', request)
      assert.equal(first.status, 200)
      const receipt = join(f.config.audit.directory, `${f.audit.id(tls.author.fingerprint, request.requestId)}.receipt`)
      const saved = join(f.directory, 'original.receipt'), original = readFileSync(receipt)
      renameSync(receipt, saved)
      try {
        if (fault === 'unreadable') { privateWrite(receipt, original); chmodSync(receipt, 0o000) }
        else if (fault.endsWith('link')) symlinkSync(fault === 'readable-link' ? saved : join(f.directory, 'missing'), receipt)
        else if (fault === 'directory') mkdirSync(receipt)
        else if (fault === 'checksum' || fault === 'resealed') {
          const changed = JSON.parse(original); changed.payload.signedAt++
          if (fault === 'resealed') changed.checksum = sha(canonicalReceiptJson(changed.payload))
          privateWrite(receipt, JSON.stringify(changed))
        }
        const denied = await call(f, tls.author, '/v1/sign/design', request)
        assert.deepEqual(denied, { status: 503, body: { error: 'SIGNING_UNAVAILABLE' }, noStore: 'no-store' })
        assert.equal(f.audit.records.size, 1); assert.equal(f.audit.head, first.body.receiptSha256)
        assert.deepEqual(readFileSync(saved), original)
        if (fault === 'absent') assert.ok(!existsSync(receipt))
        else if (fault.endsWith('link')) assert.ok(lstatSync(receipt).isSymbolicLink())
        else if (fault === 'directory') assert.deepEqual(readdirSync(receipt), [])
      } finally {
        if (fault === 'directory') rmdirSync(receipt)
        else if (fault !== 'absent') unlinkSync(receipt)
        renameSync(saved, receipt)
      }
      assert.deepEqual(await call(f, tls.author, '/v1/sign/design', request), first)
      assert.deepEqual(readFileSync(receipt), original)
    })
}

test('large receipt commits and restart verification fit a 64 MiB old-space limit', t => {
  const document = largeProgram()
  assert.ok(document.length > 100_000, 'The fixture must retain a large canonical, Java-validated document')
  const directory = mkdtempSync(join(root, 'large-audit-')), source = join(directory, 'program.json')
  privateWrite(source, document)
  const results = ['commit', 'reload'].map(mode => {
    const child = spawnSync(process.execPath, ['--expose-gc', '--max-old-space-size=64',
      'scripts/fixtures/signing_audit_memory.mjs', mode, join(directory, 'audit'), source, '512'],
    { encoding: 'utf8', timeout: 60_000 })
    assert.equal(child.status, 0, child.stderr)
    const value = JSON.parse(child.stdout)
    assert.equal(value.count, 512); assert.ok(value.firstAndLastVerified && value.capacityAndConflictVerified)
    assert.ok(value.heapUsed < 32 * 1024 * 1024, 'Full signed payloads must not accumulate in the retained heap')
    return value
  })
  assert.equal(results[0].auditHead, results[1].auditHead)
  t.diagnostic(JSON.stringify(results))
})

test('a full 4096-record ledger preserves mTLS retries and its anchored offline audit', async t => {
  const f = await fixture(t, config => {
    config.audit.maxRecords = 4096
    config.clients[0].grants[0].kinds.push('PROGRAM')
  })
  const document = largeProgram()
  const firstRequest = designRequest(document), first = await call(f, tls.author, '/v1/sign/design', firstRequest)
  assert.equal(first.status, 200)
  const selected = [{ request: firstRequest, response: first }]
  // Seed the remaining valid receipts through the production commit API; this is not 4096 HTTP submissions.
  for (let i = 2; i <= 4096; i++) {
    const request = designRequest(document)
    const digest = sha(canonicalReceiptJson({ endpoint: '/v1/sign/design', ...request }))
    const record = f.audit.commit(tls.author.fingerprint, request.requestId, digest, first.body.result, f.configurationSha256)
    if (i === 2048 || i === 4096) selected.push({ request,
      response: { status: 200, noStore: 'no-store', body: { ...record.payload, receiptSha256: record.checksum } } })
  }
  const head = f.audit.head
  assert.equal(f.audit.records.size, 4096)
  await f.close()
  f.config.audit.anchor = { sequence: 4096, receiptSha256: head }
  privateWrite(f.path, JSON.stringify(f.config))
  const restored = await startSigningService(f.path); t.after(() => restored.close())
  for (const item of selected)
    assert.deepEqual(await call(restored, tls.author, '/v1/sign/design', item.request), item.response)
  const full = await call(restored, tls.author, '/v1/sign/design', designRequest(document))
  assert.equal(full.status, 503); assert.equal(full.body.error, 'AUDIT_CAPACITY_REACHED')
  assert.equal(restored.audit.head, head); assert.equal(restored.audit.records.size, 4096)
  await restored.close()
  const audit = spawnSync(process.execPath, ['--max-old-space-size=64', 'scripts/organization_signer.mjs',
    '--audit-directory', f.config.audit.directory, '--expected-head', head, '--expected-records', '4096'],
  { encoding: 'utf8', timeout: 60_000 })
  assert.equal(audit.status, 0, audit.stderr)
  assert.deepEqual(JSON.parse(audit.stdout), { valid: true, auditRecords: 4096, auditHead: head })
  // A valid outer checksum must not allow a damaged signature in a middle receipt.
  const middle = selected[1].request
  const path = join(f.config.audit.directory, `${f.audit.id(tls.author.fingerprint, middle.requestId)}.receipt`)
  const original = readFileSync(path), changed = JSON.parse(original)
  const artifact = Buffer.from(changed.payload.result.artifactBase64, 'base64'); artifact[artifact.length - 1] ^= 1
  changed.payload.result.artifactBase64 = artifact.toString('base64')
  changed.checksum = sha(canonicalReceiptJson(changed.payload))
  try {
    privateWrite(path, JSON.stringify(changed))
    const invalid = spawnSync(process.execPath, ['--max-old-space-size=64', 'scripts/organization_signer.mjs',
      '--audit-directory', f.config.audit.directory, '--expected-head', head, '--expected-records', '4096'],
    { encoding: 'utf8', timeout: 60_000 })
    assert.notEqual(invalid.status, 0); assert.match(invalid.stderr, /Invalid design signature/)
  } finally { privateWrite(path, original) }
  t.diagnostic(JSON.stringify({ seededReceipts: 4095, realMtlSSigningRequests: 1,
    replayedSequences: [1, 2048, 4096], documentBytes: document.length,
    auditHead: head, anchoredOfflineAuditOldSpaceMiB: 64, invalidMiddleSignatureRejected: true }))
})

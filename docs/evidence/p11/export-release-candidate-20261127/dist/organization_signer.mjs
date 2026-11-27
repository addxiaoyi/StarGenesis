/** Organization-owned mTLS signing service. Run separately from Minecraft and its data directory. */
import { createHash, createPrivateKey, randomUUID, sign } from 'node:crypto'
import { spawn } from 'node:child_process'
import { constants, closeSync, fstatSync, fsyncSync, lstatSync, mkdirSync, openSync, opendirSync, readSync, unlinkSync } from 'node:fs'
import { createServer } from 'node:https'
import { isIP } from 'node:net'
import { dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { parseArgs } from 'node:util'
import { MAX_ARTIFACT_BYTES, MAX_DESIGN_BYTES, readBoundedFile, signDesignArtifact,
  signingKeyInfo, verifyDesignSignature, writeNewFile } from './design_exchange.mjs'
import { arenaReviewPayload, verifyArenaReview } from './arena_review_sign.mjs'

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/
const HASH = /^[0-9a-f]{64}$/
const KINDS = new Set(['BLUEPRINT', 'PROGRAM', 'PROTOCOL', 'CONTRACT', 'ARENA_RULESET'])
const ZERO = '0'.repeat(64)
const MAX_BODY = Math.ceil(MAX_DESIGN_BYTES / 3) * 4 + 8192
const MAX_RECEIPT = MAX_BODY + 16_384
const sha = bytes => createHash('sha256').update(bytes).digest('hex')
const json = value => Buffer.from(JSON.stringify(value), 'utf8')

/** Receipts use sorted object keys, ordered arrays, UTF-8 and JSON's compact string/number encoding. */
export function canonicalReceiptJson(value) {
  const sorted = input => {
    if (Array.isArray(input)) return input.map(sorted)
    if (input !== null && typeof input === 'object')
      return Object.fromEntries(Object.keys(input).sort().map(key => [key, sorted(input[key])]))
    return input
  }
  return json(sorted(value))
}

class RequestError extends Error {
  constructor(status, code) { super(code); this.status = status; this.code = code }
}
function reject(status, code) { throw new RequestError(status, code) }
function object(value, fields, optional = []) {
  if (value === null || typeof value !== 'object' || Array.isArray(value)
      || fields.some(field => !Object.hasOwn(value, field))
      || Object.keys(value).some(field => !fields.includes(field) && !optional.includes(field)))
    throw new Error('Unexpected or missing object fields')
}
function text(value, pattern) {
  if (typeof value !== 'string' || !pattern.test(value)) throw new Error('Invalid identifier or fingerprint')
  return value
}
function parseJson(bytes) {
  const value = bytes.toString('utf8')
  if (!Buffer.from(value, 'utf8').equals(bytes)) throw new Error('Malformed UTF-8')
  return JSON.parse(value)
}
function auditAnchor(value, maxRecords) {
  object(value, ['sequence', 'receiptSha256'])
  if (!Number.isInteger(value.sequence) || value.sequence < 0 || value.sequence > maxRecords)
    throw new Error('Audit anchor sequence must be within the configured capacity')
  text(value.receiptSha256, HASH)
  if ((value.sequence === 0) !== (value.receiptSha256 === ZERO))
    throw new Error('Only the empty audit anchor has an all-zero digest')
  return Object.freeze({ sequence: value.sequence, receiptSha256: value.receiptSha256 })
}
function base64(value, limit) {
  if (typeof value !== 'string' || value.length > Math.ceil(limit / 3) * 4) throw new Error('Invalid Base64 size')
  const bytes = Buffer.from(value, 'base64')
  if (bytes.length < 1 || bytes.length > limit || bytes.toString('base64') !== value) throw new Error('Noncanonical Base64')
  return bytes
}
function secret(name) {
  text(name, /^[A-Z_][A-Z0-9_]*$/)
  if (!process.env[name]) throw new Error(`Missing secret environment variable ${name}`)
  return process.env[name]
}
function encryptedKey(path, passphraseEnv) {
  const bytes = readBoundedFile(path, 16_384, true)
  if (!bytes.toString('ascii').startsWith('-----BEGIN ENCRYPTED PRIVATE KEY-----'))
    throw new Error('Service private keys must use encrypted PKCS#8')
  return { bytes, passphrase: secret(passphraseEnv) }
}
function fileDigest(path) {
  // Inspect an opened FIFO without waiting for a writer; only regular JAR files are accepted below.
  const fd = openSync(path, constants.O_RDONLY | (constants.O_NOFOLLOW ?? 0) | (constants.O_NONBLOCK ?? 0))
  try {
    const info = fstatSync(fd)
    if (!info.isFile() || info.size < 1 || info.size > 64 * 1024 * 1024) throw new Error('Validator JAR is outside its bounds')
    const hash = createHash('sha256'), buffer = Buffer.alloc(65_536)
    let bytes = 0, count
    while ((count = readSync(fd, buffer, 0, buffer.length, null)) !== 0) {
      bytes += count
      if (bytes > 64 * 1024 * 1024) throw new Error('Validator JAR grew outside its bounds')
      hash.update(buffer.subarray(0, count))
    }
    return hash.digest('hex')
  } finally { closeSync(fd) }
}

function loadConfiguration(path) {
  const bytes = readBoundedFile(path, 131_072, true)
  const config = parseJson(bytes), directory = dirname(resolve(path))
  object(config, ['version', 'listen', 'tls', 'validator', 'audit', 'keys', 'clients'])
  if (config.version !== 1) throw new Error('Unsupported signer configuration version')
  object(config.listen, ['host', 'port'])
  if (!isIP(config.listen.host) || !Number.isInteger(config.listen.port) || config.listen.port < 0 || config.listen.port > 65535)
    throw new Error('Use an explicit IP address and TCP port')
  object(config.tls, ['keyFile', 'passphraseEnv', 'certificateFile', 'clientCaFile'])
  const tlsKey = encryptedKey(resolve(directory, config.tls.keyFile), config.tls.passphraseEnv)
  const tls = { key: tlsKey.bytes, passphrase: tlsKey.passphrase,
    cert: readBoundedFile(resolve(directory, config.tls.certificateFile), 131_072),
    ca: readBoundedFile(resolve(directory, config.tls.clientCaFile), 131_072) }
  object(config.validator, ['java', 'jar', 'sha256'])
  const validator = { java: resolve(directory, config.validator.java), jar: resolve(directory, config.validator.jar),
    sha256: text(config.validator.sha256, HASH) }
  if (fileDigest(validator.jar) !== validator.sha256) throw new Error('Validator JAR digest mismatch')
  object(config.audit, ['directory', 'maxRecords'], ['anchor'])
  if (!Number.isInteger(config.audit.maxRecords) || config.audit.maxRecords < 1 || config.audit.maxRecords > 4096)
    throw new Error('Audit capacity must be 1..4096 records')
  const anchor = Object.hasOwn(config.audit, 'anchor') ? auditAnchor(config.audit.anchor, config.audit.maxRecords) : undefined
  if (!Array.isArray(config.keys) || config.keys.length < 1 || config.keys.length > 256
      || !Array.isArray(config.clients) || config.clients.length < 1 || config.clients.length > 128)
    throw new Error('Configure 1..256 keys and 1..128 clients')
  const keys = new Map(), fingerprints = new Set()
  for (const entry of config.keys) {
    object(entry, ['role', 'subject', 'privateKeyFile', 'passphraseEnv', 'fingerprint'])
    if (!['author', 'reviewer'].includes(entry.role)) throw new Error('Unsupported key role')
    text(entry.subject, UUID); text(entry.fingerprint, HASH)
    const stored = encryptedKey(resolve(directory, entry.privateKeyFile), entry.passphraseEnv)
    const privateKey = createPrivateKey({ key: stored.bytes, passphrase: stored.passphrase })
    const info = signingKeyInfo(privateKey), id = `${entry.role}:${entry.subject}`
    if (info.keyFingerprint !== entry.fingerprint || keys.has(id) || fingerprints.has(info.keyFingerprint))
      throw new Error('Mismatched fingerprint, duplicate identity or reused signing key')
    keys.set(id, { role: entry.role, subject: entry.subject, privateKey, ...info })
    fingerprints.add(info.keyFingerprint)
  }
  const clients = new Map()
  for (const client of config.clients) {
    object(client, ['certificateSha256', 'requestsPerMinute', 'grants'])
    text(client.certificateSha256, HASH)
    if (clients.has(client.certificateSha256) || !Number.isInteger(client.requestsPerMinute)
        || client.requestsPerMinute < 1 || client.requestsPerMinute > 600
        || !Array.isArray(client.grants) || client.grants.length < 1 || client.grants.length > 256)
      throw new Error('Invalid client grants or rate limit')
    const grants = new Map()
    for (const grant of client.grants) {
      object(grant, ['role', 'subject', 'namespaces', 'kinds'])
      const id = `${grant.role}:${text(grant.subject, UUID)}`
      if (!keys.has(id) || grants.has(id) || !Array.isArray(grant.namespaces) || grant.namespaces.length < 1
          || grant.namespaces.length > 64 || grant.namespaces.some(namespace => typeof namespace !== 'string'
            || !/^[a-z][a-z0-9_-]{0,31}$/.test(namespace))
          || !Array.isArray(grant.kinds) || grant.kinds.length < 1 || grant.kinds.length > KINDS.size
          || grant.kinds.some(kind => !KINDS.has(kind))
          || (grant.role === 'reviewer' && (grant.kinds.length !== 1 || grant.kinds[0] !== 'ARENA_RULESET')))
        throw new Error('Grant must bind a configured identity, design namespaces and design kinds')
      grants.set(id, { namespaces: new Set(grant.namespaces), kinds: new Set(grant.kinds) })
    }
    clients.set(client.certificateSha256, { grants, requestsPerMinute: client.requestsPerMinute })
  }
  return { listen: config.listen, tls, validator, keys, clients, configurationSha256: sha(bytes),
    auditDirectory: resolve(directory, config.audit.directory), maxRecords: config.audit.maxRecords, anchor }
}

function validateResult(result) {
  object(result, ['role', 'subject', 'keyFingerprint', 'publicKeyBase64', 'documentHash', 'designId', 'kind'],
    ['artifactBase64', 'decision', 'reason', 'signatureBase64'])
  text(result.subject, UUID); text(result.keyFingerprint, HASH); text(result.documentHash, HASH)
  if (typeof result.designId !== 'string' || result.designId.length > 128
      || !/^[a-z][a-z0-9_-]{0,31}:[a-z0-9][a-z0-9_./-]{0,94}$/.test(result.designId)
      || result.designId.includes('..') || result.designId.endsWith('/') || !KINDS.has(result.kind))
    throw new Error('Invalid receipt design scope')
  if (result.role === 'author') {
    const artifact = base64(result.artifactBase64, MAX_ARTIFACT_BYTES)
    verifyDesignSignature(artifact, result.subject, result.keyFingerprint)
    // Public-key metadata in the receipt must agree with the artifact's embedded key.
    const keyLength = artifact.readUInt16BE(85)
    const document = JSON.parse(artifact.subarray(91 + keyLength, artifact.length - 64).toString())
    if (artifact.subarray(87, 87 + keyLength).toString('base64') !== result.publicKeyBase64
        || document.metadata.hash !== result.documentHash || document.metadata.id.value !== result.designId
        || document.kind !== result.kind)
      throw new Error('Receipt design metadata mismatch')
  } else if (result.role === 'reviewer') {
    const proof = verifyArenaReview({ ...result, reviewer: result.subject, hash: result.documentHash,
      expectedFingerprint: result.keyFingerprint })
    if (!proof.valid || result.kind !== 'ARENA_RULESET') throw new Error('Receipt reviewer signature is invalid')
  } else throw new Error('Invalid receipt role')
}

/** Immutable, contiguous receipts; return a signature only after its receipt was committed. */
export class SigningAuditLedger {
  constructor(directory, maxRecords, { create = true, anchor } = {}) {
    if (!Number.isInteger(maxRecords) || maxRecords < 1 || maxRecords > 4096)
      throw new Error('Audit capacity must be 1..4096 records')
    this.directory = directory; this.maxRecords = maxRecords; this.unavailable = false
    this.anchor = anchor === undefined ? undefined : auditAnchor(anchor, maxRecords)
    // A nonempty external checkpoint must never initialize a replacement empty ledger.
    if (create && (!this.anchor || this.anchor.sequence === 0)) mkdirSync(directory, { recursive: true, mode: 0o700 })
    this.reload()
  }
  checkDirectory() {
    try {
      const stat = lstatSync(this.directory, { bigint: true })
      if (!stat.isDirectory() || stat.isSymbolicLink() || (process.platform !== 'win32' && (stat.mode & 0o077n) !== 0n))
        throw new Error('Audit directory must be a private regular directory')
      if (this.directoryIdentity && (stat.dev !== this.directoryIdentity.dev || stat.ino !== this.directoryIdentity.ino))
        throw new Error('Audit directory changed after loading')
      this.directoryIdentity ??= { dev: stat.dev, ino: stat.ino }
    } catch (error) { this.unavailable = true; throw error }
  }
  reload() {
    this.unavailable = true
    this.checkDirectory()
    const entries = [], directory = opendirSync(this.directory)
    try {
      let entry
      while ((entry = directory.readSync()) !== null) {
        entries.push(entry.name)
        if (entries.length > this.maxRecords + 65) throw new Error('Audit directory entry limit exceeded')
      }
    } finally { directory.closeSync() }
    const names = entries.filter(name => name !== '.signer.lock' && !/^\.sgdesign-[0-9a-f]{32}\.tmp$/.test(name))
    if (names.length > this.maxRecords || names.some(name => !/^[0-9a-f]{64}\.receipt$/.test(name)))
      throw new Error('Unknown audit entries or audit capacity exceeded')
    // Verify one complete receipt at a time; retain only its bounded replay/chain index.
    const records = names.map(name => this.indexRecord(this.readReceipt(name)))
      .sort((a, b) => a.sequence - b.sequence)
    const index = new Map(); let head = ZERO
    for (const record of records) {
      if (record.sequence !== index.size + 1 || record.previous !== head)
        throw new Error('Audit receipt chain is incomplete or reordered')
      index.set(record.id, record)
      head = record.checksum
    }
    // The pin identifies an accepted prefix, so later valid receipts remain recoverable.
    if (this.anchor && this.anchor.sequence > 0
        && records[this.anchor.sequence - 1]?.checksum !== this.anchor.receiptSha256)
      throw new Error('Audit chain does not contain the independently retained anchor')
    // Recovery may extend the chain, but must not forget receipts already known to this process.
    // Receipts after the external anchor are also pinned for the lifetime of this process.
    for (const [id, known] of this.records ?? []) {
      if (index.get(id)?.checksum !== known.checksum)
        throw new Error('Audit reload would remove or change an indexed receipt')
    }
    this.records = index; this.head = head
    this.unavailable = false
  }
  readReceipt(name) {
    this.checkDirectory()
    const envelope = parseJson(readBoundedFile(join(this.directory, name), MAX_RECEIPT, true))
    object(envelope, ['payload', 'checksum'])
    const { payload, checksum } = envelope
    object(payload, ['version', 'sequence', 'previous', 'client', 'requestId', 'requestHash', 'signedAt', 'configurationSha256', 'result'])
    if (payload.version !== 1 || checksum !== sha(canonicalReceiptJson(payload)) || !Number.isSafeInteger(payload.sequence)
        || payload.sequence < 1 || !Number.isSafeInteger(payload.signedAt) || payload.signedAt < 0)
      throw new Error('Invalid audit receipt or checksum')
    text(payload.previous, HASH); text(payload.client, HASH); text(payload.requestId, UUID); text(payload.requestHash, HASH)
    text(payload.configurationSha256, HASH)
    if (name !== `${this.id(payload.client, payload.requestId)}.receipt`) throw new Error('Receipt identity mismatch')
    validateResult(payload.result)
    return envelope
  }
  indexRecord({ payload, checksum }) {
    return { id: this.id(payload.client, payload.requestId), sequence: payload.sequence,
      previous: payload.previous, requestHash: payload.requestHash, checksum }
  }
  id(client, requestId) { return sha(Buffer.from(`${client}\n${requestId}`)) }
  find(client, requestId, requestHash) {
    this.checkDirectory()
    if (this.unavailable) this.reload()
    const entry = this.records.get(this.id(client, requestId))
    if (!entry) return undefined
    if (entry.requestHash !== requestHash) reject(409, 'REQUEST_ID_CONFLICT')
    const record = this.readReceipt(`${entry.id}.receipt`)
    if (record.checksum !== entry.checksum) throw new Error('Audit receipt changed after indexing')
    return record
  }
  synchronize() {
    this.checkDirectory()
    // POSIX directory fsync makes the receipt's new name durable as well as its contents.
    // Node does not expose directory fsync on Windows; Windows power-loss durability is not claimed.
    if (process.platform === 'win32') return
    const fd = openSync(this.directory, constants.O_RDONLY | constants.O_DIRECTORY | (constants.O_NOFOLLOW ?? 0))
    try { fsyncSync(fd) } finally { closeSync(fd) }
  }
  commit(client, requestId, requestHash, result, configurationSha256) {
    this.checkDirectory()
    if (this.unavailable) this.reload()
    if (this.records.size >= this.maxRecords) reject(503, 'AUDIT_CAPACITY_REACHED')
    const payload = { version: 1, sequence: this.records.size + 1, previous: this.head, client, requestId,
      requestHash, signedAt: Date.now(), configurationSha256, result }
    const record = { payload, checksum: sha(canonicalReceiptJson(payload)) }, bytes = json(record), id = this.id(client, requestId)
    if (bytes.length > MAX_RECEIPT) throw new Error('Audit receipt exceeds its byte budget')
    try { writeNewFile(join(this.directory, `${id}.receipt`), bytes); this.synchronize() }
    catch (error) {
      try { this.reload() } catch { this.unavailable = true }
      reject(503, 'AUDIT_COMMIT_FAILED')
    }
    this.records.set(id, this.indexRecord(record)); this.head = record.checksum
    return record
  }
}

async function validateWithJava(validator, mode, bytes, extra = []) {
  if (fileDigest(validator.jar) !== validator.sha256) reject(503, 'VALIDATOR_CHANGED')
  // Pass only platform execution settings, never service secrets or injected JVM options.
  const env = Object.fromEntries(['PATH', 'SystemRoot', 'WINDIR', 'TEMP', 'TMP', 'LANG', 'LC_ALL']
    .filter(name => process.env[name] !== undefined).map(name => [name, process.env[name]]))
  return new Promise((resolvePromise, rejectPromise) => {
    const child = spawn(validator.java, ['-Xmx128m', '-XX:ActiveProcessorCount=2', '-cp', validator.jar,
      'dev.stargenesis.design.DesignExchangeCli', mode, ...extra], { env, stdio: ['pipe', 'pipe', 'pipe'] })
    const chunks = []; let total = 0, failure
    const fail = error => {
      if (failure) return
      failure = error
      clearTimeout(timer); chunks.length = 0
      child.kill('SIGKILL')
    }
    const timer = setTimeout(() => fail(new RequestError(422, 'VALIDATOR_TIMEOUT')), 30_000)
    child.on('error', () => fail(new RequestError(503, 'VALIDATOR_UNAVAILABLE')))
    child.stdout.on('data', chunk => {
      if (failure) return
      total += chunk.length
      if (total > MAX_ARTIFACT_BYTES + 8192) fail(new RequestError(422, 'VALIDATOR_OUTPUT_LIMIT'))
      else chunks.push(chunk)
    })
    child.stderr.on('data', chunk => {
      if (failure) return
      total += chunk.length
      if (total > MAX_ARTIFACT_BYTES + 8192) fail(new RequestError(422, 'VALIDATOR_OUTPUT_LIMIT'))
    })
    child.stdin.on('error', () => {})
    child.once('close', code => {
      clearTimeout(timer)
      // Keep the queue slot and shutdown lock until the child and its output streams are closed.
      if (failure) rejectPromise(failure)
      else if (code !== 0) rejectPromise(new RequestError(422, 'DESIGN_VALIDATION_FAILED'))
      else resolvePromise(Buffer.concat(chunks))
    })
    child.stdin.end(bytes)
  })
}

async function bodyOf(request) {
  if (request.headers['content-type'] !== 'application/json' || request.headers['content-encoding'])
    reject(415, 'JSON_CONTENT_TYPE_REQUIRED')
  const length = request.headers['content-length']
  if (length !== undefined && (!/^[0-9]+$/.test(length) || Number(length) > MAX_BODY)) reject(413, 'REQUEST_TOO_LARGE')
  let size = 0; const chunks = []
  request.setTimeout(10_000, () => request.destroy())
  for await (const chunk of request) {
    size += chunk.length
    if (size > MAX_BODY) reject(413, 'REQUEST_TOO_LARGE')
    chunks.push(chunk)
  }
  request.setTimeout(0)
  try { return parseJson(Buffer.concat(chunks)) } catch { reject(400, 'INVALID_JSON') }
}
function response(res, status, value) {
  if (res.destroyed) return
  res.writeHead(status, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store', 'X-Content-Type-Options': 'nosniff' })
  res.end(json(value))
}

export async function startSigningService(configPath) {
  const config = loadConfiguration(resolve(configPath))
  const audit = new SigningAuditLedger(config.auditDirectory, config.maxRecords, { anchor: config.anchor })
  const lockPath = join(config.auditDirectory, '.signer.lock')
  const lock = json({ version: 1, token: randomUUID(), pid: process.pid, startedAt: Date.now() })
  try { audit.checkDirectory(); writeNewFile(lockPath, lock) }
  catch { throw new Error('Signing audit lock exists or cannot be created; verify process ownership before recovering a stale lock') }
  const assertLock = () => {
    audit.checkDirectory()
    if (!readBoundedFile(lockPath, 1024, true).equals(lock)) throw new Error('Signing audit lock ownership changed')
  }
  const releaseLock = () => {
    assertLock()
    unlinkSync(lockPath)
  }
  try {
  // Reload after taking the exclusive lock, since another process could have just stopped.
  audit.reload()
  let queue = Promise.resolve(), pending = 0, closing = false
  const windows = new Map(), sockets = new Set(), responseDrains = new Map()
  async function signRequest(clientId, client, endpoint, body) {
    const role = endpoint === '/v1/sign/design' ? 'author' : 'reviewer'
    try {
      object(body, ['requestId', 'subject', 'expectedFingerprint', 'documentBase64'], role === 'reviewer' ? ['decision', 'reason'] : [])
      text(body.requestId, UUID); text(body.subject, UUID); text(body.expectedFingerprint, HASH)
      if (role === 'reviewer') arenaReviewPayload({ hash: ZERO, reviewer: body.subject, decision: body.decision, reason: body.reason ?? '' })
    } catch { reject(400, 'INVALID_SIGN_REQUEST') }
    const id = `${role}:${body.subject}`, grant = client.grants.get(id), key = config.keys.get(id)
    if (!grant || !key) reject(403, 'SIGNING_IDENTITY_NOT_GRANTED')
    if (body.expectedFingerprint !== key.keyFingerprint) reject(409, 'SIGNING_KEY_CHANGED')
    let document
    try { document = base64(body.documentBase64, MAX_DESIGN_BYTES) } catch { reject(400, 'INVALID_DOCUMENT_ENCODING') }
    const requestHash = sha(canonicalReceiptJson({ endpoint, requestId: body.requestId, subject: body.subject,
      expectedFingerprint: body.expectedFingerprint, documentBase64: body.documentBase64,
      ...(role === 'reviewer' ? { decision: body.decision, reason: body.reason ?? '' } : {}) }))
    assertLock()
    const existing = audit.find(clientId, body.requestId, requestHash)
    const assertScope = (kind, designId) => {
      if (!grant.kinds.has(kind) || !grant.namespaces.has(designId.split(':')[0])) reject(403, 'DESIGN_SCOPE_NOT_GRANTED')
    }
    if (existing) {
      assertScope(existing.payload.result.kind, existing.payload.result.designId)
      // A prior commit may have published the receipt but failed its directory synchronization.
      try { audit.synchronize() } catch { reject(503, 'AUDIT_COMMIT_FAILED') }
      return existing
    }
    if (audit.records.size >= config.maxRecords) reject(503, 'AUDIT_CAPACITY_REACHED')
    const canonical = await validateWithJava(config.validator, 'canonicalize', document)
    const design = parseJson(canonical), metadata = design.metadata
    assertScope(design.kind, metadata.id.value)
    const result = { role, subject: body.subject, keyFingerprint: key.keyFingerprint,
      publicKeyBase64: key.publicKeyBase64, documentHash: metadata.hash, designId: metadata.id.value, kind: design.kind }
    if (role === 'author') {
      if (metadata.author !== body.subject) reject(403, 'DESIGN_AUTHOR_MISMATCH')
      const artifact = signDesignArtifact(canonical, key.privateKey, body.subject)
      await validateWithJava(config.validator, 'verify', artifact, [body.subject, key.keyFingerprint])
      result.artifactBase64 = artifact.toString('base64')
    } else {
      if (design.kind !== 'ARENA_RULESET') reject(400, 'REVIEW_REQUIRES_ARENA_RULESET')
      if (body.decision === 'approve' && metadata.author === body.subject) reject(403, 'SELF_APPROVAL_FORBIDDEN')
      const statement = { hash: metadata.hash, reviewer: body.subject, decision: body.decision, reason: body.reason ?? '' }
      result.decision = statement.decision; result.reason = statement.reason
      result.signatureBase64 = sign(null, arenaReviewPayload(statement), key.privateKey).toString('base64')
    }
    // Java validation yields to other work; recheck ownership before publishing a new receipt.
    assertLock()
    return audit.commit(clientId, body.requestId, requestHash, result, config.configurationSha256)
  }
  const server = createServer({ ...config.tls, minVersion: 'TLSv1.3', requestCert: true, rejectUnauthorized: true,
    maxHeaderSize: 8192, handshakeTimeout: 8000 }, async (req, res) => {
    try {
      if (closing) reject(503, 'SERVICE_STOPPING')
      if (!req.socket.authorized) reject(403, 'CLIENT_CERTIFICATE_REQUIRED')
      const certificate = req.socket.getPeerCertificate(), clientId = certificate.raw ? sha(certificate.raw) : ''
      const client = config.clients.get(clientId)
      if (!client) reject(403, 'CLIENT_NOT_GRANTED')
      const now = Date.now(); let window = windows.get(clientId)
      if (!window || now < window.started || now - window.started >= 60_000) {
        window = { started: now, count: 0 }; windows.set(clientId, window)
      }
      if (++window.count > client.requestsPerMinute) reject(429, 'CLIENT_RATE_LIMIT')
      if (req.method === 'GET' && req.url === '/v1/keys') {
        response(res, 200, { keys: [...client.grants.keys()].map(id => {
          const { privateKey, ...info } = config.keys.get(id); return info
        }), configurationSha256: config.configurationSha256 }); return
      }
      if (req.method !== 'POST' || !['/v1/sign/design', '/v1/sign/review'].includes(req.url)) reject(404, 'UNKNOWN_ENDPOINT')
      const body = await bodyOf(req)
      if (closing) reject(503, 'SERVICE_STOPPING')
      if (pending >= 8) reject(503, 'SIGNING_QUEUE_FULL')
      pending++
      if (!res.destroyed && !res.writableFinished) {
        const drained = new Promise(resolvePromise => {
          const done = () => {
            res.removeListener('finish', done); res.removeListener('close', done)
            responseDrains.delete(res); resolvePromise()
          }
          res.once('finish', done); res.once('close', done)
        })
        responseDrains.set(res, drained)
      }
      const work = queue.then(() => {
        if (closing) reject(503, 'SERVICE_STOPPING')
        return signRequest(clientId, client, req.url, body)
      })
      queue = work.catch(() => {})
      let record
      try { record = await work } finally { pending-- }
      response(res, 200, { ...record.payload, receiptSha256: record.checksum })
    } catch (error) {
      response(res, error instanceof RequestError ? error.status : 503,
        { error: error instanceof RequestError ? error.code : 'SIGNING_UNAVAILABLE' })
    }
  })
  server.maxConnections = 32; server.maxHeadersCount = 32; server.maxRequestsPerSocket = 100
  server.requestTimeout = 15_000; server.headersTimeout = 15_000; server.keepAliveTimeout = 5_000
  server.on('tlsClientError', () => {})
  // Track raw connections as well as HTTP work: idle TLS and incomplete requests can outlive server.close().
  server.on('connection', socket => {
    sockets.add(socket)
    socket.once('close', () => sockets.delete(socket))
  })
  await new Promise((resolvePromise, rejectPromise) => {
    server.once('error', rejectPromise)
    server.listen(config.listen.port, config.listen.host, () => { server.removeListener('error', rejectPromise); resolvePromise() })
  })
  let closePromise
  return { server, audit, configurationSha256: config.configurationSha256,
    async close() {
      if (closePromise) return closePromise
      closing = true
      closePromise = (async () => {
        const stopped = new Promise((resolvePromise, rejectPromise) => server.close(error => error ? rejectPromise(error) : resolvePromise()))
        server.closeIdleConnections()
        await queue
        let timer
        try {
          await Promise.race([Promise.all([...responseDrains.values()]),
            new Promise(resolvePromise => { timer = setTimeout(resolvePromise, 1_000) })])
        } finally { clearTimeout(timer) }
        for (const socket of sockets) socket.destroy()
        await stopped
        releaseLock()
      })()
      return closePromise
    } }
  } catch (error) {
    releaseLock()
    throw error
  }
}

async function main() {
  const { values } = parseArgs({ options: { config: { type: 'string' }, help: { type: 'boolean' },
    'audit-directory': { type: 'string' }, 'expected-head': { type: 'string' },
    'expected-records': { type: 'string' }, 'max-records': { type: 'string' } }, strict: true })
  if (values.help) {
    console.log('node organization_signer.mjs --config PRIVATE_CONFIG.json\n'
      + 'node organization_signer.mjs --audit-directory DIRECTORY --expected-head SHA256 --expected-records COUNT [--max-records 4096]')
    return
  }
  if (values['audit-directory']) {
    if (values.config) throw new Error('Audit verification cannot start the signing service')
    text(values['expected-head'], HASH); text(values['expected-records'], /^(0|[1-9][0-9]{0,3})$/)
    const maxRecords = Number(values['max-records'] ?? '4096')
    const audit = new SigningAuditLedger(resolve(values['audit-directory']), maxRecords, { create: false })
    if (audit.head !== values['expected-head'] || audit.records.size !== Number(values['expected-records']))
      throw new Error('Audit does not match the independently retained head and record count')
    console.log(JSON.stringify({ valid: true, auditRecords: audit.records.size, auditHead: audit.head }))
    return
  }
  if (values['expected-head'] || values['expected-records'] || values['max-records']) throw new Error('Supply --audit-directory to verify a saved audit')
  if (!values.config) throw new Error('Supply --config for an explicitly provisioned organization signing service')
  const service = await startSigningService(values.config)
  console.log(JSON.stringify({ event: 'listening', address: service.server.address(), configurationSha256: service.configurationSha256,
    auditRecords: service.audit.records.size, auditHead: service.audit.head }))
  let stopping = false
  const stop = async () => {
    if (stopping) return
    stopping = true
    try { await service.close() } catch { process.exitCode = 1 }
  }
  process.once('SIGINT', stop); process.once('SIGTERM', stop)
}
if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url))
  main().catch(error => { console.error(`Organization signer failed: ${error.message}`); process.exitCode = 1 })

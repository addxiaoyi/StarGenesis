/** Bounded-heap fixture for production ledger commits and reloads; no server or service secrets. */
import assert from 'node:assert/strict'
import { generateKeyPairSync, createHash } from 'node:crypto'
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { SigningAuditLedger } from '../organization_signer.mjs'
import { signDesignArtifact, signingKeyInfo } from '../design_exchange.mjs'

const [mode, directory, documentPath, size] = process.argv.slice(2)
const count = Number(size)
assert.ok(['commit', 'reload'].includes(mode) && Number.isInteger(count) && count >= 1 && count <= 4096)
assert.equal(typeof global.gc, 'function', 'Run this fixture with --expose-gc')
const document = readFileSync(documentPath), sha = bytes => createHash('sha256').update(bytes).digest('hex')
const client = '1'.repeat(64), configuration = '2'.repeat(64)
const requestId = i => `00000000-0000-0000-0000-${String(i).padStart(12, '0')}`
const requestHash = i => sha(Buffer.from(requestId(i)))
const anchorPath = join(directory, '../anchor.json')
const before = process.memoryUsage()
let ledger
if (mode === 'commit') {
  mkdirSync(directory, { mode: 0o700 })
  const { privateKey } = generateKeyPairSync('ed25519'), info = signingKeyInfo(privateKey)
  const meta = JSON.parse(document).metadata
  const artifact = signDesignArtifact(document, privateKey, meta.author)
  const result = { role: 'author', subject: meta.author, ...info, documentHash: meta.hash,
    designId: meta.id.value, kind: JSON.parse(document).kind, artifactBase64: artifact.toString('base64') }
  ledger = new SigningAuditLedger(directory, count)
  for (let i = 1; i <= count; i++) {
    // HTTP operations produce independent result objects and Base64 strings.
    ledger.commit(client, requestId(i), requestHash(i), JSON.parse(JSON.stringify(result)), configuration)
  }
  assert.throws(() => ledger.commit(client, requestId(count + 1), requestHash(count + 1), result, configuration),
    { status: 503, code: 'AUDIT_CAPACITY_REACHED' })
  writeFileSync(anchorPath, JSON.stringify({ head: ledger.head, count, documentSha256: sha(document),
    documentBytes: document.length, keyFingerprint: info.keyFingerprint, publicKeyBase64: info.publicKeyBase64 }),
  { flag: 'wx', mode: 0o600 })
} else ledger = new SigningAuditLedger(directory, count, { create: false })
const anchor = JSON.parse(readFileSync(anchorPath))
assert.equal(ledger.head, anchor.head); assert.equal(ledger.records.size, anchor.count)
assert.equal(sha(document), anchor.documentSha256)
global.gc()
const memory = process.memoryUsage()
const first = ledger.find(client, requestId(1), requestHash(1))
const last = ledger.find(client, requestId(count), requestHash(count))
assert.equal(first.payload.sequence, 1); assert.equal(last.payload.sequence, count)
assert.equal(first.payload.result.artifactBase64, last.payload.result.artifactBase64)
assert.throws(() => ledger.find(client, requestId(1), '3'.repeat(64)), { status: 409, code: 'REQUEST_ID_CONFLICT' })
assert.equal(ledger.records.size, count); assert.equal(ledger.head, anchor.head)
console.log(JSON.stringify({ mode, count, documentBytes: document.length,
  heapBefore: before.heapUsed, heapUsed: memory.heapUsed, rss: memory.rss,
  maxRssKiB: process.resourceUsage().maxRSS, auditHead: ledger.head,
  indexedBytes: Buffer.byteLength(JSON.stringify([...ledger.records.values()])),
  firstAndLastVerified: true, capacityAndConflictVerified: true }))

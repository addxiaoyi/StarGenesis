import assert from 'node:assert/strict'
import { generateKeyPairSync, createHash } from 'node:crypto'
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import { resolve, join } from 'node:path'
import { pathToFileURL } from 'node:url'
const [modulePath, mode, directory, size] = process.argv.slice(2)
const { SigningAuditLedger } = await import(pathToFileURL(resolve(modulePath)))
const { signDesignArtifact, signingKeyInfo } = await import(pathToFileURL(resolve(modulePath, '../design_exchange.mjs')))
const count = Number(size), document = readFileSync(new URL('./large-program.json', import.meta.url))
const sha = bytes => createHash('sha256').update(bytes).digest('hex')
const client = '1'.repeat(64), configuration = '2'.repeat(64)
const requestId = i => `00000000-0000-0000-0000-${String(i).padStart(12, '0')}`
const requestHash = i => sha(Buffer.from(requestId(i)))
let ledger
const before = process.memoryUsage()
if (mode === 'commit') {
  mkdirSync(directory, { mode: 0o700 })
  const { privateKey } = generateKeyPairSync('ed25519'), info = signingKeyInfo(privateKey)
  const meta = JSON.parse(document).metadata
  const artifact = signDesignArtifact(document, privateKey, meta.author)
  const result = { role: 'author', subject: meta.author, ...info, documentHash: meta.hash,
    designId: meta.id.value, kind: 'PROGRAM', artifactBase64: artifact.toString('base64') }
  ledger = new SigningAuditLedger(directory, 4096)
  for (let i = 1; i <= count; i++) {
    // Each HTTP operation creates a distinct result object and Base64 string.
    ledger.commit(client, requestId(i), requestHash(i), JSON.parse(JSON.stringify(result)), configuration)
  }
  writeFileSync(join(directory, '../anchor.json'), JSON.stringify({ head: ledger.head, count,
    documentBytes: document.length, receiptBytes: readFileSync(join(directory, `${ledger.id(client, requestId(1))}.receipt`)).length,
    keyFingerprint: info.keyFingerprint, publicKeyBase64: info.publicKeyBase64 }))
} else {
  ledger = new SigningAuditLedger(directory, 4096, { create: false })
}
global.gc()
const memory = process.memoryUsage()
const first = ledger.find(client, requestId(1), requestHash(1))
const last = ledger.find(client, requestId(count), requestHash(count))
assert.equal(first.payload.sequence, 1); assert.equal(last.payload.sequence, count)
console.log(JSON.stringify({ mode, count: ledger.records.size, documentBytes: document.length,
  heapBefore: before.heapUsed, heapUsed: memory.heapUsed, rss: memory.rss,
  maxRssKiB: process.resourceUsage().maxRSS, auditHead: ledger.head,
  indexedBytes: Buffer.byteLength(JSON.stringify([...ledger.records.values()])),
  firstAndLastVerified: true }))

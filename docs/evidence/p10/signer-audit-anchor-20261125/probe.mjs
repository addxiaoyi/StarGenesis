import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { createHash, generateKeyPairSync } from 'node:crypto'
import { chmodSync, mkdirSync, mkdtempSync, readFileSync, rmSync, unlinkSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { dirname, join, resolve } from 'node:path'
import { pathToFileURL } from 'node:url'
const [modulePath, outputDirectory, mode] = process.argv.slice(2)
assert.ok(process.platform !== 'win32' && process.getuid() !== 0)
mkdirSync(outputDirectory, { recursive: true })
const { SigningAuditLedger, canonicalReceiptJson } = await import(pathToFileURL(resolve(modulePath)))
const { signDesignArtifact, signingKeyInfo } = await import(pathToFileURL(join(dirname(resolve(modulePath)), 'design_exchange.mjs')))
const sealed = spawnSync('/usr/lib/jvm/java-21-openjdk-amd64/bin/java', ['-Xmx128m', '-XX:ActiveProcessorCount=2',
  '-cp', '.work/review-storage-paths-java21.jar', 'dev.stargenesis.design.DesignExchangeCli', 'canonicalize'],
{ input: readFileSync('stargenesis-design/src/main/resources/examples/blueprint.json') })
assert.equal(sealed.status, 0, sealed.stderr.toString())
const sha = bytes => createHash('sha256').update(bytes).digest('hex')
const client = '1'.repeat(64), config = '2'.repeat(64), firstId = '00000000-0000-0000-0000-000000000001',
  secondId = '00000000-0000-0000-0000-000000000002', firstHash = 'a'.repeat(64), secondHash = 'b'.repeat(64)
const reports = []
for (const scenario of ['failed-commit-empty', 'shorter-prefix', 'valid-divergent-chain']) {
  const directory = mkdtempSync(join(tmpdir(), 'sg-signer-anchor-probe-'))
  const audit = join(directory, 'audit'); mkdirSync(audit, { mode: 0o700 })
  try {
    const { privateKey } = generateKeyPairSync('ed25519'), info = signingKeyInfo(privateKey), metadata = JSON.parse(sealed.stdout).metadata
    const result = { role: 'author', subject: metadata.author, ...info, documentHash: metadata.hash,
      designId: metadata.id.value, kind: 'BLUEPRINT',
      artifactBase64: signDesignArtifact(sealed.stdout, privateKey, metadata.author).toString('base64') }
    const ledger = new SigningAuditLedger(audit, 8)
    const first = ledger.commit(client, firstId, firstHash, result, config)
    const firstPath = join(audit, `${ledger.id(client, firstId)}.receipt`), firstBytes = readFileSync(firstPath)
    writeFileSync(join(outputDirectory, `${scenario}-first.receipt`), firstBytes)
    let second, secondPath, secondBytes
    if (scenario !== 'failed-commit-empty') {
      second = ledger.commit(client, secondId, secondHash, result, config)
      secondPath = join(audit, `${ledger.id(client, secondId)}.receipt`); secondBytes = readFileSync(secondPath)
      writeFileSync(join(outputDirectory, `${scenario}-second.receipt`), secondBytes)
    }
    const count = ledger.records.size, head = ledger.head
    let rejected = false, errorCode
    if (scenario === 'failed-commit-empty') {
      unlinkSync(firstPath); chmodSync(audit, 0o500)
      try { ledger.commit(client, secondId, secondHash, result, config) }
      catch (error) { errorCode = error.code; assert.equal(errorCode, 'AUDIT_COMMIT_FAILED') }
      finally { chmodSync(audit, 0o700) }
      try { ledger.find(client, firstId, firstHash) } catch { rejected = true }
    } else {
      if (scenario === 'shorter-prefix') unlinkSync(secondPath)
      else {
        const changed = JSON.parse(firstBytes); changed.payload.signedAt++
        changed.checksum = sha(canonicalReceiptJson(changed.payload))
        const next = JSON.parse(secondBytes); next.payload.previous = changed.checksum
        next.checksum = sha(canonicalReceiptJson(next.payload))
        writeFileSync(firstPath, JSON.stringify(changed)); writeFileSync(secondPath, JSON.stringify(next))
        writeFileSync(join(outputDirectory, `${scenario}-changed-first.receipt`), JSON.stringify(changed))
        writeFileSync(join(outputDirectory, `${scenario}-changed-second.receipt`), JSON.stringify(next))
      }
      try { ledger.reload() } catch { rejected = true }
    }
    const observation = { scenario, rejected, countBefore: count, countAfter: ledger.records.size,
      headBefore: head, headAfter: ledger.head, unavailable: ledger.unavailable, commitError: errorCode }
    if (scenario === 'failed-commit-empty' && mode !== 'fixed') {
      assert.equal(ledger.find(client, firstId, secondHash), undefined)
      const reissued = ledger.commit(client, firstId, secondHash, result, config)
      observation.conflictingRequestReissued = reissued.payload.sequence === 1
      writeFileSync(join(outputDirectory, `${scenario}-reissued.receipt`), readFileSync(firstPath))
    }
    if (mode === 'fixed') {
      assert.ok(rejected && ledger.unavailable)
      assert.equal(ledger.records.size, count); assert.equal(ledger.head, head)
    }
    writeFileSync(firstPath, firstBytes, { mode: 0o600 })
    if (secondPath) writeFileSync(secondPath, secondBytes, { mode: 0o600 })
    ledger.reload()
    assert.deepEqual(ledger.find(client, firstId, firstHash), first)
    if (second) assert.deepEqual(ledger.find(client, secondId, secondHash), second)
    observation.originalRecoveryVerified = true
    reports.push(observation)
  } finally { chmodSync(audit, 0o700); rmSync(directory, { recursive: true, force: true }) }
}
console.log(JSON.stringify({ scenarios: reports, temporaryFixturesRemoved: true }, null, 2))

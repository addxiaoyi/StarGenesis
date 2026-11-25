import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { createHash, generateKeyPairSync } from 'node:crypto'
import { chmodSync, copyFileSync, existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync,
  renameSync, rmSync, symlinkSync, unlinkSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { dirname, join, resolve } from 'node:path'
import { pathToFileURL } from 'node:url'

const [modulePath, outputDirectory, mode] = process.argv.slice(2)
assert.ok(process.platform !== 'win32' && process.getuid() !== 0)
assert.ok(['baseline', 'fixed'].includes(mode))
mkdirSync(outputDirectory, { recursive: true })
const { SigningAuditLedger } = await import(pathToFileURL(resolve(modulePath)))
const { signDesignArtifact, signingKeyInfo } = await import(pathToFileURL(join(dirname(resolve(modulePath)), 'design_exchange.mjs')))
const sealed = spawnSync('/usr/lib/jvm/java-21-openjdk-amd64/bin/java', ['-Xmx128m', '-XX:ActiveProcessorCount=2',
  '-cp', '.work/review-storage-paths-java21.jar', 'dev.stargenesis.design.DesignExchangeCli', 'canonicalize'],
{ input: readFileSync('stargenesis-design/src/main/resources/examples/blueprint.json') })
assert.equal(sealed.status, 0, sealed.stderr.toString())
const client = '1'.repeat(64), config = '2'.repeat(64), firstId = '00000000-0000-0000-0000-000000000001',
  nextId = '00000000-0000-0000-0000-000000000002', firstHash = 'a'.repeat(64), nextHash = 'b'.repeat(64)
const reports = []
for (const fault of ['directory-link', 'replacement-directory', 'relaxed-permissions']) {
  const directory = mkdtempSync(join(tmpdir(), 'sg-signer-directory-probe-'))
  const audit = join(directory, 'audit'), saved = join(directory, 'original')
  mkdirSync(audit, { mode: 0o700 })
  try {
    const { privateKey } = generateKeyPairSync('ed25519'), info = signingKeyInfo(privateKey), metadata = JSON.parse(sealed.stdout).metadata
    const result = { role: 'author', subject: metadata.author, ...info, documentHash: metadata.hash,
      designId: metadata.id.value, kind: 'BLUEPRINT',
      artifactBase64: signDesignArtifact(sealed.stdout, privateKey, metadata.author).toString('base64') }
    const ledger = new SigningAuditLedger(audit, 8)
    const first = ledger.commit(client, firstId, firstHash, result, config)
    const firstName = `${ledger.id(client, firstId)}.receipt`, nextName = `${ledger.id(client, nextId)}.receipt`
    writeFileSync(join(outputDirectory, `${fault}-first.receipt`), readFileSync(join(audit, firstName)))
    const originalIndex = ledger.records
    if (fault === 'relaxed-permissions') chmodSync(audit, 0o755)
    else {
      renameSync(audit, saved)
      if (fault === 'directory-link') symlinkSync(saved, audit)
      else mkdirSync(audit, { mode: 0o700 })
    }
    const beforeFiles = readdirSync(audit)
    let replayReturned = false, commitReturned = false, replayError, commitError
    try { replayReturned = ledger.find(client, firstId, firstHash).checksum === first.checksum }
    catch (error) { replayError = error.message }
    try { ledger.commit(client, nextId, nextHash, result, config); commitReturned = true }
    catch (error) { commitError = error.message }
    const changedFiles = readdirSync(audit), publishedNewFile = existsSync(join(audit, nextName))
    if (publishedNewFile) copyFileSync(join(audit, nextName), join(outputDirectory, `${fault}-next.receipt`))
    const report = { fault, beforeFiles, changedFiles, replayReturned, replayError, commitReturned, commitError,
      publishedNewFile, retainedOriginalIndex: ledger.records === originalIndex,
      count: ledger.records.size, head: ledger.head, firstHead: first.checksum, unavailable: ledger.unavailable }
    if (mode === 'fixed') {
      assert.ok(!replayReturned && !commitReturned && !publishedNewFile && ledger.unavailable)
      assert.equal(ledger.records, originalIndex); assert.equal(ledger.records.size, 1); assert.equal(ledger.head, first.checksum)
    } else {
      assert.ok(publishedNewFile)
      assert.equal(commitReturned, fault !== 'directory-link')
      assert.equal(replayReturned, fault !== 'replacement-directory')
    }
    if (fault === 'directory-link') unlinkSync(audit)
    else if (fault === 'replacement-directory') {
      // The baseline returned the second receipt: preserve it with its original prefix before restoring.
      if (publishedNewFile) copyFileSync(join(audit, nextName), join(saved, nextName))
      rmSync(audit, { recursive: true })
    }
    if (fault === 'relaxed-permissions') chmodSync(audit, 0o700)
    else renameSync(saved, audit)
    ledger.reload()
    assert.deepEqual(ledger.find(client, firstId, firstHash), first)
    if (publishedNewFile) assert.equal(ledger.find(client, nextId, nextHash).payload.sequence, 2)
    report.recoveredKnownReceipts = true
    reports.push(report)
  } finally { rmSync(directory, { recursive: true, force: true }) }
}
console.log(JSON.stringify({ mode, scenarios: reports, temporaryFixturesRemoved: true }, null, 2))

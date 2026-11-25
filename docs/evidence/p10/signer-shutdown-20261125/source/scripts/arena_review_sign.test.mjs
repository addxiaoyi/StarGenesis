import assert from 'node:assert/strict'
import { generateKeyPairSync, verify } from 'node:crypto'
import { chmodSync, copyFileSync, mkdtempSync, readFileSync, rmSync, symlinkSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { spawnSync } from 'node:child_process'
import test from 'node:test'
import { fileURLToPath } from 'node:url'

import { arenaReviewPayload, arenaReviewerKeyInfo, signArenaReview, verifyArenaReview } from './arena_review_sign.mjs'
import { main as designExchange } from './design_exchange.mjs'

const REVIEWER = '00000000-0000-0000-0000-000000000032'
const HASH = 'a'.repeat(64)

test('signs the same domain-separated payload consumed by the Java verifier', () => {
  const { privateKey, publicKey } = generateKeyPairSync('ed25519')
  const result = signArenaReview({
    privateKeyPem: privateKey.export({ type: 'pkcs8', format: 'pem' }),
    hash: HASH,
    reviewer: REVIEWER,
    decision: 'approve',
  })
  const payload = arenaReviewPayload({ hash: HASH, reviewer: REVIEWER, decision: 'approve' })

  assert.equal(payload.toString('utf8'), `StarGenesis/ArenaReviewDecision/1\n${HASH}\n${REVIEWER}\nAPPROVE\n`)
  assert.equal(result.reviewer, REVIEWER)
  assert.equal(result.signatureBase64.length, 88)
  assert.equal(result.publicKeyBase64, publicKey.export({ type: 'spki', format: 'der' }).toString('base64'))
  assert.equal(verify(null, payload, publicKey, Buffer.from(result.signatureBase64, 'base64')), true)
  assert.deepEqual(arenaReviewerKeyInfo(privateKey.export({ type: 'pkcs8', format: 'pem' })), {
    publicKeyBase64: publicKey.export({ type: 'spki', format: 'der' }).toString('base64'),
    keyFingerprint: result.keyFingerprint,
  })
})

test('rejection signatures include the exact reason and cannot be changed', () => {
  const { privateKey, publicKey } = generateKeyPairSync('ed25519')
  const result = signArenaReview({
    privateKeyPem: privateKey.export({ type: 'pkcs8', format: 'pem' }),
    hash: HASH,
    reviewer: REVIEWER,
    decision: 'reject',
    reason: 'Map spawn overlaps an obstacle.',
  })

  assert.equal(verify(null, arenaReviewPayload({ hash: HASH, reviewer: REVIEWER, decision: 'reject',
    reason: 'Map spawn overlaps an obstacle.' }), publicKey, Buffer.from(result.signatureBase64, 'base64')), true)
  assert.equal(verify(null, arenaReviewPayload({ hash: HASH, reviewer: REVIEWER, decision: 'reject',
    reason: 'Different reason.' }), publicKey, Buffer.from(result.signatureBase64, 'base64')), false)
})

test('rejects invalid hashes, outcomes, key types, and rejection text', () => {
  const { privateKey } = generateKeyPairSync('ed25519')
  const pem = privateKey.export({ type: 'pkcs8', format: 'pem' })

  assert.throws(() => arenaReviewPayload({ hash: HASH.toUpperCase(), reviewer: REVIEWER, decision: 'approve' }))
  assert.throws(() => arenaReviewPayload({ hash: HASH, reviewer: REVIEWER, decision: 'reject', reason: 'bad\ntext' }))
  assert.throws(() => arenaReviewPayload({ hash: HASH, reviewer: REVIEWER, decision: 'approve', reason: 'ok' }))
  assert.throws(() => signArenaReview({ privateKeyPem: 'not a key', hash: HASH,
    reviewer: REVIEWER, decision: 'approve' }))
})

test('public-key CLI prints the trust-store key format without exposing private material', () => {
  const { privateKey, publicKey } = generateKeyPairSync('ed25519')
  const directory = mkdtempSync(join(tmpdir(), 'stargenesis-review-key-'))
  const privateKeyPath = join(directory, 'reviewer.pem')
  writeFileSync(privateKeyPath, privateKey.export({ type: 'pkcs8', format: 'pem' }), { mode: 0o600 })
  try {
    const result = spawnSync(process.execPath, [fileURLToPath(new URL('./arena_review_sign.mjs', import.meta.url)),
      'public-key', '--private-key', privateKeyPath], { encoding: 'utf8' })
    assert.equal(result.status, 0, result.stderr)
    const output = JSON.parse(result.stdout)
    assert.equal(output.publicKeyBase64, publicKey.export({ type: 'spki', format: 'der' }).toString('base64'))
    assert.equal(output.keyFingerprint.length, 64)
    assert.equal(result.stdout.includes(privateKey.export({ type: 'pkcs8', format: 'pem' }).toString()), false)
  } finally {
    rmSync(directory, { recursive: true, force: true })
  }
})

test('rejection text rejects unpaired surrogates before UTF-8 encoding', () => {
  for (const reason of ['bad\uD800text', 'bad\uDC00text'])
    assert.throws(() => arenaReviewPayload({ hash: HASH, reviewer: REVIEWER, decision: 'reject', reason }))
  assert.doesNotThrow(() => arenaReviewPayload({ hash: HASH, reviewer: REVIEWER,
    decision: 'reject', reason: '地图需要调整🌍' }))
})

test('offline verification binds the statement to an independently expected fingerprint', () => {
  const { privateKey } = generateKeyPairSync('ed25519')
  const statement = { hash: HASH, reviewer: REVIEWER, decision: 'reject', reason: '地图需要调整🌍' }
  const signed = signArenaReview({ ...statement, privateKeyPem: privateKey.export({ type: 'pkcs8', format: 'pem' }) })
  const proof = { ...statement, publicKeyBase64: signed.publicKeyBase64,
    signatureBase64: signed.signatureBase64, expectedFingerprint: signed.keyFingerprint }

  assert.equal(verifyArenaReview(proof).valid, true)
  assert.equal(verifyArenaReview({ ...proof, reason: '不同理由' }).valid, false)
  assert.equal(verifyArenaReview({ ...proof, expectedFingerprint: '0'.repeat(64) }).valid, false)
  assert.equal(verifyArenaReview({ ...proof, hash: 'b'.repeat(64) }).valid, false)
  assert.throws(() => verifyArenaReview({ ...proof, signatureBase64: signed.signatureBase64.slice(0, -2) }))
  assert.throws(() => verifyArenaReview({ ...proof, publicKeyBase64: `${signed.publicKeyBase64}\n` }))
  assert.throws(() => verifyArenaReview({ ...proof, publicKeyBase64: 'A'.repeat(4096) }))
  assert.throws(() => verifyArenaReview({ ...proof, expectedFingerprint: '' }))
})

test('verify CLI needs no private key and exits unsuccessfully for an invalid proof', () => {
  const { privateKey } = generateKeyPairSync('ed25519')
  const signed = signArenaReview({ privateKeyPem: privateKey.export({ type: 'pkcs8', format: 'pem' }),
    hash: HASH, reviewer: REVIEWER, decision: 'approve' })
  const cli = fileURLToPath(new URL('./arena_review_sign.mjs', import.meta.url))
  const args = [cli, 'verify', '--hash', HASH, '--reviewer', REVIEWER, '--decision', 'approve',
    '--public-key', signed.publicKeyBase64, '--signature', signed.signatureBase64,
    '--fingerprint', signed.keyFingerprint]
  const accepted = spawnSync(process.execPath, args, { encoding: 'utf8' })
  assert.equal(accepted.status, 0, accepted.stderr)
  assert.equal(JSON.parse(accepted.stdout).valid, true)
  const rejected = spawnSync(process.execPath, [...args.slice(0, -1), '0'.repeat(64)], { encoding: 'utf8' })
  assert.equal(rejected.status, 1)
  assert.equal(JSON.parse(rejected.stdout).valid, false)
  const missingPin = spawnSync(process.execPath, args.slice(0, -2), { encoding: 'utf8' })
  assert.equal(missingPin.status, 1)
  assert.match(missingPin.stderr, /Missing required argument --fingerprint/)
})

test('Java and Node use identical multilingual signature vectors', () => {
  const fixture = JSON.parse(readFileSync(new URL(
    '../stargenesis-design/src/test/resources/arena-review-signatures.json', import.meta.url), 'utf8'))
  for (const vector of fixture.vectors) {
    assert.equal(arenaReviewPayload(vector).toString('hex'), vector.payloadHex)
    assert.equal(verifyArenaReview({ ...vector, publicKeyBase64: fixture.publicKeyBase64,
      expectedFingerprint: fixture.keyFingerprint }).valid, true)
  }
})

test('encrypted reviewer keys preserve signatures and reject missing or wrong passphrases', () => {
  const { privateKey } = generateKeyPairSync('ed25519')
  const passphrase = 'synthetic reviewer encryption test secret'
  const encrypted = privateKey.export({ type: 'pkcs8', format: 'pem', cipher: 'aes-256-cbc', passphrase })
  const plaintext = privateKey.export({ type: 'pkcs8', format: 'pem' })
  for (const statement of [
    { hash: HASH, reviewer: REVIEWER, decision: 'approve' },
    { hash: HASH, reviewer: REVIEWER, decision: 'reject', reason: '地图需要调整🌍' },
  ]) {
    const signed = signArenaReview({ ...statement, privateKeyPem: encrypted, passphrase })
    assert.deepEqual(signed, signArenaReview({ ...statement, privateKeyPem: plaintext }))
    assert.equal(verifyArenaReview({ ...statement, ...signed, expectedFingerprint: signed.keyFingerprint }).valid, true)
    assert.throws(() => signArenaReview({ ...statement, privateKeyPem: encrypted }))
    assert.throws(() => signArenaReview({ ...statement, privateKeyPem: encrypted, passphrase: 'wrong' }))
  }
  assert.deepEqual(arenaReviewerKeyInfo(encrypted, passphrase), arenaReviewerKeyInfo(plaintext))
})

test('offline encrypted key generation and backup recovery work with the reviewer CLI', () => {
  const directory = mkdtempSync(join(tmpdir(), 'stargenesis-review-backup-'))
  const keyPath = join(directory, 'reviewer.pem')
  const backup = join(directory, 'reviewer-backup.pem')
  const envName = 'SGREVIEW_BACKUP_TEST_PASSPHRASE'
  const passphrase = 'synthetic reviewer backup recovery fixture'
  const previous = process.env[envName]
  const cli = fileURLToPath(new URL('./arena_review_sign.mjs', import.meta.url))
  const run = (args, env = { ...process.env, [envName]: passphrase }) => spawnSync(process.execPath,
    [cli, ...args], { encoding: 'utf8', env })
  try {
    process.env[envName] = passphrase
    const info = designExchange(['keygen', '--private-key', keyPath, '--passphrase-env', envName])
    const encrypted = readFileSync(keyPath)
    assert.match(encrypted.toString(), /^-----BEGIN ENCRYPTED PRIVATE KEY-----/)
    copyFileSync(keyPath, backup)
    chmodSync(backup, 0o600)
    const publicArgs = ['public-key', '--private-key', keyPath, '--passphrase-env', envName]
    const publicResult = run(publicArgs)
    assert.equal(publicResult.status, 0, publicResult.stderr)
    assert.equal(JSON.parse(publicResult.stdout).keyFingerprint, info.keyFingerprint)
    for (const env of [{ ...process.env, [envName]: '' }, { ...process.env, [envName]: 'wrong' }]) {
      const failed = run(publicArgs, env)
      assert.equal(failed.status, 1)
      assert.equal(failed.stdout, '')
    }
    const statement = ['--hash', HASH, '--reviewer', REVIEWER, '--decision', 'approve']
    const original = run(['sign', '--private-key', keyPath, '--passphrase-env', envName, ...statement])
    assert.equal(original.status, 0, original.stderr)
    // Restore from the encrypted backup after the working copy has been removed.
    rmSync(keyPath)
    const restored = run(['sign', '--private-key', backup, ...statement],
      { ...process.env, SGREVIEW_KEY_PASSPHRASE: passphrase })
    assert.equal(restored.status, 0, restored.stderr)
    assert.deepEqual(JSON.parse(restored.stdout), JSON.parse(original.stdout))
    assert.deepEqual(readFileSync(backup), encrypted)
    const proof = JSON.parse(restored.stdout)
    const verified = run(['verify', ...statement, '--public-key', proof.publicKeyBase64,
      '--signature', proof.signatureBase64, '--fingerprint', info.keyFingerprint], {})
    assert.equal(verified.status, 0, verified.stderr)
    for (const result of [publicResult, original, restored, verified]) {
      assert.equal(`${result.stdout}${result.stderr}`.includes(passphrase), false)
      assert.equal(`${result.stdout}${result.stderr}`.includes('PRIVATE KEY'), false)
    }
    const literalSecret = run(['public-key', '--private-key', backup, '--passphrase', passphrase])
    assert.equal(literalSecret.status, 1)
    assert.equal(literalSecret.stderr.includes(passphrase), false)
    // Release assets keep the reviewer command beside its shared key-file helper.
    for (const name of ['arena_review_sign.mjs', 'design_exchange.mjs'])
      copyFileSync(fileURLToPath(new URL(`./${name}`, import.meta.url)), join(directory, name))
    const packaged = spawnSync(process.execPath, [join(directory, 'arena_review_sign.mjs'), 'public-key',
      '--private-key', backup], { encoding: 'utf8', cwd: directory,
      env: { ...process.env, SGREVIEW_KEY_PASSPHRASE: passphrase } })
    assert.equal(packaged.status, 0, packaged.stderr)
    assert.equal(JSON.parse(packaged.stdout).keyFingerprint, info.keyFingerprint)
  } finally {
    if (previous === undefined) delete process.env[envName]; else process.env[envName] = previous
    rmSync(directory, { recursive: true, force: true })
  }
})

test('reviewer CLI bounds key files and enforces private POSIX permissions', () => {
  const directory = mkdtempSync(join(tmpdir(), 'stargenesis-review-bounds-'))
  const keyPath = join(directory, 'reviewer.pem')
  const cli = fileURLToPath(new URL('./arena_review_sign.mjs', import.meta.url))
  const run = path => spawnSync(process.execPath, [cli, 'public-key', '--private-key', path], { encoding: 'utf8' })
  try {
    writeFileSync(keyPath, Buffer.alloc(16_385), { mode: 0o600 })
    assert.equal(run(keyPath).status, 1)
    const { privateKey } = generateKeyPairSync('ed25519')
    writeFileSync(keyPath, privateKey.export({ type: 'pkcs8', format: 'pem' }))
    if (process.platform !== 'win32') {
      chmodSync(keyPath, 0o644)
      const exposed = run(keyPath)
      assert.equal(exposed.status, 1)
      assert.match(exposed.stderr, /permissions/)
      assert.equal(exposed.stdout, '')
      chmodSync(keyPath, 0o600)
      symlinkSync(keyPath, join(directory, 'linked.pem'))
      assert.equal(run(join(directory, 'linked.pem')).status, 1)
    }
    assert.equal(run(keyPath).status, 0)
  } finally { rmSync(directory, { recursive: true, force: true }) }
})

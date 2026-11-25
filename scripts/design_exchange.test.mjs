import assert from 'node:assert/strict'
import { test } from 'node:test'
import { spawnSync } from 'node:child_process'
import { generateKeyPairSync } from 'node:crypto'
import { chmodSync, lstatSync, mkdtempSync, readFileSync, readdirSync, rmSync, statSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { main, MAX_ARTIFACT_BYTES, MAX_DESIGN_BYTES, readBoundedFile, signDesignArtifact,
  signingKeyInfo, verifyDesignSignature, writeNewFile } from './design_exchange.mjs'

const author = '00000000-0000-0000-0000-000000000001'
const other = '00000000-0000-0000-0000-000000000002'
const { privateKey } = generateKeyPairSync('ed25519')
const fingerprint = signingKeyInfo(privateKey).keyFingerprint
const json = Buffer.from(JSON.stringify({ metadata: { author, source: '中文 / café / 🌌' } }))
const artifact = signDesignArtifact(json, privateKey, author)
const vectors = JSON.parse(readFileSync(new URL('../stargenesis-design/src/test/resources/design-exchange-java-v1.json', import.meta.url)))

test('independent Node verifier accepts six Java-generated formats including Unicode', () => {
  for (const vector of vectors) {
    const verified = verifyDesignSignature(Buffer.from(vector.artifactBase64, 'base64'), vector.author, vector.keyFingerprint)
    assert.equal(verified.signatureValid, true)
  }
})
test('author and key pins are required and a changed signature is rejected', () => {
  assert.equal(verifyDesignSignature(artifact, author, fingerprint).signatureValid, true)
  assert.throws(() => verifyDesignSignature(artifact, other, fingerprint), /another author/)
  assert.throws(() => verifyDesignSignature(artifact, author, '0'.repeat(64)), /Untrusted/)
  assert.throws(() => verifyDesignSignature(artifact, author), /pinned/)
  const changed = Buffer.from(artifact); changed[changed.length - 1] ^= 1
  assert.throws(() => verifyDesignSignature(changed, author, fingerprint), /Invalid design signature/)
  assert.throws(() => signDesignArtifact(json, privateKey, other), /does not match/)
})
test('rejects truncated, trailing, oversized and malformed binary encodings', () => {
  assert.throws(() => verifyDesignSignature(artifact.subarray(0, -1), author, fingerprint))
  assert.throws(() => verifyDesignSignature(Buffer.concat([artifact, Buffer.from([0])]), author, fingerprint), /Trailing/)
  assert.throws(() => verifyDesignSignature(Buffer.alloc(MAX_ARTIFACT_BYTES + 1), author, fingerprint), /size/)
  const malformed = Buffer.from(artifact); malformed[21] |= 128
  assert.throws(() => verifyDesignSignature(malformed, author, fingerprint), /Untrusted/)
  const unknown = Buffer.from(artifact); unknown[4] = 2
  assert.throws(() => verifyDesignSignature(unknown, author, fingerprint), /Unknown/)
  assert.throws(() => signDesignArtifact(Buffer.alloc(MAX_DESIGN_BYTES + 1), privateKey, author), /budget/)
  assert.throws(() => signDesignArtifact(Buffer.from([0xc3, 0x28]), privateKey, author), /UTF-8/)
})
test('only Ed25519 keys are accepted', () => {
  const wrong = generateKeyPairSync('ec', { namedCurve: 'prime256v1' }).privateKey
  assert.throws(() => signingKeyInfo(wrong), /Ed25519/)
})
test('publishes complete new files without overwriting and enforces bounded reads', () => {
  const directory = mkdtempSync(join(tmpdir(), 'sgdesign-'))
  try {
    const path = join(directory, 'artifact.sgdesign')
    writeNewFile(path, artifact)
    assert.deepEqual(readBoundedFile(path, MAX_ARTIFACT_BYTES), artifact)
    assert.throws(() => writeNewFile(path, Buffer.from('replacement')), { code: 'EEXIST' })
    assert.deepEqual(readFileSync(path), artifact)
    assert.deepEqual(readdirSync(directory), ['artifact.sgdesign'])
    assert.throws(() => readBoundedFile(path, 1), /budget/)
    if (process.platform !== 'win32') {
      assert.equal(statSync(path).mode & 0o777, 0o600)
      chmodSync(path, 0o644)
      assert.throws(() => readBoundedFile(path, MAX_ARTIFACT_BYTES, true), /permissions/)
    }
  } finally { rmSync(directory, { recursive: true, force: true }) }
})
test('a named pipe without a writer is rejected before a bounded read can block',
  { skip: process.platform === 'win32' }, () => {
    const directory = mkdtempSync(join(tmpdir(), 'sgdesign-fifo-')), path = join(directory, 'input')
    try {
      const made = spawnSync('mkfifo', [path], { encoding: 'utf8', timeout: 5_000 })
      assert.equal(made.status, 0, made.stderr); chmodSync(path, 0o600)
      const code = `import { readBoundedFile } from ${JSON.stringify(new URL('./design_exchange.mjs', import.meta.url).href)};
        readBoundedFile(process.argv[1], 1024, true)`
      // The child deadline makes a regression fail instead of blocking the test runner's event loop.
      const child = spawnSync(process.execPath, ['--input-type=module', '-e', code, path],
        { encoding: 'utf8', timeout: 3_000, killSignal: 'SIGKILL' })
      assert.equal(child.error, undefined); assert.equal(child.status, 1)
      assert.match(child.stderr, /regular file/); assert.equal(child.stdout, '')
      assert.equal(lstatSync(path).isFIFO(), true)
    } finally { rmSync(directory, { recursive: true, force: true }) }
  })
test('generates encrypted PKCS8 keys, derives only public information and rejects wrong passphrases', () => {
  const directory = mkdtempSync(join(tmpdir(), 'sgdesign-key-'))
  const name = 'SGDESIGN_TEST_PASSPHRASE'
  const previous = process.env[name]
  try {
    process.env[name] = 'test-only passphrase for PKCS8'
    const path = join(directory, 'author.pem')
    const info = main(['keygen', '--private-key', path, '--passphrase-env', name])
    const pem = readFileSync(path)
    assert.match(pem.toString(), /^-----BEGIN ENCRYPTED PRIVATE KEY-----/)
    assert.equal(JSON.stringify(info).includes(process.env[name]), false)
    assert.deepEqual(main(['public-key', '--private-key', path, '--passphrase-env', name]), {
      publicKeyBase64: info.publicKeyBase64, keyFingerprint: info.keyFingerprint
    })
    assert.throws(() => main(['keygen', '--private-key', path, '--passphrase-env', name]), { code: 'EEXIST' })
    assert.deepEqual(readFileSync(path), pem)
    process.env[name] = 'incorrect'
    assert.throws(() => main(['public-key', '--private-key', path, '--passphrase-env', name]))
    delete process.env[name]
    assert.throws(() => main(['public-key', '--private-key', path, '--passphrase-env', name]), /Set the/)
    process.env[name] = 'test-only passphrase for PKCS8'
    writeFileSync(path, privateKey.export({ type: 'pkcs8', format: 'pem' }))
    assert.throws(() => main(['public-key', '--private-key', path, '--passphrase-env', name]), /encrypted/)
  } finally {
    if (previous === undefined) delete process.env[name]; else process.env[name] = previous
    rmSync(directory, { recursive: true, force: true })
  }
})
test('rejects duplicate options and never accepts a command-line passphrase', () => {
  assert.throws(() => main(['keygen', '--private-key', 'a', '--private-key', 'b']), /Duplicate/)
  assert.throws(() => main(['keygen', '--private-key', 'a', '--passphrase', 'secret']), /Unknown option/)
  assert.throws(() => main(['verify', '--validator-jar', 'validator.jar', '--input', 'a', '--author', author]), /fingerprint/)
})

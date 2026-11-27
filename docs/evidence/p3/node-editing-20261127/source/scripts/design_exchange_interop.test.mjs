/** Requires a built plugin JAR; run in the Java CI matrix, not the standalone Node-only job. */
import assert from 'node:assert/strict'
import { after, before, test } from 'node:test'
import { createPrivateKey } from 'node:crypto'
import { spawnSync } from 'node:child_process'
import { existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join, resolve } from 'node:path'
import { main, signDesignArtifact, verifyDesignSignature } from './design_exchange.mjs'

const jar = resolve(process.env.SGDESIGN_VALIDATOR_JAR ?? 'stargenesis-paper/target/stargenesis-paper-4.0.0-SNAPSHOT.jar')
assert.ok(existsSync(jar), 'Build the plugin JAR before running interoperability tests')
const java = process.env.SGDESIGN_JAVA ?? 'java'
const validator = ['--java', java, '--validator-jar', jar]
const author = '00000000-0000-0000-0000-000000000001'
const passphraseName = 'SGDESIGN_INTEROP_TEST_PASSPHRASE'
const previous = process.env[passphraseName]
const directory = mkdtempSync(join(tmpdir(), 'sgdesign-interop-'))
const keyFile = join(directory, 'author.pem')
let info, privateKey
before(() => {
  process.env[passphraseName] = 'test fixture encrypted key passphrase'
  info = main(['keygen', '--private-key', keyFile, '--passphrase-env', passphraseName])
  privateKey = createPrivateKey({ key: readFileSync(keyFile), passphrase: process.env[passphraseName] })
})
after(() => {
  if (previous === undefined) delete process.env[passphraseName]; else process.env[passphraseName] = previous
  rmSync(directory, { recursive: true, force: true })
})
const signArgs = (input, output, authorId = author) => ['sign', ...validator, '--input', input, '--out', output,
  '--private-key', keyFile, '--passphrase-env', passphraseName, '--author', authorId]
const verifyArgs = input => ['verify', ...validator, '--input', input, '--author', author, '--fingerprint', info.keyFingerprint]

for (const example of ['blueprint', 'program', 'protocol', 'contract', 'arena_ruleset', 'arena_ruleset-v2']) {
  test(`Node-signed ${example} passes Java canonical/schema/hash checks and pinned verification`, () => {
    const path = join(directory, `${example}.sgdesign`)
    const signed = main(signArgs(`stargenesis-design/src/main/resources/examples/${example}.json`, path))
    assert.equal(signed.valid, true)
    const verified = main(verifyArgs(path))
    assert.equal(verified.artifactSha256, signed.artifactSha256)
    assert.equal(verified.author, author)
    assert.equal(verified.keyFingerprint, info.keyFingerprint)
    assert.throws(() => main([...verifyArgs(path).slice(0, -1), '0'.repeat(64)]), /Untrusted/)
  })
}
test('OpenSSL independently decrypts the standard PKCS8 key and confirms the documented work factor', () => {
  const decoded = spawnSync('openssl', ['pkey', '-in', keyFile, '-passin', `env:${passphraseName}`, '-pubout', '-outform', 'DER'])
  assert.equal(decoded.status, 0)
  assert.equal(decoded.stdout.toString('base64'), info.publicKeyBase64)
  const structure = spawnSync('openssl', ['asn1parse', '-in', keyFile], { encoding: 'utf8' })
  assert.equal(structure.status, 0)
  assert.match(structure.stdout, /PBES2/)
  assert.match(structure.stdout, /hmacWithSHA256/)
  assert.match(structure.stdout, /INTEGER\s*:0927C0/) // 600,000, checked by a separate DER parser.
  assert.match(structure.stdout, /aes-256-cbc/)
})
test('seals new Unicode designs explicitly, and refuses stale hashes or the wrong author without creating output', () => {
  const input = join(directory, 'new.json')
  const sealed = join(directory, 'sealed.json')
  const source = JSON.parse(readFileSync('stargenesis-design/src/main/resources/examples/blueprint.json', 'utf8'))
  source.metadata.hash = ''; source.metadata.source = '互操作 / café / 🌌\nsecond line'
  writeFileSync(input, JSON.stringify(source))
  main(['seal', ...validator, '--input', input, '--out', sealed])
  assert.equal(JSON.parse(readFileSync(sealed, 'utf8')).metadata.source, source.metadata.source)
  const output = join(directory, 'unicode.sgdesign')
  assert.equal(main(signArgs(sealed, output)).valid, true)
  assert.equal(main(verifyArgs(output)).valid, true)
  const existing = readFileSync(output)
  assert.throws(() => main(signArgs(sealed, output)), { code: 'EEXIST' })
  assert.deepEqual(readFileSync(output), existing)
  const rejected = join(directory, 'rejected.sgdesign')
  assert.throws(() => main(signArgs(sealed, rejected, '00000000-0000-0000-0000-000000000002')), /does not match/)
  assert.equal(existsSync(rejected), false)
  source.metadata.hash = JSON.parse(readFileSync(sealed, 'utf8')).metadata.hash
  source.metadata.source = 'tampered after sealing'; writeFileSync(input, JSON.stringify(source))
  assert.throws(() => main(signArgs(input, rejected)), /Java design validation failed/)
  assert.equal(existsSync(rejected), false)
})
test('a cryptographically valid but noncanonical or invalid design cannot pass full CLI verification', () => {
  const valid = JSON.parse(readFileSync('stargenesis-design/src/main/resources/examples/blueprint.json', 'utf8'))
  const path = join(directory, 'invalid.sgdesign')
  for (const document of [JSON.stringify(valid, null, 2), JSON.stringify({ metadata: { author }, unknown: true })]) {
    const encoded = signDesignArtifact(Buffer.from(document), privateKey, author)
    assert.equal(verifyDesignSignature(encoded, author, info.keyFingerprint).signatureValid, true)
    writeFileSync(path, encoded)
    assert.throws(() => main(verifyArgs(path)), /Java design validation failed/)
  }
})
test('the actual Node CLI verifies using the packaged Java tool and emits no key or passphrase', () => {
  const result = spawnSync(process.execPath, ['scripts/design_exchange.mjs', ...verifyArgs(join(directory, 'blueprint.sgdesign'))],
    { encoding: 'utf8', timeout: 30_000 })
  assert.equal(result.status, 0, result.stderr)
  assert.equal(JSON.parse(result.stdout).valid, true)
  assert.equal(result.stdout.includes(process.env[passphraseName]), false)
  assert.equal(result.stdout.includes('PRIVATE KEY'), false)
})

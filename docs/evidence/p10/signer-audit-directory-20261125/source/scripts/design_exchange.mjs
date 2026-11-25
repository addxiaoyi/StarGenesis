/** Offline Ed25519 tooling. Full design validation always uses the packaged Java DesignCodec. */
import { constants, closeSync, fstatSync, fsyncSync, linkSync, openSync, readSync,
  unlinkSync, writeFileSync } from 'node:fs'
import { createHash, createPrivateKey, createPublicKey, generateKeyPairSync, randomBytes,
  sign, verify } from 'node:crypto'
import { spawnSync } from 'node:child_process'
import { dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { parseArgs } from 'node:util'

export const MAX_DESIGN_BYTES = 262_144
export const MAX_ARTIFACT_BYTES = MAX_DESIGN_BYTES + 512
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i
const SHA256 = /^[0-9a-f]{64}$/
const sha = bytes => createHash('sha256').update(bytes).digest('hex')

function authorId(author) {
  if (typeof author !== 'string' || !UUID.test(author)) throw new Error('Expected a canonical author UUID')
  return author.toLowerCase()
}
function strictText(bytes) {
  const text = bytes.toString('utf8')
  if (!Buffer.from(text, 'utf8').equals(bytes)) throw new Error('Invalid UTF-8')
  return text
}
function payload(author, fingerprint, document) {
  return Buffer.from(`StarGenesis/DesignSignature/1\n${author}\n${fingerprint}\n${sha(document)}`, 'utf8')
}
export function signingKeyInfo(privateKey) {
  if (privateKey.asymmetricKeyType !== 'ed25519') throw new Error('Signing key must be Ed25519')
  const publicKey = createPublicKey(privateKey).export({ type: 'spki', format: 'der' })
  return { publicKeyBase64: publicKey.toString('base64'), keyFingerprint: sha(publicKey) }
}

/** The caller must validate/canonicalize with DesignCodec before signing and validate the artifact afterwards. */
export function signDesignArtifact(canonicalBytes, privateKey, expectedAuthor) {
  const document = Buffer.from(canonicalBytes)
  if (document.length < 2 || document.length > MAX_DESIGN_BYTES) throw new Error('Design exceeds its byte budget')
  const metadata = JSON.parse(strictText(document)).metadata
  const author = authorId(expectedAuthor)
  if (metadata?.author !== author) throw new Error('Design author does not match the expected signing author')
  const { publicKeyBase64, keyFingerprint } = signingKeyInfo(privateKey)
  const publicKey = Buffer.from(publicKeyBase64, 'base64')
  const signature = sign(null, payload(author, keyFingerprint, document), privateKey)
  const header = Buffer.alloc(4 + 1 + 16 + 64 + 2)
  header.writeUInt32BE(0x53474431); header[4] = 1
  Buffer.from(author.replaceAll('-', ''), 'hex').copy(header, 5)
  header.write(keyFingerprint, 21, 64, 'ascii'); header.writeUInt16BE(publicKey.length, 85)
  const length = Buffer.alloc(4); length.writeUInt32BE(document.length)
  const encoded = Buffer.concat([header, publicKey, length, document, signature])
  if (encoded.length > MAX_ARTIFACT_BYTES) throw new Error('Artifact exceeds its byte budget')
  return encoded
}

/** Cryptographic check only. CLI verification additionally requires Java schema/hash/canonical checks. */
export function verifyDesignSignature(encoded, expectedAuthor, expectedFingerprint) {
  if (!Buffer.isBuffer(encoded) || encoded.length < 189 || encoded.length > MAX_ARTIFACT_BYTES)
    throw new Error('Artifact size is outside its byte budget')
  const author = authorId(expectedAuthor)
  if (!SHA256.test(expectedFingerprint ?? '')) throw new Error('Expected a pinned lowercase SHA-256 fingerprint')
  let offset = 0
  const take = count => {
    if (!Number.isInteger(count) || count < 0 || offset + count > encoded.length) throw new Error('Truncated artifact')
    const bytes = encoded.subarray(offset, offset + count); offset += count; return bytes
  }
  if (take(4).readUInt32BE() !== 0x53474431 || take(1)[0] !== 1) throw new Error('Unknown artifact format')
  if (take(16).toString('hex') !== author.replaceAll('-', '')) throw new Error('Artifact belongs to another author')
  const fingerprint = take(64).toString('utf8')
  if (!SHA256.test(fingerprint) || fingerprint !== expectedFingerprint) throw new Error('Untrusted signing fingerprint')
  const keyLength = take(2).readUInt16BE()
  if (keyLength < 32 || keyLength > 128) throw new Error('Public key size is outside its bounds')
  const publicKey = take(keyLength)
  if (sha(publicKey) !== fingerprint) throw new Error('Public key fingerprint mismatch')
  const documentLength = take(4).readUInt32BE()
  if (documentLength < 2 || documentLength > MAX_DESIGN_BYTES) throw new Error('Design size is outside its byte budget')
  const document = take(documentLength)
  const signature = take(64)
  if (offset !== encoded.length) throw new Error('Trailing artifact data')
  const json = strictText(document)
  if (JSON.parse(json).metadata?.author !== author) throw new Error('Design and artifact author mismatch')
  const key = createPublicKey({ key: publicKey, type: 'spki', format: 'der' })
  if (key.asymmetricKeyType !== 'ed25519') throw new Error('Public key must be Ed25519')
  if (!verify(null, payload(author, fingerprint, document), key, signature)) throw new Error('Invalid design signature')
  return { signatureValid: true, author, keyFingerprint: fingerprint, artifactSha256: sha(encoded) }
}

export function readBoundedFile(path, limit, privateFile = false) {
  // A FIFO must not block the process before fstat can reject its file type.
  const fd = openSync(path, constants.O_RDONLY | (constants.O_NOFOLLOW ?? 0) | (constants.O_NONBLOCK ?? 0))
  try {
    const stat = fstatSync(fd)
    if (!stat.isFile() || stat.size > limit) throw new Error('Input must be a regular file within its byte budget')
    if (privateFile && process.platform !== 'win32' && (stat.mode & 0o077) !== 0)
      throw new Error('Private key permissions must exclude group and other users (chmod 600)')
    const bytes = Buffer.alloc(limit + 1)
    let length = 0
    while (length < bytes.length) {
      const count = readSync(fd, bytes, length, bytes.length - length, null)
      if (count === 0) break
      length += count
    }
    if (length > limit) throw new Error('Input exceeds its byte budget')
    return bytes.subarray(0, length)
  } finally { closeSync(fd) }
}

/** Publish a complete file without replacing an existing file or following a target symlink. */
export function writeNewFile(path, bytes, mode = 0o600) {
  const target = resolve(path)
  const temporary = join(dirname(target), `.sgdesign-${randomBytes(16).toString('hex')}.tmp`)
  const fd = openSync(temporary, 'wx', mode)
  try {
    writeFileSync(fd, bytes); fsyncSync(fd)
    linkSync(temporary, target)
  } finally { closeSync(fd); unlinkSync(temporary) }
}

function keyPassphrase(args) {
  const name = args['passphrase-env'] ?? 'SGDESIGN_KEY_PASSPHRASE'
  if (!/^[A-Z_][A-Z0-9_]*$/.test(name)) throw new Error('Passphrase environment variable name is invalid')
  const passphrase = process.env[name]
  if (!passphrase) throw new Error(`Set the ${name} environment variable in a private shell or secret manager`)
  return { name, passphrase }
}
function readPrivateKey(args) {
  const { passphrase } = keyPassphrase(args)
  const pem = readBoundedFile(args['private-key'], 16_384, true)
  if (!pem.toString('ascii').startsWith('-----BEGIN ENCRYPTED PRIVATE KEY-----'))
    throw new Error('Use an encrypted PKCS#8 private key')
  return createPrivateKey({ key: pem, format: 'pem', passphrase })
}
function validateWithJava(args, mode, bytes, extra = []) {
  const env = { ...process.env }
  delete env[args['passphrase-env'] ?? 'SGDESIGN_KEY_PASSPHRASE']
  const child = spawnSync(args.java ?? 'java', ['-Xmx128m', '-XX:ActiveProcessorCount=2', '-cp',
    resolve(args['validator-jar']), 'dev.stargenesis.design.DesignExchangeCli', mode, ...extra],
  { input: bytes, encoding: 'buffer', maxBuffer: MAX_ARTIFACT_BYTES + 8192, timeout: 30_000, env })
  if (child.error || child.status !== 0)
    throw new Error(`Java design validation failed: ${child.error?.message ?? child.stderr?.toString('utf8').trim()}`)
  return child.stdout
}

export function main(argv = process.argv.slice(2)) {
  const modes = {
    keygen: ['private-key', 'passphrase-env', 'openssl'], 'public-key': ['private-key', 'passphrase-env'],
    canonicalize: ['java', 'validator-jar', 'input', 'out'], seal: ['java', 'validator-jar', 'input', 'out'],
    sign: ['java', 'validator-jar', 'input', 'out', 'private-key', 'passphrase-env', 'author'],
    verify: ['java', 'validator-jar', 'input', 'author', 'fingerprint']
  }
  if (argv.length === 0 || argv[0] === '--help') {
    return { usage: 'keygen | public-key | canonicalize | seal | sign | verify',
      options: modes, passphrase: 'Only through --passphrase-env NAME; default SGDESIGN_KEY_PASSPHRASE',
      trust: 'sign requires --author; verify requires --author and an independently pinned --fingerprint' }
  }
  const mode = argv[0]
  if (!modes[mode]) throw new Error(`Unknown mode: ${mode}`)
  const { values: args, tokens } = parseArgs({ args: argv.slice(1), tokens: true,
    options: Object.fromEntries(modes[mode].map(key => [key, { type: 'string' }])) })
  const seen = new Set()
  for (const token of tokens) {
    if (token.kind === 'option' && seen.has(token.name)) throw new Error(`Duplicate --${token.name}`)
    if (token.kind === 'option') seen.add(token.name)
  }
  for (const name of modes[mode].filter(name => !['java', 'openssl', 'passphrase-env'].includes(name)))
    if (!args[name]) throw new Error(`Missing --${name}`)
  if (mode === 'keygen') {
    const { name, passphrase } = keyPassphrase(args)
    if (passphrase.length < 16) throw new Error('New key passphrase must contain at least 16 characters')
    const { privateKey } = generateKeyPairSync('ed25519')
    const bytes = privateKey.export({ type: 'pkcs8', format: 'der' })
    let child
    try {
      child = spawnSync(args.openssl ?? 'openssl', ['pkcs8', '-inform', 'DER', '-topk8', '-v2', 'aes-256-cbc',
        '-v2prf', 'hmacWithSHA256', '-iter', '600000', '-passout', `env:${name}`],
      { input: bytes, maxBuffer: 16_384, timeout: 30_000 })
    } finally { bytes.fill(0) }
    if (child.error || child.status !== 0) throw new Error('OpenSSL could not encrypt the signing key')
    // Round-trip before creating a durable file; no plaintext key is written to disk.
    const restored = createPrivateKey({ key: child.stdout, format: 'pem', passphrase })
    const info = signingKeyInfo(privateKey)
    if (signingKeyInfo(restored).keyFingerprint !== info.keyFingerprint) throw new Error('Encrypted key verification failed')
    writeNewFile(args['private-key'], child.stdout)
    return { ...info, privateKeyFile: resolve(args['private-key']), encryption: 'PKCS#8 PBES2 AES-256-CBC; PBKDF2-HMAC-SHA256, 600000 iterations' }
  }
  if (mode === 'public-key') return signingKeyInfo(readPrivateKey(args))
  const bytes = readBoundedFile(args.input, mode === 'verify' ? MAX_ARTIFACT_BYTES : MAX_DESIGN_BYTES)
  if (mode === 'canonicalize' || mode === 'seal') {
    const canonical = validateWithJava(args, mode, bytes)
    writeNewFile(args.out, canonical)
    return { output: resolve(args.out), sha256: sha(canonical), author: JSON.parse(canonical).metadata.author }
  }
  if (mode === 'sign') {
    const canonical = validateWithJava(args, 'canonicalize', bytes)
    const key = readPrivateKey(args)
    const artifact = signDesignArtifact(canonical, key, args.author)
    const fingerprint = signingKeyInfo(key).keyFingerprint
    verifyDesignSignature(artifact, args.author, fingerprint)
    const validated = JSON.parse(validateWithJava(args, 'verify', artifact, [authorId(args.author), fingerprint]))
    writeNewFile(args.out, artifact)
    return { ...validated, output: resolve(args.out) }
  }
  verifyDesignSignature(bytes, args.author, args.fingerprint)
  return JSON.parse(validateWithJava(args, 'verify', bytes, [authorId(args.author), args.fingerprint]))
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  try { process.stdout.write(`${JSON.stringify(main(), null, 2)}\n`) }
  catch (error) { process.stderr.write(`Design exchange failed: ${error.message}\n`); process.exitCode = 1 }
}

import { createHash, createPrivateKey, createPublicKey, sign, verify } from 'node:crypto'
import { resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { readBoundedFile, signingKeyInfo } from './design_exchange.mjs'

const DOMAIN = 'StarGenesis/ArenaReviewDecision/1\n'
const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i

export function arenaReviewPayload({ hash, reviewer, decision, reason = '' }) {
  if (typeof hash !== 'string' || !/^[0-9a-f]{64}$/.test(hash))
    throw new Error('Review ID must be a full lowercase SHA-256 hash')
  if (typeof reviewer !== 'string' || !UUID_PATTERN.test(reviewer))
    throw new Error('Reviewer must be a canonical UUID')
  if (decision !== 'approve' && decision !== 'reject')
    throw new Error('Decision must be approve or reject')
  if (decision === 'approve' && reason !== '') throw new Error('Approval reason must be empty')
  if (decision === 'reject' && (typeof reason !== 'string' || reason.trim() === '' || reason.length > 240
    || /[\u0000-\u001f\u007f-\u009f]/u.test(reason) || Buffer.from(reason, 'utf8').toString('utf8') !== reason))
    throw new Error('Rejection reason must be 1..240 printable characters')
  const result = decision === 'approve' ? 'APPROVE' : 'REJECT'
  return Buffer.from(`${DOMAIN}${hash}\n${reviewer.toLowerCase()}\n${result}\n${reason}`, 'utf8')
}

export function signArenaReview({ privateKeyPem, passphrase, hash, reviewer, decision, reason = '' }) {
  const privateKey = createPrivateKey({ key: privateKeyPem, format: 'pem', passphrase })
  const keyInfo = signingKeyInfo(privateKey)
  const payload = arenaReviewPayload({ hash, reviewer, decision, reason })
  const signature = sign(null, payload, privateKey)
  return {
    reviewer: reviewer.toLowerCase(),
    decision,
    ...keyInfo,
    signatureBase64: signature.toString('base64'),
  }
}

export function arenaReviewerKeyInfo(privateKeyPem, passphrase) {
  return signingKeyInfo(createPrivateKey({ key: privateKeyPem, format: 'pem', passphrase }))
}

export function verifyArenaReview({ publicKeyBase64, signatureBase64, expectedFingerprint,
  hash, reviewer, decision, reason = '' }) {
  const payload = arenaReviewPayload({ hash, reviewer, decision, reason })
  if (typeof expectedFingerprint !== 'string' || !/^[0-9a-f]{64}$/.test(expectedFingerprint))
    throw new Error('Expected reviewer fingerprint must be a full lowercase SHA-256 hash')
  const publicKeyBytes = canonicalBase64(publicKeyBase64, 128, 'Reviewer public key')
  const signature = canonicalBase64(signatureBase64, 64, 'Reviewer signature')
  if (signature.length !== 64) throw new Error('Reviewer signature must contain exactly 64 bytes')
  const key = createPublicKey({ key: publicKeyBytes, type: 'spki', format: 'der' })
  if (key.asymmetricKeyType !== 'ed25519') throw new Error('Reviewer public key must be Ed25519')
  const keyFingerprint = createHash('sha256').update(publicKeyBytes).digest('hex')
  return {
    valid: keyFingerprint === expectedFingerprint && verify(null, payload, key, signature),
    reviewer: reviewer.toLowerCase(),
    decision,
    keyFingerprint,
  }
}

function canonicalBase64(value, maxBytes, label) {
  if (typeof value !== 'string' || value.length === 0 || value.length > Math.ceil(maxBytes / 3) * 4)
    throw new Error(`${label} must be bounded canonical Base64 data`)
  const decoded = Buffer.from(value, 'base64')
  if (decoded.length > maxBytes || decoded.toString('base64') !== value)
    throw new Error(`${label} must be bounded canonical Base64 data`)
  return decoded
}

function parseArguments(args, mode) {
  const keyArgs = mode === 'verify' ? ['--public-key', '--signature', '--fingerprint'] : ['--private-key']
  const commonArgs = mode === 'public-key' ? [] : ['--hash', '--reviewer', '--decision']
  const optionalArgs = [...(mode === 'public-key' ? [] : ['--reason']),
    ...(mode === 'verify' ? [] : ['--passphrase-env'])]
  const values = new Map()
  for (let index = 0; index < args.length; index += 1) {
    const name = args[index]
    if (![...keyArgs, ...commonArgs, ...optionalArgs].includes(name))
      throw new Error(`Unknown argument: ${name}`)
    if (values.has(name)) throw new Error(`Duplicate argument: ${name}`)
    const value = args[index + 1]
    if (value === undefined || value.startsWith('--')) throw new Error(`Missing value for ${name}`)
    values.set(name, value)
    index += 1
  }
  for (const required of [...keyArgs, ...commonArgs])
    if (!values.has(required)) throw new Error(`Missing required argument ${required}`)
  return values
}

function readReviewerKey(args) {
  const privateKeyPem = readBoundedFile(resolve(args.get('--private-key')), 16_384, true)
  const name = args.get('--passphrase-env') ?? 'SGREVIEW_KEY_PASSPHRASE'
  if (!/^[A-Z_][A-Z0-9_]*$/.test(name)) throw new Error('Passphrase environment variable name is invalid')
  let passphrase
  if (privateKeyPem.toString('ascii').startsWith('-----BEGIN ENCRYPTED PRIVATE KEY-----')) {
    passphrase = process.env[name]
    if (!passphrase) throw new Error(`Set the ${name} environment variable in a private shell or secret manager`)
  }
  return { privateKeyPem, passphrase }
}

function main() {
  try {
    const rawArgs = process.argv.slice(2)
    const mode = ['sign', 'public-key', 'verify'].includes(rawArgs[0]) ? rawArgs.shift() : 'sign'
    const args = parseArguments(rawArgs, mode)
    if (mode === 'public-key') {
      const { privateKeyPem, passphrase } = readReviewerKey(args)
      const keyInfo = arenaReviewerKeyInfo(privateKeyPem, passphrase)
      process.stdout.write(`${JSON.stringify(keyInfo, null, 2)}\n`)
      return
    }
    const statement = {
      hash: args.get('--hash'),
      reviewer: args.get('--reviewer'),
      decision: args.get('--decision'),
      reason: args.get('--reason') ?? '',
    }
    const result = mode === 'verify' ? verifyArenaReview({
      ...statement,
      publicKeyBase64: args.get('--public-key'),
      signatureBase64: args.get('--signature'),
      expectedFingerprint: args.get('--fingerprint'),
    }) : signArenaReview({
      ...statement,
      ...readReviewerKey(args),
    })
    process.stdout.write(`${JSON.stringify(result, null, 2)}\n`)
    if (mode === 'verify' && !result.valid) process.exitCode = 1
  } catch (error) {
    process.stderr.write(`Arena review command failed: ${error.message}\n`)
    process.exitCode = 1
  }
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) main()

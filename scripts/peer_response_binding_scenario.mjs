/** Exact request acknowledgements through the production carrier and disposable proxy. */
import assert from 'node:assert/strict'
import { createHash, createHmac, randomUUID } from 'node:crypto'
import { existsSync, mkdirSync, readFileSync, renameSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { offlinePlayerUuid } from './protocol_proxy_smoke_helpers.mjs'

const hash = bytes => createHash('sha256').update(bytes).digest('hex')
const int = n => { const b = Buffer.alloc(4); b.writeInt32BE(n); return b }
const long = n => { const b = Buffer.alloc(8); b.writeBigInt64BE(BigInt(n)); return b }
const uuid = id => Buffer.from(id.replaceAll('-', ''), 'hex')
const text = value => { const b = Buffer.from(value), n = Buffer.alloc(2); n.writeUInt16BE(b.length); return Buffer.concat([n, b]) }
const signed = (body, secret) => Buffer.concat([body, createHmac('sha256', Buffer.from(secret, 'base64')).update(body).digest()])

export async function testPeerResponseBinding({ options, result, children, source, relaySecret, domain,
  checkpoint, waitFor, waitForMessage }) {
  const factory = domain === 'factory', actor = offlinePlayerUuid(source.username), id = randomUUID()
  const magic = factory ? 0x53474643 : 0x53474143, now = Date.now()
  const authority = !factory && options.arenaAuthority ? 'hub_b' : ''
  const routingVersion = authority ? 2 : 1
  const outbox = join(options.directory, 'hub_a/plugins/StarGenesis', `${domain}-relay/outbox`)
  mkdirSync(outbox, { recursive: true })
  const path = join(outbox, `${id}.bin`)
  const requestBody = args => Buffer.concat([int(magic), int(factory ? 1 : routingVersion), Buffer.from([0]),
    text('hub_a'), text('hub_b'), ...(authority ? [text(authority)] : []), uuid(id), uuid(actor),
    ...(factory ? [] : [long(now), long(now + 30_000)]), Buffer.from([args.length]), ...args.map(text)])
  const body = requestBody(factory ? ['status'] : ['rooms']), packet = signed(body, relaySecret)
  const evidence = { domain, id, actor, created_at: now, authority, request_base64: packet.toString('base64'),
    request_digest: hash(body), fixture_hmac_key_base64: relaySecret, cases: [], wire_responses: [], before_checkpoint: hash(readFileSync(checkpoint)) }
  result.peer_response_binding = evidence
  const captureDirectory = join(options.directory, 'peer-binding-snapshots'); mkdirSync(captureDirectory)
  const check = (name, value) => { result.checks[`peer_response_binding_${name}`] = Boolean(value) }
  const capture = label => {
    const bytes = readFileSync(checkpoint), name = `${label}.checkpoint`
    writeFileSync(join(captureDirectory, name), bytes)
    return { file: `peer-binding-snapshots/${name}`, sha256: hash(bytes) }
  }
  evidence.before = capture('before')
  const publish = () => { assert.ok(!existsSync(path)); writeFileSync(`${path}.fixture`, packet, { flag: 'wx' }); renameSync(`${path}.fixture`, path) }
  const consoleCommand = async (server, command, expected) => {
    const start = result.servers[server].output.length
    children.get(server).stdin.write(`${command}\n`)
    await waitFor(() => result.servers[server].output.slice(start).includes(expected), 5000, expected)
  }
  const quotaCommand = factory ? 'factoryinputquota' : 'arenainputquota'
  const quota = async verb => consoleCommand('hub_b', `${quotaCommand} ${verb} ${actor}`,
    `${factory ? 'SGFACTORY' : 'SGINPUT'} QUOTA ${actor} | ${verb === 'hold' ? 'HOLD 4' : 'RELEASE 4'}`)
  const forward = bytes => consoleCommand('hub_b', `protocoloutboxsend hub_a ${bytes.toString('base64')}`,
    'SGPROTOCOL outbox retransmit | scheduled true')
  const response = (digest, message, legacy = false) => signed(Buffer.concat([
    int(magic), int(legacy ? factory ? 1 : routingVersion : factory ? 2 : 4), Buffer.from([1]),
    ...(!factory && !legacy ? [Buffer.from([routingVersion])] : []), text('hub_b'), text('hub_a'),
    ...(authority ? [text(authority)] : []), uuid(id), uuid(actor),
    ...(factory ? [] : [long(now), long(now + 30_000)]), ...(legacy ? [] : [Buffer.from(digest, 'hex')]), text(message)
  ]), relaySecret)
  await consoleCommand('hub_a', 'peerresponseobserve', 'SGPEER observing packets')
  const messages = [], listener = value => messages.push(String(value))
  source.on('messagestr', listener)
  let released = false
  await quota('hold')
  try {
    const wrongDigest = hash(requestBody(factory ? ['orders'] : ['rooms', '2']))
    for (const [label, legacy, message] of [
      ['wrong-success', false, 'binding-test-success'], ['wrong-rejection', false, 'binding-test-rejected'],
      ['legacy-success', true, 'binding-test-legacy-success'], ['legacy-rejection', true, 'binding-test-legacy-rejected']
    ]) {
      if (!existsSync(path)) publish()
      messages.length = 0
      const bytes = response(wrongDigest, message, legacy), start = result.servers.hub_a.output.length
      await forward(bytes)
      await waitFor(() => result.servers.hub_a.output.slice(start).includes(`SGPEER PACKET ${bytes.toString('base64')}`),
        5000, `${label} reached source`)
      await new Promise(resolve => setTimeout(resolve, 700))
      const retained = existsSync(path) && readFileSync(path).equals(packet)
      evidence.cases.push({ label, response_base64: bytes.toString('base64'), retained, messages: [...messages] })
      check(label, retained && messages.length === 0)
    }
    check('target_unchanged_during_wrong_responses', hash(readFileSync(checkpoint)) === evidence.before_checkpoint)
    // Release the actual target. Its generated response, sent by Velocity, must finish the original request.
    const expected = factory ? '虚拟工厂 factory-main' : '远程竞技结果 | '
    const acknowledged = waitForMessage(source, value => value.includes(expected), 'original request acknowledgement')
    if (!existsSync(path)) publish()
    await quota('release'); released = true
    evidence.final_message = await acknowledged
    await waitFor(() => !existsSync(path), 5000, 'matched response removes original request')
    check('valid_response_finishes_original', !existsSync(path))
    evidence.after = capture('after')
    check('queries_preserve_state', evidence.after.sha256 === evidence.before.sha256)
    // Console output and player feedback arrive on independent streams. Wait for the exact
    // authenticated response to reach the observer before taking the wire-evidence snapshot.
    const matchesOriginal = bytes => bytes.readInt32BE(4) === (factory ? 2 : 4)
      && bytes.includes(uuid(id)) && bytes.includes(Buffer.from(evidence.request_digest, 'hex'))
    await waitFor(() => [...result.servers.hub_a.output.matchAll(/SGPEER PACKET ([A-Za-z0-9+/=]+)\r?\n/g)]
      .some(match => matchesOriginal(Buffer.from(match[1], 'base64'))), 5000, 'bound response observer')
    for (const match of result.servers.hub_a.output.matchAll(/SGPEER PACKET ([A-Za-z0-9+/=]+)\r?\n/g)) {
      const bytes = Buffer.from(match[1], 'base64')
      if (bytes.includes(uuid(id))) evidence.wire_responses.push(match[1])
    }
    check('actual_bound_response_observed', evidence.wire_responses.some(value => {
      const bytes = Buffer.from(value, 'base64')
      return bytes.readInt32BE(4) === (factory ? 2 : 4) && bytes.includes(Buffer.from(evidence.request_digest, 'hex'))
    }))
  } finally {
    source.removeListener('messagestr', listener)
    if (!released) await quota('release')
  }
}

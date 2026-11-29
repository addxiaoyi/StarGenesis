/** Authenticated same-ID request conflicts and ACKs traversing the real proxy. */
import assert from 'node:assert/strict'
import { createHash, createHmac, randomUUID } from 'node:crypto'
import { copyFileSync, existsSync, mkdirSync, readFileSync, renameSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { offlinePlayerUuid } from './protocol_proxy_smoke_helpers.mjs'

const hash = bytes => createHash('sha256').update(bytes).digest('hex')
const int = n => { const b = Buffer.alloc(4); b.writeInt32BE(n); return b }
const long = n => { const b = Buffer.alloc(8); b.writeBigInt64BE(BigInt(n)); return b }
const uuid = id => Buffer.from(id.replaceAll('-', ''), 'hex')
const text = value => { const b = Buffer.from(value), n = Buffer.alloc(2); n.writeUInt16BE(b.length); return Buffer.concat([n, b]) }
const ackText = value => Buffer.concat([Buffer.from([Buffer.byteLength(value)]), Buffer.from(value)])
const signed = (body, secret) => Buffer.concat([body, createHmac('sha256', Buffer.from(secret, 'base64')).update(body).digest()])
const packetBody = p => Buffer.concat([int(0x53475250), int(1), text(p.source), text(p.target), uuid(p.id), uuid(p.sender),
  text(p.name), uuid(p.owner), text(p.protocol), text(p.payload), long(p.created), long(p.expires)])

export async function testProtocolRequestBinding({ options, result, children, source, target, relaySecret,
  serverADirectory, serverBDirectory, commandReply, waitFor, waitForMessage, inboxMessages, equipStarterProtocol }) {
  const owner = offlinePlayerUuid(target.username), sender = offlinePlayerUuid(source.username)
  const outbox = join(serverADirectory, 'plugins/StarGenesis/protocol-relay/outbox')
  const checkpoint = join(serverBDirectory, 'plugins/StarGenesis/player-state', owner, 'protocol-inbox.state')
  const snapshots = join(options.directory, 'protocol-request-binding-snapshots'); mkdirSync(snapshots)
  const now = Date.now(), original = { source: 'hub_a', target: 'hub_b', id: randomUUID(), sender, name: source.username,
    owner, protocol: 'genesis:protocol', payload: '8:sequence=2:95', created: now, expires: now + 120_000 }
  const packet = signed(packetBody(original), relaySecret), path = join(outbox, `${original.id}.bin`)
  const evidence = { original, packet_base64: packet.toString('base64'), packet_sha256: hash(packet),
    request_digest: hash(packetBody(original)), cases: [], snapshots: {}, acknowledgements: [] }
  result.protocol_request_binding = evidence
  const terminal = value => value.includes('跨服协议消息已写入目标收件箱') || value.includes('目标服务器拒绝了跨服协议消息')
  const check = (label, value) => { result.checks[`protocol_request_binding_${label}`] = Boolean(value) }
  const snapshot = label => {
    const file = `protocol-request-binding-snapshots/${label}.state`
    copyFileSync(checkpoint, join(options.directory, file))
    evidence.snapshots[label] = { file, sha256: hash(readFileSync(checkpoint)) }
  }
  const publish = bytes => {
    assert.ok(!existsSync(path)); writeFileSync(`${path}.fixture`, bytes, { flag: 'wx' }); renameSync(`${path}.fixture`, path)
  }
  const replay = async (label, p, expected) => {
    const bytes = signed(packetBody(p), relaySecret)
    const start = result.servers.hub_a.output.length
    // Feedback belongs to the packet's sender; a changed offline sender has no chat connection.
    const response = p.sender === sender ? waitForMessage(source, terminal, `${label} ACK`) : null
    publish(bytes); const reply = response ? await response : null
    let observed
    await waitFor(() => {
      for (const match of result.servers.hub_a.output.slice(start).matchAll(/SGPROTOCOL ACK ([A-Za-z0-9+/=]+)/g)) {
        const ack = Buffer.from(match[1], 'base64')
        if (ack.readInt32BE(4) !== 2) continue
        let offset = 8; offset += 1 + ack[offset]; offset += 1 + ack[offset]
        if (ack.subarray(offset, offset + 16).equals(uuid(p.id))
          && ack.subarray(offset + 16, offset + 48).toString('hex') === hash(packetBody(p))) {
          observed = { base64: match[1], accepted: ack[offset + 48] === 1 }
        }
      }
      return observed && !existsSync(path)
    }, 10_000, `${label} matching wire ACK and outbox removal`)
    evidence.cases.push({ label, packet_base64: bytes.toString('base64'), packet_sha256: hash(bytes),
      ack_base64: observed.base64, reply, feedback_expected: p.sender === sender, at_ms: Date.now() })
    check(label, observed.accepted === expected && (reply === null || reply.includes(expected
      ? '跨服协议消息已写入目标收件箱' : '目标服务器拒绝了跨服协议消息')))
  }
  const consoleCommand = async (server, command, text) => {
    const before = result.servers[server].output.length
    children.get(server).stdin.write(`${command}\n`)
    await waitFor(() => result.servers[server].output.slice(before).includes(text), 5000, command.split(' ')[0])
  }
  const quota = verb => consoleCommand('hub_b', `protocoltasks recipients ${verb} ${owner}`, `SGPROTOCOL recipients ${verb}`)
  const forwardAck = bytes => consoleCommand('hub_b', `protocoloutboxsend hub_a ${bytes.toString('base64')}`,
    'SGPROTOCOL outbox retransmit | scheduled true')
  await consoleCommand('hub_a', 'protocolackobserve', 'SGPROTOCOL observing acknowledgements')
  assert.equal((await inboxMessages(target)).length, 0)
  snapshot('before')
  await replay('first_delivery', original, true); snapshot('delivered')
  for (const [label, change] of [['payload', { payload: '8:sequence=2:96' }], ['sender', { sender: randomUUID() }],
    ['name', { name: 'ChangedName' }], ['created', { created: now + 1 }], ['expires', { expires: now + 119_999 }]]) {
    await replay(`conflict_${label}`, { ...original, ...change }, false)
    check(`conflict_${label}_unchanged`, hash(readFileSync(checkpoint)) === evidence.snapshots.delivered.sha256)
  }
  await commandReply(target, '/genesis protocol inbox clear', '协议收件箱已清空')
  await commandReply(target, '/genesis protocol reset', '协议芯片已重置')
  await consoleCommand('hub_b', `playerworker permission ${owner} false`, `SGPLAYERWORKER PERMISSION ${owner}=false`)
  snapshot('cleared')
  try {
    await replay('cleared_original', original, true)
    await replay('cleared_conflict', { ...original, payload: '8:sequence=2:96' }, false)
    snapshot('cleared-replayed')
    check('cleared_no_resurrection', hash(readFileSync(checkpoint)) === evidence.snapshots.cleared.sha256)
    // Isolate the source ACK path while real source retries are rejected by target admission.
    await quota('hold')
    try {
      const replies = [], listener = value => { if (terminal(String(value))) replies.push(String(value)) }
      source.on('messagestr', listener)
      try {
        for (const [label, version, digest, accepted] of [
          ['wrong-positive', 2, hash(packetBody({ ...original, payload: '8:sequence=2:96' })), true],
          ['wrong-negative', 2, hash(packetBody({ ...original, payload: '8:sequence=2:96' })), false],
          ['legacy-positive', 1, null, true], ['legacy-negative', 1, null, false]
        ]) {
          if (!existsSync(path)) publish(packet)
          replies.length = 0
          const body = Buffer.concat([int(0x53475241), int(version), ackText('hub_b'), ackText('hub_a'), uuid(original.id),
            ...(digest ? [Buffer.from(digest, 'hex')] : []), Buffer.from([accepted ? 1 : 0]), long(Date.now())])
          const bytes = signed(body, relaySecret)
          await forwardAck(bytes)
          await waitFor(() => result.servers.hub_a.output.includes(`SGPROTOCOL ACK ${bytes.toString('base64')}`), 5000, `${label} wire ACK`)
          await new Promise(resolve => setTimeout(resolve, 1500))
          const retained = existsSync(path) && readFileSync(path).equals(packet)
          evidence.acknowledgements.push({ label, packet_base64: bytes.toString('base64'), packet_sha256: hash(bytes),
            retained, replies: [...replies], at_ms: Date.now() })
          check(`ack_${label}`, retained && replies.length === 0)
        }
      } finally { source.removeListener('messagestr', listener) }
    } finally { await quota('release') }
    const response = waitForMessage(source, terminal, 'original packet after ACK conflict')
    if (!existsSync(path)) publish(packet)
    const reply = await response
    evidence.final_reply = reply; evidence.final_reply_at_ms = Date.now()
    check('valid_ack_finishes_original', reply.includes('跨服协议消息已写入目标收件箱') && !existsSync(path))
    snapshot('after-acks')
    check('ack_conflicts_preserve_inbox', evidence.snapshots['after-acks'].sha256 === evidence.snapshots.cleared.sha256)
  } finally {
    await consoleCommand('hub_b', `playerworker permission ${owner} true`, `SGPLAYERWORKER PERMISSION ${owner}=true`)
  }
  await equipStarterProtocol(target)
  const freshNow = Date.now(), legacy = { ...original, id: randomUUID(), created: freshNow, expires: freshNow + 120_000 }
  const legacyPacket = signed(packetBody(legacy), relaySecret), legacyPath = join(outbox, `${legacy.id}.bin`)
  const delivered = waitForMessage(source, terminal, 'legacy fixture initial delivery')
  writeFileSync(legacyPath, legacyPacket, { flag: 'wx' }); await delivered
  await commandReply(target, '/genesis protocol inbox clear', '协议收件箱已清空')
  snapshot('legacy-bound')
  const bound = readFileSync(checkpoint)
  const downgraded = toVersionTwo(bound)
  writeFileSync(`${checkpoint}.fixture`, downgraded, { flag: 'wx' }); renameSync(`${checkpoint}.fixture`, checkpoint)
  snapshot('legacy-unbound')
  const replies = [], listener = value => { if (terminal(String(value))) replies.push(String(value)) }
  source.on('messagestr', listener)
  try {
    writeFileSync(legacyPath, legacyPacket, { flag: 'wx' })
    await new Promise(resolve => setTimeout(resolve, 6500))
    evidence.legacy = { original: legacy, packet_base64: legacyPacket.toString('base64'), packet_sha256: hash(legacyPacket),
      retained: existsSync(legacyPath) && readFileSync(legacyPath).equals(legacyPacket), replies: [...replies], at_ms: Date.now() }
    check('legacy_withholds_ack', evidence.legacy.retained && replies.length === 0)
    snapshot('legacy-retried')
    check('legacy_preserves_unknown_history', hash(readFileSync(checkpoint)) === hash(downgraded))
  } finally { source.removeListener('messagestr', listener) }
  // Restore only the saved bound fixture, then let the unchanged source packet finish normally.
  const restored = waitForMessage(source, terminal, 'restored request binding ACK')
  writeFileSync(`${checkpoint}.fixture`, bound, { flag: 'wx' }); renameSync(`${checkpoint}.fixture`, checkpoint)
  if (!existsSync(legacyPath)) writeFileSync(legacyPath, legacyPacket, { flag: 'wx' })
  evidence.legacy.restored_reply = await restored
  snapshot('legacy-restored')
  check('restored_binding_confirms_without_redelivery', !existsSync(legacyPath)
    && evidence.legacy.restored_reply.includes('跨服协议消息已写入目标收件箱') && readFileSync(checkpoint).equals(bound))
}

function toVersionTwo(record) {
  const payload = record.subarray(0, -32)
  assert.equal(hash(payload), record.subarray(-32).toString('hex'))
  let offset = 24
  const skipUtf = () => { const n = payload.readUInt16BE(offset); offset += n + 2 }
  skipUtf(); assert.equal(payload.readInt32BE(offset), 1); offset += 4; skipUtf()
  const sizeOffset = offset, size = payload.readInt32BE(offset); offset += 4
  const inner = payload.subarray(offset, offset + size)
  assert.equal(offset + size, payload.length); assert.equal(inner.readInt32BE(0), 0x53475049)
  const version = inner.readInt32BE(4); assert.ok([2, 3].includes(version))
  assert.equal(inner.readInt32BE(24), 0)
  let cursor = 32; const count = inner.readInt32BE(28), receipts = []
  for (let i = 0; i < count; i++) {
    receipts.push(inner.subarray(cursor, cursor + 24)); cursor += 24
    if (version === 3) { const binding = inner[cursor++]; assert.ok([0, 1].includes(binding)); if (binding) cursor += 32 }
  }
  assert.equal(cursor, inner.length)
  const header = Buffer.from(inner.subarray(0, 32)); header.writeInt32BE(2, 4)
  const old = Buffer.concat([header, ...receipts]), body = Buffer.concat([payload.subarray(0, sizeOffset), int(old.length), old])
  return Buffer.concat([body, createHash('sha256').update(body).digest()])
}

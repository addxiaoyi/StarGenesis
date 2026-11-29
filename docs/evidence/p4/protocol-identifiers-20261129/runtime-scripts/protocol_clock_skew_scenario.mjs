/** Exercise a valid peer clock ahead of the receiver without changing the host clock. */
import assert from 'node:assert/strict'
import { createHash, createHmac, randomUUID } from 'node:crypto'
import { copyFileSync, existsSync, mkdirSync, readFileSync, renameSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { offlinePlayerUuid } from './protocol_proxy_smoke_helpers.mjs'

export async function testProtocolClockSkew({ options, result, source, target, relaySecret,
  serverADirectory, serverBDirectory, commandReply, waitForMessage, inboxMessages }) {
  const owner = offlinePlayerUuid(target.username), sender = offlinePlayerUuid(source.username)
  const outbox = join(serverADirectory, 'plugins/StarGenesis/protocol-relay/outbox')
  const checkpoint = join(serverBDirectory, 'plugins/StarGenesis/player-state', owner, 'protocol-inbox.state')
  const snapshots = join(options.directory, 'protocol-clock-skew-snapshots'); mkdirSync(snapshots)
  const hash = bytes => createHash('sha256').update(bytes).digest('hex')
  const observedAt = Date.now(), createdAt = observedAt + 20_000, expiresAt = createdAt + 120_000
  const id = randomUUID(), path = join(outbox, `${id}.bin`)
  const evidence = { owner, sender, message_id: id, injected_at_ms: observedAt,
    created_at_ms: createdAt, expires_at_ms: expiresAt, snapshots: {}, replies: [] }
  result.protocol_clock_skew = evidence
  const snapshot = label => {
    const file = `protocol-clock-skew-snapshots/${label}.state`
    copyFileSync(checkpoint, join(options.directory, file))
    evidence.snapshots[label] = { file, sha256: hash(readFileSync(checkpoint)) }
  }
  const check = (label, condition) => {
    result.checks[`protocol_clock_skew_${label}`] = Boolean(condition); assert.ok(condition, label)
  }
  const text = value => {
    const bytes = Buffer.from(value), length = Buffer.alloc(2); length.writeUInt16BE(bytes.length)
    return Buffer.concat([length, bytes])
  }
  const uuid = value => Buffer.from(value.replaceAll('-', ''), 'hex')
  const header = Buffer.alloc(8); header.writeUInt32BE(0x53475250); header.writeUInt32BE(1, 4)
  const times = Buffer.alloc(16); times.writeBigInt64BE(BigInt(createdAt)); times.writeBigInt64BE(BigInt(expiresAt), 8)
  const body = Buffer.concat([header, text('hub_a'), text('hub_b'), uuid(id), uuid(sender), text(source.username),
    uuid(owner), text('genesis:protocol'), text('8:sequence=2:88'), times])
  const packet = Buffer.concat([body, createHmac('sha256', Buffer.from(relaySecret, 'base64')).update(body).digest()])
  evidence.packet_base64 = packet.toString('base64'); evidence.packet_sha256 = hash(packet)
  const publish = () => {
    assert.ok(!existsSync(path)); writeFileSync(`${path}.fixture`, packet, { flag: 'wx' }); renameSync(`${path}.fixture`, path)
  }
  const listener = value => evidence.replies.push({ at_ms: Date.now(), text: String(value) })
  source.on('messagestr', listener)
  try {
    assert.equal((await inboxMessages(target)).length, 0)
    snapshot('before')
    const ack = waitForMessage(source, value => value.includes('跨服协议消息已写入目标收件箱')
      || value.includes('目标服务器拒绝了跨服协议消息'), 'clock-skew terminal ACK')
    publish(); await ack
    evidence.ack_observed_at_ms = Date.now()
    snapshot('after-ack')
    check('positive_ack_before_peer_creation_time', evidence.ack_observed_at_ms < createdAt
      && evidence.replies.some(row => row.text.includes('跨服协议消息已写入目标收件箱'))
      && !evidence.replies.some(row => row.text.includes('目标服务器拒绝了跨服协议消息')))
    const messages = await inboxMessages(target)
    check('stored_once_and_outbox_removed', messages.length === 1 && messages[0].includes('sequence=2:88') && !existsSync(path))
    await commandReply(target, '/genesis protocol inbox clear', '协议收件箱已清空')
    snapshot('cleared')
    const replay = waitForMessage(source, value => value.includes('跨服协议消息已写入目标收件箱'), 'clock-skew replay ACK')
    publish(); await replay
    evidence.replay_observed_at_ms = Date.now()
    snapshot('replayed')
    check('cleared_replay_keeps_receipt_and_original_expiry', (await inboxMessages(target)).length === 0
      && evidence.snapshots.cleared.sha256 === evidence.snapshots.replayed.sha256 && !existsSync(path)
      && evidence.replay_observed_at_ms < expiresAt)
  } finally { source.removeListener('messagestr', listener) }
}

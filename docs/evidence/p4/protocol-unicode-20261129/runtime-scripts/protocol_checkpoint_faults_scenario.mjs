/** Valid player-state envelopes with invalid inner checkpoints must not acknowledge a relay. */
import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { chmodSync, existsSync, mkdirSync, readFileSync, readdirSync, statSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { offlinePlayerUuid } from './protocol_proxy_smoke_helpers.mjs'

const sha = value => createHash('sha256').update(value).digest('hex')
const terminal = text => text.includes('跨服协议消息已写入目标收件箱') || text.includes('目标服务器拒绝了跨服协议消息')

function corruptCheckpoint(original, domain, fault) {
  const payload = Buffer.from(original.subarray(0, -32))
  assert.equal(sha(payload), original.subarray(-32).toString('hex'))
  assert.equal(payload.readUInt32BE(0), 0x53475053)
  assert.equal(payload.readUInt32BE(4), 1)
  let offset = 24
  const utf = () => { const length = payload.readUInt16BE(offset); offset += 2; const text = payload.subarray(offset, offset + length).toString(); offset += length; return text }
  assert.equal(utf(), domain)
  assert.equal(payload.readUInt32BE(offset), 1); offset += 4
  assert.equal(utf(), `${domain}-v1`)
  const length = payload.readUInt32BE(offset); offset += 4
  assert.equal(offset + length, payload.length)
  if (fault === 'version') payload.writeUInt32BE(999, offset + 4)
  else if (fault === 'owner') payload[offset + 8] ^= 0xff
  else throw new Error(`Unsupported checkpoint fault ${fault}`)
  return Buffer.concat([payload, createHash('sha256').update(payload).digest()])
}

export async function testProtocolCheckpointFaults({ options, result, source, target, serverADirectory,
  serverBDirectory, commandReply, waitFor, waitForMessage, inboxMessages }) {
  const owner = offlinePlayerUuid(target.username)
  const outbox = join(serverADirectory, 'plugins', 'StarGenesis', 'protocol-relay', 'outbox')
  const stateDirectory = join(serverBDirectory, 'plugins', 'StarGenesis', 'player-state', owner)
  const snapshots = join(options.directory, 'protocol-checkpoint-snapshots')
  mkdirSync(snapshots)
  result.protocol_checkpoint_faults = { owner, cases: [] }
  const snapshot = (name, value) => {
    const file = `${name}.state`; writeFileSync(join(snapshots, file), value)
    return { file: `protocol-checkpoint-snapshots/${file}`, sha256: sha(value) }
  }
  let index = 0
  for (const domain of ['protocol-chips', 'protocol-inbox']) {
    for (const fault of ['version', 'owner']) {
      const label = `${domain}-${fault}`, sequence = 80 + index++
      const path = join(stateDirectory, `${domain}.state`), original = readFileSync(path)
      const damaged = corruptCheckpoint(original, domain, fault), mode = statSync(path).mode & 0o777
      const row = { domain, fault, sequence, snapshots: { original: snapshot(`${label}-original`, original) } }
      result.protocol_checkpoint_faults.cases.push(row)
      const messages = [], listener = message => messages.push(String(message))
      source.on('messagestr', listener)
      let pendingPath, packet
      try {
        writeFileSync(path, damaged); chmodSync(path, 0)
        const start = result.servers.hub_b.output.length
        await commandReply(source, `/genesis protocol relay hub_b ${owner} ${sequence}`, '跨服协议消息已进入持久发件箱')
        // First deny the read, so the real signed packet is captured before testing inner decoding.
        await waitFor(() => result.servers.hub_b.output.slice(start).includes('Cross-server protocol inbox rejected a message:'),
          20_000, `${label} capture under read failure`)
        const files = readdirSync(outbox).filter(name => name.endsWith('.bin')); assert.equal(files.length, 1)
        pendingPath = join(outbox, files[0]); packet = readFileSync(pendingPath)
        row.request_id = files[0].slice(0, -4); row.packet_base64 = packet.toString('base64'); row.packet_sha256 = sha(packet)
        const readableStart = result.servers.hub_b.output.length
        chmodSync(path, mode)
        await waitFor(() => messages.some(terminal) || (result.servers.hub_b.output.slice(readableStart)
          .match(/Cross-server protocol inbox rejected a message:/g) ?? []).length >= 2,
        20_000, `${label} readable invalid checkpoint`)
        row.messages_during_fault = [...messages]
        row.readable_failure_log = result.servers.hub_b.output.slice(readableStart)
        row.snapshots.damaged = snapshot(`${label}-damaged`, readFileSync(path))
        result.checks[`${label}_retains_original_outbox`] = existsSync(pendingPath) && packet.equals(readFileSync(pendingPath))
        result.checks[`${label}_sends_no_terminal_ack`] = !messages.some(terminal)
        result.checks[`${label}_preserves_invalid_record`] = damaged.equals(readFileSync(path))
      } finally {
        chmodSync(path, mode)
        source.removeListener('messagestr', listener)
        writeFileSync(path, original)
      }
      const recovered = waitForMessage(source, text => text.includes('跨服协议消息已写入目标收件箱'), `${label} repair retry`)
      row.fixture_restored_lost_outbox = !existsSync(pendingPath)
      // Retain a complete failing baseline: explicitly record any fixture intervention after premature rejection.
      if (row.fixture_restored_lost_outbox) writeFileSync(pendingPath, packet)
      result.checks[`${label}_repair_needs_no_outbox_intervention`] = !row.fixture_restored_lost_outbox
      await recovered
      const messagesAfter = await inboxMessages(target)
      row.messages_after_repair = messagesAfter
      result.checks[`${label}_repair_delivers_once`] = messagesAfter.length === 1
        && messagesAfter[0].includes(`sequence=2:${sequence}`) && !existsSync(pendingPath)
      const inbox = join(stateDirectory, 'protocol-inbox.state')
      row.snapshots.delivered = snapshot(`${label}-delivered`, readFileSync(inbox))
      await commandReply(target, '/genesis protocol inbox clear', '协议收件箱已清空')
      const cleared = readFileSync(inbox)
      row.snapshots.cleared = snapshot(`${label}-cleared`, cleared)
      const replayed = waitForMessage(source, text => text.includes('跨服协议消息已写入目标收件箱'), `${label} cleared replay`)
      writeFileSync(pendingPath, packet); await replayed
      result.checks[`${label}_replay_preserves_receipt_and_empty_inbox`] = (await inboxMessages(target)).length === 0
        && cleared.equals(readFileSync(inbox)) && !existsSync(pendingPath)
    }
  }
}

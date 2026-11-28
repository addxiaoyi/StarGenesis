/** Signed peer delivery must wait for the serial personal-store transaction without blocking players. */
import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { copyFileSync, existsSync, mkdirSync, readFileSync, readdirSync, writeFileSync } from 'node:fs'
import { basename, join } from 'node:path'
import { offlinePlayerUuid } from './protocol_proxy_smoke_helpers.mjs'

export async function testProtocolPlayerRelayWorker({ options, result, source, target, children,
  serverADirectory, serverBDirectory, commandReply, waitFor, waitForMessage, inboxMessages }) {
  const owner = offlinePlayerUuid(target.username)
  const checkpoint = join(serverBDirectory, 'plugins/StarGenesis/player-state', owner, 'protocol-inbox.state')
  const outbox = join(serverADirectory, 'plugins/StarGenesis/protocol-relay/outbox')
  const snapshots = join(options.directory, 'protocol-player-relay-snapshots'); mkdirSync(snapshots)
  const hash = bytes => createHash('sha256').update(bytes).digest('hex')
  const evidence = { owner, cases: [] }; result.protocol_player_relay_worker = evidence
  const snapshot = name => {
    const file = `protocol-player-relay-snapshots/${name}.state`; copyFileSync(checkpoint, join(options.directory, file))
    return { file, sha256: hash(readFileSync(checkpoint)) }
  }
  const output = () => result.servers.hub_b.output
  const check = (name, condition) => { result.checks[`protocol_player_worker_${name}`] = Boolean(condition); assert.ok(condition, name) }
  for (const [stage, domain, sequence] of [['read', 'protocol-chips', 90], ['write', 'protocol-inbox', 91]]) {
    const label = `relay-${stage}`
    const row = { stage, domain, sequence, snapshots: { before: snapshot(`${label}-before`) } }; evidence.cases.push(row)
    children.get('hub_b').stdin.write(`playerworker arm ${label} 3000 ${stage} ${owner} ${domain}\n`)
    await waitFor(() => output().includes(`SGPLAYERWORKER ARMED ${label}`), 5000, `arm ${label}`)
    const replies = [], listener = text => replies.push(String(text)); source.on('messagestr', listener)
    let path, packet
    try {
      await commandReply(source, `/genesis protocol relay hub_b ${owner} ${sequence}`, '跨服协议消息已进入持久发件箱')
      await waitFor(() => output().includes(`SGPLAYERWORKER HELD ${label}`), 10000, label)
      const packets = readdirSync(outbox).filter(name => name.endsWith('.bin')); assert.equal(packets.length, 1)
      path = join(outbox, packets[0]); packet = readFileSync(path)
      Object.assign(row, { message_id: basename(path, '.bin'), packet_base64: packet.toString('base64'), packet_sha256: hash(packet) })
      check(`${stage}_no_ack_or_inbox_publication_before_commit`, hash(readFileSync(checkpoint)) === row.snapshots.before.sha256
        && !replies.some(text => text.includes('已写入目标收件箱') || text.includes('目标服务器拒绝')))
      await waitFor(() => output().includes(`SGPLAYERWORKER RELEASED ${label}`) && replies.some(text => text.includes('已写入目标收件箱')), 15000, `${label} commit and ACK`)
      check(`${stage}_storage_on_worker`, output().includes(`SGPLAYERWORKER HELD ${label} global=false thread=StarGenesis-protocol-player-storage`))
      for (const heartbeat of ['HEARTBEAT', 'ENTITY']) check(`${stage}_${heartbeat.toLowerCase()}_before_release`,
        output().includes(`SGPLAYERWORKER ${heartbeat} ${label}`) && output().indexOf(`SGPLAYERWORKER ${heartbeat} ${label}`) < output().indexOf(`SGPLAYERWORKER RELEASED ${label}`))
      const messages = await inboxMessages(target)
      check(`${stage}_commits_once_then_removes_original_outbox`, !existsSync(path) && messages.length === 1 && messages[0].includes(`sequence=2:${sequence}`))
      row.snapshots.committed = snapshot(`${label}-committed`)
    } finally { source.removeListener('messagestr', listener) }
    await commandReply(target, '/genesis protocol inbox clear', '协议收件箱已清空')
    row.snapshots.cleared = snapshot(`${label}-cleared`)
    const replay = waitForMessage(source, text => text.includes('已写入目标收件箱'), `${label} replay ACK`)
    writeFileSync(path, packet); await replay
    check(`${stage}_replay_retains_receipt_and_empty_inbox`, (await inboxMessages(target)).length === 0
      && hash(readFileSync(checkpoint)) === row.snapshots.cleared.sha256 && !existsSync(path))
  }
}

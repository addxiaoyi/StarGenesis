/** A persisted successful delivery remains successful after recipient eligibility changes. */
import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { copyFileSync, existsSync, mkdirSync, readFileSync, renameSync, writeFileSync } from 'node:fs'
import { basename, join } from 'node:path'
import { offlinePlayerUuid } from './protocol_proxy_smoke_helpers.mjs'

export async function testProtocolReceiptState({ options, result, children, source, target, pendingPath, pendingPacket,
  serverBDirectory, commandReply, waitFor, waitForMessage, inboxMessages, equipStarterProtocol }) {
  const owner = offlinePlayerUuid(target.username)
  const state = join(serverBDirectory, 'plugins/StarGenesis/player-state', owner)
  const inbox = join(state, 'protocol-inbox.state'), chips = join(state, 'protocol-chips.state')
  const snapshots = join(options.directory, 'protocol-receipt-state-snapshots'); mkdirSync(snapshots)
  const sha = bytes => createHash('sha256').update(bytes).digest('hex')
  const evidence = { owner, message_id: basename(pendingPath, '.bin'), packet_base64: pendingPacket.toString('base64'),
    packet_sha256: sha(pendingPacket), cases: [], snapshots: {} }
  result.protocol_receipt_state = evidence
  const snapshot = label => {
    const pair = {}
    for (const [domain, path] of [['inbox', inbox], ['chips', chips]]) {
      const file = `protocol-receipt-state-snapshots/${label}-${domain}.state`
      copyFileSync(path, join(options.directory, file)); pair[domain] = { file, sha256: sha(readFileSync(path)) }
    }
    evidence.snapshots[label] = pair
    return pair
  }
  const check = (label, passed) => { result.checks[`protocol_receipt_state_${label}`] = Boolean(passed) }
  const terminal = value => value.includes('跨服协议消息已写入目标收件箱') || value.includes('目标服务器拒绝了跨服协议消息')
  const replay = async label => {
    assert.ok(!existsSync(pendingPath))
    const answer = waitForMessage(source, terminal, `${label} replay ACK`)
    writeFileSync(`${pendingPath}.fixture`, pendingPacket, { flag: 'wx' }); renameSync(`${pendingPath}.fixture`, pendingPath)
    const reply = await answer; evidence.cases.push({ label, type: 'replay', reply, at_ms: Date.now() })
    check(`${label}_keeps_successful_result`, reply.includes('跨服协议消息已写入目标收件箱') && !existsSync(pendingPath))
  }
  const newMessage = async (label, sequence, accepted) => {
    const answer = waitForMessage(source, terminal, `${label} new message`)
    source.chat(`/genesis protocol relay hub_b ${owner} ${sequence}`)
    const reply = await answer; evidence.cases.push({ label, type: 'new', sequence, reply, at_ms: Date.now() })
    check(`${label}_new_message_${accepted ? 'accepted' : 'rejected'}`, reply.includes(accepted
      ? '跨服协议消息已写入目标收件箱' : '目标服务器拒绝了跨服协议消息'))
  }
  const permission = async allowed => {
    children.get('hub_b').stdin.write(`playerworker permission ${owner} ${allowed}\n`)
    await waitFor(() => result.servers.hub_b.output.includes(`SGPLAYERWORKER PERMISSION ${owner}=${allowed}`),
      5000, `protocol permission ${allowed}`)
  }
  assert.equal((await inboxMessages(target)).length, 0)
  const before = snapshot('before')
  await commandReply(target, '/genesis protocol reset', '协议芯片已重置')
  const reset = snapshot('reset')
  assert.equal(before.inbox.sha256, reset.inbox.sha256)
  assert.notEqual(before.chips.sha256, reset.chips.sha256)
  await replay('reset')
  await newMessage('reset', 92, false)
  const afterReset = snapshot('reset-replayed')
  check('reset_does_not_restore_message_or_chip', reset.inbox.sha256 === afterReset.inbox.sha256
    && reset.chips.sha256 === afterReset.chips.sha256 && (await inboxMessages(target)).length === 0)
  await equipStarterProtocol(target)
  const equipped = snapshot('equipped')
  await permission(false)
  try {
    await replay('permission-revoked')
    await newMessage('permission-revoked', 93, false)
    const denied = snapshot('permission-revoked-replayed')
    check('permission_replay_preserves_records', equipped.inbox.sha256 === denied.inbox.sha256
      && equipped.chips.sha256 === denied.chips.sha256)
  } finally { await permission(true) }
  await newMessage('restored', 94, true)
  const messages = await inboxMessages(target)
  check('restored_receives_only_new_message', messages.length === 1 && messages[0].includes('sequence=2:94'))
  snapshot('restored-delivered')
  await commandReply(target, '/genesis protocol inbox clear', '协议收件箱已清空')
  snapshot('restored-cleared')
}

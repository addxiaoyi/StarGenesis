import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { copyFileSync, existsSync, lstatSync, mkdirSync, readFileSync, readdirSync,
  renameSync, rmdirSync, symlinkSync, unlinkSync, writeFileSync } from 'node:fs'
import { basename, join } from 'node:path'
import { offlinePlayerUuid } from './protocol_proxy_smoke_helpers.mjs'

/** Uses the proxy harness's owned processes and a console-only production-carrier fixture. */
export async function testRelayOutboxPaths(context) {
  const { options, result, children, source, sourceClients, domain, checkpoint, command,
    queuedText, terminal, success, waitFor, waitForMessage, commandReply, verifyDelivery, clearDelivery } = context
  const data = join(options.directory, 'hub_a', 'plugins', 'StarGenesis')
  const relay = join(data, `${domain}-relay`), outbox = join(relay, 'outbox')
  const carrier = sourceClients.map(bot => offlinePlayerUuid(bot.username)).sort()[0]
  const hash = path => createHash('sha256').update(readFileSync(path)).digest('hex')
  const pause = ms => new Promise(resolvePromise => setTimeout(resolvePromise, ms))
  const check = (name, condition) => {
    result.checks[`${domain}_outbox_path_${name}`] = Boolean(condition)
    assert.ok(condition, `${domain}: ${name}`)
  }
  const logs = {
    protocol: ['Could not acknowledge cross-server protocol packet:', 'Could not read cross-server protocol outbox:'],
    factory: ['Could not process a factory relay response:', 'Could not read factory relay outbox:'],
    arena: ['Could not commit arena relay response:', 'Could not read arena relay outbox:']
  }[domain]
  const snapshots = join(options.directory, 'relay-path-snapshots')
  mkdirSync(snapshots, { recursive: true })
  const evidence = { domain, carrier, faults: [] }
  result.relay_outbox_paths = evidence
  function snapshot(label) {
    const name = `${domain}-${label}.checkpoint`
    copyFileSync(checkpoint, join(snapshots, name))
    return { file: `relay-path-snapshots/${name}`, sha256: hash(checkpoint) }
  }
  let held = false
  async function control(verb) {
    const start = result.servers.hub_a.output.length
    children.get('hub_a').stdin.write(`protocoltasks forwarding ${verb} ${carrier}\n`)
    await waitFor(() => result.servers.hub_a.output.slice(start).includes(`SGPROTOCOL forwarding ${verb} |`),
      5_000, `${domain} carrier ${verb}`)
    held = verb === 'hold'
  }
  const replies = [], listener = text => replies.push(text)
  source.on('messagestr', listener)
  try {
    const faults = [
      ['data-link', data, 'link'], ['data-dangling', data, 'dangling'],
      ['relay-link', relay, 'link'], ['relay-dangling', relay, 'dangling'],
      ['outbox-link', outbox, 'link'], ['outbox-dangling', outbox, 'dangling'],
      ['packet-link', null, 'link'], ['packet-dangling', null, 'dangling'],
      ['packet-directory', null, 'directory']
    ]
    for (const [index, [name, directory, replacement]] of faults.entries()) {
      await pause(1_200)
      await control('hold')
      const before = snapshot(`${name}-before`)
      await commandReply(source, command(index), queuedText)
      const files = readdirSync(outbox).filter(file => file.endsWith('.bin'))
      assert.equal(files.length, 1, 'One signed request retained by the carrier quota')
      const path = join(outbox, files[0]), packet = readFileSync(path)
      const blocked = directory ?? path, saved = `${blocked}.relay-path-saved`
      const missing = `${blocked}.relay-path-missing`
      const record = { name, replacement, message_id: basename(path, '.bin'), packet: packet.toString('base64'),
        packet_sha256: hash(path), snapshots: { before }, no_terminal_reply: false, started_at: new Date().toISOString() }
      evidence.faults.push(record)
      assert.ok(!existsSync(saved) && !existsSync(missing))
      renameSync(blocked, saved)
      try {
        if (replacement === 'directory') mkdirSync(blocked)
        else symlinkSync(basename(replacement === 'dangling' ? missing : saved), blocked)
        const start = result.servers.hub_a.output.length, replyStart = replies.length
        await control('release')
        children.get('hub_a').stdin.write(`protocoloutboxsend hub_b ${record.packet}\n`)
        await waitFor(() => result.servers.hub_a.output.slice(start)
          .includes('SGPROTOCOL outbox retransmit | scheduled true'), 5_000, `${domain} ${name} wire send`)
        await waitFor(() => logs.every(text => result.servers.hub_a.output.slice(start).includes(text)),
          8_000, `${domain} ${name} response and dispatch rejection`)
        if (verifyDelivery) await verifyDelivery(index)
        record.snapshots.blocked = snapshot(`${name}-blocked`)
        if (domain !== 'protocol') assert.equal(record.snapshots.blocked.sha256, before.sha256,
          'Read-only remote queries must preserve the target checkpoint')
        record.no_terminal_reply = replies.length === replyStart
        assert.ok(record.no_terminal_reply, 'Invalid storage must not produce success or timeout feedback')
        assert.ok(replacement === 'directory' ? lstatSync(blocked).isDirectory() : lstatSync(blocked).isSymbolicLink())
        assert.ok(!existsSync(missing), 'Dangling target was not created')
        record.response_read_rejected = true
        record.dispatch_read_rejected = true
        check(`${name}_rejects_response_and_dispatch`, true)
        await control('hold')
      } finally {
        if (replacement === 'directory') rmdirSync(blocked)
        else unlinkSync(blocked)
        renameSync(saved, blocked)
      }
      check(`${name}_retains_original_packet`, readFileSync(path).equals(packet))
      const repaired = waitForMessage(source, terminal, `${domain} ${name} repaired response`)
      await control('release')
      record.repaired_response = await repaired
      assert.ok(success(record.repaired_response), 'Repair produces a successful response')
      assert.ok(!existsSync(path), 'Acknowledged packet removed after repair')
      record.snapshots.repaired = snapshot(`${name}-repaired`)
      assert.equal(record.snapshots.repaired.sha256, record.snapshots.blocked.sha256,
        'Retry must not change the committed target state')
      if (clearDelivery) await clearDelivery(index)
      record.snapshots.before_replay = snapshot(`${name}-before-replay`)
      const replayed = waitForMessage(source, terminal, `${domain} ${name} replay response`)
      writeFileSync(path, packet)
      record.replayed_response = await replayed
      assert.ok(success(record.replayed_response), 'Replay produces a successful response')
      record.snapshots.replayed = snapshot(`${name}-replayed`)
      check(`${name}_repair_and_replay_preserve_target`, !existsSync(path)
        && record.snapshots.replayed.sha256 === record.snapshots.before_replay.sha256)
      record.finished_at = new Date().toISOString()
    }
  } finally {
    source.removeListener('messagestr', listener)
    if (held) await control('release')
  }
}

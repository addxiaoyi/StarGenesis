import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { createHash, createHmac, randomUUID } from 'node:crypto'
import { copyFileSync, existsSync, mkdirSync, readFileSync, readdirSync, renameSync, writeFileSync } from 'node:fs'
import { basename, delimiter, dirname, join, resolve } from 'node:path'
import { offlinePlayerUuid } from './protocol_proxy_smoke_helpers.mjs'
import { libraryJars } from './server_benchmark.mjs'

export function buildProtocolOutboxFixture({ java, pluginJar, runtime, directory }) {
  const sources = resolve('scripts/fixtures/protocol-outbox-worker'), classes = join(directory, 'outbox-fixture-classes')
  mkdirSync(classes)
  const compile = spawnSync(join(dirname(java), 'javac'), ['--release', '21', '-proc:none', '-cp',
    [pluginJar, ...libraryJars(join(runtime, 'libraries'))].join(delimiter), '-d', classes,
    join(sources, 'ProtocolOutboxFixture.java'), join(sources, 'ProtocolOutboxGate.java')], { encoding: 'utf8' })
  assert.equal(compile.status, 0, compile.stderr)
  mkdirSync(join(classes, 'gate'))
  renameSync(join(classes, 'dev/stargenesis/paper/ProtocolOutboxGate.class'), join(classes, 'gate/ProtocolOutboxGate.bin'))
  copyFileSync(join(sources, 'plugin.yml'), join(classes, 'plugin.yml'))
  const path = join(directory, 'SgProtocolOutboxFixture.jar')
  const archive = spawnSync(join(dirname(java), 'jar'), ['--create', '--file', path, '-C', classes, '.'], { encoding: 'utf8' })
  assert.equal(archive.status, 0, archive.stderr)
  const sha = path => createHash('sha256').update(readFileSync(path)).digest('hex')
  return { path, compile_pid: compile.pid, compile_exit: compile.status, archive_pid: archive.pid, archive_exit: archive.status,
    jar_sha256: sha(path), sources: Object.fromEntries(['ProtocolOutboxFixture.java', 'ProtocolOutboxGate.java', 'plugin.yml']
      .map(name => [name, sha(join(sources, name))])) }
}

export async function testProtocolOutboxWorker(context) {
  const { options, result, children, target, checkpoint, outbox, waitFor, inboxMessages, connectBot } = context
  let source = context.source
  const pause = ms => new Promise(resolvePromise => setTimeout(resolvePromise, ms))
  const hash = path => createHash('sha256').update(readFileSync(path)).digest('hex')
  const actor = offlinePlayerUuid(source.username), recipient = offlinePlayerUuid(target.username)
  const output = () => result.servers.hub_a.output
  const diagnostic = text => children.get('hub_a').stdin.write(`protocoloutbox ${text}\n`)
  const evidence = { actor, recipient, baseline: options.protocolOutboxBaseline, packets: [], observations: [], snapshots: {} }
  result.protocol_outbox_worker = evidence
  const snapshots = join(options.directory, 'protocol-outbox-snapshots'); mkdirSync(snapshots)
  const snapshot = label => {
    const file = `protocol-outbox-snapshots/${label}.state`
    copyFileSync(checkpoint, join(options.directory, file))
    evidence.snapshots[label] = { file, sha256: hash(checkpoint) }
    return hash(checkpoint)
  }
  const capture = (label, packet, id) => {
    evidence.packets.push({ label, message_id: id, packet_base64: packet.toString('base64'),
      packet_sha256: createHash('sha256').update(packet).digest('hex') })
  }
  const check = (name, condition, regression = false) => {
    result.checks[`protocol_outbox_worker_${name}`] = Boolean(condition)
    if (!options.protocolOutboxBaseline || !regression) assert.ok(condition, name)
  }
  const packets = () => readdirSync(outbox).filter(name => name.endsWith('.bin'))
  const temporary = label => {
    const files = readdirSync(outbox).filter(name => name.endsWith('.tmp'))
    assert.equal(files.length, 1)
    const packet = readFileSync(join(outbox, files[0])), id = files[0].slice(0, 36)
    capture(label, packet, id)
    return { packet, id }
  }
  async function arm(label, stage, delay = 3000) {
    diagnostic(`arm ${label} ${delay} ${stage}`)
    await waitFor(() => output().includes(`SGPROTOCOLOUTBOX ARMED ${label}`), 5000, `arm ${label}`)
  }
  async function held(label) {
    await waitFor(() => output().includes(`SGPROTOCOLOUTBOX HELD ${label}`), 5000, `hold ${label}`)
  }
  async function finished(label) {
    await waitFor(() => output().includes(`SGPROTOCOLOUTBOX RELEASED ${label}`)
      && output().includes(`SGPROTOCOLOUTBOX HEARTBEAT ${label}`), 10000, `release ${label}`)
    const worker = output().includes(`SGPROTOCOLOUTBOX HELD ${label} global=false thread=StarGenesis-protocol-outbox`)
    const heartbeat = output().indexOf(`SGPROTOCOLOUTBOX HEARTBEAT ${label}`) < output().indexOf(`SGPROTOCOLOUTBOX RELEASED ${label}`)
    evidence.observations.push({ label, storage_on_worker: worker, heartbeat_before_release: heartbeat })
    check(`${label}_storage_on_worker`, worker, true); check(`${label}_heartbeat_before_release`, heartbeat, true)
  }
  const success = text => text.includes('跨服协议消息已写入目标收件箱。')
  let messages = []
  const listener = text => messages.push(text)
  source.on('messagestr', listener)
  try {
    await pause(1200)
    const initial = snapshot('initial')
    await arm('save', 'move')
    source.chat(`/genesis protocol relay hub_b ${recipient} 90`)
    await held('save'); temporary('save')
    check('save_not_published_before_commit', packets().length === 0 && messages.length === 0 && hash(checkpoint) === initial)
    await finished('save')
    await waitFor(() => messages.some(success), 10000, 'saved protocol acknowledgement')
    check('save_and_ack_complete', packets().length === 0 && messages.some(text => text.includes('已进入持久发件箱')))
    snapshot('after-save')

    await arm('scan', 'directory'); diagnostic('scan'); await held('scan'); await finished('scan')
    check('scan_preserves_recipient', hash(checkpoint) === evidence.snapshots['after-save'].sha256)

    messages = []; await arm('ack', 'remove')
    source.chat(`/genesis protocol relay hub_b ${recipient} 91`)
    await held('ack'); assert.equal(packets().length, 1)
    const originalPath = join(outbox, packets()[0]), originalPacket = readFileSync(originalPath)
    capture('ack', originalPacket, basename(originalPath, '.bin'))
    check('ack_feedback_waits_for_durable_delete', !messages.some(success) && existsSync(originalPath))
    const delivered = snapshot('before-ack')
    await finished('ack'); await waitFor(() => messages.some(success), 10000, 'durable protocol ack')
    check('ack_removes_original_packet', !existsSync(originalPath)); snapshot('after-ack')
    messages = []; writeFileSync(originalPath, originalPacket)
    await waitFor(() => messages.some(success), 10000, 'cached protocol ack')
    check('replay_preserves_recipient_and_receipt', hash(checkpoint) === delivered && !existsSync(originalPath))
    snapshot('after-replay')

    // Seed an authenticated but already expired copy in the owned source directory. No clock is changed.
    const config = readFileSync(join(dirname(outbox), '..', 'config.yml'), 'utf8')
    const key = Buffer.from(config.match(/^    hub_b:\s*['"]?([^\s'"]+)/m)[1], 'base64')
    const body = Buffer.from(originalPacket.subarray(0, -32)), expiredId = randomUUID()
    let offset = 8
    for (let i = 0; i < 2; i++) offset += 2 + body.readUInt16BE(offset)
    Buffer.from(expiredId.replaceAll('-', ''), 'hex').copy(body, offset)
    const expiredAt = Date.now() - 1000
    body.writeBigInt64BE(BigInt(expiredAt - 120000), body.length - 16); body.writeBigInt64BE(BigInt(expiredAt), body.length - 8)
    const expiredPacket = Buffer.concat([body, createHmac('sha256', key).update(body).digest()])
    const expiredPath = join(outbox, `${expiredId}.bin`); capture('expired', expiredPacket, expiredId)
    messages = []; await arm('cleanup', 'remove'); writeFileSync(expiredPath, expiredPacket)
    await held('cleanup'); check('expired_packet_retained_until_delete', existsSync(expiredPath))
    await finished('cleanup'); await waitFor(() => !existsSync(expiredPath), 5000, 'expired cleanup')
    check('expired_cleanup_does_not_deliver_or_ack', hash(checkpoint) === delivered && messages.length === 0)
    snapshot('after-cleanup')

    if (!options.protocolOutboxBaseline) {
      messages = []; await arm('expiry', 'move', 31500)
      diagnostic(`pair expiry ${actor} ${recipient} 92`); await held('expiry'); temporary('expiry')
      await waitFor(() => output().includes('SGPROTOCOLOUTBOX HEARTBEAT expiry'), 5000, 'queue expiry heartbeat')
      check('long_save_keeps_global_free', !output().includes('SGPROTOCOLOUTBOX RELEASED expiry'))
      await waitFor(() => output().includes('SGPROTOCOLOUTBOX REPLY expiry-second'), 40000, 'queued source submission expires')
      check('queued_save_expires_without_file', output().includes(
        'SGPROTOCOLOUTBOX REPLY expiry-second global=true | 跨服请求排队已超过 30 秒，未创建发件箱记录'))
      await waitFor(() => messages.some(success), 10000, 'active message saved and acknowledged')
      const inbox = await inboxMessages(target)
      check('only_started_message_delivered', inbox.some(text => text.includes('sequence=2:92'))
        && inbox.every(text => !text.includes('sequence=2:93')) && packets().length === 0)
      snapshot('after-expiry')

      await pause(1200); await arm('shutdown', 'move')
      diagnostic(`pair shutdown ${actor} ${recipient} 94`); await held('shutdown')
      const committing = temporary('shutdown'), beforeShutdown = snapshot('before-shutdown')
      const stopped = await context.stopSource()
      check('shutdown_waits_for_save', stopped.indexOf('StarGenesis stopped cleanly') > stopped.indexOf('SGPROTOCOLOUTBOX RELEASED shutdown')
        && result.protocol_source_restarts[0].exit_code === 0)
      check('shutdown_cancels_queued_save', packets().length === 1)
      const remaining = join(outbox, packets()[0]), saved = readFileSync(remaining)
      check('shutdown_keeps_original_packet', basename(remaining, '.bin') === committing.id && saved.equals(committing.packet))
      check('shutdown_suppresses_dispatch_and_late_reply', !stopped.includes('SGPROTOCOLOUTBOX REPLY shutdown') && hash(checkpoint) === beforeShutdown)
      await context.startSource()
      check('restart_preserves_packet_and_deadline', existsSync(remaining) && readFileSync(remaining).equals(saved))
      source.removeListener('messagestr', listener); source = await connectBot(source.username, 'localhost')
      messages = []; source.on('messagestr', listener)
      await waitFor(() => messages.some(success) && !existsSync(remaining), 12000, 'restarted source acknowledgement')
      const recovered = await inboxMessages(target)
      check('restart_delivers_only_committed_message', recovered.filter(text => text.includes('sequence=2:94')).length === 1
        && recovered.every(text => !text.includes('sequence=2:95')))
      snapshot('after-restart')
    }
    check('no_worker_or_fixture_errors', !/SGPROTOCOLOUTBOX ERROR|Protocol outbox worker failed/.test(output()))
    check('no_pending_source_files', packets().length === 0)
  } finally { source.removeListener('messagestr', listener) }
}

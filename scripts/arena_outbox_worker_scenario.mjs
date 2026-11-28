import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { createHash, createHmac, randomUUID } from 'node:crypto'
import { copyFileSync, existsSync, mkdirSync, readFileSync, readdirSync, renameSync, writeFileSync } from 'node:fs'
import { basename, delimiter, dirname, join, resolve } from 'node:path'
import { offlinePlayerUuid } from './protocol_proxy_smoke_helpers.mjs'
import { libraryJars } from './server_benchmark.mjs'

export function buildArenaOutboxFixture({ java, pluginJar, runtime, directory }) {
  const sources = resolve('scripts/fixtures/arena-outbox-worker'), classes = join(directory, 'outbox-fixture-classes')
  mkdirSync(classes)
  const compile = spawnSync(join(dirname(java), 'javac'), ['--release', '21', '-proc:none', '-cp',
    [pluginJar, ...libraryJars(join(runtime, 'libraries'))].join(delimiter), '-d', classes,
    join(sources, 'ArenaOutboxFixture.java'), join(sources, 'ArenaOutboxGate.java')], { encoding: 'utf8' })
  assert.equal(compile.status, 0, compile.stderr)
  mkdirSync(join(classes, 'gate'))
  renameSync(join(classes, 'dev/stargenesis/paper/ArenaOutboxGate.class'), join(classes, 'gate/ArenaOutboxGate.bin'))
  copyFileSync(join(sources, 'plugin.yml'), join(classes, 'plugin.yml'))
  const path = join(directory, 'SgArenaOutboxFixture.jar')
  const archive = spawnSync(join(dirname(java), 'jar'), ['--create', '--file', path, '-C', classes, '.'], { encoding: 'utf8' })
  assert.equal(archive.status, 0, archive.stderr)
  const sha = path => createHash('sha256').update(readFileSync(path)).digest('hex')
  return { path, compile_pid: compile.pid, compile_exit: compile.status, archive_pid: archive.pid, archive_exit: archive.status,
    jar_sha256: sha(path), sources: Object.fromEntries(['ArenaOutboxFixture.java', 'ArenaOutboxGate.java', 'plugin.yml']
      .map(name => [name, sha(join(sources, name))])) }
}

export async function testArenaOutboxWorker(context) {
  const { options, result, children, target, waitFor, commandReply, connectBot, stopProcess, launchProcess, waitForChildText } = context
  let source = context.source
  const pause = ms => new Promise(resolvePromise => setTimeout(resolvePromise, ms))
  const sourceData = join(options.directory, 'hub_a/plugins/StarGenesis')
  const outbox = join(sourceData, 'arena-relay/outbox')
  const targetData = join(options.directory, 'hub_b/plugins/StarGenesis')
  const created = await commandReply(target, '/genesis arena play genesis:arena_ruleset 1.1.0', '竞技房间已创建')
  const room = created.match(/竞技房间已创建 ([0-9a-f-]{36})/)[1]
  const checkpoint = join(targetData, 'arena-matches', `${room}.match`)
  const actor = offlinePlayerUuid(source.username)
  const hash = file => createHash('sha256').update(readFileSync(file)).digest('hex')
  const output = () => result.servers.hub_a.output
  const diagnostic = (text, backend = 'hub_a') => children.get(backend).stdin.write(`arenaoutbox ${text}\n`)
  const evidence = { actor, room_id: room, baseline: options.arenaOutboxBaseline, packets: [], observations: [], snapshots: {} }
  result.arena_outbox_worker = evidence
  const snapshots = join(options.directory, 'arena-outbox-snapshots'); mkdirSync(snapshots)
  const snapshot = label => {
    const file = `arena-outbox-snapshots/${label}.match`
    copyFileSync(checkpoint, join(options.directory, file))
    evidence.snapshots[label] = { file, sha256: hash(checkpoint) }
    return hash(checkpoint)
  }
  const capture = (label, packet, id) => {
    evidence.packets.push({ label, request_id: id, packet_base64: packet.toString('base64'),
      packet_sha256: createHash('sha256').update(packet).digest('hex') })
  }
  const check = (name, condition, regression = false) => {
    result.checks[`arena_outbox_worker_${name}`] = Boolean(condition)
    if (!options.arenaOutboxBaseline || !regression) assert.ok(condition, name)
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
    await waitFor(() => output().includes(`SGARENAOUTBOX ARMED ${label}`), 5000, `arm ${label}`)
  }
  async function held(label) {
    await waitFor(() => output().includes(`SGARENAOUTBOX HELD ${label}`), 5000, `hold ${label}`)
  }
  async function finished(label) {
    await waitFor(() => output().includes(`SGARENAOUTBOX RELEASED ${label}`)
      && output().includes(`SGARENAOUTBOX HEARTBEAT ${label}`), 10000, `release ${label}`)
    const worker = output().includes(`SGARENAOUTBOX HELD ${label} global=false thread=StarGenesis-arena-outbox`)
    const heartbeat = output().indexOf(`SGARENAOUTBOX HEARTBEAT ${label}`) < output().indexOf(`SGARENAOUTBOX RELEASED ${label}`)
    evidence.observations.push({ label, storage_on_worker: worker, heartbeat_before_release: heartbeat })
    check(`${label}_storage_on_worker`, worker, true); check(`${label}_heartbeat_before_release`, heartbeat, true)
  }
  const success = text => text.startsWith('远程竞技结果 | ') && text.includes(room)
  let messages = []
  const listener = text => messages.push(text)
  source.on('messagestr', listener)
  try {
    await pause(1200); const initial = snapshot('initial')
    await arm('save', 'move'); source.chat('/genesis arena remote hub_b rooms')
    await held('save'); temporary('save')
    check('save_not_published_before_commit', packets().length === 0 && messages.length === 0 && hash(checkpoint) === initial)
    await finished('save'); await waitFor(() => messages.some(success), 10000, 'saved arena acknowledgement')
    check('save_and_response_complete', packets().length === 0 && messages.some(text => text.includes('已持久排队')))
    snapshot('after-save')
    await arm('scan', 'directory'); diagnostic('scan'); await held('scan'); await finished('scan')
    check('scan_preserves_room', hash(checkpoint) === initial)

    messages = []; await arm('ack', 'remove'); source.chat('/genesis arena remote hub_b rooms')
    await held('ack'); assert.equal(packets().length, 1)
    const originalPath = join(outbox, packets()[0]), originalPacket = readFileSync(originalPath)
    capture('ack', originalPacket, basename(originalPath, '.bin'))
    check('response_waits_for_durable_delete', !messages.some(success) && existsSync(originalPath))
    await finished('ack'); await waitFor(() => messages.some(success), 10000, 'durable arena response')
    check('ack_removes_original_packet', !existsSync(originalPath)); snapshot('after-ack')
    messages = []; writeFileSync(originalPath, originalPacket)
    await waitFor(() => messages.some(success), 10000, 'arena query retry')
    check('replay_preserves_room', hash(checkpoint) === initial && !existsSync(originalPath)); snapshot('after-replay')

    const config = readFileSync(join(sourceData, 'config.yml'), 'utf8')
    const key = Buffer.from(config.match(/^    hub_b:\s*['"]?([^\s'"]+)/m)[1], 'base64')
    const body = Buffer.from(originalPacket.subarray(0, -32)), expiredId = randomUUID()
    let offset = 9
    const version = body.readUInt32BE(4)
    assert.ok([1, 2, 3].includes(version))
    for (let i = 0; i < (version === 1 ? 2 : 3); i++) offset += 2 + body.readUInt16BE(offset)
    Buffer.from(expiredId.replaceAll('-', ''), 'hex').copy(body, offset)
    const expiredAt = Date.now() - 1000
    body.writeBigInt64BE(BigInt(expiredAt - 30000), offset + 32); body.writeBigInt64BE(BigInt(expiredAt), offset + 40)
    const expiredPacket = Buffer.concat([body, createHmac('sha256', key).update(body).digest()])
    const expiredPath = join(outbox, `${expiredId}.bin`); capture('expired', expiredPacket, expiredId)
    messages = []; await arm('cleanup', 'remove'); writeFileSync(expiredPath, expiredPacket)
    await held('cleanup'); check('expired_packet_retained_until_delete', existsSync(expiredPath))
    await finished('cleanup'); await waitFor(() => !existsSync(expiredPath), 5000, 'expired cleanup')
    await waitFor(() => messages.some(text => text.includes('远程竞技请求超时，结果未知')), 5000, 'expiry feedback')
    check('expired_cleanup_does_not_execute', hash(checkpoint) === initial && !messages.some(success)); snapshot('after-cleanup')

    if (!options.arenaOutboxBaseline) {
      await arm('offline', 'directory', 5000); diagnostic('scan'); await held('offline')
      writeFileSync(originalPath, originalPacket)
      const targetStart = result.servers.hub_b.output.length
      diagnostic(`receive offline ${originalPacket.toString('base64')}`, 'hub_b')
      await waitFor(() => result.servers.hub_b.output.slice(targetStart).includes('SGARENAOUTBOX RECEIVED offline'), 5000, 'target query response')
      await pause(300)
      const quitStart = output().length, name = source.username
      source.quit('arena source offline response test')
      await waitFor(() => output().slice(quitStart).includes(`${name} left the game`), 5000, 'source quit')
      await finished('offline')
      check('disconnect_retains_original_packet', existsSync(originalPath) && readFileSync(originalPath).equals(originalPacket))
      source.removeListener('messagestr', listener); source = await connectBot(name, 'localhost')
      messages = []; source.on('messagestr', listener)
      await waitFor(() => messages.some(success) && !existsSync(originalPath), 10000, 'reconnected source result')
      check('reconnect_completes_original_request', hash(checkpoint) === initial); snapshot('after-reconnect')

      await pause(1200); messages = []; await arm('expiry', 'move', 31500)
      diagnostic(`pair expiry ${actor}`); await held('expiry'); temporary('expiry')
      await waitFor(() => output().includes('SGARENAOUTBOX HEARTBEAT expiry'), 5000, 'queue expiry heartbeat')
      check('long_save_keeps_global_free', !output().includes('SGARENAOUTBOX RELEASED expiry'))
      await waitFor(() => output().includes('SGARENAOUTBOX REPLY expiry-second'), 40000, 'queued source submission expires')
      check('queued_save_expires_without_file', output().includes(
        'SGARENAOUTBOX REPLY expiry-second global=true | 跨服请求排队已超过 30 秒，未创建发件箱记录'))
      await waitFor(() => messages.some(text => text.includes('远程竞技请求超时，结果未知')) && packets().length === 0,
        10000, 'active expired packet is cleaned')
      check('slow_save_keeps_original_deadline', !messages.some(success) && hash(checkpoint) === initial); snapshot('after-expiry')

      await arm('shutdown', 'move'); diagnostic(`pair shutdown ${actor}`); await held('shutdown')
      const committing = temporary('shutdown'), beforeShutdown = snapshot('before-shutdown')
      const stoppedRecord = result.servers.hub_a
      await stopProcess('hub_a', ['stop'])
      result.arena_source_restarts = [{ pid: stoppedRecord.pid, exit_code: children.get('hub_a').exitCode,
        signal: children.get('hub_a').signalCode, log_file: basename(stoppedRecord.logPath), log_sha256: hash(stoppedRecord.logPath) }]
      const stopped = stoppedRecord.output
      check('shutdown_waits_for_save', stopped.indexOf('StarGenesis stopped cleanly') > stopped.indexOf('SGARENAOUTBOX RELEASED shutdown')
        && result.arena_source_restarts[0].exit_code === 0)
      check('shutdown_cancels_queued_save', packets().length === 1)
      const remaining = join(outbox, packets()[0]), saved = readFileSync(remaining)
      check('shutdown_keeps_original_packet', basename(remaining, '.bin') === committing.id && saved.equals(committing.packet))
      check('shutdown_suppresses_dispatch_and_late_reply', !stopped.includes('SGARENAOUTBOX REPLY shutdown') && hash(checkpoint) === beforeShutdown)
      launchProcess('hub_a', options.serverJar, join(options.directory, 'hub_a'), '512M')
      await waitForChildText('StarGenesis ready', 'hub_a')
      check('restart_preserves_packet_and_deadline', existsSync(remaining) && readFileSync(remaining).equals(saved))
      source.removeListener('messagestr', listener); source = await connectBot(source.username, 'localhost')
      messages = []; source.on('messagestr', listener)
      await waitFor(() => messages.some(success) && !existsSync(remaining), 12000, 'restarted source response')
      check('restart_completes_saved_request', hash(checkpoint) === initial); snapshot('after-restart')
    }
    check('no_worker_or_fixture_errors', !/SGARENAOUTBOX ERROR|Arena outbox worker failed/.test(output()))
    check('no_pending_source_files', packets().length === 0)
    await commandReply(target, `/genesis arena stop ${room}`, '竞技房间已停止并删除')
    check('owner_can_stop_after_retries', !existsSync(checkpoint))
    return { source, target }
  } finally { source.removeListener('messagestr', listener) }
}


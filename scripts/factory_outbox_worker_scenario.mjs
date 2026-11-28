import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { copyFileSync, existsSync, mkdirSync, readFileSync, readdirSync, renameSync, writeFileSync } from 'node:fs'
import { delimiter, dirname, join, resolve } from 'node:path'
import { offlinePlayerUuid } from './protocol_proxy_smoke_helpers.mjs'
import { libraryJars } from './server_benchmark.mjs'

export function buildFactoryOutboxFixture({ java, pluginJar, runtime, directory }) {
  const sources = resolve('scripts/fixtures/factory-outbox-worker'), classes = join(directory, 'outbox-fixture-classes')
  mkdirSync(classes)
  const compile = spawnSync(join(dirname(java), 'javac'), ['--release', '21', '-proc:none', '-cp',
    [pluginJar, ...libraryJars(join(runtime, 'libraries'))].join(delimiter), '-d', classes,
    join(sources, 'FactoryOutboxFixture.java'), join(sources, 'FactoryOutboxGate.java')], { encoding: 'utf8' })
  assert.equal(compile.status, 0, compile.stderr)
  mkdirSync(join(classes, 'gate'))
  renameSync(join(classes, 'dev/stargenesis/paper/FactoryOutboxGate.class'), join(classes, 'gate/FactoryOutboxGate.bin'))
  copyFileSync(join(sources, 'plugin.yml'), join(classes, 'plugin.yml'))
  const path = join(directory, 'SgFactoryOutboxFixture.jar')
  const archive = spawnSync(join(dirname(java), 'jar'), ['--create', '--file', path, '-C', classes, '.'], { encoding: 'utf8' })
  assert.equal(archive.status, 0, archive.stderr)
  const sha = path => createHash('sha256').update(readFileSync(path)).digest('hex')
  return { path, compile_pid: compile.pid, compile_exit: compile.status, archive_pid: archive.pid, archive_exit: archive.status,
    jar_sha256: sha(path), sources: Object.fromEntries(['FactoryOutboxFixture.java', 'FactoryOutboxGate.java', 'plugin.yml']
      .map(name => [name, sha(join(sources, name))])) }
}

export async function testFactoryOutboxWorker(context) {
  const { options, result, children, collection, checkpoint, outbox, waitFor, connectBot } = context
  let source = context.source
  const pause = ms => new Promise(resolvePromise => setTimeout(resolvePromise, ms))
  const hash = path => createHash('sha256').update(readFileSync(path)).digest('hex')
  const receipt = join(dirname(checkpoint), 'factory-relay', 'inbox-v1.checkpoint')
  const before = { checkpoint: hash(checkpoint), receipt: hash(receipt) }
  const actor = offlinePlayerUuid(source.username), observations = []
  const output = () => result.servers.hub_a.output
  const diagnostic = (text, backend = 'hub_a') => children.get(backend).stdin.write(`factoryoutbox ${text}\n`)
  const check = (name, condition, regression = false) => {
    result.checks[`factory_outbox_worker_${name}`] = Boolean(condition)
    if (!options.factoryOutboxBaseline || !regression) assert.ok(condition, name)
  }
  const packets = () => readdirSync(outbox).filter(name => name.endsWith('.bin'))
  async function arm(label, stage, delay = 3000) {
    diagnostic(`arm ${label} ${delay} ${stage}`)
    await waitFor(() => output().includes(`SGFACTORYOUTBOX ARMED ${label}`), 5000, `arm ${label}`)
  }
  async function held(label) {
    await waitFor(() => output().includes(`SGFACTORYOUTBOX HELD ${label}`), 5000, `hold ${label}`)
  }
  async function finished(label) {
    await waitFor(() => output().includes(`SGFACTORYOUTBOX RELEASED ${label}`)
      && output().includes(`SGFACTORYOUTBOX HEARTBEAT ${label}`), 10000, `release ${label}`)
    const global = output().includes(`SGFACTORYOUTBOX HELD ${label} global=false thread=StarGenesis-factory-outbox`)
    const heartbeat = output().indexOf(`SGFACTORYOUTBOX HEARTBEAT ${label}`)
      < output().indexOf(`SGFACTORYOUTBOX RELEASED ${label}`)
    observations.push({ label, storage_on_worker: global, heartbeat_before_release: heartbeat })
    check(`${label}_storage_on_worker`, global, true)
    check(`${label}_heartbeat_before_release`, heartbeat, true)
  }
  let messages = []
  const listener = text => messages.push(text)
  source.on('messagestr', listener)
  try {
    await pause(1200)
    await arm('save', 'move')
    source.chat('/genesis factory remote hub_b status')
    await held('save')
    check('no_publish_before_save_commit', packets().length === 0 && messages.length === 0)
    await finished('save')
    await waitFor(() => messages.some(text => text.includes('虚拟工厂 factory-main')), 10000, 'slow saved query response')
    check('save_reply_and_ack_complete', messages.some(text => text.includes('已持久排队')) && packets().length === 0)

    await arm('scan', 'directory')
    diagnostic('scan')
    await held('scan')
    await finished('scan')
    check('scan_preserves_target', hash(checkpoint) === before.checkpoint)

    messages = []
    await arm('ack', 'remove')
    writeFileSync(collection.path, collection.packet)
    await held('ack')
    check('no_success_before_ack_commit', existsSync(collection.path)
      && readFileSync(collection.path).equals(collection.packet) && messages.length === 0)
    await finished('ack')
    await waitFor(() => messages.some(text => text.includes('已领取 2 个组件')), 10000, 'durable ack feedback')
    check('ack_removes_original_packet', !existsSync(collection.path))

    if (!options.factoryOutboxBaseline) {
      // Same production submission admission and a real 30-second queue deadline.
      messages = []
      await arm('expiry', 'move', 31500)
      diagnostic(`pair expiry ${actor}`)
      await held('expiry')
      await waitFor(() => output().includes('SGFACTORYOUTBOX HEARTBEAT expiry'), 5000, 'expiry heartbeat')
      check('long_save_keeps_global_free', !output().includes('SGFACTORYOUTBOX RELEASED expiry'))
      await waitFor(() => output().includes('SGFACTORYOUTBOX REPLY expiry-second'), 40000, 'source queue expiry')
      check('active_save_commits_after_deadline', /SGFACTORYOUTBOX REPLY expiry-first global=true \| .*已持久排队/.test(output()))
      check('queued_save_expires_before_creation', output().includes(
        'SGFACTORYOUTBOX REPLY expiry-second global=true | 跨服请求排队已超过 30 秒，未创建发件箱记录'))
      await waitFor(() => messages.some(text => text.includes('虚拟工厂 factory-main')) && packets().length === 0,
        10000, 'expiry admitted request acknowledgement')

      messages = []
      await arm('offline', 'directory', 5000)
      diagnostic('scan')
      await held('offline')
      writeFileSync(collection.path, collection.packet)
      // Authentic response generated by the production target and sent through Velocity while
      // the source file worker waits. Disconnect before its queued read/deletion can run.
      const targetStart = result.servers.hub_b.output.length
      diagnostic(`receive offline ${collection.packet.toString('base64')}`, 'hub_b')
      await waitFor(() => result.servers.hub_b.output.slice(targetStart).includes('SGFACTORYOUTBOX RECEIVED offline'),
        5000, 'target signed cached response')
      await pause(300)
      const quitStart = output().length, name = source.username
      source.quit('source outbox offline acknowledgement test')
      await waitFor(() => output().slice(quitStart).includes(`${name} left the game`), 5000, 'source quit')
      await finished('offline')
      await pause(1200)
      check('disconnect_retains_original_packet', existsSync(collection.path) && readFileSync(collection.path).equals(collection.packet))
      source.removeListener('messagestr', listener)
      source = await connectBot(name, 'localhost')
      messages = []; source.on('messagestr', listener)
      await waitFor(() => messages.some(text => text.includes('已领取 2 个组件')) && !existsSync(collection.path),
        12000, 'reconnected cached acknowledgement')
      check('reconnect_completes_original_request', true)

      await pause(1200)
      await arm('shutdown', 'move')
      diagnostic(`pair shutdown ${actor}`)
      await held('shutdown')
      const stopped = await context.stopSource()
      check('shutdown_waits_for_active_save', stopped.indexOf('StarGenesis stopped cleanly')
        > stopped.indexOf('SGFACTORYOUTBOX RELEASED shutdown') && result.factory_source_restarts[0].exit_code === 0)
      check('shutdown_suppresses_late_replies', !stopped.includes('SGFACTORYOUTBOX REPLY shutdown'))
      check('shutdown_cancels_queued_save', packets().length === 1)
      const remaining = join(outbox, packets()[0]), saved = readFileSync(remaining)
      result.factory_outbox_shutdown_packet = { packet_base64: saved.toString('base64'), sha256: hash(remaining) }
      await context.startSource()
      check('restart_preserves_pending_packet', existsSync(remaining) && readFileSync(remaining).equals(saved))
      source.removeListener('messagestr', listener)
      source = await connectBot(name, 'localhost')
      messages = []; source.on('messagestr', listener)
      await waitFor(() => messages.some(text => text.includes('虚拟工厂 factory-main')) && !existsSync(remaining),
        12000, 'restart replays committed source request')
      check('restart_completes_saved_request', true)
    }
    check('cached_retries_preserve_ledger', hash(checkpoint) === before.checkpoint)
    check('source_has_no_factory_ledger', !existsSync(join(dirname(outbox), '..', 'factory-v1.checkpoint')))
    check('no_fixture_errors', !/SGFACTORYOUTBOX ERROR|Factory outbox worker failed/.test(output()))
    result.factory_outbox_worker = { actor, request_id: collection.path.split('/').at(-1).slice(0, -4),
      packet_base64: collection.packet.toString('base64'), packet_sha256: createHash('sha256').update(collection.packet).digest('hex'),
      before, after: { checkpoint: hash(checkpoint), receipt: hash(receipt) }, observations,
      baseline: options.factoryOutboxBaseline, queue_delay_ms: options.factoryOutboxBaseline ? null : 31500 }
  } finally { source.removeListener('messagestr', listener) }
}

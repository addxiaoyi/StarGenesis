import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { createHash, randomBytes } from 'node:crypto'
import { appendFileSync, existsSync, mkdirSync, readFileSync, readdirSync, watch, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { createInterface } from 'node:readline'
import { offlinePlayerUuid } from './protocol_proxy_smoke_helpers.mjs'

/** Starts only owned, authenticated local etcd members and exposes bounded fault controls. */
export async function startArenaTestCluster(options) {
  process.env.SG_ARENA_TEST_TLS_PASSWORD ??= randomBytes(32).toString('base64url')
  const directory = `${options.directory}-etcd`
  const child = spawn('python3', ['scripts/arena_cluster_faults.py', '--serve', '--tls', '--etcd', options.etcd,
    '--directory', directory], { stdio: ['pipe', 'pipe', 'pipe'] })
  const pending = [], lines = []
  let ended = false, stderr = ''
  child.stderr.on('data', chunk => { stderr += chunk; appendFileSync(`${directory}-stderr.log`, chunk) })
  createInterface({ input: child.stdout }).on('line', line => {
    const value = JSON.parse(line)
    const waiter = pending.shift()
    if (waiter) waiter.resolve(value); else lines.push(value)
  })
  child.on('exit', () => {
    ended = true
    for (const waiter of pending.splice(0)) waiter.reject(new Error(`Owned etcd harness exited: ${stderr.slice(-2000)}`))
  })
  function read() {
    if (lines.length) return Promise.resolve(lines.shift())
    if (ended) return Promise.reject(new Error('Owned etcd harness has exited'))
    return new Promise((resolvePromise, reject) => {
      const timer = setTimeout(() => reject(new Error('etcd fault-control response timeout')), 40_000)
      pending.push({ resolve(value) { clearTimeout(timer); resolvePromise(value) }, reject(error) { clearTimeout(timer); reject(error) } })
    })
  }
  const terminate = async () => {
    if (ended) return
    const exit = new Promise(resolvePromise => child.once('exit', resolvePromise))
    child.stdin.end()
    const timer = setTimeout(() => child.kill('SIGTERM'), 12_000)
    try { await exit } finally { clearTimeout(timer) }
  }
  let metadata
  try { metadata = await read() }
  catch (failure) { await terminate(); throw failure }
  assert.ok(metadata.cluster_id && metadata.tls_directory && metadata.endpoints.hub_a && metadata.endpoints.hub_b)
  async function control(command) {
    const response = read()
    child.stdin.write(JSON.stringify(command) + '\n')
    const value = await response
    assert.equal(value.error, undefined, value.error)
    return value
  }
  return {
    metadata, control,
    config(server) {
      return `arena-cluster:\n  enabled: true\n  network-id: runtime_test\n  etcd-cluster-id: '${metadata.cluster_id}'\n`
        + `  endpoints: ['${metadata.endpoints[server]}']\n  members: [hub_a, hub_b]\n  allow-insecure-loopback: false\n`
        + `  tls:\n    key-store: '${metadata.tls_directory}/${server}.p12'\n    trust-store: '${metadata.tls_directory}/trust.p12'\n`
        + '    password-env: SG_ARENA_TEST_TLS_PASSWORD\n'
    },
    async close() {
      const exit = new Promise(resolvePromise => {
        if (ended) resolvePromise(); else child.once('exit', resolvePromise)
      })
      try {
        const response = await control({ action: 'close' })
        await exit
        return { ...response, process_exit_code: child.exitCode, metadata }
      } finally { await terminate() }
    }
  }
}

export async function testArenaCluster(context) {
  const { options, result, children, cluster, connectBot, commandReply, waitFor, waitForMessage,
    waitForChildText, launchProcess, stopProcess, crashOwnedTarget } = context
  let { source, target } = context
  const data = server => join(options.directory, server, 'plugins', 'StarGenesis')
  const sourceOutbox = join(data('hub_a'), 'arena-relay', 'outbox')
  const check = (name, value = true) => { result.checks[name] = Boolean(value); assert.ok(value, name) }
  const pause = ms => new Promise(resolvePromise => setTimeout(resolvePromise, ms))
  const next = new Map()
  async function command(bot, text, expected, timeout = 25_000) {
    const delay = (next.get(bot.username) ?? 0) - Date.now()
    if (delay > 0) await pause(delay)
    next.set(bot.username, Date.now() + 1_150)
    const response = waitForMessage(bot, message => message.includes(expected), text, timeout)
    bot.chat('/genesis arena ' + text)
    return response
  }
  async function remote(bot, text, expected) { return command(bot, 'remote auto ' + text, expected, 35_000) }
  async function owner(server) {
    await waitFor(() => result.servers[server].output.includes(`Arena cluster takeover | server=${server}`),
      35_000, `${server} automatic takeover`)
    // Route discovery is independently polled by the other backend.
    await pause(1_200)
  }
  async function bytes(key) {
    const value = (await cluster.control({ action: 'get', key })).value
    return value === null ? null : Buffer.from(value, 'base64')
  }
  function capture(name, value) {
    assert.ok(Buffer.isBuffer(value) && value.length > 0)
    const directory = join(options.directory, 'cluster-checkpoints')
    mkdirSync(directory, { recursive: true })
    const file = `cluster-checkpoints/${name}.bin`
    writeFileSync(join(options.directory, file), value)
    result.cluster_checkpoints ??= {}
    result.cluster_checkpoints[name] = {
      file, bytes: value.length, sha256: createHash('sha256').update(value).digest('hex')
    }
    return value
  }
  const limitedActor = offlinePlayerUuid(target.username)
  const gatewayOutbox = join(data('hub_b'), 'arena-relay', 'outbox')
  async function quota(verb) {
    const start = result.servers.hub_a.output.length
    const marker = `SGINPUT QUOTA ${limitedActor} | ${verb === 'status' ? 'pending' : verb.toUpperCase()}`
    children.get('hub_a').stdin.write(`arenainputquota ${verb} ${limitedActor}\n`)
    await waitFor(() => result.servers.hub_a.output.slice(start).includes(marker), 5_000, marker)
    const message = result.servers.hub_a.output.slice(start).split('\n').find(line => line.includes(marker))
    if (verb !== 'status') return message
    const values = message.match(/pending (\d+) \| seen (-?\d+)/)
    assert.ok(values, message)
    return { pending: Number(values[1]), seen: values[2] }
  }
  async function observeRetries(path, packet, key, frozen, observations) {
    for (let attempt = 0; attempt < 3; attempt++) {
      observations.push(await observeRetry(() => quota('status'), observations.at(-1), 4, path, packet, key, frozen))
    }
  }
  async function observeRetry(readStatus, previous, pending, path, packet, key, frozen) {
    // Dispatch uses a 20-tick poll plus a 1,000 ms minimum interval. A slightly early
    // poll may skip a tick window; wait for an observed retry within a bounded deadline.
    const started = performance.now(), timeout = 6_000
    let polls = 0
    while (performance.now() - started < timeout) {
      await pause(200)
      const current = await readStatus()
      assert.equal(current.pending, pending, 'Only the fixture permits remain held')
      assert.ok(readFileSync(path).equals(packet), 'Retry preserves the original signed packet')
      assert.ok((await bytes(key)).equals(frozen), 'Denied retry leaves the committed room unchanged')
      polls++
      if (BigInt(current.seen) > BigInt(previous.seen))
        return { ...current, polls, elapsed_millis: Math.round(performance.now() - started) }
    }
    assert.fail('No new relay retry observed within six seconds')
  }
  async function limitedJoin(room, key) {
    await quota('hold')
    const observations = [await quota('status')]
    const frozen = await bytes(key)
    let held = true
    try {
      const queued = await remote(target, `join ${room} 1 red:2`, '跨服竞技请求已持久排队')
      const requestId = queued.match(/requestId=([0-9a-f-]{36})/)[1]
      const path = join(gatewayOutbox, requestId + '.bin'), packet = readFileSync(path)
      await observeRetries(path, packet, key, frozen, observations)
      check('admission_authenticated_retries_reach_same_actor_quota')
      check('admission_retries_preserve_signed_packet_and_checkpoint')
      await command(source, `match ${room}`, '你的座位 red:1')
      check('admission_another_player_can_query_while_peer_is_limited')
      const joined = waitForMessage(target, value => value.includes('远程竞技结果 | 已加入竞技房间'),
        'held request succeeds after release', 10_000)
      await quota('release'); held = false
      await joined
      check('admission_success_removes_original_outbox', !existsSync(path))
      const status = await remote(target, `match ${room}`, '你的座位 red:2')
      check('admission_released_request_commits_once', /revision 2\b/.test(status))
      const committed = await bytes(key)
      const replay = waitForMessage(target, value => value.includes('Room revision is 2;'), 'successful admission replay', 10_000)
      writeFileSync(path, packet)
      await replay
      check('admission_success_replay_is_revision_fenced', !existsSync(path) && (await bytes(key)).equals(committed))
      result.admission_join = { request_id: requestId, packet_sha256: createHash('sha256').update(packet).digest('hex'),
        original_packet: packet.toString('base64'), observations, committed_revision: 2 }
    } finally { if (held) await quota('release') }
  }
  async function limitedExpiry(room, key) {
    await quota('hold')
    const observations = [await quota('status')], frozen = await bytes(key)
    let held = true
    try {
      const expired = waitForMessage(target, value => value.includes('远程竞技请求超时，结果未知'),
        'limited request retains original expiry', 38_000)
      const started = Date.now()
      const queued = await remote(target, `leave ${room} 4`, '跨服竞技请求已持久排队')
      const requestId = queued.match(/requestId=([0-9a-f-]{36})/)[1]
      const path = join(gatewayOutbox, requestId + '.bin'), packet = readFileSync(path)
      await observeRetries(path, packet, key, frozen, observations)
      check('admission_expiring_request_retries_without_mutation')
      await expired
      const elapsed = Date.now() - started
      check('admission_denial_does_not_extend_request_lifetime', elapsed >= 29_000 && elapsed <= 36_000
        && !existsSync(path) && (await bytes(key)).equals(frozen))
      await quota('release'); held = false
      const replay = waitForMessage(target, value => value.includes('远程竞技请求超时，结果未知'),
        'expired admission replay', 10_000)
      writeFileSync(path, packet)
      await replay
      check('admission_expired_replay_cannot_mutate_room', !existsSync(path) && (await bytes(key)).equals(frozen))
      result.admission_expiry = { request_id: requestId, packet_sha256: createHash('sha256').update(packet).digest('hex'),
        original_packet: packet.toString('base64'), observations, elapsed_millis: elapsed }
    } finally { if (held) await quota('release') }
  }
  async function ingressControl(verb, arguments_ = '') {
    const start = result.servers.hub_a.output.length
    const marker = `SGINGRESS ${verb === 'hold' || verb === 'release' ? verb.toUpperCase() : verb}`
    children.get('hub_a').stdin.write(`relayingress ${verb} ${arguments_}\n`)
    await waitFor(() => result.servers.hub_a.output.slice(start).includes(marker), 5_000, marker)
    const message = result.servers.hub_a.output.slice(start).split('\n').find(line => line.includes(marker))
    if (verb !== 'status') return message
    const values = message.match(/pending (\d+) \| seen (-?\d+)/)
    assert.ok(values, message)
    return { pending: Number(values[1]), seen: values[2] }
  }
  async function ingressChecks(room, key, other) {
    const frozen = await bytes(key)
    const start = result.servers.hub_a.output.length
    const flood = await ingressControl('flood', `${offlinePlayerUuid(source.username)} ${offlinePlayerUuid(other.username)}`)
    check('ingress_two_thousand_invalid_frames_bound_first_carrier', flood.includes('firstPending 16 | totalPending 17'))
    await waitFor(() => result.servers.hub_a.output.slice(start).includes('SGINGRESS drained | pending 0'), 5_000, 'ingress drain')
    check('ingress_other_carrier_admitted_and_all_permits_released')
    const warnings = result.servers.hub_a.output.slice(start).split('\n')
      .filter(line => line.includes('relay rejection warnings limited to one per 10 seconds'))
    check('ingress_rejection_warnings_bounded', warnings.length >= 1 && warnings.length <= 1)
    check('ingress_invalid_hmac_flood_cannot_mutate_checkpoint', (await bytes(key)).equals(frozen))
    await pause(1_200)
    await ingressControl('hold')
    let held = true
    try {
      const observations = [await ingressControl('status')]
      const queued = await remote(target, `match ${room}`, '跨服竞技请求已持久排队')
      const requestId = queued.match(/requestId=([0-9a-f-]{36})/)[1]
      const path = join(gatewayOutbox, requestId + '.bin'), packet = readFileSync(path)
      for (let i = 0; i < 3; i++) {
        observations.push(await observeRetry(() => ingressControl('status'), observations.at(-1),
          observations[0].pending, path, packet, key, frozen))
      }
      check('ingress_real_signed_retries_keep_original_outbox_and_room')
      await command(source, `match ${room}`, '你的座位 red:1')
      check('ingress_transport_pressure_preserves_local_query')
      const replied = waitForMessage(target, value => value.includes('远程竞技结果 | 你的座位 未入座'),
        'wire retry recovers after ingress capacity release', 10_000)
      await ingressControl('release'); held = false
      await replied
      check('ingress_release_allows_original_request_and_removes_outbox', !existsSync(path) && (await bytes(key)).equals(frozen))
      result.ingress_retry = { request_id: requestId, original_packet: packet.toString('base64'),
        packet_sha256: createHash('sha256').update(packet).digest('hex'), observations,
        flood_frames: 2000, first_carrier_pending: 16, total_pending_with_other_carrier: 17, rejection_warnings: warnings.length }
    } finally { if (held) await ingressControl('release') }
  }
  await owner('hub_a')
  check('authenticated_cluster_bootstraps_one_owner')
  const blue = await connectBot('SgClusterBlue', 'localhost')
  const peer = await connectBot('SgClusterPeer', 'localhost')
  const watcher = await connectBot('SgClusterWatch', 'localhost')
  const created = await command(source, 'play genesis:arena_ruleset 1.1.0', '竞技房间已创建')
  const room = created.match(/竞技房间已创建 ([0-9a-f-]{36})/)[1]
  const key = '/stargenesis/arena/runtime_test/rooms/' + room
  result.arena_room_id = room
  await remote(target, 'rooms', room)
  await command(source, `join ${room} red:1`, '已加入竞技房间')
  if (options.relayIngress) await ingressChecks(room, key, watcher)
  if (options.arenaAdmission) await limitedJoin(room, key)
  else await remote(target, `join ${room} 1 red:2`, '已加入竞技房间')
  await command(blue, `join ${room} blue:1`, '已加入竞技房间')
  await command(peer, `join ${room} blue:2`, '已加入竞技房间')
  check('cluster_players_join_from_both_backends')
  if (options.arenaAdmission) await limitedExpiry(room, key)
  await command(source, `ready ${room}`, '竞技对局开始')
  await remote(target, `act ${room} 0 east`, '已提交本回合动作 1/4')
  const pending = capture('pending', await bytes(key))
  await command(watcher, `act ${room} 0 wait`, 'Spectators cannot submit match actions')
  check('spectator_cannot_change_replicated_state', (await bytes(key)).equals(pending))
  await cluster.control({ action: 'partition', server: 'hub_a' })
  const beforePause = result.servers.hub_a.output.length
  await command(source, `act ${room} 0 wait`, '竞技房间仍在恢复')
  check('disconnected_owner_pauses_player_commands', (await bytes(key)).equals(pending))
  await owner('hub_b')
  check('automatic_takeover_preserves_pending_action_and_checkpoint_bytes', capture('successor', await bytes(key)).equals(pending))
  await command(target, `match ${room}`, '你的待提交动作 east')
  await cluster.control({ action: 'heal', server: 'hub_a' })
  await pause(1_500)
  await command(source, `act ${room} 0 wait`, '竞技房间当前由 hub_b')
  check('former_owner_cannot_resume_writes', (await bytes(key)).equals(pending)
    && result.servers.hub_a.output.slice(beforePause).includes('Arena cluster paused'))
  await remote(source, `act ${room} 0 wait`, '已提交本回合动作 2/4')
  await remote(blue, `act ${room} 0 wait`, '已提交本回合动作 3/4')
  await remote(peer, `act ${room} 0 wait`, 'tick 1/')
  capture('completed-round', await bytes(key))
  check('successor_finishes_the_original_round')

  // A committed but unacknowledged command remains in the source outbox. Its retry becomes local
  // when that same source server acquires the next lease; the signed request itself stays immutable.
  await cluster.control({ action: 'drop-room-response', server: 'hub_b' })
  const replies = []
  const recordReply = value => replies.push(String(value))
  source.on('messagestr', recordReply)
  let savedPacket, pendingPath
  const fileWatcher = watch(sourceOutbox, (_event, name) => {
    if (!name?.endsWith('.bin')) return
    try { savedPacket = readFileSync(join(sourceOutbox, name)); pendingPath = join(sourceOutbox, name) } catch { }
  })
  try {
    const queued = await command(source, `remote auto act ${room} 1 wait`, '跨服竞技请求已持久排队')
    pendingPath ??= join(sourceOutbox, queued.match(/requestId=([0-9a-f-]{36})/)[1] + '.bin')
    if (existsSync(pendingPath)) savedPacket = readFileSync(pendingPath)
    await waitFor(() => result.servers.hub_b.output.includes('Arena cluster paused'), 10_000, 'lost commit response fences owner')
    await cluster.control({ action: 'partition', server: 'hub_b' })
    check('uncertain_response_retains_durable_request', existsSync(pendingPath) && savedPacket?.length > 0)
    result.uncertain_request = {
      original_packet: savedPacket.toString('base64'),
      packet_sha256: createHash('sha256').update(savedPacket).digest('hex')
    }
    const committed = capture('ambiguous-commit', await bytes(key))
    await waitFor(() => replies.some(message => message.startsWith('远程竞技结果 | ') && message.includes('已提交本回合动作 1/4')),
      32_000, 'pending request follows automatic takeover')
    check('queued_request_reroutes_after_takeover_without_duplicate_action', !existsSync(pendingPath)
      && capture('rerouted-retry', await bytes(key)).equals(committed))
    // Replay on the newly elected server exercises local outbox dispatch after its identity was already persisted.
    writeFileSync(pendingPath, savedPacket)
    await waitFor(() => !existsSync(pendingPath), 8_000, 'same immutable request replay')
    check('replayed_request_cannot_advance_twice', capture('duplicate-replay', await bytes(key)).equals(committed))
    await cluster.control({ action: 'heal', server: 'hub_b' })
  } finally { fileWatcher.close(); source.off('messagestr', recordReply) }

  // Force an actual process crash of the current owner hub_b after handing authority back to it.
  const ownerKey = '/stargenesis/arena/runtime_test/owner'
  let current = (await bytes(ownerKey)).toString('utf8').split('\n')[0]
  if (current === 'hub_a') {
    await cluster.control({ action: 'partition', server: 'hub_a' })
    await waitFor(() => result.servers.hub_a.output.includes('Arena cluster paused'), 10_000, 'owner pauses')
    const deadline = Date.now() + 35_000
    do {
      await pause(300)
      const value = await bytes(ownerKey)
      current = value?.toString('utf8').split('\n')[0]
      assert.ok(Date.now() < deadline, 'hub_b acquires owner lease')
    } while (current !== 'hub_b')
    await cluster.control({ action: 'heal', server: 'hub_a' })
    await pause(1_500)
  }
  const beforeCrash = capture('before-crash', await bytes(key))
  await crashOwnedTarget()
  const deadline = Date.now() + 35_000
  while (true) {
    const value = await bytes(ownerKey)
    if (value?.toString('utf8').startsWith('hub_a\n')) break
    assert.ok(Date.now() < deadline, 'crash takeover deadline')
    await pause(250)
  }
  check('owned_jvm_crash_triggers_automatic_takeover', capture('after-crash', await bytes(key)).equals(beforeCrash))
  launchProcess('hub_b', options.serverJar, join(options.directory, 'hub_b'), '512M')
  await waitForChildText('Done (', 'hub_b')
  target = await connectBot('SgRelayTarget', '127.0.0.1')
  await remote(target, `match ${room}`, '你的座位 red:2')
  check('restarted_old_owner_queries_the_successor')

  await command(source, `stop ${room}`, '竞技房间已停止并删除')
  check('room_deletion_is_quorum_committed', await bytes(key) === null)
  await cluster.control({ action: 'lose-quorum' })
  await command(source, 'play genesis:arena_ruleset 1.1.0', '竞技房间仍在恢复')
  await command(target, 'rooms', '竞技房间仍在恢复')
  check('majority_loss_stops_both_backend_commands')
  await cluster.control({ action: 'restore-quorum' })
  // Recovery must elect afresh or wait for the abandoned lease to expire.
  await pause(23_000)
  await remote(target, 'rooms', '当前没有竞技房间')
  check('quorum_recovery_does_not_resurrect_deleted_rooms')
  check('cluster_does_not_write_local_room_checkpoints', ['hub_a', 'hub_b'].every(server => {
    const directory = join(data(server), 'arena-matches')
    return !existsSync(directory) || readdirSync(directory).filter(name => name.endsWith('.match')).length === 0
  }))
  check('real_settlement_remains_disabled', ['hub_a', 'hub_b'].every(server =>
    /allow-real-settlement:\s*false/.test(readFileSync(join(data(server), 'config.yml'), 'utf8'))))
  result.cluster = cluster.metadata
}

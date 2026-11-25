import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { randomBytes } from 'node:crypto'
import { appendFileSync, existsSync, readFileSync, readdirSync, watch, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { createInterface } from 'node:readline'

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
  await remote(target, `join ${room} 1 red:2`, '已加入竞技房间')
  await command(blue, `join ${room} blue:1`, '已加入竞技房间')
  await command(peer, `join ${room} blue:2`, '已加入竞技房间')
  check('cluster_players_join_from_both_backends')
  await command(source, `ready ${room}`, '竞技对局开始')
  await remote(target, `act ${room} 0 east`, '已提交本回合动作 1/4')
  const pending = await bytes(key)
  await command(watcher, `act ${room} 0 wait`, 'Spectators cannot submit match actions')
  check('spectator_cannot_change_replicated_state', (await bytes(key)).equals(pending))
  await cluster.control({ action: 'partition', server: 'hub_a' })
  const beforePause = result.servers.hub_a.output.length
  await command(source, `act ${room} 0 wait`, '竞技房间仍在恢复')
  check('disconnected_owner_pauses_player_commands', (await bytes(key)).equals(pending))
  await owner('hub_b')
  check('automatic_takeover_preserves_pending_action_and_checkpoint_bytes', (await bytes(key)).equals(pending))
  await command(target, `match ${room}`, '你的待提交动作 east')
  await cluster.control({ action: 'heal', server: 'hub_a' })
  await pause(1_500)
  await command(source, `act ${room} 0 wait`, '竞技房间当前由 hub_b')
  check('former_owner_cannot_resume_writes', (await bytes(key)).equals(pending)
    && result.servers.hub_a.output.slice(beforePause).includes('Arena cluster paused'))
  await remote(source, `act ${room} 0 wait`, '已提交本回合动作 2/4')
  await remote(blue, `act ${room} 0 wait`, '已提交本回合动作 3/4')
  await remote(peer, `act ${room} 0 wait`, 'tick 1/')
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
    const committed = await bytes(key)
    await waitFor(() => replies.some(message => message.startsWith('远程竞技结果 | ') && message.includes('已提交本回合动作 1/4')),
      32_000, 'pending request follows automatic takeover')
    check('queued_request_reroutes_after_takeover_without_duplicate_action', !existsSync(pendingPath)
      && (await bytes(key)).equals(committed))
    // Replay on the newly elected server exercises local outbox dispatch after its identity was already persisted.
    writeFileSync(pendingPath, savedPacket)
    await waitFor(() => !existsSync(pendingPath), 8_000, 'same immutable request replay')
    check('replayed_request_cannot_advance_twice', (await bytes(key)).equals(committed))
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
  const beforeCrash = await bytes(key)
  await crashOwnedTarget()
  const deadline = Date.now() + 35_000
  while (true) {
    const value = await bytes(ownerKey)
    if (value?.toString('utf8').startsWith('hub_a\n')) break
    assert.ok(Date.now() < deadline, 'crash takeover deadline')
    await pause(250)
  }
  check('owned_jvm_crash_triggers_automatic_takeover', (await bytes(key)).equals(beforeCrash))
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

import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { chmodSync, existsSync, mkdirSync, readFileSync, readdirSync, statSync, watch, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { testRelayOutboxPaths } from './relay_outbox_path_scenario.mjs'
import { testPeerResponseBinding } from './peer_response_binding_scenario.mjs'

/** Called by the existing proxy harness so lifecycle cleanup and process ownership stay centralized. */
export async function testArenaRelay(context) {
  const { options, result, children, connectBot, commandReply, waitFor, waitForMessage,
    waitForChildText, launchProcess, stopProcess, crashOwnedTarget, recordTargetExit } = context
  let { source, target } = context
  const memberOne = await connectBot('SgArenaBlue', 'localhost')
  const memberTwo = await connectBot('SgArenaPeer', 'localhost')
  const spectator = await connectBot('SgArenaWatch', 'localhost')
  const data = join(options.directory, 'hub_b', 'plugins', 'StarGenesis')
  const matches = join(data, 'arena-matches')
  const outbox = join(options.directory, 'hub_a', 'plugins', 'StarGenesis', 'arena-relay', 'outbox')
  const hash = path => createHash('sha256').update(readFileSync(path)).digest('hex')
  const check = (name, condition = true) => { result.checks[name] = Boolean(condition); assert.ok(condition, name) }
  const pause = ms => new Promise(resolvePromise => setTimeout(resolvePromise, ms))
  const nextCommand = new Map()
  async function pace(bot) {
    const remaining = (nextCommand.get(bot.username) ?? 0) - Date.now()
    if (remaining > 0) await pause(remaining)
    nextCommand.set(bot.username, Date.now() + 1_150)
  }
  async function local(bot, command, expected) {
    await pace(bot)
    try { return await commandReply(bot, `/genesis arena ${command}`, expected) }
    finally { nextCommand.set(bot.username, Date.now() + 1_150) }
  }
  async function enqueue(bot, command) {
    await pace(bot)
    mkdirSync(outbox, { recursive: true })
    const captured = new Map()
    const watcher = watch(outbox, (_event, name) => {
      if (!name?.endsWith('.bin')) return
      try { captured.set(name, readFileSync(join(outbox, name))) }
      catch (error) { if (error.code !== 'ENOENT') throw error }
    })
    try {
      const queued = waitForMessage(bot, message => message.includes('跨服竞技请求已持久排队'), command)
        .then(message => {
          const id = message.match(/requestId=([0-9a-f-]{36})/)[1]
          const path = join(outbox, `${id}.bin`)
          return { path, packet: existsSync(path) ? readFileSync(path) : captured.get(`${id}.bin`) }
        })
      bot.chat(`/genesis arena remote hub_b ${command}`)
      return await queued
    } finally { watcher.close() }
  }
  async function remote(bot, command, expected) {
    const response = waitForMessage(bot, message => message.startsWith('远程竞技结果 | ') && message.includes(expected), command)
    try {
      // Observe both failures immediately, including a rejected source command with no outbox acknowledgement.
      const [queued, message] = await Promise.all([enqueue(bot, command), response])
      assert.ok(!existsSync(queued.path), 'Response removes source outbox record')
      return { ...queued, message }
    } finally { nextCommand.set(bot.username, Date.now() + 1_150) }
  }
  async function replay(bot, saved, expected) {
    assert.ok(saved.packet, 'Captured exact signed request before acknowledgement deletion')
    const response = waitForMessage(bot, message => message.startsWith('远程竞技结果 | ') && message.includes(expected), 'arena packet replay')
    writeFileSync(saved.path, saved.packet)
    await response
    assert.ok(!existsSync(saved.path))
  }
  if (options.arenaAuthority) {
    await local(source, 'play genesis:arena_ruleset 1.1.0', '本服不承载竞技房间')
    await local(source, 'rooms', '本服不承载竞技房间')
    check('gateway_refuses_local_creation_and_room_operations', result.servers.hub_a.output
      .includes('Arena room network | authority=hub_b | hosts-rooms=false'))
  }
  const created = await local(target, 'play genesis:arena_ruleset 1.1.0', '竞技房间已创建')
  const room = created.match(/竞技房间已创建 ([0-9a-f-]{36})/)[1]
  const checkpoint = join(matches, `${room}.match`)
  result.arena_room_id = room
  function state() {
    const bytes = readFileSync(checkpoint)
    const payload = bytes.subarray(0, -32)
    assert.equal(createHash('sha256').update(payload).digest('hex'), bytes.subarray(-32).toString('hex'))
    assert.equal(payload.readInt32BE(), 2)
    return { sha256: hash(checkpoint), revision: Number(payload.readBigInt64BE(payload.length - 8)) }
  }
  if (options.peerResponseBinding) await testPeerResponseBinding({ options, result, children, source,
    relaySecret: context.relaySecret, domain: 'arena', checkpoint, waitFor, waitForMessage })
  const rosterViews = [], rosterCheckpoints = {};
  async function compareRoster(name, expected, page = null, roomId = room, localBot = target) {
    const path = join(matches, `${roomId}.match`), before = hash(path)
    const query = `roster ${roomId}${page == null ? '' : ` ${page}`}`
    const remoteView = await remote(spectator, query, expected)
    const view = await local(localBot, query, expected)
    assert.equal(remoteView.message, '远程竞技结果 | ' + view)
    assert.ok(Buffer.byteLength(view, 'utf8') <= 4096 && !view.includes('输出已截断'))
    assert.ok(!view.includes('动作') && !view.includes('已提交') && !view.includes('east'))
    assert.equal(hash(path), before, 'Roster reads do not write checkpoints')
    const checkpointDirectory = join(options.directory, 'roster-checkpoints')
    mkdirSync(checkpointDirectory, { recursive: true })
    writeFileSync(join(checkpointDirectory, `${name}.match`), readFileSync(path))
    rosterCheckpoints[name] = { sha256: before, room_id: roomId }
    rosterViews.push({ name, page: page ?? 1, utf8_bytes: Buffer.byteLength(view, 'utf8'), text: view })
    return view
  }
  if (options.arenaQueryViews) {
    const empty = await compareRoster('empty-lobby', '已入座 0/4')
    assert.equal(empty.split('\n').slice(1).filter(row => row.endsWith(' | 空闲')).length, 4)
    assert.ok(empty.includes('房主 ' + target.player.uuid))
    await remote(spectator, `roster ${room} 2`, '席位页码须为 1..1')
    await local(target, `roster ${room} 2`, '席位页码须为 1..1')
    await local(target, `roster ${room} 01`, '席位页码须为 1..8')
    const invalid = waitForMessage(spectator, message => message.includes('远程竞技命令无效'), 'invalid roster page')
    await pace(spectator); spectator.chat(`/genesis arena remote hub_b roster ${room} 9`); await invalid
    check('roster_empty_lobby_host_and_actual_page_limits')
  }
  await remote(source, 'rooms', room)
  check('remote_room_discovery')
  if (options.relayPathChecks) await testRelayOutboxPaths({ options, result, children, source,
    sourceClients: [source, memberOne, memberTwo, spectator], domain: 'arena', checkpoint,
    command: () => '/genesis arena remote hub_b rooms', queuedText: '跨服竞技请求已持久排队',
    terminal: text => text.startsWith('远程竞技结果 | ') || text.includes('远程竞技请求超时'),
    success: text => text.startsWith('远程竞技结果 | ') && text.includes(room),
    waitFor, waitForMessage, commandReply })
  await local(target, `join ${room} red:1`, '已加入竞技房间')
  const joined = await remote(source, `join ${room} 1 red:2`, '已加入竞技房间')
  check('remote_uuid_takes_one_seat', state().revision === 2)
  let before = hash(checkpoint)
  await replay(source, joined, 'Room revision is 2')
  check('join_packet_replay_preserves_checkpoint', hash(checkpoint) === before)
  await remote(source, `leave ${room} 2`, '已离开竞技房间')
  if (options.arenaQueryViews) {
    const vacancy = await compareRoster('after-leave', '已入座 1/4')
    check('roster_reveals_new_vacancy_and_identifies_seated_host',
      vacancy.includes('red:2 | 空闲') && vacancy.includes(`red:1 | ${target.player.uuid} | 房主`))
  }
  before = hash(checkpoint)
  await replay(source, joined, 'Room revision is 3')
  check('delayed_join_cannot_restore_a_left_seat', hash(checkpoint) === before)
  await remote(source, `join ${room} 3 red:2`, '已加入竞技房间')
  if (options.arenaAuthority) {
    const otherHost = await connectBot('SgArenaOther', '127.0.0.1')
    const secondCreated = await local(otherHost, 'play genesis:arena_ruleset 1.1.0', '竞技房间已创建')
    const second = secondCreated.match(/竞技房间已创建 ([0-9a-f-]{36})/)[1]
    const firstHash = hash(checkpoint)
    const secondHash = hash(join(matches, `${second}.match`))
    await remote(source, `join ${second} 0 red:1`, '你已经参加另一场竞技对局')
    source.quit('test admission after switching backends')
    await waitFor(() => result.servers.hub_a.output.includes(`${source.username} left the game`),
      10_000, 'seated player leaves gateway')
    source = await connectBot(source.username, '127.0.0.1')
    await local(source, `join ${second} red:1`, '你已经参加另一场竞技对局')
    await local(source, 'play genesis:arena_ruleset 1.1.0', '你已经参加另一场竞技对局')
    check('one_network_membership_survives_backend_switch', hash(checkpoint) === firstHash
      && hash(join(matches, `${second}.match`)) === secondHash)
    source.quit('return to gateway')
    await waitFor(() => result.servers.hub_b.output.includes(`${source.username} left the game`),
      10_000, 'seated player leaves authority')
    source = await connectBot(source.username, 'localhost')
    await local(otherHost, `stop ${second}`, '竞技房间已停止并删除')
    otherHost.quit('secondary lobby test complete')
  }
  await remote(memberOne, `join ${room} 4 blue:1`, '已加入竞技房间')
  await remote(memberTwo, `join ${room} 5 blue:2`, '已加入竞技房间')
  if (options.arenaQueryViews) {
    const full = await compareRoster('full-lobby', '已入座 4/4')
    check('roster_maps_actual_local_and_remote_players_to_exact_slots',
      full.includes(`red:1 | ${target.player.uuid} | 房主`) && full.includes(`red:2 | ${source.player.uuid}`)
      && full.includes(`blue:1 | ${memberOne.player.uuid}`) && full.includes(`blue:2 | ${memberTwo.player.uuid}`))
  }
  before = hash(checkpoint)
  await remote(spectator, `join ${room} 6 red:1`, 'Slot is already taken')
  await remote(spectator, `ready ${room} 6`, 'Only the match host can do this')
  await remote(source, `stop ${room} 6`, 'Only the match host can do this')
  check('remote_seat_and_host_checks_preserve_checkpoint', hash(checkpoint) === before)
  const notice = waitForMessage(source, message => message.includes('竞技对局开始'), 'remote start notification')
  await local(target, `ready ${room}`, '竞技对局开始')
  await notice
  check('remote_participants_receive_start_notification')
  await remote(spectator, `spectate ${room}`, '观战 | genesis:arena_ruleset@1.1.0')
  before = hash(checkpoint)
  await remote(spectator, `act ${room} 0 wait`, 'Spectators cannot submit match actions')
  check('remote_spectator_cannot_act', hash(checkpoint) === before)
  const action = await remote(source, `act ${room} 0 east`, '已提交本回合动作 1/4')
  before = hash(checkpoint)
  await replay(source, action, '已提交本回合动作 1/4')
  check('same_pending_action_retry_does_not_rewrite', hash(checkpoint) === before)
  await remote(source, `act ${room} 0 south`, 'An action is already locked')
  check('remote_locked_action_cannot_change', hash(checkpoint) === before)
  await local(target, `act ${room} 0 wait`, '已提交本回合动作 2/4')
  await remote(memberOne, `act ${room} 0 wait`, '已提交本回合动作 3/4')
  before = hash(checkpoint)
  const mode = statSync(matches).mode & 0o777
  let pending
  chmodSync(matches, 0o555)
  try {
    assert.throws(() => writeFileSync(join(matches, 'write-probe.tmp'), ''), { code: 'EACCES' })
    const start = result.servers.hub_b.output.length
    pending = await enqueue(memberTwo, `act ${room} 0 wait`)
    await waitFor(() => (result.servers.hub_b.output.slice(start).match(/Arena room state was not committed:/g) ?? []).length >= 2,
      10_000, 'remote final-action write retries')
    check('failed_remote_turn_keeps_previous_checkpoint_and_outbox', hash(checkpoint) === before
      && existsSync(pending.path) && readFileSync(pending.path).equals(pending.packet))
  } finally { chmodSync(matches, mode) }
  await waitForMessage(memberTwo, message => message.startsWith('远程竞技结果 | ') && message.includes('tick 1/') && message.includes('动作 0/4'), 'repaired remote turn')
  check('remote_turn_retry_advances_once', state().revision === 11 && !existsSync(pending.path))
  before = hash(checkpoint)
  await replay(source, action, 'Current match tick is 1')
  check('completed_action_replay_cannot_advance_again', hash(checkpoint) === before)
  // A fresh partial action will remain within its signed 30-second lifetime during the target restart.
  const partial = await remote(source, `act ${room} 1 east`, '已提交本回合动作 1/4')
  let pendingRoster
  if (options.arenaQueryViews) {
    pendingRoster = await compareRoster('pending-before-crash', '对局中，席位已锁定')
    check('roster_does_not_reveal_locked_actions_before_crash')
  }
  const committed = state()
  const savedRoom = readFileSync(checkpoint)
  await crashOwnedTarget()
  target.quit('reconnect after arena crash')
  launchProcess('hub_b', options.serverJar, join(options.directory, 'hub_b'), '512M')
  await waitForChildText('Done (', 'hub_b')
  assert.ok(result.servers.hub_b.output.includes('StarGenesis ready'))
  target = await connectBot(target.username, '127.0.0.1')
  check('room_revision_and_partial_input_survive_crash', hash(checkpoint) === committed.sha256)
  if (options.arenaQueryViews) {
    const restored = await compareRoster('pending-after-crash', '对局中，席位已锁定')
    check('roster_after_crash_matches_exact_committed_roster', restored === pendingRoster)
  }
  const ownState = await remote(source, `match ${room}`, '动作 1/4')
  check('remote_status_reports_callers_own_seat_and_locked_action', ownState.message.includes('你的座位 red:2')
    && ownState.message.includes('你的待提交动作 east'))
  const spectatorState = await remote(spectator, `match ${room}`, '动作 1/4')
  check('spectator_status_does_not_disclose_another_players_pending_action', spectatorState.message.includes('你的座位 未入座')
    && spectatorState.message.includes('你的待提交动作 无') && !spectatorState.message.includes('east'))
  await replay(source, partial, '已提交本回合动作 1/4')
  check('replayed_partial_after_crash_is_idempotent', hash(checkpoint) === committed.sha256)
  // With the target stopped, an unacknowledged command must expire rather than execute much later.
  target.quit('offline expiry scenario')
  await stopProcess('hub_b', ['stop'])
  assert.equal(children.get('hub_b').exitCode, 0)
  recordTargetExit(result.servers.hub_b, children.get('hub_b'), 'normal stop for expired arena request')
  const expiredResponse = waitForMessage(memberOne, message => message.includes('远程竞技请求超时，结果未知'), 'bounded offline timeout', 40_000)
  const expired = await enqueue(memberOne, `act ${room} 1 wait`)
  await expiredResponse
  check('offline_request_expires_without_late_execution', !existsSync(expired.path) && hash(checkpoint) === committed.sha256)
  launchProcess('hub_b', options.serverJar, join(options.directory, 'hub_b'), '512M')
  await waitForChildText('Done (', 'hub_b')
  target = await connectBot(target.username, '127.0.0.1')
  await remote(source, `match ${room}`, '动作 1/4')
  check('expired_offline_action_did_not_enter_room', hash(checkpoint) === committed.sha256)
  await local(target, `act ${room} 1 wait`, '已提交本回合动作 2/4')
  await remote(memberOne, `act ${room} 1 wait`, '已提交本回合动作 3/4')
  await remote(memberTwo, `act ${room} 1 wait`, 'tick 2/')
  const status = await remote(source, `match ${room}`, 'tick 2/')
  check('recovered_move_applies_once', status.message.includes('red:2@(2,1)') && state().revision === 15)
  check('room_has_one_authoritative_backend', !existsSync(join(options.directory, 'hub_a', 'plugins', 'StarGenesis', 'arena-matches'))
    || readdirSync(join(options.directory, 'hub_a', 'plugins', 'StarGenesis', 'arena-matches')).length === 0)
  // Move the host to the source backend, leaving a carrier on the room backend.
  await connectBot('SgArenaCarrier', '127.0.0.1')
  target.quit('move host to trusted peer')
  await waitFor(() => result.servers.hub_b.output.includes(`${target.username} left the game`),
    10_000, 'host leaves owning backend')
  target = await connectBot(target.username, 'localhost')
  await remote(target, `stop ${room} 15`, '竞技房间已停止并删除')
  check('remote_host_can_stop_using_current_revision')
  await remote(source, `match ${room}`, '找不到该竞技房间')
  check('host_stop_removes_authoritative_room', !existsSync(checkpoint))
  if (options.arenaAuthority) {
    const configPath = join(data, 'config.yml')
    const authorityConfig = readFileSync(configPath, 'utf8')
    await stopProcess('hub_b', ['stop'])
    recordTargetExit(result.servers.hub_b, children.get('hub_b'), 'stop authority for gateway reconfiguration guard')
    writeFileSync(checkpoint, savedRoom)
    writeFileSync(configPath, authorityConfig.replace("authority-server: 'hub_b'", "authority-server: 'hub_a'"))
    launchProcess('hub_b', options.serverJar, join(options.directory, 'hub_b'), '512M')
    await waitForChildText('Done (', 'hub_b')
    await waitForChildText('Arena gateway has existing local rooms', 'hub_b')
    const carrier = await connectBot('SgArenaGuard', '127.0.0.1')
    await local(carrier, 'rooms', '竞技房间未能恢复')
    await remote(source, `match ${room}`, '竞技网络配置不一致')
    check('different_network_modes_are_rejected_before_room_access', hash(checkpoint) === committed.sha256)
    check('gateway_reconfiguration_preserves_existing_checkpoint', readFileSync(checkpoint).equals(savedRoom))
    carrier.quit('restore authority configuration')
    await stopProcess('hub_b', ['stop'])
    recordTargetExit(result.servers.hub_b, children.get('hub_b'), 'stop gateway and restore authority configuration')
    writeFileSync(configPath, authorityConfig)
    launchProcess('hub_b', options.serverJar, join(options.directory, 'hub_b'), '512M')
    await waitForChildText('Done (', 'hub_b')
    await connectBot('SgArenaRestored', '127.0.0.1')
    await remote(source, `match ${room}`, '动作 1/4')
    check('restoring_authority_config_recovers_original_room', hash(checkpoint) === committed.sha256)
    await remote(target, `stop ${room} ${committed.revision}`, '竞技房间已停止并删除')
    check('recovered_authority_room_can_be_closed', !existsSync(checkpoint))
  }
  if (options.arenaQueryViews) {
    const carrier = await connectBot('SgArenaViews', '127.0.0.1')
    const start = result.servers.hub_b.output.length
    children.get('hub_b').stdin.write('arenaqueryfixtures seed\n')
    await waitFor(() => result.servers.hub_b.output.slice(start).includes('SGVIEWS seeded | rooms 256'),
      30_000, 'maximum room query fixtures')
    const originals = Object.fromEntries(readdirSync(matches).filter(name => name.endsWith('.match')).sort()
      .map(name => [name, hash(join(matches, name))]))
    assert.equal(Object.keys(originals).length, 256)
    const idFor = i => `00000000-0000-0000-0000-${(10_000 + i).toString(16).padStart(12, '0')}`
    const pages = [], seen = new Set()
    for (let page = 1; page <= 32; page++) {
      const response = await remote(source, `rooms ${page}`, `竞技房间 ${page}/32`)
      const text = response.message.slice('远程竞技结果 | '.length)
      assert.ok(Buffer.byteLength(text, 'utf8') <= 4096)
      assert.ok(!text.includes('输出已截断'))
      const ids = text.match(/[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}/g)
      assert.deepEqual(ids, Array.from({ length: 8 }, (_, i) => idFor((page - 1) * 8 + i)))
      ids.forEach(id => { assert.ok(!seen.has(id)); seen.add(id) })
      pages.push({ page, utf8_bytes: Buffer.byteLength(text, 'utf8'), text })
    }
    check('all_256_rooms_reachable_over_32_untruncated_remote_pages', seen.size === 256)
    const localLast = await local(carrier, 'rooms 32', '竞技房间 32/32')
    check('local_and_remote_last_page_are_identical', localLast === pages.at(-1).text)
    const queryRoom = idFor(255)
    const corners = []
    for (const [x, y, bounds] of [[0, 0, '视窗 x=0..4 y=0..2'], [127, 127, '视窗 x=123..127 y=125..127']]) {
      const remoteView = await remote(spectator, `spectate ${queryRoom} ${x} ${y}`, bounds)
      const localView = await local(carrier, `spectate ${queryRoom} ${x} ${y}`, bounds)
      assert.equal(remoteView.message, '远程竞技结果 | ' + localView)
      assert.ok(!localView.includes('输出已截断')); assert.ok(Buffer.byteLength(localView, 'utf8') <= 4096)
      const rows = localView.split('\n').slice(1, 4)
      assert.equal(rows.length, 3); assert.ok(rows.every(row => row.length === 5))
      if (x === 127) assert.deepEqual(rows, ['GGGGG', 'HHHHH', 'IIIII'])
      corners.push({ x, y, text: localView })
    }
    check('local_and_remote_viewports_reach_opposite_map_corners_with_distinct_team_glyphs')
    const defaultView = await remote(spectator, `spectate ${queryRoom}`, '观战 | ')
    const legend = defaultView.message.split('\n').at(-1)
    check('eight_team_legend_is_complete', 'ACDEFGHI'.split('').every((symbol, i) =>
      legend.includes(`${symbol}=t${i}${'x'.repeat(22)}`)))
    const rosterMode = statSync(matches).mode & 0o777
    chmodSync(matches, 0o555)
    try {
      assert.throws(() => writeFileSync(join(matches, 'roster-write-probe.tmp'), ''), { code: 'EACCES' })
      const slotRows = []
      for (let page = 1; page <= 8; page++) {
        const view = await compareRoster(`maximum-page-${page}`, `竞技席位 ${page}/8`, page, queryRoom, carrier)
        assert.ok(view.includes('已入座 64/64')); slotRows.push(...view.split('\n').slice(1))
      }
      const slots = Array.from({ length: 64 }, (_, i) => `t${Math.floor(i / 8)}${'x'.repeat(22)}:${i % 8 + 1}`)
      assert.deepEqual(slotRows.map(row => row.split(' | ')[0]), slots)
      check('all_64_seats_and_player_uuids_reachable_in_read_only_storage', slotRows.every(row =>
        /\| [0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}(?: \| 房主)?$/.test(row)))
    } finally { chmodSync(matches, rosterMode) }
    await local(carrier, `spectate ${queryRoom} 128 0`, '观战坐标须为')
    const invalid = waitForMessage(source, message => message.includes('远程竞技命令无效'), 'wire coordinate bound')
    await pace(source); source.chat(`/genesis arena remote hub_b spectate ${queryRoom} 0 128`); await invalid
    await local(carrier, 'rooms 33', '房间页码须为 1..32')
    const after = Object.fromEntries(readdirSync(matches).filter(name => name.endsWith('.match')).sort()
      .map(name => [name, hash(join(matches, name))]))
    check('query_pages_viewports_and_invalid_coordinates_leave_all_256_checkpoints_unchanged',
      JSON.stringify(originals) === JSON.stringify(after))
    result.arena_query_views = { pages, corners, legend, checkpoints: originals,
      scope: 'Trusted console seeds a synthetic 8-team/64-unit maximum-name ruleset and 256 persisted lobbies, with 64 UUID seats in the last lobby; local and real proxy client queries use production commands. No 64/256-player or human test.' }
    result.arena_roster = { views: rosterViews, checkpoints: rosterCheckpoints,
      scope: 'Real local/proxy player UUIDs in a four-player match; a separate console fixture supplies the maximum 64-seat roster. Public roster has no individual pending action or submission status.' }
    result.scope += ' Maximum room pagination and movable spectator viewports are tested with synthetic fixtures.'
  }
  check('real_settlement_stays_disabled', ['hub_a', 'hub_b'].every(name => /allow-real-settlement:\s*false/.test(
    readFileSync(join(options.directory, name, 'plugins', 'StarGenesis', 'config.yml'), 'utf8'))))
}

/** Real personal-menu workload; the server benchmark owns lifecycle and telemetry. */
import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { appendFileSync, existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { inventoryItemText, offlinePlayerUuid } from './protocol_proxy_smoke_helpers.mjs'

export const PERSONAL_DOMAINS = Object.freeze(['program', 'blueprint', 'laboratory', 'ecology', 'arena', 'protocol-chips'])
const COMMANDS = ['program', 'blueprint', 'lab', 'ecosystem', 'arena', 'protocol']
const TITLES = ['有限行为图编辑器', '星舰蓝图编辑器', '创世实验室', '封闭生态实验室', '竞技规则集编辑器', '协议芯片']
const sha = bytes => createHash('sha256').update(bytes).digest('hex')
const uuid = bytes => {
  const hex = bytes.toString('hex')
  return [hex.slice(0, 8), hex.slice(8, 12), hex.slice(12, 16), hex.slice(16, 20), hex.slice(20)].join('-')
}

class Reader {
  constructor(bytes) { this.bytes = bytes; this.offset = 0 }
  take(size) {
    assert.ok(Number.isInteger(size) && size >= 0 && size <= this.bytes.length - this.offset, 'Truncated record')
    const value = this.bytes.subarray(this.offset, this.offset + size); this.offset += size; return value
  }
  int() { return this.take(4).readInt32BE() }
  text(short = false) { return this.take(short ? this.take(2).readUInt16BE() : this.int()).toString('utf8') }
  owner() { return uuid(this.take(16)) }
  end() { assert.equal(this.offset, this.bytes.length, 'Trailing record bytes') }
}

export function decodePersonalRecord(bytes, owner, domain) {
  assert.ok(bytes.length >= 60 && bytes.length <= 4 * 1048576)
  const body = bytes.subarray(0, -32)
  assert.equal(sha(body), bytes.subarray(-32).toString('hex'))
  const input = new Reader(body)
  assert.equal(input.int(), 0x53475053); assert.equal(input.int(), 1)
  assert.equal(input.owner(), owner); assert.equal(input.text(true), domain)
  const count = input.int(); assert.ok(count >= 0 && count <= 8)
  const fields = new Map()
  for (let index = 0; index < count; index++) {
    const key = input.text(true), length = input.int()
    assert.match(key, /^[a-z][a-z0-9-]{0,63}$/); assert.ok(!fields.has(key))
    assert.ok(length >= 1 && length <= 1048576)
    fields.set(key, input.take(length))
  }
  input.end(); return fields
}

function canonical(value) {
  if (Array.isArray(value)) return value.map(canonical)
  if (value && typeof value === 'object') return Object.fromEntries(Object.keys(value).sort().map(key => [key, canonical(value[key])]))
  return value
}
function document(encoded, owner) {
  const value = JSON.parse(encoded), unsigned = structuredClone(value)
  const expected = unsigned.metadata.hash; delete unsigned.metadata.hash
  assert.equal(sha(Buffer.from(JSON.stringify(canonical(unsigned)))), expected)
  assert.equal(value.metadata.author, owner)
  return value
}

function editor(fields, owner, domain) {
  const input = new Reader(fields.get(`${domain}-editor-checkpoint-v1`))
  assert.equal(input.int(), { program: 0x53475031, blueprint: 0x53474531, arena: 0x53474131 }[domain])
  if (domain === 'blueprint') assert.equal(input.text(), owner)
  else { assert.equal(input.int(), 1); assert.equal(input.owner(), owner) }
  const count = input.int(); assert.ok(count >= 0 && count <= 32)
  const parameter = domain === 'program' ? input.int() : null
  const saved = document(input.text(), owner), draft = document(input.text(), owner)
  const flag = input.take(1)[0]; assert.ok(flag === 0 || flag === 1)
  const preview = flag ? input.text() : null
  const history = Array.from({ length: count }, () => document(input.text(), owner))
  input.end()
  const stored = fields.get(domain === 'arena' ? 'arena-ruleset-saved-v1' : `${domain}-saved-v1`)
  return { saved, draft, preview, history, parameter, persisted: stored ? document(stored.toString('utf8'), owner) : null }
}

export function createPersonalStorageWorkload({ bots, directory, result, signal, throwIfFailed, command, itemType }) {
  const root = join(directory, 'plugins', 'StarGenesis', 'player-state')
  const snapshots = join(directory, result.checkpoints), journal = join(directory, result.journal)
  mkdirSync(snapshots); writeFileSync(journal, '', { flag: 'wx' })
  const states = new Map(), counts = new Map()
  result.owners = bots.map(bot => offlinePlayerUuid(bot.username))
  result.actions = 0; result.command_count = 0; result.record_bytes = 0
  const sleep = ms => new Promise(resolve => setTimeout(resolve, ms))
  const check = () => { throwIfFailed(); if (signal.aborted) throw signal.reason }
  const until = async (predicate, label) => {
    const deadline = Date.now() + 20_000
    while (!predicate()) {
      check(); if (Date.now() > deadline) throw new Error(`Personal workload timed out: ${label}`)
      await sleep(25)
    }
    check()
  }
  const text = (bot, slot) => inventoryItemText(bot.currentWindow?.slots[slot])
  const path = (bot, domain) => join(root, bot.player.uuid, `${domain}.state`)
  const raw = (bot, domain) => readFileSync(path(bot, domain))
  const fields = (bot, domain) => decodePersonalRecord(raw(bot, domain), bot.player.uuid, domain)
  const view = bot => bot.currentWindow.slots.slice(0, bot.currentWindow.inventoryStart).map(inventoryItemText)
  function snapshot(bot, domain) {
    const bytes = raw(bot, domain), hash = sha(bytes), name = `${hash}.state`
    decodePersonalRecord(bytes, bot.player.uuid, domain)
    if (!existsSync(join(snapshots, name))) writeFileSync(join(snapshots, name), bytes, { flag: 'wx' })
    return { sha256: hash, bytes: bytes.length }
  }
  for (const bot of bots) {
    assert.equal(bot.player.uuid, offlinePlayerUuid(bot.username))
    const state = { windows: 0, contents: 0, messages: [], lastCommand: 0 }
    states.set(bot, state); counts.set(bot, Object.fromEntries(PERSONAL_DOMAINS.map(domain => [domain, 0])))
    bot.on('windowOpen', () => state.windows++)
    bot._client.on('window_items', () => state.contents++)
    bot._client.on('set_slot', () => state.contents++)
    const Item = itemType(bot.registry)
    bot._client.on('window_items', packet => {
      const window = packet.windowId === 0 ? bot.inventory : bot.currentWindow
      if (window?.id === packet.windowId) window.selectedItem = Item.fromNotch(packet.carriedItem)
    })
    bot._client.on('set_cursor_item', packet => {
      const window = bot.currentWindow ?? bot.inventory
      window.selectedItem = Item.fromNotch(packet.contents)
    })
    bot.on('messagestr', message => { state.messages.push(String(message)); if (state.messages.length > 100) state.messages.shift() })
  }
  async function pacedCommand(bot, input, expected) {
    const state = states.get(bot)
    await sleep(Math.max(0, 1100 - (Date.now() - state.lastCommand)))
    check(); state.lastCommand = Date.now(); result.command_count++
    if (expected) return command(bot, input, expected)
    bot.chat(input)
  }
  async function open(bot, domain, reset = false) {
    const index = PERSONAL_DOMAINS.indexOf(domain), state = states.get(bot)
    if (bot.currentWindow) { bot.closeWindow(bot.currentWindow); await sleep(80) }
    const before = state.windows
    await pacedCommand(bot, `/genesis ${COMMANDS[index]}${reset ? ' reset' : ''}`)
    await until(() => state.windows > before && bot.currentWindow?.slots.some(Boolean), `open ${domain}`)
    assert.ok(JSON.stringify(bot.currentWindow.title).includes(TITLES[index]), `Unexpected ${domain} title`)
    await sleep(100)
  }
  async function click(bot, slot, { expected, changed, predicate } = {}) {
    const state = states.get(bot), before = state.contents, messages = []
    const listen = message => messages.push(String(message)); bot.on('messagestr', listen)
    try {
      await bot.clickWindow(slot, 0, 0)
      await until(() => (!expected || messages.some(message => message.includes(expected)))
        && (!changed || sha(raw(bot, changed.domain)) !== changed.sha256)
        && (!predicate || predicate()) && state.contents > before, `slot ${slot} for ${bot.username}`)
      assert.ok(!messages.some(message => /过于频繁|排队已超过|操作未应用|状态已变化|未保存|状态未更改|没有.*权限|无法保存或读取/.test(message)), messages.join('\n'))
      result.actions++
      await sleep(100)
      return messages
    } catch (error) {
      (result.failures ??= []).push({ player: bot.username, slot, expected, messages,
        view: bot.currentWindow ? view(bot) : null })
      throw error
    } finally { bot.removeListener('messagestr', listen) }
  }
  async function committed(bot, domain, slot, expected, predicate) {
    return click(bot, slot, { expected, predicate, changed: { domain, sha256: sha(raw(bot, domain)) } })
  }
  async function save(bot, domain) {
    const previewSlot = { program: 51, blueprint: 52, arena: 19 }[domain]
    const saveSlot = { program: 52, blueprint: 53, arena: 22 }[domain]
    await click(bot, previewSlot, { expected: { program: '编译成功', blueprint: '蓝图预览 可保存', arena: '规则预览 可保存' }[domain] })
    await committed(bot, domain, saveSlot, { program: '行为图已编译验证并保存', blueprint: '蓝图已验证并保存', arena: '竞技规则集已保存到玩家数据' }[domain])
    const final = editor(fields(bot, domain), bot.player.uuid, domain)
    assert.deepEqual(final.draft, final.saved); assert.deepEqual(final.persisted, final.saved)
    assert.equal(final.preview, null); assert.equal(final.history.length, 0)
    return final
  }
  async function all(actions) {
    const values = await Promise.allSettled(actions)
    const errors = values.filter(value => value.status === 'rejected').map(value => value.reason)
    if (errors.length) throw new AggregateError(errors, errors.map(error => error.stack ?? String(error)).join('\n'))
  }
  async function prepareBot(bot) {
    for (const domain of PERSONAL_DOMAINS) {
      await open(bot, domain)
      if (domain === 'program') {
        for (let index = 0; index < 32 && !text(bot, 45).startsWith('操作 CONSTANT\n'); index++) await click(bot, 45)
        assert.ok(text(bot, 45).startsWith('操作 CONSTANT\n'))
        await committed(bot, domain, 46, null, () => text(bot, 2).includes('node_1'))
        await save(bot, domain)
      } else if (domain === 'blueprint' || domain === 'arena') await save(bot, domain)
      else if (domain === 'protocol-chips') {
        await committed(bot, domain, 15, '已解锁公开入门协议芯片')
        await committed(bot, domain, 15, '已装备协议芯片')
      }
      const record = snapshot(bot, domain)
      appendFileSync(journal, JSON.stringify({ stage: 'initial', owner: bot.player.uuid, domain, record, view: view(bot) }) + '\n')
    }
  }
  async function transaction(bot, round) {
    const actor = bots.indexOf(bot), domain = PERSONAL_DOMAINS[(round + actor) % PERSONAL_DOMAINS.length]
    const ordinal = counts.get(bot)[domain] + 1, before = snapshot(bot, domain), started = performance.now()
    await open(bot, domain)
    let expected, reset = false
    if (domain === 'program') {
      const nextValue = ordinal + 1 // The inserted CONSTANT starts at 1.
      await pacedCommand(bot, `/genesis program params node_1 value=${nextValue}`, '行为图草稿已更新：node_1')
      await until(() => text(bot, 2).includes(`value=${nextValue}}`), 'program edited node')
      const value = await save(bot, domain)
      assert.equal(value.draft.nodes.find(node => node.id === 'node_1').parameters.value, String(nextValue))
      expected = { value: nextValue }
    } else if (domain === 'blueprint') {
      await committed(bot, domain, 49, null, () => text(bot, 51).includes('撤销最近一次编辑'))
      const value = await save(bot, domain), core = value.draft.components.find(component => component.type === 'genesis:core')
      assert.equal(core.rotation, ordinal % 4); expected = { rotation: core.rotation }
    } else if (domain === 'arena') {
      await committed(bot, domain, 21, null, () => text(bot, 21).includes(`当前 1.0.${ordinal}`))
      const value = await save(bot, domain)
      assert.equal(value.draft.metadata.version, `1.0.${ordinal}`); expected = { version: value.draft.metadata.version }
    } else if (domain === 'laboratory') {
      await committed(bot, domain, 49, `实验步 ${ordinal}，`, () => text(bot, 52).includes(`逻辑 tick ${ordinal}位置`))
      expected = { tick: ordinal }
    } else if (domain === 'ecology') {
      if (text(bot, 49).includes('生态已结束')) { await open(bot, domain, true); reset = true }
      const tick = Number(text(bot, 0).match(/^生态步 (\d+)/)?.[1]); assert.ok(Number.isInteger(tick))
      await committed(bot, domain, 49, null, () => text(bot, 0).startsWith(`生态步 ${tick + 1}\n`))
      expected = { tick: tick + 1 }
    } else {
      const equipped = ordinal % 2 === 0
      await committed(bot, domain, 15, equipped ? '已装备协议芯片' : '已卸下协议芯片',
        () => text(bot, 15).startsWith(equipped ? '卸下芯片\n' : '装备芯片\n'))
      expected = { equipped }
    }
    const after = snapshot(bot, domain); assert.notEqual(before.sha256, after.sha256)
    const record = { stage: 'transaction', round, actor, owner: bot.player.uuid, domain, ordinal,
      before, after, expected, reset, latency_ms: performance.now() - started, view: view(bot) }
    appendFileSync(journal, JSON.stringify(record) + '\n')
    counts.get(bot)[domain] = ordinal
    result.transactions++; result.domains[domain] = (result.domains[domain] ?? 0) + 1; result.record_bytes += after.bytes
  }
  return {
    async prepare() { await all(bots.map(prepareBot)); result.prepared_records = 24 },
    async round(number) { check(); await all(bots.map(bot => transaction(bot, number))); result.rounds++ },
    finish() {
      result.final_records = []
      for (const bot of bots) for (const domain of PERSONAL_DOMAINS) {
        const final = { stage: 'final', owner: bot.player.uuid, domain, transactions: counts.get(bot)[domain], record: snapshot(bot, domain) }
        appendFileSync(journal, JSON.stringify(final) + '\n'); result.final_records.push(final)
      }
      result.journal_sha256 = sha(readFileSync(journal))
    }
  }
}

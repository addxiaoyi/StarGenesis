/** Read-only normal-restart verification of the exact measured personal records. */
import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { createHash } from 'node:crypto'
import { appendFileSync, readFileSync, writeFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { captureBenchmarkServerIo, cleanupBenchmarkResources, monitorBenchmarkBot,
  waitForBenchmarkBot, writeBenchmarkResult } from './load-scripts/server_benchmark.mjs'
import { inventoryItemText, offlinePlayerUuid } from './load-scripts/protocol_proxy_smoke_helpers.mjs'
import { decodePersonalRecord } from './load-scripts/personal_storage_benchmark.mjs'

const sourcePath = resolve(process.argv[2]), directory = resolve(process.argv[3]), outputPath = resolve(process.argv[4])
const source = JSON.parse(readFileSync(sourcePath, 'utf8'))
assert.equal(source.lifecycle, 'completed'); assert.ok(!source.error)
assert.equal(source.server_exit.code, 0)
const sha = bytes => createHash('sha256').update(bytes).digest('hex')
const stableView = view => view.map(text => text.replace(/能力 \[([A-Z_, ]+)\]/g,
  (_, values) => `能力 [${values.split(', ').sort().join(', ')}]`))
const require = createRequire('/home/add/stargenesis/.work/arena-e2e/package.json')
const { createBot } = require('mineflayer')
const commands = { program: 'program', blueprint: 'blueprint', laboratory: 'lab', ecology: 'ecosystem', arena: 'arena', 'protocol-chips': 'protocol' }
const titles = { program: '有限行为图编辑器', blueprint: '星舰蓝图编辑器', laboratory: '创世实验室', ecology: '封闭生态实验室', arena: '竞技规则集编辑器', 'protocol-chips': '协议芯片' }
const rows = readFileSync(join(directory, source.workload.journal), 'utf8').trim().split('\n').map(JSON.parse)
const lastViews = new Map(rows.filter(row => row.view).map(row => [`${row.owner}/${row.domain}`, row.view]))
const result = { lifecycle: 'running', passed: false, worker_pid: process.pid, source_sha256: sha(readFileSync(sourcePath)),
  script_sha256: sha(readFileSync(fileURLToPath(import.meta.url))), kind: source.kind,
  plugin_sha256: sha(readFileSync(join(directory, 'plugins', 'StarGenesis.jar'))), views: [],
  scope: 'Normal JVM restart and read-only reopening of all 24 measured personal records; no crash, hardware or human acceptance.' }
assert.equal(result.plugin_sha256, source.plugin_jar_sha256)
const logPath = join(dirname(outputPath), source.kind + '-restart-server.log')
writeFileSync(logPath, '', { flag: 'wx' })
const controller = new AbortController(), bots = []
let server, monitor, closing = false, failure, output = ''
function fail(error) { failure ??= error; controller.abort(failure) }
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms))
async function until(predicate, label, timeout = 20000) {
  const deadline = Date.now() + timeout
  while (!predicate()) {
    if (failure) throw failure
    if (server.exitCode !== null || server.signalCode !== null) throw new Error('Server exited before ' + label)
    if (Date.now() > deadline) throw new Error('Timeout ' + label)
    await sleep(25)
  }
  if (failure) throw failure
}
function verifyFiles() {
  for (const row of source.workload.final_records) {
    const bytes = readFileSync(join(directory, 'plugins/StarGenesis/player-state', row.owner, row.domain + '.state'))
    assert.deepEqual(row.record, { sha256: sha(bytes), bytes: bytes.length })
    decodePersonalRecord(bytes, row.owner, row.domain)
  }
}
try {
  verifyFiles()
  const args = source.jvm_arguments.filter(arg => !arg.startsWith('-Xlog:gc'))
  server = spawn('/usr/lib/jvm/java-21-openjdk-amd64/bin/java', args,
    { cwd: directory, stdio: ['pipe', 'pipe', 'pipe'] })
  result.server_pid = server.pid
  server.once('error', fail)
  server.once('exit', (code, signal) => { result.server_exit = { code, signal } })
  monitor = captureBenchmarkServerIo(server, chunk => {
    appendFileSync(logPath, chunk)
    output += chunk.toString('utf8').replace(/\u001b\[[0-?]*[ -/]*[@-~]/g, '')
  }, fail)
  writeBenchmarkResult(outputPath, result)
  await until(() => output.includes('Done ('), 'startup', 180000)
  assert.ok(output.includes('real-settlement=disabled') && output.includes('StarGenesis ready'))
  const properties = readFileSync(join(directory, 'server.properties'), 'utf8')
  const port = Number(properties.match(/^server-port=(\d+)/m)[1])
  for (let number = 1; number <= 4; number++) {
    const username = 'SgPersonal' + number
    const bot = createBot({ host: '127.0.0.1', port, username, auth: 'offline', version: '1.21.11' })
    bots.push(bot); bot.windows = 0
    bot.on('windowOpen', () => bot.windows++)
    const diagnostics = { events: [] }
    monitorBenchmarkBot(bot, username, diagnostics, () => closing, fail)
    ;(result.clients ??= {})[username] = diagnostics
    await waitForBenchmarkBot(bot, username, 45000, controller.signal)
    assert.equal(bot.player.uuid, offlinePlayerUuid(username))
    for (const domain of Object.keys(commands)) {
      if (bot.currentWindow) bot.closeWindow(bot.currentWindow)
      await sleep(1100)
      const before = bot.windows
      bot.chat('/genesis ' + commands[domain])
      await until(() => bot.windows > before && bot.currentWindow?.slots.some(Boolean), username + '/' + domain)
      await sleep(100)
      assert.ok(JSON.stringify(bot.currentWindow.title).includes(titles[domain]))
      const view = bot.currentWindow.slots.slice(0, bot.currentWindow.inventoryStart).map(inventoryItemText)
      const key = bot.player.uuid + '/' + domain
      assert.deepEqual(stableView(view), stableView(lastViews.get(key)), key)
      verifyFiles()
      result.views.push({ owner: bot.player.uuid, domain, view })
      writeBenchmarkResult(outputPath, result)
    }
  }
  result.passed = true
} catch (error) {
  result.error = error.stack ?? String(error)
} finally {
  closing = true
  result.cleanup_errors = await cleanupBenchmarkResources(bots, server, monitor, { onFailure: fail })
  if (failure) result.error ??= failure.stack ?? String(failure)
  try { verifyFiles() } catch (error) { result.error ??= error.stack ?? String(error) }
  result.lifecycle = 'completed'
  result.passed &&= !result.error && !result.cleanup_errors.length && result.server_exit?.code === 0 && result.views.length === 24
  writeBenchmarkResult(outputPath, result)
}
console.log(JSON.stringify({ passed: result.passed, views: result.views.length, error: result.error }))
if (!result.passed) process.exitCode = 1

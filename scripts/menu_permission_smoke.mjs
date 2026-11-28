/** Revoked permissions in delayed callbacks must preserve newer authorized menu requests. */
import assert from 'node:assert/strict'
import { spawn, spawnSync } from 'node:child_process'
import { createHash, generateKeyPairSync } from 'node:crypto'
import { appendFileSync, copyFileSync, cpSync, existsSync, mkdirSync, readFileSync, readdirSync, writeFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import net from 'node:net'
import { join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { parseArgs } from 'node:util'
import { captureBenchmarkServerIo, cleanupBenchmarkResources, monitorBenchmarkBot, waitForBenchmarkBot, writeBenchmarkResult } from './server_benchmark.mjs'
import { signDesignArtifact, signingKeyInfo } from './design_exchange.mjs'
import { buildMenuRequestFixture } from './menu_request_fixture.mjs'
import { offlinePlayerUuid } from './protocol_proxy_smoke_helpers.mjs'

const { values: args } = parseArgs({ options: {
  kind: { type: 'string' }, java: { type: 'string' }, 'server-jar': { type: 'string' },
  'plugin-jar': { type: 'string' }, 'runtime-directory': { type: 'string' }, directory: { type: 'string' },
  baseline: { type: 'boolean', default: false }, result: { type: 'string' }, eula: { type: 'string' },
  'client-module-directory': { type: 'string', default: '.work/arena-e2e' }
} })
for (const key of ['kind', 'java', 'server-jar', 'plugin-jar', 'runtime-directory', 'directory', 'result', 'eula']) assert.ok(args[key], `Missing --${key}`)
assert.ok(['paper', 'folia'].includes(args.kind))
assert.match(readFileSync(resolve(args.eula), 'utf8'), /^eula=true\s*$/m)
const directory = resolve(args.directory), runtime = resolve(args['runtime-directory']), resultPath = resolve(args.result)
assert.ok(!existsSync(directory) || readdirSync(directory).length === 0, 'Use an empty test directory')
const java = resolve(args.java), pluginJar = resolve(args['plugin-jar']), serverJar = resolve(args['server-jar'])
const data = join(directory, 'plugins', 'StarGenesis'), serverLog = join(directory, 'server.log'), commandLog = join(directory, 'commands.log')
const require = createRequire(join(resolve(args['client-module-directory']), 'package.json'))
const { createBot } = require('mineflayer'), sha = bytes => createHash('sha256').update(bytes).digest('hex')
const names = ['SgMenuOwner', 'SgMenuPeer'], owners = names.map(offlinePlayerUuid)
const result = { phase: 'P11 permission revocation during menu completion', baseline: args.baseline, kind: args.kind, lifecycle: 'running', passed: false,
  started_at: new Date().toISOString(), checks: {}, lifecycles: [], owners, fences: {}, windows: [], cursor_updates: 0, checkpoints: {}, exports: {}, fixtures: {},
  script_sha256: sha(readFileSync(fileURLToPath(import.meta.url))), plugin_sha256: sha(readFileSync(pluginJar)), server_sha256: sha(readFileSync(serverJar)),
  scope: 'Two non-operator offline clients on disposable loopback servers. Console-only fixture gates production worker queues for at most 15 seconds and dispatches real player commands on their owning scheduler. The console-only fixture seeds one validated owner-authored arena release through the production catalog; program and blueprint fixtures use signed imports. No filesystem operation or production callback is replaced. A console-only fixture toggles the test player permission on its owning scheduler. Tests ordering and permission checks, not dedicated-hardware performance or human acceptance.' }
const sleep = ms => new Promise(r => setTimeout(r, ms))
let server, monitor, bots = [], output = '', closing = false, failure, port, sequence = 0
function fail(error) { if (!closing) failure ??= error }
function check(name, condition = true, regression = false) {
  result.checks[name] = Boolean(condition); writeBenchmarkResult(resultPath, result)
  if (!args.baseline || !regression) assert.ok(condition, name)
}
async function until(predicate, label, timeout = 20000) {
  const deadline = Date.now() + timeout
  while (!predicate()) {
    if (failure) throw failure
    if (server && (server.exitCode !== null || server.signalCode !== null)) throw new Error(`Server exited: ${label}`)
    if (Date.now() > deadline) throw new Error(`Timeout ${label}; ${JSON.stringify(bots.map(b => b.messages.slice(-5)))}`)
    await sleep(30)
  }
}
const title = bot => JSON.stringify(bot.currentWindow?.title ?? '')
function consoleCommand(text) { appendFileSync(commandLog, `CONSOLE > menurequest ${text}\n`); server.stdin.write(`menurequest ${text}\n`) }
async function dispatch(command, bot = bots[0]) {
  const label = `dispatch-${++sequence}`; consoleCommand(`dispatch ${label} ${bot.player.uuid} ${command}`)
  await until(() => output.includes(`SGMENUREQUEST DISPATCHED ${label}\n`), label)
}
async function hold(label, domain) {
  consoleCommand(`hold ${label} ${domain}`); await until(() => output.includes(`SGMENUREQUEST HELD ${label} `), label)
}
async function release(label) {
  consoleCommand(`release ${label}`); await until(() => output.includes(`SGMENUREQUEST RELEASED ${label}\n`), label)
}
async function fence(label, domain, bot = bots[0]) {
  consoleCommand(`fence ${label} ${bot.player.uuid} ${domain}`)
  const pattern = new RegExp(`SGMENUREQUEST FENCE ${label} title=(\\S+) busy=(\\S+) owned=(\\S+)`)
  await until(() => pattern.test(output), label)
  const match = output.match(pattern)
  const value = { title: Buffer.from(match[1], 'base64').toString(), busy: match[2], owned: match[3] === 'true' }
  result.fences[label] = value; assert.ok(value.owned)
  await sleep(100) // Let already-sent inventory packets arrive before inspecting the client.
  return value
}
async function close() {
  const label = `close-${++sequence}`; consoleCommand(`close ${label} ${owners[0]}`)
  await until(() => output.includes(`SGMENUREQUEST CLOSED ${label}\n`), label)
  await until(() => !bots[0].currentWindow, label)
}
async function open(command, expected) {
  await close(); await dispatch(command); await until(() => title(bots[0]).includes(expected) && bots[0].currentWindow.slots.some(Boolean), command)
}
async function tap(slot) {
  appendFileSync(commandLog, `${names[0]} > slot ${slot}\n`)
  await bots[0].clickWindow(slot, 0, 0); await sleep(150)
}
async function startServer() {
  output = ''; bots = []; closing = false; failure = null
  const run = { pid: null, ready: false, exit_code: null, signal: null }; result.lifecycles.push(run)
  appendFileSync(serverLog, `\n--- lifecycle ${result.lifecycles.length} ---\n`)
  server = spawn(java, ['-Xms128M', '-Xmx512M', '-XX:ActiveProcessorCount=4', '-jar', serverJar, '--nogui'], { cwd: directory, stdio: ['pipe', 'pipe', 'pipe'] })
  run.pid = server.pid; server.on('error', fail); server.on('exit', (code, signal) => { run.exit_code = code; run.signal = signal })
  monitor = captureBenchmarkServerIo(server, chunk => {
    const text = chunk.toString('utf8').replace(/\u001b\[[0-?]*[ -/]*[@-~]/g, '')
    output += text; appendFileSync(serverLog, text)
  }, fail)
  await until(() => output.includes('Done ('), 'startup', 180000)
  assert.ok(output.includes('StarGenesis ready') && output.includes('real-settlement=disabled'))
  result.server_version = output.match(/This server is running (Paper|Folia) version (\S+)/)?.[2]; run.ready = true
  for (const name of names) {
    const bot = createBot({ host: '127.0.0.1', port, username: name, auth: 'offline', version: '1.21.11' })
    bots.push(bot); bot.messages = []; bot.components = []; bot.windows = 0; bot.contents = 0
    monitorBenchmarkBot(bot, name, { events: [] }, () => closing, fail)
    bot.on('messagestr', message => { bot.messages.push(message); appendFileSync(commandLog, `${name} < ${message}\n`) })
    bot.on('message', message => bot.components.push(message.json))
    bot.on('windowOpen', () => { bot.windows++; result.windows.push({ owner: bot.player.uuid, title: title(bot), at: new Date().toISOString() }) }); bot._client.on('window_items', () => bot.contents++); bot._client.on('set_slot', () => bot.contents++)
    // Apply the actual carried item; cancelled menu clicks cannot leave optimistic cursor state.
    const Item = require('prismarine-item')(bot.registry)
    bot._client.on('window_items', packet => {
      const window = packet.windowId === 0 ? bot.inventory : bot.currentWindow
      if (window?.id === packet.windowId) { window.selectedItem = Item.fromNotch(packet.carriedItem); result.cursor_updates++ }
    })
    bot._client.on('set_cursor_item', packet => {
      const window = bot.currentWindow ?? bot.inventory
      window.selectedItem = Item.fromNotch(packet.contents); result.cursor_updates++
    })
    await waitForBenchmarkBot(bot, name)
    assert.equal(bot.player.uuid, offlinePlayerUuid(name))
  }
}
async function stopServer() {
  closing = true
  const errors = await cleanupBenchmarkResources(bots, server, monitor)
  if (server && monitor && !monitor.isClosed()) { server.kill('SIGKILL'); await Promise.race([monitor.completion, sleep(5000)]) }
  assert.deepEqual(errors, []); if (server) assert.equal(server.exitCode, 0)
  bots = []; server = null; monitor = null
}
try {
  mkdirSync(data, { recursive: true }); copyFileSync(resolve(args.eula), join(directory, 'eula.txt'))
  for (const name of ['cache', 'libraries', 'versions']) cpSync(join(runtime, name), join(directory, name), { recursive: true })
  mkdirSync(join(directory, 'config')); copyFileSync(join(runtime, 'config', 'paper-global.yml'), join(directory, 'config', 'paper-global.yml'))
  copyFileSync(pluginJar, join(directory, 'plugins', 'StarGenesis.jar'))
  result.fixture = buildMenuRequestFixture({ java, pluginJar, runtime, directory })
  copyFileSync(result.fixture.path, join(directory, 'plugins', 'SgMenuRequestFixture.jar'))
  writeFileSync(join(data, 'config.yml'), 'config-version: 1\nintegrations:\n  allow-real-settlement: false\n')
  writeFileSync(join(directory, 'ops.json'), '[]\n')
  const socket = net.createServer(); await new Promise(r => socket.listen(0, '127.0.0.1', r)); port = socket.address().port; await new Promise(r => socket.close(r))
  writeFileSync(join(directory, 'server.properties'), ['server-ip=127.0.0.1', `server-port=${port}`, 'online-mode=false', 'enable-rcon=false', 'view-distance=2', 'simulation-distance=2', 'spawn-protection=0', 'max-players=4', 'level-type=minecraft:flat', 'generate-structures=false', 'generator-settings={"layers":[{"block":"minecraft:bedrock","height":1}],"biome":"minecraft:plains"}', ''].join('\n'))
  if (args.kind === 'folia') writeFileSync(join(directory, 'config', 'folia-global.yml'), '_version: 1\nthreaded-regions:\n  threads: 2\n')
  mkdirSync(join(directory, 'fixtures')); mkdirSync(join(directory, 'checkpoints')); mkdirSync(join(data, 'design-imports')); mkdirSync(join(data, 'menu-fixtures'))
  const author = '00000000-0000-0000-0000-000000000001', key = generateKeyPairSync('ed25519').privateKey, publicInfo = signingKeyInfo(key)
  writeFileSync(join(directory, 'fixtures', 'publisher.json'), JSON.stringify({ author, ...publicInfo }, null, 2))
  result.sealers = []
  for (const kind of ['program', 'blueprint', 'arena']) {
    const doc = JSON.parse(readFileSync(`stargenesis-design/src/main/resources/examples/${kind === 'arena' ? 'arena_ruleset-v2' : kind}.json`))
    doc.metadata.hash = ''; doc.metadata.id.value = `completion:${kind}`
    if (kind === 'arena') doc.metadata.author = owners[0]
    const input = join(directory, 'fixtures', `${kind}-input.json`), sealed = join(directory, 'fixtures', `${kind}.json`)
    writeFileSync(input, JSON.stringify(doc))
    const seal = spawnSync(process.execPath, ['scripts/design_exchange.mjs', 'seal', '--java', java, '--validator-jar', pluginJar, '--input', input, '--out', sealed], { encoding: 'utf8' })
    result.sealers.push({ pid: seal.pid, exit_code: seal.status }); assert.equal(seal.status, 0, seal.stderr)
    if (kind === 'arena') copyFileSync(sealed, join(data, 'menu-fixtures', 'arena.json'))
    else {
      const signed = signDesignArtifact(readFileSync(sealed), key, author); result.fixtures[kind] = sha(signed)
      writeFileSync(join(directory, 'fixtures', `${kind}.sgdesign`), signed); writeFileSync(join(data, 'design-imports', `${kind}.sgdesign`), signed)
    }
  }
  await startServer()
  const rawConsole = async (command, expected) => {
    const offset = output.length; appendFileSync(commandLog, `CONSOLE > ${command}\n`); server.stdin.write(command+'\n')
    await until(() => output.slice(offset).includes(expected), command)
  }
  await rawConsole(`genesis design trust ${author} ${publicInfo.publicKeyBase64}`, 'Trusted Ed25519 publisher')
  for (const domain of ['program','blueprint']) await rawConsole(`genesis design import ${domain}`, `artifact-sha256=${result.fixtures[domain]}`)
  await rawConsole('menurequest seed arena', 'SGMENUREQUEST SEEDED arena')
  const recordPath = domain => join(data, 'player-state', owners[0], `${domain}.state`)
  function capture(label, domain) {
    const bytes = readFileSync(recordPath(domain)); writeFileSync(join(directory, 'checkpoints', label+'.state'),bytes)
    result.checkpoints[label] = { domain, owner: owners[0], sha256: sha(bytes) }; return sha(bytes)
  }
  async function save(domain, previewSlot, saveSlot, previewText, saveText) {
    await open(domain, domain === 'program' ? '有限行为图编辑器' : domain === 'blueprint' ? '星舰蓝图编辑器' : '竞技规则集编辑器')
    let before = bots[0].messages.length; await tap(previewSlot)
    await until(() => bots[0].messages.slice(before).some(t => t.includes(previewText)), `${domain} preview`)
    before = bots[0].messages.length; await tap(saveSlot)
    await until(() => bots[0].messages.slice(before).some(t => t.includes(saveText)), `${domain} save`)
    capture(`saved-${domain}`,domain)
  }
  await save('program',51,52,'编译成功','行为图已编译验证并保存')
  await save('blueprint',52,53,'蓝图预览 可保存','蓝图已验证并保存')
  await save('arena',19,22,'规则预览','竞技规则集已保存')
  async function permission(feature, allowed) {
    const label = `permission-${++sequence}`
    consoleCommand(`permission ${label} ${owners[0]} ${feature} ${allowed}`)
    await until(() => output.includes(`SGMENUREQUEST PERMISSION ${label} allowed=${allowed}\n`),label)
  }
  const programTitle='有限行为图编辑器', blueprintTitle='星舰蓝图编辑器', arenaTitle='竞技规则集编辑器'
  const cases = [
    ['program-clone','program','program',`program clone ${result.fixtures.program}`,'确认复制设计到草稿',11,[]],
    ['blueprint-clone','blueprint','blueprint',`blueprint clone ${result.fixtures.blueprint}`,'确认复制设计到草稿',11,[]],
    ['arena-clone','arena','arena','arena clone genesis:arena_ruleset 1.1.0','确认复制竞技规则',11,[]],
    ['arena-edit','arena','arena','arena edit completion:arena 1.1.0','确认编辑已发布规则',11,[]],
    ...['program','blueprint','arena'].map(domain => [`${domain}-export`,domain,domain,`${domain} export completion:export-${domain} 1.0.0 private`,'确认导出已保存设计',11,[]]),
    ['program-preview','program','program','program',programTitle,51,[]],
    ['blueprint-preview','blueprint','blueprint','blueprint',blueprintTitle,52,[]],
    ['assembly-reset','blueprint','blueprint','assemble','蓝图虚拟装配台',51,[]],
    ['laboratory-step','laboratory','lab','lab','创世实验室',49,[]],
    ['debug-apply','laboratory','program','program debug','行为图单步调试器',49,[47]],
    ['ecology-step','ecology','ecosystem','ecosystem','封闭生态实验室',49,[]],
    ['ecology-genome','ecology','ecosystem','ecosystem','封闭生态实验室',45,[9]],
    ['recipe-add','ecology','ecosystem','ecosystem','封闭生态实验室',49,[50]],
    ['recipe-remove','ecology','ecosystem','ecosystem','封闭生态实验室',47,[50]],
    ['protocol-chip','protocol','protocol','protocol','协议芯片',15,[]],
    ['inbox-page','protocol','protocol','protocol inbox','协议收件箱',53,[]],
    ['arena-preview','arena','arena','arena',arenaTitle,19,[]]
  ]
  result.scenarios=[]
  for (const [name,domain,feature,command,initialTitle,slot,prepare] of cases) {
    for (const competing of [false,true]) {
      const label=name+(competing?'-new':'-alone')
      await permission(feature,true)
      await open(command,initialTitle)
      for (const preparatorySlot of prepare) await tap(preparatorySlot)
      const origin=bots[0].currentWindow.id, originTitle=title(bots[0]), messages=bots[0].messages.length
      const nextDomain=domain==='laboratory'?'blueprint':'laboratory'
      const nextCommand=nextDomain==='blueprint'?'blueprint':'lab', nextTitle=nextDomain==='blueprint'?blueprintTitle:'创世实验室'
      const recordDomain=name==='assembly-reset'?'assembly':name==='protocol-chip'?'protocol-chips':name==='inbox-page'?'protocol-inbox':domain
      capture(label+'-before',recordDomain)
      await hold(label+'-old',domain);await tap(slot)
      if (competing) {await hold(label+'-new',nextDomain);await dispatch(nextCommand)}
      await permission(feature,false)
      await release(label+'-old');await fence(label+'-old-done',domain)
      check(label+'_no_revoked_feedback',bots[0].messages.length===messages)
      capture(label+'-after',recordDomain)
      if (competing) {
        check(label+'_preserves_origin',bots[0].currentWindow?.id===origin && title(bots[0])===originTitle,true)
        check(label+'_releases_busy',result.fences[label+'-old-done'].busy==='false',true)
        await release(label+'-new');await fence(label+'-new-done',nextDomain)
        check(label+'_authorized_menu_opens',title(bots[0]).includes(nextTitle),true)
      } else check(label+'_closes_revoked_menu',!bots[0].currentWindow)
      result.scenarios.push({name,label,domain:recordDomain,queue:domain,feature,competing,origin_title:originTitle,next_title:nextTitle})
      await permission(feature,true)
    }
  }
  // Restore permission and exercise the normal completion of every handler as well.
  result.normal_scenarios=[]
  for (const [name,domain,feature,command,initialTitle,slot,prepare] of cases) {
    const label=name+'-normal'
    await permission(feature,true);await open(command,initialTitle)
    for (const preparatorySlot of prepare) await tap(preparatorySlot)
    const origin=bots[0].currentWindow.id, messages=bots[0].messages.length
    const recordDomain=name==='assembly-reset'?'assembly':name==='protocol-chip'?'protocol-chips':name==='inbox-page'?'protocol-inbox':domain
    capture(label+'-before',recordDomain);await tap(slot)
    if (name.endsWith('-export')) await until(() => !bots[0].currentWindow,label)
    else if (name.endsWith('-clone') || name==='arena-edit') {
      const expected=domain==='program'?programTitle:domain==='blueprint'?blueprintTitle:arenaTitle
      await until(() => title(bots[0]).includes(expected),label)
    }
    const observed=await fence(label+'-done',domain)
    if (name.endsWith('-export')) check(label+'_completion',!bots[0].currentWindow)
    else if (name.endsWith('-clone') || name==='arena-edit') check(label+'_completion',bots[0].currentWindow?.id!==origin && observed.busy==='false')
    else check(label+'_completion',bots[0].currentWindow?.id===origin && observed.busy==='false')
    check(label+'_no_failure_feedback',!bots[0].messages.slice(messages).some(t => /未应用：|未保存：|未完成：|未更改：|配方未删除：/.test(t)))
    capture(label+'-after',recordDomain)
    result.normal_scenarios.push({name,label,domain:recordDomain,queue:domain,feature,messages:bots[0].messages.slice(messages)})
  }
  check('no_runtime_errors',!/SGMENUREQUEST ERROR|Gate timed out|Could not pass event|Thread failed main thread check|Exception in thread/.test(output))
  await stopServer();check('clean_server_exit',result.lifecycles.every(run => run.exit_code===0 && run.signal===null))
  result.lifecycle='finished';result.passed=Object.values(result.checks).every(Boolean)
} catch (error) { result.error=error.stack??String(error);process.exitCode=1 }
finally {
  closing=true
  if (server) { try { await stopServer() } catch (error) { result.cleanup_error=error.stack??String(error);process.exitCode=1 } }
  result.finished_at=new Date().toISOString();writeBenchmarkResult(resultPath,result)
  console.log(JSON.stringify({ result:resultPath,passed:result.passed,checks:Object.keys(result.checks).length,error:result.error }))
}

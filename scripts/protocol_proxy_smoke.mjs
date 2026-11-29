import { spawn, spawnSync, execFileSync } from 'node:child_process'
import { appendFileSync, chmodSync, copyFileSync, cpSync, existsSync, lstatSync, mkdirSync, readFileSync, readdirSync, renameSync, statSync, statfsSync, symlinkSync, unlinkSync, writeFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { basename, delimiter, dirname, join, resolve } from 'node:path'
import { createHash, randomBytes } from 'node:crypto'
import net from 'node:net'
import { capturedFactoryRequest, inventoryItemText, offlinePlayerUuid } from './protocol_proxy_smoke_helpers.mjs'
import { buildArenaOutboxFixture, testArenaOutboxWorker } from './arena_outbox_worker_scenario.mjs'
import { buildProtocolPlayerFixture } from './protocol_player_worker_fixture.mjs'
import { testProtocolPlayerRelayWorker } from './protocol_player_relay_worker_scenario.mjs'
import { testProtocolCheckpointFaults } from './protocol_checkpoint_faults_scenario.mjs'
import { testProtocolClockSkew } from './protocol_clock_skew_scenario.mjs'
import { testProtocolReceiptState } from './protocol_receipt_state_scenario.mjs'
import { testProtocolRequestBinding } from './protocol_request_binding_scenario.mjs'
import { testPeerResponseBinding } from './peer_response_binding_scenario.mjs'
import { testArenaRelay } from './arena_proxy_smoke_scenario.mjs'
import { testRelayOutboxPaths } from './relay_outbox_path_scenario.mjs'
import { startArenaTestCluster, testArenaCluster } from './arena_cluster_runtime.mjs'
import { buildFactoryWorkerFixture } from './factory_worker_fixture.mjs'
import { buildFactoryOutboxFixture, testFactoryOutboxWorker } from './factory_outbox_worker_scenario.mjs'
import { buildProtocolOutboxFixture, testProtocolOutboxWorker } from './protocol_outbox_worker_scenario.mjs'
import {
  findNewJavaProcesses,
  parseJvmProcessList,
  detachedWorkerArguments,
  launchDetachedWorker,
  libraryJars
} from './server_benchmark.mjs'

const require = createRequire(resolve('.work/arena-e2e/package.json'))
const { createBot } = require('mineflayer')

function parseArguments(arguments_) {
  const values = new Map()
  const flags = new Set(['accept-eula', 'detach', 'factory-only', 'factory-admission', 'factory-path-checks', 'factory-worker', 'factory-outbox-worker', 'factory-outbox-baseline', 'arena-outbox-worker', 'arena-outbox-only', 'arena-outbox-baseline', 'arena-only', 'arena-authority', 'arena-cluster', 'arena-admission', 'arena-query-views', 'relay-ingress', 'relay-submissions', 'relay-path-checks', 'protocol-tasks', 'protocol-outbox-worker', 'protocol-outbox-only', 'protocol-outbox-baseline', 'protocol-storage-faults', 'protocol-checkpoint-faults', 'protocol-clock-skew', 'protocol-receipt-state', 'protocol-request-binding', 'peer-response-binding', 'protocol-player-worker', 'reuse-directory', 'player-state-faults', 'factory-state-faults'])
  for (let index = 0; index < arguments_.length; index++) {
    const name = arguments_[index]
    if (!name.startsWith('--')) throw new Error(`Unexpected argument: ${name}`)
    const key = name.slice(2)
    if (values.has(key)) throw new Error(`Duplicate option: ${name}`)
    if (flags.has(key)) {
      values.set(key, true)
      continue
    }
    const value = arguments_[++index]
    if (value === undefined || value.startsWith('--')) throw new Error(`Missing value for ${name}`)
    values.set(key, value)
  }
  for (const name of ['java', 'jcmd', 'velocity-jar', 'plugin-jar', 'runtime-directory',
    'directory', 'result', 'port']) {
    if (!values.has(name)) throw new Error(`Missing required option --${name}`)
  }
  if (!values.has('accept-eula')) throw new Error('Pass --accept-eula for this isolated offline proxy test')
  const serverJar = values.get('server-jar') ?? values.get('paper-jar')
  if (!serverJar) throw new Error('Missing required option --server-jar (or --paper-jar)')
  const kind = values.get('kind') ?? 'paper'
  if (!['paper', 'folia'].includes(kind)) throw new Error('--kind must be paper or folia')
  const port = Number(values.get('port'))
  if (!Number.isInteger(port) || port < 1024 || port > 65533)
    throw new Error('--port must be an integer from 1024 through 65533')
  return {
    java: resolve(values.get('java')),
    jcmd: resolve(values.get('jcmd')),
    kind,
    serverJar: resolve(serverJar),
    backendJar: values.has('backend-jar') ? resolve(values.get('backend-jar')) : null,
    velocityJar: resolve(values.get('velocity-jar')),
    pluginJar: resolve(values.get('plugin-jar')),
    runtimeDirectory: resolve(values.get('runtime-directory')),
    directory: resolve(values.get('directory')),
    result: resolve(values.get('result')),
    proxyPort: port,
    serverAPort: port + 1,
    serverBPort: port + 2,
    detach: values.has('detach'),
    peerResponseBinding: values.has('peer-response-binding'),
    factoryOnly: values.has('factory-only'),
    factoryAdmission: values.has('factory-admission'),
    factoryPathChecks: values.has('factory-path-checks'),
    factoryWorker: values.has('factory-worker'),
    factoryOutboxWorker: values.has('factory-outbox-worker'),
    factoryOutboxBaseline: values.has('factory-outbox-baseline'),
    arenaOnly: values.has('arena-only'),
    arenaOutboxWorker: values.has('arena-outbox-worker'),
    arenaOutboxOnly: values.has('arena-outbox-only'),
    arenaOutboxBaseline: values.has('arena-outbox-baseline'),
    arenaAuthority: values.has('arena-authority'),
    arenaCluster: values.has('arena-cluster'),
    arenaAdmission: values.has('arena-admission'),
    arenaQueryViews: values.has('arena-query-views'),
    relayIngress: values.has('relay-ingress'),
    relaySubmissions: values.has('relay-submissions'),
    relayPathChecks: values.has('relay-path-checks'),
    protocolTasks: values.has('protocol-tasks'),
    protocolOutboxWorker: values.has('protocol-outbox-worker'),
    protocolOutboxOnly: values.has('protocol-outbox-only'),
    protocolOutboxBaseline: values.has('protocol-outbox-baseline'),
    protocolStorageFaults: values.has('protocol-storage-faults'),
    protocolCheckpointFaults: values.has('protocol-checkpoint-faults'),
    protocolClockSkew: values.has('protocol-clock-skew'),
    protocolReceiptState: values.has('protocol-receipt-state'),
    protocolRequestBinding: values.has('protocol-request-binding'),
    protocolPlayerWorker: values.has('protocol-player-worker'),
    etcd: values.has('etcd') ? resolve(values.get('etcd')) : null,
    reuseDirectory: values.has('reuse-directory'),
    playerStateFaults: values.has('player-state-faults'),
    factoryStateFaults: values.has('factory-state-faults')
  }
}

const options = parseArguments(process.argv.slice(2))
if (options.detach) {
  const workerPid = await launchDetachedWorker(process.execPath, process.argv[1],
    detachedWorkerArguments(process.argv.slice(2)), process.cwd())
  console.log(JSON.stringify({ worker_pid: workerPid, result: options.result }))
  process.exit(0)
}
let arenaTestCluster
const startedAt = Date.now()
const result = {
  phase: `${options.arenaOnly ? 'P8 arena' : options.factoryOnly ? 'P6 factory' : 'P4 protocol'} ${options.kind} and Velocity relay`,
  kind: options.kind,
  requested_proxy_build: 'Velocity 3.5.1 build 615',
  benchmark_script_sha256: null,
  server_jar_sha256: null,
  backend_jar_sha256: null,
  velocity_jar_sha256: null,
  plugin_jar_sha256: null,
  runtime_environment: {
    os: `${process.platform} ${process.getSystemVersion?.() ?? ''}`.trim(),
    java_processes_at_start: [],
    java_processes_started_during_run: [],
    java_process_probe_errors: []
  },
  scope: 'Functional cross-server relay test only; concurrent Java workloads are recorded and no performance result is inferred. '
    + 'Offline clients are not human acceptance. Optional storage faults use directory write/search denial and SIGKILL of the owned target JVM, not machine power loss.',
  servers: {},
  intentional_restarts: [],
  clients: {},
  checks: {},
  passed: false
}
const MINIMUM_FREE_BYTES = (options.reuseDirectory ? 64 : options.backendJar ? 256 : 1536) * 1024 * 1024

const children = new Map()
const bots = []
const knownJavaPids = new Set()
const processRuns = new Map()
let processMonitor = null

function sha256(path) {
  return createHash('sha256').update(readFileSync(path)).digest('hex')
}

function sleep(milliseconds) {
  return new Promise(resolvePromise => setTimeout(resolvePromise, milliseconds))
}

function waitFor(predicate, timeoutMilliseconds, label) {
  const started = Date.now()
  return new Promise((resolvePromise, reject) => {
    const poll = () => {
      try {
        if (predicate()) return resolvePromise()
        for (const [name, child] of children) {
          if (child.spawnError) throw new Error(`${name} could not start: ${child.spawnError.message}`)
          if (child.exitCode !== null) throw new Error(`${name} exited before ${label} with code ${child.exitCode}`)
        }
        if (Date.now() - started >= timeoutMilliseconds) throw new Error(`Timed out waiting for ${label}`)
        setTimeout(poll, 100)
      } catch (failure) {
        reject(failure)
      }
    }
    poll()
  })
}

function listJavaProcesses() {
  const output = execFileSync(options.jcmd, ['-l'], { encoding: 'utf8', timeout: 15_000, windowsHide: true })
  return parseJvmProcessList(output)
}

function observeJavaProcesses() {
  try {
    const current = listJavaProcesses()
    const newlyObserved = findNewJavaProcesses(current, [...knownJavaPids])
    const observedAt = new Date().toISOString()
    result.runtime_environment.java_processes_started_during_run.push(...newlyObserved.map(process => ({
      pid: process.pid,
      jvm: process.description,
      first_observed_at: observedAt
    })))
    for (const process of newlyObserved) knownJavaPids.add(process.pid)
  } catch (failure) {
    result.runtime_environment.java_process_probe_errors.push({
      observed_at: new Date().toISOString(),
      reason: failure.message
    })
  }
}

function requireEmptyDirectory(path) {
  if (existsSync(path) && readdirSync(path).length > 0)
    throw new Error(`The proxy test directory must be empty: ${path}`)
  mkdirSync(path, { recursive: true })
}

async function requirePortAvailable(port) {
  await new Promise((resolvePromise, reject) => {
    const socket = net.createServer()
    socket.once('error', reject)
    socket.listen(port, '127.0.0.1', () => socket.close(resolvePromise))
  }).catch(() => {
    throw new Error(`Proxy test port ${port} is already in use`)
  })
}

function replaceExactlyOnce(value, search, replacement, label) {
  const index = value.indexOf(search)
  if (index < 0 || value.indexOf(search, index + search.length) >= 0)
    throw new Error(`Could not locate one ${label} setting in the Paper default configuration`)
  return value.slice(0, index) + replacement + value.slice(index + search.length)
}

function prepareBackend(serverId, peerId, port, relaySecret) {
  const directory = join(options.directory, serverId)
  const plugins = join(directory, 'plugins')
  const pluginData = join(plugins, 'StarGenesis')
  const configDirectory = join(directory, 'config')
  mkdirSync(plugins, { recursive: true })
  mkdirSync(configDirectory, { recursive: true })
  if (!options.backendJar) {
    for (const name of ['cache', 'libraries', 'versions'])
      cpSync(join(options.runtimeDirectory, name), join(directory, name), { recursive: true })
  }
  copyFileSync(join(options.runtimeDirectory, 'config', 'paper-global.yml'),
    join(configDirectory, 'paper-global.yml'))
  if (options.kind === 'folia')
    writeFileSync(join(configDirectory, 'folia-global.yml'), '_version: 1\nthreaded-regions:\n  threads: 2\n')
  copyFileSync(options.pluginJar, join(plugins, 'StarGenesis.jar'))
  if ((options.protocolPlayerWorker || options.protocolReceiptState || options.protocolRequestBinding) && serverId === 'hub_b')
    copyFileSync(result.protocol_player_fixture.path, join(plugins, 'SgProtocolPlayerFixture.jar'))
  if (options.arenaOutboxWorker)
    copyFileSync(result.arena_outbox_fixture.path, join(plugins, 'SgArenaOutboxFixture.jar'))
  if (options.protocolOutboxWorker && serverId === 'hub_a')
    copyFileSync(result.protocol_outbox_fixture.path, join(plugins, 'SgProtocolOutboxFixture.jar'))
  if (options.factoryOutboxWorker)
    copyFileSync(result.factory_outbox_fixture.path, join(plugins, 'SgFactoryOutboxFixture.jar'))
  if (options.factoryWorker && serverId === 'hub_b')
    copyFileSync(result.factory_worker_fixture.path, join(plugins, 'SgFactoryWorkerFixture.jar'))
  if (options.arenaAdmission || options.arenaQueryViews || options.factoryOnly || options.factoryAdmission || options.relayIngress || options.relaySubmissions || options.protocolTasks || options.relayPathChecks || options.protocolRequestBinding || options.peerResponseBinding)
    copyFileSync(join(options.directory, 'SgArenaInputFixture.jar'), join(plugins, 'SgArenaInputFixture.jar'))
  mkdirSync(pluginData, { recursive: true })
  const defaultPluginConfig = readFileSync('stargenesis-paper/src/main/resources/config.yml', 'utf8')
    .replace(/\r\n/g, '\n')
  const defaultRelay = [
    'protocol-relay:',
    '  enabled: false',
    "  server-id: ''",
    '  peers: {}',
    ''
  ].join('\n')
  const enabledRelay = [
    'protocol-relay:',
    '  enabled: true',
    `  server-id: '${serverId}'`,
    '  peers:',
    `    ${peerId}: "${relaySecret}"`,
    ''
  ].join('\n')
  let pluginConfig = replaceExactlyOnce(defaultPluginConfig, defaultRelay, enabledRelay, 'protocol-relay')
  if (options.factoryOnly)
    pluginConfig = replaceExactlyOnce(pluginConfig, 'factory-relay:\n  enabled: false',
      'factory-relay:\n  enabled: true', 'factory-relay')
  if (options.arenaOnly)
    pluginConfig = replaceExactlyOnce(pluginConfig, 'arena-relay:\n  enabled: false',
      'arena-relay:\n  enabled: true', 'arena-relay')
  if (options.arenaAuthority)
    pluginConfig = replaceExactlyOnce(pluginConfig, "  authority-server: ''", "  authority-server: 'hub_b'", 'arena authority')
  if (options.arenaCluster)
    pluginConfig = pluginConfig.slice(0, pluginConfig.indexOf('arena-cluster:')) + arenaTestCluster.config(serverId)
  writeFileSync(join(pluginData, 'config.yml'), pluginConfig)
  writeFileSync(join(directory, 'eula.txt'), 'eula=true\n')
  writeFileSync(join(directory, 'server.properties'), [
    'server-ip=127.0.0.1', `server-port=${port}`, 'online-mode=false', 'enable-rcon=false',
    'view-distance=2', 'simulation-distance=2', 'spawn-protection=0', 'max-players=8',
    'level-type=minecraft:flat', 'generate-structures=false', 'max-tick-time=60000',
    'generator-settings={"layers":[{"block":"minecraft:bedrock","height":1}],"biome":"minecraft:plains"}', ''
  ].join('\n'))
  const spigotTemplate = readFileSync(join(options.runtimeDirectory, 'spigot.yml'), 'utf8')
  writeFileSync(join(directory, 'spigot.yml'),
    replaceExactlyOnce(spigotTemplate, '  bungeecord: false', '  bungeecord: true', 'bungeecord'))
  return directory
}

function prepareVelocity(directory, secret) {
  mkdirSync(directory, { recursive: true })
  writeFileSync(join(directory, 'forwarding.secret'), `${secret}\n`)
  writeFileSync(join(directory, 'velocity.toml'), [
    'config-version = "2.8"',
    `bind = "127.0.0.1:${options.proxyPort}"`,
    'motd = "StarGenesis P4 protocol relay test"',
    'show-max-players = 8',
    'online-mode = false',
    'force-key-authentication = false',
    'prevent-client-proxy-connections = false',
    'player-info-forwarding-mode = "LEGACY"',
    'forwarding-secret-file = "forwarding.secret"',
    'announce-forge = false',
    'kick-existing-players = false',
    'ping-passthrough = "DISABLED"',
    'sample-players-in-ping = false',
    'enable-player-address-logging = false',
    '',
    '[servers]',
    `hub_a = "127.0.0.1:${options.serverAPort}"`,
    `hub_b = "127.0.0.1:${options.serverBPort}"`,
    'try = ["hub_a"]',
    '',
    '[forced-hosts]',
    '"localhost" = ["hub_a"]',
    '"127.0.0.1" = ["hub_b"]',
    '',
    '[advanced]',
    'bungee-plugin-message-channel = true',
    '',
    '[query]',
    'enabled = false',
    `port = ${options.proxyPort}`,
    'map = "Velocity"',
    'show-plugins = false',
    ''
  ].join('\n'))
}

function launchProcess(name, jar, workingDirectory, heap, processorCount = 2, arguments_ = ['--nogui']) {
  const run = (processRuns.get(name) ?? 0) + 1
  processRuns.set(name, run)
  const logPath = join(options.directory, `${name}-${startedAt}-${run}.log`)
  writeFileSync(logPath, '')
  const entryPoint = name !== 'velocity' && options.backendJar
    ? ['-cp', [options.backendJar, ...libraryJars(join(options.runtimeDirectory, 'libraries'))].join(delimiter),
      'org.bukkit.craftbukkit.Main']
    : ['-jar', jar]
  const child = spawn(options.java, [
    `-Xms128M`, `-Xmx${heap}`, `-XX:ActiveProcessorCount=${processorCount}`,
    '-XX:+UseG1GC', ...entryPoint, ...arguments_
  ], { cwd: workingDirectory, stdio: ['pipe', 'pipe', 'pipe'], windowsHide: true })
  const record = { name, pid: child.pid ?? null, logPath, output: '', spawnError: null }
  child.stdout.setEncoding('utf8')
  child.stderr.setEncoding('utf8')
  const append = chunk => {
    record.output += chunk
    appendFileSync(logPath, chunk)
  }
  child.stdout.on('data', append)
  child.stderr.on('data', append)
  child.once('error', error => { record.spawnError = error })
  child.once('exit', (code, signal) => {
    record.exit_code = code
    record.signal = signal
  })
  children.set(name, child)
  if (child.pid !== undefined) knownJavaPids.add(child.pid)
  result.servers[name] = record
  return child
}

function waitForMessage(bot, predicate, label, timeoutMilliseconds = 20_000) {
  const responses = []
  return new Promise((resolvePromise, reject) => {
    const timer = setTimeout(() => {
      bot.removeListener('messagestr', listener)
      reject(new Error(`Timed out waiting for ${bot.username} ${label}; received=${JSON.stringify(responses)}`))
    }, timeoutMilliseconds)
    const listener = message => {
      responses.push(message)
      if (!predicate(message)) return
      clearTimeout(timer)
      bot.removeListener('messagestr', listener)
      resolvePromise(message)
    }
    bot.on('messagestr', listener)
  })
}

function waitForWindow(bot, label) {
  return new Promise((resolvePromise, reject) => {
    const timer = setTimeout(() => {
      bot.removeListener('windowOpen', listener)
      reject(new Error(`Timed out waiting for ${bot.username} ${label}`))
    }, 20_000)
    const listener = window => {
      clearTimeout(timer)
      resolvePromise(window)
    }
    bot.once('windowOpen', listener)
  })
}

let previousConnectionAt = 0

async function connectBot(username, host, messageListener) {
  const connectionDelay = 4_500 - (Date.now() - previousConnectionAt)
  if (connectionDelay > 0) await sleep(connectionDelay)
  previousConnectionAt = Date.now()
  const bot = createBot({ host, port: options.proxyPort, username, auth: 'offline', version: '1.21.11' })
  // Durable replies can arrive before spawn resolves; reconnect scenarios must observe them now.
  if (messageListener) bot.on('messagestr', messageListener)
  const diagnostics = { username, host, uuid: offlinePlayerUuid(username), messages: [], events: [] }
  botDiagnostics.set(bot, diagnostics)
  bot.on('messagestr', message => {
    diagnostics.messages.push(String(message).slice(0, 300))
    if (diagnostics.messages.length > 30) diagnostics.messages.shift()
  })
  bot.on('end', reason => diagnostics.events.push({ event: 'end', reason: String(reason ?? '') }))
  bot.on('kicked', reason => diagnostics.events.push({ event: 'kicked', reason: String(reason) }))
  bot.on('error', error => diagnostics.events.push({ event: 'error', message: error.message }))
  bots.push(bot)
  result.clients[username] = diagnostics
  return new Promise((resolvePromise, reject) => {
    const timer = setTimeout(() => reject(new Error(`${username} did not join through Velocity`)), 45_000)
    bot.once('spawn', () => {
      clearTimeout(timer)
      resolvePromise(bot)
    })
    bot.once('kicked', reason => {
      clearTimeout(timer)
      reject(new Error(`${username} was kicked: ${reason}`))
    })
  })
}

const botDiagnostics = new WeakMap()

async function equipStarterProtocol(bot) {
  const opened = waitForWindow(bot, 'protocol chip menu')
  bot.chat('/genesis protocol')
  await opened
  if ((bot.currentWindow?.slots.length ?? 0) < 27)
    throw new Error(`${bot.username} opened an incomplete protocol menu with ${bot.currentWindow?.slots.length ?? 0} slots`)
  const unlocked = waitForMessage(bot, message => message.includes('已解锁公开入门协议芯片'), 'starter chip unlock')
  await bot.clickWindow(15, 0, 0)
  await unlocked
  const equipped = waitForMessage(bot, message => message.includes('已装备协议芯片'), 'starter chip equip')
  await bot.clickWindow(15, 0, 0)
  await equipped
  bot.closeWindow(bot.currentWindow)
}

function waitForChildText(text, label, timeoutMilliseconds = 180_000) {
  const record = result.servers[label]
  return waitFor(() => record.output.includes(text), timeoutMilliseconds, `${label} ${text}`)
}

async function stopProcess(name, commands) {
  const child = children.get(name)
  if (!child || child.exitCode !== null) return
  for (const command of commands) {
    if (child.stdin && !child.stdin.destroyed) child.stdin.write(`${command}\n`)
    const stopped = await new Promise(resolvePromise => {
      const exited = () => {
        clearTimeout(timer)
        resolvePromise(true)
      }
      const timer = setTimeout(() => {
        child.removeListener('exit', exited)
        resolvePromise(false)
      }, 45_000)
      child.once('exit', exited)
    })
    if (stopped) return
  }
  child.kill()
  await Promise.race([
    new Promise(resolvePromise => child.once('exit', () => resolvePromise(true))),
    sleep(10_000)
  ])
}

async function inboxMessages(bot) {
  const opened = waitForWindow(bot, 'protocol inbox')
  bot.chat('/genesis protocol inbox')
  await opened
  await waitFor(() => bot.currentWindow?.slots[49] != null, 20_000, 'protocol inbox contents')
  const messages = bot.currentWindow.slots.slice(0, 45).filter(item => item?.name === 'paper')
    .map(inventoryItemText)
  bot.closeWindow(bot.currentWindow)
  return messages
}

async function commandReply(bot, command, expected) {
  const response = waitForMessage(bot, message => message.includes(expected), command)
  bot.chat(command)
  return response
}

async function factoryRelayCommand(bot, arguments_, expected, outbox) {
  // Re-enable after a target restart as well; the console acknowledgement precedes this command.
  const observerStart = result.servers.hub_b.output.length
  children.get('hub_b').stdin.write('peerresponseobserve\n')
  await waitFor(() => result.servers.hub_b.output.slice(observerStart).includes('SGPEER observing packets'),
    5000, 'factory request observer')
  const observedFrom = result.servers.hub_b.output.length
  const response = waitForMessage(bot, message => message.includes(expected), arguments_)
  const queued = waitForMessage(bot, message => message.includes('跨服工厂请求已持久排队'), 'factory request identity')
    .then(async message => {
      const id = message.match(/requestId=([0-9a-f-]{36})/)?.[1]
      if (!id) throw new Error('Missing factory relay request ID')
      const path = join(outbox, `${id}.bin`)
      let packet
      await waitFor(() => (packet = capturedFactoryRequest(result.servers.hub_b.output.slice(observedFrom), id)) != null,
        5000, 'original factory wire request')
      return { path, packet }
    })
  bot.chat(`/genesis factory remote hub_b ${arguments_}`)
  const [, request] = await Promise.all([response, queued])
  if (existsSync(request.path)) throw new Error('Acknowledged factory request is still in the outbox')
  return request
}

async function testRelaySubmissions(source, target, command) {
  const actor = offlinePlayerUuid(source.username), other = offlinePlayerUuid(target.username)
  async function control(verb, arguments_ = actor) {
    const start = result.servers.hub_a.output.length
    children.get('hub_a').stdin.write(`relaysubmission ${verb} ${arguments_}\n`)
    await waitFor(() => result.servers.hub_a.output.slice(start).includes(`SGSUBMISSION ${verb} |`),
      5_000, `relay submission ${verb}`)
    return result.servers.hub_a.output.slice(start)
  }
  const flood = await control('flood', `${actor} ${other}`)
  if (!flood.includes('firstPending 4 | totalPending 5 | rejected 1996 | executed 0'))
    throw new Error(`Unexpected submission admission: ${flood}`)
  result.checks.submission_flood_bounded_before_global_scheduling = true
  await waitFor(() => result.servers.hub_a.output.includes('SGSUBMISSION drained | pending 0 | executed 5'),
    5_000, 'submission drain')
  result.checks.submission_other_actor_admitted_and_all_permits_released = true
  await sleep(1_200)
  const data = join(options.directory, 'hub_a', 'plugins', 'StarGenesis')
  const snapshot = () => Object.fromEntries(['protocol-relay', 'factory-relay', 'arena-relay'].map(name => {
    const path = join(data, name, 'outbox')
    return [name, existsSync(path) ? Object.fromEntries(readdirSync(path).sort().map(file => [file, sha256(join(path, file))])) : {}]
  }))
  const before = snapshot()
  if (!(await control('hold')).includes('pending 4')) throw new Error('Submission quota was not held')
  try {
    await commandReply(source, command, '跨服请求过于频繁或队列繁忙，未进入发件箱')
    result.checks.submission_real_command_rejected_before_persistence = JSON.stringify(before) === JSON.stringify(snapshot())
    if (!result.checks.submission_real_command_rejected_before_persistence)
      throw new Error('Rejected command changed a relay outbox')
  } finally {
    if (!(await control('release')).includes('pending 0')) throw new Error('Submission quota was not released')
  }
  await sleep(1_200)
  result.checks.submission_capacity_released_for_normal_relay = true
  result.submission_admission = { actor_id: actor, other_actor_id: other, attempts: 2000,
    first_actor_pending: 4, total_pending_with_other_actor: 5, rejected: 1996, executed_after_drain: 5,
    rejected_command: command, outboxes_before: before, outboxes_after: snapshot() }
}

async function testProtocolTasks(source, target, sourceDirectory, targetDirectory) {
  const local = await connectBot('SgProtocolLocal', '127.0.0.1')
  await equipStarterProtocol(local)
  const sender = offlinePlayerUuid(source.username), recipient = offlinePlayerUuid(target.username)
  const localId = offlinePlayerUuid(local.username)
  const checkpoint = join(targetDirectory, 'plugins', 'StarGenesis', 'player-state', recipient, 'protocol-inbox.state')
  const outbox = join(sourceDirectory, 'plugins', 'StarGenesis', 'protocol-relay', 'outbox')
  const admission = { sender_id: sender, recipient_id: recipient, local_sender_id: localId, floods: [], packets: [], checkpoints: {} }
  result.protocol_task_admission = admission
  const snapshots = join(options.directory, 'protocol-task-checkpoints')
  mkdirSync(snapshots)
  function snapshot(name) {
    copyFileSync(checkpoint, join(snapshots, `${name}.state`))
    admission.checkpoints[name] = sha256(checkpoint)
  }
  snapshot('initial')
  async function control(server, gate, verb, actor, other = '') {
    const start = result.servers[server].output.length
    children.get(server).stdin.write(`protocoltasks ${gate} ${verb} ${actor} ${other}\n`)
    await waitFor(() => result.servers[server].output.slice(start).includes(`SGPROTOCOL ${gate} ${verb} |`),
      5_000, `${server} protocol ${gate} ${verb}`)
    return result.servers[server].output.slice(start)
  }
  for (const [gate, limit] of [['submissions', 4], ['recipients', 4], ['forwarding', 16], ['notifications', 16]]) {
    const output = await control('hub_b', gate, 'flood', localId, recipient)
    await waitFor(() => result.servers.hub_b.output.includes(`SGPROTOCOL ${gate} drained | pending 0 | executed ${limit + 1}`),
      5_000, `${gate} fixture drain`)
    if (!output.includes(`firstPending ${limit} | totalPending ${limit + 1} | rejected ${2000 - limit} | executed 0`))
      throw new Error(`Unexpected ${gate} flood result: ${output}`)
    result.checks[`protocol_${gate}_flood_bounded_and_other_player_admitted`] = true
    admission.floods.push({ gate, attempts: 2000, first_pending: limit, total_pending: limit + 1,
      rejected: 2000 - limit, executed: limit + 1 })
    await sleep(2_100)
  }
  snapshot('after_floods')
  result.checks.protocol_task_floods_change_no_inbox_or_receipts = admission.checkpoints.initial === admission.checkpoints.after_floods
  if (!result.checks.protocol_task_floods_change_no_inbox_or_receipts) throw new Error('Diagnostic floods changed the target inbox')
  for (const [gate, actor] of [['submissions', localId], ['recipients', recipient]]) {
    const before = sha256(checkpoint)
    await control('hub_b', gate, 'hold', actor)
    try {
      await commandReply(local, `/genesis protocol send ${target.username} 45`, '协议请求过于频繁或队列繁忙')
      result.checks[`protocol_local_${gate}_rejection_changes_no_inbox`] = sha256(checkpoint) === before
      if (!result.checks[`protocol_local_${gate}_rejection_changes_no_inbox`]) throw new Error('Rejected local send changed the inbox')
    } finally { await control('hub_b', gate, 'release', actor) }
    await sleep(1_200)
  }
  snapshot('after_local_rejections')
  const received = waitForMessage(target, message => message.includes('收件箱新增 1 条协议消息'), 'bounded local delivery')
  await commandReply(local, `/genesis protocol send ${target.username} 45`, '消息已排队，等待收件箱保存')
  await received
  const localInbox = await inboxMessages(target)
  result.checks.protocol_local_delivery_after_release_exactly_once = localInbox.length === 1
    && localInbox[0].includes(`来自 ${local.username}`) && localInbox[0].includes('sequence=2:45')
  if (!result.checks.protocol_local_delivery_after_release_exactly_once) throw new Error('Local delivery did not commit exactly once')
  snapshot('local_committed')
  await commandReply(target, '/genesis protocol inbox clear', '协议收件箱已清空')
  snapshot('local_cleared')

  async function pending(sequence) {
    await commandReply(source, `/genesis protocol relay hub_b ${recipient} ${sequence}`, '跨服协议消息已进入持久发件箱')
    const files = readdirSync(outbox).filter(name => name.endsWith('.bin'))
    if (files.length !== 1) throw new Error(`Expected one retained packet, found ${files.length}`)
    const path = join(outbox, files[0]), packet = readFileSync(path)
    admission.packets.push({ sequence, message_id: basename(path, '.bin'), encoded: packet.toString('base64'), sha256: sha256(path) })
    return { path, packet }
  }
  const beforeRecipient = sha256(checkpoint), offset = result.servers.hub_b.output.length
  await control('hub_b', 'recipients', 'hold', recipient)
  let request, recipientAck
  const replies = [], listener = message => replies.push(message)
  source.on('messagestr', listener)
  try {
    request = await pending(46)
    await waitFor(() => (result.servers.hub_b.output.slice(offset)
      .match(/Dropped protocol message before recipient scheduling/g) ?? []).length >= 2, 24_000, 'signed retries rejected by recipient capacity')
    result.checks.protocol_recipient_overload_retains_original_packet = existsSync(request.path)
      && readFileSync(request.path).equals(request.packet)
    result.checks.protocol_recipient_overload_changes_no_inbox_or_receipts = sha256(checkpoint) === beforeRecipient
    result.checks.protocol_recipient_overload_sends_no_terminal_ack = !replies.some(text =>
      text.includes('跨服协议消息已写入目标收件箱') || text.includes('目标服务器拒绝了跨服协议消息'))
    if (!result.checks.protocol_recipient_overload_retains_original_packet
      || !result.checks.protocol_recipient_overload_changes_no_inbox_or_receipts
      || !result.checks.protocol_recipient_overload_sends_no_terminal_ack) throw new Error('Recipient overload lost a retryable message')
    snapshot('recipient_blocked')
    const otherAck = waitForMessage(source, text => text.includes('跨服协议消息已写入目标收件箱'), 'other recipient acknowledgement')
    source.chat(`/genesis protocol relay hub_b ${localId} 48`)
    await otherAck
    const otherInbox = await inboxMessages(local)
    result.checks.protocol_other_recipient_can_receive_during_overload = otherInbox.length === 1 && otherInbox[0].includes('sequence=2:48')
    if (!result.checks.protocol_other_recipient_can_receive_during_overload) throw new Error('Other recipient could not receive')
    await commandReply(local, '/genesis protocol inbox clear', '协议收件箱已清空')
    recipientAck = waitForMessage(source, text => text.includes('跨服协议消息已写入目标收件箱'), 'recipient admission recovery')
  } finally {
    source.removeListener('messagestr', listener)
    await control('hub_b', 'recipients', 'release', recipient)
  }
  await recipientAck
  let messages = await inboxMessages(target)
  result.checks.protocol_original_recipient_packet_delivered_once = messages.length === 1 && messages[0].includes('sequence=2:46')
    && !existsSync(request.path)
  if (!result.checks.protocol_original_recipient_packet_delivered_once) throw new Error('Recipient retry failed to commit once')
  snapshot('recipient_committed')
  await commandReply(target, '/genesis protocol inbox clear', '协议收件箱已清空')
  snapshot('recipient_cleared')
  const replay = waitForMessage(source, text => text.includes('跨服协议消息已写入目标收件箱'), 'bounded recipient replay acknowledgement')
  writeFileSync(request.path, request.packet)
  await replay
  result.checks.protocol_cleared_inbox_stays_empty_after_admission_retry_replay = (await inboxMessages(target)).length === 0
    && !existsSync(request.path)
  if (!result.checks.protocol_cleared_inbox_stays_empty_after_admission_retry_replay) throw new Error('Admission retry resurrected a cleared message')
  snapshot('recipient_replayed')

  const beforeCarrier = sha256(checkpoint)
  await control('hub_a', 'forwarding', 'hold', sender)
  let carried, carrierAck
  try {
    carried = await pending(47)
    await sleep(6_200)
    result.checks.protocol_carrier_overload_retains_original_packet = existsSync(carried.path)
      && readFileSync(carried.path).equals(carried.packet)
    result.checks.protocol_carrier_overload_changes_no_target_inbox = sha256(checkpoint) === beforeCarrier
    if (!result.checks.protocol_carrier_overload_retains_original_packet
      || !result.checks.protocol_carrier_overload_changes_no_target_inbox) throw new Error('Carrier overload lost a message or bypassed its queue')
    snapshot('carrier_blocked')
    carrierAck = waitForMessage(source, text => text.includes('跨服协议消息已写入目标收件箱'), 'carrier admission recovery')
  } finally { await control('hub_a', 'forwarding', 'release', sender) }
  await carrierAck
  messages = await inboxMessages(target)
  result.checks.protocol_carrier_release_delivers_original_packet_once = messages.length === 1
    && messages[0].includes('sequence=2:47') && !existsSync(carried.path)
  if (!result.checks.protocol_carrier_release_delivers_original_packet_once) throw new Error('Carrier recovery did not commit once')
  snapshot('carrier_committed')
  await commandReply(target, '/genesis protocol inbox clear', '协议收件箱已清空')
  snapshot('final_cleared')
  if (options.protocolStorageFaults) {
    // A trusted console fixture resends the exact captured packet through the real carrier.
    // This lets a real target acknowledgement arrive while the source outbox is unreadable.
    const faults = [], replies = [], listener = text => replies.push(text)
    const storage = { faults, snapshots: {} }
    result.protocol_storage_access = storage
    await control('hub_a', 'forwarding', 'hold', sender)
    let held = true, original
    source.on('messagestr', listener)
    try {
      original = await pending(49)
      storage.message_id = basename(original.path, '.bin')
      storage.packet = original.packet.toString('base64')
      storage.packet_sha256 = sha256(original.path)
      for (const [name, path, faultMode] of [
        ['outbox-directory', outbox, 0o600],
        ['packet-file', original.path, 0o000],
        ['relay-directory', dirname(outbox), 0o600]
      ]) {
        const mode = statSync(path).mode & 0o777
        const before = sha256(checkpoint), offset = result.servers.hub_a.output.length
        const replyOffset = replies.length
        chmodSync(path, faultMode)
        try {
          let denied = false
          try { readFileSync(original.path) } catch (error) { denied = error.code === 'EACCES' }
          if (!denied) throw new Error(`Host did not enforce ${name} read fault`)
          await control('hub_a', 'forwarding', 'release', sender); held = false
          children.get('hub_a').stdin.write(`protocoloutboxsend hub_b ${storage.packet}\n`)
          await waitFor(() => result.servers.hub_a.output.slice(offset)
            .includes('SGPROTOCOL outbox retransmit | scheduled true'), 5_000, `${name} wire retransmission`)
          await waitFor(() => result.servers.hub_a.output.slice(offset)
            .includes('Could not acknowledge cross-server protocol packet:'), 8_000, `${name} acknowledgement read rejection`)
          await waitFor(() => result.servers.hub_a.output.slice(offset)
            .includes('Could not read cross-server protocol outbox:'), 8_000, `${name} dispatch read rejection`)
          const inbox = await inboxMessages(target)
          const after = sha256(checkpoint)
          const unchangedAfterFirstDelivery = name === 'outbox-directory' ? after !== before : after === before
          const noReply = !replies.slice(replyOffset).some(text => text.includes('跨服协议消息已写入目标收件箱')
            || text.includes('目标服务器拒绝了跨服协议消息'))
          if (inbox.length !== 1 || !inbox[0].includes('sequence=2:49') || !unchangedAfterFirstDelivery || !noReply)
            throw new Error(`${name} produced duplicate delivery, unexpected state or a terminal reply`)
          faults.push({ name, mode: faultMode.toString(8), target_before: before, target_after: after,
            target_messages: inbox.length, no_terminal_reply: noReply,
            acknowledgement_read_rejected: true, dispatch_read_rejected: true })
          snapshot(`storage_${name}_blocked`)
          storage.snapshots[name] = after
          result.checks[`protocol_${name}_reports_read_failure_without_terminal_reply`] = true
          // Prevent an automatic dispatch from deleting the request before its bytes are checked.
          await control('hub_a', 'forwarding', 'hold', sender); held = true
        } finally { chmodSync(path, mode) }
        if (!readFileSync(original.path).equals(original.packet)) throw new Error(`${name} changed the original packet`)
        result.checks[`protocol_${name}_preserves_exact_packet`] = true
      }
      const ack = waitForMessage(source, text => text.includes('跨服协议消息已写入目标收件箱'), 'outbox access repair acknowledgement')
      await control('hub_a', 'forwarding', 'release', sender); held = false
      await ack
      const messages = await inboxMessages(target)
      result.checks.protocol_outbox_access_repair_acknowledges_once = messages.length === 1
        && messages[0].includes('sequence=2:49') && !existsSync(original.path)
      if (!result.checks.protocol_outbox_access_repair_acknowledges_once) throw new Error('Outbox repair did not preserve single delivery')
      snapshot('storage_repaired')
      await commandReply(target, '/genesis protocol inbox clear', '协议收件箱已清空')
      const cleared = sha256(checkpoint)
      snapshot('storage_cleared')
      const ackReplay = waitForMessage(source, text => text.includes('跨服协议消息已写入目标收件箱'), 'outbox access replay acknowledgement')
      writeFileSync(original.path, original.packet)
      await ackReplay
      result.checks.protocol_outbox_access_replay_preserves_cleared_inbox = (await inboxMessages(target)).length === 0
        && sha256(checkpoint) === cleared && !existsSync(original.path)
      if (!result.checks.protocol_outbox_access_replay_preserves_cleared_inbox) throw new Error('Outbox fault replay resurrected a message')
      snapshot('storage_replayed')
      storage.final_checkpoint = sha256(checkpoint)
    } finally {
      source.removeListener('messagestr', listener)
      if (held) await control('hub_a', 'forwarding', 'release', sender)
    }
  }
  local.quit('protocol task diagnostics complete')
}

async function testFactoryRelay(source, target, relaySecret) {
  const memberOne = await connectBot('SgFactoryOne', 'localhost')
  const memberTwo = await connectBot('SgFactoryTwo', 'localhost')
  const outsider = await connectBot('SgFactoryGuest', 'localhost')
  const members = [source, target, memberOne, memberTwo].map(bot => offlinePlayerUuid(bot.username))
  if (options.factoryPathChecks) {
    await testFactoryRosterPaths(target, members)
    await commandReply(target, '/genesis factory create', '四人虚拟工厂已创建并保存')
  } else await commandReply(target, `/genesis factory create ${members.join(' ')}`, '四人虚拟工厂已创建并保存')
  result.checks.four_client_factory_created = true
  const outbox = join(options.directory, 'hub_a', 'plugins', 'StarGenesis', 'factory-relay', 'outbox')
  const checkpoint = join(options.directory, 'hub_b', 'plugins', 'StarGenesis', 'factory-v1.checkpoint')
  if (options.relaySubmissions) await testRelaySubmissions(source, target, '/genesis factory remote hub_b status')
  await factoryRelayCommand(source, 'status', '虚拟工厂 factory-main', outbox)
  result.checks.remote_member_status = true
  const beforeUnauthorized = sha256(checkpoint)
  await factoryRelayCommand(outsider, 'advance 0 1', '玩家不属于此服务器的工厂四人名册', outbox)
  result.checks.non_member_rejected_without_mutation = sha256(checkpoint) === beforeUnauthorized
  if (options.relayPathChecks) await testRelayOutboxPaths({ options, result, children, source,
    sourceClients: [source, memberOne, memberTwo, outsider], domain: 'factory', checkpoint,
    command: () => '/genesis factory remote hub_b status', queuedText: '跨服工厂请求已持久排队',
    terminal: text => text.includes('虚拟工厂 factory-main'), success: text => text.includes('虚拟工厂 factory-main'),
    waitFor, waitForMessage, commandReply })
  if (options.factoryPathChecks) await testFactoryStoragePaths(source, target, outbox, checkpoint)
  if (options.factoryAdmission) await testFactoryAdmission(source, target, outbox, checkpoint)
  else await factoryRelayCommand(source, 'station queue factory:frame 1 1', '生产任务已排入', outbox)
  await factoryRelayCommand(memberOne, 'advance 0 2', '当前 tick 2', outbox)
  const collection = await factoryRelayCommand(source, 'station collect 2 2', '已领取 2 个组件', outbox)
  await factoryRelayCommand(memberTwo, 'advance 2 1', '当前 tick 3', outbox)
  result.checks.remote_production_and_collection = true
  const beforeReplay = sha256(checkpoint)
  const acknowledgement = waitForMessage(source, message => message.includes('已领取 2 个组件'),
    'factory cached response after later tick')
  writeFileSync(collection.path, collection.packet)
  await acknowledgement
  result.checks.same_request_after_tick_change_preserves_checkpoint = sha256(checkpoint) === beforeReplay
  result.checks.replayed_factory_outbox_removed = !existsSync(collection.path)
  result.checks.factory_journal_completed = !existsSync(join(options.directory, 'hub_b', 'plugins',
    'StarGenesis', 'factory-relay', 'transaction-v1.checkpoint'))
  result.checks.remote_backend_has_no_factory_ledger = !existsSync(join(options.directory, 'hub_a',
    'plugins', 'StarGenesis', 'factory-v1.checkpoint'))
  if (options.peerResponseBinding) await testPeerResponseBinding({ options, result, children, source, relaySecret,
    domain: 'factory', checkpoint, waitFor, waitForMessage })
  if (options.factoryWorker) await testFactoryWorkerReplay(source, target, collection, checkpoint)
  if (options.factoryStateFaults) await testFactoryStateFaults(source, target, memberOne, outbox, checkpoint)
  if (options.factoryOutboxWorker) await testFactoryOutboxWorker({ options, result, children, source,
    sourceClients: [source, memberOne, memberTwo, outsider], collection, checkpoint, outbox,
    waitFor, waitForMessage, commandReply, factoryRelayCommand, connectBot,
    stopSource: async () => {
      const record = result.servers.hub_a
      await stopProcess('hub_a', ['stop'])
      result.factory_source_restarts = [{ pid: record.pid, exit_code: children.get('hub_a').exitCode,
        signal: children.get('hub_a').signalCode, log_file: basename(record.logPath), log_sha256: sha256(record.logPath) }]
      return record.output
    },
    startSource: async () => {
      launchProcess('hub_a', options.serverJar, join(options.directory, 'hub_a'), '512M')
      await waitForChildText('StarGenesis ready', 'hub_a')
    } })
}

async function testFactoryWorkerReplay(source, target, collection, checkpoint) {
  const receipt = join(dirname(checkpoint), 'factory-relay', 'inbox-v1.checkpoint')
  const ledgerBefore = sha256(checkpoint), receiptsBefore = sha256(receipt)
  const start = result.servers.hub_b.output.length
  const output = () => result.servers.hub_b.output.slice(start)
  const diagnostic = text => children.get('hub_b').stdin.write(`factoryworker ${text}\n`)
  diagnostic('arm cached-retry 5000 directory')
  await waitFor(() => output().includes('SGFACTORYWORKER ARMED cached-retry'), 5000, 'arm factory receipt test')
  diagnostic(`execute cached-read ${offlinePlayerUuid(target.username)} status`)
  await waitFor(() => output().includes('SGFACTORYWORKER HELD cached-retry'), 5000, 'hold factory storage monitor')
  const acknowledgement = waitForMessage(source, message => message.includes('已领取 2 个组件'), 'cached retry after slow factory storage')
  writeFileSync(collection.path, collection.packet)
  // Inject an additional captured, signed packet at the production receiver. The original outbox also
  // retries through Velocity; this marker proves the global receiver itself does not wait on storage.
  diagnostic(`receive cached-retry ${collection.packet.toString('base64')}`)
  diagnostic('heartbeat cached-retry')
  await waitFor(() => output().includes('SGFACTORYWORKER RECEIVED cached-retry')
    && output().includes('SGFACTORYWORKER HEARTBEAT cached-retry'), 10000, 'nonblocking cached receipt admission')
  factoryPathCheck('factory_cached_receiver_returns_during_storage', !output().includes('SGFACTORYWORKER RELEASED cached-retry'))
  factoryPathCheck('factory_cached_retry_retains_outbox_until_storage_finishes', existsSync(collection.path)
    && readFileSync(collection.path).equals(collection.packet))
  factoryPathCheck('factory_cached_retry_storage_off_global', output().includes(
    'SGFACTORYWORKER HELD cached-retry global=false thread=StarGenesis-factory-storage'))
  await acknowledgement
  await waitFor(() => output().includes('SGFACTORYWORKER REPLY cached-read'), 5000, 'global factory query reply')
  factoryPathCheck('factory_cached_retry_reply_returns_on_global', output().includes('SGFACTORYWORKER REPLY cached-read global=true'))
  factoryPathCheck('factory_cached_retry_preserves_ledger_and_receipt', sha256(checkpoint) === ledgerBefore && sha256(receipt) === receiptsBefore)
  factoryPathCheck('factory_cached_retry_clears_original_outbox', !existsSync(collection.path))
  result.factory_worker_replay = { request_id: basename(collection.path, '.bin'), packet_sha256: createHash('sha256').update(collection.packet).digest('hex'),
    checkpoint_sha256: ledgerBefore, receipt_sha256: receiptsBefore, storage_delay_ms: 5000 }
}

function factoryPathCheck(name, passed) {
  result.checks[name] = passed
  if (!passed) throw new Error(`Factory path check failed: ${name}`)
}

function factoryPathSnapshot(label, paths) {
  const directory = join(options.directory, 'factory-path-snapshots')
  mkdirSync(directory, { recursive: true })
  const records = {}
  for (const [name, path] of Object.entries(paths)) {
    const filename = `${label}-${name}.checkpoint`
    copyFileSync(path, join(directory, filename))
    records[name] = { file: `factory-path-snapshots/${filename}`, sha256: sha256(path) }
  }
  result.factory_path_snapshots ??= {}
  result.factory_path_snapshots[label] = records
}

async function withFactoryPathLink(path, dangling, operation) {
  const saved = `${path}.path-check-saved`
  renameSync(path, saved)
  try {
    symlinkSync(dangling ? `${basename(path)}.path-check-missing` : basename(saved), path)
    await operation(saved)
    if (!lstatSync(path).isSymbolicLink()) throw new Error('Factory operation replaced a path link')
  } finally {
    unlinkSync(path)
    renameSync(saved, path)
  }
}

async function testFactoryRosterPaths(target, members) {
  if (process.platform === 'win32') throw new Error('Factory path checks require POSIX symlinks')
  const path = join(options.directory, 'hub_b', 'plugins', 'StarGenesis', 'factory-organization-v1.checkpoint')
  await commandReply(target, '/genesis factory org create path_team', '组织 path_team 已创建')
  const before = sha256(path), member = members.find(id => id !== offlinePlayerUuid(target.username))
  factoryPathSnapshot('roster-before', { roster: path })
  for (const dangling of [false, true]) {
    await withFactoryPathLink(path, dangling, async saved => {
      await commandReply(target, `/genesis factory org add ${member}`, '等待持久化恢复')
      factoryPathCheck(`factory_roster_${dangling ? 'dangling' : 'readable'}_link_preserved`, sha256(saved) === before)
    })
  }
  for (const id of members.filter(id => id !== offlinePlayerUuid(target.username))) {
    await sleep(300)
    await commandReply(target, `/genesis factory org add ${id}`, '加入组织 path_team')
  }
  factoryPathSnapshot('roster-repaired', { roster: path })
  factoryPathCheck('factory_roster_repair_accepts_original_members', true)
}

async function testFactoryStoragePaths(source, target, outbox, checkpoint) {
  const data = dirname(checkpoint), relay = join(data, 'factory-relay')
  const receipt = join(relay, 'inbox-v1.checkpoint'), transaction = join(relay, 'transaction-v1.checkpoint')
  const before = sha256(checkpoint), receiptBefore = sha256(receipt)
  factoryPathSnapshot('paths-before', { factory: checkpoint, receipts: receipt })
  for (const dangling of [false, true]) {
    const suffix = dangling ? 'dangling' : 'readable'
    await withFactoryPathLink(checkpoint, dangling, async saved => {
      await sleep(300)
      await commandReply(target, '/genesis factory advance 0 1', '等待持久化恢复')
      factoryPathCheck(`factory_checkpoint_${suffix}_link_preserved`, sha256(saved) === before
        && sha256(receipt) === receiptBefore && !existsSync(transaction))
    })
    await withFactoryPathLink(relay, dangling, async saved => {
      await sleep(300)
      await commandReply(target, '/genesis factory advance 0 1', '等待持久化恢复')
      factoryPathCheck(`factory_relay_${suffix}_link_preserved`, sha256(checkpoint) === before
        && sha256(join(saved, 'inbox-v1.checkpoint')) === receiptBefore
        && !existsSync(join(saved, 'transaction-v1.checkpoint')))
    })
  }
  result.factory_path_requests = []
  for (const dangling of [false, true]) {
    const suffix = dangling ? 'dangling' : 'readable', originalReceipt = sha256(receipt)
    let request
    const replies = [], listener = message => replies.push(String(message))
    source.on('messagestr', listener)
    try {
      await withFactoryPathLink(receipt, dangling, async saved => {
        const start = result.servers.hub_b.output.length
        const queued = await commandReply(source, '/genesis factory remote hub_b status', '跨服工厂请求已持久排队')
        const id = queued.match(/requestId=([0-9a-f-]{36})/)?.[1]
        if (!id) throw new Error('Missing receipt fault request identity')
        const path = join(outbox, `${id}.bin`), packet = readFileSync(path)
        request = { request_id: id, path, packet, packet_sha256: sha256(path) }
        await waitFor(() => (result.servers.hub_b.output.slice(start)
          .match(/Relayed factory operation requires retry or recovery:/g) ?? []).length >= 2,
        20_000, 'two linked receipt retry failures')
        factoryPathCheck(`factory_receipt_${suffix}_link_retains_retry`, sha256(saved) === originalReceipt
          && sha256(checkpoint) === before && existsSync(transaction)
          && existsSync(path) && readFileSync(path).equals(packet)
          && !replies.some(message => message.includes('虚拟工厂 factory-main')))
        factoryPathSnapshot(`receipt-${suffix}-failed`, { factory: checkpoint, receipts: saved, transaction })
      })
      await waitForMessage(source, message => message.includes('虚拟工厂 factory-main'), 'linked receipt repair acknowledgement')
      factoryPathCheck(`factory_receipt_${suffix}_repair_commits_once`, !existsSync(request.path)
        && !existsSync(transaction) && sha256(checkpoint) === before)
      factoryPathSnapshot(`receipt-${suffix}-repaired`, { factory: checkpoint, receipts: receipt })
      const completed = sha256(receipt)
      const ack = waitForMessage(source, message => message.includes('虚拟工厂 factory-main'), 'linked receipt replay')
      writeFileSync(request.path, request.packet)
      await ack
      factoryPathCheck(`factory_receipt_${suffix}_replay_preserves_state`, !existsSync(request.path)
        && sha256(receipt) === completed && sha256(checkpoint) === before)
      result.factory_path_requests.push({ request_id: request.request_id, dangling,
        packet_base64: request.packet.toString('base64'), packet_sha256: request.packet_sha256,
        receipt_before: originalReceipt, receipt_after: completed })
    } finally { source.removeListener('messagestr', listener) }
  }
}

async function testFactoryAdmission(source, target, outbox, checkpoint) {
  const actor = offlinePlayerUuid(source.username), other = offlinePlayerUuid(target.username)
  async function control(verb, identity = actor) {
    const start = result.servers.hub_b.output.length
    children.get('hub_b').stdin.write(`factoryinputquota ${verb} ${identity}\n`)
    const expected = verb === 'flood' ? 'SGFACTORY flood |' : `SGFACTORY QUOTA ${identity} |`
    await waitFor(() => result.servers.hub_b.output.slice(start).includes(expected), 5_000, `factory quota ${verb}`)
    return result.servers.hub_b.output.slice(start)
  }
  // Ensure earlier legitimate commands have replenished their burst allowance.
  await sleep(2_100)
  const beforeFlood = sha256(checkpoint)
  const flood = await control('flood', `${actor} ${other}`)
  if (!flood.includes('firstPending 4 | totalPending 5 | rejected 1996 | completed 0'))
    throw new Error(`Unexpected factory admission result: ${flood}`)
  result.checks.factory_mixed_entries_bounded_before_scheduling = true
  await waitFor(() => result.servers.hub_b.output.includes('SGFACTORY drained | pending 0 | completed 5'),
    5_000, 'factory mixed-entry drain')
  result.checks.factory_other_actor_progress_and_release = sha256(checkpoint) === beforeFlood
  if (!result.checks.factory_other_actor_progress_and_release) throw new Error('Read-only flood changed the factory checkpoint')
  await sleep(1_200)
  const before = sha256(checkpoint)
  const receiptPath = join(dirname(checkpoint), 'factory-relay', 'inbox-v1.checkpoint')
  const receiptHash = sha256(receiptPath)
  const transactionPath = join(dirname(checkpoint), 'factory-relay', 'transaction-v1.checkpoint')
  const replies = []
  const record = message => replies.push(String(message))
  source.on('messagestr', record)
  let pendingPath, packet, firstSeen, secondSeen, completion
  if (!(await control('hold')).includes('HOLD 4')) throw new Error('Factory actor quota was not held')
  try {
    const heldAt = (await control('status')).match(/pending 4 \| seen (-?\d+)/)?.[1]
    if (!heldAt) throw new Error('Missing initial factory quota state')
    await commandReply(source, '/genesis factory remote hub_b station queue factory:frame 1 1', '跨服工厂请求已持久排队')
    const pending = readdirSync(outbox).filter(name => name.endsWith('.bin'))
    if (pending.length !== 1) throw new Error('Expected exactly one retained factory request')
    pendingPath = join(outbox, pending[0]); packet = readFileSync(pendingPath)
    const deadline = Date.now() + 5_000
    do {
      firstSeen = (await control('status')).match(/pending 4 \| seen (-?\d+)/)?.[1]
      if (firstSeen && BigInt(firstSeen) > BigInt(heldAt)) break
      await sleep(100)
    } while (Date.now() < deadline)
    if (!firstSeen || BigInt(firstSeen) <= BigInt(heldAt)) throw new Error('Original signed request did not reach held factory quota')
    await sleep(6_000)
    secondSeen = (await control('status')).match(/pending 4 \| seen (-?\d+)/)?.[1]
    if (!secondSeen || BigInt(secondSeen) <= BigInt(firstSeen)) throw new Error('Signed request did not retry against target quota')
    result.checks.factory_target_overload_retains_original_outbox = existsSync(pendingPath)
      && readFileSync(pendingPath).equals(packet)
    result.checks.factory_target_overload_changes_no_ledger_receipt_or_transaction = sha256(checkpoint) === before
      && sha256(receiptPath) === receiptHash && !existsSync(transactionPath)
    result.checks.factory_target_overload_has_no_terminal_reply = !replies.some(message => message.includes('生产任务已排入'))
    if (!result.checks.factory_target_overload_retains_original_outbox
      || !result.checks.factory_target_overload_changes_no_ledger_receipt_or_transaction
      || !result.checks.factory_target_overload_has_no_terminal_reply)
      throw new Error('Rejected factory request changed persistent state or received an acknowledgement')
    await commandReply(target, '/genesis factory status', '虚拟工厂 factory-main')
    result.checks.factory_target_other_member_can_query_during_overload = true
    if (!(await control('hold', other)).includes('HOLD 4')) throw new Error('Local member quota was not held')
    try {
      await commandReply(target, '/genesis factory advance 0 1', '工厂请求过于频繁或队列繁忙')
      await commandReply(target, '/genesis factory org menu', '工厂请求过于频繁或队列繁忙')
      result.checks.factory_local_command_and_menu_share_target_quota = sha256(checkpoint) === before
      if (!result.checks.factory_local_command_and_menu_share_target_quota) throw new Error('Rejected local command changed factory')
    } finally { await control('release', other) }
    const opened = waitForWindow(target, 'factory organization after quota release')
    target.chat('/genesis factory org menu')
    await opened
    target.closeWindow(target.currentWindow)
    result.checks.factory_menu_reopens_after_rejection = true
    completion = waitForMessage(source, message => message.includes('生产任务已排入'), 'factory original request after target release')
  } finally {
    await control('release')
    source.removeListener('messagestr', record)
  }
  await completion
  if (existsSync(pendingPath) || sha256(checkpoint) === before || existsSync(transactionPath))
    throw new Error('Original factory request did not finish after quota release')
  result.checks.factory_original_request_commits_after_target_release = true
  result.factory_target_admission = { actor_id: actor, other_actor_id: other, attempts: 2000,
    first_actor_pending: 4, total_pending_with_other_actor: 5, rejected: 1996, completed_after_drain: 5,
    first_retry_seen_nanos: firstSeen, next_retry_seen_nanos: secondSeen,
    request_id: basename(pendingPath, '.bin'), packet_base64: packet.toString('base64'),
    packet_sha256: createHash('sha256').update(packet).digest('hex'),
    checkpoint_before: before, checkpoint_after: sha256(checkpoint), receipt_before: receiptHash }
}

function preparedFactoryState(path) {
  const encoded = readFileSync(path)
  const payload = encoded.subarray(0, -32)
  const hash = bytes => createHash('sha256').update(bytes).digest('hex')
  if (hash(payload) !== encoded.subarray(-32).toString('hex')) throw new Error('Invalid transaction checksum')
  let offset = 0
  const take = count => {
    if (offset + count > payload.length) throw new Error('Truncated transaction')
    const bytes = payload.subarray(offset, offset + count); offset += count; return bytes
  }
  if (take(4).readUInt32BE() !== 0x53474654 || take(4).readUInt32BE() !== 1)
    throw new Error('Unknown transaction format')
  take(16) // Request UUID.
  take(take(2).readUInt16BE()) // Request digest.
  take(take(2).readUInt16BE()) // Response encoded with Java modified UTF-8.
  const before = take(32).toString('hex')
  const after = take(take(4).readUInt32BE())
  if (offset !== payload.length) throw new Error('Trailing transaction bytes')
  return { before, after: hash(after), transaction: hash(encoded) }
}

async function crashOwnedTarget() {
  const child = children.get('hub_b')
  if (!child || child.exitCode !== null || child.signalCode !== null) throw new Error('Owned target JVM is not running')
  await new Promise((resolvePromise, reject) => {
    const timer = setTimeout(() => reject(new Error('Owned target JVM did not exit after SIGKILL')), 10_000)
    child.once('exit', (_code, signal) => {
      clearTimeout(timer)
      if (signal !== 'SIGKILL') reject(new Error(`Unexpected target exit: ${signal}`))
      else resolvePromise()
    })
    child.kill('SIGKILL')
  })
  const previous = result.servers.hub_b
  recordTargetExit(previous, child)
}

function recordTargetExit(previous, child, reason = 'intentional process crash') {
  result.intentional_restarts.push({ name: 'hub_b', pid: previous.pid,
    reason, exit_code: child.exitCode, signal: child.signalCode, log_file: previous.logPath.slice(options.directory.length + 1),
    log_sha256: sha256(previous.logPath) })
}

async function testFactoryStateFaults(source, target, member, outbox, checkpoint) {
  const pluginData = dirname(checkpoint)
  const transaction = join(pluginData, 'factory-relay', 'transaction-v1.checkpoint')
  const mode = statSync(pluginData).mode & 0o777
  const before = sha256(checkpoint)
  const replies = []
  const record = message => replies.push(String(message))
  source.on('messagestr', record)
  let pendingPath, packet, prepared
  chmodSync(pluginData, 0o555)
  try {
    let denied = false
    try { writeFileSync(join(pluginData, 'write-probe.tmp'), '') }
    catch (error) { if (error.code !== 'EACCES') throw error; denied = true }
    if (!denied) throw new Error('Host did not enforce the factory checkpoint fault')
    const start = result.servers.hub_b.output.length
    await commandReply(source, '/genesis factory remote hub_b station queue factory:frame 3 1', '跨服工厂请求已持久排队')
    const pending = readdirSync(outbox).filter(name => name.endsWith('.bin'))
    if (pending.length !== 1) throw new Error(`Expected one pending factory request, got ${pending.length}`)
    pendingPath = join(outbox, pending[0]); packet = readFileSync(pendingPath)
    await waitFor(() => (result.servers.hub_b.output.slice(start)
      .match(/Relayed factory operation requires retry or recovery:/g) ?? []).length >= 2,
    20_000, 'repeated factory commit failure with prepared transaction')
    prepared = preparedFactoryState(transaction)
    result.prepared_factory_transaction = prepared
    result.checks.factory_failed_commit_preserves_prior_ledger = sha256(checkpoint) === before && prepared.before === before
    result.checks.factory_failed_commit_preserves_prepared_transaction = prepared.after !== before
      && existsSync(pendingPath) && readFileSync(pendingPath).equals(packet)
    result.checks.factory_failed_commit_sends_no_final_reply = !replies.some(message => message.includes('生产任务已排入'))
    if (!result.checks.factory_failed_commit_preserves_prior_ledger
      || !result.checks.factory_failed_commit_preserves_prepared_transaction
      || !result.checks.factory_failed_commit_sends_no_final_reply)
      throw new Error('Failed factory commit lost its previous state or pending recovery evidence')
    // Keep the fault active until the JVM exits; no background retry may commit before the crash.
    await crashOwnedTarget()
    target.quit('reconnect after factory commit failure')
    result.checks.factory_prepared_transaction_survives_crash = sha256(transaction) === prepared.transaction
      && sha256(checkpoint) === before && existsSync(pendingPath)
  } finally {
    chmodSync(pluginData, mode)
    source.removeListener('messagestr', record)
  }
  const serverDirectory = join(options.directory, 'hub_b')
  // The receipt is now PENDING, so begin() is read-only on recovery. Denying the relay directory
  // allows the prepared ledger to commit, then prevents complete() from committing its receipt.
  const relayDirectory = join(pluginData, 'factory-relay')
  const relayMode = statSync(relayDirectory).mode & 0o777
  const receiptPath = join(relayDirectory, 'inbox-v1.checkpoint')
  const pendingReceiptHash = sha256(receiptPath)
  // An inaccessible relay directory must not look like an empty inbox and absent WAL.
  // Keep the fault in place until the disabled-plugin JVM exits, then inspect all bytes.
  const organizationPath = join(pluginData, 'factory-organization-v1.checkpoint')
  const organizationHash = existsSync(organizationPath) ? sha256(organizationPath) : null
  chmodSync(relayDirectory, 0o600)
  try {
    let denied = false
    try { readFileSync(transaction) }
    catch (error) { if (error.code !== 'EACCES') throw error; denied = true }
    if (!denied) throw new Error('Host did not enforce the relay directory search fault')
    launchProcess('hub_b', options.serverJar, serverDirectory, '512M')
    await waitForChildText('Done (', 'hub_b')
    result.checks.factory_unsearchable_relay_blocks_plugin_startup = result.servers.hub_b.output
      .includes('Cannot load virtual factory or relay checkpoints') && !result.servers.hub_b.output.includes('StarGenesis ready')
    await stopProcess('hub_b', ['stop'])
    if (children.get('hub_b').exitCode !== 0) throw new Error('Inaccessible relay test did not stop cleanly')
    recordTargetExit(result.servers.hub_b, children.get('hub_b'), 'normal stop after expected relay-search startup refusal')
  } finally { chmodSync(relayDirectory, relayMode) }
  result.factory_inaccessible_relay = {
    mode: '0600', checkpoint_before: before, checkpoint_after: sha256(checkpoint),
    receipt_before: pendingReceiptHash, receipt_after: sha256(receiptPath),
    transaction_before: prepared.transaction, transaction_after: sha256(transaction),
    organization_before: organizationHash,
    organization_after: existsSync(organizationPath) ? sha256(organizationPath) : null,
    source_packet_sha256: createHash('sha256').update(packet).digest('hex')
  }
  result.checks.factory_unsearchable_relay_preserves_ledger_receipts_and_wal = sha256(checkpoint) === before
    && sha256(receiptPath) === pendingReceiptHash && sha256(transaction) === prepared.transaction
    && (existsSync(organizationPath) ? sha256(organizationPath) : null) === organizationHash
    && existsSync(pendingPath) && readFileSync(pendingPath).equals(packet)
  if (!result.checks.factory_unsearchable_relay_blocks_plugin_startup
    || !result.checks.factory_unsearchable_relay_preserves_ledger_receipts_and_wal)
    throw new Error('Inaccessible factory relay directory was treated as empty or mutated recovery state')
  chmodSync(relayDirectory, 0o555)
  try {
    launchProcess('hub_b', options.serverJar, serverDirectory, '512M')
    await waitForChildText('Done (', 'hub_b')
    result.checks.factory_receipt_fault_blocks_plugin_startup = result.servers.hub_b.output
      .includes('Cannot load virtual factory or relay checkpoints') && !result.servers.hub_b.output.includes('StarGenesis ready')
    result.checks.factory_ledger_committed_before_failed_receipt = sha256(checkpoint) === prepared.after
      && sha256(receiptPath) === pendingReceiptHash && sha256(transaction) === prepared.transaction
      && existsSync(pendingPath)
    if (!result.checks.factory_receipt_fault_blocks_plugin_startup || !result.checks.factory_ledger_committed_before_failed_receipt)
      throw new Error('Receipt write fault did not preserve the exact post-ledger recovery boundary')
    await stopProcess('hub_b', ['stop'])
    if (children.get('hub_b').exitCode !== 0) throw new Error('Disabled-plugin recovery test did not stop cleanly')
    recordTargetExit(result.servers.hub_b, children.get('hub_b'), 'normal stop after expected receipt-write startup refusal')
  } finally { chmodSync(relayDirectory, relayMode) }
  launchProcess('hub_b', options.serverJar, serverDirectory, '512M')
  await waitForChildText('Done (', 'hub_b')
  if (!result.servers.hub_b.output.includes('StarGenesis ready')) throw new Error('Factory recovery prevented plugin startup')
  result.checks.factory_startup_applies_exact_prepared_state = sha256(checkpoint) === prepared.after && !existsSync(transaction)
  const reply = waitForMessage(source, message => message.includes('生产任务已排入 factory:frame'), 'recovered factory response')
  await connectBot(target.username, '127.0.0.1')
  await reply
  result.checks.factory_recovery_ack_removes_outbox = !existsSync(pendingPath) && sha256(checkpoint) === prepared.after
  await factoryRelayCommand(member, 'advance 3 2', '当前 tick 5', outbox)
  const collected = await factoryRelayCommand(source, 'station collect 4 2', '已领取 2 个组件', outbox)
  const completed = sha256(checkpoint)
  const replay = waitForMessage(source, message => message.includes('生产任务已排入 factory:frame'), 'replay recovered queue receipt')
  writeFileSync(pendingPath, packet)
  await replay
  result.checks.recovered_factory_queue_replay_does_not_charge_materials = sha256(checkpoint) === completed && !existsSync(pendingPath)
  const replayCollection = waitForMessage(source, message => message.includes('已领取 2 个组件'), 'replay collection after recovery')
  writeFileSync(collected.path, collected.packet)
  await replayCollection
  result.checks.recovered_factory_collection_replay_does_not_duplicate_output = sha256(checkpoint) === completed && !existsSync(collected.path)
  result.checks.real_settlement_stays_disabled = /allow-real-settlement:\s*false/.test(readFileSync(join(pluginData, 'config.yml'), 'utf8'))
}

async function testPlayerStateFaults(source, target, serverADirectory, serverBDirectory) {
  const targetUuid = offlinePlayerUuid(target.username)
  const outbox = join(serverADirectory, 'plugins', 'StarGenesis', 'protocol-relay', 'outbox')
  const stateDirectory = join(serverBDirectory, 'plugins', 'StarGenesis', 'player-state', targetUuid)
  const checkpoint = join(stateDirectory, 'protocol-inbox.state')
  const originalHash = sha256(checkpoint)
  const mode = statSync(stateDirectory).mode & 0o777
  let pendingPath, pendingPacket
  const sourceMessages = []
  const recordMessage = message => sourceMessages.push(String(message))
  source.on('messagestr', recordMessage)
  chmodSync(stateDirectory, 0o555)
  try {
    let denied = false
    try { writeFileSync(join(stateDirectory, 'write-probe.tmp'), '') }
    catch (error) { if (error.code !== 'EACCES') throw error; denied = true }
    if (!denied) throw new Error('Host did not enforce the storage write fault')
    const initialOutput = result.servers.hub_b.output.length
    await commandReply(source, `/genesis protocol relay hub_b ${targetUuid} 44`, '跨服协议消息已进入持久发件箱')
    const pending = readdirSync(outbox).filter(name => name.endsWith('.bin'))
    if (pending.length !== 1) throw new Error(`Expected one pending message on storage fault, got ${pending.length}`)
    pendingPath = join(outbox, pending[0]); pendingPacket = readFileSync(pendingPath)
    await waitFor(() => (result.servers.hub_b.output.slice(initialOutput)
      .match(/Cross-server protocol inbox rejected a message:/g) ?? []).length >= 2,
    20_000, 'two target write failures across relay retry intervals')
    result.checks.target_write_fault_keeps_source_outbox = existsSync(pendingPath)
      && readFileSync(pendingPath).equals(pendingPacket)
    result.checks.target_write_fault_has_no_positive_or_negative_ack = !sourceMessages.some(message =>
      message.includes('跨服协议消息已写入目标收件箱') || message.includes('目标服务器拒绝了跨服协议消息'))
    result.checks.target_write_fault_preserves_inbox_and_receipts = sha256(checkpoint) === originalHash
    if (!result.checks.target_write_fault_keeps_source_outbox
        || !result.checks.target_write_fault_has_no_positive_or_negative_ack
        || !result.checks.target_write_fault_preserves_inbox_and_receipts)
      throw new Error('Storage failure incorrectly acknowledged or mutated a relay message')
  } finally {
    chmodSync(stateDirectory, mode)
    source.removeListener('messagestr', recordMessage)
  }
  await waitForMessage(source, message => message.includes('跨服协议消息已写入目标收件箱。'), 'retry after storage repair')
  const delivered = await inboxMessages(target)
  result.checks.storage_repair_retries_once = delivered.length === 1 && delivered[0].includes('sequence=2:44')
    && !existsSync(pendingPath)
  await commandReply(target, '/genesis protocol inbox clear', '协议收件箱已清空')
  const clearedHash = sha256(checkpoint)
  result.checks.clear_persists_receipts_before_crash = clearedHash !== originalHash

  await crashOwnedTarget()
  target.quit('reconnect after target process crash')
  result.checks.receipts_file_survives_target_process_crash = sha256(checkpoint) === clearedHash
  launchProcess('hub_b', options.serverJar, serverBDirectory, '512M')
  await waitForChildText('Done (', 'hub_b')
  if (!result.servers.hub_b.output.includes('StarGenesis ready')) throw new Error('Plugin did not enable after target crash')
  const reconnected = await connectBot(target.username, '127.0.0.1')
  const replayAck = waitForMessage(source, message => message.includes('跨服协议消息已写入目标收件箱。'),
    'deduplicated replay after target crash')
  writeFileSync(pendingPath, pendingPacket)
  await replayAck
  result.checks.crash_replay_does_not_resurrect_cleared_message = (await inboxMessages(reconnected)).length === 0
    && sha256(checkpoint) === clearedHash
  result.checks.crash_replay_removes_source_outbox = !existsSync(pendingPath)
  result.checks.real_settlement_stays_disabled = [serverADirectory, serverBDirectory].every(directory =>
    /allow-real-settlement:\s*false/.test(readFileSync(join(directory, 'plugins', 'StarGenesis', 'config.yml'), 'utf8')))
  return reconnected
}

async function runProtocolOutboxWorker(source, target, serverADirectory, serverBDirectory) {
  const targetUuid = offlinePlayerUuid(target.username)
  const outbox = join(serverADirectory, 'plugins', 'StarGenesis', 'protocol-relay', 'outbox')
  await testProtocolOutboxWorker({ options, result, children, source, target, outbox,
    checkpoint: join(serverBDirectory, 'plugins', 'StarGenesis', 'player-state', targetUuid, 'protocol-inbox.state'),
    waitFor, commandReply, inboxMessages, connectBot,
    stopSource: async () => {
      const record = result.servers.hub_a
      await stopProcess('hub_a', ['stop'])
      result.protocol_source_restarts = [{ pid: record.pid, exit_code: children.get('hub_a').exitCode,
        signal: children.get('hub_a').signalCode, log_file: basename(record.logPath), log_sha256: sha256(record.logPath) }]
      return record.output
    },
    startSource: async () => {
      launchProcess('hub_a', options.serverJar, serverADirectory, '512M')
      await waitForChildText('StarGenesis ready', 'hub_a')
    } })
}

async function main() {
  if (options.protocolClockSkew && (options.arenaOnly || options.factoryOnly || options.protocolOutboxOnly))
    throw new Error('--protocol-clock-skew requires the complete protocol scenario')
  if ((options.protocolReceiptState || options.protocolRequestBinding) && (options.arenaOnly || options.factoryOnly || options.protocolOutboxOnly))
    throw new Error('--protocol-receipt-state requires the complete protocol scenario')
  if (options.protocolCheckpointFaults && (options.factoryOnly || options.arenaOnly || options.reuseDirectory
      || options.protocolOutboxOnly || process.platform === 'win32' || process.getuid?.() === 0))
    throw new Error('--protocol-checkpoint-faults requires a fresh non-root POSIX protocol run')
  if (options.arenaOutboxWorker && (!options.arenaOnly || options.arenaCluster || options.reuseDirectory))
    throw new Error('--arena-outbox-worker requires a fresh non-cluster arena run')
  if ((options.arenaOutboxOnly || options.arenaOutboxBaseline) && !options.arenaOutboxWorker)
    throw new Error('--arena-outbox-only/baseline requires --arena-outbox-worker')
  if (options.protocolOutboxWorker && (options.factoryOnly || options.arenaOnly || options.reuseDirectory))
    throw new Error('--protocol-outbox-worker requires a fresh protocol run')
  if (options.protocolOutboxOnly && (!options.protocolOutboxWorker || options.protocolTasks || options.playerStateFaults
      || options.relayPathChecks || options.relaySubmissions)) throw new Error('--protocol-outbox-only runs just the worker scenario')
  if (options.protocolOutboxBaseline && !options.protocolOutboxWorker) throw new Error('--protocol-outbox-baseline requires --protocol-outbox-worker')
  if (options.protocolPlayerWorker && (options.factoryOnly || options.arenaOnly || options.protocolOutboxOnly))
    throw new Error('--protocol-player-worker requires the full protocol scenario')
  if (options.protocolTasks && (options.factoryOnly || options.arenaOnly)) throw new Error('--protocol-tasks requires a protocol test')
  if (options.relayPathChecks && (options.arenaCluster || process.platform === 'win32' || process.getuid?.() === 0))
    throw new Error('--relay-path-checks requires a non-root POSIX run without --arena-cluster')
  if (options.peerResponseBinding && ((!options.factoryOnly && !options.arenaOnly) || options.arenaCluster || options.arenaOutboxOnly))
    throw new Error('--peer-response-binding requires a factory or local/static arena scenario')
  if (options.factoryAdmission && !options.factoryOnly) throw new Error('--factory-admission requires --factory-only')
  if (options.factoryOutboxBaseline && !options.factoryOutboxWorker) throw new Error('--factory-outbox-baseline requires --factory-outbox-worker')
  if (options.factoryOutboxWorker && (!options.factoryOnly || options.reuseDirectory))
    throw new Error('--factory-outbox-worker requires --factory-only and a fresh directory')
  if (options.factoryWorker && (!options.factoryOnly || options.reuseDirectory))
    throw new Error('--factory-worker requires --factory-only and a fresh directory')
  if (options.arenaQueryViews && (!options.arenaOnly || options.arenaCluster))
    throw new Error('--arena-query-views requires --arena-only without --arena-cluster')
  if (options.arenaAdmission && !options.arenaCluster) throw new Error('--arena-admission requires --arena-cluster')
  if (options.relayIngress && !options.arenaCluster) throw new Error('--relay-ingress requires --arena-cluster')
  if (options.arenaCluster && (!options.arenaOnly || options.arenaAuthority || !options.etcd))
    throw new Error('--arena-cluster requires --arena-only, --etcd, and no static authority')
  if (options.arenaAuthority && !options.arenaOnly) throw new Error('--arena-authority requires --arena-only')
  result.arena_authority = options.arenaAuthority ? 'hub_b' : null
  if (options.arenaOnly && (options.factoryOnly || options.playerStateFaults || options.factoryStateFaults
      || options.reuseDirectory || process.platform === 'win32' || process.getuid?.() === 0))
    throw new Error('--arena-only requires a separate non-root POSIX run')
  if (options.playerStateFaults && (process.platform === 'win32' || process.getuid?.() === 0 || options.factoryOnly))
    throw new Error('--player-state-faults requires a non-root POSIX protocol test')
  if (options.protocolStorageFaults && (!options.protocolTasks || process.platform === 'win32' || process.getuid?.() === 0))
    throw new Error('--protocol-storage-faults requires --protocol-tasks and a non-root POSIX run')
  if (options.factoryStateFaults && (process.platform === 'win32' || process.getuid?.() === 0 || !options.factoryOnly))
    throw new Error('--factory-state-faults requires a non-root POSIX --factory-only test')
  mkdirSync(dirname(options.result), { recursive: true })
  if (existsSync(options.result)) throw new Error(`Result file already exists: ${options.result}`)
  for (const path of [options.serverJar, options.velocityJar, options.pluginJar,
    ...(options.backendJar ? [options.backendJar] : [])])
    if (!existsSync(path)) throw new Error(`Required file does not exist: ${path}`)
  for (const name of options.backendJar ? ['libraries'] : ['cache', 'libraries', 'versions'])
    if (!existsSync(join(options.runtimeDirectory, name)))
      throw new Error(`Runtime directory is missing ${name}: ${options.runtimeDirectory}`)
  if (!existsSync(join(options.runtimeDirectory, 'config', 'paper-global.yml')))
    throw new Error(`Runtime directory is missing config/paper-global.yml: ${options.runtimeDirectory}`)

  result.benchmark_script_sha256 = sha256(resolve(process.argv[1]))
  if (options.protocolCheckpointFaults) result.protocol_checkpoint_scenario_sha256 = sha256(resolve('scripts/protocol_checkpoint_faults_scenario.mjs'))
  if (options.relayPathChecks) result.relay_path_scenario_sha256 = sha256(resolve('scripts/relay_outbox_path_scenario.mjs'))
  if (options.arenaOnly) result.arena_scenario_sha256 = sha256(resolve(options.arenaCluster
    ? 'scripts/arena_cluster_runtime.mjs' : 'scripts/arena_proxy_smoke_scenario.mjs'))
  if (options.arenaCluster) result.etcd_harness_sha256 = sha256(resolve('scripts/arena_cluster_faults.py'))
  const availableSpace = statfsSync(dirname(options.directory))
  const availableBytes = availableSpace.bavail * availableSpace.bsize
  result.runtime_environment.available_bytes_before_start = availableBytes
  result.runtime_environment.minimum_free_bytes = MINIMUM_FREE_BYTES
  if (availableBytes < MINIMUM_FREE_BYTES)
    throw new Error(`Proxy test requires at least ${MINIMUM_FREE_BYTES} free bytes; found ${availableBytes}`)

  result.server_jar_sha256 = sha256(options.serverJar)
  result.backend_jar_sha256 = options.backendJar ? sha256(options.backendJar) : null
  result.runtime_environment.library_mode = options.backendJar ? 'shared classpath' : 'copied runtime'
  result.velocity_jar_sha256 = sha256(options.velocityJar)
  result.plugin_jar_sha256 = sha256(options.pluginJar)
  const javaVersion = spawnSync(options.java, ['-version'], { encoding: 'utf8', windowsHide: true })
  if (javaVersion.error || javaVersion.status !== 0)
    throw javaVersion.error ?? new Error(`Java version check exited with ${javaVersion.status}`)
  result.java = javaVersion.stderr.trim()

  const processesAtStart = listJavaProcesses()
  result.runtime_environment.java_processes_at_start = processesAtStart
  for (const process of processesAtStart) knownJavaPids.add(process.pid)
  for (const port of [options.proxyPort, options.serverAPort, options.serverBPort]) await requirePortAvailable(port)
  if (options.reuseDirectory) {
    if (!options.factoryOnly || !options.backendJar)
      throw new Error('--reuse-directory requires --factory-only and --backend-jar')
    for (const server of ['hub_a', 'hub_b']) {
      const properties = join(options.directory, server, 'server.properties')
      if (!existsSync(properties) || !readFileSync(properties, 'utf8').includes('server-ip=127.0.0.1'))
        throw new Error('Reused backends must be prepared local proxy smoke servers')
      if (existsSync(join(options.directory, server, 'plugins', 'StarGenesis', 'factory-v1.checkpoint')))
        throw new Error('Factory relay scenario requires backends without an existing factory')
    }
  } else {
    requireEmptyDirectory(options.directory)
  }
  if (options.protocolPlayerWorker || options.protocolReceiptState || options.protocolRequestBinding) result.protocol_player_fixture = buildProtocolPlayerFixture({
    java: options.java, pluginJar: options.pluginJar, runtime: options.runtimeDirectory, directory: options.directory })
  if (options.arenaAdmission || options.arenaQueryViews || options.factoryOnly || options.factoryAdmission || options.relayIngress || options.relaySubmissions || options.protocolTasks || options.relayPathChecks || options.protocolRequestBinding || options.peerResponseBinding) {
    const sources = resolve('scripts/fixtures/arena-input')
    const classes = join(options.directory, 'arena-input-fixture-classes')
    mkdirSync(classes)
    const compile = spawnSync(join(dirname(options.java), 'javac'), ['--release', '21', '-proc:none', '-cp',
      [options.pluginJar, ...libraryJars(join(options.runtimeDirectory, 'libraries'))].join(delimiter),
      '-d', classes, join(sources, 'ArenaInputFixture.java')], { encoding: 'utf8' })
    if (compile.status !== 0) throw new Error(`Cannot compile arena quota fixture: ${compile.stderr}`)
    copyFileSync(join(sources, 'plugin.yml'), join(classes, 'plugin.yml'))
    const fixture = join(options.directory, 'SgArenaInputFixture.jar')
    const archive = spawnSync(join(dirname(options.java), 'jar'), ['--create', '--file', fixture, '-C', classes, '.'], { encoding: 'utf8' })
    if (archive.status !== 0) throw new Error(`Cannot package arena quota fixture: ${archive.stderr}`)
    result.admission_fixture = { jar_sha256: sha256(fixture), sources: Object.fromEntries(
      ['ArenaInputFixture.java', 'plugin.yml'].map(name => [name, sha256(join(sources, name))])) }
    result.scope += ' Console-only trusted diagnostics hold production admission permits; real signed requests '
      + 'still travel through Velocity and the source outbox. No admission or chat limit is disabled.'
    if (options.relayIngress) result.scope += ' The fixture also floods the production plugin-message callback with '
      + 'invalid HMAC frames and holds ingress slots to observe real wire retries. This is not a network-level denial-of-service test.'
    if (options.relaySubmissions) result.scope += ' Local submission diagnostics invoke the production shared queue, '
      + 'then hold one actor quota while a real client sends a command. Synthetic callbacks are not a network flood.'
    if (options.factoryAdmission) result.scope += ' Factory diagnostics exercise local, peer and menu admission together, '
      + 'then hold actor quotas while real client commands and signed Velocity retries reach the target service.'
    if (options.protocolTasks) result.scope += ' Protocol queue diagnostics use held callbacks to measure sender, recipient, '
      + 'carrier and feedback bounds; real same-server messages and signed peer retries then verify retained packets and recovery.'
    if (options.protocolStorageFaults) result.scope += ' During source outbox access faults, a console-only fixture '
      + 'retransmits the captured signed packet through the production carrier and Velocity. Real target acknowledgements '
      + 'exercise unavailable source storage, followed by automatic retry, single delivery and cleared-inbox replay checks.'
    if (options.relayPathChecks) result.scope += ' Owned source data, relay and outbox directories and pending records '
      + 'are temporarily replaced with links or a record directory. The trusted fixture sends each captured original packet '
      + 'through the real carrier to test response rejection, packet retention, restoration and replay. This does not test concurrent path replacement attacks.'
  }
  if (options.factoryWorker) {
    result.factory_worker_fixture = buildFactoryWorkerFixture({ java: options.java, pluginJar: options.pluginJar,
      runtime: options.runtimeDirectory, directory: options.directory })
    result.scope += ' A console-only storage delay fixture checks cached factory retries while the storage monitor is held. '
      + 'The original outbox retries over Velocity, plus one captured signed packet enters the production receiver directly '
      + 'to mark global callback progress. These synthetic delays do not measure dedicated-hardware performance.'
  }
  if (options.factoryOutboxWorker) {
    result.factory_outbox_fixture = buildFactoryOutboxFixture({ java: options.java, pluginJar: options.pluginJar,
      runtime: options.runtimeDirectory, directory: options.directory })
    result.scope += ' Source outbox save, scan and deletion are delayed by a console-only fixture. Global heartbeats '
      + 'establish scheduler isolation, not dedicated-hardware performance. Captured signed requests retry through Velocity.'
  }
  if (options.arenaOutboxWorker) {
    result.arena_outbox_fixture = buildArenaOutboxFixture({ java: options.java, pluginJar: options.pluginJar,
      runtime: options.runtimeDirectory, directory: options.directory })
    result.scope += ' Console-only bounded source storage delays check arena save, scan, response deletion, expiry and shutdown. '
      + 'Global heartbeats establish scheduling isolation, not dedicated-hardware performance.'
  }
  if (options.protocolOutboxWorker) {
    result.protocol_outbox_fixture = buildProtocolOutboxFixture({ java: options.java, pluginJar: options.pluginJar,
      runtime: options.runtimeDirectory, directory: options.directory })
    result.scope += ' A console-only fixture delays source outbox save, scan, acknowledgement deletion and expiry cleanup. '
      + 'Synthetic storage delays verify scheduler isolation, not dedicated-hardware performance.'
  }
  if (options.arenaCluster) arenaTestCluster = await startArenaTestCluster(options)
  const relaySecret = randomBytes(32).toString('base64')
  const serverADirectory = prepareBackend('hub_a', 'hub_b', options.serverAPort, relaySecret)
  const serverBDirectory = prepareBackend('hub_b', 'hub_a', options.serverBPort, relaySecret)
  const proxyDirectory = join(options.directory, 'velocity')
  prepareVelocity(proxyDirectory, relaySecret)

  const poll = () => {
    observeJavaProcesses()
  }
  processMonitor = setInterval(poll, 5_000)
  processMonitor.unref()

  launchProcess('hub_a', options.serverJar, serverADirectory, '512M')
  await waitForChildText('StarGenesis ready', 'hub_a')
  if (options.arenaCluster) {
    // Plugin startup precedes asynchronous ownership acquisition. Establish the scenario's
    // initial owner before launching a competitor, including recovery from a failed first poll.
    await waitForChildText('Arena cluster takeover | server=hub_a', 'hub_a', 60_000)
    const { value } = await arenaTestCluster.control({ action: 'get', key: '/stargenesis/arena/runtime_test/owner' })
    if (Buffer.from(value ?? '', 'base64').toString('utf8').split('\n')[0] !== 'hub_a')
      throw new Error('hub_a must own the arena cluster before starting hub_b')
    result.arena_bootstrap = { owner: 'hub_a', observed_at: new Date().toISOString(), peer_started: false }
    result.checks.arena_initial_owner_established_before_peer_start = true
  }
  launchProcess('hub_b', options.serverJar, serverBDirectory, '512M')
  await waitForChildText('StarGenesis ready', 'hub_b')
  const expectedKind = options.kind === 'folia' ? 'Folia' : 'Paper'
  for (const name of ['hub_a', 'hub_b']) {
    const identity = result.servers[name].output.match(/This server is running (Paper|Folia) version ([^\s]+)/)
    if (!identity || identity[1] !== expectedKind) throw new Error(`${name} did not report ${expectedKind}`)
    result.servers[name].version = identity[2]
  }
  launchProcess('velocity', options.velocityJar, proxyDirectory, '384M', 2, [])
  await waitForChildText(`127.0.0.1:${options.proxyPort}`, 'velocity')
  result.checks.velocity_started = true

  const sourceName = 'SgRelaySource'
  const targetName = 'SgRelayTarget'
  let source = await connectBot(sourceName, 'localhost')
  let target = await connectBot(targetName, '127.0.0.1')
  const sourceUuid = offlinePlayerUuid(sourceName)
  const targetUuid = offlinePlayerUuid(targetName)
  result.clients[sourceName].server_route = 'hub_a'
  result.clients[targetName].server_route = 'hub_b'
  await waitFor(() => result.servers.hub_a.output.includes(`UUID of player ${sourceName} is ${sourceUuid}`),
    20_000, `${sourceName} forwarded UUID on hub_a`)
  await waitFor(() => result.servers.hub_b.output.includes(`UUID of player ${targetName} is ${targetUuid}`),
    20_000, `${targetName} forwarded UUID on hub_b`)
  result.checks.both_backends_enabled_with_relay =
    result.servers.hub_a.output.includes('Cross-server protocol relay enabled | server=hub_a | trusted-peers=1')
    && result.servers.hub_b.output.includes('Cross-server protocol relay enabled | server=hub_b | trusted-peers=1')
  result.checks.clients_joined_distinct_backends_and_uuid_forwarding = sourceUuid !== targetUuid
    && result.servers.hub_a.output.includes(`${sourceName} joined the game`)
    && result.servers.hub_b.output.includes(`${targetName} joined the game`)
  if (options.factoryOnly) {
    await testFactoryRelay(source, target, relaySecret)
    return
  }
  if (options.arenaOnly) {
    if (options.relaySubmissions) await testRelaySubmissions(source, target, '/genesis arena remote hub_b rooms')
    if (options.arenaCluster) {
      await testArenaCluster({ options, result, source, target, children, cluster: arenaTestCluster, connectBot, commandReply,
        waitFor, waitForMessage, waitForChildText, launchProcess, stopProcess, crashOwnedTarget })
      return
    }
    if (options.arenaOutboxWorker) {
      ({ source, target } = await testArenaOutboxWorker({ options, result, source, target, children, connectBot,
        commandReply, waitFor, waitForChildText, launchProcess, stopProcess }))
      if (options.arenaOutboxOnly) return
    }
    await testArenaRelay({ options, result, source, target, children, connectBot, commandReply, relaySecret,
      waitFor, waitForMessage, waitForChildText, launchProcess, stopProcess, crashOwnedTarget, recordTargetExit })
    return
  }
  await equipStarterProtocol(source)
  await equipStarterProtocol(target)
  result.checks.both_clients_equipped_starter_protocol = true
  if (options.relaySubmissions) await testRelaySubmissions(source, target, `/genesis protocol relay hub_b ${targetUuid} 41`)

  const acknowledgement = waitForMessage(source,
    message => message.includes('跨服协议消息已写入目标收件箱。'), 'relay acknowledgement')
  source.chat(`/genesis protocol relay hub_b ${targetUuid} 42`)
  await acknowledgement
  result.checks.source_received_authenticated_target_acknowledgement = true

  const firstInbox = await inboxMessages(target)
  result.checks.target_inbox_contains_relayed_message = firstInbox.length === 1
    && firstInbox[0].includes(`来自 ${sourceName}`) && firstInbox[0].includes('sequence=2:42')
  if (!result.checks.target_inbox_contains_relayed_message)
    throw new Error(`Unexpected target inbox contents: ${JSON.stringify(firstInbox)}`)
  result.checks.cross_server_payload_and_ack_via_proxy = true
  if (options.protocolOutboxOnly) {
    await commandReply(target, '/genesis protocol inbox clear', '协议收件箱已清空')
    await runProtocolOutboxWorker(source, target, serverADirectory, serverBDirectory)
    return
  }

  target.quit('test delayed cross-server delivery')
  await waitFor(() => result.servers.hub_b.output.includes(`${targetName} left the game`),
    20_000, 'target offline on backend')
  const queued = waitForMessage(source, message => message.includes('跨服协议消息已进入持久发件箱'),
    'offline recipient outbox persistence')
  source.chat(`/genesis protocol relay hub_b ${targetUuid} 43`)
  await queued
  const outbox = join(serverADirectory, 'plugins', 'StarGenesis', 'protocol-relay', 'outbox')
  const pending = readdirSync(outbox).filter(name => name.endsWith('.bin'))
  if (pending.length !== 1) throw new Error(`Expected one pending relay, found ${pending.length}`)
  const pendingPath = join(outbox, pending[0])
  const pendingPacket = readFileSync(pendingPath)
  await sleep(40_000)
  result.checks.outbox_retained_after_40_seconds = existsSync(pendingPath)
  if (!result.checks.outbox_retained_after_40_seconds)
    throw new Error('Pending relay disappeared before its 120-second expiry')

  const delayedAcknowledgement = waitForMessage(source,
    message => message.includes('跨服协议消息已写入目标收件箱。'), 'delayed relay acknowledgement', 45_000)
  const [, reconnectedTarget] = await Promise.all([
    delayedAcknowledgement, connectBot(targetName, '127.0.0.1')
  ])
  target = reconnectedTarget
  const recoveredInbox = await inboxMessages(target)
  result.checks.delayed_delivery_after_reconnect = recoveredInbox.length === 2
    && recoveredInbox.some(text => text.includes('sequence=2:42'))
    && recoveredInbox.some(text => text.includes('sequence=2:43'))
  result.checks.acknowledged_outbox_removed = !existsSync(pendingPath)

  const cleared = waitForMessage(target, message => message.includes('协议收件箱已清空'), 'clear inbox')
  target.chat('/genesis protocol inbox clear')
  await cleared
  const replayAcknowledgement = waitForMessage(source,
    message => message.includes('跨服协议消息已写入目标收件箱。'), 'replayed packet acknowledgement')
  writeFileSync(pendingPath, pendingPacket)
  await replayAcknowledgement
  result.checks.cleared_inbox_suppresses_same_signed_packet = (await inboxMessages(target)).length === 0
  result.checks.replayed_outbox_removed = !existsSync(pendingPath)
  if (options.protocolReceiptState) {
    result.protocol_receipt_state_scenario_sha256 = sha256(resolve('scripts/protocol_receipt_state_scenario.mjs'))
    result.scope += ' A console-only fixture changes recipient permission on its entity scheduler. '
      + 'Real client chip reset, original signed packet replay, and new messages verify receipt precedence and eligibility.'
    await testProtocolReceiptState({ options, result, children, source, target, pendingPath, pendingPacket,
      serverBDirectory, commandReply, waitFor, waitForMessage, inboxMessages, equipStarterProtocol })
  }
  if (options.protocolRequestBinding) {
    result.protocol_request_binding_scenario_sha256 = sha256(resolve('scripts/protocol_request_binding_scenario.mjs'))
    result.scope += ' Locally signed request and ACK conflict fixtures use the production carrier, Velocity and persistent stores; console-only quota holds isolate ACK matching.'
    await testProtocolRequestBinding({ options, result, children, source, target, relaySecret,
      serverADirectory, serverBDirectory, commandReply, waitFor, waitForMessage, inboxMessages, equipStarterProtocol })
  }
  if (options.protocolTasks) await testProtocolTasks(source, target, serverADirectory, serverBDirectory)
  if (options.relayPathChecks) await testRelayOutboxPaths({ options, result, children, source, sourceClients: [source],
    domain: 'protocol', checkpoint: join(serverBDirectory, 'plugins', 'StarGenesis', 'player-state', targetUuid, 'protocol-inbox.state'),
    command: index => `/genesis protocol relay hub_b ${targetUuid} ${70 + index}`,
    queuedText: '跨服协议消息已进入持久发件箱',
    terminal: text => text.includes('跨服协议消息已写入目标收件箱') || text.includes('目标服务器拒绝了跨服协议消息'),
    success: text => text.includes('跨服协议消息已写入目标收件箱'),
    waitFor, waitForMessage, commandReply,
    verifyDelivery: async index => {
      const inbox = await inboxMessages(target)
      if (inbox.length !== 1 || !inbox[0].includes(`sequence=2:${70 + index}`)) throw new Error('Path fault duplicated protocol delivery')
    },
    clearDelivery: () => commandReply(target, '/genesis protocol inbox clear', '协议收件箱已清空') })
  if (options.playerStateFaults) target = await testPlayerStateFaults(source, target, serverADirectory, serverBDirectory)
  if (options.protocolCheckpointFaults) await testProtocolCheckpointFaults({ options, result, source, target,
    serverADirectory, serverBDirectory, commandReply, waitFor, waitForMessage, inboxMessages })
  if (options.protocolPlayerWorker) await testProtocolPlayerRelayWorker({ options, result, source, target, children,
    serverADirectory, serverBDirectory, commandReply, waitFor, waitForMessage, inboxMessages })
  if (options.protocolClockSkew) {
    result.protocol_clock_skew_scenario_sha256 = sha256(resolve('scripts/protocol_clock_skew_scenario.mjs'))
    result.scope += ' A locally signed fixture with its creation time 20 seconds ahead and original 120-second lifetime '
      + 'is inserted into the isolated source outbox, then travels through Velocity, target persistence and real ACK. '
      + 'This simulates peer clock skew; it does not change the host clock or originate from a player command.'
    await testProtocolClockSkew({ options, result, source, target, relaySecret,
      serverADirectory, serverBDirectory, commandReply, waitForMessage, inboxMessages })
  }
  if (options.protocolOutboxWorker) await runProtocolOutboxWorker(source, target, serverADirectory, serverBDirectory)
}

try {
  await main()
} catch (failure) {
  result.error = failure.stack ?? failure.message ?? String(failure)
} finally {
  if (processMonitor) clearInterval(processMonitor)
  for (const bot of bots) {
    try { bot.quit('protocol relay test complete') } catch { }
  }
  await stopProcess('hub_a', ['stop'])
  await stopProcess('hub_b', ['stop'])
  await stopProcess('velocity', ['shutdown', 'end'])
  if (arenaTestCluster) {
    try { result.cluster_cleanup = await arenaTestCluster.close() }
    catch (error) { result.error ??= error.stack ?? String(error) }
  }
  result.duration_seconds = Math.round((Date.now() - startedAt) / 100) / 10
  result.runtime_environment.java_processes_at_end = (() => {
    try { return listJavaProcesses() } catch (failure) { return [{ error: failure.message }] }
  })()
  for (const [name, record] of Object.entries(result.servers)) {
    record.exit_code = children.get(name)?.exitCode ?? record.exit_code ?? null
    record.signal = children.get(name)?.signalCode ?? record.signal ?? null
    record.log_sha256 = existsSync(record.logPath) ? sha256(record.logPath) : null
    record.log_file = record.logPath ? record.logPath.slice(options.directory.length + 1) : null
    delete record.output
    delete record.spawnError
    delete record.logPath
  }
  for (const bot of bots) {
    const diagnostics = botDiagnostics.get(bot)
    if (diagnostics) result.clients[diagnostics.username] = diagnostics
  }
  result.passed = result.error === undefined
    && Object.values(result.checks).length > 0
    && Object.values(result.checks).every(Boolean)
    && Object.keys(result.servers).length === 3
    && Object.values(result.servers).every(server => server.exit_code === 0)
    && (!options.playerStateFaults || (result.intentional_restarts.length === 1
      && result.intentional_restarts[0].signal === 'SIGKILL'))
    && (!options.factoryStateFaults || (result.intentional_restarts.length === 3
      && result.intentional_restarts[0].signal === 'SIGKILL'
      && result.intentional_restarts.slice(1).every(run => run.exit_code === 0 && run.signal === null)))
    && (!options.arenaCluster || (result.intentional_restarts.length === 1 && result.intentional_restarts[0].signal === 'SIGKILL'
      && result.cluster_cleanup?.closed?.length === 3 && result.cluster_cleanup.process_exit_code === 0))
    && (!options.arenaOnly || options.arenaOutboxOnly || options.arenaCluster || (result.intentional_restarts.length === (options.arenaAuthority ? 4 : 2)
      && result.intentional_restarts[0].signal === 'SIGKILL' && result.intentional_restarts[1].exit_code === 0))
    && (!options.arenaOutboxOnly || result.intentional_restarts.length === 0
      && (options.arenaOutboxBaseline ? !result.arena_source_restarts
        : result.arena_source_restarts?.length === 1 && result.arena_source_restarts[0].exit_code === 0
          && result.arena_source_restarts[0].signal === null))
    && (!options.arenaAuthority || result.intentional_restarts.slice(2).every(run => run.exit_code === 0 && run.signal === null))
  writeFileSync(options.result, `${JSON.stringify(result, null, 2)}\n`)
  console.log(JSON.stringify(result, null, 2))
}

if (!result.passed) process.exitCode = 1

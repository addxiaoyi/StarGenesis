/** Shared design command I/O, current authorization and durable lifecycle on Paper/Folia. */
import assert from 'node:assert/strict'
import { spawn, spawnSync } from 'node:child_process'
import { createHash, generateKeyPairSync } from 'node:crypto'
import { appendFileSync, chmodSync, copyFileSync, cpSync, existsSync, mkdirSync, readFileSync, readdirSync, statSync, writeFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import net from 'node:net'
import { dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { parseArgs } from 'node:util'
import { captureBenchmarkServerIo, cleanupBenchmarkResources, monitorBenchmarkBot, waitForBenchmarkBot, writeBenchmarkResult } from './server_benchmark.mjs'
import { buildDesignCommandFixture } from './design_command_worker_fixture.mjs'
import { signDesignArtifact, signingKeyInfo } from './design_exchange.mjs'
import { signArenaReview, arenaReviewerKeyInfo } from './arena_review_sign.mjs'
import { inventoryItemText, offlinePlayerUuid } from './protocol_proxy_smoke_helpers.mjs'

const { values: args } = parseArgs({ options: {
  kind: { type: 'string' }, java: { type: 'string' }, 'server-jar': { type: 'string' },
  'plugin-jar': { type: 'string' }, 'runtime-directory': { type: 'string' }, directory: { type: 'string' },
  baseline: { type: 'boolean', default: false }, result: { type: 'string' }, eula: { type: 'string' }, 'client-module-directory': { type: 'string', default: '.work/arena-e2e' }
} })
for (const key of ['kind', 'java', 'server-jar', 'plugin-jar', 'runtime-directory', 'directory', 'result', 'eula']) assert.ok(args[key], `Missing --${key}`)
assert.ok(['paper', 'folia'].includes(args.kind))
assert.match(readFileSync(resolve(args.eula), 'utf8'), /^eula=true\s*$/m)
const directory = resolve(args.directory), runtime = resolve(args['runtime-directory'])
assert.ok(!existsSync(directory) || readdirSync(directory).length === 0, 'Use an empty test directory')
const java = resolve(args.java), pluginJar = resolve(args['plugin-jar']), serverJar = resolve(args['server-jar'])
const resultPath = resolve(args.result), data = join(directory, 'plugins', 'StarGenesis')
const serverLog = join(directory, 'server.log'), commandLog = join(directory, 'commands.log')
const require = createRequire(join(resolve(args['client-module-directory']), 'package.json'))
const { createBot } = require('mineflayer')
const sha = bytes => createHash('sha256').update(bytes).digest('hex')
const names = ['SgDsAdmin', 'SgDsPeer'], owners = names.map(offlinePlayerUuid)
const stores = ['design-trust','arena-review-trust','design-library','arena-reviews','published-designs','arena-matches']
function files() {
  const found = {}
  function visit(path, relative) {
    if (!existsSync(path)) return
    for (const entry of readdirSync(path, { withFileTypes: true })) {
      const child = join(path, entry.name), name = relative + '/' + entry.name
      if (entry.isDirectory()) visit(child, name)
      else if (entry.isFile() && !entry.name.endsWith('.tmp')) found[name] = sha(readFileSync(child))
    }
  }
  for (const store of stores) visit(join(data, store), store)
  return Object.fromEntries(Object.entries(found).sort(([a],[b]) => a.localeCompare(b)))
}
function snapshot(label) {
  const found = files(); result.snapshots[label] = found
  for (const name of Object.keys(found)) {
    const target = join(directory, 'snapshots', label, name); mkdirSync(dirname(target), { recursive: true }); copyFileSync(join(data,name),target)
  }
  writeBenchmarkResult(resultPath,result)
  return found
}
const result = { phase: 'P7/P10 shared design command worker', baseline: args.baseline, kind: args.kind, lifecycle: 'running', passed: false,
  started_at: new Date().toISOString(), checks: {}, lifecycles: [], owners, snapshots: {}, seals: [], signatures: {},
  script_sha256: sha(readFileSync(fileURLToPath(import.meta.url))), plugin_sha256: sha(readFileSync(pluginJar)),
  server_sha256: sha(readFileSync(serverJar)), scope: 'Two non-operator offline clients and server console on an owned isolated server. Fixture grants scoped permissions and adds bounded delays before original file operations in shared trust/archive/review/release stores. A 31.5-second hold exercises real queue expiry. Keys exist in ephemeral driver memory; only public data and signed fixtures are retained. Synthetic delays do not establish target-hardware or external acceptance.' }
const sleep = ms => new Promise(resolvePromise => setTimeout(resolvePromise, ms))
let server, monitor, bots = [], output = '', closing = false, failure, port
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
    await sleep(40)
  }
}
async function command(bot, text, expected) {
  await sleep(1100)
  const before = bot.messages.length; appendFileSync(commandLog, `${bot.username} > /genesis ${text}\n`); bot.chat(`/genesis ${text}`)
  await until(() => bot.messages.slice(before).some(line => line.includes(expected)), text)
  return bot.messages.slice(before)
}
async function consoleCommand(text, expected) {
  await sleep(300)
  const before = output.length; appendFileSync(commandLog, `CONSOLE > ${text}\n`); server.stdin.write(text + '\n')
  if (expected) await until(() => output.slice(before).includes(expected), text)
  return output.slice(before)
}
async function permission(index, name, allowed) {
  await consoleCommand(`designworker permission ${owners[index]} ${name} ${allowed}`, `SGDESIGNWORKER PERMISSION ${owners[index]} ${name}=${allowed}`)
}
async function arm(label, store, stage, millis=2500) {
  await consoleCommand(`designworker arm ${label} ${store} ${stage} ${millis} ${owners[0]}`, `SGDESIGNWORKER ARMED ${label}`)
}
async function batch(actor, commands) { await consoleCommand(`designworker batch ${actor} ${Buffer.from(commands.map(cmd => 'genesis '+cmd).join('\n')).toString('base64')}`) }
function markerIndex(marker, label) {
  // Labels can share prefixes (review-decision / review-decisions).
  assert.match(label, /^[a-z-]+$/)
  return output.search(new RegExp(`SGDESIGNWORKER ${marker} ${label}(?=\\s|$)`))
}
async function finished(label) {
  await until(() => ['RELEASED','HEARTBEAT','ENTITY'].every(marker => markerIndex(marker,label)>=0), label+' release',40000)
  check(label+'_storage_on_worker', new RegExp(`SGDESIGNWORKER HELD ${label} .*global=false thread=StarGenesis-design-commands-storage`).test(output),true)
  for (const marker of ['HEARTBEAT','ENTITY']) check(label+'_'+marker.toLowerCase()+'_before_release',
    markerIndex(marker,label)<markerIndex('RELEASED',label),true)
}
async function probe(label, store, stage, actor, text, expected) {
  const before=files(); await arm(label,store,stage)
  const resultStart=actor==='console'?output.length:bots[actor].messages.length
  const action=actor==='console'?consoleCommand('genesis '+text,expected):command(bots[actor],text,expected)
  action.catch(fail)
  await until(() => markerIndex('HELD',label)>=0,label+' held')
  const during=files()
  if(label==='release-publish') {
    const decision='arena-reviews/decisions/'+text.split(' ')[2]+'.decision'
    check(label+'_approval_precedes_publication',Boolean(during[decision])&&!before[decision])
    delete during[decision]
    snapshot('held-release-publish')
  }
  check(label+'_no_early_commit',JSON.stringify(during)===JSON.stringify(before))
  const observed=actor==='console'?output.slice(resultStart):bots[actor].messages.slice(resultStart).join('\n')
  check(label+'_no_early_reply',!observed.includes(expected))
  await finished(label); await action; snapshot(label)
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
  for (const name of names) bots.push(await connectBot(name))
}
async function connectBot(name) {
  const bot=createBot({host:'127.0.0.1',port,username:name,auth:'offline',version:'1.21.11'})
  bot.messages=[]
  monitorBenchmarkBot(bot,name,{events:[]},()=>closing||bot.plannedQuit,fail)
  bot.on('messagestr',message=>{bot.messages.push(message);appendFileSync(commandLog,`${name} < ${message}\n`)})
  await waitForBenchmarkBot(bot,name);assert.equal(bot.player.uuid,offlinePlayerUuid(name))
  return bot
}
async function stopServer(kill = false) {
  closing = true
  if (kill && monitor && !monitor.isClosed()) {
    check('clients_online_at_crash', bots.length === 2 && bots.every(b => !b._client.ended))
    server.kill('SIGKILL'); await Promise.race([monitor.completion, sleep(10000)])
    assert.ok(monitor.isClosed()); assert.equal(server.signalCode, 'SIGKILL')
  }
  const errors = await cleanupBenchmarkResources(bots, server, monitor)
  if (server && monitor && !monitor.isClosed()) { server.kill('SIGKILL'); await Promise.race([monitor.completion, sleep(5000)]) }
  assert.deepEqual(errors, []); if (server && !kill) assert.equal(server.exitCode, 0)
  bots = []; server = null; monitor = null
}
const publisherKey=generateKeyPairSync('ed25519').privateKey, publisher=signingKeyInfo(publisherKey)
const reviewerPem=generateKeyPairSync('ed25519').privateKey.export({type:'pkcs8',format:'pem'}), reviewer=arenaReviewerKeyInfo(reviewerPem)
const publisherPin=join(data,'design-trust',owners[1]+'.key'), reviewerPin=join(data,'arena-review-trust',owners[0]+'.key')
const trustPublisher=`design trust ${owners[1]} ${publisher.publicKeyBase64}`
const trustReviewer=`design reviewers trust ${owners[0]} ${reviewer.publicKeyBase64}`
function fixture(name,example) {
  const document=JSON.parse(readFileSync(resolve('stargenesis-design/src/main/resources/examples/'+example)))
  document.metadata.author=owners[1];document.metadata.id.value='worker:'+name;document.metadata.version='1.0.0'
  document.metadata.hash='';document.metadata.source='owned-command-worker-fixture';document.metadata.dependencies=[]
  document.metadata.permissions={publicRead:true,allowClone:true,editors:[]}
  const sealed=spawnSync(java,['-Xmx128m','-XX:ActiveProcessorCount=2','-cp',pluginJar,'dev.stargenesis.design.DesignExchangeCli','seal'],{input:JSON.stringify(document),timeout:30000})
  result.seals.push({name,pid:sealed.pid,exit_code:sealed.status});assert.equal(sealed.status,0,sealed.stderr.toString())
  const value=JSON.parse(sealed.stdout), signed=signDesignArtifact(sealed.stdout,publisherKey,owners[1])
  writeFileSync(join(directory,'fixtures',name+'.json'),sealed.stdout)
  writeFileSync(join(directory,'fixtures',name+'.sgdesign'),signed)
  writeFileSync(join(data,'design-imports',name+'.sgdesign'),signed)
  return {document:value,artifact:sha(signed),hash:value.metadata.hash}
}
function decision(name,value,outcome='approve',reason='') {
  const proof=signArenaReview({privateKeyPem:reviewerPem,hash:value.hash,reviewer:owners[0],decision:outcome,reason})
  writeFileSync(join(directory,'fixtures',name+'-decision.json'),JSON.stringify({hash:value.hash,reason,...proof},null,2)+'\n')
  result.signatures[name]={hash:value.hash,outcome,reason,signature:proof.signatureBase64}
  return proof.signatureBase64
}
try {
  mkdirSync(data,{recursive:true});mkdirSync(join(directory,'fixtures'));mkdirSync(join(directory,'snapshots'));mkdirSync(join(data,'design-imports'))
  copyFileSync(resolve(args.eula),join(directory,'eula.txt'))
  for(const name of ['cache','libraries','versions'])cpSync(join(runtime,name),join(directory,name),{recursive:true})
  mkdirSync(join(directory,'config'));copyFileSync(join(runtime,'config/paper-global.yml'),join(directory,'config/paper-global.yml'))
  copyFileSync(pluginJar,join(directory,'plugins/StarGenesis.jar'))
  result.fixture=buildDesignCommandFixture({java,pluginJar,runtime,directory})
  copyFileSync(result.fixture.path,join(directory,'plugins/SgDesignCommandFixture.jar'))
  writeFileSync(join(data,'config.yml'),'config-version: 1\nintegrations:\n  allow-real-settlement: false\n')
  writeFileSync(join(directory,'ops.json'),'[]\n')
  writeFileSync(join(directory,'fixtures/publisher.json'),JSON.stringify({author:owners[1],...publisher},null,2)+'\n')
  writeFileSync(join(directory,'fixtures/reviewer.json'),JSON.stringify({reviewer:owners[0],...reviewer},null,2)+'\n')
  const blueprint=fixture('blueprint','blueprint.json')
  const arenaA=fixture('arena-a','arena_ruleset-v2.json'),arenaB=fixture('arena-b','arena_ruleset-v2.json'),arenaC=fixture('arena-c','arena_ruleset-v2.json')
  const approvalA=decision('arena-a',arenaA),approvalB=decision('arena-b',arenaB),reason='Adjust the map before release',rejectionC=decision('arena-c',arenaC,'reject',reason)
  const socket=net.createServer();await new Promise(r=>socket.listen(0,'127.0.0.1',r));port=socket.address().port;await new Promise(r=>socket.close(r))
  writeFileSync(join(directory,'server.properties'),['server-ip=127.0.0.1',`server-port=${port}`,'online-mode=false','enable-rcon=false','view-distance=2','simulation-distance=2','spawn-protection=0','max-players=4','level-type=minecraft:flat','generate-structures=false','generator-settings={"layers":[{"block":"minecraft:bedrock","height":1}],"biome":"minecraft:plains"}',''].join('\n'))
  if(args.kind==='folia')writeFileSync(join(directory,'config/folia-global.yml'),'_version: 1\nthreaded-regions:\n  threads: 2\n')
  await startServer()
  await permission(0,'stargenesis.design.admin',true);await permission(0,'stargenesis.arena.review',true)
  snapshot('initial')
  await probe('publisher-trust','publisher','write',0,trustPublisher,'Trusted Ed25519 publisher')
  await probe('publisher-keys','publisher','read','console','design keys','Trusted design publishers | count=1')
  await probe('publisher-revoke','publisher','remove',0,`design revoke ${owners[1]}`,'Revoked design signing trust')
  check('publisher_pin_revoked',!existsSync(publisherPin));await consoleCommand('genesis '+trustPublisher,'Trusted Ed25519 publisher')
  await probe('reviewer-trust','reviewer','write','console',trustReviewer,'Trusted arena reviewer')
  await probe('reviewer-list','reviewer','read',0,'design reviewers list','Trusted arena reviewers | count=1')
  await probe('reviewer-revoke','reviewer','remove','console',`design reviewers revoke ${owners[0]}`,'Revoked arena reviewer signing trust')
  check('reviewer_pin_revoked',!existsSync(reviewerPin));await consoleCommand('genesis '+trustReviewer,'Trusted arena reviewer')
  await probe('archive-import','archive','write','console','design import blueprint','签名已验证，设计已归档')
  await probe('archive-list','archive','read',0,'design imports','Signed design archive | records=1')
  await probe('archive-inspect','archive','read','console','design inspect '+blueprint.artifact,'Signed design | artifact-sha256='+blueprint.artifact)
  await probe('library','archive','read',1,'blueprint library','蓝图设计目录 1/1 | 可见设计 1')
  await probe('arena-import','reviews','write','console','design import arena-a','规则集已提交审核')
  await consoleCommand('genesis design import arena-b','规则集已提交审核');await consoleCommand('genesis design import arena-c','规则集已提交审核')
  await probe('review-pending','reviews','read',0,'arena review','待审核竞技规则集 | records=3')
  await probe('review-candidate','reviews','read','console','arena candidate '+arenaA.hash,'Arena review candidate | '+arenaA.hash)
  await probe('review-approve','reviews','write',0,`arena approve ${arenaA.hash} ${approvalA}`,'已审核并发布 worker:arena-a')
  await probe('release-publish','releases','write',0,`arena approve ${arenaB.hash} ${approvalB}`,'已审核并发布 worker:arena-b')
  await probe('review-reject','reviews','write',0,`arena reject ${arenaC.hash} ${rejectionC} ${reason}`,'已拒绝该规则集')
  await probe('review-decisions','reviews','read','console','arena decisions','Arena review decisions | records=3')
  await probe('review-decision','reviews','read',0,'arena decision '+arenaA.hash,'publication=PUBLISHED')
  await probe('review-recover','reviews','read','console',`arena recover ${arenaB.hash} ${owners[0]} ${approvalB}`,'Recovered approved arena release worker:arena-b')
  await probe('release-list','releases','read',1,'arena releases','已发布竞技规则集 1/1')
  await probe('release-play','releases','read',1,'arena play worker:arena-a 1.0.0','竞技房间已创建')
  check('published_two_and_rejected_one',!existsSync(join(data,'published-designs',sha('worker:arena-c'))))
  const durableBefore=snapshot('after-commands')
  if(!args.baseline) {
    await arm('revoked-queued','publisher','read')
    const heldKeys=consoleCommand('genesis design keys','Trusted design publishers');heldKeys.catch(fail)
    await until(()=>output.includes('SGDESIGNWORKER HELD revoked-queued'),'revoked hold')
    const before=bots[0].messages.length
    await batch(owners[0],[`design revoke ${owners[1]}`]);await permission(0,'stargenesis.design.admin',false)
    await heldKeys;await finished('revoked-queued');await until(()=>bots[0].messages.slice(before).some(t=>t.includes('permission denied')),'queued revocation denied')
    check('revoked_permission_prevents_write',existsSync(publisherPin));snapshot('after-revoked')
    await permission(0,'stargenesis.design.admin',true)
    await arm('expired','publisher','write',31500)
    const expiryStart=output.length
    await batch('console',[trustPublisher,`design revoke ${owners[1]}`,`design reviewers revoke ${owners[0]}`])
    await until(()=>output.includes('SGDESIGNWORKER HELD expired'),'expiry hold');await finished('expired')
    await until(()=>(output.slice(expiryStart).match(/超过 30 秒/g)||[]).length===2,'two expired writes')
    check('expired_writes_not_applied',existsSync(publisherPin)&&existsSync(reviewerPin));snapshot('after-expiry')
    await arm('disconnect','publisher','read')
    const disconnectHold=consoleCommand('genesis design keys','Trusted design publishers');disconnectHold.catch(fail)
    await until(()=>output.includes('SGDESIGNWORKER HELD disconnect'),'disconnect hold')
    await batch(owners[0],[`design revoke ${owners[1]}`]);bots[0].plannedQuit=true;bots[0].quit('owned disconnect probe')
    await until(()=>bots[0]._client.ended,'client disconnected');await disconnectHold;await finished('disconnect')
    bots[0]=await connectBot(names[0]);await permission(0,'stargenesis.design.admin',true);await permission(0,'stargenesis.arena.review',true)
    await command(bots[0],'design keys','Trusted design publishers | count=1')
    check('disconnect_cancels_queued_write',existsSync(publisherPin));check('reconnected_gets_no_old_completion',!bots[0].messages.some(t=>t.includes('Revoked design signing trust')));snapshot('after-disconnect')
    await arm('shutdown','publisher','write')
    await batch('console',[trustPublisher,`design revoke ${owners[1]}`])
    await until(()=>output.includes('SGDESIGNWORKER HELD shutdown'),'shutdown hold');await stopServer()
    check('shutdown_admitted_write_retained',existsSync(publisherPin));snapshot('after-shutdown')
    const stopped=readFileSync(serverLog,'utf8');check('shutdown_waited_for_commit',stopped.lastIndexOf('SGDESIGNWORKER RELEASED shutdown')<stopped.lastIndexOf('StarGenesis stopped cleanly'))
    await startServer();check('restart_shared_records_identical',JSON.stringify(files())===JSON.stringify(durableBefore));snapshot('recovered')
    await consoleCommand('genesis design keys','Trusted design publishers | count=1')
    await permission(0,'stargenesis.design.admin',true);await command(bots[0],'design revoke '+owners[1],'Revoked design signing trust')
    check('new_connection_can_commit_after_restart',!existsSync(publisherPin));snapshot('final')
  } else snapshot('final')
  await stopServer();check('owned_lifecycles_exit',result.lifecycles.length===(args.baseline?1:2)&&result.lifecycles.every(l=>l.ready&&l.exit_code===0&&l.signal===null))
  result.lifecycle='completed';result.passed=Object.values(result.checks).every(Boolean)
} catch(error) {
  result.lifecycle='failed';result.error=error.stack??String(error)
  try {await stopServer()} catch(cleanup) {result.cleanup_error=cleanup.stack??String(cleanup)}
  process.exitCode=1
} finally {
  result.finished_at=new Date().toISOString()
  if(existsSync(serverLog))result.server_log_sha256=sha(readFileSync(serverLog))
  if(existsSync(commandLog))result.command_log_sha256=sha(readFileSync(commandLog))
  writeBenchmarkResult(resultPath,result)
  console.log(JSON.stringify({passed:result.passed,lifecycle:result.lifecycle,checks:Object.keys(result.checks).length,error:result.error}))
}

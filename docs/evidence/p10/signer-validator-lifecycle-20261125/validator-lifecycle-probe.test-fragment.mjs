
import childProcess from 'node:child_process'
import { syncBuiltinESMExports } from 'node:module'
import { MAX_ARTIFACT_BYTES } from './design_exchange.mjs'

test('validator lifecycle observation probe', { timeout: 20_000 }, async t => {
  const observations = []
  for (const stream of ['stdout', 'stderr']) {
    const directory = mkdtempSync(join(root, 'validator-probe-')), wrapper = join(directory, 'java')
    const fault = join(directory, 'fault'), marker = join(directory, 'waiting'), gate = join(directory, 'continue')
    privateWrite(fault, 'first invocation')
    privateWrite(wrapper, `#!/usr/bin/env node
import { existsSync, unlinkSync, writeFileSync } from 'node:fs'
import { spawn } from 'node:child_process'
if (existsSync(${JSON.stringify(fault)})) {
  unlinkSync(${JSON.stringify(fault)})
  process.stdin.resume()
  writeFileSync(${JSON.stringify(marker)}, 'waiting')
  const timer = setInterval(() => {
    if (existsSync(${JSON.stringify(gate)})) {
      clearInterval(timer)
      process.${stream}.write(Buffer.alloc(${MAX_ARTIFACT_BYTES + 8192 + 65536}, 120))
      setInterval(() => {}, 1000)
    }
  }, 10)
} else {
  const child = spawn(${JSON.stringify(java)}, process.argv.slice(2), { stdio: 'inherit' })
  child.once('error', () => { process.exitCode = 1 })
  child.once('exit', code => { process.exitCode = code ?? 1 })
}
`)
    chmodSync(wrapper, 0o700)
    const events = [], children = [], actualSpawn = childProcess.spawn
    t.mock.method(childProcess, 'spawn', (...args) => {
      const child = actualSpawn(...args)
      if (args[0] === wrapper) {
        children.push(child)
        events.push({ event: 'spawn', pid: child.pid })
        child.once('exit', (code, signal) => events.push({ event: 'exit', pid: child.pid, code, signal }))
        child.once('close', (code, signal) => events.push({ event: 'close', pid: child.pid, code, signal }))
      }
      return child
    })
    syncBuiltinESMExports()
    const f = await fixture(t, config => { config.validator.java = wrapper })
    const request = designRequest(), current = call(f, tls.author, '/v1/sign/design', request)
    let queued
    try {
      const deadline = Date.now() + 3_000
      while (!existsSync(marker) && Date.now() < deadline) await new Promise(done => setTimeout(done, 10))
      assert.equal(existsSync(marker), true)
      const received = once(f.server, 'request')
      queued = call(f, tls.author, '/v1/sign/design', designRequest())
      await received
      assert.equal((await call(f, tls.author, '/v1/keys')).status, 200)
      privateWrite(gate, 'continue')
      const rejected = await current, accepted = await queued
      assert.equal(rejected.body.error, 'VALIDATOR_OUTPUT_LIMIT'); assert.equal(rejected.status, 422)
      assert.equal(accepted.status, 200); assert.equal(f.audit.records.size, 1)
      await f.close()
      const failedPid = children[0].pid, nextPid = children[1].pid
      observations.push({ stream, events, failedPid, nextPid,
        nextStartedBeforeFailedExit: events.findIndex(e => e.event === 'spawn' && e.pid === nextPid)
          < events.findIndex(e => e.event === 'exit' && e.pid === failedPid),
        nextStartedBeforeFailedClose: events.findIndex(e => e.event === 'spawn' && e.pid === nextPid)
          < events.findIndex(e => e.event === 'close' && e.pid === failedPid),
        rejectedStatus: rejected.status, queuedStatus: accepted.status, durableRecords: f.audit.records.size,
        lockReleased: !existsSync(join(f.config.audit.directory, '.signer.lock')) })
    } finally {
      privateWrite(gate, 'continue')
      for (const child of children) if (child.exitCode === null && child.signalCode === null) child.kill('SIGKILL')
      await Promise.allSettled([current, queued])
      await f.close()
      t.mock.restoreAll(); syncBuiltinESMExports()
    }
  }
  t.diagnostic(JSON.stringify({ validatorLifecycleProbe: observations }))
})

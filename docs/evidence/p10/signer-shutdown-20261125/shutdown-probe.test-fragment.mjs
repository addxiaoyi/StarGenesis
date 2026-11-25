
test('probe closing with incomplete requests', async t => {
  const { connect } = await import('node:tls')
  const observations = []
  for (const kind of ['idle-tls', 'partial-headers', 'partial-body']) {
    const f = await fixture(t)
    let closing, ticker
    const socket = connect({ host: '127.0.0.1', port: f.server.address().port, ca: tls.ca,
      key: tls.author.key, cert: tls.author.cert })
    socket.on('error', () => {})
    try {
      const secure = once(f.server, 'secureConnection')
      await once(socket, 'secureConnect'); await secure
      if (kind === 'partial-headers') socket.write('POST /v1/sign/design HTTP/1.1\r\nHost: localhost\r\n')
      if (kind === 'partial-body') {
        const requestStarted = once(f.server, 'request')
        socket.write('POST /v1/sign/design HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\nContent-Length: 100000\r\n\r\n{')
        await requestStarted
        ticker = setInterval(() => { if (!socket.destroyed) socket.write(' ') }, 50)
      }
      await new Promise(resolvePromise => setTimeout(resolvePromise, 30))
      const began = performance.now()
      closing = f.close()
      let timer
      const closedBeforeClientCleanup = await Promise.race([closing.then(() => true),
        new Promise(resolvePromise => { timer = setTimeout(() => resolvePromise(false), 2_000) })])
      clearTimeout(timer)
      observations.push({ kind, closedBeforeClientCleanup, observedMs: performance.now() - began,
        auditRecords: f.audit.records.size, lockStillExists: existsSync(join(f.config.audit.directory, '.signer.lock')) })
    } finally {
      clearInterval(ticker); socket.destroy()
      if (closing) await closing
    }
  }
  t.diagnostic(JSON.stringify({ shutdownProbe: observations }))
})

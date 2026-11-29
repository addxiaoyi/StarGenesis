import assert from 'node:assert/strict'
import { benchmarkMeasurementWindow, evaluateGcHeapGate } from './tools/server_benchmark.mjs'
import { evaluateGcHeapGate as oldGate } from './baseline-tools/server_benchmark.mjs'

const begin = Date.parse('2026-11-25T00:00:00.000Z')
const line = (ms, id, heap) =>
  `[${new Date(begin + ms).toISOString()}][1800s][info][gc] GC(${id}) Pause Young (Normal) ${heap}M->120M(512M) 1.000ms`
for (const extra of [1, 249, 499, 500, 501, 600, 999]) {
  const end = 1800000 + extra
  for (const offset of [-1, 0, 1, 250, 500]) {
    const window = benchmarkMeasurementWindow(begin, begin + end)
    const log = [line(1000, 1, 434), line(end + offset, 2, 490)].join('\n')
    const current = evaluateGcHeapGate(log, window.benchmark_started_at, window.measured_duration_seconds)
    const baseline = oldGate(log, window.benchmark_started_at, Math.round(end / 1000))
    assert.equal(current.passed, offset > 0)
    console.log(JSON.stringify({window,offset,expected_passed:offset>0,log,current,baseline}))
  }
}

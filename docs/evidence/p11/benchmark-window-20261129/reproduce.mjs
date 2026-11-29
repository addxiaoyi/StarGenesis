import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { evaluateGcHeapGate } from './baseline-tools/server_benchmark.mjs'

const source = readFileSync(new URL('./baseline-tools/server_benchmark.mjs', import.meta.url), 'utf8')
assert.ok(source.includes('result.measured_duration_seconds = Math.round((Date.now() - benchmarkStarted) / 1000)'))
const start = '2026-11-25T00:00:00.000Z'
const line = (millis, id, heap) =>
  `[${new Date(Date.parse(start) + millis).toISOString()}][1800s][info][gc] GC(${id}) Pause Young (Normal) ${heap}M->120M(512M) 1.000ms`
const cases = [
  { name: 'valid-final-peak-missed', actual_ms: 1800400, peak_ms: 1800200, expected: false },
  { name: 'shutdown-peak-included', actual_ms: 1800600, peak_ms: 1800800, expected: true }
]
for (const entry of cases) {
  const log = [line(1000, 1, 434), line(entry.peak_ms, 2, 490)].join('\n')
  const rounded = evaluateGcHeapGate(log, start, Math.round(entry.actual_ms / 1000))
  const exact = evaluateGcHeapGate(log, start, entry.actual_ms / 1000)
  assert.equal(exact.passed, entry.expected)
  assert.notEqual(rounded.passed, entry.expected)
  console.log(JSON.stringify({ ...entry, rounded_gate: rounded, exact_gate: exact }))
}

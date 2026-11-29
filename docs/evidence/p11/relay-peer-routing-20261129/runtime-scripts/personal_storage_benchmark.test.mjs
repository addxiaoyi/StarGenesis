import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import test from 'node:test'
import { decodePersonalRecord } from './personal_storage_benchmark.mjs'
import { parseArguments } from './server_benchmark.mjs'

const owner = '00000000-0000-0000-0000-000000000001'
const golden = () => Buffer.from('534750530000000100000000000000000000000000000001000770726f6772616d'
  + '00000002000564726166740000000101000573617665640000000102'
  + '3644f35da28d07693e547b45421db5e6c1bd14165ce337f99e8d68f326b9b5a2', 'hex')

test('workload records require the exact owner, domain, checksum and complete payload', () => {
  assert.deepEqual(decodePersonalRecord(golden(), owner, 'program'), new Map([['draft', Buffer.from([1])], ['saved', Buffer.from([2])]]))
  assert.throws(() => decodePersonalRecord(golden(), owner.replace(/1$/, '2'), 'program'))
  assert.throws(() => decodePersonalRecord(golden(), owner, 'arena'))
  for (let index = 0; index < golden().length; index++) {
    const bytes = golden(); bytes[index] ^= 1
    assert.throws(() => decodePersonalRecord(bytes, owner, 'program'))
  }
  const bytes = golden(); bytes.writeInt32BE(33, 56)
  createHash('sha256').update(bytes.subarray(0, -32)).digest().copy(bytes, bytes.length - 32)
  assert.throws(() => decodePersonalRecord(bytes, owner, 'program'), /Truncated record/)
})

test('personal workload is explicit and factory remains the default', () => {
  const args = ['--kind', 'paper', '--server-jar', 'paper.jar', '--plugin-jar', 'plugin.jar', '--runtime-directory',
    'runtime', '--directory', 'server', '--result', 'result.json', '--accept-eula']
  assert.equal(parseArguments(args).workload, 'factory')
  assert.equal(parseArguments([...args, '--workload', 'personal-storage']).workload, 'personal-storage')
  assert.throws(() => parseArguments([...args, '--workload', 'personal']), /workload/)
})

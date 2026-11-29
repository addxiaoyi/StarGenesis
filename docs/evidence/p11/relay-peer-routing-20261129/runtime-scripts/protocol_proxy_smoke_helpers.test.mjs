import assert from 'node:assert/strict'
import test from 'node:test'
import { capturedFactoryRequest, componentText, inventoryItemText, offlinePlayerUuid } from './protocol_proxy_smoke_helpers.mjs'

test('captures the original factory request after its outbox has already been acknowledged', () => {
  const id = '12345678-1234-1234-1234-123456789abc'
  const identity = Buffer.from(id.replaceAll('-', ''), 'hex')
  const packet = Buffer.alloc(95)
  packet.writeUInt32BE(0x53474643); packet.writeUInt32BE(1, 4)
  packet.writeUInt16BE(5, 9); packet.write('hub_a', 11)
  packet.writeUInt16BE(5, 16); packet.write('hub_b', 18)
  identity.copy(packet, 23)
  const response = Buffer.from(packet); response[8] = 1
  const other = Buffer.from(packet); other[23] ^= 1; identity.copy(other, 39)
  const malformed = Buffer.from(packet); malformed.writeUInt16BE(65535, 16)
  const prefix = [response, other, malformed].map(p => `SGPEER PACKET ${p.toString('base64')}\n`).join('')
  assert.equal(capturedFactoryRequest(prefix, id), null)
  assert.equal(capturedFactoryRequest(`${prefix}SGPEER PACKET ${packet.subarray(0, 40).toString('base64')}\n`, id), null)
  const line = `SGPEER PACKET ${packet.toString('base64')}\r\n`
  for (let offset = 0; offset < line.length; offset++)
    assert.equal(capturedFactoryRequest(prefix + line.slice(0, offset), id), null)
  assert.deepEqual(capturedFactoryRequest(prefix + line, id), packet)
  assert.deepEqual(capturedFactoryRequest(`${prefix}SGPEER PACKET ${packet.toString('base64')}\n`, id), packet)
})

test('computes the standard deterministic offline player UUID', () => {
  assert.equal(offlinePlayerUuid('SgRelaySource'), 'ed72fb90-7439-3e52-94a4-639a0a05eff3')
  assert.equal(offlinePlayerUuid('SgRelayTarget'), 'd0b5e70c-681a-3409-b706-b8dcb1ff5dce')
})

test('reads plain and serialized chat components', () => {
  assert.equal(componentText('plain text'), 'plain text')
  assert.equal(componentText('{"text":"Hello","extra":[{"text":" world"}]}'), 'Hello world')
  assert.equal(componentText([{ text: 'one' }, { text: 'two' }]), 'onetwo')
})

test('extracts inventory labels and lore from Mineflayer item metadata', () => {
  assert.match(inventoryItemText({
    customName: '{"text":"来自 SgRelaySource"}',
    customLore: ['genesis:protocol', '载荷 sequence=2:42']
  }), /载荷 sequence=2:42/)
})

test('extracts payload lore encoded in nested Minecraft NBT', () => {
  const item = {
    nbt: {
      type: 'compound',
      value: {
        components: {
          type: 'compound',
          value: {
            'minecraft:lore': {
              type: 'list',
              value: {
                type: 'string',
                value: ['载荷 sequence=2:42']
              }
            }
          }
        }
      }
    }
  }
  assert.match(inventoryItemText(item), /载荷 sequence=2:42/)
})

import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'
import { setTimeout as delay } from 'node:timers/promises'

const timeout = 3000

export async function verifyRoom(port) {
  assert.ok(Number.isInteger(port) && port > 0 && port <= 65535, 'Expected local TCP port')
  const host = '127.0.0.1:' + port
  const ids = { owner: randomUUID(), member: randomUUID(), outsider: randomUUID() }
  const clients = []
  let roomId

  function request(nickName, operateType) {
    return { nickName, operateType, roomId, 'x-pt-local-id': ids[nickName], 'x-pt-stamp': Date.now() }
  }

  async function post(user, operation, extra = {}, expected = '0000') {
    const res = await fetch('http://' + host + '/api/room-operate', {
      method: 'POST', redirect: 'error', signal: AbortSignal.timeout(timeout),
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ ...request(user, operation), ...extra })
    })
    assert.equal(res.status, 200, operation)
    const { code, data } = await res.json()
    console.log(user, operation, code)
    assert.equal(code, expected, user + ' ' + operation)
    return data
  }

  async function connect(user, expectedName) {
    const ws = new WebSocket('ws://' + host + '/ws')
    const messages = []
    let failure
    const send = op => ws.send(JSON.stringify(request(user, op)))
    ws.onmessage = ({ data }) => {
      try { messages.push(JSON.parse(data)) }
      catch { failure = new Error(user + ' invalid WS message') }
    }
    ws.onerror = () => { failure = new Error(user + ' WS error') }

    async function waitFor(type, match = () => true, start = 0) {
      const end = performance.now() + timeout
      while (performance.now() < end) {
        if (failure) throw failure
        if (type === 'closed' && ws.readyState === WebSocket.CLOSED) return
        const msg = messages.find((m, i) => i >= start && m.responseType === type && match(m))
        if (msg) return msg
        assert.notEqual(ws.readyState, WebSocket.CLOSED, user + ' closed before ' + type)
        await delay(10)
      }
      throw new Error(user + ' timeout waiting for ' + type)
    }

    async function heartbeat() {
      const start = messages.length
      send('HEARTBEAT')
      await waitFor('HEARTBEAT', () => true, start)
    }
    const client = { user, ws, messages, heartbeat, waitFor }
    clients.push(client)
    await waitFor('CONNECTED')
    send('FIRST_SEND')
    if (user === 'outsider') {
      await waitFor('closed')
      assert.deepEqual(messages.map(m => m.responseType), ['CONNECTED'])
      return
    }
    const { roomStatus } = await waitFor('NEW_STATUS')
    assert.equal(roomStatus.roomId, roomId)
    assert.equal(roomStatus.roomName, expectedName)
    await waitFor('CHAT_HISTORY')
    await waitFor('ROOM_NOTICE_HISTORY')
    return client
  }

  try {
    const created = await post('owner', 'CREATE', {
      roomName: 'before', roomData: { infoType: 'podcast', audioUrl: 'https://example.invalid/01a.mp3' }
    })
    roomId = created.roomId
    assert.ok(typeof roomId === 'string' && roomId.length > 0)
    assert.deepEqual(created.participants, [])
    const owner = await post('owner', 'ENTER')
    const member = await post('member', 'ENTER')
    assert.ok(owner.guestId && member.guestId)
    assert.notEqual(owner.guestId, member.guestId)
    assert.deepEqual([owner.iamOwner, member.iamOwner], ['Y', 'N'])
    assert.deepEqual([owner.roomRole, member.roomRole], ['owner', 'member'])
    const a = await connect('owner', 'before')
    const b = await connect('member', 'before')

    async function rename(roomName) {
      await post('owner', 'SET_ROOM_NAME', { roomName })
      for (const client of [a, b]) {
        await client.waitFor('ROOM_INFO', m => m.roomInfo.roomId === roomId && m.roomInfo.roomName === roomName)
      }
    }

    await rename('after')
    await post('member', 'SET_ROOM_NAME', { roomName: 'denied' }, 'E4003')
    await Promise.all([a.heartbeat(), b.heartbeat()])
    assert.equal((await post('member', 'HEARTBEAT')).roomName, 'after')
    await rename('final')
    await Promise.all([a.heartbeat(), b.heartbeat()])
    b.ws.close()
    await b.waitFor('closed')
    const reconnected = await connect('member', 'final')
    await connect('outsider')
    for (const client of [a, reconnected]) assert.equal(client.ws.readyState, WebSocket.OPEN)

    for (const client of [a, b, reconnected]) {
      const { user, messages } = client
      const renames = messages.filter(m => m.responseType === 'ROOM_INFO' && m.roomInfo.roomName != null)
      assert.deepEqual(renames.map(m => m.roomInfo.roomName), client === reconnected ? [] : ['after', 'final'], user)
      for (const m of messages) {
        assert.ok(!m.roomNotice?.content?.includes('denied'))
        assert.ok(!m.roomNotices?.some(n => n.content.includes('denied')))
      }
    }
  } finally {
    for (const { user, ws, messages } of clients) {
      const sequence = messages.map(m => {
        const name = m.roomInfo?.roomName ?? m.roomStatus?.roomName
        return m.responseType + (name ? '(' + name + ')' : '')
      })
      console.log(user, sequence.join(' → '), 'notices=' + messages.filter(m => m.responseType === 'ROOM_NOTICE').length)
      ws.close()
    }
  }
}

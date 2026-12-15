import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'
import { setTimeout as delay } from 'node:timers/promises'

const timeout = 3000

function track(id, title) {
  return {
    id,
    sourceType: 'audio',
    title,
    artist: 'artist-' + id,
    audioUrl: 'https://example.invalid/' + id + '.mp3'
  }
}

export async function verifyPlaybackQueueChat(port) {
  assert.ok(Number.isInteger(port) && port > 0 && port <= 65535, 'Expected local TCP port')
  const host = '127.0.0.1:' + port
  const ids = { owner: randomUUID(), member: randomUUID() }
  const clients = []
  let roomId

  function req(user, operateType, extra = {}) {
    return { nickName: user, operateType, roomId, 'x-pt-local-id': ids[user], 'x-pt-stamp': Date.now(), ...extra }
  }

  async function post(user, operation, extra = {}, expected = '0000') {
    const res = await fetch('http://' + host + '/api/room-operate', {
      method: 'POST', redirect: 'error', signal: AbortSignal.timeout(timeout),
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify(req(user, operation, extra))
    })
    assert.equal(res.status, 200, user + ' ' + operation)
    const body = await res.json()
    console.log('HTTP', user, operation, body.code)
    assert.equal(body.code, expected, user + ' ' + operation)
    return body.data
  }

  async function connect(user) {
    const ws = new WebSocket('ws://' + host + '/ws')
    const messages = []
    let failure
    const send = (op, extra = {}) => ws.send(JSON.stringify(req(user, op, extra)))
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
        if (type !== 'closed') assert.notEqual(ws.readyState, WebSocket.CLOSED, user + ' closed before ' + type)
        await delay(10)
      }
      throw new Error(user + ' timeout waiting for ' + type)
    }

    async function heartbeat() {
      const start = messages.length
      send('HEARTBEAT')
      await waitFor('HEARTBEAT', () => true, start)
    }

    const client = { user, ws, messages, send, heartbeat, waitFor }
    clients.push(client)
    await waitFor('CONNECTED')
    send('FIRST_SEND')
    client.initialStatus = (await waitFor('NEW_STATUS')).roomStatus
    client.initialChat = (await waitFor('CHAT_HISTORY')).chatMessages
    await waitFor('ROOM_NOTICE_HISTORY')
    return client
  }

  try {
    // C1: Create room with initial queue
    const created = await post('owner', 'CREATE', {
      roomName: 'media-room',
      roomData: {
        infoType: 'podcast',
        audioUrl: 'https://example.invalid/t1.mp3',
        title: 'Track 1',
        queue: { items: [track('t1', 'Track 1'), track('t2', 'Track 2')], currentIndex: 0, playMode: 'sequence' }
      }
    })
    roomId = created.roomId
    assert.deepEqual(created.queue.items.map(i => i.id), ['t1', 't2'])
    assert.equal(created.currentIndex, 0)
    assert.equal(created.currentItemId, 't1')
    assert.equal(created.playMode, 'sequence')

    const owner = await post('owner', 'ENTER')
    const member = await post('member', 'ENTER')
    const wsO = await connect('owner')
    const wsM = await connect('member')
    assert.equal(wsO.initialStatus.currentItemId, 't1')
    assert.equal(wsM.initialStatus.queue.items.length, 2)

    // C2: Playback sync
    let sO = wsO.messages.length, sM = wsM.messages.length
    wsO.send('SET_PLAYER', { playStatus: 'PLAYING', speedRate: '1.2', contentStamp: 12345 })
    for (const [c, s] of [[wsO, sO], [wsM, sM]]) {
      const m = await c.waitFor('NEW_STATUS', x => x.roomStatus.playStatus === 'PLAYING', s)
      assert.equal(m.roomStatus.speedRate, '1.2')
      assert.equal(m.roomStatus.contentStamp, 12345)
      assert.equal(m.roomStatus.operator, owner.guestId)
    }
    console.log('WS owner SET_PLAYER PLAYING 1.2 12345')

    sO = wsO.messages.length; sM = wsM.messages.length
    wsM.send('SET_PLAYER', { playStatus: 'PAUSED', speedRate: '1', contentStamp: 15000 })
    for (const [c, s] of [[wsO, sO], [wsM, sM]]) {
      const m = await c.waitFor('NEW_STATUS', x => x.roomStatus.playStatus === 'PAUSED' && x.roomStatus.contentStamp === 15000, s)
      assert.equal(m.roomStatus.operator, member.guestId)
    }
    console.log('WS member SET_PLAYER PAUSED 1 15000')

    // C3: Append queue & play next
    sO = wsO.messages.length; sM = wsM.messages.length
    wsM.send('APPEND_QUEUE', { items: [track('t3', 'Track 3'), track('t4', 'Track 4')] })
    for (const [c, s] of [[wsO, sO], [wsM, sM]]) {
      const m = await c.waitFor('NEW_STATUS', x => x.roomStatus.queue?.items?.length === 4, s)
      assert.deepEqual(m.roomStatus.queue.items.map(i => i.id), ['t1', 't2', 't3', 't4'])
      assert.equal(m.roomStatus.currentItemId, 't1')
      await c.waitFor('ROOM_NOTICE', x => x.roomNotice.type === 'queue', s)
    }
    console.log('WS member APPEND_QUEUE len=4')

    sO = wsO.messages.length; sM = wsM.messages.length
    wsM.send('QUEUE_PLAY_NEXT', { itemId: 't4' })
    for (const [c, s] of [[wsO, sO], [wsM, sM]]) {
      const m = await c.waitFor('NEW_STATUS', x => x.roomStatus.queue?.items?.[1]?.id === 't4', s)
      assert.deepEqual(m.roomStatus.queue.items.map(i => i.id), ['t1', 't4', 't2', 't3'])
      assert.equal(m.roomStatus.currentIndex, 0)
      assert.equal(m.roomStatus.currentItemId, 't1')
    }
    console.log('WS member QUEUE_PLAY_NEXT order=t1,t4,t2,t3')

    // C4: Switch queue index & auto advance dedup
    sO = wsO.messages.length; sM = wsM.messages.length
    wsO.send('SET_QUEUE_INDEX', { index: 1 })
    for (const [c, s] of [[wsO, sO], [wsM, sM]]) {
      const m = await c.waitFor('NEW_STATUS', x => x.roomStatus.currentItemId === 't4', s)
      assert.equal(m.roomStatus.currentIndex, 1)
      assert.equal(m.roomStatus.playStatus, 'PLAYING')
      assert.equal(m.roomStatus.contentStamp, 0)
      assert.equal(m.roomStatus.content.audioUrl, 'https://example.invalid/t4.mp3')
    }
    console.log('WS owner SET_QUEUE_INDEX t4')

    sO = wsO.messages.length; sM = wsM.messages.length
    wsO.send('ADVANCE_QUEUE', { direction: 'auto', fromIndex: 1 })
    for (const [c, s] of [[wsO, sO], [wsM, sM]]) {
      const m = await c.waitFor('NEW_STATUS', x => x.roomStatus.currentItemId === 't2', s)
      assert.equal(m.roomStatus.currentIndex, 2)
    }
    // Stale duplicate auto-advance with fromIndex=1 must be ignored
    const afterAdvO = wsO.messages.length
    wsM.send('ADVANCE_QUEUE', { direction: 'auto', fromIndex: 1 })
    await wsM.heartbeat()
    await wsO.heartbeat()
    assert.equal(wsO.messages.slice(afterAdvO).filter(m => m.responseType === 'NEW_STATUS').length, 0)
    console.log('WS ADVANCE_QUEUE auto=t2 duplicate_ignored=true')

    // C5: Play mode single, remove non-current, skip at end, remove current
    sO = wsO.messages.length; sM = wsM.messages.length
    wsO.send('SET_PLAY_MODE', { playMode: 'single' })
    for (const [c, s] of [[wsO, sO], [wsM, sM]]) {
      await c.waitFor('NEW_STATUS', x => x.roomStatus.playMode === 'single', s)
    }
    sO = wsO.messages.length; sM = wsM.messages.length
    wsO.send('ADVANCE_QUEUE', { direction: 'auto', fromIndex: 2 })
    for (const [c, s] of [[wsO, sO], [wsM, sM]]) {
      const m = await c.waitFor('NEW_STATUS', x => x.roomStatus.currentItemId === 't2' && x.roomStatus.contentStamp === 0, s)
      assert.equal(m.roomStatus.currentIndex, 2)
    }
    sO = wsO.messages.length; sM = wsM.messages.length
    wsO.send('SET_PLAY_MODE', { playMode: 'sequence' })
    for (const [c, s] of [[wsO, sO], [wsM, sM]]) {
      await c.waitFor('NEW_STATUS', x => x.roomStatus.playMode === 'sequence', s)
    }
    sO = wsO.messages.length; sM = wsM.messages.length
    wsO.send('QUEUE_REMOVE_ITEM', { itemId: 't3' })
    for (const [c, s] of [[wsO, sO], [wsM, sM]]) {
      const m = await c.waitFor('NEW_STATUS', x => x.roomStatus.queue?.items?.length === 3, s)
      assert.deepEqual(m.roomStatus.queue.items.map(i => i.id), ['t1', 't4', 't2'])
      assert.equal(m.roomStatus.currentItemId, 't2')
    }
    sO = wsO.messages.length; sM = wsM.messages.length
    wsO.send('QUEUE_SKIP_CURRENT')
    for (const [c, s] of [[wsO, sO], [wsM, sM]]) {
      const m = await c.waitFor('NEW_STATUS', x => x.roomStatus.playStatus === 'PAUSED' && x.roomStatus.contentStamp === 0, s)
      assert.equal(m.roomStatus.currentItemId, 't2')
    }
    sO = wsO.messages.length; sM = wsM.messages.length
    wsO.send('QUEUE_REMOVE_ITEM', { itemId: 't2' })
    for (const [c, s] of [[wsO, sO], [wsM, sM]]) {
      const m = await c.waitFor('NEW_STATUS', x => x.roomStatus.queue?.items?.length === 2, s)
      assert.deepEqual(m.roomStatus.queue.items.map(i => i.id), ['t1', 't4'])
      assert.equal(m.roomStatus.currentIndex, 1)
      assert.equal(m.roomStatus.currentItemId, 't4')
    }
    console.log('WS QUEUE_MODE_REMOVE_SKIP current=t4 len=2')

    // C6: Chat validation, rate limit, reconnect history
    sM = wsM.messages.length; sO = wsO.messages.length
    wsM.send('CHAT_SEND', { content: '   ' })
    const blankErr = await wsM.waitFor('OPERATION_ERROR', x => x.operationError.operateType === 'CHAT_SEND', sM)
    assert.equal(blankErr.operationError.roomId, roomId)
    for (let i = 1; i <= 5; i++) {
      const text = 'msg-' + i
      sO = wsO.messages.length; sM = wsM.messages.length
      wsM.send('CHAT_SEND', { content: text })
      for (const [c, s] of [[wsO, sO], [wsM, sM]]) {
        const msg = await c.waitFor('CHAT_MESSAGE', x => x.chatMessage.content === text, s)
        assert.equal(msg.chatMessage.senderId, member.guestId)
        assert.equal(msg.chatMessage.senderName, 'member')
      }
    }
    sM = wsM.messages.length; sO = wsO.messages.length
    wsM.send('CHAT_SEND', { content: 'msg-6-blocked' })
    await wsM.waitFor('OPERATION_ERROR', x => x.operationError.operateType === 'CHAT_SEND', sM)
    await wsO.heartbeat()
    assert.equal(wsO.messages.slice(sO).filter(m => m.responseType === 'CHAT_MESSAGE').length, 0)
    console.log('WS CHAT_SEND ok=5 rate_limited=true')

    wsM.ws.close()
    await wsM.waitFor('closed')
    const wsM2 = await connect('member')
    assert.deepEqual(wsM2.initialChat.map(m => m.content), ['msg-1', 'msg-2', 'msg-3', 'msg-4', 'msg-5'])
    assert.equal(wsM2.initialStatus.currentItemId, 't4')
    assert.deepEqual(wsM2.initialStatus.queue.items.map(i => i.id), ['t1', 't4'])
    console.log('WS RECONNECT chat_history=5 current=t4')

    // C7: Permission 3-switch enforcement
    sO = wsO.messages.length; sM = wsM2.messages.length
    await post('owner', 'SET_ROOM_PERMISSIONS', {
      permissions: {
        memberCanControlPlayback: false,
        memberCanManageQueue: false,
        memberCanImportPlaylist: false
      }
    })
    for (const [c, s] of [[wsO, sO], [wsM2, sM]]) {
      await c.waitFor('ROOM_INFO', x => x.roomInfo.everyoneCanOperatePlayer === 'N', s)
    }

    const beforeDeniedO = wsO.messages.length
    const deniedOps = [
      ['SET_PLAYER', { playStatus: 'PLAYING', speedRate: '1', contentStamp: 100 }],
      ['SET_QUEUE_INDEX', { index: 0 }],
      ['ADVANCE_QUEUE', { direction: 'prev', fromIndex: 1 }],
      ['SET_PLAY_MODE', { playMode: 'shuffle' }],
      ['APPEND_QUEUE', { items: [track('t9', 'Denied')] }],
      ['QUEUE_PLAY_NEXT', { itemId: 't1' }],
      ['QUEUE_REMOVE_ITEM', { itemId: 't1' }],
      ['QUEUE_SKIP_CURRENT', {}],
      ['IMPORT_PLAYLIST', { link: 'https://example.invalid/playlist/1' }]
    ]
    for (const [op, extra] of deniedOps) {
      const start = wsM2.messages.length
      wsM2.send(op, extra)
      const err = await wsM2.waitFor('OPERATION_ERROR', x => x.operationError.operateType === op, start)
      assert.equal(err.operationError.roomId, roomId)
    }
    await wsO.heartbeat()
    assert.equal(wsO.messages.slice(beforeDeniedO).filter(m => m.responseType === 'NEW_STATUS').length, 0)
    console.log('WS PERMISSIONS_DENIED count=' + deniedOps.length)

    // Owner still operates freely
    sO = wsO.messages.length; sM = wsM2.messages.length
    wsO.send('SET_PLAYER', { playStatus: 'PLAYING', speedRate: '1.5', contentStamp: 2000 })
    for (const [c, s] of [[wsO, sO], [wsM2, sM]]) {
      const m = await c.waitFor('NEW_STATUS', x => x.roomStatus.playStatus === 'PLAYING' && x.roomStatus.contentStamp === 2000, s)
      assert.equal(m.roomStatus.speedRate, '1.5')
    }
    sO = wsO.messages.length; sM = wsM2.messages.length
    wsO.send('APPEND_QUEUE', { items: [track('t5', 'Track 5')] })
    for (const [c, s] of [[wsO, sO], [wsM2, sM]]) {
      const m = await c.waitFor('NEW_STATUS', x => x.roomStatus.queue?.items?.length === 3, s)
      assert.deepEqual(m.roomStatus.queue.items.map(i => i.id), ['t1', 't4', 't5'])
    }
    console.log('WS OWNER_STILL_ALLOWED len=3')
  } finally {
    for (const { ws } of clients) {
      if (ws.readyState === WebSocket.OPEN || ws.readyState === WebSocket.CONNECTING) ws.close()
    }
  }
}

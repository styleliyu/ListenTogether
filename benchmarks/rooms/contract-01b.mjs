import assert from 'node:assert/strict'
import { randomUUID } from 'node:crypto'
import { setTimeout as delay } from 'node:timers/promises'

const timeout = 3000

function createHarness(port) {
  assert.ok(Number.isInteger(port) && port > 0 && port <= 65535, 'Expected local TCP port')
  const host = '127.0.0.1:' + port
  const ids = {}
  const clients = []

  function idOf(user) {
    if (!ids[user]) ids[user] = randomUUID()
    return ids[user]
  }

  function request(roomId, user, operateType) {
    return { nickName: user, operateType, roomId, 'x-pt-local-id': idOf(user), 'x-pt-stamp': Date.now() }
  }

  async function post(roomId, user, operation, extra = {}, expected = '0000') {
    const res = await fetch('http://' + host + '/api/room-operate', {
      method: 'POST', redirect: 'error', signal: AbortSignal.timeout(timeout),
      headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ ...request(roomId, user, operation), ...extra })
    })
    assert.equal(res.status, 200, user + ' ' + operation)
    const body = await res.json()
    console.log(user, operation, body.code)
    assert.equal(body.code, expected, user + ' ' + operation)
    return body.data
  }

  async function connect(roomId, user, { expectClosed = false, expectedName } = {}) {
    const ws = new WebSocket('ws://' + host + '/ws')
    const messages = []
    let failure
    const send = (op, extra = {}) => ws.send(JSON.stringify({ ...request(roomId, user, op), ...extra }))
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
    if (expectClosed) {
      await waitFor('closed')
      assert.deepEqual(messages.map(m => m.responseType), ['CONNECTED'])
      return client
    }
    const statusMsg = await waitFor('NEW_STATUS')
    assert.equal(statusMsg.roomStatus.roomId, roomId)
    if (expectedName != null) assert.equal(statusMsg.roomStatus.roomName, expectedName)
    await waitFor('CHAT_HISTORY')
    await waitFor('ROOM_NOTICE_HISTORY')
    client.initialStatus = statusMsg.roomStatus
    return client
  }

  function closeAll() {
    for (const { ws } of clients) {
      if (ws.readyState === WebSocket.OPEN || ws.readyState === WebSocket.CONNECTING) ws.close()
    }
  }

  return { post, connect, closeAll }
}

export async function verifyLifecycleCompat(port) {
  const h = createHarness(port)
  try {
    // --- Scenario A: Temporary room ---
    console.log('SECTION A temp-room')
    const temp = await h.post(undefined, 'alice', 'CREATE', {
      roomName: 'temp-init',
      roomData: { infoType: 'podcast', audioUrl: 'https://example.invalid/01b-temp.mp3' }
    })
    const tempId = temp.roomId
    assert.equal(temp.isPersistent, false)
    assert.deepEqual(temp.participants, [])

    const alice = await h.post(tempId, 'alice', 'ENTER')
    const bob = await h.post(tempId, 'bob', 'ENTER')
    const carol = await h.post(tempId, 'carol', 'ENTER')
    assert.equal(new Set([alice.guestId, bob.guestId, carol.guestId]).size, 3)
    assert.deepEqual([alice.iamOwner, bob.iamOwner, carol.iamOwner], ['Y', 'N', 'N'])
    assert.equal(alice.ownerGuestId, alice.guestId)
    assert.equal(bob.ownerGuestId, alice.guestId)

    const wsA = await h.connect(tempId, 'alice', { expectedName: 'temp-init' })
    const wsB = await h.connect(tempId, 'bob', { expectedName: 'temp-init' })
    const wsC = await h.connect(tempId, 'carol', { expectedName: 'temp-init' })
    assert.deepEqual(wsA.initialStatus.permissions, {
      memberCanControlPlayback: true, memberCanManageQueue: true, memberCanImportPlaylist: true
    })
    assert.equal(wsA.initialStatus.everyoneCanOperatePlayer, 'Y')

    // Permissions: non-owner denied, owner partial update
    await h.post(tempId, 'bob', 'SET_ROOM_PERMISSIONS', {
      permissions: { memberCanControlPlayback: false }
    }, 'E4003')
    const permRes = await h.post(tempId, 'alice', 'SET_ROOM_PERMISSIONS', {
      permissions: { memberCanControlPlayback: false, memberCanImportPlaylist: false }
    })
    assert.equal(permRes.iamOwner, 'Y')
    assert.equal(permRes.everyoneCanOperatePlayer, 'N')
    assert.deepEqual(permRes.permissions, {
      memberCanControlPlayback: false, memberCanManageQueue: true, memberCanImportPlaylist: false
    })
    for (const c of [wsA, wsB, wsC]) {
      const info = await c.waitFor('ROOM_INFO', m => m.roomInfo.everyoneCanOperatePlayer === 'N')
      assert.deepEqual(info.roomInfo.permissions, permRes.permissions)
      await c.waitFor('ROOM_NOTICE', m => m.roomNotice.type === 'permission')
    }

    // Transfer owner validation & success
    await h.post(tempId, 'bob', 'TRANSFER_OWNER', { targetGuestId: carol.guestId }, 'E4003')
    await h.post(tempId, 'alice', 'TRANSFER_OWNER', { targetGuestId: '   ' }, 'E4000')
    await h.post(tempId, 'alice', 'TRANSFER_OWNER', { targetGuestId: alice.guestId }, 'E4000')
    await h.post(tempId, 'alice', 'TRANSFER_OWNER', { targetGuestId: 'missing-guest' }, 'E4004')

    const transferStart = [wsA.messages.length, wsB.messages.length, wsC.messages.length]
    const transferred = await h.post(tempId, 'alice', 'TRANSFER_OWNER', { targetGuestId: bob.guestId })
    assert.equal(transferred.iamOwner, 'N')
    assert.equal(transferred.roomRole, 'member')
    assert.equal(transferred.ownerGuestId, bob.guestId)
    for (const [idx, c] of [wsA, wsB, wsC].entries()) {
      await c.waitFor('ROOM_INFO', m => m.roomInfo.ownerGuestId === bob.guestId, transferStart[idx])
      await c.waitFor('ROOM_NOTICE', m => m.roomNotice.type === 'permission' && m.roomNotice.content.includes('bob'), transferStart[idx])
    }

    // Post-transfer authority: old owner denied, new owner allowed
    await h.post(tempId, 'alice', 'SET_ROOM_NAME', { roomName: 'old-owner-denied' }, 'E4003')
    await h.post(tempId, 'alice', 'SET_ROOM_PERMISSIONS', { permissions: { memberCanManageQueue: false } }, 'E4003')
    await h.post(tempId, 'bob', 'SET_ROOM_NAME', { roomName: 'by-bob' })
    for (const c of [wsA, wsB, wsC]) {
      await c.waitFor('ROOM_INFO', m => m.roomInfo.roomName === 'by-bob')
    }
    const permRes2 = await h.post(tempId, 'bob', 'SET_ROOM_PERMISSIONS', {
      permissions: { memberCanControlPlayback: true }
    })
    assert.equal(permRes2.everyoneCanOperatePlayer, 'Y')
    assert.deepEqual(permRes2.permissions, {
      memberCanControlPlayback: true, memberCanManageQueue: true, memberCanImportPlaylist: false
    })
    for (const c of [wsA, wsB, wsC]) {
      await c.waitFor('ROOM_INFO', m => m.roomInfo.everyoneCanOperatePlayer === 'Y')
    }

    // Ordinary member leaves; close alice's WS cleanly for compat check (stale WS is tested in Scenario C)
    wsA.ws.close()
    await wsA.waitFor('closed')
    const leaveAStart = [wsB.messages.length, wsC.messages.length]
    await h.post(tempId, 'alice', 'LEAVE')
    for (const [idx, c] of [wsB, wsC].entries()) {
      await c.waitFor('ROOM_NOTICE', m => m.roomNotice.type === 'member' && m.roomNotice.content.includes('alice'), leaveAStart[idx])
      await c.heartbeat()
      const afterLeaveInfo = c.messages.slice(leaveAStart[idx]).filter(m => m.responseType === 'ROOM_INFO')
      assert.deepEqual(afterLeaveInfo, [], c.user + ' unexpected ROOM_INFO on member leave')
    }
    await h.post(tempId, 'alice', 'HEARTBEAT', {}, 'E4003')
    await h.post(tempId, 'alice', 'LEAVE', {}, 'E4003')
    await h.post(tempId, 'alice', 'SET_ROOM_NAME', { roomName: 'left-denied' }, 'E4003')
    await h.connect(tempId, 'alice', { expectClosed: true })

    // Temp room cannot be actively deleted
    await h.post(tempId, 'bob', 'DELETE_ROOM', {}, 'E4000')

    // Current owner (bob) leaves temp room -> auto-handover to carol
    wsB.ws.close()
    await wsB.waitFor('closed')
    const leaveBStart = wsC.messages.length
    await h.post(tempId, 'bob', 'LEAVE')
    await wsC.waitFor('ROOM_INFO', m => m.roomInfo.ownerGuestId === carol.guestId, leaveBStart)
    await wsC.waitFor('ROOM_NOTICE', m => m.roomNotice.type === 'member' && m.roomNotice.content.includes('bob'), leaveBStart)
    await wsC.waitFor('ROOM_NOTICE', m => m.roomNotice.type === 'permission' && m.roomNotice.content.includes('carol'), leaveBStart)

    await h.post(tempId, 'bob', 'HEARTBEAT', {}, 'E4003')
    await h.post(tempId, 'bob', 'SET_ROOM_NAME', { roomName: 'bob-left-denied' }, 'E4003')
    await h.post(tempId, 'carol', 'SET_ROOM_NAME', { roomName: 'by-carol' })
    await wsC.waitFor('ROOM_INFO', m => m.roomInfo.roomName === 'by-carol')

    // Last member leaves -> room empty; alice re-enters and becomes owner with preserved state
    wsC.ws.close()
    await wsC.waitFor('closed')
    await h.post(tempId, 'carol', 'LEAVE')
    await h.post(tempId, 'carol', 'HEARTBEAT', {}, 'E4003')
    await h.connect(tempId, 'carol', { expectClosed: true })

    const aliceReenter = await h.post(tempId, 'alice', 'ENTER')
    assert.equal(aliceReenter.iamOwner, 'Y')
    assert.equal(aliceReenter.roomRole, 'owner')
    assert.equal(aliceReenter.roomName, 'by-carol')
    assert.deepEqual(aliceReenter.permissions, permRes2.permissions)
    const wsARe = await h.connect(tempId, 'alice', { expectedName: 'by-carol' })
    assert.deepEqual(wsARe.initialStatus.permissions, permRes2.permissions)
    wsARe.ws.close()
    await wsARe.waitFor('closed')

    // --- Scenario B: Persistent room ---
    console.log('SECTION B persistent-room')
    const perm = await h.post(undefined, 'owner', 'CREATE', {
      roomName: 'perm-init', isPersistent: true,
      roomData: { infoType: 'podcast', audioUrl: 'https://example.invalid/01b-perm.mp3' }
    })
    const permId = perm.roomId
    assert.equal(perm.isPersistent, true)

    const pOwner = await h.post(permId, 'owner', 'ENTER')
    await h.post(permId, 'member', 'ENTER')
    const wsPO = await h.connect(permId, 'owner', { expectedName: 'perm-init' })
    const wsPM = await h.connect(permId, 'member', { expectedName: 'perm-init' })

    // Owner leaves persistent room -> ownership MUST NOT transfer
    wsPO.ws.close()
    await wsPO.waitFor('closed')
    const pLeaveStart = wsPM.messages.length
    await h.post(permId, 'owner', 'LEAVE')
    await wsPM.waitFor('ROOM_NOTICE', m => m.roomNotice.type === 'member' && m.roomNotice.content.includes('owner'), pLeaveStart)
    await wsPM.heartbeat()
    const pInfoAfterOwnerLeave = wsPM.messages.slice(pLeaveStart).filter(m => m.responseType === 'ROOM_INFO')
    assert.deepEqual(pInfoAfterOwnerLeave, [], 'persistent room must not handover owner on leave')

    const mHb = await h.post(permId, 'member', 'HEARTBEAT')
    assert.equal(mHb.iamOwner, 'N')
    assert.equal(mHb.roomRole, 'member')
    assert.equal(mHb.ownerGuestId, undefined)
    await h.post(permId, 'member', 'SET_ROOM_NAME', { roomName: 'hijack' }, 'E4003')
    await h.post(permId, 'member', 'DELETE_ROOM', {}, 'E4003')

    // Owner re-enters persistent room -> still owner
    const pOwnerBack = await h.post(permId, 'owner', 'ENTER')
    assert.equal(pOwnerBack.iamOwner, 'Y')
    assert.equal(pOwnerBack.roomRole, 'owner')
    assert.equal(pOwnerBack.ownerGuestId, pOwnerBack.guestId)
    assert.notEqual(pOwnerBack.guestId, pOwner.guestId)
    const wsPO2 = await h.connect(permId, 'owner', { expectedName: 'perm-init' })

    await h.post(permId, 'owner', 'SET_ROOM_NAME', { roomName: 'perm-back' })
    for (const c of [wsPO2, wsPM]) {
      await c.waitFor('ROOM_INFO', m => m.roomInfo.roomName === 'perm-back')
    }

    // Delete persistent room
    await h.post(permId, 'member', 'DELETE_ROOM', {}, 'E4003')
    await h.post(permId, 'owner', 'DELETE_ROOM')
    for (const c of [wsPO2, wsPM]) {
      await c.waitFor('ROOM_INFO', m => m.roomInfo.roomId === permId && m.roomInfo.deleted === true)
    }
    // Idempotent delete by owner
    await h.post(permId, 'owner', 'DELETE_ROOM')

    // All subsequent operations on deleted room return E4004, fresh WS rejected
    for (const [u, op, extra] of [
      ['owner', 'ENTER', {}],
      ['member', 'ENTER', {}],
      ['owner', 'HEARTBEAT', {}],
      ['member', 'HEARTBEAT', {}],
      ['owner', 'SET_ROOM_NAME', { roomName: 'dead' }],
      ['owner', 'SET_ROOM_PERMISSIONS', { permissions: { memberCanManageQueue: false } }],
      ['owner', 'TRANSFER_OWNER', { targetGuestId: pOwnerBack.guestId }],
      ['member', 'LEAVE', {}]
    ]) {
      await h.post(permId, u, op, extra, 'E4004')
    }
    await h.connect(permId, 'owner', { expectClosed: true })
    await h.connect(permId, 'member', { expectClosed: true })
  } finally {
    h.closeAll()
  }
}

export async function verifyStaleConnections(port, { expectActiveClose }) {
  const h = createHarness(port)
  try {
    // 1. Stale WS after LEAVE
    const room = await h.post(undefined, 'sOwner', 'CREATE', {
      roomName: 'stale-leave', isPersistent: true,
      roomData: { infoType: 'podcast', audioUrl: 'https://example.invalid/01b-stale.mp3' }
    })
    const roomId = room.roomId
    await h.post(roomId, 'sOwner', 'ENTER')
    await h.post(roomId, 'sMember', 'ENTER')
    const wsOwner = await h.connect(roomId, 'sOwner', { expectedName: 'stale-leave' })
    const wsMember = await h.connect(roomId, 'sMember', { expectedName: 'stale-leave' })

    const beforeLeaveIdx = wsMember.messages.length
    await h.post(roomId, 'sMember', 'LEAVE')
    if (expectActiveClose) {
      await wsMember.waitFor('closed')
      await h.post(roomId, 'sOwner', 'SET_ROOM_NAME', { roomName: 'after-leave' })
      await wsOwner.waitFor('ROOM_INFO', m => m.roomInfo.roomName === 'after-leave')
      const leaked = wsMember.messages.slice(beforeLeaveIdx).filter(
        m => m.responseType === 'ROOM_INFO' && m.roomInfo.roomName === 'after-leave'
      )
      assert.deepEqual(leaked, [], 'leaver stale WS must not receive post-leave broadcasts')
      console.log('STALE_LEAVE active_close=true leaked_broadcast=false')
    } else {
      await h.post(roomId, 'sOwner', 'SET_ROOM_NAME', { roomName: 'after-leave' })
      await wsOwner.waitFor('ROOM_INFO', m => m.roomInfo.roomName === 'after-leave')
      await delay(100)
      const openAfterLeave = wsMember.ws.readyState === WebSocket.OPEN
      let hbReplied = false
      if (openAfterLeave) {
        try { await wsMember.heartbeat(); hbReplied = true } catch { hbReplied = false }
      }
      const leaked = wsMember.messages.slice(beforeLeaveIdx).some(
        m => m.responseType === 'ROOM_INFO' && m.roomInfo.roomName === 'after-leave'
      )
      console.log('STALE_LEAVE legacy_open=' + openAfterLeave + ' legacy_hb=' + hbReplied + ' legacy_leaked=' + leaked)
    }

    // 2. Stale WS after DELETE_ROOM
    await h.post(roomId, 'sOwner', 'DELETE_ROOM')
    await wsOwner.waitFor('ROOM_INFO', m => m.roomInfo.roomId === roomId && m.roomInfo.deleted === true)
    if (expectActiveClose) {
      await wsOwner.waitFor('closed')
      console.log('STALE_DELETE active_close=true')
    } else {
      await delay(100)
      const openAfterDelete = wsOwner.ws.readyState === WebSocket.OPEN
      let hbReplied = false
      if (openAfterDelete) {
        try { await wsOwner.heartbeat(); hbReplied = true } catch { hbReplied = false }
      }
      console.log('STALE_DELETE legacy_open=' + openAfterDelete + ' legacy_hb=' + hbReplied)
    }
  } finally {
    h.closeAll()
  }
}

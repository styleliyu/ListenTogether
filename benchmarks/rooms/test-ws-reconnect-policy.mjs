import assert from 'node:assert/strict'
import { fileURLToPath, pathToFileURL } from 'node:url'
import { resolve } from 'node:path'

const policyPath = resolve(fileURLToPath(new URL('../../src/hooks/wsReconnectPolicy.ts', import.meta.url)))
const mod = await import(pathToFileURL(policyPath).href)
const {
  WS_CLOSE_CODE_SLOW_CONSUMER,
  classifyWsClose,
  createWsReconnectController,
} = mod

// 1. Overload close code 4008 and abnormal 1006 are retryable with bounded backoff
{
  const d4008 = classifyWsClose({ code: WS_CLOSE_CODE_SLOW_CONSUMER, manualLeave: false, roomDeleted: false, attempt: 0 })
  assert.equal(d4008.shouldReconnect, true)
  assert.equal(d4008.reason, 'retryable_overload')
  assert.equal(d4008.delayMs, 500)
  assert.equal(d4008.nextAttempt, 1)

  const d1006 = classifyWsClose({ code: 1006, manualLeave: false, roomDeleted: false, attempt: 2 })
  assert.equal(d1006.shouldReconnect, true)
  assert.equal(d1006.reason, 'retryable_network')
  assert.equal(d1006.delayMs, 2000)
  assert.equal(d1006.nextAttempt, 3)

  const d1013 = classifyWsClose({ code: 1013, manualLeave: false, roomDeleted: false, attempt: 0 })
  assert.equal(d1013.shouldReconnect, true)
  assert.equal(d1013.reason, 'retryable_overload')
}

// 2. Non-retryable cases: manual leave, room deleted, auth invalid (1008), normal close (1000)
{
  const manual = classifyWsClose({ code: 4008, manualLeave: true, roomDeleted: false, attempt: 0 })
  assert.equal(manual.shouldReconnect, false)
  assert.equal(manual.reason, 'manual_leave')

  const deleted = classifyWsClose({ code: 1006, manualLeave: false, roomDeleted: true, attempt: 0 })
  assert.equal(deleted.shouldReconnect, false)
  assert.equal(deleted.reason, 'room_deleted')

  const authInvalid = classifyWsClose({ code: 1008, manualLeave: false, roomDeleted: false, attempt: 0 })
  assert.equal(authInvalid.shouldReconnect, false)
  assert.equal(authInvalid.reason, 'auth_invalid')
  assert.ok(authInvalid.userMessage.length > 0)

  const normal = classifyWsClose({ code: 1000, manualLeave: false, roomDeleted: false, attempt: 0 })
  assert.equal(normal.shouldReconnect, false)
  assert.equal(normal.reason, 'normal_closed')
}

// 3. Controller: finite backoff, cancels old timer, resets on snapshot recovery, manual retry after exhaustion
{
  const scheduled = []
  let nextId = 1
  const cleared = new Set()
  const statuses = []
  let reconnectCalls = 0

  const ctrl = createWsReconnectController({
    backoffScheduleMs: [100, 200],
    timers: {
      setTimeout: (fn, ms) => {
        const id = nextId++
        scheduled.push({ id, fn, ms })
        return id
      },
      clearTimeout: (id) => {
        cleared.add(id)
      },
    },
    onStatusChange: (s) => statuses.push(s),
  })

  // Attempt 1 on 4008
  const r1 = ctrl.handleClose({ code: 4008, reason: 'SLOW_CONSUMER_OVERLOAD' }, () => { reconnectCalls++ })
  assert.equal(r1.shouldReconnect, true)
  assert.equal(scheduled.length, 1)
  assert.equal(scheduled[0].ms, 100)
  assert.equal(ctrl.hasPendingTimer(), true)

  // Another close before timer fires cancels previous timer
  const r2 = ctrl.handleClose({ code: 4008, reason: 'SEND_TIMEOUT' }, () => { reconnectCalls++ })
  assert.equal(r2.shouldReconnect, true)
  assert.ok(cleared.has(scheduled[0].id), 'Previous reconnect timer must be cancelled')
  assert.equal(scheduled[1].ms, 200)

  // Fire timer -> invokes reconnectFn once
  scheduled[1].fn()
  assert.equal(reconnectCalls, 1)
  assert.equal(ctrl.hasPendingTimer(), false)

  // Exhausted on 3rd failure -> stops auto-reconnecting and prompts manual retry
  const r3 = ctrl.handleClose({ code: 4008 }, () => { reconnectCalls++ })
  assert.equal(r3.shouldReconnect, false)
  assert.equal(r3.exhausted, true)
  assert.equal(statuses.at(-1).state, 'manual_retry')
  assert.ok(statuses.at(-1).message.includes('手动重连'))

  // Manual retry resets attempt and invokes reconnect immediately
  const triggered = ctrl.triggerManualRetry(() => { reconnectCalls++ })
  assert.equal(triggered, true)
  assert.equal(reconnectCalls, 2)
  assert.equal(ctrl.getAttempt(), 0)

  // Snapshot recovery clears state back to connected
  ctrl.onSyncRecovered()
  assert.equal(statuses.at(-1).state, 'connected')
  assert.equal(ctrl.getAttempt(), 0)

  // Manual leave cancels any pending timer and blocks manual retry
  ctrl.handleClose({ code: 1006 }, () => { reconnectCalls++ })
  assert.equal(ctrl.hasPendingTimer(), true)
  const pendingId = scheduled.at(-1).id
  ctrl.markManualLeave()
  assert.ok(cleared.has(pendingId))
  assert.equal(ctrl.hasPendingTimer(), false)
  assert.equal(ctrl.triggerManualRetry(() => { reconnectCalls++ }), false)
}

// 4. C1-3: transient reconnect pipeline failures (heartbeat throw, invalid response, connect error, snapshot timeout),
//    finite backoff exhaustion -> manual_retry, generation cancellation on room switch / auth invalid, and snapshot-only reset
{
  const scheduled = []
  let nextId = 1
  const cleared = new Set()
  const statuses = []
  let reconnectCalls = 0

  const ctrl = createWsReconnectController({
    backoffScheduleMs: [100, 200, 400],
    timers: {
      setTimeout: (fn, ms) => {
        const id = nextId++
        scheduled.push({ id, fn, ms })
        return id
      },
      clearTimeout: (id) => {
        cleared.add(id)
      },
    },
    onStatusChange: (s) => statuses.push(s),
  })

  // 4a. 4008 close -> attempt 1 scheduled -> timer fires -> heartbeat throws network error -> attempt 2 scheduled (NOT stalled!)
  const c1 = ctrl.handleClose({ code: 4008, reason: 'SEND_TIMEOUT' }, () => { reconnectCalls++ })
  assert.equal(c1.shouldReconnect, true)
  assert.equal(c1.nextAttempt, 1)
  const gen1 = ctrl.getGeneration()
  scheduled.at(-1).fn()
  assert.equal(reconnectCalls, 1)

  const f1 = ctrl.handleReconnectFailure('network', () => { reconnectCalls++ }, gen1)
  assert.equal(f1.shouldReconnect, true)
  assert.equal(f1.nextAttempt, 2)
  assert.equal(f1.delayMs, 200)
  assert.equal(f1.reason, 'retryable_overload')
  assert.equal(ctrl.hasPendingTimer(), true)
  const gen2 = ctrl.getGeneration()
  scheduled.at(-1).fn()
  assert.equal(reconnectCalls, 2)

  // 4b. Next attempt gets invalid_response -> attempt 3 scheduled
  const f2 = ctrl.handleReconnectFailure('invalid_response', () => { reconnectCalls++ }, gen2)
  assert.equal(f2.shouldReconnect, true)
  assert.equal(f2.nextAttempt, 3)
  assert.equal(f2.delayMs, 400)
  const gen3 = ctrl.getGeneration()
  scheduled.at(-1).fn()
  assert.equal(reconnectCalls, 3)

  // 4c. Socket opens & awaits initial snapshot, but snapshot times out -> attempt counter NOT reset before snapshot -> exhausted -> manual_retry
  let timedOut = 0
  assert.equal(ctrl.beginAwaitingSnapshot(5000, () => {
    timedOut++
    ctrl.handleReconnectFailure('snapshot_timeout', () => { reconnectCalls++ }, gen3)
  }, gen3), true)
  assert.equal(ctrl.hasPendingSnapshotTimer(), true)
  assert.equal(ctrl.getAttempt(), 3, 'Attempt count must NOT reset before snapshot arrives')
  scheduled.at(-1).fn() // trigger snapshot timeout
  assert.equal(timedOut, 1)
  assert.equal(statuses.at(-1).state, 'manual_retry')
  assert.ok(statuses.at(-1).message.includes('手动重连'))
  assert.equal(ctrl.hasPendingTimer(), false)

  // 4d. Manual retry recovers and valid snapshot resets attempt back to 0 and clears snapshot timer
  assert.equal(ctrl.triggerManualRetry(() => { reconnectCalls++ }), true)
  assert.equal(reconnectCalls, 4)
  const genManual = ctrl.getGeneration()
  assert.equal(ctrl.beginAwaitingSnapshot(5000, () => { timedOut++ }, genManual), true)
  const snapTimerId = scheduled.at(-1).id
  ctrl.onSyncRecovered()
  assert.ok(cleared.has(snapTimerId), 'Snapshot watchdog must be cleared on valid NEW_STATUS')
  assert.equal(ctrl.hasPendingSnapshotTimer(), false)
  assert.equal(ctrl.getAttempt(), 0)
  assert.equal(statuses.at(-1).state, 'connected')

  // 4e. Room switch (resetForEnter) invalidates in-flight async failure so stale promise cannot schedule reconnect
  ctrl.handleClose({ code: 1006 }, () => { reconnectCalls++ })
  const staleGen = ctrl.getGeneration()
  const staleTimerId = scheduled.at(-1).id
  ctrl.resetForEnter()
  assert.ok(cleared.has(staleTimerId))
  const ignored = ctrl.handleReconnectFailure('connect_error', () => { reconnectCalls++ }, staleGen)
  assert.equal(ignored.shouldReconnect, false)
  assert.equal(ctrl.hasPendingTimer(), false)

  // 4f. Explicit auth invalid stops reconnect immediately and blocks subsequent failures/manual retry
  ctrl.handleClose({ code: 4008 }, () => { reconnectCalls++ })
  const authGen = ctrl.getGeneration()
  ctrl.markAuthInvalid()
  assert.equal(statuses.at(-1).state, 'closed')
  assert.equal(statuses.at(-1).reason, 'auth_invalid')
  assert.equal(ctrl.handleReconnectFailure('network', () => { reconnectCalls++ }, authGen).shouldReconnect, false)
  assert.equal(ctrl.triggerManualRetry(() => { reconnectCalls++ }), false)
}

console.log('PASS wsReconnectPolicy all assertions passed')

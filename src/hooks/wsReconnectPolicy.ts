export const WS_CLOSE_CODE_SLOW_CONSUMER = 4008

export const RETRYABLE_WS_CLOSE_CODES = new Set<number>([
  1006, // Abnormal Closure
  1011, // Internal Error
  1012, // Service Restart
  1013, // Try Again Later
  WS_CLOSE_CODE_SLOW_CONSUMER, // 06c server-side slow-consumer / backpressure / send-timeout drop
])

export const DEFAULT_RECONNECT_BACKOFF_MS = [500, 1000, 2000, 4000, 8000] as const
export const DEFAULT_SNAPSHOT_TIMEOUT_MS = 10_000

export type WsDisconnectReason =
  | "manual_leave"
  | "room_deleted"
  | "auth_invalid"
  | "normal_closed"
  | "retryable_overload"
  | "retryable_network"

export type WsReconnectFailureKind =
  | "network"
  | "invalid_response"
  | "connect_error"
  | "snapshot_timeout"

export interface WsCloseDecision {
  shouldReconnect: boolean
  reason: WsDisconnectReason
  delayMs: number
  nextAttempt: number
  maxAttempts: number
  exhausted: boolean
  userMessage: string
}

export interface WsCloseContext {
  code: number
  closeReason?: string
  manualLeave: boolean
  roomDeleted: boolean
  authInvalid?: boolean
  attempt: number
  backoffScheduleMs?: readonly number[]
}

export function classifyWsClose(ctx: WsCloseContext): WsCloseDecision {
  const schedule = ctx.backoffScheduleMs && ctx.backoffScheduleMs.length > 0
    ? ctx.backoffScheduleMs
    : DEFAULT_RECONNECT_BACKOFF_MS
  const maxAttempts = schedule.length

  if (ctx.manualLeave) {
    return {
      shouldReconnect: false,
      reason: "manual_leave",
      delayMs: 0,
      nextAttempt: ctx.attempt,
      maxAttempts,
      exhausted: false,
      userMessage: "",
    }
  }

  if (ctx.roomDeleted) {
    return {
      shouldReconnect: false,
      reason: "room_deleted",
      delayMs: 0,
      nextAttempt: ctx.attempt,
      maxAttempts,
      exhausted: false,
      userMessage: "",
    }
  }

  if (ctx.authInvalid || ctx.code === 1008) {
    return {
      shouldReconnect: false,
      reason: "auth_invalid",
      delayMs: 0,
      nextAttempt: ctx.attempt,
      maxAttempts,
      exhausted: false,
      userMessage: "身份会话或房间成员状态已失效，请重新进入房间。",
    }
  }

  if (RETRYABLE_WS_CLOSE_CODES.has(ctx.code)) {
    const isOverload = ctx.code === WS_CLOSE_CODE_SLOW_CONSUMER || ctx.code === 1013
    const reason: WsDisconnectReason = isOverload ? "retryable_overload" : "retryable_network"

    if (ctx.attempt >= maxAttempts) {
      return {
        shouldReconnect: false,
        reason,
        delayMs: 0,
        nextAttempt: ctx.attempt,
        maxAttempts,
        exhausted: true,
        userMessage: isOverload
          ? "连接因消息积压断开且自动重连已达上限，请点击手动重连以恢复最新房间状态。"
          : "实时同步连接已断开且自动重连失败，请点击手动重连。",
      }
    }

    const nextAttempt = ctx.attempt + 1
    const delayMs = schedule[ctx.attempt]
    return {
      shouldReconnect: true,
      reason,
      delayMs,
      nextAttempt,
      maxAttempts,
      exhausted: false,
      userMessage: isOverload
        ? `连接拥塞已断开，正在重连同步最新状态（第 ${nextAttempt}/${maxAttempts} 次）…`
        : `连接已断开，正在自动重连（第 ${nextAttempt}/${maxAttempts} 次）…`,
    }
  }

  return {
    shouldReconnect: false,
    reason: "normal_closed",
    delayMs: 0,
    nextAttempt: ctx.attempt,
    maxAttempts,
    exhausted: false,
    userMessage: "",
  }
}

export interface WsReconnectStatus {
  state: "connected" | "reconnecting" | "manual_retry" | "closed"
  attempt: number
  maxAttempts: number
  message: string
  reason?: WsDisconnectReason
}

interface TimerDriver {
  setTimeout: (fn: () => void, ms: number) => ReturnType<typeof setTimeout>
  clearTimeout: (handle: ReturnType<typeof setTimeout>) => void
}

const defaultTimerDriver: TimerDriver = {
  setTimeout: (fn, ms) => globalThis.setTimeout(fn, ms),
  clearTimeout: (handle) => globalThis.clearTimeout(handle),
}

export function createWsReconnectController(options?: {
  backoffScheduleMs?: readonly number[]
  timers?: TimerDriver
  onStatusChange?: (status: WsReconnectStatus) => void
}) {
  const schedule = options?.backoffScheduleMs && options.backoffScheduleMs.length > 0
    ? options.backoffScheduleMs
    : DEFAULT_RECONNECT_BACKOFF_MS
  const timers = options?.timers || defaultTimerDriver

  let attempt = 0
  let attemptGeneration = 0
  let manualLeave = false
  let roomDeleted = false
  let authInvalid = false
  let lastRetryReason: WsDisconnectReason = "retryable_network"
  let timer: ReturnType<typeof setTimeout> | null = null
  let snapshotTimer: ReturnType<typeof setTimeout> | null = null

  const emit = (status: WsReconnectStatus) => {
    options?.onStatusChange?.(status)
  }

  const cancelSnapshotTimer = () => {
    if (snapshotTimer !== null) {
      timers.clearTimeout(snapshotTimer)
      snapshotTimer = null
    }
  }

  const cancelTimer = () => {
    if (timer !== null) {
      timers.clearTimeout(timer)
      timer = null
    }
    cancelSnapshotTimer()
  }

  const isTerminal = () => manualLeave || roomDeleted || authInvalid

  const resetForEnter = () => {
    attemptGeneration += 1
    cancelTimer()
    attempt = 0
    manualLeave = false
    roomDeleted = false
    authInvalid = false
    lastRetryReason = "retryable_network"
    emit({ state: "connected", attempt: 0, maxAttempts: schedule.length, message: "" })
  }

  const markManualLeave = () => {
    attemptGeneration += 1
    manualLeave = true
    cancelTimer()
    emit({ state: "closed", attempt, maxAttempts: schedule.length, message: "", reason: "manual_leave" })
  }

  const markRoomDeleted = () => {
    attemptGeneration += 1
    roomDeleted = true
    cancelTimer()
    emit({ state: "closed", attempt, maxAttempts: schedule.length, message: "", reason: "room_deleted" })
  }

  const markAuthInvalid = () => {
    attemptGeneration += 1
    authInvalid = true
    cancelTimer()
    emit({
      state: "closed",
      attempt,
      maxAttempts: schedule.length,
      message: "身份会话或房间成员状态已失效，请重新进入房间。",
      reason: "auth_invalid",
    })
  }

  const onSyncRecovered = () => {
    cancelTimer()
    attempt = 0
    lastRetryReason = "retryable_network"
    emit({ state: "connected", attempt: 0, maxAttempts: schedule.length, message: "" })
  }

  const scheduleAttempt = (decision: WsCloseDecision, reconnectFn: () => void) => {
    const gen = attemptGeneration
    attempt = decision.nextAttempt
    lastRetryReason = decision.reason
    emit({
      state: "reconnecting",
      attempt,
      maxAttempts: decision.maxAttempts,
      message: decision.userMessage,
      reason: decision.reason,
    })
    timer = timers.setTimeout(() => {
      timer = null
      if (gen !== attemptGeneration || isTerminal()) return
      reconnectFn()
    }, decision.delayMs)
  }

  const handleClose = (
    event: { code: number; reason?: string },
    reconnectFn: () => void,
  ): WsCloseDecision => {
    attemptGeneration += 1
    cancelTimer()
    const decision = classifyWsClose({
      code: event.code,
      closeReason: event.reason,
      manualLeave,
      roomDeleted,
      authInvalid,
      attempt,
      backoffScheduleMs: schedule,
    })

    if (decision.reason === "auth_invalid") {
      authInvalid = true
    }

    if (decision.shouldReconnect) {
      scheduleAttempt(decision, reconnectFn)
      return decision
    }

    if (decision.exhausted) {
      emit({
        state: "manual_retry",
        attempt,
        maxAttempts: decision.maxAttempts,
        message: decision.userMessage,
        reason: decision.reason,
      })
    } else {
      emit({
        state: "closed",
        attempt,
        maxAttempts: decision.maxAttempts,
        message: decision.userMessage,
        reason: decision.reason,
      })
    }
    return decision
  }

  /**
   * Feeds transient reconnect-pipeline errors (HTTP heartbeat network throw, invalid/5xx
   * response, WebSocket construction error, or missing initial snapshot timeout) back into
   * the same bounded backoff schedule so auto-reconnect never stalls permanently.
   */
  const handleReconnectFailure = (
    kind: WsReconnectFailureKind,
    reconnectFn: () => void,
    expectedGeneration?: number,
  ): WsCloseDecision => {
    if (typeof expectedGeneration === "number" && expectedGeneration !== attemptGeneration) {
      return {
        shouldReconnect: false,
        reason: lastRetryReason,
        delayMs: 0,
        nextAttempt: attempt,
        maxAttempts: schedule.length,
        exhausted: false,
        userMessage: "",
      }
    }
    attemptGeneration += 1
    cancelTimer()
    const maxAttempts = schedule.length
    if (manualLeave) {
      return { shouldReconnect: false, reason: "manual_leave", delayMs: 0, nextAttempt: attempt, maxAttempts, exhausted: false, userMessage: "" }
    }
    if (roomDeleted) {
      return { shouldReconnect: false, reason: "room_deleted", delayMs: 0, nextAttempt: attempt, maxAttempts, exhausted: false, userMessage: "" }
    }
    if (authInvalid) {
      return { shouldReconnect: false, reason: "auth_invalid", delayMs: 0, nextAttempt: attempt, maxAttempts, exhausted: false, userMessage: "身份会话或房间成员状态已失效，请重新进入房间。" }
    }

    const reason: WsDisconnectReason = lastRetryReason === "retryable_overload"
      ? "retryable_overload"
      : "retryable_network"

    if (attempt >= maxAttempts) {
      const msg = kind === "snapshot_timeout"
        ? "房间状态同步超时且自动重连已达上限，请点击手动重连。"
        : "实时同步连接重试失败且已达上限，请点击手动重连。"
      const decision: WsCloseDecision = {
        shouldReconnect: false,
        reason,
        delayMs: 0,
        nextAttempt: attempt,
        maxAttempts,
        exhausted: true,
        userMessage: msg,
      }
      emit({
        state: "manual_retry",
        attempt,
        maxAttempts,
        message: msg,
        reason,
      })
      return decision
    }

    const nextAttempt = attempt + 1
    const delayMs = schedule[attempt]
    const prefix = kind === "snapshot_timeout"
      ? "房间状态同步超时"
      : kind === "invalid_response"
        ? "房间状态校验异常"
        : kind === "connect_error"
          ? "实时连接建立失败"
          : "网络波动导致重连受阻"
    const decision: WsCloseDecision = {
      shouldReconnect: true,
      reason,
      delayMs,
      nextAttempt,
      maxAttempts,
      exhausted: false,
      userMessage: `${prefix}，正在自动重连（第 ${nextAttempt}/${maxAttempts} 次）…`,
    }
    scheduleAttempt(decision, reconnectFn)
    return decision
  }

  const beginAwaitingSnapshot = (
    timeoutMs: number,
    onTimeout: () => void,
    expectedGeneration?: number,
  ): boolean => {
    if (isTerminal()) return false
    if (typeof expectedGeneration === "number" && expectedGeneration !== attemptGeneration) return false
    cancelSnapshotTimer()
    const gen = attemptGeneration
    snapshotTimer = timers.setTimeout(() => {
      snapshotTimer = null
      if (gen !== attemptGeneration || isTerminal()) return
      onTimeout()
    }, Math.max(1, timeoutMs))
    return true
  }

  const triggerManualRetry = (reconnectFn: () => void) => {
    if (isTerminal()) return false
    attemptGeneration += 1
    cancelTimer()
    attempt = 0
    emit({
      state: "reconnecting",
      attempt: 1,
      maxAttempts: schedule.length,
      message: "正在重新验证身份并恢复房间状态…",
    })
    reconnectFn()
    return true
  }

  return {
    cancelTimer,
    cancelSnapshotTimer,
    resetForEnter,
    markManualLeave,
    markRoomDeleted,
    markAuthInvalid,
    onSyncRecovered,
    handleClose,
    handleReconnectFailure,
    beginAwaitingSnapshot,
    triggerManualRetry,
    getAttempt: () => attempt,
    getGeneration: () => attemptGeneration,
    isCurrentGeneration: (gen: number) => gen === attemptGeneration && !isTerminal(),
    hasPendingTimer: () => timer !== null,
    hasPendingSnapshotTimer: () => snapshotTimer !== null,
  }
}

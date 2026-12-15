import { useCallback, useMemo, useRef } from "react"
import util from "../utils/util"
import type { WsMsgRes } from "../types"

interface WsCallbacks {
  onMessage: (res: WsMsgRes) => void
  onClose?: (res: CloseEvent) => void
}

export function useRoomWebSocket() {
  const wsRef = useRef<WebSocket | null>(null)

  const connect = useCallback((callbacks: WsCallbacks): WebSocket | null => {
    const { WEBSOCKET_URL } = util.getEnv()
    const prev = wsRef.current
    if (prev && (prev.readyState === WebSocket.CONNECTING || prev.readyState === WebSocket.OPEN)) {
      try {
        prev.close(1000, "SUPERSEDED")
      }
      catch {
        // Ignore errors while closing superseded socket
      }
    }
    let ws: WebSocket
    try {
      ws = new WebSocket(WEBSOCKET_URL)
    }
    catch {
      wsRef.current = null
      return null
    }
    wsRef.current = ws

    ws.onmessage = (res) => {
      if (wsRef.current !== ws) return
      const msgRes = util.strToObj<WsMsgRes>(res.data)
      if (!msgRes?.responseType) return
      callbacks.onMessage(msgRes)
    }
    ws.onclose = (event) => {
      if (wsRef.current !== ws) return
      wsRef.current = null
      callbacks.onClose?.(event)
    }
    ws.onerror = (event) => {
      if (wsRef.current !== ws) return
      console.log("ws.onerror.......")
      console.log(event)
      console.log(" ")
    }

    return ws
  }, [])

  const close = useCallback((code = 1000, reason = "CLIENT_CLOSE") => {
    const prev = wsRef.current
    wsRef.current = null
    if (prev && (prev.readyState === WebSocket.CONNECTING || prev.readyState === WebSocket.OPEN)) {
      try {
        prev.close(code, reason)
      }
      catch {
        // Ignore close errors on already closing sockets
      }
    }
  }, [])

  const send = useCallback((obj: Record<string, any>): boolean => {
    const ws = wsRef.current
    if (!ws || ws.readyState !== WebSocket.OPEN) return false
    try {
      ws.send(JSON.stringify(obj))
      return true
    }
    catch (err) {
      console.log("使用 web-socket 发送消息失败.......")
      console.log(err)
      console.log(" ")
      return false
    }
  }, [])

  return useMemo(() => ({ wsRef, connect, close, send }), [close, connect, send])
}

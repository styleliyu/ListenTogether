import WebSocket from "ws"
import type { PlaylistImportProgress, PtWebSocket, ResToFe, RoomNotice, RoomPermissionConfig, RoomStatus } from "../types"

const MAX_WS_BUFFERED_BYTES = 2 * 1024 * 1024

interface RoomInfoPayload {
  roomId: string
  roomName?: string
  deleted?: boolean
  ownerGuestId?: string
  everyoneCanOperatePlayer?: "Y" | "N"
  permissions?: RoomPermissionConfig
}

class WebSocketBroadcaster {
  private readonly sockets = new Set<PtWebSocket>()
  private readonly roomSockets = new Map<string, Set<PtWebSocket>>()

  add(socket: PtWebSocket): void {
    this.sockets.add(socket)
  }

  joinRoom(socket: PtWebSocket, roomId: string): void {
    if (socket.roomId && socket.roomId !== roomId) {
      this.leaveRoom(socket)
    }
    socket.roomId = roomId
    let bucket = this.roomSockets.get(roomId)
    if (!bucket) {
      bucket = new Set<PtWebSocket>()
      this.roomSockets.set(roomId, bucket)
    }
    bucket.add(socket)
  }

  leaveRoom(socket: PtWebSocket): void {
    const roomId = socket.roomId
    if (!roomId) return
    const bucket = this.roomSockets.get(roomId)
    if (bucket) {
      bucket.delete(socket)
      if (bucket.size === 0) this.roomSockets.delete(roomId)
    }
  }

  remove(socket: PtWebSocket): void {
    this.leaveRoom(socket)
    this.sockets.delete(socket)
  }

  closeMemberSockets(roomId: string, clientId: string, code = 4003, reason = "Left room"): void {
    const bucket = this.roomSockets.get(roomId)
    if (!bucket) return
    for (const socket of Array.from(bucket)) {
      if (socket.clientId === clientId) {
        this.remove(socket)
        try {
          socket.close(code, reason)
        } catch {}
      }
    }
  }

  closeRoom(roomId: string, code = 4004, reason = "Room closed"): void {
    const bucket = this.roomSockets.get(roomId)
    if (!bucket) return
    for (const socket of Array.from(bucket)) {
      this.remove(socket)
      try {
        socket.close(code, reason)
      } catch {}
    }
    this.roomSockets.delete(roomId)
  }

  send(socket: PtWebSocket, data: ResToFe): void {
    if (socket.readyState !== WebSocket.OPEN) return
    if (socket.bufferedAmount > MAX_WS_BUFFERED_BYTES) {
      this.remove(socket)
      try {
        socket.close(4008, "Slow consumer")
      } catch {}
      return
    }
    try {
      socket.send(JSON.stringify(data))
    } catch {
      this.remove(socket)
      try {
        socket.terminate()
      } catch {}
    }
  }

  broadcastToRoom = (roomId: string, data: ResToFe): void => {
    const bucket = this.roomSockets.get(roomId)
    if (!bucket || bucket.size === 0) return
    const payload = JSON.stringify(data)
    for (const socket of Array.from(bucket)) {
      if (socket.readyState !== WebSocket.OPEN) {
        this.remove(socket)
        continue
      }
      if (socket.bufferedAmount > MAX_WS_BUFFERED_BYTES) {
        this.remove(socket)
        try {
          socket.close(4008, "Slow consumer")
        } catch {}
        continue
      }
      try {
        socket.send(payload)
      } catch {
        this.remove(socket)
        try {
          socket.terminate()
        } catch {}
      }
    }
  }

  broadcastRoomStatus(roomId: string, status: RoomStatus): void {
    this.broadcastToRoom(roomId, {
      responseType: "NEW_STATUS",
      roomStatus: status
    })
  }

  broadcastRoomInfo(roomId: string, info: RoomInfoPayload): void {
    this.broadcastToRoom(roomId, {
      responseType: "ROOM_INFO",
      roomInfo: info
    })
  }

  broadcastPlaylistImportProgress(roomId: string, progress: PlaylistImportProgress): void {
    this.broadcastToRoom(roomId, {
      responseType: "PLAYLIST_IMPORT_PROGRESS",
      playlistImportProgress: progress
    })
  }

  broadcastRoomNotice(roomId: string, notice: RoomNotice): void {
    this.broadcastToRoom(roomId, {
      responseType: "ROOM_NOTICE",
      roomNotice: notice
    })
  }

  broadcastRoomDeleted(roomId: string): void {
    this.broadcastToRoom(roomId, {
      responseType: "ROOM_INFO",
      roomInfo: { roomId, deleted: true }
    })
  }
}

export const broadcaster = new WebSocketBroadcaster()

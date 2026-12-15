import api from "./endpoints"
import { request } from "./request"
import type { ContentData, RequestRes, RoRes, RoomPermissionConfig } from "../types"

const roomOperateUrl = api.ROOM_OPERATE

function nextRequestId(prefix: string): string {
  if (typeof crypto !== "undefined" && typeof crypto.randomUUID === "function") {
    return `${prefix}_${crypto.randomUUID()}`
  }
  return `${prefix}_${Date.now()}_${Math.random().toString(36).slice(2, 10)}`
}

export function requestEnter(roomId: string, nickName: string): Promise<RequestRes<RoRes>> {
  return request<RoRes>(roomOperateUrl, { operateType: "ENTER", roomId, nickName })
}

export function requestHeartbeat(roomId: string, nickName: string, memberGeneration?: number): Promise<RequestRes<RoRes>> {
  return request<RoRes>(roomOperateUrl, {
    operateType: "HEARTBEAT",
    roomId,
    nickName,
    ...(memberGeneration ? { memberGeneration } : {}),
  })
}

export function requestLeave(roomId: string, nickName: string, memberGeneration?: number): Promise<RequestRes<RoRes>> {
  return request<RoRes>(roomOperateUrl, {
    operateType: "LEAVE",
    roomId,
    nickName,
    requestId: nextRequestId("leave"),
    ...(memberGeneration ? { memberGeneration } : {}),
  })
}

export function requestParse(link: string): Promise<RequestRes<ContentData>> {
  return request<ContentData>(api.PARSE_TEXT, { link })
}

export function requestCancelPlaylistImport(roomId: string): Promise<RequestRes> {
  return request(api.PLAYLIST_IMPORT_CANCEL, { roomId })
}

export function requestSetRoomName(roomId: string, nickName: string, roomName: string, memberGeneration?: number): Promise<RequestRes<RoRes>> {
  return request<RoRes>(roomOperateUrl, {
    operateType: "SET_ROOM_NAME",
    roomId,
    nickName,
    roomName,
    requestId: nextRequestId("rename"),
    ...(memberGeneration ? { memberGeneration } : {}),
  })
}

export function requestDeleteRoom(roomId: string, nickName: string, memberGeneration?: number): Promise<RequestRes<RoRes>> {
  return request<RoRes>(roomOperateUrl, {
    operateType: "DELETE_ROOM",
    roomId,
    nickName,
    requestId: nextRequestId("delete"),
    ...(memberGeneration ? { memberGeneration } : {}),
  })
}

export function requestSetRoomPermissions(
  roomId: string,
  nickName: string,
  permissions: RoomPermissionConfig,
  memberGeneration?: number,
): Promise<RequestRes<RoRes>> {
  return request<RoRes>(roomOperateUrl, {
    operateType: "SET_ROOM_PERMISSIONS",
    roomId,
    nickName,
    permissions,
    requestId: nextRequestId("perm"),
    ...(memberGeneration ? { memberGeneration } : {}),
  })
}

export function requestTransferOwner(
  roomId: string,
  nickName: string,
  targetGuestId: string,
  memberGeneration?: number,
): Promise<RequestRes<RoRes>> {
  return request<RoRes>(roomOperateUrl, {
    operateType: "TRANSFER_OWNER",
    roomId,
    nickName,
    targetGuestId,
    requestId: nextRequestId("transfer"),
    ...(memberGeneration ? { memberGeneration } : {}),
  })
}

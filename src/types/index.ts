export interface RequestParam {
  "x-pt-version": string
  "x-pt-client": string
  "x-pt-stamp": number
  "x-pt-language": string
  "x-pt-local-id": string
  [otherParam: string]: any
}

export interface RequestRes<T = Record<string, any>> {
  code: string
  errMsg?: string
  showMsg?: string
  data?: T
}

export interface Participant {
  nickName: string
  guestId: string
  heartbeatStamp: number
  enterStamp: number
}

export interface ContentData {
  infoType: "podcast"
  audioUrl: string
  recordingId?: string
  sourceType?: string
  title?: string
  description?: string
  imageUrl?: string
  linkUrl?: string
  seriesName?: string
  seriesUrl?: string
  queue?: RoomQueue
  pendingPlaylistImport?: PendingPlaylistImport
}

export type PlayMode = "sequence" | "shuffle" | "single"
export type RoomRole = "owner" | "member"

export interface RoomPermissionConfig {
  memberCanControlPlayback: boolean
  memberCanManageQueue: boolean
  memberCanImportPlaylist: boolean
}

export interface QueueItem {
  id: string
  recordingId?: string
  sourceType: string
  title: string
  artist?: string
  imageUrl?: string
  linkUrl?: string
  resourceId?: string
  audioUrl?: string
}

export interface RoomQueue {
  items: QueueItem[]
  currentIndex: number
  currentItemId?: string
  playMode: PlayMode
}

export interface PendingPlaylistImport {
  link: string
  items: QueueItem[]
  importedItemIds?: string[]
}

export interface PlaylistImportProgress {
  status: "started" | "progress" | "completed" | "cancelled" | "failed"
  roomId: string
  link: string
  total: number
  parsedCount: number
  successCount: number
  failedCount: number
  addedCount: number
  message: string
  failedTracks?: FailedTrack[]
}

export interface ChatMessage {
  id: string
  roomId: string
  senderId: string
  senderName?: string
  content: string
  createdAt: number
}

export type RoomNoticeType =
  | "member"
  | "permission"
  | "playlist_import"
  | "queue"
  | "playback"
  | "system"

export interface RoomNotice {
  id: string
  roomId: string
  type: RoomNoticeType
  content: string
  createdAt: number
}

export interface FailedTrack {
  title?: string
  artist?: string
  source?: string
  reason: string
  rawReason?: string
}

export interface LocalImportFailure {
  filename: string
  reason: string
}

export interface LocalUploadMetadata {
  filename: string
  originalName: string
  title: string
  artist?: string
  album?: string
  detectedExt: string
  mime?: string
}

export interface UploadAudioData {
  content: ContentData
  importedCount: number
  failures: LocalImportFailure[]
}

export interface RoRes {
  roomId: string
  roomName?: string
  content: ContentData
  playStatus: "PLAYING" | "PAUSED"
  speedRate: "1"
  operator: string
  contentStamp: number
  operateStamp: number
  playEpoch?: number
  participants: Participant[]
  guestId?: string
  memberGeneration?: number
  iamOwner?: "Y" | "N"
  roomRole?: RoomRole
  ownerGuestId?: string
  everyoneCanOperatePlayer?: "Y" | "N"
  permissions?: RoomPermissionConfig
  queue?: RoomQueue
  currentIndex?: number
  currentItemId?: string
  playMode?: PlayMode
  isPersistent?: boolean
}

export interface StorageUserData {
  nickName?: string
  nonce?: string
}

export interface EnvType {
  DEV: boolean
  WEBSOCKET_URL: string
  API_URL: string
  HEARTBEAT_PERIOD: number
  THIRD_PARTY_SETTING_URL?: string
  CONTACT_EMAIL?: string
  CONTACT_FEISHU?: string
  PLAUSIBLE_DOMAIN?: string
  PLAUSIBLE_SRC?: string
}

export type PageState = 1 | 2 | 3 | 11 | 12 | 13 | 14 | 15 | 16 | 17 | 18 | 19 | 20

export interface PageParticipant {
  guestId: string
  nickName: string
  enterStr: string
  isMe: boolean
}

export interface PageData {
  state: PageState
  roomId: string
  roomName?: string
  isPersistent?: boolean
  content?: ContentData
  participants: PageParticipant[]
  showMoreBox: boolean
  amIOwner: boolean
  roomRole: RoomRole
  ownerGuestId?: string
  everyoneCanOperatePlayer: "Y" | "N"
  permissions: RoomPermissionConfig
  queue?: RoomQueue
  playlistImportMessage?: string
  playlistImportProgress?: PlaylistImportProgress
  playlistImportCollapsed: boolean
  cancellingPlaylistImport: boolean
  chatMessages: ChatMessage[]
  roomNotices: RoomNotice[]
  chatError?: string
  pendingPlayMode?: PlayMode
  followingPaused?: boolean
  followingPauseReason?: string
  wsReconnectMessage?: string
  wsManualRetryRequired?: boolean
}

type SpeedRate = "0.8" | "1" | "1.2" | "1.5" | "1.7"

export type PlayStatus = "PLAYING" | "PAUSED"

export interface RoomStatus {
  roomId: string
  roomName?: string
  playStatus: PlayStatus
  speedRate: SpeedRate
  operator: string
  contentStamp: number
  operateStamp: number
  playEpoch?: number
  everyoneCanOperatePlayer?: "Y" | "N"
  permissions?: RoomPermissionConfig
  content?: ContentData
  queue?: RoomQueue
  currentIndex?: number
  currentItemId?: string
  playMode?: PlayMode
}

export interface PlaybackAccessChanged {
  roomId: string
  recordingId: string
  playEpoch?: number
  itemId?: string
  changedAt?: number
}

export interface WsMsgRes {
  responseType: "CONNECTED" | "NEW_STATUS" | "HEARTBEAT" | "PLAYLIST_IMPORT_PROGRESS" | "ROOM_INFO" | "OPERATION_ERROR" | "CHAT_MESSAGE" | "CHAT_HISTORY" | "ROOM_NOTICE" | "ROOM_NOTICE_HISTORY" | "PLAYBACK_ACCESS_CHANGED"
  roomStatus?: RoomStatus
  roomInfo?: {
    roomId: string
    roomName?: string
    deleted?: boolean
    ownerGuestId?: string
    everyoneCanOperatePlayer?: "Y" | "N"
    permissions?: RoomPermissionConfig
  }
  playbackAccessChanged?: PlaybackAccessChanged
  playlistImportProgress?: PlaylistImportProgress
  chatMessage?: ChatMessage
  chatMessages?: ChatMessage[]
  roomNotice?: RoomNotice
  roomNotices?: RoomNotice[]
  operationError?: {
    roomId: string
    operateType?: string
    message: string
  }
}

export type RevokeType = "ws" | "http" | "check"

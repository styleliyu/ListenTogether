import type { Room, Visitor } from "../types"

export interface RoomRepository {
  add(room: Omit<Room, "_id">): Promise<string>
  get(id: string): Promise<Room | undefined>
  update(id: string, patch: Partial<Room>): Promise<Room | undefined>
  findPlayingRooms(): Promise<Room[]>
  findActiveRooms(): Promise<Room[]>
}

export interface VisitorRepository {
  getByNonce(nonce: string): Promise<Visitor | undefined>
  add(visitor: Omit<Visitor, "_id">): Promise<string>
  update(id: string, visitor: Visitor): Promise<void>
}

export type NeteaseAuthState =
  | "waiting_scan"
  | "waiting_confirm"
  | "authorized"
  | "expired"
  | "failed"

export interface NeteaseAuthSessionRecord {
  clientId: string
  loginId: string
  state: NeteaseAuthState
  providerStatus?: number
  message?: string
  qrCodeUrl?: string
  encryptedSecrets: string
  createdAt: number
  updatedAt: number
  lastPolledAt?: number
}

export interface NeteaseAuthRepository {
  getByClientId(clientId: string): Promise<NeteaseAuthSessionRecord | undefined>
  save(record: NeteaseAuthSessionRecord): Promise<void>
  deleteByClientId(clientId: string): Promise<boolean>
}

const roomQueues = new Map<string, Promise<unknown>>()
const roomPlayEpochs = new Map<string, number>()

/**
 * Serializes read-modify-write state mutations per roomId on a single Node instance
 * while allowing different rooms to progress in parallel.
 * Never perform slow external network I/O inside the lock callback.
 */
export function withRoomLock<T>(roomId: string, task: () => Promise<T>): Promise<T> {
  const previous = roomQueues.get(roomId) || Promise.resolve()
  const run = previous.catch(() => undefined).then(task)
  const sentinel = run.then(() => undefined, () => undefined)
  roomQueues.set(roomId, sentinel)
  void sentinel.finally(() => {
    if (roomQueues.get(roomId) === sentinel) {
      roomQueues.delete(roomId)
    }
  })
  return run
}

export function getRoomPlayEpoch(roomId: string): number {
  return roomPlayEpochs.get(roomId) ?? 1
}

export function bumpRoomPlayEpoch(roomId: string): number {
  const next = getRoomPlayEpoch(roomId) + 1
  roomPlayEpochs.set(roomId, next)
  return next
}

export function clearRoomPlayEpoch(roomId: string): void {
  roomPlayEpochs.delete(roomId)
}

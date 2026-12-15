export interface FollowSyncState {
  followingPaused: boolean
  pauseReason: string
  authGeneration: number
  activeTrackKey: string
}

export interface ResumeAuthHandle {
  generation: number
  trackKey: string
}

export interface PauseFollowingHooks {
  cancelPendingReport: () => void
  pauseLocalPlayer: () => void
}

/**
 * Guards local playback reporting against auth-loss cascades and stale async auth responses.
 * Even when the room owner loses audio authorization, local pause/ended callbacks must not
 * emit SET_PLAYER or automatic ADVANCE_QUEUE to disturb other room members.
 */
export function createFollowSyncGuard(initialTrackKey = "") {
  const state: FollowSyncState = {
    followingPaused: false,
    pauseReason: "",
    authGeneration: 0,
    activeTrackKey: initialTrackKey,
  }

  return {
    getState(): Readonly<FollowSyncState> {
      return { ...state }
    },

    shouldBlockLocalReport(): boolean {
      return state.followingPaused
    },

    onRemoteTrackObserved(trackKey: string): void {
      if (trackKey) state.activeTrackKey = trackKey
    },

    pauseForAuthLoss(reason: string, hooks: PauseFollowingHooks): void {
      state.followingPaused = true
      state.pauseReason = reason || "当前音频授权失效，已暂停本机跟听"
      state.authGeneration += 1
      hooks.cancelPendingReport()
      hooks.pauseLocalPlayer()
    },

    beginResumeFollowing(latestRoomTrackKey: string): ResumeAuthHandle {
      if (latestRoomTrackKey) state.activeTrackKey = latestRoomTrackKey
      state.authGeneration += 1
      return {
        generation: state.authGeneration,
        trackKey: state.activeTrackKey,
      }
    },

    acceptResumeAuth(handle: ResumeAuthHandle, latestRoomTrackKey: string): boolean {
      if (latestRoomTrackKey) state.activeTrackKey = latestRoomTrackKey
      if (handle.generation !== state.authGeneration) return false
      if (!handle.trackKey || handle.trackKey !== state.activeTrackKey) return false
      state.followingPaused = false
      state.pauseReason = ""
      return true
    },

    reset(trackKey = ""): void {
      state.followingPaused = false
      state.pauseReason = ""
      state.authGeneration += 1
      state.activeTrackKey = trackKey
    },
  }
}

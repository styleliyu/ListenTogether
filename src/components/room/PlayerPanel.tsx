import { RefObject, useEffect } from "react"

interface PlayerPanelProps {
  playerRef: RefObject<HTMLDivElement>
  followingPaused?: boolean
  followingPauseReason?: string
  onResumeFollowing?: () => void
}

export default function PlayerPanel({
  playerRef,
  followingPaused = false,
  followingPauseReason = "",
  onResumeFollowing,
}: PlayerPanelProps) {
  useEffect(() => {
    const playerRoot = playerRef.current
    if (!playerRoot) return

    const normalizeProgressSemantics = () => {
      playerRoot.querySelectorAll<HTMLElement>(".shk-bar_played").forEach(progress => {
        progress.removeAttribute("role")
        progress.removeAttribute("aria-label")
        progress.removeAttribute("aria-valuenow")
        progress.removeAttribute("aria-valuemin")
        progress.removeAttribute("aria-valuemax")
      })
    }

    normalizeProgressSemantics()
    const observer = new MutationObserver(normalizeProgressSemantics)
    observer.observe(playerRoot, { childList: true, subtree: true })
    return () => observer.disconnect()
  }, [playerRef])

  return (
    <section className="room-player-card" aria-labelledby="room-player-title">
      <div className="room-player-intro">
        <div>
          <span className="room-player-kicker">NOW PLAYING</span>
          <h2 id="room-player-title">当前播放声场</h2>
        </div>
        <div className="room-player-signal" aria-hidden="true">
          <span />
          <span />
          <span />
          <span />
          <span />
        </div>
      </div>
      <div ref={playerRef} className="rp-player" />
      {followingPaused && (
        <div
          className="room-auth-banner"
          role="alert"
          data-testid="following-paused-banner"
          style={{
            marginTop: "12px",
            padding: "10px 14px",
            borderRadius: "12px",
            border: "1px solid rgba(217, 119, 6, 0.35)",
            background: "rgba(254, 243, 199, 0.72)",
            display: "flex",
            alignItems: "center",
            justifyContent: "space-between",
            gap: "12px",
            fontSize: "13px",
          }}
        >
          <span>{followingPauseReason || "当前曲目播放授权已失效，已暂停本机跟听（不影响房间内其他成员）"}</span>
          {onResumeFollowing && (
            <button
              type="button"
              data-testid="resume-following-btn"
              onClick={onResumeFollowing}
              style={{
                flexShrink: 0,
                padding: "6px 12px",
                borderRadius: "8px",
                border: "none",
                cursor: "pointer",
                background: "#1f2937",
                color: "#ffffff",
                fontSize: "12px",
                fontWeight: 600,
              }}
            >
              恢复跟听
            </button>
          )}
        </div>
      )}
    </section>
  )
}

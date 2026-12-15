import { useCallback, useEffect, useState } from "react"
import {
  castRoomVote,
  fetchDjState,
  fetchGroupRecommendations,
  fetchRoomVotes,
  toggleRoomDj,
  triggerDjTick,
  withdrawRoomVote,
  type DjRoomStateView,
  type GroupRecommendView,
  type RoomVotesState,
} from "../../services/djRecommendRequest"

interface DjRecommendBarProps {
  roomId: string
  amIOwner: boolean
  queueSignature: string
}

export default function DjRecommendBar({ roomId, amIOwner, queueSignature }: DjRecommendBarProps) {
  const [djState, setDjState] = useState<DjRoomStateView | null>(null)
  const [recView, setRecView] = useState<GroupRecommendView | null>(null)
  const [votesView, setVotesView] = useState<RoomVotesState | null>(null)
  const [showVotes, setShowVotes] = useState(false)
  const [busy, setBusy] = useState(false)
  const [feedback, setFeedback] = useState("")

  const refreshDj = useCallback(async () => {
    if (!roomId) return
    const res = await fetchDjState(roomId)
    if (res.ok && res.data) {
      setDjState(res.data)
      setFeedback("")
    }
  }, [roomId])

  const refreshRecommendations = useCallback(async () => {
    if (!roomId) return
    const [recRes, voteRes] = await Promise.all([
      fetchGroupRecommendations(roomId),
      fetchRoomVotes(roomId),
    ])
    if (recRes.ok && recRes.data) setRecView(recRes.data)
    if (voteRes.ok && voteRes.data) setVotesView(voteRes.data)
  }, [roomId])

  useEffect(() => {
    void refreshDj()
  }, [refreshDj, queueSignature])

  useEffect(() => {
    if (showVotes) void refreshRecommendations()
  }, [showVotes, refreshRecommendations, queueSignature])

  const onToggleDj = async () => {
    if (!roomId || !amIOwner || busy) return
    const nextEnabled = !djState?.enabled
    setBusy(true)
    setFeedback("")
    try {
      const res = await toggleRoomDj(roomId, nextEnabled)
      if (!res.ok || !res.data) {
        setFeedback(res.showMsg || "切换 AI DJ 失败，请保持手动播放")
        return
      }
      setDjState(res.data)
      if (nextEnabled) {
        const tick = await triggerDjTick(roomId)
        if (tick.ok && tick.data?.djState) setDjState(tick.data.djState)
      }
    } finally {
      setBusy(false)
    }
  }

  const onVoteToggle = async (recordingId: string, currentlyVoted: boolean) => {
    if (!roomId || busy) return
    setBusy(true)
    setFeedback("")
    try {
      const roundId = recView?.roundId || votesView?.roundId || djState?.voteRoundId
      const res = currentlyVoted
        ? await withdrawRoomVote(roomId, recordingId, roundId)
        : await castRoomVote(roomId, recordingId, roundId)
      if (res.ok && res.data) {
        setVotesView(res.data)
        await refreshRecommendations()
      } else {
        setFeedback(res.showMsg || "投票操作失败")
      }
    } finally {
      setBusy(false)
    }
  }

  if (!roomId) return null

  const djEnabled = Boolean(djState?.enabled)
  const djPaused = djState?.status?.startsWith("PAUSED_")
  const statusLabel = djPaused
    ? "AI DJ 已暂停"
    : djEnabled
      ? "AI DJ 运行中（仅队尾续歌）"
      : "AI DJ 已关闭"

  const myVotedSet = new Set((votesView?.tallies || []).filter(t => t.myVoted).map(t => t.recordingId))

  return (
    <div className="room-dj" aria-label="AI DJ 与下一首投票">
      <div className="room-dj__bar">
        <div className="room-dj__status">
          <span className={`room-dj__dot ${djEnabled ? (djPaused ? "room-dj__dot_paused" : "room-dj__dot_on") : ""}`} />
          <strong>{statusLabel}</strong>
          {djState?.statusMessage && <span className="room-dj__msg">{djState.statusMessage}</span>}
        </div>
        <div className="room-dj__controls">
          {amIOwner ? (
            <button
              type="button"
              className={`room-dj__btn ${djEnabled ? "room-dj__btn_stop" : ""}`}
              disabled={busy}
              onClick={() => void onToggleDj()}
            >
              {djEnabled ? "关闭 AI DJ" : "开启 AI DJ"}
            </button>
          ) : (
            <span className="room-dj__readonly">房主可开关 DJ</span>
          )}
          <button
            type="button"
            className="room-dj__btn"
            onClick={() => setShowVotes(v => !v)}
          >
            {showVotes ? "收起投票推荐" : "下一首投票"}
          </button>
        </div>
      </div>

      {feedback && <div className="room-dj__feedback">{feedback}</div>}

      {showVotes && (
        <div className="room-vote">
          <div className="room-vote__head">
            <span>群体推荐（仅展示房间汇总理由，共同可播优先）</span>
            <button type="button" className="room-dj__btn" disabled={busy} onClick={() => void refreshRecommendations()}>
              刷新候选
            </button>
          </div>
          {recView?.notice && <div className="room-vote__notice">{recView.notice}</div>}
          {recView && recView.candidates.length > 0 ? (
            <ul className="room-vote__list">
              {recView.candidates.map(cand => {
                const voted = myVotedSet.has(cand.recordingId)
                return (
                  <li key={cand.recordingId} className="room-vote__item">
                    <div className="room-vote__meta">
                      <span className="room-vote__title">{cand.title} · {cand.artist}</span>
                      <span className="room-vote__reason">{cand.roomReasons.join(" · ")}</span>
                    </div>
                    <button
                      type="button"
                      className={`room-dj__btn ${voted ? "room-dj__btn_voted" : ""}`}
                      disabled={busy}
                      onClick={() => void onVoteToggle(cand.recordingId, voted)}
                    >
                      {voted ? `已投票 (${cand.voteCount}) · 撤票` : `投票 (${cand.voteCount})`}
                    </button>
                  </li>
                )
              })}
            </ul>
          ) : (
            <div className="room-vote__empty">暂无可投票的共同可播候选，可继续手动点歌或浏览自建曲库。</div>
          )}
        </div>
      )}
    </div>
  )
}

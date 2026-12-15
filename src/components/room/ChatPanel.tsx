import { memo, useEffect, useMemo, useRef, useState, type FormEvent, type KeyboardEvent } from "react"
import type { ChatMessage, PageParticipant, RoomNotice } from "../../types"
import {
  cancelAgentPlan,
  confirmAgentPlan,
  getAgentReceipt,
  previewAgentPlanStream,
  type AgentPlanView,
} from "../../services/agentRequest"

const MAX_CHAT_CONTENT_LENGTH = 300

interface ChatPanelProps {
  roomId?: string
  messages: ChatMessage[]
  roomNotices: RoomNotice[]
  participants: PageParticipant[]
  chatError?: string
  onSendMessage: (content: string) => boolean
  onClearError: () => void
}

type ChatEntry =
  | { entryType: "chat"; message: ChatMessage; createdAt: number }
  | { entryType: "notice"; notice: RoomNotice; createdAt: number }

const ChatPanel = memo(function ChatPanel({
  roomId = "",
  messages,
  roomNotices,
  participants,
  chatError,
  onSendMessage,
  onClearError,
}: ChatPanelProps) {
  const [mode, setMode] = useState<"friends" | "agent">("friends")
  const [draft, setDraft] = useState("")
  const [localError, setLocalError] = useState("")
  const [agentBusy, setAgentBusy] = useState(false)
  const [agentProgress, setAgentProgress] = useState("")
  const [agentFeedback, setAgentFeedback] = useState("")
  const [activePlan, setActivePlan] = useState<AgentPlanView | null>(null)
  const [lastAgentPrompt, setLastAgentPrompt] = useState("")
  const [needsRePreview, setNeedsRePreview] = useState(false)
  const messageListRef = useRef<HTMLDivElement | null>(null)
  const myGuestId = useMemo(() => participants.find(item => item.isMe)?.guestId || "", [participants])
  const entries = useMemo<ChatEntry[]>(() => [
    ...messages.map(message => ({ entryType: "chat" as const, message, createdAt: message.createdAt })),
    ...roomNotices.map(notice => ({ entryType: "notice" as const, notice, createdAt: notice.createdAt })),
  ].sort((a, b) => a.createdAt - b.createdAt).slice(-80), [messages, roomNotices])
  const charCount = draft.trim().length
  const errorText = localError || chatError || ""

  useEffect(() => {
    const messageList = messageListRef.current
    if (!messageList) return
    messageList.scrollTop = messageList.scrollHeight
  }, [entries.length])

  const requestAgentPreview = async (promptText: string, parentPlanId?: string) => {
    if (!roomId) {
      setLocalError("当前房间未就绪，请稍后重试")
      return
    }
    setAgentBusy(true)
    setLocalError("")
    setAgentFeedback("")
    setNeedsRePreview(false)
    setLastAgentPrompt(promptText)
    setAgentProgress("正在连接点歌助手…")
    try {
      const res = await previewAgentPlanStream(
        { roomId, prompt: promptText, parentPlanId },
        (_stage, msg) => setAgentProgress(msg),
      )
      if (!res.ok) {
        setLocalError(res.message)
        setAgentProgress("")
        return
      }
      setActivePlan(res.plan)
      setAgentProgress("")
      setDraft("")
    } catch {
      setLocalError("点歌助手请求超时，可继续使用手动点歌")
      setAgentProgress("")
    } finally {
      setAgentBusy(false)
    }
  }

  const onConfirmPlan = async () => {
    if (!activePlan || agentBusy) return
    setAgentBusy(true)
    setLocalError("")
    try {
      const res = await confirmAgentPlan(activePlan.planId, activePlan.requestId)
      if (res.code === "0000" && res.data?.ok) {
        setAgentFeedback(res.data.message || "已确认并同步到房间队列")
        setActivePlan(null)
        setNeedsRePreview(false)
      } else if (res.code === "E4009") {
        setLocalError(res.showMsg || "队列已变化，请重新预览后再确认")
        setNeedsRePreview(true)
      } else {
        setLocalError(res.showMsg || "当前无权执行该操作预览")
        if (res.code === "E4003" || res.code === "E4006") setActivePlan(null)
      }
    } catch {
      const verified = await getAgentReceipt(roomId, activePlan.requestId)
      if (verified?.code === "0000" && verified.data?.ok) {
        setAgentFeedback(verified.data.message || "已核实：操作已成功同步到房间队列")
        setActivePlan(null)
        setNeedsRePreview(false)
      } else {
        setLocalError("确认请求结果待核实，可点击确认重试（不会重复执行）或刷新队列")
      }
    } finally {
      setAgentBusy(false)
    }
  }

  const onCancelPlan = async () => {
    if (!activePlan || agentBusy) return
    setAgentBusy(true)
    setLocalError("")
    try {
      const res = await cancelAgentPlan(activePlan.planId)
      if (res.code === "0000") {
        setActivePlan(null)
        setNeedsRePreview(false)
        setAgentFeedback("已取消本次点歌预览")
      } else {
        setActivePlan(null)
        setNeedsRePreview(false)
        setLocalError(res.showMsg || "该预览已确认或已处理，无法取消")
      }
    } catch {
      setLocalError("取消请求暂未收到回执，请刷新确认当前状态")
    } finally {
      setAgentBusy(false)
    }
  }

  const submit = () => {
    const content = draft.trim()
    if (!content) {
      setLocalError(mode === "agent" ? "请输入点歌或整理队列的需求" : "消息不能为空")
      return
    }
    if (content.length > MAX_CHAT_CONTENT_LENGTH) {
      setLocalError(`消息不能超过 ${MAX_CHAT_CONTENT_LENGTH} 个字符`)
      return
    }

    setLocalError("")
    onClearError()
    if (mode === "agent") {
      void requestAgentPreview(content, activePlan?.planId)
      return
    }
    if (onSendMessage(content)) setDraft("")
  }

  const onSubmit = (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault()
    submit()
  }

  const onKeyDown = (event: KeyboardEvent<HTMLTextAreaElement>) => {
    if (event.key !== "Enter" || event.shiftKey) return
    event.preventDefault()
    submit()
  }

  return (
    <section className="room-chat" aria-label="房间聊天与动态">
      <div className="room-chat__head">
        <div>
          <div className="room-panel-kicker"><span aria-hidden="true" /> LIVE ROOM</div>
          <h2>聊天与点歌助手</h2>
          <p>{messages.length > 0 || roomNotices.length > 0 ? `聊天 ${messages.length} 条 · 动态 ${roomNotices.length} 条` : "暂无聊天消息 · 暂无房间动态"}</p>
        </div>
        <div className="room-chat__modes" role="tablist" aria-label="输入目标切换">
          <button
            type="button"
            role="tab"
            aria-selected={mode === "friends"}
            className={`room-chat__mode-btn ${mode === "friends" ? "is-active" : ""}`}
            onClick={() => { setMode("friends"); setLocalError("") }}
          >发给朋友</button>
          <button
            type="button"
            role="tab"
            aria-selected={mode === "agent"}
            className={`room-chat__mode-btn ${mode === "agent" ? "is-active" : ""}`}
            onClick={() => { setMode("agent"); setLocalError("") }}
          >AI 助手</button>
        </div>
      </div>

      <div className="room-chat__messages" ref={messageListRef} role="log" aria-live="polite" aria-relevant="additions text">
        {entries.length < 1 ? (
          <div className="room-chat__empty">
            <span>暂无聊天消息</span>
            <span>暂无房间动态</span>
          </div>
        ) : entries.map(entry => {
          if (entry.entryType === "notice") {
            return (
              <div key={`notice-${entry.notice.id}`} className={`room-chat__notice room-chat__notice_${entry.notice.type}`}>
                <span className="room-chat__notice-time">{formatChatTime(entry.notice.createdAt)}</span>
                <span className="room-chat__notice-content">{entry.notice.content}</span>
              </div>
            )
          }
          const message = entry.message
          const isMine = message.senderId === myGuestId
          return (
            <div key={`chat-${message.id}`} className={`room-chat__message ${isMine ? "room-chat__message_mine" : ""}`}>
              <div className="room-chat__meta">
                <span className="room-chat__sender">{isMine ? "我" : (message.senderName || "成员")}</span>
                <span className="room-chat__time">{formatChatTime(message.createdAt)}</span>
              </div>
              <div className="room-chat__bubble">{message.content}</div>
            </div>
          )
        })}
      </div>

      {agentProgress && (
        <div className="room-agent__status" role="status" aria-live="polite">{agentProgress}</div>
      )}
      {agentFeedback && !activePlan && (
        <div className="room-agent__status" role="status">{agentFeedback}</div>
      )}

      {activePlan && (
        <section className="room-agent__card" aria-label="AI 操作预览卡">
          <div className="room-agent__card-head">
            <strong>{activePlan.summary}</strong>
            <span>v{activePlan.expectedQueueVersion} · {activePlan.modelVersion}</span>
          </div>
          {activePlan.unknownConditions.length > 0 && (
            <div className="room-agent__note">未知条件：{activePlan.unknownConditions.join("；")}</div>
          )}
          {activePlan.warnings.length > 0 && (
            <div className="room-agent__warn">{activePlan.warnings.join("；")}</div>
          )}
          <ul className="room-agent__ops">
            {activePlan.operations.map((op, idx) => (
              <li key={`${op.op}-${op.itemId || op.recordingId || idx}`}>
                <span className={`room-agent__tag room-agent__tag_${op.op.toLowerCase()}`}>
                  {op.op === "ADD" ? "加入" : op.op === "REMOVE" ? "移除" : "保留"}
                </span>
                <span className="room-agent__track">
                  {op.title}{op.artist ? ` - ${op.artist}` : ""}{op.versionLabel ? ` (${op.versionLabel})` : ""}
                </span>
                <span className="room-agent__reason">{op.reason}</span>
              </li>
            ))}
          </ul>
          <div className="room-agent__actions">
            {needsRePreview ? (
              <button type="button" disabled={agentBusy} onClick={() => void requestAgentPreview(lastAgentPrompt, activePlan.parentPlanId || undefined)}>
                重新预览
              </button>
            ) : (
              <button type="button" disabled={agentBusy} onClick={() => void onConfirmPlan()}>
                确认执行
              </button>
            )}
            <button type="button" className="room-agent__cancel" disabled={agentBusy} onClick={() => void onCancelPlan()}>
              取消
            </button>
          </div>
        </section>
      )}

      <form className="room-chat__form" onSubmit={onSubmit}>
        <label className="room-chat__label" htmlFor="room-chat-message">
          {mode === "agent" ? "向 AI 点歌助手提问" : "发送消息"}
        </label>
        <textarea
          id="room-chat-message"
          value={draft}
          rows={2}
          disabled={agentBusy}
          placeholder={mode === "agent"
            ? (activePlan ? "可继续追问，如“保留前两首，其余换成纯音乐”" : "例如：来两首适合夜间写代码的纯音乐，别放钢琴曲；或“给队列去重”")
            : "输入消息，Enter 发送"}
          aria-describedby="room-chat-count room-chat-error"
          aria-invalid={Boolean(errorText)}
          onChange={(event) => {
            setDraft(event.target.value)
            setLocalError("")
            if (chatError) onClearError()
          }}
          onKeyDown={onKeyDown}
        />
        <div className="room-chat__footer">
          <div id="room-chat-count" className={`room-chat__count ${charCount > MAX_CHAT_CONTENT_LENGTH ? "room-chat__count_error" : ""}`}>
            {charCount}/{MAX_CHAT_CONTENT_LENGTH}
          </div>
          <button type="submit" disabled={agentBusy || charCount < 1 || charCount > MAX_CHAT_CONTENT_LENGTH}>
            {mode === "agent" ? (agentBusy ? "生成中…" : "生成预览") : "发送"}
          </button>
        </div>
        <div id="room-chat-error" className="room-chat__error" role="alert">{errorText}</div>
      </form>
    </section>
  )
})

export default ChatPanel

function formatChatTime(createdAt: number): string {
  const date = new Date(createdAt)
  const hour = `${date.getHours()}`.padStart(2, "0")
  const minute = `${date.getMinutes()}`.padStart(2, "0")
  return `${hour}:${minute}`
}

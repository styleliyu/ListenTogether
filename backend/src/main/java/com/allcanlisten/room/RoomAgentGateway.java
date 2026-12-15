package com.allcanlisten.room;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import com.allcanlisten.recommend.RecommendationService;
import com.allcanlisten.recommend.RecommendationService.RoomContextSignature;
import com.allcanlisten.room.RoomModels.MemberRow;
import com.allcanlisten.room.RoomModels.QueueItem;
import com.allcanlisten.room.RoomModels.QueueState;
import com.allcanlisten.room.RoomModels.RoomRow;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

/**
 * Single authoritative room query & whitelisted command gateway exposed to com.allcanlisten.agent.
 * Ensures the Music Agent never writes directly to room tables or bypasses permissions, queue_version,
 * playing-item protection, idempotency receipts, or ordered room_events broadcasting.
 */
@Service
public class RoomAgentGateway {
    private static final Set<String> WHITELISTED_OPS = Set.of("ADD", "REMOVE", "MOVE_NEXT");

    private final JdbcClient db;
    private final JsonMapper json;
    private final RoomService rooms;
    private final RoomEventStore eventStore;
    private final RoomChannel channel;
    private final RoomTransactions tx;
    private final RecommendationService recommendations;

    RoomAgentGateway(
            JdbcClient db,
            JsonMapper json,
            RoomService rooms,
            RoomEventStore eventStore,
            RoomChannel channel,
            RoomTransactions tx,
            RecommendationService recommendations) {
        this.db = db;
        this.json = json;
        this.rooms = rooms;
        this.eventStore = eventStore;
        this.channel = channel;
        this.tx = tx;
        this.recommendations = recommendations;
    }

    public record QueueItemInfo(
            String itemId, String recordingId, String sourceType, String title, String artist, String audioUrl, boolean playing) {}

    public record RoomQueueSnapshot(
            String roomId, String roomName, String state, long queueVersion, String currentItemId,
            String playStatus, boolean canManageQueue, boolean canControlPlayback,
            String actorGuestId, long actorMemberGeneration, List<QueueItemInfo> items) {}

    public record WhitelistedAction(
            String op, String itemId, String recordingId, String title, String artist,
            String sourceType, String audioUrl) {}

    public record CommitResult(
            boolean ok, int httpStatus, String code, String message,
            long newQueueVersion, int addedCount, int removedCount, boolean replayedFromReceipt) {}

    public record CommitOutcome(CommitResult result, long latestSeq) {}

    private record ReceiptRow(String requestFingerprint, String responseCode, String responseBody) {}

    public RoomQueueSnapshot readRoomQueue(String roomId, String actorClientId) {
        return readRoomQueue(roomId, actorClientId, null);
    }

    public RoomQueueSnapshot readRoomQueue(String roomId, String actorClientId, String authUserId) {
        return tx.inReadTx(() -> {
            RoomRow room = db.sql("SELECT * FROM rooms WHERE id = ?")
                    .param(roomId).query(RoomRow.class).optional().orElse(null);
            if (room == null || !"OK".equals(room.state())) return null;
            MemberRow member = rooms.findMember(roomId, actorClientId);
            if (member == null || !member.matchesUser(authUserId)) return null;

            QueueState queue = rooms.loadQueueIfPresent(room);
            List<QueueItemInfo> items = new ArrayList<>();
            String currentId = queue == null ? null : queue.currentItemId();
            if (queue != null) {
                for (QueueItem item : queue.items()) {
                    boolean isPlaying = currentId != null && currentId.equals(item.id());
                    items.add(new QueueItemInfo(
                            item.id(), item.recordingId(), item.sourceType(), item.title(),
                            item.artist(), item.audioUrl(), isPlaying));
                }
            }
            return new RoomQueueSnapshot(
                    room.id(), room.name(), room.state(), room.queueVersion(), currentId,
                    room.playStatus(), room.canManageQueue(actorClientId, authUserId),
                    room.canControlPlayback(actorClientId, authUserId),
                    member.guestId(), member.memberGeneration(), items);
        });
    }

    public CommitResult applyWhitelistedPlan(
            String roomId, String actorClientId, String requestId,
            long expectedQueueVersion, List<WhitelistedAction> actions, String noticeSummary) {
        return applyWhitelistedPlan(roomId, actorClientId, null, null, "", requestId, expectedQueueVersion, actions, noticeSummary);
    }

    public CommitResult applyWhitelistedPlan(
            String roomId, String actorClientId, String authUserId, Long expectedMemberGeneration,
            String requestId, long expectedQueueVersion, List<WhitelistedAction> actions, String noticeSummary) {
        return applyWhitelistedPlan(roomId, actorClientId, authUserId, expectedMemberGeneration, "", requestId, expectedQueueVersion, actions, noticeSummary);
    }

    public CommitResult applyWhitelistedPlan(
            String roomId, String actorClientId, String authUserId, Long expectedMemberGeneration,
            String planId, String requestId, long expectedQueueVersion, List<WhitelistedAction> actions, String noticeSummary) {
        CommitOutcome committed = tx.inWriteTx(() -> applyWhitelistedPlanInCurrentTx(
                roomId, actorClientId, authUserId, expectedMemberGeneration,
                planId, requestId, expectedQueueVersion, actions, noticeSummary));
        notifyAfterCommit(roomId, committed.latestSeq());
        return committed.result();
    }

    public void notifyAfterCommit(String roomId, long latestSeq) {
        if (latestSeq > 0) {
            channel.afterExternalCommit(roomId, latestSeq);
        }
    }

    /**
     * Checks whether a receipt already exists for (roomId, actorClientId, requestId) within the caller's
     * active transaction. Returns null if no receipt exists, replays the receipt if the fingerprint
     * (including planId, expectedQueueVersion and actions) matches, or returns 409 E4009 on mismatch.
     */
    public CommitResult lookupMatchingReceiptInCurrentTx(
            String roomId, String actorClientId, String planId, String requestId,
            long expectedQueueVersion, List<WhitelistedAction> actions) {
        if (requestId == null || requestId.isBlank()) return null;
        ReceiptRow existing = db.sql("""
                SELECT request_fingerprint, response_code, response_body
                FROM room_command_receipts
                WHERE room_id = ? AND actor_id = ? AND request_id = ?
                """).params(roomId, actorClientId, requestId).query(ReceiptRow.class).optional().orElse(null);
        if (existing == null) return null;
        String fp = fingerprint(planId, expectedQueueVersion, actions);
        if (!existing.requestFingerprint().equals(fp)) {
            return new CommitResult(false, 409, "E4009", "相同请求 ID 但参数或计划不一致", expectedQueueVersion, 0, 0, false);
        }
        return parseReceipt(existing, true);
    }

    public CommitResult lookupReceipt(String roomId, String actorClientId, String requestId) {
        return tx.inReadTx(() -> {
            ReceiptRow row = db.sql("""
                    SELECT request_fingerprint, response_code, response_body
                    FROM room_command_receipts
                    WHERE room_id = ? AND actor_id = ? AND request_id = ?
                    """).params(roomId, actorClientId, requestId).query(ReceiptRow.class).optional().orElse(null);
            if (row == null) return null;
            return parseReceipt(row, true);
        });
    }

    public CommitOutcome applyWhitelistedPlanInCurrentTx(
            String roomId, String actorClientId, String authUserId, Long expectedMemberGeneration,
            String planId, String requestId, long expectedQueueVersion, List<WhitelistedAction> actions, String noticeSummary) {
        if (requestId == null || requestId.isBlank() || actions == null || actions.isEmpty()) {
            return new CommitOutcome(new CommitResult(false, 400, "E4000", "请求参数不完整", 0, 0, 0, false), 0);
        }
        for (WhitelistedAction action : actions) {
            if (action == null || !WHITELISTED_OPS.contains(action.op())) {
                return new CommitOutcome(new CommitResult(false, 400, "E4000", "包含非白名单操作", 0, 0, 0, false), 0);
            }
        }

        RoomRow room = rooms.lockRoom(roomId);
        if (room == null || !"OK".equals(room.state())) {
            return new CommitOutcome(new CommitResult(false, 404, "E4004", "房间不存在或已关闭", 0, 0, 0, false), 0);
        }

        String fingerprint = fingerprint(planId, expectedQueueVersion, actions);
        ReceiptRow existing = db.sql("""
                SELECT request_fingerprint, response_code, response_body
                FROM room_command_receipts
                WHERE room_id = ? AND actor_id = ? AND request_id = ?
                """).params(roomId, actorClientId, requestId).query(ReceiptRow.class).optional().orElse(null);
        if (existing != null) {
            if (!existing.requestFingerprint().equals(fingerprint)) {
                return new CommitOutcome(new CommitResult(false, 409, "E4009", "相同请求 ID 但参数或计划不一致", room.queueVersion(), 0, 0, false), 0);
            }
            return new CommitOutcome(parseReceipt(existing, true), 0);
        }

        MemberRow actor = rooms.findMember(roomId, actorClientId);
        if (actor == null || !actor.matchesUser(authUserId)) {
            return new CommitOutcome(new CommitResult(false, 403, "E4003", "发起人已离开房间，无法执行提案", room.queueVersion(), 0, 0, false), 0);
        }
        if (expectedMemberGeneration != null && expectedMemberGeneration > 0
                && actor.memberGeneration() != expectedMemberGeneration) {
            return new CommitOutcome(new CommitResult(false, 403, "E4003", "发起人已离房或重新加入，旧预览已失效", room.queueVersion(), 0, 0, false), 0);
        }
        if (!room.canManageQueue(actorClientId, authUserId)) {
            return new CommitOutcome(new CommitResult(false, 403, "E4003", "发起人当前没有管理队列权限", room.queueVersion(), 0, 0, false), 0);
        }
        if (room.queueVersion() != expectedQueueVersion) {
            return new CommitOutcome(new CommitResult(
                    false, 409, "E4009", "队列已发生变化，请重新预览后再确认", room.queueVersion(), 0, 0, false), 0);
        }

        QueueState base = rooms.loadQueueIfPresent(room);
        boolean wasEmptyQueue = base != null && base.items().isEmpty();
        if (base == null) {
            QueueItem current = RoomModels.contentToQueueItem(json.readTree(room.content()));
            base = RoomModels.normalizeQueue(List.of(current), 0, current.id(), "sequence");
        }
        List<QueueItem> mutable = new ArrayList<>(base.items());
        String protectedCurrentId = base.currentItemId();
        int addedCount = 0;
        int removedCount = 0;

        for (WhitelistedAction action : actions) {
            if ("REMOVE".equals(action.op())) {
                if (action.itemId() == null || action.itemId().isBlank()) {
                    return new CommitOutcome(new CommitResult(false, 400, "E4000", "删除操作缺少条目 ID", room.queueVersion(), 0, 0, false), 0);
                }
                if (action.itemId().equals(protectedCurrentId)) {
                    return new CommitOutcome(new CommitResult(false, 409, "E4009", "正在播放的条目受保护，不允许删除", room.queueVersion(), 0, 0, false), 0);
                }
                boolean removed = mutable.removeIf(i -> i.id().equals(action.itemId()));
                if (!removed) {
                    return new CommitOutcome(new CommitResult(false, 409, "E4009", "目标条目已不存在，请重新预览", room.queueVersion(), 0, 0, false), 0);
                }
                removedCount++;
            } else if ("ADD".equals(action.op())) {
                String title = action.title() == null ? "" : action.title().strip();
                if (title.isEmpty()) continue;
                String itemId = (action.itemId() != null && !action.itemId().isBlank())
                        ? action.itemId()
                        : "ai:" + UUID.randomUUID().toString().substring(0, 12);
                String recId = action.recordingId() == null ? "" : action.recordingId();
                String sourceType = (action.sourceType() == null || action.sourceType().isBlank()) ? "self_hosted" : action.sourceType();
                String audioUrl = action.audioUrl() == null ? "" : action.audioUrl();
                List<String> existingIds = mutable.stream().map(QueueItem::id).toList();
                QueueItem distinct = RoomModels.ensureDistinctItemIds(existingIds, List.of(
                        new QueueItem(itemId, recId, sourceType, title,
                                action.artist() == null ? "" : action.artist(), "", "", recId, audioUrl))).getFirst();
                mutable.add(distinct);
                addedCount++;
            } else if ("MOVE_NEXT".equals(action.op())) {
                if (action.itemId() == null || action.itemId().equals(protectedCurrentId)) continue;
                int idx = -1;
                for (int i = 0; i < mutable.size(); i++) {
                    if (mutable.get(i).id().equals(action.itemId())) { idx = i; break; }
                }
                if (idx >= 0) {
                    QueueItem moving = mutable.remove(idx);
                    int curIdx = 0;
                    for (int i = 0; i < mutable.size(); i++) {
                        if (mutable.get(i).id().equals(protectedCurrentId)) { curIdx = i; break; }
                    }
                    mutable.add(Math.min(mutable.size(), curIdx + 1), moving);
                }
            }
        }

        QueueState next = RoomModels.normalizeQueue(mutable, base.currentIndex(), protectedCurrentId, base.playMode());
        long now = System.currentTimeMillis();
        long newQueueVersion = room.queueVersion() + 1;

        rooms.replaceQueueItems(roomId, next.items());
        Map<String, Object> status = new HashMap<>();
        status.put("roomId", roomId);
        if (wasEmptyQueue && !next.items().isEmpty()) {
            QueueItem first = next.items().get(next.currentIndex());
            Map<String, Object> contentMap = RoomModels.itemToContent(first);
            long nextPlayEpoch = room.playEpoch() + 1;
            db.sql("""
                    UPDATE rooms SET content = ?, has_queue = TRUE, current_index = ?, current_item_id = ?,
                        play_mode = ?, play_status = 'PAUSED', content_stamp = 0, operate_stamp = ?,
                        play_epoch = ?, play_epoch_started_at = ?, operator = ?, queue_version = ? WHERE id = ?
                    """).params(json.writeValueAsString(contentMap), next.currentIndex(), next.currentItemId(),
                    next.playMode(), now, nextPlayEpoch, now, actor.guestId(), newQueueVersion, roomId).update();
            status.put("content", contentMap);
            status.put("playStatus", "PAUSED");
            status.put("contentStamp", 0L);
            status.put("operateStamp", now);
            status.put("playEpoch", nextPlayEpoch);
        } else {
            db.sql("""
                    UPDATE rooms SET has_queue = TRUE, current_index = ?, current_item_id = ?,
                        play_mode = ?, operator = ?, queue_version = ? WHERE id = ?
                    """).params(next.currentIndex(), next.currentItemId(), next.playMode(), actor.guestId(), newQueueVersion, roomId).update();
            status.put("content", json.readTree(room.content()));
            status.put("playStatus", room.playStatus());
            status.put("contentStamp", room.contentStamp());
            status.put("operateStamp", room.operateStamp());
            status.put("playEpoch", room.playEpoch());
        }
        status.put("speedRate", room.speedRate());
        status.put("operator", actor.guestId());
        status.put("queue", next.view());
        status.put("currentIndex", next.currentIndex());
        if (next.currentItemId() != null) status.put("currentItemId", next.currentItemId());
        status.put("playMode", next.playMode());

        String text = (noticeSummary != null && !noticeSummary.isBlank())
                ? noticeSummary
                : String.format("AI 助手已更新队列（新增 %d 首，移除 %d 首）", addedCount, removedCount);
        var notice = rooms.appendNotice(roomId, "queue", text, now);
        List<Map<String, Object>> events = List.of(
                Map.of("responseType", "NEW_STATUS", "roomStatus", status),
                rooms.noticeEvent(notice));
        long latestSeq = eventStore.appendEvents(roomId, room.eventSeq(), events, null, false, now);

        CommitResult result = new CommitResult(true, 200, "0000", "已确认并同步到房间队列", newQueueVersion, addedCount, removedCount, false);
        db.sql("""
                INSERT INTO room_command_receipts (
                    room_id, actor_id, request_id, request_fingerprint, response_code, response_body, created_at
                ) VALUES (?, ?, ?, ?, '0000', ?, ?)
                """).params(roomId, actorClientId, requestId, fingerprint, json.writeValueAsString(result), now).update();

        return new CommitOutcome(result, latestSeq);
    }

    private String fingerprint(String planId, long expectedVersion, List<WhitelistedAction> actions) {
        String raw = "AGENT_PLAN|" + (planId == null ? "" : planId) + "|" + expectedVersion + "|" + json.writeValueAsString(actions);
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(raw.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private CommitResult parseReceipt(ReceiptRow row, boolean replayed) {
        CommitResult saved = json.readValue(row.responseBody(), CommitResult.class);
        return new CommitResult(saved.ok(), saved.httpStatus(), saved.code(), saved.message(),
                saved.newQueueVersion(), saved.addedCount(), saved.removedCount(), replayed);
    }

    // ==================== Stage 06: Authoritative AI DJ State, Lease & Tail-Append ====================

    public record DjTaskView(
            String taskId, long generation, long slot, String instanceId, String status,
            String candidateRecordingId, String reason, long updatedAt) {}

    public record DjRoomState(
            String roomId, boolean enabled, long generation, long memberVersion, long queueVersion,
            String voteRoundId,
            int remainingAfterCurrent, int targetBuffer, String status, String statusMessage,
            List<DjTaskView> recentTasks) {}

    public record DjLeaseClaim(
            boolean claimed, String skipReason, String roomId, long generation, long slot,
            String taskId, long baseQueueVersion, long baseMemberVersion,
            String baseProfileSig, String baseGrantSig, List<String> queueRecordingIds) {}

    public record DjCommitResult(
            boolean committed, boolean shouldRetryFresh, String code, String message,
            long newQueueVersion, String appendedItemId, String recordingId) {}

    private record DjTaskRow(
            String roomId, long djGeneration, long slot, String taskId, String instanceId,
            String status, long leaseExpiresAt, long baseQueueVersion, long baseMemberVersion,
            String baseProfileSig, String baseGrantSig, String candidateRecordingId, String reason,
            long createdAt, long updatedAt) {}

    private record DjToggleTx(DjRoomState state, long latestSeq) {}
    private record DjCommitTx(DjCommitResult result, long latestSeq) {}

    public List<String> listDjActiveRoomIds() {
        return tx.inReadTx(() -> db.sql("SELECT id FROM rooms WHERE state = 'OK' AND dj_enabled = TRUE")
                .query(String.class).list());
    }

    public DjRoomState readDjState(String roomId, String callerClientId) {
        return readDjState(roomId, callerClientId, null);
    }

    public DjRoomState readDjState(String roomId, String callerClientId, String authUserId) {
        return tx.inReadTx(() -> {
            RoomRow room = db.sql("SELECT * FROM rooms WHERE id = ?")
                    .param(roomId).query(RoomRow.class).optional().orElse(null);
            if (room == null || !"OK".equals(room.state())) return null;
            if (callerClientId != null && !callerClientId.isBlank()) {
                MemberRow member = rooms.findMember(roomId, callerClientId);
                if (member == null || !member.matchesUser(authUserId)) {
                    throw new SecurityException("仅房间内活跃成员可查看 AI DJ 状态");
                }
            }
            return toDjState(room);
        });
    }

    public DjRoomState setDjEnabled(String roomId, String actorClientId, boolean enabled, Integer targetBuffer) {
        return setDjEnabled(roomId, actorClientId, null, enabled, targetBuffer);
    }

    public DjRoomState setDjEnabled(String roomId, String actorClientId, String authUserId, boolean enabled, Integer targetBuffer) {
        DjToggleTx committed = tx.inWriteTx(() -> setDjEnabledInTx(roomId, actorClientId, authUserId, enabled, targetBuffer));
        if (committed.latestSeq() > 0) {
            channel.afterExternalCommit(roomId, committed.latestSeq());
        }
        return committed.state();
    }

    private DjToggleTx setDjEnabledInTx(String roomId, String actorClientId, String authUserId, boolean enabled, Integer targetBuffer) {
        RoomRow room = rooms.lockRoom(roomId);
        if (room == null || !"OK".equals(room.state())) {
            throw new IllegalArgumentException("房间不存在或已关闭");
        }
        MemberRow actor = rooms.findMember(roomId, actorClientId);
        if (actor == null || !actor.matchesUser(authUserId)) {
            throw new SecurityException("您已不在当前房间内");
        }
        if (!room.isOwner(actorClientId, authUserId)) {
            throw new SecurityException("只有房主可以开启或关闭 AI DJ");
        }

        long now = System.currentTimeMillis();
        long nextGen = room.djGeneration() + 1;
        int nextBuffer = (targetBuffer != null && targetBuffer >= 1 && targetBuffer <= 5)
                ? targetBuffer : room.djTargetBuffer();
        String nextStatus = enabled ? "ACTIVE" : "OFF";
        String nextMsg = enabled ? "房主已开启 AI DJ，将在队尾自动续歌" : "房主已关闭 AI DJ，保留手动控制";

        db.sql("""
                UPDATE rooms SET dj_enabled = ?, dj_generation = ?, dj_status = ?,
                    dj_status_message = ?, dj_target_buffer = ? WHERE id = ?
                """).params(enabled, nextGen, nextStatus, nextMsg, nextBuffer, roomId).update();
        db.sql("""
                UPDATE dj_refill_tasks SET status = 'DISCARDED_STALE', reason = ?, updated_at = ?
                WHERE room_id = ? AND status = 'CLAIMED'
                """).params(enabled ? "DJ 重新开启，旧代次失效" : "房主已关闭 AI DJ", now, roomId).update();

        RoomRow refreshed = db.sql("SELECT * FROM rooms WHERE id = ?").param(roomId).query(RoomRow.class).single();
        var notice = rooms.appendNotice(roomId, "queue", nextMsg, now);
        Map<String, Object> roomInfo = new LinkedHashMap<>();
        roomInfo.put("roomId", roomId);
        roomInfo.put("djState", refreshed.djView());
        List<Map<String, Object>> events = List.of(
                rooms.roomInfoEvent(roomInfo),
                rooms.noticeEvent(notice));
        long seq = eventStore.appendEvents(roomId, refreshed.eventSeq(), events, null, false, now);
        return new DjToggleTx(toDjState(refreshed), seq);
    }

    public DjLeaseClaim claimDjRefillLease(
            String roomId, String instanceId, String profileSig, String grantSig, long leaseTtlMs) {
        return tx.inWriteTx(() -> claimDjRefillLeaseInTx(roomId, instanceId, profileSig, grantSig, leaseTtlMs));
    }

    private DjLeaseClaim claimDjRefillLeaseInTx(
            String roomId, String instanceId, String profileSig, String grantSig, long leaseTtlMs) {
        RoomRow room = rooms.lockRoom(roomId);
        if (room == null || !"OK".equals(room.state())) {
            return new DjLeaseClaim(false, "ROOM_INACTIVE", roomId, 0, 0, null, 0, 0, "", "", List.of());
        }
        if (!room.djEnabled()) {
            return new DjLeaseClaim(false, "DJ_DISABLED", roomId, room.djGeneration(), 0, null, room.queueVersion(), room.memberVersion(), "", "", List.of());
        }
        if (rooms.loadMembers(roomId).isEmpty()) {
            return new DjLeaseClaim(false, "NO_MEMBERS", roomId, room.djGeneration(), 0, null, room.queueVersion(), room.memberVersion(), "", "", List.of());
        }

        QueueState queue = rooms.loadQueueIfPresent(room);
        int remaining = remainingAfterCurrent(queue);
        if (remaining >= room.djTargetBuffer()) {
            return new DjLeaseClaim(false, "BUFFER_SUFFICIENT", roomId, room.djGeneration(), room.queueVersion(),
                    null, room.queueVersion(), room.memberVersion(), profileSig, grantSig, List.of());
        }

        long now = System.currentTimeMillis();
        long slot = room.queueVersion();
        long leaseUntil = now + Math.max(3_000L, leaseTtlMs);
        String taskId = "djtask_" + UUID.randomUUID();

        DjTaskRow existing = db.sql("""
                SELECT room_id, dj_generation, slot, task_id, instance_id, status, lease_expires_at,
                       base_queue_version, base_member_version, base_profile_sig, base_grant_sig,
                       candidate_recording_id, reason, created_at, updated_at
                FROM dj_refill_tasks WHERE room_id = ? AND dj_generation = ? AND slot = ?
                """).params(roomId, room.djGeneration(), slot).query(DjTaskRow.class).optional().orElse(null);

        if (existing != null) {
            if ("COMPLETED".equals(existing.status())) {
                return new DjLeaseClaim(false, "ALREADY_COMPLETED", roomId, room.djGeneration(), slot,
                        existing.taskId(), room.queueVersion(), room.memberVersion(), profileSig, grantSig, List.of());
            }
            if ("CLAIMED".equals(existing.status()) && existing.leaseExpiresAt() > now) {
                return new DjLeaseClaim(false, "ALREADY_CLAIMED", roomId, room.djGeneration(), slot,
                        existing.taskId(), room.queueVersion(), room.memberVersion(), profileSig, grantSig, List.of());
            }
            // Reclaim stale/discarded/paused/expired lease atomically under room lock
            db.sql("""
                    UPDATE dj_refill_tasks
                    SET task_id = ?, instance_id = ?, status = 'CLAIMED', lease_expires_at = ?,
                        base_queue_version = ?, base_member_version = ?, base_profile_sig = ?, base_grant_sig = ?,
                        candidate_recording_id = '', reason = '', updated_at = ?
                    WHERE room_id = ? AND dj_generation = ? AND slot = ?
                    """).params(taskId, instanceId, leaseUntil, room.queueVersion(), room.memberVersion(),
                    profileSig, grantSig, now, roomId, room.djGeneration(), slot).update();
        } else {
            db.sql("""
                    INSERT INTO dj_refill_tasks (
                        room_id, dj_generation, slot, task_id, instance_id, status, lease_expires_at,
                        base_queue_version, base_member_version, base_profile_sig, base_grant_sig,
                        candidate_recording_id, reason, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, 'CLAIMED', ?, ?, ?, ?, ?, '', '', ?, ?)
                    """).params(roomId, room.djGeneration(), slot, taskId, instanceId, leaseUntil,
                    room.queueVersion(), room.memberVersion(), profileSig, grantSig, now, now).update();
        }

        List<String> queueRecIds = new ArrayList<>();
        if (queue != null) {
            for (QueueItem item : queue.items()) {
                if (item.recordingId() != null && !item.recordingId().isBlank()) {
                    queueRecIds.add(item.recordingId());
                }
            }
        }
        return new DjLeaseClaim(true, null, roomId, room.djGeneration(), slot, taskId,
                room.queueVersion(), room.memberVersion(), profileSig, grantSig, queueRecIds);
    }

    public DjCommitResult commitDjTailAppend(
            String roomId, long expectedGeneration, long expectedSlot, String taskId,
            long expectedQueueVersion, long expectedMemberVersion,
            String expectedProfileSig, String expectedGrantSig,
            String currentProfileSig, String currentGrantSig,
            boolean stillCommonlyPlayable,
            WhitelistedAction tailAddAction, String reasonSummary) {
        DjCommitTx committed = tx.inWriteTx(() -> commitDjTailAppendInTx(
                roomId, expectedGeneration, expectedSlot, taskId,
                expectedQueueVersion, expectedMemberVersion,
                expectedProfileSig, expectedGrantSig,
                currentProfileSig, currentGrantSig,
                stillCommonlyPlayable, tailAddAction, reasonSummary));
        if (committed.latestSeq() > 0) {
            channel.afterExternalCommit(roomId, committed.latestSeq());
        }
        return committed.result();
    }

    private DjCommitTx commitDjTailAppendInTx(
            String roomId, long expectedGeneration, long expectedSlot, String taskId,
            long expectedQueueVersion, long expectedMemberVersion,
            String expectedProfileSig, String expectedGrantSig,
            String currentProfileSig, String currentGrantSig,
            boolean stillCommonlyPlayable,
            WhitelistedAction tailAddAction, String reasonSummary) {
        RoomRow room = rooms.lockRoom(roomId);
        long now = System.currentTimeMillis();
        if (room == null || !"OK".equals(room.state()) || !room.djEnabled()) {
            markDjTaskIfOwned(roomId, expectedGeneration, expectedSlot, taskId, "DISCARDED_STALE", "", "DJ 已关闭或房间不可用，丢弃迟到结果", now);
            return new DjCommitTx(new DjCommitResult(false, false, "DJ_DISABLED", "DJ 已关闭或房间已失效，迟到结果未入队",
                    room == null ? 0L : room.queueVersion(), null, null), 0L);
        }
        if (room.djGeneration() != expectedGeneration) {
            markDjTaskIfOwned(roomId, expectedGeneration, expectedSlot, taskId, "DISCARDED_STALE", "", "DJ 代次已变更（关闭/重开/房主转让）", now);
            return new DjCommitTx(new DjCommitResult(false, false, "GENERATION_MISMATCH", "DJ 代次已变更，旧任务结果已丢弃",
                    room.queueVersion(), null, null), 0L);
        }
        DjTaskRow task = db.sql("""
                SELECT room_id, dj_generation, slot, task_id, instance_id, status, lease_expires_at,
                       base_queue_version, base_member_version, base_profile_sig, base_grant_sig,
                       candidate_recording_id, reason, created_at, updated_at
                FROM dj_refill_tasks WHERE room_id = ? AND dj_generation = ? AND slot = ?
                """).params(roomId, expectedGeneration, expectedSlot).query(DjTaskRow.class).optional().orElse(null);
        if (task == null || !task.taskId().equals(taskId) || !"CLAIMED".equals(task.status()) || task.leaseExpiresAt() <= now) {
            return new DjCommitTx(new DjCommitResult(false, false, "LEASE_LOST", "任务租约已失效、过期或被接管，忽略旧写入",
                    room.queueVersion(), null, null), 0L);
        }
        if (room.queueVersion() != expectedQueueVersion) {
            markDjTaskIfOwned(roomId, expectedGeneration, expectedSlot, taskId, "DISCARDED_STALE", "", "生成期间发生人工插歌或队列变化，保留人工队列", System.currentTimeMillis());
            return new DjCommitTx(new DjCommitResult(false, false, "QUEUE_CHANGED", "生成期间队列已变化，保留人工点歌并丢弃旧候选",
                    room.queueVersion(), null, null), 0L);
        }

        QueueState base = rooms.loadQueueIfPresent(room);
        if (remainingAfterCurrent(base) >= room.djTargetBuffer()) {
            markDjTaskIfOwned(roomId, expectedGeneration, expectedSlot, taskId, "DISCARDED_STALE", "", "队列已补满，无须追加", System.currentTimeMillis());
            return new DjCommitTx(new DjCommitResult(false, false, "BUFFER_SUFFICIENT", "队列已满足缓冲要求，丢弃旧候选",
                    room.queueVersion(), null, null), 0L);
        }

        if (room.memberVersion() != expectedMemberVersion) {
            markDjTaskIfOwned(roomId, expectedGeneration, expectedSlot, taskId, "DISCARDED_STALE", "", "生成期间成员变化，需按最新成员重算", System.currentTimeMillis());
            return new DjCommitTx(new DjCommitResult(false, true, "MEMBERS_CHANGED", "成员已变化，作废旧候选并重新核对",
                    room.queueVersion(), null, null), 0L);
        }

        // Re-verify live profile/grant versions & playability under deterministic lock order (rooms -> user_context_versions ASC)
        RoomContextSignature liveSig = recommendations.lockAndComputeLiveRoomContextSignature(roomId);
        if (!expectedProfileSig.equals(currentProfileSig) || !expectedProfileSig.equals(liveSig.profileSignature())) {
            markDjTaskIfOwned(roomId, expectedGeneration, expectedSlot, taskId, "DISCARDED_STALE", "", "生成期间成员偏好变化，需重新选歌", System.currentTimeMillis());
            return new DjCommitTx(new DjCommitResult(false, true, "PREFERENCES_CHANGED", "成员偏好已变化，作废旧候选并重新核对",
                    room.queueVersion(), null, null), 0L);
        }
        String recId = tailAddAction.recordingId() == null ? "" : tailAddAction.recordingId();
        boolean livePlayable = stillCommonlyPlayable && !recId.isBlank()
                && recommendations.checkLiveCommonPlayability(roomId, recId);
        if (!expectedGrantSig.equals(currentGrantSig) || !expectedGrantSig.equals(liveSig.grantSignature()) || !livePlayable) {
            markDjTaskIfOwned(roomId, expectedGeneration, expectedSlot, taskId, "DISCARDED_STALE", "", "生成期间音源授权变化或不再共同可播，已作废", System.currentTimeMillis());
            return new DjCommitTx(new DjCommitResult(false, true, "GRANTS_CHANGED", "成员播放授权已变化，作废旧候选并重新核对",
                    room.queueVersion(), null, null), 0L);
        }

        long commitNow = System.currentTimeMillis();
        int claimedUpdated = markDjTaskIfOwned(roomId, expectedGeneration, expectedSlot, taskId, "COMPLETED", recId,
                reasonSummary == null ? "队尾续歌成功" : reasonSummary, commitNow);
        if (claimedUpdated != 1) {
            return new DjCommitTx(new DjCommitResult(false, false, "LEASE_LOST", "任务租约已失效或被接管，忽略旧写入",
                    room.queueVersion(), null, null), 0L);
        }

        // Strict tail-append ONLY: never remove, reorder, or alter currentIndex / currentItemId
        boolean wasEmptyQueue = base != null && base.items().isEmpty();
        if (base == null) {
            QueueItem current = RoomModels.contentToQueueItem(json.readTree(room.content()));
            base = RoomModels.normalizeQueue(List.of(current), 0, current.id(), "sequence");
        }
        List<QueueItem> mutable = new ArrayList<>(base.items());
        String itemId = "dj:" + expectedGeneration + ":" + expectedSlot + ":" + UUID.randomUUID().toString().substring(0, 8);
        String sourceType = (tailAddAction.sourceType() == null || tailAddAction.sourceType().isBlank())
                ? "self_hosted" : tailAddAction.sourceType();
        List<String> existingIds = mutable.stream().map(QueueItem::id).toList();
        QueueItem djItem = RoomModels.ensureDistinctItemIds(existingIds, List.of(new QueueItem(
                itemId, recId, sourceType,
                tailAddAction.title() == null ? "AI DJ 推荐" : tailAddAction.title(),
                tailAddAction.artist() == null ? "" : tailAddAction.artist(),
                "", "", recId, tailAddAction.audioUrl() == null ? "" : tailAddAction.audioUrl()))).getFirst();
        mutable.add(djItem);

        QueueState next = RoomModels.normalizeQueue(mutable, base.currentIndex(), base.currentItemId(), base.playMode());
        long newQueueVersion = room.queueVersion() + 1;
        rooms.replaceQueueItems(roomId, next.items());
        Map<String, Object> status = new HashMap<>();
        status.put("roomId", roomId);
        if (wasEmptyQueue && !next.items().isEmpty()) {
            QueueItem first = next.items().get(next.currentIndex());
            Map<String, Object> contentMap = RoomModels.itemToContent(first);
            long nextPlayEpoch = room.playEpoch() + 1;
            db.sql("""
                    UPDATE rooms SET content = ?, has_queue = TRUE, current_index = ?, current_item_id = ?,
                        play_mode = ?, play_status = 'PAUSED', content_stamp = 0, operate_stamp = ?,
                        play_epoch = ?, play_epoch_started_at = ?, queue_version = ?,
                        dj_status = 'ACTIVE', dj_status_message = 'AI DJ 正在运行'
                    WHERE id = ?
                    """).params(json.writeValueAsString(contentMap), next.currentIndex(), next.currentItemId(),
                    next.playMode(), commitNow, nextPlayEpoch, commitNow, newQueueVersion, roomId).update();
            status.put("content", contentMap);
            status.put("playStatus", "PAUSED");
            status.put("contentStamp", 0L);
            status.put("operateStamp", commitNow);
            status.put("playEpoch", nextPlayEpoch);
        } else {
            db.sql("""
                    UPDATE rooms SET has_queue = TRUE, current_index = ?, current_item_id = ?,
                        play_mode = ?, queue_version = ?, dj_status = 'ACTIVE', dj_status_message = 'AI DJ 正在运行'
                    WHERE id = ?
                    """).params(next.currentIndex(), next.currentItemId(), next.playMode(), newQueueVersion, roomId).update();
            status.put("content", json.readTree(room.content()));
            status.put("playStatus", room.playStatus());
            status.put("contentStamp", room.contentStamp());
            status.put("operateStamp", room.operateStamp());
            status.put("playEpoch", room.playEpoch());
        }
        status.put("speedRate", room.speedRate());
        status.put("operator", room.operator());
        status.put("queue", next.view());
        status.put("currentIndex", next.currentIndex());
        if (next.currentItemId() != null) status.put("currentItemId", next.currentItemId());
        status.put("playMode", next.playMode());

        String noticeText = "AI DJ 已在队尾补歌：《" + tailAddAction.title() + "》"
                + (reasonSummary != null && !reasonSummary.isBlank() ? "（" + reasonSummary + "）" : "");
        var notice = rooms.appendNotice(roomId, "queue", noticeText, commitNow);
        List<Map<String, Object>> events = List.of(
                Map.of("responseType", "NEW_STATUS", "roomStatus", status),
                rooms.noticeEvent(notice));
        long latestSeq = eventStore.appendEvents(roomId, room.eventSeq(), events, null, false, commitNow);

        return new DjCommitTx(new DjCommitResult(
                true, false, "0000", "AI DJ 已在队尾追加歌曲", newQueueVersion, djItem.id(), recId), latestSeq);
    }

    public void pauseDjForUnavailable(
            String roomId, long expectedGeneration, long expectedSlot, String taskId,
            String pauseStatus, String message) {
        long latestSeq = tx.inWriteTx(() -> pauseDjInTx(roomId, expectedGeneration, expectedSlot, taskId, pauseStatus, message));
        if (latestSeq > 0) {
            channel.afterExternalCommit(roomId, latestSeq);
        }
    }

    private long pauseDjInTx(
            String roomId, long expectedGeneration, long expectedSlot, String taskId,
            String pauseStatus, String message) {
        RoomRow room = rooms.lockRoom(roomId);
        long now = System.currentTimeMillis();
        if (room == null || !"OK".equals(room.state()) || !room.djEnabled() || room.djGeneration() != expectedGeneration) {
            return 0L;
        }
        int updated = markDjTaskIfOwned(roomId, expectedGeneration, expectedSlot, taskId, "PAUSED", "", message, now);
        if (updated != 1) {
            return 0L;
        }
        db.sql("UPDATE rooms SET dj_status = ?, dj_status_message = ? WHERE id = ?")
                .params(pauseStatus, message, roomId).update();
        RoomRow refreshed = db.sql("SELECT * FROM rooms WHERE id = ?").param(roomId).query(RoomRow.class).single();
        var notice = rooms.appendNotice(roomId, "queue", message, now);
        Map<String, Object> roomInfo = new LinkedHashMap<>();
        roomInfo.put("roomId", roomId);
        roomInfo.put("djState", refreshed.djView());
        return eventStore.appendEvents(roomId, refreshed.eventSeq(),
                List.of(rooms.roomInfoEvent(roomInfo), rooms.noticeEvent(notice)), null, false, now);
    }

    private int markDjTaskIfOwned(
            String roomId, long generation, long slot, String taskId,
            String status, String recId, String reason, long now) {
        return db.sql("""
                UPDATE dj_refill_tasks SET status = ?, candidate_recording_id = ?, reason = ?, updated_at = ?
                WHERE room_id = ? AND dj_generation = ? AND slot = ? AND task_id = ?
                  AND status = 'CLAIMED' AND lease_expires_at > ?
                """).params(status, recId, reason, now, roomId, generation, slot, taskId, now).update();
    }

    private int markDjTaskIfClaimed(
            String roomId, long generation, long slot, String taskId,
            String status, String recId, String reason, long now) {
        return db.sql("""
                UPDATE dj_refill_tasks SET status = ?, candidate_recording_id = ?, reason = ?, updated_at = ?
                WHERE room_id = ? AND dj_generation = ? AND slot = ? AND task_id = ? AND status = 'CLAIMED'
                """).params(status, recId, reason, now, roomId, generation, slot, taskId).update();
    }

    private int remainingAfterCurrent(QueueState queue) {
        if (queue == null || queue.items().isEmpty()) return 0;
        return Math.max(0, queue.items().size() - 1 - queue.currentIndex());
    }

    private DjRoomState toDjState(RoomRow room) {
        QueueState queue = rooms.loadQueueIfPresent(room);
        List<DjTaskView> tasks = db.sql("""
                SELECT task_id, dj_generation AS generation, slot, instance_id, status,
                       candidate_recording_id, reason, updated_at
                FROM dj_refill_tasks WHERE room_id = ? ORDER BY updated_at DESC LIMIT 8
                """).param(room.id()).query(DjTaskView.class).list();
        return new DjRoomState(
                room.id(), room.djEnabled(), room.djGeneration(), room.memberVersion(), room.queueVersion(),
                RecommendationService.canonicalRoundId(room.queueVersion()),
                remainingAfterCurrent(queue), room.djTargetBuffer(),
                room.djStatus(), room.djStatusMessage(), tasks);
    }
}

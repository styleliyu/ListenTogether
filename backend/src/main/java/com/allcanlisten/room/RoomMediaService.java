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
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

import com.allcanlisten.room.RoomModels.ChatMessage;
import com.allcanlisten.room.RoomModels.MemberRow;
import com.allcanlisten.room.RoomModels.QueueItem;
import com.allcanlisten.room.RoomModels.QueueState;
import com.allcanlisten.room.RoomModels.RoomRow;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Service
class RoomMediaService {
    private static final long MIN_SAME_OPERATOR_MS = 250;
    private static final long STALE_PAUSE_GUARD_MS = 2500;
    private static final long MIN_LEGACY_AUTO_ADVANCE_MS = 1500;
    private static final long CHAT_RATE_WINDOW_MS = 10_000;
    private static final int CHAT_RATE_LIMIT = 5;
    private static final int MAX_CHAT_LENGTH = 300;

    private record PauseGuard(String guestId, long untilMs) {}
    private record ReceiptRow(String requestFingerprint, String responseCode, String responseBody) {}

    record WsResult(boolean closeSession, Map<String, Object> replyToSender, List<Map<String, Object>> broadcasts, long latestSeq) {
        static WsResult noop() { return new WsResult(false, null, List.of(), 0L); }
        static WsResult close() { return new WsResult(true, null, List.of(), 0L); }
        static WsResult reply(Map<String, Object> msg) { return new WsResult(false, msg, List.of(), 0L); }
        static WsResult broadcast(List<Map<String, Object>> events, long seq) { return new WsResult(false, null, events, seq); }
    }

    private final JdbcClient db;
    private final JsonMapper json;
    private final RoomService rooms;
    private final RoomEventStore eventStore;
    private final Map<String, PauseGuard> pauseGuards = new ConcurrentHashMap<>();

    RoomMediaService(JdbcClient db, JsonMapper json, RoomService rooms, RoomEventStore eventStore) {
        this.db = db;
        this.json = json;
        this.rooms = rooms;
        this.eventStore = eventStore;
    }

    @Transactional
    public WsResult execute(RoomCommand cmd) {
        return execute(cmd, cmd == null ? null : cmd.memberGeneration(), null);
    }

    @Transactional
    public WsResult execute(RoomCommand cmd, Long expectedMemberGeneration, String authUserId) {
        RoomRow room = rooms.lockRoom(cmd.roomId());
        if (room == null || !"OK".equals(room.state())) return WsResult.close();

        MemberRow member = rooms.findMember(room.id(), cmd.clientId());
        if (member == null || !member.matchesUser(authUserId)) return WsResult.close();
        if (expectedMemberGeneration != null && expectedMemberGeneration > 0
                && member.memberGeneration() != expectedMemberGeneration) {
            return WsResult.close();
        }

        long now = System.currentTimeMillis();
        String reqId = cmd.requestId() == null ? "" : cmd.requestId().strip();
        String fingerprint = reqId.isEmpty() ? null : wsCommandFingerprint(cmd);
        if (!reqId.isEmpty()) {
            ReceiptRow existing = db.sql("""
                    SELECT request_fingerprint, response_code, response_body
                    FROM room_command_receipts
                    WHERE room_id = ? AND actor_id = ? AND request_id = ?
                    """).params(room.id(), cmd.clientId(), reqId).query(ReceiptRow.class).optional().orElse(null);
            if (existing != null) {
                if (!existing.requestFingerprint().equals(fingerprint)) {
                    return operationError(cmd, "E4009", "相同请求 ID 但参数不一致");
                }
                return replayWsReceipt(existing);
            }
        }

        WsResult raw = switch (cmd.operateType()) {
            case "SET_PLAYER" -> setPlayer(room, member, cmd, authUserId, now);
            case "SET_QUEUE_INDEX" -> setQueueIndex(room, member, cmd, authUserId, now);
            case "ADVANCE_QUEUE" -> advanceQueue(room, member, cmd, authUserId, now);
            case "SET_PLAY_MODE" -> setPlayMode(room, member, cmd, authUserId, now);
            case "APPEND_QUEUE" -> appendQueue(room, member, cmd, authUserId, now);
            case "QUEUE_REMOVE_ITEM" -> queueRemoveItem(room, member, cmd, authUserId, now);
            case "QUEUE_SKIP_CURRENT" -> queueSkipCurrent(room, member, cmd, authUserId, now);
            case "QUEUE_PLAY_NEXT" -> queuePlayNext(room, member, cmd, authUserId, now);
            case "CHAT_SEND" -> chatSend(room, member, cmd, now);
            case "IMPORT_PLAYLIST" -> importPlaylist(room, cmd, authUserId);
            default -> WsResult.noop();
        };
        WsResult finalResult = raw;
        if (!raw.broadcasts().isEmpty()) {
            long seq = eventStore.appendEvents(room.id(), room.eventSeq(), raw.broadcasts(), null, false, now);
            finalResult = WsResult.broadcast(raw.broadcasts(), seq);
        }
        if (!reqId.isEmpty() && !finalResult.closeSession()) {
            Map<String, Object> receiptPayload = new LinkedHashMap<>();
            if (finalResult.replyToSender() != null) {
                receiptPayload.put("replyToSender", finalResult.replyToSender());
            }
            String respCode = (finalResult.replyToSender() != null
                    && "OPERATION_ERROR".equals(finalResult.replyToSender().get("responseType"))) ? "E4003" : "0000";
            db.sql("""
                    INSERT INTO room_command_receipts (
                        room_id, actor_id, request_id, request_fingerprint, response_code, response_body, created_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?)
                    """).params(room.id(), cmd.clientId(), reqId, fingerprint, respCode,
                    json.writeValueAsString(receiptPayload), now).update();
        }
        return finalResult;
    }

    private WsResult setPlayer(RoomRow room, MemberRow member, RoomCommand cmd, String authUserId, long now) {
        if (!room.canControlPlayback(cmd.clientId(), authUserId)) return permissionDenied(cmd);
        if (cmd.playEpoch() != null && cmd.playEpoch() != room.playEpoch()) return WsResult.noop();
        if (cmd.itemId() != null && !cmd.itemId().isBlank()
                && room.currentItemId() != null && !cmd.itemId().equals(room.currentItemId())) {
            return WsResult.noop();
        }
        String guestId = member.guestId();
        if (shouldIgnoreStalePause(room.id(), guestId, cmd.playStatus(), now)) return WsResult.noop();
        long opStamp = cmd.stamp();
        if (guestId.equals(room.operator()) && opStamp - room.operateStamp() < MIN_SAME_OPERATOR_MS) {
            return WsResult.noop();
        }
        long contentStamp = Math.round(cmd.contentStamp());
        boolean controlPerm = room.memberCanControlPlayback();
        boolean updatePerm = room.isOwner(cmd.clientId(), authUserId)
                && ("Y".equals(cmd.everyoneCanOperatePlayer()) || "N".equals(cmd.everyoneCanOperatePlayer()));
        if (updatePerm) {
            controlPerm = !"N".equals(cmd.everyoneCanOperatePlayer());
        }
        db.sql("""
                UPDATE rooms SET play_status = ?, speed_rate = ?, content_stamp = ?, operate_stamp = ?,
                    operator = ?, member_can_control_playback = ? WHERE id = ?
                """).params(cmd.playStatus(), cmd.speedRate(), contentStamp, opStamp, guestId, controlPerm, room.id()).update();

        Map<String, Object> status = new HashMap<>();
        status.put("roomId", room.id());
        status.put("playStatus", cmd.playStatus());
        status.put("speedRate", cmd.speedRate());
        status.put("contentStamp", contentStamp);
        status.put("operateStamp", opStamp);
        status.put("playEpoch", room.playEpoch());
        status.put("operator", guestId);
        if (room.currentItemId() != null) status.put("currentItemId", room.currentItemId());
        if (updatePerm) {
            RoomRow updated = room.withPermissions(controlPerm, room.memberCanManageQueue(), room.memberCanImportPlaylist());
            status.put("everyoneCanOperatePlayer", updated.everyoneCanOperatePlayer());
            status.put("permissions", updated.permissions());
        }
        return WsResult.broadcast(List.of(statusEvent(status)), 0L);
    }

    private WsResult setQueueIndex(RoomRow room, MemberRow member, RoomCommand cmd, String authUserId, long now) {
        if (!room.canControlPlayback(cmd.clientId(), authUserId)) return permissionDenied(cmd);
        QueueState queue = rooms.loadQueueIfPresent(room);
        if (queue == null) return WsResult.noop();
        return switchQueueIndex(room, queue, cmd.index(), cmd.stamp(), member.guestId(), "PLAYING", null, now);
    }

    private WsResult advanceQueue(RoomRow room, MemberRow member, RoomCommand cmd, String authUserId, long now) {
        if (!room.canControlPlayback(cmd.clientId(), authUserId)) return permissionDenied(cmd);
        QueueState queue = rooms.loadQueueIfPresent(room);
        if (queue == null || queue.items().isEmpty()) return WsResult.noop();
        boolean isAuto = "auto".equals(cmd.direction());
        if (isAuto && !"PLAYING".equals(room.playStatus())) return WsResult.noop();
        if (cmd.fromIndex() != queue.currentIndex()) return WsResult.noop();
        if (cmd.fromItemId() != null && !cmd.fromItemId().isBlank()
                && !cmd.fromItemId().equals(queue.currentItemId())) {
            return WsResult.noop();
        }
        if (cmd.playEpoch() != null) {
            if (cmd.playEpoch() != room.playEpoch()) return WsResult.noop();
        } else if (isAuto && !isLegacyAutoAdvanceAllowed(room, queue, cmd, now)) {
            return WsResult.noop();
        }

        int nextIndex = nextQueueIndex(queue, cmd.direction());
        if (nextIndex < 0) {
            return pauseQueueAtEnd(room, queue, cmd.stamp(), member.guestId(), "队列播放结束", now);
        }
        return switchQueueIndex(room, queue, nextIndex, cmd.stamp(), member.guestId(), "PLAYING", null, now);
    }

    private boolean isLegacyAutoAdvanceAllowed(RoomRow room, QueueState queue, RoomCommand cmd, long now) {
        if (queue.items().isEmpty() || queue.currentIndex() < 0 || queue.currentIndex() >= queue.items().size()) {
            return false;
        }
        if (!"PLAYING".equals(room.playStatus())) return false;
        double rate = parseSpeedRate(room.speedRate());
        long anchor = Math.max(room.operateStamp(), room.playEpochStartedAt());
        long elapsedMs = room.contentStamp() + Math.round(Math.max(0L, now - anchor) * rate);
        QueueItem current = queue.items().get(queue.currentIndex());
        String recId = current.recordingId();
        if (recId != null && !recId.isBlank()) {
            Integer durationMs = db.sql("SELECT duration_ms FROM recordings WHERE id = ?")
                    .param(recId).query(Integer.class).optional().orElse(null);
            if (durationMs != null && durationMs > 0) {
                return elapsedMs >= Math.max(1000L, durationMs - 2000L);
            }
        }
        if (cmd.stamp() <= room.operateStamp()) return false;
        return elapsedMs >= MIN_LEGACY_AUTO_ADVANCE_MS;
    }

    private static double parseSpeedRate(String speedRate) {
        try {
            double v = Double.parseDouble(speedRate);
            return Double.isFinite(v) && v > 0 ? v : 1.0;
        } catch (RuntimeException e) {
            return 1.0;
        }
    }

    private WsResult setPlayMode(RoomRow room, MemberRow member, RoomCommand cmd, String authUserId, long now) {
        if (!room.canControlPlayback(cmd.clientId(), authUserId)) return permissionDenied(cmd);
        QueueState base = rooms.loadQueueIfPresent(room);
        if (base == null) return WsResult.noop();
        QueueState next = RoomModels.normalizeQueue(base.items(), base.currentIndex(), base.currentItemId(), cmd.playMode());
        db.sql("UPDATE rooms SET play_mode = ?, operator = ?, queue_version = queue_version + 1 WHERE id = ?")
                .params(next.playMode(), member.guestId(), room.id()).update();
        var notice = rooms.appendNotice(room.id(), "playback", "播放方式切换为" + playModeLabel(next.playMode()), now);
        return WsResult.broadcast(List.of(
                statusEvent(queueRoomStatus(room, next, member.guestId())),
                rooms.noticeEvent(notice)), 0L);
    }

    private WsResult appendQueue(RoomRow room, MemberRow member, RoomCommand cmd, String authUserId, long now) {
        if (!room.canManageQueue(cmd.clientId(), authUserId) && !room.canImportPlaylist(cmd.clientId(), authUserId)) {
            return permissionDenied(cmd);
        }
        List<QueueItem> incoming = RoomModels.sanitizeQueueItems(cmd.items(), now);
        if (incoming.isEmpty()) return WsResult.noop();

        QueueState base = rooms.loadQueueIfPresent(room);
        boolean wasEmptyQueue = base != null && base.items().isEmpty();
        if (base == null) {
            QueueItem current = RoomModels.contentToQueueItem(json.readTree(room.content()));
            base = RoomModels.normalizeQueue(List.of(current), 0, current.id(), "sequence");
        }
        List<String> existingIds = base.items().stream().map(QueueItem::id).toList();
        List<QueueItem> distinctIncoming = RoomModels.ensureDistinctItemIds(existingIds, incoming);
        List<QueueItem> combined = new ArrayList<>(base.items());
        combined.addAll(distinctIncoming);
        QueueState next = RoomModels.normalizeQueue(combined, base.currentIndex(), base.currentItemId(), base.playMode());
        Map<String, Object> status;
        if (wasEmptyQueue && !next.items().isEmpty()) {
            QueueItem first = next.items().get(next.currentIndex());
            Map<String, Object> contentMap = RoomModels.itemToContent(first);
            long nextPlayEpoch = room.playEpoch() + 1;
            rooms.replaceQueueItems(room.id(), next.items());
            db.sql("""
                    UPDATE rooms SET content = ?, has_queue = TRUE, current_index = ?, current_item_id = ?,
                        play_mode = ?, play_status = 'PAUSED', content_stamp = 0, operate_stamp = ?,
                        play_epoch = ?, play_epoch_started_at = ?, operator = ?, queue_version = queue_version + 1
                    WHERE id = ?
                    """).params(json.writeValueAsString(contentMap), next.currentIndex(), next.currentItemId(),
                    next.playMode(), cmd.stamp(), nextPlayEpoch, now, member.guestId(), room.id()).update();
            status = new HashMap<>();
            status.put("roomId", room.id());
            status.put("content", contentMap);
            status.put("playStatus", "PAUSED");
            status.put("speedRate", room.speedRate());
            status.put("contentStamp", 0L);
            status.put("operateStamp", cmd.stamp());
            status.put("playEpoch", nextPlayEpoch);
            status.put("operator", member.guestId());
            status.put("queue", next.view());
            status.put("currentIndex", next.currentIndex());
            if (next.currentItemId() != null) status.put("currentItemId", next.currentItemId());
            status.put("playMode", next.playMode());
        } else {
            persistQueue(room.id(), next, member.guestId());
            status = queueRoomStatus(room, next, member.guestId());
        }
        var notice = rooms.appendNotice(room.id(), "queue", "添加了 " + distinctIncoming.size() + " 首歌曲到队列", now);
        return WsResult.broadcast(List.of(
                statusEvent(status),
                rooms.noticeEvent(notice)), 0L);
    }

    private WsResult queuePlayNext(RoomRow room, MemberRow member, RoomCommand cmd, String authUserId, long now) {
        if (!room.canManageQueue(cmd.clientId(), authUserId)) return permissionDenied(cmd);
        QueueState base = rooms.loadQueueIfPresent(room);
        if (base == null) return WsResult.noop();
        int targetIdx = indexOfItem(base.items(), cmd.itemId());
        if (targetIdx < 0) return WsResult.noop();
        QueueItem moving = base.items().get(targetIdx);

        QueueState next = base;
        if (base.items().size() >= 2 && !cmd.itemId().equals(base.currentItemId())) {
            List<QueueItem> without = new ArrayList<>(base.items().size());
            for (QueueItem item : base.items()) {
                if (!item.id().equals(cmd.itemId())) without.add(item);
            }
            int curIdx = indexOfItem(without, base.currentItemId());
            if (curIdx >= 0) {
                without.add(curIdx + 1, moving);
                next = RoomModels.normalizeQueue(without, curIdx, base.currentItemId(), base.playMode());
            }
        }
        persistQueue(room.id(), next, member.guestId());
        var notice = rooms.appendNotice(room.id(), "queue", "设为下一首：" + moving.title(), now);
        return WsResult.broadcast(List.of(
                statusEvent(queueRoomStatus(room, next, member.guestId())),
                rooms.noticeEvent(notice)), 0L);
    }

    private WsResult queueRemoveItem(RoomRow room, MemberRow member, RoomCommand cmd, String authUserId, long now) {
        if (!room.canManageQueue(cmd.clientId(), authUserId)) return permissionDenied(cmd);
        QueueState base = rooms.loadQueueIfPresent(room);
        if (base == null) return WsResult.noop();
        int removedIdx = indexOfItem(base.items(), cmd.itemId());
        if (removedIdx < 0) return WsResult.noop();

        QueueItem removed = base.items().get(removedIdx);
        boolean removedCurrent = removed.id().equals(base.currentItemId()) || removedIdx == base.currentIndex();
        List<QueueItem> remaining = new ArrayList<>(base.items().size() - 1);
        for (int i = 0; i < base.items().size(); i++) {
            if (i != removedIdx) remaining.add(base.items().get(i));
        }

        if (remaining.isEmpty()) {
            QueueState empty = new QueueState(List.of(), 0, null, base.playMode());
            long nextPlayEpoch = room.playEpoch() + 1;
            Map<String, Object> emptyContent = RoomModels.emptyQueueContent();
            rooms.replaceQueueItems(room.id(), List.of());
            db.sql("""
                    UPDATE rooms SET content = ?, has_queue = TRUE, current_index = 0, current_item_id = NULL,
                        play_mode = ?, play_status = 'PAUSED', content_stamp = 0, operate_stamp = ?,
                        play_epoch = ?, play_epoch_started_at = ?,
                        operator = ?, queue_version = queue_version + 1 WHERE id = ?
                    """).params(json.writeValueAsString(emptyContent), empty.playMode(), cmd.stamp(),
                    nextPlayEpoch, now, member.guestId(), room.id()).update();
            Map<String, Object> status = new HashMap<>();
            status.put("roomId", room.id());
            status.put("content", emptyContent);
            status.put("playStatus", "PAUSED");
            status.put("speedRate", room.speedRate());
            status.put("contentStamp", 0L);
            status.put("operateStamp", cmd.stamp());
            status.put("playEpoch", nextPlayEpoch);
            status.put("operator", member.guestId());
            status.put("queue", empty.view());
            status.put("currentIndex", 0);
            status.put("playMode", empty.playMode());
            var notice = rooms.appendNotice(room.id(), "queue", "删除歌曲：" + removed.title(), now);
            return WsResult.broadcast(List.of(statusEvent(status), rooms.noticeEvent(notice)), 0L);
        }

        if (removedCurrent) {
            int nextIdx = Math.min(removedIdx, remaining.size() - 1);
            QueueState next = RoomModels.normalizeQueue(remaining, nextIdx, remaining.get(nextIdx).id(), base.playMode());
            WsResult switched = switchQueueIndex(room, next, next.currentIndex(), cmd.stamp(), member.guestId(),
                    room.playStatus(), null, now);
            List<Map<String, Object>> events = new ArrayList<>(switched.broadcasts());
            var notice = rooms.appendNotice(room.id(), "queue", "删除当前歌曲：" + removed.title(), now);
            events.add(rooms.noticeEvent(notice));
            return WsResult.broadcast(events, 0L);
        }

        QueueState next = RoomModels.normalizeQueue(remaining, base.currentIndex(), base.currentItemId(), base.playMode());
        persistQueue(room.id(), next, member.guestId());
        var notice = rooms.appendNotice(room.id(), "queue", "删除歌曲：" + removed.title(), now);
        return WsResult.broadcast(List.of(
                statusEvent(queueRoomStatus(room, next, member.guestId())),
                rooms.noticeEvent(notice)), 0L);
    }

    private WsResult queueSkipCurrent(RoomRow room, MemberRow member, RoomCommand cmd, String authUserId, long now) {
        if (!room.canManageQueue(cmd.clientId(), authUserId)) return permissionDenied(cmd);
        QueueState queue = rooms.loadQueueIfPresent(room);
        if (queue == null) return WsResult.noop();
        String skippedTitle = queue.items().isEmpty() ? "未知歌曲" : queue.items().get(queue.currentIndex()).title();
        int nextIndex = skipQueueIndex(queue);
        if (nextIndex < 0) {
            return pauseQueueAtEnd(room, queue, cmd.stamp(), member.guestId(), "已跳过当前歌曲，队列暂无可播放歌曲", now);
        }
        return switchQueueIndex(room, queue, nextIndex, cmd.stamp(), member.guestId(), room.playStatus(),
                "已跳过当前歌曲：" + skippedTitle, now);
    }

    private WsResult chatSend(RoomRow room, MemberRow member, RoomCommand cmd, long now) {
        String text = cmd.content().asString("").strip();
        if (text.isEmpty()) return operationError(cmd, "消息不能为空");
        if (text.length() > MAX_CHAT_LENGTH) return operationError(cmd, "消息不能超过 " + MAX_CHAT_LENGTH + " 个字符");

        int recentCount = db.sql("""
                SELECT COUNT(*) FROM room_chat_messages
                WHERE room_id = ? AND sender_id = ? AND created_at > ?
                """).params(room.id(), member.guestId(), now - CHAT_RATE_WINDOW_MS).query(Integer.class).single();
        if (recentCount >= CHAT_RATE_LIMIT) {
            return operationError(cmd, "发送太快了，请稍后再发");
        }

        String id = UUID.randomUUID().toString();
        db.sql("""
                INSERT INTO room_chat_messages (room_id, id, sender_id, sender_name, content, created_at)
                VALUES (?, ?, ?, ?, ?, ?)
                """).params(room.id(), id, member.guestId(), member.nickname(), text, now).update();
        ChatMessage message = new ChatMessage(id, room.id(), member.guestId(), member.nickname(), text, now);
        return WsResult.broadcast(List.of(Map.of("responseType", "CHAT_MESSAGE", "chatMessage", message)), 0L);
    }

    private WsResult importPlaylist(RoomRow room, RoomCommand cmd, String authUserId) {
        if (!room.canImportPlaylist(cmd.clientId(), authUserId)) return permissionDenied(cmd);
        Map<String, Object> progress = Map.of(
                "status", "failed", "roomId", room.id(), "link", cmd.link(),
                "total", 0, "parsedCount", 0, "successCount", 0, "failedCount", 0, "addedCount", 0,
                "message", "当前版本暂未启用外部歌单导入");
        return WsResult.reply(Map.of("responseType", "PLAYLIST_IMPORT_PROGRESS", "playlistImportProgress", progress));
    }

    private WsResult switchQueueIndex(
            RoomRow room, QueueState base, int index, long stamp, String guestId,
            String nextPlayStatus, String noticeContent, long now) {
        if (index < 0 || index >= base.items().size()) return WsResult.noop();
        QueueItem target = base.items().get(index);
        if (target.audioUrl().isBlank() && (target.recordingId() == null || target.recordingId().isBlank())) {
            return WsResult.noop();
        }

        QueueState next = new QueueState(base.items(), index, target.id(), base.playMode());
        long nextPlayEpoch = room.playEpoch() + 1;
        Map<String, Object> contentMap = RoomModels.itemToContent(target);
        String contentJson = json.writeValueAsString(contentMap);
        rooms.replaceQueueItems(room.id(), next.items());
        db.sql("""
                UPDATE rooms SET content = ?, has_queue = TRUE, current_index = ?, current_item_id = ?,
                    play_mode = ?, play_status = ?, content_stamp = 0, operate_stamp = ?, operator = ?,
                    play_epoch = ?, play_epoch_started_at = ?,
                    queue_version = queue_version + 1 WHERE id = ?
                """).params(contentJson, next.currentIndex(), next.currentItemId(), next.playMode(),
                nextPlayStatus, stamp, guestId, nextPlayEpoch, now, room.id()).update();
        pauseGuards.put(room.id(), new PauseGuard(guestId, now + STALE_PAUSE_GUARD_MS));

        Map<String, Object> status = new HashMap<>();
        status.put("roomId", room.id());
        status.put("content", contentMap);
        status.put("playStatus", nextPlayStatus);
        status.put("speedRate", room.speedRate());
        status.put("contentStamp", 0L);
        status.put("operateStamp", stamp);
        status.put("playEpoch", nextPlayEpoch);
        status.put("operator", guestId);
        status.put("queue", next.view());
        status.put("currentIndex", next.currentIndex());
        status.put("currentItemId", next.currentItemId());
        status.put("playMode", next.playMode());

        String text = noticeContent != null ? noticeContent : "切换歌曲：" + target.title();
        var notice = rooms.appendNotice(room.id(), "playback", text, now);
        return WsResult.broadcast(List.of(statusEvent(status), rooms.noticeEvent(notice)), 0L);
    }

    private WsResult pauseQueueAtEnd(RoomRow room, QueueState queue, long stamp, String guestId, String noticeText, long now) {
        long nextPlayEpoch = room.playEpoch() + 1;
        db.sql("""
                UPDATE rooms SET play_status = 'PAUSED', content_stamp = 0, operate_stamp = ?,
                    play_epoch = ?, play_epoch_started_at = ?, operator = ? WHERE id = ?
                """).params(stamp, nextPlayEpoch, now, guestId, room.id()).update();
        Map<String, Object> status = new HashMap<>();
        status.put("roomId", room.id());
        status.put("playStatus", "PAUSED");
        status.put("speedRate", room.speedRate());
        status.put("contentStamp", 0L);
        status.put("operateStamp", stamp);
        status.put("playEpoch", nextPlayEpoch);
        status.put("operator", guestId);
        status.put("queue", queue.view());
        status.put("currentIndex", queue.currentIndex());
        if (queue.currentItemId() != null) status.put("currentItemId", queue.currentItemId());
        status.put("playMode", queue.playMode());
        var notice = rooms.appendNotice(room.id(), "playback", noticeText, now);
        return WsResult.broadcast(List.of(statusEvent(status), rooms.noticeEvent(notice)), 0L);
    }

    private void persistQueue(String roomId, QueueState queue, String guestId) {
        rooms.replaceQueueItems(roomId, queue.items());
        db.sql("""
                UPDATE rooms SET has_queue = TRUE, current_index = ?, current_item_id = ?,
                    play_mode = ?, operator = ?, queue_version = queue_version + 1 WHERE id = ?
                """).params(queue.currentIndex(), queue.currentItemId(), queue.playMode(), guestId, roomId).update();
    }

    private Map<String, Object> queueRoomStatus(RoomRow room, QueueState queue, String guestId) {
        Map<String, Object> status = new HashMap<>();
        status.put("roomId", room.id());
        status.put("content", json.readTree(room.content()));
        status.put("playStatus", room.playStatus());
        status.put("speedRate", room.speedRate());
        status.put("contentStamp", room.contentStamp());
        status.put("operateStamp", room.operateStamp());
        status.put("playEpoch", room.playEpoch());
        status.put("operator", guestId);
        status.put("queue", queue.view());
        status.put("currentIndex", queue.currentIndex());
        if (queue.currentItemId() != null) status.put("currentItemId", queue.currentItemId());
        status.put("playMode", queue.playMode());
        return status;
    }

    private Map<String, Object> statusEvent(Map<String, Object> status) {
        return Map.of("responseType", "NEW_STATUS", "roomStatus", status);
    }

    private WsResult permissionDenied(RoomCommand cmd) {
        String msg = switch (cmd.operateType()) {
            case "IMPORT_PLAYLIST" -> "房主已关闭普通成员导入歌单权限";
            case "QUEUE_REMOVE_ITEM", "QUEUE_SKIP_CURRENT", "QUEUE_PLAY_NEXT" -> "房主已关闭普通成员管理队列权限";
            case "APPEND_QUEUE" -> "房主已关闭普通成员添加歌曲或导入歌单权限";
            default -> "房主已关闭普通成员播放控制权限";
        };
        return operationError(cmd, msg);
    }

    private WsResult operationError(RoomCommand cmd, String message) {
        return operationError(cmd, null, message);
    }

    private WsResult operationError(RoomCommand cmd, String code, String message) {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("roomId", cmd.roomId());
        err.put("operateType", cmd.operateType());
        if (code != null) err.put("code", code);
        err.put("message", message);
        return WsResult.reply(Map.of("responseType", "OPERATION_ERROR", "operationError", err));
    }

    private String wsCommandFingerprint(RoomCommand cmd) {
        String itemsCanonical = "";
        if (cmd.items() != null && cmd.items().isArray()) {
            List<QueueItem> normalized = RoomModels.sanitizeQueueItems(cmd.items(), 0L);
            itemsCanonical = json.writeValueAsString(normalized);
        }
        String canonical = String.join("|",
                "WS",
                String.valueOf(cmd.operateType()),
                String.valueOf(cmd.playStatus()),
                String.valueOf(cmd.speedRate()),
                String.valueOf(cmd.contentStamp()),
                String.valueOf(cmd.everyoneCanOperatePlayer()),
                String.valueOf(cmd.index()),
                String.valueOf(cmd.direction()),
                String.valueOf(cmd.fromIndex()),
                String.valueOf(cmd.playMode()),
                String.valueOf(cmd.playEpoch()),
                cmd.fromItemId() == null ? "" : cmd.fromItemId().strip(),
                cmd.itemId() == null ? "" : cmd.itemId().strip(),
                cmd.link() == null ? "" : cmd.link().strip(),
                cmd.content() == null ? "" : cmd.content().asString("").strip(),
                itemsCanonical);
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @SuppressWarnings("unchecked")
    private WsResult replayWsReceipt(ReceiptRow row) {
        Map<String, Object> parsed = json.readValue(row.responseBody(), Map.class);
        if (parsed.get("replyToSender") instanceof Map<?, ?> m) {
            return WsResult.reply((Map<String, Object>) m);
        }
        return WsResult.noop();
    }

    private boolean shouldIgnoreStalePause(String roomId, String guestId, String playStatus, long now) {
        if (!"PAUSED".equals(playStatus)) return false;
        PauseGuard guard = pauseGuards.get(roomId);
        if (guard == null) return false;
        if (now > guard.untilMs()) {
            pauseGuards.remove(roomId, guard);
            return false;
        }
        return guard.guestId().equals(guestId);
    }

    private static int nextQueueIndex(QueueState queue, String direction) {
        int size = queue.items().size();
        if (size < 1) return -1;
        int current = queue.currentIndex();
        if ("single".equals(queue.playMode()) && "auto".equals(direction)) return current;
        if ("shuffle".equals(queue.playMode()) && !"prev".equals(direction)) {
            return randomOtherIndex(current, size);
        }
        if ("prev".equals(direction)) return Math.max(0, current - 1);
        int next = current + 1;
        if (next >= size) return "auto".equals(direction) ? -1 : current;
        return next;
    }

    private static int skipQueueIndex(QueueState queue) {
        int size = queue.items().size();
        if (size <= 1) return -1;
        if ("shuffle".equals(queue.playMode())) return randomOtherIndex(queue.currentIndex(), size);
        int next = queue.currentIndex() + 1;
        return next < size ? next : -1;
    }

    private static int randomOtherIndex(int current, int size) {
        if (size == 1) return current;
        int next = current;
        for (int i = 0; i < 8 && next == current; i++) {
            next = ThreadLocalRandom.current().nextInt(size);
        }
        return next == current ? (current + 1) % size : next;
    }

    private static int indexOfItem(List<QueueItem> items, String itemId) {
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i).id().equals(itemId)) return i;
        }
        return -1;
    }

    private static String playModeLabel(String mode) {
        return switch (mode) {
            case "shuffle" -> "随机";
            case "single" -> "单曲循环";
            default -> "顺序";
        };
    }
}

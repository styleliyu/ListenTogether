package com.allcanlisten.room;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.allcanlisten.catalog.SessionService.AuthenticatedUser;
import com.allcanlisten.room.RoomModels.ChatMessage;
import com.allcanlisten.room.RoomModels.MemberRow;
import com.allcanlisten.room.RoomModels.QueueItem;
import com.allcanlisten.room.RoomModels.QueueState;
import com.allcanlisten.room.RoomModels.RoomRow;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Service
class RoomService {
    private static final int CAPACITY = 15;

    private final JdbcClient db;
    private final JsonMapper json;
    private final RoomEventStore eventStore;
    private final RoomMemberLifecycle memberLifecycle;

    RoomService(JdbcClient db, JsonMapper json, RoomEventStore eventStore) {
        this(db, json, eventStore, new RoomMemberLifecycle(db, RoomStabilityConfig.DEFAULT_MEMBER_OFFLINE_TIMEOUT_MS, Clock.systemUTC()));
    }

    @Autowired
    RoomService(JdbcClient db, JsonMapper json, RoomEventStore eventStore, RoomMemberLifecycle memberLifecycle) {
        this.db = db;
        this.json = json;
        this.eventStore = eventStore;
        this.memberLifecycle = memberLifecycle;
    }

    record Notice(String id, String roomId, String type, String content, long createdAt) {}
    record Snapshot(Map<String, Object> status, List<ChatMessage> chatMessages, List<Notice> notices,
                    long eventSeq, long memberGeneration, String memberUserId) {}
    record ReceiptRow(String requestFingerprint, String responseCode, String responseBody) {}

    record Result(String code, Map<String, Object> data, String showMsg, long latestSeq) {
        static Result error(String code) {
            return new Result(code, null, null, 0L);
        }

        static Result error(String code, String showMsg) {
            return new Result(code, null, showMsg, 0L);
        }
    }

    @Transactional
    public Result execute(RoomCommand cmd) {
        return execute(cmd, null);
    }

    @Transactional
    public Result execute(RoomCommand rawCmd, AuthenticatedUser authUser) {
        RoomCommand cmd = (rawCmd != null && authUser != null)
                ? rawCmd.withClientId(resolvePrincipalClientId(authUser))
                : rawCmd;
        if (cmd == null || !cmd.validHttp()) return Result.error("E4000");
        String authUserId = authUser == null ? null : authUser.userId();
        if ("CREATE".equals(cmd.operateType())) return create(cmd, authUserId, memberLifecycle.nowMs());

        RoomRow room = lockRoom(cmd.roomId());
        if (room == null) return Result.error("E4004");
        long now = memberLifecycle.nowMs();

        String reqId = cmd.requestId() == null ? "" : cmd.requestId().strip();
        String fingerprint = reqId.isEmpty() ? null : commandFingerprint(cmd);
        if (!reqId.isEmpty()) {
            ReceiptRow existing = db.sql("""
                    SELECT request_fingerprint, response_code, response_body
                    FROM room_command_receipts
                    WHERE room_id = ? AND actor_id = ? AND request_id = ?
                    """).params(room.id(), cmd.clientId(), reqId).query(ReceiptRow.class).optional().orElse(null);
            if (existing != null) {
                if (!existing.requestFingerprint().equals(fingerprint)) {
                    return Result.error("E4009", "相同请求 ID 但参数不一致");
                }
                return deserializeReceipt(existing);
            }
        }

        Result result;
        if ("DELETE_ROOM".equals(cmd.operateType())) {
            result = deleteRoom(room, cmd, authUserId, now);
        } else {
            Result stateErr = stateError(room);
            if (stateErr != null) {
                result = stateErr;
            } else {
                result = switch (cmd.operateType()) {
                    case "SET_ROOM_NAME" -> setRoomName(room, cmd, authUserId, now);
                    case "SET_ROOM_PERMISSIONS" -> setRoomPermissions(room, cmd, authUserId, now);
                    case "TRANSFER_OWNER" -> transferOwner(room, cmd, authUserId, now);
                    case "LEAVE" -> leave(room, cmd, authUserId, now);
                    default -> touchMember(room, cmd, authUserId, now);
                };
            }
        }

        if (!reqId.isEmpty()) {
            Map<String, Object> payload = new LinkedHashMap<>();
            if (result.data() != null) payload.put("data", result.data());
            if (result.showMsg() != null) payload.put("showMsg", result.showMsg());
            db.sql("""
                    INSERT INTO room_command_receipts (
                        room_id, actor_id, request_id, request_fingerprint, response_code, response_body, created_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?)
                    """).params(room.id(), cmd.clientId(), reqId, fingerprint, result.code(),
                    json.writeValueAsString(payload), now).update();
        }
        return result;
    }

    RoomRow lockRoom(String roomId) {
        return db.sql("SELECT * FROM rooms WHERE id = ? FOR UPDATE")
                .param(roomId).query(RoomRow.class).optional().orElse(null);
    }

    private Result stateError(RoomRow room) {
        if ("EXPIRED".equals(room.state())) return Result.error("E4006");
        if ("DELETED".equals(room.state())) return Result.error("E4004");
        return null;
    }

    static String resolvePrincipalClientId(AuthenticatedUser authUser) {
        if (authUser.legacyLocalId() != null && !authUser.legacyLocalId().isBlank()) {
            return authUser.legacyLocalId();
        }
        return authUser.userId();
    }

    private Result create(RoomCommand cmd, String authUserId, long now) {
        JsonNode rawQueue = cmd.roomData().get("queue");
        boolean hasQueue = rawQueue != null && rawQueue.isObject();
        QueueState queue = null;
        if (hasQueue) {
            List<QueueItem> items = RoomModels.ensureDistinctItemIds(
                    List.of(), RoomModels.sanitizeQueueItems(rawQueue.get("items"), now));
            Integer idx = rawQueue.has("currentIndex") && rawQueue.get("currentIndex").isNumber()
                    ? rawQueue.get("currentIndex").asInt() : 0;
            String curId = rawQueue.path("currentItemId").asString(null);
            String mode = rawQueue.path("playMode").asString("sequence");
            queue = RoomModels.normalizeQueue(items, idx, curId, mode);
        }

        var content = cmd.roomData().deepCopy();
        content.remove(List.of("queue", "pendingPlaylistImport"));
        RoomRow room = new RoomRow(
                UUID.randomUUID().toString(), cmd.clientId(), authUserId, cmd.normalizedName(),
                json.writeValueAsString(content), "OK", "PAUSED", "1", 0L, now, "", now,
                Boolean.TRUE.equals(cmd.isPersistent()), true, true, true,
                hasQueue,
                hasQueue ? queue.playMode() : "sequence",
                hasQueue ? queue.currentIndex() : 0,
                hasQueue ? queue.currentItemId() : null,
                hasQueue ? 1L : 0L,
                1L, now,
                0L, null,
                false, 0L, 0L, "OFF", "", 2);
        db.sql("""
                INSERT INTO rooms (
                    id, owner_id, owner_user_id, name, content, state, play_status, speed_rate, content_stamp, operate_stamp,
                    operator, created_at, persistent, member_can_control_playback, member_can_manage_queue,
                    member_can_import_playlist, has_queue, play_mode, current_index, current_item_id,
                    queue_version, play_epoch, play_epoch_started_at, event_seq, empty_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?)
                """).params(
                room.id(), room.ownerId(), room.ownerUserId(), room.name(), room.content(), room.state(), room.playStatus(),
                room.speedRate(), room.contentStamp(), room.operateStamp(), room.operator(), now,
                room.persistent(), true, true, true, room.hasQueue(), room.playMode(), room.currentIndex(),
                room.currentItemId(), room.queueVersion(), room.playEpoch(), room.playEpochStartedAt(), null).update();
        if (hasQueue) {
            replaceQueueItems(room.id(), queue.items());
        }
        return response(room, List.of(), queue, cmd.clientId(), authUserId, 0L);
    }

    private boolean verifyOptionalGeneration(String roomId, RoomCommand cmd, String authUserId) {
        if (cmd.memberGeneration() == null || cmd.memberGeneration() <= 0) return true;
        MemberRow member = findMember(roomId, cmd.clientId());
        return member != null && member.matchesUser(authUserId) && member.memberGeneration() == cmd.memberGeneration();
    }

    private Result setRoomName(RoomRow room, RoomCommand cmd, String authUserId, long now) {
        if (!room.isOwner(cmd.clientId(), authUserId) || !verifyOptionalGeneration(room.id(), cmd, authUserId)) {
            return Result.error("E4003");
        }
        String name = cmd.normalizedName();
        db.sql("UPDATE rooms SET name = ? WHERE id = ?").params(name, room.id()).update();
        Notice notice = appendNotice(room.id(), "system", "房间名称改为：" + name, now);
        RoomRow renamed = room.withName(name);
        List<Map<String, Object>> events = List.of(
                roomInfoEvent(Map.of("roomId", room.id(), "roomName", name)),
                noticeEvent(notice));
        long latestSeq = eventStore.appendEvents(room.id(), room.eventSeq(), events, null, false, now);
        return response(renamed, loadMembers(room.id()), loadQueueIfPresent(renamed), cmd.clientId(), authUserId, latestSeq);
    }

    private Result setRoomPermissions(RoomRow room, RoomCommand cmd, String authUserId, long now) {
        if (!room.isOwner(cmd.clientId(), authUserId) || !verifyOptionalGeneration(room.id(), cmd, authUserId)) {
            return Result.error("E4003", "只有房主可以修改房间权限");
        }
        boolean control = cmd.permissionValue("memberCanControlPlayback", room.memberCanControlPlayback());
        boolean queue = cmd.permissionValue("memberCanManageQueue", room.memberCanManageQueue());
        boolean importPlaylist = cmd.permissionValue("memberCanImportPlaylist", room.memberCanImportPlaylist());
        db.sql("""
                UPDATE rooms SET member_can_control_playback = ?, member_can_manage_queue = ?,
                    member_can_import_playlist = ? WHERE id = ?
                """).params(control, queue, importPlaylist, room.id()).update();
        RoomRow updated = room.withPermissions(control, queue, importPlaylist);
        List<MemberRow> members = loadMembers(room.id());
        Notice notice = appendNotice(room.id(), "permission", "房间权限已更新", now);
        List<Map<String, Object>> events = List.of(
                roomInfoEvent(fullRoomInfo(updated, members)),
                noticeEvent(notice));
        long latestSeq = eventStore.appendEvents(room.id(), room.eventSeq(), events, null, false, now);
        return response(updated, members, loadQueueIfPresent(updated), cmd.clientId(), authUserId, latestSeq);
    }

    private Result transferOwner(RoomRow room, RoomCommand cmd, String authUserId, long now) {
        if (!room.isOwner(cmd.clientId(), authUserId) || !verifyOptionalGeneration(room.id(), cmd, authUserId)) {
            return Result.error("E4003", "只有房主可以转让房主");
        }
        String targetGuestId = cmd.normalizedTargetGuestId();
        if (targetGuestId.isEmpty()) return Result.error("E4000", "请选择新的房主");

        List<MemberRow> members = loadMembers(room.id());
        MemberRow target = members.stream().filter(m -> m.guestId().equals(targetGuestId)).findFirst().orElse(null);
        if (target == null) return Result.error("E4004", "目标成员不在当前房间");
        if (target.clientId().equals(cmd.clientId())) return Result.error("E4000", "不能转让给自己");

        long nextDjGen = room.djEnabled() ? room.djGeneration() + 1 : room.djGeneration();
        String djMsg = room.djEnabled() ? "房主已转让，AI DJ 已自动关闭" : room.djStatusMessage();
        db.sql("""
                UPDATE rooms SET owner_id = ?, owner_user_id = ?, dj_enabled = FALSE, dj_status = 'OFF',
                    dj_status_message = ?, dj_generation = ? WHERE id = ?
                """).params(target.clientId(), target.userId(), djMsg, nextDjGen, room.id()).update();
        if (room.djEnabled()) {
            db.sql("UPDATE dj_refill_tasks SET status = 'DISCARDED_STALE', reason = '房主已转让', updated_at = ? WHERE room_id = ? AND status = 'CLAIMED'")
                    .params(now, room.id()).update();
        }
        RoomRow updated = room.withDjDisabled(target.clientId(), target.userId(), nextDjGen, djMsg);
        String targetName = target.nickname().isBlank() ? "成员" : target.nickname();
        Notice notice = appendNotice(room.id(), "permission", targetName + " 成为新房主", now);
        List<Map<String, Object>> events = List.of(
                roomInfoEvent(fullRoomInfo(updated, members)),
                noticeEvent(notice));
        long latestSeq = eventStore.appendEvents(room.id(), room.eventSeq(), events, null, false, now);
        return response(updated, members, loadQueueIfPresent(updated), cmd.clientId(), authUserId, latestSeq);
    }

    private Result leave(RoomRow room, RoomCommand cmd, String authUserId, long now) {
        List<MemberRow> members = loadMembers(room.id());
        if (members.isEmpty()) {
            long seq = eventStore.appendEvents(room.id(), room.eventSeq(), List.of(), cmd.clientId(), false, now);
            return new Result("0000", null, null, seq);
        }

        MemberRow me = members.stream().filter(m -> m.clientId().equals(cmd.clientId())).findFirst().orElse(null);
        if (me == null || !me.matchesUser(authUserId)) return Result.error("E4003");
        if (cmd.memberGeneration() != null && cmd.memberGeneration() > 0
                && me.memberGeneration() != cmd.memberGeneration()) {
            return Result.error("E4003");
        }

        db.sql("DELETE FROM room_members WHERE room_id = ? AND client_id = ?")
                .params(room.id(), cmd.clientId()).update();
        db.sql("DELETE FROM room_votes WHERE room_id = ? AND client_id = ?")
                .params(room.id(), cmd.clientId()).update();
        List<MemberRow> remaining = members.stream().filter(m -> !m.clientId().equals(cmd.clientId())).toList();
        String leaverName = me.nickname().isBlank() ? "成员" : me.nickname();

        if (remaining.isEmpty()) {
            long nextContentStamp = room.contentStamp();
            long nextOperateStamp = room.operateStamp();
            String nextOperator = room.operator();
            if ("PLAYING".equals(room.playStatus())) {
                double rate = Double.parseDouble(room.speedRate());
                long lastHb = room.operateStamp();
                for (MemberRow m : members) {
                    if (m.heartbeatAt() > lastHb) lastHb = m.heartbeatAt();
                }
                nextContentStamp = Math.round(room.contentStamp() + (lastHb - room.operateStamp()) * rate);
                nextOperateStamp = now;
                nextOperator = "";
            }
            db.sql("""
                    UPDATE rooms SET play_status = 'PAUSED', content_stamp = ?, operate_stamp = ?,
                        operator = ?, empty_at = ?, member_version = member_version + 1,
                        dj_enabled = FALSE, dj_status = 'OFF', dj_generation = dj_generation + 1 WHERE id = ?
                    """).params(nextContentStamp, nextOperateStamp, nextOperator, now, room.id()).update();
            db.sql("UPDATE dj_refill_tasks SET status = 'DISCARDED_STALE', reason = '房间已空', updated_at = ? WHERE room_id = ? AND status = 'CLAIMED'")
                    .params(now, room.id()).update();
            appendNotice(room.id(), "member", leaverName + " 离开房间", now);
            long seq = eventStore.appendLeaveEvents(room.id(), room.eventSeq(), List.of(), cmd.clientId(), me.memberGeneration(), now);
            return new Result("0000", null, null, seq);
        }

        String nextOwner = resolveOwner(room, remaining);
        String nextOwnerUserId = resolveOwnerUserId(room, remaining, nextOwner);
        RoomRow updated = room;
        List<Map<String, Object>> events = new ArrayList<>();
        if (!nextOwner.equals(room.ownerId())) {
            long nextDjGen = room.djEnabled() ? room.djGeneration() + 1 : room.djGeneration();
            String djMsg = room.djEnabled() ? "房主已变更，AI DJ 已自动关闭" : room.djStatusMessage();
            db.sql("""
                    UPDATE rooms SET owner_id = ?, owner_user_id = ?, member_version = member_version + 1,
                        dj_enabled = FALSE, dj_status = 'OFF', dj_status_message = ?, dj_generation = ? WHERE id = ?
                    """).params(nextOwner, nextOwnerUserId, djMsg, nextDjGen, room.id()).update();
            if (room.djEnabled()) {
                db.sql("UPDATE dj_refill_tasks SET status = 'DISCARDED_STALE', reason = '房主离房变更', updated_at = ? WHERE room_id = ? AND status = 'CLAIMED'")
                        .params(now, room.id()).update();
            }
            updated = room.withDjDisabled(nextOwner, nextOwnerUserId, nextDjGen, djMsg);
            events.add(roomInfoEvent(fullRoomInfo(updated, remaining)));
        } else {
            db.sql("UPDATE rooms SET member_version = member_version + 1 WHERE id = ?").param(room.id()).update();
        }
        Notice leaveNotice = appendNotice(room.id(), "member", leaverName + " 离开房间", now);
        events.add(noticeEvent(leaveNotice));
        if (!nextOwner.equals(room.ownerId())) {
            String ownerName = remaining.stream()
                    .filter(m -> m.clientId().equals(nextOwner))
                    .map(MemberRow::nickname)
                    .filter(n -> !n.isBlank())
                    .findFirst().orElse("成员");
            Notice ownerNotice = appendNotice(room.id(), "permission", ownerName + " 成为新房主", now);
            events.add(noticeEvent(ownerNotice));
        }
        long seq = eventStore.appendLeaveEvents(room.id(), room.eventSeq(), events, cmd.clientId(), me.memberGeneration(), now);
        return new Result("0000", null, null, seq);
    }

    private Result deleteRoom(RoomRow room, RoomCommand cmd, String authUserId, long now) {
        if ("EXPIRED".equals(room.state())) return Result.error("E4006");
        if (!room.isOwner(cmd.clientId(), authUserId)) return Result.error("E4003");
        if (cmd.memberGeneration() != null && cmd.memberGeneration() > 0) {
            MemberRow existing = findMember(room.id(), cmd.clientId());
            if (existing != null && existing.memberGeneration() != cmd.memberGeneration()) {
                return Result.error("E4003");
            }
        }
        if ("DELETED".equals(room.state())) return new Result("0000", null, "房间已删除", 0L);
        if (!room.persistent()) return Result.error("E4000", "只有常驻房间可以主动删除");

        db.sql("DELETE FROM room_members WHERE room_id = ?").param(room.id()).update();
        db.sql("DELETE FROM room_votes WHERE room_id = ?").param(room.id()).update();
        db.sql("DELETE FROM room_recommendation_exposure WHERE room_id = ?").param(room.id()).update();
        db.sql("DELETE FROM dj_refill_tasks WHERE room_id = ?").param(room.id()).update();
        db.sql("DELETE FROM room_queue_items WHERE room_id = ?").param(room.id()).update();
        db.sql("DELETE FROM room_chat_messages WHERE room_id = ?").param(room.id()).update();
        db.sql("DELETE FROM room_notices WHERE room_id = ?").param(room.id()).update();
        db.sql("""
                UPDATE rooms SET state = 'DELETED', play_status = 'PAUSED', empty_at = ?,
                    dj_enabled = FALSE, dj_status = 'OFF', dj_generation = dj_generation + 1 WHERE id = ?
                """).params(now, room.id()).update();
        Map<String, Object> deletedEvent = roomInfoEvent(Map.of("roomId", room.id(), "deleted", true));
        long seq = eventStore.appendEvents(room.id(), room.eventSeq(), List.of(deletedEvent), null, true, now);
        return new Result("0000", null, "房间已删除", seq);
    }

    private Result touchMember(RoomRow room, RoomCommand cmd, String authUserId, long now) {
        boolean entering = "ENTER".equals(cmd.operateType());
        MemberRow existing = findMember(room.id(), cmd.clientId());
        boolean isNew = false;

        if (existing != null) {
            if (!existing.matchesUser(authUserId)) {
                return Result.error("E4003", "成员身份不匹配");
            }
            if (!entering && cmd.memberGeneration() != null && cmd.memberGeneration() > 0
                    && existing.memberGeneration() != cmd.memberGeneration()) {
                return Result.error("E4003", "成员会话已失效，请重新进入");
            }
            db.sql("""
                    UPDATE room_members SET nickname = ?, heartbeat_at = ?,
                        entered_at = CASE WHEN ? THEN ? ELSE entered_at END,
                        user_id = COALESCE(user_id, ?)
                    WHERE room_id = ? AND client_id = ?
                    """).params(cmd.nickName(), now, entering, now, authUserId, room.id(), cmd.clientId()).update();
        } else {
            if (!entering) return Result.error("E4003");
            if (db.sql("SELECT COUNT(*) FROM room_members WHERE room_id = ?")
                    .param(room.id()).query(Integer.class).single() >= CAPACITY) return Result.error("R0001");
            db.sql("""
                    INSERT INTO room_members (room_id, client_id, user_id, guest_id, nickname, entered_at, heartbeat_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """).params(room.id(), cmd.clientId(), authUserId, UUID.randomUUID().toString(), cmd.nickName(), now, now).update();
            isNew = true;
        }

        List<MemberRow> allMembers = loadMembers(room.id());
        var eviction = memberLifecycle.evictStaleMembersInTx(room.id(), cmd.clientId(), allMembers, now);
        List<MemberRow> members = eviction.surviving();
        String nextOwner = resolveOwner(room, members);
        String nextOwnerUserId = resolveOwnerUserId(room, members, nextOwner);
        RoomRow nextRoom = room;
        boolean ownerChanged = !nextOwner.equals(room.ownerId());
        boolean membershipChanged = isNew || eviction.hasEvictions();
        if (ownerChanged || (entering && room.emptyAt() != null) || membershipChanged) {
            if (ownerChanged) {
                long nextDjGen = room.djEnabled() ? room.djGeneration() + 1 : room.djGeneration();
                String djMsg = room.djEnabled() ? "房主已变更，AI DJ 已自动关闭" : room.djStatusMessage();
                db.sql("""
                        UPDATE rooms SET owner_id = ?, owner_user_id = ?, empty_at = NULL,
                            member_version = member_version + ?,
                            dj_enabled = FALSE, dj_status = 'OFF', dj_status_message = ?, dj_generation = ?
                        WHERE id = ?
                        """).params(nextOwner, nextOwnerUserId, membershipChanged ? 1 : 0, djMsg, nextDjGen, room.id()).update();
                if (room.djEnabled()) {
                    db.sql("UPDATE dj_refill_tasks SET status = 'DISCARDED_STALE', reason = '房主离房变更', updated_at = ? WHERE room_id = ? AND status = 'CLAIMED'")
                            .params(now, room.id()).update();
                }
                nextRoom = room.withDjDisabled(nextOwner, nextOwnerUserId, nextDjGen, djMsg);
            } else {
                db.sql("""
                        UPDATE rooms SET owner_id = ?, empty_at = NULL,
                            member_version = member_version + ?
                        WHERE id = ?
                        """).params(nextOwner, membershipChanged ? 1 : 0, room.id()).update();
            }
        }

        List<Map<String, Object>> events = new ArrayList<>();
        if (ownerChanged) {
            events.add(roomInfoEvent(fullRoomInfo(nextRoom, members)));
        }
        if (isNew) {
            Notice joinNotice = appendNotice(room.id(), "member", cmd.nickName() + " 加入房间", now);
            events.add(noticeEvent(joinNotice));
        }
        for (MemberRow stale : eviction.evicted()) {
            String staleName = stale.nickname().isBlank() ? "成员" : stale.nickname();
            Notice staleNotice = appendNotice(room.id(), "member", staleName + " 超时离开房间", now);
            events.add(noticeEvent(staleNotice));
        }
        if (ownerChanged) {
            String ownerName = members.stream()
                    .filter(m -> m.clientId().equals(nextOwner))
                    .map(MemberRow::nickname)
                    .filter(n -> !n.isBlank())
                    .findFirst().orElse("成员");
            Notice ownerNotice = appendNotice(room.id(), "permission", ownerName + " 成为新房主", now);
            events.add(noticeEvent(ownerNotice));
        }
        long latestSeq;
        if (eviction.hasEvictions()) {
            latestSeq = eventStore.appendEventsWithCloseTargets(
                    room.id(), room.eventSeq(), events, eviction.closeTargets(), false, now);
        } else {
            latestSeq = events.isEmpty()
                    ? 0L
                    : eventStore.appendEvents(room.id(), room.eventSeq(), events, null, false, now);
        }
        return response(nextRoom, members, loadQueueIfPresent(nextRoom), cmd.clientId(), authUserId, latestSeq);
    }

    private String resolveOwner(RoomRow room, List<MemberRow> members) {
        if (room.persistent()) return room.ownerId();
        if (members.stream().anyMatch(m -> m.clientId().equals(room.ownerId()))) return room.ownerId();
        return members.isEmpty() ? room.ownerId() : members.getFirst().clientId();
    }

    private String resolveOwnerUserId(RoomRow room, List<MemberRow> members, String nextOwner) {
        if (nextOwner.equals(room.ownerId())) return room.ownerUserId();
        for (MemberRow m : members) {
            if (m.clientId().equals(nextOwner)) return m.userId();
        }
        return null;
    }

    List<MemberRow> loadMembers(String roomId) {
        return db.sql("""
                SELECT joined_seq AS member_generation, client_id, user_id, guest_id, nickname, entered_at, heartbeat_at
                FROM room_members WHERE room_id = ? ORDER BY joined_seq
                """).param(roomId).query(MemberRow.class).list();
    }

    MemberRow findMember(String roomId, String clientId) {
        return db.sql("""
                SELECT joined_seq AS member_generation, client_id, user_id, guest_id, nickname, entered_at, heartbeat_at
                FROM room_members WHERE room_id = ? AND client_id = ?
                """).params(roomId, clientId).query(MemberRow.class).optional().orElse(null);
    }

    QueueState loadQueueIfPresent(RoomRow room) {
        if (!room.hasQueue()) return null;
        List<QueueItem> items = db.sql("""
                SELECT item_id AS id, recording_id, source_type, title, artist, image_url, link_url, resource_id, audio_url
                FROM room_queue_items WHERE room_id = ? ORDER BY position
                """).param(room.id()).query(QueueItem.class).list();
        return RoomModels.normalizeQueue(items, room.currentIndex(), room.currentItemId(), room.playMode());
    }

    private record PositionedQueueItem(
            int position, String id, String recordingId, String sourceType, String title, String artist,
            String imageUrl, String linkUrl, String resourceId, String audioUrl) {
        QueueItem toItem() {
            return new QueueItem(id, recordingId == null ? "" : recordingId, sourceType, title, artist,
                    imageUrl, linkUrl, resourceId, audioUrl);
        }
    }

    void replaceQueueItems(String roomId, List<QueueItem> items) {
        List<PositionedQueueItem> existing = db.sql("""
                SELECT position, item_id AS id, recording_id, source_type, title, artist,
                       image_url, link_url, resource_id, audio_url
                FROM room_queue_items WHERE room_id = ? ORDER BY position
                """).param(roomId).query(PositionedQueueItem.class).list();

        boolean contiguous = true;
        for (int i = 0; i < existing.size(); i++) {
            if (existing.get(i).position() != i) {
                contiguous = false;
                break;
            }
        }
        if (!contiguous) {
            db.sql("DELETE FROM room_queue_items WHERE room_id = ?").param(roomId).update();
            insertQueueRange(roomId, items, 0, items.size());
            return;
        }

        int oldSize = existing.size();
        int newSize = items.size();
        int minSize = Math.min(oldSize, newSize);
        int lo = 0;
        while (lo < minSize && sameQueueItem(existing.get(lo).toItem(), items.get(lo))) {
            lo++;
        }

        if (lo == oldSize && oldSize == newSize) {
            return;
        }
        if (lo == oldSize && newSize > oldSize) {
            // Pure tail-append: touch only newly appended rows.
            insertQueueRange(roomId, items, oldSize, newSize);
            return;
        }
        if (lo == newSize && newSize < oldSize) {
            // Pure tail truncation.
            db.sql("DELETE FROM room_queue_items WHERE room_id = ? AND position >= ?")
                    .params(roomId, newSize).update();
            return;
        }
        if (oldSize == newSize) {
            // In-place reorder/modification: preserve both matching prefix and matching suffix.
            int hi = oldSize - 1;
            while (hi > lo && sameQueueItem(existing.get(hi).toItem(), items.get(hi))) {
                hi--;
            }
            db.sql("DELETE FROM room_queue_items WHERE room_id = ? AND position >= ? AND position <= ?")
                    .params(roomId, lo, hi).update();
            insertQueueRange(roomId, items, lo, hi + 1);
            return;
        }

        db.sql("DELETE FROM room_queue_items WHERE room_id = ? AND position >= ?")
                .params(roomId, lo).update();
        insertQueueRange(roomId, items, lo, newSize);
    }

    private void insertQueueRange(String roomId, List<QueueItem> items, int fromInclusive, int toExclusive) {
        for (int i = fromInclusive; i < toExclusive; i++) {
            QueueItem item = items.get(i);
            db.sql("""
                    INSERT INTO room_queue_items (
                        room_id, position, item_id, recording_id, source_type, title, artist, image_url, link_url, resource_id, audio_url
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """).params(
                    roomId, i, item.id(), nonNull(item.recordingId()),
                    nonNull(item.sourceType()), nonNull(item.title()), nonNull(item.artist()),
                    nonNull(item.imageUrl()), nonNull(item.linkUrl()), nonNull(item.resourceId()),
                    nonNull(item.audioUrl())).update();
        }
    }

    private static boolean sameQueueItem(QueueItem a, QueueItem b) {
        return nonNull(a.id()).equals(nonNull(b.id()))
                && nonNull(a.recordingId()).equals(nonNull(b.recordingId()))
                && nonNull(a.sourceType()).equals(nonNull(b.sourceType()))
                && nonNull(a.title()).equals(nonNull(b.title()))
                && nonNull(a.artist()).equals(nonNull(b.artist()))
                && nonNull(a.imageUrl()).equals(nonNull(b.imageUrl()))
                && nonNull(a.linkUrl()).equals(nonNull(b.linkUrl()))
                && nonNull(a.resourceId()).equals(nonNull(b.resourceId()))
                && nonNull(a.audioUrl()).equals(nonNull(b.audioUrl()));
    }

    private static String nonNull(String value) {
        return value == null ? "" : value;
    }

    Notice appendNotice(String roomId, String type, String content, long now) {
        String id = UUID.randomUUID().toString();
        db.sql("INSERT INTO room_notices (room_id, id, kind, content, created_at) VALUES (?, ?, ?, ?, ?)")
                .params(roomId, id, type, content, now).update();
        return new Notice(id, roomId, type, content, now);
    }

    Map<String, Object> roomInfoEvent(Map<String, Object> info) {
        return Map.of("responseType", "ROOM_INFO", "roomInfo", info);
    }

    Map<String, Object> noticeEvent(Notice notice) {
        return Map.of("responseType", "ROOM_NOTICE", "roomNotice", notice);
    }

    private Map<String, Object> fullRoomInfo(RoomRow room, List<MemberRow> members) {
        Map<String, Object> info = new HashMap<>();
        info.put("roomId", room.id());
        info.put("roomName", room.name());
        members.stream()
                .filter(m -> m.clientId().equals(room.ownerId()))
                .map(MemberRow::guestId)
                .findFirst()
                .ifPresent(guestId -> info.put("ownerGuestId", guestId));
        info.put("everyoneCanOperatePlayer", room.everyoneCanOperatePlayer());
        info.put("permissions", room.permissions());
        return info;
    }

    Map<String, Object> status(RoomRow room, QueueState queue) {
        Map<String, Object> data = new HashMap<>();
        data.put("roomId", room.id());
        data.put("roomName", room.name());
        data.put("content", json.readTree(room.content()));
        data.put("playStatus", room.playStatus());
        data.put("speedRate", room.speedRate());
        data.put("operator", room.operator());
        data.put("contentStamp", room.contentStamp());
        data.put("operateStamp", room.operateStamp());
        data.put("playEpoch", room.playEpoch());
        data.put("everyoneCanOperatePlayer", room.everyoneCanOperatePlayer());
        data.put("permissions", room.permissions());
        if (queue != null) {
            data.put("queue", queue.view());
            data.put("currentIndex", queue.currentIndex());
            if (queue.currentItemId() != null) data.put("currentItemId", queue.currentItemId());
            data.put("playMode", queue.playMode());
        }
        return data;
    }

    private Result response(RoomRow room, List<MemberRow> members, QueueState queue, String clientId, String authUserId, long latestSeq) {
        var data = status(room, queue);
        boolean owner = room.isOwner(clientId, authUserId);
        data.put("iamOwner", owner ? "Y" : "N");
        data.put("roomRole", owner ? "owner" : "member");
        data.put("isPersistent", room.persistent());
        data.put("participants", members.stream().map(MemberRow::view).toList());
        for (MemberRow member : members) {
            if (member.clientId().equals(clientId)) {
                data.put("guestId", member.guestId());
                data.put("memberGeneration", member.memberGeneration());
            }
            if (member.clientId().equals(room.ownerId())) data.put("ownerGuestId", member.guestId());
        }
        return new Result("0000", data, null, latestSeq);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Snapshot snapshot(String roomId, String clientId) {
        RoomRow room = db.sql("""
                SELECT r.* FROM rooms r JOIN room_members m ON m.room_id = r.id
                WHERE r.id = ? AND r.state = 'OK' AND m.client_id = ?
                """).params(roomId, clientId).query(RoomRow.class).optional().orElse(null);
        if (room == null) return null;
        MemberRow member = findMember(roomId, clientId);
        if (member == null) return null;
        QueueState queue = loadQueueIfPresent(room);
        var notices = db.sql("""
                SELECT id, room_id, kind AS type, content, created_at FROM room_notices
                WHERE room_id = ? ORDER BY seq DESC LIMIT 50
                """).param(roomId).query(Notice.class).list().reversed();
        var chats = db.sql("""
                SELECT id, room_id, sender_id, sender_name, content, created_at FROM room_chat_messages
                WHERE room_id = ? ORDER BY seq DESC LIMIT 50
                """).param(roomId).query(ChatMessage.class).list().reversed();
        return new Snapshot(status(room, queue), chats, notices, room.eventSeq(),
                member.memberGeneration(), member.userId());
    }

    @Transactional(readOnly = true)
    public boolean isActiveMember(String roomId, String clientId) {
        return isActiveMember(roomId, clientId, null, null);
    }

    @Transactional(readOnly = true)
    public boolean isActiveMember(String roomId, String clientId, Long expectedMemberGeneration, String expectedUserId) {
        RoomRow room = db.sql("SELECT * FROM rooms WHERE id = ? AND state = 'OK'")
                .param(roomId).query(RoomRow.class).optional().orElse(null);
        if (room == null) return false;
        MemberRow member = findMember(roomId, clientId);
        if (member == null || !member.matchesUser(expectedUserId)) return false;
        if (expectedMemberGeneration != null && expectedMemberGeneration > 0
                && member.memberGeneration() != expectedMemberGeneration) {
            return false;
        }
        return true;
    }

    private String commandFingerprint(RoomCommand cmd) {
        String cleanNick = cmd.nickName() == null ? "" : cmd.nickName().strip();
        String canonicalPerms = "";
        if (cmd.permissions() != null && cmd.permissions().isObject()) {
            canonicalPerms = String.join(",",
                    "c=" + cmd.permissions().path("memberCanControlPlayback").asString(""),
                    "q=" + cmd.permissions().path("memberCanManageQueue").asString(""),
                    "i=" + cmd.permissions().path("memberCanImportPlaylist").asString(""));
        }
        String canonical = String.join("|",
                "HTTP",
                String.valueOf(cmd.operateType()),
                cleanNick,
                cmd.normalizedName(),
                cmd.normalizedTargetGuestId(),
                canonicalPerms);
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @SuppressWarnings("unchecked")
    private Result deserializeReceipt(ReceiptRow row) {
        Map<String, Object> parsed = json.readValue(row.responseBody(), Map.class);
        Map<String, Object> data = parsed.get("data") instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
        String showMsg = parsed.get("showMsg") instanceof String s ? s : null;
        return new Result(row.responseCode(), data, showMsg, 0L);
    }
}

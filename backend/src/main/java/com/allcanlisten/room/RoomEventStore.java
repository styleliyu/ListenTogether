package com.allcanlisten.room;

import java.util.List;
import java.util.Map;

import com.allcanlisten.room.RoomModels.RoomEventRow;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@Service
class RoomEventStore {
    private final JdbcClient db;
    private final JsonMapper json;

    RoomEventStore(JdbcClient db, JsonMapper json) {
        this.db = db;
        this.json = json;
    }

    record CloseTarget(String clientId, Long memberGeneration) {}

    record EventPage(boolean roomFound, String roomState, long roomWatermarkSeq, List<RoomEventRow> events) {}

    /**
     * Appends visible room events and/or connection-invalidation control signals inside the caller's
     * active room row-lock transaction, advancing rooms.event_seq monotonically.
     */
    long appendEvents(
            String roomId, long currentSeq, List<Map<String, Object>> events,
            String closeClientId, boolean closeAll, long now) {
        return appendEventsInternal(roomId, currentSeq, events, closeClientId, null, closeAll, now);
    }

    long appendLeaveEvents(
            String roomId, long currentSeq, List<Map<String, Object>> events,
            String closeClientId, Long closeMemberGeneration, long now) {
        return appendEventsInternal(roomId, currentSeq, events, closeClientId, closeMemberGeneration, false, now);
    }

    /**
     * Appends generation-scoped close control events for one or more evicted members BEFORE any
     * subsequent visible room events in the same transaction, ensuring every evicted subscription
     * is individually closed and receives no post-eviction broadcasts.
     */
    long appendEventsWithCloseTargets(
            String roomId, long currentSeq, List<Map<String, Object>> events,
            List<CloseTarget> closeTargets, boolean closeAll, long now) {
        boolean hasEvents = events != null && !events.isEmpty();
        boolean hasCloseTargets = closeTargets != null && !closeTargets.isEmpty();
        if (!hasEvents && !hasCloseTargets && !closeAll) {
            return currentSeq;
        }
        if (!hasCloseTargets) {
            return appendEventsInternal(roomId, currentSeq, events, null, null, closeAll, now);
        }

        long seq = currentSeq;
        for (CloseTarget target : closeTargets) {
            if (target == null || target.clientId() == null) continue;
            seq++;
            db.sql("""
                    INSERT INTO room_events (room_id, seq, event_kind, payload, close_client_id, close_member_generation, close_all, created_at)
                    VALUES (?, ?, 'CLOSE_ONLY', '', ?, ?, FALSE, ?)
                    """).params(roomId, seq, target.clientId(), target.memberGeneration(), now).update();
        }
        if (hasEvents) {
            for (int i = 0; i < events.size(); i++) {
                seq++;
                Map<String, Object> ev = events.get(i);
                String kind = String.valueOf(ev.getOrDefault("responseType", "EVENT"));
                String payload = json.writeValueAsString(ev);
                boolean evCloseAll = (i == events.size() - 1) && closeAll;
                db.sql("""
                        INSERT INTO room_events (room_id, seq, event_kind, payload, close_client_id, close_member_generation, close_all, created_at)
                        VALUES (?, ?, ?, ?, NULL, NULL, ?, ?)
                        """).params(roomId, seq, kind, payload, evCloseAll, now).update();
            }
        } else if (closeAll) {
            seq++;
            db.sql("""
                    INSERT INTO room_events (room_id, seq, event_kind, payload, close_client_id, close_member_generation, close_all, created_at)
                    VALUES (?, ?, 'CLOSE_ONLY', '', NULL, NULL, TRUE, ?)
                    """).params(roomId, seq, now).update();
        }
        db.sql("UPDATE rooms SET event_seq = ? WHERE id = ?").params(seq, roomId).update();
        return seq;
    }

    private long appendEventsInternal(
            String roomId, long currentSeq, List<Map<String, Object>> events,
            String closeClientId, Long closeMemberGeneration, boolean closeAll, long now) {
        boolean hasEvents = events != null && !events.isEmpty();
        if (!hasEvents && closeClientId == null && !closeAll) {
            return currentSeq;
        }

        long seq = currentSeq;
        if (!hasEvents) {
            seq++;
            db.sql("""
                    INSERT INTO room_events (room_id, seq, event_kind, payload, close_client_id, close_member_generation, close_all, created_at)
                    VALUES (?, ?, 'CLOSE_ONLY', '', ?, ?, ?, ?)
                    """).params(roomId, seq, closeClientId, closeMemberGeneration, closeAll, now).update();
        } else {
            for (int i = 0; i < events.size(); i++) {
                seq++;
                Map<String, Object> ev = events.get(i);
                String kind = String.valueOf(ev.getOrDefault("responseType", "EVENT"));
                String payload = json.writeValueAsString(ev);
                String evCloseClient = (i == 0) ? closeClientId : null;
                Long evCloseGen = (i == 0) ? closeMemberGeneration : null;
                boolean evCloseAll = (i == events.size() - 1) && closeAll;
                db.sql("""
                        INSERT INTO room_events (room_id, seq, event_kind, payload, close_client_id, close_member_generation, close_all, created_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                        """).params(roomId, seq, kind, payload, evCloseClient, evCloseGen, evCloseAll, now).update();
            }
        }

        db.sql("UPDATE rooms SET event_seq = ? WHERE id = ?").params(seq, roomId).update();
        return seq;
    }

    @Transactional(readOnly = true)
    public List<RoomEventRow> fetchAfter(String roomId, long afterSeq) {
        return db.sql("""
                SELECT seq, event_kind, payload, close_client_id, close_member_generation, close_all
                FROM room_events WHERE room_id = ? AND seq > ? ORDER BY seq ASC
                """).params(roomId, afterSeq).query(RoomEventRow.class).list();
    }

    /**
     * Bounded paginated event read paired with the room's event watermark in a single read view (06c C3).
     * Clamping {@code seq <= watermark} guarantees concurrent commits after reading {@code rooms.event_seq}
     * cannot produce false gap detections while genuinely missing history below the watermark is surfaced.
     */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public EventPage fetchPageAfter(String roomId, long afterSeq, int limit) {
        int pageLimit = Math.max(1, limit);
        record RoomWatermark(String state, long eventSeq) {}
        RoomWatermark wm = db.sql("SELECT state, event_seq FROM rooms WHERE id = ?")
                .param(roomId).query(RoomWatermark.class).optional().orElse(null);
        if (wm == null) {
            return new EventPage(false, null, 0L, List.of());
        }
        if (wm.eventSeq() <= afterSeq) {
            return new EventPage(true, wm.state(), wm.eventSeq(), List.of());
        }
        List<RoomEventRow> rows = db.sql("""
                SELECT seq, event_kind, payload, close_client_id, close_member_generation, close_all
                FROM room_events
                WHERE room_id = ? AND seq > ? AND seq <= ?
                ORDER BY seq ASC
                LIMIT ?
                """).params(roomId, afterSeq, wm.eventSeq(), pageLimit).query(RoomEventRow.class).list();
        return new EventPage(true, wm.state(), wm.eventSeq(), rows);
    }
}

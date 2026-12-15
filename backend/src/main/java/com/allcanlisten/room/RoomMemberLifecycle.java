package com.allcanlisten.room;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;

import com.allcanlisten.room.RoomEventStore.CloseTarget;
import com.allcanlisten.room.RoomModels.MemberRow;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Encapsulates C2 stale-member eviction and seat reclamation inside an active room row-lock
 * transaction. Uses a single injectable clock and generation-checked deletes so renewal vs
 * eviction races are strictly serialized by the room transaction.
 */
@Component
class RoomMemberLifecycle {
    private final JdbcClient db;
    private final long offlineTimeoutMs;
    private volatile Clock clock;

    @Autowired
    RoomMemberLifecycle(JdbcClient db, RoomStabilityConfig config) {
        this(db, config.memberOfflineTimeoutMs(), Clock.systemUTC());
    }

    RoomMemberLifecycle(JdbcClient db, long offlineTimeoutMs, Clock clock) {
        this.db = db;
        this.offlineTimeoutMs = offlineTimeoutMs;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    record EvictionOutcome(
            List<MemberRow> evicted,
            List<MemberRow> surviving,
            List<CloseTarget> closeTargets) {
        boolean hasEvictions() {
            return !evicted.isEmpty();
        }
    }

    long nowMs() {
        return clock.millis();
    }

    long offlineTimeoutMs() {
        return offlineTimeoutMs;
    }

    void setClock(Clock clock) {
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    void resetClock() {
        this.clock = Clock.systemUTC();
    }

    /**
     * Evicts all members other than {@code activeClientId} whose heartbeat age has reached or
     * exceeded {@code offlineTimeoutMs} ({@code now - heartbeatAt >= offlineTimeoutMs}), matching
     * legacy Node {@code now - heartbeatStamp < visitorOfflineTimeoutMs} retention semantics.
     *
     * Must be invoked inside the room's {@code SELECT ... FOR UPDATE} write transaction.
     */
    EvictionOutcome evictStaleMembersInTx(
            String roomId, String activeClientId, List<MemberRow> latestMembers, long now) {
        if (offlineTimeoutMs <= 0L || latestMembers == null || latestMembers.isEmpty()) {
            return new EvictionOutcome(List.of(), latestMembers == null ? List.of() : latestMembers, List.of());
        }

        List<MemberRow> evicted = new ArrayList<>();
        List<MemberRow> surviving = new ArrayList<>(latestMembers.size());
        for (MemberRow member : latestMembers) {
            if (!member.clientId().equals(activeClientId) && now - member.heartbeatAt() >= offlineTimeoutMs) {
                evicted.add(member);
            } else {
                surviving.add(member);
            }
        }
        if (evicted.isEmpty()) {
            return new EvictionOutcome(List.of(), surviving, List.of());
        }

        List<CloseTarget> closeTargets = new ArrayList<>(evicted.size());
        for (MemberRow stale : evicted) {
            // Generation-checked delete ensures a newer re-entered generation can never be removed.
            int deleted = db.sql("DELETE FROM room_members WHERE room_id = ? AND client_id = ? AND joined_seq = ?")
                    .params(roomId, stale.clientId(), stale.memberGeneration()).update();
            if (deleted > 0) {
                db.sql("DELETE FROM room_votes WHERE room_id = ? AND client_id = ?")
                        .params(roomId, stale.clientId()).update();
                closeTargets.add(new CloseTarget(stale.clientId(), stale.memberGeneration()));
            }
        }
        return new EvictionOutcome(List.copyOf(evicted), List.copyOf(surviving), List.copyOf(closeTargets));
    }
}

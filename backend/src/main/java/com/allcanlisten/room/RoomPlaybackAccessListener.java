package com.allcanlisten.room;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.allcanlisten.catalog.CatalogService;
import com.allcanlisten.room.RoomModels.QueueItem;
import com.allcanlisten.room.RoomModels.QueueState;
import com.allcanlisten.room.RoomModels.RoomRow;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Propagates post-commit personal-share revocation signals to every active room currently
 * referencing the affected recording via authoritative room_events + cross-node hints,
 * without disclosing source ownership or individual member access details.
 */
@Component
class RoomPlaybackAccessListener {
    private final JdbcClient db;
    private final JsonMapper json;
    private final RoomService rooms;
    private final RoomEventStore eventStore;
    private final RoomChannel channel;
    private final RoomTransactions tx;

    RoomPlaybackAccessListener(
            JdbcClient db,
            JsonMapper json,
            RoomService rooms,
            RoomEventStore eventStore,
            RoomChannel channel,
            RoomTransactions tx) {
        this.db = db;
        this.json = json;
        this.rooms = rooms;
        this.eventStore = eventStore;
        this.channel = channel;
        this.tx = tx;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    void onPlaybackAccessChanged(CatalogService.PlaybackAccessChangedEvent event) {
        if (event == null || event.shared() || event.recordingId() == null || event.recordingId().isBlank()) {
            return;
        }
        notifyAffectedRooms(event.recordingId(), event.changedAt());
    }

    void notifyAffectedRooms(String recordingId, long changedAt) {
        List<String> candidateRoomIds = tx.inNewReadTx(() -> db.sql("""
                SELECT r.id FROM rooms r
                WHERE r.state = 'OK' AND (
                    EXISTS (
                        SELECT 1 FROM room_queue_items q
                        WHERE q.room_id = r.id
                          AND q.item_id = r.current_item_id
                          AND q.recording_id = ?
                    )
                    OR r.content LIKE ?
                )
                ORDER BY r.id
                """).params(recordingId, "%" + recordingId + "%").query(String.class).list());

        for (String roomId : candidateRoomIds) {
            long seq = tx.inNewWriteTx(() -> appendAccessChangedIfCurrentTrack(roomId, recordingId, changedAt));
            if (seq > 0) {
                channel.afterExternalCommit(roomId, seq);
            }
        }
    }

    private long appendAccessChangedIfCurrentTrack(String roomId, String recordingId, long changedAt) {
        RoomRow room = rooms.lockRoom(roomId);
        if (room == null || !"OK".equals(room.state())) return 0L;
        if (!isCurrentTrackRecording(room, recordingId)) return 0L;

        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("roomId", room.id());
        detail.put("recordingId", recordingId);
        detail.put("playEpoch", room.playEpoch());
        if (room.currentItemId() != null) {
            detail.put("itemId", room.currentItemId());
        }
        detail.put("changedAt", changedAt);
        Map<String, Object> event = Map.of(
                "responseType", "PLAYBACK_ACCESS_CHANGED",
                "playbackAccessChanged", detail);
        return eventStore.appendEvents(room.id(), room.eventSeq(), List.of(event), null, false, changedAt);
    }

    private boolean isCurrentTrackRecording(RoomRow room, String recordingId) {
        QueueState queue = rooms.loadQueueIfPresent(room);
        if (queue != null) {
            if (queue.items().isEmpty() || queue.currentIndex() < 0 || queue.currentIndex() >= queue.items().size()) {
                return false;
            }
            QueueItem current = queue.items().get(queue.currentIndex());
            return recordingId.equals(current.recordingId());
        }
        JsonNode content = json.readTree(room.content());
        return recordingId.equals(content.path("recordingId").asString(""));
    }
}

package com.allcanlisten.room;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.doThrow;

@SpringBootTest(properties = {"app.dj.scheduler-enabled=false", "app.redis.enabled=false"})
class Room06bBoundaryIT {
    private static final String RECORDING = "rec-midnight-rain-studio";
    private static final String DIRECT = "https://example.invalid/new.mp3";
    @Autowired RoomService rooms;
    @Autowired RoomMediaService media;
    @Autowired PlaylistImportService imports;
    @Autowired JsonMapper json;
    @Autowired JdbcClient db;
    @MockitoSpyBean RoomEventStore events;
    private final String client = UUID.randomUUID().toString();
    private String room;

    private RoomCommand command(String op, Map<String, ?> fields) {
        Map<String, Object> body = new HashMap<>(fields);
        body.put("operateType", op);
        body.put("x-pt-local-id", client);
        body.put("x-pt-stamp", System.currentTimeMillis());
        body.put("nickName", "listener");
        body.put("roomId", room);
        return json.convertValue(body, RoomCommand.class);
    }

    private RoomMediaService.WsResult send(String op, Map<String, ?> fields) {
        var cmd = command(op, fields);
        assertThat(cmd.validWs()).isTrue();
        var result = media.execute(cmd);
        assertThat(result.closeSession()).isFalse();
        assertThat(result.replyToSender()).isNull();
        return result;
    }

    @BeforeEach
    void createRoom() {
        var first = Map.of("id", "old", "recordingId", RECORDING, "title", "Old");
        var data = Map.of("infoType", "podcast", "recordingId", RECORDING, "title", "Old",
                "queue", Map.of("items", List.of(first), "currentIndex", 0));
        room = (String) rooms.execute(command("CREATE", Map.of("roomData", data))).data().get("roomId");
        assertThat(rooms.execute(command("ENTER", Map.of())).code()).isEqualTo("0000");
    }

    private void appendDirect() {
        var item = Map.of("id", "new", "title", "New", "audioUrl", DIRECT);
        assertThat(send("APPEND_QUEUE", Map.of("items", List.of(item))).latestSeq()).isPositive();
    }

    @Test
    void knownDurationLegacyEndRequiresElapsedPlayback() {
        appendDirect();
        assertThat(send("SET_QUEUE_INDEX", Map.of("index", 0)).latestSeq()).isPositive();
        var end = Map.of("direction", "auto", "fromIndex", 0);
        assertThat(send("ADVANCE_QUEUE", end).broadcasts()).isEmpty();
        long duration = db.sql("SELECT duration_ms FROM recordings WHERE id=?").param(RECORDING).query(Long.class).single();
        assertThat(duration).isPositive();
        long started = System.currentTimeMillis() - duration;
        db.sql("UPDATE rooms SET play_epoch_started_at=?, operate_stamp=? WHERE id=?")
                .params(started, started, room).update();
        assertThat(send("ADVANCE_QUEUE", end).latestSeq()).isPositive();
        assertThat(rooms.snapshot(room, client).status()).containsEntry("currentItemId", "new");
    }

    @Test
    void lateLegacyEndAfterRemovingLastItemIsIgnored() {
        long seq = send("QUEUE_REMOVE_ITEM", Map.of("itemId", "old")).latestSeq();
        assertThat(seq).isPositive();
        assertThat(send("ADVANCE_QUEUE", Map.of("direction", "auto", "fromIndex", 0)).broadcasts()).isEmpty();
        assertThat(rooms.snapshot(room, client).eventSeq()).isEqualTo(seq);
    }

    @Test
    void firstDirectItemAfterEmptyQueueDoesNotInheritRemovedRecording() {
        assertThat(send("QUEUE_REMOVE_ITEM", Map.of("itemId", "old")).latestSeq()).isPositive();
        appendDirect();
        var snapshot = json.valueToTree(rooms.snapshot(room, client).status());
        assertThat(snapshot.path("currentItemId").asString()).isEqualTo("new");
        assertThat(snapshot.at("/queue/items/0/audioUrl").asString()).isEqualTo(DIRECT);
        assertThat(snapshot.at("/content/recordingId").asString("")).isEmpty();
    }

    @Test
    void importEventFailureRollsBackBatchIncludingDedupRows() {
        var job = imports.startJob(room, client, "https://example.invalid/list", 1);
        var track = new PlaylistImportService.ImportTrack(0, "New", "", DIRECT, "audio", null);
        var before = rooms.snapshot(room, client);
        long version = queueVersion();
        doThrow(new IllegalStateException("batch event failure")).when(events)
                .appendEvents(eq(room), anyLong(), anyList(), isNull(), eq(false), anyLong());
        assertThatThrownBy(() -> imports.commitBatch(job.jobId(), job.cancelGeneration(), List.of(track), true))
                .hasMessage("batch event failure");
        assertThat(rooms.snapshot(room, client)).isEqualTo(before);
        assertThat(queueVersion()).isEqualTo(version);
        assertThat(events.fetchAfter(room, before.eventSeq())).isEmpty();
        assertThat(imports.loadJob(job.jobId())).isEqualTo(job);
        assertThat(db.sql("SELECT COUNT(*) FROM playlist_import_entries WHERE job_id=?")
                .param(job.jobId()).query(Integer.class).single()).isZero();
    }

    private long queueVersion() {
        return db.sql("SELECT queue_version FROM rooms WHERE id=?").param(room).query(Long.class).single();
    }
}

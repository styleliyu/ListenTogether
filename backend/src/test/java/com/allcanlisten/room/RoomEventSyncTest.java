package com.allcanlisten.room;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@SpringBootTest
class RoomEventSyncTest {
    @Autowired RoomService rooms;
    @Autowired RoomEventStore eventStore;
    @Autowired RoomChannel channel;
    @Autowired JsonMapper json;

    private RoomCommand httpCmd(String op, String roomId, String user, String roomName, String requestId) {
        var content = json.createObjectNode().put("infoType", "podcast")
                .put("audioUrl", "https://example.invalid/sync.mp3");
        return new RoomCommand(op, roomId, user, roomName, content, false, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, requestId, user, 1L);
    }

    @Test
    void commandReceiptReplaysIdenticalRetryAndRejectsConflictingParams() {
        String roomId = (String) rooms.execute(httpCmd("CREATE", null, "owner", "init", null)).data().get("roomId");
        rooms.execute(httpCmd("ENTER", roomId, "owner", null, null));

        var first = rooms.execute(httpCmd("SET_ROOM_NAME", roomId, "owner", "v1", "req-rename-1"));
        assertThat(first.code()).isEqualTo("0000");
        long seqAfterFirst = first.latestSeq();
        assertThat(seqAfterFirst).isGreaterThan(0);

        // Identical retry reuses receipt and appends ZERO new events
        var retry = rooms.execute(httpCmd("SET_ROOM_NAME", roomId, "owner", "v1", "req-rename-1"));
        assertThat(retry.code()).isEqualTo("0000");
        assertThat(retry.latestSeq()).isEqualTo(0L);
        assertThat(retry.data()).containsEntry("roomName", "v1");
        assertThat(eventStore.fetchAfter(roomId, seqAfterFirst)).isEmpty();

        // Same requestId with different params rejected with E4009
        var conflict = rooms.execute(httpCmd("SET_ROOM_NAME", roomId, "owner", "v2-conflict", "req-rename-1"));
        assertThat(conflict.code()).isEqualTo("E4009");
        assertThat(rooms.snapshot(roomId, "owner").status()).containsEntry("roomName", "v1");
    }

    @Test
    void remoteHintCatchUpDeliversStrictlyOnceAndIgnoresDuplicateHints() throws Exception {
        String roomId = (String) rooms.execute(httpCmd("CREATE", null, "owner", "before", null)).data().get("roomId");
        rooms.execute(httpCmd("ENTER", roomId, "owner", null, null));
        rooms.execute(httpCmd("ENTER", roomId, "member", null, null));

        var session = mock(WebSocketSession.class);
        var open = new AtomicBoolean(true);
        var messages = new CopyOnWriteArrayList<JsonNode>();
        when(session.getAttributes()).thenReturn(new ConcurrentHashMap<>());
        when(session.isOpen()).thenAnswer(inv -> open.get());
        doAnswer(call -> {
            messages.add(json.readTree(((TextMessage) call.getArgument(0)).getPayload()));
            return null;
        }).when(session).sendMessage(any());
        doAnswer(call -> { open.set(false); return null; }).when(session).close(any(CloseStatus.class));

        // Member subscribes locally
        channel.handleTextMessage(session, new TextMessage(json.writeValueAsString(Map.of(
                "operateType", "FIRST_SEND", "roomId", roomId, "x-pt-local-id", "member", "x-pt-stamp", 1))));
        assertThat(channel.awaitIdle(roomId, 5, TimeUnit.SECONDS)).isTrue();
        assertThat(messages).hasSize(3);

        // Simulate remote instance writing directly to DB (bypassing local RoomChannel.execute)
        var r1 = rooms.execute(httpCmd("SET_ROOM_NAME", roomId, "owner", "remote-1", null));
        var r2 = rooms.execute(httpCmd("SET_ROOM_NAME", roomId, "owner", "remote-2", null));

        // Duplicate / out-of-order remote hints must still deliver each event strictly once in order
        channel.onRemoteHint(roomId, r2.latestSeq());
        channel.onRemoteHint(roomId, r1.latestSeq());
        channel.onRemoteHint(roomId, r2.latestSeq());
        assertThat(channel.awaitIdle(roomId, 5, TimeUnit.SECONDS)).isTrue();

        var renameInfos = messages.stream()
                .filter(m -> "ROOM_INFO".equals(m.path("responseType").asString()))
                .map(m -> m.at("/roomInfo/roomName").asString())
                .toList();
        assertThat(renameInfos).containsExactly("remote-1", "remote-2");

        // Remote LEAVE closes stale local session on catch-up
        var leave = rooms.execute(httpCmd("LEAVE", roomId, "member", null, null));
        channel.onRemoteHint(roomId, leave.latestSeq());
        assertThat(channel.awaitIdle(roomId, 5, TimeUnit.SECONDS)).isTrue();
        assertThat(open.get()).isFalse();
    }
}

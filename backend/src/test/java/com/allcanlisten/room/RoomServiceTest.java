package com.allcanlisten.room;

import java.util.ArrayList;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@SpringBootTest
class RoomServiceTest {
    @Autowired RoomService rooms;
    @Autowired RoomMediaService media;
    @Autowired RoomChannel channel;
    @Autowired JdbcClient db;
    @Autowired JsonMapper json;

    private RoomCommand command(String op, String id, String user, String name) {
        return command(op, id, user, name, false, null, null);
    }

    private RoomCommand command(String op, String id, String user, String name, boolean persistent,
                                JsonNode permissions, String targetGuestId) {
        var content = json.createObjectNode().put("infoType", "podcast")
                .put("audioUrl", "https://example.invalid/test.mp3");
        return new RoomCommand(op, id, "listener", name, content, persistent, permissions, targetGuestId,
                null, null, null, null, null, null, null, null, null, null, null, null, null, user, 1L);
    }

    private String createWithQueue(boolean persistent) {
        var queue = json.createObjectNode().put("currentIndex", 0).put("playMode", "sequence");
        var items = queue.putArray("items");
        for (int i = 1; i <= 3; i++) {
            items.addObject()
                    .put("id", "t" + i).put("sourceType", "audio")
                    .put("title", "Track " + i).put("audioUrl", "https://example.invalid/t" + i + ".mp3");
        }
        var content = json.createObjectNode().put("infoType", "podcast")
                .put("audioUrl", "https://example.invalid/t1.mp3");
        content.set("queue", queue);
        var cmd = new RoomCommand("CREATE", null, "listener", "media", content, persistent, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null, "private-owner-id", 1L);
        return (String) rooms.execute(cmd).data().get("roomId");
    }

    private RoomCommand wsCommand(Map<String, Object> fields) {
        return json.readValue(json.writeValueAsString(fields), RoomCommand.class);
    }

    private String create() {
        return create(false);
    }

    private String create(boolean persistent) {
        return (String) rooms.execute(command("CREATE", null, "private-owner-id", "before", persistent, null, null))
                .data().get("roomId");
    }

    private record MockSocket(WebSocketSession session, CopyOnWriteArrayList<JsonNode> messages, AtomicBoolean open) {}

    private MockSocket mockSocket() throws Exception {
        var session = mock(WebSocketSession.class);
        var open = new AtomicBoolean(true);
        var messages = new CopyOnWriteArrayList<JsonNode>();
        when(session.getAttributes()).thenReturn(new ConcurrentHashMap<>());
        when(session.isOpen()).thenAnswer(inv -> open.get());
        doAnswer(call -> {
            TextMessage message = call.getArgument(0);
            messages.add(json.readTree(message.getPayload()));
            return null;
        }).when(session).sendMessage(any());
        doAnswer(call -> {
            open.set(false);
            return null;
        }).when(session).close(any(CloseStatus.class));
        return new MockSocket(session, messages, open);
    }

    private TextMessage wsMessage(String op, String roomId, String user) {
        return new TextMessage(json.writeValueAsString(Map.of(
                "operateType", op, "roomId", roomId, "x-pt-local-id", user, "x-pt-stamp", 1)));
    }

    @Test
    void repeatedEntryKeepsGuestIdentityEvenAtCapacity() {
        var id = create();
        var owner = rooms.execute(command("ENTER", id, "private-owner-id", null));
        for (int i = 1; i < 15; i++) {
            assertThat(rooms.execute(command("ENTER", id, "member-" + i, null)).code()).isEqualTo("0000");
        }
        assertThat(rooms.execute(command("ENTER", id, "extra", null)).code()).isEqualTo("R0001");
        var again = rooms.execute(command("ENTER", id, "private-owner-id", null));
        assertThat(again.data().get("guestId")).isEqualTo(owner.data().get("guestId"));
        assertThat(json.writeValueAsString(again.data())).doesNotContain("private-owner-id");
        assertThat(rooms.snapshot(id, "private-owner-id").notices()).hasSize(15);
    }

    @Test
    void failedCommandsLeaveNoNoticeAndMembershipIsRoomSpecific() {
        var id = create();
        var other = create();
        rooms.execute(command("ENTER", id, "private-owner-id", null));
        rooms.execute(command("ENTER", other, "guest", null));
        assertThat(rooms.snapshot(id, "guest")).isNull();
        assertThat(rooms.execute(command("HEARTBEAT", id, "guest", null)).code()).isEqualTo("E4003");
        assertThat(rooms.execute(command("SET_ROOM_NAME", id, "guest", "denied")).code()).isEqualTo("E4003");
        assertThat(rooms.execute(command("SET_ROOM_NAME", id, "private-owner-id", "  ")).code()).isEqualTo("E4000");
        var snapshot = rooms.snapshot(id, "private-owner-id");
        assertThat(snapshot.status()).containsEntry("roomName", "before");
        assertThat(snapshot.notices()).hasSize(1);
    }

    @Test
    void onlyOneConcurrentEntryTakesTheLastSeat() throws Exception {
        var id = create();
        for (int i = 0; i < 14; i++) {
            assertThat(rooms.execute(command("ENTER", id, "seated-" + i, null)).code()).isEqualTo("0000");
        }
        var start = new CyclicBarrier(8);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var results = new ArrayList<Future<String>>();
            for (int i = 0; i < 8; i++) {
                var cmd = command("ENTER", id, "waiting-" + i, null);
                results.add(workers.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    return rooms.execute(cmd).code();
                }));
            }
            var codes = new ArrayList<String>();
            for (var result : results) codes.add(result.get(10, TimeUnit.SECONDS));
            assertThat(codes).containsOnlyOnce("0000").containsOnly("0000", "R0001");
            var notices = rooms.snapshot(id, "seated-0").notices();
            assertThat(notices.stream().filter(n -> "member".equals(n.type()))).hasSize(15);
            assertThat(notices.stream().filter(n -> "permission".equals(n.type()))).hasSize(1);
        }
    }

    @Test
    void concurrentSubscriptionSeesRenameInSnapshotOrExactlyOnceAfterHistory() throws Exception {
        var id = create();
        rooms.execute(command("ENTER", id, "private-owner-id", null));
        rooms.execute(command("ENTER", id, "guest", null));
        var firstSend = wsMessage("FIRST_SEND", id, "guest");
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 20; i++) {
                var sock = mockSocket();
                var start = new CyclicBarrier(2);
                String next = "name-" + i;
                var rename = workers.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    return channel.execute(command("SET_ROOM_NAME", id, "private-owner-id", next));
                });
                start.await(5, TimeUnit.SECONDS);
                channel.handleTextMessage(sock.session(), firstSend);
                assertThat(rename.get(5, TimeUnit.SECONDS).code()).isEqualTo("0000");
                assertThat(channel.awaitIdle(id, 5, TimeUnit.SECONDS)).isTrue();
                channel.afterConnectionClosed(sock.session(), CloseStatus.NORMAL);

                var order = sock.messages().stream().map(m -> m.path("responseType").asString()).toList();
                var initial = sock.messages().getFirst().at("/roomStatus/roomName").asString();
                if (initial.equals(next)) {
                    assertThat(order).containsExactly("NEW_STATUS", "CHAT_HISTORY", "ROOM_NOTICE_HISTORY");
                } else {
                    assertThat(initial).isEqualTo(i == 0 ? "before" : "name-" + (i - 1));
                    assertThat(order).containsExactly("NEW_STATUS", "CHAT_HISTORY", "ROOM_NOTICE_HISTORY",
                            "ROOM_INFO", "ROOM_NOTICE");
                    assertThat(sock.messages().get(3).at("/roomInfo/roomName").asString()).isEqualTo(next);
                }
            }
        }
    }

    @Test
    void transferOwnerAndPermissionsFlipAuthorityAndPreserveFallback() {
        var id = create();
        var owner = rooms.execute(command("ENTER", id, "private-owner-id", null));
        var member = rooms.execute(command("ENTER", id, "guest", null));
        String ownerGuest = (String) owner.data().get("guestId");
        String memberGuest = (String) member.data().get("guestId");

        var partialPerm = json.createObjectNode().put("memberCanControlPlayback", false);
        assertThat(rooms.execute(command("SET_ROOM_PERMISSIONS", id, "guest", null, false, partialPerm, null)).code())
                .isEqualTo("E4003");
        var permOk = rooms.execute(command("SET_ROOM_PERMISSIONS", id, "private-owner-id", null, false, partialPerm, null));
        assertThat(permOk.code()).isEqualTo("0000");
        assertThat(permOk.data()).containsEntry("everyoneCanOperatePlayer", "N");
        assertThat(permOk.data().get("permissions")).isEqualTo(Map.of(
                "memberCanControlPlayback", false, "memberCanManageQueue", true, "memberCanImportPlaylist", true));

        assertThat(rooms.execute(command("TRANSFER_OWNER", id, "private-owner-id", null, false, null, " ")).code())
                .isEqualTo("E4000");
        assertThat(rooms.execute(command("TRANSFER_OWNER", id, "private-owner-id", null, false, null, ownerGuest)).code())
                .isEqualTo("E4000");
        assertThat(rooms.execute(command("TRANSFER_OWNER", id, "private-owner-id", null, false, null, "missing")).code())
                .isEqualTo("E4004");

        var transferred = rooms.execute(command("TRANSFER_OWNER", id, "private-owner-id", null, false, null, memberGuest));
        assertThat(transferred.code()).isEqualTo("0000");
        assertThat(transferred.data()).containsEntry("iamOwner", "N").containsEntry("ownerGuestId", memberGuest);
        assertThat(rooms.execute(command("SET_ROOM_NAME", id, "private-owner-id", "denied")).code()).isEqualTo("E4003");
        assertThat(rooms.execute(command("SET_ROOM_NAME", id, "guest", "new-owner-ok")).code()).isEqualTo("0000");
    }

    @Test
    void leaveInvalidatesStaleSocketsAndDiffersBetweenTempAndPersistentRooms() throws Exception {
        // Temporary room: owner leaves -> hands over to first remaining member, closes leaver's stale sockets
        var tempId = create(false);
        rooms.execute(command("ENTER", tempId, "private-owner-id", null));
        rooms.execute(command("ENTER", tempId, "first-member", null));
        rooms.execute(command("ENTER", tempId, "second-member", null));

        var ownerTab1 = mockSocket();
        var ownerTab2 = mockSocket();
        var firstTab = mockSocket();
        channel.handleTextMessage(ownerTab1.session(), wsMessage("FIRST_SEND", tempId, "private-owner-id"));
        channel.handleTextMessage(ownerTab2.session(), wsMessage("FIRST_SEND", tempId, "private-owner-id"));
        channel.handleTextMessage(firstTab.session(), wsMessage("FIRST_SEND", tempId, "first-member"));
        assertThat(channel.awaitIdle(tempId, 5, TimeUnit.SECONDS)).isTrue();

        assertThat(channel.execute(command("LEAVE", tempId, "private-owner-id", null)).code()).isEqualTo("0000");
        assertThat(channel.awaitIdle(tempId, 5, TimeUnit.SECONDS)).isTrue();
        assertThat(ownerTab1.open()).isFalse();
        assertThat(ownerTab2.open()).isFalse();
        assertThat(firstTab.open()).isTrue();
        assertThat(channel.execute(command("SET_ROOM_NAME", tempId, "first-member", "by-first")).code()).isEqualTo("0000");
        assertThat(channel.awaitIdle(tempId, 5, TimeUnit.SECONDS)).isTrue();
        assertThat(ownerTab1.messages().stream().map(m -> m.path("responseType").asString()))
                .containsExactly("NEW_STATUS", "CHAT_HISTORY", "ROOM_NOTICE_HISTORY");

        // Defense-in-depth: even if membership is removed outside channel, WS HEARTBEAT closes the stale socket
        var secondTab = mockSocket();
        channel.handleTextMessage(secondTab.session(), wsMessage("FIRST_SEND", tempId, "second-member"));
        assertThat(channel.awaitIdle(tempId, 5, TimeUnit.SECONDS)).isTrue();
        assertThat(rooms.execute(command("LEAVE", tempId, "second-member", null)).code()).isEqualTo("0000");
        channel.handleTextMessage(secondTab.session(), wsMessage("HEARTBEAT", tempId, "second-member"));
        assertThat(channel.awaitIdle(tempId, 5, TimeUnit.SECONDS)).isTrue();
        assertThat(secondTab.open()).isFalse();
        assertThat(secondTab.messages().stream().noneMatch(m -> "HEARTBEAT".equals(m.path("responseType").asString())))
                .isTrue();

        // Persistent room: owner leaves -> ownership retained, member cannot rename
        var permId = create(true);
        rooms.execute(command("ENTER", permId, "private-owner-id", null));
        rooms.execute(command("ENTER", permId, "guest", null));
        assertThat(channel.execute(command("LEAVE", permId, "private-owner-id", null)).code()).isEqualTo("0000");
        assertThat(rooms.execute(command("SET_ROOM_NAME", permId, "guest", "hijack")).code()).isEqualTo("E4003");
        assertThat(rooms.execute(command("ENTER", permId, "private-owner-id", null)).data())
                .containsEntry("iamOwner", "Y");
    }

    @Test
    void deletePersistentRoomBroadcastsDeletedThenClosesAllSessionsAndBlocksFutureWrites() throws Exception {
        var tempId = create(false);
        rooms.execute(command("ENTER", tempId, "private-owner-id", null));
        assertThat(rooms.execute(command("DELETE_ROOM", tempId, "private-owner-id", null)).code()).isEqualTo("E4000");

        var permId = create(true);
        rooms.execute(command("ENTER", permId, "private-owner-id", null));
        rooms.execute(command("ENTER", permId, "guest", null));
        var ownerSock = mockSocket();
        var guestSock = mockSocket();
        channel.handleTextMessage(ownerSock.session(), wsMessage("FIRST_SEND", permId, "private-owner-id"));
        channel.handleTextMessage(guestSock.session(), wsMessage("FIRST_SEND", permId, "guest"));
        assertThat(channel.awaitIdle(permId, 5, TimeUnit.SECONDS)).isTrue();

        assertThat(channel.execute(command("DELETE_ROOM", permId, "guest", null)).code()).isEqualTo("E4003");
        assertThat(channel.execute(command("DELETE_ROOM", permId, "private-owner-id", null)).code()).isEqualTo("0000");
        assertThat(channel.awaitIdle(permId, 5, TimeUnit.SECONDS)).isTrue();
        assertThat(ownerSock.open()).isFalse();
        assertThat(guestSock.open()).isFalse();
        assertThat(ownerSock.messages().getLast().at("/roomInfo/deleted").asBoolean()).isTrue();
        assertThat(guestSock.messages().getLast().at("/roomInfo/deleted").asBoolean()).isTrue();

        assertThat(rooms.execute(command("DELETE_ROOM", permId, "private-owner-id", null)).code()).isEqualTo("0000");
        assertThat(rooms.execute(command("DELETE_ROOM", permId, "guest", null)).code()).isEqualTo("E4003");
        assertThat(rooms.execute(command("ENTER", permId, "private-owner-id", null)).code()).isEqualTo("E4004");
        assertThat(rooms.snapshot(permId, "private-owner-id")).isNull();
    }

    @Test
    void concurrentAutoAdvanceFromSameIndexAdvancesExactlyOnce() throws Exception {
        var id = createWithQueue(false);
        rooms.execute(command("ENTER", id, "private-owner-id", null));
        rooms.execute(command("ENTER", id, "guest", null));
        // B3 requires active playback before auto-advance; start index 0 and pass its playEpoch.
        media.execute(wsCommand(Map.of("operateType", "SET_QUEUE_INDEX", "roomId", id,
                "x-pt-local-id", "private-owner-id", "x-pt-stamp", 900L, "index", 0)));
        long activeEpoch = ((Number) rooms.snapshot(id, "private-owner-id").status().get("playEpoch")).longValue();

        var start = new CyclicBarrier(2);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var c1 = wsCommand(Map.of("operateType", "ADVANCE_QUEUE", "roomId", id,
                    "x-pt-local-id", "private-owner-id", "x-pt-stamp", 1000L,
                    "direction", "auto", "fromIndex", 0, "fromItemId", "t1", "playEpoch", activeEpoch));
            var c2 = wsCommand(Map.of("operateType", "ADVANCE_QUEUE", "roomId", id,
                    "x-pt-local-id", "guest", "x-pt-stamp", 1001L,
                    "direction", "auto", "fromIndex", 0, "fromItemId", "t1", "playEpoch", activeEpoch));
            Future<RoomMediaService.WsResult> f1 = workers.submit(() -> { start.await(5, TimeUnit.SECONDS); return media.execute(c1); });
            Future<RoomMediaService.WsResult> f2 = workers.submit(() -> { start.await(5, TimeUnit.SECONDS); return media.execute(c2); });
            var r1 = f1.get(5, TimeUnit.SECONDS);
            var r2 = f2.get(5, TimeUnit.SECONDS);

            int broadcastCount = (r1.broadcasts().isEmpty() ? 0 : 1) + (r2.broadcasts().isEmpty() ? 0 : 1);
            assertThat(broadcastCount).isEqualTo(1);
            var snapshot = rooms.snapshot(id, "private-owner-id");
            assertThat(snapshot.status()).containsEntry("currentIndex", 1).containsEntry("currentItemId", "t2");
        }
    }

    @Test
    void permissionSwitchesBlockMemberMediaCommandsWithoutMutatingState() {
        var id = createWithQueue(false);
        rooms.execute(command("ENTER", id, "private-owner-id", null));
        rooms.execute(command("ENTER", id, "guest", null));
        var lockAll = json.createObjectNode()
                .put("memberCanControlPlayback", false)
                .put("memberCanManageQueue", false)
                .put("memberCanImportPlaylist", false);
        assertThat(rooms.execute(command("SET_ROOM_PERMISSIONS", id, "private-owner-id", null, false, lockAll, null)).code())
                .isEqualTo("0000");

        int noticeCountBefore = rooms.snapshot(id, "private-owner-id").notices().size();
        var deniedPlay = media.execute(wsCommand(Map.of("operateType", "SET_PLAYER", "roomId", id,
                "x-pt-local-id", "guest", "x-pt-stamp", 2000L, "playStatus", "PLAYING", "speedRate", "1", "contentStamp", 500)));
        var deniedRemove = media.execute(wsCommand(Map.of("operateType", "QUEUE_REMOVE_ITEM", "roomId", id,
                "x-pt-local-id", "guest", "x-pt-stamp", 2001L, "itemId", "t2")));
        var deniedImport = media.execute(wsCommand(Map.of("operateType", "IMPORT_PLAYLIST", "roomId", id,
                "x-pt-local-id", "guest", "x-pt-stamp", 2002L, "link", "https://example.invalid/pl")));

        assertThat(deniedPlay.replyToSender()).containsEntry("responseType", "OPERATION_ERROR");
        assertThat(deniedRemove.replyToSender()).containsEntry("responseType", "OPERATION_ERROR");
        assertThat(deniedImport.replyToSender()).containsEntry("responseType", "OPERATION_ERROR");
        var snapshot = rooms.snapshot(id, "private-owner-id");
        assertThat(snapshot.status()).containsEntry("playStatus", "PAUSED").containsEntry("currentItemId", "t1");
        assertThat(snapshot.notices()).hasSize(noticeCountBefore);
    }

    @Test
    void deletePersistentRoomClearsChatAndQueueRecords() {
        var id = createWithQueue(true);
        rooms.execute(command("ENTER", id, "private-owner-id", null));
        for (int i = 1; i <= 5; i++) {
            var res = media.execute(wsCommand(Map.of("operateType", "CHAT_SEND", "roomId", id,
                    "x-pt-local-id", "private-owner-id", "x-pt-stamp", 3000L + i, "content", "hello-" + i)));
            assertThat(res.broadcasts()).hasSize(1);
        }
        var limited = media.execute(wsCommand(Map.of("operateType", "CHAT_SEND", "roomId", id,
                "x-pt-local-id", "private-owner-id", "x-pt-stamp", 3006L, "content", "too-fast")));
        assertThat(limited.replyToSender()).containsEntry("responseType", "OPERATION_ERROR");
        assertThat(rooms.snapshot(id, "private-owner-id").chatMessages()).hasSize(5);

        assertThat(rooms.execute(command("DELETE_ROOM", id, "private-owner-id", null)).code()).isEqualTo("0000");
        assertThat(db.sql("SELECT COUNT(*) FROM room_chat_messages WHERE room_id = ?").param(id).query(Integer.class).single()).isZero();
        assertThat(db.sql("SELECT COUNT(*) FROM room_queue_items WHERE room_id = ?").param(id).query(Integer.class).single()).isZero();
    }
}

package com.allcanlisten.room;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.allcanlisten.catalog.SessionService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

/**
 * 06c C3 standalone verification suite: bounded paginated catch-up (pageSize=2, backlog=5),
 * cross-page close events, duplicate hints, concurrent append during pagination, multi-room
 * fairness, and gap recovery (missing head, missing middle, empty page with higher watermark,
 * missing leave close / stale generation / logged-out session, and old-queue isolation).
 */
@SpringBootTest(properties = {
        "app.dj.scheduler-enabled=false",
        "app.redis.enabled=false",
        "app.sync.reconcile-interval-ms=3600000",
        "app.agent.mode=local"
})
class RoomEventPaginationAndGapRecoveryTest {
    @Autowired RoomService rooms;
    @Autowired RoomMediaService media;
    @Autowired RoomEventPublisher publisher;
    @Autowired SessionService sessions;
    @MockitoSpyBean RoomEventStore eventStore;
    @Autowired JdbcClient db;
    @Autowired JsonMapper json;

    private final List<RoomChannel> channelsToClose = new ArrayList<>();

    @AfterEach
    void tearDown() {
        reset(eventStore);
        for (RoomChannel ch : channelsToClose) {
            ch.shutdown();
        }
        channelsToClose.clear();
    }

    private RoomChannel newPagedChannel(int pageSize, int maxPagesPerTurn) {
        var cfg = new RoomStabilityConfig(
                64, 1_048_576, 4096, 33_554_432L,
                5_000L, 50L, 4, 256,
                1_800_000L, pageSize, maxPagesPerTurn, 5_000L, 256);
        RoomChannel ch = new RoomChannel(rooms, media, eventStore, publisher, json, sessions, new RoomSessionSender(cfg));
        channelsToClose.add(ch);
        return ch;
    }

    private RoomCommand cmd(String op, String roomId, String actor, Map<String, ?> extra) {
        var body = new HashMap<String, Object>(extra);
        body.put("operateType", op);
        if (roomId != null) body.put("roomId", roomId);
        body.put("x-pt-local-id", actor);
        body.putIfAbsent("x-pt-stamp", System.currentTimeMillis());
        body.putIfAbsent("nickName", actor);
        return json.convertValue(body, RoomCommand.class);
    }

    private Map<String, String> track(String key) {
        return Map.of("id", key, "title", "Track-" + key, "audioUrl", "https://example.invalid/" + key + ".mp3");
    }

    private String createRoomWithTracks(String owner, SessionService.AuthenticatedUser auth) {
        var data = Map.of("infoType", "podcast", "audioUrl", track("a").get("audioUrl"),
                "queue", Map.of("items", List.of(track("a"), track("b")), "currentIndex", 0));
        return (String) rooms.execute(cmd("CREATE", null, owner,
                Map.of("roomData", data, "roomName", "c3-init")), auth).data().get("roomId");
    }

    private record TestWs(
            WebSocketSession session,
            AtomicBoolean open,
            AtomicReference<CloseStatus> closeStatus,
            CopyOnWriteArrayList<JsonNode> messages,
            CountDownLatch closedLatch) {}

    private TestWs subscribe(RoomChannel ch, String roomId, String actor, String sessionToken) throws Exception {
        var session = mock(WebSocketSession.class);
        var open = new AtomicBoolean(true);
        var closeStatus = new AtomicReference<CloseStatus>();
        var messages = new CopyOnWriteArrayList<JsonNode>();
        var closedLatch = new CountDownLatch(1);
        when(session.getId()).thenReturn("ws-" + UUID.randomUUID());
        when(session.isOpen()).thenAnswer(inv -> open.get());
        when(session.getAttributes()).thenReturn(new ConcurrentHashMap<>());
        doAnswer(inv -> {
            messages.add(json.readTree(((TextMessage) inv.getArgument(0)).getPayload()));
            return null;
        }).when(session).sendMessage(any());
        doAnswer(inv -> {
            open.set(false);
            closeStatus.compareAndSet(null, inv.getArgument(0));
            closedLatch.countDown();
            return null;
        }).when(session).close(any(CloseStatus.class));

        Map<String, Object> firstFields = new HashMap<>();
        if (sessionToken != null) firstFields.put("sessionToken", sessionToken);
        ch.handleTextMessage(session, new TextMessage(json.writeValueAsString(cmd("FIRST_SEND", roomId, actor, firstFields))));
        assertThat(ch.awaitIdle(roomId, 5, SECONDS)).isTrue();
        assertThat(open.get()).isTrue();
        return new TestWs(session, open, closeStatus, messages, closedLatch);
    }

    @Test
    void pageSize2Backlog5HandlesCrossPageCloseDuplicateHintsAndBoundedReads() throws Exception {
        RoomChannel ch = newPagedChannel(2, 1);
        String owner = "p-own-" + UUID.randomUUID();
        String leaver = "p-lv-" + UUID.randomUUID();
        String stayer = "p-st-" + UUID.randomUUID();
        String roomId = createRoomWithTracks(owner, null);
        for (String actor : List.of(owner, leaver, stayer)) {
            assertThat(rooms.execute(cmd("ENTER", roomId, actor, Map.of())).code()).isEqualTo("0000");
        }

        TestWs leaverWs = subscribe(ch, roomId, leaver, null);
        TestWs stayerWs = subscribe(ch, roomId, stayer, null);
        int stayerInit = stayerWs.messages().size();

        // Build exactly 5 backlog events directly in DB:
        // +1 CHAT "m1", +2 CHAT "m2", +3 LEAVE(leaver) [close + notice], +4 CHAT "m3", +5 CHAT "m4"
        // (LEAVE emits 1 row carrying both closeClientId=leaver and ROOM_NOTICE -> total 5 rows!)
        assertThat(media.execute(cmd("CHAT_SEND", roomId, owner, Map.of("content", "m1"))).latestSeq()).isPositive();
        assertThat(media.execute(cmd("CHAT_SEND", roomId, owner, Map.of("content", "m2"))).latestSeq()).isPositive();
        assertThat(rooms.execute(cmd("LEAVE", roomId, leaver, Map.of())).latestSeq()).isPositive();
        assertThat(media.execute(cmd("CHAT_SEND", roomId, owner, Map.of("content", "m3"))).latestSeq()).isPositive();
        var last = media.execute(cmd("CHAT_SEND", roomId, owner, Map.of("content", "m4")));
        assertThat(last.latestSeq()).isPositive();

        List<Integer> observedPageSizes = new CopyOnWriteArrayList<>();
        doAnswer(inv -> {
            int limit = inv.getArgument(2);
            assertThat(limit).isEqualTo(2);
            RoomEventStore.EventPage page = (RoomEventStore.EventPage) inv.callRealMethod();
            observedPageSizes.add(page.events().size());
            assertThat(page.events().size()).isLessThanOrEqualTo(2);
            return page;
        }).when(eventStore).fetchPageAfter(eq(roomId), anyLong(), anyInt());

        // Trigger catch-up + duplicate hints concurrently
        ch.onRemoteHint(roomId, last.latestSeq());
        ch.onRemoteHint(roomId, last.latestSeq());
        ch.onRemoteHint(roomId, last.latestSeq() - 2);
        assertThat(ch.awaitIdle(roomId, 5, SECONDS)).isTrue();

        // Every read was bounded to <= 2 rows and required multiple pages for the 5-event backlog
        assertThat(observedPageSizes.size()).isGreaterThanOrEqualTo(3);

        // Leaver received m1, m2 (page 1), then was closed at seq +3 (page 2) and NEVER received m3 or m4!
        assertThat(leaverWs.closedLatch().await(3, SECONDS)).isTrue();
        assertThat(leaverWs.open().get()).isFalse();
        List<String> leaverChats = leaverWs.messages().stream()
                .filter(m -> "CHAT_MESSAGE".equals(m.path("responseType").asString()))
                .map(m -> m.at("/chatMessage/content").asString()).toList();
        assertThat(leaverChats).containsExactly("m1", "m2");

        // Stayer received m1, m2, leave notice, m3, m4 in strict order with zero duplicates
        assertThat(stayerWs.open().get()).isTrue();
        List<String> stayerChats = stayerWs.messages().subList(stayerInit, stayerWs.messages().size()).stream()
                .filter(m -> "CHAT_MESSAGE".equals(m.path("responseType").asString()))
                .map(m -> m.at("/chatMessage/content").asString()).toList();
        assertThat(stayerChats).containsExactly("m1", "m2", "m3", "m4");
        long leaveNotices = stayerWs.messages().subList(stayerInit, stayerWs.messages().size()).stream()
                .filter(m -> "ROOM_NOTICE".equals(m.path("responseType").asString())
                        && m.at("/roomNotice/content").asString().contains("离开房间"))
                .count();
        assertThat(leaveNotices).isEqualTo(1L);
    }

    @Test
    void concurrentAppendDuringPaginationDeliversAllInOrderWithNoFalseGap() throws Exception {
        RoomChannel ch = newPagedChannel(2, 1);
        String owner = "ca-own-" + UUID.randomUUID();
        String peer = "ca-pr-" + UUID.randomUUID();
        String roomId = createRoomWithTracks(owner, null);
        rooms.execute(cmd("ENTER", roomId, owner, Map.of()));
        rooms.execute(cmd("ENTER", roomId, peer, Map.of()));
        TestWs peerWs = subscribe(ch, roomId, peer, null);

        for (int i = 1; i <= 3; i++) {
            assertThat(rooms.execute(cmd("SET_ROOM_NAME", roomId, owner, Map.of("roomName", "n-" + i))).latestSeq()).isPositive();
        }

        AtomicBoolean appendedDuringPage1 = new AtomicBoolean(false);
        doAnswer(inv -> {
            RoomEventStore.EventPage page = (RoomEventStore.EventPage) inv.callRealMethod();
            if (appendedDuringPage1.compareAndSet(false, true)) {
                // Concurrently commit 2 more renames (4 more events) while page 1 is in flight!
                try (var pool = Executors.newSingleThreadExecutor()) {
                    pool.submit(() -> {
                        for (int k = 4; k <= 5; k++) {
                            assertThat(rooms.execute(cmd("SET_ROOM_NAME", roomId, owner, Map.of("roomName", "n-" + k))).latestSeq()).isPositive();
                        }
                    }).get(5, SECONDS);
                }
            }
            return page;
        }).when(eventStore).fetchPageAfter(eq(roomId), anyLong(), anyInt());

        ch.reconcileActiveRooms();
        assertThat(ch.awaitIdle(roomId, 5, SECONDS)).isTrue();
        assertThat(appendedDuringPage1.get()).isTrue();

        // Catch up any trailing events added after initial watermark
        ch.reconcileActiveRooms();
        assertThat(ch.awaitIdle(roomId, 5, SECONDS)).isTrue();

        List<String> names = peerWs.messages().stream()
                .filter(m -> "ROOM_INFO".equals(m.path("responseType").asString()))
                .map(m -> m.at("/roomInfo/roomName").asString()).toList();
        assertThat(names).containsExactly("n-1", "n-2", "n-3", "n-4", "n-5");
        // No unnecessary snapshot resync (still only the 1 initial NEW_STATUS)
        long snapshotCount = peerWs.messages().stream()
                .filter(m -> "NEW_STATUS".equals(m.path("responseType").asString())).count();
        assertThat(snapshotCount).isEqualTo(1L);
    }

    @Test
    void secondActiveRoomDoesNotWaitForFirstRoomsPaginatedBacklogToClear() throws Exception {
        RoomChannel ch = newPagedChannel(2, 1);
        String o1 = "fair-o1-" + UUID.randomUUID();
        String p1 = "fair-p1-" + UUID.randomUUID();
        String o2 = "fair-o2-" + UUID.randomUUID();
        String p2 = "fair-p2-" + UUID.randomUUID();
        String room1 = createRoomWithTracks(o1, null);
        String room2 = createRoomWithTracks(o2, null);
        rooms.execute(cmd("ENTER", room1, o1, Map.of()));
        rooms.execute(cmd("ENTER", room1, p1, Map.of()));
        rooms.execute(cmd("ENTER", room2, o2, Map.of()));
        rooms.execute(cmd("ENTER", room2, p2, Map.of()));

        TestWs ws1 = subscribe(ch, room1, p1, null);
        TestWs ws2 = subscribe(ch, room2, p2, null);

        for (int i = 1; i <= 6; i++) {
            assertThat(rooms.execute(cmd("SET_ROOM_NAME", room1, o1, Map.of("roomName", "r1-" + i))).latestSeq()).isPositive();
        }
        var r2Ev = rooms.execute(cmd("SET_ROOM_NAME", room2, o2, Map.of("roomName", "r2-fast")));

        // Pause room1 on its 2nd page fetch (continuation) while room2 runs freely!
        AtomicInteger r1FetchCalls = new AtomicInteger(0);
        CountDownLatch r1PausedOnPage2 = new CountDownLatch(1);
        CountDownLatch releaseR1 = new CountDownLatch(1);
        doAnswer(inv -> {
            if (r1FetchCalls.incrementAndGet() == 2) {
                r1PausedOnPage2.countDown();
                assertThat(releaseR1.await(8, SECONDS)).isTrue();
            }
            return inv.callRealMethod();
        }).when(eventStore).fetchPageAfter(eq(room1), anyLong(), anyInt());

        try {
            // Start room1 catch-up: processes page 1 (2 events) and yields to continuation, which blocks on page 2
            ch.catchUpRoom(room1);
            assertThat(r1PausedOnPage2.await(3, SECONDS)).isTrue();

            // Room2 catches up immediately without waiting for room1's remaining backlog!
            ch.onRemoteHint(room2, r2Ev.latestSeq());
            assertThat(ch.awaitIdle(room2, 2, SECONDS)).isTrue();
            assertThat(ws2.messages().stream()
                    .filter(m -> "ROOM_INFO".equals(m.path("responseType").asString()))
                    .map(m -> m.at("/roomInfo/roomName").asString()))
                    .containsExactly("r2-fast");
        } finally {
            releaseR1.countDown();
        }

        assertThat(ch.awaitIdle(room1, 5, SECONDS)).isTrue();
        List<String> r1Names = ws1.messages().stream()
                .filter(m -> "ROOM_INFO".equals(m.path("responseType").asString()))
                .map(m -> m.at("/roomInfo/roomName").asString()).toList();
        assertThat(r1Names).containsExactly("r1-1", "r1-2", "r1-3", "r1-4", "r1-5", "r1-6");
    }

    @Test
    void missingHeadGapRecoversCurrentQueuePermissionsPlayEpochAndProgressViaSnapshot() throws Exception {
        RoomChannel ch = newPagedChannel(2, 2);
        String owner = "mh-own-" + UUID.randomUUID();
        String gappedPeer = "mh-gap-" + UUID.randomUUID();
        String freshPeer = "mh-ok-" + UUID.randomUUID();
        String roomId = createRoomWithTracks(owner, null);
        for (String a : List.of(owner, gappedPeer, freshPeer)) {
            rooms.execute(cmd("ENTER", roomId, a, Map.of()));
        }

        TestWs gappedWs = subscribe(ch, roomId, gappedPeer, null);
        long cursorBefore = ch.sender().enqueuedSeq(gappedWs.session());

        // Commit state mutations: append track c, restrict permissions, switch to index 2 (playEpoch advances), set progress
        assertThat(media.execute(cmd("APPEND_QUEUE", roomId, owner, Map.of("items", List.of(track("c"))))).latestSeq()).isPositive();
        assertThat(rooms.execute(cmd("SET_ROOM_PERMISSIONS", roomId, owner,
                Map.of("permissions", Map.of("memberCanControlPlayback", false, "memberCanManageQueue", false)))).code()).isEqualTo("0000");
        assertThat(media.execute(cmd("SET_QUEUE_INDEX", roomId, owner, Map.of("index", 2))).latestSeq()).isPositive();
        var progressRes = media.execute(cmd("SET_PLAYER", roomId, owner,
                Map.of("playStatus", "PLAYING", "speedRate", "1.2", "contentStamp", 12345,
                        "x-pt-stamp", System.currentTimeMillis() + 500L)));
        assertThat(progressRes.latestSeq()).isPositive();
        long beforeLastSeq = progressRes.latestSeq();

        var finalRename = rooms.execute(cmd("SET_ROOM_NAME", roomId, owner, Map.of("roomName", "after-head-gap")));
        long watermark = finalRename.latestSeq();

        // Delete head events in temporary test DB (cursorBefore < seq <= beforeLastSeq), keeping finalRename rows!
        int deleted = db.sql("DELETE FROM room_events WHERE room_id = ? AND seq > ? AND seq <= ?")
                .params(roomId, cursorBefore, beforeLastSeq).update();
        assertThat(deleted).isGreaterThan(0);

        // Subscribe freshPeer at watermark AFTER head deletion: freshPeer has NO gap while gappedPeer hits the missing-head gap!
        TestWs freshWs = subscribe(ch, roomId, freshPeer, null);
        ch.onRemoteHint(roomId, watermark);
        assertThat(ch.awaitIdle(roomId, 5, SECONDS)).isTrue();

        // Gapped peer recovered full authoritative state via snapshot (NOT jumping cursor past missing events)
        List<JsonNode> gappedStatuses = gappedWs.messages().stream()
                .filter(m -> "NEW_STATUS".equals(m.path("responseType").asString())).toList();
        assertThat(gappedStatuses).hasSize(2); // initial + resync snapshot
        JsonNode recovered = gappedStatuses.getLast().get("roomStatus");
        assertThat(recovered.path("roomName").asString()).isEqualTo("after-head-gap");
        assertThat(recovered.path("currentItemId").asString()).isEqualTo("c");
        assertThat(recovered.at("/queue/items").size()).isEqualTo(3);
        assertThat(recovered.path("playEpoch").asLong()).isGreaterThan(1L);
        assertThat(recovered.path("playStatus").asString()).isEqualTo("PLAYING");
        assertThat(recovered.path("contentStamp").asLong()).isEqualTo(12345L);
        assertThat(recovered.at("/permissions/memberCanControlPlayback").asBoolean()).isFalse();
        assertThat(ch.sender().enqueuedSeq(gappedWs.session())).isEqualTo(watermark);

        // Non-gapped fresh peer did NOT trigger a redundant snapshot reload!
        long freshStatusCount = freshWs.messages().stream()
                .filter(m -> "NEW_STATUS".equals(m.path("responseType").asString())).count();
        assertThat(freshStatusCount).isEqualTo(1L);

        // Subsequent incremental event after recovery is delivered normally to both peers
        var followUp = rooms.execute(cmd("SET_ROOM_NAME", roomId, owner, Map.of("roomName", "post-recovery")));
        ch.onRemoteHint(roomId, followUp.latestSeq());
        assertThat(ch.awaitIdle(roomId, 5, SECONDS)).isTrue();
        assertThat(gappedWs.messages().stream()
                .filter(m -> "ROOM_INFO".equals(m.path("responseType").asString()))
                .map(m -> m.at("/roomInfo/roomName").asString()))
                .containsExactly("post-recovery");
        assertThat(freshWs.messages().stream()
                .filter(m -> "ROOM_INFO".equals(m.path("responseType").asString()))
                .map(m -> m.at("/roomInfo/roomName").asString()))
                .containsExactly("post-recovery");
    }

    @Test
    void missingMiddleGapDeliversContinuousPrefixThenRecoversViaSnapshot() throws Exception {
        RoomChannel ch = newPagedChannel(2, 2);
        String owner = "mm-own-" + UUID.randomUUID();
        String peer = "mm-pr-" + UUID.randomUUID();
        String roomId = createRoomWithTracks(owner, null);
        rooms.execute(cmd("ENTER", roomId, owner, Map.of()));
        rooms.execute(cmd("ENTER", roomId, peer, Map.of()));
        TestWs peerWs = subscribe(ch, roomId, peer, null);
        long base = ch.sender().enqueuedSeq(peerWs.session());

        for (int i = 1; i <= 5; i++) {
            assertThat(media.execute(cmd("CHAT_SEND", roomId, owner, Map.of("content", "mid-" + i))).latestSeq())
                    .isEqualTo(base + i);
        }
        // Delete ONLY middle event (base + 3) in temp DB
        assertThat(db.sql("DELETE FROM room_events WHERE room_id = ? AND seq = ?")
                .params(roomId, base + 3).update()).isEqualTo(1);

        ch.onRemoteHint(roomId, base + 5);
        assertThat(ch.awaitIdle(roomId, 5, SECONDS)).isTrue();

        // Prefix mid-1, mid-2 delivered incrementally, then gap at base+3 triggered snapshot with CHAT_HISTORY containing all 5
        List<JsonNode> chatHistories = peerWs.messages().stream()
                .filter(m -> "CHAT_HISTORY".equals(m.path("responseType").asString())).toList();
        assertThat(chatHistories).hasSize(2);
        List<String> recoveredHistory = new ArrayList<>();
        for (JsonNode n : chatHistories.getLast().get("chatMessages")) {
            recoveredHistory.add(n.path("content").asString());
        }
        assertThat(recoveredHistory).containsExactly("mid-1", "mid-2", "mid-3", "mid-4", "mid-5");
        assertThat(ch.sender().enqueuedSeq(peerWs.session())).isEqualTo(base + 5);
    }

    @Test
    void emptyPageWithHigherWatermarkTriggersSnapshotRecovery() throws Exception {
        RoomChannel ch = newPagedChannel(2, 2);
        String owner = "ep-own-" + UUID.randomUUID();
        String peer = "ep-pr-" + UUID.randomUUID();
        String roomId = createRoomWithTracks(owner, null);
        rooms.execute(cmd("ENTER", roomId, owner, Map.of()));
        rooms.execute(cmd("ENTER", roomId, peer, Map.of()));
        TestWs peerWs = subscribe(ch, roomId, peer, null);
        long base = ch.sender().enqueuedSeq(peerWs.session());

        var r1 = rooms.execute(cmd("SET_ROOM_NAME", roomId, owner, Map.of("roomName", "purged-name")));
        long watermark = r1.latestSeq();
        // Delete ALL room_events after base so fetchPageAfter returns empty list while rooms.event_seq == watermark
        assertThat(db.sql("DELETE FROM room_events WHERE room_id = ? AND seq > ?")
                .params(roomId, base).update()).isGreaterThan(0);

        ch.onRemoteHint(roomId, watermark);
        assertThat(ch.awaitIdle(roomId, 5, SECONDS)).isTrue();

        List<JsonNode> statuses = peerWs.messages().stream()
                .filter(m -> "NEW_STATUS".equals(m.path("responseType").asString())).toList();
        assertThat(statuses).hasSize(2);
        assertThat(statuses.getLast().at("/roomStatus/roomName").asString()).isEqualTo("purged-name");
        assertThat(ch.sender().enqueuedSeq(peerWs.session())).isEqualTo(watermark);
    }

    @Test
    void missingLeaveCloseEventStaleGenerationAndLoggedOutSessionReceiveNoSnapshotAndClose() throws Exception {
        RoomChannel ch = newPagedChannel(2, 2);
        String ownerLegacy = "inv-own-" + UUID.randomUUID();
        String leaverLegacy = "inv-lv-" + UUID.randomUUID();
        String reenterLegacy = "inv-re-" + UUID.randomUUID();
        String logoutLegacy = "inv-lo-" + UUID.randomUUID();

        var ownerIssued = sessions.issueSession("owner", ownerLegacy);
        var logoutIssued = sessions.issueSession("logout-user", logoutLegacy);
        var ownerAuth = sessions.authenticate("Bearer " + ownerIssued.token());
        var logoutAuth = sessions.authenticate("Bearer " + logoutIssued.token());

        String roomId = createRoomWithTracks(ownerLegacy, ownerAuth);
        rooms.execute(cmd("ENTER", roomId, ownerLegacy, Map.of()), ownerAuth);
        rooms.execute(cmd("ENTER", roomId, leaverLegacy, Map.of()));
        rooms.execute(cmd("ENTER", roomId, reenterLegacy, Map.of()));
        rooms.execute(cmd("ENTER", roomId, logoutLegacy, Map.of()), logoutAuth);

        TestWs leaverWs = subscribe(ch, roomId, leaverLegacy, null);
        TestWs oldReenterWs = subscribe(ch, roomId, reenterLegacy, null);
        TestWs logoutWs = subscribe(ch, roomId, logoutLegacy, logoutIssued.token());
        long baseSeq = rooms.snapshot(roomId, ownerLegacy).eventSeq();

        // 1. leaver leaves; 2. reenter leaves AND re-enters (new generation); 3. logout user logs out
        assertThat(rooms.execute(cmd("LEAVE", roomId, leaverLegacy, Map.of())).code()).isEqualTo("0000");
        assertThat(rooms.execute(cmd("LEAVE", roomId, reenterLegacy, Map.of())).code()).isEqualTo("0000");
        assertThat(rooms.execute(cmd("ENTER", roomId, reenterLegacy, Map.of())).code()).isEqualTo("0000");
        sessions.logout(logoutAuth);

        // Delete ALL events after baseSeq BEFORE subscribing freshReenterWs (so every LEAVE close event is missing!)
        long watermark = rooms.snapshot(roomId, ownerLegacy).eventSeq();
        assertThat(db.sql("DELETE FROM room_events WHERE room_id = ? AND seq > ?")
                .params(roomId, baseSeq).update()).isGreaterThan(0);

        TestWs freshReenterWs = subscribe(ch, roomId, reenterLegacy, null);
        ch.onRemoteHint(roomId, watermark);
        assertThat(ch.awaitIdle(roomId, 5, SECONDS)).isTrue();

        // All 3 invalidated sockets MUST be closed with POLICY_VIOLATION and receive ZERO new snapshot!
        for (TestWs invalidWs : List.of(leaverWs, oldReenterWs, logoutWs)) {
            assertThat(invalidWs.closedLatch().await(3, SECONDS)).isTrue();
            assertThat(invalidWs.open().get()).isFalse();
            assertThat(invalidWs.closeStatus().get().getCode()).isEqualTo(CloseStatus.POLICY_VIOLATION.getCode());
            long statusCount = invalidWs.messages().stream()
                    .filter(m -> "NEW_STATUS".equals(m.path("responseType").asString())).count();
            assertThat(statusCount).isEqualTo(1L); // Only the initial snapshot before invalidation!
        }

        // Valid re-entered generation socket remains open!
        assertThat(freshReenterWs.open().get()).isTrue();
    }

    @Test
    void resyncIsolatesOldQueueSoStaleQueuedFramesCannotOverwriteFreshSnapshot() throws Exception {
        RoomChannel ch = newPagedChannel(2, 2);
        String owner = "iso-own-" + UUID.randomUUID();
        String peer = "iso-pr-" + UUID.randomUUID();
        String roomId = createRoomWithTracks(owner, null);
        rooms.execute(cmd("ENTER", roomId, owner, Map.of()));
        rooms.execute(cmd("ENTER", roomId, peer, Map.of()));

        TestWs peerWs = subscribe(ch, roomId, peer, null);
        CountDownLatch inFlight = new CountDownLatch(1);
        CountDownLatch releaseSend = new CountDownLatch(1);
        AtomicBoolean pausedOnce = new AtomicBoolean(false);
        doAnswer(inv -> {
            TextMessage m = inv.getArgument(0);
            if (pausedOnce.compareAndSet(false, true)) {
                inFlight.countDown();
                assertThat(releaseSend.await(5, SECONDS)).isTrue();
            }
            peerWs.messages().add(json.readTree(m.getPayload()));
            return null;
        }).when(peerWs.session()).sendMessage(any());

        // Trigger rename "stale-1" (2 rows: seq+1 starts in-flight, seq+2 sits queued!)
        var r1 = rooms.execute(cmd("SET_ROOM_NAME", roomId, owner, Map.of("roomName", "stale-1")));
        ch.onRemoteHint(roomId, r1.latestSeq());
        assertThat(inFlight.await(3, SECONDS)).isTrue();

        // Commit "stale-2" and "fresh-final", then delete "stale-2" rows to force gap recovery while stale-1's 2nd frame is queued!
        var r2 = rooms.execute(cmd("SET_ROOM_NAME", roomId, owner, Map.of("roomName", "stale-2")));
        var r3 = rooms.execute(cmd("SET_ROOM_NAME", roomId, owner, Map.of("roomName", "fresh-final")));
        assertThat(db.sql("DELETE FROM room_events WHERE room_id = ? AND seq > ? AND seq <= ?")
                .params(roomId, r1.latestSeq(), r2.latestSeq()).update()).isGreaterThan(0);

        // Trigger gap recovery while r1's first frame is paused: beginResync must discard queued frame(s) of stale-1
        // and enqueue the fresh snapshot for "fresh-final" AFTER the in-flight frame finishes!
        ch.onRemoteHint(roomId, r3.latestSeq());
        releaseSend.countDown();
        assertThat(ch.awaitIdle(roomId, 5, SECONDS)).isTrue();

        // The last NEW_STATUS received must be "fresh-final" and the discarded stale-1 notice must NOT appear after it!
        List<JsonNode> msgs = peerWs.messages();
        int lastSnapshotIdx = -1;
        for (int i = 0; i < msgs.size(); i++) {
            if ("NEW_STATUS".equals(msgs.get(i).path("responseType").asString())) {
                lastSnapshotIdx = i;
            }
        }
        assertThat(lastSnapshotIdx).isGreaterThan(0);
        assertThat(msgs.get(lastSnapshotIdx).at("/roomStatus/roomName").asString()).isEqualTo("fresh-final");
        // No stale-1 or stale-2 ROOM_INFO/ROOM_NOTICE may appear AFTER the fresh snapshot
        for (int i = lastSnapshotIdx + 1; i < msgs.size(); i++) {
            String type = msgs.get(i).path("responseType").asString();
            assertThat(type).isNotEqualTo("ROOM_INFO");
            assertThat(type).isNotEqualTo("ROOM_NOTICE");
        }
    }
}

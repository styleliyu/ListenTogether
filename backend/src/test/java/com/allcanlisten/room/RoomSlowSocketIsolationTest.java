package com.allcanlisten.room;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 06c C1 standalone verification suite: slow-socket isolation, bounded per-connection
 * and global backpressure, send timeout reclamation, executor saturation, in-flight vs
 * enqueued cursor separation, generation invalidation, and DELETE_ROOM ordering.
 */
@SpringBootTest(properties = {
        "app.dj.scheduler-enabled=false",
        "app.redis.enabled=false",
        "app.sync.reconcile-interval-ms=3600000",
        "app.agent.mode=local"
})
class RoomSlowSocketIsolationTest {
    @Autowired RoomService rooms;
    @Autowired RoomMediaService media;
    @Autowired RoomEventStore eventStore;
    @Autowired RoomEventPublisher publisher;
    @Autowired JsonMapper json;

    private final List<RoomChannel> channelsToClose = new ArrayList<>();

    @AfterEach
    void tearDown() {
        for (RoomChannel ch : channelsToClose) {
            ch.shutdown();
        }
        channelsToClose.clear();
    }

    private RoomChannel newChannel(RoomStabilityConfig cfg) {
        RoomChannel ch = new RoomChannel(rooms, media, eventStore, publisher, json, null, new RoomSessionSender(cfg));
        channelsToClose.add(ch);
        return ch;
    }

    private RoomCommand cmd(String op, String roomId, String actor, Map<String, ?> extra) {
        var body = new HashMap<String, Object>(extra);
        body.put("operateType", op);
        if (roomId != null) body.put("roomId", roomId);
        body.put("x-pt-local-id", actor);
        body.put("x-pt-stamp", System.currentTimeMillis());
        body.putIfAbsent("nickName", actor);
        return json.convertValue(body, RoomCommand.class);
    }

    private String createRoom(String owner, boolean persistent) {
        var data = Map.of("infoType", "podcast", "audioUrl", "https://example.invalid/c1.mp3");
        return (String) rooms.execute(cmd("CREATE", null, owner,
                Map.of("roomData", data, "roomName", "c1-init", "isPersistent", persistent))).data().get("roomId");
    }

    private record TestSocket(
            WebSocketSession session,
            AtomicBoolean open,
            AtomicReference<CloseStatus> closeStatus,
            CopyOnWriteArrayList<JsonNode> messages,
            CountDownLatch closedLatch) {}

    private TestSocket mockSocket() throws Exception {
        var session = mock(WebSocketSession.class);
        var open = new AtomicBoolean(true);
        var closeStatus = new AtomicReference<CloseStatus>();
        var messages = new CopyOnWriteArrayList<JsonNode>();
        var closedLatch = new CountDownLatch(1);
        when(session.getId()).thenReturn("ws-" + UUID.randomUUID());
        when(session.isOpen()).thenAnswer(inv -> open.get());
        when(session.getAttributes()).thenReturn(new ConcurrentHashMap<>());
        doAnswer(inv -> {
            TextMessage msg = inv.getArgument(0);
            messages.add(json.readTree(msg.getPayload()));
            return null;
        }).when(session).sendMessage(any());
        doAnswer(inv -> {
            CloseStatus st = inv.getArgument(0);
            open.set(false);
            closeStatus.compareAndSet(null, st);
            closedLatch.countDown();
            return null;
        }).when(session).close(any(CloseStatus.class));
        return new TestSocket(session, open, closeStatus, messages, closedLatch);
    }

    private TestSocket subscribe(RoomChannel ch, String roomId, String actor) throws Exception {
        TestSocket sock = mockSocket();
        ch.handleTextMessage(sock.session(), new TextMessage(json.writeValueAsString(cmd("FIRST_SEND", roomId, actor, Map.of()))));
        assertThat(ch.awaitIdle(roomId, 5, SECONDS)).isTrue();
        assertThat(sock.open().get()).isTrue();
        return sock;
    }

    @Test
    void slowSocketDoesNotBlockHeartbeatNormalPeerOrSpectatorRoom() throws Exception {
        RoomChannel ch = newChannel(RoomStabilityConfig.defaults());
        String owner = "own-" + UUID.randomUUID();
        String slowPeer = "slow-" + UUID.randomUUID();
        String fastPeer = "fast-" + UUID.randomUUID();
        String specOwner = "spec-" + UUID.randomUUID();

        String roomId = createRoom(owner, false);
        String specRoomId = createRoom(specOwner, false);
        for (String actor : List.of(owner, slowPeer, fastPeer)) {
            assertThat(rooms.execute(cmd("ENTER", roomId, actor, Map.of())).code()).isEqualTo("0000");
        }
        assertThat(rooms.execute(cmd("ENTER", specRoomId, specOwner, Map.of())).code()).isEqualTo("0000");

        TestSocket slow = subscribe(ch, roomId, slowPeer);
        TestSocket fast = subscribe(ch, roomId, fastPeer);
        TestSocket spectator = subscribe(ch, specRoomId, specOwner);
        int specInitial = spectator.messages().size();

        CountDownLatch slowEnteredSend = new CountDownLatch(1);
        CountDownLatch slowRelease = new CountDownLatch(1);
        doAnswer(inv -> {
            slowEnteredSend.countDown();
            assertThat(slowRelease.await(8, SECONDS)).isTrue();
            return null;
        }).when(slow.session()).sendMessage(any());

        try (var pool = Executors.newFixedThreadPool(2)) {
            var rename = pool.submit(() -> ch.execute(cmd("SET_ROOM_NAME", roomId, owner, Map.of("roomName", "updated"))));
            try {
                assertThat(slowEnteredSend.await(5, SECONDS)).isTrue();
                // Same-room heartbeat completes well under 1s while slow socket is still suspended
                var hb = pool.submit(() -> ch.execute(cmd("HEARTBEAT", roomId, owner, Map.of())));
                assertThat(hb.get(1, SECONDS).code()).isEqualTo("0000");

                // Normal peer in the same room receives the rename while slow peer is still stalled
                assertThat(ch.sender().awaitSessionIdle(fast.session(), 3, SECONDS)).isTrue();
                assertThat(fast.messages().stream()
                        .filter(m -> "ROOM_INFO".equals(m.path("responseType").asString()))
                        .map(m -> m.at("/roomInfo/roomName").asString()))
                        .contains("updated");

                // Spectator room receives zero events
                assertThat(spectator.messages()).hasSize(specInitial);
            } finally {
                slowRelease.countDown();
                assertThat(rename.get(5, SECONDS).code()).isEqualTo("0000");
            }
        }
    }

    @Test
    void perConnectionQueueOverflowDetachesSlowClientAndReclaimsResources() throws Exception {
        var cfg = new RoomStabilityConfig(
                3, 1_048_576, 4096, 33_554_432L,
                5_000L, 50L, 4, 256,
                1_800_000L, 32, 4, 100L, 256);
        RoomChannel ch = newChannel(cfg);

        String owner = "own-" + UUID.randomUUID();
        String slowId = "slow-" + UUID.randomUUID();
        String fastId = "fast-" + UUID.randomUUID();
        String roomId = createRoom(owner, false);
        for (String actor : List.of(owner, slowId, fastId)) {
            assertThat(rooms.execute(cmd("ENTER", roomId, actor, Map.of())).code()).isEqualTo("0000");
        }

        TestSocket slow = subscribe(ch, roomId, slowId);
        TestSocket fast = subscribe(ch, roomId, fastId);

        CountDownLatch slowStarted = new CountDownLatch(1);
        CountDownLatch neverReleased = new CountDownLatch(1);
        doAnswer(inv -> {
            slowStarted.countDown();
            neverReleased.await();
            return null;
        }).when(slow.session()).sendMessage(any());

        // Trigger first event (inFlight=1, queued=1 -> 2 pending); next rename pushes past cap=3 -> overflow!
        assertThat(ch.execute(cmd("SET_ROOM_NAME", roomId, owner, Map.of("roomName", "r1"))).code()).isEqualTo("0000");
        assertThat(slowStarted.await(5, SECONDS)).isTrue();
        assertThat(ch.execute(cmd("SET_ROOM_NAME", roomId, owner, Map.of("roomName", "r2"))).code()).isEqualTo("0000");

        assertThat(slow.closedLatch().await(5, SECONDS)).isTrue();
        assertThat(slow.closeStatus().get().getCode()).isEqualTo(RoomSessionSender.CLOSE_SLOW_CONSUMER.getCode());
        assertThat(ch.subscriberCount(roomId)).isEqualTo(1);
        assertThat(ch.awaitIdle(roomId, 5, SECONDS)).isTrue();
        assertThat(ch.sender().globalPendingMessages()).isZero();
        assertThat(ch.sender().globalPendingBytes()).isZero();

        // Fast peer stayed healthy and received both renames in order
        assertThat(fast.open().get()).isTrue();
        assertThat(fast.messages().stream()
                .filter(m -> "ROOM_INFO".equals(m.path("responseType").asString()))
                .map(m -> m.at("/roomInfo/roomName").asString()))
                .containsExactly("r1", "r2");
    }

    @Test
    void byteBudgetAllowsLegalLargeSnapshotAndRejectsOversizedSlowBacklog() throws Exception {
        // Default 1 MiB per-connection budget must accommodate a legal ~150 KiB snapshot
        RoomChannel defaultCh = newChannel(RoomStabilityConfig.defaults());
        String owner = "own-" + UUID.randomUUID();
        List<Map<String, String>> largeQueue = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            largeQueue.add(Map.of(
                    "id", "track-" + i,
                    "title", "Large Snapshot Track Title Number " + i + " - " + "x".repeat(120),
                    "artist", "Artist " + i,
                    "audioUrl", "https://example.invalid/audio/track-" + i + ".mp3"));
        }
        var data = Map.of("infoType", "podcast", "audioUrl", "https://example.invalid/audio/track-0.mp3",
                "queue", Map.of("items", largeQueue, "currentIndex", 0));
        String largeRoomId = (String) rooms.execute(cmd("CREATE", null, owner,
                Map.of("roomData", data, "roomName", "large-snap"))).data().get("roomId");
        assertThat(rooms.execute(cmd("ENTER", largeRoomId, owner, Map.of())).code()).isEqualTo("0000");

        TestSocket largeSnapSock = subscribe(defaultCh, largeRoomId, owner);
        assertThat(largeSnapSock.open().get()).isTrue();
        assertThat(largeSnapSock.messages()).hasSize(3);
        assertThat(largeSnapSock.messages().getFirst().at("/roomStatus/queue/items").size()).isEqualTo(300);

        // Tight byte budget (1024 bytes) detaches slow client once queued bytes exceed cap
        var tightByteCfg = new RoomStabilityConfig(
                64, 1024, 4096, 33_554_432L,
                5_000L, 50L, 4, 256,
                1_800_000L, 32, 4, 100L, 256);
        RoomChannel tightCh = newChannel(tightByteCfg);
        String bOwner = "bown-" + UUID.randomUUID();
        String bSlow = "bslow-" + UUID.randomUUID();
        String bRoom = createRoom(bOwner, false);
        assertThat(rooms.execute(cmd("ENTER", bRoom, bOwner, Map.of())).code()).isEqualTo("0000");
        assertThat(rooms.execute(cmd("ENTER", bRoom, bSlow, Map.of())).code()).isEqualTo("0000");
        TestSocket slow = subscribe(tightCh, bRoom, bSlow);

        CountDownLatch blocked = new CountDownLatch(1);
        CountDownLatch hold = new CountDownLatch(1);
        doAnswer(inv -> {
            blocked.countDown();
            hold.await();
            return null;
        }).when(slow.session()).sendMessage(any());

        for (int i = 0; i < 6; i++) {
            tightCh.execute(cmd("SET_ROOM_NAME", bRoom, bOwner, Map.of("roomName", "byte-overflow-" + i)));
        }
        assertThat(blocked.await(5, SECONDS)).isTrue();
        assertThat(slow.closedLatch().await(5, SECONDS)).isTrue();
        assertThat(slow.closeStatus().get().getCode()).isEqualTo(RoomSessionSender.CLOSE_SLOW_CONSUMER.getCode());
        assertThat(tightCh.awaitIdle(bRoom, 5, SECONDS)).isTrue();
        assertThat(tightCh.sender().globalPendingBytes()).isZero();
    }

    @Test
    void permanentlyBlockedWriteTimesOutReclaimsResourcesAndFreesWorker() throws Exception {
        // Single writer thread with short 150ms send timeout: a permanently blocked write must
        // time out, reclaim subscriber/global budgets, and free the sole worker for another peer!
        var cfg = new RoomStabilityConfig(
                64, 1_048_576, 4096, 33_554_432L,
                150L, 50L, 1, 64,
                1_800_000L, 32, 4, 100L, 256);
        RoomChannel ch = newChannel(cfg);

        String owner = "own-" + UUID.randomUUID();
        String stuckId = "stuck-" + UUID.randomUUID();
        String healthyId = "ok-" + UUID.randomUUID();
        String roomId = createRoom(owner, false);
        for (String actor : List.of(owner, stuckId, healthyId)) {
            assertThat(rooms.execute(cmd("ENTER", roomId, actor, Map.of())).code()).isEqualTo("0000");
        }

        TestSocket stuck = subscribe(ch, roomId, stuckId);
        CountDownLatch stuckEntered = new CountDownLatch(1);
        CountDownLatch forever = new CountDownLatch(1);
        doAnswer(inv -> {
            stuckEntered.countDown();
            forever.await(); // Never released — only watchdog interrupt/close can free it
            return null;
        }).when(stuck.session()).sendMessage(any());

        assertThat(ch.execute(cmd("SET_ROOM_NAME", roomId, owner, Map.of("roomName", "trigger-timeout"))).code())
                .isEqualTo("0000");
        assertThat(stuckEntered.await(3, SECONDS)).isTrue();

        // Watchdog fires after ~150ms: closes stuck socket with 4008 SEND_TIMEOUT, removes subscriber, frees global budgets
        assertThat(stuck.closedLatch().await(3, SECONDS)).isTrue();
        assertThat(stuck.closeStatus().get().getCode()).isEqualTo(RoomSessionSender.CLOSE_SEND_TIMEOUT.getCode());
        assertThat(stuck.closeStatus().get().getReason()).isEqualTo("SEND_TIMEOUT");
        assertThat(ch.subscriberCount(roomId)).isZero();
        assertThat(ch.awaitIdle(roomId, 3, SECONDS)).isTrue();
        assertThat(ch.sender().globalPendingMessages()).isZero();
        assertThat(ch.sender().globalPendingBytes()).isZero();
        assertThat(ch.sender().activeSendCount()).isZero();

        // Verify the sole writer worker is healthy and unblocked by subscribing & delivering to a healthy peer
        TestSocket healthy = subscribe(ch, roomId, healthyId);
        assertThat(ch.execute(cmd("SET_ROOM_NAME", roomId, owner, Map.of("roomName", "after-recovery"))).code())
                .isEqualTo("0000");
        assertThat(ch.awaitIdle(roomId, 3, SECONDS)).isTrue();
        assertThat(healthy.messages().stream()
                .filter(m -> "ROOM_INFO".equals(m.path("responseType").asString()))
                .map(m -> m.at("/roomInfo/roomName").asString()))
                .containsExactly("after-recovery");
    }

    @Test
    void multipleSlowConnectionsDoNotStarveNormalPeer() throws Exception {
        var cfg = new RoomStabilityConfig(
                64, 1_048_576, 4096, 33_554_432L,
                250L, 50L, 4, 64,
                1_800_000L, 32, 4, 100L, 256);
        RoomChannel ch = newChannel(cfg);

        String owner = "own-" + UUID.randomUUID();
        String slow1Id = "slow1-" + UUID.randomUUID();
        String slow2Id = "slow2-" + UUID.randomUUID();
        String fastId = "fast-" + UUID.randomUUID();
        String roomId = createRoom(owner, false);
        for (String actor : List.of(owner, slow1Id, slow2Id, fastId)) {
            assertThat(rooms.execute(cmd("ENTER", roomId, actor, Map.of())).code()).isEqualTo("0000");
        }

        TestSocket slow1 = subscribe(ch, roomId, slow1Id);
        TestSocket slow2 = subscribe(ch, roomId, slow2Id);
        TestSocket fast = subscribe(ch, roomId, fastId);

        CountDownLatch forever = new CountDownLatch(1);
        for (TestSocket s : List.of(slow1, slow2)) {
            doAnswer(inv -> { forever.await(); return null; }).when(s.session()).sendMessage(any());
        }

        assertThat(ch.execute(cmd("SET_ROOM_NAME", roomId, owner, Map.of("roomName", "multi-slow"))).code())
                .isEqualTo("0000");

        assertThat(ch.sender().awaitSessionIdle(fast.session(), 3, SECONDS)).isTrue();
        assertThat(fast.messages().stream()
                .filter(m -> "ROOM_INFO".equals(m.path("responseType").asString()))
                .map(m -> m.at("/roomInfo/roomName").asString()))
                .containsExactly("multi-slow");

        assertThat(slow1.closedLatch().await(3, SECONDS)).isTrue();
        assertThat(slow2.closedLatch().await(3, SECONDS)).isTrue();
        assertThat(ch.subscriberCount(roomId)).isEqualTo(1);
        assertThat(ch.awaitIdle(roomId, 3, SECONDS)).isTrue();
        assertThat(ch.sender().globalPendingMessages()).isZero();
    }

    @Test
    void executorSaturationNeverFallsBackToCallerThreadSynchronously() throws Exception {
        // 1 writer thread + 1 queue slot -> 3rd concurrent active connection hits saturation
        var cfg = new RoomStabilityConfig(
                64, 1_048_576, 4096, 33_554_432L,
                5_000L, 50L, 1, 1,
                1_800_000L, 32, 4, 100L, 256);
        RoomChannel ch = newChannel(cfg);

        String callerThreadName = Thread.currentThread().getName();
        AtomicReference<String> sendThreadForC3 = new AtomicReference<>();

        String owner = "own-" + UUID.randomUUID();
        String c1Id = "c1-" + UUID.randomUUID();
        String c2Id = "c2-" + UUID.randomUUID();
        String c3Id = "c3-" + UUID.randomUUID();
        String roomId = createRoom(owner, false);
        for (String actor : List.of(owner, c1Id, c2Id, c3Id)) {
            assertThat(rooms.execute(cmd("ENTER", roomId, actor, Map.of())).code()).isEqualTo("0000");
        }

        TestSocket s1 = subscribe(ch, roomId, c1Id);
        TestSocket s2 = subscribe(ch, roomId, c2Id);
        TestSocket s3 = subscribe(ch, roomId, c3Id);

        CountDownLatch s1Blocked = new CountDownLatch(1);
        CountDownLatch releaseS1 = new CountDownLatch(1);
        doAnswer(inv -> {
            s1Blocked.countDown();
            releaseS1.await(8, SECONDS);
            return null;
        }).when(s1.session()).sendMessage(any());

        doAnswer(inv -> {
            sendThreadForC3.set(Thread.currentThread().getName());
            return null;
        }).when(s3.session()).sendMessage(any());

        try {
            // Occupy sole worker thread with s1
            assertThat(ch.sender().enqueueDirect(s1.session(), new TextMessage("{\"responseType\":\"HEARTBEAT\"}")))
                    .isEqualTo(RoomSessionSender.EnqueueOutcome.ENQUEUED);
            assertThat(s1Blocked.await(3, SECONDS)).isTrue();

            // Occupy sole queue slot with s2
            assertThat(ch.sender().enqueueDirect(s2.session(), new TextMessage("{\"responseType\":\"HEARTBEAT\"}")))
                    .isEqualTo(RoomSessionSender.EnqueueOutcome.ENQUEUED);

            // Command triggering broadcast to s3 hits executor saturation -> must NOT run on caller thread!
            long startNs = System.nanoTime();
            var res = ch.execute(cmd("SET_ROOM_NAME", roomId, owner, Map.of("roomName", "saturated")));
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
            assertThat(res.code()).isEqualTo("0000");
            assertThat(elapsedMs).isLessThan(1000L);
            assertThat(sendThreadForC3.get()).isNotEqualTo(callerThreadName);

            assertThat(s3.closedLatch().await(3, SECONDS)).isTrue();
            assertThat(s3.closeStatus().get().getCode()).isEqualTo(RoomSessionSender.CLOSE_DISPATCHER_SATURATED.getCode());
        } finally {
            releaseS1.countDown();
            ch.awaitIdle(roomId, 3, SECONDS);
        }
    }

    @Test
    void duplicateHintsDoNotReenqueueAndSendFailureDoesNotAdvanceDeliveredSeq() throws Exception {
        RoomChannel ch = newChannel(RoomStabilityConfig.defaults());
        String owner = "own-" + UUID.randomUUID();
        String peerId = "peer-" + UUID.randomUUID();
        String roomId = createRoom(owner, false);
        assertThat(rooms.execute(cmd("ENTER", roomId, owner, Map.of())).code()).isEqualTo("0000");
        assertThat(rooms.execute(cmd("ENTER", roomId, peerId, Map.of())).code()).isEqualTo("0000");

        TestSocket peer = subscribe(ch, roomId, peerId);
        long baseSeq = ch.sender().deliveredSeq(peer.session());
        assertThat(baseSeq).isPositive();

        // Commit event #1 (rename-1 -> 2 event rows: seq base+1, base+2), let it deliver completely
        var r1 = rooms.execute(cmd("SET_ROOM_NAME", roomId, owner, Map.of("roomName", "v1")));
        ch.onRemoteHint(roomId, r1.latestSeq());
        assertThat(ch.awaitIdle(roomId, 3, SECONDS)).isTrue();
        long deliveredAfterR1 = ch.sender().deliveredSeq(peer.session());
        assertThat(deliveredAfterR1).isEqualTo(r1.latestSeq());

        // Now pause on the NEXT send (first frame of r2), then enqueue r3 while r2 is in-flight,
        // spam duplicate hints for r3, and finally fail r2 with IOException!
        CountDownLatch r2InFlight = new CountDownLatch(1);
        CountDownLatch failR2 = new CountDownLatch(1);
        doAnswer(inv -> {
            r2InFlight.countDown();
            assertThat(failR2.await(5, SECONDS)).isTrue();
            throw new IOException("simulated broken pipe");
        }).when(peer.session()).sendMessage(any());

        var r2 = rooms.execute(cmd("SET_ROOM_NAME", roomId, owner, Map.of("roomName", "v2")));
        ch.onRemoteHint(roomId, r2.latestSeq());
        assertThat(r2InFlight.await(3, SECONDS)).isTrue();

        var r3 = rooms.execute(cmd("SET_ROOM_NAME", roomId, owner, Map.of("roomName", "v3")));
        ch.onRemoteHint(roomId, r3.latestSeq());
        int pendingOnce = ch.sender().pendingMessages(peer.session());
        // Duplicate hints for r3 must NOT re-enqueue already-queued frames
        ch.onRemoteHint(roomId, r3.latestSeq());
        ch.onRemoteHint(roomId, r2.latestSeq());
        ch.onRemoteHint(roomId, r3.latestSeq());
        assertThat(ch.sender().pendingMessages(peer.session())).isEqualTo(pendingOnce);
        assertThat(ch.sender().enqueuedSeq(peer.session())).isEqualTo(r3.latestSeq());
        // deliveredSeq is still at r1 while r2 is in-flight and r3 is queued
        assertThat(ch.sender().deliveredSeq(peer.session())).isEqualTo(deliveredAfterR1);

        // Fail r2 send -> deliveredSeq must NOT advance to r2 or r3, socket closes, budgets reclaimed
        failR2.countDown();
        assertThat(peer.closedLatch().await(3, SECONDS)).isTrue();
        assertThat(ch.awaitIdle(roomId, 3, SECONDS)).isTrue();
        assertThat(ch.sender().deliveredSeq(peer.session())).isLessThanOrEqualTo(deliveredAfterR1);
        assertThat(ch.subscriberCount(roomId)).isZero();
        assertThat(ch.sender().globalPendingMessages()).isZero();
        assertThat(ch.sender().globalPendingBytes()).isZero();
    }

    @Test
    void leaveInvalidatesOldGenerationDropsQueuedBusinessFramesAndProtectsNewSocket() throws Exception {
        RoomChannel ch = newChannel(RoomStabilityConfig.defaults());
        String owner = "own-" + UUID.randomUUID();
        String member = "mem-" + UUID.randomUUID();
        String roomId = createRoom(owner, false);
        assertThat(rooms.execute(cmd("ENTER", roomId, owner, Map.of())).code()).isEqualTo("0000");
        assertThat(rooms.execute(cmd("ENTER", roomId, member, Map.of())).code()).isEqualTo("0000");

        TestSocket oldSock = subscribe(ch, roomId, member);

        CountDownLatch inFlight = new CountDownLatch(1);
        CountDownLatch releaseOld = new CountDownLatch(1);
        CopyOnWriteArrayList<String> deliveredAfterPause = new CopyOnWriteArrayList<>();
        doAnswer(inv -> {
            TextMessage m = inv.getArgument(0);
            inFlight.countDown();
            releaseOld.await(5, SECONDS);
            deliveredAfterPause.add(m.getPayload());
            return null;
        }).when(oldSock.session()).sendMessage(any());

        // Queue several events behind a slow first send
        ch.execute(cmd("SET_ROOM_NAME", roomId, owner, Map.of("roomName", "before-leave-1")));
        assertThat(inFlight.await(3, SECONDS)).isTrue();
        ch.execute(cmd("SET_ROOM_NAME", roomId, owner, Map.of("roomName", "before-leave-2")));
        assertThat(ch.sender().pendingMessages(oldSock.session())).isGreaterThan(1);

        // Member leaves (invalidating old generation) and immediately re-enters with a new socket
        assertThat(rooms.execute(cmd("LEAVE", roomId, member, Map.of())).code()).isEqualTo("0000");
        assertThat(rooms.execute(cmd("ENTER", roomId, member, Map.of())).code()).isEqualTo("0000");
        TestSocket freshSock = subscribe(ch, roomId, member);

        // Catch-up closes oldSock, discards its unsent queued frames, and keeps freshSock open
        ch.reconcileActiveRooms();
        assertThat(oldSock.closedLatch().await(3, SECONDS)).isTrue();
        assertThat(oldSock.open().get()).isFalse();
        assertThat(freshSock.open().get()).isTrue();

        releaseOld.countDown();
        assertThat(ch.awaitIdle(roomId, 3, SECONDS)).isTrue();
        // Unsent queued business frames (before-leave-2) were dropped and never delivered to oldSock
        assertThat(deliveredAfterPause.stream().noneMatch(p -> p.contains("before-leave-2"))).isTrue();
        assertThat(freshSock.open().get()).isTrue();
    }

    @Test
    void deleteRoomDeliversDeletedNoticeBeforeCloseForNormalPeerAndForceClosesSlowPeer() throws Exception {
        var cfg = new RoomStabilityConfig(
                64, 1_048_576, 4096, 33_554_432L,
                200L, 50L, 4, 64,
                1_800_000L, 32, 4, 100L, 256);
        RoomChannel ch = newChannel(cfg);

        String owner = "own-" + UUID.randomUUID();
        String normalPeer = "norm-" + UUID.randomUUID();
        String slowPeer = "slow-" + UUID.randomUUID();
        String roomId = createRoom(owner, true);
        for (String actor : List.of(owner, normalPeer, slowPeer)) {
            assertThat(rooms.execute(cmd("ENTER", roomId, actor, Map.of())).code()).isEqualTo("0000");
        }

        TestSocket normal = subscribe(ch, roomId, normalPeer);
        TestSocket slow = subscribe(ch, roomId, slowPeer);

        List<String> normalTimeline = new CopyOnWriteArrayList<>();
        doAnswer(inv -> {
            TextMessage m = inv.getArgument(0);
            JsonNode node = json.readTree(m.getPayload());
            normal.messages().add(node);
            if (node.at("/roomInfo/deleted").asBoolean()) {
                normalTimeline.add("DELETED_FRAME");
            }
            return null;
        }).when(normal.session()).sendMessage(any());
        doAnswer(inv -> {
            normalTimeline.add("CLOSED:" + ((CloseStatus) inv.getArgument(0)).getCode());
            normal.open().set(false);
            normal.closeStatus().compareAndSet(null, inv.getArgument(0));
            normal.closedLatch().countDown();
            return null;
        }).when(normal.session()).close(any(CloseStatus.class));

        CountDownLatch forever = new CountDownLatch(1);
        doAnswer(inv -> {
            forever.await();
            return null;
        }).when(slow.session()).sendMessage(any());

        assertThat(ch.execute(cmd("DELETE_ROOM", roomId, owner, Map.of())).code()).isEqualTo("0000");

        // Normal peer receives deleted=true BEFORE close(1000)
        assertThat(normal.closedLatch().await(3, SECONDS)).isTrue();
        assertThat(normalTimeline).containsExactly("DELETED_FRAME", "CLOSED:1000");

        // Slow peer times out and is force-closed with resources fully reclaimed
        assertThat(slow.closedLatch().await(3, SECONDS)).isTrue();
        assertThat(slow.open().get()).isFalse();
        assertThat(ch.subscriberCount(roomId)).isZero();
        assertThat(ch.awaitIdle(roomId, 3, SECONDS)).isTrue();
        assertThat(ch.sender().globalPendingMessages()).isZero();
        assertThat(ch.sender().globalPendingBytes()).isZero();
    }

    @Test
    void globalPendingBudgetCapsTotalBacklogAcrossConnectionsAndReclaims() throws Exception {
        // Per-connection cap is high (16), but global cap across all connections is tight (4)
        var cfg = new RoomStabilityConfig(
                16, 1_048_576, 4, 33_554_432L,
                5_000L, 50L, 4, 64,
                1_800_000L, 32, 4, 100L, 256);
        RoomChannel ch = newChannel(cfg);

        String o1 = "go1-" + UUID.randomUUID();
        String s1 = "gs1-" + UUID.randomUUID();
        String o2 = "go2-" + UUID.randomUUID();
        String s2 = "gs2-" + UUID.randomUUID();
        String r1 = createRoom(o1, false);
        String r2 = createRoom(o2, false);
        rooms.execute(cmd("ENTER", r1, o1, Map.of()));
        rooms.execute(cmd("ENTER", r1, s1, Map.of()));
        rooms.execute(cmd("ENTER", r2, o2, Map.of()));
        rooms.execute(cmd("ENTER", r2, s2, Map.of()));

        TestSocket slow1 = subscribe(ch, r1, s1);
        TestSocket slow2 = subscribe(ch, r2, s2);
        CountDownLatch slow1Blocked = new CountDownLatch(1);
        CountDownLatch slow2Blocked = new CountDownLatch(1);
        CountDownLatch releaseAll = new CountDownLatch(1);
        doAnswer(inv -> { slow1Blocked.countDown(); releaseAll.await(8, SECONDS); return null; }).when(slow1.session()).sendMessage(any());
        doAnswer(inv -> { slow2Blocked.countDown(); releaseAll.await(8, SECONDS); return null; }).when(slow2.session()).sendMessage(any());

        try {
            // Rename in r1 queues 2 frames (global=2)
            ch.execute(cmd("SET_ROOM_NAME", r1, o1, Map.of("roomName", "g1")));
            assertThat(slow1Blocked.await(3, SECONDS)).isTrue();
            // Rename in r2 queues 2 frames (global=4 == cap)
            ch.execute(cmd("SET_ROOM_NAME", r2, o2, Map.of("roomName", "g2")));
            assertThat(slow2Blocked.await(3, SECONDS)).isTrue();
            assertThat(ch.sender().globalPendingMessages()).isLessThanOrEqualTo(4);

            // Next rename in r2 would exceed global cap=4 -> slow2 detached & closed with 4008!
            ch.execute(cmd("SET_ROOM_NAME", r2, o2, Map.of("roomName", "g3-overflow")));
            assertThat(slow2.closedLatch().await(3, SECONDS)).isTrue();
            assertThat(slow2.closeStatus().get().getCode()).isEqualTo(RoomSessionSender.CLOSE_SLOW_CONSUMER.getCode());
            assertThat(ch.sender().globalPendingMessages()).isLessThanOrEqualTo(2);
        } finally {
            releaseAll.countDown();
            assertThat(ch.awaitIdle(r1, 3, SECONDS)).isTrue();
            assertThat(ch.awaitIdle(r2, 3, SECONDS)).isTrue();
        }
        assertThat(ch.sender().globalPendingMessages()).isZero();
        assertThat(ch.sender().globalPendingBytes()).isZero();
    }
}

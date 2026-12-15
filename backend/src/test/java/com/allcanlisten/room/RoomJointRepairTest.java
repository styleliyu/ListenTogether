package com.allcanlisten.room;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import com.allcanlisten.agent.AiDjService;
import com.allcanlisten.agent.MusicAgentService;
import com.allcanlisten.catalog.CatalogService;
import com.allcanlisten.catalog.SessionService;
import com.allcanlisten.catalog.SessionService.AuthenticatedUser;
import com.allcanlisten.recommend.OfflineModelRegistry;
import com.allcanlisten.recommend.RecommendModels.GroupRecommendRequest;
import com.allcanlisten.recommend.RecommendationService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Joint 06b + 06c repair verification suite (Steps 0–4):
 * locks in deterministic fixture stability, initial-snapshot concurrency,
 * and every boundary/control regression added during joint repair.
 */
@SpringBootTest(properties = {
        "app.dj.scheduler-enabled=false",
        "app.redis.enabled=false",
        "app.sync.reconcile-interval-ms=3600000",
        "app.agent.mode=local"
})
class RoomJointRepairTest {
    @Autowired RoomService rooms;
    @Autowired RoomMediaService media;
    @Autowired RoomAgentGateway gateway;
    @Autowired PlaylistImportService imports;
    @Autowired MusicAgentService agent;
    @Autowired AiDjService dj;
    @Autowired CatalogService catalog;
    @Autowired SessionService sessions;
    @Autowired RecommendationService recommendations;
    @Autowired OfflineModelRegistry offlineModel;
    @Autowired PlatformTransactionManager txManager;
    @Autowired RoomMemberLifecycle memberLifecycle;
    @Autowired RoomTransactions transactions;
    @Autowired RoomEventStore eventStore;
    @Autowired RoomEventPublisher publisher;
    @Autowired RoomChannel channel;
    @Autowired JdbcClient db;
    @Autowired JsonMapper json;

    private final List<RoomChannel> localChannels = new ArrayList<>();

    @AfterEach
    void tearDown() {
        memberLifecycle.resetClock();
        for (RoomChannel ch : localChannels) {
            ch.shutdown();
        }
        localChannels.clear();
    }

    private RoomChannel trackChannel(RoomChannel ch) {
        localChannels.add(ch);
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
        var data = Map.of("infoType", "podcast", "audioUrl", "https://example.invalid/init.mp3");
        return (String) rooms.execute(cmd("CREATE", null, owner,
                Map.of("roomData", data, "roomName", "init", "isPersistent", persistent))).data().get("roomId");
    }

    private record MockWs(
            WebSocketSession session,
            AtomicBoolean open,
            AtomicReference<CloseStatus> closeStatus,
            CopyOnWriteArrayList<JsonNode> messages,
            CountDownLatch closedLatch) {}

    private MockWs createMockWs() throws Exception {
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
        return new MockWs(session, open, closeStatus, messages, closedLatch);
    }

    @Test
    void step0SlowSocketFixtureRepeats20TimesDeterministically() throws Exception {
        for (int iter = 0; iter < 20; iter++) {
            final int runIdx = iter;
            String owner = "s0-own-" + runIdx + "-" + UUID.randomUUID();
            String member = "s0-mem-" + runIdx + "-" + UUID.randomUUID();
            String roomId = createRoom(owner, false);
            assertThat(rooms.execute(cmd("ENTER", roomId, owner, Map.of())).code()).isEqualTo("0000");
            assertThat(rooms.execute(cmd("ENTER", roomId, member, Map.of())).code()).isEqualTo("0000");

            var ws = mock(WebSocketSession.class);
            var open = new AtomicBoolean(true);
            when(ws.getId()).thenReturn("s0-ws-" + runIdx);
            when(ws.isOpen()).thenAnswer(inv -> open.get());
            when(ws.getAttributes()).thenReturn(new ConcurrentHashMap<>());
            doAnswer(inv -> { open.set(false); return null; }).when(ws).close(any(CloseStatus.class));

            channel.handleTextMessage(ws, new TextMessage(json.writeValueAsString(cmd("FIRST_SEND", roomId, member, Map.of()))));
            assertThat(channel.awaitIdle(roomId, 5, SECONDS)).as("initial snapshot idle iter=%s", runIdx).isTrue();
            assertThat(ws.isOpen()).isTrue();

            var sending = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            doAnswer(inv -> {
                TextMessage msg = inv.getArgument(0);
                if (msg.getPayload().contains("\"ROOM_INFO\"")) {
                    sending.countDown();
                    assertThat(release.await(8, SECONDS)).isTrue();
                }
                return null;
            }).when(ws).sendMessage(any());

            try (var pool = Executors.newFixedThreadPool(2)) {
                var rename = pool.submit(() -> channel.execute(cmd("SET_ROOM_NAME", roomId, owner, Map.of("roomName", "r-" + runIdx))));
                try {
                    assertThat(sending.await(5, SECONDS)).as("rename frame entered send iter=%s", runIdx).isTrue();
                    var hb = pool.submit(() -> channel.execute(cmd("HEARTBEAT", roomId, owner, Map.of())));
                    try {
                        assertThat(hb.get(1, SECONDS).code()).isEqualTo("0000");
                    } catch (TimeoutException blocked) {
                        fail("Heartbeat blocked on iter=" + runIdx);
                    }
                } finally {
                    release.countDown();
                    assertThat(rename.get(5, SECONDS).code()).isEqualTo("0000");
                    assertThat(channel.awaitIdle(roomId, 5, SECONDS)).isTrue();
                }
            }
            channel.afterConnectionClosed(ws, CloseStatus.NORMAL);
        }
    }

    @Test
    void step0InitialSnapshotWithConcurrentRemoteEventsAndDuplicateHintsDeliversOnlyHigherSeq() throws Exception {
        String owner = "snap-own-" + UUID.randomUUID();
        String guest = "snap-gst-" + UUID.randomUUID();
        String roomId = createRoom(owner, true);
        assertThat(rooms.execute(cmd("ENTER", roomId, owner, Map.of())).code()).isEqualTo("0000");
        assertThat(rooms.execute(cmd("ENTER", roomId, guest, Map.of())).code()).isEqualTo("0000");
        // Commit an event BEFORE snapshot so snapshot watermark > 0
        var preRename = rooms.execute(cmd("SET_ROOM_NAME", roomId, owner, Map.of("roomName", "before-snap")));
        assertThat(preRename.code()).isEqualTo("0000");

        var snapshotTaken = new CountDownLatch(1);
        var resumeSubscribe = new CountDownLatch(1);
        var reader = mock(RoomService.class);
        when(reader.snapshot(roomId, guest)).thenAnswer(inv -> {
            RoomService.Snapshot snap = rooms.snapshot(roomId, guest);
            snapshotTaken.countDown();
            assertThat(resumeSubscribe.await(5, SECONDS)).isTrue();
            return snap;
        });

        RoomChannel ch = trackChannel(new RoomChannel(reader, media, eventStore, publisher, json));
        MockWs guestWs = createMockWs();

        try (var pool = Executors.newSingleThreadExecutor()) {
            var subFuture = pool.submit(() -> ch.handleTextMessage(
                    guestWs.session(),
                    new TextMessage(json.writeValueAsString(cmd("FIRST_SEND", roomId, guest, Map.of())))));
            try {
                assertThat(snapshotTaken.await(5, SECONDS)).isTrue();
                // Remote node commits 2 new renames while guest's initial snapshot is in flight
                var remote1 = rooms.execute(cmd("SET_ROOM_NAME", roomId, owner, Map.of("roomName", "remote-1")));
                var remote2 = rooms.execute(cmd("SET_ROOM_NAME", roomId, owner, Map.of("roomName", "remote-2")));
                // Fire duplicate & out-of-order remote hints before subscriber is registered
                ch.onRemoteHint(roomId, remote2.latestSeq());
                ch.onRemoteHint(roomId, remote1.latestSeq());
                ch.onRemoteHint(roomId, remote2.latestSeq());
            } finally {
                resumeSubscribe.countDown();
            }
            subFuture.get(5, SECONDS);
        }
        assertThat(ch.awaitIdle(roomId, 5, SECONDS)).isTrue();

        // Initial snapshot had "before-snap"; post-snapshot ROOM_INFO events must contain ONLY higher-seq events once
        JsonNode initialStatus = guestWs.messages().stream()
                .filter(m -> "NEW_STATUS".equals(m.path("responseType").asString()))
                .findFirst().orElseThrow();
        assertThat(initialStatus.at("/roomStatus/roomName").asString()).isEqualTo("before-snap");

        List<String> renamesAfterSnapshot = guestWs.messages().stream()
                .filter(m -> "ROOM_INFO".equals(m.path("responseType").asString()))
                .map(m -> m.at("/roomInfo/roomName").asString())
                .toList();
        assertThat(renamesAfterSnapshot).containsExactly("remote-1", "remote-2");
    }

    @Test
    void step0InitialSnapshotWithConcurrentRoomDeletionClosesSubscriberAfterDeleteEvent() throws Exception {
        String owner = "del-own-" + UUID.randomUUID();
        String guest = "del-gst-" + UUID.randomUUID();
        String roomId = createRoom(owner, true);
        assertThat(rooms.execute(cmd("ENTER", roomId, owner, Map.of())).code()).isEqualTo("0000");
        assertThat(rooms.execute(cmd("ENTER", roomId, guest, Map.of())).code()).isEqualTo("0000");

        var snapshotTaken = new CountDownLatch(1);
        var resumeSubscribe = new CountDownLatch(1);
        var reader = mock(RoomService.class);
        when(reader.snapshot(roomId, guest)).thenAnswer(inv -> {
            RoomService.Snapshot snap = rooms.snapshot(roomId, guest);
            snapshotTaken.countDown();
            assertThat(resumeSubscribe.await(5, SECONDS)).isTrue();
            return snap;
        });

        RoomChannel ch = trackChannel(new RoomChannel(reader, media, eventStore, publisher, json));
        MockWs guestWs = createMockWs();

        try (var pool = Executors.newSingleThreadExecutor()) {
            var subFuture = pool.submit(() -> ch.handleTextMessage(
                    guestWs.session(),
                    new TextMessage(json.writeValueAsString(cmd("FIRST_SEND", roomId, guest, Map.of())))));
            try {
                assertThat(snapshotTaken.await(5, SECONDS)).isTrue();
                var deleted = rooms.execute(cmd("DELETE_ROOM", roomId, owner, Map.of()));
                assertThat(deleted.code()).isEqualTo("0000");
                ch.onRemoteHint(roomId, deleted.latestSeq());
            } finally {
                resumeSubscribe.countDown();
            }
            subFuture.get(5, SECONDS);
        }
        assertThat(guestWs.closedLatch().await(5, SECONDS)).isTrue();
        assertThat(ch.awaitIdle(roomId, 5, SECONDS)).isTrue();
        assertThat(guestWs.open().get()).isFalse();
        assertThat(guestWs.messages().stream()
                .anyMatch(m -> "ROOM_INFO".equals(m.path("responseType").asString())
                        && m.at("/roomInfo/deleted").asBoolean(false)))
                .isTrue();
    }

    // ==================== Step 1: B1 / B3 / B2 / B4 Boundary & Control Tests ====================

    private AuthenticatedUser newAuthUser(String nick) {
        var issued = sessions.issueSession(nick, nick + "-" + UUID.randomUUID());
        return sessions.authenticate("Bearer " + issued.token());
    }

    private String createQueuedControlledRoom(AuthenticatedUser owner, String recordingId) {
        var first = Map.of("id", "old-rec", "recordingId", recordingId, "title", "Old Rec");
        var data = Map.of("infoType", "podcast", "recordingId", recordingId, "title", "Old Rec",
                "queue", Map.of("items", List.of(first), "currentIndex", 0));
        String roomId = (String) rooms.execute(cmd("CREATE", null, owner.legacyLocalId(),
                Map.of("roomData", data, "roomName", "b1-room")), owner).data().get("roomId");
        assertThat(rooms.execute(cmd("ENTER", roomId, owner.legacyLocalId(), Map.of()), owner).code()).isEqualTo("0000");
        return roomId;
    }

    @Test
    void step1B1EmptyQueueRefillSyncsContentAcrossManualAgentDjImportAndPreservesLegacyPodcast() {
        String oldRec = "rec-midnight-rain-studio";
        String directUrl = "https://example.invalid/fresh-direct.mp3";

        // 1. Manual append after empty queue
        var u1 = newAuthUser("b1-manual");
        String r1 = createQueuedControlledRoom(u1, oldRec);
        long epochBefore1 = ((Number) rooms.snapshot(r1, u1.legacyLocalId()).status().get("playEpoch")).longValue();
        assertThat(media.execute(cmd("QUEUE_REMOVE_ITEM", r1, u1.legacyLocalId(), Map.of("itemId", "old-rec")),
                null, u1.userId()).latestSeq()).isPositive();
        var emptySnap1 = json.valueToTree(rooms.snapshot(r1, u1.legacyLocalId()).status());
        assertThat(emptySnap1.at("/content/recordingId").asString("")).isEmpty();
        assertThat(emptySnap1.at("/content/audioUrl").asString("")).isEmpty();
        assertThat(emptySnap1.at("/playEpoch").asLong()).isGreaterThan(epochBefore1);

        var addManual = media.execute(cmd("APPEND_QUEUE", r1, u1.legacyLocalId(),
                Map.of("items", List.of(Map.of("id", "dir-1", "title", "Direct 1", "audioUrl", directUrl)))),
                null, u1.userId());
        assertThat(addManual.latestSeq()).isPositive();
        var snap1 = json.valueToTree(rooms.snapshot(r1, u1.legacyLocalId()).status());
        assertThat(snap1.path("currentItemId").asString()).isEqualTo("dir-1");
        assertThat(snap1.at("/content/recordingId").asString("")).isEmpty();
        assertThat(snap1.at("/content/audioUrl").asString("")).isEqualTo(directUrl);
        assertThat(snap1.at("/playEpoch").asLong()).isGreaterThan(emptySnap1.at("/playEpoch").asLong());

        // 2. Agent confirm ADD after empty queue
        var u2 = newAuthUser("b1-agent");
        String r2 = createQueuedControlledRoom(u2, oldRec);
        assertThat(media.execute(cmd("QUEUE_REMOVE_ITEM", r2, u2.legacyLocalId(), Map.of("itemId", "old-rec")),
                null, u2.userId()).latestSeq()).isPositive();
        long epochEmpty2 = ((Number) rooms.snapshot(r2, u2.legacyLocalId()).status().get("playEpoch")).longValue();
        var qSnap2 = gateway.readRoomQueue(r2, u2.legacyLocalId(), u2.userId());
        var agentCommit = gateway.applyWhitelistedPlan(r2, u2.legacyLocalId(), u2.userId(), qSnap2.actorMemberGeneration(),
                "plan-b1", "req-b1-agent", qSnap2.queueVersion(),
                List.of(new RoomAgentGateway.WhitelistedAction("ADD", "ai-new", "rec-lantern-guitar",
                        "Lantern Drift", "Warm Strings", "self_hosted", "")),
                "refill via agent");
        assertThat(agentCommit.ok()).isTrue();
        var snap2 = json.valueToTree(rooms.snapshot(r2, u2.legacyLocalId()).status());
        assertThat(snap2.path("currentItemId").asString()).isEqualTo("ai-new");
        assertThat(snap2.at("/content/recordingId").asString("")).isEqualTo("rec-lantern-guitar");
        assertThat(snap2.at("/playEpoch").asLong()).isGreaterThan(epochEmpty2);

        // 3. AI DJ tail append after empty queue
        var u3 = newAuthUser("b1-dj");
        String r3 = createQueuedControlledRoom(u3, oldRec);
        assertThat(media.execute(cmd("QUEUE_REMOVE_ITEM", r3, u3.legacyLocalId(), Map.of("itemId", "old-rec")),
                null, u3.userId()).latestSeq()).isPositive();
        long epochEmpty3 = ((Number) rooms.snapshot(r3, u3.legacyLocalId()).status().get("playEpoch")).longValue();
        gateway.setDjEnabled(r3, u3.legacyLocalId(), u3.userId(), true, 2);
        var tick = dj.tickRoom(r3, AiDjService.DjTickOptions.DEFAULT);
        assertThat(tick.appended()).isTrue();
        var snap3 = json.valueToTree(rooms.snapshot(r3, u3.legacyLocalId()).status());
        assertThat(snap3.at("/content/recordingId").asString("")).isEqualTo(tick.recordingId());
        assertThat(snap3.path("currentItemId").asString()).isEqualTo(tick.appendedItemId());
        assertThat(snap3.at("/playEpoch").asLong()).isGreaterThan(epochEmpty3);

        // 4. Playlist import after empty queue
        var u4 = newAuthUser("b1-import");
        String r4 = createQueuedControlledRoom(u4, oldRec);
        assertThat(media.execute(cmd("QUEUE_REMOVE_ITEM", r4, u4.legacyLocalId(), Map.of("itemId", "old-rec")),
                null, u4.userId()).latestSeq()).isPositive();
        long epochEmpty4 = ((Number) rooms.snapshot(r4, u4.legacyLocalId()).status().get("playEpoch")).longValue();
        var job = imports.startJob(r4, u4.legacyLocalId(), "https://example.invalid/list", 1);
        var imported = imports.commitBatch(job.jobId(), job.cancelGeneration(),
                List.of(new PlaylistImportService.ImportTrack(0, "Imported Track", "Artist", directUrl, "audio", null)), true);
        assertThat(imported.committed()).isTrue();
        var snap4 = json.valueToTree(rooms.snapshot(r4, u4.legacyLocalId()).status());
        assertThat(snap4.at("/content/recordingId").asString("")).isEmpty();
        assertThat(snap4.at("/content/audioUrl").asString("")).isEqualTo(directUrl);
        assertThat(snap4.at("/playEpoch").asLong()).isGreaterThan(epochEmpty4);

        // 5. Control: legacy podcast room without queue still promotes existing podcast to item 0 on first append
        String legacyOwner = "b1-legacy-" + UUID.randomUUID();
        String legacyRoom = createRoom(legacyOwner, false);
        assertThat(rooms.execute(cmd("ENTER", legacyRoom, legacyOwner, Map.of())).code()).isEqualTo("0000");
        assertThat(media.execute(cmd("APPEND_QUEUE", legacyRoom, legacyOwner,
                Map.of("items", List.of(Map.of("id", "added-2", "title", "Second", "audioUrl", directUrl))))).latestSeq()).isPositive();
        var legacySnap = json.valueToTree(rooms.snapshot(legacyRoom, legacyOwner).status());
        assertThat(legacySnap.at("/queue/items")).hasSize(2);
        assertThat(legacySnap.at("/queue/items/0/audioUrl").asString()).isEqualTo("https://example.invalid/init.mp3");
        assertThat(legacySnap.at("/content/audioUrl").asString()).isEqualTo("https://example.invalid/init.mp3");
    }

    @Test
    void step1B3AutoAdvanceControlsSingleLoopManualSkipAndABATrackCycle() {
        var u = newAuthUser("b3-ctrl");
        var tA = Map.of("id", "a", "title", "A", "audioUrl", "https://example.invalid/a.mp3");
        var tB = Map.of("id", "b", "title", "B", "audioUrl", "https://example.invalid/b.mp3");
        var data = Map.of("infoType", "podcast", "audioUrl", tA.get("audioUrl"),
                "queue", Map.of("items", List.of(tA, tB), "currentIndex", 0));
        String roomId = (String) rooms.execute(cmd("CREATE", null, u.legacyLocalId(),
                Map.of("roomData", data, "roomName", "b3-room")), u).data().get("roomId");
        rooms.execute(cmd("ENTER", roomId, u.legacyLocalId(), Map.of()), u);

        // Manual next/prev works even when PAUSED
        var manualNext = media.execute(cmd("ADVANCE_QUEUE", roomId, u.legacyLocalId(),
                Map.of("direction", "next", "fromIndex", 0, "fromItemId", "a")), null, u.userId());
        assertThat(manualNext.latestSeq()).isPositive();
        assertThat(rooms.snapshot(roomId, u.legacyLocalId()).status()).containsEntry("currentItemId", "b");

        // Switch to single mode -> auto advance keeps 'b' and advances playEpoch; duplicate with old epoch ignored
        media.execute(cmd("SET_PLAY_MODE", roomId, u.legacyLocalId(), Map.of("playMode", "single")), null, u.userId());
        long epochB1 = ((Number) rooms.snapshot(roomId, u.legacyLocalId()).status().get("playEpoch")).longValue();
        var singleAuto = media.execute(cmd("ADVANCE_QUEUE", roomId, u.legacyLocalId(),
                Map.of("direction", "auto", "fromIndex", 1, "fromItemId", "b", "playEpoch", epochB1)), null, u.userId());
        assertThat(singleAuto.latestSeq()).isPositive();
        long epochB2 = ((Number) rooms.snapshot(roomId, u.legacyLocalId()).status().get("playEpoch")).longValue();
        assertThat(epochB2).isGreaterThan(epochB1);
        long seqAfterSingle = rooms.snapshot(roomId, u.legacyLocalId()).eventSeq();
        media.execute(cmd("ADVANCE_QUEUE", roomId, u.legacyLocalId(),
                Map.of("direction", "auto", "fromIndex", 1, "fromItemId", "b", "playEpoch", epochB1)), null, u.userId());
        assertThat(rooms.snapshot(roomId, u.legacyLocalId()).eventSeq()).isEqualTo(seqAfterSingle);

        // A -> B -> A: old epoch for A cannot advance new A
        media.execute(cmd("SET_PLAY_MODE", roomId, u.legacyLocalId(), Map.of("playMode", "sequence")), null, u.userId());
        media.execute(cmd("SET_QUEUE_INDEX", roomId, u.legacyLocalId(), Map.of("index", 0)), null, u.userId());
        long epochA1 = ((Number) rooms.snapshot(roomId, u.legacyLocalId()).status().get("playEpoch")).longValue();
        media.execute(cmd("SET_QUEUE_INDEX", roomId, u.legacyLocalId(), Map.of("index", 1)), null, u.userId());
        media.execute(cmd("SET_QUEUE_INDEX", roomId, u.legacyLocalId(), Map.of("index", 0)), null, u.userId());
        long seqBeforeOldA = rooms.snapshot(roomId, u.legacyLocalId()).eventSeq();
        media.execute(cmd("ADVANCE_QUEUE", roomId, u.legacyLocalId(),
                Map.of("direction", "auto", "fromIndex", 0, "fromItemId", "a", "playEpoch", epochA1)), null, u.userId());
        assertThat(rooms.snapshot(roomId, u.legacyLocalId()).eventSeq()).isEqualTo(seqBeforeOldA);
        assertThat(rooms.snapshot(roomId, u.legacyLocalId()).status()).containsEntry("currentItemId", "a");
    }

    @Test
    void step1B2LeaseExpiredWhileWaitingForMemberContextLockCannotAppendAndReclaimerSucceedsOnce() throws Exception {
        var owner = newAuthUser("b2-ctx");
        String roomId = createQueuedControlledRoom(owner, "rec-midnight-rain-studio");
        // Ensure user_context_versions row exists so we can lock it directly
        recommendations.clearProfile(owner);
        gateway.setDjEnabled(roomId, owner.legacyLocalId(), owner.userId(), true, 3);
        var sig = recommendations.computeRoomContextSignature(roomId);
        var lease = gateway.claimDjRefillLease(roomId, "worker-A", sig.profileSignature(), sig.grantSignature(), 10_000);
        assertThat(lease.claimed()).isTrue();
        var song = recommendations.recommendForDj(roomId,
                RecommendationService.canonicalRoundId(lease.baseQueueVersion()), List.of()).candidates().getFirst();
        assertThat(recommendations.isRecordingCommonlyPlayable(roomId, song.recordingId())).isTrue();

        var ctxLocked = new CountDownLatch(1);
        var releaseCtx = new CountDownLatch(1);
        long seqBefore = rooms.snapshot(roomId, owner.legacyLocalId()).eventSeq();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var holder = pool.submit(() -> transactions.runWriteTx(() -> {
                db.sql("SELECT user_id FROM user_context_versions WHERE user_id = ? FOR UPDATE")
                        .param(owner.userId()).query(String.class).single();
                ctxLocked.countDown();
                try {
                    assertThat(releaseCtx.await(8, SECONDS)).isTrue();
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }));
            try {
                assertThat(ctxLocked.await(5, SECONDS)).isTrue();
                long expiresAt = System.currentTimeMillis() + 700;
                db.sql("UPDATE dj_refill_tasks SET lease_expires_at = ? WHERE task_id = ?")
                        .params(expiresAt, lease.taskId()).update();
                var commitFuture = pool.submit(() -> gateway.commitDjTailAppend(
                        roomId, lease.generation(), lease.slot(), lease.taskId(),
                        lease.baseQueueVersion(), lease.baseMemberVersion(),
                        lease.baseProfileSig(), lease.baseGrantSig(),
                        sig.profileSignature(), sig.grantSignature(), true,
                        new RoomAgentGateway.WhitelistedAction("ADD", null, song.recordingId(),
                                song.title(), song.artist(), song.sourceKind(), ""),
                        "expired-at-ctx-lock"));
                while (System.currentTimeMillis() <= expiresAt) {
                    Thread.sleep(10);
                }
                assertThat(commitFuture.isDone()).isFalse();
                releaseCtx.countDown();
                holder.get(5, SECONDS);
                var commitResult = commitFuture.get(5, SECONDS);
                assertThat(commitResult.committed()).isFalse();
                assertThat(commitResult.code()).isEqualTo("LEASE_LOST");
            } finally {
                releaseCtx.countDown();
            }
        }
        assertThat(gateway.readRoomQueue(roomId, owner.legacyLocalId(), owner.userId()).items()).hasSize(1);
        assertThat(rooms.snapshot(roomId, owner.legacyLocalId()).eventSeq()).isEqualTo(seqBefore);

        // New worker reclaims the expired lease and succeeds exactly once while preserving existing items
        var reclaimed = gateway.claimDjRefillLease(roomId, "worker-B", sig.profileSignature(), sig.grantSignature(), 10_000);
        assertThat(reclaimed.claimed()).isTrue();
        assertThat(reclaimed.taskId()).isNotEqualTo(lease.taskId());
        var secondCommit = gateway.commitDjTailAppend(
                roomId, reclaimed.generation(), reclaimed.slot(), reclaimed.taskId(),
                reclaimed.baseQueueVersion(), reclaimed.baseMemberVersion(),
                reclaimed.baseProfileSig(), reclaimed.baseGrantSig(),
                sig.profileSignature(), sig.grantSignature(), true,
                new RoomAgentGateway.WhitelistedAction("ADD", null, song.recordingId(),
                        song.title(), song.artist(), song.sourceKind(), ""),
                "reclaimed-success");
        assertThat(secondCommit.committed()).isTrue();
        assertThat(gateway.readRoomQueue(roomId, owner.legacyLocalId(), owner.userId()).items()).hasSize(2);
    }

    @Test
    void step1B4LiveUnsharePropagatesAcrossNodeWithoutPrivacyLeakAndIgnoresNonCurrentTrack() throws Exception {
        var uploader = newAuthUser("b4-uploader");
        var listenerIssued = sessions.issueSession("b4-listener", "b4-listener-" + UUID.randomUUID());
        var listener = sessions.authenticate("Bearer " + listenerIssued.token());
        byte[] dummyWav = new byte[64];
        dummyWav[0] = 'R'; dummyWav[1] = 'I'; dummyWav[2] = 'F'; dummyWav[3] = 'F';
        var uploaded = catalog.uploadPersonal(uploader, "Shared Live", "Uploader", "studio",
                8000, true, "shared.wav", dummyWav);
        String sharedRecId = (String) uploaded.get("recordingId");
        String sharedSourceId = (String) uploaded.get("sourceId");

        // Create room currently playing sharedRecId + second track
        var item1 = Map.of("id", "s1", "recordingId", sharedRecId, "title", "Shared Live");
        var item2 = Map.of("id", "s2", "recordingId", "rec-lantern-guitar", "title", "Lantern Drift");
        var data = Map.of("infoType", "podcast", "recordingId", sharedRecId, "title", "Shared Live",
                "queue", Map.of("items", List.of(item1, item2), "currentIndex", 0));
        String roomId = (String) rooms.execute(cmd("CREATE", null, listener.legacyLocalId(),
                Map.of("roomData", data, "roomName", "b4-room")), listener).data().get("roomId");
        rooms.execute(cmd("ENTER", roomId, listener.legacyLocalId(), Map.of()), listener);
        rooms.execute(cmd("ENTER", roomId, uploader.legacyLocalId(), Map.of()), uploader);

        // Listener can obtain a playback ticket before unshare
        var beforeTicket = catalog.issuePlaybackTicket(listener, sharedRecId, 60_000L);
        assertThat(beforeTicket.ok()).isTrue();

        // Simulate second node (separate RoomChannel sharing same DB) holding listener's WS subscription
        RoomChannel remoteNode = trackChannel(new RoomChannel(rooms, media, eventStore, publisher, json, sessions));
        MockWs listenerWs = createMockWs();
        remoteNode.handleTextMessage(listenerWs.session(), new TextMessage(json.writeValueAsString(Map.of(
                "operateType", "FIRST_SEND", "roomId", roomId,
                "x-pt-local-id", listener.legacyLocalId(), "x-pt-stamp", System.currentTimeMillis(),
                "sessionToken", listenerIssued.token()))));
        assertThat(remoteNode.awaitIdle(roomId, 5, SECONDS)).isTrue();
        assertThat(listenerWs.open().get()).isTrue();
        int msgCountBefore = listenerWs.messages().size();

        // Uploader revokes sharing -> commits shared=false, live stream check returns 403, appends room_event
        long seqBeforeUnshare = rooms.snapshot(roomId, listener.legacyLocalId()).eventSeq();
        assertThat(catalog.setPersonalSharing(uploader, sharedSourceId, false)).isTrue();
        long seqAfterUnshare = rooms.snapshot(roomId, listener.legacyLocalId()).eventSeq();
        assertThat(seqAfterUnshare).isGreaterThan(seqBeforeUnshare);

        // Listener's prior ticket now returns 403, new ticket is denied, uploader still retains full access
        assertThat(catalog.resolveStreamTicket(listener, beforeTicket.ticket()).httpStatus()).isEqualTo(403);
        assertThat(catalog.issuePlaybackTicket(listener, sharedRecId, 60_000L).ok()).isFalse();
        assertThat(catalog.issuePlaybackTicket(uploader, sharedRecId, 60_000L).ok()).isTrue();

        // Cross-node hint delivers PLAYBACK_ACCESS_CHANGED to listener on remoteNode with zero privacy leaks
        remoteNode.onRemoteHint(roomId, seqAfterUnshare);
        assertThat(remoteNode.awaitIdle(roomId, 5, SECONDS)).isTrue();
        List<JsonNode> newMsgs = listenerWs.messages().subList(msgCountBefore, listenerWs.messages().size());
        assertThat(newMsgs).anySatisfy(m -> {
            assertThat(m.path("responseType").asString()).isEqualTo("PLAYBACK_ACCESS_CHANGED");
            assertThat(m.at("/playbackAccessChanged/roomId").asString()).isEqualTo(roomId);
            assertThat(m.at("/playbackAccessChanged/recordingId").asString()).isEqualTo(sharedRecId);
            String raw = m.toString();
            assertThat(raw).doesNotContain(uploader.userId());
            assertThat(raw).doesNotContain(beforeTicket.ticket());
            assertThat(raw).doesNotContain("/api/catalog/stream/");
        });

        // Switch room away from sharedRecId -> re-share & unshare again must NOT emit event for switched room
        media.execute(cmd("SET_QUEUE_INDEX", roomId, listener.legacyLocalId(), Map.of("index", 1)), null, listener.userId());
        assertThat(catalog.setPersonalSharing(uploader, sharedSourceId, true)).isTrue();
        long seqOnOtherTrack = rooms.snapshot(roomId, listener.legacyLocalId()).eventSeq();
        assertThat(catalog.setPersonalSharing(uploader, sharedSourceId, false)).isTrue();
        assertThat(rooms.snapshot(roomId, listener.legacyLocalId()).eventSeq()).isEqualTo(seqOnOtherTrack);
    }

    // ==================== Step 2: C3-1 Resync Failure Recovery & Exhaustion ====================

    @Test
    void step2C31TransientSnapshotFailureRecoversBothPeersAndPersistentFailureClosesWith4008WithoutBlockingOtherRoom()
            throws Exception {
        String owner1 = "c31-own1-" + UUID.randomUUID();
        String guest1 = "c31-gst1-" + UUID.randomUUID();
        String room1 = createRoom(owner1, true);
        rooms.execute(cmd("ENTER", room1, owner1, Map.of()));
        rooms.execute(cmd("ENTER", room1, guest1, Map.of()));

        String owner2 = "c31-own2-" + UUID.randomUUID();
        String room2 = createRoom(owner2, true);
        rooms.execute(cmd("ENTER", room2, owner2, Map.of()));

        var failOnceRoom1 = new AtomicBoolean(false);
        var failAlwaysRoom1 = new AtomicBoolean(false);
        var reader = mock(RoomService.class);
        when(reader.snapshot(any(), any())).thenAnswer(inv -> {
            String rid = inv.getArgument(0);
            String cid = inv.getArgument(1);
            if (room1.equals(rid) && (failAlwaysRoom1.get() || failOnceRoom1.compareAndSet(true, false))) {
                throw new IllegalStateException("simulated db snapshot failure");
            }
            return rooms.snapshot(rid, cid);
        });

        RoomChannel ch = trackChannel(new RoomChannel(reader, media, eventStore, publisher, json));
        MockWs peerA = createMockWs();
        MockWs peerB = createMockWs();
        MockWs peerRoom2 = createMockWs();
        ch.handleTextMessage(peerA.session(), new TextMessage(json.writeValueAsString(cmd("FIRST_SEND", room1, owner1, Map.of()))));
        ch.handleTextMessage(peerB.session(), new TextMessage(json.writeValueAsString(cmd("FIRST_SEND", room1, guest1, Map.of()))));
        ch.handleTextMessage(peerRoom2.session(), new TextMessage(json.writeValueAsString(cmd("FIRST_SEND", room2, owner2, Map.of()))));
        assertThat(ch.awaitIdle(room1, 5, SECONDS)).isTrue();
        assertThat(ch.awaitIdle(room2, 5, SECONDS)).isTrue();

        // Part 1: Transient single snapshot failure affects only one turn; subsequent reconcile recovers BOTH peers
        long seqBeforeGap1 = rooms.snapshot(room1, owner1).eventSeq();
        rooms.execute(cmd("SET_ROOM_NAME", room1, owner1, Map.of("roomName", "gap-1")));
        assertThat(db.sql("DELETE FROM room_events WHERE room_id = ? AND seq > ?").params(room1, seqBeforeGap1).update())
                .isPositive();
        failOnceRoom1.set(true);
        ch.catchUpRoom(room1); // must NOT throw out of catchUpRoom
        assertThat(failOnceRoom1.get()).isFalse();

        long watermark1 = rooms.execute(cmd("SET_ROOM_NAME", room1, owner1, Map.of("roomName", "after-transient"))).latestSeq();
        ch.reconcileActiveRooms();
        assertThat(ch.awaitIdle(room1, 5, SECONDS)).isTrue();

        assertThat(peerA.open().get()).isTrue();
        assertThat(peerB.open().get()).isTrue();
        assertThat(ch.sender().deliveredSeq(peerA.session())).isEqualTo(watermark1);
        assertThat(ch.sender().deliveredSeq(peerB.session())).isEqualTo(watermark1);
        assertThat(peerA.messages().stream().anyMatch(m -> m.toString().contains("after-transient"))).isTrue();
        assertThat(peerB.messages().stream().anyMatch(m -> m.toString().contains("after-transient"))).isTrue();

        // Part 2: Persistent snapshot failure disconnects affected Room 1 peers with 4008 after bounded retries,
        // while Room 2 continues receiving events cleanly during reconcileActiveRooms
        long seqBeforeGap2 = rooms.snapshot(room1, owner1).eventSeq();
        rooms.execute(cmd("SET_ROOM_NAME", room1, owner1, Map.of("roomName", "gap-2")));
        assertThat(db.sql("DELETE FROM room_events WHERE room_id = ? AND seq > ?").params(room1, seqBeforeGap2).update())
                .isPositive();
        long room2Watermark = rooms.execute(cmd("SET_ROOM_NAME", room2, owner2, Map.of("roomName", "room2-healthy"))).latestSeq();

        failAlwaysRoom1.set(true);
        for (int turn = 0; turn < RoomChannel.MAX_RESYNC_FAILURES; turn++) {
            ch.reconcileActiveRooms();
        }
        assertThat(peerA.closedLatch().await(5, SECONDS)).isTrue();
        assertThat(peerB.closedLatch().await(5, SECONDS)).isTrue();
        assertThat(ch.awaitIdle(room1, 5, SECONDS)).isTrue();
        assertThat(ch.awaitIdle(room2, 5, SECONDS)).isTrue();

        assertThat(peerA.open().get()).isFalse();
        assertThat(peerB.open().get()).isFalse();
        assertThat(peerA.closeStatus().get()).isEqualTo(RoomChannel.CLOSE_RESYNC_FAILED);
        assertThat(peerB.closeStatus().get()).isEqualTo(RoomChannel.CLOSE_RESYNC_FAILED);
        assertThat(peerRoom2.open().get()).isTrue();
        assertThat(ch.sender().deliveredSeq(peerRoom2.session())).isEqualTo(room2Watermark);
        assertThat(peerRoom2.messages().stream().anyMatch(m -> m.toString().contains("room2-healthy"))).isTrue();
    }

    // ==================== Step 3: C3-2 / C1-1 / C1-2 / C2-1 Boundary & Control Tests ====================

    @Test
    void step3C32DeletionDuringResyncClosesResyncingPeerDeliversDeleteToNormalPeerAndIsolatesOtherRoom()
            throws Exception {
        String own1 = "c32-own1-" + UUID.randomUUID();
        String gst1 = "c32-gst1-" + UUID.randomUUID();
        String room1 = createRoom(own1, true);
        rooms.execute(cmd("ENTER", room1, own1, Map.of()));
        rooms.execute(cmd("ENTER", room1, gst1, Map.of()));

        String own2 = "c32-own2-" + UUID.randomUUID();
        String room2 = createRoom(own2, true);
        rooms.execute(cmd("ENTER", room2, own2, Map.of()));

        var pauseOnce = new AtomicBoolean(false);
        var inSnapshot = new CountDownLatch(1);
        var releaseSnapshot = new CountDownLatch(1);
        var reader = mock(RoomService.class);
        when(reader.snapshot(any(), any())).thenAnswer(inv -> {
            var snap = rooms.snapshot(inv.getArgument(0), inv.getArgument(1));
            if (room1.equals(inv.getArgument(0)) && pauseOnce.compareAndSet(true, false)) {
                inSnapshot.countDown();
                assertThat(releaseSnapshot.await(8, SECONDS)).isTrue();
            }
            return snap;
        });

        RoomChannel ch = trackChannel(new RoomChannel(reader, media, eventStore, publisher, json));
        MockWs resyncPeer = createMockWs();
        MockWs normalPeer = createMockWs();
        MockWs otherRoomPeer = createMockWs();
        ch.handleTextMessage(resyncPeer.session(), new TextMessage(json.writeValueAsString(cmd("FIRST_SEND", room1, gst1, Map.of()))));
        ch.handleTextMessage(otherRoomPeer.session(), new TextMessage(json.writeValueAsString(cmd("FIRST_SEND", room2, own2, Map.of()))));
        assertThat(ch.awaitIdle(room1, 5, SECONDS)).isTrue();
        assertThat(ch.awaitIdle(room2, 5, SECONDS)).isTrue();
        int resyncMsgsBeforeGap = resyncPeer.messages().size();

        // Create gap for resyncPeer
        long seqBeforeGap = rooms.snapshot(room1, own1).eventSeq();
        rooms.execute(cmd("SET_ROOM_NAME", room1, own1, Map.of("roomName", "gap-before-del")));
        assertThat(db.sql("DELETE FROM room_events WHERE room_id = ? AND seq > ?").params(room1, seqBeforeGap).update())
                .isPositive();

        pauseOnce.set(true);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var resyncFuture = pool.submit(() -> ch.catchUpRoom(room1));
            try {
                assertThat(inSnapshot.await(5, SECONDS)).isTrue();
                // Subscribe normalPeer and delete room1 while resyncPeer is mid-snapshot
                ch.handleTextMessage(normalPeer.session(), new TextMessage(json.writeValueAsString(cmd("FIRST_SEND", room1, own1, Map.of()))));
                assertThat(ch.sender().awaitSessionIdle(normalPeer.session(), 5, SECONDS)).isTrue();
                var deleted = rooms.execute(cmd("DELETE_ROOM", room1, own1, Map.of()));
                assertThat(deleted.code()).isEqualTo("0000");
                ch.afterExternalCommit(room1, deleted.latestSeq());
            } finally {
                releaseSnapshot.countDown();
            }
            resyncFuture.get(5, SECONDS);
        }

        assertThat(normalPeer.closedLatch().await(5, SECONDS)).isTrue();
        assertThat(resyncPeer.closedLatch().await(5, SECONDS)).isTrue();
        assertThat(ch.awaitIdle(room1, 5, SECONDS)).isTrue();
        assertThat(normalPeer.open().get()).isFalse();
        assertThat(resyncPeer.open().get()).isFalse();
        // Normal peer received deleted=true notice before close; resyncing peer got NO late snapshot
        assertThat(normalPeer.messages().stream()
                .anyMatch(m -> "ROOM_INFO".equals(m.path("responseType").asString())
                        && m.at("/roomInfo/deleted").asBoolean(false)))
                .isTrue();
        assertThat(resyncPeer.messages()).hasSize(resyncMsgsBeforeGap);

        // Other room continues updating normally
        long r2Seq = rooms.execute(cmd("SET_ROOM_NAME", room2, own2, Map.of("roomName", "room2-untouched"))).latestSeq();
        ch.afterExternalCommit(room2, r2Seq);
        assertThat(ch.awaitIdle(room2, 5, SECONDS)).isTrue();
        assertThat(otherRoomPeer.open().get()).isTrue();
        assertThat(otherRoomPeer.messages().stream().anyMatch(m -> m.toString().contains("room2-untouched"))).isTrue();
    }

    @Test
    void step3C11UncooperativeTimeoutsRestoreCapacityUnderStrictBoundedThreadCeiling() throws Exception {
        var cfg = new RoomStabilityConfig(
                64, 1_048_576, 4096, 33_554_432L,
                120L, 0L, 1, 1,
                1_800_000L, 32, 4, 100L, 256);
        var sender = new RoomSessionSender(cfg);
        var releaseStuck = new CountDownLatch(1);
        List<MockWs> stuckSockets = new ArrayList<>();
        try {
            int maxAllowance = sender.maxWriterThreads() - 1; // base=1 -> allowance=2, ceiling=3
            assertThat(sender.maxWriterThreads()).isEqualTo(3);

            // Trigger maxAllowance uncooperative stuck writes; healthy peer must STILL be served after each!
            for (int i = 0; i < maxAllowance; i++) {
                MockWs stuck = createMockWs();
                stuckSockets.add(stuck);
                CountDownLatch entered = new CountDownLatch(1);
                doAnswer(inv -> {
                    entered.countDown();
                    while (releaseStuck.getCount() > 0) {
                        try { releaseStuck.await(); } catch (InterruptedException ignored) {}
                    }
                    return null;
                }).when(stuck.session()).sendMessage(any());
                doAnswer(inv -> {
                    stuck.open().set(false);
                    stuck.closeStatus().compareAndSet(null, inv.getArgument(0));
                    stuck.closedLatch().countDown();
                    return null;
                }).when(stuck.session()).close(any(CloseStatus.class));

                assertThat(sender.enqueueDirect(stuck.session(), new TextMessage("{\"k\":" + i + "}")))
                        .isEqualTo(RoomSessionSender.EnqueueOutcome.ENQUEUED);
                assertThat(entered.await(3, SECONDS)).isTrue();
                assertThat(stuck.closedLatch().await(3, SECONDS)).isTrue();
                assertThat(stuck.closeStatus().get()).isEqualTo(RoomSessionSender.CLOSE_SEND_TIMEOUT);
            }

            assertThat(sender.stuckWriterCount()).isEqualTo(maxAllowance);
            assertThat(sender.currentWriterPoolSize()).isLessThanOrEqualTo(sender.maxWriterThreads());

            MockWs healthy = createMockWs();
            assertThat(sender.enqueueDirect(healthy.session(), new TextMessage("{\"responseType\":\"HEARTBEAT\"}")))
                    .isEqualTo(RoomSessionSender.EnqueueOutcome.ENQUEUED);
            assertThat(sender.awaitSessionIdle(healthy.session(), 1000, TimeUnit.MILLISECONDS)).isTrue();
            assertThat(healthy.messages()).hasSize(1);
            assertThat(sender.currentWriterPoolSize()).isLessThanOrEqualTo(sender.maxWriterThreads());

            // One more uncooperative stuck write occupies the last ceiling thread: pool size NEVER exceeds maxWriterThreads!
            MockWs ceilingStuck = createMockWs();
            stuckSockets.add(ceilingStuck);
            CountDownLatch ceilingEntered = new CountDownLatch(1);
            doAnswer(inv -> {
                ceilingEntered.countDown();
                while (releaseStuck.getCount() > 0) {
                    try { releaseStuck.await(); } catch (InterruptedException ignored) {}
                }
                return null;
            }).when(ceilingStuck.session()).sendMessage(any());
            assertThat(sender.enqueueDirect(ceilingStuck.session(), new TextMessage("{\"k\":\"ceiling\"}")))
                    .isEqualTo(RoomSessionSender.EnqueueOutcome.ENQUEUED);
            assertThat(ceilingEntered.await(3, SECONDS)).isTrue();
            assertThat(ceilingStuck.closedLatch().await(3, SECONDS)).isTrue();
            assertThat(sender.currentWriterPoolSize()).isLessThanOrEqualTo(sender.maxWriterThreads());
        } finally {
            releaseStuck.countDown();
            for (MockWs s : stuckSockets) {
                assertThat(sender.awaitSessionIdle(s.session(), 3, SECONDS)).isTrue();
            }
            assertThat(sender.stuckWriterCount()).isZero();
            assertThat(sender.activeSendCount()).isZero();
            assertThat(sender.globalPendingMessages()).isZero();
            sender.shutdown();
        }
    }

    @Test
    void step3C12BurstClosesAndDeleteRoomNeverDropDistinctSessionClose() throws Exception {
        var cfg = new RoomStabilityConfig(
                64, 1_048_576, 4096, 33_554_432L,
                150L, 0L, 1, 1,
                1_800_000L, 32, 4, 100L, 256);
        var sender = new RoomSessionSender(cfg);
        var releaseFirstClose = new CountDownLatch(1);
        var firstCloseStarted = new CountDownLatch(1);
        var closedCount = new java.util.concurrent.atomic.AtomicInteger();
        var all = new ArrayList<WebSocketSession>();
        try {
            for (int i = 0; i < 80; i++) {
                var ws = mock(WebSocketSession.class);
                var open = new AtomicBoolean(true);
                when(ws.getId()).thenReturn("burst-close-" + i);
                when(ws.isOpen()).thenAnswer(inv -> open.get());
                when(ws.getAttributes()).thenReturn(new ConcurrentHashMap<>());
                doAnswer(inv -> {
                    firstCloseStarted.countDown();
                    assertThat(releaseFirstClose.await(8, SECONDS)).isTrue();
                    if (open.compareAndSet(true, false)) {
                        closedCount.incrementAndGet();
                    }
                    return null;
                }).when(ws).close(any(CloseStatus.class));
                all.add(ws);
                sender.bindRoom(ws, "burst-room", () -> {});
                var action = sender.detachAndTerminate(ws,
                        i % 2 == 0 ? RoomSessionSender.CLOSE_SEND_TIMEOUT : CloseStatus.NORMAL);
                sender.executeCloseOutsideLock(action, false);
                // Duplicate call for same session is safely deduplicated
                sender.executeCloseOutsideLock(action, false);
                if (i == 0) {
                    assertThat(firstCloseStarted.await(3, SECONDS)).isTrue();
                }
            }
            releaseFirstClose.countDown();
            for (WebSocketSession ws : all) {
                assertThat(sender.awaitSessionIdle(ws, 5, SECONDS)).isTrue();
            }
            assertThat(closedCount.get()).isEqualTo(80);
            assertThat(sender.pendingCloseCount()).isZero();
            assertThat(sender.trackedMailboxCount()).isZero();
        } finally {
            releaseFirstClose.countDown();
            sender.shutdown();
        }
    }

    // ==================== Step 4: B7 / B6 / B5 Boundary & Control Tests ====================

    @Test
    void step4B7LateVoteRejectedAcrossLeaveReentryAndTimeoutEvictionOnSecondInstance() throws Exception {
        long t0 = 1_710_000_000_000L;
        memberLifecycle.setClock(Clock.fixed(Instant.ofEpochMilli(t0), ZoneOffset.UTC));
        var owner = newAuthUser("b7-owner");
        var guest = newAuthUser("b7-guest");
        String roomId = createQueuedControlledRoom(owner, "rec-midnight-rain-studio");
        assertThat(rooms.execute(cmd("ENTER", roomId, guest.legacyLocalId(), Map.of()), guest).code()).isEqualTo("0000");

        String songId = "rec-lantern-guitar";
        CatalogService pausedCatalog = mock(CatalogService.class);
        RecommendationService secondInstance = new RecommendationService(db, json, pausedCatalog, offlineModel, txManager);

        // Case 1: Active leave + immediate re-entry BEFORE late vote resumes -> member generation changed -> SecurityException
        var entered1 = new CountDownLatch(1);
        var resume1 = new CountDownLatch(1);
        when(pausedCatalog.findRecording(songId)).thenAnswer(inv -> {
            entered1.countDown();
            assertThat(resume1.await(8, SECONDS)).isTrue();
            return catalog.findRecording(songId);
        });

        try (var pool = Executors.newSingleThreadExecutor()) {
            var voteFuture = pool.submit(() -> secondInstance.castVote(guest, roomId, "", songId));
            try {
                assertThat(entered1.await(5, SECONDS)).isTrue();
                assertThat(rooms.execute(cmd("LEAVE", roomId, guest.legacyLocalId(), Map.of()), guest).code()).isEqualTo("0000");
                assertThat(rooms.execute(cmd("ENTER", roomId, guest.legacyLocalId(), Map.of()), guest).code()).isEqualTo("0000");
            } finally {
                resume1.countDown();
            }
            assertThatThrownBy(() -> voteFuture.get(5, SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(SecurityException.class);
        }
        assertThat(recommendations.listVotes(owner, roomId, "").tallies()).isEmpty();
        assertThat(secondInstance.listVotes(owner, roomId, "").tallies()).isEmpty();

        // Case 2: Timeout eviction + re-entry BEFORE late vote resumes -> SecurityException & zero votes on both instances
        var entered2 = new CountDownLatch(1);
        var resume2 = new CountDownLatch(1);
        when(pausedCatalog.findRecording(songId)).thenAnswer(inv -> {
            entered2.countDown();
            assertThat(resume2.await(8, SECONDS)).isTrue();
            return catalog.findRecording(songId);
        });

        try (var pool = Executors.newSingleThreadExecutor()) {
            var voteFuture = pool.submit(() -> secondInstance.castVote(guest, roomId, "", songId));
            try {
                assertThat(entered2.await(5, SECONDS)).isTrue();
                memberLifecycle.setClock(Clock.fixed(
                        Instant.ofEpochMilli(t0 + memberLifecycle.offlineTimeoutMs() + 5000L), ZoneOffset.UTC));
                assertThat(rooms.execute(cmd("HEARTBEAT", roomId, owner.legacyLocalId(), Map.of()), owner).code())
                        .isEqualTo("0000");
                assertThat(rooms.execute(cmd("ENTER", roomId, guest.legacyLocalId(), Map.of()), guest).code())
                        .isEqualTo("0000");
            } finally {
                resume2.countDown();
            }
            assertThatThrownBy(() -> voteFuture.get(5, SECONDS))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(SecurityException.class);
        }
        assertThat(recommendations.listVotes(owner, roomId, "").tallies()).isEmpty();
        var recResp = recommendations.recommendForRoom(owner, roomId, new GroupRecommendRequest(null, null, List.of(), List.of(), 10, false));
        assertThat(recResp.candidates().stream().filter(c -> songId.equals(c.recordingId())).findFirst().orElseThrow().voteCount())
                .isZero();
        var djResp = recommendations.recommendForDj(roomId, RecommendationService.canonicalRoundId(1L), List.of());
        assertThat(djResp.candidates().stream().filter(c -> songId.equals(c.recordingId())).findFirst().orElseThrow().voteCount())
                .isZero();

        // Case 3: Normal control — unbroken membership vote succeeds and is visible across both instances
        when(pausedCatalog.findRecording(songId)).thenAnswer(inv -> catalog.findRecording(songId));
        var okVotes = secondInstance.castVote(guest, roomId, "", songId);
        assertThat(okVotes.tallies()).hasSize(1);
        assertThat(recommendations.listVotes(owner, roomId, "").tallies()).hasSize(1);
    }

    @Test
    void step4B6ImportGuardsMemberGenerationTerminalStatesAndLegacyZeroGeneration() {
        var owner = newAuthUser("b6-owner");
        var guest = newAuthUser("b6-guest");
        String roomId = createQueuedControlledRoom(owner, "rec-midnight-rain-studio");
        assertThat(rooms.execute(cmd("ENTER", roomId, guest.legacyLocalId(), Map.of()), guest).code()).isEqualTo("0000");

        // 1. Completed job cannot be reopened or mutated by retrying earlier or new batch
        var job1 = imports.startJob(roomId, guest.legacyLocalId(), "https://example.invalid/p1", 2);
        var t0 = new PlaylistImportService.ImportTrack(0, "T0", "A", "https://example.invalid/t0.mp3", "audio", null);
        var t1 = new PlaylistImportService.ImportTrack(1, "T1", "A", "https://example.invalid/t1.mp3", "audio", null);
        var t2 = new PlaylistImportService.ImportTrack(2, "T2", "A", "https://example.invalid/t2.mp3", "audio", null);
        assertThat(imports.commitBatch(job1.jobId(), job1.cancelGeneration(), List.of(t0), false).committed()).isTrue();
        assertThat(imports.commitBatch(job1.jobId(), job1.cancelGeneration(), List.of(t1), true).committed()).isTrue();

        var completedSnap = imports.loadJob(job1.jobId());
        assertThat(completedSnap.status()).isEqualTo("completed");
        long seqAfterComplete = rooms.snapshot(roomId, owner.legacyLocalId()).eventSeq();
        int entriesAfterComplete = db.sql("SELECT COUNT(*) FROM playlist_import_entries WHERE job_id = ?")
                .param(job1.jobId()).query(Integer.class).single();
        int queueAfterComplete = db.sql("SELECT COUNT(*) FROM room_queue_items WHERE room_id = ?")
                .param(roomId).query(Integer.class).single();

        var retryCompleted = imports.commitBatch(job1.jobId(), job1.cancelGeneration(), List.of(t0, t2), false);
        assertThat(retryCompleted.committed()).isFalse();
        assertThat(retryCompleted.job().status()).isEqualTo("completed");
        assertThat(retryCompleted.job().parsedCount()).isEqualTo(completedSnap.parsedCount());
        assertThat(retryCompleted.job().addedCount()).isEqualTo(completedSnap.addedCount());
        assertThat(rooms.snapshot(roomId, owner.legacyLocalId()).eventSeq()).isEqualTo(seqAfterComplete);
        assertThat(db.sql("SELECT COUNT(*) FROM playlist_import_entries WHERE job_id = ?")
                .param(job1.jobId()).query(Integer.class).single()).isEqualTo(entriesAfterComplete);
        assertThat(db.sql("SELECT COUNT(*) FROM room_queue_items WHERE room_id = ?")
                .param(roomId).query(Integer.class).single()).isEqualTo(queueAfterComplete);

        // 2. Failed job stays terminal and rejects subsequent batches without mutating state
        var jobFailed = imports.startJob(roomId, guest.legacyLocalId(), "https://example.invalid/fail", 1);
        var badTrack = new PlaylistImportService.ImportTrack(0, "Bad", "", "", "audio", "unplayable");
        var failedRes = imports.commitBatch(jobFailed.jobId(), jobFailed.cancelGeneration(), List.of(badTrack), true);
        assertThat(failedRes.committed()).isTrue();
        assertThat(failedRes.job().status()).isEqualTo("failed");
        long seqAfterFail = rooms.snapshot(roomId, owner.legacyLocalId()).eventSeq();
        var retryFailed = imports.commitBatch(jobFailed.jobId(), jobFailed.cancelGeneration(), List.of(t2), true);
        assertThat(retryFailed.committed()).isFalse();
        assertThat(retryFailed.job().status()).isEqualTo("failed");
        assertThat(rooms.snapshot(roomId, owner.legacyLocalId()).eventSeq()).isEqualTo(seqAfterFail);

        // 3. Leave + re-entry rejects continuation due to memberGeneration change
        var jobReentry = imports.startJob(roomId, guest.legacyLocalId(), "https://example.invalid/reentry", 1);
        assertThat(rooms.execute(cmd("LEAVE", roomId, guest.legacyLocalId(), Map.of()), guest).code()).isEqualTo("0000");
        assertThat(rooms.execute(cmd("ENTER", roomId, guest.legacyLocalId(), Map.of()), guest).code()).isEqualTo("0000");
        var afterReentry = imports.commitBatch(jobReentry.jobId(), jobReentry.cancelGeneration(), List.of(t2), true);
        assertThat(afterReentry.committed()).isFalse();
        assertThat(afterReentry.job().status()).isEqualTo("cancelled");
        assertThat(db.sql("SELECT COUNT(*) FROM room_queue_items WHERE room_id = ?")
                .param(roomId).query(Integer.class).single()).isEqualTo(queueAfterComplete);

        // 4. Legacy pre-upgrade row with actor_member_generation=0 refuses to continue writing
        var jobLegacy = imports.startJob(roomId, guest.legacyLocalId(), "https://example.invalid/legacy", 1);
        db.sql("UPDATE playlist_import_jobs SET actor_member_generation = 0 WHERE job_id = ?")
                .param(jobLegacy.jobId()).update();
        var legacyRes = imports.commitBatch(jobLegacy.jobId(), jobLegacy.cancelGeneration(), List.of(t2), true);
        assertThat(legacyRes.committed()).isFalse();
        assertThat(legacyRes.job().status()).isEqualTo("cancelled");
        assertThat(db.sql("SELECT COUNT(*) FROM room_queue_items WHERE room_id = ?")
                .param(roomId).query(Integer.class).single()).isEqualTo(queueAfterComplete);
    }

    @Test
    void step4B5WsIdempotencyFingerprintDetectsImageAndLinkChangesAndReplaysEquivalentRetry() {
        var owner = newAuthUser("b5-owner");
        String roomId = createQueuedControlledRoom(owner, "rec-midnight-rain-studio");
        long gen = rooms.findMember(roomId, owner.legacyLocalId()).memberGeneration();

        Map<String, Object> baseItem = new HashMap<>();
        baseItem.put("id", "fp-item-1");
        baseItem.put("title", "FP Track");
        baseItem.put("artist", "FP Artist");
        baseItem.put("audioUrl", "https://example.invalid/fp1.mp3");
        baseItem.put("imageUrl", "https://example.invalid/cover-v1.png");
        baseItem.put("linkUrl", "https://example.invalid/page-v1");

        var first = media.execute(cmd("APPEND_QUEUE", roomId, owner.legacyLocalId(),
                Map.of("requestId", "req-fp-1", "items", List.of(baseItem))), gen, owner.userId());
        assertThat(first.latestSeq()).isPositive();
        long seqAfterFirst = rooms.snapshot(roomId, owner.legacyLocalId()).eventSeq();
        assertThat(db.sql("SELECT COUNT(*) FROM room_queue_items WHERE room_id = ?").param(roomId).query(Integer.class).single())
                .isEqualTo(2);

        // Equivalent retry (explicit default sourceType="audio") -> replays cleanly, zero new items or events
        Map<String, Object> equivalentItem = new HashMap<>(baseItem);
        equivalentItem.put("sourceType", "audio");
        var replay = media.execute(cmd("APPEND_QUEUE", roomId, owner.legacyLocalId(),
                Map.of("requestId", "req-fp-1", "items", List.of(equivalentItem))), gen, owner.userId());
        assertThat(replay.latestSeq()).isZero();
        assertThat(replay.replyToSender()).isNull();
        assertThat(rooms.snapshot(roomId, owner.legacyLocalId()).eventSeq()).isEqualTo(seqAfterFirst);

        // Changed imageUrl with same requestId -> E4009 conflict
        Map<String, Object> diffImage = new HashMap<>(baseItem);
        diffImage.put("imageUrl", "https://example.invalid/cover-v2.png");
        var imgConflict = media.execute(cmd("APPEND_QUEUE", roomId, owner.legacyLocalId(),
                Map.of("requestId", "req-fp-1", "items", List.of(diffImage))), gen, owner.userId());
        assertThat(json.writeValueAsString(imgConflict.replyToSender())).contains("E4009");
        assertThat(rooms.snapshot(roomId, owner.legacyLocalId()).eventSeq()).isEqualTo(seqAfterFirst);

        // Changed linkUrl with same requestId -> E4009 conflict
        Map<String, Object> diffLink = new HashMap<>(baseItem);
        diffLink.put("linkUrl", "https://example.invalid/page-v2");
        var linkConflict = media.execute(cmd("APPEND_QUEUE", roomId, owner.legacyLocalId(),
                Map.of("requestId", "req-fp-1", "items", List.of(diffLink))), gen, owner.userId());
        assertThat(json.writeValueAsString(linkConflict.replyToSender())).contains("E4009");
        assertThat(rooms.snapshot(roomId, owner.legacyLocalId()).eventSeq()).isEqualTo(seqAfterFirst);

        // Different requestId for same track -> commits normally as a distinct queue item
        var distinct = media.execute(cmd("APPEND_QUEUE", roomId, owner.legacyLocalId(),
                Map.of("requestId", "req-fp-2", "items", List.of(baseItem))), gen, owner.userId());
        assertThat(distinct.latestSeq()).isPositive();
        assertThat(db.sql("SELECT COUNT(*) FROM room_queue_items WHERE room_id = ?").param(roomId).query(Integer.class).single())
                .isEqualTo(3);
    }
}

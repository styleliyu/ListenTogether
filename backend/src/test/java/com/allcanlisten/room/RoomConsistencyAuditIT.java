package com.allcanlisten.room;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import com.allcanlisten.agent.AiDjService;
import com.allcanlisten.agent.MusicAgentService;
import com.allcanlisten.catalog.CatalogService;
import com.allcanlisten.catalog.SessionService;
import com.allcanlisten.recommend.OfflineModelRegistry;
import com.allcanlisten.recommend.RecommendationService;
import com.allcanlisten.recommend.RecommendModels.GroupRecommendRequest;
import com.allcanlisten.room.RoomAgentGateway.WhitelistedAction;
import org.junit.jupiter.api.BeforeEach;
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
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

// Opt in with -Dtest=RoomConsistencyAuditIT. No test-wide transaction: exercise the real commit boundaries.
@SpringBootTest(properties = {"app.dj.scheduler-enabled=false", "app.redis.enabled=false",
        "app.sync.reconcile-interval-ms=3600000", "app.agent.mode=local"})
class RoomConsistencyAuditIT {
    @MockitoSpyBean RoomService rooms;
    @MockitoSpyBean RoomEventStore events;
    @Autowired RoomMediaService media;
    @Autowired RoomAgentGateway gateway;
    @Autowired MusicAgentService agent;
    @Autowired AiDjService dj;
    @Autowired PlaylistImportService imports;
    @Autowired SessionService sessions;
    @Autowired RecommendationService recommendations;
    @Autowired OfflineModelRegistry model;
    @Autowired CatalogService catalog;
    @Autowired JdbcClient db;
    @Autowired JsonMapper json;
    @Autowired RoomEventPublisher publisher;

    final String owner = UUID.randomUUID().toString();
    final String member = UUID.randomUUID().toString();
    String id;
    RoomChannel channel;
    SessionService.AuthenticatedUser user;

    Map<String, String> track(String key) {
        return Map.of("id", key, "title", key, "audioUrl", "https://example.invalid/" + key + ".mp3");
    }

    RoomCommand cmd(String op, String actor, Map<String, ?> fields) {
        var body = new HashMap<String, Object>(fields);
        body.put("operateType", op);
        body.put("roomId", id);
        body.put("x-pt-local-id", actor);
        body.put("x-pt-stamp", System.currentTimeMillis());
        body.putIfAbsent("nickName", actor);
        return json.convertValue(body, RoomCommand.class);
    }

    @BeforeEach
    void setup() {
        // Isolate subscription state and drive reconciliation explicitly.
        channel = new RoomChannel(rooms, media, events, publisher, json);
        var issued = sessions.issueSession("owner", owner);
        user = sessions.authenticate("Bearer " + issued.token());
        var data = Map.of("infoType", "podcast", "audioUrl", track("a").get("audioUrl"),
                "queue", Map.of("items", List.of(track("a"), track("b")), "currentIndex", 0));
        id = (String) rooms.execute(cmd("CREATE", owner, Map.of("roomData", data, "roomName", "initial"))).data().get("roomId");
        for (String actor : List.of(owner, member)) {
            assertThat(rooms.execute(cmd("ENTER", actor, Map.of())).code()).isEqualTo("0000");
        }
    }

    List<String> items() {
        return gateway.readRoomQueue(id, owner).items().stream().map(RoomAgentGateway.QueueItemInfo::itemId).toList();
    }

    long seq() {
        return rooms.snapshot(id, owner).eventSeq();
    }

    void failEventAppend() {
        doThrow(new IllegalStateException("audit event failure")).when(events)
                .appendEvents(eq(id), anyLong(), anyList(), nullable(String.class), anyBoolean(), anyLong());
    }

    RoomAgentGateway.CommitResult addByAgent() {
        return gateway.applyWhitelistedPlan(id, owner, "agent-add", 1,
                List.of(new WhitelistedAction("ADD", "ai", "rec-lantern-guitar", "Lantern", "", "self_hosted", "")), "added");
    }

    @Test
    void manualWriteRollsBackOnEventFailure() {
        long before = seq();
        failEventAppend();
        assertThatThrownBy(() -> media.execute(cmd("APPEND_QUEUE", owner, Map.of("items", List.of(track("x"))))))
                .hasMessage("audit event failure");
        assertThat(items()).containsExactly("a", "b");
        assertThat(seq()).isEqualTo(before);
    }

    @Test
    void agentWriteRollsBackOnEventFailure() {
        long before = seq();
        failEventAppend();
        assertThatThrownBy(this::addByAgent).hasMessage("audit event failure");
        assertThat(seq()).isEqualTo(before);
        assertThat(gateway.lookupReceipt(id, owner, "agent-add")).isNull();
        assertThat(items()).containsExactly("a", "b");
    }

    @Test
    void djToggleRollsBackOnEventFailure() {
        long before = seq();
        failEventAppend();
        assertThatThrownBy(() -> gateway.setDjEnabled(id, owner, true, 3)).hasMessage("audit event failure");
        assertThat(seq()).isEqualTo(before);
        assertThat(gateway.readDjState(id, owner).enabled()).isFalse();
    }

    @Test
    void manualAddSurvivesAgentReadWriteWindow() throws Exception {
        var checked = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        doAnswer(call -> {
            List<RoomModels.QueueItem> next = call.getArgument(1);
            if (next.stream().anyMatch(i -> i.id().equals("ai"))) {
                checked.countDown();
                assertThat(resume.await(8, SECONDS)).isTrue();
            }
            return call.callRealMethod();
        }).when(rooms).replaceQueueItems(eq(id), anyList());
        try (var pool = Executors.newFixedThreadPool(2)) {
            var ai = pool.submit(this::addByAgent);
            assertThat(checked.await(5, SECONDS)).isTrue();
            var manual = pool.submit(() -> media.execute(cmd("APPEND_QUEUE", member, Map.of("items", List.of(track("manual"))))));
            try {
                manual.get(1, SECONDS);
            } catch (TimeoutException waitingForRoomLock) {
                // A correctly serialized writer can only finish after the first transaction releases the lock.
            } finally {
                resume.countDown();
            }
            assertThat(manual.get(5, SECONDS).latestSeq()).isPositive();
            RoomAgentGateway.CommitResult result;
            try {
                result = ai.get(5, SECONDS);
            } catch (ExecutionException ex) {
                fail("Agent failed with %s after manual success, persisted queue = %s",
                        ex.getCause().getClass().getSimpleName(), items());
                return;
            }
            assertThat(items()).contains("a", "b", "manual");
            if (result.ok()) assertThat(items()).containsOnlyOnce("ai");
            else assertThat(result.code()).isEqualTo("E4009");
        }
    }

    JsonNode preview(String prompt) {
        return json.valueToTree(agent.preview(user, owner, id, prompt, null, null));
    }

    @Test
    void receiptCannotReportSuccessForAnotherPlan() {
        var first = preview("来1首纯音乐");
        String key = first.get("requestId").asString();
        assertThat(agent.confirm(owner, first.get("planId").asString(), key).ok()).isTrue();
        var second = preview("来2首纯音乐");
        assertThat(second.get("operations").size()).isEqualTo(2);
        var before = items();
        var result = agent.confirm(owner, second.get("planId").asString(), key);
        assertThat(items()).isEqualTo(before);
        assertThat(result.code()).isEqualTo("E4009");
    }

    @Test
    void cancelAndConfirmCannotBothWin() throws Exception {
        String plan = preview("来1首纯音乐").get("planId").asString();
        var checked = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        doAnswer(call -> {
            checked.countDown();
            assertThat(resume.await(8, SECONDS)).isTrue();
            return call.callRealMethod();
        }).when(rooms).lockRoom(id);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var confirm = pool.submit(() -> agent.confirm(owner, plan, null));
            assertThat(checked.await(5, SECONDS)).isTrue();
            var cancel = pool.submit(() -> agent.cancel(owner, plan));
            try {
                cancel.get(1, SECONDS);
            } catch (TimeoutException waitingForPlanLock) {
                // A competing cancellation may wait for confirmation.
            } finally {
                resume.countDown();
            }
            if (cancel.get(5, SECONDS)) {
                assertThat(confirm.get(5, SECONDS).ok()).isFalse();
                assertThat(items()).containsExactly("a", "b");
            } else {
                assertThat(confirm.get(5, SECONDS).ok()).isTrue();
            }
        }
    }

    @Test
    void changedEnterNicknameConflictsWithReceipt() {
        var first = cmd("ENTER", member, Map.of("requestId", "retry", "nickName", "before"));
        var changed = cmd("ENTER", member, Map.of("requestId", "retry", "nickName", "after"));
        assertThat(rooms.execute(first).code()).isEqualTo("0000");
        assertThat(rooms.execute(changed).code()).isEqualTo("E4009");
    }

    @Test
    void wsRetryDoesNotAppendTwice() {
        var append = cmd("APPEND_QUEUE", owner, Map.of("requestId", "retry", "items", List.of(track("x"))));
        assertThat(media.execute(append).latestSeq()).isPositive();
        long once = seq();
        media.execute(append);
        assertThat(items()).containsExactly("a", "b", "x");
        assertThat(seq()).isEqualTo(once);
    }

    @Test
    void staleAutoMustNotSkipNewTrackAtReusedIndex() {
        var late = cmd("ADVANCE_QUEUE", member, Map.of("fromIndex", 0, "direction", "auto"));
        media.execute(cmd("SET_QUEUE_INDEX", owner, Map.of("index", 1)));
        media.execute(cmd("SET_QUEUE_INDEX", owner, Map.of("index", 0)));
        assertThat(gateway.readRoomQueue(id, owner).currentItemId()).isEqualTo("a");
        media.execute(late);
        assertThat(gateway.readRoomQueue(id, owner).currentItemId()).isEqualTo("a");
    }

    // R1 treats the switches independently. The older Node contract allowed either permission here.
    @Test
    void importPermissionAloneCannotGrantManualQueueWrite() {
        assertThat(rooms.execute(cmd("SET_ROOM_PERMISSIONS", owner, Map.of("permissions",
                Map.of("memberCanManageQueue", false, "memberCanImportPlaylist", true)))).code()).isEqualTo("0000");
        media.execute(cmd("APPEND_QUEUE", member, Map.of("items", List.of(track("x")))));
        assertThat(items()).containsExactly("a", "b");
    }

    @Test
    void differentRequestsForSameRecordingKeepDistinctItemIds() {
        for (String key : List.of("one", "two")) {
            var append = cmd("APPEND_QUEUE", owner, Map.of("requestId", key, "items", List.of(track("x"))));
            assertThat(media.execute(append).latestSeq()).isPositive();
        }
        assertThat(items()).hasSize(4).doesNotHaveDuplicates();
    }

    @Test
    void staleMembersDoNotOccupyLastSeatAfterHeartbeat() {
        for (int i = 0; i < 13; i++) {
            assertThat(rooms.execute(cmd("ENTER", "other" + i, Map.of())).code()).isEqualTo("0000");
        }
        // The legacy server drops guests with no heartbeat for 30 minutes on heartbeat/enter.
        db.sql("UPDATE room_members SET heartbeat_at = ? WHERE room_id = ? AND client_id = ?")
                .params(System.currentTimeMillis() - 3600000, id, member).update();
        assertThat(rooms.execute(cmd("HEARTBEAT", owner, Map.of())).code()).isEqualTo("0000");
        assertThat(rooms.execute(cmd("ENTER", "replacement", Map.of())).code()).isEqualTo("0000");
    }

    @Test
    void boundedNoticeSnapshotDoesNotLoseRecentEntries() {
        for (int i = 0; i < 60; i++) {
            var rename = cmd("SET_ROOM_NAME", owner, Map.of("roomName", "rename-" + i, "requestId", "name-" + i));
            assertThat(rooms.execute(rename).code()).isEqualTo("0000");
        }
        var notices = rooms.snapshot(id, owner).notices();
        assertThat(notices).hasSize(50);
        assertThat(notices.getLast().content()).endsWith("rename-59");
        for (String table : List.of("room_events", "room_notices", "room_command_receipts")) {
            int count = db.sql("SELECT COUNT(*) FROM " + table + " WHERE room_id = ?").param(id).query(Integer.class).single();
            System.out.printf("AUDIT_STORAGE %s=%d%n", table, count);
        }
    }

    @Test
    void importQueueChangesAreRecoverableByOtherNodes() {
        var job = imports.startJob(id, owner, "https://example.invalid/list", 1);
        long before = seq();
        var batch = imports.commitBatch(job.jobId(), job.cancelGeneration(), List.of(
                new PlaylistImportService.ImportTrack(0, "t", "", "https://example.invalid/t.mp3", "audio", null)), true);
        assertThat(batch.committed()).isTrue();
        assertThat(items()).hasSize(3);
        assertThat(events.fetchAfter(id, before)).extracting(RoomModels.RoomEventRow::eventKind).contains("NEW_STATUS");
    }

    @Test
    void djAppendRollsBackOnEventFailure() {
        gateway.setDjEnabled(id, owner, true, 3);
        long before = seq();
        failEventAppend();
        assertThatThrownBy(() -> dj.tickRoom(id, null)).hasMessage("audit event failure");
        assertThat(seq()).isEqualTo(before);
        assertThat(items()).containsExactly("a", "b");
    }

    @Test
    void profileChangeBetweenLastCheckAndDjCommitInvalidatesCandidate() {
        gateway.setDjEnabled(id, owner, true, 3);
        var before = recommendations.computeRoomContextSignature(id);
        var lease = gateway.claimDjRefillLease(id, "A", before.profileSignature(), before.grantSignature(), 5000);
        assertThat(lease.claimed()).isTrue();
        var song = recommendations.recommendForDj(id, "round", List.of()).candidates().getFirst();
        var checked = recommendations.computeRoomContextSignature(id);
        boolean playable = recommendations.isRecordingCommonlyPlayable(id, song.recordingId());
        assertThat(playable).isTrue();
        recommendations.clearProfile(user);
        assertThat(recommendations.computeRoomContextSignature(id).profileSignature()).isNotEqualTo(checked.profileSignature());
        var result = gateway.commitDjTailAppend(id, lease.generation(), lease.slot(), lease.taskId(),
                lease.baseQueueVersion(), lease.baseMemberVersion(), lease.baseProfileSig(), lease.baseGrantSig(),
                checked.profileSignature(), checked.grantSignature(), playable,
                new WhitelistedAction("ADD", null, song.recordingId(), song.title(), song.artist(), song.sourceKind(), ""), "audit");
        assertThat(result.committed()).isFalse();
        assertThat(items()).containsExactly("a", "b");
    }

    @Test
    void generationChangeRejectsOldPause() {
        gateway.setDjEnabled(id, owner, true, 3);
        var lease = gateway.claimDjRefillLease(id, "A", "p", "g", 5000);
        assertThat(lease.claimed()).isTrue();
        gateway.setDjEnabled(id, owner, false, 3);
        gateway.setDjEnabled(id, owner, true, 3);
        long before = seq();
        gateway.pauseDjForUnavailable(id, lease.generation(), lease.slot(), lease.taskId(), "PAUSED_MODEL_UNAVAILABLE", "old");
        assertThat(gateway.readDjState(id, owner).status()).isEqualTo("ACTIVE");
        assertThat(seq()).isEqualTo(before);
    }

    @Test
    void reclaimedLeaseRejectsOldPause() {
        gateway.setDjEnabled(id, owner, true, 3);
        var old = gateway.claimDjRefillLease(id, "A", "p", "g", 5000);
        assertThat(old.claimed()).isTrue();
        db.sql("UPDATE dj_refill_tasks SET lease_expires_at = 0 WHERE task_id = ?").param(old.taskId()).update();
        var next = gateway.claimDjRefillLease(id, "B", "p", "g", 5000);
        assertThat(next.claimed()).isTrue();
        assertThat(next.taskId()).isNotEqualTo(old.taskId());
        long before = seq();
        gateway.pauseDjForUnavailable(id, old.generation(), old.slot(), old.taskId(), "PAUSED_MODEL_UNAVAILABLE", "old");
        assertThat(gateway.readDjState(id, owner).status()).isEqualTo("ACTIVE");
        assertThat(seq()).isEqualTo(before);
    }

    @Test
    void secondRecommendationCacheReflectsCommittedVotes() {
        var other = new RecommendationService(db, json, catalog, model);
        var request = new GroupRecommendRequest("round", null, List.of(), List.of(), 10, false);
        var candidate = other.recommendForRoom(user, id, request).candidates().getFirst();
        assertThat(candidate.voteCount()).isZero();
        var votes = recommendations.castVote(user, id, "round", candidate.recordingId());
        assertThat(votes.tallies().getFirst().voteCount()).isOne();
        var read = other.recommendForRoom(user, id, request);
        assertThat(read.candidates()).filteredOn(c -> c.recordingId().equals(candidate.recordingId()))
                .singleElement().satisfies(c -> assertThat(c.voteCount()).isOne());
    }

    @Test
    void legacyIdentifierAloneDoesNotRestoreLoggedOutAccount() {
        sessions.logout(user);
        var fresh = sessions.issueSession("new device", owner);
        assertThat(fresh.userId()).isNotEqualTo(user.userId());
    }

    WebSocketSession subscribe(String actor) throws Exception {
        var session = mock(WebSocketSession.class);
        var open = new AtomicBoolean(true);
        when(session.isOpen()).thenAnswer(call -> open.get());
        when(session.getAttributes()).thenReturn(new ConcurrentHashMap<>());
        doAnswer(call -> { open.set(false); return null; }).when(session).close(any(CloseStatus.class));
        channel.handleTextMessage(session, new TextMessage(json.writeValueAsString(cmd("FIRST_SEND", actor, Map.of()))));
        assertThat(session.isOpen()).isTrue();
        return session;
    }

    @Test
    void oldSocketCannotWriteAfterSameMemberReenters() throws Exception {
        var old = subscribe(member);
        assertThat(rooms.execute(cmd("LEAVE", member, Map.of())).code()).isEqualTo("0000");
        assertThat(rooms.execute(cmd("ENTER", member, Map.of())).code()).isEqualTo("0000");
        var append = cmd("APPEND_QUEUE", member, Map.of("items", List.of(track("stale"))));
        channel.handleTextMessage(old, new TextMessage(json.writeValueAsString(append)));
        assertThat(items()).containsExactly("a", "b");
    }

    @Test
    void historicalLeaveDoesNotCloseNewSubscription() throws Exception {
        var old = subscribe(member);
        assertThat(rooms.execute(cmd("LEAVE", member, Map.of())).code()).isEqualTo("0000");
        assertThat(rooms.execute(cmd("ENTER", member, Map.of())).code()).isEqualTo("0000");
        var fresh = subscribe(member);
        channel.reconcileActiveRooms();
        assertThat(old.isOpen()).isFalse();
        assertThat(fresh.isOpen()).isTrue();
    }

    @Test
    void slowSocketDoesNotBlockNextRoomCommand() throws Exception {
        var slow = subscribe(member);
        assertThat(channel.awaitIdle(id, 5, SECONDS)).isTrue();
        var sending = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(call -> {
            sending.countDown();
            assertThat(release.await(8, SECONDS)).isTrue();
            return null;
        }).when(slow).sendMessage(any());
        try (var pool = Executors.newFixedThreadPool(2)) {
            var rename = pool.submit(() -> channel.execute(cmd("SET_ROOM_NAME", owner, Map.of("roomName", "new"))));
            try {
                assertThat(sending.await(5, SECONDS)).isTrue();
                var heartbeat = pool.submit(() -> channel.execute(cmd("HEARTBEAT", owner, Map.of())));
                try {
                    assertThat(heartbeat.get(1, SECONDS).code()).isEqualTo("0000");
                } catch (TimeoutException blocked) {
                    fail("Heartbeat blocked for 1s behind a suspended WS send");
                }
            } finally {
                release.countDown();
                rename.get(5, SECONDS);
            }
        }
    }

    @Test
    void sameRequestInParallelProducesOneRename() throws Exception {
        var rename = cmd("SET_ROOM_NAME", owner, Map.of("roomName", "new", "requestId", "same"));
        var gate = new CyclicBarrier(4);
        long before = seq();
        try (var pool = Executors.newFixedThreadPool(4)) {
            var results = pool.invokeAll(Collections.nCopies(4, (Callable<String>) () -> {
                gate.await(5, SECONDS);
                return rooms.execute(rename).code();
            }));
            for (var result : results) assertThat(result.get()).isEqualTo("0000");
        }
        assertThat(events.fetchAfter(id, before)).extracting(RoomModels.RoomEventRow::eventKind)
                .containsExactly("ROOM_INFO", "ROOM_NOTICE");
    }

    @Test
    void snapshotAndEventWatermarkDescribeSameQueue() {
        long before = seq();
        var once = new AtomicBoolean();
        doAnswer(call -> {
            if (once.compareAndSet(false, true)) {
                try (var pool = Executors.newSingleThreadExecutor()) {
                    var edit = pool.submit(() -> media.execute(cmd("APPEND_QUEUE", member, Map.of("items", List.of(track("x"))))));
                    assertThat(edit.get(5, SECONDS).latestSeq()).isGreaterThan(before);
                }
            }
            return call.callRealMethod();
        }).when(rooms).loadQueueIfPresent(any());
        var snapshot = rooms.snapshot(id, owner);
        assertThat(once).isTrue();
        JsonNode status = json.valueToTree(snapshot.status());
        int size = status.at("/queue/items").size();
        assertThat(size).isEqualTo(snapshot.eventSeq() == before ? 2 : 3);
    }
}

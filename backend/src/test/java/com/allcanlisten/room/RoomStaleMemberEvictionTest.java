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
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import com.allcanlisten.catalog.SessionService;
import com.allcanlisten.recommend.RecommendModels.GroupRecommendRequest;
import com.allcanlisten.recommend.RecommendationService;
import com.allcanlisten.room.RoomAgentGateway.WhitelistedAction;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

/**
 * 06c C2 standalone verification suite: controllable-clock timeout boundary, full-room
 * R0001 + two-instance seat race, multi-eviction close events, temp vs persistent owner,
 * vote & in-flight DJ invalidation, renewal-vs-eviction ordering, and atomic rollback.
 */
@SpringBootTest(properties = {
        "app.dj.scheduler-enabled=false",
        "app.redis.enabled=false",
        "app.sync.reconcile-interval-ms=3600000",
        "app.agent.mode=local"
})
class RoomStaleMemberEvictionTest {
    private static final long TIMEOUT_MS = RoomStabilityConfig.DEFAULT_MEMBER_OFFLINE_TIMEOUT_MS; // 30 minutes

    @Autowired RoomService rooms;
    @Autowired RoomTransactions tx;
    @Autowired RoomMemberLifecycle memberLifecycle;
    @Autowired RoomMediaService media;
    @Autowired RoomAgentGateway gateway;
    @Autowired SessionService sessions;
    @Autowired RecommendationService recommendations;
    @Autowired RoomEventPublisher publisher;
    @MockitoSpyBean RoomEventStore eventStore;
    @Autowired JdbcClient db;
    @Autowired JsonMapper json;

    private final List<RoomChannel> channelsToClose = new ArrayList<>();

    @AfterEach
    void tearDown() {
        memberLifecycle.resetClock();
        reset(eventStore);
        for (RoomChannel ch : channelsToClose) {
            ch.shutdown();
        }
        channelsToClose.clear();
    }

    private void setNow(long epochMs) {
        memberLifecycle.setClock(Clock.fixed(Instant.ofEpochMilli(epochMs), ZoneOffset.UTC));
    }

    private RoomChannel newChannel() {
        RoomChannel ch = new RoomChannel(rooms, media, eventStore, publisher, json, sessions, RoomSessionSender.withDefaults());
        channelsToClose.add(ch);
        return ch;
    }

    private RoomCommand cmd(String op, String roomId, String actor, Map<String, ?> extra) {
        var body = new HashMap<String, Object>(extra);
        body.put("operateType", op);
        if (roomId != null) body.put("roomId", roomId);
        body.put("x-pt-local-id", actor);
        body.put("x-pt-stamp", memberLifecycle.nowMs());
        body.putIfAbsent("nickName", actor);
        return json.convertValue(body, RoomCommand.class);
    }

    private String createRoom(String owner, SessionService.AuthenticatedUser authUser, boolean persistent) {
        var tA = Map.of("id", "a", "title", "Track A", "audioUrl", "https://example.invalid/a.mp3");
        var data = Map.of("infoType", "podcast", "audioUrl", tA.get("audioUrl"),
                "queue", Map.of("items", List.of(tA), "currentIndex", 0));
        return (String) rooms.execute(cmd("CREATE", null, owner,
                Map.of("roomData", data, "roomName", "c2-room", "isPersistent", persistent)), authUser).data().get("roomId");
    }

    private record MockWs(WebSocketSession session, AtomicBoolean open, CopyOnWriteArrayList<JsonNode> messages) {}

    private MockWs subscribe(RoomChannel ch, String roomId, String actor) throws Exception {
        var session = mock(WebSocketSession.class);
        var open = new AtomicBoolean(true);
        var messages = new CopyOnWriteArrayList<JsonNode>();
        when(session.getId()).thenReturn("ws-" + UUID.randomUUID());
        when(session.isOpen()).thenAnswer(inv -> open.get());
        when(session.getAttributes()).thenReturn(new ConcurrentHashMap<>());
        doAnswer(inv -> {
            messages.add(json.readTree(((TextMessage) inv.getArgument(0)).getPayload()));
            return null;
        }).when(session).sendMessage(any());
        doAnswer(inv -> { open.set(false); return null; }).when(session).close(any(CloseStatus.class));
        ch.handleTextMessage(session, new TextMessage(json.writeValueAsString(cmd("FIRST_SEND", roomId, actor, Map.of()))));
        assertThat(ch.awaitIdle(roomId, 5, SECONDS)).isTrue();
        assertThat(open.get()).isTrue();
        return new MockWs(session, open, messages);
    }

    @Test
    void controllableClockVerifiesBeforeExactAndAfterTimeoutBoundaryAndNoEventsOnPureRefresh() {
        long t0 = 1_700_000_000_000L;
        setNow(t0);
        String owner = "clk-own-" + UUID.randomUUID();
        String guest = "clk-gst-" + UUID.randomUUID();
        String guest2 = "clk-gst2-" + UUID.randomUUID();
        String roomId = createRoom(owner, null, false);

        assertThat(rooms.execute(cmd("ENTER", roomId, owner, Map.of())).code()).isEqualTo("0000");
        assertThat(rooms.execute(cmd("ENTER", roomId, guest, Map.of())).code()).isEqualTo("0000");
        long seqAfterJoin = rooms.snapshot(roomId, owner).eventSeq();

        // 1 ms BEFORE threshold: guest is still retained, pure refresh produces ZERO events/notices
        setNow(t0 + TIMEOUT_MS - 1);
        var hbBefore = rooms.execute(cmd("HEARTBEAT", roomId, owner, Map.of()));
        assertThat(hbBefore.code()).isEqualTo("0000");
        assertThat(hbBefore.latestSeq()).isZero();
        assertThat(rooms.loadMembers(roomId)).extracting(RoomModels.MemberRow::clientId).containsExactly(owner, guest);
        assertThat(rooms.snapshot(roomId, owner).eventSeq()).isEqualTo(seqAfterJoin);

        // EXACTLY AT threshold (now - heartbeatAt == TIMEOUT_MS): guest IS evicted
        setNow(t0 + TIMEOUT_MS);
        var hbExact = rooms.execute(cmd("HEARTBEAT", roomId, owner, Map.of()));
        assertThat(hbExact.code()).isEqualTo("0000");
        assertThat(hbExact.latestSeq()).isGreaterThan(seqAfterJoin);
        assertThat(rooms.loadMembers(roomId)).extracting(RoomModels.MemberRow::clientId).containsExactly(owner);

        // AFTER threshold (> TIMEOUT_MS): guest2 evicted on successful ENTER as well
        assertThat(rooms.execute(cmd("ENTER", roomId, guest2, Map.of())).code()).isEqualTo("0000");
        setNow(t0 + TIMEOUT_MS + TIMEOUT_MS + 1);
        assertThat(rooms.execute(cmd("ENTER", roomId, owner, Map.of())).code()).isEqualTo("0000");
        assertThat(rooms.loadMembers(roomId)).extracting(RoomModels.MemberRow::clientId).containsExactly(owner);
    }

    @Test
    void fullRoomReturnsR0001BeforeHeartbeatThenTwoInstancesRaceForSingleVacatedSeat() throws Exception {
        long t0 = 1_700_010_000_000L;
        setNow(t0);
        String owner = "cap-own-" + UUID.randomUUID();
        String stale = "cap-stale-" + UUID.randomUUID();
        String roomId = createRoom(owner, null, false);
        assertThat(rooms.execute(cmd("ENTER", roomId, owner, Map.of())).code()).isEqualTo("0000");
        assertThat(rooms.execute(cmd("ENTER", roomId, stale, Map.of())).code()).isEqualTo("0000");
        for (int i = 0; i < 13; i++) {
            assertThat(rooms.execute(cmd("ENTER", roomId, "seat-" + i, Map.of())).code()).isEqualTo("0000");
        }

        // Advance past timeout: only stale has old heartbeat; refresh others except stale
        setNow(t0 + TIMEOUT_MS + 10_000L);
        // Legacy contract: while 15 rows still exist, a new visitor receives R0001 before existing heartbeat cleans up
        assertThat(rooms.execute(cmd("ENTER", roomId, "early-visitor", Map.of())).code()).isEqualTo("R0001");

        // Owner heartbeats at t0 + 30min + 10s -> only stale (and the 13 others if not refreshed) would be evicted;
        // keep 13 others fresh so EXACTLY 1 seat opens up!
        db.sql("UPDATE room_members SET heartbeat_at = ? WHERE room_id = ? AND client_id <> ?")
                .params(t0 + TIMEOUT_MS + 5_000L, roomId, stale).update();
        assertThat(rooms.execute(cmd("HEARTBEAT", roomId, owner, Map.of())).code()).isEqualTo("0000");
        assertThat(rooms.loadMembers(roomId)).hasSize(14);

        // Two independent RoomService instances (simulating two nodes sharing DB) race for the single 15th seat
        RoomService instanceB = new RoomService(db, json, eventStore, memberLifecycle);
        CyclicBarrier barrier = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            Future<String> instAEnter = pool.submit(() -> {
                barrier.await(5, SECONDS);
                return rooms.execute(cmd("ENTER", roomId, "contender-A", Map.of())).code();
            });
            Future<String> instBEnter = pool.submit(() -> {
                barrier.await(5, SECONDS);
                return tx.inWriteTx(() -> instanceB.execute(cmd("ENTER", roomId, "contender-B", Map.of()))).code();
            });
            List<String> codes = List.of(instAEnter.get(5, SECONDS), instBEnter.get(5, SECONDS));
            assertThat(codes).containsExactlyInAnyOrder("0000", "R0001");
            assertThat(rooms.loadMembers(roomId)).hasSize(15);
        }
    }

    @Test
    void multipleEvictionsCloseEveryStaleSocketAndHandoverTempOwnerOnce() throws Exception {
        long t0 = 1_700_020_000_000L;
        setNow(t0);
        RoomChannel ch = newChannel();

        String owner = "multi-own-" + UUID.randomUUID();
        String stale1 = "multi-s1-" + UUID.randomUUID();
        String active1 = "multi-a1-" + UUID.randomUUID();
        String active2 = "multi-a2-" + UUID.randomUUID();
        String roomId = createRoom(owner, null, false);

        for (String actor : List.of(owner, stale1, active1, active2)) {
            assertThat(rooms.execute(cmd("ENTER", roomId, actor, Map.of())).code()).isEqualTo("0000");
        }
        MockWs ownerWs = subscribe(ch, roomId, owner);
        MockWs stale1Ws = subscribe(ch, roomId, stale1);
        MockWs active1Ws = subscribe(ch, roomId, active1);
        MockWs active2Ws = subscribe(ch, roomId, active2);

        // Advance 20 min and keep active1 fresh; then advance another 15 min so owner & stale1 are 35 min old
        setNow(t0 + 20L * 60_000L);
        assertThat(ch.execute(cmd("HEARTBEAT", roomId, active1, Map.of())).code()).isEqualTo("0000");

        setNow(t0 + 35L * 60_000L);
        var hb = ch.execute(cmd("HEARTBEAT", roomId, active2, Map.of()));
        assertThat(hb.code()).isEqualTo("0000");
        assertThat(ch.awaitIdle(roomId, 5, SECONDS)).isTrue();

        // BOTH stale sockets (owner AND stale1) must be closed — never just the last one!
        assertThat(ownerWs.open().get()).isFalse();
        assertThat(stale1Ws.open().get()).isFalse();
        assertThat(active1Ws.open().get()).isTrue();
        assertThat(active2Ws.open().get()).isTrue();

        // Temporary room owner handed over ONCE to earliest surviving member (active1 by joined_seq)
        assertThat(rooms.loadMembers(roomId)).extracting(RoomModels.MemberRow::clientId)
                .containsExactly(active1, active2);
        assertThat(rooms.execute(cmd("SET_ROOM_NAME", roomId, active1, Map.of("roomName", "by-active1"))).code())
                .isEqualTo("0000");
        assertThat(rooms.execute(cmd("SET_ROOM_NAME", roomId, active2, Map.of("roomName", "denied"))).code())
                .isEqualTo("E4003");
        // Evicted owner's late heartbeat cannot resurrect membership
        assertThat(rooms.execute(cmd("HEARTBEAT", roomId, owner, Map.of())).code()).isEqualTo("E4003");
        // Surviving members saw a single ROOM_INFO owner handover event
        long roomInfoCount = active2Ws.messages().stream()
                .filter(m -> "ROOM_INFO".equals(m.path("responseType").asString()))
                .count();
        assertThat(roomInfoCount).isEqualTo(1L);
    }

    @Test
    void persistentRoomRetainsOwnerAfterEvictionAndOldCloseDoesNotCloseReenteredSocket() throws Exception {
        long t0 = 1_700_030_000_000L;
        setNow(t0);
        RoomChannel ch = newChannel();

        String owner = "perm-own-" + UUID.randomUUID();
        String member = "perm-mem-" + UUID.randomUUID();
        String roomId = createRoom(owner, null, true);
        assertThat(rooms.execute(cmd("ENTER", roomId, owner, Map.of())).code()).isEqualTo("0000");
        assertThat(rooms.execute(cmd("ENTER", roomId, member, Map.of())).code()).isEqualTo("0000");
        MockWs oldOwnerWs = subscribe(ch, roomId, owner);

        // Advance past timeout; member heartbeats and evicts owner from persistent room
        setNow(t0 + TIMEOUT_MS + 5_000L);
        var hb = rooms.execute(cmd("HEARTBEAT", roomId, member, Map.of()));
        assertThat(hb.code()).isEqualTo("0000");
        assertThat(hb.data()).containsEntry("iamOwner", "N");
        // Member must NOT hijack persistent room ownership
        assertThat(rooms.execute(cmd("SET_ROOM_NAME", roomId, member, Map.of("roomName", "hijack"))).code())
                .isEqualTo("E4003");

        // Owner re-enters with a brand-new memberGeneration and opens a new socket BEFORE reconciliation catches up oldOwnerWs
        var reenter = rooms.execute(cmd("ENTER", roomId, owner, Map.of()));
        assertThat(reenter.code()).isEqualTo("0000");
        assertThat(reenter.data()).containsEntry("iamOwner", "Y");
        MockWs newOwnerWs = subscribe(ch, roomId, owner);

        // Reconciliation processes the historical close event: closes oldOwnerWs, preserves newOwnerWs!
        ch.reconcileActiveRooms();
        assertThat(ch.awaitIdle(roomId, 5, SECONDS)).isTrue();
        assertThat(oldOwnerWs.open().get()).isFalse();
        assertThat(newOwnerWs.open().get()).isTrue();
    }

    @Test
    void evictionRemovesStaleVotesInvalidatesInFlightDjAndOwnerEvictionDisablesDj() {
        long t0 = 1_700_040_000_000L;
        setNow(t0);

        String ownerLegacy = "dj-own-" + UUID.randomUUID();
        String voterLegacy = "dj-vot-" + UUID.randomUUID();
        var ownerAuth = sessions.authenticate("Bearer " + sessions.issueSession("owner", ownerLegacy).token());
        var voterAuth = sessions.authenticate("Bearer " + sessions.issueSession("voter", voterLegacy).token());

        String roomId = createRoom(ownerLegacy, ownerAuth, false);
        assertThat(rooms.execute(cmd("ENTER", roomId, ownerLegacy, Map.of()), ownerAuth).code()).isEqualTo("0000");
        assertThat(rooms.execute(cmd("ENTER", roomId, voterLegacy, Map.of()), voterAuth).code()).isEqualTo("0000");

        // Voter casts a vote for the first candidate
        var recReq = new GroupRecommendRequest("round-c2", null, List.of(), List.of(), 10, false);
        var cand = recommendations.recommendForRoom(voterAuth, roomId, recReq).candidates().getFirst();
        assertThat(recommendations.castVote(voterAuth, roomId, "round-c2", cand.recordingId())
                .tallies().getFirst().voteCount()).isEqualTo(1);

        // Enable DJ and claim an in-flight lease before eviction
        gateway.setDjEnabled(roomId, ownerLegacy, ownerAuth.userId(), true, 3);
        var sig = recommendations.computeRoomContextSignature(roomId);
        var lease = gateway.claimDjRefillLease(roomId, "inst-A", sig.profileSignature(), sig.grantSignature(), 10_000);
        assertThat(lease.claimed()).isTrue();

        // Advance past timeout; owner heartbeats and evicts voter -> vote deleted & memberVersion bumped
        setNow(t0 + TIMEOUT_MS + 1_000L);
        assertThat(rooms.execute(cmd("HEARTBEAT", roomId, ownerLegacy, Map.of()), ownerAuth).code()).isEqualTo("0000");

        Integer remainingVotes = db.sql("SELECT COUNT(*) FROM room_votes WHERE room_id = ? AND client_id = ?")
                .params(roomId, voterLegacy).query(Integer.class).single();
        assertThat(remainingVotes).isZero();

        // In-flight DJ commit with stale baseMemberVersion MUST be rejected
        var sigAfter = recommendations.computeRoomContextSignature(roomId);
        var djCommit = gateway.commitDjTailAppend(
                roomId, lease.generation(), lease.slot(), lease.taskId(),
                lease.baseQueueVersion(), lease.baseMemberVersion(),
                lease.baseProfileSig(), lease.baseGrantSig(),
                sigAfter.profileSignature(), sigAfter.grantSignature(), true,
                new WhitelistedAction("ADD", null, cand.recordingId(), cand.title(), cand.artist(), cand.sourceKind(), ""),
                "stale-member-evicted");
        assertThat(djCommit.committed()).isFalse();
        assertThat(djCommit.code()).isEqualTo("MEMBERS_CHANGED");
        assertThat(gateway.readRoomQueue(roomId, ownerLegacy, ownerAuth.userId()).items()).hasSize(1);

        // Now add a fresh member, claim a fresh DJ lease, then let owner go stale and be evicted by fresh member -> DJ disabled!
        String freshLegacy = "dj-fr-" + UUID.randomUUID();
        var freshAuth = sessions.authenticate("Bearer " + sessions.issueSession("fresh", freshLegacy).token());
        assertThat(rooms.execute(cmd("ENTER", roomId, freshLegacy, Map.of()), freshAuth).code()).isEqualTo("0000");
        var sig2 = recommendations.computeRoomContextSignature(roomId);
        var lease2 = gateway.claimDjRefillLease(roomId, "inst-A", sig2.profileSignature(), sig2.grantSignature(), 10_000);
        assertThat(lease2.claimed()).isTrue();

        setNow(t0 + 2 * TIMEOUT_MS + 2_000L);
        assertThat(rooms.execute(cmd("HEARTBEAT", roomId, freshLegacy, Map.of()), freshAuth).code()).isEqualTo("0000");
        assertThat(gateway.readDjState(roomId, freshLegacy, freshAuth.userId()).enabled()).isFalse();

        var djCommitAfterOwnerEvict = gateway.commitDjTailAppend(
                roomId, lease2.generation(), lease2.slot(), lease2.taskId(),
                lease2.baseQueueVersion(), lease2.baseMemberVersion(),
                lease2.baseProfileSig(), lease2.baseGrantSig(),
                sig2.profileSignature(), sig2.grantSignature(), true,
                new WhitelistedAction("ADD", null, cand.recordingId(), cand.title(), cand.artist(), cand.sourceKind(), ""),
                "owner-evicted");
        assertThat(djCommitAfterOwnerEvict.committed()).isFalse();
        assertThat(djCommitAfterOwnerEvict.code()).isEqualTo("DJ_DISABLED");
    }

    @Test
    void renewalAndEvictionRaceRespectsTransactionOrder() {
        long t0 = 1_700_050_000_000L;
        setNow(t0);

        // Order 1: member renews BEFORE peer's heartbeat -> member survives
        String a1 = "race-a1-" + UUID.randomUUID();
        String b1 = "race-b1-" + UUID.randomUUID();
        String room1 = createRoom(a1, null, false);
        assertThat(rooms.execute(cmd("ENTER", room1, a1, Map.of())).code()).isEqualTo("0000");
        assertThat(rooms.execute(cmd("ENTER", room1, b1, Map.of())).code()).isEqualTo("0000");

        setNow(t0 + TIMEOUT_MS + 1_000L);
        assertThat(rooms.execute(cmd("HEARTBEAT", room1, b1, Map.of())).code()).isEqualTo("0000");
        // b1's heartbeat refreshed b1 and evicted a1; now re-enter a1 and verify fresh b1 is NOT evicted by a1
        assertThat(rooms.execute(cmd("ENTER", room1, a1, Map.of())).code()).isEqualTo("0000");
        assertThat(rooms.loadMembers(room1)).extracting(RoomModels.MemberRow::clientId)
                .containsExactly(b1, a1);

        // Order 2: eviction commits BEFORE stale member's late heartbeat -> late heartbeat gets E4003 (no resurrection)
        setNow(t0 + 2 * TIMEOUT_MS + 2_000L);
        assertThat(rooms.execute(cmd("HEARTBEAT", room1, a1, Map.of())).code()).isEqualTo("0000");
        assertThat(rooms.execute(cmd("HEARTBEAT", room1, b1, Map.of())).code()).isEqualTo("E4003");
        assertThat(rooms.loadMembers(room1)).extracting(RoomModels.MemberRow::clientId).containsExactly(a1);
    }

    @Test
    void concurrentRenewalVsEvictionIsStrictlySerializedByRoomLock() throws Exception {
        long t0 = 1_700_055_000_000L;
        for (int round = 0; round < 6; round++) {
            setNow(t0);
            String keeper = "cr-keep-" + round + "-" + UUID.randomUUID();
            String stale = "cr-stale-" + round + "-" + UUID.randomUUID();
            String roomId = createRoom(keeper, null, false);
            assertThat(rooms.execute(cmd("ENTER", roomId, keeper, Map.of())).code()).isEqualTo("0000");
            assertThat(rooms.execute(cmd("ENTER", roomId, stale, Map.of())).code()).isEqualTo("0000");

            // Keep keeper fresh at t0 + 20m, advance to t0 + 35m so stale is overdue while keeper is fresh
            setNow(t0 + 20L * 60_000L);
            assertThat(rooms.execute(cmd("HEARTBEAT", roomId, keeper, Map.of())).code()).isEqualTo("0000");
            setNow(t0 + 35L * 60_000L);

            CyclicBarrier barrier = new CyclicBarrier(2);
            try (var pool = Executors.newFixedThreadPool(2)) {
                Future<RoomService.Result> renewF = pool.submit(() -> {
                    barrier.await(5, SECONDS);
                    return rooms.execute(cmd("HEARTBEAT", roomId, stale, Map.of()));
                });
                Future<RoomService.Result> evictF = pool.submit(() -> {
                    barrier.await(5, SECONDS);
                    return rooms.execute(cmd("HEARTBEAT", roomId, keeper, Map.of()));
                });
                RoomService.Result renewRes = renewF.get(5, SECONDS);
                RoomService.Result evictRes = evictF.get(5, SECONDS);
                assertThat(evictRes.code()).isEqualTo("0000");
                List<String> finalMembers = rooms.loadMembers(roomId).stream()
                        .map(RoomModels.MemberRow::clientId).toList();
                if ("0000".equals(renewRes.code())) {
                    // Renewal committed first: both must survive!
                    assertThat(finalMembers).containsExactly(keeper, stale);
                } else {
                    // Eviction committed first: late renewal rejected with E4003 and stale NOT resurrected!
                    assertThat(renewRes.code()).isEqualTo("E4003");
                    assertThat(finalMembers).containsExactly(keeper);
                }
            }
        }
    }

    @Test
    void eventWriteFailureRollsBackEvictionOwnerVotesDjVersionAndNotices() {
        long t0 = 1_700_060_000_000L;
        setNow(t0);

        String ownerLegacy = "rb-own-" + UUID.randomUUID();
        String memLegacy = "rb-mem-" + UUID.randomUUID();
        var ownerAuth = sessions.authenticate("Bearer " + sessions.issueSession("owner", ownerLegacy).token());
        var memAuth = sessions.authenticate("Bearer " + sessions.issueSession("member", memLegacy).token());

        String roomId = createRoom(ownerLegacy, ownerAuth, false);
        assertThat(rooms.execute(cmd("ENTER", roomId, ownerLegacy, Map.of()), ownerAuth).code()).isEqualTo("0000");
        assertThat(rooms.execute(cmd("ENTER", roomId, memLegacy, Map.of()), memAuth).code()).isEqualTo("0000");

        var recReq = new GroupRecommendRequest("round-rb", null, List.of(), List.of(), 10, false);
        var cand = recommendations.recommendForRoom(ownerAuth, roomId, recReq).candidates().getFirst();
        recommendations.castVote(ownerAuth, roomId, "round-rb", cand.recordingId());
        gateway.setDjEnabled(roomId, ownerLegacy, ownerAuth.userId(), true, 3);
        var sig = recommendations.computeRoomContextSignature(roomId);
        var lease = gateway.claimDjRefillLease(roomId, "inst-A", sig.profileSignature(), sig.grantSignature(), 10_000);
        assertThat(lease.claimed()).isTrue();

        long seqBefore = rooms.snapshot(roomId, ownerLegacy).eventSeq();
        long memberVersionBefore = db.sql("SELECT member_version FROM rooms WHERE id = ?").param(roomId).query(Long.class).single();
        int noticesBefore = db.sql("SELECT COUNT(*) FROM room_notices WHERE room_id = ?").param(roomId).query(Integer.class).single();

        // Advance clock past timeout and inject event store failure during eviction of owner
        setNow(t0 + TIMEOUT_MS + 5_000L);
        doThrow(new IllegalStateException("injected c2 event append failure"))
                .when(eventStore)
                .appendEventsWithCloseTargets(eq(roomId), anyLong(), anyList(), anyList(), anyBoolean(), anyLong());

        assertThatThrownBy(() -> rooms.execute(cmd("HEARTBEAT", roomId, memLegacy, Map.of()), memAuth))
                .hasMessage("injected c2 event append failure");

        // Verify complete atomic rollback of members, owner, votes, DJ state/tasks, member_version, notices, and event_seq
        assertThat(rooms.loadMembers(roomId)).extracting(RoomModels.MemberRow::clientId)
                .containsExactly(ownerLegacy, memLegacy);
        assertThat(db.sql("SELECT owner_id FROM rooms WHERE id = ?").param(roomId).query(String.class).single())
                .isEqualTo(ownerLegacy);
        assertThat(db.sql("SELECT COUNT(*) FROM room_votes WHERE room_id = ? AND client_id = ?")
                .params(roomId, ownerLegacy).query(Integer.class).single()).isEqualTo(1);
        assertThat(db.sql("SELECT dj_enabled FROM rooms WHERE id = ?").param(roomId).query(Boolean.class).single())
                .isTrue();
        assertThat(db.sql("SELECT status FROM dj_refill_tasks WHERE task_id = ?").param(lease.taskId()).query(String.class).single())
                .isEqualTo("CLAIMED");
        assertThat(db.sql("SELECT member_version FROM rooms WHERE id = ?").param(roomId).query(Long.class).single())
                .isEqualTo(memberVersionBefore);
        assertThat(db.sql("SELECT event_seq FROM rooms WHERE id = ?").param(roomId).query(Long.class).single())
                .isEqualTo(seqBefore);
        assertThat(db.sql("SELECT COUNT(*) FROM room_notices WHERE room_id = ?").param(roomId).query(Integer.class).single())
                .isEqualTo(noticesBefore);
    }
}

package com.allcanlisten.room;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import com.allcanlisten.agent.AiDjService;
import com.allcanlisten.agent.MusicAgentService;
import com.allcanlisten.catalog.CatalogService;
import com.allcanlisten.catalog.SessionService;
import com.allcanlisten.catalog.SessionService.AuthenticatedUser;
import com.allcanlisten.recommend.OfflineModelRegistry;
import com.allcanlisten.recommend.RecommendModels.GroupRecommendRequest;
import com.allcanlisten.recommend.RecommendationService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Default-verify regression suite locking in 06b counterexamples across steps 1–7.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "app.dj.scheduler-enabled=false",
                "app.redis.enabled=false",
                "app.sync.reconcile-interval-ms=3600000",
                "app.agent.mode=local"
        })
class RoomConsistencyRegressionTest {
    @LocalServerPort int port;
    @Autowired RoomService rooms;
    @Autowired RoomMediaService media;
    @Autowired RoomChannel channel;
    @Autowired RoomAgentGateway gateway;
    @Autowired PlaylistImportService imports;
    @Autowired MusicAgentService agent;
    @Autowired AiDjService dj;
    @Autowired OfflineModelRegistry offlineModel;
    @Autowired SessionService sessions;
    @Autowired CatalogService catalog;
    @Autowired RecommendationService recommendations;
    @Autowired JdbcClient db;
    @MockitoSpyBean RoomEventStore events;
    @Autowired JsonMapper json;

    private RoomCommand cmd(String op, String roomId, String actor, Map<String, ?> fields) {
        var body = new HashMap<String, Object>(fields);
        body.put("operateType", op);
        if (roomId != null) body.put("roomId", roomId);
        body.put("x-pt-local-id", actor);
        body.put("x-pt-stamp", System.currentTimeMillis());
        body.putIfAbsent("nickName", actor);
        return json.convertValue(body, RoomCommand.class);
    }

    private String createRoomWithTwoTracks(String ownerId, AuthenticatedUser ownerUser) {
        var tA = Map.of("id", "a", "title", "a", "audioUrl", "https://example.invalid/a.mp3");
        var tB = Map.of("id", "b", "title", "b", "audioUrl", "https://example.invalid/b.mp3");
        var data = Map.of("infoType", "podcast", "audioUrl", tA.get("audioUrl"),
                "queue", Map.of("items", List.of(tA, tB), "currentIndex", 0));
        return (String) rooms.execute(cmd("CREATE", null, ownerId, Map.of("roomData", data, "roomName", "reg-room")), ownerUser)
                .data().get("roomId");
    }

    private WebSocketSession mockSocket(AtomicBoolean open) throws Exception {
        var session = mock(WebSocketSession.class);
        when(session.isOpen()).thenAnswer(inv -> open.get());
        when(session.getAttributes()).thenReturn(new ConcurrentHashMap<>());
        doAnswer(inv -> { open.set(false); return null; }).when(session).close(any(CloseStatus.class));
        return session;
    }

    private static CloseStatus any(Class<CloseStatus> type) {
        return org.mockito.ArgumentMatchers.any(type);
    }

    @Test
    void importCancelPublishesOutboxEventAndRollsBackOnEventFailure() {
        String owner = "imp-own-" + UUID.randomUUID();
        String roomId = createRoomWithTwoTracks(owner, null);
        assertThat(rooms.execute(cmd("ENTER", roomId, owner, Map.of())).code()).isEqualTo("0000");

        var job = imports.startJob(roomId, owner, "https://example.invalid/pl", 2);
        long beforeFail = rooms.snapshot(roomId, owner).eventSeq();

        doThrow(new IllegalStateException("cancel event failure")).when(events)
                .appendEvents(eq(roomId), anyLong(), anyList(), nullable(String.class), anyBoolean(), anyLong());
        assertThatThrownBy(() -> imports.cancelRoomImport(roomId, owner))
                .hasMessage("cancel event failure");
        // Transaction rolled back: job remains 'started' and event_seq unchanged
        assertThat(imports.loadJob(job.jobId()).status()).isEqualTo("started");
        assertThat(rooms.snapshot(roomId, owner).eventSeq()).isEqualTo(beforeFail);

        // Reset stub and cancel cleanly: cancellation must be recoverable from room_events
        org.mockito.Mockito.reset(events);
        var cancelled = imports.cancelRoomImport(roomId, owner);
        assertThat(cancelled.status()).isEqualTo("cancelled");
        assertThat(events.fetchAfter(roomId, beforeFail))
                .extracting(RoomModels.RoomEventRow::eventKind)
                .contains("PLAYLIST_IMPORT_PROGRESS");
    }

    @Test
    void djPauseRollsBackOnEventFailure() {
        String owner = "dj-own-" + UUID.randomUUID();
        String roomId = createRoomWithTwoTracks(owner, null);
        assertThat(rooms.execute(cmd("ENTER", roomId, owner, Map.of())).code()).isEqualTo("0000");

        gateway.setDjEnabled(roomId, owner, true, 3);
        var lease = gateway.claimDjRefillLease(roomId, "inst-A", "p", "g", 5000);
        assertThat(lease.claimed()).isTrue();
        long before = rooms.snapshot(roomId, owner).eventSeq();

        doThrow(new IllegalStateException("pause event failure")).when(events)
                .appendEvents(eq(roomId), anyLong(), anyList(), nullable(String.class), anyBoolean(), anyLong());
        assertThatThrownBy(() -> gateway.pauseDjForUnavailable(
                roomId, lease.generation(), lease.slot(), lease.taskId(), "PAUSED_MODEL_UNAVAILABLE", "model down"))
                .hasMessage("pause event failure");

        org.mockito.Mockito.reset(events);
        assertThat(gateway.readDjState(roomId, owner).status()).isEqualTo("ACTIVE");
        assertThat(rooms.snapshot(roomId, owner).eventSeq()).isEqualTo(before);
    }

    @Test
    void reenteredMemberCannotConfirmStaleAgentPreview() {
        String ownerLegacy = "reent-own-" + UUID.randomUUID();
        String memberLegacy = "reent-mem-" + UUID.randomUUID();
        var ownerSession = sessions.issueSession("owner", ownerLegacy);
        var memberSession = sessions.issueSession("member", memberLegacy);
        var ownerUser = sessions.authenticate("Bearer " + ownerSession.token());
        var memberUser = sessions.authenticate("Bearer " + memberSession.token());

        String roomId = createRoomWithTwoTracks(ownerLegacy, ownerUser);
        assertThat(rooms.execute(cmd("ENTER", roomId, ownerLegacy, Map.of()), ownerUser).code()).isEqualTo("0000");
        assertThat(rooms.execute(cmd("ENTER", roomId, memberLegacy, Map.of()), memberUser).code()).isEqualTo("0000");

        var plan = json.valueToTree(agent.preview(memberUser, memberLegacy, roomId, "来1首纯音乐", null, null));
        // Member leaves and immediately re-enters with a fresh memberGeneration
        assertThat(rooms.execute(cmd("LEAVE", roomId, memberLegacy, Map.of()), memberUser).code()).isEqualTo("0000");
        assertThat(rooms.execute(cmd("ENTER", roomId, memberLegacy, Map.of()), memberUser).code()).isEqualTo("0000");

        var confirmRes = agent.confirm(memberUser, memberLegacy,
                plan.get("planId").asString(), plan.get("requestId").asString());
        assertThat(confirmRes.ok()).isFalse();
        assertThat(confirmRes.httpStatus()).isEqualTo(403);
        assertThat(confirmRes.code()).isEqualTo("E4003");
        assertThat(gateway.readRoomQueue(roomId, ownerLegacy, ownerUser.userId()).items()).hasSize(2);
    }

    @Test
    void authenticatedPrincipalBindingBlocksImpersonationCrossRoomAndLogoutStaleSocket() throws Exception {
        String aliceLegacy = "bind-a-" + UUID.randomUUID();
        String bobLegacy = "bind-b-" + UUID.randomUUID();
        var aliceIssued = sessions.issueSession("alice", aliceLegacy);
        var bobIssued = sessions.issueSession("bob", bobLegacy);
        var alice = sessions.authenticate("Bearer " + aliceIssued.token());
        var bob = sessions.authenticate("Bearer " + bobIssued.token());

        String room1 = createRoomWithTwoTracks(aliceLegacy, alice);
        String room2 = createRoomWithTwoTracks(bobLegacy, bob);
        var aliceEnter = rooms.execute(cmd("ENTER", room1, aliceLegacy, Map.of()), alice);
        assertThat(aliceEnter.code()).isEqualTo("0000");
        long aliceGen = ((Number) aliceEnter.data().get("memberGeneration")).longValue();
        assertThat(rooms.execute(cmd("ENTER", room2, bobLegacy, Map.of()), bob).code()).isEqualTo("0000");

        // 1. Unauthenticated caller forging Alice's legacy ID cannot rename Alice's authenticated room
        assertThat(rooms.execute(cmd("SET_ROOM_NAME", room1, aliceLegacy, Map.of("roomName", "hijacked")), null).code())
                .isEqualTo("E4003");

        // 2. Another session created with Alice's legacyLocalId gets a different userId and cannot enter/hijack Alice's seat
        var malloryIssued = sessions.issueSession("mallory", aliceLegacy);
        var mallory = sessions.authenticate("Bearer " + malloryIssued.token());
        assertThat(mallory.userId()).isNotEqualTo(alice.userId());
        assertThat(rooms.execute(cmd("ENTER", room1, aliceLegacy, Map.of()), mallory).code()).isEqualTo("E4003");

        // 3. Cross-room WebSocket write closes the socket and does not mutate room2
        var aliceOpen = new AtomicBoolean(true);
        var aliceWs = mockSocket(aliceOpen);
        channel.handleTextMessage(aliceWs, new TextMessage(json.writeValueAsString(Map.of(
                "operateType", "FIRST_SEND", "roomId", room1, "x-pt-local-id", aliceLegacy,
                "x-pt-stamp", System.currentTimeMillis(), "sessionToken", aliceIssued.token(),
                "memberGeneration", aliceGen))));
        assertThat(aliceOpen.get()).isTrue();

        channel.handleTextMessage(aliceWs, new TextMessage(json.writeValueAsString(Map.of(
                "operateType", "APPEND_QUEUE", "roomId", room2, "x-pt-local-id", aliceLegacy,
                "x-pt-stamp", System.currentTimeMillis(),
                "items", List.of(Map.of("id", "cross", "title", "cross", "audioUrl", "https://example.invalid/c.mp3"))))));
        assertThat(aliceOpen.get()).isFalse();
        assertThat(gateway.readRoomQueue(room2, bobLegacy, bob.userId()).items()).hasSize(2);

        // 4. Logout immediately invalidates an open authenticated WebSocket on next message
        var bobOpen = new AtomicBoolean(true);
        var bobWs = mockSocket(bobOpen);
        channel.handleTextMessage(bobWs, new TextMessage(json.writeValueAsString(Map.of(
                "operateType", "FIRST_SEND", "roomId", room2, "x-pt-local-id", bobLegacy,
                "x-pt-stamp", System.currentTimeMillis(), "sessionToken", bobIssued.token()))));
        assertThat(bobOpen.get()).isTrue();
        sessions.logout(bob);
        channel.handleTextMessage(bobWs, new TextMessage(json.writeValueAsString(Map.of(
                "operateType", "HEARTBEAT", "roomId", room2, "x-pt-local-id", bobLegacy,
                "x-pt-stamp", System.currentTimeMillis()))));
        assertThat(bobOpen.get()).isFalse();
    }

    @Test
    void faultInjectionAndGrantWritesBlockedByDefaultAndAgentRequiresBearerSession() {
        RestClient http = RestClient.create("http://127.0.0.1:" + port);
        String legacy = "iso-" + UUID.randomUUID();
        var issued = sessions.issueSession("owner", legacy);
        var owner = sessions.authenticate("Bearer " + issued.token());
        String roomId = createRoomWithTwoTracks(legacy, owner);
        rooms.execute(cmd("ENTER", roomId, legacy, Map.of()), owner);

        // Unauthenticated Agent preview with only x-pt-local-id must return 401
        assertThatThrownBy(() -> http.post().uri("/api/agent/preview")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("roomId", roomId, "prompt", "来1首纯音乐", "x-pt-local-id", legacy))
                .retrieve().body(Map.class))
                .isInstanceOf(RestClientResponseException.class)
                .satisfies(ex -> assertThat(((RestClientResponseException) ex).getStatusCode().value()).isEqualTo(401));

        // Unauthenticated DJ toggle with only x-pt-local-id must return 401
        assertThatThrownBy(() -> http.post().uri("/api/dj/rooms/" + roomId + "/toggle")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("enabled", true, "x-pt-local-id", legacy))
                .retrieve().body(Map.class))
                .isInstanceOf(RestClientResponseException.class)
                .satisfies(ex -> assertThat(((RestClientResponseException) ex).getStatusCode().value()).isEqualTo(401));

        // Test grant write must return 403 when fault-injection is disabled
        assertThatThrownBy(() -> http.post().uri("/api/catalog/grants/netease")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + issued.token())
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("status", "AUTHORIZED", "entitlement", "FULL"))
                .retrieve().body(Map.class))
                .isInstanceOf(RestClientResponseException.class)
                .satisfies(ex -> assertThat(((RestClientResponseException) ex).getStatusCode().value()).isEqualTo(403));

        // DJ fault-injection params must return 403 when fault-injection is disabled
        assertThatThrownBy(() -> http.post().uri("/api/dj/rooms/" + roomId + "/tick")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + issued.token())
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("simulateDelayMs", 500, "simulateModelUnavailable", true))
                .retrieve().body(Map.class))
                .isInstanceOf(RestClientResponseException.class)
                .satisfies(ex -> assertThat(((RestClientResponseException) ex).getStatusCode().value()).isEqualTo(403));
    }

    @Test
    void lostResponseCanRecoverReceiptAndDuplicateRecordingCopiesDeleteIndependently() {
        String ownerLegacy = "idem-own-" + UUID.randomUUID();
        var issued = sessions.issueSession("owner", ownerLegacy);
        var owner = sessions.authenticate("Bearer " + issued.token());
        String roomId = createRoomWithTwoTracks(ownerLegacy, owner);
        rooms.execute(cmd("ENTER", roomId, ownerLegacy, Map.of()), owner);

        // 1. Agent confirm succeeds, simulating lost HTTP response -> receipt endpoint recovers committed result
        var plan = json.valueToTree(agent.preview(owner, ownerLegacy, roomId, "来1首纯音乐", null, null));
        String planId = plan.get("planId").asString();
        String reqId = plan.get("requestId").asString();
        var confirmed = agent.confirm(owner, ownerLegacy, planId, reqId);
        assertThat(confirmed.ok()).isTrue();
        var recovered = agent.getReceipt(ownerLegacy, roomId, reqId);
        assertThat(recovered).isNotNull();
        assertThat(recovered.ok()).isTrue();
        assertThat(recovered.replayedFromReceipt()).isTrue();

        // 2. Two independent WS appends of the same track keep distinct itemIds and delete independently
        var track = Map.of("id", "dup-rec", "recordingId", "rec-lantern-guitar",
                "title", "Lantern", "audioUrl", "https://example.invalid/l.mp3");
        assertThat(media.execute(cmd("APPEND_QUEUE", roomId, ownerLegacy,
                Map.of("requestId", "ws-add-1", "items", List.of(track))), null, owner.userId()).latestSeq()).isPositive();
        assertThat(media.execute(cmd("APPEND_QUEUE", roomId, ownerLegacy,
                Map.of("requestId", "ws-add-2", "items", List.of(track))), null, owner.userId()).latestSeq()).isPositive();

        // Same WS requestId with different params rejected with E4009 without mutation
        var conflictWs = media.execute(cmd("APPEND_QUEUE", roomId, ownerLegacy,
                Map.of("requestId", "ws-add-2", "items", List.of(Map.of("id", "other", "title", "Other",
                        "audioUrl", "https://example.invalid/o.mp3")))), null, owner.userId());
        assertThat(conflictWs.replyToSender()).containsEntry("responseType", "OPERATION_ERROR");
        assertThat(conflictWs.latestSeq()).isZero();

        var qBeforeDelete = gateway.readRoomQueue(roomId, ownerLegacy, owner.userId()).items();
        var lanternIds = qBeforeDelete.stream()
                .filter(i -> "rec-lantern-guitar".equals(i.recordingId()))
                .map(RoomAgentGateway.QueueItemInfo::itemId)
                .toList();
        assertThat(lanternIds).hasSize(2).doesNotHaveDuplicates();

        // Delete ONLY the second copy -> first copy remains intact
        assertThat(media.execute(cmd("QUEUE_REMOVE_ITEM", roomId, ownerLegacy,
                Map.of("requestId", "ws-rm-1", "itemId", lanternIds.get(1))), null, owner.userId()).latestSeq()).isPositive();
        var remainingIds = gateway.readRoomQueue(roomId, ownerLegacy, owner.userId()).items().stream()
                .map(RoomAgentGateway.QueueItemInfo::itemId).toList();
        assertThat(remainingIds).contains(lanternIds.get(0)).doesNotContain(lanternIds.get(1));
    }

    @Test
    void expiredLeaseAndLateGrantRevocationCannotCommitDjCandidate() {
        String ownerLegacy = "dj4-own-" + UUID.randomUUID();
        var issued = sessions.issueSession("owner", ownerLegacy);
        var owner = sessions.authenticate("Bearer " + issued.token());
        catalog.upsertProviderGrant(owner, "netease", "AUTHORIZED", "FULL", "CN", 60_000L);
        String roomId = createRoomWithTwoTracks(ownerLegacy, owner);
        rooms.execute(cmd("ENTER", roomId, ownerLegacy, Map.of()), owner);
        gateway.setDjEnabled(roomId, ownerLegacy, owner.userId(), true, 3);

        // 1. Grant expires/revokes AFTER caller's pre-check -> live lock check inside commit rejects candidate
        var sigBefore = recommendations.computeRoomContextSignature(roomId);
        var lease1 = gateway.claimDjRefillLease(roomId, "inst-A", sigBefore.profileSignature(), sigBefore.grantSignature(), 5000);
        assertThat(lease1.claimed()).isTrue();
        var sigChecked = recommendations.computeRoomContextSignature(roomId);
        assertThat(recommendations.isRecordingCommonlyPlayable(roomId, "rec-skyline-echo")).isTrue();
        // Revoke netease grant right after pre-check
        catalog.upsertProviderGrant(owner, "netease", "REVOKED", "FULL", "CN", -1000L);
        var commitAfterRevoke = gateway.commitDjTailAppend(
                roomId, lease1.generation(), lease1.slot(), lease1.taskId(),
                lease1.baseQueueVersion(), lease1.baseMemberVersion(),
                lease1.baseProfileSig(), lease1.baseGrantSig(),
                sigChecked.profileSignature(), sigChecked.grantSignature(), true,
                new RoomAgentGateway.WhitelistedAction("ADD", null, "rec-skyline-echo", "Skyline Echo", "Artist", "platform", ""),
                "late-grant-revoke");
        assertThat(commitAfterRevoke.committed()).isFalse();
        assertThat(commitAfterRevoke.code()).isEqualTo("GRANTS_CHANGED");
        assertThat(gateway.readRoomQueue(roomId, ownerLegacy, owner.userId()).items()).hasSize(2);

        // 2. Expired lease cannot commit even before another instance reclaims it
        var sigFresh = recommendations.computeRoomContextSignature(roomId);
        var lease2 = gateway.claimDjRefillLease(roomId, "inst-A", sigFresh.profileSignature(), sigFresh.grantSignature(), 5000);
        assertThat(lease2.claimed()).isTrue();
        db.sql("UPDATE dj_refill_tasks SET lease_expires_at = 0 WHERE task_id = ?").param(lease2.taskId()).update();
        var commitAfterExpiry = gateway.commitDjTailAppend(
                roomId, lease2.generation(), lease2.slot(), lease2.taskId(),
                lease2.baseQueueVersion(), lease2.baseMemberVersion(),
                lease2.baseProfileSig(), lease2.baseGrantSig(),
                sigFresh.profileSignature(), sigFresh.grantSignature(), true,
                new RoomAgentGateway.WhitelistedAction("ADD", null, "rec-lantern-guitar", "Lantern Drift", "Warm Strings", "self_hosted", ""),
                "expired-lease");
        assertThat(commitAfterExpiry.committed()).isFalse();
        assertThat(commitAfterExpiry.code()).isEqualTo("LEASE_LOST");
        assertThat(gateway.readRoomQueue(roomId, ownerLegacy, owner.userId()).items()).hasSize(2);
    }

    @Test
    void playEpochGuardsStaleCallbacksAndControlledTracksPropagateRecordingId() {
        String ownerLegacy = "ep5-own-" + UUID.randomUUID();
        var issued = sessions.issueSession("owner", ownerLegacy);
        var owner = sessions.authenticate("Bearer " + issued.token());
        String roomId = createRoomWithTwoTracks(ownerLegacy, owner);
        var enterRes = rooms.execute(cmd("ENTER", roomId, ownerLegacy, Map.of()), owner);
        assertThat(((Number) enterRes.data().get("playEpoch")).longValue()).isEqualTo(1L);

        // Append a controlled catalog recording via Agent
        var plan = json.valueToTree(agent.preview(owner, ownerLegacy, roomId, "来1首夜间写代码的纯音乐", null, null));
        var confirm = agent.confirm(owner, ownerLegacy, plan.get("planId").asString(), plan.get("requestId").asString());
        assertThat(confirm.ok()).isTrue();

        // Switch 0 -> 1 (epoch 2) -> 0 (epoch 3)
        media.execute(cmd("SET_QUEUE_INDEX", roomId, ownerLegacy, Map.of("index", 1)), null, owner.userId());
        media.execute(cmd("SET_QUEUE_INDEX", roomId, ownerLegacy, Map.of("index", 0)), null, owner.userId());
        var snap3 = rooms.snapshot(roomId, ownerLegacy);
        assertThat(((Number) snap3.status().get("playEpoch")).longValue()).isEqualTo(3L);

        // Stale SET_PLAYER & ADVANCE_QUEUE carrying old playEpoch=1 must be ignored
        var stalePlayer = media.execute(cmd("SET_PLAYER", roomId, ownerLegacy, Map.of(
                "playStatus", "PAUSED", "speedRate", "1", "contentStamp", 5000.0,
                "playEpoch", 1L, "itemId", "a")), null, owner.userId());
        assertThat(stalePlayer.broadcasts()).isEmpty();
        var staleAdvance = media.execute(cmd("ADVANCE_QUEUE", roomId, ownerLegacy, Map.of(
                "fromIndex", 0, "direction", "auto", "playEpoch", 1L, "fromItemId", "a")), null, owner.userId());
        assertThat(staleAdvance.broadcasts()).isEmpty();
        assertThat(gateway.readRoomQueue(roomId, ownerLegacy, owner.userId()).currentItemId()).isEqualTo("a");

        // Current playEpoch=3 ADVANCE_QUEUE succeeds -> switches to index 1 (epoch 4)
        var validAdvance = media.execute(cmd("ADVANCE_QUEUE", roomId, ownerLegacy, Map.of(
                "fromIndex", 0, "direction", "auto", "playEpoch", 3L, "fromItemId", "a")), null, owner.userId());
        assertThat(validAdvance.latestSeq()).isPositive();
        assertThat(gateway.readRoomQueue(roomId, ownerLegacy, owner.userId()).currentItemId()).isEqualTo("b");

        // Switch to Agent controlled track at index 2 (epoch 5) -> room.content exposes recordingId, no direct playback URL
        var switchToAgent = media.execute(cmd("SET_QUEUE_INDEX", roomId, ownerLegacy, Map.of("index", 2)), null, owner.userId());
        assertThat(switchToAgent.latestSeq()).isPositive();
        var snap5 = rooms.snapshot(roomId, ownerLegacy);
        assertThat(((Number) snap5.status().get("playEpoch")).longValue()).isEqualTo(5L);
        var contentNode = json.valueToTree(snap5.status().get("content"));
        assertThat(contentNode.path("recordingId").asString()).isNotBlank();
        assertThat(contentNode.path("audioUrl").asString()).isEmpty();

        // Legacy epoch-less auto-advance on controlled track before duration expiry must be rejected
        var prematureLegacyAuto = media.execute(cmd("ADVANCE_QUEUE", roomId, ownerLegacy, Map.of(
                "fromIndex", 2, "direction", "auto")), null, owner.userId());
        assertThat(prematureLegacyAuto.broadcasts()).isEmpty();
    }

    @Test
    void reconnectAfterLeaveReceivesConsistentSnapshotAndOnlyNewerEvents() throws Exception {
        String ownerLegacy = "rec6-own-" + UUID.randomUUID();
        String memberLegacy = "rec6-mem-" + UUID.randomUUID();
        var owner = sessions.authenticate("Bearer " + sessions.issueSession("owner", ownerLegacy).token());
        var member = sessions.authenticate("Bearer " + sessions.issueSession("member", memberLegacy).token());
        String roomId = createRoomWithTwoTracks(ownerLegacy, owner);
        rooms.execute(cmd("ENTER", roomId, ownerLegacy, Map.of()), owner);
        var enter1 = rooms.execute(cmd("ENTER", roomId, memberLegacy, Map.of()), member);
        long gen1 = ((Number) enter1.data().get("memberGeneration")).longValue();

        // Leave and re-enter with a newer memberGeneration
        assertThat(rooms.execute(cmd("LEAVE", roomId, memberLegacy, Map.of("memberGeneration", gen1)), member).code()).isEqualTo("0000");
        var enter2 = rooms.execute(cmd("ENTER", roomId, memberLegacy, Map.of()), member);
        long gen2 = ((Number) enter2.data().get("memberGeneration")).longValue();
        assertThat(gen2).isGreaterThan(gen1);

        var snap = rooms.snapshot(roomId, memberLegacy);
        assertThat(snap).isNotNull();
        assertThat(snap.memberGeneration()).isEqualTo(gen2);
        long watermark = snap.eventSeq();

        // Append a new track after snapshot -> fetchAfter(watermark) returns strictly newer events
        var addRes = media.execute(cmd("APPEND_QUEUE", roomId, ownerLegacy, Map.of(
                "requestId", "rec6-add",
                "items", List.of(Map.of("id", "c", "title", "Track C", "audioUrl", "https://example.invalid/c.mp3")))),
                null, owner.userId());
        assertThat(addRes.latestSeq()).isGreaterThan(watermark);
        var after = events.fetchAfter(roomId, watermark);
        assertThat(after).isNotEmpty();
        assertThat(after).allSatisfy(row -> assertThat(row.seq()).isGreaterThan(watermark));
        assertThat(after).noneMatch(row -> memberLegacy.equals(row.closeClientId()));
    }

    @Test
    void crossInstanceVotesAndUnifiedDjRoundDriveNextSelection() {
        String ownerLegacy = "v7-own-" + UUID.randomUUID();
        String memberLegacy = "v7-mem-" + UUID.randomUUID();
        var owner = sessions.authenticate("Bearer " + sessions.issueSession("owner", ownerLegacy).token());
        var member = sessions.authenticate("Bearer " + sessions.issueSession("member", memberLegacy).token());
        String roomId = createRoomWithTwoTracks(ownerLegacy, owner);
        rooms.execute(cmd("ENTER", roomId, ownerLegacy, Map.of()), owner);
        rooms.execute(cmd("ENTER", roomId, memberLegacy, Map.of()), member);

        var otherNodeRec = new RecommendationService(db, json, catalog, offlineModel);
        var defaultReq = new GroupRecommendRequest("", null, List.of(), List.of(), 10, false);

        // Warm cache on second instance -> 0 votes on the lowest-ranked candidate
        var initial = otherNodeRec.recommendForRoom(owner, roomId, defaultReq);
        assertThat(initial.candidates()).hasSizeGreaterThanOrEqualTo(2);
        String targetRecId = initial.candidates().getLast().recordingId();
        String defaultRound = initial.roundId();
        assertThat(initial.candidates().getLast().voteCount()).isZero();

        // Owner & member vote on the default room round via primary instance
        var v1 = recommendations.castVote(owner, roomId, "", targetRecId);
        assertThat(v1.roundId()).isEqualTo(defaultRound);
        var afterVote1 = otherNodeRec.recommendForRoom(member, roomId, defaultReq);
        assertThat(afterVote1.cacheHit()).isFalse();
        assertThat(afterVote1.candidates()).filteredOn(c -> targetRecId.equals(c.recordingId()))
                .singleElement().satisfies(c -> assertThat(c.voteCount()).isEqualTo(1));

        // Second identical read hits hot cache with voteCount=1
        var hotHit = otherNodeRec.recommendForRoom(member, roomId, defaultReq);
        assertThat(hotHit.cacheHit()).isTrue();
        assertThat(hotHit.candidates()).filteredOn(c -> targetRecId.equals(c.recordingId()))
                .singleElement().satisfies(c -> assertThat(c.voteCount()).isEqualTo(1));

        // Member votes too -> 2 votes -> DJ enables & ticks using the SAME canonical round -> picks targetRecId!
        recommendations.castVote(member, roomId, "", targetRecId);
        var djState = dj.toggleDj(roomId, ownerLegacy, owner.userId(), true, 3);
        assertThat(djState.voteRoundId()).isEqualTo(defaultRound);
        var tick = dj.tickRoom(roomId, AiDjService.DjTickOptions.DEFAULT);
        assertThat(tick.appended()).isTrue();
        assertThat(tick.recordingId()).isEqualTo(targetRecId);

        // Withdraw / leave visibility on a fresh round: member casts vote, then leaves -> second instance immediately sees 0
        var nextRoundView = otherNodeRec.recommendForRoom(owner, roomId, defaultReq);
        String nextRec = nextRoundView.candidates().getFirst().recordingId();
        recommendations.castVote(member, roomId, "", nextRec);
        assertThat(otherNodeRec.recommendForRoom(owner, roomId, defaultReq).candidates())
                .filteredOn(c -> nextRec.equals(c.recordingId()))
                .singleElement().satisfies(c -> assertThat(c.voteCount()).isEqualTo(1));

        assertThat(rooms.execute(cmd("LEAVE", roomId, memberLegacy, Map.of()), member).code()).isEqualTo("0000");
        assertThat(otherNodeRec.recommendForRoom(owner, roomId, defaultReq).candidates())
                .filteredOn(c -> nextRec.equals(c.recordingId()))
                .singleElement().satisfies(c -> assertThat(c.voteCount()).isZero());
    }
}

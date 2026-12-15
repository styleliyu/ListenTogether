package com.allcanlisten.agent;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import com.allcanlisten.agent.AiDjService.DjTickOptions;
import com.allcanlisten.agent.AiDjService.DjTickOutcome;
import com.allcanlisten.catalog.CatalogService;
import com.allcanlisten.catalog.SessionService;
import com.allcanlisten.catalog.SessionService.AuthenticatedUser;
import com.allcanlisten.recommend.RecommendModels.ProfileUpdateRequest;
import com.allcanlisten.recommend.RecommendationService;
import com.allcanlisten.room.RoomAgentGateway;
import com.allcanlisten.room.RoomAgentGateway.WhitelistedAction;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "app.dj.scheduler-enabled=false")
class AiDjServiceTest {
    @LocalServerPort int port;
    @Autowired AiDjService dj;
    @Autowired RoomAgentGateway gateway;
    @Autowired RecommendationService recommend;
    @Autowired CatalogService catalog;
    @Autowired SessionService sessions;
    @Autowired JdbcClient db;

    private record Fixture(
            String roomId,
            AuthenticatedUser owner,
            AuthenticatedUser bob,
            AuthenticatedUser carol,
            String bobGuestId) {}

    private RestClient http() {
        return RestClient.create("http://127.0.0.1:" + port);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> roomOperate(Map<String, Object> body) {
        return http().post().uri("/api/room-operate")
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .retrieve()
                .body(Map.class);
    }

    @SuppressWarnings("unchecked")
    private Fixture createRoom(String prefix) {
        String aLeg = prefix + "-owner";
        String bLeg = prefix + "-bob";
        String cLeg = prefix + "-carol";
        var owner = sessions.authenticate("Bearer " + sessions.issueSession("Owner", aLeg).token());
        var bob = sessions.authenticate("Bearer " + sessions.issueSession("Bob", bLeg).token());
        var carol = sessions.authenticate("Bearer " + sessions.issueSession("Carol", cLeg).token());

        Map<String, Object> created = (Map<String, Object>) roomOperate(Map.of(
                "operateType", "CREATE", "nickName", "Owner", "roomName", "dj-" + prefix,
                "roomData", Map.of(
                        "infoType", "podcast", "audioUrl", "https://example.invalid/base.mp3", "title", "Base Track",
                        "queue", Map.of(
                                "items", List.of(Map.of(
                                        "id", "manual-0", "recordingId", "rec-midnight-rain-studio",
                                        "sourceType", "self_hosted", "title", "Midnight Rain",
                                        "artist", "Quiet Studio Ensemble", "audioUrl", "https://example.invalid/base.mp3")),
                                "currentIndex", 0, "playMode", "sequence")),
                "x-pt-local-id", aLeg, "x-pt-stamp", System.currentTimeMillis())).get("data");
        String roomId = String.valueOf(created.get("roomId"));

        roomOperate(Map.of("operateType", "ENTER", "roomId", roomId, "nickName", "Owner",
                "x-pt-local-id", aLeg, "x-pt-stamp", System.currentTimeMillis()));
        Map<String, Object> bobEnter = (Map<String, Object>) roomOperate(Map.of(
                "operateType", "ENTER", "roomId", roomId, "nickName", "Bob",
                "x-pt-local-id", bLeg, "x-pt-stamp", System.currentTimeMillis())).get("data");
        roomOperate(Map.of("operateType", "ENTER", "roomId", roomId, "nickName", "Carol",
                "x-pt-local-id", cLeg, "x-pt-stamp", System.currentTimeMillis()));

        return new Fixture(roomId, owner, bob, carol, String.valueOf(bobEnter.get("guestId")));
    }

    @Test
    void onlyOwnerCanToggleDjAndTailAppendProtectsManualQueue() {
        var fx = createRoom("dj1");

        // Non-owner cannot toggle AI DJ
        assertThatThrownBy(() -> dj.toggleDj(fx.roomId(), fx.bob().legacyLocalId(), true, 2))
                .isInstanceOf(SecurityException.class);

        var enabled = dj.toggleDj(fx.roomId(), fx.owner().legacyLocalId(), true, 2);
        assertThat(enabled.enabled()).isTrue();
        assertThat(enabled.generation()).isEqualTo(1L);

        var tick = dj.tickRoom(fx.roomId(), DjTickOptions.DEFAULT);
        assertThat(tick.appended()).isTrue();
        assertThat(tick.recordingId()).isNotBlank();

        var q = gateway.readRoomQueue(fx.roomId(), fx.owner().legacyLocalId());
        assertThat(q.items()).hasSize(2);
        // Existing playing manual item at index 0 stays untouched and playing
        assertThat(q.items().get(0).itemId()).isEqualTo("manual-0");
        assertThat(q.items().get(0).playing()).isTrue();
        // DJ item strictly appended at tail
        assertThat(q.items().get(1).itemId()).startsWith("dj:1:");
    }

    @Test
    void concurrentLeaseContentionAppendsOnlyOncePerSlot() throws Exception {
        var fx = createRoom("dj2");
        dj.toggleDj(fx.roomId(), fx.owner().legacyLocalId(), true, 2);

        CompletableFuture<DjTickOutcome> f1 = CompletableFuture.supplyAsync(
                () -> dj.tickRoom(fx.roomId(), new DjTickOptions(180L, false, false)));
        CompletableFuture<DjTickOutcome> f2 = CompletableFuture.supplyAsync(
                () -> dj.tickRoom(fx.roomId(), new DjTickOptions(180L, false, false)));

        DjTickOutcome r1 = f1.get();
        DjTickOutcome r2 = f2.get();

        int appendedCount = (r1.appended() ? 1 : 0) + (r2.appended() ? 1 : 0);
        assertThat(appendedCount).isEqualTo(1);
        DjTickOutcome loser = r1.appended() ? r2 : r1;
        assertThat(loser.outcomeCode()).isIn("ALREADY_CLAIMED", "ALREADY_COMPLETED", "BUFFER_SUFFICIENT");

        var q = gateway.readRoomQueue(fx.roomId(), fx.owner().legacyLocalId());
        assertThat(q.items()).hasSize(2);
    }

    @Test
    void manualInsertDuringDjWaitDiscardsStaleCandidateAndPreservesManualOrder() throws Exception {
        var fx = createRoom("dj3");
        dj.toggleDj(fx.roomId(), fx.owner().legacyLocalId(), true, 2);
        long baseVersion = gateway.readRoomQueue(fx.roomId(), fx.owner().legacyLocalId()).queueVersion();

        CompletableFuture<DjTickOutcome> pendingDj = CompletableFuture.supplyAsync(
                () -> dj.tickRoom(fx.roomId(), new DjTickOptions(280L, false, false)));

        Thread.sleep(90L);
        var manual = gateway.applyWhitelistedPlan(fx.roomId(), fx.bob().legacyLocalId(), "manual-ins-1", baseVersion,
                List.of(new WhitelistedAction("ADD", "manual-bob-1", "rec-lantern-guitar",
                        "Lantern Drift", "Warm Strings", "self_hosted", "")),
                "Bob 手动插歌");
        assertThat(manual.ok()).isTrue();

        DjTickOutcome outcome = pendingDj.get();
        assertThat(outcome.appended()).isFalse();
        assertThat(outcome.outcomeCode()).isEqualTo("QUEUE_CHANGED");

        var q = gateway.readRoomQueue(fx.roomId(), fx.owner().legacyLocalId());
        assertThat(q.items()).hasSize(2);
        assertThat(q.items().get(1).itemId()).isEqualTo("manual-bob-1");
    }

    @Test
    void disableAndOwnerTransferDuringDjWaitDiscardLateResultsWithNoResidualTasks() throws Exception {
        var fx = createRoom("dj4");
        dj.toggleDj(fx.roomId(), fx.owner().legacyLocalId(), true, 2);

        // 1. Disable DJ while in-flight
        CompletableFuture<DjTickOutcome> pendingDisable = CompletableFuture.supplyAsync(
                () -> dj.tickRoom(fx.roomId(), new DjTickOptions(260L, false, false)));
        Thread.sleep(80L);
        dj.toggleDj(fx.roomId(), fx.owner().legacyLocalId(), false, null);

        DjTickOutcome disableRes = pendingDisable.get();
        assertThat(disableRes.appended()).isFalse();
        assertThat(disableRes.outcomeCode()).isIn("DJ_DISABLED", "GENERATION_MISMATCH", "LEASE_LOST");
        assertThat(gateway.readRoomQueue(fx.roomId(), fx.owner().legacyLocalId()).items()).hasSize(1);
        Integer residual = db.sql("SELECT COUNT(*) FROM dj_refill_tasks WHERE room_id = ? AND status = 'CLAIMED'")
                .param(fx.roomId()).query(Integer.class).single();
        assertThat(residual).isZero();

        // 2. Owner transfer while in-flight disables DJ & bumps generation, invalidating old task
        dj.toggleDj(fx.roomId(), fx.owner().legacyLocalId(), true, 2);
        CompletableFuture<DjTickOutcome> pendingTransfer = CompletableFuture.supplyAsync(
                () -> dj.tickRoom(fx.roomId(), new DjTickOptions(260L, false, false)));
        Thread.sleep(80L);
        Map<String, Object> transferRes = roomOperate(Map.of(
                "operateType", "TRANSFER_OWNER", "roomId", fx.roomId(), "nickName", "Owner",
                "targetGuestId", fx.bobGuestId(),
                "x-pt-local-id", fx.owner().legacyLocalId(), "x-pt-stamp", System.currentTimeMillis()));
        assertThat(transferRes.get("code")).isEqualTo("0000");

        DjTickOutcome transferOutcome = pendingTransfer.get();
        assertThat(transferOutcome.appended()).isFalse();
        assertThat(dj.getState(fx.roomId(), fx.bob().legacyLocalId()).enabled()).isFalse();
        assertThat(gateway.readRoomQueue(fx.roomId(), fx.bob().legacyLocalId()).items()).hasSize(1);
    }

    @Test
    void memberLeavePreferenceChangeAndGrantExpiryInvalidateStaleCandidates() throws Exception {
        // A. Member leave during DJ wait
        var fxA = createRoom("dj5a");
        dj.toggleDj(fxA.roomId(), fxA.owner().legacyLocalId(), true, 2);
        CompletableFuture<DjTickOutcome> leaveFuture = CompletableFuture.supplyAsync(
                () -> dj.tickRoom(fxA.roomId(), new DjTickOptions(260L, false, false)));
        Thread.sleep(80L);
        roomOperate(Map.of("operateType", "LEAVE", "roomId", fxA.roomId(), "nickName", "Carol",
                "x-pt-local-id", fxA.carol().legacyLocalId(), "x-pt-stamp", System.currentTimeMillis()));
        DjTickOutcome leaveOut = leaveFuture.get();
        assertThat(leaveOut.appended()).isFalse();
        assertThat(leaveOut.outcomeCode()).isEqualTo("MEMBERS_CHANGED");

        // B. Preference update during DJ wait
        var fxB = createRoom("dj5b");
        dj.toggleDj(fxB.roomId(), fxB.owner().legacyLocalId(), true, 2);
        CompletableFuture<DjTickOutcome> prefFuture = CompletableFuture.supplyAsync(
                () -> dj.tickRoom(fxB.roomId(), new DjTickOptions(260L, false, false)));
        Thread.sleep(80L);
        recommend.updatePreferences(fxB.bob(), new ProfileUpdateRequest(
                true, null, List.of("folk"), List.of("warm"), List.of("piano"), "VOCAL", null));
        DjTickOutcome prefOut = prefFuture.get();
        assertThat(prefOut.appended()).isFalse();
        assertThat(prefOut.outcomeCode()).isEqualTo("PREFERENCES_CHANGED");

        // C. Grant expiry during DJ wait (all self-hosted items already in queue so DJ picks platform rec-skyline-echo)
        var fxC = createRoom("dj5c");
        catalog.upsertProviderGrant(fxC.owner(), "netease", "AUTHORIZED", "FULL", "CN", 60_000L);
        catalog.upsertProviderGrant(fxC.bob(), "netease", "AUTHORIZED", "FULL", "CN", 60_000L);
        catalog.upsertProviderGrant(fxC.carol(), "netease", "AUTHORIZED", "FULL", "CN", 60_000L);
        long qv = gateway.readRoomQueue(fxC.roomId(), fxC.owner().legacyLocalId()).queueVersion();
        gateway.applyWhitelistedPlan(fxC.roomId(), fxC.owner().legacyLocalId(), "fill-self-hosted", qv, List.of(
                new WhitelistedAction("ADD", "sh-1", "rec-midnight-rain-live", "Midnight Rain Live", "Q", "self_hosted", ""),
                new WhitelistedAction("ADD", "sh-2", "rec-quiet-harbor", "Quiet Harbor", "N", "self_hosted", ""),
                new WhitelistedAction("ADD", "sh-3", "rec-neon-terminal", "Neon Terminal", "C", "self_hosted", ""),
                new WhitelistedAction("ADD", "sh-4", "rec-ivory-nocturne", "Ivory Nocturne", "K", "self_hosted", ""),
                new WhitelistedAction("ADD", "sh-5", "rec-lantern-guitar", "Lantern Drift", "W", "self_hosted", "")), "填充自建曲库");
        // Advance current_index to last item so remainingAfterCurrent == 0
        db.sql("UPDATE rooms SET current_index = 5, current_item_id = 'sh-5' WHERE id = ?").param(fxC.roomId()).update();

        dj.toggleDj(fxC.roomId(), fxC.owner().legacyLocalId(), true, 2);
        CompletableFuture<DjTickOutcome> grantFuture = CompletableFuture.supplyAsync(
                () -> dj.tickRoom(fxC.roomId(), new DjTickOptions(260L, false, false)));
        Thread.sleep(80L);
        // Carol's platform grant expires mid-flight!
        catalog.upsertProviderGrant(fxC.carol(), "netease", "EXPIRED", "FULL", "CN", -1000L);

        DjTickOutcome grantOut = grantFuture.get();
        assertThat(grantOut.appended()).isFalse();
        assertThat(grantOut.outcomeCode()).isEqualTo("GRANTS_CHANGED");
        assertThat(gateway.readRoomQueue(fxC.roomId(), fxC.owner().legacyLocalId()).items())
                .extracting(RoomAgentGateway.QueueItemInfo::recordingId)
                .doesNotContain("rec-skyline-echo");
    }

    @Test
    void modelUnavailableAndNoCommonCandidatePauseCleanlyWhileManualControlRemainsActive() {
        var fx = createRoom("dj6");
        dj.toggleDj(fx.roomId(), fx.owner().legacyLocalId(), true, 2);

        // 1. Model outage pauses DJ cleanly, manual queue addition still works
        var outage = dj.tickRoom(fx.roomId(), new DjTickOptions(0L, true, false));
        assertThat(outage.appended()).isFalse();
        assertThat(outage.outcomeCode()).isEqualTo("PAUSED_MODEL_UNAVAILABLE");
        assertThat(outage.djState().status()).isEqualTo("PAUSED_MODEL_UNAVAILABLE");

        long qv = gateway.readRoomQueue(fx.roomId(), fx.owner().legacyLocalId()).queueVersion();
        var manualAdd = gateway.applyWhitelistedPlan(fx.roomId(), fx.owner().legacyLocalId(), "manual-after-outage", qv,
                List.of(new WhitelistedAction("ADD", "m-1", "rec-midnight-rain-live", "Midnight Rain Live", "Q", "self_hosted", ""),
                        new WhitelistedAction("ADD", "m-2", "rec-quiet-harbor", "Quiet Harbor", "N", "self_hosted", ""),
                        new WhitelistedAction("ADD", "m-3", "rec-neon-terminal", "Neon Terminal", "C", "self_hosted", ""),
                        new WhitelistedAction("ADD", "m-4", "rec-ivory-nocturne", "Ivory Nocturne", "K", "self_hosted", ""),
                        new WhitelistedAction("ADD", "m-5", "rec-lantern-guitar", "Lantern Drift", "W", "self_hosted", "")),
                "手动加歌不受 DJ 故障影响");
        assertThat(manualAdd.ok()).isTrue();

        // 2. No remaining common-playable candidate pauses DJ with PAUSED_NO_CANDIDATE
        db.sql("UPDATE rooms SET current_index = 5, current_item_id = 'm-5' WHERE id = ?").param(fx.roomId()).update();
        var noCand = dj.tickRoom(fx.roomId(), new DjTickOptions(0L, false, false));
        assertThat(noCand.appended()).isFalse();
        assertThat(noCand.outcomeCode()).isEqualTo("PAUSED_NO_CANDIDATE");
        assertThat(noCand.djState().status()).isEqualTo("PAUSED_NO_CANDIDATE");
    }
}

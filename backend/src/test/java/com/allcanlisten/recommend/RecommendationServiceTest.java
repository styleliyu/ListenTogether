package com.allcanlisten.recommend;

import java.nio.file.Path;
import java.util.List;

import com.allcanlisten.catalog.CatalogService;
import com.allcanlisten.catalog.SessionService;
import com.allcanlisten.catalog.SessionService.AuthenticatedUser;
import com.allcanlisten.recommend.RecommendModels.FeedbackRequest;
import com.allcanlisten.recommend.RecommendModels.GroupRecommendRequest;
import com.allcanlisten.recommend.RecommendModels.ProfileUpdateRequest;
import com.allcanlisten.recommend.RecommendModels.SessionPreference;
import com.allcanlisten.recommend.RecommendationService.VersionConflictException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
class RecommendationServiceTest {
    @Autowired RecommendationService recommend;
    @Autowired OfflineModelRegistry modelRegistry;
    @Autowired CatalogService catalog;
    @Autowired SessionService sessions;
    @Autowired JdbcClient db;
    @Autowired JsonMapper json;

    private record ThreeMemberRoom(
            String roomId,
            AuthenticatedUser alice,
            AuthenticatedUser bob,
            AuthenticatedUser carol) {}

    private ThreeMemberRoom setupRoom(String roomId, String aLegacy, String bLegacy, String cLegacy) {
        var alice = sessions.authenticate("Bearer " + sessions.issueSession("AliceNick", aLegacy).token());
        var bob = sessions.authenticate("Bearer " + sessions.issueSession("BobNick", bLegacy).token());
        var carol = sessions.authenticate("Bearer " + sessions.issueSession("CarolNick", cLegacy).token());
        long now = System.currentTimeMillis();
        db.sql("""
                INSERT INTO rooms (id, owner_id, name, content, state, play_status, speed_rate, content_stamp,
                    operate_stamp, operator, created_at, persistent, has_queue, play_mode, current_index, queue_version)
                VALUES (?, ?, 'rec-room', '{"infoType":"podcast","audioUrl":"https://example.invalid/base.mp3"}',
                    'OK', 'PLAYING', '1', 0, ?, 'g-a', ?, FALSE, FALSE, 'sequence', 0, 1)
                """).params(roomId, aLegacy, now, now).update();
        db.sql("""
                INSERT INTO room_members (room_id, client_id, guest_id, nickname, entered_at, heartbeat_at)
                VALUES (?, ?, 'g-a', 'AliceNick', ?, ?),
                       (?, ?, 'g-b', 'BobNick', ?, ?),
                       (?, ?, 'g-c', 'CarolNick', ?, ?)
                """).params(
                roomId, aLegacy, now, now,
                roomId, bLegacy, now, now,
                roomId, cLegacy, now, now).update();
        return new ThreeMemberRoom(roomId, alice, bob, carol);
    }

    @Test
    void feedbackDeduplicationAndHostOrUnplayableSkipIsolation() {
        var fx = setupRoom("rec-r1", "rec-a1", "rec-b1", "rec-c1");

        // 1. Dedup by eventId: second identical event must not double-count
        var r1 = recommend.recordFeedback(fx.bob(), new FeedbackRequest(
                "ev-dedup-1", fx.roomId(), "rec-lantern-guitar", "FAVORITE", null, "SELF", 1.0, null));
        var r2 = recommend.recordFeedback(fx.bob(), new FeedbackRequest(
                "ev-dedup-1", fx.roomId(), "rec-lantern-guitar", "FAVORITE", null, "SELF", 1.0, null));
        assertThat(r1.deduplicated()).isFalse();
        assertThat(r1.effectiveForProfile()).isTrue();
        assertThat(r2.deduplicated()).isTrue();
        double folkWeightOnce = recommend.getProfile(fx.bob()).derivedTagWeights().get("folk");
        assertThat(folkWeightOnce).isEqualTo(1.5);

        // 2. Host skips rec-lantern-guitar in room -> ONLY host gets negative feedback; Bob & Carol stay untouched
        var skipSummary = recommend.recordRoomSkipAttribution(fx.alice(), fx.roomId(), "rec-lantern-guitar", "host-skip-1");
        assertThat(skipSummary.get("affectedPersonalProfiles")).isEqualTo(1);
        assertThat(skipSummary.get("isolatedOtherMembers")).isEqualTo(2);
        assertThat(recommend.getProfile(fx.alice()).derivedTagWeights().get("folk")).isLessThan(0.0);
        assertThat(recommend.getProfile(fx.bob()).derivedTagWeights().get("folk")).isEqualTo(folkWeightOnce);
        assertThat(recommend.getProfile(fx.carol()).derivedTagWeights()).isEmpty();

        // 3. Unplayable skip, auto-advance, and forged other-actor skip never penalize caller's profile
        var unplayable = recommend.recordFeedback(fx.carol(), new FeedbackRequest(
                "ev-unplay-1", fx.roomId(), "rec-skyline-echo", "UNPLAYABLE_SKIP", null, "UNPLAYABLE", 0.0, null));
        var autoAdv = recommend.recordFeedback(fx.carol(), new FeedbackRequest(
                "ev-auto-1", fx.roomId(), "rec-ivory-nocturne", "AUTO_ADVANCE", null, "SYSTEM_AUTO", 1.0, null));
        var forged = recommend.recordFeedback(fx.carol(), new FeedbackRequest(
                "ev-forged-1", fx.roomId(), "rec-ivory-nocturne", "MANUAL_SKIP", fx.alice().userId(), "SELF", 0.1, null));

        assertThat(unplayable.effectiveForProfile()).isFalse();
        assertThat(autoAdv.effectiveForProfile()).isFalse();
        assertThat(forged.effectiveForProfile()).isFalse();
        assertThat(forged.eventType()).isEqualTo("OTHER_ACTOR_SKIP");
        assertThat(recommend.getProfile(fx.carol()).derivedTagWeights()).isEmpty();
    }

    @Test
    void coldStartPersonalizationToggleAndClearPreventsStaleBackfill() {
        var fx = setupRoom("rec-r2", "rec-a2", "rec-b2", "rec-c2");

        // Cold-start user skips onboarding -> still receives valid diverse recommendations
        var skipped = recommend.updatePreferences(fx.alice(), new ProfileUpdateRequest(
                true, true, null, null, null, null, null));
        assertThat(skipped.onboardingCompleted()).isTrue();

        // Establish strong piano preference + positive feedback for Alice
        recommend.updatePreferences(fx.alice(), new ProfileUpdateRequest(
                true, null, List.of("piano", "classical"), List.of("calm"), List.of(), "INSTRUMENTAL", null));
        recommend.recordFeedback(fx.alice(), new FeedbackRequest(
                "ev-piano-1", fx.roomId(), "rec-ivory-nocturne", "FAVORITE", null, "SELF", 1.0, null));
        var beforeToggle = recommend.getProfile(fx.alice());
        assertThat(beforeToggle.derivedTagWeights()).containsKey("piano");

        // Disable personalization for all 3 -> solo/group ranking ignores personal piano preference
        recommend.updatePreferences(fx.alice(), new ProfileUpdateRequest(false, null, null, null, null, null, null));
        recommend.updatePreferences(fx.bob(), new ProfileUpdateRequest(false, null, null, null, null, null, null));
        recommend.updatePreferences(fx.carol(), new ProfileUpdateRequest(false, null, null, null, null, null, null));
        var nonPersonal = recommend.recommendForRoom(fx.alice(), fx.roomId(),
                new GroupRecommendRequest("r-nonp", null, List.of(), List.of(), 5, false));
        assertThat(nonPersonal.candidates()).isNotEmpty();

        // Session request still works even when personalization is OFF
        var sessionOverride = recommend.recommendForRoom(fx.alice(), fx.roomId(), new GroupRecommendRequest(
                "r-nonp-sess", new SessionPreference(List.of("folk"), List.of("warm"), List.of(), false),
                List.of(), List.of(), 5, false));
        assertThat(sessionOverride.candidates().getFirst().recordingId()).isEqualTo("rec-lantern-guitar");

        // Clear profile -> bumps version & watermark; old version cannot overwrite or backfill
        long preClearVersion = recommend.getProfile(fx.alice()).version();
        var cleared = recommend.clearProfile(fx.alice());
        assertThat(cleared.version()).isGreaterThan(preClearVersion);
        assertThat(cleared.explicitTags()).isEmpty();
        assertThat(cleared.derivedTagWeights()).isEmpty();
        assertThat(cleared.clearedAt()).isNotNull();

        assertThatThrownBy(() -> recommend.updatePreferences(fx.alice(), new ProfileUpdateRequest(
                true, null, List.of("piano"), null, null, null, preClearVersion)))
                .isInstanceOf(VersionConflictException.class);
        assertThat(recommend.rebuildProfileFromEvents(fx.alice().userId(), preClearVersion)).isFalse();

        // Even a fresh rebuild with current version must NOT backfill pre-clear events
        assertThat(recommend.rebuildProfileFromEvents(fx.alice().userId(), null)).isTrue();
        assertThat(recommend.getProfile(fx.alice()).derivedTagWeights()).isEmpty();

        // A genuinely new post-clear event DOES take effect
        recommend.recordFeedback(fx.alice(), new FeedbackRequest(
                "ev-post-clear-1", fx.roomId(), "rec-neon-terminal", "FAVORITE", null, "SELF", 1.0, null));
        assertThat(recommend.getProfile(fx.alice()).derivedTagWeights()).containsKey("electronic");
        assertThat(recommend.getProfile(fx.alice()).derivedTagWeights()).doesNotContainKey("piano");
    }

    @Test
    void threeMemberVotingWithdrawAndLeaveExcludesVotesAndPreferences() {
        var fx = setupRoom("rec-r3", "rec-a3", "rec-b3", "rec-c3");

        // Non-member cannot vote or request recommendations
        var outsider = sessions.authenticate("Bearer " + sessions.issueSession("Outsider", "rec-out3").token());
        assertThatThrownBy(() -> recommend.castVote(outsider, fx.roomId(), "round-1", "rec-lantern-guitar"))
                .isInstanceOf(SecurityException.class);

        // Bob votes twice -> single vote idempotency
        var v1 = recommend.castVote(fx.bob(), fx.roomId(), "round-1", "rec-lantern-guitar");
        var v2 = recommend.castVote(fx.bob(), fx.roomId(), "round-1", "rec-lantern-guitar");
        assertThat(v1.tallies()).hasSize(1);
        assertThat(v2.tallies().getFirst().voteCount()).isEqualTo(1);
        assertThat(v2.tallies().getFirst().myVoted()).isTrue();

        // Carol also votes for rec-lantern-guitar -> 2 votes push it to #1
        var v3 = recommend.castVote(fx.carol(), fx.roomId(), "round-1", "rec-lantern-guitar");
        assertThat(v3.tallies().getFirst().voteCount()).isEqualTo(2);
        var recWith2Votes = recommend.recommendForRoom(fx.alice(), fx.roomId(),
                new GroupRecommendRequest("round-1", null, List.of(), List.of(), 5, false));
        assertThat(recWith2Votes.candidates().getFirst().recordingId()).isEqualTo("rec-lantern-guitar");
        assertThat(recWith2Votes.candidates().getFirst().voteCount()).isEqualTo(2);

        // Bob withdraws his vote -> count drops to 1
        var afterWithdraw = recommend.withdrawVote(fx.bob(), fx.roomId(), "round-1", "rec-lantern-guitar");
        assertThat(afterWithdraw.tallies().getFirst().voteCount()).isEqualTo(1);
        assertThat(afterWithdraw.tallies().getFirst().myVoted()).isFalse();

        // Carol also has strong folk preference and leaves the room -> her vote & preference are excluded immediately
        recommend.updatePreferences(fx.carol(), new ProfileUpdateRequest(
                true, null, List.of("folk"), List.of("warm"), List.of(), "VOCAL", null));
        db.sql("DELETE FROM room_members WHERE room_id = ? AND client_id = ?")
                .params(fx.roomId(), fx.carol().legacyLocalId()).update();

        var afterLeaveVotes = recommend.listVotes(fx.alice(), fx.roomId(), "round-1");
        assertThat(afterLeaveVotes.activeMemberCount()).isEqualTo(2);
        assertThat(afterLeaveVotes.tallies()).isEmpty();

        var afterLeaveRec = recommend.recommendForRoom(fx.alice(), fx.roomId(),
                new GroupRecommendRequest("round-1", null, List.of(), List.of(), 5, false));
        assertThat(afterLeaveRec.activeListenerCount()).isEqualTo(2);
        assertThat(afterLeaveRec.candidates()).allSatisfy(c -> assertThat(c.voteCount()).isZero());
    }

    @Test
    void commonPlayabilityHardFilterAndNoIntersectionGuidance() {
        var fx = setupRoom("rec-r4", "rec-a4", "rec-b4", "rec-c4");

        // Only Alice & Bob have netease platform grant; Carol does NOT
        catalog.upsertProviderGrant(fx.alice(), "netease", "AUTHORIZED", "FULL", "CN", 60_000L);
        catalog.upsertProviderGrant(fx.bob(), "netease", "AUTHORIZED", "FULL", "CN", 60_000L);

        // 1. General recommendation excludes rec-skyline-echo because Carol cannot play it
        var allRec = recommend.recommendForRoom(fx.alice(), fx.roomId(),
                new GroupRecommendRequest("r4-1", null, List.of(), List.of(), 10, false));
        assertThat(allRec.candidates()).extracting(RecommendModels.CandidateView::recordingId)
                .doesNotContain("rec-skyline-echo");
        assertThat(allRec.excludedByPlayabilityCount()).isGreaterThanOrEqualTo(1);

        // 2. When exclusions leave ONLY platform-only rec-skyline-echo -> NO_COMMON_PLAYABLE + self-hosted advice
        var noCommon = recommend.recommendForRoom(fx.alice(), fx.roomId(), new GroupRecommendRequest(
                "r4-2",
                new SessionPreference(List.of("citypop"), List.of(), List.of("instrumental", "folk"), null),
                List.of(), List.of(), 5, false));
        assertThat(noCommon.candidates()).isEmpty();
        assertThat(noCommon.emptyReason()).isEqualTo("NO_COMMON_PLAYABLE");
        assertThat(noCommon.suggestSelfHostedCatalog()).isTrue();
        assertThat(noCommon.notice()).contains("自建曲库");

        // 3. If Carol pauses following, Alice & Bob DO share common playability on rec-skyline-echo
        var carolPaused = recommend.recommendForRoom(fx.alice(), fx.roomId(), new GroupRecommendRequest(
                "r4-3",
                new SessionPreference(List.of("citypop"), List.of(), List.of("instrumental", "folk"), null),
                List.of(fx.carol().legacyLocalId()), List.of(), 5, false));
        assertThat(carolPaused.activeListenerCount()).isEqualTo(2);
        assertThat(carolPaused.candidates()).hasSize(1);
        assertThat(carolPaused.candidates().getFirst().recordingId()).isEqualTo("rec-skyline-echo");
    }

    @Test
    void multiRoundLeastMiseryCoverageAndZeroPrivacyLeakage() {
        var fx = setupRoom("rec-r5", "rec-a5", "rec-b5", "rec-c5");

        recommend.updatePreferences(fx.alice(), new ProfileUpdateRequest(
                true, null, List.of("piano", "classical"), List.of("calm"), List.of(), "INSTRUMENTAL", null));
        recommend.updatePreferences(fx.bob(), new ProfileUpdateRequest(
                true, null, List.of("folk", "acoustic"), List.of("warm"), List.of(), "VOCAL", null));
        recommend.updatePreferences(fx.carol(), new ProfileUpdateRequest(
                true, null, List.of("electronic", "coding", "synth"), List.of("focus"), List.of(), "INSTRUMENTAL", null));

        // Run 4 sequential rounds with exposure commit -> Cumulative Least-Misery rotates coverage across all 3 members
        List<String> winners = new java.util.ArrayList<>();
        for (int round = 1; round <= 4; round++) {
            var resp = recommend.recommendForRoom(fx.alice(), fx.roomId(),
                    new GroupRecommendRequest("multi-" + round, null, List.of(), List.of(), 5, true));
            assertThat(resp.candidates()).isNotEmpty();
            winners.add(resp.candidates().getFirst().recordingId());

            // Strict privacy audit: serialized room response must never leak any userId, nickname, clientId, or personal profile
            String rawJson = json.writeValueAsString(resp);
            assertThat(rawJson)
                    .doesNotContain(fx.alice().userId())
                    .doesNotContain(fx.bob().userId())
                    .doesNotContain(fx.carol().userId())
                    .doesNotContain("AliceNick")
                    .doesNotContain("BobNick")
                    .doesNotContain("CarolNick")
                    .doesNotContain("rec-a5")
                    .doesNotContain("rec-b5")
                    .doesNotContain("rec-c5");
        }
        assertThat(winners).contains("rec-ivory-nocturne", "rec-lantern-guitar", "rec-neon-terminal");

        var coverage = recommend.inspectAnonymousExposureCoverage(fx.roomId());
        assertThat(coverage.get("roundCount")).isEqualTo(4);
        assertThat((Double) coverage.get("minAnonymousMemberSatisfaction")).isGreaterThan(0.35);
    }

    @Test
    void offlineArtifactLoadingAndHotCacheHitInvalidation() {
        var fx = setupRoom("rec-r6", "rec-a6", "rec-b6", "rec-c6");

        boolean loaded = modelRegistry.loadFromFile(Path.of("..", "recommendation", "artifacts", "model-v1.json"));
        assertThat(loaded).isTrue();
        assertThat(modelRegistry.current().artifactVersion()).isEqualTo("offline-model-v1");
        recommend.invalidateCache();

        var req = new GroupRecommendRequest("cache-r1", null, List.of(), List.of(), 5, false);
        var miss = recommend.recommendForRoom(fx.alice(), fx.roomId(), req);
        assertThat(miss.cacheHit()).isFalse();
        assertThat(miss.modelVersion()).isEqualTo("offline-model-v1");

        var hit = recommend.recommendForRoom(fx.alice(), fx.roomId(), req);
        assertThat(hit.cacheHit()).isTrue();

        // Casting a vote immediately invalidates hot cache
        recommend.castVote(fx.bob(), fx.roomId(), "cache-r1", "rec-quiet-harbor");
        var afterVote = recommend.recommendForRoom(fx.alice(), fx.roomId(), req);
        assertThat(afterVote.cacheHit()).isFalse();
        assertThat(afterVote.candidates().stream()
                .filter(c -> "rec-quiet-harbor".equals(c.recordingId()))
                .findFirst().orElseThrow().voteCount()).isEqualTo(1);
    }
}

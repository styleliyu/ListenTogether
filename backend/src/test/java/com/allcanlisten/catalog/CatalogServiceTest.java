package com.allcanlisten.catalog;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class CatalogServiceTest {
    @Autowired SessionService sessions;
    @Autowired CatalogService catalog;
    @Autowired AudioStorageService storage;
    @Autowired JdbcClient db;
    @Autowired JsonMapper json;

    private SessionService.AuthenticatedUser login(String nick, String legacyId) {
        var issued = sessions.issueSession(nick, legacyId);
        return sessions.authenticate("Bearer " + issued.token());
    }

    @Test
    void searchDistinguishesSameTitleVersionsAndHidesOtherUsersPrivateUploads() {
        var alice = login("alice", "legacy-search-a");
        var bob = login("bob", "legacy-search-b");

        @SuppressWarnings("unchecked")
        var rainItems = (List<Map<String, Object>>) catalog.search(alice, "Midnight Rain", null).get("items");
        assertThat(rainItems).hasSize(2);
        assertThat(rainItems).extracting(m -> m.get("versionLabel")).containsExactlyInAnyOrder("studio", "live");
        assertThat(rainItems).allSatisfy(m -> {
            assertThat(m.get("ambiguousVersions")).isEqualTo(true);
            assertThat(m.get("playableStatus")).isEqualTo("FULL");
            assertThat((String) m.get("licenseSource")).contains("CC0");
        });

        var uploaded = catalog.uploadPersonal(alice, "Alice Secret Demo", "Alice", "studio", 3000, false,
                "secret.wav", "RIFF-fake-wav-bytes".getBytes(StandardCharsets.UTF_8));
        assertThat(uploaded.get("shared")).isEqualTo(false);

        @SuppressWarnings("unchecked")
        var aliceHits = (List<Map<String, Object>>) catalog.search(alice, "Alice Secret Demo", null).get("items");
        @SuppressWarnings("unchecked")
        var bobHits = (List<Map<String, Object>>) catalog.search(bob, "Alice Secret Demo", null).get("items");
        assertThat(aliceHits).hasSize(1);
        assertThat(aliceHits.getFirst().get("playableStatus")).isEqualTo("FULL");
        assertThat(bobHits).isEmpty();
    }

    @Test
    void playbackTicketsEnforceCrossUserIsolationExpiryAndLogoutRevocation() throws Exception {
        var aliceIssued = sessions.issueSession("alice", "legacy-iso-a");
        var alice = sessions.authenticate("Bearer " + aliceIssued.token());
        var bob = login("bob", "legacy-iso-b");

        var uploaded = catalog.uploadPersonal(alice, "Private Track", "Alice", "studio", 2500, false,
                "priv.wav", "RIFF-private-bytes".getBytes(StandardCharsets.UTF_8));
        String recId = (String) uploaded.get("recordingId");

        // Bob cannot request a ticket for Alice's private recording
        assertThat(catalog.issuePlaybackTicket(bob, recId, null).ok()).isFalse();

        // Alice obtains ticket -> Alice can stream, Bob gets 403 using Alice's ticket
        var ticketRes = catalog.issuePlaybackTicket(alice, recId, 60_000L);
        assertThat(ticketRes.ok()).isTrue();
        assertThat(catalog.resolveStreamTicket(alice, ticketRes.ticket()).httpStatus()).isEqualTo(200);
        assertThat(catalog.resolveStreamTicket(bob, ticketRes.ticket()).httpStatus()).isEqualTo(403);

        // Short-lived ticket expires -> 410
        var shortTicket = catalog.issuePlaybackTicket(alice, recId, 15L);
        Thread.sleep(30);
        assertThat(catalog.resolveStreamTicket(alice, shortTicket.ticket()).httpStatus()).isEqualTo(410);

        // Logout revokes session, tickets, and provider grants
        catalog.upsertProviderGrant(alice, "netease", "AUTHORIZED", "FULL", "CN", 60_000L);
        sessions.logout(alice);
        assertThat(sessions.authenticate("Bearer " + aliceIssued.token())).isNull();
        assertThat(catalog.resolveStreamTicket(alice, ticketRes.ticket()).httpStatus()).isEqualTo(410);
        assertThat(db.sql("SELECT COUNT(*) FROM user_provider_grants WHERE user_id = ?")
                .param(alice.userId()).query(Integer.class).single()).isZero();
    }

    @Test
    void personalLibrarySharingCanBeToggledOnlyByOwnerAndRevokesLiveTickets() {
        var alice = login("alice", "legacy-share-a");
        var bob = login("bob", "legacy-share-b");

        var uploaded = catalog.uploadPersonal(alice, "Shared Track", "Alice", "studio", 2000, false,
                "share.wav", "RIFF-shared-bytes".getBytes(StandardCharsets.UTF_8));
        String recId = (String) uploaded.get("recordingId");
        String srcId = (String) uploaded.get("sourceId");

        assertThat(catalog.setPersonalSharing(bob, srcId, true)).isFalse();
        assertThat(catalog.setPersonalSharing(alice, srcId, true)).isTrue();

        var bobTicket = catalog.issuePlaybackTicket(bob, recId, 60_000L);
        assertThat(bobTicket.ok()).isTrue();
        assertThat(catalog.resolveStreamTicket(bob, bobTicket.ticket()).httpStatus()).isEqualTo(200);

        // Revoking sharing immediately invalidates Bob's live ticket
        assertThat(catalog.setPersonalSharing(alice, srcId, false)).isTrue();
        assertThat(catalog.resolveStreamTicket(bob, bobTicket.ticket()).httpStatus()).isEqualTo(403);
    }

    @Test
    void platformEntitlementDistinguishesFullPreviewExpiredRegionAndUnavailable() {
        var user = login("listener", "legacy-plat-1");

        // Seeded rec-skyline-echo requires netease auth
        assertThat(catalog.issuePlaybackTicket(user, "rec-skyline-echo", null).status()).isEqualTo("AUTH_REQUIRED");

        // Expired grant -> EXPIRED
        catalog.upsertProviderGrant(user, "netease", "AUTHORIZED", "FULL", "CN", -1000L);
        assertThat(catalog.issuePlaybackTicket(user, "rec-skyline-echo", null).status()).isEqualTo("EXPIRED");

        // Preview-only entitlement must never be treated as FULL
        catalog.upsertProviderGrant(user, "netease", "AUTHORIZED", "PREVIEW_ONLY", "CN", 60_000L);
        var previewDecision = catalog.issuePlaybackTicket(user, "rec-skyline-echo", null);
        assertThat(previewDecision.ok()).isFalse();
        assertThat(previewDecision.status()).isEqualTo("PREVIEW_ONLY");

        // Full authorized grant succeeds
        catalog.upsertProviderGrant(user, "netease", "AUTHORIZED", "FULL", "CN", 60_000L);
        var fullDecision = catalog.issuePlaybackTicket(user, "rec-skyline-echo", null);
        assertThat(fullDecision.ok()).isTrue();
        assertThat(catalog.resolveStreamTicket(user, fullDecision.ticket()).httpStatus()).isEqualTo(200);

        // Region-blocked and service-unavailable sources report exact distinct reasons
        var regionRec = catalog.registerPlatformRecording(null, "Region Locked", "Artist", "studio", 180_000,
                "netease", "reg-1", false, true, false);
        assertThat(catalog.issuePlaybackTicket(user, (String) regionRec.get("recordingId"), null).status())
                .isEqualTo("REGION_BLOCKED");

        var downRec = catalog.registerPlatformRecording(null, "Service Down", "Artist", "studio", 180_000,
                "netease", "down-1", false, false, true);
        assertThat(catalog.issuePlaybackTicket(user, (String) downRec.get("recordingId"), null).status())
                .isEqualTo("UNAVAILABLE");
    }

    @Test
    void roomPlayabilitySummarizesCommonAccessWithoutLeakingPrivateMemberOwnership() {
        var alice = login("alice", "legacy-room-alice");
        var bob = login("bob", "legacy-room-bob");
        catalog.upsertProviderGrant(alice, "netease", "AUTHORIZED", "FULL", "CN", 60_000L);
        var priv = catalog.uploadPersonal(alice, "Alice Private Room Song", "Alice", "studio", 2000, false,
                "priv-room.wav", "RIFF-room-priv".getBytes(StandardCharsets.UTF_8));
        String privId = (String) priv.get("recordingId");

        // Insert a room with alice and bob as active members
        long now = System.currentTimeMillis();
        String roomId = "room-playability-1";
        db.sql("""
                INSERT INTO rooms (id, owner_id, name, content, state, play_status, speed_rate, content_stamp,
                    operate_stamp, operator, created_at, persistent)
                VALUES (?, ?, 'test', '{}', 'OK', 'PAUSED', '1', 0, ?, '', ?, FALSE)
                """).params(roomId, "legacy-room-alice", now, now).update();
        db.sql("""
                INSERT INTO room_members (room_id, client_id, guest_id, nickname, entered_at, heartbeat_at)
                VALUES (?, 'legacy-room-alice', 'g-alice', 'alice', ?, ?),
                       (?, 'legacy-room-bob', 'g-bob', 'bob', ?, ?)
                """).params(roomId, now, now, roomId, now, now).update();

        var ids = List.of("rec-midnight-rain-studio", "rec-skyline-echo", privId);
        var aliceView = catalog.evaluateRoomPlayability(alice, roomId, ids);
        var bobView = catalog.evaluateRoomPlayability(bob, roomId, ids);

        assertThat(aliceView).containsEntry("searchableCount", 3).containsEntry("myPlayableCount", 3)
                .containsEntry("roomCommonPlayableCount", 1);
        assertThat(bobView).containsEntry("searchableCount", 3).containsEntry("myPlayableCount", 1)
                .containsEntry("roomCommonPlayableCount", 1);

        // Privacy boundary: Bob's view must never expose Alice's userId or legacyLocalId
        String bobJson = json.writeValueAsString(bobView);
        assertThat(bobJson).doesNotContain(alice.userId()).doesNotContain("legacy-room-alice").doesNotContain("g-alice");
    }
}

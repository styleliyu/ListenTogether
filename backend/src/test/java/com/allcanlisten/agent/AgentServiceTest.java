package com.allcanlisten.agent;

import java.util.List;
import java.util.Map;

import com.allcanlisten.agent.MusicAgentPlanner.ModelUnavailableException;
import com.allcanlisten.catalog.SessionService;
import com.allcanlisten.room.RoomAgentGateway;
import com.allcanlisten.room.RoomAgentGateway.WhitelistedAction;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = "app.testing.fault-injection-enabled=true")
class AgentServiceTest {
    @Autowired MusicAgentService agent;
    @Autowired RoomAgentGateway gateway;
    @Autowired SessionService sessions;
    @Autowired JdbcClient db;

    private record Fixture(String roomId, SessionService.AuthenticatedUser owner, SessionService.AuthenticatedUser member) {}

    private Fixture setupRoomWithQueue(String roomId, String ownerLegacy, String memberLegacy) {
        var oIssued = sessions.issueSession("owner", ownerLegacy);
        var mIssued = sessions.issueSession("member", memberLegacy);
        var owner = sessions.authenticate("Bearer " + oIssued.token());
        var member = sessions.authenticate("Bearer " + mIssued.token());
        long now = System.currentTimeMillis();
        db.sql("""
                INSERT INTO rooms (id, owner_id, name, content, state, play_status, speed_rate, content_stamp,
                    operate_stamp, operator, created_at, persistent, has_queue, play_mode, current_index, current_item_id, queue_version)
                VALUES (?, ?, 'agent-room', '{"infoType":"podcast","audioUrl":"https://example.invalid/base.mp3"}',
                    'OK', 'PLAYING', '1', 0, ?, 'g-owner', ?, FALSE, TRUE, 'sequence', 0, 'q-playing', 1)
                """).params(roomId, ownerLegacy, now, now).update();
        db.sql("""
                INSERT INTO room_members (room_id, client_id, guest_id, nickname, entered_at, heartbeat_at)
                VALUES (?, ?, 'g-owner', 'owner', ?, ?), (?, ?, 'g-member', 'member', ?, ?)
                """).params(roomId, ownerLegacy, now, now, roomId, memberLegacy, now, now).update();
        db.sql("""
                INSERT INTO room_queue_items (room_id, position, item_id, recording_id, source_type, title, artist, image_url, link_url, resource_id, audio_url)
                VALUES (?, 0, 'q-playing', 'rec-midnight-rain-studio', 'self_hosted', 'Midnight Rain', 'Quiet Studio Ensemble', '', '', '', 'https://example.invalid/1.mp3')
                """).param(roomId).update();
        return new Fixture(roomId, owner, member);
    }

    @Test
    void multiTurnSelectionRespectsExclusionsUnknownConditionsAndParentPlan() {
        var fx = setupRoomWithQueue("agent-r1", "ag-o1", "ag-m1");

        var p1 = agent.preview(fx.member(), "ag-m1", fx.roomId(),
                "来3首适合夜间写代码的纯音乐，别放钢琴曲，BPM 128", null, null);
        assertThat(p1.operations()).hasSize(3);
        assertThat(p1.operations()).allSatisfy(op -> {
            assertThat(op.op()).isEqualTo("ADD");
            assertThat(op.recordingId()).isNotEqualTo("rec-ivory-nocturne"); // Piano excluded!
            assertThat(op.recordingId()).isNotEqualTo("rec-lantern-guitar"); // Vocal excluded!
        });
        assertThat(p1.unknownConditions()).anyMatch(s -> s.contains("BPM"));

        // Follow-up referencing parentPlanId retains first 2 items and replaces the 3rd
        var p2 = agent.preview(fx.member(), "ag-m1", fx.roomId(),
                "保留前2首，其余换成纯音乐，别放钢琴曲", p1.planId(), null);
        assertThat(p2.actionType()).isEqualTo("QUEUE_REFINE");
        assertThat(p2.operations().get(0).recordingId()).isEqualTo(p1.operations().get(0).recordingId());
        assertThat(p2.operations().get(1).recordingId()).isEqualTo(p1.operations().get(1).recordingId());

        // Telemetry persisted
        assertThat(db.sql("SELECT COUNT(*) FROM agent_telemetry WHERE room_id = ?")
                .param(fx.roomId()).query(Integer.class).single()).isEqualTo(2);
    }

    @Test
    void queueVersionConflictBlocksStaleConfirmUntilRePreview() {
        var fx = setupRoomWithQueue("agent-r2", "ag-o2", "ag-m2");

        var plan = agent.preview(fx.member(), "ag-m2", fx.roomId(), "来2首适合夜间写代码的纯音乐，别放钢琴曲", null, null);
        assertThat(plan.expectedQueueVersion()).isEqualTo(1L);

        // Meanwhile owner mutates the queue, bumping queue_version to 2
        var ownerEdit = gateway.applyWhitelistedPlan(fx.roomId(), "ag-o2", "owner-insert-1", 1L,
                List.of(new WhitelistedAction("ADD", "owner-song", "rec-lantern-guitar", "Lantern Drift", "Warm Strings", "self_hosted", "")),
                "房主插歌");
        assertThat(ownerEdit.ok()).isTrue();
        assertThat(ownerEdit.newQueueVersion()).isEqualTo(2L);

        // Member confirming stale v1 plan gets 409 conflict without corrupting queue
        var conflict = agent.confirm("ag-m2", plan.planId(), null);
        assertThat(conflict.ok()).isFalse();
        assertThat(conflict.httpStatus()).isEqualTo(409);
        assertThat(conflict.code()).isEqualTo("E4009");

        // Re-preview binds v2 and confirms cleanly
        var fresh = agent.preview(fx.member(), "ag-m2", fx.roomId(), "来2首适合夜间写代码的纯音乐，别放钢琴曲", null, null);
        assertThat(fresh.expectedQueueVersion()).isEqualTo(2L);
        var committed = agent.confirm("ag-m2", fresh.planId(), null);
        assertThat(committed.ok()).isTrue();
        assertThat(committed.addedCount()).isEqualTo(2);
        assertThat(gateway.readRoomQueue(fx.roomId(), "ag-o2").items()).hasSize(4);
    }

    @Test
    void revokedPermissionOrLeftMemberCannotConfirmExistingPlan() {
        var fx = setupRoomWithQueue("agent-r3", "ag-o3", "ag-m3");
        var plan = agent.preview(fx.member(), "ag-m3", fx.roomId(), "来2首纯音乐", null, null);

        // Owner revokes memberCanManageQueue
        db.sql("UPDATE rooms SET member_can_manage_queue = FALSE WHERE id = ?").param(fx.roomId()).update();
        var denied = agent.confirm("ag-m3", plan.planId(), null);
        assertThat(denied.ok()).isFalse();
        assertThat(denied.httpStatus()).isEqualTo(403);
        assertThat(gateway.readRoomQueue(fx.roomId(), "ag-o3").items()).hasSize(1);

        // Even if re-enabled, invalidated plan cannot be reused
        db.sql("UPDATE rooms SET member_can_manage_queue = TRUE WHERE id = ?").param(fx.roomId()).update();
        assertThat(agent.confirm("ag-m3", plan.planId(), null).ok()).isFalse();
    }

    @Test
    void dedupProtectsPlayingItemAndPreservesDifferentCoverageSources() {
        var fx = setupRoomWithQueue("agent-r4", "ag-o4", "ag-m4");
        // Add: (1) exact same self_hosted duplicate of playing item, (2) platform source copy with different coverage
        db.sql("""
                INSERT INTO room_queue_items (room_id, position, item_id, recording_id, source_type, title, artist, image_url, link_url, resource_id, audio_url)
                VALUES (?, 1, 'q-dup-same', 'rec-midnight-rain-studio', 'self_hosted', 'Midnight Rain', 'Quiet Studio Ensemble', '', '', '', 'https://example.invalid/1.mp3'),
                       (?, 2, 'q-dup-diff-src', 'rec-midnight-rain-studio', 'platform', 'Midnight Rain', 'Quiet Studio Ensemble', '', '', '', 'https://example.invalid/1-p.mp3')
                """).params(fx.roomId(), fx.roomId()).update();

        var plan = agent.preview(fx.owner(), "ag-o4", fx.roomId(), "帮我给队列去重", null, null);
        assertThat(plan.actionType()).isEqualTo("QUEUE_DEDUP");
        // Playing item protected, different-source copy kept with warning, identical duplicate removed
        assertThat(plan.operations()).anyMatch(o -> "KEEP".equals(o.op()) && "q-playing".equals(o.itemId()));
        assertThat(plan.operations()).anyMatch(o -> "KEEP".equals(o.op()) && "q-dup-diff-src".equals(o.itemId()));
        assertThat(plan.operations()).anyMatch(o -> "REMOVE".equals(o.op()) && "q-dup-same".equals(o.itemId()));
        assertThat(plan.warnings()).isNotEmpty();

        var confirmed = agent.confirm("ag-o4", plan.planId(), null);
        assertThat(confirmed.ok()).isTrue();
        assertThat(confirmed.removedCount()).isEqualTo(1);
        var remainingIds = gateway.readRoomQueue(fx.roomId(), "ag-o4").items().stream()
                .map(RoomAgentGateway.QueueItemInfo::itemId).toList();
        assertThat(remainingIds).containsExactly("q-playing", "q-dup-diff-src");
    }

    @Test
    void confirmIdempotencyCancelAndModelTimeoutKeepManualOperationsSafe() {
        var fx = setupRoomWithQueue("agent-r5", "ag-o5", "ag-m5");

        // Model timeout reports exact failed stage without touching room queue
        assertThatThrownBy(() -> agent.preview(fx.owner(), "ag-o5", fx.roomId(), "点歌 [SIMULATE_TIMEOUT]", null, null))
                .isInstanceOf(ModelUnavailableException.class);
        assertThat(gateway.readRoomQueue(fx.roomId(), "ag-o5").items()).hasSize(1);

        // Cancel invalidates plan permanently
        var cancelledPlan = agent.preview(fx.owner(), "ag-o5", fx.roomId(), "来1首纯音乐", null, null);
        assertThat(agent.cancel("ag-o5", cancelledPlan.planId())).isTrue();
        assertThat(agent.confirm("ag-o5", cancelledPlan.planId(), null).httpStatus()).isEqualTo(409);

        // Another user cannot confirm owner's plan; duplicate confirm by owner replays receipt once
        var plan = agent.preview(fx.owner(), "ag-o5", fx.roomId(), "来2首纯音乐", null, null);
        assertThat(agent.confirm("ag-m5", plan.planId(), null).httpStatus()).isEqualTo(403);

        var first = agent.confirm("ag-o5", plan.planId(), null);
        var retry = agent.confirm("ag-o5", plan.planId(), null);
        assertThat(first.ok()).isTrue();
        assertThat(retry.ok()).isTrue();
        assertThat(retry.replayedFromReceipt()).isTrue();
        assertThat(gateway.readRoomQueue(fx.roomId(), "ag-o5").items()).hasSize(3); // 1 base + 2 added, NOT 5!
    }
}

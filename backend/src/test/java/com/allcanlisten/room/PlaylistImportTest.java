package com.allcanlisten.room;

import java.util.List;
import java.util.Map;

import com.allcanlisten.room.PlaylistImportService.ImportTrack;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class PlaylistImportTest {
    @Autowired RoomService rooms;
    @Autowired PlaylistImportService imports;
    @Autowired JsonMapper json;

    private String setupRoom() {
        var content = json.createObjectNode().put("infoType", "podcast")
                .put("audioUrl", "https://example.invalid/base.mp3").put("title", "Base");
        var create = new RoomCommand("CREATE", null, "owner", "imp-room", content, false, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null, "owner-id", 1L);
        String roomId = (String) rooms.execute(create).data().get("roomId");
        var enterOwner = new RoomCommand("ENTER", roomId, "owner", null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null, "owner-id", 1L);
        var enterMember = new RoomCommand("ENTER", roomId, "member", null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null, "member-id", 1L);
        rooms.execute(enterOwner);
        rooms.execute(enterMember);
        return roomId;
    }

    @Test
    void cancelledImportRejectsLateBatchAndReportsExactCounts() {
        String roomId = setupRoom();
        var job = imports.startJob(roomId, "owner-id", "https://example.invalid/pl/1", 5);
        long gen = job.cancelGeneration();

        var b1 = imports.commitBatch(job.jobId(), gen, List.of(
                new ImportTrack(0, "Song A", "Art", "https://example.invalid/a.mp3", "audio", null),
                new ImportTrack(1, "Song B", "Art", "https://example.invalid/b.mp3", "audio", null),
                new ImportTrack(2, "Bad C", "Art", "", "audio", "无版权")
        ), false);
        assertThat(b1.committed()).isTrue();
        assertThat(b1.job().successCount()).isEqualTo(2);
        assertThat(b1.job().failedCount()).isEqualTo(1);

        var cancelled = imports.cancelRoomImport(roomId, "owner-id");
        assertThat(cancelled.status()).isEqualTo("cancelled");
        assertThat(cancelled.cancelGeneration()).isEqualTo(gen + 1);

        // Late batch arriving with stale generation must commit zero items
        var late = imports.commitBatch(job.jobId(), gen, List.of(
                new ImportTrack(3, "Late D", "Art", "https://example.invalid/d.mp3", "audio", null)
        ), true);
        assertThat(late.committed()).isFalse();
        assertThat(late.job().status()).isEqualTo("cancelled");
        assertThat(late.job().addedCount()).isEqualTo(2);

        @SuppressWarnings("unchecked")
        var queue = (Map<String, Object>) rooms.snapshot(roomId, "owner-id").status().get("queue");
        @SuppressWarnings("unchecked")
        var items = (List<Map<String, Object>>) queue.get("items");
        assertThat(items).hasSize(3); // Base + Song A + Song B; Late D rejected
        assertThat(items).noneMatch(i -> "Late D".equals(i.get("title")));
    }

    @Test
    void retryDeduplicatesByOriginalPositionWhilePreservingIntentionalDuplicates() {
        String roomId = setupRoom();
        var job = imports.startJob(roomId, "owner-id", "https://example.invalid/pl/dup", 3);
        var dup0 = new ImportTrack(0, "Same Song", "Art", "https://example.invalid/same.mp3", "audio", null);
        var dup1 = new ImportTrack(1, "Same Song", "Art", "https://example.invalid/same.mp3", "audio", null);
        var track2 = new ImportTrack(2, "Next Song", "Art", "https://example.invalid/next.mp3", "audio", null);

        var first = imports.commitBatch(job.jobId(), job.cancelGeneration(), List.of(dup0, dup1), false);
        assertThat(first.job().addedCount()).isEqualTo(2);

        // Retry replays positions 0 and 1 alongside new position 2
        var retry = imports.commitBatch(job.jobId(), job.cancelGeneration(), List.of(dup0, dup1, track2), true);
        assertThat(retry.committed()).isTrue();
        assertThat(retry.job().status()).isEqualTo("completed");
        assertThat(retry.job().addedCount()).isEqualTo(3);

        @SuppressWarnings("unchecked")
        var queue = (Map<String, Object>) rooms.snapshot(roomId, "owner-id").status().get("queue");
        @SuppressWarnings("unchecked")
        var items = (List<Map<String, Object>>) queue.get("items");
        assertThat(items).hasSize(4); // Base + dup0 + dup1 + track2
        assertThat(items.stream().filter(i -> "Same Song".equals(i.get("title"))).count()).isEqualTo(2);
    }

    @Test
    void midImportPermissionRevocationStopsSubsequentBatches() {
        String roomId = setupRoom();
        var job = imports.startJob(roomId, "member-id", "https://example.invalid/pl/perm", 2);
        var b1 = imports.commitBatch(job.jobId(), job.cancelGeneration(), List.of(
                new ImportTrack(0, "Allowed 1", "Art", "https://example.invalid/1.mp3", "audio", null)
        ), false);
        assertThat(b1.committed()).isTrue();

        // Owner revokes memberCanImportPlaylist mid-import
        var revoke = new RoomCommand("SET_ROOM_PERMISSIONS", roomId, "owner", null, null, null,
                json.createObjectNode().put("memberCanImportPlaylist", false), null,
                null, null, null, null, null, null, null, null, null, null, null, null, null, "owner-id", 1L);
        assertThat(rooms.execute(revoke).code()).isEqualTo("0000");

        var b2 = imports.commitBatch(job.jobId(), job.cancelGeneration(), List.of(
                new ImportTrack(1, "Blocked 2", "Art", "https://example.invalid/2.mp3", "audio", null)
        ), true);
        assertThat(b2.committed()).isFalse();
        assertThat(b2.job().status()).isEqualTo("cancelled");
        assertThat(b2.job().addedCount()).isEqualTo(1);
    }
}

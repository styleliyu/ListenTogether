package com.allcanlisten.room;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.allcanlisten.room.RoomModels.MemberRow;
import com.allcanlisten.room.RoomModels.QueueItem;
import com.allcanlisten.room.RoomModels.QueueState;
import com.allcanlisten.room.RoomModels.RoomRow;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

@Service
class PlaylistImportService {
    private final JdbcClient db;
    private final JsonMapper json;
    private final RoomService rooms;
    private final RoomEventStore eventStore;
    private final RoomChannel channel;
    private final RoomTransactions tx;

    PlaylistImportService(
            JdbcClient db,
            JsonMapper json,
            RoomService rooms,
            RoomEventStore eventStore,
            RoomChannel channel,
            RoomTransactions tx) {
        this.db = db;
        this.json = json;
        this.rooms = rooms;
        this.eventStore = eventStore;
        this.channel = channel;
        this.tx = tx;
    }

    record ImportTrack(int originalPosition, String title, String artist, String audioUrl, String sourceType, String failureReason) {}

    record JobRow(
            String jobId, String roomId, String actorClientId, long actorMemberGeneration,
            String link, long cancelGeneration,
            String status, int totalCount, int parsedCount, int successCount, int failedCount, int addedCount,
            String message, long createdAt, long updatedAt) {
        Map<String, Object> view() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("jobId", jobId);
            m.put("roomId", roomId);
            m.put("link", link);
            m.put("cancelGeneration", cancelGeneration);
            m.put("status", status);
            m.put("total", totalCount);
            m.put("parsedCount", parsedCount);
            m.put("successCount", successCount);
            m.put("failedCount", failedCount);
            m.put("addedCount", addedCount);
            m.put("message", message);
            return m;
        }
    }

    record BatchCommitResult(boolean committed, JobRow job, List<Map<String, Object>> broadcasts) {}
    private record BatchCommitTx(String roomId, BatchCommitResult result, long latestSeq) {}
    private record CancelTx(JobRow job, long latestSeq) {}

    public JobRow startJob(String roomId, String actorClientId, String link, int totalCount) {
        return tx.inWriteTx(() -> {
            RoomRow room = rooms.lockRoom(roomId);
            if (room == null || !"OK".equals(room.state())) throw new IllegalArgumentException("房间不存在或已失效");
            MemberRow actor = rooms.findMember(roomId, actorClientId);
            if (actor == null) throw new SecurityException("成员不在当前房间");
            if (!room.canImportPlaylist(actorClientId)) throw new SecurityException("房主已关闭普通成员导入歌单权限");

            long now = System.currentTimeMillis();
            // Cancel any previous in-flight jobs in this room by advancing cancel_generation
            db.sql("""
                    UPDATE playlist_import_jobs
                    SET cancel_generation = cancel_generation + 1, status = 'cancelled',
                        message = '已被新的歌单导入任务替代', updated_at = ?
                    WHERE room_id = ? AND status IN ('started', 'progress')
                    """).params(now, roomId).update();

            String jobId = "imp_" + UUID.randomUUID();
            db.sql("""
                    INSERT INTO playlist_import_jobs (
                        job_id, room_id, actor_client_id, actor_member_generation, link, cancel_generation, status,
                        total_count, parsed_count, success_count, failed_count, added_count, message, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, 0, 'started', ?, 0, 0, 0, 0, '正在导入歌单', ?, ?)
                    """).params(jobId, roomId, actorClientId, actor.memberGeneration(), link,
                    Math.max(0, totalCount), now, now).update();
            return loadJobInternal(jobId);
        });
    }

    /**
     * Commits one parsed batch inside the room row lock, re-checking room state, actor membership/permission,
     * and cancel_generation. Retries deduplicate by (job_id, original_position) while preserving genuine
     * duplicate tracks at different original_positions in the source playlist.
     */
    public BatchCommitResult commitBatch(String jobId, long expectedGeneration, List<ImportTrack> batch, boolean finalBatch) {
        BatchCommitTx committed = tx.inWriteTx(() -> commitBatchInTx(jobId, expectedGeneration, batch, finalBatch));
        if (committed.latestSeq() > 0) {
            channel.afterExternalCommit(committed.roomId(), committed.latestSeq());
        }
        return committed.result();
    }

    private BatchCommitTx commitBatchInTx(String jobId, long expectedGeneration, List<ImportTrack> batch, boolean finalBatch) {
        JobRow job = db.sql("SELECT * FROM playlist_import_jobs WHERE job_id = ?")
                .param(jobId).query(JobRow.class).optional().orElse(null);
        if (job == null) throw new IllegalArgumentException("导入任务不存在");

        RoomRow room = rooms.lockRoom(job.roomId());
        long now = System.currentTimeMillis();
        // Re-read job under room lock to prevent cancel/commit race
        job = db.sql("SELECT * FROM playlist_import_jobs WHERE job_id = ?")
                .param(jobId).query(JobRow.class).single();

        if (!"started".equals(job.status()) && !"progress".equals(job.status())) {
            return new BatchCommitTx(job.roomId(), new BatchCommitResult(false, job, List.of()), 0L);
        }
        if (job.cancelGeneration() != expectedGeneration) {
            return new BatchCommitTx(job.roomId(), new BatchCommitResult(false, job, List.of()), 0L);
        }
        if (room == null || !"OK".equals(room.state())) {
            JobRow aborted = markStatus(jobId, "cancelled", "房间已关闭，导入已停止", now);
            return new BatchCommitTx(job.roomId(), new BatchCommitResult(false, aborted, List.of()), 0L);
        }
        MemberRow actor = rooms.findMember(room.id(), job.actorClientId());
        if (actor == null
                || job.actorMemberGeneration() <= 0
                || actor.memberGeneration() != job.actorMemberGeneration()
                || !room.canImportPlaylist(job.actorClientId())) {
            JobRow aborted = markStatus(jobId, "cancelled", "发起人已离房、重进或失去导入权限，停止后续入队", now);
            List<Map<String, Object>> events = List.of(progressEvent(aborted));
            long seq = eventStore.appendEvents(room.id(), room.eventSeq(), events, null, false, now);
            return new BatchCommitTx(room.id(), new BatchCommitResult(false, aborted, events), seq);
        }

        QueueState base = rooms.loadQueueIfPresent(room);
        boolean wasEmptyQueue = base != null && base.items().isEmpty();
        if (base == null) {
            QueueItem current = RoomModels.contentToQueueItem(json.readTree(room.content()));
            base = RoomModels.normalizeQueue(List.of(current), 0, current.id(), "sequence");
        }

        List<QueueItem> toAppend = new ArrayList<>();
        int newlyParsed = 0;
        int newlySucceeded = 0;
        int newlyFailed = 0;

        for (ImportTrack track : batch) {
            int alreadyRecorded = db.sql("""
                    SELECT COUNT(*) FROM playlist_import_entries WHERE job_id = ? AND original_position = ?
                    """).params(jobId, track.originalPosition()).query(Integer.class).single();
            if (alreadyRecorded > 0) continue; // Idempotent retry by (job_id, original_position)

            newlyParsed++;
            if (track.audioUrl() == null || track.audioUrl().isBlank() || (track.failureReason() != null && !track.failureReason().isBlank())) {
                newlyFailed++;
                db.sql("INSERT INTO playlist_import_entries (job_id, original_position, queue_item_id) VALUES (?, ?, '')")
                        .params(jobId, track.originalPosition()).update();
                continue;
            }
            // Unique queue item id per (jobId, originalPosition) preserves intentional duplicates in playlist
            String queueItemId = jobId + ":" + track.originalPosition();
            String sourceType = (track.sourceType() == null || track.sourceType().isBlank()) ? "audio" : track.sourceType();
            toAppend.add(new QueueItem(
                    queueItemId, sourceType,
                    track.title() == null || track.title().isBlank() ? "未命名曲目" : track.title(),
                    track.artist() == null ? "" : track.artist(),
                    "", "", "", track.audioUrl()));
            db.sql("INSERT INTO playlist_import_entries (job_id, original_position, queue_item_id) VALUES (?, ?, ?)")
                    .params(jobId, track.originalPosition(), queueItemId).update();
            newlySucceeded++;
        }

        List<Map<String, Object>> broadcasts = new ArrayList<>();
        if (!toAppend.isEmpty()) {
            List<String> existingIds = base.items().stream().map(QueueItem::id).toList();
            List<QueueItem> distinctAppend = RoomModels.ensureDistinctItemIds(existingIds, toAppend);
            List<QueueItem> combined = new ArrayList<>(base.items());
            combined.addAll(distinctAppend);
            QueueState next = RoomModels.normalizeQueue(combined, base.currentIndex(), base.currentItemId(), base.playMode());
            rooms.replaceQueueItems(room.id(), next.items());
            Map<String, Object> status = new LinkedHashMap<>();
            status.put("roomId", room.id());
            if (wasEmptyQueue && !next.items().isEmpty()) {
                QueueItem first = next.items().get(next.currentIndex());
                Map<String, Object> contentMap = RoomModels.itemToContent(first);
                long nextPlayEpoch = room.playEpoch() + 1;
                db.sql("""
                        UPDATE rooms SET content = ?, has_queue = TRUE, current_index = ?, current_item_id = ?,
                            play_mode = ?, play_status = 'PAUSED', content_stamp = 0, operate_stamp = ?,
                            play_epoch = ?, play_epoch_started_at = ?, operator = ?, queue_version = queue_version + 1
                        WHERE id = ?
                        """).params(json.writeValueAsString(contentMap), next.currentIndex(), next.currentItemId(),
                        next.playMode(), now, nextPlayEpoch, now, actor.guestId(), room.id()).update();
                status.put("content", contentMap);
                status.put("playStatus", "PAUSED");
                status.put("contentStamp", 0L);
                status.put("operateStamp", now);
                status.put("playEpoch", nextPlayEpoch);
            } else {
                db.sql("""
                        UPDATE rooms SET has_queue = TRUE, current_index = ?, current_item_id = ?,
                            play_mode = ?, operator = ?, queue_version = queue_version + 1 WHERE id = ?
                        """).params(next.currentIndex(), next.currentItemId(), next.playMode(), actor.guestId(), room.id()).update();
                status.put("content", json.readTree(room.content()));
                status.put("playStatus", room.playStatus());
                status.put("contentStamp", room.contentStamp());
                status.put("operateStamp", room.operateStamp());
                status.put("playEpoch", room.playEpoch());
            }
            status.put("speedRate", room.speedRate());
            status.put("operator", actor.guestId());
            status.put("queue", next.view());
            status.put("currentIndex", next.currentIndex());
            if (next.currentItemId() != null) status.put("currentItemId", next.currentItemId());
            status.put("playMode", next.playMode());
            broadcasts.add(Map.of("responseType", "NEW_STATUS", "roomStatus", status));
        }

        int parsedCount = job.parsedCount() + newlyParsed;
        int successCount = job.successCount() + newlySucceeded;
        int failedCount = job.failedCount() + newlyFailed;
        int addedCount = job.addedCount() + toAppend.size();
        String nextStatus = finalBatch ? (successCount == 0 && failedCount > 0 ? "failed" : "completed") : "progress";
        String msg = finalBatch
                ? String.format("歌单导入完成：成功 %d 首，失败 %d 首", successCount, failedCount)
                : String.format("已导入 %d/%d 首", addedCount, job.totalCount());

        db.sql("""
                UPDATE playlist_import_jobs
                SET status = ?, parsed_count = ?, success_count = ?, failed_count = ?, added_count = ?,
                    message = ?, updated_at = ?
                WHERE job_id = ?
                """).params(nextStatus, parsedCount, successCount, failedCount, addedCount, msg, now, jobId).update();
        JobRow updated = loadJobInternal(jobId);
        broadcasts.add(progressEvent(updated));
        long latestSeq = eventStore.appendEvents(room.id(), room.eventSeq(), broadcasts, null, false, now);
        return new BatchCommitTx(room.id(), new BatchCommitResult(true, updated, broadcasts), latestSeq);
    }

    public JobRow cancelRoomImport(String roomId, String actorClientId) {
        CancelTx committed = tx.inWriteTx(() -> {
            RoomRow room = rooms.lockRoom(roomId);
            if (room == null || !"OK".equals(room.state())) throw new IllegalArgumentException("房间不存在或已失效");
            MemberRow actor = rooms.findMember(roomId, actorClientId);
            if (actor == null) throw new SecurityException("成员不在当前房间");
            if (!room.canImportPlaylist(actorClientId)) throw new SecurityException("没有取消导入的权限");

            long now = System.currentTimeMillis();
            JobRow active = db.sql("""
                    SELECT * FROM playlist_import_jobs
                    WHERE room_id = ? AND status IN ('started', 'progress')
                    ORDER BY created_at DESC LIMIT 1
                    """).param(roomId).query(JobRow.class).optional().orElse(null);
            if (active == null) return new CancelTx(null, 0L);

            db.sql("""
                    UPDATE playlist_import_jobs
                    SET cancel_generation = cancel_generation + 1, status = 'cancelled',
                        message = '歌单导入已取消', updated_at = ?
                    WHERE job_id = ?
                    """).params(now, active.jobId()).update();
            JobRow cancelled = loadJobInternal(active.jobId());
            long seq = eventStore.appendEvents(
                    roomId, room.eventSeq(), List.of(progressEvent(cancelled)), null, false, now);
            return new CancelTx(cancelled, seq);
        });
        if (committed.latestSeq() > 0) {
            channel.afterExternalCommit(roomId, committed.latestSeq());
        }
        return committed.job();
    }

    public JobRow loadJob(String jobId) {
        return tx.inReadTx(() -> loadJobInternal(jobId));
    }

    private JobRow loadJobInternal(String jobId) {
        return db.sql("SELECT * FROM playlist_import_jobs WHERE job_id = ?")
                .param(jobId).query(JobRow.class).optional().orElse(null);
    }

    private JobRow markStatus(String jobId, String status, String message, long now) {
        db.sql("UPDATE playlist_import_jobs SET status = ?, message = ?, updated_at = ? WHERE job_id = ?")
                .params(status, message, now, jobId).update();
        return loadJobInternal(jobId);
    }

    Map<String, Object> progressEvent(JobRow job) {
        return Map.of("responseType", "PLAYLIST_IMPORT_PROGRESS", "playlistImportProgress", job.view());
    }
}

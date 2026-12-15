package com.allcanlisten.room;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import com.allcanlisten.catalog.CatalogService;
import com.allcanlisten.catalog.SessionService;
import com.allcanlisten.catalog.SessionService.AuthenticatedUser;
import com.allcanlisten.recommend.RecommendationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.json.JsonMapper;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;

@SpringBootTest(properties = {"app.dj.scheduler-enabled=false", "app.redis.enabled=false",
        "app.sync.reconcile-interval-ms=3600000", "app.agent.mode=local"})
class Room06bReviewIT {
    @Autowired RoomService rooms;
    @Autowired RoomMediaService media;
    @Autowired RoomTransactions transactions;
    @Autowired RoomAgentGateway gateway;
    @Autowired PlaylistImportService imports;
    @Autowired RecommendationService recommendations;
    @Autowired SessionService sessions;
    @Autowired JdbcClient db;
    @Autowired JsonMapper json;
    @MockitoSpyBean CatalogService catalog;

    AuthenticatedUser owner, guest;
    String id;

    private AuthenticatedUser session(String nickname) {
        var ticket = sessions.issueSession(nickname, UUID.randomUUID().toString());
        return sessions.authenticate("Bearer " + ticket.token());
    }

    private Map<String,String> song(String key) {
        return Map.of("id", key, "title", key, "audioUrl", "https://example.invalid/" + key + ".mp3");
    }

    private RoomCommand cmd(AuthenticatedUser who, String op, Map<String,?> fields) {
        Map<String,Object> body = new HashMap<>(fields);
        body.put("x-pt-local-id", who.legacyLocalId());
        body.put("x-pt-stamp", System.currentTimeMillis());
        body.put("operateType", op);
        body.put("nickName", who == owner ? "owner" : "guest");
        body.put("roomId", id);
        return json.convertValue(body, RoomCommand.class);
    }

    private void membership(AuthenticatedUser who, String op) {
        assertThat(rooms.execute(cmd(who, op, Map.of()), who).code()).isEqualTo("0000");
    }

    private RoomMediaService.WsResult ws(AuthenticatedUser who, String op, Map<String,?> data) {
        var command = cmd(who, op, data);
        assertThat(command.validWs()).isTrue();
        var result = media.execute(command, rooms.findMember(id, who.legacyLocalId()).memberGeneration(), who.userId());
        assertThat(result.closeSession()).isFalse();
        return result;
    }

    private long seq() {
        return db.sql("SELECT event_seq FROM rooms WHERE id=?").param(id).query(Long.class).single();
    }

    private long epoch() {
        return db.sql("SELECT play_epoch FROM rooms WHERE id=?").param(id).query(Long.class).single();
    }

    @BeforeEach
    void open() {
        owner = session("owner");
        guest = session("guest");
        var data = Map.of("infoType", "podcast", "audioUrl", song("a").get("audioUrl"), "queue",
                Map.of("items", List.of(song("a"), song("b")), "currentIndex", 0));
        id = (String) rooms.execute(cmd(owner, "CREATE", Map.of("roomData", data)), owner).data().get("roomId");
        membership(owner, "ENTER");
        membership(guest, "ENTER");
    }

    @Test
    void duplicateEndAtQueueTailIsConsumedOnce() {
        assertThat(ws(owner,"SET_QUEUE_INDEX", Map.of("index",1)).latestSeq()).isPositive();
        var end = Map.of("direction","auto", "fromIndex",1, "fromItemId","b", "playEpoch",epoch());
        assertThat(ws(owner,"ADVANCE_QUEUE",end).latestSeq()).isPositive();
        long after = seq();
        ws(guest,"ADVANCE_QUEUE",end);
        assertThat(seq()).as("second end must not emit another status and notice").isEqualTo(after);
    }

    @Test
    void delayedEndCannotStartNewlyAppendedSongAfterQueueStopped() {
        ws(owner,"SET_QUEUE_INDEX", Map.of("index",1));
        var end = Map.of("direction","auto", "fromIndex",1, "fromItemId","b", "playEpoch",epoch());
        assertThat(ws(owner,"ADVANCE_QUEUE",end).latestSeq()).isPositive();
        assertThat(ws(owner,"APPEND_QUEUE",Map.of("items",List.of(song("c")))).latestSeq()).isPositive();
        ws(guest,"ADVANCE_QUEUE",end);
        assertThat(db.sql("SELECT play_status FROM rooms WHERE id=?").param(id).query(String.class).single())
                .isEqualTo("PAUSED");
    }

    @Test
    void legacyAutoCannotAdvanceNeverStartedPausedTrack() {
        assertThat(db.sql("SELECT play_status FROM rooms WHERE id=?").param(id).query(String.class).single())
                .isEqualTo("PAUSED");
        long before = seq();
        ws(guest, "ADVANCE_QUEUE", Map.of("direction","auto","fromIndex",0));
        assertThat(seq()).isEqualTo(before);
    }

    @Test
    void changedItemLinkIsNotTheSameRequest() {
        Map<String,String> item = new HashMap<>(song("c"));
        item.put("linkUrl","https://example.invalid/one");
        assertThat(ws(guest, "APPEND_QUEUE", Map.of("requestId","add", "items",List.of(item))).latestSeq()).isPositive();
        item.put("linkUrl","https://example.invalid/two");
        var replay = ws(guest, "APPEND_QUEUE", Map.of("requestId","add", "items",List.of(item)));
        assertThat(json.writeValueAsString(replay.replyToSender())).contains("E4009");
    }

    @Test
    void importCannotCrossLeaveAndReentry() {
        var job = imports.startJob(id, guest.legacyLocalId(), "https://example.invalid/list",1);
        membership(guest,"LEAVE");
        membership(guest,"ENTER");
        var result = imports.commitBatch(job.jobId(), job.cancelGeneration(), List.of(
                new PlaylistImportService.ImportTrack(0,"late","","https://example.invalid/late.mp3","audio",null)),true);
        assertThat(result.committed()).isFalse();
    }

    @Test
    void retriedEarlyBatchCannotReopenCompletedImport() {
        var job = imports.startJob(id, guest.legacyLocalId(), "https://example.invalid/list",2);
        var a = new PlaylistImportService.ImportTrack(0,"a","","https://example.invalid/a.mp3","audio",null);
        var b = new PlaylistImportService.ImportTrack(1,"b","","https://example.invalid/b.mp3","audio",null);
        imports.commitBatch(job.jobId(), job.cancelGeneration(), List.of(a),false);
        imports.commitBatch(job.jobId(), job.cancelGeneration(), List.of(b),true);
        long after = seq();
        imports.commitBatch(job.jobId(), job.cancelGeneration(), List.of(a),false);
        assertThat(db.sql("SELECT status FROM playlist_import_jobs WHERE job_id=?")
                .param(job.jobId()).query(String.class).single()).isEqualTo("completed");
        assertThat(seq()).isEqualTo(after);
    }

    @Test
    void expiredWhileWaitingForRoomLockCannotPauseDj() throws Exception {
        gateway.setDjEnabled(id,owner.legacyLocalId(),owner.userId(),true,3);
        var lease = gateway.claimDjRefillLease(id,"worker","p","g",10000);
        assertThat(lease.claimed()).isTrue();
        long before = seq();
        expireDuringLockWait(lease.taskId(), () -> gateway.pauseDjForUnavailable(id,lease.generation(),lease.slot(),
                lease.taskId(),"PAUSED_MODEL_UNAVAILABLE","late"));
        assertThat(seq()).as("expired worker must not emit a DJ pause").isEqualTo(before);
    }

    @Test
    void expiredWhileWaitingForRoomLockCannotAppend() throws Exception {
        gateway.setDjEnabled(id,owner.legacyLocalId(),owner.userId(),true,3);
        var sig = recommendations.computeRoomContextSignature(id);
        var lease = gateway.claimDjRefillLease(id,"worker",sig.profileSignature(),sig.grantSignature(),10000);
        assertThat(lease.claimed()).isTrue();
        var song = recommendations.recommendForDj(id,RecommendationService.canonicalRoundId(lease.baseQueueVersion()),
                List.of()).candidates().getFirst();
        assertThat(recommendations.isRecordingCommonlyPlayable(id,song.recordingId())).isTrue();
        expireDuringLockWait(lease.taskId(), () -> gateway.commitDjTailAppend(id,lease.generation(),lease.slot(),
                lease.taskId(),lease.baseQueueVersion(),lease.baseMemberVersion(),lease.baseProfileSig(),
                lease.baseGrantSig(),sig.profileSignature(),sig.grantSignature(),true,
                new RoomAgentGateway.WhitelistedAction("ADD",null,song.recordingId(),song.title(),
                        song.artist(),song.sourceKind(),""),"late"));
        assertThat(db.sql("SELECT count(*) FROM room_queue_items WHERE room_id=?").param(id)
                .query(Integer.class).single()).isEqualTo(2);
    }

    private void expireDuringLockWait(String taskId, Runnable operation) throws Exception {
        var locked = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var holder = pool.submit(() -> transactions.runWriteTx(() -> {
                rooms.lockRoom(id);
                locked.countDown();
                try {
                    assertThat(release.await(8, SECONDS)).isTrue();
                } catch (InterruptedException ex) { throw new IllegalStateException(ex); }
            }));
            try {
                assertThat(locked.await(5, SECONDS)).isTrue();
                long expires = System.currentTimeMillis() + 900;
                db.sql("UPDATE dj_refill_tasks SET lease_expires_at=? WHERE task_id=?")
                        .params(expires,taskId).update();
                var pending = pool.submit(operation);
                while (System.currentTimeMillis() <= expires) Thread.sleep(10);
                assertThat(pending.isDone()).isFalse();
                release.countDown();
                holder.get(5,SECONDS);
                pending.get(5,SECONDS);
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void validMidQueueEndAdvancesExactlyOnce() {
        ws(owner,"SET_QUEUE_INDEX",Map.of("index",0));
        var end = Map.of("direction","auto","fromIndex",0,"fromItemId","a","playEpoch",epoch());
        assertThat(ws(owner,"ADVANCE_QUEUE",end).latestSeq()).isPositive();
        long after = seq();
        ws(guest,"ADVANCE_QUEUE",end);
        assertThat(seq()).isEqualTo(after);
        assertThat(db.sql("SELECT current_item_id FROM rooms WHERE id=?").param(id).query(String.class).single())
                .isEqualTo("b");
    }

    @Test
    void voteCommittedBeforeLeaveStaysRemovedAfterReentry() {
        assertThat(recommendations.castVote(guest,id,"","rec-lantern-guitar").tallies()).hasSize(1);
        membership(guest,"LEAVE");
        membership(guest,"ENTER");
        assertThat(recommendations.listVotes(owner,id,"").tallies()).isEmpty();
    }

    @Test
    void lateVoteCannotSurviveLeaveAndReentry() throws Exception {
        String songId = "rec-lantern-guitar";
        var checked = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        doAnswer(call -> {
            checked.countDown();
            assertThat(resume.await(8, SECONDS)).isTrue();
            return call.callRealMethod();
        }).when(catalog).findRecording(songId);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var vote = pool.submit(() -> recommendations.castVote(guest,id,"",songId));
            try {
                assertThat(checked.await(5,SECONDS)).isTrue();
                membership(guest,"LEAVE");
            } finally {
                resume.countDown();
            }
            try {
                vote.get(5,SECONDS);
            } catch (java.util.concurrent.ExecutionException rejected) {
                assertThat(rejected.getCause()).isInstanceOf(SecurityException.class);
            }
        }
        membership(guest,"ENTER");
        assertThat(recommendations.listVotes(owner,id,"").tallies()).isEmpty();
    }
}

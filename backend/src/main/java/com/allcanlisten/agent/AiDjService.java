package com.allcanlisten.agent;

import java.util.List;
import java.util.UUID;

import com.allcanlisten.recommend.RecommendModels.CandidateView;
import com.allcanlisten.recommend.RecommendModels.GroupRecommendResponse;
import com.allcanlisten.recommend.RecommendationService;
import com.allcanlisten.recommend.RecommendationService.RoomContextSignature;
import com.allcanlisten.room.RoomAgentGateway;
import com.allcanlisten.room.RoomAgentGateway.DjCommitResult;
import com.allcanlisten.room.RoomAgentGateway.DjLeaseClaim;
import com.allcanlisten.room.RoomAgentGateway.DjRoomState;
import com.allcanlisten.room.RoomAgentGateway.WhitelistedAction;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Coordinates automatic tail-only AI DJ refills across instances.
 * Slow recommendation/model generation always runs OUTSIDE room row locks;
 * final queue mutation is strictly delegated to RoomAgentGateway with 6-guard re-verification.
 */
@Service
public class AiDjService {
    private static final long LEASE_TTL_MS = 15_000L;

    private final RoomAgentGateway roomGateway;
    private final RecommendationService recommend;
    private final String instanceId;
    private final boolean schedulerEnabled;
    private volatile boolean forceModelUnavailable = false;

    public AiDjService(
            RoomAgentGateway roomGateway,
            RecommendationService recommend,
            @Value("${app.dj.instance-id:}") String configuredInstanceId,
            @Value("${app.dj.scheduler-enabled:true}") boolean schedulerEnabled) {
        this.roomGateway = roomGateway;
        this.recommend = recommend;
        this.instanceId = (configuredInstanceId == null || configuredInstanceId.isBlank())
                ? "dj-" + UUID.randomUUID().toString().substring(0, 8)
                : configuredInstanceId.strip();
        this.schedulerEnabled = schedulerEnabled;
    }

    public record DjTickOptions(long simulateDelayMs, boolean simulateModelUnavailable, boolean autoRetryOnContextShift) {
        public static final DjTickOptions DEFAULT = new DjTickOptions(0L, false, true);
    }

    public record DjTickOutcome(
            boolean appended,
            String outcomeCode,
            String message,
            String instanceId,
            long generation,
            long slot,
            String recordingId,
            String appendedItemId,
            DjRoomState djState) {}

    public String instanceId() {
        return instanceId;
    }

    public void setForceModelUnavailable(boolean forceModelUnavailable) {
        this.forceModelUnavailable = forceModelUnavailable;
    }

    public DjRoomState getState(String roomId, String callerClientId) {
        return getState(roomId, callerClientId, null);
    }

    public DjRoomState getState(String roomId, String callerClientId, String authUserId) {
        DjRoomState state = roomGateway.readDjState(roomId, callerClientId, authUserId);
        if (state == null) throw new IllegalArgumentException("房间不存在或已关闭");
        return state;
    }

    public DjRoomState toggleDj(String roomId, String actorClientId, boolean enabled, Integer targetBuffer) {
        return toggleDj(roomId, actorClientId, null, enabled, targetBuffer);
    }

    public DjRoomState toggleDj(String roomId, String actorClientId, String authUserId, boolean enabled, Integer targetBuffer) {
        return roomGateway.setDjEnabled(roomId, actorClientId, authUserId, enabled, targetBuffer);
    }

    @Scheduled(fixedDelayString = "${app.dj.poll-interval-ms:2000}")
    void pollActiveDjRooms() {
        if (!schedulerEnabled) return;
        for (String roomId : roomGateway.listDjActiveRoomIds()) {
            try {
                tickRoom(roomId, DjTickOptions.DEFAULT);
            } catch (RuntimeException ignored) {
                // Keep scheduler resilient; manual room playback is never impacted
            }
        }
    }

    public DjTickOutcome tickRoom(String roomId, DjTickOptions options) {
        DjTickOptions opts = options == null ? DjTickOptions.DEFAULT : options;
        return runSingleCycle(roomId, opts, 0);
    }

    private DjTickOutcome runSingleCycle(String roomId, DjTickOptions opts, int attempt) {
        // 1. Capture pre-lease context signatures outside any room lock
        RoomContextSignature sigBefore = recommend.computeRoomContextSignature(roomId);

        // 2. Claim cross-instance unique lease for (roomId, djGeneration, slot)
        DjLeaseClaim lease = roomGateway.claimDjRefillLease(
                roomId, instanceId, sigBefore.profileSignature(), sigBefore.grantSignature(), LEASE_TTL_MS);
        if (!lease.claimed()) {
            return new DjTickOutcome(false, lease.skipReason(), "当前无须补歌或已被其他实例领取",
                    instanceId, lease.generation(), lease.slot(), null, null,
                    roomGateway.readDjState(roomId, null));
        }

        // 3. Slow selection / model generation strictly OUTSIDE DB lock
        if (opts.simulateModelUnavailable() || forceModelUnavailable) {
            if (opts.simulateDelayMs() > 0) sleepQuietly(opts.simulateDelayMs());
            String pauseMsg = "AI 选歌服务暂不可用，AI DJ 已暂停自动续歌，请继续手动点歌或稍后重试";
            roomGateway.pauseDjForUnavailable(
                    roomId, lease.generation(), lease.slot(), lease.taskId(),
                    "PAUSED_MODEL_UNAVAILABLE", pauseMsg);
            return new DjTickOutcome(false, "PAUSED_MODEL_UNAVAILABLE", pauseMsg,
                    instanceId, lease.generation(), lease.slot(), null, null,
                    roomGateway.readDjState(roomId, null));
        }

        GroupRecommendResponse rec;
        try {
            String roundId = RecommendationService.canonicalRoundId(lease.baseQueueVersion());
            rec = recommend.recommendForDj(roomId, roundId, lease.queueRecordingIds());
        } catch (RuntimeException ex) {
            String pauseMsg = "推荐服务暂时异常，AI DJ 已暂停自动续歌，保留手动控制";
            roomGateway.pauseDjForUnavailable(
                    roomId, lease.generation(), lease.slot(), lease.taskId(),
                    "PAUSED_MODEL_UNAVAILABLE", pauseMsg);
            return new DjTickOutcome(false, "PAUSED_MODEL_UNAVAILABLE", pauseMsg,
                    instanceId, lease.generation(), lease.slot(), null, null,
                    roomGateway.readDjState(roomId, null));
        }

        // Simulate external LLM/ranking latency AFTER candidate selection & BEFORE final 6-guard commit
        if (opts.simulateDelayMs() > 0 && !sleepQuietly(opts.simulateDelayMs())) {
            return new DjTickOutcome(false, "INTERRUPTED", "补歌任务被中断",
                    instanceId, lease.generation(), lease.slot(), null, null,
                    roomGateway.readDjState(roomId, null));
        }

        if (rec.candidates() == null || rec.candidates().isEmpty()) {
            String pauseMsg = (rec.notice() != null && !rec.notice().isBlank())
                    ? rec.notice()
                    : "当前跟听成员没有共同可播的候选曲目，AI DJ 已暂停自动续歌，建议使用自建曲库";
            roomGateway.pauseDjForUnavailable(
                    roomId, lease.generation(), lease.slot(), lease.taskId(),
                    "PAUSED_NO_CANDIDATE", pauseMsg);
            return new DjTickOutcome(false, "PAUSED_NO_CANDIDATE", pauseMsg,
                    instanceId, lease.generation(), lease.slot(), null, null,
                    roomGateway.readDjState(roomId, null));
        }

        CandidateView chosen = rec.candidates().getFirst();
        String reasonSummary = chosen.roomReasons() == null || chosen.roomReasons().isEmpty()
                ? "全体跟听成员共同可播"
                : String.join(" · ", chosen.roomReasons());

        // 4. Recompute live context signatures & playability right before atomic 6-guard commit
        RoomContextSignature sigAfter = recommend.computeRoomContextSignature(roomId);
        boolean stillPlayable = recommend.isRecordingCommonlyPlayable(roomId, chosen.recordingId());
        WhitelistedAction tailAction = new WhitelistedAction(
                "ADD", null, chosen.recordingId(), chosen.title(), chosen.artist(), chosen.sourceKind(), "");

        DjCommitResult commit = roomGateway.commitDjTailAppend(
                roomId, lease.generation(), lease.slot(), lease.taskId(),
                lease.baseQueueVersion(), lease.baseMemberVersion(),
                lease.baseProfileSig(), lease.baseGrantSig(),
                sigAfter.profileSignature(), sigAfter.grantSignature(),
                stillPlayable, tailAction, reasonSummary);

        if (commit.committed()) {
            recommend.recordCommittedDjExposure(roomId, chosen.recordingId());
            return new DjTickOutcome(true, "0000", commit.message(),
                    instanceId, lease.generation(), lease.slot(),
                    chosen.recordingId(), commit.appendedItemId(),
                    roomGateway.readDjState(roomId, null));
        }

        // If discarded due to member/preference/grant drift while DJ is still enabled, optionally re-select fresh once
        if (commit.shouldRetryFresh() && opts.autoRetryOnContextShift() && attempt == 0) {
            return runSingleCycle(roomId, new DjTickOptions(0L, false, false), 1);
        }

        return new DjTickOutcome(false, commit.code(), commit.message(),
                instanceId, lease.generation(), lease.slot(),
                null, null, roomGateway.readDjState(roomId, null));
    }

    private static boolean sleepQuietly(long ms) {
        try {
            Thread.sleep(Math.min(ms, 10_000L));
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}

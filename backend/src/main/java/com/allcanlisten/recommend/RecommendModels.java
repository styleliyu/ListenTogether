package com.allcanlisten.recommend;

import java.util.List;
import java.util.Map;

public final class RecommendModels {
    private RecommendModels() {}

    public record FeedbackRequest(
            String eventId,
            String roomId,
            String recordingId,
            String eventType,
            String actorUserId,
            String sourceAttribution,
            Double listenRatio,
            Long createdAt) {}

    public record FeedbackReceipt(
            String eventId,
            String eventType,
            String sourceAttribution,
            boolean deduplicated,
            boolean effectiveForProfile,
            long profileVersion,
            String message) {}

    public record ProfileUpdateRequest(
            Boolean personalizationEnabled,
            Boolean skippedOnboarding,
            List<String> explicitTags,
            List<String> explicitMoods,
            List<String> excludedTags,
            String preferInstrumental,
            Long expectedVersion) {}

    public record UserProfileView(
            String userId,
            long version,
            boolean personalizationEnabled,
            boolean onboardingCompleted,
            List<String> explicitTags,
            List<String> explicitMoods,
            List<String> excludedTags,
            String preferInstrumental,
            Map<String, Double> derivedTagWeights,
            Map<String, Double> derivedArtistWeights,
            Long clearedAt,
            long clearedBeforeTs,
            long updatedAt) {}

    public record VoteTallyItem(String recordingId, int voteCount, boolean myVoted) {}

    public record RoomVotesView(
            String roomId,
            String roundId,
            int activeMemberCount,
            List<VoteTallyItem> tallies) {}

    public record SessionPreference(
            List<String> tags,
            List<String> moods,
            List<String> excludeTags,
            Boolean instrumental) {}

    public record GroupRecommendRequest(
            String roundId,
            SessionPreference sessionRequest,
            List<String> pausedClientIds,
            List<String> excludeRecordingIds,
            Integer topK,
            Boolean commitExposure) {}

    public record CandidateView(
            String recordingId,
            String title,
            String artist,
            String versionLabel,
            int durationMs,
            String tags,
            String mood,
            boolean instrumental,
            String sourceKind,
            String provider,
            boolean commonPlayable,
            int playableMemberCount,
            int voteCount,
            double groupScore,
            List<String> roomReasons) {}

    public record GroupRecommendResponse(
            String roomId,
            String roundId,
            int activeListenerCount,
            String modelVersion,
            boolean cacheHit,
            String emptyReason,
            String notice,
            boolean suggestSelfHostedCatalog,
            int excludedByPlayabilityCount,
            List<CandidateView> candidates) {}

    public record OfflineModelArtifact(
            String artifactVersion,
            String datasetType,
            boolean loadedFromDisk,
            Map<String, Double> popularity,
            Map<String, Map<String, Double>> itemCfNeighbors,
            Map<String, List<Double>> itemVectors) {
        public static final OfflineModelArtifact BASELINE = new OfflineModelArtifact(
                "rule-baseline-v0", "none", false, Map.of(), Map.of(), Map.of());
    }
}

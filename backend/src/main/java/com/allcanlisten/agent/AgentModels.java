package com.allcanlisten.agent;

import java.util.List;
import java.util.Map;

final class AgentModels {
    private AgentModels() {}

    record PlannedOperation(
            String op, // ADD | REMOVE | KEEP | MOVE_NEXT
            String itemId,
            String recordingId,
            String title,
            String artist,
            String versionLabel,
            String sourceType,
            String audioUrl,
            String playableStatus,
            Boolean commonPlayable,
            String reason) {}

    record PlanProposal(
            String actionType, // QUEUE_ADD | QUEUE_DEDUP | QUEUE_REFINE
            String summary,
            List<PlannedOperation> operations,
            List<String> unknownConditions,
            List<String> warnings,
            String mode,
            String modelVersion,
            String promptVersion,
            long modelLatencyMs,
            int promptTokens,
            int completionTokens) {}

    record PlanRow(
            String planId, String roomId, String actorClientId, String actorUserId, long actorMemberGeneration,
            String parentPlanId,
            String prompt, String actionType, long expectedQueueVersion, String requestId, String status,
            String summary, String operationsJson, String unknownConditionsJson, String warningsJson,
            String modelVersion, String promptVersion, long createdAt, long expiresAt, Long confirmedAt,
            String resultJson) {}

    record PlanView(
            String planId, String roomId, String parentPlanId, String actionType, String status,
            long expectedQueueVersion, String requestId, String summary,
            List<PlannedOperation> operations, List<String> unknownConditions, List<String> warnings,
            String modelVersion, String promptVersion, long expiresAt, Map<String, Object> telemetry) {}
}

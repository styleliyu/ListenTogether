package com.allcanlisten.agent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import com.allcanlisten.agent.AgentModels.PlanProposal;
import com.allcanlisten.agent.AgentModels.PlanRow;
import com.allcanlisten.agent.AgentModels.PlanView;
import com.allcanlisten.agent.AgentModels.PlannedOperation;
import com.allcanlisten.agent.MusicAgentPlanner.ModelUnavailableException;
import com.allcanlisten.catalog.CatalogService;
import com.allcanlisten.catalog.SessionService.AuthenticatedUser;
import com.allcanlisten.room.RoomAgentGateway;
import com.allcanlisten.room.RoomAgentGateway.CommitOutcome;
import com.allcanlisten.room.RoomAgentGateway.CommitResult;
import com.allcanlisten.room.RoomAgentGateway.RoomQueueSnapshot;
import com.allcanlisten.room.RoomAgentGateway.WhitelistedAction;
import com.allcanlisten.room.RoomTransactions;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

@Service
public class MusicAgentService {
    private static final long PLAN_TTL_MS = 5L * 60 * 1000;

    private final JdbcClient db;
    private final JsonMapper json;
    private final CatalogService catalog;
    private final RoomAgentGateway roomGateway;
    private final MusicAgentPlanner planner;
    private final RoomTransactions tx;

    public MusicAgentService(
            JdbcClient db,
            JsonMapper json,
            CatalogService catalog,
            RoomAgentGateway roomGateway,
            MusicAgentPlanner planner,
            RoomTransactions tx) {
        this.db = db;
        this.json = json;
        this.catalog = catalog;
        this.roomGateway = roomGateway;
        this.planner = planner;
        this.tx = tx;
    }

    public PlanView preview(
            AuthenticatedUser user, String clientId, String roomId,
            String prompt, String parentPlanId, Consumer<Map<String, Object>> progressSink) {
        long startAll = System.nanoTime();
        String runId = "run_" + UUID.randomUUID();
        List<String> toolCalls = new ArrayList<>();
        List<String> candidateIds = new ArrayList<>();
        long toolLatencyMs = 0;

        emit(progressSink, "inspecting_queue", "正在核对房间权限与当前队列…");
        long tTool0 = System.nanoTime();
        RoomQueueSnapshot queue = roomGateway.readRoomQueue(roomId, clientId, user == null ? null : user.userId());
        toolCalls.add("inspectRoomQueue");
        if (queue == null) {
            recordTelemetry(runId, roomId, null, "local", "none", MusicAgentPlanner.PROMPT_VERSION,
                    toolCalls, candidateIds, "actor_not_in_room", 0, elapsedMs(tTool0), elapsedMs(startAll), 0, 0);
            throw new SecurityException("仅房间内活跃成员可使用点歌助手");
        }
        if (!queue.canManageQueue()) {
            recordTelemetry(runId, roomId, null, "local", "none", MusicAgentPlanner.PROMPT_VERSION,
                    toolCalls, candidateIds, "permission_denied", 0, elapsedMs(tTool0), elapsedMs(startAll), 0, 0);
            throw new SecurityException("房主已关闭普通成员管理队列权限，无法生成队列变更提案");
        }

        List<PlannedOperation> parentOps = null;
        if (parentPlanId != null && !parentPlanId.isBlank()) {
            PlanRow parent = loadPlan(parentPlanId);
            if (parent != null && parent.roomId().equals(roomId) && parent.actorClientId().equals(clientId)) {
                parentOps = parseOperations(parent.operationsJson());
                toolCalls.add("loadParentPlan:" + parentPlanId);
            }
        }

        emit(progressSink, "searching_catalog", "正在从受限曲库检索候选录音…");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> catalogItems = (List<Map<String, Object>>) catalog.search(user, "", null).get("items");
        toolCalls.add("searchCatalog:" + catalogItems.size());
        for (var item : catalogItems) candidateIds.add(String.valueOf(item.get("recordingId")));

        emit(progressSink, "checking_playability", "正在核对房间共同可播状态…");
        Map<String, Map<String, Object>> playabilityByRecId = new LinkedHashMap<>();
        if (user != null && user.legacyLocalId() != null && user.legacyLocalId().equals(clientId) && !candidateIds.isEmpty()) {
            try {
                var summary = catalog.evaluateRoomPlayability(user, roomId, candidateIds);
                @SuppressWarnings("unchecked")
                var rows = (List<Map<String, Object>>) summary.get("items");
                for (var r : rows) playabilityByRecId.put(String.valueOf(r.get("recordingId")), r);
                toolCalls.add("checkRoomPlayability:" + rows.size());
            } catch (RuntimeException ignored) {
                // Non-fatal fallback to caller-level playability
            }
        }
        toolLatencyMs = elapsedMs(tTool0);

        emit(progressSink, "planning", "正在生成可核对的操作预览卡…");
        PlanProposal proposal;
        try {
            proposal = planner.buildProposal(prompt, queue, catalogItems, playabilityByRecId, parentOps);
        } catch (ModelUnavailableException ex) {
            recordTelemetry(runId, roomId, null, "local", "unavailable", MusicAgentPlanner.PROMPT_VERSION,
                    toolCalls, candidateIds, ex.stage + ":" + ex.getMessage(), 0, toolLatencyMs, elapsedMs(startAll), 0, 0);
            throw ex;
        }

        long now = System.currentTimeMillis();
        String planId = "plan_" + UUID.randomUUID();
        String requestId = "req_" + UUID.randomUUID();
        long expiresAt = now + PLAN_TTL_MS;

        db.sql("""
                INSERT INTO agent_action_plans (
                    plan_id, room_id, actor_client_id, actor_user_id, actor_member_generation, parent_plan_id, prompt, action_type,
                    expected_queue_version, request_id, status, summary, operations_json,
                    unknown_conditions_json, warnings_json, model_version, prompt_version, created_at, expires_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'PENDING', ?, ?, ?, ?, ?, ?, ?, ?)
                """).params(
                planId, roomId, clientId, user == null ? null : user.userId(), queue.actorMemberGeneration(),
                (parentPlanId == null || parentPlanId.isBlank()) ? null : parentPlanId,
                prompt, proposal.actionType(), queue.queueVersion(), requestId,
                proposal.summary(), json.writeValueAsString(proposal.operations()),
                json.writeValueAsString(proposal.unknownConditions()),
                json.writeValueAsString(proposal.warnings()),
                proposal.modelVersion(), proposal.promptVersion(), now, expiresAt).update();

        long totalLatencyMs = elapsedMs(startAll);
        recordTelemetry(runId, roomId, planId, proposal.mode(), proposal.modelVersion(), proposal.promptVersion(),
                toolCalls, candidateIds, "", proposal.modelLatencyMs(), toolLatencyMs, totalLatencyMs,
                proposal.promptTokens(), proposal.completionTokens());

        Map<String, Object> telemetry = Map.of(
                "runId", runId,
                "mode", proposal.mode(),
                "toolLatencyMs", toolLatencyMs,
                "modelLatencyMs", proposal.modelLatencyMs(),
                "previewOverheadMs", Math.max(0, totalLatencyMs - proposal.modelLatencyMs()),
                "totalLatencyMs", totalLatencyMs);

        PlanView view = new PlanView(
                planId, roomId, (parentPlanId == null || parentPlanId.isBlank()) ? null : parentPlanId,
                proposal.actionType(), "PENDING", queue.queueVersion(), requestId, proposal.summary(),
                proposal.operations(), proposal.unknownConditions(), proposal.warnings(),
                proposal.modelVersion(), proposal.promptVersion(), expiresAt, telemetry);
        emit(progressSink, "plan_ready", proposal.summary());
        return view;
    }

    private record ConfirmTxResult(CommitResult result, String roomId, long latestSeq) {}

    public CommitResult confirm(String clientId, String planId, String overrideRequestId) {
        return confirm(null, clientId, planId, overrideRequestId);
    }

    public CommitResult confirm(AuthenticatedUser user, String clientId, String planId, String overrideRequestId) {
        ConfirmTxResult committed = tx.inWriteTx(() -> confirmInTx(user, clientId, planId, overrideRequestId));
        if (committed.latestSeq() > 0 && committed.roomId() != null) {
            roomGateway.notifyAfterCommit(committed.roomId(), committed.latestSeq());
        }
        return committed.result();
    }

    private ConfirmTxResult confirmInTx(AuthenticatedUser user, String clientId, String planId, String overrideRequestId) {
        // Lock plan row first (strict DAG lock order: agent_action_plans -> rooms) to serialize cancel vs confirm.
        PlanRow plan = db.sql("SELECT * FROM agent_action_plans WHERE plan_id = ? FOR UPDATE")
                .param(planId).query(PlanRow.class).optional().orElse(null);
        if (plan == null) {
            return new ConfirmTxResult(new CommitResult(false, 404, "E4004", "预览计划不存在", 0, 0, 0, false), null, 0L);
        }
        String authUserId = user == null ? null : user.userId();
        if (!plan.actorClientId().equals(clientId)
                || (plan.actorUserId() != null && authUserId != null && !plan.actorUserId().equals(authUserId))) {
            return new ConfirmTxResult(new CommitResult(false, 403, "E4003", "只有发起人本人可以确认该操作预览", plan.expectedQueueVersion(), 0, 0, false), plan.roomId(), 0L);
        }
        String reqId = (overrideRequestId != null && !overrideRequestId.isBlank()) ? overrideRequestId.strip() : plan.requestId();

        List<PlannedOperation> planned = parseOperations(plan.operationsJson());
        List<WhitelistedAction> executable = planned.stream()
                .filter(op -> "ADD".equals(op.op()) || "REMOVE".equals(op.op()) || "MOVE_NEXT".equals(op.op()))
                .map(op -> new WhitelistedAction(op.op(), op.itemId(), op.recordingId(), op.title(), op.artist(), op.sourceType(), op.audioUrl()))
                .toList();

        // Validate idempotent receipt against this exact plan + actions fingerprint.
        CommitResult existingReceipt = roomGateway.lookupMatchingReceiptInCurrentTx(
                plan.roomId(), clientId, planId, reqId, plan.expectedQueueVersion(), executable);
        if (existingReceipt != null) {
            return new ConfirmTxResult(existingReceipt, plan.roomId(), 0L);
        }

        long now = System.currentTimeMillis();
        if ("CANCELLED".equals(plan.status())) {
            return new ConfirmTxResult(new CommitResult(false, 409, "E4009", "该预览已取消，无法再次执行", plan.expectedQueueVersion(), 0, 0, false), plan.roomId(), 0L);
        }
        if ("CONFIRMED".equals(plan.status())) {
            return new ConfirmTxResult(new CommitResult(false, 409, "E4009", "该预览已确认执行，不能重复提交", plan.expectedQueueVersion(), 0, 0, false), plan.roomId(), 0L);
        }
        if ("CONFLICT".equals(plan.status())) {
            return new ConfirmTxResult(new CommitResult(false, 409, "E4009", "该预览已失效，请重新预览后再确认", plan.expectedQueueVersion(), 0, 0, false), plan.roomId(), 0L);
        }
        if ("DENIED".equals(plan.status()) || "EXPIRED".equals(plan.status()) || plan.expiresAt() <= now) {
            markPlanStatusIfPending(planId, "DENIED".equals(plan.status()) ? "DENIED" : "EXPIRED", null, now);
            return new ConfirmTxResult(new CommitResult(false, 410, "E4006", "预览已过期或失效，请重新预览", plan.expectedQueueVersion(), 0, 0, false), plan.roomId(), 0L);
        }
        if (!"PENDING".equals(plan.status())) {
            return new ConfirmTxResult(new CommitResult(false, 409, "E4009", "该预览状态已变更，无法确认", plan.expectedQueueVersion(), 0, 0, false), plan.roomId(), 0L);
        }

        if (executable.isEmpty()) {
            markPlanStatusIfPending(planId, "CONFIRMED", "{\"noChanges\":true}", now);
            return new ConfirmTxResult(new CommitResult(true, 200, "0000", "无须变更队列", plan.expectedQueueVersion(), 0, 0, false), plan.roomId(), 0L);
        }

        String effectiveUserId = authUserId != null ? authUserId : plan.actorUserId();
        CommitOutcome outcome = roomGateway.applyWhitelistedPlanInCurrentTx(
                plan.roomId(), clientId, effectiveUserId, plan.actorMemberGeneration(),
                planId, reqId, plan.expectedQueueVersion(), executable, plan.summary());
        CommitResult result = outcome.result();
        if (result.ok()) {
            int moved = markPlanStatusIfPending(planId, "CONFIRMED", json.writeValueAsString(result), now);
            if (moved != 1) {
                throw new IllegalStateException("Plan state transition violated for " + planId);
            }
        } else if (result.httpStatus() == 403) {
            markPlanStatusIfPending(planId, "DENIED", json.writeValueAsString(result), now);
        } else if (result.httpStatus() == 409) {
            markPlanStatusIfPending(planId, "CONFLICT", json.writeValueAsString(result), now);
        }
        return new ConfirmTxResult(result, plan.roomId(), outcome.latestSeq());
    }

    public boolean cancel(String clientId, String planId) {
        return cancel(null, clientId, planId);
    }

    public boolean cancel(AuthenticatedUser user, String clientId, String planId) {
        return tx.inWriteTx(() -> {
            PlanRow plan = db.sql("SELECT * FROM agent_action_plans WHERE plan_id = ? FOR UPDATE")
                    .param(planId).query(PlanRow.class).optional().orElse(null);
            if (plan == null) return false;
            String authUserId = user == null ? null : user.userId();
            if (!plan.actorClientId().equals(clientId)
                    || (plan.actorUserId() != null && authUserId != null && !plan.actorUserId().equals(authUserId))) {
                return false;
            }
            if (!"PENDING".equals(plan.status())) return false;
            int updated = db.sql("""
                    UPDATE agent_action_plans SET status = 'CANCELLED'
                    WHERE plan_id = ? AND status = 'PENDING'
                    """).param(planId).update();
            return updated > 0;
        });
    }

    public CommitResult getReceipt(String clientId, String roomId, String requestId) {
        return roomGateway.lookupReceipt(roomId, clientId, requestId);
    }

    private PlanRow loadPlan(String planId) {
        return db.sql("SELECT * FROM agent_action_plans WHERE plan_id = ?")
                .param(planId).query(PlanRow.class).optional().orElse(null);
    }

    private int markPlanStatusIfPending(String planId, String status, String resultJson, long now) {
        return db.sql("""
                UPDATE agent_action_plans SET status = ?, confirmed_at = ?, result_json = COALESCE(?, result_json)
                WHERE plan_id = ? AND status = 'PENDING'
                """).params(status, now, resultJson, planId).update();
    }

    private List<PlannedOperation> parseOperations(String rawJson) {
        return json.readValue(rawJson, new TypeReference<List<PlannedOperation>>() {});
    }

    private void recordTelemetry(
            String runId, String roomId, String planId, String mode, String modelVersion, String promptVersion,
            List<String> toolCalls, List<String> candidateIds, String error,
            long modelLatencyMs, long toolLatencyMs, long totalLatencyMs, int promptTokens, int completionTokens) {
        db.sql("""
                INSERT INTO agent_telemetry (
                    run_id, room_id, plan_id, mode, model_version, prompt_version, tool_calls_json,
                    candidate_ids_json, sanitized_error, model_latency_ms, tool_latency_ms, total_latency_ms,
                    prompt_tokens, completion_tokens, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """).params(
                runId, roomId, planId, mode, modelVersion, promptVersion,
                json.writeValueAsString(toolCalls), json.writeValueAsString(candidateIds),
                error == null ? "" : error, modelLatencyMs, toolLatencyMs, totalLatencyMs,
                promptTokens, completionTokens, System.currentTimeMillis()).update();
    }

    private static void emit(Consumer<Map<String, Object>> sink, String stage, String message) {
        if (sink != null) sink.accept(Map.of("stage", stage, "message", message));
    }

    private static long elapsedMs(long startNano) {
        return Math.max(0, (System.nanoTime() - startNano) / 1_000_000L);
    }
}

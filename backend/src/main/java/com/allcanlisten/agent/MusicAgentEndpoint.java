package com.allcanlisten.agent;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

import com.allcanlisten.agent.MusicAgentPlanner.ModelUnavailableException;
import com.allcanlisten.catalog.SessionService;
import com.allcanlisten.catalog.SessionService.AuthenticatedUser;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
class MusicAgentEndpoint {
    private final MusicAgentService agent;
    private final SessionService sessions;

    MusicAgentEndpoint(MusicAgentService agent, SessionService sessions) {
        this.agent = agent;
        this.sessions = sessions;
    }

    @PostMapping("/api/agent/preview")
    ResponseEntity<Map<String, Object>> preview(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @RequestBody Map<String, Object> body) {
        AuthenticatedUser user = sessions.authenticate(auth);
        if (user == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("code", "E4001", "showMsg", "请先获取服务端会话"));
        }
        String clientId = resolveClientId(user);
        String roomId = str(body.get("roomId"));
        String prompt = str(body.get("prompt"));
        String parentPlanId = str(body.get("parentPlanId"));
        if (roomId.isEmpty() || prompt.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("code", "E4000", "showMsg", "缺少 roomId 或指令内容"));
        }
        try {
            var plan = agent.preview(user, clientId, roomId, prompt, parentPlanId, null);
            return ResponseEntity.ok(Map.of("code", "0000", "data", plan));
        } catch (SecurityException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("code", "E4003", "showMsg", e.getMessage()));
        } catch (ModelUnavailableException e) {
            return ResponseEntity.status(HttpStatus.GATEWAY_TIMEOUT).body(Map.of(
                    "code", "E5004", "showMsg", e.getMessage(), "data", Map.of("failedStage", e.stage)));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("code", "E4000", "showMsg", e.getMessage()));
        }
    }

    @PostMapping(value = "/api/agent/preview/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    SseEmitter previewStream(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @RequestBody Map<String, Object> body) {
        SseEmitter emitter = new SseEmitter(15_000L);
        AuthenticatedUser user = sessions.authenticate(auth);
        if (user == null) {
            sendEvent(emitter, "error", Map.of("code", "E4001", "showMsg", "请先获取服务端会话"));
            emitter.complete();
            return emitter;
        }
        String clientId = resolveClientId(user);
        String roomId = str(body.get("roomId"));
        String prompt = str(body.get("prompt"));
        String parentPlanId = str(body.get("parentPlanId"));
        try {
            if (roomId.isEmpty() || prompt.isEmpty()) {
                sendEvent(emitter, "error", Map.of("code", "E4000", "showMsg", "缺少 roomId 或指令内容"));
                emitter.complete();
                return emitter;
            }
            var plan = agent.preview(user, clientId, roomId, prompt, parentPlanId,
                    progress -> sendEvent(emitter, "progress", progress));
            sendEvent(emitter, "plan", Map.of("code", "0000", "data", plan));
            emitter.complete();
        } catch (SecurityException e) {
            sendEvent(emitter, "error", Map.of("code", "E4003", "showMsg", e.getMessage()));
            emitter.complete();
        } catch (ModelUnavailableException e) {
            sendEvent(emitter, "error", Map.of("code", "E5004", "showMsg", e.getMessage(), "failedStage", e.stage));
            emitter.complete();
        } catch (RuntimeException e) {
            sendEvent(emitter, "error", Map.of("code", "E4000", "showMsg", e.getMessage() == null ? "生成预览失败" : e.getMessage()));
            emitter.complete();
        }
        return emitter;
    }

    @PostMapping("/api/agent/plans/{planId}/confirm")
    ResponseEntity<Map<String, Object>> confirm(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @PathVariable String planId,
            @RequestBody(required = false) Map<String, Object> body) {
        AuthenticatedUser user = sessions.authenticate(auth);
        if (user == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("code", "E4001", "showMsg", "请先获取服务端会话"));
        }
        String clientId = resolveClientId(user);
        String requestId = body != null ? str(body.get("requestId")) : "";
        var res = agent.confirm(user, clientId, planId, requestId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("code", res.code());
        out.put("showMsg", res.message());
        out.put("data", res);
        return ResponseEntity.status(res.httpStatus()).body(out);
    }

    @PostMapping("/api/agent/plans/{planId}/cancel")
    ResponseEntity<Map<String, Object>> cancel(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @PathVariable String planId,
            @RequestBody(required = false) Map<String, Object> body) {
        AuthenticatedUser user = sessions.authenticate(auth);
        if (user == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("code", "E4001", "showMsg", "请先获取服务端会话"));
        }
        String clientId = resolveClientId(user);
        boolean cancelled = agent.cancel(user, clientId, planId);
        if (!cancelled) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("code", "E4009", "showMsg", "计划已处理或无权取消"));
        }
        return ResponseEntity.ok(Map.of("code", "0000", "showMsg", "已取消本次点歌预览"));
    }

    @GetMapping("/api/agent/receipts/{roomId}/{requestId}")
    ResponseEntity<Map<String, Object>> receipt(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @PathVariable String roomId,
            @PathVariable String requestId) {
        AuthenticatedUser user = sessions.authenticate(auth);
        if (user == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("code", "E4001", "showMsg", "请先获取服务端会话"));
        }
        String clientId = resolveClientId(user);
        var res = agent.getReceipt(clientId, roomId, requestId);
        if (res == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("code", "E4004", "showMsg", "未查到已提交回执"));
        }
        return ResponseEntity.ok(Map.of("code", "0000", "data", res));
    }

    private String resolveClientId(AuthenticatedUser user) {
        if (user.legacyLocalId() != null && !user.legacyLocalId().isBlank()) {
            return user.legacyLocalId();
        }
        return user.userId();
    }

    private static String str(Object v) {
        return v instanceof String s ? s.strip() : "";
    }

    private static void sendEvent(SseEmitter emitter, String name, Object data) {
        try {
            emitter.send(SseEmitter.event().name(name).data(data));
        } catch (IOException ignored) {
            // Client disconnected
        }
    }
}

package com.allcanlisten.agent;

import java.util.Map;

import com.allcanlisten.agent.AiDjService.DjTickOptions;
import com.allcanlisten.catalog.SessionService;
import com.allcanlisten.catalog.SessionService.AuthenticatedUser;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
class AiDjEndpoint {
    private final AiDjService dj;
    private final SessionService sessions;
    private final boolean faultInjectionEnabled;

    AiDjEndpoint(
            AiDjService dj,
            SessionService sessions,
            @Value("${app.testing.fault-injection-enabled:false}") boolean faultInjectionEnabled) {
        this.dj = dj;
        this.sessions = sessions;
        this.faultInjectionEnabled = faultInjectionEnabled;
    }

    @GetMapping("/api/dj/rooms/{roomId}")
    ResponseEntity<Map<String, Object>> getState(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @PathVariable String roomId) {
        AuthenticatedUser user = sessions.authenticate(auth);
        if (user == null) return unauth();
        String clientId = resolveClientId(user);
        try {
            return ResponseEntity.ok(Map.of("code", "0000", "data", dj.getState(roomId, clientId, user.userId())));
        } catch (SecurityException e) {
            return forbidden(e.getMessage());
        } catch (IllegalArgumentException e) {
            return badRequest(e.getMessage());
        }
    }

    @PostMapping("/api/dj/rooms/{roomId}/toggle")
    ResponseEntity<Map<String, Object>> toggle(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @PathVariable String roomId,
            @RequestBody Map<String, Object> body) {
        AuthenticatedUser user = sessions.authenticate(auth);
        if (user == null) return unauth();
        String clientId = resolveClientId(user);
        boolean enabled = Boolean.TRUE.equals(body.get("enabled"));
        Integer targetBuffer = body.get("targetBuffer") instanceof Number n ? n.intValue() : null;
        try {
            var state = dj.toggleDj(roomId, clientId, user.userId(), enabled, targetBuffer);
            return ResponseEntity.ok(Map.of("code", "0000", "data", state));
        } catch (SecurityException e) {
            return forbidden(e.getMessage());
        } catch (IllegalArgumentException e) {
            return badRequest(e.getMessage());
        }
    }

    @PostMapping("/api/dj/rooms/{roomId}/tick")
    ResponseEntity<Map<String, Object>> tick(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @PathVariable String roomId,
            @RequestBody(required = false) Map<String, Object> body) {
        AuthenticatedUser user = sessions.authenticate(auth);
        if (user == null) return unauth();
        String clientId = resolveClientId(user);
        try {
            // Verify caller is in the room before triggering manual tick
            dj.getState(roomId, clientId, user.userId());
            long delayMs = body != null && body.get("simulateDelayMs") instanceof Number n ? n.longValue() : 0L;
            boolean failModel = body != null && Boolean.TRUE.equals(body.get("simulateModelUnavailable"));
            if (!faultInjectionEnabled && (delayMs > 0 || failModel)) {
                return forbidden("故障注入参数仅在隔离测试环境启用");
            }
            boolean autoRetry = body == null || !Boolean.FALSE.equals(body.get("autoRetryOnContextShift"));
            var outcome = dj.tickRoom(roomId, new DjTickOptions(delayMs, failModel, autoRetry));
            return ResponseEntity.ok(Map.of("code", "0000", "data", outcome));
        } catch (SecurityException e) {
            return forbidden(e.getMessage());
        } catch (IllegalArgumentException e) {
            return badRequest(e.getMessage());
        }
    }

    private static String resolveClientId(AuthenticatedUser user) {
        if (user.legacyLocalId() != null && !user.legacyLocalId().isBlank()) {
            return user.legacyLocalId();
        }
        return user.userId();
    }

    private static ResponseEntity<Map<String, Object>> unauth() {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("code", "E4001", "showMsg", "缺少发起人身份"));
    }

    private static ResponseEntity<Map<String, Object>> forbidden(String msg) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("code", "E4003", "showMsg", msg));
    }

    private static ResponseEntity<Map<String, Object>> badRequest(String msg) {
        return ResponseEntity.badRequest().body(Map.of("code", "E4000", "showMsg", msg));
    }
}

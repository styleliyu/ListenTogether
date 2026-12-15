package com.allcanlisten.catalog;

import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.allcanlisten.catalog.SessionService.AuthenticatedUser;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class CatalogEndpoint {
    private final SessionService sessions;
    private final CatalogService catalog;
    private final AudioStorageService storage;
    private final boolean faultInjectionEnabled;

    CatalogEndpoint(
            SessionService sessions,
            CatalogService catalog,
            AudioStorageService storage,
            @Value("${app.testing.fault-injection-enabled:false}") boolean faultInjectionEnabled) {
        this.sessions = sessions;
        this.catalog = catalog;
        this.storage = storage;
        this.faultInjectionEnabled = faultInjectionEnabled;
    }

    @PostMapping("/api/auth/session")
    Map<String, Object> createSession(@RequestBody(required = false) Map<String, Object> body) {
        String nick = body != null && body.get("nickName") instanceof String s ? s : "听众";
        String legacy = body != null && body.get("legacyLocalId") instanceof String s ? s : null;
        var issued = sessions.issueSession(nick, legacy);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("token", issued.token());
        data.put("userId", issued.userId());
        data.put("nickName", issued.nickname());
        if (issued.legacyLocalId() != null) data.put("legacyLocalId", issued.legacyLocalId());
        data.put("expiresAt", issued.expiresAt());
        return Map.of("code", "0000", "data", data);
    }

    @PostMapping("/api/auth/logout")
    ResponseEntity<Map<String, Object>> logout(@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth) {
        AuthenticatedUser user = sessions.authenticate(auth);
        if (user == null) return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("code", "E4001", "showMsg", "未登录或会话已失效"));
        sessions.logout(user);
        return ResponseEntity.ok(Map.of("code", "0000", "showMsg", "已退出登录并撤销凭证"));
    }

    @GetMapping("/api/catalog/search")
    Map<String, Object> search(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @RequestParam(value = "q", required = false) String query,
            @RequestParam(value = "version", required = false) String version) {
        AuthenticatedUser user = sessions.authenticate(auth);
        return Map.of("code", "0000", "data", catalog.search(user, query, version));
    }

    @PostMapping("/api/catalog/personal/upload")
    ResponseEntity<Map<String, Object>> uploadPersonal(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @RequestBody Map<String, Object> body) {
        AuthenticatedUser user = sessions.authenticate(auth);
        if (user == null) return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("code", "E4001", "showMsg", "请先登录后上传个人音频"));
        try {
            String title = body.get("title") instanceof String s ? s : "";
            String artist = body.get("artist") instanceof String s ? s : "";
            String version = body.get("versionLabel") instanceof String s ? s : "studio";
            int durationMs = body.get("durationMs") instanceof Number n ? n.intValue() : 2000;
            boolean shared = Boolean.TRUE.equals(body.get("shared"));
            String filename = body.get("filename") instanceof String s ? s : "upload.wav";
            String b64 = body.get("audioBase64") instanceof String s ? s : "";
            byte[] bytes = Base64.getDecoder().decode(b64);
            var saved = catalog.uploadPersonal(user, title, artist, version, durationMs, shared, filename, bytes);
            return ResponseEntity.ok(Map.of("code", "0000", "data", saved));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("code", "E4000", "showMsg", e.getMessage()));
        }
    }

    @PostMapping("/api/catalog/personal/{sourceId}/share")
    ResponseEntity<Map<String, Object>> toggleShare(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @PathVariable String sourceId,
            @RequestBody Map<String, Object> body) {
        AuthenticatedUser user = sessions.authenticate(auth);
        if (user == null) return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("code", "E4001", "showMsg", "未登录"));
        boolean shared = Boolean.TRUE.equals(body.get("shared"));
        if (!catalog.setPersonalSharing(user, sourceId, shared)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("code", "E4003", "showMsg", "仅上传者可修改共享状态"));
        }
        return ResponseEntity.ok(Map.of("code", "0000", "data", Map.of("sourceId", sourceId, "shared", shared)));
    }

    @PostMapping("/api/catalog/recordings/{recordingId}/playback")
    ResponseEntity<Map<String, Object>> requestPlayback(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @PathVariable String recordingId,
            @RequestBody(required = false) Map<String, Object> body) {
        AuthenticatedUser user = sessions.authenticate(auth);
        if (user == null) return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("code", "E4001", "showMsg", "请先获取服务端会话"));
        Long ttlMs = body != null && body.get("ttlMs") instanceof Number n ? n.longValue() : null;
        var decision = catalog.issuePlaybackTicket(user, recordingId, ttlMs);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("recordingId", recordingId);
        data.put("playableStatus", decision.status());
        data.put("reason", decision.reason());
        data.put("hasSelfHostedAlternative", decision.hasSelfHostedAlternative());
        if (decision.sourceKind() != null) data.put("sourceKind", decision.sourceKind());
        if (decision.provider() != null) data.put("provider", decision.provider());
        if (!decision.ok()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("code", "E4003", "showMsg", decision.reason(), "data", data));
        }
        data.put("ticket", decision.ticket());
        data.put("streamUrl", decision.streamUrl());
        data.put("expiresAt", decision.expiresAt());
        data.put("attribution", decision.attribution());
        data.put("licenseSource", decision.licenseSource());
        return ResponseEntity.ok(Map.of("code", "0000", "data", data));
    }

    @GetMapping("/api/catalog/stream/{ticket}")
    ResponseEntity<?> stream(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @RequestHeader(value = HttpHeaders.RANGE, required = false) String rangeHeader,
            @PathVariable String ticket) {
        AuthenticatedUser user = sessions.authenticate(auth);
        if (user == null) return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("code", "E4001", "showMsg", "未登录或会话已失效"));
        var res = catalog.resolveStreamTicket(user, ticket);
        if (res.httpStatus() != 200) {
            return ResponseEntity.status(res.httpStatus()).body(Map.of("code", "E4003", "showMsg", res.reason()));
        }
        Long start = null, end = null;
        boolean partial = false;
        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            String spec = rangeHeader.substring("bytes=".length()).split(",")[0].strip();
            String[] parts = spec.split("-", 2);
            if (!parts[0].isEmpty()) start = Long.parseLong(parts[0]);
            if (parts.length > 1 && !parts[1].isEmpty()) end = Long.parseLong(parts[1]);
            partial = true;
        }
        var slice = storage.readSlice(res.storageKey(), start, end);
        if (slice == null) return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE).build();

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType(res.mimeType()));
        headers.setContentLength(slice.data().length);
        headers.set(HttpHeaders.ACCEPT_RANGES, "bytes");
        headers.setCacheControl("private, no-store");
        if (partial) {
            headers.set(HttpHeaders.CONTENT_RANGE, "bytes " + slice.start() + "-" + slice.end() + "/" + slice.totalSize());
            return new ResponseEntity<>(slice.data(), headers, HttpStatus.PARTIAL_CONTENT);
        }
        return new ResponseEntity<>(slice.data(), headers, HttpStatus.OK);
    }

    @PostMapping("/api/catalog/rooms/{roomId}/playability")
    ResponseEntity<Map<String, Object>> roomPlayability(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @PathVariable String roomId,
            @RequestBody Map<String, Object> body) {
        AuthenticatedUser user = sessions.authenticate(auth);
        if (user == null) return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("code", "E4001", "showMsg", "未登录"));
        @SuppressWarnings("unchecked")
        List<String> recordingIds = body.get("recordingIds") instanceof List<?> list
                ? list.stream().filter(String.class::isInstance).map(String.class::cast).toList()
                : List.of();
        try {
            var data = catalog.evaluateRoomPlayability(user, roomId, recordingIds);
            return ResponseEntity.ok(Map.of("code", "0000", "data", data));
        } catch (SecurityException e) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("code", "E4003", "showMsg", e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("code", "E4004", "showMsg", e.getMessage()));
        }
    }

    @PostMapping("/api/catalog/grants/{provider}")
    ResponseEntity<Map<String, Object>> upsertMyGrant(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @PathVariable String provider,
            @RequestBody Map<String, Object> body) {
        if (!faultInjectionEnabled) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("code", "E4003", "showMsg", "测试授权写入仅在隔离测试环境启用"));
        }
        AuthenticatedUser user = sessions.authenticate(auth);
        if (user == null) return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("code", "E4001", "showMsg", "未登录"));
        String status = body != null && body.get("status") instanceof String s ? s : "AUTHORIZED";
        String entitlement = body != null && body.get("entitlement") instanceof String s ? s : "FULL";
        String regionCode = body != null && body.get("regionCode") instanceof String s ? s : "CN";
        long ttlMs = body != null && body.get("ttlMs") instanceof Number n ? n.longValue() : 3_600_000L;
        catalog.upsertProviderGrant(user, provider, status, entitlement, regionCode, ttlMs);
        return ResponseEntity.ok(Map.of("code", "0000", "data", Map.of(
                "provider", provider.strip().toLowerCase(),
                "status", status.strip().toUpperCase(),
                "entitlement", entitlement.strip().toUpperCase())));
    }
}

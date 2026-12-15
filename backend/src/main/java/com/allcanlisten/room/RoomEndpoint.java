package com.allcanlisten.room;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.allcanlisten.catalog.SessionService;
import com.allcanlisten.catalog.SessionService.AuthenticatedUser;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

@RestController
@EnableWebSocket
class RoomEndpoint implements WebSocketConfigurer, WebMvcConfigurer {
    private final RoomChannel channel;
    private final PlaylistImportService imports;
    private final SessionService sessions;
    private final String[] allowedOrigins;

    RoomEndpoint(
            RoomChannel channel,
            PlaylistImportService imports,
            SessionService sessions,
            @Value("${app.cors.allowed-origin-patterns:http://127.0.0.1:*,http://localhost:*}") String[] allowedOrigins) {
        this.channel = channel;
        this.imports = imports;
        this.sessions = sessions;
        this.allowedOrigins = allowedOrigins;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(channel, "/ws").setAllowedOriginPatterns(allowedOrigins);
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/**")
                .allowedOriginPatterns(allowedOrigins)
                .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS")
                .allowedHeaders("*")
                .exposedHeaders("Content-Range", "Accept-Ranges")
                .maxAge(3600);
    }

    @PostMapping("/api/playlist-import/cancel")
    ResponseEntity<Map<String, Object>> cancelPlaylistImport(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @RequestBody Map<String, Object> body) {
        AuthenticatedUser user = null;
        if (auth != null && !auth.isBlank()) {
            user = sessions.authenticate(auth);
            if (user == null) {
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                        .body(Map.of("code", "E4001", "showMsg", "未登录或会话已失效"));
            }
        }
        String roomId = body.get("roomId") instanceof String s ? s : "";
        String clientId = user != null
                ? RoomService.resolvePrincipalClientId(user)
                : (body.get("x-pt-local-id") instanceof String s ? s : "");
        try {
            var cancelled = imports.cancelRoomImport(roomId, clientId);
            if (cancelled != null) {
                return ResponseEntity.ok(Map.of("code", "0000", "data", cancelled.view()));
            }
            return ResponseEntity.ok(Map.of("code", "0000", "showMsg", "当前没有进行中的导入任务"));
        } catch (SecurityException e) {
            return ResponseEntity.ok(Map.of("code", "E4003", "showMsg", e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.ok(Map.of("code", "E4004", "showMsg", e.getMessage()));
        }
    }

    @PostMapping("/api/room-operate")
    ResponseEntity<Map<String, Object>> operate(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @RequestBody RoomCommand command) {
        AuthenticatedUser user = null;
        if (auth != null && !auth.isBlank()) {
            user = sessions.authenticate(auth);
            if (user == null) {
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                        .body(Map.of("code", "E4001", "showMsg", "未登录或会话已失效"));
            }
        }
        var result = channel.execute(command, user);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", result.code());
        if (result.data() != null) body.put("data", result.data());
        if (result.showMsg() != null) body.put("showMsg", result.showMsg());
        return ResponseEntity.ok(body);
    }

    @PostMapping("/api/pt-service")
    ResponseEntity<Map<String, Object>> ptService(@RequestBody(required = false) Map<String, Object> req) {
        String operate = req != null && req.get("operate") instanceof String s ? s.strip() : "";
        if ("TIME".equalsIgnoreCase(operate)) {
            return ResponseEntity.ok(Map.of("code", "0000", "data", Map.of("stamp", System.currentTimeMillis())));
        }
        return ResponseEntity.badRequest().body(Map.of("code", "E4000", "showMsg", "不支持的服务操作"));
    }

    @PostMapping("/api/parse-text")
    Map<String, Object> parseText(@RequestBody Map<String, Object> req) {
        String link = req.get("link") instanceof String s ? s.strip() : "";
        if (!link.matches("(?i)^https?://.+\\.(mp3|wav|m4a|ogg|flac|aac)(\\?.*)?$")) {
            return Map.of("code", "E4000", "showMsg", "当前仅支持直链音频地址");
        }
        String path = URI.create(link).getPath();
        String title = (path != null && path.contains("/")) ? path.substring(path.lastIndexOf('/') + 1) : "直链音频";
        if (title.isBlank()) title = "直链音频";
        String itemId = "audio:" + link;
        Map<String, Object> item = Map.of(
                "id", itemId, "sourceType", "audio", "title", title,
                "artist", "直链音频", "imageUrl", "", "linkUrl", link, "resourceId", "", "audioUrl", link);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("infoType", "podcast");
        data.put("audioUrl", link);
        data.put("sourceType", "audio");
        data.put("title", title);
        data.put("imageUrl", "");
        data.put("linkUrl", link);
        data.put("seriesName", "直链音频");
        data.put("queue", Map.of("items", List.of(item), "currentIndex", 0, "currentItemId", itemId, "playMode", "sequence"));
        return Map.of("code", "0000", "data", data);
    }
}

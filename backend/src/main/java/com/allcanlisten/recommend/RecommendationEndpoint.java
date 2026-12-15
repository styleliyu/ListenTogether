package com.allcanlisten.recommend;

import java.util.List;
import java.util.Map;

import com.allcanlisten.catalog.SessionService;
import com.allcanlisten.catalog.SessionService.AuthenticatedUser;
import com.allcanlisten.recommend.RecommendModels.FeedbackRequest;
import com.allcanlisten.recommend.RecommendModels.GroupRecommendRequest;
import com.allcanlisten.recommend.RecommendModels.ProfileUpdateRequest;
import com.allcanlisten.recommend.RecommendationService.VersionConflictException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class RecommendationEndpoint {
    private final RecommendationService recommend;
    private final SessionService sessions;

    RecommendationEndpoint(RecommendationService recommend, SessionService sessions) {
        this.recommend = recommend;
        this.sessions = sessions;
    }

    @PostMapping("/api/recommend/feedback")
    ResponseEntity<Map<String, Object>> recordFeedback(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @RequestBody FeedbackRequest body) {
        AuthenticatedUser user = sessions.authenticate(auth);
        if (user == null) return unauth();
        try {
            var receipt = recommend.recordFeedback(user, body);
            return ResponseEntity.ok(Map.of("code", "0000", "data", receipt));
        } catch (IllegalArgumentException e) {
            return badRequest(e.getMessage());
        }
    }

    @PostMapping("/api/recommend/rooms/{roomId}/skip")
    ResponseEntity<Map<String, Object>> recordRoomSkip(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @PathVariable String roomId,
            @RequestBody Map<String, Object> body) {
        AuthenticatedUser user = sessions.authenticate(auth);
        if (user == null) return unauth();
        try {
            String recId = body != null && body.get("recordingId") instanceof String s ? s : "";
            String baseEventId = body != null && body.get("eventId") instanceof String s ? s : "";
            var data = recommend.recordRoomSkipAttribution(user, roomId, recId, baseEventId);
            return ResponseEntity.ok(Map.of("code", "0000", "data", data));
        } catch (SecurityException e) {
            return forbidden(e.getMessage());
        } catch (IllegalArgumentException e) {
            return badRequest(e.getMessage());
        }
    }

    @GetMapping("/api/recommend/profile")
    ResponseEntity<Map<String, Object>> getProfile(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth) {
        AuthenticatedUser user = sessions.authenticate(auth);
        if (user == null) return unauth();
        return ResponseEntity.ok(Map.of("code", "0000", "data", recommend.getProfile(user)));
    }

    @PutMapping("/api/recommend/profile")
    ResponseEntity<Map<String, Object>> updateProfile(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @RequestBody ProfileUpdateRequest body) {
        AuthenticatedUser user = sessions.authenticate(auth);
        if (user == null) return unauth();
        try {
            var view = recommend.updatePreferences(user, body);
            return ResponseEntity.ok(Map.of("code", "0000", "data", view));
        } catch (VersionConflictException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("code", "E4009", "showMsg", e.getMessage()));
        } catch (IllegalArgumentException e) {
            return badRequest(e.getMessage());
        }
    }

    @PostMapping("/api/recommend/profile/clear")
    ResponseEntity<Map<String, Object>> clearProfile(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth) {
        AuthenticatedUser user = sessions.authenticate(auth);
        if (user == null) return unauth();
        return ResponseEntity.ok(Map.of("code", "0000", "data", recommend.clearProfile(user)));
    }

    @PostMapping("/api/recommend/rooms/{roomId}/votes")
    ResponseEntity<Map<String, Object>> castVote(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @PathVariable String roomId,
            @RequestBody Map<String, Object> body) {
        AuthenticatedUser user = sessions.authenticate(auth);
        if (user == null) return unauth();
        try {
            String roundId = body != null && body.get("roundId") instanceof String s ? s : "";
            String recordingId = body != null && body.get("recordingId") instanceof String s ? s : "";
            var view = recommend.castVote(user, roomId, roundId, recordingId);
            return ResponseEntity.ok(Map.of("code", "0000", "data", view));
        } catch (SecurityException e) {
            return forbidden(e.getMessage());
        } catch (IllegalArgumentException e) {
            return badRequest(e.getMessage());
        }
    }

    @DeleteMapping("/api/recommend/rooms/{roomId}/votes/{recordingId}")
    ResponseEntity<Map<String, Object>> withdrawVote(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @PathVariable String roomId,
            @PathVariable String recordingId,
            @RequestParam(value = "roundId", required = false) String roundId) {
        AuthenticatedUser user = sessions.authenticate(auth);
        if (user == null) return unauth();
        try {
            var view = recommend.withdrawVote(user, roomId, roundId, recordingId);
            return ResponseEntity.ok(Map.of("code", "0000", "data", view));
        } catch (SecurityException e) {
            return forbidden(e.getMessage());
        } catch (IllegalArgumentException e) {
            return badRequest(e.getMessage());
        }
    }

    @GetMapping("/api/recommend/rooms/{roomId}/votes")
    ResponseEntity<Map<String, Object>> listVotes(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @PathVariable String roomId,
            @RequestParam(value = "roundId", required = false) String roundId) {
        AuthenticatedUser user = sessions.authenticate(auth);
        if (user == null) return unauth();
        try {
            var view = recommend.listVotes(user, roomId, roundId);
            return ResponseEntity.ok(Map.of("code", "0000", "data", view));
        } catch (SecurityException e) {
            return forbidden(e.getMessage());
        } catch (IllegalArgumentException e) {
            return badRequest(e.getMessage());
        }
    }

    @PostMapping("/api/recommend/rooms/{roomId}/candidates")
    ResponseEntity<Map<String, Object>> recommendCandidates(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
            @PathVariable String roomId,
            @RequestBody(required = false) GroupRecommendRequest body) {
        AuthenticatedUser user = sessions.authenticate(auth);
        if (user == null) return unauth();
        try {
            var resp = recommend.recommendForRoom(user, roomId, body);
            return ResponseEntity.ok(Map.of("code", "0000", "data", resp));
        } catch (SecurityException e) {
            return forbidden(e.getMessage());
        } catch (IllegalArgumentException e) {
            return badRequest(e.getMessage());
        }
    }

    private static ResponseEntity<Map<String, Object>> unauth() {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("code", "E4001", "showMsg", "请先获取服务端会话"));
    }

    private static ResponseEntity<Map<String, Object>> forbidden(String msg) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("code", "E4003", "showMsg", msg));
    }

    private static ResponseEntity<Map<String, Object>> badRequest(String msg) {
        return ResponseEntity.badRequest().body(Map.of("code", "E4000", "showMsg", msg));
    }
}

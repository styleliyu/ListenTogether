package com.allcanlisten.catalog;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class SessionService {
    private static final long DEFAULT_TTL_MS = 24L * 60 * 60 * 1000;
    private static final SecureRandom RNG = new SecureRandom();

    private final JdbcClient db;

    public SessionService(JdbcClient db) {
        this.db = db;
    }

    public record IssuedSession(String token, String userId, String nickname, String legacyLocalId, long expiresAt) {}
    public record AuthenticatedUser(String userId, String sessionHash, String nickname, String legacyLocalId) {}

    private record SessionRow(String tokenHash, String userId, String legacyLocalId, String nickname, long expiresAt, Long revokedAt) {}

    @Transactional
    public IssuedSession issueSession(String nickname, String legacyLocalId) {
        String cleanNick = (nickname == null || nickname.isBlank()) ? "听众" : nickname.strip();
        if (cleanNick.length() > 256) cleanNick = cleanNick.substring(0, 256);
        String cleanLegacy = (legacyLocalId == null || legacyLocalId.isBlank()) ? null : legacyLocalId.strip();
        if (cleanLegacy != null && cleanLegacy.length() > 256) cleanLegacy = cleanLegacy.substring(0, 256);

        // Never restore or reuse an existing/logged-out account solely from an unverified legacy local ID.
        String userId = "usr_" + UUID.randomUUID();

        String token = randomToken();
        String tokenHash = sha256Hex(token);
        long now = System.currentTimeMillis();
        long expiresAt = now + DEFAULT_TTL_MS;

        db.sql("""
                INSERT INTO user_sessions (token_hash, user_id, legacy_local_id, nickname, created_at, expires_at, revoked_at)
                VALUES (?, ?, ?, ?, ?, ?, NULL)
                """).params(tokenHash, userId, cleanLegacy, cleanNick, now, expiresAt).update();
        db.sql("""
                INSERT INTO user_context_versions (user_id, profile_version, grant_version, updated_at)
                VALUES (?, 0, 0, ?)
                """).params(userId, now).update();
        return new IssuedSession(token, userId, cleanNick, cleanLegacy, expiresAt);
    }

    @Transactional(readOnly = true)
    public AuthenticatedUser authenticate(String authorizationHeader) {
        if (authorizationHeader == null || !authorizationHeader.startsWith("Bearer ")) return null;
        return authenticateToken(authorizationHeader.substring("Bearer ".length()));
    }

    @Transactional(readOnly = true)
    public AuthenticatedUser authenticateToken(String rawToken) {
        if (rawToken == null) return null;
        String token = rawToken.strip();
        if (token.isEmpty()) return null;

        String hash = sha256Hex(token);
        SessionRow row = db.sql("""
                SELECT token_hash, user_id, legacy_local_id, nickname, expires_at, revoked_at
                FROM user_sessions WHERE token_hash = ?
                """).param(hash).query(SessionRow.class).optional().orElse(null);
        if (row == null || row.revokedAt() != null || row.expiresAt() <= System.currentTimeMillis()) {
            return null;
        }
        return new AuthenticatedUser(row.userId(), row.tokenHash(), row.nickname(), row.legacyLocalId());
    }

    @Transactional(readOnly = true)
    public boolean isSessionActive(String sessionHash) {
        if (sessionHash == null || sessionHash.isBlank()) return false;
        SessionRow row = db.sql("""
                SELECT token_hash, user_id, legacy_local_id, nickname, expires_at, revoked_at
                FROM user_sessions WHERE token_hash = ?
                """).param(sessionHash).query(SessionRow.class).optional().orElse(null);
        return row != null && row.revokedAt() == null && row.expiresAt() > System.currentTimeMillis();
    }

    @Transactional
    public void logout(AuthenticatedUser user) {
        long now = System.currentTimeMillis();
        db.sql("UPDATE user_sessions SET revoked_at = ? WHERE token_hash = ? AND revoked_at IS NULL")
                .params(now, user.sessionHash()).update();
        db.sql("UPDATE playback_tickets SET revoked_at = ? WHERE user_id = ? AND revoked_at IS NULL")
                .params(now, user.userId()).update();
        db.sql("DELETE FROM user_provider_grants WHERE user_id = ?")
                .param(user.userId()).update();
        int bumped = db.sql("""
                UPDATE user_context_versions SET grant_version = grant_version + 1, updated_at = ?
                WHERE user_id = ?
                """).params(now, user.userId()).update();
        if (bumped == 0) {
            db.sql("""
                    INSERT INTO user_context_versions (user_id, profile_version, grant_version, updated_at)
                    VALUES (?, 0, 1, ?)
                    """).params(user.userId(), now).update();
        }
    }

    static String randomToken() {
        byte[] bytes = new byte[32];
        RNG.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static String sha256Hex(String input) {
        return sha256Hex(input.getBytes(StandardCharsets.UTF_8));
    }

    static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}

package com.allcanlisten.catalog;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.allcanlisten.catalog.SessionService.AuthenticatedUser;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class CatalogService {
    private static final long DEFAULT_TICKET_TTL_MS = 5L * 60 * 1000;

    private final JdbcClient db;
    private final AudioStorageService storage;
    private final ApplicationEventPublisher eventPublisher;

    public CatalogService(JdbcClient db, AudioStorageService storage) {
        this(db, storage, null);
    }

    @Autowired
    public CatalogService(JdbcClient db, AudioStorageService storage, ApplicationEventPublisher eventPublisher) {
        this.db = db;
        this.storage = storage;
        this.eventPublisher = eventPublisher;
    }

    public record PlaybackAccessChangedEvent(String recordingId, String sourceId, boolean shared, long changedAt) {}

    public record RecordingRow(
            String id, String title, String artist, String versionLabel, int durationMs,
            String isrc, String tags, boolean instrumental, String mood, long createdAt) {}

    public record SourceRow(
            String id, String recordingId, String sourceKind, String provider, String externalId,
            String ownerUserId, boolean shared, String storageKey, String mimeType, String fileSha256,
            String licenseSource, Long licenseVerifiedAt, String attribution,
            boolean regionRestricted, boolean previewOnly, boolean serviceUnavailable) {}

    public record GrantRow(String userId, String provider, String status, String entitlement, String regionCode, long expiresAt, long updatedAt) {}

    public record TicketRow(String ticket, String userId, String sessionHash, String recordingId, String sourceId, long expiresAt, Long revokedAt) {}

    public record SourceEvaluation(SourceRow source, String status, String reason) {}

    public record PlaybackDecision(
            boolean ok, String status, String reason,
            String ticket, String streamUrl, String sourceId, String sourceKind, String provider,
            long expiresAt, String attribution, String licenseSource, boolean hasSelfHostedAlternative) {}

    public record StreamResolution(int httpStatus, String reason, String storageKey, String mimeType, String sha256) {}

    @PostConstruct
    void seedDemoCatalog() {
        long now = System.currentTimeMillis();
        var rainStudio = storage.storeDemoWav("midnight-rain-studio.wav", 2, 220);
        var rainLive = storage.storeDemoWav("midnight-rain-live.wav", 2, 260);
        var harbor = storage.storeDemoWav("quiet-harbor-studio.wav", 2, 330);
        var skyline = storage.storeDemoWav("skyline-echo-platform.wav", 2, 440);
        var synth = storage.storeDemoWav("neon-terminal-synth.wav", 2, 294);
        var piano = storage.storeDemoWav("ivory-nocturne-piano.wav", 2, 349);
        var guitar = storage.storeDemoWav("lantern-ambient-guitar.wav", 2, 392);

        upsertDemoRecording("rec-midnight-rain-studio", "Midnight Rain", "Quiet Studio Ensemble", "studio", 180_000,
                "DEMO0000001", "instrumental,night,coding,ambient,lo-fi,synth", true, "calm", now);
        upsertDemoSource("src-midnight-rain-studio", "rec-midnight-rain-studio", "self_hosted", "self_hosted",
                "demo-rain-studio", rainStudio, "CC0-1.0 Demo Catalog", now, "Quiet Studio Ensemble (CC0)", false, false, false, now);

        upsertDemoRecording("rec-midnight-rain-live", "Midnight Rain", "Quiet Studio Ensemble", "live", 215_000,
                "DEMO0000002", "instrumental,night,live,ambient", true, "calm", now);
        upsertDemoSource("src-midnight-rain-live", "rec-midnight-rain-live", "self_hosted", "self_hosted",
                "demo-rain-live", rainLive, "CC0-1.0 Demo Catalog", now, "Quiet Studio Ensemble Live (CC0)", false, false, false, now);

        upsertDemoRecording("rec-quiet-harbor", "Quiet Harbor", "Night Desk Trio", "studio", 195_000,
                "DEMO0000003", "instrumental,night,coding,lo-fi,ambient,guitar", true, "focus", now);
        upsertDemoSource("src-quiet-harbor", "rec-quiet-harbor", "self_hosted", "self_hosted",
                "demo-harbor", harbor, "CC0-1.0 Demo Catalog", now, "Night Desk Trio (CC0)", false, false, false, now);

        upsertDemoRecording("rec-neon-terminal", "Neon Terminal", "Circuit Lo-Fi", "studio", 210_000,
                "DEMO0000005", "instrumental,night,coding,electronic,synth", true, "focus", now);
        upsertDemoSource("src-neon-terminal", "rec-neon-terminal", "self_hosted", "self_hosted",
                "demo-neon-terminal", synth, "CC0-1.0 Demo Catalog", now, "Circuit Lo-Fi (CC0)", false, false, false, now);

        upsertDemoRecording("rec-ivory-nocturne", "Ivory Nocturne", "Clara Keys", "studio", 205_000,
                "DEMO0000006", "instrumental,night,piano,classical", true, "calm", now);
        upsertDemoSource("src-ivory-nocturne", "rec-ivory-nocturne", "self_hosted", "self_hosted",
                "demo-ivory-nocturne", piano, "CC0-1.0 Demo Catalog", now, "Clara Keys (CC0)", false, false, false, now);

        upsertDemoRecording("rec-lantern-guitar", "Lantern Drift", "Warm Strings", "studio", 170_000,
                "DEMO0000007", "vocal,folk,acoustic,guitar,warm", false, "warm", now);
        upsertDemoSource("src-lantern-guitar", "rec-lantern-guitar", "self_hosted", "self_hosted",
                "demo-lantern-guitar", guitar, "CC0-1.0 Demo Catalog", now, "Warm Strings (CC0)", false, false, false, now);

        upsertDemoRecording("rec-skyline-echo", "Skyline Echo", "Platform Demo Artist", "studio", 200_000,
                "DEMO0000004", "vocal,pop,night,citypop", false, "upbeat", now);
        upsertDemoSource("src-skyline-echo-platform", "rec-skyline-echo", "platform", "netease",
                "ncm-demo-1001", skyline, "Authorized Platform Stream", now, "Platform Demo Artist", false, false, false, now);
    }

    private void upsertDemoRecording(
            String id, String title, String artist, String versionLabel, int durationMs,
            String isrc, String tags, boolean instrumental, String mood, long now) {
        if (db.sql("SELECT COUNT(*) FROM recordings WHERE id = ?").param(id).query(Integer.class).single() > 0) return;
        db.sql("""
                INSERT INTO recordings (id, title, artist, version_label, duration_ms, isrc, tags, instrumental, mood, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """).params(id, title, artist, versionLabel, durationMs, isrc, tags, instrumental, mood, now).update();
    }

    private void upsertDemoSource(
            String id, String recordingId, String kind, String provider, String externalId,
            AudioStorageService.StoredAudio audio, String license, long verifiedAt, String attribution,
            boolean regionRestricted, boolean previewOnly, boolean serviceUnavailable, long now) {
        if (db.sql("SELECT COUNT(*) FROM recording_sources WHERE id = ?").param(id).query(Integer.class).single() > 0) return;
        db.sql("""
                INSERT INTO recording_sources (
                    id, recording_id, source_kind, provider, external_id, owner_user_id, shared,
                    storage_key, mime_type, file_sha256, license_source, license_verified_at, attribution,
                    region_restricted, preview_only, service_unavailable, created_at
                ) VALUES (?, ?, ?, ?, ?, NULL, TRUE, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """).params(
                id, recordingId, kind, provider, externalId, audio.storageKey(), audio.mimeType(),
                audio.sha256(), license, verifiedAt, attribution, regionRestricted, previewOnly, serviceUnavailable, now).update();
    }

    @Transactional
    public Map<String, Object> uploadPersonal(
            AuthenticatedUser user, String title, String artist, String versionLabel,
            int durationMs, boolean shared, String filename, byte[] audioBytes) {
        String cleanTitle = title == null ? "" : title.strip();
        if (cleanTitle.isEmpty()) throw new IllegalArgumentException("曲目标题不能为空");
        String cleanArtist = (artist == null || artist.isBlank()) ? "个人上传" : artist.strip();
        String cleanVersion = (versionLabel == null || versionLabel.isBlank()) ? "studio" : versionLabel.strip();
        int safeDuration = durationMs > 0 ? durationMs : 2000;

        var stored = storage.storePersonalAudio(filename, audioBytes);
        long now = System.currentTimeMillis();
        String recordingId = "rec_" + UUID.randomUUID();
        String sourceId = "src_" + UUID.randomUUID();

        db.sql("""
                INSERT INTO recordings (id, title, artist, version_label, duration_ms, isrc, created_at)
                VALUES (?, ?, ?, ?, ?, '', ?)
                """).params(recordingId, cleanTitle, cleanArtist, cleanVersion, safeDuration, now).update();
        db.sql("""
                INSERT INTO recording_sources (
                    id, recording_id, source_kind, provider, external_id, owner_user_id, shared,
                    storage_key, mime_type, file_sha256, license_source, license_verified_at, attribution,
                    region_restricted, preview_only, service_unavailable, created_at
                ) VALUES (?, ?, 'personal', 'personal', '', ?, ?, ?, ?, ?, 'User Personal Upload', ?, ?, FALSE, FALSE, FALSE, ?)
                """).params(
                sourceId, recordingId, user.userId(), shared, stored.storageKey(), stored.mimeType(),
                stored.sha256(), now, cleanArtist, now).update();

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("recordingId", recordingId);
        res.put("sourceId", sourceId);
        res.put("title", cleanTitle);
        res.put("artist", cleanArtist);
        res.put("versionLabel", cleanVersion);
        res.put("durationMs", safeDuration);
        res.put("shared", shared);
        res.put("sha256", stored.sha256());
        return res;
    }

    @Transactional
    public boolean setPersonalSharing(AuthenticatedUser user, String sourceId, boolean shared) {
        record TargetSource(String id, String recordingId) {}
        TargetSource target = db.sql("""
                SELECT id, recording_id FROM recording_sources
                WHERE id = ? AND source_kind = 'personal' AND owner_user_id = ?
                """).params(sourceId, user.userId()).query(TargetSource.class).optional().orElse(null);
        if (target == null) return false;
        long now = System.currentTimeMillis();
        int updated = db.sql("""
                UPDATE recording_sources SET shared = ?
                WHERE id = ? AND source_kind = 'personal' AND owner_user_id = ?
                """).params(shared, sourceId, user.userId()).update();
        if (updated > 0) {
            bumpGrantVersion(user.userId(), now);
            if (eventPublisher != null) {
                eventPublisher.publishEvent(new PlaybackAccessChangedEvent(target.recordingId(), sourceId, shared, now));
            }
        }
        return updated > 0;
    }

    @Transactional
    public Map<String, Object> registerPlatformRecording(
            String recordingId, String title, String artist, String versionLabel, int durationMs,
            String provider, String externalId, boolean previewOnly, boolean regionRestricted, boolean serviceUnavailable) {
        long now = System.currentTimeMillis();
        var demoAudio = storage.storeDemoWav("platform-" + externalId.replaceAll("[^a-zA-Z0-9_-]", "") + ".wav", 2, 392);
        String recId = (recordingId == null || recordingId.isBlank()) ? "rec_" + UUID.randomUUID() : recordingId;
        String srcId = "src_" + UUID.randomUUID();
        if (db.sql("SELECT COUNT(*) FROM recordings WHERE id = ?").param(recId).query(Integer.class).single() == 0) {
            db.sql("""
                    INSERT INTO recordings (id, title, artist, version_label, duration_ms, isrc, created_at)
                    VALUES (?, ?, ?, ?, ?, '', ?)
                    """).params(recId, title, artist, versionLabel, durationMs, now).update();
        }
        db.sql("""
                INSERT INTO recording_sources (
                    id, recording_id, source_kind, provider, external_id, owner_user_id, shared,
                    storage_key, mime_type, file_sha256, license_source, license_verified_at, attribution,
                    region_restricted, preview_only, service_unavailable, created_at
                ) VALUES (?, ?, 'platform', ?, ?, NULL, TRUE, ?, ?, ?, 'Platform Licensed', ?, ?, ?, ?, ?, ?)
                """).params(
                srcId, recId, provider, externalId, demoAudio.storageKey(), demoAudio.mimeType(),
                demoAudio.sha256(), now, artist, regionRestricted, previewOnly, serviceUnavailable, now).update();
        return Map.of("recordingId", recId, "sourceId", srcId);
    }

    @Transactional
    public void upsertProviderGrant(
            AuthenticatedUser user, String provider, String status, String entitlement, String regionCode, long ttlMs) {
        long now = System.currentTimeMillis();
        long expiresAt = now + ttlMs;
        String cleanProvider = provider.strip().toLowerCase();
        String cleanEntitlement = (entitlement == null || entitlement.isBlank()) ? "FULL" : entitlement.strip().toUpperCase();
        String cleanRegion = (regionCode == null || regionCode.isBlank()) ? "CN" : regionCode.strip().toUpperCase();
        db.sql("DELETE FROM user_provider_grants WHERE user_id = ? AND provider = ?")
                .params(user.userId(), cleanProvider).update();
        db.sql("""
                INSERT INTO user_provider_grants (user_id, provider, status, entitlement, region_code, expires_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """).params(user.userId(), cleanProvider, status.strip().toUpperCase(), cleanEntitlement, cleanRegion, expiresAt, now).update();
        bumpGrantVersion(user.userId(), now);
    }

    private void bumpGrantVersion(String userId, long now) {
        if (userId == null || userId.isBlank()) return;
        String locked = db.sql("SELECT user_id FROM user_context_versions WHERE user_id = ? FOR UPDATE")
                .param(userId).query(String.class).optional().orElse(null);
        if (locked == null) {
            db.sql("""
                    INSERT INTO user_context_versions (user_id, profile_version, grant_version, updated_at)
                    VALUES (?, 0, 1, ?)
                    """).params(userId, now).update();
        } else {
            db.sql("UPDATE user_context_versions SET grant_version = grant_version + 1, updated_at = ? WHERE user_id = ?")
                    .params(now, userId).update();
        }
    }

    @Transactional(readOnly = true)
    public Map<String, Object> search(AuthenticatedUser user, String query, String versionFilter) {
        String q = query == null ? "" : query.strip().toLowerCase();
        String vf = versionFilter == null ? "" : versionFilter.strip().toLowerCase();
        List<RecordingRow> all = db.sql("""
                SELECT id, title, artist, version_label, duration_ms, isrc, tags, instrumental, mood, created_at
                FROM recordings ORDER BY created_at, id
                """).query(RecordingRow.class).list();

        String userId = user == null ? null : user.userId();
        Map<String, GrantRow> grants = loadGrants(userId);
        long now = System.currentTimeMillis();

        Map<String, Integer> titleCounts = new HashMap<>();
        List<RecordingRow> matched = new ArrayList<>();
        for (RecordingRow rec : all) {
            if (!vf.isEmpty() && !rec.versionLabel().toLowerCase().equals(vf)) continue;
            if (!q.isEmpty()) {
                boolean hit = rec.title().toLowerCase().contains(q)
                        || rec.artist().toLowerCase().contains(q)
                        || rec.tags().toLowerCase().contains(q)
                        || rec.mood().toLowerCase().contains(q)
                        || (!rec.isrc().isEmpty() && rec.isrc().equalsIgnoreCase(q));
                if (!hit) continue;
            }
            List<SourceRow> visibleSources = loadVisibleSources(rec.id(), userId);
            if (visibleSources.isEmpty()) continue; // Hide other users' private personal uploads completely
            matched.add(rec);
            titleCounts.merge(rec.title().toLowerCase(), 1, Integer::sum);
        }

        int myPlayableCount = 0;
        List<Map<String, Object>> items = new ArrayList<>();
        for (RecordingRow rec : matched) {
            List<SourceRow> visibleSources = loadVisibleSources(rec.id(), userId);
            SourceEvaluation best = pickBestSource(visibleSources, userId, grants, now);
            if ("FULL".equals(best.status())) myPlayableCount++;

            String matchBasis = q.isEmpty() ? "catalog_browse"
                    : (!rec.isrc().isEmpty() && rec.isrc().equalsIgnoreCase(q)) ? "isrc_exact"
                    : rec.title().equalsIgnoreCase(q) ? "title_exact"
                    : rec.title().toLowerCase().contains(q) ? "title_contains" : "artist_match";

            Map<String, Object> item = new LinkedHashMap<>();
            item.put("recordingId", rec.id());
            item.put("title", rec.title());
            item.put("artist", rec.artist());
            item.put("versionLabel", rec.versionLabel());
            item.put("durationMs", rec.durationMs());
            item.put("tags", rec.tags());
            item.put("instrumental", rec.instrumental());
            item.put("mood", rec.mood());
            item.put("ambiguousVersions", titleCounts.getOrDefault(rec.title().toLowerCase(), 0) > 1);
            item.put("matchBasis", matchBasis);
            item.put("playableStatus", best.status());
            item.put("reason", best.reason());
            item.put("sourceKind", best.source().sourceKind());
            item.put("provider", best.source().provider());
            item.put("attribution", best.source().attribution());
            item.put("licenseSource", best.source().licenseSource());
            items.add(item);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("searchableCount", items.size());
        result.put("myPlayableCount", myPlayableCount);
        result.put("items", items);
        return result;
    }

    @Transactional
    public PlaybackDecision issuePlaybackTicket(AuthenticatedUser user, String recordingId, Long customTtlMs) {
        List<SourceRow> sources = loadVisibleSources(recordingId, user.userId());
        long now = System.currentTimeMillis();
        boolean hasSelfHosted = sources.stream().anyMatch(s -> "self_hosted".equals(s.sourceKind()));
        if (sources.isEmpty()) {
            return new PlaybackDecision(false, "UNAVAILABLE", "录音不存在或无访问权限", null, null, null, null, null, 0, "", "", false);
        }

        Map<String, GrantRow> grants = loadGrants(user.userId());
        SourceEvaluation best = pickBestSource(sources, user.userId(), grants, now);
        if (!"FULL".equals(best.status())) {
            return new PlaybackDecision(false, best.status(), best.reason(), null, null, best.source().id(),
                    best.source().sourceKind(), best.source().provider(), 0,
                    best.source().attribution(), best.source().licenseSource(), hasSelfHosted);
        }

        long ttl = (customTtlMs != null && customTtlMs > 0) ? Math.min(customTtlMs, DEFAULT_TICKET_TTL_MS) : DEFAULT_TICKET_TTL_MS;
        long expiresAt = now + ttl;
        String ticket = SessionService.randomToken();
        db.sql("""
                INSERT INTO playback_tickets (ticket, user_id, session_hash, recording_id, source_id, created_at, expires_at, revoked_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, NULL)
                """).params(ticket, user.userId(), user.sessionHash(), recordingId, best.source().id(), now, expiresAt).update();

        return new PlaybackDecision(
                true, "FULL", "可完整播放",
                ticket, "/api/catalog/stream/" + ticket, best.source().id(),
                best.source().sourceKind(), best.source().provider(), expiresAt,
                best.source().attribution(), best.source().licenseSource(), hasSelfHosted);
    }

    @Transactional(readOnly = true)
    public StreamResolution resolveStreamTicket(AuthenticatedUser user, String ticket) {
        TicketRow row = db.sql("""
                SELECT ticket, user_id, session_hash, recording_id, source_id, expires_at, revoked_at
                FROM playback_tickets WHERE ticket = ?
                """).param(ticket).query(TicketRow.class).optional().orElse(null);
        if (row == null) return new StreamResolution(404, "播放票据不存在", null, null, null);
        if (!row.userId().equals(user.userId()) || !row.sessionHash().equals(user.sessionHash())) {
            return new StreamResolution(403, "不能使用他人的播放凭证", null, null, null);
        }
        long now = System.currentTimeMillis();
        if (row.revokedAt() != null || row.expiresAt() <= now) {
            return new StreamResolution(410, "播放链接已过期或已撤销", null, null, null);
        }

        SourceRow source = db.sql("""
                SELECT id, recording_id, source_kind, provider, external_id, owner_user_id, shared,
                       storage_key, mime_type, file_sha256, license_source, license_verified_at, attribution,
                       region_restricted, preview_only, service_unavailable
                FROM recording_sources WHERE id = ?
                """).param(row.sourceId()).query(SourceRow.class).optional().orElse(null);
        if (source == null) return new StreamResolution(404, "音频来源不存在", null, null, null);

        SourceEvaluation liveCheck = evaluateSource(source, user.userId(), loadGrants(user.userId()), now);
        if (!"FULL".equals(liveCheck.status())) {
            int code = "EXPIRED".equals(liveCheck.status()) ? 410 : 403;
            return new StreamResolution(code, liveCheck.reason(), null, null, null);
        }
        return new StreamResolution(200, "OK", source.storageKey(), source.mimeType(), source.fileSha256());
    }

    @Transactional(readOnly = true)
    public Map<String, Object> evaluateRoomPlayability(AuthenticatedUser caller, String roomId, List<String> recordingIds) {
        record RoomMemberIdentity(String clientId, String userId) {}
        List<RoomMemberIdentity> members = db.sql("SELECT client_id, user_id FROM room_members WHERE room_id = ?")
                .param(roomId).query(RoomMemberIdentity.class).list();
        if (members.isEmpty()) {
            throw new IllegalArgumentException("房间不存在或暂无在线成员");
        }
        boolean callerInRoom = members.stream().anyMatch(m ->
                (m.userId() != null && m.userId().equals(caller.userId()))
                        || (m.userId() == null && caller.legacyLocalId() != null && caller.legacyLocalId().equals(m.clientId()))
                        || (m.userId() == null && caller.userId().equals(m.clientId())));
        if (!callerInRoom) {
            throw new SecurityException("仅房间内成员可查看房间共同可播状态");
        }

        // Map each room member to its bound user_id (preferring room_members.user_id) without exposing member identities in output
        long now = System.currentTimeMillis();
        List<String> memberUserIds = new ArrayList<>();
        for (RoomMemberIdentity m : members) {
            String boundUser = m.userId();
            if (boundUser == null) {
                boundUser = db.sql("""
                        SELECT user_id FROM user_sessions
                        WHERE legacy_local_id = ? AND revoked_at IS NULL AND expires_at > ?
                        ORDER BY created_at DESC LIMIT 1
                        """).params(m.clientId(), now).query(String.class).optional().orElse(null);
            }
            memberUserIds.add(boundUser);
        }
        Map<String, Map<String, GrantRow>> grantsByUser = new HashMap<>();
        for (String uid : memberUserIds) {
            if (uid != null && !grantsByUser.containsKey(uid)) {
                grantsByUser.put(uid, loadGrants(uid));
            }
        }
        Map<String, GrantRow> callerGrants = grantsByUser.computeIfAbsent(caller.userId(), this::loadGrants);

        int myPlayableCount = 0;
        int roomCommonPlayableCount = 0;
        List<Map<String, Object>> items = new ArrayList<>();

        for (String recId : recordingIds) {
            List<SourceRow> allSources = loadAllSources(recId);
            boolean hasSelfHosted = allSources.stream().anyMatch(s -> "self_hosted".equals(s.sourceKind()));
            List<SourceRow> callerVisible = filterVisible(allSources, caller.userId());
            SourceEvaluation myEval = callerVisible.isEmpty()
                    ? new SourceEvaluation(null, "UNAVAILABLE", "当前不可访问该录音")
                    : pickBestSource(callerVisible, caller.userId(), callerGrants, now);

            if ("FULL".equals(myEval.status())) myPlayableCount++;

            int playableMembers = 0;
            for (String uid : memberUserIds) {
                List<SourceRow> visible = filterVisible(allSources, uid);
                if (visible.isEmpty()) continue;
                Map<String, GrantRow> g = uid == null ? Map.of() : grantsByUser.getOrDefault(uid, Map.of());
                if ("FULL".equals(pickBestSource(visible, uid, g, now).status())) {
                    playableMembers++;
                }
            }
            int blockedMembers = memberUserIds.size() - playableMembers;
            boolean commonPlayable = blockedMembers == 0 && !memberUserIds.isEmpty();
            if (commonPlayable) roomCommonPlayableCount++;

            // Privacy boundary: NEVER include other members' userIds, nicknames, VIP/grant details, or private ownership
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("recordingId", recId);
            summary.put("myStatus", myEval.status());
            summary.put("myReason", myEval.reason());
            summary.put("commonPlayable", commonPlayable);
            summary.put("playableMemberCount", playableMembers);
            summary.put("blockedMemberCount", blockedMembers);
            summary.put("hasSelfHostedAlternative", hasSelfHosted);
            items.add(summary);
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("roomId", roomId);
        out.put("memberCount", memberUserIds.size());
        out.put("searchableCount", recordingIds.size());
        out.put("myPlayableCount", myPlayableCount);
        out.put("roomCommonPlayableCount", roomCommonPlayableCount);
        out.put("items", items);
        return out;
    }

    public record RecordingPlayability(
            RecordingRow recording,
            boolean commonPlayable,
            int playableMemberCount,
            int blockedMemberCount,
            boolean hasSelfHostedSource,
            String preferredSourceKind,
            String preferredProvider) {}

    @Transactional(readOnly = true)
    public List<RecordingRow> listAllRecordings() {
        return db.sql("""
                SELECT id, title, artist, version_label, duration_ms, isrc, tags, instrumental, mood, created_at
                FROM recordings ORDER BY created_at, id
                """).query(RecordingRow.class).list();
    }

    @Transactional(readOnly = true)
    public RecordingRow findRecording(String recordingId) {
        return db.sql("""
                SELECT id, title, artist, version_label, duration_ms, isrc, tags, instrumental, mood, created_at
                FROM recordings WHERE id = ?
                """).param(recordingId).query(RecordingRow.class).optional().orElse(null);
    }

    @Transactional(readOnly = true)
    public List<RecordingPlayability> evaluateCommonPlayabilityForListeners(List<String> listenerUserIds) {
        List<RecordingRow> recordings = listAllRecordings();
        if (recordings.isEmpty()) return List.of();

        List<SourceRow> allSources = db.sql("""
                SELECT id, recording_id, source_kind, provider, external_id, owner_user_id, shared,
                       storage_key, mime_type, file_sha256, license_source, license_verified_at, attribution,
                       region_restricted, preview_only, service_unavailable
                FROM recording_sources ORDER BY created_at, id
                """).query(SourceRow.class).list();
        Map<String, List<SourceRow>> sourcesByRec = new HashMap<>();
        for (SourceRow s : allSources) {
            sourcesByRec.computeIfAbsent(s.recordingId(), k -> new ArrayList<>()).add(s);
        }

        long now = System.currentTimeMillis();
        Map<String, Map<String, GrantRow>> grantsByUser = new HashMap<>();
        for (String uid : listenerUserIds) {
            if (uid != null && !grantsByUser.containsKey(uid)) {
                grantsByUser.put(uid, loadGrants(uid));
            }
        }

        List<RecordingPlayability> results = new ArrayList<>(recordings.size());
        for (RecordingRow rec : recordings) {
            List<SourceRow> sources = sourcesByRec.getOrDefault(rec.id(), List.of());
            if (sources.isEmpty()) continue;
            boolean hasSelfHosted = sources.stream().anyMatch(s -> "self_hosted".equals(s.sourceKind()) && !s.serviceUnavailable());
            int playableMembers = 0;
            String preferredKind = sources.getFirst().sourceKind();
            String preferredProvider = sources.getFirst().provider();
            if (hasSelfHosted) {
                preferredKind = "self_hosted";
                preferredProvider = "self_hosted";
            }
            for (String uid : listenerUserIds) {
                List<SourceRow> visible = filterVisible(sources, uid);
                if (visible.isEmpty()) continue;
                Map<String, GrantRow> g = uid == null ? Map.of() : grantsByUser.getOrDefault(uid, Map.of());
                if ("FULL".equals(pickBestSource(visible, uid, g, now).status())) {
                    playableMembers++;
                }
            }
            int blocked = listenerUserIds.size() - playableMembers;
            boolean common = !listenerUserIds.isEmpty() && blocked == 0;
            results.add(new RecordingPlayability(
                    rec, common, playableMembers, blocked, hasSelfHosted, preferredKind, preferredProvider));
        }
        return results;
    }

    private List<SourceRow> loadAllSources(String recordingId) {
        return db.sql("""
                SELECT id, recording_id, source_kind, provider, external_id, owner_user_id, shared,
                       storage_key, mime_type, file_sha256, license_source, license_verified_at, attribution,
                       region_restricted, preview_only, service_unavailable
                FROM recording_sources WHERE recording_id = ? ORDER BY created_at, id
                """).param(recordingId).query(SourceRow.class).list();
    }

    private List<SourceRow> loadVisibleSources(String recordingId, String userId) {
        return filterVisible(loadAllSources(recordingId), userId);
    }

    private List<SourceRow> filterVisible(List<SourceRow> sources, String userId) {
        return sources.stream().filter(s -> {
            if (!"personal".equals(s.sourceKind())) return true;
            return s.shared() || (userId != null && userId.equals(s.ownerUserId()));
        }).toList();
    }

    private Map<String, GrantRow> loadGrants(String userId) {
        if (userId == null) return Map.of();
        List<GrantRow> rows = db.sql("""
                SELECT user_id, provider, status, entitlement, region_code, expires_at, updated_at
                FROM user_provider_grants WHERE user_id = ?
                """).param(userId).query(GrantRow.class).list();
        Map<String, GrantRow> map = new HashMap<>();
        for (GrantRow r : rows) map.put(r.provider(), r);
        return map;
    }

    private SourceEvaluation pickBestSource(List<SourceRow> sources, String userId, Map<String, GrantRow> grants, long now) {
        return sources.stream()
                .map(s -> evaluateSource(s, userId, grants, now))
                .min(Comparator.comparingInt(e -> statusPriority(e.status())))
                .orElseThrow();
    }

    private SourceEvaluation evaluateSource(SourceRow s, String userId, Map<String, GrantRow> grants, long now) {
        if (s.serviceUnavailable()) {
            return new SourceEvaluation(s, "UNAVAILABLE", "音源服务暂不可用");
        }
        if ("self_hosted".equals(s.sourceKind())) {
            return new SourceEvaluation(s, "FULL", "自建曲库可完整播放");
        }
        if ("personal".equals(s.sourceKind())) {
            boolean isOwner = userId != null && userId.equals(s.ownerUserId());
            if (isOwner || s.shared()) {
                return new SourceEvaluation(s, "FULL", isOwner ? "个人库可完整播放" : "共享音频可完整播放");
            }
            return new SourceEvaluation(s, "UNAVAILABLE", "私有音频未共享");
        }
        // Platform source
        if (s.regionRestricted()) {
            return new SourceEvaluation(s, "REGION_BLOCKED", "受地区版权限制无法播放");
        }
        GrantRow grant = grants.get(s.provider());
        if (grant == null || "REVOKED".equals(grant.status())) {
            return new SourceEvaluation(s, "AUTH_REQUIRED", "需连接 " + s.provider() + " 个人授权");
        }
        if ("EXPIRED".equals(grant.status()) || grant.expiresAt() <= now) {
            return new SourceEvaluation(s, "EXPIRED", s.provider() + " 授权已过期，请重新授权");
        }
        if (!"AUTHORIZED".equals(grant.status())) {
            return new SourceEvaluation(s, "UNKNOWN", "授权状态未知");
        }
        if (s.previewOnly() || "PREVIEW_ONLY".equals(grant.entitlement())) {
            return new SourceEvaluation(s, "PREVIEW_ONLY", "当前仅支持试听，不能作为整曲同步播放");
        }
        return new SourceEvaluation(s, "FULL", "已授权平台可完整播放");
    }

    private static int statusPriority(String status) {
        return switch (status) {
            case "FULL" -> 0;
            case "PREVIEW_ONLY" -> 1;
            case "AUTH_REQUIRED" -> 2;
            case "EXPIRED" -> 3;
            case "REGION_BLOCKED" -> 4;
            case "UNAVAILABLE" -> 5;
            default -> 6;
        };
    }
}

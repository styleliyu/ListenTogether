package com.allcanlisten.recommend;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import com.allcanlisten.catalog.CatalogService;
import com.allcanlisten.catalog.CatalogService.RecordingPlayability;
import com.allcanlisten.catalog.CatalogService.RecordingRow;
import com.allcanlisten.catalog.SessionService.AuthenticatedUser;
import com.allcanlisten.recommend.RecommendModels.CandidateView;
import com.allcanlisten.recommend.RecommendModels.FeedbackReceipt;
import com.allcanlisten.recommend.RecommendModels.FeedbackRequest;
import com.allcanlisten.recommend.RecommendModels.GroupRecommendRequest;
import com.allcanlisten.recommend.RecommendModels.GroupRecommendResponse;
import com.allcanlisten.recommend.RecommendModels.ProfileUpdateRequest;
import com.allcanlisten.recommend.RecommendModels.RoomVotesView;
import com.allcanlisten.recommend.RecommendModels.SessionPreference;
import com.allcanlisten.recommend.RecommendModels.UserProfileView;
import com.allcanlisten.recommend.RecommendModels.VoteTallyItem;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

@Service
public class RecommendationService {
    private static final Set<String> VALID_EVENTS = Set.of(
            "PLAY_COMPLETE", "PLAY_PARTIAL", "FAVORITE", "VOTE_UP",
            "MANUAL_SKIP", "AUTO_ADVANCE", "UNPLAYABLE_SKIP", "OTHER_ACTOR_SKIP");
    private static final int EXPOSURE_WINDOW = 5;
    private static final long HOT_CACHE_TTL_MS = 15_000L;
    private static final int MAX_HOT_CACHE_SIZE = 256;

    private final JdbcClient db;
    private final JsonMapper json;
    private final CatalogService catalog;
    private final OfflineModelRegistry offlineModel;
    private final TransactionTemplate writeTx;
    private final AtomicLong mutationEpoch = new AtomicLong(1L);
    private final Map<String, CachedRecommendation> hotCache = new ConcurrentHashMap<>();

    public RecommendationService(
            JdbcClient db,
            JsonMapper json,
            CatalogService catalog,
            OfflineModelRegistry offlineModel) {
        this(db, json, catalog, offlineModel, null);
    }

    @Autowired
    public RecommendationService(
            JdbcClient db,
            JsonMapper json,
            CatalogService catalog,
            OfflineModelRegistry offlineModel,
            PlatformTransactionManager txManager) {
        this.db = db;
        this.json = json;
        this.catalog = catalog;
        this.offlineModel = offlineModel;
        this.writeTx = txManager == null ? null : new TransactionTemplate(txManager);
    }

    public static final class VersionConflictException extends RuntimeException {
        public VersionConflictException(String message) {
            super(message);
        }
    }

    private record ProfileRow(
            String userId, long version, boolean personalizationEnabled, boolean onboardingCompleted,
            String explicitTagsJson, String explicitMoodsJson, String excludedTagsJson, String preferInstrumental,
            String derivedTagWeightsJson, String derivedArtistWeightsJson, String derivedItemScoresJson,
            Long clearedAt, long clearedBeforeTs, long updatedAt) {}

    private record FeedbackRow(
            String eventId, String userId, String actorUserId, String roomId, String recordingId,
            String eventType, String sourceAttribution, double listenRatio, boolean effectiveForProfile, long createdAt) {}

    private record ExposureRow(String id, long roundSeq, String recordingId, String memberScoresJson, long createdAt) {}

    private record ActiveListener(String clientId, String userId) {}

    private record ActiveMemberRef(String clientId, long memberGeneration) {}

    private record RoomMeta(String id, String state, long queueVersion) {}

    private record CachedRecommendation(long expiresAt, GroupRecommendResponse response) {}

    private record ScoredCandidate(
            RecordingPlayability playability,
            double groupScore,
            double weightedAvg,
            double leastMisery,
            int voteCount,
            boolean sessionMatched,
            boolean fairnessAssisted,
            Map<String, Double> memberScores) {}

    public void invalidateCache() {
        mutationEpoch.incrementAndGet();
        hotCache.clear();
    }

    @Transactional
    public FeedbackReceipt recordFeedback(AuthenticatedUser caller, FeedbackRequest req) {
        if (caller == null) throw new SecurityException("需要有效登录会话");
        String eventId = clean(req == null ? null : req.eventId());
        String recordingId = clean(req == null ? null : req.recordingId());
        String rawType = clean(req == null ? null : req.eventType()).toUpperCase(Locale.ROOT);
        if (eventId.isEmpty() || recordingId.isEmpty() || !VALID_EVENTS.contains(rawType)) {
            throw new IllegalArgumentException("无效的行为事件参数");
        }

        FeedbackRow existing = db.sql("""
                SELECT event_id, user_id, actor_user_id, room_id, recording_id, event_type,
                       source_attribution, listen_ratio, effective_for_profile, created_at
                FROM user_feedback_events WHERE event_id = ?
                """).param(eventId).query(FeedbackRow.class).optional().orElse(null);
        if (existing != null) {
            ProfileRow profile = ensureProfile(caller.userId(), System.currentTimeMillis());
            return new FeedbackReceipt(
                    existing.eventId(), existing.eventType(), existing.sourceAttribution(),
                    true, existing.effectiveForProfile(), profile.version(), "重复事件已去重，未重复计分");
        }

        long now = System.currentTimeMillis();
        ProfileRow profile = ensureProfile(caller.userId(), now);
        long createdAt = (req.createdAt() != null && req.createdAt() > 0)
                ? req.createdAt()
                : Math.max(now, profile.clearedBeforeTs() + 1);
        double listenRatio = req.listenRatio() == null ? 1.0 : Math.max(0.0, Math.min(1.0, req.listenRatio()));
        String actorUserId = clean(req.actorUserId());
        if (actorUserId.isEmpty()) actorUserId = caller.userId();
        String rawAttr = clean(req.sourceAttribution()).toUpperCase(Locale.ROOT);
        String roomId = clean(req.roomId());

        String finalType = rawType;
        String finalAttr;
        boolean effective;
        if ("AUTO_ADVANCE".equals(rawType) || "SYSTEM_AUTO".equals(rawAttr)) {
            finalType = "AUTO_ADVANCE";
            finalAttr = "SYSTEM_AUTO";
            effective = false;
        } else if ("UNPLAYABLE_SKIP".equals(rawType) || "UNPLAYABLE".equals(rawAttr)) {
            finalType = "UNPLAYABLE_SKIP";
            finalAttr = "UNPLAYABLE";
            effective = false;
        } else if (!actorUserId.equals(caller.userId())
                || "OTHER_ACTOR_SKIP".equals(rawType)
                || "OTHER_ACTOR".equals(rawAttr)) {
            finalType = "OTHER_ACTOR_SKIP";
            finalAttr = "OTHER_ACTOR";
            effective = false;
        } else {
            finalAttr = "SELF";
            effective = true;
        }

        db.sql("""
                INSERT INTO user_feedback_events (
                    event_id, user_id, actor_user_id, room_id, recording_id, event_type,
                    source_attribution, listen_ratio, effective_for_profile, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """).params(
                eventId, caller.userId(), actorUserId, roomId.isEmpty() ? null : roomId,
                recordingId, finalType, finalAttr, listenRatio, effective, createdAt).update();

        long version = profile.version();
        if (effective && createdAt > profile.clearedBeforeTs()) {
            rebuildProfileFromEvents(caller.userId(), version);
            version = ensureProfile(caller.userId(), now).version();
        }
        invalidateCache();
        String msg = effective ? "个人反馈已记录" : "非本人/不可播/自动事件已单独标注，不计入个人画像";
        return new FeedbackReceipt(eventId, finalType, finalAttr, false, effective, version, msg);
    }

    /**
     * Records a room-level manual skip by one actor (e.g. room host):
     * only the actor receives a SELF MANUAL_SKIP negative feedback; all other active room
     * members receive an OTHER_ACTOR_SKIP marker with effective_for_profile = false.
     */
    @Transactional
    public Map<String, Object> recordRoomSkipAttribution(
            AuthenticatedUser actor, String roomId, String recordingId, String baseEventId) {
        if (actor == null) throw new SecurityException("需要有效登录会话");
        RoomMeta room = requireActiveRoom(roomId);
        List<ActiveListener> members = loadActiveListeners(room.id(), List.of());
        requireActiveMemberClient(room.id(), actor);
        String recId = clean(recordingId);
        if (recId.isEmpty()) throw new IllegalArgumentException("缺少 recordingId");
        String prefix = clean(baseEventId).isEmpty() ? "skip_" + UUID.randomUUID() : clean(baseEventId);

        long now = System.currentTimeMillis();
        int affectedProfiles = 0;
        int isolatedMembers = 0;
        for (ActiveListener m : members) {
            if (m.userId() == null) continue;
            boolean isActor = m.userId().equals(actor.userId());
            String evId = prefix + ":" + m.userId();
            Integer exists = db.sql("SELECT COUNT(*) FROM user_feedback_events WHERE event_id = ?")
                    .param(evId).query(Integer.class).single();
            if (exists != null && exists > 0) continue;

            String evType = isActor ? "MANUAL_SKIP" : "OTHER_ACTOR_SKIP";
            String attr = isActor ? "SELF" : "OTHER_ACTOR";
            db.sql("""
                    INSERT INTO user_feedback_events (
                        event_id, user_id, actor_user_id, room_id, recording_id, event_type,
                        source_attribution, listen_ratio, effective_for_profile, created_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, 0.0, ?, ?)
                    """).params(evId, m.userId(), actor.userId(), roomId, recId, evType, attr, isActor, now).update();

            if (isActor) {
                ProfileRow profile = ensureProfile(m.userId(), now);
                if (now > profile.clearedBeforeTs()) {
                    rebuildProfileFromEvents(m.userId(), profile.version());
                }
                affectedProfiles++;
            } else {
                isolatedMembers++;
            }
        }
        invalidateCache();
        return Map.of(
                "roomId", roomId,
                "recordingId", recId,
                "affectedPersonalProfiles", affectedProfiles,
                "isolatedOtherMembers", isolatedMembers);
    }

    @Transactional
    public UserProfileView getProfile(AuthenticatedUser caller) {
        if (caller == null) throw new SecurityException("需要有效登录会话");
        return toView(ensureProfile(caller.userId(), System.currentTimeMillis()));
    }

    @Transactional
    public UserProfileView updatePreferences(AuthenticatedUser caller, ProfileUpdateRequest req) {
        if (caller == null) throw new SecurityException("需要有效登录会话");
        long now = System.currentTimeMillis();
        ProfileRow cur = ensureProfile(caller.userId(), now);
        if (req.expectedVersion() != null && req.expectedVersion() != cur.version()) {
            throw new VersionConflictException("偏好画像版本已变更，拒绝旧版本覆盖");
        }

        boolean personalization = req.personalizationEnabled() != null
                ? req.personalizationEnabled() : cur.personalizationEnabled();
        List<String> explicitTags = req.explicitTags() != null
                ? normalizeList(req.explicitTags()) : readStringList(cur.explicitTagsJson());
        List<String> explicitMoods = req.explicitMoods() != null
                ? normalizeList(req.explicitMoods()) : readStringList(cur.explicitMoodsJson());
        List<String> excludedTags = req.excludedTags() != null
                ? normalizeList(req.excludedTags()) : readStringList(cur.excludedTagsJson());
        String preferInst = req.preferInstrumental() != null && !req.preferInstrumental().isBlank()
                ? normalizeInstrumental(req.preferInstrumental()) : cur.preferInstrumental();
        boolean onboarding = cur.onboardingCompleted()
                || Boolean.TRUE.equals(req.skippedOnboarding())
                || !explicitTags.isEmpty()
                || !explicitMoods.isEmpty()
                || !"ANY".equals(preferInst);

        int updated = db.sql("""
                UPDATE user_preference_profiles
                SET version = version + 1,
                    personalization_enabled = ?,
                    onboarding_completed = ?,
                    explicit_tags_json = ?,
                    explicit_moods_json = ?,
                    excluded_tags_json = ?,
                    prefer_instrumental = ?,
                    updated_at = ?
                WHERE user_id = ? AND version = ?
                """).params(
                personalization, onboarding,
                json.writeValueAsString(explicitTags),
                json.writeValueAsString(explicitMoods),
                json.writeValueAsString(excludedTags),
                preferInst, now, caller.userId(), cur.version()).update();
        if (updated == 0) {
            throw new VersionConflictException("偏好画像并发更新冲突，请刷新后重试");
        }
        bumpProfileVersion(caller.userId(), now);
        invalidateCache();
        return toView(ensureProfile(caller.userId(), now));
    }

    @Transactional
    public UserProfileView clearProfile(AuthenticatedUser caller) {
        if (caller == null) throw new SecurityException("需要有效登录会话");
        long now = System.currentTimeMillis();
        ProfileRow cur = ensureProfile(caller.userId(), now);
        Long maxEventTs = db.sql("SELECT COALESCE(MAX(created_at), 0) FROM user_feedback_events WHERE user_id = ?")
                .param(caller.userId()).query(Long.class).single();
        long watermark = Math.max(now, maxEventTs == null ? 0L : maxEventTs);

        db.sql("""
                UPDATE user_preference_profiles
                SET version = version + 1,
                    onboarding_completed = FALSE,
                    explicit_tags_json = '[]',
                    explicit_moods_json = '[]',
                    excluded_tags_json = '[]',
                    prefer_instrumental = 'ANY',
                    derived_tag_weights_json = '{}',
                    derived_artist_weights_json = '{}',
                    derived_item_scores_json = '{}',
                    cleared_at = ?,
                    cleared_before_ts = ?,
                    updated_at = ?
                WHERE user_id = ? AND version = ?
                """).params(now, watermark, now, caller.userId(), cur.version()).update();
        bumpProfileVersion(caller.userId(), now);
        invalidateCache();
        return toView(ensureProfile(caller.userId(), now));
    }

    /**
     * Rebuilds derived tag/artist/item weights strictly from effective events newer than cleared_before_ts.
     * Protected by optimistic version guard so stale background/backfill jobs cannot overwrite cleared profiles.
     */
    @Transactional
    public boolean rebuildProfileFromEvents(String userId, Long expectedVersion) {
        long now = System.currentTimeMillis();
        ProfileRow cur = ensureProfile(userId, now);
        if (expectedVersion != null && expectedVersion != cur.version()) {
            return false;
        }
        List<FeedbackRow> events = db.sql("""
                SELECT event_id, user_id, actor_user_id, room_id, recording_id, event_type,
                       source_attribution, listen_ratio, effective_for_profile, created_at
                FROM user_feedback_events
                WHERE user_id = ? AND effective_for_profile = TRUE AND created_at > ?
                ORDER BY created_at, event_id
                """).params(userId, cur.clearedBeforeTs()).query(FeedbackRow.class).list();

        Map<String, RecordingRow> recMap = new HashMap<>();
        for (RecordingRow r : catalog.listAllRecordings()) {
            recMap.put(r.id(), r);
        }

        Map<String, Double> tagWeights = new LinkedHashMap<>();
        Map<String, Double> artistWeights = new LinkedHashMap<>();
        Map<String, Double> itemScores = new LinkedHashMap<>();

        for (FeedbackRow ev : events) {
            double delta = eventWeight(ev.eventType(), ev.listenRatio());
            if (Math.abs(delta) < 1e-9) continue;
            itemScores.merge(ev.recordingId(), delta, Double::sum);
            RecordingRow rec = recMap.get(ev.recordingId());
            if (rec != null) {
                for (String tag : splitTags(rec.tags())) {
                    tagWeights.merge(tag, delta, Double::sum);
                }
                if (!rec.mood().isBlank()) {
                    tagWeights.merge(rec.mood().toLowerCase(Locale.ROOT), delta * 0.7, Double::sum);
                }
                if (!rec.artist().isBlank()) {
                    artistWeights.merge(rec.artist().toLowerCase(Locale.ROOT), delta, Double::sum);
                }
            }
        }

        int updated = db.sql("""
                UPDATE user_preference_profiles
                SET version = version + 1,
                    derived_tag_weights_json = ?,
                    derived_artist_weights_json = ?,
                    derived_item_scores_json = ?,
                    updated_at = ?
                WHERE user_id = ? AND version = ?
                """).params(
                json.writeValueAsString(tagWeights),
                json.writeValueAsString(artistWeights),
                json.writeValueAsString(itemScores),
                now, userId, cur.version()).update();
        if (updated > 0) {
            bumpProfileVersion(userId, now);
            invalidateCache();
            return true;
        }
        return false;
    }

    private void bumpProfileVersion(String userId, long now) {
        if (userId == null || userId.isBlank()) return;
        String locked = db.sql("SELECT user_id FROM user_context_versions WHERE user_id = ? FOR UPDATE")
                .param(userId).query(String.class).optional().orElse(null);
        if (locked == null) {
            db.sql("""
                    INSERT INTO user_context_versions (user_id, profile_version, grant_version, updated_at)
                    VALUES (?, 1, 0, ?)
                    """).params(userId, now).update();
        } else {
            db.sql("UPDATE user_context_versions SET profile_version = profile_version + 1, updated_at = ? WHERE user_id = ?")
                    .params(now, userId).update();
        }
    }

    public RoomVotesView castVote(AuthenticatedUser caller, String roomId, String roundId, String recordingId) {
        if (caller == null) throw new SecurityException("需要有效登录会话");
        RoomMeta preRoom = requireActiveRoom(roomId);
        ActiveMemberRef initialMember = requireActiveMember(preRoom.id(), caller);
        String recId = clean(recordingId);
        if (recId.isEmpty() || catalog.findRecording(recId) == null) {
            throw new IllegalArgumentException("候选录音不存在");
        }
        return runInWriteTx(() -> {
            RoomMeta lockedRoom = lockActiveRoom(preRoom.id());
            ActiveMemberRef lockedMember = requireActiveMember(lockedRoom.id(), caller);
            if (lockedMember.memberGeneration() != initialMember.memberGeneration()) {
                throw new SecurityException("成员已离开或会话代次已变更，投票已作废");
            }
            String rId = normalizeRoundId(roundId, lockedRoom.queueVersion());
            long now = System.currentTimeMillis();

            Integer exists = db.sql("""
                    SELECT COUNT(*) FROM room_votes
                    WHERE room_id = ? AND round_id = ? AND user_id = ? AND recording_id = ?
                    """).params(lockedRoom.id(), rId, caller.userId(), recId).query(Integer.class).single();
            if (exists == null || exists == 0) {
                db.sql("""
                        INSERT INTO room_votes (room_id, round_id, user_id, client_id, recording_id, created_at)
                        VALUES (?, ?, ?, ?, ?, ?)
                        """).params(lockedRoom.id(), rId, caller.userId(), lockedMember.clientId(), recId, now).update();
                invalidateCache();
            }
            return buildRoomVotesView(lockedRoom.id(), rId, caller.userId());
        });
    }

    @Transactional
    public RoomVotesView withdrawVote(AuthenticatedUser caller, String roomId, String roundId, String recordingId) {
        if (caller == null) throw new SecurityException("需要有效登录会话");
        RoomMeta room = lockActiveRoom(roomId);
        requireActiveMember(room.id(), caller);
        String rId = normalizeRoundId(roundId, room.queueVersion());
        int deleted = db.sql("""
                DELETE FROM room_votes
                WHERE room_id = ? AND round_id = ? AND user_id = ? AND recording_id = ?
                """).params(room.id(), rId, caller.userId(), clean(recordingId)).update();
        if (deleted > 0) invalidateCache();
        return buildRoomVotesView(room.id(), rId, caller.userId());
    }

    @Transactional(readOnly = true)
    public RoomVotesView listVotes(AuthenticatedUser caller, String roomId, String roundId) {
        if (caller == null) throw new SecurityException("需要有效登录会话");
        RoomMeta room = requireActiveRoom(roomId);
        requireActiveMemberClient(room.id(), caller);
        String rId = normalizeRoundId(roundId, room.queueVersion());
        return buildRoomVotesView(room.id(), rId, caller.userId());
    }

    @Transactional
    public GroupRecommendResponse recommendForRoom(AuthenticatedUser caller, String roomId, GroupRecommendRequest req) {
        if (caller == null) throw new SecurityException("需要有效登录会话");
        RoomMeta room = requireActiveRoom(roomId);
        requireActiveMemberClient(room.id(), caller);

        GroupRecommendRequest safeReq = req == null
                ? new GroupRecommendRequest(null, null, List.of(), List.of(), 10, false)
                : req;
        String roundId = normalizeRoundId(safeReq.roundId(), room.queueVersion());
        int topK = (safeReq.topK() == null || safeReq.topK() <= 0) ? 10 : Math.min(safeReq.topK(), 50);
        boolean commitExposure = Boolean.TRUE.equals(safeReq.commitExposure());

        List<ActiveListener> listeners = loadActiveListeners(room.id(), safeReq.pausedClientIds());
        return computeGroupRecommendation(room, roundId, listeners, safeReq, topK, commitExposure);
    }

    private GroupRecommendResponse computeGroupRecommendation(
            RoomMeta room, String roundId, List<ActiveListener> listeners,
            GroupRecommendRequest safeReq, int topK, boolean commitExposure) {
        Map<String, Integer> activeVotes = loadActiveVoteCounts(room.id(), roundId, listeners);
        String cacheKey = buildCacheKey(room, roundId, listeners, activeVotes, safeReq, topK);
        long now = System.currentTimeMillis();
        if (!commitExposure) {
            CachedRecommendation cached = hotCache.get(cacheKey);
            if (cached != null && cached.expiresAt() > now) {
                GroupRecommendResponse base = cached.response();
                return new GroupRecommendResponse(
                        base.roomId(), base.roundId(), base.activeListenerCount(), base.modelVersion(),
                        true, base.emptyReason(), base.notice(), base.suggestSelfHostedCatalog(),
                        base.excludedByPlayabilityCount(), base.candidates());
            }
        }

        if (listeners.isEmpty()) {
            return new GroupRecommendResponse(
                    room.id(), roundId, 0, offlineModel.current().artifactVersion(), false,
                    "NO_ACTIVE_LISTENERS", "当前房间没有活跃跟听成员，已暂停推荐。", true, 0, List.of());
        }

        List<String> listenerUserIds = listeners.stream().map(ActiveListener::userId).toList();
        List<RecordingPlayability> evaluated = catalog.evaluateCommonPlayabilityForListeners(listenerUserIds);

        Set<String> excludedIds = new HashSet<>();
        if (safeReq.excludeRecordingIds() != null) {
            for (String id : safeReq.excludeRecordingIds()) {
                if (id != null && !id.isBlank()) excludedIds.add(id.strip());
            }
        }
        SessionPreference session = safeReq.sessionRequest();
        Set<String> sessionExcludeTags = new HashSet<>(normalizeList(session == null ? null : session.excludeTags()));
        Set<String> sessionTags = new HashSet<>(normalizeList(session == null ? null : session.tags()));
        Set<String> sessionMoods = new HashSet<>(normalizeList(session == null ? null : session.moods()));
        Boolean sessionInstrumental = session == null ? null : session.instrumental();
        boolean hasSessionRequest = !sessionTags.isEmpty() || !sessionMoods.isEmpty() || sessionInstrumental != null;

        List<RecordingPlayability> eligible = new ArrayList<>();
        int excludedByPlayability = 0;
        boolean hasSelfHostedCatalog = false;
        for (RecordingPlayability rp : evaluated) {
            if (rp.hasSelfHostedSource()) hasSelfHostedCatalog = true;
            RecordingRow rec = rp.recording();
            if (excludedIds.contains(rec.id())) continue;
            if (matchesAnyExcluded(rec, sessionExcludeTags)) continue;
            if (!rp.commonPlayable()) {
                excludedByPlayability++;
                continue;
            }
            eligible.add(rp);
        }

        if (eligible.isEmpty()) {
            String reason = excludedByPlayability > 0 ? "NO_COMMON_PLAYABLE" : "NO_MATCHING_CANDIDATES";
            String notice = excludedByPlayability > 0
                    ? "当前跟听成员没有共同可播的候选录音，建议改用自建曲库或先由成员调整授权与跟听状态。"
                    : "当前筛选条件下没有匹配录音，建议放宽排除条件或从自建曲库挑选。";
            GroupRecommendResponse emptyResp = new GroupRecommendResponse(
                    room.id(), roundId, listeners.size(), offlineModel.current().artifactVersion(),
                    false, reason, notice, hasSelfHostedCatalog, excludedByPlayability, List.of());
            putCache(cacheKey, now, emptyResp);
            return emptyResp;
        }

        // Load active profiles (read-only; only for members who enabled personalization)
        Map<String, ProfileRow> profilesByUser = new HashMap<>();
        int personalizedMembers = 0;
        for (ActiveListener l : listeners) {
            if (l.userId() != null) {
                ProfileRow p = findProfile(l.userId());
                if (p != null) {
                    profilesByUser.put(l.userId(), p);
                    if (p.personalizationEnabled()) personalizedMembers++;
                }
            }
        }

        // Load recent room exposure history for multi-round fairness (Cumulative Least-Misery tracking)
        List<ExposureRow> recentExposures = db.sql("""
                SELECT id, round_seq, recording_id, member_scores_json, created_at
                FROM room_recommendation_exposure
                WHERE room_id = ?
                ORDER BY round_seq DESC LIMIT ?
                """).params(room.id(), EXPOSURE_WINDOW).query(ExposureRow.class).list();

        Map<String, Double> histSumByMember = new HashMap<>();
        Map<String, Integer> histCntByMember = new HashMap<>();
        for (ActiveListener l : listeners) {
            String key = listenerKey(l);
            double sum = 0.0;
            int cnt = 0;
            for (ExposureRow exp : recentExposures) {
                Map<String, Double> m = readDoubleMap(exp.memberScoresJson());
                if (m.containsKey(key)) {
                    sum += m.get(key);
                    cnt++;
                }
            }
            histSumByMember.put(key, sum);
            histCntByMember.put(key, cnt);
        }

        Map<String, Double> memberWeights = computeFairnessWeights(listeners, histSumByMember, histCntByMember);
        String leastSatisfiedKey = findLeastSatisfiedListenerKey(listeners, histSumByMember, histCntByMember);

        Map<String, Integer> recentRepeatIndex = new HashMap<>();
        for (int i = 0; i < recentExposures.size(); i++) {
            recentRepeatIndex.putIfAbsent(recentExposures.get(i).recordingId(), i);
        }

        // Active votes were loaded above strictly scoped to current active listeners and baked into cacheKey

        List<ScoredCandidate> scored = new ArrayList<>(eligible.size());
        for (RecordingPlayability rp : eligible) {
            RecordingRow rec = rp.recording();
            double sessionScore = hasSessionRequest
                    ? scoreSessionMatch(rec, sessionTags, sessionMoods, sessionInstrumental)
                    : 0.5;
            double popPrior = offlineModel.popularityPrior(rec.id());

            Map<String, Double> memberScores = new LinkedHashMap<>();
            double weightedAvg = 0.0;
            double postRoundLeastMisery = 1.0;

            for (ActiveListener listener : listeners) {
                String mKey = listenerKey(listener);
                ProfileRow prof = listener.userId() == null ? null : profilesByUser.get(listener.userId());
                double personalScore = scoreForMember(rec, prof, popPrior);
                double combined = hasSessionRequest
                        ? clamp01(0.55 * sessionScore + 0.35 * personalScore + 0.10 * popPrior)
                        : personalScore;
                memberScores.put(mKey, combined);
                weightedAvg += memberWeights.getOrDefault(mKey, 1.0 / listeners.size()) * combined;

                double postAvg = (histSumByMember.getOrDefault(mKey, 0.0) + combined)
                        / (histCntByMember.getOrDefault(mKey, 0) + 1.0);
                if (postAvg < postRoundLeastMisery) postRoundLeastMisery = postAvg;
            }

            int votes = activeVotes.getOrDefault(rec.id(), 0);
            double voteBoost = Math.min(0.35, 0.35 * votes / Math.max(1.0, listeners.size()));
            double repeatPenalty = 0.0;
            Integer repIdx = recentRepeatIndex.get(rec.id());
            if (repIdx != null) {
                repeatPenalty = repIdx == 0 ? 0.25 : (repIdx < 3 ? 0.12 : 0.05);
            }

            double groupScore = 0.45 * weightedAvg + 0.55 * postRoundLeastMisery + voteBoost - repeatPenalty;
            boolean fairnessAssisted = leastSatisfiedKey != null
                    && memberScores.getOrDefault(leastSatisfiedKey, 0.0) >= 0.65;
            scored.add(new ScoredCandidate(
                    rp, groupScore, weightedAvg, postRoundLeastMisery, votes,
                    hasSessionRequest && sessionScore >= 0.65, fairnessAssisted, memberScores));
        }

        // Submodular group coverage + artist diversity reranking for Top-K
        List<ScoredCandidate> reranked = rerankWithGroupCoverage(scored, listeners, topK);

        List<CandidateView> candidateViews = new ArrayList<>(reranked.size());
        for (ScoredCandidate sc : reranked) {
            RecordingRow rec = sc.playability().recording();
            List<String> roomReasons = buildRoomOnlyReasons(
                    sc, listeners.size(), personalizedMembers, hasSessionRequest);
            candidateViews.add(new CandidateView(
                    rec.id(), rec.title(), rec.artist(), rec.versionLabel(), rec.durationMs(),
                    rec.tags(), rec.mood(), rec.instrumental(),
                    sc.playability().preferredSourceKind(), sc.playability().preferredProvider(),
                    true, sc.playability().playableMemberCount(),
                    sc.voteCount(), round4(sc.groupScore()), roomReasons));
        }

        if (commitExposure && !reranked.isEmpty()) {
            ScoredCandidate winner = reranked.getFirst();
            long nextRoundSeq = recentExposures.isEmpty() ? 1L : recentExposures.getFirst().roundSeq() + 1L;
            db.sql("""
                    INSERT INTO room_recommendation_exposure (id, room_id, round_seq, recording_id, member_scores_json, created_at)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """).params(
                    "exp_" + UUID.randomUUID(), room.id(), nextRoundSeq,
                    winner.playability().recording().id(),
                    json.writeValueAsString(winner.memberScores()), now).update();
            invalidateCache();
        }

        GroupRecommendResponse resp = new GroupRecommendResponse(
                room.id(), roundId, listeners.size(), offlineModel.current().artifactVersion(),
                false, null, null, hasSelfHostedCatalog, excludedByPlayability, candidateViews);
        if (!commitExposure) {
            putCache(cacheKey, now, resp);
        }
        return resp;
    }

    /**
     * Anonymized coverage diagnostics for offline evaluation / acceptance reports only
     * (never exposed in room-facing HTTP responses).
     */
    @Transactional(readOnly = true)
    public Map<String, Object> inspectAnonymousExposureCoverage(String roomId) {
        List<ExposureRow> rows = db.sql("""
                SELECT id, round_seq, recording_id, member_scores_json, created_at
                FROM room_recommendation_exposure
                WHERE room_id = ?
                ORDER BY round_seq ASC
                """).param(roomId).query(ExposureRow.class).list();
        Map<String, String> anonMap = new LinkedHashMap<>();
        Map<String, List<Double>> scoresByAnon = new LinkedHashMap<>();
        List<Map<String, Object>> rounds = new ArrayList<>();
        for (ExposureRow r : rows) {
            Map<String, Double> raw = readDoubleMap(r.memberScoresJson());
            Map<String, Double> anonScores = new LinkedHashMap<>();
            for (var e : raw.entrySet()) {
                String alias = anonMap.computeIfAbsent(e.getKey(), k -> "member_" + (anonMap.size() + 1));
                double val = round4(e.getValue());
                anonScores.put(alias, val);
                scoresByAnon.computeIfAbsent(alias, k -> new ArrayList<>()).add(val);
            }
            rounds.add(Map.of(
                    "roundSeq", r.roundSeq(),
                    "recordingId", r.recordingId(),
                    "anonymousScores", anonScores));
        }
        Map<String, Double> avgByAnon = new LinkedHashMap<>();
        double minMemberAvg = 1.0;
        for (var e : scoresByAnon.entrySet()) {
            double avg = e.getValue().stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
            avgByAnon.put(e.getKey(), round4(avg));
            if (avg < minMemberAvg) minMemberAvg = avg;
        }
        return Map.of(
                "roundCount", rows.size(),
                "anonymousAvgSatisfaction", avgByAnon,
                "minAnonymousMemberSatisfaction", rows.isEmpty() ? 0.0 : round4(minMemberAvg),
                "rounds", rounds);
    }

    public record RoomContextSignature(String profileSignature, String grantSignature, int activeListenerCount) {}

    @Transactional(readOnly = true)
    public RoomContextSignature computeRoomContextSignature(String roomId) {
        return computeSignatureFromDb(roomId, false);
    }

    /**
     * Runs inside an active room-locked write transaction: locks every active listener's
     * user_context_versions row in deterministic user_id ASC order before computing the live
     * profile & grant signatures, eliminating TOCTOU windows before DJ tail-append commit.
     */
    public RoomContextSignature lockAndComputeLiveRoomContextSignature(String roomId) {
        return computeSignatureFromDb(roomId, true);
    }

    private RoomContextSignature computeSignatureFromDb(String roomId, boolean lockVersions) {
        List<ActiveListener> listeners = loadActiveListeners(roomId, List.of());
        long now = System.currentTimeMillis();
        if (lockVersions) {
            List<String> sortedUserIds = listeners.stream()
                    .map(ActiveListener::userId)
                    .filter(u -> u != null && !u.isBlank())
                    .distinct()
                    .sorted()
                    .toList();
            for (String uid : sortedUserIds) {
                db.sql("SELECT user_id FROM user_context_versions WHERE user_id = ? FOR UPDATE")
                        .param(uid).query(String.class).optional();
            }
        }
        record ContextVerRow(long profileVersion, long grantVersion) {}
        StringBuilder profSb = new StringBuilder();
        StringBuilder grantSb = new StringBuilder();

        for (ActiveListener l : listeners) {
            String uid = l.userId();
            profSb.append(l.clientId()).append(':');
            grantSb.append(l.clientId()).append(':');
            if (uid == null) {
                profSb.append("guest;");
                grantSb.append("guest;");
                continue;
            }
            ContextVerRow cv = db.sql("SELECT profile_version, grant_version FROM user_context_versions WHERE user_id = ?")
                    .param(uid).query(ContextVerRow.class).optional().orElse(new ContextVerRow(0L, 0L));
            ProfileRow p = db.sql("""
                    SELECT user_id, version, personalization_enabled, onboarding_completed,
                           explicit_tags_json, explicit_moods_json, excluded_tags_json, prefer_instrumental,
                           derived_tag_weights_json, derived_artist_weights_json, derived_item_scores_json,
                           cleared_at, cleared_before_ts, updated_at
                    FROM user_preference_profiles WHERE user_id = ?
                    """).param(uid).query(ProfileRow.class).optional().orElse(null);
            if (p == null) {
                profSb.append(uid).append("@v0#cv").append(cv.profileVersion()).append(';');
            } else {
                profSb.append(uid).append("@v").append(p.version())
                        .append("#cv").append(cv.profileVersion())
                        .append(':').append(p.personalizationEnabled())
                        .append(':').append(p.clearedBeforeTs()).append(';');
            }

            grantSb.append("gv").append(cv.grantVersion()).append('|');
            record GrantSigRow(String provider, String status, String entitlement, long expiresAt, long updatedAt) {}
            List<GrantSigRow> grants = db.sql("""
                    SELECT provider, status, entitlement, expires_at, updated_at
                    FROM user_provider_grants WHERE user_id = ? ORDER BY provider
                    """).param(uid).query(GrantSigRow.class).list();
            for (GrantSigRow g : grants) {
                boolean live = "AUTHORIZED".equals(g.status()) && g.expiresAt() > now;
                grantSb.append(g.provider()).append('=')
                        .append(live ? "LIVE" : "INACTIVE").append(':')
                        .append(g.entitlement()).append(':')
                        .append(g.updatedAt()).append(',');
            }
            grantSb.append(';');
        }
        return new RoomContextSignature(
                sha256(profSb.toString()),
                sha256(grantSb.toString()),
                listeners.size());
    }

    /**
     * Server-side DJ recommendation authorized once by room owner's explicit DJ toggle.
     * Does not commit exposure until the DJ tail-append transaction actually succeeds.
     */
    @Transactional(readOnly = true)
    public GroupRecommendResponse recommendForDj(String roomId, String roundId, List<String> excludeRecordingIds) {
        RoomMeta room = requireActiveRoom(roomId);
        List<ActiveListener> listeners = loadActiveListeners(room.id(), List.of());
        String rId = normalizeRoundId(roundId, room.queueVersion());
        if (listeners.isEmpty()) {
            return new GroupRecommendResponse(
                    room.id(), rId, 0, offlineModel.current().artifactVersion(), false,
                    "NO_ACTIVE_LISTENERS", "当前房间没有活跃跟听成员，已暂停 AI DJ 补歌。", true, 0, List.of());
        }
        GroupRecommendRequest req = new GroupRecommendRequest(rId, null, List.of(), excludeRecordingIds, 5, false);
        return computeGroupRecommendation(room, rId, listeners, req, 5, false);
    }

    @Transactional(readOnly = true)
    public boolean isRecordingCommonlyPlayable(String roomId, String recordingId) {
        return checkLiveCommonPlayability(roomId, recordingId);
    }

    public boolean checkLiveCommonPlayability(String roomId, String recordingId) {
        List<ActiveListener> listeners = loadActiveListeners(roomId, List.of());
        if (listeners.isEmpty()) return false;
        List<String> uids = listeners.stream().map(ActiveListener::userId).toList();
        return catalog.evaluateCommonPlayabilityForListeners(uids).stream()
                .filter(rp -> rp.recording().id().equals(recordingId))
                .findFirst()
                .map(RecordingPlayability::commonPlayable)
                .orElse(false);
    }

    @Transactional
    public void recordCommittedDjExposure(String roomId, String recordingId) {
        List<ActiveListener> listeners = loadActiveListeners(roomId, List.of());
        RecordingRow rec = catalog.findRecording(recordingId);
        if (listeners.isEmpty() || rec == null) return;
        long now = System.currentTimeMillis();
        double popPrior = offlineModel.popularityPrior(rec.id());
        Map<String, Double> memberScores = new LinkedHashMap<>();
        for (ActiveListener l : listeners) {
            ProfileRow p = l.userId() == null ? null : findProfile(l.userId());
            memberScores.put(listenerKey(l), scoreForMember(rec, p, popPrior));
        }
        Long maxSeq = db.sql("SELECT COALESCE(MAX(round_seq), 0) FROM room_recommendation_exposure WHERE room_id = ?")
                .param(roomId).query(Long.class).single();
        long nextSeq = (maxSeq == null ? 0L : maxSeq) + 1L;
        db.sql("""
                INSERT INTO room_recommendation_exposure (id, room_id, round_seq, recording_id, member_scores_json, created_at)
                VALUES (?, ?, ?, ?, ?, ?)
                """).params("exp_" + UUID.randomUUID(), roomId, nextSeq, recordingId, json.writeValueAsString(memberScores), now).update();
        invalidateCache();
    }

    private double scoreForMember(RecordingRow rec, ProfileRow prof, double popPrior) {
        if (prof == null || !prof.personalizationEnabled()) {
            // Non-personal fallback: catalog popularity + mild deterministic diversity prior
            double diversityPrior = (Math.abs(rec.id().hashCode()) % 17) / 100.0;
            return clamp01(0.75 * popPrior + 0.25 * (0.4 + diversityPrior));
        }

        List<String> expTags = readStringList(prof.explicitTagsJson());
        List<String> expMoods = readStringList(prof.explicitMoodsJson());
        List<String> exclTags = readStringList(prof.excludedTagsJson());
        Map<String, Double> derivedTags = readDoubleMap(prof.derivedTagWeightsJson());
        Map<String, Double> derivedArtists = readDoubleMap(prof.derivedArtistWeightsJson());
        Map<String, Double> derivedItems = readDoubleMap(prof.derivedItemScoresJson());

        boolean hasPersonalSignals = !expTags.isEmpty() || !expMoods.isEmpty() || !exclTags.isEmpty()
                || !"ANY".equals(prof.preferInstrumental())
                || !derivedTags.isEmpty() || !derivedItems.isEmpty();
        if (!hasPersonalSignals) {
            // Cold-start user who skipped onboarding and has no history
            double diversityPrior = (Math.abs(rec.id().hashCode()) % 17) / 100.0;
            return clamp01(0.72 * popPrior + 0.28 * (0.4 + diversityPrior));
        }

        // Personal exclusion penalty
        if (matchesAnyExcluded(rec, new HashSet<>(exclTags))) {
            return 0.05;
        }

        Set<String> recTags = splitTags(rec.tags());
        String recMood = rec.mood().toLowerCase(Locale.ROOT);
        String recArtist = rec.artist().toLowerCase(Locale.ROOT);

        // 1. Explicit preference alignment
        double explicitScore = 0.5;
        int explicitFactors = 0;
        double explicitSum = 0.0;
        if (!expTags.isEmpty()) {
            long hits = expTags.stream().filter(t -> recTags.contains(t) || recMood.equals(t) || recArtist.contains(t)).count();
            explicitSum += Math.min(1.0, (double) hits / Math.min(2, expTags.size()));
            explicitFactors++;
        }
        if (!expMoods.isEmpty()) {
            explicitSum += expMoods.contains(recMood) ? 1.0 : 0.15;
            explicitFactors++;
        }
        if (!"ANY".equals(prof.preferInstrumental())) {
            boolean wantInst = "INSTRUMENTAL".equals(prof.preferInstrumental());
            explicitSum += (rec.instrumental() == wantInst) ? 1.0 : 0.15;
            explicitFactors++;
        }
        if (explicitFactors > 0) {
            explicitScore = explicitSum / explicitFactors;
        }

        // 2. Derived feedback affinity (from effective post-clear personal events only)
        double derivedSignal = 0.0;
        if (derivedItems.containsKey(rec.id())) {
            derivedSignal += derivedItems.get(rec.id()) * 0.45;
        }
        if (!derivedTags.isEmpty()) {
            double tagSum = 0.0;
            for (String t : recTags) tagSum += derivedTags.getOrDefault(t, 0.0);
            if (!recMood.isEmpty()) tagSum += derivedTags.getOrDefault(recMood, 0.0) * 0.6;
            derivedSignal += Math.tanh(tagSum / 2.0) * 0.40;
        }
        if (!derivedArtists.isEmpty()) {
            derivedSignal += Math.tanh(derivedArtists.getOrDefault(recArtist, 0.0) / 1.5) * 0.25;
        }
        double derivedScore = clamp01(0.5 + 0.45 * Math.tanh(derivedSignal));

        // 3. Offline ItemCF & Vector similarity to user's post-clear positive items
        double itemCfScore = offlineModel.itemCfAffinity(rec.id(), derivedItems);
        double vecScore = offlineModel.vectorAffinity(rec.id(), derivedItems);
        double offlineScore = 0.55 * itemCfScore + 0.45 * vecScore;

        if (explicitFactors > 0 && !derivedItems.isEmpty()) {
            return clamp01(0.38 * explicitScore + 0.34 * derivedScore + 0.18 * offlineScore + 0.10 * popPrior);
        }
        if (explicitFactors > 0) {
            return clamp01(0.75 * explicitScore + 0.15 * offlineScore + 0.10 * popPrior);
        }
        return clamp01(0.50 * derivedScore + 0.35 * offlineScore + 0.15 * popPrior);
    }

    private double scoreSessionMatch(
            RecordingRow rec, Set<String> sessionTags, Set<String> sessionMoods, Boolean sessionInstrumental) {
        Set<String> recTags = splitTags(rec.tags());
        String recMood = rec.mood().toLowerCase(Locale.ROOT);
        String recArtist = rec.artist().toLowerCase(Locale.ROOT);
        String recTitle = rec.title().toLowerCase(Locale.ROOT);

        double sum = 0.0;
        int count = 0;
        if (!sessionTags.isEmpty()) {
            long hits = sessionTags.stream()
                    .filter(t -> recTags.contains(t) || recMood.equals(t) || recArtist.contains(t) || recTitle.contains(t))
                    .count();
            sum += (double) hits / sessionTags.size();
            count++;
        }
        if (!sessionMoods.isEmpty()) {
            sum += sessionMoods.contains(recMood) ? 1.0 : 0.0;
            count++;
        }
        if (sessionInstrumental != null) {
            sum += (rec.instrumental() == sessionInstrumental) ? 1.0 : 0.0;
            count++;
        }
        return count == 0 ? 0.5 : clamp01(sum / count);
    }

    private Map<String, Double> computeFairnessWeights(
            List<ActiveListener> listeners, Map<String, Double> histSum, Map<String, Integer> histCnt) {
        Map<String, Double> rawWeights = new LinkedHashMap<>();
        double total = 0.0;
        for (ActiveListener l : listeners) {
            String key = listenerKey(l);
            int cnt = histCnt.getOrDefault(key, 0);
            double recentAvg = cnt == 0 ? 0.5 : (histSum.getOrDefault(key, 0.0) / cnt);
            double w = 1.0 + 2.0 * Math.max(0.0, 1.0 - recentAvg);
            rawWeights.put(key, w);
            total += w;
        }
        Map<String, Double> norm = new LinkedHashMap<>();
        for (var e : rawWeights.entrySet()) {
            norm.put(e.getKey(), total > 0 ? e.getValue() / total : 1.0 / listeners.size());
        }
        return norm;
    }

    private String findLeastSatisfiedListenerKey(
            List<ActiveListener> listeners, Map<String, Double> histSum, Map<String, Integer> histCnt) {
        if (listeners.size() < 2) return null;
        String worstKey = null;
        double worstAvg = Double.MAX_VALUE;
        for (ActiveListener l : listeners) {
            String key = listenerKey(l);
            int cnt = histCnt.getOrDefault(key, 0);
            if (cnt > 0) {
                double avg = histSum.getOrDefault(key, 0.0) / cnt;
                if (avg < worstAvg) {
                    worstAvg = avg;
                    worstKey = key;
                }
            }
        }
        return worstKey;
    }

    private List<ScoredCandidate> rerankWithGroupCoverage(
            List<ScoredCandidate> scored, List<ActiveListener> listeners, int topK) {
        List<ScoredCandidate> pool = new ArrayList<>(scored);
        List<ScoredCandidate> picked = new ArrayList<>(Math.min(topK, pool.size()));
        Map<String, Integer> artistCounts = new HashMap<>();
        Map<String, Double> listCoverageByMember = new HashMap<>();
        Map<String, Double> minByMember = new HashMap<>();
        Map<String, Double> maxByMember = new HashMap<>();
        for (ActiveListener l : listeners) {
            String key = listenerKey(l);
            listCoverageByMember.put(key, 0.0);
            double minV = Double.POSITIVE_INFINITY, maxV = Double.NEGATIVE_INFINITY;
            for (ScoredCandidate c : pool) {
                double s = c.memberScores().getOrDefault(key, 0.5);
                if (s < minV) minV = s;
                if (s > maxV) maxV = s;
            }
            minByMember.put(key, minV);
            maxByMember.put(key, maxV);
        }

        while (!pool.isEmpty() && picked.size() < topK) {
            int bestIdx = 0;
            double bestVal = Double.NEGATIVE_INFINITY;
            boolean isFirstSlot = picked.isEmpty();
            for (int i = 0; i < pool.size(); i++) {
                ScoredCandidate c = pool.get(i);
                String artist = c.playability().recording().artist().toLowerCase(Locale.ROOT);
                double artistPenalty = artistCounts.getOrDefault(artist, 0) * 0.06;
                double val;
                if (isFirstSlot || listeners.size() <= 1) {
                    val = c.groupScore() - artistPenalty;
                } else {
                    double maxMarginalGain = 0.0;
                    for (ActiveListener l : listeners) {
                        String key = listenerKey(l);
                        double s = c.memberScores().getOrDefault(key, 0.5);
                        double span = maxByMember.get(key) - minByMember.get(key);
                        double normS = span > 0.05 ? (s - minByMember.get(key)) / span : s;
                        double cov = listCoverageByMember.getOrDefault(key, 0.0);
                        double gain = normS / (1.0 + 2.5 * cov);
                        if (gain > maxMarginalGain) maxMarginalGain = gain;
                    }
                    double voteCarry = c.voteCount() > 0 ? 0.15 : 0.0;
                    val = 0.40 * c.groupScore() + 0.60 * maxMarginalGain + voteCarry - artistPenalty;
                }
                if (val > bestVal || (Math.abs(val - bestVal) < 1e-9
                        && c.playability().recording().id().compareTo(pool.get(bestIdx).playability().recording().id()) < 0)) {
                    bestVal = val;
                    bestIdx = i;
                }
            }
            ScoredCandidate chosen = pool.remove(bestIdx);
            picked.add(chosen);
            artistCounts.merge(chosen.playability().recording().artist().toLowerCase(Locale.ROOT), 1, Integer::sum);
            for (ActiveListener l : listeners) {
                String key = listenerKey(l);
                double s = chosen.memberScores().getOrDefault(key, 0.0);
                double span = maxByMember.get(key) - minByMember.get(key);
                double normS = span > 0.05 ? (s - minByMember.get(key)) / span : s;
                if (normS >= 0.82) {
                    listCoverageByMember.merge(key, normS, Double::sum);
                }
            }
        }
        return picked;
    }

    /**
     * Generates strictly room-aggregate reasons; NEVER mentions any individual member,
     * personal listening history, voter identity, or entitlement/VIP detail.
     */
    private List<String> buildRoomOnlyReasons(
            ScoredCandidate sc, int activeListeners, int personalizedMembers, boolean hasSessionRequest) {
        List<String> reasons = new ArrayList<>();
        reasons.add("全体 " + activeListeners + " 名当前跟听成员共同可播");
        if (sc.voteCount() > 0) {
            reasons.add("当前房间获得 " + sc.voteCount() + " 票支持");
        }
        if (hasSessionRequest && sc.sessionMatched()) {
            reasons.add("贴合本轮房间点歌条件");
        }
        if (sc.fairnessAssisted()) {
            reasons.add("兼顾近期较少被覆盖的听众口味");
        } else if (personalizedMembers > 0 && sc.leastMisery() >= 0.55) {
            reasons.add("综合房间偏好且兼顾成员满意度下界");
        } else {
            reasons.add("结合有来源热门与多样化曲库排序");
        }
        return reasons;
    }

    private RoomVotesView buildRoomVotesView(String roomId, String roundId, String callerUserId) {
        List<ActiveListener> active = loadActiveListeners(roomId, List.of());
        Map<String, Integer> counts = loadActiveVoteCounts(roomId, roundId, active);
        Set<String> myVotes = new HashSet<>(db.sql("""
                SELECT rv.recording_id
                FROM room_votes rv
                JOIN room_members rm ON rm.room_id = rv.room_id AND rm.client_id = rv.client_id
                WHERE rv.room_id = ? AND rv.round_id = ? AND rv.user_id = ?
                """).params(roomId, roundId, callerUserId).query(String.class).list());

        List<VoteTallyItem> items = counts.entrySet().stream()
                .sorted(Comparator.<Map.Entry<String, Integer>>comparingInt(Map.Entry::getValue).reversed()
                        .thenComparing(Map.Entry::getKey))
                .map(e -> new VoteTallyItem(e.getKey(), e.getValue(), myVotes.contains(e.getKey())))
                .toList();
        return new RoomVotesView(roomId, roundId, active.size(), items);
    }

    private Map<String, Integer> loadActiveVoteCounts(String roomId, String roundId, List<ActiveListener> activeListeners) {
        if (activeListeners.isEmpty()) return Map.of();
        Set<String> activeClientIds = new HashSet<>();
        for (ActiveListener l : activeListeners) activeClientIds.add(l.clientId());

        record VoteRow(String clientId, String recordingId) {}
        List<VoteRow> rows = db.sql("""
                SELECT rv.client_id, rv.recording_id
                FROM room_votes rv
                JOIN room_members rm ON rm.room_id = rv.room_id AND rm.client_id = rv.client_id
                WHERE rv.room_id = ? AND rv.round_id = ?
                """).params(roomId, roundId).query(VoteRow.class).list();
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (VoteRow r : rows) {
            if (activeClientIds.contains(r.clientId())) {
                counts.merge(r.recordingId(), 1, Integer::sum);
            }
        }
        return counts;
    }

    private List<ActiveListener> loadActiveListeners(String roomId, List<String> pausedClientIds) {
        Set<String> paused = new HashSet<>();
        if (pausedClientIds != null) {
            for (String p : pausedClientIds) {
                if (p != null && !p.isBlank()) paused.add(p.strip());
            }
        }
        record MemberBinding(String clientId, String userId) {}
        List<MemberBinding> rows = db.sql("SELECT client_id, user_id FROM room_members WHERE room_id = ? ORDER BY joined_seq")
                .param(roomId).query(MemberBinding.class).list();
        long now = System.currentTimeMillis();
        List<ActiveListener> out = new ArrayList<>();
        for (MemberBinding row : rows) {
            if (paused.contains(row.clientId())) continue;
            String uid = row.userId();
            if (uid == null) {
                uid = db.sql("""
                        SELECT user_id FROM user_sessions
                        WHERE legacy_local_id = ? AND revoked_at IS NULL AND expires_at > ?
                        ORDER BY created_at DESC LIMIT 1
                        """).params(row.clientId(), now).query(String.class).optional().orElse(null);
            }
            out.add(new ActiveListener(row.clientId(), uid));
        }
        return out;
    }

    private <T> T runInWriteTx(java.util.function.Supplier<T> action) {
        if (writeTx == null) {
            return action.get();
        }
        return writeTx.execute(status -> action.get());
    }

    private RoomMeta requireActiveRoom(String roomId) {
        RoomMeta room = db.sql("SELECT id, state, queue_version FROM rooms WHERE id = ?")
                .param(clean(roomId)).query(RoomMeta.class).optional().orElse(null);
        if (room == null || !"OK".equals(room.state())) {
            throw new IllegalArgumentException("房间不存在或已关闭");
        }
        return room;
    }

    private RoomMeta lockActiveRoom(String roomId) {
        RoomMeta room = db.sql("SELECT id, state, queue_version FROM rooms WHERE id = ? FOR UPDATE")
                .param(clean(roomId)).query(RoomMeta.class).optional().orElse(null);
        if (room == null || !"OK".equals(room.state())) {
            throw new IllegalArgumentException("房间不存在或已关闭");
        }
        return room;
    }

    private String requireActiveMemberClient(String roomId, AuthenticatedUser caller) {
        return requireActiveMember(roomId, caller).clientId();
    }

    private ActiveMemberRef requireActiveMember(String roomId, AuthenticatedUser caller) {
        record MemberBinding(String clientId, String userId, long memberGeneration) {}
        List<MemberBinding> rows = db.sql("""
                SELECT client_id, user_id, joined_seq AS member_generation
                FROM room_members WHERE room_id = ?
                """).param(roomId).query(MemberBinding.class).list();
        for (MemberBinding row : rows) {
            if (row.userId() != null && row.userId().equals(caller.userId())) {
                return new ActiveMemberRef(row.clientId(), row.memberGeneration());
            }
        }
        String legacy = caller.legacyLocalId();
        for (MemberBinding row : rows) {
            if (row.userId() == null && ((legacy != null && legacy.equals(row.clientId())) || caller.userId().equals(row.clientId()))) {
                return new ActiveMemberRef(row.clientId(), row.memberGeneration());
            }
        }
        throw new SecurityException("您已不在当前房间内，无法继续操作");
    }

    private ProfileRow findProfile(String userId) {
        return db.sql("""
                SELECT user_id, version, personalization_enabled, onboarding_completed,
                       explicit_tags_json, explicit_moods_json, excluded_tags_json, prefer_instrumental,
                       derived_tag_weights_json, derived_artist_weights_json, derived_item_scores_json,
                       cleared_at, cleared_before_ts, updated_at
                FROM user_preference_profiles WHERE user_id = ?
                """).param(userId).query(ProfileRow.class).optional().orElse(null);
    }

    private ProfileRow ensureProfile(String userId, long now) {
        ProfileRow row = findProfile(userId);
        if (row != null) return row;
        db.sql("""
                INSERT INTO user_preference_profiles (
                    user_id, version, personalization_enabled, onboarding_completed,
                    explicit_tags_json, explicit_moods_json, excluded_tags_json, prefer_instrumental,
                    derived_tag_weights_json, derived_artist_weights_json, derived_item_scores_json,
                    cleared_at, cleared_before_ts, updated_at
                ) VALUES (?, 1, TRUE, FALSE, '[]', '[]', '[]', 'ANY', '{}', '{}', '{}', NULL, 0, ?)
                """).params(userId, now).update();
        return db.sql("""
                SELECT user_id, version, personalization_enabled, onboarding_completed,
                       explicit_tags_json, explicit_moods_json, excluded_tags_json, prefer_instrumental,
                       derived_tag_weights_json, derived_artist_weights_json, derived_item_scores_json,
                       cleared_at, cleared_before_ts, updated_at
                FROM user_preference_profiles WHERE user_id = ?
                """).param(userId).query(ProfileRow.class).single();
    }

    private UserProfileView toView(ProfileRow p) {
        return new UserProfileView(
                p.userId(), p.version(), p.personalizationEnabled(), p.onboardingCompleted(),
                readStringList(p.explicitTagsJson()),
                readStringList(p.explicitMoodsJson()),
                readStringList(p.excludedTagsJson()),
                p.preferInstrumental(),
                readDoubleMap(p.derivedTagWeightsJson()),
                readDoubleMap(p.derivedArtistWeightsJson()),
                p.clearedAt(), p.clearedBeforeTs(), p.updatedAt());
    }

    private String buildCacheKey(
            RoomMeta room, String roundId, List<ActiveListener> listeners,
            Map<String, Integer> activeVotes, GroupRecommendRequest req, int topK) {
        record GrantSig(long maxUpdated, long cnt) {}
        GrantSig grantSig = db.sql("SELECT COALESCE(MAX(updated_at), 0) AS max_updated, COUNT(*) AS cnt FROM user_provider_grants")
                .query(GrantSig.class).single();
        record SourceSig(long cnt, long sharedCnt) {}
        SourceSig srcSig = db.sql("SELECT COUNT(*) AS cnt, COALESCE(SUM(CASE WHEN shared THEN 1 ELSE 0 END), 0) AS shared_cnt FROM recording_sources")
                .query(SourceSig.class).single();
        record ProfileSig(long sumVersion, long maxUpdated, long cnt) {}
        ProfileSig profSig = db.sql("SELECT COALESCE(SUM(version), 0) AS sum_version, COALESCE(MAX(updated_at), 0) AS max_updated, COUNT(*) AS cnt FROM user_preference_profiles")
                .query(ProfileSig.class).single();
        Long exposureMaxSeq = db.sql("SELECT COALESCE(MAX(round_seq), 0) FROM room_recommendation_exposure WHERE room_id = ?")
                .param(room.id()).query(Long.class).single();

        StringBuilder sb = new StringBuilder();
        sb.append(room.id()).append('|').append(roundId).append('|')
                .append(mutationEpoch.get()).append('|')
                .append(offlineModel.current().artifactVersion()).append('|')
                .append(grantSig.maxUpdated()).append(':').append(grantSig.cnt()).append('|')
                .append(srcSig.cnt()).append(':').append(srcSig.sharedCnt()).append('|')
                .append(profSig.sumVersion()).append(':').append(profSig.maxUpdated()).append(':').append(profSig.cnt()).append('|')
                .append(exposureMaxSeq == null ? 0L : exposureMaxSeq).append('|')
                .append(topK).append('|');
        for (ActiveListener l : listeners) {
            sb.append(l.clientId()).append('=').append(l.userId() == null ? "guest" : l.userId()).append(',');
        }
        sb.append("|votes:");
        activeVotes.entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(e -> sb.append(e.getKey()).append('=').append(e.getValue()).append(','));
        sb.append('|').append(json.writeValueAsString(req));
        return sha256(sb.toString());
    }

    private void putCache(String key, long now, GroupRecommendResponse response) {
        if (hotCache.size() >= MAX_HOT_CACHE_SIZE) {
            hotCache.clear();
        }
        hotCache.put(key, new CachedRecommendation(now + HOT_CACHE_TTL_MS, response));
    }

    private static double eventWeight(String eventType, double listenRatio) {
        return switch (eventType) {
            case "FAVORITE" -> 1.5;
            case "PLAY_COMPLETE" -> 1.0;
            case "VOTE_UP" -> 0.8;
            case "PLAY_PARTIAL" -> listenRatio >= 0.7 ? 0.5 : (listenRatio < 0.25 ? -0.3 : 0.0);
            case "MANUAL_SKIP" -> -0.9;
            default -> 0.0;
        };
    }

    private static boolean matchesAnyExcluded(RecordingRow rec, Set<String> excludedTags) {
        if (excludedTags == null || excludedTags.isEmpty()) return false;
        Set<String> recTags = splitTags(rec.tags());
        String mood = rec.mood().toLowerCase(Locale.ROOT);
        String artist = rec.artist().toLowerCase(Locale.ROOT);
        String title = rec.title().toLowerCase(Locale.ROOT);
        for (String ex : excludedTags) {
            if (recTags.contains(ex) || mood.equals(ex) || artist.contains(ex) || title.contains(ex)) {
                return true;
            }
        }
        return false;
    }

    private static String listenerKey(ActiveListener l) {
        return l.userId() != null ? "u:" + l.userId() : "c:" + l.clientId();
    }

    public static String canonicalRoundId(long queueVersion) {
        return "round-q" + queueVersion;
    }

    private static String normalizeRoundId(String roundId, long queueVersion) {
        String s = clean(roundId);
        if (s.isEmpty()) return canonicalRoundId(queueVersion);
        return s.length() > 64 ? s.substring(0, 64) : s;
    }

    private static String normalizeInstrumental(String value) {
        String up = value.strip().toUpperCase(Locale.ROOT);
        if ("INSTRUMENTAL".equals(up) || "VOCAL".equals(up) || "ANY".equals(up)) return up;
        return "ANY";
    }

    private static List<String> normalizeList(List<String> input) {
        if (input == null) return List.of();
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (String s : input) {
            if (s != null && !s.isBlank()) {
                out.add(s.strip().toLowerCase(Locale.ROOT));
            }
        }
        return List.copyOf(out);
    }

    private static Set<String> splitTags(String tags) {
        if (tags == null || tags.isBlank()) return Set.of();
        return new LinkedHashSet<>(Arrays.stream(tags.split(","))
                .map(s -> s.strip().toLowerCase(Locale.ROOT))
                .filter(s -> !s.isEmpty())
                .toList());
    }

    private List<String> readStringList(String raw) {
        try {
            if (raw == null || raw.isBlank()) return List.of();
            return json.readValue(raw, new TypeReference<List<String>>() {});
        } catch (Exception e) {
            return List.of();
        }
    }

    private Map<String, Double> readDoubleMap(String raw) {
        try {
            if (raw == null || raw.isBlank()) return Map.of();
            return json.readValue(raw, new TypeReference<Map<String, Double>>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static String clean(String s) {
        return s == null ? "" : s.strip();
    }

    private static double clamp01(double v) {
        return Math.max(0.0, Math.min(1.0, v));
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }

    private static String sha256(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}

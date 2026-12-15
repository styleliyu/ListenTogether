package com.allcanlisten.room;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import tools.jackson.databind.JsonNode;

final class RoomModels {
    static final Set<String> SPEED_RATES = Set.of("0.8", "1", "1.2", "1.5", "1.7");
    static final Set<String> PLAY_MODES = Set.of("sequence", "shuffle", "single");

    private RoomModels() {}

    record RoomRow(
            String id, String ownerId, String ownerUserId, String name, String content, String state,
            String playStatus, String speedRate, long contentStamp, long operateStamp, String operator,
            long createdAt, boolean persistent,
            boolean memberCanControlPlayback, boolean memberCanManageQueue, boolean memberCanImportPlaylist,
            boolean hasQueue, String playMode, int currentIndex, String currentItemId, long queueVersion,
            long playEpoch, long playEpochStartedAt,
            long eventSeq, Long emptyAt,
            boolean djEnabled, long djGeneration, long memberVersion,
            String djStatus, String djStatusMessage, int djTargetBuffer) {

        Map<String, Boolean> permissions() {
            return Map.of(
                    "memberCanControlPlayback", memberCanControlPlayback,
                    "memberCanManageQueue", memberCanManageQueue,
                    "memberCanImportPlaylist", memberCanImportPlaylist);
        }

        Map<String, Object> djView() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("enabled", djEnabled);
            m.put("generation", djGeneration);
            m.put("memberVersion", memberVersion);
            m.put("status", djStatus == null ? "OFF" : djStatus);
            m.put("statusMessage", djStatusMessage == null ? "" : djStatusMessage);
            m.put("targetBuffer", djTargetBuffer);
            return m;
        }

        String everyoneCanOperatePlayer() {
            return memberCanControlPlayback ? "Y" : "N";
        }

        boolean isOwner(String clientId) {
            return isOwner(clientId, null);
        }

        boolean isOwner(String clientId, String authUserId) {
            if (ownerUserId != null && !ownerUserId.isBlank()) {
                return authUserId != null && ownerUserId.equals(authUserId);
            }
            return ownerId.equals(clientId);
        }

        boolean canControlPlayback(String clientId) {
            return canControlPlayback(clientId, null);
        }

        boolean canControlPlayback(String clientId, String authUserId) {
            return isOwner(clientId, authUserId) || memberCanControlPlayback;
        }

        boolean canManageQueue(String clientId) {
            return canManageQueue(clientId, null);
        }

        boolean canManageQueue(String clientId, String authUserId) {
            return isOwner(clientId, authUserId) || memberCanManageQueue;
        }

        boolean canImportPlaylist(String clientId) {
            return canImportPlaylist(clientId, null);
        }

        boolean canImportPlaylist(String clientId, String authUserId) {
            return isOwner(clientId, authUserId) || memberCanImportPlaylist;
        }

        RoomRow withName(String nextName) {
            return new RoomRow(id, ownerId, ownerUserId, nextName, content, state, playStatus, speedRate, contentStamp,
                    operateStamp, operator, createdAt, persistent, memberCanControlPlayback, memberCanManageQueue,
                    memberCanImportPlaylist, hasQueue, playMode, currentIndex, currentItemId, queueVersion,
                    playEpoch, playEpochStartedAt, eventSeq, emptyAt,
                    djEnabled, djGeneration, memberVersion, djStatus, djStatusMessage, djTargetBuffer);
        }

        RoomRow withOwner(String nextOwner, String nextOwnerUserId) {
            return new RoomRow(id, nextOwner, nextOwnerUserId, name, content, state, playStatus, speedRate, contentStamp,
                    operateStamp, operator, createdAt, persistent, memberCanControlPlayback, memberCanManageQueue,
                    memberCanImportPlaylist, hasQueue, playMode, currentIndex, currentItemId, queueVersion,
                    playEpoch, playEpochStartedAt, eventSeq, emptyAt,
                    djEnabled, djGeneration, memberVersion, djStatus, djStatusMessage, djTargetBuffer);
        }

        RoomRow withDjDisabled(String nextOwner, String nextOwnerUserId, long nextGeneration, String nextMessage) {
            return new RoomRow(id, nextOwner, nextOwnerUserId, name, content, state, playStatus, speedRate, contentStamp,
                    operateStamp, operator, createdAt, persistent, memberCanControlPlayback, memberCanManageQueue,
                    memberCanImportPlaylist, hasQueue, playMode, currentIndex, currentItemId, queueVersion,
                    playEpoch, playEpochStartedAt, eventSeq, emptyAt,
                    false, nextGeneration, memberVersion, "OFF", nextMessage, djTargetBuffer);
        }

        RoomRow withPermissions(boolean control, boolean queue, boolean importPlaylist) {
            return new RoomRow(id, ownerId, ownerUserId, name, content, state, playStatus, speedRate, contentStamp,
                    operateStamp, operator, createdAt, persistent, control, queue, importPlaylist,
                    hasQueue, playMode, currentIndex, currentItemId, queueVersion,
                    playEpoch, playEpochStartedAt, eventSeq, emptyAt,
                    djEnabled, djGeneration, memberVersion, djStatus, djStatusMessage, djTargetBuffer);
        }
    }

    record RoomEventRow(long seq, String eventKind, String payload, String closeClientId, Long closeMemberGeneration, boolean closeAll) {}

    record MemberRow(long memberGeneration, String clientId, String userId, String guestId, String nickname, long enteredAt, long heartbeatAt) {
        boolean matchesUser(String authUserId) {
            if (userId == null || userId.isBlank()) return true;
            return authUserId != null && userId.equals(authUserId);
        }

        Map<String, Object> view() {
            return Map.of("nickName", nickname, "guestId", guestId, "enterStamp", enteredAt, "heartbeatStamp", heartbeatAt);
        }
    }

    record QueueItem(
            String id, String recordingId, String sourceType, String title, String artist,
            String imageUrl, String linkUrl, String resourceId, String audioUrl) {
        QueueItem(String id, String sourceType, String title, String artist,
                  String imageUrl, String linkUrl, String resourceId, String audioUrl) {
            this(id, "", sourceType, title, artist, imageUrl, linkUrl, resourceId, audioUrl);
        }

        Map<String, Object> view() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            if (recordingId != null && !recordingId.isEmpty()) m.put("recordingId", recordingId);
            m.put("sourceType", sourceType);
            m.put("title", title);
            m.put("artist", artist);
            m.put("imageUrl", imageUrl);
            m.put("linkUrl", linkUrl);
            m.put("resourceId", resourceId);
            m.put("audioUrl", audioUrl);
            return m;
        }
    }

    record QueueState(List<QueueItem> items, int currentIndex, String currentItemId, String playMode) {
        Map<String, Object> view() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("items", items.stream().map(QueueItem::view).toList());
            m.put("currentIndex", currentIndex);
            if (currentItemId != null) m.put("currentItemId", currentItemId);
            m.put("playMode", playMode);
            return m;
        }
    }

    record ChatMessage(String id, String roomId, String senderId, String senderName, String content, long createdAt) {}

    static List<QueueItem> sanitizeQueueItems(JsonNode itemsNode, long now) {
        if (itemsNode == null || !itemsNode.isArray()) return List.of();
        List<QueueItem> out = new java.util.ArrayList<>();
        int index = 0;
        for (JsonNode n : itemsNode) {
            if (n != null && n.isObject()) {
                String title = n.path("title").asString("");
                String audioUrl = n.path("audioUrl").asString("");
                String resourceId = n.path("resourceId").asString("");
                String recordingId = n.path("recordingId").asString("");
                if (!title.isEmpty() && (!audioUrl.isEmpty() || !resourceId.isEmpty() || !recordingId.isEmpty())) {
                    String sourceType = nonEmpty(n.path("sourceType").asString(""), "audio");
                    String id = n.path("id").asString("");
                    if (id.isEmpty()) {
                        String key = !recordingId.isEmpty() ? recordingId
                                : (!resourceId.isEmpty() ? resourceId : (!audioUrl.isEmpty() ? audioUrl : String.valueOf(now)));
                        id = sourceType + ":" + key + ":" + index;
                    }
                    out.add(new QueueItem(
                            trimLen(id, 128),
                            trimLen(recordingId, 64),
                            trimLen(sourceType, 32),
                            trimLen(title, 512),
                            trimLen(n.path("artist").asString(""), 256),
                            n.path("imageUrl").asString(""),
                            n.path("linkUrl").asString(""),
                            trimLen(resourceId, 256),
                            audioUrl));
                }
            }
            index++;
        }
        return out;
    }

    static List<QueueItem> ensureDistinctItemIds(Collection<String> existingIds, List<QueueItem> incoming) {
        if (incoming == null || incoming.isEmpty()) return List.of();
        Set<String> used = new HashSet<>(existingIds == null ? Set.of() : existingIds);
        List<QueueItem> result = new ArrayList<>(incoming.size());
        for (QueueItem item : incoming) {
            String candidate = item.id() == null ? "" : item.id().strip();
            if (candidate.isEmpty() || used.contains(candidate)) {
                String base = candidate.isEmpty() ? "item" : trimLen(candidate, 110);
                do {
                    candidate = trimLen(base + "#" + UUID.randomUUID().toString().substring(0, 8), 128);
                } while (used.contains(candidate));
                item = new QueueItem(
                        candidate, item.recordingId(), item.sourceType(), item.title(),
                        item.artist(), item.imageUrl(), item.linkUrl(), item.resourceId(), item.audioUrl());
            }
            used.add(candidate);
            result.add(item);
        }
        return result;
    }

    static QueueState normalizeQueue(List<QueueItem> items, Integer rawIndex, String rawCurrentItemId, String rawPlayMode) {
        String playMode = PLAY_MODES.contains(rawPlayMode) ? rawPlayMode : "sequence";
        if (items == null || items.isEmpty()) {
            return new QueueState(List.of(), 0, null, playMode);
        }
        int resolvedIndex = -1;
        if (rawCurrentItemId != null && !rawCurrentItemId.isEmpty()) {
            for (int i = 0; i < items.size(); i++) {
                if (items.get(i).id().equals(rawCurrentItemId)) {
                    resolvedIndex = i;
                    break;
                }
            }
        }
        if (resolvedIndex < 0) {
            int idx = rawIndex == null ? 0 : rawIndex;
            resolvedIndex = Math.max(0, Math.min(idx, items.size() - 1));
        }
        return new QueueState(List.copyOf(items), resolvedIndex, items.get(resolvedIndex).id(), playMode);
    }

    static QueueItem contentToQueueItem(JsonNode content) {
        String sourceType = nonEmpty(content.path("sourceType").asString(""), "audio");
        String linkUrl = content.path("linkUrl").asString("");
        String audioUrl = content.path("audioUrl").asString("");
        String recordingId = content.path("recordingId").asString("");
        String title = nonEmpty(content.path("title").asString(""),
                nonEmpty(content.path("seriesName").asString(""), "当前音频"));
        String idPrefix = nonEmpty(content.path("sourceType").asString(""), "current");
        String idSuffix = !recordingId.isEmpty() ? recordingId : (!linkUrl.isEmpty() ? linkUrl : audioUrl);
        return new QueueItem(
                trimLen(idPrefix + ":" + idSuffix, 128),
                trimLen(recordingId, 64),
                trimLen(sourceType, 32),
                trimLen(title, 512),
                trimLen(content.path("seriesName").asString(""), 256),
                content.path("imageUrl").asString(""),
                linkUrl,
                trimLen(recordingId, 256),
                audioUrl);
    }

    static Map<String, Object> emptyQueueContent() {
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("infoType", "podcast");
        content.put("audioUrl", "");
        content.put("sourceType", "audio");
        content.put("title", "");
        content.put("imageUrl", "");
        content.put("linkUrl", "");
        content.put("seriesName", "");
        return content;
    }

    static Map<String, Object> itemToContent(QueueItem item) {
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("infoType", "podcast");
        content.put("audioUrl", item.audioUrl());
        if (item.recordingId() != null && !item.recordingId().isEmpty()) {
            content.put("recordingId", item.recordingId());
        }
        content.put("sourceType", item.sourceType());
        content.put("title", item.title());
        content.put("imageUrl", item.imageUrl());
        content.put("linkUrl", item.linkUrl());
        content.put("seriesName", item.artist().isEmpty() ? item.sourceType() : item.artist());
        return content;
    }

    private static String nonEmpty(String value, String fallback) {
        return value == null || value.isEmpty() ? fallback : value;
    }

    private static String trimLen(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }
}

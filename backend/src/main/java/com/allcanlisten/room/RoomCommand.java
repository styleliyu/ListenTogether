package com.allcanlisten.room;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

@JsonIgnoreProperties(ignoreUnknown = true)
record RoomCommand(String operateType, String roomId, String nickName, String roomName,
                   ObjectNode roomData, Boolean isPersistent,
                   JsonNode permissions, String targetGuestId,
                   String playStatus, String speedRate, Double contentStamp, String everyoneCanOperatePlayer,
                   Integer index, String direction, Integer fromIndex, String playMode,
                   JsonNode items, String itemId, String link, JsonNode content,
                   String requestId,
                   @JsonProperty("x-pt-local-id") String clientId,
                   @JsonProperty("x-pt-stamp") Long stamp,
                   Long memberGeneration,
                   String sessionToken,
                   Long playEpoch,
                   String fromItemId) {

    RoomCommand(String operateType, String roomId, String nickName, String roomName,
                ObjectNode roomData, Boolean isPersistent,
                JsonNode permissions, String targetGuestId,
                String playStatus, String speedRate, Double contentStamp, String everyoneCanOperatePlayer,
                Integer index, String direction, Integer fromIndex, String playMode,
                JsonNode items, String itemId, String link, JsonNode content,
                String requestId, String clientId, Long stamp) {
        this(operateType, roomId, nickName, roomName, roomData, isPersistent, permissions, targetGuestId,
                playStatus, speedRate, contentStamp, everyoneCanOperatePlayer, index, direction, fromIndex,
                playMode, items, itemId, link, content, requestId, clientId, stamp, null, null, null, null);
    }

    RoomCommand withClientId(String nextClientId) {
        return new RoomCommand(operateType, roomId, nickName, roomName, roomData, isPersistent, permissions,
                targetGuestId, playStatus, speedRate, contentStamp, everyoneCanOperatePlayer, index, direction,
                fromIndex, playMode, items, itemId, link, content, requestId, nextClientId, stamp,
                memberGeneration, sessionToken, playEpoch, fromItemId);
    }

    boolean validIdentity() {
        return clientId != null && !clientId.isBlank() && clientId.length() <= 256;
    }

    boolean hasRoom() {
        return roomId != null && !roomId.isBlank() && roomId.length() <= 36;
    }

    String normalizedName() {
        String value = roomName == null ? "" : roomName.strip();
        return value.substring(0, Math.min(30, value.length()));
    }

    String normalizedTargetGuestId() {
        return targetGuestId == null ? "" : targetGuestId.strip();
    }

    boolean permissionValue(String key, boolean fallback) {
        if (permissions == null || !permissions.isObject()) return fallback;
        JsonNode field = permissions.get(key);
        return field != null && field.isBoolean() ? field.asBoolean() : fallback;
    }

    boolean validHttp() {
        if (!validIdentity() || operateType == null) return false;
        if (operateType.equals("CREATE")) {
            return roomData != null && "podcast".equals(roomData.path("infoType").asString(""))
                    && (!roomData.path("audioUrl").asString("").isBlank() || !roomData.path("recordingId").asString("").isBlank())
                    && (roomName == null || roomName.isEmpty() || !normalizedName().isEmpty());
        }
        if (!hasRoom() || nickName == null || nickName.isBlank() || nickName.length() > 256) return false;
        return switch (operateType) {
            case "ENTER", "HEARTBEAT", "LEAVE", "DELETE_ROOM", "SET_ROOM_PERMISSIONS", "TRANSFER_OWNER" -> true;
            case "SET_ROOM_NAME" -> !normalizedName().isEmpty();
            default -> false;
        };
    }

    boolean validWs() {
        if (!hasRoom() || !validIdentity() || stamp == null || stamp <= 0 || operateType == null) return false;
        return switch (operateType) {
            case "FIRST_SEND", "HEARTBEAT", "QUEUE_SKIP_CURRENT" -> true;
            case "SET_PLAYER" -> ("PLAYING".equals(playStatus) || "PAUSED".equals(playStatus))
                    && speedRate != null && RoomModels.SPEED_RATES.contains(speedRate)
                    && contentStamp != null && Double.isFinite(contentStamp);
            case "SET_QUEUE_INDEX" -> index != null;
            case "ADVANCE_QUEUE" -> ("next".equals(direction) || "prev".equals(direction) || "auto".equals(direction))
                    && fromIndex != null;
            case "SET_PLAY_MODE" -> playMode != null && RoomModels.PLAY_MODES.contains(playMode);
            case "APPEND_QUEUE" -> items != null && items.isArray() && !items.isEmpty();
            case "IMPORT_PLAYLIST" -> link != null && link.matches("(?i)^https?://.+");
            case "QUEUE_REMOVE_ITEM", "QUEUE_PLAY_NEXT" -> itemId != null && !itemId.isBlank();
            case "CHAT_SEND" -> content != null && content.isString();
            default -> false;
        };
    }
}

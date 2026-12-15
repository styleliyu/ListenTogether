package com.allcanlisten.room;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Bounded runtime stability configuration for 06c (C1 WebSocket backpressure,
 * C2 stale-member eviction timeout, and C3 paginated catch-up budgets).
 *
 * Defaults are sized for a 2C/4GB host with a 640 MiB Java container budget and
 * rooms capped at 15 members:
 * - Per-connection 64 frames / 1 MiB safely accommodates a legal initial snapshot
 *   (queue + 50 chat messages + 50 notices, typically <= 250 KiB) plus bursts.
 * - Global 4096 frames / 32 MiB caps total outbound WS memory under 5% of heap budget.
 * - 4 writer threads + 256 bounded queue prevents thread-per-message and forbids CallerRuns fallback.
 */
@Component
class RoomStabilityConfig {
    static final int DEFAULT_WS_MAX_PENDING_MESSAGES = 64;
    static final int DEFAULT_WS_MAX_PENDING_BYTES = 1_048_576; // 1 MiB
    static final int DEFAULT_WS_MAX_GLOBAL_PENDING_MESSAGES = 4096;
    static final long DEFAULT_WS_MAX_GLOBAL_PENDING_BYTES = 33_554_432L; // 32 MiB
    static final long DEFAULT_WS_SEND_TIMEOUT_MS = 5_000L;
    static final long DEFAULT_WS_IMMEDIATE_CLOSE_AWAIT_MS = 25L;
    static final int DEFAULT_WS_WRITER_THREADS = 4;
    static final int DEFAULT_WS_WRITER_QUEUE_CAPACITY = 256;
    static final long DEFAULT_MEMBER_OFFLINE_TIMEOUT_MS = 30L * 60L * 1000L; // 30 minutes (legacy Node default)
    static final int DEFAULT_CATCHUP_PAGE_SIZE = 32;
    static final int DEFAULT_CATCHUP_MAX_PAGES_PER_TURN = 4;
    static final long DEFAULT_CATCHUP_MAX_TURN_MS = 100L;
    static final int DEFAULT_CATCHUP_CONTINUATION_QUEUE_CAPACITY = 256;

    private final int wsMaxPendingMessages;
    private final int wsMaxPendingBytes;
    private final int wsMaxGlobalPendingMessages;
    private final long wsMaxGlobalPendingBytes;
    private final long wsSendTimeoutMs;
    private final long wsImmediateCloseAwaitMs;
    private final int wsWriterThreads;
    private final int wsWriterQueueCapacity;
    private final long memberOfflineTimeoutMs;
    private final int catchUpPageSize;
    private final int catchUpMaxPagesPerTurn;
    private final long catchUpMaxTurnMs;
    private final int catchUpContinuationQueueCapacity;

    @Autowired
    RoomStabilityConfig(
            @Value("${app.ws.max-pending-messages:64}") int wsMaxPendingMessages,
            @Value("${app.ws.max-pending-bytes:1048576}") int wsMaxPendingBytes,
            @Value("${app.ws.max-global-pending-messages:4096}") int wsMaxGlobalPendingMessages,
            @Value("${app.ws.max-global-pending-bytes:33554432}") long wsMaxGlobalPendingBytes,
            @Value("${app.ws.send-timeout-ms:5000}") long wsSendTimeoutMs,
            @Value("${app.ws.immediate-close-await-ms:25}") long wsImmediateCloseAwaitMs,
            @Value("${app.ws.writer-threads:4}") int wsWriterThreads,
            @Value("${app.ws.writer-queue-capacity:256}") int wsWriterQueueCapacity,
            @Value("${app.room.member-offline-timeout-ms:1800000}") long memberOfflineTimeoutMs,
            @Value("${app.sync.catchup-page-size:32}") int catchUpPageSize,
            @Value("${app.sync.catchup-max-pages-per-turn:4}") int catchUpMaxPagesPerTurn,
            @Value("${app.sync.catchup-max-turn-ms:100}") long catchUpMaxTurnMs,
            @Value("${app.sync.catchup-continuation-queue-capacity:256}") int catchUpContinuationQueueCapacity) {
        this.wsMaxPendingMessages = Math.max(1, wsMaxPendingMessages);
        this.wsMaxPendingBytes = Math.max(256, wsMaxPendingBytes);
        this.wsMaxGlobalPendingMessages = Math.max(1, wsMaxGlobalPendingMessages);
        this.wsMaxGlobalPendingBytes = Math.max(256L, wsMaxGlobalPendingBytes);
        this.wsSendTimeoutMs = Math.max(20L, wsSendTimeoutMs);
        this.wsImmediateCloseAwaitMs = Math.max(0L, wsImmediateCloseAwaitMs);
        this.wsWriterThreads = Math.max(1, wsWriterThreads);
        this.wsWriterQueueCapacity = Math.max(1, wsWriterQueueCapacity);
        this.memberOfflineTimeoutMs = memberOfflineTimeoutMs;
        this.catchUpPageSize = Math.max(1, catchUpPageSize);
        this.catchUpMaxPagesPerTurn = Math.max(1, catchUpMaxPagesPerTurn);
        this.catchUpMaxTurnMs = Math.max(1L, catchUpMaxTurnMs);
        this.catchUpContinuationQueueCapacity = Math.max(1, catchUpContinuationQueueCapacity);
    }

    static RoomStabilityConfig defaults() {
        return new RoomStabilityConfig(
                DEFAULT_WS_MAX_PENDING_MESSAGES,
                DEFAULT_WS_MAX_PENDING_BYTES,
                DEFAULT_WS_MAX_GLOBAL_PENDING_MESSAGES,
                DEFAULT_WS_MAX_GLOBAL_PENDING_BYTES,
                DEFAULT_WS_SEND_TIMEOUT_MS,
                DEFAULT_WS_IMMEDIATE_CLOSE_AWAIT_MS,
                DEFAULT_WS_WRITER_THREADS,
                DEFAULT_WS_WRITER_QUEUE_CAPACITY,
                DEFAULT_MEMBER_OFFLINE_TIMEOUT_MS,
                DEFAULT_CATCHUP_PAGE_SIZE,
                DEFAULT_CATCHUP_MAX_PAGES_PER_TURN,
                DEFAULT_CATCHUP_MAX_TURN_MS,
                DEFAULT_CATCHUP_CONTINUATION_QUEUE_CAPACITY);
    }

    int wsMaxPendingMessages() {
        return wsMaxPendingMessages;
    }

    int wsMaxPendingBytes() {
        return wsMaxPendingBytes;
    }

    int wsMaxGlobalPendingMessages() {
        return wsMaxGlobalPendingMessages;
    }

    long wsMaxGlobalPendingBytes() {
        return wsMaxGlobalPendingBytes;
    }

    long wsSendTimeoutMs() {
        return wsSendTimeoutMs;
    }

    long wsImmediateCloseAwaitMs() {
        return wsImmediateCloseAwaitMs;
    }

    int wsWriterThreads() {
        return wsWriterThreads;
    }

    int wsWriterQueueCapacity() {
        return wsWriterQueueCapacity;
    }

    long memberOfflineTimeoutMs() {
        return memberOfflineTimeoutMs;
    }

    int catchUpPageSize() {
        return catchUpPageSize;
    }

    int catchUpMaxPagesPerTurn() {
        return catchUpMaxPagesPerTurn;
    }

    long catchUpMaxTurnMs() {
        return catchUpMaxTurnMs;
    }

    int catchUpContinuationQueueCapacity() {
        return catchUpContinuationQueueCapacity;
    }
}

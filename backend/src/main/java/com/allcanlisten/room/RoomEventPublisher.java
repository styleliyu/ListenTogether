package com.allcanlisten.room;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

@Component
class RoomEventPublisher {
    static final String CHANNEL = "allcanlisten:room-events";
    private static final Logger log = LoggerFactory.getLogger(RoomEventPublisher.class);

    private final boolean redisEnabled;
    private final ObjectProvider<StringRedisTemplate> redisProvider;
    // Bounded non-blocking dispatcher: Redis outages must never stall committed HTTP/WS responses.
    private final ExecutorService dispatcher = new ThreadPoolExecutor(
            1, 2, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1024),
            new ThreadPoolExecutor.DiscardOldestPolicy());

    RoomEventPublisher(
            @Value("${app.redis.enabled:false}") boolean redisEnabled,
            ObjectProvider<StringRedisTemplate> redisProvider) {
        this.redisEnabled = redisEnabled;
        this.redisProvider = redisProvider;
    }

    void publishHint(String roomId, long latestSeq) {
        if (!redisEnabled || latestSeq <= 0) return;
        StringRedisTemplate redis = redisProvider.getIfAvailable();
        if (redis == null) return;
        dispatcher.execute(() -> {
            try {
                redis.convertAndSend(CHANNEL, roomId + ":" + latestSeq);
            } catch (RuntimeException ex) {
                // PostgreSQL commit already succeeded; remote nodes recover via periodic reconciliation.
                log.warn("Redis hint publish failed for room {} seq {}: {}", roomId, latestSeq, ex.getMessage());
            }
        });
    }

    @PreDestroy
    void shutdown() {
        dispatcher.shutdownNow();
    }
}

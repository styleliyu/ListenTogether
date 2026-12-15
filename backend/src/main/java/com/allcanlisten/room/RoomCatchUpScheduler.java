package com.allcanlisten.room;

import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Bounded per-room catch-up continuation scheduler (06c C3).
 *
 * When a room's catch-up turn exhausts its page or time budget, it yields execution
 * and schedules at most one deduplicated continuation task here so other active rooms
 * and incoming commands are never starved behind a large backlog.
 */
@Component
class RoomCatchUpScheduler {
    private final Set<String> pendingRooms = ConcurrentHashMap.newKeySet();
    private final Set<String> runningRooms = ConcurrentHashMap.newKeySet();
    private final Object stateMonitor = new Object();
    private final ThreadPoolExecutor executor;

    @Autowired
    RoomCatchUpScheduler(RoomStabilityConfig config) {
        this.executor = new ThreadPoolExecutor(
                2, 2, 10L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(config.catchUpContinuationQueueCapacity()),
                daemonFactory("acl-room-catchup-"),
                new ThreadPoolExecutor.AbortPolicy());
        this.executor.allowCoreThreadTimeOut(true);
    }

    static RoomCatchUpScheduler withConfig(RoomStabilityConfig config) {
        return new RoomCatchUpScheduler(config);
    }

    private static ThreadFactory daemonFactory(String prefix) {
        AtomicInteger seq = new AtomicInteger(1);
        return r -> {
            Thread t = new Thread(r, prefix + seq.getAndIncrement());
            t.setDaemon(true);
            return t;
        };
    }

    boolean scheduleContinuation(String roomId, Runnable task) {
        if (!pendingRooms.add(roomId)) {
            return false;
        }
        try {
            executor.execute(() -> {
                runningRooms.add(roomId);
                pendingRooms.remove(roomId);
                try {
                    task.run();
                } finally {
                    runningRooms.remove(roomId);
                    synchronized (stateMonitor) {
                        stateMonitor.notifyAll();
                    }
                }
            });
            return true;
        } catch (RejectedExecutionException saturated) {
            pendingRooms.remove(roomId);
            synchronized (stateMonitor) {
                stateMonitor.notifyAll();
            }
            // Periodic reconcileActiveRooms acts as bounded fallback when continuation queue is full.
            return false;
        }
    }

    boolean hasPendingOrRunning(String roomId) {
        return pendingRooms.contains(roomId) || runningRooms.contains(roomId);
    }

    boolean awaitRoomQuiet(String roomId, long timeout, TimeUnit unit) throws InterruptedException {
        long deadlineNanos = System.nanoTime() + unit.toNanos(timeout);
        synchronized (stateMonitor) {
            while (hasPendingOrRunning(roomId)) {
                long rem = deadlineNanos - System.nanoTime();
                if (rem <= 0L) return false;
                stateMonitor.wait(rem / 1_000_000L, (int) (rem % 1_000_000L));
            }
            return true;
        }
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
        pendingRooms.clear();
        runningRooms.clear();
        synchronized (stateMonitor) {
            stateMonitor.notifyAll();
        }
    }
}

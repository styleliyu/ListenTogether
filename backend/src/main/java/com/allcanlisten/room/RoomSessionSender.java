package com.allcanlisten.room;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

/**
 * Per-connection serial, bounded, lock-free WebSocket outbound sender (06c C1).
 *
 * Guarantees:
 * - At most one in-flight sendMessage per WebSocketSession, strictly FIFO across
 *   handshake, initial snapshot, direct replies, heartbeats, and room events.
 * - Separate tracking of enqueuedSeq vs deliveredSeq so duplicate hints do not
 *   re-enqueue in-flight/queued events and failed writes never advance deliveredSeq.
 * - Bounded per-connection and process-wide pending frame count & byte budgets,
 *   bounded writer thread pool with AbortPolicy (never CallerRuns on command thread),
 *   and per-send timeout watchdog that reclaims budgets, detaches subscription,
 *   interrupts stuck writers, and closes transports outside room locks.
 */
@Component
class RoomSessionSender {
    private static final Logger log = LoggerFactory.getLogger(RoomSessionSender.class);

    static final CloseStatus CLOSE_SLOW_CONSUMER = new CloseStatus(4008, "SLOW_CONSUMER_OVERLOAD");
    static final CloseStatus CLOSE_SEND_TIMEOUT = new CloseStatus(4008, "SEND_TIMEOUT");
    static final CloseStatus CLOSE_DISPATCHER_SATURATED = new CloseStatus(4008, "DISPATCHER_OVERLOAD");

    private static final int MAX_FRAMES_PER_FAIR_SLICE = 8;

    private static final ScheduledExecutorService SHARED_WATCHDOG = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "acl-ws-send-watchdog");
        t.setDaemon(true);
        return t;
    });

    enum EnqueueOutcome {
        ENQUEUED,
        ALREADY_ENQUEUED,
        OVERFLOW,
        SATURATED,
        CLOSED
    }

    record CloseAction(WebSocketSession session, CloseStatus status) {}
    private record PendingClose(WebSocketSession session, CloseStatus status, CompletableFuture<Void> done) {}

    private static final class OutboundFrame {
        final TextMessage message;
        final int byteSize;
        final CloseStatus closeAfter;
        long deliveredSeqOnSuccess;

        OutboundFrame(TextMessage message, int byteSize, long deliveredSeqOnSuccess, CloseStatus closeAfter) {
            this.message = message;
            this.byteSize = byteSize;
            this.deliveredSeqOnSuccess = deliveredSeqOnSuccess;
            this.closeAfter = closeAfter;
        }
    }

    private final class SessionMailbox {
        final WebSocketSession session;
        final Deque<OutboundFrame> queue = new ArrayDeque<>();
        String roomId;
        Runnable onTerminated;
        int queuedBytes = 0;
        boolean scheduled = false;
        boolean drainingToClose = false;
        boolean resyncing = false;
        int resyncFailures = 0;
        boolean terminated = false;

        OutboundFrame inFlight = null;
        boolean inFlightAccounted = false;
        boolean inFlightTimedOut = false;
        Thread inFlightThread = null;
        long inFlightEpoch = 0L;
        long inFlightTrailingNoopSeq = 0L;

        long enqueuedSeq = 0L;
        long deliveredSeq = 0L;
        boolean closePending = false;

        SessionMailbox(WebSocketSession session) {
            this.session = session;
        }

        int totalPendingMessagesLocked() {
            return queue.size() + (inFlightAccounted ? 1 : 0);
        }

        int totalPendingBytesLocked() {
            return queuedBytes + (inFlightAccounted && inFlight != null ? inFlight.byteSize : 0);
        }

        boolean isIdleLocked() {
            return queue.isEmpty() && !scheduled && inFlight == null && !closePending;
        }
    }

    private final RoomStabilityConfig config;
    private final Map<WebSocketSession, SessionMailbox> mailboxes = new ConcurrentHashMap<>();
    private final AtomicInteger globalPendingMessages = new AtomicInteger();
    private final AtomicLong globalPendingBytes = new AtomicLong();
    private final AtomicInteger activeSendCount = new AtomicInteger();
    private final Object writerPoolLock = new Object();
    private final int baseWriterThreads;
    private final int maxStuckWriterAllowance;
    private int stuckWriterCount = 0;
    private final ThreadPoolExecutor writerExecutor;
    private final int closeThreads;
    private final int maxPendingCloses;
    private final ConcurrentLinkedQueue<PendingClose> pendingCloses = new ConcurrentLinkedQueue<>();
    private final AtomicInteger pendingCloseCount = new AtomicInteger();
    private final Set<WebSocketSession> queuedCloseSessions = ConcurrentHashMap.newKeySet();
    private final AtomicInteger activeCloseWorkers = new AtomicInteger();
    private final ThreadPoolExecutor closeExecutor;

    @Autowired
    RoomSessionSender(RoomStabilityConfig config) {
        this.config = config;
        this.baseWriterThreads = config.wsWriterThreads();
        this.maxStuckWriterAllowance = Math.max(2, Math.min(8, this.baseWriterThreads * 2));
        this.writerExecutor = new ThreadPoolExecutor(
                this.baseWriterThreads,
                this.baseWriterThreads,
                10L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(config.wsWriterQueueCapacity()),
                daemonFactory("acl-ws-writer-"),
                new ThreadPoolExecutor.AbortPolicy());
        this.writerExecutor.allowCoreThreadTimeOut(true);

        this.closeThreads = Math.min(2, Math.max(1, config.wsWriterThreads()));
        this.maxPendingCloses = Math.max(4096, config.wsMaxGlobalPendingMessages());
        this.closeExecutor = new ThreadPoolExecutor(
                this.closeThreads,
                this.closeThreads,
                10L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(Math.max(64, this.closeThreads * 4)),
                daemonFactory("acl-ws-closer-"),
                new ThreadPoolExecutor.AbortPolicy());
        this.closeExecutor.allowCoreThreadTimeOut(true);
    }

    static RoomSessionSender withDefaults() {
        return new RoomSessionSender(RoomStabilityConfig.defaults());
    }

    private static ThreadFactory daemonFactory(String prefix) {
        AtomicInteger seq = new AtomicInteger(1);
        return r -> {
            Thread t = new Thread(r, prefix + seq.getAndIncrement());
            t.setDaemon(true);
            return t;
        };
    }

    RoomStabilityConfig config() {
        return config;
    }

    void bindRoom(WebSocketSession session, String roomId, Runnable onTerminated) {
        SessionMailbox box = mailboxFor(session);
        synchronized (box) {
            box.roomId = roomId;
            box.onTerminated = onTerminated;
        }
    }

    EnqueueOutcome enqueueDirect(WebSocketSession session, TextMessage message) {
        SessionMailbox box = mailboxFor(session);
        int bytes = utf8ByteSize(message);
        OutboundFrame frame = new OutboundFrame(message, bytes, 0L, null);
        return enqueueFrames(box, List.of(frame), -1L, false, false);
    }

    EnqueueOutcome enqueueSnapshot(
            WebSocketSession session, String roomId, long watermarkSeq,
            List<TextMessage> frames, Runnable onTerminated) {
        SessionMailbox box = mailboxFor(session);
        List<OutboundFrame> outbound = toSnapshotFrames(frames, watermarkSeq);
        synchronized (box) {
            box.roomId = roomId;
            box.onTerminated = onTerminated;
            box.resyncing = false;
            box.resyncFailures = 0;
        }
        return enqueueFrames(box, outbound, watermarkSeq, true, false);
    }

    EnqueueOutcome completeResyncSnapshot(
            WebSocketSession session, long watermarkSeq, List<TextMessage> frames) {
        SessionMailbox box = mailboxes.get(session);
        if (box == null) return EnqueueOutcome.CLOSED;
        List<OutboundFrame> outbound = toSnapshotFrames(frames, watermarkSeq);
        return enqueueFrames(box, outbound, watermarkSeq, true, true);
    }

    private List<OutboundFrame> toSnapshotFrames(List<TextMessage> frames, long watermarkSeq) {
        List<OutboundFrame> out = new ArrayList<>(frames.size());
        for (int i = 0; i < frames.size(); i++) {
            TextMessage msg = frames.get(i);
            long deliveredOnSuccess = (i == frames.size() - 1) ? watermarkSeq : 0L;
            out.add(new OutboundFrame(msg, utf8ByteSize(msg), deliveredOnSuccess, null));
        }
        return out;
    }

    EnqueueOutcome enqueueEvent(
            WebSocketSession session, long eventSeq, TextMessage message, CloseStatus closeAfter) {
        SessionMailbox box = mailboxes.get(session);
        if (box == null) return EnqueueOutcome.CLOSED;
        int bytes = utf8ByteSize(message);
        OutboundFrame frame = new OutboundFrame(message, bytes, eventSeq, closeAfter);
        return enqueueFrames(box, List.of(frame), eventSeq, false, false);
    }

    void advanceNoopSeq(WebSocketSession session, long eventSeq) {
        SessionMailbox box = mailboxes.get(session);
        if (box == null) return;
        synchronized (box) {
            if (box.terminated || box.resyncing || box.enqueuedSeq >= eventSeq) return;
            box.enqueuedSeq = eventSeq;
            if (!box.queue.isEmpty()) {
                OutboundFrame tail = box.queue.peekLast();
                if (eventSeq > tail.deliveredSeqOnSuccess) {
                    tail.deliveredSeqOnSuccess = eventSeq;
                }
            } else if (box.inFlight != null) {
                if (eventSeq > box.inFlightTrailingNoopSeq) {
                    box.inFlightTrailingNoopSeq = eventSeq;
                }
            } else if (eventSeq > box.deliveredSeq) {
                box.deliveredSeq = eventSeq;
            }
        }
    }

    /**
     * Isolates a subscription entering gap recovery: marks it resyncing and drops
     * all unsent queued business frames immediately so stale frames cannot interleave
     * with or overwrite the incoming snapshot.
     */
    void beginResync(WebSocketSession session) {
        SessionMailbox box = mailboxes.get(session);
        if (box == null) return;
        synchronized (box) {
            if (box.terminated || box.drainingToClose) return;
            box.resyncing = true;
            clearQueuedFramesLocked(box);
        }
    }

    /**
     * Clears resyncing state after a transient snapshot-read failure so the subscription
     * remains eligible for bounded retry on subsequent reconciliation turns, and returns
     * the updated consecutive failure count.
     */
    int abortResyncAndIncrementFailure(WebSocketSession session) {
        SessionMailbox box = mailboxes.get(session);
        if (box == null) return Integer.MAX_VALUE;
        synchronized (box) {
            if (box.terminated || box.drainingToClose) return Integer.MAX_VALUE;
            box.resyncing = false;
            box.resyncFailures++;
            box.notifyAll();
            return box.resyncFailures;
        }
    }

    int resyncFailureCount(WebSocketSession session) {
        SessionMailbox box = mailboxes.get(session);
        if (box == null) return 0;
        synchronized (box) {
            return box.resyncFailures;
        }
    }

    /**
     * Immediately marks the mailbox terminated, releases queued and in-flight budget
     * counters, interrupts any stuck writer thread for this session, and returns a
     * CloseAction to execute outside room locks.
     */
    CloseAction detachAndTerminate(WebSocketSession session, CloseStatus status) {
        SessionMailbox box = mailboxes.get(session);
        if (box == null) {
            return session.isOpen() ? new CloseAction(session, status) : null;
        }
        CloseAction action;
        synchronized (box) {
            action = terminateLocked(box, status);
            if (action != null) {
                box.closePending = true;
            }
            box.notifyAll();
        }
        return action;
    }

    void executeCloseOutsideLock(CloseAction action, boolean awaitBriefly) {
        if (action == null) return;
        SessionMailbox box = mailboxes.get(action.session());
        if (closeExecutor.isShutdown()) {
            finishCloseMailbox(action.session(), box);
            return;
        }
        if (!queuedCloseSessions.add(action.session())) {
            return;
        }
        int queued = pendingCloseCount.incrementAndGet();
        if (queued > maxPendingCloses) {
            pendingCloseCount.decrementAndGet();
            queuedCloseSessions.remove(action.session());
            finishCloseMailbox(action.session(), box);
            log.error("WS close backlog exceeded hard cap {}; unable to enqueue close for session {}",
                    maxPendingCloses, action.session().getId());
            return;
        }
        CompletableFuture<Void> done = new CompletableFuture<>();
        pendingCloses.add(new PendingClose(action.session(), action.status(), done));
        scheduleCloseDrainer();
        if (awaitBriefly && config.wsImmediateCloseAwaitMs() > 0) {
            try {
                done.get(config.wsImmediateCloseAwaitMs(), TimeUnit.MILLISECONDS);
            } catch (Exception ignored) {
                // Bounded wait expired or interrupted; close continues asynchronously in closeExecutor.
            }
        }
    }

    private void scheduleCloseDrainer() {
        if (closeExecutor.isShutdown()) return;
        while (true) {
            int running = activeCloseWorkers.get();
            if (running >= closeThreads) {
                return;
            }
            if (activeCloseWorkers.compareAndSet(running, running + 1)) {
                try {
                    closeExecutor.execute(this::drainPendingCloses);
                } catch (RejectedExecutionException rejected) {
                    activeCloseWorkers.decrementAndGet();
                    log.warn("WS close worker rejected while scheduling drainer", rejected);
                }
                return;
            }
        }
    }

    private void drainPendingCloses() {
        try {
            PendingClose next;
            while ((next = pendingCloses.poll()) != null) {
                pendingCloseCount.decrementAndGet();
                runSingleClose(next);
            }
        } finally {
            activeCloseWorkers.decrementAndGet();
            if (!pendingCloses.isEmpty() && !closeExecutor.isShutdown()) {
                scheduleCloseDrainer();
            }
        }
    }

    private void runSingleClose(PendingClose pc) {
        try {
            closeQuietly(pc.session(), pc.status());
        } finally {
            queuedCloseSessions.remove(pc.session());
            finishCloseMailbox(pc.session(), mailboxes.get(pc.session()));
            pc.done().complete(null);
        }
    }

    private void finishCloseMailbox(WebSocketSession session, SessionMailbox box) {
        if (box == null) return;
        synchronized (box) {
            box.closePending = false;
            if (box.isIdleLocked()) {
                mailboxes.remove(session, box);
            }
            box.notifyAll();
        }
    }

    void onTransportClosed(WebSocketSession session) {
        SessionMailbox box = mailboxes.get(session);
        if (box == null) return;
        synchronized (box) {
            terminateLocked(box, CloseStatus.NORMAL);
            box.closePending = false;
            if (box.isIdleLocked()) {
                mailboxes.remove(session, box);
            }
            box.notifyAll();
        }
    }

    private EnqueueOutcome enqueueFrames(
            SessionMailbox box,
            List<OutboundFrame> frames,
            long targetSeq,
            boolean resetCursorToTarget,
            boolean completingResync) {
        int addedCount = frames.size();
        long addedBytes = 0L;
        for (OutboundFrame f : frames) {
            addedBytes += f.byteSize;
        }
        boolean hasCloseAfter = !frames.isEmpty() && frames.getLast().closeAfter != null;

        synchronized (box) {
            if (box.terminated || box.drainingToClose || !box.session.isOpen()) {
                return EnqueueOutcome.CLOSED;
            }
            if (completingResync) {
                if (!box.resyncing) {
                    return EnqueueOutcome.CLOSED;
                }
                box.resyncing = false;
                box.resyncFailures = 0;
            } else if (box.resyncing) {
                return EnqueueOutcome.CLOSED;
            }

            if (!resetCursorToTarget && targetSeq > 0 && box.enqueuedSeq >= targetSeq) {
                return EnqueueOutcome.ALREADY_ENQUEUED;
            }

            // Check per-connection bounds first
            if (box.totalPendingMessagesLocked() + addedCount > config.wsMaxPendingMessages()
                    || (long) box.totalPendingBytesLocked() + addedBytes > config.wsMaxPendingBytes()) {
                return EnqueueOutcome.OVERFLOW;
            }

            // Reserve global budgets atomically (rollback if either global limit exceeded)
            if (!tryReserveGlobalBudget(addedCount, addedBytes)) {
                return EnqueueOutcome.OVERFLOW;
            }

            for (OutboundFrame f : frames) {
                box.queue.addLast(f);
                box.queuedBytes += f.byteSize;
            }
            if (resetCursorToTarget) {
                box.enqueuedSeq = targetSeq;
            } else if (targetSeq > 0) {
                box.enqueuedSeq = targetSeq;
            }
            if (hasCloseAfter) {
                box.drainingToClose = true;
            }

            if (!box.scheduled) {
                box.scheduled = true;
                try {
                    writerExecutor.execute(() -> drainLoop(box));
                } catch (RejectedExecutionException saturated) {
                    box.scheduled = false;
                    // Roll back the frames we just added before returning SATURATED
                    for (int i = 0; i < addedCount; i++) {
                        OutboundFrame removed = box.queue.pollLast();
                        if (removed != null) {
                            box.queuedBytes -= removed.byteSize;
                        }
                    }
                    releaseGlobalBudget(addedCount, addedBytes);
                    if (hasCloseAfter) {
                        box.drainingToClose = false;
                    }
                    box.notifyAll();
                    return EnqueueOutcome.SATURATED;
                }
            }
            return EnqueueOutcome.ENQUEUED;
        }
    }

    private void drainLoop(SessionMailbox box) {
        int sliceCount = 0;
        try {
            while (true) {
                OutboundFrame frame;
                long sendEpoch;
                synchronized (box) {
                    if (box.terminated || box.queue.isEmpty()) {
                        box.scheduled = false;
                        if (box.terminated && box.isIdleLocked()) {
                            mailboxes.remove(box.session, box);
                        }
                        box.notifyAll();
                        return;
                    }
                    if (sliceCount >= MAX_FRAMES_PER_FAIR_SLICE && !writerExecutor.getQueue().isEmpty()) {
                        // Yield fairly to waiting connections if another task is queued.
                        try {
                            writerExecutor.execute(() -> drainLoop(box));
                            return;
                        } catch (RejectedExecutionException ignored) {
                            // Continue draining on the already-owned worker thread rather than dropping a live slice.
                        }
                    }
                    frame = box.queue.pollFirst();
                    box.queuedBytes -= frame.byteSize;
                    box.inFlight = frame;
                    box.inFlightAccounted = true;
                    box.inFlightTimedOut = false;
                    box.inFlightThread = Thread.currentThread();
                    box.inFlightTrailingNoopSeq = 0L;
                    sendEpoch = ++box.inFlightEpoch;
                }

                activeSendCount.incrementAndGet();
                ScheduledFuture<?> timeoutFuture = SHARED_WATCHDOG.schedule(
                        () -> onSendTimeout(box, sendEpoch),
                        config.wsSendTimeoutMs(),
                        TimeUnit.MILLISECONDS);
                boolean sendOk = false;
                try {
                    if (!box.session.isOpen()) {
                        throw new IOException("WebSocketSession already closed");
                    }
                    box.session.sendMessage(frame.message);
                    sendOk = true;
                } catch (Throwable ex) {
                    sendOk = false;
                } finally {
                    timeoutFuture.cancel(false);
                    activeSendCount.decrementAndGet();
                }

                CloseAction postClose = null;
                Runnable terminatedCallback = null;
                boolean stopDraining = false;

                synchronized (box) {
                    // Release in-flight budget if watchdog hasn't already reclaimed it
                    if (box.inFlightAccounted) {
                        box.inFlightAccounted = false;
                        releaseGlobalBudget(1, frame.byteSize);
                    }
                    if (box.inFlightTimedOut) {
                        box.inFlightTimedOut = false;
                        releaseStuckWriterLocked();
                    }
                    box.inFlight = null;
                    box.inFlightThread = null;

                    if (!sendOk || box.terminated) {
                        if (!box.terminated) {
                            postClose = terminateLocked(box, CloseStatus.SERVER_ERROR);
                            if (postClose != null) {
                                box.closePending = true;
                            }
                            terminatedCallback = box.onTerminated;
                        }
                        box.scheduled = false;
                        if (box.terminated && box.isIdleLocked()) {
                            mailboxes.remove(box.session, box);
                        }
                        box.notifyAll();
                        stopDraining = true;
                    } else {
                        long advanceTo = Math.max(frame.deliveredSeqOnSuccess, box.inFlightTrailingNoopSeq);
                        if (advanceTo > box.deliveredSeq) {
                            box.deliveredSeq = advanceTo;
                        }
                        if (frame.closeAfter != null) {
                            postClose = terminateLocked(box, frame.closeAfter);
                            if (postClose != null) {
                                box.closePending = true;
                            }
                            terminatedCallback = box.onTerminated;
                            box.scheduled = false;
                            if (box.terminated && box.isIdleLocked()) {
                                mailboxes.remove(box.session, box);
                            }
                            box.notifyAll();
                            stopDraining = true;
                        }
                    }
                }
                // Clear interrupt flag AFTER inFlightThread was nulled under box lock so watchdog cannot re-interrupt us.
                Thread.interrupted();

                if (terminatedCallback != null) {
                    safeRun(terminatedCallback);
                }
                if (postClose != null) {
                    executeCloseOutsideLock(postClose, false);
                }
                if (stopDraining) {
                    return;
                }
                sliceCount++;
            }
        } catch (Throwable unexpected) {
            CloseAction postClose = null;
            Runnable terminatedCallback = null;
            synchronized (box) {
                if (box.inFlightAccounted && box.inFlight != null) {
                    box.inFlightAccounted = false;
                    releaseGlobalBudget(1, box.inFlight.byteSize);
                }
                if (box.inFlightTimedOut) {
                    box.inFlightTimedOut = false;
                    releaseStuckWriterLocked();
                }
                box.inFlight = null;
                box.inFlightThread = null;
                if (!box.terminated) {
                    postClose = terminateLocked(box, CloseStatus.SERVER_ERROR);
                    if (postClose != null) {
                        box.closePending = true;
                    }
                    terminatedCallback = box.onTerminated;
                }
                box.scheduled = false;
                if (box.terminated && box.isIdleLocked()) {
                    mailboxes.remove(box.session, box);
                }
                box.notifyAll();
            }
            Thread.interrupted();
            if (terminatedCallback != null) safeRun(terminatedCallback);
            if (postClose != null) executeCloseOutsideLock(postClose, false);
        }
    }

    private void onSendTimeout(SessionMailbox box, long expectedEpoch) {
        CloseAction postClose;
        Runnable terminatedCallback;
        synchronized (box) {
            if (box.terminated || box.inFlight == null || box.inFlightEpoch != expectedEpoch) {
                return;
            }
            if (box.inFlightThread != null && !box.inFlightTimedOut) {
                box.inFlightTimedOut = true;
                recordStuckWriterLocked();
            }
            postClose = terminateLocked(box, CLOSE_SEND_TIMEOUT);
            if (postClose != null) {
                box.closePending = true;
            }
            terminatedCallback = box.onTerminated;
            box.notifyAll();
        }
        if (terminatedCallback != null) {
            safeRun(terminatedCallback);
        }
        if (postClose != null) {
            executeCloseOutsideLock(postClose, false);
        }
    }

    private void recordStuckWriterLocked() {
        synchronized (writerPoolLock) {
            stuckWriterCount++;
            rebalanceWriterPoolLocked();
        }
    }

    private void releaseStuckWriterLocked() {
        synchronized (writerPoolLock) {
            if (stuckWriterCount > 0) {
                stuckWriterCount--;
            }
            rebalanceWriterPoolLocked();
        }
    }

    private void rebalanceWriterPoolLocked() {
        if (writerExecutor.isShutdown()) return;
        int target = baseWriterThreads + Math.min(stuckWriterCount, maxStuckWriterAllowance);
        int currentMax = writerExecutor.getMaximumPoolSize();
        if (target > currentMax) {
            writerExecutor.setMaximumPoolSize(target);
            writerExecutor.setCorePoolSize(target);
        } else if (target < currentMax) {
            writerExecutor.setCorePoolSize(target);
            writerExecutor.setMaximumPoolSize(target);
        }
    }

    /**
     * Marks mailbox terminated, clears pending frames and releases global budgets immediately,
     * and interrupts any currently in-flight writer thread while holding the mailbox lock so
     * the interrupt cannot leak onto a subsequent task on that worker thread.
     */
    private CloseAction terminateLocked(SessionMailbox box, CloseStatus status) {
        if (box.terminated) {
            return null;
        }
        box.terminated = true;
        box.resyncing = false;
        clearQueuedFramesLocked(box);
        if (box.inFlightAccounted && box.inFlight != null) {
            box.inFlightAccounted = false;
            releaseGlobalBudget(1, box.inFlight.byteSize);
        }
        if (box.inFlightThread != null) {
            box.inFlightThread.interrupt();
        }
        return new CloseAction(box.session, status);
    }

    private void clearQueuedFramesLocked(SessionMailbox box) {
        int droppedCount = box.queue.size();
        int droppedBytes = box.queuedBytes;
        box.queue.clear();
        box.queuedBytes = 0;
        if (droppedCount > 0 || droppedBytes > 0) {
            releaseGlobalBudget(droppedCount, droppedBytes);
        }
    }

    private boolean tryReserveGlobalBudget(int count, long bytes) {
        while (true) {
            int curMsg = globalPendingMessages.get();
            if (curMsg + count > config.wsMaxGlobalPendingMessages()) {
                return false;
            }
            if (globalPendingMessages.compareAndSet(curMsg, curMsg + count)) {
                break;
            }
        }
        while (true) {
            long curBytes = globalPendingBytes.get();
            if (curBytes + bytes > config.wsMaxGlobalPendingBytes()) {
                globalPendingMessages.addAndGet(-count);
                return false;
            }
            if (globalPendingBytes.compareAndSet(curBytes, curBytes + bytes)) {
                return true;
            }
        }
    }

    private void releaseGlobalBudget(int count, long bytes) {
        if (count > 0) {
            globalPendingMessages.addAndGet(-count);
        }
        if (bytes > 0) {
            globalPendingBytes.addAndGet(-bytes);
        }
    }

    private SessionMailbox mailboxFor(WebSocketSession session) {
        return mailboxes.computeIfAbsent(session, SessionMailbox::new);
    }

    private static int utf8ByteSize(TextMessage message) {
        return message.getPayload().getBytes(StandardCharsets.UTF_8).length;
    }

    private static void safeRun(Runnable r) {
        try {
            r.run();
        } catch (RuntimeException ignored) {
            // Unsubscribe callback must not disrupt transport teardown.
        }
    }

    private static void closeQuietly(WebSocketSession session, CloseStatus status) {
        try {
            if (session.isOpen()) {
                session.close(status);
            }
        } catch (IOException | IllegalStateException ignored) {
            // A closed or broken transport cannot acknowledge the close frame.
        }
    }

    // ==================== State & Test Synchronization Helpers ====================

    long enqueuedSeq(WebSocketSession session) {
        SessionMailbox box = mailboxes.get(session);
        if (box == null) return Long.MAX_VALUE;
        synchronized (box) {
            return box.enqueuedSeq;
        }
    }

    long deliveredSeq(WebSocketSession session) {
        SessionMailbox box = mailboxes.get(session);
        if (box == null) return -1L;
        synchronized (box) {
            return box.deliveredSeq;
        }
    }

    boolean isResyncing(WebSocketSession session) {
        SessionMailbox box = mailboxes.get(session);
        if (box == null) return false;
        synchronized (box) {
            return box.resyncing;
        }
    }

    boolean isTerminated(WebSocketSession session) {
        SessionMailbox box = mailboxes.get(session);
        if (box == null) return true;
        synchronized (box) {
            return box.terminated;
        }
    }

    int pendingMessages(WebSocketSession session) {
        SessionMailbox box = mailboxes.get(session);
        if (box == null) return 0;
        synchronized (box) {
            return box.totalPendingMessagesLocked();
        }
    }

    int pendingBytes(WebSocketSession session) {
        SessionMailbox box = mailboxes.get(session);
        if (box == null) return 0;
        synchronized (box) {
            return box.totalPendingBytesLocked();
        }
    }

    int globalPendingMessages() {
        return globalPendingMessages.get();
    }

    long globalPendingBytes() {
        return globalPendingBytes.get();
    }

    int activeSendCount() {
        return activeSendCount.get();
    }

    int stuckWriterCount() {
        synchronized (writerPoolLock) {
            return stuckWriterCount;
        }
    }

    int maxWriterThreads() {
        return baseWriterThreads + maxStuckWriterAllowance;
    }

    int currentWriterPoolSize() {
        return writerExecutor.getPoolSize();
    }

    int pendingCloseCount() {
        return pendingCloseCount.get();
    }

    int trackedMailboxCount() {
        return mailboxes.size();
    }

    boolean awaitSessionIdle(WebSocketSession session, long timeout, TimeUnit unit) throws InterruptedException {
        SessionMailbox box = mailboxes.get(session);
        if (box == null) return true;
        long deadlineNanos = System.nanoTime() + unit.toNanos(timeout);
        synchronized (box) {
            while (!box.isIdleLocked()) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) return false;
                long millis = remainingNanos / 1_000_000L;
                int nanos = (int) (remainingNanos % 1_000_000L);
                box.wait(millis, nanos);
            }
            return true;
        }
    }

    boolean awaitRoomIdle(String roomId, long timeout, TimeUnit unit) throws InterruptedException {
        long deadlineNanos = System.nanoTime() + unit.toNanos(timeout);
        while (true) {
            List<SessionMailbox> matched = new ArrayList<>();
            for (SessionMailbox box : mailboxes.values()) {
                synchronized (box) {
                    if (roomId.equals(box.roomId) && !box.isIdleLocked()) {
                        matched.add(box);
                    }
                }
            }
            if (matched.isEmpty()) return true;
            for (SessionMailbox box : matched) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) return false;
                synchronized (box) {
                    while (!box.isIdleLocked()) {
                        long rem = deadlineNanos - System.nanoTime();
                        if (rem <= 0L) return false;
                        box.wait(rem / 1_000_000L, (int) (rem % 1_000_000L));
                    }
                }
            }
        }
    }

    @PreDestroy
    void shutdown() {
        writerExecutor.shutdownNow();
        closeExecutor.shutdownNow();
        PendingClose pc;
        while ((pc = pendingCloses.poll()) != null) {
            pendingCloseCount.decrementAndGet();
            queuedCloseSessions.remove(pc.session());
            finishCloseMailbox(pc.session(), mailboxes.get(pc.session()));
            pc.done().complete(null);
        }
    }
}

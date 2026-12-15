package com.allcanlisten.room;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import com.allcanlisten.catalog.SessionService;
import com.allcanlisten.catalog.SessionService.AuthenticatedUser;
import com.allcanlisten.room.RoomEventStore.EventPage;
import com.allcanlisten.room.RoomModels.RoomEventRow;
import com.allcanlisten.room.RoomSessionSender.CloseAction;
import com.allcanlisten.room.RoomSessionSender.EnqueueOutcome;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@Component
class RoomChannel extends TextWebSocketHandler {
    private static final Logger log = LoggerFactory.getLogger(RoomChannel.class);
    private static final String ATTR_SUB = "subscription";
    static final int MAX_RESYNC_FAILURES = 3;
    static final CloseStatus CLOSE_RESYNC_FAILED = new CloseStatus(4008, "RESYNC_FAILED");

    private record Subscription(String roomId, String clientId, long memberGeneration, String userId, String sessionHash) {}
    private record ResyncTarget(WebSocketSession session, Subscription subscription) {}
    private record PageApplyResult(boolean roomClosedAll, boolean progressedAny, boolean progressedNonResync) {}

    private final RoomService rooms;
    private final RoomMediaService media;
    private final RoomEventStore eventStore;
    private final RoomEventPublisher publisher;
    private final JsonMapper json;
    private final SessionService sessions;
    private final RoomSessionSender sender;
    private final RoomCatchUpScheduler catchUpScheduler;
    private final Map<String, Set<WebSocketSession>> subscribers = new ConcurrentHashMap<>();
    private final Map<String, Integer> subscribingRooms = new ConcurrentHashMap<>();
    private final Map<String, Long> stagedRemoteHints = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> activeResyncs = new ConcurrentHashMap<>();
    private final Object[] gates = Stream.generate(Object::new).limit(256).toArray();

    RoomChannel(
            RoomService rooms,
            RoomMediaService media,
            RoomEventStore eventStore,
            RoomEventPublisher publisher,
            JsonMapper json) {
        this(rooms, media, eventStore, publisher, json, null, RoomSessionSender.withDefaults());
    }

    RoomChannel(
            RoomService rooms,
            RoomMediaService media,
            RoomEventStore eventStore,
            RoomEventPublisher publisher,
            JsonMapper json,
            SessionService sessions) {
        this(rooms, media, eventStore, publisher, json, sessions, RoomSessionSender.withDefaults());
    }

    RoomChannel(
            RoomService rooms,
            RoomMediaService media,
            RoomEventStore eventStore,
            RoomEventPublisher publisher,
            JsonMapper json,
            SessionService sessions,
            RoomSessionSender sender) {
        this(rooms, media, eventStore, publisher, json, sessions, sender,
                RoomCatchUpScheduler.withConfig(sender.config()));
    }

    @Autowired
    RoomChannel(
            RoomService rooms,
            RoomMediaService media,
            RoomEventStore eventStore,
            RoomEventPublisher publisher,
            JsonMapper json,
            SessionService sessions,
            RoomSessionSender sender,
            RoomCatchUpScheduler catchUpScheduler) {
        this.rooms = rooms;
        this.media = media;
        this.eventStore = eventStore;
        this.publisher = publisher;
        this.json = json;
        this.sessions = sessions;
        this.sender = sender;
        this.catchUpScheduler = catchUpScheduler;
    }

    private Object gate(String roomId) {
        return gates[Math.floorMod(roomId.hashCode(), gates.length)];
    }

    RoomSessionSender sender() {
        return sender;
    }

    int subscriberCount(String roomId) {
        Set<WebSocketSession> local = subscribers.get(roomId);
        return local == null ? 0 : local.size();
    }

    boolean awaitIdle(String roomId, long timeout, TimeUnit unit) throws InterruptedException {
        long deadlineNanos = System.nanoTime() + unit.toNanos(timeout);
        while (true) {
            long remNanos = deadlineNanos - System.nanoTime();
            if (remNanos <= 0L) return false;
            if (!catchUpScheduler.awaitRoomQuiet(roomId, remNanos, TimeUnit.NANOSECONDS)) return false;

            remNanos = deadlineNanos - System.nanoTime();
            if (remNanos <= 0L) return false;
            if (!sender.awaitRoomIdle(roomId, remNanos, TimeUnit.NANOSECONDS)) return false;

            AtomicInteger resyncCounter = activeResyncs.get(roomId);
            boolean resyncBusy = resyncCounter != null && resyncCounter.get() > 0;
            if (!catchUpScheduler.hasPendingOrRunning(roomId) && !resyncBusy) {
                return true;
            }
            if (resyncBusy) {
                synchronized (activeResyncs) {
                    remNanos = deadlineNanos - System.nanoTime();
                    if (remNanos <= 0L) return false;
                    long waitMs = Math.max(1L, Math.min(20L, TimeUnit.NANOSECONDS.toMillis(remNanos)));
                    activeResyncs.wait(waitMs);
                }
            }
        }
    }

    void shutdown() {
        catchUpScheduler.shutdown();
        sender.shutdown();
    }

    RoomService.Result execute(RoomCommand cmd) {
        return execute(cmd, null);
    }

    RoomService.Result execute(RoomCommand cmd, AuthenticatedUser authUser) {
        if ("CREATE".equals(cmd.operateType()) || !cmd.hasRoom()) return rooms.execute(cmd, authUser);
        RoomService.Result result;
        synchronized (gate(cmd.roomId())) {
            result = rooms.execute(cmd, authUser);
        }
        if (result.latestSeq() > 0) {
            catchUpRoom(cmd.roomId());
            publisher.publishHint(cmd.roomId(), result.latestSeq());
        }
        return result;
    }

    void afterExternalCommit(String roomId, long latestSeq) {
        if (latestSeq <= 0) return;
        catchUpRoom(roomId);
        publisher.publishHint(roomId, latestSeq);
    }

    void onRemoteHint(String roomId, long remoteSeq) {
        if (subscribingRooms.containsKey(roomId)) {
            stagedRemoteHints.merge(roomId, remoteSeq, Math::max);
        }
        Set<WebSocketSession> local = subscribers.get(roomId);
        if (local == null || local.isEmpty()) return;
        if (minEnqueuedSeq(local) >= remoteSeq) return;
        catchUpRoom(roomId);
    }

    void catchUpRoom(String roomId) {
        RoomStabilityConfig cfg = sender.config();
        int pageSize = cfg.catchUpPageSize();
        int maxPages = cfg.catchUpMaxPagesPerTurn();
        long maxTurnNanos = TimeUnit.MILLISECONDS.toNanos(cfg.catchUpMaxTurnMs());
        long turnStartNanos = System.nanoTime();
        int pagesProcessed = 0;

        Set<WebSocketSession> failedResyncThisTurn = new HashSet<>();

        while (true) {
            long minSeq;
            synchronized (gate(roomId)) {
                Set<WebSocketSession> local = subscribers.get(roomId);
                if (local == null || local.isEmpty()) return;
                minSeq = minEnqueuedSeq(local, failedResyncThisTurn);
            }
            if (minSeq == Long.MAX_VALUE) return;

            EventPage page = eventStore.fetchPageAfter(roomId, minSeq, pageSize);
            if (!page.roomFound()) return;
            if (page.events().isEmpty() && page.roomWatermarkSeq() <= minSeq) return;

            List<CloseAction> closeActions = new ArrayList<>();
            List<ResyncTarget> resyncTargets = new ArrayList<>();
            PageApplyResult applyResult;
            synchronized (gate(roomId)) {
                applyResult = applyPageLocked(roomId, page, pageSize, failedResyncThisTurn, closeActions, resyncTargets);
            }

            executeClosesOutsideLock(closeActions, true);
            boolean resyncedAny = false;
            if (!resyncTargets.isEmpty()) {
                AtomicInteger counter = activeResyncs.computeIfAbsent(roomId, k -> new AtomicInteger());
                counter.addAndGet(resyncTargets.size());
                try {
                    for (ResyncTarget target : resyncTargets) {
                        try {
                            if (resyncGappedSubscriber(target)) {
                                resyncedAny = true;
                            }
                        } catch (RuntimeException ex) {
                            failedResyncThisTurn.add(target.session());
                            handleResyncFailure(target, ex);
                        }
                    }
                } finally {
                    if (counter.addAndGet(-resyncTargets.size()) <= 0) {
                        activeResyncs.remove(roomId, counter);
                    }
                    synchronized (activeResyncs) {
                        activeResyncs.notifyAll();
                    }
                }
            }

            if (applyResult.roomClosedAll()) {
                return;
            }

            boolean moreBacklog = resyncedAny || hasRemainingBacklog(roomId, page.roomWatermarkSeq(), failedResyncThisTurn);
            if (!moreBacklog) {
                return;
            }
            if (!applyResult.progressedNonResync() && !resyncedAny) {
                return;
            }

            pagesProcessed++;
            if (pagesProcessed >= maxPages || (System.nanoTime() - turnStartNanos) >= maxTurnNanos) {
                catchUpScheduler.scheduleContinuation(roomId, () -> catchUpRoom(roomId));
                return;
            }
        }
    }

    @Scheduled(fixedDelayString = "${app.sync.reconcile-interval-ms:1000}")
    void reconcileActiveRooms() {
        for (String roomId : subscribers.keySet()) {
            catchUpRoom(roomId);
        }
    }

    private PageApplyResult applyPageLocked(
            String roomId,
            EventPage page,
            int pageSize,
            Set<WebSocketSession> skipSessions,
            List<CloseAction> closeActions,
            List<ResyncTarget> resyncTargets) {
        Set<WebSocketSession> current = subscribers.get(roomId);
        if (current == null || current.isEmpty()) {
            return new PageApplyResult(false, false, false);
        }

        List<WebSocketSession> candidates = new ArrayList<>(current.size());
        for (WebSocketSession s : current) {
            if (!s.isOpen() || sender.isTerminated(s)) {
                unsubscribe(roomId, s);
                continue;
            }
            if (sender.isResyncing(s) || skipSessions.contains(s)) continue;
            candidates.add(s);
        }
        if (candidates.isEmpty()) {
            return new PageApplyResult(false, false, false);
        }

        boolean progressedAny = false;
        boolean progressedNonResync = false;
        Set<WebSocketSession> excluded = new HashSet<>();

        if (page.events().isEmpty()) {
            // Watermark is higher than cursor yet no rows exist in room_events -> missing history gap!
            for (WebSocketSession s : candidates) {
                if (sender.enqueuedSeq(s) < page.roomWatermarkSeq()) {
                    queueResyncLocked(roomId, s, excluded, resyncTargets);
                    progressedAny = true;
                }
            }
            return new PageApplyResult(false, progressedAny, false);
        }

        for (RoomEventRow row : page.events()) {
            // 1. Detect head/middle gaps per subscriber before applying this row (never jump cursor across a gap)
            for (WebSocketSession s : candidates) {
                if (excluded.contains(s)) continue;
                long cursor = sender.enqueuedSeq(s);
                if (cursor >= row.seq()) continue;
                if (row.seq() > cursor + 1) {
                    queueResyncLocked(roomId, s, excluded, resyncTargets);
                    progressedAny = true;
                }
            }

            // 2. Apply generation-scoped close control signal before broadcasting payload
            if (row.closeClientId() != null) {
                for (WebSocketSession s : candidates) {
                    if (excluded.contains(s)) continue;
                    Subscription sub = subscriptionOf(s);
                    if (sub == null || !sub.clientId().equals(row.closeClientId())) continue;
                    if (sender.enqueuedSeq(s) >= row.seq()) continue;
                    if (row.closeMemberGeneration() != null && sub.memberGeneration() > row.closeMemberGeneration()) {
                        continue;
                    }
                    unsubscribe(roomId, s);
                    CloseAction ca = sender.detachAndTerminate(s, CloseStatus.NORMAL);
                    if (ca != null) closeActions.add(ca);
                    excluded.add(s);
                    progressedAny = true;
                    progressedNonResync = true;
                }
            }

            // 3. Deliver payload / closeAll / advance noop cursor for surviving continuous subscribers
            boolean hasPayload = row.payload() != null && !row.payload().isEmpty();
            TextMessage msg = hasPayload ? new TextMessage(row.payload()) : null;
            CloseStatus closeAfter = row.closeAll() ? CloseStatus.NORMAL : null;

            for (WebSocketSession s : candidates) {
                if (excluded.contains(s)) continue;
                if (!s.isOpen() || sender.isTerminated(s)) {
                    unsubscribe(roomId, s);
                    excluded.add(s);
                    continue;
                }
                if (sender.enqueuedSeq(s) >= row.seq()) continue;

                if (hasPayload) {
                    EnqueueOutcome outcome = sender.enqueueEvent(s, row.seq(), msg, closeAfter);
                    if (outcome == EnqueueOutcome.ENQUEUED) {
                        progressedAny = true;
                        progressedNonResync = true;
                        if (closeAfter != null) {
                            unsubscribe(roomId, s);
                            excluded.add(s);
                        }
                    } else if (outcome == EnqueueOutcome.OVERFLOW
                            || outcome == EnqueueOutcome.SATURATED
                            || outcome == EnqueueOutcome.CLOSED) {
                        unsubscribe(roomId, s);
                        CloseAction ca = sender.detachAndTerminate(s, closeStatusForFailure(outcome, closeAfter));
                        if (ca != null) closeActions.add(ca);
                        excluded.add(s);
                        progressedAny = true;
                        progressedNonResync = true;
                    }
                } else if (row.closeAll()) {
                    unsubscribe(roomId, s);
                    CloseAction ca = sender.detachAndTerminate(s, CloseStatus.NORMAL);
                    if (ca != null) closeActions.add(ca);
                    excluded.add(s);
                    progressedAny = true;
                    progressedNonResync = true;
                } else {
                    sender.advanceNoopSeq(s, row.seq());
                    progressedAny = true;
                    progressedNonResync = true;
                }
            }

            if (row.closeAll()) {
                for (WebSocketSession s : new ArrayList<>(current)) {
                    CloseAction ca = sender.detachAndTerminate(s, CloseStatus.NORMAL);
                    if (ca != null) closeActions.add(ca);
                    excluded.add(s);
                }
                resyncTargets.clear();
                subscribers.remove(roomId);
                return new PageApplyResult(true, true, true);
            }
        }

        // 4. Tail-gap check: DB returned fewer than pageSize rows (exhausted rows <= watermark),
        //    yet a subscriber's cursor is still below watermark -> tail event(s) are missing!
        if (page.events().size() < pageSize) {
            for (WebSocketSession s : candidates) {
                if (excluded.contains(s)) continue;
                if (!s.isOpen() || sender.isTerminated(s)) continue;
                if (sender.enqueuedSeq(s) < page.roomWatermarkSeq()) {
                    queueResyncLocked(roomId, s, excluded, resyncTargets);
                    progressedAny = true;
                }
            }
        }

        return new PageApplyResult(false, progressedAny, progressedNonResync);
    }

    private void queueResyncLocked(
            String roomId,
            WebSocketSession session,
            Set<WebSocketSession> excluded,
            List<ResyncTarget> resyncTargets) {
        Subscription sub = subscriptionOf(session);
        sender.beginResync(session);
        excluded.add(session);
        if (sub != null) {
            resyncTargets.add(new ResyncTarget(session, sub));
        } else {
            unsubscribe(roomId, session);
        }
    }

    private void handleResyncFailure(ResyncTarget target, RuntimeException ex) {
        WebSocketSession session = target.session();
        Subscription sub = target.subscription();
        int failures = sender.abortResyncAndIncrementFailure(session);
        log.warn("Gap resync snapshot failed for room={} client={} attempt={}/{}",
                sub.roomId(), sub.clientId(), failures, MAX_RESYNC_FAILURES, ex);
        if (failures >= MAX_RESYNC_FAILURES) {
            closeSessionOutsideLock(session, CLOSE_RESYNC_FAILED);
        }
    }

    /**
     * Re-verifies session, membership, generation, and room state outside the room gate for a
     * gapped subscriber. Invalidated subscriptions are closed without receiving any snapshot;
     * valid subscriptions receive a fresh consistent snapshot after old queued frames were isolated.
     */
    private boolean resyncGappedSubscriber(ResyncTarget target) {
        WebSocketSession session = target.session();
        Subscription sub = target.subscription();
        if (!session.isOpen() || sender.isTerminated(session)) {
            unsubscribe(sub.roomId(), session);
            return false;
        }
        if (sub.sessionHash() != null && sessions != null && !sessions.isSessionActive(sub.sessionHash())) {
            closeSessionOutsideLock(session, CloseStatus.POLICY_VIOLATION);
            return false;
        }
        RoomService.Snapshot snapshot = rooms.snapshot(sub.roomId(), sub.clientId());
        if (snapshot == null) {
            closeSessionOutsideLock(session, CloseStatus.POLICY_VIOLATION);
            return false;
        }
        if (snapshot.memberUserId() != null && !snapshot.memberUserId().isBlank()) {
            if (sub.userId() == null || !snapshot.memberUserId().equals(sub.userId())) {
                closeSessionOutsideLock(session, CloseStatus.POLICY_VIOLATION);
                return false;
            }
        }
        if (snapshot.memberGeneration() != sub.memberGeneration()) {
            closeSessionOutsideLock(session, CloseStatus.POLICY_VIOLATION);
            return false;
        }

        List<TextMessage> frames = buildSnapshotFrames(snapshot);
        CloseAction closeAction = null;
        boolean enqueued = false;
        synchronized (gate(sub.roomId())) {
            Set<WebSocketSession> local = subscribers.get(sub.roomId());
            if (local == null || !local.contains(session) || !session.isOpen() || sender.isTerminated(session)) {
                if (session.isOpen() && !sender.isTerminated(session)) {
                    closeAction = sender.detachAndTerminate(session, CloseStatus.NORMAL);
                }
            } else {
                EnqueueOutcome outcome = sender.completeResyncSnapshot(session, snapshot.eventSeq(), frames);
                if (outcome == EnqueueOutcome.ENQUEUED) {
                    enqueued = true;
                } else {
                    unsubscribe(sub.roomId(), session);
                    closeAction = sender.detachAndTerminate(session, closeStatusForFailure(outcome, null));
                }
            }
        }
        if (closeAction != null) {
            sender.executeCloseOutsideLock(closeAction, true);
        }
        return enqueued;
    }

    private boolean hasRemainingBacklog(String roomId, long watermarkSeq, Set<WebSocketSession> skipSessions) {
        synchronized (gate(roomId)) {
            Set<WebSocketSession> local = subscribers.get(roomId);
            if (local == null || local.isEmpty()) return false;
            long min = minEnqueuedSeq(local, skipSessions);
            return min != Long.MAX_VALUE && min < watermarkSeq;
        }
    }

    private long minEnqueuedSeq(Set<WebSocketSession> local) {
        return minEnqueuedSeq(local, Set.of());
    }

    private long minEnqueuedSeq(Set<WebSocketSession> local, Set<WebSocketSession> skipSessions) {
        long min = Long.MAX_VALUE;
        for (WebSocketSession s : local) {
            if (!s.isOpen() || sender.isTerminated(s) || sender.isResyncing(s) || skipSessions.contains(s)) continue;
            long seq = sender.enqueuedSeq(s);
            if (seq < min) min = seq;
        }
        return min;
    }

    private Subscription subscriptionOf(WebSocketSession session) {
        return session.getAttributes().get(ATTR_SUB) instanceof Subscription sub ? sub : null;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        TextMessage connected = toTextMessage(Map.of("responseType", "CONNECTED"));
        EnqueueOutcome outcome = sender.enqueueDirect(session, connected);
        if (outcome != EnqueueOutcome.ENQUEUED) {
            CloseAction ca = sender.detachAndTerminate(session, closeStatusForFailure(outcome, null));
            sender.executeCloseOutsideLock(ca, true);
        }
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        RoomCommand cmd;
        try {
            cmd = json.readValue(message.getPayload(), RoomCommand.class);
        } catch (JacksonException invalid) {
            closeSessionOutsideLock(session, CloseStatus.BAD_DATA);
            return;
        }
        if (cmd == null || !cmd.validWs()) {
            closeSessionOutsideLock(session, CloseStatus.BAD_DATA);
            return;
        }

        long publishedSeq = 0L;
        boolean needCatchUp = false;
        boolean stagedSub = false;
        CloseAction closeAction = null;

        try {
            synchronized (gate(cmd.roomId())) {
                Object bound = session.getAttributes().get(ATTR_SUB);
                if ("FIRST_SEND".equals(cmd.operateType())) {
                    if (bound != null) {
                        closeAction = sender.detachAndTerminate(session, CloseStatus.POLICY_VIOLATION);
                    } else {
                        subscribingRooms.merge(cmd.roomId(), 1, Integer::sum);
                        stagedSub = true;
                        closeAction = subscribeLocked(session, cmd);
                        needCatchUp = (closeAction == null);
                    }
                } else if (!(bound instanceof Subscription sub)
                        || !sub.roomId().equals(cmd.roomId())
                        || !sub.clientId().equals(cmd.clientId())) {
                    if (bound instanceof Subscription existingSub) {
                        unsubscribe(existingSub.roomId(), session);
                    }
                    closeAction = sender.detachAndTerminate(session, CloseStatus.POLICY_VIOLATION);
                } else if (sub.sessionHash() != null && sessions != null && !sessions.isSessionActive(sub.sessionHash())) {
                    unsubscribe(sub.roomId(), session);
                    closeAction = sender.detachAndTerminate(session, CloseStatus.POLICY_VIOLATION);
                } else if ("HEARTBEAT".equals(cmd.operateType())) {
                    if (!rooms.isActiveMember(sub.roomId(), sub.clientId(), sub.memberGeneration(), sub.userId())) {
                        unsubscribe(sub.roomId(), session);
                        closeAction = sender.detachAndTerminate(session, CloseStatus.POLICY_VIOLATION);
                    } else {
                        EnqueueOutcome outcome = sender.enqueueDirect(session, toTextMessage(Map.of("responseType", "HEARTBEAT")));
                        if (outcome != EnqueueOutcome.ENQUEUED) {
                            unsubscribe(sub.roomId(), session);
                            closeAction = sender.detachAndTerminate(session, closeStatusForFailure(outcome, null));
                        }
                    }
                } else {
                    var res = media.execute(cmd.withClientId(sub.clientId()), sub.memberGeneration(), sub.userId());
                    if (res.closeSession()) {
                        unsubscribe(sub.roomId(), session);
                        closeAction = sender.detachAndTerminate(session, CloseStatus.POLICY_VIOLATION);
                    } else {
                        if (res.replyToSender() != null) {
                            EnqueueOutcome outcome = sender.enqueueDirect(session, toTextMessage(res.replyToSender()));
                            if (outcome != EnqueueOutcome.ENQUEUED) {
                                unsubscribe(sub.roomId(), session);
                                closeAction = sender.detachAndTerminate(session, closeStatusForFailure(outcome, null));
                            }
                        }
                        if (res.latestSeq() > 0) {
                            needCatchUp = true;
                            publishedSeq = res.latestSeq();
                        }
                    }
                }
            }

            if (closeAction != null) {
                sender.executeCloseOutsideLock(closeAction, true);
            }
            if (needCatchUp) {
                catchUpRoom(cmd.roomId());
                if (stagedSub) {
                    Long stagedSeq = stagedRemoteHints.get(cmd.roomId());
                    if (stagedSeq != null && !sender.isTerminated(session) && sender.enqueuedSeq(session) < stagedSeq) {
                        catchUpRoom(cmd.roomId());
                    }
                }
            }
            if (publishedSeq > 0) {
                publisher.publishHint(cmd.roomId(), publishedSeq);
            }
        } finally {
            if (stagedSub) {
                String roomId = cmd.roomId();
                subscribingRooms.compute(roomId, (k, v) -> {
                    if (v == null || v <= 1) {
                        stagedRemoteHints.remove(roomId);
                        return null;
                    }
                    return v - 1;
                });
            }
        }
    }

    private CloseAction subscribeLocked(WebSocketSession session, RoomCommand cmd) {
        AuthenticatedUser authUser = null;
        if (cmd.sessionToken() != null && !cmd.sessionToken().isBlank()) {
            if (sessions == null) {
                return sender.detachAndTerminate(session, CloseStatus.POLICY_VIOLATION);
            }
            authUser = sessions.authenticateToken(cmd.sessionToken());
            if (authUser == null) {
                return sender.detachAndTerminate(session, CloseStatus.POLICY_VIOLATION);
            }
        }
        String effectiveClientId = authUser != null ? RoomService.resolvePrincipalClientId(authUser) : cmd.clientId();
        var snapshot = rooms.snapshot(cmd.roomId(), effectiveClientId);
        if (snapshot == null) {
            return sender.detachAndTerminate(session, CloseStatus.POLICY_VIOLATION);
        }
        if (snapshot.memberUserId() != null && !snapshot.memberUserId().isBlank()) {
            if (authUser == null || !snapshot.memberUserId().equals(authUser.userId())) {
                return sender.detachAndTerminate(session, CloseStatus.POLICY_VIOLATION);
            }
        }
        if (cmd.memberGeneration() != null && cmd.memberGeneration() > 0
                && snapshot.memberGeneration() != cmd.memberGeneration()) {
            return sender.detachAndTerminate(session, CloseStatus.POLICY_VIOLATION);
        }
        Subscription sub = new Subscription(
                cmd.roomId(), effectiveClientId, snapshot.memberGeneration(),
                authUser == null ? null : authUser.userId(),
                authUser == null ? null : authUser.sessionHash());
        List<TextMessage> snapshotFrames = buildSnapshotFrames(snapshot);
        EnqueueOutcome outcome = sender.enqueueSnapshot(
                session, sub.roomId(), snapshot.eventSeq(), snapshotFrames,
                () -> unsubscribe(sub.roomId(), session));
        if (outcome != EnqueueOutcome.ENQUEUED) {
            return sender.detachAndTerminate(session, closeStatusForFailure(outcome, null));
        }
        session.getAttributes().put(ATTR_SUB, sub);
        subscribers.compute(sub.roomId(), (key, local) -> {
            if (local == null) local = ConcurrentHashMap.newKeySet();
            if (session.isOpen() && !sender.isTerminated(session)) local.add(session);
            return local.isEmpty() ? null : local;
        });
        return null;
    }

    private List<TextMessage> buildSnapshotFrames(RoomService.Snapshot snapshot) {
        return List.of(
                toTextMessage(Map.of("responseType", "NEW_STATUS", "roomStatus", snapshot.status())),
                toTextMessage(Map.of("responseType", "CHAT_HISTORY", "chatMessages", snapshot.chatMessages())),
                toTextMessage(Map.of("responseType", "ROOM_NOTICE_HISTORY", "roomNotices", snapshot.notices())));
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        if (session.getAttributes().get(ATTR_SUB) instanceof Subscription sub) {
            unsubscribe(sub.roomId(), session);
        }
        sender.onTransportClosed(session);
    }

    private void unsubscribe(String roomId, WebSocketSession session) {
        subscribers.computeIfPresent(roomId, (key, local) -> {
            local.remove(session);
            return local.isEmpty() ? null : local;
        });
    }

    private void closeSessionOutsideLock(WebSocketSession session, CloseStatus status) {
        if (session.getAttributes().get(ATTR_SUB) instanceof Subscription sub) {
            unsubscribe(sub.roomId(), session);
        }
        CloseAction ca = sender.detachAndTerminate(session, status);
        sender.executeCloseOutsideLock(ca, true);
    }

    private void executeClosesOutsideLock(List<CloseAction> closeActions, boolean awaitBriefly) {
        for (CloseAction ca : closeActions) {
            sender.executeCloseOutsideLock(ca, awaitBriefly);
        }
    }

    private static CloseStatus closeStatusForFailure(EnqueueOutcome outcome, CloseStatus closeAfter) {
        if (closeAfter != null) return closeAfter;
        return switch (outcome) {
            case SATURATED -> RoomSessionSender.CLOSE_DISPATCHER_SATURATED;
            case OVERFLOW -> RoomSessionSender.CLOSE_SLOW_CONSUMER;
            default -> CloseStatus.SERVER_ERROR;
        };
    }

    private TextMessage toTextMessage(Object data) {
        return new TextMessage(json.writeValueAsString(data));
    }
}

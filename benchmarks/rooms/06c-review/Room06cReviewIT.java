package com.allcanlisten.room;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import tools.jackson.databind.json.JsonMapper;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@SpringBootTest(properties = {"app.dj.scheduler-enabled=false", "app.redis.enabled=false",
        "app.sync.reconcile-interval-ms=3600000", "app.agent.mode=local"})
class Room06cReviewIT {
    @Autowired RoomService rooms;
    @Autowired RoomTransactions tx;
    @Autowired RoomMemberLifecycle lifecycle;
    @Autowired RoomEventStore events;
    @Autowired RoomMediaService media;
    @Autowired RoomEventPublisher publisher;
    @Autowired JdbcClient db;
    @Autowired JsonMapper json;

    final String owner = "owner-" + UUID.randomUUID();
    final String guest = "guest-" + UUID.randomUUID();
    String id;
    RoomChannel channel;

    @AfterEach void cleanup() {
        lifecycle.resetClock();
        if (channel != null) channel.shutdown();
    }

    RoomCommand cmd(String op, String who, Map<String, ?> args) {
        var data = new HashMap<String, Object>(args);
        data.put("operateType", op);
        data.put("roomId", id);
        data.put("nickName", who);
        data.put("x-pt-local-id", who);
        data.put("x-pt-stamp", System.currentTimeMillis());
        return json.convertValue(data, RoomCommand.class);
    }

    void create() {
        id = (String) rooms.execute(cmd("CREATE", owner, Map.of("roomName","start","isPersistent",true,
                "roomData",Map.of("infoType","podcast","audioUrl","https://example.invalid/a.mp3")))).data().get("roomId");
        for (String who : new String[]{owner, guest})
            assertThat(rooms.execute(cmd("ENTER",who,Map.of())).code()).isEqualTo("0000");
    }

    WebSocketSession socket() throws Exception {
        var ws = mock(WebSocketSession.class);
        var open = new AtomicBoolean(true);
        when(ws.isOpen()).thenAnswer(i -> open.get());
        when(ws.getAttributes()).thenReturn(new ConcurrentHashMap<>());
        doAnswer(i -> { open.set(false); return null; }).when(ws).close(any(CloseStatus.class));
        return ws;
    }

    void subscribe(WebSocketSession ws, String who) throws Exception {
        channel.handleTextMessage(ws,new TextMessage(json.writeValueAsString(cmd("FIRST_SEND",who,Map.of()))));
        assertThat(channel.awaitIdle(id,5,SECONDS)).isTrue();
        assertThat(ws.isOpen()).isTrue();
    }

    void createGap() {
        long before = rooms.snapshot(id,owner).eventSeq();
        assertThat(rooms.execute(cmd("SET_ROOM_NAME",owner,Map.of("roomName","latest"))).latestSeq()).isGreaterThan(before);
        assertThat(db.sql("DELETE FROM room_events WHERE room_id=? AND seq>?").params(id,before).update()).isPositive();
    }

    @Test void transientSnapshotFailureMustRecoverOrDisconnectEveryAffectedPeer() throws Exception {
        recoverAfterGap(true);
    }

    @Test void controlBothPeersCatchUpWithoutReadFailure() throws Exception {
        recoverAfterGap(false);
    }

    void recoverAfterGap(boolean injectFailure) throws Exception {
        create();
        var reader = mock(RoomService.class);
        var failOnce = new AtomicBoolean(false);
        when(reader.snapshot(any(),any())).thenAnswer(i -> {
            if (failOnce.compareAndSet(true,false)) throw new IllegalStateException("snapshot temporarily unavailable");
            return rooms.snapshot(i.getArgument(0),i.getArgument(1));
        });
        channel = new RoomChannel(reader,media,events,publisher,json);
        var a = socket();
        var b = socket();
        subscribe(a,owner);
        subscribe(b,guest);
        createGap();
        failOnce.set(injectFailure);
        try { channel.catchUpRoom(id); }
        catch (IllegalStateException e) { assertThat(e).hasMessage("snapshot temporarily unavailable"); }
        assertThat(failOnce.get()).isFalse();
        long watermark = rooms.execute(cmd("SET_ROOM_NAME",owner,Map.of("roomName","after"))).latestSeq();
        channel.reconcileActiveRooms();
        channel.reconcileActiveRooms();
        assertThat(channel.awaitIdle(id,3,SECONDS)).isTrue();
        long stranded = java.util.stream.Stream.of(a,b)
                .filter(ws -> ws.isOpen() && channel.sender().deliveredSeq(ws)<watermark).count();
        assertThat(stranded).as("open peers still behind after successful database recovery").isZero();
    }

    @Test void deletionDuringResyncMustCloseTheResyncingPeerToo() throws Exception {
        create();
        var reader = mock(RoomService.class);
        var pause = new AtomicBoolean(false);
        var captured = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(reader.snapshot(any(),any())).thenAnswer(i -> {
            var snap = rooms.snapshot(i.getArgument(0),i.getArgument(1));
            if (pause.compareAndSet(true,false)) {
                captured.countDown();
                assertThat(release.await(8,SECONDS)).isTrue();
            }
            return snap;
        });
        channel = new RoomChannel(reader,media,events,publisher,json);
        var slow = socket();
        subscribe(slow,guest);
        createGap();
        var fast = socket();
        pause.set(true);
        try (var worker=Executors.newSingleThreadExecutor()) {
            var resync=worker.submit(() -> channel.catchUpRoom(id));
            try {
                assertThat(captured.await(4,SECONDS)).isTrue();
                channel.handleTextMessage(fast,new TextMessage(json.writeValueAsString(cmd("FIRST_SEND",owner,Map.of()))));
                assertThat(channel.sender().awaitSessionIdle(fast,3,SECONDS)).isTrue();
                var deletion=rooms.execute(cmd("DELETE_ROOM",owner,Map.of()));
                assertThat(deletion.code()).isEqualTo("0000");
                channel.afterExternalCommit(id,deletion.latestSeq());
            } finally { release.countDown(); }
            resync.get(5,SECONDS);
        }
        channel.reconcileActiveRooms();
        assertThat(channel.awaitIdle(id,3,SECONDS)).isTrue();
        assertThat(fast.isOpen()).isFalse();
        assertThat(slow.isOpen()).as("stale connection remains open after deletion").isFalse();
    }

    void now(long ms) { lifecycle.setClock(Clock.fixed(Instant.ofEpochMilli(ms),ZoneOffset.UTC)); }

    @Test void heartbeatWaitingAcrossTimeoutMustUseTheLockedTime() throws Exception {
        long t = System.currentTimeMillis();
        now(t);
        create();
        long edge = t + lifecycle.offlineTimeoutMs();
        now(edge-1);
        var worker = new AtomicReference<Thread>();
        try (var pool=Executors.newSingleThreadExecutor()) {
            var f=tx.inWriteTx(() -> {
                rooms.lockRoom(id);
                var waiting=pool.submit(() -> {
                    worker.set(Thread.currentThread());
                    return rooms.execute(cmd("HEARTBEAT",owner,Map.of()));
                });
                long deadline=System.nanoTime()+SECONDS.toNanos(3);
                while (worker.get()==null || Arrays.stream(worker.get().getStackTrace())
                        .noneMatch(e -> e.getMethodName().equals("lockRoom"))) {
                    if (System.nanoTime()>deadline) throw new AssertionError("heartbeat did not reach lock");
                    Thread.yield();
                }
                now(edge+1);
                return waiting;
            });
            assertThat(f.get(4,SECONDS).code()).isEqualTo("0000");
        }
        long refreshed=db.sql("SELECT heartbeat_at FROM room_members WHERE room_id=? AND client_id=?")
                .params(id,owner).query(Long.class).single();
        boolean stillPresent=rooms.snapshot(id,guest)!=null;
        assertThat(stillPresent).as("guest expired while waiting, owner heartbeat relative to deadline = %s ms", refreshed-edge).isFalse();
        assertThat(refreshed).isEqualTo(edge+1);
    }

    RoomSessionSender singleWriter() {
        return new RoomSessionSender(new RoomStabilityConfig(64,1048576,4096,33554432L,
                150,0,1,1,1800000,32,4,100,256));
    }

    @Test void timeoutMustRestoreWriterCapacityEvenIfTransportIgnoresInterruptAndClose() throws Exception {
        var sender=singleWriter();
        var slow=socket();
        var fast=socket();
        var release=new CountDownLatch(1);
        var sending=new CountDownLatch(1);
        var closed=new CountDownLatch(1);
        doAnswer(i -> {
            sending.countDown();
            while (release.getCount()>0) {
                try { release.await(); } catch (InterruptedException ignored) {}
            }
            return null;
        }).when(slow).sendMessage(any());
        doAnswer(i -> { closed.countDown(); return null; }).when(slow).close(any(CloseStatus.class));
        try {
            sender.enqueueDirect(slow,new TextMessage("a"));
            assertThat(sending.await(2,SECONDS)).isTrue();
            assertThat(closed.await(2,SECONDS)).isTrue();
            assertThat(sender.globalPendingMessages()).isZero();
            assertThat(sender.enqueueDirect(fast,new TextMessage("b"))).isEqualTo(RoomSessionSender.EnqueueOutcome.ENQUEUED);
            boolean recovered=sender.awaitSessionIdle(fast,1000,MILLISECONDS);
            assertThat(recovered).as("after timeout, active writers=%s, pending frames=%s",
                    sender.activeSendCount(),sender.globalPendingMessages()).isTrue();
            verify(fast).sendMessage(any());
        } finally {
            release.countDown();
            sender.awaitSessionIdle(slow,2,SECONDS);
            sender.shutdown();
        }
    }

    @Test void saturatedCloserMustNotDropLastClose() throws Exception {
        var sender=singleWriter();
        var release=new CountDownLatch(1);
        var started=new CountDownLatch(1);
        var closed=new AtomicInteger();
        var sessions=new java.util.ArrayList<WebSocketSession>();
        try {
            for(int n=0;n<66;n++){
                var ws=socket();
                sessions.add(ws);
                doAnswer(i -> {
                    started.countDown();
                    release.await(8,SECONDS);
                    closed.incrementAndGet();
                    return null;
                }).when(ws).close(any(CloseStatus.class));
                sender.bindRoom(ws,"room",()->{});
                sender.executeCloseOutsideLock(sender.detachAndTerminate(ws,RoomSessionSender.CLOSE_SLOW_CONSUMER),false);
                if(n==0) assertThat(started.await(2,SECONDS)).isTrue();
            }
            release.countDown();
            for(var ws:sessions) assertThat(sender.awaitSessionIdle(ws,3,SECONDS)).isTrue();
            assertThat(closed.get()).isEqualTo(66);
        } finally { release.countDown(); sender.shutdown(); }
    }
}

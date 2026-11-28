package dev.stargenesis.paper;

import net.kyori.adventure.text.Component;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class DesignCommandWorkerTest {
    private static final String PERMISSION = "stargenesis.design.admin";
    private final Thread owner = Thread.currentThread();
    private final BlockingQueue<Runnable> callbacks = new LinkedBlockingQueue<>();
    private final AtomicLong nanos = new AtomicLong();
    private final List<String> warnings = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final DesignCommandWorker worker = new DesignCommandWorker((sender, work, retired) -> {
        callbacks.add(work); return true;
    }, (message, failure) -> warnings.add(message), nanos::get, Duration.ofSeconds(2));

    @AfterEach void close() { assertTrue(worker.close()); assertTrue(warnings.isEmpty(), warnings.toString()); }

    @Test void consoleAuthorizationAndRepliesStayOnOwnerWhileSlowStorageKeepsAdmissionResponsive() throws Exception {
        Actor console = new Actor(false, new UUID(0, 1));
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        var outputs = new ArrayList<Integer>();
        try {
            worker.submit(console.sender, PERMISSION, 0, () -> {
                assertNotSame(owner, Thread.currentThread()); entered.countDown(); await(release); return 1;
            }, (value, failure) -> { assertNull(failure); outputs.add(value); });
            assertFalse(entered.await(50, TimeUnit.MILLISECONDS), "Storage must wait for scheduled permission check");
            tick(); assertTrue(entered.await(2, TimeUnit.SECONDS));
            for (int n = 0; n < 3; n++) worker.submit(console.sender, PERMISSION, 0, () -> 2,
                    (value, failure) -> { assertNull(failure); outputs.add(value); });
            worker.submit(console.sender, PERMISSION, 0, () -> fail("Over-quota operation ran"), (v,e) -> fail());
            assertTrue(console.messages.getLast().contains("队列繁忙"));
            release.countDown();
            tick(); // First result.
            for (int n = 0; n < 3; n++) { tick(); tick(); }
            assertEquals(List.of(1,2,2,2), outputs);
        } finally { release.countDown(); }
    }

    @Test void revocationBeforeExecutionPreventsStorageAndRevocationBeforeReplyHidesOutput() throws Exception {
        Actor actor = player(new UUID(0,2)); var ran = new AtomicBoolean();
        worker.submit(actor.sender, PERMISSION, 0, () -> { ran.set(true); return "private"; }, (v,e) -> fail());
        actor.allowed=false; tick(); tick(); assertFalse(ran.get());
        assertTrue(actor.messages.getLast().contains("permission denied"));
        actor.allowed=true; worker.messages(actor.sender, PERMISSION, new String[]{"keys"}, (args,out) -> out.accept(Component.text("private")));
        tick(); Runnable reply = take(); actor.allowed=false; reply.run();
        assertFalse(actor.messages.stream().anyMatch(line -> line.contains("private")));
    }

    @Test void deadlineIncludesAuthorizationDispatchAndLateAuthorizationCannotExecuteStorage() throws Exception {
        Actor actor = player(new UUID(0,3)); var failure = new ArrayList<RuntimeException>();
        worker.submit(actor.sender, PERMISSION, 0, () -> fail("Expired storage ran"), (v,e) -> failure.add(e));
        Runnable authorize = take(); nanos.set(PlayerRequestGate.MAX_QUEUE_NANOS); authorize.run(); tick();
        assertEquals(1,failure.size()); assertTrue(failure.getFirst().getMessage().contains("超过 30 秒"));
        authorize.run(); assertEquals(1,failure.size());
    }

    @Test void oldQuitDoesNotCancelNewConnectionAndOldReplyCannotReachIt() throws Exception {
        UUID id = new UUID(0,4); Actor old = player(id);
        worker.messages(old.sender, PERMISSION, new String[]{"keys"}, (args,out) -> out.accept(Component.text("old")));
        tick(); Runnable oldReply=take();
        Actor fresh=player(id); worker.disconnected((Player)old.sender); oldReply.run();
        worker.messages(fresh.sender, PERMISSION, new String[]{"keys"}, (args,out) -> out.accept(Component.text("fresh")));
        tick(); tick(); assertTrue(old.messages.isEmpty()); assertEquals(1,fresh.messages.size());
        assertTrue(fresh.messages.getFirst().contains("fresh"));
    }

    @Test void disconnectDuringAuthorizationDropsQueuedStorageAndReply() throws Exception {
        Actor actor=player(new UUID(0,5));
        worker.messages(actor.sender, PERMISSION,new String[]{"trust"}, (args,out) -> fail("Disconnected request ran"));
        Runnable authorize=take(); worker.disconnected((Player)actor.sender); authorize.run();
        assertTrue(worker.close()); callbacks.forEach(Runnable::run); assertTrue(actor.messages.isEmpty());
    }

    @Test void safeFailureCanRetryAndArgumentsAreAnImmutableBoundedSnapshot() throws Exception {
        Actor actor=player(new UUID(0,6)); String[] args={"inspect","original"};
        worker.messages(actor.sender, PERMISSION,args, (captured,out) -> {
            assertEquals("original",captured[1]); throw new IOException("safe refusal");
        });
        args[1]="mutated";tick();tick();assertTrue(actor.messages.getLast().contains("safe refusal"));
        worker.messages(actor.sender, PERMISSION,new String[]{"inspect"}, (captured,out) -> out.accept(Component.text("retried")));
        tick();tick();assertTrue(actor.messages.getLast().contains("retried"));
        worker.messages(actor.sender, PERMISSION,new String[]{"x".repeat(DesignCommandWorker.MAX_ARGUMENT_CHARS+1)},(captured,out) -> fail());
        assertTrue(actor.messages.getLast().contains("长度限制")); assertTrue(callbacks.isEmpty());
    }

    @Test void oversizedResponseFailsWithoutPublishingPartialRows() throws Exception {
        Actor actor=player(new UUID(0,7));
        worker.messages(actor.sender,PERMISSION,new String[]{"keys"}, (args,out) -> {
            out.accept(Component.text("sensitive-prefix"));
            out.accept(Component.text("x".repeat(DesignCommandWorker.MAX_RESPONSE_BYTES)));
        });
        tick();tick();assertEquals(1,actor.messages.size());
        assertTrue(actor.messages.getFirst().contains("响应超出长度限制"));
        assertFalse(actor.messages.getFirst().contains("sensitive-prefix"));
    }

    @Test void closeCancelsAuthorizationImmediatelyAndAllowsOnlyAlreadyAdmittedCommit() throws Exception {
        Actor actor=player(new UUID(0,8)); var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        var committed=new AtomicBoolean();var stopped=new CountDownLatch(1);
        try {
            worker.messages(actor.sender,PERMISSION,new String[]{"import"}, (args,out) -> {
                entered.countDown();await(release);committed.set(true);out.accept(Component.text("committed"));
            });
            tick();assertTrue(entered.await(2,TimeUnit.SECONDS));
            worker.messages(actor.sender,PERMISSION,new String[]{"revoke"},(args,out) -> fail("Queued shutdown write ran"));
            Thread closer=Thread.ofPlatform().start(() -> { assertTrue(worker.close()); stopped.countDown(); });
            assertFalse(stopped.await(50,TimeUnit.MILLISECONDS));release.countDown();assertTrue(stopped.await(2,TimeUnit.SECONDS));closer.join();
            callbacks.forEach(Runnable::run);assertTrue(committed.get());assertTrue(actor.messages.isEmpty());
        } finally { release.countDown(); }
    }

    @Test void closeUnblocksPendingAuthorizationWithoutWaitingForUnavailablePlayerScheduler() throws Exception {
        Actor actor=player(new UUID(0,9));
        worker.messages(actor.sender,PERMISSION,new String[]{"trust"},(args,out) -> fail("Shutdown authorization ran"));
        Runnable authorize=take(); assertTimeout(Duration.ofSeconds(1),() -> assertTrue(worker.close()));
        authorize.run();callbacks.forEach(Runnable::run);assertTrue(actor.messages.isEmpty());
    }

    @Test void caughtOutputLimitCannotPublishPartialResult() throws Exception {
        Actor actor = player(new UUID(0, 10));
        worker.messages(actor.sender, PERMISSION, new String[]{"keys"}, (args, output) -> {
            output.accept(Component.text("private-prefix"));
            try { output.accept(Component.text("x".repeat(DesignCommandWorker.MAX_RESPONSE_BYTES))); }
            catch (IllegalArgumentException expected) { /* Even a handler swallowing the exception cannot publish. */ }
        });
        tick(); tick(); assertEquals(1, actor.messages.size());
        assertTrue(actor.messages.getFirst().contains("响应超出长度限制"));
        assertFalse(actor.messages.getFirst().contains("private-prefix"));
    }

    @Test void closeWaitsForAlreadyRunningAuthorizationCallback() throws Exception {
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1); var stopped = new CountDownLatch(1);
        var checking = new AtomicBoolean();
        CommandSender sender = (CommandSender) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{CommandSender.class}, (proxy, method, args) -> {
                    if (method.getName().equals("hasPermission")) {
                        if (checking.get()) { entered.countDown(); await(release); }
                        return true;
                    }
                    throw new AssertionError("Unexpected sender call: " + method.getName());
                });
        worker.messages(sender, PERMISSION, new String[]{"trust"}, (args, output) -> fail("Unadmitted write ran"));
        Runnable authorization = take(); checking.set(true);
        Thread callback = Thread.ofPlatform().start(authorization);
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            Thread closer = Thread.ofPlatform().start(() -> { assertTrue(worker.close()); stopped.countDown(); });
            assertFalse(stopped.await(100, TimeUnit.MILLISECONDS), "Shutdown must wait for the permission callback");
            release.countDown(); assertTrue(stopped.await(2, TimeUnit.SECONDS)); closer.join(); callback.join();
        } finally { release.countDown(); callback.join(); }
        callbacks.forEach(Runnable::run);
    }

    private Actor player(UUID id) { Actor actor=new Actor(true,id);worker.connected((Player)actor.sender);return actor; }
    private Runnable take() throws Exception { Runnable work=callbacks.poll(3,TimeUnit.SECONDS);assertNotNull(work);return work; }
    private void tick() throws Exception { take().run();nanos.addAndGet(PlayerRequestGate.TOKEN_NANOS); }
    private static void await(CountDownLatch latch) { try { assertTrue(latch.await(5,TimeUnit.SECONDS)); } catch(InterruptedException e) { Thread.currentThread().interrupt();throw new AssertionError(e); } }
    private final class Actor {
        boolean allowed=true;
        final List<String> messages=new ArrayList<>();
        final CommandSender sender;
        Actor(boolean player,UUID id) {
            sender=(CommandSender)Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{player?Player.class:CommandSender.class},(proxy,method,args) -> {
                if(method.getName().equals("equals"))return proxy==args[0];
                if(method.getName().equals("hashCode"))return System.identityHashCode(proxy);
                if(method.getName().equals("toString"))return id.toString();
                assertSame(owner,Thread.currentThread(),"Sender API called by storage worker: "+method.getName());
                return switch(method.getName()) {
                    case "getUniqueId" -> id;
                    case "hasPermission" -> allowed;
                    case "sendMessage" -> { messages.add(String.valueOf(args[0]));yield null; }
                    default -> throw new UnsupportedOperationException(method.getName());
                };
            });
        }
    }
}

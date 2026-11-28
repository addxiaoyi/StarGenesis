package dev.stargenesis.paper.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class DocumentLockNestingTest {
    @TempDir Path root;

    @Test void foreignOtherDirectoryIsRejectedBeforeOpeningItsLockFile() throws Exception {
        var first = new DocumentDirectoryLock(Files.createDirectory(root.resolve("a")));
        Path second = Files.createDirectory(root.resolve("b"));
        try (var foreign = new ForeignLock(second)) {
            var called = new AtomicBoolean();
            first.execute(() -> {
                assertThrows(IOException.class, () -> foreign.execute(() -> { called.set(true); return null; }));
                assertFalse(called.get());
                assertFalse(Files.exists(second.resolve(".documents.lock")));
                return null;
            });
            assertEquals("recovered", foreign.execute(() -> "recovered"));
        }
    }

    @Test void foreignNestedDirectoryIsRejectedBeforeWaitingForItsOwner() throws Exception {
        var first = new DocumentDirectoryLock(Files.createDirectory(root.resolve("a")));
        Path second = Files.createDirectory(root.resolve("b"));
        var secondOwner = new DocumentDirectoryLock(second);
        var held = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var attempted = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(2);
        try (var foreign = new ForeignLock(second)) {
            try {
                var owner = workers.submit(() -> secondOwner.execute(() -> {
                    held.countDown(); await(release); return "released";
                }));
                assertTrue(held.await(10, TimeUnit.SECONDS));
                var nested = workers.submit(() -> first.execute(() -> {
                    attempted.countDown();
                    assertThrows(IOException.class, () -> foreign.execute(() -> fail("Nested other directory")));
                    return "rejected";
                }));
                assertTrue(attempted.await(10, TimeUnit.SECONDS));
                assertEquals("rejected", assertDoesNotThrow(() -> nested.get(1, TimeUnit.SECONDS),
                        "Nested access must be rejected while the other owner still holds its lock"));
                release.countDown();
                assertEquals("released", owner.get(10, TimeUnit.SECONDS));
                assertEquals("retry", foreign.execute(() -> "retry"));
            } finally {
                release.countDown(); workers.shutdownNow();
                assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS));
            }
        }
    }

    @Test void anotherThreadFromForeignRuntimeWaitsForWholeTransaction() throws Exception {
        var first = new DocumentDirectoryLock(root);
        var held = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var attempted = new CountDownLatch(1);
        var called = new AtomicBoolean();
        var workers = Executors.newFixedThreadPool(2);
        try (var foreign = new ForeignLock(root)) {
            try {
                var owner = workers.submit(() -> first.execute(() -> {
                    held.countDown(); await(release); return "committed";
                }));
                assertTrue(held.await(10, TimeUnit.SECONDS));
                var contender = workers.submit(() -> {
                    attempted.countDown();
                    return foreign.execute(() -> { called.set(true); return "next"; });
                });
                assertTrue(attempted.await(10, TimeUnit.SECONDS));
                assertThrows(TimeoutException.class, () -> contender.get(250, TimeUnit.MILLISECONDS));
                assertFalse(called.get());
                release.countDown();
                assertEquals("committed", owner.get(10, TimeUnit.SECONDS));
                assertEquals("next", contender.get(10, TimeUnit.SECONDS));
                assertTrue(called.get());
            } finally {
                release.countDown(); workers.shutdownNow();
                assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS));
            }
        }
    }

    @Test void failedOperationsReleaseThreadOwnershipForForeignRetry() throws Exception {
        for (String mode : new String[]{"io", "runtime", "fatal"}) {
            Path directory = Files.createDirectory(root.resolve(mode));
            var lock = new DocumentDirectoryLock(directory);
            DocumentDirectoryLock.Action<Void> action = () -> {
                switch (mode) {
                    case "io" -> throw new IOException("injected");
                    case "runtime" -> throw new IllegalStateException("injected");
                    default -> throw new AssertionError("injected");
                }
            };
            switch (mode) {
                case "io" -> assertThrows(IOException.class, () -> lock.execute(action));
                case "runtime" -> assertThrows(IllegalStateException.class, () -> lock.execute(action));
                default -> assertThrows(AssertionError.class, () -> lock.execute(action));
            }
            try (var foreign = new ForeignLock(directory)) {
                assertEquals("recovered", foreign.execute(() -> "recovered"));
                assertEquals("released again", lock.execute(() -> "released again"));
            }
        }
    }

    private static void await(CountDownLatch release) throws IOException {
        try { if (!release.await(10, TimeUnit.SECONDS)) throw new IOException("Fixture timed out"); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IOException(interrupted); }
    }

    private static final class ForeignLock implements AutoCloseable {
        private final URLClassLoader loader;
        private final Class<?> actionType;
        private final java.lang.reflect.Method execute;
        private final Object instance;
        private ForeignLock(Path directory) throws Exception {
            var location = DocumentDirectoryLock.class.getProtectionDomain().getCodeSource().getLocation();
            loader = new URLClassLoader(new java.net.URL[]{location}, ClassLoader.getPlatformClassLoader());
            Class<?> type = loader.loadClass(DocumentDirectoryLock.class.getName());
            assertNotSame(DocumentDirectoryLock.class, type);
            actionType = loader.loadClass(DocumentDirectoryLock.Action.class.getName());
            execute = type.getMethod("execute", actionType);
            instance = type.getConstructor(Path.class).newInstance(directory);
        }
        private Object execute(DocumentDirectoryLock.Action<?> action) throws IOException {
            Object callback = Proxy.newProxyInstance(loader, new Class<?>[]{actionType},
                    (proxy, method, args) -> action.run());
            try { return execute.invoke(instance, callback); }
            catch (InvocationTargetException failure) {
                if (failure.getCause() instanceof IOException io) throw io;
                if (failure.getCause() instanceof RuntimeException runtime) throw runtime;
                if (failure.getCause() instanceof Error fatal) throw fatal;
                throw new AssertionError(failure.getCause());
            } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
        }
        @Override public void close() throws IOException { loader.close(); }
    }
}

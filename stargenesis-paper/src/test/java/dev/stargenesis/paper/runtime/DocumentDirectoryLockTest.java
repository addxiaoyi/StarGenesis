package dev.stargenesis.paper.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class DocumentDirectoryLockTest {
    @TempDir Path root;

    @Test void reentryWithCanonicalAliasSharesTheLockButAnotherDirectoryIsRejected() throws Exception {
        var lock = new DocumentDirectoryLock(root);
        var alias = new DocumentDirectoryLock(root.resolve(".").toAbsolutePath());
        var other = new DocumentDirectoryLock(Files.createDirectory(root.resolve("other")));
        assertEquals("nested", lock.execute(() -> alias.execute(() -> "nested")));
        lock.execute(() -> {
            assertThrows(IOException.class, () -> other.execute(() -> fail("Nested other directory")));
            return null;
        });
        assertEquals("released", other.execute(() -> "released"));
    }

    @Test void operationExceptionsReleaseTheLockForTheNextInstance() throws Exception {
        var lock = new DocumentDirectoryLock(root);
        assertThrows(IOException.class, () -> lock.execute(() -> { throw new IOException("injected"); }));
        assertThrows(IllegalStateException.class, () -> lock.execute(() -> { throw new IllegalStateException("injected"); }));
        assertThrows(AssertionError.class, () -> lock.execute(() -> { throw new AssertionError("injected"); }));
        assertEquals("recovered", new DocumentDirectoryLock(root).execute(() -> "recovered"));
    }

    @Test void invalidLockFileRejectsWritesAndCanRecover() throws Exception {
        Path file = Files.createDirectory(root.resolve(".documents.lock"));
        var lock = new DocumentDirectoryLock(root);
        assertThrows(IOException.class, () -> lock.execute(() -> fail("Non-file lock")));
        Files.delete(file);
        assertEquals("ok", lock.execute(() -> "ok"));
        assertTrue(Files.isRegularFile(file));
    }

    @Test void removedDirectoryDoesNotRecreateItOrRunTheAction() throws Exception {
        Path directory = Files.createDirectory(root.resolve("removed"));
        var lock = new DocumentDirectoryLock(directory);
        Files.delete(directory);
        assertThrows(IOException.class, () -> lock.execute(() -> fail("Missing directory")));
        assertFalse(Files.exists(directory));
    }

    @Test void foreignClassloaderReentryCannotReleaseTheHeldProcessLock() throws Exception {
        var location = DocumentDirectoryLock.class.getProtectionDomain().getCodeSource().getLocation();
        try (var loader = new URLClassLoader(new java.net.URL[]{location}, ClassLoader.getPlatformClassLoader())) {
            Class<?> foreign = loader.loadClass(DocumentDirectoryLock.class.getName());
            Class<?> actionType = loader.loadClass(DocumentDirectoryLock.Action.class.getName());
            Object instance = foreign.getConstructor(Path.class).newInstance(root);
            var called = new AtomicBoolean();
            Object callback = java.lang.reflect.Proxy.newProxyInstance(loader, new Class<?>[]{actionType},
                    (proxy, method, args) -> { called.set(true); return null; });
            var execute = foreign.getMethod("execute", actionType);
            var lock = new DocumentDirectoryLock(root);
            lock.execute(() -> {
                var failure = assertThrows(InvocationTargetException.class, () -> execute.invoke(instance, callback));
                assertInstanceOf(IOException.class, failure.getCause());
                assertFalse(called.get());
                return null;
            });
            execute.invoke(instance, callback);
            assertTrue(called.get(), "Reloaded classloader must be allowed after release");
            // Run the foreign rejection again while a separate process contends, to catch the POSIX
            // close-another-descriptor hazard that an in-process overlapping-lock check would miss.
            separateProcessWaits(lock, () -> {
                var failure = assertThrows(InvocationTargetException.class, () -> execute.invoke(instance, callback));
                assertInstanceOf(IOException.class, failure.getCause());
            });
        }
    }

    @Test void anotherProcessAcquiresOnlyAfterTheWholeTransactionFinishes() throws Exception {
        separateProcessWaits(new DocumentDirectoryLock(root), () -> { });
    }

    private void separateProcessWaits(DocumentDirectoryLock lock, CheckedAction whileHeld) throws Exception {
        Path signals = Files.createTempDirectory(root, "signals-");
        String javaBinary = Path.of(System.getProperty("java.home"), "bin", isWindows() ? "java.exe" : "java").toString();
        String classpath = Path.of(DocumentDirectoryLock.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                + java.io.File.pathSeparator
                + Path.of(DocumentLockProcess.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Process[] process = new Process[1];
        try {
            lock.execute(() -> {
                process[0] = new ProcessBuilder(javaBinary, "-Xms8m", "-Xmx32m", "-Xss256k", "-XX:+UseSerialGC",
                        "-XX:TieredStopAtLevel=1", "-XX:ReservedCodeCacheSize=8m", "-XX:MaxMetaspaceSize=32m",
                        "-XX:CompressedClassSpaceSize=16m", "-XX:ActiveProcessorCount=2", "-cp", classpath,
                        DocumentLockProcess.class.getName(), root.toString(), signals.toString())
                        .redirectErrorStream(true).redirectOutput(signals.resolve("process.log").toFile()).start();
                try {
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    while (!Files.exists(signals.resolve("started")) && process[0].isAlive() && System.nanoTime() < deadline)
                        Thread.sleep(10);
                    assertTrue(Files.exists(signals.resolve("started")), () -> log(signals));
                    whileHeld.run();
                    assertFalse(process[0].waitFor(300, TimeUnit.MILLISECONDS), () -> log(signals));
                    assertFalse(Files.exists(signals.resolve("acquired")), "Contender entered before commit");
                } catch (Exception failure) { throw new IOException(failure); }
                return null;
            });
            assertTrue(process[0].waitFor(10, TimeUnit.SECONDS), () -> log(signals));
            assertEquals(0, process[0].exitValue(), () -> log(signals));
            assertTrue(Files.exists(signals.resolve("acquired")));
        } finally {
            if (process[0] != null && process[0].isAlive()) {
                process[0].destroyForcibly();
                assertTrue(process[0].waitFor(10, TimeUnit.SECONDS));
            }
        }
    }

    private static String log(Path signals) {
        try { return Files.readString(signals.resolve("process.log")); }
        catch (IOException failure) { return failure.toString(); }
    }
    private static boolean isWindows() { return java.io.File.separatorChar == '\\'; }
    @FunctionalInterface private interface CheckedAction { void run() throws Exception; }
}

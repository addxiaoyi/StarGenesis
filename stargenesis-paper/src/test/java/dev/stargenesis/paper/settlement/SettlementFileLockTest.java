package dev.stargenesis.paper.settlement;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

class SettlementFileLockTest {
    private static final UUID ID = new UUID(0, 2301);
    @TempDir Path root;

    @Test void canonicalAliasPermitsSameSagaReentryButRejectsDifferentStorage() throws Exception {
        Path directory = Files.createDirectory(root.resolve("sagas"));
        Path alias;
        if (isWindows()) alias = Path.of(directory.toString().toUpperCase(Locale.ROOT));
        else alias = Files.createSymbolicLink(root.resolve("alias"), root).resolve("sagas");
        assertTrue(Files.isSameFile(directory, alias));
        var first = new FileSettlementSagaRepository(directory);
        var same = new FileSettlementSagaRepository(alias);
        var other = new FileSettlementSagaRepository(root.resolve("other"));
        assertEquals("nested", first.withExclusiveSaga(ID, () -> same.withExclusiveSaga(ID, () -> "nested")));
        first.withExclusiveSaga(ID, () -> {
            assertThrows(IllegalStateException.class, () -> other.withExclusiveSaga(ID, () -> fail("Other storage")));
            assertThrows(IllegalStateException.class,
                    () -> same.withExclusiveSaga(new UUID(0, 2302), () -> fail("Other saga")));
            return null;
        });
        assertEquals("released", other.withExclusiveSaga(ID, () -> "released"));
    }

    @Test void anotherClassloaderWaitsUntilTheWholeSagaOperationReturns() throws Exception {
        var first = new FileSettlementSagaRepository(root);
        try (var foreign = new ForeignRepository(root)) {
            assertWaits(first, () -> foreign.execute(ID, () -> "committed"));
        }
    }

    @Test void foreignSameThreadReentryFailsAsStorageErrorAndCanRecover() throws Exception {
        var first = new FileSettlementSagaRepository(root);
        try (var foreign = new ForeignRepository(root)) {
            first.withExclusiveSaga(ID, () -> {
                assertForeignRejected(foreign, ID);
                return null;
            });
            assertEquals("released", foreign.execute(ID, () -> "released"));
        }
    }

    @Test void foreignSameThreadCannotNestAnotherSaga() throws Exception {
        var first = new FileSettlementSagaRepository(root);
        UUID other = new UUID(0, 2302);
        try (var foreign = new ForeignRepository(root)) {
            first.withExclusiveSaga(ID, () -> {
                assertForeignRejected(foreign, other);
                assertFalse(Files.exists(root.resolve(other + ".lock")));
                return null;
            });
            assertEquals("released", foreign.execute(other, () -> "released"));
        }
    }

    @Test void distinctSagasWithCollidingUuidHashesRemainIndependent() throws Exception {
        UUID other = new UUID(1, 2300);
        assertNotEquals(ID, other);
        assertEquals(ID.hashCode(), other.hashCode());
        var repository = new FileSettlementSagaRepository(root);
        assertIndependent(repository, () -> repository.withExclusiveSaga(other, () -> "independent"));
    }

    @Test void sameUuidInDifferentDirectoriesRemainsIndependent() throws Exception {
        var first = new FileSettlementSagaRepository(root.resolve("first"));
        var second = new FileSettlementSagaRepository(root.resolve("second"));
        assertIndependent(first, () -> second.withExclusiveSaga(ID, () -> "independent"));
    }

    @Test void runtimeFailureAndErrorReleaseOwnershipForAnotherClassloader() throws Exception {
        var first = new FileSettlementSagaRepository(root);
        try (var foreign = new ForeignRepository(root)) {
            assertThrows(IllegalArgumentException.class,
                    () -> first.withExclusiveSaga(ID, () -> { throw new IllegalArgumentException("injected"); }));
            assertEquals("runtime released", foreign.execute(ID, () -> "runtime released"));
            assertThrows(AssertionError.class,
                    () -> first.withExclusiveSaga(ID, () -> { throw new AssertionError("injected"); }));
            assertEquals("error released", foreign.execute(ID, () -> "error released"));
            assertThrows(IllegalStateException.class,
                    () -> foreign.execute(ID, () -> { throw new IllegalStateException("foreign injected"); }));
            assertEquals("foreign released", first.withExclusiveSaga(ID, () -> "foreign released"));
        }
    }

    @Test void invalidLockFileReleasesOwnershipForRetry() throws Exception {
        Path file = Files.createDirectory(root.resolve(ID + ".lock"));
        var first = new FileSettlementSagaRepository(root);
        assertThrows(FileSettlementSagaRepository.SagaStorageException.class,
                () -> first.withExclusiveSaga(ID, () -> fail("Invalid lock file")));
        Files.delete(file);
        try (var foreign = new ForeignRepository(root)) {
            assertEquals("recovered", foreign.execute(ID, () -> "recovered"));
        }
        assertTrue(Files.isRegularFile(file));
    }

    @Test void removedRootDoesNotRunTheActionOrRecreateTheDirectory() throws Exception {
        Path directory = Files.createDirectory(root.resolve("removed"));
        var first = new FileSettlementSagaRepository(directory);
        Files.delete(directory);
        assertThrows(FileSettlementSagaRepository.SagaStorageException.class,
                () -> first.withExclusiveSaga(ID, () -> fail("Missing root")));
        assertFalse(Files.exists(directory));
    }

    @Test void anotherProcessEntersOnlyAfterTheOperationReturns() throws Exception {
        separateProcessWaits(() -> { }, false);
    }

    @Test void rejectedForeignReentryKeepsTheOperatingSystemLockHeld() throws Exception {
        try (var foreign = new ForeignRepository(root)) {
            separateProcessWaits(() -> rejectForeignAction(foreign, ID), false);
        }
    }

    @Test void operationFailureReleasesTheOperatingSystemLockForAnotherProcess() throws Exception {
        separateProcessWaits(() -> { }, true);
    }

    private static void assertForeignRejected(ForeignRepository foreign, UUID id) {
        RuntimeException failure = rejectForeignAction(foreign, id);
        assertEquals(FileSettlementSagaRepository.SagaStorageException.class.getName(), failure.getClass().getName());
    }

    private static RuntimeException rejectForeignAction(ForeignRepository foreign, UUID id) {
        var called = new AtomicBoolean();
        RuntimeException failure = assertThrows(RuntimeException.class,
                () -> foreign.execute(id, () -> { called.set(true); return null; }));
        assertFalse(called.get());
        return failure;
    }

    private static void assertWaits(FileSettlementSagaRepository holder, Supplier<String> action) throws Exception {
        var executor = Executors.newSingleThreadExecutor();
        var started = new CountDownLatch(1);
        try {
            var pending = holder.withExclusiveSaga(ID, () -> {
                var result = executor.submit(() -> { started.countDown(); return action.get(); });
                assertTrue(assertDoesNotThrow(() -> started.await(10, TimeUnit.SECONDS)));
                assertThrows(TimeoutException.class, () -> result.get(300, TimeUnit.MILLISECONDS));
                return result;
            });
            assertEquals("committed", pending.get(10, TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    private static void assertIndependent(FileSettlementSagaRepository holder, Supplier<String> action) throws Exception {
        var executor = Executors.newSingleThreadExecutor();
        try {
            holder.withExclusiveSaga(ID, () -> {
                var result = executor.submit(action::get);
                assertEquals("independent", assertDoesNotThrow(() -> result.get(3, TimeUnit.SECONDS)));
                return null;
            });
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    private void separateProcessWaits(Runnable whileHeld, boolean failOperation) throws Exception {
        var repository = new FileSettlementSagaRepository(root);
        Path signals = Files.createTempDirectory(root, "signals-");
        String javaBinary = Path.of(System.getProperty("java.home"), "bin", isWindows() ? "java.exe" : "java").toString();
        String classpath = Path.of(SettlementLockProcess.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        Process[] process = new Process[1];
        var injected = new IllegalStateException("injected operation failure");
        Supplier<Void> action = () -> {
            try {
                process[0] = new ProcessBuilder(javaBinary, "-Xms8m", "-Xmx32m", "-Xss256k", "-XX:+UseSerialGC",
                        "-XX:TieredStopAtLevel=1", "-XX:ReservedCodeCacheSize=8m", "-XX:MaxMetaspaceSize=32m",
                        "-XX:CompressedClassSpaceSize=16m", "-XX:ActiveProcessorCount=2", "-cp", classpath,
                        SettlementLockProcess.class.getName(), root.resolve(ID + ".lock").toString(), signals.toString())
                        .redirectErrorStream(true).redirectOutput(signals.resolve("process.log").toFile()).start();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (!Files.exists(signals.resolve("started")) && process[0].isAlive() && System.nanoTime() < deadline)
                    Thread.sleep(10);
                assertTrue(Files.exists(signals.resolve("started")), () -> log(signals));
                whileHeld.run();
                // Both signals are checked: early acquisition must be visible even if the child is slow to exit.
                assertFalse(process[0].waitFor(300, TimeUnit.MILLISECONDS), () -> log(signals));
                assertFalse(Files.exists(signals.resolve("acquired")), "Process entered an in-flight settlement");
            } catch (IOException | InterruptedException failure) { throw new AssertionError(failure); }
            if (failOperation) throw injected;
            return null;
        };
        try {
            if (failOperation) assertSame(injected, assertThrows(IllegalStateException.class,
                    () -> repository.withExclusiveSaga(ID, action)));
            else repository.withExclusiveSaga(ID, action);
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

    /** Isolate the repository and its nested classes while sharing JDK, Jackson and contract types. */
    private static final class ForeignRepository implements AutoCloseable {
        private final URLClassLoader loader;
        private final Object instance;
        private final Method execute;

        ForeignRepository(Path directory) throws Exception {
            String name = FileSettlementSagaRepository.class.getName();
            var location = FileSettlementSagaRepository.class.getProtectionDomain().getCodeSource().getLocation();
            loader = new URLClassLoader(new java.net.URL[]{location}, FileSettlementSagaRepository.class.getClassLoader()) {
                @Override protected Class<?> loadClass(String className, boolean resolve) throws ClassNotFoundException {
                    if (!className.equals(name) && !className.startsWith(name + "$")) return super.loadClass(className, resolve);
                    synchronized (getClassLoadingLock(className)) {
                        Class<?> loaded = findLoadedClass(className);
                        if (loaded == null) loaded = findClass(className);
                        if (resolve) resolveClass(loaded);
                        return loaded;
                    }
                }
            };
            Class<?> type = loader.loadClass(name);
            assertNotSame(FileSettlementSagaRepository.class, type);
            instance = type.getConstructor(Path.class).newInstance(directory);
            execute = type.getMethod("withExclusiveSaga", UUID.class, Supplier.class);
        }

        String execute(UUID id, Supplier<String> action) {
            try { return (String) execute.invoke(instance, id, action); }
            catch (InvocationTargetException failure) {
                if (failure.getCause() instanceof RuntimeException runtime) throw runtime;
                if (failure.getCause() instanceof Error error) throw error;
                throw new AssertionError(failure.getCause());
            } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
        }

        @Override public void close() throws IOException { loader.close(); }
    }
}

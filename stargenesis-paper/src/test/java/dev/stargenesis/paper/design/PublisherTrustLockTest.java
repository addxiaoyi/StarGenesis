package dev.stargenesis.paper.design;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;

class PublisherTrustLockTest {
    @TempDir Path root;

    @Test void anotherClassloaderWaitsForTheWholeAtomicAdd() throws Exception {
        stage(root);
        Path trust = root.resolve("trusted-publishers");
        new PublisherKeyStore(trust);
        try (var foreign = new ForeignStore(trust)) {
            waitingAdd(trust, () -> { foreign.add("second"); return foreign.load().size(); }, 2);
        }
    }

    @Test void foreignSameThreadReentryFailsAsIoAndCanRecover() throws Exception {
        stage(root);
        Path trust = root.resolve("trusted-publishers");
        new PublisherKeyStore(trust);
        try (var foreign = new ForeignStore(trust)) {
            var store = new PublisherKeyStore(trust, (file, bytes) -> {
                assertThrows(IOException.class, foreign::load);
                PublisherKeyStore.writeNewAtomic(file, bytes);
            });
            assertTrue(store.addFromInbox("first", "key").trusted());
            assertEquals(1, foreign.load().size());
        }
    }

    @Test void foreignSameThreadCannotNestAnotherTrustDirectory() throws Exception {
        stage(root);
        Path trust = root.resolve("trusted-publishers");
        try (var foreign = new ForeignStore(root.resolve("other/trusted-publishers"))) {
            var store = new PublisherKeyStore(trust, (file, bytes) -> {
                assertThrows(IOException.class, foreign::load);
                PublisherKeyStore.writeNewAtomic(file, bytes);
            });
            assertTrue(store.addFromInbox("first", "key").trusted());
            assertTrue(foreign.load().isEmpty());
        }
    }

    @Test void canonicalParentAliasWaitsForTheWholeWrite() throws Exception {
        stage(root);
        Path trust = root.resolve("trusted-publishers");
        new PublisherKeyStore(trust);
        var alias = new PublisherKeyStore(alias(trust));
        waitingAdd(trust, () -> alias.loadAll().size(), 1);
    }

    @Test void canonicalAliasAllowsSameThreadReadButOtherDirectoryIsRejected() throws Exception {
        stage(root);
        Path trust = root.resolve("trusted-publishers");
        new PublisherKeyStore(trust);
        var same = new PublisherKeyStore(alias(trust));
        var other = new PublisherKeyStore(root.resolve("other/trusted-publishers"));
        var store = new PublisherKeyStore(trust, (file, bytes) -> {
            assertTrue(same.loadAll().isEmpty());
            assertThrows(IOException.class, other::loadAll);
            PublisherKeyStore.writeNewAtomic(file, bytes);
            assertEquals(1, same.loadAll().size());
        });
        assertTrue(store.addFromInbox("first", "key").trusted());
        assertTrue(other.loadAll().isEmpty());
    }

    @Test void writeFailuresReleaseOwnershipForAnotherClassloader() throws Exception {
        for (String mode : new String[]{"io", "runtime", "fatal"}) {
            Path scenario = root.resolve(mode);
            stage(scenario);
            Path trust = scenario.resolve("trusted-publishers");
            var store = new PublisherKeyStore(trust, (file, bytes) -> {
                switch (mode) {
                    case "io" -> throw new IOException("injected");
                    case "runtime" -> throw new IllegalArgumentException("injected");
                    default -> throw new AssertionError("injected");
                }
            });
            switch (mode) {
                case "io" -> assertThrows(IOException.class, () -> store.addFromInbox("first", "key"));
                case "runtime" -> assertThrows(IllegalArgumentException.class, () -> store.addFromInbox("first", "key"));
                default -> assertThrows(AssertionError.class, () -> store.addFromInbox("first", "key"));
            }
            assertFalse(Files.exists(trust.resolve("first.pub")));
            try (var foreign = new ForeignStore(trust)) {
                foreign.add("first");
                assertEquals(1, foreign.load().size());
            }
        }
    }

    @Test void invalidLockFileReleasesOwnershipForRetry() throws Exception {
        stage(root);
        Path trust = root.resolve("trusted-publishers");
        var store = new PublisherKeyStore(trust);
        Path invalid = Files.createDirectory(trust.resolve(".publisher.lock"));
        assertThrows(IOException.class, store::loadAll);
        Files.delete(invalid);
        try (var foreign = new ForeignStore(trust)) {
            foreign.add("first");
            assertEquals(1, store.loadAll().size());
        }
    }

    @Test void removedTrustDirectoryDoesNotRecreateItOnRead() throws Exception {
        Path trust = root.resolve("trusted-publishers");
        var store = new PublisherKeyStore(trust);
        Files.delete(trust);
        assertThrows(IOException.class, store::loadAll);
        assertFalse(Files.exists(trust));
    }

    @Test void legacyProcessWaitsForAtomicPublication() throws Exception {
        processWaits(false);
    }

    @Test void foreignReentryRejectionKeepsLegacyProcessLockHeld() throws Exception {
        processWaits(true);
    }

    private void waitingAdd(Path trust, Callable<Integer> contender, int expected) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        var store = new PublisherKeyStore(trust, (file, bytes) -> {
            entered.countDown(); await(release);
            PublisherKeyStore.writeNewAtomic(file, bytes);
        });
        var workers = Executors.newFixedThreadPool(2);
        try {
            var first = workers.submit(() -> store.addFromInbox("first", "key"));
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            var second = workers.submit(() -> { started.countDown(); return contender.call(); });
            try {
                assertTrue(started.await(10, TimeUnit.SECONDS));
                assertThrows(TimeoutException.class, () -> second.get(250, TimeUnit.MILLISECONDS));
            } finally { release.countDown(); }
            assertTrue(first.get(10, TimeUnit.SECONDS).trusted());
            assertEquals(expected, second.get(10, TimeUnit.SECONDS));
        } finally {
            release.countDown(); workers.shutdownNow();
            assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    private void processWaits(boolean rejectForeign) throws Exception {
        stage(root);
        Path trust = root.resolve("trusted-publishers");
        new PublisherKeyStore(trust);
        Path signals = Files.createDirectory(root.resolve("signals"));
        Process[] process = new Process[1];
        try (var foreign = new ForeignStore(trust)) {
            var store = new PublisherKeyStore(trust, (file, bytes) -> {
                String java = Path.of(System.getProperty("java.home"), "bin", isWindows() ? "java.exe" : "java").toString();
                String classpath;
                try { classpath = Path.of(PublisherLockProcess.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString(); }
                catch (java.net.URISyntaxException invalid) { throw new IOException(invalid); }
                process[0] = new ProcessBuilder(java, "-Xms8m", "-Xmx32m", "-Xss256k", "-XX:+UseSerialGC",
                        "-XX:TieredStopAtLevel=1", "-XX:ReservedCodeCacheSize=8m", "-XX:MaxMetaspaceSize=32m",
                        "-XX:CompressedClassSpaceSize=16m", "-XX:ActiveProcessorCount=2", "-cp", classpath,
                        PublisherLockProcess.class.getName(), trust.toString(), signals.toString())
                        .redirectErrorStream(true).redirectOutput(signals.resolve("process.log").toFile()).start();
                try {
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    while (!Files.exists(signals.resolve("started")) && process[0].isAlive() && System.nanoTime() < deadline)
                        Thread.sleep(10);
                    assertTrue(Files.exists(signals.resolve("started")), () -> log(signals));
                    if (rejectForeign) assertThrows(IOException.class, foreign::load);
                    assertFalse(process[0].waitFor(300, TimeUnit.MILLISECONDS), () -> log(signals));
                    assertFalse(Files.exists(signals.resolve("acquired")), "Legacy process entered before publication");
                } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IOException(interrupted); }
                PublisherKeyStore.writeNewAtomic(file, bytes);
            });
            assertTrue(store.addFromInbox("first", "key").trusted());
            assertTrue(process[0].waitFor(10, TimeUnit.SECONDS), () -> log(signals));
            assertEquals(0, process[0].exitValue(), () -> log(signals));
            assertTrue(Files.exists(signals.resolve("acquired")));
            assertTrue(Files.isRegularFile(trust.resolve(".publisher.lock")));
            assertFalse(Files.exists(trust.resolve(".documents.lock")));
        } finally {
            if (process[0] != null && process[0].isAlive()) {
                process[0].destroyForcibly();
                assertTrue(process[0].waitFor(10, TimeUnit.SECONDS));
            }
        }
    }

    private Path alias(Path trust) throws IOException {
        Path alias = isWindows() ? Path.of(trust.toString().toUpperCase(Locale.ROOT))
                : Files.createSymbolicLink(root.resolve("parent-alias"), root).resolve("trusted-publishers");
        assertTrue(Files.isSameFile(trust, alias));
        return alias;
    }
    private static boolean isWindows() { return java.io.File.separatorChar == '\\'; }
    private static String log(Path signals) {
        try { return Files.readString(signals.resolve("process.log")); }
        catch (IOException failure) { return failure.toString(); }
    }
    private static void await(CountDownLatch release) throws IOException {
        try { if (!release.await(10, TimeUnit.SECONDS)) throw new IOException("Fixture timed out"); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IOException(interrupted); }
    }
    private static void stage(Path root) throws Exception {
        var pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        Path inbox = Files.createDirectories(root.resolve("publisher-inbox"));
        String body = Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(pair.getPublic().getEncoded());
        Files.writeString(inbox.resolve("key.pub"), "-----BEGIN PUBLIC KEY-----\n" + body + "\n-----END PUBLIC KEY-----\n");
    }

    private static final class ForeignStore implements AutoCloseable {
        private final URLClassLoader loader;
        private final Class<?> type;
        private final Object instance;
        private ForeignStore(Path directory) throws Exception {
            String name = PublisherKeyStore.class.getName();
            var location = PublisherKeyStore.class.getProtectionDomain().getCodeSource().getLocation();
            loader = new URLClassLoader(new java.net.URL[]{location}, PublisherKeyStore.class.getClassLoader()) {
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
            type = loader.loadClass(name);
            assertNotSame(PublisherKeyStore.class, type);
            instance = type.getConstructor(Path.class).newInstance(directory);
        }
        @SuppressWarnings("unchecked") private Map<String, PublicKey> load() throws IOException {
            return (Map<String, PublicKey>) invoke("loadAll", new Class<?>[0]);
        }
        private void add(String id) throws IOException { invoke("addFromInbox", new Class<?>[]{String.class, String.class}, id, "key"); }
        private Object invoke(String method, Class<?>[] parameters, Object... args) throws IOException {
            try { return type.getMethod(method, parameters).invoke(instance, args); }
            catch (InvocationTargetException failed) {
                if (failed.getCause() instanceof IOException io) throw io;
                if (failed.getCause() instanceof RuntimeException runtime) throw runtime;
                if (failed.getCause() instanceof Error fatal) throw fatal;
                throw new AssertionError(failed.getCause());
            } catch (ReflectiveOperationException failed) { throw new AssertionError(failed); }
        }
        @Override public void close() throws IOException { loader.close(); }
    }
}

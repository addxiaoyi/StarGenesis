package dev.stargenesis.paper.runtime;

import java.io.IOException;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;

/** Pause the first real store write after validation, then contend through another store instance. */
public final class DocumentWriteRace {
    private DocumentWriteRace() { }

    public static void hold(CountDownLatch writing, CountDownLatch release) throws IOException {
        writing.countDown();
        try {
            if (!release.await(10, TimeUnit.SECONDS)) throw new IOException("Document writer fixture timed out");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException(interrupted);
        }
    }

    public static <T> T rejectsContender(Callable<T> first, Callable<?> second,
                                         CountDownLatch writing, CountDownLatch release) throws Exception {
        return rejectsContender(first, second, writing, release, 5);
    }

    public static <T> T rejectsContender(Callable<T> first, Callable<?> second,
                                         CountDownLatch writing, CountDownLatch release, int prepareSeconds) throws Exception {
        var executor = Executors.newFixedThreadPool(2);
        try {
            var pending = executor.submit(first);
            if (!writing.await(prepareSeconds, TimeUnit.SECONDS)) {
                if (pending.isDone()) pending.get(1, TimeUnit.SECONDS); // Surface setup errors instead of hiding them as a timeout.
                fail("First writer did not reach publication");
            }
            var started = new CountDownLatch(1);
            var contender = executor.submit(() -> { started.countDown(); return second.call(); });
            assertTrue(started.await(5, TimeUnit.SECONDS));
            try { assertThrows(TimeoutException.class, () -> contender.get(250, TimeUnit.MILLISECONDS),
                    "A second store must wait until the first publication finishes"); }
            finally { release.countDown(); }
            T committed = pending.get(10, TimeUnit.SECONDS);
            var rejected = assertThrows(ExecutionException.class, () -> contender.get(10, TimeUnit.SECONDS));
            assertInstanceOf(IOException.class, rejected.getCause());
            return committed;
        } finally {
            release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
    }
}

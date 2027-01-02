package dev.agenor.runtime.scheduler;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;

/**
 * Occupies every thread of {@link ForkJoinPool#commonPool()} until it is closed.
 *
 * <p>For the tests of code that must keep working while something else in the application blocks
 * the common pool, which has one thread fewer than the machine has cores.
 *
 * <pre>{@code
 * try (var full = FullCommonPool.occupy()) {
 *     // anything that needs a common-pool thread waits here
 * }
 * }</pre>
 */
final class FullCommonPool implements AutoCloseable {

    private final CountDownLatch release = new CountDownLatch(1);

    private FullCommonPool() {}

    /**
     * Blocks every thread of the common pool.
     *
     * @return the handle that frees them; never {@code null}
     * @throws InterruptedException if interrupted while the threads are being taken
     */
    static FullCommonPool occupy() throws InterruptedException {
        var full = new FullCommonPool();
        int threads = ForkJoinPool.getCommonPoolParallelism();
        var taken = new CountDownLatch(threads);
        for (int i = 0; i < threads; i++) {
            ForkJoinPool.commonPool().execute(() -> {
                taken.countDown();
                try {
                    full.release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
        }
        if (!taken.await(10, TimeUnit.SECONDS)) {
            full.close();
            throw new IllegalStateException("The common pool was not free to begin with");
        }
        return full;
    }

    @Override
    public void close() {
        release.countDown();
    }
}

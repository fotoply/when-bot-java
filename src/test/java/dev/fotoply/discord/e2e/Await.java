package dev.fotoply.discord.e2e;

import java.time.Duration;
import java.util.function.BooleanSupplier;

/**
 * Polling helpers for work the bot does asynchronously (batched refreshes, notifications waiting out
 * a delay). They poll the state, never sleep for a fixed time, and fail with a description of what
 * was awaited.
 */
public final class Await {

    /** Long enough for any asynchronous step of a healthy bot on a slow machine, short enough to fail fast. */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(3);

    private static final long POLL_MILLIS = 10;

    private Await() {
    }

    /** Waits until {@code condition} holds. */
    public static void until(String description, BooleanSupplier condition) {
        until(DEFAULT_TIMEOUT, description, condition);
    }

    public static void until(Duration timeout, String description, BooleanSupplier condition) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("Timed out after " + timeout.toMillis() + " ms waiting until " + description);
            }
            pause();
        }
    }

    /** Re-runs {@code assertion} until it stops throwing {@link AssertionError}; the last failure is rethrown on timeout. */
    public static void untilAsserted(Runnable assertion) {
        untilAsserted(DEFAULT_TIMEOUT, assertion);
    }

    public static void untilAsserted(Duration timeout, Runnable assertion) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            try {
                assertion.run();
                return;
            } catch (AssertionError failure) {
                if (System.nanoTime() > deadline) {
                    throw failure;
                }
            }
            pause();
        }
    }

    /**
     * For checks that something does <em>not</em> happen: asserts that {@code condition} stays false for the whole
     * {@code window}. The window must be stated and justified by the caller (for example "twice the configured quiet
     * period"); where the bot offers a flush, prefer that over waiting.
     */
    public static void staysFalse(Duration window, String description, BooleanSupplier condition) {
        long deadline = System.nanoTime() + window.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                throw new AssertionError("Expected that never " + description + ", but it happened within " + window.toMillis() + " ms");
            }
            pause();
        }
        if (condition.getAsBoolean()) {
            throw new AssertionError("Expected that never " + description + ", but it happened within " + window.toMillis() + " ms");
        }
    }

    private static void pause() {
        try {
            Thread.sleep(POLL_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Interrupted while waiting", e);
        }
    }
}

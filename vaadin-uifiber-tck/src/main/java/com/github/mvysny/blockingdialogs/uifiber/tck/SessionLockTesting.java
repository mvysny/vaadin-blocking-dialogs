/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
package com.github.mvysny.blockingdialogs.uifiber.tck;

import com.vaadin.flow.server.VaadinSession;

import java.util.Objects;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The session-lock choreography the tests play against a runner, Karibu's test thread holding the
 * lock:
 * <pre>{@code
 * final Thread request = SessionLockTesting.queueARequest(() -> log.add("request"));
 * SessionLockTesting.withSessionLockReleased(() -> request.join());   // the request runs now
 * }</pre>
 */
public final class SessionLockTesting {
    private SessionLockTesting() {
    }

    /**
     * Starts a platform thread that runs {@code body} holding the current session's lock, as a
     * request does; returns once that thread queues on the lock, which somebody else holds.
     */
    public static Thread queueARequest(Runnable body) {
        final VaadinSession session = Objects.requireNonNull(VaadinSession.getCurrent());
        final Thread request = Thread.ofPlatform().start(() -> {
            session.lock();
            try {
                body.run();
            } finally {
                session.unlock();
            }
        });
        awaitState(request, Thread.State.WAITING, "the request queued on the session lock");
        return request;
    }

    /**
     * Waits up to 5 seconds for {@code thread} to reach {@code state}, failing with {@code message}
     * otherwise.
     */
    public static void awaitState(Thread thread, Thread.State state, String message) {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (thread.getState() != state && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertEquals(state, thread.getState(), message);
    }

    /**
     * Runs {@code body} with the test thread's hold on the current session's lock let go, so that
     * other threads can take it; takes it back afterwards.
     */
    public static <E extends Exception> void withSessionLockReleased(Body<E> body) throws E {
        final VaadinSession session = Objects.requireNonNull(VaadinSession.getCurrent());
        session.unlock();
        try {
            body.run();
        } finally {
            session.lock();
        }
    }

    @FunctionalInterface
    public interface Body<E extends Exception> {
        void run() throws E;
    }
}

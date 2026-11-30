/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
package com.github.mvysny.blockingdialogs.uifiber.tck;

import com.github.mvysny.blockingdialogs.UIFibers;
import com.github.mvysny.kaributesting.v10.MockVaadin;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.server.VaadinSession;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Who completes the future a UI fiber awaits: another UI fiber, or a background virtual thread with
 * the session lock held or free. The completing thread is the one that queues the wake-up.
 */
public abstract class ResumingTests {
    /**
     * What the UI fibers of a test did, in order.
     */
    private final List<String> log = new CopyOnWriteArrayList<>();

    /**
     * Everything handed to the session's error handler.
     */
    private final List<Throwable> reportedErrors = new CopyOnWriteArrayList<>();

    @BeforeEach
    public void recordErrors() {
        VaadinSession.getCurrent().setErrorHandler(event -> reportedErrors.add(event.getThrowable()));
    }

    @Test
    public void byAnotherUIFiber() {
        final CompletableFuture<String> answer = new CompletableFuture<>();
        UIFibers.runLater(() -> log.add(UIFibers.parkAndAwait(UI.getCurrent(), answer)));
        MockVaadin.clientRoundtrip();
        UIFibers.runLater(() -> answer.complete("hello"));
        MockVaadin.clientRoundtrip();
        MockVaadin.clientRoundtrip();
        assertEquals(List.of("hello"), log);
        assertEquals(List.of(), reportedErrors);
    }

    /**
     * Anything handed out by {@code Executors.newVirtualThreadPerTaskExecutor()}; the runner
     * mustn't reject a virtual waker.
     */
    @Test
    public void byABackgroundVirtualThreadWhileTheLockIsHeld() throws InterruptedException {
        final CompletableFuture<String> answer = new CompletableFuture<>();
        UIFibers.runLater(() -> log.add(UIFibers.parkAndAwait(UI.getCurrent(), answer)));
        MockVaadin.clientRoundtrip();
        Thread.ofVirtual().start(() -> answer.complete("hello")).join();
        MockVaadin.clientRoundtrip();
        assertEquals(List.of("hello"), log);
        assertEquals(List.of(), reportedErrors);
    }

    /**
     * With the lock free, the completing virtual thread drains the access queue itself, and so runs
     * the wake-up.
     */
    @Test
    public void byABackgroundVirtualThreadWhileTheLockIsFree() throws Exception {
        final CompletableFuture<String> answer = new CompletableFuture<>();
        final CompletableFuture<String> resumed = new CompletableFuture<>();
        UIFibers.runLater(() -> resumed.complete(UIFibers.parkAndAwait(UI.getCurrent(), answer)));
        MockVaadin.clientRoundtrip();

        SessionLockTesting.withSessionLockReleased(() -> {
            Thread.ofVirtual().start(() -> answer.complete("hello")).join();
            assertEquals("hello", resumed.get(5, TimeUnit.SECONDS));
        });
        assertEquals(List.of(), reportedErrors);
    }
}

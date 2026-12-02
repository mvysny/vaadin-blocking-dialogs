/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
package com.github.mvysny.blockingdialogs.uifiber.loom;

import com.github.mvysny.blockingdialogs.uifiber.sessionlock.UIFiberSessionLock;
import com.github.mvysny.blockingdialogs.UIFibers;
import com.github.mvysny.blockingdialogs.uifiber.tck.SessionLockTesting;
import com.github.mvysny.kaributesting.v10.MockVaadin;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.server.VaadinSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledForJreRange;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What only the loom runner does, under Karibu; {@link LoomTckTest} runs the contract. The test
 * thread plays the carrier: it holds the session lock, and each roundtrip drains the access queue,
 * mounting whichever UI fibers have a continuation queued. {@code Carrier} drives the carrier
 * directly, playing a JDK the tests don't run on; the rest goes through the API, as an app does.
 */
public class LoomUIFiberRunnerTest {
    /**
     * What the UI fibers of a test did, in order.
     */
    private final List<String> log = new CopyOnWriteArrayList<>();

    private VaadinSession session;

    /**
     * Everything handed to the session's error handler.
     */
    private List<Throwable> reportedErrors;

    @BeforeEach
    public void setupVaadin() {
        reportedErrors = LoomTests.setupVaadin();
        session = VaadinSession.getCurrent();
    }

    @AfterEach
    public void tearDownVaadin() {
        MockVaadin.tearDown();
    }

    @Nested
    public class Wiring {
        /**
         * {@link SessionLockCheck}: the session's first request fails, before any UI fiber. An
         * {@link Error}, since Karibu rethrows the {@code Exception} that real Vaadin only logs.
         */
        @Test
        public void refusesAnUnwrappedSessionLockAtSessionInit() {
            MockVaadin.tearDown();
            final Throwable e = assertThrows(Throwable.class, () -> MockVaadin.setup(LoomTests.ROUTES));
            final StringBuilder messages = new StringBuilder();
            boolean isError = false;
            for (Throwable t = e; t != null; t = t.getCause()) {
                messages.append(t.getMessage()).append('\n');
                isError |= t.getClass() == Error.class;
            }
            assertTrue(messages.toString().contains("UIFiberVaadinServlet"), messages.toString());
            assertTrue(isError, messages.toString());
        }

        @Test
        public void refusesAPinningJdkUnlessAllowed() {
            final IllegalStateException e = assertThrows(IllegalStateException.class, () -> LoomUIFiberRunner.checkJdk(21, false));
            assertTrue(e.getMessage().contains("JEP 491"), e.getMessage());
            assertTrue(e.getMessage().contains("-D" + LoomUIFiberRunner.ALLOW_PINNING_JDK + "=true"), e.getMessage());
            LoomUIFiberRunner.checkJdk(21, true);
            LoomUIFiberRunner.checkJdk(24, false);
        }
    }

    @Nested
    public class Carrier {
        /**
         * A JDK whose {@link Thread#start()} submits the UI fiber's start on another thread
         * ({@code R_vt_scheduler}), played by starting it off the thread that created its carrier.
         */
        @Test
        public void aStartSubmittedOffTheCallerWaitsForTheLock() throws InterruptedException {
            final LoomUIFiberRunner.SessionCarrier carrier = new LoomUIFiberRunner.SessionCarrier(session,
                    UIFiberSessionLock.of(session.getLockInstance()), "test-ui-fiber",
                    () -> log.add("UI fiber"));
            final AtomicReference<Throwable> thrown = new AtomicReference<>();
            Thread.ofPlatform().start(() -> {
                try {
                    carrier.start();
                } catch (Throwable t) {
                    thrown.set(t);
                }
            }).join();
            assertInstanceOf(IllegalStateException.class, thrown.get());
            assertEquals(List.of(), log, "the UI fiber ran without the session lock");
            MockVaadin.clientRoundtrip();
            assertEquals(List.of("UI fiber"), log);
        }
    }

    @Nested
    public class VirtualThreads {
        @Test
        public void aUIFiberRunsInAVirtualThreadOfItsOwn() {
            final UI ui = UI.getCurrent();
            final AtomicReference<Thread> thread = new AtomicReference<>();
            UIFibers.runUntilPark(() -> thread.set(Thread.currentThread()));
            assertTrue(thread.get().isVirtual());
            assertSame(ui, UI.getCurrent(), "the UI fiber's current instances are its own thread's");
        }

        /**
         * On JDK 21-23 the virtual thread pins and parks its carrier instead - the test thread,
         * holding the session lock: {@code clientRoundtrip()} would never return, hence the gate. See
         * {@code R_vt_pinning}.
         */
        @Test
        @EnabledForJreRange(minVersion = 24, disabledReason = "Parking inside synchronized pins the carrier before JEP 491 (JDK 24)")
        public void parkingInsideSynchronizedUnmounts() {
            final Object monitor = new Object();
            final CompletableFuture<String> answer = new CompletableFuture<>();
            UIFibers.runLater(() -> {
                synchronized (monitor) {
                    log.add(UIFibers.parkAndAwait(UI.getCurrent(), answer));
                }
            });
            MockVaadin.clientRoundtrip();
            assertEquals(List.of(), log, "the UI fiber must be parked inside the synchronized block");

            answer.complete("resumed");
            MockVaadin.clientRoundtrip();
            assertEquals(List.of("resumed"), log);
            assertEquals(List.of(), reportedErrors);
        }

        /**
         * The first segment mounts on the caller rather than as an access task.
         */
        @Test
        public void runUntilParkRunsNoAccessTaskQueuedEarlier() {
            UI.getCurrent().access(() -> log.add("earlier task"));
            UIFibers.runUntilPark(() -> log.add("UI fiber"));
            assertEquals(List.of("UI fiber"), log);
            MockVaadin.clientRoundtrip();
            assertEquals(List.of("UI fiber", "earlier task"), log);
        }

        /**
         * A virtual caller can't carry the UI fiber, so a platform thread does while the caller waits.
         */
        @Test
        public void runUntilParkRunsOnAVirtualThreadOutsideAUIFiber() throws InterruptedException {
            final UI ui = UI.getCurrent();
            final AtomicReference<Throwable> thrown = new AtomicReference<>();
            SessionLockTesting.withSessionLockReleased(() ->
                    Thread.ofVirtual().start(() -> ui.accessSynchronously(() -> {
                        try {
                            UIFibers.runUntilPark(() -> log.add("UI fiber"));
                            log.add("returned");
                        } catch (Throwable t) {
                            thrown.set(t);
                        }
                    })).join());
            assertNull(thrown.get());
            assertEquals(List.of("UI fiber", "returned"), log);
        }
    }
}

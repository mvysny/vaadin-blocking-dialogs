/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
package com.github.mvysny.blockingdialogs.uifiber.platform;

import com.github.mvysny.blockingdialogs.BlockingDialogs;
import com.github.mvysny.blockingdialogs.UIFibers;
import com.github.mvysny.blockingdialogs.uifiber.sessionlock.MockUIFiberServlet;
import com.github.mvysny.blockingdialogs.uifiber.spi.Completable;
import com.github.mvysny.blockingdialogs.uifiber.tck.SessionLockTesting;
import com.github.mvysny.blockingdialogs.uifiber.tck.UIFiberRunnerTck;
import com.github.mvysny.kaributesting.v10.MockVaadin;
import com.github.mvysny.kaributesting.v10.Routes;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.server.VaadinSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What only the platform runner does - the races of its lend handshake - driven through the SPI
 * under Karibu; {@link PlatformTckTest} runs the contract. The test thread holds the session lock,
 * so it is every lender: {@code runUntilFirstPark}'s caller, and the drainer of each roundtrip.
 */
public class PlatformUIFiberRunnerTest {
    private static final Routes ROUTES = new Routes().autoDiscoverViews(UIFiberRunnerTck.class.getPackageName());

    private final PlatformUIFiberRunner runner = new PlatformUIFiberRunner();

    /**
     * What the UI fibers of a test did, in order.
     */
    private final List<String> log = new CopyOnWriteArrayList<>();

    private VaadinSession session;

    @BeforeEach
    public void setupVaadin() {
        final MockUIFiberServlet servlet = new MockUIFiberServlet(ROUTES);
        MockVaadin.setup(servlet.getUiFactory(), servlet);
        session = VaadinSession.getCurrent();
    }

    @AfterEach
    public void tearDownVaadin() {
        MockVaadin.tearDown();
    }

    /**
     * A lend keyed to the fiber rather than to its {@code Completable} would wake the second park
     * with nothing to return.
     */
    @Test
    public void completingBeforeTheParkQueuesNoLendForTheNextPark() {
        final AtomicReference<Completable<String>> second = new AtomicReference<>();
        runner.runUntilFirstPark(session, () -> {
            final Completable<String> first = runner.newCompletable(session);
            first.complete("one");
            log.add(park(first));
            second.set(runner.newCompletable(session));
            log.add(park(second.get()));
        });
        MockVaadin.clientRoundtrip();
        assertEquals(List.of("one"), log);

        second.get().complete("two");
        MockVaadin.clientRoundtrip();
        assertEquals(List.of("one", "two"), log);
    }

    @Test
    public void anInterruptBeforeTheParkThrowsAtOnceKeepingTheLock() {
        runner.runUntilFirstPark(session, () -> {
            Thread.currentThread().interrupt();
            try {
                runner.newCompletable(session).park();
                log.add("returned");
            } catch (InterruptedException e) {
                log.add("interrupted, flag " + Thread.currentThread().isInterrupted());
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
        // the whole fiber ran within runUntilFirstPark: no park, no roundtrip
        assertEquals(List.of("interrupted, flag false"), log);
    }

    @Test
    public void aValueBeforeTheInterruptWinsTheFlagKept() {
        final Completable<String> wakeUp = parkAndLogFlag();
        wakeUp.complete("value");
        fiber.get().interrupt();
        MockVaadin.clientRoundtrip();
        assertEquals(List.of("value, flag true"), log);
    }

    @Test
    public void aValueAfterTheInterruptWinsTheFlagKept() {
        final Completable<String> wakeUp = parkAndLogFlag();
        fiber.get().interrupt();
        wakeUp.complete("value");
        MockVaadin.clientRoundtrip();
        assertEquals(List.of("value, flag true"), log);
    }

    /**
     * An undeploy that keeps the sessions detaches no anchor: the service's destroy - with the session
     * lock free, as at an undeploy - unwinds the fiber parked on a dialog, on the destroying thread,
     * and its thread ends.
     */
    @Test
    public void aServiceDestroyUnwindsAParkedFiber() throws Exception {
        final Dialog dialog = new Dialog();
        UIFibers.runUntilPark(() -> {
            fiber.set(Thread.currentThread());
            try {
                BlockingDialogs.showAndAwait(dialog, new CompletableFuture<>());
            } finally {
                log.add("unwound, dialog opened: " + dialog.isOpened());
            }
        });
        assertTrue(dialog.isOpened());

        final long start = System.nanoTime();
        SessionLockTesting.withSessionLockReleased(() -> session.getService().destroy());
        assertTrue(Duration.ofNanos(System.nanoTime() - start).compareTo(ServiceDestroyCleanup.TIMEOUT) < 0,
                "the destroy waited out its timeout");
        assertEquals(List.of("unwound, dialog opened: false"), log);
        fiber.get().join(Duration.ofSeconds(5));
        assertFalse(fiber.get().isAlive());
    }

    private final AtomicReference<Thread> fiber = new AtomicReference<>();

    /**
     * Starts a UI fiber that parks, then logs what the park returned and the interrupt flag.
     *
     * @return what it parks on
     */
    private Completable<String> parkAndLogFlag() {
        final AtomicReference<Completable<String>> wakeUp = new AtomicReference<>();
        runner.runUntilFirstPark(session, () -> {
            fiber.set(Thread.currentThread());
            wakeUp.set(runner.newCompletable(session));
            final String value = park(wakeUp.get());
            log.add(value + ", flag " + Thread.currentThread().isInterrupted());
        });
        return wakeUp.get();
    }

    private static <R> R park(Completable<R> wakeUp) {
        try {
            return wakeUp.park();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }
}

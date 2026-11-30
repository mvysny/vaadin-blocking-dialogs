/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
package com.github.mvysny.blockingdialogs.uifiber.tck;

import com.github.mvysny.blockingdialogs.uifiber.spi.Completable;
import com.github.mvysny.blockingdialogs.uifiber.spi.UIFiberRunnerSpi;
import com.github.mvysny.kaributesting.v10.MockVaadin;
import com.vaadin.flow.server.VaadinSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.ServiceLoader;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * What {@link UIFiberRunnerSpi}'s and {@link Completable}'s javadoc promise, the runner called
 * directly, as the API does. A bare SPI body has no current instances; the API sets them.
 */
public abstract class ContractTests {
    private final UIFiberRunnerSpi runner = ServiceLoader.load(UIFiberRunnerSpi.class).findFirst().orElseThrow();

    /**
     * What the UI fibers of a test did, in order.
     */
    private final List<String> log = new CopyOnWriteArrayList<>();

    /**
     * What escaped a {@link #runUntilFirstPark} body: the SPI's bodies throw nothing.
     */
    private final List<Throwable> bodyFailures = new CopyOnWriteArrayList<>();

    /**
     * Captured on the test thread.
     */
    private VaadinSession session;

    /**
     * @see UIFiberRunnerTck#canParkInsideMonitors()
     */
    protected abstract boolean canParkInsideMonitors();

    @BeforeEach
    public void captureSession() {
        session = VaadinSession.getCurrent();
    }

    @AfterEach
    public void expectNoBodyFailures() {
        assertEquals(List.of(), bodyFailures);
    }

    @Test
    public void returnsAtTheFirstParkAndResumesOnceCompleted() {
        final AtomicReference<Completable<String>> answer = new AtomicReference<>();
        runUntilFirstPark(() -> {
            log.add("segment");
            answer.set(runner.newCompletable(session));
            log.add("resumed: " + answer.get().park());
        });
        assertEquals(List.of("segment"), log);
        answer.get().complete("yes");
        MockVaadin.clientRoundtrip();
        assertEquals(List.of("segment", "resumed: yes"), log);
    }

    @Test
    public void aCompletedCompletableReturnsWithoutParking() {
        runUntilFirstPark(() -> {
            final Completable<String> answer = runner.newCompletable(session);
            answer.complete("done");
            log.add(answer.park());
        });
        assertEquals(List.of("done"), log);
    }

    @Test
    public void theFirstWakeUpWins() {
        runUntilFirstPark(() -> {
            final Completable<String> answer = runner.newCompletable(session);
            answer.complete("first");
            answer.complete("second");
            answer.fail(new RuntimeException("third"));
            log.add(answer.park());
        });
        assertEquals(List.of("first"), log);
    }

    @Test
    public void failWithACancellationThrowsItAsIs() {
        final CancellationException dead = new CancellationException("the wait is dead");
        final AtomicReference<Throwable> caught = new AtomicReference<>();
        runUntilFirstPark(() -> {
            final Completable<String> answer = runner.newCompletable(session);
            answer.fail(dead);
            try {
                answer.park();
            } catch (CancellationException e) {
                caught.set(e);
            }
        });
        assertSame(dead, caught.get());
    }

    @Test
    public void failWithAnyOtherCauseWrapsIt() {
        final RuntimeException boom = new RuntimeException("boom");
        final AtomicReference<Throwable> caught = new AtomicReference<>();
        runUntilFirstPark(() -> {
            final Completable<String> answer = runner.newCompletable(session);
            answer.fail(boom);
            try {
                answer.park();
            } catch (ExecutionException e) {
                caught.set(e.getCause());
            }
        });
        assertSame(boom, caught.get());
    }

    @Test
    public void aUIFiberHoldsTheLockAndKeepsItsThreadAcrossAPark() {
        final AtomicReference<Completable<String>> answer = new AtomicReference<>();
        final List<Object> seen = new CopyOnWriteArrayList<>();
        runUntilFirstPark(() -> {
            seen.add(Thread.currentThread());
            seen.add(session.hasLock());
            answer.set(runner.newCompletable(session));
            answer.get().park();
            seen.add(Thread.currentThread());
            seen.add(session.hasLock());
        });
        answer.get().complete("x");
        MockVaadin.clientRoundtrip();
        assertEquals(4, seen.size());
        assertSame(seen.get(0), seen.get(2));
        assertEquals(List.of(true, true), List.of(seen.get(1), seen.get(3)));
    }

    @Test
    public void aParkKeepsTheLocksTheUIFiberHolds() {
        final ReentrantLock lock = new ReentrantLock();
        final AtomicReference<Completable<String>> answer = new AtomicReference<>();
        runUntilFirstPark(() -> {
            lock.lock();
            try {
                answer.set(runner.newCompletable(session));
                answer.get().park();
                log.add("resumed holding the lock: " + lock.isHeldByCurrentThread());
            } finally {
                lock.unlock();
            }
        });
        assertFalse(lock.tryLock(), "the parked UI fiber holds the lock");
        answer.get().complete("x");
        MockVaadin.clientRoundtrip();
        assertEquals(List.of("resumed holding the lock: true"), log);
        assertFalse(lock.isLocked());
    }

    /**
     * A contender stays blocked until the woken UI fiber leaves {@code synchronized}.
     */
    @Test
    public void aParkKeepsTheMonitorsTheUIFiberHolds() throws InterruptedException {
        assumeTrue(canParkInsideMonitors(), "a UI fiber parking inside synchronized would hang this JVM");
        final Object monitor = new Object();
        final AtomicReference<Completable<String>> answer = new AtomicReference<>();
        runUntilFirstPark(() -> {
            synchronized (monitor) {
                answer.set(runner.newCompletable(session));
                answer.get().park();
                log.add("resumed");
            }
        });
        final Thread contender = Thread.ofPlatform().start(() -> {
            synchronized (monitor) {
                log.add("contender");
            }
        });
        SessionLockTesting.awaitState(contender, Thread.State.BLOCKED, "the parked UI fiber holds the monitor");
        answer.get().complete("x");
        MockVaadin.clientRoundtrip();
        contender.join(TimeUnit.SECONDS.toMillis(5));
        assertEquals(List.of("resumed", "contender"), log);
    }

    @Test
    public void runUntilFirstParkRefusesACallerWithoutTheLock() throws InterruptedException {
        final AtomicReference<Throwable> thrown = new AtomicReference<>();
        final Thread thread = Thread.ofPlatform().start(() -> {
            try {
                runner.runUntilFirstPark(session, () -> log.add("ran"));
            } catch (Throwable t) {
                thrown.set(t);
            }
        });
        thread.join();
        assertInstanceOf(IllegalStateException.class, thrown.get());
        assertEquals(List.of(), log);
    }

    @Test
    public void runUntilFirstParkRefusesACallerInsideAUIFiber() {
        final AtomicReference<Throwable> thrown = new AtomicReference<>();
        runUntilFirstPark(() -> {
            try {
                runner.runUntilFirstPark(session, () -> log.add("ran"));
            } catch (IllegalStateException e) {
                thrown.set(e);
            }
        });
        assertNotNull(thrown.get());
        assertEquals(List.of(), log);
    }

    @Test
    public void newCompletableRefusesACallerOutsideAUIFiber() {
        assertThrows(IllegalStateException.class, () -> runner.newCompletable(session));
    }

    @Test
    public void parkRefusesAnotherThread() {
        final AtomicReference<Completable<String>> answer = new AtomicReference<>();
        runUntilFirstPark(() -> answer.set(runner.newCompletable(session)));
        assertThrows(IllegalStateException.class, () -> answer.get().park());
    }

    @Test
    public void parkRefusesASecondPark() {
        final AtomicReference<Throwable> thrown = new AtomicReference<>();
        runUntilFirstPark(() -> {
            final Completable<String> answer = runner.newCompletable(session);
            answer.complete("x");
            answer.park();
            try {
                answer.park();
            } catch (IllegalStateException e) {
                thrown.set(e);
            }
        });
        assertNotNull(thrown.get());
    }

    /**
     * {@link UIFiberRunnerSpi#runUntilFirstPark} on the current session, collecting what escapes
     * {@code body} into {@link #bodyFailures}.
     */
    private void runUntilFirstPark(Body body) {
        runner.runUntilFirstPark(session, () -> {
            try {
                body.run();
            } catch (Throwable t) {
                bodyFailures.add(t);
            }
        });
    }

    @FunctionalInterface
    private interface Body {
        void run() throws Exception;
    }
}

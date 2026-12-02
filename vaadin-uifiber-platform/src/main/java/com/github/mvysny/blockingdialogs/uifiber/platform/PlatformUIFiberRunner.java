/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
package com.github.mvysny.blockingdialogs.uifiber.platform;

import com.github.mvysny.blockingdialogs.uifiber.sessionlock.SessionLockCheck;
import com.github.mvysny.blockingdialogs.uifiber.sessionlock.UIFiberSessionLock;
import com.github.mvysny.blockingdialogs.uifiber.sessionlock.UIFiberVaadinServlet;
import com.github.mvysny.blockingdialogs.uifiber.spi.Completable;
import com.github.mvysny.blockingdialogs.uifiber.spi.UIFiberRunnerSpi;
import com.vaadin.flow.server.VaadinSession;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The platform-thread runner: each UI fiber is a platform thread of its own, which runs only while a
 * thread holding the session lock <i>lends</i> it the lock and waits. The lender is
 * {@code runUntilFirstPark}'s caller for the first segment, and the drainer of the access task a
 * {@code complete()} queued for every later one; meanwhile {@link UIFiberSessionLock} makes the
 * fiber the lock's co-owner. A {@code park()} hands the turn back, so the lock never goes free
 * between a lend and the segment it runs.
 * <p>
 * Registered in {@code META-INF/services}; app code calls {@code vaadin-blocking-dialogs}. The app
 * must serve itself from a {@link UIFiberVaadinServlet}, or install {@link UIFiberSessionLock}
 * itself - checked at session init by {@link SessionLockCheck}, and by every
 * {@link #runUntilFirstPark}.
 * <p>
 * Thread-safe, and stateless app-wide.
 */
public final class PlatformUIFiberRunner implements UIFiberRunnerSpi {
    /**
     * Numbers the UI fibers' threads: the runner never sees a UI to name them after.
     */
    private static final AtomicLong fiberCount = new AtomicLong();

    /**
     * Called by {@link java.util.ServiceLoader}.
     */
    public PlatformUIFiberRunner() {
    }

    /**
     * {@inheritDoc}
     * <p>
     * Any thread can lend, a virtual one included, so the "a thread the runner can't carry" check
     * never throws.
     */
    @Override
    public void runUntilFirstPark(VaadinSession session, Runnable body) {
        Objects.requireNonNull(body);
        if (!session.hasLock()) {
            throw new IllegalStateException(Thread.currentThread() + " doesn't hold the lock of " + session
                    + ", so it can't start a UI fiber there");
        }
        if (UIFiberSessionLock.isUIFiber()) {
            throw new IllegalStateException(Thread.currentThread() + " runs a UI fiber, so it can't start"
                    + " another one: the new one would need the lock this one holds");
        }
        final UIFiberSessionLock lock = UIFiberSessionLock.of(session.getLockInstance());
        new Fiber(session, lock, "blocking-dialogs-ui-fiber-" + fiberCount.incrementAndGet(), body).start();
    }

    @Override
    public <R> Completable<R> newCompletable(VaadinSession session) {
        if (!UIFiberSessionLock.isUIFiberOf(session.getLockInstance())
                || !(Thread.currentThread() instanceof FiberThread)) {
            throw new IllegalStateException(Thread.currentThread() + " isn't a running UI fiber of " + session
                    + ", so it can't park");
        }
        return new WakeUp<>(((FiberThread) Thread.currentThread()).fiber);
    }

    /**
     * A UI fiber's thread, which wakes the fiber when interrupted inside {@code park()}.
     *
     * @implNote A subclass, since the interrupt has to queue the fiber's lend on the interrupting
     * thread, before {@link #interrupt()} returns - as loom's interrupted virtual thread queues its
     * continuation - for the interrupter's next drain to run it. Done by the woken fiber, it would
     * race that drain.
     */
    private static final class FiberThread extends Thread {
        final Fiber fiber;

        FiberThread(Fiber fiber, String name, Runnable task) {
            super(task, name);
            this.fiber = fiber;
            setDaemon(true);
        }

        @Override
        public void interrupt() {
            super.interrupt();
            fiber.lendOnInterrupt();
        }
    }

    /**
     * A UI fiber and the turn its thread and its lender take: exactly one of them runs.
     */
    private static final class Fiber {
        private final VaadinSession session;
        final FiberThread thread;

        /**
         * Guards every field below, and those of the fiber's {@link WakeUp}s.
         */
        final ReentrantLock state = new ReentrantLock();
        final Condition turnChanged = state.newCondition();

        /**
         * Whether the fiber has the turn - runs, its lender waiting - rather than its lender.
         */
        boolean fibersTurn;

        /**
         * What the fiber is parked on; {@code null} while it runs, and after it ends.
         */
        @Nullable WakeUp<?> parkedOn;

        Fiber(VaadinSession session, UIFiberSessionLock lock, String name, Runnable body) {
            this.session = session;
            thread = new FiberThread(this, name, () -> {
                UIFiberSessionLock.enterUIFiber(lock);
                try {
                    body.run();
                } finally {
                    // before the hand back: the lender may release the lock the moment it's back
                    UIFiberSessionLock.exitUIFiber();
                    handBack();
                }
            });
        }

        /**
         * Starts the fiber, lending it the calling thread's lock, and returns once it parks or ends.
         */
        void start() {
            state.lock();
            try {
                fibersTurn = true;
                thread.start();
                awaitHandBack();
            } finally {
                state.unlock();
            }
        }

        /**
         * Lends the calling thread's lock to the fiber parked on {@code wakeUp}, and returns once it
         * parks again or ends; does nothing if it's no longer parked there. Run as an access task.
         */
        void lend(WakeUp<?> wakeUp) {
            state.lock();
            try {
                if (parkedOn != wakeUp) {
                    return;
                }
                fibersTurn = true;
                turnChanged.signalAll();
                awaitHandBack();
            } finally {
                state.unlock();
            }
        }

        /**
         * Waits, ignoring interrupts - the lender mustn't let go of the lock meanwhile - and
         * restoring the flag after, as {@link Condition#awaitUninterruptibly()} does.
         */
        private void awaitHandBack() {
            while (fibersTurn) {
                turnChanged.awaitUninterruptibly();
            }
        }

        /**
         * Gives the turn back to the lender; called by the fiber, at its end.
         */
        private void handBack() {
            state.lock();
            try {
                fibersTurn = false;
                turnChanged.signalAll();
            } finally {
                state.unlock();
            }
        }

        /**
         * Queues the lend of a fiber parked when its thread got interrupted, for {@code park()} to
         * throw inside it; called on the interrupting thread.
         */
        void lendOnInterrupt() {
            final WakeUp<?> wakeUp;
            state.lock();
            try {
                wakeUp = parkedOn;
                if (wakeUp == null || !wakeUp.claimLend()) {
                    return;
                }
            } finally {
                state.unlock();
            }
            session.access(() -> lend(wakeUp));
        }
    }

    /**
     * A park until a lend: {@code park()} hands the turn back and waits for it, and
     * {@code complete()} queues the lend as an access task - only if the fiber is parked on this very
     * wake-up, so that no lend outlives its park and wakes a later one.
     */
    private static final class WakeUp<R> implements Completable<R> {
        private final Fiber fiber;

        // all guarded by fiber.state
        private boolean done;
        private @Nullable R value;
        private @Nullable Throwable failure;
        private boolean parked;
        private boolean lendClaimed;

        WakeUp(Fiber fiber) {
            this.fiber = fiber;
        }

        @Override
        public void complete(@Nullable R value) {
            settle(value, null);
        }

        @Override
        public void fail(Throwable cause) {
            settle(null, Objects.requireNonNull(cause));
        }

        private void settle(@Nullable R value, @Nullable Throwable failure) {
            fiber.state.lock();
            try {
                if (done) {
                    return;
                }
                done = true;
                this.value = value;
                this.failure = failure;
                if (!claimLend()) {
                    return;
                }
            } finally {
                fiber.state.unlock();
            }
            fiber.session.access(() -> fiber.lend(this));
        }

        /**
         * @return whether the caller is to queue the fiber's lend: it's parked here, and nobody
         * queued one yet. Called holding {@code fiber.state}.
         */
        boolean claimLend() {
            if (fiber.parkedOn != this || lendClaimed) {
                return false;
            }
            lendClaimed = true;
            return true;
        }

        @Override
        public @Nullable R park() throws ExecutionException, InterruptedException {
            if (Thread.currentThread() != fiber.thread) {
                throw new IllegalStateException(Thread.currentThread() + " can't park on a Completable of " + fiber.thread);
            }
            fiber.state.lock();
            try {
                if (parked) {
                    throw new IllegalStateException("This Completable was parked on before");
                }
                parked = true;
                if (!done) {
                    if (Thread.interrupted()) {
                        throw new InterruptedException();
                    }
                    // the pretend hold stays: nothing runs on this thread until the next lend
                    fiber.parkedOn = this;
                    fiber.fibersTurn = false;
                    fiber.turnChanged.signalAll();
                    while (!fiber.fibersTurn) {
                        fiber.turnChanged.awaitUninterruptibly();
                    }
                    fiber.parkedOn = null;
                    if (!done) {
                        // lent by lendOnInterrupt(); a value that came meanwhile wins, the flag kept
                        Thread.interrupted();
                        throw new InterruptedException();
                    }
                }
                if (failure instanceof CancellationException) {
                    throw (CancellationException) failure;
                }
                if (failure != null) {
                    throw new ExecutionException(failure);
                }
                return value;
            } finally {
                fiber.state.unlock();
            }
        }
    }
}

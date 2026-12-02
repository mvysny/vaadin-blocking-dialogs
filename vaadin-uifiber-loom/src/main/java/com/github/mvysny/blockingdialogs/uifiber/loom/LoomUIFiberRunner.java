/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
package com.github.mvysny.blockingdialogs.uifiber.loom;

import com.github.mvysny.blockingdialogs.uifiber.sessionlock.SessionLockCheck;
import com.github.mvysny.blockingdialogs.uifiber.sessionlock.UIFiberSessionLock;
import com.github.mvysny.blockingdialogs.uifiber.sessionlock.UIFiberVaadinServlet;
import com.github.mvysny.blockingdialogs.uifiber.spi.Completable;
import com.github.mvysny.blockingdialogs.uifiber.spi.UIFiberRunnerSpi;
import com.vaadin.flow.server.VaadinSession;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The loom runner: each UI fiber is a virtual thread whose continuations run as the session's access
 * tasks, so the carrier holds the session lock while the UI fiber is mounted. A park is a
 * {@link CompletableFuture#get()}: the virtual thread unmounts, the access task ends, and the lock's
 * release pushes the dialog to the browser; completing it queues the next continuation as another
 * access task. IO, {@code sleep} and contended locks hold the carrier and the lock, as on a platform
 * thread; only {@code park()} frees both - the SPI's "The lock".
 * <p>
 * Registered in {@code META-INF/services}; app code calls {@code vaadin-blocking-dialogs}. The app must
 * <ul>
 *     <li>serve itself from a {@link UIFiberVaadinServlet}, or install {@link UIFiberSessionLock}
 *     itself - checked at session init by {@link SessionLockCheck}, and by every
 *     {@link #runUntilFirstPark};</li>
 *     <li>run on Java 24+ ({@link #ALLOW_PINNING_JDK} overrides that, checked at startup), with
 *     {@code --add-opens java.base/java.lang=ALL-UNNAMED};</li>
 *     <li>serve HTTP requests from platform threads - with Vaadin Boot,
 *     {@code useVirtualThreadsIfAvailable(false)}, until virtual ones are checked in a real
 *     container: there a platform thread carries each segment of a UI fiber while the request
 *     thread waits.</li>
 * </ul>
 * A UI fiber holding the lock outside {@code park()} for long WARNs with its stack, which
 * {@code jstack} doesn't show; see {@link #LOCK_HOLD_WARN_SECONDS}.
 * <p>
 * Thread-safe, and stateless app-wide.
 */
public final class LoomUIFiberRunner implements UIFiberRunnerSpi {
    /**
     * The system property that lets the runner start on Java 21-23, where a UI fiber parking inside
     * {@code synchronized} deadlocks its session - for apps stuck on 21 LTS that accept the risk.
     */
    public static final String ALLOW_PINNING_JDK = "blockingdialogs.uifiber.loom.allowPinningJdk";

    /**
     * The system property with the seconds a UI fiber may hold the session lock outside
     * {@code park()} - on IO, {@code sleep}, a lock - before a WARN with its stack, repeated at 3x, 9x
     * that and so on; 10 by default, 0 disables. A long query WARNs too, rightly: it freezes the
     * session.
     */
    public static final String LOCK_HOLD_WARN_SECONDS = "blockingdialogs.uifiber.loom.lockHoldWarnSeconds";

    /**
     * Numbers the UI fibers' virtual threads: the runner never sees a UI to name them after.
     */
    private static final AtomicLong fiberCount = new AtomicLong();

    /**
     * Called by {@link java.util.ServiceLoader}.
     *
     * @throws IllegalStateException on Java 21-23 without {@link #ALLOW_PINNING_JDK}, if the JDK
     *                               internals the runner reflects into are out of reach, or if
     *                               {@link Thread#start()} doesn't submit on the caller.
     */
    public LoomUIFiberRunner() {
        checkJdk(Runtime.version().feature(), Boolean.getBoolean(ALLOW_PINNING_JDK));
        LoomUtils.checkAvailable();
    }

    /**
     * @throws IllegalStateException if {@code feature} pins, unless {@code allowPinning}.
     */
    static void checkJdk(int feature, boolean allowPinning) {
        if (feature < 24 && !allowPinning) {
            throw new IllegalStateException("The loom UI fiber runner needs Java 24+, this is Java " + feature
                    + ". Before JEP 491 a virtual thread parking inside synchronized pins its carrier, and a UI fiber"
                    + " doing so deadlocks its whole Vaadin session - JDK-internal monitors included."
                    + " Run on Java 24+, or accept the risk with -D" + ALLOW_PINNING_JDK + "=true");
        }
    }

    /**
     * {@inheritDoc}
     * <p>
     * The first segment runs from inside {@link Thread#start()}, on the calling thread - on a
     * platform thread while a virtual caller waits. Any thread can carry a UI fiber, so the
     * "a thread the runner can't carry" check never throws.
     *
     * @throws IllegalStateException as {@link UIFiberRunnerSpi#runUntilFirstPark} says; also if this
     *                               JDK's {@link Thread#start()} submitted the UI fiber's start
     *                               elsewhere, which the startup check missed: the UI fiber then runs
     *                               at the session's next drain of access tasks.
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
        final String name = "blocking-dialogs-ui-fiber-" + fiberCount.incrementAndGet();
        new SessionCarrier(session, lock, name, body).start();
    }

    @Override
    public <R> Completable<R> newCompletable(VaadinSession session) {
        if (!UIFiberSessionLock.isUIFiberOf(session.getLockInstance())) {
            throw new IllegalStateException(Thread.currentThread() + " isn't a running UI fiber of " + session
                    + ", so it can't park");
        }
        return new WakeUp<>(SessionCarrier.current());
    }

    /**
     * A park on a {@link CompletableFuture}: {@code get()} unmounts the UI fiber's virtual thread,
     * and completing the future submits its continuation to the {@link SessionCarrier}.
     */
    private static final class WakeUp<R> implements Completable<R> {
        private final CompletableFuture<R> future = new CompletableFuture<>();

        /**
         * The carrier of the UI fiber, the only one allowed to {@link #park()}.
         */
        private final SessionCarrier carrier;

        /**
         * Touched by the UI fiber only.
         */
        private boolean parked;

        WakeUp(SessionCarrier carrier) {
            this.carrier = carrier;
        }

        @Override
        public void complete(@Nullable R value) {
            future.complete(value);
        }

        @Override
        public void fail(Throwable cause) {
            future.completeExceptionally(Objects.requireNonNull(cause));
        }

        /**
         * @implNote Unwraps a {@link CancellationException}: JDK 23+ {@code get()} throws a new one,
         * the cause {@link #fail} got attached, where older JDKs throw that cause as-is.
         */
        @Override
        public @Nullable R park() throws ExecutionException, InterruptedException {
            if (Thread.currentThread() != carrier.fiber) {
                throw new IllegalStateException(Thread.currentThread() + " can't park on a Completable of " + carrier.fiber);
            }
            if (parked) {
                throw new IllegalStateException("This Completable was parked on before");
            }
            parked = true;
            carrier.releasing = true;
            try {
                return future.get();
            } catch (CancellationException e) {
                throw e.getCause() instanceof CancellationException cause ? cause : e;
            } finally {
                carrier.releasing = false;
            }
        }
    }

    /**
     * Runs a UI fiber's continuations as access tasks of its session - of the session rather than the
     * UI, since a UI fiber follows its anchor to a new UI on a {@code @PreserveOnRefresh} reload. One
     * access task carries the UI fiber from one {@code park()} to the next: an unmount for anything
     * else - IO, {@code sleep}, a contended lock - keeps the task, and so the lock, waiting for the UI
     * fiber's next continuation (see {@code D_loom_holds_the_lock}).
     */
    static final class SessionCarrier implements Executor {
        /**
         * The carrier of the UI fiber running on the current thread.
         */
        private static final ThreadLocal<SessionCarrier> current = new ThreadLocal<>();

        private final VaadinSession session;

        /**
         * The UI fiber's virtual thread, unstarted until {@code runUntilFirstPark} starts it.
         */
        final Thread fiber;

        private final LockHoldWatchdog handoff;

        /**
         * The thread that created this carrier, holding the session lock: the one submit that mounts
         * in place - the UI fiber's start - must come from it. {@code null} once that submit came, or
         * {@link #start} returned. Volatile: the later submits come from whichever thread unparks the
         * UI fiber.
         */
        private volatile @Nullable Thread startingThread = Thread.currentThread();

        /**
         * Whether the UI fiber is inside {@code park()}, or not running yet, so its next submit queues an
         * access task and its next unmount ends that task, releasing the lock. Written by the UI fiber
         * alone, read by whichever thread resubmits it.
         */
        volatile boolean releasing = true;

        /**
         * @param lock {@code session}'s lock
         */
        SessionCarrier(VaadinSession session, UIFiberSessionLock lock, String name, Runnable body) {
            this.session = session;
            fiber = LoomUtils.newVirtualThread(this, name, () -> {
                releasing = false;
                current.set(this);
                UIFiberSessionLock.enterUIFiber(lock);
                try {
                    body.run();
                } finally {
                    UIFiberSessionLock.exitUIFiber();
                    current.remove();
                }
            });
            handoff = LockHoldWatchdog.of(fiber);
        }

        /**
         * The carrier of the calling thread, which must be a UI fiber of this runner.
         */
        static SessionCarrier current() {
            return Objects.requireNonNull(current.get(),
                    () -> Thread.currentThread() + " isn't a UI fiber of the loom runner");
        }

        /**
         * Starts the UI fiber, its first segment carried by the calling thread - the one that created
         * this carrier.
         *
         * @throws IllegalStateException if {@link Thread#start()} didn't submit on
         *                               {@link #startingThread} before returning ({@code R_vt_scheduler}):
         *                               the UI fiber then waits in the access queue, rather than run
         *                               without the session lock.
         */
        void start() {
            fiber.start();
            final boolean mountedHere = startingThread == null;
            startingThread = null;
            if (!mountedHere) {
                throw LoomUtils.startOffTheCaller("This UI fiber runs at the session's next drain of access tasks instead.");
            }
        }

        /**
         * Queues {@code continuation} as an access task - or mounts it at once for the UI fiber's
         * start submitted on {@link #startingThread}, which holds the lock; or hands it to the carrier
         * still holding the lock, for an unmount other than a park. Called on whichever thread starts
         * or unparks the UI fiber.
         */
        @Override
        public void execute(Runnable continuation) {
            if (startingThread == Thread.currentThread()) {
                startingThread = null;
                mount(continuation);
                return;
            }
            if (!releasing) {
                handoff.offer(continuation);
                return;
            }
            session.access(() -> mount(continuation));
        }

        /**
         * Runs the UI fiber from {@code continuation} until it parks or ends, on the thread draining
         * the access queue - whichever thread releases the session lock last - or on
         * {@code runUntilFirstPark()}'s caller. A continuation can't mount on a virtual thread
         * ({@code WrongThreadException}), so on a virtual drainer - a background virtual thread calling
         * {@code ui.access()}, a virtual request thread - a platform thread carries it while the drainer
         * waits, holding the session lock: the UI fiber still runs before the lock is really released,
         * as on a platform drainer.
         *
         * @implNote Not a handoff that takes the lock once the drainer lets go: the drainer's push
         * and a queued request would then get in before the UI fiber's segment. {@code join()}, as it
         * waits even when interrupted - the drainer mustn't let go of the lock meanwhile - and restores
         * the interrupt flag afterwards.
         */
        private void mount(Runnable continuation) {
            if (Thread.currentThread().isVirtual()) {
                CompletableFuture.runAsync(() -> carry(continuation), LoomUtils.CARRIERS).join();
            } else {
                carry(continuation);
            }
        }

        /**
         * Runs {@code continuation}, then each next one {@link #handoff} brings, until the UI fiber
         * parks or ends. A continuation returns at the UI fiber's unmount, its bookkeeping done, so
         * {@link #releasing} and the fiber's state are settled by then.
         */
        private void carry(Runnable continuation) {
            Runnable next = continuation;
            while (true) {
                next.run();
                if (releasing || fiber.getState() == Thread.State.TERMINATED) {
                    return;
                }
                next = handoff.take();
            }
        }
    }
}

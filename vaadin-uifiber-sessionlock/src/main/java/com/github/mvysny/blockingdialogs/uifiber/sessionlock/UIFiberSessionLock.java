/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
package com.github.mvysny.blockingdialogs.uifiber.sessionlock;

import com.vaadin.flow.server.VaadinService;
import com.vaadin.flow.server.VaadinSession;
import com.vaadin.flow.server.WrappedSession;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The Vaadin session lock, made safe to take from a UI fiber. {@link UIFiberVaadinServlet} installs
 * it; a service class of the app's own routes {@link VaadinService#getSessionLock(WrappedSession)}
 * through {@link #wrap}:
 *
 * <pre>{@code
 * protected Lock getSessionLock(WrappedSession wrappedSession) {
 *     return UIFiberSessionLock.wrap(this, wrappedSession, super.getSessionLock(wrappedSession));
 * }
 * }</pre>
 *
 * A UI fiber runs under the session lock without ever holding it: each of its segments runs while
 * another thread holds the lock on its behalf - a virtual thread's carrier, say, or a thread that
 * lends a platform thread its turn and waits - and that thread may differ from one segment to the
 * next. {@link ReentrantLock} keys on {@link Thread} identity, so a fiber taking the lock itself would
 * wait for a thread that waits for it, deadlocking the session ({@code R_vt_lock_identity}). So on a
 * thread a runner marked with {@link #enterUIFiber} every operation here is bookkeeping only
 * ("pretend mode"): the fiber co-owns the lock its holder holds. Every other thread gets the real
 * lock.
 * <p>
 * Its static methods other than {@link #wrap} are for runners; no app calls them.
 *
 * @implNote Delegates rather than replaces, so Vaadin's own {@code InstrumentedReentrantLock} keeps
 * firing {@code SessionLockListener} events for the acquisitions that really happen. Pretend mode
 * fires nothing on purpose: the real outermost acquire/release is the holder's, and a pretend hold
 * sits strictly inside that window.
 * <p>
 * The price of delegating is {@link #hasQueuedThreads()} and friends, which are {@code final} and so
 * report this wrapper's forever-empty queue. That costs {@code VaadinService.isUIActive()} the grace
 * period it grants a UI while somebody waits for the session lock.
 */
public final class UIFiberSessionLock extends ReentrantLock {
    private final ReentrantLock delegate;

    /**
     * The pretend hold of the UI fiber on this thread; {@code null} on every other thread.
     * Static so that it survives session serialization - the lock itself is stored as a session
     * attribute.
     */
    private static final ThreadLocal<PretendHold> pretendHold = new ThreadLocal<>();

    private UIFiberSessionLock(ReentrantLock delegate) {
        this.delegate = Objects.requireNonNull(delegate);
    }

    /**
     * Returns the wrapper for {@code lock}, installing it into the session so that everybody -
     * {@link VaadinSession#getLockInstance()} included - ends up with this one instance.
     *
     * @param lock whatever {@link VaadinService#getSessionLock(WrappedSession)} found, possibly
     *             {@code null} before the session has a lock at all
     * @return the wrapper, or {@code null} if {@code lock} was {@code null}
     */
    @Nullable
    public static Lock wrap(VaadinService service, WrappedSession wrappedSession,
                            @Nullable Lock lock) {
        if (lock == null || lock instanceof UIFiberSessionLock) {
            return lock;
        }
        // mirrors VaadinService.getLockAttributeName(), which is private
        final String attributeName = service.getServiceName() + ".lock";
        // VaadinService.lockSession() creates the session lock under this very monitor. Share it:
        // two requests racing on a fresh session must not install two wrappers, since
        // VaadinSession.refreshLock() asserts that the lock instance never changes.
        synchronized (VaadinService.class) {
            final Object current = wrappedSession.getAttribute(attributeName);
            if (current instanceof UIFiberSessionLock) {
                return (Lock) current;
            }
            final UIFiberSessionLock wrapper = new UIFiberSessionLock((ReentrantLock) lock);
            wrappedSession.setAttribute(attributeName, wrapper);
            return wrapper;
        }
    }

    /**
     * Marks the calling thread as a UI fiber's, co-owning {@code sessionLock} while another thread
     * holds it on the fiber's behalf. Call it on the fiber's thread before its body, and
     * {@link #exitUIFiber} after it - before the holder may let go of the lock.
     *
     * @param sessionLock {@link VaadinSession#getLockInstance()}
     */
    public static void enterUIFiber(UIFiberSessionLock sessionLock) {
        pretendHold.set(new PretendHold(sessionLock));
    }

    public static void exitUIFiber() {
        pretendHold.remove();
    }

    /**
     * Whether the calling thread is a UI fiber's, of any session.
     */
    public static boolean isUIFiber() {
        return pretendHold.get() != null;
    }

    /**
     * Whether the calling thread is a UI fiber's, of the session {@code sessionLock} belongs to.
     */
    public static boolean isUIFiberOf(Lock sessionLock) {
        return sessionLock instanceof UIFiberSessionLock lock && lock.currentHold() != null;
    }

    /**
     * @throws IllegalStateException if {@code sessionLock} isn't a {@link UIFiberSessionLock},
     *                               naming the fix.
     */
    public static UIFiberSessionLock of(Lock sessionLock) {
        if (!(sessionLock instanceof UIFiberSessionLock)) {
            throw new IllegalStateException("Expected " + UIFiberSessionLock.class.getSimpleName()
                    + " but got " + sessionLock.getClass().getName() + ": serve the app from a subclass of "
                    + UIFiberVaadinServlet.class.getSimpleName() + ", or route your VaadinService's"
                    + " getSessionLock() through UIFiberSessionLock.wrap()");
        }
        return (UIFiberSessionLock) sessionLock;
    }

    /**
     * @return the pretend hold if the caller is a UI fiber of <em>this</em> lock's
     * session, {@code null} otherwise - pretend mode is on exactly when it's non-null
     */
    private @Nullable PretendHold currentHold() {
        final PretendHold hold = pretendHold.get();
        return hold != null && hold.lock == this ? hold : null;
    }

    @Override
    public void lock() {
        final PretendHold hold = currentHold();
        if (hold != null) {
            hold.depth++;
        } else {
            delegate.lock();
        }
    }

    @Override
    public void lockInterruptibly() throws InterruptedException {
        final PretendHold hold = currentHold();
        if (hold != null) {
            // a real lockInterruptibly() throws even when the acquire wouldn't have blocked
            if (Thread.interrupted()) {
                throw new InterruptedException();
            }
            hold.depth++;
        } else {
            delegate.lockInterruptibly();
        }
    }

    @Override
    public boolean tryLock() {
        final PretendHold hold = currentHold();
        if (hold != null) {
            hold.depth++;
            return true;
        }
        return delegate.tryLock();
    }

    @Override
    public boolean tryLock(long timeout, TimeUnit unit) throws InterruptedException {
        final PretendHold hold = currentHold();
        if (hold != null) {
            hold.depth++;
            return true;
        }
        return delegate.tryLock(timeout, unit);
    }

    /**
     * @throws IllegalStateException in pretend mode, with no pretend hold left to release. A UI fiber
     *                               can't hand the lock back - its holder owns it until the fiber
     *                               parks or ends - and doesn't need to: parking already releases
     *                               it.
     */
    @Override
    public void unlock() {
        final PretendHold hold = currentHold();
        if (hold != null) {
            if (hold.depth == 0) {
                throw new IllegalStateException("The Vaadin session lock can't be fully unlocked from a UI fiber");
            }
            hold.depth--;
        } else {
            delegate.unlock();
        }
    }

    /**
     * @throws UnsupportedOperationException in pretend mode - awaiting would try to release the
     *                                       lock on behalf of its holder and fail with
     *                                       {@link IllegalMonitorStateException}
     */
    @Override
    public Condition newCondition() {
        if (currentHold() != null) {
            throw new UnsupportedOperationException("Conditions on the Vaadin session lock are not available in a UI fiber");
        }
        return delegate.newCondition();
    }

    /**
     * @return in pretend mode, the number of pretend holds plus two
     * @implNote The {@code +2} keeps {@link VaadinSession#unlock()} off its {@code holdCount == 1}
     * "ultimate release" branch in a UI fiber. That branch runs the pending access tasks and pushes
     * to every UI - the holder's job - and it runs <em>before</em> {@link #unlock()} can
     * reject an unbalanced call, so reporting 1 would fire it on the way to the exception.
     */
    @Override
    public int getHoldCount() {
        final PretendHold hold = currentHold();
        return hold != null ? hold.depth + 2 : delegate.getHoldCount();
    }

    /**
     * @return {@code true} in pretend mode; this is what makes {@link VaadinSession#hasLock()} tell
     * the truth in a UI fiber
     */
    @Override
    public boolean isHeldByCurrentThread() {
        return currentHold() != null || delegate.isHeldByCurrentThread();
    }

    @Override
    public boolean isLocked() {
        return delegate.isLocked();
    }

    @Override
    public boolean hasWaiters(Condition condition) {
        return delegate.hasWaiters(condition);
    }

    @Override
    public int getWaitQueueLength(Condition condition) {
        return delegate.getWaitQueueLength(condition);
    }

    @Override
    public String toString() {
        final PretendHold hold = currentHold();
        return getClass().getSimpleName() + "(" + delegate + (hold != null ? ", pretend depth " + hold.depth : "") + ")";
    }

    /**
     * How many times the UI fiber has called {@link #lock()} on top of the hold its holder already
     * has.
     */
    private static final class PretendHold {
        private final UIFiberSessionLock lock;
        private int depth;

        private PretendHold(UIFiberSessionLock lock) {
            this.lock = lock;
        }
    }
}

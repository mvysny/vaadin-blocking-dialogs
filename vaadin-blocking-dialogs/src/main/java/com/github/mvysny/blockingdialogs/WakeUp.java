/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
package com.github.mvysny.blockingdialogs;

import com.github.mvysny.blockingdialogs.uifiber.spi.Completable;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.ExecutionException;

/**
 * The runner's {@link Completable}, also recording the waker's {@link CurrentRequest}, which the
 * woken UI fiber binds once its park returns. Every wake passes through the API, so this is the one
 * place to capture it.
 * <p>
 * The first {@link #complete} or {@link #fail} wins, as the runner's does. Both are called holding
 * the session lock, and the UI fiber holds it again once its park returns: the lock guards the
 * fields.
 */
final class WakeUp<T extends @Nullable Object> implements Completable<T> {
    private final Completable<T> runners;
    private boolean woken;
    @Nullable
    private CurrentRequest waker;

    WakeUp(Completable<T> runners) {
        this.runners = runners;
    }

    @Override
    public void complete(@Nullable T value) {
        recordWaker();
        runners.complete(value);
    }

    @Override
    public void fail(Throwable cause) {
        recordWaker();
        runners.fail(cause);
    }

    @Override
    public @Nullable T park() throws ExecutionException, InterruptedException {
        return runners.park();
    }

    /**
     * @return what the waker saw, {@link CurrentRequest#NONE} if nothing woke the UI fiber - an
     * interrupted park. Forgets it: the bound instances hold it from then on, weakly.
     */
    CurrentRequest takeWaker() {
        final CurrentRequest result = waker == null ? CurrentRequest.NONE : waker;
        waker = null;
        return result;
    }

    private void recordWaker() {
        if (!woken) {
            woken = true;
            waker = CurrentRequest.capture();
        }
    }
}

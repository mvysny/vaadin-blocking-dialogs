/*
 * Copyright 2026 Martin Vysny
 *
 * Licensed under the Apache License, Version 2.0. See the LICENSE file in the
 * project root for the full license text.
 */
package com.github.mvysny.blockingdialogs;

import com.github.mvysny.blockingdialogs.ThreadLocalCarrier.Snapshot;
import com.vaadin.flow.internal.CurrentInstance;
import com.vaadin.flow.server.VaadinRequest;
import com.vaadin.flow.server.VaadinResponse;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The request and response current on one thread, and the thread-locals the app's
 * {@link ThreadLocalCarrier} captured there, carried over to a UI fiber's: those of whoever started it
 * or last woke it, see {@link UIFibers}.
 * <p>
 * Holds all strongly, where {@link CurrentInstance} holds the request weakly: keep one only until it
 * is bound, or a parked UI fiber keeps a request the container has recycled.
 */
record CurrentRequest(@Nullable VaadinRequest request, @Nullable VaadinResponse response,
                      @Nullable Snapshot carried) {
    static final CurrentRequest NONE = new CurrentRequest(null, null, null);
    private static final Logger log = LoggerFactory.getLogger(CurrentRequest.class);
    /**
     * What the bound {@link #carried} made current, for {@link #unbind()} to close.
     */
    private static final ThreadLocal<AutoCloseable> carriedScope = new ThreadLocal<>();

    /**
     * Asks the carrier only in a request: the thread that drains an access task may be serving
     * another session's, whose thread-locals must not reach this session's UI fiber.
     */
    static CurrentRequest capture() {
        final VaadinRequest request = VaadinRequest.getCurrent();
        final ThreadLocalCarrier carrier = UIFibers.threadLocalCarrier();
        return new CurrentRequest(request, VaadinResponse.getCurrent(),
                request == null || carrier == null ? null : capture(carrier));
    }

    /**
     * Makes all current on the calling thread, a UI fiber's, until {@link #unbind()}.
     */
    void bind() {
        CurrentInstance.set(VaadinRequest.class, request);
        CurrentInstance.set(VaadinResponse.class, response);
        if (carried != null) {
            try {
                carriedScope.set(carried.makeCurrent());
            } catch (RuntimeException e) {
                log.error("ThreadLocalCarrier.Snapshot.makeCurrent() failed, so the UI fiber runs on"
                        + " without the carried thread-locals", e);
            }
        }
    }

    /**
     * Clears what {@link #bind()} made current on the calling thread: before a park, and when the UI
     * fiber ends.
     */
    static void unbind() {
        CurrentInstance.set(VaadinRequest.class, null);
        CurrentInstance.set(VaadinResponse.class, null);
        final AutoCloseable scope = carriedScope.get();
        if (scope != null) {
            carriedScope.remove();
            try {
                scope.close();
            } catch (Exception e) {
                log.error("Closing what ThreadLocalCarrier.Snapshot.makeCurrent() returned failed, so the"
                        + " carried thread-locals may stay on the UI fiber's thread", e);
            }
        }
    }

    private static @Nullable Snapshot capture(ThreadLocalCarrier carrier) {
        try {
            return carrier.capture();
        } catch (RuntimeException e) {
            log.error("ThreadLocalCarrier.capture() failed, so the UI fiber runs on without the carried"
                    + " thread-locals", e);
            return null;
        }
    }
}
